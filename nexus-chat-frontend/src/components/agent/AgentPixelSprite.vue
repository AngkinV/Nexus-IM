<template>
  <svg
    class="agent-pixel"
    :class="['pose-' + pose, { 'has-agent': !!agentId }]"
    :style="tint"
    :data-agent-id="agentId || undefined"
    :data-node-key="nodeId"
    viewBox="0 0 15 20"
    width="24"
    height="32"
    aria-hidden="true"
    focusable="false"
    shape-rendering="crispEdges"
  >
    <template v-if="agentId">
      <!-- Grounded pixel shadow (adapts to light & dark canvas via CSS opacity/fill). -->
      <path class="shadow" d="M4 18h7v1H4zm-1 1h9v1H3z" />

      <!-- Articulated legs: cuffed trousers + two-tone sneakers with crisp soles. -->
      <g class="leg-l">
        <path class="outline" d="M4 14h3v5H4z" />
        <path class="pants" d="M5 14h2v3H5z" />
        <path class="pants-shade" d="M5 16h1v1H5z" />
        <path class="shoe" d="M4 17h3v1H4z" />
        <path class="sole" d="M4 18h3v1H4z" />
      </g>
      <g class="leg-r">
        <path class="outline" d="M8 14h3v5H8z" />
        <path class="pants" d="M8 14h2v3H8z" />
        <path class="pants-shade" d="M9 16h1v1H9z" />
        <path class="shoe" d="M8 17h3v1H8z" />
        <path class="sole" d="M8 18h3v1H8z" />
      </g>

      <!-- Torso: shaded hoodie/jacket with collar, hem depth, and live chest badge. -->
      <g class="torso">
        <path class="outline" d="M3 8h9v7H3z" />
        <path class="shirt" d="M4 9h7v5H4z" />
        <path class="shirt-shade" d="M4 13h7v1H4zm0-4h1v4H4zm6 0h1v4h-1z" />
        <path class="trim" d="M6 9h3v1H6zm1 1h1v3H7z" />
        <path class="badge-pin" d="M9 11h1v1H9z" />
      </g>

      <!-- Articulated arms: jacket sleeve + cuff + warm skin hand. -->
      <g class="arm-l">
        <path class="outline" d="M1 9h3v5H1z" />
        <path class="shirt" d="M2 9h2v3H2z" />
        <path class="shirt-shade" d="M2 11h2v1H2z" />
        <path class="skin" d="M2 12h2v1H2z" />
      </g>
      <g class="arm-r">
        <path class="outline" d="M11 9h3v5h-3z" />
        <path class="shirt" d="M11 9h2v3h-2z" />
        <path class="shirt-shade" d="M11 11h2v1h-2z" />
        <path class="skin" d="M11 12h2v1h-2z" />
      </g>

      <!-- Head: crisp pixel silhouette, warm skin shading, deterministic hairstyle + state expression. -->
      <g class="head">
        <path class="outline" d="M3 1h9v8H3zm-1 2h1v5H2zm10 0h1v5h-1z" />
        <path class="skin" d="M4 3h7v5H4z" />
        <path class="skin-shade" d="M4 7h7v1H4z" />
        <path class="blush" d="M4 6h1v1H4zm6 0h1v1h-1z" />
        <path class="hair" :d="hair.base" />
        <path class="hair-hi" :d="hair.highlight" />
        <path v-if="accessory" class="accessory" :d="accessory" />

        <!-- Expressive eyes track --px-look and reflect the real reported pose. -->
        <g class="eyes">
          <template v-if="pose === 'done'">
            <path class="ink" d="M5 5h1v1H5zm4 0h1v1H9z" />
            <path class="eye-shine" d="M6 5h1v1H6zm4 0h1v1h-1z" />
            <path class="mouth" d="M7 7h1v1H7z" />
          </template>
          <template v-else-if="pose === 'failed'">
            <path class="alert-eye" d="M5 4h1v1H5zm1 1h1v1H6zm-1 1h1v1H5zm4-2h1v1H9zm1 1h1v1h-1zm-1 1h1v1H9z" />
            <path class="ink" d="M7 7h1v1H7z" />
          </template>
          <template v-else-if="pose === 'stopped' || pose === 'skipped'">
            <path class="ink" d="M5 5h2v1H5zm3 0h2v1H8z" />
          </template>
          <template v-else>
            <path class="ink" d="M5 4h1v2H5zm4 0h1v2H9z" />
            <path class="eye-shine" d="M5 4h1v1H5zm4 0h1v1H9z" />
            <path v-if="pose === 'working'" class="mouth" d="M7 7h1v1H7z" />
          </template>
        </g>
      </g>
    </template>

    <template v-else>
      <!-- A node without a reported agent keeps a crisp document glyph, not an invented role. -->
      <path class="shadow" d="M3 18h9v1H3z" />
      <path class="outline" d="M2 2h8v1h1v1h1v14H2z" />
      <path class="sheet" d="M3 3h6v2h2v12H3z" />
      <path class="sheet-fold" d="M9 3h1v1h1v1H9z" />
      <path class="sheet-accent" d="M5 6h4v1H5z" />
      <path class="ink" d="M5 9h5v1H5zm0 2h5v1H5zm0 2h3v1H5z" />
    </template>
  </svg>
