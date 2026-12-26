import test, { after } from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createHash } from 'node:crypto'
import { createRealFrontendHarness, installBrowserGlobals, installMemoryDexieFixture } from './support/realFrontendHarness.mjs'

// SOURCE_ONLY / NOT RUN. Actual API + Pinia chat/message/user/contact + WS + CORE1 sync/cache.
// Only HTTP, rendered-node geometry and the existing memory-Dexie boundary are synthetic.
// This file has NOT been loaded, compiled or executed in the CORE2 source window.
installBrowserGlobals()
await installMemoryDexieFixture()
const harness = await createRealFrontendHarness()
const { default: axios } = await harness.loadPackage('axios')
const createdClients = []
// Observe the ORIGINAL factories only to attach fake HTTP adapters to their real instances; no production test hook/new client.
const modules = await (async () => {
  const create = axios.create
  axios.create = function (...args) { const client = create.apply(axios, args); createdClients.push(client); return client }
  try {
    return {
      user: await harness.load('@/stores/user.js'), chat: await harness.load('@/stores/chat.js'), message: await harness.load('@/stores/message.js'),
      contact: await harness.load('@/stores/contact.js'), api: await harness.load('@/services/api.js'), sync: await harness.load('@/services/syncService.js'),
      offline: await harness.load('@/services/offlineStore.js'), db: await harness.load('@/services/db.js'), ws: await harness.load('@/services/websocket.js'),
      agent: await harness.load('@/services/agentApi.js'), helpers: await harness.load('@/components/chat/chatAi.mjs')
    }
  } finally { axios.create = create }
})()
const { useUserStore } = modules.user, { useChatStore } = modules.chat, { useMessageStore } = modules.message, { useContactStore } = modules.contact
const { default: apiClient, chatAPI, messageAPI } = modules.api, { default: syncService } = modules.sync, { default: offlineStore } = modules.offline
const { getCacheDatabase, setCacheOwner } = modules.db, { WebSocketService } = modules.ws
const { agentAPI, agentData, agentOwnerId, streamAgentChat } = modules.agent
const vue = await harness.loadPackage('vue'), { sameAccountSession } = await harness.load('@/router/navigation.js')
after(() => harness.close())

const AGENT = { type: 'AGENT', id: 'source-read-agent' }
const USER = { type: 'USER', id: '42' }
const deferred = () => { let resolve; const promise = new Promise(done => { resolve = done }); return { promise, resolve } }
function gate() {
  const entered = deferred(), release = deferred()
  return { entered: entered.promise, release: release.resolve,
    wait(signal) {
      entered.resolve()
      return new Promise((resolve, reject) => {
        const abort = () => { cleanup(); reject(Object.assign(new Error('Synthetic HTTP cancelled'), { code: 'ERR_CANCELED' })) }
        const cleanup = () => signal?.removeEventListener('abort', abort)
        if (signal?.aborted) return abort()
        signal?.addEventListener('abort', abort, { once: true })
        release.promise.then(value => { cleanup(); resolve(value) }, reject)
      })
    }
  }
}
function readState(count = 2, revision = 10, { userId = 42, throughId = 101, prefix = 0, latestId = 201, latestSequence = 2 } = {}) {
  return { chatId: 7, reader: { type: 'USER', id: userId }, userId, proof: 'PROVEN', readWatermark: prefix,
    readThrough: prefix ? { messageId: throughId, sequenceNumber: prefix } : null,
    latest: { messageId: latestId, sequenceNumber: latestSequence }, unreadCount: count, knownUnreadCount: count,
    unknownMessageCount: 0, storedUnreadCount: count, revision, issues: [] }
}
const unknownState = revision => ({ ...readState(2, revision), proof: 'UNPROVABLE', readWatermark: null, readThrough: null,
  unreadCount: null, knownUnreadCount: 1, unknownMessageCount: 1, storedUnreadCount: 2, issues: ['MISSING_READ_STATUS'] })
const dto = (id, sequenceNumber, revision = 5, author = AGENT) => ({ id, chatId: 7, author: { ...author },
  senderId: author.type === 'USER' ? Number(author.id) : null, sequenceNumber, revision, clientMsgId: `source-${id}`,
  content: `retained-${id}`, messageType: 'TEXT', createdAt: '2026-12-18T13:34:00', canEdit: false, canRecall: false,
  isRead: author.type === 'USER' && author.id === '42', readCount: 0 })
function delta(messages = [], { upper = 10, hasMore = false, unread = 2 } = {}) {
  const last = messages.at(-1)
  return { messages, chats: [{ id: 7, type: 'GROUP', unreadCount: unread, members: [{ id: 42 }, { id: 8 }, { id: 9 }] }],
    contacts: [], upperRevision: upper, nextRevision: hasMore ? last.revision : upper,
    nextId: hasMore ? last.id : 0, revision: hasMore ? null : upper, hasMore, cursorReliable: true,
    authoritativeChatIds: [7], bootstrapChatIds: [], removedChatIds: [] }
}
function readEvent(userId = 42, revision = 20, extra = {}) {
  return { type: 'MESSAGE_READ', payload: { chatId: 7, userId, reader: { type: 'USER', id: userId },
    messageId: 101, readMode: 'SINGLE_MESSAGE', boundary: { messageId: 101, sequenceNumber: 1 },
    state: readState(1, revision, { userId, prefix: 1 }), unreadCount: 1, revision, ...extra } }
}

