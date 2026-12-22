// Narrow native bridge: fixed loopback API and fixed metadata files; secrets never reach renderer.
const http = require('node:http')
const fs = require('node:fs')
const crypto = require('node:crypto')
const F = require('./local-discovery-files.cjs')
const I = require('./local-claude-install.cjs')
const P = require('./local-pi-install.cjs')
const C = require('./local-codex-consent.cjs')
const ORIGIN = 'nexus-local-agent://device'
const UUID = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const ROUTES = new Set(['/setup', '/authorization', '/authorization/revoke', '/processes'])
const PRODUCT_ORDER = Object.freeze(['claude-code', 'pi-cli', 'codex'])
const LEGACY_PRODUCTS = Object.freeze(['claude-code', 'pi-cli'])
const INSTALLABLE_PRODUCTS = Object.freeze(['claude-code', 'pi-cli'])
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
  if (products === undefined) return [...LEGACY_PRODUCTS]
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
function installStatuses(home, selectedProducts) {
  return {
    'claude-code': selectedProducts.includes('claude-code') ? I.installationStatus(home) : null,
    'pi-cli': selectedProducts.includes('pi-cli') ? P.installationStatus(home) : null
  }
}
function productProjection(kind, status) {
  if (kind === 'codex') {
    const consent = C.buildCodexConsentDescriptor({ selected: true })
    return { available: false, installed: false, status: 'unsupported', consentRequired: consent.requiresExplicitConsent,
      consentStatus: consent.status, installable: consent.installable, dryRun: consent.dryRun,
      requiresExplicitOptIn: consent.requiresExplicitOptIn, observationOnly: consent.observationOnly,
      capabilities: [...consent.capabilities], reason: 'local_installer_unavailable' }
  }
  const allowed = kind === 'claude-code'
    ? new Set(['installed', 'not_installed', 'unavailable', 'recovery_required'])
    : new Set(['installed', 'not_installed', 'unavailable', 'conflict'])
  if (!allowed.has(status)) throw new Error('LOCAL_BRIDGE_INVALID_PRODUCT_STATUS')
  const available = kind === 'claude-code'
    ? !['unavailable', 'recovery_required'].includes(status)
    : !['unavailable', 'conflict'].includes(status)
  return { available, installed: status === 'installed', status }
}
function setupProjection(value, hookStatus, piStatus, products) {
  const selectedProducts = normalizeProductSelection(products)
  if (!value || !['bridge_required', 'authorization_required', 'bound_elsewhere', 'ready', 'revoked'].includes(value.status) ||
      typeof value.accountId !== 'string' || !/^[1-9][0-9]{0,18}$/.test(value.accountId) || typeof value.authorized !== 'boolean' ||
      value.observationOnly !== true || (value.authorized && !UUID.test(value.authorizationEpoch))) throw new Error('LOCAL_BRIDGE_INVALID_RESPONSE')
  const statuses = { 'claude-code': hookStatus, 'pi-cli': piStatus }
  return { status: value.status, accountId: value.accountId, authorized: value.authorized,
    observationOnly: true, bridgeRequired: true,
    claudeHookStatus: selectedProducts.includes('claude-code') ? hookStatus : null,
    piMonitorStatus: selectedProducts.includes('pi-cli') ? piStatus : null,
    selectedProducts,
    products: Object.fromEntries(selectedProducts.map(kind => [kind, productProjection(kind, statuses[kind])])),
    authorizationEpoch: value.authorized ? value.authorizationEpoch : null }
}
function createLocalDiscoveryBridge({ home, execPath = process.execPath, request = requestLocal, confirm = async () => false, watchDirectory = fs.watch } = {}) {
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
    const selectedProducts = normalizeProductSelection(products)
    try { server() } catch (e) {
      if (e.code !== 'ENOENT') throw e
      // Metadata-free bootstrap publishes a same-user private file; it grants NOTHING.
      await request({ path: '/api/local-agent-discovery/setup', headers: { Authorization: 'Bearer ' + token, Origin: ORIGIN }, body: '' })
    }
    const statuses = installStatuses(home, selectedProducts)
    return setupProjection(await call('/setup', token), statuses['claude-code'], statuses['pi-cli'], selectedProducts)
  }
  function productError(kind, error) {
    const message = String(error?.message || '')
    const prefix = kind === 'claude-code' ? 'CLAUDE_HOOK_' : 'PI_MONITOR_'
    return new RegExp('^' + prefix + '[A-Z0-9_]+$').test(message) ? message : 'LOCAL_PRODUCT_INSTALL_FAILED'
  }
  function withInstallErrors(state, installErrors) {
    return Object.keys(installErrors).length ? { ...state, installErrors } : state
  }
  async function authorize(token, isCurrent = () => true, products) {
    if (Array.isArray(isCurrent) && products === undefined) { products = isCurrent; isCurrent = () => true }
    if (typeof isCurrent !== 'function') throw new Error('LOCAL_BRIDGE_INVALID_CALLER_CHECK')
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
      const installProducts = selectedProducts.filter(kind => before.products[kind].available && !before.products[kind].installed)
      const supportedProducts = selectedProducts.filter(kind => before.products[kind].available)
      const unsupportedProducts = selectedProducts.filter(kind => before.products[kind].status === 'unsupported')
      const unavailableProducts = selectedProducts.filter(kind => !before.products[kind].available && before.products[kind].status !== 'unsupported')
      const needsAuthorization = before.authorized !== true
      if (installProducts.length === 0 && (!needsAuthorization || supportedProducts.length === 0)) return before
      const consent = { version: 1, selectedProducts, installProducts, unsupportedProducts, unavailableProducts,
        observationOnly: true, scope: 'local-session-metadata' }
      if (!await confirm({ ...before, installProducts, consent }) || !isCurrent()) return { ...before, status: 'cancelled' }
      const epoch = before.authorized ? before.authorizationEpoch : crypto.randomUUID()
      const installedThisRequest = new Set()
      for (const kind of installProducts) {
        try {
          if (kind === 'claude-code') I.installHooks({ home, execPath, epoch })
          else if (kind === 'pi-cli') P.installMonitor({ home, epoch })
          installedThisRequest.add(kind)
        } catch (error) { installErrors[kind] = productError(kind, error) }
      }
      const candidates = supportedProducts.filter(kind => before.products[kind].installed || installedThisRequest.has(kind))
      if (!candidates.length) {
        const statuses = installStatuses(home, selectedProducts)
        return withInstallErrors(setupProjection(before, statuses['claude-code'], statuses['pi-cli'], selectedProducts), installErrors)
      }
      let after = before
      if (needsAuthorization) {
        after = await call('/authorization', token, 'POST', '{"confirmed":true}')
        granted = true
        const statuses = installStatuses(home, selectedProducts)
        const validated = setupProjection(after, statuses['claude-code'], statuses['pi-cli'], selectedProducts)
        if (!validated.authorized) throw new Error('LOCAL_BRIDGE_AUTHORIZATION_NOT_GRANTED')
      }
      if (!isCurrent()) throw new Error('LOCAL_BRIDGE_CALLER_CHANGED')
      for (const kind of candidates) {
        const productEpoch = before.authorized ? before.authorizationEpoch : after.authorizationEpoch
        try {
          if (kind === 'claude-code') I.hookState({ home, epoch: productEpoch, enabled: true })
          else if (kind === 'pi-cli') P.monitorState({ home, epoch: productEpoch, enabled: true })
          enabledProducts.add(kind)
        } catch (error) { installErrors[kind] = productError(kind, error) }
      }
      const statuses = installStatuses(home, selectedProducts)
      return withInstallErrors(setupProjection(after, statuses['claude-code'], statuses['pi-cli'], selectedProducts), installErrors)
    } catch (error) {
      if (granted && enabledProducts.size === 0) {
        try { await call('/authorization/revoke', token, 'POST', '{}') } catch {}
      }
      const message = String(error?.message || '')
      throw new Error(message.startsWith('LOCAL_') || message.startsWith('CLAUDE_') || message.startsWith('PI_MONITOR_') ? message : 'LOCAL_BRIDGE_SETUP_FAILED')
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
      } catch { cleanupPending = true }
      try {
        const removed = kind === 'claude-code' ? I.uninstallHooks({ home }) : kind === 'pi-cli' ? P.uninstallMonitor({ home }) : null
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
      return { ...setupProjection(result, statuses['claude-code'], statuses['pi-cli'], selectedProducts),
        localDisabled, cleanupPending, revokedProducts: selectedProducts }
    } catch {
      return { ...localRevocationProjection('revocation_pending', selectedProducts, statuses, cleanupPending),
        localDisabled, revokedProducts: selectedProducts }
    }
  }
  async function revoke(token, products) {
    tokenValue(token)
    const explicitProducts = products !== undefined
    const selectedProducts = normalizeProductSelection(products)
    if (operation) throw new Error('LOCAL_BRIDGE_SETUP_BUSY')
    operation = true
    try {
      if (explicitProducts) return await revokeSelected(token, selectedProducts)
      // Legacy calls revoke the account-wide grant and both legacy local monitors.
      try { I.disableHooks(home) } catch {}
      try { P.disableMonitor(home) } catch {}
      let result, failed = false
      try { result = await call('/authorization/revoke', token, 'POST', '{}') } catch { failed = true }
      let claudeRemoved = { status: 'unavailable', cleanupPending: true }
      let piRemoved = { status: 'unavailable', cleanupPending: true }
      try { claudeRemoved = I.uninstallHooks({ home }) } catch {}
      try { piRemoved = P.uninstallMonitor({ home }) } catch {}
      const cleanupPending = claudeRemoved.cleanupPending === true || piRemoved.cleanupPending === true
      const statuses = installStatuses(home, selectedProducts)
      if (failed) return { status: 'revocation_pending', authorized: false, observationOnly: true, localDisabled: true,
        claudeHookStatus: statuses['claude-code'], piMonitorStatus: statuses['pi-cli'],
        selectedProducts, products: Object.fromEntries(selectedProducts.map(kind => [kind, productProjection(kind, statuses[kind])])), cleanupPending }
      return { ...setupProjection(result, statuses['claude-code'], statuses['pi-cli'], selectedProducts), localDisabled: true, cleanupPending }
    } finally { operation = false }
  }
  async function processes(token) {
    const state = await setup(tokenValue(token))
    if (!state.authorized) return { status: state.status, accountId: state.accountId, processes: [], sessions: [] }
    if (!state.products['claude-code'].installed && !state.products['pi-cli'].installed) return { status: 'setup_required', accountId: state.accountId, processes: [], sessions: [] }
    return { ...await call('/processes', token), accountId: state.accountId }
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
  return Object.freeze({ setup, authorize, revoke, processes, watch })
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
