'use strict'
// Synthetic private homes only. No hook/CLI invocation, process scan, network or real user metadata.
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const os = require('node:os')
const F = require('./local-discovery-files.cjs')
const C = require('./local-codex-hook.cjs')
const R = require('./local-codex-registry.cjs')

const EPOCH = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
const NEXT_EPOCH = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
const INSTANCE = '11111111-1111-4111-8111-111111111111'
const NEXT_INSTANCE = '22222222-2222-4222-8222-222222222222'
const NOW = 1_700_000_000_000
const KEY = Buffer.alloc(32, 7)
const RAW_ID = 'private-codex-session-93'
function raw(event = 'SessionStart', changes = {}) {
  return Buffer.from(JSON.stringify({ hook_event_name: event, session_id: RAW_ID,
    cwd: '/synthetic/private/worktree', model: { id: 'synthetic-private-model' },
    transcript_path: '/synthetic/private/transcript.jsonl',
    ...(event === 'SessionStart' ? { source: 'startup' } : event === 'SessionEnd' ? { reason: 'other' } : { turn_id: 'private-turn' }),
    ...changes }))
}
function context(changes = {}) {
  return { authorized: true, accountId: '41', authorizationEpoch: EPOCH, hmacKey: KEY, now: NOW,
    receiver: { instanceId: INSTANCE, generation: 1, expectedGeneration: 0 }, ...changes }
}
function fixture(t, owner = '41', epoch = EPOCH) {
  const root = process.env.NEXUS_TEST_ROOT
  const temp = fs.realpathSync(os.tmpdir())
  if (!root || !path.isAbsolute(root) || !path.resolve(root).startsWith(temp + path.sep)) throw new Error('Owned temporary fixture root required')
  F.noSymlinkParents(root); F.ownedDir(root, { privateDir: true })
  const home = fs.mkdtempSync(path.join(root, 'codex-'))
  t.after(() => fs.rmSync(home, { recursive: true, force: true }))
  const p = F.paths(home); F.prepare(p)
  const grant = { version: 1, serverInstanceId: NEXT_INSTANCE, secret: '1'.repeat(64),
    apiPrefix: '/api/local-agent-discovery', owner, device: INSTANCE, authorizationEpoch: epoch }
  F.writeJson(p.server, grant)
  return { p, grant, directory: path.join(p.root, 'codex'), filename: path.join(p.root, 'codex', 'registry.json'),
    registry: R.createCodexRegistry({ home }), state() { return F.readJson(this.filename, R.MAX_REGISTRY_BYTES) } }
}
function safe(record) {
  assert.equal(C.validLifecycleRecord(record), true)
  assert.equal(record.lifecycle, 'unmatched'); assert.equal(record.taskState, 'unknown')
  assert.equal(record.processId, null); assert.equal(record.observationOnly, true); assert.deepEqual(record.capabilities, [])
  const serialized = JSON.stringify(record)
  for (const secret of [RAW_ID, '/synthetic/private/worktree', '/synthetic/private/transcript.jsonl',
    'synthetic-private-model', 'private-turn', KEY.toString('hex')]) assert.equal(serialized.includes(secret), false)
}

test('real lifecycle adapter output is securely persisted at the one fixed Nexus path', t => {
  const f = fixture(t), trusted = context()
  const expected = C.adaptLifecycleEvent(C.parseInput(raw()), { accountId: trusted.accountId,
    authorizationEpoch: trusted.authorizationEpoch, hmacKey: trusted.hmacKey, now: trusted.now, receiver: trusted.receiver })
  assert.deepEqual(f.registry.recordEvent(raw(), trusted), { status: 'recorded', observationOnly: true })
  const state = f.state()
  assert.equal(R.validRegistry(state), true); assert.deepEqual(state.records, [expected]); safe(state.records[0])
  assert.equal(fs.lstatSync(f.directory).mode & 0o777, 0o700)
  assert.equal(fs.lstatSync(f.filename).mode & 0o777, 0o600)
  assert.equal(fs.lstatSync(f.filename).uid, F.UID()); assert.equal(fs.lstatSync(f.filename).nlink, 1)
  assert.deepEqual(fs.readdirSync(f.directory), ['registry.json'], 'Lock and atomic temporary files are cleaned')
})