async function fixture(t, { boundaryAuthor = AGENT } = {}) {
  harness.resetPinia()
  localStorage.clear()
  const userStore = useUserStore(), token = 'source-owned-core2-token'
  localStorage.setItem('user', '{"id":42}'); localStorage.setItem('token', token)
  userStore.currentUser = { id: 42 }; userStore.token = token
  const db = getCacheDatabase()
  await db.transaction('rw', db.messages, db.chats, db.contacts, db.pendingMessages, db.syncMeta, async () => {
    for (const table of [db.messages, db.chats, db.contacts, db.pendingMessages, db.syncMeta]) await table.clear()
  })
  // Reuse the original memory-Dexie harness; add only its nested/abort boundary, not a sync/read algorithm.
  const originalTransaction = db.transaction.bind(db)
  let scoped
  t.mock.method(db, 'transaction', function (mode, ...args) {
    const callback = args.pop()
    if (scoped) return Promise.resolve().then(() => callback(scoped))
    return originalTransaction(mode, ...args, async () => {
      const tx = { active: true, aborted: false, abort() { this.aborted = true } }; scoped = tx
      try { const result = await callback(tx); if (tx.aborted) throw new Error('Synthetic transaction aborted'); return result }
      finally { tx.active = false; scoped = null }
    })
  })
  const chatStore = useChatStore(), messageStore = useMessageStore(), contactStore = useContactStore()
  chatStore.chats.push({ id: 7, type: 'GROUP', unreadCount: 2, members: [{ id: 42 }, { id: 8 }, { id: 9 }] })
  const rows = [dto(101, 1, 5, boundaryAuthor), dto(201, 2, 5, { type: 'USER', id: '9' })]
  await offlineStore.saveMessages(rows)
  await offlineStore.saveChat({ ...chatStore.chats[0], _socialOwner: 42 })
  await db.syncMeta.put({ key: 'revision', timestamp: '5' })
  for (const author of [USER, { type: 'AGENT', id: '42' }]) await db.pendingMessages.add({ ownerId: '42', chatId: 7,
    author, clientMsgId: 'unrelated-pending', status: 'pending', content: 'not published' })
  messageStore.setMessages(7, rows)
  const f = { userStore, chatStore, messageStore, contactStore, db, token, requests: [], order: [], published: [],
    visible: false, visibleIds: [101], gates: {}, didPut: false, before: readState(), after: readState(1, 11, { prefix: 1 }),
    readOverride: null, deltas: [], readCalls: 0, deltaCalls: 0, failure: null, navigations: [] }
  const rect = { top: 0, bottom: 400, left: 0, right: 600 }
  const list = { isConnected: true, getBoundingClientRect: () => rect,
    querySelectorAll: () => f.visibleIds.map((id, index) => ({ isConnected: true, dataset: { messageId: String(id) },
      getBoundingClientRect: () => ({ ...rect, top: index * 40, bottom: (index + 1) * 40 }) })) }
  t.mock.method(document, 'querySelectorAll', selector => selector === '.message-list' && f.visible ? [list] : [])
  const oldVisibility = document.visibilityState
  document.visibilityState = 'visible'
  t.after(() => { document.visibilityState = oldVisibility })
  const oldReplace = Object.getOwnPropertyDescriptor(window.location, 'replace')
  Object.defineProperty(window.location, 'replace', { configurable: true, value: value => f.navigations.push(value) })
  t.after(() => { if (oldReplace) Object.defineProperty(window.location, 'replace', oldReplace); else delete window.location.replace })
  const originalAdapter = apiClient.defaults.adapter
  t.after(() => { apiClient.defaults.adapter = originalAdapter })
  apiClient.defaults.adapter = async config => {
    const sentBearer = config.headers.get?.('Authorization') ?? config.headers.Authorization
    const request = { method: config.method, url: config.url, params: { ...config.params }, sentBearer, signal: config.signal }
    f.requests.push(request)
    assert.equal(sentBearer, `Bearer ${token}`, 'the real API dispatch keeps the captured token')
    assert.equal(config.headers.get?.('X-Nexus-Message-Protocol') ?? config.headers['X-Nexus-Message-Protocol'], 'typed-author-v1')
    const stage = config.url === '/sync/delta' ? 'delta' : config.url === '/messages/chat/7/read-state' ? 'state'
      : config.url === '/messages/chat/7/read' && config.method === 'put' ? 'put' : 'delivered'
    assert.ok(stage !== 'delivered' || /^\/messages\/\d+\/delivered$/.test(config.url), 'no agent/model/message publish route')
    try {
      if (f.gates[stage]) await f.gates[stage].wait(config.signal)
      if (f.failure?.stage === stage && (f.failure.ordinal == null ||
          f.requests.filter(request => request.url === config.url).length === f.failure.ordinal)) throw Object.assign(new Error('Synthetic HTTP refusal'), {
        config, response: { status: f.failure.status, data: { code: 'READ_STATE_UNPROVABLE' } } })
      let data
      if (stage === 'delta') { ++f.deltaCalls; data = f.deltas.shift() ?? delta(); f.order.push('delta-response') }
      if (stage === 'state') { ++f.readCalls; data = f.readOverride ?? (f.didPut ? f.after : f.before); f.order.push('owned-state') }
      if (stage === 'put') { f.didPut = true; f.order.push('bounded-put') }
      if (stage === 'delivered') f.order.push('original-delivered-receipt')
      return { config, status: stage === 'put' ? 204 : 200, statusText: 'Synthetic', headers: {}, data: structuredClone(data) }
    } catch (error) { if (!error.config) error.config = config; throw error }
  }
  const service = new WebSocketService()
  service.client = { publish: frame => f.published.push(frame), deactivate() {} }
  service.connected = true; service.currentUserId = 42
  service.readSession = Object.freeze({ ...userStore.captureSession() }); service.readController = new AbortController()
  f.service = service
  f.stores = { userStore, chatStore, messageStore, contactStore }
  f.assertNoPublication = () => {
    assert.deepEqual(f.published, [])
    assert.equal(f.requests.some(request => request.url === '/messages' || /\/agent\/|\/providers\/|\/chat\/completions/.test(request.url)), false)
  }
  return f
}

