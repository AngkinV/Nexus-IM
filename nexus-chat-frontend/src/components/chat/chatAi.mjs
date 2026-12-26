import { resolveMessageAuthor } from '../../utils/messageAuthor.mjs'
import { authorizedScope, normalizeScope } from '../agent/scopeSelection.mjs'
import { canonicalUnsignedDecimal, normalizeMessageReadState } from '../../utils/messageReadState.mjs'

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

/** B2 only: canonical positive safe IDs, without changing legacy/C2 ID acceptance. */
export function canonicalSummaryMessageId(value) {
  if (typeof value !== 'number' && (typeof value !== 'string' || !/^[1-9]\d*$/.test(value))) return null
  const id = Number(value)
  return Number.isSafeInteger(id) && id > 0 ? id : null
}

const summaryRecord = value => value != null && typeof value === 'object' && !Array.isArray(value)
const positiveSummaryInteger = value => Number.isSafeInteger(value) && value > 0
const summaryRunId = value => typeof value === 'string' && /^[A-Za-z0-9_-]{8,64}$/.test(value)

/** A current-chat persisted row; local facts are invalidation keys, never source evidence or request fields. */
export function summaryAnchorReference(messages, anchorMessageId, chatId) {
  const id = canonicalSummaryMessageId(anchorMessageId), chat = canonicalSummaryMessageId(chatId)
  if (id == null || chat == null || !Array.isArray(messages)) return null
  const matches = messages.filter(row => canonicalSummaryMessageId(row?.id) === id)
  const row = matches[0]
  if (matches.length !== 1 || canonicalSummaryMessageId(row.chatId) !== chat || row.isRecalled || row.failed || row.error != null
      || ['pending', 'sending', 'streaming', 'failed', 'error', 'cancelled'].includes(row.status)) return null
  try {
    return Object.freeze({ id, chatId: chat, key: JSON.stringify([id, chat, row.revision ?? null, row.sequenceNumber ?? null,
      row.createdAt ?? row.timestamp ?? null, row.content ?? null, row.type ?? row.messageType ?? null, resolveMessageAuthor(row)]) })
  } catch { return null }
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

export function sameReplyPublishPayload(left, right) {
  return Boolean(left && right && left.clientMsgId && right.clientMsgId)
    && String(left.chatId) === String(right.chatId)
    && String(left.replyToMessageId) === String(right.replyToMessageId)
    && left.draft === right.draft
    && String(left.clientMsgId) === String(right.clientMsgId)
}

/** Guard one explicit USER publish click and keep its id/payload for retries. */
export function beginReplyPublishAttempt(existing, next) {
  if (sameReplyPublishPayload(existing, next)
      && (existing.status === 'publishing' || existing.status === 'published')) {
    return { accepted: false, state: existing }
  }
  return {
    accepted: true,
    state: { ...(sameReplyPublishPayload(existing, next) ? existing : next), status: 'publishing', errorKey: null }
  }
}

export function buildReplyPublishPayload(attempt) {
  if (!attempt?.draft || !attempt?.clientMsgId || attempt?.chatId == null || attempt?.replyToMessageId == null) return null
  return {
    draft: attempt.draft,
    clientMsgId: attempt.clientMsgId,
    replyToMessageId: attempt.replyToMessageId
  }
}

/** Validate reply-publish's real envelope data and nested MessageDTO independently. */
export function isValidUserReplyPublishResponse(data, attempt, ownerId) {
  const message = data?.message
  if (!data || typeof data !== 'object' || Array.isArray(data)
      || !message || typeof message !== 'object' || Array.isArray(message)
      || !attempt?.clientMsgId || attempt.chatId == null || attempt.replyToMessageId == null
      || ownerId == null) return false
  const author = resolveMessageAuthor(message)
  // The envelope has messageId/chatId/clientMsgId; replyTo lives in MessageDTO.
  // Do not let a correct envelope hide a different nested chat or request id.
  return isValidServerMessageId(message.id)
    && String(data.messageId) === String(message.id)
    && String(data.chatId) === String(attempt.chatId)
    && String(message.chatId) === String(attempt.chatId)
    && String(data.clientMsgId) === String(attempt.clientMsgId)
    && String(message.clientMsgId) === String(attempt.clientMsgId)
    && String(message.replyToMessageId) === String(attempt.replyToMessageId)
    && author?.type === 'USER' && String(author.id) === String(ownerId)
    && (message.senderId == null || String(message.senderId) === String(ownerId))
}

/** Exact server-owned actor/session relation. A displayed management binding is not write authority. */
export function agentMessageBindingKey(binding) {
  if (!binding || typeof binding !== 'object' || Array.isArray(binding)
      || typeof binding.sessionId !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(binding.sessionId)
      || !isValidServerMessageId(binding.ownerUserId) || !isValidServerMessageId(binding.targetChatId)
      || typeof binding.agentId !== 'string' || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$/.test(binding.agentId)
      || !isValidServerMessageId(binding.providerId) || !isValidServerMessageId(binding.bindingVersion)
      || typeof binding.modelName !== 'string' || !binding.modelName.trim()
      || typeof binding.createdAt !== 'string' || !binding.createdAt) return null
  return JSON.stringify([binding.sessionId, String(binding.ownerUserId), String(binding.targetChatId), binding.agentId,
    String(binding.providerId), binding.modelName, String(binding.bindingVersion), binding.createdAt])
}

export function agentMessageScopeKey(binding) {
  if (!binding || !Number.isSafeInteger(binding.bindingVersion) || binding.bindingVersion < 1
      || !Number.isSafeInteger(binding.sessionGeneration) || binding.sessionGeneration < 1) return null
  try {
    const selection = normalizeScope(binding.selection)
    const targets = selection.targets.map(target => [target.type, String(target.id)])
      .sort((left, right) => JSON.stringify(left).localeCompare(JSON.stringify(right)))
    return JSON.stringify([binding.bindingVersion, binding.sessionGeneration, targets, selection.timeRange])
  } catch { return null }
}

/** B2 captures only the explicitly selected owned session/chat/Scope; it never chooses a session, actor or model. */
export function buildAnchoredSummaryContext(input) {
  if (!summaryRecord(input)) return null
  const { owner, accountRevision, sessionId, workspaceSessionId, chat, scope, anchor, providerId = null, runId = null } = input
  const ownerId = canonicalSummaryMessageId(owner), chatId = canonicalSummaryMessageId(chat?.id)
  const anchorId = canonicalSummaryMessageId(anchor?.id), provider = canonicalSummaryMessageId(providerId)
  const scopeKey = agentMessageScopeKey(scope), targets = resolveHandoffTargets(chat, ownerId)
  if (ownerId == null || chatId == null || !Number.isSafeInteger(accountRevision) || accountRevision < 0
      || typeof sessionId !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(sessionId) || sessionId !== workspaceSessionId
      || anchorId == null || canonicalSummaryMessageId(anchor.chatId) !== chatId || typeof anchor.key !== 'string' || !anchor.key
      || !scopeKey || targets.length !== 1 || scope.selection.targets.length !== 1
      || targets[0].type !== scope.selection.targets[0].type
      || canonicalSummaryMessageId(targets[0].id) !== canonicalSummaryMessageId(scope.selection.targets[0].id)
      || providerId != null && provider == null || runId != null && !summaryRunId(runId)) return null
  return Object.freeze({ owner: String(ownerId), accountRevision, sessionId, chatId: String(chatId), anchorMessageId: anchorId,
    anchorKey: anchor.key, scopeKey, bindingVersion: scope.bindingVersion, sessionGeneration: scope.sessionGeneration,
    providerId: provider, runId })
}

function summarySnapshotKey(value) {
  if (!summaryRecord(value) || canonicalSummaryMessageId(value.owner) == null || canonicalSummaryMessageId(value.chatId) == null
      || canonicalSummaryMessageId(value.anchorMessageId) == null || !Number.isSafeInteger(value.accountRevision) || value.accountRevision < 0
      || typeof value.sessionId !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(value.sessionId) || !summaryRunId(value.runId)
      || !positiveSummaryInteger(value.bindingVersion) || !positiveSummaryInteger(value.sessionGeneration)
      || typeof value.anchorKey !== 'string' || !value.anchorKey || typeof value.scopeKey !== 'string' || !value.scopeKey
      || value.providerId != null && canonicalSummaryMessageId(value.providerId) == null) return null
  return JSON.stringify([canonicalSummaryMessageId(value.owner), value.accountRevision, value.sessionId,
    canonicalSummaryMessageId(value.chatId), canonicalSummaryMessageId(value.anchorMessageId), value.anchorKey, value.scopeKey,
    value.bindingVersion, value.sessionGeneration, canonicalSummaryMessageId(value.providerId), value.runId])
}

/** Ephemeral equality only; a true predicate is NOT a server Scope grant or read/write capability. */
export function isCurrentAnchoredSummaryContext(snapshot, current) {
  const key = summarySnapshotKey(snapshot)
  return key != null && key === summarySnapshotKey(current)
}

/** Original CHAT_SUMMARY stream DTO. Only anchorMessageId crosses the source boundary, never local message facts. */
export function buildAnchoredSummaryRequest(context, authorization) {
  if (summarySnapshotKey(context) == null || !summaryRecord(authorization) || authorization.scopeConfirmed !== true
      || authorization.expectedBindingVersion !== context.bindingVersion) return null
  try {
    const selection = normalizeScope(authorization.scopeSelection)
    if (selection.targets.length !== 1 || selection.targets.some(target => canonicalSummaryMessageId(target.id) == null)
        || agentMessageScopeKey({ bindingVersion: context.bindingVersion, sessionGeneration: context.sessionGeneration,
          selection }) !== context.scopeKey) return null
    return { operationType: 'CHAT_SUMMARY', input: '从明确选中的真实消息起总结，仅生成私有产物。', runId: context.runId,
      anchorMessageId: canonicalSummaryMessageId(context.anchorMessageId), chatContext: { chatId: canonicalSummaryMessageId(context.chatId) },
      scopeSelection: selection, scopeConfirmed: true, expectedBindingVersion: context.bindingVersion,
      ...(context.providerId == null ? {} : { providerId: canonicalSummaryMessageId(context.providerId) }),
      options: { visibility: 'PRIVATE_ONLY', collaborationEnabled: false, webSearchEnabled: false } }
  } catch { return null }
}

/** READ is an explicit command, never a reinterpretation of the selected-message B2 branch. */
export const READ_SUMMARY_SOURCE = 'READ_WATERMARK'
const readScopeFields = ['schemaVersion', 'grantId', 'actorUserId', 'sessionId', 'runId', 'bindingVersion',
  'authorizationVersion', 'sessionGeneration', 'chatIds', 'contactUserIds', 'timeRange', 'scopeKey']
const exactSummaryRecord = (value, keys) => summaryRecord(value) && Object.keys(value).length === keys.length
  && keys.every(key => Object.hasOwn(value, key))
const canonicalReadUuid = value => typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value)
function readSummaryDecimal(value, positive = false) {
  try { const text = canonicalUnsignedDecimal(value); return positive && text === '0' ? null : text } catch { return null }
}
function readSummaryTimeRange(value) {
  if (!exactSummaryRecord(value, ['fromInclusive', 'toExclusive', 'timeZone']) || typeof value.timeZone !== 'string' || !value.timeZone
      || ['fromInclusive', 'toExclusive'].some(key => value[key] !== null && (!summaryTimestamp(value[key], true)
        || /\.\d{4,}Z$/.test(value[key])))) return null
  try { return Object.freeze(normalizeScope({ targets: [], timeRange: value }).timeRange) } catch { return null }
}
function readSummaryBinding(value) {
  if (!exactSummaryRecord(value, ['bindingVersion', 'sessionGeneration', 'selection'])
      || !positiveSummaryInteger(value.bindingVersion) || !positiveSummaryInteger(value.sessionGeneration)
      || !exactSummaryRecord(value.selection, ['targets', 'timeRange']) || !Array.isArray(value.selection.targets)
      || value.selection.targets.length !== 1) return null
  const target = value.selection.targets[0], timeRange = readSummaryTimeRange(value.selection.timeRange)
  if (!exactSummaryRecord(target, ['type', 'id']) || !['group', 'contact'].includes(target.type)
      || readSummaryDecimal(target.id, true) == null || !timeRange) return null
  return Object.freeze({ bindingVersion: value.bindingVersion, sessionGeneration: value.sessionGeneration,
    selection: Object.freeze({ targets: Object.freeze([Object.freeze({ type: target.type, id: readSummaryDecimal(target.id, true) })]), timeRange }) })
}

