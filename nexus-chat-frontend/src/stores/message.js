import { defineStore } from 'pinia'
import { ref, watch } from 'vue'
import { useUserStore } from './user'
import offlineStore from '@/services/offlineStore'
import { sameId } from '@/utils/socialData.mjs'
import {
    isMessageSelf,
    matchesTemporaryMessage,
    normalizeMessageAuthor,
    sameMessageIdentity,
    messageAckKey,
    resolveAckAuthor
} from '@/utils/messageAuthor.mjs'

export const useMessageStore = defineStore('message', () => {
    const messages = ref({}) // chatId -> messages array
    const userStore = useUserStore()
    const chatGenerations = new Map()
    const getChatGeneration = chatId => chatGenerations.get(String(chatId)) || 0
    watch([() => userStore.currentUser?.id, () => userStore.token], () => { messages.value = {}; typingUsers.value = {}; chatGenerations.clear() }, { flush: 'sync' })
    const typingUsers = ref({}) // chatId -> userId array

    function getMessages(chatId) {
        return messages.value[chatId] || []
    }

    function storedAckKey(message) {
        if (Object.prototype.hasOwnProperty.call(message || {}, 'author')) return messageAckKey(message)
        return messageAckKey({ ...message, author: { type: 'USER', id: message?.senderId } })
    }

    function revisionValue(value) {
        if (typeof value === 'number' && (!Number.isSafeInteger(value) || value < 0)) return null
        if (typeof value !== 'number' && (typeof value !== 'string' || !/^[0-9]+$/.test(value))) return null
        try { return BigInt(value) } catch { return null }
    }

    function rejectsRevision(message, updates) {
        if (updates?.revision == null) return false
        const incoming = revisionValue(updates.revision)
        if (incoming == null) return true
        const existing = revisionValue(message.revision)
        return existing != null && existing > incoming
    }

    function assignMessageUpdates(message, updates) {
        const patch = Object.fromEntries(Object.entries(updates).filter(([, value]) => value !== undefined))
        // Partial DTOs/ACKs must not erase canonical identity or a known cursor.
        for (const key of ['id', 'chatId', 'clientMsgId', 'senderId', 'author', 'revision', 'sequenceNumber']) {
            if (patch[key] == null && message[key] != null) delete patch[key]
        }
        if (message.clientMsgId && patch.clientMsgId === '') delete patch.clientMsgId
        Object.assign(message, patch)
        Object.assign(message, normalizeMessageAuthor(message, userStore.currentUser?.id))
    }

    function setMessages(chatId, messageList) {
        messages.value[chatId] = messageList.map(message => normalizeMessageAuthor(message, userStore.currentUser?.id))
    }

    /**
     * Add a message with dual deduplication (server id + clientMsgId).
     * Also persists to IndexedDB for offline-first support.
     */
    function addMessage(chatId, message) {
        message = normalizeMessageAuthor(message, userStore.currentUser?.id)
        if (!messages.value[chatId]) {
            messages.value[chatId] = []
        }

        // Server ids and client request ids share the same typed-author boundary.
        const existing = messages.value[chatId].find(m => sameMessageIdentity(m, message))
        if (existing) {
            if (rejectsRevision(existing, message)) return
            const delivered = existing.status === 'delivered' || message.status === 'delivered'
            assignMessageUpdates(existing, message)
            if (!String(message.id).startsWith('temp-')) { existing.failed = false; existing.status = delivered ? 'delivered' : 'sent' }
            offlineStore.saveMessage({ ...existing, chatId }).catch(() => {})
            return
        }

        messages.value[chatId].push(message)

        // Write-through to IndexedDB (fire-and-forget)
        offlineStore.saveMessage({ ...message, chatId }).catch(() => {})
    }

    /**
     * Replace an optimistic message matched by clientMsgId AND its real typed author.
     * Returns true if replacement was made.
     */
    function replaceByClientMsgId(chatId, clientMsgId, realMessage) {
        if (!messages.value[chatId] || !clientMsgId || !realMessage) return false

        const incoming = normalizeMessageAuthor({
            ...realMessage,
            clientMsgId: realMessage.clientMsgId ?? clientMsgId
        }, userStore.currentUser?.id)
        if (String(incoming.clientMsgId) !== String(clientMsgId)) return false
        const incomingKey = storedAckKey(incoming)
        if (!incomingKey) return false
        const idx = messages.value[chatId].findIndex(m =>
            String(m.chatId ?? chatId) === String(chatId) && storedAckKey(m) === incomingKey)
        if (idx !== -1) {
            const existing = messages.value[chatId][idx]
            if (rejectsRevision(existing, incoming)) return false
            const delivered = existing.status === 'delivered' || incoming.status === 'delivered'
            const replacement = { ...existing }
            assignMessageUpdates(replacement, incoming)
            replacement.failed = false
            replacement.status = delivered ? 'delivered' : 'sent'
            messages.value[chatId][idx] = replacement
            offlineStore.saveMessage({ ...replacement, chatId }).catch(() => {})
            return true
        }
        return false
    }

    /**
     * Partial updates must carry the ACK's typed author, not inherit a client-id match.
     */
    async function updateMessageByClientMsgId(chatId, clientMsgId, updates, isCurrent = () => true, beforeMemory = null) {
        if (!messages.value[chatId] || !clientMsgId || !updates || typeof updates !== 'object' || typeof isCurrent !== 'function'
            || (beforeMemory != null && typeof beforeMemory !== 'function')) return false
        if ((updates.chatId != null && !sameId(updates.chatId, chatId)) ||
            (updates.clientMsgId != null && !sameId(updates.clientMsgId, clientMsgId))) return false

        // Resolve raw presence before any normalization: explicit null/undefined
        // authors never become legacy USER ACKs.
        const incomingKey = storedAckKey({ ...updates, chatId, clientMsgId })
        if (!incomingKey) return false
        const target = messages.value[chatId]
        const matches = target.filter(m =>
            String(m.chatId ?? chatId) === String(chatId) && storedAckKey(m) === incomingKey)
        if (matches.length !== 1) return false
        const msg = matches[0]
        if (updates.id != null && !String(msg.id).startsWith('temp-') && !sameId(msg.id, updates.id)) return false
        if (rejectsRevision(msg, updates)) return false

        const account = userStore.captureSession(), generation = getChatGeneration(chatId)
        const current = () => {
            const now = userStore.captureSession()
            const currentMatches = messages.value[chatId]?.filter(m =>
                String(m.chatId ?? chatId) === String(chatId) && storedAckKey(m) === incomingKey)
            return useUserStore() === userStore && sameId(account.owner, userStore.currentUser?.id)
                && ['owner', 'token', 'revision', 'storedToken', 'storedUser'].every(field => account[field] === now[field])
                && generation === getChatGeneration(chatId) && messages.value[chatId] === target
                && currentMatches?.length === 1 && currentMatches[0] === msg
                && isCurrent()
        }
        if (!current()) return false
        const candidate = { ...msg }
        assignMessageUpdates(candidate, updates)
        if (msg.status === 'delivered' && updates.status === 'sent') candidate.status = 'delivered'
        if (updates.status === 'sent' || updates.status === 'delivered') candidate.failed = false
        // One original transaction, canonical row AFTER commit. Rejection is not
        // a fatal fallback and cannot mutate memory or settle a pending ACK.
        const accepted = await offlineStore.acceptMessage({ ...candidate, chatId }, account.owner)
        if (!current()) return false
        let patch
        if (accepted === undefined) {
            if (offlineStore.isAvailable()) throw new Error('ACK canonical acceptance missing while cache is available')
            // Successful undefined + disabled cache only. Apply ACK metadata to
            // the CURRENT row; never invent a canonical cache/queue receipt.
            patch = updates
        } else {
            if (!accepted || typeof accepted !== 'object' || Array.isArray(accepted)) throw new Error('ACK canonical acceptance missing')
            if (storedAckKey(accepted) !== incomingKey || !sameId(accepted.chatId, chatId)
                || !sameId(accepted.id, candidate.id)
                || (updates.sequenceNumber != null && !sameId(accepted.sequenceNumber, updates.sequenceNumber))) {
                throw new Error('ACK canonical identity conflict')
            }
            patch = accepted
        }
        const memoryCurrent = () => current() && !rejectsRevision(msg, patch)
            && (updates.id == null || String(msg.id).startsWith('temp-') || sameId(msg.id, updates.id))
        if (!memoryCurrent()) return false
        if (beforeMemory) {
            // The callback receives this store's row/array/chat-generation guard
            // composed with the caller's pending/session/transport guard.
            await beforeMemory(memoryCurrent)
            if (!memoryCurrent()) return false
        }
        const delivered = msg.status === 'delivered'
        assignMessageUpdates(msg, patch)
        if (delivered && updates.status === 'sent') msg.status = 'delivered'
        if (updates.status === 'sent' || updates.status === 'delivered') msg.failed = false
        return true
    }

    function updateMessage(chatId, messageId, updates) {
        if (!messages.value[chatId] || messageId == null || !updates || typeof updates !== 'object') return false
        if (updates.chatId != null && !sameId(updates.chatId, chatId)) return false
        const matches = messages.value[chatId].filter(m => sameId(m.id, messageId))
        if (matches.length !== 1) return false
        const msg = matches[0]
        if (rejectsRevision(msg, updates)) return false
        if (revisionValue(msg.revision) != null && updates.revision == null &&
            ['content', 'type', 'fileUrl', 'isEdited', 'editedAt', 'editCount', 'isRecalled', 'recalledAt', 'reactions'].some(key =>
                updates[key] !== undefined && updates[key] !== msg[key])) return false
        if (updates.author != null) {
            const author = resolveAckAuthor(updates)
            const storedAuthor = resolveAckAuthor(msg, { fallbackUserId: msg.senderId })
            if (!author || (storedAuthor && (storedAuthor.type !== author.type || !sameId(storedAuthor.id, author.id)))) return false
        }
        const wasDelivered = msg.status === 'delivered'
        assignMessageUpdates(msg, updates)
        if (wasDelivered && updates.status && updates.status !== 'delivered') msg.status = 'delivered'
        offlineStore.saveMessage({ ...msg, chatId }).catch(() => {})
        return true
    }

    function applyServerMessage(chatId, serverMessage) {
        if (!serverMessage) return false
        return updateMessage(chatId, serverMessage.id, normalizeServerMessage(serverMessage))
    }

    function updateReactions(chatId, messageId, reactions, revision = undefined) {
        const updates = { reactions: reactions || [] }
        if (revision != null) updates.revision = revision
        return updateMessage(chatId, messageId, updates)
    }

    function normalizeServerMessage(payload) {
        return normalizeMessageAuthor({
            id: payload.id,
            chatId: payload.chatId,
            senderId: payload.senderId,
            ...(Object.prototype.hasOwnProperty.call(payload, 'author')
                ? { author: payload.author } : {}),
            invokingUserId: payload.invokingUserId,
            source: payload.source,
            senderName: payload.senderNickname,
            senderAvatar: payload.senderAvatar,
            content: payload.content,
            type: payload.messageType?.toUpperCase() || 'TEXT',
            fileUrl: payload.fileUrl,
            fileId: payload.fileId,
            fileName: payload.fileName,
            fileSize: payload.fileSize,
            mimeType: payload.mimeType,
            downloadUrl: payload.downloadUrl,
            previewUrl: payload.previewUrl,
            timestamp: payload.createdAt,
            createdAt: payload.createdAt,
            isRead: payload.isRead,
            isEdited: payload.isEdited,
            editedAt: payload.editedAt,
            editCount: payload.editCount || 0,
            canEdit: payload.canEdit,
            canRecall: payload.canRecall,
            isRecalled: payload.isRecalled,
            recalledAt: payload.recalledAt,
            replyToMessageId: payload.replyToMessageId,
            replyToMessage: payload.replyToMessage,
            reactions: payload.reactions || [],
            deliveredCount: payload.deliveredCount || 0,
            readCount: payload.readCount || 0,
            clientMsgId: payload.clientMsgId,
            revision: payload.revision,
            sequenceNumber: payload.sequenceNumber
        }, userStore.currentUser?.id)
    }

    // Legacy senderId argument stays positional; matching uses the real typed author.
    function replaceTemporaryMessage(chatId, _senderId, realMessage) {
        realMessage = normalizeMessageAuthor(realMessage, userStore.currentUser?.id)
        if (!messages.value[chatId] || String(realMessage?.chatId ?? chatId) !== String(chatId)) return false

        const tempIndex = messages.value[chatId].findIndex(m => matchesTemporaryMessage(m, realMessage))

        if (tempIndex !== -1) {
            const existing = messages.value[chatId][tempIndex]
            if (rejectsRevision(existing, realMessage)) return false
            const replacement = { ...existing }
            assignMessageUpdates(replacement, realMessage)
            if (existing.status === 'delivered') replacement.status = 'delivered'
            messages.value[chatId][tempIndex] = replacement
            offlineStore.saveMessage({ ...replacement, chatId }).catch(() => {})
            return true
        }
        return false
    }

    function mergeMessages(chatId, rows, persist = true) {
        const merged = [...getMessages(chatId)]
        for (const incoming of rows) {
            const row = normalizeMessageAuthor(incoming, userStore.currentUser?.id)
            const existing = merged.find(m => sameMessageIdentity(m, row))
            if (existing) {
                if (rejectsRevision(existing, row)) continue
                const status = existing.status === 'delivered' || row.status === 'delivered' ? 'delivered' : existing.status
                assignMessageUpdates(existing, row)
                if (!String(existing.id).startsWith('temp-')) {
                    existing.failed = false
                    existing.status = status === 'delivered' ? 'delivered' : 'sent'
                }
            } else merged.push({ ...row })
        }
        merged.sort((a, b) => {
            if (a.sequenceNumber != null && b.sequenceNumber != null) {
                const left = BigInt(a.sequenceNumber), right = BigInt(b.sequenceNumber)
                if (left !== right) return left < right ? -1 : 1
            }
            return (Date.parse(a.createdAt || a.timestamp) || 0) - (Date.parse(b.createdAt || b.timestamp) || 0)
        })
        messages.value[chatId] = merged
        if (persist) offlineStore.saveMessages(merged.map(m => ({ ...m, chatId }))).catch(() => {})
    }

    function prependMessages(chatId, messageList) {
        mergeMessages(chatId, messageList)
    }

    function markMessageAsRead(chatId, messageId) {
        const chatMessages = messages.value[chatId]
        if (chatMessages) {
            const message = chatMessages.find(m => m.id === messageId)
            if (message) {
                message.isRead = true
            }
        }
    }

    /**
     * Mark all messages in a chat as read (batch read receipt).
     */
    function markAllMessagesRead(chatId, userId) {
        const chatMessages = messages.value[chatId]
        if (!chatMessages) return

        chatMessages.forEach(msg => {
            if (!isMessageSelf(msg, userId)) {
                msg.isRead = true
            }
        })
    }

    /**
     * Mark a message as delivered (double-tick style).
     */
    function markMessageDelivered(chatId, messageId, revision = undefined) {
        const updates = { status: 'delivered' }
        if (revision != null) updates.revision = revision
        return updateMessage(chatId, messageId, updates)
    }

    /**
     * Mark a message as failed by clientMsgId.
     */
    function markMessageFailed(chatId, clientMsgId, author = null) {
        const chatMessages = messages.value[chatId]
        if (!chatMessages) return false
        const expectedKey = author ? messageAckKey({ chatId, clientMsgId, author }) : null

        const msg = chatMessages.find(m => {
            if (String(m.chatId ?? chatId) !== String(chatId)) return false
            if (expectedKey) return storedAckKey(m) === expectedKey
            return m.clientMsgId === clientMsgId && isMessageSelf(m, userStore.currentUser?.id)
        })
        if (msg && msg.status !== 'sent' && msg.status !== 'delivered') {
            msg.failed = true
            msg.status = 'failed'
            return true
        }
        return false
    }

    /**
     * Remove a single message (used when resending a failed message).
     */
    function removeMessage(chatId, messageId) {
        const chatMessages = messages.value[chatId]
        if (!chatMessages) return
        const idx = chatMessages.findIndex(m => m.id === messageId)
        if (idx !== -1) chatMessages.splice(idx, 1)
    }

    function addTypingUser(chatId, userId) {
        if (!typingUsers.value[chatId]) {
            typingUsers.value[chatId] = []
        }
        if (!typingUsers.value[chatId].includes(userId)) {
            typingUsers.value[chatId].push(userId)
        }
    }

    function removeTypingUser(chatId, userId) {
        if (typingUsers.value[chatId]) {
            typingUsers.value[chatId] = typingUsers.value[chatId].filter(id => id !== userId)
        }
    }

    function getTypingUsers(chatId) {
        return typingUsers.value[chatId] || []
    }

    // Mark the last temporary message as failed (for send error handling)
    function markLastMessageFailed(chatId) {
        if (!messages.value[chatId]) return

        for (let i = messages.value[chatId].length - 1; i >= 0; i--) {
            const msg = messages.value[chatId][i]
            if (String(msg.id).startsWith('temp-') && isMessageSelf(msg, userStore.currentUser?.id)) {
                msg.failed = true
                msg.status = 'failed'
                break
            }
        }
    }

    // Clear all messages for a chat (used when deleting chat)
    function clearMessages(chatId) {
        chatGenerations.set(String(chatId), getChatGeneration(chatId) + 1)
        delete messages.value[chatId]
        offlineStore.clearChatMessages(chatId).catch(() => {})
    }

    /**
     * Load messages for a chat from IndexedDB (offline-first).
     * Returns the loaded messages.
     */
    async function loadFromCache(chatId, limit = 50, isCurrent = () => true) {
        try {
            const session = userStore.captureSession()
            const generation = getChatGeneration(chatId)
            const cached = await offlineStore.getMessages(chatId, limit)
            if (session.revision !== userStore.captureSession().revision || generation !== getChatGeneration(chatId) || !isCurrent()) return []
            const restored = cached.map(message => normalizeMessageAuthor(message, userStore.currentUser?.id))
            if (restored.length > 0) {
                // Cache must not overwrite messages/ACKs received while IndexedDB was reading.
                const live = getMessages(chatId)
                messages.value[chatId] = restored
                mergeMessages(chatId, live, false)
            }
            return restored
        } catch (e) {
            console.error('[MessageStore] Failed to load from cache:', e)
            return []
        }
    }

    return {
        messages,
        getMessages,
        setMessages,
        addMessage,
        replaceByClientMsgId,
        updateMessageByClientMsgId,
        updateMessage,
        applyServerMessage,
        updateReactions,
        normalizeServerMessage,
        replaceTemporaryMessage,
        prependMessages,
        markMessageAsRead,
        markAllMessagesRead,
        markMessageDelivered,
        markMessageFailed,
        removeMessage,
        markLastMessageFailed,
        clearMessages,
        loadFromCache,
        mergeMessages,
        getChatGeneration,
        addTypingUser,
        removeTypingUser,
        getTypingUsers
    }
})
