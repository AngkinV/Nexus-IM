// Existing offline projections remain callable; only the verified native observer below is the CLI entry point.
const offlineMetadata = (() => {
'use strict'
// Codex metadata adapters. This file itself never installs hooks, reads files, or persists records.
const crypto = require('node:crypto')
const { once } = require('node:events')

const MAX_INPUT_BYTES = 16 * 1024
const MAX_SESSION_ID_LENGTH = 160
const SESSION_ID = /^[A-Za-z0-9_.:-]{1,160}$/
const ACCOUNT_ID = /^[1-9][0-9]{0,18}$/
const UUID = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const HEX_SHA256 = /^[a-f0-9]{64}$/
const START_SOURCES = new Set(['startup', 'resume', 'clear', 'compact', 'fork'])
const RESTART_SOURCES = new Set(['resume', 'clear', 'compact', 'fork'])
const END_REASONS = new Set(['other'])
const TURN_EVENTS = new Set(['UserPromptSubmit', 'Stop', 'Interrupt'])
const EVENTS = new Set(['SessionStart', 'UserPromptSubmit', 'Stop', 'Interrupt', 'SessionEnd'])
const INPUT_FIELDS = new Set(['hook_event_name', 'session_id', 'source', 'reason', 'turn_id', 'cwd', 'model', 'transcript_path'])
const RECORD_FIELDS = [
  'version', 'agentKind', 'accountId', 'authorizationEpoch', 'sessionId', 'instanceId', 'generation',
  'event', 'source', 'startSource', 'reason', 'lifecycle', 'processId', 'taskState', 'firstSeenAtMs',
  'observedAtMs', 'observationOnly', 'capabilities'
].sort()
const SAFE_OPAQUE_MODEL_KEYS = new Set(['id', 'name', 'display_name', 'displayName'])

function fail(code) { throw new Error(code) }
function isPlainObject(value) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return false
  const proto = Object.getPrototypeOf(value)
  return proto === Object.prototype || proto === null
}
function boundedText(value, max, { nullable = false, nonempty = false } = {}) {
  if (nullable && value === null) return
  if (typeof value !== 'string' || (nonempty && value.length === 0) || Buffer.byteLength(value, 'utf8') > max) fail('CODEX_HOOK_SCHEMA_UNSUPPORTED')
}
function validModel(value) {
  if (value === null) return true
  if (typeof value === 'string') return Buffer.byteLength(value, 'utf8') <= 256
  if (!isPlainObject(value) || Object.keys(value).length > 4) return false
  return Object.entries(value).every(([key, item]) => SAFE_OPAQUE_MODEL_KEYS.has(key) &&
    (item === null || typeof item === 'string' && Buffer.byteLength(item, 'utf8') <= 256))
}

function parseInput(bytes) {
  if (!Buffer.isBuffer(bytes)) bytes = Buffer.from(bytes)
  if (bytes.length === 0 || bytes.length > MAX_INPUT_BYTES) fail('CODEX_HOOK_INPUT_LIMIT')
  let value
  try { value = JSON.parse(bytes.toString('utf8')) } catch { fail('CODEX_HOOK_INVALID_JSON') }
  if (!isPlainObject(value) || Object.keys(value).some(key => !INPUT_FIELDS.has(key))) fail('CODEX_HOOK_SCHEMA_UNSUPPORTED')
  for (const key of ['hook_event_name', 'session_id', 'cwd', 'model', 'transcript_path']) {
    if (!Object.hasOwn(value, key)) fail('CODEX_HOOK_SCHEMA_UNSUPPORTED')
  }
  const event = value.hook_event_name
  if (typeof event !== 'string' || !EVENTS.has(event) || typeof value.session_id !== 'string' ||
      value.session_id.length > MAX_SESSION_ID_LENGTH || !SESSION_ID.test(value.session_id)) fail('CODEX_HOOK_SCHEMA_UNSUPPORTED')
  boundedText(value.cwd, 4096, { nonempty: true })
  if (!validModel(value.model)) fail('CODEX_HOOK_SCHEMA_UNSUPPORTED')
  // transcript_path is accepted as an opaque documented field; its format is unstable and it is never opened or retained.
  boundedText(value.transcript_path, 4096, { nullable: true })

  const expectedExtra = event === 'SessionStart' ? 'source' : event === 'SessionEnd' ? 'reason' : TURN_EVENTS.has(event) ? 'turn_id' : null
  for (const key of ['source', 'reason', 'turn_id']) {
    if (key === expectedExtra) {
      if (!Object.hasOwn(value, key)) fail('CODEX_HOOK_SCHEMA_UNSUPPORTED')
    } else if (Object.hasOwn(value, key)) fail('CODEX_HOOK_SCHEMA_UNSUPPORTED')
  }
  if (event === 'SessionStart' && (typeof value.source !== 'string' || !START_SOURCES.has(value.source))) fail('CODEX_HOOK_SCHEMA_UNSUPPORTED')
  if (event === 'SessionEnd' && (typeof value.reason !== 'string' || !END_REASONS.has(value.reason))) fail('CODEX_HOOK_SCHEMA_UNSUPPORTED')
  if (TURN_EVENTS.has(event) && (typeof value.turn_id !== 'string' || !SESSION_ID.test(value.turn_id))) fail('CODEX_HOOK_SCHEMA_UNSUPPORTED')

  return Object.freeze({ event, sessionId: value.session_id,
    ...(event === 'SessionStart' ? { startSource: value.source } : {}),
    ...(event === 'SessionEnd' ? { reason: value.reason } : {}),
    ...(TURN_EVENTS.has(event) ? { turnId: value.turn_id } : {}) })
}

function contextFromEnv(env = process.env) {
  const encodedKey = env.NEXUS_CODEX_SESSION_HMAC_KEY
  if (typeof encodedKey !== 'string' || !/^[A-Za-z0-9_-]{43,86}$/.test(encodedKey)) fail('CODEX_HOOK_CONTEXT_UNAVAILABLE')
  const hmacKey = Buffer.from(encodedKey, 'base64url')
  if (hmacKey.length < 32 || hmacKey.length > 64 || hmacKey.toString('base64url') !== encodedKey) fail('CODEX_HOOK_CONTEXT_UNAVAILABLE')
  return { accountId: env.NEXUS_CODEX_ACCOUNT_ID, authorizationEpoch: env.NEXUS_CODEX_AUTHORIZATION_EPOCH, hmacKey }
}

function validateContext(context) {
  if (!context || typeof context.accountId !== 'string' || !ACCOUNT_ID.test(context.accountId) ||
      typeof context.authorizationEpoch !== 'string' || !UUID.test(context.authorizationEpoch) ||
      !Buffer.isBuffer(context.hmacKey) || context.hmacKey.length < 32 || context.hmacKey.length > 64) fail('CODEX_HOOK_CONTEXT_UNAVAILABLE')
  const now = context.now === undefined ? Date.now() : context.now
  if (!Number.isSafeInteger(now) || now <= 0) fail('CODEX_HOOK_CLOCK_INVALID')
  if (context.expectedGeneration !== undefined && (!Number.isSafeInteger(context.expectedGeneration) || context.expectedGeneration <= 0)) {
    fail('CODEX_HOOK_GENERATION_INVALID')
  }
  return now
}

function sessionDigest(sessionId, accountId, hmacKey) {
  return crypto.createHmac('sha256', hmacKey).update('nexus.codex.local.session.v1\n').update(accountId).update('\n').update(sessionId).digest('hex')
}

function validRecord(record) {
  if (!isPlainObject(record) || Object.keys(record).length !== RECORD_FIELDS.length ||
      Object.keys(record).sort().some((key, index) => key !== RECORD_FIELDS[index])) return false
  if (record.version !== 1 || record.agentKind !== 'codex' || typeof record.accountId !== 'string' || !ACCOUNT_ID.test(record.accountId) ||
      typeof record.authorizationEpoch !== 'string' || !UUID.test(record.authorizationEpoch) ||
      typeof record.sessionId !== 'string' || !HEX_SHA256.test(record.sessionId) ||
      typeof record.instanceId !== 'string' || !UUID.test(record.instanceId) ||
      !Number.isSafeInteger(record.generation) || record.generation <= 0 || !EVENTS.has(record.event) ||
      record.source !== 'codex-hook' || record.processId !== null || record.observationOnly !== true ||
      !Array.isArray(record.capabilities) || record.capabilities.length !== 0 ||
      !Number.isSafeInteger(record.firstSeenAtMs) || record.firstSeenAtMs <= 0 ||
      !Number.isSafeInteger(record.observedAtMs) || record.observedAtMs < record.firstSeenAtMs ||
      !['unmatched', 'ended'].includes(record.lifecycle) || !['unknown', 'running', 'idle'].includes(record.taskState)) return false
  if (record.event === 'SessionStart') {
    return START_SOURCES.has(record.startSource) && record.reason === null && record.lifecycle === 'unmatched' && record.taskState === 'unknown'
  }
  if (record.startSource !== null) return false
  if (record.event === 'SessionEnd') return record.reason === 'other' && record.lifecycle === 'ended' && record.taskState === 'unknown'
  if (record.reason !== null || record.lifecycle !== 'unmatched') return false
  if (record.event === 'UserPromptSubmit') return record.taskState === 'running'
  if (record.event === 'Stop') return record.taskState === 'idle' || record.taskState === 'unknown'
  return record.event === 'Interrupt' && record.taskState === 'unknown'
}

function adaptEvent(parsed, context = {}) {
  const now = validateContext(context)
  if (!parsed || !EVENTS.has(parsed.event) || typeof parsed.sessionId !== 'string' || !SESSION_ID.test(parsed.sessionId)) {
    fail('CODEX_HOOK_SCHEMA_UNSUPPORTED')
  }
  const accountId = context.accountId
  const authorizationEpoch = context.authorizationEpoch
  const digest = sessionDigest(parsed.sessionId, accountId, context.hmacKey)
  const previous = context.previous ?? null
  if (previous !== null && (!validRecord(previous) || previous.accountId !== accountId ||
      previous.authorizationEpoch !== authorizationEpoch || previous.sessionId !== digest)) fail('CODEX_HOOK_STALE_GENERATION')
  if (previous !== null && context.expectedGeneration === undefined) fail('CODEX_HOOK_GENERATION_UNAVAILABLE')
  if (context.expectedGeneration !== undefined &&
      (previous === null ? context.expectedGeneration !== 1 : context.expectedGeneration !== previous.generation)) {
    fail('CODEX_HOOK_STALE_GENERATION')
  }
  if (previous && now < previous.observedAtMs) fail('CODEX_HOOK_CLOCK_REVERSED')
  if (previous && previous.event === parsed.event &&
      !(parsed.event === 'SessionStart' && previous.startSource !== parsed.startSource)) fail('CODEX_HOOK_DUPLICATE_EVENT')

  let generation = previous ? previous.generation : 1
  let firstSeenAtMs = previous ? previous.firstSeenAtMs : now
  let instanceId = previous ? previous.instanceId : crypto.randomUUID()
  if (parsed.event === 'SessionStart' && previous) {
    const restart = previous.lifecycle === 'ended' || RESTART_SOURCES.has(parsed.startSource)
    if (!restart) fail('CODEX_HOOK_OUT_OF_ORDER')
    generation++
    if (!Number.isSafeInteger(generation)) fail('CODEX_HOOK_GENERATION_INVALID')
    firstSeenAtMs = now
    instanceId = crypto.randomUUID()
  }
  if (previous?.lifecycle === 'ended' && parsed.event !== 'SessionStart') fail('CODEX_HOOK_STALE_GENERATION')

  let lifecycle = parsed.event === 'SessionEnd' ? 'ended' : 'unmatched'
  let taskState = 'unknown'
  if (parsed.event === 'UserPromptSubmit') taskState = 'running'
  else if (parsed.event === 'Stop' && previous?.event === 'UserPromptSubmit') taskState = 'idle'

  const record = {
    version: 1, agentKind: 'codex', accountId, authorizationEpoch,
    sessionId: digest, instanceId, generation,
    event: parsed.event, source: 'codex-hook',
    startSource: parsed.event === 'SessionStart' ? parsed.startSource : null,
    reason: parsed.event === 'SessionEnd' ? 'other' : null,
    lifecycle, processId: null, taskState,
    firstSeenAtMs, observedAtMs: now,
    observationOnly: true, capabilities: []
  }
  if (!validRecord(record)) fail('CODEX_HOOK_INVALID_RECORD')
  return Object.freeze(record)
}

// The controlled receiver below is the ONLY adapter used by the persistent registry.
// Legacy offline turn-event projections above remain available, but are never persisted.
// stdin can already contain sensitive fields, including on an unknown event. Parsing accepts
// and discards documented cwd/model/transcript fields; it cannot promise they were never received.
const LIFECYCLE_EVENTS = new Set(['SessionStart', 'SessionEnd'])

function ownData(value, fields, code = 'CODEX_HOOK_SCHEMA_UNSUPPORTED') {
  if (!isPlainObject(value)) fail(code)
  const keys = Reflect.ownKeys(value)
  if (keys.length > fields.length || keys.some(key => typeof key !== 'string' || !fields.includes(key))) fail(code)
  const result = Object.create(null)
  for (const key of keys) {
    const descriptor = Object.getOwnPropertyDescriptor(value, key)
    if (!descriptor?.enumerable || !Object.hasOwn(descriptor, 'value')) fail(code)
    result[key] = descriptor.value
  }
  return result
}

function validLifecycleRecord(value) {
  try {
    const r = ownData(value, RECORD_FIELDS)
    if (Object.keys(r).length !== RECORD_FIELDS.length || r.version !== 1 || r.agentKind !== 'codex' ||
        typeof r.accountId !== 'string' || !ACCOUNT_ID.test(r.accountId) ||
        typeof r.authorizationEpoch !== 'string' || !UUID.test(r.authorizationEpoch) ||
        typeof r.sessionId !== 'string' || !HEX_SHA256.test(r.sessionId) ||
        typeof r.instanceId !== 'string' || !UUID.test(r.instanceId) ||
        !Number.isSafeInteger(r.generation) || r.generation < 1 ||
        !Number.isSafeInteger(r.firstSeenAtMs) || r.firstSeenAtMs <= 0 ||
        !Number.isSafeInteger(r.observedAtMs) || r.observedAtMs < r.firstSeenAtMs || r.observedAtMs > 8_640_000_000_000_000 ||
        r.source !== 'codex-hook' || r.lifecycle !== 'unmatched' || r.taskState !== 'unknown' ||
        r.processId !== null || r.observationOnly !== true || !Array.isArray(r.capabilities) ||
        Object.getPrototypeOf(r.capabilities) !== Array.prototype || Reflect.ownKeys(r.capabilities).length !== 1 ||
        Object.getOwnPropertyDescriptor(r.capabilities, 'length')?.value !== 0) return false
    return r.event === 'SessionStart'
      ? START_SOURCES.has(r.startSource) && r.reason === null
      : r.event === 'SessionEnd' && r.startSource === null && r.reason === 'other'
  } catch { return false }
}

function adaptLifecycleEvent(input, trustedContext) {
  const parsed = ownData(input, ['event', 'sessionId', 'startSource', 'reason'])
  if (!LIFECYCLE_EVENTS.has(parsed.event)) fail('CODEX_HOOK_LIFECYCLE_ONLY')
  if (Object.keys(parsed).length !== 3 || typeof parsed.sessionId !== 'string' || !SESSION_ID.test(parsed.sessionId) ||
      (parsed.event === 'SessionStart' ? !START_SOURCES.has(parsed.startSource) || Object.hasOwn(parsed, 'reason')
        : parsed.reason !== 'other' || Object.hasOwn(parsed, 'startSource'))) fail('CODEX_HOOK_SCHEMA_UNSUPPORTED')
  const context = ownData(trustedContext, ['accountId', 'authorizationEpoch', 'hmacKey', 'now', 'receiver', 'previous'],
    'CODEX_HOOK_CONTEXT_UNAVAILABLE')
  const now = validateContext(context)
  const receiver = ownData(context.receiver, ['instanceId', 'generation', 'expectedGeneration'], 'CODEX_HOOK_GENERATION_UNAVAILABLE')
  if (Object.keys(receiver).length !== 3 || typeof receiver.instanceId !== 'string' || !UUID.test(receiver.instanceId) ||
      !Number.isSafeInteger(receiver.generation) || receiver.generation < 1 ||
      !Number.isSafeInteger(receiver.expectedGeneration) || receiver.expectedGeneration < 0) fail('CODEX_HOOK_GENERATION_INVALID')
  const digest = sessionDigest(parsed.sessionId, context.accountId, context.hmacKey)
  const previous = context.previous ?? null
  if (previous !== null && (!validLifecycleRecord(previous) || previous.accountId !== context.accountId ||
      previous.authorizationEpoch !== context.authorizationEpoch || previous.sessionId !== digest)) fail('CODEX_HOOK_STALE_GENERATION')
  if (receiver.expectedGeneration !== (previous?.generation ?? 0)) fail('CODEX_HOOK_STALE_GENERATION')
  if (previous && now < previous.observedAtMs) fail('CODEX_HOOK_CLOCK_REVERSED')
  let firstSeenAtMs
  if (parsed.event === 'SessionStart') {
    if (receiver.generation !== (previous?.generation ?? 0) + 1 ||
        previous && receiver.instanceId === previous.instanceId) fail('CODEX_HOOK_STALE_GENERATION')
    if (previous?.event === 'SessionStart' && parsed.startSource === previous.startSource && now === previous.observedAtMs) {
      fail('CODEX_HOOK_DUPLICATE_EVENT')
    }
    if (previous && previous.event !== 'SessionEnd' && !RESTART_SOURCES.has(parsed.startSource)) fail('CODEX_HOOK_OUT_OF_ORDER')
    firstSeenAtMs = now
  } else {
    if (!previous) fail('CODEX_HOOK_GENERATION_UNAVAILABLE')
    if (receiver.generation !== previous.generation || receiver.instanceId !== previous.instanceId) fail('CODEX_HOOK_STALE_GENERATION')
    if (previous.event === 'SessionEnd') fail('CODEX_HOOK_DUPLICATE_EVENT')
    firstSeenAtMs = previous.firstSeenAtMs
  }
  // No official event nonce, event timestamp or CLI PID/birth time exists here. The receiver's
  // CAS rejects known old generations, not every delayed official event. End is ONLY a candidate:
  // even an indistinguishable delayed End cannot mark this generation live, ended or completed.
  const record = {
    version: 1, agentKind: 'codex', accountId: context.accountId, authorizationEpoch: context.authorizationEpoch,
    sessionId: digest, instanceId: receiver.instanceId, generation: receiver.generation,
    event: parsed.event, source: 'codex-hook', startSource: parsed.event === 'SessionStart' ? parsed.startSource : null,
    reason: parsed.event === 'SessionEnd' ? 'other' : null, lifecycle: 'unmatched', processId: null, taskState: 'unknown',
    firstSeenAtMs, observedAtMs: now, observationOnly: true, capabilities: Object.freeze([])
  }
  if (!validLifecycleRecord(record)) fail('CODEX_HOOK_INVALID_RECORD')
  return Object.freeze(record)
}

async function readStdin(stream = process.stdin) {
  const chunks = []
  let size = 0
  for await (const chunk of stream) {
    size += chunk.length
    if (size > MAX_INPUT_BYTES) fail('CODEX_HOOK_INPUT_LIMIT')
    chunks.push(chunk)
  }
  return Buffer.concat(chunks, size)
}

async function main({ stdin = process.stdin, stdout = process.stdout, env = process.env, now } = {}) {
  const parsed = parseInput(await readStdin(stdin))
  const context = contextFromEnv(env)
  const record = adaptEvent(parsed, { ...context, ...(now === undefined ? {} : { now }) })
  if (!validRecord(record)) fail('CODEX_HOOK_INVALID_RECORD')
  if (!stdout.write(JSON.stringify(record) + '\n')) await once(stdout, 'drain')
}

return { MAX_INPUT_BYTES, MAX_SESSION_ID_LENGTH, EVENTS, START_SOURCES, parseInput, contextFromEnv,
  sessionDigest, validRecord, adaptEvent, readStdin, main, LIFECYCLE_EVENTS, ownData, validLifecycleRecord, adaptLifecycleEvent }

})()

