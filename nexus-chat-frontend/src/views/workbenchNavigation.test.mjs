import assert from 'node:assert/strict'
import { test } from 'node:test'
import en from '../locales/en.json' with { type: 'json' }
import { deferred, mountWorkbench, nameOf, roleSelector, settle, textOf, walk } from '../test/workbenchNavigationHarness.mjs'

// These tests execute actual SFC handlers, watchers, lifecycle and owned stores.
// No source-string assertions or replacement navigation reducer are involved.
const views = ['chats', 'contacts', 'groups', 'ai', 'companion']
const targetFor = { chats: { kind: 'chat', id: 41 }, contacts: { kind: 'contact', id: 33 },
  groups: { kind: 'group', id: 77 }, ai: { kind: 'agent', sessionId: 'a' }, companion: { kind: 'role', id: 7 } }
const rightContent = new Set(['AgentChatView', 'MessageInput', 'RoleChatView', 'ContactDetail', 'GroupDetail'])
const selected = h => h.main().displayTarget.value
const defaultCanvas = h => {
  assert.equal(selected(h), null)
  assert.equal(h.chat.activeChat, null)
  assert.deepEqual(h.nodes().filter(n => rightContent.has(nameOf(n))).map(nameOf), [])
  assert.ok(h.component('HomeWelcome') || h.component('ComputerEye'), 'reuse an existing patterned starting canvas')
}
async function fixture(t, options) { const h = await mountWorkbench(options); t.after(() => h.close()); return h }
async function click(h, node, event = 'onClick', value) { const { pending } = await h.invoke(node, event, value); await pending; await settle() }
const input = h => h.nodes().find(n => n.type === 'textarea' && n.props?.id === 'agent-workbench-prompt')
async function type(h, text) { await click(h, input(h), 'onInput', { target: { value: text } }) }
const sessionButton = (h, title) => walk(h.component('AgentSessionList').component.subTree)
  .find(n => n.type === 'button' && n.props?.onClick && textOf(n).includes(title))
const sessionGroup = (h, attribute, sid) => h.nodes().find(n => n.props?.[attribute] === sid)
const actionButton = (container, title) => walk(container).find(n => n.type === 'button' && n.props?.onClick && n.props.title === title)
// Target the actual workbench menu, never the earlier TopBar account dropdown.
const command = (h, value) => walk(h.component('AgentChatView')?.component.subTree)
  .find(n => nameOf(n) === 'ElDropdown' && n.props?.onCommand)?.props.onCommand(value)
const response = data => ({ data: { code: 'OK', data } })
async function history(h, delta) { const moved = new Promise(resolve => { const stop = h.router.afterEach(() => { stop(); resolve() }) }); h.router.go(delta); await moved; await settle(); await settle() }

for (const width of [1440, 390]) {
  test(`all 25 top-level transitions and reselections are bare (${width}px)`, async t => {
    const h = await fixture(t, { width })
    for (const from of views) for (const to of views) {
      await h.open(targetFor[from])
      assert.ok(selected(h), `explicit ${from} content opens`)
      const sid = h.agent.sessionId, workspaceSid = h.workspace.sessionId
      const cache = JSON.stringify(h.agent.messagesBySessionId), rows = JSON.stringify(h.agent.messages)
      const writes = h.requests.filter(r => ['post', 'put', 'patch', 'delete', 'fetch'].includes(r[0])).length
      await h.navigate(to)
      assert.equal(h.router.currentRoute.value.query.view, to, `${from}→${to}`)
      defaultCanvas(h)
      for (const key of ['chatId', 'sessionId', 'contactId', 'groupId', 'roleId']) assert.equal(h.router.currentRoute.value.query[key], undefined)
      assert.equal(h.agent.sessionId, sid); assert.equal(h.workspace.sessionId, workspaceSid)
      assert.equal(JSON.stringify(h.agent.messagesBySessionId), cache); assert.equal(JSON.stringify(h.agent.messages), rows)
      assert.equal(h.requests.filter(r => ['post', 'put', 'patch', 'delete', 'fetch'].includes(r[0])).length, writes, 'bare navigation performs no business write or model call')
    }
  })
}

test('numeric, Command-G and Command-J module shortcuts clear both AI and IM selections', async t => {
  const h = await fixture(t)
  for (const [key, view] of [['1', 'chats'], ['2', 'contacts'], ['3', 'groups'], ['4', 'ai'], ['5', 'companion'], ['g', 'groups'], ['j', 'ai']]) {
    for (const target of [targetFor.ai, targetFor.chats]) {
      await h.open(target); await h.key(key, { metaKey: true })
      assert.equal(h.router.currentRoute.value.query.view, view); defaultCanvas(h)
    }
  }
  await h.key('j', { ctrlKey: true }); defaultCanvas(h)
})

test('the global add button creates a root and its real root card creates a child under that root', async t => {
  const h = await fixture(t)
  await click(h, h.button(node => node.props?.['data-new-root'] !== undefined))
  const rootId = h.agent.sessionId
  const rootCreate = h.requests.filter(request => request[0] === 'post' && request[1] === '/agent/sessions').at(-1)
  assert.equal(rootCreate[2].parentSessionId, null)
  assert.equal(rootCreate[2].originRunId, null)
  assert.equal(h.sessions.find(row => row.sessionId === rootId)?.parentSessionId, null)
  assert.ok(sessionGroup(h, 'data-root-session-id', rootId), 'the newly created root is immediately visible')
  const rootCard = sessionGroup(h, 'data-root-session-id', rootId)
  const gradient = walk(rootCard).find(node => node.type === 'linearGradient')
  assert.equal(gradient?.props?.id, `nxSbActiveGrad-${rootId}`, 'the fixed root avatar belongs to this root ID')

  const addChild = walk(rootCard).find(node => node.type === 'button' && node.props?.onClick &&
    String(node.props?.['aria-label'] || '').startsWith(en.agent.history.newChild))
  await click(h, addChild)
  const childId = h.agent.sessionId
  const childCreate = h.requests.filter(request => request[0] === 'post' && request[1] === '/agent/sessions').at(-1)
  assert.equal(childCreate[2].parentSessionId, rootId)
  assert.equal(childCreate[2].originRunId, null)
  assert.equal(h.sessions.find(row => row.sessionId === childId)?.parentSessionId, rootId)
  assert.ok(sessionGroup(h, 'data-root-session-id', rootId), 'selecting a child keeps its root card fixed')
  const childRow = sessionGroup(h, 'data-child-session-id', childId)
  assert.ok(childRow)
  assert.equal(childRow?.props?.['data-parent-session-id'], rootId)
  assert.ok(walk(childRow).some(node => node.type === 'button' && node.props?.['aria-current'] === 'true'))
  assert.equal(h.router.currentRoute.value.query.sessionId, childId)
})

