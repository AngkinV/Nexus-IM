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

  // Read-only run history selection: strip comments and verify actual executable body
  // never mutates sessionId, composer state, or triggers send/retry/resume/navigation.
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

test('sessions view preserves Main AI 32px blob avatar, 28px single-line folder rows, 4px root-to-child gap, zero idle action width, and HTML search/tab tokens', () => {
  assert.match(sessionList, /id="nxSbActiveGrad"/)
  assert.match(sessionList, /#f472b6/)
  assert.match(sessionList, /#d946ef/)
  assert.match(sessionList, /#9333ea/)
  assert.match(sessionList, /class="wb-folder-icon"/)
  assert.match(sessionList, /v-if="showRootRow"/)
  assert.match(sessionList, /const listSessions = computed\(\(\) => \{\s*const activeId = agentStore\.activeSession \? agentStore\.sessionId : null\s*return activeId \? matchedSessions\.value\.filter\(s => s\.sessionId !== activeId\) : matchedSessions\.value/s)
  assert.match(sessionList, /const effectiveTreeExpanded = computed\(\(\) => hasSearchQuery\.value \? true : treeExpanded\.value\)/)
  assert.match(sessionList, /if \(hasSearchQuery\.value\) return matchedSessions\.value\.length === 0/)

  // Child rows stay single-line (28px) with accessible tooltip/sr-only preview & @click.stop actions.
  const childListTpl = sessionList.slice(
    sessionList.indexOf('class="wb-tree-children"'),
    sessionList.indexOf('v-if="showSessionEmptyState"')
  )
  assert.doesNotMatch(childListTpl, /wb-row-preview/)
  assert.match(childListTpl, /:title="childSessionTooltip\(s\)"/)
  assert.match(childListTpl, /class="wb-sr-only"/)
  assert.match(childListTpl, /@click\.stop="onRename\(s\)"/)
  assert.match(childListTpl, /@click\.stop="onDelete\(s\)"/)

  // Search / kbd / 4-tab filter tokens match reference HTML (14/20, 12/16, 12/16, gap/padding 4px).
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
  // Root->first child total spacing = 0 (outer gap) + 4px (pt-1) = 4px; inner child gap = 4px.
  assert.match(treeBlock, /\.wb-agent-tree\s*\{[^}]*gap:\s*0;[^}]*border:\s*0;[^}]*box-shadow:\s*none;/s)
  assert.match(treeBlock, /\.wb-blob-avatar\s*\{[^}]*width:\s*32px;[^}]*height:\s*32px;/s)
  assert.match(treeBlock, /\.wb-tree-root\s*\{[^}]*position:\s*relative;[^}]*border-radius:\s*12px;/s)
  assert.match(treeBlock, /\.wb-tree-root-select\s*\{[^}]*padding:\s*8px 12px;/s)
  assert.match(treeBlock, /\.wb-tree-root-copy \.wb-session-title strong\s*\{[^}]*font-size:\s*13px;[^}]*line-height:\s*18px;[^}]*font-weight:\s*500;/s)
  assert.match(treeBlock, /\.wb-tree-children\s*\{[^}]*margin:\s*0 0 0 16px;[^}]*padding:\s*4px 0 0 12px;[^}]*border:\s*0;[^}]*gap:\s*4px;/s)
  assert.match(treeBlock, /\.wb-session-select\s*\{[^}]*padding:\s*4px 0;/s)
  assert.match(treeBlock, /\.wb-tree-children \.wb-session-title strong\s*\{[^}]*font-size:\s*14px;[^}]*line-height:\s*20px;[^}]*font-weight:\s*400;/s)
  // Hidden actions occupy 0px width via absolute positioning and remain keyboard-accessible on :focus-within.
  assert.match(treeBlock, /\.wb-session-row-actions\s*\{[^}]*position:\s*absolute;[^}]*opacity:\s*0;[^}]*pointer-events:\s*none;/s)
  assert.match(treeBlock, /\.wb-tree-children li:focus-within \.wb-session-row-actions\s*\{[^}]*opacity:\s*1;[^}]*pointer-events:\s*auto;/s)
  assert.doesNotMatch(treeBlock, /border-left\s*:\s*1px|::before|::after|\.wb-row-preview/)
})

