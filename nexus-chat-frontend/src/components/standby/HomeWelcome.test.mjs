import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import { resolveHandoffTargets, shouldCancelHandoffOnNavigation } from '../chat/chatAi.mjs'
import { sameAccountSession } from '../../router/navigation.js'

// Isolated regression source: no Vue mount, service import, database or model request.
// Deliberately not executed in the implementation-only stage.
const welcome = readFileSync(new URL('./HomeWelcome.vue', import.meta.url), 'utf8')
const middle = readFileSync(new URL('../layout/MiddlePanel.vue', import.meta.url), 'utf8')
const main = readFileSync(new URL('../../views/Main.vue', import.meta.url), 'utf8')
function block(source, from, to) {
  const start = source.indexOf(from), end = source.indexOf(to, start)
  assert.ok(start >= 0 && end > start, `Production source block: ${from}`)
  return source.slice(start, end)
}

function keyboardFixture({ mobile = false, loggedIn = true } = {}) {
  const props = { modelValue: '  hello  ', busy: false }
  const events = [], composing = { value: false }, motionPaused = { value: false }
  const isMobile = { value: mobile }, input = { value: { focus() { events.push(['focus']) } } }
  const expression = welcome.match(/const canSubmit = computed\(\(\) => (.*)\)/)?.[1]
  assert.ok(expression, 'the actual HomeWelcome send guard exists')
  const evaluate = new Function('props', 'composing', 'user', `return Boolean(${expression})`)
  const canSubmit = { get value() { return evaluate(props, composing, { isLoggedIn: loggedIn }) } }
  const code = block(welcome, 'async function prefill(value)', 'function updateVisibility()')
  const state = new Function('props', 'emit', 'nextTick', 'input', 'canSubmit', 'motionPaused', 'composing', 'isMobile',
    `${code}\nreturn { prefill, submit, keyDown };`)(props, (...event) => events.push(event), async () => {}, input, canSubmit, motionPaused, composing, isMobile)
  return { ...state, props, events, composing, motionPaused }
}
const key = extra => ({ key: 'Enter', preventDefault() {}, ...extra })

test('unselected chats, directory views and AI transient state unify on HomeWelcome with contextual actions and zero ComputerEye mounts', () => {
  const branch = block(middle, '<div v-else class="welcome-empty-stage">', '\n  </div>\n</template>')
  assert.match(branch, /<HomeWelcome/)
  assert.match(branch, /showDirectoryActions/)
  assert.match(branch, /openAddContact/)
  assert.match(branch, /openNewGroup/)
  assert.match(branch, /openNewChat/)
  assert.doesNotMatch(middle, /<ComputerEye\b|import ComputerEye\b/, 'MiddlePanel no longer mounts ComputerEye')
  assert.doesNotMatch(branch, /grid-overlay|standby-telemetry/)
  assert.ok(middle.indexOf('v-if="isAiAssistant"') < middle.indexOf('class="welcome-empty-stage"'))
  assert.ok(middle.indexOf('v-else-if="detailContact"') < middle.indexOf('class="welcome-empty-stage"'))
  assert.ok(middle.indexOf('v-else-if="detailGroup"') < middle.indexOf('class="welcome-empty-stage"'))
  assert.ok(middle.indexOf('v-else-if="isImConversation"') < middle.indexOf('class="welcome-empty-stage"'))
  assert.ok(readFileSync(new URL('./ComputerEye.vue', import.meta.url), 'utf8').length > 0, 'Shared ComputerEye file is preserved')
  assert.match(main, /v-model:welcome-draft="welcomeDraft"/)
  assert.match(main, /@submit-ai-prompt="sendWelcomePrompt"/)
  assert.match(main, /@open-ai="openAiAssistant"/)
})