test('a non-leaf delete is refused; a confirmed leaf delete ignores a late history list and preserves other session data', async t => {
  const h = await fixture(t)
  await click(h, h.button(node => node.props?.['data-new-root'] !== undefined))
  const rootId = h.agent.sessionId
  const rootCard = sessionGroup(h, 'data-root-session-id', rootId)
  await click(h, walk(rootCard).find(node => node.type === 'button' && node.props?.onClick &&
    String(node.props?.['aria-label'] || '').startsWith(en.agent.history.newChild)))
  const childId = h.agent.sessionId
  const rootDelete = actionButton(sessionGroup(h, 'data-root-session-id', rootId), en.common.delete)
  const deleteCount = () => h.requests.filter(request => request[0] === 'delete' && request[1].startsWith('/agent/sessions/')).length
  const before = deleteCount()
  await click(h, rootDelete)
  assert.equal(deleteCount(), before, 'the child guard rejects before calling DELETE')
  assert.ok(h.agent.sessions.some(row => row.sessionId === rootId))
  assert.ok(h.agent.sessions.some(row => row.sessionId === childId))
  assert.ok(h.notices.some(([kind, message]) => kind === 'warning' && message === en.agent.history.deleteChildrenFirst))

  // Delete a non-active leaf while another session owns the visible workspace.
  await h.open({ kind: 'agent', sessionId: 'b' })
  const childCache = [{ role: 'assistant', content: 'deleted child cache' }]
  const otherCache = [{ role: 'assistant', content: 'retained other cache' }]
  h.agent.messagesBySessionId = { ...h.agent.messagesBySessionId, [childId]: childCache, b: otherCache }
  h.workspace.select('b')
  h.workspace.attachments = [{ id: 'retained-file', fileName: 'keep.txt' }]
  h.workspace.tasks = [{ id: 'retained-task', title: 'Keep task' }]
  h.workspace.setChatSyncRecord('deleted-source', { sid: childId, sourceKey: 'deleted-source', tasks: [] })
  h.workspace.setChatSyncRecord('other-source', { sid: 'b', sourceKey: 'other-source', tasks: [] })

  const listGate = deferred()
  h.overrides.set('get /agent/sessions', () => listGate.promise)
  const pendingRead = h.agent.loadSessions()
  const deleteGate = deferred()
  h.overrides.set(`delete /agent/sessions/${childId}`, () => deleteGate.promise)
  const childDelete = actionButton(sessionGroup(h, 'data-child-session-id', childId), en.common.delete)
  const { pending: pendingDelete } = await h.invoke(childDelete)
  assert.equal(h.agent.isDeletingSession(childId), true)
  const staleSnapshot = [...h.sessions]
  h.sessions.splice(h.sessions.findIndex(row => row.sessionId === childId), 1)
  deleteGate.resolve(response({ deleted: true }))
  await pendingDelete
  assert.equal(h.agent.isDeletingSession(childId), false)
  assert.equal(h.agent.sessions.some(row => row.sessionId === childId), false)
  listGate.resolve(response(staleSnapshot))
  await pendingRead
  assert.equal(h.agent.sessions.some(row => row.sessionId === childId), false, 'the older list ticket cannot resurrect the deleted ID')
  assert.deepEqual(h.agent.messagesBySessionId.b, otherCache)
  assert.equal(h.agent.messagesBySessionId[childId], undefined)
  assert.deepEqual(h.workspace.attachments, [{ id: 'retained-file', fileName: 'keep.txt' }])
  assert.deepEqual(h.workspace.tasks, [{ id: 'retained-task', title: 'Keep task' }])
  assert.equal(h.workspace.getChatSyncRecord('deleted-source'), null)
  assert.equal(h.workspace.getChatSyncRecord('other-source')?.sid, 'b')
  assert.ok(h.agent.sessions.some(row => row.sessionId === rootId))
})

test('a DELETE response without deleted=true retains the row and its cache and shows a failure', async t => {
  const h = await fixture(t)
  await click(h, h.button(node => node.props?.['data-new-root'] !== undefined))
  const rootId = h.agent.sessionId
  const rootCard = sessionGroup(h, 'data-root-session-id', rootId)
  await click(h, walk(rootCard).find(node => node.type === 'button' && node.props?.onClick &&
    String(node.props?.['aria-label'] || '').startsWith(en.agent.history.newChild)))
  const childId = h.agent.sessionId
  const cache = [{ role: 'assistant', content: 'keep on failed deletion' }]
  h.agent.messagesBySessionId = { ...h.agent.messagesBySessionId, [childId]: cache }
  h.overrides.set(`delete /agent/sessions/${childId}`, async () => response({ deleted: false }))
  await click(h, actionButton(sessionGroup(h, 'data-child-session-id', childId), en.common.delete))
  assert.ok(h.agent.sessions.some(row => row.sessionId === childId))
  assert.deepEqual(h.agent.messagesBySessionId[childId], cache)
  assert.equal(h.agent.isDeletingSession(childId), false)
  assert.ok(h.notices.some(([kind, message]) => kind === 'error' && message === en.agent.history.deleteUnconfirmed))
})

test('the chat-list virtual AI row and same-sid history card open exactly one new workbench', async t => {
  const h = await fixture(t, { path: '/main?view=chats', width: 390 })
  const row = walk(h.component('ChatList').component.subTree).find(n => n.props?.onClick && typeof n.type === 'string' && textOf(n).includes(en.agent.title))
  await click(h, row)
  assert.equal(h.router.currentRoute.value.query.view, 'ai')
  assert.equal(h.router.currentRoute.value.query.sessionId, 'a')
  assert.equal(h.nodes().filter(n => nameOf(n) === 'AgentChatView').length, 1)
  assert.equal(h.nodes().filter(n => nameOf(n) === 'AgentComposer').length, 1)
  assert.ok(h.nodes().some(n => n.props?.['data-purpose'] === 'bottom-input-dock'))
  assert.ok(!h.nodes().some(n => n.props?.class === 'root-name'), 'retired AI header is not reachable')
  await h.navigate('contacts'); defaultCanvas(h)
  await h.navigate('ai'); await click(h, sessionButton(h, 'First task'))
  assert.equal(h.agent.sessionId, 'a'); assert.equal(selected(h).kind, 'agent')
  assert.equal(h.chat.activeChat.id, 'ai-assistant')
})

for (const width of [1440, 390]) {
  test(`contact/group selection and message entry commit the real IM target (${width}px)`, async t => {
    const h = await fixture(t, { width })
    await h.navigate('contacts')
    await click(h, h.component('ContactList'), 'onSelect', h.contact)
    if (width === 1440) {
      assert.equal(h.router.currentRoute.value.query.contactId, '33'); assert.ok(h.component('ContactDetail'))
      await click(h, h.component('ContactDetail'), 'onMessage', h.contact)
    }
    assert.equal(h.router.currentRoute.value.query.view, 'chats'); assert.equal(h.router.currentRoute.value.query.chatId, '41')
    assert.ok(h.component('MessageInput')); assert.equal(h.component('AgentChatView'), undefined)
    assert.equal(h.chat.activeChat.id, 41); assert.equal(h.chat.activeChat.unreadCount, 0)
    await h.navigate('groups'); await click(h, h.component('GroupList'), 'onSelect', h.group)
    if (width === 1440) {
      assert.equal(h.router.currentRoute.value.query.groupId, '77'); assert.ok(h.component('GroupDetail'))
      await click(h, h.component('GroupDetail'), 'onEnter', h.group)
    }
    assert.equal(h.chat.activeChat.id, 77); assert.equal(h.router.currentRoute.value.query.chatId, '77')
    assert.ok(h.component('MessageInput')); assert.equal(h.component('AgentChatView'), undefined)
  })
}

test('new-group success uses the captured directory intent; a delayed contact creation cannot steal the canvas', async t => {
  const h = await fixture(t)
  await h.main().requestCreateGroup(); await settle()
  await click(h, h.component('CreateGroupModal'), 'onCreated', h.group)
  assert.equal(h.router.currentRoute.value.query.chatId, '77'); assert.equal(h.chat.activeChat.id, 77)
  await h.navigate('contacts')
  h.chat.chats = [h.group]
  const gate = deferred(); h.overrides.set('post /chats/direct', () => gate.promise)
  const pending = h.main().openContactConversation(h.contact); await settle()
  await h.navigate('groups'); await h.navigate('contacts')
  gate.resolve({ data: h.direct }); await pending; await settle()
  defaultCanvas(h); assert.ok(h.chat.chats.some(c => c.id === 41), 'the completed chat remains data, not display')
})

test('profile message entry carries chatId through the Main remount and owned GET', async t => {
  const h = await fixture(t, { path: '/user/33' })
  const button = h.nodes().find(n => n.type === 'button' && n.props?.onClick?.name === 'startChat')
  await click(h, button); await settle(); await settle()
  assert.equal(h.router.currentRoute.value.query.chatId, '41'); assert.ok(h.component('MessageInput'))
  assert.ok(h.requests.some(r => r[0] === 'get' && r[1] === '/chats/41'), 'existing owned chat GET, not an implicit cached selection')
})

