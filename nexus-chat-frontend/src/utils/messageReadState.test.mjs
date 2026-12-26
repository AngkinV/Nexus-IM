import test from 'node:test'
import assert from 'node:assert/strict'
import { canonicalUnsignedDecimal, normalizeMessageReadState } from './messageReadState.mjs'

// SOURCE_ONLY / NOT RUN. Actual production helper; no HTTP, mark-read, app boot or inferred fixtures in production.
const expected = { chatId: 7, userId: 42 }
const proven = () => ({ chatId: 7, reader: { type: 'USER', id: '42' }, userId: 42, proof: 'PROVEN',
  readWatermark: 2, readThrough: { messageId: 20, sequenceNumber: 2 }, latest: { messageId: 30, sequenceNumber: 3 },
  unreadCount: 1, knownUnreadCount: 1, unknownMessageCount: 0, storedUnreadCount: 1, revision: 10, issues: [] })
const normalize = raw => normalizeMessageReadState(raw, expected)
const invalid = raw => assert.throws(() => normalize(raw), error => error.code === 'INVALID_READ_STATE')

test('uses only the real ReadState fields and preserves the server-proven prefix/counts without mutation', () => {
  const raw = proven(), before = structuredClone(raw), state = normalize(raw)
  assert.deepEqual(raw, before)
  assert.deepEqual(Object.keys(state), ['chatId', 'reader', 'userId', 'proof', 'readWatermark', 'readThrough', 'latest',
    'unreadCount', 'knownUnreadCount', 'unknownMessageCount', 'storedUnreadCount', 'revision', 'issues'])
  assert.equal(state.proof, 'PROVEN'); assert.equal(state.readWatermark, '2')
  assert.deepEqual(state.readThrough, { messageId: '20', sequenceNumber: '2' })
  assert.equal(state.unreadCount, '1'); assert.equal(state.knownUnreadCount, '1')
  assert.equal(state.unknownMessageCount, '0'); assert.equal(state.storedUnreadCount, '1')
  assert.equal(state.firstUnread, undefined); assert.equal(state.firstUnreadMessageId, undefined)
  assert.ok(Object.isFrozen(state)); assert.ok(Object.isFrozen(state.issues))
})

test('lossless safe numbers/decimal strings, including BIGINT IDs/sequence/revision', () => {
  for (const value of [0, Number.MAX_SAFE_INTEGER, '9007199254740993', '9223372036854775807']) {
    assert.equal(canonicalUnsignedDecimal(value), String(value))
  }
  const raw = { ...proven(), chatId: '9007199254740993', userId: '9007199254740994',
    reader: { type: 'USER', id: '9007199254740994' }, readWatermark: '9007199254740993',
    readThrough: { messageId: '9007199254740995', sequenceNumber: '9007199254740993' },
    latest: { messageId: '9007199254740996', sequenceNumber: '9007199254740994' }, revision: '9223372036854775807' }
  const state = normalizeMessageReadState(raw, { chatId: raw.chatId, userId: raw.userId })
  assert.equal(state.readWatermark, raw.readWatermark); assert.equal(state.revision, raw.revision)
})

for (const value of [null, undefined, true, -0, -1, 1.5, NaN, Infinity, 9007199254740992,
  '', '00', '01', '+1', '-0', ' 1', '1 ', '1.0', '1e2', '9223372036854775808']) {
  test(`canonical decimal rejects ${String(value)}`, () => assert.throws(() => canonicalUnsignedDecimal(value)))
}

test('explicit proven empty and fully-read chats have genuine zero, not a missing-state fallback', () => {
  const empty = normalize({ ...proven(), readWatermark: 0, readThrough: null, latest: null,
    unreadCount: 0, knownUnreadCount: 0, storedUnreadCount: 0 })
  assert.equal(empty.proof, 'PROVEN'); assert.equal(empty.readWatermark, '0'); assert.equal(empty.unreadCount, '0')
  const full = normalize({ ...proven(), readWatermark: 3, readThrough: { messageId: 30, sequenceNumber: 3 },
    unreadCount: 0, knownUnreadCount: 0, storedUnreadCount: 0 })
  assert.equal(full.readWatermark, full.latest.sequenceNumber); assert.deepEqual(full.readThrough, full.latest)
})

