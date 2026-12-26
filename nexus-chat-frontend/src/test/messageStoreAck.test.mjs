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
const { getCacheDatabase } = await harness.load('@/services/db.js')
const { default: offlineStore } = await harness.load('@/services/offlineStore.js')
const { WebSocketService } = await harness.load('@/services/websocket.js')
const { messageAckKey } = await harness.load('@/utils/messageAuthor.mjs')
after(() => harness.close())

const USER = { type: 'USER', id: '42' }
const AGENT = { type: 'AGENT', id: '42' }

async function fixture() {
  const pinia = harness.resetPinia()
  const userStore = useUserStore()
  assert.equal(getActivePinia(), pinia)
  assert.equal(pinia._s.get('user'), userStore)
  userStore.currentUser = { id: 42 }
  userStore.token = null
  const db = getCacheDatabase()
  await db.transaction('rw', db.messages, async () => db.messages.clear())
  return useMessageStore()
}

test('message ACK updates only exact chat plus typed author plus client id and returns the real match', async () => {
  const store = await fixture()
  store.setMessages(7, [
    {
      id: 'temp-user',
      chatId: 7,
      author: USER,
      clientMsgId: 'shared-client',
      content: 'user',
      revision: 9,
      status: 'delivered'
    },
    {
      id: 'temp-agent',
      chatId: 7,
      author: AGENT,
      clientMsgId: 'shared-client',
      content: 'agent',
      revision: 10,
      status: 'sent'
    }
  ])

  assert.equal(await store.updateMessageByClientMsgId(8, 'shared-client', {
    author: USER, id: 201, sequenceNumber: 11, status: 'sent', failed: false
  }), false)
  assert.equal(await store.updateMessageByClientMsgId(7, 'shared-client', {
    author: AGENT, id: 202, sequenceNumber: 12, status: 'sent', failed: false
  }), true)
  assert.equal(await store.updateMessageByClientMsgId(7, 'shared-client', {
    author: { type: 'AGENT', id: 'different-agent' }, id: 203, sequenceNumber: 13
  }), false)
  assert.equal(await store.updateMessageByClientMsgId(7, 'shared-client', {
    author: USER, id: 201, sequenceNumber: 11, status: 'sent', failed: false
  }), true)

  const rows = store.getMessages(7)
  const user = rows.find(row => row.author.type === 'USER')
  const agent = rows.find(row => row.author.type === 'AGENT')
  assert.equal(user.id, 201)
  assert.equal(user.status, 'delivered')
  assert.equal(user.revision, 9)
  assert.equal(agent.id, 202)
  assert.equal(agent.author.type, 'AGENT')
})

test('message edits, reactions, and delivery retain the newest revision and reject older updates', async () => {
  const store = await fixture()
  store.setMessages(7, [{
    id: 301,
    chatId: 7,
    author: USER,
    senderId: 42,
    clientMsgId: 'revision-client',
    content: 'before',
    revision: 20,
    status: 'sent',
    deliveredCount: 1
  }])

  assert.equal(store.updateMessage(7, 301, { content: 'edited', revision: 21 }), true)
  assert.equal(store.updateReactions(7, 301, [{ emoji: '👍', count: 1 }], 22), true)
  assert.equal(store.markMessageDelivered(7, 301, 23), true)
  assert.equal(store.updateMessage(7, 301, { content: 'stale edit', revision: 19 }), false)
  assert.equal(store.updateReactions(7, 301, [], 21), false)
  assert.equal(store.markMessageDelivered(7, 301, 22), false)
  assert.equal(store.updateMessage(7, 301, { content: 'unversioned edit', revision: undefined }), false)
  assert.equal(store.updateMessage(7, 301, { content: 'invalid cursor', revision: 'not-a-revision' }), false)

  const [message] = store.getMessages(7)
  assert.equal(message.content, 'edited')
  assert.equal(message.revision, 23)
  assert.equal(message.status, 'delivered')
  assert.equal(message.deliveredCount, 1)
  assert.deepEqual(message.reactions, [{ emoji: '👍', count: 1 }])
  const db = getCacheDatabase()
  await db.transaction('r', db.messages, async () => {})
  const cached = await db.messages.where('id').equals(301).first()
  assert.equal(cached.content, 'edited')
  assert.equal(cached.revision, 23)
  assert.equal(cached.status, 'delivered')
})

