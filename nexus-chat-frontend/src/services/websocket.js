import { isKnownExpiredJwt, navigateToLogin } from '@/utils/sessionGuard.js'
import { watch } from 'vue'
import { parseTypedEvent, sameId } from '@/utils/socialData.mjs'
import { Client } from '@stomp/stompjs'
import SockJS from 'sockjs-client'
import { useMessageStore } from '@/stores/message'
import { useChatStore } from '@/stores/chat'
import { useContactStore } from '@/stores/contact'
import { useUserStore } from '@/stores/user'
import { useConnectionStore } from '@/stores/connection'
import { useSettingsStore } from '@/stores/settings'
import { playMessageSound, playSendSound, playErrorSound } from '@/utils/uiSound'
import { resolveFileUrl } from '@/services/api'
import { WS_URL } from '@/services/runtimeConfig'
import i18n from '@/locales/i18n'
import offlineStore from './offlineStore'
import apiClient from './api'
import { rememberSignOut, signOutMessageKey } from '@/utils/loginSecurity.js'
import { isMessageSelf, messageAckKey, normalizeMessageAuthor, resolveAckAuthor, resolveMessageAuthor, sameMessageIdentity } from '@/utils/messageAuthor.mjs'
import { canonicalUnsignedDecimal, normalizeMessageReadState } from '@/utils/messageReadState.mjs'
import syncService from './syncService'
import { getCacheDatabase } from './db'

// Receive capability only; an authenticated CONNECT never grants AGENT write permission.
export const MessageProtocol = Object.freeze({ LEGACY_USER: 'LEGACY_USER', TYPED_AUTHOR_V1: 'TYPED_AUTHOR_V1' })
export const MESSAGE_PROTOCOL_HEADER = 'X-Nexus-Message-Protocol'

/**
 * Call signaling message types
 */
export const CallSignalType = {
    // Call initiation & response
    CALL_INVITE: 'CALL_INVITE',
    CALL_ACCEPT: 'CALL_ACCEPT',
    CALL_REJECT: 'CALL_REJECT',
    CALL_CANCEL: 'CALL_CANCEL',
    CALL_BUSY: 'CALL_BUSY',
    CALL_TIMEOUT: 'CALL_TIMEOUT',
    CALL_END: 'CALL_END',
    // WebRTC signaling
    CALL_OFFER: 'CALL_OFFER',
    CALL_ANSWER: 'CALL_ANSWER',
    CALL_ICE_CANDIDATE: 'CALL_ICE_CANDIDATE',
    // In-call controls
    CALL_MUTE: 'CALL_MUTE',
    CALL_VIDEO_TOGGLE: 'CALL_VIDEO_TOGGLE'
}

/**
 * Generate a UUID v4 for client message deduplication.
 */
function generateClientMsgId() {
    return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, c => {
        const r = Math.random() * 16 | 0
        return (c === 'x' ? r : (r & 0x3 | 0x8)).toString(16)
    })
}

/**
 * Decode the session id (`sid`) claim from a JWT without verifying it.
 * Used to tell whether a FORCE_LOGOUT targets this very device.
 */
function decodeJwtSid(token) {
    try {
        const b64 = token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/')
        const padded = b64 + '='.repeat((4 - b64.length % 4) % 4)
        return JSON.parse(atob(padded)).sid || null
    } catch (e) {
        return null
    }
}

function positiveIdentity(value) {
    if (typeof value === 'number') return Number.isSafeInteger(value) && value > 0
    return typeof value === 'string' && /^[1-9][0-9]*$/.test(value)
}

function ackHasServerFields(payload) {
    return positiveIdentity(payload?.serverMsgId) && positiveIdentity(payload?.sequenceNumber)
}

function userAuthorFromQueuedPayload(payload) {
    const author = resolveAckAuthor({ author: { type: 'USER', id: payload?.senderId } })
    return author?.type === 'USER' ? author : null
}

export function pendingIdentityFromPayload(payload, ownerId) {
    let declared = null
    if (Object.prototype.hasOwnProperty.call(payload || {}, 'author')) {
        declared = resolveAckAuthor(payload)
        if (!declared || declared.type !== 'USER') return null
    }
    const author = userAuthorFromQueuedPayload(payload)
    if (declared && !sameId(declared.id, author?.id)) return null
    if (!author) return null
    const identity = {
        ownerId,
        chatId: payload.chatId,
        clientMsgId: payload.clientMsgId,
        author
    }
    return messageAckKey(identity) ? identity : null
}

export function matchPendingAck(pendingAcks, data, { currentUserId, generation, transport } = {}) {
    const payload = data?.payload
    const author = resolveAckAuthor(payload, { fallbackUserId: currentUserId })
    const key = messageAckKey(payload, { fallbackUserId: currentUserId })
    if (!author || !key || !ackHasServerFields(payload)) return null
    const pending = pendingAcks?.get(key)
    const expectedAuthor = pending?.expectedAuthor
    if (!pending || pending.key !== key || pending.generation !== generation ||
        pending.transport !== transport || !sameId(pending.ownerId, currentUserId) ||
        !expectedAuthor || expectedAuthor.type !== author.type || String(expectedAuthor.id) !== String(author.id) ||
        messageAckKey(pending.identity) !== key) return null
    return { key, author, pending }
}

export function expirePendingAck(pendingAcks, key, entry, { currentUserId, generation, transport } = {}) {
    if (pendingAcks?.get(key) !== entry || entry?.generation !== generation ||
        entry?.transport !== transport || !sameId(entry?.ownerId, currentUserId)) return false
    clearTimeout(entry.timeout)
    pendingAcks.delete(key)
    entry.reject(new Error('Message ACK timeout'))
    return true
}

export class WebSocketService {
    constructor() {
        this.generation = 0
        this.reconnectTimer = null
        this.client = null
        this.connected = false
        this.reconnectAttempts = 0
        this.maxReconnectAttempts = Infinity
        this.reconnectDelay = 1000
        this.maxReconnectDelay = 30000
        this.onConnectCallback = null
        this.currentUserId = null
        this.visibilityHandler = null
        this.readController = null
        this.readSession = null
        this.heartbeatInterval = null
        this.serverHeartbeatInterval = null
        this.lastHeartbeatResponse = Date.now()
        // ACK tracking: [chatId, author.type, author.id, clientMsgId] -> entry
        this.pendingAcks = new Map()
        // Call signaling callback
        this.onCallSignal = null
        // Set when the server force-logs-out this device, to stop reconnects.
        this.forcedLogout = false
    }

    stopForExpiredSession() {
        const token = localStorage.getItem('token')
        if (!isKnownExpiredJwt(token)) return false
        const store = useUserStore()
        const session = store.captureSession()
        // Stop even if storage and memory disagree; never revoke a different login.
        this.disconnect()
        if (store.expireSession(token, session)) navigateToLogin()
        return true
    }

