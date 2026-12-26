import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'

const read = rel => readFileSync(new URL(rel, import.meta.url), 'utf8')

const sessionList = read('./AgentSessionList.vue')
const telemetrySource = read('./workbenchTelemetry.js')
const workbenchCss = read('../../styles/workbench-reference.css')
const homeWelcome = read('../standby/HomeWelcome.vue')
const topBar = read('../layout/TopBar.vue')
const navRail = read('../layout/NavRail.vue')
const leftPanel = read('../layout/LeftPanel.vue')
const composer = read('./AgentComposer.vue')
const agentStoreSource = read('../../stores/agent.js')

function stripJsComments(code) {
  return code
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/(^|[^:\\])\/\/[^\n]*/g, '$1')
}

function extractFunctionSource(source, name) {
  const start = source.indexOf(`function ${name}(`)
  assert.ok(start >= 0, `function ${name} exists`)
  const braceStart = source.indexOf('{', start)
  assert.ok(braceStart > start, `function ${name} has body`)
  let depth = 0
  for (let i = braceStart; i < source.length; i++) {
    const ch = source[i]
    if (ch === '{') depth += 1
    else if (ch === '}') {
      depth -= 1
      if (depth === 0) return source.slice(start, i + 1)
    }
  }
  assert.fail(`unterminated function ${name}`)
}

test('fused workbench preserves 4-HTML module order, 4 tabs, per-tab heatmap capacities (64 all / 32 run), and read-only run inspection', () => {
  const searchIndex = sessionList.indexOf('class="wb-session-search"')
  const tabsIndex = sessionList.indexOf('class="wb-fuse-tabs"')
  const pulseIndex = sessionList.indexOf('data-module="pulse"')
  const quireIndex = sessionList.indexOf('data-module="quire"')
  const spliceIndex = sessionList.indexOf('data-module="splice"')
  const monitorIndex = sessionList.indexOf('class="wb-monitor-strip"')
  const footerIndex = sessionList.indexOf('class="wb-sidebar-tools')

  assert.ok(searchIndex > 0, 'search bar exists')
  assert.ok(searchIndex < tabsIndex && tabsIndex < pulseIndex && pulseIndex < quireIndex && quireIndex < spliceIndex && spliceIndex < monitorIndex && monitorIndex < footerIndex)
  for (const tabKey of ["'all'", "'pulse'", "'quire'", "'splice'"]) {
    assert.ok(sessionList.includes(tabKey), `filter tab ${tabKey} present`)
  }
  assert.match(sessionList, /HEATMAP_CAPACITY_RUN\s*:\s*HEATMAP_CAPACITY_FUSED/)
  assert.match(sessionList, /data-pulse-detail/)
  assert.match(sessionList, /class="wb-run-history-list"/)
  assert.match(sessionList, /class="wb-step-list"/)

  // Read-only run history selection never mutates sessionId, composer state, or triggers send/retry/resume/navigation.
  const selectFnRaw = extractFunctionSource(sessionList, 'selectHistoryRun')
  const selectFnCode = stripJsComments(selectFnRaw)
  assert.doesNotMatch(selectFnCode, /\b(sessionId|send|sendMessage|retry|retryMessage|resume|resumeMessage|openMainTarget|agentStore)\b/)
  assert.match(selectFnCode, /selectedRunKey\.value\s*=\s*telemetry\.value\.liveRun\?\.key\s*===\s*key\s*\?\s*null\s*:\s*key/)

  // Historical runs without linkedKbId / kbSources never borrow current knowledgeStore.activeKb.
  const kbBlock = sessionList.slice(
    sessionList.indexOf('const selectedRunKbLabel = computed'),
    sessionList.indexOf('const workspaceKbLabel = computed')
  )
  assert.doesNotMatch(stripJsComments(kbBlock), /knowledgeStore\.activeKb/)
  assert.match(sessionList, /v-if="selectedRunKbLabel \|\| kbSources\.length"/)

  // Store restoredRun preserves raw Java durable DTO provenance without altering the event pipeline.
  assert.match(agentStoreSource, /startedAt:\s*run\.startedAt\s*\?\?/)
  assert.match(agentStoreSource, /recordSource:\s*'durable'/)
  assert.doesNotMatch(sessionList, /TTFT|缓存写入与状态同步|收藏与置顶/)
})

