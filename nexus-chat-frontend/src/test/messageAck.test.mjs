import test, { after } from 'node:test'
import assert from 'node:assert/strict'
import {
  createRealFrontendHarness,
  installBrowserGlobals,
  installMemoryDexieFixture
} from './support/realFrontendHarness.mjs'

installBrowserGlobals()
await installMemoryDexieFixture()
const harness = await createRealFrontendHarness()
const { getActivePinia } = await harness.loadPackage('pinia')
const { useUserStore } = await harness.load('@/stores/user.js')
const { useMessageStore } = await harness.load('@/stores/message.js')
const { useChatStore } = await harness.load('@/stores/chat.js')
const {
  WebSocketService,
  expirePendingAck,
  matchPendingAck,
  pendingIdentityFromPayload
} = await harness.load('@/services/websocket.js')
const {
  messageAckKey,
  resolveAckAuthor
} = await harness.load('@/utils/messageAuthor.mjs')
const { default: offlineStore } = await harness.load('@/services/offlineStore.js')
const { default: apiClient } = await harness.load('@/services/api.js')
const { getCacheDatabase, setCacheOwner } = await harness.load('@/services/db.js')
const { default: i18n } = await harness.load('@/locales/i18n.js')
after(() => harness.close())

const user = { type: 'USER', id: '42' }
const agent = { type: 'AGENT', id: '42' }

function ack({ chatId = 7, author, clientMsgId = 'client-1', includeAuthor = true } = {}) {
  const payload = {
    chatId,
    clientMsgId,
    serverMsgId: 101,
    sequenceNumber: 8
  }
  if (includeAuthor) payload.author = author
  return { type: 'MESSAGE_ACK', payload }
}

function pendingFixture({ chatId = 7, author = user, clientMsgId = 'client-1', ownerId = '42', generation = 3 } = {}) {
  const transport = {}
  const identity = { ownerId, chatId, author, clientMsgId }
  const key = messageAckKey(identity)
  const service = new WebSocketService()
  service.generation = generation
  service.client = transport
  service.pendingAcks.set(key, {
    key,
    identity,
    ownerId,
    expectedAuthor: author,
    generation,
    transport,
    resolve() {},
    reject() {},
    timeout: null
  })
  return { service, transport, identity, key }
}

async function accountFixture() {
  const pinia = harness.resetPinia()
  const userStore = useUserStore()
  assert.equal(getActivePinia(), pinia)
  assert.equal(pinia._s.get('user'), userStore)
  userStore.currentUser = { id: 42 }
  userStore.token = null
  localStorage.clear()
  const db = getCacheDatabase()
  await db.transaction('rw', db.messages, db.chats, db.contacts, db.syncMeta, db.pendingMessages, async () => {
    await db.messages.clear()
    await db.chats.clear()
    await db.contacts.clear()
    await db.syncMeta.clear()
    await db.pendingMessages.clear()
  })
  return { userStore, messageStore: useMessageStore(), chatStore: useChatStore(), db }
}

function observeChatMessageEffects(t, messageStore, chatStore) {
  const calls = [
    ...['addMessage', 'replaceByClientMsgId', 'replaceTemporaryMessage'].map(name => t.mock.method(messageStore, name)),
    ...['unhideChat', 'fetchChats', 'updateChat', 'incrementUnreadCount'].map(name => t.mock.method(chatStore, name)),
    ...['acknowledgePending', 'updatePendingState'].map(name => t.mock.method(offlineStore, name)),
    ...['get', 'post', 'put'].map(name => t.mock.method(apiClient, name, async () => ({ data: [] }))),
    t.mock.method(chatStore, 'isChatHidden', () => true)
  ]
  return () => { for (const call of calls) assert.equal(call.mock.callCount(), 0) }
}

function subscribedTransport(service) {
  const subscriptions = new Map()
  const published = []
  const transport = {
    subscribe(topic, callback) { subscriptions.set(topic, callback); return { unsubscribe() { subscriptions.delete(topic) } } },
    publish(frame) { published.push(frame); transport.onPublish?.(frame) },
    deactivate() {}
  }
  service.client = transport
  service.connected = true
  service.currentUserId = 42
  service.subscribeToTopics(42)
  return {
    transport, published,
    receive(data) { return subscriptions.get('/topic/user.42.messages')({ body: JSON.stringify(data) }) }
  }
}

test('pending ACK matching is exact across chat and typed author namespaces', () => {
  const fixture = pendingFixture()
  const current = { currentUserId: '42', generation: 3, transport: fixture.transport }
  assert.ok(matchPendingAck(fixture.service.pendingAcks, ack({ author: user }), current))
  assert.equal(matchPendingAck(fixture.service.pendingAcks, ack({ chatId: 8, author: user }), current), null)
  assert.equal(matchPendingAck(fixture.service.pendingAcks, ack({ author: agent }), current), null)
  assert.equal(matchPendingAck(fixture.service.pendingAcks, ack({ author: user, clientMsgId: 'other' }), current), null)
})

test('an AGENT pending ACK can match only its own typed AGENT row and never USER with the same id', () => {
  const fixture = pendingFixture({ author: agent })
  const current = { currentUserId: '42', generation: 3, transport: fixture.transport }
  assert.ok(matchPendingAck(fixture.service.pendingAcks, ack({ author: agent }), current))
  assert.equal(matchPendingAck(fixture.service.pendingAcks, ack({ author: user }), current), null)
  assert.equal(pendingIdentityFromPayload({ chatId: 7, senderId: 42, clientMsgId: 'client-1' }, '42').author.type, 'USER')
  assert.equal(pendingIdentityFromPayload({ chatId: 7, senderId: 42, author: agent, clientMsgId: 'client-1' }, '42'), null)
})

test('only a fully absent author uses current USER compatibility; explicit null, undefined and malformed authors reject', () => {
  const fixture = pendingFixture()
  const current = { currentUserId: '42', generation: 3, transport: fixture.transport }
  assert.ok(matchPendingAck(fixture.service.pendingAcks, ack({ includeAuthor: false }), current))
  for (const author of [null, undefined, 'USER:42', [], { type: 'BOT', id: '42' }, { type: 'USER', id: '' }]) {
    assert.equal(resolveAckAuthor({ ...ack({ author }).payload }, { fallbackUserId: 42 }), null)
    assert.equal(matchPendingAck(fixture.service.pendingAcks, ack({ author }), current), null)
  }
})

test('fast ACK registration, duplicate ACK, wrong account and stale transport callback are rejected safely', () => {
  const fixture = pendingFixture()
  const current = { currentUserId: '42', generation: 3, transport: fixture.transport }
  assert.ok(matchPendingAck(fixture.service.pendingAcks, ack({ author: user }), current))
  fixture.service.pendingAcks.delete(fixture.key)
  assert.equal(matchPendingAck(fixture.service.pendingAcks, ack({ author: user }), current), null)

  const accountSwitch = pendingFixture()
  assert.equal(matchPendingAck(accountSwitch.service.pendingAcks, ack({ author: user }), {
    ...current,
    transport: accountSwitch.transport,
    currentUserId: '99'
  }), null)
  assert.equal(matchPendingAck(accountSwitch.service.pendingAcks, ack({ author: user }), {
    ...current,
    transport: {}
  }), null)
  assert.equal(matchPendingAck(accountSwitch.service.pendingAcks, ack({ author: user }), {
    ...current,
    transport: accountSwitch.transport,
    generation: 4
  }), null)
})

test('timeout removes only the current generation entry and rejects stale callbacks without touching a new one', () => {
  const fixture = pendingFixture()
  const entry = fixture.service.pendingAcks.get(fixture.key)
  let rejected = null
  entry.reject = error => { rejected = error }
  assert.equal(expirePendingAck(fixture.service.pendingAcks, fixture.key, entry, {
    currentUserId: '42', generation: 3, transport: fixture.transport
  }), true)
  assert.equal(fixture.service.pendingAcks.size, 0)
  assert.equal(rejected?.message, 'Message ACK timeout')

  const stale = pendingFixture()
  const staleEntry = stale.service.pendingAcks.get(stale.key)
  let staleRejected = false
  staleEntry.reject = () => { staleRejected = true }
  assert.equal(expirePendingAck(stale.service.pendingAcks, stale.key, staleEntry, {
    currentUserId: '42', generation: 4, transport: stale.transport
  }), false)
  assert.equal(stale.service.pendingAcks.get(stale.key), staleEntry)
  assert.equal(staleRejected, false)
})

