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
const { default: offlineStore } = await harness.load('@/services/offlineStore.js')
const { getCacheDatabase, setCacheOwner } = await harness.load('@/services/db.js')
after(() => harness.close())

const USER = { type: 'USER', id: '42' }
const AGENT = { type: 'AGENT', id: '42' }
let ownerSequence = 0

function owner() {
  ownerSequence += 1
  return `c1-offline-${process.pid}-${ownerSequence}`
}

async function resetAccount(account) {
  setCacheOwner(account)
  const db = getCacheDatabase()
  await db.transaction('rw', db.messages, db.chats, db.contacts, db.syncMeta, db.pendingMessages, async () => {
    await db.messages.clear()
    await db.chats.clear()
    await db.contacts.clear()
    await db.syncMeta.clear()
    await db.pendingMessages.clear()
  })
}

test('queue identity is exact and changed target or content is an explicit conflict', async () => {
  const account = owner()
  await resetAccount(account)
  await offlineStore.queuePendingMessage({
    chatId: 7,
    senderId: 42,
    content: 'first body',
    messageType: 'text',
    clientMsgId: 'queue-1'
  }, account)

  await assert.rejects(
    () => offlineStore.queuePendingMessage({
      chatId: 8,
      senderId: 42,
      content: 'first body',
      messageType: 'text',
      clientMsgId: 'queue-1'
    }, account),
    /identity conflict/
  )
  await assert.rejects(
    () => offlineStore.queuePendingMessage({
      chatId: 7,
      senderId: 42,
      content: 'changed body',
      messageType: 'text',
      clientMsgId: 'queue-1'
    }, account),
    /identity conflict/
  )
  assert.deepEqual((await offlineStore.getPendingMessages(account)).map(row => [row.chatId, row.content]), [[7, 'first body']])
})

test('wrong chat, wrong typed author, duplicate and malformed ACK identities do not remove the queue row', async () => {
  const account = owner()
  await resetAccount(account)
  await offlineStore.queuePendingMessage({
    chatId: 7,
    senderId: 42,
    content: 'queued',
    messageType: 'text',
    clientMsgId: 'queue-2'
  }, account)

  for (const identity of [
    { ownerId: account, chatId: 8, author: USER, clientMsgId: 'queue-2' },
    { ownerId: account, chatId: 7, author: AGENT, clientMsgId: 'queue-2' },
    { ownerId: account, chatId: 7, author: USER, clientMsgId: 'other' },
    { ownerId: account, chatId: 7, author: null, clientMsgId: 'queue-2' }
  ]) {
    assert.equal(await offlineStore.acknowledgePending(identity), false)
  }
  assert.equal((await offlineStore.getPendingMessages(account)).length, 1)
  assert.equal(await offlineStore.acknowledgePending({
    ownerId: account, chatId: 7, author: USER, clientMsgId: 'queue-2'
  }), true)
  assert.equal((await offlineStore.getPendingMessages(account)).length, 0)
  assert.equal(await offlineStore.acknowledgePending({
    ownerId: account, chatId: 7, author: USER, clientMsgId: 'queue-2'
  }), false)
})

test('account switch protects both the real account database and its queue rows', async () => {
  const accountA = owner()
  const accountB = owner()
  await resetAccount(accountA)
  await offlineStore.queuePendingMessage({
    chatId: 7,
    senderId: 42,
    content: 'account A',
    messageType: 'text',
    clientMsgId: 'same-client'
  }, accountA)

  setCacheOwner(accountB)
  assert.deepEqual(await offlineStore.getPendingMessages(accountB), [])
  await assert.rejects(
    () => offlineStore.acknowledgePending({
      ownerId: accountA, chatId: 7, author: USER, clientMsgId: 'same-client'
    }),
    /Account changed/
  )

  setCacheOwner(accountA)
  assert.deepEqual((await offlineStore.getPendingMessages(accountA)).map(row => row.content), ['account A'])
})

