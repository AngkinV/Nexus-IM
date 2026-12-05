import { readFile } from 'node:fs/promises'
import { basename, dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { compileScript, parse } from '@vue/compiler-sfc'

export const roleEntrySource = resolve(dirname(fileURLToPath(import.meta.url)), '..')
export function roleEntryPlugin(realElementPlus = false) {
  return { name: 'synthetic-role-entry-host', setup(build) {
    build.onResolve({ filter: /^@\/stores\/|^@\/services\/(api|runtimeConfig)$|tavernStage$|^element-plus$/ }, args => {
      if (args.path === 'element-plus' && realElementPlus) return
      return { path: args.path, namespace: 'entry-boundary' }
    })
    build.onLoad({ filter: /.*/, namespace: 'entry-boundary' }, ({ path }) => {
      if (path === 'element-plus') return { contents: 'export const ElMessage={success:v=>globalThis.roleEntryHost.message.success(v),warning:v=>globalThis.roleEntryHost.message.warning(v),error:v=>globalThis.roleEntryHost.message.error(v)}, ElMessageBox={prompt:(...v)=>globalThis.roleEntryHost.messageBox.prompt(...v),confirm:(...v)=>globalThis.roleEntryHost.messageBox.confirm(...v)}' }
      if (path.endsWith('tavernStage')) return { contents: 'export const mountTavernStage=()=>globalThis.roleEntryHost.stage.create(), mountTavernMini=()=>globalThis.roleEntryHost.stage.create(), characterModelSource=c=>globalThis.roleEntryHost.characterModelSource(c)' }
      if (path.endsWith('/runtimeConfig')) return { contents: 'export const SERVER_BASE_URL="https://synthetic.invalid"' }
      if (path.endsWith('/api')) return { contents: 'export const companionAPI={getRoles:(...v)=>globalThis.roleEntryHost.api.getRoles(...v)}, userAPI={getSettingModels:(...v)=>globalThis.roleEntryHost.api.getSettingModels(...v),getSettingMotions:(...v)=>globalThis.roleEntryHost.api.getSettingMotions(...v),getSettingPortraits:(...v)=>globalThis.roleEntryHost.api.getSettingPortraits(...v),uploadSettingAsset:(...v)=>globalThis.roleEntryHost.api.uploadSettingAsset(...v),deleteSettingPortrait:(...v)=>globalThis.roleEntryHost.api.deleteSettingPortrait(...v)}' }
      if (path.endsWith('/agentProviders')) return { contents: 'export const describeModelError=e=>({key:null,fallback:e.summary||e.code,detail:"",settings:false})' }
      const name = path.split('/').at(-1)
      return { contents: `export const use${name[0].toUpperCase()+name.slice(1)}Store=()=>globalThis.roleEntryHost.${name}` }
    })
    build.onResolve({ filter: /\.vue$/ }, args => {
      const path = args.path.startsWith('@/') ? resolve(roleEntrySource,args.path.slice(2)) : resolve(args.resolveDir,args.path)
      return ['RoleChatView.vue','RoleSettingsPanel.vue'].includes(basename(path))
        ? { path, namespace: 'entry-sfc' } : { path: basename(path,'.vue'), namespace: 'entry-widget' }
    })
    build.onResolve({ filter: /^@\// }, args => ({ path: resolve(roleEntrySource,args.path.slice(2)+'.js') }))
    build.onLoad({ filter: /.*/, namespace: 'entry-sfc' }, async ({ path }) => {
      const id = basename(path,'.vue').toLowerCase()
      const script = compileScript(parse(await readFile(path,'utf8'),{filename:path}).descriptor,{id,inlineTemplate:true}).content
      return { contents: script.replace('export default','const component=')+`;component.__scopeId="data-v-${id}";export default component;`, resolveDir: dirname(path) }
    })
    build.onLoad({ filter: /.*/, namespace: 'entry-widget' }, ({ path }) => ({ contents: path === 'RoleSkillsPanel'
      ? `import {h} from 'vue'; export default {name:'RoleSkillsPanel',props:{roleId:[Number,String],roleVersion:Number,conversationScoped:Boolean},inheritAttrs:false,setup:(p,{attrs})=>()=>h('section',{'data-widget':'RoleSkillsPanel','role-id':p.roleId,'role-version':p.roleVersion,'conversation-scoped':p.conversationScoped,...attrs})}`
      : `import {h} from 'vue'; export default {name:'${path}',inheritAttrs:false,setup:(_, {attrs,slots})=>()=>h('section',{'data-widget':'${path}',...attrs},slots.default?.())}`, resolveDir: roleEntrySource }))
  } }
}
