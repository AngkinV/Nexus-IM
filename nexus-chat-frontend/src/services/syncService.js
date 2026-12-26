import { validateBoundedDelta, validateHistoryWindow, validateRevisionPage } from './revisionPaging.mjs'
import { canonicalUnsignedDecimal } from '../utils/messageReadState.mjs'
import { isMessageSelf, messageAckKey } from '../utils/messageAuthor.mjs'
import { sameId, normalizeUser } from '../utils/socialData.mjs'
/**
 * Sync service for incremental (delta) synchronization.
 * Implements WeChat-style delta sync: fetch only what changed since last sync.
 * Merges server delta into local IndexedDB + Pinia stores.
 */
import apiClient, { resolveFileUrl } from './api'
import offlineStore from './offlineStore'
import { getCacheDatabase, getCacheOwner } from './db'

// Only in-flight completion is shared. No background polling, store or second persisted cursor.
const deltaFlights = new WeakMap()
const receiptScope = Symbol('committed delta scope')
function cancelled(cause) {
  return cause?.code === 'DELTA_SYNC_CANCELLED' ? cause :
    Object.assign(new Error('Delta sync cancelled: account, namespace or abort changed'), { code: 'DELTA_SYNC_CANCELLED', cause })
}
function captureScope(stores) {
  const session = Object.freeze({ ...stores.userStore.captureSession() })
  const owner = canonicalUnsignedDecimal(session.owner)
  let storedOwner
  try { storedOwner = canonicalUnsignedDecimal(JSON.parse(session.storedUser)?.id) } catch { throw cancelled() }
  if (owner === '0' || storedOwner !== owner || !Number.isSafeInteger(session.revision) || session.revision < 0 ||
      typeof session.token !== 'string' || !session.token || session.token !== session.storedToken || getCacheOwner() !== owner) throw cancelled()
  const scope = { session, owner, userStore: stores.userStore, namespace: getCacheDatabase() }
  assertActive(scope)
  return scope
}
function assertActive(scope, signal) {
  if (signal?.aborted) throw cancelled(signal.reason)
  const now = scope.userStore.captureSession(), expected = scope.session
  if (now.owner !== expected.owner || now.token !== expected.token || now.revision !== expected.revision ||
      now.storedToken !== expected.storedToken || now.storedUser !== expected.storedUser ||
      getCacheOwner() !== scope.owner || getCacheDatabase() !== scope.namespace) throw cancelled()
  if (offlineStore.isAvailable() !== true) throw Object.assign(new Error('Durable delta sync unavailable'), { code: 'DELTA_SYNC_CACHE_UNAVAILABLE' })
}
function sameScope(left, right) {
  return left.namespace === right.namespace && left.owner === right.owner &&
    ['owner', 'token', 'revision', 'storedToken', 'storedUser'].every(key => left.session[key] === right.session[key])
}
function attachAbort(flight, signal) {
  if (!signal) return
  const abort = () => flight.controller.abort(cancelled(signal.reason))
  if (signal.aborted) abort()
  else {
    signal.addEventListener('abort', abort, { once: true })
    flight.cleanups.push(() => signal.removeEventListener('abort', abort))
  }
}
async function commitPage(scope, controller, page) {
  const check = () => assertActive(scope, controller.signal)
  const db = scope.namespace
  let transaction
  const abort = () => { if (transaction?.active !== false) transaction?.abort() }
  controller.signal.addEventListener('abort', abort, { once: true })
  try {
    check()
    // Nested original applyRevisionPage stays in the captured owner's transaction. A failed
    // post-await scope check rolls back messages/removals AND the original revision metadata.
    await db.transaction('rw', db.messages, db.chats, db.contacts, db.pendingMessages, db.syncMeta, async tx => {
      transaction = tx
      check()
      await offlineStore.applyRevisionPage(page)
      check()
    })
    check()
  } finally { controller.signal.removeEventListener('abort', abort) }
}
async function runDeltaSync(stores, scope, controller) {
  const check = () => assertActive(scope, controller.signal)
  const { session } = scope
  check()
  // The existing synthetic assistant is not a server membership.
  const knownRows = stores.chatStore.chats.filter(chat => chat.id !== 'ai-assistant').map(chat => ({ id: chat.id }))
  const known = knownRows.map(chat => canonicalUnsignedDecimal(chat.id))
  if (known.includes('0') || new Set(known).size !== known.length) throw new Error('Invalid known chat IDs')
  const contactRows = stores.contactStore.contacts.map(contact => ({ id: contact.id, key: canonicalUnsignedDecimal(contact.id) }))
  if (contactRows.some(contact => contact.key === '0') || new Set(contactRows.map(contact => contact.key)).size !== contactRows.length) throw new Error('Invalid known contact IDs')
  const identityToken = stores.contactStore.captureIdentityRevision()
  const chatToken = stores.chatStore.captureChatRevision?.()
  const savedRevision = await offlineStore.getLastSyncTime('revision')
  check()
  let revision = savedRevision == null ? '0' : canonicalUnsignedDecimal(savedRevision)
  let afterId = '0', upperRevision = null, membership = null, lastPage, pages = 0
  const results = { messages: 0, chats: 0, contacts: 0 }
  const seen = new Set(), bootstrapped = new Set(), staged = [], identities = new Map(), clientIds = new Map()
  const stage = dto => {
    const id = canonicalUnsignedDecimal(dto.id), key = JSON.stringify([String(dto.chatId), dto.author.type, dto.author.id])
    const clientKey = messageAckKey(dto)
    if ((identities.has(id) && identities.get(id) !== key) ||
        (clientKey && clientIds.has(clientKey) && clientIds.get(clientKey) !== id)) throw new Error('Conflicting staged message identity')
    identities.set(id, key)
    if (clientKey) clientIds.set(clientKey, id)
    staged.push(dto) // History/delta overlap is legal; original owner-cache upsert keeps the newer revision.
  }
  const get = async (url, params) => {
    check()
    const response = await apiClient.get(url, { params, signal: controller.signal,
      headers: { Authorization: `Bearer ${session.token}` },
      // Runs at dispatch after the original API request interceptor: it may not substitute
      // the current account's token into a request captured for this sync.
      transformRequest: [(data, headers) => {
        check()
        if (typeof headers.set === 'function') headers.set('Authorization', `Bearer ${session.token}`)
        else headers.Authorization = `Bearer ${session.token}`
        return data
      }] })
    check()
    if (response.status != null && response.status !== 200) throw Object.assign(new Error('Delta/history HTTP failure'), { response })
    return response.data
  }
  while (true) {
    const raw = await get('/sync/delta', { afterRevision: revision, afterId, upperRevision, limit: 100,
      knownChatIds: known.join(','), types: 'messages,chats,contacts' })
    check()
    const delta = validateBoundedDelta(raw, { afterRevision: revision, afterId, upperRevision, knownChatIds: known,
      authoritativeChatIds: membership, seenMessageIds: seen, userId: scope.owner, limit: 100 })
    upperRevision = delta.upperRevision; membership = delta.authoritativeChatIds; ++pages
    for (const dto of delta.messages) { seen.add(canonicalUnsignedDecimal(dto.id)); stage(dto) }
    for (const chatId of delta.bootstrapChatIds) {
      if (bootstrapped.has(chatId)) continue
      let beforeId = null
      const historyIds = new Set()
      while (true) {
        const historyRaw = await get(`/messages/chat/${chatId}/window`, { beforeId, size: 100, upperRevision })
        check()
        const history = validateHistoryWindow(historyRaw, { chatId, beforeId, upperRevision, seenMessageIds: historyIds, userId: scope.owner })
        for (const dto of history.messages) { historyIds.add(canonicalUnsignedDecimal(dto.id)); stage(dto) }
        if (!history.hasMore) break
        beforeId = history.nextBeforeId
      }
      bootstrapped.add(chatId)
    }
    results.messages += delta.messages.length; results.chats = delta.chats.length; results.contacts = delta.contacts.length
    lastPage = delta
    if (!delta.hasMore) break
    revision = delta.nextRevision; afterId = delta.nextId
  }
  check()
  const removed = knownRows.filter(chat => !membership.includes(String(chat.id))).map(chat => chat.id)
  const contactIds = new Set(lastPage.contacts.map(contact => String(contact.userId ?? contact.id)))
  const removedContacts = contactRows.filter(contact => !contactIds.has(contact.key)).map(contact => contact.id)
  const page = { messages: staged.map(dto => ({ ...stores.messageStore.normalizeServerMessage(dto), isSelf: isMessageSelf(dto, session.owner) })),
    chats: lastPage.chats.map(chat => ({ ...(stores.chatStore.preservePendingReadSnapshot?.(chat) ?? chat), _socialOwner: session.owner })),
    contacts: lastPage.contacts.map(dto => ({ ...normalizeUser(dto, resolveFileUrl), _socialOwner: session.owner })),
    removedChatIds: removed, removedContactIds: removedContacts, complete: true, revision: upperRevision, nextCursor: null }
  validateRevisionPage(page, `${revision}:${afterId}`)
  await commitPage(scope, controller, page)
  check()
  // Cache first, then the existing stores' typed-author upserts. Never clear retained history on bootstrap failure.
  for (const id of removed) { check(); stores.messageStore.clearMessages(id); stores.chatStore.removeChat(id) }
  for (const id of removedContacts) { check(); stores.contactStore.removeContact(id) }
  stores.chatStore.mergeChats(page.chats, session.owner, chatToken, identityToken)
  check()
  stores.contactStore.mergeContacts(page.contacts, identityToken)
  for (const dto of page.messages) { check(); stores.messageStore.addMessage(dto.chatId, dto) }
  check()
  const receipt = { status: 'COMPLETE', owner: scope.owner, sessionRevision: session.revision,
    namespace: scope.namespace.name, coveredRevision: upperRevision, pages }
  Object.defineProperty(receipt, receiptScope, { value: scope }) // Not serialized; no token in the public receipt.
  return { ...results, receipt: Object.freeze(receipt) }
}

