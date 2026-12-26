/**
 * IndexedDB abstraction layer for Nexus Chat.
 * Provides high-level CRUD operations on cached data.
 * Used by stores for offline-first reads and write-through caching.
 */
import Dexie from 'dexie'
import { getCacheDatabase, getCacheOwner } from './db'
import { messageAckKey, resolveAckAuthor } from '../utils/messageAuthor.mjs'

// Errors that indicate IndexedDB itself is unusable (private mode, blocked
// storage, corrupted DB, quota exhausted, etc). When we see one of these we
// log once and then silently no-op every subsequent call so the app keeps
// working in memory-only mode instead of spamming "DatabaseClosedError" into
// the console and crashing flushes/syncs.
const FATAL_DB_ERRORS = new Set([
  'DatabaseClosedError',
  'InvalidStateError',
  'UnknownError',
  'NotFoundError',
  'QuotaExceededError',
  'VersionError'
])
let dbDisabled = false
let warnedOnce = false

const isFatalDbError = (err) => {
  if (!err) return false
  if (FATAL_DB_ERRORS.has(err.name)) return true
  const inner = err.inner
  if (inner && FATAL_DB_ERRORS.has(inner.name)) return true
  const message = String(err.message || '')
  return message.includes('backing store') || message.includes('database is closed')
}

const safeRead = async (op, fallback) => {
  if (dbDisabled) return fallback
  try {
    return await op()
  } catch (err) {
    if (isFatalDbError(err)) {
      if (!warnedOnce) {
        console.warn('[offlineStore] IndexedDB unavailable, falling back to memory-only mode:', err.message || err)
        warnedOnce = true
      }
      dbDisabled = true
      return fallback
    }
    throw err
  }
}

const safeWrite = async (op) => {
  if (dbDisabled) return undefined
  try {
    return await op()
  } catch (err) {
    if (isFatalDbError(err)) {
      if (!warnedOnce) {
        console.warn('[offlineStore] IndexedDB unavailable, falling back to memory-only mode:', err.message || err)
        warnedOnce = true
      }
      dbDisabled = true
      return undefined
    }
    throw err
  }
}

const sameScalar = (left, right) => {
  if (left == null || right == null) return left == null && right == null
  return String(left) === String(right)
}

const hasOwn = (value, key) => Object.prototype.hasOwnProperty.call(value, key)

function requireCurrentOwner(expectedOwner = null) {
  const owner = getCacheOwner()
  if (owner == null) throw new Error('No cache owner')
  if (expectedOwner != null && String(expectedOwner) !== owner) throw new Error('Account changed')
  return owner
}

function rowBelongsTo(row, owner) {
  return owner != null && (row?.ownerId == null ? owner === getCacheOwner() : String(row.ownerId) === owner)
}

function authorState(row) {
  if (!row || typeof row !== 'object' || Array.isArray(row)) return { kind: 'invalid' }
  if (hasOwn(row, 'author')) {
    if (row.author == null) return { kind: 'unknown', explicit: true }
    const author = resolveAckAuthor(row)
    return author ? { kind: 'known', author, explicit: true } : { kind: 'invalid' }
  }
  if (row.senderId == null) return { kind: 'unknown', explicit: false }
  const author = resolveAckAuthor(row, { fallbackUserId: row.senderId })
  return author ? { kind: 'known', author, explicit: false } : { kind: 'invalid' }
}

function actorKey(state) {
  return state?.kind === 'known' ? JSON.stringify([state.author.type, state.author.id]) : null
}

function identityKey(row) {
  const state = authorState(row)
  if (state.kind !== 'known') return null
  return messageAckKey({ ...row, author: state.author })
}

function pendingKey(row) {
  return identityKey(row)
}

function exactPendingIdentity(row, identity, owner) {
  if (!rowBelongsTo(row, owner)) return false
  const key = messageAckKey(identity)
  return key != null && pendingKey(row) === key
}

function samePendingPayload(left, right) {
  for (const field of ['chatId', 'senderId', 'messageType', 'fileUrl', 'replyToMessageId']) {
    if (!sameScalar(left?.[field], right?.[field])) return false
  }
  if (left?.content !== right?.content) return false
  return pendingKey(left) === pendingKey(right)
}

