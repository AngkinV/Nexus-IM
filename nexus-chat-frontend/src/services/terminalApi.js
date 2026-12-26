import { API_BASE_URL } from './runtimeConfig'
import { agentData } from './agentApi'
import { useUserStore } from '@/stores/user'

function secureApiBase(base) {
  const parsed = new URL(base, globalThis.location?.origin || 'http://localhost')
  const hostname = parsed.hostname.toLowerCase()
  const loopback = hostname === 'localhost' || hostname === '127.0.0.1' || hostname === '[::1]' || hostname === '::1'
  if (parsed.username || parsed.password || (parsed.protocol !== 'https:' && !(parsed.protocol === 'http:' && loopback))) {
    throw Object.assign(new Error('TERMINAL_INSECURE_API_ORIGIN'), { code: 'TERMINAL_INSECURE_API_ORIGIN' })
  }
  return base.endsWith('/') ? base.slice(0, -1) : base
}

function requestError(payload, response) {
  const reason = payload?.message || payload?.detail || `HTTP_${response.status}`
  return Object.assign(new Error(reason), { code: reason, status: response.status })
}

async function authenticatedResponse(path, { token, signal, method = 'GET', body } = {}) {
  if (!token) throw Object.assign(new Error('TERMINAL_SIGN_IN_REQUIRED'), { code: 'TERMINAL_SIGN_IN_REQUIRED' })
  const base = secureApiBase(API_BASE_URL)
  const response = await fetch(`${base}${path.startsWith('/api/') ? path.slice(4) : path}`, {
    method, signal, credentials: 'include', redirect: 'error',
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body)
  })
  const payload = await response.json().catch(() => null)
  return { response, payload }
}

// Every request captures the caller's account token. Never reread identity in an async interceptor.
export async function terminalRequest(path, options = {}) {
  const { response, payload } = await authenticatedResponse(path, options)
  if (!response.ok || payload?.code !== 'OK') throw requestError(payload, response)
  return payload.data
}

const DISCOVERY_STATUSES = new Set(['disabled', 'unavailable', 'degraded', 'ready', 'bridge_required',
  'authorization_required', 'bound_elsewhere', 'setup_required', 'revoked'])
const DISCOVERABLE_AGENT_KINDS = new Set(['claude-code', 'codex', 'pi-cli'])
const OBSERVED_SESSION_KINDS = new Map([['claude-code', 'claude-hook'], ['pi-cli', 'pi-monitor'], ['codex', 'codex-hook']])
const SESSION_START_SOURCES = new Set(['startup', 'resume', 'clear', 'compact', 'fork'])
const PI_TASK_STATES = new Set(['idle', 'running', 'aborted', 'ended'])
const PI_SESSION_EVENTS = new Set(['session_start', 'session_shutdown', 'agent_start', 'agent_settled',
  'turn_start', 'turn_end', 'tool_execution_start', 'tool_execution_update', 'tool_execution_end'])
const PI_START_REASONS = new Set(['startup', 'reload', 'new', 'resume', 'fork'])
const INSTANCE_ID = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const LOCAL_METADATA_PATH = value => typeof value === 'string' && value.startsWith('/') && value.length <= 4096 && !/[\x00-\x1f\x7f]/.test(value)
export const LOCAL_OBSERVATION_PRODUCT_IDS = Object.freeze(['claude-code', 'pi-cli', 'codex'])
export const LEGACY_LOCAL_OBSERVATION_PRODUCT_IDS = Object.freeze(['claude-code', 'pi-cli'])
const LOCAL_PRODUCT_ACTIONS = new Set(['getLocalAgentDiscoverySetup', 'authorizeLocalAgentDiscovery', 'revokeLocalAgentDiscovery'])

export function normalizeLocalObservationProducts(products) {
  if (!Array.isArray(products) || Object.getPrototypeOf(products) !== Array.prototype || products.length < 1 ||
      products.length > LOCAL_OBSERVATION_PRODUCT_IDS.length) {
    throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_PRODUCTS'), { code: 'TERMINAL_DISCOVERY_INVALID_PRODUCTS' })
  }
  const keys = Reflect.ownKeys(products)
  if (keys.length !== products.length + 1 || !keys.includes('length') ||
      keys.some(key => key !== 'length' && (typeof key !== 'string' || !/^(0|[1-2])$/.test(key)))) {
    throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_PRODUCTS'), { code: 'TERMINAL_DISCOVERY_INVALID_PRODUCTS' })
  }
  const selected = new Set()
  for (let index = 0; index < products.length; index++) {
    const descriptor = Object.getOwnPropertyDescriptor(products, String(index))
    if (!descriptor || !descriptor.enumerable || !Object.hasOwn(descriptor, 'value') ||
        typeof descriptor.value !== 'string' || !LOCAL_OBSERVATION_PRODUCT_IDS.includes(descriptor.value) || selected.has(descriptor.value)) {
      throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_PRODUCTS'), { code: 'TERMINAL_DISCOVERY_INVALID_PRODUCTS' })
    }
    selected.add(descriptor.value)
  }
  return LOCAL_OBSERVATION_PRODUCT_IDS.filter(product => selected.has(product))
}