/** Ephemeral current USER/chat/binding equality only; there is deliberately no local anchor, cursor or grant. */
export function buildReadSummaryContext(input) {
  if (!summaryRecord(input)) return null
  const { owner, accountRevision, sessionId, workspaceSessionId, chat, scope, providerId = null, runId = null } = input
  const ownerId = readSummaryDecimal(owner, true), chatId = readSummaryDecimal(chat?.id, true), binding = readSummaryBinding(scope)
  const targets = resolveHandoffTargets(chat, ownerId), provider = readSummaryDecimal(providerId, true)
  if (!ownerId || !chatId || !Number.isSafeInteger(accountRevision) || accountRevision < 0
      || typeof sessionId !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(sessionId) || sessionId !== workspaceSessionId
      || !binding || targets.length !== 1 || targets[0].type !== binding.selection.targets[0].type
      || readSummaryDecimal(targets[0].id, true) !== binding.selection.targets[0].id
      || providerId != null && provider == null || runId != null && !summaryRunId(runId)) return null
  return Object.freeze({ origin: READ_SUMMARY_SOURCE, owner: ownerId, accountRevision, sessionId, chatId,
    scopeKey: agentMessageScopeKey(binding), bindingVersion: binding.bindingVersion, sessionGeneration: binding.sessionGeneration,
    selection: binding.selection, providerId: provider, runId })
}
function readSummarySnapshotKey(value) {
  if (!summaryRecord(value) || value.origin !== READ_SUMMARY_SOURCE || readSummaryDecimal(value.owner, true) == null
      || readSummaryDecimal(value.chatId, true) == null || !Number.isSafeInteger(value.accountRevision) || value.accountRevision < 0
      || typeof value.sessionId !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(value.sessionId)
      || value.runId != null && !summaryRunId(value.runId) || value.providerId != null && readSummaryDecimal(value.providerId, true) == null) return null
  const binding = readSummaryBinding({ bindingVersion: value.bindingVersion, sessionGeneration: value.sessionGeneration, selection: value.selection })
  if (!binding || agentMessageScopeKey(binding) !== value.scopeKey) return null
  return JSON.stringify([readSummaryDecimal(value.owner, true), value.accountRevision, value.sessionId, readSummaryDecimal(value.chatId, true),
    value.scopeKey, readSummaryDecimal(value.providerId, true), value.runId])
}
export function isCurrentReadSummaryContext(snapshot, current) {
  const key = readSummarySnapshotKey(snapshot)
  return key != null && key === readSummarySnapshotKey(current)
}
function readSummaryScope(value, expected, runId = expected?.runId) {
  if (readSummarySnapshotKey(expected) == null || !summaryRunId(runId) || !exactSummaryRecord(value, readScopeFields)
      || value.schemaVersion !== 1 || !canonicalReadUuid(value.grantId) || readSummaryDecimal(value.actorUserId, true) !== expected.owner
      || value.sessionId !== expected.sessionId || value.runId !== runId || value.bindingVersion !== expected.bindingVersion
      || value.sessionGeneration !== expected.sessionGeneration || !positiveSummaryInteger(value.authorizationVersion)
      || typeof value.scopeKey !== 'string' || !/^[0-9a-f]{64}$/.test(value.scopeKey)
      || !Array.isArray(value.chatIds) || value.chatIds.length !== 1 || readSummaryDecimal(value.chatIds[0], true) !== expected.chatId
      || !Array.isArray(value.contactUserIds)) return null
  const timeRange = readSummaryTimeRange(value.timeRange), contacts = value.contactUserIds.map(id => readSummaryDecimal(id, true))
  const target = expected.selection.targets[0], requiredContacts = target.type === 'contact' ? [target.id] : []
  if (!timeRange || JSON.stringify(timeRange) !== JSON.stringify(expected.selection.timeRange)
      || contacts.some(id => id == null) || JSON.stringify(contacts) !== JSON.stringify(requiredContacts)) return null
  return Object.freeze({ schemaVersion: 1, grantId: value.grantId, actorUserId: expected.owner, sessionId: value.sessionId, runId: value.runId,
    bindingVersion: value.bindingVersion, authorizationVersion: value.authorizationVersion, sessionGeneration: value.sessionGeneration,
    chatIds: Object.freeze([expected.chatId]), contactUserIds: Object.freeze(contacts), timeRange, scopeKey: value.scopeKey })
}