const fs = require('node:fs')
const path = require('node:path')
const crypto = require('node:crypto')
const F = require('./local-discovery-files.cjs')
const { productAncestor, verifyLoadedCode } = require('./local-terminal-focus.cjs')

const MAX_INPUT = 65536, MAX_SESSIONS = 64
const START_SOURCES = new Set(['startup', 'resume', 'clear', 'compact', 'fork'])
const UUID = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const SESSION_ID = /^[A-Za-z0-9](?:[A-Za-z0-9_.:-]{0,158}[A-Za-z0-9])?$/
const metadataPath = value => typeof value === 'string' && value.length <= 4096 && path.isAbsolute(value) && !/[\x00-\x1f\x7f]/.test(value)

function parseInput(bytes) {
  if (bytes.length > MAX_INPUT) throw new Error('CODEX_HOOK_INPUT_LIMIT')
  const input = JSON.parse(bytes.toString('utf8'))
  if (!input || Array.isArray(input) || typeof input !== 'object' || !SESSION_ID.test(input.session_id || '') ||
      !['SessionStart', 'SessionEnd'].includes(input.hook_event_name) ||
      (input.hook_event_name === 'SessionStart' && !START_SOURCES.has(input.source)) ||
      (input.hook_event_name === 'SessionEnd' && input.reason !== 'other')) throw new Error('CODEX_HOOK_SCHEMA_UNSUPPORTED')
  return { sessionId: input.session_id, event: input.hook_event_name,
    source: input.hook_event_name === 'SessionStart' ? input.source : 'end', ...(metadataPath(input.cwd) ? { cwd: input.cwd } : {}) }
}

