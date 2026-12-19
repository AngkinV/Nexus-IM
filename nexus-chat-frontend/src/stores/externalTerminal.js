import { defineStore } from 'pinia'
import { computed, ref, watch } from 'vue'
import { useUserStore } from './user'
import { agentOwnerId } from '@/services/agentApi'
import { terminalAPI, terminalData } from '@/services/terminalApi'
import { sameAccountSession } from '@/router/navigation'

const isClaudeKind = kind => String(kind || '').toLowerCase().includes('claude')

function normalizeLocation(value) {
  const loc = String(value || '').trim().toLowerCase()
  if (loc === 'local' || loc === 'remote') return loc
  return null
}

function targetBindingKey(target) {
  if (!target?.targetId) return null
  return JSON.stringify([
    target.targetId,
    target.hostEpoch ?? null,
    target.instanceId ?? null,
    target.targetGeneration ?? null
  ])
}

function classifyTerminalError(error) {
  const status = error?.response?.status
  const code = error?.response?.data?.code || error?.code || ''
  const message = error?.response?.data?.message || error?.message || ''
  if (status === 503 || /TERMINAL_DISABLED/i.test(code) || /TERMINAL_DISABLED/i.test(message)) return 'disabled'
  if (status === 401 || status === 403 || code === 'TERMINAL_AUTH_REQUIRED') return 'unauthorized'
  return 'unavailable'
}

