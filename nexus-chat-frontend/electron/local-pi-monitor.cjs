// Read-only Pi CLI lifecycle adapter. Only explicitly consented ctx.cwd is copied as metadata.
// The extension never reads prompts, messages, tool input/output, history, or argv.
'use strict'
const fs = require('node:fs')
const path = require('node:path')
const os = require('node:os')
const crypto = require('node:crypto')
const F = require('./local-discovery-files.cjs')
const { inspectProcess } = require('./local-terminal-focus.cjs')

const MAX_SESSIONS = 64
const START_REASONS = new Set(['startup', 'reload', 'new', 'resume', 'fork'])
const SHUTDOWN_REASONS = new Set(['quit', 'reload', 'new', 'resume', 'fork'])
const OUTCOMES = new Set(['completed', 'aborted', 'error'])
const EVENTS = new Set(['session_start', 'session_shutdown', 'agent_start', 'agent_settled',
  'turn_start', 'turn_end', 'tool_execution_start', 'tool_execution_update', 'tool_execution_end'])
const TASK_STATES = new Set(['idle', 'running', 'aborted', 'ended'])
const SESSION_ID = /^[A-Za-z0-9](?:[A-Za-z0-9_.:-]{0,158}[A-Za-z0-9])?$/
const UUID = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const FIELDS = ['version', 'agentKind', 'sessionId', 'pid', 'processStartEpochSeconds', 'instanceId', 'generation',
  'firstSeenAtMs', 'observedAtMs', 'event', 'startReason', 'reason', 'taskState', 'sequence', 'authorizationEpoch'].sort()

const metadataPath = value => typeof value === 'string' && value.length <= 4096 &&
  path.isAbsolute(value) && !/[\x00-\x1f\x7f]/.test(value)
