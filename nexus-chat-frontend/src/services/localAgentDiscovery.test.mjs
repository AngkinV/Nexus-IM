import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { resolve, sep } from 'node:path'
import * as vue from 'vue'
import * as pinia from 'pinia'

const { setupProjection } = createRequire(import.meta.url)('../../electron/local-discovery-bridge.cjs')
const ALL_LOCAL_PRODUCTS = ['claude-code', 'pi-cli', 'codex']
const AUTHORIZATION_EPOCH = '55555555-5555-4555-8555-555555555555'
const fixtureSetup = (changes = {}, claudeStatus = 'installed', piStatus = 'installed', products = ALL_LOCAL_PRODUCTS) => setupProjection({
  status: 'ready', accountId: '41', authorized: true, observationOnly: true, authorizationEpoch: AUTHORIZATION_EPOCH, ...changes
}, claudeStatus, piStatus, products)

// Shared with LocalAgentDiscoveryWireContractTest, which compares the complete actual Jackson JSON tree.
// A current Java export takes precedence; without one, the same contract still runs (never silently skipped).
async function javaWireFixture() {
  const output = globalThis.process.env.NEXUS_JAVA_DISCOVERY_CONTRACT
  if (output) {
    const root = globalThis.process.env.NEXUS_TEST_ROOT, file = resolve(output)
    assert.ok(root && file.startsWith(resolve(root) + sep), 'Only the explicitly owned Java fixture may be read')
    return JSON.parse(await readFile(file, 'utf8'))
  }
  return JSON.parse(await readFile(new URL('../../../nexus-chat-backend/src/test/resources/local-agent-discovery/wire-contract.json', import.meta.url), 'utf8'))
}

async function api() {
  const source = await readFile(new URL('./terminalApi.js', import.meta.url), 'utf8')
  const isolated = source.replace("import { API_BASE_URL } from './runtimeConfig'", "const API_BASE_URL = 'http://127.0.0.1:8080/api'")
  assert.notEqual(source, isolated)
  return import('data:text/javascript;base64,' + Buffer.from(isolated).toString('base64'))
}
const process = { id: '120@1000.123000000', agentKind: 'claude-code', processAlive: true }
const session = { id: 'a'.repeat(64), agentKind: 'claude-code', sessionId: 'real-fixture-session', lifecycle: 'live',
  source: 'claude-hook', observationOnly: true, instanceId: '22222222-2222-4222-8222-222222222222', lifecycleGeneration: 1,
  processId: process.id, processAlive: true, event: 'SessionStart', startSource: 'startup',
  startedAt: '2026-12-16T01:00:00Z', observedAt: '2026-12-16T01:00:01Z', taskState: 'running', capabilities: ['send'] }
const snapshot = () => ({ status: 'ready', accountId: '41', processes: [process], sessions: [session] })

test('web without a trusted local bridge reports bridge_required, never generic localhost HTTP', async () => {
  const { terminalAPI } = await api()
  const bridge = globalThis.electronAPI, fetch = globalThis.fetch
  try {
    delete globalThis.electronAPI
    globalThis.fetch = () => { throw new Error('No local HTTP fallback allowed') }
    assert.deepEqual(await terminalAPI.localProcesses({ token: 'fixture.jwt.signature' }), { status: 'bridge_required', processes: [], sessions: [] })
    assert.equal((await terminalAPI.localDiscoverySetup({ token: 'fixture.jwt.signature' })).status, 'bridge_required')
    assert.equal((await terminalAPI.authorizeLocalDiscovery({ token: 'fixture.jwt.signature' })).status, 'bridge_required')
    await assert.rejects(terminalAPI.localProcesses({}), e => e.code === 'TERMINAL_SIGN_IN_REQUIRED')
  } finally { globalThis.electronAPI = bridge; globalThis.fetch = fetch }
})

test('native setup, authorize and revoke preserve token-only calls and forward strict product selections', async () => {
  const { terminalAPI, normalizeLocalObservationProducts } = await api(), previous = globalThis.electronAPI, calls = []
  const token = 'fixture.jwt.signature'
  const bridge = {
    getLocalAgentDiscoverySetup: (...args) => { calls.push(['setup', args]); return { status: 'ready' } },
    authorizeLocalAgentDiscovery: (...args) => { calls.push(['authorize', args]); return { status: 'ready' } },
    revokeLocalAgentDiscovery: (...args) => { calls.push(['revoke', args]); return { status: 'revoked' } }
  }
  try {
    globalThis.electronAPI = bridge
    await terminalAPI.localDiscoverySetup({ token })
    await terminalAPI.authorizeLocalDiscovery({ token })
    await terminalAPI.revokeLocalDiscovery({ token })
    await terminalAPI.localDiscoverySetup({ token, products: ['codex'] })
    const selected = Object.freeze(['pi-cli', 'claude-code'])
    await terminalAPI.authorizeLocalDiscovery({ token, products: selected })
    await terminalAPI.revokeLocalDiscovery({ token, products: ['claude-code'] })
    assert.deepEqual(calls, [
      ['setup', [token]], ['authorize', [token]], ['revoke', [token]],
      ['setup', [token, ['codex']]], ['authorize', [token, ['claude-code', 'pi-cli']]],
      ['revoke', [token, ['claude-code']]]
    ])
    assert.notEqual(calls[4][1][1], selected, 'IPC receives a normalized copy, never the caller array')
    assert.deepEqual(selected, ['pi-cli', 'claude-code'])
    let getterCalls = 0
    const accessor = ['pi-cli']
    Object.defineProperty(accessor, '0', { enumerable: true, get() { getterCalls++; return 'pi-cli' } })
    const invalid = [[], ['codex', 'codex'], ['other'], ['claude-code', 'other'], null, 'pi-cli',
      new Set(['pi-cli']), Array(1), Object.assign(['pi-cli'], { extra: true }),
      Object.assign(['pi-cli'], { [Symbol('extra')]: true }), new (class extends Array {})( 'pi-cli'), accessor]
    for (const products of invalid) {
      assert.throws(() => normalizeLocalObservationProducts(products), { code: 'TERMINAL_DISCOVERY_INVALID_PRODUCTS' })
      for (const action of ['localDiscoverySetup', 'authorizeLocalDiscovery', 'revokeLocalDiscovery']) {
        await assert.rejects(terminalAPI[action]({ token, products }), { code: 'TERMINAL_DISCOVERY_INVALID_PRODUCTS' })
      }
    }
    assert.equal(getterCalls, 0, 'Product validation never evaluates accessors')
    assert.equal(calls.length, 6, 'Invalid product sets never cross IPC')
    await assert.rejects(terminalAPI.localProcesses({ token, products: ['pi-cli'] }), { code: 'TERMINAL_DISCOVERY_INVALID_PRODUCTS' })
    assert.deepEqual(normalizeLocalObservationProducts(['codex', 'pi-cli', 'claude-code']), ALL_LOCAL_PRODUCTS)
  } finally { globalThis.electronAPI = previous }
})

test('only a genuine hook session with matched process enters metadata, never a controllable target', async () => {
  const { parseLocalAgentDiscoveryResponse } = await api()
  const value = parseLocalAgentDiscoveryResponse(snapshot())
  assert.equal(value.sessions[0].sessionId, 'real-fixture-session')
  assert.equal(value.sessions[0].taskState, 'unknown'); assert.deepEqual(value.sessions[0].capabilities, [])
  assert.equal(value.sessions[0].targetId, undefined); assert.equal(value.sessions[0].instanceId, session.instanceId)
  assert.equal(value.sessions[0].hookInstanceId, undefined)
  assert.equal(value.processes[0].sessionId, null)
  for (const changed of [{ source: 'guessed' }, { processId: 'unmatched' }, { sessionId: null }, { observationOnly: false },
    { instanceId: undefined, hookInstanceId: session.instanceId }, { startSource: 'end' }]) {
    assert.throws(() => parseLocalAgentDiscoveryResponse({ ...snapshot(), sessions: [{ ...session, ...changed }] }))
  }
  const ended = parseLocalAgentDiscoveryResponse({ ...snapshot(), sessions: [{ ...session, lifecycle: 'ended', event: 'SessionEnd', startSource: 'end', processAlive: false }] })
  assert.equal(ended.sessions[0].sessionId, null); assert.equal(ended.sessions[0].processAlive, false)
  assert.deepEqual(parseLocalAgentDiscoveryResponse({ ...snapshot(), status: 'authorization_required' }).sessions, [])
})

test('native completion after abort cannot deliver a stale metadata response', async () => {
  const { terminalAPI } = await api(), before = globalThis.electronAPI, controller = new AbortController()
  let resolve
  try {
    globalThis.electronAPI = { getLocalAgentProcesses: () => new Promise(r => { resolve = r }) }
    const request = terminalAPI.localProcesses({ token: 'fixture.jwt.signature', signal: controller.signal })
    controller.abort(); resolve(snapshot())
    await assert.rejects(request, e => e.name === 'AbortError')
  } finally { globalThis.electronAPI = before }
})

