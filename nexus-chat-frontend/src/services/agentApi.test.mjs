import { after, before, test } from 'node:test'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'

let server, streamAgentChat
const oldStorage = globalThis.localStorage
const oldFetch = globalThis.fetch
const sse = { headers: { 'Content-Type': 'text/event-stream; charset=utf-8' } }
before(async () => {
  globalThis.localStorage = { getItem: key => key === 'token' ? 'test-token' : null }
  server = await createServer({ cacheDir: process.env.NEXUS_TEST_CACHE_DIR, configFile: false, optimizeDeps: { noDiscovery: true },
    root: fileURLToPath(new URL('../../', import.meta.url)),
    resolve: { alias: { '@': fileURLToPath(new URL('../', import.meta.url)) } },
    server: { ws: false, middlewareMode: true, hmr: false, watch: null }, logLevel: 'error' })
  ;({ streamAgentChat } = await server.ssrLoadModule('/src/services/agentApi.js'))
})
after(async () => { await server?.close(); globalThis.localStorage = oldStorage; globalThis.fetch = oldFetch })

function listen() {
  const events = [], deltas = [], errors = [], finishes = [], closes = []
  const stream = streamAgentChat('session/1', { input: 'question' }, {
    onEvent: event => events.push(event), onDelta: data => deltas.push(data),
    onError: error => errors.push(error), onDone: data => finishes.push(data), onClose: close => closes.push(close)
  })
  return { ...stream, events, deltas, errors, finishes, closes }
}

test('one event per frame across CRLF, UTF-8 and JSON data line boundaries', async () => {
  const bytes = new TextEncoder().encode(': keepalive\r\n\r\nevent: delta\r\nid: 7\r\ndata: {"text":\r\ndata: "你好"}\r\n\r\nevent: extra\ndata: {"value":1}\n\nevent: done\ndata:{"finishReason":"stop"}\n\n')
  globalThis.fetch = async (url, options) => {
    assert.match(url, /sessions\/session%2F1\/chat\/stream$/)
    assert.equal(options.headers.Authorization, 'Bearer test-token')
    assert.equal(JSON.parse(options.body).input, 'question')
    return new Response(new ReadableStream({ start(controller) {
      for (const byte of bytes) controller.enqueue(Uint8Array.of(byte))
      controller.close()
    } }), sse)
  }
  const stream = listen()
  await stream.done
  assert.deepEqual(stream.events.map(e => e.name), ['delta', 'extra', 'done'])
  assert.deepEqual(stream.events[0], { name: 'delta', data: { text: '你好' }, id: '7' })
  assert.deepEqual(stream.deltas, [{ text: '你好' }])
  assert.deepEqual(stream.finishes, [{ finishReason: 'stop' }])
  assert.equal(stream.closes[0].completed, true)
  assert.deepEqual(stream.errors, [])
})

for (const [label, response, code] of [
  ['non-SSE success', () => new Response('event: done\ndata: {"finishReason":"stop"}\n\n', { headers: { 'Content-Type': 'text/plain' } }), 'STREAM_CONTENT_TYPE'],
  ['invalid JSON', () => new Response('event: delta\ndata: broken\n\nevent: done\ndata: {"finishReason":"stop"}\n\n', sse), 'STREAM_INVALID_FRAME'],
  ['non-object payload', () => new Response('event: done\ndata: null\n\n', sse), 'STREAM_INVALID_FRAME'],
  ['EOF before done', () => new Response('event: delta\ndata: {"text":"part"}\n\n', sse), 'STREAM_INCOMPLETE'],
  ['unterminated done frame', () => new Response('event: done\ndata: {"finishReason":"stop"}\n', sse), 'STREAM_INCOMPLETE'],
  ['HTTP rejection', () => Response.json({ code: 'DENIED', message: 'not owner' }, { status: 403 }), 'DENIED']
]) {
  test(`${label} is not a completed stream`, async () => {
    globalThis.fetch = async () => response()
    const stream = listen()
    await stream.done
    assert.deepEqual(stream.finishes, [])
    assert.deepEqual(stream.errors.map(e => e.code), [code])
    assert.equal(stream.closes.length, 1)
    assert.equal(stream.closes[0].completed, false)
  })
}