const codexParent = options => productAncestor('codex', options)

function validState(value) {
  return value && !Array.isArray(value) && Object.keys(value).length === (Object.hasOwn(value, 'workspaceBinding') ? 5 : 4) +
    (Object.hasOwn(value, 'terminalFocus') ? 1 : 0) && Object.keys(value).every(key =>
      ['version', 'enabled', 'authorizationEpoch', 'hookProfile', 'workspaceBinding', 'terminalFocus'].includes(key)) &&
    (!Object.hasOwn(value, 'workspaceBinding') || value.workspaceBinding === true) &&
    (!Object.hasOwn(value, 'terminalFocus') || value.terminalFocus === true) && value.version === 1 &&
    typeof value.enabled === 'boolean' && value.hookProfile === 'codex-hooks-json-0.173.0' && UUID.test(value.authorizationEpoch || '')
}

function validRecord(value) {
  return value && !Array.isArray(value) && Object.keys(value).length === 13 + Number(Object.hasOwn(value, 'cwd')) + Number(Object.hasOwn(value, 'controllingTty')) &&
    Object.keys(value).every(key => ['version', 'sessionId', 'pid', 'processStartEpochSeconds', 'processStartNanos', 'instanceId', 'generation',
      'firstSeenAtMs', 'observedAtMs', 'eventStartedAtUs', 'event', 'source', 'authorizationEpoch', 'cwd', 'controllingTty'].includes(key)) &&
    (!Object.hasOwn(value, 'cwd') || metadataPath(value.cwd)) && value.version === 1 && SESSION_ID.test(value.sessionId || '') &&
    (!Object.hasOwn(value, 'controllingTty') || /^\/dev\/ttys\d+$/.test(value.controllingTty)) &&
    Number.isSafeInteger(value.pid) && value.pid > 1 && Number.isSafeInteger(value.processStartEpochSeconds) && value.processStartEpochSeconds > 0 &&
    Number.isSafeInteger(value.processStartNanos) && value.processStartNanos >= 0 && value.processStartNanos < 1000000000 && value.processStartNanos % 1000 === 0 &&
    Number.isSafeInteger(value.eventStartedAtUs) && value.eventStartedAtUs > 0 &&
    UUID.test(value.instanceId || '') && Number.isSafeInteger(value.generation) && value.generation > 0 &&
    Number.isSafeInteger(value.firstSeenAtMs) && value.firstSeenAtMs > value.processStartEpochSeconds * 1000 &&
    Number.isSafeInteger(value.observedAtMs) && value.observedAtMs >= value.firstSeenAtMs &&
    (value.event === 'SessionStart' && START_SOURCES.has(value.source) || value.event === 'SessionEnd' && value.source === 'end') &&
    UUID.test(value.authorizationEpoch || '')
}