test('partial ACKs fail closed on explicit unknown authors and reject ambiguous or redirected identities', async () => {
  const store = await fixture()
  const row = { id: 'temp-strict', chatId: 7, senderId: 42, author: USER,
    clientMsgId: 'strict-client', content: 'kept', revision: 30, sequenceNumber: 4, status: 'delivered' }
  store.setMessages(7, [row])
  for (const author of [null, undefined, { type: 'BOT', id: '42' }]) {
    assert.equal(await store.updateMessageByClientMsgId(7, 'strict-client', { senderId: 42, author, id: 501 }), false)
  }
  assert.equal(await store.updateMessageByClientMsgId(7, 'strict-client', { author: USER, chatId: 8, id: 501 }), false)
  assert.equal(await store.updateMessageByClientMsgId(7, 'strict-client', { author: USER, clientMsgId: 'redirected', id: 501 }), false)
  assert.equal(await store.updateMessageByClientMsgId(7, 'strict-client', { author: USER, id: 501, revision: 29 }), false)
  assert.equal(await store.updateMessageByClientMsgId(7, 'strict-client', {
    author: USER, id: 501, status: 'sent', revision: undefined, sequenceNumber: undefined
  }), true)
  const [saved] = store.getMessages(7)
  assert.equal(saved.revision, 30)
  assert.equal(saved.sequenceNumber, 4)
  assert.equal(saved.status, 'delivered')
  assert.equal(await store.updateMessageByClientMsgId(7, 'strict-client', { author: USER, id: 502 }), false)

  store.setMessages(7, [row, { ...row, id: 'temp-duplicate' }])
  assert.equal(await store.updateMessageByClientMsgId(7, 'strict-client', { author: USER, id: 501 }), false)
  assert.deepEqual(store.getMessages(7).map(message => message.id), ['temp-strict', 'temp-duplicate'])
})

test('real partial and server DTO updates retain canonical identity and typed namespaces', async () => {
  const store = await fixture()
  store.setMessages(7, [{
    id: 601, chatId: 7, senderId: null, author: { ...AGENT, displayName: 'Agent' },
    clientMsgId: 'agent-fields', content: 'agent', revision: 40, sequenceNumber: 8, status: 'delivered'
  }])
  assert.equal(store.updateMessage('7', '601', {
    author: undefined, clientMsgId: undefined, senderId: undefined, revision: undefined, sequenceNumber: undefined, status: 'sent'
  }), true)
  assert.equal(store.updateMessage(7, 601, { author: USER, content: 'wrong namespace', revision: 41 }), false)
  const [message] = store.getMessages(7)
  assert.deepEqual(message.author, { ...AGENT, displayName: 'Agent' })
  assert.equal(message.senderId, null)
  assert.equal(message.clientMsgId, 'agent-fields')
  assert.equal(message.revision, 40)
  assert.equal(message.sequenceNumber, 8)
  assert.equal(message.status, 'delivered')
  assert.equal(message.isSelf, false)
  assert.equal(store.applyServerMessage(7, { id: 601, chatId: 7, author: AGENT, content: 'older DTO', revision: 39 }), false)
  assert.equal(message.content, 'agent')
})

