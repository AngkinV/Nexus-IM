// Installs only the Nexus-owned Pi extension after the native confirmation flow.
'use strict'
const fs = require('node:fs')
const path = require('node:path')
const crypto = require('node:crypto')
const F = require('./local-discovery-files.cjs')
const M = require('./local-pi-monitor.cjs')
const EXTENSION_NAME = 'nexus-local-agent-discovery'
const FILES = Object.freeze([
  ['local-pi-extension.ts', 'index.ts'],
  ['local-pi-monitor.cjs', 'monitor.cjs'],
  ['local-discovery-files.cjs', 'local-discovery-files.cjs'],
  ['local-terminal-focus.cjs', 'local-terminal-focus.cjs'],
  ['local-terminal-metadata.m', 'local-terminal-metadata.m']
])
const UUID = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
function sha(bytes) { return crypto.createHash('sha256').update(bytes).digest('hex') }
function extensionPaths(home) {
  const root = path.resolve(home, '.pi', 'agent', 'extensions')
  return { root, dir: path.join(root, EXTENSION_NAME), files: new Map(FILES.map(([, name]) => [name, path.join(root, EXTENSION_NAME, name)])) }
}
function ensurePiDirectories(home) {
  F.noSymlinkParents(home); F.ownedDir(home)
  let current = path.resolve(home)
  for (const segment of ['.pi', 'agent', 'extensions']) {
    current = path.join(current, segment)
    try { fs.mkdirSync(current, { mode: 0o700 }) } catch (error) { if (error.code !== 'EEXIST') throw error }
    const stat = fs.lstatSync(current)
    if (!stat.isDirectory() || stat.isSymbolicLink() || stat.uid !== F.UID() || (stat.mode & 0o022)) throw new Error('PI_MONITOR_UNSAFE_EXTENSION_DIRECTORY')
  }
  return current
}
function ownDirectory(dir) {
  const stat = fs.lstatSync(dir)
  if (!stat.isDirectory() || stat.isSymbolicLink() || stat.uid !== F.UID() || (stat.mode & 0o077)) throw new Error('PI_MONITOR_UNSAFE_EXTENSION_DIRECTORY')
  return stat
}
function validManifest(value) {
  return value && !Array.isArray(value) && value.version === 1 && value.extension === EXTENSION_NAME && value.phase === 'installed' &&
    Array.isArray(value.files) && [3, FILES.length].includes(value.files.length) && value.files.every((row, index) =>
      row && row.name === FILES[index][1] && typeof row.sha256 === 'string' && /^[a-f0-9]{64}$/.test(row.sha256))
}
function readManifest(p) {
  const value = F.readJson(p.piManifest, 16384, { missing: true })
  if (value === null) return null
  if (!validManifest(value)) throw new Error('PI_MONITOR_INVALID_MANIFEST')
  return value
}
function filesMatch(paths, manifest) {
  for (const row of manifest.files) {
    const bytes = F.readBytes(paths.files.get(row.name), 65536, { missing: true })
    if (bytes === null || sha(bytes) !== row.sha256) return false
  }
  return true
}
function monitorState({ home, epoch, enabled, workspaceBinding = false, terminalFocus = false }) {
  if (!UUID.test(epoch || '') || typeof enabled !== 'boolean' || typeof workspaceBinding !== 'boolean' || typeof terminalFocus !== 'boolean') throw new Error('PI_MONITOR_INVALID_CONSENT')
  const p = F.paths(home); F.prepare(p)
  F.writeJson(p.piMonitorState, { version: 1, enabled, authorizationEpoch: epoch,
    ...(workspaceBinding ? { workspaceBinding: true } : {}), ...(terminalFocus ? { terminalFocus: true } : {}) })
}
function installationStatus(home) {
  try {
    const p = F.paths(home), paths = extensionPaths(p.home)
    let manifest
    try { manifest = readManifest(p) } catch (error) { if (error.code !== 'ENOENT') throw error }
    if (!manifest) {
      F.noSymlinkParents(paths.root)
      try { fs.lstatSync(paths.dir); return 'conflict' } catch (error) { if (error.code !== 'ENOENT') throw error }
      return 'not_installed'
    }
    ownDirectory(paths.dir)
    if (!filesMatch(paths, manifest)) return 'conflict'
    const state = F.readJson(p.piMonitorState, 16384, { missing: true })
    return M.validState(state) && state.enabled ? 'installed' : 'not_installed'
  } catch (error) {
    return error.code === 'ENOENT' ? 'not_installed' : 'unavailable'
  }
}
function installMonitor({ home, epoch, workspaceBinding = false, terminalFocus = false, sourceDir = __dirname } = {}) {
  if (!UUID.test(epoch || '') || typeof workspaceBinding !== 'boolean' || typeof terminalFocus !== 'boolean') throw new Error('PI_MONITOR_INVALID_CONSENT')
  const p = F.paths(home); F.prepare(p)
  const manifest = readManifest(p), paths = extensionPaths(p.home)
  if (manifest) {
    ownDirectory(paths.dir)
    if (!filesMatch(paths, manifest)) throw new Error('PI_MONITOR_INSTALL_CONFLICT')
    const manifestHash = sha(F.readBytes(p.piManifest, 16384))
    monitorState({ home: p.home, epoch, enabled: false, workspaceBinding, terminalFocus })
    clearOwnedRecords(p)
    // Explicit native consent may upgrade only byte-verified Nexus-owned files, never user extensions.
    const updated = []
    try {
      const prepared = FILES.map(([source, name]) => ({ name,
        bytes: fs.readFileSync(path.join(sourceDir, source)),
        previous: F.readBytes(paths.files.get(name), 65536, { missing: true }) }))
      for (const row of prepared) {
        const hash = sha(row.bytes)
        F.atomicWrite(paths.files.get(row.name), row.bytes, { expected: row.previous === null ? null : sha(row.previous) })
        updated.push({ ...row, hash })
      }
      F.writeJson(p.piManifest, { ...manifest, files: updated.map(row => ({ name: row.name, sha256: row.hash })) }, { expected: manifestHash })
      return { status: 'installed', alreadyOwned: true }
    } catch (error) {
      for (const row of updated.reverse()) {
        try {
          if (row.previous === null) F.removeFile(paths.files.get(row.name), row.hash)
          else F.atomicWrite(paths.files.get(row.name), row.previous, { expected: row.hash })
        } catch {}
      }
      throw error
    }
  }
  ensurePiDirectories(p.home)
  let madeDirectory = false
  const createdFiles = []
  try {
    try { fs.lstatSync(paths.dir); throw new Error('PI_MONITOR_INSTALL_CONFLICT') }
    catch (error) { if (error.code !== 'ENOENT') throw error }
    fs.mkdirSync(paths.dir, { mode: 0o700 }); madeDirectory = true
    ownDirectory(paths.dir)
    const prepared = FILES.map(([sourceName, targetName]) => {
      const bytes = fs.readFileSync(path.join(sourceDir, sourceName))
      return { name: targetName, bytes, sha256: sha(bytes) }
    })
    for (const row of prepared) {
      F.atomicWrite(paths.files.get(row.name), row.bytes, { expected: null })
      createdFiles.push({ file: paths.files.get(row.name), hash: row.sha256 })
    }
    monitorState({ home: p.home, epoch, enabled: false, workspaceBinding, terminalFocus })
    F.writeJson(p.piManifest, { version: 1, extension: EXTENSION_NAME, phase: 'installed', files: prepared.map(({ name, sha256 }) => ({ name, sha256 })) }, { expected: null })
    return { status: 'installed', alreadyOwned: false }
  } catch (error) {
    for (const item of createdFiles) { try { F.removeFile(item.file, item.hash) } catch {} }
    if (madeDirectory) { try { fs.rmdirSync(paths.dir) } catch {} }
    throw error
  }
}
function clearOwnedRecords(p) {
  const names = fs.readdirSync(p.piSessions)
  if (names.length > M.MAX_SESSIONS) throw new Error('PI_MONITOR_REGISTRY_LIMIT')
  const owned = names.map(name => {
    if (!/^[a-f0-9]{64}\.json$/.test(name)) throw new Error('PI_MONITOR_INVALID_REGISTRY')
    const file = path.join(p.piSessions, name), bytes = F.readBytes(file, 16384), record = JSON.parse(bytes.toString('utf8'))
    if (!M.validRecord(record) || name !== F.sessionKey(record.sessionId, record.pid,
      record.processStartEpochSeconds, record.processStartNanos) + '.json') throw new Error('PI_MONITOR_INVALID_REGISTRY')
    return { file, hash: sha(bytes) }
  })
  for (const item of owned) F.removeFile(item.file, item.hash)
  return owned.length
}
function disableMonitor(home) {
  const p = F.paths(home)
  let state
  try { state = F.readJson(p.piMonitorState, 16384, { missing: true }) } catch { return false }
  if (state === null || !M.validState(state)) return false // Missing or invalid state is fail-closed in the extension.
  monitorState({ home: p.home, epoch: state.authorizationEpoch, enabled: false })
  return true
}
function uninstallMonitor({ home } = {}) {
  const p = F.paths(home), paths = extensionPaths(p.home)
  disableMonitor(p.home)
  let manifest
  try { manifest = readManifest(p) } catch (error) {
    if (error.code === 'ENOENT') return { status: 'not_installed', cleanupPending: false }
    return { status: 'uninstalled', cleanupPending: true }
  }
  if (!manifest) return { status: 'not_installed', cleanupPending: false }
  let cleanupPending = false
  for (const row of manifest.files) {
    const file = paths.files.get(row.name)
    try {
      const bytes = F.readBytes(file, 65536, { missing: true })
      if (bytes !== null && sha(bytes) === row.sha256) F.removeFile(file, row.sha256)
      else if (bytes !== null) cleanupPending = true
    } catch { cleanupPending = true }
  }
  if (!cleanupPending) {
    try { fs.rmdirSync(paths.dir) } catch (error) { if (error.code !== 'ENOENT' && error.code !== 'ENOTEMPTY') cleanupPending = true }
  }
  if (!cleanupPending) {
    try { clearOwnedRecords(p) } catch { cleanupPending = true }
  }
  if (!cleanupPending) {
    try { F.removeFile(p.piManifest) } catch { cleanupPending = true }
    try { F.removeFile(p.piMonitorState) } catch { cleanupPending = true }
  }
  return { status: 'uninstalled', cleanupPending }
}
module.exports = { EXTENSION_NAME, FILES, extensionPaths, installationStatus, installMonitor, monitorState,
  disableMonitor, uninstallMonitor, clearOwnedRecords, validManifest }