for (const path of ['/main?view=contacts&contactId=33', '/main?view=groups&groupId=77']) {
  test(`legal directory deep link is never replaced by a cleared ref (${path})`, async t => {
    const h = await fixture(t, { path }); const original = h.router.currentRoute.value.fullPath
    await settle(); await settle(); assert.equal(h.router.currentRoute.value.fullPath, original)
    assert.ok(h.component(path.includes('contacts') ? 'ContactDetail' : 'GroupDetail'))
    assert.equal(h.component('AgentChatView'), undefined); assert.equal(h.component('MessageInput'), undefined)
  })
}

test('owned AI/IM deep links reject unavailable, malformed and incompatible targets without reviving cache', async t => {
  const h = await fixture(t)
  defaultCanvas(h); assert.equal(h.agent.sessionId, 'a', 'bare ai retains its real cached pointer but does not display it')
  await h.router.push('/main?view=ai&sessionId=b'); await settle(); await settle()
  assert.equal(h.agent.sessionId, 'b'); assert.equal(selected(h).kind, 'agent')
  assert.ok(h.requests.some(r => r[0] === 'get' && r[1] === '/agent/sessions/b'))
  for (const path of ['/main?view=ai&sessionId=missing', '/main?view=ai&sessionId=a&sessionId=b', '/main?view=chats&chatId=999',
    '/main?view=contacts&contactId=-1', '/main?view=groups&groupId=77&groupId=88', '/main?view=contacts&sessionId=b']) {
    await h.router.push(path); await settle(); await settle(); defaultCanvas(h)
  }
  assert.equal(h.agent.sessionId, 'b', 'refusal never clears or switches the real session')
  await h.router.push('/main?view=chats&chatId=41'); await settle(); assert.ok(h.component('MessageInput'))
})

test('native history distinguishes explicit content from bare same-module/query entries', async t => {
  const h = await fixture(t)
  await h.open(targetFor.ai); await h.navigate('contacts'); await h.navigate('ai')
  await history(h, -1); defaultCanvas(h)
  await history(h, -1); assert.equal(selected(h).kind, 'agent'); assert.ok(h.component('AgentChatView'))
  await history(h, 1); defaultCanvas(h)
  await history(h, 1); defaultCanvas(h)
  await h.router.push('/main?view=ai&unknownQuery=1'); await settle(); defaultCanvas(h)
})

for (const exit of ['aba', 'account', 'unmount']) {
  test(`new-session completion never reopens after ${exit}`, async t => {
    const h = await fixture(t), gate = deferred()
    h.overrides.set('post /agent/sessions', () => gate.promise)
    const pending = h.main().newAgentSession(); await settle()
    if (exit === 'aba') { await h.navigate('contacts'); await h.navigate('ai') }
    if (exit === 'account') { h.account(22); h.account(11); await settle() }
    if (exit === 'unmount') { await h.router.push('/settings'); await settle() }
    h.sessions.push({ sessionId: 'created-late', title: 'Created late' }); gate.resolve(response({ sessionId: 'created-late' }))
    await pending; await settle()
    if (exit !== 'unmount') defaultCanvas(h)
    if (exit === 'aba') { assert.equal(h.agent.sessionId, 'a', 'late creation cannot replace the real selected session'); assert.ok(h.agent.sessions.some(s => s.sessionId === 'created-late')) }
    assert.equal(h.requests.filter(r => r[0] === 'fetch' || r[0] === 'delete').length, 0)
  })
}

test('scope group entry is direct IM, not read consent; group fetch ABA/account/unmount continuations are dropped', async t => {
  const h = await fixture(t)
  async function scope() {
    await h.open(targetFor.ai); await h.main().openWorkbenchAction('scope', { ownerId: 11, sessionId: 'a' }); await settle()
    const load = walk(h.component('AgentScopePanel').component.subTree).find(n => n.type === 'button' && n.props?.onClick?.name === 'load')
    await click(h, load)
    return walk(h.component('AgentScopePanel').component.subTree).find(n => n.type === 'button' && n.props?.title?.startsWith(en.agentScope.openGroup))
  }
  await click(h, await scope()); assert.equal(h.chat.activeChat.id, 77); assert.equal(h.workspace.scopeConfirmed, false)
  for (const exit of ['aba', 'account', 'unmount']) {
    const groupButton = await scope(); h.chat.chats = [h.direct]
    const gate = deferred(); h.overrides.set('get /chats/user/11', () => gate.promise)
    const { pending } = await h.invoke(groupButton)
    if (exit === 'aba') { await h.navigate('contacts'); await h.navigate('ai') }
    if (exit === 'account') { h.account(22); h.account(11); await settle() }
    if (exit === 'unmount') { await h.router.push('/settings'); await settle() }
    gate.resolve({ data: [h.direct, h.group] }); await pending; await settle(); h.overrides.delete('get /chats/user/11')
    if (exit !== 'unmount') defaultCanvas(h)
    else { await h.router.push('/main?view=ai'); await settle() }
  }
  // Closing and reopening the same popup is also ABA, even without a module/sid change.
  const groupButton = await scope(), gate = deferred(); h.chat.chats = [h.direct]
  h.overrides.set('get /chats/user/11', () => gate.promise)
  const { pending } = await h.invoke(groupButton)
  h.component('AgentScopePanel').component.exposed.close()
  await h.main().openWorkbenchAction('scope', { ownerId: 11, sessionId: 'a' }); await settle()
  gate.resolve({ data: [h.direct, h.group] }); await pending; await settle()
  assert.equal(selected(h).kind, 'agent'); assert.equal(h.router.currentRoute.value.query.view, 'ai')
  assert.ok(!h.requests.some(r => r[0] === 'put' && /\/scope$/.test(r[1])), 'entering a group never confirms or saves scope')
})

test('an await in the existing tool dispatcher cannot open a hidden panel after AI→other→AI', async t => {
  const h = await fixture(t), gate = deferred()
  h.overrides.set('get /agent/sessions/a', () => gate.promise)
  const pending = h.main().openWorkbenchAction('workspace', { ownerId: 11, sessionId: 'a' }); await settle()
  await h.navigate('contacts'); await h.navigate('ai')
  gate.resolve(response({ sessionId: 'a' })); assert.equal(await pending, false); await settle(); defaultCanvas(h)
  assert.ok(!h.nodes().some(n => nameOf(n) === 'ElDialog' && n.props?.modelValue))
})

test('same-chat around-message ABA preserves existing cache and never scrolls a later canvas', async t => {
  const h = await fixture(t), gate = deferred()
  await h.open(targetFor.chats)
  h.messages.setMessages(41, [{ id: 1, chatId: 41, content: 'Keep existing cache' }])
  h.overrides.set('get /messages/chat/41/around/901', () => gate.promise)
  await h.main().locateMessage({ chatId: 41, id: 901 }); await settle()
  await h.navigate('groups'); await h.open(targetFor.chats)
  gate.resolve({ data: [{ id: 901, chatId: 41, senderId: 33, content: 'Late around result' }] }); await settle(); await settle()
  assert.ok(h.messages.getMessages(41).some(m => m.id === 1))
  assert.ok(!h.messages.getMessages(41).some(m => m.id === 901)); assert.deepEqual(h.locations, [])
})

test('tavern bare entry hides remembered roles; explicit role and return retain the AI target in its new shell', async t => {
  const h = await fixture(t)
  await h.open(targetFor.ai); await h.navigate('companion'); defaultCanvas(h)
  await h.main().openRoleConversation(); await settle(); assert.ok(h.component('RoleChatView'))
  assert.equal(h.companion.activeRole.id, 7)
  await click(h, h.component('RoleChatView'), 'onBack'); await settle(); await settle()
  assert.equal(h.router.currentRoute.value.query.view, 'ai'); assert.equal(selected(h).kind, 'agent')
  assert.ok(h.component('AgentChatView')); assert.equal(h.companion.activeRole.id, 7)
})

