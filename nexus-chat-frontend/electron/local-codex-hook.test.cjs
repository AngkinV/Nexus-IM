'use strict'
const test = require('node:test')
const assert = require('node:assert/strict')
const C = require('./local-codex-hook.cjs')

const RAW_SESSION = 'codex-private-session-93'
const HMAC_KEY = Buffer.alloc(32, 7)
const EPOCH = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
const BASE_NOW = 1_700_000_000_000
const ALLOWED_RECORD_FIELDS = [
  'version', 'agentKind', 'accountId', 'authorizationEpoch', 'sessionId', 'instanceId', 'generation',
  'event', 'source', 'startSource', 'reason', 'lifecycle', 'processId', 'taskState', 'firstSeenAtMs',
  'observedAtMs', 'observationOnly', 'capabilities'
].sort()

function rawEvent(event = 'SessionStart', overrides = {}) {
  const common = {
    hook_event_name: event,
    session_id: RAW_SESSION,
    transcript_path: '/private/volatile/path/with unknown format.jsonl',
    cwd: '/private/worktree/do-not-persist',
    model: { id: 'model-private-name', display_name: 'private display' }
  }
  const specifics = event === 'SessionStart' ? { source: 'startup' } :
    event === 'SessionEnd' ? { reason: 'other' } : { turn_id: 'turn-opaque-771' }
  return Buffer.from(JSON.stringify({ ...common, ...specifics, ...overrides }))
}
function parsed(event, overrides) { return C.parseInput(rawEvent(event, overrides)) }
function adapt(event, previous = null, now = BASE_NOW, overrides = {}, extra = {}) {
  return C.adaptEvent(parsed(event, overrides), {
    accountId: '41', authorizationEpoch: EPOCH, hmacKey: HMAC_KEY,
    now, previous, ...(previous ? { expectedGeneration: previous.generation } : {}), ...extra
  })
}

function assertSafeRecord(record) {
  assert.equal(C.validRecord(record), true)
  assert.deepEqual(Object.keys(record).sort(), ALLOWED_RECORD_FIELDS)
  assert.equal(record.agentKind, 'codex')
  assert.equal(record.source, 'codex-hook')
  assert.equal(record.processId, null)
  assert.equal(record.observationOnly, true)
  assert.deepEqual(record.capabilities, [])
  assert.match(record.sessionId, /^[a-f0-9]{64}$/)
  const serialized = JSON.stringify(record)
  for (const secret of [RAW_SESSION, '/private/volatile/path/with unknown format.jsonl', '/private/worktree/do-not-persist', 'model-private-name', 'private display', 'turn-opaque-771']) {
    assert.equal(serialized.includes(secret), false, `record must not retain ${secret}`)
  }
}

test('strict parser accepts only documented hook metadata and discards content-bearing fields', () => {
  const value = C.parseInput(rawEvent('SessionStart'))
  assert.deepEqual(Object.keys(value).sort(), ['event', 'sessionId', 'startSource'].sort())
  assert.equal(value.event, 'SessionStart')
  assert.equal(value.startSource, 'startup')
  assert.equal(value.sessionId, RAW_SESSION, 'raw id exists only in transient parsed input needed for HMAC')
})

test('event mapping keeps every Codex session unmatched and emits only bounded metadata', () => {
  const start = adapt('SessionStart')
  assertSafeRecord(start)
  assert.equal(start.lifecycle, 'unmatched')
  assert.equal(start.taskState, 'unknown')
  assert.equal(start.generation, 1)
  assert.equal(start.startSource, 'startup')

  const submit = adapt('UserPromptSubmit', start, BASE_NOW + 10)
  assertSafeRecord(submit)
  assert.equal(submit.lifecycle, 'unmatched')
  assert.equal(submit.taskState, 'running')
  assert.equal(submit.processId, null)
  assert.equal(submit.instanceId, start.instanceId)
  assert.equal(submit.firstSeenAtMs, start.firstSeenAtMs)

  const stop = adapt('Stop', submit, BASE_NOW + 20)
  assert.equal(stop.taskState, 'idle')
  assert.equal(stop.lifecycle, 'unmatched')
  const interrupt = adapt('Interrupt', stop, BASE_NOW + 30)
  assert.equal(interrupt.taskState, 'unknown')
  assert.equal(interrupt.lifecycle, 'unmatched')

  const ended = adapt('SessionEnd', interrupt, BASE_NOW + 40)
  assertSafeRecord(ended)
  assert.equal(ended.lifecycle, 'ended')
  assert.equal(ended.reason, 'other')
  assert.equal(ended.taskState, 'unknown')
  assert.equal(ended.processId, null)
})

