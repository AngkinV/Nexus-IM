import test from 'node:test'
import assert from 'node:assert/strict'
import { effectScope, nextTick, ref } from 'vue'
import { usePortraitImages } from './usePortraitImages.js'
import { characterPortrait } from '../components/companion/rolePortrait.js'

const backend = 'https://synthetic.invalid'
const first = '/api/companion/user-assets/file/portrait/00000000-0000-0000-0000-000000000001'
const second = '/api/companion/user-assets/file/portrait/00000000-0000-0000-0000-000000000002'
const tick = async () => { await nextTick(); await new Promise(resolve => setImmediate(resolve)); await nextTick() }
const portraitBytes = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64')
const response = () => new Response(new Blob([portraitBytes], { type: 'image/png' }))

function fixture(t, initial = [first], account = [7, 'synthetic-session-a', 0]) {
  const requests = [], created = [], revoked = []
  const create = URL.createObjectURL.bind(URL), revoke = URL.revokeObjectURL.bind(URL)
  t.mock.method(URL, 'createObjectURL', blob => {
    const url = create(blob)
    created.push({ url, blob })
    return url
  })
  t.mock.method(URL, 'revokeObjectURL', url => { revoked.push(url); revoke(url) })
  t.mock.method(globalThis, 'fetch', (url, options) => {
    const flight = Promise.withResolvers()
    requests.push({ url, options, ...flight })
    return flight.promise
  })
  const sources = ref(initial), identity = ref(account), scope = effectScope()
  const images = scope.run(() => usePortraitImages({
    getSources: () => sources.value,
    getIdentity: () => identity.value,
    serverBase: backend
  }))
  t.after(() => scope.stop())
  return { sources, identity, scope, images, requests, created, revoked }
}

test('portrait sources discard legacy and external URLs; private images share authenticated Blob bytes', async t => {
  const legacy = '/portraits/portrait-1.svg', external = `https://external.invalid${first}`
  const v = fixture(t, [first, first, legacy, external].map(portraitUrl => characterPortrait({ portraitUrl })).filter(Boolean))
  assert.equal(v.requests.length, 1)
  assert.equal(v.requests[0].url, backend + first)
  assert.deepEqual(v.requests[0].options.headers, { Authorization: 'Bearer synthetic-session-a' })
  assert.equal(v.requests[0].options.credentials, 'omit')
  assert.equal(v.requests[0].options.redirect, 'error')
  assert.equal(v.requests[0].options.cache, 'no-store')
  assert.equal(v.images.value.get(first).url, null)
  assert.equal(v.images.value.size, 1)
  assert.equal(v.images.value.has(legacy), false)
  assert.equal(v.images.value.has(external), false)
  v.requests[0].resolve(response())
  await tick()
  assert.match(v.images.value.get(first).url, /^blob:/)
  assert.deepEqual(Buffer.from(await v.created[0].blob.arrayBuffer()), portraitBytes)
  v.scope.stop()
  assert.deepEqual(v.revoked, [v.created[0].url])
  assert.equal(v.images.value.size, 0)
})

test('source changes abort old requests and reject late success, late failure and A to B to A responses', async t => {
  const v = fixture(t), old = v.images.value.get(first)
  v.sources.value = [second]
  assert.equal(v.requests[0].options.signal.aborted, true)
  v.sources.value = [first]
  assert.equal(v.requests[1].options.signal.aborted, true)
  assert.equal(v.requests.length, 3)
  v.requests[0].resolve(response())
  v.requests[1].reject(new Error('late source failure'))
  await tick()
  assert.equal(v.created.length, 0)
  assert.equal(v.images.value.get(first).url, null)
  assert.equal(v.images.value.get(first).failed, false)
  v.requests[2].resolve(response())
  await tick()
  const current = v.images.value.get(first).url
  old.onError()
  assert.equal(v.images.value.get(first).url, current)
  assert.equal(v.images.value.get(first).failed, false)
  v.sources.value = []
  assert.deepEqual(v.revoked, [current])
  assert.equal(v.images.value.size, 0)
})