test('invalid or explicit-null authors cannot overwrite known authors, while legacy USER remains compatible', async () => {
  const account = owner()
  await resetAccount(account)
  const base = {
    id: 101,
    chatId: 7,
    senderId: 42,
    author: USER,
    clientMsgId: 'author-contract',
    content: 'known body',
    createdAt: '2026-12-18T00:00:01.000Z',
    revision: 9
  }
  await offlineStore.saveMessage(base)

  await assert.rejects(
    () => offlineStore.saveMessage({ ...base, author: null, revision: 10 }),
    /known author/
  )
  await assert.rejects(
    () => offlineStore.saveMessage({ ...base, author: { type: 'BOT', id: '42' }, revision: 10 }),
    /invalid explicit author/
  )
  await assert.rejects(
    () => offlineStore.saveMessage({ ...base, author: undefined, revision: 10 }),
    /known author/
  )
  const legacyBase = { ...base }
  delete legacyBase.author
  await offlineStore.saveMessage({ ...legacyBase, senderId: 42, revision: 11 })
  const saved = (await offlineStore.getMessages(7)).find(row => row.id === 101)
  assert.deepEqual(saved.author, USER)
  assert.equal(saved.content, 'known body')
})

test('an unknown author can upgrade to a trusted typed author without inventing an author', async () => {
  const account = owner()
  await resetAccount(account)
  await offlineStore.saveMessage({
    id: 102,
    chatId: 7,
    author: null,
    senderId: null,
    clientMsgId: 'unknown-upgrade',
    content: 'agent body',
    createdAt: '2026-12-18T00:00:02.000Z',
    revision: 1
  })
  const unknown = (await offlineStore.getMessages(7)).find(row => row.id === 102)
  assert.equal(Object.prototype.hasOwnProperty.call(unknown, 'author'), true)
  assert.equal(unknown.author, null)

  await offlineStore.saveMessage({
    id: 102,
    chatId: 7,
    author: AGENT,
    senderId: null,
    clientMsgId: 'unknown-upgrade',
    content: 'agent body',
    createdAt: '2026-12-18T00:00:02.000Z',
    revision: 2
  })
  const upgraded = (await offlineStore.getMessages(7)).find(row => row.id === 102)
  assert.deepEqual(upgraded.author, AGENT)
})

test('server-id hits also check other client rows, while newer edits and temp-to-server migration remain legal', async () => {
  const account = owner()
  await resetAccount(account)
  await offlineStore.saveMessage({
    id: 'temp-1',
    chatId: 7,
    author: USER,
    senderId: 42,
    clientMsgId: 'reuse-client',
    content: 'original',
    createdAt: '2026-12-18T00:00:03.000Z',
    revision: 1,
    status: 'sending'
  })
  await offlineStore.saveMessage({
    id: 201,
    chatId: 7,
    author: USER,
    senderId: 42,
    clientMsgId: 'reuse-client',
    content: 'original',
    createdAt: '2026-12-18T00:00:03.000Z',
    revision: 2,
    status: 'sent'
  })
  const migrated = await offlineStore.getMessages(7)
  assert.equal(migrated.length, 1)
  assert.equal(migrated[0].id, 201)

  await offlineStore.saveMessage({
    id: 201,
    chatId: 7,
    author: USER,
    senderId: 42,
    clientMsgId: 'reuse-client',
    content: 'edited',
    createdAt: '2026-12-18T00:00:03.000Z',
    revision: 3,
    status: 'sent'
  })
  assert.equal((await offlineStore.getMessages(7))[0].content, 'edited')

  await offlineStore.saveMessage({
    id: 202,
    chatId: 7,
    author: AGENT,
    senderId: null,
    clientMsgId: 'reuse-client',
    content: 'agent namespace',
    createdAt: '2026-12-18T00:00:04.000Z',
    revision: 4,
    status: 'sent'
  })
  assert.equal((await offlineStore.getMessages(7)).length, 2)

  await assert.rejects(
    () => offlineStore.saveMessage({
      id: 203,
      chatId: 8,
      author: USER,
      senderId: 42,
      clientMsgId: 'reuse-client',
      content: 'wrong chat',
      createdAt: '2026-12-18T00:00:05.000Z',
      revision: 5
    }),
    /another chat/
  )
  await assert.rejects(
    () => offlineStore.saveMessage({
      id: 204,
      chatId: 7,
      author: USER,
      senderId: 42,
      clientMsgId: 'reuse-client',
      content: 'another server row',
      createdAt: '2026-12-18T00:00:06.000Z',
      revision: 6
    }),
    /another server message/
  )
})

