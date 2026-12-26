import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as vue from 'vue'
import { createI18n, useI18n } from 'vue-i18n'
import { renderToString } from 'vue/server-renderer'
import * as externalTerminalModel from './externalTerminalModel.mjs'
import { terminalMessages } from './terminalMessages.mjs'

// Real SFC compilation and SSR, with in-memory stores and UI-library slot boundaries only.
// No Vite server, browser, real bridge, HTTP transport, CLI, account or settings are used.
const { setupProjection } = createRequire(import.meta.url)('../../../electron/local-discovery-bridge.cjs')
const ALL_LOCAL_PRODUCTS = ['claude-code', 'pi-cli', 'codex']
const EPOCH = '55555555-5555-4555-8555-555555555555'
const setup = (changes = {}, claude = 'installed', pi = 'installed') => setupProjection({
  status: 'ready', accountId: '41', authorized: true, observationOnly: true, authorizationEpoch: EPOCH, ...changes
}, claude, pi, ALL_LOCAL_PRODUCTS)
let apiModule, compiled
async function api() {
  if (!apiModule) {
    const source = await readFile(new URL('../../services/terminalApi.js', import.meta.url), 'utf8')
    const isolated = source.replace("import { API_BASE_URL } from './runtimeConfig'", "const API_BASE_URL = 'http://127.0.0.1:8080/api'")
    assert.notEqual(isolated, source)
    apiModule = await import('data:text/javascript;base64,' + Buffer.from(isolated).toString('base64'))
  }
  return apiModule
}

const piProcess = { id: '121@1000.123000000', agentKind: 'pi-cli', processAlive: true }
const claudeProcess = { id: '120@1000.123000000', agentKind: 'claude-code', processAlive: true }
const piSession = { id: 'b'.repeat(64), agentKind: 'pi-cli', sessionId: 'fixture-pi-session', lifecycle: 'live',
  source: 'pi-monitor', instanceId: '33333333-3333-4333-8333-333333333333', lifecycleGeneration: 1,
  processId: piProcess.id, processAlive: true, event: 'agent_start', startSource: 'startup',
  startedAt: '2026-12-16T01:00:00Z', observedAt: '2026-12-16T01:00:01Z', taskState: 'running', observationOnly: true, capabilities: [] }
const claudeSession = { ...piSession, id: 'a'.repeat(64), agentKind: 'claude-code', sessionId: 'fixture-claude-session',
  source: 'claude-hook', instanceId: '22222222-2222-4222-8222-222222222222', processId: claudeProcess.id, event: 'SessionStart' }
async function snapshot(sessions = [], processes = [piProcess, claudeProcess], status = 'ready') {
  return (await api()).parseLocalAgentDiscoveryResponse({ status, accountId: '41', processes, sessions })
}

