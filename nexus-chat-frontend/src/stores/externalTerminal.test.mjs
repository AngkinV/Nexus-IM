import assert from 'node:assert/strict'
import { after, afterEach, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import { createPinia, setActivePinia } from 'pinia'
import { nextTick } from 'vue'

let server, terminalAPI, parseLocalAgentDiscoveryResponse, useUserStore, useExternalTerminalStore, originalApi
const originalElectronAPI = globalThis.electronAPI
const storage = new Map()
const originalStorage = globalThis.localStorage

before(async () => {
  globalThis.localStorage = {
    getItem: key => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: key => storage.delete(key)
  }
  server = await createServer({
    cacheDir: process.env.NEXUS_TEST_CACHE_DIR,
    configFile: false,
    optimizeDeps: { noDiscovery: true },
    root: fileURLToPath(new URL('../../', import.meta.url)),
    resolve: { alias: { '@': fileURLToPath(new URL('../', import.meta.url)) } },
    server: { ws: false, middlewareMode: true, hmr: false, watch: null },
    logLevel: 'error'
  })
  ;({ terminalAPI, parseLocalAgentDiscoveryResponse } = await server.ssrLoadModule('/src/services/terminalApi.js'))
  ;({ useUserStore } = await server.ssrLoadModule('/src/stores/user.js'))
  ;({ useExternalTerminalStore } = await server.ssrLoadModule('/src/stores/externalTerminal.js'))
  originalApi = { ...terminalAPI }
})

after(async () => {
  await server?.close()
  globalThis.localStorage = originalStorage
})

beforeEach(() => {
  storage.clear()
  storage.set('token', 'terminal-test-token')
  storage.set('user', JSON.stringify({ id: 7, nickname: 'Tester' }))
  setActivePinia(createPinia())
  const user = useUserStore()
  user.token = storage.get('token')
  user.currentUser = { id: 7, nickname: 'Tester' }
})

afterEach(() => {
  Object.assign(terminalAPI, originalApi)
  globalThis.electronAPI = originalElectronAPI
})

const localEpoch = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
const localSetupFixture = () => ({ status: 'ready', nativeHelperStatus: 'ready', accountId: '7', authorized: true, observationOnly: true,
  authorizationEpoch: localEpoch, selectedProducts: ['claude-code', 'pi-cli', 'codex'],
  claudeHookStatus: 'installed', piMonitorStatus: 'installed', products: {
    'claude-code': { available: true, installed: true, status: 'installed', workspaceBinding: true, terminalFocus: true },
    'pi-cli': { available: true, installed: true, status: 'installed', workspaceBinding: true, terminalFocus: true },
    codex: { available: false, installed: false, status: 'unsupported', dryRun: true }
  } })
const localSessionFixture = (kind, overrides = {}) => ({ id: 'a'.repeat(64), agentKind: kind,
  sessionId: kind === 'pi-cli' ? 'pi-fixture' : 'claude-fixture', lifecycle: 'live',
  source: kind === 'pi-cli' ? 'pi-monitor' : kind === 'codex' ? 'codex-hook' : 'claude-hook', observationOnly: true,
  instanceId: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', lifecycleGeneration: 1,
  processId: '91@1700000000.0', processAlive: true, event: kind === 'pi-cli' ? 'agent_start' : 'SessionStart',
  startSource: 'startup', startedAt: '2026-12-22T00:00:00Z', observedAt: '2026-12-22T00:00:01Z',
  taskState: kind === 'pi-cli' ? 'running' : 'unknown', capabilities: [], cwd: '/fixture/workspace',
  sessionFile: kind === 'pi-cli' ? '/fixture/pi-session.jsonl' : null, controllingTty: '/dev/ttys003', ...overrides })
const localSnapshotFixture = sessions => ({ status: 'ready', accountId: '7', authorizationEpoch: localEpoch,
  processes: sessions.filter(session => session.processAlive).map(session => ({ id: session.processId, agentKind: session.agentKind, processAlive: true })), sessions })

test('local parser preserves reported workspace, event, identity and capabilities without merging products', () => {
  const claude = localSessionFixture('claude-code')
  const pi = localSessionFixture('pi-cli')
  const nextLifecycle = localSessionFixture('claude-code', { lifecycleGeneration: 2 })
  const parsed = parseLocalAgentDiscoveryResponse(localSnapshotFixture([claude, pi, nextLifecycle]))
  assert.equal(parsed.sessions.length, 3)
  assert.equal(parsed.sessions[0].cwd, claude.cwd)
  assert.equal(parsed.sessions[1].sessionFile, pi.sessionFile)
  assert.equal(parsed.sessions[0].event, claude.event)
  assert.equal(parsed.sessions[2].lifecycleGeneration, 2)
  assert.deepEqual(parsed.sessions[0].capabilities, [])
  assert.equal(parsed.authorizationEpoch, localEpoch)
})

test('local parser keeps real ended-process identity and unmatched task metadata without adding workspace guesses', () => {
  const ended = localSessionFixture('claude-code', { lifecycle: 'ended', event: 'SessionEnd', startSource: 'end' })
  const unmatched = localSessionFixture('pi-cli', { lifecycle: 'unmatched', processAlive: false, processId: null, cwd: null, sessionFile: null })
  const parsed = parseLocalAgentDiscoveryResponse(localSnapshotFixture([ended, unmatched]))
  assert.equal(parsed.sessions[0].lifecycle, 'ended')
  assert.equal(parsed.sessions[0].processAlive, true)
  assert.equal(parsed.sessions[0].processId, ended.processId)
  assert.equal(parsed.sessions[1].taskState, 'running')
  assert.equal(parsed.sessions[1].cwd, null)
  assert.equal(parsed.sessions[1].sessionFile, null)
})

test('one invalid product and all duplicate lifecycle identities fail closed without hiding the valid sibling', () => {
  const claude = localSessionFixture('claude-code')
  const pi = localSessionFixture('pi-cli')
  const rejectedClaude = parseLocalAgentDiscoveryResponse(localSnapshotFixture([{ ...claude, cwd: 'guessed-relative-path' }, pi]))
  assert.deepEqual(rejectedClaude.sessions.map(session => session.agentKind), ['pi-cli'])
  const duplicates = parseLocalAgentDiscoveryResponse(localSnapshotFixture([claude, { ...claude }, pi]))
  assert.deepEqual(duplicates.sessions.map(session => session.agentKind), ['pi-cli'])
  const codex = parseLocalAgentDiscoveryResponse(localSnapshotFixture([claude, { ...pi, agentKind: 'codex' }]))
  assert.deepEqual(codex.sessions.map(session => session.agentKind), ['claude-code'])
})

test('Codex lifecycle metadata is accepted only from its observer and does not infer process survival from a session start', () => {
  const open = localSessionFixture('codex', { sessionId: 'codex-fixture', processAlive: false, processId: null })
  const parsed = parseLocalAgentDiscoveryResponse(localSnapshotFixture([open]))
  assert.equal(parsed.sessions.length, 1)
  assert.equal(parsed.sessions[0].source, 'codex-hook')
  assert.equal(parsed.sessions[0].lifecycle, 'live')
  assert.equal(parsed.sessions[0].processAlive, false)
  assert.equal(parsed.sessions[0].processId, null)
  assert.equal(parsed.processes.length, 0)
})

test('local lists display only live authorized session identities and reject account or epoch drift', async () => {
  const store = useExternalTerminalStore()
  terminalAPI.localDiscoverySetup = async () => localSetupFixture()
  const first = localSessionFixture('claude-code')
  const second = localSessionFixture('claude-code', { instanceId: 'cccccccc-cccc-4ccc-8ccc-cccccccccccc', processId: '92@1700000000.0' })
  terminalAPI.localProcesses = async () => localSnapshotFixture([first, second, localSessionFixture('pi-cli', { lifecycle: 'ended', processAlive: false })])
  await store.refreshLocalSetup()
  await store.refreshLocalProcesses()
  assert.equal(store.localLiveSessionCount, 2)
  assert.equal(store.liveLocalSessions.length, 2)
  assert.equal(store.groupedLocalCli[0].targets.length, 2)
  assert.equal(store.groupedOnlineCli.length, 0)
  assert.equal(store.targets.length, 0)
  terminalAPI.localProcesses = async () => ({ ...localSnapshotFixture([first]), authorizationEpoch: 'dddddddd-dddd-4ddd-8ddd-dddddddddddd' })
  await store.refreshLocalProcesses()
  assert.equal(store.localLiveSessionCount, 0)
  assert.equal(store.localDiscovery.status, 'authorization_required')
  terminalAPI.localProcesses = async () => ({ ...localSnapshotFixture([first]), accountId: '8' })
  await store.refreshLocalProcesses()
  assert.equal(store.liveLocalSessions.length, 0)
  assert.equal(store.localDiscovery.status, 'forbidden')
})

test('independent native reads remain usable after connector inventory fails without hiding its error', async () => {
  const store = useExternalTerminalStore()
  const failure = Object.assign(new Error('connector inventory unavailable'), { status: 503 })
  terminalAPI.hosts = async () => { throw failure }
  terminalAPI.list = async () => { throw failure }
  let nativeSetupReads = 0, nativeSessionReads = 0
  terminalAPI.localDiscoverySetup = async () => { nativeSetupReads++; return localSetupFixture() }
  const session = localSessionFixture('claude-code')
  terminalAPI.localProcesses = async () => { nativeSessionReads++; return localSnapshotFixture([session]) }
  assert.equal((await store.refresh()).ok, false)
  assert.equal(nativeSetupReads, 0)
  assert.equal(nativeSessionReads, 0)
  await store.refreshLocalSetup()
  await store.refreshLocalProcesses()
  assert.equal(nativeSetupReads, 1)
  assert.equal(nativeSessionReads, 1)
  assert.equal(store.localDiscovery.status, 'ready')
  assert.equal(store.localLiveSessionCount, 1)
  assert.equal(store.liveLocalSessions[0].sessionId, session.sessionId)
  assert.equal(store.serviceState, 'disabled')
  assert.equal(store.error, failure.message)
  assert.equal(store.targets.length, 0)
})

test('focus IPC forwards exact reported identity with owner and epoch, never remote commands', async () => {
  globalThis.electronAPI = { platform: 'darwin', openLocalAgentSession: async () => {} }
  const store = useExternalTerminalStore()
  terminalAPI.localDiscoverySetup = async () => localSetupFixture()
  const session = localSessionFixture('pi-cli')
  terminalAPI.localProcesses = async () => localSnapshotFixture([session])
  await store.refreshLocalSetup(); await store.refreshLocalProcesses()
  let forwarded
  terminalAPI.openLocalAgentSession = async payload => {
    forwarded = payload
    return { status: 'focused_existing_terminal', agentKind: session.agentKind, sourceSessionId: session.sessionId,
      instanceId: session.instanceId, lifecycleGeneration: session.lifecycleGeneration, processId: session.processId,
      accountId: '7', authorizationEpoch: localEpoch, originalProcessAttached: false }
  }
  terminalAPI.command = async () => { throw new Error('remote control must not be invoked') }
  await store.openLocalSession(session)
  assert.equal(forwarded.session.accountId, '7')
  assert.equal(forwarded.session.authorizationEpoch, localEpoch)
  assert.equal(forwarded.session.sessionFile, session.sessionFile)
  assert.equal(forwarded.session.instanceId, session.instanceId)
  assert.equal(forwarded.session.lifecycleGeneration, session.lifecycleGeneration)
  assert.equal(forwarded.session.controllingTty, session.controllingTty)
  assert.equal(Object.hasOwn(forwarded.session, 'argv'), false)
  assert.equal(store.localSessionOpening, false)
})

test('a local open is single-flight and late replies after cancellation or account change are ignored', async () => {
  globalThis.electronAPI = { platform: 'darwin', openLocalAgentSession: async () => {} }
  const store = useExternalTerminalStore()
  const session = localSessionFixture('pi-cli')
  terminalAPI.localDiscoverySetup = async () => localSetupFixture()
  terminalAPI.localProcesses = async () => localSnapshotFixture([session])
  await store.refreshLocalSetup(); await store.refreshLocalProcesses()
  let complete, calls = 0
  terminalAPI.openLocalAgentSession = () => { calls++; return new Promise(resolve => { complete = resolve }) }
  const opening = store.openLocalSession(session)
  assert.equal(store.localSessionOpening, true)
  assert.equal(await store.openLocalSession(session), false)
  assert.equal(calls, 1)
  store.cancelLocalSessionOpen()
  complete({ status: 'focused_existing_terminal', agentKind: 'pi-cli', sourceSessionId: session.sessionId,
    originalProcessAttached: false })
  assert.equal(await opening, false)
  assert.equal(store.localSessionOpening, false)
  const late = store.openLocalSession(session)
  useUserStore().setUser({ id: 8, nickname: 'Other account' })
  complete({ status: 'focused_existing_terminal', agentKind: 'pi-cli', sourceSessionId: session.sessionId,
    originalProcessAttached: false })
  assert.equal(await late, false)
  assert.equal(store.localSessionOpening, false)
})

test('an attach-shaped or invented new-session reply is never accepted as original terminal focus', async () => {
  globalThis.electronAPI = { platform: 'darwin', openLocalAgentSession: async () => {} }
  const store = useExternalTerminalStore()
  const session = localSessionFixture('claude-code')
  terminalAPI.localDiscoverySetup = async () => localSetupFixture()
  terminalAPI.localProcesses = async () => localSnapshotFixture([session])
  await store.refreshLocalSetup(); await store.refreshLocalProcesses()
  terminalAPI.openLocalAgentSession = async () => ({ status: 'opened_new_terminal', agentKind: 'claude-code',
    sourceSessionId: session.sessionId, openMode: 'attach_original', originalProcessAttached: true })
  await assert.rejects(store.openLocalSession(session), error => error.code === 'LOCAL_SESSION_IDENTITY_CHANGED')
  assert.equal(store.localSessionOpening, false)
})

test('a focused receipt requires the original process, lifecycle, epoch, and a false PTY-attachment flag', async () => {
  globalThis.electronAPI = { platform: 'darwin', openLocalAgentSession: async () => {} }
  const store = useExternalTerminalStore(), session = localSessionFixture('claude-code')
  terminalAPI.localDiscoverySetup = async () => localSetupFixture()
  terminalAPI.localProcesses = async () => localSnapshotFixture([session])
  await store.refreshLocalSetup(); await store.refreshLocalProcesses()
  const valid = { status: 'focused_existing_terminal', agentKind: session.agentKind, sourceSessionId: session.sessionId,
    instanceId: session.instanceId, lifecycleGeneration: session.lifecycleGeneration, processId: session.processId,
    accountId: '7', authorizationEpoch: localEpoch, originalProcessAttached: false }
  for (const changed of [{ originalProcessAttached: true }, { processId: '91@1700000000.1000' }, { lifecycleGeneration: 2 },
    { authorizationEpoch: 'cccccccc-cccc-4ccc-8ccc-cccccccccccc' }]) {
    terminalAPI.openLocalAgentSession = async () => ({ ...valid, ...changed })
    await assert.rejects(store.openLocalSession(session), error => error.code === 'LOCAL_SESSION_IDENTITY_CHANGED')
  }
})

test('scope revocation while focus is pending cancels the native request and ignores its late receipt', async () => {
  globalThis.electronAPI = { platform: 'darwin', openLocalAgentSession: async () => {} }
  const store = useExternalTerminalStore(), session = localSessionFixture('pi-cli')
  terminalAPI.localDiscoverySetup = async () => localSetupFixture()
  terminalAPI.localProcesses = async () => localSnapshotFixture([session])
  await store.refreshLocalSetup(); await store.refreshLocalProcesses()
  let complete
  terminalAPI.openLocalAgentSession = () => new Promise(resolve => { complete = resolve })
  const opening = store.openLocalSession(session)
  const revoked = localSetupFixture()
  revoked.products['pi-cli'].terminalFocus = false
  terminalAPI.localDiscoverySetup = async () => revoked
  await store.refreshLocalSetup()
  complete({ status: 'focused_existing_terminal' })
  assert.equal(await opening, false)
  assert.equal(store.localSessionOpening, false)
})

test('native IPC rejection prefixes yield only the fixed local-session diagnostic', async () => {
  globalThis.electronAPI = { openLocalAgentSession: async () => {
    throw new Error("Error invoking remote method 'local-discovery:open-session': Error: LOCAL_SESSION_FILE_UNAVAILABLE")
  } }
  await assert.rejects(terminalAPI.openLocalAgentSession({ token: 'fixture', session: {} }), error =>
    error.code === 'LOCAL_SESSION_FILE_UNAVAILABLE' && error.message === 'LOCAL_SESSION_FILE_UNAVAILABLE')
})

test('initial state reports zero online terminals and switches stay off', () => {
  const store = useExternalTerminalStore()
  assert.equal(store.serviceState, 'idle')
  assert.equal(store.onlineCount, 0)
  assert.equal(store.localConnected, false)
  assert.equal(store.claudeConnected, false)
  assert.equal(store.remoteConnected, false)
  assert.equal(store.localMonitorActive, false)
})

test('disabled (503) and unauthorized (401/403) backend states keep switches off and report truthfully', async () => {
  const disabledError = Object.assign(new Error('Terminal observation is disabled'), {
    status: 503,
    code: 'TERMINAL_DISABLED'
  })
  terminalAPI.hosts = async () => { throw disabledError }
  terminalAPI.list = async () => { throw disabledError }

  const store = useExternalTerminalStore()
  await store.refresh()

  assert.equal(store.serviceState, 'disabled')
  assert.equal(store.onlineCount, 0)
  assert.equal(store.localConnected, false)
  assert.equal(store.remoteConnected, false)

  const authError = Object.assign(new Error('Forbidden'), { status: 403, code: 'HTTP_403' })
  terminalAPI.hosts = async () => { throw authError }
  terminalAPI.list = async () => { throw authError }
  await store.refresh()
  assert.equal(store.serviceState, 'unauthorized')
})

test('groups dynamic arbitrary-count targets strictly by Java location (local vs remote) and rejects unsupported faking', async () => {
  terminalAPI.hosts = async () => ({
    hosts: [
      { hostId: 'h-local', name: 'macbook', location: 'local', connectionState: 'connected', hostEpoch: 'ep-L1', registered: true },
      { hostId: 'h-remote', name: 'build-box', location: 'remote', connectionState: 'connected', hostEpoch: 'ep-R1', registered: true }
    ]
  })
  terminalAPI.list = async () => ({
    targets: [
      { targetId: 't-1', hostId: 'h-local', hostName: 'macbook', location: 'local', kind: 'claude_code', name: 'Claude CLI', connectionState: 'disconnected', taskState: 'unsupported', unsupportedReason: 'Plain Claude Code CLI does not expose attach control' },
      { targetId: 't-2', hostId: 'h-local', hostName: 'macbook', location: 'local', kind: 'codex', name: 'Codex #1', connectionState: 'connected', taskState: 'running', hostEpoch: 'ep-L1', instanceId: 'i-2', targetGeneration: 1 },
      { targetId: 't-3', hostId: 'h-local', hostName: 'macbook', location: 'local', kind: 'gemini', name: 'Gemini #1', connectionState: 'connected', taskState: 'idle', hostEpoch: 'ep-L1', instanceId: 'i-3', targetGeneration: 1 },
      { targetId: 't-4', hostId: 'h-local', hostName: 'macbook', location: 'local', kind: 'opencode', name: 'OpenCode #1', connectionState: 'connected', taskState: 'idle', hostEpoch: 'ep-L1', instanceId: 'i-4', targetGeneration: 1 },
      { targetId: 't-5', hostId: 'h-remote', hostName: 'build-box', location: 'remote', kind: 'codex', name: 'Remote Codex', connectionState: 'connected', taskState: 'running', hostEpoch: 'ep-R1', instanceId: 'i-5', targetGeneration: 2 }
    ]
  })

  const store = useExternalTerminalStore()
  await store.refresh()

  assert.equal(store.serviceState, 'ready')
  // Dynamic count: 4 local targets (not hardcoded 3) and 1 remote target strictly by location.
  assert.equal(store.localTargets.length, 4)
  assert.equal(store.remoteTargets.length, 1)
  assert.equal(store.claudeConnected, false)
  assert.match(store.claudeUnsupportedReason, /attach control/i)
  assert.equal(store.localConnected, true)
  assert.equal(store.remoteConnected, true)
  assert.equal(store.onlineCount, 4)
  assert.equal(store.localMonitorActive, true)
  assert.equal(store.localLiveSessionCount, 0)
  assert.equal(store.groupedLocalCli.length, 0)
  assert.equal(store.groupedOnlineCli.reduce((n, group) => n + group.targets.length, 0), 4)
})

test('missing target binding records a fixed error while clearing selection and retaining the cached draft', async () => {
  const store = useExternalTerminalStore()
  const target = { targetId: 'binding-target', hostId: 'remote-host', location: 'remote', kind: 'codex',
    hostEpoch: 'host-epoch', instanceId: 'binding-instance', targetGeneration: 1 }
  store.targets = [target]
  terminalAPI.detail = async () => assert.fail('Unbound targets must not read detail')
  terminalAPI.events = async () => assert.fail('Unbound targets must not read events')
  for (const field of ['targetId', 'instanceId', 'hostEpoch', 'targetGeneration']) {
    assert.equal(store.selectTarget(target), target.targetId)
    const cached = store.pane
    cached.draft = 'preserved unsent draft'
    assert.equal(await store.loadTargetEvents({ ...target, [field]: null }), false)
    assert.equal(store.selectedTargetId, null)
    assert.equal(store.error, 'TERMINAL_TARGET_BINDING_REQUIRED')
    assert.equal(cached.draft, 'preserved unsent draft')
  }
  terminalAPI.detail = async () => target
  terminalAPI.events = async () => ({ targetId: target.targetId, hostEpoch: target.hostEpoch,
    instanceId: target.instanceId, targetGeneration: target.targetGeneration,
    cursor: 0, firstCursor: 0, gap: false, hasMore: false, nextCursor: '', events: [] })
  terminalAPI.receipts = async () => ({ receipts: [] })
  assert.equal(await store.loadTargetEvents(target), true)
  assert.equal(store.error, '')
  assert.equal(store.pane.draft, 'preserved unsent draft')
})

test('switching targets clears prior events immediately and guards against late responses, targetGeneration bumps, and account switches', async () => {
  const targetA = { targetId: 't-a', hostId: 'h-remote', location: 'remote', kind: 'codex', name: 'Target A', connectionState: 'connected', taskState: 'running', hostEpoch: 'ep-1', instanceId: 'inst-a', targetGeneration: 1 }
  const targetB = { targetId: 't-b', hostId: 'h-remote', location: 'remote', kind: 'codex', name: 'Target B', connectionState: 'connected', taskState: 'running', hostEpoch: 'ep-1', instanceId: 'inst-b', targetGeneration: 4 }
  let reportedB = targetB

  terminalAPI.hosts = async () => ({
    hosts: [{ hostId: 'h-remote', location: 'remote', connectionState: 'connected', hostEpoch: 'ep-1', registered: true }]
  })
  terminalAPI.list = async () => ({ targets: [targetA, targetB] })
  terminalAPI.detail = async targetId => targetId === targetA.targetId ? targetA : reportedB
  terminalAPI.receipts = async () => ({ receipts: [] })

  const pendingA = Promise.withResolvers()
  terminalAPI.events = async (targetId, _hostEpoch, _instanceId, targetGeneration) => {
    if (targetId === 't-a') return pendingA.promise
    assert.equal(targetId, 't-b')
    assert.equal(targetGeneration, reportedB.targetGeneration)
    if (targetGeneration === 5) return {
      targetId: 't-b', hostEpoch: 'ep-1', instanceId: 'inst-b', targetGeneration: 5,
      cursor: 0, firstCursor: 0, gap: false, hasMore: false, nextCursor: '', events: []
    }
    return {
      targetId: 't-b', hostEpoch: 'ep-1', instanceId: 'inst-b', targetGeneration: 4,
      cursor: 20, firstCursor: 20,
      gap: false, hasMore: false, nextCursor: 'cur-b',
      events: [{ cursor: 20, sequence: 20, instanceId: 'inst-b', type: 'output', text: 'from B' }]
    }
  }

  const store = useExternalTerminalStore()
  await store.refresh()

  const loadA = store.loadTargetEvents(targetA)
  await nextTick()
  // Switch to B while A is still in flight; old content must clear and late A result must be ignored.
  const okB = await store.loadTargetEvents(targetB)
  assert.equal(okB, true)
  assert.equal(store.selectedTargetId, 't-b')
  assert.deepEqual(store.targetEvents.map(e => e.text), ['from B'])

  pendingA.resolve({
    targetId: 't-a', hostEpoch: 'ep-1', instanceId: 'inst-a', targetGeneration: 1,
    cursor: 1, firstCursor: 1,
    gap: true, hasMore: false,
    events: [{ cursor: 1, sequence: 1, instanceId: 'inst-a', type: 'output', text: 'stale from A' }]
  })
  const okA = await loadA
  assert.equal(okA, false)
  assert.equal(store.selectedTargetId, 't-b')
  assert.deepEqual(store.targetEvents.map(e => e.text), ['from B'])

  // If refresh reports a newer targetGeneration for t-b, stale events must be purged.
  reportedB = { ...targetB, targetGeneration: 5 }
  terminalAPI.list = async () => ({ targets: [reportedB] })
  await store.refresh()
  assert.equal(store.targetEvents.length, 0)
  assert.equal(store.eventsCursor, '')

  // Account switch clears all hosts, targets, selection, and events synchronously.
  const user = useUserStore()
  user.currentUser = { id: 99, nickname: 'Other User' }
  await nextTick()
  assert.equal(store.targets.length, 0)
  assert.equal(store.hosts.length, 0)
  assert.equal(store.selectedTargetId, null)
  assert.equal(store.targetEvents.length, 0)
  assert.equal(store.serviceState, 'idle')
})
