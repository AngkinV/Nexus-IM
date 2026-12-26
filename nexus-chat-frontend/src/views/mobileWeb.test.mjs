import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { parse as parseJavaScript } from '@babel/parser'
import { compileScript, compileTemplate, parse as parseSfc } from '@vue/compiler-sfc'
import { baseParse } from '@vue/compiler-dom'
import { computed, reactive, ref, shallowRef } from 'vue'
import { readMainState, sameAccountSession } from '../router/navigation.js'

const root = new URL('../../', import.meta.url)
const readSource = path => readFileSync(new URL(path, root), 'utf8')

// Execute the production declarations without starting their service imports or mount hooks.
function productionCode(path, names) {
  const source = readSource(path)
  const script = path.endsWith('.vue') ? parseSfc(source).descriptor.scriptSetup.content : source
  const nodes = parseJavaScript(script, { sourceType: 'module' }).program.body.map(node => node.declaration || node)
  return names.map(name => {
    const node = nodes.find(node => node.id?.name === name || node.declarations?.some(item => item.id.name === name))
    assert.ok(node, `${path}: ${name}`)
    if (node.type === 'FunctionDeclaration') return script.slice(node.start, node.end)
    const binding = node.declarations.find(item => item.id.name === name)
    return `const ${script.slice(binding.start, binding.end)};`
  }).join('\n')
}

function templateNodes(path) {
  const template = parseSfc(readSource(path)).descriptor.template.content
  const compiled = compileTemplate({ source: template, filename: path, id: 'mobile-regression' })
  assert.deepEqual(compiled.errors, [], path)
  const visit = node => [node, ...(node.children || []).flatMap(visit)]
  return visit(baseParse(template))
}

const mainNames = [
  'activeView', 'compactWorkbench', 'NAV_COLLAPSE_KEY', 'LIST_COLLAPSE_KEY', 'paneFold',
  'navCollapsed', 'listCollapsed', 'toggleNav', 'toggleList', 'toggleCinematic',
  'showRightPanel', 'mobileRoleChatOpen', 'viewBeforeTavern', 'chatBeforeTavern',
  'displayTarget', 'navigationGeneration', 'contentPending', 'agentCreation', 'isAiChat', 'isRoleConversation', 'mobileMiddleVisible', 'returnToMobileList'
]
const mainCode = productionCode('src/views/Main.vue', mainNames)
const assistantCode = productionCode('src/stores/agent.js', ['AI_ASSISTANT_CHAT_ID'])

function mainFixture({ mobile = true, width = mobile ? 390 : 1440, view = 'chats', saved = [] } = {}) {
  const route = reactive({ name: 'Main', query: { view } })
  const isMobile = ref(mobile)
  const viewportWidth = ref(width)
  const values = new Map(saved)
  const writes = []
  const calls = { clear: 0 }
  const chatStore = reactive({
    activeChat: null,
    clearActiveChat() { calls.clear++; this.activeChat = null }
  })
  const companionStore = reactive({ activeRole: null, rolesOwnerId: 11 })
  const account = { revision: 1, owner: 11, token: 'synthetic', storedToken: 'synthetic', storedUser: '{"id":11}' }
  const userStore = { currentUser: { id: 11 }, captureSession: () => ({ ...account }) }
  const agentStore = reactive({ sessionId: 'fixture-session' })
  let state
  const setActiveView = () => { chatStore.clearActiveChat(); state.displayTarget.value = null; state.mobileRoleChatOpen.value = false }
  const localStorage = { getItem: key => values.get(key), setItem: (key, value) => { writes.push([key, value]); values.set(key, value) } }
  state = new Function('ref', 'shallowRef', 'computed', 'readMainState', 'sameAccountSession', 'route', 'width', 'isMobile', 'localStorage', 'chatStore', 'companionStore', 'agentStore', 'userStore', 'setActiveView',
    `${assistantCode}\n${mainCode}\nreturn { ${mainNames.filter(name => name !== 'paneFold').join(', ')}, AI_ASSISTANT_CHAT_ID };`)(
    ref, shallowRef, computed, readMainState, sameAccountSession, route, viewportWidth, isMobile, localStorage, chatStore, companionStore, agentStore, userStore, setActiveView)
  const select = (kind, id) => { state.displayTarget.value = { kind, id, sessionId: agentStore.sessionId, owner: 11, account, generation: state.navigationGeneration.value } }
  return { ...state, route, width: viewportWidth, isMobile, values, writes, calls, chatStore, companionStore, select }
}

test('ordinary chat becomes visible only in its own mobile module and returns to the list', () => {
  const state = mainFixture()
  assert.equal(state.mobileMiddleVisible.value, false)
  state.chatStore.activeChat = { id: 'fixture-chat', type: 'PRIVATE' }
  assert.equal(state.mobileMiddleVisible.value, false, 'a cached pointer alone is not an explicit entry')
  state.select('chat', 'fixture-chat')
  assert.equal(state.mobileMiddleVisible.value, true)
  state.showRightPanel.value = true
  state.returnToMobileList()
  assert.equal(state.mobileMiddleVisible.value, false)
  assert.equal(state.showRightPanel.value, false)
  assert.equal(state.calls.clear, 1)
})

for (const view of ['contacts', 'groups']) {
  test(`a previously active chat cannot cover the ${view} directory on mobile`, () => {
    const state = mainFixture({ view })
    state.chatStore.activeChat = { id: 'fixture-chat', type: 'GROUP' }
    assert.equal(state.mobileMiddleVisible.value, false)
    assert.equal(state.chatStore.activeChat.id, 'fixture-chat')
    assert.equal(state.calls.clear, 0)
  })
}

