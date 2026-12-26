import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import {
  CODEX_PROTOCOL_COMMIT,
  CONTROL_SEMANTICS,
  createTerminalPane,
  mayIssueControl,
  mergeTerminalPage,
  resetTerminalPages, localSessionKey, runningLocalSessions, localSessionResumeReason, localSessionOpenMode
} from './externalTerminalModel.mjs'

const detail = {
  targetId: 'target_1', instanceId: 'instance_1', hostEpoch: 'epoch_1', targetGeneration: 1,
  location: 'local', kind: 'codex', connectionState: 'connected', protocolCommit: CODEX_PROTOCOL_COMMIT,
  controlSemantics: CONTROL_SEMANTICS, capabilities: ['send', 'stop'],
  taskState: 'running', activeTurnId: 'turn_1'
}

test('external terminal control gate requires the exact live binding', () => {
  assert.equal(mayIssueControl(detail, 'send'), true)
  assert.equal(mayIssueControl({ ...detail, protocolCommit: 'wrong' }, 'send'), false)
  assert.equal(mayIssueControl({ ...detail, unsupportedReason: 'CODEX_SERVER_REQUEST_UNSUPPORTED' }, 'send'), false)
  assert.equal(mayIssueControl({ ...detail, activeTurnId: null, taskState: 'completed', capabilities: ['reconnect'] }, 'reconnect'), true)
})

test('terminal page reset clears stale history loading and merged pages keep binding', () => {
  const state = createTerminalPane(detail)
  state.historyLoading = true
  resetTerminalPages(state)
  assert.equal(state.historyLoading, false)
  const page = {
    targetId: 'target_1', hostEpoch: 'epoch_1', instanceId: 'instance_1', targetGeneration: 1,
    cursor: 1, nextCursor: 'cursor_1', firstCursor: 1, gap: false, hasMore: false,
    events: [{ cursor: 1, instanceId: 'instance_1', type: 'turn/started', text: '', turnId: 'turn_1' }]
  }
  assert.equal(mergeTerminalPage(state, page, { initial: true }), true)
  assert.equal(state.historyInitialized, true)
  assert.equal(state.events.length, 1)
  assert.equal(mergeTerminalPage(state, { ...page, instanceId: 'other_instance' }, { history: true }), false)
})

const controllable = location => ({
  location,
  kind: 'codex',
  connectionState: 'connected',
  protocolCommit: CODEX_PROTOCOL_COMMIT,
  controlSemantics: CONTROL_SEMANTICS,
  capabilities: ['send'],
  taskState: 'running',
  activeTurnId: 'turn_fixture'
})

const liveSession = overrides => ({
  id: 'a'.repeat(64), agentKind: 'pi-cli', sessionId: 'pi-session', instanceId: '11111111-1111-4111-8111-111111111111',
  lifecycleGeneration: 1, processId: '91@1700000000.0', processAlive: true, lifecycle: 'live',
  source: 'pi-monitor', event: 'agent_start', startSource: 'startup', startedAt: '2026-12-22T00:00:00Z',
  observedAt: '2026-12-22T00:00:01Z', taskState: 'running', observationOnly: true, capabilities: [], cwd: '/work/repo',
  sessionFile: '/sessions/pi-session.jsonl', controllingTty: '/dev/ttys003', ...overrides
})

test('local session identity keeps same-product sessions and lifecycles distinct', () => {
  const first = liveSession()
  const nextInstance = liveSession({ instanceId: '22222222-2222-4222-8222-222222222222', processId: '92@1700000000.0' })
  const nextGeneration = liveSession({ lifecycleGeneration: 2, processId: '93@1700000000.0' })
  assert.notEqual(localSessionKey(first), localSessionKey(nextInstance))
  assert.notEqual(localSessionKey(first), localSessionKey(nextGeneration))
  assert.deepEqual(runningLocalSessions([first, nextInstance, nextGeneration], ['pi-cli']), [first, nextInstance, nextGeneration])
  assert.deepEqual(runningLocalSessions([first], ['codex']), [])
  assert.deepEqual(runningLocalSessions([first, { ...first }], ['pi-cli']), [])
  assert.deepEqual(runningLocalSessions([first, { ...nextInstance, processId: first.processId }], ['pi-cli']), [])
  assert.deepEqual(runningLocalSessions([first, { ...first, lifecycle: 'ended', event: 'session_shutdown' }], ['pi-cli']), [])
  assert.deepEqual(runningLocalSessions([null, first], ['pi-cli']), [first])
  assert.deepEqual(runningLocalSessions([liveSession({ lifecycle: 'ended' }), liveSession({ processAlive: false })], ['pi-cli']), [])
  assert.deepEqual(runningLocalSessions([liveSession({ source: 'remote-connector' }),
    liveSession({ event: 'session_shutdown' }), liveSession({ agentKind: 'codex', source: undefined })], ['pi-cli', 'codex']), [])
  assert.deepEqual(runningLocalSessions([{ targetId: 'remote-target', kind: 'codex', location: 'local' }], ['codex']), [])
  assert.equal(localSessionOpenMode(liveSession()), 'focus_existing_terminal')
  assert.equal(localSessionOpenMode(liveSession({ agentKind: 'claude-code' })), 'focus_existing_terminal')
  assert.equal(localSessionOpenMode(liveSession({ agentKind: 'codex' })), 'focus_existing_terminal')
})