    connect(userId, onConnectCallback = null) {
        if (!sameId(useUserStore().currentUser?.id, userId)) return
        if (this.stopForExpiredSession()) return
        if (this.connected && sameId(this.currentUserId, userId)) {
            if (onConnectCallback) onConnectCallback()
            return
        }

        if (this.client) this.disconnect()
        this.forcedLogout = false
        // A reconnect creates a new transport generation. Old ACK callbacks and
        // promises cannot cross into the new transport.
        if (this.pendingAcks.size) this.rejectPendingAcks(new Error('Transport replaced'))
        const generation = ++this.generation
        const current = () => generation === this.generation && sameId(useUserStore().currentUser?.id, userId) &&
            localStorage.getItem('token') === token && useUserStore().token === token
        this.currentUserId = userId
        this.stopOwnerWatch = watch(() => useUserStore().currentUser?.id, owner => {
            if (!sameId(owner, userId)) this.disconnect()
        }, { flush: 'sync' })
        this.onConnectCallback = onConnectCallback
        useConnectionStore().markConnecting()
        const socket = new SockJS(WS_URL)

        // Get JWT token for authentication
        const token = localStorage.getItem('token')
        const authSession = useUserStore().captureSession()
        this.readSession = Object.freeze({ ...authSession })
        this.readController = new AbortController()

        this.client = new Client({
            webSocketFactory: () => socket,
            connectHeaders: {
                ...(token ? { Authorization: `Bearer ${token}` } : {}),
                [MESSAGE_PROTOCOL_HEADER]: MessageProtocol.TYPED_AUTHOR_V1
            },
            reconnectDelay: 0,
            heartbeatIncoming: 10000,
            heartbeatOutgoing: 10000,

            onConnect: () => {
                if (!current()) return
                console.log('WebSocket connected')
                this.connected = true
                useConnectionStore().markConnected()
                this.reconnectAttempts = 0
                this.lastHeartbeatResponse = Date.now()

                // Subscribe to unified user channel (no more per-chat subscriptions)
                this.subscribeToTopics(userId)

                // Presence belongs to authenticated server connection lifecycle.

                // Start heartbeat monitors
                // STOMP negotiated heartbeats detect dead transports.
                this.startServerHeartbeat()

                // Setup page visibility handler
                this.setupVisibilityHandler()

                if (this.onConnectCallback) {
                    Promise.resolve(this.onConnectCallback()).catch(e => console.error('[WebSocket] Snapshot failed', e))
                }
            },

            onStompError: (frame) => {
                if (!current()) return
                useContactStore().invalidatePresence()
                console.error('STOMP error:', frame)
                this.connected = false
                this.readController?.abort()
                useConnectionStore().markConnecting()
            },

            onWebSocketClose: (event) => {
                if (!current()) return
                if (event?.code === 4001 && signOutMessageKey(event.reason) &&
                    this.endRevokedSession(token, authSession, event.reason)) return
                useContactStore().invalidatePresence()
                console.log('WebSocket closed')
                this.connected = false
                this.readController?.abort()
                useConnectionStore().markConnecting()
                this.stopHeartbeatMonitor()
                this.stopServerHeartbeat()
                this.attemptReconnect(userId)
            }
        })

        this.client.activate()
    }

    /**
     * Subscribe to USER compatibility and typed-author notification lanes.
     * Both lanes share the same acceptance/ACK handler; contacts/private chat routes stay unchanged.
     */
    subscribeToTopics(userId) {
        const client = this.client, generation = this.generation
        const subscribe = (topic, handler) => client.subscribe(topic, message => {
            if (client !== this.client || generation !== this.generation || !sameId(useUserStore().currentUser?.id, userId)) return
            const data = parseTypedEvent(message)
            if (!data) { console.warn('[WebSocket] Invalid typed event'); return }
            try { return handler({ body: JSON.stringify(data) }) } catch (e) { console.error('[WebSocket] Event rejected', data.type, e) }
        })
        // Both routes keep the same C1 acceptance/ACK handler and owner/transport generation guards.
        const handleMessages = (message) => {
            this.updateHeartbeat()
            const data = parseTypedEvent(message)
        if (!data) return

            switch (data.type) {
                case 'CHAT_MESSAGE':
                    this.handleChatMessage(data).catch(e => console.warn('[WebSocket] Message acceptance failed', e))
                    break
                case 'MESSAGE_ACK':
                    return this.handleMessageAck(data).catch(e => console.warn('[WebSocket] ACK acceptance failed', e))
                case 'MESSAGE_DELIVERED':
                    this.handleMessageDelivered(data)
                    break
                case 'MESSAGE_DELIVERY_FAILED':
                    this.handleMessageDeliveryFailed(data)
                    break
                case 'MESSAGE_EDITED':
                case 'MESSAGE_RECALLED':
                    this.handleMessageUpdated(data)
                    break
                case 'MESSAGE_REACTION_UPDATED':
                    this.handleMessageReactionUpdated(data)
                    break
                case 'TYPING':
                    this.handleTypingIndicator(data)
                    break
                case 'MESSAGE_READ':
                    this.handleReadReceipt(data).catch(e => console.warn('[WebSocket] Read-state acceptance failed', e))
                    break
                case 'USER_PROFILE_UPDATED':
                    useContactStore().updateUserPresence(data.payload.userId ?? data.payload.id, data.payload)
                    break
                case 'USER_STATUS_CHANGED':
                case 'CONTACT_STATUS_CHANGED':
                    useContactStore().updateUserPresence(data.payload.userId, data.payload)
                    break
                case 'GROUP_CREATED':
                case 'CHAT_CREATED':
                case 'GROUP_MEMBER_ADDED':
                case 'GROUP_MEMBER_REMOVED':
                case 'GROUP_MEMBER_JOINED':
                case 'GROUP_MEMBER_LEFT':
                case 'GROUP_UPDATED':
                case 'GROUP_DELETED':
                case 'GROUP_ADMIN_CHANGED':
                case 'GROUP_OWNERSHIP_TRANSFERRED':
                    this.handleChatEvent({ body: JSON.stringify(data) })
                    break
                // Call signaling
                case 'CALL_INVITE':
                case 'CALL_ACCEPT':
                case 'CALL_REJECT':
                case 'CALL_CANCEL':
                case 'CALL_BUSY':
                case 'CALL_TIMEOUT':
                case 'CALL_END':
                case 'CALL_OFFER':
                case 'CALL_ANSWER':
                case 'CALL_ICE_CANDIDATE':
                case 'CALL_MUTE':
                case 'CALL_VIDEO_TOGGLE':
                    this.handleCallSignal(data)
                    break
                case 'ERROR':
                    this.handleError(data)
                    break
                case 'FORCE_LOGOUT':
                    this.handleForceLogout(data)
                    break
                default:
                    console.log('Unhandled message type via user channel:', data.type)
            }
        }
        // USER compatibility route stays subscribed; only declared typed sessions may use the second route.
        subscribe(`/topic/user.${userId}.messages`, handleMessages)
        subscribe(`/topic/user.${userId}.messages.typed-author-v1`, handleMessages)

        // Contact events channel
        subscribe(`/topic/user.${userId}.contacts`, (message) => {
            this.updateHeartbeat()
            this.handleContactEvent(message)
        })

        // Chat events (new chats created via /user/queue/chats)
        subscribe('/user/queue/chats', (message) => {
            this.updateHeartbeat()
            this.handleChatEvent(message)
        })
    }

