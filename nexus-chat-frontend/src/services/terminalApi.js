import { API_BASE_URL } from './runtimeConfig'

function secureApiBase(base) {
  const parsed = new URL(base, globalThis.location?.origin || 'http://localhost')
  const hostname = parsed.hostname.toLowerCase()
  const loopback = hostname === 'localhost' || hostname === '127.0.0.1' || hostname === '[::1]' || hostname === '::1'
  if (parsed.username || parsed.password || (parsed.protocol !== 'https:' && !(parsed.protocol === 'http:' && loopback))) {
    throw Object.assign(new Error('TERMINAL_INSECURE_API_ORIGIN'), { code: 'TERMINAL_INSECURE_API_ORIGIN' })
  }
  return base.endsWith('/') ? base.slice(0, -1) : base
}

// Every request captures the caller's account token. Never reread identity in an async interceptor.
export async function terminalRequest(path, { token, signal, method = 'GET', body } = {}) {
  if (!token) throw Object.assign(new Error('TERMINAL_SIGN_IN_REQUIRED'), { code: 'TERMINAL_SIGN_IN_REQUIRED' })
  const base = secureApiBase(API_BASE_URL)
  const response = await fetch(`${base}${path.startsWith('/api/') ? path.slice(4) : path}`, {
    method, signal, credentials: 'include', redirect: 'error',
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body)
  })
  const envelope = await response.json().catch(() => null)
  if (!response.ok || envelope?.code !== 'OK') {
    const reason = envelope?.message || envelope?.detail || `HTTP_${response.status}`
    throw Object.assign(new Error(reason), { code: reason, status: response.status })
  }
  return envelope.data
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
  command: (id, body, options) => terminalRequest(`${target(id)}/commands`, { ...options, method: 'POST', body })
}
