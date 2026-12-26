// Pi 1.10.0 contract: synthetic homes and events only; no real CLI or settings access.
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')
const { stripTypeScriptTypes } = require('node:module')
const F = require('./local-discovery-files.cjs')
const M = require('./local-pi-monitor.cjs')
const I = require('./local-pi-install.cjs')
const B = require('./local-discovery-bridge.cjs')
const ROOT = process.env.NEXUS_TEST_TMP
const TEMP = fs.realpathSync(require('node:os').tmpdir())
if (!ROOT || !path.isAbsolute(ROOT) || !path.resolve(ROOT).startsWith(TEMP + path.sep)) throw new Error('Owned temporary fixture root required')
F.noSymlinkParents(ROOT); F.ownedDir(ROOT, { privateDir: true })
const homes = new Set()
const EPOCH = '11111111-1111-4111-8111-111111111111', NEXT = '22222222-2222-4222-8222-222222222222'
const identity = { pid: 120, processStartEpochSeconds: 1000 }
function fixture() {
  const home = fs.mkdtempSync(path.join(ROOT, 'pi-')); homes.add(home)
  const p = F.paths(home); F.prepare(p); return p
}
test.afterEach(() => { for (const home of homes) fs.rmSync(home, { recursive: true, force: true }); homes.clear() })
function enable(p, epoch = EPOCH) { I.monitorState({ home: p.home, epoch, enabled: true }) }
function event(name = 'session_start', reason = 'startup', sessionId = 'fixture-pi-session') { return { name, reason, sessionId } }
function write(p, value = event(), now = 1000100, who = identity) { return M.writeRecord(value, { home: p.home, identity: who, now }) }
function record(p, sessionId = 'fixture-pi-session', who = identity) { return F.readJson(path.join(p.piSessions, M.sessionKey(sessionId, who.pid, who.processStartEpochSeconds) + '.json')) }
function denyOtherReads(allowed) {
  return new Proxy(allowed, { get(object, key) { if (!Object.hasOwn(object, key)) throw new Error('Forbidden fixture field: ' + String(key)); return object[key] } })
}
function context(id = 'fixture-pi-session', mode = 'tui', headerId = id) {
  return denyOtherReads({ mode, sessionManager: denyOtherReads({
    getSessionId: () => id, getHeader: () => denyOtherReads({ id: headerId })
  }) })
}
function adapter(p) {
  const handlers = new Map(); let tick = 1000100
  const pi = { on: (name, fn) => handlers.set(name, fn) }
  assert.equal(M.attachPiMonitor(pi, { home: p.home, runtime: { pid: 120, uptime: () => 0.1 }, now: () => tick++ }), true)
  return { handlers, emit(name, value, ctx = context()) { return handlers.get(name)(value, ctx) } }
}

test('Pi metadata directories are separate and runtime identity uses only pid/uptime', () => {
  const p = fixture()
  assert.equal(p.root, path.join(p.home, '.nexus', 'local-agent-discovery'))
  assert.notEqual(p.claudeSessions, p.piSessions)
  assert.deepEqual(M.runtimeIdentity(denyOtherReads({ pid: 120, uptime: () => 0.1 }), 1000100), identity)
  assert.equal(M.runtimeIdentity({ pid: 1, uptime: () => 0 }, 1000100), null)
  assert.equal(M.runtimeIdentity({ pid: 120, uptime() { throw new Error('fixture') } }), null)
})

test('Pi adapter requires tui and matching session/header IDs, without parent paths or body reads', () => {
  const p = fixture(); enable(p); const a = adapter(p)
  assert.deepEqual([...a.handlers.keys()], [...M.EVENTS])
  assert.equal(a.handlers.has('session_switch'), false); assert.equal(a.handlers.has('session_fork'), false)
  for (const mode of ['rpc', 'json', 'print', 'interactive', undefined]) {
    a.emit('session_start', { reason: 'startup' }, denyOtherReads({ mode, sessionManager: context().sessionManager }))
  }
  a.emit('session_start', { reason: 'startup' }, context('fixture-pi-session', 'tui', 'mismatched'))
  a.emit('session_start', { reason: 'startup' }, context('../path', 'tui'))
  assert.equal(fs.readdirSync(p.piSessions).length, 0)
  a.emit('session_start', denyOtherReads({ reason: 'startup' }))
  a.emit('agent_start', denyOtherReads({}))
  assert.equal(record(p).taskState, 'running')
  a.emit('agent_settled', denyOtherReads({ aborted: false }))
  assert.equal(record(p).taskState, 'idle')
  a.emit('agent_settled', denyOtherReads({ aborted: true }))
  assert.equal(record(p).taskState, 'aborted')
  assert.deepEqual(Object.keys(record(p)).sort(), ['version','agentKind','sessionId','pid','processStartEpochSeconds','instanceId','generation','firstSeenAtMs','observedAtMs','event','startReason','reason','taskState','sequence','authorizationEpoch'].sort())
})