// Installation is not consent. Use the native setup projection and the current account, not process guesses.
export function enabledLocalObservationProducts(setup, accountId) {
  if (!setup || setup.status !== 'ready' || setup.authorized !== true || setup.observationOnly !== true ||
      setup.nativeHelperStatus !== 'ready' ||
      accountId == null || setup.accountId !== String(accountId) || typeof setup.authorizationEpoch !== 'string' ||
      !INSTANCE_ID.test(setup.authorizationEpoch)) return []
  const selectedProducts = setup.selectedProducts === undefined
    ? new Set(LEGACY_LOCAL_OBSERVATION_PRODUCT_IDS)
    : (() => { try { return new Set(normalizeLocalObservationProducts(setup.selectedProducts)) } catch { return new Set() } })()
  return [['claude-code', 'claudeHookStatus'], ['pi-cli', 'piMonitorStatus'], ['codex', null]].filter(([kind, field]) => {
    const product = setup.products?.[kind]
    return selectedProducts.has(kind) && !Object.hasOwn(setup.installErrors || {}, kind) &&
      (field === null || setup[field] === 'installed') && product?.available === true && product.installed === true && product.status === 'installed'
  }).map(([kind]) => kind)
}

// Bare Java DTO delivered ONLY through the authorized native bridge. Processes are never sessions.
// Hook sessions are observation metadata, never projected into controllable Terminal TargetViews.
export function parseLocalAgentDiscoveryResponse(payload) {
  if (!payload || typeof payload !== 'object' || Array.isArray(payload) ||
      !DISCOVERY_STATUSES.has(payload.status) || !Array.isArray(payload.processes)) {
    throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_RESPONSE'), { code: 'TERMINAL_DISCOVERY_INVALID_RESPONSE' })
  }

  const accountDescriptor = Object.getOwnPropertyDescriptor(payload, 'accountId')
  if (accountDescriptor && (!accountDescriptor.enumerable || !Object.hasOwn(accountDescriptor, 'value'))) {
    throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_ACCOUNT'), { code: 'TERMINAL_DISCOVERY_INVALID_ACCOUNT' })
  }
  const accountId = accountDescriptor?.value
  if (accountId !== undefined && (typeof accountId !== 'string' || !/^[1-9][0-9]{0,18}$/.test(accountId))) {
    throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_ACCOUNT'), { code: 'TERMINAL_DISCOVERY_INVALID_ACCOUNT' })
  }
  const epochDescriptor = Object.getOwnPropertyDescriptor(payload, 'authorizationEpoch')
  if (epochDescriptor && (!epochDescriptor.enumerable || !Object.hasOwn(epochDescriptor, 'value'))) {
    throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_EPOCH'), { code: 'TERMINAL_DISCOVERY_INVALID_EPOCH' })
  }
  if (payload.authorizationEpoch != null &&
      (typeof payload.authorizationEpoch !== 'string' || !INSTANCE_ID.test(payload.authorizationEpoch))) {
    throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_EPOCH'), { code: 'TERMINAL_DISCOVERY_INVALID_EPOCH' })
  }
  const account = { ...(accountId === undefined ? {} : { accountId }), authorizationEpoch: payload.authorizationEpoch ?? null }
  if (payload.status !== 'ready' && payload.status !== 'degraded') {
    return { status: payload.status, ...account, processes: [], sessions: [] }
  }

  const processes = payload.processes.map(process => {
    if (!process || typeof process !== 'object' || Array.isArray(process) ||
        typeof process.id !== 'string' || !/^[1-9][0-9]*@[0-9]+\.[0-9]{1,9}$/.test(process.id) ||
        !DISCOVERABLE_AGENT_KINDS.has(process.agentKind) ||
        typeof process.processAlive !== 'boolean') {
      throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_PROCESS'), { code: 'TERMINAL_DISCOVERY_INVALID_PROCESS' })
    }
    return {
      id: process.id,
      agentKind: process.agentKind,
      status: process.processAlive ? 'online' : 'offline',
      taskState: 'unknown',
      sessionId: null, capabilities: [], processAlive: process.processAlive
    }
  })
  if (payload.sessions !== undefined && !Array.isArray(payload.sessions)) {
    throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_SESSION'), { code: 'TERMINAL_DISCOVERY_INVALID_SESSION' })
  }
  if (payload.observationErrors !== undefined && (!Array.isArray(payload.observationErrors) || payload.observationErrors.length > 64)) {
    throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_RESPONSE'), { code: 'TERMINAL_DISCOVERY_INVALID_RESPONSE' })
  }
  const observationErrors = (payload.observationErrors || []).map(error => {
    if (!error || typeof error !== 'object' || Array.isArray(error) || Object.keys(error).length !== 2 ||
        !Object.keys(error).every(key => key === 'agentKind' || key === 'code') ||
        !(OBSERVED_SESSION_KINDS.has(error.agentKind) && error.code === 'LOCAL_SESSION_IDENTITY_AMBIGUOUS' ||
          error.agentKind === 'pi-cli' && error.code === 'LOCAL_PI_REGISTRY_UNAVAILABLE' ||
          error.agentKind === 'claude-code' && ['LOCAL_CLAUDE_REGISTRY_UNAVAILABLE', 'LOCAL_CLAUDE_PROCESS_UNAVAILABLE'].includes(error.code) ||
          error.agentKind === 'codex' && ['LOCAL_CODEX_REGISTRY_UNAVAILABLE', 'LOCAL_CODEX_PROCESS_UNAVAILABLE',
            'LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED'].includes(error.code))) {
      throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_RESPONSE'), { code: 'TERMINAL_DISCOVERY_INVALID_RESPONSE' })
    }
    return { agentKind: error.agentKind, code: error.code }
  })
  const seen = new Set()
  const sessionIdentity = session => JSON.stringify([session?.agentKind, session?.sessionId, session?.instanceId, session?.lifecycleGeneration])
  const parseSession = session => {
    const kind = session?.agentKind, source = OBSERVED_SESSION_KINDS.get(kind)
    if (session?.authorizationEpoch != null && session.authorizationEpoch !== account.authorizationEpoch) {
      throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_SESSION'), { code: 'TERMINAL_DISCOVERY_INVALID_SESSION' })
    }
    const live = session?.lifecycle === 'live', ended = session?.lifecycle === 'ended'
    const legacyCodexEnd = kind === 'codex' && session?.lifecycle === 'unmatched' && session.event === 'SessionEnd' &&
      session.processAlive === false && session.processId == null && session.sessionId == null
    const piEvent = kind === 'pi-cli' && PI_SESSION_EVENTS.has(session?.event)
    const lifecycleHook = kind === 'claude-code' || kind === 'codex'
    const claudeEvent = lifecycleHook && ['SessionStart', 'SessionEnd'].includes(session?.event)
    const validStartSource = lifecycleHook
      ? SESSION_START_SOURCES.has(session?.startSource) || ((ended || legacyCodexEnd) && session?.event === 'SessionEnd' && session?.startSource === 'end')
      : kind === 'pi-cli' && (PI_START_REASONS.has(session?.startSource) || ended && session?.event === 'session_shutdown' && session?.startSource === 'unobserved')
    const validLifecycleEvent = ended
      ? (lifecycleHook ? session?.event === 'SessionEnd' : kind === 'pi-cli' && session?.event === 'session_shutdown')
      : (lifecycleHook ? session?.event === 'SessionStart' || legacyCodexEnd : kind === 'pi-cli' && session?.event !== 'session_shutdown')
    const instanceId = session?.instanceId
    const validTaskState = kind !== 'pi-cli' || (PI_TASK_STATES.has(session?.taskState) &&
      (session.event === 'session_start' ? session.taskState === 'idle'
        : session.event === 'session_shutdown' ? session.taskState === 'ended'
          : session.event === 'agent_settled' ? ['idle', 'aborted'].includes(session.taskState)
            : session.taskState === 'running'))
    if (!session || typeof session !== 'object' || Array.isArray(session) || !source || session.source !== source ||
        session.observationOnly !== true || typeof session.id !== 'string' || !/^[a-f0-9]{64}$/.test(session.id) || seen.has(sessionIdentity(session)) ||
        !['live', 'ended', 'unmatched'].includes(session.lifecycle) || !validLifecycleEvent || !validStartSource ||
        (lifecycleHook ? !claudeEvent : !piEvent) ||
        !Number.isSafeInteger(session.lifecycleGeneration) || session.lifecycleGeneration < 1 ||
        typeof instanceId !== 'string' || !INSTANCE_ID.test(instanceId) ||
        typeof session.startedAt !== 'string' || !Number.isFinite(Date.parse(session.startedAt)) ||
        typeof session.observedAt !== 'string' || !Number.isFinite(Date.parse(session.observedAt)) ||
        Date.parse(session.observedAt) < Date.parse(session.startedAt) || typeof session.taskState !== 'string' || !validTaskState ||
        (session.cwd != null && !LOCAL_METADATA_PATH(session.cwd)) ||
        (session.controllingTty != null && (typeof session.controllingTty !== 'string' || !/^\/dev\/ttys\d+$/.test(session.controllingTty))) ||
        (session.sessionFile != null && (kind !== 'pi-cli' || !LOCAL_METADATA_PATH(session.sessionFile) || !session.sessionFile.endsWith('.jsonl'))) ||
        !Array.isArray(session.capabilities) || session.capabilities.some(capability => typeof capability !== 'string') ||
        typeof session.processAlive !== 'boolean' ||
        (session.processId != null && (typeof session.processId !== 'string' || !/^[1-9][0-9]*@[0-9]+\.[0-9]{1,9}$/.test(session.processId))) ||
        (session.processAlive && (typeof session.processId !== 'string' ||
          !processes.some(p => p.id === session.processId && p.agentKind === kind && p.processAlive))) ||
        (session.sessionId != null && (typeof session.sessionId !== 'string' || !/^[A-Za-z0-9](?:[A-Za-z0-9_.:-]{0,158}[A-Za-z0-9])?$/.test(session.sessionId))) ||
        (live && (typeof session.sessionId !== 'string' ||
          !/^[A-Za-z0-9](?:[A-Za-z0-9_.:-]{0,158}[A-Za-z0-9])?$/.test(session.sessionId)))) {
      throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_SESSION'), { code: 'TERMINAL_DISCOVERY_INVALID_SESSION' })
    }
    seen.add(sessionIdentity(session))
    return { id: session.id, agentKind: kind, sessionId: session.sessionId,
      lifecycle: session.lifecycle, source, observationOnly: true, instanceId,
      lifecycleGeneration: session.lifecycleGeneration,
      processId: session.processId ?? null, processAlive: session.processAlive,
      event: session.event, startSource: session.startSource, startedAt: session.startedAt, observedAt: session.observedAt,
      cwd: session.cwd ?? null, sessionFile: session.sessionFile ?? null,
      controllingTty: session.controllingTty ?? null,
      ...(session.authorizationEpoch == null ? {} : { authorizationEpoch: session.authorizationEpoch }),
      taskState: session.taskState, capabilities: [...session.capabilities] }
  }
  const rows = payload.sessions || [], parsed = new Map(), ids = new Map()
  rows.forEach(session => ids.set(sessionIdentity(session), (ids.get(sessionIdentity(session)) || 0) + 1))
  rows.forEach((session, index) => {
    // Product-local schema failures never authorize that product or erase the valid sibling product.
    if (!OBSERVED_SESSION_KINDS.has(session?.agentKind)) {
      throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_SESSION'), { code: 'TERMINAL_DISCOVERY_INVALID_SESSION' })
    }
    try {
      if (ids.get(sessionIdentity(session)) !== 1) {
        throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_SESSION'), { code: 'TERMINAL_DISCOVERY_INVALID_SESSION' })
      }
      parsed.set(index, parseSession(session))
    } catch (error) {
      if (error.code !== 'TERMINAL_DISCOVERY_INVALID_SESSION') throw error
      observationErrors.push({ agentKind: session.agentKind, code: error.code })
    }
  })
  const sessions = [...parsed].sort(([first], [second]) => first - second).map(([, session]) => session)
  return { status: observationErrors.length ? 'degraded' : payload.status, ...account, processes, sessions, observationErrors }
}

