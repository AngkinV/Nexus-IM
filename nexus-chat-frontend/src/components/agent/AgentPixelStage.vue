<template>
  <div
    ref="host"
    class="pixel-stage"
    :class="{ playing, board, lane, map: !flat, settled, 'has-hover': !!hoveredKey }"
    role="group"
    :aria-label="t('stage')"
    @mouseleave="clearHover"
  >
    <p v-if="!scene.cells.length" class="stage-empty">{{ t('emptyNodes') }}</p>
    <div v-else class="room" :style="layout ? { height: layout.height + 'px' } : null">
      <svg v-if="layout" class="roads" :width="layout.width" :height="layout.height" aria-hidden="true" focusable="false" shape-rendering="crispEdges">
        <g
          v-for="road in layout.roads"
          :key="road.key"
          class="road"
          :class="{ live: road.live, back: road.back, focused: isRoadFocused(road) }"
          :style="road.color ? { '--px-main': road.color.main } : null"
        >
          <path class="bed" :d="road.d" />
          <path class="dash" :d="road.d" />
        </g>
      </svg>

      <ol class="sites">
        <li
          v-for="cell in scene.cells"
          :key="cell.key"
          class="cell"
          :class="[cell.type, 'is-' + (cell.stance || 'done'), reaction(cell), { selected: cell.nodeId === selectedId, hovered: hoveredKey === cell.key }]"
          :style="place(cell)"
        >
          <component
            :is="flat ? 'div' : ElButton"
            class="cell-btn"
            v-bind="shell(cell)"
            :data-agent-id="cell.agentId || undefined"
            @click="pick(cell)"
            @mouseenter="enterCell(cell, $event)"
            @mousemove="aimCell(cell, $event)"
            @mouseleave="leaveCell(cell)"
            @focus="hoveredKey = cell.key"
            @blur="leaveCell(cell)"
          >
            <span class="cell-body">
              <span class="art">
                <template v-if="cell.type === 'actor'">
                  <span class="plot" aria-hidden="true"></span>
                  <span v-if="flat" class="seat"><span :key="marks[cell.key]?.n || 0" class="react">
                    <span v-if="board && cell.stance === 'working'" class="bubble dots" aria-hidden="true"><i></i><i></i><i></i></span>
                    <span v-else-if="board && MARK[cell.stance]" class="bubble mark" aria-hidden="true">{{ MARK[cell.stance] }}</span>
                    <AgentPixelSprite :agent-id="cell.agentId" :node-id="cell.nodeId" :state="cell.state" />
                  </span></span>
                  <span class="monitor" aria-hidden="true"><i></i></span>
                  <span class="desk" aria-hidden="true">
                    <span class="keyboard" aria-hidden="true"></span>
                    <i v-for="paper in cell.handoffs" :key="paper.agentId" class="paper" :style="{ background: paper.color.main }"></i>
                  </span>
                </template>
                <template v-else-if="cell.type === 'prop'">
                  <span class="plot" aria-hidden="true"></span>
                  <span v-if="cell.reused || MARK[cell.stance]" class="badge" aria-hidden="true">{{ cell.reused ? '↻' : MARK[cell.stance] }}</span>
                  <svg class="prop-icon" viewBox="0 0 16 16" width="32" height="32" aria-hidden="true" focusable="false" shape-rendering="crispEdges"><path class="prop-body" fill-rule="evenodd" :d="PROP_ICONS[cell.icon]" /><path class="led" d="M12 13h2v2h-2z" /></svg>
                </template>
                <span v-else class="fold">+{{ cell.count }}</span>
              </span>
              <span class="tag">
                <template v-if="cell.type === 'more'"><span class="sub">{{ t('more', { n: cell.count }) }}</span></template>
                <template v-else>
                  <span class="name">{{ cell.label || (te('kind.' + cell.kind) ? t('kind.' + cell.kind) : cell.kind) }}</span>
                  <span v-if="board && cell.type === 'actor'" class="sub">{{ cell.title || (te('kind.' + cell.kind) ? t('kind.' + cell.kind) : cell.kind) }}</span>
                  <span class="sub state">{{ cell.at ? t('waitingOn', { step: stepName(cell.at) }) : t(cell.reused ? 'reused' : 'state.' + cell.state) }}<template v-if="cell.calls > 1"> ×{{ cell.calls }}</template></span>
                  <span v-if="board" class="sub">{{ t('elapsed') }} {{ cell.ms == null ? t('unreported') : duration(cell.ms) }}</span>
                </template>
              </span>
            </span>
          </component>
        </li>
      </ol>

      <template v-if="layout">
        <span
          v-for="cell in figures"
          :key="cell.key + '#' + (walks[cell.key]?.n || 0)"
          :ref="el => keep(cell.key, el)"
          class="walker"
          :class="['is-' + cell.stance, walks[cell.key]?.gait, reaction(cell), { selected: cell.nodeId === selectedId, hovered: hoveredKey === cell.key }]"
          :style="pace(cell)"
          :data-walker="cell.agentId"
          aria-hidden="true"
          @click="pick(cell)"
          @mouseenter="enterCell(cell, $event)"
          @mousemove="aimCell(cell, $event)"
          @mouseleave="leaveCell(cell)"
          @animationend="arrived(cell.key, $event)"
        >
          <span :key="marks[cell.key]?.n || 0" class="react">
            <span v-if="cell.stance === 'working'" class="bubble dots"><i></i><i></i><i></i></span>
            <span v-else-if="MARK[cell.stance]" class="bubble mark">{{ MARK[cell.stance] }}</span>
            <span v-if="STARTLED.has(marks[cell.key]?.kind)" class="bubble flash">!</span>
            <i v-if="cell.stance === 'limited'" class="sweat"></i>
            <AgentPixelSprite :agent-id="cell.agentId" :node-id="cell.nodeId" :state="cell.state" />
          </span>
        </span>
      </template>
    </div>

    <div v-if="!flat && scene.lines.length" class="dialog" :title="t('reasoningNote')">
      <p v-for="line in scene.lines" :key="line.agentId" class="dialog-line" :style="{ '--px-main': line.color.main }"><b>{{ line.label }}</b><span class="said"><span>{{ line.text }}</span></span></p>
    </div>
    <p v-if="!flat && scene.earlier" class="stage-note">{{ t('earlierAttempts', { n: scene.earlier }) }}</p>
  </div>