/** Only the real independent POST response, not GET binding or a confirmed/getter fallback. */
export function parseReadSummaryScopeAuthorization(data, expected) {
  if (!exactSummaryRecord(data, ['runId', 'scope', 'binding']) || !summaryRunId(data.runId)
      || expected?.runId != null && data.runId !== expected.runId) return null
  const binding = readSummaryBinding(data.binding), scope = readSummaryScope(data.scope, expected, data.runId)
  if (!binding || !scope || agentMessageScopeKey(binding) !== expected.scopeKey) return null
  return Object.freeze({ runId: data.runId, scope, binding })
}
export function currentReadSummaryBinding(value, expected) {
  const binding = readSummaryBinding(value)
  return readSummarySnapshotKey(expected) != null && binding && agentMessageScopeKey(binding) === expected.scopeKey ? binding : null
}
/** The original owned provider catalog, never a probe, inferred model, substitute or automatic fallback. */
export function captureReadSummaryProvider(rows, selectedId = null) {
  if (!Array.isArray(rows) || selectedId != null && readSummaryDecimal(selectedId, true) == null) return null
  const candidates = rows.filter(row => row?.purpose === 'chat' && (selectedId == null
    ? (row.default ?? row.isDefault) === true : readSummaryDecimal(row.id, true) === readSummaryDecimal(selectedId, true)))
  const row = candidates[0], id = readSummaryDecimal(row?.id, true)
  if (candidates.length !== 1 || !id || typeof row.defaultModel !== 'string' || !row.defaultModel.trim()
      || row.status === 'invalid' || row.hasApiKey !== true && row.keyOptional !== true
      || typeof row.revision !== 'string' || !row.revision) return null
  return Object.freeze({ id, model: row.defaultModel.trim(), name: row.displayName || row.provider,
    key: JSON.stringify([id, row.revision, row.defaultModel, row.provider, row.apiFormat, row.baseUrl, row.hasApiKey, row.keyOptional]) })
}
const readSummaryWireLong = value => BigInt(value) <= BigInt(Number.MAX_SAFE_INTEGER) ? Number(value) : value
export function buildReadSummaryScopeRequest(context) {
  if (readSummarySnapshotKey(context) == null) return null
  return { chatId: readSummaryWireLong(context.chatId), expectedBindingVersion: context.bindingVersion,
    ...(context.runId == null ? {} : { runId: context.runId }), consent: 'CONFIRM_CURRENT_READ_SCOPE' }
}
export function buildReadSummaryRequest(context, scopeReceipt) {
  if (!summaryRunId(context?.runId) || !parseReadSummaryScopeAuthorization(scopeReceipt, context)) return null
  return { operationType: 'CHAT_SUMMARY', summarySource: READ_SUMMARY_SOURCE, chatContext: { chatId: readSummaryWireLong(context.chatId) },
    runId: context.runId, expectedBindingVersion: context.bindingVersion,
    ...(context.providerId == null ? {} : { providerId: readSummaryWireLong(context.providerId) }),
    options: { visibility: 'PRIVATE_ONLY', collaborationEnabled: false, webSearchEnabled: false } }
}