// D READ SOURCE_ONLY / NOT RUN: ACTUAL helper/SFC/Agent API with original Pinia/CORE1/CORE2/memory-Dexie/scoped-geometry harness.
async function readSummaryUiFixture(t, { activeProviderId = 42 } = {}) {
  const f = await fixture(t), sid = 'as_core_read_owned', runId = 'run_core_read_fixed_001'
  f.chatStore.activeChat = f.chatStore.chats[0]; f.visible = true // Test target/geometry boundary, not setActiveChat's separate visible-read action.
  const refs = f.messageStore.getMessages(7).map(row => ({ messageId: row.id, sequenceNumber: row.sequenceNumber, revision: row.revision, createdAt: row.createdAt }))
  const selection = { targets: [{ type: 'group', id: 7 }], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } }
  const binding = { bindingVersion: 1, sessionGeneration: 1, selection }, hash = text => createHash('sha256').update(text, 'utf8').digest('hex')
  const scope = { schemaVersion: 1, grantId: 'deadbeef-0000-4000-8000-000000000042', actorUserId: 42, sessionId: sid, runId,
    bindingVersion: 1, authorizationVersion: 2, sessionGeneration: 1, chatIds: [7], contactUserIds: [], timeRange: selection.timeRange,
    scopeKey: hash(`v1|42|${sid}|1|7||*|*`) }
  const metadata = () => ({ schemaVersion: 1, actorUserId: 42, sessionId: sid, runId, chatId: 7, scopeKey: scope.scopeKey,
    bindingVersion: 1, authorizationVersion: 2, sessionGeneration: 1, anchor: refs[0], through: refs.at(-1), capturedAt: '2026-12-18T13:34:00.123456Z',
    origin: 'READ_WATERMARK', readCursor: { reader: { type: 'USER', id: '42' }, readWatermark: 0, readThrough: null, revision: 10, grantId: scope.grantId }, references: refs })
  f.agentRequests = []; f.modelRequests = []; f.sourceEvents = []; f.jumps = []; f.agentFlags = {}; let runReads = 0
  const modelPosted = deferred(), agentClients = createdClients.filter(client => client !== apiClient)
  assert.ok(agentClients.length, 'attach fake HTTP only to ORIGINAL real Axios factory instances, not a copied API')
  for (const client of agentClients) {
    const adapter = client.defaults.adapter
    t.after(() => { client.defaults.adapter = adapter })
    client.defaults.adapter = async config => {
      const body = typeof config.data === 'string' ? JSON.parse(config.data) : config.data
      const request = { method: config.method, url: config.url, body, signal: config.signal, bearer: config.headers.get('Authorization') }
      f.agentRequests.push(request); assert.equal(request.bearer, `Bearer ${f.token}`)
      const isRun = config.url.endsWith('/runs')
      if (isRun) { ++runReads; if (f.agentFlags.holdRunRead === runReads) await f.agentFlags.runGate.wait(config.signal) }
      let data
      if (config.url === `/agent/sessions/${sid}`) data = { sessionId: sid, title: 'Synthetic owned read session', boundChatId: 7, scope: binding }
      else if (config.url.endsWith('/scope') && config.method === 'get') data = binding
      else if (config.url === '/agent/providers') data = [{ id: 42, purpose: 'chat', provider: 'synthetic-provider', defaultModel: 'synthetic-model',
        displayName: 'Synthetic owned model', hasApiKey: true, keyOptional: false, default: true, status: 'unknown', revision: 'synthetic-provider-revision' }]
      else if (config.url.endsWith('/summary-scope') && config.method === 'post') {
        assert.deepEqual(body, { chatId: 7, expectedBindingVersion: 1, consent: 'CONFIRM_CURRENT_READ_SCOPE' })
        data = { runId, scope, binding }; f.agentFlags.mutateConsent?.(data)
      } else if (isRun) {
        const answer = 'Synthetic private completed READ [M101] [M201].'
        const run = { runId, sessionId: sid, operationType: 'CHAT_SUMMARY', summarySource: 'READ_WATERMARK', expectedBindingVersion: 1,
          status: 'done', finishReason: 'stop', scopeState: 'available', scopeSelection: null, scope, error: null, diagnostics: [], model: 'synthetic-model',
          providerRef: { providerId: 42 }, options: { collaborationEnabled: false, webSearchEnabled: false }, attachmentRefs: [], answer, summaryContext: metadata(),
          toolCalls: [{ toolName: 'get_messages_from_anchor', status: 'SUCCESS', callId: 'core-read-range', args: { chat_id: 7, anchor_message_id: 101, through_message_id: 201 },
            result: { schemaVersion: 1, chatId: 7, scopeKey: scope.scopeKey, anchor: refs[0], through: refs.at(-1), references: refs, messageCount: 2, complete: true,
              payloadHash: hash('synthetic actual bounded Java messages payload') } }], sources: refs.map(ref => ({ id: `M${ref.messageId}`, kind: 'message', chatId: 7, ...ref })),
          artifacts: [{ id: `summary-${runId}`, runId, kind: 'file', language: 'markdown', name: 'synthetic-read.md', content: answer,
            sizeBytes: Buffer.byteLength(answer, 'utf8'), sha256: hash(answer), callIds: ['core-read-range'], sourceIds: ['M101', 'M201'] }] }
        f.agentFlags.mutateRun?.(run, runReads); data = { runs: [run] }
      } else assert.fail(`No extra model/message/Scope-write route: ${config.method} ${config.url}`)
      return { config, status: 200, statusText: 'Synthetic', headers: {}, data: { code: 'OK', data: structuredClone(data) } }
    }
  }
  let wireController, cancelled = false
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    assert.match(String(url), new RegExp(`/agent/sessions/${sid}/chat/stream$`)); assert.equal(options.method, 'POST')
    assert.equal(options.headers.Authorization, `Bearer ${f.token}`); const body = JSON.parse(options.body)
    assert.deepEqual(body, { operationType: 'CHAT_SUMMARY', summarySource: 'READ_WATERMARK', chatContext: { chatId: 7 }, runId,
      expectedBindingVersion: 1, providerId: 42, options: { visibility: 'PRIVATE_ONLY', collaborationEnabled: false, webSearchEnabled: false } })
    f.modelRequests.push({ body, signal: options.signal }); modelPosted.resolve()
    return new Response(new ReadableStream({ start(controller) { wireController = controller }, cancel() { cancelled = true } }), { headers: { 'Content-Type': 'text/event-stream' } })
  })
  const source = await readFile(new URL('../components/chat/ChatAiActions.vue', import.meta.url), 'utf8')
  const middle = await readFile(new URL('../components/layout/MiddlePanel.vue', import.meta.url), 'utf8')
  const readCore = source.slice(source.indexOf('// D READ:'), source.indexOf('const textLabels ='))
  const reset = source.slice(source.indexOf('const resetPanel = () =>'), source.indexOf('const newReplyClientMsgId = () =>'))
  const life = source.slice(source.indexOf('watch(\n  ['), source.indexOf('const captureGuard = (seq)'))
  const guard = source.slice(source.indexOf('const captureGuard = (seq)'), source.indexOf('// B2 local snapshots'))
  const parentRead = middle.slice(middle.indexOf('// D UI: only owned CORE2 results.'), middle.indexOf('const cancelHiddenReads'))
  const parentJump = middle.slice(middle.indexOf('const handleSummarySource ='), middle.indexOf('const handleAgentDraft ='))
  assert.ok(readCore.startsWith('// D READ:') && parentRead.includes('syncChatReadState') && parentJump.includes('verifySummarySourceNavigation'))
  const state = Object.fromEntries(['open', 'mode', 'busy', 'syncing', 'status', 'result', 'errorKey', 'summaryAnchorId', 'summaryRequest', 'summaryRun',
    'summaryError', 'summaryContext', 'summaryWorking', 'summaryMetadataInvalid', 'summaryObservedReferences', 'summaryReadState', 'unreadSummary', 'readScopeDialog',
    'syncState', 'syncErrorStep', 'replyTargetMessageId', 'replyPublishState', 'agentRequest', 'agentDraft', 'agentConfirmation', 'agentStatus', 'agentError', 'taskBusyIds'].map(key => [key, vue.ref(null)]))
  const workspace = vue.reactive({ sessionId: sid, bindingVersion: 1, sessionGeneration: 1, scopeSelection: selection, scopeConfirmed: false })
  const agentStore = vue.reactive({ sessionId: sid, activeProviderId, streaming: false }), route = vue.reactive({ fullPath: '/chat/7' }), navigationGeneration = vue.ref(0)
  const unreadSummaryActive = vue.ref(false), messageLocation = vue.ref(null), currentMessages = vue.computed(() => f.messageStore.getMessages(f.chatStore.activeChat?.id))
  const isImConversation = vue.computed(() => f.chatStore.activeChat?.id === 7), unmount = [], effect = vue.effectScope()
  const messageListRef = vue.ref({ cancelVisibleReady() {}, async scrollToMessage(id) { f.jumps.push(String(id)); return f.visibleIds.some(value => String(value) === String(id)) } })
  const captureMainContext = () => { const account = f.userStore.captureSession(), chatId = f.chatStore.activeChat?.id
    return () => sameAccountSession(account, f.userStore.captureSession()) && chatId === f.chatStore.activeChat?.id }
  let parent
  const props = { get chat() { return f.chatStore.activeChat }, get messages() { return currentMessages.value },
    get ownedReadState() { return parent?.currentOwnedRead.value ?? null }, handoffBusy: false }
  const env = { ...modules.helpers, ...modules.agent, ...vue, props, state, userStore: f.userStore, chatStore: f.chatStore, syncService,
    workspace, agentStore, route, navigationGeneration, unreadSummaryActive, currentMessages, isImConversation, messageLocation, messageListRef,
    captureMainContext, sameAccountSession, summaryGestureContextKey: vue.computed(() => JSON.stringify([f.userStore.captureSession().revision, sid, workspace.bindingVersion])),
    ElMessage: { error() {} }, t: value => value, onBeforeUnmount: callback => unmount.push(callback), emit(name, value) {
      if (name === 'ownedReadState') parent.handleOwnedReadState(value)
      if (name === 'unreadSummaryActive') unreadSummaryActive.value = value
      if (name === 'locateSummarySource') f.sourceEvents.push(value)
      assert.ok(!/Published|prefillInput/.test(name), 'READ never emits USER/C2/AGENT message/prefill actions')
    } }
  effect.run(() => {
    parent = new Function('env', `const { ref, computed, props, userStore, chatStore, syncService, navigationGeneration, unreadSummaryActive, currentMessages,
      isImConversation, messageLocation, messageListRef, captureMainContext, sameAccountSession, summaryGestureContextKey, ElMessage, agentStore, workspace, isValidServerMessageId } = env;
      let panelAlive = true; ${parentRead}\n${parentJump}\nreturn { currentOwnedRead, readStateText, requestReadState, handleOwnedReadState, handleSummarySource, cancelReadUi };`)(env)
    f.actual = new Function('env', `const { props, state, userStore, chatStore, syncService, workspace, agentStore, route, navigationGeneration, watch, onBeforeUnmount,
      agentAPI, agentData, agentOwnerId, streamAgentChat, t, emit, READ_SUMMARY_SOURCE, buildReadSummaryContext, isCurrentReadSummaryContext,
      currentReadSummaryBinding, captureReadSummaryProvider, captureReadSummaryReferences, isCurrentReadSummaryReferences, buildReadSummaryScopeRequest,
      buildReadSummaryRequest, parseReadSummaryContextEvent, parseReadSummaryRun, parseReadSummaryArtifact, currentReadSummaryState, isCurrentReadSummaryState,
      verifyReadSummaryScopeAuthorization, verifyReadSummaryArtifactHash, isAbortError, mapChatAiErrorKey } = env;
      const { open, mode, busy, syncing, status, result, errorKey, summaryAnchorId, summaryRequest, summaryRun, summaryError, summaryContext, summaryWorking,
        summaryMetadataInvalid, summaryObservedReferences, summaryReadState, unreadSummary, readScopeDialog, syncState, syncErrorStep, replyTargetMessageId,
        replyPublishState, agentRequest, agentDraft, agentConfirmation, agentStatus, agentError, taskBusyIds } = state;
      let alive = true, requestSeq = 0, abortController = null, summaryStream = null, agentStream = null, agentExpiryTimer = null;
      const setBusy = value => { busy.value = value }, closeScheduleEditor = () => {};
      ${reset}\n${life}\n${guard}\n${readCore}\nreturn { triggerUnreadSummary, confirmUnreadSummaryScope, cancelUnreadSummary, reloadUnreadSummaryRun, locateUnreadSummarySource, resetPanel };`)(env)
  })
  t.after(() => { f.actual.resetPanel(); parent.cancelReadUi(); effect.stop() })
  f.parent = parent; f.state = state; f.workspace = workspace; f.metadata = metadata; f.modelPosted = modelPosted.promise; f.messageLocation = messageLocation
  f.send = (name, data) => { if (!cancelled) wireController.enqueue(new TextEncoder().encode(`event: ${name}\ndata: ${JSON.stringify(data)}\n\n`)) }
  f.finish = () => { f.send('done', { runId, finishReason: 'stop' }); if (!cancelled) wireController.close() }
  return f
}