async function render({ state = setup(), data, locale = 'en', actions = {}, interactions, userState,
  operation = { status: 'idle' } } = {}) {
  data ||= await snapshot()
  const terminal = { targets: [], hosts: [], selected: null, error: '', localSetupBusy: false,
    localSetup: state, localProductAction: operation, localDiscovery: { status: data.status, observationErrors: data.observationErrors || [] },
    localSessions: data.sessions, localProcesses: data.processes,
    localLiveSessionCount: data.sessions.filter(row => row.lifecycle === 'live' && row.sessionId).length,
    observe: () => () => {}, setupLocalObservation: actions.setup || (() => { throw new Error('Unexpected setup action in SSR') }),
    revokeLocalObservation: actions.revoke || (() => { throw new Error('Unexpected revoke action in SSR') }) }
  if (!compiled) {
    const source = await readFile(new URL('./ExternalTerminalList.vue', import.meta.url), 'utf8')
    const { descriptor, errors } = parse(source, { filename: 'ExternalTerminalList.vue' })
    assert.deepEqual(errors, [])
    compiled = compileScript(descriptor, { id: 'local-monitor-contract', inlineTemplate: true }).content
  }
  const user = userState || { currentUser: { id: 41 }, token: 'fixture.jwt.signature',
    captureSession: () => ({ owner: 41, token: 'fixture.jwt.signature', revision: 1, storedToken: 'fixture.jwt.signature', storedUser: 41 }) }
  if (interactions) {
    interactions.buttons = new Map(); interactions.products = new Map(); interactions.terminal = terminal
  }
  const dependencies = {
    vue, 'vue-i18n': { useI18n }, '@/stores/externalTerminal': { useExternalTerminalStore: () => terminal },
    '@/stores/settings': { useSettingsStore: () => ({ format: () => 'fixture-time' }) },
    '@/stores/user': { useUserStore: () => user }, './externalTerminalModel.mjs': externalTerminalModel,
    './terminalMessages.mjs': { terminalMessages }, '@/services/terminalApi': await api()
  }
  const code = compiled.replace(/import\s*\{([^}]+)\}\s*from\s*['"]([^'"]+)['"]/g, (_, names, module) => {
    assert.ok(Object.hasOwn(dependencies, module), 'Unexpected dependency: ' + module)
    return `const {${names.replace(/\s+as\s+/g, ': ')}} = dependencies[${JSON.stringify(module)}]`
  }).replace('export default ', 'return ')
  assert.notEqual(code, compiled)
  const component = Function('dependencies', code)(dependencies)
  const app = vue.createSSRApp(component)
  app.use(createI18n({ legacy: false, locale, messages: {}, missingWarn: false, fallbackWarn: false }))
  // These stubs exercise the maintained component's slot/copy logic, not Element Plus layout or popups.
  app.component('el-card', { setup: (_, { slots }) => () => vue.h('article', slots.default?.()) })
  app.component('el-button', { setup: (_, { attrs, slots }) => () => {
    const children = slots.default?.(), label = (children || []).map(node => typeof node.children === 'string' ? node.children : '').join('')
    if (attrs.onClick) interactions?.buttons.set(label, attrs.onClick)
    return vue.h('button', { type: 'button', ...attrs }, children)
  } })
  app.component('el-checkbox', { props: ['modelValue', 'disabled'], emits: ['change'], setup: (props, { attrs, emit, slots }) => {
    const product = attrs['data-local-product']
    interactions?.products.set(product, checked => emit('change', checked))
    return () => vue.h('label', { ...attrs }, [vue.h('input', {
      type: 'checkbox', value: product, checked: props.modelValue, disabled: props.disabled
    }), ...(slots.default?.() || [])])
  } })
  app.component('el-popconfirm', { props: ['title'], emits: ['confirm'], setup: (_, { emit, slots }) => {
    if (interactions) interactions.confirmLocalRevoke = () => emit('confirm')
    return () => slots.reference?.()
  } })
  app.component('el-dialog', { props: ['modelValue'], setup: () => () => null })
  return renderToString(app)
}

test('Pi-only native setup renders its product/session name and active monitoring, not bridge absence', async () => {
  const data = await snapshot([{ ...piSession, cwd: '/fixture/unauthorized-project', title: 'guessed-worktree', workspace: 'guessed-project' }])
  const html = await render({ state: setup({}, 'not_installed', 'installed'), data })
  assert.match(html, /Pi CLI session/)
  assert.match(html, /Installed monitors: Pi CLI/)
  assert.match(html, /Revoke local monitoring/)
  assert.doesNotMatch(html, /The Nexus desktop bridge is required|Claude Code session|guessed-worktree|guessed-project|unauthorized-project/)
  assert.match(html, /Unassigned project · workspace access not granted/)
})

test('Claude-only and combined setups list only actually installed monitors', async () => {
  const data = await snapshot([claudeSession, piSession])
  const claude = await render({ state: setup({}, 'installed', 'not_installed'), data })
  assert.match(claude, /Installed monitors: Claude Code\./)
  assert.match(claude, /Claude Code session/); assert.match(claude, /Pi CLI session/)
  assert.match(claude, /Task status unknown/)
  const both = await render({ state: setup(), data })
  assert.match(both, /Installed monitors: Claude Code, Pi CLI/)
})