    captureReadTransport() {
        const userStore = useUserStore(), session = this.readSession
        if (!session || !this.connected || !this.client || !this.readController) return null
        const generation = this.generation, transport = this.client, signal = this.readController.signal
        const assertCurrent = () => {
            const now = userStore.captureSession()
            if (signal.aborted || !this.connected || generation !== this.generation || transport !== this.client ||
                !sameId(session.owner, this.currentUserId) || !session.token || session.token !== session.storedToken ||
                ['owner', 'token', 'revision', 'storedToken', 'storedUser'].some(key => now[key] !== session[key])) {
                throw Object.assign(new Error('Read transport/account changed'), { code: 'CHAT_READ_CANCELLED' })
            }
        }
        try { assertCurrent() } catch { return null }
        return { signal, assertCurrent }
    }

    async handleChatMessage(data) {
        const generation = this.generation
        const transport = this.client
        const messageStore = useMessageStore()
        const chatStore = useChatStore()
        const userStore = useUserStore()

        const payload = data.payload
        const currentUserId = userStore.currentUser?.id
        const normalizedPayload = normalizeMessageAuthor(payload, currentUserId)
        const hasMemoryConflict = message => messageStore.getMessages(message.chatId).some(m =>
            resolveMessageAuthor(m) && ((sameId(m.id, message.id) && !sameMessageIdentity(m, message)) ||
                (!resolveMessageAuthor(message) && message.clientMsgId && sameId(m.clientMsgId, message.clientMsgId))))
        if (hasMemoryConflict(normalizedPayload)) return

        // CANONICAL_ORDINARY_MIN1P1T_ENTRY_BEGIN — snapshots are guards, never cache/message facts.
        const chatId = payload.chatId, account = userStore.captureSession()
        const messageMap = messageStore.messages, messageArray = messageMap[chatId]
        const chatGeneration = messageStore.getChatGeneration(chatId)
        const keyOf = message => messageAckKey({ ...message, chatId: message.chatId ?? chatId },
            { fallbackUserId: message.senderId })
        const sameActor = (left, right) => {
            const a = resolveMessageAuthor(left), b = resolveMessageAuthor(right)
            return a != null && b != null && a.type === b.type && sameId(a.id, b.id)
        }
        const sameRequest = (row, message) => {
            const key = keyOf(message)
            return sameId(row.id, message.id) || (key != null && keyOf(row) === key) || sameMessageIdentity(row, message)
        }
        const memoryMatch = (row, message) => sameRequest(row, message) ||
            (!message.clientMsgId && isMessageSelf(message, currentUserId) &&
                String(row.id).startsWith('temp-') && sameActor(row, message) && row.content === message.content)
        const compatible = (row, message) => {
            const a = resolveMessageAuthor(row), b = resolveMessageAuthor(message)
            return sameId(row.chatId ?? chatId, chatId) && (a == null || b == null || sameActor(row, message))
                && (!row.clientMsgId || !message.clientMsgId || sameId(row.clientMsgId, message.clientMsgId))
                && (row.id == null || message.id == null || String(row.id).startsWith('temp-') || sameId(row.id, message.id))
        }
        const originalRows = (messageArray || []).map(row => {
            const author = resolveMessageAuthor(row)
            return { ref: row, id: row.id, chatId: row.chatId ?? chatId, clientMsgId: row.clientMsgId,
                author: author ? { type: author.type, id: author.id } : null, content: row.content }
        })
        const originalTargets = originalRows.filter(row => sameRequest(row, normalizedPayload))
        if (originalTargets.length > 1 || originalTargets.some(row => !compatible(row, normalizedPayload))) return
        const current = () => {
            const latest = useUserStore(), now = latest.captureSession()
            return latest === userStore && useMessageStore() === messageStore
                && sameId(account.owner, latest.currentUser?.id)
                && ['owner', 'token', 'revision', 'storedToken', 'storedUser'].every(field => account[field] === now[field])
                && generation === this.generation && transport === this.client
                && messageStore.messages === messageMap && messageMap[chatId] === messageArray
                && chatGeneration === messageStore.getChatGeneration(chatId)
        }
        if (!current()) return
        // CANONICAL_ORDINARY_MIN1P1T_ENTRY_END

        let msg = {
            id: payload.id,
            chatId: payload.chatId,
            senderId: payload.senderId,
            ...(Object.prototype.hasOwnProperty.call(normalizedPayload, 'author')
                ? { author: normalizedPayload.author } : {}),
            invokingUserId: payload.invokingUserId,
            source: payload.source,
            senderName: payload.senderNickname,
            senderAvatar: resolveFileUrl(payload.senderAvatar),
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
            isSelf: normalizedPayload.isSelf,
            revision: payload.revision,
            sequenceNumber: payload.sequenceNumber,
            clientMsgId: payload.clientMsgId,
            isEdited: payload.isEdited,
            editedAt: payload.editedAt,
            editCount: payload.editCount || 0,
            canEdit: normalizedPayload.canEdit,
            canRecall: normalizedPayload.canRecall,
            isRecalled: payload.isRecalled,
            recalledAt: payload.recalledAt,
            replyToMessageId: payload.replyToMessageId,
            replyToMessage: normalizedPayload.replyToMessage,
            reactions: payload.reactions || [],
            deliveredCount: payload.deliveredCount || 0,
            readCount: payload.readCount || 0
        }

        // Accept and read the canonical row before any observable memory/chat effects.
        // Undefined is safeWrite's existing memory-only fallback, not an identity rejection.
        // CANONICAL_ORDINARY_MIN1P1T_ACCEPT_BEGIN
        const accepted = await offlineStore.acceptMessage(msg, currentUserId)
        if (!current() || accepted === null) return
        if (accepted === undefined && offlineStore.isAvailable() !== false) {
            throw new Error('CHAT_MESSAGE acceptance missing while cache is available')
        }
        if (accepted !== undefined && (!accepted || typeof accepted !== 'object' || Array.isArray(accepted))) {
            throw new Error('CHAT_MESSAGE canonical acceptance missing')
        }
        msg = normalizeMessageAuthor(accepted === undefined ? msg : {
            ...accepted,
            type: accepted.type || accepted.messageType?.toUpperCase() || 'TEXT',
            timestamp: accepted.timestamp ?? accepted.createdAt,
            senderName: accepted.senderName || accepted.senderNickname,
            senderAvatar: resolveFileUrl(accepted.senderAvatar)
        }, currentUserId)
        if (!positiveIdentity(msg.id) || !sameId(msg.chatId, chatId)
            || (payload.id != null && !sameId(msg.id, payload.id))
            || (payload.clientMsgId && !sameId(msg.clientMsgId, payload.clientMsgId))) return
        const incomingAuthor = resolveMessageAuthor(normalizedPayload), canonicalAuthor = resolveMessageAuthor(msg)
        if (incomingAuthor ? !sameActor(normalizedPayload, msg) :
            Object.prototype.hasOwnProperty.call(normalizedPayload, 'author') && canonicalAuthor != null) return
        if (hasMemoryConflict(msg)) return

        const expected = originalRows.filter(row => memoryMatch(row, msg))
        const actual = messageStore.getMessages(chatId).filter(row => memoryMatch(row, msg))
        if (expected.length > 1 || actual.length !== expected.length
            || (originalTargets[0] && expected[0] !== originalTargets[0])) return
        const before = expected[0], live = actual[0]
        if (live && (live !== before.ref || !compatible(live, msg)
            || (before.id !== live.id && !sameId(before.id, live.id))
            || (before.clientMsgId !== live.clientMsgId && !sameId(before.clientMsgId, live.clientMsgId))
            || !sameId(before.chatId, live.chatId ?? chatId)
            || (before.author == null ? resolveMessageAuthor(live) != null : !sameActor(before, live)))) return
        const revisionOf = value => {
            if (typeof value === 'number' && (!Number.isSafeInteger(value) || value < 0)) return null
            if (typeof value !== 'number' && (typeof value !== 'string' || !/^[0-9]+$/.test(value))) return null
            try { return BigInt(value) } catch { return null }
        }
        if (live) {
            const next = revisionOf(msg.revision), have = revisionOf(live.revision)
            if (msg.revision != null && next == null) return
            if (have != null && (next != null ? next < have :
                ['content', 'type', 'fileUrl', 'isEdited', 'editedAt', 'editCount', 'isRecalled', 'recalledAt', 'reactions'].some(field => {
                    if (msg[field] === undefined) return false
                    const prior = field === 'type' ? (live.type || live.messageType?.toUpperCase() || 'TEXT') :
                        field === 'editCount' ? (live.editCount || 0) : field === 'reactions' ? (live.reactions || []) : live[field]
                    if (field === 'isEdited' || field === 'isRecalled') return Boolean(msg[field]) !== Boolean(prior)
                    return JSON.stringify(msg[field] ?? null) !== JSON.stringify(prior ?? null)
                }))) return
        }
        if (!current()) return
        // CANONICAL_ORDINARY_MIN1P1T_ACCEPT_END
        const isSelf = msg.isSelf
        const duplicate = messageStore.getMessages(msg.chatId).some(m =>
            !String(m.id).startsWith('temp-') && sameMessageIdentity(m, msg))

        // If the user previously hid this chat, a new inbound message
        // resurrects it (matches WhatsApp/WeChat behavior).
        if (chatStore.isChatHidden && chatStore.isChatHidden(msg.chatId)) {
            chatStore.unhideChat(msg.chatId)
        }

        // Check if chat exists in the list
        const chatExists = chatStore.chats.some(c => c.id === msg.chatId)
        if (!chatExists) {
            // A message alone cannot establish chat type, peer or presence.
            chatStore.fetchChats(currentUserId).catch(e => console.error('[WebSocket] Missing chat snapshot failed', e))
        }

        // Deduplicate using clientMsgId (for self-messages matched to optimistic send)
        if (isSelf && msg.clientMsgId) {
            const replaced = messageStore.replaceByClientMsgId(msg.chatId, msg.clientMsgId, msg)
            if (!replaced) {
                messageStore.addMessage(msg.chatId, msg)
            }
        } else if (isSelf) {
            const replaced = messageStore.replaceTemporaryMessage(msg.chatId, msg.senderId, msg)
            if (!replaced) {
                messageStore.addMessage(msg.chatId, msg)
            }
        } else {
            messageStore.addMessage(msg.chatId, msg)
        }

        // Receipts require successful cache acceptance; memory-only mode stays usable.
        if (!isSelf && accepted !== undefined && offlineStore.isAvailable()) {
            apiClient.post(`/messages/${msg.id}/delivered`).catch(() => {})
            if (sameId(chatStore.selectedChatId, msg.chatId) && document.visibilityState === 'visible') {
                const context = this.captureReadTransport()
                if (context) chatStore.markVisibleChatAsRead(msg.chatId, context)
                    .catch(e => console.warn('[WebSocket] Visible bounded read failed', e))
            }
        }
        if (duplicate) return
        // Update last message in chat list
        chatStore.updateChat(msg.chatId, {
            lastMessage: msg.content,
            lastMessageTime: msg.createdAt
        })

        // Active/visible does not prove read: retain this new unread until a current owned GET proves otherwise.
        if (!isSelf) chatStore.incrementUnreadCount(msg.chatId)
        if (!isSelf && !sameId(chatStore.selectedChatId, msg.chatId)) {
            const settings = useSettingsStore()
            // The settings switch is authoritative: an explicit "off" wins.
            if (window.electronAPI && settings.shouldNotify()) {
                window.electronAPI.showNotification(msg.senderName, msg.content)
            }
            if (settings.ready && settings.soundEnabled) playMessageSound()
        }
    }

