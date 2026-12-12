export const SUMMARY_REQUEST = Object.freeze({
  summaryRangeType: 'LAST_N_MESSAGES',
  rangeValue: 80,
  outputStyle: 'BULLET',
  visibility: 'PRIVATE_ONLY'
})

export const TODO_EXTRACT_REQUEST = Object.freeze({
  summaryRangeType: 'LAST_N_MESSAGES',
  rangeValue: 24,
  visibility: 'PRIVATE_ONLY'
})

export const MAX_WORKBENCH_DRAFT_CHARS = 4000

export const TERMINAL_AGENT_RUN_STATES = Object.freeze(
  new Set(['interrupted', 'cancelled', 'limited', 'failed', 'partial', 'stop_requested', 'done', 'completed'])
)

export function isLivePendingAgentReply(msg, { lastReplyId, streaming, runState } = {}) {
  if (!streaming || !msg || msg.id == null || msg.id !== lastReplyId) return false
  if (msg.status !== 'streaming' || msg.content || msg.error) return false
  return !TERMINAL_AGENT_RUN_STATES.has(runState)
}

/**
 * Navigation/selection cancel predicate for Main.vue manual workbench handoff:
 * - Before destination is recorded (e.g. awaiting newSession): any route/chat/selection change cancels (prevents ABA).
 * - After destination is recorded: allow only the expected internal transition to AI view (empty or aiChatId, no directory selection).
 */
export function shouldCancelHandoffOnNavigation({
  destination,
  path,
  chatId,
  contactId,
  groupId,
  aiChatId = 'ai-assistant'
} = {}) {
  const expectedAiTransition =
    destination !== null &&
    destination !== undefined &&
    path === destination &&
    (!chatId || chatId === aiChatId) &&
    contactId == null &&
    groupId == null
  return !expectedAiTransition
}

const sameId = (a, b) => a != null && b != null && String(a) === String(b)
const nonEmptyId = value => (typeof value === 'string' || typeof value === 'number') && String(value).trim().length > 0

export function parseSummaryResult(data) {
  if (!data || typeof data !== 'object' || Array.isArray(data)) {
    return { ok: false, errorKey: 'chat.ai.errorInvalidOutput' }
  }
  if (typeof data.summary !== 'string' || !data.summary.trim()) {
    return { ok: false, errorKey: 'chat.ai.errorInvalidOutput' }
  }
  const participants = Array.isArray(data.participants)
    ? data.participants.filter(name => typeof name === 'string' && name.trim()).map(name => name.trim())
    : []
  const messageCount = Number.isInteger(data.messageCount) && data.messageCount >= 0 ? data.messageCount : null
  return {
    ok: true,
    status: 'ready',
    summary: data.summary.trim(),
    participants,
    messageCount
  }
}

export function parseTodoExtractResult(data) {
  if (!data || typeof data !== 'object' || Array.isArray(data) || !Array.isArray(data.todos)) {
    return { ok: false, errorKey: 'chat.ai.errorInvalidOutput' }
  }
  if (data.todos.length === 0) {
    return { ok: true, status: 'empty', todos: [] }
  }
  const todos = []
  for (const item of data.todos) {
    if (!item || typeof item !== 'object' || Array.isArray(item) || typeof item.task !== 'string' || !item.task.trim()) {
      return { ok: false, errorKey: 'chat.ai.errorInvalidOutput' }
    }
    todos.push({
      owner: typeof item.owner === 'string' && item.owner.trim() ? item.owner.trim() : '',
      task: item.task.trim(),
      dueAt: typeof item.dueAt === 'string' && item.dueAt.trim() ? item.dueAt.trim() : '',
      confidence: typeof item.confidence === 'number' && Number.isFinite(item.confidence) ? item.confidence : null
    })
  }
  return { ok: true, status: 'ready', todos }
}

export function mapChatAiErrorKey(error) {
  const status = error?.response?.status ?? error?.status
  const body = error?.response?.data
  const code = String(body?.code || error?.code || '')
  const reason = String(body?.details?.reason || body?.reason || '')
  const finishReason = String(body?.details?.finishReason || body?.finishReason || '')

  if (code === 'AGENT_PARAM_40001') {
    return reason === 'CONFIG' ? 'chat.ai.errorModelNotConfigured' : 'chat.ai.errorInvalidRequest'
  }
  if (status === 400 && reason === 'CONFIG') return 'chat.ai.errorModelNotConfigured'
  if (code === 'AGENT_AUTHZ_40301' || status === 403) return 'chat.ai.errorForbidden'
  if (code === 'AGENT_TIMEOUT_50401' || status === 504 || finishReason === 'timeout') return 'chat.ai.errorTimeout'
  if (code === 'AGENT_MODEL_50202' || status === 502 || finishReason === 'error' || finishReason === 'invalid_output') {
    return 'chat.ai.errorModelFailed'
  }
  return 'chat.ai.errorFailed'
}

export function isAbortError(error) {
  return error?.name === 'CanceledError' || error?.name === 'AbortError' || error?.code === 'ERR_CANCELED'
}

/**
 * Resolve scope target strictly from verified chat fields:
 * - GROUP -> chat.id
 * - DIRECT -> chat.contactId first; members fallback uses userId ?? id (verified in socialData.mjs)
 *   only when currentUserId is known and yields a single unambiguous peer. Never guesses an ID.
 */
