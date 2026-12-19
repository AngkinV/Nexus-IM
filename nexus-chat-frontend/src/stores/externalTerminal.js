import { defineStore } from 'pinia'
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useUserStore } from '@/stores/user'
import { terminalAPI } from '@/services/terminalApi'
import { sameExternalTarget, samePageBinding, mayIssueControl, createTerminalPane, resetTerminalPages,
  mergeTerminalPage } from '@/components/agent/externalTerminalModel.mjs'

export const useExternalTerminalStore = defineStore('external-terminal', () => {
  const user = useUserStore()
  const targets = ref([]), hosts = ref([]), selected = ref(null), error = ref(''), busy = ref(false)
  const panes = ref({})
  let generation = 0, listSequence = 0, hostSequence = 0, detailSequence = 0, historySequence = 0
  let timer = 0, consumers = 0, running = false
  const readers = new Set()
  const key = value => value ? `${value.targetId}:${value.instanceId}` : ''
  const selectedKey = computed(() => key(selected.value))
  const pane = computed(() => panes.value[selectedKey.value] || null)
  function ensurePane(target) { return panes.value[key(target)] ||= createTerminalPane(target) }
  function account() { return user.captureSession() }
  function accountCurrent(was) {
    const current = account()
    return was.revision === current.revision && was.owner === current.owner && was.token === current.token &&
      was.storedToken === current.storedToken && was.storedUser === current.storedUser && Boolean(current.token)
  }
  function abortReaders() { for (const c of readers) c.abort(); readers.clear() }
  async function read(fn) {
    const controller = new AbortController(); readers.add(controller)
    try { return await fn(controller.signal) } finally { readers.delete(controller) }
  }
  function select(target) {
    if (pane.value) pane.value.historyLoading = false
    ++generation; ++detailSequence; ++historySequence
    abortReaders() // GET transport only. Never sends a control/cancel command.
    selected.value = target ? { targetId: target.targetId, instanceId: target.instanceId } : null
    if (target) { ensurePane(target); refreshDetail().catch(() => {}) }
  }
  function clear() {
    ++generation; ++listSequence; ++hostSequence; ++detailSequence; ++historySequence
    abortReaders(); selected.value = null
    targets.value = []; hosts.value = []; panes.value = {}; error.value = ''; busy.value = false
  }
  watch(() => [user.currentUser?.id, user.token, user.captureSession().revision], clear, { flush: 'sync' })
  async function refreshList() {
    const captured = account(), request = ++listSequence
    if (!captured.token || captured.owner == null) return
    try {
      const data = await read(signal => terminalAPI.list({ token: captured.token, signal }))
      if (!accountCurrent(captured) || request !== listSequence) return
      targets.value = data.targets || []; error.value = ''
      const sameId = targets.value.find(t => t.targetId === selected.value?.targetId)
      if (sameId && !sameExternalTarget(sameId, selected.value)) select(sameId)
    } catch (e) { if (accountCurrent(captured) && request === listSequence && e.name !== 'AbortError') error.value = e.message }
  }
  async function refreshDetail() {
    const target = selected.value, captured = account(), ticket = generation, request = ++detailSequence
    if (!target || !captured.token) return
    const current = () => accountCurrent(captured) && ticket === generation && request === detailSequence && sameExternalTarget(target, selected.value)
    try {
      const detail = await read(signal => terminalAPI.detail(target.targetId, { token: captured.token, signal }))
      if (!current()) return
      if (!sameExternalTarget(detail, target)) { select(detail); return }
      const state = ensurePane(detail)
      if (!samePageBinding(state.detail, detail)) {
        ++historySequence; resetTerminalPages(state); state.historyLoading = false; state.draft = ''
        if (state.pending && !['accepted', 'rejected', 'interrupted'].includes(state.pending.state)) state.pending.state = 'unknown'
      }
      state.detail = detail
      const initial = !state.historyInitialized
      const page = await read(signal => terminalAPI.events(target.targetId, detail.hostEpoch, detail.instanceId,
        detail.targetGeneration, initial ? '' : state.liveCursorToken, { token: captured.token, signal }))
      if (!current() || !samePageBinding(state.detail, detail) || !mergeTerminalPage(state, page, { initial })) return
      const commands = await read(signal => terminalAPI.receipts(target.targetId, { token: captured.token, signal }))
      if (!current()) return
      state.receipts = (commands.receipts || []).filter(r => r.status === 'unknown' ||
        (r.instanceId === detail.instanceId && r.targetGeneration === detail.targetGeneration))
      const pendingReceipt = state.pending && state.receipts.find(r => r.requestId === state.pending.requestId)
      if (pendingReceipt) state.pending.state = pendingReceipt.status
      state.error = ''
    } catch (e) {
      if (current() && e.name !== 'AbortError') {
        const state = ensurePane(target); state.error = e.message
        state.detail = { ...state.detail, connectionState: 'unknown', capabilities: [] }
      }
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
      const data = await read(signal => terminalAPI.hosts({ token: captured.token, signal }))
      if (accountCurrent(captured) && request === hostSequence) hosts.value = data.hosts || []
    } catch (e) { if (accountCurrent(captured) && request === hostSequence && e.name !== 'AbortError') throw e }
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
      ticket.expectedTurnId === detail.activeTurnId && ticket.taskState === detail.taskState && mayIssueControl(detail, ticket.action)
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
    const target = selected.value, captured = account()
    if (!target) return
    await terminalAPI.revoke(target.targetId, { token: captured.token })
    if (accountCurrent(captured) && sameExternalTarget(target, selected.value)) await refreshDetail()
  }
  async function tick() {
    if (running || consumers < 1) return
    running = true
    try { await refreshList(); await refreshDetail() }
    finally { running = false; if (consumers > 0) timer = setTimeout(tick, 1500) }
  }
  function observe() {
    consumers++; if (consumers === 1) { clearTimeout(timer); tick() }
    let disposed = false
    return () => { if (disposed) return; disposed = true; consumers = Math.max(0, consumers - 1); if (!consumers) { clearTimeout(timer); abortReaders() } }
  }
  onScopeDispose(() => { consumers = 0; clearTimeout(timer); clear() })
  return { targets, hosts, selected, selectedKey, pane, panes, error, busy, select, clear, refreshList, refreshDetail,
    loadMoreHistory, followLive, hasUnresolvedCommand, refreshHosts, registerHost, revokeHost,
    confirmation, confirmationCurrent, issue, revokeSelectedGrant, observe }
})
