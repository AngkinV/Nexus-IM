import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createPinia, setActivePinia } from 'pinia'
import { reactive } from 'vue'
import MemoryDexie from '../test/support/memoryDexie.mjs'
import { validateRevisionPage } from './revisionPaging.mjs'
const page = { revision: '9007199254740993', messages: [], chats: [], contacts: [], removedChatIds: [], removedContactIds: [], complete: true, nextCursor: null }
test('revision validation preserves BIGINT strings', () => assert.equal(validateRevisionPage(page).revision, '9007199254740993'))
test('unfinished page must make progress', () => assert.throws(() => validateRevisionPage({ ...page, complete: false, nextCursor: 'same' }, 'same')))
test('final watermark must not carry another cursor', () => assert.throws(() => validateRevisionPage({ ...page, nextCursor: 'next' })))

// SOURCE_ONLY / NOT RUN. Keep all original tests/asserts above. Load the ACTUAL sync, cache,
// namespace and message-store bodies; replace only HTTP/Dexie/user/social-store boundaries.
// This synthetic nested transaction is not real Dexie/IndexedDB, crash or browser evidence.
class ScopedMemoryDexie extends MemoryDexie {
  transaction(mode, ...args) {
    const callback = args.pop()
    if (this.scopeTransaction) return Promise.resolve().then(() => callback(this.scopeTransaction))
    return super.transaction(mode, ...args, async () => {
      const tx = { active: true, aborted: false, abort() { this.aborted = true } }
      this.scopeTransaction = tx
      try {
        const result = await callback(tx)
        if (tx.aborted) throw new Error('Synthetic transaction aborted')
        return result
      } finally { tx.active = false; this.scopeTransaction = null }
    })
  }
}
let fixtureSequence = 0
async function loadProduction(file, f, imports) {
  const url = new URL(file, import.meta.url)
  let source = await readFile(url, 'utf8')
  for (const [original, replacement] of imports) {
    assert.equal(source.split(original).length, 2, `unique boundary import: ${original}`)
    source = source.replace(original, replacement)
  }
  source = source.replace(/from '(pinia|vue|@\/[^']+|\.\.?\/[^']+)'/g, (line, path) => {
    const target = path === 'pinia' || path === 'vue' ? import.meta.resolve(path) :
      path.startsWith('@/') ? new URL(`../${path.slice(2)}`, import.meta.url).href : new URL(path, url).href
    return `from '${target}'`
  })
  const key = `__core1_source_fixture_${++fixtureSequence}`
  globalThis[key] = f
  try {
    return await import(`data:text/javascript;base64,${Buffer.from(`const f = globalThis[${JSON.stringify(key)}];\n${source}`).toString('base64')}`)
  } finally { delete globalThis[key] }
}
const USER = { type: 'USER', id: '42' }, AGENT = { type: 'AGENT', id: '42' }
const dto = (id, revision, chatId = 7, author = USER) => ({ id, chatId, revision, sequenceNumber: id,
  author: { ...author }, senderId: author.type === 'USER' ? Number(author.id) : null,
  clientMsgId: `delta-${id}`, content: `body-${id}`, messageType: 'text', canEdit: false, canRecall: false,
  createdAt: '2026-12-18T13:34:00', isRead: false })
function rawPage(messages, hasMore = false, authoritative = [7], upperRevision = 10, known = [7, 8]) {
  const last = messages.at(-1)
  return { messages, chats: authoritative.map(id => ({ id, type: 'GROUP', unreadCount: 3 })),
    contacts: [{ id: 99, userId: 42, nickname: 'owned' }], upperRevision, hasMore,
    nextRevision: hasMore ? last?.revision : upperRevision, nextId: hasMore ? last?.id : 0,
    revision: hasMore ? null : upperRevision, cursorReliable: true, authoritativeChatIds: authoritative,
    bootstrapChatIds: authoritative.filter(id => !known.includes(id)), removedChatIds: known.filter(id => !authoritative.includes(id)) }
}
function firstPage(authoritative = [7], upper = 10) {
  const messages = Array.from({ length: 100 }, (_, index) => dto(900 + index, 6))
  messages[0].clientMsgId = 'shared'; messages[1] = { ...dto(901, 6, 7, AGENT), clientMsgId: 'shared' }
  delete messages[2].author // Real absent-author legacy USER, not explicit null.
  return rawPage(messages, true, authoritative, upper)
}
const finalPage = () => rawPage([dto(1000, 8)])
const historyDto = id => ({ ...dto(id, id === 200 ? 8 : 2, 9, { type: 'USER', id: '43' }), clientMsgId: `history-${id}` })
const historyPages = () => [
  { messages: Array.from({ length: 100 }, (_, i) => historyDto(101 + i)), hasMore: true, nextBeforeId: 101 },
  { messages: Array.from({ length: 100 }, (_, i) => historyDto(1 + i)), hasMore: false, nextBeforeId: 1 }
]
const deferred = () => { let resolve; const promise = new Promise(done => { resolve = done }); return { promise, resolve } }