test('real WebSocket update path carries revision, rejects stale edits, and refreshes only the newest preview', async t => {
  const { messageStore, chatStore, userStore, db } = await accountFixture()
  localStorage.setItem('user', '{"id":42}'); localStorage.setItem('token', '{{SECRET_qer6arpf}}')
  userStore.token = '{{SECRET_qer6arpf}}' // Bind before populating rows: the original token watcher correctly clears old memory.
  const originalTime = '2026-12-18T00:00:00.000Z'
  chatStore.chats.push({ id: 7, type: 'GROUP', lastMessage: 'old', lastMessageTime: originalTime, unreadCount: 3 })
  messageStore.setMessages(7, [{
    id: 400,
    chatId: 7,
    senderId: 42,
    author: user,
    content: 'older',
    messageType: 'TEXT',
    sequenceNumber: 8,
    revision: 9,
    createdAt: '2026-12-17T23:59:00.000Z',
    clientMsgId: 'update-older'
  }, {
    id: 401,
    chatId: 7,
    senderId: 42,
    author: user,
    content: 'old',
    messageType: 'TEXT',
    sequenceNumber: 9,
    revision: 10,
    createdAt: originalTime,
    clientMsgId: 'update-1'
  }])
  const service = new WebSocketService()
  // SOURCE_ONLY / NOT RUN. Preserve every old assertion; make the two read frames real
  // D record-shaped events and fake ONLY HTTP/nested memory-Dexie boundaries.
  service.client = {}; service.connected = true; service.currentUserId = 42
  service.readSession = Object.freeze({ ...userStore.captureSession() }); service.readController = new AbortController()
  const transaction = db.transaction.bind(db)
  let scoped
  t.mock.method(db, 'transaction', function (mode, ...args) {
    const callback = args.pop()
    if (scoped) return Promise.resolve().then(() => callback(scoped))
    return transaction(mode, ...args, async () => {
      const tx = { active: true, aborted: false, abort() { this.aborted = true } }; scoped = tx
      try { const result = await callback(tx); if (tx.aborted) throw new Error('Synthetic transaction aborted'); return result }
      finally { tx.active = false; scoped = null }
    })
  })
  const readState = (reader, revision, through = null) => ({ chatId: 7, reader: { type: 'USER', id: reader }, userId: reader,
    proof: 'PROVEN', readWatermark: through?.sequenceNumber ?? 0, readThrough: through,
    latest: { messageId: 500, sequenceNumber: 12 }, unreadCount: 3, knownUnreadCount: 3,
    unknownMessageCount: 0, storedUnreadCount: 3, revision, issues: [] })
  const readEvent = revision => ({ type: 'MESSAGE_READ', payload: { chatId: 7, messageId: 401, userId: 8,
    reader: { type: 'USER', id: 8 }, readMode: 'SINGLE_MESSAGE', boundary: { messageId: 401, sequenceNumber: 9 },
    state: readState(8, revision), unreadCount: 3, revision } })
  const originalAdapter = apiClient.defaults.adapter
  t.after(() => { apiClient.defaults.adapter = originalAdapter })
  apiClient.defaults.adapter = async config => {
    assert.equal(config.method, 'get', 'read event is read-only; no PUT/message/agent publication')
    const data = config.url === '/sync/delta' ? {
      messages: [{ ...messageStore.getMessages(7).find(message => message.id === 401), revision: 14,
        messageType: 'TEXT', isRead: true, readCount: 1, canEdit: true, canRecall: true }],
      chats: [{ id: 7, type: 'GROUP', unreadCount: 3 }], contacts: [], upperRevision: 14,
      nextRevision: 14, nextId: 0, revision: 14, hasMore: false, cursorReliable: true,
      authoritativeChatIds: [7], bootstrapChatIds: [], removedChatIds: []
    } : readState(42, 14, { messageId: 401, sequenceNumber: 9 })
    assert.ok(config.url === '/sync/delta' || config.url === '/messages/chat/7/read-state')
    return { config, status: 200, statusText: 'OK', headers: {}, data }
  }

  service.handleMessageUpdated({ payload: {
    id: 400,
    chatId: 7,
    senderId: 42,
    author: user,
    content: 'older edited',
    messageType: 'TEXT',
    sequenceNumber: 8,
    revision: 10,
    clientMsgId: 'update-older'
  } })
  assert.equal(messageStore.getMessages(7).find(message => message.id === 400).content, 'older edited')
  assert.equal(chatStore.chats[0].lastMessage, 'old')

  service.handleMessageUpdated({ payload: {
    id: 401,
    chatId: 7,
    senderId: 42,
    author: user,
    content: 'edited',
    messageType: 'TEXT',
    sequenceNumber: 9,
    revision: 11,
    clientMsgId: 'update-1'
  } })
  assert.equal(messageStore.getMessages(7).find(message => message.id === 401).content, 'edited')
  assert.equal(messageStore.getMessages(7).find(message => message.id === 401).revision, 11)
  assert.equal(chatStore.chats[0].lastMessage, 'edited')
  assert.equal(chatStore.chats[0].lastMessageTime, originalTime)
  assert.equal(chatStore.chats[0].unreadCount, 3)

  service.handleMessageUpdated({ payload: {
    id: 401,
    chatId: 7,
    senderId: 42,
    author: user,
    content: 'stale',
    messageType: 'TEXT',
    sequenceNumber: 9,
    revision: 10,
    clientMsgId: 'update-1'
  } })
  assert.equal(messageStore.getMessages(7).find(message => message.id === 401).content, 'edited')
  assert.equal(chatStore.chats[0].lastMessage, 'edited')

  service.handleMessageReactionUpdated({ payload: {
    chatId: 7, messageId: 401, reactions: [{ emoji: '👍', count: 1 }], revision: 12
  } })
  assert.equal(messageStore.getMessages(7).find(message => message.id === 401).revision, 12)
  service.handleMessageDelivered({ payload: { chatId: 7, messageId: 401, userId: 8, revision: 13 } })
  assert.equal(messageStore.getMessages(7).find(message => message.id === 401).revision, 13)
  assert.equal(messageStore.getMessages(7).find(message => message.id === 401).status, 'delivered')
  assert.equal(service.handleMessageDelivered({ payload: { chatId: 7, messageId: 401, userId: 9, revision: 12 } }), false)
  service.handleMessageReactionUpdated({ payload: { chatId: 7, messageId: 401, reactions: [], revision: 11 } })
  await service.handleReadReceipt(readEvent(12))
  const newest = () => messageStore.getMessages(7).find(message => message.id === 401)
  assert.equal(newest().revision, 13)
  assert.deepEqual(newest().deliveredUserIds, ['8'])
  assert.equal(newest().deliveredCount, 1)
  assert.equal(newest().readCount || 0, 0)
  assert.deepEqual(newest().reactions, [{ emoji: '👍', count: 1 }])
  await service.handleReadReceipt(readEvent(14))
  assert.equal(newest().revision, 14)
  assert.equal(newest().readCount, 1)

  service.handleMessageUpdated({ type: 'MESSAGE_RECALLED', payload: {
    id: 401, chatId: 7, author: user, senderId: 42, content: '', messageType: 'TEXT',
    isRecalled: true, revision: 15, clientMsgId: 'update-1'
  } })
  assert.equal(newest().revision, 15)
  assert.equal(newest().isRecalled, true)
  assert.deepEqual(newest().author, user)
  assert.equal(chatStore.chats[0].lastMessage, i18n.global.t('chat.messageRecalled'))
  service.handleMessageUpdated({ type: 'MESSAGE_EDITED', payload: {
    id: 401, chatId: 7, author: user, senderId: 42, content: 'stale resurrection',
    isRecalled: false, revision: 14, clientMsgId: 'update-1'
  } })
  assert.equal(newest().isRecalled, true)
  assert.equal(newest().content, '')
  assert.equal(chatStore.chats[0].lastMessage, i18n.global.t('chat.messageRecalled'))
  service.handleMessageUpdated({ type: 'MESSAGE_RECALLED', payload: {
    id: 400, chatId: 7, author: user, senderId: 42, content: '', isRecalled: true, revision: 16
  } })
  assert.equal(messageStore.getMessages(7).find(message => message.id === 400).isRecalled, true)
  assert.equal(chatStore.chats[0].lastMessage, i18n.global.t('chat.messageRecalled'))
  assert.equal(chatStore.chats[0].lastMessageTime, originalTime)
  assert.equal(chatStore.chats[0].unreadCount, 3)
})

test('transport replacement rejects old pending callbacks and leaves no old pending entry', () => {
  const fixture = pendingFixture()
  let rejected = null
  const entry = fixture.service.pendingAcks.get(fixture.key)
  entry.reject = error => { rejected = error }
  fixture.service.rejectPendingAcks(new Error('reconnect'))
  assert.equal(fixture.service.pendingAcks.size, 0)
  assert.equal(rejected?.message, 'reconnect')
})

test('real publish registers pending before a synchronous subscription ACK and ignores duplicates and wrong identities', async () => {
  const { messageStore, db } = await accountFixture()
  messageStore.setMessages(7, [{ id: 'temp-publish', chatId: 7, senderId: 42, author: user,
    clientMsgId: 'publish-client', content: 'publish body', status: 'sending' }])
  const service = new WebSocketService()
  const wire = subscribedTransport(service)
  let entryAtPublish
  wire.transport.onPublish = frame => {
    assert.equal(frame.destination, '/app/chat.sendMessage')
    const payload = JSON.parse(frame.body)
    assert.equal(payload.senderId, 42)
    assert.equal(Object.hasOwn(payload, 'author'), false) // Ordinary send remains USER-only.
    entryAtPublish = [...service.pendingAcks.values()][0]
    assert.equal(service.pendingAcks.size, 1)
    assert.deepEqual(entryAtPublish.expectedAuthor, user)
    assert.equal(entryAtPublish.transport, wire.transport)
    assert.equal(entryAtPublish.generation, service.generation)
    for (const data of [
      ack({ chatId: 8, author: user, clientMsgId: 'publish-client' }),
      ack({ author: agent, clientMsgId: 'publish-client' }),
      ack({ author: null, clientMsgId: 'publish-client' })
    ]) void wire.receive(data) // Keep the real fast-publish callback synchronous; ACK owns its caught promise.
    assert.equal(service.pendingAcks.size, 1)
    void wire.receive(ack({ author: user, clientMsgId: 'publish-client' }))
  }
  try {
    assert.equal(offlineStore.isAvailable(), true)
    const sent = service.sendMessage(7, 42, 'publish body', 'text', null, null, 'publish-client')
    const receipt = await sent.promise
    assert.equal(sent.clientMsgId, 'publish-client')
    assert.equal(receipt.serverMsgId, 101)
    assert.equal(wire.published.length, 1)
    assert.ok(entryAtPublish)
    assert.equal(service.pendingAcks.size, 0)
    const [message] = messageStore.getMessages(7)
    assert.equal(message.id, 101)
    assert.equal(message.sequenceNumber, 8)
    assert.equal(message.status, 'sent')
    await wire.receive({ type: 'MESSAGE_ACK', payload: { ...ack({ author: user, clientMsgId: 'publish-client' }).payload, serverMsgId: 999 } })
    assert.equal(message.id, 101)
    await db.transaction('r', db.pendingMessages, async () => {})
    assert.deepEqual(await offlineStore.getPendingMessages('42'), [])
  } finally { service.disconnect() }
})

test('a subscription ACK cannot clear the outbox until the real store has exactly one matching optimistic row', async () => {
  const { messageStore, db } = await accountFixture()
  messageStore.setMessages(7, [{ id: 'temp-agent-only', chatId: 7, author: agent, senderId: null,
    clientMsgId: 'needs-user-row', content: 'agent row', status: 'sending' }])
  const service = new WebSocketService()
  const wire = subscribedTransport(service)
  let notifyPublished
  const published = new Promise(resolve => { notifyPublished = resolve })
  wire.transport.onPublish = () => {
    void wire.receive(ack({ author: user, clientMsgId: 'needs-user-row' }))
    notifyPublished()
  }
  try {
    const sent = service.sendMessage(7, 42, 'USER body', 'text', null, null, 'needs-user-row')
    let resolved = false
    const receipt = sent.promise.then(value => { resolved = true; return value })
    await published
    assert.equal(resolved, false)
    assert.equal(service.pendingAcks.size, 1)
    assert.equal((await offlineStore.getPendingMessages('42'))[0].status, 'sending')
    assert.equal(messageStore.getMessages(7)[0].author.type, 'AGENT')
    messageStore.setMessages(7, [{ id: 'temp-user-now', chatId: 7, senderId: 42, author: user,
      clientMsgId: 'needs-user-row', content: 'USER body', status: 'sending' }])
    await wire.receive(ack({ author: user, clientMsgId: 'needs-user-row' }))
    assert.equal((await receipt).serverMsgId, 101)
    assert.equal(resolved, true)
    await db.transaction('r', db.pendingMessages, async () => {})
    assert.deepEqual(await offlineStore.getPendingMessages('42'), [])
  } finally { service.disconnect() }
})

test('real timeout callbacks reject the current send and cannot expire a retry on a new transport', async t => {
  const { messageStore, db } = await accountFixture()
  messageStore.setMessages(7, [{ id: 'temp-timeout', chatId: 7, author: user, senderId: 42,
    clientMsgId: 'timeout-client', content: 'timeout body', status: 'sending' }])
  const originalSetTimeout = globalThis.setTimeout
  const timeouts = []
  t.mock.method(globalThis, 'setTimeout', (callback, delay, ...args) => {
    const timer = originalSetTimeout(callback, delay, ...args)
    if (delay === 10000) timeouts.push(callback)
    return timer
  })
  const service = new WebSocketService()
  let wire = subscribedTransport(service)
  const waitForPublish = currentWire => new Promise(resolve => { currentWire.transport.onPublish = resolve })
  try {
    const published = waitForPublish(wire)
    const first = service.sendMessage(7, 42, 'timeout body', 'text', null, null, 'timeout-client')
    const firstOutcome = assert.rejects(first.promise, /Message ACK timeout/)
    await published
    const oldTimeout = timeouts[0]
    assert.equal(typeof oldTimeout, 'function')
    oldTimeout()
    await firstOutcome
    assert.equal(service.pendingAcks.size, 0)
    await db.transaction('r', db.pendingMessages, async () => {})
    assert.equal((await offlineStore.getPendingMessages('42'))[0].status, 'failed')

    service.disconnect()
    wire = subscribedTransport(service)
    const retryPublished = waitForPublish(wire)
    const retry = service.sendMessage(7, 42, 'timeout body', 'text', null, null, 'timeout-client')
    await retryPublished
    const entry = [...service.pendingAcks.values()][0]
    oldTimeout()
    assert.equal(service.pendingAcks.size, 1)
    assert.equal([...service.pendingAcks.values()][0], entry)
    await wire.receive(ack({ author: user, clientMsgId: 'timeout-client' }))
    assert.equal((await retry.promise).serverMsgId, 101)
    assert.equal(service.pendingAcks.size, 0)
  } finally { service.disconnect() }
})