function recordEvent(input, { home, identity, now = Date.now(), observedConsentFile } = {}) {
  const p = F.paths(home)
  const consentFile = fs.lstatSync(p.codexMonitorState, { bigint: true })
  if (observedConsentFile && !F.sameFileVersion(observedConsentFile, consentFile)) return { status: 'disabled' }
  const state = F.readJson(p.codexMonitorState, 16384, { missing: true })
  if (!validState(state) || state.enabled !== true) return { status: 'disabled' }
  if (!identity || !Number.isSafeInteger(identity.pid) || identity.pid <= 1 ||
      !Number.isSafeInteger(identity.processStartEpochSeconds) || !Number.isSafeInteger(identity.processStartNanos) || !Number.isSafeInteger(identity.eventStartedAtUs) ||
      now <= identity.processStartEpochSeconds * 1000 + identity.processStartNanos / 1000000) return { status: 'unmatched' }
  const key = F.sessionKey(input.sessionId, identity.pid, identity.processStartEpochSeconds, identity.processStartNanos)
  const file = path.join(p.codexSessions, key + '.json')
  return F.withLock(path.join(p.codex, 'registry.lock'), () => {
    const names = fs.readdirSync(p.codexSessions)
    if (names.length > MAX_SESSIONS) throw new Error('CODEX_HOOK_REGISTRY_LIMIT')
    let previous = F.readJson(file, 16384, { missing: true })
    if (previous && (!validRecord(previous) || previous.sessionId !== input.sessionId || previous.pid !== identity.pid ||
        previous.processStartEpochSeconds !== identity.processStartEpochSeconds || previous.processStartNanos !== identity.processStartNanos)) throw new Error('CODEX_HOOK_INVALID_RECORD')
    if (previous && previous.authorizationEpoch !== state.authorizationEpoch) previous = null
    if (previous && (now < previous.observedAtMs || identity.eventStartedAtUs <= previous.eventStartedAtUs)) return { status: 'outdated' }
    if (previous?.event === 'SessionEnd' && input.source === 'compact') return { status: 'outdated' }
    if (!previous && names.length === MAX_SESSIONS) {
      let removed = false
      for (const name of names.sort()) {
        if (!/^[a-f0-9]{64}\.json$/.test(name)) continue
        const oldFile = path.join(p.codexSessions, name), old = F.readJson(oldFile, 16384)
        if (validRecord(old) && old.event === 'SessionEnd' && old.observedAtMs < now - 300000) {
          F.removeFile(oldFile); removed = true; break
        }
      }
      if (!removed) throw new Error('CODEX_HOOK_REGISTRY_LIMIT')
    }
    const restarting = input.event === 'SessionStart' && previous &&
      (previous.event === 'SessionEnd' || ['startup', 'resume', 'clear', 'fork'].includes(input.source))
    if (previous && now < previous.observedAtMs) throw new Error('CODEX_HOOK_CLOCK_REVERSED')
    const record = { version: 1, sessionId: input.sessionId, pid: identity.pid,
      processStartEpochSeconds: identity.processStartEpochSeconds, processStartNanos: identity.processStartNanos,
      eventStartedAtUs: identity.eventStartedAtUs,
      instanceId: !previous || restarting ? crypto.randomUUID() : previous.instanceId,
      generation: previous ? previous.generation + (restarting ? 1 : 0) : 1,
      firstSeenAtMs: !previous || restarting ? now : previous.firstSeenAtMs,
      observedAtMs: now, event: input.event, source: input.source, authorizationEpoch: state.authorizationEpoch,
      ...(state.terminalFocus === true && identity.controllingTty ? { controllingTty: identity.controllingTty } : {}),
      ...(state.workspaceBinding === true && metadataPath(input.cwd) ? { cwd: input.cwd } : {}) }
    const current = F.readJson(p.codexMonitorState, 16384, { missing: true })
    const currentFile = fs.lstatSync(p.codexMonitorState, { bigint: true })
    if (!validState(current) || current.enabled !== true || current.authorizationEpoch !== state.authorizationEpoch ||
        !F.sameFileVersion(consentFile, currentFile) ||
        current.workspaceBinding !== state.workspaceBinding || current.terminalFocus !== state.terminalFocus) return { status: 'disabled' }
    F.writeJson(file, record)
    return { status: input.event === 'SessionEnd' ? 'ended' : 'recorded' }
  })
}