test('local watch subscribes before snapshot, delivers only ordered authorized snapshots, and unlistens on stop', async () => {
  const { subscribeLocalAgentDiscovery } = await api()
  const previous = globalThis.electronAPI, received = [], calls = []
  let listener
  const streamId = '11111111-1111-4111-8111-111111111111'
  const next = { ...snapshot(), sessions: [{ ...session, sessionId: 'next-real-session' }] }
  try {
    globalThis.electronAPI = {
      onLocalAgentDiscoveryChanged(handler) { calls.push('listen'); listener = handler; return () => calls.push('unlisten') },
      async watchLocalAgentDiscovery(token) {
        assert.equal(token, 'fixture.jwt.signature'); calls.push('watch')
        listener({ streamId, sequence: 1, snapshot: snapshot() }) // Races the initial invoke response.
        return { streamId, sequence: 0, snapshot: snapshot(), watchAvailable: true }
      },
      async stopLocalAgentDiscoveryWatch() { calls.push('stop') }
    }
    const stream = await subscribeLocalAgentDiscovery({ token: 'fixture.jwt.signature', onChange: event => received.push(event) })
    assert.equal(stream.snapshot.sessions[0].sessionId, session.sessionId)
    assert.deepEqual(calls.slice(0, 2), ['listen', 'watch'])
    assert.equal(received.length, 1); assert.equal(received[0].sequence, 1)
    assert.equal(received[0].snapshot.sessions[0].sessionId, session.sessionId)
    listener({ streamId, sequence: 1, snapshot: next })
    listener({ streamId, sequence: 2, snapshot: next })
    assert.equal(received.length, 2); assert.equal(received[1].sequence, 2)
    assert.equal(received[1].snapshot.sessions[0].sessionId, 'next-real-session')
    await stream.stop(); assert.ok(calls.includes('unlisten')); assert.ok(calls.includes('stop'))
  } finally { globalThis.electronAPI = previous }
})
async function storeFixture(overrides = {}) {
  const fixtureKey = '__nexusDiscoveryFixture' + Math.random().toString(16).slice(2)
  const user = vue.reactive({ currentUser: { id: 41 }, token: 'fixture.jwt.signature', revision: 1,
    captureSession() { return { owner: this.currentUser.id, token: this.token, revision: this.revision, storedToken: this.token, storedUser: this.currentUser.id } } })
  const calls = [], productCalls = []
  let setupState = fixtureSetup({ status: 'authorization_required', authorized: false }, 'not_installed', 'not_installed')
  const { subscribeLocalAgentDiscovery = async () => null, ...terminalOverrides } = overrides
  const discoveryAPI = await api()
  const terminalAPI = {
    localProcesses: async () => snapshot(),
    localDiscoverySetup: async options => { productCalls.push(['setup', options?.products]); return setupState },
    authorizeLocalDiscovery: async options => {
      calls.push('authorize'); productCalls.push(['authorize', options?.products]); setupState = fixtureSetup()
      return options?.products ? fixtureSetup({}, 'installed', 'installed', options.products) : setupState
    },
    revokeLocalDiscovery: async options => {
      calls.push('revoke'); productCalls.push(['revoke', options?.products])
      setupState = fixtureSetup({ status: 'revoked', authorized: false }, 'not_installed', 'not_installed')
      return setupState
    },
    list: async () => ({ targets: [] }), hosts: async () => ({ hosts: [] }), ...terminalOverrides
  }
  globalThis[fixtureKey] = { ...discoveryAPI, vue, pinia, user, terminalAPI, subscribeLocalAgentDiscovery }
  let source = await readFile(new URL('../stores/externalTerminal.js', import.meta.url), 'utf8')
  source = source.replace("import { defineStore } from 'pinia'", "const { defineStore } = globalThis['" + fixtureKey + "'].pinia")
    .replace("import { computed, onScopeDispose, ref, watch } from 'vue'", "const { computed, onScopeDispose, ref, watch } = globalThis['" + fixtureKey + "'].vue")
    .replace("import { useUserStore } from '@/stores/user'", "const useUserStore = () => globalThis['" + fixtureKey + "'].user")
    .replace(/import\s*\{([^}]+)\}\s*from\s*'@\/services\/terminalApi'/, (_, imports) => "const {" + imports + "} = globalThis['" + fixtureKey + "']")
    .replace("'@/components/agent/externalTerminalModel.mjs'", "'" + new URL('../components/agent/externalTerminalModel.mjs', import.meta.url).href + "'")
  pinia.setActivePinia(pinia.createPinia())
  const module = await import('data:text/javascript;base64,' + Buffer.from(source).toString('base64'))
  const scope = vue.effectScope(), store = scope.run(() => module.useExternalTerminalStore())
  return { store, user, calls, productCalls, close() { store.$dispose(); scope.stop(); delete globalThis[fixtureKey] } }
}

test('store one-time setup automatically refreshes real sessions without host/session registration', async () => {
  const f = await storeFixture()
  try {
    assert.equal(await f.store.setupLocalObservation(), true)
    assert.deepEqual(f.calls, ['authorize'])
    assert.equal(f.store.localLiveSessionCount, 1); assert.equal(f.store.localSessions[0].sessionId, session.sessionId)
    assert.deepEqual(f.store.targets, []); assert.equal(f.store.selected, null)
    assert.equal(await f.store.revokeLocalObservation(), true); assert.deepEqual(f.store.localSessions, [])
    assert.deepEqual(f.calls, ['authorize', 'revoke'])
    assert.deepEqual(f.productCalls, [
      ['authorize', undefined], ['setup', ALL_LOCAL_PRODUCTS], ['revoke', undefined], ['setup', ALL_LOCAL_PRODUCTS]
    ], 'Mutation calls remain token-only; all-products setup is a read-only projection')
  } finally { f.close() }
})

test('store forwards explicit Codex selection but keeps unsupported status out of installed and watched products', async () => {
  const selection = ['codex']
  const unsupported = fixtureSetup({ status: 'authorization_required', authorized: false }, 'not_installed', 'not_installed', selection)
  const fwd = {}
  const f = await storeFixture({
    authorizeLocalDiscovery: async options => { fwd.authorize = options.products; return unsupported },
    localDiscoverySetup: async options => { fwd.setup = options.products; return fixtureSetup({ status: 'authorization_required', authorized: false }, 'not_installed', 'not_installed') }
  })
  try {
    assert.equal(await f.store.setupLocalObservation(selection), false)
    assert.deepEqual(fwd.authorize, selection)
    assert.deepEqual(fwd.setup, ALL_LOCAL_PRODUCTS)
    assert.deepEqual(f.store.localSetup.selectedProducts, ALL_LOCAL_PRODUCTS)
    assert.equal(f.store.localSetup.products.codex.status, 'unsupported')
    assert.equal(f.store.localSetup.products.codex.installed, false)
    assert.deepEqual(f.store.localSessions, [])
    assert.deepEqual(f.store.targets, [])
  } finally { f.close() }
})

test('real terminalAPI and real store carry selected and legacy calls through synthetic native IPC', async () => {
  const { terminalAPI } = await api(), previous = globalThis.electronAPI, previousFetch = globalThis.fetch, calls = []
  let claude = 'not_installed', pi = 'not_installed', authorized = false, f
  const nativeState = products => fixtureSetup({ status: authorized ? 'ready' : 'authorization_required', authorized }, claude, pi, products)
  const selected = products => products || ['claude-code', 'pi-cli']
  try {
    globalThis.fetch = () => { throw new Error('No HTTP or remote fallback is permitted') }
    globalThis.electronAPI = {
      async getLocalAgentDiscoverySetup(...args) { calls.push(['setup', args]); return nativeState(selected(args[1])) },
      async authorizeLocalAgentDiscovery(...args) {
        calls.push(['authorize', args])
        const products = selected(args[1])
        if (products.includes('claude-code')) claude = 'installed'
        if (products.includes('pi-cli')) pi = 'installed'
        authorized ||= products.some(kind => kind !== 'codex')
        return nativeState(products)
      },
      async revokeLocalAgentDiscovery(...args) {
        calls.push(['revoke', args])
        const products = selected(args[1])
        if (products.includes('claude-code')) claude = 'not_installed'
        if (products.includes('pi-cli')) pi = 'not_installed'
        if (products.includes('claude-code') && products.includes('pi-cli')) authorized = false
        return { ...nativeState(products), status: authorized ? 'ready' : 'revoked', localDisabled: products.some(kind => kind !== 'codex'), cleanupPending: false }
      },
      async getLocalAgentProcesses(...args) {
        calls.push(['processes', args])
        return { ...snapshot(), processes: [process, piProcess], sessions: [
          ...(claude === 'installed' ? [session] : []), ...(pi === 'installed' ? [piSession] : [])
        ] }
      }
    }
    f = await storeFixture({ localDiscoverySetup: terminalAPI.localDiscoverySetup,
      authorizeLocalDiscovery: terminalAPI.authorizeLocalDiscovery, revokeLocalDiscovery: terminalAPI.revokeLocalDiscovery,
      localProcesses: terminalAPI.localProcesses })
    const token = f.user.token
    assert.equal(await f.store.setupLocalObservation(['codex', 'pi-cli']), true)
    assert.deepEqual(calls[0], ['authorize', [token, ['pi-cli', 'codex']]])
    assert.deepEqual(calls[1], ['setup', [token, ALL_LOCAL_PRODUCTS]])
    assert.deepEqual(calls[2], ['processes', [token]])
    assert.deepEqual(f.store.localSessions.map(row => row.agentKind), ['pi-cli'])
    assert.deepEqual(f.store.localSessions[0].capabilities, []); assert.equal(f.store.localSessions[0].observationOnly, true)
    assert.equal(f.store.localSetup.products.codex.status, 'unsupported')
    assert.equal(await f.store.revokeLocalObservation(['pi-cli']), true)
    assert.deepEqual(calls.find(call => call[0] === 'revoke'), ['revoke', [token, ['pi-cli']]])
    assert.deepEqual(f.store.localSessions, [])
    assert.equal(await f.store.setupLocalObservation(), true)
    assert.equal(await f.store.revokeLocalObservation(), true)
    assert.deepEqual(calls.filter(call => call[0] === 'authorize').at(-1), ['authorize', [token]])
    assert.deepEqual(calls.filter(call => call[0] === 'revoke').at(-1), ['revoke', [token]])
    assert.deepEqual(f.store.targets, []); assert.equal(f.store.selected, null)
  } finally { f?.close(); globalThis.electronAPI = previous; globalThis.fetch = previousFetch }
})

test('store rejects invalid explicit products before any bridge action or state change', async () => {
  const f = await storeFixture()
  try {
    for (const products of [[], ['pi-cli', 'pi-cli'], ['other'], null, 'codex', Array(1)]) {
      await assert.rejects(f.store.setupLocalObservation(products), { code: 'TERMINAL_DISCOVERY_INVALID_PRODUCTS' })
      await assert.rejects(f.store.revokeLocalObservation(products), { code: 'TERMINAL_DISCOVERY_INVALID_PRODUCTS' })
    }
    assert.deepEqual(f.calls, []); assert.deepEqual(f.productCalls, [])
    assert.equal(f.store.localSetupBusy, false); assert.equal(f.store.localSetup.status, 'idle')
  } finally { f.close() }
})

