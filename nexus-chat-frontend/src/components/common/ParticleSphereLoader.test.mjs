import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { describe, it } from 'node:test'

const sfcUrl = new URL('./ParticleSphereLoader.vue', import.meta.url)
const sfcSource = await readFile(sfcUrl, 'utf8')

const scriptMatch = sfcSource.match(/<script>([\s\S]*?)<\/script>/)
const setupMatch = sfcSource.match(/<script\s+setup>([\s\S]*?)<\/script>/)
const templateMatch = sfcSource.match(/<template>([\s\S]*?)<\/template>/)
const styleMatch = sfcSource.match(/<style\s+scoped>([\s\S]*?)<\/style>/)

assert.ok(scriptMatch, 'ParticleSphereLoader.vue must contain a <script> module block')
assert.ok(setupMatch, 'ParticleSphereLoader.vue must contain a <script setup> block')
assert.ok(templateMatch, 'ParticleSphereLoader.vue must contain a <template> block')
assert.ok(styleMatch, 'ParticleSphereLoader.vue must contain a <style scoped> block')

const templateSource = templateMatch[1]
const setupSource = setupMatch[1]
const styleSource = styleMatch[1]

const loaderModule = await import(
  `data:text/javascript;base64,${Buffer.from(scriptMatch[1], 'utf8').toString('base64')}`
)

function createBrowserEnv({ reducedMotion = false, hidden = false } = {}) {
  let nextRafId = 1
  const rafCallbacks = new Map()
  const cancelledIds = []
  const visibilityListeners = new Set()
  const mediaListeners = new Set()
  const observers = []

  const mediaQuery = {
    matches: reducedMotion,
    addEventListener(type, listener) {
      if (type === 'change') mediaListeners.add(listener)
    },
    removeEventListener(type, listener) {
      if (type === 'change') mediaListeners.delete(listener)
    },
  }

  const doc = {
    hidden,
    addEventListener(type, listener) {
      if (type === 'visibilitychange') visibilityListeners.add(listener)
    },
    removeEventListener(type, listener) {
      if (type === 'visibilitychange') visibilityListeners.delete(listener)
    },
  }

  class FakeIntersectionObserver {
    constructor(callback) {
      this.callback = callback
      this.observed = []
      this.disconnected = false
      observers.push(this)
    }

    observe(element) {
      this.observed.push(element)
    }

    disconnect() {
      this.disconnected = true
    }

    emit(isIntersecting) {
      this.callback([{ isIntersecting }])
    }
  }

  const env = {
    document: doc,
    IntersectionObserver: FakeIntersectionObserver,
    matchMedia(query) {
      assert.equal(query, '(prefers-reduced-motion: reduce)')
      return mediaQuery
    },
    requestAnimationFrame(callback) {
      const id = nextRafId
      nextRafId += 1
      rafCallbacks.set(id, callback)
      return id
    },
    cancelAnimationFrame(id) {
      cancelledIds.push(id)
      rafCallbacks.delete(id)
    },
  }

  const flushNextFrame = (timestamp) => {
    const first = rafCallbacks.entries().next()
    if (first.done) return false
    const [id, callback] = first.value
    rafCallbacks.delete(id)
    callback(timestamp)
    return true
  }

  const setHidden = (nextHidden) => {
    doc.hidden = nextHidden
    for (const listener of visibilityListeners) {
      listener()
    }
  }

  const setReducedMotion = (nextMatches) => {
    mediaQuery.matches = nextMatches
    for (const listener of mediaListeners) {
      listener({ matches: nextMatches })
    }
  }

  return {
    env,
    rafCallbacks,
    cancelledIds,
    visibilityListeners,
    mediaListeners,
    observers,
    flushNextFrame,
    setHidden,
    setReducedMotion,
  }
}

