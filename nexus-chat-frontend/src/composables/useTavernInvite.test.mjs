import { after, afterEach, before, beforeEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import { reactive, ref } from 'vue'

let server, useTavernInvite, useRoleModelTarget, modelAssetType, userId, store, flow, selected, notices
const deferred = () => {
  let resolve, reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}
const model = name => ({ fileName: `${name}.vrm`, fileUrl: `/models/${name}.vrm`, size: 30, type: 'vrm' })
const ownPortrait = { fileName: 'uploaded.png', fileUrl: '/api/companion/user-assets/file/portrait/00000000-0000-0000-0000-000000000001', owned: true }

before(async () => {
  server = await createServer({ cacheDir: process.env.NEXUS_TEST_CACHE_DIR,
    configFile: false,
    root: fileURLToPath(new URL('../../', import.meta.url)),
    resolve: { alias: { '@': fileURLToPath(new URL('../', import.meta.url)) } },
    server: { ws: false, middlewareMode: true, hmr: false, watch: null }, logLevel: 'error'
  })
  ;({ useTavernInvite } = await server.ssrLoadModule('/src/composables/useTavernInvite.js'))
  ;({ modelAssetType } = await server.ssrLoadModule('/src/components/companion/modelAssetType.js'))
  ;({ useRoleModelTarget } = await server.ssrLoadModule('/src/composables/useRoleModelTarget.js'))
})
after(async () => { await server?.close() })
afterEach(() => flow?.dispose())
beforeEach(() => {
  userId = ref(7)
  selected = []
  notices = { success: [], error: [], unknown: [] }
  store = reactive({
    ownerEpoch: 1, isInviting: false,
    isUserCurrent: id => String(id) === String(userId.value),
    fetchInviteModels: async () => [model('a')],
    inviteGuest: async () => ({ id: 99, kind: 'guest' }),
    setActiveRole: async (user, role) => { selected.push([user, role]) }
  })
  flow = useTavernInvite({ store, getUserId: () => userId.value, getSceneKey: () => 'rain-fireplace',
    onSuccess: value => notices.success.push(value), onError: value => notices.error.push(value),
    onUnknown: value => notices.unknown.push(value) })
})

test('refresh keeps old rows but blocks confirming stale options', async () => {
  await flow.open()
  const response = deferred()
  store.fetchInviteModels = () => response.promise
  const reading = flow.open()
  assert.equal(flow.models.value.length, 1)
  assert.equal(flow.loading.value, true)
  assert.equal(flow.canConfirm.value, false)
  response.resolve([model('b')])
  await reading
  assert.equal(flow.models.value[0].fileName, 'b.vrm')
  assert.equal(flow.canConfirm.value, true)
})

test('an old picker response cannot replace a newer list', async () => {
  const first = deferred(), second = deferred()
  let calls = 0
  store.fetchInviteModels = () => (++calls === 1 ? first.promise : second.promise)
  const old = flow.open(), current = flow.open()
  second.resolve([model('new')])
  await current
  first.resolve([model('old')])
  await old
  assert.equal(flow.models.value[0].fileName, 'new.vrm')
})

test('read failure is shown and prevents confirming; retry clears it', async () => {
  store.fetchInviteModels = async () => { throw new Error('I/O failed') }
  await flow.open()
  assert.ok(flow.error.value)
  assert.equal(flow.canConfirm.value, false)
  assert.equal(await flow.confirm(), null)
  assert.deepEqual(selected, [])
  store.fetchInviteModels = async () => [model('ok')]
  await flow.open()
  assert.equal(flow.error.value, null)
  assert.equal(flow.canConfirm.value, true)
})

test('a real empty library still permits text-only automatic invitation', async () => {
  store.fetchInviteModels = async () => []
  await flow.open()
  assert.equal(flow.error.value, null)
  assert.equal(flow.canConfirm.value, true)
  await flow.confirm()
  assert.deepEqual(selected, [[7, 99]])
})

test('closing during a read discards its late result', async () => {
  const response = deferred()
  store.fetchInviteModels = () => response.promise
  const reading = flow.open()
  flow.visible.value = false
  response.resolve([model('closed')])
  await reading
  assert.deepEqual(flow.models.value, [])
  assert.equal(flow.loading.value, false)
})

test('account switch and component disposal discard unfinished reads', async () => {
  const response = deferred()
  store.fetchInviteModels = () => response.promise
  const reading = flow.open()
  userId.value = 8
  store.ownerEpoch += 1
  response.resolve([model('wrong owner')])
  await reading
  assert.deepEqual(flow.models.value, [])
  assert.equal(flow.visible.value, false)
  const second = deferred()
  store.fetchInviteModels = () => second.promise
  const more = flow.open()
  flow.dispose()
  second.resolve([model('unmounted')])
  await more
  assert.deepEqual(flow.models.value, [])
})

test('only the response role is selected, never another freshly listed guest', async () => {
  store.roles = [{ id: 120, kind: 'guest' }]
  let payload
  store.inviteGuest = async (...args) => { payload = args; return { id: 99, kind: 'guest' } }
  await flow.open()
  flow.selectedUrl.value = '/models/a.vrm'
  await flow.confirm()
  assert.deepEqual(payload, [7, 'rain-fireplace', '/models/a.vrm', null, null])
  assert.deepEqual(selected, [[7, 99]])
  assert.equal(notices.success.length, 1)
})

test('timeout leaves selection unchanged and never retries a POST', async () => {
  let posts = 0
  store.inviteGuest = async () => { posts += 1; throw Object.assign(new Error('timeout'), { code: 'ECONNABORTED' }) }
  await flow.open()
  await flow.confirm()
  assert.equal(posts, 1)
  assert.deepEqual(selected, [])
  assert.equal(notices.unknown.length, 1)
  assert.equal(notices.success.length, 0)
})

test('invitation passes a trimmed custom name and rejects invalid names without posting', async () => {
  const posted = []
  store.inviteGuest = async (...args) => { posted.push(args); return { id: 99, kind: 'guest' } }
  await flow.open()
  for (const invalid of ['   ', 'x'.repeat(51), 'name\n', 'name\u0085']) {
    flow.name.value = invalid
    assert.equal(flow.canConfirm.value, false)
    assert.equal(await flow.confirm(), null)
  }
  flow.name.value = '  Sample  '
  assert.equal(flow.canConfirm.value, true)
  await flow.confirm()
  assert.deepEqual(posted, [[7, 'rain-fireplace', null, 'Sample', null]])
})

test('declining a 3D model sends none and carries the chosen portrait', async () => {
  let payload
  store.fetchInvitePortraits = async () => [ownPortrait]
  store.inviteGuest = async (...args) => { payload = args; return { id: 99, kind: 'guest' } }
  await flow.open()
  assert.deepEqual(flow.portraits.value, [ownPortrait])
  flow.selectedUrl.value = 'none'
  assert.equal(flow.declinesModel.value, true)
  assert.equal(flow.canConfirm.value, true)
  // No chosen upload leaves the portrait empty.
  await flow.confirm()
  assert.deepEqual(payload, [7, 'rain-fireplace', 'none', null, null])

  await flow.open()
  flow.selectedUrl.value = 'none'
  flow.selectedPortraitUrl.value = ownPortrait.fileUrl
  assert.equal(flow.canConfirm.value, true)
  await flow.confirm()
  assert.deepEqual(payload, [7, 'rain-fireplace', 'none', null, ownPortrait.fileUrl])
})

test('a portrait that is not in the list cannot be submitted, and a chosen model carries no portrait', async () => {
  let payload
  store.fetchInvitePortraits = async () => [ownPortrait]
  store.inviteGuest = async (...args) => { payload = args; return { id: 99, kind: 'guest' } }
  await flow.open()
  flow.selectedUrl.value = 'none'
  flow.selectedPortraitUrl.value = '/portraits/not-listed.svg'
  assert.equal(flow.canConfirm.value, false)
  assert.equal(await flow.confirm(), null)

  // Choosing a 3D model again drops the portrait: it only applies without one.
  flow.selectedUrl.value = '/models/a.vrm'
  flow.selectedPortraitUrl.value = ownPortrait.fileUrl
  assert.equal(flow.canConfirm.value, true)
  await flow.confirm()
  assert.deepEqual(payload, [7, 'rain-fireplace', '/models/a.vrm', null, null])
})

test('legacy, unowned and external portrait rows cannot be offered or submitted', async () => {
  const refused = [
    { fileName: 'legacy.svg', fileUrl: '/portraits/portrait-1.svg', owned: false },
    { fileName: 'legacy.png', fileUrl: '/portraits/face.png', owned: true },
    { ...ownPortrait, fileUrl: '/api/companion/user-assets/file/portrait/00000000-0000-0000-0000-000000000002', owned: false },
    { ...ownPortrait, fileUrl: `https://external.invalid${ownPortrait.fileUrl}` },
    { ...ownPortrait, fileUrl: `${ownPortrait.fileUrl}/../other` }
  ]
  store.fetchInvitePortraits = async () => [ownPortrait, ...refused, null]
  await flow.open()
  assert.deepEqual(flow.portraits.value, [ownPortrait])
  flow.selectedUrl.value = 'none'
  for (const portrait of refused) {
    flow.selectedPortraitUrl.value = portrait.fileUrl
    assert.equal(flow.canConfirm.value, false)
    assert.equal(await flow.confirm(), null)
  }
  assert.deepEqual(selected, [])
  store.fetchInvitePortraits = async () => refused
  await flow.open()
  flow.selectedUrl.value = 'none'
  assert.deepEqual(flow.portraits.value, [])
  assert.equal(flow.canConfirm.value, true)
})

test('unconfirmed or wrong-kind response does not claim a successful invitation', async () => {
  store.inviteGuest = async () => ({ id: 120, kind: 'regular' })
  await flow.open()
  await flow.confirm()
  assert.deepEqual(selected, [])
  assert.equal(notices.unknown.length, 1)
})

test('409 conflict reports busy instead of resubmitting', async () => {
  let calls = 0
  store.inviteGuest = async () => { calls += 1; throw { response: { status: 409 } } }
  await flow.open()
  await flow.confirm()
  assert.equal(calls, 1)
  assert.equal(notices.error.length, 1)
  assert.deepEqual(selected, [])
})

test('late invitation completion after A-B-A account switch cannot select or toast', async () => {
  const response = deferred()
  store.inviteGuest = () => response.promise
  await flow.open()
  const inviting = flow.confirm()
  userId.value = 8
  store.ownerEpoch += 1
  userId.value = 7
  store.ownerEpoch += 1
  response.resolve({ id: 99, kind: 'guest' })
  await inviting
  assert.deepEqual(selected, [])
  assert.equal(notices.success.length, 0)
})

test('component unmount prevents a late result changing selection', async () => {
  const response = deferred()
  store.inviteGuest = () => response.promise
  await flow.open()
  const inviting = flow.confirm()
  flow.dispose()
  response.resolve({ id: 99, kind: 'guest' })
  await inviting
  assert.deepEqual(selected, [])
})

test('only compatible VRM rows appear and an unknown selection cannot submit', async () => {
  store.fetchInviteModels = async () => [model('a'), { fileUrl: '/models/b.glb', fileName: 'b.glb', type: 'gltf' }]
  await flow.open()
  assert.deepEqual(flow.models.value.map(item => item.fileName), ['a.vrm'])
  flow.selectedUrl.value = '/models/b.glb'
  assert.equal(flow.canConfirm.value, false)
})

test('a model from the account\'s own library is offered, can be chosen, and is what the invitation carries', async () => {
  const id = '0b0e6f0e-3c1d-4d55-9a53-0c2b8b6a7f11'
  const own = { fileName: 'mine.vrm', fileUrl: `/api/companion/user-assets/file/model/${id}`, size: 30, type: 'vrm', owned: true }
  let sent
  store.fetchInviteModels = async () => [model('a'), own,
    // Not model references of the library, whatever they are labelled as.
    { ...own, fileUrl: `/api/companion/user-assets/file/motion/${id}` },
    { ...own, fileUrl: `${own.fileUrl}/../other` },
    { ...own, fileUrl: `https://elsewhere.example${own.fileUrl}` },
    { ...own, fileUrl: '/api/companion/user-assets/file/model/not-an-id' }]
  store.inviteGuest = async (user, scene, url) => { sent = [user, scene, url]; return { id: 99, kind: 'guest' } }
  await flow.open()
  assert.deepEqual(flow.models.value.map(item => item.fileUrl), ['/models/a.vrm', own.fileUrl])
  assert.equal(flow.models.value[1].owned, true)
  flow.selectedUrl.value = own.fileUrl
  assert.equal(flow.canConfirm.value, true)
  await flow.confirm()
  assert.deepEqual(sent, [7, 'rain-fireplace', own.fileUrl])
  assert.deepEqual(selected, [[7, 99]])
  // Addressed by id, so the format comes from the declared type or the file name.
  assert.equal(modelAssetType({ fileUrl: own.fileUrl, fileName: 'mine.vrm' }), 'vrm')
  assert.equal(modelAssetType({ fileUrl: own.fileUrl, fileName: 'mine.fbx' }), 'fbx')
  assert.equal(modelAssetType({ fileUrl: own.fileUrl }), null)
})

test('shape types preserve GLB/GLTF/FBX instead of assigning VRM universally', () => {
  assert.equal(modelAssetType({ fileUrl: '/models/a.glb' }), 'gltf')
  assert.equal(modelAssetType({ fileUrl: '/models/a.gltf' }), 'gltf')
  assert.equal(modelAssetType({ fileUrl: '/models/a.fbx' }), 'fbx')
  assert.equal(modelAssetType(model('a')), 'vrm')
  assert.equal(modelAssetType({ fileUrl: '/models/a.txt' }), null)
})

test('leaving A and returning to A does not revive an old upload continuation', t => {
  const roleId = ref(1)
  const target = useRoleModelTarget({ store, getUserId: () => userId.value, getRoleId: () => roleId.value })
  t.after(target.dispose)
  const request = target.capture()
  roleId.value = 2
  roleId.value = 1
  assert.equal(target.isOwner(request), true)
  assert.equal(target.isCurrent(request), false)
})

test('shared rename acknowledgement still belongs to the account after changing role or unmounting', t => {
  const roleId = ref(1)
  const target = useRoleModelTarget({ store, getUserId: () => userId.value, getRoleId: () => roleId.value })
  t.after(target.dispose)
  const request = target.capture()
  roleId.value = 2
  assert.equal(target.isOwner(request), true)
  assert.equal(target.isCurrent(request), false)
  target.dispose()
  assert.equal(target.isOwner(request), true)
  assert.equal(target.isCurrent(request), false)
})

test('shared rename acknowledgement is discarded after an account generation changes', t => {
  const roleId = ref(1)
  const target = useRoleModelTarget({ store, getUserId: () => userId.value, getRoleId: () => roleId.value })
  t.after(target.dispose)
  const request = target.capture()
  userId.value = 8
  store.ownerEpoch += 1
  userId.value = 7
  store.ownerEpoch += 1
  assert.equal(target.isOwner(request), false)
})
