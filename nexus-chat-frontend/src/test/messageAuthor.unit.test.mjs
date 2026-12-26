import test from 'node:test'
import assert from 'node:assert/strict'
import {
  isMessageSelf,
  matchesTemporaryMessage,
  messageAckKey,
  messageAuthorKey,
  messageTailKey,
  normalizeMessageAuthor,
  resolveAckAuthor,
  resolveMessageAuthor,
  sameMessageClientId,
  sameMessageIdentity
} from '../utils/messageAuthor.mjs'

// Optional dependency-free unit entry. The four directed SSR entries remain
// intact; these assertions import the actual pure production helper directly.
// No browser globals, Vite, Pinia, Dexie, fixtures, services, or network.
const USER = { type: 'USER', id: '42' }
const AGENT = { type: 'AGENT', id: '42' }

test('pure ACK identity keeps chat, typed namespace and client id boundaries', () => {
  const message = { chatId: 7, author: USER, clientMsgId: 'pure-client' }
  assert.equal(messageAckKey(message), JSON.stringify(['7', 'USER', '42', 'pure-client']))
  assert.notEqual(messageAckKey(message), messageAckKey({ ...message, chatId: 8 }))
  assert.notEqual(messageAckKey(message), messageAckKey({ ...message, author: AGENT }))
  assert.notEqual(messageAckKey(message), messageAckKey({ ...message, clientMsgId: 'other-client' }))
  for (const invalid of [{ ...message, chatId: 0 }, { ...message, chatId: '07' },
    { ...message, clientMsgId: '' }, { ...message, clientMsgId: ' \t' }, { ...message, clientMsgId: 1 }]) {
    assert.equal(messageAckKey(invalid), null)
  }
})

test('pure ACK fallback applies only to an absent author, never explicit unknown or malformed author', () => {
  const legacy = { chatId: 7, clientMsgId: 'pure-client', senderId: 42 }
  assert.deepEqual(resolveAckAuthor(legacy, { fallbackUserId: 42 }), USER)
  assert.equal(messageAckKey(legacy, { fallbackUserId: 42 }), messageAckKey({ ...legacy, author: USER }))
  for (const author of [null, undefined, [], 'USER:42', { type: 'BOT', id: '42' },
    { type: 'USER', id: 0 }, { type: 'USER', id: '01' }, { type: 'USER', id: 1.5 }]) {
    const explicit = { ...legacy, author }
    assert.equal(resolveAckAuthor(explicit, { fallbackUserId: 42 }), null)
    assert.equal(messageAckKey(explicit, { fallbackUserId: 42 }), null)
  }
})

test('pure ACK rules do not replace general typed-author and optimistic reconciliation behavior', () => {
  const legacy = { id: 'temp-pure', chatId: 7, senderId: 42, clientMsgId: 'pure-client', content: 'kept' }
  const server = { ...legacy, id: 101, author: USER }
  const agent = { ...server, author: AGENT }
  assert.equal(sameMessageIdentity(legacy, server), true)
  assert.equal(sameMessageIdentity(legacy, agent), false)
  assert.notEqual(messageAuthorKey(server), messageAuthorKey(agent))
  const metadata = { ...AGENT, displayName: 'Agent', providerKey: 'kept-provider' }
  const normalized = normalizeMessageAuthor({ ...server, author: metadata }, 42)
  assert.deepEqual(normalized.author, metadata)
  assert.equal(normalized.isSelf, false)
  assert.equal(normalized.canEdit, false)
  assert.equal(normalized.canRecall, false)
  assert.equal(normalized.author, metadata)
  const userMetadata = { ...USER, displayName: 'Me', providerKey: 'kept-user-field' }
  const typedUser = normalizeMessageAuthor({ ...server, author: userMetadata }, 42)
  assert.equal(typedUser.author, userMetadata)
  assert.equal(typedUser.isSelf, true)
  assert.equal(messageAckKey({ ...server, author: metadata }), messageAckKey(agent))
})

test('pure author presence survives cache-shaped restoration and never merges with legacy USER', () => {
  const legacy = { id: 'temp-presence', senderId: 42, clientMsgId: 'pure-presence', content: 'kept' }
  assert.deepEqual(resolveMessageAuthor(legacy), USER)
  assert.equal(isMessageSelf(legacy, 42), true)
  for (const author of [null, undefined]) {
    const explicit = { ...legacy, author, isSelf: true, canEdit: true, canRecall: true }
    const restored = normalizeMessageAuthor(structuredClone({ ...explicit, replyToMessage: explicit }), 42)
    assert.equal(resolveMessageAuthor(explicit), null)
    assert.equal(Object.hasOwn(restored, 'author'), true)
    assert.equal(restored.author, author)
    assert.equal(restored.content, 'kept')
    assert.equal(restored.isSelf, false)
    assert.equal(restored.canEdit, false)
    assert.equal(restored.canRecall, false)
    assert.equal(restored.replyToMessage.author, author)
    assert.equal(restored.replyToMessage.isSelf, false)
    assert.equal(restored.replyToMessage.canEdit, false)
    assert.equal(restored.replyToMessage.canRecall, false)
    assert.equal(messageAuthorKey(restored), null)
    assert.equal(sameMessageClientId(restored, legacy), false)
    assert.equal(sameMessageIdentity(restored, legacy), false)
    assert.equal(matchesTemporaryMessage(legacy, restored), false)
    assert.notEqual(messageTailKey(restored), messageTailKey(legacy))
  }
})
