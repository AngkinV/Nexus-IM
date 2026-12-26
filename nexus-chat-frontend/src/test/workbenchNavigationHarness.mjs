import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { basename, dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { createRequire } from 'node:module'
import { build } from 'esbuild'
import { compileScript, parse } from '@vue/compiler-sfc'
import { parse as parseJavaScript } from '@babel/parser'
import en from '../locales/en.json' with { type: 'json' }
import zh from '../locales/zh.json' with { type: 'json' }

// Real Main/Middle, entry SFCs, router helpers and owned stores. Only transports,
// unrelated widgets and decorative engines are boundaries; no Vite server, DOM
// package, network, account, model, database or additional installation is needed.
const src = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const require = createRequire(import.meta.url)
// The externalized CJS bundle and fixture must share router/Pinia injection keys.
const { createRenderer, h, nextTick, reactive } = require('vue')
const { createPinia, setActivePinia } = require('pinia')
const { createMemoryHistory, createRouter, RouterView } = require('vue-router')
const { createI18n } = require('vue-i18n')
const real = new Set(['Main', 'UserProfile', 'MiddlePanel', 'LeftPanel', 'NavRail', 'TopBar', 'CommandPalette',
  'ChatList', 'MessageInput', 'ChatAiActions', 'AgentSessionList', 'AgentChatView', 'AgentComposer', 'AgentScopePanel', 'HomeWelcome'])
const i18n = createI18n({ legacy: false, locale: 'en', messages: { en, zh }, missingWarn: false, fallbackWarn: false })
let compiled
export async function compileWorkbenchNavigation() {
  if (compiled) return compiled
  globalThis.workbenchNavigationTest = { i18n }
  const result = await build({
    stdin: { contents: `export {default as Main} from './views/Main.vue'; export {default as UserProfile} from './views/UserProfile.vue';
      export {useUserStore} from './stores/user'; export {useChatStore} from './stores/chat'; export {useContactStore} from './stores/contact';
      export {useMessageStore} from './stores/message'; export {useAgentStore} from './stores/agent'; export {useAgentWorkspaceStore} from './stores/agentWorkspace';
      export {mainLocation,readMainState} from './router/navigation';`, resolveDir: src },
    bundle: true, write: false, format: 'cjs', platform: 'node', packages: 'external', logLevel: 'silent',
    // Node's in-memory SFC build must load the real welcome image, not append .js.
    loader: { '.jpg': 'dataurl' },
    plugins: [{ name: 'owned-workbench-navigation', setup(b) {
      b.onResolve({ filter: /^vue3-emoji-picker(?:\/css)?$/ }, args => ({ path: args.path.endsWith('/css') ? 'frozen-css' : 'EmojiPicker', namespace: args.path.endsWith('/css') ? 'css-boundary' : 'widget' }))
      b.onResolve({ filter: /\.css$/ }, () => ({ path: 'frozen-css', namespace: 'css-boundary' }))
      b.onLoad({ filter: /.*/, namespace: 'css-boundary' }, () => ({ contents: '' }))
      b.onResolve({ filter: /^axios$|^element-plus$|(?:runtimeConfig|offlineStore|websocket|syncService|\/db|useTavernEntrance)(?:\.js)?$|^@\/locales\/i18n$|^@\/stores\/(settings|agentProviders|knowledge|companion|call|connection)$/ }, args => ({ path: args.path, namespace: 'boundary' }))
      b.onLoad({ filter: /.*/, namespace: 'boundary' }, ({ path }) => {
        const name = basename(path).replace(/\.js$/, '')
        if (path === 'axios') return { contents: `const client={interceptors:{request:{use(){}},response:{use(){}}}};
          for(const method of ['get','post','put','patch','delete'])client[method]=(...args)=>globalThis.workbenchNavigationTest.http(method,...args);
          export default {create:()=>client,CanceledError:class extends Error{}};` }
        if (path === 'element-plus') return { contents: `import {h,ref} from 'vue';
          export const ElMessage={success:v=>globalThis.workbenchNavigationTest.notices.push(['success',v]),error:v=>globalThis.workbenchNavigationTest.notices.push(['error',v]),warning:v=>globalThis.workbenchNavigationTest.notices.push(['warning',v]),info(){}},
          ElMessageBox={confirm:(...v)=>globalThis.workbenchNavigationTest.confirm(...v),prompt:(...v)=>globalThis.workbenchNavigationTest.prompt(...v),alert:(...v)=>globalThis.workbenchNavigationTest.confirm(...v),close:()=>globalThis.workbenchNavigationTest.notices.push(['close'])},
          ElButton=(p,{attrs,slots})=>h('button',{type:'button',...attrs},slots.default?.()),
          ElInput={name:'ElInput',inheritAttrs:false,setup(p,{attrs,expose}){const input=ref(null);expose({focus:()=>input.value?.focus()});
            return()=>h('textarea',{...attrs,ref:input,value:attrs.modelValue,onInput:event=>attrs['onUpdate:modelValue']?.(event.target.value)});}};`, resolveDir: src }
        if (name === 'runtimeConfig') return { contents: 'export const API_BASE_URL="https://synthetic.invalid/api",SERVER_BASE_URL="https://synthetic.invalid",WS_BASE_URL="wss://synthetic.invalid";' }
        if (name === 'offlineStore') return { contents: 'export default new Proxy({}, {get:(_,key)=>(...args)=>globalThis.workbenchNavigationTest.offline(key,...args)});' }
        if (name === 'db') return { contents: 'export const setCacheOwner=()=>{},getCacheOwner=()=>11;' }
        if (name === 'websocket') return { contents: 'export default new Proxy({}, {get:(_,key)=>(...args)=>globalThis.workbenchNavigationTest.socket(key,...args)});' }
        if (name === 'syncService') return { contents: 'export default {performDeltaSync:async()=>{},flushPendingMessages:async()=>{}};' }
        if (name === 'useTavernEntrance') return { contents: 'export const ENTRANCE_PHASE={IDLE:"idle"}; export const useTavernEntrance=()=>globalThis.workbenchNavigationTest.tavern;' }
        if (name === 'i18n') return { contents: 'export default globalThis.workbenchNavigationTest.i18n;' }
        const extra = name === 'call' ? ';export const CallStatus={IDLE:"idle",ENDED:"ended"}'
          : name === 'agentProviders' ? ';export const retryAtOf=()=>null;export const describeModelError=e=>({fallback:e.message||e.code||"",detail:"",settings:false})' : ''
        return { contents: `export const use${name[0].toUpperCase()+name.slice(1)}Store=()=>globalThis.workbenchNavigationTest.${name}${extra};` }
      })
      b.onResolve({ filter: /\.vue$/ }, args => {
        const path = args.path.startsWith('@/') ? resolve(src, args.path.slice(2)) : resolve(args.resolveDir, args.path)
        const name = basename(path, '.vue')
        return real.has(name) ? { path, namespace: 'real-sfc' } : { path: name, namespace: 'widget' }
      })
      b.onLoad({ filter: /.*/, namespace: 'real-sfc' }, async ({ path }) => ({
        contents: compileScript(parse(await readFile(path, 'utf8'), { filename: path }).descriptor, { id: basename(path), inlineTemplate: true }).content,
        resolveDir: dirname(path)
      }))
      b.onLoad({ filter: /.*/, namespace: 'widget' }, ({ path }) => ({ contents: `import {h,onMounted,onBeforeUnmount} from 'vue';
        export default {name:${JSON.stringify(path)},inheritAttrs:false,setup(p,{attrs,slots,expose}){
          const host=globalThis.workbenchNavigationTest;onMounted(()=>host.widgets.push(['mount',${JSON.stringify(path)}]));onBeforeUnmount(()=>host.widgets.push(['unmount',${JSON.stringify(path)}]));
          expose({close(){},open(){return true},toggle(){},openWorkspace(){},scrollToBottom(){},scrollToMessage:id=>host.locations.push(id)});
          return()=>h('section',{'data-widget':${JSON.stringify(path)},...attrs},slots.default?.());}}`, resolveDir: src }))
      b.onResolve({ filter: /^@\// }, args => ({ path: resolve(src, args.path.slice(2) + (/\.(?:js|mjs|json|jpg)$/.test(args.path) ? '' : '.js')) }))
    } }]
  })
  const mod = { exports: {} }
  Function('module', 'exports', 'require', result.outputFiles[0].text)(mod, mod.exports, require)
  compiled = mod.exports
  return compiled
}

class Target extends EventTarget {
  listeners = new Map()
  addEventListener(type, fn, options) { super.addEventListener(type, fn, options); const set = this.listeners.get(type) || new Set(); set.add(fn); this.listeners.set(type, set) }
  removeEventListener(type, fn, options) { super.removeEventListener(type, fn, options); this.listeners.get(type)?.delete(fn) }
}
class Host extends Target {
  constructor(tag, text = '') { super(); Object.assign(this, { tag, tagName: tag.toUpperCase(), text, children: [], props: {}, style: {}, dataset: {} }) }
  get parentElement() { return this.parent }
  get isConnected() { return Boolean(this.parent) }
  contains(node) { return this === node || this.children.some(c => c.contains(node)) }
  focus() { document.activeElement = this }
  blur() { if (document.activeElement === this) document.activeElement = document.body }
  getBoundingClientRect() { return { left: 0, top: 600, right: 1200, bottom: 720, width: 1200, height: 120 } }
  scrollTo({ top }) { this.scrollTop = top }
  scrollIntoView() {}
  matches(selector) { return selector.split(',').some(s => match(this, s.trim())) }
  closest(selector) { for (let p = this; p; p = p.parent) if (p.matches(selector)) return p; return null }
  querySelectorAll(selector) { return descendants(this).filter(n => n !== this && n.matches(selector)) }
  querySelector(selector) { return this.querySelectorAll(selector)[0] || null }
}
function match(node, selector) {
  if (selector.includes(' ')) selector = selector.split(' ').at(-1)
  const tag = selector.match(/^[a-z]+/i)?.[0]
  if (tag && tag.toLowerCase() !== node.tag) return false
  for (const cls of selector.matchAll(/\.([\w-]+)/g)) if (!String(node.props.class || '').split(' ').includes(cls[1])) return false
  for (const attr of selector.matchAll(/\[([^=\]]+)(?:="([^"]*)")?\]/g)) if (attr[2] == null ? !Object.hasOwn(node.props, attr[1]) : String(node.props[attr[1]]) !== attr[2]) return false
  return true
}
const descendants = node => [node, ...node.children.flatMap(descendants)]
const remove = node => { if (node.parent) node.parent.children.splice(node.parent.children.indexOf(node), 1); node.parent = null }
const renderer = createRenderer({
  createElement: tag => new Host(tag), createText: text => new Host('#text', text), createComment: () => new Host('#comment'),
  setText: (n, text) => { n.text = text }, setElementText: (n, text) => { n.text = text; n.children = [] },
  patchProp(n, key, previous, value) { n.props[key] = value; if (key === 'value') n.value = value; if (key.startsWith('data-')) n.dataset[key.slice(5).replace(/-([a-z])/g, (_, c) => c.toUpperCase())] = value },
  insert(n, parent, anchor) { remove(n); n.parent = parent; parent.children.splice(anchor ? parent.children.indexOf(anchor) : parent.children.length, 0, n) },
  remove, parentNode: n => n.parent, nextSibling: n => n.parent?.children[n.parent.children.indexOf(n)+1],
  querySelector: selector => document.querySelector(selector),
  insertStaticContent(text, parent, anchor) { const n = new Host('#static', text); n.parent = parent; parent.children.splice(anchor ? parent.children.indexOf(anchor) : parent.children.length, 0, n); return [n, n] }
})
export function walk(vnode, result = []) {
  if (!vnode || typeof vnode !== 'object') return result
  result.push(vnode)
  if (vnode.component) walk(vnode.component.subTree, result)
  else if (Array.isArray(vnode.children)) vnode.children.flat(Infinity).forEach(n => walk(n, result))
  return result
}
export const nameOf = vnode => vnode.type?.__name || vnode.type?.name
export const textOf = vnode => typeof vnode?.children === 'string' ? vnode.children : Array.isArray(vnode?.children) ? vnode.children.map(textOf).join(' ') : ''
export const settle = async () => { await nextTick(); await new Promise(resolve => setImmediate(resolve)); await nextTick() }
export const deferred = () => Promise.withResolvers()
export async function roleSelector(h) {
  // Execute the actual RoleList entry against the real Main navigation context,
  // without mounting or changing the tavern's unrelated stage/invitation UI.
  const script = parse(await readFile(resolve(src, 'components/companion/RoleList.vue'), 'utf8')).descriptor.scriptSetup.content
  const nodes = parseJavaScript(script, { sourceType: 'module' }).program.body
  const definitions = ['stillCurrent', 'selectRole'].map(name => {
    const node = nodes.find(n => n.id?.name === name || n.declarations?.some(d => d.id.name === name))
    assert.ok(node, `actual RoleList ${name}`)
    return script.slice(node.start, node.end)
  }).join('\n')
  return Function('userStore', 'companionStore', 'alive', 'captureMainContext', 'openRoleConversation', `${definitions}\nreturn selectRole;`)(
    h.user, h.companion, true, h.main().captureMainContext, h.main().openRoleConversation)
}
const envelope = data => ({ data: { code: 'OK', data } })
const empty = () => ({ targets: [], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } })

export async function mountWorkbench({ width = 1440, path = '/main?view=ai', cacheSid = 'a' } = {}) {
  const exports = await compileWorkbenchNavigation()
  const values = new Map(), requests = [], notices = [], widgets = [], locations = [], overrides = new Map(), streams = []
  const previous = Object.fromEntries(['window', 'document', 'localStorage', 'fetch', 'ResizeObserver', 'getComputedStyle'].map(k => [k, globalThis[k]]))
  globalThis.localStorage = { getItem: k => values.get(k) ?? null, setItem: (k, v) => values.set(k, String(v)), removeItem: k => values.delete(k) }
  globalThis.window = Object.assign(new Target(), { innerWidth: width, matchMedia: () => Object.assign(new Target(), { matches: false }) })
  const body = new Host('body'), html = new Host('html'); html.children.push(body); body.parent = html
  globalThis.document = Object.assign(new Target(), { body, documentElement: html, activeElement: body,
    querySelector: selector => selector === 'body' ? body : html.querySelector(selector), querySelectorAll: selector => html.querySelectorAll(selector),
    defaultView: { getComputedStyle: n => n.style } })
  globalThis.getComputedStyle = () => ({ overflowY: 'hidden' })
  const observers = []
  globalThis.ResizeObserver = class { boxes = new Set(); constructor(fn) { this.fn = fn; observers.push(this) } observe(n) { this.boxes.add(n) } disconnect() { this.boxes.clear() } }
  const contact = { id: 33, userId: 33, nickname: 'Peer', username: 'peer', avatar: '', isOnline: null }
  const direct = { id: 41, type: 'DIRECT', name: 'Peer', contactId: 33, unreadCount: 3, members: [{ id: 11 }, { id: 33 }] }
  const group = { id: 77, type: 'GROUP', name: 'Design review', memberCount: 2, unreadCount: 2, members: [{ id: 11 }, { id: 33 }] }
  const sessions = [{ sessionId: 'a', title: 'First task' }, { sessionId: 'b', title: 'Second task' }]
  let createdSessionNumber = 0
  const nextSessionId = () => {
    const number = createdSessionNumber++
    return number === 0 ? 'new' : `new-${number}`
  }
  const files = [{ id: 'att-1', fileName: 'notes.txt', size: 3 }], tasks = [{ id: 'task-1', title: 'Review', status: 'pending' }], uploaded = new Map()
  const provider = { id: 21, displayName: 'Synthetic channel', purpose: 'chat', defaultModel: 'synthetic-only', hasApiKey: true, keyOptional: false, isDefault: true }
  const fixture = globalThis.workbenchNavigationTest = {
    i18n, requests, notices, widgets, locations,
    settings: reactive({ ready: true, busy: false, petVisible: false, soundEnabled: false, resolvedTheme: 'light', format: value => value || '', toggleTheme() {} }),
    agentProviders: reactive({ chatProviders: [provider], defaultProvider: provider, loaded: true, loading: false, accountEpoch: 1, lastError: null,
      configurationFor(id) { const current = this.chatProviders.find(p => String(p.id) === String(id == null ? this.defaultProvider?.id : id)) || null; return { state: this.loading || (!this.loaded && !this.lastError) ? 'loading' : this.lastError ? 'failed' : current?.defaultModel && (current.hasApiKey === true || current.keyOptional === true) ? 'configured' : 'unconfigured', provider: current, stale: !!this.lastError && this.loaded } },
      async fetchAll() {} }),
    knowledge: reactive({ kbs: [], activeKbId: null, activeKb: null, setActiveKb(id) { this.activeKbId = id } }),
    companion: reactive({ rolesOwnerId: 11, activeRole: { id: 7, name: 'Synthetic role' }, roles: [], conversationRoles: [], status: null, growth: null }),
    call: reactive({ callStatus: 'idle', cleanup() {} }), connection: reactive({ isConnected: false }),
    tavern: { state: reactive({ phase: 'idle' }), enter({ onCommit }) { onCommit() }, cancel() { this.state.phase = 'idle' } },
    confirm: async () => 'confirm', prompt: async () => ({ value: 'Renamed' }),
    offline(key) { if (key === 'isAvailable') return false; return Promise.resolve(key.toLowerCase().includes('contact') ? [contact] : []) },
    socket(key, ...args) { if (key === 'sendMessage') { requests.push(['socket', ...args]); return { clientMsgId: 'synthetic-message', promise: Promise.resolve() } } if (key === 'isConnected') return false },
    async http(method, url, data, config) {
      requests.push([method, url, data, config])
      const custom = overrides.get(`${method} ${url}`)
      if (custom) return custom(data, config)
      if (url.startsWith('/agent/')) {
        if (method === 'get' && url === '/agent/sessions') return envelope(sessions)
        if (method === 'post' && url === '/agent/sessions') {
          const row = { sessionId: nextSessionId(), title: data?.title || 'New task',
            parentSessionId: data?.parentSessionId ?? null, originRunId: data?.originRunId ?? null }
          sessions.push(row)
          return envelope({ ...row })
        }
        if (url === '/agent/scope/resources') return envelope({ contacts: [], groups: [{ type: 'group', id: 77, chatId: 77, label: group.name }] })
        if (/\/scope$/.test(url)) return envelope({ bindingVersion: 1, sessionGeneration: 1, selection: empty() })
        if (/\/attachments$/.test(url)) {
          const sid = url.split('/')[3]
          if (method === 'get') return envelope(sid === 'a' ? files : uploaded.get(sid) || [])
          const stored = { id: `uploaded-${sid}`, fileName: 'notes.txt', size: 3 }
          if (sid === 'a') files.push(stored); else uploaded.set(sid, [stored])
          return envelope(stored)
        }
        if (/\/tasks$/.test(url)) return envelope(url.split('/')[3] === 'a' ? tasks : [])
        if (/\/tasks\/task-1$/.test(url)) { tasks[0] = { ...tasks[0], ...data }; return envelope(tasks[0]) }
        if (/\/runs(?:\/pending)?$/.test(url)) return envelope({ runs: [] })
        if (/\/messages$/.test(url)) return envelope({ messages: [] })
        if (method === 'delete') {
          const match = url.match(/^\/agent\/sessions\/([^/]+)$/)
          if (!match) return envelope({ deleted: true })
          const index = sessions.findIndex(s => s.sessionId === decodeURIComponent(match[1]))
          if (index < 0) return envelope({ deleted: false })
          const sid = sessions[index].sessionId
          if (sessions.some(s => s.parentSessionId === sid)) return envelope({ deleted: false })
          sessions.splice(index, 1)
          return envelope({ deleted: true })
        }
        const sid = url.match(/^\/agent\/sessions\/([^/]+)$/)?.[1]
        if (sid) { const row = sessions.find(s => s.sessionId === sid); if (!row) throw new Error('Owned session unavailable'); return envelope(row) }
        throw new Error(`Unexpected synthetic Agent request: ${method} ${url}`)
      }
      if (url === '/chats/direct') return { data: direct }
      if (url.startsWith('/chats/user/')) return { data: [direct, group] }
      if (url === '/chats/41') return { data: direct }
      if (url === '/chats/77') return { data: group }
      if (url.startsWith('/chats/')) throw new Error('Owned chat unavailable')
      if (url.startsWith('/messages/')) return { data: [] }
      if (url.includes('/profile')) return { data: { ...contact, nickname: 'Peer', contactCount: 1, groupCount: 1 } }
      if (url === '/contacts/check') return { data: true }
      if (url.includes('/blocked/check')) return { data: false }
      if (method !== 'get') throw new Error(`Unexpected synthetic write: ${method} ${url}`)
      return { data: [] }
    }
  }
  globalThis.fetch = async (url, init) => {
    requests.push(['fetch', url, init])
    assert.match(String(url), /^https:\/\/synthetic\.invalid\//, 'no real transport can escape the test')
    let controller
    const stream = new ReadableStream({ start(c) { controller = c } })
    streams.push({ frame(name, data) { controller.enqueue(new TextEncoder().encode(`event: ${name}\ndata: ${JSON.stringify(data)}\n\n`)) }, end() { controller.close() } })
    return new Response(stream, { status: 200, headers: { 'Content-Type': 'text/event-stream' } })
  }
  const pinia = createPinia(); setActivePinia(pinia)
  const user = exports.useUserStore(pinia)
  function account(id = 11, token = `synthetic-${id}`) {
    const record = { id, nickname: `Account ${id}`, avatar: '' }
    values.set('user', JSON.stringify(record)); values.set('token', token)
    user.currentUser = record; user.token = token
  }
  account()
  if (cacheSid) { values.set('agent.sessionId:11', cacheSid); values.set('agent.sessionMessages:11', JSON.stringify({ [cacheSid]: [{ id: 'cached', role: 'assistant', content: 'Cached answer', status: 'done', trace: [] }] })) }
  const agent = exports.useAgentStore(pinia), chat = exports.useChatStore(pinia), contacts = exports.useContactStore(pinia), messages = exports.useMessageStore(pinia), workspace = exports.useAgentWorkspaceStore(pinia)
  chat.chats = [direct, group]; contacts.contacts = [contact]
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/main', name: 'Main', component: exports.Main }, { path: '/user/:id', name: 'UserProfile', component: exports.UserProfile },
    { path: '/settings', name: 'Settings', component: { render: () => null } }, { path: '/profile', name: 'Profile', component: { render: () => null } }
  ] })
  await router.push(path); await router.isReady()
  const app = renderer.createApp({ render: () => h(RouterView) }).use(pinia).use(i18n).use(router)
  for (const name of ['ElButton', 'ElDropdown', 'ElDropdownMenu', 'ElDropdownItem', 'ElDialog', 'ElFormItem', 'ElCheckbox', 'ElInputNumber', 'ElInput']) app.component(name, {
    name, inheritAttrs: false, setup(_, { attrs, slots }) { return () => name === 'ElDialog' && !attrs.modelValue ? null
      : h(name === 'ElInput' ? 'textarea' : name === 'ElButton' ? 'button' : name === 'ElDialog' ? 'div' : 'span', { ...attrs, ...(name === 'ElInput' ? { value: attrs.modelValue } : {}), ...(name === 'ElDialog' ? { role: 'dialog' } : {}) }, [slots.default?.(), slots.dropdown?.(), slots.footer?.()]) }
  })
  app.mount(body); await settle(); await settle()
  const nodes = () => walk(app._instance.subTree)
  const component = name => {
    const node = nodes().find(n => nameOf(n) === name)
    // Inspect actual normalized runtime props, not compiler kebab-case vnode keys.
    return node && { ...node, props: { ...node.props, ...node.component?.props } }
  }
  const main = () => component('Main')?.component.provides
  const button = predicate => nodes().find(n => n.type === 'button' && predicate(n))
  async function invoke(vnode, event = 'onClick', value = {}) {
    assert.ok(vnode?.props?.[event], `${event} is a real rendered handler`)
    const native = ['onClick', 'onInput', 'onChange', 'onKeydown', 'onSubmit'].includes(event)
    const payload = native && typeof value === 'object' ? { preventDefault() {}, stopPropagation() {}, currentTarget: vnode.el, ...value } : value
    const pending = vnode.props[event](payload); await settle(); return { pending }
  }
  async function key(key, modifiers = { ctrlKey: true }) { const event = Object.assign(new Event('keydown', { cancelable: true }), { key, ...modifiers }); window.dispatchEvent(event); await settle(); return event }
  async function navigate(view) { const pending = main().setActiveView(view); await pending; await settle() }
  async function open(target) { const pending = main().openMainTarget(target); await pending; await settle() }
  return { ...fixture, app, pinia, router, agent, chat, contacts, messages, workspace, user, contact, direct, group, files, tasks, sessions,
    values, overrides, streams, observers, account, nodes, component, main, button, invoke, key, navigate, open,
    async close() { app.unmount(); for (const store of [agent, chat, contacts, messages, workspace, user]) store.$dispose(); router.options.history.destroy(); await settle(); Object.assign(globalThis, previous) }
  }
}