test('unmount preserves draft, opt-ins, tuning and uploaded selection in memory; hidden UI releases listeners and observers', async t => {
  const h = await fixture(t)
  await h.open(targetFor.ai); await type(h, 'Never persist this unsent draft')
  await command(h, 'tune'); await settle()
  const temperature = h.nodes().find(n => n.type === 'input' && n.props?.name === 'temperature')
  temperature.props['onUpdate:modelValue'](0.7)
  await click(h, h.nodes().find(n => n.type === 'form' && n.props?.onSubmit), 'onSubmit')
  await click(h, h.nodes().find(n => n.type === 'input' && n.props?.type === 'file'), 'onChange', { target: { value: 'notes', files: [new File(['abc'], 'notes.txt')] } })
  await click(h, h.button(n => n.props?.['aria-label'] === 'Attachments & tools'))
  await click(h, h.button(n => /Web search/.test(textOf(n))))
  await click(h, h.button(n => /Collaboration/.test(textOf(n))))
  const listeners = window.listeners.get('keydown').size
  await h.navigate('contacts'); defaultCanvas(h)
  const state = h.agent.getComposerState('a')
  assert.equal(state.draft, 'Never persist this unsent draft'); assert.deepEqual(state.selection, ['uploaded-a'])
  assert.equal(state.web, true); assert.equal(state.collaboration, true); assert.equal(state.options.temperature, 0.7)
  assert.ok(![...h.values.values()].some(v => v.includes('Never persist this unsent draft')), 'unsent secrets never enter localStorage')
  assert.ok(window.listeners.get('keydown').size < listeners); assert.ok(h.observers.every(o => !o.boxes.size))
  await h.navigate('ai'); await click(h, sessionButton(h, 'First task'))
  assert.equal(input(h).props.value, state.draft)
  assert.equal(h.component('AgentComposer').props.options.temperature, 0.7)
  assert.ok(h.nodes().some(n => n.type === 'button' && textOf(n).includes('notes.txt')))
  assert.equal(h.nodes().filter(n => nameOf(n) === 'ModelChannelSwitcher').length, 2, 'upper and lower models use the same provider state')
})

test('task PATCH remains single-flight through a same-sid unmount/reopen; old finally cannot repaint or unlock another context', async t => {
  const h = await fixture(t), gate = deferred()
  await h.open(targetFor.ai); await h.main().openWorkbenchAction('workspace'); await settle()
  h.overrides.set('patch /agent/sessions/a/tasks/task-1', () => gate.promise)
  const task = () => h.nodes().find(n => n.type === 'input' && n.props?.['data-task-id'] === 'task-1')
  const old = task(); const { pending } = await h.invoke(old, 'onChange', { target: Object.assign(old.el, { type: 'checkbox', checked: true }) })
  await h.navigate('contacts'); await h.open(targetFor.ai); await h.main().openWorkbenchAction('workspace'); await settle()
  assert.equal(task().props.disabled, true); assert.equal(h.workspace.isTaskUpdatePending('a', 'task-1'), true)
  gate.resolve(response({ id: 'task-1', title: 'Review', status: 'done' })); await pending; await settle()
  assert.equal(h.workspace.isTaskUpdatePending('a', 'task-1'), false); assert.equal(task().props.checked, true)
  assert.equal(h.requests.filter(r => r[0] === 'patch' && r[1].includes('/task-1')).length, 1)
})

test('real SSE continues while bare navigation hides the canvas; stop/clear are not navigation side effects', async t => {
  const h = await fixture(t)
  await h.open(targetFor.ai); await type(h, 'An explicit test turn')
  await click(h, input(h), 'onKeydown', { key: 'Enter', keyCode: 13, isComposing: false })
  for (let i = 0; i < 8 && !h.streams.length; i++) await settle()
  assert.equal(h.streams.length, 1); assert.equal(h.agent.streaming, true)
  h.streams[0].frame('meta', { runId: 'run-0001', sessionId: 'a', model: 'synthetic-only' })
  await settle(); await h.navigate('contacts'); defaultCanvas(h)
  h.streams[0].frame('delta', { runId: 'run-0001', text: 'Owned real reducer response' })
  h.streams[0].frame('done', { runId: 'run-0001', finishReason: 'completed' }); h.streams[0].end()
  await settle(); await settle()
  assert.equal(h.agent.streaming, false)
  assert.ok(h.agent.messages.some(m => m.content.includes('Owned real reducer response')))
  assert.ok(!h.requests.some(r => r[0] === 'delete' || String(r[1]).endsWith('/cancel')))
})

for (const exit of ['aba', 'account', 'unmount']) {
  test(`clear confirmation cannot spend a destructive request after ${exit}`, async t => {
    const h = await fixture(t), gate = deferred()
    await h.open(targetFor.ai); h.confirm = () => gate.promise
    // The transport boundary is the same object used by the real dialog callback.
    globalThis.workbenchNavigationTest.confirm = h.confirm
    const pending = command(h, 'clear'); await settle()
    if (exit === 'aba') { await h.navigate('contacts'); await h.open(targetFor.ai) }
    if (exit === 'account') { h.account(22); h.account(11); await settle() }
    if (exit === 'unmount') { await h.router.push('/settings'); await settle() }
    gate.resolve('confirm'); await pending; await settle()
    assert.ok(!h.requests.some(r => r[0] === 'delete')); assert.ok(h.notices.some(n => n[0] === 'close'))
  })
}

test('Command-N success is an explicit new-session target, not a bare AI navigation or automatic turn', async t => {
  const h = await fixture(t)
  await h.key('n', { metaKey: true }); await settle(); await settle()
  assert.equal(h.agent.sessionId, 'new'); assert.equal(selected(h).sessionId, 'new')
  assert.equal(h.router.currentRoute.value.query.sessionId, 'new'); assert.ok(input(h))
  assert.equal(h.requests.filter(r => r[0] === 'fetch').length, 0)
})

test('cancel aborts the create POST, unlocks immediately and keeps a late row from unlocking the next create', async t => {
  const h = await fixture(t), firstGate = deferred(), secondGate = deferred()
  let firstSignal, secondSignal
  h.overrides.set('post /agent/sessions', (body, config) => { firstSignal = config.signal; return firstGate.promise })
  const first = h.main().newAgentSession(); await settle()
  assert.ok(firstSignal instanceof AbortSignal)
  assert.equal(h.agent.switching, true)

  await h.navigate('contacts')
  assert.equal(firstSignal.aborted, true, 'the same signal reaches and aborts the HTTP request')
  assert.equal(h.agent.switching, false, 'the cancelled request releases its store lock before settling')
  await h.navigate('ai')

  h.overrides.set('post /agent/sessions', (body, config) => { secondSignal = config.signal; return secondGate.promise })
  const second = h.main().newAgentSession(); await settle()
  assert.ok(secondSignal instanceof AbortSignal)
  assert.equal(h.agent.switching, true)
  h.sessions.push({ sessionId: 'late-first', title: 'Late first', parentSessionId: null, originRunId: null })
  firstGate.resolve(response({ sessionId: 'late-first', title: 'Late first', parentSessionId: null, originRunId: null }))
  await first; await settle()
  assert.ok(h.agent.sessions.some(row => row.sessionId === 'late-first'), 'a valid late response may remain in history')
  assert.equal(h.agent.sessionId, 'a', 'the late response cannot select its session')
  assert.equal(h.agent.switching, true, 'the old request cannot release the newer create lock')

  h.sessions.push({ sessionId: 'late-second', title: 'Current create', parentSessionId: null, originRunId: null })
  secondGate.resolve(response({ sessionId: 'late-second', title: 'Current create', parentSessionId: null, originRunId: null }))
  await second; await settle()
  assert.equal(h.agent.sessionId, 'late-second')
  assert.equal(h.agent.switching, false)
})