    /**
     * Handle MESSAGE_ACK from server (confirms message was persisted).
     */
    async handleMessageAck(data) {
        const userStore = useUserStore(), currentUserId = userStore.currentUser?.id
        const match = matchPendingAck(this.pendingAcks, data, {
            currentUserId,
            generation: this.generation,
            transport: this.client
        })
        if (!match) return
        const { key, author, pending } = match
        const payload = { ...data.payload }, ack = { payload: { ...payload, author } }
        const account = userStore.captureSession(), generation = this.generation, transport = this.client
        const current = () => {
            const latest = useUserStore(), now = latest.captureSession()
            const active = matchPendingAck(this.pendingAcks, ack, {
                currentUserId: latest.currentUser?.id, generation: this.generation, transport: this.client
            })
            return latest === userStore && generation === this.generation && transport === this.client
                && ['owner', 'token', 'revision', 'storedToken', 'storedUser'].every(field => account[field] === now[field])
                && active?.pending === pending
        }
        if (!current()) return
        const messageStore = useMessageStore()
        let memoryCurrent = current
        const updated = await messageStore.updateMessageByClientMsgId(payload.chatId, payload.clientMsgId, {
            author,
            id: payload.serverMsgId,
            sequenceNumber: payload.sequenceNumber,
            status: 'sent',
            failed: false
        }, current, async messageCurrent => {
            memoryCurrent = messageCurrent
            if (!messageCurrent()) throw new Error('ACK context changed before queue maintenance')
            // Canonical acceptance and queue maintenance are separate original
            // transactions. Neither is claimed as an atomic group or by receipt.
            // Explicit disabled-cache acceptance skips persistent queue maintenance.
            if (!offlineStore.isAvailable()) return
            const acknowledged = await offlineStore.acknowledgePending(pending.identity, messageCurrent)
            if (!messageCurrent()) throw new Error('ACK context changed during queue maintenance')
            if (acknowledged === undefined) {
                if (offlineStore.isAvailable()) throw new Error('ACK queue result missing while cache is available')
                // Only safeWrite's original fatal/disabled result is memory-only.
            } else if (typeof acknowledged !== 'boolean') {
                throw new Error('ACK queue result invalid')
            }
            // False is an unmatched queue, not proof of deletion. It does not
            // invalidate a still-current canonical server ACK. Nonfatal rejection
            // propagates instead, deferring local settlement without denying it.
        })
        if (!updated || !memoryCurrent()) return
        clearTimeout(pending.timeout)
        this.pendingAcks.delete(key)
        pending.resolve({
            serverMsgId: payload.serverMsgId,
            chatId: payload.chatId,
            sequenceNumber: payload.sequenceNumber,
            author
        })
        const settings = useSettingsStore()
        if (settings.ready && settings.soundEnabled) playSendSound()
    }