test('account, epoch and token changes revoke old URLs even when the source stays the same', async t => {
  const v = fixture(t)
  v.requests[0].resolve(response())
  await tick()
  const old = v.images.value.get(first)
  v.identity.value = [8, 'synthetic-session-b', 1]
  assert.deepEqual(v.revoked, [old.url])
  assert.equal(v.images.value.get(first).url, null)
  assert.deepEqual(v.requests[1].options.headers, { Authorization: 'Bearer synthetic-session-b' })
  v.identity.value = [7, 'synthetic-session-a', 2]
  assert.equal(v.requests[1].options.signal.aborted, true)
  v.requests[1].resolve(response())
  await tick()
  assert.equal(v.created.length, 1)
  v.requests[2].resolve(response())
  await tick()
  const returned = v.images.value.get(first).url
  old.onError()
  assert.equal(v.images.value.get(first).url, returned)
  v.identity.value = [7, 'synthetic-session-refreshed', 2]
  assert.deepEqual(v.revoked, [old.url, returned])
  assert.deepEqual(v.requests[3].options.headers, { Authorization: 'Bearer synthetic-session-refreshed' })
  v.requests[3].resolve(response())
  await tick()
  const refreshed = v.images.value.get(first).url
  v.identity.value = [null, null, 3]
  assert.deepEqual(v.revoked, [old.url, returned, refreshed])
  assert.equal(v.requests.length, 4)
  assert.equal(v.images.value.get(first).url, null)
  assert.equal(v.images.value.get(first).failed, true)
})

test('a private portrait without an owner or token never becomes a bare image URL', async t => {
  for (const account of [[null, 'synthetic-session-a', 0], [7, null, 0]]) {
    await t.test(String(account[0]), async child => {
      const v = fixture(child, [first], account)
      assert.equal(v.requests.length, 0)
      assert.equal(v.images.value.get(first).url, null)
      assert.equal(v.images.value.get(first).failed, true)
    })
  }
})

test('source changes and unmount while reading the Blob discard the delayed body', async t => {
  for (const change of ['source', 'unmount']) {
    await t.test(change, async child => {
      const v = fixture(child), body = Promise.withResolvers()
      v.requests[0].resolve(new Response(new ReadableStream({ start: controller => body.resolve(controller) })))
      const stream = await body.promise
      await tick()
      change === 'source' ? v.sources.value = [second] : v.scope.stop()
      assert.equal(v.requests[0].options.signal.aborted, true)
      stream.enqueue(portraitBytes)
      stream.close()
      await tick()
      assert.equal(v.created.length, 0)
      assert.equal(v.images.value.has(first), false)
    })
  }
})

test('HTTP, fetch and body failures remain failed without allocating or exposing a URL', async t => {
  for (const failure of ['http', 'fetch', 'body']) {
    await t.test(failure, async child => {
      const v = fixture(child)
      if (failure === 'fetch') v.requests[0].reject(new Error('transport failed'))
      if (failure === 'http') v.requests[0].resolve(new Response('', { status: 403 }))
      if (failure === 'body') v.requests[0].resolve(new Response(new ReadableStream({ start: controller => controller.error(new Error('body failed')) })))
      await tick()
      assert.equal(v.images.value.get(first).url, null)
      assert.equal(v.images.value.get(first).failed, true)
      assert.equal(v.created.length, 0)
    })
  }
})

test('image decode failure revokes only its own Blob once and leaves other thumbnails loaded', async t => {
  const v = fixture(t, [first, second])
  for (const request of v.requests) request.resolve(response())
  await tick()
  const broken = v.images.value.get(first), other = v.images.value.get(second).url, url = broken.url
  broken.onError()
  broken.onError()
  assert.equal(broken.url, null)
  assert.equal(broken.failed, true)
  assert.equal(v.images.value.get(second).url, other)
  assert.deepEqual(v.revoked, [url])
  v.scope.stop()
  broken.onError()
  assert.deepEqual(v.revoked, [url, other])
})