export const useExternalTerminalStore = defineStore('externalTerminal', () => {
  const hosts = ref([])
  const targets = ref([])
  const loading = ref(false)
  const loaded = ref(false)
  const serviceState = ref('idle') // 'idle' | 'ready' | 'disabled' | 'unauthorized' | 'unavailable'
  const lastError = ref('')
  const lastCheckedAt = ref(null)

  // Dedicated external target selection state (disjoint from agent.sessionId).
  const selectedTargetId = ref(null)
  const selectedTargetBinding = ref(null)
  const targetEvents = ref([])
  const eventsCursor = ref('')
  const eventsGap = ref(false)
  const eventsHasMore = ref(false)
  const eventsLoading = ref(false)
  const eventsError = ref('')

  let owner = agentOwnerId()
  let generation = 0
  let eventsVersion = 0
  let refreshAbort = null
  let eventsAbort = null

  function abortInFlightEvents() {
    if (eventsAbort) {
      eventsAbort.abort()
      eventsAbort = null
    }
  }

  function clearSelectedTargetEvents() {
    ++eventsVersion
    abortInFlightEvents()
    targetEvents.value = []
    eventsCursor.value = ''
    eventsGap.value = false
    eventsHasMore.value = false
    eventsLoading.value = false
    eventsError.value = ''
  }

  function selectTarget(target) {
    const nextId = target?.targetId ?? null
    const nextBinding = target ? targetBindingKey(target) : null
    if (selectedTargetId.value !== nextId || selectedTargetBinding.value !== nextBinding) {
      clearSelectedTargetEvents()
      selectedTargetId.value = nextId
      selectedTargetBinding.value = nextBinding
    }
    return nextId
  }

  function reset() {
    ++generation
    if (refreshAbort) {
      refreshAbort.abort()
      refreshAbort = null
    }
    clearSelectedTargetEvents()
    selectedTargetId.value = null
    selectedTargetBinding.value = null
    hosts.value = []
    targets.value = []
    loading.value = false
    loaded.value = false
    serviceState.value = 'idle'
    lastError.value = ''
    lastCheckedAt.value = null
  }

  function syncOwner() {
    const next = agentOwnerId()
    if (next === owner) return next
    owner = next
    reset()
    return next
  }

  const auth = useUserStore()
  watch(
    () => [auth.currentUser?.id, auth.currentUser, auth.token],
    () => {
      owner = agentOwnerId()
      reset()
    },
    { flush: 'sync' }
  )

  const hostLocationById = computed(() => {
    const map = new Map()
    for (const host of hosts.value) {
      const loc = normalizeLocation(host?.location)
      if (host?.hostId && loc) map.set(host.hostId, loc)
    }
    return map
  })

  function locationOfTarget(target) {
    return normalizeLocation(target?.location) || (target?.hostId ? hostLocationById.value.get(target.hostId) || null : null)
  }

  const connectedHosts = computed(() => hosts.value.filter(host => host.connectionState === 'connected'))
  const localHosts = computed(() => hosts.value.filter(host => normalizeLocation(host.location) === 'local'))
  const remoteHosts = computed(() => hosts.value.filter(host => normalizeLocation(host.location) === 'remote'))

  const onlineTargets = computed(() => targets.value.filter(target => target.connectionState === 'connected'))
  const onlineCount = computed(() => onlineTargets.value.length)

  // Strict location-based grouping from Java TerminalDtos (location: 'local' | 'remote').
  const localTargets = computed(() => targets.value.filter(target => locationOfTarget(target) === 'local'))
  const remoteTargets = computed(() => targets.value.filter(target => locationOfTarget(target) === 'remote'))

  const localConnected = computed(() =>
    localTargets.value.some(
      target => target.connectionState === 'connected' && target.taskState !== 'unsupported' && !target.unsupportedReason
    )
  )
  const remoteConnected = computed(() =>
    remoteTargets.value.some(
      target => target.connectionState === 'connected' && target.taskState !== 'unsupported' && !target.unsupportedReason
    )
  )

  const claudeTargets = computed(() => targets.value.filter(target => isClaudeKind(target.kind)))
  // Per external-terminal-agent-v1.md, plain Claude Code CLI has no attach control surface
  // and reports unsupported. Never coerce unsupported or missing targets into "connected".
  const claudeConnected = computed(() =>
    claudeTargets.value.some(
      target => target.connectionState === 'connected' && target.taskState !== 'unsupported' && !target.unsupportedReason
    )
  )
  const claudeUnsupportedReason = computed(
    () => claudeTargets.value.find(target => target.unsupportedReason)?.unsupportedReason || ''
  )

  const localMonitorActive = computed(() =>
    localHosts.value.some(host => host.connectionState === 'connected') ||
    localTargets.value.some(target => target.connectionState === 'connected')
  )

  const selectedTarget = computed(
    () => targets.value.find(item => item.targetId === selectedTargetId.value) || null
  )

  const groupedOnlineCli = computed(() => {
    const groups = new Map()
    for (const target of onlineTargets.value) {
      const kind = String(target.kind || 'terminal').toLowerCase()
      const existing = groups.get(kind)
      if (existing) existing.targets.push(target)
      else groups.set(kind, { kind, targets: [target] })
    }
    return [...groups.values()]
  })

  async function refresh() {
    const actor = syncOwner()
    const account = auth.captureSession()
    if (!actor || !auth.isLoggedIn) {
      reset()
      serviceState.value = 'unauthorized'
      return { ok: false, state: 'unauthorized' }
    }
    const version = ++generation
    if (refreshAbort) refreshAbort.abort()
    const controller = typeof AbortController === 'function' ? new AbortController() : null
    refreshAbort = controller
    const current = () =>
      version === generation &&
      owner === agentOwnerId() &&
      sameAccountSession(account, auth.captureSession())

    loading.value = true
    lastError.value = ''
    try {
      const [hostsRes, targetsRes] = await Promise.all([
        terminalAPI.listHosts({ signal: controller?.signal }),
        terminalAPI.listTargets({ signal: controller?.signal })
      ])
      if (!current()) return { ok: false, stale: true }
      const hostList = terminalData(hostsRes)?.hosts
      const targetList = terminalData(targetsRes)?.targets
      hosts.value = Array.isArray(hostList) ? hostList : []
      targets.value = Array.isArray(targetList) ? targetList : []
      loaded.value = true
      serviceState.value = 'ready'
      lastCheckedAt.value = new Date().toISOString()

      if (selectedTargetId.value) {
        const matched = targets.value.find(item => item.targetId === selectedTargetId.value)
        if (!matched) {
          clearSelectedTargetEvents()
          selectedTargetId.value = null
          selectedTargetBinding.value = null
        } else if (targetBindingKey(matched) !== selectedTargetBinding.value) {
          // Host epoch / instance / targetGeneration changed: clear stale events immediately.
          clearSelectedTargetEvents()
          selectedTargetBinding.value = targetBindingKey(matched)
        }
      }
      return { ok: true, state: 'ready', hosts: hosts.value, targets: targets.value }
    } catch (error) {
      if (!current() || error?.code === 'ERR_CANCELED' || error?.name === 'AbortError') {
        return { ok: false, stale: true }
      }
      const state = classifyTerminalError(error)
      clearSelectedTargetEvents()
      selectedTargetId.value = null
      selectedTargetBinding.value = null
      hosts.value = []
      targets.value = []
      loaded.value = true
      serviceState.value = state
      lastError.value = error?.response?.data?.message || error?.message || state
      lastCheckedAt.value = new Date().toISOString()
      return { ok: false, state }
    } finally {
      if (refreshAbort === controller) refreshAbort = null
      if (current()) loading.value = false
    }
  }

  async function loadTargetEvents(target, { append = false } = {}) {
    const actor = syncOwner()
    const account = auth.captureSession()
    if (!actor || !auth.isLoggedIn) {
      clearSelectedTargetEvents()
      serviceState.value = 'unauthorized'
      return false
    }
    if (!target?.targetId) {
      clearSelectedTargetEvents()
      selectedTargetId.value = null
      selectedTargetBinding.value = null
      return false
    }
    const nextBinding = targetBindingKey(target)
    const switchingBinding = selectedTargetId.value !== target.targetId || selectedTargetBinding.value !== nextBinding
    if (switchingBinding || !append) {
      clearSelectedTargetEvents()
      selectedTargetId.value = target.targetId
      selectedTargetBinding.value = nextBinding
    }
    if (!target.hostEpoch || !target.instanceId || target.targetGeneration == null) {
      return false
    }

    const version = ++eventsVersion
    abortInFlightEvents()
    const controller = typeof AbortController === 'function' ? new AbortController() : null
    eventsAbort = controller
    const cursor = append && !switchingBinding ? eventsCursor.value : ''
    const expectedTargetId = target.targetId
    const expectedBinding = nextBinding

    const current = () =>
      version === eventsVersion &&
      owner === agentOwnerId() &&
      sameAccountSession(account, auth.captureSession()) &&
      selectedTargetId.value === expectedTargetId &&
      selectedTargetBinding.value === expectedBinding

    eventsLoading.value = true
    eventsError.value = ''
    try {
      const page = terminalData(
        await terminalAPI.getTargetEvents(target.targetId, {
          hostEpoch: target.hostEpoch,
          instanceId: target.instanceId,
          targetGeneration: target.targetGeneration,
          cursor,
          signal: controller?.signal
        })
      )
      if (!current()) return false
      // Guard against backend returning a mismatched binding/generation.
      if (
        (page?.targetId != null && page.targetId !== target.targetId) ||
        (page?.hostEpoch != null && page.hostEpoch !== target.hostEpoch) ||
        (page?.instanceId != null && page.instanceId !== target.instanceId) ||
        (page?.targetGeneration != null && page.targetGeneration !== target.targetGeneration)
      ) {
        clearSelectedTargetEvents()
        return false
      }
      const incoming = Array.isArray(page?.events) ? page.events : []
      targetEvents.value = append && !switchingBinding ? [...targetEvents.value, ...incoming] : incoming
      eventsCursor.value = typeof page?.nextCursor === 'string' ? page.nextCursor : ''
      eventsGap.value = Boolean(page?.gap)
      eventsHasMore.value = Boolean(page?.hasMore)
      return true
    } catch (error) {
      if (!current() || error?.code === 'ERR_CANCELED' || error?.name === 'AbortError') return false
      const message = error?.response?.data?.message || error?.message || ''
      if (/TERMINAL_CURSOR_EXPIRED/i.test(message)) {
        targetEvents.value = []
        eventsCursor.value = ''
        eventsGap.value = true
        eventsHasMore.value = false
      }
      eventsError.value = message
      return false
    } finally {
      if (eventsAbort === controller) eventsAbort = null
      if (current()) eventsLoading.value = false
    }
  }

  return {
    hosts,
    targets,
    loading,
    loaded,
    serviceState,
    lastError,
    lastCheckedAt,
    selectedTargetId,
    selectedTargetBinding,
    selectedTarget,
    targetEvents,
    eventsCursor,
    eventsGap,
    eventsHasMore,
    eventsLoading,
    eventsError,
    connectedHosts,
    localHosts,
    remoteHosts,
    onlineTargets,
    onlineCount,
    localTargets,
    remoteTargets,
    localConnected,
    remoteConnected,
    claudeTargets,
    claudeConnected,
    claudeUnsupportedReason,
    localMonitorActive,
    groupedOnlineCli,
    locationOfTarget,
    selectTarget,
    clearSelectedTargetEvents,
    refresh,
    loadTargetEvents,
    reset
  }
})
