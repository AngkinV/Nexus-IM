import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createPinia, setActivePinia } from 'pinia'
import {
  useSettingsStore,
  resolveThemeMode,
  applyDocumentTheme,
  sanitizeSettings,
  DEFAULT_SETTINGS,
  SETTINGS_TIMING
} from './settings.js'
import { __setKeyStoreForTests, decryptValue, isEnvelope } from '../utils/secureStorage.js'

const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms))
const rootDir = new URL('../../', import.meta.url)
const readSource = (relPath) => readFileSync(new URL(relPath, rootDir), 'utf8')

function createFakeDom() {
  const classes = new Set()
  const meta = {
    content: '#131316',
    setAttribute(name, value) {
      if (name === 'content') this.content = value
    }
  }
  const styleProps = new Map()
  const documentElement = {
    dataset: {},
    classList: {
      contains: (name) => classes.has(name),
      toggle(name, force) {
        if (force === undefined) {
          if (classes.has(name)) { classes.delete(name); return false }
          classes.add(name)
          return true
        }
        if (force) classes.add(name)
        else classes.delete(name)
        return Boolean(force)
      }
    },
    style: {
      colorScheme: '',
      setProperty: (k, v) => styleProps.set(k, v),
      removeProperty: (k) => styleProps.delete(k)
    }
  }
  return {
    meta,
    classes,
    documentElement,
    querySelector: (selector) => (selector === 'meta[name="theme-color"]' ? meta : null)
  }
}

function createFakeWindow(initialPrefersLight = false) {
  const mediaListeners = new Set()
  const windowListeners = new Map()
  const media = {
    matches: initialPrefersLight,
    addEventListener(type, fn) { if (type === 'change') mediaListeners.add(fn) },
    removeEventListener(type, fn) { if (type === 'change') mediaListeners.delete(fn) },
    emitChange(matches) {
      media.matches = matches
      for (const fn of [...mediaListeners]) fn({ matches })
    }
  }
  return {
    media,
    matchMedia: () => media,
    addEventListener(type, fn) {
      if (!windowListeners.has(type)) windowListeners.set(type, new Set())
      windowListeners.get(type).add(fn)
    },
    removeEventListener(type, fn) {
      windowListeners.get(type)?.delete(fn)
    },
    dispatch(type) {
      for (const fn of [...(windowListeners.get(type) || [])]) fn()
    }
  }
}

function memoryKeyStore() {
  const keys = new Map()
  return {
    keys,
    async get(id) { return keys.get(id) ?? null },
    async getOrPut(id, candidate) {
      if (!keys.has(id)) keys.set(id, candidate)
      return keys.get(id)
    },
    async delete(id) { keys.delete(id) }
  }
}

let disk
let fakeDom
let fakeWin
let originalTiming
const live = []

test.beforeEach(() => {
  originalTiming = { ...SETTINGS_TIMING }
  disk = new Map()
  globalThis.localStorage = {
    getItem: (k) => (disk.has(k) ? disk.get(k) : null),
    setItem: (k, v) => { disk.set(k, String(v)) },
    removeItem: (k) => { disk.delete(k) }
  }
  __setKeyStoreForTests(memoryKeyStore())
  fakeDom = createFakeDom()
  fakeWin = createFakeWindow(false)
  globalThis.document = fakeDom
  globalThis.window = fakeWin
})

test.afterEach(async () => {
  for (const store of live.splice(0)) {
    store.bindAccountApi(null)
    await store.switchUser(null)
    store.$dispose()
  }
  Object.assign(SETTINGS_TIMING, originalTiming)
  delete globalThis.document
  delete globalThis.window
})

function newStore() {
  setActivePinia(createPinia())
  const store = useSettingsStore()
  live.push(store)
  return store
}

