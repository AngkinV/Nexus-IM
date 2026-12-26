// Deterministic fixtures only. The validation owner MUST provide an owned temporary directory.
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const crypto = require('node:crypto')
const vm = require('node:vm')
const F = require('./local-discovery-files.cjs')
const H = require('./local-claude-hook.cjs')
const I = require('./local-claude-install.cjs')
const P = require('./local-pi-install.cjs')
const B = require('./local-discovery-bridge.cjs')
const ROOT = process.env.NEXUS_TEST_TMP
const TEMP = fs.realpathSync(require('node:os').tmpdir())
if (!ROOT || !path.isAbsolute(ROOT) || !path.resolve(ROOT).startsWith(TEMP + path.sep)) throw new Error('Owned temporary fixture root required')
F.noSymlinkParents(ROOT); F.ownedDir(ROOT, { privateDir: true })
const homes = new Set()
function fixture() { const home = fs.mkdtempSync(path.join(ROOT, 'fixture-')); homes.add(home); const p = F.paths(home); F.prepare(p); return p }
test.afterEach(() => { for (const home of homes) fs.rmSync(home, { recursive: true, force: true }); homes.clear() })
const EPOCH = '11111111-1111-4111-8111-111111111111'
const input = (event = 'SessionStart', source = 'startup') => ({ sessionId: 'real-fixture-session', event, source })
const identity = { pid: 120, processStartEpochSeconds: 1000 }
function existingSettings(p) {
  fs.mkdirSync(p.settingsDir, { mode: 0o700 })
  const value = { env: { FIXTURE_ONLY: 'untouched' }, arbitrary: { nested: [1, 2] },
    hooks: { SessionStart: [{ matcher: 'resume', hooks: [{ type: 'command', command: 'fixture-existing-hook', timeout: 3 }], extra: true }],
      Stop: [{ hooks: [{ type: 'command', command: 'fixture-stop' }] }] } }
  const bytes = Buffer.from(JSON.stringify(value, null, 3) + '\n'); fs.writeFileSync(p.settings, bytes, { mode: 0o600 }); return { value, bytes }
}

test('official input discards cwd, transcript, title, prompt, and token fields', () => {
  for (const source of ['startup', 'resume', 'clear', 'compact', 'fork']) {
    const payload = { session_id: 'real-fixture-session', hook_event_name: 'SessionStart', source,
      cwd: '/fixture-private', transcript_path: '/fixture-transcript', prompt: 'fixture-only', session_title: 'fixture-title', token: 'fixture-only' }
    assert.deepEqual(H.parseInput(Buffer.from(JSON.stringify(payload))), input('SessionStart', source))
  }
  for (const reason of ['clear', 'resume', 'logout', 'prompt_input_exit', 'other']) {
    const ended = { session_id: 'real-fixture-session', hook_event_name: 'SessionEnd', reason,
      cwd: '/fixture-private', transcript_path: '/fixture-transcript', token: 'fixture-only' }
    assert.deepEqual(H.parseInput(Buffer.from(JSON.stringify(ended))), input('SessionEnd', 'end'))
  }
  assert.throws(() => H.parseInput(Buffer.from(JSON.stringify({ session_id: 'real-fixture-session', hook_event_name: 'SessionEnd' }))))
  assert.throws(() => H.parseInput(Buffer.from(JSON.stringify({ session_id: 'real-fixture-session', hook_event_name: 'SessionEnd', reason: 'crash' }))))
  assert.throws(() => H.parseInput(Buffer.from(JSON.stringify({ session_id: 'real-fixture-session', hook_event_name: 'SessionStart', source: 'guessed' }))))
  assert.throws(() => H.parseInput(Buffer.alloc(65537)))
  assert.throws(() => H.parseInput(Buffer.from(JSON.stringify({ session_id: '../bad', hook_event_name: 'SessionEnd', reason: 'other' }))))
})

