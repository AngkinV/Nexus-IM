'use strict'
// Source-only regression fixtures. Nothing here touches the real home, CLI, Terminal, or Java service.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { test } = require('node:test')
const { EventEmitter } = require('node:events')
const { PassThrough } = require('node:stream')
const F = require('./local-discovery-files.cjs')
const I = require('./local-claude-install.cjs')
const P = require('./local-pi-install.cjs')
const H = require('./local-claude-hook.cjs')
const M = require('./local-pi-monitor.cjs')
const D = require('./local-codex-install.cjs')
const CH = require('./local-codex-hook.cjs')
const T = require('./local-terminal-focus.cjs')
const { createLocalDiscoveryBridge } = require('./local-discovery-bridge.cjs')

const token = 'fixture.payload.signature'
const epoch = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
function fixture(t, kind = 'claude-code', installed = true) {
  const home = fs.mkdtempSync(path.join(fs.realpathSync(os.tmpdir()), 'nexus-local-session-fixture-'))
  t.after(() => fs.rmSync(home, { recursive: true, force: true }))
  const p = F.paths(home)
  F.prepare(p)
  const published = { version: 1, serverInstanceId: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',
    secret: '0'.repeat(64), apiPrefix: '/api/local-agent-discovery', owner: installed ? '7' : null,
    authorizationEpoch: installed ? epoch : null }
  F.writeJson(p.server, published)
  const native = Buffer.from('fixture native executable; never executed\n')
  F.atomicWrite(path.join(p.native, 'local-terminal-metadata'), native)
  fs.chmodSync(path.join(p.native, 'local-terminal-metadata'), 0o700)
  F.writeJson(path.join(p.native, 'local-terminal-metadata.json'), { version: 1,
    sourceHash: F.digest(fs.readFileSync(path.join(__dirname, 'local-terminal-metadata.m'))), binaryHash: F.digest(native) })
  const cwd = path.join(home, 'workspace')
  fs.mkdirSync(cwd, { mode: 0o700 })
  const sessionFile = path.join(cwd, 'fixture-session.jsonl')
  fs.writeFileSync(sessionFile, '{}\n', { mode: 0o600 })
  if (installed) {
    if (kind === 'claude-code') {
      I.installHooks({ home, execPath: process.execPath, epoch, workspaceBinding: true, terminalFocus: true })
      I.hookState({ home, epoch, enabled: true, workspaceBinding: true, terminalFocus: true })
    } else if (kind === 'pi-cli') {
      P.installMonitor({ home, epoch, workspaceBinding: true, terminalFocus: true })
      P.monitorState({ home, epoch, enabled: true, workspaceBinding: true, terminalFocus: true })
    } else {
      const executable = path.join(home, 'codex')
      fs.writeFileSync(executable, 'fixture', { mode: 0o700 })
      const stat = fs.statSync(executable)
      F.writeJson(p.codexManifest, { version: 1, phase: 'installed', codexVersion: '0.173.0', executablePath: executable,
        codeDirectoryHash: '1'.repeat(40),
        command: 'fixture-codex-hook', codexHome: path.join(home, '.codex'), executableDevice: stat.dev, executableInode: stat.ino,
        executableSize: stat.size, executableMtimeMs: stat.mtimeMs })
      D.monitorState({ home, epoch, enabled: true, workspaceBinding: true, terminalFocus: true })
    }
  }
  let authorized = installed
  const calls = [], launches = []
  const session = { id: 'a'.repeat(64), agentKind: kind, sessionId: kind + '-fixture',
    instanceId: 'cccccccc-cccc-4ccc-8ccc-cccccccccccc', lifecycleGeneration: 2,
    processId: '91@1700000000.0', processAlive: true, lifecycle: 'live', observationOnly: true,
    source: kind === 'claude-code' ? 'claude-hook' : kind === 'codex' ? 'codex-hook' : 'pi-monitor', event: kind === 'pi-cli' ? 'agent_start' : 'SessionStart',
    startSource: 'startup', startedAt: '2026-12-22T00:00:00Z', observedAt: '2026-12-22T00:00:01Z', taskState: kind === 'pi-cli' ? 'running' : 'unknown',
    cwd, sessionFile: kind === 'pi-cli' ? sessionFile : null, controllingTty: '/dev/ttys003', capabilities: [] }
  let rows = [session]
  const saveRows = value => {
    rows = value
    for (const row of value) {
      const birth = row.processId.split('@'), start = birth[1].split('.')
      const record = { version: 1, sessionId: row.sessionId, pid: Number(birth[0]), processStartEpochSeconds: Number(start[0]),
        processStartNanos: Number(start[1]), instanceId: row.instanceId, generation: row.lifecycleGeneration,
        firstSeenAtMs: Date.parse(row.startedAt), observedAtMs: Date.parse(row.observedAt), eventStartedAtUs: Date.parse(row.observedAt) * 1000, authorizationEpoch: epoch,
        event: row.event, ...(row.cwd ? { cwd: row.cwd } : {}), controllingTty: row.controllingTty }
      if (row.agentKind === 'pi-cli') {
        delete record.eventStartedAtUs
        Object.assign(record, { agentKind: 'pi-cli', startReason: row.startSource,
          reason: row.event === 'session_shutdown' ? 'quit' : row.event === 'agent_settled' ? 'settled' : null, taskState: row.taskState, sequence: 2 })
      }
      else record.source = row.startSource
      const directory = row.agentKind === 'claude-code' ? p.claudeSessions : row.agentKind === 'pi-cli' ? p.piSessions : p.codexSessions
      F.writeJson(path.join(directory, F.sessionKey(row.sessionId, record.pid, record.processStartEpochSeconds, record.processStartNanos) + '.json'), record)
    }
  }
  const request = async request => {
    calls.push(request)
    if (request.path.endsWith('/authorization/revoke')) authorized = false
    else if (request.path.endsWith('/authorization')) authorized = true
    F.writeJson(p.server, { ...published, owner: authorized ? '7' : null, authorizationEpoch: authorized ? epoch : null })
    if (request.path.endsWith('/processes')) {
      saveRows(rows)
      return { status: 'ready', processes: rows.filter(row => row.processAlive).map(row => ({ id: row.processId, agentKind: row.agentKind, processAlive: true })), sessions: rows }
    }
    return { status: authorized ? 'ready' : request.path.endsWith('/authorization/revoke') ? 'revoked' : 'authorization_required',
      accountId: '7', authorized, observationOnly: true, authorizationEpoch: authorized ? epoch : null }
  }
  let nativeStatus = 'focused_existing_terminal', readyAction = () => {}, dispatchAction = () => {}
  const execute = (file, args) => {
    launches.push({ file, args })
    const child = new EventEmitter()
    child.stdout = new PassThrough(); child.stdin = new PassThrough()
    child.exitCode = null; child.killed = false
    child.kill = () => { child.killed = true; child.exitCode = 143; queueMicrotask(() => child.emit('close', 143)) }
    child.stdin.on('data', data => {
      assert.equal(data.toString(), 'focus\n')
      dispatchAction()
      child.stdout.write(JSON.stringify({ status: nativeStatus }) + '\n')
      queueMicrotask(() => { child.exitCode = 0; child.emit('close', 0) })
    })
    queueMicrotask(() => {
      if (nativeStatus !== 'focused_existing_terminal') {
        child.stdout.write(JSON.stringify({ status: nativeStatus }) + '\n')
        child.exitCode = 0; child.emit('close', 0)
        return
      }
      readyAction()
      child.stdout.write('{"status":"focus_ready"}\n')
    })
    return child
  }
  const inspect = pid => ({ pid, parentPid: 3, uid: F.UID(), startEpochSeconds: 1700000000, startNanos: 0,
    executable: kind === 'pi-cli' ? 'node' : kind === 'claude-code' ? 'claude' : 'codex',
    executablePath: path.join(home, kind === 'pi-cli' ? 'node' : kind === 'claude-code' ? 'claude' : 'codex'), tty: session.controllingTty })
  const identity = { ...session, accountId: '7', authorizationEpoch: epoch }
  delete identity.source; delete identity.observationOnly; delete identity.capabilities
  return { home, p, session, identity, calls, launches, request, execute, inspect, prepareNative: () => {}, verifyCode: () => {},
    setNativeStatus: value => { nativeStatus = value }, onNativeReady: action => { readyAction = action },
    onNativeDispatch: action => { dispatchAction = action },
    setRows: saveRows, revoke: () => { authorized = false; F.writeJson(p.server, { ...published, owner: null, authorizationEpoch: null }) } }
}

