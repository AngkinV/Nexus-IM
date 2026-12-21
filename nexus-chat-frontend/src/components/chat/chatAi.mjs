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

const chatAiFailure = (message, reason = 'CONFIG') => Object.assign(new Error(message), {
  code: 'AGENT_PARAM_40001', reason
})

const isProviderRevision = value => typeof value === 'string' && value.length === 64 && /^[a-fA-F0-9]{64}$/.test(value)

/** Resolve only the current account's existing chat-channel list. Never substitute
 * a different default for an explicitly selected channel, or copy credentials. */
export function resolveChatAiProvider(channels, selectedProviderId = null) {
  const rows = (Array.isArray(channels) ? channels : []).filter(p => p && (!p.purpose || p.purpose === 'chat'))
  const explicit = selectedProviderId != null
  if (explicit && !isValidServerMessageId(selectedProviderId)) throw chatAiFailure('Invalid selected model channel', 'INVALID_REQUEST')
  const defaults = rows.filter(p => p.isDefault === true || p.default === true)
  const channel = explicit ? rows.find(p => String(p.id) === String(selectedProviderId)) : defaults.length === 1 ? defaults[0] : null
  if (!channel || !isValidServerMessageId(channel.id)) throw chatAiFailure(
    explicit ? 'Selected chat model channel is unavailable' : 'No default chat model channel configured', explicit ? 'PERMISSION' : 'CONFIG')
  const model = typeof channel.defaultModel === 'string' ? channel.defaultModel.trim() : ''
  if (!model) throw chatAiFailure('Selected chat channel has no model', 'CONFIG')
  const providerRevision = channel.revision
  if (!isProviderRevision(providerRevision)) throw chatAiFailure('Selected chat channel has no valid public configuration revision', 'CONFIG')
  return Object.freeze({
    providerId: Number(channel.id), providerRevision,
    key: JSON.stringify([Number(channel.id), channel.purpose || 'chat', channel.provider || '',
      channel.apiFormat || '', channel.baseUrl || '', model, providerRevision])
  })
}

export function buildChatAiRequest(mode, { providerId, expectedProviderRevision, targetMessageId, tone, length } = {}) {
  if (!isValidServerMessageId(providerId)) throw chatAiFailure('A current chat model channel is required')
  if (!isProviderRevision(expectedProviderRevision)) throw chatAiFailure('A public chat-model configuration revision is required', 'CONFIG')
  const payload = mode === 'summary' ? { ...SUMMARY_REQUEST } : mode === 'todos' ? { ...TODO_EXTRACT_REQUEST }
    : mode === 'reply' ? buildReplySuggestRequest(targetMessageId, { tone, length }) : null
  if (!payload) throw chatAiFailure('Invalid chat action or reply target', 'INVALID_REQUEST')
  return Object.freeze({ ...payload, providerId: Number(providerId), expectedProviderRevision })
}

/** Immutable send/retry intent. No scope consent, grant, write or publish fields. */
export function captureChatAiRequest({ owner, chatId, mode, provider, options = {}, sessionRevision, path, navigation, selectedProviderId } = {}) {
  if (!isValidServerMessageId(owner) || !isValidServerMessageId(chatId) || !provider?.key) throw chatAiFailure('Chat request identity is unavailable', 'INVALID_REQUEST')
  if (!isProviderRevision(provider.providerRevision)) throw chatAiFailure('Captured chat-model configuration revision is unavailable', 'CONFIG')
  return Object.freeze({ owner: String(owner), chatId: Number(chatId), mode,
    providerId: provider.providerId, providerRevision: provider.providerRevision, providerKey: provider.key,
    selectedProviderId: selectedProviderId == null ? null : String(selectedProviderId),
    sessionRevision, path, navigation,
    payload: buildChatAiRequest(mode, { ...options, providerId: provider.providerId, expectedProviderRevision: provider.providerRevision }) })
}

