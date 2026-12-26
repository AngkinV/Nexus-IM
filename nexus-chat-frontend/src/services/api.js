import { resolveAvatarUrl } from '../utils/socialData.mjs'
import { canonicalUnsignedDecimal } from '../utils/messageReadState.mjs'
import axios from 'axios'
import { failureBelongsToSession, isKnownExpiredJwt, isPublicAuthRequest, navigateToLogin } from '../utils/sessionGuard.js'
import { useUserStore } from '@/stores/user'
import { API_BASE_URL, SERVER_BASE_URL } from './runtimeConfig'
import { rememberSignOut } from '../utils/loginSecurity.js'

// Read-format declaration only; it never supplies JWT identity, Scope or AGENT write authority.
export const HTTP_MESSAGE_PROTOCOL_HEADER = 'X-Nexus-Message-Protocol'
export const HTTP_MESSAGE_PROTOCOL = 'typed-author-v1'

export function isOwnBackendHttpRequest(config) {
    try {
        const page = globalThis.location?.href || 'http://nexus.invalid/'
        const own = new URL(API_BASE_URL, page)
        const url = config.url == null ? '' : String(config.url)
        const base = config.baseURL === undefined ? API_BASE_URL : config.baseURL
        // Match Axios' baseURL combination: a leading slash in a relative url retains /api.
        const absolute = /^(?:[a-z][a-z\d+.-]*:)?\/\//i.test(url)
        const combined = absolute || !base ? url : `${String(base).replace(/\/+$/, '')}/${url.replace(/^\/+/, '')}`
        const target = new URL(combined, page)
        const path = own.pathname.replace(/\/+$/, '') || '/'
        return (target.protocol === 'http:' || target.protocol === 'https:') && target.origin === own.origin &&
            (path === '/' || target.pathname === path || target.pathname.startsWith(`${path}/`))
    } catch { return false }
}

export function declareOwnMessageProtocol(config) {
    const headers = config.headers || (config.headers = {})
    for (const name of Object.keys(headers)) {
        if (name.toLowerCase() === HTTP_MESSAGE_PROTOCOL_HEADER.toLowerCase()) delete headers[name]
    }
    const own = isOwnBackendHttpRequest(config)
    if (own) headers[HTTP_MESSAGE_PROTOCOL_HEADER] = HTTP_MESSAGE_PROTOCOL
    return own
}

const apiClient = axios.create({
    baseURL: API_BASE_URL,
    headers: {
        'Content-Type': 'application/json'
    }
})

// Add token to requests
apiClient.interceptors.request.use(config => {
    if (!declareOwnMessageProtocol(config)) {
        // Reused configs retain our Bearer/session identity; never forward it off-backend.
        const headers = config.headers
        if (typeof headers.delete === 'function') {
            headers.delete('Authorization')
            headers.delete(HTTP_MESSAGE_PROTOCOL_HEADER)
        }
        // Plain objects (or unnormalized AxiosHeaders) can retain multiple casing variants.
        for (const name of Object.keys(headers)) {
            if (name.toLowerCase() === 'authorization' ||
                name.toLowerCase() === HTTP_MESSAGE_PROTOCOL_HEADER.toLowerCase()) delete headers[name]
        }
        delete config._authSession
        return config
    }
    if (isPublicAuthRequest(config.url)) return config
    const token = localStorage.getItem('token')
    const userStore = useUserStore()
    config._authSession = userStore.captureSession()
    if (isKnownExpiredJwt(token)) {
        if (userStore.expireSession(token, config._authSession)) navigateToLogin()
        throw new axios.CanceledError('Session expired')
    }
    if (config._settingsSession !== undefined) {
        let owner = null
        try { owner = JSON.parse(localStorage.getItem('user') || 'null')?.id } catch {}
        if (token !== config._settingsSession || String(owner) !== String(config._settingsOwner)) {
            throw new axios.CanceledError('Account changed before settings request')
        }
    }
    if (token) {
        config.headers.Authorization = `Bearer ${token}`
    }
    return config
})

