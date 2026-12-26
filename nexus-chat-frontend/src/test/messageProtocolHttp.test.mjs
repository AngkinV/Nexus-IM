import test, { afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { AxiosHeaders } from 'axios'

// SOURCE ONLY / NOT RUN. Load only the real interceptor prefix with local module-boundary stubs.
// AxiosHeaders is real; no install, HTTP adapter, Vue/store implementation, browser/network or application boot.
const source = await readFile(new URL('../services/api.js', import.meta.url), 'utf8')
const end = source.indexOf('// Auth API')
assert.ok(end > 0)
const prefix = source.slice(0, end).replace(/^import .*$/gm, '')
const savedStorage = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
const savedLocation = Object.getOwnPropertyDescriptor(globalThis, 'location')
let sequence = 0

afterEach(() => {
    if (savedStorage) Object.defineProperty(globalThis, 'localStorage', savedStorage)
    else delete globalThis.localStorage
    if (savedLocation) Object.defineProperty(globalThis, 'location', savedLocation)
    else delete globalThis.location
})

async function fixture(apiBase = 'http://127.0.0.1:8080/api') {
    const f = { captures: 0, storeCalls: 0, expired: false, expirations: 0, navigations: 0 }
    Object.defineProperty(globalThis, 'location', { configurable: true, value: { href: 'https://nexus.test/chat' } })
    Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: {
        getItem: key => key === 'token' ? 'fixture-token' : key === 'user' ? '{"id":7}' : null
    } })
    const session = { owner: 7, token: 'fixture-token' }
    const store = {
        captureSession() { f.captures++; return session },
        expireSession() { f.expirations++; return true }
    }
    const client = { interceptors: {
        request: { use(handler) { f.request = handler } },
        response: { use(ok, rejected) { f.rejected = rejected } }
    } }
    const bindings = {
        axios: { create: () => client, CanceledError: class extends Error {} },
        API_BASE_URL: apiBase, SERVER_BASE_URL: apiBase.replace(/\/api\/?$/, ''),
        isKnownExpiredJwt: () => f.expired,
        isPublicAuthRequest: url => /\/auth\/(?:login|register|recovery-policy)$/.test(String(url || '')),
        failureBelongsToSession: error => error.response?.status === 401,
        navigateToLogin: () => { f.navigations++ },
        useUserStore: () => { f.storeCalls++; return store },
        rememberSignOut: () => {}
    }
    const key = `__nexus_http_protocol_fixture_${++sequence}`
    globalThis[key] = bindings
    const prelude = `const { axios, API_BASE_URL, SERVER_BASE_URL, isKnownExpiredJwt, isPublicAuthRequest,
        failureBelongsToSession, navigateToLogin, useUserStore, rememberSignOut } = globalThis[${JSON.stringify(key)}];\n`
    try {
        f.module = await import(`data:text/javascript;base64,${Buffer.from(prelude + prefix).toString('base64')}`)
    } finally { delete globalThis[key] }
    return f
}

test('own relative/absolute HTTP requests declare exactly one typed format and keep JWT/session guards', async () => {
    const f = await fixture()
    for (const config of [
        { url: '/messages/chat/10' },
        { url: 'sync/delta', baseURL: 'http://127.0.0.1:8080/api/' },
        { url: 'http://127.0.0.1:8080/api/messages/chat/10/window' },
        { url: 'http://127.0.0.1:8080/api/sync/delta', baseURL: 'https://outside.test/api' }
    ]) {
        config.headers = { 'x-nexus-message-protocol': ['legacy-user', 'unknown'], 'X-Nexus-Message-Protocol': 'unknown' }
        const actual = f.request(config)
        assert.equal(actual, config)
        assert.equal(actual.headers[f.module.HTTP_MESSAGE_PROTOCOL_HEADER], 'typed-author-v1')
        assert.deepEqual(Object.keys(actual.headers).filter(name => name.toLowerCase() === 'x-nexus-message-protocol'),
            ['X-Nexus-Message-Protocol'])
        assert.equal(actual.headers.Authorization, 'Bearer fixture-token')
        assert.equal(actual._authSession.owner, 7)
    }
    assert.equal(f.captures, 4)
})

