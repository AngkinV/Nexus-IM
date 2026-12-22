const fs = require('node:fs')
const path = require('node:path')
const crypto = require('node:crypto')
const { execFileSync, spawn } = require('node:child_process')
const F = require('./local-discovery-files.cjs')
const PRODUCT_EXECUTABLES = Object.freeze({ 'claude-code': new Set(['claude']), codex: new Set(['codex']), 'pi-cli': new Set(['node', 'nodejs']) })

function parseProcessRow(raw) {
  const row = JSON.parse(raw)
  if (!row || !Number.isSafeInteger(row.pid) || row.pid <= 1 || !Number.isSafeInteger(row.parentPid) || row.parentPid < 1 ||
      !Number.isSafeInteger(row.uid) || row.uid < 0 || !Number.isSafeInteger(row.startEpochSeconds) || row.startEpochSeconds < 1 ||
      !Number.isSafeInteger(row.startNanos) || row.startNanos < 0 || row.startNanos >= 1000000000 || row.startNanos % 1000 !== 0 ||
      typeof row.executable !== 'string' || !row.executable || row.executable.length > 255 ||
      typeof row.executablePath !== 'string' || !path.isAbsolute(row.executablePath) || row.executablePath.length > 4096 ||
      /[\x00-\x1f\x7f]/.test(row.executablePath) ||
      (row.tty !== undefined && (typeof row.tty !== 'string' || !/^\/dev\/ttys\d+$/.test(row.tty))) ||
      Object.keys(row).some(key => !['pid', 'parentPid', 'uid', 'startEpochSeconds', 'startNanos', 'executable', 'executablePath', 'tty'].includes(key))) {
    throw new Error('LOCAL_SESSION_PROCESS_UNVERIFIED')
  }
  return row
}

function nativeExecutable(home) {
  const p = F.paths(home), executable = path.join(p.native, 'local-terminal-metadata'), manifestFile = path.join(p.native, 'local-terminal-metadata.json')
  const manifest = F.readJson(manifestFile)
  if (!manifest || manifest.version !== 1 || Object.keys(manifest).length !== 3 ||
      manifest.sourceHash !== F.digest(fs.readFileSync(path.join(__dirname, 'local-terminal-metadata.m'))) ||
      !/^[a-f0-9]{64}$/.test(manifest.binaryHash || '') || F.digest(F.readBytes(executable, 1048576)) !== manifest.binaryHash ||
      !(fs.lstatSync(executable).mode & 0o100)) throw new Error('LOCAL_SESSION_NATIVE_HELPER_UNAVAILABLE')
  return executable
}
function installationStatus(home) {
  try { nativeExecutable(home); return 'ready' }
  catch (error) { return error.code === 'ENOENT' ? 'install_required' : 'unavailable' }
}

