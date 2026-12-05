// Explicit opt-in for a separate local stack; production/Electron do not use this.
export function resolveDevBackendUrls(enabled, apiValue, wsValue) {
  if (enabled === undefined || enabled === '' || enabled === 'false') {
    return { apiBaseUrl: 'http://127.0.0.1:8080/api', wsUrl: 'http://127.0.0.1:8080/ws', serverBaseUrl: 'http://127.0.0.1:8080' }
  }
  if (enabled !== 'true') throw new Error('VITE_DEV_LOOPBACK_PAIR must be true or false')
  function endpoint(value, path) {
    if (typeof value !== 'string' || !value || value !== value.trim()) throw new Error('Explicit DEV API/WS pair required')
    let url
    try { url = new URL(value) } catch { throw new Error('Invalid DEV loopback endpoint') }
    if (url.protocol !== 'http:' || !['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname)
        || url.username || url.password || url.search || url.hash || url.pathname !== path
        || value !== `${url.origin}${path}`) {
      throw new Error('DEV endpoints must be credential-free loopback HTTP /api and /ws')
    }
    return url
  }
  const api = endpoint(apiValue, '/api')
  const ws = endpoint(wsValue, '/ws')
  if (api.origin !== ws.origin) throw new Error('DEV API/WS must share an origin')
  return { apiBaseUrl: `${api.origin}/api`, wsUrl: `${ws.origin}/ws`, serverBaseUrl: api.origin }
}
