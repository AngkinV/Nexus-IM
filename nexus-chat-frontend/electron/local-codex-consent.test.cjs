'use strict'
const test = require('node:test')
const assert = require('node:assert/strict')
const { buildCodexConsentDescriptor } = require('./local-codex-consent.cjs')

const EVENTS = ['SessionStart', 'UserPromptSubmit', 'Stop', 'Interrupt', 'SessionEnd']
const INPUT_FIELDS = ['hook_event_name', 'session_id', 'source', 'reason', 'turn_id', 'cwd', 'model', 'transcript_path']
const CONTEXT_FIELDS = ['accountId', 'authorizationEpoch', 'hmacKey', 'previous', 'expectedGeneration']

function assertNonInstallingDescriptor(value, status, selected, consented) {
  assert.equal(value.product, 'codex')
  assert.equal(value.status, status)
  assert.equal(value.selected, selected)
  assert.equal(value.consented, consented)
  assert.equal(value.dryRun, true)
  assert.equal(value.requiresExplicitOptIn, true)
  assert.equal(value.requiresExplicitConsent, true)
  assert.equal(value.requiresCodexHookReviewAndTrust, true)
  assert.equal(value.installable, false)
  assert.equal(value.hookDefinition, null, 'no Codex config schema is inferred')
  assert.equal(value.writesUserConfig, false)
  assert.equal(value.writesUserDirectory, false)
  assert.equal(value.installed, undefined)
  assert.equal(value.observationOnly, true)
  assert.deepEqual(value.capabilities, [])
  assert.equal(value.processId, null)
  assert.equal(value.lifecycle, 'unmatched')
  assert.equal(value.taskState, 'unknown')
  assert.deepEqual(value.events, EVENTS)
  assert.deepEqual(value.inputFields, INPUT_FIELDS)
  assert.deepEqual(value.contextFields, CONTEXT_FIELDS)
  assert.ok(value.blockers.length > 0)
}

test('Codex defaults to not selected and the descriptor cannot install or write user config', () => {
  assertNonInstallingDescriptor(buildCodexConsentDescriptor(), 'not_selected', false, false)
  assertNonInstallingDescriptor(buildCodexConsentDescriptor({ selected: false, consented: false }), 'not_selected', false, false)
})

test('Codex selection and consent combinations stay within dry-run states', () => {
  assertNonInstallingDescriptor(buildCodexConsentDescriptor({ selected: true }), 'consent_required', true, false)
  assertNonInstallingDescriptor(buildCodexConsentDescriptor({ selected: true, consented: false }), 'consent_required', true, false)
  assertNonInstallingDescriptor(buildCodexConsentDescriptor({ selected: true, consented: true }), 'blocked_dry_run_only', true, true)
})

test('descriptor rejects implicit or malformed selection and consent arguments', () => {
  assert.throws(() => buildCodexConsentDescriptor({ consented: true }), /CONSENT_REQUIRES_EXPLICIT_SELECTION/)
  for (const value of [null, [], true, 'codex', { selected: 'codex' }, { selected: 1 },
    { selected: true, consented: 'true' }, { selected: true, install: true }, JSON.parse('{"__proto__":{}}')]) {
    assert.throws(() => buildCodexConsentDescriptor(value), /INVALID_OPT_IN_DESCRIPTOR/)
  }
})

test('dry-run consent never consumes identity, credentials, paths or hook payloads', () => {
  for (const field of ['accountId', 'authorizationEpoch', 'instanceId', 'generation', 'hmacKey', 'previous',
    'expectedGeneration', 'cwd', 'model', 'transcript_path', 'session_id', 'prompt', 'tool_input', 'home', 'command']) {
    const input = { selected: true, consented: true, [field]: 'synthetic-private-value' }
    assert.throws(() => buildCodexConsentDescriptor(input), error => {
      assert.equal(error.message, 'CODEX_INVALID_OPT_IN_DESCRIPTOR')
      return true
    })
  }
  const descriptor = buildCodexConsentDescriptor({ selected: true, consented: true })
  const serialized = JSON.stringify(descriptor)
  assert.equal(serialized.includes('synthetic-private-value'), false)
  assert.equal(descriptor.accountId, undefined)
  assert.equal(descriptor.authorizationEpoch, undefined)
  assert.equal(descriptor.sessionId, undefined)
  assert.equal(descriptor.metadata, undefined, 'descriptor is not a metadata registry or DTO')
  assert.equal(descriptor.command, undefined)
  assert.equal(descriptor.hooks, undefined)
})

test('returned consent and state policy are immutable and cannot enable installation by mutation', () => {
  const descriptor = buildCodexConsentDescriptor({ selected: true, consented: true })
  for (const value of [descriptor, descriptor.capabilities, descriptor.events, descriptor.inputFields,
    descriptor.contextFields, descriptor.blockers]) assert.equal(Object.isFrozen(value), true)
  assert.throws(() => { descriptor.installable = true }, TypeError)
  assert.throws(() => { descriptor.taskState = 'running' }, TypeError)
  assert.throws(() => descriptor.capabilities.push('send'), TypeError)
  assert.throws(() => descriptor.events.push('invented-event'), TypeError)
  assert.throws(() => descriptor.blockers.pop(), TypeError)
  assertNonInstallingDescriptor(buildCodexConsentDescriptor(), 'not_selected', false, false)
})

test('accessor, inherited and symbol options cannot create an implicit opt-in', () => {
  let reads = 0
  const accessor = Object.defineProperty({}, 'selected', { enumerable: true, get() { reads++; return true } })
  assert.throws(() => buildCodexConsentDescriptor(accessor), /INVALID_OPT_IN_DESCRIPTOR/)
  assert.equal(reads, 0)
  const nonEnumerable = Object.defineProperty({}, 'selected', { value: true, enumerable: false })
  assert.throws(() => buildCodexConsentDescriptor(nonEnumerable), /INVALID_OPT_IN_DESCRIPTOR/)
  assert.throws(() => buildCodexConsentDescriptor(Object.create({ selected: true, consented: true })), /INVALID_OPT_IN_DESCRIPTOR/)
  assert.throws(() => buildCodexConsentDescriptor({ [Symbol('selected')]: true }), /INVALID_OPT_IN_DESCRIPTOR/)
  assertNonInstallingDescriptor(buildCodexConsentDescriptor(Object.create(null)), 'not_selected', false, false)
})

test('the consent module exposes planning only and never exports an installer or bypass API', () => {
  assert.deepEqual(Object.keys(require('./local-codex-consent.cjs')), ['buildCodexConsentDescriptor'])
  const descriptor = buildCodexConsentDescriptor({ selected: true, consented: true })
  assert.deepEqual(descriptor.blockers, ['CODEX_PRODUCT_SELECTION_IPC_PENDING', 'CODEX_PRODUCT_CONSENT_PENDING',
    'CODEX_METADATA_WRITER_PENDING', 'CODEX_JAVA_REGISTRY_PENDING', 'CODEX_PARSER_PENDING', 'CODEX_REAL_CLIENT_VALIDATION_PENDING'])
})