test('resolveThemeMode and sanitizeSettings normalize valid and invalid themes', () => {
  assert.equal(resolveThemeMode('light', false), 'light')
  assert.equal(resolveThemeMode('dark', true), 'dark')
  assert.equal(resolveThemeMode('auto', false), 'dark')
  assert.equal(resolveThemeMode('auto', true), 'light')
  assert.equal(resolveThemeMode('unknown', true), 'dark')
  assert.equal(sanitizeSettings({ theme: 'light' }).theme, 'light')
  assert.equal(sanitizeSettings({ theme: 'auto' }).theme, 'auto')
  assert.equal(sanitizeSettings({ theme: 'sepia' }).theme, DEFAULT_SETTINGS.theme)
})

test('resolvedTheme tracks auto media changes, toggleTheme flips cleanly, and DOM stays synced', async () => {
  const store = newStore()
  await store.switchUser(1)
  assert.equal(store.theme, 'dark')
  assert.equal(store.resolvedTheme, 'dark')
  assert.equal(fakeDom.documentElement.dataset.theme, 'dark')
  assert.equal(fakeDom.classes.has('dark'), true)
  assert.equal(fakeDom.classes.has('light'), false)
  assert.equal(fakeDom.documentElement.style.colorScheme, 'dark')
  assert.equal(fakeDom.meta.content, '#131316')

  store.theme = 'auto'
  assert.equal(store.resolvedTheme, 'dark')
  fakeWin.media.emitChange(true)
  assert.equal(store.resolvedTheme, 'light')
  assert.equal(fakeDom.documentElement.dataset.theme, 'light')
  assert.equal(fakeDom.classes.has('light'), true)
  assert.equal(fakeDom.classes.has('dark'), false)
  assert.equal(fakeDom.documentElement.style.colorScheme, 'light')
  assert.equal(fakeDom.meta.content, '#f4f4f6')

  store.toggleTheme()
  assert.equal(store.theme, 'dark')
  assert.equal(store.resolvedTheme, 'dark')

  applyDocumentTheme('light')
  assert.equal(fakeDom.documentElement.dataset.theme, 'light')
})

test('toggleTheme refuses edits while settings are not ready or busy', async () => {
  const store = newStore()
  assert.equal(store.ready, false)
  store.toggleTheme()
  assert.equal(store.theme, 'dark')

  await store.switchUser(1)
  assert.equal(store.ready, true)
  store.toggleTheme()
  assert.equal(store.theme, 'light')
  await store.flushLocal()

  const keyStore = memoryKeyStore()
  let release
  const hold = new Promise((resolve) => { release = resolve })
  const getOrPut = keyStore.getOrPut.bind(keyStore)
  keyStore.getOrPut = async (id, key) => {
    await hold
    return getOrPut(id, key)
  }
  __setKeyStoreForTests(keyStore)
  const pending = store.setEncryption(true)
  assert.equal(store.busy, true)
  store.toggleTheme()
  assert.equal(store.theme, 'light', 'edits during busy barrier are ignored')
  release()
  await pending
})

test('theme persists immediately without 120ms debounce in both plain and encrypted modes, without plaintext leaks', async () => {
  SETTINGS_TIMING.localWriteMs = 250
  const store = newStore()
  await store.switchUser(1)

  store.zoomPercent = 130
  await wait(25)
  assert.equal(disk.has('nexus.settings.1'), false, 'slider writes still coalesce on debounce timer')

  store.toggleTheme()
  await wait(25)
  const plain = JSON.parse(disk.get('nexus.settings.1'))
  assert.equal(plain.theme, 'light')
  assert.equal(plain.zoomPercent, 130)

  await store.setEncryption(true)
  store.toggleTheme()
  await wait(30)
  const rawEncrypted = disk.get('nexus.settings.1')
  const parsed = JSON.parse(rawEncrypted)
  assert.equal(isEnvelope(parsed), true, 'encrypted account stays encrypted on immediate theme write')
  assert.equal(/"theme"\s*:/.test(rawEncrypted), false, 'no plaintext theme key in encrypted blob')
  const decrypted = await decryptValue(parsed, 1)
  assert.equal(decrypted.theme, 'dark')
})