test('ancestor identity uses same-uid executable/start metadata, not argv or a guessed pid file', () => {
  const calls = []
  const row = H.processRow(120, (...args) => { calls.push(args); return '120 119 ' + F.UID() + ' Thu Jan  1 00:16:40 1970 /fixture/bin/claude\n' })
  assert.equal(row.startEpochSeconds, 1000)
  assert.deepEqual(calls[0][1], ['-p', '120', '-o', 'pid=,ppid=,uid=,lstart=,comm='])
  assert.equal(calls[0][0], '/bin/ps')
  const node = { ...row, executable: 'node' }
  const wrapped = new Map([
    [125, { pid: 125, parentPid: 124, uid: F.UID(), executable: 'sh' }],
    [124, { pid: 124, parentPid: 120, uid: F.UID(), executable: 'env' }],
    [120, node]
  ])
  assert.deepEqual(H.claudeParent({ parentPid: 125, readProcess: pid => wrapped.get(pid) }), identity)
  assert.deepEqual(H.claudeParent({ parentPid: 120, readProcess: () => node }), identity)
  assert.equal(H.claudeParent({ parentPid: 120, readProcess: () => ({ ...node, uid: F.UID() + 1 }) }), null)
  assert.equal(H.claudeParent({ parentPid: 120, readProcess: () => ({ ...row, executable: 'bun' }) }), null)
})

test('start/compact/resume/end lifecycle retains only allowlisted metadata and retires instances', () => {
  const p = fixture(); I.hookState({ home: p.home, epoch: EPOCH, enabled: true })
  H.recordEvent(input(), { home: p.home, identity, now: 1000100 })
  const name = fs.readdirSync(p.sessions)[0], first = F.readJson(path.join(p.sessions, name))
  assert.match(name, /^[a-f0-9]{64}\.json$/)
  assert.equal(first.sessionId, 'real-fixture-session'); assert.equal(first.generation, 1)
  assert.deepEqual(Object.keys(first).sort(), ['version', 'sessionId', 'pid', 'processStartEpochSeconds', 'instanceId', 'generation', 'firstSeenAtMs', 'observedAtMs', 'event', 'source', 'authorizationEpoch'].sort())
  H.recordEvent(input('SessionStart', 'compact'), { home: p.home, identity, now: 1000200 })
  assert.equal(F.readJson(path.join(p.sessions, name)).instanceId, first.instanceId)
  H.recordEvent(input('SessionEnd', 'end'), { home: p.home, identity, now: 1000300 })
  assert.equal(F.readJson(path.join(p.sessions, name)).event, 'SessionEnd')
  H.recordEvent(input('SessionStart', 'resume'), { home: p.home, identity, now: 1000400 })
  const resumed = F.readJson(path.join(p.sessions, name)); assert.notEqual(resumed.instanceId, first.instanceId); assert.equal(resumed.generation, 2)
  H.recordEvent(input(), { home: p.home, identity: { ...identity, processStartEpochSeconds: 1001 }, now: 1001100 })
  assert.equal(fs.readdirSync(p.sessions).length, 2, 'PID reuse has a different process identity')
  assert.equal(H.recordEvent(input(), { home: p.home, identity: null, now: 1001200 }).status, 'unmatched')
  I.disableHooks(p.home)
  assert.equal(H.recordEvent(input(), { home: p.home, identity, now: 1001300 }).status, 'disabled')
  assert.equal(F.readJson(path.join(p.sessions, name)).observedAtMs, 1000400)
})

test('hook registry refuses unsafe entries, excessive counts, and end-without-start', () => {
  const p = fixture(); I.hookState({ home: p.home, epoch: EPOCH, enabled: true })
  assert.equal(H.recordEvent(input('SessionEnd', 'end'), { home: p.home, identity, now: 1000100 }).status, 'unmatched')
  for (let i = 0; i < H.MAX_SESSIONS; i++) fs.writeFileSync(path.join(p.sessions, 'unknown-' + i), '', { mode: 0o600 })
  assert.throws(() => H.recordEvent(input(), { home: p.home, identity, now: 1000100 }), /REGISTRY_LIMIT/)
  assert.equal(fs.readdirSync(p.sessions).length, 64)
})