test('relative production API base uses current origin and preserves /api for leading-slash calls', async () => {
    const f = await fixture('/api')
    const config = { url: '/messages/chat/10', headers: {} }
    assert.equal(f.module.isOwnBackendHttpRequest(config), true)
    f.request(config)
    assert.equal(config.headers['X-Nexus-Message-Protocol'], 'typed-author-v1')
    assert.equal(config.headers.Authorization, 'Bearer fixture-token')
})

test('foreign host/port/base, protocol-relative URL and own-origin non-API paths never receive our declaration', async () => {
    const f = await fixture()
    for (const config of [
        { url: 'https://outside.test/api/messages/chat/10' },
        { url: '//outside.test/api/sync/delta' },
        { url: 'http://127.0.0.1:8081/api/messages/chat/10' },
        { url: '/messages/chat/10', baseURL: 'https://outside.test/api' },
        { url: 'http://127.0.0.1:8080/uploads/file' },
        { url: 'http://127.0.0.1:8080/apifake/messages' },
        { url: 'http://127.0.0.1:8080/api/%2e%2e/uploads/file' },
        { url: 'file:///tmp/not-a-backend' }
    ]) {
        config.headers = { 'x-nexus-message-protocol': 'typed-author-v1', 'X-Nexus-Message-Protocol': 'TYPED_AUTHOR_V1' }
        config._authSession = { owner: 7 }
        assert.equal(f.module.isOwnBackendHttpRequest(config), false)
        f.request(config)
        assert.equal(Object.keys(config.headers).some(name => name.toLowerCase() === 'x-nexus-message-protocol'), false)
        assert.equal(config.headers.Authorization, undefined)
        assert.equal(config._authSession, undefined)
    }
    assert.equal(f.captures, 0)
    assert.equal(f.storeCalls, 0)
})

test('own public-auth requests declare format without injecting authentication or reading the store', async () => {
    const f = await fixture()
    const config = { url: '/auth/login', headers: {} }
    f.request(config)
    assert.equal(config.headers['X-Nexus-Message-Protocol'], 'typed-author-v1')
    assert.equal(config.headers.Authorization, undefined)
    assert.equal(config._authSession, undefined)
    assert.equal(f.captures, 0)
})

test('expired-token and settings-owner cancellation remain real interceptor errors, not successful reads', async () => {
    const f = await fixture()
    f.expired = true
    assert.throws(() => f.request({ url: '/sync/delta', headers: {} }), /Session expired/)
    assert.equal(f.expirations, 1)
    assert.equal(f.navigations, 1)
    f.expired = false
    assert.throws(() => f.request({ url: '/users/7/preferences', headers: {},
        _settingsSession: 'different-token', _settingsOwner: 7 }), /Account changed/)
})

test('426/400 responses stay rejected without logout, fake empty data, receipts or cursor handling', async () => {
    const f = await fixture()
    const config = f.request({ url: '/sync/delta', headers: {} })
    for (const status of [426, 400]) {
        const error = { config, response: { status, headers: { upgrade: 'typed-author-v1' } } }
        await assert.rejects(f.rejected(error), actual => actual === error)
    }
    assert.equal(f.expirations, 0)
    assert.equal(f.navigations, 0)
    assert.equal(f.captures, 1)
})

const headerFactories = [headers => ({ ...headers }), headers => new AxiosHeaders(headers)]
const clientHeaderNames = new Set(['authorization', 'x-nexus-message-protocol'])

function headerValue(headers, name) {
    if (typeof headers.get === 'function') return headers.get(name) ?? undefined
    const key = Object.keys(headers).find(key => key.toLowerCase() === name.toLowerCase())
    return key === undefined ? undefined : headers[key]
}

function assertNoRetainedClientState(config) {
    assert.deepEqual(Object.keys(config.headers).filter(name => clientHeaderNames.has(name.toLowerCase())), [])
    assert.equal(headerValue(config.headers, 'Authorization'), undefined)
    assert.equal(headerValue(config.headers, 'X-Nexus-Message-Protocol'), undefined)
    assert.equal(Object.hasOwn(config, '_authSession'), false)
}