function installNativeMetadata(home, execute = execFileSync) {
  if (process.platform !== 'darwin') throw new Error('LOCAL_SESSION_TERMINAL_UNSUPPORTED_PLATFORM')
  const p = F.paths(home); F.prepare(p)
  const source = fs.readFileSync(path.join(__dirname, 'local-terminal-metadata.m'))
  return F.withLock(path.join(p.native, 'local-terminal-metadata.lock'), () => {
    const manifestFile = path.join(p.native, 'local-terminal-metadata.json'), manifest = F.readJson(manifestFile, 16384, { missing: true })
    if (manifest !== null && (manifest.version !== 1 || Object.keys(manifest).length !== 3 ||
        typeof manifest.sourceHash !== 'string' || !/^[a-f0-9]{64}$/.test(manifest.sourceHash) ||
        typeof manifest.binaryHash !== 'string' || !/^[a-f0-9]{64}$/.test(manifest.binaryHash))) {
      throw new Error('LOCAL_SESSION_NATIVE_HELPER_CONFLICT')
    }
    if (manifest?.sourceHash === F.digest(source)) {
      try { return nativeExecutable(home) }
      catch (error) { if (error.code !== 'ENOENT') throw new Error('LOCAL_SESSION_NATIVE_HELPER_CONFLICT') }
    }
    const executable = path.join(p.native, 'local-terminal-metadata'), sourceFile = path.join(p.native, 'local-terminal-metadata.m')
    const previous = F.readBytes(executable, 1048576, { missing: true })
    if (previous !== null && (!manifest || F.digest(previous) !== manifest.binaryHash)) throw new Error('LOCAL_SESSION_NATIVE_HELPER_CONFLICT')
    F.atomicWrite(sourceFile, source)
    const infoFile = path.join(p.native, 'local-terminal-metadata-info.plist'), entitlementsFile = path.join(p.native, 'local-terminal-metadata-entitlements.plist')
    F.atomicWrite(infoFile, '<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>CFBundleIdentifier</key><string>com.nexus.chat.local-terminal-metadata</string><key>CFBundleName</key><string>Nexus Local Terminal</string><key>NSAppleEventsUsageDescription</key><string>Select and focus the existing Terminal tab for a locally authorized CLI session.</string></dict></plist>')
    F.atomicWrite(entitlementsFile, '<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>com.apple.security.automation.apple-events</key><true/></dict></plist>')
    const compiler = '/Library/Developer/CommandLineTools/usr/bin/clang'
    if (!fs.existsSync(compiler)) throw new Error('LOCAL_SESSION_NATIVE_HELPER_UNAVAILABLE')
    const output = path.join(p.native, '.nexus-native-' + crypto.randomUUID())
    try {
      execute(compiler, ['-fobjc-arc', '-O2', '-framework', 'AppKit', '-framework', 'ScriptingBridge', '-framework', 'Security', sourceFile,
        '-Xlinker', '-sectcreate', '-Xlinker', '__TEXT', '-Xlinker', '__info_plist', '-Xlinker', infoFile, '-o', output],
        { timeout: 15000, maxBuffer: 16384, stdio: ['ignore', 'ignore', 'pipe'], env: { PATH: '/usr/bin:/bin' } })
      fs.chmodSync(output, 0o700)
      execute('/usr/bin/codesign', ['--force', '--sign', '-', '--options', 'runtime', '--entitlements', entitlementsFile, output],
        { timeout: 5000, maxBuffer: 8192, stdio: ['ignore', 'ignore', 'pipe'], env: { PATH: '/usr/bin:/bin' } })
      const binary = F.readBytes(output, 1048576)
      F.atomicWrite(executable, binary, { expected: previous === null ? null : F.digest(previous) })
      fs.chmodSync(executable, 0o700)
      F.writeJson(manifestFile, { version: 1, sourceHash: F.digest(source), binaryHash: F.digest(binary) })
      return executable
    } catch { throw new Error('LOCAL_SESSION_NATIVE_HELPER_UNAVAILABLE') }
    finally {
      if (F.readBytes(output, 1048576, { missing: true, privateFile: false }) !== null) fs.unlinkSync(output)
    }
  })
}

function inspectProcess(pid, { home, includeTty = false, execute = execFileSync } = {}) {
  return parseProcessRow(execute(nativeExecutable(home), [includeTty ? 'terminal' : 'metadata', String(pid)],
    { encoding: 'utf8', timeout: 1000, maxBuffer: 4096, stdio: ['ignore', 'pipe', 'ignore'], env: { PATH: '/usr/bin:/bin' } }))
}
function readCodeDirectoryHash(executablePath, { home, execute = execFileSync } = {}) {
  const value = JSON.parse(execute(nativeExecutable(home), ['code-identity', executablePath],
    { encoding: 'utf8', timeout: 3000, maxBuffer: 4096, stdio: ['ignore', 'pipe', 'ignore'], env: { PATH: '/usr/bin:/bin' } }))
  if (!value || Object.keys(value).length !== 1 || typeof value.codeDirectoryHash !== 'string' ||
      !/^[a-f0-9]{40}$/.test(value.codeDirectoryHash)) throw new Error('CODEX_HOOK_VERSION_IDENTITY_UNVERIFIED')
  return value.codeDirectoryHash
}
function verifyLoadedCode({ home, processId, executablePath, codeDirectoryHash, execute = execFileSync }) {
  if (typeof processId !== 'string' || !/^[1-9][0-9]*@[0-9]+\.[0-9]{1,9}$/.test(processId) ||
      typeof codeDirectoryHash !== 'string' || !/^[a-f0-9]{40}$/.test(codeDirectoryHash)) {
    throw new Error('LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED')
  }
  const birth = processId.split(/[@.]/)
  const value = JSON.parse(execute(nativeExecutable(home), ['verify-code', ...birth, executablePath, codeDirectoryHash],
    { encoding: 'utf8', timeout: 3000, maxBuffer: 4096, stdio: ['ignore', 'pipe', 'ignore'], env: { PATH: '/usr/bin:/bin' } }))
  if (!value || Object.keys(value).length !== 1 || value.status !== 'verified_loaded_code') {
    throw new Error('LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED')
  }
}