test('raw session identity is account-scoped HMAC; caller fields cannot forge authorization', t => {
  const first = fixture(t), other = fixture(t, '42')
  first.registry.recordEvent(raw(), context())
  other.registry.recordEvent(raw(), context({ accountId: '42' }))
  assert.notEqual(first.state().records[0].sessionId, other.state().records[0].sessionId)
  for (const changes of [{ accountId: '42' }, { authorizationEpoch: NEXT_EPOCH }, { generation: 99 },
    { instanceId: NEXT_INSTANCE }, { prompt: 'synthetic-private-prompt' }, { last_assistant: 'synthetic-private-answer' }]) {
    assert.throws(() => first.registry.recordEvent(raw('SessionStart', changes), context()), /SCHEMA_UNSUPPORTED/)
  }
  assert.throws(() => first.registry.recordEvent(raw(), context({ authorized: false })), /CONTEXT_UNAVAILABLE/)
  assert.throws(() => first.registry.recordEvent(raw(), context({ accountId: '42' })), /STALE_AUTHORIZATION/)
})

test('writer only receives lifecycle metadata; rejected/unknown stdin may already contain sensitive content', t => {
  const f = fixture(t)
  for (const event of ['UserPromptSubmit', 'Stop', 'Interrupt']) {
    assert.throws(() => f.registry.recordEvent(raw(event), context()), /LIFECYCLE_ONLY/)
  }
  const secret = 'synthetic-secret-already-present-in-stdin'
  const bytes = raw('UnknownOfficialEvent', { prompt: secret })
  assert.equal(bytes.includes(secret), true, 'Received then rejected is not the same as never received')
  assert.throws(() => f.registry.recordEvent(bytes, context()), error =>
    /^CODEX_HOOK_[A-Z_]+$/.test(error.message) && !error.message.includes(secret))
  assert.equal(fs.existsSync(f.filename), false)
})

test('strict own-data context and receiver reject inherited fields and accessors without evaluating them', t => {
  const f = fixture(t)
  let reads = 0
  const accessor = context()
  Object.defineProperty(accessor, 'accountId', { enumerable: true, get() { reads++; return '41' } })
  assert.throws(() => f.registry.recordEvent(raw(), accessor), /CONTEXT_UNAVAILABLE/)
  const receiver = { instanceId: INSTANCE, expectedGeneration: 0 }
  Object.defineProperty(receiver, 'generation', { enumerable: true, get() { reads++; return 1 } })
  assert.throws(() => f.registry.recordEvent(raw(), context({ receiver })), /GENERATION_UNAVAILABLE/)
  assert.throws(() => f.registry.recordEvent(raw(), Object.create(context())), /CONTEXT_UNAVAILABLE/)
  assert.throws(() => f.registry.recordEvent(raw(), { ...context(), [Symbol('secret')]: 'private' }), /CONTEXT_UNAVAILABLE/)
  assert.equal(reads, 0); assert.equal(fs.existsSync(f.filename), false)
})

test('known stale generations are rejected and an indistinguishable late End remains only unknown/unmatched', t => {
  const f = fixture(t)
  f.registry.recordEvent(raw(), context())
  const restarted = { instanceId: NEXT_INSTANCE, generation: 2, expectedGeneration: 1 }
  f.registry.recordEvent(raw('SessionStart', { source: 'resume' }), context({ now: NOW + 10, receiver: restarted }))
  const before = fs.readFileSync(f.filename)
  assert.throws(() => f.registry.recordEvent(raw('SessionEnd'), context({ now: NOW + 20,
    receiver: { instanceId: INSTANCE, generation: 1, expectedGeneration: 1 } })), /STALE_GENERATION/)
  assert.deepEqual(fs.readFileSync(f.filename), before)
  const current = { instanceId: NEXT_INSTANCE, generation: 2, expectedGeneration: 2 }
  assert.equal(f.registry.recordEvent(raw('SessionEnd'), context({ now: NOW + 30, receiver: current })).status, 'candidate')
  const record = f.state().records[0]
  safe(record); assert.equal(record.event, 'SessionEnd'); assert.equal(record.generation, 2)
  assert.equal(record.instanceId, NEXT_INSTANCE); assert.equal(record.firstSeenAtMs, NOW + 10)
  assert.throws(() => f.registry.recordEvent(raw('SessionEnd'), context({ now: NOW + 40, receiver: current })), /DUPLICATE_EVENT/)
})

test('End without a generation, reversed time and retrying the old start CAS never mutate metadata', t => {
  const f = fixture(t)
  assert.throws(() => f.registry.recordEvent(raw('SessionEnd'), context()), /GENERATION_UNAVAILABLE/)
  assert.equal(fs.existsSync(f.filename), false)
  f.registry.recordEvent(raw(), context())
  const before = fs.readFileSync(f.filename)
  assert.throws(() => f.registry.recordEvent(raw(), context({ now: NOW + 1 })), /STALE_GENERATION/)
  assert.throws(() => f.registry.recordEvent(raw('SessionEnd'), context({ now: NOW - 1,
    receiver: { instanceId: INSTANCE, generation: 1, expectedGeneration: 1 } })), /CLOCK_REVERSED/)
  assert.deepEqual(fs.readFileSync(f.filename), before)
})