test('Pi lifecycle start reasons, shutdown reasons, reload and PID reuse keep independent identities', () => {
  const p = fixture(); enable(p); let now = 1000100
  for (const reason of ['startup', 'reload', 'new', 'resume', 'fork']) {
    const id = 'fixture-' + reason
    assert.equal(write(p, event('session_start', reason, id), now++).status, 'recorded')
    const first = record(p, id)
    assert.equal(first.startReason, reason)
    const endReason = reason === 'startup' ? 'quit' : reason
    assert.equal(write(p, event('session_shutdown', endReason, id), now++).status, 'ended')
    assert.equal(record(p, id).taskState, 'ended')
    assert.equal(write(p, event('agent_start', null, id), now++).status, 'unmatched')
    write(p, event('session_start', 'resume', id), now++)
    assert.notEqual(record(p, id).instanceId, first.instanceId)
    assert.equal(record(p, id).generation, 2); assert.equal(record(p, id).sequence, 3)
  }
  write(p, event(), 1001100, { ...identity, processStartEpochSeconds: 1001 })
  assert.equal(fs.readdirSync(p.piSessions).length, 6)
})

test('Pi run state waits for agent_settled across turn endings and tool events', () => {
  const p = fixture(); enable(p); const a = adapter(p)
  a.emit('session_start', { reason: 'startup' })
  for (const name of ['agent_start', 'turn_start', 'tool_execution_start', 'tool_execution_update', 'tool_execution_end']) {
    a.emit(name, denyOtherReads({})); assert.equal(record(p).taskState, 'running')
  }
  for (const outcome of ['completed', 'aborted', 'error']) {
    a.emit('turn_end', denyOtherReads({ outcome })); assert.equal(record(p).taskState, 'running')
  }
  const before = record(p)
  a.emit('agent_settled', { aborted: 'not-a-boolean' }); assert.deepEqual(record(p), before)
  a.emit('agent_settled', { aborted: false }); assert.equal(record(p).taskState, 'idle')
})

test('Pi consent epoch requires a new lifecycle start and revocation blocks writes', () => {
  const p = fixture(); enable(p)
  assert.equal(write(p, event('agent_start', null)).status, 'unmatched')
  write(p); const first = record(p)
  I.disableMonitor(p.home)
  assert.equal(write(p, event('agent_start', null), 1000200).status, 'disabled')
  assert.deepEqual(record(p), first)
  enable(p, NEXT)
  assert.equal(write(p, event('agent_start', null), 1000300).status, 'unmatched')
  write(p, event('session_start', 'reload'), 1000400)
  const next = record(p)
  assert.equal(next.authorizationEpoch, NEXT); assert.equal(next.sequence, 1)
  assert.notEqual(next.instanceId, first.instanceId)
})

test('Pi writer rejects invalid schemas, extra reasons, unsafe files and reversed clocks', () => {
  const p = fixture(); enable(p)
  for (const value of [event('session_start', 'invented'), event('agent_start', 'private-content'), event('session_start', 'startup', '../private')]) {
    assert.throws(() => write(p, value))
  }
  write(p, event(), 1000100, { ...identity, cwd: '/fixture-private', token: 'fixture-secret' })
  assert.equal(record(p).cwd, undefined); assert.equal(record(p).token, undefined)
  assert.throws(() => write(p, event('agent_start', null), 1000050), /CLOCK_REVERSED/)
  const file = path.join(p.piSessions, fs.readdirSync(p.piSessions)[0])
  const good = record(p)
  assert.equal(M.validRecord({ ...good, taskState: 'running' }), false)
  assert.equal(M.validRecord({ ...good, messages: [] }), false)
  fs.chmodSync(file, 0o644)
  assert.throws(() => write(p, event('agent_start', null), 1000200), /UNSAFE_FILE/)
})