function revisionValue(value) {
  if (typeof value === 'number' && (!Number.isSafeInteger(value) || value < 0)) return null
  if (typeof value !== 'number' && (typeof value !== 'string' || !/^[0-9]+$/.test(value))) return null
  try { return BigInt(value) } catch { return null }
}

function revisionIsOlder(existing, incoming) {
  const stored = revisionValue(existing?.revision)
  const next = revisionValue(incoming?.revision)
  return stored != null && next != null && stored > next
}

function hasNewerRevision(incoming, existing) {
  const next = revisionValue(incoming?.revision)
  const stored = revisionValue(existing?.revision)
  return next != null && (stored == null || next > stored)
}

function mergeMessageRow(existing, incoming) {
  const incomingState = authorState(incoming)
  const existingState = authorState(existing)
  // Without any author evidence an existing known row is read-only. In
  // particular, an omitted sender/author cannot authorize an edit or erase it.
  if (incomingState.kind === 'unknown' && existingState.kind === 'known') return existing

  const patch = Object.fromEntries(Object.entries(incoming).filter(([key, value]) =>
    key !== 'localId' && value !== undefined))
  for (const key of ['id', 'chatId', 'clientMsgId', 'senderId', 'sequenceNumber', 'revision']) {
    if (patch[key] == null && existing[key] != null) delete patch[key]
  }
  if (existing.revision != null && revisionValue(patch.revision) == null) delete patch.revision
  if (existing.clientMsgId && patch.clientMsgId === '') delete patch.clientMsgId

  // A legacy USER update must retain an already canonical typed author. An
  // unknown cached row may instead acquire the trusted incoming identity.
  if (incomingState.kind === 'known' && !hasOwn(incoming, 'author')) {
    if (existingState.kind === 'known' && hasOwn(existing, 'author')) delete patch.author
    else patch.author = incomingState.author
  }
  if (revisionIsOlder(existing, incoming)) {
    const upgradeAuthor = existingState.kind === 'unknown' && incomingState.kind === 'known'
    const promoteId = isTemporaryId(existing.id) && incoming.id != null && !isTemporaryId(incoming.id)
    if (!upgradeAuthor && !promoteId) return existing
    return {
      ...existing,
      ...(upgradeAuthor ? { author: patch.author, ...(patch.senderId != null ? { senderId: patch.senderId } : {}) } : {}),
      ...(promoteId ? { id: incoming.id, ...(patch.sequenceNumber != null ? { sequenceNumber: patch.sequenceNumber } : {}),
        failed: false, status: existing.status === 'delivered' || incoming.status === 'delivered' ? 'delivered' : 'sent' } : {})
    }
  }
  const merged = { ...existing, ...patch }
  if (existing.status === 'delivered' && incoming.status !== 'delivered') merged.status = 'delivered'
  if (existing.deliveredCount != null && incoming.deliveredCount == null) merged.deliveredCount = existing.deliveredCount
  return merged
}

function isTemporaryId(id) {
  return typeof id === 'string' && id.startsWith('temp-')
}

function safeNumericServerId(value) {
  if (typeof value === 'number') return Number.isSafeInteger(value) && value > 0 ? String(value) : null
  if (typeof value !== 'string' || !/^[1-9][0-9]*$/.test(value)) return null
  const numeric = Number(value)
  return Number.isSafeInteger(numeric) && String(numeric) === value ? value : null
}

function sameServerId(left, right) {
  if (left == null || right == null) return false
  if (typeof left === typeof right && left === right) return true
  const leftId = safeNumericServerId(left)
  return leftId != null && leftId === safeNumericServerId(right)
}

function rejectUnknownOverwrite(existingState, incomingState) {
  return existingState.kind === 'known' && incomingState.kind === 'unknown' && incomingState.explicit === true
}