// RAW_AUTHOR_PRESENCE_MIN1P1T_REGRESSION_BEGIN — SOURCE_ONLY / NOT RUN.
test('RAW author presence survives server DTO normalization without mutating its input', async () => {
  const store = await fixture()
  const base = { id: 602, chatId: 7, senderId: 42, content: 'presence', messageType: 'TEXT',
    canEdit: true, canRecall: true }
  const cases = [
    { name: 'absent', raw: { ...base }, ownsAuthor: false, expectedAuthor: USER, self: true },
    { name: 'own undefined', raw: { ...base, author: undefined }, ownsAuthor: true, expectedAuthor: undefined, self: false },
    { name: 'own null', raw: { ...base, author: null }, ownsAuthor: true, expectedAuthor: null, self: false },
    { name: 'typed AGENT with null sender', raw: { ...base, author: AGENT, senderId: null },
      ownsAuthor: true, expectedAuthor: AGENT, self: false }
  ]
  for (const { name, raw, ownsAuthor, expectedAuthor, self } of cases) {
    const before = { ...raw }
    if (raw.author != null) before.author = { ...raw.author }
    assert.equal(Object.hasOwn(raw, 'author'), ownsAuthor, name)
    const normalized = store.normalizeServerMessage(raw)
    assert.equal(Object.hasOwn(raw, 'author'), ownsAuthor, name)
    assert.deepEqual(raw, before, name)
    // Absent RAW may derive a canonical USER; this is not normalized absence.
    assert.equal(Object.hasOwn(normalized, 'author'), true, name)
    assert.deepEqual(normalized.author, expectedAuthor, name)
    assert.equal(normalized.isSelf, self, name)
    assert.equal(normalized.canEdit, self ? before.canEdit : false, name)
    assert.equal(normalized.canRecall, self ? before.canRecall : false, name)
    assert.equal(normalized.senderId, before.senderId, name)
  }
})
// RAW_AUTHOR_PRESENCE_MIN1P1T_REGRESSION_END

test('temporary replacement keeps the revision guard and delivered state without changing legacy matching', async () => {
  const store = await fixture()
  const base = { id: 'temp-revision', chatId: 7, senderId: 42, author: USER, clientMsgId: 'temp-revision',
    content: 'newer draft', revision: 50, status: 'delivered' }
  store.setMessages(7, [base])
  assert.equal(store.replaceTemporaryMessage(7, 42, { ...base, id: 701, content: 'older snapshot', revision: 49 }), false)
  assert.equal(store.getMessages(7)[0].content, 'newer draft')
  assert.equal(store.getMessages(7)[0].revision, 50)
  assert.equal(store.replaceTemporaryMessage(7, 42, { ...base, id: 701, content: 'server edit', revision: 51, status: 'sent' }), true)
  assert.equal(store.getMessages(7)[0].id, 701)
  assert.equal(store.getMessages(7)[0].revision, 51)
  assert.equal(store.getMessages(7)[0].status, 'delivered')
  assert.deepEqual(store.getMessages(7)[0].author, USER)
})
// SOURCE03_STORE_REGRESSIONS_BEGIN — SOURCE_ONLY / NOT RUN.
function source03Deferred() {
  let resolve
  const promise = new Promise(done => { resolve = done })
  return { promise, resolve }
}

test('SOURCE03 cache identity conflict rejects before memory mutation without disabling the cache', async () => {
  const store = await fixture(), db = getCacheDatabase()
  store.setMessages(7, [{ id: 'temp-conflict', chatId: 7, senderId: 42, author: USER,
    clientMsgId: 'cache-conflict', content: 'USER pending', revision: 9, status: 'sending' }])
  await db.messages.add({ id: 801, chatId: 7, senderId: null, author: AGENT,
    clientMsgId: 'cache-conflict', content: 'canonical AGENT', revision: 30, sequenceNumber: 8 })
  const before = JSON.parse(JSON.stringify(store.getMessages(7))), cached = await db.messages.toArray()
  await assert.rejects(store.updateMessageByClientMsgId(7, 'cache-conflict', {
    author: USER, id: 801, sequenceNumber: 8, status: 'sent', failed: false
  }), /identity conflict/)
  assert.deepEqual(store.getMessages(7), before)
  assert.deepEqual(await db.messages.toArray(), cached)
  assert.equal(offlineStore.isAvailable(), true)
})