test('guard-refused session navigation remains retryable and does not POST twice', async t => {
  const h = await fixture(t), gate = deferred()
  let rejectTarget = true
  h.router.beforeEach(to => rejectTarget && to.query.sessionId === 'guarded-session' ? false : true)
  h.overrides.set('post /agent/sessions', () => gate.promise)
  const pending = h.main().newAgentSession(); await settle()
  h.sessions.push({ sessionId: 'guarded-session', title: 'Guarded session', parentSessionId: null, originRunId: null })
  gate.resolve(response({ sessionId: 'guarded-session', title: 'Guarded session', parentSessionId: null, originRunId: null }))
  await pending; await settle()
  assert.equal(h.component('Main').component.provides.agentCreation.value.phase, 'error',
    `route=${h.router.currentRoute.value.fullPath}; target=${h.agent.sessionId}; creation=${JSON.stringify(h.component('Main').component.provides.agentCreation.value)}`)
  assert.equal(h.router.currentRoute.value.query.sessionId, undefined)
  assert.equal(h.requests.filter(row => row[0] === 'post' && row[1] === '/agent/sessions').length, 1)

  rejectTarget = false
  await h.main().retryAgentCreation(); await settle()
  assert.equal(h.router.currentRoute.value.query.sessionId, 'guarded-session')
  assert.equal(h.agent.sessionId, 'guarded-session')
  assert.equal(h.requests.filter(row => row[0] === 'post' && row[1] === '/agent/sessions').length, 1, 'retry hydrates the confirmed sid without creating another session')
})

test('dismissing a deferred create failure replaces its stale session URL and keeps history/cache', async t => {
  const h = await fixture(t, { path: '/main?view=ai&sessionId=a' }), gate = deferred()
  await settle(); await settle()
  const cachedBefore = JSON.parse(JSON.stringify(h.agent.messagesBySessionId.a))
  h.overrides.set('post /agent/sessions', () => gate.promise)
  const pending = h.main().newAgentSession(); await settle()
  gate.reject(new Error('synthetic create failure'))
  await pending; await settle()
  assert.equal(h.component('Main').component.provides.agentCreation.value.phase, 'error')
  assert.equal(h.router.currentRoute.value.query.sessionId, 'a')

  await h.main().dismissAgentCreation()
  assert.equal(h.router.currentRoute.value.query.view, 'ai')
  assert.equal(h.router.currentRoute.value.query.sessionId, undefined)
  defaultCanvas(h)
  assert.equal(h.agent.sessionId, 'a')
  assert.deepEqual(h.agent.messagesBySessionId.a, cachedBefore)
  assert.ok(h.agent.sessions.some(row => row.sessionId === 'a'))
})

test('a delayed creation preserves a later explicit same-sid open instead of replacing its real session pointer', async t => {
  const h = await fixture(t), gate = deferred()
  h.overrides.set('post /agent/sessions', () => gate.promise)
  const pending = h.main().newAgentSession(); await settle()
  await h.open(targetFor.ai); assert.equal(selected(h).sessionId, 'a')
  h.sessions.push({ sessionId: 'created-late', title: 'Created late' }); gate.resolve(response({ sessionId: 'created-late' }))
  await pending; await settle()
  assert.equal(h.agent.sessionId, 'a'); assert.equal(selected(h).sessionId, 'a'); assert.ok(h.component('AgentChatView'))
  assert.ok(h.agent.sessions.some(s => s.sessionId === 'created-late'))
})

test('the original welcome input emits into one owned new session and its real SSE stream', async t => {
  const h = await fixture(t, { path: '/main?view=chats' }), home = h.component('HomeWelcome')
  await click(h, home, 'onUpdate:modelValue', 'An explicit welcome turn')
  await h.invoke(home, 'onSubmit', 'An explicit welcome turn')
  for (let i = 0; i < 10 && !h.streams.length; i++) await settle()
  assert.equal(h.streams.length, 1); assert.equal(h.agent.sessionId, 'new'); assert.ok(h.component('AgentComposer'))
  h.streams[0].frame('meta', { runId: 'welcome-0001', sessionId: 'new' })
  h.streams[0].frame('delta', { runId: 'welcome-0001', text: 'Welcome result' })
  h.streams[0].frame('done', { runId: 'welcome-0001', finishReason: 'completed' }); h.streams[0].end()
  await settle(); await settle()
  assert.ok(h.agent.messages.some(m => m.role === 'user' && m.content === 'An explicit welcome turn'))
  assert.equal(h.component('MiddlePanel').props.welcomeDraft, '')
  assert.deepEqual(h.workspace.attachments, []); assert.deepEqual(h.workspace.tasks, [], 'a new session never borrows the old workspace')
  assert.ok(!h.requests.some(r => r[0] === 'put' && /\/scope$/.test(r[1])))
})

test('welcome-creation ABA keeps the unsent draft and owned history without sending or selecting the late sid', async t => {
  const h = await fixture(t, { path: '/main?view=chats' }), gate = deferred(), home = h.component('HomeWelcome')
  await click(h, home, 'onUpdate:modelValue', 'Keep my welcome draft')
  h.overrides.set('post /agent/sessions', () => gate.promise)
  await h.invoke(home, 'onSubmit', 'Keep my welcome draft')
  await h.navigate('groups'); await h.navigate('chats')
  h.sessions.push({ sessionId: 'welcome-late', title: 'Welcome late' }); gate.resolve(response({ sessionId: 'welcome-late' }))
  await settle(); await settle(); defaultCanvas(h)
  assert.equal(h.agent.sessionId, 'a'); assert.ok(h.agent.sessions.some(s => s.sessionId === 'welcome-late'))
  assert.equal(h.component('HomeWelcome').props.modelValue, 'Keep my welcome draft')
  assert.equal(h.requests.filter(r => r[0] === 'fetch').length, 0)
})

test('first-session upload migrates the same in-memory draft and the returned attachment id', async t => {
  const h = await fixture(t, { cacheSid: null })
  await h.open({ kind: 'agent', sessionId: null }); await type(h, 'First-session unsent input')
  await click(h, h.nodes().find(n => n.type === 'input' && n.props?.type === 'file'), 'onChange', { target: { value: 'notes', files: [new File(['abc'], 'notes.txt')] } })
  assert.equal(h.agent.sessionId, 'new'); assert.equal(input(h).props.value, 'First-session unsent input')
  assert.deepEqual(h.agent.getComposerState('new').selection, ['uploaded-new'])
  await h.navigate('contacts'); await h.open({ kind: 'agent', sessionId: 'new' })
  assert.equal(input(h).props.value, 'First-session unsent input')
  assert.equal(h.requests.filter(r => r[0] === 'fetch').length, 0)
})

test('a genuine pre-stream failure restores the original draft; account ABA removes temporary input/options', async t => {
  const h = await fixture(t)
  await h.open(targetFor.ai); await type(h, 'Restore after scope service failure')
  h.overrides.set('get /agent/scope/resources', async () => { throw new Error('Scope unavailable') })
  await click(h, input(h), 'onKeydown', { key: 'Enter', keyCode: 13, isComposing: false }); await settle()
  assert.equal(input(h).props.value, 'Restore after scope service failure')
  assert.equal(h.agent.getComposerState('a').draft, 'Restore after scope service failure')
  assert.equal(h.requests.filter(r => r[0] === 'fetch').length, 0)
  h.account(22); h.account(11); await settle(); defaultCanvas(h)
  assert.equal(h.agent.getComposerState('a'), null)
})