test('cross-account and old-epoch envelopes fail closed rather than implicitly resetting someone else metadata', t => {
  const f = fixture(t)
  f.registry.recordEvent(raw(), context())
  const original = f.state()
  for (const changes of [{ accountId: '42' }, { authorizationEpoch: NEXT_EPOCH }]) {
    const changed = { ...original, ...changes, records: [] }
    F.writeJson(f.filename, changed)
    const before = fs.readFileSync(f.filename)
    assert.throws(() => f.registry.recordEvent(raw(), context()), /STALE_AUTHORIZATION/)
    assert.deepEqual(fs.readFileSync(f.filename), before)
  }
})

test('unsafe symlink, hardlink and permissive file/directory cannot be read or overwritten', t => {
  const f = fixture(t)
  f.registry.recordEvent(raw(), context())
  const bytes = fs.readFileSync(f.filename), victim = path.join(f.p.home, 'synthetic-victim')
  fs.writeFileSync(victim, 'synthetic-victim-unchanged', { mode: 0o600 })
  fs.unlinkSync(f.filename); fs.symlinkSync(victim, f.filename)
  assert.throws(() => f.registry.recordEvent(raw(), context()), /REGISTRY_UNAVAILABLE/)
  assert.equal(fs.readFileSync(victim, 'utf8'), 'synthetic-victim-unchanged')
  fs.unlinkSync(f.filename); fs.writeFileSync(f.filename, bytes, { mode: 0o600 })
  const hardlink = path.join(f.p.home, 'synthetic-hardlink')
  fs.linkSync(f.filename, hardlink)
  assert.throws(() => f.registry.recordEvent(raw(), context()), /REGISTRY_UNAVAILABLE/)
  fs.unlinkSync(hardlink)
  fs.chmodSync(f.filename, 0o644)
  assert.throws(() => f.registry.recordEvent(raw(), context()), /REGISTRY_UNAVAILABLE/)
  fs.chmodSync(f.filename, 0o600); fs.chmodSync(f.directory, 0o755)
  assert.throws(() => f.registry.recordEvent(raw(), context()), /REGISTRY_UNAVAILABLE/)
  fs.chmodSync(f.directory, 0o700); fs.chmodSync(f.p.nexus, 0o755)
  assert.throws(() => f.registry.recordEvent(raw(), context()), /REGISTRY_UNAVAILABLE/)
})

test('a Codex directory symlink never creates or changes a record at its destination', t => {
  const f = fixture(t), destination = path.join(f.p.home, 'synthetic-other-directory')
  fs.mkdirSync(destination, { mode: 0o700 }); fs.symlinkSync(destination, f.directory)
  assert.throws(() => f.registry.recordEvent(raw(), context()), /REGISTRY_UNAVAILABLE/)
  assert.deepEqual(fs.readdirSync(destination), [])
})

test('file byte bound, strict schema, duplicate JSON keys and unsafe counters are rejected', t => {
  const f = fixture(t)
  f.registry.recordEvent(raw(), context())
  const original = fs.readFileSync(f.filename), record = f.state().records[0]
  fs.writeFileSync(f.filename, Buffer.alloc(R.MAX_REGISTRY_BYTES + 1, 32))
  assert.throws(() => f.registry.recordEvent(raw(), context()), /REGISTRY_UNAVAILABLE/)
  for (const changes of [{ cwd: '/synthetic/private' }, { lifecycle: 'ended' }, { taskState: 'running' },
    { processId: 'fake-pid' }, { generation: Number.MAX_SAFE_INTEGER + 1 }, { capabilities: ['send'] }]) {
    F.writeJson(f.filename, { version: 1, accountId: '41', authorizationEpoch: EPOCH, records: [{ ...record, ...changes }] })
    assert.throws(() => f.registry.recordEvent(raw(), context()), /INVALID_RECORD/)
  }
  fs.writeFileSync(f.filename, original.toString().replace('"version":1', '"version":1,"version":1'))
  assert.throws(() => f.registry.recordEvent(raw(), context()), /INVALID_RECORD/)
})

test('maximum entries reject a new identity without evicting unknown/end candidates', t => {
  const f = fixture(t)
  for (let index = 0; index < R.MAX_ENTRIES; index++) {
    f.registry.recordEvent(raw('SessionStart', { session_id: 'synthetic-session-' + index }), context({ now: NOW + index }))
  }
  assert.equal(f.state().records.length, R.MAX_ENTRIES)
  const before = fs.readFileSync(f.filename)
  assert.throws(() => f.registry.recordEvent(raw(), context()), /REGISTRY_LIMIT/)
  assert.deepEqual(fs.readFileSync(f.filename), before)
})

