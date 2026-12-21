import { after, before, beforeEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import { createPinia, setActivePinia } from 'pinia'
import axios from 'axios'

let server, useAgentWorkspaceStore, store, api, requests, responses
const oldStorage = globalThis.localStorage, oldAdapter = axios.defaults.adapter
const ok = data => ({ data: { code: 'OK', data }, status: 200, headers: {} })
const base = { id: 'att_base', fileName: 'demo.txt', content: 'before' }
const saved = { id: 'att_vers', baseAttachmentId: base.id, content: 'after' }
const task = { id: 'task_001', title: 'Check the result', status: 'pending' }
const preview = { baseAttachmentId: base.id, before: 'before', after: 'after', diff: 'actual diff', baseHash: 'base-hash', patchHash: 'patch-hash' }

before(async () => {
  globalThis.localStorage = { getItem: key => ({ token: 'test-token', user: '{"id":7}' })[key] ?? null }
  axios.defaults.adapter = async config => {
    requests.push({ method: config.method, path: config.url, auth: config.headers.Authorization,
      body: typeof config.data === 'string' ? JSON.parse(config.data) : config.data })
    assert.ok(responses.length, `unexpected ${config.method} ${config.url}`)
    return responses.shift()()
  }
  server = await createServer({ cacheDir: process.env.NEXUS_TEST_CACHE_DIR, configFile: false, optimizeDeps: { noDiscovery: true },
    root: fileURLToPath(new URL('../../', import.meta.url)),
    resolve: { alias: { '@': fileURLToPath(new URL('../', import.meta.url)) } },
    server: { ws: false, middlewareMode: true, hmr: false, watch: null }, logLevel: 'error' })
  ;({ agentAPI: api } = await server.ssrLoadModule('/src/services/agentApi.js'))
})
after(async () => { await server?.close(); axios.defaults.adapter = oldAdapter; globalThis.localStorage = oldStorage })
beforeEach(() => { globalThis.localStorage = { getItem: key => ({ token: 'test-token', user: '{"id":7}' })[key] ?? null }; requests = []; responses = []; setActivePinia(createPinia()) })
async function workspace() {
  ;({ useAgentWorkspaceStore } = await server.ssrLoadModule('/src/stores/agentWorkspace.js'))
  store = useAgentWorkspaceStore()
  return store
}
const reply = (...items) => responses.push(...items.map(item => () => ok(item)))

test('run history uses the authenticated session runs endpoint', async () => {
  reply([{ runId: 'run_history' }])
  const response = await api.listRuns('as/test')
  assert.equal(response.data.data[0].runId, 'run_history')
  assert.deepEqual(requests[0], { method: 'get', path: '/agent/sessions/as%2Ftest/runs', auth: 'Bearer test-token', body: undefined })
})

test('workspace operations use server records, multipart bytes, and only the confirmed patch hashes', async () => {
  await workspace()
  const sid = 'as/test', prefix = '/agent/sessions/as%2Ftest'
  reply({ attachments: [], tasks: [] }, base, preview, saved, [task], { ...task, status: 'done' }, { id: 'saved_graph', content: 'graph' }, { deleted: true })
  await store.load(sid)
  const file = new File(['before'], 'demo.txt', { type: 'text/plain' })
  assert.deepEqual(await store.upload(sid, file), base)
  const dryRun = await store.previewPatch(sid, 'art/patch', base.id)
  assert.deepEqual(dryRun, preview)
  assert.deepEqual(store.attachments, [base])
  assert.deepEqual(await store.applyPatch(sid, 'art/patch', dryRun), saved)
  assert.deepEqual(store.attachments, [base, saved])
  assert.deepEqual(await store.createTasks(sid, 'art_tasks'), [task])
  assert.equal((await store.updateTask(sid, task.id, 'done')).status, 'done')
  assert.equal(store.tasks[0].status, 'done')
  assert.equal((await store.saveArtifact(sid, 'art_graph')).id, 'saved_graph')
  await store.removeAttachment(sid, saved.id)
  assert.deepEqual(store.attachments.map(a => a.id), [base.id, 'saved_graph'])
  assert.deepEqual(requests.map(r => [r.method, r.path.slice(prefix.length)]), [
    ['get', '/attachments'], ['post', '/attachments'], ['post', '/artifacts/art%2Fpatch/patch-preview'],
    ['post', '/artifacts/art%2Fpatch/apply'], ['post', '/artifacts/art_tasks/tasks'], ['patch', '/tasks/task_001'],
    ['post', '/artifacts/art_graph/save'], ['delete', '/attachments/att_vers']
  ])
  assert.ok(requests.every(r => r.path.startsWith(prefix) && r.auth === 'Bearer test-token'))
  assert.equal(await requests[1].body.get('file').text(), 'before')
  assert.deepEqual(requests[2].body, { baseAttachmentId: 'att_base' })
  assert.deepEqual(requests[3].body, { baseAttachmentId: 'att_base', baseHash: 'base-hash', patchHash: 'patch-hash', confirmed: true })
  assert.deepEqual(requests[5].body, { status: 'done' })
})

test('HTTP failures and rejected envelopes preserve saved attachments and tasks', async () => {
  await workspace()
  reply({ attachments: [base], tasks: [task] })
  await store.load('as_test')
  responses.push(() => { throw new Error('not owner') }, () => ({ data: { code: 'DENIED', message: 'not saved', data: null } }))
  await assert.rejects(store.removeAttachment('as_test', base.id), /not owner/)
  await assert.rejects(store.updateTask('as_test', task.id, 'done'), /not saved/)
  assert.deepEqual(store.attachments, [base])
  assert.deepEqual(store.tasks, [task])
})

test('a late read and a late upload cannot replace the newly selected workspace', async () => {
  await workspace()
  const obsolete = Promise.withResolvers(), upload = Promise.withResolvers()
  reply({ attachments: [base], tasks: [] })
  await store.load('one')
  responses.push(() => obsolete.promise, () => upload.promise)
  const first = store.load('one'), writing = store.upload('one', new File(['b'], 'b.txt'))
  reply({ attachments: [{ id: 'other' }], tasks: [] })
  await store.load('two')
  obsolete.resolve(ok({ attachments: [base], tasks: [task] }))
  upload.resolve(ok({ id: 'stale-upload' }))
  await Promise.allSettled([first, writing])
  assert.deepEqual(store.attachments, [{ id: 'other' }])
  assert.deepEqual(store.tasks, [])
})

test('a fresh upload cannot suppress the initial attachment/task list or lose its own response', async () => {
  await workspace()
  const initial = Promise.withResolvers()
  responses.push(() => initial.promise); reply(saved)
  const loading = store.load('one'); await store.upload('one', new File(['new'], 'new.txt'))
  // The initial GET predates the write. An authoritative re-read includes both versions.
  reply({ attachments: [base, saved], tasks: [task] })
  initial.resolve(ok({ attachments: [base], tasks: [task] })); await loading
  assert.deepEqual(store.attachments, [base, saved]); assert.deepEqual(store.tasks, [task])
})

const emptySelection = { targets: [], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } }
const binding = (version, targets = []) => ({ bindingVersion: version, sessionGeneration: 1, selection: { ...emptySelection, targets } })
test('continuous scope keeps consent across messages but not object, time, or session changes', async () => {
  await workspace()
  reply({ contacts: [], groups: [] }, binding(1, [{ type: 'group', id: 9 }]))
  await store.loadScope('A'); store.confirmScope()
  assert.equal(store.takeScope().scopeConfirmed, true)
  assert.equal(store.takeScope().scopeConfirmed, true)
  store.setScope({ ...emptySelection, targets: [{ type: 'contact', id: 12 }, { type: 'group', id: 8 }] })
  assert.equal(store.scopeConfirmed, false); assert.throws(() => store.takeScope(), /confirm/i)
  store.confirmScope(); assert.equal(store.takeScope().scopeSelection.targets.length, 2)
  assert.equal(store.takeScope().scopeConfirmed, true)
  store.setScope({ ...store.scopeSelection, timeRange: { ...store.scopeSelection.timeRange, fromInclusive: '2026-12-18T00:00:00Z' } })
  assert.equal(store.scopeConfirmed, false)
  store.confirmScope(); store.select('B'); assert.equal(store.scopeConfirmed, false)
})
test('network refresh failure retains reading intent but has no usable grant version', async () => {
  await workspace()
  reply({ contacts: [], groups: [] }, binding(1, [{ type: 'group', id: 9 }]))
  await store.loadScope('A'); store.confirmScope()
  responses.push(() => { throw new Error('Network Error') })
  await assert.rejects(store.loadScope('A', () => true, 'binding'), /Network Error/)
  assert.equal(store.scopeConfirmed, true); assert.equal(store.bindingVersion, null)
  assert.throws(() => store.takeScope(), /binding version/i)
  reply({ contacts: [], groups: [] }, binding(1, [{ type: 'group', id: 88 }]))
  await store.loadScope('A', () => true, 'binding')
  assert.deepEqual(store.scopeSelection.targets, [{ type: 'group', id: 9 }])
  assert.equal(store.scopeConfirmed, true)
  store.invalidateScope(); assert.equal(store.scopeConfirmed, false)
})
test('saving or failing to save the same scope never spends consent; changed generation does', async () => {
  await workspace()
  reply({ contacts: [], groups: [] }, binding(1, [{ type: 'group', id: 9 }]), binding(2, [{ type: 'group', id: 9 }]))
  await store.loadScope('A'); store.confirmScope(); await store.saveScope('A')
  assert.equal(store.scopeConfirmed, true); assert.equal(store.takeScope().expectedBindingVersion, 2)
  responses.push(() => { throw new Error('Network Error') })
  await assert.rejects(store.saveScope('A'), /Network Error/)
  assert.equal(store.scopeConfirmed, true); assert.equal(store.bindingVersion, null)
  reply({ contacts: [], groups: [] }, { ...binding(3, [{ type: 'group', id: 9 }]), sessionGeneration: 2 })
  await store.loadScope('A', () => true, 'binding')
  assert.equal(store.scopeConfirmed, false)
})
test('real authority refusal withdraws intent without clearing the chosen chats', async () => {
  await workspace()
  reply({ contacts: [], groups: [] }, binding(1, [{ type: 'group', id: 9 }]))
  await store.loadScope('A'); store.confirmScope()
  responses.push(() => { throw Object.assign(new Error('Scope denied'), { response: { status: 403, data: { code: 'AGENT_AUTHZ_40301' } } }) })
  await assert.rejects(store.loadScope('A', () => true, 'binding'), /Scope denied/)
  assert.equal(store.scopeConfirmed, false); assert.equal(store.bindingVersion, null)
  assert.deepEqual(store.scopeSelection.targets, [{ type: 'group', id: 9 }])
})
test('T2 resources and scope binding use Java paths and optimistic version body', async () => {
  await workspace()
  reply({ contacts: [{ type: 'contact', id: 7, label: 'same', chatId: 12 }], groups: [{ type: 'group', id: 9, label: 'same', chatId: 9 }] }, binding(2), binding(3, [{ type: 'contact', id: 7 }]))
  await store.loadScope('as/test')
  store.setScope({ ...emptySelection, targets: [{ type: 'contact', id: 7 }] }); store.confirmScope()
  await store.saveScope('as/test')
  assert.deepEqual(requests.map(r => r.path), ['/agent/scope/resources', '/agent/sessions/as%2Ftest/scope', '/agent/sessions/as%2Ftest/scope'])
  assert.deepEqual(requests[2].body, { expectedBindingVersion: 2, selection: { ...emptySelection, targets: [{ type: 'contact', id: 7 }] } })
  assert.equal(store.bindingVersion, 3); assert.equal(store.scopeConfirmed, true)
})
test('T2 late scope resources and save cannot cross session ownership', async () => {
  await workspace()
  const late = Promise.withResolvers()
  responses.push(() => late.promise)
  const loading = store.loadScope('A')
  store.select('B')
  late.resolve(ok({ contacts: [{ type: 'contact', id: 99 }], groups: [] })); await loading
  assert.deepEqual(store.scopeResources, { contacts: [], groups: [] }); assert.equal(store.bindingVersion, null)
  reply({ contacts: [], groups: [] }, binding(4)); await store.loadScope('B')
  store.confirmScope()
  const savedScope = Promise.withResolvers(); responses.push(() => savedScope.promise)
  const writing = store.saveScope('B'); store.select('C')
  savedScope.resolve(ok(binding(5, [{ type: 'group', id: 88 }])))
  await assert.rejects(writing, /changed/)
  assert.deepEqual(store.scopeSelection.targets, []); assert.equal(store.bindingVersion, null)
})

