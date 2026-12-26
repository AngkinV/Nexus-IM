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
const {
  isMessageSelf,
  matchesTemporaryMessage,
  messageAuthorKey,
  messageAuthorLabel,
  messageTailKey,
  normalizeMessageAuthor,
  resolveMessageAuthor,
  sameMessageAuthor,
  sameMessageClientId,
  sameMessageIdentity,
  messageAckKey,
  resolveAckAuthor
} = await harness.load('@/utils/messageAuthor.mjs')
after(() => harness.close())

test('legacy DTOs recover USER(senderId) and current USER author is self', () => {
  const legacy = normalizeMessageAuthor({ senderId: 42, senderName: 'Me' }, '42')
  assert.deepEqual(legacy.author, { type: 'USER', id: '42' })
  assert.equal(legacy.isSelf, true)
  assert.equal(isMessageSelf({ author: { type: 'USER', id: 42 } }, '42'), true)
  assert.equal(messageAuthorLabel(legacy, '42', { selfLabel: 'Me' }), 'Me')
})

test('AGENT sharing a numeric id with the current USER is never self', () => {
  const agent = normalizeMessageAuthor({
    senderId: 42,
    author: { type: 'AGENT', id: '42', agentKey: 'assistant-a' },
    senderName: 'Assistant'
  }, 42)
  assert.equal(agent.isSelf, false)
  assert.equal(isMessageSelf(agent, 42), false)
  assert.equal(messageAuthorLabel(agent, 42, { selfLabel: 'Me' }), 'Assistant')
  assert.notEqual(messageAuthorKey(agent), messageAuthorKey({ author: { type: 'USER', id: '42' } }))
})

test('cache restoration adds legacy authors and retains cached and typed fields', () => {
  const cached = normalizeMessageAuthor({
    id: 'm1',
    senderId: 7,
    status: 'sent',
    sourceHint: 'kept',
    replyToMessage: {
      senderId: 8,
      author: { type: 'AGENT', id: '8', providerKey: 'p1' },
      senderNickname: 'Agent'
    }
  }, 7)
  assert.deepEqual(cached.author, { type: 'USER', id: '7' })
  assert.equal(cached.isSelf, true)
  assert.equal(cached.status, 'sent')
  assert.equal(cached.sourceHint, 'kept')
  assert.deepEqual(cached.replyToMessage.author, { type: 'AGENT', id: '8', providerKey: 'p1' })
  assert.equal(cached.replyToMessage.isSelf, false)
  for (const author of [null, undefined]) {
    const restored = normalizeMessageAuthor({ ...cached, author, canEdit: true, canRecall: true,
      replyToMessage: { senderId: 7, author, isSelf: true, canEdit: true, canRecall: true } }, 7)
    assert.equal(resolveMessageAuthor(restored), null)
    assert.equal(restored.author, author)
    assert.equal(restored.isSelf, false)
    assert.equal(restored.canEdit, false)
    assert.equal(restored.canRecall, false)
    assert.equal(restored.replyToMessage.author, author)
    assert.equal(restored.replyToMessage.isSelf, false)
    assert.equal(restored.replyToMessage.canEdit, false)
    assert.equal(restored.replyToMessage.canRecall, false)
  }
})

test('USER and AGENT sharing author, temp and client ids remain distinct', () => {
  const user = { id: 'temp-shared', senderId: 42, clientMsgId: 'shared', content: 'same' }
  const agent = { ...user, author: { type: 'AGENT', id: '42' } }
  assert.equal(sameMessageAuthor(user, agent), false)
  assert.equal(sameMessageClientId(user, agent), false)
  assert.equal(sameMessageIdentity(user, agent), false)
  assert.equal(matchesTemporaryMessage(user, agent), false)
  assert.notEqual(messageTailKey(user), messageTailKey(agent))
})

test('different AGENT authors never merge by shared clientMsgId or nullable senderId', () => {
  const first = { id: 'temp-shared', senderId: null, clientMsgId: 'shared', author: { type: 'AGENT', id: 'assistant-a' } }
  const second = { ...first, author: { type: 'AGENT', id: 'assistant-b' } }
  assert.equal(sameMessageAuthor(first, second), false)
  assert.equal(sameMessageClientId(first, second), false)
  assert.equal(sameMessageIdentity(first, second), false)
  assert.equal(matchesTemporaryMessage(first, second), false)
  assert.notEqual(messageTailKey(first), messageTailKey(second))
})

test('legacy USER and typed USER reconcile and retain a stable optimistic tail', () => {
  const temporary = { id: 'temp-send', senderId: 42, clientMsgId: 'request-a', content: 'hello' }
  const server = { id: 101, author: { type: 'USER', id: '42' }, clientMsgId: 'request-a', content: 'hello' }
  assert.equal(sameMessageAuthor(temporary, server), true)
  assert.equal(sameMessageClientId(temporary, server), true)
  assert.equal(sameMessageIdentity(temporary, server), true)
  assert.equal(matchesTemporaryMessage(temporary, server), true)
  assert.equal(messageTailKey(temporary), messageTailKey(server))
  assert.equal(sameMessageIdentity(server, { id: '101', senderId: '42' }), true)
})

