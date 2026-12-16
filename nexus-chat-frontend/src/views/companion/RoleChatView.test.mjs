import { after, afterEach, before, test } from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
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
const saved = new Map(['window','document','localStorage','requestAnimationFrame','cancelAnimationFrame'].map(k => [k,globalThis[k]]))
before(async () => {
  globalThis.window = Object.assign(new EventTarget(), { innerWidth: 1280, innerHeight: 817, matchMedia: () => Object.assign(new EventTarget(),{matches:false}) })
  globalThis.document = { activeElement: null }
  globalThis.localStorage = { getItem: () => null, setItem() {} }
  globalThis.requestAnimationFrame = callback => setImmediate(callback)
  globalThis.cancelAnimationFrame = handle => clearImmediate(handle)
  const bundle = await build({ stdin: { contents: `export {default as Chat} from '${resolve(roleEntrySource,'views/companion/RoleChatView.vue')}';export {default as Settings} from '${resolve(roleEntrySource,'components/companion/RoleSettingsPanel.vue')}';`, resolveDir: roleEntrySource }, bundle:true,write:false,platform:'node',format:'cjs',packages:'external',plugins:[roleEntryPlugin()],define:{'import.meta.env':'{"DEV":false}','__IS_ELECTRON__':'false'},logLevel:'silent' })
  const module = { exports: {} }; Function('module','exports','require',bundle.outputFiles[0].text)(module,module.exports,createRequire(import.meta.url))
  Chat=module.exports.Chat;Settings=module.exports.Settings
})
afterEach(() => { app?.unmount();app=null;delete globalThis.roleEntryHost })
after(() => { for(const [key,value] of saved) value===undefined?delete globalThis[key]:globalThis[key]=value })
const node = (type,text='') => Object.assign(new EventTarget(),{type,text,tagName:type.toUpperCase(),style:{},props:{},children:[],getBoundingClientRect(){return{left:0,top:0,right:window.innerWidth,bottom:window.innerHeight,width:window.innerWidth,height:window.innerHeight}},get options(){return this.children.filter(c=>c.type==='option')}})
const detach = element => { if(element.parent) element.parent.children=element.parent.children.filter(c=>c!==element) }
const renderer = createRenderer({createElement:type=>node(type),createText:text=>node('text',text),createComment:()=>node('comment'),setText:(n,t)=>n.text=t,setElementText:(n,t)=>{n.text=t;n.children=[]},setScopeId:(n,id)=>n.props[id]='',patchProp:(n,k,_old,v)=>{n.props[k]=v;if(k==='value'){n.value=v;n._value=v}},parentNode:n=>n.parent,nextSibling:n=>n.parent?.children[n.parent.children.indexOf(n)+1],insert:(n,parent,anchor)=>{detach(n);n.parent=parent;parent.children.splice(anchor?parent.children.indexOf(anchor):parent.children.length,0,n)},remove:detach,insertStaticContent:(text,parent)=>{const n=node('static',text);n.parent=parent;parent.children.push(n);return[n,n]}})
const all = n => [n,...n.children.flatMap(all)]
const text = n => [n.text,...n.children.map(text)].join('')
const tick = async () => { await nextTick();await new Promise(resolve=>setImmediate(resolve));await nextTick() }
const privatePortrait = '/api/companion/user-assets/file/portrait/00000000-0000-0000-0000-000000000001'
const portraitBytes = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64')
const portraitResponse = () => new Response(new Blob([portraitBytes], { type: 'image/png' }))
async function mount(View=Chat,locale='zh',prepare=()=>{}) {
  const fixture=globalThis.roleEntryHost=roleEntryFixture();prepare(fixture);root=node('root');app=renderer.createApp({render:()=>h(View)})
  app.use(createI18n({legacy:false,locale,messages:{en,zh},missingWarn:false,fallbackWarn:false}))
  const primitive = tag => ({inheritAttrs:false,setup:(_, {slots,attrs})=>()=>h(tag,attrs,slots.default?.())})
  for(const[name,tag]of[['ElButton','button'],['ElInput','input'],['ElForm','form'],['ElFormItem','label']])app.component(name,primitive(tag))
  app.component('ElEmpty',{props:['description'],inheritAttrs:false,setup:(props,{attrs})=>()=>h('div',attrs,props.description)})
  app.component('ElDialog',{props:['modelValue'],inheritAttrs:false,setup:(props, {slots})=>()=>props.modelValue?h('dialog',slots.default?.()):null})
  app.mount(root);await tick();return fixture
}
test('global role settings retain assets, motions and model configuration without a writable skills panel',async()=>{
  await mount(Settings)
  assert.equal(all(root).some(n=>n.props['data-widget']==='RoleSkillsPanel'),false)
  assert.ok(text(root).includes(zh.settings.skillsConversationHint))
  assert.ok(text(root).includes(zh.companion.model3d));assert.ok(text(root).includes(zh.companion.localMotions));assert.ok(text(root).includes(zh.companion.modelCredential))
  // The portrait section and its upload control are part of the same panel.
  assert.ok(text(root).includes(zh.companion.portrait));assert.ok(text(root).includes(zh.companion.portraitUpload))
  assert.ok(all(root).some(n=>n.type==='input'&&n.props.accept?.includes('.png')))
  assert.ok(text(root).includes(zh.companion.portraitLibraryEmpty))
  assert.doesNotMatch(text(root),/按角色分配内置立绘/)
})
test('a character without an uploaded portrait or model shows an empty state and opens no stage',async()=>{
  const fixture=await mount()
  assert.equal(all(root).some(n=>n.props.class==='role-stage-portrait'||n.props.class==='role-mini-portrait'||n.props.class==='role-stage-canvas'||n.props.class==='role-mini-canvas'),false)
  assert.ok(text(root).includes(zh.companion.portraitEmpty))
  for(const source of ['/portraits/portrait-1.svg','/portraits/portrait-2.svg','/portraits/portrait-3.svg','https://external.invalid/face.png']){
    fixture.companion.roles[0].portraitUrl=source;await tick()
    assert.equal(all(root).some(n=>n.props.class==='role-stage-portrait'||n.props.class==='role-mini-portrait'),false)
    assert.ok(text(root).includes(zh.companion.portraitEmpty))
  }
  assert.equal(fixture.stageMounts(),0)
})
test('an unbound regular stays empty and keeps the model setting empty after clearing',async()=>{
  const fixture=await mount(Chat,'zh',host=>{host.companion.roles[0].kind='regular'})
  assert.equal(all(root).some(n=>n.props.class==='role-stage-portrait'),false)
  assert.ok(text(root).includes(zh.companion.portraitEmpty))
  assert.equal(fixture.stageMounts(),0)
  app.unmount();app=null
  const settings=await mount(Settings,'zh',host=>{host.companion.roles[0].kind='regular'})
  const modelInput=()=>all(root).find(n=>n.type==='input'&&n.props.placeholder==='/models/SpringSnow.vrm')
  assert.equal(modelInput().value,'')
  settings.companion.roles=[{...settings.companion.roles[0],modelUrl:'/models/a.vrm',modelType:'vrm'}]
  await tick()
  assert.equal(modelInput().value,'/models/a.vrm')
  await all(root).find(n=>n.type==='button'&&text(n)===zh.companion.clearLocalModel).props.onClick()
  await tick()
  assert.equal(settings.companion.activeRole.modelUrl,'')
  assert.equal(modelInput().value,'')
  assert.deepEqual(settings.calls,[{owner:11,roleId:7,data:{modelUrl:''}}])
})
test('the stage portrait and mini portrait share authenticated Blob bytes and reject an old image error after switching sources',async t=>{
  const requests=[],revoke=t.mock.method(URL,'revokeObjectURL')
  t.mock.method(globalThis,'fetch',(url,options)=>{const flight=Promise.withResolvers();requests.push({url,options,...flight});return flight.promise})
  const fixture=await mount(Chat,'zh',host=>{host.companion.roles[0].portraitUrl=privatePortrait})
  assert.equal(requests.length,1)
  assert.equal(requests[0].url,'https://synthetic.invalid'+privatePortrait)
  assert.deepEqual(requests[0].options.headers,{Authorization:'Bearer synthetic-ui-session'})
  assert.equal(requests[0].options.redirect,'error')
  assert.equal(all(root).some(n=>n.props.class==='role-stage-portrait'||n.props.class==='role-mini-portrait'),false)
  assert.ok(text(root).includes(zh.common.loading))
  assert.equal(fixture.stageMounts(),0)
  requests[0].resolve(portraitResponse());await tick()
  const main=all(root).find(n=>n.props.class==='role-stage-portrait'),mini=all(root).find(n=>n.props.class==='role-mini-portrait')
  assert.match(main.props.src,/^blob:/)
  assert.equal(mini.props.src,main.props.src)
  fixture.companion.roles[0].portraitUrl=privatePortrait.replace(/1$/,'2');await tick()
  assert.equal(requests[0].options.signal.aborted,true)
  assert.deepEqual(revoke.mock.calls.map(call=>call.arguments),[[main.props.src]])
  assert.equal(all(root).some(n=>n.props.class==='role-stage-portrait'||n.props.class==='role-mini-portrait'),false)
  assert.equal(requests.length,2)
  requests[1].resolve(portraitResponse());await tick()
  const current=all(root).find(n=>n.props.class==='role-stage-portrait').props.src
  assert.match(current,/^blob:/);assert.notEqual(current,main.props.src)
  main.props.onError();mini.props.onError();await tick()
  assert.equal(all(root).find(n=>n.props.class==='role-stage-portrait').props.src,current)
  assert.equal(all(root).find(n=>n.props.class==='role-mini-portrait').props.src,current)
  fixture.companion.roles[0].portraitUrl='/portraits/portrait-3.svg';await tick()
  assert.equal(requests[1].options.signal.aborted,true)
  assert.deepEqual(revoke.mock.calls.map(call=>call.arguments),[[main.props.src],[current]])
  assert.equal(all(root).some(n=>n.props.class==='role-stage-portrait'||n.props.class==='role-mini-portrait'),false)
  assert.ok(text(root).includes(zh.companion.portraitEmpty))
  assert.equal(fixture.stageMounts(),0)
})
test('the settings thumbnail fetches private bytes, replaces them on token change and revokes them on unmount',async t=>{
  const requests=[],revoke=t.mock.method(URL,'revokeObjectURL')
  t.mock.method(globalThis,'fetch',(url,options)=>{const flight=Promise.withResolvers();requests.push({url,options,...flight});return flight.promise})
  const fixture=await mount(Settings,'zh',host=>{host.api.getSettingPortraits=async()=>({data:[
    {fileName:'private.png',fileUrl:privatePortrait,owned:true},
    {fileName:'built-in.svg',fileUrl:'/portraits/portrait-1.svg',owned:false},
    {fileName:'legacy.png',fileUrl:'/portraits/legacy.png',owned:true},
    {fileName:'unowned.png',fileUrl:privatePortrait.replace(/1$/,'2'),owned:false},
    {fileName:'external.png',fileUrl:`https://external.invalid${privatePortrait}`,owned:true}
  ]})})
  const thumbnails=()=>all(root).filter(n=>n.props.class==='role-row-thumb')
  assert.equal(requests.length,1)
  assert.equal(requests[0].url,'https://synthetic.invalid'+privatePortrait)
  assert.deepEqual(requests[0].options.headers,{Authorization:'Bearer synthetic-ui-session'})
  assert.equal(thumbnails().length,1)
  assert.equal(thumbnails()[0].props.src,null)
  assert.doesNotMatch(text(root),/built-in\.svg|legacy\.png|unowned\.png|external\.png/)
  requests[0].resolve(portraitResponse());await tick()
  const old=thumbnails()[0],url=old.props.src
  assert.match(url,/^blob:/)
  fixture.user.token='synthetic-ui-session-refreshed';await tick()
  assert.equal(requests[0].options.signal.aborted,true)
  assert.equal(thumbnails()[0].props.src,null)
  assert.deepEqual(revoke.mock.calls.map(call=>call.arguments),[[url]])
  assert.deepEqual(requests[1].options.headers,{Authorization:'Bearer synthetic-ui-session-refreshed'})
  old.props.onError()
  requests[1].resolve(portraitResponse());await tick()
  const current=thumbnails()[0].props.src
  assert.match(current,/^blob:/)
  assert.notEqual(current,url)
  app.unmount();app=null
  assert.equal(requests[1].options.signal.aborted,true)
  assert.deepEqual(revoke.mock.calls.map(call=>call.arguments),[[url],[current]])
})
test('a failed private portrait request shows the failure without opening WebGL or assigning a model',async t=>{
  const fetch=t.mock.method(globalThis,'fetch',async()=>new Response('',{status:403}))
  const fixture=await mount(Chat,'zh',host=>{host.companion.roles[0].kind='regular';host.companion.roles[0].portraitUrl=privatePortrait})
  assert.equal(fetch.mock.calls.length,1)
  assert.equal(all(root).some(n=>n.props.class==='role-stage-portrait'||n.props.class==='role-mini-portrait'),false)
  assert.ok(text(root).includes(zh.companion.portraitImageFailed))
  assert.equal(all(root).some(n=>n.props.class==='role-stage-canvas'||n.props.class==='role-mini-canvas'),false)
  assert.equal(fixture.stageMounts(),0)
  assert.equal(fixture.characterModelSource(fixture.companion.activeRole),null)
})
test('a character with a 3D model keeps the stage and shows no portrait',async()=>{
  const fixture=await mount()
  fixture.companion.roles[0].modelUrl='/models/a.vrm';fixture.companion.roles[0].modelType='vrm';await tick()
  assert.equal(all(root).some(n=>n.props.class==='role-stage-portrait'),false)
  assert.equal(all(root).some(n=>n.props.class==='role-mini-portrait'),false)
  // The stage and its collapsed badge are both opened once.
  assert.equal(fixture.stageMounts(),2)
  fixture.companion.roles[0].modelUrl='';await tick()
  assert.equal(fixture.stageDestroys(),2)
  assert.equal(all(root).some(n=>n.props.class==='role-stage-canvas'||n.props.class==='role-mini-canvas'),false)
  assert.ok(text(root).includes(zh.companion.portraitEmpty))
  assert.equal(fixture.stageMounts(),2)
})
test('image decode failure releases the shared Blob once and keeps both portrait views out of WebGL',async t=>{
  t.mock.method(globalThis,'fetch',async()=>portraitResponse())
  const revoke=t.mock.method(URL,'revokeObjectURL')
  const fixture=await mount(Chat,'en',host=>{host.companion.roles[0].portraitUrl=privatePortrait})
  const main=all(root).find(n=>n.props.class==='role-stage-portrait'),mini=all(root).find(n=>n.props.class==='role-mini-portrait')
  assert.match(main.props.src,/^blob:/)
  main.props.onError();mini.props.onError();await tick()
  assert.equal(all(root).some(n=>n.props.class==='role-stage-portrait'),false)
  assert.equal(all(root).some(n=>n.props.class==='role-mini-portrait'),false)
  assert.deepEqual(revoke.mock.calls.map(call=>call.arguments),[[main.props.src]])
  assert.ok(text(root).includes(en.companion.portraitImageFailed))
  assert.equal(fixture.stageMounts(),0)
  fixture.companion.roles[0].portraitUrl='';await tick()
  assert.ok(text(root).includes(en.companion.portraitEmpty))
  assert.doesNotMatch(text(root),/Could not load the portrait/)
  assert.equal(fixture.stageMounts(),0)
})
test('clearing a portrait removes the binding without assigning a replacement',async()=>{
  const fixture=await mount(Settings,'zh',host=>{host.companion.roles[0].portraitUrl=privatePortrait})
  await all(root).find(n=>n.type==='button'&&text(n)===zh.companion.portraitClear).props.onClick();await tick()
  assert.equal(fixture.companion.activeRole.portraitUrl,'')
  assert.deepEqual(fixture.calls,[{owner:11,roleId:7,data:{portraitUrl:''}}])
  assert.ok(text(root).includes(zh.companion.portraitLibraryEmpty))
})
test('a new portrait upload binds its private route to the current role and displays its Blob thumbnail',async t=>{
  t.mock.method(globalThis,'fetch',async()=>portraitResponse())
  const uploads=[],library=[]
  const fixture=await mount(Settings,'zh',host=>{
    host.api.getSettingPortraits=async()=>({data:library})
    host.api.uploadSettingAsset=async(kind,file,ctx)=>{
      uploads.push({kind,file,ctx});library.push({id:'00000000-0000-0000-0000-000000000001',fileName:file.name,fileUrl:privatePortrait,owned:true})
      return{data:library[0]}
    }
  })
  const file=new File([portraitBytes],'uploaded.png',{type:'image/png'})
  await all(root).find(n=>n.type==='input'&&n.props.accept?.includes('.png')).props.onChange({target:{files:[file],value:'uploaded.png'}});await tick()
  assert.equal(uploads.length,1);assert.equal(uploads[0].kind,'portrait');assert.equal(uploads[0].file,file)
  assert.equal(uploads[0].ctx.owner,11);assert.equal(uploads[0].ctx.roleId,7);assert.equal(uploads[0].ctx.session,fixture.user.token)
  assert.deepEqual(fixture.calls,[{owner:11,roleId:7,data:{portraitUrl:privatePortrait}}])
  assert.equal(fixture.companion.activeRole.portraitUrl,privatePortrait)
  assert.match(all(root).find(n=>n.props.class==='role-row-thumb').props.src,/^blob:/)
})
test('an upload response with a legacy public portrait cannot update the role',async()=>{
  const fixture=await mount(Settings,'zh',host=>{host.api.uploadSettingAsset=async()=>({data:{fileUrl:'/portraits/portrait-1.svg'}})})
  await all(root).find(n=>n.type==='input'&&n.props.accept?.includes('.png')).props.onChange({target:{files:[new File([portraitBytes],'uploaded.png',{type:'image/png'})],value:'uploaded.png'}});await tick()
  assert.deepEqual(fixture.calls,[])
  assert.deepEqual(fixture.warnings,[zh.companion.portraitSaveFailed])
  assert.equal(all(root).some(n=>n.props.class==='role-row-thumb'),false)
})
test('deleting an assigned upload clears the binding and releases its thumbnail without a replacement',async t=>{
  t.mock.method(globalThis,'fetch',async()=>portraitResponse())
  const imageReady=Promise.withResolvers(),createObjectURL=URL.createObjectURL.bind(URL)
  t.mock.method(URL,'createObjectURL',blob=>{const url=createObjectURL(blob);imageReady.resolve();return url})
  const revoke=t.mock.method(URL,'revokeObjectURL'),library=[{id:'00000000-0000-0000-0000-000000000001',fileName:'uploaded.png',fileUrl:privatePortrait,owned:true}],removed=[]
  const fixture=await mount(Settings,'zh',host=>{
    host.companion.roles[0].portraitUrl=privatePortrait
    host.api.getSettingPortraits=async()=>({data:library})
    host.api.deleteSettingPortrait=async(id,ctx)=>{removed.push([id,ctx.owner]);library.splice(0)}
  })
  await imageReady.promise;await nextTick()
  const url=all(root).find(n=>n.props.class==='role-row-thumb').props.src
  assert.match(url,/^blob:/)
  await all(root).find(n=>n.type==='button'&&n.props.class==='role-row-remove').props.onClick({stopPropagation(){}});await tick()
  assert.deepEqual(removed,[['00000000-0000-0000-0000-000000000001',11]])
  assert.deepEqual(fixture.calls,[{owner:11,roleId:7,data:{portraitUrl:''}}])
  assert.equal(all(root).some(n=>n.props.class==='role-row-thumb'),false)
  assert.deepEqual(revoke.mock.calls.map(call=>call.arguments),[[url]])
  assert.ok(text(root).includes(zh.companion.portraitLibraryEmpty))
})
test('portrait CSS centers the whole image in the full frame without cropping or fading it',async()=>{
  const source=await readFile(new URL('./RoleChatView.vue',import.meta.url),'utf8')
  const rules=[...source.matchAll(/\.role-stage-portrait\s*\{([^}]+)\}/g)]
  assert.equal(rules.length,1,'breakpoints must not override portrait positioning')
  for(const required of [/inset:\s*0\s*;/,/width:\s*100%\s*;/,/height:\s*100%\s*;/,/object-fit:\s*contain\s*;/,/object-position:\s*center\s*;/])assert.match(rules[0][1],required)
  assert.doesNotMatch(rules[0][1],/(?:left|right|top|bottom|transform|mask-image)\s*:/)
  assert.doesNotMatch(source,/\.role-stage-canvas\s*,\s*\.role-stage-portrait/)
  const mini=source.match(/\.role-mini-portrait\s*\{([^}]+)\}/)[1]
  assert.match(mini,/width:\s*100%\s*;/);assert.match(mini,/height:\s*100%\s*;/);assert.match(mini,/object-position:\s*center\s*;/)
  assert.match(source.match(/\.role-stage-canvas\s*\{([^}]+)\}/)[1],/width:\s*58%\s*;/)
})
test('the header actions place skills and rename between model capsule and assistant switch and open conversation-scoped skills',async()=>{
  await mount()
  assert.equal(all(root).some(n=>n.props.class==='role-chat-tools'),false)
  const header=all(root).find(n=>n.props.class==='role-chat-head');assert.ok(header)
  const actions=all(header).find(n=>n.props.class==='role-chat-actions');assert.ok(actions)
  const buttons=actions.children.filter(n=>n.type==='button')
  assert.equal(buttons.length,5)
  assert.equal(buttons[0].props.class,'role-model-capsule')
  assert.ok(text(buttons[1]).includes('Skills / 人格'))
  assert.ok(text(buttons[2]).includes('改名'))
  assert.equal(buttons[3].props.class,'role-chat-switch')
  assert.equal(buttons[4].props.class,'role-chat-icon')
  buttons[1].props.onClick();await tick()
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
test('English uses short visible tool labels in the header actions',async()=>{
  await mount(Chat,'en');const actions=all(root).find(n=>n.props.class==='role-chat-actions')
  assert.ok(actions)
  assert.ok(text(actions).includes('Skills / persona'));assert.ok(text(actions).includes('Rename'))
})
