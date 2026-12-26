import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import en from '../../locales/en.json' with { type: 'json' }
import zh from '../../locales/zh.json' with { type: 'json' }

// What can be checked without a browser: the words exist in both languages, the
// button is where it was asked for, and the panel keeps the sizes and greys it was
// designed with. How the panel behaves is driven in AgentChatView.test.mjs.
const source = name => readFileSync(new URL(name, import.meta.url), 'utf8')
const panel = source('./AgentScopePanel.vue'), composer = source('./AgentComposer.vue')
const leaves = (node, prefix = '') => Object.entries(node).flatMap(([key, value]) => typeof value === 'string' ? [prefix + key] : leaves(value, `${prefix}${key}.`))
const style = panel.slice(panel.indexOf('<style scoped>'))

test('every scope message exists in both languages, is used, and every key the code asks for exists', () => {
  assert.deepEqual(leaves(zh.agentScope).sort(), leaves(en.agentScope).sort())
  for (const [name, messages] of [['en', en.agentScope], ['zh', zh.agentScope]]) {
    for (const key of leaves(messages)) {
      const text = key.split('.').reduce((node, part) => node[part], messages)
      assert.ok(text.trim(), `${name} ${key} is not empty`)
      // "|" splits plurals and "@" links messages in vue-i18n; neither belongs in these sentences.
      assert.doesNotMatch(text, /[|@]/, `${name} ${key}`)
    }
  }
  const code = [panel, composer, source('./AgentChatView.vue'), source('../../stores/agent.js')].join('\n')
  // Keys built from a value: each family is listed with the values the code can produce.
  const families = { compact: ['none', 'pending', 'confirmed', 'running', 'loading'], state: ['none', 'pending', 'confirmed', 'running', 'loading'], status: ['none', 'pending', 'confirmed', 'running', 'loading'],
    preset: ['day', 'week', 'all', 'custom'], error: ['zone', 'invalid', 'nonexistent', 'ambiguous', 'order', 'empty'] }
  for (const [family, members] of Object.entries(families)) {
    assert.ok(code.includes(`agentScope.${family}.\${`), `${family} keys are built in code`)
    assert.deepEqual(Object.keys(en.agentScope[family]).sort(), [...members].sort(), family)
  }
  const time = source('./scopeTime.mjs')
  for (const code of families.error) assert.ok(time.includes(`ScopeTimeError('${code}'`), `scopeTime raises ${code}`)
  assert.deepEqual([...time.matchAll(/ScopeTimeError\('(\w+)'/g)].map(m => m[1]).filter(code => !families.error.includes(code)), [], 'no error without a message')
  assert.ok(code.includes('agentScope.${group.type}') && code.includes('agentScope.${item.type}') && code.includes("'agentScope.' + target.type"))
  const asked = new Set([...code.matchAll(/agentScope\.([A-Za-z]+(?:\.[A-Za-z]+)*)/g)].map(m => m[1]))
  const known = new Set(leaves(en.agentScope))
  const dynamic = key => Object.keys(families).some(family => key === family || key.startsWith(`${family}.`)) || ['contact', 'group'].includes(key)
  assert.deepEqual([...asked].filter(key => !known.has(key) && !dynamic(key)), [], 'no key is asked for that the locales lack')
  // Compatibility keys stay present even where this new layout no longer renders
  // them. The two permission reminders are still visible in their relevant sections.
  const kept = ['candidate', 'confirmed', 'nextSelection', 'override', 'receiptObjects', 'unconfirmed']
  for (const key of kept) assert.ok(en.agentScope[key] && zh.agentScope[key], `${key} remains available in both languages`)
  assert.deepEqual([...known].filter(key => !asked.has(key) && !dynamic(key)).sort(), ['confirmed', 'nextSelection', 'receiptObjects', 'unconfirmed'], 'only the four legacy presentation messages are unused')
  assert.match(panel, /t\('agentScope\.candidate'\)/)
  assert.match(panel, /t\('agentScope\.override'\)/)
  assert.equal(en.agentScope.nextSelection, 'Next request: local selection and confirmation (not a grant)')
  assert.equal(zh.agentScope.unconfirmed, '尚未确认')
})

test('continuous reading consent uses local contract copy without changing global locales or permissions', () => {
  assert.match(panel, /useScope: 'local'/)
  assert.match(panel, /Confirm once to keep using this scope in this conversation/)
  assert.match(panel, /Saving an unchanged confirmed scope does not consume its confirmation/)
  assert.match(composer, /sameScopeSelection\(run.scopeSelection, workspace.scopeSelection\)/)
  const failure = composer.slice(composer.indexOf('const lastTurnFailed'), composer.indexOf('const scopePendingSummary'))
  assert.doesNotMatch(failure, /errorText|lastError/)
})

test('the one scope anchor and KB selector remain in the new two-control composer; the old inline block is gone', () => {
  // The retired inline pair was a second presentation of the same capabilities.
  // The frozen new geometry uses a zero-footprint Scope host and the '+' KB menu.
  assert.match(composer, /<div v-if="isWorkbench" class="wb-scope-host">\s*<AgentScopePanel ref="scopePanel" :submitting="submitting" workbench \/>/)
  assert.match(composer, /<KnowledgeBaseSelector[^>]*@manage="openKbManagerFromMenu"/)
  assert.match(composer, /\.scope-context-tools\{display:inline-flex;align-items:center;gap:2px;min-width:0;max-width:100%\}/, 'frozen CSS remains unchanged')
  assert.equal((composer.match(/<AgentScopePanel /g) || []).length, 1)
  assert.ok(composer.indexOf('<AgentScopePanel ') < composer.indexOf('<textarea '), 'the existing anchor is mounted before the prompt')
  assert.doesNotMatch(composer, /el-collapse|scope-controls|scope-groups/)
  assert.match(composer, /const scopePending = computed\(\(\) => workspace\.scopeSelection\.targets\.length > 0 && !workspace\.scopeConfirmed\)/)
  const disabled = composer.match(/class="send wb-send-btn"[^>]*:disabled="([^"]+)"/)?.[1]
  assert.ok(disabled, 'send disabled expression exists')
  for (const flag of ['!draft.trim()', 'busy', 'uploading', 'scopePending']) assert.ok(disabled.split(/\s*\|\|\s*/).includes(flag), flag + ' remains an independent send gate')
  const disabledExpression = composer.match(/class="send wb-send-btn"[^>]*:disabled="([^"]+)"/)?.[1]
  assert.ok(disabledExpression, 'the rendered send button has an actual disabled expression')
  const evaluateDisabled = Function('draft', 'busy', 'uploading', 'scopePending', 'props', `return Boolean(${disabledExpression})`)
  assert.equal(evaluateDisabled('hello', false, false, false, { modelConfiguration: { state: 'configured' } }), false)
  for (const state of ['loading', 'unconfigured', 'failed']) assert.equal(evaluateDisabled('hello', false, false, false, { modelConfiguration: { state } }), true)
  for (const args of [['', false, false, false], ['hello', true, false, false], ['hello', false, true, false], ['hello', false, false, true]]) assert.equal(evaluateDisabled(...args, {}), true)
  assert.match(composer, /composing\.value \|\| scopePending\.value\) return/)
  assert.match(composer, /agentScope\.confirmFirst[\s\S]{0,120}@click="openScope"/)
})