test('temporary replacement requires the author and known request id before content', () => {
  const temporary = { id: 'temp-send', senderId: 42, clientMsgId: 'request-a', content: 'hello' }
  const differentRequest = { id: 101, senderId: 42, clientMsgId: 'request-b', content: 'hello' }
  assert.equal(matchesTemporaryMessage(temporary, differentRequest), false)
  assert.equal(sameMessageIdentity(temporary, differentRequest), false)
  assert.equal(matchesTemporaryMessage(temporary, { id: 101, senderId: 42, content: 'hello' }), true)
  assert.equal(matchesTemporaryMessage(temporary, { id: 102, senderId: 43, content: 'hello' }), false)

  const agentTemporary = { ...temporary, author: { type: 'AGENT', id: 'assistant-a' } }
  assert.equal(matchesTemporaryMessage(agentTemporary, { id: 101, author: agentTemporary.author, content: 'hello' }), false)
  assert.equal(matchesTemporaryMessage(agentTemporary, { id: 101, author: agentTemporary.author, clientMsgId: 'request-a' }), true)
  assert.equal(matchesTemporaryMessage({ ...temporary, id: 101 }, temporary), false)
})

test('ACK client-id matching is scoped to the authenticated USER author', () => {
  const legacyAck = normalizeMessageAuthor({ clientMsgId: 'shared', senderId: 42 }, 42)
  const user = { id: 'temp-shared', clientMsgId: 'shared', author: { type: 'USER', id: '42' } }
  const agent = { ...user, author: { type: 'AGENT', id: '42' } }
  assert.equal(isMessageSelf(legacyAck, 42), true)
  assert.equal(sameMessageClientId(user, legacyAck), true)
  assert.equal(sameMessageClientId(agent, legacyAck), false)
  assert.equal(sameMessageClientId(user, { clientMsgId: 'shared' }), false)
  assert.equal(isMessageSelf({ ...legacyAck, author: agent.author }, 42), false)
})

test('strict ACK keys include chat and typed author, with only absent-author USER compatibility', () => {
  const user = { chatId: 7, clientMsgId: 'ack-1', author: { type: 'USER', id: '42' } }
  const agent = { ...user, author: { type: 'AGENT', id: '42' } }
  assert.equal(messageAckKey(user), JSON.stringify(['7', 'USER', '42', 'ack-1']))
  assert.notEqual(messageAckKey(user), messageAckKey(agent))
  assert.notEqual(messageAckKey(user), messageAckKey({ ...user, chatId: 8 }))
  assert.deepEqual(resolveAckAuthor({ chatId: 7, clientMsgId: 'ack-1' }, { fallbackUserId: 42 }), { type: 'USER', id: '42' })
  assert.equal(messageAckKey({ chatId: 7, clientMsgId: 'ack-1' }, { fallbackUserId: 42 }), messageAckKey(user))

  for (const author of [null, undefined, 'USER:42', [], { type: 'BOT', id: '42' }, { type: 'USER', id: '' }]) {
    assert.equal(messageAckKey({ ...user, author }, { fallbackUserId: 42 }), null)
    assert.equal(resolveAckAuthor({ ...user, author }, { fallbackUserId: 42 }), null)
  }
  assert.equal(messageAckKey({ chatId: 7, clientMsgId: 'ack-1' }), null)
})

test('malformed explicit authors fail closed instead of falling back to senderId', () => {
  const user = { senderId: 42, clientMsgId: 'shared' }
  for (const author of [null, undefined, 'USER:42', [], { type: 'BOT', id: '42' }, { type: 'AGENT' }, { type: 'USER', id: '' }, { type: 'USER', id: NaN }]) {
    const malformed = { ...user, author }
    assert.equal(resolveMessageAuthor(malformed), null)
    assert.equal(messageAuthorKey(malformed), null)
    assert.equal(isMessageSelf(malformed, 42), false)
    assert.equal(sameMessageAuthor(malformed, malformed), false)
    assert.equal(sameMessageClientId(malformed, user), false)
    assert.equal(normalizeMessageAuthor(malformed, 42).canEdit, false)
    assert.equal(normalizeMessageAuthor(malformed, 42).canRecall, false)
    assert.equal(normalizeMessageAuthor(malformed, 42).isSelf, false)
    assert.equal(sameMessageIdentity(malformed, user), false)
    assert.equal(matchesTemporaryMessage({ ...user, id: 'temp-shared' }, malformed), false)
    assert.notEqual(messageTailKey(malformed), messageTailKey(user))
  }
})

test('tail keys separate author/client boundaries and client ids from server ids', () => {
  const user = { type: 'USER', id: '42' }
  assert.notEqual(
    messageTailKey({ author: user, id: 99, clientMsgId: '123' }),
    messageTailKey({ author: user, id: 123 })
  )
  assert.notEqual(
    messageTailKey({ author: { type: 'AGENT', id: 'assistant:a' }, clientMsgId: 'b' }),
    messageTailKey({ author: { type: 'AGENT', id: 'assistant' }, clientMsgId: 'a:b' })
  )
})

test('reconciliation keeps three authors with one clientMsgId but matches each own retry', () => {
  const rows = [
    { id: 101, senderId: 42, clientMsgId: 'shared' },
    { id: 102, author: { type: 'AGENT', id: '42' }, clientMsgId: 'shared' },
    { id: 103, author: { type: 'AGENT', id: 'assistant-b' }, clientMsgId: 'shared' }
  ]
  for (let index = 0; index < rows.length; index++) {
    assert.equal(rows.slice(0, index).some(existing => sameMessageIdentity(existing, rows[index])), false)
    assert.equal(rows.filter(existing => sameMessageIdentity(existing, { ...rows[index], id: undefined })).length, 1)
  }
  assert.equal(new Set(rows.map(messageTailKey)).size, 3)
})