test('an existing lock rejects a concurrent receiver and never steals/removes its lock', t => {
  const f = fixture(t)
  f.registry.recordEvent(raw(), context())
  const before = fs.readFileSync(f.filename), lock = path.join(f.directory, 'registry.lock')
  F.withLock(lock, () => {
    assert.throws(() => f.registry.recordEvent(raw('SessionEnd'), context({ now: NOW + 1,
      receiver: { instanceId: INSTANCE, generation: 1, expectedGeneration: 1 } })), /REGISTRY_UNAVAILABLE/)
    assert.equal(fs.existsSync(lock), true); assert.deepEqual(fs.readFileSync(f.filename), before)
  })
  assert.equal(fs.existsSync(lock), false)
})

test('atomic CAS preserves a concurrent change instead of overwriting it', t => {
  const f = fixture(t)
  f.registry.recordEvent(raw(), context())
  const raced = f.state(); raced.records[0].observedAtMs = NOW + 500
  const raceBytes = Buffer.from(JSON.stringify(raced) + '\n'), original = F.atomicWrite
  t.after(() => { F.atomicWrite = original })
  F.atomicWrite = (file, bytes, options) => {
    if (file === f.filename) fs.writeFileSync(file, raceBytes)
    return original(file, bytes, options)
  }
  assert.throws(() => f.registry.recordEvent(raw('SessionEnd'), context({ now: NOW + 10,
    receiver: { instanceId: INSTANCE, generation: 1, expectedGeneration: 1 } })), /REGISTRY_UNAVAILABLE/)
  assert.deepEqual(fs.readFileSync(f.filename), raceBytes)
})

test('current authorization is reread before committing and a revocation cannot reopen observation', t => {
  const f = fixture(t)
  f.registry.recordEvent(raw(), context())
  const before = fs.readFileSync(f.filename), original = F.readBytes
  let changed = false
  t.after(() => { F.readBytes = original })
  F.readBytes = (file, ...args) => {
    const bytes = original(file, ...args)
    if (file === f.filename && !changed) {
      changed = true
      F.writeJson(f.p.server, { ...f.grant, owner: null, device: null, authorizationEpoch: null })
    }
    return bytes
  }
  assert.throws(() => f.registry.recordEvent(raw('SessionEnd'), context({ now: NOW + 10,
    receiver: { instanceId: INSTANCE, generation: 1, expectedGeneration: 1 } })), /STALE_AUTHORIZATION/)
  assert.deepEqual(fs.readFileSync(f.filename), before)
})

test('actual controlled writer produces the shared synthetic metadata consumed by Java and the frontend', t => {
  const epoch = '55555555-5555-4555-8555-555555555555'
  const f = fixture(t, '41', epoch), rawId = 'synthetic-codex-session'
  let instance
  for (let generation = 1; generation <= 17; generation++) {
    instance = generation === 17 ? 'dddddddd-dddd-4ddd-8ddd-dddddddddddd'
      : generation.toString(16).padStart(8, '0') + '-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
    f.registry.recordEvent(raw('SessionStart', { session_id: rawId,
      source: generation === 1 ? 'startup' : generation === 17 ? 'fork' : 'resume' }), context({
      authorizationEpoch: epoch, now: 1_000_100 - (17 - generation) * 10,
      receiver: { instanceId: instance, generation, expectedGeneration: generation - 1 }
    }))
  }
  f.registry.recordEvent(raw('SessionEnd', { session_id: rawId }), context({
    authorizationEpoch: epoch, now: 1_000_200, receiver: { instanceId: instance, generation: 17, expectedGeneration: 17 }
  }))
  const shared = JSON.parse(fs.readFileSync(path.join(__dirname,
    '../../nexus-chat-backend/src/test/resources/local-agent-discovery/wire-contract.json'), 'utf8'))
  assert.deepEqual(f.state(), shared.codexMetadata, 'Golden metadata must come from the real adapter/secure writer, not a descriptor')
  safe(f.state().records[0])
  assert.equal(shared.codexMixed.sessions.find(row => row.agentKind === 'codex').lifecycle, 'unmatched')
})

test('duplicate-key current authorization metadata is invalid and cannot reopen the registry', t => {
  const f = fixture(t)
  f.registry.recordEvent(raw(), context())
  const before = fs.readFileSync(f.filename)
  const damaged = JSON.stringify(f.grant).replace('"owner":"41"', '"owner":"42","owner":"41"') + '\n'
  fs.writeFileSync(f.p.server, damaged)
  assert.throws(() => f.registry.recordEvent(raw('SessionEnd'), context({ now: NOW + 10,
    receiver: { instanceId: INSTANCE, generation: 1, expectedGeneration: 1 } })), /AUTHORIZATION_UNAVAILABLE/)
  assert.deepEqual(fs.readFileSync(f.filename), before)
})