async function nativeDiscoveryAction(action, { token, signal, products, workspaceBinding = false, terminalFocus = false } = {}) {
  if (!token) throw Object.assign(new Error('TERMINAL_SIGN_IN_REQUIRED'), { code: 'TERMINAL_SIGN_IN_REQUIRED' })
  if (signal?.aborted) throw new DOMException('Aborted', 'AbortError')
  if (action === 'authorizeLocalAgentDiscovery' && (typeof workspaceBinding !== 'boolean' || typeof terminalFocus !== 'boolean')) {
    throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_SCOPE'), { code: 'TERMINAL_DISCOVERY_INVALID_SCOPE' })
  }
  if (products !== undefined && !LOCAL_PRODUCT_ACTIONS.has(action)) {
    throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_PRODUCTS'), { code: 'TERMINAL_DISCOVERY_INVALID_PRODUCTS' })
  }
  const selectedProducts = products === undefined ? undefined : normalizeLocalObservationProducts(products)
  const bridge = globalThis.electronAPI
  if (!bridge || typeof bridge[action] !== 'function') return { status: 'bridge_required', authorized: false, processes: [], sessions: [], observationOnly: true }
  const result = action === 'authorizeLocalAgentDiscovery'
    ? await bridge[action](token, selectedProducts, workspaceBinding, terminalFocus)
    : selectedProducts === undefined ? await bridge[action](token) : await bridge[action](token, selectedProducts)
  if (signal?.aborted) throw new DOMException('Aborted', 'AbortError')
  return result
}