function productAncestor(executable, { home, includeTty = false, hookPid = process.pid, readProcess = inspectProcess, uid = F.UID() } = {}) {
  const anchor = readProcess(hookPid, { home })
  if (anchor.pid !== hookPid || anchor.uid !== uid) return null
  const chain = [anchor], seen = new Set([anchor.pid])
  for (let pid = anchor.parentPid; chain.length < 10 && pid > 1;) {
    if (seen.has(pid)) return null
    seen.add(pid)
    const row = readProcess(pid, { home, includeTty })
    if (!row || row.pid !== pid || row.uid !== uid) return null
    chain.push(row)
    if (row.executable === executable) {
      // Re-read the anchored chain: a reparent or PID reuse during collection invalidates the association.
      const unchanged = chain.every(snapshot => {
        const current = readProcess(snapshot.pid, { home, includeTty: snapshot.pid !== hookPid && includeTty })
        return current.pid === snapshot.pid && current.parentPid === snapshot.parentPid && current.uid === snapshot.uid &&
          current.startEpochSeconds === snapshot.startEpochSeconds && current.startNanos === snapshot.startNanos &&
          current.executable === snapshot.executable && current.executablePath === snapshot.executablePath && current.tty === snapshot.tty
      })
      if (!unchanged) return null
      return { pid: row.pid, processStartEpochSeconds: row.startEpochSeconds, processStartNanos: row.startNanos,
        productExecutablePath: row.executablePath,
        eventStartedAtUs: anchor.startEpochSeconds * 1000000 + anchor.startNanos / 1000,
        ...(row.tty ? { controllingTty: row.tty } : {}) }
    }
    if (!['Electron', 'sh', 'bash', 'zsh', 'dash', 'fish', 'env'].includes(row.executable)) return null
    pid = row.parentPid
  }
  return null
}