</template>

<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { ElButton } from 'element-plus'
import { useI18n } from 'vue-i18n'
import AgentPixelSprite from './AgentPixelSprite.vue'
import { buildPixelScene, layoutMap, MAP, pathData, pathLength, pointAt, PROP_ICONS, routeBetween, SPEED } from './pixelScene.js'
import { processMessages } from './processMessages.js'

// Preserves the original run-driven pixel workroom logic: every figure, prop and
// road comes strictly from reported nodes & dependencies. Adds synchronized hover/road
// highlighting, pointer-responsive eye gaze, and adaptive dark/light theme surfaces.
const props = defineProps({ view: { type: Object, required: true }, selectedId: { type: String, default: null }, board: Boolean, lane: Boolean, max: { type: Number, default: null } })
const emit = defineEmits(['focus-node'])
const { t, te } = useI18n({ useScope: 'local', messages: processMessages })
const flat = computed(() => props.board || props.lane)
const scene = computed(() => buildPixelScene(props.view, { max: props.max ?? (flat.value ? 24 : 12) }))
const host = ref(null), inView = ref(false), pageVisible = ref(true), width = ref(0), settled = ref(false)
const playing = computed(() => scene.value.working && inView.value && pageVisible.value)
const layout = computed(() => flat.value ? null : layoutMap(scene.value, width.value || 320))
const figures = computed(() => layout.value ? scene.value.cells.filter(cell => cell.type === 'actor') : [])

// Interactive hover & pointer-tracking gaze (pure DOM interaction, zero fabricated state).
const hoveredKey = ref(null)
const lookMap = ref({})
function enterCell(cell, event) {
  if (flat.value) return
  hoveredKey.value = cell.key
  aimCell(cell, event)
}
function aimCell(cell, event) {
  if (flat.value || !event?.currentTarget) return
  const rect = event.currentTarget.getBoundingClientRect()
  if (!rect.width) return
  const ratio = (event.clientX - rect.left) / rect.width
  const dir = ratio < 0.36 ? -1 : ratio > 0.64 ? 1 : 0
  if (lookMap.value[cell.key] !== dir) lookMap.value = { ...lookMap.value, [cell.key]: dir }
}
function leaveCell(cell) {
  if (hoveredKey.value === cell.key) hoveredKey.value = null
  if (lookMap.value[cell.key]) {
    const next = { ...lookMap.value }
    delete next[cell.key]
    lookMap.value = next
  }
}
function clearHover() {
  hoveredKey.value = null
  lookMap.value = {}
}
function isRoadFocused(road) {
  if (!hoveredKey.value) return false
  return road.from === hoveredKey.value || road.to === hoveredKey.value
}

const MARK = { done: '✓', failed: '!', limited: '', stopped: '‖', unknown: '?', waiting: '…', away: '…', idle: '', skipped: '–', working: '' }
const STARTLED = new Set(['gift', 'oops'])