test('disconnect and resubscribe reject the old promise and old callbacks cannot ACK a live retry', async () => {
  const { messageStore, db } = await accountFixture()
  messageStore.setMessages(7, [{ id: 'temp-reconnect', chatId: 7, author: user, senderId: 42,
    clientMsgId: 'reconnect-client', content: 'reconnect body', status: 'sending' }])
  const service = new WebSocketService()
  const oldWire = subscribedTransport(service)
  let publishedFirst
  const firstPublished = new Promise(resolve => { publishedFirst = resolve })
  oldWire.transport.onPublish = publishedFirst
  try {
    const first = service.sendMessage(7, 42, 'reconnect body', 'text', null, null, 'reconnect-client')
    const firstOutcome = assert.rejects(first.promise, /Disconnected/)
    await firstPublished
    await assert.rejects(service.sendMessage(7, 42, 'reconnect body', 'text', null, null, 'reconnect-client').promise, /Request already sending/)
    await assert.rejects(service.sendMessage(8, 42, 'reconnect body', 'text', null, null, 'reconnect-client').promise, /identity conflict/)
    await assert.rejects(service.sendMessage(7, 42, 'changed duplicate', 'text', null, null, 'reconnect-client').promise, /identity conflict/)
    assert.equal(oldWire.published.length, 1)
    assert.equal(service.pendingAcks.size, 1)
    assert.equal((await offlineStore.getPendingMessages('42'))[0].status, 'sending')
    const oldGeneration = service.generation
    service.disconnect()
    await firstOutcome
    assert.ok(service.generation > oldGeneration)
    assert.equal(service.pendingAcks.size, 0)
    await db.transaction('r', db.pendingMessages, async () => {})
    assert.equal((await offlineStore.getPendingMessages('42'))[0].status, 'sending')

    const liveWire = subscribedTransport(service)
    let publishedRetry
    const retryPublished = new Promise(resolve => { publishedRetry = resolve })
    liveWire.transport.onPublish = publishedRetry
    const retry = service.sendMessage(7, 42, 'reconnect body', 'text', null, null, 'reconnect-client')
    await retryPublished
    const entry = [...service.pendingAcks.values()][0]
    await oldWire.receive(ack({ author: user, clientMsgId: 'reconnect-client' }))
    assert.equal([...service.pendingAcks.values()][0], entry)
    assert.equal(messageStore.getMessages(7)[0].id, 'temp-reconnect')
    await liveWire.receive(ack({ author: user, clientMsgId: 'reconnect-client' }))
    assert.equal((await retry.promise).serverMsgId, 101)
    assert.equal(service.pendingAcks.size, 0)
  } finally { service.disconnect() }
})

test('an old account subscription cannot mutate the new account store or either account outbox', async () => {
  const { userStore, messageStore, db } = await accountFixture()
  messageStore.setMessages(7, [{ id: 'temp-account-A', chatId: 7, author: user, senderId: 42,
    clientMsgId: 'account-client', content: 'A body', status: 'sending' }])
  const service = new WebSocketService()
  const wire = subscribedTransport(service)
  let notifyPublished
  const published = new Promise(resolve => { notifyPublished = resolve })
  wire.transport.onPublish = notifyPublished
  try {
    const first = service.sendMessage(7, 42, 'A body', 'text', null, null, 'account-client')
    const outcome = assert.rejects(first.promise, /Disconnected/)
    await published
    userStore.currentUser = { id: 99 }
    messageStore.setMessages(7, [{ id: 'temp-account-B', chatId: 7, author: { type: 'USER', id: '99' }, senderId: 99,
      clientMsgId: 'account-client', content: 'B body', status: 'sending' }])
    await offlineStore.queuePendingMessage({ chatId: 7, senderId: 99, clientMsgId: 'account-client', content: 'B body', messageType: 'text' }, '99')
    await wire.receive(ack({ author: user, clientMsgId: 'account-client' }))
    assert.equal(messageStore.getMessages(7)[0].id, 'temp-account-B')
    assert.equal((await offlineStore.getPendingMessages('99'))[0].status, 'pending')
    assert.equal(service.pendingAcks.size, 1)
    service.disconnect()
    await outcome
    assert.equal((await offlineStore.getPendingMessages('99'))[0].content, 'B body')
    setCacheOwner('42')
    await db.transaction('r', db.pendingMessages, async () => {})
    assert.equal((await offlineStore.getPendingMessages('42'))[0].content, 'A body')
    assert.equal((await offlineStore.getPendingMessages('42'))[0].status, 'sending')
  } finally { setCacheOwner('99'); service.disconnect() }
})

test('ordinary send rejects a conflicting queued AGENT payload without publishing or changing it', async () => {
  const { db } = await accountFixture()
  const row = { ownerId: '42', chatId: 7, author: agent, senderId: null, content: 'AGENT stored',
    messageType: 'text', clientMsgId: 'no-agent-send', status: 'pending' }
  await db.pendingMessages.add(row)
  const service = new WebSocketService()
  const wire = subscribedTransport(service)
  try {
    await assert.rejects(service.sendMessage(7, 42, 'USER draft', 'text', null, null, 'no-agent-send').promise, /identity conflict/)
    assert.equal(wire.published.length, 0)
    assert.equal(service.pendingAcks.size, 0)
    const [saved] = await db.pendingMessages.toArray()
    assert.equal(saved.content, 'AGENT stored')
    assert.equal(saved.status, 'pending')
    assert.deepEqual(saved.author, agent)
  } finally { service.disconnect() }
})

// SOURCE03_ACK_REGRESSIONS_BEGIN — SOURCE_ONLY / NOT RUN; existing cases/assertions remain.
function source03Deferred() {
  let resolve
  const promise = new Promise(done => { resolve = done })
  return { promise, resolve }
}
async function source03AckFixture(cached = null) {
  const state = await accountFixture(), waiting = pendingFixture(), receipts = []
  waiting.transport.deactivate = () => {}
  const entry = waiting.service.pendingAcks.get(waiting.key)
  entry.resolve = value => receipts.push(value)
  state.messageStore.setMessages(7, [{ id: 'temp-source03', chatId: 7, senderId: 42, author: user,
    clientMsgId: 'client-1', content: 'USER pending', revision: 9, status: 'sending' }])
  await state.db.pendingMessages.add({ ownerId: '42', chatId: 7, senderId: 42, author: user,
    clientMsgId: 'client-1', content: 'USER pending', messageType: 'text', status: 'sending' })
  if (cached) await state.db.messages.add(cached)
  return { ...state, ...waiting, entry, receipts }
}

test('SOURCE03 nonfatal canonical identity conflict cannot mutate memory, resolve or clear pending/outbox', async () => {
  const f = await source03AckFixture({ id: 101, chatId: 7, author: agent, senderId: null,
    clientMsgId: 'client-1', content: 'cached canonical AGENT', revision: 30, sequenceNumber: 8 })
  const memory = JSON.parse(JSON.stringify(f.messageStore.getMessages(7))), cache = await f.db.messages.toArray(), queue = await f.db.pendingMessages.toArray()
  try {
    await assert.rejects(f.service.handleMessageAck(ack({ author: user })), /identity conflict/)
    assert.deepEqual(f.messageStore.getMessages(7), memory); assert.deepEqual(await f.db.messages.toArray(), cache)
    assert.deepEqual(await f.db.pendingMessages.toArray(), queue); assert.deepEqual(f.receipts, [])
    assert.equal(f.service.pendingAcks.get(f.key), f.entry); assert.equal(f.entry.timeout, null)
    assert.equal(offlineStore.isAvailable(), true)
  } finally { f.service.disconnect() }
})

test('SOURCE03 ACK consumes actual accepted newer canonical data and settles the original server receipt once', async t => {
  const f = await source03AckFixture({ id: 101, chatId: 7, author: user, senderId: 42, clientMsgId: 'client-1',
    content: 'canonical newer', revision: 30, sequenceNumber: 8, status: 'delivered', failed: false })
  const save = t.mock.method(offlineStore, 'saveMessage')
  try {
    await f.service.handleMessageAck(ack({ author: user }))
    const [row] = f.messageStore.getMessages(7)
    assert.equal(row.id, 101); assert.equal(row.content, 'canonical newer'); assert.equal(row.revision, 30)
    assert.equal(row.status, 'delivered'); assert.equal(row.failed, false)
    assert.deepEqual(f.receipts, [{ serverMsgId: 101, chatId: 7, sequenceNumber: 8, author: user }])
    assert.equal(f.service.pendingAcks.size, 0); assert.deepEqual(await f.db.pendingMessages.toArray(), [])
    assert.equal(save.mock.callCount(), 0)
    await f.service.handleMessageAck(ack({ author: user }))
    assert.equal(f.receipts.length, 1)
  } finally { f.service.disconnect() }
})

test('SOURCE03 healthy undefined/null acceptance is not fatal and cannot settle a matching ACK', async t => {
  let result
  t.mock.method(offlineStore, 'acceptMessage', async () => result)
  for (result of [undefined, null]) {
    const f = await source03AckFixture(), queue = await f.db.pendingMessages.toArray()
    try {
      await assert.rejects(f.service.handleMessageAck(ack({ author: user })), /canonical acceptance missing/)
      assert.equal(f.messageStore.getMessages(7)[0].id, 'temp-source03'); assert.deepEqual(f.receipts, [])
      assert.equal(f.service.pendingAcks.get(f.key), f.entry); assert.deepEqual(await f.db.pendingMessages.toArray(), queue)
      assert.equal(offlineStore.isAvailable(), true)
    } finally { f.service.disconnect() }
  }
})

test('SOURCE03 raw explicit null/undefined author never becomes USER and only absent author retains legacy compatibility', async t => {
  const f = await source03AckFixture(), accept = t.mock.method(offlineStore, 'acceptMessage')
  try {
    for (const author of [null, undefined, { type: 'BOT', id: '42' }]) {
      await f.service.handleMessageAck(ack({ author }))
      assert.equal(f.messageStore.getMessages(7)[0].id, 'temp-source03'); assert.equal(f.service.pendingAcks.get(f.key), f.entry)
    }
    assert.equal(accept.mock.callCount(), 0); assert.deepEqual(f.receipts, [])
    await f.service.handleMessageAck(ack({ includeAuthor: false }))
    assert.equal(f.messageStore.getMessages(7)[0].id, 101); assert.equal(f.receipts.length, 1)
  } finally { f.service.disconnect() }
})