test('store preserves per-product install failures when rereading the full native projection', async () => {
  const selected = ['codex', 'pi-cli', 'claude-code'], requests = []
  const state = fixtureSetup({}, 'installed', 'not_installed')
  const f = await storeFixture({
    authorizeLocalDiscovery: async options => {
      requests.push(options.products)
      return { ...state, installErrors: { 'pi-cli': 'PI_MONITOR_FIXTURE_FAILURE' } }
    },
    localDiscoverySetup: async options => { requests.push(options.products); return state }
  })
  try {
    assert.equal(await f.store.setupLocalObservation(selected), true)
    assert.deepEqual(requests, [ALL_LOCAL_PRODUCTS, ALL_LOCAL_PRODUCTS])
    assert.deepEqual(selected, ['codex', 'pi-cli', 'claude-code'])
    assert.deepEqual(f.store.localProductAction.selectedProducts, ALL_LOCAL_PRODUCTS)
    assert.deepEqual(f.store.localProductAction.installErrors, { 'pi-cli': 'PI_MONITOR_FIXTURE_FAILURE' })
    assert.deepEqual(f.store.localSetup.installErrors, { 'pi-cli': 'PI_MONITOR_FIXTURE_FAILURE' })
    await f.store.refreshLocalSetup()
    assert.deepEqual(f.store.localSetup.installErrors, { 'pi-cli': 'PI_MONITOR_FIXTURE_FAILURE' })
    assert.deepEqual((await api()).enabledLocalObservationProducts(f.store.localSetup, 41), ['claude-code'])
    assert.equal(f.store.localSetup.products.codex.status, 'unsupported')
    assert.equal(f.store.localSessions[0].agentKind, 'claude-code'); assert.deepEqual(f.store.targets, [])
  } finally { f.close() }
})

test('a returned product error rejects even installed-looking metadata without hiding the sibling', async () => {
  const state = fixtureSetup(), mixed = (await api()).parseLocalAgentDiscoveryResponse({
    ...snapshot(), processes: [process, piProcess], sessions: [session, piSession]
  })
  const f = await storeFixture({ localDiscoverySetup: async () => state, localProcesses: async () => mixed,
    authorizeLocalDiscovery: async () => ({ ...state, installErrors: { 'pi-cli': 'PI_MONITOR_FIXTURE_FAILURE' } }) })
  try {
    await f.store.refreshLocalSetup(); await f.store.refreshLocalProcesses()
    assert.equal(await f.store.setupLocalObservation(['pi-cli']), false)
    assert.deepEqual((await api()).enabledLocalObservationProducts(f.store.localSetup, 41), ['claude-code'])
    assert.deepEqual(f.store.localSessions.map(row => row.agentKind), ['claude-code'])
    assert.equal(f.store.localSetup.products['pi-cli'].installed, true, 'Installation is not successful enablement')
    assert.deepEqual(f.store.targets, [])
  } finally { f.close() }
})

test('selected authorization and follow-up projection failures do not clear a previously authorized sibling', async () => {
  for (const failProjection of [false, true]) {
    let afterAuthorization = false, subscriptions = 0, stopped = 0
    const before = fixtureSetup({}, 'installed', 'not_installed')
    const f = await storeFixture({
      localDiscoverySetup: async () => {
        if (afterAuthorization && failProjection) throw new Error('fixture projection failure')
        return before
      },
      authorizeLocalDiscovery: async options => {
        afterAuthorization = true
        if (!failProjection) throw new Error('fixture authorization failure')
        return fixtureSetup({}, 'installed', 'installed', options.products)
      },
      subscribeLocalAgentDiscovery: async () => {
        subscriptions++
        return { streamId: PI_STREAM, sequence: 0, snapshot: snapshot(), watchAvailable: true, stop: async () => { stopped++ } }
      }
    })
    const stopObserve = f.store.observe()
    try {
      await f.store.refreshLocalSetup(); await vue.nextTick()
      assert.equal(await f.store.setupLocalObservation(['pi-cli']), false)
      assert.equal(subscriptions, 1); assert.equal(stopped, 0)
      assert.deepEqual(f.store.localSessions.map(row => row.agentKind), ['claude-code'])
      assert.deepEqual((await api()).enabledLocalObservationProducts(f.store.localSetup, 41), ['claude-code'])
      assert.equal(f.store.localProductAction.status, 'unavailable')
      assert.deepEqual(f.store.localProductAction.selectedProducts, ['pi-cli'])
      assert.deepEqual(f.store.targets, [])
    } finally { stopObserve(); f.close() }
  }
})

test('selected operations cannot borrow revoked, changed-epoch or later projection authority', async () => {
  for (const change of [{ authorized: false }, { authorizationEpoch: '77777777-7777-4777-8777-777777777777' },
    { authorized: false, fullAvailable: true }]) {
    let afterAuthorization = false, stopped = 0
    const { fullAvailable, ...authority } = change
    const before = fixtureSetup({}, 'installed', 'not_installed')
    const f = await storeFixture({
      localDiscoverySetup: async () => {
        if (!afterAuthorization) return before
        if (!fullAvailable) throw new Error('fixture full projection unavailable')
        return fixtureSetup()
      },
      authorizeLocalDiscovery: async () => {
        afterAuthorization = true
        return fixtureSetup({ status: authority.authorized === false ? 'authorization_required' : 'ready', ...authority },
          'not_installed', 'installed', ['pi-cli'])
      },
      subscribeLocalAgentDiscovery: async () => ({ streamId: PI_STREAM, sequence: 0,
        snapshot: snapshot(), watchAvailable: true, stop: async () => { stopped++ } })
    })
    const stopObserve = f.store.observe()
    try {
      await f.store.refreshLocalSetup(); await vue.nextTick()
      assert.equal(await f.store.setupLocalObservation(['pi-cli']), false)
      if (!fullAvailable) {
        assert.equal(stopped, 1)
        assert.deepEqual((await api()).enabledLocalObservationProducts(f.store.localSetup, 41), [])
        assert.deepEqual(f.store.localSessions, [])
      } else {
        assert.deepEqual((await api()).enabledLocalObservationProducts(f.store.localSetup, 41), ['claude-code', 'pi-cli'])
        assert.equal(f.store.localProductAction.authorized, false, 'A fresh projection is not consent success for the preceding operation')
      }
      assert.deepEqual(f.store.targets, [])
    } finally { stopObserve(); f.close() }
  }
})

test('account changes during follow-up setup or process reads clean up only the original selected authorization', async () => {
  for (const phase of ['setup', 'processes']) {
    let resolveRead
    const cleanups = [], state = fixtureSetup({}, 'not_installed', 'installed')
    const f = await storeFixture({
      authorizeLocalDiscovery: async () => fixtureSetup({}, 'not_installed', 'installed', ['pi-cli']),
      localDiscoverySetup: () => phase === 'setup' ? new Promise(resolve => { resolveRead = resolve }) : Promise.resolve(state),
      localProcesses: () => new Promise(resolve => { resolveRead = resolve }),
      revokeLocalDiscovery: async options => { cleanups.push(options); return { status: 'revoked' } }
    })
    try {
      const oldToken = f.user.token, pending = f.store.setupLocalObservation(['pi-cli'])
      await new Promise(resolve => setImmediate(resolve))
      assert.equal(typeof resolveRead, 'function', phase)
      f.user.currentUser.id = 42; f.user.token = 'other.jwt.signature'; f.user.revision++
      resolveRead(phase === 'setup' ? state : piSnapshot())
      assert.equal(await pending, false, phase)
      assert.deepEqual(cleanups, [{ token: oldToken, products: ['pi-cli'] }], phase)
      assert.deepEqual(f.store.localSessions, []); assert.equal(f.store.localSetup.status, 'idle')
    } finally { f.close() }
  }
})

test('Codex-only operations cannot inherit the sibling consent or disrupt its watch', async () => {
  const before = fixtureSetup({}, 'installed', 'not_installed'), selections = []
  let subscriptions = 0, stopped = 0
  const f = await storeFixture({ localDiscoverySetup: async () => before,
    authorizeLocalDiscovery: async options => {
      selections.push(['authorize', options.products])
      return fixtureSetup({}, 'installed', 'not_installed', options.products)
    },
    revokeLocalDiscovery: async options => {
      selections.push(['revoke', options.products])
      return { ...fixtureSetup({}, 'installed', 'not_installed', options.products), localDisabled: false, cleanupPending: false }
    },
    subscribeLocalAgentDiscovery: async () => {
      subscriptions++
      return { streamId: PI_STREAM, sequence: 0, snapshot: snapshot(), watchAvailable: true, stop: async () => { stopped++ } }
    } })
  const stopObserve = f.store.observe()
  try {
    await f.store.refreshLocalSetup(); await vue.nextTick()
    assert.equal(await f.store.setupLocalObservation(['codex']), false)
    assert.equal(await f.store.revokeLocalObservation(['codex']), false)
    assert.deepEqual(selections, [['authorize', ['codex']], ['revoke', ['codex']]])
    assert.equal(subscriptions, 1); assert.equal(stopped, 0)
    assert.equal(f.store.localSetup.products.codex.status, 'unsupported')
    assert.equal(f.store.localSetup.products.codex.consentStatus, 'consent_required')
    assert.equal(f.store.localSetup.products.codex.dryRun, true)
    assert.deepEqual(f.store.localSessions.map(row => row.agentKind), ['claude-code'])
    assert.deepEqual(f.store.targets, [])
  } finally { stopObserve(); f.close() }
})

test('legacy revoke keeps its proved revoked result when the optional full projection read fails', async () => {
  const revoked = fixtureSetup({ status: 'revoked', authorized: false }, 'not_installed', 'not_installed', ['claude-code', 'pi-cli'])
  const f = await storeFixture({ localDiscoverySetup: async () => { throw new Error('fixture setup unavailable') },
    revokeLocalDiscovery: async options => { assert.equal(Object.hasOwn(options, 'products'), false); return revoked } })
  try {
    await f.store.refreshLocalProcesses()
    assert.equal(await f.store.revokeLocalObservation(), true)
    assert.equal(f.store.localSetup.status, 'revoked'); assert.equal(f.store.localSetup.authorized, false)
    assert.deepEqual(f.store.localSessions, []); assert.deepEqual(f.store.localProcesses, [])
  } finally { f.close() }
})