</template>

<script setup>
import { computed } from 'vue'
import { agentColor, poseOf } from './pixelScene.js'

const props = defineProps({
  agentId: { type: String, default: null },
  nodeId: { type: String, required: true },
  state: { type: String, default: null }
})

// Colour and hairstyle follow the stable reported agent ID; pose follows the reported state.
// Decoration only: never invents roles, states or progress.
const color = computed(() => agentColor(props.agentId))
const tint = computed(() => color.value ? { '--px-main': color.value.main, '--px-dark': color.value.dark } : null)
const pose = computed(() => props.state ? poseOf(props.state) : 'idle')

const variant = computed(() => {
  let hash = 0
  for (const ch of props.agentId || '') hash = (Math.imul(hash, 31) + ch.charCodeAt(0)) >>> 0
  return hash % 4
})

const HAIRSTYLES = [
  // 0: Layered coder fringe
  {
    base: 'M4 1h7v1h1v3h-1V3H9v1H7V3H4v2H3V2h1z',
    highlight: 'M5 2h2v1H5zm4 0h1v1H9z'
  },
  // 1: Spiky energetic tuft
  {
    base: 'M3 2h1V1h2v1h2V1h2v1h2v3h-1V3H4v2H3z',
    highlight: 'M5 1h1v1H5zm4 1h1v1H9z'
  },
  // 2: Side-parted bob
  {
    base: 'M4 1h7v1h1v6h-1V3H5v1H4v4H3V2h1z',
    highlight: 'M5 2h3v1H5z'
  },
  // 3: Clean swept crown
  {
    base: 'M4 1h6v1h2v3h-1V3H4v2H3V2h1z',
    highlight: 'M6 1h2v1H6zm3 1h1v1H9z'
  }
]

const hair = computed(() => HAIRSTYLES[variant.value])

// Subtle deterministic pixel accessory (headset band or slim frames) on two variants.
const accessory = computed(() => {
  if (variant.value === 1) return 'M2 4h1v2H2zm10 0h1v2h-1z'
  if (variant.value === 2) return 'M4 4h3v1H4zm4 0h3v1H8z'
  return null
})
</script>

<style scoped>
.agent-pixel {
  display: block;
  flex: none;
  width: calc(12 * var(--px-unit, 2px));
  height: calc(16 * var(--px-unit, 2px));
  image-rendering: pixelated;
  overflow: visible;
}

.outline { fill: var(--px-outline, #0f1118); }
.skin { fill: #f6cfa8; }
.skin-shade { fill: #dba982; }
.blush { fill: #e89a8c; opacity: 0.72; }
.hair { fill: var(--px-dark, #5a6070); }
.hair-hi { fill: var(--px-main, #9aa0a6); opacity: 0.75; }
.accessory { fill: var(--px-acc, #d4d8e4); opacity: 0.85; }
.shirt { fill: var(--px-main, #8d95a5); }
.shirt-shade { fill: var(--px-dark, #525968); opacity: 0.7; }
.trim { fill: #f4f6fb; }
.badge-pin { fill: #fde68a; opacity: 0.9; }
.pants { fill: #3b4254; }
.pants-shade { fill: #272c3a; }
.shoe { fill: #d8dce6; }
.sole { fill: #7c8496; }
.ink { fill: #151720; }
.eye-shine { fill: #ffffff; opacity: 0.9; }
.mouth { fill: #c27868; }
.alert-eye { fill: #ef4444; }
.shadow { fill: var(--px-shadow, #000000); opacity: var(--px-shadow-opacity, 0.36); }

.sheet { fill: var(--px-sheet, #d6dae3); }
.sheet-fold { fill: var(--px-sheet-fold, #9aa2b2); }
.sheet-accent { fill: var(--px-main, #5b8cff); }

/* Eyes turn cleanly toward whatever the room says the figure is looking at. */
.eyes {
  transform: translateX(calc(var(--px-look, 0) * 0.75px));
  transition: transform 120ms steps(2, end);
}

/* Stopped, skipped, or unreported steps are rendered desaturated. */
.pose-stopped,
.pose-unknown,
.pose-skipped {
  filter: grayscale(0.95) brightness(0.86);
}

.pose-working .badge-pin {
  fill: #6ee7b7;
}

.pose-failed .badge-pin {
  fill: #f87171;
}

:global([data-theme="light"] .agent-pixel),
:global(html.light .agent-pixel),
:global(.wb-theme-light .agent-pixel) {
  --px-outline: #232634;
  --px-acc: #475569;
  --px-shadow: #1e2436;
  --px-shadow-opacity: 0.18;
  --px-sheet: #ffffff;
  --px-sheet-fold: #cbd2e1;
}
</style>