test('cancels the pending POST without emitting a spurious transport error or done', async () => {
  let signal
  globalThis.fetch = (_url, options) => new Promise((_resolve, reject) => {
    signal = options.signal
    signal.addEventListener('abort', () => reject(signal.reason), { once: true })
  })
  const stream = listen()
  stream.cancel()
  await stream.done
  assert.equal(signal.aborted, true)
  assert.deepEqual(stream.events, [])
  assert.deepEqual(stream.errors, [])
  assert.equal(stream.closes.length, 1)
  assert.equal(stream.closes[0].cancelled, true)
})

// D READ SOURCE_ONLY / NOT RUN: real streamAgentChat module with fake HTTP bytes, no model/server/browser.
test('READ keeps the fixed consent run/body and captured Authorization, forwards one metadata frame without granting completion', async () => {
  const controller = new AbortController(), events = [], closes = [], runId = 'run_read_transport_001'
  const payload = { operationType: 'CHAT_SUMMARY', summarySource: 'READ_WATERMARK', chatContext: { chatId: 7 },
    runId, expectedBindingVersion: 1, providerId: 42, options: { visibility: 'PRIVATE_ONLY', collaborationEnabled: false, webSearchEnabled: false } }
  globalThis.fetch = async (url, options) => {
    assert.match(url, /\/agent\/sessions\/session%2F1\/chat\/stream$/)
    assert.equal(options.headers.Authorization, 'Bearer captured-read-token')
    assert.deepEqual(JSON.parse(options.body), payload); assert.equal(options.signal.aborted, false)
    const frame = `event: summary_context\ndata: ${JSON.stringify({ runId, summaryContext: { origin: 'READ_WATERMARK' } })}\n\n`
    return new Response(frame + `event: done\ndata: ${JSON.stringify({ runId, finishReason: 'stop' })}\n\n`, sse)
  }
  const stream = streamAgentChat('session/1', payload, { onEvent: frame => events.push(frame), onClose: close => closes.push(close) },
    { token: 'captured-read-token', signal: controller.signal })
  globalThis.localStorage = { getItem: () => 'different-account-token' }
  try {
    await stream.done
    assert.deepEqual(events.map(frame => frame.name), ['summary_context', 'done'])
    assert.deepEqual(events[0].data, { runId, summaryContext: { origin: 'READ_WATERMARK' } })
    assert.deepEqual(closes, [{ completed: true, cancelled: false }])
    // Transport completion is NOT pure READ validation/ready. Full DTO/Scope/run/receipt/hash are required by the real SFC tests.
  } finally { globalThis.localStorage = { getItem: key => key === 'token' ? 'test-token' : null } }
})

test('READ captured signal cancelled before dispatch makes zero POST and cannot create a metadata/done receipt', async () => {
  let posts = 0
  globalThis.fetch = async () => { posts++; throw new Error('An already-cancelled gesture must never POST') }
  const controller = new AbortController(), events = [], closes = []
  controller.abort()
  const stream = streamAgentChat('owned_read_sid', { operationType: 'CHAT_SUMMARY', summarySource: 'READ_WATERMARK' },
    { onEvent: frame => events.push(frame), onClose: close => closes.push(close) }, { token: 'captured-read-token', signal: controller.signal })
  await stream.done
  assert.equal(posts, 0); assert.deepEqual(events, []); assert.deepEqual(closes, [{ completed: false, cancelled: true }])
})

test('READ parent signal cancels the actual pending POST without a retry, error receipt or late model dispatch', async () => {
  let signal, posts = 0
  globalThis.fetch = (_url, options) => new Promise((_resolve, reject) => {
    posts++; signal = options.signal
    signal.addEventListener('abort', () => reject(signal.reason), { once: true })
  })
  const controller = new AbortController(), events = [], errors = [], closes = []
  const stream = streamAgentChat('owned_read_sid', { operationType: 'CHAT_SUMMARY', summarySource: 'READ_WATERMARK' },
    { onEvent: frame => events.push(frame), onError: error => errors.push(error), onClose: close => closes.push(close) },
    { token: 'captured-read-token', signal: controller.signal })
  controller.abort(); await stream.done
  assert.equal(posts, 1); assert.equal(signal.aborted, true); assert.deepEqual(events, []); assert.deepEqual(errors, [])
  assert.deepEqual(closes, [{ completed: false, cancelled: true }])
})
