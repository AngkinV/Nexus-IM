// Narrow native bridge: fixed loopback API and fixed metadata files; secrets never reach renderer.
const http = require('node:http')
const fs = require('node:fs')
const path = require('node:path')
const os = require('node:os')
const crypto = require('node:crypto')
const { spawn } = require('node:child_process')
const F = require('./local-discovery-files.cjs')
const I = require('./local-claude-install.cjs')
const P = require('./local-pi-install.cjs')
const H = require('./local-claude-hook.cjs')
const M = require('./local-pi-monitor.cjs')
const D = require('./local-codex-install.cjs')
const CH = require('./local-codex-hook.cjs')
const T = require('./local-terminal-focus.cjs')
const ORIGIN = 'nexus-local-agent://device'
const UUID = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const ROUTES = new Set(['/setup', '/authorization', '/authorization/revoke', '/processes'])
const PRODUCT_ORDER = Object.freeze(['claude-code', 'pi-cli', 'codex'])
const INSTALLABLE_PRODUCTS = PRODUCT_ORDER
function tokenValue(token) {
  if (typeof token !== 'string' || token.length > 8192 || !/^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/.test(token)) throw new Error('LOCAL_SIGN_IN_REQUIRED')
  return token
}
function safeServer(server) {
  if (!server || server.version !== 1 || !UUID.test(server.serverInstanceId) ||
      !/^[a-f0-9]{64}$/.test(server.secret) ||
      !/^(\/[A-Za-z0-9_-]{1,64})*\/api\/local-agent-discovery$/.test(server.apiPrefix)) throw new Error('LOCAL_BRIDGE_INVALID_SERVER')
  return server
}
function proofHeaders(server, device, token, method, requestPath, body = '', { now = Date.now(), nonce = crypto.randomBytes(16).toString('hex') } = {}) {
  safeServer(server); tokenValue(token)
  if (!UUID.test(device)) throw new Error('LOCAL_BRIDGE_INVALID_DEVICE')
  const timestamp = String(now), authorization = 'Bearer ' + token
  const canonical = ['v1', server.serverInstanceId, device, timestamp, nonce, method, requestPath,
    F.digest(authorization), F.digest(body)].join('\n')
  return { Authorization: authorization, Origin: ORIGIN, 'Content-Type': 'application/json',
    'X-Nexus-Local-Instance': server.serverInstanceId, 'X-Nexus-Local-Device': device,
    'X-Nexus-Local-Timestamp': timestamp, 'X-Nexus-Local-Nonce': nonce,
    'X-Nexus-Local-Proof': crypto.createHmac('sha256', Buffer.from(server.secret, 'hex')).update(canonical).digest('hex') }
}
function requestLocal({ path, method = 'GET', headers, body = '' }) {
  // No env proxy, DNS, arbitrary URL, redirects, cookies, or remote Agent access.
  if (!/^(\/[A-Za-z0-9_-]{1,64})*\/api\/local-agent-discovery\/(setup|authorization|authorization\/revoke|processes)$/.test(path)) throw new Error('LOCAL_BRIDGE_INVALID_ROUTE')
  return new Promise((resolve, reject) => {
    const req = http.request({ hostname: '127.0.0.1', port: 8080, path, method, agent: false,
      headers: { ...headers, Host: '127.0.0.1:8080', 'Content-Length': Buffer.byteLength(body) }, timeout: 3000 }, res => {
      let size = 0, chunks = []
      res.on('data', chunk => { size += chunk.length; if (size > 131072) req.destroy(new Error('LOCAL_BRIDGE_RESPONSE_LIMIT')); else chunks.push(chunk) })
      res.on('error', () => reject(new Error('LOCAL_BRIDGE_UNAVAILABLE')))
      res.on('end', () => {
        if (size > 131072) return
        if (res.statusCode < 200 || res.statusCode >= 300) return reject(Object.assign(new Error('LOCAL_BRIDGE_REQUEST_DENIED'), { status: res.statusCode }))
        try { resolve(JSON.parse(Buffer.concat(chunks).toString('utf8'))) } catch { reject(new Error('LOCAL_BRIDGE_INVALID_RESPONSE')) }
      })
    })
    req.on('timeout', () => req.destroy(new Error('LOCAL_BRIDGE_TIMEOUT')))
    req.on('error', () => reject(new Error('LOCAL_BRIDGE_UNAVAILABLE')))
    req.end(body)
  })
}
function normalizeProductSelection(products) {
  if (products === undefined) return ['claude-code', 'pi-cli']
  if (!Array.isArray(products) || Object.getPrototypeOf(products) !== Array.prototype || products.length < 1 || products.length > PRODUCT_ORDER.length) {
    throw new Error('LOCAL_BRIDGE_INVALID_PRODUCTS')
  }
  const keys = Reflect.ownKeys(products)
  if (keys.length !== products.length + 1 || !keys.includes('length') ||
      keys.some(key => key !== 'length' && (typeof key !== 'string' || !/^(0|[1-2])$/.test(key)))) {
    throw new Error('LOCAL_BRIDGE_INVALID_PRODUCTS')
  }
  const selected = new Set()
  for (let index = 0; index < products.length; index++) {
    const descriptor = Object.getOwnPropertyDescriptor(products, String(index))
    if (!descriptor || !descriptor.enumerable || !Object.hasOwn(descriptor, 'value') ||
        typeof descriptor.value !== 'string' || !PRODUCT_ORDER.includes(descriptor.value) || selected.has(descriptor.value)) {
      throw new Error('LOCAL_BRIDGE_INVALID_PRODUCTS')
    }
    selected.add(descriptor.value)
  }
  return PRODUCT_ORDER.filter(product => selected.has(product))
}
function enabledProductStateForEpoch(home, kind, epoch) {
  if (!PRODUCT_ORDER.includes(kind) || !UUID.test(epoch || '')) return null
  const p = F.paths(home)
  const state = kind === 'claude-code' ? F.readJson(p.hookState, 16384, { missing: true })
    : kind === 'pi-cli' ? F.readJson(p.piMonitorState, 16384, { missing: true })
      : F.readJson(p.codexMonitorState, 16384, { missing: true })
  const valid = kind === 'claude-code' ? H.validState(state) : kind === 'pi-cli' ? M.validState(state) : CH.validState(state)
  return valid && state.enabled === true && state.authorizationEpoch === epoch ? state : null
}
function installStatuses(home, selectedProducts, authorizationEpoch) {
  const statuses = {
    'claude-code': selectedProducts.includes('claude-code') ? I.installationStatus(home) : null,
    'pi-cli': selectedProducts.includes('pi-cli') ? P.installationStatus(home) : null,
    codex: selectedProducts.includes('codex') ? D.installationStatus(home) : null
  }
  // A product's installed files are not an enabled grant under a different account epoch.
  if (authorizationEpoch !== undefined) for (const kind of selectedProducts) {
    if (statuses[kind] !== 'installed') continue
    try {
      if (!enabledProductStateForEpoch(home, kind, authorizationEpoch)) statuses[kind] = 'not_installed'
    } catch { statuses[kind] = 'unavailable' }
  }
  return statuses
}
function workspaceBindingFor(home, kind, epoch) {
  try { return enabledProductStateForEpoch(home, kind, epoch)?.workspaceBinding === true }
  catch { return false }
}
function terminalFocusFor(home, kind, epoch) {
  try { return enabledProductStateForEpoch(home, kind, epoch)?.terminalFocus === true }
  catch { return false }
}
function productProjection(kind, status, workspaceBinding = false, terminalFocus = false) {
  const allowed = kind === 'claude-code'
    ? new Set(['installed', 'not_installed', 'unavailable', 'recovery_required'])
    : kind === 'pi-cli' ? new Set(['installed', 'not_installed', 'unavailable', 'conflict'])
      : new Set(['installed', 'not_installed', 'unavailable', 'unsupported', 'version_identity_unverified'])
  if (!allowed.has(status)) throw new Error('LOCAL_BRIDGE_INVALID_PRODUCT_STATUS')
  const available = kind === 'claude-code'
    ? !['unavailable', 'recovery_required'].includes(status)
    : kind === 'pi-cli' ? !['unavailable', 'conflict'].includes(status) : !['unavailable', 'unsupported'].includes(status)
  return { available, installed: status === 'installed', status, workspaceBinding: status === 'installed' && workspaceBinding,
    terminalFocus: status === 'installed' && terminalFocus }
}
function setupProjection(value, hookStatus, piStatus, codexStatus, products, workspaceBindings = {}, terminalFocusBindings = {}) {
  const selectedProducts = normalizeProductSelection(products)
  if (!value || !['bridge_required', 'authorization_required', 'bound_elsewhere', 'ready', 'revoked'].includes(value.status) ||
      typeof value.accountId !== 'string' || !/^[1-9][0-9]{0,18}$/.test(value.accountId) || typeof value.authorized !== 'boolean' ||
      value.observationOnly !== true || (value.authorized && !UUID.test(value.authorizationEpoch))) throw new Error('LOCAL_BRIDGE_INVALID_RESPONSE')
  const statuses = { 'claude-code': hookStatus, 'pi-cli': piStatus, codex: codexStatus }
  return { status: value.status, accountId: value.accountId, authorized: value.authorized,
    observationOnly: true, bridgeRequired: true,
    claudeHookStatus: selectedProducts.includes('claude-code') ? hookStatus : null,
    piMonitorStatus: selectedProducts.includes('pi-cli') ? piStatus : null,
    selectedProducts,
    products: Object.fromEntries(selectedProducts.map(kind => [kind,
      productProjection(kind, statuses[kind], workspaceBindings[kind] === true, terminalFocusBindings[kind] === true)])),
    authorizationEpoch: value.authorized ? value.authorizationEpoch : null }
}
function createLocalDiscoveryBridge({ home = os.homedir(), execPath = process.execPath, request = requestLocal, confirm = async () => false,
  watchDirectory = fs.watch, execute = spawn, platform = process.platform, confirmOpen = async () => false,
  inspect = T.inspectProcess, prepareNative = T.installNativeMetadata, verifyCode = T.verifyLoadedCode,
  codexHome = process.env.CODEX_HOME || path.join(home, '.codex') } = {}) {
  let operation = false
  function server() { const p = F.paths(home); return safeServer(F.readJson(p.server)) }
  function device() {
    const p = F.paths(home); F.prepare(p)
    let d = F.readJson(p.device, 16384, { missing: true })
    if (!d) { d = { version: 1, deviceId: crypto.randomUUID() }; F.writeJson(p.device, d, { expected: null }) }
    if (d.version !== 1 || !UUID.test(d.deviceId)) throw new Error('LOCAL_BRIDGE_INVALID_DEVICE')
    return d.deviceId
  }
  async function call(route, token, method = 'GET', body = '') {
    if (!ROUTES.has(route)) throw new Error('LOCAL_BRIDGE_INVALID_ROUTE')
    const s = server(), requestPath = s.apiPrefix + route
    return request({ path: requestPath, method, headers: proofHeaders(s, device(), tokenValue(token), method, requestPath, body), body })
  }
  async function setup(token, products) {
    tokenValue(token)
    const selectedProducts = normalizeProductSelection(products === undefined ? [...PRODUCT_ORDER] : products)
    try { server() } catch (e) {
      if (e.code !== 'ENOENT') throw e
      // Metadata-free bootstrap publishes a same-user private file; it grants NOTHING.
      await request({ path: '/api/local-agent-discovery/setup', headers: { Authorization: 'Bearer ' + token, Origin: ORIGIN }, body: '' })
    }
    const value = await call('/setup', token)
    const statuses = installStatuses(home, selectedProducts, value.authorizationEpoch ?? null)
    const workspaceBindings = Object.fromEntries(selectedProducts.map(kind => [kind, workspaceBindingFor(home, kind, value.authorizationEpoch)]))
    const terminalFocusBindings = Object.fromEntries(selectedProducts.map(kind => [kind, terminalFocusFor(home, kind, value.authorizationEpoch)]))
    return { ...setupProjection(value, statuses['claude-code'], statuses['pi-cli'], statuses.codex, selectedProducts, workspaceBindings, terminalFocusBindings),
      nativeHelperStatus: platform === 'darwin' ? T.installationStatus(home) : 'unsupported_platform' }
  }
  function productError(kind, error) {
    const message = String(error?.message || '')
    const prefix = kind === 'claude-code' ? 'CLAUDE_HOOK_' : kind === 'pi-cli' ? 'PI_MONITOR_' : 'CODEX_HOOK_'
    return new RegExp('^' + prefix + '[A-Z0-9_]+$').test(message) || /^LOCAL_SESSION_[A-Z0-9_]+$/.test(message)
      ? message : 'LOCAL_PRODUCT_INSTALL_FAILED'
  }
  function withInstallErrors(state, installErrors) {
    return Object.keys(installErrors).length ? { ...state, installErrors } : state
  }
  async function authorize(token, isCurrent = () => true, products, workspaceBinding = false, terminalFocus = false) {
    if (Array.isArray(isCurrent) && products === undefined) { products = isCurrent; isCurrent = () => true }
    if (typeof isCurrent !== 'function' || typeof workspaceBinding !== 'boolean' || typeof terminalFocus !== 'boolean') throw new Error('LOCAL_BRIDGE_INVALID_CALLER_CHECK')
    const selectedProducts = normalizeProductSelection(products)
    tokenValue(token)
    if (operation) throw new Error('LOCAL_BRIDGE_SETUP_BUSY')
    operation = true
    let granted = false
    const enabledProducts = new Set(), installErrors = {}
    try {
      const before = await setup(token, selectedProducts)
      if (!isCurrent()) throw new Error('LOCAL_BRIDGE_CALLER_CHANGED')
      if (before.status === 'bound_elsewhere') return before
      const installProducts = selectedProducts.filter(kind => before.products[kind].available &&
        (!before.products[kind].installed || before.nativeHelperStatus !== 'ready'))
      const supportedProducts = selectedProducts.filter(kind => before.products[kind].available)
      const unsupportedProducts = selectedProducts.filter(kind => before.products[kind].status === 'unsupported')
      const unavailableProducts = selectedProducts.filter(kind => !before.products[kind].available && before.products[kind].status !== 'unsupported')
      const needsAuthorization = before.authorized !== true
      const workspaceBindingProducts = supportedProducts.filter(kind => before.products[kind].installed &&
        before.products[kind].workspaceBinding !== workspaceBinding)
      const terminalFocusProducts = supportedProducts.filter(kind => before.products[kind].installed &&
        before.products[kind].terminalFocus !== terminalFocus)
      if (installProducts.length === 0 && workspaceBindingProducts.length === 0 && terminalFocusProducts.length === 0 &&
          (!needsAuthorization || supportedProducts.length === 0)) return before
      const consent = { version: 1, selectedProducts, installProducts, workspaceBindingProducts, workspaceBinding,
        terminalFocus, terminalFocusProducts, codexHome: selectedProducts.includes('codex') ? codexHome : null,
        unsupportedProducts, unavailableProducts, observationOnly: true, scope: 'local-session-metadata' }
      if (!await confirm({ ...before, installProducts, consent }) || !isCurrent()) return { ...before, status: 'cancelled' }
      prepareNative(home)
      if (!isCurrent()) throw new Error('LOCAL_BRIDGE_CALLER_CHANGED')
      const epoch = before.authorized ? before.authorizationEpoch : crypto.randomUUID()
      const installedThisRequest = new Set()
      for (const kind of [...new Set([...installProducts, ...workspaceBindingProducts, ...terminalFocusProducts])]) {
        try {
          if (kind === 'claude-code') I.installHooks({ home, execPath, epoch, workspaceBinding, terminalFocus })
          else if (kind === 'pi-cli') P.installMonitor({ home, epoch, workspaceBinding, terminalFocus })
          else if (kind === 'codex') D.installHooks({ home, codexHome, execPath, epoch, workspaceBinding, terminalFocus })
          installedThisRequest.add(kind)
        } catch (error) { installErrors[kind] = productError(kind, error) }
      }
      const candidates = supportedProducts.filter(kind => !Object.hasOwn(installErrors, kind) &&
        (before.products[kind].installed || installedThisRequest.has(kind)))
      if (!candidates.length) return withInstallErrors(await setup(token, selectedProducts), installErrors)
      let after = before
      if (needsAuthorization) {
        after = await call('/authorization', token, 'POST', '{"confirmed":true}')
        granted = true
        const statuses = installStatuses(home, selectedProducts)
        const validated = setupProjection(after, statuses['claude-code'], statuses['pi-cli'], statuses.codex, selectedProducts)
        if (!validated.authorized || validated.accountId !== before.accountId) throw new Error('LOCAL_BRIDGE_AUTHORIZATION_NOT_GRANTED')
      }
      if (!isCurrent()) throw new Error('LOCAL_BRIDGE_CALLER_CHANGED')
      for (const kind of candidates) {
        const productEpoch = before.authorized ? before.authorizationEpoch : after.authorizationEpoch
        try {
          if (kind === 'claude-code') I.hookState({ home, epoch: productEpoch, enabled: true, workspaceBinding, terminalFocus })
          else if (kind === 'pi-cli') P.monitorState({ home, epoch: productEpoch, enabled: true, workspaceBinding, terminalFocus })
          else if (kind === 'codex') D.monitorState({ home, epoch: productEpoch, enabled: true, workspaceBinding, terminalFocus })
          enabledProducts.add(kind)
        } catch (error) { installErrors[kind] = productError(kind, error) }
      }
      if (granted && enabledProducts.size === 0) {
        await call('/authorization/revoke', token, 'POST', '{}')
        granted = false
      }
      // The response describes the current backend grant, not the pre-install setup snapshot.
      const finalState = await setup(token, selectedProducts)
      if (!isCurrent()) throw new Error('LOCAL_BRIDGE_CALLER_CHANGED')
      return withInstallErrors(finalState, installErrors)
    } catch (error) {
      if (!isCurrent()) for (const kind of enabledProducts) {
        if (kind === 'claude-code') I.disableHooks(home)
        if (kind === 'pi-cli') P.disableMonitor(home)
        if (kind === 'codex') D.disableMonitor(home)
      }
      if (granted && (enabledProducts.size === 0 || !isCurrent())) {
        try { await call('/authorization/revoke', token, 'POST', '{}') } catch {}
      }
      const message = String(error?.message || '')
      throw new Error(message.startsWith('LOCAL_') || message.startsWith('CLAUDE_') || message.startsWith('PI_MONITOR_') || message.startsWith('CODEX_') ? message : 'LOCAL_BRIDGE_SETUP_FAILED')
    } finally { operation = false }
  }
  function localRevocationProjection(status, selectedProducts, statuses, cleanupPending) {
    return { status, accountId: null, authorized: null, observationOnly: true, bridgeRequired: true,
      claudeHookStatus: selectedProducts.includes('claude-code') ? statuses['claude-code'] : null,
      piMonitorStatus: selectedProducts.includes('pi-cli') ? statuses['pi-cli'] : null,
      selectedProducts,
      products: Object.fromEntries(selectedProducts.map(kind => [kind, productProjection(kind, statuses[kind])])),
      authorizationEpoch: null, localDisabled: selectedProducts.some(kind => INSTALLABLE_PRODUCTS.includes(kind)),
      remoteAuthorization: 'unknown', cleanupPending }
  }
  async function revokeSelected(token, selectedProducts) {
    let cleanupPending = false
    for (const kind of selectedProducts) {
      try {
        if (kind === 'claude-code') I.disableHooks(home)
        else if (kind === 'pi-cli') P.disableMonitor(home)
        else if (kind === 'codex') D.disableMonitor(home)
      } catch { cleanupPending = true }
      try {
        const removed = kind === 'claude-code' ? I.uninstallHooks({ home }) : kind === 'pi-cli' ? P.uninstallMonitor({ home })
          : kind === 'codex' ? D.uninstallHooks({ home, codexHome }) : null
        cleanupPending ||= removed?.cleanupPending === true
      } catch { cleanupPending = true }
    }
    const statuses = installStatuses(home, selectedProducts)
    const localDisabled = selectedProducts.some(kind => INSTALLABLE_PRODUCTS.includes(kind))
    if (!INSTALLABLE_PRODUCTS.every(kind => selectedProducts.includes(kind))) {
      try {
        const state = await setup(token, selectedProducts)
        return { ...state, localDisabled, cleanupPending, revokedProducts: selectedProducts }
      } catch {
        return { ...localRevocationProjection('unavailable', selectedProducts, statuses, cleanupPending), revokedProducts: selectedProducts }
      }
    }
    try {
      const result = await call('/authorization/revoke', token, 'POST', '{}')
      return { ...setupProjection(result, statuses['claude-code'], statuses['pi-cli'], statuses.codex, selectedProducts),
        localDisabled, cleanupPending, revokedProducts: selectedProducts }
    } catch {
      return { ...localRevocationProjection('revocation_pending', selectedProducts, statuses, cleanupPending),
        localDisabled, revokedProducts: selectedProducts }
    }
  }
  async function revoke(token, products) {
    tokenValue(token)
    const explicitProducts = products !== undefined
    const selectedProducts = products === undefined ? [...PRODUCT_ORDER] : normalizeProductSelection(products)
    if (operation) throw new Error('LOCAL_BRIDGE_SETUP_BUSY')
    operation = true
    try {
      if (explicitProducts) return await revokeSelected(token, selectedProducts)
      // Legacy calls revoke the account-wide grant and both legacy local monitors.
      try { I.disableHooks(home) } catch {}
      try { P.disableMonitor(home) } catch {}
      try { D.disableMonitor(home) } catch {}
      let result, failed = false
      try { result = await call('/authorization/revoke', token, 'POST', '{}') } catch { failed = true }
      let claudeRemoved = { status: 'unavailable', cleanupPending: true }
      let piRemoved = { status: 'unavailable', cleanupPending: true }
      try { claudeRemoved = I.uninstallHooks({ home }) } catch {}
      try { piRemoved = P.uninstallMonitor({ home }) } catch {}
      let codexRemoved = { status: 'unavailable', cleanupPending: true }
      try { codexRemoved = D.uninstallHooks({ home, codexHome }) } catch {}
      const cleanupPending = claudeRemoved.cleanupPending === true || piRemoved.cleanupPending === true || codexRemoved.cleanupPending === true
      const statuses = installStatuses(home, selectedProducts)
      if (failed) return { status: 'revocation_pending', authorized: false, observationOnly: true, localDisabled: true,
        claudeHookStatus: statuses['claude-code'], piMonitorStatus: statuses['pi-cli'],
        selectedProducts, products: Object.fromEntries(selectedProducts.map(kind => [kind, productProjection(kind, statuses[kind])])), cleanupPending }
      return { ...setupProjection(result, statuses['claude-code'], statuses['pi-cli'], statuses.codex, selectedProducts), localDisabled: true, cleanupPending }
    } finally { operation = false }
  }
  async function processes(token) {
    const state = await setup(tokenValue(token))
    if (!state.authorized) return { status: state.status, accountId: state.accountId, authorizationEpoch: null, processes: [], sessions: [] }
    if (state.nativeHelperStatus !== 'ready' || !PRODUCT_ORDER.some(kind => state.products[kind].installed)) {
      return { status: 'setup_required', accountId: state.accountId, authorizationEpoch: state.authorizationEpoch, processes: [], sessions: [] }
    }
    const products = PRODUCT_ORDER.filter(kind => state.products[kind].installed)
    const snapshot = await call('/processes', token, 'POST', JSON.stringify({ products }))
    if (!snapshot || !Array.isArray(snapshot.processes) || !Array.isArray(snapshot.sessions)) throw new Error('LOCAL_BRIDGE_INVALID_RESPONSE')
    const after = await setup(token)
    if (!after.authorized || after.accountId !== state.accountId || after.authorizationEpoch !== state.authorizationEpoch) {
      return { status: 'authorization_required', accountId: state.accountId, authorizationEpoch: null, processes: [], sessions: [] }
    }
    const enabled = products.filter(kind => after.products[kind]?.installed === true)
    const codex = enabled.includes('codex') ? D.verifiedInstallation(home) : null
    let codexIdentityUnverified = false
    const sessions = snapshot.sessions.filter(row => row && enabled.includes(row.agentKind)).filter(row => {
      if (row.agentKind !== 'codex' || row.lifecycle !== 'live' || row.processAlive !== true) return true
      try { verifyCode({ home, processId: row.processId, executablePath: codex.executablePath, codeDirectoryHash: codex.codeDirectoryHash }) }
      catch { codexIdentityUnverified = true; return false }
      return true
    }).map(row => {
        const binding = after.products[row.agentKind].workspaceBinding === true
        const terminalFocus = after.products[row.agentKind].terminalFocus === true
        return { ...row, cwd: binding ? row.cwd ?? null : null, sessionFile: binding ? row.sessionFile ?? null : null,
          controllingTty: terminalFocus ? row.controllingTty ?? null : null }
    })
    const observationErrors = [...(snapshot.observationErrors || [])]
    if (codexIdentityUnverified) observationErrors.push({ agentKind: 'codex', code: 'LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED' })
    return { ...snapshot, status: codexIdentityUnverified ? 'degraded' : snapshot.status,
      processes: snapshot.processes.filter(row => row && enabled.includes(row.agentKind)), sessions, observationErrors,
      accountId: state.accountId, authorizationEpoch: state.authorizationEpoch }
  }
  function validateSessionIdentity(value) {
    const fields = ['id', 'agentKind', 'sessionId', 'instanceId', 'lifecycleGeneration', 'processId', 'processAlive',
      'lifecycle', 'event', 'startSource', 'startedAt', 'observedAt', 'taskState', 'cwd', 'sessionFile', 'controllingTty', 'accountId', 'authorizationEpoch']
    if (!value || typeof value !== 'object' || Array.isArray(value) ||
        Object.getPrototypeOf(value) !== Object.prototype || Object.keys(value).some(key => !fields.includes(key)) ||
        typeof value.accountId !== 'string' || !/^[1-9][0-9]{0,18}$/.test(value.accountId) ||
        !UUID.test(value.authorizationEpoch || '') ||
        !/^[a-f0-9]{64}$/.test(value.id || '') || !PRODUCT_ORDER.includes(value.agentKind) ||
        typeof value.sessionId !== 'string' || !/^[A-Za-z0-9](?:[A-Za-z0-9_.:-]{0,158}[A-Za-z0-9])?$/.test(value.sessionId) ||
        !UUID.test(value.instanceId || '') || !Number.isSafeInteger(value.lifecycleGeneration) || value.lifecycleGeneration < 1 ||
        typeof value.processId !== 'string' || !/^[1-9][0-9]*@[0-9]+\.[0-9]{1,9}$/.test(value.processId) || value.processAlive !== true || value.lifecycle !== 'live' ||
        typeof value.event !== 'string' || typeof value.startSource !== 'string' || typeof value.taskState !== 'string' ||
        typeof value.startedAt !== 'string' || !Number.isFinite(Date.parse(value.startedAt)) ||
        typeof value.observedAt !== 'string' || !Number.isFinite(Date.parse(value.observedAt)) ||
        Date.parse(value.observedAt) < Date.parse(value.startedAt) ||
        typeof value.cwd !== 'string' || value.cwd.length > 4096 || !value.cwd.startsWith('/') || /[\x00-\x1f\x7f]/.test(value.cwd) ||
        typeof value.controllingTty !== 'string' || !/^\/dev\/ttys\d+$/.test(value.controllingTty) ||
        (value.sessionFile != null && (value.agentKind !== 'pi-cli' || typeof value.sessionFile !== 'string' ||
          value.sessionFile.length > 4096 || /[\x00-\x1f\x7f]/.test(value.sessionFile) ||
          !value.sessionFile.startsWith('/') || !value.sessionFile.endsWith('.jsonl')))) {
      throw new Error('LOCAL_SESSION_IDENTITY_INVALID')
    }
    return value
  }
  function sameSessionIdentity(actual, expected) {
    return ['id', 'agentKind', 'sessionId', 'instanceId', 'lifecycleGeneration', 'processId', 'processAlive',
      'lifecycle', 'startedAt', 'cwd', 'controllingTty']
      .every(field => (actual[field] ?? null) === (expected[field] ?? null))
  }
  function verifiedSession(snapshot, expected) {
    if (!['ready', 'degraded'].includes(snapshot.status) || snapshot.accountId !== expected.accountId ||
        snapshot.authorizationEpoch !== expected.authorizationEpoch) throw new Error('LOCAL_SESSION_AUTHORIZATION_CHANGED')
    const matches = (snapshot.sessions || []).filter(session => session.agentKind === expected.agentKind &&
      session.sessionId === expected.sessionId && session.instanceId === expected.instanceId &&
      session.lifecycleGeneration === expected.lifecycleGeneration)
    const actual = matches.length === 1 ? matches[0] : null
    if (!actual && expected.agentKind === 'codex' && snapshot.observationErrors?.some(error =>
      error.agentKind === 'codex' && error.code === 'LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED')) {
      throw new Error('LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED')
    }
    if (!actual || actual.observationOnly !== true ||
        actual.source !== ({ 'claude-code': 'claude-hook', 'pi-cli': 'pi-monitor', codex: 'codex-hook' })[expected.agentKind] ||
        !sameSessionIdentity(actual, expected) ||
        snapshot.sessions.filter(row => row.agentKind === actual.agentKind && row.processId === actual.processId &&
          row.processAlive === true && row.lifecycle === 'live').length !== 1 ||
        !snapshot.processes?.some(row => row.id === actual.processId && row.agentKind === actual.agentKind && row.processAlive === true)) {
      throw new Error('LOCAL_SESSION_IDENTITY_CHANGED')
    }
    return actual
  }
  async function openSession(token, identity, isCurrent = () => true) {
    tokenValue(token)
    const expected = validateSessionIdentity(identity)
    if (typeof isCurrent !== 'function' || !isCurrent()) throw new Error('LOCAL_BRIDGE_CALLER_CHANGED')
    const before = await setup(token, [expected.agentKind])
    const product = before.products?.[expected.agentKind]
    if (platform !== 'darwin') throw new Error('LOCAL_SESSION_TERMINAL_UNSUPPORTED_PLATFORM')
    if (before.nativeHelperStatus !== 'ready') throw new Error('LOCAL_SESSION_NATIVE_HELPER_UNAVAILABLE')
    if (!before.authorized || before.status !== 'ready' || before.accountId !== expected.accountId ||
        before.authorizationEpoch !== expected.authorizationEpoch || !product?.installed) {
      throw new Error('LOCAL_SESSION_AUTHORIZATION_CHANGED')
    }
    if (product.workspaceBinding !== true) throw new Error('LOCAL_SESSION_WORKSPACE_CONSENT_REQUIRED')
    if (product.terminalFocus !== true) throw new Error('LOCAL_SESSION_TERMINAL_FOCUS_CONSENT_REQUIRED')
    const actualBefore = verifiedSession(await processes(token), expected)
    if (!isCurrent()) throw new Error('LOCAL_BRIDGE_CALLER_CHANGED')
    if (!await confirmOpen({ accountId: before.accountId, agentKind: actualBefore.agentKind,
      sessionId: actualBefore.sessionId, cwd: actualBefore.cwd, sessionFile: actualBefore.sessionFile,
      lifecycleGeneration: actualBefore.lifecycleGeneration, processId: actualBefore.processId })) {
      return { status: 'cancelled' }
    }
    if (!isCurrent()) throw new Error('LOCAL_BRIDGE_CALLER_CHANGED')
    // Confirmation does not authorize a stale identity: re-read Java's live snapshot after the dialog.
    const snapshot = await processes(token)
    const after = await setup(token, [expected.agentKind])
    if (!isCurrent() || snapshot.accountId !== before.accountId || snapshot.authorizationEpoch !== before.authorizationEpoch ||
        !after.authorized || after.accountId !== expected.accountId || after.authorizationEpoch !== before.authorizationEpoch ||
        after.products?.[expected.agentKind]?.installed !== true ||
        after.products?.[expected.agentKind]?.workspaceBinding !== true || after.products?.[expected.agentKind]?.terminalFocus !== true) {
      throw new Error('LOCAL_SESSION_AUTHORIZATION_CHANGED')
    }
    const actual = verifiedSession(snapshot, expected)
    if (!isCurrent()) throw new Error('LOCAL_BRIDGE_CALLER_CHANGED')
    const authorizedNow = () => {
      if (!isCurrent()) return false
      try {
        const state = enabledProductStateForEpoch(home, expected.agentKind, expected.authorizationEpoch)
        if (!state || state.terminalFocus !== true || state.workspaceBinding !== true) return false
        if (expected.agentKind === 'codex' && D.verifiedInstallation(home) === null) return false
        const published = server()
        if (published.owner !== expected.accountId || published.authorizationEpoch !== expected.authorizationEpoch) return false
        const birth = expected.processId.split('@')
        const start = birth[1].split('.')
        const p = F.paths(home)
        const directory = expected.agentKind === 'claude-code' ? p.claudeSessions : expected.agentKind === 'pi-cli' ? p.piSessions : p.codexSessions
        const record = F.readJson(path.join(directory, F.sessionKey(expected.sessionId, Number(birth[0]), Number(start[0]), Number(start[1])) + '.json'), 16384, { missing: true })
        const valid = expected.agentKind === 'claude-code' ? H.validRecord(record) : expected.agentKind === 'pi-cli' ? M.validRecord(record) : CH.validNativeRecord(record)
        return Boolean(valid && record.sessionId === expected.sessionId && record.authorizationEpoch === expected.authorizationEpoch && record.instanceId === expected.instanceId &&
          record.generation === expected.lifecycleGeneration && record.event !== 'SessionEnd' && record.event !== 'session_shutdown' &&
          record.pid === Number(birth[0]) && record.processStartEpochSeconds === Number(start[0]) && record.processStartNanos === Number(start[1]) &&
          record.firstSeenAtMs === Date.parse(expected.startedAt) && record.cwd === expected.cwd && record.controllingTty === expected.controllingTty)
      } catch { return false }
    }
    const revalidate = async () => {
      if (!authorizedNow()) throw new Error('LOCAL_SESSION_AUTHORIZATION_CHANGED')
      verifiedSession(await processes(token), expected)
      if (!authorizedNow()) throw new Error('LOCAL_SESSION_AUTHORIZATION_CHANGED')
    }
    const installation = actual.agentKind === 'codex' ? D.verifiedInstallation(home) : null
    if (actual.agentKind === 'codex' && installation === null) throw new Error('LOCAL_SESSION_PRODUCT_UNSUPPORTED')
    const focused = await T.focusExistingTerminal({ home, agentKind: actual.agentKind, processId: actual.processId, expectedTty: actual.controllingTty,
      expectedExecutablePath: installation === null ? undefined : installation.executablePath,
      expectedCodeDirectoryHash: installation === null ? undefined : installation.codeDirectoryHash,
      isCurrent: authorizedNow, revalidate, inspect, execute, platform })
    return { ...focused, sourceSessionId: actual.sessionId, instanceId: actual.instanceId,
      lifecycleGeneration: actual.lifecycleGeneration, accountId: expected.accountId, authorizationEpoch: expected.authorizationEpoch }
  }
  async function watch(token, onChange, isCurrent = () => true) {
    tokenValue(token)
    if (typeof onChange !== 'function') throw new Error('LOCAL_BRIDGE_INVALID_WATCHER')
    const initialSetup = await setup(token)
    const streamId = crypto.randomUUID()
    let sequence = 0, active = true, armed = false, reading = false, dirty = false, timer = null
    let lastSignature = ''
    const p = F.paths(home)
    const watchers = new Set(), watchPaths = []
    if (initialSetup.authorized && initialSetup.products['claude-code'].installed) watchPaths.push(p.claudeSessions)
    if (initialSetup.authorized && initialSetup.products['pi-cli'].installed) watchPaths.push(p.piSessions)
    if (initialSetup.authorized && initialSetup.products.codex.installed) watchPaths.push(p.codexSessions)
    const stop = () => {
      if (!active) return
      active = false; dirty = false
      if (timer) clearTimeout(timer)
      timer = null
      for (const watcher of watchers) { try { watcher.close() } catch {} }
      watchers.clear()
    }
    const schedule = () => {
      if (!active || !armed || reading || timer || !dirty) return
      timer = setTimeout(publish, 100)
      timer.unref?.()
    }
    const publish = async () => {
      timer = null
      if (!active || !armed || !isCurrent()) return stop()
      if (reading) { dirty = true; return }
      dirty = false; reading = true
      try {
        const snapshot = await processes(token)
        if (!active || !isCurrent()) return stop()
        const signature = JSON.stringify(snapshot)
        if (signature !== lastSignature) {
          lastSignature = signature
          onChange({ streamId, sequence: ++sequence, snapshot })
        }
      } catch {
        if (active && isCurrent()) onChange({ streamId, sequence: ++sequence, status: 'resync_required' })
      } finally {
        reading = false
        if (dirty) schedule()
      }
    }
    try {
      for (const directory of watchPaths) {
        try {
          const watcher = watchDirectory(directory, { persistent: false }, () => { dirty = true; schedule() })
          watchers.add(watcher)
          watcher.on('error', () => { try { watcher.close() } catch {}; watchers.delete(watcher); dirty = true; schedule() })
        } catch { /* Polling remains the fallback for this metadata source. */ }
      }
    } catch {}
    try {
      const snapshot = await processes(token)
      if (!active || !isCurrent()) { stop(); throw new Error('LOCAL_BRIDGE_CALLER_CHANGED') }
      lastSignature = JSON.stringify(snapshot)
      armed = true
      if (dirty) schedule()
      return { streamId, sequence, snapshot, watchAvailable: watchPaths.length > 0 && watchers.size === watchPaths.length, stop }
    } catch (error) { stop(); throw error }
  }
  return Object.freeze({ setup, authorize, revoke, processes, watch, openSession })
}
function validLocalDiscoverySender(event, window, { dev, devUrl, indexPath }) {
  const path = require('node:path'), { fileURLToPath } = require('node:url')
  const frame = event.senderFrame
  if (!window || window.isDestroyed() || event.sender !== window.webContents || !frame || frame.detached ||
      frame !== event.sender.mainFrame) return false
  try {
    const url = new URL(frame.url)
    if (url.username || url.password) return false
    if (dev) return url.origin === devUrl && frame.origin === devUrl
    return url.protocol === 'file:' && ['file://', 'null'].includes(frame.origin) &&
      path.resolve(fileURLToPath(url)) === path.resolve(indexPath)
  } catch { return false }
}
module.exports = { createLocalDiscoveryBridge, proofHeaders, requestLocal, safeServer, normalizeProductSelection, setupProjection, validLocalDiscoverySender, ORIGIN }