test('D READ actual SFC/API/full delta/scoped geometry: one confirm, fixed private stream, owned hash completion and original read-only source jump', async t => {
  const f = await readSummaryUiFixture(t), pending = await f.db.pendingMessages.toArray()
  assert.equal(await f.actual.triggerUnreadSummary(), true); assert.equal(f.state.readScopeDialog.value, true)
  assert.equal(f.agentRequests.some(request => request.method === 'post'), false); assert.deepEqual(f.modelRequests, [])
  assert.equal(f.chatStore.getVisibleReadBoundary(7).messageId, '101'); assert.equal(await f.parent.requestReadState(true), null)
  assert.equal(writes(f).length, 0); assert.match(f.parent.readStateText.value, /PROVEN.*准确未读 2/)
  const running = f.actual.confirmUnreadSummaryScope(); await f.modelPosted
  const observed = new Promise(resolve => { const stop = vue.watch(() => f.state.summaryWorking.value, value => { if (value) { stop(); resolve() } }, { flush: 'sync' }); t.after(stop) })
  const before = f.state.summaryReadState.value
  f.send('summary_context', { runId: f.metadata().runId, summaryContext: f.metadata() }); f.send('delta', { runId: f.metadata().runId, text: 'Synthetic working only' }); await observed
  assert.equal(f.state.summaryReadState.value, before); assert.equal(f.state.result.value, null); assert.notEqual(f.state.status.value, 'ready')
  assert.equal(badge(f), 2); assert.equal(await cacheBadge(f), 2); assert.equal(writes(f).length, 0)
  f.finish(); await running
  assert.equal(f.state.status.value, 'ready'); assert.deepEqual(f.state.summaryRun.value.sources.map(source => source.messageId), ['101', '201'])
  assert.equal(f.agentRequests.filter(request => request.url.endsWith('/summary-scope')).length, 1); assert.equal(f.modelRequests.length, 1)
  await f.actual.locateUnreadSummarySource('101'); assert.equal(await f.parent.handleSummarySource(f.sourceEvents.at(-1)), true)
  assert.deepEqual(f.jumps, ['101']); assert.equal(writes(f).length, 0); assert.equal(badge(f), 2); assert.equal(await cacheBadge(f), 2)
  assert.equal(f.messageStore.getMessages(7).find(row => row.id === 101).author.type, 'AGENT')
  assert.equal(f.messageStore.getMessages(7).find(row => row.id === 201).isRead, false)
  assert.deepEqual(await f.db.pendingMessages.toArray(), pending); assert.equal(f.modelRequests.length, 1)
  assert.equal(f.agentRequests.some(request => /message-confirmation|message-draft|reply-publish|\/messages/.test(request.url)), false); f.assertNoPublication()
})

test('D READ original real-module UNKNOWN/403/409/cancel preserve badge/pending/AGENT and make zero model/consent/read-write', async t => {
  for (const reason of ['cancel', 'unknown', 403, 409]) await t.test(String(reason), async t => {
    const f = await readSummaryUiFixture(t), pending = await f.db.pendingMessages.toArray()
    if (reason === 'unknown') f.readOverride = unknownState(10)
    if ([403, 409].includes(reason)) f.failure = { stage: 'state', status: reason }
    await f.actual.triggerUnreadSummary(); if (reason === 'cancel') f.actual.cancelUnreadSummary()
    assert.equal(await f.actual.confirmUnreadSummaryScope(), null); assert.equal(await f.actual.reloadUnreadSummaryRun(), null)
    assert.deepEqual(f.modelRequests, []); assert.equal(f.agentRequests.some(request => request.method === 'post'), false)
    assert.equal(f.state.result.value, null); assert.equal(writes(f).length, 0); assert.equal(badge(f), 2); assert.equal(await cacheBadge(f), 2)
    assert.deepEqual(await f.db.pendingMessages.toArray(), pending); assert.deepEqual(f.jumps, []); f.assertNoPublication()
  })
})

