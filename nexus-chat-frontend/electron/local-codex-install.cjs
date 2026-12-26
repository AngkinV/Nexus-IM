const fs = require('node:fs')
const path = require('node:path')
const F = require('./local-discovery-files.cjs')
const H = require('./local-codex-hook.cjs')
const T = require('./local-terminal-focus.cjs')
const SUPPORTED_VERSIONS = Object.freeze(['0.173.0'])
const object = value => value && typeof value === 'object' && !Array.isArray(value)
const supportedVersion = value => {
  const match = /^codex(?:-cli)?\s+(\d+\.\d+\.\d+)\s*$/i.exec(value.trim())
  return Boolean(match && SUPPORTED_VERSIONS.includes(match[1]))
}
function findCodex(pathValue = process.env.PATH || '') {
  for (const directory of pathValue.split(path.delimiter).filter(path.isAbsolute)) {
    const executable = path.join(directory, 'codex')
    try {
      const stat = fs.statSync(executable)
      if (stat.isFile() && stat.mode & 0o111) return executable
    } catch {}
  }
  return null
}
function verifiedInstallation(home) {
  const manifest = F.readJson(F.paths(home).codexManifest, 16384, { missing: true })
  if (manifest === null) return null
  if (manifest.version !== 1 || manifest.phase !== 'installed' || typeof manifest.command !== 'string' ||
      typeof manifest.codexHome !== 'string' || !path.isAbsolute(manifest.codexHome) ||
      typeof manifest.executablePath !== 'string' || !path.isAbsolute(manifest.executablePath) ||
      typeof manifest.codexVersion !== 'string' || !supportedVersion('codex ' + manifest.codexVersion) ||
      !Number.isSafeInteger(manifest.executableDevice) || !Number.isSafeInteger(manifest.executableInode) ||
      !Number.isSafeInteger(manifest.executableSize) || !Number.isFinite(manifest.executableMtimeMs)) {
    throw new Error('CODEX_HOOK_INVALID_MANIFEST')
  }
  if (typeof manifest.codeDirectoryHash !== 'string' || !/^[a-f0-9]{40}$/.test(manifest.codeDirectoryHash)) {
    throw new Error('CODEX_HOOK_VERSION_IDENTITY_UNVERIFIED')
  }
  const stat = fs.statSync(manifest.executablePath)
  if (!stat.isFile() || !(stat.mode & 0o111) || stat.dev !== manifest.executableDevice || stat.ino !== manifest.executableInode ||
      stat.size !== manifest.executableSize || stat.mtimeMs !== manifest.executableMtimeMs) throw new Error('CODEX_HOOK_VERSION_UNVERIFIED')
  return manifest
}
function hooksConfig(bytes) {
  const value = bytes === null ? {} : JSON.parse(bytes.toString('utf8'))
  if (!object(value) || (value.hooks !== undefined && !object(value.hooks))) throw new Error('CODEX_HOOK_CONFIG_UNSUPPORTED')
  for (const event of ['SessionStart', 'SessionEnd']) if (value.hooks?.[event] !== undefined &&
      (!Array.isArray(value.hooks[event]) || value.hooks[event].some(group => !object(group) || !Array.isArray(group.hooks) ||
        group.hooks.some(handler => !object(handler) || typeof handler.type !== 'string')))) throw new Error('CODEX_HOOK_CONFIG_UNSUPPORTED')
  return value
}
function entries(command) {
  return { SessionStart: { matcher: 'startup|resume|clear|compact|fork', hooks: [{ type: 'command', command, timeout: 3 }] },
    SessionEnd: { matcher: 'other', hooks: [{ type: 'command', command, timeout: 3 }] } }
}
function strip(value, command) {
  const copy = { ...value }, hooks = { ...(value.hooks || {}) }
  for (const event of ['SessionStart', 'SessionEnd']) {
    if (!Array.isArray(hooks[event])) continue
    hooks[event] = hooks[event].flatMap(group => {
      const remaining = group.hooks.filter(handler => !(handler.type === 'command' && handler.command === command))
      return remaining.length ? [{ ...group, hooks: remaining }] : []
    })
    if (!hooks[event].length) delete hooks[event]
  }
  if (Object.keys(hooks).length) copy.hooks = hooks
  else delete copy.hooks
  return copy
}
function monitorState({ home, epoch, enabled, workspaceBinding = false, terminalFocus = false }) {
  if (!/^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(epoch || '') ||
      typeof enabled !== 'boolean' || typeof workspaceBinding !== 'boolean' || typeof terminalFocus !== 'boolean') {
    throw new Error('CODEX_HOOK_INVALID_CONSENT')
  }
  const p = F.paths(home); F.prepare(p)
  F.writeJson(p.codexMonitorState, { version: 1, enabled, authorizationEpoch: epoch, hookProfile: 'codex-hooks-json-0.173.0',
    ...(workspaceBinding ? { workspaceBinding: true } : {}), ...(terminalFocus ? { terminalFocus: true } : {}) })
}
function installationStatus(home) {
  try {
    return verifiedInstallation(home) === null ? 'not_installed' : 'installed'
  } catch (error) {
    if (error.code === 'ENOENT') return 'not_installed'
    if (error.message === 'CODEX_HOOK_VERSION_IDENTITY_UNVERIFIED') return 'version_identity_unverified'
    return ['CODEX_HOOK_INVALID_MANIFEST', 'CODEX_HOOK_VERSION_UNVERIFIED'].includes(error.message) ? 'unsupported' : 'unavailable'
  }
}
function clearOwnedRecords(p) {
  const names = fs.readdirSync(p.codexSessions)
  if (names.length > H.MAX_SESSIONS) throw new Error('CODEX_HOOK_REGISTRY_LIMIT')
  const owned = names.map(name => {
    if (!/^[a-f0-9]{64}\.json$/.test(name)) throw new Error('CODEX_HOOK_INVALID_REGISTRY')
    const file = path.join(p.codexSessions, name), bytes = F.readBytes(file, 16384), row = JSON.parse(bytes.toString('utf8'))
    if (!H.validNativeRecord(row) || name !== F.sessionKey(row.sessionId, row.pid, row.processStartEpochSeconds, row.processStartNanos) + '.json') {
      throw new Error('CODEX_HOOK_INVALID_REGISTRY')
    }
    return { file, hash: F.digest(bytes) }
  })
  for (const row of owned) F.removeFile(row.file, row.hash)
}
function installHooks({ home, codexHome = path.join(home, '.codex'), execPath, epoch, workspaceBinding = false,
  terminalFocus = false, execute = require('node:child_process').execFileSync, afterConfigWrite = () => {} }) {
  if (!path.isAbsolute(codexHome) || !path.isAbsolute(execPath) || /[\x00-\x1f]/.test(execPath)) throw new Error('CODEX_HOOK_RUNTIME_UNSUPPORTED')
  const candidate = findCodex()
  if (!candidate) throw new Error('CODEX_HOOK_CLI_NOT_FOUND')
  const executablePath = fs.realpathSync(candidate), executableStat = fs.statSync(executablePath)
  const descriptor = fs.openSync(executablePath, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW)
  const magic = Buffer.alloc(4)
  try { fs.readSync(descriptor, magic, 0, magic.length, 0) } finally { fs.closeSync(descriptor) }
  if (!['cffaedfe', 'feedfacf', 'cafebabe', 'bebafeca', 'cafebabf', 'bfbafeca'].includes(magic.toString('hex'))) {
    throw new Error('CODEX_HOOK_NATIVE_CLI_UNVERIFIED')
  }
  const codeDirectoryHash = T.readCodeDirectoryHash(executablePath, { home, execute })
  const versionOutput = execute(executablePath, ['--version'], { encoding: 'utf8', timeout: 3000, maxBuffer: 4096,
    stdio: ['ignore', 'pipe', 'ignore'], env: { PATH: '/usr/bin:/bin', HOME: home, CODEX_HOME: codexHome } })
  if (!supportedVersion(versionOutput)) throw new Error('CODEX_HOOK_VERSION_UNSUPPORTED')
  const codexVersion = versionOutput.trim().split(/\s+/)[1]
  const currentExecutable = fs.statSync(executablePath)
  if (currentExecutable.dev !== executableStat.dev || currentExecutable.ino !== executableStat.ino ||
      currentExecutable.size !== executableStat.size || currentExecutable.mtimeMs !== executableStat.mtimeMs) throw new Error('CODEX_HOOK_VERSION_UNVERIFIED')
  if (T.readCodeDirectoryHash(executablePath, { home, execute }) !== codeDirectoryHash) throw new Error('CODEX_HOOK_VERSION_IDENTITY_UNVERIFIED')
  const p = F.paths(home)
  F.prepare(p)
  F.noSymlinkParents(codexHome); F.ownedDir(codexHome)
  return F.withLock(path.join(p.codex, 'install.lock'), () => {
    const configPath = path.join(codexHome, 'hooks.json')
    const original = F.readBytes(configPath, 1048576, { missing: true, privateFile: false })
    const originalHash = original === null ? null : F.digest(original)
    const previous = F.readJson(p.codexManifest, 16384, { missing: true })
    let value = hooksConfig(original)
    if (previous?.version === 1 && typeof previous.command === 'string') value = strip(value, previous.command)
    const handler = path.join(p.native, 'local-codex-hook.cjs')
    const command = 'env ELECTRON_RUN_AS_NODE=1 ' + "'" + execPath.replace(/'/g, "'\\''") + "' '" + handler.replace(/'/g, "'\\''") + "'"
    const merged = { ...value, hooks: { ...(value.hooks || {}) } }
    for (const [event, group] of Object.entries(entries(command))) merged.hooks[event] = [...(merged.hooks[event] || []), group]
    const bytes = Buffer.from(JSON.stringify(merged, null, 2) + '\n'), installedHash = F.digest(bytes)
    monitorState({ home, epoch, enabled: false, workspaceBinding, terminalFocus })
    for (const name of ['local-discovery-files.cjs', 'local-terminal-focus.cjs', 'local-terminal-metadata.m', 'local-codex-hook.cjs', 'local-codex-install.cjs']) {
      F.atomicWrite(path.join(p.native, name), fs.readFileSync(path.join(__dirname, name)))
    }
    const manifest = { version: 1, command, codexVersion, codexHome, executablePath, codeDirectoryHash,
      executableDevice: executableStat.dev, executableInode: executableStat.ino,
      executableSize: executableStat.size, executableMtimeMs: executableStat.mtimeMs, phase: 'prepared', originalHash, installedHash }
    F.writeJson(p.codexManifest, manifest)
    let written = false
    try {
      F.atomicWrite(configPath, bytes, { expected: originalHash, privateFile: false }); written = true
      afterConfigWrite()
      F.writeJson(p.codexManifest, { ...manifest, phase: 'installed' })
      return { status: 'installed', trustReviewRequired: true, codexVersion }
    } catch {
      if (written) {
        const current = F.readBytes(configPath, 1048576, { privateFile: false })
        if (F.digest(current) !== installedHash) {
          F.writeJson(p.codexManifest, { ...manifest, phase: 'recovery_required' })
          throw new Error('CODEX_HOOK_RECOVERY_REQUIRED')
        }
        if (original === null) fs.unlinkSync(configPath)
        else F.atomicWrite(configPath, original, { expected: installedHash, privateFile: false })
      }
      F.writeJson(p.codexManifest, { ...manifest, phase: 'rolled_back' })
      throw new Error('CODEX_HOOK_INSTALL_FAILED')
    }
  })
}
function disableMonitor(home) {
  const p = F.paths(home)
  const state = F.readJson(p.codexMonitorState, 16384, { missing: true })
  if (H.validState(state)) monitorState({ home, epoch: state.authorizationEpoch, enabled: false })
}
function uninstallHooks({ home, codexHome = path.join(home, '.codex') }) {
  const p = F.paths(home); disableMonitor(home)
  const manifest = F.readJson(p.codexManifest, 16384, { missing: true })
  if (!manifest) return { status: 'not_installed', cleanupPending: false }
  if (manifest.version !== 1 || typeof manifest.command !== 'string' || typeof manifest.codexHome !== 'string' ||
      !path.isAbsolute(manifest.codexHome)) throw new Error('CODEX_HOOK_INVALID_MANIFEST')
  return F.withLock(path.join(p.codex, 'install.lock'), () => {
    const configPath = path.join(manifest.codexHome, 'hooks.json'), bytes = F.readBytes(configPath, 1048576, { missing: true, privateFile: false })
    if (bytes !== null) F.atomicWrite(configPath, JSON.stringify(strip(hooksConfig(bytes), manifest.command), null, 2) + '\n',
      { expected: F.digest(bytes), privateFile: false })
    try { clearOwnedRecords(p) } catch { return { status: 'uninstalled', cleanupPending: true } }
    F.removeFile(p.codexManifest)
    return { status: 'uninstalled', cleanupPending: false }
  })
}

module.exports = { SUPPORTED_VERSIONS, supportedVersion, findCodex, verifiedInstallation, hooksConfig, entries, strip, monitorState,
  installationStatus, installHooks, disableMonitor, uninstallHooks }