test('the supplied original JPEG is local, unchanged, and the greeting reads real user fields', () => {
  const jpg = readFileSync(new URL('../../assets/home-welcome-avatar.jpg', import.meta.url))
  assert.equal(jpg.subarray(0, 3).toString('hex'), 'ffd8ff')
  assert.equal(createHash('sha256').update(jpg).digest('hex'), '2e8ff7de730dc1f77c0b377e0482e4f74ca8156ff06fdf33b3dca3ed338a24d0')
  assert.match(welcome, /user\.currentUser\?\.nickname\?\.trim\(\) \|\| user\.currentUser\?\.username\?\.trim\(\)/)
  assert.doesNotMatch(welcome, /Koala|https?:|<canvas|ComputerEye|智能模式|极速模式|已同步|attach_file/)
  assert.match(welcome, /width: 96px; height: 96px/)
  assert.match(welcome, /width: 112px; height: 112px/)
  assert.match(welcome, /border-radius: 50%/)
})

test('suggestions only prefill and focus; they never emit a send or business action', async () => {
  const fixture = keyboardFixture()
  await fixture.prefill('Review my code')
  assert.deepEqual(fixture.events, [['update:modelValue', 'Review my code'], ['focus']])
  fixture.props.busy = true
  await fixture.prefill('Do not replace the in-flight draft')
  assert.equal(fixture.events.length, 2)
})

test('Enter sends once; IME, legacy keyCode 229, modifiers, repeat and mobile Return do not send', () => {
  for (const extra of [{ isComposing: true }, { keyCode: 229 }, { shiftKey: true }, { ctrlKey: true }, { metaKey: true }, { altKey: true }, { repeat: true }]) {
    const fixture = keyboardFixture()
    fixture.keyDown(key(extra))
    assert.deepEqual(fixture.events, [])
  }
  const composing = keyboardFixture(); composing.composing.value = true; composing.keyDown(key())
  assert.deepEqual(composing.events, [])
  const mobile = keyboardFixture({ mobile: true }); mobile.keyDown(key())
  assert.deepEqual(mobile.events, [])
  const desktop = keyboardFixture(); desktop.keyDown(key())
  assert.deepEqual(desktop.events, [['submit', 'hello']])
})

test('empty, oversized, busy, signed-out and hidden-page submissions emit nothing', () => {
  for (const value of ['', '   ', 'x'.repeat(4001)]) {
    const fixture = keyboardFixture(); fixture.props.modelValue = value; fixture.submit()
    assert.deepEqual(fixture.events, [])
  }
  const busy = keyboardFixture(); busy.props.busy = true; busy.submit()
  const hidden = keyboardFixture(); hidden.motionPaused.value = true; hidden.submit()
  const signedOut = keyboardFixture({ loggedIn: false }); signedOut.submit()
  assert.deepEqual([...busy.events, ...hidden.events, ...signedOut.events], [])
})