test('workspace view uses real task progress, single truthful workspaceExpanded state (collapsible in splice tab), and per-selected-target terminal guide without cross-target pollution', () => {
  assert.match(sessionList, /const taskProgressPct = computed\(\(\) => loadedTasks\.value\.length > 0 \? Math\.round\(\(completedTasks\.value \/ loadedTasks\.value\.length\) \* 100\) : 0\)/)
  assert.match(sessionList, /data-terminal-group="local"/)
  assert.match(sessionList, /data-terminal-group="remote"/)
  assert.match(sessionList, /v-for="target in terminalStore\.localTargets"/)
  assert.match(sessionList, /v-for="target in terminalStore\.remoteTargets"/)
  assert.match(sessionList, /data-workspace-context/)
  assert.match(sessionList, /processSamples:\s*null/)

  // Entering splice tab defaults workspaceExpanded=true via watch, while switch/ARIA/panel all bind strictly to workspaceExpanded.
  const spliceBlockTpl = sessionList.slice(
    sessionList.indexOf('<!-- Block 1: 会话工作区'),
    sessionList.indexOf('<!-- Block 2: 本机外部终端')
  )
  assert.match(spliceBlockTpl, /:aria-checked="String\(workspaceExpanded\)"/)
  assert.match(spliceBlockTpl, /:aria-expanded="String\(workspaceExpanded\)"/)
  assert.match(spliceBlockTpl, /<div v-if="workspaceExpanded" class="wb-local-view"/)
  assert.doesNotMatch(spliceBlockTpl, /workspaceExpanded \|\| sectionView === 'splice'/)
  assert.match(sessionList, /watch\(sectionView,\s*next => \{\s*if \(next === 'splice'\)/s)

  // Mixed localTargets [unsupported Claude, ready Codex]: guide text follows selected target strictly.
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

  // Other 4 pages (.module-shell) stay on 44/180/256 and keep their wb-brand-divider; AI workbench hides it.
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

test('workbench chrome uses neutral tonal separation without borders/shadows, preserves real dark starlight without dead horizon-glow-arc claims, and keeps local JPEG bytes', () => {
  assert.doesNotMatch(topBar, /border-b border-outline-variant/)
  assert.doesNotMatch(navRail, /border-r border-outline-variant/)
  assert.match(leftPanel, /\.blade-shell\.wb-blade\s*\{\s*border-right:\s*0;\s*box-shadow:\s*none;\s*\}/s)

  // Light-mode surfaces (composer card, overlays, HomeWelcome) separate from white canvas via neutral raised/inset fills (zero border/shadow).
  assert.match(workbenchCss, /\[data-theme="light"\] \.agent-chat-view\.workbench-theme \.wb-composer \.prompt-box\.wb-prompt-card\s*\{[^}]*border:\s*0;[^}]*background:\s*var\(--wb-surface-raised\);[^}]*box-shadow:\s*none;/s)
  assert.match(workbenchCss, /\[data-theme="light"\] \.agent-chat-view\.workbench-theme \.wb-composer \.prompt-box\.wb-prompt-card:focus-within\s*\{[^}]*background:\s*#e7e7ec;[^}]*box-shadow:\s*none;/s)
  assert.match(workbenchCss, /\.el-dialog\.wb-overlay,[\s\S]*?\.scope-panel\.wb-overlay\s*\{[^}]*background:\s*var\(--wb-surface-raised\);[^}]*border:\s*0;[^}]*box-shadow:\s*none;/s)
  assert.match(homeWelcome, /:global\(\[data-theme="light"\]\) \.home-welcome\s*\{[^}]*--home-surface:\s*var\(--nx-surface-deep,\s*#f4f4f6\);[^}]*--home-surface-focus:\s*var\(--nx-surface-hover,\s*#eceef2\);/s)
  assert.match(homeWelcome, /\.welcome-composer\s*\{[^}]*border:\s*0;[^}]*background:\s*var\(--home-surface\);[^}]*box-shadow:\s*none;/s)
  assert.match(homeWelcome, /\.welcome-composer:hover,\s*\.welcome-composer:focus-within\s*\{\s*background:\s*var\(--home-surface-focus\);/s)
  assert.match(homeWelcome, /\.suggestion-pill\.el-button\s*\{[^}]*border:\s*0;[^}]*box-shadow:\s*none;/s)

  // Real dark-mode purple starlight (.wb-dock-stars + .wb-stars-toggle) is preserved; no false horizon-glow-arc DOM or dead CSS.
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