// Force logout when the session was revoked on another device (HTTP 401).
apiClient.interceptors.response.use(
    response => response,
    error => {
        const currentSession = localStorage.getItem('token')
        if (!isPublicAuthRequest(error.config?.url) && failureBelongsToSession(error, currentSession) && error.config?._authSession) {
            if (useUserStore().expireSession(currentSession, error.config._authSession)) {
                if (error.response?.data?.code === 'SESSION_REVOKED') rememberSignOut('session_revoked')
                navigateToLogin()
            }
        }
        return Promise.reject(error)
    }
)

// Read calls stay on the original client/interceptors. Only the captured USER may dispatch.
async function requestChatRead(chatId, userId, throughMessageId, options = {}, write = false) {
    const positiveId = value => {
        const id = canonicalUnsignedDecimal(value)
        if (id === '0') throw new TypeError('Read IDs must be positive')
        return id
    }
    const chat = positiveId(chatId), owner = positiveId(userId)
    const boundary = throughMessageId == null ? null : positiveId(throughMessageId)
    const store = useUserStore()
    const session = Object.freeze({ ...(options.session || store.captureSession()) })
    const cancelled = () => Object.assign(new Error('Read account context changed'), { code: 'CHAT_READ_CANCELLED' })
    const check = () => {
        if (options.signal?.aborted) throw cancelled()
        const now = store.captureSession()
        let storedOwner
        try { storedOwner = positiveId(JSON.parse(session.storedUser)?.id) } catch { throw cancelled() }
        if (positiveId(session.owner) !== owner || storedOwner !== owner ||
            typeof session.token !== 'string' || !session.token || session.token !== session.storedToken ||
            !Number.isSafeInteger(session.revision) || session.revision < 0 ||
            ['owner', 'token', 'revision', 'storedToken', 'storedUser'].some(key => now[key] !== session[key])) throw cancelled()
        options.assertCurrent?.()
    }
    check()
    const config = {
        params: { userId: owner, ...(write && boundary != null ? { throughMessageId: boundary } : {}) },
        signal: options.signal,
        headers: { Authorization: `Bearer ${session.token}` },
        transformRequest: [function (data, headers) {
            // Axios runs this AFTER the original interceptor. Never restore JWT on a foreign URL.
            if (!isOwnBackendHttpRequest(this)) throw cancelled()
            check()
            for (const name of Object.keys(headers)) {
                if (name.toLowerCase() === 'authorization') delete headers[name]
            }
            if (typeof headers.set === 'function') headers.set('Authorization', `Bearer ${session.token}`)
            else headers.Authorization = `Bearer ${session.token}`
            return data
        }]
    }
    let response
    try {
        response = write
            ? await apiClient.put(`/messages/chat/${chat}/read`, null, config)
            : await apiClient.get(`/messages/chat/${chat}/read-state`, config)
    } catch (error) { check(); throw error }
    check()
    if (response.status !== 200 && !(write && response.status === 204)) {
        throw Object.assign(new Error('Read-state HTTP failure'), { response })
    }
    return response
}

// Auth API
export const authAPI = {
    register: ({ email, username, password, nickname, phone, avatarUrl, verificationCode, inviteCode }) =>
        apiClient.post('/auth/register', { email, username, password, nickname, phone, avatarUrl, verificationCode, inviteCode }),

    getRecoveryPolicy: () => apiClient.get('/auth/recovery-policy'),

    sendRecoveryCode: (email) => apiClient.post('/auth/recovery-code', { email }),

    resetPassword: ({ email, code, newPassword, twoFactorCode }) =>
        apiClient.post('/auth/reset-password', { email, code, newPassword, twoFactorCode }),

    getRegistrationPolicy: () =>
        apiClient.get('/auth/registration-policy'),

    login: (usernameOrEmail, password, twoFactorCode) =>
        apiClient.post('/auth/login', { usernameOrEmail, password,
            ...(typeof twoFactorCode === 'string' && twoFactorCode.trim() ? { twoFactorCode: twoFactorCode.trim() } : {}) }),

    logout: (userId) =>
        apiClient.post('/auth/logout', null, { params: { userId } }),

    changePassword: (userId, currentPassword, newPassword) =>
        apiClient.post('/auth/change-password', { currentPassword, newPassword }, { params: { userId } }),

    sendVerificationCode: (email, type = 'REGISTER', inviteCode) =>
        apiClient.post('/auth/send-code', { email, type, inviteCode }),

    verifyCode: (email, code, type = 'REGISTER') =>
        apiClient.post('/auth/verify-code', { email, code, type })
}