export function resolveHandoffTargets(chat, currentUserId) {
  if (!chat || typeof chat !== 'object') return []
  const type = String(chat.type || '').toUpperCase()
  if (type === 'GROUP') {
    return nonEmptyId(chat.id) ? [{ type: 'group', id: chat.id }] : []
  }
  if (type !== 'DIRECT') return []
  if (nonEmptyId(chat.contactId) && !sameId(chat.contactId, currentUserId)) {
    return [{ type: 'contact', id: chat.contactId }]
  }
  if (currentUserId == null || !Array.isArray(chat.members)) return []
  const peerIds = []
  for (const member of chat.members) {
    const candidate = member?.userId ?? member?.id
    if (!nonEmptyId(candidate) || sameId(candidate, currentUserId)) continue
    if (!peerIds.some(existing => sameId(existing, candidate))) peerIds.push(candidate)
  }
  return peerIds.length === 1 ? [{ type: 'contact', id: peerIds[0] }] : []
}

export function filterAuthorizedScopeTargets(targets, resources) {
  if (!Array.isArray(targets) || !targets.length || !resources || typeof resources !== 'object') return []
  const contacts = Array.isArray(resources.contacts) ? resources.contacts : []
  const groups = Array.isArray(resources.groups) ? resources.groups : []
  return targets.filter(target => {
    const pool = target.type === 'group' ? groups : target.type === 'contact' ? contacts : []
    return pool.some(item => sameId(item?.id, target.id))
  })
}

export function truncateWorkbenchDraft(text) {
  return Array.from(String(text || '')).slice(0, MAX_WORKBENCH_DRAFT_CHARS).join('')
}

export function formatSummaryText(result) {
  return result?.summary ? String(result.summary).trim() : ''
}

export function formatTodosText(todos, labels = {}) {
  if (!Array.isArray(todos) || !todos.length) return ''
  const ownerPrefix = labels.owner || 'Owner'
  const duePrefix = labels.dueAt || 'Due'
  return todos.map((item, idx) => {
    const meta = []
    if (item.owner) meta.push(`${ownerPrefix}: ${item.owner}`)
    if (item.dueAt) meta.push(`${duePrefix}: ${item.dueAt}`)
    return meta.length ? `${idx + 1}. ${item.task} (${meta.join(' · ')})` : `${idx + 1}. ${item.task}`
  }).join('\n')
}

export function buildWorkbenchHandoff({ mode, chatName, result, labels = {} }) {
  const safeChatName = typeof chatName === 'string' && chatName.trim() ? chatName.trim() : (labels.fallbackChat || 'Chat')
  const modeLabel = mode === 'todos' ? (labels.todosTitle || 'Action Items') : (labels.summaryTitle || 'Summary')
  const title = `${safeChatName} · ${modeLabel}`.slice(0, 60)
  const body = mode === 'todos'
    ? formatTodosText(result?.todos, labels)
    : formatSummaryText(result)
  const lead = mode === 'todos'
    ? (labels.todosPromptLead || 'Follow up on extracted action items:')
    : (labels.summaryPromptLead || 'Continue working from this chat summary:')
  const draftText = truncateWorkbenchDraft(body ? `${lead}\n\n${body}` : lead)
  return { title, draftText }
}

/**
 * Execute post-mount workbench handoff strictly after AgentChatView's hydration finishes:
 * waitReady -> verify current -> workspace.select(sid) -> workspace.loadScope(sid) ->
 * setScope(scopeConfirmed=false) -> nextTick -> prefill(truncated draft).
 * Never calls confirmScope, saveScope, or sendMessage.
 */
export async function executeWorkbenchHandoff({
  sid,
  targets,
  draftText,
  waitReady,
  isCurrent,
  workspace,
  nextTick,
  prefill
}) {
  if (!sid || typeof isCurrent !== 'function' || !workspace) return false
  if (typeof waitReady === 'function') await waitReady()
  if (!isCurrent()) return false
  workspace.select(sid)
  await workspace.loadScope(sid)
  if (!isCurrent()) return false
  const verifiedTargets = filterAuthorizedScopeTargets(targets, workspace.scopeResources)
  workspace.setScope({
    targets: verifiedTargets,
    timeRange: workspace.scopeSelection.timeRange
  })
  if (typeof nextTick === 'function') await nextTick()
  if (!isCurrent()) return false
  if (typeof prefill === 'function') {
    const applied = prefill(truncateWorkbenchDraft(draftText))
    if (applied === false) return false
  }
  return true
}

/**
 * Split message text into plain text and closed fenced code blocks (```lang\n...\n```).
 * Returns null when there are no closed fenced code blocks so normal TEXT renders untouched.
 */
export function splitMessageCodeBlocks(content) {
  if (typeof content !== 'string' || !content.includes('```')) return null
  const fencePattern = /(^|\r?\n)```([^\n`]*)\r?\n([\s\S]*?)\r?\n```(?=\r?\n|$)/g
  const segments = []
  let lastIndex = 0
  let match
  while ((match = fencePattern.exec(content)) !== null) {
    const leadingNewline = match[1]
    const blockStart = match.index + leadingNewline.length
    if (blockStart > lastIndex) {
      segments.push({ type: 'text', text: content.slice(lastIndex, blockStart) })
    }
    segments.push({
      type: 'code',
      lang: match[2].trim(),
      code: match[3]
    })
    lastIndex = fencePattern.lastIndex
  }
  if (!segments.length) return null
  if (lastIndex < content.length) {
    segments.push({ type: 'text', text: content.slice(lastIndex) })
  }
  return segments
}

export async function copyToClipboard(text, clipboard = globalThis.navigator?.clipboard) {
  if (typeof text !== 'string' || !text.length) {
    throw new Error('Nothing to copy')
  }
  if (!clipboard || typeof clipboard.writeText !== 'function') {
    throw new Error('Clipboard API unavailable')
  }
  await clipboard.writeText(text)
  return true
}