test('full revoke remains fail-closed across stale setup reads and Codex-only consent projections', async () => {
  let state = fixtureSetup(), subscriptions = 0
  const f = await storeFixture({
    localDiscoverySetup: async () => state,
    localProcesses: async () => piSnapshot(),
    revokeLocalDiscovery: async () => ({ ...fixtureSetup(), status: 'revocation_pending', authorized: false,
      authorizationEpoch: null, localDisabled: true }),
    authorizeLocalDiscovery: async options => fixtureSetup({}, 'not_installed', 'installed', options.products),
    subscribeLocalAgentDiscovery: async () => {
      subscriptions++
      return { streamId: PI_STREAM, sequence: 0, snapshot: piSnapshot(), watchAvailable: true, stop: async () => {} }
    }
  })
  const stopObserve = f.store.observe()
  try {
    await f.store.refreshLocalSetup(); await vue.nextTick()
    assert.equal(subscriptions, 1)
    assert.equal(await f.store.revokeLocalObservation(), false)
    await f.store.refreshLocalSetup()
    assert.equal(f.store.localSetup.status, 'revocation_pending')
    assert.equal(f.store.localSetup.authorized, false)
    assert.deepEqual(f.store.localSessions, []); assert.equal(subscriptions, 1)
    assert.equal(await f.store.setupLocalObservation(['codex']), false)
    assert.equal(f.store.localSetup.status, 'revocation_pending'); assert.equal(subscriptions, 1)
    state = fixtureSetup({}, 'not_installed', 'installed')
    assert.equal(await f.store.setupLocalObservation(['pi-cli']), true)
    assert.equal(subscriptions, 2)
    assert.deepEqual(f.store.localSessions.map(row => row.agentKind), ['pi-cli'])
    assert.deepEqual(f.store.targets, [])
  } finally { stopObserve(); f.close() }
})

test('cleanup-pending selected revoke is not success and required-registry status remains fail-closed', async () => {
  const mixed = (await api()).parseLocalAgentDiscoveryResponse({
    ...snapshot(), processes: [process, piProcess], sessions: [session, piSession]
  })
  let afterRevoke = false, discovery = mixed
  const f = await storeFixture({
    localDiscoverySetup: async () => fixtureSetup({}, afterRevoke ? 'not_installed' : 'installed', 'installed'),
    localProcesses: async () => discovery,
    revokeLocalDiscovery: async options => {
      afterRevoke = true
      return { ...fixtureSetup({}, 'not_installed', 'installed', options.products), localDisabled: true, cleanupPending: true }
    }
  })
  try {
    await f.store.refreshLocalSetup(); await f.store.refreshLocalProcesses()
    assert.equal(await f.store.revokeLocalObservation(['claude-code']), false)
    assert.equal(f.store.localProductAction.cleanupPending, true)
    assert.deepEqual(f.store.localSessions.map(row => row.agentKind), ['pi-cli'])
    discovery = (await api()).parseLocalAgentDiscoveryResponse({ ...mixed, status: 'setup_required' })
    await f.store.refreshLocalProcesses()
    assert.equal(f.store.localDiscovery.status, 'setup_required'); assert.deepEqual(f.store.localSessions, [])
    assert.deepEqual(f.store.targets, [])
  } finally { f.close() }
})

test('late selected authorization cleanup keeps its original account token and product set', async () => {
  let resolveAuthorization
  const cleanups = []
  const f = await storeFixture({
    authorizeLocalDiscovery: () => new Promise(resolve => { resolveAuthorization = resolve }),
    revokeLocalDiscovery: async options => { cleanups.push(options); return { status: 'revoked' } }
  })
  try {
    const oldToken = f.user.token, pending = f.store.setupLocalObservation(['pi-cli'])
    f.user.currentUser.id = 42; f.user.token = 'other.jwt.signature'; f.user.revision++
    resolveAuthorization(fixtureSetup({}, 'not_installed', 'installed', ['pi-cli']))
    assert.equal(await pending, false)
    assert.deepEqual(cleanups, [{ token: oldToken, products: ['pi-cli'] }])
    assert.deepEqual(f.store.localSessions, []); assert.deepEqual(f.store.targets, [])
    assert.equal(f.store.localSetup.status, 'idle')
  } finally { f.close() }
})

test('store revokes only the selected product and rebinds watch directories without clearing the sibling', async () => {
  const mixed = (await api()).parseLocalAgentDiscoveryResponse({
    ...snapshot(), processes: [process, piProcess], sessions: [session, piSession]
  })
  let setupState = fixtureSetup(), revokedSelection, subscriptions = 0
  const stopped = [], callbacks = []
  const f = await storeFixture({
    localDiscoverySetup: async () => setupState,
    localProcesses: async () => mixed,
    authorizeLocalDiscovery: async options => {
      setupState = fixtureSetup()
      return fixtureSetup({}, 'installed', 'installed', options.products)
    },
    revokeLocalDiscovery: async options => {
      revokedSelection = options.products
      setupState = fixtureSetup({}, 'not_installed', 'installed')
      return { ...fixtureSetup({}, 'not_installed', 'installed', options.products), localDisabled: true, cleanupPending: false }
    },
    subscribeLocalAgentDiscovery: async ({ onChange }) => {
      const index = subscriptions++, streamId = index === 0 ? PI_STREAM : '66666666-6666-4666-8666-666666666666'
      callbacks.push({ onChange, streamId })
      return { streamId, sequence: 0, snapshot: mixed, watchAvailable: true, stop: async () => { stopped.push(index) } }
    }
  })
  const stopObserve = f.store.observe()
  try {
    await f.store.refreshLocalSetup(); await vue.nextTick()
    assert.equal(subscriptions, 1); assert.deepEqual(stopped, [])
    assert.deepEqual(f.store.localSessions.map(row => row.agentKind).sort(), ['claude-code', 'pi-cli'])
    assert.equal(await f.store.revokeLocalObservation(['claude-code']), true)
    assert.deepEqual(revokedSelection, ['claude-code'])
    assert.equal(subscriptions, 2, 'Native watch paths are selected at subscription time')
    assert.deepEqual(stopped, [0], 'Only the superseded watch is closed')
    assert.equal(f.store.localSetup.products['claude-code'].installed, false)
    assert.equal(f.store.localSetup.products['pi-cli'].installed, true)
    assert.equal(f.store.localSetup.products.codex.status, 'unsupported')
    assert.deepEqual(f.store.localSessions.map(row => row.agentKind), ['pi-cli'])
    callbacks[0].onChange({ streamId: callbacks[0].streamId, sequence: 1, snapshot: mixed })
    assert.deepEqual(f.store.localSessions.map(row => row.agentKind), ['pi-cli'], 'Old callbacks cannot restore the revoked product')
    assert.equal(await f.store.setupLocalObservation(['claude-code']), true)
    assert.equal(subscriptions, 3); assert.deepEqual(stopped, [0, 1])
    assert.deepEqual(f.store.localSessions.map(row => row.agentKind).sort(), ['claude-code', 'pi-cli'])
    assert.deepEqual(f.store.targets, [])
  } finally { stopObserve(); f.close() }
})

test('failed selected revoke is fail-closed only for that product and retains sibling observations', async () => {
  const mixed = (await api()).parseLocalAgentDiscoveryResponse({
    ...snapshot(), processes: [process, piProcess], sessions: [session, piSession]
  })
  const f = await storeFixture({ localDiscoverySetup: async () => fixtureSetup(), localProcesses: async () => mixed,
    revokeLocalDiscovery: async () => { throw new Error('fixture revoke failure') } })
  try {
    await f.store.refreshLocalSetup(); await f.store.refreshLocalProcesses()
    assert.equal(await f.store.revokeLocalObservation(['claude-code']), false)
    assert.deepEqual(f.store.localSessions.map(row => row.agentKind), ['pi-cli'])
    await f.store.refreshLocalProcesses()
    assert.deepEqual(f.store.localSessions.map(row => row.agentKind), ['pi-cli'])
    assert.equal(f.store.localSetup.products['pi-cli'].installed, true)
    assert.deepEqual(f.store.localProductAction.selectedProducts, ['claude-code'])
    assert.equal(f.store.localProductAction.status, 'unavailable')
  } finally { f.close() }
})

test('store applies ordered local watch snapshots and drops callbacks after an account change', async () => {
  let onChange, stopped = false
  const f = await storeFixture({ subscribeLocalAgentDiscovery: async ({ onChange: receive }) => {
    onChange = receive
    return { streamId: '11111111-1111-4111-8111-111111111111', sequence: 0, snapshot: snapshot(), watchAvailable: true, stop: async () => { stopped = true } }
  } })
  const stopObserve = f.store.observe()
  try {
    assert.equal(await f.store.setupLocalObservation(), true)
    assert.equal(f.store.localSessions[0].sessionId, session.sessionId)
    assert.deepEqual(f.store.targets, [])
    onChange({ streamId: '11111111-1111-4111-8111-111111111111', sequence: 1,
      snapshot: { ...snapshot(), sessions: [{ ...session, sessionId: 'resumed-real-session' }] } })
    assert.equal(f.store.localSessions[0].sessionId, 'resumed-real-session')
    f.user.currentUser.id = 42; f.user.token = 'other.jwt.signature'; f.user.revision++
    assert.equal(stopped, true)
    onChange({ streamId: '11111111-1111-4111-8111-111111111111', sequence: 2,
      snapshot: { ...snapshot(), sessions: [{ ...session, sessionId: 'stale-account-session' }] } })
    assert.deepEqual(f.store.localSessions, [])
  } finally { stopObserve(); f.close() }
})

test('account switches and mismatched server owners discard late local observations', async () => {
  let resolve
  const f = await storeFixture({ localProcesses: () => new Promise(r => { resolve = r }) })
  try {
    const request = f.store.refreshLocalProcesses()
    f.user.currentUser.id = 42; f.user.token = 'other.jwt.signature'; f.user.revision++
    resolve(snapshot()); await request
    assert.deepEqual(f.store.localSessions, []); assert.deepEqual(f.store.localProcesses, [])
  } finally { f.close() }
  const wrong = await storeFixture({ localProcesses: async () => ({ ...snapshot(), accountId: '42' }) })
  try { await wrong.store.refreshLocalProcesses(); assert.equal(wrong.store.localDiscovery.status, 'forbidden'); assert.deepEqual(wrong.store.localSessions, []) }
  finally { wrong.close() }
})

const PI_INSTANCE = '33333333-3333-4333-8333-333333333333'
const PI_STREAM = '44444444-4444-4444-8444-444444444444'
const piProcess = { id: '121@1000.123000000', agentKind: 'pi-cli', processAlive: true, taskState: 'running' }
const piSession = { ...session, id: 'b'.repeat(64), agentKind: 'pi-cli', sessionId: 'fixture-pi-session',
  source: 'pi-monitor', instanceId: PI_INSTANCE, processId: piProcess.id, event: 'session_start', taskState: 'idle',
  parentSession: '/fixture/parent.jsonl', cwd: '/fixture/private', messages: ['fixture private content'],
  context: ['fixture context'], args: { fixture: true }, results: ['fixture result'], token: 'fixture-token' }