test('SOURCE03 ACK renders the accepted newer canonical row and never performs a second blind save', async t => {
  const store = await fixture(), db = getCacheDatabase()
  store.setMessages(7, [{ id: 'temp-newer', chatId: 7, senderId: 42, author: USER,
    clientMsgId: 'cache-newer', content: 'old', revision: 9, status: 'sending' }])
  await db.messages.add({ id: 802, chatId: 7, senderId: 42, author: USER, clientMsgId: 'cache-newer',
    content: 'canonical newer', revision: 30, sequenceNumber: 8, status: 'delivered', failed: false })
  const save = t.mock.method(offlineStore, 'saveMessage')
  assert.equal(await store.updateMessageByClientMsgId(7, 'cache-newer', {
    author: USER, id: 802, sequenceNumber: 8, status: 'sent', failed: false
  }), true)
  const [row] = store.getMessages(7)
  assert.equal(row.id, 802); assert.equal(row.content, 'canonical newer'); assert.equal(row.revision, 30)
  assert.equal(row.status, 'delivered'); assert.equal(row.failed, false)
  assert.equal(save.mock.callCount(), 0)
  assert.equal((await db.messages.toArray())[0].content, 'canonical newer')
})

test('SOURCE03 healthy undefined or null canonical result is rejected and is never memory-only success', async t => {
  const store = await fixture()
  store.setMessages(7, [{ id: 'temp-missing', chatId: 7, senderId: 42, author: USER,
    clientMsgId: 'cache-missing', content: 'kept', revision: 9, status: 'sending' }])
  let result
  t.mock.method(offlineStore, 'acceptMessage', async () => result)
  for (result of [undefined, null]) {
    await assert.rejects(store.updateMessageByClientMsgId(7, 'cache-missing', {
      author: USER, id: 803, sequenceNumber: 8, status: 'sent'
    }), /canonical acceptance missing/)
    assert.equal(store.getMessages(7)[0].id, 'temp-missing')
    assert.equal(store.getMessages(7)[0].status, 'sending')
    assert.equal(offlineStore.isAvailable(), true)
  }
})

test('SOURCE03 original memory reference and caller currentness are checked after actual canonical commit', async t => {
  const store = await fixture(), entered = source03Deferred(), held = source03Deferred()
  store.setMessages(7, [{ id: 'temp-held', chatId: 7, senderId: 42, author: USER,
    clientMsgId: 'cache-held', content: 'kept', revision: 9, status: 'sending' }])
  const accept = offlineStore.acceptMessage
  t.mock.method(offlineStore, 'acceptMessage', async function (...args) {
    const canonical = await accept.apply(this, args)
    entered.resolve(); await held.promise; return canonical
  })
  let current = true
  const updating = store.updateMessageByClientMsgId(7, 'cache-held', {
    author: USER, id: 804, sequenceNumber: 8, status: 'sent'
  }, () => current)
  await entered.promise
  assert.equal(store.getMessages(7)[0].id, 'temp-held')
  current = false
  store.setMessages(7, [{ id: 'temp-new-context', chatId: 7, author: USER, senderId: 42,
    clientMsgId: 'cache-held', content: 'new context', revision: 40, status: 'sending' }])
  held.resolve()
  assert.equal(await updating, false)
  assert.equal(store.getMessages(7)[0].id, 'temp-new-context')
  assert.equal(store.getMessages(7)[0].content, 'new context')
})