test('SOURCE03 account/transport/generation/entry/reference changes after actual canonical commit discard the old ACK', async t => {
  const accept = offlineStore.acceptMessage
  for (const reason of ['account', 'token', 'transport', 'generation', 'entry', 'memory']) await t.test(reason, async t => {
    const f = await source03AckFixture(), entered = source03Deferred(), held = source03Deferred()
    t.mock.method(offlineStore, 'acceptMessage', async function (...args) {
      const canonical = await accept.apply(this, args)
      entered.resolve(); await held.promise; return canonical
    })
    try {
      const handling = f.service.handleMessageAck(ack({ author: user })); await entered.promise
      assert.equal(f.messageStore.getMessages(7)[0].id, 'temp-source03'); assert.deepEqual(f.receipts, [])
      let currentEntry = f.entry
      if (reason === 'account') f.userStore.currentUser = { id: 99 }
      if (reason === 'token') f.userStore.token = 'SOURCE03 synthetic changed token'
      if (reason === 'transport') f.service.client = { deactivate() {} }
      if (reason === 'generation') f.service.generation++
      if (reason === 'entry') { currentEntry = { ...f.entry, resolve() { throw new Error('Old ACK cannot resolve a new retry') } }; f.service.pendingAcks.set(f.key, currentEntry) }
      if (reason === 'memory') f.messageStore.setMessages(7, [{ id: 'temp-replacement', chatId: 7, author: user,
        senderId: 42, clientMsgId: 'client-1', content: 'replacement', revision: 40, status: 'sending' }])
      held.resolve(); await handling
      assert.deepEqual(f.receipts, []); assert.equal(f.service.pendingAcks.get(f.key), currentEntry)
      if (reason === 'memory') assert.equal(f.messageStore.getMessages(7)[0].id, 'temp-replacement')
      else assert.equal(f.messageStore.getMessages(7).some(row => row.id === 101), false)
      assert.equal((await f.db.pendingMessages.toArray()).length, 1)
    } finally { held.resolve(); f.service.disconnect() }
  })
})

test('SOURCE03 queue maintenance failure cannot negate an accepted server ACK or claim deletion', async t => {
  const f = await source03AckFixture(), queue = await f.db.pendingMessages.toArray()
  t.mock.method(offlineStore, 'acknowledgePending', async () => { throw new Error('SOURCE03 synthetic queue maintenance failure') })
  try {
    // M3_ACK_QUEUE_CURRENTNESS_NEW_PIN_SOURCE03_20261220_REJECT_PHASE_BEGIN
    await assert.rejects(f.service.handleMessageAck(ack({ author: user })), /synthetic queue maintenance failure/)
    assert.equal(f.messageStore.getMessages(7)[0].id, 'temp-source03')
    assert.equal(f.messageStore.getMessages(7)[0].status, 'sending')
    assert.equal(f.service.pendingAcks.get(f.key), f.entry); assert.equal(f.entry.timeout, null)
    assert.deepEqual(f.receipts, []); assert.deepEqual(await f.db.pendingMessages.toArray(), queue)
    assert.equal((await f.db.messages.toArray())[0].id, 101); assert.equal(offlineStore.isAvailable(), true)
    // An explicit test retry retains the typed identity; production adds no automatic retry.
    t.mock.method(offlineStore, 'acknowledgePending', async () => false)
    // M3_ACK_QUEUE_CURRENTNESS_NEW_PIN_SOURCE03_20261220_REJECT_PHASE_END
    await f.service.handleMessageAck(ack({ author: user }))
    assert.equal(f.messageStore.getMessages(7)[0].id, 101); assert.equal(f.messageStore.getMessages(7)[0].status, 'sent')
    assert.equal(f.receipts.length, 1); assert.equal(f.service.pendingAcks.size, 0)
    assert.deepEqual(await f.db.pendingMessages.toArray(), queue); assert.equal(offlineStore.isAvailable(), true)
    assert.deepEqual(Object.keys(f.receipts[0]).sort(), ['author', 'chatId', 'sequenceNumber', 'serverMsgId'])
  } finally { f.service.disconnect() }
})

test('SOURCE03 pending remains unsettled while real persistent queue cleanup is still awaited', async t => {
  const f = await source03AckFixture(), entered = source03Deferred(), held = source03Deferred(), acknowledge = offlineStore.acknowledgePending
  t.mock.method(offlineStore, 'acknowledgePending', async function (...args) { entered.resolve(); await held.promise; return acknowledge.apply(this, args) })
  try {
    const handling = f.service.handleMessageAck(ack({ author: user })); await entered.promise
    // M3_ACK_QUEUE_CURRENTNESS_NEW_PIN_SOURCE03_20261220_HOLD_PHASE: positive memory assertion moves after queue completion.
    assert.equal(f.messageStore.getMessages(7)[0].id, 'temp-source03'); assert.equal(f.service.pendingAcks.get(f.key), f.entry)
    assert.deepEqual(f.receipts, []); assert.equal((await f.db.pendingMessages.toArray()).length, 1)
    held.resolve(); await handling
    assert.equal(f.messageStore.getMessages(7)[0].id, 101)
    assert.equal(f.receipts.length, 1); assert.equal(f.service.pendingAcks.size, 0); assert.deepEqual(await f.db.pendingMessages.toArray(), [])
  } finally { held.resolve(); f.service.disconnect() }
})
// SOURCE03_ACK_REGRESSIONS_END

// M3_ACK_QUEUE_CURRENTNESS_NEW_PIN_SOURCE03_20261220_ACK_TESTS_BEGIN — SOURCE_ONLY / NOT RUN.
test('new pin healthy undefined/null queue result cannot mutate memory or settle an accepted server ACK', async t => {
  let result
  t.mock.method(offlineStore, 'acknowledgePending', async () => result)
  for (result of [undefined, null]) {
    const f = await source03AckFixture(), memory = JSON.stringify(f.messageStore.getMessages(7)), queue = await f.db.pendingMessages.toArray()
    try {
      await assert.rejects(f.service.handleMessageAck(ack({ author: user })), /ACK queue (result missing|result invalid)/)
      assert.equal(JSON.stringify(f.messageStore.getMessages(7)), memory); assert.deepEqual(f.receipts, [])
      assert.equal(f.service.pendingAcks.get(f.key), f.entry); assert.equal(f.entry.timeout, null)
      assert.deepEqual(await f.db.pendingMessages.toArray(), queue)
      assert.equal((await f.db.messages.toArray())[0].id, 101); assert.equal(offlineStore.isAvailable(), true)
    } finally { f.service.disconnect() }
  }
})

test('new pin actual unmatched queue false permits the canonical ACK without deleting a different typed/chat row', async t => {
  const f = await source03AckFixture()
  await f.db.pendingMessages.clear()
  await f.db.pendingMessages.add({ ownerId: '42', chatId: 8, author: agent, senderId: null,
    clientMsgId: 'client-1', content: 'unmatched AGENT queue', status: 'pending' })
  const queue = await f.db.pendingMessages.toArray(), acknowledge = t.mock.method(offlineStore, 'acknowledgePending')
  try {
    await f.service.handleMessageAck(ack({ author: user }))
    assert.equal(acknowledge.mock.callCount(), 1); assert.equal(await acknowledge.mock.calls[0].result, false)
    assert.equal(typeof acknowledge.mock.calls[0].arguments[1], 'function')
    assert.equal(f.messageStore.getMessages(7)[0].id, 101); assert.equal(f.receipts.length, 1)
    assert.equal(f.service.pendingAcks.size, 0); assert.deepEqual(await f.db.pendingMessages.toArray(), queue)
    assert.deepEqual(f.receipts[0], { serverMsgId: 101, chatId: 7, sequenceNumber: 8, author: user })
  } finally { f.service.disconnect() }
})

test('new pin nonfatal second-delete rejection rolls back the queue transaction but not the earlier canonical transaction', async t => {
  const f = await source03AckFixture()
  await f.db.pendingMessages.add({ ownerId: '42', chatId: 7, author: user, senderId: 42,
    clientMsgId: 'client-1', content: 'second exact queue row', status: 'sending' })
  const queue = await f.db.pendingMessages.toArray(), memory = JSON.stringify(f.messageStore.getMessages(7)), remove = f.db.pendingMessages.delete
  let deletes = 0
  t.mock.method(f.db.pendingMessages, 'delete', async function (...args) {
    if (++deletes === 2) throw new Error('new pin synthetic nonfatal queue delete rejection')
    return remove.apply(this, args)
  })
  try {
    await assert.rejects(f.service.handleMessageAck(ack({ author: user })), /synthetic nonfatal queue delete rejection/)
    assert.equal(deletes, 2); assert.deepEqual(await f.db.pendingMessages.toArray(), queue)
    assert.equal(JSON.stringify(f.messageStore.getMessages(7)), memory); assert.deepEqual(f.receipts, [])
    assert.equal(f.service.pendingAcks.get(f.key), f.entry); assert.equal(f.entry.timeout, null)
    assert.equal((await f.db.messages.toArray())[0].id, 101); assert.equal(offlineStore.isAvailable(), true)
  } finally { f.service.disconnect() }
})

test('new pin queue-internal late owner and composed context checks throw with full queue rollback before memory', async t => {
  for (const [phase, reason] of [
    ['toArray', 'owner'], ['toArray', 'chat-generation'], ['toArray', 'token'],
    ['delete-1', 'array'], ['delete-1', 'entry'], ['delete-1', 'timeout'],
    ['delete-2', 'owner'], ['delete-2', 'chat-generation'], ['delete-2', 'transport'], ['delete-2', 'generation']
  ]) await t.test(`${phase}/${reason}`, async t => {
    const f = await source03AckFixture(), entered = source03Deferred(), held = source03Deferred()
    await f.db.pendingMessages.add({ ownerId: '42', chatId: 7, author: user, senderId: 42,
      clientMsgId: 'client-1', content: 'second exact queue row', status: 'sending' })
    await f.db.pendingMessages.add({ ownerId: '42', chatId: 7, author: agent, senderId: null,
      clientMsgId: 'client-1', content: 'unmatched AGENT row', status: 'pending' })
    const queue = await f.db.pendingMessages.toArray(), table = f.db.pendingMessages, scan = table.toArray, remove = table.delete
    const timer = {}; f.entry.timeout = timer
    const clear = t.mock.method(globalThis, 'clearTimeout')
    t.mock.method(offlineStore, 'clearChatMessages', async () => true)
    let deletes = 0
    t.mock.method(table, 'toArray', async function (...args) {
      const rows = await scan.apply(this, args)
      if (phase === 'toArray') { entered.resolve(); await held.promise }
      return rows
    })
    t.mock.method(table, 'delete', async function (...args) {
      const result = await remove.apply(this, args)
      if (`delete-${++deletes}` === phase) { entered.resolve(); await held.promise }
      return result
    })
    const handling = f.service.handleMessageAck(ack({ author: user }))
    const rejected = assert.rejects(handling, /Pending ACK context changed|Account changed/)
    try {
      await entered.promise
      assert.equal(f.messageStore.getMessages(7)[0].id, 'temp-source03')
      assert.deepEqual(f.receipts, []); assert.equal(f.service.pendingAcks.get(f.key), f.entry)
      assert.equal(clear.mock.calls.filter(call => call.arguments[0] === timer).length, 0)
      const original = f.messageStore.messages[7]
      if (reason === 'owner') setCacheOwner('99')
      if (reason === 'chat-generation') { f.messageStore.clearMessages(7); f.messageStore.messages[7] = original }
      if (reason === 'array') f.messageStore.messages[7] = [...original]
      if (reason === 'token') f.userStore.token = 'new pin source-only changed token'
      if (reason === 'transport') f.service.client = { deactivate() {} }
      if (reason === 'generation') f.service.generation++
      if (reason === 'entry') f.service.pendingAcks.set(f.key, { ...f.entry, timeout: null,
        resolve() { throw new Error('Old queue phase cannot settle a replacement pending entry') } })
      if (reason === 'timeout') assert.equal(expirePendingAck(f.service.pendingAcks, f.key, f.entry, {
        currentUserId: 42, generation: f.service.generation, transport: f.service.client
      }), true)
      const memory = JSON.stringify(f.messageStore.getMessages(7)), active = f.service.pendingAcks.get(f.key)
      const cleared = clear.mock.calls.filter(call => call.arguments[0] === timer).length
      held.resolve(); await rejected
      assert.equal(JSON.stringify(f.messageStore.getMessages(7)), memory); assert.deepEqual(f.receipts, [])
      assert.equal(f.service.pendingAcks.get(f.key), active)
      assert.equal(clear.mock.calls.filter(call => call.arguments[0] === timer).length, cleared)
      assert.deepEqual(await scan.call(table), queue)
      assert.equal((await f.db.messages.toArray())[0].id, 101); assert.equal(offlineStore.isAvailable(), true)
    } finally { held.resolve(); await handling.catch(() => {}); setCacheOwner('42'); f.service.disconnect() }
  })
})
// M3_ACK_QUEUE_CURRENTNESS_NEW_PIN_SOURCE03_20261220_ACK_TESTS_END