test('mobile AI opens only an assistant conversation and returns without changing pane preferences', () => {
  const state = mainFixture({ view: 'ai', saved: [['prism.navCollapsed', '1'], ['prism.listCollapsed', '1']] })
  state.chatStore.activeChat = { id: 'fixture-chat', type: 'PRIVATE' }
  assert.equal(state.mobileMiddleVisible.value, false)
  state.chatStore.activeChat = { id: state.AI_ASSISTANT_CHAT_ID, type: 'AI' }
  assert.equal(state.mobileMiddleVisible.value, false, 'bare ai does not reopen the cache')
  state.select('agent', state.AI_ASSISTANT_CHAT_ID)
  assert.equal(state.mobileMiddleVisible.value, true)
  state.toggleList()
  assert.equal(state.mobileMiddleVisible.value, false)
  assert.deepEqual(state.writes, [])
  assert.equal(state.navCollapsed.value, true)
  assert.equal(state.listCollapsed.value, true)
})

test('role list return preserves the role and the tavern return conversation', () => {
  const state = mainFixture({ view: 'companion' })
  state.companionStore.activeRole = { id: 'fixture-role' }
  state.viewBeforeTavern.value = 'chats'
  state.chatBeforeTavern.value = { id: 'fixture-chat' }
  assert.equal(state.mobileMiddleVisible.value, false)
  state.select('role', 'fixture-role')
  state.mobileRoleChatOpen.value = true
  assert.equal(state.mobileMiddleVisible.value, true)
  state.returnToMobileList()
  assert.equal(state.mobileMiddleVisible.value, false)
  assert.equal(state.companionStore.activeRole.id, 'fixture-role')
  assert.equal(state.viewBeforeTavern.value, 'chats')
  assert.equal(state.chatBeforeTavern.value.id, 'fixture-chat')
  assert.equal(state.calls.clear, 0)
})

test('mobile fold shortcuts never overwrite the desktop fold bucket', () => {
  const state = mainFixture({ saved: [['prism.navCollapsed', '1'], ['prism.listCollapsed', '0']] })
  state.toggleNav()
  state.toggleCinematic()
  state.toggleList()
  assert.deepEqual(state.writes, [])
  assert.deepEqual([...state.values], [['prism.navCollapsed', '1'], ['prism.listCollapsed', '0']])
})

test('desktop fold controls retain their existing persistent behavior', () => {
  const state = mainFixture({ mobile: false })
  state.toggleNav()
  state.toggleList()
  assert.deepEqual(state.writes, [['prism.navCollapsed', '1'], ['prism.listCollapsed', '1']])
  state.toggleCinematic()
  assert.equal(state.navCollapsed.value, false)
  assert.equal(state.listCollapsed.value, false)
  assert.equal(state.calls.clear, 0)
})

test('tablet AI fold changes and resizing preserve saved desktop preferences', () => {
  const state = mainFixture({ mobile: false, width: 900, view: 'ai', saved: [['prism.navCollapsed', '0'], ['prism.listCollapsed', '1']] })
  assert.equal(state.navCollapsed.value, true)
  state.toggleNav()
  assert.equal(state.navCollapsed.value, false)
  assert.deepEqual(state.writes, [])
  state.width.value = 1440
  assert.equal(state.navCollapsed.value, false)
  assert.equal(state.listCollapsed.value, true)
  state.width.value = 390
  state.isMobile.value = true
  state.width.value = 1440
  state.isMobile.value = false
  assert.deepEqual(state.writes, [])
  assert.deepEqual([...state.values], [['prism.navCollapsed', '0'], ['prism.listCollapsed', '1']])
})

const viewportCode = productionCode('src/App.vue', ['landscapePhone', 'isMobile', 'viewport', 'updateViewport'])
function viewportFixture(width, visualViewport, landscapePhone = false) {
  const window = { innerWidth: width, visualViewport, matchMedia: () => ({ matches: landscapePhone }) }
  const properties = new Map()
  const document = { documentElement: { style: { setProperty: (key, value) => properties.set(key, value), removeProperty: key => properties.delete(key) } } }
  const state = new Function('ref', 'window', 'document', `${viewportCode}\nreturn { isMobile, updateViewport };`)(ref, window, document)
  return { ...state, window, properties }
}

test('the real viewport handler follows mobile browser chrome and keyboard height', () => {
  const viewport = { height: 780, scale: 1 }
  const state = viewportFixture(390, viewport)
  state.updateViewport()
  assert.equal(state.properties.get('--app-height'), '780px')
  viewport.height = 340
  state.updateViewport()
  assert.equal(state.properties.get('--app-height'), '340px')
  assert.equal(state.isMobile.value, true)
})

test('desktop resize and pinch zoom release the inline height to CSS', () => {
  const viewport = { height: 780, scale: 1 }
  const state = viewportFixture(390, viewport)
  state.updateViewport()
  viewport.scale = 2
  state.updateViewport()
  assert.equal(state.properties.has('--app-height'), false)
  viewport.scale = 1
  state.updateViewport()
  state.window.innerWidth = 1440
  state.updateViewport()
  assert.equal(state.properties.has('--app-height'), false)
  assert.equal(state.isMobile.value, false)
})

test('the phone breakpoint is inclusive and browsers without VisualViewport use CSS', () => {
  const state = viewportFixture(768, undefined)
  state.updateViewport()
  assert.equal(state.isMobile.value, true)
  assert.equal(state.properties.size, 0)
  state.window.innerWidth = 769
  state.updateViewport()
  assert.equal(state.isMobile.value, false)
})