test('same own config reused for a foreign URL or another API base loses prior JWT/cap/session, not other headers', async () => {
    for (const makeHeaders of headerFactories) {
        for (const target of [
            { url: 'https://outside.test/api/sync/delta' },
            { url: '//outside.test/api/sync/delta' },
            { url: '/sync/delta', baseURL: 'https://outside.test/api' },
            { url: '/sync/delta', baseURL: 'http://127.0.0.1:8080/other-api' }
        ]) {
            const f = await fixture()
            const config = { url: '/messages/chat/10', headers: makeHeaders({
                Accept: 'application/json', 'Content-Type': 'application/json', 'X-Trace-Id': 'retained-trace'
            }) }
            const headers = config.headers
            assert.equal(f.request(config), config)
            assert.equal(headerValue(headers, 'Authorization'), 'Bearer fixture-token')
            assert.equal(headerValue(headers, 'X-Nexus-Message-Protocol'), 'typed-author-v1')
            assert.equal(config._authSession.owner, 7)
            assert.equal(f.captures, 1)
            assert.equal(f.storeCalls, 1)

            Object.assign(config, target)
            f.expired = true // The foreign early return must not re-enter our token/session guards.
            assert.equal(f.module.isOwnBackendHttpRequest(config), false)
            assert.equal(f.request(config), config)
            assert.equal(config.headers, headers)
            assertNoRetainedClientState(config)
            assert.equal(headerValue(headers, 'Accept'), 'application/json')
            assert.equal(headerValue(headers, 'Content-Type'), 'application/json')
            assert.equal(headerValue(headers, 'X-Trace-Id'), 'retained-trace')
            assert.equal(f.captures, 1)
            assert.equal(f.storeCalls, 1)
            assert.equal(f.expirations, 0)
            assert.equal(f.navigations, 0)
            const failure = { config, response: { status: 401 } }
            await assert.rejects(f.rejected(failure), actual => actual === failure)
            assert.equal(f.expirations, 0)
            assert.equal(f.storeCalls, 1)
            assert.equal(f.navigations, 0)

            config.url = '/messages/chat/10'
            delete config.baseURL
            f.expired = false
            assert.equal(f.request(config), config)
            assert.equal(config.headers, headers)
            assert.equal(headerValue(headers, 'Authorization'), 'Bearer fixture-token')
            assert.equal(headerValue(headers, 'X-Nexus-Message-Protocol'), 'typed-author-v1')
            assert.equal(config._authSession.owner, 7)
            assert.equal(headerValue(headers, 'X-Trace-Id'), 'retained-trace')
            assert.equal(f.captures, 2)
            assert.equal(f.storeCalls, 2)
        }
    }
})

test('foreign reuse removes every retained casing variant on plain objects and real AxiosHeaders', async () => {
    for (const makeHeaders of headerFactories) {
        const f = await fixture()
        const config = { url: '/sync/delta', headers: makeHeaders({
            Accept: 'application/json', 'X-Trace-Id': 'retained-trace', 'X-Session-Label': 'unrelated-header'
        }) }
        const headers = config.headers
        assert.equal(f.request(config), config)
        assert.equal(headerValue(headers, 'Authorization'), 'Bearer fixture-token')
        assert.equal(headerValue(headers, 'X-Nexus-Message-Protocol'), 'typed-author-v1')
        assert.equal(config._authSession.owner, 7)
        Object.assign(headers, {
            authorization: 'Bearer fixture-token', AUTHORIZATION: 'Bearer fixture-token',
            aUtHoRiZaTiOn: 'Bearer fixture-token', 'x-nexus-message-protocol': 'typed-author-v1',
            'X-NEXUS-MESSAGE-PROTOCOL': 'typed-author-v1', 'x-NeXuS-mEsSaGe-PrOtOcOl': 'typed-author-v1'
        })
        assert.ok(Object.hasOwn(headers, 'authorization'))
        assert.ok(Object.hasOwn(headers, 'AUTHORIZATION'))
        assert.ok(Object.hasOwn(headers, 'x-NeXuS-mEsSaGe-PrOtOcOl'))
        const retained = Object.fromEntries(Object.entries(headers).filter(([name]) => !clientHeaderNames.has(name.toLowerCase())))
        config.url = 'https://outside.test/api/sync/delta'
        assert.equal(f.request(config), config)
        assert.equal(config.headers, headers)
        assertNoRetainedClientState(config)
        assert.deepEqual(Object.fromEntries(Object.entries(headers)), retained)
        assert.equal(headerValue(headers, 'X-Session-Label'), 'unrelated-header')
        assert.equal(f.captures, 1)
        assert.equal(f.storeCalls, 1)
        assert.equal(f.expirations, 0)
    }
})

