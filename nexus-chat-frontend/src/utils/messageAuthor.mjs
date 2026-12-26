const sameId = (left, right) => left != null && right != null && String(left) === String(right)

const hasOwn = (value, key) => Object.prototype.hasOwnProperty.call(value, key)

function strictAckActor(value) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return null
  if (value.type !== 'USER' && value.type !== 'AGENT') return null

  if (value.type === 'USER') {
    if (typeof value.id === 'number') {
      if (!Number.isSafeInteger(value.id) || value.id < 1) return null
      return { type: 'USER', id: String(value.id) }
    }
    if (typeof value.id !== 'string' || !/^[1-9][0-9]*$/.test(value.id)) return null
    return { type: 'USER', id: value.id }
  }

  if (typeof value.id === 'number') {
    if (!Number.isSafeInteger(value.id) || value.id < 1) return null
    return { type: 'AGENT', id: String(value.id) }
  }
  if (typeof value.id !== 'string' || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$/.test(value.id)) return null
  return { type: 'AGENT', id: value.id }
}

function strictPositiveId(value) {
  if (typeof value === 'number') return Number.isSafeInteger(value) && value > 0 ? String(value) : null
  if (typeof value === 'string' && /^[1-9][0-9]*$/.test(value)) return value
  return null
}

/** Resolve the typed author for an ACK; only an absent author may use the USER fallback. */
export function resolveAckAuthor(message, { fallbackUserId = null } = {}) {
  if (!message || typeof message !== 'object' || Array.isArray(message)) return null
  if (hasOwn(message, 'author')) return strictAckActor(message.author)
  if (fallbackUserId == null) return null
  return strictAckActor({ type: 'USER', id: fallbackUserId })
}

/** Strict ACK identity: [chatId, typed author type, typed author id, clientMsgId]. */
export function messageAckKey(message, options = {}) {
  if (!message || typeof message !== 'object' || Array.isArray(message)) return null
  const chatId = strictPositiveId(message.chatId)
  const clientMsgId = message.clientMsgId
  if (chatId == null || typeof clientMsgId !== 'string' || clientMsgId.length === 0 || clientMsgId.trim().length === 0) return null
  const author = resolveAckAuthor(message, options)
  if (!author) return null
  return JSON.stringify([chatId, author.type, author.id, clientMsgId])
}

/** Resolve a typed author; only an absent author may use the legacy USER identity. */
export function resolveMessageAuthor(message) {
  const author = message?.author
  if (message != null && hasOwn(message, 'author')) {
    if (author == null || typeof author !== 'object' || Array.isArray(author)) return null
    if (author.type !== 'USER' && author.type !== 'AGENT') return null
    const id = author.id
    if (typeof id !== 'string' && typeof id !== 'number') return null
    if (String(id).length === 0 || (typeof id === 'number' && !Number.isFinite(id))) return null
    return author
  }
  if (message?.senderId == null || String(message.senderId).length === 0) return null
  return { type: 'USER', id: String(message.senderId) }
}

export function isUserMessage(message) {
  return resolveMessageAuthor(message)?.type === 'USER'
}

/** Only USER actors can be the signed-in user's own messages. */
export function isMessageSelf(message, currentUserId) {
  if (currentUserId == null) return false
  const author = resolveMessageAuthor(message)
  return author?.type === 'USER' && sameId(author.id, currentUserId)
}

export function messageAuthorKey(message) {
  const author = resolveMessageAuthor(message)
  return author?.type && author.id != null ? `${author.type}:${String(author.id)}` : null
}

export function sameMessageAuthor(left, right) {
  const key = messageAuthorKey(left)
  return key != null && key === messageAuthorKey(right)
}

/** A client request id is only unique inside its typed author identity. */
export function sameMessageClientId(left, right) {
  return Boolean(left?.clientMsgId && right?.clientMsgId) &&
    sameMessageAuthor(left, right) && sameId(left.clientMsgId, right.clientMsgId)
}

/** Reconcile server/optimistic ids without crossing author namespaces. */
export function sameMessageIdentity(left, right) {
  return sameMessageAuthor(left, right) &&
    (sameId(left?.id, right?.id) || sameMessageClientId(left, right))
}

/** Keep temp-to-server tails stable, with separate author and id namespaces. */
export function messageTailKey(message) {
  const authorKey = messageAuthorKey(message)
  const useClientId = authorKey != null && Boolean(message?.clientMsgId)
  const id = useClientId ? message.clientMsgId : message?.id
  return JSON.stringify([authorKey, useClientId ? 'client' : 'server', id == null ? null : String(id)])
}

/** Content-only fallback belongs to legacy USER sends, never AGENT messages. */
export function matchesTemporaryMessage(temporary, incoming) {
  if (!String(temporary?.id).startsWith('temp-') || !sameMessageAuthor(temporary, incoming)) return false
  if (incoming?.clientMsgId) return sameMessageClientId(temporary, incoming)
  return isUserMessage(incoming) && temporary.content === incoming?.content
}

/** Resolve the existing display name without inventing a name from actor IDs. */
export function messageAuthorLabel(message, currentUserId, { selfLabel, unknownLabel = '' } = {}) {
  if (selfLabel != null && isMessageSelf(message, currentUserId)) return selfLabel
  return message?.senderName || message?.senderNickname || unknownLabel
}

/** Preserve all DTO/cache fields while adding the author contract and derived ownership. */
export function normalizeMessageAuthor(message, currentUserId) {
  if (!message || typeof message !== 'object') return message
  const author = resolveMessageAuthor(message)
  const normalized = { ...message }
  if (author) normalized.author = author
  if (message.replyToMessage && typeof message.replyToMessage === 'object') {
    normalized.replyToMessage = normalizeMessageAuthor(message.replyToMessage, currentUserId)
  }
  normalized.isSelf = isMessageSelf(normalized, currentUserId)
  if (author?.type !== 'USER') {
    normalized.canEdit = false
    normalized.canRecall = false
  }
  return normalized
}