test('one-time install is idempotent, preserves other hooks/settings, and uninstall removes only ours', () => {
  const p = fixture(), original = existingSettings(p)
  I.installHooks({ home: p.home, execPath: process.execPath, epoch: EPOCH })
  I.installHooks({ home: p.home, execPath: process.execPath, epoch: EPOCH })
  const installed = JSON.parse(fs.readFileSync(p.settings, 'utf8'))
  assert.deepEqual(installed.env, original.value.env); assert.deepEqual(installed.arbitrary, original.value.arbitrary)
  assert.deepEqual(installed.hooks.Stop, original.value.hooks.Stop); assert.deepEqual(installed.hooks.SessionStart[0], original.value.hooks.SessionStart[0])
  assert.equal(installed.hooks.SessionStart.length, 2); assert.equal(installed.hooks.SessionEnd.length, 1)
  assert.equal(F.readJson(p.hookState).enabled, false, 'install does not silently grant consent')
  installed.disableAllHooks = true; installed.addedAfterInstall = 'preserve'; fs.writeFileSync(p.settings, JSON.stringify(installed))
  I.uninstallHooks({ home: p.home })
  const after = JSON.parse(fs.readFileSync(p.settings, 'utf8'))
  assert.deepEqual(after.hooks, original.value.hooks); assert.equal(after.disableAllHooks, true); assert.equal(after.addedAfterInstall, 'preserve')
  assert.deepEqual(after.env, original.value.env)
})

test('failed settings transaction restores exact fixture bytes; concurrent edits are never overwritten', () => {
  const p = fixture(), original = existingSettings(p)
  assert.throws(() => I.installHooks({ home: p.home, execPath: process.execPath, epoch: EPOCH, afterSettingsWrite: () => { throw new Error('fixture failure') } }), /INSTALL_FAILED/)
  assert.deepEqual(fs.readFileSync(p.settings), original.bytes)
  assert.throws(() => I.installHooks({ home: p.home, execPath: process.execPath, epoch: EPOCH, afterSettingsWrite: () => {
    const edited = JSON.parse(fs.readFileSync(p.settings, 'utf8')); edited.concurrent = 'keep'; fs.writeFileSync(p.settings, JSON.stringify(edited)); throw new Error('fixture failure')
  } }), /RECOVERY_REQUIRED/)
  assert.equal(JSON.parse(fs.readFileSync(p.settings, 'utf8')).concurrent, 'keep')
  assert.equal(F.readJson(p.manifest).phase, 'recovery_required')
  I.uninstallHooks({ home: p.home })
  assert.equal(JSON.parse(fs.readFileSync(p.settings, 'utf8')).concurrent, 'keep')
})

test('symlinks, hardlinks, permissive capability files, and concurrent CAS writes fail closed', () => {
  const p = fixture(), original = existingSettings(p)
  const alias = path.join(p.settingsDir, 'alias.json'); fs.renameSync(p.settings, alias); fs.symlinkSync(alias, p.settings)
  assert.throws(() => I.installHooks({ home: p.home, execPath: process.execPath, epoch: EPOCH }), /UNSAFE_FILE/)
  assert.deepEqual(fs.readFileSync(alias), original.bytes)
  fs.unlinkSync(p.settings); fs.linkSync(alias, p.settings)
  assert.throws(() => I.installHooks({ home: p.home, execPath: process.execPath, epoch: EPOCH }), /UNSAFE_FILE/)
  F.writeJson(p.server, { fixture: true }); fs.chmodSync(p.server, 0o644)
  assert.throws(() => F.readJson(p.server), /UNSAFE_FILE/)
  fs.chmodSync(p.server, 0o600)
  assert.throws(() => F.writeJson(p.server, {}, { expected: 'not-the-hash' }), /FILE_CHANGED/)
})