// User API
export const userAPI = {
    getUserById: (id) => apiClient.get(`/users/${id}`),

    getUserByUsername: (username) => apiClient.get(`/users/username/${username}`),

    getAllUsers: () => apiClient.get('/users'),

    searchUsers: (query) => apiClient.get('/users/search', { params: { query } }),

    getRecommendedUsers: (userId, limit = 10) =>
        apiClient.get('/users/recommended', { params: { userId, limit } }),

    getUserProfile: (id) => apiClient.get(`/users/${id}/profile`),

    getUserProfileForViewer: (id, viewerId) =>
        apiClient.get(`/users/${id}/profile/view`, { params: { viewerId } }),

    updateProfile: (id, data) =>
        apiClient.put(`/users/${id}/profile`, data),

    //上传base64头像
    uploadAvatar: (id, base64Image) =>
        apiClient.post(`/users/${id}/avatar/base64`, { avatar: base64Image }),

    deleteAvatar: (id) =>
        apiClient.delete(`/users/${id}/avatar`),

    updateOnlineStatus: (id, isOnline) =>
        apiClient.put(`/users/${id}/status`, null, { params: { isOnline } }),

    updatePrivacySettings: (id, settings) =>
        apiClient.put(`/users/${id}/privacy`, settings),

    /** Account-scoped interface preferences (hour cycle, glass, sounds). */
    getPreferences: (id) => apiClient.get(`/users/${id}/preferences`),

    // Settings' user-owned model/motion library. Built-in files are read-only.
    getSettingModels: (ctx) => apiClient.get('/companion/user-assets/models', { _settingsOwner: ctx?.owner, _settingsSession: ctx?.session }),
    getSettingMotions: (ctx) => apiClient.get('/companion/user-assets/motions', { _settingsOwner: ctx?.owner, _settingsSession: ctx?.session }),
    getSettingPortraits: (ctx) => apiClient.get('/companion/user-assets/portraits', { _settingsOwner: ctx?.owner, _settingsSession: ctx?.session }),
    uploadSettingAsset: (kind, file, ctx) => {
        const body = new FormData()
        body.append('file', file)
        return apiClient.post(`/companion/user-assets/${kind}`, body, { headers: { 'Content-Type': 'multipart/form-data' }, _settingsOwner: ctx?.owner, _settingsSession: ctx?.session })
    },
    renameSettingAsset: (kind, id, name, ctx) =>
        apiClient.put(`/companion/user-assets/${kind}/${encodeURIComponent(id)}/name`, { name }, { _settingsOwner: ctx?.owner, _settingsSession: ctx?.session }),
    deleteSettingMotion: (id, ctx) => apiClient.delete(`/companion/user-assets/motion/${encodeURIComponent(id)}`, { _settingsOwner: ctx?.owner, _settingsSession: ctx?.session }),
    deleteSettingPortrait: (id, ctx) => apiClient.delete(`/companion/user-assets/portrait/${encodeURIComponent(id)}`, { _settingsOwner: ctx?.owner, _settingsSession: ctx?.session }),

    /** Merge semantics: omitted fields are left untouched server-side. */
    updatePreferences: (id, prefs) => apiClient.put(`/users/${id}/preferences`, prefs),

    getUserStats: (id) => apiClient.get(`/users/${id}/stats`),

    // Profile background
    updateBackground: (id, background) =>
        apiClient.put(`/users/${id}/background`, { background }),

    // Social links
    getSocialLinks: (id) => apiClient.get(`/users/${id}/social-links`),

    addSocialLink: (id, platform, url) =>
        apiClient.post(`/users/${id}/social-links`, { platform, url }),

    deleteSocialLink: (id, platform) =>
        apiClient.delete(`/users/${id}/social-links/${encodeURIComponent(platform)}`),

    updateSocialLinks: (id, links) =>
        apiClient.put(`/users/${id}/social-links`, links),

    // Activities
    getUserActivities: (id, limit = 20) =>
        apiClient.get(`/users/${id}/activities`, { params: { limit } }),

    getFriendActivities: (id, limit = 20) =>
        apiClient.get(`/users/${id}/friend-activities`, { params: { limit } })
}