test('pagehide flushes unencrypted debounced writes synchronously and kicks off encrypted writes without plaintext', async () => {
  SETTINGS_TIMING.localWriteMs = 250
  const store = newStore()
  await store.switchUser(1)

  store.zoomPercent = 145
  fakeWin.dispatch('pagehide')
  assert.equal(JSON.parse(disk.get('nexus.settings.1')).zoomPercent, 145)

  await store.setEncryption(true)
  store.zoomPercent = 160
  fakeWin.dispatch('pagehide')
  await store.flushLocal()
  const raw = disk.get('nexus.settings.1')
  assert.equal(isEnvelope(JSON.parse(raw)), true)
  assert.equal((await decryptValue(JSON.parse(raw), 1)).zoomPercent, 160)
})

test('TopBar, MessageInput, MessageList and locales enforce busy disablement and live single-source picker theme', () => {
  const topBar = readSource('src/components/layout/TopBar.vue')
  assert.match(topBar, /const themeToggleDisabled = computed\(\(\) => !settings\.ready \|\| settings\.busy\)/)
  assert.match(topBar, /:disabled="themeToggleDisabled"/)
  assert.match(topBar, /:aria-busy="themeToggleDisabled"/)
  assert.match(topBar, /topBar\.themeBusy/)

  const zh = JSON.parse(readSource('src/locales/zh.json'))
  const en = JSON.parse(readSource('src/locales/en.json'))
  assert.deepEqual(Object.keys(zh.topBar).sort(), Object.keys(en.topBar).sort())
  assert.ok(zh.topBar.themeBusy && en.topBar.themeBusy)

  for (const relPath of ['src/components/chat/MessageInput.vue', 'src/components/chat/MessageList.vue']) {
    const src = readSource(relPath)
    assert.match(src, /const pickerTheme = computed\(\(\) => settings\.resolvedTheme\)/, relPath)
    assert.match(src, /<EmojiPicker[\s\S]*?:key="pickerTheme"[\s\S]*?:theme="pickerTheme"/, relPath)
    assert.doesNotMatch(src, /currentTheme\s*=\s*\(\)\s*=>\s*['"]dark['"]/, relPath)
  }
})

test('anonymous session reaches ready=true & busy=false so Login theme toggle stays usable, and batch-2 selectors use semantic tokens', async () => {
  const store = newStore()
  await store.switchUser(null)
  assert.equal(store.ready, true)
  assert.equal(store.busy, false)
  store.toggleTheme()
  assert.equal(store.theme, 'light')
  assert.equal(disk.size, 0, 'signed-out toggle does not write per-account buckets')

  const login = readSource('src/views/Login.vue')
  assert.match(login, /const themeToggleDisabled = computed\(\(\) => !settings\.ready \|\| settings\.busy\)/)
  assert.match(login, /:disabled="themeToggleDisabled"/)
  assert.match(login, /:aria-busy="themeToggleDisabled"/)

  const settingsView = readSource('src/views/Settings.vue')
  assert.match(settingsView, /const themeControlsDisabled = computed\(\(\) => !settings\.ready \|\| settings\.busy\)/)
  assert.match(settingsView, /:disabled="themeControlsDisabled"/)
  assert.match(settingsView, /:aria-busy="themeControlsDisabled"/)

  assert.match(readSource('src/components/agent/AgentChatView.vue'), /--wb-base:var\(--nx-bg\)/)
  assert.match(readSource('src/views/companion/RoleChatView.vue'), /\.role-composer-box\s*\{[\s\S]*?background:\s*var\(--nx-floating-bg\)/)
  assert.match(readSource('src/components/layout/RightPanel.vue'), /\.right-panel\s*\{[\s\S]*?background:\s*var\(--nx-bg-rail\)/)
  const msgList = readSource('src/components/chat/MessageList.vue')
  assert.match(msgList, /\.bubble-in\s*\{[\s\S]*?background:\s*var\(--tg-message-in\)/)
  assert.match(msgList, /\.bubble-out\s*\{[\s\S]*?background:\s*var\(--tg-message-out\)/)
  assert.match(msgList, /filter:\s*grayscale\(100%\)\s*contrast\(1\.05\)/)
  const profile = readSource('src/views/Profile.vue')
  assert.match(profile, /\.profile-main\s*\{[\s\S]*?background:\s*var\(--nx-bg\)/)
  assert.doesNotMatch(profile, /#1c2540|#2563eb|#60a5fa|#3b82f6/i)
  assert.match(readSource('src/components/contact/ContactList.vue'), /\.contact-row\.selected\s*\{[\s\S]*?background:\s*var\(--nx-surface-active\)/)
  assert.match(readSource('src/components/chat/GroupList.vue'), /\.group-item\.active\s*\{[\s\S]*?background:\s*var\(--nx-surface-active\)/)
  const searchModal = readSource('src/components/chat/SearchMessagesModal.vue')
  assert.match(searchModal, /\.sender-name\s*\{[\s\S]*?color:\s*var\(--nx-text-primary\)/)
  assert.match(searchModal, /\.message-text :deep\(mark\)\s*\{[\s\S]*?background:\s*var\(--nx-tint-3\);[\s\S]*?color:\s*var\(--nx-text-strong\)/)
})

test('batch-3 panel selectors use paired semantic tokens without forced dark overrides', () => {
  const userProfile = readSource('src/views/UserProfile.vue')
  assert.match(userProfile, /\.back-btn\s*\{[\s\S]*?background:\s*var\(--nx-surface\);[\s\S]*?color:\s*var\(--nx-text-primary\)/)
  assert.doesNotMatch(userProfile, /#1b1b1e\s*!important/i)
  assert.match(userProfile, /\.social-link:hover\s*\{[\s\S]*?background:\s*var\(--nx-primary\);[\s\S]*?color:\s*var\(--nx-on-primary\)/)
  assert.match(userProfile, /\.status-dot\.online\s*\{[\s\S]*?background:\s*var\(--tg-online\)/)
  assert.match(userProfile, /\.online-text\s*\{[\s\S]*?color:\s*var\(--tg-online\)/)

  const drawer = readSource('src/components/agent/AgentArtifactDrawer.vue')
  assert.doesNotMatch(drawer, /color-scheme:\s*dark/i)
  assert.match(drawer, /:global\(\.el-drawer\.agent-artifact-drawer\)\s*\{[\s\S]*?--paper:\s*var\(--nx-bg\);[\s\S]*?--ink:\s*var\(--nx-text-primary\)/)
  assert.match(drawer, /:global\(\.agent-artifact-drawer \.el-drawer__header\),\s*:global\(\.agent-artifact-drawer \.el-drawer__footer\)\s*\{[\s\S]*?background:\s*var\(--nx-surface\)/)
  assert.match(drawer, /\.primary\s*\{\s*background:\s*var\(--nx-primary\);\s*color:\s*var\(--nx-on-primary-strong\)/)

  const middle = readSource('src/components/layout/MiddlePanel.vue')
  assert.match(middle, /\.middle-panel\s*\{[\s\S]*?background:\s*var\(--nx-bg-chat\)/)
  assert.match(middle, /\.chat-name\s*\{[\s\S]*?color:\s*var\(--nx-text-strong\)/)
  assert.match(middle, /\.status-dot\.online\s*\{[\s\S]*?background:\s*var\(--tg-online\)/)
  assert.match(middle, /\.standby-btn\.primary\s*\{[\s\S]*?background:\s*var\(--nx-primary\);[\s\S]*?color:\s*var\(--nx-on-primary\)/)

  const dossier = readSource('src/components/companion/RoleDossier.vue')
  assert.match(dossier, /\.dossier\s*\{[\s\S]*?background:\s*var\(--nx-bg-rail\)/)
  assert.match(dossier, /\.dossier-name\s*\{[\s\S]*?color:\s*var\(--nx-text-strong\)/)
  assert.match(dossier, /\.memory-card\s*\{[\s\S]*?background:\s*var\(--nx-surface\)/)

  const security = readSource('src/components/profile/AccountSecurityModule.vue')
  assert.match(security, /\.panel :deep\(\.el-button--primary\)\s*\{[\s\S]*?--el-button-bg-color:\s*var\(--nx-primary\);[\s\S]*?--el-button-text-color:\s*var\(--nx-on-primary\)/)
  assert.match(security, /\.security-dialog \.el-button--primary\s*\{[\s\S]*?--el-button-bg-color:\s*var\(--nx-primary\);[\s\S]*?--el-button-text-color:\s*var\(--nx-on-primary\)/)
  assert.match(security, /\.blue,\s*\.green,\s*\.purple,\s*\.orange,\s*\.teal\s*\{[\s\S]*?background:\s*var\(--nx-tint-2\);\s*color:\s*var\(--nx-text-primary\)/)
  assert.match(security, /\.row-sub\.ok\s*\{\s*color:\s*var\(--tg-online\);/)
  assert.match(security, /\.row-sub\.fail\s*\{\s*color:\s*var\(--nx-danger\);/)

  const trace = readSource('src/components/agent/AgentTrace.vue')
  assert.match(trace, /\.thought-ribbon\{[^}]*background:var\(--wb-panel,var\(--nx-surface\)\);[^}]*color:var\(--nx-text-primary\)/)
  assert.match(trace, /\.thought-ribbon :deep\(\.el-tag\)\{[^}]*background:var\(--nx-surface-raised\);color:var\(--nx-text-primary\)/)

  const board = readSource('src/components/agent/AgentExecutionBoard.vue')
  assert.match(board, /\.execution-board\{[^}]*background:var\(--wb-panel,var\(--nx-surface\)\);[^}]*color:var\(--nx-text-primary\)/)
  assert.match(board, /\.execution-board :deep\(\.el-tag\)\{[^}]*background:var\(--nx-surface-raised\);border-color:var\(--nx-border\);color:var\(--nx-text-primary\)/)
  assert.match(board, /\.board-toggle:hover,\.execution-board\.open \.board-toggle\{background:var\(--nx-surface-hover\);border-color:var\(--nx-border-hover\);color:var\(--nx-text-strong\)\}/)
  assert.match(board, /\.bust-cell\{[^}]*background:#101010;/)
})

test('batch-4 workbench subcomponents use paired semantic tokens without dark-only overrides', () => {
  const composer = readSource('src/components/agent/AgentComposer.vue')
  assert.match(composer, /caret-color:var\(--field-caret\)/)
  assert.match(composer, /\.send\{background:var\(--nx-primary\);color:var\(--nx-on-primary\)\}/)
  assert.match(composer, /\.tool:hover,\.tool\.on,\.tool:focus-visible\{color:var\(--nx-text-strong\);background:var\(--field-btn-bg\)\}/)

  const markdown = readSource('src/components/agent/AgentMarkdown.vue')
  assert.match(markdown, /\.answer-markdown :deep\(code\)\{[^}]*background:var\(--nx-surface-hover\);color:var\(--nx-text-primary\)/)
  assert.match(markdown, /\.answer-markdown :deep\(\.code-block\)\{[^}]*background:var\(--nx-surface-deep\)/)
  assert.match(markdown, /\.answer-markdown :deep\(\.citation\)\{color:var\(--nx-text-strong\)/)

  const mcp = readSource('src/components/agent/AgentMcpManager.vue')
  assert.doesNotMatch(mcp, /--el-bg-color:#19191c/)
  assert.match(mcp, /\.agent-mcp-drawer\{background:var\(--nx-surface\);color:var\(--nx-text-primary\)\}/)
  assert.match(mcp, /\.mcp-manager \.el-button--primary\{color:var\(--nx-on-primary\)\}/)

  const provider = readSource('src/components/agent/AgentProviderSettings.vue')
  assert.match(provider, /--el-radio-button-checked-text-color:\s*var\(--nx-on-primary\)/)
  assert.match(provider, /\.provider-api-format :deep\(\.el-radio-button\.is-active:not\(\.is-disabled\) \.el-radio-button__inner\)\s*\{[\s\S]*?color:\s*var\(--nx-on-primary\)/)
  assert.match(provider, /\.key-mask\s*\{[\s\S]*?background:\s*var\(--nx-tint-2\)/)
  assert.match(provider, /\.missing\s*\{[\s\S]*?color:\s*var\(--nx-danger\)/)

  const scope = readSource('src/components/agent/AgentScopePanel.vue')
  assert.match(scope, /\.scope-panel\{[^}]*background:var\(--wb-panel,var\(--nx-surface,#1b1b1e\)\);[^}]*color:var\(--nx-text-primary,#e4e4e7\)/)
  assert.match(scope, /\.scope-primary\{background:var\(--nx-primary,#fff\);color:var\(--nx-on-primary,#2f3131\)/)

  const kb = readSource('src/components/agent/KnowledgeBaseSelector.vue')
  assert.match(kb, /\.kb-switcher:hover,\s*\.kb-switcher--active\s*\{[\s\S]*?color:\s*var\(--nx-text-strong\)/)
  assert.match(kb, /\.kb-row--current strong\s*\{[\s\S]*?color:\s*var\(--nx-text-strong\)/)
  assert.match(kb, /\.kb-row-tag\s*\{[\s\S]*?background:\s*var\(--nx-surface-hover\);[\s\S]*?color:\s*var\(--nx-text-primary\)/)

  const switcher = readSource('src/components/agent/ModelChannelSwitcher.vue')
  assert.match(switcher, /\.mcs-trigger\s*\{[\s\S]*?color:\s*var\(--nx-text-primary\);[\s\S]*?background:\s*var\(--nx-surface\)/)
  assert.match(switcher, /\.mcs\s*\{[\s\S]*?color:\s*var\(--nx-text-primary\)/)
  assert.match(switcher, /\.mcs-mark\s*\{[\s\S]*?color:\s*var\(--nx-text-strong\)/)

  const graph = readSource('src/components/agent/AgentRunGraph.vue')
  assert.match(graph, /\.vertex\{[^}]*background:var\(--wb-card,var\(--nx-surface-deep\)\);[^}]*color:var\(--nx-text-primary\)/)
  assert.match(graph, /\.vertex\.selected\{border-color:var\(--nx-primary\);background:var\(--nx-surface-active\);color:var\(--nx-text-strong\)\}/)
})

test('batch-5 command palette, modals, chat list, social module and tavern sidebar use paired semantic tokens', () => {
  const palette = readSource('src/components/layout/CommandPalette.vue')
  assert.match(palette, /\.palette-input\s*\{[\s\S]*?caret-color:\s*var\(--field-caret\)/)
  assert.match(palette, /\.palette-card\s*\{[\s\S]*?background:\s*var\(--nx-surface\)/)
  assert.match(palette, /\.palette-action\.active\s*\{[\s\S]*?background:\s*var\(--nx-primary\);[\s\S]*?color:\s*var\(--nx-on-primary-strong\)/)

  const createGroup = readSource('src/components/chat/CreateGroupModal.vue')
  assert.match(createGroup, /\.member-count\s*\{[\s\S]*?color:\s*var\(--nx-text-secondary\)/)
  assert.match(createGroup, /\.check-box\.checked\s*\{[\s\S]*?background:\s*var\(--nx-primary\);[\s\S]*?color:\s*var\(--nx-on-primary\)/)

  const addMember = readSource('src/components/chat/AddGroupMemberModal.vue')
  assert.match(addMember, /\.contact-name\s*\{[\s\S]*?color:\s*var\(--nx-text-primary\)/)
  assert.match(addMember, /\.online-dot\.online\s*\{[\s\S]*?background:\s*var\(--tg-online\)/)

  const addContact = readSource('src/components/contact/AddContactModal.vue')
  assert.match(addContact, /\.no-results-text\s*\{[\s\S]*?color:\s*var\(--nx-text-primary\)/)
  assert.match(addContact, /\.direct-id-input :deep\(\.el-input-group__append\)\s*\{[\s\S]*?background:\s*var\(--nx-primary\)/)

  const editProfile = readSource('src/components/common/EditProfileModal.vue')
  assert.match(editProfile, /\.cancel-btn\s*\{[\s\S]*?color:\s*var\(--nx-text-secondary\)/)
  assert.match(editProfile, /\.save-btn\s*\{[\s\S]*?background:\s*var\(--nx-primary\);[\s\S]*?color:\s*var\(--nx-on-primary\)/)
  assert.doesNotMatch(editProfile, /active-color="#ffffff"/)

  const chatList = readSource('src/components/chat/ChatList.vue')
  assert.match(chatList, /\.chat-item\s*\{[\s\S]*?background:\s*var\(--nx-bg-rail\)/)
  assert.match(chatList, /\.chat-item\.active\s*\{[\s\S]*?background:\s*var\(--nx-surface-active\)/)
  assert.match(chatList, /\.presence-dot\.online\s*\{[\s\S]*?background:\s*var\(--tg-online\)/)
  assert.match(chatList, /\.unread-badge\s*\{[\s\S]*?background:\s*var\(--nx-primary\);[\s\S]*?color:\s*var\(--nx-on-primary\)/)

  const social = readSource('src/components/profile/SocialModule.vue')
  assert.doesNotMatch(social, /#6366f1|#818cf8|#4f46e5|#a5b4fc/i)
  assert.match(social, /\.row\.pref :deep\(\.el-switch\.is-checked \.el-switch__core\)\s*\{[\s\S]*?background:\s*var\(--nx-toggle-track-on\)/)
  assert.match(social, /\.online-dot\.on\s*\{[\s\S]*?background:\s*var\(--tg-online\)/)

  const roleList = readSource('src/components/companion/RoleList.vue')
  assert.match(roleList, /\.role-list-spinner\s*\{[\s\S]*?border-top-color:\s*var\(--nx-primary\)/)
  assert.match(roleList, /\.role-adopt-btn:hover\s*\{[\s\S]*?color:\s*var\(--nx-text-strong\)/)
  assert.match(roleList, /\.invite-model-row\s*\{[\s\S]*?background:\s*var\(--el-fill-color-light\)/)

  const modelSettings = readSource('src/components/companion/ModelSettingsPanel.vue')
  assert.match(modelSettings, /\.ms-card\.is-active\s*\{[\s\S]*?border-color:\s*var\(--nx-primary\);[\s\S]*?background:\s*var\(--nx-surface-raised\)/)
  assert.match(modelSettings, /\.ms-card\.is-active \.ms-card-name\s*\{[\s\S]*?color:\s*var\(--nx-text-strong\)/)
  assert.match(modelSettings, /\.ms-btn--primary\s*\{[\s\S]*?background:\s*var\(--nx-primary\);[\s\S]*?color:\s*var\(--nx-on-primary\)/)

  const roleSettings = readSource('src/components/companion/RoleSettingsPanel.vue')
  assert.match(roleSettings, /\.role-row\.is-active\s*\{[\s\S]*?background:\s*var\(--nx-surface-active\);[\s\S]*?color:\s*var\(--nx-text-strong\)/)
  assert.match(roleSettings, /\.role-btn--primary\s*\{[\s\S]*?background:\s*var\(--nx-primary\);[\s\S]*?color:\s*var\(--nx-on-primary\)/)
  assert.match(roleSettings, /\.role-avatar img\s*\{[\s\S]*?filter:\s*grayscale\(1\)/)
})

test('light chat reference stylesheet stays locally scoped without mutating :root or dark mode, and mounts textless particle loaders', () => {
  const chatRef = readSource('src/styles/chat-reference.css')
  assert.match(chatRef, /\[data-theme="light"\]\s+\.nx-chat-reference\s*\{/)
  assert.doesNotMatch(chatRef, /:root\b|\[data-theme="dark"\]/)
  for (const token of [
    '#faf8ff',
    'rgba(255, 255, 255, 0.8)',
    'rgba(255, 255, 255, 0.7)',
    '#eeedf6',
    '#f4f2fc',
    '#EEF0FF',
    '#E0E4FA',
    '#1E2028',
    '#F5F6FA',
    '#E5E7EB',
    '#F7F8FC',
    '#ffffff',
    '0 4px 20px rgba(28, 28, 33, 0.06)',
    '#1c1c21',
    '#000000',
    '#434CE6'
  ]) {
    assert.ok(chatRef.includes(token), `chat-reference.css must include ${token}`)
  }

  const middle = readSource('src/components/layout/MiddlePanel.vue')
  assert.match(middle, /class="chat-stage nx-chat-reference"/)
  assert.match(middle, /import '@\/styles\/chat-reference\.css'/)
  assert.match(middle, /<ParticleSphereLoader[\s\S]*?size="md"[\s\S]*?:visible="isLoadingMessages && !currentMessages\.length"[\s\S]*?:active="isLoadingMessages && !currentMessages\.length"/)
  assert.match(middle, /:loading-older="loadingOlder"/)
  assert.match(middle, /chat\.messagesLoadFailed/)
  assert.match(middle, /common\.retry/)
  assert.doesNotMatch(middle, /<ComputerEye\b|import ComputerEye\b/)

  const msgList = readSource('src/components/chat/MessageList.vue')
  assert.match(msgList, /<ParticleSphereLoader[\s\S]*?size="sm"[\s\S]*?:visible="loadingOlder"[\s\S]*?:active="loadingOlder"/)
  assert.match(msgList, /\.bubble-in\s*\{[\s\S]*?border:\s*1px solid var\(--nx-chat-bubble-in-border,\s*var\(--nx-border-subtle\)\)/)
  assert.match(msgList, /\.bubble-out\s*\{[\s\S]*?border:\s*1px solid var\(--nx-chat-bubble-out-border,\s*transparent\)/)
  assert.match(msgList, /\.message-image\s*\{[\s\S]*?filter:\s*grayscale\(100%\)\s*contrast\(1\.05\)/)
  assert.match(msgList, /\.video-content\s*\{[\s\S]*?filter:\s*grayscale\(100%\)\s*contrast\(1\.05\)/)
  assert.match(msgList, /\.audio-content\s*\{[\s\S]*?filter:\s*grayscale\(100%\)/)

  const msgInput = readSource('src/components/chat/MessageInput.vue')
  assert.match(msgInput, /var\(--nx-chat-input-shadow,\s*0 0 0 0 transparent\)/)
  assert.match(msgInput, /background:\s*var\(--nx-chat-send-bg,\s*var\(--nx-primary\)\)/)
  assert.match(msgInput, /color:\s*var\(--nx-chat-send-text,\s*var\(--nx-on-primary\)\)/)
  assert.match(msgInput, /background:\s*var\(--nx-chat-send-hover,\s*var\(--nx-primary-hover\)\)/)
})