async function fixture(deltas = [firstPage(), finalPage()], history = []) {
  const subscribers = new Set()
  const copyResponse = value => value instanceof Error || typeof value === 'function' ? value : structuredClone(value)
  const f = { MemoryDexie: ScopedMemoryDexie, deltas: deltas.map(copyResponse),
    history: history.map(copyResponse), requests: [], attempts: [], order: [], applyCalls: 0, metaCalls: 0,
    deltaCalls: 0, historyCalls: 0, namespaceOverride: null, hook: async () => {},
    session: { owner: 42, token: 'source-token-42', revision: 1, storedToken: 'source-token-42', storedUser: '{"id":42}' } }
  const dbModule = await loadProduction('./db.js', f, [["import Dexie from 'dexie'", 'const Dexie = f.MemoryDexie']])
  f.setCacheOwner = dbModule.setCacheOwner
  f.getCacheOwner = dbModule.getCacheOwner
  f.getCacheDatabase = () => f.namespaceOverride || dbModule.getCacheDatabase()
  f.setCacheOwner(42)
  f.oldDb = f.getCacheDatabase()
  const { default: realCache } = await loadProduction('./offlineStore.js', f, [
    ["import Dexie from 'dexie'", 'const Dexie = f.MemoryDexie'],
    ["import { getCacheDatabase, getCacheOwner } from './db'", 'const { getCacheDatabase, getCacheOwner } = f']
  ])
  f.offlineStore = { ...realCache,
    async getLastSyncTime(type) { ++f.metaCalls; const result = await realCache.getLastSyncTime(type); await f.hook('metadata'); return result },
    async applyRevisionPage(value) {
      ++f.applyCalls; f.order.push('cache-start')
      await realCache.applyRevisionPage(value) // Captures the actual namespace synchronously, before any fake hook.
      await f.hook('cache')
      f.order.push('cache-body-valid')
    }
  }
  f.userStore = reactive({ currentUser: { id: 42 }, token: 'source-token-42',
    captureSession: () => ({ ...f.session }),
    $subscribe(callback) { subscribers.add(callback); return () => subscribers.delete(callback) }
  })
  f.switchAccount = owner => {
    f.session = { owner, token: `source-token-${owner}`, revision: f.session.revision + 1,
      storedToken: `source-token-${owner}`, storedUser: JSON.stringify({ id: owner }) }
    f.setCacheOwner(owner); f.userStore.currentUser = { id: owner }; f.userStore.token = f.session.token
    for (const notify of subscribers) notify()
  }
  f.replaceNamespace = () => { f.setCacheOwner(43); const replacement = dbModule.getCacheDatabase(); f.setCacheOwner(42); f.namespaceOverride = replacement }
  f.apiClient = { async get(url, config) {
    f.attempts.push({ url, authorization: config.headers.Authorization, signal: config.signal })
    await f.hook('dispatch', { url, config })
    // Fake the existing interceptor substituting current credentials; production's dispatch guard
    // must either restore the CAPTURED Authorization or reject before this fake HTTP boundary.
    config.headers.Authorization = `Bearer ${f.session.token}`
    config.headers['X-Nexus-Message-Protocol'] = 'typed-author-v1'
    for (const transform of config.transformRequest) transform(undefined, config.headers)
    if (config.signal.aborted) throw new Error('Synthetic HTTP aborted')
    f.requests.push({ url, params: structuredClone(config.params), headers: { ...config.headers }, signal: config.signal })
    const isDelta = url === '/sync/delta'
    assert.ok(isDelta || url === '/messages/chat/9/window', 'no new delta/history route')
    const ordinal = isDelta ? ++f.deltaCalls : ++f.historyCalls
    const pending = (isDelta ? f.deltas : f.history).shift()
    // A callable is a controlled fake HTTP/repository response, never a production/client-side filter.
    const value = typeof pending === 'function' ? await pending({ url, config, ordinal }) : pending
    if (value instanceof Error) throw value
    assert.notEqual(value, undefined, 'no implicit response, poll or retry')
    await f.hook(isDelta ? 'delta' : 'history', { ordinal, url, config })
    return { status: 200, data: value }
  } }
  setActivePinia(createPinia())
  const { useMessageStore } = await loadProduction('../stores/message.js', f, [
    ["import { useUserStore } from './user'", 'const useUserStore = () => f.userStore'],
    ["import offlineStore from '@/services/offlineStore'", 'const offlineStore = f.offlineStore']
  ])
  f.messageStore = useMessageStore()
  f.chatStore = { chats: [{ id: 7 }, { id: 8 }, { id: 'ai-assistant' }], captureChatRevision: () => ({ owner: '42', revision: 1 }),
    removeChat(id) { f.order.push('remove-chat'); this.chats = this.chats.filter(chat => chat.id !== id) },
    mergeChats(chats, owner) { assert.ok(f.order.includes('cache-body-valid')); assert.equal(owner, f.session.owner); f.order.push('chats'); this.chats = chats }
  }
  f.contactStore = { contacts: [{ id: 42 }, { id: 50 }], captureIdentityRevision: () => ({ owner: '42', revision: 1 }),
    removeContact(id) { f.order.push('remove-contact'); this.contacts = this.contacts.filter(contact => contact.id !== id) },
    mergeContacts(contacts) { assert.ok(f.order.includes('cache-body-valid')); f.order.push('contacts'); this.contacts = contacts }
  }
  f.stores = { userStore: f.userStore, messageStore: f.messageStore, chatStore: f.chatStore, contactStore: f.contactStore }
  const original = { ...dto(900, 12), clientMsgId: 'shared', content: 'original newer', status: 'delivered' }
  const removed = dto(8000, 4, 8)
  await realCache.saveMessages([original, removed])
  await f.oldDb.chats.bulkPut([{ id: 7 }, { id: 8 }]); await f.oldDb.contacts.bulkPut([{ id: 42 }, { id: 50 }])
  await f.oldDb.syncMeta.put({ key: 'revision', timestamp: '5' })
  for (const row of [{ author: USER, ownerId: '42' }, { author: AGENT, ownerId: '42' }, { author: USER, ownerId: '43' }]) {
    await f.oldDb.pendingMessages.add({ ...row, chatId: 7, clientMsgId: 'shared', content: 'original newer', status: 'pending' })
  }
  f.messageStore.setMessages(7, [original]); f.messageStore.setMessages(8, [removed])
  f.original = { messages: await f.oldDb.messages.toArray(), chats: await f.oldDb.chats.toArray(),
    contacts: await f.oldDb.contacts.toArray(), pending: await f.oldDb.pendingMessages.toArray() }
  f.sync = (await loadProduction('./syncService.js', f, [
    ["import apiClient, { resolveFileUrl } from './api'", 'const apiClient = f.apiClient; const resolveFileUrl = value => value || ""'],
    ["import offlineStore from './offlineStore'", 'const offlineStore = f.offlineStore'],
    ["import { getCacheDatabase, getCacheOwner } from './db'", 'const { getCacheDatabase, getCacheOwner } = f']
  ])).default
  f.close = () => f.messageStore.$dispose()
  return f
}
async function unchanged(f, applyCalls = 0, expectedRevision = '5') {
  assert.equal(f.applyCalls, applyCalls)
  assert.equal((await f.oldDb.syncMeta.get('revision')).timestamp, expectedRevision)
  assert.deepEqual(await f.oldDb.messages.toArray(), f.original.messages)
  assert.deepEqual(await f.oldDb.chats.toArray(), f.original.chats)
  assert.deepEqual(await f.oldDb.contacts.toArray(), f.original.contacts)
  assert.deepEqual(await f.oldDb.pendingMessages.toArray(), f.original.pending)
  assert.ok(!f.order.includes('chats')); assert.ok(!f.order.includes('contacts'))
}