const syncService = {

  /**
   * Perform delta sync for all entity types.
   * Called after WebSocket connects and IndexedDB loads.
   *
   * @param {Object} stores - { chatStore, messageStore, contactStore, userStore }
   * @returns {Promise<Object>} Existing { messages, chats, contacts } counts plus an account-scoped committed receipt.
   * Cancellation/errors reject; no partial-count success. An explicit abort cancels all waiters of this flight.
   */
  performDeltaSync(stores, { signal } = {}) {
    let scope
    try { scope = captureScope(stores) } catch (error) { return Promise.reject(error) }
    const previous = deltaFlights.get(stores.userStore)
    if (previous && sameScope(previous.scope, scope)) { attachAbort(previous, signal); return previous.promise }
    previous?.controller.abort(cancelled())
    const flight = { scope, controller: new AbortController(), cleanups: [], unsubscribe: null }
    deltaFlights.set(stores.userStore, flight)
    attachAbort(flight, signal)
    flight.promise = Promise.resolve().then(() => {
      assertActive(scope, flight.controller.signal)
      // In-flight synchronous account invalidation only; no persistent listener or poller.
      flight.unsubscribe = stores.userStore.$subscribe?.(() => {
        try { assertActive(scope, flight.controller.signal) } catch (error) { flight.controller.abort(error) }
      }, { flush: 'sync', detached: true })
      return runDeltaSync(stores, scope, flight.controller)
    }).catch(error => {
      try { assertActive(scope, flight.controller.signal) } catch (scopeError) { error = scopeError }
      flight.controller.abort(error)
      throw error
    }).finally(() => {
      flight.unsubscribe?.()
      for (const cleanup of flight.cleanups) cleanup()
      if (deltaFlights.get(stores.userStore) === flight) deltaFlights.delete(stores.userStore)
    })
    return flight.promise
  },

  // Later read/summary/jump consumers await THIS pipeline, not live events or a second sync lane.
  waitForDeltaSync(stores, options) {
    return this.performDeltaSync(stores, options).then(result => {
      if (!this.isDeltaSyncReceiptCurrent(stores, result.receipt)) throw cancelled()
      return result.receipt
    })
  },
  isDeltaSyncReceiptCurrent(stores, receipt) {
    const scope = receipt?.[receiptScope]
    if (!scope || scope.userStore !== stores.userStore || receipt.status !== 'COMPLETE') return false
    try { assertActive(scope); return true } catch { return false }
  },
  cancelDeltaSync(stores) {
    deltaFlights.get(stores.userStore)?.controller.abort(cancelled())
  },

  /**
   * Flush pending (offline) messages to the server.
   * Called when connection is restored.
   *
   * @param {Function} sendFn - WebSocket send function
   */
  async flushPendingMessages(sendFn, ownerId, isCurrent = () => true) {
    // If IndexedDB is unavailable (private mode, quota, corruption) there is
    // no offline outbox to flush — just return quietly instead of letting the
    // failure bubble up to Main.vue.
    if (typeof offlineStore.isAvailable === 'function' && !offlineStore.isAvailable()) {
      return
    }

    const pending = await offlineStore.getPendingMessages()
    if (pending.length === 0) return

    console.log(`[Sync] Flushing ${pending.length} pending messages`)

    for (const msg of pending) {
      if (!isCurrent()) return
      if (!sameId(msg.senderId, ownerId)) continue
      try {
        await sendFn({
          chatId: msg.chatId,
          senderId: msg.senderId,
          content: msg.content,
          messageType: msg.messageType,
          fileUrl: msg.fileUrl,
          clientMsgId: msg.clientMsgId,
          replyToMessageId: msg.replyToMessageId
        })
        if (!isCurrent()) return
        await offlineStore.removePendingMessage(msg.id)
      } catch (error) {
        console.error('[Sync] Failed to flush pending message:', error)
        break // Stop on first failure, retry later
      }
    }

    // Clean up successfully sent messages
    await offlineStore.clearSentPending()
  }
}

export default syncService