test('matching source and a deleted owned binary rebuild through the installer', {
  skip: process.platform !== 'darwin' || !fs.existsSync('/Library/Developer/CommandLineTools/usr/bin/clang')
}, t => {
  const f = fixture(t), executable = path.join(f.p.native, 'local-terminal-metadata'), calls = []
  fs.unlinkSync(executable)
  assert.equal(T.installationStatus(f.home), 'install_required')
  const rebuilt = T.installNativeMetadata(f.home, (file, args) => {
    calls.push({ file, args })
    if (args.includes('-o')) fs.writeFileSync(args.at(-1), 'rebuilt fixture; never executed\n', { mode: 0o700 })
  })
  assert.equal(rebuilt, executable)
  assert.equal(calls.length, 2)
  assert.equal(T.nativeExecutable(f.home), executable)
  assert.equal(F.readJson(path.join(f.p.native, 'local-terminal-metadata.json')).binaryHash, F.digest(F.readBytes(executable)))
})

test('matching source and a valid owned binary do not rebuild', { skip: process.platform !== 'darwin' }, t => {
  const f = fixture(t)
  assert.equal(T.installNativeMetadata(f.home, () => assert.fail('valid helper must short-circuit')), T.nativeExecutable(f.home))
})

for (const conflict of ['unknown binary', 'tampered binary', 'invalid manifest']) test(conflict + ' cannot enter native rebuild', {
  skip: process.platform !== 'darwin'
}, t => {
  const f = fixture(t), manifest = path.join(f.p.native, 'local-terminal-metadata.json')
  if (conflict === 'unknown binary') fs.unlinkSync(manifest)
  if (conflict === 'tampered binary') F.atomicWrite(path.join(f.p.native, 'local-terminal-metadata'), 'changed fixture\n')
  if (conflict === 'invalid manifest') F.writeJson(manifest, { ...F.readJson(manifest), version: 99 })
  assert.throws(() => T.installNativeMetadata(f.home, () => assert.fail('conflict must refuse compilation')), /NATIVE_HELPER_CONFLICT/)
})

test('Codex hook transitive requires exist in both native installation and mac extraResources', () => {
  const installer = fs.readFileSync(path.join(__dirname, 'local-codex-install.cjs'), 'utf8')
  const delivered = new Set(JSON.parse(/for \(const name of (\[[^\]]+\])\)/.exec(installer)[1].replaceAll("'", '"')))
  const pending = ['local-codex-hook.cjs'], required = new Set()
  for (const name of pending) {
    if (required.has(name)) continue
    required.add(name)
    const source = fs.readFileSync(path.join(__dirname, name), 'utf8')
    for (const match of source.matchAll(/require\(['"]\.\/([^'"]+)['"]\)/g)) pending.push(match[1])
  }
  const resources = JSON.parse(fs.readFileSync(path.join(__dirname, '../package.json'), 'utf8')).build.mac.extraResources
    .find(resource => resource.to === 'local-agent-discovery')
  for (const name of required) {
    assert.equal(delivered.has(name), true, name + ' is a missing installed dependency')
    assert.equal(resources.filter.includes('local-*.cjs') && name.startsWith('local-') && name.endsWith('.cjs'), true)
  }
  assert.equal(delivered.has('local-terminal-metadata.m'), true)
  assert.equal(resources.filter.includes('local-terminal-metadata.m'), true)
})