/** Only a real, live row in the current chat is a source/reply anchor; never parse @Agent from body text. */
export function agentMessageReference(messages, id, chatId) {
  if (!isValidServerMessageId(id) || !isValidServerMessageId(chatId) || !Array.isArray(messages)) return null
  const row = messages.find(message => String(message?.id) === String(id))
  if (!row || String(row.chatId) !== String(chatId) || row.isRecalled || row.failed
      || ['sending', 'streaming', 'failed'].includes(row.status)
      || !Number.isSafeInteger(row.revision) || row.revision < 0) return null
  const at = row.createdAt || row.timestamp
  if (typeof at !== 'string' || !at) return null
  return { id: Number(id), key: JSON.stringify([String(id), String(chatId), row.revision, at,
    row.content ?? null, row.type ?? row.messageType ?? null, resolveMessageAuthor(row)]) }
}

/** UTC DATETIME(6) from Java has no suffix; never interpret it in the device's local zone. */
export function agentDraftExpiryMillis(value) {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,6})?Z?$/.test(value)) return NaN
  const millis = Date.parse(value.endsWith('Z') ? value : `${value}Z`)
  return Number.isFinite(millis) && new Date(millis).toISOString().slice(0, 19) === value.slice(0, 19) ? millis : NaN
}

export function isCurrentAgentDraftContext(snapshot, current, now = Date.now()) {
  if (!snapshot || !current || !Number.isFinite(now) || !Number.isFinite(snapshot.expiresAtMs)
      || now >= snapshot.expiresAtMs) return false
  return ['owner', 'accountRevision', 'sessionId', 'chatId', 'actorId', 'bindingKey', 'scopeKey', 'sourceKey', 'replyKey', 'replySelectionKey']
    .every(field => snapshot[field] != null && snapshot[field] === current[field])
}

export function parseAuthorizedAgentMessageDraft(data, expected, now = Date.now()) {
  const draft = data?.draft, source = draft?.source
  const expiresAtMs = agentDraftExpiryMillis(data?.expiresAt)
  if (!expected || !data || typeof data !== 'object' || Array.isArray(data)
      || typeof data.authorizationId !== 'string'
      || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(data.authorizationId)
      || typeof data.payloadHash !== 'string' || !/^[0-9a-f]{64}$/.test(data.payloadHash)
      || !Number.isFinite(now) || !Number.isFinite(expiresAtMs) || now >= expiresAtMs
      || !draft || draft.action !== 'AGENT_REPLY_PUBLISH' || draft.actor?.type !== 'AGENT'
      || draft.actor.id !== expected.actorId || String(draft.invokingUserId) !== expected.owner
      || String(draft.targetChatId) !== expected.chatId || draft.messageType !== 'text' || draft.fileUrl != null
      || typeof draft.content !== 'string' || !draft.content.trim()
      || source?.trigger !== 'AGENT_CONFIRMED_REPLY' || source.agentSessionId !== expected.sessionId
      || source.runId !== expected.runId || String(source.sourceMessageId) !== String(expected.sourceMessageId)
      || String(draft.replyToMessageId) !== String(expected.replyToMessageId)) return null
  return { ...expected, authorizationId: data.authorizationId, payloadHash: data.payloadHash,
    content: draft.content, expiresAtMs, expiresAt: data.expiresAt }
}

/** Only UUID + stable request key cross confirmation HTTP; no content/actor/target/confirmed claim. */
export function buildAgentMessageConfirmation(attempt) {
  if (!attempt || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(attempt.authorizationId || '')
      || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(attempt.clientMsgId || '')) return null
  return { authorizationId: attempt.authorizationId, clientMsgId: attempt.clientMsgId }
}

export function beginAgentMessageConfirmation(existing, draft, clientMsgId) {
  if (!draft || !buildAgentMessageConfirmation({ ...draft, clientMsgId: existing?.clientMsgId || clientMsgId })) return null
  if (existing && (existing.authorizationId !== draft.authorizationId || existing.payloadHash !== draft.payloadHash
      || existing.runId !== draft.runId || existing.sessionId !== draft.sessionId)) return null
  if (existing?.status === 'publishing' || existing?.status === 'published') return null
  return { ...draft, clientMsgId: existing?.clientMsgId || clientMsgId, status: 'publishing', error: null }
}

export function isValidAgentMessageConfirmationResponse(data, attempt) {
  const message = data?.message, author = resolveMessageAuthor(message), source = message?.source
  return Boolean(attempt && buildAgentMessageConfirmation(attempt) && isValidServerMessageId(message?.id)
    && String(data.messageId) === String(message.id) && String(data.chatId) === attempt.chatId
    && String(message.chatId) === attempt.chatId && data.clientMsgId === attempt.clientMsgId
    && message.clientMsgId === attempt.clientMsgId && author?.type === 'AGENT' && author.id === attempt.actorId
    && message.senderId == null && String(message.invokingUserId) === attempt.owner && message.content === attempt.content
    && message.messageType === 'text' && message.fileUrl == null && message.canEdit === false && message.canRecall === false
    && source?.trigger === 'AGENT_CONFIRMED_REPLY' && source.agentSessionId === attempt.sessionId && source.runId === attempt.runId
    && String(source.sourceMessageId) === String(attempt.sourceMessageId)
    && String(message.replyToMessageId) === String(attempt.replyToMessageId))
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

// Java LocalDateTime keeps sub-millisecond bytes; validate calendar/shape without inventing a device time zone.
function summaryTimestamp(value, instant = false) {
  if (typeof value !== 'string' || instant && !/:\d{2}(?:\.\d{1,9})?Z$/.test(value)) return false
  const local = instant ? value.slice(0, -1) : value
  const match = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2})(?:\.\d{1,9})?)?$/.exec(local)
  if (!match) return false
  const [year, month, day, hour, minute, second] = match.slice(1).map(part => Number(part ?? 0))
  const days = [31, year % 4 === 0 && (year % 100 !== 0 || year % 400 === 0) ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31]
  return year > 0 && month > 0 && month <= 12 && day > 0 && day <= days[month - 1] && hour < 24 && minute < 60 && second < 60
}

function summaryReference(value, exact = true) {
  if (!summaryRecord(value) || exact && (Object.keys(value).length !== 4
      || !['messageId', 'sequenceNumber', 'revision', 'createdAt'].every(key => Object.hasOwn(value, key)))) return null
  const messageId = canonicalSummaryMessageId(value.messageId)
  if (messageId == null || !positiveSummaryInteger(value.sequenceNumber) || !Number.isSafeInteger(value.revision)
      || value.revision < 0 || !summaryTimestamp(value.createdAt)) return null
  return Object.freeze({ messageId, sequenceNumber: value.sequenceNumber, revision: value.revision, createdAt: value.createdAt })
}
const summaryReferenceKey = value => JSON.stringify([value.messageId, value.sequenceNumber, value.revision, value.createdAt])
const summaryReferenceOrder = (left, right) => left.sequenceNumber === right.sequenceNumber
  ? left.messageId - right.messageId : left.sequenceNumber - right.sequenceNumber