    /**
     * Handle MESSAGE_DELIVERED (message reached recipient).
     */
    handleMessageDelivered(data) {
        const { messageId, chatId, userId, revision } = data.payload || {}
        const messageStore = useMessageStore()
        const msg = messageStore.getMessages(chatId).find(m => sameId(m.id, messageId))
        if (!msg) return false
        const updates = { status: 'delivered' }
        if (revision != null) updates.revision = revision
        if (userId != null) {
            const ids = new Set((msg.deliveredUserIds || []).map(String))
            ids.add(String(userId))
            updates.deliveredUserIds = [...ids]
            updates.deliveredCount = Math.max(msg.deliveredCount || 0, ids.size)
        }
        // Receipt status and its counts share one revision check and one write.
        // A rejected old delivery must not leak through an unversioned update.
        return messageStore.updateMessage(chatId, messageId, updates)
    }

    /**
     * Handle MESSAGE_DELIVERY_FAILED.
     */
    handleMessageDeliveryFailed(data) {
        const payload = data?.payload
        const currentUserId = useUserStore().currentUser?.id
        const author = resolveAckAuthor(payload, { fallbackUserId: currentUserId })
        const key = messageAckKey(payload, { fallbackUserId: currentUserId })
        if (!author || !key) return
        console.error('Message delivery failed:', payload.error)

        const pending = this.pendingAcks.get(key)
        if (pending && pending.key === key && pending.generation === this.generation &&
            pending.transport === this.client && sameId(pending.ownerId, currentUserId)) {
            clearTimeout(pending.timeout)
            this.pendingAcks.delete(key)
            const settings = useSettingsStore()
            if (settings.ready && settings.soundEnabled) playErrorSound()
            pending.reject(new Error(payload.error || 'Message delivery failed'))
            offlineStore.updatePendingState(pending.identity, 'failed').catch(() => {})
        }

        const messageStore = useMessageStore()
        messageStore.markMessageFailed(payload.chatId, payload.clientMsgId, author)
    }

    handleMessageUpdated(data) {
        const payload = data.payload
        if (!payload?.chatId || !payload?.id) return
        if (Object.prototype.hasOwnProperty.call(payload, 'author') && !resolveAckAuthor(payload)) return
        const normalizedPayload = normalizeMessageAuthor(payload, useUserStore().currentUser?.id)
        const messageStore = useMessageStore()
        const accepted = messageStore.updateMessage(payload.chatId, payload.id, {
            content: payload.content,
            ...(payload.messageType != null ? { type: payload.messageType.toUpperCase() } : {}),
            fileUrl: payload.fileUrl,
            isEdited: payload.isEdited,
            editedAt: payload.editedAt,
            ...(payload.editCount != null ? { editCount: payload.editCount } : {}),
            canEdit: payload.canEdit,
            canRecall: payload.canRecall,
            isRecalled: payload.isRecalled,
            recalledAt: payload.recalledAt,
            author: normalizedPayload.author,
            ...(payload.reactions != null ? { reactions: payload.reactions } : {}),
            replyToMessageId: payload.replyToMessageId,
            replyToMessage: normalizedPayload.replyToMessage,
            isSelf: normalizedPayload.isSelf,
            ...(payload.revision != null ? { revision: payload.revision } : {})
        })
        if (!accepted) return

        const messages = messageStore.getMessages(payload.chatId)
        const timestamp = message => Date.parse(message.createdAt || message.timestamp) || 0
        const isNewer = (left, right) => {
            if (left.sequenceNumber != null && right.sequenceNumber != null) {
                try {
                    const a = BigInt(left.sequenceNumber), b = BigInt(right.sequenceNumber)
                    if (a !== b) return a > b
                } catch { /* legacy/pending rows use timestamp order */ }
            }
            return timestamp(left) > timestamp(right)
        }
        const newest = messages.reduce((latest, message) =>
            !latest || isNewer(message, latest) ? message : latest, null)
        if (!newest || !sameId(newest.id, payload.id)) return

        const chatStore = useChatStore()
        const chat = chatStore.chats.find(item => sameId(item.id, payload.chatId))
        if (!chat) return
        const previewId = chat.lastMessageId ?? (typeof chat.lastMessage === 'object' ? chat.lastMessage?.id : null)
        if (previewId != null && !sameId(previewId, newest.id)) return
        const previewTime = Date.parse(chat.lastMessageTime || chat.lastMessageAt) || 0
        // A cache window can lag the chat snapshot (or a newer local send).
        if (previewId == null && previewTime > timestamp(newest)) return

        // An edit or recall changes only the current newest preview, not its
        // timestamp, unread count, membership, author metadata, or other chats.
        chatStore.updateChat(chat.id, {
            lastMessage: newest.isRecalled ? i18n.global.t('chat.messageRecalled') : (newest.content || '')
        })
    }

    handleMessageReactionUpdated(data) {
        const { chatId, messageId, reactions, revision } = data.payload || {}
        if (!chatId || !messageId) return
        const messageStore = useMessageStore()
        messageStore.updateReactions(chatId, messageId, reactions || [], revision)
    }

    /**
     * Handle typing indicator received via unified channel.
     */
    handleTypingIndicator(data) {
        const { chatId, userId, isTyping } = data.payload
        const messageStore = useMessageStore()
        if (isTyping) {
            messageStore.addTypingUser(chatId, userId)
            // Auto-clear after 5 seconds (matches backend Redis TTL)
            setTimeout(() => messageStore.removeTypingUser(chatId, userId), 5000)
        } else {
            messageStore.removeTypingUser(chatId, userId)
        }
    }