test('Codex version capability requires a CodeDirectory identity in its installation manifest', async t => {
  const f = fixture(t, 'codex'), manifest = F.readJson(f.p.codexManifest)
  delete manifest.codeDirectoryHash
  F.writeJson(f.p.codexManifest, manifest)
  assert.equal(D.installationStatus(f.home), 'version_identity_unverified')
  const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request })
  const setup = await bridge.setup(token, ['codex'])
  assert.equal(setup.products.codex.status, 'version_identity_unverified')
  assert.equal(setup.products.codex.installed, false)
  assert.equal(setup.products.codex.available, true) // Explicit consent can retry the installer; focus remains disabled.
})

test('same executable path cannot substitute for a verified loaded Codex image', async t => {
  const f = fixture(t, 'codex'), installation = D.verifiedInstallation(f.home), checks = []
  const verifyCode = options => T.verifyLoadedCode({ ...options, execute: (_file, args) => {
    checks.push(args)
    return '{"status":"LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED"}\n'
  } })
  const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect,
    verifyCode, platform: 'darwin', confirmOpen: async () => true })
  const snapshot = await bridge.processes(token)
  assert.equal(snapshot.status, 'degraded')
  assert.deepEqual(snapshot.sessions, [])
  assert.equal(snapshot.processes[0].processAlive, true) // Process liveness and version capability are different facts.
  assert.deepEqual(snapshot.observationErrors, [{ agentKind: 'codex', code: 'LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED' }])
  assert.deepEqual(checks[0], ['verify-code', '91', '1700000000', '0', installation.executablePath, installation.codeDirectoryHash])
  await assert.rejects(bridge.openSession(token, f.identity), /CODEX_VERSION_IDENTITY_UNVERIFIED/)
  assert.deepEqual(f.launches, [])
  T.verifyLoadedCode({ home: f.home, processId: f.session.processId, executablePath: installation.executablePath,
    codeDirectoryHash: installation.codeDirectoryHash, execute: () => '{"status":"verified_loaded_code"}\n' })
  assert.throws(() => T.readCodeDirectoryHash(installation.executablePath, { home: f.home,
    execute: () => '{"status":"LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED"}\n' }), /VERSION_IDENTITY_UNVERIFIED/)
})

const nativeFailures = [
  { name: 'output limit', emit: child => child.stdout.write('x'.repeat(4097)) },
  { name: 'duplicate ready', emit: child => child.stdout.write('{"status":"focus_ready"}\n{"status":"focus_ready"}\n') },
  { name: 'child error', code: 'LOCAL_SESSION_NATIVE_HELPER_UNAVAILABLE', emit: child => child.emit('error', new Error('fixture spawn error')) },
  { name: 'stdin error', emit: child => child.stdin.emit('error', new Error('fixture stdin error')) },
  { name: 'stdout error', emit: child => child.stdout.emit('error', new Error('fixture stdout error')) },
  { name: 'malformed response', emit: child => child.stdout.write('{invalid}\n') },
  { name: 'duplicate result', emit: child => child.stdout.write('{"status":"LOCAL_SESSION_TERMINAL_TAB_NOT_FOUND"}\n{"status":"LOCAL_SESSION_TERMINAL_TAB_NOT_FOUND"}\n') },
  { name: 'failed exit', emit: child => { child.exitCode = 1; child.emit('close', 1) } }
]
for (const dispatched of [false, true]) for (const failure of nativeFailures) test(
  failure.name + (dispatched ? ' after dispatch is unknown' : ' before dispatch is a definite failure'), async t => {
    const f = fixture(t), launches = [], handshakes = []
    const execute = (file, args) => {
      launches.push({ file, args })
      const child = new EventEmitter()
      child.stdout = new PassThrough(); child.stdin = new PassThrough(); child.exitCode = null; child.killed = false
      child.kill = () => { child.killed = true; child.exitCode = 143; queueMicrotask(() => child.emit('close', 143)); return true }
      child.stdin.on('data', bytes => { handshakes.push(bytes.toString()); failure.emit(child) })
      queueMicrotask(() => dispatched ? child.stdout.write('{"status":"focus_ready"}\n') : failure.emit(child))
      return child
    }
    await assert.rejects(T.focusExistingTerminal({ home: f.home, agentKind: f.session.agentKind, processId: f.session.processId,
      expectedTty: f.session.controllingTty, inspect: f.inspect, execute, revalidate: async () => {} }), error =>
      error.message === (dispatched ? 'LOCAL_SESSION_FOCUS_RESULT_UNKNOWN' : failure.code || 'LOCAL_SESSION_TERMINAL_OPEN_FAILED'))
    assert.equal(launches.length, 1)
    assert.deepEqual(handshakes, dispatched ? ['focus\n'] : [])
  })