test('a saved own config wrapped in native Headers also loses its actual wire entries before foreign reuse', async () => {
    const f = await fixture()
    const config = { url: '/sync/delta', headers: { Accept: 'application/json', 'X-Trace-Id': 'retained-trace' } }
    assert.equal(f.request(config), config)
    assert.equal(config._authSession.owner, 7)
    const headers = new Headers(config.headers)
    assert.equal(headers.get('AUTHORIZATION'), 'Bearer fixture-token')
    assert.equal(headers.get('x-nexus-message-protocol'), 'typed-author-v1')
    const retained = Object.fromEntries([...headers.entries()].filter(([name]) => !clientHeaderNames.has(name)))
    config.headers = headers
    config.url = 'https://outside.test/api/sync/delta'
    assert.equal(f.request(config), config)
    assert.equal(config.headers, headers)
    assertNoRetainedClientState(config)
    assert.equal(headers.has('authorization'), false)
    assert.equal(headers.has('X-Nexus-Message-Protocol'), false)
    assert.deepEqual(Object.fromEntries(headers.entries()), retained)
    assert.equal(f.captures, 1)
    assert.equal(f.storeCalls, 1)
    assert.equal(f.expirations, 0)
})

test('own and public-auth plain/AxiosHeaders requests keep typed format and the original authentication guards', async () => {
    for (const makeHeaders of headerFactories) {
        const f = await fixture()
        f.expired = true
        const publicConfig = { url: '/auth/login', headers: makeHeaders({
            'x-nexus-message-protocol': 'legacy-user', Accept: 'application/json', 'X-Trace-Id': 'public-trace'
        }) }
        const publicHeaders = publicConfig.headers
        assert.equal(f.request(publicConfig), publicConfig)
        assert.equal(publicConfig.headers, publicHeaders)
        assert.equal(headerValue(publicHeaders, 'X-Nexus-Message-Protocol'), 'typed-author-v1')
        assert.deepEqual(Object.keys(publicHeaders).filter(name => name.toLowerCase() === 'x-nexus-message-protocol'),
            ['X-Nexus-Message-Protocol'])
        assert.equal(headerValue(publicHeaders, 'Authorization'), undefined)
        assert.equal(Object.hasOwn(publicConfig, '_authSession'), false)
        assert.equal(headerValue(publicHeaders, 'Accept'), 'application/json')
        assert.equal(headerValue(publicHeaders, 'X-Trace-Id'), 'public-trace')
        assert.equal(f.captures, 0)
        assert.equal(f.storeCalls, 0)
        assert.equal(f.expirations, 0)
        assert.equal(f.navigations, 0)

        f.expired = false
        const ownConfig = { url: '/sync/delta', headers: makeHeaders({
            'x-nexus-message-protocol': 'unknown', Accept: 'application/json', 'X-Trace-Id': 'own-trace'
        }) }
        const ownHeaders = ownConfig.headers
        assert.equal(f.request(ownConfig), ownConfig)
        assert.equal(ownConfig.headers, ownHeaders)
        assert.equal(headerValue(ownHeaders, 'Authorization'), 'Bearer fixture-token')
        assert.equal(headerValue(ownHeaders, 'X-Nexus-Message-Protocol'), 'typed-author-v1')
        assert.equal(ownConfig._authSession.owner, 7)
        assert.equal(headerValue(ownHeaders, 'Accept'), 'application/json')
        assert.equal(headerValue(ownHeaders, 'X-Trace-Id'), 'own-trace')
        assert.equal(f.captures, 1)
        assert.equal(f.storeCalls, 1)
    }
})

