import { defineStore } from 'pinia'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useUserStore } from '@/stores/user'
import { terminalAPI, terminalData, subscribeLocalAgentDiscovery, enabledLocalObservationProducts,
  LOCAL_OBSERVATION_PRODUCT_IDS, LEGACY_LOCAL_OBSERVATION_PRODUCT_IDS, normalizeLocalObservationProducts } from '@/services/terminalApi'
import { sameExternalTarget, samePageBinding, mayIssueControl, createTerminalPane, resetTerminalPages,
  mergeTerminalPage, localSessionResumeReason, runningLocalSessions } from '@/components/agent/externalTerminalModel.mjs'

const LOCAL_DISCOVERY_POLL_MS = 30_000
const AUTO_POLL_DISCOVERY_STATUSES = new Set(['ready', 'degraded', 'unavailable'])

export const useExternalTerminalStore = defineStore('externalTerminal', () => {
  const user = useUserStore()
  const targets = ref([]), hosts = ref([]), selected = ref(null), error = ref(''), busy = ref(false)
  const refreshing = ref(false), loaded = ref(false), serviceState = ref('idle'), lastError = ref(''), lastCheckedAt = ref(null)
  const loading = computed(() => refreshing.value || busy.value)
  const localProcesses = ref([]), localSessions = ref([]), localDiscovery = ref({ status: 'idle' })
  const selectedTargetBinding = ref(null)
  const localSetup = ref({ status: 'idle' }), localSetupBusy = ref(false), localProductAction = ref({ status: 'idle' })
  const localSessionOpening = ref(false)
  let localSessionOpenSequence = 0
  const suppressedLocalProducts = new Set()
  let localInstallErrors = {}, localSharedRevocationStatus = ''
  const localOnlineCount = computed(() => localProcesses.value.filter(process => process.processAlive === true).length)
  const liveLocalSessions = computed(() => ['ready', 'degraded'].includes(localDiscovery.value.status) &&
    localDiscovery.value.authorizationEpoch === localSetup.value.authorizationEpoch
    ? runningLocalSessions(localSessions.value, enabledLocalObservationProducts(localSetup.value, user.currentUser?.id)) : [])
  const localLiveSessionCount = computed(() => liveLocalSessions.value.length)
  let localSetupSequence = 0
  const panes = ref({})
  let generation = 0, listSequence = 0, hostSequence = 0, detailSequence = 0, historySequence = 0
  let timer = 0, localDiscoveryTimer = 0, consumers = 0, running = false
  let localDiscoverySequence = 0, localDiscoveryController = null, localDiscoveryLastAttemptAt = 0
  let localWatchSequence = 0, localWatchController = null, localWatchStop = null, localWatchStreamId = '', localWatchEventSequence = 0, localWatchBinding = ''
  const readers = new Set()
  let selectionGate = null
  const key = value => value ? `${value.targetId}:${value.instanceId}` : ''
  const bindingKey = value => value ? JSON.stringify([value.targetId, value.hostEpoch ?? null, value.instanceId ?? null, value.targetGeneration ?? null]) : null
  const selectedKey = computed(() => key(selected.value))
  const pane = computed(() => panes.value[selectedKey.value] || null)
  const selectedTargetId = computed(() => selected.value?.targetId ?? null)
  const selectedTarget = computed(() => targets.value.find(target => target.targetId === selectedTargetId.value) || null)
  const hostLocationById = computed(() => new Map(hosts.value
    .filter(host => host?.hostId && ['local', 'remote'].includes(host.location))
    .map(host => [host.hostId, host.location])))
  const locationOfTarget = target => ['local', 'remote'].includes(target?.location)
    ? target.location : hostLocationById.value.get(target?.hostId) || null
  const connectedHosts = computed(() => hosts.value.filter(host => host.connectionState === 'connected'))
  const localHosts = computed(() => hosts.value.filter(host => host.location === 'local'))
  const remoteHosts = computed(() => hosts.value.filter(host => host.location === 'remote'))
  const onlineTargets = computed(() => targets.value.filter(target => target.connectionState === 'connected'))
  const onlineCount = computed(() => onlineTargets.value.length)
  const localTargets = computed(() => targets.value.filter(target => locationOfTarget(target) === 'local'))
  const remoteTargets = computed(() => targets.value.filter(target => locationOfTarget(target) === 'remote'))
  const localConnected = computed(() => localTargets.value.some(target => target.connectionState === 'connected' && target.taskState !== 'unsupported' && !target.unsupportedReason))
  const remoteConnected = computed(() => remoteTargets.value.some(target => target.connectionState === 'connected' && target.taskState !== 'unsupported' && !target.unsupportedReason))
  const claudeTargets = computed(() => targets.value.filter(target => /claude/i.test(String(target.kind || ''))))
  const claudeConnected = computed(() => claudeTargets.value.some(target => target.connectionState === 'connected' && target.taskState !== 'unsupported' && !target.unsupportedReason))
  const claudeUnsupportedReason = computed(() => claudeTargets.value.find(target => target.unsupportedReason)?.unsupportedReason || '')
  const localMonitorActive = computed(() => localHosts.value.some(host => host.connectionState === 'connected') ||
    localTargets.value.some(target => target.connectionState === 'connected'))
  const localObservationActive = computed(() => enabledLocalObservationProducts(localSetup.value, user.currentUser?.id).length > 0)
  const targetEvents = computed(() => pane.value?.events || [])
  const eventsCursor = computed(() => pane.value?.liveCursorToken || '')
  const eventsGap = computed(() => Boolean(pane.value?.gap))
  const eventsHasMore = computed(() => Boolean(pane.value?.liveHasMore || pane.value?.historyHasMore))
  const eventsLoading = computed(() => Boolean(pane.value?.historyLoading))
  const eventsError = computed(() => pane.value?.error || '')
  const groupedOnlineCli = computed(() => {
    const groups = new Map()
    for (const target of onlineTargets.value) {
      const kind = String(target.kind || 'terminal').toLowerCase()
      const group = groups.get(kind) || { kind, targets: [] }
      group.targets.push(target); groups.set(kind, group)
    }
    return [...groups.values()]
  })
  const groupedLocalCli = computed(() => {
    const groups = new Map()
    for (const session of liveLocalSessions.value) {
      const kind = session.agentKind
      const group = groups.get(kind) || { kind, targets: [] }
      group.targets.push(session); groups.set(kind, group)
    }
    return [...groups.values()]
  })
  function ensurePane(target) { return panes.value[key(target)] ||= createTerminalPane(target) }
  function account() { return user.captureSession() }
  function accountCurrent(was) {
    const current = account()
    return was.revision === current.revision && was.owner === current.owner && was.token === current.token &&
      was.storedToken === current.storedToken && was.storedUser === current.storedUser && Boolean(current.token)
  }
  function abortReaders() { for (const c of readers) c.abort(); readers.clear() }
  function stopLocalDiscoveryWatch() {
    ++localWatchSequence
    if (localWatchController) localWatchController.abort()
    localWatchController = null
    const stop = localWatchStop; localWatchStop = null
    localWatchStreamId = ''; localWatchEventSequence = 0; localWatchBinding = ''
    if (stop) stop().catch(() => {})
  }
  function abortLocalDiscoveryRequest() {
    if (localDiscoveryController) localDiscoveryController.abort()
    localDiscoveryController = null
  }
  function isForeground() { return typeof document === 'undefined' || document.visibilityState !== 'hidden' }
  function scheduleLocalDiscovery() {
    clearTimeout(localDiscoveryTimer)
    if (consumers < 1 || !isForeground() || !AUTO_POLL_DISCOVERY_STATUSES.has(localDiscovery.value.status)) return
    const elapsed = Date.now() - localDiscoveryLastAttemptAt
    localDiscoveryTimer = setTimeout(() => {
      localDiscoveryTimer = 0
      refreshLocalProcesses()
    }, Math.max(0, LOCAL_DISCOVERY_POLL_MS - elapsed))
  }
  function onVisibilityChange() {
    if (!isForeground()) {
      clearTimeout(localDiscoveryTimer); localDiscoveryTimer = 0
      if (localDiscoveryController) {
        ++localDiscoverySequence; abortLocalDiscoveryRequest()
        if (localDiscovery.value.status === 'loading') localDiscovery.value = { status: 'idle' }
      }
      return
    }
    if (localDiscovery.value.status === 'idle') refreshLocalProcesses()
    else scheduleLocalDiscovery()
  }
  function stopLocalPolling() {
    clearTimeout(localDiscoveryTimer); localDiscoveryTimer = 0
    if (typeof document !== 'undefined') document.removeEventListener('visibilitychange', onVisibilityChange)
    ++localDiscoverySequence
    abortLocalDiscoveryRequest()
  }
  async function read(fn) {
    const controller = new AbortController(); readers.add(controller)
    try { return await fn(controller.signal) } finally { readers.delete(controller) }
  }
  function setSelectGate(gate) { selectionGate = typeof gate === 'function' ? gate : null }
  function select(target, load = true) {
    if (target != null && selectionGate && selectionGate(target) === false) return false
    const nextBinding = target ? bindingKey(target) : null
    if (selectedTargetBinding.value !== nextBinding) clearSelectedTargetEvents()
    if (pane.value) pane.value.historyLoading = false
    ++generation; ++detailSequence; ++historySequence
    abortReaders() // GET transport only. Never sends a control/cancel command.
    selected.value = target ? { targetId: target.targetId, instanceId: target.instanceId } : null
    selectedTargetBinding.value = nextBinding
    if (target) { ensurePane(target); if (load) refreshDetail().catch(() => {}) }
    return true
  }
  function selectTarget(target) {
    const accepted = select(target, false)
    return accepted ? target?.targetId ?? null : false
  }
  function clearSelectedTargetEvents() {
    abortReaders(); ++detailSequence; ++historySequence
    selectedTargetBinding.value = null
    for (const state of Object.values(panes.value)) resetTerminalPages(state)
  }
  async function loadTargetEvents(target, { append = false } = {}) {
    const captured = account()
    if (!target?.targetId || !captured.token || captured.owner == null) return false
    if (selected.value?.targetId !== target.targetId || selected.value?.instanceId !== target.instanceId || selectedTargetBinding.value !== bindingKey(target)) select(target, false)
    const state = ensurePane(target)
    if (!samePageBinding(state.detail, target)) {
      resetTerminalPages(state); state.draft = ''
      state.detail = target
      if (state.pending && !['accepted', 'rejected', 'interrupted'].includes(state.pending.state)) state.pending.state = 'unknown'
    } else state.detail = target
    const ticket = generation, request = ++historySequence
    const current = () => accountCurrent(captured) && ticket === generation && request === historySequence &&
      sameExternalTarget(target, selected.value) && selectedTargetBinding.value === bindingKey(target) && samePageBinding(state.detail, target)
    if (append) return loadMoreHistory()
    state.historyLoading = true; state.error = ''
    try {
      const response = await read(signal => terminalAPI.getTargetEvents(target.targetId, {
        hostEpoch: target.hostEpoch, instanceId: target.instanceId, targetGeneration: target.targetGeneration,
        cursor: state.historyInitialized ? state.liveCursorToken : '', limit: 50, token: captured.token, signal
      }))
      const page = terminalData(response)
      if (!current()) return false
      return mergeTerminalPage(state, page, { initial: !state.historyInitialized })
    } catch (error) {
      if (current() && error.name !== 'AbortError') state.error = error.message
      return false
    } finally { if (current()) state.historyLoading = false }
  }
  function reset() {
    cancelLocalSessionOpen()
    ++generation; ++listSequence; ++hostSequence; ++detailSequence; ++historySequence; ++localDiscoverySequence
    stopLocalDiscoveryWatch()
    clearTimeout(localDiscoveryTimer); localDiscoveryTimer = 0; localDiscoveryLastAttemptAt = 0
    abortReaders(); abortLocalDiscoveryRequest(); selected.value = null; selectedTargetBinding.value = null
    targets.value = []; hosts.value = []; localProcesses.value = []; localSessions.value = []; localDiscovery.value = { status: 'idle' }
    ++localSetupSequence; localSetup.value = { status: 'idle' }; localProductAction.value = { status: 'idle' }
    suppressedLocalProducts.clear(); localInstallErrors = {}; localSharedRevocationStatus = ''
    panes.value = {}; error.value = ''; busy.value = false
    loaded.value = false; serviceState.value = 'idle'; lastError.value = ''; lastCheckedAt.value = null; refreshing.value = false
  }
  const clear = reset
  watch(() => [user.currentUser?.id, user.token, user.captureSession().revision], () => {
    clear()
    if (consumers > 0 && isForeground()) { refreshLocalSetup(); refreshLocalProcesses() }
  }, { flush: 'sync' })
  function applyLocalDiscoverySnapshot(snapshot, captured, request, current) {
    if (!current()) return false
    if (['ready', 'degraded'].includes(snapshot.status) && snapshot.accountId !== String(captured.owner)) {
      localProcesses.value = []; localSessions.value = []; localDiscovery.value = { status: 'forbidden' }
      return false
    }
    if (localSetup.value.status !== 'idle' && enabledLocalObservationProducts(localSetup.value, captured.owner).length === 0 &&
        ['ready', 'degraded'].includes(snapshot.status)) {
      localProcesses.value = []; localSessions.value = []
      localDiscovery.value = { status: localSetup.value.status === 'ready' ? 'setup_required' : localSetup.value.status }
      return false
    }
    if (['ready', 'degraded'].includes(snapshot.status) && snapshot.authorizationEpoch !== localSetup.value.authorizationEpoch) {
      localProcesses.value = []; localSessions.value = []; localDiscovery.value = { status: 'authorization_required' }
      return false
    }
    const enabledProducts = enabledLocalObservationProducts(localSetup.value, captured.owner)
    localProcesses.value = snapshot.processes.filter(process => enabledProducts.includes(process.agentKind) &&
      !suppressedLocalProducts.has(process.agentKind)).map(process => ({
      id: process.id, agentKind: process.agentKind, status: process.processAlive ? 'online' : 'offline',
      taskState: 'unknown', sessionId: null, capabilities: [], processAlive: process.processAlive
    }))
    // A product-specific revoke also rejects late snapshots for that product, without hiding its sibling.
    localSessions.value = (snapshot.sessions || []).filter(session => enabledProducts.includes(session.agentKind) &&
      !suppressedLocalProducts.has(session.agentKind) && !Object.hasOwn(localSetup.value.installErrors || {}, session.agentKind))
    localDiscovery.value = { status: snapshot.status, authorizationEpoch: snapshot.authorizationEpoch ?? null,
      observationErrors: snapshot.observationErrors || [] }
    localDiscoveryLastAttemptAt = Date.now()
    scheduleLocalDiscovery()
    return true
  }
  function acceptLocalDiscoveryEvent(payload, captured, watchRequest) {
    if (!accountCurrent(captured) || watchRequest !== localWatchSequence || !consumers) return
    if (payload.streamId !== localWatchStreamId || !Number.isSafeInteger(payload.sequence) || payload.sequence <= localWatchEventSequence) return
    localWatchEventSequence = payload.sequence
    if (payload.resyncRequired) { refreshLocalProcesses(); return }
    ++localDiscoverySequence; abortLocalDiscoveryRequest()
    const request = localDiscoverySequence
    const current = () => accountCurrent(captured) && request === localDiscoverySequence && watchRequest === localWatchSequence
    applyLocalDiscoverySnapshot(payload.snapshot, captured, request, current)
  }
  async function startLocalDiscoveryWatch() {
    const captured = account(), enabledProducts = enabledLocalObservationProducts(localSetup.value, captured.owner)
    if (!captured.token || captured.owner == null || consumers < 1 || enabledProducts.length === 0) return false
    const binding = `${captured.owner}:${localSetup.value.authorizationEpoch}:${enabledProducts.join(',')}`
    if (localWatchStop || localWatchController) {
      if (localWatchBinding === binding) return true
      stopLocalDiscoveryWatch() // Native directory subscriptions are fixed when the watch starts.
    }
    const request = ++localWatchSequence, controller = new AbortController()
    localWatchBinding = binding; localWatchController = controller
    try {
      const stream = await subscribeLocalAgentDiscovery({ token: captured.token, signal: controller.signal,
        onChange: event => {
          if (event.streamId !== localWatchStreamId && localWatchStreamId) return
          if (!localWatchStreamId) localWatchStreamId = event.streamId
          acceptLocalDiscoveryEvent(event, captured, request)
        } })
      if (!stream) return false
      if (!accountCurrent(captured) || request !== localWatchSequence || consumers < 1 || controller.signal.aborted) {
        await stream.stop(); return false
      }
      if (localWatchStreamId && localWatchStreamId !== stream.streamId) { await stream.stop(); return false }
      localWatchStreamId = stream.streamId
      localWatchEventSequence = Math.max(localWatchEventSequence, stream.sequence)
      localWatchStop = stream.stop
      const snapshotRequest = ++localDiscoverySequence; abortLocalDiscoveryRequest()
      const current = () => accountCurrent(captured) && snapshotRequest === localDiscoverySequence && request === localWatchSequence
      if (localWatchEventSequence === stream.sequence) applyLocalDiscoverySnapshot(stream.snapshot, captured, snapshotRequest, current)
      return true
    } catch (error) {
      if (error.name !== 'AbortError' && accountCurrent(captured) && request === localWatchSequence) {
        localWatchStreamId = ''; localWatchEventSequence = 0
      }
      return false
    } finally {
      if (localWatchController === controller) {
        localWatchController = null
        if (!localWatchStop) localWatchBinding = ''
      }
    }
  }
  async function refreshLocalProcesses() {
    const captured = account(), request = ++localDiscoverySequence
    abortLocalDiscoveryRequest()
    if (!captured.token || captured.owner == null) {
      localProcesses.value = []; localSessions.value = []; localDiscovery.value = { status: 'auth' }
      localDiscoveryLastAttemptAt = 0
      return
    }
    const controller = new AbortController()
    localDiscoveryController = controller
    localDiscovery.value = { status: 'loading' }
    localDiscoveryLastAttemptAt = Date.now()
    const current = () => accountCurrent(captured) && request === localDiscoverySequence
    try {
      const snapshot = await terminalAPI.localProcesses({ token: captured.token, signal: controller.signal })
      applyLocalDiscoverySnapshot(snapshot, captured, request, current)
    } catch (e) {
      if (!current() || e.name === 'AbortError') return
      localProcesses.value = []; localSessions.value = []
      const status = e.status === 401 || e.code === 'TERMINAL_SIGN_IN_REQUIRED' ? 'auth'
        : e.status === 403 ? 'forbidden' : 'unavailable'
      localDiscovery.value = { status }
    } finally {
      if (localDiscoveryController === controller) localDiscoveryController = null
      if (current()) scheduleLocalDiscovery()
    }
  }
  function applyLocalSetupProjection(state, captured) {
    if (!state || (state.accountId != null && state.accountId !== String(captured.owner))) {
      localSetup.value = { status: 'forbidden' }
      ++localDiscoverySequence; stopLocalDiscoveryWatch(); abortLocalDiscoveryRequest()
      localProcesses.value = []; localSessions.value = []
      return false
    }
    const previousEpoch = localSetup.value.authorizationEpoch
    if (localSessionOpening.value && (previousEpoch !== state.authorizationEpoch || localSetup.value.authorized !== state.authorized ||
        LOCAL_OBSERVATION_PRODUCT_IDS.some(kind => ['installed', 'workspaceBinding', 'terminalFocus'].some(field =>
          localSetup.value.products?.[kind]?.[field] !== state.products?.[kind]?.[field])))) cancelLocalSessionOpen()
    if (previousEpoch && state.authorizationEpoch && state.authorizationEpoch !== previousEpoch) {
      localInstallErrors = {}
      ++localDiscoverySequence; stopLocalDiscoveryWatch(); abortLocalDiscoveryRequest()
      localProcesses.value = []; localSessions.value = []
    }
    const projection = localSharedRevocationStatus && state.authorized === true
      ? { ...state, status: localSharedRevocationStatus, authorized: false, authorizationEpoch: null } : state
    localSetup.value = Object.keys(localInstallErrors).length ? { ...projection, installErrors: { ...localInstallErrors } } : projection
    return true
  }
  function recordLocalInstallErrors(result, selectedProducts) {
    for (const kind of selectedProducts) {
      if (!LOCAL_OBSERVATION_PRODUCT_IDS.includes(kind)) continue
      delete localInstallErrors[kind]
      if (Object.hasOwn(result.installErrors || {}, kind)) {
        const code = result.installErrors[kind]
        localInstallErrors[kind] = typeof code === 'string' && /^(CLAUDE_HOOK_|PI_MONITOR_|CODEX_HOOK_|LOCAL_PRODUCT_|LOCAL_SESSION_)[A-Z0-9_]+$/.test(code)
          ? code : 'LOCAL_PRODUCT_INSTALL_FAILED'
      }
    }
  }
  async function reconcileLocalDiscoveryWatch(captured) {
    const enabledProducts = enabledLocalObservationProducts(localSetup.value, captured.owner)
    if (enabledProducts.length) await startLocalDiscoveryWatch()
    else {
      ++localDiscoverySequence; stopLocalDiscoveryWatch(); abortLocalDiscoveryRequest()
      clearTimeout(localDiscoveryTimer)
      localProcesses.value = []; localSessions.value = []
    }
    return enabledProducts
  }
  async function refreshLocalSetup() {
    if (localSetupBusy.value) return localSetup.value
    const captured = account(), request = ++localSetupSequence
    if (!captured.token || captured.owner == null) { localSetup.value = { status: 'auth' }; return }
    try {
      const state = await terminalAPI.localDiscoverySetup({ token: captured.token, products: [...LOCAL_OBSERVATION_PRODUCT_IDS] })
      if (!accountCurrent(captured) || request !== localSetupSequence) return null
      if (!applyLocalSetupProjection(state, captured)) return localSetup.value
      await reconcileLocalDiscoveryWatch(captured)
      return accountCurrent(captured) && request === localSetupSequence ? localSetup.value : null
    } catch (e) {
      if (accountCurrent(captured) && request === localSetupSequence) {
        localSetup.value = { status: 'unavailable' }
        await reconcileLocalDiscoveryWatch(captured)
      }
      return null
    }
  }
  // Omitted products retain legacy Claude/Pi mutation calls; a full setup read never grants consent.
  async function setupLocalObservation(products, { workspaceBinding = false, terminalFocus = false } = {}) {
    const selectedProducts = products === undefined ? undefined : normalizeLocalObservationProducts(products)
    const requestedProducts = selectedProducts || [...LEGACY_LOCAL_OBSERVATION_PRODUCT_IDS]
    const captured = account()
    if (!captured.token || captured.owner == null || localSetupBusy.value) return false
    const before = localSetup.value, request = ++localSetupSequence
    localSetupBusy.value = true
    const options = { token: captured.token, workspaceBinding, terminalFocus }
    if (selectedProducts !== undefined) options.products = selectedProducts
    let authorization
    const cleanupLateAuthorization = async () => {
      if (authorization?.authorized === true) await terminalAPI.revokeLocalDiscovery(options).catch(() => {})
    }
    try {
      authorization = await terminalAPI.authorizeLocalDiscovery(options)
      if (!accountCurrent(captured) || request !== localSetupSequence) {
        await cleanupLateAuthorization()
        return false
      }
      localProductAction.value = { ...authorization, action: 'authorize', selectedProducts: requestedProducts }
      if (authorization.accountId != null && authorization.accountId !== String(captured.owner)) {
        applyLocalSetupProjection({ status: 'forbidden', accountId: authorization.accountId }, captured)
        return false
      }
      const state = await terminalAPI.localDiscoverySetup({ token: captured.token, products: [...LOCAL_OBSERVATION_PRODUCT_IDS] })
      if (!accountCurrent(captured) || request !== localSetupSequence) {
        await cleanupLateAuthorization()
        return false
      }
      if (authorization.status === 'ready' && enabledLocalObservationProducts(authorization, captured.owner).some(kind => requestedProducts.includes(kind))) {
        localSharedRevocationStatus = '' // Only a new successful local-product consent may reopen a full revoke.
      }
      if (!applyLocalSetupProjection(state, captured)) return false
      if (authorization.status !== 'cancelled') recordLocalInstallErrors(authorization, requestedProducts)
      applyLocalSetupProjection(state, captured)
      const enabledProducts = enabledLocalObservationProducts(localSetup.value, captured.owner)
      if (authorization.status !== 'cancelled') {
        for (const kind of requestedProducts) if (enabledProducts.includes(kind)) suppressedLocalProducts.delete(kind)
      }
      await reconcileLocalDiscoveryWatch(captured)
      if (!accountCurrent(captured) || request !== localSetupSequence) {
        await cleanupLateAuthorization()
        return false
      }
      if (enabledProducts.length && !localWatchStop) await refreshLocalProcesses()
      if (!accountCurrent(captured) || request !== localSetupSequence) {
        await cleanupLateAuthorization()
        return false
      }
      if (authorization.status === 'cancelled') return false
      return authorization.authorized === true && (selectedProducts === undefined ||
        (authorization.status === 'ready' && enabledProducts.some(kind => selectedProducts.includes(kind))))
    } catch (e) {
      if (!accountCurrent(captured) || request !== localSetupSequence) {
        await cleanupLateAuthorization()
        return false
      }
      const siblingEnabled = enabledLocalObservationProducts(before, captured.owner).some(kind => !requestedProducts.includes(kind))
      const sameEpoch = authorization === undefined ||
        (authorization?.authorized === true && authorization.authorizationEpoch === before.authorizationEpoch)
      if (selectedProducts !== undefined && siblingEnabled && sameEpoch) {
        if (authorization) recordLocalInstallErrors(authorization, requestedProducts)
        for (const kind of requestedProducts) if (LOCAL_OBSERVATION_PRODUCT_IDS.includes(kind)) {
          localInstallErrors[kind] ||= 'LOCAL_PRODUCT_SETUP_UNAVAILABLE'
          suppressedLocalProducts.add(kind)
        }
        applyLocalSetupProjection(before, captured)
        localSessions.value = localSessions.value.filter(session => !suppressedLocalProducts.has(session.agentKind))
      } else localSetup.value = { status: 'unavailable' }
      localProductAction.value = { ...authorization, status: 'unavailable', action: 'authorize', selectedProducts: requestedProducts,
        installErrors: Object.fromEntries(requestedProducts.filter(kind => Object.hasOwn(localInstallErrors, kind)).map(kind => [kind, localInstallErrors[kind]])) }
      await reconcileLocalDiscoveryWatch(captured)
      return false
    } finally { localSetupBusy.value = false }
  }
  function cancelLocalSessionOpen() {
    ++localSessionOpenSequence; localSessionOpening.value = false
    try { Promise.resolve(terminalAPI.cancelLocalAgentSessionOpen()).catch(() => {}) } catch {}
  }
  async function openLocalSession(session) {
    const captured = account()
    if (!captured.token || captured.owner == null) throw new Error('TERMINAL_SIGN_IN_REQUIRED')
    if (localSessionOpening.value || localSetupBusy.value) return false
    const reason = localSessionResumeReason(session, { setup: localSetup.value, accountId: captured.owner,
      discoveryEpoch: localDiscovery.value.authorizationEpoch, platform: globalThis.electronAPI?.platform,
      bridgeAvailable: typeof globalThis.electronAPI?.openLocalAgentSession === 'function' })
    if (reason) throw Object.assign(new Error(reason), { code: reason })
    const identity = {
      id: session.id, agentKind: session.agentKind, sessionId: session.sessionId,
      instanceId: session.instanceId, lifecycleGeneration: session.lifecycleGeneration,
      processId: session.processId, processAlive: session.processAlive, lifecycle: session.lifecycle,
      event: session.event, startSource: session.startSource, startedAt: session.startedAt,
      observedAt: session.observedAt, taskState: session.taskState, cwd: session.cwd, controllingTty: session.controllingTty,
      sessionFile: session.sessionFile ?? null, accountId: String(captured.owner), authorizationEpoch: localSetup.value.authorizationEpoch
    }
    const request = ++localSessionOpenSequence
    localSessionOpening.value = true
    try {
      const opened = await terminalAPI.openLocalAgentSession({ token: captured.token, session: identity })
      if (!accountCurrent(captured) || request !== localSessionOpenSequence) return false
      if (localSetup.value.authorizationEpoch !== identity.authorizationEpoch || !localSetup.value.authorized) return false
      if (opened?.status === 'cancelled') return false
      if (opened?.status !== 'focused_existing_terminal' || opened.agentKind !== identity.agentKind ||
          opened.sourceSessionId !== identity.sessionId || opened.instanceId !== identity.instanceId ||
          opened.lifecycleGeneration !== identity.lifecycleGeneration || opened.processId !== identity.processId ||
          opened.accountId !== identity.accountId || opened.authorizationEpoch !== identity.authorizationEpoch ||
          opened.originalProcessAttached !== false) {
        throw Object.assign(new Error('LOCAL_SESSION_IDENTITY_CHANGED'), { code: 'LOCAL_SESSION_IDENTITY_CHANGED' })
      }
      return opened
    } finally { if (request === localSessionOpenSequence) localSessionOpening.value = false }
  }
  async function revokeLocalObservation(products) {
    const selectedProducts = products === undefined ? undefined : normalizeLocalObservationProducts(products)
    const requestedProducts = selectedProducts || [...LOCAL_OBSERVATION_PRODUCT_IDS]
    const localProducts = requestedProducts
    const captured = account()
    if (!captured.token || captured.owner == null || localSetupBusy.value) return false
    cancelLocalSessionOpen()
    const legacyRevoke = selectedProducts === undefined
    const sharedRevoke = LOCAL_OBSERVATION_PRODUCT_IDS.every(kind => localProducts.includes(kind))
    if (sharedRevoke) localSharedRevocationStatus = 'revocation_pending'
    localSetupBusy.value = true; ++localSetupSequence; ++localDiscoverySequence
    clearTimeout(localDiscoveryTimer); abortLocalDiscoveryRequest()
    for (const kind of localProducts) suppressedLocalProducts.add(kind)
    localSessions.value = localSessions.value.filter(session => !suppressedLocalProducts.has(session.agentKind))
    if (legacyRevoke) { stopLocalDiscoveryWatch(); localProcesses.value = [] }
    const options = { token: captured.token }
    if (selectedProducts !== undefined) options.products = selectedProducts
    let result
    const selectedProductsRevoked = projection => localProducts.length > 0 && result.localDisabled === true &&
      result.cleanupPending !== true && ['ready', 'authorization_required', 'revoked'].includes(result.status) &&
      localProducts.every(kind => projection.products?.[kind]?.status === 'not_installed')
    try {
      result = await terminalAPI.revokeLocalDiscovery(options)
      if (!accountCurrent(captured)) return false
      if (sharedRevoke && ['revoked', 'revocation_pending'].includes(result.status)) localSharedRevocationStatus = result.status
      localProductAction.value = { ...result, action: 'revoke', selectedProducts: requestedProducts }
      let projection
      try {
        projection = await terminalAPI.localDiscoverySetup({ token: captured.token, products: [...LOCAL_OBSERVATION_PRODUCT_IDS] })
      } catch (e) {
        // A proved full revoke must not regress merely because an additional read is unavailable.
        const coversLegacy = LOCAL_OBSERVATION_PRODUCT_IDS.every(kind => localProducts.includes(kind))
        if (!accountCurrent(captured)) return false
        if ((legacyRevoke || coversLegacy) && ['revoked', 'revocation_pending'].includes(result.status)) {
          if (!applyLocalSetupProjection(result, captured)) return false
          localSetup.value = { ...localSetup.value, authorized: false, authorizationEpoch: null }
          await reconcileLocalDiscoveryWatch(captured)
          if (!accountCurrent(captured)) return false
          localDiscovery.value = { status: result.status }
          return legacyRevoke ? result.status === 'revoked' : selectedProductsRevoked(result)
        }
        throw e
      }
      if (!accountCurrent(captured)) return false
      if (!applyLocalSetupProjection(projection, captured)) return false
      if (legacyRevoke || ['revoked', 'revocation_pending'].includes(result.status)) {
        localSetup.value = { ...localSetup.value, status: result.status === 'revoked' ? 'revoked' : 'revocation_pending',
          authorized: false, authorizationEpoch: null }
      }
      const enabledProducts = await reconcileLocalDiscoveryWatch(captured)
      if (!accountCurrent(captured)) return false
      if (!enabledProducts.length) localDiscovery.value = { status: localSetup.value.status }
      else if (!localWatchStop) await refreshLocalProcesses()
      if (!accountCurrent(captured)) return false
      return legacyRevoke ? result.status === 'revoked' : selectedProductsRevoked(projection)
    } catch (e) {
      if (accountCurrent(captured)) {
        localProductAction.value = { ...result, status: 'unavailable', action: 'revoke', selectedProducts: requestedProducts }
        if (legacyRevoke) {
          localSetup.value = { status: 'revocation_pending' }
          localDiscovery.value = { status: 'revocation_pending' }
        }
      }
      return false
    } finally { localSetupBusy.value = false }
  }
  async function refreshList() {
    const captured = account(), request = ++listSequence
    if (!captured.token || captured.owner == null) return
    try {
      const response = await read(signal => terminalAPI.listTargets({ token: captured.token, signal }))
      const data = terminalData(response)
      if (!accountCurrent(captured) || request !== listSequence) return
      const previousTargets = targets.value
      const nextTargets = Array.isArray(data?.targets) ? data.targets : []
      const previous = previousTargets.find(target => target.targetId === selected.value?.targetId)
      targets.value = nextTargets; error.value = ''; lastError.value = ''
      loaded.value = true; serviceState.value = 'ready'; lastCheckedAt.value = new Date().toISOString()
      if (selected.value) {
        const matched = targets.value.find(target => target.targetId === selected.value.targetId)
        if (!matched) select(null, false)
        else if (!sameExternalTarget(matched, selected.value)) select(matched)
        else if (previous && !samePageBinding(previous, matched)) {
          ++generation; ++detailSequence; ++historySequence; abortReaders()
          const state = pane.value
          selectedTargetBinding.value = bindingKey(matched)
          if (state) {
            resetTerminalPages(state); state.historyLoading = false; state.detail = matched; state.draft = ''
            if (state.pending && !['accepted', 'rejected', 'interrupted'].includes(state.pending.state)) state.pending.state = 'unknown'
          }
        }
      }
    } catch (e) {
      if (accountCurrent(captured) && request === listSequence && e.name !== 'AbortError') {
        error.value = e.message; lastError.value = e.message; loaded.value = true; lastCheckedAt.value = new Date().toISOString()
        const status = e.status || e.response?.status
        const code = e.code || e.response?.data?.code || ''
        serviceState.value = status === 503 || /TERMINAL_DISABLED/i.test(code + ' ' + e.message) ? 'disabled'
          : status === 401 || status === 403 ? 'unauthorized' : 'unavailable'
        targets.value = []; hosts.value = []; selected.value = null; selectedTargetBinding.value = null; panes.value = {}
        clearSelectedTargetEvents()
      }
    }
  }
  async function refreshDetail() {
    const target = selected.value, captured = account(), ticket = generation, request = ++detailSequence
    if (!target || !captured.token) return
    const current = () => accountCurrent(captured) && ticket === generation && request === detailSequence && sameExternalTarget(target, selected.value)
    try {
      const detailResponse = await read(signal => terminalAPI.getTarget(target.targetId, { token: captured.token, signal }))
      const detail = terminalData(detailResponse)
      if (!current()) return
      if (!sameExternalTarget(detail, target)) { select(detail); return }
      const state = ensurePane(detail)
      if (!samePageBinding(state.detail, detail)) {
        ++historySequence; resetTerminalPages(state); state.historyLoading = false; state.draft = ''
        if (state.pending && !['accepted', 'rejected', 'interrupted'].includes(state.pending.state)) state.pending.state = 'unknown'
      }
      selectedTargetBinding.value = bindingKey(detail)
      state.detail = detail
      const initial = !state.historyInitialized
      state.historyLoading = true
      const pageResponse = await read(signal => terminalAPI.getTargetEvents(target.targetId, {
        hostEpoch: detail.hostEpoch, instanceId: detail.instanceId, targetGeneration: detail.targetGeneration,
        cursor: initial ? '' : state.liveCursorToken, limit: 50, token: captured.token, signal
      }))
      const page = terminalData(pageResponse)
      if (!current() || !samePageBinding(state.detail, detail) || !mergeTerminalPage(state, page, { initial })) return
      const commands = await read(signal => terminalAPI.receipts(target.targetId, { token: captured.token, signal }))
      if (!current()) return
      state.receipts = (commands.receipts || []).filter(r => r.status === 'unknown' ||
        (r.instanceId === detail.instanceId && r.targetGeneration === detail.targetGeneration))
      const pendingReceipt = state.pending && state.receipts.find(r => r.requestId === state.pending.requestId)
      if (pendingReceipt) state.pending.state = pendingReceipt.status
      if (current()) state.error = ''
    } catch (e) {
      if (current() && e.name !== 'AbortError') {
        const state = ensurePane(target); state.error = e.message
        state.detail = { ...state.detail, connectionState: 'unknown', capabilities: [] }
      }
    } finally {
      if (current()) state.historyLoading = false
    }
  }
  async function loadMoreHistory() {
    const state = pane.value, target = selected.value, captured = account(), ticket = generation
    if (!state || !target || state.historyLoading || !state.historyInitialized) return
    const detail = state.detail, request = ++historySequence
    const current = () => accountCurrent(captured) && ticket === generation && request === historySequence &&
      sameExternalTarget(target, selected.value) && samePageBinding(detail, state.detail)
    state.historyLoading = true; state.follow = false
    try {
      const page = await read(signal => terminalAPI.events(target.targetId, detail.hostEpoch, detail.instanceId,
        detail.targetGeneration, state.historyCursorToken, { token: captured.token, signal }))
      if (current()) mergeTerminalPage(state, page, { history: true })
    } catch (e) { if (current() && e.name !== 'AbortError') state.error = e.message }
    finally { if (current()) state.historyLoading = false }
  }
  function followLive() {
    const state = pane.value
    if (!state) return
    ++historySequence; state.historyLoading = false
    // Only this explicit user action moves the user's history position to the observed live tail.
    state.historyCursor = state.liveCursor; state.historyCursorToken = state.liveCursorToken
    state.historyHasMore = state.liveHasMore; state.follow = !state.liveHasMore; state.unread = 0
  }
  async function refreshHosts() {
    const captured = account(), request = ++hostSequence
    if (!captured.token || captured.owner == null) return
    try {
      const response = await read(signal => terminalAPI.listHosts({ token: captured.token, signal }))
      const data = terminalData(response)
      if (accountCurrent(captured) && request === hostSequence) hosts.value = data?.hosts || []
    } catch (e) { if (accountCurrent(captured) && request === hostSequence && e.name !== 'AbortError') throw e }
  }
  async function refresh() {
    const captured = account()
    if (!captured.token || captured.owner == null) {
      reset(); serviceState.value = 'unauthorized'
      return { ok: false, state: 'unauthorized' }
    }
    refreshing.value = true
    try {
      const results = await Promise.allSettled([refreshHosts(), refreshList()])
      if (results.some(result => result.status === 'rejected')) {
        const failure = results.find(result => result.status === 'rejected').reason
        if (serviceState.value === 'idle' || serviceState.value === 'ready') {
          serviceState.value = failure?.status === 503 ? 'disabled' : failure?.status === 401 || failure?.status === 403 ? 'unauthorized' : 'unavailable'
          lastError.value = failure?.message || 'Terminal service unavailable'
        }
      }
      if (accountCurrent(captured)) {
        await refreshLocalSetup()
        if (enabledLocalObservationProducts(localSetup.value, captured.owner).length && !localWatchStop) await refreshLocalProcesses()
      }
      return { ok: serviceState.value === 'ready', state: serviceState.value, hosts: hosts.value, targets: targets.value }
    } finally { if (accountCurrent(captured)) refreshing.value = false }
  }
  async function registerHost(body) {
    const captured = account(); ++hostSequence // Invalidate host reads predating this registration.
    await terminalAPI.register(body, { token: captured.token })
    if (accountCurrent(captured)) await refreshHosts()
  }
  async function revokeHost(id) {
    const captured = account(); ++hostSequence
    await terminalAPI.revokeHost(id, { token: captured.token })
    if (accountCurrent(captured)) { await refreshHosts(); await refreshList(); await refreshDetail() }
  }
  function confirmation(action) {
    const state = pane.value, detail = state?.detail
    if (!detail || !mayIssueControl(detail, action)) return null
    return { account: account(), generation, targetId: detail.targetId, instanceId: detail.instanceId,
      hostEpoch: detail.hostEpoch, externalSessionId: detail.externalSessionId, targetGeneration: detail.targetGeneration,
      name: detail.name, hostName: detail.hostName, hostId: detail.hostId, action, input: action === 'send' ? state.draft : '',
      expectedTurnId: detail.activeTurnId, taskState: detail.taskState }
  }
  function confirmationCurrent(ticket) {
    const detail = pane.value?.detail
    return ticket && accountCurrent(ticket.account) && generation === ticket.generation && sameExternalTarget(ticket, detail) &&
      ticket.hostEpoch === detail.hostEpoch && ticket.targetGeneration === detail.targetGeneration &&
      ticket.expectedTurnId === detail.activeTurnId && ticket.taskState === detail.taskState &&
      selectedTargetBinding.value === bindingKey(detail) && mayIssueControl(detail, ticket.action)
  }
  function hasUnresolvedCommand(state) {
    const unresolved = new Set(['issuing', 'queued', 'dispatched', 'executing', 'unknown'])
    return unresolved.has(state?.pending?.state) ||
      (state?.pending?.state === 'accepted' && state.pending.body?.action === 'stop') ||
      state?.receipts?.some(receipt => unresolved.has(receipt.status) || (receipt.action === 'stop' && receipt.status === 'accepted'))
  }
  async function issue(ticket) {
    const state = pane.value
    if (!confirmationCurrent(ticket) || busy.value || hasUnresolvedCommand(state)) return false
    const options = { token: ticket.account.token }
    busy.value = true
    const requestId = globalThis.crypto.randomUUID()
    try {
      const binding = { hostEpoch: ticket.hostEpoch, externalSessionId: ticket.externalSessionId, instanceId: ticket.instanceId,
        targetGeneration: ticket.targetGeneration, action: ticket.action, expectedTurnId: ticket.expectedTurnId, confirmed: true }
      const grant = await terminalAPI.grant(ticket.targetId, binding, options)
      if (!confirmationCurrent(ticket)) return false
      const body = { ...binding, requestId, input: ticket.input, grantId: grant.grantId }
      state.pending = { requestId, body, state: 'issuing' }
      const receipt = await terminalAPI.command(ticket.targetId, body, options)
      if (state.pending?.requestId === requestId) state.pending.state = receipt.status
      if (!confirmationCurrent(ticket)) return false
      if (ticket.action === 'send' && state.draft === ticket.input) state.draft = ''
      await refreshDetail(); return true
    } catch (e) {
      if (state.pending?.requestId === requestId) { state.pending.state = 'unknown'; state.error = e.message }
      return false
    } finally { if (accountCurrent(ticket.account)) busy.value = false }
  }
  async function revokeSelectedGrant() {
    const target = selected.value, captured = account(), binding = selectedTargetBinding.value
    if (!target || !binding) return
    await terminalAPI.revoke(target.targetId, { token: captured.token })
    if (accountCurrent(captured) && sameExternalTarget(target, selected.value) && selectedTargetBinding.value === binding) await refreshDetail()
  }
  async function tick() {
    if (running || consumers < 1) return
    running = true
    try { await refreshList(); await refreshDetail() }
    finally { running = false; if (consumers > 0) timer = setTimeout(tick, 1500) }
  }
  function observe() {
    consumers++
    if (consumers === 1) {
      clearTimeout(timer); tick()
      if (typeof document !== 'undefined') document.addEventListener('visibilitychange', onVisibilityChange)
      if (isForeground()) { refreshLocalSetup(); refreshLocalProcesses() }
    }
    let disposed = false
    return () => {
      if (disposed) return
      disposed = true; consumers = Math.max(0, consumers - 1)
      if (!consumers) { clearTimeout(timer); abortReaders(); stopLocalDiscoveryWatch(); stopLocalPolling() }
    }
  }
  onScopeDispose(() => { selectionGate = null; consumers = 0; clearTimeout(timer); abortReaders(); stopLocalDiscoveryWatch(); stopLocalPolling(); clear() })
  return { targets, hosts, selected, selectedKey, pane, panes, error, busy, loading, refreshing, loaded, serviceState, lastError, lastCheckedAt,
    selectedTargetId, selectedTarget, selectedTargetBinding, targetEvents, eventsCursor, eventsGap, eventsHasMore, eventsLoading, eventsError,
    connectedHosts, localHosts, remoteHosts, onlineTargets, onlineCount, localTargets, remoteTargets, localConnected, remoteConnected,
    claudeTargets, claudeConnected, claudeUnsupportedReason, localMonitorActive, localObservationActive, groupedOnlineCli, groupedLocalCli, locationOfTarget,
    localProcesses, localSessions, liveLocalSessions, localDiscovery, localOnlineCount, localLiveSessionCount,
    localSetup, localSetupBusy, localProductAction, localSessionOpening, refreshLocalSetup, setupLocalObservation, revokeLocalObservation,
    select, selectTarget, setSelectGate, clear, reset, clearSelectedTargetEvents, refresh, refreshList, refreshLocalProcesses, refreshDetail, loadTargetEvents,
    loadMoreHistory, followLive, hasUnresolvedCommand, refreshHosts, registerHost, revokeHost,
    confirmation, confirmationCurrent, issue, revokeSelectedGrant, openLocalSession, cancelLocalSessionOpen, observe }
})
