<script>
export const VIEWBOX_SIZE = 48
export const VIEWBOX_CENTER = 24
export const SPHERE_RADIUS = 16
export const PERSPECTIVE_DISTANCE = 68
export const SPHERE_DOT_COUNT = 28

export const SIZE_MAP = Object.freeze({
  md: 40,
  sm: 24,
})

// Motion parameters are a design derivation (not extracted motion evidence from static screenshots).
export const Y_ROTATION_PERIOD_MS = 4200
export const X_TILT_RAD = (20 * Math.PI) / 180
export const Z_PRECESSION_AMPLITUDE_RAD = (6 * Math.PI) / 180
export const Z_PRECESSION_PERIOD_MS = 8400
export const LOOP_CYCLE_MS = 8400
export const INITIAL_Y_ANGLE_RAD = 0.22
export const MAX_FRAME_DELTA_MS = 100

export const MIN_DOT_RADIUS = 0.85
export const MAX_DOT_RADIUS = 2.15
export const MIN_DOT_OPACITY = 0.16
export const MAX_DOT_OPACITY = 0.96

const LATITUDE_RINGS = Object.freeze([
  Object.freeze({ latDeg: 90, count: 1, phaseOffset: 0 }),
  Object.freeze({ latDeg: 54, count: 5, phaseOffset: 0 }),
  Object.freeze({ latDeg: 18, count: 8, phaseOffset: 0 }),
  Object.freeze({ latDeg: -18, count: 8, phaseOffset: 0 }),
  Object.freeze({ latDeg: -54, count: 5, phaseOffset: Math.PI / 5 }),
  Object.freeze({ latDeg: -90, count: 1, phaseOffset: 0 }),
])

export function createSpherePoints() {
  const points = []

  for (const ring of LATITUDE_RINGS) {
    if (ring.count === 1) {
      points.push(Object.freeze({ x: 0, y: ring.latDeg > 0 ? 1 : -1, z: 0 }))
      continue
    }

    const latRad = (ring.latDeg * Math.PI) / 180
    const cosLat = Math.cos(latRad)
    const sinLat = Math.sin(latRad)
    const step = (Math.PI * 2) / ring.count

    for (let i = 0; i < ring.count; i += 1) {
      const theta = ring.phaseOffset + i * step
      points.push(
        Object.freeze({
          x: cosLat * Math.sin(theta),
          y: sinLat,
          z: cosLat * Math.cos(theta),
        }),
      )
    }
  }

  return Object.freeze(points)
}

const BASE_SPHERE_POINTS = createSpherePoints()

export function projectSpherePoints(elapsedMs = 0, basePoints = BASE_SPHERE_POINTS) {
  const angleY = INITIAL_Y_ANGLE_RAD + (elapsedMs / Y_ROTATION_PERIOD_MS) * Math.PI * 2
  const angleZ =
    Math.sin((elapsedMs / Z_PRECESSION_PERIOD_MS) * Math.PI * 2) * Z_PRECESSION_AMPLITUDE_RAD

  const cosY = Math.cos(angleY)
  const sinY = Math.sin(angleY)
  const cosX = Math.cos(X_TILT_RAD)
  const sinX = Math.sin(X_TILT_RAD)
  const cosZ = Math.cos(angleZ)
  const sinZ = Math.sin(angleZ)

  const projected = basePoints.map((point) => {
    const x1 = point.x * cosY + point.z * sinY
    const y1 = point.y
    const z1 = -point.x * sinY + point.z * cosY

    const y2 = y1 * cosX - z1 * sinX
    const z2 = y1 * sinX + z1 * cosX

    const x3 = x1 * cosZ - y2 * sinZ
    const y3 = x1 * sinZ + y2 * cosZ
    const z3 = z2

    const pz = z3 * SPHERE_RADIUS
    const scale = PERSPECTIVE_DISTANCE / (PERSPECTIVE_DISTANCE - pz)
    const depth = Math.pow((z3 + 1) * 0.5, 1.2)

    return {
      cx: Number((VIEWBOX_CENTER + x3 * SPHERE_RADIUS * scale).toFixed(3)),
      cy: Number((VIEWBOX_CENTER - y3 * SPHERE_RADIUS * scale).toFixed(3)),
      r: Number((MIN_DOT_RADIUS + (MAX_DOT_RADIUS - MIN_DOT_RADIUS) * depth).toFixed(3)),
      opacity: Number((MIN_DOT_OPACITY + (MAX_DOT_OPACITY - MIN_DOT_OPACITY) * depth).toFixed(3)),
      z: z3,
    }
  })

  return projected.sort((a, b) => a.z - b.z)
}

