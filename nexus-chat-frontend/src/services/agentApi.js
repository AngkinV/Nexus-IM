import axios from 'axios'
import { API_BASE_URL } from './runtimeConfig'
import i18n from '@/locales/i18n'
import { HTTP_MESSAGE_PROTOCOL, HTTP_MESSAGE_PROTOCOL_HEADER } from './api'

const apiClient = axios.create({
    baseURL: API_BASE_URL,
    headers: { 'Content-Type': 'application/json' }
})

apiClient.interceptors.request.use(config => {
    const token = localStorage.getItem('token')
    const capturedAuthorization = config.headers?.get?.('Authorization') || config.headers?.Authorization
    if (token && !capturedAuthorization) {
        config.headers.Authorization = `Bearer ${token}`
    }
    return config
})

export const AGENT_OP = Object.freeze({
    ASSISTANT_CHAT: 'ASSISTANT_CHAT',
    CHAT_SUMMARY: 'CHAT_SUMMARY',
    TODO_EXTRACT: 'TODO_EXTRACT',
    REPLY_SUGGEST: 'REPLY_SUGGEST'
})

const sessionPath = sid => `/agent/sessions/${encodeURIComponent(sid)}`
const artifactPath = (sid, id) => `${sessionPath(sid)}/artifacts/${encodeURIComponent(id)}`

/** Axios rejects HTTP errors; a non-OK AgentCommonResponse isn't a success either. */
export function agentData(response) {
    const envelope = response?.data
    if (envelope?.code !== 'OK' || !Object.hasOwn(envelope, 'data')) {
        throw Object.assign(new Error(envelope?.message || 'Invalid agent response'), { code: envelope?.code })
    }
    return envelope.data
}

export function agentOwnerId() {
    try {
        if (!localStorage.getItem('token')) return null
        const id = JSON.parse(localStorage.getItem('user'))?.id
        return (typeof id === 'number' || typeof id === 'string') && String(id).trim() ? String(id) : null
    } catch { return null }
}

// Pin identity before Axios schedules its interceptor; CRUD cannot migrate to another login.
function accountAuth(signal) {
    const token = localStorage.getItem('token')
    if (!token) throw Object.assign(new Error('Agent sign-in required'), { code: 'AUTH' })
    return { headers: { Authorization: `Bearer ${token}` }, ...(signal ? { signal } : {}) }
}

function mcpAuth() {
    // Capture identity before Axios's async interceptor; switching accounts cannot retarget a secret write.
    const token = localStorage.getItem('token')
    if (!token || !agentOwnerId()) throw Object.assign(new Error('MCP sign-in required'), { code: 'MCP_SIGN_IN' })
    return { headers: { Authorization: `Bearer ${token}` } }
}

function messageDraftConfig(config) {
    // Capture the caller's account before Axios's async interceptor; never retarget a draft/confirmation.
    const token = config?.token
    if (!token) throw Object.assign(new Error('Agent message sign-in required'), { code: 'AUTH' })
    return {
        signal: config.signal,
        headers: { Authorization: `Bearer ${token}`, [HTTP_MESSAGE_PROTOCOL_HEADER]: HTTP_MESSAGE_PROTOCOL }
    }
}