test('Pi registry cap permits epoch replacement of the same slot but rejects new sessions', () => {
  const p = fixture(); enable(p); write(p)
  for (let i = 1; i < M.MAX_SESSIONS; i++) fs.writeFileSync(path.join(p.piSessions, 'unowned-' + i), '', { mode: 0o600 })
  enable(p, NEXT)
  assert.equal(write(p, event('session_start', 'reload'), 1000200).status, 'recorded')
  assert.throws(() => write(p, event('session_start', 'startup', 'new-session'), 1000300), /REGISTRY_LIMIT/)
  assert.equal(fs.readdirSync(p.piSessions).length, M.MAX_SESSIONS)
})

test('Pi install carries all runtime dependencies and loads only inside the synthetic home', async () => {
  const p = fixture()
  assert.equal(I.installationStatus(p.home), 'not_installed')
  assert.equal(I.installMonitor({ home: p.home, epoch: EPOCH }).alreadyOwned, false)
  assert.equal(I.installMonitor({ home: p.home, epoch: EPOCH }).alreadyOwned, true)
  assert.equal(F.readJson(p.piMonitorState).enabled, false)
  const installed = I.extensionPaths(p.home)
  assert.deepEqual(fs.readdirSync(installed.dir).sort(), ['index.ts', 'local-discovery-files.cjs', 'monitor.cjs'])
  const installedMonitor = require(path.join(installed.dir, 'monitor.cjs'))
  const source = stripTypeScriptTypes(fs.readFileSync(path.join(installed.dir, 'index.ts'), 'utf8'))
  const key = '__nexusPiInstalledFixture'
  const handlers = new Map()
  globalThis[key] = { attachPiMonitor: pi => installedMonitor.attachPiMonitor(pi, { home: p.home, runtime: { pid: 120, uptime: () => 0.1 }, now: () => 1000100 }) }
  try {
    const isolated = source.replace("import { attachPiMonitor } from './monitor.cjs'", 'const { attachPiMonitor } = globalThis.' + key)
    assert.notEqual(isolated, source)
    const module = await import('data:text/javascript;base64,' + Buffer.from(isolated).toString('base64'))
    module.default({ on: (name, fn) => handlers.set(name, fn) })
    enable(p); handlers.get('session_start')({ reason: 'startup' }, context())
    assert.equal(record(p).agentKind, 'pi-cli'); assert.equal(I.installationStatus(p.home), 'installed')
  } finally { delete globalThis[key] }
})

test('Pi install/remove preserves other extensions and settings without opening settings', () => {
  const p = fixture(), extensions = I.extensionPaths(p.home)
  fs.mkdirSync(extensions.root, { recursive: true, mode: 0o700 })
  const other = path.join(extensions.root, 'user-extension.ts')
  fs.writeFileSync(other, '// fixture user extension', { mode: 0o600 })
  const settings = path.join(path.dirname(extensions.root), 'settings.json')
  fs.symlinkSync(path.join(p.home, 'never-read-settings'), settings)
  I.installMonitor({ home: p.home, epoch: EPOCH }); enable(p); write(p)
  assert.deepEqual(I.uninstallMonitor({ home: p.home }), { status: 'uninstalled', cleanupPending: false })
  assert.equal(fs.readFileSync(other, 'utf8'), '// fixture user extension')
  assert.equal(fs.lstatSync(settings).isSymbolicLink(), true)
  assert.equal(fs.existsSync(extensions.dir), false); assert.equal(fs.readdirSync(p.piSessions).length, 0)
})