async function upsertMessageRow(db, message) {
  if (!message || message.chatId == null) return null

  const incomingState = authorState(message)
  if (incomingState.kind === 'invalid') throw new Error('Message identity conflict: invalid explicit author')
  const incomingActor = actorKey(incomingState)
  let existing = null
  const migrationRows = []

  if (message.id != null) {
    const queryIds = [message.id]
    const canonicalId = safeNumericServerId(message.id)
    if (canonicalId != null) {
      const aliasId = typeof message.id === 'number' ? canonicalId : Number(canonicalId)
      if (aliasId !== message.id) queryIds.push(aliasId)
    }
    const matchingIds = []
    for (const id of queryIds) {
      for (const row of await db.messages.where('id').equals(id).toArray()) {
        if (!matchingIds.some(match => match.localId != null && match.localId === row.localId)) matchingIds.push(row)
      }
    }
    if (matchingIds.length > 1) throw new Error('Message identity conflict: ambiguous numeric server id aliases')
    existing = matchingIds[0] || null
    if (existing && !sameScalar(existing.chatId, message.chatId)) {
      throw new Error('Message identity conflict: server id belongs to another chat')
    }
    if (existing) {
      const storedState = authorState(existing)
      if (storedState.kind === 'invalid') throw new Error('Message identity conflict: stored author is invalid')
      if (rejectUnknownOverwrite(storedState, incomingState)) {
        throw new Error('Message identity conflict: unknown author cannot overwrite a known author')
      }
      const storedActor = actorKey(storedState)
      if (incomingActor && storedActor && incomingActor !== storedActor) {
        throw new Error('Message identity conflict: server id belongs to another author')
      }
      if (existing.clientMsgId != null && message.clientMsgId != null &&
          !sameScalar(existing.clientMsgId, message.clientMsgId)) {
        throw new Error('Message identity conflict: server id belongs to another client id')
      }
      const readOnly = storedState.kind === 'known' && incomingState.kind === 'unknown'
      if (!readOnly && message.content !== undefined && existing.content !== message.content &&
          !revisionIsOlder(existing, message) && !hasNewerRevision(message, existing)) {
        throw new Error('Message identity conflict: content changed without a newer revision')
      }
    }
  }

  let candidate = existing ? mergeMessageRow(existing, message) : message
  const clientMsgId = candidate.clientMsgId
  if (clientMsgId != null && clientMsgId !== '') {
    // Use the canonical client id even when a server-id update omits it. The
    // server-id hit is not permission to bypass another row's request identity.
    const rows = await db.messages.where('clientMsgId').equals(clientMsgId).toArray()
    if (!existing && incomingState.kind === 'unknown' && rows.length > 1) {
      throw new Error('Message identity conflict: ambiguous unknown client identity')
    }
    for (const row of rows) {
      if (existing && row.localId === existing.localId) continue
      const rowState = authorState(row)
      if (rowState.kind === 'invalid') {
        throw new Error('Message identity conflict: matching stored row has an invalid author')
      }
      const candidateActor = incomingActor || actorKey(authorState(candidate))
      const rowActor = actorKey(rowState)
      if (candidateActor && rowActor && candidateActor !== rowActor) {
        if (sameServerId(row.id, candidate.id)) {
          throw new Error('Message identity conflict: semantic server id belongs to another author')
        }
        continue
      }
      if (!sameScalar(row.chatId, candidate.chatId)) {
        throw new Error('Message identity conflict: client id reused for another chat')
      }
      if (rejectUnknownOverwrite(rowState, incomingState)) {
        throw new Error('Message identity conflict: unknown author cannot overwrite a known author')
      }

      const differentServerIds = row.id != null && candidate.id != null && !sameServerId(row.id, candidate.id)
      const migratesTemporary = isTemporaryId(row.id) && candidate.id != null && !isTemporaryId(candidate.id)
      if (differentServerIds && !migratesTemporary) {
        throw new Error('Message identity conflict: client id already belongs to another server message')
      }
      const readOnly = rowState.kind === 'known' && incomingState.kind === 'unknown'
      if (!readOnly && candidate.content !== undefined && row.content !== candidate.content &&
          !hasNewerRevision(candidate, row) && !revisionIsOlder(row, candidate)) {
        throw new Error('Message identity conflict: client id reused with different content')
      }
      if (!existing) {
        existing = row
        candidate = mergeMessageRow(row, message)
      } else if (migratesTemporary) {
        migrationRows.push(row)
        if (revisionIsOlder(row, candidate)) {
          const serverRow = candidate
          candidate = { ...mergeMessageRow(row, serverRow), localId: existing.localId,
            createdAt: serverRow.createdAt ?? row.createdAt }
          if (serverRow.status === 'delivered') candidate.status = 'delivered'
        }
      } else {
        throw new Error('Message identity conflict: client id already belongs to another server message')
      }
    }
  }

  if (existing) {
    await db.messages.update(existing.localId, candidate)
    for (const duplicate of migrationRows) {
      if (duplicate.localId !== existing.localId) await db.messages.delete(duplicate.localId)
    }
    return existing.localId
  }
  return db.messages.add({ ...message })
}