test('edit previews preserve typed AGENT identity, other chats, newer snapshots and newer pending tails', async () => {
  const { messageStore, chatStore } = await accountFixture()
  const createdAt = '2026-12-18T00:00:20.000Z'
  const later = '2026-12-18T00:00:21.000Z'
  chatStore.chats.push({ id: 7, type: 'GROUP', lastMessage: 'agent original', lastMessageTime: createdAt, unreadCount: 4 },
    { id: 8, type: 'GROUP', lastMessage: 'other chat', lastMessageTime: later, unreadCount: 2 })
  const base = { id: 801, chatId: 7, senderId: null, author: agent, content: 'agent original',
    createdAt, sequenceNumber: 10, revision: 20, clientMsgId: 'agent-preview' }
  messageStore.setMessages(7, [base])
  const service = new WebSocketService()
  service.handleMessageUpdated({ payload: { ...base, chatId: '7', id: '801', content: 'agent edited', revision: 21 } })
  assert.equal(messageStore.getMessages(7)[0].content, 'agent edited')
  assert.deepEqual(messageStore.getMessages(7)[0].author, agent)
  assert.equal(messageStore.getMessages(7)[0].isSelf, false)
  assert.equal(chatStore.chats[0].lastMessage, 'agent edited')
  assert.equal(chatStore.chats[0].lastMessageTime, createdAt)
  assert.equal(chatStore.chats[0].unreadCount, 4)
  assert.equal(chatStore.chats[1].lastMessage, 'other chat')
  assert.equal(chatStore.chats[1].unreadCount, 2)
  service.handleMessageUpdated({ payload: { ...base, author: user, content: 'wrong USER namespace', revision: 22 } })
  assert.deepEqual(messageStore.getMessages(7)[0].author, agent)
  assert.equal(chatStore.chats[0].lastMessage, 'agent edited')

  chatStore.chats[0].lastMessage = 'newer local draft'
  // The cached pending tail must win even before preview time catches up.
  chatStore.chats[0].lastMessageTime = createdAt
  messageStore.setMessages(7, [{ ...base, content: 'agent edited', revision: 21 },
    { id: 'temp-newer', chatId: 7, author: user, senderId: 42, content: 'newer local draft', timestamp: later }])
  service.handleMessageUpdated({ payload: { ...base, content: 'old cached tail edited', revision: 22 } })
  assert.equal(messageStore.getMessages(7)[0].content, 'old cached tail edited')
  assert.equal(chatStore.chats[0].lastMessage, 'newer local draft')

  messageStore.setMessages(7, [{ ...base, content: 'old cached tail edited', revision: 22 }])
  chatStore.chats[0].lastMessage = 'newer server snapshot'
  chatStore.chats[0].lastMessageTime = later
  service.handleMessageUpdated({ payload: { ...base, content: 'cached window edited', revision: 23 } })
  assert.equal(messageStore.getMessages(7)[0].content, 'cached window edited')
  assert.equal(chatStore.chats[0].lastMessage, 'newer server snapshot')
  assert.equal(chatStore.chats[0].lastMessageTime, later)
  assert.equal(chatStore.chats[0].unreadCount, 4)
})

test('real CHAT_MESSAGE preserves unknown author presence in replies and cache, while absent author still reconciles USER', async t => {
  const { messageStore, chatStore, db } = await accountFixture()
  t.mock.method(apiClient, 'post', async () => ({ data: {} }))
  t.mock.method(apiClient, 'put', async () => ({ data: {} }))
  const createdAt = '2026-12-18T00:01:00.000Z'
  chatStore.chats.push({ id: 7, type: 'GROUP', lastMessage: '', lastMessageTime: createdAt, unreadCount: 0 })
  chatStore.selectedChatId = 7
  const service = new WebSocketService()
  const authors = [null, undefined]
  const assertUnknown = (row, author) => {
    assert.ok(row)
    for (const message of [row, row.replyToMessage]) {
      assert.ok(message)
      assert.equal(Object.hasOwn(message, 'author'), true)
      assert.equal(message.author, author)
      assert.equal(message.isSelf, false)
      assert.equal(message.canEdit, false)
      assert.equal(message.canRecall, false)
    }
  }
  for (const [index, author] of authors.entries()) {
    const id = 901 + index
    await service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
      id, chatId: 7, senderId: 42, author, clientMsgId: `unknown-${id}`, content: 'unknown',
      messageType: 'TEXT', createdAt, canEdit: true, canRecall: true,
      replyToMessage: { id: 800 + index, senderId: 42, author, isSelf: true, canEdit: true, canRecall: true }
    } })
    assertUnknown(messageStore.getMessages(7).find(message => message.id === id), author)
  }
  const cached = await db.messages.toArray()
  assert.equal(cached.length, 2)
  for (const [index, author] of authors.entries()) {
    assertUnknown(cached.find(message => message.id === 901 + index), author)
  }
  messageStore.setMessages(7, cached.map(message => ({ ...message, isSelf: true, canEdit: true, canRecall: true,
    replyToMessage: { ...message.replyToMessage, isSelf: true, canEdit: true, canRecall: true } })))
  for (const [index, author] of authors.entries()) {
    assertUnknown(messageStore.getMessages(7).find(message => message.id === 901 + index), author)
  }
  messageStore.addMessage(7, { id: 'temp-legacy-presence', chatId: 7, senderId: 42,
    clientMsgId: 'legacy-presence', content: 'USER', status: 'sending' })
  await offlineStore.saveMessage({ id: 'temp-legacy-presence', chatId: 7, senderId: 42,
    clientMsgId: 'legacy-presence', content: 'USER', status: 'sending' })
  await service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
    id: 903, chatId: 7, senderId: 42, clientMsgId: 'legacy-presence', content: 'USER',
    messageType: 'TEXT', createdAt, canEdit: true, canRecall: true
  } })
  const legacy = messageStore.getMessages(7).filter(message => message.clientMsgId === 'legacy-presence')
  assert.equal(legacy.length, 1)
  assert.equal(legacy[0].id, 903)
  assert.deepEqual(legacy[0].author, user)
  assert.equal(legacy[0].isSelf, true)
  assert.equal(legacy[0].canEdit, true)
  assert.equal(legacy[0].canRecall, true)
  const cachedLegacy = await db.messages.where('clientMsgId').equals('legacy-presence').toArray()
  assert.equal(cachedLegacy.length, 1)
  assert.equal(cachedLegacy[0].id, 903)
})

test('real CHAT_MESSAGE cannot replace known ids or client ids, cached messages, or pending queues with unknown authors', async t => {
  const { messageStore, chatStore, db } = await accountFixture()
  const post = t.mock.method(apiClient, 'post', async () => ({ data: {} }))
  t.mock.method(apiClient, 'put', async () => ({ data: {} }))
  chatStore.chats.push({ id: 7, type: 'GROUP', lastMessage: 'known', unreadCount: 0 })
  const known = { id: 911, chatId: 7, senderId: 42, author: { ...agent, providerKey: 'kept' },
    clientMsgId: 'known-agent', content: 'known' }
  messageStore.setMessages(7, [known, { id: 'temp-guard', chatId: 7, senderId: 42, author: user,
    clientMsgId: 'guard-client', content: 'pending USER', status: 'sending' }])
  await offlineStore.saveMessage(known)
  await offlineStore.queuePendingMessage({ chatId: 7, senderId: 42, clientMsgId: 'guard-client',
    content: 'pending USER', messageType: 'text' }, '42')
  const rowsBefore = messageStore.getMessages(7).map(message => ({ ...message, author: { ...message.author } }))
  const cacheBefore = await db.messages.toArray()
  const outboxBefore = await db.pendingMessages.toArray()
  assert.equal(cacheBefore.length, 1)
  assert.equal(outboxBefore.length, 1)
  const { service, key } = pendingFixture({ clientMsgId: 'guard-client' })
  const pending = service.pendingAcks.get(key)
  for (const author of [null, undefined]) {
    await service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
      ...known, id: String(known.id), author, clientMsgId: 'other-client', content: 'wrong same id'
    } })
    await service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
      id: 912, chatId: 7, senderId: 42, author, clientMsgId: 'guard-client', content: 'wrong client id'
    } })
  }
  await service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
    ...known, author: user, content: 'wrong valid actor at loaded server id'
  } })
  assert.deepEqual(messageStore.getMessages(7), rowsBefore)
  assert.deepEqual(await db.messages.toArray(), cacheBefore)
  assert.deepEqual(await db.pendingMessages.toArray(), outboxBefore)
  assert.equal(service.pendingAcks.get(key), pending)
  assert.equal(service.pendingAcks.size, 1)
  assert.equal(chatStore.chats[0].lastMessage, 'known')
  assert.equal(chatStore.chats[0].unreadCount, 0)
  assert.equal(post.mock.callCount(), 0)
})