async function localAgentDiscoveryRequest(options = {}) {
  return parseLocalAgentDiscoveryResponse(await nativeDiscoveryAction('getLocalAgentProcesses', options))
}

export async function subscribeLocalAgentDiscovery({ token, signal, onChange } = {}) {
  if (!token) throw Object.assign(new Error('TERMINAL_SIGN_IN_REQUIRED'), { code: 'TERMINAL_SIGN_IN_REQUIRED' })
  const bridge = globalThis.electronAPI
  if (!bridge || typeof bridge.watchLocalAgentDiscovery !== 'function' ||
      typeof bridge.onLocalAgentDiscoveryChanged !== 'function' || typeof bridge.stopLocalAgentDiscoveryWatch !== 'function') return null
  if (signal?.aborted) throw new DOMException('Aborted', 'AbortError')
  let active = false, stopped = false, remoteStopped = false, sequence = -1, streamId = '', pending = []
  const deliver = payload => {
    if (stopped || !payload || typeof payload !== 'object' || typeof payload.streamId !== 'string' ||
        !/^[a-f0-9-]{36}$/.test(payload.streamId) || !Number.isSafeInteger(payload.sequence) || payload.sequence < 1) return
    if (!active) {
      pending.push(payload)
      if (pending.length > 16) pending = pending.slice(-16)
      return
    }
    if (payload.streamId !== streamId || payload.sequence <= sequence) return
    let update
    if (payload.snapshot) {
      try { update = { snapshot: parseLocalAgentDiscoveryResponse(payload.snapshot) } }
      catch { update = { resyncRequired: true } }
    } else if (payload.status === 'resync_required') update = { resyncRequired: true }
    else return
    sequence = payload.sequence
    onChange?.({ streamId, sequence, ...update })
  }
  const unlisten = bridge.onLocalAgentDiscoveryChanged(deliver)
  const stop = async () => {
    if (!stopped) {
      stopped = true; active = false; pending = []; unlisten()
      signal?.removeEventListener('abort', stop)
    }
    if (streamId && !remoteStopped) {
      remoteStopped = true
      try { await bridge.stopLocalAgentDiscoveryWatch(streamId) } catch {}
    }
  }
  signal?.addEventListener('abort', stop, { once: true })
  try {
    const result = await bridge.watchLocalAgentDiscovery(token)
    if (!result || typeof result.streamId !== 'string' || !/^[a-f0-9-]{36}$/.test(result.streamId) ||
        !Number.isSafeInteger(result.sequence) || result.sequence < 0 || typeof result.watchAvailable !== 'boolean') {
      throw Object.assign(new Error('TERMINAL_DISCOVERY_INVALID_STREAM'), { code: 'TERMINAL_DISCOVERY_INVALID_STREAM' })
    }
    streamId = result.streamId
    if (stopped || signal?.aborted) { await stop(); throw new DOMException('Aborted', 'AbortError') }
    sequence = result.sequence; active = true
    const initial = parseLocalAgentDiscoveryResponse(result.snapshot)
    const queued = pending.filter(item => item.streamId === streamId && item.sequence > sequence).sort((a, b) => a.sequence - b.sequence)
    pending = []
    for (const payload of queued) deliver(payload)
    return { streamId, sequence: result.sequence, snapshot: initial, watchAvailable: result.watchAvailable, stop }
  } catch (error) {
    await stop()
    throw error
  }
}