function fakeServer(p) {
  const value = { version: 1, serverInstanceId: '22222222-2222-4222-8222-222222222222', secret: 'ab'.repeat(32), apiPrefix: '/api/local-agent-discovery' }
  F.writeJson(p.server, value); return value
}
function fakeBackend(p, { failRevoke = false } = {}) {
  const server = fakeServer(p), requests = []; let authorized = false
  let processSnapshot = { status: 'ready', processes: [], sessions: [] }
  const request = async req => {
    requests.push(req)
    const headers = req.headers, canonical = ['v1', server.serverInstanceId, headers['X-Nexus-Local-Device'], headers['X-Nexus-Local-Timestamp'], headers['X-Nexus-Local-Nonce'], req.method, req.path, F.digest(headers.Authorization), F.digest(req.body)].join('\n')
    assert.equal(headers['X-Nexus-Local-Proof'], crypto.createHmac('sha256', Buffer.from(server.secret, 'hex')).update(canonical).digest('hex'))
    if (req.path.endsWith('/authorization/revoke')) { if (failRevoke) throw new Error('fixture network error'); authorized = false }
    else if (req.path.endsWith('/authorization')) { assert.equal(req.body, '{"confirmed":true}'); authorized = true }
    if (req.path.endsWith('/processes')) return processSnapshot
    return { status: req.path.endsWith('/authorization/revoke') ? 'revoked' : authorized ? 'ready' : 'authorization_required',
      accountId: '41', authorized, observationOnly: true, authorizationEpoch: authorized ? EPOCH : null }
  }
  return { request, requests, setProcesses(value) { processSnapshot = value } }
}

test('native setup requires explicit confirmation before settings access and returns no proof secret', async () => {
  const p = fixture(), backend = fakeBackend(p)
  fs.mkdirSync(p.settingsDir, { mode: 0o700 }); fs.symlinkSync(path.join(p.settingsDir, 'absent'), p.settings)
  let confirmations = 0
  const bridge = B.createLocalDiscoveryBridge({ home: p.home, request: backend.request, confirm: async state => { confirmations++; assert.equal(state.accountId, '41'); return false } })
  const state = await bridge.authorize('fixture.jwt.signature')
  assert.equal(state.status, 'cancelled'); assert.equal(confirmations, 1); assert.equal(state.authorized, false)
  assert.ok(fs.lstatSync(p.settings).isSymbolicLink(), 'cancel does not inspect or rewrite settings')
  assert.equal(backend.requests.filter(r => r.path.endsWith('/authorization')).length, 0)
  assert.ok(!JSON.stringify(state).includes('ababab')); assert.equal(state.secret, undefined)
})

test('authorized native bridge installs once, automatically observes, and revokes both source and account', async () => {
  const p = fixture(); existingSettings(p); const backend = fakeBackend(p)
  let confirmations = 0
  const bridge = B.createLocalDiscoveryBridge({ home: p.home, request: backend.request, confirm: async () => { confirmations++; return true } })
  const authorized = await bridge.authorize('fixture.jwt.signature')
  assert.equal(authorized.authorized, true); assert.equal(F.readJson(p.hookState).enabled, true)
  assert.equal((await bridge.authorize('fixture.jwt.signature')).authorized, true); assert.equal(confirmations, 1)
  assert.deepEqual(await bridge.processes('fixture.jwt.signature'), { status: 'ready', accountId: '41', processes: [], sessions: [] })
  const revoked = await bridge.revoke('fixture.jwt.signature')
  assert.equal(revoked.status, 'revoked'); assert.equal(revoked.localDisabled, true); assert.equal(F.readJson(p.hookState).enabled, false)
  assert.equal((await bridge.processes('fixture.jwt.signature')).status, 'authorization_required')
  assert.equal(fs.readdirSync(p.claude).some(name => name.includes('backup')), false, 'no settings/credential backup is retained')
})

test('failed backend revocation still disables hooks and removes our settings entries', async () => {
  const p = fixture(), original = existingSettings(p), backend = fakeBackend(p, { failRevoke: true })
  const bridge = B.createLocalDiscoveryBridge({ home: p.home, request: backend.request, confirm: async () => true })
  await bridge.authorize('fixture.jwt.signature')
  const state = await bridge.revoke('fixture.jwt.signature')
  assert.equal(state.status, 'revocation_pending'); assert.equal(state.localDisabled, true)
  assert.equal(F.readJson(p.hookState).enabled, false)
  assert.deepEqual(JSON.parse(fs.readFileSync(p.settings, 'utf8')).hooks, original.value.hooks)
})