describe('ParticleSphereLoader', () => {
  it('generates deterministic 28 unit-sphere points with symmetric spacing', () => {
    const first = loaderModule.createSpherePoints()
    const second = loaderModule.createSpherePoints()

    assert.equal(loaderModule.SPHERE_DOT_COUNT, 28)
    assert.equal(first.length, 28)
    assert.deepEqual(first, second)

    let sumX = 0
    let sumY = 0
    let sumZ = 0

    for (const point of first) {
      const normSq = point.x * point.x + point.y * point.y + point.z * point.z
      assert.ok(Math.abs(normSq - 1) < 1e-9, `point must lie on unit sphere, got ${normSq}`)
      sumX += point.x
      sumY += point.y
      sumZ += point.z
    }

    assert.ok(Math.abs(sumX) < 1e-9)
    assert.ok(Math.abs(sumY) < 1e-9)
    assert.ok(Math.abs(sumZ) < 1e-9)

    for (let i = 0; i < first.length; i += 1) {
      for (let j = i + 1; j < first.length; j += 1) {
        const dx = first[i].x - first[j].x
        const dy = first[i].y - first[j].y
        const dz = first[i].z - first[j].z
        const dist = Math.hypot(dx, dy, dz)
        assert.ok(dist > 0.5, `points ${i} and ${j} are too close (${dist})`)
      }
    }
  })

  it('defines dual sizes (md=40px, sm=24px) and fixed viewBox/radius geometry', () => {
    assert.equal(loaderModule.SIZE_MAP.md, 40)
    assert.equal(loaderModule.SIZE_MAP.sm, 24)
    assert.equal(loaderModule.VIEWBOX_SIZE, 48)
    assert.equal(loaderModule.SPHERE_RADIUS, 16)
    assert.equal(loaderModule.Y_ROTATION_PERIOD_MS, 4200)

    assert.match(setupSource, /validator:\s*\(value\)\s*=>\s*value\s*===\s*'md'\s*\|\|\s*value\s*===\s*'sm'/)
    assert.match(styleSource, /--md\s*\{[\s\S]*?width:\s*40px;[\s\S]*?height:\s*40px;/)
    assert.match(styleSource, /--sm\s*\{[\s\S]*?width:\s*24px;[\s\S]*?height:\s*24px;/)
  })

  it('projects all 28 dots within viewBox bounds with front-to-back depth ordering', () => {
    const timestamps = [0, 700, 1400, 2100, 3150, 4200, 6300, 8400]

    for (const ms of timestamps) {
      const dots = loaderModule.projectSpherePoints(ms)
      assert.equal(dots.length, 28)

      for (let i = 0; i < dots.length; i += 1) {
        const dot = dots[i]
        assert.ok(Number.isFinite(dot.cx) && Number.isFinite(dot.cy))
        assert.ok(dot.cx - dot.r >= 0 && dot.cx + dot.r <= loaderModule.VIEWBOX_SIZE)
        assert.ok(dot.cy - dot.r >= 0 && dot.cy + dot.r <= loaderModule.VIEWBOX_SIZE)
        assert.ok(dot.r >= loaderModule.MIN_DOT_RADIUS && dot.r <= loaderModule.MAX_DOT_RADIUS)
        assert.ok(
          dot.opacity >= loaderModule.MIN_DOT_OPACITY &&
            dot.opacity <= loaderModule.MAX_DOT_OPACITY,
        )
        if (i > 0) {
          assert.ok(dot.z >= dots[i - 1].z, 'projected dots must stay sorted back-to-front by z')
        }
      }

      const backDot = dots[0]
      const frontDot = dots[dots.length - 1]
      assert.ok(frontDot.r > backDot.r)
      assert.ok(frontDot.opacity > backDot.opacity)
    }

    const startDots = loaderModule.projectSpherePoints(0)
    const endDots = loaderModule.projectSpherePoints(loaderModule.LOOP_CYCLE_MS)
    for (let i = 0; i < startDots.length; i += 1) {
      assert.ok(Math.abs(startDots[i].cx - endDots[i].cx) <= 0.002)
      assert.ok(Math.abs(startDots[i].cy - endDots[i].cy) <= 0.002)
      assert.ok(Math.abs(startDots[i].r - endDots[i].r) <= 0.002)
      assert.ok(Math.abs(startDots[i].opacity - endDots[i].opacity) <= 0.002)
    }
  })

  it('renders zero visible text, zero demo controls, inherits currentColor, and wires a11y/mount props', () => {
    const visibleText = templateSource.replace(/<[^>]+>/g, '').trim()
    assert.equal(visibleText, '')

    assert.doesNotMatch(templateSource, /<(text|title|button|line|path|filter)\b/i)
    assert.match(templateSource, /fill="currentColor"/)
    assert.match(templateSource, /v-if="isMounted"/)
    assert.match(templateSource, /:role="decorative \? undefined : 'status'"/)
    assert.match(templateSource, /:aria-label="decorative \? undefined : ariaLabel"/)
    assert.match(templateSource, /:aria-hidden="decorative \? 'true' : undefined"/)
    assert.match(setupSource, /props\.visible\s*&&\s*props\.active/)
  })

  it('pauses on document.hidden and viewport exit, resumes without jump, and cleans up on stop', () => {
    const harness = createBrowserEnv()
    const frames = []
    const controller = loaderModule.createSphereMotionController({
      onFrame: (elapsedMs) => frames.push(elapsedMs),
      env: harness.env,
    })
    const hostElement = { nodeName: 'SPAN' }

    controller.start(hostElement)
    assert.deepEqual(frames, [0])
    assert.equal(controller.isAnimating(), true)
    assert.equal(harness.rafCallbacks.size, 1)
    assert.equal(harness.observers.length, 1)
    assert.deepEqual(harness.observers[0].observed, [hostElement])

    assert.equal(harness.flushNextFrame(1000), true)
    assert.equal(harness.flushNextFrame(1016), true)
    assert.equal(harness.flushNextFrame(1032), true)
    assert.equal(controller.getElapsedMs(), 32)

    harness.setHidden(true)
    assert.equal(controller.isAnimating(), false)
    assert.equal(harness.rafCallbacks.size, 0)
    assert.ok(harness.cancelledIds.length >= 1)

    harness.setHidden(false)
    assert.equal(controller.isAnimating(), true)
    assert.equal(harness.flushNextFrame(31032), true)
    assert.equal(controller.getElapsedMs(), 32)
    assert.equal(harness.flushNextFrame(31048), true)
    assert.equal(controller.getElapsedMs(), 48)

    harness.observers[0].emit(false)
    assert.equal(controller.isAnimating(), false)
    assert.equal(harness.rafCallbacks.size, 0)

    harness.observers[0].emit(true)
    assert.equal(controller.isAnimating(), true)
    assert.equal(harness.flushNextFrame(46048), true)
    assert.equal(controller.getElapsedMs(), 48)
    assert.equal(harness.flushNextFrame(46064), true)
    assert.equal(controller.getElapsedMs(), 64)

    controller.stop()
    assert.equal(controller.isAnimating(), false)
    assert.equal(harness.rafCallbacks.size, 0)
    assert.equal(harness.visibilityListeners.size, 0)
    assert.equal(harness.mediaListeners.size, 0)
    assert.equal(harness.observers[0].disconnected, true)
  })

  it('keeps a static depth-shaded initial frame under prefers-reduced-motion and responds to changes', () => {
    const harness = createBrowserEnv({ reducedMotion: true })
    const frames = []
    const controller = loaderModule.createSphereMotionController({
      onFrame: (elapsedMs) => frames.push(elapsedMs),
      env: harness.env,
    })

    controller.start({ nodeName: 'SPAN' })
    assert.deepEqual(frames, [0])
    assert.equal(controller.isAnimating(), false)
    assert.equal(harness.rafCallbacks.size, 0)

    const initialDots = loaderModule.projectSpherePoints(frames[0])
    assert.equal(initialDots.length, 28)
    assert.ok(initialDots[27].r > initialDots[0].r)
    assert.ok(initialDots[27].opacity > initialDots[0].opacity)

    harness.setReducedMotion(false)
    assert.equal(controller.isAnimating(), true)
    assert.equal(harness.flushNextFrame(500), true)
    assert.equal(harness.flushNextFrame(520), true)
    assert.equal(controller.getElapsedMs(), 20)

    harness.setReducedMotion(true)
    assert.equal(controller.isAnimating(), false)
    assert.equal(harness.rafCallbacks.size, 0)

    controller.stop()
    assert.equal(harness.visibilityListeners.size, 0)
    assert.equal(harness.mediaListeners.size, 0)
    assert.equal(harness.observers[0].disconnected, true)
  })
})