// Security API (sessions, login history, security settings)
export const securityAPI = {
    getSessions: (userId) => apiClient.get(`/users/${userId}/sessions`),

    revokeSession: (userId, sessionId) =>
        apiClient.delete(`/users/${userId}/sessions/${sessionId}`),

    revokeOtherSessions: (userId) => apiClient.delete(`/users/${userId}/sessions`),

    getLoginHistory: (userId, limit = 10) =>
        apiClient.get(`/users/${userId}/login-history`, { params: { limit } }),

    getSecuritySettings: (userId) => apiClient.get(`/users/${userId}/security`),

    setupTwoFactor: (userId) =>
        apiClient.post(`/users/${userId}/security/two-factor/setup`),

    verifyTwoFactor: (userId, code) =>
        apiClient.post(`/users/${userId}/security/two-factor/verify`, { code }),

    disableTwoFactor: (userId, code, ctx) =>
        apiClient.put(`/users/${userId}/security/two-factor`, { enabled: false,
            ...(typeof code === 'string' && code.trim() ? { code: code.trim() } : {}) },
            { _settingsOwner: ctx?.owner, _settingsSession: ctx?.session })
}

// Chat API
export const chatAPI = {
    createDirectChat: (userId, contactId) =>
        apiClient.post('/chats/direct', null, { params: { userId, contactId } }),

    createGroupChat: (userId, { name, description, avatar, isPrivate, memberIds }) =>
        apiClient.post('/chats/group', { name, description, avatar, isPrivate, memberIds }, { params: { userId } }),

    getUserChats: (userId) => apiClient.get(`/chats/user/${userId}`),

    getChatById: (chatId, userId) =>
        apiClient.get(`/chats/${chatId}`, { params: { userId } }),

    deleteChat: (chatId, userId) =>
        apiClient.delete(`/chats/${chatId}`, { params: { userId } }),

    // Both facades use the same owned read transport; two arguments remain explicit ALL.
    getChatReadState: (chatId, userId, options) => requestChatRead(chatId, userId, null, options),
    markChatMessagesAsRead: (chatId, userId, throughMessageId = null, options) =>
        requestChatRead(chatId, userId, throughMessageId, options, true)
}

// Message API
export const messageAPI = {
    sendMessage: (chatId, senderId, content, messageType = 'text', fileUrl = null, replyToMessageId = null) =>
        apiClient.post('/messages', { chatId, senderId, content, messageType, fileUrl, replyToMessageId }),

    getChatMessages: (chatId, userId, page = 0, size = 50) =>
        apiClient.get(`/messages/chat/${chatId}`, { params: { userId, page, size } }),

    aroundMessage: (chatId, messageId, size = 50) =>
        apiClient.get(`/messages/chat/${chatId}/around/${messageId}`, { params: { size } }),

    searchMessages: (chatId, query, page = 0, size = 30) =>
        apiClient.get(`/messages/chat/${chatId}/search`, { params: { query, page, size } }),

    editMessage: (messageId, content) =>
        apiClient.patch(`/messages/${messageId}`, { content }),

    recallMessage: (messageId) =>
        apiClient.post(`/messages/${messageId}/recall`),

    toggleReaction: (messageId, emoji) =>
        apiClient.post(`/messages/${messageId}/reactions`, { emoji }),

    getEditHistory: (messageId) =>
        apiClient.get(`/messages/${messageId}/edits`),

    markDelivered: (messageId) =>
        apiClient.post(`/messages/${messageId}/delivered`),

    markMessageAsRead: (messageId, userId) =>
        apiClient.put(`/messages/${messageId}/read`, null, { params: { userId } }),

    getChatReadState: (chatId, userId, options) => requestChatRead(chatId, userId, null, options),
    markChatMessagesAsRead: (chatId, userId, throughMessageId = null, options) =>
        requestChatRead(chatId, userId, throughMessageId, options, true)
}