for (const phase of ['before_ready', 'during_revalidation', 'after_dispatch']) test('controlled focus timeout ' + phase, async t => {
  const f = fixture(t), launches = [], handshakes = [], revalidations = [], kills = [], timeoutDelays = []
  const activeTimers = new Map()
  const timers = {
    setTimeout: (callback, delay) => { timeoutDelays.push(delay); activeTimers.set('timeout', callback); return 'timeout' },
    clearTimeout: id => activeTimers.delete(id),
    setInterval: (callback, delay) => { assert.equal(delay, 25); activeTimers.set('cancellation', callback); return 'cancellation' },
    clearInterval: id => activeTimers.delete(id)
  }
  let releaseValidation
  const validation = new Promise(resolve => { releaseValidation = resolve })
  const child = new EventEmitter()
  child.stdout = new PassThrough(); child.stdin = new PassThrough(); child.exitCode = null; child.killed = false
  child.kill = signal => { kills.push(signal); return false }
  child.stdin.on('data', bytes => {
    handshakes.push(bytes.toString())
    if (phase === 'after_dispatch') activeTimers.get('timeout')()
  })
  const execute = (file, args) => {
    launches.push({ file, args })
    queueMicrotask(() => {
      if (phase === 'before_ready') return activeTimers.get('timeout')()
      child.stdout.write('{"status":"focus_ready"}\n')
      if (phase === 'during_revalidation') queueMicrotask(() => activeTimers.get('timeout')())
    })
    return child
  }
  const revalidate = () => { revalidations.push(phase); return phase === 'during_revalidation' ? validation : Promise.resolve() }
  await assert.rejects(T.focusExistingTerminal({ home: f.home, agentKind: f.session.agentKind, processId: f.session.processId,
    expectedTty: f.session.controllingTty, inspect: f.inspect, execute, revalidate, timers }), error =>
    error.message === (phase === 'after_dispatch' ? 'LOCAL_SESSION_FOCUS_RESULT_UNKNOWN' : 'LOCAL_SESSION_TERMINAL_OPEN_FAILED'))
  releaseValidation()
  await Promise.resolve()
  await Promise.resolve()
  await Promise.resolve()
  child.stdout.write('{"status":"focus_ready"}\n{"status":"focused_existing_terminal"}\n')
  await Promise.resolve()
  assert.deepEqual(timeoutDelays, [20000])
  assert.equal(launches.length, 1)
  assert.deepEqual(handshakes, phase === 'after_dispatch' ? ['focus\n'] : [])
  assert.equal(revalidations.length, phase === 'before_ready' ? 0 : 1)
  assert.deepEqual(kills, ['SIGTERM'])
  child.exitCode = 1
  child.emit('close', 1)
  assert.equal(activeTimers.size, 0)
})

test('a protocol failure prevents late revalidation from dispatching even if helper cancellation fails', async t => {
  const f = fixture(t), handshakes = []
  let release
  const validation = new Promise(resolve => { release = resolve })
  const execute = () => {
    const child = new EventEmitter()
    child.stdout = new PassThrough(); child.stdin = new PassThrough(); child.exitCode = null; child.killed = false
    child.kill = () => { queueMicrotask(() => child.emit('close', 1)); return false }
    child.stdin.on('data', bytes => handshakes.push(bytes.toString()))
    queueMicrotask(() => child.stdout.write('{"status":"focus_ready"}\n{"status":"focus_ready"}\n'))
    return child
  }
  await assert.rejects(T.focusExistingTerminal({ home: f.home, agentKind: f.session.agentKind, processId: f.session.processId,
    expectedTty: f.session.controllingTty, inspect: f.inspect, execute, revalidate: () => validation }), /TERMINAL_OPEN_FAILED/)
  release()
  await Promise.resolve()
  await Promise.resolve()
  assert.deepEqual(handshakes, [])
})

test('Codex setup does not verify a CLI version or grant consent; native cancellation writes no hooks', async t => {
  const f = fixture(t, 'claude-code', false)
  let confirmations = 0
  const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute,
    platform: 'darwin',
    confirm: async () => { confirmations++; return false } })
  const result = await bridge.authorize(token, () => true, ['codex'], true)
  assert.equal(result.authorized, false)
  assert.equal(result.status, 'cancelled')
  assert.equal(result.products.codex.available, true)
  assert.equal(result.products.codex.installed, false)
  assert.equal(confirmations, 1)
  assert.equal(f.calls.some(call => call.method === 'POST'), false)
  assert.equal(fs.existsSync(path.join(f.home, '.codex')), false)
  await assert.rejects(bridge.openSession(token, { ...f.identity, agentKind: 'codex' }), /LOCAL_SESSION_AUTHORIZATION_CHANGED/)
  assert.deepEqual(f.launches, [])
})

test('native cancellation never fabricates authorization or installation', async t => {
  const f = fixture(t, 'claude-code', false)
  const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request, confirm: async () => false })
  const result = await bridge.authorize(token, () => true, ['claude-code'], true)
  assert.equal(result.status, 'cancelled')
  assert.equal(result.authorized, false)
  assert.equal(f.calls.some(call => call.method === 'POST'), false)
  assert.equal(fs.existsSync(f.p.settings), false)
})

test('workspace metadata is not written under a legacy metadata-only product grant', t => {
  const f = fixture(t)
  I.hookState({ home: f.home, epoch, enabled: true })
  const input = H.parseInput(Buffer.from(JSON.stringify({ hook_event_name: 'SessionStart', session_id: 'fixture-hook',
    source: 'startup', cwd: f.session.cwd, transcript_path: '/not-read', prompt: 'not-retained' })))
  H.recordEvent(input, { home: f.home, identity: { pid: 99, processStartEpochSeconds: 1700000000, processStartNanos: 0, eventStartedAtUs: 1700000001000000 }, now: 1700000001000 })
  const names = fs.readdirSync(f.p.claudeSessions)
  const record = F.readJson(path.join(f.p.claudeSessions, names[0]))
  assert.equal(Object.hasOwn(record, 'cwd'), false)
  assert.equal(Object.hasOwn(record, 'prompt'), false)
  I.hookState({ home: f.home, epoch, enabled: true, workspaceBinding: true })
  H.recordEvent(input, { home: f.home, identity: { pid: 99, processStartEpochSeconds: 1700000000, processStartNanos: 0, eventStartedAtUs: 1700000002000000 }, now: 1700000002000 })
  assert.equal(F.readJson(path.join(f.p.claudeSessions, names[0])).cwd, f.session.cwd)
})