test('opening a local session requires current epoch and explicit workspace binding', () => {
  const session = liveSession()
  const setup = { status: 'ready', nativeHelperStatus: 'ready', authorized: true, observationOnly: true, accountId: '7', authorizationEpoch: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
    products: { 'pi-cli': { available: true, installed: true, status: 'installed', workspaceBinding: true, terminalFocus: true } } }
  const options = { setup, accountId: 7, discoveryEpoch: setup.authorizationEpoch, platform: 'darwin', bridgeAvailable: true }
  assert.equal(localSessionResumeReason(session, options), '')
  assert.equal(localSessionResumeReason(session, { ...options, discoveryEpoch: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb' }), 'LOCAL_SESSION_AUTHORIZATION_CHANGED')
  assert.equal(localSessionResumeReason(session, { ...options, setup: { ...setup, products: { 'pi-cli': { ...setup.products['pi-cli'], workspaceBinding: false } } } }), 'LOCAL_SESSION_WORKSPACE_CONSENT_REQUIRED')
  assert.equal(localSessionResumeReason(liveSession({ cwd: null }), options), 'LOCAL_SESSION_WORKSPACE_UNAVAILABLE')
  assert.equal(localSessionResumeReason(liveSession({ sessionFile: null }), options), '')
  assert.equal(localSessionResumeReason(liveSession({ controllingTty: null }), options), 'LOCAL_SESSION_PROCESS_UNVERIFIED')
  assert.equal(localSessionResumeReason(session, { ...options, setup: { ...setup, products: { 'pi-cli': { ...setup.products['pi-cli'], terminalFocus: false } } } }), 'LOCAL_SESSION_TERMINAL_FOCUS_CONSENT_REQUIRED')
  assert.equal(localSessionResumeReason(session, { ...options, accountId: 8 }), 'LOCAL_SESSION_AUTHORIZATION_CHANGED')
})

test('local target metadata never grants remote control capability', () => {
  assert.equal(mayIssueControl({ ...controllable('local'), observationOnly: true }, 'send'), false)
  assert.equal(mayIssueControl(controllable('remote'), 'send'), true)
  assert.equal(mayIssueControl(controllable('local'), 'send'), true)
  assert.equal(mayIssueControl(controllable(undefined), 'send'), false)
})

async function loadTerminalApiWithLocalFixtureBase() {
  const source = await readFile(new URL('../../services/terminalApi.js', import.meta.url), 'utf8')
  const isolated = source.replace(
    "import { API_BASE_URL } from './runtimeConfig'",
    "const API_BASE_URL = 'http://127.0.0.1:8080/api'"
  ).replace("import { agentData } from './agentApi'", "const agentData = value => value?.data?.data ?? value?.data ?? value")
    .replace("import { useUserStore } from '@/stores/user'", "const useUserStore = () => { throw new Error('Fixture must supply a captured token') }")
  assert.notEqual(isolated, source, 'fixture loader must replace the runtime config import')
  return import(`data:text/javascript;base64,${Buffer.from(isolated).toString('base64')}`)
}

test('local process discovery parses raw DTO through native proof bridge and propagates HTTP errors', async () => {
  const { terminalAPI } = await loadTerminalApiWithLocalFixtureBase()
  const originalFetch = globalThis.fetch, originalBridge = globalThis.electronAPI
  const calls = []
  const fixtureToken = ['unit', 'test', 'only'].join('-')
  try {
    globalThis.fetch = async () => { throw new Error('Renderer must never enumerate local metadata over generic HTTP') }
    globalThis.electronAPI = { getLocalAgentProcesses: async token => {
      calls.push(token); return { status: 'disabled', message: 'discovery disabled', processes: [] }
    } }
    assert.deepEqual(await terminalAPI.localProcesses({ token: fixtureToken }), { status: 'disabled', authorizationEpoch: null, processes: [], sessions: [] })
    assert.equal(calls[0], fixtureToken, 'native request uses the captured caller token')

    globalThis.electronAPI.getLocalAgentProcesses = async () => ({
      status: 'ready', message: 'fixture', processes: [
        { id: '91@1700000000.0', agentKind: 'claude-code', status: 'online', taskState: 'running', sessionId: 'hidden', capabilities: ['send'], processAlive: true },
        { id: '92@1700000000.0', agentKind: 'codex', status: 'offline', taskState: 'completed', sessionId: 'hidden', capabilities: ['stop'], processAlive: false }
      ]
    })
    assert.deepEqual(await terminalAPI.localProcesses({ token: fixtureToken }), {
      status: 'ready', authorizationEpoch: null, sessions: [], observationErrors: [], processes: [
        { id: '91@1700000000.0', agentKind: 'claude-code', status: 'online', taskState: 'unknown', sessionId: null, capabilities: [], processAlive: true },
        { id: '92@1700000000.0', agentKind: 'codex', status: 'offline', taskState: 'unknown', sessionId: null, capabilities: [], processAlive: false }
      ]
    })

    globalThis.electronAPI.getLocalAgentProcesses = async () => { throw Object.assign(new Error('Unauthorized'), { status: 401 }) }
    await assert.rejects(terminalAPI.localProcesses({ token: fixtureToken }), error => error.status === 401)
    globalThis.electronAPI.getLocalAgentProcesses = async () => { throw Object.assign(new Error('Unavailable'), { status: 503 }) }
    await assert.rejects(terminalAPI.localProcesses({ token: fixtureToken }), error => error.status === 503)
  } finally {
    globalThis.fetch = originalFetch; globalThis.electronAPI = originalBridge
  }
})