test('message cache preserves delivered state and revision across stale writes', async () => {
  const account = owner()
  await resetAccount(account)
  await offlineStore.saveMessage({
    id: 301,
    chatId: 7,
    author: USER,
    clientMsgId: 'delivered-client',
    content: 'user body',
    createdAt: '2026-12-18T00:00:07.000Z',
    revision: 9,
    status: 'delivered'
  })
  await offlineStore.saveMessage({
    id: 301,
    chatId: 7,
    author: USER,
    clientMsgId: 'delivered-client',
    content: 'stale body',
    createdAt: '2026-12-18T00:00:07.000Z',
    revision: 8,
    status: 'sent'
  })
  const saved = (await offlineStore.getMessages(7)).find(row => row.id === 301)
  assert.equal(saved.status, 'delivered')
  assert.equal(saved.revision, 9)
  assert.equal(saved.content, 'user body')
})

test('a server-id hit still rejects conflicting same-actor client rows, including an omitted incoming client id', async () => {
  await resetAccount(owner())
  const db = getCacheDatabase()
  const base = {
    id: 501, chatId: 7, senderId: 42, author: USER, clientMsgId: 'anchored-client',
    content: 'anchor', revision: 10, createdAt: '2026-12-18T00:00:10.000Z'
  }
  await offlineStore.saveMessage(base)
  // Seed contradictory old cache rows directly. A second saveMessage would
  // reject them before this test could reach the server-id-hit branch.
  const wrongChat = await db.messages.add({ ...base, id: 502, chatId: 8 })
  const before = await db.messages.toArray()
  await assert.rejects(() => offlineStore.saveMessage({ ...base, content: 'edited', revision: 11 }), /another chat/)
  await assert.rejects(() => offlineStore.saveMessage({ ...base, clientMsgId: undefined, revision: 11 }), /another chat/)
  assert.deepEqual(await db.messages.toArray(), before)
  await db.messages.delete(wrongChat)

  const duplicate = { ...base, id: 503 }
  delete duplicate.author // A senderId-only legacy row is still the same USER.
  const sameActor = await db.messages.add(duplicate)
  await assert.rejects(() => offlineStore.saveMessage({ ...base, revision: 11 }), /another server message/)
  await db.messages.delete(sameActor)

  // A different typed namespace is not a conflicting same-actor row, even in
  // another chat with the same numeric actor and client id.
  await db.messages.add({ ...base, id: 504, chatId: 8, author: AGENT, senderId: null })
  await offlineStore.saveMessage({ ...base, content: 'legal edit', revision: 12 })
  assert.equal((await offlineStore.getMessages(7))[0].content, 'legal edit')
  assert.deepEqual((await offlineStore.getMessages(8))[0].author, AGENT)
})

test('senderId-only legacy authors are protected from explicit unknown authors and identity-free writes are read-only', async () => {
  await resetAccount(owner())
  const base = {
    id: 601, chatId: 7, senderId: 42, clientMsgId: 'legacy-protected',
    content: 'legacy canonical', revision: 9, sequenceNumber: 6,
    createdAt: '2026-12-18T00:00:11.000Z'
  }
  await offlineStore.saveMessage(base)
  const [original] = await offlineStore.getMessages(7)
  assert.equal(Object.hasOwn(original, 'author'), false)
  for (const author of [null, undefined, { type: 'BOT', id: '42' }, { type: 'USER', id: '' }]) {
    await assert.rejects(() => offlineStore.saveMessage({ ...base, author, content: 'untrusted', revision: 100 }), /identity conflict/)
  }
  await offlineStore.saveMessage({
    id: 601, chatId: 7, senderId: undefined, clientMsgId: undefined,
    authorHint: 'not authority', content: 'identity-free edit', revision: 100, sequenceNumber: undefined
  })
  assert.deepEqual((await offlineStore.getMessages(7))[0], original)
  await offlineStore.saveMessage({ ...base, content: 'trusted legacy edit', revision: 10 })
  const [edited] = await offlineStore.getMessages(7)
  assert.equal(edited.content, 'trusted legacy edit')
  assert.equal(edited.senderId, 42)
  assert.deepEqual(edited.author, USER)
})