/** Java range metadata ONLY: no complete/read-receipt flag, author, message content or result is inferred. */
export function parseAnchoredSummaryContext(value, expected) {
  const keys = ['schemaVersion', 'actorUserId', 'sessionId', 'runId', 'chatId', 'scopeKey', 'bindingVersion',
    'authorizationVersion', 'sessionGeneration', 'anchor', 'through', 'capturedAt']
  if (summarySnapshotKey(expected) == null || !summaryRecord(value) || Object.keys(value).length !== keys.length
      || !keys.every(key => Object.hasOwn(value, key)) || value.schemaVersion !== 1
      || canonicalSummaryMessageId(value.actorUserId) !== canonicalSummaryMessageId(expected.owner)
      || value.sessionId !== expected.sessionId || value.runId !== expected.runId
      || canonicalSummaryMessageId(value.chatId) !== canonicalSummaryMessageId(expected.chatId)
      || typeof value.scopeKey !== 'string' || !/^[0-9a-f]{64}$/.test(value.scopeKey)
      || value.bindingVersion !== expected.bindingVersion || value.sessionGeneration !== expected.sessionGeneration
      || !positiveSummaryInteger(value.authorizationVersion) || !summaryTimestamp(value.capturedAt, true)) return null
  const anchor = summaryReference(value.anchor), through = summaryReference(value.through)
  if (!anchor || !through || anchor.messageId !== canonicalSummaryMessageId(expected.anchorMessageId)
      || summaryReferenceOrder(anchor, through) > 0
      || anchor.messageId === through.messageId && summaryReferenceKey(anchor) !== summaryReferenceKey(through)) return null
  return Object.freeze({ schemaVersion: 1, actorUserId: canonicalSummaryMessageId(value.actorUserId), sessionId: value.sessionId,
    runId: value.runId, chatId: canonicalSummaryMessageId(value.chatId), scopeKey: value.scopeKey, bindingVersion: value.bindingVersion,
    authorizationVersion: value.authorizationVersion, sessionGeneration: value.sessionGeneration, anchor, through, capturedAt: value.capturedAt })
}

/** Use with the real onEvent frame; previous metadata makes any second frame invalid, not a second delta. */
export function parseAnchoredSummaryContextEvent(frame, expected, previous = null) {
  const data = frame?.data
  if (previous != null || frame?.name !== 'summary_context' || !summaryRecord(data) || Object.keys(data).length !== 2
      || !Object.hasOwn(data, 'runId') || !Object.hasOwn(data, 'summaryContext') || data.runId !== expected?.runId) return null
  return parseAnchoredSummaryContext(data.summaryContext, expected)
}

function summaryArtifact(artifact, run, context, callId, sourceIds, requireContext = false) {
  const fields = ['id', 'runId', 'kind', 'language', 'name', 'content', 'sha256', 'sizeBytes', 'agentId', 'nodeId', 'callIds', 'sourceIds', 'summaryContext']
  if (!summaryRecord(artifact) || Object.keys(artifact).some(key => !fields.includes(key))
      || artifact.id !== `summary-${run.runId}` || artifact.runId !== run.runId
      || artifact.kind !== 'file' || artifact.language !== 'markdown' || typeof artifact.name !== 'string' || !artifact.name.trim()
      || typeof artifact.content !== 'string' || !artifact.content.trim() || artifact.content !== run.answer
      || typeof artifact.sha256 !== 'string' || !/^[0-9a-f]{64}$/.test(artifact.sha256)
      || !Array.isArray(artifact.callIds) || artifact.callIds.length !== 1 || artifact.callIds[0] !== callId
      || !Array.isArray(artifact.sourceIds) || JSON.stringify(artifact.sourceIds) !== JSON.stringify(sourceIds)
      || requireContext && artifact.summaryContext == null) return null
  return Object.freeze({ id: artifact.id, runId: artifact.runId, kind: artifact.kind, language: artifact.language,
    name: artifact.name, content: artifact.content, sha256: artifact.sha256,
    callIds: Object.freeze([...artifact.callIds]), sourceIds: Object.freeze([...artifact.sourceIds]), summaryContext: context })
}

/** Convert ONLY a currently owned, complete run from the original GET. Metadata/SSE delta alone never becomes a result. */
export function parseAnchoredSummaryRun(run, expected, metadata = null) {
  if (summarySnapshotKey(expected) == null || !summaryRecord(run) || run.runId !== expected.runId || run.sessionId !== expected.sessionId
      || run.operationType !== 'CHAT_SUMMARY' || run.status !== 'done' || run.finishReason !== 'stop' || run.error != null
      || run.scopeState !== 'available' || run.diagnostics != null && (!Array.isArray(run.diagnostics) || run.diagnostics.length !== 0)
      || typeof run.model !== 'string' || !run.model.trim()
      || expected.providerId != null && canonicalSummaryMessageId(run.providerRef?.providerId) !== canonicalSummaryMessageId(expected.providerId)) return null
  const scope = authorizedScope(run.scope, { actorUserId: expected.owner, sessionId: expected.sessionId, runId: expected.runId })
  const context = parseAnchoredSummaryContext(run.summaryContext, expected)
  if (!scope || !context || scope.chatIds.length !== 1 || canonicalSummaryMessageId(scope.chatIds[0]) !== context.chatId
      || scope.scopeKey !== context.scopeKey || ['bindingVersion', 'authorizationVersion', 'sessionGeneration'].some(key => scope[key] !== context[key])
      || agentMessageScopeKey({ bindingVersion: scope.bindingVersion, sessionGeneration: scope.sessionGeneration,
        selection: run.scopeSelection }) !== expected.scopeKey) return null
  if (metadata != null) {
    const observed = parseAnchoredSummaryContext(metadata, expected)
    if (!observed || JSON.stringify(observed) !== JSON.stringify(context)) return null
  }
  if (!Array.isArray(run.toolCalls) || run.toolCalls.length !== 1) return null
  const call = run.toolCalls[0], receipt = call?.result
  if (!summaryRecord(call) || call.toolName !== 'get_messages_from_anchor' || call.status !== 'SUCCESS' || call.error != null || call.reused === true
      || typeof call.callId !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(call.callId)
      || canonicalSummaryMessageId(call.args?.chat_id) !== context.chatId
      || canonicalSummaryMessageId(call.args?.anchor_message_id) !== context.anchor.messageId
      || canonicalSummaryMessageId(call.args?.through_message_id) !== context.through.messageId
      || !summaryRecord(receipt) || receipt.schemaVersion !== 1 || receipt.complete !== true
      || canonicalSummaryMessageId(receipt.chatId) !== context.chatId || receipt.scopeKey !== context.scopeKey
      || !Array.isArray(receipt.references) || receipt.references.length < 1 || receipt.references.length > 200
      || receipt.messageCount !== receipt.references.length || typeof receipt.payloadHash !== 'string'
      || !/^[0-9a-f]{64}$/.test(receipt.payloadHash)) return null
  const readAnchor = summaryReference(receipt.anchor), readThrough = summaryReference(receipt.through)
  const refs = receipt.references.map(ref => summaryReference(ref))
  if (!readAnchor || !readThrough || refs.some(ref => !ref)
      || summaryReferenceKey(readAnchor) !== summaryReferenceKey(context.anchor) || summaryReferenceKey(readThrough) !== summaryReferenceKey(context.through)
      || new Set(refs.map(ref => ref.messageId)).size !== refs.length
      || summaryReferenceKey(refs[0]) !== summaryReferenceKey(context.anchor) || summaryReferenceKey(refs.at(-1)) !== summaryReferenceKey(context.through)
      || refs.some((ref, index) => index > 0 && summaryReferenceOrder(refs[index - 1], ref) >= 0)) return null
  if (!Array.isArray(run.sources) || run.sources.length !== refs.length) return null
  const sources = []
  for (let index = 0; index < refs.length; index++) {
    const source = run.sources[index], reference = summaryReference(source, false)
    if (!reference || source.kind !== 'message' || source.id !== `M${refs[index].messageId}`
        || canonicalSummaryMessageId(source.chatId) !== context.chatId || summaryReferenceKey(reference) !== summaryReferenceKey(refs[index])) return null
    sources.push(Object.freeze({ id: source.id, kind: 'message', chatId: context.chatId, ...reference }))
  }
  const artifacts = Array.isArray(run.artifacts) ? run.artifacts.filter(item => item?.id === `summary-${run.runId}`) : []
  if (artifacts.length !== 1) return null
  if (artifacts[0].summaryContext != null) {
    const artifactContext = parseAnchoredSummaryContext(artifacts[0].summaryContext, expected)
    if (!artifactContext || JSON.stringify(artifactContext) !== JSON.stringify(context)) return null
  }
  const artifact = summaryArtifact(artifacts[0], run, context, call.callId, sources.map(source => source.id))
  if (!artifact) return null
  const parsed = parseSummaryResult({ summary: artifact.content, messageCount: refs.length })
  return parsed.ok ? { ...parsed, artifact, sources: Object.freeze(sources), summaryContext: context,
    range: Object.freeze({ anchor: context.anchor, through: context.through }) } : null
}