test('late native confirmation on a navigated caller cannot install or authorize', async () => {
  const p = fixture(); existingSettings(p); const backend = fakeBackend(p); let current = true
  const bridge = B.createLocalDiscoveryBridge({ home: p.home, request: backend.request, confirm: async () => { current = false; return true } })
  const before = fs.readFileSync(p.settings)
  assert.equal((await bridge.authorize('fixture.jwt.signature', () => current)).status, 'cancelled')
  assert.deepEqual(fs.readFileSync(p.settings), before)
  assert.equal(backend.requests.filter(r => r.path.endsWith('/authorization')).length, 0)
})

test('native directory watcher publishes bounded full snapshots after hook lifecycle writes', async () => {
  const p = fixture(); existingSettings(p); const backend = fakeBackend(p)
  const bridge = B.createLocalDiscoveryBridge({ home: p.home, request: backend.request, confirm: async () => true })
  await bridge.authorize('fixture.jwt.signature')
  const changes = []; let resolveChange
  const changed = new Promise(resolve => { resolveChange = resolve })
  const watcher = await bridge.watch('fixture.jwt.signature', event => { changes.push(event); resolveChange(event) })
  assert.equal(watcher.watchAvailable, true)
  assert.deepEqual(watcher.snapshot.sessions, [])
  let timeout
  const timeoutPromise = new Promise((_, reject) => { timeout = setTimeout(() => reject(new Error('fixture watcher timeout')), 2500) })
  const now = Date.now()
  H.recordEvent(input(), { home: p.home, identity, now })
  const registryName = fs.readdirSync(p.sessions)[0]
  const record = F.readJson(path.join(p.sessions, registryName))
  const processRow = { id: '120@1000.0', agentKind: 'claude-code', status: 'online', taskState: 'unknown', sessionId: null, capabilities: [], processAlive: true }
  backend.setProcesses({ status: 'ready', accountId: '41', processes: [processRow], sessions: [{
    id: registryName.slice(0, -5), agentKind: 'claude-code', sessionId: record.sessionId, lifecycle: 'live',
    source: 'claude-hook', instanceId: record.instanceId, lifecycleGeneration: record.generation,
    processId: processRow.id, processAlive: true, event: 'SessionStart', startSource: 'startup',
    startedAt: new Date(record.firstSeenAtMs).toISOString(), observedAt: new Date(record.observedAtMs).toISOString(),
    taskState: 'unknown', capabilities: [], observationOnly: true
  }] })
  let event
  try { event = await Promise.race([changed, timeoutPromise]) }
  finally { clearTimeout(timeout) }
  assert.equal(event.streamId, watcher.streamId); assert.equal(event.sequence, 1)
  assert.equal(event.snapshot.sessions[0].sessionId, record.sessionId)
  watcher.stop()
})


test('IPC rejects foreign windows, iframes, detached frames, Origin mismatch, and wrong packaged file', () => {
  const frame = { url: 'http://127.0.0.1:5173/#/workbench', origin: 'http://127.0.0.1:5173', detached: false }
  const contents = { mainFrame: frame }, window = { isDestroyed: () => false, webContents: contents }, event = { sender: contents, senderFrame: frame }
  const options = { dev: true, devUrl: 'http://127.0.0.1:5173', indexPath: '/fixture/dist/index.html' }
  assert.equal(B.validLocalDiscoverySender(event, window, options), true)
  assert.equal(B.validLocalDiscoverySender({ ...event, sender: {} }, window, options), false)
  assert.equal(B.validLocalDiscoverySender({ ...event, senderFrame: { ...frame } }, window, options), false)
  frame.detached = true; assert.equal(B.validLocalDiscoverySender(event, window, options), false); frame.detached = false
  frame.origin = 'http://localhost:5173'; assert.equal(B.validLocalDiscoverySender(event, window, options), false)
  frame.url = 'file:///fixture/dist/index.html'; frame.origin = 'file://'; options.dev = false
  assert.equal(B.validLocalDiscoverySender(event, window, options), true)
  frame.url = 'file:///fixture/other.html'; assert.equal(B.validLocalDiscoverySender(event, window, options), false)
})

