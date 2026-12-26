import { canonicalUnsignedDecimal } from '../utils/messageReadState.mjs'
import { resolveAckAuthor } from '../utils/messageAuthor.mjs'

// Validate the original bounded HTTP page BEFORE adapting it for the existing cache transaction.
const isRecord = value => value != null && typeof value === 'object' && !Array.isArray(value)
function invalid(reason) {
  throw Object.assign(new Error(`Invalid revision page: ${reason}`), { code: 'INVALID_REVISION_PAGE' })
}
function decimal(value, positive = false) {
  let text
  try { text = canonicalUnsignedDecimal(value) } catch { invalid('non-canonical revision/ID') }
  if (positive && text === '0') invalid('non-positive ID')
  return text
}
function ids(value) {
  if (!Array.isArray(value)) invalid('missing membership/snapshot IDs')
  const result = value.map(id => decimal(id, true))
  if (new Set(result).size !== result.length) invalid('duplicate membership/snapshot ID')
  return result
}
const sameSet = (left, right) => left.length === right.length && left.every(id => right.includes(id))
const order = (leftRevision, leftId, rightRevision, rightId) => {
  const revision = BigInt(leftRevision) - BigInt(rightRevision)
  return revision === 0n ? BigInt(leftId) - BigInt(rightId) : revision
}
function cursor(value) {
  if (typeof value !== 'string' || value.split(':').length !== 2) invalid('cursor shape')
  return value.split(':').map(part => decimal(part))
}

function messageIdentity(dto, chatId, userId, depth = 0) {
  if (!isRecord(dto) || depth > 8 || decimal(dto.chatId, true) !== chatId) invalid('message/chat boundary')
  decimal(dto.id, true)
  const author = resolveAckAuthor(dto, { fallbackUserId: dto.senderId })
  if (!author) invalid('typed author') // Explicit null/invalid authors NEVER become legacy USERs.
  if (author.type === 'USER') {
    if (decimal(author.id, true) !== decimal(dto.senderId, true)) invalid('USER sender/author mismatch')
  } else if (dto.senderId != null) invalid('AGENT cannot alias a human sender')
  for (const capability of ['canEdit', 'canRecall']) {
    if (dto[capability] != null && typeof dto[capability] !== 'boolean') invalid('capability shape')
    if (dto[capability] === true && (author.type !== 'USER' || author.id !== userId)) invalid('author capability')
  }
  const result = { ...dto, author: { ...dto.author, ...author } }
  if (dto.replyToMessage != null) {
    const reply = messageIdentity(dto.replyToMessage, chatId, userId, depth + 1)
    if (decimal(dto.replyToMessageId, true) !== decimal(reply.id, true)) invalid('reply ID boundary')
    result.replyToMessage = reply
  }
  return result
}
function message(dto, chatId, userId, upperRevision) {
  const result = messageIdentity(dto, chatId, userId)
  if (BigInt(decimal(dto.revision)) > BigInt(upperRevision)) invalid('message beyond upper revision')
  if (dto.sequenceNumber != null) decimal(dto.sequenceNumber, true) // Missing legacy sequence stays unknown.
  return result
}
export function validateRevisionPage(page, previousCursor) {
  if (!isRecord(page) || !Array.isArray(page.messages) || !Array.isArray(page.chats) || !Array.isArray(page.contacts) ||
      !Array.isArray(page.removedChatIds) || !Array.isArray(page.removedContactIds) || typeof page.complete !== 'boolean') invalid('snapshot shape')
  const upper = decimal(page.revision)
  if (page.complete && page.nextCursor != null) invalid('unexpected final cursor')
  if (!page.complete) {
    const [nextRevision, nextId] = cursor(page.nextCursor)
    const [previousRevision, previousId] = cursor(previousCursor)
    if (nextId === '0' || BigInt(nextRevision) > BigInt(upper) ||
        order(nextRevision, nextId, previousRevision, previousId) <= 0n) invalid('non-progressing snapshot cursor')
  }
  return page
}