test('actual performDeltaSync: same-upper multipage + full new-membership history, cache first, one committed scoped receipt/barrier', async t => {
  const final = rawPage([historyDto(200)], false, [7, 9])
  const f = await fixture([firstPage([7, 9]), final], historyPages()); t.after(f.close)
  const entered = deferred(), release = deferred()
  f.hook = async (stage, info) => { if (stage === 'delta' && info.ordinal === 1) { entered.resolve(); await release.promise } }
  const first = f.sync.performDeltaSync(f.stores), second = f.sync.performDeltaSync(f.stores)
  const barrier = f.sync.waitForDeltaSync(f.stores)
  assert.equal(first, second, 'account-scoped single flight')
  let finished = false; barrier.then(() => { finished = true })
  await entered.promise; await unchanged(f); assert.equal(finished, false)
  release.resolve()
  const result = await first, receipt = await barrier
  assert.deepEqual({ messages: result.messages, chats: result.chats, contacts: result.contacts }, { messages: 101, chats: 2, contacts: 1 })
  assert.equal(receipt, result.receipt); assert.ok(Object.isFrozen(receipt)); assert.equal(receipt.coveredRevision, '10')
  assert.equal(receipt.owner, '42'); assert.equal(receipt.sessionRevision, 1); assert.equal(receipt.pages, 2)
  assert.ok(f.sync.isDeltaSyncReceiptCurrent(f.stores, receipt))
  assert.equal(f.sync.isDeltaSyncReceiptCurrent(f.stores, { ...receipt }), false, 'unbranded copy is not a receipt')
  assert.ok(!JSON.stringify(receipt).includes('source-token'))
  assert.equal(f.applyCalls, 1); assert.equal((await f.oldDb.syncMeta.get('revision')).timestamp, '10')
  const deltas = f.requests.filter(request => request.url === '/sync/delta')
  assert.equal(deltas.length, 2); assert.equal(deltas[0].params.upperRevision, null); assert.equal(deltas[1].params.upperRevision, '10')
  assert.equal(deltas[1].params.afterRevision, '6'); assert.equal(deltas[1].params.afterId, '999')
  const history = f.requests.filter(request => request.url !== '/sync/delta')
  assert.deepEqual(history.map(request => request.params.beforeId), [null, '101'])
  assert.ok(history.every(request => request.params.upperRevision === '10' && request.params.size === 100))
  assert.ok(f.requests.every(request => request.headers.Authorization === 'Bearer source-token-42' && request.signal === deltas[0].signal))
  assert.ok(f.requests.every(request => request.headers['X-Nexus-Message-Protocol'] === 'typed-author-v1'))
  const cached = await f.oldDb.messages.toArray()
  assert.equal(cached.length, 300); assert.ok(!cached.some(message => message.chatId === 8))
  assert.equal(cached.find(message => message.id === 900).content, 'original newer')
  assert.equal(cached.find(message => message.id === 900).revision, 12, 'live/newer row cannot sign covered=12')
  assert.equal(f.messageStore.getMessages(7).length, 100); assert.equal(f.messageStore.getMessages(9).length, 200)
  assert.equal(f.messageStore.getMessages(7).find(message => message.id === 901).isSelf, false)
  assert.deepEqual(f.messageStore.getMessages(7).find(message => message.id === 902).author, USER)
  assert.equal((await f.oldDb.contacts.toArray()).some(contact => contact.id === 50), false)
  const pending = await f.oldDb.pendingMessages.toArray()
  assert.equal(pending.length, 2); assert.ok(pending.some(row => row.author.type === 'AGENT'))
  assert.ok(pending.some(row => row.ownerId === '43'))
  f.switchAccount(43); assert.equal(f.sync.isDeltaSyncReceiptCurrent(f.stores, receipt), false)
})