/** Java findArtifact adds summaryContext; it still needs the complete owned run, not a new/fictitious HTTP endpoint. */
export function parseAnchoredSummaryArtifact(artifact, run, expected, metadata = null) {
  const parsed = parseAnchoredSummaryRun(run, expected, metadata)
  if (!parsed || !summaryRecord(artifact)) return null
  const context = parseAnchoredSummaryContext(artifact.summaryContext, expected)
  if (!context || JSON.stringify(context) !== JSON.stringify(parsed.summaryContext)) return null
  const projected = summaryArtifact(artifact, run, context, parsed.artifact.callIds[0], parsed.artifact.sourceIds, true)
  if (!projected || projected.sha256 !== parsed.artifact.sha256 || projected.name !== parsed.artifact.name) return null
  return { ...parsed, artifact: projected }
}

const readSummaryReferenceKey = ref => JSON.stringify([ref.messageId, ref.sequenceNumber, ref.revision, ref.createdAt])
const readSummaryReferenceOrder = (left, right) => {
  const seq = BigInt(left.sequenceNumber) - BigInt(right.sequenceNumber)
  return seq === 0n ? BigInt(left.messageId) - BigInt(right.messageId) : seq
}
function readSummaryReference(value) {
  if (!exactSummaryRecord(value, ['messageId', 'sequenceNumber', 'revision', 'createdAt'])) return null
  const messageId = readSummaryDecimal(value.messageId, true), sequenceNumber = readSummaryDecimal(value.sequenceNumber, true)
  const revision = readSummaryDecimal(value.revision)
  return messageId && sequenceNumber && revision != null && summaryTimestamp(value.createdAt)
    ? Object.freeze({ messageId, sequenceNumber, revision, createdAt: value.createdAt }) : null
}
function readSummaryLocalReference(row, chatId) {
  if (!summaryRecord(row) || readSummaryDecimal(row.chatId, true) !== chatId || row.isRecalled || row.failed || row.error != null
      || ['pending', 'sending', 'streaming', 'failed', 'error', 'cancelled'].includes(row.status)) return null
  const ref = readSummaryReference({ messageId: row.id, sequenceNumber: row.sequenceNumber, revision: row.revision, createdAt: row.createdAt ?? row.timestamp })
  if (!ref) return null
  try { return Object.freeze({ ...ref, key: JSON.stringify([ref, row.content ?? null, row.type ?? row.messageType ?? null, resolveMessageAuthor(row)]) }) } catch { return null }
}
export function captureReadSummaryReferences(messages, chatId) {
  const chat = readSummaryDecimal(chatId, true)
  if (!chat || !Array.isArray(messages)) return null
  const refs = {}, seen = new Set()
  for (const row of messages) {
    const id = readSummaryDecimal(row?.id, true)
    if (!id) continue
    if (seen.has(id)) return null
    seen.add(id)
    const ref = readSummaryLocalReference(row, chat)
    if (ref) refs[id] = ref
  }
  return Object.freeze(refs)
}
export function isCurrentReadSummaryReferences(messages, chatId, captured, metadata = null) {
  const chat = readSummaryDecimal(chatId, true), current = captureReadSummaryReferences(messages, chat)
  if (!current || !summaryRecord(captured)) return false
  if (metadata != null && (!summaryRecord(metadata) || metadata.origin !== READ_SUMMARY_SOURCE || !Array.isArray(metadata.references)
      || !readSummaryReference(metadata.anchor) || !readSummaryReference(metadata.through) || metadata.references.some(ref => !readSummaryReference(ref)))) return false
  const refs = metadata?.references.map(readSummaryReference) ?? [], ids = new Set(refs.map(ref => ref.messageId))
  const inRange = ref => metadata && readSummaryReferenceOrder(metadata.anchor, ref) <= 0n && readSummaryReferenceOrder(ref, metadata.through) <= 0n
  for (const [id, ref] of Object.entries({ ...current, ...captured })) if (!metadata || inRange(ref)) ids.add(id)
  return [...ids].every(id => {
    const baseline = captured[id], local = current[id], server = refs.find(ref => ref.messageId === id)
    const rows = messages.filter(row => readSummaryDecimal(row?.id, true) === id)
    if (!baseline && rows.length === 0) return true // An unloaded server reference is NOT a fabricated local message.
    return rows.length === 1 && local != null && (!baseline || local.key === baseline.key)
      && (!metadata || server != null && readSummaryReferenceKey(local) === readSummaryReferenceKey(server))
  })
}
function readSummaryCursor(value, expected, scope) {
  if (!exactSummaryRecord(value, ['reader', 'readWatermark', 'readThrough', 'revision', 'grantId'])
      || !exactSummaryRecord(value.reader, ['type', 'id']) || value.reader.type !== 'USER'
      || typeof value.reader.id !== 'string' || readSummaryDecimal(value.reader.id, true) !== expected.owner
      || !canonicalReadUuid(value.grantId) || value.grantId !== scope.grantId) return null
  const readWatermark = readSummaryDecimal(value.readWatermark), revision = readSummaryDecimal(value.revision)
  if (readWatermark == null || revision == null || (readWatermark === '0') !== (value.readThrough === null)) return null
  let readThrough = null
  if (value.readThrough !== null) {
    if (!exactSummaryRecord(value.readThrough, ['messageId', 'sequenceNumber'])) return null
    const messageId = readSummaryDecimal(value.readThrough.messageId, true), sequenceNumber = readSummaryDecimal(value.readThrough.sequenceNumber, true)
    if (!messageId || sequenceNumber !== readWatermark) return null
    readThrough = Object.freeze({ messageId, sequenceNumber })
  }
  return Object.freeze({ reader: Object.freeze({ type: 'USER', id: expected.owner }), readWatermark, readThrough, revision, grantId: value.grantId })
}