// Contact API
export const contactAPI = {
    // 添加联系人（会根据目标用户的隐私设置决定是直接添加还是发送申请）
    addContact: (userId, contactUserId, message = null) =>
        apiClient.post('/contacts', { userId, contactUserId, message }),

    removeContact: (userId, contactUserId) =>
        apiClient.delete('/contacts', { data: { userId, contactUserId } }),

    getContacts: (userId) => apiClient.get(`/contacts/user/${userId}`),

    getContactsDetailed: (userId) => apiClient.get(`/contacts/user/${userId}/detailed`),

    checkIsContact: (userId, contactUserId) =>
        apiClient.get('/contacts/check', { params: { userId, contactUserId } }),

    getMutualContacts: (userId1, userId2) =>
        apiClient.get('/contacts/mutual', { params: { userId1, userId2 } }),

    // ==================== 好友申请相关API ====================

    // 获取待处理的好友申请（收到的）
    getPendingRequests: (userId) =>
        apiClient.get(`/contacts/requests/pending/${userId}`),

    // 获取已发送的好友申请
    getSentRequests: (userId) =>
        apiClient.get(`/contacts/requests/sent/${userId}`),

    // 获取待处理申请数量
    getPendingRequestCount: (userId) =>
        apiClient.get(`/contacts/requests/count/${userId}`),

    // 接受好友申请
    acceptRequest: (requestId, userId) =>
        apiClient.post(`/contacts/requests/${requestId}/accept`, null, { params: { userId } }),

    // 拒绝好友申请
    rejectRequest: (requestId, userId) =>
        apiClient.post(`/contacts/requests/${requestId}/reject`, null, { params: { userId } }),

    // ==================== 黑名单相关API ====================

    // 获取黑名单列表
    getBlacklist: (userId) =>
        apiClient.get(`/contacts/blacklist/${userId}`),

    // 拉黑用户
    blockUser: (userId, contactUserId) =>
        apiClient.post('/contacts/blacklist', { userId, contactUserId }),

    // 取消拉黑
    unblockUser: (userId, contactUserId) =>
        apiClient.delete('/contacts/blacklist', { data: { userId, contactUserId } }),

    // 检查是否已拉黑
    checkBlocked: (userId, blockedUserId) =>
        apiClient.get('/contacts/blocked/check', { params: { userId, blockedUserId } })
}

// Group API
export const groupAPI = {
    // 获取群组信息
    getGroupById: (groupId) =>
        apiClient.get(`/groups/${groupId}`),

    // 获取群组成员列表（包含角色信息）
    getGroupMembers: (groupId) =>
        apiClient.get(`/groups/${groupId}/members`),

    // 退出群聊
    leaveGroup: (groupId, userId) =>
        apiClient.post(`/groups/${groupId}/leave`, null, { params: { userId } }),

    // 移除成员（管理员权限）
    removeMember: (groupId, memberId, userId) =>
        apiClient.delete(`/groups/${groupId}/members/${memberId}`, { params: { userId } }),

    // 添加成员
    addMembers: (groupId, userId, memberIds) =>
        apiClient.post(`/groups/${groupId}/members`, { userIds: memberIds }, { params: { userId } }),

    // 设置/取消管理员（群主权限）
    setAdmin: (groupId, memberId, userId, isAdmin) =>
        apiClient.put(`/groups/${groupId}/members/${memberId}/admin`, null, { params: { userId, isAdmin } }),

    // 转让群主
    transferOwnership: (groupId, userId, newOwnerId) =>
        apiClient.post(`/groups/${groupId}/transfer`, null, { params: { userId, newOwnerId } }),

    // 解散群聊（群主权限）
    deleteGroup: (groupId, userId) =>
        apiClient.delete(`/groups/${groupId}`, { params: { userId } }),

    // 更新群组信息
    updateGroup: (groupId, userId, data) =>
        apiClient.put(`/groups/${groupId}`, data, { params: { userId } })
}