test('sessions view preserves Main real hierarchy contract (rootSessions/childrenOf/pendingFor/orphan/delete guards) layered with fused 32px blob, 28px folder rows, zero lines, and HTML search/tab tokens', () => {
  assert.match(sessionList, /id="nxSbActiveGrad"/)
  assert.match(sessionList, /#f472b6/)
  assert.match(sessionList, /#d946ef/)
  assert.match(sessionList, /#9333ea/)
  assert.match(sessionList, /class="wb-folder-icon"/)
  assert.match(sessionList, /data-new-root/)
  assert.match(sessionList, /data-creating-root/)
  assert.match(sessionList, /data-creating-child/)
  assert.match(sessionList, /:data-root-session-id="root\.sessionId"/)
  assert.match(sessionList, /:data-child-session-id="s\.sessionId"/)
  assert.match(sessionList, /:data-parent-session-id="s\.parentSessionId"/)
  assert.match(sessionList, /:data-origin-run-id="s\.originRunId \|\| undefined"/)
  assert.match(sessionList, /v-if="orphanSessions\.length"/)
  assert.match(sessionList, /externalTerminal\.select\(null\)/)

  // Child rows stay single-line (28px) with accessible tooltip/sr-only preview & @click.stop actions.
  const childListTpl = sessionList.slice(
    sessionList.indexOf('class="wb-tree-children"'),
    sessionList.indexOf('v-if="orphanSessions.length"')
  )
  assert.doesNotMatch(childListTpl, /wb-row-preview/)
  assert.match(childListTpl, /:title="childSessionTooltip\(s\)"/)
  assert.match(childListTpl, /class="wb-sr-only"/)
  assert.match(childListTpl, /@click\.stop="onRename\(s\)"/)
  assert.match(childListTpl, /@click\.stop="onDelete\(s\)"/)

  const topBlock = workbenchCss.slice(
    workbenchCss.indexOf('/* ── D3–D5: Fused Secondary Workbench Panel'),
    workbenchCss.indexOf('/* Scrollable Fused Modules Container */')
  )
  assert.match(topBlock, /\.wb-session-list \.wb-session-search input\s*\{[^}]*font-size:\s*14px;[^}]*line-height:\s*20px;/s)
  assert.match(topBlock, /\.wb-session-list \.wb-search-kbd\s*\{[^}]*font:\s*500 12px\/16px var\(--wb-mono\);/s)
  assert.match(topBlock, /\.wb-fuse-tabs\s*\{[^}]*gap:\s*4px;[^}]*padding:\s*4px;/s)
  assert.match(topBlock, /\.wb-fuse-tab\s*\{[^}]*padding:\s*4px;[^}]*font-size:\s*12px;[^}]*line-height:\s*16px;/s)

  const treeBlock = workbenchCss.slice(
    workbenchCss.indexOf('/* MODULE 2: Strict Agent Session Tree'),
    workbenchCss.indexOf('/* MODULE 3: Workspace & External Terminals')
  )
  assert.match(treeBlock, /\.wb-agent-tree\s*\{[^}]*gap:\s*0;[^}]*border:\s*0;[^}]*box-shadow:\s*none;/s)
  assert.match(treeBlock, /\.wb-blob-avatar\s*\{[^}]*width:\s*32px;[^}]*height:\s*32px;/s)
  assert.match(treeBlock, /\.wb-tree-root\s*\{[^}]*position:\s*relative;[^}]*border-radius:\s*12px;/s)
  assert.match(treeBlock, /\.wb-tree-root-select\s*\{[^}]*padding:\s*8px 12px;/s)
  assert.match(treeBlock, /\.wb-tree-root-copy \.wb-session-title strong\s*\{[^}]*font-size:\s*13px;[^}]*line-height:\s*18px;[^}]*font-weight:\s*500;/s)
  assert.match(treeBlock, /\.wb-tree-children\s*\{[^}]*margin:\s*0 0 0 16px;[^}]*padding:\s*4px 0 0 12px;[^}]*border:\s*0;[^}]*gap:\s*4px;/s)
  assert.match(treeBlock, /\.wb-session-select\s*\{[^}]*padding:\s*4px 0;/s)
  assert.match(treeBlock, /\.wb-tree-children \.wb-session-title strong\s*\{[^}]*font-size:\s*14px;[^}]*line-height:\s*20px;[^}]*font-weight:\s*400;/s)
  assert.match(treeBlock, /\.wb-session-row-actions\s*\{[^}]*position:\s*absolute;[^}]*opacity:\s*0;[^}]*pointer-events:\s*none;/s)
  assert.match(treeBlock, /\.wb-tree-children li:focus-within \.wb-session-row-actions\s*\{[^}]*opacity:\s*1;[^}]*pointer-events:\s*auto;/s)
  assert.doesNotMatch(treeBlock, /border-left\s*:\s*1px|::before|::after|\.wb-row-preview/)
})