/** Strict Java v1 READ branch. This capture is not current unread count, delta coverage or any write/read grant. */
export function parseReadSummaryContext(value, expected, scopeReceipt) {
  const keys = ['schemaVersion', 'actorUserId', 'sessionId', 'runId', 'chatId', 'scopeKey', 'bindingVersion',
    'authorizationVersion', 'sessionGeneration', 'anchor', 'through', 'capturedAt', 'origin', 'readCursor', 'references']
  const confirmed = parseReadSummaryScopeAuthorization(scopeReceipt, expected), scope = confirmed?.scope
  if (!scope || !summaryRunId(expected.runId) || !exactSummaryRecord(value, keys) || value.schemaVersion !== 1
      || value.origin !== READ_SUMMARY_SOURCE || readSummaryDecimal(value.actorUserId, true) !== expected.owner
      || value.sessionId !== expected.sessionId || value.runId !== expected.runId || readSummaryDecimal(value.chatId, true) !== expected.chatId
      || value.scopeKey !== scope.scopeKey || ['bindingVersion', 'authorizationVersion', 'sessionGeneration'].some(key => value[key] !== scope[key])
      || !summaryTimestamp(value.capturedAt, true) || !Array.isArray(value.references) || value.references.length < 1 || value.references.length > 200) return null
  const cursor = readSummaryCursor(value.readCursor, expected, scope), anchor = readSummaryReference(value.anchor), through = readSummaryReference(value.through)
  const references = value.references.map(readSummaryReference)
  if (!cursor || !anchor || !through || BigInt(anchor.sequenceNumber) <= BigInt(cursor.readWatermark) || references.some(ref => !ref)
      || new Set(references.map(ref => ref.messageId)).size !== references.length
      || readSummaryReferenceKey(references[0]) !== readSummaryReferenceKey(anchor)
      || readSummaryReferenceKey(references.at(-1)) !== readSummaryReferenceKey(through)
      || cursor.readThrough != null && references.some(ref => ref.messageId === cursor.readThrough.messageId)
      || references.some((ref, index) => index > 0 && readSummaryReferenceOrder(references[index - 1], ref) >= 0n)) return null
  return Object.freeze({ schemaVersion: 1, actorUserId: expected.owner, sessionId: expected.sessionId, runId: expected.runId, chatId: expected.chatId,
    scopeKey: value.scopeKey, bindingVersion: value.bindingVersion, authorizationVersion: value.authorizationVersion, sessionGeneration: value.sessionGeneration,
    anchor, through, capturedAt: value.capturedAt, origin: READ_SUMMARY_SOURCE, readCursor: cursor, references: Object.freeze(references) })
}
export function parseReadSummaryContextEvent(frame, expected, scopeReceipt, previous = null) {
  if (previous != null || frame?.name !== 'summary_context' || !exactSummaryRecord(frame.data, ['runId', 'summaryContext'])
      || frame.data.runId !== expected?.runId) return null
  return parseReadSummaryContext(frame.data.summaryContext, expected, scopeReceipt)
}

/** Eligibility/currentness uses the original owned GET projection only; never count refs or derive a watermark. */
export function currentReadSummaryState(result, expected, cursor = null) {
  if (readSummarySnapshotKey(expected) == null || result?.status !== 'CURRENT' || result.mode !== 'REFRESH'
      || result.receipt?.status !== 'COMPLETE' || String(result.receipt.owner) !== expected.owner
      || result.receipt.sessionRevision !== expected.accountRevision || readSummaryDecimal(result.receipt.coveredRevision) == null
      || !positiveSummaryInteger(result.receipt.pages)) return null
  let state
  try { state = normalizeMessageReadState(result.state, { chatId: expected.chatId, userId: expected.owner }) } catch { return null }
  if (state.proof !== 'PROVEN' || state.unreadCount == null || state.unreadCount === '0' || state.revision == null
      || BigInt(state.revision) < BigInt(result.receipt.coveredRevision)) return null
  if (cursor != null) {
    const captured = readSummaryCursor(cursor, expected, { grantId: cursor?.grantId })
    if (!captured || state.readWatermark !== captured.readWatermark || JSON.stringify(state.readThrough) !== JSON.stringify(captured.readThrough)
        || BigInt(state.revision) < BigInt(captured.revision)) return null
  }
  return state
}
export function isCurrentReadSummaryState(previous, next, expected, cursor = null) {
  const before = currentReadSummaryState(previous, expected, cursor), after = currentReadSummaryState(next, expected, cursor)
  return Boolean(before && after && before.readWatermark === after.readWatermark
    && JSON.stringify(before.readThrough) === JSON.stringify(after.readThrough) && BigInt(after.revision) >= BigInt(before.revision))
}

