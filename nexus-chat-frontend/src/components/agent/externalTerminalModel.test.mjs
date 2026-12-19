import assert from 'node:assert/strict'
import test from 'node:test'
import {
  CODEX_PROTOCOL_COMMIT,
  CONTROL_SEMANTICS,
  createTerminalPane,
  mayIssueControl,
  mergeTerminalPage,
  resetTerminalPages
} from './externalTerminalModel.mjs'

const detail = {
  targetId: 'target_1', instanceId: 'instance_1', hostEpoch: 'epoch_1', targetGeneration: 1,
  kind: 'codex', connectionState: 'connected', protocolCommit: CODEX_PROTOCOL_COMMIT,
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