test('Pi copies only consented SDK workspace and session-file metadata', t => {
  const f = fixture(t, 'pi-cli')
  P.monitorState({ home: f.home, epoch, enabled: true, workspaceBinding: true })
  M.writeRecord({ name: 'session_start', reason: 'startup', sessionId: 'fixture-pi', cwd: f.session.cwd,
    sessionFile: f.session.sessionFile, prompt: 'not-retained' }, {
    home: f.home, identity: { pid: 99, processStartEpochSeconds: 1700000000, processStartNanos: 0 }, now: 1700000001000
  })
  const names = fs.readdirSync(f.p.piSessions)
  const record = F.readJson(path.join(f.p.piSessions, names[0]))
  assert.equal(record.cwd, f.session.cwd)
  assert.equal(record.sessionFile, f.session.sessionFile)
  assert.equal(Object.hasOwn(record, 'prompt'), false)
  assert.equal(M.validRecord(record), true)
})

test('Pi SDK paths are not even accessed without explicit workspace consent', t => {
  const f = fixture(t, 'pi-cli')
  P.monitorState({ home: f.home, epoch, enabled: true, workspaceBinding: false })
  const handlers = new Map()
  let pathReads = 0
  let tick = 0
  const ctx = { mode: 'tui', sessionManager: {
    getSessionId: () => 'sdk-pi', getHeader: () => ({ id: 'sdk-pi' }),
    getSessionFile: () => { pathReads++; return f.session.sessionFile }
  }, get cwd() { pathReads++; return f.session.cwd } }
  assert.equal(M.attachPiMonitor({ on: (name, handler) => handlers.set(name, handler) }, {
    home: f.home, runtime: { pid: 99 }, readProcess: f.inspect, now: () => 1700000002000 + tick++
  }), true)
  handlers.get('session_start')({ reason: 'startup' }, ctx)
  assert.equal(pathReads, 0)
  const recordFile = path.join(f.p.piSessions, fs.readdirSync(f.p.piSessions)[0])
  assert.equal(Object.hasOwn(F.readJson(recordFile), 'cwd'), false)
  assert.equal(Object.hasOwn(F.readJson(recordFile), 'sessionFile'), false)
  P.monitorState({ home: f.home, epoch, enabled: true, workspaceBinding: true })
  handlers.get('agent_start')({}, ctx)
  assert.equal(pathReads, 2)
  assert.equal(F.readJson(recordFile).cwd, f.session.cwd)
  assert.equal(F.readJson(recordFile).sessionFile, f.session.sessionFile)
})

for (const kind of ['claude-code', 'pi-cli', 'codex']) test(`${kind} focuses only the exact revalidated running terminal`, async t => {
  const f = fixture(t, kind)
  const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect, verifyCode: f.verifyCode, platform: 'darwin', confirmOpen: async () => true })
  const result = await bridge.openSession(token, f.identity)
  assert.equal(result.status, 'focused_existing_terminal')
  assert.equal(result.sourceSessionId, f.session.sessionId)
  assert.equal(result.processId, f.session.processId)
  assert.equal(result.instanceId, f.session.instanceId)
  assert.equal(result.lifecycleGeneration, f.session.lifecycleGeneration)
  assert.equal(result.originalProcessAttached, false)
  assert.equal(Object.hasOwn(result, 'sessionId'), false) // No new CLI session ID has been observed yet.
  assert.equal(f.launches.length, 1)
  assert.equal(f.launches[0].file, path.join(f.p.native, 'local-terminal-metadata'))
  assert.deepEqual(f.launches[0].args, ['focus', kind, '91', '1700000000', '0', '/dev/ttys003', f.inspect(91).executablePath, kind === 'codex' ? '1'.repeat(40) : '-'])
  assert.equal(f.launches[0].args.some(argument => /resume|fork|attach|prompt/.test(argument)), false)
})

test('changed epoch, account, generation, and duplicate identity all fail closed', async t => {
  const f = fixture(t)
  let confirmations = 0
  const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect, platform: 'darwin',
    confirmOpen: async () => { confirmations++; return true } })
  await assert.rejects(bridge.openSession(token, { ...f.identity, accountId: '8' }), /AUTHORIZATION_CHANGED/)
  await assert.rejects(bridge.openSession(token, { ...f.identity, authorizationEpoch: 'dddddddd-dddd-4ddd-8ddd-dddddddddddd' }), /AUTHORIZATION_CHANGED/)
  await assert.rejects(bridge.openSession(token, { ...f.identity, lifecycleGeneration: 3 }), /IDENTITY_CHANGED/)
  await assert.rejects(bridge.openSession(token, { ...f.identity, processId: '92@1700000000.0' }), /IDENTITY_CHANGED/)
  await assert.rejects(bridge.openSession(token, { ...f.identity, processId: '91@1700000000.1000' }), /IDENTITY_CHANGED/)
  f.setRows([f.session, { ...f.session }])
  await assert.rejects(bridge.openSession(token, f.identity), /IDENTITY_CHANGED/)
  assert.equal(confirmations, 0)
  assert.deepEqual(f.launches, [])
})

test('revocation or renderer navigation while confirmation is open never launches', async t => {
  const f = fixture(t)
  let current = true
  const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect, platform: 'darwin',
    confirmOpen: async () => { current = false; return true } })
  await assert.rejects(bridge.openSession(token, f.identity, () => current), /CALLER_CHANGED/)
  assert.deepEqual(f.launches, [])
  const revoked = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect, platform: 'darwin',
    confirmOpen: async () => { f.revoke(); return true } })
  await assert.rejects(revoked.openSession(token, f.identity), /AUTHORIZATION_CHANGED/)
  assert.deepEqual(f.launches, [])
})