test('session identity is account-scoped HMAC and never exposes the key or raw id', () => {
  const original = adapt('SessionStart')
  const otherAccount = C.adaptEvent(parsed('SessionStart'), {
    accountId: '42', authorizationEpoch: EPOCH, hmacKey: HMAC_KEY, now: BASE_NOW
  })
  const otherKey = C.adaptEvent(parsed('SessionStart'), {
    accountId: '41', authorizationEpoch: EPOCH, hmacKey: Buffer.alloc(32, 8), now: BASE_NOW
  })
  assert.notEqual(original.sessionId, otherAccount.sessionId)
  assert.notEqual(original.sessionId, otherKey.sessionId)
  assert.equal(JSON.stringify(original).includes(HMAC_KEY.toString()), false)
})

test('restart sources and ended sessions advance generation and rotate the instance', () => {
  const first = adapt('SessionStart')
  const prompting = adapt('UserPromptSubmit', first, BASE_NOW + 10)
  const resumed = adapt('SessionStart', prompting, BASE_NOW + 20, { source: 'resume' })
  assertSafeRecord(resumed)
  assert.equal(resumed.generation, 2)
  assert.notEqual(resumed.instanceId, first.instanceId)
  assert.equal(resumed.firstSeenAtMs, BASE_NOW + 20)
  assert.equal(resumed.taskState, 'unknown')

  const promptingAgain = adapt('UserPromptSubmit', resumed, BASE_NOW + 30)
  assert.equal(promptingAgain.taskState, 'running')
  const ended = adapt('SessionEnd', promptingAgain, BASE_NOW + 40)
  const next = adapt('SessionStart', ended, BASE_NOW + 50, { source: 'startup' })
  assert.equal(next.generation, 3)
  assert.notEqual(next.instanceId, ended.instanceId)
  assert.equal(next.firstSeenAtMs, BASE_NOW + 50)
})

test('duplicates, out-of-order events, stale epochs/generations, and reversed time fail closed', () => {
  const first = adapt('SessionStart')
  assert.throws(() => adapt('SessionStart', first, BASE_NOW + 1), /DUPLICATE_EVENT/)
  assert.throws(() => adapt('UserPromptSubmit', adapt('UserPromptSubmit', first, BASE_NOW + 1), BASE_NOW + 2), /DUPLICATE_EVENT/)
  assert.throws(() => adapt('SessionEnd', first, BASE_NOW - 1), /CLOCK_REVERSED/)
  assert.equal(adapt('Stop', first, BASE_NOW + 1).taskState, 'unknown', 'stop without a prompt submit stays unknown')
  assert.throws(() => C.adaptEvent(parsed('UserPromptSubmit'), {
    accountId: '41', authorizationEpoch: EPOCH, hmacKey: HMAC_KEY, now: BASE_NOW + 1, previous: first
  }), /GENERATION_UNAVAILABLE/)
  assert.throws(() => C.adaptEvent(parsed('UserPromptSubmit'), {
    accountId: '41', authorizationEpoch: EPOCH, hmacKey: HMAC_KEY, now: BASE_NOW + 1,
    previous: first, expectedGeneration: 2
  }), /STALE_GENERATION/)
  assert.throws(() => C.adaptEvent(parsed('UserPromptSubmit'), {
    accountId: '41', authorizationEpoch: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', hmacKey: HMAC_KEY,
    now: BASE_NOW + 1, previous: first
  }), /STALE_GENERATION/)
  assert.throws(() => adapt('UserPromptSubmit', first, BASE_NOW - 1), /CLOCK_REVERSED/)
})