test('a short touch landscape viewport uses the same mobile shell and dynamic height', () => {
  const state = viewportFixture(844, { height: 390, scale: 1 }, true)
  state.updateViewport()
  assert.equal(state.isMobile.value, true)
  assert.equal(state.properties.get('--app-height'), '390px')
  const desktop = viewportFixture(844, { height: 390, scale: 1 })
  desktop.updateViewport()
  assert.equal(desktop.isMobile.value, false)
  assert.equal(desktop.properties.has('--app-height'), false)
})

test('switching into the mobile layout keeps an explicitly opened role conversation visible', () => {
  const state = mainFixture({ mobile: false, view: 'companion' })
  state.companionStore.activeRole = { id: 'fixture-role' }
  state.select('role', 'fixture-role')
  const script = parseSfc(readSource('src/views/Main.vue')).descriptor.scriptSetup.content
  const watcher = parseJavaScript(script, { sourceType: 'module' }).program.body.find(node =>
    node.expression?.callee?.name === 'watch' && node.expression.arguments[0].name === 'isMobile')
  const callback = watcher.expression.arguments[1]
  const resize = new Function('isRoleConversation', 'mobileRoleChatOpen',
    `return (${script.slice(callback.start, callback.end)});`)(state.isRoleConversation, state.mobileRoleChatOpen)
  state.isMobile.value = true
  resize(true)
  assert.equal(state.mobileMiddleVisible.value, true)
  assert.equal(state.calls.clear, 0)
  assert.deepEqual(state.writes, [])
})

test('Main binds role and ordinary panes to the tested visibility state and keeps the tavern exit', () => {
  const nodes = templateNodes('src/views/Main.vue')
  for (const tag of ['RoleChatView', 'MiddlePanel']) {
    const pane = nodes.find(node => node.tag === tag)
    const binding = name => pane.props.find(prop => prop.name === 'bind' && prop.arg?.content === name)?.exp?.content
    assert.equal(new Function('mobileMiddleVisible', `return (${binding('class')});`)(true)['mobile-active'], true, tag)
    assert.equal(new Function('isMobile', 'mobileMiddleVisible', `return (${binding('inert')});`)(true, false), true, tag)
    assert.equal(new Function('isMobile', 'mobileMiddleVisible', `return (${binding('inert')});`)(false, false), false, tag)
  }
  const role = nodes.find(node => node.tag === 'RoleChatView')
  assert.equal(role.props.find(prop => prop.name === 'on' && prop.arg?.content === 'back').exp.content, 'closeRoleChat')
})

test('reselecting the active mobile navigation tab returns to its list without clearing another module context', () => {
  const item = templateNodes('src/components/layout/NavRail.vue').find(node => node.tag === 'a')
  const expression = item.props.find(prop => prop.name === 'on' && prop.arg?.content === 'click').exp.content
  const calls = []
  const click = new Function('isMobile', 'activeView', 'item', 'returnToMobileList', 'setActiveView', expression)
  const back = () => calls.push('list'), navigate = view => calls.push(view)
  click(true, 'chats', { key: 'chats' }, back, navigate)
  assert.deepEqual(calls, ['list'])
  calls.length = 0
  click(true, 'chats', { key: 'companion' }, back, navigate)
  assert.deepEqual(calls, ['companion'])
  calls.length = 0
  click(false, 'chats', { key: 'chats' }, back, navigate)
  assert.deepEqual(calls, ['chats'])
})

const roleSelectionCode = productionCode('src/components/companion/RoleList.vue', ['stillCurrent', 'selectRole'])
function roleFixture() {
  const userStore = { currentUser: { id: 'fixture-owner' } }
  const reply = Promise.withResolvers()
  const calls = { select: 0, open: 0 }
  const companionStore = {
    ownerEpoch: 1, activeRoleId: 'fixture-active',
    isUserCurrent: id => id === userStore.currentUser.id,
    async setActiveRole(_userId, roleId) { calls.select++; await reply.promise; this.activeRoleId = roleId }
  }
  const select = new Function('userStore', 'companionStore', 'alive', 'openRoleConversation', 'captureMainContext', `${roleSelectionCode}\nreturn selectRole;`)(
    userStore, companionStore, true, () => calls.open++, () => () => true)
  return { select, reply, calls, userStore, companionStore }
}

test('the already-selected role still opens the mobile pane without a redundant selection request', async () => {
  const state = roleFixture()
  await state.select({ id: 'fixture-active' })
  assert.equal(state.calls.select, 0)
  assert.equal(state.calls.open, 1)
})

test('a newly selected role opens after the selection response', async () => {
  const state = roleFixture()
  const request = state.select({ id: 'fixture-next' })
  assert.equal(state.calls.open, 0)
  state.reply.resolve()
  await request
  assert.equal(state.companionStore.activeRoleId, 'fixture-next')
  assert.equal(state.calls.open, 1)
})

test('a stale role selection response cannot open the mobile pane for a changed account', async () => {
  const state = roleFixture()
  const request = state.select({ id: 'fixture-next' })
  state.companionStore.ownerEpoch++
  state.userStore.currentUser = { id: 'fixture-other-owner' }
  state.reply.resolve()
  await request
  assert.equal(state.calls.open, 0)
})

test('Main standalone viewport fallback works without the App provider and reacts to resize', () => {
  const window = { innerWidth: 390, innerHeight: 844, coarse: false,
    matchMedia() { return { matches: this.coarse && this.innerWidth <= 1024 && this.innerHeight <= 480 } } }
  const code = productionCode('src/views/Main.vue', ['readPhoneViewport', 'fallbackMobile', 'isMobile', 'handleResize'])
  const width = ref(window.innerWidth)
  const state = new Function('window', 'ref', 'inject', 'width', `${code}\nreturn { isMobile, handleResize };`)(window, ref, (_, fallback) => fallback, width)
  assert.equal(state.isMobile.value, true)
  window.innerWidth = 1440
  state.handleResize()
  assert.equal(state.isMobile.value, false)
  window.innerWidth = 844
  window.innerHeight = 390
  window.coarse = true
  state.handleResize()
  assert.equal(state.isMobile.value, true)
  assert.equal(width.value, 844)
})