    /**
     * Handle read receipt via unified channel.
     */
    async handleReadReceipt(data) {
        const context = this.captureReadTransport(), payload = data?.payload
        const messageStore = useMessageStore(), chatStore = useChatStore(), userStore = useUserStore()
        const ignored = () => ({ status: 'IGNORED' })
        if (!context || !payload || Array.isArray(payload)) return ignored()
        let chatId, userId, revision, boundary, state, mode
        const positive = value => {
            const id = canonicalUnsignedDecimal(value)
            if (id === '0') throw new TypeError('Read event ID must be positive')
            return id
        }
        try {
            chatId = positive(payload.chatId); userId = positive(payload.userId)
            revision = positive(payload.revision); mode = payload.readMode
            if ((data.type != null && data.type !== 'MESSAGE_READ') || (data.chatId != null && !sameId(data.chatId, chatId)) ||
                payload.reader?.type !== 'USER' || positive(payload.reader.id) !== userId ||
                !['SINGLE_MESSAGE', 'THROUGH_MESSAGE', 'ALL_MESSAGES'].includes(mode)) return ignored()
            state = normalizeMessageReadState(payload.state, { chatId, userId })
            boundary = Object.freeze({ messageId: positive(payload.boundary?.messageId), sequenceNumber: positive(payload.boundary?.sequenceNumber) })
            if (state.proof !== 'PROVEN' || state.revision !== revision || canonicalUnsignedDecimal(payload.unreadCount) !== state.unreadCount ||
                !state.latest || BigInt(boundary.sequenceNumber) > BigInt(state.latest.sequenceNumber) ||
                (boundary.sequenceNumber === state.latest.sequenceNumber && BigInt(boundary.messageId) > BigInt(state.latest.messageId))) return ignored()
            if (mode === 'ALL_MESSAGES' ? payload.messageId !== 'all' || boundary.messageId !== state.latest.messageId ||
                boundary.sequenceNumber !== state.latest.sequenceNumber : positive(payload.messageId) !== boundary.messageId) return ignored()
            const chat = chatStore.chats.find(item => sameId(item.id, chatId))
            if (!chat || (chat.members?.length && !chat.members.some(member => sameId(member.id ?? member.userId, userId)))) return ignored()
            const known = Object.values(messageStore.messages).flat().filter(message => sameId(message.id, boundary.messageId))
            if (known.some(message => !sameId(message.chatId, chatId) || positive(message.sequenceNumber) !== boundary.sequenceNumber ||
                (message.revision != null && BigInt(canonicalUnsignedDecimal(message.revision)) > BigInt(revision)))) return ignored()
        } catch { return ignored() }
        if (chatStore.observeChatReadEvent(chatId, revision) == null) return ignored()
        // These fields are OBSERVED only. All hole filling/current USER counts come from the existing owned pipeline.
        const observed = Object.freeze({ readMode: mode, boundary, state, revision })
        const result = await chatStore.syncChatReadState(chatId, context)
        const stores = { userStore, chatStore, messageStore, contactStore: useContactStore() }
        const check = () => {
            context.assertCurrent()
            if (!syncService.isDeltaSyncReceiptCurrent(stores, result.receipt) ||
                !chatStore.chats.some(chat => sameId(chat.id, chatId))) {
                throw Object.assign(new Error('Read receipt no longer current'), { code: 'CHAT_READ_CANCELLED' })
            }
        }
        check()
        if (result.status !== 'CURRENT' || sameId(userId, userStore.currentUser?.id)) return { ...result, observed }

        // Preserve the original other-recipient sender receipts, but never mark the current USER read
        // or stamp event revisions onto messages that the server did not change.
        const targets = messageStore.getMessages(chatId).filter(message => {
            try {
                const id = positive(message.id), sequence = positive(message.sequenceNumber)
                if (message.revision != null && BigInt(canonicalUnsignedDecimal(message.revision)) > BigInt(revision)) return false
                return mode === 'SINGLE_MESSAGE' ? id === boundary.messageId && sequence === boundary.sequenceNumber :
                    BigInt(sequence) < BigInt(boundary.sequenceNumber) ||
                    (sequence === boundary.sequenceNumber && BigInt(id) <= BigInt(boundary.messageId))
            } catch { return false }
        }).filter(message => !isMessageSelf(message, userId))
        const namespace = getCacheDatabase(), staged = []
        let transaction
        const abort = () => { if (transaction?.active !== false) transaction?.abort() }
        context.signal.addEventListener('abort', abort, { once: true })
        try {
            check()
            await namespace.transaction('rw', namespace.messages, async tx => {
                transaction = tx
                for (const message of targets) {
                    check()
                    const ids = new Set((message.readUserIds || []).map(String)); ids.add(userId)
                    const candidate = { ...message, readUserIds: [...ids], readCount: Math.max(message.readCount || 0, ids.size) }
                    const accepted = await offlineStore.acceptMessage(candidate, userStore.currentUser.id)
                    check()
                    if (!accepted || offlineStore.isAvailable() !== true || !sameMessageIdentity(message, accepted) || !sameId(accepted.chatId, chatId)) {
                        throw Object.assign(new Error('Read receipt cache acceptance failed'), { code: 'CHAT_READ_CACHE_UNAVAILABLE' })
                    }
                    staged.push(accepted)
                }
                check()
            })
            check()
        } finally { context.signal.removeEventListener('abort', abort) }
        for (const message of staged) {
            check()
            messageStore.updateMessage(chatId, message.id, { readUserIds: message.readUserIds, readCount: message.readCount,
                revision: message.revision }) // Only the actual cache/delta revision, never the observed event revision.
        }
        return { ...result, observed }
    }

    /**
     * Handle error message.
     */
    handleError(data) {
        const { chatId, error } = data.payload || {}
        console.error('WebSocket error:', error, 'chatId:', chatId)
        if (chatId) {
            const settings = useSettingsStore()
            if (settings.ready && settings.soundEnabled) playErrorSound()
            const messageStore = useMessageStore()
            messageStore.markLastMessageFailed(chatId)
        }
    }

    /**
     * Server revoked one of this user's device sessions. If the targeted
     * session is THIS device, sign out immediately and return to login.
     */
    handleForceLogout(data) {
        const token = localStorage.getItem('token')
        const mySid = token ? decodeJwtSid(token) : null
        const targets = data.payload?.targetSids || []
        if (!mySid || !targets.includes(mySid)) return // not this device

        console.warn('This device was signed out remotely')
        this.endRevokedSession(token, useUserStore().captureSession(), data.payload?.reason || 'session_revoked')
    }

    endRevokedSession(token, expectedSession, reason) {
        if (!useUserStore().expireSession(token, expectedSession)) return false
        this.forcedLogout = true
        rememberSignOut(reason)
        try { this.disconnect() } catch { /* transport is already closing */ }
        navigateToLogin()
        return true
    }

    /**
     * Handle call signaling message.
     */
    handleCallSignal(data) {
        console.log('Call signal received:', data.type, data.payload)
        if (this.onCallSignal) {
            this.onCallSignal(data)
        }
    }

    /**
     * Set call signaling callback.
     * @param {Function} callback - (data) => void
     */
    setCallSignalCallback(callback) {
        this.onCallSignal = callback
    }

    /**
     * Send call signaling message.
     * @param {string} type - Signal type (e.g., CALL_INVITE, CALL_ACCEPT)
     * @param {Object} payload - Signal payload
     */
    sendCallSignal(type, payload) {
        if (!this.connected) {
            console.error('WebSocket not connected, cannot send call signal')
            return false
        }

        this.client.publish({
            destination: '/app/call.signal',
            body: JSON.stringify({
                type,
                payload,
                timestamp: Date.now()
            })
        })
        return true
    }

    /**
     * Send call invite.
     */
    sendCallInvite(callId, callType, callerId, calleeId) {
        return this.sendCallSignal('CALL_INVITE', {
            callId,
            callType,
            callerId,
            calleeId
        })
    }

    /**
     * Send call accept.
     */
    sendCallAccept(callId, callerId, calleeId) {
        return this.sendCallSignal('CALL_ACCEPT', {
            callId,
            callerId,
            calleeId
        })
    }

    /**
     * Send call reject.
     */
    sendCallReject(callId, callerId, calleeId, reason = 'rejected') {
        return this.sendCallSignal('CALL_REJECT', {
            callId,
            callerId,
            calleeId,
            reason
        })
    }

    /**
     * Send call cancel (caller cancels before answer).
     */
    sendCallCancel(callId, callerId, calleeId) {
        return this.sendCallSignal('CALL_CANCEL', {
            callId,
            callerId,
            calleeId
        })
    }