for (const [name, mutate] of [
  ['null page', () => null], ['missing upper', value => { delete value.upperRevision; return value }],
  ['null upper', value => ({ ...value, upperRevision: null })], ['unsafe numeric upper', value => ({ ...value, upperRevision: 9007199254740992 })],
  ['leading-zero upper', value => ({ ...value, upperRevision: '010' })], ['changed upper', value => ({ ...value, upperRevision: 11, revision: 11, nextRevision: 11 })],
  ['empty hasMore', value => ({ ...value, messages: [], hasMore: true, revision: null, nextRevision: 6, nextId: 999 })],
  ['nonboolean hasMore', value => ({ ...value, hasMore: 'false' })], ['unreliable cursor', value => ({ ...value, cursorReliable: false })],
  ['null messages', value => ({ ...value, messages: null })], ['null terminal revision', value => ({ ...value, revision: null })],
  ['false terminal revision', value => ({ ...value, revision: 9 })], ['terminal row ID instead of sentinel', value => ({ ...value, nextId: 1000 })],
  ['terminal next revision tamper', value => ({ ...value, nextRevision: 9 })], ['noncanonical terminal ID', value => ({ ...value, nextId: '00' })],
  ['backwards message', value => ({ ...value, messages: [dto(899, 6)] })], ['duplicate earlier ID at higher revision', value => ({ ...value, messages: [dto(900, 8)] })],
  ['message beyond upper', value => ({ ...value, messages: [dto(1000, 11)] })], ['unsafe message ID', value => ({ ...value, messages: [dto(9007199254740992, 8)] })],
  ['wrong chat', value => ({ ...value, messages: [dto(1000, 8, 99)] })], ['explicit null author', value => ({ ...value, messages: [{ ...dto(1000, 8), author: null }] })],
  ['invalid author', value => ({ ...value, messages: [dto(1000, 8, 7, { type: 'BOT', id: '42' })] })],
  ['AGENT sender alias', value => ({ ...value, messages: [{ ...dto(1000, 8, 7, AGENT), senderId: 42 }] })],
  ['AGENT capability', value => ({ ...value, messages: [{ ...dto(1000, 8, 7, AGENT), canEdit: true }] })],
  ['other USER capability', value => ({ ...value, messages: [{ ...dto(1000, 8, 7, { type: 'USER', id: '43' }), canRecall: true }] })],
  ['null authoritative membership', value => ({ ...value, authoritativeChatIds: null })], ['duplicate membership', value => ({ ...value, authoritativeChatIds: [7, 7] })],
  ['wrong bootstrap', value => ({ ...value, bootstrapChatIds: [7] })], ['missing removed membership', value => ({ ...value, removedChatIds: [] })],
  ['membership changes between pages', value => rawPage(value.messages, false, [7, 9])], ['missing chat snapshot', value => ({ ...value, chats: [] })],
  ['duplicate contact ID', value => ({ ...value, contacts: [...value.contacts, ...value.contacts] })],
  ['preview explicit unknown author', value => ({ ...value, chats: [{ id: 7, lastMessage: { ...dto(1000, 8), author: null } }] })],
  ['reply from another chat', value => ({ ...value, messages: [{ ...dto(1000, 8), replyToMessageId: 1, replyToMessage: dto(1, 2, 99) }] })]
]) test(`actual performDeltaSync rejects ${name} before ANY cache/covered commit`, async t => {
  const f = await fixture([firstPage(), mutate(finalPage())]); t.after(f.close)
  await assert.rejects(f.sync.performDeltaSync(f.stores))
  await unchanged(f)
  assert.equal(f.messageStore.getMessages(7)[0].content, 'original newer')
  assert.equal(f.messageStore.getMessages(8).length, 1)
})