test('D READ original HTTP late Scope/watermark/ref/account cut drops owned artifact and cannot restore from a binding getter', async t => {
  for (const reason of ['scope', 'watermark', 'ref', 'account', 'unavailable']) await t.test(reason, async t => {
    const f = await readSummaryUiFixture(t), held = gate(); f.agentFlags.holdRunRead = 2; f.agentFlags.runGate = held
    await f.actual.triggerUnreadSummary(); const running = f.actual.confirmUnreadSummaryScope(); await f.modelPosted
    f.send('summary_context', { runId: f.metadata().runId, summaryContext: f.metadata() }); f.finish(); await held.entered
    if (reason === 'scope') f.workspace.bindingVersion++
    if (reason === 'ref') f.messageStore.getMessages(7).find(row => row.id === 201).revision++
    if (reason === 'account') { localStorage.setItem('token', 'synthetic-other-account'); f.userStore.token = '{{SECRET_r344u4kt}}' }
    if (reason === 'watermark') { f.readOverride = readState(1, 11, { prefix: 1 }); await f.parent.requestReadState(false) }
    if (reason === 'unavailable') f.agentFlags.mutateRun = run => { run.scopeState = 'unavailable'; run.scope = null }
    held.release(); await running
    assert.equal(f.state.result.value, null); assert.notEqual(f.state.status.value, 'ready'); assert.equal(await f.actual.reloadUnreadSummaryRun(), null)
    assert.equal(f.modelRequests.length, 1); assert.equal(f.agentRequests.filter(request => request.url.endsWith('/summary-scope')).length, 1)
    assert.equal(writes(f).length, 0); assert.deepEqual(f.sourceEvents, []); assert.deepEqual(f.jumps, []); assert.deepEqual(f.published, [])
    assert.notEqual(badge(f), 0, 'no malformed/stale summary proof may zero a retained badge')
  })
})

// READ_WATERMARK_CAPTURED_PROVIDER_MIN1P1T_REGRESSIONS_BEGIN — SOURCE_ONLY / NOT RUN; original cases unchanged.
test('D READ default selector pins captured provider 42 through payload, owned run and artifact handback', async t => {
  const f = await readSummaryUiFixture(t, { activeProviderId: null }), pending = await f.db.pendingMessages.toArray(), providers = []
  f.agentFlags.mutateRun = (run, ordinal) => { providers.push([ordinal, run.providerRef.providerId]) }
  assert.equal(await f.actual.triggerUnreadSummary(), true)
  assert.equal(f.state.unreadSummary.value.ticket.context.providerId, null)
  assert.equal(f.state.unreadSummary.value.provider.id, '42'); assert.equal(f.state.readScopeDialog.value, true)
  assert.equal(f.agentRequests.some(request => request.method === 'post'), false); assert.deepEqual(f.modelRequests, [])
  const running = f.actual.confirmUnreadSummaryScope(); await f.modelPosted
  assert.equal(f.modelRequests[0].body.providerId, 42)
  f.send('summary_context', { runId: f.metadata().runId, summaryContext: f.metadata() }); f.finish(); await running
  assert.equal(f.state.status.value, 'ready'); assert.equal(f.state.unreadSummary.value.ticket.context.providerId, null)
  assert.deepEqual(providers, [[1, 42], [2, 42], [3, 42]])
  const parsed = f.state.summaryRun.value, artifact = parsed.artifact
  assert.deepEqual(parsed.sources.map(source => source.messageId), ['101', '201'])
  assert.equal(artifact.runId, f.metadata().runId)
  assert.equal(artifact.sizeBytes, Buffer.byteLength(artifact.content, 'utf8'))
  assert.equal(artifact.sha256, createHash('sha256').update(artifact.content, 'utf8').digest('hex'))
  assert.equal(f.agentRequests.filter(request => request.url.endsWith('/summary-scope')).length, 1); assert.equal(f.modelRequests.length, 1)
  assert.equal(writes(f).length, 0); assert.equal(badge(f), 2); assert.equal(await cacheBadge(f), 2)
  assert.deepEqual(await f.db.pendingMessages.toArray(), pending); assert.deepEqual(f.sourceEvents, []); assert.deepEqual(f.jumps, [])
  f.assertNoPublication() // This test does not exercise or attest the separate loaded-scroll/graph path.
})

test('D READ default captured provider rejects same-model 99 in owned run and final artifact handback without retry', async t => {
  for (const phase of ['owned run', 'handback']) await t.test(phase, async t => {
    const f = await readSummaryUiFixture(t, { activeProviderId: null }), pending = await f.db.pendingMessages.toArray(), providers = []
    f.agentFlags.mutateRun = (run, ordinal) => {
      if (phase === 'owned run' || ordinal === 3) run.providerRef = { providerId: 99 }
      assert.equal(run.model, 'synthetic-model'); providers.push([ordinal, run.providerRef.providerId])
    }
    assert.equal(await f.actual.triggerUnreadSummary(), true)
    assert.equal(f.state.unreadSummary.value.ticket.context.providerId, null); assert.equal(f.state.unreadSummary.value.provider.id, '42')
    const running = f.actual.confirmUnreadSummaryScope(); await f.modelPosted
    assert.equal(f.modelRequests[0].body.providerId, 42)
    f.send('summary_context', { runId: f.metadata().runId, summaryContext: f.metadata() }); f.finish(); await running
    assert.deepEqual(providers, phase === 'owned run' ? [[1, 99]] : [[1, 42], [2, 42], [3, 99]])
    assert.equal(f.state.result.value, null); assert.equal(f.state.summaryRun.value, null); assert.notEqual(f.state.status.value, 'ready')
    assert.equal(f.state.unreadSummary.value.phase, 'unavailable'); assert.equal(await f.actual.reloadUnreadSummaryRun(), null)
    assert.equal(f.agentRequests.filter(request => request.url.endsWith('/summary-scope')).length, 1); assert.equal(f.modelRequests.length, 1)
    assert.equal(writes(f).length, 0); assert.equal(badge(f), 2); assert.equal(await cacheBadge(f), 2)
    assert.deepEqual(await f.db.pendingMessages.toArray(), pending); assert.deepEqual(f.sourceEvents, []); assert.deepEqual(f.jumps, [])
    f.assertNoPublication()
  })
})

test('D READ missing captured snapshot cannot borrow a selector/catalog default before consent or final handback', async t => {
  for (const phase of ['before consent', 'handback']) await t.test(phase, async t => {
    const f = await readSummaryUiFixture(t, { activeProviderId: null }), pending = await f.db.pendingMessages.toArray()
    let atMissing = null
    assert.equal(await f.actual.triggerUnreadSummary(), true); assert.equal(f.state.unreadSummary.value.provider.id, '42')
    if (phase === 'before consent') {
      atMissing = f.agentRequests.length
      f.state.unreadSummary.value = Object.freeze({ ...f.state.unreadSummary.value, provider: null })
      assert.equal(await f.actual.confirmUnreadSummaryScope(), null)
    } else {
      f.agentFlags.mutateRun = (run, ordinal) => {
        if (ordinal === 3) {
          atMissing = f.agentRequests.length
          f.state.unreadSummary.value = Object.freeze({ ...f.state.unreadSummary.value, provider: null })
        }
      }
      const running = f.actual.confirmUnreadSummaryScope(); await f.modelPosted
      assert.equal(f.modelRequests[0].body.providerId, 42)
      f.send('summary_context', { runId: f.metadata().runId, summaryContext: f.metadata() }); f.finish(); await running
    }
    assert.notEqual(atMissing, null); assert.equal(f.agentRequests.length, atMissing)
    assert.equal(f.state.result.value, null); assert.equal(f.state.summaryRun.value, null); assert.notEqual(f.state.status.value, 'ready')
    assert.equal(f.state.unreadSummary.value.phase, 'unavailable'); assert.equal(await f.actual.reloadUnreadSummaryRun(), null)
    assert.equal(f.modelRequests.length, phase === 'before consent' ? 0 : 1)
    assert.equal(f.agentRequests.filter(request => request.url.endsWith('/summary-scope')).length, phase === 'before consent' ? 0 : 1)
    assert.equal(writes(f).length, 0); assert.equal(badge(f), 2); assert.equal(await cacheBadge(f), 2)
    assert.deepEqual(await f.db.pendingMessages.toArray(), pending); assert.deepEqual(f.sourceEvents, []); assert.deepEqual(f.jumps, [])
    f.assertNoPublication()
  })
})
// READ_WATERMARK_CAPTURED_PROVIDER_MIN1P1T_REGRESSIONS_END