export function isChatAiRetryCurrent(snapshot, { owner, chatId, sessionRevision, path, navigation, selectedProviderId, provider } = {}) {
  return Boolean(snapshot && isProviderRevision(snapshot.providerRevision)
    && snapshot.payload?.expectedProviderRevision === snapshot.providerRevision
    && String(owner) === snapshot.owner && String(chatId) === String(snapshot.chatId)
    && sessionRevision === snapshot.sessionRevision && path === snapshot.path && navigation === snapshot.navigation
    && (selectedProviderId == null ? null : String(selectedProviderId)) === snapshot.selectedProviderId
    && provider?.providerId === snapshot.providerId && provider?.providerRevision === snapshot.providerRevision
    && provider?.key === snapshot.providerKey)
}

/** Verify the server's Mode B projection against this exact local request.
 * Derive counts from unique typed message IDs; null/missing is never zero. */
export function verifyChatAiReadEvidence(data, snapshot) {
  const evidence = data?.readEvidence
  const operation = { summary: 'CHAT_SUMMARY', todos: 'TODO_EXTRACT', reply: 'REPLY_SUGGEST' }[snapshot?.mode]
  if (!snapshot || !isProviderRevision(snapshot.providerRevision)
    || snapshot.payload?.expectedProviderRevision !== snapshot.providerRevision
    || data?.providerId !== snapshot.providerId || data?.providerRevision !== snapshot.providerRevision
    || !evidence || typeof evidence !== 'object'
    || evidence.operationType !== operation || String(evidence.actorUserId) !== snapshot.owner
    || evidence.chatId !== snapshot.chatId || typeof evidence.actorUserId !== 'number' || !isValidServerMessageId(evidence.actorUserId)
    || typeof evidence.sessionGeneration !== 'number' || !isValidServerMessageId(evidence.sessionGeneration) || typeof evidence.scopeKey !== 'string'
    || !/^[a-f0-9]{64}$/.test(evidence.scopeKey) || typeof evidence.sessionId !== 'string' || !evidence.sessionId
    || typeof evidence.runId !== 'string' || !/^[A-Za-z0-9_-]{8,64}$/.test(evidence.runId)
    || !Array.isArray(evidence.messageIds) || !Array.isArray(evidence.successfulCallIds) || !evidence.successfulCallIds.length
    || evidence.messageIds.some(id => typeof id !== 'number' || !isValidServerMessageId(id))
    || evidence.successfulCallIds.some(id => typeof id !== 'string' || !/^[A-Za-z0-9_.:-]{1,128}$/.test(id))) return { ok: false }
  const ids = new Set(evidence.messageIds)
  if (ids.size !== evidence.messageIds.length || ids.size > 200
    || new Set(evidence.successfulCallIds).size !== evidence.successfulCallIds.length) return { ok: false }
  if (snapshot.mode === 'reply') {
    const target = snapshot.payload.targetMessageId
    if (data.targetMessageId !== target || evidence.targetMessageId !== target || ids.size !== 1 || !ids.has(target)) return { ok: false }
  } else if (evidence.targetMessageId != null || data.messageCount !== ids.size) return { ok: false }
  return { ok: true, messageCount: ids.size, readEvidence: evidence }
}

export const MAX_WORKBENCH_DRAFT_CHARS = 4000
const MAX_TASK_TITLE_CHARS = 240
const MAX_TASK_DETAIL_CHARS = 1000
const MAX_TASK_OWNER_CHARS = 120
const MAX_TASK_DUE_AT_CHARS = 64

export function isValidServerMessageId(id) {
  if (typeof id === 'number') return Number.isSafeInteger(id) && id > 0
  if (typeof id === 'string' && /^\d+$/.test(id.trim())) {
    const parsed = Number(id.trim())
    return Number.isSafeInteger(parsed) && parsed > 0
  }
  return false
}

export function buildReplySuggestRequest(targetMessageId, { tone = 'PROFESSIONAL', length = 'SHORT' } = {}) {
  if (!isValidServerMessageId(targetMessageId)) return null
  return {
    targetMessageId: Number(targetMessageId),
    tone,
    length,
    visibility: 'PRIVATE_ONLY'
  }
}