test('upper and lower model controls share the existing provider selection and reject an embedding id', async t => {
  const h = await fixture(t)
  await h.open(targetFor.ai)
  h.agentProviders.chatProviders.push({ id: 22, purpose: 'chat', displayName: 'Second synthetic channel', defaultModel: 'synthetic-two' }); await settle()
  let models = h.nodes().filter(n => nameOf(n) === 'ModelChannelSwitcher')
  await click(h, models[0], 'onSelect', 22)
  models = h.nodes().filter(n => nameOf(n) === 'ModelChannelSwitcher')
  assert.equal(models.length, 2); assert.equal(h.agent.activeProviderId, 22)
  for (const model of models) assert.equal(model.props.activeId ?? model.props['active-id'], 22)
  await click(h, models[1], 'onSelect', 999); assert.equal(h.agent.activeProviderId, 22)
})

test('retry reauthorization cannot leave a hidden confirmation or send a late model turn', async t => {
  const h = await fixture(t), gate = deferred()
  await h.open(targetFor.ai)
  h.agent.messages = [{ id: 'q', role: 'user', content: 'Original question' }, { id: 'r', role: 'assistant', runId: 'retry-0001',
    content: 'Original answer', status: 'interrupted', userMessageId: 'q', trace: [], options: {},
    scopeSelection: { targets: [], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } } }]
  let confirmations = 0
  globalThis.workbenchNavigationTest.confirm = () => { ++confirmations; return gate.promise }
  await settle()
  const { pending } = await h.invoke(h.button(n => n.props?.['aria-label'] === 'Retry answer'))
  await settle(); assert.equal(confirmations, 1)
  await h.navigate('contacts'); await h.navigate('ai'); defaultCanvas(h)
  gate.resolve('confirm'); await pending; await settle()
  assert.equal(h.requests.filter(r => r[0] === 'fetch').length, 0)
  assert.equal(h.workspace.scopeConfirmed, false); assert.ok(h.notices.some(n => n[0] === 'close'))
})

test('the real original IM input keeps unsent text through bare navigation and same-chat reopen, without persisting secrets', async t => {
  const h = await fixture(t)
  await h.open(targetFor.chats)
  const editor = () => h.nodes().find(n => nameOf(n) === 'ElInput' && n.props?.type === 'textarea')
  await click(h, editor(), 'onUpdate:modelValue', 'Keep original IM draft')
  assert.equal(h.chat.getInputDraft(41), 'Keep original IM draft')
  await h.navigate('contacts'); defaultCanvas(h); await h.open(targetFor.chats)
  assert.equal(editor().props.modelValue, 'Keep original IM draft')
  assert.ok(![...h.values.values()].some(v => v.includes('Keep original IM draft')))
  h.account(22); h.account(11); await settle(); defaultCanvas(h)
  assert.equal(h.chat.getInputDraft(41), '')
})

for (const exit of ['aba', 'account', 'unmount']) {
  test(`profile creation continuation cannot navigate after ${exit}`, async t => {
    const h = await fixture(t, { path: '/user/33' }), gate = deferred()
    h.overrides.set('post /chats/direct', () => gate.promise)
    const { pending } = await h.invoke(h.nodes().find(n => n.type === 'button' && n.props?.onClick?.name === 'startChat'))
    if (exit === 'aba') { await h.router.push('/user/34'); await settle(); await h.router.push('/user/33'); await settle() }
    if (exit === 'account') { h.account(22); h.account(11); await settle() }
    if (exit === 'unmount') { await h.router.push('/settings'); await settle() }
    gate.resolve({ data: h.direct }); await pending; await settle()
    assert.equal(h.router.currentRoute.value.name, exit === 'unmount' ? 'Settings' : 'UserProfile')
    assert.equal(h.chat.activeChat, null); assert.equal(h.component('MessageInput'), undefined)
  })
}

test('original IM file metadata and send event remain intact; a hidden upload completion cannot send to a later canvas', async t => {
  const h = await fixture(t)
  await h.open(targetFor.chats)
  const upload = h.component('FileUpload'), data = { name: 'owned.txt', type: 'text/plain', fileId: 'owned-file', size: 3,
    downloadUrl: 'https://synthetic.invalid/owned.txt', previewUrl: 'https://synthetic.invalid/preview' }
  await click(h, upload, 'onComplete', data)
  const optimistic = h.messages.getMessages(41).find(m => m.fileId === 'owned-file')
  assert.equal(optimistic.fileName, 'owned.txt'); assert.equal(optimistic.mimeType, 'text/plain'); assert.equal(optimistic.previewUrl, data.previewUrl)
  const sends = h.requests.filter(r => r[0] === 'socket').length
  await h.navigate('contacts'); await click(h, upload, 'onComplete', data)
  assert.equal(h.requests.filter(r => r[0] === 'socket').length, sends)
})

test('a first owned sid does not discard pending provider normalization or its unsent draft', async t => {
  const h = await fixture(t, { cacheSid: null }), gate = deferred()
  h.agent.activeProviderId = 9
  h.agentProviders.loaded = false; h.agentProviders.loading = true; h.agentProviders.lastError = null
  h.agentProviders.fetchAll = async () => {
    await gate.promise
    h.agentProviders.loaded = true; h.agentProviders.loading = false; h.agentProviders.lastError = null
    return true
  }
  await h.open({ kind: 'agent', sessionId: null }); await type(h, 'Keep first-session draft')
  await click(h, h.nodes().find(n => n.type === 'input' && n.props?.type === 'file'), 'onChange', { target: { value: 'notes', files: [new File(['abc'], 'notes.txt')] } })
  gate.resolve(); await settle(); await settle()
  assert.equal(h.agent.sessionId, 'new')
  assert.equal(h.agent.activeProviderId, null, 'an unavailable saved provider is cleared after the owned list loads')
  const model = h.nodes().find(node => nameOf(node) === 'ModelChannelSwitcher')
  assert.equal(model.props.activeId ?? model.props['active-id'], 21, 'the real default provider remains selected in the UI')
  assert.equal(input(h).props.value, 'Keep first-session draft')
})

test('external loss of an IM/AI display selection returns to the patterned canvas without clearing data', async t => {
  const h = await fixture(t)
  await h.open(targetFor.chats); h.chat.clearActiveChat(); await settle(); defaultCanvas(h)
  assert.equal(h.agent.sessionId, 'a')
  await h.open(targetFor.ai); h.agent.sessionId = null; await settle(); defaultCanvas(h)
  assert.ok(h.agent.messagesBySessionId.a, 'a lost display target is not a cache deletion')
})

// Final directed reviewer regressions: only the four confirmed remaining issues.
test('S1 draft, returned attachment and default parameters survive Command-N S2 then S1', async t => {
  const h = await fixture(t)
  await h.open(targetFor.ai); await type(h, 'S1 complete unsent draft')
  await click(h, h.nodes().find(n => n.type === 'input' && n.props?.type === 'file'), 'onChange', { target: { value: 'notes', files: [new File(['abc'], 'notes.txt')] } })
  const original = h.agent.getComposerState('a')
  await h.key('n', { metaKey: true }); await settle(); await settle()
  assert.equal(h.agent.sessionId, 'new')
  assert.equal(h.agent.getComposerState('a').draft, original.draft)
  assert.deepEqual(h.agent.getComposerState('a').selection, original.selection)
  await h.open(targetFor.ai)
  assert.equal(input(h).props.value, original.draft)
  assert.deepEqual(h.agent.getComposerState('a').selection, ['uploaded-a'])
  assert.deepEqual(h.component('AgentComposer').props.options, original.options)
})

