// Official SessionStart/SessionEnd input only. Never opens cwd, transcript, prompts, or settings.
const fs = require('node:fs')
const path = require('node:path')
const crypto = require('node:crypto')
const { execFileSync } = require('node:child_process')
const F = require('./local-discovery-files.cjs')
const MAX_INPUT = 65536, MAX_SESSIONS = 64
const START_SOURCES = new Set(['startup', 'resume', 'clear', 'compact', 'fork'])
const END_REASONS = new Set(['clear', 'resume', 'logout', 'prompt_input_exit', 'other'])
const id = value => typeof value === 'string' && /^[A-Za-z0-9_.:-]{1,160}$/.test(value)
function parseInput(bytes) {
  if (bytes.length > MAX_INPUT) throw new Error('CLAUDE_HOOK_INPUT_LIMIT')
  const input = JSON.parse(bytes.toString('utf8'))
  if (!input || Array.isArray(input) || typeof input !== 'object' || !id(input.session_id) ||
      !['SessionStart', 'SessionEnd'].includes(input.hook_event_name) ||
      (input.hook_event_name === 'SessionStart' && !START_SOURCES.has(input.source)) ||
      (input.hook_event_name === 'SessionEnd' && !END_REASONS.has(input.reason))) throw new Error('CLAUDE_HOOK_SCHEMA_UNSUPPORTED')
  return { sessionId: input.session_id, event: input.hook_event_name,
    source: input.hook_event_name === 'SessionStart' ? input.source : 'end' }
}
function processRow(pid, execute = execFileSync) {
  // comm is executable metadata, NOT args/command/commandLine. No shell, no Agent startup.
  const raw = execute('/bin/ps', ['-p', String(pid), '-o', 'pid=,ppid=,uid=,lstart=,comm='],
    { encoding: 'utf8', timeout: 750, maxBuffer: 4096, stdio: ['ignore', 'pipe', 'ignore'],
      env: { PATH: '/usr/bin:/bin', LC_ALL: 'C', TZ: 'UTC' } }).trim()
  const m = /^(\d+)\s+(\d+)\s+(\d+)\s+(\w{3}\s+\w{3}\s+\d{1,2}\s+\d{2}:\d{2}:\d{2}\s+\d{4})\s+(.+)$/.exec(raw)
  if (!m) return null
  const started = Date.parse(m[4] + ' UTC')
  if (!Number.isFinite(started)) return null
  return { pid: Number(m[1]), parentPid: Number(m[2]), uid: Number(m[3]),
    startEpochSeconds: Math.floor(started / 1000), executable: path.basename(m[5]) }
}
function claudeParent({ parentPid = process.ppid, readProcess = processRow, uid = F.UID() } = {}) {
  const seen = new Set()
  for (let depth = 0; depth < 8 && Number.isSafeInteger(parentPid) && parentPid > 1; depth++) {
    if (seen.has(parentPid)) return null
    seen.add(parentPid)
    const row = readProcess(parentPid)
    if (!row || row.pid !== parentPid || row.uid !== uid) return null
    // Only a real lifecycle-hook invocation anchors a Node wrapper. Never inventory all Node processes.
    if (['claude', 'claude.exe', 'node', 'nodejs'].includes(row.executable)) return { pid: row.pid, processStartEpochSeconds: row.startEpochSeconds }
    if (!['sh', 'bash', 'zsh', 'dash', 'fish', 'env'].includes(row.executable)) return null
    parentPid = row.parentPid
  }
  return null
}
function validRecord(r) {
  return r && !Array.isArray(r) && Object.keys(r).length === 11 &&
    Object.keys(r).every(k => ['version', 'sessionId', 'pid', 'processStartEpochSeconds', 'instanceId', 'generation',
      'firstSeenAtMs', 'observedAtMs', 'event', 'source', 'authorizationEpoch'].includes(k)) &&
    r.version === 1 && id(r.sessionId) && id(r.instanceId) &&
    Number.isSafeInteger(r.generation) && r.generation > 0 &&
    Number.isSafeInteger(r.pid) && r.pid > 1 && Number.isSafeInteger(r.processStartEpochSeconds) &&
    Number.isSafeInteger(r.firstSeenAtMs) && Number.isSafeInteger(r.observedAtMs) &&
    r.firstSeenAtMs > 0 && r.observedAtMs >= r.firstSeenAtMs &&
    ['SessionStart', 'SessionEnd'].includes(r.event) && (START_SOURCES.has(r.source) || r.source === 'end') && id(r.authorizationEpoch)
}
function recordEvent(input, { home, identity, now = Date.now() } = {}) {
  const p = F.paths(home)
  F.ownedDir(p.root, { privateDir: true }); F.ownedDir(p.claude, { privateDir: true }); F.ownedDir(p.sessions, { privateDir: true })
  const state = F.readJson(p.hookState)
  if (!state || state.version !== 1 || state.enabled !== true || !id(state.authorizationEpoch)) return { status: 'disabled' }
  // No PID contract is guessed from a file name. An unmatched parent never becomes a live session.
  if (!identity || !Number.isSafeInteger(identity.pid) || identity.pid <= 1 ||
      !Number.isSafeInteger(identity.processStartEpochSeconds) || now <= identity.processStartEpochSeconds * 1000) return { status: 'unmatched' }
  const key = F.digest(input.sessionId + '\n' + identity.pid + '\n' + identity.processStartEpochSeconds)
  const file = path.join(p.sessions, key + '.json')
  return F.withLock(path.join(p.claude, 'registry.lock'), () => {
    const names = fs.readdirSync(p.sessions)
    if (names.length > MAX_SESSIONS) throw new Error('CLAUDE_HOOK_REGISTRY_LIMIT')
    let previous = F.readJson(file, 16384, { missing: true })
    if (previous && (!validRecord(previous) || previous.sessionId !== input.sessionId ||
        previous.pid !== identity.pid || previous.processStartEpochSeconds !== identity.processStartEpochSeconds)) throw new Error('CLAUDE_HOOK_INVALID_RECORD')
    if (previous && previous.authorizationEpoch !== state.authorizationEpoch) previous = null
    if (!previous && input.event === 'SessionEnd') return { status: 'unmatched' }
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
      (previous.event === 'SessionEnd' || input.source === 'resume' || input.source === 'clear' || input.source === 'fork')
    const record = { version: 1, sessionId: input.sessionId, ...identity,
      instanceId: !previous || restarting ? crypto.randomUUID() : previous.instanceId,
      generation: previous ? previous.generation + (restarting ? 1 : 0) : 1,
      firstSeenAtMs: !previous || restarting ? now : previous.firstSeenAtMs,
      observedAtMs: now, event: input.event, source: input.source, authorizationEpoch: state.authorizationEpoch }
    if (previous && now < previous.observedAtMs) throw new Error('CLAUDE_HOOK_CLOCK_REVERSED')
    // Re-read consent before committing: revocation cannot be undone by an in-flight hook.
    const current = F.readJson(p.hookState)
    if (!current || current.enabled !== true || current.authorizationEpoch !== state.authorizationEpoch) return { status: 'disabled' }
    F.writeJson(file, record)
    return { status: input.event === 'SessionEnd' ? 'ended' : 'recorded' }
  })
}
async function main() {
  let chunks = [], size = 0
  for await (const chunk of process.stdin) {
    size += chunk.length
    if (size > MAX_INPUT) throw new Error('CLAUDE_HOOK_INPUT_LIMIT')
    chunks.push(chunk)
  }
  const input = parseInput(Buffer.concat(chunks))
  recordEvent(input, { identity: claudeParent() })
}
if (require.main === module) main().catch(() => {
  // Hooks never block or supply model context. No raw record, path, token, or exception is printed.
  process.stderr.write('Nexus local session observation unavailable; no content was retained.\n')
  process.exitCode = 0
})
module.exports = { parseInput, processRow, claudeParent, recordEvent, validRecord, MAX_SESSIONS }