for (const [name, mutate] of [
  ['tampered page-end cursor', value => ({ ...value, nextRevision: 9 })],
  ['repeated/nonprogress cursor', value => ({ ...value, nextRevision: 5, nextId: 0 })],
  ['duplicate same-page message', value => { value.messages[1] = value.messages[0]; return value }],
  ['descending same-page IDs', value => { [value.messages[0], value.messages[1]] = [value.messages[1], value.messages[0]]; return value }],
  ['equal initial revision with afterId=0', value => { value.messages[0].revision = 5; return value }],
  ['short nonfinal page', value => ({ ...value, messages: value.messages.slice(0, 2) })],
  ['partial-page completed revision', value => ({ ...value, revision: 10 })],
  ['upper before cached revision', value => ({ ...value, upperRevision: 4 })]
]) test(`raw first-page gate rejects ${name}, not merely a converted snapshot`, async t => {
  const f = await fixture([mutate(firstPage())]); t.after(f.close)
  await assert.rejects(f.sync.performDeltaSync(f.stores)); await unchanged(f)
  assert.equal(f.requests.length, 1)
})

test('terminal upper:0 sentinel is valid after rows at that SAME upper, not a backwards cursor', async t => {
  const first = firstPage(); first.messages.forEach(message => { message.revision = 10 }); first.nextRevision = 10
  const f = await fixture([first, rawPage([])]); t.after(f.close)
  const result = await f.sync.performDeltaSync(f.stores)
  assert.equal(result.messages, 100); assert.equal(result.receipt.coveredRevision, '10'); assert.equal(f.applyCalls, 1)
})

test('HTTP 426 typed capability failure rejects untouched, with no alternate protocol/delta/retry', async t => {
  const failure = Object.assign(new Error('Synthetic 426'), { response: { status: 426, headers: { upgrade: 'typed-author-v1' } } })
  const f = await fixture([firstPage(), failure]); t.after(f.close)
  await assert.rejects(f.sync.performDeltaSync(f.stores), error => error.response?.status === 426)
  await unchanged(f); assert.equal(f.requests.length, 2)
})

for (const [name, badHistory] of [
  ['missing messages', { messages: null, hasMore: false, nextBeforeId: null }],
  ['missing empty-page cursor', { messages: [], hasMore: false }],
  ['empty hasMore', { messages: [], hasMore: true, nextBeforeId: 1 }],
  ['cursor not the returned page boundary', { messages: [historyDto(1)], hasMore: false, nextBeforeId: 2 }],
  ['duplicate prior page ID', { messages: [historyDto(101)], hasMore: false, nextBeforeId: 101 }],
  ['descending IDs', { messages: [historyDto(2), historyDto(1)], hasMore: false, nextBeforeId: 1 }],
  ['wrong chat', { messages: [{ ...historyDto(1), chatId: 7 }], hasMore: false, nextBeforeId: 1 }],
  ['cross upper', { messages: [{ ...historyDto(1), revision: 11 }], hasMore: false, nextBeforeId: 1 }]
]) test(`new-membership full history failure (${name}) retains original messages/removals/cursor`, async t => {
  const f = await fixture([firstPage([7, 9])], [historyPages()[0], badHistory]); t.after(f.close)
  await assert.rejects(f.sync.performDeltaSync(f.stores)); await unchanged(f)
  assert.equal(f.messageStore.getMessages(7)[0].content, 'original newer')
  assert.equal(f.messageStore.getMessages(8).length, 1); assert.equal(f.messageStore.getMessages(9).length, 0)
})