test('parent parameter restoration never overwrites S1; real same-bucket clear/delete/account reset still clear input', async t => {
  const h = await fixture(t)
  await h.open(targetFor.ai); await type(h, 'S1 tuned draft')
  await command(h, 'tune'); await settle()
  h.nodes().find(n => n.type === 'input' && n.props?.name === 'temperature').props['onUpdate:modelValue'](0.7)
  await click(h, h.nodes().find(n => n.type === 'form' && n.props?.onSubmit), 'onSubmit')
  await click(h, h.nodes().find(n => n.type === 'input' && n.props?.type === 'file'), 'onChange', { target: { value: 'notes', files: [new File(['abc'], 'notes.txt')] } })
  const original = h.agent.getComposerState('a')
  // Exercise synchronous sid/parameter watchers before a new bucket exists.
  await h.agent.newSession(); await settle(); await h.open(targetFor.ai)
  assert.equal(input(h).props.value, original.draft)
  assert.deepEqual(h.agent.getComposerState('a').selection, original.selection)
  assert.equal(h.component('AgentComposer').props.options.temperature, 0.7)
  await h.agent.clearConversation(); await settle()
  assert.equal(input(h).props.value, ''); assert.equal(h.agent.getComposerState('a')?.selection.length || 0, 0)
  h.overrides.set('delete /agent/sessions/a', async () => { h.sessions.splice(h.sessions.findIndex(s => s.sessionId === 'a'), 1); return response({ deleted: true }) })
  await h.agent.deleteSession('a'); await settle(); defaultCanvas(h)
  assert.equal(h.agent.getComposerState('a'), null)
  h.agent.saveComposerState(null, { draft: 'Account-only draft', selection: [], options: original.options }, h.user.captureSession())
  h.account(22); h.account(11); await settle()
  assert.equal(h.agent.getComposerState(null), null)
})

test('actual RoleList late load after same-item/Command-5/ABA stays at the companion default', async () => {
  for (const exit of ['same', 'shortcut', 'aba']) {
    const h = await mountWorkbench(), gate = deferred(), loaded = []
    try {
      await h.open(targetFor.companion)
      h.companion.ownerEpoch = 1; h.companion.activeRoleId = 7; h.companion.isUserCurrent = id => id === h.user.currentUser.id
      h.companion.setActiveRole = async (_, id) => { h.companion.activeRoleId = id; h.companion.activeRole = { id, name: 'Loaded role' }; await gate.promise; loaded.push(id) }
      const selectRole = await roleSelector(h), pending = selectRole({ id: 8 }); await settle()
      if (exit === 'same') await h.navigate('companion')
      if (exit === 'shortcut') await h.key('5', { metaKey: true })
      if (exit === 'aba') { await h.navigate('contacts'); await h.navigate('companion') }
      gate.resolve(); await pending; await settle()
      defaultCanvas(h); assert.deepEqual(loaded, [8]); assert.equal(h.companion.activeRoleId, 8)
    } finally { await h.close() }
  }
})

test('actual RoleList normal explicit selection opens after its owned role data load', async t => {
  const h = await fixture(t), gate = deferred(), loaded = []
  await h.open(targetFor.companion)
  h.companion.ownerEpoch = 1; h.companion.activeRoleId = 7; h.companion.isUserCurrent = id => id === h.user.currentUser.id
  h.companion.setActiveRole = async (_, id) => { h.companion.activeRoleId = id; h.companion.activeRole = { id, name: 'Loaded role' }; await gate.promise; loaded.push(id) }
  const selectRole = await roleSelector(h), pending = selectRole({ id: 8 }); await settle()
  gate.resolve(); await pending; await settle()
  assert.deepEqual(loaded, [8]); assert.equal(selected(h).id, 8); assert.ok(h.component('RoleChatView'))
})

test('first send/upload writes owned sessionId without remounting; Settings return restores S1, bare history does not', async () => {
  for (const operation of ['upload', 'send']) {
    const h = await mountWorkbench({ cacheSid: null })
    try {
      await h.open({ kind: 'agent', sessionId: null }); await type(h, `First ${operation} draft`)
      if (operation === 'upload') await click(h, h.nodes().find(n => n.type === 'input' && n.props?.type === 'file'), 'onChange', { target: { value: 'notes', files: [new File(['abc'], 'notes.txt')] } })
      else {
        await click(h, input(h), 'onKeydown', { key: 'Enter', keyCode: 13, isComposing: false })
        for (let i = 0; i < 10 && !h.streams.length; i++) await settle()
        assert.equal(h.streams.length, 1)
        h.streams[0].frame('meta', { runId: 'first-0001', sessionId: 'new' }); h.streams[0].frame('done', { runId: 'first-0001', finishReason: 'completed' }); h.streams[0].end()
      }
      await settle(); await settle()
      assert.equal(h.router.currentRoute.value.query.sessionId, 'new'); assert.equal(h.router.currentRoute.value.query.chatId, undefined)
      assert.equal(selected(h).sessionId, 'new')
      await h.router.push('/settings'); await settle(); await history(h, -1)
      assert.equal(h.agent.sessionId, 'new'); assert.equal(selected(h).sessionId, 'new'); assert.ok(h.component('AgentChatView'))
      if (operation === 'upload') assert.deepEqual(h.agent.getComposerState('new').selection, ['uploaded-new'])
      await h.navigate('contacts'); await h.navigate('ai'); defaultCanvas(h)
      await history(h, -1); defaultCanvas(h); await history(h, 1); defaultCanvas(h)
    } finally { await h.close() }
  }
})

test('late first-sid completion after bare AI cannot replace its URL or guess the stored session', async t => {
  const h = await fixture(t, { cacheSid: null }), gate = deferred()
  await h.open({ kind: 'agent', sessionId: null }); await type(h, 'Leave before first upload')
  h.overrides.set('post /agent/sessions', () => gate.promise)
  const { pending } = await h.invoke(h.nodes().find(n => n.type === 'input' && n.props?.type === 'file'), 'onChange', { target: { value: 'notes', files: [new File(['abc'], 'notes.txt')] } })
  await h.navigate('ai')
  h.sessions.push({ sessionId: 'late-first', title: 'Late first' }); gate.resolve(response({ sessionId: 'late-first' }))
  await pending; await settle(); defaultCanvas(h)
  assert.equal(h.router.currentRoute.value.query.sessionId, undefined); assert.equal(h.router.currentRoute.value.query.chatId, undefined)
  assert.equal(h.agent.sessionId, 'late-first')
})

async function mobileContacts(t) {
  const h = await fixture(t, { width: 390, path: '/main?view=contacts' })
  const contacts = [{ id: 31, nickname: 'A' }, { id: 32, nickname: 'B' }]
  const chats = contacts.map((c, i) => ({ id: 51 + i, type: 'DIRECT', name: c.nickname, contactId: c.id, members: [{ id: 11 }, { id: c.id, nickname: c.nickname }] }))
  const gates = contacts.map(() => deferred()); h.chat.chats = []; h.contacts.contacts = contacts
  h.overrides.set('post /chats/direct', (_, config) => gates[config.params.contactId === 31 ? 0 : 1].promise)
  for (const chat of chats) h.overrides.set(`get /chats/${chat.id}`, async () => ({ data: chat }))
  const first = await h.invoke(h.component('ContactList'), 'onSelect', contacts[0])
  const last = await h.invoke(h.component('ContactList'), 'onSelect', contacts[1])
  return { h, chats, gates, pending: [first.pending, last.pending] }
}

test('mobile A then B opens B for both response orders and retains both created chats', async () => {
  for (const order of [[0, 1], [1, 0]]) {
    const cleanups = [], t = { after: fn => cleanups.push(fn) }, { h, chats, gates, pending } = await mobileContacts(t)
    try {
      for (const i of order) { gates[i].resolve({ data: chats[i] }); await pending[i]; await settle() }
      assert.equal(h.chat.activeChat.id, 52); assert.equal(selected(h).id, 52)
      assert.deepEqual(h.chat.chats.map(c => c.id).sort(), [51, 52])
    } finally { for (const cleanup of cleanups) await cleanup() }
  }
})

test('mobile last-target failure/ABA never falls back to A and keeps the completed chat records', async () => {
  for (const exit of ['failure', 'aba']) {
    const cleanups = [], t = { after: fn => cleanups.push(fn) }, { h, chats, gates, pending } = await mobileContacts(t)
    try {
      if (exit === 'failure') h.overrides.set('get /chats/52', async () => { throw new Error('B unavailable') })
      else { await h.navigate('groups'); await h.navigate('contacts') }
      for (const i of [1, 0]) { gates[i].resolve({ data: chats[i] }); await pending[i]; await settle() }
      defaultCanvas(h); assert.deepEqual(h.chat.chats.map(c => c.id).sort(), [51, 52])
      if (exit === 'failure') assert.ok(h.notices.some(n => n[0] === 'error'))
    } finally { for (const cleanup of cleanups) await cleanup() }
  }
})