export const agentAPI = {
    scopeCandidates: ({ query = '', type = 'all', limit = 20, cursor = null } = {}) => apiClient.get('/agent/scope/candidates', {
        ...accountAuth(), params: { query, type, limit, ...(cursor ? { cursor } : {}) }
    }),
    scopeResources: () => apiClient.get('/agent/scope/resources'),
    getMessageAuthor: (sid, config) => apiClient.get(`${sessionPath(sid)}/message-author`, messageDraftConfig(config)),
    bindMessageAuthor: (sid, { agentId, providerId, expectedBindingVersion }, config) =>
        apiClient.put(`${sessionPath(sid)}/message-author`, { agentId, providerId, expectedBindingVersion }, messageDraftConfig(config)),
    messageAuthorProviders: config => apiClient.get('/agent/providers', { ...messageDraftConfig(config), params: { purpose: 'chat' } }),
    resolveMessageDraft: (sid, runId, config) => apiClient.post(
        `${sessionPath(sid)}/runs/${encodeURIComponent(runId)}/message-draft`, {}, messageDraftConfig(config)),
    confirmMessageDraft: (sid, runId, { authorizationId, clientMsgId }, config) => apiClient.post(
        `${sessionPath(sid)}/runs/${encodeURIComponent(runId)}/message-confirmation`,
        { authorizationId, clientMsgId }, messageDraftConfig(config)),
    getScope: (sid, config) => apiClient.get(`${sessionPath(sid)}/scope`, config ? messageDraftConfig(config) : undefined),
    /** One explicit human consent POST; GET binding is not a live grant. Never start a model here. */
    confirmSummaryScope: (sid, { chatId, expectedBindingVersion, runId, consent }, config) => apiClient.post(
        `${sessionPath(sid)}/summary-scope`,
        { chatId, expectedBindingVersion, ...(runId == null ? {} : { runId }), consent }, messageDraftConfig(config)),
    putScope: (sid, expectedBindingVersion, selection) => apiClient.put(`${sessionPath(sid)}/scope`, { expectedBindingVersion, selection }),
    // User-level MCP management: Java BFF only; no session or external connection.
    listMcpServers: () => apiClient.get('/agent/mcp/servers', mcpAuth()),
    createMcpServer: payload => apiClient.post('/agent/mcp/servers', payload, mcpAuth()),
    patchMcpServer: (id, payload) => apiClient.patch(`/agent/mcp/servers/${encodeURIComponent(id)}`, payload, mcpAuth()),
    deleteMcpServer: (id, expectedConfigVersion) => apiClient.delete(`/agent/mcp/servers/${encodeURIComponent(id)}`, { ...mcpAuth(), data: { expectedConfigVersion } }),
    testMcpServer: (id, expectedConfigVersion) => apiClient.post(`/agent/mcp/servers/${encodeURIComponent(id)}/test`, { expectedConfigVersion }, mcpAuth()),
    mcpServerTools: id => apiClient.get(`/agent/mcp/servers/${encodeURIComponent(id)}/tools`, mcpAuth()),
    refreshMcpServerTools: (id, expectedConfigVersion) => apiClient.post(`/agent/mcp/servers/${encodeURIComponent(id)}/tools/refresh`, { expectedConfigVersion }, mcpAuth()),
    mcpServerStatus: id => apiClient.get(`/agent/mcp/servers/${encodeURIComponent(id)}/status`, mcpAuth()),

    /** Create a new Agent session (Mode A: AI 助手会话). */
    createSession: ({ entryMode = AGENT_OP.ASSISTANT_CHAT, title = i18n.global.t('agent.title'), boundChatId = null, parentSessionId = null, originRunId = null, creationRequestId } = {}, { signal } = {}) =>
        apiClient.post('/agent/sessions', { entryMode, title, boundChatId, parentSessionId, originRunId, creationRequestId }, accountAuth(signal)),

    /** Ensure a server-idempotent owned workbench session for a synced chat extraction sourceKey. */
    ensureSyncSession: ({ chatId, sourceKey, title = i18n.global.t('agent.title'), entryMode = AGENT_OP.ASSISTANT_CHAT } = {}) =>
        apiClient.post('/agent/sessions/sync', { chatId, sourceKey, title, entryMode }, accountAuth()),

    /** List the current user's sessions (history dropdown). */
    listSessions: () => apiClient.get('/agent/sessions', accountAuth()),
    listChildSessions: sid => apiClient.get(`${sessionPath(sid)}/children`, accountAuth()),

    /** Read and validate an owned explicit session target (existing Java GET). */
    getSession: (sid, config) => apiClient.get(sessionPath(sid), config ? messageDraftConfig(config) : accountAuth()),

    /** Rename a session. */
    renameSession: (sessionId, title) =>
        apiClient.patch(`${sessionPath(sessionId)}`, { title }, accountAuth()),

    /** Delete a session (clears short-term memory too). */
    deleteSession: (sessionId) =>
        apiClient.delete(`${sessionPath(sessionId)}`, accountAuth()),

    /** Fetch persisted messages of a session (currently from Redis short-term memory). */
    sessionMessages: (sessionId) =>
        apiClient.get(`${sessionPath(sessionId)}/messages`),
    pendingRuns: sid => apiClient.get(`${sessionPath(sid)}/runs/pending`),
    cancelRun: (sid, runId, token) => apiClient.post(`${sessionPath(sid)}/runs/${encodeURIComponent(runId)}/cancel`, {},
        token ? { headers: { Authorization: `Bearer ${token}` } } : undefined),
    listRuns: (sid, config) => apiClient.get(`${sessionPath(sid)}/runs`, config ? messageDraftConfig(config) : undefined),
    /** There is no standalone artifact GET. Re-read the owned run projection on the existing Java /runs GET. */
    getRunArtifact: async (sid, runId, artifactId, config) => {
        const data = agentData(await apiClient.get(`${sessionPath(sid)}/runs`, messageDraftConfig(config)))
        const runs = data?.runs
        const matches = Array.isArray(runs) ? runs.filter(run => run?.runId === runId) : []
        const run = matches[0]
        if (matches.length === 1 && run.sessionId === sid && run.scopeState === 'unavailable') {
            throw Object.assign(new Error('Owned run Scope revoked'), { code: 'SUMMARY_CONTEXT' })
        }
        const artifacts = Array.isArray(run?.artifacts) ? run.artifacts.filter(artifact => artifact?.id === artifactId && artifact.runId === runId) : []
        if (matches.length !== 1 || run.sessionId !== sid || artifacts.length !== 1 || run.summaryContext == null) {
            throw Object.assign(new Error('Owned run artifact unavailable'), { code: 'SUMMARY_INVALID' })
        }
        // These are unmodified fields from ONE current owned GET, not a cached artifact or a fabricated read receipt.
        return { run, artifact: artifacts[0], summaryContext: run.summaryContext }
    },
    listAttachments: sid => apiClient.get(`${sessionPath(sid)}/attachments`),
    listTasks: sid => apiClient.get(`${sessionPath(sid)}/tasks`),
    uploadAttachment: (sid, file, options = null) => {
        const form = new FormData()
        form.append('file', file)
        const query = options?.sourceKey ? `?sourceKey=${encodeURIComponent(options.sourceKey)}` : ''
        return apiClient.post(`${sessionPath(sid)}/attachments${query}`, form, { headers: { 'Content-Type': undefined } })
    },
    removeAttachment: (sid, id) => apiClient.delete(`${sessionPath(sid)}/attachments/${encodeURIComponent(id)}`),
    previewPatch: (sid, id, baseAttachmentId) => apiClient.post(`${artifactPath(sid, id)}/patch-preview`, { baseAttachmentId }),
    applyPatch: (sid, id, { baseAttachmentId, baseHash, patchHash }) =>
        apiClient.post(`${artifactPath(sid, id)}/apply`, { baseAttachmentId, baseHash, patchHash, confirmed: true }),
    createTasks: (sid, id) => apiClient.post(`${artifactPath(sid, id)}/tasks`),
    createTasksFromItems: (sid, payload) => apiClient.post(`${sessionPath(sid)}/tasks`, payload),
    updateTask: (sid, id, patchOrStatus) => apiClient.patch(
        `${sessionPath(sid)}/tasks/${encodeURIComponent(id)}`,
        typeof patchOrStatus === 'string' ? { status: patchOrStatus } : patchOrStatus
    ),
    saveArtifact: (sid, id) => apiClient.post(`${artifactPath(sid, id)}/save`),

    /** Non-streaming chat (kept as a fallback when SSE fails). */
    chat: (sessionId, payload) =>
        apiClient.post(`${sessionPath(sessionId)}/chat`, payload),

    /** Clear short-term Redis memory for a session. */
    clearSessionMemory: (sessionId) =>
        apiClient.delete(`${sessionPath(sessionId)}/memory`),

    /** Clear all long-term memory for the current user. */
    resetLongTermMemory: () =>
        apiClient.post('/agent/memory/reset', {}),

    /** Mode B endpoints — explicit user-triggered private chat actions. */
    summarize: (chatId, payload, config) => apiClient.post(`/agent/chats/${encodeURIComponent(chatId)}/summarize`, payload, config),
    todoExtract: (chatId, payload, config) => apiClient.post(`/agent/chats/${encodeURIComponent(chatId)}/todo-extract`, payload, config),
    replySuggest: (chatId, payload, config) => apiClient.post(`/agent/chats/${encodeURIComponent(chatId)}/reply-suggest`, payload, config),
    replyPublish: (chatId, payload, config) => apiClient.post(`/agent/chats/${encodeURIComponent(chatId)}/reply-publish`, payload, config),

    // ---- Provider management (Step-1 multi-provider feature) ----
    listProviders: (purpose, config) => apiClient.get('/agent/providers', {
        ...(config ? messageDraftConfig(config) : accountAuth()), params: purpose ? { purpose } : undefined
    }),
    listProviderModels: (id) => apiClient.get(`/agent/providers/${encodeURIComponent(id)}/models`, accountAuth()),
    upsertProvider: (payload) => apiClient.post('/agent/providers', payload, accountAuth()),
    deleteProvider: (id) => apiClient.delete(`/agent/providers/${id}`, accountAuth()),
    setDefaultProvider: (id) => apiClient.post(`/agent/providers/${id}/default`, null, accountAuth()),
    // Python's probe budget is 120s; allow BFF overhead, but never spin forever.
    // Capture Authorization before Axios's async interceptor so logout/relogin
    // cannot redirect a paid probe to a different account's credential.
    testProvider: (id, { token = localStorage.getItem('token') } = {}) => {
        if (!token) throw Object.assign(new Error('Provider sign-in required'), { code: 'AUTH' })
        return apiClient.post(`/agent/providers/${encodeURIComponent(id)}/test`, null, {
            headers: { Authorization: `Bearer ${token}` }, timeout: 135_000
        })
    }
}

