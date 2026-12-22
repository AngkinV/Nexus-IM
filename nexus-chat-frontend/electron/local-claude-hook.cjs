// Official SessionStart/SessionEnd metadata only. Consented cwd is copied, never opened.
// No transcript, prompt, tool content, process args, or settings are read.
const fs = require('node:fs')
const path = require('node:path')
const crypto = require('node:crypto')
const F = require('./local-discovery-files.cjs')
const { inspectProcess, productAncestor } = require('./local-terminal-focus.cjs')
const MAX_INPUT = 65536, MAX_SESSIONS = 64
const START_SOURCES = new Set(['startup', 'resume', 'clear', 'compact', 'fork'])
const END_REASONS = new Set(['clear', 'resume', 'logout', 'prompt_input_exit', 'other'])
const id = value => typeof value === 'string' && /^[A-Za-z0-9](?:[A-Za-z0-9_.:-]{0,158}[A-Za-z0-9])?$/.test(value)
const UUID = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const metadataPath = value => typeof value === 'string' && value.length <= 4096 &&
  path.isAbsolute(value) && !/[\x00-\x1f\x7f]/.test(value)
function validState(value) {
  return value && typeof value === 'object' && !Array.isArray(value) &&
    Object.keys(value).length === 3 + Number(Object.hasOwn(value, 'workspaceBinding')) + Number(Object.hasOwn(value, 'terminalFocus')) &&
    Object.keys(value).every(key => ['version', 'enabled', 'authorizationEpoch', 'workspaceBinding', 'terminalFocus'].includes(key)) &&
    (!Object.hasOwn(value, 'workspaceBinding') || value.workspaceBinding === true) &&
    (!Object.hasOwn(value, 'terminalFocus') || value.terminalFocus === true) &&
    value.version === 1 && typeof value.enabled === 'boolean' && UUID.test(value.authorizationEpoch || '')
}
function parseInput(bytes) {
  if (bytes.length > MAX_INPUT) throw new Error('CLAUDE_HOOK_INPUT_LIMIT')
  const input = JSON.parse(bytes.toString('utf8'))
  if (!input || Array.isArray(input) || typeof input !== 'object' || !id(input.session_id) ||
      !['SessionStart', 'SessionEnd'].includes(input.hook_event_name) ||
      (input.hook_event_name === 'SessionStart' && !START_SOURCES.has(input.source)) ||
      (input.hook_event_name === 'SessionEnd' && !END_REASONS.has(input.reason))) throw new Error('CLAUDE_HOOK_SCHEMA_UNSUPPORTED')
  return { sessionId: input.session_id, event: input.hook_event_name,
    source: input.hook_event_name === 'SessionStart' ? input.source : 'end',
    ...(metadataPath(input.cwd) ? { cwd: input.cwd } : {}) }
}
const processRow = inspectProcess
const claudeParent = options => productAncestor('claude', options)
function validRecord(r) {
  return r && !Array.isArray(r) && Object.keys(r).length === 11 + Number(Object.hasOwn(r, 'processStartNanos')) + Number(Object.hasOwn(r, 'eventStartedAtUs')) + Number(Object.hasOwn(r, 'cwd')) + Number(Object.hasOwn(r, 'controllingTty')) &&
    Object.keys(r).every(k => ['version', 'sessionId', 'pid', 'processStartEpochSeconds', 'processStartNanos', 'instanceId', 'generation',
      'firstSeenAtMs', 'observedAtMs', 'eventStartedAtUs', 'event', 'source', 'authorizationEpoch', 'cwd', 'controllingTty'].includes(k)) &&
    (!Object.hasOwn(r, 'cwd') || metadataPath(r.cwd)) &&
    (!Object.hasOwn(r, 'controllingTty') || /^\/dev\/ttys\d+$/.test(r.controllingTty)) &&
    r.version === 1 && id(r.sessionId) && UUID.test(r.instanceId || '') &&
    Number.isSafeInteger(r.generation) && r.generation > 0 &&
    Number.isSafeInteger(r.pid) && r.pid > 1 && Number.isSafeInteger(r.processStartEpochSeconds) &&
    (!Object.hasOwn(r, 'processStartNanos') || Number.isSafeInteger(r.processStartNanos) && r.processStartNanos >= 0 && r.processStartNanos < 1000000000 && r.processStartNanos % 1000 === 0) &&
    (!Object.hasOwn(r, 'eventStartedAtUs') || Number.isSafeInteger(r.eventStartedAtUs) && r.eventStartedAtUs > 0) &&
    Number.isSafeInteger(r.firstSeenAtMs) && Number.isSafeInteger(r.observedAtMs) &&
    r.firstSeenAtMs > 0 && r.observedAtMs >= r.firstSeenAtMs &&
    (r.event === 'SessionStart' && START_SOURCES.has(r.source) || r.event === 'SessionEnd' && r.source === 'end') && UUID.test(r.authorizationEpoch || '')
}
function recordEvent(input, { home, identity, now = Date.now(), observedConsentFile } = {}) {
  const p = F.paths(home)
  F.ownedDir(p.root, { privateDir: true }); F.ownedDir(p.claude, { privateDir: true }); F.ownedDir(p.sessions, { privateDir: true })
  const consentFile = fs.lstatSync(p.hookState, { bigint: true })
  if (observedConsentFile && !F.sameFileVersion(observedConsentFile, consentFile)) return { status: 'disabled' }
  const state = F.readJson(p.hookState)
  if (!validState(state) || state.enabled !== true) return { status: 'disabled' }
  // No PID contract is guessed from a file name. An unmatched parent never becomes a live session.
  if (!identity || !Number.isSafeInteger(identity.pid) || identity.pid <= 1 ||
      !Number.isSafeInteger(identity.processStartEpochSeconds) || !Number.isSafeInteger(identity.processStartNanos) || !Number.isSafeInteger(identity.eventStartedAtUs) ||
      now <= identity.processStartEpochSeconds * 1000 + identity.processStartNanos / 1000000) return { status: 'unmatched' }
  const key = F.sessionKey(input.sessionId, identity.pid, identity.processStartEpochSeconds, identity.processStartNanos)
  const file = path.join(p.sessions, key + '.json')
  return F.withLock(path.join(p.claude, 'registry.lock'), () => {
    const names = fs.readdirSync(p.sessions)
    if (names.length > MAX_SESSIONS) throw new Error('CLAUDE_HOOK_REGISTRY_LIMIT')
    let previous = F.readJson(file, 16384, { missing: true })
    if (previous && (!validRecord(previous) || previous.sessionId !== input.sessionId ||
        previous.pid !== identity.pid || previous.processStartEpochSeconds !== identity.processStartEpochSeconds ||
        previous.processStartNanos !== identity.processStartNanos)) throw new Error('CLAUDE_HOOK_INVALID_RECORD')
    if (previous && previous.authorizationEpoch !== state.authorizationEpoch) previous = null
    if (previous && (now < previous.observedAtMs || identity.eventStartedAtUs <= previous.eventStartedAtUs)) return { status: 'outdated' }
    if (previous?.event === 'SessionEnd' && input.source === 'compact') return { status: 'outdated' }
    if (!previous && names.length === MAX_SESSIONS) {
      // Remove only this handler's well-formed old tombstones; never an unknown entry.
      let removed = false
      for (const name of names.sort()) {
        if (!/^[a-f0-9]{64}\.json$/.test(name)) continue
        const oldFile = path.join(p.sessions, name), old = F.readJson(oldFile)
        if (validRecord(old) && old.event === 'SessionEnd' && old.observedAtMs < now - 300000) {
          F.removeFile(oldFile); removed = true; break
        }
      }
      if (!removed) throw new Error('CLAUDE_HOOK_REGISTRY_LIMIT')
    }
    const restarting = input.event === 'SessionStart' && previous &&
      (previous.event === 'SessionEnd' || ['startup', 'resume', 'clear', 'fork'].includes(input.source))
    const record = { version: 1, sessionId: input.sessionId, pid: identity.pid,
      processStartEpochSeconds: identity.processStartEpochSeconds, processStartNanos: identity.processStartNanos,
      eventStartedAtUs: identity.eventStartedAtUs,
      instanceId: !previous || restarting ? crypto.randomUUID() : previous.instanceId,
      generation: previous ? previous.generation + (restarting ? 1 : 0) : 1,
      firstSeenAtMs: !previous || restarting ? now : previous.firstSeenAtMs,
      observedAtMs: now, event: input.event, source: input.source, authorizationEpoch: state.authorizationEpoch,
      ...(state.terminalFocus === true && identity.controllingTty ? { controllingTty: identity.controllingTty } : {}),
      ...(state.workspaceBinding === true && metadataPath(input.cwd) ? { cwd: input.cwd } : {}) }
    if (previous && now < previous.observedAtMs) throw new Error('CLAUDE_HOOK_CLOCK_REVERSED')
    // Re-read consent before committing: revocation cannot be undone by an in-flight hook.
    const current = F.readJson(p.hookState)
    const currentFile = fs.lstatSync(p.hookState, { bigint: true })
    if (!validState(current) || current.enabled !== true || current.authorizationEpoch !== state.authorizationEpoch ||
        !F.sameFileVersion(consentFile, currentFile) ||
        current.workspaceBinding !== state.workspaceBinding || current.terminalFocus !== state.terminalFocus) return { status: 'disabled' }
    F.writeJson(file, record)
    return { status: input.event === 'SessionEnd' ? 'ended' : 'recorded' }
  })
}
async function main() {
  const observedAt = Date.now()
  let chunks = [], size = 0
  for await (const chunk of process.stdin) {
    size += chunk.length
    if (size > MAX_INPUT) throw new Error('CLAUDE_HOOK_INPUT_LIMIT')
    chunks.push(chunk)
  }
  const input = parseInput(Buffer.concat(chunks))
  const statePath = F.paths().hookState, observedConsentFile = fs.lstatSync(statePath, { bigint: true })
  const state = F.readJson(statePath, 16384, { missing: true })
  if (!validState(state) || !state.enabled) return
  recordEvent(input, { identity: claudeParent({ includeTty: state.terminalFocus === true }), now: observedAt, observedConsentFile })
}
if (require.main === module) main().catch(() => {
  // Hooks never block or supply model context. No raw record, path, token, or exception is printed.
  process.stderr.write('Nexus local session observation unavailable; no content was retained.\n')
  process.exitCode = 0
})
module.exports = { parseInput, processRow, claudeParent, recordEvent, validRecord, validState, metadataPath, MAX_SESSIONS }