// Companion API
export const companionAPI = {
    initRoles: (userId) =>
        apiClient.post('/companion/roles/init', null, { params: { userId } }),

    getRoles: (userId) =>
        apiClient.get('/companion/roles', { params: { userId } }),

    updateRole: (roleId, userId, data) =>
        apiClient.put(`/companion/roles/${roleId}`, data, { params: { userId } }),

    getConversation: (roleId, userId) =>
        apiClient.get(`/companion/conversations/${roleId}`, { params: { userId } }),

    clearConversation: (roleId, userId) =>
        apiClient.delete(`/companion/conversations/${roleId}`, { params: { userId } }),

    restoreConversation: (roleId, userId) =>
        apiClient.post(`/companion/conversations/${roleId}`, null, { params: { userId } }),

    // clientMsgId makes the send idempotent: the server files a given id once.
    sendMessage: (roleId, userId, content, sceneKey = null, clientMsgId = null, expectedSession) =>
        apiClient.post('/companion/messages', { roleId, content, sceneKey, clientMsgId, expectedSession }, { params: { userId } }),

    // Her inner monologue. Generated on demand — one model call per open.
    innerVoice: (roleId, userId) =>
        apiClient.post(`/companion/inner-voice/${roleId}`, null, { params: { userId } }),

    // What the role's model channel actually resolves to, and which piece is
    // missing when it cannot reach a model. No model call.
    modelStatus: (roleId, userId) =>
        apiClient.get(`/companion/model-status/${roleId}`, { params: { userId } }),

    // One tiny round trip through the resolved channel.
    modelTest: (roleId, userId) =>
        apiClient.post(`/companion/model-test/${roleId}`, null, { params: { userId } }),

    // ── Tavern sessions: one evening at a time ─────────────────────────────
    openSession: (userId, roleId, sceneKey) =>
        apiClient.post('/tavern/sessions/open', { roleId, sceneKey }, { params: { userId } }),

    activeSession: (userId, roleId) =>
        apiClient.get('/tavern/sessions/active', { params: { userId, roleId } }),

    closeSession: (sessionId, userId) =>
        apiClient.post(`/tavern/sessions/${sessionId}/close`, null, { params: { userId }, timeout: 12000 }),

    sessionHistory: (userId, roleId) =>
        apiClient.get('/tavern/sessions', { params: { userId, roleId } }),

    // Inviting and closing both end in a model call. Cap the wait on the client
    // too, so a hung provider can never leave the UI spinning forever.
    // modelUrl is optional: omit it and the tavern picks a model nobody wears;
    // 'none' seats the guest with no 3D model, so she wears portraitUrl instead.
    inviteGuest: (userId, sceneKey, modelUrl = null, name = null, portraitUrl = null) =>
        apiClient.post('/tavern/roles/invite', { sceneKey, modelUrl, portraitUrl, name }, { params: { userId }, timeout: 12000 }),

    // The models a guest can wear — the same catalogue the settings panel lists.
    inviteModels: (userId) =>
        apiClient.get('/tavern/roles/models', { params: { userId } }),

    adoptGuest: (roleId, userId, sessionId) =>
        apiClient.post(`/tavern/roles/${roleId}/adopt`, { sessionId }, { params: { userId } }),

    getMemories: (roleId, userId) =>
        apiClient.get('/companion/memories', { params: { userId, roleId } }),

    createMemory: (userId, data) =>
        apiClient.post('/companion/memories', data, { params: { userId } }),

    confirmMemory: (id, userId) =>
        apiClient.post(`/companion/memories/${id}/confirm`, null, { params: { userId } }),

    deleteMemory: (id, userId) =>
        apiClient.delete(`/companion/memories/${id}`, { params: { userId } }),

    clearMemories: (roleId, userId) =>
        apiClient.delete('/companion/memories', { params: { userId, roleId } }),

    getGrowth: (roleId, userId) =>
        apiClient.get(`/companion/growth/${roleId}`, { params: { userId } }),

    getStatus: (roleId, userId) =>
        apiClient.get(`/companion/status/${roleId}`, { params: { userId } }),

    updateStatus: (roleId, userId, data) =>
        apiClient.put(`/companion/status/${roleId}`, data, { params: { userId } }),

    saveCredential: (userId, data) =>
        apiClient.post('/companion/model-credential', data, { params: { userId } }),

    getCredentialStatus: (userId, provider = 'openai-compatible') =>
        apiClient.get('/companion/model-credential/status', { params: { userId, provider } }),

    bindModel: (roleId, userId, data) =>
        apiClient.put(`/companion/model-binding/${roleId}`, data, { params: { userId } }),

    uploadModelAsset: (file) => {
        const formData = new FormData()
        formData.append('file', file)
        return apiClient.post('/companion/assets/model', formData, {
            headers: { 'Content-Type': 'multipart/form-data' }
        })
    },

    uploadMotionAsset: (file, payload = {}) => {
        const formData = new FormData()
        formData.append('file', file)
        if (payload.key) formData.append('key', payload.key)
        if (payload.label) formData.append('label', payload.label)
        if (payload.labelEn) formData.append('labelEn', payload.labelEn)
        return apiClient.post('/companion/assets/motion', formData, {
            headers: { 'Content-Type': 'multipart/form-data' }
        })
    },

    getModelAssets: () =>
        apiClient.get('/companion/assets/models'),

    renameModelAsset: (oldFileName, newFileName) =>
        apiClient.put('/companion/assets/model/rename', { oldFileName, newFileName }),

    getMotionAssets: () =>
        apiClient.get('/companion/assets/motions'),

    renameMotionAsset: (key, label) =>
        apiClient.put(`/companion/assets/motion/${encodeURIComponent(key)}/rename`, { label }),

    deleteMotionAsset: (key) =>
        apiClient.delete(`/companion/assets/motion/${encodeURIComponent(key)}`)
}