test('Pi removal keeps user edits and unknown files; conflicts never overwrite existing extensions', () => {
  const p = fixture(); I.installMonitor({ home: p.home, epoch: EPOCH }); enable(p)
  const extensions = I.extensionPaths(p.home), changed = extensions.files.get('index.ts')
  fs.appendFileSync(changed, '// fixture edit\n')
  const bytes = fs.readFileSync(changed)
  assert.equal(I.installationStatus(p.home), 'conflict')
  assert.throws(() => I.installMonitor({ home: p.home, epoch: EPOCH }), /CONFLICT/)
  assert.equal(I.uninstallMonitor({ home: p.home }).cleanupPending, true)
  assert.deepEqual(fs.readFileSync(changed), bytes); assert.equal(F.readJson(p.piMonitorState).enabled, false)
  const other = fixture(), own = I.extensionPaths(other.home)
  fs.mkdirSync(own.dir, { recursive: true, mode: 0o700 })
  fs.writeFileSync(path.join(own.dir, 'user.ts'), '// keep', { mode: 0o600 })
  assert.equal(I.installationStatus(other.home), 'conflict')
  assert.throws(() => I.installMonitor({ home: other.home, epoch: EPOCH }), /CONFLICT/)
  assert.equal(fs.readFileSync(path.join(own.dir, 'user.ts'), 'utf8'), '// keep')
})

test('Pi failed install rolls back created files without erasing foreign files or a manifest', () => {
  const p = fixture(), source = path.join(p.home, 'source')
  fs.mkdirSync(source, { mode: 0o700 })
  fs.writeFileSync(path.join(source, 'local-pi-extension.ts'), '// fixture', { mode: 0o600 })
  assert.throws(() => I.installMonitor({ home: p.home, epoch: EPOCH, sourceDir: source }), /ENOENT/)
  assert.equal(fs.existsSync(I.extensionPaths(p.home).dir), false)
  assert.equal(fs.existsSync(p.piManifest), false)
  const q = fixture()
  F.writeJson(q.piMonitorState, { version: 1, enabled: false, authorizationEpoch: EPOCH })
  fs.chmodSync(q.piMonitorState, 0o644)
  assert.throws(() => I.installMonitor({ home: q.home, epoch: EPOCH }), /UNSAFE_FILE/)
  assert.equal(fs.existsSync(I.extensionPaths(q.home).dir), false)
  assert.equal(fs.existsSync(q.piManifest), false)
})

function backend(p) {
  F.writeJson(p.server, { version: 1, serverInstanceId: NEXT, secret: 'ab'.repeat(32), apiPrefix: '/api/local-agent-discovery' })
  let authorized = false, snapshot = { status: 'ready', processes: [], sessions: [] }
  return {
    setSnapshot: value => { snapshot = value },
    request: async req => {
      if (req.path.endsWith('/authorization/revoke')) throw new Error('synthetic network failure')
      if (req.path.endsWith('/authorization')) authorized = true
      if (req.path.endsWith('/processes')) return snapshot
      return { status: authorized ? 'ready' : 'authorization_required', authorized, accountId: '41', observationOnly: true, authorizationEpoch: authorized ? EPOCH : null }
    }
  }
}

test('Pi native confirmation precedes install and failed remote revoke still disables local writes', async () => {
  const p = fixture(), b = backend(p)
  const cancelled = B.createLocalDiscoveryBridge({ home: p.home, request: b.request, confirm: async setup => {
    assert.deepEqual(setup.installProducts, ['claude-code', 'pi-cli']); return false
  } })
  assert.equal((await cancelled.authorize('fixture.jwt.signature')).status, 'cancelled')
  assert.equal(fs.existsSync(I.extensionPaths(p.home).dir), false)
  const bridge = B.createLocalDiscoveryBridge({ home: p.home, request: b.request, confirm: async () => true })
  const installed = await bridge.authorize('fixture.jwt.signature')
  assert.equal(installed.products['pi-cli'].installed, true)
  write(p)
  const revoked = await bridge.revoke('fixture.jwt.signature')
  assert.equal(revoked.status, 'revocation_pending'); assert.equal(revoked.localDisabled, true)
  assert.equal(write(p, event('agent_start', null), 1000200).status, 'disabled')
})

