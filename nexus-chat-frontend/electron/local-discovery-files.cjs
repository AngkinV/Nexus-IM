// Fixed, app-owned files only. No renderer-supplied paths, symlinks, or permissive secrets.
const fs = require('node:fs')
const path = require('node:path')
const os = require('node:os')
const crypto = require('node:crypto')
const UID = () => { if (typeof process.getuid !== 'function') throw new Error('LOCAL_BRIDGE_UNSUPPORTED_OS'); return process.getuid() }
const digest = value => crypto.createHash('sha256').update(value).digest('hex')
const sessionKey = (sessionId, pid, seconds, nanos) => digest(sessionId + '\n' + pid + '\n' + seconds + (nanos === undefined ? '' : '.' + nanos))
const sameFileVersion = (before, after) => before.dev === after.dev && before.ino === after.ino &&
  before.ctimeNs === after.ctimeNs && before.birthtimeNs === after.birthtimeNs

function ownedDir(dir, { privateDir = false } = {}) {
  const s = fs.lstatSync(dir)
  if (!s.isDirectory() || s.isSymbolicLink() || s.uid !== UID() || (s.mode & (privateDir ? 0o077 : 0o022))) {
    throw new Error('LOCAL_BRIDGE_UNSAFE_DIRECTORY')
  }
  return s
}
function noSymlinkParents(dir) {
  let p = path.resolve(dir)
  for (;;) {
    const s = fs.lstatSync(p)
    if (!s.isDirectory() || s.isSymbolicLink()) throw new Error('LOCAL_BRIDGE_UNSAFE_DIRECTORY')
    if (p === path.dirname(p)) break
    p = path.dirname(p)
  }
}
function privateDir(dir) {
  noSymlinkParents(path.dirname(dir))
  try { fs.mkdirSync(dir, { mode: 0o700 }) } catch (e) { if (e.code !== 'EEXIST') throw e }
  ownedDir(dir, { privateDir: true })
  return dir
}
function paths(home = os.homedir()) {
  home = path.resolve(home)
  noSymlinkParents(home); ownedDir(home)
  const nexus = path.join(home, '.nexus'), root = path.join(nexus, 'local-agent-discovery')
  const claude = path.join(root, 'claude'), claudeSessions = path.join(claude, 'sessions')
  const pi = path.join(root, 'pi'), piSessions = path.join(pi, 'sessions')
  const codex = path.join(root, 'codex'), codexSessions = path.join(codex, 'sessions')
  return { home, nexus, root, native: path.join(root, 'native'), claude, sessions: claudeSessions, claudeSessions,
    pi, piSessions, piMonitorState: path.join(pi, 'monitor-state.json'), piManifest: path.join(pi, 'install.json'),
    codex, codexSessions, codexMonitorState: path.join(codex, 'monitor-state.json'), codexManifest: path.join(codex, 'install.json'),
    settingsDir: path.join(home, '.claude'), settings: path.join(home, '.claude', 'settings.json'), server: path.join(root, 'server.json'),
    device: path.join(root, 'device.json'), hookState: path.join(claude, 'hook-state.json'), manifest: path.join(claude, 'install.json') }
}
function prepare(p) {
  for (const dir of [p.nexus, p.root, p.native, p.claude, p.claudeSessions, p.pi, p.piSessions, p.codex, p.codexSessions]) privateDir(dir)
}
function readBytes(file, max = 16384, { missing = false, privateFile = true } = {}) {
  noSymlinkParents(path.dirname(file))
  let before
  try { before = fs.lstatSync(file) } catch (e) { if (missing && e.code === 'ENOENT') return null; throw e }
  if (!before.isFile() || before.isSymbolicLink() || before.uid !== UID() || before.nlink !== 1 ||
      before.size > max || (before.mode & (privateFile ? 0o077 : 0o022))) throw new Error('LOCAL_BRIDGE_UNSAFE_FILE')
  const fd = fs.openSync(file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW)
  try {
    const after = fs.fstatSync(fd)
    if (after.ino !== before.ino || after.dev !== before.dev || after.uid !== before.uid ||
        after.size !== before.size || after.nlink !== 1) throw new Error('LOCAL_BRIDGE_FILE_CHANGED')
    const data = Buffer.alloc(max + 1)
    let size = 0, count
    while (size < data.length && (count = fs.readSync(fd, data, size, data.length - size, null)) > 0) size += count
    if (size > max) throw new Error('LOCAL_BRIDGE_FILE_LIMIT')
    return data.subarray(0, size)
  } finally { fs.closeSync(fd) }
}
function readJson(file, max = 16384, options = {}) {
  const bytes = readBytes(file, max, options)
  if (bytes === null) return null
  try { return JSON.parse(bytes.toString('utf8')) } catch { throw new Error('LOCAL_BRIDGE_INVALID_JSON') }
}
function atomicWrite(file, bytes, { expected, privateFile = true } = {}) {
  bytes = Buffer.isBuffer(bytes) ? bytes : Buffer.from(bytes)
  noSymlinkParents(path.dirname(file)); ownedDir(path.dirname(file))
  const previous = readBytes(file, 1048576, { missing: true, privateFile })
  if (expected !== undefined && (previous === null ? null : digest(previous)) !== expected) throw new Error('LOCAL_BRIDGE_FILE_CHANGED')
  const mode = previous === null ? 0o600 : fs.lstatSync(file).mode & 0o777
  const temp = path.join(path.dirname(file), '.nexus-' + crypto.randomBytes(16).toString('hex') + '.tmp')
  let fd
  try {
    fd = fs.openSync(temp, fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_NOFOLLOW, mode)
    fs.writeFileSync(fd, bytes); fs.fsyncSync(fd); fs.closeSync(fd); fd = undefined
    const current = readBytes(file, 1048576, { missing: true, privateFile })
    if ((current === null ? null : digest(current)) !== (previous === null ? null : digest(previous))) throw new Error('LOCAL_BRIDGE_FILE_CHANGED')
    fs.renameSync(temp, file)
    const d = fs.openSync(path.dirname(file), fs.constants.O_RDONLY)
    try { fs.fsyncSync(d) } finally { fs.closeSync(d) }
  } finally {
    if (fd !== undefined) fs.closeSync(fd)
    try { fs.unlinkSync(temp) } catch (e) { if (e.code !== 'ENOENT') throw e }
  }
}
const writeJson = (file, object, options) => atomicWrite(file, JSON.stringify(object) + '\n', options)
function removeFile(file, expected) {
  const data = readBytes(file, 1048576, { missing: true })
  if (data === null) return
  if (expected !== undefined && digest(data) !== expected) throw new Error('LOCAL_BRIDGE_FILE_CHANGED')
  fs.unlinkSync(file)
}
function withLock(file, fn) {
  const fd = fs.openSync(file, fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_NOFOLLOW, 0o600)
  const s = fs.fstatSync(fd)
  try { return fn() } finally {
    fs.closeSync(fd)
    const current = fs.lstatSync(file)
    if (current.ino === s.ino && current.dev === s.dev) fs.unlinkSync(file)
  }
}
module.exports = { UID, digest, sessionKey, sameFileVersion, paths, prepare, ownedDir, noSymlinkParents, privateDir,
  readBytes, readJson, atomicWrite, writeJson, removeFile, withLock }