test('cache failure AFTER original apply body rolls back all pages/messages/removals/pending/covered and yields no receipt', async t => {
  const f = await fixture(); t.after(f.close)
  f.hook = async stage => { if (stage === 'cache') throw new Error('Synthetic cache commit failure') }
  await assert.rejects(f.sync.performDeltaSync(f.stores), /cache commit failure/); await unchanged(f, 1)
})
test('actual cache upsert author conflict cannot produce half-page success or advance covered', async t => {
  const first = firstPage(); first.messages[0] = { ...dto(900, 6, 7, AGENT), clientMsgId: 'shared' }
  first.messages[1].clientMsgId = 'independent-agent' // Reach the REAL cached-author conflict, not a staged client-ID collision.
  const f = await fixture([first, finalPage()]); t.after(f.close)
  await assert.rejects(f.sync.performDeltaSync(f.stores), /another author/); await unchanged(f, 1)
})
test('original cache revision write failure is rejected/rolled back, never treated as unavailable=zero success', async t => {
  const f = await fixture(); t.after(f.close)
  f.oldDb.syncMeta.put = async () => { throw Object.assign(new Error('Synthetic unavailable cache'), { name: 'QuotaExceededError' }) }
  await assert.rejects(f.sync.performDeltaSync(f.stores)); await unchanged(f, 1)
})

for (const stage of ['metadata', 'dispatch', 'delta', 'history', 'cache']) {
  test(`account/token/revision switch at ${stage} await rejects, aborts captured HTTP and cannot advance either account`, async t => {
    const f = await fixture([firstPage([7, 9]), rawPage([historyDto(200)], false, [7, 9])], historyPages()); t.after(f.close)
    let switched = false
    f.hook = async current => { if (current === stage && !switched) { switched = true; f.switchAccount(43) } }
    await assert.rejects(f.sync.performDeltaSync(f.stores), error => error.code === 'DELTA_SYNC_CANCELLED')
    await unchanged(f, stage === 'cache' ? 1 : 0)
    assert.ok(f.requests.every(request => request.headers.Authorization === 'Bearer source-token-42'))
    assert.ok(f.attempts.every(request => request.authorization === 'Bearer source-token-42' && request.signal.aborted))
    if (stage === 'dispatch') assert.equal(f.requests.length, 0, 'new token never reaches the fake HTTP adapter')
    assert.equal(await f.getCacheDatabase().syncMeta.get('revision'), undefined)
    assert.deepEqual(await f.getCacheDatabase().messages.toArray(), [])
  })
}
for (const stage of ['metadata', 'delta', 'history', 'cache']) {
  test(`namespace-only switch at ${stage} await cannot sign covered or write the other namespace`, async t => {
    const f = await fixture([firstPage([7, 9]), rawPage([historyDto(200)], false, [7, 9])], historyPages()); t.after(f.close)
    let switched = false
    f.hook = async current => { if (current === stage && !switched) { switched = true; f.setCacheOwner(43) } }
    await assert.rejects(f.sync.performDeltaSync(f.stores), error => error.code === 'DELTA_SYNC_CANCELLED')
    await unchanged(f, stage === 'cache' ? 1 : 0)
    assert.equal(await f.getCacheDatabase().syncMeta.get('revision'), undefined)
    assert.deepEqual(await f.getCacheDatabase().messages.toArray(), [])
  })
}
test('same owner with a replaced database identity still rolls back covered after cache await', async t => {
  const f = await fixture(); t.after(f.close)
  f.hook = async stage => { if (stage === 'cache') f.replaceNamespace() }
  await assert.rejects(f.sync.performDeltaSync(f.stores), error => error.code === 'DELTA_SYNC_CANCELLED'); await unchanged(f, 1)
  assert.equal(await f.getCacheDatabase().syncMeta.get('revision'), undefined)
})

test('explicit cancellation rejects ALL shared waiters/barrier, preserves original cache, and does not return partial counts/retry', async t => {
  const f = await fixture(); t.after(f.close)
  const entered = deferred(), release = deferred(), abort = new AbortController()
  f.hook = async stage => { if (stage === 'delta') { entered.resolve(); await release.promise } }
  const first = f.sync.performDeltaSync(f.stores, { signal: abort.signal }), second = f.sync.performDeltaSync(f.stores)
  const barrier = f.sync.waitForDeltaSync(f.stores)
  const rejection = Promise.all([first, second, barrier].map(promise => assert.rejects(promise, error => error.code === 'DELTA_SYNC_CANCELLED')))
  assert.equal(first, second)
  await entered.promise; abort.abort(); assert.equal(f.requests[0].signal.aborted, true); release.resolve()
  await rejection; await unchanged(f); assert.equal(f.requests.length, 1)
})

