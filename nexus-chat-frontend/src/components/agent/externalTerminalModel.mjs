export const CODEX_PROTOCOL_COMMIT = '9cba57fcb74d4c6fece8140ad4bc11ee0f7fc255'
export const CONTROL_SEMANTICS = Object.freeze({
  send: 'active-turn-steer', stop: 'interrupt-await-interrupted-event',
  reconnect: 'reattach-best-effort-observation-replay'
})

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
  if (!target || target.location !== 'remote' || target.kind !== 'codex' || target.connectionState !== 'connected' || target.unsupportedReason) return false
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