const badge = f => f.chatStore.chats.find(chat => chat.id === 7)?.unreadCount
const cacheBadge = async f => (await f.db.chats.get(7))?.unreadCount
const covered = async f => (await f.db.syncMeta.get('revision'))?.timestamp
const writes = f => f.requests.filter(request => request.method === 'put')

test('actual finite read waits for committed delta, void PUT is followed by owned GET, future badge/history/typed pending remain', async t => {
  const f = await fixture(t)
  const result = await f.chatStore.markAsRead(7, 101)
  assert.equal(result.mode, 'THROUGH_MESSAGE'); assert.equal(result.state.proof, 'PROVEN'); assert.equal(result.state.unreadCount, '1')
  assert.equal(result.receipt.status, 'COMPLETE'); assert.equal(result.receipt.coveredRevision, '10')
  assert.equal(syncService.isDeltaSyncReceiptCurrent(f.stores, result.receipt), true)
  assert.equal(badge(f), 1); assert.equal(await cacheBadge(f), 1); assert.equal(await covered(f), '10')
  assert.deepEqual(writes(f).map(request => request.params), [{ userId: '42', throughMessageId: '101' }])
  assert.deepEqual(f.order, ['delta-response', 'owned-state', 'bounded-put', 'owned-state'])
  assert.equal(f.messageStore.getMessages(7).length, 2); assert.equal(f.messageStore.getMessages(7).find(row => row.id === 201).isRead, false)
  assert.equal((await f.db.messages.toArray()).length, 2); assert.equal((await f.db.pendingMessages.toArray()).length, 2)
  assert.equal(Object.hasOwn(result.receipt, 'token'), false); assert.equal(result.state.revision, '11')
  f.assertNoPublication()
})

test('raw delta count zero cannot pre-clear badge/cache before owned proof; UNKNOWN/409/403 keep the retained count', async t => {
  for (const outcome of ['UNKNOWN', '409', '403', 'PROVEN']) await t.test(outcome, async t => {
    const f = await fixture(t), held = gate()
    f.deltas = [delta([], { unread: 0 })]; f.gates.state = held
    if (outcome === 'UNKNOWN') f.readOverride = unknownState(10)
    if (outcome === 'PROVEN') f.readOverride = readState(0, 10, { prefix: 2, throughId: 201 })
    if (outcome === '403') f.failure = { stage: 'state', status: 403 }
    if (outcome === '409') f.failure = { stage: 'put', status: 409 }
    const pending = outcome === '409' ? f.chatStore.markAsRead(7, 101) : f.chatStore.syncChatReadState(7)
    await held.entered
    assert.equal(await covered(f), '10', 'the original whole-page commit still completes')
    assert.equal(badge(f), 2); assert.equal(await cacheBadge(f), 2, 'raw zero is not read proof in the committed cache')
    held.release()
    if (outcome === '403' || outcome === '409') await assert.rejects(pending)
    else assert.equal((await pending).status, outcome === 'PROVEN' ? 'CURRENT' : 'UNKNOWN')
    assert.equal(badge(f), outcome === 'PROVEN' ? 0 : 2); assert.equal(await cacheBadge(f), outcome === 'PROVEN' ? 0 : 2)
    assert.equal(f.messageStore.getMessages(7).length, 2); assert.equal((await f.db.pendingMessages.toArray()).length, 2)
    f.assertNoPublication()
  })
})

test('401/403/409/HTTP failures and unknown never pre-zero or delete history; original current-401 session guard stays active', async t => {
  for (const status of [401, 403, 409, 500]) await t.test(`HTTP ${status}`, async t => {
    const f = await fixture(t), update = t.mock.method(f.chatStore, 'updateChat'), clear = t.mock.method(f.messageStore, 'clearMessages')
    f.failure = { stage: status === 409 ? 'put' : 'state', status }
    await assert.rejects(f.chatStore.markAsRead(7, 101))
    assert.equal(update.mock.callCount(), 0); assert.equal(clear.mock.callCount(), 0)
    assert.equal(await cacheBadge(f), 2); assert.equal((await f.db.messages.toArray()).length, 2)
    assert.equal((await f.db.pendingMessages.toArray()).length, 2)
    if (status === 401) {
      assert.equal(f.userStore.currentUser, null, 'do not bypass the original JWT/session expiry interceptor')
      assert.equal(f.navigations.length, 1) // Original account isolation may invalidate memory; cached history is not deleted.
    } else { assert.equal(badge(f), 2); assert.equal(f.messageStore.getMessages(7).length, 2) }
    assert.equal(writes(f).some(request => request.params.throughMessageId == null), false)
    f.assertNoPublication()
  })
  for (const status of [401, 403, 409]) await t.test(`void PUT then HTTP ${status}`, async t => {
    const f = await fixture(t)
    f.failure = { stage: 'state', status, ordinal: 2 }
    await assert.rejects(f.chatStore.markAsRead(7, 101))
    assert.equal(writes(f).length, 1); assert.equal(f.requests.filter(request => request.url.endsWith('/read-state')).length, 2)
    assert.equal(await cacheBadge(f), 2); assert.equal((await f.db.messages.toArray()).length, 2)
    if (status !== 401) { assert.equal(badge(f), 2); assert.equal(f.messageStore.getMessages(7).length, 2) }
    f.assertNoPublication()
  })
  for (const afterPut of [false, true]) await t.test(`unknown ${afterPut ? 'after PUT' : 'read-only'}`, async t => {
    const f = await fixture(t)
    if (afterPut) f.after = unknownState(11)
    else f.readOverride = unknownState(10)
    const result = await (afterPut ? f.chatStore.markAsRead(7, 101) : f.chatStore.syncChatReadState(7))
    assert.equal(result.status, 'UNKNOWN'); assert.equal(result.state.readWatermark, null); assert.equal(result.state.unreadCount, null)
    assert.equal(badge(f), 2); assert.equal(await cacheBadge(f), 2); assert.equal(f.messageStore.getMessages(7).length, 2)
    assert.equal(writes(f).length, afterPut ? 1 : 0); f.assertNoPublication()
  })
  await t.test('cache failure does not publish a zero badge', async t => {
    const f = await fixture(t)
    f.after = readState(0, 11, { prefix: 2, throughId: 201 })
    t.mock.method(offlineStore, 'saveChat', async () => { throw new Error('Synthetic read-state cache failure') })
    await assert.rejects(f.chatStore.markAsRead(7, 101))
    assert.equal(badge(f), 2); assert.equal(await cacheBadge(f), 2); assert.equal(f.messageStore.getMessages(7).length, 2)
  })
})