test('Codex consent projection stays unsupported and never becomes an installed monitor or local session', async () => {
  const data = await snapshot([], [{ id: '122@1000.123000000', agentKind: 'codex', processAlive: true }])
  const state = setup({}, 'not_installed', 'not_installed')
  const html = await render({ state, data })
  assert.equal(state.products.codex.status, 'unsupported')
  assert.equal(state.products.codex.installed, false)
  assert.equal(state.products.codex.consentStatus, 'consent_required')
  assert.equal(state.products.codex.dryRun, true)
  assert.match(html, /value="codex"/)
  assert.match(html, /Unsupported/)
  assert.match(html, /consent required/)
  assert.match(html, /dry-run only/)
  const inputs = new Map([...html.matchAll(/<input\b[^>]*>/g)].map(match => [match[0].match(/value="([^"]+)"/)?.[1], match[0]]))
  assert.match(inputs.get('claude-code'), /checked/)
  assert.match(inputs.get('pi-cli'), /checked/)
  assert.doesNotMatch(inputs.get('codex'), /checked/)
  assert.doesNotMatch(html, /Installed monitors: Codex|Codex session|Codex 会话|Codex monitor installed|Codex 监控已安装/)
  assert.ok(data.sessions.every(row => row.agentKind !== 'codex'))
})

test('unsupported Codex metadata cannot create a local session group or increase the visible session count', async () => {
  const data = await snapshot([], [{ id: '122@1000.123000000', agentKind: 'codex', processAlive: true }])
  // The production parser rejects this row; the view must not turn accidental store data into Codex support either.
  data.sessions.push({ ...piSession, id: 'c'.repeat(64), agentKind: 'codex', sessionId: 'untrusted-codex-local-session',
    source: 'codex-hook', capabilities: ['send', 'stop'] })
  for (const locale of ['en', 'zh']) {
    const html = await render({ locale, data, state: setup({}, 'not_installed', 'not_installed') })
    assert.ok(html.includes(locale === 'en' ? 'Sessions online 0' : '会话在线 0'))
    assert.doesNotMatch(html, /Codex session|Codex 会话|untrusted-codex-local-session|Installed monitors: Codex/)
    assert.ok(html.includes(locale === 'en' ? 'Task status unknown' : '任务状态未知'))
  }
})

test('product selection submits canonical explicit products and blocks empty or Codex-only enablement', async () => {
  const interactions = {}, calls = []
  await render({ state: setup({ status: 'authorization_required', authorized: false }, 'not_installed', 'not_installed'),
    interactions, actions: { setup: products => { calls.push(products); return true } } })
  const enable = interactions.buttons.get('Enable local monitoring')
  assert.equal(typeof enable, 'function')
  interactions.products.get('claude-code')(false)
  await enable()
  assert.deepEqual(calls, [['pi-cli']])
  interactions.products.get('pi-cli')(false)
  await enable(); assert.equal(calls.length, 1, 'An empty product set never reaches the store')
  interactions.products.get('codex')(true)
  await enable(); assert.equal(calls.length, 1, 'Unsupported Codex has no authorization/install entry')
  interactions.products.get('pi-cli')(true)
  await enable(); assert.deepEqual(calls[1], ['pi-cli', 'codex'])
  interactions.terminal.localSetupBusy = true
  await enable(); assert.equal(calls.length, 2)
})

test('mixed selection keeps enablement available for the failed product beside sibling revocation', async () => {
  const state = { ...setup({}, 'installed', 'not_installed'), installErrors: { 'pi-cli': 'PI_MONITOR_FIXTURE_FAILURE' } }
  for (const locale of ['en', 'zh']) {
    const html = await render({ state, locale, operation: { status: 'ready', selectedProducts: ALL_LOCAL_PRODUCTS, installErrors: state.installErrors } })
    assert.ok(html.includes(locale === 'en' ? 'Enable local monitoring' : '启用本机监控'))
    assert.ok(html.includes(locale === 'en' ? 'Revoke local monitoring' : '撤销本机监控'))
    assert.ok(html.includes(locale === 'en' ? 'Local observation failed; other products are unaffected' : '本机观察启用失败，其他产品不受影响'))
    assert.ok(html.includes(locale === 'en' ? 'Installed monitors: Claude Code' : '已安装监控：Claude Code'))
    assert.doesNotMatch(html, /Installed monitors: Claude Code, Pi CLI|已安装监控：Claude Code, Pi CLI/)
  }
})

test('selected revoke is bound to its confirmed products, account and authorization epoch', async () => {
  const state = setup(), interactions = {}, calls = []
  const user = { currentUser: { id: 41 }, token: 'fixture.jwt.signature', revision: 1,
    captureSession() { return { owner: this.currentUser.id, token: this.token, revision: this.revision,
      storedToken: this.token, storedUser: this.currentUser.id } } }
  await render({ state, interactions, userState: user, actions: { revoke: products => { calls.push(products); return true } } })
  const open = interactions.buttons.get('Revoke local monitoring')
  assert.equal(typeof open, 'function')
  interactions.products.get('pi-cli')(false)
  open(); interactions.confirmLocalRevoke()
  assert.deepEqual(calls, [['claude-code']])
  open(); interactions.products.get('pi-cli')(true); interactions.confirmLocalRevoke()
  assert.equal(calls.length, 1, 'Changed product selection invalidates the open confirmation')
  open(); state.authorizationEpoch = '77777777-7777-4777-8777-777777777777'; interactions.confirmLocalRevoke()
  assert.equal(calls.length, 1, 'An epoch change invalidates the open confirmation')
  open(); user.currentUser.id = 42; user.token = 'other.jwt.signature'; user.revision++; interactions.confirmLocalRevoke()
  assert.equal(calls.length, 1, 'An account change cannot revoke the new account')
})

test('native cancellation, selected cleanup and unknown operations keep truthful bilingual feedback', async () => {
  for (const locale of ['en', 'zh']) {
    for (const [operation, en, zh] of [
      [{ status: 'cancelled', action: 'authorize', selectedProducts: ['pi-cli'] }, 'no new consent was granted', '未新增授权'],
      [{ status: 'ready', action: 'revoke', selectedProducts: ['claude-code'], cleanupPending: true }, 'Selected product cleanup is pending', '所选产品清理尚未完成'],
      [{ status: 'unavailable', action: 'authorize', selectedProducts: ['pi-cli'], message: '/fixture/private/exception' }, 'an unknown result is not success', '不会将未确认状态视为成功']
    ]) {
      const html = await render({ locale, operation })
      assert.ok(html.includes(locale === 'en' ? en : zh))
      assert.doesNotMatch(html, /fixture\/private\/exception|Codex monitor installed|Installed monitors: Codex/)
    }
  }
})

test('missing or forged Codex projection cannot claim supported, installed or authorized monitoring', async () => {
  for (const product of [undefined, { status: 'installed', installed: true, available: true, dryRun: false }]) {
    const state = setup({}, 'not_installed', 'not_installed')
    if (product) state.products.codex = product
    else delete state.products.codex
    const html = await render({ state })
    assert.doesNotMatch(html, /Unsupported · consent required · dry-run only|Local observation is authorized|Installed monitors: Codex|Codex session/)
    assert.match(html, product ? /Local observation component unavailable/ : /Status not returned by the local bridge/)
  }
})

test('Pi renders all observed states in both locales; turn end and shutdown never claim completion', async () => {
  for (const locale of ['en', 'zh']) {
    for (const [event, taskState, lifecycle, en, zh] of [
      ['session_start', 'idle', 'live', 'Task state: idle', '任务状态：空闲'],
      ['turn_end', 'running', 'live', 'Task state: running', '任务状态：运行中'],
      ['agent_settled', 'aborted', 'live', 'Task state: aborted', '任务状态：已中止'],
      ['session_shutdown', 'ended', 'ended', 'Session ended; task completion is not confirmed', '会话已结束，不代表任务已完成']
    ]) {
      const data = await snapshot([{ ...piSession, event, taskState, lifecycle }])
      const html = await render({ data, locale })
      assert.ok(html.includes(locale === 'en' ? en : zh), `${locale}: ${event}`)
      assert.ok(html.includes((locale === 'en' ? 'Sessions online ' : '会话在线 ') + (lifecycle === 'live' ? 1 : 0)))
      assert.doesNotMatch(html, /Task state: completed|Task status unknown|任务状态未知/)
    }
    const unmatched = await render({ locale, data: await snapshot([{ ...piSession, lifecycle: 'unmatched', processAlive: false, processId: null, sessionId: null }]) })
    assert.ok(unmatched.includes(locale === 'en' ? 'Task status unknown' : '任务状态未知'))
    assert.doesNotMatch(unmatched, /Task state: running|任务状态：运行中/)
  }
})

test('invalid Pi metadata is visibly degraded while valid Claude metadata remains rendered', async () => {
  const data = await snapshot([claudeSession, { ...piSession, instanceId: 'invalid' }])
  const html = await render({ data })
  assert.match(html, /1 Pi records or sources failed validation and were rejected/)
  assert.match(html, /Claude Code session/)
  assert.doesNotMatch(html, /Pi CLI session/)
  assert.match(html, /role="status"/)
})

test('no installed product or no valid consent cannot claim active monitoring', async () => {
  for (const state of [setup({ authorized: false, status: 'authorization_required' }), setup({ accountId: '42' }),
    setup({}, 'not_installed', 'not_installed'), { ...setup(), authorizationEpoch: null }]) {
    const html = await render({ state, data: await snapshot([], []) })
    assert.doesNotMatch(html, /Local observation is authorized|Revoke local monitoring/)
    assert.match(html, /No confirmed local Claude Code, Pi CLI or Codex processes/)
  }
  const bridge = await render({ state: setup({ status: 'bridge_required', authorized: false }), data: await snapshot([], []) })
  assert.match(bridge, /The Nexus desktop bridge is required/)
})

test('Claude live and ended sessions never infer task activity from supplied Pi-like states', async () => {
  for (const locale of ['en', 'zh']) {
    for (const lifecycle of ['live', 'ended']) {
      for (const taskState of ['idle', 'running', 'aborted', 'ended', 'completed']) {
        const data = await snapshot([{ ...claudeSession, taskState, lifecycle,
          event: lifecycle === 'ended' ? 'SessionEnd' : 'SessionStart',
          startSource: lifecycle === 'ended' ? 'end' : 'startup' }])
        assert.equal(data.sessions[0].taskState, 'unknown')
        const html = await render({ locale, data })
        assert.ok(html.includes(locale === 'en' ? 'Claude Code session' : 'Claude Code 会话'))
        assert.ok(html.includes(locale === 'en' ? 'Task status unknown' : '任务状态未知'))
        assert.doesNotMatch(html, /Task state:|task completion is not confirmed|任务状态：|不代表任务已完成/)
      }
    }
  }
})

test('process-only Pi, Claude and Codex remain unknown and never increase the session count', async () => {
  const processes = [piProcess, claudeProcess, { id: '122@1000.123000000', agentKind: 'codex', processAlive: true }]
    .map(row => ({ ...row, taskState: 'running', sessionId: 'untrusted-process-session', capabilities: ['send'] }))
  const data = await snapshot([], processes)
  for (const locale of ['en', 'zh']) {
    const html = await render({ locale, data })
    for (const product of ['Pi CLI', 'Claude Code', 'Codex']) assert.ok(html.includes(product))
    assert.ok(html.includes(locale === 'en' ? 'Sessions online 0' : '会话在线 0'))
    assert.equal(html.split(locale === 'en' ? 'Task status unknown' : '任务状态未知').length - 1, 3)
    assert.doesNotMatch(html, /untrusted-process-session|Task state: running|任务状态：运行中|Codex session|Codex 会话/)
  }
})

test('empty states distinguish bridge, consent, required sources and revocation in both locales', async () => {
  for (const locale of ['en', 'zh']) {
    for (const [status, state, en, zh] of [
      ['ready', setup({}, 'not_installed', 'not_installed'), 'No confirmed local Claude Code, Pi CLI or Codex processes.', '当前没有已确认的 Claude Code、Pi CLI 或 Codex 本机进程。'],
      ['bridge_required', setup({ status: 'bridge_required', authorized: false }), 'The Nexus desktop bridge is required; the web page does not scan this machine.', '需要 Nexus 桌面本机桥；网页不会扫描本机。'],
      ['authorization_required', setup({ status: 'authorization_required', authorized: false }), 'Local monitoring is off.', '尚未启用本机监控。'],
      // A Pi installation does not bypass the required Claude registry or imply session readiness.
      ['setup_required', setup({}, 'not_installed', 'installed'), 'Local session sources are not ready;', '本机会话来源尚未就绪，'],
      ['revoked', setup({ status: 'revoked', authorized: false }, 'not_installed', 'not_installed'), 'Local monitoring has been revoked.', '本机监控已撤销。']
    ]) {
      const html = await render({ locale, state, data: await snapshot([], [], status) })
      assert.ok(html.includes(locale === 'en' ? en : zh), `${locale}: ${status}`)
      assert.ok(html.includes(locale === 'en' ? 'Unassigned project' : '未归属项目'))
      if (status !== 'setup_required') assert.doesNotMatch(html, /Local observation is authorized|本机观察已授权|Revoke local monitoring|撤销本机监控/)
      assert.doesNotMatch(html, /Pi CLI session|Claude Code session|Pi CLI 会话|Claude Code 会话/)
    }
  }
})

test('Chinese product/task copy stays truthful and keeps workspace grouping unassigned', async () => {
  const html = await render({ locale: 'zh', state: setup({}, 'not_installed', 'installed'), data: await snapshot([piSession]) })
  assert.match(html, /Pi CLI 会话/); assert.match(html, /任务状态：运行中/)
  assert.match(html, /已安装监控：Pi CLI/); assert.match(html, /未归属项目 · 工作区未授权/)
})