/**
 * Streaming chat over SSE.
 *
 * The browser's native EventSource does not support POST + Authorization headers,
 * so we use fetch + ReadableStream and parse SSE frames manually.
 *
 * Returns an object with `cancel()` to abort the stream and `done` Promise.
 *
 * onEvent({name, data, id}) observes each valid wire frame once. Transport errors go to
 * onTransportError and legacy onError, never to onEvent. onClose also runs for a rejected POST.
 * Legacy handlers:
 *   onMeta(payload)
 *   onStage(payload)        // payload: { phase, ... } — context / knowledge / mock / model
 *   onReasoning(payload)    // payload: { iteration, text } — the model's own thinking
 *   onToolCall(payload)
 *   onToolResult(payload)
 *   onDelta(payload)        // payload: { text }
 *   onUsage(payload)
 *   onDone(payload)         // payload: { finishReason }
 *   onError(payload)        // payload: { code, message }
 */
export function streamAgentChat(sessionId, payload, handlers = {}, config = null) {
    const headers = config ? messageDraftConfig(config).headers : null
    return streamAgent(`${API_BASE_URL}/agent/sessions/${encodeURIComponent(sessionId)}/chat/stream`, payload, handlers, headers, config?.signal)
}

export function streamAgentMessageDraft(sessionId, payload, handlers = {}, config) {
    const { headers } = messageDraftConfig(config)
    return streamAgent(`${API_BASE_URL}/agent/sessions/${encodeURIComponent(sessionId)}/message-drafts/stream`, payload, handlers, headers, config.signal)
}

