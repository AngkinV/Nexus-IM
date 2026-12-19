import assert from 'node:assert/strict'
import { after, afterEach, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import { createPinia, setActivePinia } from 'pinia'
import { nextTick } from 'vue'

let server, terminalAPI, useUserStore, useExternalTerminalStore, originalApi
const storage = new Map()
const originalStorage = globalThis.localStorage

before(async () => {
  globalThis.localStorage = {
    getItem: key => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: key => storage.delete(key)
  }
  server = await createServer({
    cacheDir: process.env.NEXUS_TEST_CACHE_DIR,
    configFile: false,
    optimizeDeps: { noDiscovery: true },
    root: fileURLToPath(new URL('../../', import.meta.url)),
    resolve: { alias: { '@': fileURLToPath(new URL('../', import.meta.url)) } },
    server: { ws: false, middlewareMode: true, hmr: false, watch: null },
    logLevel: 'error'
  })
  ;({ terminalAPI } = await server.ssrLoadModule('/src/services/terminalApi.js'))
  ;({ useUserStore } = await server.ssrLoadModule('/src/stores/user.js'))
  ;({ useExternalTerminalStore } = await server.ssrLoadModule('/src/stores/externalTerminal.js'))
  originalApi = { ...terminalAPI }
})

after(async () => {
  await server?.close()
  globalThis.localStorage = originalStorage
})

beforeEach(() => {
  storage.clear()
  storage.set('token', 'terminal-test-token')
  storage.set('user', JSON.stringify({ id: 7, nickname: 'Tester' }))
  setActivePinia(createPinia())
})

afterEach(() => {
  Object.assign(terminalAPI, originalApi)
})

test('initial state reports zero online terminals and switches stay off', () => {
  const store = useExternalTerminalStore()
  assert.equal(store.serviceState, 'idle')
  assert.equal(store.onlineCount, 0)
  assert.equal(store.localConnected, false)
  assert.equal(store.claudeConnected, false)
  assert.equal(store.remoteConnected, false)
  assert.equal(store.localMonitorActive, false)
})

test('disabled (503) and unauthorized (401/403) backend states keep switches off and report truthfully', async () => {
  const disabledError = Object.assign(new Error('Terminal disabled'), {
    response: { status: 503, data: { code: 'TERMINAL_DISABLED', message: 'Terminal observation is disabled' } }
  })
  terminalAPI.listHosts = async () => { throw disabledError }
  terminalAPI.listTargets = async () => { throw disabledError }

  const store = useExternalTerminalStore()
  await store.refresh()

  assert.equal(store.serviceState, 'disabled')
  assert.equal(store.onlineCount, 0)
  assert.equal(store.localConnected, false)
  assert.equal(store.remoteConnected, false)

  const authError = Object.assign(new Error('Unauthorized'), {
    response: { status: 403, data: { message: 'Forbidden' } }
  })
  terminalAPI.listHosts = async () => { throw authError }
  terminalAPI.listTargets = async () => { throw authError }
  await store.refresh()
  assert.equal(store.serviceState, 'unauthorized')
})

test('groups dynamic arbitrary-count targets strictly by Java location (local vs remote) and rejects unsupported faking', async () => {
  terminalAPI.listHosts = async () => ({
    data: {
      code: 'OK',
      data: {
        hosts: [
          { hostId: 'h-local', name: 'macbook', location: 'local', connectionState: 'connected', hostEpoch: 'ep-L1', registered: true },
          { hostId: 'h-remote', name: 'build-box', location: 'remote', connectionState: 'connected', hostEpoch: 'ep-R1', registered: true }
        ]
      }
    }
  })
  terminalAPI.listTargets = async () => ({
    data: {
      code: 'OK',
      data: {
        targets: [
          { targetId: 't-1', hostId: 'h-local', hostName: 'macbook', location: 'local', kind: 'claude_code', name: 'Claude CLI', connectionState: 'disconnected', taskState: 'unsupported', unsupportedReason: 'Plain Claude Code CLI does not expose attach control' },
          { targetId: 't-2', hostId: 'h-local', hostName: 'macbook', location: 'local', kind: 'codex', name: 'Codex #1', connectionState: 'connected', taskState: 'running', hostEpoch: 'ep-L1', instanceId: 'i-2', targetGeneration: 1 },
          { targetId: 't-3', hostId: 'h-local', hostName: 'macbook', location: 'local', kind: 'gemini', name: 'Gemini #1', connectionState: 'connected', taskState: 'idle', hostEpoch: 'ep-L1', instanceId: 'i-3', targetGeneration: 1 },
          { targetId: 't-4', hostId: 'h-local', hostName: 'macbook', location: 'local', kind: 'opencode', name: 'OpenCode #1', connectionState: 'connected', taskState: 'idle', hostEpoch: 'ep-L1', instanceId: 'i-4', targetGeneration: 1 },
          { targetId: 't-5', hostId: 'h-remote', hostName: 'build-box', location: 'remote', kind: 'codex', name: 'Remote Codex', connectionState: 'connected', taskState: 'running', hostEpoch: 'ep-R1', instanceId: 'i-5', targetGeneration: 2 }
        ]
      }
    }
  })

  const store = useExternalTerminalStore()
  await store.refresh()

  assert.equal(store.serviceState, 'ready')
  // Dynamic count: 4 local targets (not hardcoded 3) and 1 remote target strictly by location.
  assert.equal(store.localTargets.length, 4)
  assert.equal(store.remoteTargets.length, 1)
  assert.equal(store.claudeConnected, false)
  assert.match(store.claudeUnsupportedReason, /attach control/i)
  assert.equal(store.localConnected, true)
  assert.equal(store.remoteConnected, true)
  assert.equal(store.onlineCount, 4)
  assert.equal(store.localMonitorActive, true)
})

test('switching targets clears prior events immediately and guards against late responses, targetGeneration bumps, and account switches', async () => {
  const targetA = { targetId: 't-a', hostId: 'h-remote', location: 'remote', kind: 'codex', name: 'Target A', connectionState: 'connected', taskState: 'running', hostEpoch: 'ep-1', instanceId: 'inst-a', targetGeneration: 1 }
  const targetB = { targetId: 't-b', hostId: 'h-remote', location: 'remote', kind: 'codex', name: 'Target B', connectionState: 'connected', taskState: 'running', hostEpoch: 'ep-1', instanceId: 'inst-b', targetGeneration: 4 }

  terminalAPI.listHosts = async () => ({ data: { code: 'OK', data: { hosts: [{ hostId: 'h-remote', location: 'remote', connectionState: 'connected', hostEpoch: 'ep-1', registered: true }] } } })
  terminalAPI.listTargets = async () => ({ data: { code: 'OK', data: { targets: [targetA, targetB] } } })

  const pendingA = Promise.withResolvers()
  terminalAPI.getTargetEvents = async (targetId, params) => {
    if (targetId === 't-a') return pendingA.promise
    assert.equal(targetId, 't-b')
    assert.equal(params.targetGeneration, 4)
    return {
      data: {
        code: 'OK',
        data: {
          targetId: 't-b', hostEpoch: 'ep-1', instanceId: 'inst-b', targetGeneration: 4,
          gap: false, hasMore: false, nextCursor: 'cur-b',
          events: [{ cursor: 20, sequence: 20, instanceId: 'inst-b', type: 'output', text: 'from B' }]
        }
      }
    }
  }

  const store = useExternalTerminalStore()
  await store.refresh()

  const loadA = store.loadTargetEvents(targetA)
  // Switch to B while A is still in flight; old content must clear and late A result must be ignored.
  const okB = await store.loadTargetEvents(targetB)
  assert.equal(okB, true)
  assert.equal(store.selectedTargetId, 't-b')
  assert.deepEqual(store.targetEvents.map(e => e.text), ['from B'])

  pendingA.resolve({
    data: {
      code: 'OK',
      data: {
        targetId: 't-a', hostEpoch: 'ep-1', instanceId: 'inst-a', targetGeneration: 1,
        gap: true, hasMore: false,
        events: [{ cursor: 1, sequence: 1, instanceId: 'inst-a', type: 'output', text: 'stale from A' }]
      }
    }
  })
  const okA = await loadA
  assert.equal(okA, false)
  assert.equal(store.selectedTargetId, 't-b')
  assert.deepEqual(store.targetEvents.map(e => e.text), ['from B'])

  // If refresh reports a newer targetGeneration for t-b, stale events must be purged.
  terminalAPI.listTargets = async () => ({
    data: { code: 'OK', data: { targets: [{ ...targetB, targetGeneration: 5 }] } }
  })
  await store.refresh()
  assert.equal(store.targetEvents.length, 0)
  assert.equal(store.eventsCursor, '')

  // Account switch clears all hosts, targets, selection, and events synchronously.
  const user = useUserStore()
  user.setUser({ id: 99, nickname: 'Other User' })
  await nextTick()
  assert.equal(store.targets.length, 0)
  assert.equal(store.hosts.length, 0)
  assert.equal(store.selectedTargetId, null)
  assert.equal(store.targetEvents.length, 0)
  assert.equal(store.serviceState, 'idle')
})
