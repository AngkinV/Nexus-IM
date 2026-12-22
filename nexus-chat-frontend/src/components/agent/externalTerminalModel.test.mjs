import assert from 'node:assert/strict'
import { test } from 'node:test'
import { CODEX_PROTOCOL_COMMIT, CONTROL_SEMANTICS, mayIssueControl } from './externalTerminalModel.mjs'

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

test('local target metadata never grants remote control capability', () => {
  assert.equal(mayIssueControl(controllable('local'), 'send'), false)
  assert.equal(mayIssueControl(controllable('remote'), 'send'), true)
})