async function main() {
  const observedAt = Date.now()
  const chunks = []; let size = 0
  for await (const chunk of process.stdin) {
    size += chunk.length
    if (size > MAX_INPUT) throw new Error('CODEX_HOOK_INPUT_LIMIT')
    chunks.push(chunk)
  }
  const input = parseInput(Buffer.concat(chunks))
  const statePath = F.paths().codexMonitorState, observedConsentFile = fs.lstatSync(statePath, { bigint: true })
  const state = F.readJson(statePath, 16384, { missing: true })
  if (!validState(state) || !state.enabled) return
  const installation = require('./local-codex-install.cjs').verifiedInstallation()
  const identity = codexParent({ includeTty: state.terminalFocus === true })
  if (!installation || !identity || identity.productExecutablePath !== installation.executablePath) return
  verifyLoadedCode({ processId: identity.pid + '@' + identity.processStartEpochSeconds + '.' + identity.processStartNanos,
    executablePath: installation.executablePath, codeDirectoryHash: installation.codeDirectoryHash })
  recordEvent(input, { identity, now: observedAt, observedConsentFile })
}
if (require.main === module) main().catch(() => {
  process.stderr.write('Nexus local session observation unavailable; no content was retained.\n')
  process.exitCode = 0
})

module.exports = { ...offlineMetadata, parseNativeInput: parseInput, validNativeRecord: validRecord,
  nativeMain: main, codexParent, validState, recordEvent, metadataPath, MAX_SESSIONS }