const duration = ms => ms < 1000 ? Math.round(ms) + ' ms' : (ms / 1000).toFixed(1) + ' s'
const stepName = step => step.label || (te('kind.' + step.kind) ? t('kind.' + step.kind) : step.kind) || t('unreported')
function place(cell) {
  const style = cell.color ? { '--px-main': cell.color.main, '--px-dark': cell.color.dark } : {}
  if (lookMap.value[cell.key]) style['--px-look'] = lookMap.value[cell.key]
  const spot = layout.value?.spots[cell.key]
  if (spot) Object.assign(style, { left: spot.x - MAP.site / 2 + 'px', top: spot.y - MAP.art + 'px' })
  return style
}
function describe(cell) {
  if (cell.type === 'more') return t('more', { n: cell.count })
  const name = cell.label || (te('kind.' + cell.kind) ? t('kind.' + cell.kind) : cell.kind) || t('unreported')
  const parts = [name, t('state.' + cell.state)]
  if (cell.reused) parts.push(t('reused'))
  if (cell.at) parts.push(t('waitingOn', { step: stepName(cell.at) }))
  if (cell.handoffs?.length) parts.push(t('handoff', { from: cell.handoffs.map(paper => paper.agentId).join(' / ') }))
  if (props.board) parts.push(t('duration') + ': ' + (cell.ms == null ? t('unreported') : duration(cell.ms)))
  return parts.join(' · ')
}
const shell = cell => flat.value ? { 'data-board-node': cell.nodeId, title: describe(cell) }
  : { 'data-stage-node': cell.nodeId, 'aria-pressed': cell.nodeId === props.selectedId, 'aria-label': describe(cell), title: describe(cell) }
function pick(cell) { if (!flat.value) emit('focus-node', cell.nodeId) }

// --- Walking ------------------------------------------------------------------------------
const walks = ref({})
const bodies = new Map()
const keep = (key, el) => { if (el) bodies.set(key, el); else bodies.delete(key) }
const still = () => typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches
const headings = computed(() => Object.fromEntries(Object.entries(layout.value?.plans || {}).map(([key, plan]) => [key, plan.mode + ':' + plan.points.join(';')])))
const lags = computed(() => { const seen = {}; return Object.fromEntries(figures.value.map(cell => { const first = cell.stance === 'working' ? cell.inputs?.[0] : null; if (!first) return [cell.key, 0]; seen[first] = (seen[first] ?? -1) + 1; return [cell.key, seen[first]] })) })
function walk(plan, from, n) {
  const start = plan.points[0]
  const lead = from && Math.abs(from[0] - start[0]) + Math.abs(from[1] - start[1]) > 2 ? routeBetween(from, start, layout.value.sideways) : [start]
  const points = [...lead, ...plan.points.slice(1)], total = pathLength(points), approach = pathLength(lead)
  const loop = plan.mode === 'loop'
  const turn = loop && total ? approach / total : 1
  return {
    n, loop, mode: plan.mode, points, round: plan.points, d: pathData(points), turn,
    rest: loop ? (approach + plan.rest * pathLength(plan.points)) / (total || 1) : 1,
    leadMs: Math.round((loop ? approach : total) / SPEED * 1000), loopMs: Math.round(pathLength(plan.points) / SPEED * 1000 / 0.72),
    gait: loop ? 'loop' : from && total > 2 ? 'go' : null
  }
}
watch(headings, (now, before = {}) => {
  const seen = inView.value && pageVisible.value && !still(), next = {}
  for (const key of Object.keys(now)) {
    const old = walks.value[key], plan = layout.value.plans[key]
    if (old && before[key] === now[key]) { next[key] = old; continue }
    if (old && old.mode === 'home' && plan.mode === 'home') { next[key] = walk(plan, null, old.n); continue }
    let from = null
    if (old && seen) {
      const share = parseFloat(bodies.has(key) ? getComputedStyle(bodies.get(key)).offsetDistance : '') / 100
      from = pointAt(old.points, Number.isFinite(share) ? share : old.rest)
    }
    next[key] = walk(plan, from, (old?.n ?? 0) + 1)
  }
  walks.value = next
}, { immediate: true, flush: 'pre' })
watch(playing, on => {
  if (!on || still()) return
  const next = { ...walks.value }
  for (const [key, old] of Object.entries(walks.value)) if (old.loop && layout.value?.plans[key]) next[key] = walk(layout.value.plans[key], pointAt(old.points, old.rest), old.n)
  walks.value = next
}, { flush: 'pre' })
function arrived(key, event) {
  const now = walks.value[key]
  if (event.target !== event.currentTarget || !now?.loop || now.turn === 0 || !String(event.animationName).startsWith('px-go')) return
  walks.value = { ...walks.value, [key]: { ...now, points: now.round, d: pathData(now.round), turn: 0, rest: layout.value?.plans[key]?.rest ?? 1 } }
}
function pace(cell) {
  const now = walks.value[cell.key], style = cell.color ? { '--px-main': cell.color.main, '--px-dark': cell.color.dark } : {}
  if (lookMap.value[cell.key]) style['--px-look'] = lookMap.value[cell.key]
  if (!now) return style
  return { ...style, offsetPath: `path('${now.d}')`, offsetDistance: +(now.rest * 100).toFixed(2) + '%', '--px-turn': +(now.turn * 100).toFixed(2) + '%',
    '--px-lead': now.leadMs + 'ms', '--px-loop': now.loopMs + 'ms', '--px-steps': Math.max(1, Math.ceil(now.leadMs / 200)),
    '--px-lag': (lags.value[cell.key] || 0) * 500 + 'ms' }
}

