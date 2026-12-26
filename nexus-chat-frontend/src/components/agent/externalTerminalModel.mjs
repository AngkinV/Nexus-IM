export const CODEX_PROTOCOL_COMMIT = '9cba57fcb74d4c6fece8140ad4bc11ee0f7fc255'
export const CONTROL_SEMANTICS = Object.freeze({
  send: 'active-turn-steer', stop: 'interrupt-await-interrupted-event',
  reconnect: 'reattach-best-effort-observation-replay'
})

export const LOCAL_CLI_KINDS = Object.freeze(['claude-code', 'codex', 'pi-cli'])
const LOCAL_SOURCES = Object.freeze({ 'claude-code': 'claude-hook', 'pi-cli': 'pi-monitor', codex: 'codex-hook' })
const LOCAL_UUID = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const LOCAL_SESSION_ID = /^[A-Za-z0-9](?:[A-Za-z0-9_.:-]{0,158}[A-Za-z0-9])?$/
const PI_LIVE_EVENTS = new Set(['session_start', 'agent_start', 'agent_settled', 'turn_start', 'turn_end',
  'tool_execution_start', 'tool_execution_update', 'tool_execution_end'])
export const localMetadataPath = value => typeof value === 'string' && value.startsWith('/') &&
  value.length <= 4096 && !/[\x00-\x1f\x7f]/.test(value)

// Never key a local session by product name, PID alone, or a remote Terminal TargetView.
export function localSessionKey(session) {
  return session && LOCAL_CLI_KINDS.includes(session.agentKind) && typeof session.sessionId === 'string' && LOCAL_SESSION_ID.test(session.sessionId) &&
    typeof session.instanceId === 'string' && LOCAL_UUID.test(session.instanceId) &&
    Number.isSafeInteger(session.lifecycleGeneration) && session.lifecycleGeneration > 0
    ? JSON.stringify([session.agentKind, session.sessionId, session.instanceId, session.lifecycleGeneration]) : ''
}
export function isLiveLocalSession(session) {
  return Boolean(localSessionKey(session) && session.lifecycle === 'live' && session.processAlive === true &&
    session.observationOnly === true && Object.hasOwn(LOCAL_SOURCES, session.agentKind) && LOCAL_SOURCES[session.agentKind] === session.source &&
    typeof session.id === 'string' && /^[a-f0-9]{64}$/.test(session.id) &&
    (session.agentKind === 'claude-code' || session.agentKind === 'codex' ? session.event === 'SessionStart' : PI_LIVE_EVENTS.has(session.event)) &&
    typeof session.startedAt === 'string' && Number.isFinite(Date.parse(session.startedAt)) &&
    typeof session.observedAt === 'string' && Date.parse(session.observedAt) >= Date.parse(session.startedAt) &&
    typeof session.processId === 'string' && /^[1-9][0-9]*@[0-9]+\.[0-9]{1,9}$/.test(session.processId))
}
export function runningLocalSessions(sessions, enabledProducts) {
  if (!Array.isArray(sessions) || !Array.isArray(enabledProducts)) return []
  const candidates = sessions.filter(session => session && enabledProducts.includes(session.agentKind) && localSessionKey(session))
  const counts = new Map()
  const activeProcesses = new Map()
  for (const session of candidates) counts.set(localSessionKey(session), (counts.get(localSessionKey(session)) || 0) + 1)
  const live = candidates.filter(isLiveLocalSession)
  for (const session of live) {
    const identity = JSON.stringify([session.agentKind, session.processId])
    activeProcesses.set(identity, (activeProcesses.get(identity) || 0) + 1)
  }
  // Conflicting live/ended rows are also ambiguous, not a reason to invent a surviving process.
  return live.filter(session => counts.get(localSessionKey(session)) === 1 &&
    activeProcesses.get(JSON.stringify([session.agentKind, session.processId])) === 1)
}
export function localSessionOpenMode(session) {
  return session && LOCAL_CLI_KINDS.includes(session.agentKind) ? 'focus_existing_terminal' : ''
}
export function localSessionResumeReason(session, { setup, accountId, discoveryEpoch, platform, bridgeAvailable } = {}) {
  if (!isLiveLocalSession(session)) return 'LOCAL_SESSION_NOT_RUNNING'
  if (!bridgeAvailable) return 'LOCAL_SESSION_BRIDGE_REQUIRED'
  if (platform !== 'darwin') return 'LOCAL_SESSION_TERMINAL_UNSUPPORTED_PLATFORM'
  if (!setup?.authorized || setup.status !== 'ready' || setup.observationOnly !== true || setup.accountId !== String(accountId) ||
      !LOCAL_UUID.test(setup.authorizationEpoch || '') || setup.authorizationEpoch !== discoveryEpoch) return 'LOCAL_SESSION_AUTHORIZATION_CHANGED'
  if (setup.nativeHelperStatus !== 'ready') return 'LOCAL_SESSION_NATIVE_HELPER_UNAVAILABLE'
  const product = setup.products?.[session.agentKind]
  if (!product?.available || !product.installed || product.status !== 'installed' ||
      Object.hasOwn(setup.installErrors || {}, session.agentKind) ||
      (setup.selectedProducts !== undefined && (!Array.isArray(setup.selectedProducts) || !setup.selectedProducts.includes(session.agentKind)))) return 'LOCAL_SESSION_PRODUCT_UNSUPPORTED'
  if (product.workspaceBinding !== true) return 'LOCAL_SESSION_WORKSPACE_CONSENT_REQUIRED'
  if (product.terminalFocus !== true) return 'LOCAL_SESSION_TERMINAL_FOCUS_CONSENT_REQUIRED'
  if (!/^\/dev\/ttys\d+$/.test(session.controllingTty || '')) return 'LOCAL_SESSION_PROCESS_UNVERIFIED'
  if (!localMetadataPath(session.cwd)) return 'LOCAL_SESSION_WORKSPACE_UNAVAILABLE'
  return ''
}