test('SOURCE03 cache-await rechecks server id, revision and newly ambiguous live rows before mutation', async t => {
  const accept = offlineStore.acceptMessage
  for (const reason of ['server-id', 'revision', 'duplicate']) await t.test(reason, async t => {
    const store = await fixture(), entered = source03Deferred(), held = source03Deferred()
    store.setMessages(7, [{ id: 'temp-post-check', chatId: 7, senderId: 42, author: USER,
      clientMsgId: 'post-check', content: 'kept', revision: 9, status: 'sending' }])
    t.mock.method(offlineStore, 'acceptMessage', async function (...args) {
      const canonical = await accept.apply(this, args); entered.resolve(); await held.promise; return canonical
    })
    const updating = store.updateMessageByClientMsgId(7, 'post-check', {
      author: USER, id: 8041, sequenceNumber: 8, status: 'sent'
    })
    await entered.promise
    const row = store.getMessages(7)[0]
    if (reason === 'server-id') row.id = 9999
    if (reason === 'revision') row.revision = 40
    if (reason === 'duplicate') store.getMessages(7).push({ ...row, id: 'temp-second' })
    held.resolve(); assert.equal(await updating, false)
    assert.equal(row.id, reason === 'server-id' ? 9999 : 'temp-post-check')
    assert.equal(row.content, 'kept'); assert.equal(row.status, 'sending')
    if (reason === 'revision') assert.equal(row.revision, 40)
  })
})

// M3_ACK_QUEUE_CURRENTNESS_NEW_PIN_SOURCE03_20261220_STORE_TESTS_BEGIN — SOURCE_ONLY / NOT RUN.
test('new pin optional before-memory callback awaits after canonical acceptance and preserves large revision/sequence data', async t => {
  const store = await fixture(), db = getCacheDatabase(), entered = source03Deferred(), held = source03Deferred()
  const revision = '900719925474099312345', sequenceNumber = '900719925474099398765'
  store.setMessages(7, [{ id: 'temp-before-memory', chatId: 7, senderId: 42, author: USER,
    clientMsgId: 'before-memory', content: 'older local', revision: '900719925474099312344', status: 'sending' }])
  await db.messages.add({ id: 8101, chatId: 7, senderId: 42, author: USER, clientMsgId: 'before-memory',
    content: 'newer canonical', revision, sequenceNumber, status: 'delivered', failed: false })
  const save = t.mock.method(offlineStore, 'saveMessage')
  let guard
  const updating = store.updateMessageByClientMsgId(7, 'before-memory', {
    author: USER, id: 8101, sequenceNumber, status: 'sent', failed: false
  }, () => true, async current => { guard = current; entered.resolve(); await held.promise })
  try {
    await entered.promise
    assert.equal(typeof guard, 'function'); assert.equal(guard(), true)
    assert.equal(store.getMessages(7)[0].id, 'temp-before-memory'); assert.equal(store.getMessages(7)[0].content, 'older local')
    assert.equal((await db.messages.toArray())[0].content, 'newer canonical')
    held.resolve(); assert.equal(await updating, true)
    const [row] = store.getMessages(7)
    assert.equal(row.id, 8101); assert.equal(row.content, 'newer canonical'); assert.equal(row.revision, revision)
    assert.equal(row.sequenceNumber, sequenceNumber); assert.equal(row.status, 'delivered'); assert.equal(row.failed, false)
    assert.equal(save.mock.callCount(), 0)
  } finally { held.resolve(); await updating.catch(() => {}) }
})

test('new pin before-memory callback rejection cannot alter the row although canonical acceptance already committed', async () => {
  const store = await fixture(), db = getCacheDatabase()
  store.setMessages(7, [{ id: 'temp-callback-reject', chatId: 7, author: USER, senderId: 42,
    clientMsgId: 'callback-reject', content: 'kept', revision: 9, status: 'sending' }])
  const before = JSON.stringify(store.getMessages(7))
  await assert.rejects(store.updateMessageByClientMsgId(7, 'callback-reject', {
    author: USER, id: 8102, sequenceNumber: 8, status: 'sent'
  }, () => true, async current => {
    assert.equal(current(), true)
    throw new Error('new pin synthetic before-memory rejection')
  }), /synthetic before-memory rejection/)
  assert.equal(JSON.stringify(store.getMessages(7)), before)
  assert.equal((await db.messages.toArray())[0].id, 8102); assert.equal(offlineStore.isAvailable(), true)
})