test('same USER/chat/boundary shares only the in-flight command; abort cancels all waiters and does not suppress a later read', async t => {
  const f = await fixture(t), held = gate(), controller = new AbortController()
  f.gates.state = held
  const first = f.chatStore.markAsRead(7, 101, { signal: controller.signal })
  const second = f.chatStore.markAsRead(7, 101)
  await held.entered
  // Real Pinia may wrap each public Promise; dedupe is the one actual transport/command, not wrapper identity.
  assert.equal(f.requests.filter(request => request.url === '/messages/chat/7/read-state').length, 1)
  assert.equal(f.deltaCalls, 1)
  controller.abort()
  await assert.rejects(first, { code: 'CHAT_READ_CANCELLED' }); await assert.rejects(second, { code: 'CHAT_READ_CANCELLED' })
  assert.equal(writes(f).length, 0); assert.equal(badge(f), 2); assert.equal(await cacheBadge(f), 2)
  delete f.gates.state; held.release()
  const later = await f.chatStore.markAsRead(7, 101)
  assert.equal(later.state.unreadCount, '1'); assert.equal(writes(f).length, 1); f.assertNoPublication()
})

test('late state, same-owner sessionRevision replacement, token/account/cache-owner changes cannot clear or borrow the new context', async t => {
  for (const kind of ['new-unread', 'sessionRevision', 'account', 'token', 'namespace']) await t.test(kind, async t => {
    const f = await fixture(t), held = gate(); f.gates.state = held
    const pending = f.chatStore.syncChatReadState(7)
    await held.entered
    if (kind === 'new-unread') {
      f.readOverride = readState(0, 10, { prefix: 2, throughId: 201 })
      await f.service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: dto(301, 3, 11) })
    } else if (kind === 'sessionRevision') f.userStore.currentUser = { id: 42, nickname: 'new-context' }
    else if (kind === 'account') {
      localStorage.setItem('user', '{"id":43}'); localStorage.setItem('token', 'source-account-43')
      f.userStore.currentUser = { id: 43 }; f.userStore.token = 'source-account-43'
    } else if (kind === 'token') {
      localStorage.setItem('token', 'source-renewed-token'); f.userStore.token = 'source-renewed-token'
    } else setCacheOwner(43)
    held.release()
    await assert.rejects(pending, error => ['CHAT_READ_CANCELLED', 'CHAT_READ_STALE'].includes(error.code))
    assert.equal(await cacheBadge(f), 2); assert.equal(writes(f).length, 0)
    assert.ok(f.requests.every(request => request.sentBearer === `Bearer ${f.token}`))
    if (kind === 'new-unread') { assert.equal(badge(f), 3); assert.equal(f.messageStore.getMessages(7).length, 3) }
    if (kind === 'sessionRevision' || kind === 'namespace') { assert.equal(badge(f), 2); assert.equal(f.messageStore.getMessages(7).length, 2) }
    if (kind === 'namespace') setCacheOwner(42)
    f.assertNoPublication()
  })
})

test('MESSAGE_READ other-reader sender receipt is cache-first; observed event 20 never advances the shared committed cut 10', async t => {
  const f = await fixture(t, { boundaryAuthor: USER }), held = gate()
  f.gates.delta = held
  f.readOverride = readState(2, 20, { prefix: 1, latestId: 301, latestSequence: 3 })
  const existingSync = syncService.performDeltaSync(f.stores)
  await held.entered
  const event = readEvent(8, 20, { state: readState(2, 20, { userId: 8, prefix: 1, latestId: 301, latestSequence: 3 }), unreadCount: 2 })
  const pending = f.service.handleReadReceipt(event)
  held.release(); await existingSync
  const result = await pending
  assert.equal(f.deltaCalls, 1, 'read event joins the original in-flight delta, not a new lane')
  assert.equal(result.observed.revision, '20'); assert.equal(result.receipt.coveredRevision, '10'); assert.equal(await covered(f), '10')
  assert.equal(badge(f), 2); assert.equal(await cacheBadge(f), 2); assert.equal(writes(f).length, 0)
  const sender = f.messageStore.getMessages(7).find(row => row.id === 101)
  assert.deepEqual(sender.readUserIds, ['8']); assert.equal(sender.readCount, 1); assert.equal(sender.revision, 5)
  assert.equal(f.messageStore.getMessages(7).find(row => row.id === 201).readCount, 0)
  const cachedSender = (await f.db.messages.toArray()).find(row => row.id === 101)
  assert.deepEqual(cachedSender.readUserIds, ['8']); assert.equal(cachedSender.revision, 5)
  assert.equal((await f.db.pendingMessages.toArray()).length, 2); f.assertNoPublication()
})

test('MESSAGE_READ current USER consumes only owned proof; bad/old/foreign/unknown/revoked/late-account frames preserve retained data', async t => {
  await t.test('current USER event is observed, not a local all-read or cursor stamp', async t => {
    const f = await fixture(t)
    f.readOverride = readState(2, 21, { prefix: 1, latestId: 301, latestSequence: 3 })
    const result = await f.service.handleReadReceipt(readEvent())
    assert.equal(result.observed.state.unreadCount, '1'); assert.equal(result.state.unreadCount, '2')
    assert.equal(badge(f), 2); assert.equal(await covered(f), '10'); assert.equal(writes(f).length, 0)
    assert.equal(f.messageStore.getMessages(7).find(row => row.id === 101).isRead, false, 'no status guessed from event metadata')
    f.assertNoPublication()
  })
  for (const mode of ['THROUGH_MESSAGE', 'ALL_MESSAGES']) await t.test(`${mode} observes captured all-read but keeps a future unread`, async t => {
    const f = await fixture(t)
    const future = { ...f.messageStore.getMessages(7).find(row => row.id === 201), revision: 21 }
    await offlineStore.acceptMessage(future, 42); f.messageStore.updateMessage(7, 201, future)
    f.readOverride = readState(1, 21, { prefix: 1 })
    const event = readEvent(42, 20, { readMode: mode, messageId: mode === 'ALL_MESSAGES' ? 'all' : 101,
      state: readState(0, 20, { prefix: 1, latestId: 101, latestSequence: 1 }), unreadCount: 0 })
    const result = await f.service.handleReadReceipt(event)
    assert.equal(result.observed.state.unreadCount, '0'); assert.equal(result.state.unreadCount, '1')
    assert.equal(badge(f), 1); assert.equal(await cacheBadge(f), 1); assert.equal(await covered(f), '10')
    assert.equal(f.messageStore.getMessages(7).find(row => row.id === 201).isRead, false)
    assert.equal(writes(f).length, 0); f.assertNoPublication()
  })
  for (const kind of ['AGENT-reader', 'wrong-reader', 'revoked-reader', 'wrong-chat', 'foreign-boundary', 'wrong-state', 'wrong-mode', 'wrong-boundary', 'old', 'unknown-event', 'disconnected']) {
    await t.test(kind, async t => {
      const f = await fixture(t), event = readEvent()
      if (kind === 'AGENT-reader') event.payload.reader.type = 'AGENT'
      if (kind === 'wrong-reader') event.payload.reader.id = 8
      if (kind === 'revoked-reader') {
        event.payload.userId = 22; event.payload.reader.id = 22
        event.payload.state = readState(1, 20, { userId: 22, prefix: 1 })
      }
      if (kind === 'wrong-chat') event.payload.chatId = 8
      if (kind === 'foreign-boundary') {
        f.messageStore.setMessages(8, [{ ...dto(301, 3), chatId: 8 }])
        event.payload.messageId = 301; event.payload.boundary = { messageId: 301, sequenceNumber: 3 }
        event.payload.state = readState(1, 20, { prefix: 1, latestId: 301, latestSequence: 3 })
      }
      if (kind === 'wrong-state') event.payload.state.chatId = 8
      if (kind === 'wrong-mode') event.payload.readMode = 'LATEST'
      if (kind === 'wrong-boundary') event.payload.boundary.sequenceNumber = 2
      if (kind === 'old') { event.payload.revision = 4; event.payload.state.revision = 4 }
      if (kind === 'unknown-event') event.payload.state = unknownState(20)
      if (kind === 'disconnected') { f.service.connected = false; f.service.readController.abort() }
      assert.equal((await f.service.handleReadReceipt(event)).status, 'IGNORED')
      assert.equal(f.requests.length, 0); assert.equal(badge(f), 2); assert.equal(await covered(f), '5')
      assert.equal(f.messageStore.getMessages(7).length, 2); f.assertNoPublication()
    })
  }
  for (const kind of ['unknown-owned', '403', 'late-account']) await t.test(kind, async t => {
    const f = await fixture(t)
    f.readOverride = kind === 'unknown-owned' ? unknownState(20) : readState(1, 20, { prefix: 1 })
    if (kind === '403') f.failure = { stage: 'state', status: 403 }
    const held = gate()
    if (kind === 'late-account') f.gates.state = held
    const pending = f.service.handleReadReceipt(readEvent(8))
    if (kind === 'late-account') { await held.entered; f.userStore.currentUser = { id: 42, nickname: 'new-USER-context' }; held.release() }
    if (kind === 'unknown-owned') assert.equal((await pending).status, 'UNKNOWN')
    else await assert.rejects(pending)
    assert.equal(badge(f), 2); assert.equal(await cacheBadge(f), 2); assert.equal(f.messageStore.getMessages(7).length, 2)
    assert.equal(f.messageStore.getMessages(7).find(row => row.id === 101).readCount, 0)
    assert.equal(writes(f).length, 0); f.assertNoPublication()
  })
})