test('late real binding load cannot overwrite a newer selection and confirmation', async () => {
  await workspace()
  const delayed = Promise.withResolvers()
  reply({ contacts: [], groups: [] }); responses.push(() => delayed.promise)
  const loading = store.loadScope('A')
  // scopeResources then getScope: yield until the adapter has received both reads.
  for (let i = 0; i < 20 && requests.length < 2; i++) await Promise.resolve()
  assert.equal(requests.length, 2)
  store.setScope({ ...emptySelection, targets: [{ type: 'contact', id: 'new' }] }); store.confirmScope()
  delayed.resolve(ok(binding(8, [{ type: 'group', id: 'old' }]))); await loading
  assert.deepEqual(store.scopeSelection.targets, [{ type: 'contact', id: 'new' }])
  assert.equal(store.scopeConfirmed, true); assert.equal(store.bindingVersion, null)
})
test('late real scope save after account change cannot overwrite current confirmation', async () => {
  await workspace()
  reply({ contacts: [], groups: [] }, binding(1)); await store.loadScope('A'); store.confirmScope()
  const delayed = Promise.withResolvers(); responses.push(() => delayed.promise)
  const writing = store.saveScope('A')
  const { useUserStore } = await server.ssrLoadModule('/src/stores/user.js')
  globalThis.localStorage = { getItem: key => ({ token: 'other-token', user: '{"id":8}' })[key] ?? null }
  useUserStore().currentUser = { id: 8 }
  store.select('B')
  store.setScope({ ...emptySelection, targets: [{ type: 'group', id: 'new' }] }); store.confirmScope()
  delayed.resolve(ok(binding(9, [{ type: 'contact', id: 'old' }])))
  await assert.rejects(writing, /changed/)
  assert.equal(store.sessionId, 'B'); assert.equal(store.scopeConfirmed, true)
  assert.deepEqual(store.scopeSelection.targets, [{ type: 'group', id: 'new' }]); assert.equal(store.bindingVersion, null)
})

