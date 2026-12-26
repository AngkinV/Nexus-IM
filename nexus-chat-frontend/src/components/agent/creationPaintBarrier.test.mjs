import assert from 'node:assert/strict'
import { test } from 'node:test'
import { creationPaintBarrier } from './creationPaintBarrier.mjs'

function fakeBrowser({ hidden = false, frameDuration = 8, firstFrameDelay = frameDuration } = {}) {
  let now = 0, frameCount = 0
  const listeners = new Map()
  const document = {
    hidden,
    addEventListener(type, listener) { (listeners.get(type) || listeners.set(type, new Set()).get(type)).add(listener) },
    removeEventListener(type, listener) { listeners.get(type)?.delete(listener) }
  }
  return {
    performance: { now: () => now }, document,
    requestAnimationFrame(callback) {
      const id = ++frameCount
      setImmediate(() => { now += id === 1 ? firstFrameDelay : frameDuration; callback(now) })
      return id
    },
    cancelAnimationFrame() {},
    setTimeout(callback, delay) {
      now += delay
      return setImmediate(callback)
    },
    clearTimeout(id) { clearImmediate(id) },
    revealDocument() { document.hidden = false; for (const listener of listeners.get('visibilitychange') || []) listener() },
    get frameCount() { return frameCount }, get now() { return now },
    get visibilityListeners() { return listeners.get('visibilitychange')?.size || 0 }
  }
}

test('creation barrier observes two actual animation frames before revealing', async () => {
  const env = fakeBrowser()
  const barrier = creationPaintBarrier({ env, minimum: 0 })
  await barrier.painted()
  assert.equal(env.frameCount, 2)
  assert.equal(env.now, 16)
})

test('fast success and failure both respect the same minimum overlay duration', async () => {
  for (const outcome of ['success', 'failure']) {
    const env = fakeBrowser({ frameDuration: 5 })
    const barrier = creationPaintBarrier({ env, minimum: 25 })
    await barrier.painted()
    if (outcome === 'failure') {
      try { throw new Error('synthetic request failure') } catch { await barrier.reveal() }
    } else await barrier.reveal()
    assert.ok(env.now >= 25, `${outcome} waited ${env.now}ms`)
    assert.equal(env.frameCount, 4)
  }
})

test('minimum visible duration starts after the first paint opportunity, including a delayed first frame', async () => {
  const env = fakeBrowser({ frameDuration: 16, firstFrameDelay: 300 })
  const barrier = creationPaintBarrier({ env })
  await barrier.painted()
  const firstVisibleFrameAt = 300
  assert.equal(env.now, 316)
  await barrier.reveal()
  assert.ok(env.now - firstVisibleFrameAt >= 200, `visible for ${env.now - firstVisibleFrameAt}ms`)
})

test('hidden page pauses creation paint until it becomes visible', async () => {
  const env = fakeBrowser({ hidden: true })
  const barrier = creationPaintBarrier({ env, minimum: 0 })
  const pending = barrier.painted()
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(env.frameCount, 0)
  assert.equal(env.visibilityListeners, 1)
  env.revealDocument()
  await pending
  assert.equal(env.frameCount, 2)
  assert.equal(env.visibilityListeners, 0)
})

test('navigation abort rejects before a later frame can claim paint readiness', async () => {
  const env = fakeBrowser()
  const controller = new AbortController()
  const barrier = creationPaintBarrier({ env, signal: controller.signal, minimum: 0 })
  controller.abort()
  await assert.rejects(barrier.painted(), { name: 'AbortError' })
  await assert.rejects(barrier.reveal(), { name: 'AbortError' })
  assert.equal(env.frameCount, 0)
})