test('new pin composed before-memory guard detects late original-array/chat-generation/unique-row/revision changes', async t => {
  for (const reason of ['array', 'chat-generation', 'row', 'duplicate', 'revision', 'server-id']) await t.test(reason, async t => {
    const store = await fixture(), db = getCacheDatabase(), entered = source03Deferred(), held = source03Deferred()
    store.setMessages(7, [{ id: 'temp-callback-current', chatId: 7, author: USER, senderId: 42,
      clientMsgId: 'callback-current', content: 'kept', revision: 9, status: 'sending' }])
    const original = store.messages[7], row = original[0], generation = store.getChatGeneration(7)
    t.mock.method(offlineStore, 'clearChatMessages', async () => true)
    let guard
    const updating = store.updateMessageByClientMsgId(7, 'callback-current', {
      author: USER, id: 8103, sequenceNumber: 8, status: 'sent'
    }, () => true, async current => { guard = current; entered.resolve(); await held.promise })
    try {
      await entered.promise; assert.equal(guard(), true); assert.equal(row.id, 'temp-callback-current')
      if (reason === 'array') { store.messages[7] = [...original]; assert.equal(store.getMessages(7)[0], row) }
      if (reason === 'chat-generation') { store.clearMessages(7); store.messages[7] = original; assert.equal(store.getMessages(7)[0], row) }
      if (reason === 'row') original[0] = { ...row, id: 'temp-replacement-reference' }
      if (reason === 'duplicate') original.push({ ...row, id: 'temp-duplicate-reference' })
      if (reason === 'revision') row.revision = '900719925474099312345'
      if (reason === 'server-id') row.id = 9999
      assert.equal(store.getChatGeneration(7), generation + (reason === 'chat-generation' ? 1 : 0))
      assert.equal(guard(), false)
      const changed = JSON.stringify(store.getMessages(7))
      held.resolve(); assert.equal(await updating, false)
      assert.equal(JSON.stringify(store.getMessages(7)), changed)
      assert.equal((await db.messages.toArray())[0].id, 8103); assert.equal(offlineStore.isAvailable(), true)
    } finally { held.resolve(); await updating.catch(() => {}) }
  })
})

test('new pin delivery observed while before-memory callback is held cannot be downgraded by the ACK', async () => {
  const store = await fixture(), entered = source03Deferred(), held = source03Deferred(), revision = '900719925474099312345'
  store.setMessages(7, [{ id: 'temp-late-delivery', chatId: 7, author: USER, senderId: 42,
    clientMsgId: 'late-delivery', content: 'kept', revision, status: 'sending' }])
  let guard
  const updating = store.updateMessageByClientMsgId(7, 'late-delivery', {
    author: USER, id: 8104, sequenceNumber: '900719925474099398765', status: 'sent'
  }, () => true, async current => { guard = current; entered.resolve(); await held.promise })
  try {
    await entered.promise
    const [row] = store.getMessages(7); row.status = 'delivered'
    assert.equal(guard(), true); held.resolve(); assert.equal(await updating, true)
    assert.equal(row.id, 8104); assert.equal(row.content, 'kept'); assert.equal(row.revision, revision)
    assert.equal(row.sequenceNumber, '900719925474099398765'); assert.equal(row.status, 'delivered'); assert.equal(row.failed, false)
  } finally { held.resolve(); await updating.catch(() => {}) }
})
// M3_ACK_QUEUE_CURRENTNESS_NEW_PIN_SOURCE03_20261220_STORE_TESTS_END