const offlineStore = {

  // ==================== Messages ====================

  /**
   * Get cached messages for a chat, sorted by createdAt ascending.
   * @param {number} chatId
   * @param {number} limit - max messages to return (default 50)
   * @param {number} offset - for pagination
   * @returns {Promise<Array>}
   */
  async getMessages(chatId, limit = 50, offset = 0) {
    const db = getCacheDatabase()
    return safeRead(() => db.messages
      .where('[chatId+createdAt]')
      .between([chatId, Dexie.minKey], [chatId, Dexie.maxKey])
      .reverse()
      .offset(offset)
      .limit(limit)
      .toArray().then(rows => rows.reverse()), [])
  },

  /**
   * Save a message to IndexedDB. Upserts by server id or clientMsgId.
   * @param {Object} message
   */
  async saveMessage(message) {
    const db = getCacheDatabase()
    if (!message || message.chatId == null) return null
    return safeWrite(() => db.transaction('rw', db.messages, async () => upsertMessageRow(db, message)))
  },

  /** Accept through the existing upsert transaction and return its canonical row. */
  async acceptMessage(message, ownerId = null) {
    const db = getCacheDatabase()
    if (!message || message.chatId == null) return null
    const owner = requireCurrentOwner(ownerId)
    return safeWrite(() => db.transaction('rw', db.messages, async () => {
      requireCurrentOwner(owner)
      const localId = await upsertMessageRow(db, message)
      const accepted = localId == null ? null : await db.messages.get(localId)
      requireCurrentOwner(owner)
      if (!accepted) throw new Error('Message acceptance failed: missing cached row')
      return accepted
    }))
  },

  /**
   * Save multiple messages (batch insert for sync).
   * @param {Array} messages
   */
  async saveMessages(messages) {
    const db = getCacheDatabase()
    if (!messages || messages.length === 0) return
    await safeWrite(() => db.transaction('rw', db.messages, async () => {
      for (const message of messages) await upsertMessageRow(db, message)
    }))
  },

  /**
   * Get the latest message timestamp for a chat (for delta sync).
   * @param {number} chatId
   * @returns {Promise<string|null>}
   */
  async getLatestMessageTime(chatId) {
    const db = getCacheDatabase()
    const msgs = await safeRead(() => db.messages
      .where('chatId')
      .equals(chatId)
      .reverse()
      .sortBy('createdAt'), [])
    return msgs.length > 0 ? msgs[0].createdAt : null
  },

  /**
   * Clear all messages for a chat (e.g., on chat delete).
   * @param {number} chatId
   */
  async clearChatMessages(chatId) {
    const db = getCacheDatabase()
    await safeWrite(() => db.messages.where('chatId').equals(chatId).delete())
  },

  // ==================== Chats ====================

  /**
   * Get all cached chats, sorted by lastMessageAt descending.
   * @returns {Promise<Array>}
   */
  async getChats() {
    const db = getCacheDatabase()
    return safeRead(() => db.chats.orderBy('lastMessageAt').reverse().toArray(), [])
  },

  /**
   * Save or update a chat.
   * @param {Object} chat
   */
  async saveChat(chat) {
    const db = getCacheDatabase()
    if (!chat || !chat.id) return
    await safeWrite(() => db.chats.put(chat))
  },

  /**
   * Save multiple chats (batch for initial load).
   * @param {Array} chats
   */
  async saveChats(chats) {
    const db = getCacheDatabase()
    if (!chats || chats.length === 0) return
    await safeWrite(() => db.chats.bulkPut(chats))
  },

  /**
   * Delete a chat and its messages.
   * @param {number} chatId
   */
  async deleteChat(chatId) {
    const db = getCacheDatabase()
    const owner = requireCurrentOwner()
    await safeWrite(async () => {
      requireCurrentOwner(owner)
      await db.chats.delete(chatId)
      await db.messages.where('chatId').equals(chatId).delete()
      await db.pendingMessages.filter(row => rowBelongsTo(row, owner) && row.chatId === chatId).delete()
    })
  },

  // ==================== Contacts ====================

  /**
   * Get all cached contacts.
   * @returns {Promise<Array>}
   */
  async getContacts() {
    const db = getCacheDatabase()
    return safeRead(() => db.contacts.toArray(), [])
  },

  /**
   * Save or update contacts (batch).
   * @param {Array} contacts
   */
  async saveContacts(contacts) {
    const db = getCacheDatabase()
    if (!contacts || contacts.length === 0) return
    await safeWrite(() => db.contacts.bulkPut(contacts))
  },

  /**
   * Remove a contact.
   * @param {number} contactId
   */
  async removeContact(contactId) {
    const db = getCacheDatabase()
    await safeWrite(() => db.contacts.delete(contactId))
  },

  /**
   * Update online status for a contact.
   * @param {number} contactId
   * @param {boolean} isOnline
   */
  async updateContactStatus(contactId, isOnline) {
    const db = getCacheDatabase()
    await safeWrite(() => db.contacts.update(contactId, { isOnline }))
  },

  // ==================== Pending Messages (Offline Outbox) ====================

  /**
   * Queue a message for sending when back online.
   * @param {Object} pendingMsg - { chatId, content, messageType, fileUrl, clientMsgId, createdAt, status }
   */
  async queuePendingMessage(pendingMsg, ownerId = null) {
    const db = getCacheDatabase()
    const owner = requireCurrentOwner(ownerId)
    if (!pendingMsg || pendingMsg.clientMsgId == null) throw new Error('Pending message identity required')
    const candidate = {
      ...pendingMsg,
      ownerId: owner,
      status: 'pending',
      createdAt: pendingMsg.createdAt || new Date().toISOString()
    }
    return safeWrite(() => db.transaction('rw', db.pendingMessages, async () => {
      requireCurrentOwner(owner)
      const rows = (await db.pendingMessages.toArray()).filter(row => row.clientMsgId === candidate.clientMsgId)
      const existing = rows.find(row => rowBelongsTo(row, owner))
      if (existing) {
        if (!samePendingPayload(existing, candidate)) {
          throw new Error('Pending message identity conflict: client id reused with another target or content')
        }
        return existing.id
      }
      return db.pendingMessages.add(candidate)
    }))
  },

  /**
   * Get all pending messages (for retry on reconnect).
   * @returns {Promise<Array>}
   */
  async getPendingMessages(ownerId = null) {
    const db = getCacheDatabase()
    const owner = requireCurrentOwner(ownerId)
    return safeRead(() => db.pendingMessages
      .filter(row => rowBelongsTo(row, owner) && row.status !== 'sent')
      .toArray(), [])
  },

  /**
   * Mark a pending message as sent.
   * @param {number} id - local pending message id
   */
  async markPendingAsSent(id, ownerId = null) {
    const db = getCacheDatabase()
    const owner = requireCurrentOwner(ownerId)
    await safeWrite(() => db.pendingMessages.filter(row => rowBelongsTo(row, owner) && row.id === id).modify({ status: 'sent' }))
  },

  /**
   * Remove a pending message after successful ACK.
   * @param {number} id
   */
  async removePendingMessage(id, ownerId = null) {
    const db = getCacheDatabase()
    const owner = requireCurrentOwner(ownerId)
    await safeWrite(() => db.pendingMessages.filter(row => rowBelongsTo(row, owner) && row.id === id).delete())
  },

  /**
   * Remove all sent pending messages.
   */
  async clearSentPending(ownerId = null) {
    const db = getCacheDatabase()
    const owner = requireCurrentOwner(ownerId)
    await safeWrite(() => db.pendingMessages.filter(row => rowBelongsTo(row, owner) && row.status === 'sent').delete())
  },

  async applyRevisionPage(page) {
    const db = getCacheDatabase()
    const owner = requireCurrentOwner()
    if (dbDisabled) throw new Error('Durable sync unavailable')
    // The cursor may only advance in the same transaction as the final page.
    await db.transaction('rw', db.messages, db.chats, db.contacts, db.pendingMessages, db.syncMeta, async () => {
      for (const id of page.removedChatIds) {
        await db.chats.delete(id)
        await db.messages.where('chatId').equals(id).delete()
        await db.pendingMessages.filter(row => rowBelongsTo(row, owner) && row.chatId === id).delete()
      }
      for (const id of page.removedContactIds) await db.contacts.delete(id)
      for (const message of page.messages) {
        await upsertMessageRow(db, { ...message, failed: false, status: 'sent' })
        if (message.isSelf && message.clientMsgId) {
          const state = authorState(message)
          const identity = state.kind === 'known' ? { ...message, author: state.author } : null
          const rows = (await db.pendingMessages.toArray()).filter(row =>
            identity && row.clientMsgId === message.clientMsgId && exactPendingIdentity(row, identity, owner))
          for (const row of rows) await db.pendingMessages.delete(row.id)
        }
      }
      if (page.chats.length) await db.chats.bulkPut(page.chats)
      if (page.contacts.length) await db.contacts.bulkPut(page.contacts)
      if (page.complete) await db.syncMeta.put({ key: 'revision', timestamp: String(page.revision) })
    })
  },

  async updatePendingState(identity, status) {
    const db = getCacheDatabase()
    if (!['pending', 'sending', 'failed'].includes(status)) throw new Error('Invalid outbox state')
    const owner = requireCurrentOwner(identity?.ownerId)
    if (!messageAckKey(identity)) throw new Error('Pending message identity required')
    return safeWrite(() => db.transaction('rw', db.pendingMessages, async () => {
      requireCurrentOwner(owner)
      const rows = (await db.pendingMessages.toArray()).filter(row => row.clientMsgId === identity.clientMsgId)
      const matches = rows.filter(row => exactPendingIdentity(row, identity, owner))
      for (const row of matches) await db.pendingMessages.update(row.id, { status })
      return matches.length > 0
    }))
  },

  async acknowledgePending(identity, isCurrent = () => true) {
    const db = getCacheDatabase()
    const owner = requireCurrentOwner(identity?.ownerId)
    if (!messageAckKey(identity)) return false
    if (typeof isCurrent !== 'function') throw new TypeError('Pending ACK currentness callback required')
    const assertCurrent = () => {
      requireCurrentOwner(owner)
      if (!isCurrent()) throw new Error('Pending ACK context changed')
    }
    return safeWrite(() => {
      assertCurrent()
      return db.transaction('rw', db.pendingMessages, async () => {
        assertCurrent()
        const rows = (await db.pendingMessages.toArray()).filter(row => row.clientMsgId === identity.clientMsgId)
        assertCurrent()
        const matches = rows.filter(row => exactPendingIdentity(row, identity, owner))
        for (const row of matches) {
          await db.pendingMessages.delete(row.id)
          // Throw inside this original transaction so every staged delete rolls back.
          assertCurrent()
        }
        return matches.length > 0
      })
    })
  },

  // ==================== Sync Metadata ====================

  /**
   * Get last sync timestamp for an entity type.
   * @param {string} type - 'messages', 'chats', 'contacts'
   * @returns {Promise<string|null>}
   */
  async getLastSyncTime(type) {
    const db = getCacheDatabase()
    const meta = await safeRead(() => db.syncMeta.get(type), null)
    return meta ? meta.timestamp : null
  },

  /**
   * Update last sync timestamp.
   * @param {string} type
   * @param {string} timestamp - ISO string
   */
  async setLastSyncTime(type, timestamp) {
    const db = getCacheDatabase()
    await safeWrite(() => db.syncMeta.put({ key: type, timestamp }))
  },

  // ==================== Utility ====================

  /**
   * Clear all data (on logout).
   */
  async clearAll() {
    const db = getCacheDatabase()
    await safeWrite(async () => {
      await db.messages.clear()
      await db.chats.clear()
      await db.contacts.clear()
      await db.syncMeta.clear()
      await db.pendingMessages.clear()
    })
  },

  /**
   * Whether the local IndexedDB has been disabled (private mode, quota,
   * corrupted store, etc). Callers can use this to skip cache-only work.
   */
  isAvailable() {
    return !dbDisabled
  }
}

export default offlineStore