test('real CHAT_MESSAGE cache-only identity conflicts leave every memory/chat/queue/receipt effect untouched', async t => {
  const { messageStore, chatStore, db } = await accountFixture()
  const known = { id: 1001, chatId: 7, senderId: 42, author: user, clientMsgId: 'cache-only-client',
    content: 'cached known', messageType: 'TEXT', revision: 5, createdAt: '2026-12-18T00:02:00.000Z' }
  await offlineStore.saveMessage(known)
  await offlineStore.queuePendingMessage({ chatId: 7, senderId: 42, clientMsgId: 'cache-only-client',
    content: 'queued USER', messageType: 'text' }, '42')
  chatStore.chats.push({ id: 8, type: 'GROUP', lastMessage: 'other chat', unreadCount: 4 })
  chatStore.selectedChatId = 8
  const { service, key } = pendingFixture({ clientMsgId: 'cache-only-client' })
  const pending = service.pendingAcks.get(key)
  const memoryBefore = JSON.stringify(messageStore.$state)
  const chatsBefore = JSON.stringify(chatStore.$state)
  const cacheBefore = await db.messages.toArray()
  const outboxBefore = await db.pendingMessages.toArray()
  assert.equal(messageStore.getMessages(7).length, 0)
  assert.equal(cacheBefore.length, 1)
  assert.equal(outboxBefore.length, 1)
  const assertNoEffects = observeChatMessageEffects(t, messageStore, chatStore)
  const conflicts = [
    ...[null, undefined].map(author => ({ ...known, author })),
    { ...known, author: agent },
    { ...known, id: 1002, author: null },
    { ...known, id: 1002, author: user }
  ]
  for (const payload of conflicts) {
    await assert.rejects(service.handleChatMessage({ type: 'CHAT_MESSAGE', payload }), /Message identity conflict/)
    assertNoEffects()
    assert.equal(JSON.stringify(messageStore.$state), memoryBefore)
    assert.equal(JSON.stringify(chatStore.$state), chatsBefore)
    assert.deepEqual(await db.messages.toArray(), cacheBefore)
    assert.deepEqual(await db.pendingMessages.toArray(), outboxBefore)
    assert.equal(service.pendingAcks.get(key), pending)
    assert.equal(service.pendingAcks.size, 1)
  }
})

test('real CHAT_MESSAGE publishes the accepted cached newer row, never the stale incoming DTO', async t => {
  const { messageStore, chatStore, db } = await accountFixture()
  const post = t.mock.method(apiClient, 'post', async () => ({ data: {} }))
  const put = t.mock.method(apiClient, 'put', async () => ({ data: {} }))
  const latest = { id: 1011, chatId: 7, senderId: 42, author: { ...agent, providerKey: 'cached provider' },
    clientMsgId: 'cached-newer', content: 'cached newer', messageType: 'TEXT', senderNickname: 'Cached Agent',
    revision: 10, sequenceNumber: 20, createdAt: '2026-12-18T00:03:00.000Z', isSelf: true, canEdit: true, canRecall: true }
  await offlineStore.saveMessage(latest)
  const cacheBefore = await db.messages.toArray()
  chatStore.chats.push({ id: 7, type: 'GROUP', lastMessage: 'before', unreadCount: 3 })
  chatStore.selectedChatId = 8
  const service = new WebSocketService()
  await service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
    ...latest, author: { ...agent, providerKey: 'stale provider' }, content: 'stale incoming',
    senderNickname: 'Stale Agent', revision: 9, sequenceNumber: 19, createdAt: '2026-12-18T00:02:00.000Z'
  } })
  const [message] = messageStore.getMessages(7)
  assert.equal(messageStore.getMessages(7).length, 1)
  assert.equal(message.content, latest.content)
  assert.equal(message.revision, 10)
  assert.equal(message.sequenceNumber, 20)
  assert.equal(message.createdAt, latest.createdAt)
  assert.equal(message.timestamp, latest.createdAt)
  assert.equal(message.type, 'TEXT')
  assert.equal(message.senderName, 'Cached Agent')
  assert.deepEqual(message.author, latest.author)
  assert.equal(message.isSelf, false)
  assert.equal(message.canEdit, false)
  assert.equal(message.canRecall, false)
  assert.equal(chatStore.chats[0].lastMessage, latest.content)
  assert.equal(chatStore.chats[0].lastMessageTime, latest.createdAt)
  assert.equal(chatStore.chats[0].unreadCount, 4)
  assert.deepEqual(await db.messages.toArray(), cacheBefore)
  assert.equal(post.mock.callCount(), 1)
  assert.equal(post.mock.calls[0].arguments[0], '/messages/1011/delivered')
  assert.equal(put.mock.callCount(), 0)
})

test('real CHAT_MESSAGE rejects safe numeric/string server-id aliases across valid actors before any effects', async t => {
  const { messageStore, chatStore, db } = await accountFixture()
  chatStore.chats.push({ id: 7, type: 'GROUP', lastMessage: 'unchanged', unreadCount: 2 })
  chatStore.selectedChatId = 8
  const { service, key } = pendingFixture({ clientMsgId: 'alias-numeric', author: user })
  const pending = service.pendingAcks.get(key)
  const assertNoEffects = observeChatMessageEffects(t, messageStore, chatStore)
  const cases = [
    { storedId: 1111, incomingId: '1111', clientMsgId: 'alias-numeric' },
    { storedId: '1112', incomingId: 1112, clientMsgId: 'alias-reverse' }
  ]
  for (const scenario of cases) {
    await db.messages.clear()
    const known = { id: scenario.storedId, chatId: 7, senderId: 42, author: user,
      clientMsgId: scenario.clientMsgId, content: 'cached known', messageType: 'TEXT', revision: 4,
      createdAt: '2026-12-18T00:06:00.000Z' }
    await offlineStore.saveMessage(known)
    await offlineStore.queuePendingMessage({ chatId: 7, senderId: 42, clientMsgId: scenario.clientMsgId,
      content: 'queued USER', messageType: 'text' }, '42')
    const rowsBefore = await db.messages.toArray()
    const queueBefore = await db.pendingMessages.toArray()
    const memoryBefore = JSON.stringify(messageStore.$state)
    const chatsBefore = JSON.stringify(chatStore.$state)
    assert.equal(rowsBefore.length, 1)
    await assert.rejects(service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
      ...known, id: scenario.incomingId, author: agent, content: 'wrong AGENT', revision: 5
    } }), /Message identity conflict/)
    assertNoEffects()
    assert.equal(JSON.stringify(messageStore.$state), memoryBefore)
    assert.equal(JSON.stringify(chatStore.$state), chatsBefore)
    assert.deepEqual(await db.messages.toArray(), rowsBefore)
    assert.deepEqual(await db.pendingMessages.toArray(), queueBefore)
    assert.equal((await db.messages.toArray()).length, 1)
    assert.equal(service.pendingAcks.get(key), pending)
    assert.equal(service.pendingAcks.size, 1)
  }
})

test('real CHAT_MESSAGE merges both safe numeric/string id forms for the same author at a newer revision', async () => {
  const { messageStore, chatStore, db } = await accountFixture()
  chatStore.chats.push({ id: 7, type: 'GROUP', lastMessage: '', unreadCount: 0 })
  const cases = [
    { storedId: 1121, incomingId: '1121', clientMsgId: 'alias-same-a' },
    { storedId: '1122', incomingId: 1122, clientMsgId: 'alias-same-b' }
  ]
  for (const scenario of cases) {
    const stored = { id: scenario.storedId, chatId: 7, senderId: 42, author: user,
      clientMsgId: scenario.clientMsgId, content: 'old revision', messageType: 'TEXT', revision: 1,
      createdAt: '2026-12-18T00:07:00.000Z' }
    await offlineStore.saveMessage(stored)
    const service = new WebSocketService()
    await service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
      ...stored, id: scenario.incomingId, content: 'new revision', revision: 2,
      createdAt: '2026-12-18T00:08:00.000Z'
    } })
    const rows = await db.messages.where('clientMsgId').equals(scenario.clientMsgId).toArray()
    assert.equal(rows.length, 1)
    assert.equal(rows[0].id, scenario.incomingId)
    assert.equal(rows[0].content, 'new revision')
    assert.equal(rows[0].revision, 2)
    const messages = messageStore.getMessages(7).filter(message => message.clientMsgId === scenario.clientMsgId)
    assert.equal(messages.length, 1)
    assert.equal(messages[0].id, scenario.incomingId)
    assert.equal(messages[0].content, 'new revision')
    assert.deepEqual(messages[0].author, user)
    await db.messages.where('clientMsgId').equals(scenario.clientMsgId).delete()
  }
})

test('real CHAT_MESSAGE fails closed when both safe numeric/string server-id aliases already exist', async t => {
  const { messageStore, chatStore, db } = await accountFixture()
  chatStore.chats.push({ id: 7, type: 'GROUP', lastMessage: 'unchanged', unreadCount: 3 })
  chatStore.selectedChatId = 8
  const first = { id: 1131, chatId: 7, senderId: 42, author: user, clientMsgId: 'alias-row-a', content: 'first' }
  const second = { id: '1131', chatId: 7, senderId: 42, author: user, clientMsgId: 'alias-row-b', content: 'second' }
  await db.messages.add(first)
  await db.messages.add(second)
  await offlineStore.queuePendingMessage({ chatId: 7, senderId: 42, clientMsgId: 'alias-row-a',
    content: 'queued USER', messageType: 'text' }, '42')
  const rowsBefore = await db.messages.toArray()
  const queueBefore = await db.pendingMessages.toArray()
  const memoryBefore = JSON.stringify(messageStore.$state)
  const chatsBefore = JSON.stringify(chatStore.$state)
  const assertNoEffects = observeChatMessageEffects(t, messageStore, chatStore)
  const { service, key } = pendingFixture({ clientMsgId: 'alias-row-a', author: user })
  const pending = service.pendingAcks.get(key)
  await assert.rejects(service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
    ...first, author: user, content: 'ambiguous alias update', revision: 2
  } }), /ambiguous numeric server id aliases/)
  assertNoEffects()
  assert.equal(JSON.stringify(messageStore.$state), memoryBefore)
  assert.equal(JSON.stringify(chatStore.$state), chatsBefore)
  assert.deepEqual(await db.messages.toArray(), rowsBefore)
  assert.equal((await db.messages.toArray()).length, 2)
  assert.deepEqual(await db.pendingMessages.toArray(), queueBefore)
  assert.equal(service.pendingAcks.get(key), pending)
  assert.equal(service.pendingAcks.size, 1)
})

test('real CHAT_MESSAGE rechecks account, generation and transport after actual cache acceptance', async t => {
  const { userStore, messageStore, chatStore, db } = await accountFixture()
  await offlineStore.queuePendingMessage({ chatId: 7, senderId: 42, clientMsgId: 'gate-pending',
    content: 'queued USER', messageType: 'text' }, '42')
  chatStore.chats.push({ id: 8, type: 'GROUP', lastMessage: 'unchanged', unreadCount: 2 })
  const { service, key } = pendingFixture({ clientMsgId: 'gate-pending' })
  const pending = service.pendingAcks.get(key)
  const memoryBefore = JSON.stringify(messageStore.$state)
  const chatsBefore = JSON.stringify(chatStore.$state)
  const outboxBefore = await db.pendingMessages.toArray()
  const assertNoEffects = observeChatMessageEffects(t, messageStore, chatStore)
  const acceptMessage = offlineStore.acceptMessage
  let invalidate = () => {}
  t.mock.method(offlineStore, 'acceptMessage', async (message, ownerId) => {
    const accepted = await acceptMessage.call(offlineStore, message, ownerId)
    invalidate()
    return accepted
  })
  const invalidations = [
    () => { userStore.currentUser = { id: 99 }; setCacheOwner('99') },
    () => { service.generation++ },
    () => { service.client = {} }
  ]
  for (const [index, change] of invalidations.entries()) {
    invalidate = change
    await service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
      id: 1021 + index, chatId: 7, senderId: 42, author: agent, clientMsgId: `gate-${index}`,
      content: 'accepted but stale context', messageType: 'TEXT', createdAt: '2026-12-18T00:04:00.000Z'
    } })
    assertNoEffects()
    assert.equal(JSON.stringify(messageStore.$state), memoryBefore)
    assert.equal(JSON.stringify(chatStore.$state), chatsBefore)
    assert.deepEqual(await db.pendingMessages.toArray(), outboxBefore)
    assert.equal(service.pendingAcks.get(key), pending)
    assert.equal(service.pendingAcks.size, 1)
    assert.equal((await db.messages.toArray()).length, index + 1)
    userStore.currentUser = { id: 42 }
    setCacheOwner('42')
  }
})