    /**
     * Send call busy (callee is in another call).
     */
    sendCallBusy(callId, callerId, calleeId) {
        return this.sendCallSignal('CALL_BUSY', {
            callId,
            callerId,
            calleeId
        })
    }

    /**
     * Send call end.
     */
    sendCallEnd(callId, callerId, calleeId, duration = 0) {
        return this.sendCallSignal('CALL_END', {
            callId,
            callerId,
            calleeId,
            duration
        })
    }

    /**
     * Send WebRTC offer.
     */
    sendCallOffer(callId, callerId, calleeId, sdp) {
        return this.sendCallSignal('CALL_OFFER', {
            callId,
            callerId,
            calleeId,
            sdp
        })
    }

    /**
     * Send WebRTC answer.
     */
    sendCallAnswer(callId, callerId, calleeId, sdp) {
        return this.sendCallSignal('CALL_ANSWER', {
            callId,
            callerId,
            calleeId,
            sdp
        })
    }

    /**
     * Send ICE candidate.
     * Note: Backend uses userId/remoteUserId for bidirectional signals like ICE_CANDIDATE
     */
    sendIceCandidate(callId, userId, remoteUserId, candidate) {
        return this.sendCallSignal('CALL_ICE_CANDIDATE', {
            callId,
            userId,
            remoteUserId,
            candidate
        })
    }

    /**
     * Send mute status change.
     */
    sendMuteStatus(callId, userId, remoteUserId, isMuted) {
        return this.sendCallSignal('CALL_MUTE', {
            callId,
            userId,
            remoteUserId,
            isMuted
        })
    }

    /**
     * Send video toggle status.
     */
    sendVideoToggle(callId, userId, remoteUserId, isVideoEnabled) {
        return this.sendCallSignal('CALL_VIDEO_TOGGLE', {
            callId,
            userId,
            remoteUserId,
            isVideoEnabled
        })
    }

    handleUserStatus(message) {
        const data = parseTypedEvent(message)
        if (!data) return
        const contactStore = useContactStore()
        const chatStore = useChatStore()

        if (data.type === 'USER_ONLINE') {
            contactStore.updateContactStatus(data.payload.userId, true)
            chatStore.updateMemberOnlineStatus(data.payload.userId, true)
        } else if (data.type === 'USER_OFFLINE') {
            contactStore.updateContactStatus(data.payload.userId, false)
            chatStore.updateMemberOnlineStatus(data.payload.userId, false)
        }
    }

    handleContactEvent(message) {
        const data = parseTypedEvent(message)
        if (!data) return
        const contactStore = useContactStore()

        if (data.type === 'CONTACT_REQUEST') {
            contactStore.handleNewRequest(data.payload)
        } else if (data.type === 'CONTACT_REQUEST_ACCEPTED') {
            contactStore.handleRequestAccepted(data.payload)
        } else if (data.type === 'CONTACT_REQUEST_REJECTED') {
            contactStore.handleRequestRejected(data.payload)
        } else if (data.type === 'CONTACT_ADDED') {
            contactStore.addContact(data.payload)
        } else if (data.type === 'CONTACT_REMOVED') {
            if (data.payload.userId != null) contactStore.removeContact(data.payload.userId)
            else contactStore.removeContactRelation(data.payload.contactId)
        } else if (data.type === 'CONTACT_STATUS_CHANGED') {
            contactStore.updateUserPresence(data.payload.userId, data.payload)
        } else if (data.type === 'CHAT_DISABLED') {
            const chatStore = useChatStore()
            chatStore.handleChatDisabled(data.payload.chatId)
        }
    }

    handleChatEvent(message) {
        const data = parseTypedEvent(message)
        if (!data) return
        const chatStore = useChatStore()

        if (data.type === 'CHAT_CREATED' || data.type === 'GROUP_CREATED') {
            const dto = data.payload
            const viewer = useUserStore().currentUser?.id
            // A creation snapshot must carry actual membership, not guessed creator scope.
            if (!dto?.id || !viewer || !Array.isArray(dto.members) ||
                !dto.members.some(member => sameId(member.userId ?? member.id, viewer))) return
            chatStore.unhideChat(dto.id)
            chatStore.mergeChats([dto], viewer)
        } else if (data.type === 'GROUP_UPDATED') {
            chatStore.updateChat(data.payload.id ?? data.payload.groupId, data.payload)
        } else if ((data.type === 'GROUP_MEMBER_JOINED' || data.type === 'GROUP_MEMBER_ADDED')) {
            const { member, memberCount } = data.payload
            const groupId = data.payload.groupId ?? data.payload.chatId
            if (!member) { chatStore.fetchChats(this.currentUserId).catch(e => console.error('[WebSocket] Member snapshot failed', e)); return }
            chatStore.addGroupMember(groupId, member)
            if (memberCount !== undefined) {
                chatStore.updateChat(groupId, { memberCount })
            }
        } else if ((data.type === 'GROUP_MEMBER_LEFT' || data.type === 'GROUP_MEMBER_REMOVED')) {
            const { memberCount } = data.payload
            const groupId = data.payload.groupId ?? data.payload.chatId
            const memberId = data.payload.memberId ?? data.payload.userId
            if (sameId(memberId, this.currentUserId)) { chatStore.leaveGroup(groupId); return }
            chatStore.removeGroupMember(groupId, memberId)
            if (memberCount !== undefined) {
                chatStore.updateChat(groupId, { memberCount })
            }
        } else if (data.type === 'GROUP_DELETED') {
            const { groupId } = data.payload
            chatStore.removeChat(groupId)
        } else if (data.type === 'GROUP_ADMIN_CHANGED') {
            const { groupId, memberId, isAdmin } = data.payload
            chatStore.updateGroupMemberRole(groupId, memberId, isAdmin ? 'admin' : 'member', isAdmin)
        } else if (data.type === 'GROUP_OWNERSHIP_TRANSFERRED') {
            const { groupId, oldOwnerId, newOwnerId } = data.payload
            chatStore.transferGroupOwnership(groupId, oldOwnerId, newOwnerId)
        }
    }

