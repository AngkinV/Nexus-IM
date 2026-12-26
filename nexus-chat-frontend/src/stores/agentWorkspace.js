import { defineStore } from 'pinia'
import { ref, watch } from 'vue'
import { useUserStore } from './user'
import { emptyScope, normalizeScope, sameScopeSelection, scopeFailure, scopeRequest } from '@/components/agent/scopeSelection.mjs'
import { agentAPI, agentData, agentOwnerId } from '@/services/agentApi'
import { sameAccountSession } from '@/router/navigation'

function items(data, field) {
    const list = Array.isArray(data) ? data : data?.[field]
    if (!Array.isArray(list)) throw new Error(`Missing workspace ${field}`)
    return list
}

function upsert(list, item) {
    if (!item?.id) throw new Error('Missing workspace record ID')
    const index = list.findIndex(existing => existing.id === item.id)
    if (index === -1) list.push(item)
    else list[index] = item
}

export const useAgentWorkspaceStore = defineStore('agentWorkspace', () => {
    const sessionId = ref(null), attachments = ref([]), tasks = ref([])
    const handoffNotice = ref(null)
    const chatSyncRecords = ref({})
    const emptyCandidates = () => ({
        items: [], nextCursor: null, hasMore: false, limit: 20, type: 'all', query: '',
        directoryVersion: null, loaded: false, loading: false, error: '', staleReset: false
    })
    const scopeSelection = ref(emptyScope()), scopeConfirmed = ref(false), bindingVersion = ref(null), sessionGeneration = ref(null)
    const scopeResources = ref({ contacts: [], groups: [] }), scopeError = ref(''), scopeLoading = ref(false)
    const scopeCandidates = ref(emptyCandidates()), scopeCandidateCache = ref({}), scopeHistoryMode = ref('all')
    let scopeRead = 0, scopeEdit = 0, firstIntent = null, candidateRead = 0, candidateGeneration = 0
    const CURSOR_REASONS = new Set(['cursor_unknown', 'cursor_foreign', 'cursor_mismatch', 'cursor_expired', 'cursor_stale'])
    function normalizeCandidate(item) {
        const type = item?.type === 'group' ? 'group' : 'contact'
        const id = Number(item?.id)
        const chatId = item?.chatId == null ? null : Number(item.chatId)
        const displayName = typeof item?.displayName === 'string' && item.displayName.trim() ? item.displayName.trim() : null
        const username = typeof item?.username === 'string' && item.username.trim() ? item.username.trim() : null
        const label = displayName || username || (typeof item?.label === 'string' ? item.label : '')
        const hasChat = typeof item?.hasChat === 'boolean' ? item.hasChat : chatId != null
        return { type, id, chatId, displayName, username, avatarUrl: item?.avatarUrl ?? null, hasChat, label }
    }
    function cacheCandidates(list) {
        const next = { ...scopeCandidateCache.value }
        for (const item of list) next[`${item.type}:${item.id}`] = item
        scopeCandidateCache.value = next
    }
    function syncResourcesFromCandidates(list, replace = false) {
        const contacts = replace ? new Map() : new Map(scopeResources.value.contacts.map(item => [String(item.id), item]))
        const groups = replace ? new Map() : new Map(scopeResources.value.groups.map(item => [String(item.id), item]))
        for (const item of list) {
            const entry = { type: item.type, id: item.id, chatId: item.chatId, label: item.label, displayName: item.displayName, username: item.username, avatarUrl: item.avatarUrl, hasChat: item.hasChat }
            ;(item.type === 'group' ? groups : contacts).set(String(item.id), entry)
        }
        scopeResources.value = { contacts: [...contacts.values()], groups: [...groups.values()] }
    }
    function setScopeHistoryMode(mode) {
        scopeHistoryMode.value = ['day', 'week', 'all', 'custom'].includes(mode) ? mode : 'all'
    }
    async function loadScopeCandidates({ query = '', type = 'all', limit = 20, cursor = null, append = false, callerCurrent = () => true, _retried = false } = {}) {
        if (!callerCurrent()) return null
        const gen = candidateGeneration, read = ++candidateRead, account = auth.captureSession()
        const valid = () => gen === candidateGeneration && read === candidateRead && sameAccountSession(account, auth.captureSession()) && callerCurrent()
        const cleanQuery = typeof query === 'string' ? query.slice(0, 128) : ''
        const cleanType = ['all', 'contact', 'group'].includes(type) ? type : 'all'
        const cleanLimit = Number.isInteger(limit) && limit >= 1 && limit <= 50 ? limit : 20
        scopeCandidates.value = {
            ...scopeCandidates.value,
            query: cleanQuery, type: cleanType, limit: cleanLimit,
            loading: true, error: '',
            staleReset: append && !_retried ? false : scopeCandidates.value.staleReset
        }
        try {
            const data = agentData(await agentAPI.scopeCandidates({ query: cleanQuery, type: cleanType, limit: cleanLimit, cursor: append ? cursor : null }))
            if (!valid()) return null
            if (!Array.isArray(data?.items) || typeof data?.hasMore !== 'boolean') throw new Error('Invalid scope candidates')
            const pageItems = data.items.map(normalizeCandidate)
            cacheCandidates(pageItems)
            const existing = append ? scopeCandidates.value.items : []
            const seen = new Set(existing.map(item => `${item.type}:${item.id}`))
            const merged = [...existing, ...pageItems.filter(item => !seen.has(`${item.type}:${item.id}`))]
            syncResourcesFromCandidates(merged, !append && !cleanQuery.trim() && cleanType === 'all')
            scopeCandidates.value = {
                items: merged,
                nextCursor: data.nextCursor ?? null,
                hasMore: Boolean(data.hasMore && data.nextCursor),
                limit: data.limit ?? cleanLimit,
                type: data.type ?? cleanType,
                query: cleanQuery,
                directoryVersion: data.directoryVersion ?? null,
                loaded: true,
                loading: false,
                error: '',
                staleReset: _retried
            }
            return scopeCandidates.value
        } catch (error) {
            if (!valid()) return null
            const reason = String(error?.response?.data?.reason || error?.reason || '')
            if (append && cursor && !_retried && CURSOR_REASONS.has(reason)) {
                return loadScopeCandidates({ query: cleanQuery, type: cleanType, limit: cleanLimit, cursor: null, append: false, callerCurrent, _retried: true })
            }
            const message = error?.response?.data?.message || reason || error?.message || 'Failed to load candidates'
            scopeCandidates.value = { ...scopeCandidates.value, loading: false, error: message, nextCursor: CURSOR_REASONS.has(reason) ? null : scopeCandidates.value.nextCursor, hasMore: CURSOR_REASONS.has(reason) ? false : scopeCandidates.value.hasMore }
            throw error
        }
    }
    function scopeTicket() { return { owner: agentOwnerId(), session: sessionId.value, edit: scopeEdit } }
    function scopeCurrent(ticket) { return ticket.owner === agentOwnerId() && ticket.session === sessionId.value && ticket.edit === scopeEdit }
    // A first-send intent belongs to the selection the user confirmed before any
    // session existed. It is not tied to a stale workspace session pointer: the
    // caller is about to create the session this intent will apply to.
    function captureFirstScope() {
        if (owner !== agentOwnerId()) throw new Error('The workspace has changed')
        const selection = normalizeScope(scopeSelection.value)
        if (selection.targets.length && !scopeConfirmed.value) throw new Error('Confirm the scope before sending')
        firstIntent = { owner: agentOwnerId(), edit: scopeEdit, selection, confirmed: scopeConfirmed.value, historyMode: scopeHistoryMode.value }
        return firstIntent
    }
    function restoreFirstScope(intent, sid) {
        if (firstIntent !== intent || intent.owner !== agentOwnerId() || !sid || sessionId.value !== sid || intent.edit !== scopeEdit) throw new Error('The workspace has changed')
        setScope(intent.selection); setScopeHistoryMode(intent.historyMode); scopeConfirmed.value = intent.confirmed; firstIntent = null
    }
    watch(scopeSelection, () => { scopeConfirmed.value = false; ++scopeEdit }, { deep: true, flush: 'sync' })
    function invalidateScope() { scopeConfirmed.value = false; bindingVersion.value = null }
    function setScope(value) { scopeSelection.value = normalizeScope(value); scopeConfirmed.value = false }
    function confirmScope() { scopeSelection.value = normalizeScope(scopeSelection.value); scopeConfirmed.value = true }
    function takeScope(fresh = false) {
        if (fresh && !scopeConfirmed.value) throw new Error('Confirm the current reading scope')
        // Consent belongs to this account/session's current selection, not one
        // message. Editing the selection or invalidating its binding still
        // clears it; Java creates and checks a fresh grant for every request.
        return scopeRequest(scopeSelection.value, scopeConfirmed.value, bindingVersion.value)
    }
    async function loadScope(sid, callerCurrent = () => true, mode = 'selection') {
        if (!['selection', 'binding'].includes(mode)) throw new TypeError('Invalid scope load mode')
        if (!callerCurrent()) return
        select(sid || null)
        const version = generation, read = ++scopeRead, edit = scopeEdit, account = auth.captureSession()
        const selected = normalizeScope(scopeSelection.value), confirmed = scopeConfirmed.value === true
        const previousGeneration = sessionGeneration.value
        const valid = () => current(version) && read === scopeRead && sameAccountSession(account, auth.captureSession()) && callerCurrent()
        // Refreshing authority is not withdrawing the user's unchanged reading
        // intent. No request can leave while the binding version is unknown.
        scopeLoading.value = true; scopeError.value = ''; bindingVersion.value = null
        try {
            const resources = agentData(await agentAPI.scopeResources())
            if (!valid()) return
            if (!Array.isArray(resources?.contacts) || !Array.isArray(resources?.groups)) throw new Error('Invalid scope resources')
            scopeResources.value = resources
            cacheCandidates([...resources.contacts, ...resources.groups].map(normalizeCandidate))
            if (typeof agentAPI.scopeCandidates === 'function') {
                await loadScopeCandidates({ query: scopeCandidates.value.query || '', type: scopeCandidates.value.type || 'all', limit: scopeCandidates.value.limit || 20, cursor: null, append: false, callerCurrent: valid }).catch(() => {})
                if (!valid()) return
            }
            if (!sid) return
            const binding = agentData(await agentAPI.getScope(sid))
            if (!valid() || edit !== scopeEdit) return
            if (!Number.isInteger(binding.bindingVersion) || binding.bindingVersion < 1) throw new Error('Load the current binding version')
            if (!Number.isInteger(binding.sessionGeneration) || binding.sessionGeneration < 1) throw new Error('Load the current session generation')
            const intent = firstIntent?.session === sid && firstIntent.edit === scopeEdit ? firstIntent : null
            // A send/retry refresh reads server authority without selecting the
            // saved default over the currently chosen chats.
            const next = mode === 'binding' ? selected : normalizeScope(binding.selection)
            setScope(next); bindingVersion.value = binding.bindingVersion; sessionGeneration.value = binding.sessionGeneration
            const sameGeneration = previousGeneration == null || previousGeneration === binding.sessionGeneration
            scopeConfirmed.value = confirmed && sameGeneration && sameScopeSelection(selected, next)
            if (intent) intent.edit = scopeEdit
        } catch (error) {
            if (valid() && edit === scopeEdit) {
                bindingVersion.value = null
                if (scopeFailure(error)) scopeConfirmed.value = false
                scopeError.value = error?.response?.data?.message || error.message
            }
            throw error
        } finally { if (current(version) && read === scopeRead) scopeLoading.value = false }
    }
    async function saveScope(sid) {
        if (!sid || sessionId.value !== sid || owner !== agentOwnerId()) throw new Error('The workspace has changed')
        const request = takeScope(true), version = generation, read = ++scopeRead, edit = scopeEdit
        const confirmed = scopeConfirmed.value === true, previousGeneration = sessionGeneration.value
        try {
            const binding = agentData(await agentAPI.putScope(sid, request.expectedBindingVersion, request.scopeSelection))
            if (!current(version) || read !== scopeRead || edit !== scopeEdit) throw new Error('The workspace has changed')
            if (!Number.isInteger(binding.bindingVersion) || binding.bindingVersion < 1) throw new Error('Load the current binding version')
            if (!Number.isInteger(binding.sessionGeneration) || binding.sessionGeneration < 1) throw new Error('Load the current session generation')
            const intent = firstIntent?.session === sid && firstIntent.edit === scopeEdit ? firstIntent : null
            setScope(binding.selection); bindingVersion.value = binding.bindingVersion; sessionGeneration.value = binding.sessionGeneration
            scopeConfirmed.value = confirmed && (previousGeneration == null || previousGeneration === binding.sessionGeneration) && sameScopeSelection(request.scopeSelection, binding.selection)
            if (intent) intent.edit = scopeEdit
        } catch (error) {
            if (current(version) && read === scopeRead && edit === scopeEdit) {
                bindingVersion.value = null
                if (scopeFailure(error)) scopeConfirmed.value = false
                scopeError.value = error?.response?.data?.message || error.message
            }
            throw error
        }
    }
    // Transactional scope update without pre-mutating local selection or auto-confirming; preserves exact snapshot on failure.
    async function saveScopeSelection(sid, nextSelection) {
        if (!sid || sessionId.value !== sid || owner !== agentOwnerId()) throw new Error('The workspace has changed')
        const normalized = normalizeScope(nextSelection)
        const selected = normalizeScope(scopeSelection.value), confirmed = scopeConfirmed.value === true
        const previousGeneration = sessionGeneration.value
        const version = generation, read = ++scopeRead, edit = scopeEdit
        try {
            let expectedVersion = bindingVersion.value
            if (!Number.isInteger(expectedVersion) || expectedVersion < 1) {
                const currentBinding = agentData(await agentAPI.getScope(sid))
                if (!current(version) || read !== scopeRead || edit !== scopeEdit) throw new Error('The workspace has changed')
                if (!Number.isInteger(currentBinding?.bindingVersion) || currentBinding.bindingVersion < 1) throw new Error('Load the current binding version')
                expectedVersion = currentBinding.bindingVersion
            }
            const binding = agentData(await agentAPI.putScope(sid, expectedVersion, normalized))
            if (!current(version) || read !== scopeRead || edit !== scopeEdit) throw new Error('The workspace has changed')
            if (!Number.isInteger(binding?.bindingVersion) || binding.bindingVersion < 1) throw new Error('Load the current binding version')
            if (!Number.isInteger(binding?.sessionGeneration) || binding.sessionGeneration < 1) throw new Error('Load the current session generation')
            const intent = firstIntent?.session === sid && firstIntent.edit === scopeEdit ? firstIntent : null
            setScope(binding.selection); bindingVersion.value = binding.bindingVersion; sessionGeneration.value = binding.sessionGeneration
            scopeConfirmed.value = confirmed && (previousGeneration == null || previousGeneration === binding.sessionGeneration) && sameScopeSelection(selected, binding.selection)
            if (intent) intent.edit = scopeEdit
            return binding
        } catch (error) {
            if (current(version) && read === scopeRead && edit === scopeEdit) {
                if (error?.response?.status === 409) bindingVersion.value = null
                scopeError.value = error?.response?.data?.message || error.message
            }
            throw error
        }
    }
    let owner = agentOwnerId(), generation = 0, readVersion = 0, writeVersion = 0

    function select(sid) {
        const nextOwner = agentOwnerId()
        const ownerChanged = owner !== nextOwner
        if (ownerChanged || sessionId.value !== sid) {
            const intent = firstIntent && firstIntent.owner === nextOwner && firstIntent.session == null && firstIntent.edit === scopeEdit ? firstIntent : null
            ++generation
            owner = nextOwner
            sessionId.value = sid
            attachments.value = []
            tasks.value = []
            if (ownerChanged || handoffNotice.value?.sid !== sid) handoffNotice.value = null
            if (ownerChanged) chatSyncRecords.value = {}
            ++scopeRead; invalidateScope(); scopeSelection.value = emptyScope(); sessionGeneration.value = null; scopeHistoryMode.value = 'all'
            if (ownerChanged) {
                ++candidateGeneration; ++candidateRead
                scopeCandidates.value = emptyCandidates(); scopeCandidateCache.value = {}
            }
            scopeResources.value = { contacts: [], groups: [] }; scopeError.value = ''; scopeLoading.value = false
            firstIntent = intent
            if (intent) { intent.session = sid; intent.edit = scopeEdit }
        }
    }
    const current = version => version === generation && owner === agentOwnerId()

    async function load(sid) {
        select(sid || null)
        if (!sid) return
        const version = generation, read = ++readVersion
        for (;;) {
            const writes = writeVersion
            const data = agentData(await agentAPI.listAttachments(sid))
            if (!current(version) || read !== readVersion) return
            const files = items(data, 'attachments')
            // The combined workspace endpoint needs only one read. A split list uses the owned task endpoint.
            const savedTasks = Array.isArray(data?.tasks) ? data.tasks : items(agentData(await agentAPI.listTasks(sid)), 'tasks')
            if (!current(version) || read !== readVersion) return
            // A write committed while this list was in flight: the list predates it. Read again
            // rather than drop the list (losing what was there before) or apply it (losing the write).
            if (writes !== writeVersion) continue
            attachments.value = files
            tasks.value = savedTasks
            return { attachments: files, tasks: savedTasks }
        }
    }

    async function operation(sid, request, commit) {
        if (!sid) throw new Error('A session is required')
        if (owner !== agentOwnerId() || !sessionId.value) select(sid)
        if (sessionId.value !== sid) throw new Error('The workspace has changed')
        const version = generation
        const data = agentData(await request())
        if (!current(version)) throw new Error('The workspace has changed')
        if (commit) { commit(data); ++writeVersion }
        return data
    }
    const saveFile = data => upsert(attachments.value, data)
    const upload = (sid, file) => operation(sid, () => agentAPI.uploadAttachment(sid, file), saveFile)
    const removeAttachment = (sid, id) => operation(sid, () => agentAPI.removeAttachment(sid, id), () => {
        attachments.value = attachments.value.filter(item => item.id !== id)
    })
    const previewPatch = (sid, id, baseId) => operation(sid, () => agentAPI.previewPatch(sid, id, baseId))
    const applyPatch = (sid, id, preview) => operation(sid, () => {
        if (!preview?.baseAttachmentId || !preview.baseHash || !preview.patchHash) throw new Error('A patch preview is required')
        return agentAPI.applyPatch(sid, id, preview)
    }, saveFile)
    const setHandoffNotice = notice => { handoffNotice.value = notice || null }
    const clearHandoffNotice = () => { handoffNotice.value = null }
    const syncKeyFor = (ownerId, sourceKey) => ownerId && sourceKey ? `${ownerId}:${sourceKey}` : null
    const getChatSyncRecord = sourceKey => {
        const key = syncKeyFor(agentOwnerId(), sourceKey)
        return key ? chatSyncRecords.value[key] || null : null
    }
    const setChatSyncRecord = (sourceKey, record) => {
        const key = syncKeyFor(agentOwnerId(), sourceKey)
        if (!key) return
        if (!record) { delete chatSyncRecords.value[key]; return }
        chatSyncRecords.value[key] = record
    }
    const clearChatSyncRecordsForSession = sid => {
        if (!sid) return
        const activeOwner = agentOwnerId()
        if (!activeOwner) return
        for (const [key, rec] of Object.entries(chatSyncRecords.value)) {
            if (key.startsWith(`${activeOwner}:`) && rec?.sid === sid) {
                delete chatSyncRecords.value[key]
            }
        }
    }
    const syncSessionTasks = (sid, nextTasks) => {
        if (!sid || !Array.isArray(nextTasks)) return
        if (sessionId.value === sid && owner === agentOwnerId()) {
            tasks.value = nextTasks.map(item => ({ ...item }))
        }
        const activeOwner = agentOwnerId()
        if (!activeOwner) return
        for (const [key, rec] of Object.entries(chatSyncRecords.value)) {
            if (!key.startsWith(`${activeOwner}:`) || rec?.sid !== sid) continue
            const scoped = rec.sourceKey ? nextTasks.filter(item => item.sourceKey === rec.sourceKey) : nextTasks
            chatSyncRecords.value[key] = { ...rec, tasks: scoped.map(item => ({ ...item })) }
        }
    }
    async function refreshTasks(sid) {
        if (!sid) throw new Error('A session is required')
        if (owner !== agentOwnerId() || sessionId.value !== sid) throw new Error('The workspace has changed')
        const version = generation
        const fresh = items(agentData(await agentAPI.listTasks(sid)), 'tasks')
        if (!current(version) || sessionId.value !== sid) throw new Error('The workspace has changed')
        syncSessionTasks(sid, fresh)
        ++writeVersion
        return fresh
    }
    const createTasks = (sid, id) => operation(sid, () => agentAPI.createTasks(sid, id), data => {
        for (const task of items(data, 'tasks')) upsert(tasks.value, task)
    })
    const createTasksFromItems = (sid, payload) => operation(sid, () => agentAPI.createTasksFromItems(sid, payload), data => {
        for (const task of items(data, 'tasks')) upsert(tasks.value, task)
    })
    // UI unmount is not completion of a PATCH. Keep its single-flight identity in
    // this existing workspace until it settles, including a same-sid reopen.
    const taskUpdateLocks = new Map(), pendingTaskUpdates = ref(new Set())
    const taskUpdateKey = (sid, id, actor = owner) => JSON.stringify([String(actor ?? ''), String(sid ?? ''), String(id)])
    const isTaskUpdatePending = (sid, id) => pendingTaskUpdates.value.has(taskUpdateKey(sid, id))
    function claimTaskUpdate(sid, id, lock, actor = owner) {
        const key = taskUpdateKey(sid, id, actor)
        if (!sid || String(actor) !== String(agentOwnerId()) || taskUpdateLocks.has(key)) return false
        taskUpdateLocks.set(key, lock); pendingTaskUpdates.value.add(key); return true
    }
    function releaseTaskUpdate(sid, id, lock, actor = owner) {
        const key = taskUpdateKey(sid, id, actor)
        if (taskUpdateLocks.get(key) !== lock) return
        taskUpdateLocks.delete(key); pendingTaskUpdates.value.delete(key)
    }
    const updateTask = (sid, id, patchOrStatus) => operation(sid, () => agentAPI.updateTask(sid, id, patchOrStatus), data => {
        upsert(tasks.value, data)
        syncSessionTasks(sid, tasks.value)
    })
    const saveArtifact = (sid, id) => operation(sid, () => agentAPI.saveArtifact(sid, id), saveFile)

    const auth = useUserStore()
    watch(() => [auth.currentUser?.id, auth.token], () => { taskUpdateLocks.clear(); pendingTaskUpdates.value = new Set(); ++generation; ++candidateGeneration; ++candidateRead; owner = agentOwnerId(); handoffNotice.value = null; chatSyncRecords.value = {}; ++scopeRead; invalidateScope(); scopeSelection.value = emptyScope(); scopeResources.value = { contacts: [], groups: [] }; scopeCandidates.value = emptyCandidates(); scopeCandidateCache.value = {}; scopeHistoryMode.value = 'all'; sessionGeneration.value = null; scopeError.value = ''; scopeLoading.value = false }, { flush: 'sync' })
    // Independent user-level branch. Session selection never resets MCP state.
    const mcp = ref({ owner: agentOwnerId(), servers: [], catalogs: {}, error: null, loading: false })
    let mcpGeneration = 0, mcpReadVersion = 0, mcpWriteVersion = 0
    const mcpRequests = new Map()
    const mcpError = code => Object.assign(new Error('MCP management request failed'), { code })
    function syncMcpOwner() {
        const next = agentOwnerId()
        if (mcp.value.owner !== next) {
            ++mcpGeneration; ++mcpReadVersion; ++mcpWriteVersion; mcpRequests.clear()
            mcp.value = { owner: next, servers: [], catalogs: {}, error: null, loading: false }
        }
        return next
    }
    function mcpTicket(key) {
        if (!syncMcpOwner()) throw mcpError('MCP_SIGN_IN')
        const serial = (mcpRequests.get(key) || 0) + 1
        mcpRequests.set(key, serial)
        return { owner: mcp.value.owner, generation: mcpGeneration, writes: mcpWriteVersion, key, serial }
    }
    function mcpCurrent(ticket) {
        syncMcpOwner()
        return ticket.owner === mcp.value.owner && ticket.generation === mcpGeneration && mcpRequests.get(ticket.key) === ticket.serial
    }
    function safeMcpFailure(error, ticket) {
        // Never retain a raw backend error/message/payload (may include credentials).
        const code = error?.response?.data?.code === 'MCP_CREDENTIAL_REQUIRED' ? 'MCP_CREDENTIAL_REQUIRED'
            : error?.response?.status === 409 || /CONFLICT|VERSION/.test(error?.code || error?.response?.data?.code || '')
            ? 'MCP_CONFLICT' : error?.code === 'MCP_STALE' ? 'MCP_STALE' : error?.code === 'MCP_PROBE_FAILED' ? 'MCP_PROBE_FAILED' : 'MCP_UNAVAILABLE'
        if (mcpCurrent(ticket)) mcp.value.error = code
        return mcpError(code)
    }
    function mcpServer(id) { return mcp.value.servers.find(server => server.serverId === id) }
    function publicMcpServer(data) {
        if (!data?.serverId || String(data.ownerUserId) !== mcp.value.owner || !Number.isInteger(data.configVersion) || data.configVersion < 1) throw mcpError('MCP_INVALID')
        // Allowlist public fields; secrets never enter reactive state.
        const keys = ['serverId', 'ownerUserId', 'namespace', 'displayName', 'transport', 'url', 'enabled', 'configVersion', 'authorizationVersion', 'catalogVersion', 'timeoutSec', 'resultMaxChars', 'allowedTools', 'credentialConfigured', 'credentialKind', 'credentialHeaderName', 'registrationState', 'createdAt', 'updatedAt']
        const server = Object.fromEntries(keys.map(key => [key, data[key]]))
        server.allowedTools = Array.isArray(data.allowedTools) ? [...data.allowedTools] : []
        server.registrationState = data.registrationState === 'registered' ? 'registered' : 'pending'
        server.status = publicMcpStatus(data.status, data.configVersion)
        return server
    }
    function publicMcpStatus(status, configVersion) {
        const valid = status?.configVersion === configVersion
        const state = valid && ['unknown', 'connected', 'error'].includes(status.state) ? status.state : 'unknown'
        // A timestamp must be real ISO evidence, not just a truthy value.
        const at = valid && typeof status.checkedAt === 'string' && /(?:Z|[+-]\d{2}:\d{2})$/.test(status.checkedAt) && Number.isFinite(Date.parse(status.checkedAt)) ? status.checkedAt : null
        const verified = state === 'unknown' || at !== null
        return { state: verified ? state : 'unknown', configVersion, checkedAt: verified ? at : null,
            latencyMs: valid && Number.isSafeInteger(status.latencyMs) && status.latencyMs >= 0 ? status.latencyMs : null,
            error: state === 'error' && verified ? { code: 'MCP_PROBE_FAILED' } : null }
    }
    function commitMcpServer(data) {
        const server = publicMcpServer(data), old = mcpServer(server.serverId)
        if (old && old.configVersion > server.configVersion) throw mcpError('MCP_STALE')
        const index = mcp.value.servers.findIndex(item => item.serverId === server.serverId)
        if (index < 0) mcp.value.servers.push(server)
        else mcp.value.servers[index] = server
        if (!old || old.configVersion !== server.configVersion || old.catalogVersion !== server.catalogVersion) delete mcp.value.catalogs[server.serverId]
        ++mcpWriteVersion
        return server
    }
    async function loadMcpServers() {
        const ticket = mcpTicket('list'), read = ++mcpReadVersion
        mcp.value.loading = true; mcp.value.error = null
        try {
            for (;;) {
                const writes = mcpWriteVersion
                const data = agentData(await agentAPI.listMcpServers())
                if (!mcpCurrent(ticket) || read !== mcpReadVersion) return
                if (writes !== mcpWriteVersion) continue
                const servers = items(data, 'servers').map(publicMcpServer)
                if (servers.some(server => (mcpServer(server.serverId)?.configVersion || 0) > server.configVersion)) throw mcpError('MCP_STALE')
                mcp.value.servers = servers
                for (const id of Object.keys(mcp.value.catalogs)) {
                    const server = mcpServer(id), catalog = mcp.value.catalogs[id]
                    if (!server || server.configVersion !== catalog.configVersion || server.catalogVersion !== catalog.catalogVersion) delete mcp.value.catalogs[id]
                }
                return servers
            }
        } catch (error) { throw safeMcpFailure(error, ticket) }
        finally { if (mcpCurrent(ticket) && read === mcpReadVersion) mcp.value.loading = false }
    }
    async function mcpOperation(id, version, request, commit) {
        const ticket = mcpTicket(id || 'create')
        if (id && mcpServer(id)?.configVersion !== version) throw mcpError('MCP_CONFLICT')
        mcp.value.error = null
        try {
            const data = agentData(await request())
            if (!mcpCurrent(ticket) || (id && mcpServer(id)?.configVersion !== version)) throw mcpError('MCP_STALE')
            return commit(data)
        } catch (error) { throw safeMcpFailure(error, ticket) }
    }
    const createMcpServer = payload => mcpOperation(null, null, () => agentAPI.createMcpServer(payload), commitMcpServer)
    const patchMcpServer = (id, version, payload) => mcpOperation(id, version,
        () => agentAPI.patchMcpServer(id, { ...payload, expectedConfigVersion: version }), commitMcpServer)
    const deleteMcpServer = (id, version) => mcpOperation(id, version, () => agentAPI.deleteMcpServer(id, version), data => {
        if (data?.deleted !== true || data.serverId !== id || data.configVersion !== version + 1) throw mcpError('MCP_INVALID')
        mcp.value.servers = mcp.value.servers.filter(server => server.serverId !== id)
        delete mcp.value.catalogs[id]; ++mcpWriteVersion
        return data
    })
    function commitMcpCatalog(id, version, data) {
        if (data?.serverId !== id || data.configVersion !== version || !Array.isArray(data.tools)) throw mcpError('MCP_INVALID')
        const tools = data.tools.map(tool => {
            if (tool.serverId !== id || !tool.toolId || !tool.inputSchema || typeof tool.inputSchema !== 'object' || Array.isArray(tool.inputSchema)) throw mcpError('MCP_INVALID')
            return Object.fromEntries(['toolId', 'serverId', 'name', 'remoteName', 'description', 'inputSchema', 'risk', 'readOnlyHint', 'timeoutSec', 'resultMaxChars'].map(key => [key, tool[key]]))
        })
        mcp.value.catalogs[id] = { serverId: id, configVersion: version, catalogVersion: data.catalogVersion, tools }
        mcpServer(id).catalogVersion = data.catalogVersion
        ++mcpWriteVersion
        return mcp.value.catalogs[id]
    }
    const loadMcpTools = (id, version) => mcpOperation(id, version, () => agentAPI.mcpServerTools(id), data => commitMcpCatalog(id, version, data))
    const loadMcpStatus = (id, version) => mcpOperation(id, version, () => agentAPI.mcpServerStatus(id), data => {
        if (data?.serverId !== id || data.configVersion !== version) throw mcpError('MCP_INVALID')
        const server = mcpServer(id)
        server.status = publicMcpStatus(data.status, version)
        server.registrationState = data.registrationState === 'registered' ? 'registered' : 'pending'
        ++mcpWriteVersion
        return data
    })
    function probeMcpServer(id, version, refresh = false) {
        return mcpOperation(id, version, () => refresh ? agentAPI.refreshMcpServerTools(id, version) : agentAPI.testMcpServer(id, version), data => {
            if (data?.serverId !== id || data.configVersion !== version) throw mcpError('MCP_INVALID')
            // Validate catalog before changing the previous probe. No synthetic tools.
            if (Array.isArray(data.tools)) commitMcpCatalog(id, version, data)
            mcpServer(id).status = publicMcpStatus(data.status, version)
            ++mcpWriteVersion
            if (data.ok !== true || mcpServer(id).status.state !== 'connected') {
                mcp.value.error = 'MCP_PROBE_FAILED'
                throw mcpError('MCP_PROBE_FAILED')
            }
            return { serverId: id, configVersion: version, ok: true, status: mcpServer(id).status, ...mcp.value.catalogs[id] }
        })
    }

    return { mcp, syncMcpOwner, loadMcpServers, createMcpServer, patchMcpServer, deleteMcpServer, loadMcpTools, loadMcpStatus, probeMcpServer,
        scopeTicket, scopeCurrent, captureFirstScope, restoreFirstScope, scopeSelection, scopeConfirmed, bindingVersion, sessionGeneration, scopeResources, scopeCandidates, scopeCandidateCache, scopeHistoryMode, setScopeHistoryMode, loadScopeCandidates, scopeError, scopeLoading, select, setScope, confirmScope, takeScope, loadScope, saveScope, saveScopeSelection, invalidateScope, sessionId, attachments, tasks, handoffNotice, setHandoffNotice, clearHandoffNotice, getChatSyncRecord, setChatSyncRecord, clearChatSyncRecordsForSession, syncSessionTasks, refreshTasks, load, upload, removeAttachment, previewPatch, applyPatch, createTasks, createTasksFromItems, updateTask, saveArtifact, pendingTaskUpdates, isTaskUpdatePending, claimTaskUpdate, releaseTaskUpdate }
})