test('the App provider remains authoritative when a standalone fallback also exists', () => {
  const window = { innerWidth: 390, matchMedia: () => ({ matches: false }) }
  const injected = ref(false)
  const code = productionCode('src/views/Main.vue', ['readPhoneViewport', 'fallbackMobile', 'isMobile', 'handleResize'])
  const state = new Function('window', 'ref', 'inject', 'width', `${code}\nreturn { isMobile, handleResize };`)(window, ref, () => injected, ref(window.innerWidth))
  state.handleResize()
  assert.equal(state.isMobile, injected)
  assert.equal(state.isMobile.value, false, 'the local fallback cannot overwrite the root provider')
  injected.value = true
  assert.equal(state.isMobile.value, true)
})

function composerFixture(mobile = true, resolvedTheme = 'dark') {
  const isMobile = ref(mobile)
  const settings = reactive({ resolvedTheme })
  const calls = { sends: [], uploads: 0, messages: [], focus: 0 }
  const names = ['content', 'mobileToolsVisible', 'mobileEmojiVisible', 'pickerTheme', 'showComingSoon', 'triggerUpload', 'chooseMobileAction', 'closeMobilePopovers', 'onEmoji', 'handleEnter', 'sendMessage']
  const code = productionCode('src/components/chat/MessageInput.vue', names)
  const state = new Function('ref', 'computed', 'settings', 'isMobile', 'emit', 'fileUploadRef', 'editorRef', 'nextTick', 'ElMessage', 't', 'alive', 'draftContext', `${code}\nreturn { ${names.join(', ')} };`)(
    ref, computed, settings, isMobile, (event, payload) => calls.sends.push([event, payload]), { value: { trigger() { calls.uploads++ } } },
    { value: { focus() { calls.focus++ } } }, callback => { callback?.(); return Promise.resolve() },
    { info(message) { calls.messages.push(message) } }, key => key, true, () => () => true)
  state.content.value = 'keep draft'
  return { ...state, calls, isMobile, settings }
}

test('phone Return creates a line instead of sending a compact composer draft', () => {
  const state = composerFixture()
  let prevented = 0
  state.handleEnter({ preventDefault() { prevented++ } })
  assert.equal(prevented, 0)
  assert.deepEqual(state.calls.sends, [])
  assert.equal(state.content.value, 'keep draft')
})

test('desktop Shift+Enter preserves the browser newline action', () => {
  const state = composerFixture(false)
  let prevented = 0
  state.handleEnter({ shiftKey: true, preventDefault() { prevented++ } })
  assert.equal(prevented, 0)
  assert.deepEqual(state.calls.sends, [])
})

test('desktop Enter retains the real send event and clears only a nonempty draft', () => {
  const state = composerFixture(false)
  let prevented = 0
  state.handleEnter({ preventDefault() { prevented++ } })
  assert.equal(prevented, 1)
  assert.deepEqual(state.calls.sends, [['send', 'keep draft']])
  assert.equal(state.content.value, '')
  state.handleEnter({ preventDefault() { prevented++ } })
  assert.equal(state.calls.sends.length, 1, 'an empty draft is never sent')
})

test('IME composition and the legacy 229 event never send or consume Enter', () => {
  for (const event of [{ isComposing: true }, { keyCode: 229 }]) {
    const state = composerFixture(false)
    let prevented = 0
    state.handleEnter({ ...event, preventDefault() { prevented++ } })
    assert.equal(prevented, 0)
    assert.deepEqual(state.calls.sends, [])
    assert.equal(state.content.value, 'keep draft')
  }
})

test('the compact menu preserves attachment/image triggers, the emoji picker and the original coming-soon voice entry', () => {
  const state = composerFixture()
  state.mobileToolsVisible.value = true
  state.chooseMobileAction('file')
  state.chooseMobileAction('image')
  assert.equal(state.calls.uploads, 2)
  assert.equal(state.mobileToolsVisible.value, false)
  state.chooseMobileAction('emoji')
  assert.equal(state.mobileEmojiVisible.value, true)
  assert.equal(state.pickerTheme.value, 'dark')
  state.settings.resolvedTheme = 'light'
  assert.equal(state.pickerTheme.value, 'light', 'an already-open emoji picker tracks live theme changes')
  state.chooseMobileAction('voice')
  assert.deepEqual(state.calls.messages, ['common.comingSoon'])
  state.chooseMobileAction('unknown')
  assert.equal(state.calls.uploads, 2)
  assert.deepEqual(state.calls.sends, [])
})

test('phone emoji selection closes the picker and restores the editor while desktop selection keeps its old behavior', () => {
  const phone = composerFixture()
  phone.mobileEmojiVisible.value = true
  phone.onEmoji({ i: '🙂' })
  assert.equal(phone.content.value, 'keep draft🙂')
  assert.equal(phone.mobileEmojiVisible.value, false)
  assert.equal(phone.calls.focus, 1)
  const desktop = composerFixture(false)
  desktop.mobileEmojiVisible.value = true
  desktop.onEmoji({ i: '🙂' })
  assert.equal(desktop.content.value, 'keep draft🙂')
  assert.equal(desktop.mobileEmojiVisible.value, true)
  assert.equal(desktop.calls.focus, 0)
})