test('input shape, event enums, identity lengths, and byte limits are strict', () => {
  assert.throws(() => C.parseInput(Buffer.from('[]')), /SCHEMA_UNSUPPORTED/)
  assert.throws(() => C.parseInput(Buffer.from('{')), /INVALID_JSON/)
  assert.throws(() => C.parseInput(Buffer.alloc(C.MAX_INPUT_BYTES + 1, 32)), /INPUT_LIMIT/)
  assert.throws(() => C.parseInput(rawEvent('SessionStart', { unexpected: 'value' })), /SCHEMA_UNSUPPORTED/)
  assert.throws(() => C.parseInput(rawEvent('SessionStart', { accountId: '41' })), /SCHEMA_UNSUPPORTED/)
  assert.throws(() => C.parseInput(rawEvent('SessionStart', { source: 'unknown' })), /SCHEMA_UNSUPPORTED/)
  assert.throws(() => C.parseInput(rawEvent('SessionEnd', { reason: 'window_closed' })), /SCHEMA_UNSUPPORTED/)
  assert.throws(() => C.parseInput(rawEvent('Stop', { turn_id: undefined })), /SCHEMA_UNSUPPORTED/)
  assert.throws(() => C.parseInput(rawEvent('SessionStart', { session_id: 'x'.repeat(C.MAX_SESSION_ID_LENGTH + 1) })), /SCHEMA_UNSUPPORTED/)
  assert.throws(() => C.parseInput(rawEvent('UserPromptSubmit', { turn_id: 'x'.repeat(161) })), /SCHEMA_UNSUPPORTED/)
  const maximum = C.parseInput(rawEvent('SessionStart', { session_id: 's'.repeat(C.MAX_SESSION_ID_LENGTH) }))
  assert.equal(maximum.sessionId.length, C.MAX_SESSION_ID_LENGTH)
})

test('account, epoch, and HMAC key must come from trusted context', () => {
  assert.throws(() => C.adaptEvent(parsed('SessionStart'), { accountId: '41', authorizationEpoch: EPOCH, hmacKey: Buffer.alloc(31), now: BASE_NOW }), /CONTEXT_UNAVAILABLE/)
  assert.throws(() => C.adaptEvent(parsed('SessionStart'), { accountId: '', authorizationEpoch: EPOCH, hmacKey: HMAC_KEY, now: BASE_NOW }), /CONTEXT_UNAVAILABLE/)
  assert.throws(() => C.adaptEvent(parsed('SessionStart'), { accountId: 41, authorizationEpoch: EPOCH, hmacKey: HMAC_KEY, now: BASE_NOW }), /CONTEXT_UNAVAILABLE/)
  assert.throws(() => C.adaptEvent(parsed('SessionStart'), { accountId: '41', authorizationEpoch: '', hmacKey: HMAC_KEY, now: BASE_NOW }), /CONTEXT_UNAVAILABLE/)
  assert.throws(() => C.contextFromEnv({}), /CONTEXT_UNAVAILABLE/)
  const key = Buffer.alloc(32, 9)
  const loaded = C.contextFromEnv({ NEXUS_CODEX_ACCOUNT_ID: '41', NEXUS_CODEX_AUTHORIZATION_EPOCH: EPOCH,
    NEXUS_CODEX_SESSION_HMAC_KEY: key.toString('base64url') })
  const record = C.adaptEvent(parsed('SessionStart'), { ...loaded, now: BASE_NOW })
  assertSafeRecord(record)
})

function lifecycle(event = 'SessionStart', previous = null, now = BASE_NOW, receiver = {
  instanceId: '11111111-1111-4111-8111-111111111111', generation: 1, expectedGeneration: 0
}, overrides = {}) {
  return C.adaptLifecycleEvent(parsed(event, overrides), { accountId: '41', authorizationEpoch: EPOCH,
    hmacKey: HMAC_KEY, now, receiver, previous })
}