test('confirm/save/load still use the same stores, now behind full owned navigation and unmount tickets', () => {
  assert.equal((panel.match(/workspace\.confirmScope\(\)/g) || []).length, 1)
  assert.match(panel, /class="scope-primary"[^>]*@click="workspace\.confirmScope\(\)"/)
  assert.equal((panel.match(/workspace\.saveScope\(/g) || []).length, 1)
  assert.match(panel, /await workspace\.saveScope\(sid\)/)
  assert.match(panel, /sid = await agent\.ensureSession\(\)/)
  assert.match(panel, /if \(!current\(\) \|\| sid !== agent\.sessionId\) return\s+await workspace\.loadScope\(sid, current\)/)
  assert.match(panel, /function close\(refocus = false\) \{ open\.value = false; if \(refocus && alive\) returnFocus\?\.focus\(\) \}/)
  assert.equal((panel.match(/= scopeContext\(\)/g) || []).length, 3, 'load/save/group entry use the same context boundary')
  assert.match(panel, /alive && mine === epoch && generation === navigationGeneration\.value/)
  assert.match(panel, /sameAccountSession\(account, user\.captureSession\(\)\)/)
  assert.match(panel, /openMainTarget\(\{ kind: 'chat', id: group\.id, chat: group \}\)/)
  assert.equal((panel.match(/new ResizeObserver\(measure\)/g) || []).length, 1)
  assert.match(panel, /function release\(\) \{[^}]*sizes\.disconnect\(\) \}/)
  assert.match(panel, /if \(!shown\) \{ release\(\); return \}/)
  assert.match(panel, /onBeforeUnmount\(\(\) => \{ alive = false; \+\+epoch; open\.value = false; release\(\) \}\)/)
  assert.doesNotMatch(panel, /takeScope|invalidateScope|bindingVersion\s*=[^=]|scopeConfirmed\s*=\s*true/)
  assert.match(panel, /\{ type: item\.type, id: item\.id \}/)
  assert.doesNotMatch(panel, /axios|fetch\(|agentAPI|defineStore|useRouter/)
})

test('a dialog anchored above the button on a desktop, a bottom sheet at 480px and under, with 44px targets on touch', () => {
  assert.match(panel, /<Teleport to="body" :disabled="!narrow">/, 'a narrow sheet escapes ancestor transforms and clipping')
  assert.match(panel, /:style="place" @keydown="onKey"/, 'teleported controls still handle Escape and focus trapping')
  assert.match(panel, /!anchor\.value\.contains\(event\.target\) && !panel\.value\?\.contains\(event\.target\)/, 'an inside press on a teleported panel does not count as outside')
  assert.match(panel, /aria-haspopup="dialog" :aria-expanded="open" aria-controls="agent-scope-panel"/)
  assert.match(panel, /id="agent-scope-panel"[^>]*role="dialog"[^>]*aria-labelledby="agent-scope-title" aria-describedby="agent-scope-about"/)
  assert.match(panel, /Math\.min\(420, bounds\.width - 16\)/)
  // The summary is what is limited to 220px and cut with an ellipsis. The button is not
  // capped as a whole (that would cut the state, the one thing it is there to show); it
  // only shrinks when the toolbar itself is narrower, and the name never gives way first.
  assert.match(style, /\.scope-state\{min-width:0;max-width:220px;overflow:hidden;text-overflow:ellipsis/)
  assert.match(style, /\.scope-trigger\{[^}]*min-width:0;[^}]*white-space:nowrap/)
  assert.doesNotMatch(style, /\.scope-trigger\{[^}]*max-width/)
  assert.match(style, /\.scope-anchor\{[^}]*min-width:0/)
  assert.match(style, /\.scope-name\{flex:none\}/)
  assert.match(style, /\.scope-panel\{position:absolute;[^}]*left:var\(--scope-shift\);bottom:calc\(100% \+ 8px\);[^}]*width:var\(--scope-width\);max-height:min\(720px,var\(--scope-max\)\);[^}]*border-radius:16px/)
  // The title and the actions stay put; only the middle scrolls.
  assert.match(style, /\.scope-head\{[^}]*flex:none;padding:16px 16px 12px/)
  assert.match(style, /\.scope-body\{[^}]*gap:12px;flex:1;min-height:0;[^}]*overflow-y:auto/)
  assert.match(style, /\.scope-foot\{[^}]*flex:none/)
  assert.match(style, /\.scope-presets\{display:flex;flex-wrap:wrap;gap:6px\}/, 'desktop presets share intrinsic width instead of splitting a label across lines')
  assert.match(style, /\.scope-chip\{[^}]*white-space:nowrap/)
  assert.match(style, /@media\(max-height:600px\)\{\s*\.scope-panel\{overflow-y:auto;overscroll-behavior:contain\}\s*\.scope-body\{flex:none;overflow-y:visible\}/, 'short windows can reach the entire form rather than clipping its fixed header and footer')
  const narrow = style.slice(style.indexOf('@media(max-width:480px){'))
  assert.match(narrow, /\.scope-panel\{position:fixed;left:8px;right:8px;bottom:max\(8px,env\(safe-area-inset-bottom\)\);width:auto;max-height:85dvh\}/)
  assert.match(narrow, /\.scope-name\.wide\{display:none\}\.scope-name\.narrow\{display:inline\}/, 'a shorter name, the state stays')
  assert.match(narrow, /\.scope-field\{grid-template-columns:minmax\(0,1fr\)/, 'a date-time field takes the full width of a narrow sheet')
  assert.match(style, /@media\(max-width:768px\),\(pointer:coarse\)\{\s*\.scope-trigger,\.scope-btn,\.scope-primary,\.scope-chip,\.scope-link,\.scope-item label,\.scope-part summary\{min-height:44px\}/, '44px controls cover the whole mobile breakpoint as well as coarse pointers')
  assert.match(style, /bottom:calc\(max\(8px,env\(safe-area-inset-bottom,0px\)\) \+ max\(0px,calc\(100dvh - var\(--app-height,100dvh\)\)\)\)/, 'the mobile sheet remains bottom-aligned above a contracted visual viewport')
  assert.match(style, /max-height:calc\(var\(--app-height,100vh\) - 16px/, 'the same actual app height limits the entire sheet')
  assert.match(style, /prefers-reduced-motion:reduce/)
})

test('the panel is drawn in the workbench greys only', () => {
  const colours = [...style.matchAll(/#([0-9a-f]{3}|[0-9a-f]{6})\b/gi)].map(m => m[1])
  assert.ok(colours.length > 20)
  for (const hex of colours) {
    const [r, g, b] = (hex.length === 3 ? [...hex].map(c => c + c) : hex.match(/../g)).map(pair => parseInt(pair, 16))
    assert.ok(Math.max(r, g, b) - Math.min(r, g, b) <= 8, `#${hex} is a grey`)
  }
  assert.doesNotMatch(style, /amber|emerald|backdrop-filter|@keyframes|animation/)
  // Fields take the shared capsule classes instead of restyling inputs here.
  assert.equal((panel.match(/class="nx-field"/g) || []).length, 3)
  assert.doesNotMatch(style, /\.nx-field/)
})

test('the scope prompt action keeps a readable paired foreground in both themes and on hover', () => {
  const composerStyle = composer.slice(composer.indexOf('<style scoped>'))
  const declarations = selector => {
    const escaped = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
    const rule = composerStyle.match(new RegExp(`^${escaped}\\{([^}]*)\\}`, 'm'))?.[1]
    assert.ok(rule, `${selector} exists as a standalone overriding rule`)
    assert.doesNotMatch(rule, /(?:^|;)color:\s*#(?:fff|ffffff)\b/i)
    return Object.fromEntries(rule.split(';').filter(Boolean).map(value => { const at = value.indexOf(':'); return [value.slice(0, at), value.slice(at + 1)] }))
  }
  const normal = declarations('.scope-primary-btn'), hover = { ...normal, ...declarations('.scope-primary-btn:hover:not(:disabled)') }
  const reference = source('../../styles/workbench-reference.css')
  const palette = marker => {
    const start = reference.indexOf(marker)
    assert.ok(start >= 0, `palette ${marker} exists`)
    const block = reference.slice(reference.indexOf('{', start) + 1, reference.indexOf('}', start))
    return Object.fromEntries([...block.matchAll(/(--wb-[\w-]+):\s*(#[\da-f]{6})\s*;/gi)].map(match => [match[1], match[2]]))
  }
  const resolve = (expression, tokens, depth = 0) => {
    assert.ok(depth < 12, 'theme token recursion is bounded')
    if (/^#[\da-f]{6}$/i.test(expression)) return expression
    const variable = expression.match(/^var\((--[\w-]+)(?:,\s*(.*))?\)$/)
    assert.ok(variable, `resolvable actual action declaration: ${expression}`)
    return resolve(tokens[variable[1]] ?? variable[2], tokens, depth + 1)
  }
  const rgb = hex => hex.slice(1).match(/../g).map(pair => parseInt(pair, 16))
  const luminance = values => values.map(raw => {
    const value = raw / 255
    return value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4
  }).reduce((sum, value, index) => sum + value * [0.2126, 0.7152, 0.0722][index], 0)
  const cases = [['light', palette('.workbench-theme,')], ['dark', palette('[data-theme="dark"] .workbench-theme,')],
    ['alternate blue primary', { ...palette('.workbench-theme,'), '--wb-solid': '#007aff', '--wb-on-solid': '#ffffff', '--wb-text-strong': '#1d1d1f', '--wb-canvas': '#ffffff' }]]
  for (const [name, paletteTokens] of cases) {
    const tokens = { ...paletteTokens, '--nx-primary': 'var(--wb-solid)', '--nx-on-primary': 'var(--wb-on-solid)' }
    for (const [state, rule] of [['normal', normal], ['hover', hover]]) {
      const bg = rgb(resolve(rule.background, tokens)), fg = rgb(resolve(rule.color, tokens)), opacity = Number(rule.opacity ?? 1)
      // Resolve what the action actually draws, not an unused primary/on-primary pair.
      for (const parent of [rgb(tokens['--wb-canvas']), [0, 0, 0], [128, 128, 128], [255, 255, 255]]) {
        const mix = color => color.map((value, index) => value * opacity + parent[index] * (1 - opacity))
        const a = luminance(mix(bg)), b = luminance(mix(fg)), ratio = (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05)
        assert.ok(ratio >= 4.5, `${name}/${state} actual action contrast is ${ratio.toFixed(2)}:1`)
      }
    }
  }
})

test('typing keeps a single outer prompt card and no inner textarea frame in any focus state', () => {
  const template = composer.slice(0, composer.indexOf('</template>'))
  const composerStyle = composer.slice(composer.indexOf('<style scoped>'))
  const normal = composerStyle.match(/(?:^|\n)textarea\{([^}]*)\}/)?.[1]
  assert.ok(normal, 'the normal textarea style exists')
  const states = ['hover', 'focus', 'focus-visible'].map(state => {
    const selector = `.wb-prompt-card .prompt-row textarea:${state}`
    const start = composerStyle.indexOf(selector)
    assert.ok(start >= 0, `${state} is explicitly borderless`)
    const brace = composerStyle.indexOf('{', start)
    return composerStyle.slice(brace + 1, composerStyle.indexOf('}', brace))
  })
  for (const rule of [normal, ...states]) {
    assert.match(rule, /(?:^|;)background:transparent(?:;|$)/)
    assert.match(rule, /(?:^|;)border:0(?:;|$)/)
    assert.match(rule, /(?:^|;)outline:0(?:;|$)/)
    assert.match(rule, /(?:^|;)box-shadow:none(?:;|$)/)
  }
  assert.equal((composer.match(/<textarea\b/g) || []).length, 1)
  assert.equal((composer.match(/<div class="prompt-box"/g) || []).length, 1)
  assert.doesNotMatch(template, /class="horizon-glow-arc"/)
  assert.match(composerStyle, /\.prompt-box:focus-within\{box-shadow:0 0 0 1px var\(--field-ring-focus\) inset\}/, 'the only field focus ring remains on the outer shell')
  assert.match(composer, /v-if="starsVisible" class="wb-dock-stars"/, 'ambient stars are preserved')
})