// B2 SOURCE_ONLY / NOT RUN: actual agentAPI/interceptor/SSE code, local Axios and fetch boundaries only.
async function agentHttpFixture({ makeHeaders = headers => ({ ...headers }), frames = [], holdEOF = false } = {}) {
    const agentSource = await readFile(new URL('../services/agentApi.js', import.meta.url), 'utf8')
    const storage = new Map([['token', 'fixture-other-token'], ['user', '{"id":7}']]), requests = [], events = []
    const effects = { messages: 0, read: 0, unread: 0, watermarks: 0 }, localStorage = { getItem: key => storage.get(key) ?? null }
    let requestInterceptor, cancelled = 0, release, waiting
    const reading = new Promise(resolve => { waiting = resolve })
    const run = { sessionId: 'as_http_fixture', runId: 'run_http_fixture', operationType: 'CHAT_SUMMARY',
        summaryContext: { schemaVersion: 1, actorUserId: 7, sessionId: 'as_http_fixture', runId: 'run_http_fixture', chatId: 10,
            scopeKey: 'a'.repeat(64), bindingVersion: 1, authorizationVersion: 2, sessionGeneration: 1,
            anchor: { messageId: 101, sequenceNumber: 8, revision: 15, createdAt: '2026-12-18T10:00' },
            through: { messageId: 101, sequenceNumber: 8, revision: 15, createdAt: '2026-12-18T10:00' }, capturedAt: '2026-12-18T13:34:00.123456Z' },
        artifacts: [{ id: 'summary-run_http_fixture', runId: 'run_http_fixture', content: 'Synthetic HTTP field projection only' }] }
    const binding = { bindingVersion: 1, sessionGeneration: 1, selection: { targets: [{ type: 'group', id: 10 }],
        timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } } }
    const f = { requests, events, effects, storage, run, binding, reading, data: { runs: [run] } }
    const client = { interceptors: { request: { use: handler => { requestInterceptor = handler } } },
        async get(url, config = {}) {
            config.headers = makeHeaders(config.headers || {}); requestInterceptor(config)
            requests.push({ method: 'GET', url, config })
            if (f.failure) throw f.failure
            const data = url.endsWith('/scope') ? binding : url.endsWith('/runs') ? f.data
                : { sessionId: run.sessionId, boundChatId: 10, scope: binding }
            return { data: { code: 'OK', data } }
        }, async post(url, body, config) {
            config.headers = makeHeaders(config.headers || {}); requestInterceptor(config)
            requests.push({ method: 'POST', url, body, config }); return { data: { code: 'OK', data: {} } }
        } }
    const wire = frames.map(frame => `event: ${frame.name}\r\ndata: ${JSON.stringify(frame.data)}\r\n\r\n`).join('')
    const bytes = new TextEncoder().encode(wire), cuts = [0, 7, 31, bytes.length].filter((cut, index, all) => cut <= bytes.length && (index === 0 || cut > all[index - 1]))
    const chunks = cuts.slice(1).map((cut, index) => bytes.slice(cuts[index], cut))
    const reader = { async read() {
        if (chunks.length) return { done: false, value: chunks.shift() }
        if (holdEOF) { waiting(); return new Promise(resolve => { release = resolve }) }
        return { done: true }
    }, async cancel() { ++cancelled; release?.({ done: true }) }, releaseLock() {} }
    const fetch = async (url, init) => {
        requests.push({ method: 'STREAM', url, init })
        return { ok: true, headers: { get: () => 'text/event-stream; charset=utf-8' }, body: { getReader: () => reader } }
    }
    f.module = new Function('env', `const { axios, API_BASE_URL, i18n, HTTP_MESSAGE_PROTOCOL, HTTP_MESSAGE_PROTOCOL_HEADER, localStorage, fetch } = env;\n${agentSource.replace(/^import .*$/gm, '').replace(/^export /gm, '')}\nreturn { agentAPI, agentData, streamAgentChat, streamAgentMessageDraft };`)
        ({ axios: { create: () => client }, API_BASE_URL: '/api', i18n: { global: { t: key => key } },
            HTTP_MESSAGE_PROTOCOL: 'typed-author-v1', HTTP_MESSAGE_PROTOCOL_HEADER: 'X-Nexus-Message-Protocol', localStorage, fetch })
    f.config = { token: '{{SECRET_oydrgwhz}}', signal: new AbortController().signal }
    Object.defineProperty(f, 'cancelled', { get: () => cancelled })
    return f
}