test('product selection is strict and Codex projects as unsupported with consent still required', () => {
  const value = { status: 'authorization_required', accountId: '41', authorized: false, observationOnly: true }
  const legacy = B.setupProjection(value, 'not_installed', 'not_installed')
  assert.deepEqual(legacy.selectedProducts, ['claude-code', 'pi-cli'])
  assert.deepEqual(Object.keys(legacy.products), ['claude-code', 'pi-cli'])
  const codex = B.setupProjection(value, 'not_installed', 'not_installed', ['codex'])
  assert.deepEqual(codex.selectedProducts, ['codex'])
  assert.deepEqual(Object.keys(codex.products), ['codex'])
  assert.equal(codex.products.codex.status, 'unsupported')
  assert.equal(codex.products.codex.available, false)
  assert.equal(codex.products.codex.installed, false)
  assert.equal(codex.products.codex.installable, false)
  assert.equal(codex.products.codex.consentRequired, true)
  assert.equal(codex.products.codex.consentStatus, 'consent_required')
  for (const invalid of [null, [], 'codex', ['unknown'], ['codex', 'codex'], ['claude-code', 'bogus']]) {
    assert.throws(() => B.normalizeProductSelection(invalid), /LOCAL_BRIDGE_INVALID_PRODUCTS/)
  }
})

test('explicit install failures do not roll back another selected product', async () => {
  const p = fixture(), backend = fakeBackend(p), originalInstallPi = P.installMonitor
  let consent
  P.installMonitor = () => { throw new Error('PI_MONITOR_FIXTURE_FAILURE') }
  try {
    const bridge = B.createLocalDiscoveryBridge({ home: p.home, request: backend.request, confirm: async state => { consent = state.consent; return true } })
    const result = await bridge.authorize('fixture.jwt.signature', () => true, ['claude-code', 'pi-cli'])
    assert.deepEqual(result.selectedProducts, ['claude-code', 'pi-cli'])
    assert.deepEqual(consent.selectedProducts, ['claude-code', 'pi-cli'])
    assert.deepEqual(consent.installProducts, ['claude-code', 'pi-cli'])
    assert.deepEqual(consent.unsupportedProducts, [])
    assert.deepEqual(consent.unavailableProducts, [])
    assert.equal(consent.observationOnly, true)
    assert.equal(result.installErrors['pi-cli'], 'PI_MONITOR_FIXTURE_FAILURE')
    assert.equal(result.products['claude-code'].installed, true)
    assert.equal(result.products['pi-cli'].installed, false)
    assert.equal(result.products['pi-cli'].status, 'not_installed')
    assert.equal(I.installationStatus(p.home), 'installed')
    assert.equal(F.readJson(p.hookState).enabled, true)
    assert.equal(fs.existsSync(P.extensionPaths(p.home).dir), false)
    assert.equal(backend.requests.filter(row => row.path.endsWith('/authorization')).length, 1)
  } finally { P.installMonitor = originalInstallPi }
})

test('Codex-only authorization remains unsupported and never grants or touches CLI homes', async () => {
  const p = fixture(), backend = fakeBackend(p), confirmations = []
  const bridge = B.createLocalDiscoveryBridge({ home: p.home, request: backend.request, confirm: async value => { confirmations.push(value); return true } })
  const result = await bridge.authorize('fixture.jwt.signature', () => true, ['codex'])
  assert.equal(result.authorized, false)
  assert.equal(result.products.codex.status, 'unsupported')
  assert.equal(result.products.codex.installed, false)
  assert.equal(confirmations.length, 0)
  assert.equal(backend.requests.some(row => row.path.endsWith('/authorization')), false)
  for (const name of ['.codex', '.claude', '.pi']) assert.equal(fs.existsSync(path.join(p.home, name)), false)
})