const target = id => `/api/terminal/targets/${encodeURIComponent(id)}`
export const terminalAPI = {
  hosts: options => terminalRequest('/api/terminal/hosts', options),
  register: (body, options) => terminalRequest('/api/terminal/hosts', { ...options, method: 'POST', body }),
  revokeHost: (id, options) => terminalRequest(`/api/terminal/hosts/${encodeURIComponent(id)}/revoke`, { ...options, method: 'POST', body: {} }),
  list: options => terminalRequest('/api/terminal/targets', options),
  detail: (id, options) => terminalRequest(target(id), options),
  events: (id, hostEpoch, instanceId, targetGeneration, cursorToken, options) => terminalRequest(`${target(id)}/events?hostEpoch=${encodeURIComponent(hostEpoch)}&instanceId=${encodeURIComponent(instanceId)}&targetGeneration=${targetGeneration}&cursor=${encodeURIComponent(cursorToken || '')}&limit=50`, options),
  receipts: (id, options) => terminalRequest(`${target(id)}/commands`, options),
  grant: (id, body, options) => terminalRequest(`${target(id)}/grant`, { ...options, method: 'POST', body }),
  revoke: (id, options) => terminalRequest(`${target(id)}/grant`, { ...options, method: 'DELETE' }),
  command: (id, body, options) => terminalRequest(`${target(id)}/commands`, { ...options, method: 'POST', body }),
  localProcesses: options => localAgentDiscoveryRequest(options),
  subscribeLocalAgentDiscovery,
  localDiscoverySetup: options => nativeDiscoveryAction('getLocalAgentDiscoverySetup', options),
  authorizeLocalDiscovery: options => nativeDiscoveryAction('authorizeLocalAgentDiscovery', options),
  revokeLocalDiscovery: options => nativeDiscoveryAction('revokeLocalAgentDiscovery', options),
  cancelLocalAgentSessionOpen: () => globalThis.electronAPI?.cancelLocalAgentSessionOpen?.(),
  openLocalAgentSession: async ({ token, session } = {}) => {
    if (!token) throw Object.assign(new Error('TERMINAL_SIGN_IN_REQUIRED'), { code: 'TERMINAL_SIGN_IN_REQUIRED' })
    const bridge = globalThis.electronAPI
    if (!bridge || typeof bridge.openLocalAgentSession !== 'function') {
      throw Object.assign(new Error('LOCAL_SESSION_BRIDGE_REQUIRED'), { code: 'LOCAL_SESSION_BRIDGE_REQUIRED' })
    }
    try { return await bridge.openLocalAgentSession(token, session) }
    catch (error) {
      // Electron prefixes IPC rejection messages; expose only the bridge's fixed diagnostic code.
      const code = String(error?.message || '').match(/\bLOCAL_(?:SESSION|BRIDGE)_[A-Z0-9_]+\b/)?.[0]
      if (!code) throw error
      throw Object.assign(new Error(code), { code })
    }
  }
}