test('leaving the phone pane or changing layout closes compact popovers without clearing its draft', () => {
  const state = composerFixture()
  state.mobileToolsVisible.value = true
  state.mobileEmojiVisible.value = true
  state.closeMobilePopovers()
  assert.equal(state.mobileToolsVisible.value, false)
  assert.equal(state.mobileEmojiVisible.value, false)
  assert.equal(state.content.value, 'keep draft')
  assert.match(readSource('src/components/chat/MessageInput.vue'), /watch\(\[isMobile, paneVisible, navigationGeneration\], closeMobilePopovers, \{ flush: 'sync' \}\)/)
})

const editedVueFiles = [
  'src/App.vue', 'src/views/Main.vue', 'src/views/Settings.vue', 'src/views/Profile.vue', 'src/views/UserProfile.vue',
  'src/views/companion/RoleChatView.vue', 'src/components/layout/NavRail.vue', 'src/components/layout/TopBar.vue',
  'src/components/layout/LeftPanel.vue', 'src/components/layout/MiddlePanel.vue', 'src/components/chat/MessageInput.vue',
  'src/components/chat/MessageList.vue', 'src/components/common/EditProfileModal.vue', 'src/components/companion/RoleList.vue',
  'src/components/companion/ModelSettingsPanel.vue', 'src/components/profile/AccountSecurityModule.vue',
  'src/components/profile/SocialModule.vue', 'src/components/agent/AgentChatView.vue', 'src/components/agent/AgentComposer.vue',
  'src/components/agent/AgentSessionList.vue', 'src/components/agent/AgentScopePanel.vue', 'src/components/agent/AgentMcpManager.vue',
  'src/components/agent/AgentProviderSettings.vue', 'src/components/agent/KnowledgeBaseManager.vue',
  'src/components/agent/KnowledgeBaseSelector.vue', 'src/components/agent/ProviderModelPicker.vue', 'src/components/agent/ModelChannelSwitcher.vue'
]

for (const path of editedVueFiles) {
  test(`${path} compiles through the actual Vue SFC compiler`, () => {
    const parsed = parseSfc(readSource(path), { filename: path })
    assert.deepEqual(parsed.errors, [], path)
    const script = compileScript(parsed.descriptor, { id: 'mobile-regression' })
    const template = compileTemplate({ source: parsed.descriptor.template.content, filename: path, id: 'mobile-regression',
      compilerOptions: { bindingMetadata: script.bindings } })
    assert.deepEqual(template.errors, [], path)
  })
}

test('the changed interface uses existing aligned English and Chinese translation keys', () => {
  const en = JSON.parse(readSource('src/locales/en.json'))
  const zh = JSON.parse(readSource('src/locales/zh.json'))
  const keys = (value, prefix = '') => Object.entries(value).flatMap(([key, item]) =>
    typeof item === 'object' ? keys(item, `${prefix}${key}.`) : [`${prefix}${key}`]).sort()
  assert.deepEqual(keys(en), keys(zh))
  assert.equal(en.common.close, 'Close')
  assert.equal(zh.common.close, '关闭')
})