    /**
     * Send a message with clientMsgId for deduplication and ACK tracking.
     * Returns a Promise that resolves when the server ACKs the message.
     */
    sendMessage(chatId, senderId, content, messageType = 'text', fileUrl = null, replyToMessageId = null, requestId = null) {
        const clientMsgId = requestId || generateClientMsgId()
        const generation = this.generation
        const ownerId = useUserStore().currentUser?.id
        const current = () => generation === this.generation && sameId(senderId, this.currentUserId) &&
            sameId(senderId, useUserStore().currentUser?.id)
        const payload = { chatId, senderId, content, messageType, fileUrl, replyToMessageId, clientMsgId }
        let pendingIdentity = null
        let pendingStateOwned = false
        const promise = (async () => {
            if (!sameId(senderId, ownerId) || !sameId(senderId, useUserStore().currentUser?.id)) {
                throw new Error('Account changed')
            }
            await offlineStore.queuePendingMessage(payload, ownerId)
            const queued = (await offlineStore.getPendingMessages(ownerId)).find(m =>
                String(m.clientMsgId) === String(clientMsgId))
            if (!queued && offlineStore.isAvailable()) throw new Error('Pending message missing')
            if (queued && Object.prototype.hasOwnProperty.call(queued, 'author')) {
                const queuedAuthor = resolveAckAuthor(queued)
                if (!queuedAuthor || queuedAuthor.type !== 'USER' || !sameId(queuedAuthor.id, queued.senderId)) {
                    throw new Error('AGENT send path is not supported')
                }
            }
            if (queued) {
                for (const key of ['chatId', 'senderId', 'content', 'messageType', 'fileUrl', 'replyToMessageId', 'clientMsgId']) {
                    payload[key] = queued[key]
                }
            }
            if (!current() || !this.connected) throw new Error('Not connected')

            pendingIdentity = pendingIdentityFromPayload(payload, ownerId)
            if (!pendingIdentity) throw new Error('Invalid USER message identity')
            const key = messageAckKey(pendingIdentity)
            if (this.pendingAcks.has(key)) throw new Error('Request already sending')
            if (offlineStore.isAvailable()) {
                const stateUpdated = await offlineStore.updatePendingState(pendingIdentity, 'sending')
                if (!stateUpdated) throw new Error('Pending message missing')
                pendingStateOwned = true
            }
            if (!current()) {
                throw new Error('Account changed')
            }
            const transport = this.client
            if (!transport) throw new Error('Not connected')

            return new Promise((resolve, reject) => {
                const entry = {
                    key,
                    identity: pendingIdentity,
                    ownerId: String(ownerId),
                    expectedAuthor: pendingIdentity.author,
                    generation,
                    transport,
                    resolve,
                    reject,
                    timeout: null
                }
                entry.timeout = setTimeout(() => {
                    expirePendingAck(this.pendingAcks, key, entry, {
                        currentUserId: useUserStore().currentUser?.id,
                        generation: this.generation,
                        transport: this.client
                    })
                }, 10000)
                // Register before publishing: a fast ACK must never be missed.
                this.pendingAcks.set(key, entry)
                try {
                    transport.publish({ destination: '/app/chat.sendMessage', body: JSON.stringify(payload) })
                } catch (error) {
                    if (this.pendingAcks.get(key) === entry && entry.generation === this.generation) {
                        clearTimeout(entry.timeout)
                        this.pendingAcks.delete(key)
                        reject(error)
                    }
                }
            })
        })().catch(async error => {
            if (pendingStateOwned && pendingIdentity && generation === this.generation &&
                sameId(ownerId, useUserStore().currentUser?.id)) {
                await offlineStore.updatePendingState(pendingIdentity, 'failed').catch(() => {})
            }
            throw error
        })
        return { clientMsgId, promise }
    }

    sendTypingIndicator(chatId, userId, isTyping) {
        if (!this.connected) return

        this.client.publish({
            destination: '/app/chat.typing',
            body: JSON.stringify({ chatId, userId, isTyping })
        })
    }

    updateUserStatus() {
        // Compatibility no-op: clients cannot assert server presence.
    }

    /**
     * Send heartbeat to server to refresh presence TTL.
     */
    sendHeartbeat() {
        if (!this.connected || !sameId(this.currentUserId, useUserStore().currentUser?.id)) return

        this.client.publish({
            destination: '/app/user.heartbeat',
            body: JSON.stringify({ userId: this.currentUserId })
        })
    }

    /**
     * Start sending heartbeats to server every 30s.
     */
    startServerHeartbeat() {
        this.stopServerHeartbeat()
        this.serverHeartbeatInterval = setInterval(() => {
            this.sendHeartbeat()
        }, 30000)
    }

    stopServerHeartbeat() {
        if (this.serverHeartbeatInterval) {
            clearInterval(this.serverHeartbeatInterval)
            this.serverHeartbeatInterval = null
        }
    }

    attemptReconnect(userId) {
        if (!sameId(useUserStore().currentUser?.id, userId)) return
        if (this.stopForExpiredSession()) return
        if (this.forcedLogout) {
            return // device was signed out remotely; do not reconnect
        }
        if (this.reconnectAttempts >= this.maxReconnectAttempts) {
            console.error('Max reconnect attempts reached')
            return
        }

        this.reconnectAttempts++
        const delay = Math.min(
            this.reconnectDelay * Math.pow(2, this.reconnectAttempts - 1),
            this.maxReconnectDelay
        )
        console.log(`Reconnecting in ${delay}ms... Attempt ${this.reconnectAttempts}`)

        if (this.reconnectTimer) return
        const generation = this.generation
        this.reconnectTimer = setTimeout(() => {
            this.reconnectTimer = null
            if (generation !== this.generation || !sameId(userId, useUserStore().currentUser?.id)) return
            if (this.client) {
                try { this.client.deactivate() } catch (e) { /* ignore */ }
                this.client = null
            }
            this.connect(userId || this.currentUserId, this.onConnectCallback)
        }, delay)
    }

    setupVisibilityHandler() {
        if (this.visibilityHandler) {
            document.removeEventListener('visibilitychange', this.visibilityHandler)
        }

        this.visibilityHandler = () => {
            if (document.visibilityState === 'visible') {
                if (!this.connected && this.currentUserId) {
                    this.reconnectAttempts = 0
                    this.attemptReconnect(this.currentUserId)
                }
            }
        }

        document.addEventListener('visibilitychange', this.visibilityHandler)
    }

    startHeartbeatMonitor() {
        this.stopHeartbeatMonitor()

        this.heartbeatInterval = setInterval(() => {
            const now = Date.now()
            if (this.connected && (now - this.lastHeartbeatResponse > 60000)) {
                console.warn('No heartbeat response for 60s, forcing reconnect...')
                this.connected = false
                useConnectionStore().markConnecting()
                if (this.client) {
                    try { this.client.deactivate() } catch (e) { /* ignore */ }
                }
                this.attemptReconnect(this.currentUserId)
            }
        }, 30000)
    }

    stopHeartbeatMonitor() {
        if (this.heartbeatInterval) {
            clearInterval(this.heartbeatInterval)
            this.heartbeatInterval = null
        }
    }

    updateHeartbeat() {
        this.lastHeartbeatResponse = Date.now()
    }

    rejectPendingAcks(error) {
        for (const [, pending] of this.pendingAcks) {
            clearTimeout(pending.timeout)
            pending.reject(error)
        }
        this.pendingAcks.clear()
    }

    disconnect() {
        ++this.generation
        this.readController?.abort()
        this.readController = null
        this.readSession = null
        this.stopOwnerWatch?.()
        this.stopOwnerWatch = null
        clearTimeout(this.reconnectTimer)
        this.reconnectTimer = null
        useContactStore().invalidatePresence()
        this.stopHeartbeatMonitor()
        this.stopServerHeartbeat()

        if (this.visibilityHandler) {
            document.removeEventListener('visibilitychange', this.visibilityHandler)
            this.visibilityHandler = null
        }

        // Clear pending ACKs
        this.rejectPendingAcks(new Error('Disconnected'))

        if (this.client) {
            this.client.deactivate()
            this.connected = false
            this.currentUserId = null
        }
        this.client = null
        this.connected = false
        this.currentUserId = null
        useConnectionStore().markDisconnected()
    }

    isConnected() {
        return this.connected
    }
}

export default new WebSocketService()