export function createSphereMotionController({ onFrame, env = globalThis }) {
  let rafId = null
  let elapsedMs = 0
  let lastTimestamp = null
  let started = false
  let visibleInViewport = true
  let reducedMotion = false
  let mediaQuery = null
  let observer = null
  let doc = null

  const canAnimate = () =>
    started && !reducedMotion && visibleInViewport && !(doc && doc.hidden)

  const cancelFrame = () => {
    if (rafId !== null) {
      env.cancelAnimationFrame(rafId)
      rafId = null
    }
    lastTimestamp = null
  }

  const tick = (timestamp) => {
    rafId = null
    if (!canAnimate()) return

    if (lastTimestamp !== null) {
      const delta = Math.max(0, Math.min(timestamp - lastTimestamp, MAX_FRAME_DELTA_MS))
      elapsedMs = (elapsedMs + delta) % LOOP_CYCLE_MS
    }

    lastTimestamp = timestamp
    onFrame(elapsedMs)

    if (canAnimate()) {
      rafId = env.requestAnimationFrame(tick)
    }
  }

  const syncLoop = () => {
    if (!canAnimate()) {
      cancelFrame()
      return
    }
    if (rafId === null) {
      rafId = env.requestAnimationFrame(tick)
    }
  }

  const handleVisibilityChange = () => {
    syncLoop()
  }

  const handleReducedMotionChange = (event) => {
    reducedMotion = Boolean(event.matches)
    syncLoop()
  }

  const start = (element) => {
    if (started) return
    started = true
    visibleInViewport = true
    doc = env.document ?? null

    if (typeof env.matchMedia === 'function') {
      mediaQuery = env.matchMedia('(prefers-reduced-motion: reduce)')
      reducedMotion = Boolean(mediaQuery.matches)
      mediaQuery.addEventListener('change', handleReducedMotionChange)
    }

    if (doc) {
      doc.addEventListener('visibilitychange', handleVisibilityChange)
    }

    if (element && typeof env.IntersectionObserver === 'function') {
      observer = new env.IntersectionObserver((entries) => {
        const entry = entries[entries.length - 1]
        if (!entry) return
        visibleInViewport = entry.isIntersecting
        syncLoop()
      })
      observer.observe(element)
    }

    onFrame(elapsedMs)
    syncLoop()
  }

  const stop = () => {
    if (!started) return
    started = false
    cancelFrame()

    if (doc) {
      doc.removeEventListener('visibilitychange', handleVisibilityChange)
      doc = null
    }

    if (mediaQuery) {
      mediaQuery.removeEventListener('change', handleReducedMotionChange)
      mediaQuery = null
    }

    if (observer) {
      observer.disconnect()
      observer = null
    }
  }

  return {
    start,
    stop,
    getElapsedMs: () => elapsedMs,
    isAnimating: () => rafId !== null,
  }
}
</script>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'

const props = defineProps({
  size: {
    type: String,
    default: 'md',
    validator: (value) => value === 'md' || value === 'sm',
  },
  visible: {
    type: Boolean,
    default: true,
  },
  active: {
    type: Boolean,
    default: true,
  },
  decorative: {
    type: Boolean,
    default: false,
  },
  ariaLabel: {
    type: String,
    default: 'Loading',
  },
})

const isMounted = computed(() => props.visible && props.active)
const pixelSize = computed(() => SIZE_MAP[props.size])
const rootRef = ref(null)
const dots = shallowRef(projectSpherePoints(0))

const controller = createSphereMotionController({
  onFrame: (elapsedMs) => {
    dots.value = projectSpherePoints(elapsedMs)
  },
})

onMounted(() => {
  if (isMounted.value && rootRef.value) {
    controller.start(rootRef.value)
  }
})

watch(
  isMounted,
  (mounted) => {
    if (!mounted) {
      controller.stop()
      return
    }
    if (rootRef.value) {
      controller.start(rootRef.value)
    }
  },
  { flush: 'post' },
)

onBeforeUnmount(() => {
  controller.stop()
})
</script>

<template>
  <span
    v-if="isMounted"
    ref="rootRef"
    class="particle-sphere-loader"
    :class="`particle-sphere-loader--${size}`"
    :role="decorative ? undefined : 'status'"
    :aria-label="decorative ? undefined : ariaLabel"
    :aria-hidden="decorative ? 'true' : undefined"
  >
    <svg
      class="particle-sphere-loader__svg"
      :width="pixelSize"
      :height="pixelSize"
      :viewBox="`0 0 ${VIEWBOX_SIZE} ${VIEWBOX_SIZE}`"
      fill="none"
      aria-hidden="true"
      focusable="false"
    >
      <circle
        v-for="(dot, index) in dots"
        :key="index"
        :cx="dot.cx"
        :cy="dot.cy"
        :r="dot.r"
        fill="currentColor"
        :fill-opacity="dot.opacity"
      />
    </svg>
  </span>
</template>

<style scoped>
.particle-sphere-loader {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  color: inherit;
  line-height: 0;
  user-select: none;
}

.particle-sphere-loader--md {
  width: 40px;
  height: 40px;
}

.particle-sphere-loader--sm {
  width: 24px;
  height: 24px;
}

.particle-sphere-loader__svg {
  display: block;
  overflow: hidden;
  shape-rendering: geometricPrecision;
}
</style>