// R naming is a DTO-only facade over H's one captured-token transport.
// R callers without an explicit token capture the same H Pinia account synchronously.
function terminalOptions(options = {}) {
  if (Object.hasOwn(options, 'token')) return options
  const captured = useUserStore().captureSession()
  if (!captured.token || captured.owner == null) {
    throw Object.assign(new Error('TERMINAL_SIGN_IN_REQUIRED'), { code: 'TERMINAL_SIGN_IN_REQUIRED' })
  }
  return { ...options, token: captured.token }
}
const terminalResponse = promise => promise.then(data => ({ data: { code: 'OK', data } }))
Object.assign(terminalAPI, {
  listHosts: options => terminalResponse(terminalAPI.hosts(terminalOptions(options))),
  listTargets: options => terminalResponse(terminalAPI.list(terminalOptions(options))),
  getTarget: (targetId, options) => terminalResponse(terminalAPI.detail(targetId, terminalOptions(options))),
  getTargetEvents: (targetId, options = {}) => {
    const captured = terminalOptions(options)
    const { hostEpoch, instanceId, targetGeneration, cursor = '', limit = 50 } = options
    return terminalResponse(terminalRequest(target(targetId) + '/events?hostEpoch=' + encodeURIComponent(hostEpoch) +
      '&instanceId=' + encodeURIComponent(instanceId) + '&targetGeneration=' + encodeURIComponent(targetGeneration) +
      '&cursor=' + encodeURIComponent(cursor) + '&limit=' + encodeURIComponent(limit), captured))
  }
})
export { agentData as terminalData }