const piSnapshot = (changes = {}) => ({ status: 'ready', accountId: '41', processes: [piProcess], sessions: [{ ...piSession, ...changes }] })
function assertInvalidPi(parse, input, count = 1) {
  const output = parse(input)
  assert.equal(output.status, 'degraded')
  assert.deepEqual(output.sessions, [])
  assert.deepEqual(output.processes.map(row => row.id), input.processes.map(row => row.id))
  assert.deepEqual(output.observationErrors, Array.from({ length: count }, () => ({ agentKind: 'pi-cli', code: 'TERMINAL_DISCOVERY_INVALID_SESSION' })))
}

test('Pi parser projects only matched metadata and never treats parentSession paths as session IDs', async () => {
  const { parseLocalAgentDiscoveryResponse: parse } = await api()
  const output = parse(piSnapshot()), value = output.sessions[0]
  assert.equal(value.instanceId, PI_INSTANCE); assert.equal(value.sessionId, 'fixture-pi-session')
  assert.equal(value.hookInstanceId, undefined); assert.equal(value.targetId, undefined)
  assert.equal(output.processes[0].taskState, 'unknown')
  for (const key of ['parentSession', 'cwd', 'messages', 'context', 'args', 'results', 'token']) assert.equal(value[key], undefined)
  assert.deepEqual(value.capabilities, [])
  const ended = parse(piSnapshot({ lifecycle: 'ended', event: 'session_shutdown', taskState: 'ended', processAlive: false }))
  assert.equal(ended.sessions[0].sessionId, null); assert.equal(ended.sessions[0].processId, null)
  assert.equal(ended.sessions[0].taskState, 'ended')
  assertInvalidPi(parse, { ...piSnapshot(), sessions: [piSession, piSession] }, 2)
  for (const changes of [{ source: 'claude-hook' }, { source: 'pi-extension' }, { instanceId: 'invalid' },
    { instanceId: undefined, hookInstanceId: PI_INSTANCE }, { observationOnly: false }, { lifecycleGeneration: 0 },
    { sessionId: '/fixture/parent.jsonl' }, { event: 'session_switch' }, { event: 'session_fork' },
    { processId: process.id }, { observedAt: '2020-01-01T00:00:00Z' }, { lifecycle: 'ended' }, { event: 'session_shutdown' }]) {
    assertInvalidPi(parse, piSnapshot(changes))
  }
  assertInvalidPi(parse, { ...piSnapshot(), processes: [{ ...piProcess, agentKind: 'codex' }] })
})

test('Pi parser validates lifecycle and allowlisted task state combinations', async () => {
  const { parseLocalAgentDiscoveryResponse: parse } = await api()
  for (const event of ['agent_start', 'turn_start', 'turn_end', 'tool_execution_start', 'tool_execution_update', 'tool_execution_end']) {
    assert.equal(parse(piSnapshot({ event, taskState: 'running' })).sessions[0].taskState, 'running')
    assertInvalidPi(parse, piSnapshot({ event, taskState: 'idle' }))
  }
  for (const taskState of ['idle', 'aborted']) assert.equal(parse(piSnapshot({ event: 'agent_settled', taskState })).sessions[0].taskState, taskState)
  for (const changes of [{ taskState: 'running' }, { taskState: 'private-content' }, { event: 'agent_settled', taskState: 'running' }]) {
    assertInvalidPi(parse, piSnapshot(changes))
  }
  for (const startSource of ['startup', 'reload', 'new', 'resume', 'fork']) assert.equal(parse(piSnapshot({ startSource })).sessions[0].startSource, startSource)
})

test('Pi watch keeps snapshot ordering and quarantines optional errors without a resync storm', async () => {
  const { subscribeLocalAgentDiscovery } = await api(), previous = globalThis.electronAPI
  let listener
  const received = [], stopped = []
  try {
    globalThis.electronAPI = {
      onLocalAgentDiscoveryChanged(fn) { listener = fn; return () => {} },
      async watchLocalAgentDiscovery() {
        listener({ streamId: PI_STREAM, sequence: 1, snapshot: piSnapshot({ event: 'agent_start', taskState: 'running' }) })
        return { streamId: PI_STREAM, sequence: 0, snapshot: piSnapshot(), watchAvailable: true }
      },
      async stopLocalAgentDiscoveryWatch(id) { stopped.push(id) }
    }
    const stream = await subscribeLocalAgentDiscovery({ token: 'fixture.jwt.signature', onChange: value => received.push(value) })
    assert.equal(stream.sequence, 0); assert.equal(stream.snapshot.sessions[0].taskState, 'idle')
    assert.equal(received[0].sequence, 1); assert.equal(received[0].snapshot.sessions[0].taskState, 'running')
    listener({ streamId: PI_INSTANCE, sequence: 99, snapshot: piSnapshot() })
    listener({ streamId: PI_STREAM, sequence: 1, snapshot: piSnapshot() })
    assert.equal(received.length, 1)
    assert.doesNotThrow(() => listener({ streamId: PI_STREAM, sequence: 2, snapshot: piSnapshot({ source: 'invalid' }) }))
    assert.equal(received[1].snapshot.status, 'degraded'); assert.equal(received[1].resyncRequired, undefined)
    assert.deepEqual(received[1].snapshot.sessions, []); assert.equal(received[1].snapshot.observationErrors.length, 1)
    listener({ streamId: PI_STREAM, sequence: 3, snapshot: { ...piSnapshot(), accountId: 'invalid' } })
    assert.equal(received[2].resyncRequired, true)
    listener({ streamId: PI_STREAM, sequence: 4, snapshot: piSnapshot({ event: 'agent_settled', taskState: 'aborted' }) })
    assert.equal(received[3].snapshot.sessions[0].taskState, 'aborted')
    await stream.stop(); listener({ streamId: PI_STREAM, sequence: 5, snapshot: piSnapshot() })
    assert.equal(received.length, 4); assert.deepEqual(stopped, [PI_STREAM])
  } finally { globalThis.electronAPI = previous }
})

test('Pi watch aborted during handshake closes only its eventual stream', async () => {
  const { subscribeLocalAgentDiscovery } = await api(), previous = globalThis.electronAPI
  const controller = new AbortController(), stopped = []; let resolve, unlistened = 0
  try {
    globalThis.electronAPI = {
      onLocalAgentDiscoveryChanged() { return () => { unlistened++ } },
      watchLocalAgentDiscovery: () => new Promise(r => { resolve = r }),
      async stopLocalAgentDiscoveryWatch(id) { stopped.push(id) }
    }
    const pending = subscribeLocalAgentDiscovery({ token: 'fixture.jwt.signature', signal: controller.signal })
    controller.abort(); assert.deepEqual(stopped, [])
    resolve({ streamId: PI_STREAM, sequence: 0, snapshot: piSnapshot(), watchAvailable: true })
    await assert.rejects(pending, error => error.name === 'AbortError')
    assert.deepEqual(stopped, [PI_STREAM]); assert.equal(unlistened, 1)
  } finally { globalThis.electronAPI = previous }
})

test('Pi store cannot roll a queued watch event back to the initial idle snapshot', async () => {
  const { subscribeLocalAgentDiscovery } = await api(), previous = globalThis.electronAPI
  let listener, f, stopObserve
  try {
    globalThis.electronAPI = {
      onLocalAgentDiscoveryChanged(fn) { listener = fn; return () => {} },
      async watchLocalAgentDiscovery() {
        listener({ streamId: PI_STREAM, sequence: 1, snapshot: piSnapshot({ event: 'agent_start', taskState: 'running' }) })
        return { streamId: PI_STREAM, sequence: 0, snapshot: piSnapshot(), watchAvailable: true }
      },
      async stopLocalAgentDiscoveryWatch() {}
    }
    f = await storeFixture({ localProcesses: async () => piSnapshot(), subscribeLocalAgentDiscovery })
    stopObserve = f.store.observe()
    assert.equal(await f.store.setupLocalObservation(), true)
    assert.equal(f.store.localSessions[0].taskState, 'running')
    assert.deepEqual(f.store.targets, [])
    await f.store.revokeLocalObservation()
    listener({ streamId: PI_STREAM, sequence: 2, snapshot: piSnapshot() })
    assert.deepEqual(f.store.localSessions, [])
  } finally { stopObserve?.(); f?.close(); globalThis.electronAPI = previous }
})

test('Pi store rejects replayed resync requests and foreign account snapshots', async () => {
  let onChange, reads = 0
  const f = await storeFixture({ localProcesses: async () => { reads++; return piSnapshot() },
    subscribeLocalAgentDiscovery: async ({ onChange: receive }) => {
      onChange = receive
      return { streamId: PI_STREAM, sequence: 0, snapshot: piSnapshot(), watchAvailable: true, stop: async () => {} }
    } })
  const stopObserve = f.store.observe()
  try {
    await f.store.setupLocalObservation()
    onChange({ streamId: PI_STREAM, sequence: 1, snapshot: piSnapshot({ event: 'agent_start', taskState: 'running' }) })
    const previousReads = reads
    onChange({ streamId: PI_STREAM, sequence: 1, resyncRequired: true })
    onChange({ streamId: PI_INSTANCE, sequence: 2, resyncRequired: true })
    assert.equal(reads, previousReads)
    onChange({ streamId: PI_STREAM, sequence: 2, snapshot: { ...piSnapshot(), accountId: '42' } })
    assert.deepEqual(f.store.localSessions, []); assert.equal(f.store.localDiscovery.status, 'forbidden')
  } finally { stopObserve(); f.close() }
})