test('undefined partial fields cannot erase canonical ids, typed author metadata, sequence, or revision', async () => {
  await resetAccount(owner())
  const author = { ...AGENT, displayName: 'typed metadata' }
  const base = {
    id: 701, chatId: 7, senderId: null, author, clientMsgId: 'canonical-fields',
    content: 'canonical', revision: 30, sequenceNumber: 15, status: 'delivered',
    createdAt: '2026-12-18T00:00:12.000Z'
  }
  const localId = await offlineStore.saveMessage(base)
  await offlineStore.saveMessage({
    ...base, localId: 9999, clientMsgId: undefined, senderId: undefined,
    revision: undefined, sequenceNumber: undefined, createdAt: undefined, status: 'sent'
  })
  const [saved] = await offlineStore.getMessages(7)
  assert.equal(saved.localId, localId)
  assert.equal(saved.clientMsgId, 'canonical-fields')
  assert.equal(saved.senderId, null)
  assert.equal(saved.revision, 30)
  assert.equal(saved.sequenceNumber, 15)
  assert.equal(saved.createdAt, base.createdAt)
  assert.equal(saved.status, 'delivered')
  assert.deepEqual(saved.author, author)
})

test('trusted author upgrades may fill unknown identity without rolling back a newer cached body', async () => {
  await resetAccount(owner())
  const base = {
    id: 801, chatId: 7, senderId: null, content: 'newer body', revision: 40,
    clientMsgId: 'late-author', createdAt: '2026-12-18T00:00:13.000Z'
  }
  await offlineStore.saveMessage(base)
  assert.equal(Object.hasOwn((await offlineStore.getMessages(7))[0], 'author'), false)
  await offlineStore.saveMessage({ ...base, author: AGENT, content: 'older body', revision: 39 })
  const [upgraded] = await offlineStore.getMessages(7)
  assert.deepEqual(upgraded.author, AGENT)
  assert.equal(upgraded.content, 'newer body')
  assert.equal(upgraded.revision, 40)
  await assert.rejects(() => offlineStore.saveMessage({ ...base, author: USER, revision: 41 }), /another author/)
})

test('server-id reconciliation removes a matching temp peer but keeps the newer delivered server row', async () => {
  await resetAccount(owner())
  const db = getCacheDatabase()
  const base = {
    id: 901, chatId: 7, senderId: 42, author: USER, content: 'edited body', revision: 50,
    clientMsgId: 'dual-cache', createdAt: '2026-12-18T00:00:14.000Z', status: 'delivered'
  }
  const localId = await offlineStore.saveMessage(base)
  await db.messages.add({ ...base, id: 'temp-dual', content: 'original', revision: 1, status: 'sending' })
  await offlineStore.saveMessage({ ...base, content: 'new edit', revision: 51, status: 'sent' })
  const rows = await offlineStore.getMessages(7)
  assert.equal(rows.length, 1)
  assert.equal(rows[0].localId, localId)
  assert.equal(rows[0].id, 901)
  assert.equal(rows[0].content, 'new edit')
  assert.equal(rows[0].revision, 51)
  assert.equal(rows[0].status, 'delivered')
})

test('production batch saves roll back earlier writes and the fixture key counter after an author conflict', async () => {
  await resetAccount(owner())
  const db = getCacheDatabase()
  const base = {
    id: 1001, chatId: 7, senderId: 42, author: USER, content: 'kept', revision: 60,
    clientMsgId: 'batch-kept', createdAt: '2026-12-18T00:00:15.000Z'
  }
  const firstKey = await offlineStore.saveMessage(base)
  const before = await db.messages.toArray()
  await assert.rejects(() => offlineStore.saveMessages([
    { ...base, id: 1002, clientMsgId: 'batch-new' },
    { ...base, author: null, revision: 61 }
  ]), /known author/)
  assert.deepEqual(await db.messages.toArray(), before)
  assert.equal(await offlineStore.saveMessage({ ...base, id: 1003, clientMsgId: 'after-rollback' }), firstKey + 1)
  assert.equal(offlineStore.isAvailable(), true)
})