// D UI SOURCE_ONLY / NOT RUN. No new runner/compiler invocation was made in the source window.
// Extract the actual three SFC callbacks; use real Pinia/API/CORE2 and the existing harness,
// replacing only HTTP, memory-Dexie nesting/abort and rendered geometry.
const uiDeferred = () => { let resolve; const promise = new Promise(done => { resolve = done }); return { promise, resolve } }
function uiGate() {
  const entered = uiDeferred(), release = uiDeferred()
  return { entered: entered.promise, release: release.resolve, wait(signal) {
    entered.resolve()
    return new Promise((resolve, reject) => {
      const cleanup = () => signal?.removeEventListener('abort', abort)
      const abort = () => { cleanup(); reject(Object.assign(new Error('Synthetic UI HTTP abort'), { code: 'ERR_CANCELED' })) }
      if (signal?.aborted) return abort()
      signal?.addEventListener('abort', abort, { once: true })
      release.promise.then(value => { cleanup(); resolve(value) }, reject)
    })
  } }
}
async function ownedReadUiFixture(t) {
  const { createRealFrontendHarness } = await import('../test/support/realFrontendHarness.mjs')
  const harness = await createRealFrontendHarness()
  let closeUi = async () => {}
  t.after(async () => { try { await closeUi() } finally { await harness.close() } })
  const { watch, nextTick } = await harness.loadPackage('vue')
  const { useUserStore } = await harness.load('@/stores/user.js')
  const { useChatStore } = await harness.load('@/stores/chat.js')
  const { useMessageStore } = await harness.load('@/stores/message.js')
  const { useContactStore } = await harness.load('@/stores/contact.js')
  const { useConnectionStore } = await harness.load('@/stores/connection.js')
  const { default: apiClient, messageAPI, resolveFileUrl } = await harness.load('@/services/api.js')
  const { default: syncService } = await harness.load('@/services/syncService.js')
  const { default: offlineStore } = await harness.load('@/services/offlineStore.js')
  const { getCacheDatabase } = await harness.load('@/services/db.js')
  const { isValidServerMessageId } = await harness.load('@/components/chat/chatAi.mjs')
  const userStore = useUserStore(), token = '{{SECRET_7dt48f4v}}'
  localStorage.clear(); localStorage.setItem('user', '{"id":42}'); localStorage.setItem('token', token)
  userStore.currentUser = { id: 42 }; userStore.token = token
  const db = getCacheDatabase(), transaction = db.transaction.bind(db)
  let scoped
  t.mock.method(db, 'transaction', function (mode, ...args) {
    const callback = args.pop()
    if (scoped) return Promise.resolve().then(() => callback(scoped))
    return transaction(mode, ...args, async () => {
      const tx = { active: true, aborted: false, abort() { this.aborted = true } }; scoped = tx
      try { const result = await callback(tx); if (tx.aborted) throw new Error('Synthetic cache abort'); return result }
      finally { tx.active = false; scoped = null }
    })
  })
  const chatStore = useChatStore(), messageStore = useMessageStore(), contactStore = useContactStore(), connectionStore = useConnectionStore()
  const rows = [101, 201].map((id, index) => ({ id, chatId: 7, sequenceNumber: index + 1, revision: 5,
    author: { type: index ? 'USER' : 'AGENT', id: index ? '9' : 'ui-source-agent' }, senderId: index ? 9 : null,
    clientMsgId: `ui-${id}`, content: `retained-${id}`, messageType: 'TEXT', createdAt: '2026-12-18T13:34:00',
    isRead: false, canEdit: false, canRecall: false }))
  chatStore.chats.push({ id: 7, type: 'GROUP', unreadCount: 2 }); chatStore.activeChat = chatStore.chats[0]
  messageStore.setMessages(7, rows)
  await offlineStore.saveMessages(rows); await offlineStore.saveChat({ ...chatStore.chats[0], _socialOwner: 42 })
  await db.syncMeta.put({ key: 'revision', timestamp: '5' })
  const f = { harness, userStore, chatStore, messageStore, connectionStore, db, nextTick, calls: [], reads: [], events: [], errors: [], stops: [],
    visibleIds: [101], context: true, scopeKey: ref('owned-ui-scope'), stateGate: null, invalidDelta: false,
    rawUnread: 2, unknown: false, refusal: null, didPut: false, through: 101 }
  const state = () => ({ chatId: 7, reader: { type: 'USER', id: 42 }, userId: 42,
    proof: f.unknown ? 'UNPROVABLE' : 'PROVEN', readWatermark: f.unknown ? null : f.didPut ? f.through === 201 ? 2 : 1 : 0,
    readThrough: f.unknown || !f.didPut ? null : { messageId: f.through, sequenceNumber: f.through === 201 ? 2 : 1 },
    latest: { messageId: 201, sequenceNumber: 2 }, unreadCount: f.unknown ? null : f.didPut ? f.through === 201 ? 0 : 1 : 2,
    knownUnreadCount: f.unknown ? 1 : f.didPut ? f.through === 201 ? 0 : 1 : 2, unknownMessageCount: f.unknown ? 1 : 0,
    storedUnreadCount: f.unknown ? 2 : f.didPut ? f.through === 201 ? 0 : 1 : 2,
    revision: f.didPut ? f.through === 201 ? 12 : 11 : 10, issues: f.unknown ? ['MISSING_READ_STATUS'] : [] })
  const adapter = apiClient.defaults.adapter
  t.after(() => { apiClient.defaults.adapter = adapter })
  apiClient.defaults.adapter = async config => {
    f.calls.push({ method: config.method, url: config.url, params: { ...config.params } })
    const stage = config.url.endsWith('/read-state') ? 'state' : config.url.endsWith('/read') ? 'put' : 'other'
    if (stage === 'state' && f.stateGate) await f.stateGate.wait(config.signal)
    if (config.url === '/messages/chat/7' && f.historyGate) await f.historyGate.wait(config.signal)
    if (f.refusal?.stage === stage) throw Object.assign(new Error('Synthetic UI read refusal'), { config, response: { status: f.refusal.status } })
    let data
    if (config.url === '/sync/delta') data = { messages: [], chats: [{ id: 7, type: 'GROUP', unreadCount: f.rawUnread }], contacts: [],
      authoritativeChatIds: [7], bootstrapChatIds: [], removedChatIds: [], upperRevision: 10, nextRevision: 10, nextId: 0,
      revision: 10, hasMore: false, cursorReliable: !f.invalidDelta }
    else if (stage === 'state') data = state()
    else if (stage === 'put') { assert.equal(config.params.throughMessageId != null, true, 'no automatic ALL'); f.didPut = true; f.through = Number(config.params.throughMessageId) }
    else if (config.url === '/messages/chat/7' || config.url === '/messages/chat/7/around/101') data = rows
    else assert.match(config.url, /^\/messages\/\d+\/delivered$/, 'no model/agent/message publication or made-up endpoint')
    return { config, status: stage === 'put' ? 204 : 200, statusText: 'Synthetic', headers: {}, data: structuredClone(data) }
  }
  const rectangle = { top: 0, bottom: 400, left: 0, right: 600 }
  const nodes = () => rows.map(row => ({ dataset: { messageId: String(row.id) }, isConnected: true, offsetHeight: 40,
    getBoundingClientRect: () => ({ ...rectangle, top: f.visibleIds.includes(row.id) ? 0 : 500, bottom: f.visibleIds.includes(row.id) ? 40 : 540 }) }))
  const el = { isConnected: true, scrollTop: 0, scrollHeight: 1000, clientHeight: 400,
    getBoundingClientRect: () => rectangle, querySelectorAll: nodes }
  t.mock.method(document, 'querySelectorAll', selector => selector === '.message-list' ? [el] : [])
  const uiSource = readSource('src/components/layout/MiddlePanel.vue')
  const uiStart = uiSource.indexOf('// D UI: only owned CORE2'), uiEnd = uiSource.indexOf('// End D UI owned-read callbacks.')
  assert.ok(uiStart > 0 && uiEnd > uiStart)
  const activeView = ref('chats'), navigationGeneration = ref(1), displayTarget = ref({ kind: 'chat', id: 7 })
  const currentMessages = computed(() => messageStore.getMessages(chatStore.activeChat?.id))
  const isImConversation = computed(() => f.context && activeView.value === 'chats')
  const messageListRef = ref(null), messageLocation = ref(null)
  const env = { ref, computed, nextTick, watch: (...args) => { const stop = watch(...args); f.stops.push(stop); return stop },
    document, chatStore, messageStore, userStore, connectionStore, syncService, offlineStore, messageAPI, resolveFileUrl, currentMessages,
    activeView, navigationGeneration, displayTarget, isImConversation, captureMainContext: () => () => f.context,
    sameAccountSession, agentStore: { sessionId: 'as_ui_source' }, workspace: { sessionId: 'as_ui_source' },
    summaryGestureContextKey: f.scopeKey, messageListRef, messageLocation, isValidServerMessageId,
    AI_ASSISTANT_CHAT_ID: 'ai-assistant', ElMessage: { error: value => f.errors.push(value) }, t: key => key }
  const history = productionCode('src/components/layout/MiddlePanel.vue', ['beginHistoryRequest', 'normalizeRows', 'persistHistory', 'loadMessages', 'loadMoreMessages', 'handleSummarySource'])
  f.ui = new Function('env', `const { ref, computed, nextTick, watch, document, chatStore, messageStore, userStore, connectionStore,
    syncService, offlineStore, messageAPI, resolveFileUrl, currentMessages, activeView, navigationGeneration, displayTarget, isImConversation,
    captureMainContext, sameAccountSession, agentStore, workspace, summaryGestureContextKey, messageListRef, messageLocation,
    isValidServerMessageId, AI_ASSISTANT_CHAT_ID, ElMessage, t } = env;
    let panelAlive = true, historyRequest = 0, nextHistoryPage = 0;
    const isLoadingMessages = ref(false), loadingOlder = ref(false), hasOlder = ref(false), messageLoadError = ref(false);
    ${uiSource.slice(uiStart, uiEnd)}
    const observedReads = [], originalRead = requestReadState;
    requestReadState = (...args) => { const promise = originalRead(...args); observedReads.push(promise); return promise };
    ${history}
    return { requestReadState, refreshReadState, handleVisibleReady, awaitReadOnlyNavigation, handleSummarySource, loadMessages,
      ownedReadSnapshot, readStateBusy, readStateText, readStateDetail, cancelReadUi, cancelHiddenReads, observedReads };`)(env)
  const messageCode = productionCode('src/components/chat/MessageList.vue', ['cancelVisibleReady', 'noteUserScroll', 'emitVisibleReady', 'captureAnchor', 'restoreAnchor', 'handleScroll', 'scrollToBottom', 'scrollToMessage'])
  f.list = new Function('env', `const { ref, nextTick, document, userStore, sameAccountSession, el, props, emit } = env;
    const listRef = ref(el), pendingNew = ref(0);
    let followBottom = true, savedAnchor = null, scrollGeneration = 0, disposed = false, userScrollIntent = null, visibleReadyGeneration = 0;
    ${messageCode}
    return { cancelVisibleReady, noteUserScroll, emitVisibleReady, handleScroll, scrollToBottom, scrollToMessage };`)
    ({ ref, nextTick, document, userStore, sameAccountSession, el,
      props: { get chatId() { return chatStore.activeChat?.id }, hasOlder: false, loadingOlder: false },
      emit: (name, data) => { f.events.push({ name, data }); if (name === 'visibleReady') void f.ui.handleVisibleReady(data) } })
  messageListRef.value = f.list
  f.el = el; f.location = messageLocation
  f.settleReads = () => Promise.allSettled(f.ui.observedReads)
  f.assertNoPublish = () => assert.equal(f.calls.some(call => /\/agent\/|\/providers\/|\/chat\/completions/.test(call.url) || call.url === '/messages'), false)
  closeUi = async () => {
    f.ui.cancelReadUi(); document.removeEventListener('visibilitychange', f.ui.cancelHiddenReads)
    for (const stop of f.stops) stop()
    await f.settleReads()
  }
  return f
}