test('C3 directory→IM→owned AI handoff preserves hydration, complete attachment, task metadata and unconfirmed scope on desktop/mobile', async () => {
  for (const width of [1440, 390]) for (const origin of ['contacts', 'groups']) {
    const h = await mountWorkbench({ width })
    try {
      await h.open(targetFor[origin])
      const chat = origin === 'contacts' ? h.direct : h.group
      await click(h, h.component(origin === 'contacts' ? 'ContactDetail' : 'GroupDetail'), origin === 'contacts' ? 'onMessage' : 'onEnter', origin === 'contacts' ? h.contact : h.group)
      assert.equal(selected(h).kind, 'chat')
      h.overrides.set('get /agent/sessions/new/attachments', async () => response([{ id: 'att-sync', fileName: 'full-summary.md', sourceKey: 'synthetic-source' }]))
      h.overrides.set('get /agent/sessions/new/tasks', async () => response([{ id: 'synced-task', title: 'Review', status: 'pending', owner: 'Synthetic peer', dueAt: '2026-12-20T09:00:00Z', scheduleConfirmed: false, sourceKey: 'synthetic-source' }]))
      // Opening IM legitimately marks it read. Start the handoff-only transport
      // ledger here; the unchanged no-PUT/no-send assertion covers every handoff step.
      h.requests.length = 0
      const { pending } = await h.invoke(h.component('MiddlePanel'), 'onHandoffToWorkbench', {
        chat, title: 'Synced extraction', draftText: 'Continue from the complete extraction', attachmentId: 'att-sync', attachmentName: 'full-summary.md', taskCount: 1
      })
      await pending; await settle()
      assert.equal(h.router.currentRoute.value.query.sessionId, 'new')
      assert.equal(selected(h).kind, 'agent'); assert.equal(selected(h).sessionId, 'new')
      assert.ok(h.component('AgentChatView')); assert.ok(h.component('AgentComposer'))
      assert.equal(input(h).props.value, 'Continue from the complete extraction')
      assert.deepEqual(h.agent.getComposerState('new').selection, ['att-sync'])
      assert.equal(h.workspace.scopeConfirmed, false)
      assert.deepEqual(h.workspace.scopeSelection.targets, origin === 'groups' ? [{ type: 'group', id: 77 }] : [])
      assert.equal(h.workspace.handoffNotice.attachmentId, 'att-sync')
      assert.equal(h.workspace.tasks[0].owner, 'Synthetic peer')
      assert.equal(h.workspace.tasks[0].scheduleConfirmed, false)
      assert.equal(h.requests.filter(r => r[0] === 'put' || r[0] === 'fetch').length, 0, 'handoff only preselects, never confirms/saves/sends')
    } finally { await h.close() }
  }
})

test('C3 handoff late creation is invalidated by same-item, external ABA, account ABA and unmount', async () => {
  for (const exit of ['same', 'aba', 'account', 'unmount']) {
    const h = await mountWorkbench(), gate = deferred()
    try {
      await h.open(targetFor.chats)
      h.overrides.set('post /agent/sessions', () => gate.promise)
      h.requests.length = 0 // Exclude only the completed IM setup/read receipt.
      const { pending } = await h.invoke(h.component('MiddlePanel'), 'onHandoffToWorkbench', { chat: h.direct, draftText: 'Never apply late' })
      if (exit === 'same') await h.navigate('chats')
      if (exit === 'aba') { await h.navigate('groups'); await h.navigate('chats') }
      if (exit === 'account') { h.account(22); h.account(11); await settle() }
      if (exit === 'unmount') h.app.unmount()
      h.sessions.push({ sessionId: 'late-handoff', title: 'Late owned history' }); gate.resolve(response({ sessionId: 'late-handoff' }))
      await pending; await settle()
      if (exit !== 'unmount') defaultCanvas(h)
      assert.equal(h.requests.filter(r => r[0] === 'put' || r[0] === 'fetch').length, 0)
      assert.equal(h.agent.getComposerState('late-handoff')?.draft || '', '')
    } finally { await h.close() }
  }
})

test('C3 handoff scope hydration and private extraction reject later AI/IM same-item generations', async () => {
  {
    const h = await mountWorkbench(), gate = deferred()
    try {
      await h.open(targetFor.chats)
      h.overrides.set('get /agent/sessions/new/scope', () => gate.promise)
      h.requests.length = 0 // Exclude only the completed IM setup/read receipt.
      const { pending } = await h.invoke(h.component('MiddlePanel'), 'onHandoffToWorkbench', { chat: h.direct, draftText: 'No stale scope prefill' })
      await settle(); assert.equal(selected(h).sessionId, 'new')
      await h.navigate('ai'); defaultCanvas(h)
      gate.resolve(response({ bindingVersion: 1, sessionGeneration: 1, selection: { targets: [], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } } }))
      await pending; await settle(); defaultCanvas(h)
      assert.equal(h.agent.getComposerState('new')?.draft || '', '')
      assert.equal(h.requests.filter(r => r[0] === 'put' || r[0] === 'fetch').length, 0)
    } finally { await h.close() }
  }
  {
    const h = await mountWorkbench(), gate = deferred()
    try {
      await h.open(targetFor.chats)
      h.overrides.set('post /agent/chats/41/summarize', () => gate.promise)
      const previous = h.component('ChatAiActions').component.exposed
      const pending = previous.trigger('summary'); await settle()
      await h.navigate('chats'); await h.open(targetFor.chats)
      gate.resolve(response({ summary: 'Late private result' })); await pending; await settle()
      assert.notEqual(h.component('ChatAiActions').component.exposed, previous)
      assert.equal(h.nodes().some(n => textOf(n).includes('Late private result')), false)
      assert.equal(h.chat.getInputDraft(41), '')
    } finally { await h.close() }
  }
})

test('C3 schedule object PATCH remains single-flight across unmount/reopen and refreshes all authoritative task fields', async t => {
  const h = await fixture(t), gate = deferred()
  h.tasks[0] = { ...h.tasks[0], owner: 'Synthetic peer', dueAt: '2026-12-20T09:00:00Z', scheduleConfirmed: false, sourceKey: 'synthetic-source' }
  await h.open(targetFor.ai); await h.main().openWorkbenchAction('tasks'); await settle()
  h.overrides.set('patch /agent/sessions/a/tasks/task-1', () => gate.promise)
  const button = h.nodes().find(n => n.type === 'button' && textOf(n) === en.chat.ai.confirmSchedule)
  const { pending } = await h.invoke(button)
  assert.equal(h.workspace.isTaskUpdatePending('a', 'task-1'), true)
  await h.navigate('ai'); await h.open(targetFor.ai); await h.main().openWorkbenchAction('tasks'); await settle()
  assert.equal(h.workspace.isTaskUpdatePending('a', 'task-1'), true)
  const reopened = h.nodes().find(n => n.type === 'input' && n.props?.['data-task-id'] === 'task-1')
  assert.equal(reopened.props.disabled, true)
  h.tasks[0] = { ...h.tasks[0], scheduleConfirmed: true }; gate.resolve(response(h.tasks[0]))
  await pending; await settle()
  assert.equal(h.workspace.isTaskUpdatePending('a', 'task-1'), false)
  assert.equal(h.workspace.tasks[0].scheduleConfirmed, true)
  assert.equal(h.workspace.tasks[0].owner, 'Synthetic peer')
  assert.deepEqual(h.requests.find(r => r[0] === 'patch')[2], { dueAt: '2026-12-20T09:00:00Z', scheduleConfirmed: true })
})