test('visible/active rendered boundary only: reconnect fills all pages before read; unseen cache/latest, missing/hidden/virtual never become ALL', async t => {
  await t.test('all pages commit before visible finite command; 100 future unread remain', async t => {
    const f = await fixture(t), held = gate()
    f.visible = true; f.chatStore.activeChat = f.chatStore.chats[0]
    const rows = Array.from({ length: 100 }, (_, index) => dto(201 + index, 2 + index, 6, { type: 'USER', id: '9' }))
    f.deltas = [delta(rows, { hasMore: true, unread: 101 }), delta([], { unread: 101 })]
    f.before = readState(101, 10, { latestId: 300, latestSequence: 101 })
    f.after = readState(100, 11, { prefix: 1, latestId: 300, latestSequence: 101 })
    // Gate the terminal HTTP page: first page alone must not publish cache/covered/read success.
    const adapter = apiClient.defaults.adapter
    let calls = 0
    apiClient.defaults.adapter = async config => {
      if (config.url === '/sync/delta' && ++calls === 2) await held.wait(config.signal)
      return adapter(config)
    }
    const pending = f.chatStore.markVisibleChatAsRead(7, f.service.captureReadTransport())
    await held.entered
    assert.equal(f.readCalls, 0); assert.equal(writes(f).length, 0); assert.equal(await covered(f), '5')
    assert.equal((await f.db.messages.toArray()).length, 2); assert.equal(f.messageStore.getMessages(7).length, 2)
    held.release()
    const result = await pending
    assert.equal(result.receipt.pages, 2); assert.equal(result.state.unreadCount, '100')
    assert.equal(badge(f), 100); assert.equal(await cacheBadge(f), 100); assert.equal(await covered(f), '10')
    assert.equal(writes(f)[0].params.throughMessageId, '101', 'actual visible row, never GET latest=300 or unseen cached tail')
    assert.equal(Object.hasOwn(writes(f)[0].params, 'sequenceNumber'), false)
    f.assertNoPublication()
  })
  for (const kind of ['missing', 'hidden', 'inactive', 'unfilled', 'virtual']) await t.test(kind, async t => {
    const f = await fixture(t)
    f.chatStore.activeChat = f.chatStore.chats[0]; f.visible = true
    if (kind === 'missing') f.visibleIds = []
    if (kind === 'hidden') document.visibilityState = 'hidden'
    if (kind === 'inactive') f.chatStore.activeChat = null
    if (kind === 'unfilled') f.visibleIds = [999]
    if (kind === 'virtual') {
      f.chatStore.activeChat = { id: 'ai-assistant', isAi: true }
      for (const command of [() => f.chatStore.syncChatReadState('ai-assistant'),
        () => f.chatStore.markAsRead('ai-assistant', 101), () => f.chatStore.markVisibleChatAsRead('ai-assistant')]) {
        assert.equal((await command()).status, 'SKIPPED')
      }
      assert.equal(f.requests.length, 0)
    } else {
      await f.chatStore.markVisibleChatAsRead(7).catch(error => assert.equal(error.code, 'CHAT_READ_CANCELLED'))
      assert.equal(writes(f).length, 0)
    }
    assert.equal(badge(f), 2); assert.equal(await cacheBadge(f), 2); f.assertNoPublication()
  })
})

test('real API old two-argument ALL facades remain explicit; captured dispatch never restores JWT to a foreign backend', async t => {
  await t.test('existing explicit mark-all uses proof/receipt and skips virtual without an optimistic reset', async t => {
    const f = await fixture(t), held = gate()
    f.chatStore.chats.push({ id: 'ai-assistant', isAi: true, unreadCount: 0 })
    f.after = readState(0, 11, { prefix: 2, throughId: 201 }); f.gates.state = held
    const pending = f.chatStore.markAllChatsRead()
    await held.entered; assert.equal(badge(f), 2); assert.equal(writes(f).length, 0)
    delete f.gates.state; held.release()
    const results = await pending
    assert.equal(results.length, 1); assert.equal(results[0].status, 'fulfilled'); assert.equal(results[0].value.state.unreadCount, '0')
    assert.equal(badge(f), 0); assert.equal(await cacheBadge(f), 0)
    assert.deepEqual(writes(f).map(request => request.params), [{ userId: '42' }]); f.assertNoPublication()
  })
  await t.test('old explicit ALL and finite signatures', async t => {
    const f = await fixture(t)
    await chatAPI.markChatMessagesAsRead(7, 42)
    await messageAPI.markChatMessagesAsRead(7, 42)
    await messageAPI.markChatMessagesAsRead(7, 42, 101)
    assert.deepEqual(writes(f).map(request => request.params), [{ userId: '42' }, { userId: '42' }, { userId: '42', throughMessageId: '101' }])
    assert.equal(f.requests.length, 3); f.assertNoPublication()
  })
  await t.test('foreign own-client base is rejected before adapter; original interceptor strips casing variants', async t => {
    const f = await fixture(t), base = apiClient.defaults.baseURL
    t.after(() => { apiClient.defaults.baseURL = base })
    apiClient.defaults.baseURL = 'https://foreign.invalid/api'
    await assert.rejects(messageAPI.getChatReadState(7, 42), { code: 'CHAT_READ_CANCELLED' })
    assert.equal(f.requests.length, 0); assert.equal(badge(f), 2); assert.equal(await covered(f), '5')
    f.assertNoPublication()
  })
})