test('typed outbox acknowledgements and state updates leave AGENT and foreign-owner rows untouched', async () => {
  const account = owner()
  await resetAccount(account)
  const db = getCacheDatabase()
  await offlineStore.queuePendingMessage({
    chatId: 7, senderId: 42, content: 'USER draft', messageType: 'text', clientMsgId: 'typed-outbox'
  }, account)
  await db.pendingMessages.add({ ownerId: account, chatId: 7, author: AGENT, senderId: null,
    content: 'stored AGENT row, not a send route', clientMsgId: 'typed-outbox', status: 'pending' })
  await db.pendingMessages.add({ ownerId: 'foreign-owner', chatId: 7, author: USER, senderId: 42,
    content: 'foreign', clientMsgId: 'typed-outbox', status: 'pending' })
  const identity = { ownerId: account, chatId: 7, author: USER, clientMsgId: 'typed-outbox' }
  assert.equal(await offlineStore.updatePendingState(identity, 'sending'), true)
  assert.deepEqual((await db.pendingMessages.toArray()).map(row => row.status), ['sending', 'pending', 'pending'])
  assert.equal(await offlineStore.acknowledgePending(identity), true)
  assert.deepEqual((await db.pendingMessages.toArray()).map(row => row.content), ['stored AGENT row, not a send route', 'foreign'])
  assert.equal((await offlineStore.getPendingMessages(account)).length, 1)
})

test('the unit fixture clones production cache reads and writes and isolates owner databases', async () => {
  const accountA = owner(), accountB = owner()
  await resetAccount(accountA)
  const message = { id: 1101, chatId: 7, author: { ...AGENT, label: 'original metadata' },
    clientMsgId: 'clone-client', content: 'A', revision: 1, createdAt: '2026-12-18T00:00:16.000Z' }
  await offlineStore.saveMessage(message)
  message.author.label = 'mutated input'
  const [read] = await offlineStore.getMessages(7)
  assert.equal(read.author.label, 'original metadata')
  read.author.label = 'mutated read'
  assert.equal((await offlineStore.getMessages(7))[0].author.label, 'original metadata')
  const dbA = getCacheDatabase()
  await resetAccount(accountB)
  assert.notEqual(getCacheDatabase(), dbA)
  assert.deepEqual(await offlineStore.getMessages(7), [])
  await offlineStore.saveMessage({ ...message, content: 'B' })
  setCacheOwner(accountA)
  assert.equal((await offlineStore.getMessages(7))[0].content, 'A')
})

test('production cache pagination uses compound chat and timestamp order rather than insertion order', async () => {
  await resetAccount(owner())
  for (const [id, chatId, second] of [[1202, 7, 2], [1201, 7, 1], [1203, 7, 3], [1204, 8, 4]]) {
    await offlineStore.saveMessage({ id, chatId, author: USER, content: String(id), clientMsgId: `page-${id}`,
      createdAt: `2026-12-18T00:01:0${second}.000Z`, revision: 1 })
  }
  assert.deepEqual((await offlineStore.getMessages(7, 2)).map(row => row.id), [1202, 1203])
  assert.deepEqual((await offlineStore.getMessages(7, 1, 1)).map(row => row.id), [1202])
  assert.equal(await offlineStore.getLatestMessageTime(7), '2026-12-18T00:01:03.000Z')
})