test('UNPROVABLE missing status and count mismatch retain unknown prefix and actual separate counts/issues', () => {
  const missing = normalize({ ...proven(), proof: 'UNPROVABLE', readWatermark: null, readThrough: null,
    unreadCount: null, unknownMessageCount: 2, storedUnreadCount: 0, issues: ['MISSING_READ_STATUS'] })
  assert.equal(missing.readWatermark, null); assert.equal(missing.readThrough, null); assert.equal(missing.unreadCount, null)
  assert.equal(missing.knownUnreadCount, '1'); assert.equal(missing.unknownMessageCount, '2')
  assert.equal(missing.storedUnreadCount, '0'); assert.deepEqual(missing.issues, ['MISSING_READ_STATUS'])
  const mismatch = normalize({ ...proven(), proof: 'UNPROVABLE', readWatermark: null, readThrough: null,
    storedUnreadCount: 9, issues: ['UNREAD_COUNT_MISMATCH'] })
  assert.equal(mismatch.unreadCount, '1'); assert.equal(mismatch.storedUnreadCount, '9'); assert.equal(mismatch.readWatermark, null)
  const sequence = normalize({ ...proven(), proof: 'UNPROVABLE', readWatermark: null, readThrough: null,
    latest: null, issues: ['MISSING_SEQUENCE'] })
  assert.equal(sequence.latest, null); assert.equal(sequence.unreadCount, '1')
})

test('missing legacy evidence and unknownMessageCount=null cannot be interpreted as read/zero success', () => {
  const absent = normalize(null)
  assert.equal(absent.reader, null); assert.equal(absent.chatId, null); assert.equal(absent.userId, null)
  assert.equal(absent.proof, 'UNPROVABLE'); assert.equal(absent.unreadCount, null); assert.equal(absent.readWatermark, null)
  const legacy = normalize({ chatId: 7, reader: { type: 'USER', id: '42' }, userId: 42, storedUnreadCount: 0 })
  assert.equal(legacy.proof, 'UNPROVABLE'); assert.equal(legacy.knownUnreadCount, null)
  assert.equal(legacy.unknownMessageCount, null); assert.equal(legacy.unreadCount, null); assert.equal(legacy.revision, null)
  assert.ok(legacy.issues.includes('MISSING_READ_EVIDENCE'))
  for (const field of ['unknownMessageCount', 'knownUnreadCount']) {
    const unknown = normalize({ ...proven(), [field]: null })
    assert.equal(unknown.proof, 'UNPROVABLE'); assert.equal(unknown.readWatermark, null); assert.equal(unknown.unreadCount, null)
    assert.equal(unknown[field], null); assert.ok(unknown.issues.includes('MISSING_READ_EVIDENCE'))
  }
})

for (const [name, change] of [
  ['AGENT reader', { reader: { type: 'AGENT', id: '42' } }], ['bad actor', { reader: { type: 'BOT', id: '42' } }],
  ['missing actor', { reader: null }], ['other USER', { reader: { type: 'USER', id: '43' } }],
  ['noncanonical USER', { reader: { type: 'USER', id: '042' } }], ['other chat', { chatId: 8 }], ['other userId', { userId: 43 }],
  ['zero chat', { chatId: 0 }], ['unsafe userId', { userId: 9007199254740992 }], ['bad proof', { proof: 'READ' }],
  ['bad revision', { revision: '01' }], ['unsafe revision', { revision: 9007199254740992 }], ['negative count', { unreadCount: -1 }],
  ['bad known count', { knownUnreadCount: '1.0' }], ['unknown count with exact count', { unknownMessageCount: 1 }],
  ['known count mismatch', { knownUnreadCount: 2 }], ['stored count mismatch', { storedUnreadCount: 0 }],
  ['missing stored count', { storedUnreadCount: null }], ['stored Integer overflow', { storedUnreadCount: '2147483648' }],
  ['PROVEN issues', { issues: ['MISSING_READ_STATUS'] }], ['duplicate issues', { issues: ['x', 'x'] }],
  ['invalid issues', { issues: [null] }], ['negative watermark', { readWatermark: -1 }],
  ['prefix without boundary', { readThrough: null }], ['boundary without prefix', { readWatermark: null }],
  ['zero boundary ID', { readThrough: { messageId: 0, sequenceNumber: 2 } }],
  ['missing sequence', { readThrough: { messageId: 20, sequenceNumber: null } }],
  ['zero sequence', { latest: { messageId: 30, sequenceNumber: 0 } }],
  ['watermark disagreement', { readWatermark: 1 }], ['beyond latest', { latest: { messageId: 10, sequenceNumber: 1 } }],
  ['same ID different sequence', { latest: { messageId: 20, sequenceNumber: 3 } }],
  ['partial equal-sequence group', { latest: { messageId: 21, sequenceNumber: 2 } }],
  ['empty with unread', { latest: null }], ['zero unread before latest', { unreadCount: 0, knownUnreadCount: 0, storedUnreadCount: 0 }],
  ['UNPROVABLE positive prefix', { proof: 'UNPROVABLE', issues: ['UNREAD_COUNT_MISMATCH'] }],
  ['UNPROVABLE no issues', { proof: 'UNPROVABLE', readWatermark: null, readThrough: null }],
  ['missing sequence with latest', { proof: 'UNPROVABLE', readWatermark: null, readThrough: null, issues: ['MISSING_SEQUENCE'] }]
]) test(`actual record rejects ${name}`, () => invalid({ ...proven(), ...change }))
