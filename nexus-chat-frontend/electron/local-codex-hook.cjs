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

module.exports = { parseInput, codexParent, validState, validRecord, recordEvent, metadataPath, MAX_SESSIONS }