test('product-specific revoke preserves the unselected active product and shared authorization', async () => {
  const p = fixture(), backend = fakeBackend(p)
  const bridge = B.createLocalDiscoveryBridge({ home: p.home, request: backend.request, confirm: async () => true })
  await bridge.authorize('fixture.jwt.signature')
  const partial = await bridge.revoke('fixture.jwt.signature', ['claude-code'])
  assert.equal(partial.status, 'ready')
  assert.equal(partial.authorized, true)
  assert.deepEqual(partial.selectedProducts, ['claude-code'])
  assert.equal(partial.products['claude-code'].installed, false)
  assert.equal(I.installationStatus(p.home), 'not_installed')
  assert.equal(P.installationStatus(p.home), 'installed')
  assert.equal(F.readJson(p.piMonitorState).enabled, true)
  assert.equal(backend.requests.some(row => row.path.endsWith('/authorization/revoke')), false)
  const piOnly = await bridge.revoke('fixture.jwt.signature', ['pi-cli'])
  assert.equal(piOnly.status, 'ready')
  assert.equal(piOnly.authorized, true)
  assert.equal(P.installationStatus(p.home), 'not_installed')
  assert.equal(backend.requests.some(row => row.path.endsWith('/authorization/revoke')), false)
  const final = await bridge.revoke('fixture.jwt.signature')
  assert.equal(final.status, 'revoked')
  assert.equal(final.authorized, false)
  assert.equal(backend.requests.filter(row => row.path.endsWith('/authorization/revoke')).length, 1)
})

test('optional product selection survives preload and IPC while omitted arguments remain legacy', async () => {
  const handlers = new Map(), calls = []
  const source = fs.readFileSync(path.join(__dirname, 'main.js'), 'utf8')
  const start = source.indexOf('function localDiscoveryHandle('), end = source.indexOf("localDiscoveryHandle('local-discovery:setup'")
  assert.ok(start >= 0 && end > start)
  const block = source.slice(start, end) + `
localDiscoveryHandle('local-discovery:authorize', 'authorize')
localDiscoveryHandle('local-discovery:setup', 'setup')
localDiscoveryHandle('local-discovery:revoke', 'revoke')`
  const bridge = {
    authorize: (...args) => { calls.push(['authorize', args]); return 'authorized' },
    setup: (...args) => { calls.push(['setup', args]); return 'setup' },
    revoke: (...args) => { calls.push(['revoke', args]); return 'revoked' }
  }
  vm.runInNewContext(block, { ipcMain: { handle: (name, fn) => handlers.set(name, fn) }, validLocalDiscoverySender: () => true,
    mainWindow: {}, isDev: () => true, DEV_SERVER_URL: 'fixture', getIndexPath: () => 'fixture', localDiscoveryBridge: bridge })
  const event = { senderFrame: {} }
  await handlers.get('local-discovery:authorize')(event, 'fixture.jwt.signature')
  await handlers.get('local-discovery:authorize')(event, 'fixture.jwt.signature', ['codex'])
  await handlers.get('local-discovery:setup')(event, 'fixture.jwt.signature', ['claude-code'])
  await handlers.get('local-discovery:revoke')(event, 'fixture.jwt.signature', ['pi-cli'])
  assert.equal(calls[0][1][0], 'fixture.jwt.signature')
  assert.equal(typeof calls[0][1][1], 'function')
  assert.equal(calls[0][1][2], undefined)
  assert.deepEqual(calls[1][1][2], ['codex'])
  assert.deepEqual(calls[2][1], ['fixture.jwt.signature', ['claude-code']])
  assert.deepEqual(calls[3][1], ['fixture.jwt.signature', ['pi-cli']])

  let api
  const ipcRenderer = { invoke: (...args) => { calls.push(['preload', args]); return Promise.resolve(args) }, on() {}, removeListener() {} }
  vm.runInNewContext(fs.readFileSync(path.join(__dirname, 'preload.js'), 'utf8'), {
    process, require: name => { assert.equal(name, 'electron'); return { contextBridge: { exposeInMainWorld: (_name, value) => { api = value } }, ipcRenderer } }
  })
  await api.authorizeLocalAgentDiscovery('fixture.jwt.signature')
  await api.authorizeLocalAgentDiscovery('fixture.jwt.signature', ['codex'])
  assert.deepEqual(calls.slice(-2).map(row => row[1]), [
    ['local-discovery:authorize', 'fixture.jwt.signature'],
    ['local-discovery:authorize', 'fixture.jwt.signature', ['codex']]
  ])
})