test('optional Pi failures retain valid siblings regardless of order, without relaxing required schema', async () => {
  const { parseLocalAgentDiscoveryResponse: parse } = await api()
  const invalid = { ...piSession, source: 'invalid', instanceId: 'invalid', observationOnly: false }
  for (const sessions of [[invalid, session, piSession], [session, piSession, invalid]]) {
    const result = parse({ ...snapshot(), processes: [process, piProcess], sessions })
    // A duplicate Pi ID quarantines both Pi records; it cannot reserve the valid Claude ID.
    assert.equal(result.status, 'degraded'); assert.deepEqual(result.sessions.map(row => row.agentKind), ['claude-code'])
    assert.equal(result.observationErrors.length, 2); assert.equal(result.accountId, '41')
    assert.deepEqual(result.processes.map(row => row.id), [process.id, piProcess.id])
  }
  const sibling = { ...piSession, id: 'c'.repeat(64), sessionId: 'fixture-valid-pi-sibling' }
  const result = parse({ ...snapshot(), processes: [process, piProcess], sessions: [invalid, session, sibling] })
  assert.deepEqual(result.sessions.map(row => row.sessionId), [session.sessionId, sibling.sessionId])
  assert.deepEqual(result.observationErrors, [{ agentKind: 'pi-cli', code: 'TERMINAL_DISCOVERY_INVALID_SESSION' }])
  for (const sessions of [[{ ...piSession, id: session.id }, session], [session, { ...piSession, id: session.id }]]) {
    const collision = parse({ ...snapshot(), processes: [process, piProcess], sessions })
    assert.equal(collision.status, 'degraded'); assert.equal(collision.sessions[0].agentKind, 'claude-code')
    assert.equal(collision.sessions.length, 1)
  }
  for (const input of [{ ...snapshot(), sessions: [session, session, invalid] },
    { ...snapshot(), sessions: [invalid, { ...session, observationOnly: false }] },
    { ...snapshot(), sessions: [invalid, { ...session, agentKind: 'invented' }] },
    { ...snapshot(), accountId: 'invalid', sessions: [invalid] },
    { ...snapshot(), processes: [{ ...process, processAlive: 'yes' }], sessions: [invalid] }]) assert.throws(() => parse(input))
  assert.throws(() => parse({ ...snapshot(), observationErrors: [{ agentKind: 'pi-cli', code: 'invented' }] }))
  const unavailable = parse({ ...snapshot(), observationErrors: [{ agentKind: 'pi-cli', code: 'LOCAL_PI_REGISTRY_UNAVAILABLE' }] })
  assert.equal(unavailable.status, 'degraded'); assert.equal(unavailable.sessions.length, 1)
})

test('unmatched Pi has unknown task state, while shutdown never claims task completion', async () => {
  const { parseLocalAgentDiscoveryResponse: parse } = await api()
  const unmatched = parse(piSnapshot({ lifecycle: 'unmatched', event: 'agent_start', taskState: 'running', processAlive: false, processId: null, sessionId: null }))
  assert.equal(unmatched.sessions[0].taskState, 'unknown'); assert.equal(unmatched.sessions[0].processAlive, false)
  assertInvalidPi(parse, piSnapshot({ lifecycle: 'ended', event: 'session_shutdown', taskState: 'running' }))
})

test('store retains degraded observations and clears diagnostics only on a subsequent valid snapshot', async () => {
  const { parseLocalAgentDiscoveryResponse: parse } = await api()
  let raw = { ...snapshot(), processes: [process, piProcess], sessions: [session, { ...piSession, observationOnly: false }] }
  const f = await storeFixture({ localProcesses: async () => parse(raw) })
  try {
    await f.store.refreshLocalProcesses()
    assert.equal(f.store.localDiscovery.status, 'degraded'); assert.equal(f.store.localDiscovery.observationErrors.length, 1)
    assert.equal(f.store.localLiveSessionCount, 1); assert.equal(f.store.localProcesses.length, 2)
    assert.equal(f.store.localSessions[0].instanceId, session.instanceId); assert.deepEqual(f.store.targets, [])
    raw = { ...raw, sessions: [session, piSession] }; await f.store.refreshLocalProcesses()
    assert.equal(f.store.localDiscovery.status, 'ready'); assert.deepEqual(f.store.localDiscovery.observationErrors, [])
    assert.equal(f.store.localLiveSessionCount, 2)
    raw = { ...raw, accountId: '42' }; await f.store.refreshLocalProcesses()
    assert.equal(f.store.localDiscovery.status, 'forbidden'); assert.deepEqual(f.store.localSessions, [])
  } finally { f.close() }
})

test('enabled monitors require the real native product projection, current owner and authorization epoch', async () => {
  const { enabledLocalObservationProducts: products } = await api()
  assert.deepEqual(products(fixtureSetup({}, 'not_installed', 'installed'), 41), ['pi-cli'])
  assert.deepEqual(products(fixtureSetup({}, 'installed', 'not_installed'), 41), ['claude-code'])
  assert.deepEqual(products(fixtureSetup(), 41), ['claude-code', 'pi-cli'])
  for (const state of [fixtureSetup({ authorized: false, status: 'authorization_required' }), fixtureSetup({ accountId: '42' }),
    { ...fixtureSetup(), observationOnly: false }, { ...fixtureSetup(), authorizationEpoch: null },
    { ...fixtureSetup(), authorizationEpoch: 'invalid' }, { ...fixtureSetup(), products: {} },
    fixtureSetup({}, 'not_installed', 'not_installed'), { ...fixtureSetup(), status: 'revoked' }]) assert.deepEqual(products(state, 41), [])
  assert.deepEqual(products({ ...fixtureSetup({}, 'not_installed', 'installed'), products: { 'pi-cli': { available: false, installed: true, status: 'installed' } } }, 41), [])
  assert.deepEqual(products(fixtureSetup({}, 'installed', 'installed', ['pi-cli']), 41), ['pi-cli'])
  assert.deepEqual(products(fixtureSetup({}, 'installed', 'installed', ['codex']), 41), [])
  for (const selectedProducts of [[], ['pi-cli', 'pi-cli'], ['other'], null]) {
    assert.deepEqual(products({ ...fixtureSetup(), selectedProducts }, 41), [])
  }
  assert.deepEqual(products({ ...fixtureSetup(), installErrors: { 'pi-cli': 'PI_MONITOR_FIXTURE_FAILURE' } }, 41), ['claude-code'])
})

test('conflicting installation claims disable only that product and cannot enable a Codex monitor', async () => {
  const { enabledLocalObservationProducts: products } = await api()
  for (const [kind, field, sibling] of [
    ['claude-code', 'claudeHookStatus', 'pi-cli'], ['pi-cli', 'piMonitorStatus', 'claude-code']
  ]) {
    const state = fixtureSetup()
    for (const changed of [
      { ...state, [field]: 'not_installed' },
      { ...state, [field]: undefined },
      ...[{ available: false }, { installed: false }, { status: 'not_installed' }].map(change => ({
        ...state, products: { ...state.products, [kind]: { ...state.products[kind], ...change } }
      }))
    ]) assert.deepEqual(products(changed, 41), [sibling], `${kind} must not inherit the sibling's installation`)
  }
  const codexOnly = { ...fixtureSetup({}, 'not_installed', 'not_installed'),
    products: { codex: { available: true, installed: true, status: 'installed' } } }
  assert.deepEqual(products(codexOnly, 41), [])
})

test('automatic watch requires a consumer and is shared until the last consumer leaves', async () => {
  const { parseLocalAgentDiscoveryResponse: parse } = await api()
  const data = parse({ ...snapshot(), processes: [process, piProcess], sessions: [session, piSession] })
  let subscriptions = 0, stopped = 0
  const f = await storeFixture({ localDiscoverySetup: async () => fixtureSetup({}, 'not_installed', 'installed'),
    localProcesses: async () => data, subscribeLocalAgentDiscovery: async () => {
      subscriptions++
      return { streamId: PI_STREAM, sequence: 0, snapshot: data, watchAvailable: true, stop: async () => { stopped++ } }
    } })
  let first, second
  try {
    await f.store.refreshLocalSetup()
    assert.equal(subscriptions, 0, 'Installed and authorized without a consumer must not start a watch')
    first = f.store.observe(); second = f.store.observe()
    await f.store.refreshLocalSetup(); await vue.nextTick()
    assert.equal(subscriptions, 1)
    await f.store.refreshLocalSetup(); assert.equal(subscriptions, 1, 'Setup refresh must reuse the active watch')
    assert.deepEqual(f.store.localSessions, data.sessions)
    assert.deepEqual(f.store.targets, []); assert.equal(f.store.selected, null)
    first(); assert.equal(stopped, 0, 'Another consumer still needs the watch')
    second(); assert.equal(stopped, 1)
    second(); assert.equal(stopped, 1, 'Consumer disposal is idempotent')
    assert.deepEqual(f.calls, [], 'Automatic observation never authorizes, installs or registers a host')
  } finally { first?.(); second?.(); f.close() }
})

test('setup refresh automatically watches either installed product and stops after consent is revoked', async () => {
  for (const [claudeStatus, piStatus] of [['not_installed', 'installed'], ['installed', 'not_installed'], ['installed', 'installed']]) {
    let state = fixtureSetup({}, claudeStatus, piStatus), subscriptions = 0, stopped = 0
    const f = await storeFixture({ localDiscoverySetup: async () => state,
      subscribeLocalAgentDiscovery: async () => {
        subscriptions++
        return { streamId: PI_STREAM, sequence: 0, snapshot: snapshot(), watchAvailable: true, stop: async () => { stopped++ } }
      } })
    const stopObserve = f.store.observe()
    try {
      await f.store.refreshLocalSetup(); await vue.nextTick()
      assert.equal(subscriptions, 1)
      state = fixtureSetup({ authorized: false, status: 'revoked' }, claudeStatus, piStatus)
      await f.store.refreshLocalSetup(); assert.equal(stopped, 1)
    } finally { stopObserve(); f.close() }
  }
})

test('setup refresh does not start a monitor from an unauthorized or foreign product projection', async () => {
  for (const state of [fixtureSetup({ authorized: false, status: 'authorization_required' }), fixtureSetup({ accountId: '42' }),
    { ...fixtureSetup(), observationOnly: false }, { ...fixtureSetup(), authorizationEpoch: null },
    { ...fixtureSetup(), authorizationEpoch: 'invalid' }, { ...fixtureSetup(), products: {} },
    { ...fixtureSetup(), status: 'unavailable' }, fixtureSetup({ authorized: false, status: 'revoked' }),
    fixtureSetup({}, 'not_installed', 'not_installed')]) {
    let subscriptions = 0
    const f = await storeFixture({ localDiscoverySetup: async () => state, subscribeLocalAgentDiscovery: async () => { subscriptions++; return null } })
    const stopObserve = f.store.observe()
    try { await f.store.refreshLocalSetup(); await vue.nextTick(); assert.equal(subscriptions, 0) }
    finally { stopObserve(); f.close() }
  }
})

