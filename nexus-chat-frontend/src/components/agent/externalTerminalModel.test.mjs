import assert from 'node:assert/strict'
import { test } from 'node:test'
import { CODEX_PROTOCOL_COMMIT, CONTROL_SEMANTICS, mayIssueControl,
  localSessionKey, runningLocalSessions, localSessionResumeReason, localSessionOpenMode } from './externalTerminalModel.mjs'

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
  assert.equal(mayIssueControl(controllable('local'), 'send'), false)
  assert.equal(mayIssueControl(controllable('remote'), 'send'), true)
})
