// Read-only Pi CLI lifecycle adapter. The extension never reads prompts, messages, tool input/output, cwd, or argv.
'use strict'
const fs = require('node:fs')
const path = require('node:path')
const os = require('node:os')
const crypto = require('node:crypto')
const F = require('./local-discovery-files.cjs')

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

const sessionKey = (sessionId, pid, start) => F.digest(sessionId + '\n' + pid + '\n' + start)
function runtimeIdentity(runtime = process, now = Date.now()) {
  let pid, uptime
  try { pid = runtime?.pid; uptime = runtime?.uptime?.() } catch { return null }
  if (!Number.isSafeInteger(now)) return null
  if (!Number.isSafeInteger(pid) || pid <= 1 || typeof uptime !== 'number' || !Number.isFinite(uptime) || uptime < 0) return null
  const processStartEpochSeconds = Math.floor((now - uptime * 1000) / 1000)
  if (!Number.isSafeInteger(processStartEpochSeconds) || processStartEpochSeconds <= 0 || now <= processStartEpochSeconds * 1000) return null
  return { pid, processStartEpochSeconds }
}
function validState(value) {
  return value && !Array.isArray(value) && Object.keys(value).length === 3 &&
    Object.keys(value).every(key => ['version', 'enabled', 'authorizationEpoch'].includes(key)) &&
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
  return value && !Array.isArray(value) && Object.keys(value).length === FIELDS.length &&
    Object.keys(value).sort().every((key, index) => key === FIELDS[index]) && value.version === 1 &&
    value.agentKind === 'pi-cli' && typeof value.sessionId === 'string' && SESSION_ID.test(value.sessionId) &&
    Number.isSafeInteger(value.pid) && value.pid > 1 && Number.isSafeInteger(value.processStartEpochSeconds) && value.processStartEpochSeconds > 0 &&
    typeof value.instanceId === 'string' && UUID.test(value.instanceId) && Number.isSafeInteger(value.generation) && value.generation > 0 &&
    Number.isSafeInteger(value.firstSeenAtMs) && value.firstSeenAtMs > 0 && Number.isSafeInteger(value.observedAtMs) && value.observedAtMs >= value.firstSeenAtMs &&
    value.firstSeenAtMs > value.processStartEpochSeconds * 1000 &&
    EVENTS.has(value.event) && START_REASONS.has(value.startReason) && validReason(value.event, value.reason) &&
    (value.event !== 'session_start' || value.reason === value.startReason) &&
    value.taskState === stateFor(value.event, value.reason) &&
    Number.isSafeInteger(value.sequence) && value.sequence > 0 && UUID.test(value.authorizationEpoch)
}
function writeRecord(event, { home = os.homedir(), identity, now = Date.now() } = {}) {
  if (!event || !EVENTS.has(event.name) || !identity || !Number.isSafeInteger(identity.pid) || identity.pid <= 1 ||
      !Number.isSafeInteger(identity.processStartEpochSeconds) || identity.processStartEpochSeconds <= 0 || !Number.isSafeInteger(now) || now <= identity.processStartEpochSeconds * 1000) {
    return { status: 'unmatched' }
  }
  const p = F.paths(home)
  const state = F.readJson(p.piMonitorState, 16384, { missing: true })
  if (!validState(state) || state.enabled !== true) return { status: 'disabled' }
  if (!validReason(event.name, event.reason ?? null)) throw new Error('PI_MONITOR_SCHEMA_UNSUPPORTED')
  if (typeof event.sessionId !== 'string' || !SESSION_ID.test(event.sessionId)) throw new Error('PI_MONITOR_SESSION_ID_UNSUPPORTED')

  const names = fs.readdirSync(p.piSessions)
  if (names.length > MAX_SESSIONS) throw new Error('PI_MONITOR_REGISTRY_LIMIT')
  const key = sessionKey(event.sessionId, identity.pid, identity.processStartEpochSeconds)
  const filename = path.join(p.piSessions, key + '.json')
  const previousBytes = F.readBytes(filename, 16384, { missing: true })
  let previous = null
  if (previousBytes !== null) {
    try { previous = JSON.parse(previousBytes.toString('utf8')) } catch { throw new Error('PI_MONITOR_INVALID_RECORD') }
    if (!validRecord(previous) || previous.sessionId !== event.sessionId || previous.pid !== identity.pid ||
        previous.processStartEpochSeconds !== identity.processStartEpochSeconds) throw new Error('PI_MONITOR_INVALID_RECORD')
    if (previous.authorizationEpoch !== state.authorizationEpoch) previous = null
  }
  if ((!previous || previous.event === 'session_shutdown') && event.name !== 'session_start') return { status: 'unmatched' }
  if (previousBytes === null && names.length >= MAX_SESSIONS) {
    let removed = false
    for (const name of names.sort()) {
      if (!/^[a-f0-9]{64}\.json$/.test(name)) continue
      const oldFile = path.join(p.piSessions, name)
      const bytes = F.readBytes(oldFile, 16384, { missing: true })
      if (bytes === null) continue
      let old
      try { old = JSON.parse(bytes.toString('utf8')) } catch { continue }
      if (validRecord(old) && name === sessionKey(old.sessionId, old.pid, old.processStartEpochSeconds) + '.json' &&
          old.event === 'session_shutdown' && old.observedAtMs < now - 300000) {
        F.removeFile(oldFile, F.digest(bytes)); removed = true; break
      }
    }
    if (!removed) throw new Error('PI_MONITOR_REGISTRY_LIMIT')
  }

  const starting = event.name === 'session_start'
  const restarting = starting && previous && (previous.event === 'session_shutdown' ||
    ['reload', 'new', 'resume', 'fork'].includes(event.reason))
  const taskState = stateFor(event.name, event.reason)
  if (previous && now < previous.observedAtMs) throw new Error('PI_MONITOR_CLOCK_REVERSED')
  const record = {
    version: 1, agentKind: 'pi-cli', sessionId: event.sessionId,
    pid: identity.pid, processStartEpochSeconds: identity.processStartEpochSeconds,
    instanceId: !previous || restarting ? crypto.randomUUID() : previous.instanceId,
    generation: previous ? previous.generation + (restarting ? 1 : 0) : 1,
    firstSeenAtMs: !previous || restarting ? now : previous.firstSeenAtMs,
    observedAtMs: now, event: event.name,
    startReason: starting ? event.reason : previous?.startReason || null,
    reason: event.reason || null, taskState, sequence: (previous?.sequence || 0) + 1,
    authorizationEpoch: state.authorizationEpoch
  }
  if (!validRecord(record)) throw new Error('PI_MONITOR_INVALID_RECORD')
  const current = F.readJson(p.piMonitorState, 16384, { missing: true })
  if (!validState(current) || current.enabled !== true || current.authorizationEpoch !== state.authorizationEpoch) return { status: 'disabled' }
  F.atomicWrite(filename, Buffer.from(JSON.stringify(record) + '\n'), {
    expected: previousBytes === null ? null : F.digest(previousBytes)
  })
  return { status: event.name === 'session_shutdown' ? 'ended' : 'recorded' }
}
function attachPiMonitor(pi, { home = os.homedir(), runtime = process, now = Date.now } = {}) {
  const identity = runtimeIdentity(runtime, now())
  if (!identity || !pi || typeof pi.on !== 'function') return false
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
    try { writeRecord({ name, sessionId: id, reason }, { home, identity, now: now() }) } catch {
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
module.exports = { MAX_SESSIONS, EVENTS, TASK_STATES, runtimeIdentity, validState, validRecord, writeRecord, attachPiMonitor, sessionKey }