test('Pi metadata directory watch publishes ordered snapshots and closes both product watches', async () => {
  const p = fixture(), b = backend(p), watched = new Map(), changes = []
  let closed = 0, resolveChange
  const bridge = B.createLocalDiscoveryBridge({ home: p.home, request: b.request, confirm: async () => true,
    watchDirectory(directory, options, callback) {
      assert.equal(options.persistent, false); watched.set(directory, callback)
      return { on() {}, close() { closed++ } }
    } })
  await bridge.authorize('fixture.jwt.signature')
  const stream = await bridge.watch('fixture.jwt.signature', value => { changes.push(value); resolveChange?.(value) })
  try {
    assert.equal(stream.watchAvailable, true); assert.deepEqual([...watched.keys()], [p.claudeSessions, p.piSessions])
    b.setSnapshot({ status: 'ready', processes: [], sessions: [{ agentKind: 'pi-cli', sessionId: 'fixture-observed' }] })
    const changed = new Promise(resolve => { resolveChange = resolve })
    let timeout
    const expired = new Promise((_, reject) => { timeout = setTimeout(() => reject(new Error('fixture watch timeout')), 1500) })
    watched.get(p.piSessions)(); watched.get(p.piSessions)()
    try {
      const result = await Promise.race([changed, expired])
      assert.equal(result.streamId, stream.streamId); assert.equal(result.sequence, 1)
      assert.equal(result.snapshot.sessions[0].sessionId, 'fixture-observed'); assert.equal(changes.length, 1)
    } finally { clearTimeout(timeout) }
  } finally { stream.stop() }
  assert.equal(closed, 2)
})

test('native stale watch completion or stop cannot close a replacement stream', async () => {
  const source = fs.readFileSync(path.join(__dirname, 'main.js'), 'utf8')
  const block = source.slice(source.indexOf('function stopLocalDiscoveryWatch('), source.indexOf("trustedHandle('app:get-version'"))
  const handlers = new Map(), pending = [], watches = new Map(), stopped = []
  const sender = { id: 1, send() {} }, frame = {}
  vm.runInNewContext(block, { localDiscoveryWatches: watches, mainWindow: { webContents: sender },
    validLocalDiscoverySender: () => true, isDev: () => true, DEV_SERVER_URL: 'fixture', getIndexPath: () => 'fixture',
    ipcMain: { handle: (name, fn) => handlers.set(name, fn) }, trustedHandle: (name, fn) => handlers.set(name, fn),
    localDiscoveryBridge: { watch: () => new Promise((resolve, reject) => pending.push({ resolve, reject })) }
  })
  const call = handlers.get('local-discovery:watch'), unwatch = handlers.get('local-discovery:unwatch'), e = { sender, senderFrame: frame }
  const first = call(e, 'fixture.jwt.signature')
  const rejected = assert.rejects(first, /fixture failure/)
  const second = call(e, 'fixture.jwt.signature')
  pending[1].resolve({ streamId: NEXT, sequence: 0, snapshot: {}, watchAvailable: true, stop: () => stopped.push(NEXT) })
  await second
  pending[0].reject(new Error('fixture failure')); await rejected
  assert.equal(watches.size, 1); assert.deepEqual(stopped, [])
  assert.equal(unwatch(e, EPOCH), false); assert.equal(unwatch(e), false)
  assert.equal(unwatch(e, NEXT), true); assert.deepEqual(stopped, [NEXT])
})

test('explicit Pi selection installs and revokes only the Pi monitor', async () => {
  const p = fixture(), b = backend(p), consent = []
  const bridge = B.createLocalDiscoveryBridge({ home: p.home, request: b.request, confirm: async value => { consent.push(value.consent); return true } })
  const installed = await bridge.authorize('fixture.jwt.signature', () => true, ['pi-cli'])
  assert.deepEqual(installed.selectedProducts, ['pi-cli'])
  assert.deepEqual(Object.keys(installed.products), ['pi-cli'])
  assert.deepEqual(consent[0].selectedProducts, ['pi-cli'])
  assert.deepEqual(consent[0].installProducts, ['pi-cli'])
  assert.equal(installed.products['pi-cli'].installed, true)
  assert.equal(installed.claudeHookStatus, null)
  assert.equal(fs.existsSync(p.settingsDir), false)
  assert.equal(fs.existsSync(path.join(p.home, '.codex')), false)
  const revoked = await bridge.revoke('fixture.jwt.signature', ['pi-cli'])
  assert.equal(revoked.localDisabled, true)
  assert.equal(I.installationStatus(p.home), 'not_installed')
  assert.equal(fs.existsSync(I.extensionPaths(p.home).dir), false)
  assert.equal(fs.existsSync(p.settingsDir), false)
})