// File API
export const fileAPI = {
    uploadFile: (file, uploaderId = null, onProgress = null) => {
        const formData = new FormData()
        formData.append('file', file)
        if (uploaderId) formData.append('uploaderId', uploaderId)
        return apiClient.post('/files/upload', formData, {
            headers: { 'Content-Type': 'multipart/form-data' },
            onUploadProgress: onProgress ? (e) => {
                const percent = Math.round((e.loaded * 100) / e.total)
                onProgress(percent)
            } : undefined
        })
    },

    uploadChunk: (chunk, chunkIndex, totalChunks, fileId, filename, totalSize, uploaderId = null) => {
        const formData = new FormData()
        formData.append('file', chunk)
        formData.append('chunkIndex', chunkIndex)
        formData.append('totalChunks', totalChunks)
        formData.append('fileId', fileId)
        if (filename) formData.append('filename', filename)
        if (totalSize) formData.append('totalSize', totalSize)
        if (uploaderId) formData.append('uploaderId', uploaderId)
        return apiClient.post('/files/upload/chunk', formData, {
            headers: { 'Content-Type': 'multipart/form-data' }
        })
    },

    getFileInfo: (fileId) => apiClient.get(`/files/${fileId}/info`),

    getDownloadUrl: (fileId) => `${API_BASE_URL}/files/download/${fileId}`,

    getPreviewUrl: (fileId) => `${API_BASE_URL}/files/preview/${fileId}`,

    getAccess: (reference) => apiClient.get('/files/access', { params: { reference } })
}

export default apiClient

/**
 * Resolve a relative file URL (e.g. /uploads/...) to a full URL pointing to the backend server.
 * Returns the original value for absolute URLs, data URIs, or empty/null values.
 */
export function resolveFileUrl(url) {
    return resolveAvatarUrl(url, SERVER_BASE_URL)
}