export function pickReplySuggestTarget(messages, replyTo = null) {
  if (replyTo && !replyTo.isRecalled && isValidServerMessageId(replyTo.id)) {
    return Number(replyTo.id)
  }
  if (!Array.isArray(messages) || !messages.length) return null
  let fallback = null
  for (let i = messages.length - 1; i >= 0; i--) {
    const msg = messages[i]
    if (!msg || msg.isRecalled || msg.type !== 'TEXT' || !isValidServerMessageId(msg.id)) continue
    if (!msg.isSelf) return Number(msg.id)
    if (fallback === null) fallback = Number(msg.id)
  }
  return fallback
}

export function parseReplySuggestResult(data) {
  if (!data || typeof data !== 'object' || Array.isArray(data)) {
    return { ok: false, errorKey: 'chat.ai.errorInvalidOutput' }
  }
  const draft = typeof data.draft === 'string' ? data.draft.trim() : ''
  const seen = new Set(draft ? [draft] : [])
  const alternatives = []
  if (Array.isArray(data.alternatives)) {
    for (const raw of data.alternatives) {
      if (typeof raw !== 'string') continue
      const text = raw.trim()
      if (!text || seen.has(text)) continue
      seen.add(text)
      alternatives.push(text)
    }
  }
  const suggestions = draft ? [draft, ...alternatives] : alternatives
  if (!suggestions.length) {
    return { ok: false, errorKey: 'chat.ai.errorInvalidOutput' }
  }
  return { ok: true, status: 'ready', draft, alternatives, suggestions }
}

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
  aiChatId = 'ai-assistant',
  internalTicket = null,
  activeTicket = null,
  startPath = null,
  startChatId = null
} = {}) {
  const isOwnTransition =
    internalTicket !== null &&
    internalTicket !== undefined &&
    internalTicket === activeTicket &&
    destination !== null &&
    destination !== undefined
  if (isOwnTransition) {
    const onStartOrDest = path === destination || (startPath !== null && path === startPath)
    const validChat =
      !chatId ||
      chatId === aiChatId ||
      (startChatId !== null && String(chatId) === String(startChatId))
    if (onStartOrDest && validChat) return false
  }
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
  const readCount = Number.isInteger(data.messageCount) && data.messageCount >= 0 ? { messageCount: data.messageCount } : {}
  if (data.todos.length === 0) {
    return { ok: true, status: 'empty', todos: [], ...readCount }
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
  return { ok: true, status: 'ready', todos, ...readCount }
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

export function redactChatAiDiagnostic(value) {
  if (typeof value !== 'string') return ''
  return value
    .replace(/\b(?:Bearer|Basic)\s+[A-Za-z0-9._~+/=-]+/gi, '[redacted]')
    .replace(/\b(?:sk-[A-Za-z0-9_-]+|AIza[A-Za-z0-9_-]+|gh[pousr]_[A-Za-z0-9_]+)/gi, '[redacted]')
    .replace(/\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+/g, '[redacted]')
    .replace(/((?:api[_-]?key|access[_-]?token|refresh[_-]?token|token|password|secret|authorization)(?:["']\s*)?\s*[=:]\s*)(?:"[^"]*"|'[^']*'|[^\s,;&]+)/gi, '$1[redacted]')
    .replace(/https?:\/\/[^\s<>]+/gi, '[endpoint]')
    .replace(/[\u0000-\u001f\u007f]/g, ' ').trim().slice(0, 300)
}

const CHAT_AI_MODEL_REASONS = new Set(['AUTH', 'PERMISSION', 'MODEL_NOT_FOUND', 'NOT_FOUND', 'CONFIG', 'CONFIG_CHANGED',
  'TIMEOUT', 'RATE_LIMIT', 'CONTEXT_LENGTH', 'BAD_REQUEST', 'NETWORK', 'UPSTREAM', 'CONTENT_FILTER',
  'OUTPUT_LIMIT', 'EMPTY_RESPONSE', 'INCOMPLETE', 'INVALID_RESPONSE'])

/** Preserve structured server reasons with defense-in-depth redaction. Unknown
 * local errors never display raw transport/stack text or credentials. */
export function describeChatAiError(error) {
  const body = error?.response?.data && typeof error.response.data === 'object' ? error.response.data : error || {}
  const details = body.details && typeof body.details === 'object' ? body.details : {}
  const code = typeof body.code === 'string' && /^[A-Z][A-Z0-9_]{0,80}$/.test(body.code) ? body.code : ''
  const reason = typeof (details.reason ?? body.reason) === 'string' ? details.reason ?? body.reason : ''
  const finish = typeof (details.finishReason ?? body.finishReason) === 'string' ? details.finishReason ?? body.finishReason : ''
  const status = error?.response?.status ?? error?.status ?? details.upstreamStatus
  const retry = details.retryAfterSeconds ?? body.retryAfterSeconds
  const known = Boolean(code && (/^AGENT_[A-Z]+_[0-9]{5}$/.test(code) || CHAT_AI_MODEL_REASONS.has(code)))
  const message = known ? redactChatAiDiagnostic(body.message) : ''
  const outputError = known ? redactChatAiDiagnostic(details.outputError ?? body.outputError) : ''
  return {
    key: CHAT_AI_MODEL_REASONS.has(reason) ? 'modelError.' + reason : mapChatAiErrorKey(error),
    message, outputError,
    detail: [known ? code : '', CHAT_AI_MODEL_REASONS.has(reason) || ['SOURCE_READ_REQUIRED', 'SCOPE_REVOKED', 'INVALID_REQUEST'].includes(reason) ? reason : '',
      Number.isInteger(status) && status >= 100 && status <= 599 ? 'HTTP ' + status : '',
      ['stop', 'tool_calls', 'length', 'timeout', 'content_filter', 'max_iterations', 'invalid_output', 'error', 'cancelled', 'limited'].includes(finish) ? finish : ''].filter(Boolean).join(' · '),
    retryAfterSeconds: typeof retry === 'number' && Number.isFinite(retry) && retry > 0 ? retry : null
  }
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

const clipChars = (text, max) => Array.from(String(text || '').trim()).slice(0, max).join('')

function fnv1aHex(input) {
  let h1 = 0x811c9dc5
  let h2 = 0x811c9dc5 ^ 0x9e3779b9
  const str = String(input || '')
  for (let i = 0; i < str.length; i++) {
    const code = str.charCodeAt(i)
    h1 = Math.imul(h1 ^ code, 0x01000193)
    h2 = Math.imul(h2 ^ ((code + i) & 0xffff), 0x01000193)
  }
  return `${(h1 >>> 0).toString(16).padStart(8, '0')}${(h2 >>> 0).toString(16).padStart(8, '0')}`
}

export function buildSyncSourceKey({ chatId, mode, result }) {
  const safeChat = String(chatId ?? 'chat').replace(/[^A-Za-z0-9_-]/g, '_').slice(0, 32)
  const safeMode = mode === 'todos' ? 'todos' : 'summary'
  const fingerprint = safeMode === 'todos'
    ? JSON.stringify((result?.todos || []).map(item => [item.task || '', item.owner || '', item.dueAt || '']))
    : String(result?.summary || '')
  return `chat_${safeChat}_${safeMode}_${fnv1aHex(fingerprint)}`
}

export function buildSyncAttachmentMarkdown({ mode, chatName, result, labels = {} }) {
  const safeChatName = typeof chatName === 'string' && chatName.trim() ? chatName.trim() : (labels.fallbackChat || 'Chat')
  const modeLabel = mode === 'todos' ? (labels.todosTitle || 'Action Items') : (labels.summaryTitle || 'Summary')
  const lines = [`# ${safeChatName} · ${modeLabel}`, '']
  if (mode === 'todos') {
    const todos = Array.isArray(result?.todos) ? result.todos : []
    const ownerPrefix = labels.owner || 'Owner'
    const duePrefix = labels.dueAt || 'Due'
    todos.forEach((item, idx) => {
      const meta = []
      if (item.owner) meta.push(`${ownerPrefix}: ${item.owner}`)
      if (item.dueAt) meta.push(`${duePrefix}: ${item.dueAt}`)
      lines.push(meta.length ? `${idx + 1}. [ ] ${item.task} (${meta.join(' · ')})` : `${idx + 1}. [ ] ${item.task}`)
    })
  } else {
    lines.push(formatSummaryText(result))
  }
  return `${lines.join('\n')}\n`
}

export function buildSyncAttachmentFile({ chatId, mode, chatName, result, labels = {} }) {
  const markdown = buildSyncAttachmentMarkdown({ mode, chatName, result, labels })
  const safeChat = String(chatId ?? 'chat').replace(/[^A-Za-z0-9_-]/g, '_').slice(0, 32)
  const fileName = `chat-${mode === 'todos' ? 'todos' : 'summary'}-${safeChat}.md`
  if (typeof File === 'function') {
    return new File([markdown], fileName, { type: 'text/markdown;charset=utf-8' })
  }
  const blob = new Blob([markdown], { type: 'text/markdown;charset=utf-8' })
  blob.name = fileName
  return blob
}

export function buildSyncTaskItems({ mode, chatName, result, labels = {} }) {
  if (mode !== 'todos' || !Array.isArray(result?.todos) || !result.todos.length) return []
  const safeChatName = typeof chatName === 'string' && chatName.trim() ? chatName.trim() : (labels.fallbackChat || 'Chat')
  const sourceDetail = clipChars(`${labels.sourcePrefix || 'Source'}: ${safeChatName}`, MAX_TASK_DETAIL_CHARS)
  return result.todos.map(item => {
    const entry = {
      title: clipChars(item.task, MAX_TASK_TITLE_CHARS),
      detail: sourceDetail,
      status: 'pending',
      scheduleConfirmed: false
    }
    const owner = clipChars(item.owner, MAX_TASK_OWNER_CHARS)
    const dueAt = clipChars(item.dueAt, MAX_TASK_DUE_AT_CHARS)
    if (owner) entry.owner = owner
    if (dueAt) entry.dueAt = dueAt
    return entry
  })
}

const ISO_OFFSET_DATETIME_RE = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2})(?:\.(\d{1,9}))?)?(Z|([+-])(\d{2}):(\d{2}))$/
const LOCAL_DATETIME_RE = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2}))?$/

function isValidCalendarDate(year, month, day) {
  if (month < 1 || month > 12 || day < 1 || day > 31) return false
  const probe = new Date(Date.UTC(year, month - 1, day))
  return probe.getUTCFullYear() === year && probe.getUTCMonth() === month - 1 && probe.getUTCDate() === day
}

export function isValidTaskDueAt(value) {
  if (typeof value !== 'string') return false
  const trimmed = value.trim()
  if (!trimmed || trimmed.length > MAX_TASK_DUE_AT_CHARS) return false
  const dtMatch = ISO_OFFSET_DATETIME_RE.exec(trimmed)
  if (!dtMatch) return false
  const [, y, mo, d, h, mi, s = '0', , tz, , offH, offM] = dtMatch
  if (!isValidCalendarDate(Number(y), Number(mo), Number(d))) return false
  if (Number(h) > 23 || Number(mi) > 59 || Number(s) > 59) return false
  if (tz !== 'Z') {
    const oh = Number(offH), om = Number(offM)
    if (oh > 18 || om > 59 || (oh === 18 && om > 0)) return false
  }
  return !Number.isNaN(Date.parse(trimmed))
}

export function isTaskScheduleConfirmed(task) {
  return Boolean(task?.scheduleConfirmed && isValidTaskDueAt(task?.dueAt))
}

export function toDateTimeLocalInput(dueAt) {
  if (!isValidTaskDueAt(dueAt)) return ''
  const parsed = new Date(dueAt.trim())
  if (Number.isNaN(parsed.getTime())) return ''
  const pad = n => String(n).padStart(2, '0')
  return `${parsed.getFullYear()}-${pad(parsed.getMonth() + 1)}-${pad(parsed.getDate())}T${pad(parsed.getHours())}:${pad(parsed.getMinutes())}`
}

export function localInputToIsoInstant(localValue) {
  if (typeof localValue !== 'string') return null
  const trimmed = localValue.trim()
  const match = LOCAL_DATETIME_RE.exec(trimmed)
  if (!match) return null
  const y = Number(match[1]), mo = Number(match[2]), d = Number(match[3])
  const h = Number(match[4]), mi = Number(match[5]), s = Number(match[6] || '0')
  if (!isValidCalendarDate(y, mo, d) || h > 23 || mi > 59 || s > 59) return null
  const parsed = new Date(y, mo - 1, d, h, mi, s, 0)
  if (
    Number.isNaN(parsed.getTime()) ||
    parsed.getFullYear() !== y ||
    parsed.getMonth() !== mo - 1 ||
    parsed.getDate() !== d ||
    parsed.getHours() !== h ||
    parsed.getMinutes() !== mi
  ) return null
  return parsed.toISOString()
}

export function formatTaskDueAt(dueAt) {
  if (typeof dueAt !== 'string' || !dueAt.trim()) return ''
  const trimmed = dueAt.trim()
  if (!isValidTaskDueAt(trimmed)) return trimmed
  const parsed = new Date(trimmed)
  if (Number.isNaN(parsed.getTime())) return trimmed
  const pad = n => String(n).padStart(2, '0')
  return `${parsed.getFullYear()}-${pad(parsed.getMonth() + 1)}-${pad(parsed.getDate())} ${pad(parsed.getHours())}:${pad(parsed.getMinutes())}`
}

export function summarizeTaskProgress(tasks) {
  const list = Array.isArray(tasks) ? tasks : []
  const total = list.length
  const done = list.filter(item => item?.status === 'done').length
  const percent = total > 0 ? Math.round((done / total) * 100) : 0
  return { total, done, percent }
}

/**
 * Sync an extracted private chat summary/todo result to a real workbench session:
 * - Reuses existing session & attachment for the same sourceKey (no duplicate sessions on retry/repeat).
 * - Uploads full untruncated context as an in-memory File via multipart attachments API.
 * - Creates structured tasks via idempotent POST /tasks (sourceKey) and reads back authoritative tasks.
 * - Preserves partial state on failure so the user can retry idempotently.
 */
export async function syncChatResultToWorkbench({
  chatId,
  chatName,
  mode,
  title,
  result,
  labels = {},
  existing = null,
  ensureSyncSession = null,
  createSession = null,
  uploadAttachment,
  createTasksFromItems,
  listTasks,
  isCurrent
}) {
  if (typeof isCurrent !== 'function' || !isCurrent()) {
    return { ok: false, aborted: true, state: existing || null, serverTasks: null }
  }
  const sourceKey = buildSyncSourceKey({ chatId, mode, result })
  const reusable = existing && existing.sourceKey === sourceKey ? existing : null
  const state = {
    sourceKey,
    sid: reusable?.sid || null,
    attachment: reusable?.attachment || null,
    tasks: Array.isArray(reusable?.tasks) ? reusable.tasks.map(item => ({ ...item })) : []
  }
  let serverTasks = null

  if (!state.sid) {
    try {
      if (typeof ensureSyncSession === 'function') {
        const ensured = await ensureSyncSession({ chatId, sourceKey, title })
        if (ensured?.sessionId) {
          state.sid = ensured.sessionId
          if (ensured.attachment?.id) {
            state.attachment = {
              id: ensured.attachment.id,
              fileName: ensured.attachment.fileName || ''
            }
          }
          if (Array.isArray(ensured.tasks)) {
            serverTasks = ensured.tasks.map(task => ({ ...task }))
            state.tasks = serverTasks.filter(task => task?.sourceKey === sourceKey)
          }
        }
        if (!isCurrent()) return { ok: false, aborted: true, state, serverTasks }
        if (!state.sid) throw new Error('Missing workbench session ID')
      } else {
        const sid = await createSession(title)
        if (sid) state.sid = sid
        if (!isCurrent()) return { ok: false, aborted: true, state, serverTasks }
        if (!state.sid) throw new Error('Missing workbench session ID')
      }
    } catch (error) {
      return { ok: false, aborted: false, step: 'session', error, state, serverTasks }
    }
  }

  if (!state.attachment?.id) {
    try {
      const file = buildSyncAttachmentFile({ chatId, mode, chatName, result, labels })
      const stored = await uploadAttachment(state.sid, file, { sourceKey })
      if (stored?.id) {
        state.attachment = { id: stored.id, fileName: stored.fileName || file.name }
      }
      if (!isCurrent()) return { ok: false, aborted: true, state, serverTasks }
      if (!state.attachment?.id) throw new Error('Missing uploaded attachment ID')
    } catch (error) {
      return { ok: false, aborted: false, step: 'attachment', error, state, serverTasks }
    }
  }

  const taskItems = buildSyncTaskItems({ mode, chatName, result, labels })
  if (taskItems.length > 0) {
    try {
      await createTasksFromItems(state.sid, { sourceKey, items: taskItems })
      if (!isCurrent()) return { ok: false, aborted: true, state, serverTasks }
    } catch (error) {
      return { ok: false, aborted: false, step: 'tasks', error, state, serverTasks }
    }
    try {
      const freshTasks = await listTasks(state.sid)
      if (!Array.isArray(freshTasks)) throw new Error('Invalid tasks readback')
      serverTasks = freshTasks.map(task => ({ ...task }))
      state.tasks = serverTasks.filter(task => task?.sourceKey === sourceKey)
      if (!isCurrent()) return { ok: false, aborted: true, state, serverTasks }
    } catch (error) {
      return { ok: false, aborted: false, step: 'readback', error, state, serverTasks }
    }
  }

  return { ok: true, aborted: false, state, serverTasks }
}

/**
 * Execute post-mount workbench handoff strictly after AgentChatView's hydration finishes:
 * waitReady -> verify current -> workspace.select(sid) -> optional workspace.load(sid) -> workspace.loadScope(sid) ->
 * setScope(scopeConfirmed=false) -> nextTick -> prefill(truncated draft).
 * Never calls confirmScope, saveScope, or sendMessage.
 */
export async function executeWorkbenchHandoff({
  sid,
  targets,
  chatType = null,
  draftText,
  attachmentId = null,
  attachmentName = '',
  taskCount = 0,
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
  if (typeof workspace.load === 'function') {
    await workspace.load(sid)
    if (!isCurrent()) return false
  }
  await workspace.loadScope(sid)
  if (!isCurrent()) return false
  const verifiedTargets = filterAuthorizedScopeTargets(targets, workspace.scopeResources)
  const scopeReason = Array.isArray(targets) && targets.length > 0 && verifiedTargets.length === 0
    ? 'target_not_authorized'
    : (!Array.isArray(targets) || targets.length === 0) && String(chatType || '').toUpperCase() === 'DIRECT'
      ? 'peer_unresolvable'
      : null
  workspace.setScope({
    targets: verifiedTargets,
    timeRange: workspace.scopeSelection.timeRange
  })
  if (typeof workspace.setHandoffNotice === 'function') {
    workspace.setHandoffNotice({
      sid,
      attachmentId: attachmentId || null,
      attachmentName: attachmentName || '',
      taskCount: Number.isInteger(taskCount) ? taskCount : 0,
      scopeReason
    })
  }
  if (typeof nextTick === 'function') await nextTick()
  if (!isCurrent()) return false
  if (typeof prefill === 'function') {
    const truncated = truncateWorkbenchDraft(draftText)
    const applied = attachmentId || taskCount > 0 || scopeReason
      ? prefill(truncated, {
          attachmentId: attachmentId || null,
          openWorkspace: Boolean(attachmentId || taskCount > 0),
          scopeReason
        })
      : prefill(truncated)
    if (applied === false) return false
  }
  return true
}

export function codeBlockLines(code) {
  return typeof code === 'string' ? code.split(/\r?\n/) : []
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