test('D UI actual open/load/scroll readiness performs finite reads once; programmatic source scroll never becomes a read gesture', async t => {
  const f = await ownedReadUiFixture(t)
  assert.equal(f.ui.ownedReadSnapshot.value, null); assert.equal(f.ui.readStateBusy.value, false)
  assert.equal(await f.list.emitVisibleReady('open'), true); await f.settleReads()
  assert.deepEqual(f.calls.filter(call => call.method === 'put').map(call => call.params.throughMessageId), ['101'])
  assert.match(f.ui.readStateText.value, /PROVEN.*水位 1.*准确未读 1/)
  await f.ui.loadMessages(f.chatStore.activeChat); await f.settleReads()
  assert.equal(f.calls.filter(call => call.method === 'put').length, 1, 'same loaded boundary is rechecked by real proof, not a permanent bool')
  f.list.noteUserScroll({ type: 'wheel', isTrusted: true, target: f.el })
  await f.list.scrollToMessage(201); f.list.handleScroll(); await f.nextTick(); await f.settleReads()
  assert.equal(f.events.length, 1, 'programmatic source jump consumes no user-scroll readiness')
  f.visibleIds = [201]
  f.list.noteUserScroll({ type: 'wheel', isTrusted: true, target: f.el }); f.list.handleScroll(); f.list.handleScroll()
  await f.nextTick(); await f.settleReads()
  assert.equal(f.events.length, 2, 'one explicit scroll intent is consumed once')
  assert.deepEqual(f.calls.filter(call => call.method === 'put').map(call => call.params.throughMessageId), ['101', '201'])
  assert.equal(f.messageStore.getMessages(7).length, 2); f.assertNoPublish()
})