// Keep irreversible fatal/disabled-cache coverage LAST in this original module worker.
test('SOURCE03 real queue-fatal transition and disabled-cache ACK settle server receipts without pretending queue deletion', async t => {
  const store = await fixture(), db = getCacheDatabase()
  assert.equal(offlineStore.isAvailable(), true)
  const service = new WebSocketService(), transport = { deactivate() {} }, receipts = []
  service.client = transport; service.currentUserId = 42
  const addPending = clientMsgId => {
    const identity = { ownerId: '42', chatId: 7, author: USER, clientMsgId }, key = messageAckKey(identity)
    const entry = { key, identity, ownerId: '42', expectedAuthor: USER, generation: service.generation,
      transport, timeout: null, resolve: value => receipts.push(value), reject() {} }
    service.pendingAcks.set(key, entry)
    return entry
  }
  store.setMessages(7, [{ id: 'temp-queue-fatal', chatId: 7, author: USER, senderId: 42,
    clientMsgId: 'queue-fatal', content: 'kept', revision: 9, status: 'sending' }])
  await offlineStore.queuePendingMessage({ chatId: 7, senderId: 42, clientMsgId: 'queue-fatal', content: 'kept', messageType: 'text' }, '42')
  addPending('queue-fatal')
  const pendingBefore = await db.pendingMessages.toArray(), transaction = db.transaction
  t.mock.method(db, 'transaction', function (...args) {
    if (args.slice(1, -1).some(table => table === db.pendingMessages)) {
      const error = new Error('SOURCE03 synthetic queue database is closed'); error.name = 'DatabaseClosedError'
      return Promise.reject(error)
    }
    return transaction.apply(this, args)
  })
  const clearQueue = t.mock.method(offlineStore, 'acknowledgePending'), save = t.mock.method(offlineStore, 'saveMessage')
  await service.handleMessageAck({ type: 'MESSAGE_ACK', payload: {
    chatId: 7, author: USER, clientMsgId: 'queue-fatal', serverMsgId: 805, sequenceNumber: 8
  } })
  assert.equal(offlineStore.isAvailable(), false)
  // M3_ACK_QUEUE_CURRENTNESS_NEW_PIN_SOURCE03_20261220_FATAL_UNDEFINED: original safeWrite result, not a manufactured success.
  assert.equal(await clearQueue.mock.calls[0].result, undefined)
  assert.equal(store.getMessages(7)[0].id, 805); assert.equal(store.getMessages(7)[0].status, 'sent')
  assert.equal(receipts.length, 1); assert.equal(service.pendingAcks.size, 0)
  assert.deepEqual(await db.pendingMessages.toArray(), pendingBefore)
  assert.equal(clearQueue.mock.callCount(), 1); assert.equal(save.mock.callCount(), 0)
  const committedBeforeDisabled = await db.messages.toArray()
  assert.equal(committedBeforeDisabled[0].id, 805)
  store.setMessages(7, [{ id: 'temp-disabled', chatId: 7, author: USER, senderId: 42,
    clientMsgId: 'disabled', content: 'latest local', revision: 40, status: 'delivered' }])
  await db.pendingMessages.add({ ownerId: '42', chatId: 7, author: USER, senderId: 42,
    clientMsgId: 'disabled', content: 'latest local', status: 'sending' })
  addPending('disabled')
  const disabledQueueBefore = await db.pendingMessages.toArray()
  await service.handleMessageAck({ type: 'MESSAGE_ACK', payload: {
    chatId: 7, author: USER, clientMsgId: 'disabled', serverMsgId: 806, sequenceNumber: 9
  } })
  assert.equal(store.getMessages(7)[0].id, 806); assert.equal(store.getMessages(7)[0].content, 'latest local')
  assert.equal(store.getMessages(7)[0].revision, 40); assert.equal(store.getMessages(7)[0].status, 'delivered')
  assert.equal(receipts.length, 2); assert.equal(service.pendingAcks.size, 0)
  assert.equal(clearQueue.mock.callCount(), 1); assert.equal(save.mock.callCount(), 0)
  assert.deepEqual(await db.pendingMessages.toArray(), disabledQueueBefore)
  assert.deepEqual(Object.keys(receipts[1]).sort(), ['author', 'chatId', 'sequenceNumber', 'serverMsgId'])
  assert.deepEqual(await db.messages.toArray(), committedBeforeDisabled)
})
// SOURCE03_STORE_REGRESSIONS_END