test('Java controller wire contract feeds the production parser with observation and authority intact', async () => {
  const wire = await javaWireFixture()
  const setup = setupProjection(wire.setup, 'installed', 'installed')
  const { parseLocalAgentDiscoveryResponse: parse, enabledLocalObservationProducts: products } = await api()
  assert.equal(setup.authorizationEpoch, wire.setup.authorizationEpoch); assert.match(setup.authorizationEpoch, /^[a-f0-9-]{36}$/)
  assert.equal(setup.accountId, '41'); assert.equal(setup.observationOnly, true)
  assert.deepEqual(products(setup, 41), ['claude-code', 'pi-cli'])
  assert.equal(Object.hasOwn(wire.ready, 'accountId'), false, 'Account authority belongs to the proved native setup, not SessionDto')
  // Exactly the native bridge's account envelope; session fields are not rewritten into a frontend fixture.
  const result = parse({ ...wire.ready, accountId: setup.accountId })
  assert.equal(result.status, 'ready'); assert.equal(result.accountId, '41'); assert.equal(result.sessions.length, 2)
  assert.deepEqual(result.sessions.map(row => row.agentKind).sort(), ['claude-code', 'pi-cli'])
  assert.deepEqual(result.observationErrors, [])
  for (const session of result.sessions) {
    const serialized = wire.ready.sessions.find(row => row.id === session.id)
    assert.equal(session.instanceId, serialized.instanceId); assert.equal(serialized.hookInstanceId, undefined)
    assert.equal(session.lifecycleGeneration, serialized.lifecycleGeneration)
    assert.equal(session.lifecycleGeneration, session.agentKind === 'pi-cli' ? 13 : 7, 'Non-default generations must survive parsing')
    for (const field of ['sessionId', 'lifecycle', 'source', 'processId', 'processAlive', 'event', 'startSource', 'startedAt', 'observedAt', 'observationOnly']) {
      assert.equal(session[field], serialized[field], `Java ${session.agentKind}.${field} must survive parsing`)
    }
    assert.equal(session.observationOnly, true); assert.deepEqual(session.capabilities, [])
    assert.equal(session.targetId, undefined); assert.equal(session.hookInstanceId, undefined)
    assert.ok(result.processes.some(row => row.id === session.processId && row.agentKind === session.agentKind && row.processAlive))
    assert.ok(!session.sessionId.includes('stale'))
  }
  assert.deepEqual(result.processes.map(row => row.id), wire.ready.processes.map(row => row.id))
  assert.ok(result.processes.every(row => row.taskState === 'unknown' && row.sessionId === null && row.capabilities.length === 0))
  assert.equal(result.sessions.find(row => row.agentKind === 'pi-cli').source, 'pi-monitor')
  assert.equal(result.sessions.find(row => row.agentKind === 'pi-cli').taskState, 'running')
  assert.equal(result.sessions.find(row => row.agentKind === 'claude-code').source, 'claude-hook')
  assert.equal(result.sessions.find(row => row.agentKind === 'claude-code').taskState, 'unknown')
  const ended = parse({ ...wire.ended, accountId: setup.accountId })
  assert.equal(ended.sessions.length, 2)
  assert.ok(ended.sessions.every(row => row.lifecycle === 'ended' && row.processId === null && row.sessionId === null && !row.processAlive))
  assert.equal(ended.sessions.find(row => row.agentKind === 'pi-cli').taskState, 'ended')
  assert.equal(ended.sessions.find(row => row.agentKind === 'claude-code').startSource, 'end')
  const unavailable = parse({ ...wire.piUnavailable, accountId: setup.accountId })
  assert.equal(unavailable.status, 'degraded'); assert.equal(unavailable.sessions.length, 1)
  assert.equal(unavailable.sessions[0].agentKind, 'claude-code')
  assert.deepEqual(unavailable.observationErrors, [{ agentKind: 'pi-cli', code: 'LOCAL_PI_REGISTRY_UNAVAILABLE' }])
})

test('Java wire records quarantine invalid Pi without hiding diagnostics or weakening required schema', async () => {
  const wire = await javaWireFixture(), native = { ...wire.ready, accountId: wire.setup.accountId }
  const { parseLocalAgentDiscoveryResponse: parse } = await api()
  const valid = parse(native), pi = wire.ready.sessions.find(row => row.agentKind === 'pi-cli')
  const claude = wire.ready.sessions.find(row => row.agentKind === 'claude-code')
  const invalidId = 'f'.repeat(64)
  assert.ok(!wire.ready.sessions.some(row => row.id === invalidId))
  for (const changes of [{ source: 'pi-extension' }, { instanceId: 'invalid' },
    { instanceId: undefined, hookInstanceId: pi.instanceId }, { observationOnly: false },
    { lifecycleGeneration: 0 }, { lifecycleGeneration: Number.MAX_SAFE_INTEGER + 1 },
    { processId: claude.processId }, { processAlive: false }, { event: 'session_switch' }, { taskState: 'idle' }]) {
    const invalid = { ...pi, id: invalidId, ...changes }
    for (const sessions of [[invalid, ...wire.ready.sessions], [...wire.ready.sessions, invalid]]) {
      const result = parse({ ...native, sessions })
      assert.equal(result.status, 'degraded'); assert.equal(result.accountId, '41')
      assert.deepEqual(result.sessions, valid.sessions, 'All valid Java Pi/Claude fields, including generation and binding, are retained')
      assert.deepEqual(result.processes, valid.processes)
      assert.deepEqual(result.observationErrors, [{ agentKind: 'pi-cli', code: 'TERMINAL_DISCOVERY_INVALID_SESSION' }])
    }
  }
  for (const sessions of [[pi, { ...pi, instanceId: 'invalid' }, claude], [claude, { ...pi, instanceId: 'invalid' }, pi]]) {
    const result = parse({ ...native, sessions })
    assert.equal(result.status, 'degraded')
    assert.deepEqual(result.sessions, valid.sessions.filter(row => row.agentKind === 'claude-code'))
    assert.deepEqual(result.observationErrors, Array.from({ length: 2 }, () => ({ agentKind: 'pi-cli', code: 'TERMINAL_DISCOVERY_INVALID_SESSION' })))
  }
  const invalidPi = { ...pi, id: invalidId, observationOnly: false }
  for (const [input, code] of [
    [{ ...native, sessions: [invalidPi, { ...claude, observationOnly: false }, pi] }, 'TERMINAL_DISCOVERY_INVALID_SESSION'],
    [{ ...native, sessions: [invalidPi, { ...claude, agentKind: 'invented' }] }, 'TERMINAL_DISCOVERY_INVALID_SESSION'],
    [{ ...native, sessions: {} }, 'TERMINAL_DISCOVERY_INVALID_SESSION'],
    [{ ...native, accountId: 'invalid', sessions: [invalidPi] }, 'TERMINAL_DISCOVERY_INVALID_ACCOUNT'],
    [{ ...native, processes: [{ ...wire.ready.processes[0], processAlive: 'yes' }], sessions: [invalidPi] }, 'TERMINAL_DISCOVERY_INVALID_PROCESS'],
    [{ ...native, observationErrors: [{ agentKind: 'pi-cli', code: 'invented' }] }, 'TERMINAL_DISCOVERY_INVALID_RESPONSE'],
    [{ ...native, observationErrors: [{ agentKind: 'pi-cli', code: 'LOCAL_PI_REGISTRY_UNAVAILABLE', path: '/fixture/private' }] }, 'TERMINAL_DISCOVERY_INVALID_RESPONSE']
  ]) assert.throws(() => parse(input), { code })
})

test('store retains Java wire observations and diagnostics, but rejects missing or foreign account authority', async () => {
  const wire = await javaWireFixture(), native = { ...wire.ready, accountId: wire.setup.accountId }
  const { parseLocalAgentDiscoveryResponse: parse } = await api()
  const valid = parse(native), pi = wire.ready.sessions.find(row => row.agentKind === 'pi-cli')
  let raw = native
  const f = await storeFixture({ localProcesses: async () => parse(raw) })
  try {
    await f.store.refreshLocalProcesses()
    assert.deepEqual(f.store.localSessions, valid.sessions); assert.equal(f.store.localLiveSessionCount, 2)
    assert.deepEqual(f.store.targets, []); assert.equal(f.store.selected, null)
    raw = { ...native, sessions: [{ ...pi, id: 'f'.repeat(64), observationOnly: false }, ...wire.ready.sessions] }
    await f.store.refreshLocalProcesses()
    assert.equal(f.store.localDiscovery.status, 'degraded')
    assert.deepEqual(f.store.localSessions, valid.sessions)
    assert.deepEqual(f.store.localDiscovery.observationErrors, [{ agentKind: 'pi-cli', code: 'TERMINAL_DISCOVERY_INVALID_SESSION' }])
    assert.deepEqual(f.store.localProcesses.map(row => row.id), valid.processes.map(row => row.id))
    raw = native; await f.store.refreshLocalProcesses()
    assert.equal(f.store.localDiscovery.status, 'ready'); assert.deepEqual(f.store.localDiscovery.observationErrors, [])
    for (const input of [wire.ready, { ...native, accountId: '42' }]) {
      raw = input; await f.store.refreshLocalProcesses()
      assert.equal(f.store.localDiscovery.status, 'forbidden')
      assert.deepEqual(f.store.localSessions, []); assert.deepEqual(f.store.localProcesses, [])
      assert.deepEqual(f.store.targets, [])
    }
  } finally { f.close() }
})

test('real Java Codex mixed wire enters the production parser only as unmatched unknown observation metadata', async () => {
  const wire = await javaWireFixture(), { parseLocalAgentDiscoveryResponse: parse } = await api()
  const native = { ...wire.codexMixed, accountId: wire.setup.accountId }, result = parse(native)
  const legacy = parse({ ...wire.ready, accountId: wire.setup.accountId })
  assert.equal(result.status, 'ready'); assert.equal(result.authorizationEpoch, wire.setup.authorizationEpoch)
  assert.deepEqual(result.sessions.map(row => row.agentKind).sort(), ['claude-code', 'codex', 'pi-cli'])
  assert.deepEqual(result.sessions.filter(row => row.agentKind !== 'codex'), legacy.sessions)
  assert.deepEqual(result.processes, legacy.processes); assert.deepEqual(result.observationErrors, [])
  const codex = result.sessions.find(row => row.agentKind === 'codex')
  assert.equal(codex.source, 'codex-hook'); assert.equal(codex.lifecycle, 'unmatched'); assert.equal(codex.taskState, 'unknown')
  assert.equal(codex.event, 'SessionEnd'); assert.equal(codex.startSource, null)
  assert.equal(codex.lifecycleGeneration, 17); assert.equal(codex.authorizationEpoch, wire.setup.authorizationEpoch)
  assert.equal(codex.sessionId, null); assert.equal(codex.processId, null); assert.equal(codex.processAlive, false)
  assert.equal(codex.observationOnly, true); assert.deepEqual(codex.capabilities, []); assert.equal(codex.targetId, undefined)
  const original = wire.codexMixed.sessions.find(row => row.agentKind === 'codex')
  const start = parse({ ...native, sessions: [{ ...original, event: 'SessionStart', startSource: 'startup' },
    ...wire.ready.sessions] }).sessions.find(row => row.agentKind === 'codex')
  assert.equal(start.lifecycle, 'unmatched'); assert.equal(start.taskState, 'unknown'); assert.equal(start.sessionId, null)
  assert.equal(JSON.stringify(codex).includes('synthetic-codex-session'), false)
  assert.equal(JSON.stringify(codex).includes(wire.codexMetadata.records[0].sessionId), false)
})