// --- Reactions ----------------------------------------------------------------------------
const marks = ref({})
const ONCE = new Set(['enter', 'gift', 'oops', 'failed', 'done'])
const reaction = cell => marks.value[cell.key] ? 'just-' + marks.value[cell.key].kind : null
const facts = computed(() => Object.fromEntries(scene.value.cells.filter(cell => cell.type !== 'more')
  .map(cell => [cell.key, [cell.stance, cell.handoffs?.length ?? 0, cell.trouble ?? 0]])))
watch(facts, (now, before) => {
  const seen = inView.value && pageVisible.value, next = {}
  let changed = false
  for (const [key, [stance, papers, trouble]] of Object.entries(now)) {
    const old = before[key], last = marks.value[key]
    const kind = !old ? (papers ? 'gift' : 'enter') : trouble > old[2] ? 'oops' : papers > old[1] ? 'gift' : stance !== old[0] ? stance : null
    if (ONCE.has(kind)) changed = true
    if (ONCE.has(kind) && seen) next[key] = { kind, n: (last?.n ?? 0) + 1 }
    else if (!ONCE.has(kind) && last) next[key] = last
  }
  if (changed || Object.keys(next).length !== Object.keys(marks.value).length) marks.value = next
})

let observer, sizer
const visibilityChanged = () => { pageVisible.value = !document.hidden }
onMounted(async () => {
  visibilityChanged(); document.addEventListener('visibilitychange', visibilityChanged)
  if (typeof IntersectionObserver !== 'undefined') { observer = new IntersectionObserver(entries => { inView.value = !!entries.at(-1)?.isIntersecting }); observer.observe(host.value) } else inView.value = true
  width.value = host.value.clientWidth
  if (typeof ResizeObserver !== 'undefined') { sizer = new ResizeObserver(() => { if (host.value?.clientWidth) width.value = host.value.clientWidth }); sizer.observe(host.value) }
  await nextTick(); settled.value = true
})
onUnmounted(() => { observer?.disconnect(); sizer?.disconnect(); bodies.clear(); if (typeof document !== 'undefined') document.removeEventListener('visibilitychange', visibilityChanged) })
</script>

<style scoped>
/* Dark-theme defaults (obsidian drafting studio) */
.pixel-stage {
  --px-ok: #3ecf8e;
  --px-bad: #ff5d5d;
  --px-warn: #f5a524;
  --px-live: #5b8cff;
  --px-off: #7b8087;
  --px-stage-bg: #101117;
  --px-stage-grid: rgba(255, 255, 255, 0.045);
  --px-stage-border: var(--wb-line, rgba(255, 255, 255, 0.08));
  --px-road-bed: #1e2029;
  --px-road-dash: #3c4050;
  --px-plot-bg: #181a22;
  --px-plot-border: #2c2f3b;
  --px-desk-top: #a77a4f;
  --px-desk-front: #6e4c2e;
  --px-desk-key: #313543;
  --px-paper-ring: #16171a;
  --px-monitor-frame: #8a909e;
  --px-monitor-bg: #101116;
  --px-monitor-idle: #292d38;
  --px-tag-bg: rgba(14, 15, 20, 0.92);
  --px-tag-border: rgba(255, 255, 255, 0.09);
  --px-name: #f1f2f6;
  --px-actor-name: var(--px-main, var(--px-name));
  --px-sub: #a3a8b5;
  --px-btn-fg: #e6e7ec;
  --px-btn-hover-bg: rgba(255, 255, 255, 0.06);
  --px-btn-hover-border: rgba(255, 255, 255, 0.18);
  --px-btn-sel-bg: rgba(255, 255, 255, 0.08);
  --px-focus-ring: #e8eaef;
  --px-fold-border: #4a4d57;
  --px-fold-fg: #cfd1d6;
  --px-bubble-bg: #f4f5f8;
  --px-bubble-fg: #15161c;
  --px-bubble-border: #2a2d38;
  --px-dialog-bg: #0c0d12;
  --px-dialog-border: rgba(255, 255, 255, 0.22);
  --px-dialog-inner: #4a4d57;
  --px-dialog-fg: #e8eaef;

  min-width: 0;
  margin: 8px 0 2px;
  border: 1px solid var(--px-stage-border);
  border-radius: 8px;
  overflow: hidden;
  background-color: var(--px-stage-bg);
  background-image:
    linear-gradient(var(--px-stage-grid) 1px, transparent 1px),
    linear-gradient(90deg, var(--px-stage-grid) 1px, transparent 1px);
  background-size: 12px 12px;
  transition: background-color 180ms ease, border-color 180ms ease;
}