test('workspace view uses real task progress, single truthful workspaceExpanded state, and per-selected-target terminal guide without cross-target pollution', () => {
  assert.match(sessionList, /const taskProgressPct = computed\(\(\) => loadedTasks\.value\.length > 0 \? Math\.round\(\(completedTasks\.value \/ loadedTasks\.value\.length\) \* 100\) : 0\)/)
  assert.match(sessionList, /data-terminal-group="local"/)
  assert.match(sessionList, /data-terminal-group="remote"/)
  assert.match(sessionList, /v-for="target in terminalStore\.localTargets"/)
  assert.match(sessionList, /v-for="target in terminalStore\.remoteTargets"/)
  assert.match(sessionList, /data-workspace-context/)
  assert.match(sessionList, /processSamples:\s*null/)

  const spliceBlockTpl = sessionList.slice(
    sessionList.indexOf('<!-- Block 1: 会话工作区'),
    sessionList.indexOf('<!-- Block 2: 本机外部终端')
  )
  assert.match(spliceBlockTpl, /:aria-checked="String\(workspaceExpanded\)"/)
  assert.match(spliceBlockTpl, /:aria-expanded="String\(workspaceExpanded\)"/)
  assert.match(spliceBlockTpl, /<div v-if="workspaceExpanded" class="wb-local-view"/)
  assert.doesNotMatch(spliceBlockTpl, /workspaceExpanded \|\| sectionView === 'splice'/)
  assert.match(sessionList, /watch\(sectionView,\s*next => \{\s*if \(next === 'splice'\)/s)

  const guideFnSource = extractFunctionSource(sessionList, 'resolveTargetGuide')
  const resolveTargetGuide = new Function(`${guideFnSource}; return resolveTargetGuide;`)()
  const labels = { disabled: 'DISABLED', unauthorized: 'UNAUTH', unsupported: 'UNSUPPORTED', ready: 'READY', empty: 'EMPTY' }
  const unsupportedClaude = { targetId: 't-claude', kind: 'claude', location: 'local', connectionState: 'connected', taskState: 'unsupported', unsupportedReason: 'Claude attach unsupported' }
  const unsupportedNoReason = { targetId: 't-claude-2', kind: 'claude', location: 'local', connectionState: 'connected', taskState: 'unsupported' }
  const readyCodex = { targetId: 't-codex', kind: 'codex', location: 'local', connectionState: 'connected', taskState: 'idle' }
  const mixedList = [unsupportedClaude, unsupportedNoReason, readyCodex]

  assert.equal(resolveTargetGuide(unsupportedClaude, mixedList, 'ready', labels), 'Claude attach unsupported')
  assert.equal(resolveTargetGuide(unsupportedNoReason, mixedList, 'ready', labels), 'UNSUPPORTED')
  assert.equal(resolveTargetGuide(readyCodex, mixedList, 'ready', labels), 'READY')
  assert.equal(resolveTargetGuide(readyCodex, mixedList, 'disabled', labels), 'DISABLED')
  assert.equal(resolveTargetGuide(null, [], 'ready', labels), 'EMPTY')

  assert.doesNotMatch(sessionList, /~\/Projects\/nexus-app|接口诊断报告\.md|cache-policy\.ts/)
  assert.doesNotMatch(telemetrySource, /messagesBySessionId/)
})

test('local and remote terminal section switches fold the shared region without changing all or workspace tabs or running business actions', () => {
  const localToggle = extractFunctionSource(sessionList, 'toggleLocalTerminalSection')
  const remoteToggle = extractFunctionSource(sessionList, 'toggleRemoteTerminalSection')
  assert.doesNotMatch(`${localToggle}\n${remoteToggle}`, /sectionView|activeTab|terminalGuide|openTerminalGroup|openLocalSession|selectTarget|openMainTarget|refresh|revoke|authorize|launch|emit/)
  assert.doesNotMatch(sessionList, /openTerminalGroup|chooseLocalSession|chooseTerminalTarget/)
  assert.equal((sessionList.match(/localTerminalExpanded\s*=\s*ref\(/g) || []).length, 1)
  assert.equal((sessionList.match(/remoteTerminalExpanded\s*=\s*ref\(/g) || []).length, 1)
  assert.match(sessionList, /v-show="sectionView === 'all' \|\| sectionView === 'splice'"[^>]*data-module="splice"/)
  for (const kind of ['Local', 'Remote']) {
    const state = `${kind.toLowerCase()}TerminalExpanded`
    assert.match(sessionList, new RegExp(`:aria-checked="String\\(${state}\\)"`))
    assert.match(sessionList, new RegExp(`<template v-if="${state}">`))
    assert.equal((sessionList.match(new RegExp(`@click="toggle${kind}TerminalSection"`, 'g')) || []).length, 1)
    const group = kind.toLowerCase()
    const start = sessionList.indexOf(`data-terminal-group="${group}"`)
    const block = sessionList.slice(start, sessionList.indexOf('</article>', start))
    const details = block.indexOf(`<template v-if="${state}">`)
    assert.match(block.slice(0, details), /class="wb-splice-foot"/)
    assert.doesNotMatch(block.slice(details), /class="wb-splice-foot"/)
    const summary = block.indexOf(group === 'local' ? '{{ localTerminalStatusText }}' : '{{ remoteStatusText }}')
    assert.ok(summary >= 0 && summary < details)
    assert.match(block, new RegExp(`:aria-label="t\\('toggle${kind}Terminals'\\)"`))
    assert.match(block, new RegExp(`:title="t\\('toggle${kind}Terminals'\\)"`))
  }
  assert.doesNotMatch(sessionList, /enableLocalObserve|enableRemoteTerminal/)
  assert.equal((sessionList.match(/toggleLocalTerminals:/g) || []).length, 2)
  assert.equal((sessionList.match(/toggleRemoteTerminals:/g) || []).length, 2)
  const createToggles = new Function('localTerminalExpanded', 'remoteTerminalExpanded', 'sectionView',
    `${localToggle}\n${remoteToggle}\nreturn [toggleLocalTerminalSection, toggleRemoteTerminalSection]`)
  for (const tab of ['all', 'splice']) {
    const local = { value: false }, remote = { value: false }, sectionView = { value: tab }
    const [toggleLocal, toggleRemote] = createToggles(local, remote, sectionView)
    toggleLocal(); assert.equal(local.value, true); assert.equal(remote.value, false); assert.equal(sectionView.value, tab)
    toggleLocal(); assert.equal(local.value, false); assert.equal(sectionView.value, tab)
    toggleRemote(); assert.equal(remote.value, true); assert.equal(local.value, false); assert.equal(sectionView.value, tab)
    toggleRemote(); assert.equal(remote.value, false); assert.equal(sectionView.value, tab)
    toggleLocal(); toggleRemote()
    sectionView.value = tab === 'all' ? 'splice' : 'all'
    assert.equal(local.value, true); assert.equal(remote.value, true)
    toggleLocal(); toggleRemote()
    assert.equal(local.value, false); assert.equal(remote.value, false)
    assert.equal(sectionView.value, tab === 'all' ? 'splice' : 'all')
  }
  assert.match(sessionList, /@click="openLocalSession\(session\)"/)
  assert.match(sessionList, /@click="onSelectTerminalTarget\(target, 'local'\)"/)
  assert.match(sessionList, /@click="onSelectTerminalTarget\(target, 'remote'\)"/)
  const workspaceToggle = extractFunctionSource(sessionList, 'toggleWorkspaceSection')
  assert.match(workspaceToggle, /workspaceExpanded\.value = !workspaceExpanded\.value/)
  assert.match(workspaceToggle, /if \(workspaceExpanded\.value\) ensureWorkspaceLoaded\(\)/)
})

test('explicit monitor and terminal dock entries expand the intended details without overriding off state on ordinary tab changes', async () => {
  const monitor = 'async ' + extractFunctionSource(sessionList, 'onCheckMonitor')
  const dock = 'async ' + extractFunctionSource(sessionList, 'onOpenTerminalDock')
  const createEntries = new Function('localTerminalExpanded', 'remoteTerminalExpanded', 'sectionView', 'terminalGuide', 'terminalStore',
    `${monitor}\n${dock}\nreturn [onCheckMonitor, onOpenTerminalDock]`)
  for (const tab of ['all', 'splice']) {
    const local = { value: false }, remote = { value: false }, sectionView = { value: tab }, guide = { value: '' }
    let refreshes = 0
    const store = { localTargets: [], remoteTargets: [], refresh: async () => { refreshes++ } }
    const [checkMonitor, openDock] = createEntries(local, remote, sectionView, guide, store)
    await checkMonitor()
    assert.equal(local.value, true); assert.equal(remote.value, false); assert.equal(sectionView.value, tab)
    local.value = false; sectionView.value = tab; store.remoteTargets = [{ targetId: 'remote-target' }]
    await openDock()
    assert.equal(remote.value, true); assert.equal(local.value, false); assert.equal(guide.value, 'remote'); assert.equal(sectionView.value, 'splice')
    remote.value = false; store.localTargets = [{ targetId: 'local-target' }]
    await openDock()
    assert.equal(local.value, true); assert.equal(remote.value, false); assert.equal(guide.value, 'local')
    assert.equal(refreshes, 3)
  }
  assert.match(sessionList, /selectedLocalProduct = group\.kind; localTerminalExpanded = true/)
  const tabWatch = sessionList.slice(sessionList.indexOf('watch(sectionView'), sessionList.indexOf('function toggleWorkspaceSection'))
  assert.doesNotMatch(tabWatch, /localTerminalExpanded|remoteTerminalExpanded/)
})

test('shell geometry matches 48/176/320 for AI workbench while protecting 44/180/256 and wb-brand-divider for other 4 pages and applying Main light/dark canvas tokens', () => {
  assert.match(workbenchCss, /--wb-canvas:\s*#ffffff;/)
  assert.match(workbenchCss, /--wb-rail:\s*#f6f6f8;/)
  assert.match(workbenchCss, /--wb-header-bg:\s*#f6f6f8;/)
  assert.match(workbenchCss, /--wb-surface-raised:\s*#f4f4f6;/)
  assert.match(workbenchCss, /--wb-canvas:\s*#1e1e20;/)
  assert.match(workbenchCss, /--wb-rail:\s*#161618;/)
  assert.match(workbenchCss, /--wb-header-bg:\s*#161618;/)
  assert.match(workbenchCss, /--wb-surface:\s*#262629;/)
  assert.doesNotMatch(workbenchCss, /#faf8ff|#0d0d11/)

  assert.match(workbenchCss, /--wb-app-height:\s*44px;/)
  assert.match(workbenchCss, /--wb-fused-app-height:\s*48px;/)
  assert.match(workbenchCss, /--wb-nav-width:\s*180px;/)
  assert.match(workbenchCss, /--wb-fused-nav-width:\s*176px;/)
  assert.match(workbenchCss, /--wb-list-width:\s*256px;/)
  assert.match(workbenchCss, /--wb-fused-list-width:\s*320px;/)
  assert.match(workbenchCss, /\.main-layout\.workbench-layout\.workbench-theme:not\(\.module-shell\)\s*\{\s*--wb-app-height:\s*var\(--wb-fused-app-height\);\s*--wb-nav-width:\s*var\(--wb-fused-nav-width\);\s*\}/s)
  assert.match(topBar, /v-if="activeView !== 'ai'" class="wb-brand-divider"/)
  assert.match(workbenchCss, /\.workbench-layout \.workbench-app-bar \.wb-brand-divider\s*\{\s*width:\s*1px;/s)
  assert.match(workbenchCss, /\.workbench-layout:not\(\.module-shell\) \.workbench-app-bar \.wb-brand-divider\s*\{\s*display:\s*none;\s*\}/s)
})

test('workbench chrome uses neutral tonal separation without borders/shadows, keeps 44px touch accessibility and zero-line scope overlays, preserves real dark starlight without dead horizon-glow-arc claims, and keeps local JPEG bytes', () => {
  assert.doesNotMatch(topBar, /border-b border-outline-variant/)
  assert.doesNotMatch(navRail, /border-r border-outline-variant/)
  assert.match(leftPanel, /\.blade-shell\.wb-blade\s*\{\s*border-right:\s*0;\s*box-shadow:\s*none;\s*\}/s)

  assert.match(workbenchCss, /\[data-theme="light"\] \.agent-chat-view\.workbench-theme \.wb-composer \.prompt-box\.wb-prompt-card\s*\{[^}]*border:\s*0;[^}]*background:\s*var\(--wb-surface-raised\);[^}]*box-shadow:\s*none;/s)
  assert.match(workbenchCss, /\[data-theme="light"\] \.agent-chat-view\.workbench-theme \.wb-composer \.prompt-box\.wb-prompt-card:focus-within\s*\{[^}]*background:\s*#e7e7ec;[^}]*box-shadow:\s*none;/s)
  assert.match(workbenchCss, /\.el-dialog\.wb-overlay,[\s\S]*?\.scope-panel\.wb-overlay\s*\{[^}]*background:\s*var\(--wb-surface-raised\);[^}]*border:\s*0;[^}]*box-shadow:\s*none;/s)
  assert.match(workbenchCss, /\.scope-panel\.wb-overlay \.scope-part \+ \.scope-part/)
  assert.match(workbenchCss, /\.scope-panel\.wb-overlay \.scope-chip\.on\s*\{[^}]*box-shadow:\s*none;/s)
  assert.match(workbenchCss, /\(any-pointer:\s*coarse\)/)
  assert.match(homeWelcome, /:global\(\[data-theme="light"\]\) \.home-welcome\s*\{[^}]*--home-surface:\s*var\(--nx-surface-deep,\s*#f4f4f6\);[^}]*--home-surface-focus:\s*var\(--nx-surface-hover,\s*#eceef2\);/s)
  assert.match(homeWelcome, /\.welcome-composer\s*\{[^}]*border:\s*0;[^}]*background:\s*var\(--home-surface\);[^}]*box-shadow:\s*none;/s)
  assert.match(homeWelcome, /\.welcome-composer:hover,\s*\.welcome-composer:focus-within\s*\{\s*background:\s*var\(--home-surface-focus\);/s)
  assert.match(homeWelcome, /\.suggestion-pill\.el-button\s*\{[^}]*border:\s*0;[^}]*box-shadow:\s*none;/s)

  assert.match(composer, /v-if="starsVisible" class="wb-dock-stars"/)
  assert.match(composer, /class="wb-stars-toggle"/)
  assert.doesNotMatch(composer, /class="horizon-glow-arc"/)
  assert.doesNotMatch(workbenchCss, /horizon-glow-arc/)
  assert.match(workbenchCss, /\.wb-composer \.wb-dock-stars/)
  assert.match(workbenchCss, /rgba\(236, 72, 153, 0\.22\)/)
  assert.match(workbenchCss, /rgba\(168, 85, 247, 0\.12\)/)

  for (const file of [sessionList, workbenchCss, homeWelcome]) {
    assert.doesNotMatch(file, /cdn\.tailwindcss\.com|fonts\.googleapis\.com|lh3\.googleusercontent\.com|Math\.random/)
  }
  const jpg = readFileSync(new URL('../../assets/home-welcome-avatar.jpg', import.meta.url))
  assert.equal(createHash('sha256').update(jpg).digest('hex'), 'c008bdcfc0311a57a3cddad18d4070b8d4252588c263e329a2db1f48210a5a04')
})

// Regression source only: evaluate the actual display expressions and visible slot binding.
// This does not replace sessionNavigation's full-DOM assertion or claim a render/CPU PASS.
test('current knowledge selection is explicit in the always-visible workspace summary, with or without a session or expanded details', () => {
  const start = sessionList.indexOf('<!-- Block 1: 会话工作区 -->')
  const end = sessionList.indexOf('<!-- Block 2: 本机外部终端')
  assert.ok(start >= 0 && end > start)
  const workspaceBlock = sessionList.slice(start, end)
  const summary = workspaceBlock.match(/<span class="wb-splice-stat"[^>]*>([\s\S]*?)<\/span>/)
  assert.ok(summary, 'the existing workspace summary text slot is retained')
  assert.match(summary[1], /t\('workspaceSummary'/)
  assert.match(summary[1], /workspaceKbSelectionText/)
  assert.match(summary[0], /:title="workspaceKbSelectionText \|\| undefined"/)
  assert.doesNotMatch(summary[0], /selectedRun|activeMessage|fallbackRunView|telemetrySub/)
  assert.ok(workspaceBlock.indexOf(summary[0]) < workspaceBlock.indexOf('v-if="workspaceExpanded"'), 'selection is outside hidden details')
  assert.match(sessionList.slice(sessionList.indexOf('data-module="splice"') - 120, start), /sectionView === 'all' \|\| sectionView === 'splice'/)

  const computedExpression = name => {
    const prefix = `const ${name} = computed(() => `
    const line = sessionList.split('\n').find(item => item.startsWith(prefix))
    assert.ok(line?.endsWith(')'), `${name} has a pure display expression`)
    return line.slice(prefix.length, -1)
  }
  const labelExpression = computedExpression('workspaceKbLabel')
  const textExpression = computedExpression('workspaceKbSelectionText')
  assert.doesNotMatch(`${labelExpression}\n${textExpression}`, /agentStore|sessionId|workspaceExpanded|selectedRun|send|retry|resume/)
  const labelFor = new Function('knowledgeStore', 'agentStore', 'workspaceExpanded', `return (${labelExpression})`)
  const textFor = new Function('workspaceKbLabel', 't', 'agentStore', 'workspaceExpanded', `return (${textExpression})`)
  const formats = [...sessionList.matchAll(/currentKnowledgeSelection: '([^']+)'/g)].map(match => match[1])
  assert.deepEqual(formats, ['Current knowledge base selection: {name}', '当前知识库选择：{name}'])
  for (const sessionId of [null, 'session_with_context']) for (const expanded of [false, true]) {
    const agent = { sessionId }, details = { value: expanded }
    const knowledge = { activeKb: { kbId: 'kb1', name: 'Support docs' }, activeKbId: 'kb1' }
    const label = labelFor(knowledge, agent, details)
    assert.equal(label, 'Support docs')
    for (const format of formats) {
      const translate = (key, values) => { assert.equal(key, 'currentKnowledgeSelection'); return format.replace('{name}', values.name) }
      assert.equal(textFor({ value: label }, translate, agent, details), format.replace('{name}', 'Support docs'))
      const empty = labelFor({ activeKb: null, activeKbId: null }, agent, details)
      assert.equal(textFor({ value: empty }, translate, agent, details), '')
    }
  }
})

test('changing current knowledge selection never supplies a missing historical run KB or changes its recorded KB label', () => {
  const kbBlock = sessionList.slice(sessionList.indexOf('const selectedRunKbLabel = computed'), sessionList.indexOf('const workspaceKbLabel = computed'))
  assert.doesNotMatch(stripJsComments(kbBlock), /knowledgeStore\.activeKb/)
  const body = kbBlock.match(/computed\(\(\) => \{([\s\S]*)\}\)/)?.[1]
  assert.ok(body, 'the original run-only label resolver remains available')
  const readRunLabel = new Function('selectedRun', 'fallbackRunView', 'activeMessage', 'knowledgeStore', 'kbSources', `return (() => {${body}})()`)
  const knowledge = { kbs: [{ kbId: 'used-kb', name: 'Recorded handbook' }, { kbId: 'kb1', name: 'Support docs' }],
    activeKb: { kbId: 'kb1', name: 'Support docs' }, activeKbId: 'kb1' }
  const currentMessage = { value: {} }, noFallback = { value: null }
  const unknownSources = { value: [{ id: 'K1', kind: 'knowledge', title: 'Release notes' }] }
  const recorded = { value: { linkedKbId: 'used-kb' } }, unknown = { value: { linkedKbId: null } }
  for (const selected of [{ kbId: 'kb1', name: 'Support docs' }, { kbId: 'next-kb', name: 'Different current choice' }]) {
    knowledge.activeKb = selected; knowledge.activeKbId = selected.kbId
    assert.equal(readRunLabel(recorded, noFallback, currentMessage, knowledge, { value: [] }), 'Recorded handbook')
    assert.equal(readRunLabel(unknown, noFallback, currentMessage, knowledge, unknownSources), '', 'no run/KB identity means no invented historical label')
    assert.equal(readRunLabel(unknown, noFallback, currentMessage, knowledge, { value: [{ id: 'K2', kind: 'knowledge', kbId: 'used-kb' }] }), 'Recorded handbook')
    assert.equal(readRunLabel({ value: null }, { value: {} }, { value: { linkedKbId: 'used-kb' } }, knowledge, { value: [] }), 'Recorded handbook')
  }
})