/** Mirrors MessageService.getBoundedDelta and its exact (revision,id) query, not a self-consistent adapter. */
export function validateBoundedDelta(delta, { afterRevision, afterId = '0', upperRevision = null, knownChatIds,
  authoritativeChatIds = null, seenMessageIds = new Set(), userId, limit = 100 }) {
  if (!isRecord(delta) || delta.cursorReliable !== true || typeof delta.hasMore !== 'boolean' ||
      !Array.isArray(delta.messages) || !Array.isArray(delta.chats) || !Array.isArray(delta.contacts) ||
      !Number.isSafeInteger(limit) || limit < 1 || limit > 200 || delta.messages.length > limit) invalid('raw bounded page shape/reliability')
  const after = decimal(afterRevision), id = decimal(afterId), upper = decimal(delta.upperRevision)
  const nextRevision = decimal(delta.nextRevision), nextId = decimal(delta.nextId), user = decimal(userId, true)
  if (BigInt(upper) < BigInt(after) || (upperRevision != null && upper !== decimal(upperRevision))) invalid('changed/backwards upper revision')
  const known = ids(knownChatIds), authoritative = ids(delta.authoritativeChatIds)
  const bootstrap = ids(delta.bootstrapChatIds), removed = ids(delta.removedChatIds)
  if (authoritativeChatIds != null && !sameSet(authoritative, ids(authoritativeChatIds))) invalid('membership changed within window')
  if (!sameSet(bootstrap, authoritative.filter(chat => !known.includes(chat))) ||
      !sameSet(removed, known.filter(chat => !authoritative.includes(chat))) ||
      !sameSet(ids(delta.chats.map(chat => chat?.id)), authoritative)) invalid('authoritative/bootstrap/removal membership')

  let lastRevision = after, lastId = id
  const pageIds = new Set()
  const messages = delta.messages.map(dto => {
    const chat = decimal(dto?.chatId, true), messageId = decimal(dto?.id, true), revision = decimal(dto?.revision)
    if (!authoritative.includes(chat) || seenMessageIds.has(messageId) || pageIds.has(messageId)) invalid('duplicate/out-of-membership message')
    // An initial/resumed completed watermark (afterId=0) EXCLUDES every row at afterRevision.
    if ((id === '0' && BigInt(revision) <= BigInt(after)) || order(revision, messageId, lastRevision, lastId) <= 0n) invalid('message cursor order')
    pageIds.add(messageId); lastRevision = revision; lastId = messageId
    return message(dto, chat, user, upper)
  })
  if (delta.hasMore) {
    if (messages.length !== limit || delta.revision !== null || nextId === '0' ||
        nextRevision !== lastRevision || nextId !== lastId || order(nextRevision, nextId, after, id) <= 0n) invalid('cursor does not end at this message page')
  } else if (decimal(delta.revision) !== upper || nextRevision !== upper || nextId !== '0') {
    invalid('incomplete terminal watermark')
  }
  // The terminal (upper,0) is a completion sentinel, NOT a backwards row cursor at upper.
  const chats = delta.chats.map(chat => ({ ...chat, ...(chat.lastMessage == null ? {} : {
    lastMessage: message(chat.lastMessage, decimal(chat.id, true), user, upper)
  }) }))
  ids(delta.contacts.map(contact => isRecord(contact) ? contact.userId ?? contact.id : null))
  return { ...delta, messages, chats, upperRevision: upper, nextRevision, nextId,
    revision: delta.hasMore ? null : upper, authoritativeChatIds: authoritative, bootstrapChatIds: bootstrap, removedChatIds: removed }
}

/** Actual /messages/chat/{id}/window shape: ascending IDs and nextBeforeId=min(page), even on a final nonempty page. */
export function validateHistoryWindow(window, { chatId, beforeId = null, upperRevision, seenMessageIds = new Set(), userId, limit = 100 }) {
  if (!isRecord(window) || !Array.isArray(window.messages) || typeof window.hasMore !== 'boolean' ||
      !Number.isSafeInteger(limit) || limit < 1 || limit > 200 || window.messages.length > limit ||
      !Object.prototype.hasOwnProperty.call(window, 'nextBeforeId') || window.nextBeforeId === undefined ||
      (window.hasMore && window.messages.length !== limit)) invalid('history page shape')
  const chat = decimal(chatId, true), before = beforeId == null ? null : decimal(beforeId, true)
  const upper = decimal(upperRevision), user = decimal(userId, true), pageIds = new Set()
  let previous = '0'
  const messages = window.messages.map(dto => {
    const id = decimal(dto?.id, true)
    if (BigInt(id) <= BigInt(previous) || (before != null && BigInt(id) >= BigInt(before)) ||
        seenMessageIds.has(id) || pageIds.has(id)) invalid('duplicate/non-progressing history ID')
    previous = id; pageIds.add(id)
    return message(dto, chat, user, upper)
  })
  const next = window.nextBeforeId == null ? null : decimal(window.nextBeforeId, true)
  if ((messages.length ? next !== decimal(messages[0].id, true) : next !== null) ||
      (window.hasMore && (!messages.length || next == null || (before != null && BigInt(next) >= BigInt(before))))) invalid('history cursor/page boundary')
  return { ...window, messages, nextBeforeId: next }
}