test('actual pipeline preserves BIGINT decimal cursor/upper strings without rounding', async t => {
  const upper = '9007199254740995', first = firstPage([7], upper), final = finalPage()
  first.messages.forEach(message => { message.revision = '9007199254740993' }); first.nextRevision = '9007199254740993'
  final.messages[0].revision = '9007199254740994'; final.upperRevision = upper; final.revision = upper; final.nextRevision = upper
  const f = await fixture([first, final]); t.after(f.close)
  await f.oldDb.syncMeta.put({ key: 'revision', timestamp: '9007199254740992' })
  const result = await f.sync.performDeltaSync(f.stores)
  assert.equal(result.receipt.coveredRevision, upper); assert.equal((await f.oldDb.syncMeta.get('revision')).timestamp, upper)
  assert.equal(f.requests[1].params.afterRevision, '9007199254740993'); assert.equal(f.requests[1].params.upperRevision, upper)
})
for (const value of ['', '05', '1e2', -1, false, 9007199254740992]) {
  test(`invalid stored covered revision ${String(value)} fails before HTTP, never defaults to zero`, async t => {
    const f = await fixture(); t.after(f.close)
    await f.oldDb.syncMeta.put({ key: 'revision', timestamp: value })
    await assert.rejects(f.sync.performDeltaSync(f.stores)); await unchanged(f, 0, value)
    assert.equal(f.requests.length, 0)
  })
}
test('fatal original metadata read fallback is checked for durability, not treated as an empty new account', async t => {
  const f = await fixture(); t.after(f.close)
  const get = f.oldDb.syncMeta.get.bind(f.oldDb.syncMeta)
  f.oldDb.syncMeta.get = async () => { throw Object.assign(new Error('Synthetic fatal metadata read'), { name: 'QuotaExceededError' }) }
  await assert.rejects(f.sync.performDeltaSync(f.stores), error => error.code === 'DELTA_SYNC_CACHE_UNAVAILABLE')
  f.oldDb.syncMeta.get = get
  await unchanged(f); assert.equal(f.requests.length, 0)
})
test('same-account stored-token/revision changes after HTTP also cancel rather than signing partial coverage', async t => {
  const f = await fixture(); t.after(f.close)
  f.hook = async stage => { if (stage === 'delta') f.session = { ...f.session, storedToken: 'different-source-token', revision: 2 } }
  await assert.rejects(f.sync.performDeltaSync(f.stores), error => error.code === 'DELTA_SYNC_CANCELLED')
  await unchanged(f); assert.equal(f.requests.length, 1)
})

// SOURCE_ONLY / NOT RUN. Controlled server/HTTP boundary models the actual bounded current-row query.
// It does NOT relax validateHistoryWindow, reconstruct historical versions, or filter rows in the client.
function boundedHistoryResponse(persisted, current) {
  return ({ config }) => {
    const { upperRevision, beforeId, size } = config.params
    assert.equal(upperRevision, '10', 'EVERY bootstrap page forwards the first delta upper')
    assert.equal(size, 100)
    if (BigInt(upperRevision) < 0n || BigInt(upperRevision) > BigInt(current())) throw Object.assign(
      new Error('INVALID_HISTORY_UPPER_REVISION'), { response: { status: 400 } })
    // Whole chat, even rows above beforeId: unknown revision cannot be silently classified outside the cut.
    if (persisted.some(row => row.revision == null || row.revision < 0)) throw Object.assign(
      new Error('HISTORY_REVISION_UNPROVABLE'), { response: { status: 409 } })
    const rows = persisted.filter(row => row.chatId === 9 && row.revision <= Number(upperRevision) &&
      (beforeId == null || row.id < Number(beforeId))).sort((left, right) => right.id - left.id)
    const page = rows.slice(0, size), nextBeforeId = page.length ? page.at(-1).id : null
    return { messages: page.reverse().map(row => structuredClone(row)), hasMore: rows.length > size, nextBeforeId }
  }
}