test('focus does not require a saved Pi session file and unsupported platforms perform no OS action', async t => {
  const f = fixture(t, 'pi-cli')
  const unsupported = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect, platform: 'linux', confirmOpen: async () => true })
  await assert.rejects(unsupported.openSession(token, f.identity), /UNSUPPORTED_PLATFORM/)
  assert.deepEqual(f.launches, [])
  f.session.sessionFile = null; f.identity.sessionFile = null
  f.setRows([f.session])
  const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect, platform: 'darwin', confirmOpen: async () => true })
  assert.equal((await bridge.openSession(token, f.identity)).status, 'focused_existing_terminal')
})

test('cancelled reopen and post-confirmation lifecycle or workspace-scope changes never launch', async t => {
  const f = fixture(t)
  const cancelled = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect,
    platform: 'darwin', confirmOpen: async () => false })
  assert.deepEqual(await cancelled.openSession(token, f.identity), { status: 'cancelled' })
  const changed = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect,
    platform: 'darwin', confirmOpen: async () => {
      f.setRows([{ ...f.session, lifecycle: 'ended', event: 'SessionEnd', startSource: 'end' }])
      return true
    } })
  await assert.rejects(changed.openSession(token, f.identity), /IDENTITY_CHANGED/)
  f.setRows([f.session])
  const unbound = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect,
    platform: 'darwin', confirmOpen: async () => {
      I.hookState({ home: f.home, epoch, enabled: true, workspaceBinding: false })
      return true
    } })
  await assert.rejects(unbound.openSession(token, f.identity), /AUTHORIZATION_CHANGED/)
  assert.deepEqual(f.launches, [])
})

test('local product state from a different epoch cannot be reported as installed or observed', async t => {
  const f = fixture(t)
  I.hookState({ home: f.home, epoch: 'dddddddd-dddd-4ddd-8ddd-dddddddddddd', enabled: true, workspaceBinding: true })
  const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request })
  const setup = await bridge.setup(token, ['claude-code'])
  assert.equal(setup.products['claude-code'].installed, false)
  assert.equal(setup.products['claude-code'].workspaceBinding, false)
  const snapshot = await bridge.processes(token)
  assert.deepEqual(snapshot.sessions, [])
  assert.deepEqual(snapshot.processes, [])
})

test('one installer failure never enables that product or removes the successfully consented sibling', async t => {
  const f = fixture(t, 'claude-code', false)
  fs.mkdirSync(f.p.settingsDir, { mode: 0o700 })
  fs.writeFileSync(f.p.settings, JSON.stringify({ disableAllHooks: true }), { mode: 0o600 })
  const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request, prepareNative: f.prepareNative, confirm: async () => true })
  const result = await bridge.authorize(token, () => true, ['claude-code', 'pi-cli'], true)
  assert.equal(result.authorized, true)
  assert.equal(result.products['claude-code'].installed, false)
  assert.equal(result.products['pi-cli'].installed, true)
  assert.equal(result.products['pi-cli'].workspaceBinding, true)
  assert.equal(result.installErrors['claude-code'], 'CLAUDE_HOOK_SETTINGS_UNSUPPORTED_OR_DISABLED')
  assert.deepEqual(JSON.parse(fs.readFileSync(f.p.settings)), { disableAllHooks: true })
})

test('a failed product enable rolls back a newly created shared grant instead of reporting success', async t => {
  const f = fixture(t, 'claude-code', false)
  const request = async call => {
    const result = await f.request(call)
    if (call.path.endsWith('/authorization')) fs.chmodSync(f.p.hookState, 0o644) // Fixture-only private-file validation failure.
    return result
  }
  const bridge = createLocalDiscoveryBridge({ home: f.home, request, prepareNative: f.prepareNative, confirm: async () => true })
  const result = await bridge.authorize(token, () => true, ['claude-code'], true)
  assert.equal(result.authorized, false)
  assert.equal(result.products['claude-code'].installed, false)
  assert.equal(f.calls.some(call => call.path.endsWith('/authorization/revoke')), true)
})

test('selected-product revocation does not revoke or hide the still-enabled sibling', async t => {
  const f = fixture(t)
  P.installMonitor({ home: f.home, epoch, workspaceBinding: true })
  P.monitorState({ home: f.home, epoch, enabled: true, workspaceBinding: true })
  const pi = { ...f.session, agentKind: 'pi-cli', sessionId: 'sibling-pi', source: 'pi-monitor', event: 'agent_start', taskState: 'running' }
  f.setRows([f.session, pi])
  const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request })
  const result = await bridge.revoke(token, ['claude-code'])
  assert.equal(result.products['claude-code'].installed, false)
  assert.equal(f.calls.some(call => call.path.endsWith('/authorization/revoke')), false)
  const snapshot = await bridge.processes(token)
  assert.deepEqual(snapshot.sessions.map(row => row.agentKind), ['pi-cli'])
  assert.equal(snapshot.sessions[0].cwd, pi.cwd)
  assert.equal((await bridge.setup(token, ['pi-cli'])).products['pi-cli'].installed, true)
})

test('invalid workspace consent cannot be coerced into an enabled scope', t => {
  const f = fixture(t, 'claude-code', false)
  assert.throws(() => I.hookState({ home: f.home, epoch, enabled: true, workspaceBinding: 'true' }), /INVALID_CONSENT/)
  assert.throws(() => P.monitorState({ home: f.home, epoch, enabled: true, workspaceBinding: 'true' }), /INVALID_CONSENT/)
  assert.equal(H.validState({ version: 1, enabled: true, authorizationEpoch: epoch, workspaceBinding: 'true' }), false)
  assert.equal(M.validState({ version: 1, enabled: true, authorizationEpoch: epoch, workspaceBinding: 'true' }), false)
})