test('createTasksFromItems and extended schedule PATCH use session task endpoints and sync chat records', async () => {
  await workspace()
  const sid = 'as/sync'
  const created = { id: 'task_sync_1', title: '确认发布时间', status: 'pending', sourceKey: 'chat_12_todos_abc', dueAt: '2026-12-20T10:00:00Z', scheduleConfirmed: false }
  const confirmed = { ...created, scheduleConfirmed: true, scheduleConfirmedAt: '2026-12-13T04:00:00Z' }
  reply({ attachments: [], tasks: [] }, { tasks: [created] }, confirmed)
  await store.load(sid)
  store.setChatSyncRecord('chat_12_todos_abc', { sourceKey: 'chat_12_todos_abc', sid, tasks: [] })
  await store.createTasksFromItems(sid, { sourceKey: 'chat_12_todos_abc', items: [{ title: '确认发布时间', dueAt: '2026-12-20T10:00:00Z', status: 'pending', scheduleConfirmed: false }] })
  assert.deepEqual(store.tasks, [created])
  const updated = await store.updateTask(sid, created.id, { dueAt: '2026-12-20T10:00:00Z', scheduleConfirmed: true })
  assert.equal(updated.scheduleConfirmed, true)
  assert.equal(store.getChatSyncRecord('chat_12_todos_abc')?.tasks?.[0]?.scheduleConfirmed, true)
  assert.deepEqual(requests.slice(1).map(r => [r.method, r.path, r.body]), [
    ['post', '/agent/sessions/as%2Fsync/tasks', { sourceKey: 'chat_12_todos_abc', items: [{ title: '确认发布时间', dueAt: '2026-12-20T10:00:00Z', status: 'pending', scheduleConfirmed: false }] }],
    ['patch', '/agent/sessions/as%2Fsync/tasks/task_sync_1', { dueAt: '2026-12-20T10:00:00Z', scheduleConfirmed: true }]
  ])
})