async function focusExistingTerminal({ home, agentKind, processId, expectedTty, expectedExecutablePath, expectedCodeDirectoryHash, isCurrent = () => true, revalidate,
  execute = spawn, inspect = inspectProcess, uid = F.UID(), timers = { setTimeout, clearTimeout, setInterval, clearInterval } } = {}) {
  const expected = processId.split(/[@.]/)
  if (!isCurrent()) throw new Error('LOCAL_BRIDGE_CALLER_CHANGED')
  const processRow = inspect(Number(expected[0]), { home, includeTty: true })
  if (processRow.pid !== Number(expected[0]) || processRow.uid !== uid ||
      processRow.startEpochSeconds !== Number(expected[1]) || processRow.startNanos !== Number(expected[2]) ||
      (expectedExecutablePath !== undefined && processRow.executablePath !== expectedExecutablePath) ||
      processRow.tty !== expectedTty || !PRODUCT_EXECUTABLES[agentKind].has(processRow.executable)) throw new Error('LOCAL_SESSION_PROCESS_UNVERIFIED')
  if (!isCurrent()) throw new Error('LOCAL_BRIDGE_CALLER_CHANGED')
  let dispatched = false
  const outcome = await new Promise((resolve, reject) => {
    const child = execute(nativeExecutable(home), ['focus', agentKind, expected[0], expected[1], expected[2], expectedTty, processRow.executablePath, expectedCodeDirectoryHash || '-'],
      { stdio: ['pipe', 'pipe', 'ignore'], shell: false, env: { PATH: '/usr/bin:/bin' } })
    let buffer = '', size = 0, ready = false, result = '', failed = false
    const fail = code => {
      if (failed) return
      failed = true
      reject(new Error(dispatched ? 'LOCAL_SESSION_FOCUS_RESULT_UNKNOWN' : code))
      child.kill('SIGTERM')
    }
    const cancellation = timers.setInterval(() => {
      if (isCurrent()) return
      fail('LOCAL_BRIDGE_CALLER_CHANGED')
    }, 25)
    const timeout = timers.setTimeout(() => fail('LOCAL_SESSION_TERMINAL_OPEN_FAILED'), 20000)
    child.stdin.on('error', () => fail('LOCAL_SESSION_TERMINAL_OPEN_FAILED'))
    child.stdout.on('error', () => fail('LOCAL_SESSION_TERMINAL_OPEN_FAILED'))
    child.stdout.on('data', chunk => {
      if (failed) return
      size += chunk.length
      if (size > 4096) return fail('LOCAL_SESSION_TERMINAL_OPEN_FAILED')
      buffer += chunk.toString('utf8')
      for (;;) {
        const newline = buffer.indexOf('\n')
        if (newline < 0) return
        const line = buffer.slice(0, newline); buffer = buffer.slice(newline + 1)
        let message
        try {
          message = JSON.parse(line)
          if (!message || Object.keys(message).length !== 1 || typeof message.status !== 'string' ||
              !/^(focus_ready|focused_existing_terminal|LOCAL_(SESSION|BRIDGE)_[A-Z0-9_]+)$/.test(message.status)) throw new Error('invalid-response')
        } catch {
          return fail('LOCAL_SESSION_TERMINAL_OPEN_FAILED')
        }
        if (message.status !== 'focus_ready') {
          if (result) return fail('LOCAL_SESSION_TERMINAL_OPEN_FAILED')
          result = message.status
          continue
        }
        if (ready || result) return fail('LOCAL_SESSION_TERMINAL_OPEN_FAILED')
        ready = true
        Promise.resolve().then(revalidate).then(() => {
          if (failed || !isCurrent() || child.exitCode !== null || child.killed) throw new Error('LOCAL_BRIDGE_CALLER_CHANGED')
          dispatched = true
          child.stdin.end('focus\n')
        }).catch(error => fail(error.message))
      }
    })
    child.on('error', () => fail('LOCAL_SESSION_NATIVE_HELPER_UNAVAILABLE'))
    child.on('close', code => {
      timers.clearInterval(cancellation); timers.clearTimeout(timeout)
      if (failed) return
      if (code !== 0 || !result || (result === 'focused_existing_terminal' && (!ready || !dispatched))) {
        return fail('LOCAL_SESSION_TERMINAL_OPEN_FAILED')
      }
      resolve(result)
    })
  })
  if (!isCurrent()) throw new Error(dispatched ? 'LOCAL_SESSION_FOCUS_RESULT_UNKNOWN' : 'LOCAL_BRIDGE_CALLER_CHANGED')
  if (outcome !== 'focused_existing_terminal') throw new Error(/^LOCAL_(SESSION|BRIDGE)_[A-Z0-9_]+$/.test(outcome) ? outcome : 'LOCAL_SESSION_TERMINAL_OPEN_FAILED')
  return { status: 'focused_existing_terminal', agentKind, processId, originalProcessAttached: false }
}

module.exports = { parseProcessRow, nativeExecutable, installationStatus, installNativeMetadata, inspectProcess, readCodeDirectoryHash, verifyLoadedCode,
  productAncestor, focusExistingTerminal, PRODUCT_EXECUTABLES }