test('B2 owned session/Scope/run/artifact reads keep captured Authorization on plain and AxiosHeaders and use only the existing GET fields', async () => {
    for (const makeHeaders of headerFactories) {
        const f = await agentHttpFixture({ makeHeaders }), api = f.module.agentAPI, sid = f.run.sessionId
        const session = f.module.agentData(await api.getSession(sid, f.config)), scope = f.module.agentData(await api.getScope(sid, f.config))
        assert.equal(session.sessionId, sid); assert.equal(session.boundChatId, 10); assert.deepEqual(session.scope, f.binding)
        assert.deepEqual(scope, f.binding); await api.listRuns(sid, f.config)
        const owned = await api.getRunArtifact(sid, f.run.runId, f.run.artifacts[0].id, f.config)
        assert.deepEqual(f.requests.map(request => request.url), [`/agent/sessions/${sid}`, `/agent/sessions/${sid}/scope`, `/agent/sessions/${sid}/runs`, `/agent/sessions/${sid}/runs`])
        assert.ok(f.requests.every(request => headerValue(request.config.headers, 'Authorization') === 'Bearer fixture-token'))
        assert.ok(f.requests.every(request => headerValue(request.config.headers, 'X-Nexus-Message-Protocol') === 'typed-author-v1' && request.config.signal === f.config.signal))
        assert.equal(owned.run, f.run); assert.equal(owned.artifact, f.run.artifacts[0]); assert.equal(owned.summaryContext, f.run.summaryContext)
        assert.equal(Object.hasOwn(owned.artifact, 'summaryContext'), false, 'the API does not invent an artifact context; the panel joins same-GET Java fields explicitly')
        assert.deepEqual(f.effects, { messages: 0, read: 0, unread: 0, watermarks: 0 })
        assert.equal(f.requests.some(request => /\/runs\/.+|\/artifacts\//.test(request.url)), false, 'no nonexistent single-run/artifact GET')
        assert.throws(() => api.listRuns(sid, { token: null }), { code: 'AUTH' })
    }
})

test('B2 real SSE dispatch preserves one Java metadata frame and captured chat/stream headers, without promoting metadata or delta to completion', async () => {
    const context = (await agentHttpFixture()).run.summaryContext
    const f = await agentHttpFixture({ frames: [{ name: 'summary_context', data: { runId: context.runId, summaryContext: context } },
        { name: 'delta', data: { runId: context.runId, text: 'Synthetic working text' } },
        { name: 'done', data: { runId: context.runId, finishReason: 'stop' } }] })
    let metadata = 0, completed = false, working = '', closed
    const stream = f.module.streamAgentChat(context.sessionId, { operationType: 'CHAT_SUMMARY', runId: context.runId, anchorMessageId: 101 }, {
        onEvent: frame => f.events.push(frame), onSummaryContext: data => {
            ++metadata; assert.equal(completed, false); assert.deepEqual(Object.keys(data), ['runId', 'summaryContext'])
            for (const field of ['attemptId', 'sequence', 'complete', 'summary', 'readWatermark']) assert.equal(Object.hasOwn(data, field), false)
        }, onDelta: data => { working += data.text; assert.equal(completed, false) },
        onDone: data => { assert.equal(data.finishReason, 'stop'); completed = true }, onClose: data => { closed = data }, onError: error => assert.fail(error.code)
    }, f.config)
    await stream.done
    assert.equal(metadata, 1); assert.equal(working, 'Synthetic working text'); assert.equal(completed, true)
    assert.deepEqual(f.events.map(frame => frame.name), ['summary_context', 'delta', 'done']); assert.deepEqual(closed, { completed: true, cancelled: false })
    const request = f.requests[0]
    assert.equal(request.url, `/api/agent/sessions/${context.sessionId}/chat/stream`); assert.equal(request.init.headers.Authorization, 'Bearer fixture-token')
    assert.equal(request.init.headers['X-Nexus-Message-Protocol'], 'typed-author-v1'); assert.equal(JSON.parse(request.init.body).anchorMessageId, 101)
    assert.deepEqual(f.effects, { messages: 0, read: 0, unread: 0, watermarks: 0 })
})

test('B2 metadata-only EOF is incomplete and actual stream cancellation closes the reader without a fake done/artifact/message event', async () => {
    for (const cancel of [false, true]) {
        const context = (await agentHttpFixture()).run.summaryContext
        const f = await agentHttpFixture({ frames: [{ name: 'summary_context', data: { runId: context.runId, summaryContext: context } }], holdEOF: cancel })
        const errors = []; let completed = 0, closed
        const stream = f.module.streamAgentChat(context.sessionId, { runId: context.runId, anchorMessageId: 101 }, {
            onEvent: frame => f.events.push(frame), onDone: () => { ++completed }, onTransportError: error => errors.push(error), onClose: data => { closed = data }
        }, f.config)
        if (cancel) { await f.reading; stream.cancel() }
        await stream.done
        assert.equal(completed, 0); assert.deepEqual(f.events.map(frame => frame.name), ['summary_context'])
        assert.deepEqual(closed, { completed: false, cancelled: cancel }); assert.ok(f.cancelled > 0)
        assert.deepEqual(errors.map(error => error.code), cancel ? [] : ['STREAM_INCOMPLETE'])
        assert.deepEqual(f.effects, { messages: 0, read: 0, unread: 0, watermarks: 0 })
    }
})

test('B2 owned artifact GET projection rejects HTTP auth errors, missing/duplicate/cross-session runs and missing context without fallback', async () => {
    for (const status of [401, 403]) {
        const f = await agentHttpFixture(); f.failure = Object.assign(new Error('Synthetic auth refusal'), { response: { status, data: { code: 'AGENT_AUTHZ_40301' } } })
        await assert.rejects(f.module.agentAPI.getRunArtifact(f.run.sessionId, f.run.runId, f.run.artifacts[0].id, f.config), error => error === f.failure)
        assert.equal(f.requests.length, 1); assert.deepEqual(f.events, [])
    }
    const revoked = await agentHttpFixture(); revoked.run.scopeState = 'unavailable'
    await assert.rejects(revoked.module.agentAPI.getRunArtifact(revoked.run.sessionId, revoked.run.runId, revoked.run.artifacts[0].id, revoked.config), { code: 'SUMMARY_CONTEXT' })
    assert.equal(revoked.requests.length, 1); assert.deepEqual(revoked.events, [])
    for (const change of [f => { f.data = null }, f => { f.data.runs = [] }, f => { f.data.runs.push({ ...f.run, sessionId: 'as_foreign' }) },
        f => { f.run.sessionId = 'as_foreign' }, f => { f.run.summaryContext = null }, f => { f.run.artifacts = [] }]) {
        const f = await agentHttpFixture(), sid = f.run.sessionId, runId = f.run.runId, artifactId = f.run.artifacts[0].id
        change(f); await assert.rejects(f.module.agentAPI.getRunArtifact(sid, runId, artifactId, f.config), { code: 'SUMMARY_INVALID' })
        assert.equal(f.requests.length, 1); assert.deepEqual(f.events, []); assert.deepEqual(f.effects, { messages: 0, read: 0, unread: 0, watermarks: 0 })
    }
})

test('C2 actual resolve/confirmation endpoints keep their original source-free typed confirmation body and captured account', async () => {
    const f = await agentHttpFixture(), api = f.module.agentAPI, sid = f.run.sessionId, runId = f.run.runId
    await api.resolveMessageDraft(sid, runId, f.config)
    await api.confirmMessageDraft(sid, runId, { authorizationId: '11111111-1111-4111-8111-111111111111', clientMsgId: 'synthetic-stable-client-key', content: 'not submitted', sourceMessageId: 999 }, f.config)
    assert.deepEqual(f.requests.map(request => request.url), [`/agent/sessions/${sid}/runs/${runId}/message-draft`, `/agent/sessions/${sid}/runs/${runId}/message-confirmation`])
    assert.deepEqual(f.requests[0].body, {}); assert.deepEqual(f.requests[1].body, { authorizationId: '11111111-1111-4111-8111-111111111111', clientMsgId: 'synthetic-stable-client-key' })
    assert.ok(f.requests.every(request => headerValue(request.config.headers, 'Authorization') === 'Bearer fixture-token'))
    assert.ok(f.requests.every(request => headerValue(request.config.headers, 'X-Nexus-Message-Protocol') === 'typed-author-v1'))
    assert.deepEqual(f.events, []); assert.deepEqual(f.effects, { messages: 0, read: 0, unread: 0, watermarks: 0 })
})