test('D UI one real connected transition waits for the shared committed sync and never loops on unchanged connection status', async t => {
  const f = await ownedReadUiFixture(t), held = uiGate(); f.stateGate = held
  f.connectionStore.markConnected()
  await held.entered
  assert.equal(f.ui.readStateBusy.value, true); assert.equal(f.calls.filter(call => call.method === 'put').length, 0)
  assert.equal(f.calls[0].url, '/sync/delta'); assert.equal((await f.db.syncMeta.get('revision')).timestamp, '10')
  held.release(); await f.settleReads()
  const count = f.calls.length
  f.connectionStore.markConnected(); await f.nextTick(); await f.settleReads()
  assert.equal(f.calls.length, count); assert.equal(f.calls.filter(call => call.method === 'put').length, 1)
  assert.equal(f.ui.readStateBusy.value, false); f.assertNoPublish()
})

test('D UI read-only navigation cancels queued readiness and old load completion, but never suppresses a later explicit visible gesture', async t => {
  const f = await ownedReadUiFixture(t)
  const oldReady = f.list.emitVisibleReady('scroll')
  await f.ui.awaitReadOnlyNavigation(() => true)
  assert.equal(await oldReady, false); assert.equal(f.events.length, 0)
  const history = uiGate(); f.historyGate = history
  const loading = f.ui.loadMessages(f.chatStore.activeChat)
  await history.entered
  try { await f.ui.awaitReadOnlyNavigation(() => true) } finally { history.release() }
  await loading; await f.settleReads()
  assert.equal(f.calls.filter(call => call.method === 'put').length, 0, 'old load cannot shadow-write after a source/summary read-only gesture')
  assert.equal(await f.list.emitVisibleReady('scroll'), true); await f.settleReads()
  assert.deepEqual(f.calls.filter(call => call.method === 'put').map(call => call.params.throughMessageId), ['101'])
  assert.equal(f.messageStore.getMessages(7).length, 2); f.assertNoPublish()
})

test('D UI hidden or late account/chat/Scope cancellation blocks writes and clears only the local Promise loader', async t => {
  for (const kind of ['hidden', 'account-context', 'chat', 'Scope']) await t.test(kind, async t => {
    const f = await ownedReadUiFixture(t), held = uiGate(); f.stateGate = held
    const pending = kind === 'Scope' ? f.ui.handleSummarySource({ owner: '42', sessionId: 'as_ui_source', chatId: 7,
      source: { chatId: 7, messageId: 101 } }) : f.ui.requestReadState(true)
    await held.entered; assert.equal(f.ui.readStateBusy.value, true)
    if (kind === 'hidden') { document.visibilityState = 'hidden'; document.dispatchEvent(new Event('visibilitychange')) }
    if (kind === 'account-context') f.userStore.currentUser = { id: 42, nickname: 'new-USER-context' }
    if (kind === 'chat') f.chatStore.activeChat = { id: 8, type: 'GROUP' }
    if (kind === 'Scope') f.scopeKey.value = 'different-selected-Scope'
    held.release()
    if (kind === 'Scope') assert.equal(await pending, false)
    else await assert.rejects(pending)
    await f.settleReads()
    assert.equal(f.ui.readStateBusy.value, false); assert.equal(f.calls.filter(call => call.method === 'put').length, 0)
    assert.equal((await f.db.messages.toArray()).length, 2)
    if (kind === 'hidden') { assert.equal(await f.list.emitVisibleReady('open'), false); document.visibilityState = 'visible' }
    f.assertNoPublish()
  })
})

test('D UI UNKNOWN/issues/403/409 are real owned outcomes and never turn a raw count zero into read success', async t => {
  for (const kind of ['UNKNOWN', '403', '409']) await t.test(kind, async t => {
    const f = await ownedReadUiFixture(t); f.rawUnread = 0
    if (kind === 'UNKNOWN') f.unknown = true
    else f.refusal = { stage: kind === '409' ? 'put' : 'state', status: Number(kind) }
    if (kind === 'UNKNOWN') {
      const result = await f.ui.requestReadState(false)
      assert.equal(result.status, 'UNKNOWN'); assert.equal(result.state.unreadCount, null)
      assert.match(f.ui.readStateText.value, /UNKNOWN.*MISSING_READ_STATUS/)
    } else { await assert.rejects(f.ui.requestReadState(kind === '409')); assert.match(f.ui.readStateText.value, new RegExp(kind)) }
    assert.equal(f.chatStore.chats[0].unreadCount, 2); assert.equal((await f.db.chats.get(7)).unreadCount, 2)
    assert.equal(f.messageStore.getMessages(7).length, 2); assert.equal(f.ui.readStateBusy.value, false)
    f.assertNoPublish()
  })
})

test('D UI read-only hole-fill failure cannot jump or publish; original selected source and messages remain', async t => {
  const f = await ownedReadUiFixture(t); f.invalidDelta = true
  const event = { owner: '42', sessionId: 'as_ui_source', chatId: 7, source: { chatId: 7, messageId: 101 } }
  assert.equal(await f.ui.handleSummarySource(event), false)
  assert.equal(f.location.value, null); assert.equal(f.calls.filter(call => call.url.includes('/around/')).length, 0)
  assert.equal(f.calls.filter(call => call.method === 'put').length, 0)
  assert.equal(f.chatStore.chats[0].unreadCount, 2); assert.equal(f.messageStore.getMessages(7).length, 2)
  assert.equal((await f.db.syncMeta.get('revision')).timestamp, '5'); assert.equal(f.ui.readStateBusy.value, false)
  f.assertNoPublish()
  const list = readSource('src/components/chat/MessageList.vue')
  const watcher = list.slice(list.indexOf('watch(() => [props.chatId'), list.indexOf('onMounted(() => {\n  scrollToBottom()'))
  assert.doesNotMatch(watcher, /emitVisibleReady|syncChatReadState|markVisibleChatAsRead/)
})