test('local theme, small-screen wrapping, reduced motion, page visibility and keyboard focus are scoped', () => {
  assert.match(welcome, /<style scoped>/)
  assert.match(welcome, /:global\(\[data-theme="light"\]\) \.home-welcome/)
  assert.match(welcome, /overflow-x: hidden/)
  assert.match(welcome, /max-width: 767px/)
  assert.match(welcome, /prefers-reduced-motion: reduce/)
  assert.match(welcome, /\.motion-paused \.welcome-avatar \{ animation-play-state: paused/)
  assert.match(welcome, /addEventListener\('visibilitychange', updateVisibility\)/)
  assert.match(welcome, /removeEventListener\('visibilitychange', updateVisibility\)/)
  assert.match(welcome, /isMobile\.value && !mobileMiddleVisible\.value/)
  assert.match(welcome, /suggestion-row:focus-within \.suggestion-track \{ animation: none/)
  assert.match(welcome, /class="suggestion-group suggestion-copy" aria-hidden="true"/)
  assert.match(welcome, /tabindex="-1"/)
})

function mainFixture(overrides = {}) {
  const calls = [], watchers = []
  const ref = value => ({ value })
  const computed = read => ({ get value() { return read() } })
  const provider = { id: 21, defaultModel: 'synthetic-model', displayName: 'Synthetic channel', hasApiKey: true }
  const agentProvidersStore = { chatProviders: [provider], loaded: true, loading: false, lastError: null,
    configurationFor() { return { state: overrides.configurationState || 'configured', provider, stale: false } }, async fetchAll() {} }
  const initialView = overrides.view || 'chats'
  const route = { name: 'Main', fullPath: initialView === 'chats' ? '/main' : `/main?view=${initialView}`, query: { ...(overrides.query || {}) } }
  const activeView = ref(initialView), isAiChat = ref(false)
  const selectedContactId = ref(overrides.contactId ?? null)
  const selectedGroupId = ref(overrides.groupId ?? null)
  const ENTRANCE_PHASE = { IDLE: 'idle', ENTERING: 'entering' }
  const tavernEntrance = { state: { phase: overrides.tavernPhase || ENTRANCE_PHASE.IDLE } }
  const displayTarget = ref(null), contentPending = ref(false), navigationGeneration = ref(0)
  const chatStore = { activeChat: null }
  const fixtureToken = Symbol('isolated session identity')
  const account = { revision: 1, owner: 7, token: fixtureToken, storedToken: fixtureToken, storedUser: '{"id":7}' }
  const userStore = { currentUser: { id: 7 }, token: account.token, isLoggedIn: true, captureSession: () => ({ ...account }) }
  function watch(read, callback) { watchers.push({ read, callback, previous: read() }) }
  function flush() {
    for (const watcher of watchers) {
      const next = watcher.read(), previous = watcher.previous
      const changed = Array.isArray(next) && Array.isArray(previous)
        ? next.length !== previous.length || next.some((value, index) => !Object.is(value, previous[index]))
        : !Object.is(next, previous)
      if (changed) { watcher.previous = next; watcher.callback(next, previous) }
    }
  }
  const agentStore = {
    sessionId: null, streaming: false, switching: false,
    async newSession() { calls.push(['create']); const sid = overrides.create ? await overrides.create() : 'session-home'; this.sessionId = sid; return sid },
    async sendMessage(text, ...options) { calls.push(['send', text, options]); if (overrides.send) await overrides.send(text) }
  }
  const workspace = {
    select(sid) { calls.push(['select', sid]) },
    async loadScope(sid) { calls.push(['scope', sid]); if (overrides.scope) await overrides.scope(sid) }
  }
  async function setActiveView() {
    calls.push(['open'])
    route.fullPath = overrides.destination || '/main?view=ai'; activeView.value = overrides.destination ? 'groups' : 'ai'
    // The existing mobile route effect clears the chat before it is explicitly activated.
    chatStore.activeChat = null; isAiChat.value = false
    flush()
  }
  function activateAssistantChat() {
    calls.push(['activate'])
    chatStore.activeChat = { id: 'ai-assistant', type: 'AI' }; isAiChat.value = true
    flush()
  }
  async function openMainTarget(target) {
    ++navigationGeneration.value
    await setActiveView()
    if (activeView.value !== 'ai') return false
    displayTarget.value = { ...target, generation: navigationGeneration.value, owner: account.owner, account: userStore.captureSession() }
    activateAssistantChat()
    return true
  }
  const handoffState = block(main, 'const middlePanelRef = ref(null)', '\nonBeforeUnmount(() => {')
  const context = block(main, 'function captureMainContext() {', '\nfunction canonicalCurrent')
  const code = block(main, "const welcomeDraft = ref('')", '\nconst agentHistoryFocusSignal')
  const state = new Function('ref', 'computed', 'settings', 'agentProvidersStore', 'watch', 'nextTick', 'displayTarget', 'contentPending', 'navigationGeneration', 'sameAccountSession', 'openMainTarget', 'route', 'activeView', 'chatStore', 'userStore', 'agentStore', 'AI_ASSISTANT_CHAT_ID', 'isAiChat', 'selectedContactId', 'selectedGroupId', 'tavernEntrance', 'ENTRANCE_PHASE', 'useAgentWorkspaceStore', 'router', 'mainLocation', 'resolveHandoffTargets', 'shouldCancelHandoffOnNavigation', 'viewBeforeTavern', 'chatBeforeTavern', 'ElMessage', 't',
    `let mainAlive = true;\n${handoffState}\n${context}\n${code}\nreturn { welcomeDraft, welcomeBusy, welcomeError, welcomeProvidersOpen, welcomeModelConfiguration, handleWelcomeManageProviders, sendWelcomePrompt, destroy() { mainAlive = false; resetHandoffState() } };`)(
    ref, computed, { locale: 'en' }, agentProvidersStore, watch, async () => {}, displayTarget, contentPending, navigationGeneration, sameAccountSession, openMainTarget, route, activeView, chatStore, userStore, agentStore, 'ai-assistant', isAiChat, selectedContactId, selectedGroupId, tavernEntrance, ENTRANCE_PHASE, () => workspace,
    { resolve: () => ({ fullPath: '/main?view=ai' }) }, () => ({}), resolveHandoffTargets, shouldCancelHandoffOnNavigation, ref(null), ref(null),
    { error: value => calls.push(['error', value]) }, value => value)
  state.welcomeDraft.value = '  hello  '
  return { ...state, calls, account, userStore, agentStore, route, activeView, chatStore, selectedContactId, selectedGroupId, tavernEntrance, displayTarget, navigationGeneration, flush }
}
const deferred = () => { let resolve; const promise = new Promise(done => { resolve = done }); return { promise, resolve } }

test('homepage send creates and selects a fresh session, loads its binding, opens AI, then uses the existing send action', async () => {
  const fixture = mainFixture()
  await fixture.sendWelcomePrompt('hello')
  assert.deepEqual(fixture.calls, [['create'], ['select', 'session-home'], ['scope', 'session-home'], ['open'], ['activate'], ['send', 'hello', []]])
  assert.equal(fixture.welcomeDraft.value, '')
  assert.equal(fixture.welcomeBusy.value, false)
})

test('scope or send failures retain the draft; scope failure never opens or sends', async () => {
  const scope = mainFixture({ scope: async () => { throw new Error('Scope unavailable') } })
  await scope.sendWelcomePrompt('hello')
  assert.deepEqual(scope.calls.map(call => call[0]), ['create', 'select', 'scope'])
  assert.equal(scope.welcomeDraft.value, '  hello  ')
  assert.equal(scope.welcomeError.value, 'Scope unavailable')
  assert.equal(scope.welcomeBusy.value, false)
  const send = mainFixture({ send: async () => { throw new Error('Send failed') } })
  await send.sendWelcomePrompt('hello')
  assert.equal(send.welcomeDraft.value, '  hello  ')
  assert.deepEqual(send.calls.at(-1), ['error', 'Send failed'])
})

test('double submission, streaming and an already open conversation cannot create another session', async () => {
  const creation = deferred(), fixture = mainFixture({ create: () => creation.promise })
  const first = fixture.sendWelcomePrompt('hello')
  await fixture.sendWelcomePrompt('hello')
  assert.deepEqual(fixture.calls, [['create']])
  creation.resolve('session-home'); await first
  const streaming = mainFixture(); streaming.agentStore.streaming = true; await streaming.sendWelcomePrompt('hello')
  const active = mainFixture(); active.chatStore.activeChat = { id: 'existing-chat' }; await active.sendWelcomePrompt('hello')
  assert.deepEqual([...streaming.calls, ...active.calls], [])
})

test('leaving home, changing account, unmounting or losing AI navigation prevents a late prompt from being sent', async () => {
  for (const cancel of [
    f => { f.route.fullPath = '/main?view=contacts'; f.activeView.value = 'contacts'; f.flush() },
    f => { f.account.revision++; f.account.owner = 8; f.userStore.currentUser = { id: 8 }; f.flush() },
    f => f.destroy()
  ]) {
    const creation = deferred(), fixture = mainFixture({ create: () => creation.promise })
    const request = fixture.sendWelcomePrompt('hello')
    cancel(fixture); creation.resolve('session-home'); await request
    assert.deepEqual(fixture.calls, [['create']])
  }
  const navigation = mainFixture({ destination: '/main?view=groups' })
  await navigation.sendWelcomePrompt('hello')
  assert.equal(navigation.calls.some(call => call[0] === 'send'), false)
})

test('unselected contacts, groups and transient AI empty states can submit welcome prompts, while open details and tavern remain blocked', async () => {
  for (const view of ['contacts', 'groups', 'ai']) {
    const fixture = mainFixture({ view })
    await fixture.sendWelcomePrompt('hello')
    assert.deepEqual(fixture.calls, [['create'], ['select', 'session-home'], ['scope', 'session-home'], ['open'], ['activate'], ['send', 'hello', []]], view)
    assert.equal(fixture.welcomeDraft.value, '')
    assert.equal(fixture.welcomeBusy.value, false)
  }

  for (const blocked of [
    mainFixture({ view: 'contacts', contactId: 42 }),
    mainFixture({ view: 'contacts', query: { contactId: '42' } }),
    mainFixture({ view: 'groups', groupId: 9 }),
    mainFixture({ view: 'groups', query: { groupId: '9' } }),
    mainFixture({ view: 'companion' }),
    mainFixture({ view: 'chats', tavernPhase: 'entering' })
  ]) {
    await blocked.sendWelcomePrompt('hello')
    assert.deepEqual(blocked.calls, [])
  }

  const creation = deferred()
  const openedDetailMidFlight = mainFixture({ view: 'contacts', create: () => creation.promise })
  const pending = openedDetailMidFlight.sendWelcomePrompt('hello')
  openedDetailMidFlight.selectedContactId.value = 12
  openedDetailMidFlight.flush()
  creation.resolve('session-home')
  await pending
  assert.deepEqual(openedDetailMidFlight.calls, [['create']])
})

test('initial input gets the shared provider configuration through Main, MiddlePanel and HomeWelcome', () => {
  assert.match(main, /welcomeModelConfiguration = computed\(\(\) => agentProvidersStore\.configurationFor\(agentStore\.activeProviderId\)\)/)
  assert.match(main, /:welcome-model-configuration="welcomeModelConfiguration"/)
  assert.match(middle, /:model-configuration="props\.welcomeModelConfiguration"/)
  assert.match(welcome, /<ModelChannelSwitcher[^>]*:configuration="modelConfiguration"/)
  assert.match(main, /@welcome-select-provider="handleWelcomeSelectProvider"/)
  assert.match(main, /@welcome-manage-providers="handleWelcomeManageProviders"/)
  assert.doesNotMatch(main, /welcomeEffortShort[^\n]*未接入/)
  assert.match(main, /welcomeEffortShort[^\n]*默认/)
})

test('loading, failed and unconfigured model states block both keyboard and Main submission without losing a draft', async () => {
  for (const state of ['loading', 'failed', 'unconfigured']) {
    const keyboard = keyboardFixture()
    keyboard.props.modelConfiguration = { state }
    keyboard.keyDown(key())
    assert.deepEqual(keyboard.events, [])
    assert.equal(keyboard.props.modelValue, '  hello  ')
    const fixture = mainFixture({ configurationState: state })
    await fixture.sendWelcomePrompt('hello')
    assert.deepEqual(fixture.calls, [])
    assert.equal(fixture.welcomeDraft.value, '  hello  ')
    assert.match(fixture.welcomeError.value, new RegExp(state))
  }
  const configured = keyboardFixture()
  configured.props.modelConfiguration = { state: 'configured' }
  configured.keyDown(key())
  assert.deepEqual(configured.events, [['submit', 'hello']])
})

test('model management opens the existing settings without creating a conversation or sending', () => {
  const fixture = mainFixture()
  fixture.handleWelcomeManageProviders()
  assert.equal(fixture.welcomeProvidersOpen.value, true)
  assert.deepEqual(fixture.calls, [])
  const busy = mainFixture(); busy.welcomeBusy.value = true; busy.handleWelcomeManageProviders()
  assert.equal(busy.welcomeProvidersOpen.value, false)
  assert.deepEqual(busy.calls, [])
})
