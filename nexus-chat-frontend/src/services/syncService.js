import { validateRevisionPage } from './revisionPaging.mjs'
import { sameId, normalizeUser } from '../utils/socialData.mjs'
/**
 * Sync service for incremental (delta) synchronization.
 * Implements WeChat-style delta sync: fetch only what changed since last sync.
 * Merges server delta into local IndexedDB + Pinia stores.
 */
import apiClient, { resolveFileUrl } from './api'
import offlineStore from './offlineStore'

const syncService = {

  /**
   * Perform delta sync for all entity types.
   * Called after WebSocket connects and IndexedDB loads.
   *
   * @param {Object} stores - { chatStore, messageStore, contactStore, userStore }
   * @returns {Promise<Object>} - { messages, chats, contacts } counts of synced items
   */
  async performDeltaSync(stores) {
    const results = { messages: 0, chats: 0, contacts: 0 }
    const session = stores.userStore.captureSession()
    const current = () => session.revision === stores.userStore.captureSession().revision
    const known = stores.chatStore.chats.map(c => c.id).filter(id => /^\d+$/.test(String(id)))
    let revision = await offlineStore.getLastSyncTime('revision') || '0'
    let afterId = '0', upperRevision = null
    const seen = new Set()
    const bootstrapped = new Set()
    do {
      if (!current()) return results
      const response = await apiClient.get('/sync/delta', { params: {
        afterRevision: revision, afterId, upperRevision, limit: 100,
        knownChatIds: known.join(','), types: 'messages,chats,contacts'
      } })
      if (!current()) return results
      const delta = response.data
      if (delta.cursorReliable !== true || !Array.isArray(delta.authoritativeChatIds)) throw new Error('Unreliable sync cursor')
      upperRevision = delta.upperRevision
      const authoritative = new Set(delta.authoritativeChatIds.map(String))
      const removed = known.filter(id => !authoritative.has(String(id)))
      const contactIds = new Set((delta.contacts || []).map(c => String(c.userId ?? c.id)))
      const removedContacts = stores.contactStore.contacts.filter(c => !contactIds.has(String(c.id))).map(c => c.id)
      // Bootstrap new memberships BEFORE committing the final revision watermark.
      for (const chatId of delta.bootstrapChatIds || []) {
        if (bootstrapped.has(String(chatId))) continue
        let beforeId = null
        do {
          const history = await apiClient.get(`/messages/chat/${chatId}/window`, { params: { beforeId, size: 100 } })
          if (!current()) return results
          await offlineStore.saveMessages(history.data.messages.map(dto => ({ ...stores.messageStore.normalizeServerMessage(dto), isSelf: sameId(dto.senderId, session.owner) })))
          if (!current()) return results
          for (const dto of history.data.messages) stores.messageStore.addMessage(chatId, { ...stores.messageStore.normalizeServerMessage(dto), isSelf: sameId(dto.senderId, session.owner) })
          const next = history.data.hasMore ? history.data.nextBeforeId : null
          if (next != null && String(next) === String(beforeId)) throw new Error('Non-progressing history cursor')
          beforeId = next
        } while (beforeId != null)
        bootstrapped.add(String(chatId))
      }
      const page = { messages: (delta.messages || []).map(dto => ({ ...stores.messageStore.normalizeServerMessage(dto), isSelf: sameId(dto.senderId, session.owner) })),
        chats: delta.chats || [], contacts: (delta.contacts || []).map(dto => ({ ...normalizeUser(dto, resolveFileUrl), _socialOwner: session.owner })),
        removedChatIds: removed, removedContactIds: removedContacts, complete: !delta.hasMore, revision: String(delta.revision ?? upperRevision),
        nextCursor: delta.hasMore ? `${delta.nextRevision}:${delta.nextId}` : null }
      validateRevisionPage(page, `${revision}:${afterId}`)
      await offlineStore.applyRevisionPage(page)
      if (!current()) return results
      for (const id of removed) { stores.messageStore.clearMessages(id); stores.chatStore.removeChat(id) }
      for (const id of removedContacts) stores.contactStore.removeContact(id)
      stores.chatStore.mergeChats(page.chats, session.owner)
      stores.contactStore.mergeContacts(page.contacts, stores.contactStore.captureIdentityRevision())
      for (const message of page.messages) stores.messageStore.addMessage(message.chatId, message)
      results.messages += page.messages.length; results.chats = page.chats.length; results.contacts = page.contacts.length
      if (!delta.hasMore) return results
      const cursor = `${delta.nextRevision}:${delta.nextId}`
      if (seen.has(cursor) || cursor === `${revision}:${afterId}`) throw new Error('Non-progressing revision cursor')
      seen.add(cursor)
      revision = String(delta.nextRevision); afterId = String(delta.nextId)
    } while (current())
    return results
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