test('saveScopeSelection preserves preselected scope & pending banner on failure and updates on success without auto-confirming', async () => {
  await workspace()
  reply({ contacts: [{ type: 'contact', id: 7 }], groups: [] }, binding(2, []))
  await store.loadScope('as_sync')
  store.setScope({ ...emptySelection, targets: [{ type: 'contact', id: 7 }] })
  assert.equal(store.scopeConfirmed, false)

  // 409 conflict keeps original targets & scopeConfirmed=false, clears stale bindingVersion, surfaces error
  responses.push(() => Promise.reject(Object.assign(new Error('Binding conflict'), { response: { status: 409, data: { message: 'Binding version conflict' } } })))
  await assert.rejects(store.saveScopeSelection('as_sync', { ...emptySelection, targets: [] }), /Binding conflict/)
  assert.deepEqual(store.scopeSelection.targets, [{ type: 'contact', id: 7 }])
  assert.equal(store.scopeConfirmed, false)
  assert.equal(store.bindingVersion, null)
  assert.equal(store.scopeError, 'Binding version conflict')

  // Retry fetches fresh bindingVersion without clobbering local targets until PUT succeeds
  reply(binding(3, [{ type: 'contact', id: 7 }]), binding(4, []))
  await store.saveScopeSelection('as_sync', { ...emptySelection, targets: [] })
  assert.deepEqual(store.scopeSelection.targets, [])
  assert.equal(store.scopeConfirmed, false)
  assert.equal(store.bindingVersion, 4)

  // Session switch mid-save rejects with zero cross-mutation
  store.setScope({ ...emptySelection, targets: [{ type: 'contact', id: 7 }] })
  const inflight = Promise.withResolvers()
  responses.push(() => inflight.promise)
  const pending = store.saveScopeSelection('as_sync', { ...emptySelection, targets: [] })
  store.select('as_other')
  inflight.resolve(ok(binding(5, [])))
  await assert.rejects(pending, /changed/)
  assert.equal(store.sessionId, 'as_other')
  assert.equal(store.bindingVersion, null)
})