/** Current owned /runs only. SSE sealing is separately required by the actual UI; metadata cannot pass this gate. */
export function parseReadSummaryRun(run, expected, scopeReceipt, metadata = null) {
  const confirmed = parseReadSummaryScopeAuthorization(scopeReceipt, expected)
  if (!confirmed || !summaryRecord(run) || run.runId !== expected.runId || run.sessionId !== expected.sessionId
      || run.operationType !== 'CHAT_SUMMARY' || run.summarySource !== READ_SUMMARY_SOURCE || run.status !== 'done' || run.finishReason !== 'stop'
      || run.error != null || run.scopeState !== 'available' || run.expectedBindingVersion !== expected.bindingVersion
      || run.diagnostics != null && (!Array.isArray(run.diagnostics) || run.diagnostics.length !== 0)
      || typeof run.model !== 'string' || !run.model.trim() || expected.providerModel != null && run.model !== expected.providerModel
      || expected.providerId != null && readSummaryDecimal(run.providerRef?.providerId, true) !== expected.providerId
      || run.scopeSelection != null || run.retryOfRunId != null
      || run.options && (run.options.collaborationEnabled !== false || run.options.webSearchEnabled !== false)
      || run.attachmentRefs != null && (!Array.isArray(run.attachmentRefs) || run.attachmentRefs.length !== 0)) return null
  const scope = readSummaryScope(run.scope, expected), context = parseReadSummaryContext(run.summaryContext, expected, scopeReceipt)
  if (!scope || !context || JSON.stringify(scope) !== JSON.stringify(confirmed.scope)
      || ['bindingVersion', 'authorizationVersion', 'sessionGeneration', 'scopeKey'].some(key => run[key] != null && run[key] !== scope[key])) return null
  if (metadata != null) {
    const captured = parseReadSummaryContext(metadata, expected, scopeReceipt)
    if (!captured || JSON.stringify(captured) !== JSON.stringify(context)) return null
  }
  if (!Array.isArray(run.toolCalls) || run.toolCalls.length !== 1) return null
  const call = run.toolCalls[0], receipt = call?.result
  if (!summaryRecord(call) || call.toolName !== 'get_messages_from_anchor' || call.status !== 'SUCCESS' || call.error != null || call.reused === true
      || call.runId != null && call.runId !== expected.runId || typeof call.callId !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(call.callId)
      || !exactSummaryRecord(call.args, ['chat_id', 'anchor_message_id', 'through_message_id'])
      || readSummaryDecimal(call.args.chat_id, true) !== expected.chatId || readSummaryDecimal(call.args.anchor_message_id, true) !== context.anchor.messageId
      || readSummaryDecimal(call.args.through_message_id, true) !== context.through.messageId
      || !exactSummaryRecord(receipt, ['schemaVersion', 'chatId', 'scopeKey', 'anchor', 'through', 'references', 'messageCount', 'complete', 'payloadHash'])
      || receipt.schemaVersion !== 1 || receipt.complete !== true || readSummaryDecimal(receipt.chatId, true) !== expected.chatId
      || receipt.scopeKey !== context.scopeKey || !Array.isArray(receipt.references) || receipt.messageCount !== context.references.length
      || typeof receipt.payloadHash !== 'string' || !/^[0-9a-f]{64}$/.test(receipt.payloadHash)) return null
  const anchor = readSummaryReference(receipt.anchor), through = readSummaryReference(receipt.through), refs = receipt.references.map(readSummaryReference)
  if (!anchor || !through || refs.some(ref => !ref) || JSON.stringify(refs) !== JSON.stringify(context.references)
      || readSummaryReferenceKey(anchor) !== readSummaryReferenceKey(context.anchor) || readSummaryReferenceKey(through) !== readSummaryReferenceKey(context.through)
      || !Array.isArray(run.sources) || run.sources.length !== refs.length) return null
  const sources = []
  for (let index = 0; index < refs.length; index++) {
    const source = run.sources[index]
    if (!exactSummaryRecord(source, ['id', 'kind', 'chatId', 'messageId', 'sequenceNumber', 'revision', 'createdAt'])
        || source.kind !== 'message' || source.id !== `M${refs[index].messageId}` || readSummaryDecimal(source.chatId, true) !== expected.chatId) return null
    const reference = readSummaryReference(Object.fromEntries(['messageId', 'sequenceNumber', 'revision', 'createdAt'].map(key => [key, source[key]])))
    if (!reference || readSummaryReferenceKey(reference) !== readSummaryReferenceKey(refs[index])) return null
    sources.push(Object.freeze({ id: source.id, kind: 'message', chatId: expected.chatId, ...reference }))
  }
  if (!Array.isArray(run.artifacts) || run.artifacts.length !== 1) return null
  const raw = run.artifacts[0]
  if (!positiveSummaryInteger(raw?.sizeBytes)) return null
  if (raw.summaryContext != null) {
    const artifactContext = parseReadSummaryContext(raw.summaryContext, expected, scopeReceipt)
    if (!artifactContext || JSON.stringify(artifactContext) !== JSON.stringify(context)) return null
  }
  const artifact = summaryArtifact(raw, run, context, call.callId, sources.map(source => source.id))
  if (!artifact) return null
  const parsed = parseSummaryResult({ summary: artifact.content, messageCount: refs.length })
  return parsed.ok ? { ...parsed, artifact: Object.freeze({ ...artifact, sizeBytes: raw.sizeBytes }), sources: Object.freeze(sources), summaryContext: context,
    range: Object.freeze({ anchor: context.anchor, through: context.through }) } : null
}
export function parseReadSummaryArtifact(artifact, run, expected, scopeReceipt, metadata = null) {
  const parsed = parseReadSummaryRun(run, expected, scopeReceipt, metadata)
  const context = parseReadSummaryContext(artifact?.summaryContext, expected, scopeReceipt)
  if (!parsed || !context || JSON.stringify(context) !== JSON.stringify(parsed.summaryContext) || artifact.sizeBytes !== parsed.artifact.sizeBytes) return null
  const projected = summaryArtifact(artifact, run, context, parsed.artifact.callIds[0], parsed.artifact.sourceIds, true)
  if (!projected || projected.sha256 !== parsed.artifact.sha256 || projected.name !== parsed.artifact.name) return null
  return { ...parsed, artifact: Object.freeze({ ...projected, sizeBytes: artifact.sizeBytes }) }
}
async function readSummaryDigest(text) {
  if (!globalThis.crypto?.subtle) return null
  const bytes = new TextEncoder().encode(text), digest = await globalThis.crypto.subtle.digest('SHA-256', bytes)
  return [...new Uint8Array(digest)].map(byte => byte.toString(16).padStart(2, '0')).join('')
}
/** Reproduce the original Java v1 key bytes, not a new Scope/grant algorithm. HTTP still proves current authority. */
export async function verifyReadSummaryScopeAuthorization(data, expected) {
  const parsed = parseReadSummaryScopeAuthorization(data, expected)
  if (!parsed) return null
  const scope = parsed.scope, epoch = value => value === null ? '*' : String(Date.parse(value))
  const material = `v1|${scope.actorUserId}|${scope.sessionId}|${scope.sessionGeneration}|${scope.chatIds.join(',')}|${scope.contactUserIds.join(',')}|${epoch(scope.timeRange.fromInclusive)}|${epoch(scope.timeRange.toExclusive)}`
  return await readSummaryDigest(material) === scope.scopeKey ? parsed : null
}
export async function verifyReadSummaryArtifactHash(artifact) {
  return Boolean(artifact && typeof artifact.content === 'string' && artifact.content.trim() && positiveSummaryInteger(artifact.sizeBytes)
    && typeof artifact.sha256 === 'string' && /^[0-9a-f]{64}$/.test(artifact.sha256)
    && new TextEncoder().encode(artifact.content).length === artifact.sizeBytes && await readSummaryDigest(artifact.content) === artifact.sha256)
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