/* Light / white theme adaptive surface (crisp cool paper-and-ink drafting room) */
:global([data-theme="light"] .pixel-stage),
:global(html.light .pixel-stage),
:global(.wb-theme-light .pixel-stage) {
  --px-ok: #059669;
  --px-bad: #dc2626;
  --px-warn: #d97706;
  --px-live: #2563eb;
  --px-off: #6b7280;
  --px-stage-bg: #f7f8fc;
  --px-stage-grid: rgba(28, 30, 42, 0.065);
  --px-stage-border: rgba(28, 30, 42, 0.12);
  --px-road-bed: #e5e8f2;
  --px-road-dash: #aeb5c8;
  --px-plot-bg: #ebeef7;
  --px-plot-border: #cdd3e3;
  --px-desk-top: #c69563;
  --px-desk-front: #8d623b;
  --px-desk-key: #52596c;
  --px-paper-ring: #ffffff;
  --px-monitor-frame: #62697b;
  --px-monitor-bg: #1e222d;
  --px-monitor-idle: #474e61;
  --px-tag-bg: rgba(255, 255, 255, 0.95);
  --px-tag-border: rgba(28, 30, 42, 0.13);
  --px-name: #1c1d24;
  --px-actor-name: var(--px-dark, var(--px-name));
  --px-sub: #5a5f70;
  --px-btn-fg: #1c1d24;
  --px-btn-hover-bg: rgba(28, 30, 42, 0.05);
  --px-btn-hover-border: rgba(28, 30, 42, 0.22);
  --px-btn-sel-bg: rgba(28, 30, 42, 0.07);
  --px-focus-ring: #1c1d24;
  --px-fold-border: #9ca3b5;
  --px-fold-fg: #4b5060;
  --px-bubble-bg: #ffffff;
  --px-bubble-fg: #1c1d24;
  --px-bubble-border: #bcc3d4;
  --px-dialog-bg: #ffffff;
  --px-dialog-border: #cbd1df;
  --px-dialog-inner: #e2e6f0;
  --px-dialog-fg: #1c1d24;
}

.room { position: relative; isolation: isolate; min-width: 0; }
.sites { margin: 0; padding: 0; list-style: none; min-width: 0; }

/* Roads: one per reported dependency. Hovering a cell illuminates its connected roads. */
.roads { position: absolute; left: 0; top: 0; overflow: visible; pointer-events: none; }
.bed { fill: none; stroke: var(--px-road-bed); stroke-width: 8; stroke-linejoin: miter; transition: stroke 160ms ease; }
.dash { fill: none; stroke: var(--px-road-dash); stroke-width: 2; stroke-dasharray: 4 6; transition: stroke 160ms ease, opacity 160ms ease; }
.road.live .dash { stroke: var(--px-main, var(--px-live)); }
.pixel-stage.has-hover .road:not(.focused) .dash { opacity: 0.45; }
.road.focused .dash { stroke: var(--px-main, var(--px-live)); stroke-width: 2.5; opacity: 1; }

/* A place: its drawing stands on the ground line, its name tag hangs below it. */
.map .cell { position: absolute; width: 84px; min-width: 0; }
.map.settled .cell { transition: left .3s steps(6, end), top .3s steps(6, end); }
.map.settled .walker:not(.go):not(.loop) { transition: offset-path .3s steps(6, end); }

.cell-btn {
  display: block;
  box-sizing: border-box;
  width: 100%;
  height: auto;
  min-width: 44px;
  min-height: 44px;
  margin: 0;
  padding: 2px 0 3px;
  border: 1px solid transparent;
  border-radius: 7px;
  background: transparent;
  color: var(--px-btn-fg);
  white-space: normal;
  overflow: visible;
  transition: background-color 140ms ease, border-color 140ms ease, box-shadow 140ms ease, transform 120ms ease;
}

button.cell-btn:hover,
.cell.hovered .cell-btn {
  background: var(--px-btn-hover-bg);
  border-color: var(--px-btn-hover-border);
  color: var(--px-name);
}

.cell-btn:focus-visible {
  outline: 2px solid var(--px-focus-ring);
  outline-offset: 2px;
}

.cell.selected .cell-btn {
  background: var(--px-btn-sel-bg);
  border-color: var(--px-main, var(--px-live));
  box-shadow: 0 0 0 1px color-mix(in srgb, var(--px-main, var(--px-live)) 32%, transparent);
}

.cell-btn :deep(> span) { display: block; width: 100%; min-width: 0; }
.cell-body { display: block; width: 100%; min-width: 0; }
.art { position: relative; display: block; height: 36px; }

.plot {
  position: absolute;
  left: 50%;
  bottom: -4px;
  width: 46px;
  height: 8px;
  margin-left: -23px;
  box-sizing: border-box;
  border: 2px solid var(--px-plot-border);
  background: var(--px-plot-bg);
  border-radius: 1px;
  transition: border-color 140ms ease;
}
.actor .plot { width: 58px; margin-left: -29px; }
.cell.hovered .plot,
.cell.selected .plot { border-color: var(--px-main, var(--px-plot-border)); }

.desk {
  position: absolute;
  z-index: 3;
  left: 50%;
  bottom: 0;
  width: 44px;
  height: 8px;
  margin-left: -22px;
  display: flex;
  gap: 2px;
  align-items: flex-start;
  padding-left: 3px;
  box-sizing: border-box;
  background: var(--px-desk-front);
  border-top: 3px solid var(--px-desk-top);
  box-shadow: 0 2px 0 rgba(0, 0, 0, 0.14);
}
.keyboard {
  position: absolute;
  left: 6px;
  top: -2px;
  width: 10px;
  height: 2px;
  background: var(--px-desk-key);
}
.paper {
  position: relative;
  z-index: 1;
  width: 6px;
  height: 3px;
  margin-top: -3px;
  box-shadow: 0 0 0 1px var(--px-paper-ring);
}