export function streamAgentResume(sessionId, runId, payload, handlers = {}) {
    return streamAgent(`${API_BASE_URL}/agent/sessions/${encodeURIComponent(sessionId)}/runs/${encodeURIComponent(runId)}/resume/stream`, payload, handlers)
}

const eventHandlers = new Map(Object.entries({
    meta: 'onMeta', summary_context: 'onSummaryContext', stage: 'onStage', reasoning: 'onReasoning', tool_call: 'onToolCall', tool_result: 'onToolResult',
    agent_output: 'onAgentOutput', sources: 'onSources', artifact: 'onArtifact', delta: 'onDelta', usage: 'onUsage',
    done: 'onDone', error: 'onError'
}))
const streamError = (code, message) => Object.assign(new Error(message), { code })

function parseFrame(frame) {
    let name = 'message', id = null
    const lines = []
    for (const line of frame.split('\n')) {
        const colon = line.indexOf(':')
        const field = colon < 0 ? line : line.slice(0, colon)
        const value = colon < 0 ? '' : line.slice(colon + 1).replace(/^ /, '')
        if (field === 'event') name = value || 'message'
        if (field === 'id' && !value.includes('\0')) id = value
        if (field === 'data') lines.push(value)
    }
    if (!lines.length) return null // comment/heartbeat
    let data
    try { data = JSON.parse(lines.join('\n')) } catch { /* fail closed below */ }
    if (!data || typeof data !== 'object' || Array.isArray(data)) {
        throw streamError('STREAM_INVALID_FRAME', `Invalid JSON object in ${name} event`)
    }
    return { name, data, id }
}