export function resetHostRegistrationDraft(state) {
  Object.assign(state, { hostsOpen: false, revokeOpen: false, revokeTicket: null,
    hostId: '', hostName: '', location: 'remote', confirmed: false, hostBusy: false, hostError: '' })
  return state
}

export function sameExternalTarget(a, b) {
  return Boolean(a && b && a.targetId && a.instanceId &&
    String(a.targetId) === String(b.targetId) && String(a.instanceId) === String(b.instanceId))
}

export function samePageBinding(a, b) {
  return Boolean(sameExternalTarget(a, b) && a.hostEpoch && a.hostEpoch === b.hostEpoch &&
    Number.isSafeInteger(a.targetGeneration) && a.targetGeneration === b.targetGeneration)
}

export function requestStillCurrent(ticket, state) {
  return Boolean(ticket && state && ticket.owner === state.owner && ticket.token === state.token &&
    ticket.revision === state.revision && ticket.selectionGeneration === state.selectionGeneration &&
    ticket.targetId === state.targetId && ticket.instanceId === state.instanceId)
}

export function mayIssueControl(target, action) {
  if (!target || target.observationOnly === true || !['local', 'remote'].includes(target.location) ||
      target.kind !== 'codex' || target.connectionState !== 'connected' || target.unsupportedReason) return false
  if (target.protocolCommit !== CODEX_PROTOCOL_COMMIT || target.controlSemantics?.[action] !== CONTROL_SEMANTICS[action]) return false
  if (!Array.isArray(target.capabilities) || !target.capabilities.includes(action)) return false
  if (action === 'send' || action === 'stop') return target.taskState === 'running' && Boolean(target.activeTurnId)
  return action === 'reconnect' && ['unknown', 'idle', 'completed', 'interrupted', 'failed'].includes(target.taskState) && !target.activeTurnId
}

export function shouldCancelOnSelectionChange() { return false }

export function resetTerminalPages(state) {
  Object.assign(state, { events: [], liveCursor: 0, liveCursorToken: '', historyCursor: 0, historyCursorToken: '',
    historyInitialized: false, historyLoading: false, historyHasMore: false, liveHasMore: false,
    gap: false, unread: 0, follow: true, scrollTop: 0 })
}

export function createTerminalPane(detail) {
  const state = { detail, draft: '', receipts: [], pending: null, error: '' }
  resetTerminalPages(state)
  return state
}

export function canFollowTerminal(state) {
  return Boolean(state?.follow && !state.historyHasMore && !state.liveHasMore)
}

export function mergeTerminalPage(state, page, { history = false, initial = false } = {}) {
  if (!samePageBinding(state.detail, page) || typeof page.nextCursor !== 'string' ||
      !Number.isSafeInteger(page.cursor) || page.cursor < 0 || !Array.isArray(page.events) ||
      page.events.some(event => event.instanceId !== state.detail.instanceId ||
        !Number.isSafeInteger(event.cursor) || event.cursor < 1 || event.cursor > page.cursor)) return false
  const previousCursor = history ? state.historyCursor : state.liveCursor
  if (!initial && page.cursor < previousCursor) return false
  const existing = new Set(state.events.map(event => event.cursor))
  const added = page.events.filter(event => !existing.has(event.cursor) && (existing.add(event.cursor), true))
  state.events.push(...added)
  state.events.sort((a, b) => a.cursor - b.cursor)
  if (history || initial) {
    state.historyCursor = page.cursor; state.historyCursorToken = page.nextCursor
    state.historyHasMore = Boolean(page.hasMore) || page.cursor < state.liveCursor
    state.historyInitialized = true
    if (state.historyHasMore || history) state.follow = false
  }
  if (!history || initial) {
    state.liveCursor = page.cursor; state.liveCursorToken = page.nextCursor
    state.liveHasMore = Boolean(page.hasMore)
    // Polling never moves the user's history cursor or viewport. A reader may opt back into live output.
    if (!state.follow && state.historyCursor < page.cursor) state.historyHasMore = true
    if (!canFollowTerminal(state)) state.unread += added.length
  }
  state.gap ||= Boolean(page.gap)
  if (state.events.length > 256) {
    state.events.splice(0, state.events.length - 256)
    state.gap = true
  }
  return true
}
