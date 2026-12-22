// Called ONLY after native confirmation. Fixture tests never touch the user's Claude settings.
const fs = require('node:fs')
const path = require('node:path')
const F = require('./local-discovery-files.cjs')
const H = require('./local-claude-hook.cjs')
const quote = value => "'" + value.replace(/'/g, "'\\''") + "'"
const object = value => value && typeof value === 'object' && !Array.isArray(value)
function settings(bytes, { allowDisabled = false } = {}) {
  const value = bytes === null ? {} : JSON.parse(bytes.toString('utf8'))
  if (!object(value) || (value.hooks !== undefined && !object(value.hooks)) ||
      (!allowDisabled && value.disableAllHooks === true)) throw new Error('CLAUDE_HOOK_SETTINGS_UNSUPPORTED_OR_DISABLED')
  for (const event of ['SessionStart', 'SessionEnd']) {
    if (value.hooks?.[event] !== undefined && (!Array.isArray(value.hooks[event]) ||
        value.hooks[event].some(row => !object(row) || !Array.isArray(row.hooks)))) throw new Error('CLAUDE_HOOK_SETTINGS_UNSUPPORTED_OR_DISABLED')
  }
  return value
}
function entries(command) {
  return { SessionStart: { matcher: 'startup|resume|clear|compact|fork', hooks: [{ type: 'command', command, timeout: 5 }] },
    SessionEnd: { hooks: [{ type: 'command', command, timeout: 5 }] } }
}
function strip(value, command) {
  const copy = { ...value }, hooks = { ...(value.hooks || {}) }
  for (const event of ['SessionStart', 'SessionEnd']) {
    if (!Array.isArray(hooks[event])) continue
    hooks[event] = hooks[event].flatMap(row => {
      if (!object(row) || !Array.isArray(row.hooks)) throw new Error('CLAUDE_HOOK_SETTINGS_UNSUPPORTED_OR_DISABLED')
      const remaining = row.hooks.filter(hook => !(object(hook) && hook.type === 'command' && hook.command === command))
      return remaining.length ? [{ ...row, hooks: remaining }] : []
    })
    if (!hooks[event].length) delete hooks[event]
  }
  if (Object.keys(hooks).length) copy.hooks = hooks
  else delete copy.hooks
  return copy
}
function clearOwnedRecords(p) {
  return F.withLock(path.join(p.claude, 'registry.lock'), () => {
    const names = fs.readdirSync(p.sessions)
    if (names.length > H.MAX_SESSIONS) throw new Error('CLAUDE_HOOK_REGISTRY_LIMIT')
    const records = names.map(name => {
      if (!/^[a-f0-9]{64}\.json$/.test(name)) throw new Error('CLAUDE_HOOK_INVALID_REGISTRY')
      const file = path.join(p.sessions, name), bytes = F.readBytes(file), r = JSON.parse(bytes.toString('utf8'))
      if (!H.validRecord(r) || name !== F.sessionKey(r.sessionId, r.pid, r.processStartEpochSeconds, r.processStartNanos) + '.json') throw new Error('CLAUDE_HOOK_INVALID_REGISTRY')
      return { file, hash: F.digest(bytes) }
    })
    for (const record of records) F.removeFile(record.file, record.hash)
    return records.length
  })
}
function hookState({ home, epoch, enabled, workspaceBinding = false, terminalFocus = false }) {
  if (typeof epoch !== 'string' || !/^[A-Za-z0-9_.:-]{1,160}$/.test(epoch) ||
      typeof enabled !== 'boolean' || typeof workspaceBinding !== 'boolean' || typeof terminalFocus !== 'boolean') throw new Error('CLAUDE_HOOK_INVALID_CONSENT')
  const p = F.paths(home); F.prepare(p)
  F.writeJson(p.hookState, { version: 1, enabled, authorizationEpoch: epoch,
    ...(workspaceBinding ? { workspaceBinding: true } : {}), ...(terminalFocus ? { terminalFocus: true } : {}) })
}
function installHooks({ home, execPath, epoch, workspaceBinding = false, terminalFocus = false, afterSettingsWrite = () => {} }) {
  if (typeof workspaceBinding !== 'boolean' || typeof terminalFocus !== 'boolean') throw new Error('CLAUDE_HOOK_INVALID_CONSENT')
  const p = F.paths(home); F.prepare(p)
  if (typeof execPath !== 'string' || !path.isAbsolute(execPath) || /[\x00-\x1f]/.test(execPath)) throw new Error('CLAUDE_HOOK_RUNTIME_UNSUPPORTED')
  const executable = fs.statSync(execPath)
  if (!executable.isFile() || !(executable.mode & 0o111)) throw new Error('CLAUDE_HOOK_RUNTIME_UNSUPPORTED')
  try { fs.mkdirSync(p.settingsDir, { mode: 0o700 }) } catch (e) { if (e.code !== 'EEXIST') throw e }
  F.ownedDir(p.settingsDir)
  return F.withLock(path.join(p.claude, 'install.lock'), () => {
    const original = F.readBytes(p.settings, 1048576, { missing: true, privateFile: false })
    const originalHash = original === null ? null : F.digest(original)
    const previous = F.readJson(p.manifest, 16384, { missing: true })
    let value = settings(original)
    if (previous?.version === 1 && typeof previous.command === 'string') value = strip(value, previous.command)
    const handler = path.join(p.native, 'local-claude-hook.cjs')
    const command = 'env ELECTRON_RUN_AS_NODE=1 ' + quote(execPath) + ' ' + quote(handler)
    const own = entries(command)
    const merged = { ...value, hooks: { ...(value.hooks || {}) } }
    for (const event of Object.keys(own)) merged.hooks[event] = [...(merged.hooks[event] || []), own[event]]
    const bytes = Buffer.from(JSON.stringify(merged, null, 2) + '\n'), installedHash = F.digest(bytes)
    hookState({ home, epoch, enabled: false, workspaceBinding, terminalFocus })
    clearOwnedRecords(p) // Old grant epochs cannot exhaust the registry after a new explicit setup.
    for (const name of ['local-discovery-files.cjs', 'local-terminal-focus.cjs', 'local-terminal-metadata.m', 'local-claude-hook.cjs']) {
      F.atomicWrite(path.join(p.native, name), fs.readFileSync(path.join(__dirname, name)))
    }
    const manifest = { version: 1, command, createdSettings: previous?.createdSettings ?? original === null,
      phase: 'prepared', originalHash, installedHash }
    F.writeJson(p.manifest, manifest)
    let written = false
    try {
      F.atomicWrite(p.settings, bytes, { expected: originalHash, privateFile: false }); written = true
      afterSettingsWrite()
      F.writeJson(p.manifest, { ...manifest, phase: 'installed' })
      return { status: 'installed' }
    } catch (error) {
      // Roll back exact original bytes only if nobody has edited the installed version.
      if (written) {
        const current = F.readBytes(p.settings, 1048576, { privateFile: false })
        if (F.digest(current) !== installedHash) {
          F.writeJson(p.manifest, { ...manifest, phase: 'recovery_required' })
          throw new Error('CLAUDE_HOOK_RECOVERY_REQUIRED')
        }
        if (original === null) fs.unlinkSync(p.settings)
        else F.atomicWrite(p.settings, original, { expected: installedHash, privateFile: false })
      }
      F.writeJson(p.manifest, { ...manifest, phase: 'rolled_back' })
      throw new Error('CLAUDE_HOOK_INSTALL_FAILED')
    }
  })
}
function disableHooks(home) {
  const p = F.paths(home)
  try {
    const s = F.readJson(p.hookState, 16384, { missing: true })
    if (s) hookState({ home, epoch: s.authorizationEpoch, enabled: false })
  } catch (e) { if (e.code !== 'ENOENT') throw e }
}
function uninstallHooks({ home }) {
  const p = F.paths(home); disableHooks(home)
  let manifest
  try { manifest = F.readJson(p.manifest, 16384, { missing: true }) } catch (e) { if (e.code === 'ENOENT') return { status: 'not_installed' }; throw e }
  if (!manifest) return { status: 'not_installed' }
  if (manifest.version !== 1 || typeof manifest.command !== 'string') throw new Error('CLAUDE_HOOK_INVALID_MANIFEST')
  return F.withLock(path.join(p.claude, 'install.lock'), () => {
    const bytes = F.readBytes(p.settings, 1048576, { missing: true, privateFile: false })
    if (bytes !== null) {
      const value = strip(settings(bytes, { allowDisabled: true }), manifest.command)
      if (manifest.createdSettings && Object.keys(value).length === 0) fs.unlinkSync(p.settings)
      else F.atomicWrite(p.settings, JSON.stringify(value, null, 2) + '\n', { expected: F.digest(bytes), privateFile: false })
    }
    F.writeJson(p.manifest, { ...manifest, phase: 'uninstalled' })
    try { clearOwnedRecords(p); return { status: 'uninstalled', cleanupPending: false } }
    catch { return { status: 'uninstalled', cleanupPending: true } }
  })
}
function installationStatus(home) {
  const p = F.paths(home)
  try {
    const s = F.readJson(p.hookState, 16384, { missing: true }), manifest = F.readJson(p.manifest, 16384, { missing: true })
    return manifest?.phase === 'recovery_required' ? 'recovery_required'
      : manifest?.phase === 'installed' && H.validState(s) && s.enabled === true ? 'installed' : 'not_installed'
  } catch { return 'unavailable' }
}
module.exports = { installHooks, uninstallHooks, disableHooks, hookState, installationStatus, settings, entries, strip, clearOwnedRecords }