function streamAgent(url, payload, handlers, capturedHeaders = null, capturedSignal = null) {
    const controller = new AbortController()
    const cancelCaptured = () => controller.abort(capturedSignal?.reason)
    if (capturedSignal?.aborted) cancelCaptured()
    else capturedSignal?.addEventListener('abort', cancelCaptured, { once: true })
    const { signal } = controller
    const headers = { 'Content-Type': 'application/json', Accept: 'text/event-stream' }
    if (capturedHeaders) Object.assign(headers, capturedHeaders)
    else {
        const token = localStorage.getItem('token')
        if (token) headers.Authorization = `Bearer ${token}`
    }
    let reader, closing
    const closeReader = () => { if (reader) closing ??= reader.cancel().catch(() => {}) }
    signal.addEventListener('abort', closeReader, { once: true })

    const done = (async () => {
        let response, completed = false, errorEvent = false, runId = null, attemptId = null
        try {
            if (signal.aborted) return // An already-cancelled human gesture must not dispatch even a POST.
            response = await fetch(url, { method: 'POST', headers, body: JSON.stringify(payload), signal, credentials: 'include' })
            if (signal.aborted) return
            if (!response.ok) {
                const body = await response.json().catch(() => null)
                throw Object.assign(streamError(body?.code || `HTTP_${response.status}`, body?.message || `HTTP ${response.status}`), { status: response.status })
            }
            if (!/^text\/event-stream(?:\s*;|$)/i.test(response.headers.get('content-type') || '') || !response.body) {
                throw streamError('STREAM_CONTENT_TYPE', 'Expected a text/event-stream response')
            }
            reader = response.body.getReader()
            const decoder = new TextDecoder('utf-8', { fatal: true })
            let buffer = '', afterCR = false
            const retiredAttempts = new Set()
            while (!completed && !signal.aborted) {
                const part = await reader.read()
                if (signal.aborted) break
                let chunk = decoder.decode(part.value, { stream: !part.done })
                if (chunk) {
                    if (afterCR && chunk.startsWith('\n')) chunk = chunk.slice(1)
                    afterCR = chunk.endsWith('\r')
                    buffer += chunk.replace(/\r\n?/g, '\n')
                }
                let end
                while (!completed && !signal.aborted && (end = buffer.indexOf('\n\n')) !== -1) {
                    const frame = parseFrame(buffer.slice(0, end))
                    buffer = buffer.slice(end + 2)
                    if (!frame) continue
                    // Keep the wire observer lossless; unrelated frames cannot close this POST or reach legacy handlers.
                    handlers.onEvent?.(frame)
                    if (frame.data.runId && runId && frame.data.runId !== runId) continue
                    runId ??= frame.data.runId
                    const attempt = frame.data.attemptId ?? frame.data.traceId
                    if (attempt && attemptId && attempt !== attemptId && frame.name !== 'meta') continue
                    if (frame.name === 'meta' && attempt) {
                        // Only a previously unseen meta can announce a new attempt, not a replay.
                        if (retiredAttempts.has(attempt)) continue
                        if (attemptId && attempt !== attemptId) retiredAttempts.add(attemptId)
                        attemptId = attempt
                    }
                    completed = frame.name === 'done'
                    if (frame.name === 'error' && (frame.data.scope === 'run' || (!frame.data.scope && !frame.data.agentId))) errorEvent = true
                    const handler = eventHandlers.get(frame.name)
                    if (handler) handlers[handler]?.(frame.data)
                }
                if (part.done) break // SSE dispatch requires a blank line, not just EOF.
            }
            if (!completed && !errorEvent && !signal.aborted) {
                throw streamError('STREAM_INCOMPLETE', i18n.global.t('agent.streamInterrupted'))
            }
        } catch (err) {
            if (!signal.aborted) {
                const diagnostic = { status: err.status, code: err.code || (response ? 'STREAM' : 'NETWORK'), message: err.message }
                // Transport failures are not fabricated server events. Existing onError subscribers still receive both.
                handlers.onTransportError?.(diagnostic)
                handlers.onError?.(diagnostic)
            }
        } finally {
            signal.removeEventListener('abort', closeReader)
            capturedSignal?.removeEventListener('abort', cancelCaptured)
            if (reader) { closeReader(); await closing; reader.releaseLock() }
            else if (response?.body && !response.bodyUsed) await response.body.cancel().catch(() => {})
            handlers.onClose?.({ completed, cancelled: signal.aborted })
        }
    })()
    return { cancel: () => controller.abort(), done }
}