// CANONICAL_ORDINARY_MIN1P1T_REGRESSIONS_BEGIN — SOURCE_ONLY / NOT RUN; old fatal cases stay LAST.
test('ordinary canonical versions, missing raw metadata and valid namespaces retain their original compatibility', async t => {
  for (const name of ['unversioned different body', 'known lower revision', 'cached newer', 'same body',
    'no original array', 'cached client', 'cached id', 'UNKNOWN', 'AGENT null sender']) await t.test(name, async t => {
    const { messageStore, chatStore, db } = await accountFixture()
    const { service, transport, key } = pendingFixture({ clientMsgId: 'ordinary-c' }); transport.deactivate = () => {}
    t.after(() => service.disconnect())
    const pending = service.pendingAcks.get(key)
    const payload = { id: 1401, chatId: 7, senderId: 42, author: user, clientMsgId: 'ordinary-c',
      content: 'wire old', messageType: 'TEXT', revision: 9, sequenceNumber: 8, canEdit: true, canRecall: true }
    const cached = { ...payload, content: 'canonical', revision: '900719925474099312346',
      sequenceNumber: '900719925474099398765', status: 'delivered', author: { ...user, displayName: 'Canonical USER' } }
    const live = { ...payload, id: 'temp-ordinary', content: 'local', type: 'TEXT', status: 'sending' }
    if (name === 'unversioned different body') {
      live.id = 1401; live.content = 'newer live'; live.revision = 30; live.status = 'delivered'
      payload.content = cached.content = 'old'; delete payload.revision; delete cached.revision
    }
    if (name === 'known lower revision') { live.id = 1401; live.revision = '900719925474099312347' }
    if (name === 'same body') {
      live.id = 1401; live.content = payload.content = cached.content = 'same body'
      live.revision = '900719925474099312347'; live.status = 'delivered'
      delete payload.revision; delete cached.revision
    }
    if (name === 'cached client') delete payload.clientMsgId
    if (name === 'cached id') delete payload.id
    if (name === 'UNKNOWN') { payload.author = cached.author = null }
    if (name === 'AGENT null sender') { payload.author = cached.author = agent; payload.senderId = cached.senderId = null }
    if (!['no original array', 'UNKNOWN', 'AGENT null sender'].includes(name)) messageStore.setMessages(7, [live])
    else assert.equal(messageStore.messages[7], undefined)
    chatStore.chats.push({ id: 7, type: 'GROUP', lastMessage: 'before', unreadCount: 0 }); chatStore.selectedChatId = 8
    await db.messages.add(cached)
    await offlineStore.queuePendingMessage({ chatId: 7, senderId: 42, clientMsgId: 'ordinary-c', content: 'pending', messageType: 'text' }, '42')
    const memoryBefore = JSON.stringify(messageStore.$state), chatsBefore = JSON.stringify(chatStore.$state), queue = await db.pendingMessages.toArray()
    const assertNoEffects = ['unversioned different body', 'known lower revision'].includes(name)
      ? observeChatMessageEffects(t, messageStore, chatStore) : null
    if (!assertNoEffects) for (const method of ['get', 'post', 'put']) t.mock.method(apiClient, method, async () => ({ data: [] }))
    const save = t.mock.method(offlineStore, 'saveMessage'), accept = offlineStore.acceptMessage
    let canonical
    t.mock.method(offlineStore, 'acceptMessage', async function (...args) { canonical = await accept.apply(this, args); return canonical })
    const rawBefore = { ...payload, ...(payload.author ? { author: { ...payload.author } } : {}) }
    await service.handleChatMessage({ type: 'CHAT_MESSAGE', payload })
    assert.deepEqual(payload, rawBefore)
    assert.equal(service.pendingAcks.get(key), pending); assert.equal(pending.timeout, null)
    assert.deepEqual(await db.pendingMessages.toArray(), queue); assert.equal(offlineStore.isAvailable(), true)
    if (assertNoEffects) {
      assertNoEffects(); assert.equal(save.mock.callCount(), 0)
      assert.equal(JSON.stringify(messageStore.$state), memoryBefore); assert.equal(JSON.stringify(chatStore.$state), chatsBefore)
      assert.deepEqual(await db.messages.toArray(), [canonical]) // Only cache acceptance committed; no group-atomic claim.
    } else {
      const [row] = messageStore.getMessages(7)
      assert.equal(row.id, 1401); assert.equal(row.content, canonical.content); assert.equal(row.sequenceNumber, canonical.sequenceNumber)
      assert.deepEqual(row.author, canonical.author); assert.equal(row.senderId, canonical.senderId)
      assert.equal(row.revision, name === 'same body' ? live.revision : canonical.revision)
      assert.equal(row.status, 'delivered')
      assert.equal(row.isSelf, !['UNKNOWN', 'AGENT null sender'].includes(name))
      assert.equal(row.canEdit, row.isSelf); assert.equal(row.canRecall, row.isSelf)
    }
  })
})

test('ordinary cache-await rechecks same-account ABA, real chat generation, map/array/target references and late revisions', async t => {
  for (const reason of ['token ABA', 'chat generation', 'map', 'array', 'target', 'revision', 'ambiguity']) await t.test(reason, async t => {
    const { userStore, messageStore, chatStore, db } = await accountFixture()
    const { service, transport, key } = pendingFixture({ clientMsgId: 'ordinary-c' }); transport.deactivate = () => {}
    t.after(() => service.disconnect())
    const pending = service.pendingAcks.get(key), entered = source03Deferred(), held = source03Deferred()
    messageStore.setMessages(7, [{ id: 'temp-context', chatId: 7, senderId: 42, author: user, clientMsgId: 'ordinary-c',
      content: 'local', type: 'TEXT', revision: 9, status: 'sending' }])
    chatStore.chats.push({ id: 7, type: 'GROUP', lastMessage: 'before', unreadCount: 0 })
    await db.messages.add({ id: 1501, chatId: 7, senderId: 42, author: user, clientMsgId: 'ordinary-c',
      content: 'canonical', revision: '900719925474099312346', sequenceNumber: 8, status: 'delivered' })
    await offlineStore.queuePendingMessage({ chatId: 7, senderId: 42, clientMsgId: 'ordinary-c', content: 'pending', messageType: 'text' }, '42')
    const map = messageStore.messages, array = map[7], row = array[0], generation = messageStore.getChatGeneration(7)
    const queue = await db.pendingMessages.toArray(), assertNoEffects = observeChatMessageEffects(t, messageStore, chatStore)
    const save = t.mock.method(offlineStore, 'saveMessage'), accept = offlineStore.acceptMessage
    t.mock.method(offlineStore, 'clearChatMessages', async () => {})
    let canonical
    t.mock.method(offlineStore, 'acceptMessage', async function (...args) {
      canonical = await accept.apply(this, args); entered.resolve(); await held.promise; return canonical
    })
    const handling = service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
      id: 1501, chatId: 7, senderId: 42, author: user, clientMsgId: 'ordinary-c', content: 'wire', revision: 9, sequenceNumber: 8
    } })
    try {
      await entered.promise; assertNoEffects(); assert.equal(row.id, 'temp-context')
      if (reason === 'token ABA') { userStore.token = 'ordinary source-only ABA token'; userStore.token = null; assert.equal(userStore.currentUser.id, 42) }
      if (reason === 'chat generation') { messageStore.clearMessages(7); map[7] = array; assert.equal(messageStore.getChatGeneration(7), generation + 1) }
      if (reason === 'map') { messageStore.messages = { ...map }; assert.equal(messageStore.getMessages(7), array) }
      if (reason === 'array') { map[7] = [...array]; assert.equal(messageStore.getMessages(7)[0], row) }
      if (reason === 'target') array[0] = { ...row, content: 'replacement' }
      if (reason === 'revision') row.revision = '900719925474099312347'
      if (reason === 'ambiguity') array.push({ ...row, id: 'temp-late-same-client' })
      const memory = JSON.stringify(messageStore.$state), chats = JSON.stringify(chatStore.$state)
      held.resolve(); await handling
      assertNoEffects(); assert.equal(save.mock.callCount(), 0)
      assert.equal(JSON.stringify(messageStore.$state), memory); assert.equal(JSON.stringify(chatStore.$state), chats)
      assert.equal(service.pendingAcks.get(key), pending); assert.equal(pending.timeout, null)
      assert.deepEqual(await db.pendingMessages.toArray(), queue); assert.deepEqual(await db.messages.toArray(), [canonical])
    } finally { held.resolve(); await handling.catch(() => {}) }
  })
})

test('ordinary typed-client ambiguity and known-server mismatch reject before starting cache acceptance', async t => {
  for (const reason of ['ambiguous', 'known server', 'wrong chat']) await t.test(reason, async t => {
    const { messageStore, chatStore, db } = await accountFixture()
    const { service, transport, key } = pendingFixture({ clientMsgId: 'ordinary-c' }); transport.deactivate = () => {}
    t.after(() => service.disconnect())
    const pending = service.pendingAcks.get(key)
    const row = { id: reason === 'known server' ? 1602 : 'temp-first', chatId: reason === 'wrong chat' ? 8 : 7, senderId: 42,
      author: user, clientMsgId: 'ordinary-c', content: 'kept', revision: 9, status: 'sending' }
    messageStore.setMessages(7, reason === 'ambiguous' ? [row, { ...row, id: 'temp-second' }] : [row])
    await db.messages.add({ id: 1601, chatId: 7, author: user, senderId: 42, clientMsgId: 'ordinary-c', content: 'cache', revision: 30 })
    await offlineStore.queuePendingMessage({ chatId: 7, senderId: 42, clientMsgId: 'ordinary-c', content: 'pending', messageType: 'text' }, '42')
    const memory = JSON.stringify(messageStore.$state), chats = JSON.stringify(chatStore.$state), cache = await db.messages.toArray(), queue = await db.pendingMessages.toArray()
    const assertNoEffects = observeChatMessageEffects(t, messageStore, chatStore), accept = t.mock.method(offlineStore, 'acceptMessage')
    await service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
      id: 1601, chatId: 7, senderId: 42, author: user, clientMsgId: 'ordinary-c', content: 'wire', revision: 9, sequenceNumber: 8
    } })
    assertNoEffects(); assert.equal(accept.mock.callCount(), 0)
    assert.equal(JSON.stringify(messageStore.$state), memory); assert.equal(JSON.stringify(chatStore.$state), chats)
    assert.deepEqual(await db.messages.toArray(), cache); assert.deepEqual(await db.pendingMessages.toArray(), queue)
    assert.equal(service.pendingAcks.get(key), pending); assert.equal(pending.timeout, null)
  })
})