test('syncSessionTasks and refreshTasks keep full multi-source server list in workspace while projecting each chat sourceKey', async () => {
  await workspace()
  const sid = 'as_multi'
  const taskA = { id: 't_a', title: '来源A任务', status: 'pending', sourceKey: 'src_a' }
  const taskB = { id: 't_b', title: '来源B任务', status: 'pending', sourceKey: 'src_b' }
  const taskBDone = { ...taskB, status: 'done' }
  reply({ attachments: [], tasks: [taskA, taskB] }, taskBDone, { tasks: [taskA, taskBDone] })

  await store.load(sid)
  store.setChatSyncRecord('src_a', { sourceKey: 'src_a', sid, tasks: [taskA] })
  store.setChatSyncRecord('src_b', { sourceKey: 'src_b', sid, tasks: [taskB] })

  await store.updateTask(sid, 't_b', { status: 'done' })
  await store.refreshTasks(sid)

  assert.deepEqual(store.tasks.map(t => [t.id, t.status]), [['t_a', 'pending'], ['t_b', 'done']])
  assert.deepEqual(store.getChatSyncRecord('src_a')?.tasks?.map(t => t.id), ['t_a'])
  assert.deepEqual(store.getChatSyncRecord('src_b')?.tasks?.map(t => [t.id, t.status]), [['t_b', 'done']])

  // Late refreshTasks after switching session is rejected and cannot clobber the new session
  const delayed = Promise.withResolvers()
  responses.push(() => delayed.promise)
  const reading = store.refreshTasks(sid)
  store.select('as_next')
  delayed.resolve(ok({ tasks: [taskA] }))
  await assert.rejects(reading, /changed/)
  assert.deepEqual(store.tasks, [])
})
