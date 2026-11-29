import { after, afterEach, before, test } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { build } from 'esbuild'
import { createRenderer, h, nextTick } from 'vue'
import { createI18n } from 'vue-i18n'
import en from '../../locales/en.json' with { type: 'json' }
import zh from '../../locales/zh.json' with { type: 'json' }
import { roleEntryFixture } from '../../test/roleEntryFixture.mjs'
import { roleEntryPlugin, roleEntrySource } from '../../test/roleEntryCompile.mjs'

let Chat, Settings, app, root
const saved = new Map(['window','localStorage','requestAnimationFrame','cancelAnimationFrame'].map(k => [k,globalThis[k]]))
before(async () => {
  globalThis.window = Object.assign(new EventTarget(), { innerHeight: 817, matchMedia: () => Object.assign(new EventTarget(),{matches:false}) })
  globalThis.localStorage = { getItem: () => null, setItem() {} }
  globalThis.requestAnimationFrame = callback => setImmediate(callback)
  globalThis.cancelAnimationFrame = handle => clearImmediate(handle)
  const bundle = await build({ stdin: { contents: `export {default as Chat} from '${resolve(roleEntrySource,'views/companion/RoleChatView.vue')}';export {default as Settings} from '${resolve(roleEntrySource,'components/companion/RoleSettingsPanel.vue')}';`, resolveDir: roleEntrySource }, bundle:true,write:false,platform:'node',format:'cjs',packages:'external',plugins:[roleEntryPlugin()],define:{'import.meta.env':'{"DEV":false}','__IS_ELECTRON__':'false'},logLevel:'silent' })
  const module = { exports: {} }; Function('module','exports','require',bundle.outputFiles[0].text)(module,module.exports,createRequire(import.meta.url))
  Chat=module.exports.Chat;Settings=module.exports.Settings
})
afterEach(() => { app?.unmount();app=null;delete globalThis.roleEntryHost })
after(() => { for(const [key,value] of saved) value===undefined?delete globalThis[key]:globalThis[key]=value })
const node = (type,text='') => Object.assign(new EventTarget(),{type,text,tagName:type.toUpperCase(),style:{},props:{},children:[],get options(){return this.children.filter(c=>c.type==='option')}})
const detach = element => { if(element.parent) element.parent.children=element.parent.children.filter(c=>c!==element) }
const renderer = createRenderer({createElement:type=>node(type),createText:text=>node('text',text),createComment:()=>node('comment'),setText:(n,t)=>n.text=t,setElementText:(n,t)=>{n.text=t;n.children=[]},setScopeId:(n,id)=>n.props[id]='',patchProp:(n,k,_old,v)=>{n.props[k]=v;if(k==='value'){n.value=v;n._value=v}},parentNode:n=>n.parent,nextSibling:n=>n.parent?.children[n.parent.children.indexOf(n)+1],insert:(n,parent,anchor)=>{detach(n);n.parent=parent;parent.children.splice(anchor?parent.children.indexOf(anchor):parent.children.length,0,n)},remove:detach,insertStaticContent:(text,parent)=>{const n=node('static',text);n.parent=parent;parent.children.push(n);return[n,n]}})
const all = n => [n,...n.children.flatMap(all)]
const text = n => [n.text,...n.children.map(text)].join('')
const tick = async () => { await nextTick();await new Promise(resolve=>setImmediate(resolve));await nextTick() }
async function mount(View=Chat,locale='zh') {
  const fixture=globalThis.roleEntryHost=roleEntryFixture();root=node('root');app=renderer.createApp({render:()=>h(View)})
  app.use(createI18n({legacy:false,locale,messages:{en,zh},missingWarn:false,fallbackWarn:false}))
  const primitive = tag => ({inheritAttrs:false,setup:(_, {slots,attrs})=>()=>h(tag,attrs,slots.default?.())})
  for(const[name,tag]of[['ElButton','button'],['ElInput','input'],['ElForm','form'],['ElFormItem','label']])app.component(name,primitive(tag))
  app.component('ElDialog',{props:['modelValue'],inheritAttrs:false,setup:(props, {slots})=>()=>props.modelValue?h('dialog',slots.default?.()):null})
  app.mount(root);await tick();return fixture
}
test('global role settings retain assets, motions and model configuration without a writable skills panel',async()=>{
  await mount(Settings)
  assert.equal(all(root).some(n=>n.props['data-widget']==='RoleSkillsPanel'),false)
  assert.ok(text(root).includes(zh.settings.skillsConversationHint))
  assert.ok(text(root).includes(zh.companion.model3d));assert.ok(text(root).includes(zh.companion.localMotions));assert.ok(text(root).includes(zh.companion.modelCredential))
})
test('the separate toolbar opens skills for the current instance with conversation scope',async()=>{
  await mount()
  const toolbar=all(root).find(n=>n.props.class==='role-chat-tools');assert.ok(toolbar)
  assert.ok(text(toolbar).includes('Skills / 人格'));assert.ok(text(toolbar).includes('改名'))
  all(toolbar).find(n=>n.type==='button'&&n.props['aria-haspopup']==='dialog').props.onClick();await tick()
  const panel=all(root).find(n=>n.props['data-widget']==='RoleSkillsPanel');assert.equal(panel.props['role-id'],7);assert.equal(panel.props['role-version'],3);assert.equal(panel.props['conversation-scoped'],true)
})
test('rename retains the existing session and identity token payload',async()=>{
  const fixture=await mount();all(root).find(n=>n.type==='button'&&text(n).includes('改名')).props.onClick();await tick()
  assert.deepEqual(fixture.calls,[{owner:11,roleId:7,data:{name:'合成改名',version:3,expectedSession:{sessionId:50,version:2,generation:50}}}])
})
test('an unavailable token disables rename, explains why, and the handler does not silently return',async()=>{
  const fixture=await mount();fixture.companion.activeSessionGeneration=null;await tick()
  const rename=all(root).find(n=>n.type==='button'&&text(n).includes('改名'));assert.equal(rename.props.disabled,true)
  assert.ok(text(root).includes('当前场次信息未就绪'));rename.props.onClick();await tick()
  assert.equal(fixture.calls.length,0);assert.equal(fixture.warnings.length,1)
})
test('leaving and returning to a role while rename is open rejects the old confirmation',async()=>{
  const fixture=await mount();let finish;fixture.messageBox.prompt=()=>new Promise(resolve=>{finish=resolve})
  all(root).find(n=>n.type==='button'&&text(n).includes('改名')).props.onClick();await tick()
  fixture.companion.activeRoleId=8;fixture.companion.selectionEpoch++;fixture.companion.activeRoleId=7;fixture.companion.selectionEpoch++;await tick()
  finish({value:'旧确认'});await tick();assert.equal(fixture.calls.length,0)
})
test('English uses short visible tool labels',async()=>{
  await mount(Chat,'en');const toolbar=all(root).find(n=>n.props.class==='role-chat-tools')
  assert.ok(text(toolbar).includes('Skills / persona'));assert.ok(text(toolbar).includes('Rename'))
})