.monitor {
  position: absolute;
  z-index: 3;
  left: 50%;
  bottom: 10px;
  width: 13px;
  height: 10px;
  margin-left: 9px;
  box-sizing: border-box;
  border: 2px solid var(--px-monitor-frame);
  background: var(--px-monitor-bg);
  border-radius: 1px;
}
.monitor::after {
  content: "";
  position: absolute;
  left: 2px;
  right: 2px;
  bottom: -4px;
  height: 2px;
  background: var(--px-monitor-frame);
}
.monitor i { display: block; width: 100%; height: 100%; background: var(--px-monitor-idle); }
.is-working .monitor i { background: var(--px-main, #9aa0a6); box-shadow: 0 0 6px var(--px-main, var(--px-live)); }
.is-done .monitor i { background: var(--px-ok); }
.is-failed .monitor i { background: var(--px-bad); }
.is-limited .monitor i, .is-waiting .monitor i { background: var(--px-warn); }

.prop-icon { position: absolute; left: 50%; bottom: 0; width: 32px; height: 32px; margin-left: -16px; image-rendering: pixelated; }
.prop-body { fill: var(--px-main, #8d95a5); }
.led { fill: var(--px-off); }
.badge { position: absolute; z-index: 1; left: 50%; bottom: 24px; min-width: 10px; margin-left: 15px; font: 700 10px/10px var(--wb-mono, monospace); text-align: center; color: var(--px-off); }
.is-done .badge { color: var(--px-ok); }
.is-failed .badge { color: var(--px-bad); }
.is-waiting .badge { color: var(--px-warn); }
.is-working .led, .is-waiting .led { fill: var(--px-live); }
.is-done .led { fill: var(--px-ok); }
.is-failed .led { fill: var(--px-bad); }
.is-limited .led { fill: var(--px-warn); }
.is-stopped .prop-icon, .is-unknown .prop-icon, .is-skipped .prop-icon { filter: grayscale(1) brightness(.8); }
.is-failed .prop-body { fill: var(--px-bad); }

.fold {
  position: absolute;
  left: 50%;
  bottom: 0;
  width: 32px;
  height: 26px;
  margin-left: -16px;
  display: grid;
  place-items: center;
  border: 2px dashed var(--px-fold-border);
  border-radius: 2px;
  color: var(--px-fold-fg);
  font: 700 11px/1 var(--wb-mono, monospace);
  box-sizing: border-box;
}

.tag {
  display: block;
  margin: 6px 2px 0;
  padding: 2px 4px;
  border: 1px solid var(--px-tag-border);
  border-radius: 4px;
  background: var(--px-tag-bg);
  min-width: 0;
  transition: border-color 140ms ease;
}
.cell.selected .tag { border-color: var(--px-main, var(--px-live)); }

.name, .sub {
  display: block;
  max-width: 100%;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
  text-align: center;
  font: 11px/13px var(--wb-mono, monospace);
}
.name { color: var(--px-name); }
.actor .name { color: var(--px-actor-name); font-weight: 700; }
.sub { color: var(--px-sub); font-size: 10px; line-height: 12px; }
.is-working .state { color: var(--px-name); font-weight: 600; }
.is-failed .state { color: var(--px-bad); }
.is-done .state { color: var(--px-sub); }

/* A figure on the map. Its feet follow its path; its desk is drawn in front of it. */
.walker {
  position: absolute;
  left: 0;
  top: 0;
  z-index: 2;
  width: 24px;
  height: 32px;
  offset-rotate: 0deg;
  offset-anchor: 50% 100%;
  cursor: pointer;
  transition: filter 140ms ease;
}
.walker.hovered,
.walker:hover {
  z-index: 4;
  filter: drop-shadow(0 0 6px color-mix(in srgb, var(--px-main, #a855f7) 55%, transparent));
}
.walker.selected {
  z-index: 4;
  filter: drop-shadow(0 0 7px color-mix(in srgb, var(--px-main, #a855f7) 65%, transparent));
}

.seat { position: absolute; z-index: 1; left: 50%; bottom: 0; width: 24px; height: 32px; margin-left: -12px; }
.react { position: relative; display: block; width: 24px; height: 32px; transition: transform 120ms steps(2, end); }
.bubble {
  position: absolute;
  z-index: 3;
  left: 50%;
  bottom: 100%;
  box-sizing: border-box;
  min-width: 14px;
  height: 13px;
  margin-bottom: 2px;
  padding: 0 3px;
  transform: translateX(-50%);
  border: 2px solid var(--px-bubble-border);
  border-radius: 3px;
  background: var(--px-bubble-bg);
  color: var(--px-bubble-fg);
  font: 700 10px/9px var(--wb-mono, monospace);
  text-align: center;
  white-space: nowrap;
}
.bubble.mark { border-color: transparent; background: transparent; color: var(--px-off); line-height: 11px; }
.bubble.dots { display: flex; gap: 2px; align-items: center; justify-content: center; }
.bubble.dots i { width: 2px; height: 2px; background: var(--px-bubble-fg); opacity: .25; }
.is-done .bubble.mark { color: var(--px-ok); }
.is-failed .bubble.mark { color: var(--px-bad); }
.is-waiting .bubble.mark { color: var(--px-warn); }
.is-away .bubble.mark { color: var(--px-live); }
.bubble.flash { z-index: 4; opacity: 0; color: var(--px-bad); }
.sweat { position: absolute; z-index: 3; right: -2px; top: 4px; width: 2px; height: 2px; background: #38bdf8; box-shadow: 0 2px 0 1px #38bdf8; }
.is-unknown :deep(.head) { transform: translateX(1px); }

.stage-empty, .stage-note { margin: 0; padding: 6px 8px 8px; color: var(--px-sub); font-size: 12px; line-height: 1.5; overflow-wrap: anywhere; }
.dialog {
  margin: 6px;
  padding: 5px 9px;
  border: 2px solid var(--px-dialog-border);
  border-radius: 4px;
  background: var(--px-dialog-bg);
  box-shadow: inset 0 0 0 2px var(--px-dialog-bg), inset 0 0 0 3px var(--px-dialog-inner);
  min-width: 0;
}
.dialog-line { display: flex; gap: 8px; align-items: baseline; margin: 0; min-width: 0; font: 11px/17px var(--wb-mono, monospace); color: var(--px-dialog-fg); }
.dialog-line b { flex: none; max-width: 40%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--px-actor-name); }
.said { display: flex; flex: 1 1 0; justify-content: flex-end; min-width: 0; overflow: hidden; white-space: nowrap; }
.said > span { flex: none; margin-right: auto; }

/* The pinned board: one compact row, each figure seated at its desk with its name beside it. */
.pixel-stage.lane { margin: 0; border: 0; border-radius: 0; background: none; }
.lane .sites { display: flex; align-items: center; gap: 12px; overflow-x: auto; scrollbar-width: none; }
.lane .sites::-webkit-scrollbar { display: none; }
.lane .cell { flex: 0 1 auto; min-width: 44px; }
.lane .cell.prop, .lane .cell.more { min-width: 20px; }
.lane .cell-btn { min-width: 0; min-height: 0; padding: 0; border: 0; cursor: default; }
.lane .cell-body { display: flex; align-items: center; gap: 6px; min-width: 0; }
.lane .art { flex: none; width: 44px; height: 32px; }
.lane .prop .art, .lane .more .art { width: 20px; height: 20px; }
.lane .plot, .lane .badge { display: none; }
.lane .prop-icon { left: 0; bottom: 2px; width: 16px; height: 16px; margin-left: 2px; }
.lane .fold { left: 0; bottom: 1px; width: 20px; height: 18px; margin-left: 0; font-size: 9px; }
.lane .tag { flex: 0 1 auto; margin: 0; padding: 0; border: 0; background: none; max-width: 104px; overflow: hidden; }
.lane .name, .lane .sub { text-align: left; }
@container(max-width:520px) { .lane .sites { gap: 6px; } }

/* The board's opened panel: the same figures as a grid of desks, with what each one reported. */
.pixel-stage.board { margin: 0; }
.board .sites { display: grid; grid-template-columns: repeat(auto-fill, minmax(92px, 1fr)); gap: 10px 4px; padding: 16px 6px 6px; }
.board .cell { min-width: 0; }
.board .cell-btn { min-height: 0; cursor: default; }
.board .tag { border-color: transparent; background: transparent; }
.board .sub { white-space: normal; overflow-wrap: anywhere; }

/* Responsive pointer feedback: hovering lifts head & body slightly; pressing gives a tactile hop. */
.walker.hovered :deep(.head),
.walker:hover :deep(.head),
button.cell-btn:hover :deep(.head),
.cell.hovered :deep(.head) { transform: translateY(-1px); }
.walker.hovered .react { transform: translateY(-1px); }
.walker:active .react,
button.cell-btn:active .react { transform: translateY(-3px); }

/* Continuous movement belongs to a step reported as under way, on a visible map. */
.pixel-stage.playing .walker.is-working.loop { animation: px-go var(--px-lead) linear var(--px-lag, 0ms) 1 both, px-round var(--px-loop) linear calc(var(--px-lead) + var(--px-lag, 0ms)) infinite alternate; }
.pixel-stage.playing .walker.is-working.loop :deep(.leg-l) { animation: px-step .2s steps(2, jump-none) infinite; }
.pixel-stage.playing .walker.is-working.loop :deep(.leg-r) { animation: px-step .2s steps(2, jump-none) -.1s infinite; }
.pixel-stage.playing .walker.is-working.loop :deep(.arm-l) { animation: px-swing .2s steps(2, jump-none) -.1s infinite; }
.pixel-stage.playing .walker.is-working.loop :deep(.arm-r) { animation: px-swing .2s steps(2, jump-none) infinite; }
.pixel-stage.playing .is-working:not(.loop) :deep(.arm-l) { animation: px-type .32s steps(2, jump-none) infinite; }
.pixel-stage.playing .is-working:not(.loop) :deep(.arm-r) { animation: px-type .32s steps(2, jump-none) -.16s infinite; }
.pixel-stage.playing .is-working :deep(.head) { animation: px-nod 1.6s step-end infinite; }
.pixel-stage.playing .is-working :deep(.eyes) { animation: px-blink 2.4s step-end infinite; }
.pixel-stage.playing .is-working .monitor i { animation: px-led .7s steps(2, jump-none) infinite; }
.pixel-stage.playing .is-working .bubble.dots i { animation: px-dot 1.2s step-end infinite; }
.pixel-stage.playing .is-working .led { animation: px-led .9s steps(2, jump-none) infinite; }
.pixel-stage.playing .is-waiting .led { animation: px-led .9s steps(2, jump-none) infinite; }
.pixel-stage.playing .is-waiting :deep(.leg-r) { animation: px-tap .9s step-end infinite; }
.pixel-stage.playing .is-waiting :deep(.eyes) { animation: px-blink 2.4s step-end infinite; }
.pixel-stage.playing .is-away :deep(.leg-r) { animation: px-tap .9s step-end infinite; }
.pixel-stage.playing .is-away :deep(.eyes) { animation: px-blink 3s step-end infinite; }
.pixel-stage.playing .road.live .dash { animation: px-flow .8s steps(5, end) infinite; }
.pixel-stage.playing .road.live.back .dash { animation-direction: reverse; }
.pixel-stage.playing .bubble.dots i:nth-child(2) { animation-delay: .4s; }
.pixel-stage.playing .bubble.dots i:nth-child(3) { animation-delay: .8s; }

/* One movement for one report: walk to where it is now headed, start, hop, appear. */
.walker.go { animation: px-go var(--px-lead) linear 1 both; }
.walker.go :deep(.leg-l) { animation: px-step .2s steps(2, jump-none); animation-iteration-count: var(--px-steps); }
.walker.go :deep(.leg-r) { animation: px-step .2s steps(2, jump-none) -.1s; animation-iteration-count: var(--px-steps); }
.walker.go :deep(.arm-l) { animation: px-swing .2s steps(2, jump-none) -.1s; animation-iteration-count: var(--px-steps); }
.walker.go :deep(.arm-r) { animation: px-swing .2s steps(2, jump-none); animation-iteration-count: var(--px-steps); }
.just-oops .react, .just-failed .react { animation: px-jolt .5s steps(5, end) 1; }
.just-done .react, .just-gift .react { animation: px-hop .4s steps(4, end) 1; }
.just-enter .art { animation: px-pop .3s steps(3, end) 1; }
.just-gift .bubble.flash, .just-oops .bubble.flash { animation: px-flash 1.6s step-end 1; }

@keyframes px-go { from { offset-distance: 0%; } to { offset-distance: var(--px-turn); } }
@keyframes px-round { 0%, 6% { offset-distance: var(--px-turn); } 78%, 100% { offset-distance: 100%; } }
@keyframes px-flow { from { stroke-dashoffset: 10; } to { stroke-dashoffset: 0; } }
@keyframes px-type { from { transform: translateY(0); } to { transform: translateY(-1px); } }
@keyframes px-swing { from { transform: translateY(0); } to { transform: translateY(-1px); } }
@keyframes px-nod { 0%, 74% { transform: translateY(0); } 75%, 100% { transform: translateY(1px); } }
@keyframes px-blink { 0%, 92% { opacity: 1; } 93%, 100% { opacity: 0; } }
@keyframes px-tap { 0%, 59% { transform: translateY(0); } 60%, 100% { transform: translateY(-1px); } }
@keyframes px-led { from { opacity: 1; } to { opacity: .35; } }
@keyframes px-dot { 0%, 33% { opacity: 1; } 34%, 100% { opacity: .25; } }
@keyframes px-step { from { transform: translateY(0); } to { transform: translateY(-1px); } }
@keyframes px-hop { 0%, 100% { transform: translateY(0); } 40% { transform: translateY(-5px); } }
@keyframes px-jolt { 0%, 100% { transform: translate(0, 0); } 20% { transform: translate(-3px, -5px); } 50% { transform: translate(-4px, 0); } }
@keyframes px-pop { from { opacity: 0; transform: translateY(4px); } to { opacity: 1; transform: translateY(0); } }
@keyframes px-flash { 0%, 84% { opacity: 1; } 85%, 100% { opacity: 0; } }

@media(prefers-reduced-motion: reduce) {
  .pixel-stage :deep(*), .pixel-stage * { animation: none !important; transition: none !important; }
}
</style>