test('Pi scope upgrade replaces only verified owned files and rejects a user-modified extension', t => {
  const f = fixture(t, 'pi-cli')
  const extension = P.extensionPaths(f.home)
  const monitor = extension.files.get('monitor.cjs')
  const before = fs.readFileSync(monitor)
  P.installMonitor({ home: f.home, epoch, workspaceBinding: false })
  assert.deepEqual(fs.readFileSync(monitor), before)
  assert.equal(F.readJson(f.p.piMonitorState).enabled, false)
  fs.appendFileSync(monitor, '\n// user modification\n')
  const userBytes = fs.readFileSync(monitor)
  assert.throws(() => P.installMonitor({ home: f.home, epoch, workspaceBinding: true }), /INSTALL_CONFLICT/)
  assert.deepEqual(fs.readFileSync(monitor), userBytes)
})

test('Codex lifecycle profile accepts only its verified released version and drops all content fields', () => {
  assert.equal(D.supportedVersion('codex-cli 0.173.0\n'), true)
  for (const version of ['codex-cli 0.124.0', 'codex-cli 0.174.0', 'codex-cli 0.173.0-dev', 'unknown']) {
    assert.equal(D.supportedVersion(version), false)
  }
  const input = CH.parseNativeInput(Buffer.from(JSON.stringify({ session_id: 'codex-test', hook_event_name: 'SessionStart', source: 'startup',
    cwd: '/workspace', transcript_path: '/never-opened', prompt: 'never-retained', input_messages: ['never-retained'] })))
  assert.deepEqual(input, { sessionId: 'codex-test', event: 'SessionStart', source: 'startup', cwd: '/workspace' })
  assert.deepEqual(CH.parseNativeInput(Buffer.from('{"session_id":"codex-test","hook_event_name":"SessionEnd","reason":"other"}')),
    { sessionId: 'codex-test', event: 'SessionEnd', source: 'end' })
  assert.throws(() => CH.parseNativeInput(Buffer.from('{"session_id":"codex-test","type":"agent-turn-complete"}')), /SCHEMA_UNSUPPORTED/)
  const original = { description: 'user hooks', hooks: { SessionStart: [{ hooks: [{ type: 'command', command: 'user-hook' }] }],
    SessionEnd: [{ hooks: [{ type: 'command', command: 'nexus-owned' }, { type: 'command', command: 'user-end' }] }] }, trust: 'user-value' }
  assert.deepEqual(D.strip(D.hooksConfig(Buffer.from(JSON.stringify(original))), 'nexus-owned'), { ...original,
    hooks: { SessionStart: original.hooks.SessionStart, SessionEnd: [{ hooks: [{ type: 'command', command: 'user-end' }] }] } })
})

test('metadata helper protocol accepts precise identity and refuses fields outside its allowlist', () => {
  const row = { pid: 91, parentPid: 3, uid: F.UID(), startEpochSeconds: 1700000000, startNanos: 123000,
    executable: 'claude', executablePath: '/fixture/claude', tty: '/dev/ttys003' }
  assert.deepEqual(T.parseProcessRow(JSON.stringify(row)), row)
  for (const changed of [{ tty: 'ttys003' }, { startNanos: 123001 }, { executablePath: 'relative' }, { prompt: 'not-retained' }]) {
    assert.throws(() => T.parseProcessRow(JSON.stringify({ ...row, ...changed })), /PROCESS_UNVERIFIED/)
  }
})

test('hook ancestors must identify the product process rather than a Node runtime or child shell', () => {
  const row = (pid, parentPid, executable, uid = F.UID()) => ({ pid, parentPid, executable, uid, startEpochSeconds: 1700000000,
    startNanos: 123000, executablePath: '/fixture/' + executable, tty: '/dev/ttys003' })
  const chain = new Map([[302, row(302, 301, 'Electron')], [301, row(301, 300, 'zsh')], [300, row(300, 2, 'claude')]])
  assert.deepEqual(H.claudeParent({ hookPid: 302, readProcess: pid => chain.get(pid), includeTty: true }),
    { pid: 300, processStartEpochSeconds: 1700000000, processStartNanos: 123000, productExecutablePath: '/fixture/claude',
      eventStartedAtUs: 1700000000000123, controllingTty: '/dev/ttys003' })
  chain.set(300, row(300, 2, 'node'))
  assert.equal(H.claudeParent({ hookPid: 302, readProcess: pid => chain.get(pid) }), null)
  chain.set(300, row(300, 2, 'codex', F.UID() + 1))
  assert.equal(CH.codexParent({ hookPid: 302, readProcess: pid => chain.get(pid) }), null)
  chain.set(300, row(300, 2, 'codex'))
  assert.equal(CH.codexParent({ hookPid: 302, readProcess: pid => chain.get(pid) }).pid, 300)
  let anchorReads = 0
  assert.equal(CH.codexParent({ hookPid: 302, readProcess: pid => pid === 302 && ++anchorReads > 1
    ? row(302, 999, 'Electron') : chain.get(pid) }), null)
})

test('exact native process birth rejects reuse within the same second and changed TTY before dispatch', async t => {
  const f = fixture(t)
  for (const change of [{ startNanos: 1000 }, { uid: F.UID() + 1 }, { tty: '/dev/ttys004' }, { executable: 'node' }]) {
    const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, platform: 'darwin',
      inspect: pid => ({ ...f.inspect(pid), ...change }), confirmOpen: async () => true })
    await assert.rejects(bridge.openSession(token, f.identity), /PROCESS_UNVERIFIED/)
  }
  assert.deepEqual(f.launches, [])
})