test('commit/edit after first delta upper between history pages: cut-only bootstrap, next original delta unique upsert, covered only after cache commit', async t => {
  const persisted = Array.from({ length: 200 }, (_, index) => historyDto(index + 1))
  let committed = 10
  const history = boundedHistoryResponse(persisted, () => committed)
  const f = await fixture([firstPage([7, 9]), rawPage([], false, [7, 9])], [history, history]); t.after(f.close)
  const entered = deferred(), release = deferred(); let barrierFinished = false
  f.hook = async (stage, info) => {
    if (stage === 'delta' && info.ordinal === 1) {
      persisted.push({ ...historyDto(301), revision: 11, content: 'new after captured upper' }); committed = 11
    }
    if (stage === 'history' && info.ordinal === 1) {
      Object.assign(persisted.find(row => row.id === 2), { revision: 12, content: 'edit before its history page' })
      Object.assign(persisted.find(row => row.id === 200), { revision: 13, content: 'edit after first history page' }); committed = 13
    }
    if (stage === 'history' && info.ordinal === 2) { entered.resolve(); await release.promise }
  }
  const pending = f.sync.performDeltaSync(f.stores), barrier = f.sync.waitForDeltaSync(f.stores)
  barrier.then(() => { barrierFinished = true })
  await entered.promise; await unchanged(f); assert.equal(barrierFinished, false)
  release.resolve()
  const first = await pending; assert.equal(await barrier, first.receipt)
  assert.equal(first.receipt.coveredRevision, '10'); assert.equal(committed, 13)
  assert.equal((await f.oldDb.syncMeta.get('revision')).timestamp, '10'); assert.equal(f.applyCalls, 1)
  assert.deepEqual({ messages: first.messages, chats: first.chats, contacts: first.contacts }, { messages: 100, chats: 2, contacts: 1 })
  assert.equal(f.historyCalls, 2); assert.equal(f.deltaCalls, 2); assert.equal(f.requests.length, 4, 'no infinite retry/background recovery')
  const bootstrap = f.requests.filter(request => request.url === '/messages/chat/9/window')
  assert.deepEqual(bootstrap.map(request => request.params.beforeId), [null, '101'])
  assert.ok(bootstrap.every(request => request.params.upperRevision === '10'))
  const initial = await f.oldDb.messages.toArray()
  assert.ok(!initial.some(row => row.id === 301)); assert.ok(!initial.some(row => row.id === 2), 'no invented pre-edit row/version')
  assert.equal(initial.find(row => row.id === 200).revision, 8); assert.equal(initial.find(row => row.id === 200).content, 'body-200')
  assert.equal(f.messageStore.getMessages(9).length, 199)
  assert.ok(!initial.some(row => row.chatId === 8)); assert.ok(!(await f.oldDb.contacts.toArray()).some(row => row.id === 50))

  f.deltas.push(({ config }) => {
    assert.equal(config.params.afterRevision, '10'); assert.equal(config.params.afterId, '0')
    assert.equal(config.params.upperRevision, null); assert.equal(config.params.knownChatIds, '7,9')
    const rows = persisted.filter(row => row.revision > Number(config.params.afterRevision) && row.revision <= committed)
      .sort((left, right) => left.revision - right.revision || left.id - right.id).map(row => structuredClone(row))
    assert.deepEqual(rows.map(row => row.id), [301, 2, 200])
    return rawPage(rows, false, [7, 9], committed, [7, 9])
  })
  const second = await f.sync.performDeltaSync(f.stores)
  assert.equal(second.messages, 3); assert.equal(second.receipt.coveredRevision, '13'); assert.equal(first.receipt.coveredRevision, '10')
  assert.equal((await f.oldDb.syncMeta.get('revision')).timestamp, '13'); assert.equal(f.applyCalls, 2)
  assert.equal(f.historyCalls, 2, 'next original delta does not invent another bootstrap lane')
  const cached = await f.oldDb.messages.toArray()
  for (const id of [301, 2, 200]) assert.equal(cached.filter(row => row.id === id).length, 1)
  assert.equal(cached.find(row => row.id === 200).content, 'edit after first history page')
  assert.equal(cached.find(row => row.id === 200).revision, 13)
  assert.equal(cached.find(row => row.id === 2).content, 'edit before its history page')
  assert.equal(f.messageStore.getMessages(9).length, 201)
  assert.equal(f.messageStore.getMessages(9).filter(row => row.id === 200).length, 1)
  assert.ok(f.requests.every(request => request.url === '/sync/delta' || request.url === '/messages/chat/9/window'))
})

test('null legacy revision introduced between history pages is explicit 409, not silently excluded/complete', async t => {
  const persisted = Array.from({ length: 200 }, (_, index) => historyDto(index + 1))
  const history = boundedHistoryResponse(persisted, () => 10)
  const f = await fixture([firstPage([7, 9])], [history, history]); t.after(f.close)
  f.hook = async (stage, info) => { if (stage === 'history' && info.ordinal === 1) persisted.find(row => row.id === 200).revision = null }
  await assert.rejects(f.sync.performDeltaSync(f.stores), error => error.response?.status === 409 && error.message === 'HISTORY_REVISION_UNPROVABLE')
  await unchanged(f); assert.equal(f.requests.length, 3); assert.equal(f.messageStore.getMessages(9).length, 0)
})
for (const status of [400, 403, 426]) {
  test(`bootstrap bad upper/permission/cap failure ${status} rejects without original-message loss, covered or retry`, async t => {
    const failure = Object.assign(new Error(`Synthetic bounded history ${status}`), { response: { status } })
    const f = await fixture([firstPage([7, 9])], [failure]); t.after(f.close)
    await assert.rejects(f.sync.performDeltaSync(f.stores), error => error.response?.status === status)
    await unchanged(f); assert.equal(f.requests.length, 2)
    assert.equal(f.messageStore.getMessages(7)[0].content, 'original newer'); assert.equal(f.messageStore.getMessages(8).length, 1)
  })
}
test('valid all-page history with failed final cache commit cannot sign the cut', async t => {
  const persisted = Array.from({ length: 200 }, (_, index) => historyDto(index + 1))
  const history = boundedHistoryResponse(persisted, () => 10)
  const f = await fixture([firstPage([7, 9]), rawPage([], false, [7, 9])], [history, history]); t.after(f.close)
  f.hook = async stage => { if (stage === 'cache') throw new Error('Synthetic cut cache commit failure') }
  await assert.rejects(f.sync.performDeltaSync(f.stores), /cut cache commit failure/); await unchanged(f, 1)
})