const sessionKey = (sessionId, pid, start) => F.digest(sessionId + '\n' + pid + '\n' + start)
function runtimeIdentity(runtime = process, { home, includeTty = false, readProcess = inspectProcess } = {}) {
  if (!Number.isSafeInteger(runtime.pid) || runtime.pid <= 1) return null
  const row = readProcess(runtime.pid, { home, includeTty })
  if (row.pid !== runtime.pid || row.uid !== F.UID() || !['node', 'nodejs'].includes(row.executable)) return null
  return { pid: row.pid, processStartEpochSeconds: row.startEpochSeconds, processStartNanos: row.startNanos,
    ...(row.tty ? { controllingTty: row.tty } : {}) }
}
function validState(value) {
  return value && !Array.isArray(value) && Object.keys(value).length === 3 + Number(Object.hasOwn(value, 'workspaceBinding')) + Number(Object.hasOwn(value, 'terminalFocus')) &&
    Object.keys(value).every(key => ['version', 'enabled', 'authorizationEpoch', 'workspaceBinding', 'terminalFocus'].includes(key)) &&
    (!Object.hasOwn(value, 'workspaceBinding') || value.workspaceBinding === true) &&
    (!Object.hasOwn(value, 'terminalFocus') || value.terminalFocus === true) &&
    value.version === 1 && typeof value.enabled === 'boolean' && UUID.test(value.authorizationEpoch)
}
function validReason(event, reason) {
  if (event === 'session_start') return START_REASONS.has(reason)
  if (event === 'session_shutdown') return SHUTDOWN_REASONS.has(reason)
  if (event === 'agent_settled') return reason === 'aborted' || reason === 'settled'
  if (event === 'turn_end') return reason === null || OUTCOMES.has(reason)
  return reason === null
}
function stateFor(event, reason) {
  if (event === 'session_start') return 'idle'
  if (event === 'session_shutdown') return 'ended'
  if (event === 'agent_settled') return reason === 'aborted' ? 'aborted' : 'idle'
  return 'running'
}
function validRecord(value) {
  return value && !Array.isArray(value) && Object.keys(value).length === FIELDS.length +
    Number(Object.hasOwn(value, 'processStartNanos')) + (Object.hasOwn(value, 'cwd') ? 1 : 0) + (Object.hasOwn(value, 'sessionFile') ? 1 : 0) + Number(Object.hasOwn(value, 'controllingTty')) &&
    Object.keys(value).filter(key => !['cwd', 'sessionFile', 'controllingTty', 'processStartNanos'].includes(key)).sort().every((key, index) => key === FIELDS[index]) &&
    (!Object.hasOwn(value, 'cwd') || metadataPath(value.cwd)) &&
    (!Object.hasOwn(value, 'sessionFile') || (metadataPath(value.sessionFile) && value.sessionFile.endsWith('.jsonl'))) && value.version === 1 &&
    value.agentKind === 'pi-cli' && typeof value.sessionId === 'string' && SESSION_ID.test(value.sessionId) &&
    Number.isSafeInteger(value.pid) && value.pid > 1 && Number.isSafeInteger(value.processStartEpochSeconds) && value.processStartEpochSeconds > 0 &&
    (!Object.hasOwn(value, 'processStartNanos') || Number.isSafeInteger(value.processStartNanos) && value.processStartNanos >= 0 && value.processStartNanos < 1000000000 && value.processStartNanos % 1000 === 0) &&
    (!Object.hasOwn(value, 'controllingTty') || /^\/dev\/ttys\d+$/.test(value.controllingTty)) &&
    typeof value.instanceId === 'string' && UUID.test(value.instanceId) && Number.isSafeInteger(value.generation) && value.generation > 0 &&
    Number.isSafeInteger(value.firstSeenAtMs) && value.firstSeenAtMs > 0 && Number.isSafeInteger(value.observedAtMs) && value.observedAtMs >= value.firstSeenAtMs &&
    value.firstSeenAtMs > value.processStartEpochSeconds * 1000 + (value.processStartNanos === undefined ? 0 : value.processStartNanos / 1000000) &&
    EVENTS.has(value.event) && (START_REASONS.has(value.startReason) || value.event === 'session_shutdown' && value.startReason === 'unobserved') && validReason(value.event, value.reason) &&
    (value.event !== 'session_start' || value.reason === value.startReason) &&
    value.taskState === stateFor(value.event, value.reason) &&
    Number.isSafeInteger(value.sequence) && value.sequence > 0 && UUID.test(value.authorizationEpoch)
}
function writeRecord(event, { home = os.homedir(), identity, now = Date.now(), observedConsentFile } = {}) {
  if (!event || !EVENTS.has(event.name) || !identity || !Number.isSafeInteger(identity.pid) || identity.pid <= 1 ||
      !Number.isSafeInteger(identity.processStartEpochSeconds) || identity.processStartEpochSeconds <= 0 ||
      !Number.isSafeInteger(identity.processStartNanos) || !Number.isSafeInteger(now) ||
      now <= identity.processStartEpochSeconds * 1000 + identity.processStartNanos / 1000000) {
    return { status: 'unmatched' }
  }
  const p = F.paths(home)
  const consentFile = fs.lstatSync(p.piMonitorState, { bigint: true })
  if (observedConsentFile && !F.sameFileVersion(observedConsentFile, consentFile)) return { status: 'disabled' }
  const state = F.readJson(p.piMonitorState, 16384, { missing: true })
  if (!validState(state) || state.enabled !== true) return { status: 'disabled' }
  if (!validReason(event.name, event.reason ?? null)) throw new Error('PI_MONITOR_SCHEMA_UNSUPPORTED')
  if (typeof event.sessionId !== 'string' || !SESSION_ID.test(event.sessionId)) throw new Error('PI_MONITOR_SESSION_ID_UNSUPPORTED')

  const names = fs.readdirSync(p.piSessions)
  if (names.length > MAX_SESSIONS) throw new Error('PI_MONITOR_REGISTRY_LIMIT')
  const key = F.sessionKey(event.sessionId, identity.pid, identity.processStartEpochSeconds, identity.processStartNanos)
  const filename = path.join(p.piSessions, key + '.json')
  const previousBytes = F.readBytes(filename, 16384, { missing: true })
  let previous = null
  if (previousBytes !== null) {
    try { previous = JSON.parse(previousBytes.toString('utf8')) } catch { throw new Error('PI_MONITOR_INVALID_RECORD') }
    if (!validRecord(previous) || previous.sessionId !== event.sessionId || previous.pid !== identity.pid ||
        previous.processStartEpochSeconds !== identity.processStartEpochSeconds || previous.processStartNanos !== identity.processStartNanos) throw new Error('PI_MONITOR_INVALID_RECORD')
    if (previous.authorizationEpoch !== state.authorizationEpoch) previous = null
  }
  if ((!previous || previous.event === 'session_shutdown') && !['session_start', 'session_shutdown'].includes(event.name)) return { status: 'unmatched' }
  if (previous && now < previous.observedAtMs) return { status: 'outdated' }
  if (previousBytes === null && names.length >= MAX_SESSIONS) {
    let removed = false
    for (const name of names.sort()) {
      if (!/^[a-f0-9]{64}\.json$/.test(name)) continue
      const oldFile = path.join(p.piSessions, name)
      const bytes = F.readBytes(oldFile, 16384, { missing: true })
      if (bytes === null) continue
      let old
      try { old = JSON.parse(bytes.toString('utf8')) } catch { continue }
      if (validRecord(old) && name === F.sessionKey(old.sessionId, old.pid, old.processStartEpochSeconds, old.processStartNanos) + '.json' &&
          old.event === 'session_shutdown' && old.observedAtMs < now - 300000) {
        F.removeFile(oldFile, F.digest(bytes)); removed = true; break
      }
    }
    if (!removed) throw new Error('PI_MONITOR_REGISTRY_LIMIT')
  }

  const starting = event.name === 'session_start'
  const restarting = starting && previous && (previous.event === 'session_shutdown' ||
    ['startup', 'reload', 'new', 'resume', 'fork'].includes(event.reason))
  const taskState = stateFor(event.name, event.reason)
  if (previous && now < previous.observedAtMs) throw new Error('PI_MONITOR_CLOCK_REVERSED')
  const record = {
    version: 1, agentKind: 'pi-cli', sessionId: event.sessionId,
    pid: identity.pid, processStartEpochSeconds: identity.processStartEpochSeconds,
    processStartNanos: identity.processStartNanos,
    instanceId: !previous || restarting ? crypto.randomUUID() : previous.instanceId,
    generation: previous ? previous.generation + (restarting ? 1 : 0) : 1,
    firstSeenAtMs: !previous || restarting ? now : previous.firstSeenAtMs,
    observedAtMs: now, event: event.name,
    startReason: starting ? event.reason : previous ? previous.startReason : 'unobserved',
    reason: event.reason || null, taskState, sequence: (previous?.sequence || 0) + 1,
    authorizationEpoch: state.authorizationEpoch,
    ...(state.terminalFocus === true && identity.controllingTty ? { controllingTty: identity.controllingTty } : {}),
    ...(state.workspaceBinding === true && metadataPath(event.cwd) ? { cwd: event.cwd } : {}),
    ...(state.workspaceBinding === true && metadataPath(event.sessionFile) && event.sessionFile.endsWith('.jsonl')
      ? { sessionFile: event.sessionFile } : {})
  }
  const current = F.readJson(p.piMonitorState, 16384, { missing: true })
  const currentFile = fs.lstatSync(p.piMonitorState, { bigint: true })
  if (!validState(current) || current.enabled !== true || current.authorizationEpoch !== state.authorizationEpoch ||
      !F.sameFileVersion(consentFile, currentFile) ||
      current.workspaceBinding !== state.workspaceBinding || current.terminalFocus !== state.terminalFocus) return { status: 'disabled' }
  F.atomicWrite(filename, Buffer.from(JSON.stringify(record) + '\n'), {
    expected: previousBytes === null ? null : F.digest(previousBytes)
  })
  return { status: event.name === 'session_shutdown' ? 'ended' : 'recorded' }
}
function attachPiMonitor(pi, { home = os.homedir(), runtime = process, now = Date.now, readProcess = inspectProcess } = {}) {
  if (!pi || typeof pi.on !== 'function') return false
  function sessionId(ctx) {
    try {
      if (ctx?.mode !== 'tui' || typeof ctx.sessionManager?.getSessionId !== 'function' ||
          typeof ctx.sessionManager?.getHeader !== 'function') return null
      const id = ctx.sessionManager.getSessionId()
      // parentSession is a file path. Only the current header's id is relevant.
      return typeof id === 'string' && SESSION_ID.test(id) && ctx.sessionManager.getHeader()?.id === id ? id : null
    } catch { return null }
  }
  function emit(name, event, ctx, reason = null) {
    const id = sessionId(ctx)
    if (!id) return
    try {
      const statePath = F.paths(home).piMonitorState, observedConsentFile = fs.lstatSync(statePath, { bigint: true })
      const state = F.readJson(statePath, 16384, { missing: true })
      if (!validState(state) || !state.enabled) return
      const identity = runtimeIdentity(runtime, { home, includeTty: state.terminalFocus === true, readProcess })
      if (!identity) return
      const binding = state.workspaceBinding === true
        ? { cwd: ctx.cwd, sessionFile: ctx.sessionManager.getSessionFile?.() } : {}
      writeRecord({ name, sessionId: id, reason, ...binding }, { home, identity, now: now(), observedConsentFile })
    } catch {
      // Monitoring is best-effort and never changes Pi's run, prompt, tools, or model selection.
    }
  }
  pi.on('session_start', (event, ctx) => emit('session_start', event, ctx, event?.reason))
  pi.on('session_shutdown', (event, ctx) => emit('session_shutdown', event, ctx, event?.reason))
  pi.on('agent_start', (event, ctx) => emit('agent_start', event, ctx))
  pi.on('agent_settled', (event, ctx) => {
    if (typeof event?.aborted === 'boolean') emit('agent_settled', event, ctx, event.aborted ? 'aborted' : 'settled')
  })
  pi.on('turn_start', (event, ctx) => emit('turn_start', event, ctx))
  pi.on('turn_end', (event, ctx) => emit('turn_end', event, ctx, OUTCOMES.has(event?.outcome) ? event.outcome : null))
  pi.on('tool_execution_start', (event, ctx) => emit('tool_execution_start', event, ctx))
  pi.on('tool_execution_update', (event, ctx) => emit('tool_execution_update', event, ctx))
  pi.on('tool_execution_end', (event, ctx) => emit('tool_execution_end', event, ctx))
  return true
}
module.exports = { MAX_SESSIONS, EVENTS, TASK_STATES, runtimeIdentity, validState, validRecord, writeRecord, attachPiMonitor, sessionKey, metadataPath }