test('controlled lifecycle adapter takes instance/generation only from the trusted receiver', () => {
  const start = lifecycle()
  assert.equal(C.validLifecycleRecord(start), true)
  assert.equal(start.instanceId, '11111111-1111-4111-8111-111111111111')
  assert.equal(start.generation, 1); assert.equal(start.lifecycle, 'unmatched'); assert.equal(start.taskState, 'unknown')
  assert.equal(start.processId, null); assert.deepEqual(start.capabilities, [])
  assert.deepEqual(Object.keys(start).sort(), ALLOWED_RECORD_FIELDS)
  for (const secret of [RAW_SESSION, '/private/worktree/do-not-persist', 'model-private-name']) {
    assert.equal(JSON.stringify(start).includes(secret), false)
  }
})

test('controlled End is only a candidate, and never confirms a task or closes the new generation', () => {
  const start = lifecycle()
  const receiver = { instanceId: '22222222-2222-4222-8222-222222222222', generation: 2, expectedGeneration: 1 }
  const resumed = lifecycle('SessionStart', start, BASE_NOW + 10, receiver, { source: 'resume' })
  assert.throws(() => lifecycle('SessionEnd', resumed, BASE_NOW + 20,
    { instanceId: start.instanceId, generation: 1, expectedGeneration: 1 }), /STALE_GENERATION/)
  const ended = lifecycle('SessionEnd', resumed, BASE_NOW + 30, { ...receiver, expectedGeneration: 2 })
  assert.equal(C.validLifecycleRecord(ended), true); assert.equal(ended.event, 'SessionEnd')
  assert.equal(ended.generation, 2); assert.equal(ended.lifecycle, 'unmatched'); assert.equal(ended.taskState, 'unknown')
  assert.equal(ended.processId, null); assert.equal(ended.firstSeenAtMs, resumed.firstSeenAtMs)
  assert.deepEqual(ended.capabilities, [])
  assert.equal(C.validLifecycleRecord({ ...ended, lifecycle: 'ended' }), false)
})

test('controlled lifecycle path rejects turn events, unknown fields and unsafe own-data without reading getters', () => {
  for (const event of ['UserPromptSubmit', 'Stop', 'Interrupt']) assert.throws(() => lifecycle(event), /LIFECYCLE_ONLY/)
  const value = parsed('SessionStart')
  assert.throws(() => C.adaptLifecycleEvent({ ...value, accountId: '42' }, {}), /SCHEMA_UNSUPPORTED/)
  let reads = 0
  const accessor = { ...value }
  Object.defineProperty(accessor, 'sessionId', { enumerable: true, get() { reads++; return RAW_SESSION } })
  assert.throws(() => C.adaptLifecycleEvent(accessor, {}), /SCHEMA_UNSUPPORTED/)
  assert.equal(reads, 0)
  assert.equal(C.validLifecycleRecord(Object.create(lifecycle())), false)
})

test('controlled lifecycle path rejects known duplicate CAS, reversed clocks and cross-epoch previous records', () => {
  const start = lifecycle(), current = { instanceId: start.instanceId, generation: 1, expectedGeneration: 1 }
  assert.throws(() => lifecycle('SessionStart', start, BASE_NOW + 1), /STALE_GENERATION/)
  assert.throws(() => lifecycle('SessionEnd', start, BASE_NOW - 1, current), /CLOCK_REVERSED/)
  assert.throws(() => C.adaptLifecycleEvent(parsed('SessionEnd'), { accountId: '41',
    authorizationEpoch: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', hmacKey: HMAC_KEY,
    now: BASE_NOW + 1, receiver: current, previous: start }), /STALE_GENERATION/)
  const end = lifecycle('SessionEnd', start, BASE_NOW + 10, current)
  assert.throws(() => lifecycle('SessionEnd', end, BASE_NOW + 20, current), /DUPLICATE_EVENT/)
})