test('the native terminal boundary rejects missing or duplicate tabs and unsupported applications without a fallback', async t => {
  const f = fixture(t)
  for (const status of ['LOCAL_SESSION_TERMINAL_TAB_NOT_FOUND', 'LOCAL_SESSION_TERMINAL_TAB_AMBIGUOUS',
    'LOCAL_SESSION_TERMINAL_UNSUPPORTED', 'LOCAL_SESSION_TERMINAL_AUTOMATION_DENIED']) {
    f.setNativeStatus(status)
    const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect,
      platform: 'darwin', confirmOpen: async () => true })
    await assert.rejects(bridge.openSession(token, f.identity), error => error.message === status)
  }
  assert.equal(f.launches.length, 4)
  assert.equal(f.launches.every(call => call.file === path.join(f.p.native, 'local-terminal-metadata')), true)
})

test('ending, revocation, and cancellation at native readiness prevent focus dispatch', async t => {
  const f = fixture(t)
  f.onNativeReady(() => f.setRows([{ ...f.session, lifecycle: 'ended', event: 'SessionEnd', startSource: 'end' }]))
  const ended = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect,
    platform: 'darwin', confirmOpen: async () => true })
  await assert.rejects(ended.openSession(token, f.identity), /AUTHORIZATION_CHANGED|CALLER_CHANGED/)
  f.setRows([f.session])
  f.onNativeReady(() => I.hookState({ home: f.home, epoch, enabled: false }))
  await assert.rejects(ended.openSession(token, f.identity), /AUTHORIZATION_CHANGED|CALLER_CHANGED/)
  I.hookState({ home: f.home, epoch, enabled: true, workspaceBinding: true, terminalFocus: true })
  let current = true
  f.onNativeReady(() => { current = false })
  await assert.rejects(ended.openSession(token, f.identity, () => current), /AUTHORIZATION_CHANGED|CALLER_CHANGED/)
})

test('a revoke after dispatch returns unknown rather than a false focus success', async t => {
  const f = fixture(t)
  f.onNativeDispatch(f.revoke)
  const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect,
    platform: 'darwin', confirmOpen: async () => true })
  await assert.rejects(bridge.openSession(token, f.identity), /FOCUS_RESULT_UNKNOWN/)
})

test('activity updates keep the same instance focusable while late lifecycle events cannot resurrect ended sessions', async t => {
  const f = fixture(t, 'pi-cli')
  f.setRows([{ ...f.session, event: 'agent_settled', taskState: 'idle', observedAt: '2026-12-22T00:00:02Z' }])
  const bridge = createLocalDiscoveryBridge({ home: f.home, request: f.request, execute: f.execute, inspect: f.inspect,
    platform: 'darwin', confirmOpen: async () => true })
  assert.equal((await bridge.openSession(token, f.identity)).status, 'focused_existing_terminal')
  const identity = { pid: 99, processStartEpochSeconds: 1700000000, processStartNanos: 1000 }
  I.hookState({ home: f.home, epoch, enabled: true })
  H.recordEvent({ sessionId: 'ordered', event: 'SessionStart', source: 'startup' }, { home: f.home, identity: { ...identity, eventStartedAtUs: 1700000001000000 }, now: 1700000001000 })
  H.recordEvent({ sessionId: 'ordered', event: 'SessionEnd', source: 'end' }, { home: f.home, identity: { ...identity, eventStartedAtUs: 1700000003000000 }, now: 1700000003000 })
  assert.equal(H.recordEvent({ sessionId: 'ordered', event: 'SessionStart', source: 'compact' },
    { home: f.home, identity: { ...identity, eventStartedAtUs: 1700000004000000 }, now: 1700000004000 }).status, 'outdated')
  assert.equal(H.recordEvent({ sessionId: 'ordered', event: 'SessionEnd', source: 'end' },
    { home: f.home, identity: { ...identity, eventStartedAtUs: 1700000002000000 }, now: 1700000005000 }).status, 'outdated')
})

test('an end observed before its delayed start stays ended for all products', t => {
  for (const kind of ['claude-code', 'codex']) {
    const f = fixture(t, kind), hook = kind === 'claude-code' ? H : CH
    const identity = { pid: 99, processStartEpochSeconds: 1700000000, processStartNanos: 1000 }
    assert.equal(hook.recordEvent({ sessionId: 'cold-end', event: 'SessionEnd', source: 'end' },
      { home: f.home, identity: { ...identity, eventStartedAtUs: 1700000003000000 }, now: 1700000003000 }).status, 'ended')
    assert.equal(hook.recordEvent({ sessionId: 'cold-end', event: 'SessionStart', source: 'startup' },
      { home: f.home, identity: { ...identity, eventStartedAtUs: 1700000002000000 }, now: 1700000004000 }).status, 'outdated')
  }
  const f = fixture(t, 'pi-cli'), identity = { pid: 99, processStartEpochSeconds: 1700000000, processStartNanos: 1000 }
  assert.equal(M.writeRecord({ name: 'session_shutdown', sessionId: 'cold-pi-end', reason: 'quit' },
    { home: f.home, identity, now: 1700000003000 }).status, 'ended')
  assert.equal(M.writeRecord({ name: 'session_start', sessionId: 'cold-pi-end', reason: 'startup' },
    { home: f.home, identity, now: 1700000002000 }).status, 'outdated')
})

test('revoke and re-enable with identical epoch and scopes cannot reuse an earlier consent capture', t => {
  const f = fixture(t)
  const observedConsentFile = fs.lstatSync(f.p.hookState, { bigint: true })
  I.hookState({ home: f.home, epoch, enabled: false })
  I.hookState({ home: f.home, epoch, enabled: true, workspaceBinding: true, terminalFocus: true })
  assert.equal(H.recordEvent({ sessionId: 'grant-race', event: 'SessionStart', source: 'startup' }, {
    home: f.home, observedConsentFile, identity: { pid: 99, processStartEpochSeconds: 1700000000,
      processStartNanos: 0, eventStartedAtUs: 1700000002000000 }, now: 1700000002000
  }).status, 'disabled')
})