test('ordinary post-cache canonical binding cannot borrow another author/chat/client/server or a late known target', async t => {
  for (const reason of ['id', 'chat', 'author', 'client', 'missing raw id']) await t.test(reason, async t => {
    const { messageStore, chatStore, db } = await accountFixture()
    const { service, transport, key } = pendingFixture({ clientMsgId: 'ordinary-c' }); transport.deactivate = () => {}
    t.after(() => service.disconnect())
    const pending = service.pendingAcks.get(key)
    messageStore.setMessages(7, [{ id: reason === 'missing raw id' ? 1702 : 'temp-binding', chatId: 7,
      senderId: 42, author: user, clientMsgId: 'ordinary-c', content: 'kept', revision: 9, status: 'sending' }])
    await db.messages.add({ id: 1701, chatId: 7, senderId: 42, author: user, clientMsgId: 'ordinary-c', content: 'canonical', revision: 30, sequenceNumber: 8 })
    await offlineStore.queuePendingMessage({ chatId: 7, senderId: 42, clientMsgId: 'ordinary-c', content: 'pending', messageType: 'text' }, '42')
    const memory = JSON.stringify(messageStore.$state), chats = JSON.stringify(chatStore.$state), queue = await db.pendingMessages.toArray()
    const assertNoEffects = observeChatMessageEffects(t, messageStore, chatStore), accept = offlineStore.acceptMessage
    let canonical
    const accepting = t.mock.method(offlineStore, 'acceptMessage', async function (...args) {
      canonical = await accept.apply(this, args)
      return { ...canonical, ...(reason === 'id' ? { id: 1799 } : reason === 'chat' ? { chatId: 8 } :
        reason === 'author' ? { author: agent } : reason === 'client' ? { clientMsgId: 'another-client' } : {}) }
    })
    const payload = { id: 1701, chatId: 7, senderId: 42, author: user, clientMsgId: 'ordinary-c', content: 'wire', revision: 9, sequenceNumber: 8 }
    if (reason === 'missing raw id') delete payload.id
    await service.handleChatMessage({ type: 'CHAT_MESSAGE', payload })
    assertNoEffects(); assert.equal(accepting.mock.callCount(), 1)
    assert.equal(JSON.stringify(messageStore.$state), memory); assert.equal(JSON.stringify(chatStore.$state), chats)
    assert.equal(service.pendingAcks.get(key), pending); assert.equal(pending.timeout, null)
    assert.deepEqual(await db.pendingMessages.toArray(), queue); assert.deepEqual(await db.messages.toArray(), [canonical])
  })
})

test('ordinary healthy undefined acceptance is not the original unavailable memory-only result', async t => {
  const { messageStore, chatStore, db } = await accountFixture()
  const { service, transport, key } = pendingFixture({ clientMsgId: 'ordinary-c' }); transport.deactivate = () => {}
  t.after(() => service.disconnect())
  const pending = service.pendingAcks.get(key), memory = JSON.stringify(messageStore.$state), chats = JSON.stringify(chatStore.$state)
  const assertNoEffects = observeChatMessageEffects(t, messageStore, chatStore)
  t.mock.method(offlineStore, 'acceptMessage', async () => undefined)
  await assert.rejects(service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
    id: 1801, chatId: 7, senderId: 42, author: user, clientMsgId: 'ordinary-c', content: 'wire', revision: 9, sequenceNumber: 8
  } }), /acceptance missing while cache is available/)
  assertNoEffects(); assert.equal(offlineStore.isAvailable(), true)
  assert.equal(JSON.stringify(messageStore.$state), memory); assert.equal(JSON.stringify(chatStore.$state), chats)
  assert.equal(service.pendingAcks.get(key), pending); assert.equal(pending.timeout, null)
  assert.deepEqual(await db.messages.toArray(), [])
})
// CANONICAL_ORDINARY_MIN1P1T_REGRESSIONS_END

test('real CHAT_MESSAGE keeps safeWrite fatal-DB memory-only support without receipts or queue changes', async t => {
  const { messageStore, chatStore, db } = await accountFixture()
  await offlineStore.queuePendingMessage({ chatId: 7, senderId: 42, clientMsgId: 'memory-pending',
    content: 'queued USER', messageType: 'text' }, '42')
  const outboxBefore = await db.pendingMessages.toArray()
  chatStore.chats.push({ id: 7, type: 'GROUP', lastMessage: 'before', unreadCount: 2 })
  chatStore.selectedChatId = 8
  const { service, key } = pendingFixture({ clientMsgId: 'memory-pending' })
  const pending = service.pendingAcks.get(key)
  const post = t.mock.method(apiClient, 'post', async () => ({ data: {} }))
  const put = t.mock.method(apiClient, 'put', async () => ({ data: {} }))
  const add = t.mock.method(messageStore, 'addMessage')
  const replace = t.mock.method(messageStore, 'replaceByClientMsgId')
  const preview = t.mock.method(chatStore, 'updateChat')
  const unread = t.mock.method(chatStore, 'incrementUnreadCount')
  const cacheAdd = t.mock.method(db.messages, 'add', async () => {
    const error = new Error('database is closed')
    error.name = 'DatabaseClosedError'
    throw error
  })
  await service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
    id: 1031, chatId: 7, senderId: 42, author: agent, clientMsgId: 'memory-agent',
    content: 'memory-only', messageType: 'TEXT', createdAt: '2026-12-18T00:05:00.000Z'
  } })
  assert.equal(offlineStore.isAvailable(), false)
  assert.equal(messageStore.getMessages(7)[0].content, 'memory-only')
  assert.equal(messageStore.getMessages(7)[0].isSelf, false)
  assert.equal(messageStore.getMessages(7)[0].canEdit, false)
  assert.equal(messageStore.getMessages(7)[0].canRecall, false)
  assert.equal(chatStore.chats[0].lastMessage, 'memory-only')
  assert.equal(chatStore.chats[0].unreadCount, 3)
  messageStore.addMessage(7, { id: 'temp-memory-user', chatId: 7, senderId: 42,
    clientMsgId: 'memory-user', content: 'USER', status: 'sending' })
  await service.handleChatMessage({ type: 'CHAT_MESSAGE', payload: {
    id: 1032, chatId: 7, senderId: 42, clientMsgId: 'memory-user', content: 'USER',
    messageType: 'TEXT', createdAt: '2026-12-18T00:05:01.000Z'
  } })
  const legacy = messageStore.getMessages(7).filter(message => message.clientMsgId === 'memory-user')
  assert.equal(legacy.length, 1)
  assert.equal(legacy[0].id, 1032)
  assert.equal(legacy[0].isSelf, true)
  assert.equal(add.mock.callCount(), 2)
  assert.equal(replace.mock.callCount(), 1)
  assert.equal(preview.mock.callCount(), 2)
  assert.equal(unread.mock.callCount(), 1)
  assert.equal(cacheAdd.mock.callCount(), 1)
  assert.deepEqual(await db.messages.toArray(), [])
  assert.deepEqual(await db.pendingMessages.toArray(), outboxBefore)
  assert.equal(service.pendingAcks.get(key), pending)
  assert.equal(service.pendingAcks.size, 1)
  assert.equal(post.mock.callCount(), 0)
  assert.equal(put.mock.callCount(), 0)
})
// SOURCE03_ISOLATED_FATAL_ACK_BEGIN — SOURCE_ONLY / NOT RUN; original irreversible CHAT_MESSAGE fatal case stays intact.
test('SOURCE03 actual ACK message-cache fatal transition settles memory-only without cache or outbox success claims', async t => {
  // LAST: close the original worker harness before a fresh sequential instance,
  // so its original fatal test/global disabled state is neither reset nor weakened.
  await harness.close()
  const isolated = await createRealFrontendHarness()
  try {
    const { useUserStore: ownUser } = await isolated.load('@/stores/user.js')
    const { useMessageStore: ownMessages } = await isolated.load('@/stores/message.js')
    const { WebSocketService: OwnSocket } = await isolated.load('@/services/websocket.js')
    const { default: ownOffline } = await isolated.load('@/services/offlineStore.js')
    const { getCacheDatabase: ownDatabase } = await isolated.load('@/services/db.js')
    const { messageAckKey: ownAckKey } = await isolated.load('@/utils/messageAuthor.mjs')
    const userStore = ownUser(); localStorage.clear(); userStore.currentUser = { id: 42 }; userStore.token = null
    const store = ownMessages(), db = ownDatabase(), service = new OwnSocket(), transport = { deactivate() {} }, receipts = []
    service.client = transport; service.currentUserId = 42
    store.setMessages(7, [{ id: 'temp-fatal-ack', chatId: 7, senderId: 42, author: user, clientMsgId: 'fatal-ack',
      content: 'current local', revision: 40, status: 'delivered' }])
    await ownOffline.queuePendingMessage({ chatId: 7, senderId: 42, clientMsgId: 'fatal-ack', content: 'current local', messageType: 'text' }, '42')
    const identity = { ownerId: '42', chatId: 7, author: user, clientMsgId: 'fatal-ack' }, key = ownAckKey(identity)
    service.pendingAcks.set(key, { key, identity, ownerId: '42', expectedAuthor: user, generation: service.generation,
      transport, timeout: null, resolve: value => receipts.push(value), reject() {} })
    const queue = await db.pendingMessages.toArray()
    assert.equal(ownOffline.isAvailable(), true)
    const cacheAdd = t.mock.method(db.messages, 'add', async () => {
      const error = new Error('SOURCE03 synthetic database is closed'); error.name = 'DatabaseClosedError'; throw error
    })
    const clearQueue = t.mock.method(ownOffline, 'acknowledgePending'), save = t.mock.method(ownOffline, 'saveMessage')
    await service.handleMessageAck({ type: 'MESSAGE_ACK', payload: { chatId: 7, author: user, clientMsgId: 'fatal-ack', serverMsgId: 1901, sequenceNumber: 8 } })
    assert.equal(ownOffline.isAvailable(), false); assert.equal(cacheAdd.mock.callCount(), 1)
    const [row] = store.getMessages(7)
    assert.equal(row.id, 1901); assert.equal(row.content, 'current local'); assert.equal(row.revision, 40)
    assert.equal(row.status, 'delivered'); assert.equal(row.failed, false)
    assert.deepEqual(receipts, [{ serverMsgId: 1901, chatId: 7, sequenceNumber: 8, author: user }])
    assert.equal(service.pendingAcks.size, 0); assert.equal(clearQueue.mock.callCount(), 0); assert.equal(save.mock.callCount(), 0)
    assert.deepEqual(await db.messages.toArray(), []); assert.deepEqual(await db.pendingMessages.toArray(), queue)
    await service.handleMessageAck({ type: 'MESSAGE_ACK', payload: { chatId: 7, author: user, clientMsgId: 'fatal-ack', serverMsgId: 1901, sequenceNumber: 8 } })
    assert.equal(receipts.length, 1)
    service.disconnect()
  } finally { await isolated.close() }
})
// SOURCE03_ISOLATED_FATAL_ACK_END