test('a production revision page rolls back messages, removals, outbox and cursor together on conflict', async () => {
  const account = owner()
  await resetAccount(account)
  const db = getCacheDatabase()
  const base = { id: 1301, chatId: 7, author: USER, senderId: 42, content: 'kept',
    clientMsgId: 'page-kept', createdAt: '2026-12-18T00:02:01.000Z', revision: 60 }
  await offlineStore.saveMessage(base)
  await offlineStore.saveChats([{ id: 7, type: 'group' }, { id: 8, type: 'group' }])
  await offlineStore.saveContacts([{ id: 2, nickname: 'kept contact' }])
  await offlineStore.queuePendingMessage({ chatId: 8, senderId: 42, clientMsgId: 'removed-chat-draft',
    content: 'kept draft', messageType: 'text' }, account)
  await offlineStore.setLastSyncTime('revision', '60')
  const snapshot = async () => ({ messages: await db.messages.toArray(), chats: await db.chats.toArray(),
    contacts: await db.contacts.toArray(), pending: await db.pendingMessages.toArray(), cursor: await db.syncMeta.toArray() })
  const before = await snapshot()
  await assert.rejects(() => offlineStore.applyRevisionPage({
    removedChatIds: [8], removedContactIds: [2],
    messages: [{ ...base, id: 1302, clientMsgId: 'page-new', revision: 61 }, { ...base, author: null, revision: 61 }],
    chats: [], contacts: [], complete: true, revision: 61
  }), /known author/)
  assert.deepEqual(await snapshot(), before)
  assert.equal(await offlineStore.getLastSyncTime('revision'), '60')
})

test('a revision page with explicit unknown author cannot ACK an outbox row merely through isSelf', async () => {
  const account = owner()
  await resetAccount(account)
  await offlineStore.queuePendingMessage({ chatId: 7, senderId: 42, clientMsgId: 'unknown-page',
    content: 'draft', messageType: 'text' }, account)
  const message = { id: 1401, chatId: 7, author: null, senderId: null, isSelf: true,
    clientMsgId: 'unknown-page', content: 'draft', createdAt: '2026-12-18T00:03:01.000Z', revision: 1 }
  const page = { removedChatIds: [], removedContactIds: [], chats: [], contacts: [], complete: true }
  await offlineStore.applyRevisionPage({ ...page, messages: [message], revision: 1 })
  assert.equal((await offlineStore.getPendingMessages(account)).length, 1)
  assert.equal((await offlineStore.getMessages(7))[0].author, null)
  await offlineStore.applyRevisionPage({ ...page, messages: [{ ...message, author: USER, senderId: 42, revision: 2 }], revision: 2 })
  assert.equal((await offlineStore.getPendingMessages(account)).length, 0)
  assert.deepEqual((await offlineStore.getMessages(7))[0].author, USER)
})

test('temp reconciliation promotes server identity without dropping a higher cached revision', async () => {
  await resetAccount(owner())
  const db = getCacheDatabase()
  const base = { id: 1501, chatId: 7, senderId: 42, author: USER, content: 'server body', revision: 70,
    clientMsgId: 'temp-high-peer', createdAt: '2026-12-18T00:04:01.000Z', status: 'delivered' }
  const localId = await offlineStore.saveMessage(base)
  await db.messages.add({ ...base, id: 'temp-high-peer', content: 'higher cached body', revision: 71, status: 'sending' })
  await offlineStore.saveMessage(base)
  const [saved] = await offlineStore.getMessages(7)
  assert.equal((await offlineStore.getMessages(7)).length, 1)
  assert.equal(saved.localId, localId)
  assert.equal(saved.id, 1501)
  assert.equal(saved.revision, 71)
  assert.equal(saved.content, 'higher cached body')
  assert.equal(saved.status, 'delivered')
  assert.equal(saved.createdAt, base.createdAt)

  const temp = { ...base, id: 'temp-high-only', clientMsgId: 'temp-high-only', content: 'newer temp', revision: 80 }
  await offlineStore.saveMessage(temp)
  await offlineStore.saveMessage({ ...temp, id: 1502, content: 'older server snapshot', revision: 79 })
  const promoted = (await offlineStore.getMessages(7)).find(row => row.id === 1502)
  assert.equal(promoted.revision, 80)
  assert.equal(promoted.content, 'newer temp')
  assert.equal(promoted.status, 'delivered')
})