test('bad Codex wire is quarantined without clearing any valid Claude Pi or process and cannot become live or controllable', async () => {
  const wire = await javaWireFixture(), { parseLocalAgentDiscoveryResponse: parse } = await api()
  const native = { ...wire.codexMixed, accountId: wire.setup.accountId }
  const codex = wire.codexMixed.sessions.find(row => row.agentKind === 'codex')
  const legacy = parse({ ...wire.ready, accountId: wire.setup.accountId })
  for (const change of [{ source: 'claude-hook' }, { source: 'pi-monitor' }, { source: 'guessed-codex' },
    { lifecycle: 'live' }, { lifecycle: 'ended' }, { taskState: 'running' }, { taskState: 'idle' }, { taskState: 'ended' },
    { sessionId: 'synthetic-raw-session' }, { processId: wire.ready.processes[0].id }, { processAlive: true },
    { capabilities: ['send'] }, { observationOnly: false }, { lifecycleGeneration: 0 },
    { lifecycleGeneration: Number.MAX_SAFE_INTEGER + 1 }, { instanceId: 'invalid' }, { event: 'Stop' },
    { startSource: 'startup' }, { observedAt: '1969-01-01T00:00:00Z' }, { startedAt: 'invalid' },
    { targetId: 'synthetic-control-target' }, { cwd: '/synthetic/private' }, { model: 'synthetic-private-model' },
    { transcript_path: '/synthetic/private/transcript' }, { prompt: 'synthetic-private-content' }, { last_assistant: 'synthetic-private-answer' }]) {
    for (const sessions of [[{ ...codex, ...change }, ...wire.ready.sessions],
      [...wire.ready.sessions, { ...codex, ...change }]]) {
      const result = parse({ ...native, sessions })
      assert.equal(result.status, 'degraded'); assert.deepEqual(result.sessions, legacy.sessions)
      assert.deepEqual(result.processes, legacy.processes)
      assert.deepEqual(result.observationErrors, [{ agentKind: 'codex', code: 'TERMINAL_DISCOVERY_INVALID_SESSION' }])
      assert.equal(JSON.stringify(result).includes('synthetic-private'), false)
    }
  }
})

test('Codex duplicates and cross-product optional identity collisions reject every ambiguous optional row', async () => {
  const wire = await javaWireFixture(), { parseLocalAgentDiscoveryResponse: parse } = await api()
  const native = { ...wire.codexMixed, accountId: wire.setup.accountId }, legacy = parse({ ...wire.ready, accountId: wire.setup.accountId })
  const codex = wire.codexMixed.sessions.find(row => row.agentKind === 'codex')
  const pi = wire.ready.sessions.find(row => row.agentKind === 'pi-cli'), claude = wire.ready.sessions.find(row => row.agentKind === 'claude-code')
  for (const sessions of [[codex, { ...codex, taskState: 'running' }, ...wire.ready.sessions],
    [...wire.ready.sessions, { ...codex, taskState: 'running' }, codex]]) {
    const result = parse({ ...native, sessions })
    assert.deepEqual(result.sessions, legacy.sessions)
    assert.deepEqual(result.observationErrors, Array.from({ length: 2 }, () => ({ agentKind: 'codex', code: 'TERMINAL_DISCOVERY_INVALID_SESSION' })))
  }
  for (const sessions of [[{ ...codex, id: pi.id }, pi, claude], [claude, pi, { ...codex, id: pi.id }]]) {
    const result = parse({ ...native, sessions })
    assert.deepEqual(result.sessions, legacy.sessions.filter(row => row.agentKind === 'claude-code'))
    assert.equal(result.observationErrors.length, 2)
    assert.deepEqual(result.observationErrors.map(row => row.agentKind).sort(), ['codex', 'pi-cli'])
  }
  for (const sessions of [[{ ...codex, id: claude.id }, ...wire.ready.sessions],
    [...wire.ready.sessions, { ...codex, id: claude.id }]]) {
    const result = parse({ ...native, sessions })
    assert.deepEqual(result.sessions, legacy.sessions)
    assert.deepEqual(result.observationErrors, [{ agentKind: 'codex', code: 'TERMINAL_DISCOVERY_INVALID_SESSION' }])
  }
  assert.throws(() => parse({ ...native, sessions: [claude, claude, codex, pi] }), { code: 'TERMINAL_DISCOVERY_INVALID_SESSION' })
})

test('Codex epoch binding is explicit optional data and never borrows a missing stale or malformed authority envelope', async () => {
  const wire = await javaWireFixture(), { parseLocalAgentDiscoveryResponse: parse } = await api()
  const native = { ...wire.codexMixed, accountId: wire.setup.accountId }, legacy = parse({ ...wire.ready, accountId: wire.setup.accountId })
  const codex = wire.codexMixed.sessions.find(row => row.agentKind === 'codex')
  const other = '99999999-9999-4999-8999-999999999999'
  const missingEpoch = { ...native }; delete missingEpoch.authorizationEpoch
  const missingAccount = { ...native }; delete missingAccount.accountId
  const rowWithoutEpoch = { ...codex }; delete rowWithoutEpoch.authorizationEpoch
  for (const input of [{ ...native, sessions: [{ ...codex, authorizationEpoch: other }, ...wire.ready.sessions] },
    { ...native, authorizationEpoch: other }, missingEpoch, missingAccount,
    { ...native, sessions: [rowWithoutEpoch, ...wire.ready.sessions] }]) {
    const result = parse(input)
    assert.deepEqual(result.sessions, legacy.sessions); assert.deepEqual(result.processes, legacy.processes)
    assert.deepEqual(result.observationErrors, [{ agentKind: 'codex', code: 'TERMINAL_DISCOVERY_INVALID_SESSION' }])
  }
  for (const authorizationEpoch of [null, 'invalid', 1]) {
    assert.throws(() => parse({ ...native, authorizationEpoch }), { code: 'TERMINAL_DISCOVERY_INVALID_RESPONSE' })
  }
})

test('Codex own-data parsing and fixed server diagnostics do not evaluate accessors or echo content', async () => {
  const wire = await javaWireFixture(), { parseLocalAgentDiscoveryResponse: parse } = await api()
  const native = { ...wire.codexMixed, accountId: wire.setup.accountId }
  const codex = wire.codexMixed.sessions.find(row => row.agentKind === 'codex')
  let getterReads = 0
  for (const field of ['id', 'observationOnly', 'authorizationEpoch', 'capabilities']) {
    const row = { ...codex }
    Object.defineProperty(row, field, { enumerable: true, get() { getterReads++; return codex[field] } })
    const result = parse({ ...native, sessions: [row, ...wire.ready.sessions] })
    assert.equal(result.sessions.length, 2); assert.equal(result.observationErrors[0].agentKind, 'codex')
  }
  assert.equal(getterReads, 0)
  const hidden = { ...codex }; Object.defineProperty(hidden, 'source', { value: 'codex-hook', enumerable: false })
  for (const row of [hidden, { ...codex, [Symbol('private')]: 'synthetic-private' }]) {
    assert.equal(parse({ ...native, sessions: [row, ...wire.ready.sessions] }).sessions.length, 2)
  }
  const unavailable = parse({ ...wire.codexUnavailable, accountId: wire.setup.accountId })
  assert.deepEqual(unavailable.observationErrors, [{ agentKind: 'codex', code: 'LOCAL_CODEX_REGISTRY_UNAVAILABLE' }])
  assert.equal(unavailable.sessions.length, 2)
  for (const error of [{ agentKind: 'codex', code: 'invented' }, { agentKind: 'codex', code: 'LOCAL_PI_REGISTRY_UNAVAILABLE' },
    { agentKind: 'codex', code: 'LOCAL_CODEX_REGISTRY_UNAVAILABLE', path: '/synthetic/private' },
    { agentKind: 'codex', code: 'LOCAL_CODEX_REGISTRY_UNAVAILABLE', [Symbol('private')]: true }]) {
    assert.throws(() => parse({ ...native, observationErrors: [error] }), { code: 'TERMINAL_DISCOVERY_INVALID_RESPONSE' })
  }
  const accessor = { agentKind: 'codex' }
  Object.defineProperty(accessor, 'code', { enumerable: true, get() { getterReads++; return 'LOCAL_CODEX_REGISTRY_UNAVAILABLE' } })
  assert.throws(() => parse({ ...native, observationErrors: [accessor] }), { code: 'TERMINAL_DISCOVERY_INVALID_RESPONSE' })
  assert.equal(getterReads, 0)
})

test('optional Codex errors cannot hide malformed required Claude process account or root schemas', async () => {
  const wire = await javaWireFixture(), { parseLocalAgentDiscoveryResponse: parse } = await api()
  const native = { ...wire.codexMixed, accountId: wire.setup.accountId }
  const claude = wire.ready.sessions.find(row => row.agentKind === 'claude-code')
  const codex = { ...wire.codexMixed.sessions.find(row => row.agentKind === 'codex'), taskState: 'running' }
  for (const [input, code] of [
    [{ ...native, sessions: [codex, { ...claude, observationOnly: false }] }, 'TERMINAL_DISCOVERY_INVALID_SESSION'],
    [{ ...native, sessions: [codex, { ...claude, agentKind: 'invented' }] }, 'TERMINAL_DISCOVERY_INVALID_SESSION'],
    [{ ...native, sessions: {} }, 'TERMINAL_DISCOVERY_INVALID_SESSION'],
    [{ ...native, processes: [{ ...wire.ready.processes[0], processAlive: 'yes' }], sessions: [codex] }, 'TERMINAL_DISCOVERY_INVALID_PROCESS'],
    [{ ...native, accountId: 'invalid', sessions: [codex] }, 'TERMINAL_DISCOVERY_INVALID_ACCOUNT']
  ]) assert.throws(() => parse(input), { code })
})
