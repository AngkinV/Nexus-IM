import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { describe, it } from 'node:test'
import {
  MAX_WORKBENCH_DRAFT_CHARS,
  SUMMARY_REQUEST,
  TODO_EXTRACT_REQUEST,
  buildReplySuggestRequest,
  buildChatAiRequest,
  captureChatAiRequest,
  describeChatAiError,
  isChatAiRetryCurrent,
  redactChatAiDiagnostic,
  resolveChatAiProvider,
  verifyChatAiReadEvidence,
  buildSyncAttachmentFile,
  buildSyncAttachmentMarkdown,
  buildSyncSourceKey,
  buildSyncTaskItems,
  buildWorkbenchHandoff,
  codeBlockLines,
  copyToClipboard,
  executeWorkbenchHandoff,
  filterAuthorizedScopeTargets,
  formatTaskDueAt,
  isLivePendingAgentReply,
  isTaskScheduleConfirmed,
  isValidServerMessageId,
  isValidTaskDueAt,
  localInputToIsoInstant,
  mapChatAiErrorKey,
  parseReplySuggestResult,
  parseSummaryResult,
  parseTodoExtractResult,
  pickReplySuggestTarget,
  resolveHandoffTargets,
  shouldCancelHandoffOnNavigation,
  splitMessageCodeBlocks,
  summarizeTaskProgress,
  syncChatResultToWorkbench,
  toDateTimeLocalInput
} from './chatAi.mjs'
import { mainLocation, readMainState } from '../../router/navigation.js'

const PUBLIC_REVISION_A = 'a'.repeat(64)
const PUBLIC_REVISION_B = 'b'.repeat(64)
const channelFixture = (changes = {}) => ({ id: 19, purpose: 'chat', isDefault: true,
  provider: 'fixture', defaultModel: 'business-model', revision: PUBLIC_REVISION_A, ...changes })
const snapshotFixture = (mode = 'summary', options = {}) => captureChatAiRequest({
  owner: 7, chatId: 5, mode, provider: resolveChatAiProvider([channelFixture()], 19), options,
  selectedProviderId: 19, sessionRevision: 4, path: '/main?view=chats', navigation: 3 })
const readFixture = (snapshot, ids = [11, 12]) => ({ providerId: snapshot.providerId,
  providerRevision: snapshot.providerRevision,
  messageCount: ids.length, ...(snapshot.mode === 'reply' ? { targetMessageId: snapshot.payload.targetMessageId } : {}),
  readEvidence: { operationType: { summary: 'CHAT_SUMMARY', todos: 'TODO_EXTRACT', reply: 'REPLY_SUGGEST' }[snapshot.mode],
    actorUserId: 7, chatId: 5, sessionId: 'as_oneshot_fixture', runId: 'run_modeb_001', scopeKey: 'a'.repeat(64),
    sessionGeneration: 1, targetMessageId: snapshot.mode === 'reply' ? snapshot.payload.targetMessageId : null,
    messageIds: ids, successfulCallIds: ['read-1'] } })

describe('current-chat provider, explicit retry and actual reading evidence (SOURCE only)', () => {
  it('uses only owned chat-channel metadata, never falls back from an explicit missing choice', () => {
    const channels = [channelFixture(), channelFixture({ id: 20, purpose: 'embedding', isDefault: false }),
      channelFixture({ id: 21, isDefault: false, defaultModel: 'chosen-other-model' })]
    assert.equal(resolveChatAiProvider(channels, 21).providerId, 21)
    assert.equal(resolveChatAiProvider(channels, null).providerId, 19)
    assert.throws(() => resolveChatAiProvider(channels, 20))
    assert.throws(() => resolveChatAiProvider(channels, 999))
    assert.throws(() => resolveChatAiProvider([channelFixture({ defaultModel: '' })], 19))
    assert.throws(() => resolveChatAiProvider([], null))
    assert.throws(() => resolveChatAiProvider(channels, true))
  })

  it('captures concrete model and immutable private-only payloads without granting scope or writes', () => {
    for (const mode of ['summary', 'todos', 'reply']) {
      const snapshot = snapshotFixture(mode, { targetMessageId: 17, visibility: 'PUBLISH_TO_CHAT', scopeConfirmed: true })
      assert.equal(snapshot.payload.providerId, 19)
      assert.equal(snapshot.providerRevision, PUBLIC_REVISION_A)
      assert.equal(snapshot.payload.expectedProviderRevision, PUBLIC_REVISION_A)
      assert.equal(snapshot.payload.visibility, 'PRIVATE_ONLY')
      assert.ok(Object.isFrozen(snapshot) && Object.isFrozen(snapshot.payload))
      for (const key of ['scopeConfirmed', 'scopeSelection', 'writeConfirmed', 'source', 'agentAckAuthorized']) {
        assert.equal(Object.hasOwn(snapshot.payload, key), false)
      }
      if (mode === 'reply') assert.equal(snapshot.payload.targetMessageId, 17)
    }
    assert.throws(() => buildChatAiRequest('reply', { providerId: 19, expectedProviderRevision: PUBLIC_REVISION_A, targetMessageId: 'temporary' }))
  })

  it('keeps exact payload on retry and invalidates owner/chat/navigation/session/model changes including ABA epochs', () => {
    const snapshot = snapshotFixture('reply', { targetMessageId: 17 })
    const current = { owner: 7, chatId: 5, sessionRevision: 4, path: '/main?view=chats', navigation: 3,
      selectedProviderId: 19, provider: resolveChatAiProvider([channelFixture()], 19) }
    assert.equal(isChatAiRetryCurrent(snapshot, current), true)
    const payload = snapshot.payload
    for (const change of [{ owner: 8 }, { chatId: 6 }, { sessionRevision: 5 }, { path: '/settings' },
      { navigation: 4 }, { selectedProviderId: 20 },
      { provider: resolveChatAiProvider([channelFixture({ revision: PUBLIC_REVISION_B })], 19) }]) {
      assert.equal(isChatAiRetryCurrent(snapshot, { ...current, ...change }), false)
    }
    assert.equal(snapshot.payload, payload)
    assert.equal(snapshot.payload.targetMessageId, 17)
  })

  it('derives successful unique read counts, keeping zero distinct from unknown and refusing wrong targets', () => {
    const snapshot = snapshotFixture()
    assert.equal(verifyChatAiReadEvidence(readFixture(snapshot), snapshot).messageCount, 2)
    assert.equal(verifyChatAiReadEvidence(readFixture(snapshot, []), snapshot).messageCount, 0)
    assert.equal(verifyChatAiReadEvidence({ providerId: 19, messageCount: 0 }, snapshot).ok, false)
    const duplicate = readFixture(snapshot, [11, 11])
    assert.equal(verifyChatAiReadEvidence(duplicate, snapshot).ok, false)
    const wrongCount = readFixture(snapshot); wrongCount.messageCount = 9999
    assert.equal(verifyChatAiReadEvidence(wrongCount, snapshot).ok, false)
    const reply = snapshotFixture('reply', { targetMessageId: 17 })
    assert.equal(verifyChatAiReadEvidence(readFixture(reply, [17]), reply).ok, true)
    assert.equal(verifyChatAiReadEvidence(readFixture(reply, [18]), reply).ok, false)
  })

  it('rejects wrong provider, actor, chat, operation, untyped IDs, or missing successful call IDs', () => {
    const snapshot = snapshotFixture()
    for (const change of [{ actorUserId: 8 }, { actorUserId: true }, { actorUserId: '7' }, { chatId: 6 },
      { operationType: 'REPLY_SUGGEST' }, { messageIds: ['11'] }, { messageIds: [true] },
      { scopeKey: 'unknown' }, { successfulCallIds: [] }]) {
      const data = readFixture(snapshot); Object.assign(data.readEvidence, change)
      assert.equal(verifyChatAiReadEvidence(data, snapshot).ok, false)
    }
    assert.equal(verifyChatAiReadEvidence({ ...readFixture(snapshot), providerId: 20 }, snapshot).ok, false)
  })

  it('preserves structured model reasons while removing credential text from displayed diagnostics', () => {
    const error = { response: { status: 502, data: { code: 'AGENT_MODEL_50202',
      message: 'Rate limited Bearer synthetic-token sk-synthetic-private',
      details: { reason: 'RATE_LIMIT', finishReason: 'length', retryAfterSeconds: 2,
        outputError: '{"api_key":"synthetic key with spaces"} https://provider.invalid/?access_token=fixture-value' } } } }
    const diagnostic = describeChatAiError(error)
    assert.equal(diagnostic.key, 'modelError.RATE_LIMIT')
    assert.match(diagnostic.detail, /AGENT_MODEL_50202.*HTTP 502.*length/)
    assert.equal(diagnostic.retryAfterSeconds, 2)
    assert.doesNotMatch(JSON.stringify(diagnostic), /synthetic-token|sk-synthetic-private|synthetic key with spaces|user:secret|token=value/)
    assert.equal(describeChatAiError(new Error('unstructured private transport')).message, '')
    assert.equal(describeChatAiError({ code: 'UNRECOGNIZED_PRIVATE_TEXT', message: 'do not display' }).detail, '')
    assert.doesNotMatch(redactChatAiDiagnostic('password="a value" token=abc'), /a value|abc/)
  })

  it('carries actual todo counts without coercing missing reading into zero', () => {
    assert.equal(parseTodoExtractResult({ todos: [], messageCount: 0 }).messageCount, 0)
    assert.equal(parseTodoExtractResult({ todos: [{ task: 'real task' }], messageCount: 3 }).messageCount, 3)
    assert.equal(Object.hasOwn(parseTodoExtractResult({ todos: [] }), 'messageCount'), false)
  })

  it('keeps explicit retry wiring, private adoption and sourceKey sync while not auto-sending', async () => {
    const source = await readFile(new URL('./ChatAiActions.vue', import.meta.url), 'utf8')
    assert.match(source, /@click="retryRequest"/)
    assert.match(source, /performRequest\(lastRequest.value.mode, \{\}, lastRequest.value\)/)
    assert.match(source, /snapshot.chatId, snapshot.payload/)
    assert.match(source, /verifyChatAiReadEvidence\(data, snapshot\)/)
    assert.match(source, /errorDiagnostic.value = describeChatAiError\(error\)/)
    assert.match(source, /\(\) => agent.activeProviderId/)
    assert.match(source, /lastRequest.value = null/)
    assert.match(source, /emit\('prefillInput', suggestion\)/)
    assert.match(source, /buildSyncSourceKey/)
    assert.doesNotMatch(source, /agent\.sendMessage|replyPublish\(|confirmScope\(/)
  })
})

describe('provider revision snapshot contracts (SOURCE only)', () => {
  it('requires the actual public 64-hex revision, never updatedAt or an empty fallback', () => {
    for (const revision of [undefined, null, '', 'v1', 'g'.repeat(64), 'a'.repeat(63), true, ' ' + PUBLIC_REVISION_A, PUBLIC_REVISION_A + '\n', PUBLIC_REVISION_A + '\r\n']) {
      assert.throws(() => resolveChatAiProvider([channelFixture({ revision, updatedAt: '2026-12-21T04:00:00Z' })], 19),
        error => error.reason === 'CONFIG')
    }
    assert.throws(() => buildChatAiRequest('summary', { providerId: 19 }), error => error.reason === 'CONFIG')
    assert.throws(() => captureChatAiRequest({ owner: 7, chatId: 5, mode: 'summary',
      provider: { providerId: 19, key: 'legacy-without-revision' } }), error => error.reason === 'CONFIG')
  })

  it('captures the public revision immutably and refuses same-ID drift before an explicit retry dispatch', () => {
    const snapshot = snapshotFixture('reply', { targetMessageId: 17, expectedProviderRevision: PUBLIC_REVISION_B })
    const payload = snapshot.payload
    assert.equal(snapshot.providerRevision, PUBLIC_REVISION_A)
    assert.equal(payload.expectedProviderRevision, PUBLIC_REVISION_A)
    const changed = resolveChatAiProvider([channelFixture({ revision: PUBLIC_REVISION_B, defaultModel: 'changed-model' })], 19)
    const context = { owner: 7, chatId: 5, sessionRevision: 4, path: '/main?view=chats', navigation: 3,
      selectedProviderId: 19, provider: changed }
    let syntheticDispatches = 0
    if (isChatAiRetryCurrent(snapshot, context)) syntheticDispatches++
    assert.equal(syntheticDispatches, 0)
    assert.equal(isChatAiRetryCurrent(snapshot, context), false)
    assert.equal(snapshot.payload, payload)
    assert.equal(snapshot.payload.providerId, 19)
    assert.equal(snapshot.payload.targetMessageId, 17)
    assert.equal(snapshot.payload.expectedProviderRevision, PUBLIC_REVISION_A)
    assert.ok(Object.isFrozen(snapshot) && Object.isFrozen(payload))
  })

  it('does not replace a deleted or changed explicit provider with another default', () => {
    const snapshot = snapshotFixture()
    const other = channelFixture({ id: 20, revision: PUBLIC_REVISION_B })
    assert.throws(() => resolveChatAiProvider([other], 19))
    const changed = resolveChatAiProvider([channelFixture({ isDefault: false, revision: PUBLIC_REVISION_B }), other], 19)
    assert.equal(changed.providerId, 19)
    assert.equal(changed.providerRevision, PUBLIC_REVISION_B)
    assert.equal(snapshot.payload.providerId, 19)
    assert.equal(snapshot.payload.expectedProviderRevision, PUBLIC_REVISION_A)
  })

  it('requires the returned actual revision to match the frozen selection for every action', () => {
    for (const mode of ['summary', 'todos', 'reply']) {
      const snapshot = snapshotFixture(mode, { targetMessageId: 17 })
      const data = readFixture(snapshot, mode === 'reply' ? [17] : [11, 12])
      assert.equal(verifyChatAiReadEvidence(data, snapshot).ok, true)
      assert.equal(verifyChatAiReadEvidence({ ...data, providerRevision: PUBLIC_REVISION_B }, snapshot).ok, false)
      const missing = { ...data }; delete missing.providerRevision
      assert.equal(verifyChatAiReadEvidence(missing, snapshot).ok, false)
      assert.equal(verifyChatAiReadEvidence({ ...data, providerId: 20 }, snapshot).ok, false)
    }
  })

  it('keeps ordinary legacy parsing and payloads without promoting them to revision-snapshot evidence', () => {
    const legacyReply = buildReplySuggestRequest(17)
    assert.equal(Object.hasOwn(SUMMARY_REQUEST, 'expectedProviderRevision'), false)
    assert.equal(Object.hasOwn(TODO_EXTRACT_REQUEST, 'expectedProviderRevision'), false)
    assert.equal(Object.hasOwn(legacyReply, 'expectedProviderRevision'), false)
    assert.equal(parseSummaryResult({ summary: 'Legacy summary', messageCount: 2 }).ok, true)
    assert.equal(parseTodoExtractResult({ todos: [] }).status, 'empty')
    assert.equal(parseReplySuggestResult({ draft: 'Legacy reply' }).ok, true)
    const snapshot = snapshotFixture('reply', { targetMessageId: 17 })
    const legacy = { ...snapshot, providerRevision: undefined, payload: { ...legacyReply, providerId: 19 } }
    const context = { owner: 7, chatId: 5, sessionRevision: 4, path: '/main?view=chats', navigation: 3,
      selectedProviderId: 19, provider: resolveChatAiProvider([channelFixture()], 19) }
    assert.equal(isChatAiRetryCurrent(legacy, context), false)
    assert.equal(verifyChatAiReadEvidence(readFixture(snapshot, [17]), legacy).ok, false)
  })
})

describe('chatAi contract payloads & result parsing', () => {
  it('locks summarize and todoExtract requests to #22 standard private-only payloads', () => {
    assert.deepEqual(SUMMARY_REQUEST, {
      summaryRangeType: 'LAST_N_MESSAGES',
      rangeValue: 80,
      outputStyle: 'BULLET',
      visibility: 'PRIVATE_ONLY'
    })
    assert.deepEqual(TODO_EXTRACT_REQUEST, {
      summaryRangeType: 'LAST_N_MESSAGES',
      rangeValue: 24,
      visibility: 'PRIVATE_ONLY'
    })
  })

  it('requires non-empty string for summary and treats blank/missing summary as invalid output failure', () => {
    const ok = parseSummaryResult({
      summary: '  - Discussed release checklist  ',
      participants: ['Alice', '  ', 123, 'Bob'],
      messageCount: 12,
      toolCalls: [],
      usage: { totalTokens: 100 }
    })
    assert.equal(ok.ok, true)
    assert.equal(ok.status, 'ready')
    assert.equal(ok.summary, '- Discussed release checklist')
    assert.deepEqual(ok.participants, ['Alice', 'Bob'])
    assert.equal(ok.messageCount, 12)

    for (const invalid of [null, undefined, {}, { summary: '' }, { summary: '   \n\t ' }, { summary: 42 }]) {
      const parsed = parseSummaryResult(invalid)
      assert.equal(parsed.ok, false)
      assert.equal(parsed.errorKey, 'chat.ai.errorInvalidOutput')
    }
  })

  it('distinguishes valid empty todos [] from null/malformed failure payloads', () => {
    const empty = parseTodoExtractResult({ todos: [], rawAnswer: '[]', toolCalls: [], usage: {} })
    assert.deepEqual(empty, { ok: true, status: 'empty', todos: [] })

    const ready = parseTodoExtractResult({
      todos: [{ owner: 'Dev', task: 'Update API docs', dueAt: '2026-12-15', confidence: 0.9 }],
      rawAnswer: '...'
    })
    assert.equal(ready.ok, true)
    assert.equal(ready.status, 'ready')
    assert.equal(ready.todos.length, 1)
    assert.deepEqual(ready.todos[0], {
      owner: 'Dev',
      task: 'Update API docs',
      dueAt: '2026-12-15',
      confidence: 0.9
    })

    for (const broken of [
      null,
      {},
      { todos: null },
      { todos: 'not-array' },
      { todos: [null] },
      { todos: [{ task: '' }] },
      { todos: [{ owner: 'Dev' }] }
    ]) {
      const parsed = parseTodoExtractResult(broken)
      assert.equal(parsed.ok, false)
      assert.equal(parsed.errorKey, 'chat.ai.errorInvalidOutput')
    }
  })

  it('maps backend error status/codes to localized safe keys without exposing raw messages', () => {
    assert.equal(
      mapChatAiErrorKey({
        response: { status: 400, data: { code: 'AGENT_PARAM_40001', details: { reason: 'CONFIG' }, message: 'sk-secret-key' } }
      }),
      'chat.ai.errorModelNotConfigured'
    )
    assert.equal(
      mapChatAiErrorKey({
        response: { status: 403, data: { code: 'AGENT_AUTHZ_40301', message: 'internal authz trace' } }
      }),
      'chat.ai.errorForbidden'
    )
    assert.equal(
      mapChatAiErrorKey({
        response: { status: 502, data: { code: 'AGENT_MODEL_50202', details: { finishReason: 'invalid_output' } } }
      }),
      'chat.ai.errorModelFailed'
    )
    assert.equal(
      mapChatAiErrorKey({
        response: { status: 504, data: { code: 'AGENT_TIMEOUT_50401', details: { finishReason: 'timeout' } } }
      }),
      'chat.ai.errorTimeout'
    )
    assert.equal(mapChatAiErrorKey(new Error('raw upstream secret')), 'chat.ai.errorFailed')
  })
})

describe('peer target resolution & post-mount workbench handoff', () => {
  it('resolves group chat id, direct contactId, verified members fallback, and never guesses missing peer ID', () => {
    assert.deepEqual(resolveHandoffTargets({ id: 88, type: 'GROUP' }, 1), [{ type: 'group', id: 88 }])
    assert.deepEqual(resolveHandoffTargets({ id: 12, type: 'DIRECT', contactId: 42 }, 1), [{ type: 'contact', id: 42 }])
    assert.deepEqual(
      resolveHandoffTargets({ id: 12, type: 'DIRECT', contactId: null, members: [{ userId: 1 }, { userId: 99 }] }, 1),
      [{ type: 'contact', id: 99 }]
    )
    assert.deepEqual(
      resolveHandoffTargets({ id: 12, type: 'DIRECT', contactId: null, members: [{ id: 1 }, { id: 77 }] }, 1),
      [{ type: 'contact', id: 77 }]
    )
    assert.deepEqual(resolveHandoffTargets({ id: 12, type: 'DIRECT', contactId: null, members: [] }, 1), [])
    assert.deepEqual(resolveHandoffTargets({ id: 12, type: 'DIRECT', contactId: null, members: [{ userId: 2 }, { userId: 3 }] }, 1), [])
  })

  it('waits for hydration before loadScope/setScope/prefill, keeps scopeConfirmed=false, and never auto-confirms or sends', async () => {
    const events = []
    let releaseHydration
    const hydrationPromise = new Promise(resolve => { releaseHydration = resolve })

    const workspace = {
      scopeSelection: { targets: [], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'Asia/Shanghai' } },
      scopeConfirmed: false,
      scopeResources: { contacts: [{ id: 42 }], groups: [{ id: 88 }] },
      select(sid) { events.push(`select:${sid}`) },
      async loadScope(sid) {
        events.push(`loadScope:${sid}`)
        this.scopeSelection = { targets: [], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } }
      },
      setScope(selection) {
        events.push(`setScope:${JSON.stringify(selection)}`)
        this.scopeSelection = selection
        this.scopeConfirmed = false
      },
      confirmScope() { events.push('FORBIDDEN:confirmScope') },
      saveScope() { events.push('FORBIDDEN:saveScope') }
    }

    let prefilled = null
    const longDraft = 'x'.repeat(MAX_WORKBENCH_DRAFT_CHARS + 250)
    const handoffPromise = executeWorkbenchHandoff({
      sid: 'sid-real-1',
      targets: [{ type: 'contact', id: 42 }, { type: 'group', id: 999 }],
      draftText: longDraft,
      waitReady: async () => {
        events.push('waitReady:start')
        await hydrationPromise
        events.push('waitReady:done')
      },
      isCurrent: () => true,
      workspace,
      nextTick: async () => { events.push('nextTick') },
      prefill: text => {
        events.push(`prefill:${text.length}`)
        prefilled = text
        return true
      }
    })

    await Promise.resolve()
    assert.deepEqual(events, ['waitReady:start'])
    releaseHydration()
    const ok = await handoffPromise

    assert.equal(ok, true)
    assert.equal(workspace.scopeConfirmed, false)
    assert.deepEqual(workspace.scopeSelection.targets, [{ type: 'contact', id: 42 }])
    assert.equal(prefilled.length, MAX_WORKBENCH_DRAFT_CHARS)
    assert.equal(events.some(e => e.startsWith('FORBIDDEN:')), false)
    assert.deepEqual(events, [
      'waitReady:start',
      'waitReady:done',
      'select:sid-real-1',
      'loadScope:sid-real-1',
      'setScope:{"targets":[{"type":"contact","id":42}],"timeRange":{"fromInclusive":null,"toExclusive":null,"timeZone":"UTC"}}',
      'nextTick',
      `prefill:${MAX_WORKBENCH_DRAFT_CHARS}`
    ])
  })

  it('aborts handoff cleanly when session/owner/nav becomes stale during hydration or scope load', async () => {
    let current = true
    let prefillCalled = false
    let setScopeCalled = false
    const workspace = {
      scopeSelection: { targets: [], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } },
      scopeResources: { contacts: [{ id: 42 }], groups: [] },
      select() {},
      async loadScope() { current = false },
      setScope() { setScopeCalled = true }
    }
    const ok = await executeWorkbenchHandoff({
      sid: 'sid-stale',
      targets: [{ type: 'contact', id: 42 }],
      draftText: 'draft',
      waitReady: () => Promise.resolve(),
      isCurrent: () => current,
      workspace,
      nextTick: () => Promise.resolve(),
      prefill: () => { prefillCalled = true }
    })
    assert.equal(ok, false)
    assert.equal(setScopeCalled, false)
    assert.equal(prefillCalled, false)
  })

  it('filters targets strictly against loaded scopeResources and builds non-placeholder titles', () => {
    assert.deepEqual(
      filterAuthorizedScopeTargets([{ type: 'group', id: 10 }, { type: 'contact', id: 20 }], { groups: [{ id: '10' }], contacts: [] }),
      [{ type: 'group', id: 10 }]
    )
    const handoff = buildWorkbenchHandoff({
      mode: 'summary',
      chatName: 'Engineering',
      result: { summary: '- Item A' },
      labels: { summaryTitle: 'Chat Summary', summaryPromptLead: 'Continue:' }
    })
    assert.equal(handoff.title, 'Engineering · Chat Summary')
    assert.equal(handoff.draftText, 'Continue:\n\n- Item A')
  })

  it('cancels handoff on ABA leave-and-return before newSession resolves (prefill = 0) and preserves expected internal AI switch (prefill = 1)', async () => {
    const createHandoffHarness = ({ mobile = false } = {}) => {
      const state = {
        path: '/main?view=chats',
        activeView: 'chats',
        chatId: 12,
        contactId: null,
        groupId: null,
        owner: 'u_1',
        revision: 1,
        sessionId: 'old-sid',
        handoffRequest: 0,
        handoffDestination: null,
        handoffSessionId: null,
        handoffBusy: false,
        prefills: [],
        setScopeCalls: 0,
        scopeConfirmed: true
      }

      const workspace = {
        scopeSelection: { targets: [], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'Asia/Shanghai' } },
        scopeResources: { contacts: [{ id: 42 }], groups: [] },
        select() {},
        async loadScope() {
          this.scopeSelection = { targets: [], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'Asia/Shanghai' } }
        },
        setScope(selection) {
          state.setScopeCalls += 1
          this.scopeSelection = selection
          state.scopeConfirmed = false
        }
      }

      const syncNavWatcher = () => {
        if (!state.handoffBusy && state.handoffDestination === null && state.handoffSessionId === null) return
        if (!shouldCancelHandoffOnNavigation({
          destination: state.handoffDestination,
          path: state.path,
          chatId: state.chatId,
          contactId: state.contactId,
          groupId: state.groupId,
          aiChatId: 'ai-assistant'
        })) return
        state.handoffRequest += 1
        state.handoffDestination = null
        state.handoffSessionId = null
        state.handoffBusy = false
      }

      const navigate = ({ path = state.path, activeView = state.activeView, chatId = state.chatId, contactId = state.contactId, groupId = state.groupId } = {}) => {
        state.path = path
        state.activeView = activeView
        state.chatId = chatId
        state.contactId = contactId
        state.groupId = groupId
        syncNavWatcher()
      }

      const runHandoff = async ({ newSession, waitReady = () => Promise.resolve(), draftText = 'Follow up draft' }) => {
        const request = ++state.handoffRequest
        const startOwner = state.owner
        const startRevision = state.revision
        const startPath = state.path
        const startChatId = state.chatId
        const sameAccount = () => state.owner === startOwner && state.revision === startRevision
        const stillOnSource = () =>
          request === state.handoffRequest &&
          sameAccount() &&
          state.path === startPath &&
          String(state.chatId) === String(startChatId)
        const stillOnAi = sid =>
          request === state.handoffRequest &&
          sameAccount() &&
          state.activeView === 'ai' &&
          state.handoffDestination !== null &&
          state.path === state.handoffDestination &&
          state.handoffSessionId === sid &&
          state.sessionId === sid

        state.handoffDestination = null
        state.handoffSessionId = null
        state.handoffBusy = true
        try {
          const sid = await newSession()
          state.sessionId = sid
          if (!stillOnSource() || state.sessionId !== sid) return false
          state.handoffSessionId = sid
          state.handoffDestination = '/main?view=ai'
          navigate({ path: '/main?view=ai', activeView: 'ai', chatId: mobile ? null : 'ai-assistant', contactId: null, groupId: null })
          if (!stillOnAi(sid)) return false
          if (mobile) navigate({ chatId: 'ai-assistant' })
          if (!stillOnAi(sid) || state.chatId !== 'ai-assistant') return false
          const prepOwner = state.owner
          const prepRevision = state.revision
          return await executeWorkbenchHandoff({
            sid,
            targets: [{ type: 'contact', id: 42 }],
            draftText,
            waitReady,
            isCurrent: () =>
              state.activeView === 'ai' &&
              state.owner === prepOwner &&
              state.revision === prepRevision &&
              state.sessionId === sid &&
              stillOnAi(sid),
            workspace,
            nextTick: () => Promise.resolve(),
            prefill: text => {
              state.prefills.push(text)
              return true
            }
          })
        } finally {
          if (request === state.handoffRequest) {
            state.handoffDestination = null
            state.handoffSessionId = null
            state.handoffBusy = false
          }
        }
      }

      return { state, workspace, navigate, runHandoff }
    }

    // 1. ABA: user leaves source chat and comes back before newSession resolves -> prefill must be 0
    const aba = createHandoffHarness()
    let resolveAbaSession
    const abaPending = aba.runHandoff({
      newSession: () => new Promise(resolve => { resolveAbaSession = resolve })
    })
    aba.navigate({ chatId: 99 })
    aba.navigate({ chatId: 12 })
    resolveAbaSession('sid-aba')
    assert.equal(await abaPending, false)
    assert.equal(aba.state.prefills.length, 0)
    assert.equal(aba.state.setScopeCalls, 0)
    assert.equal(aba.state.activeView, 'chats')

    // 2. Expected internal AI switch (desktop & mobile) -> prefill = 1, scopeConfirmed = false, draft applied
    for (const mobile of [false, true]) {
      const ok = createHandoffHarness({ mobile })
      const finished = await ok.runHandoff({
        newSession: async () => 'sid-expected',
        draftText: 'Continue:\n\n- Action 1'
      })
      assert.equal(finished, true)
      assert.equal(ok.state.prefills.length, 1)
      assert.equal(ok.state.prefills[0], 'Continue:\n\n- Action 1')
      assert.equal(ok.state.scopeConfirmed, false)
      assert.deepEqual(ok.workspace.scopeSelection.targets, [{ type: 'contact', id: 42 }])
    }

    // 3. Same-account session revision change during hydration -> prefill = 0, setScope = 0
    const revChanged = createHandoffHarness()
    let releaseHydration
    const revPending = revChanged.runHandoff({
      newSession: async () => 'sid-rev',
      waitReady: () => new Promise(resolve => { releaseHydration = resolve })
    })
    await Promise.resolve()
    await Promise.resolve()
    revChanged.state.revision += 1
    releaseHydration()
    assert.equal(await revPending, false)
    assert.equal(revChanged.state.prefills.length, 0)
    assert.equal(revChanged.state.setScopeCalls, 0)
  })
})

describe('workbench live pending reply loader predicate', () => {
  it('returns false when agent.streaming is false even if a restored empty message still has status=streaming', () => {
    const staleEmpty = { id: 'm-last', role: 'assistant', status: 'streaming', content: '', error: null }
    assert.equal(
      isLivePendingAgentReply(staleEmpty, { lastReplyId: 'm-last', streaming: false, runState: 'running' }),
      false
    )
    assert.equal(
      isLivePendingAgentReply(staleEmpty, { lastReplyId: 'm-last', streaming: true, runState: 'running' }),
      true
    )
    assert.equal(
      isLivePendingAgentReply(staleEmpty, { lastReplyId: 'm-newer', streaming: true, runState: 'running' }),
      false
    )
    assert.equal(
      isLivePendingAgentReply({ ...staleEmpty, content: 'hello' }, { lastReplyId: 'm-last', streaming: true, runState: 'running' }),
      false
    )
    assert.equal(
      isLivePendingAgentReply({ ...staleEmpty, error: { code: 'ERR' } }, { lastReplyId: 'm-last', streaming: true, runState: 'running' }),
      false
    )
    for (const terminal of ['interrupted', 'cancelled', 'limited', 'failed', 'partial', 'stop_requested', 'done', 'completed']) {
      assert.equal(
        isLivePendingAgentReply(staleEmpty, { lastReplyId: 'm-last', streaming: true, runState: terminal }),
        false
      )
    }
  })
})

describe('message fenced code parsing & clipboard await semantics', () => {
  it('returns null for normal text without closed fenced code blocks and splits closed code fences safely', () => {
    assert.equal(splitMessageCodeBlocks('plain hello @alice https://example.com'), null)
    assert.equal(splitMessageCodeBlocks('unclosed ```js\nconst x = 1'), null)

    const segments = splitMessageCodeBlocks('Before\n```js\nconst x = 1\n```\nAfter')
    assert.deepEqual(segments, [
      { type: 'text', text: 'Before\n' },
      { type: 'code', lang: 'js', code: 'const x = 1' },
      { type: 'text', text: '\nAfter' }
    ])
  })

  it('awaits clipboard.writeText before resolving and propagates real clipboard failures', async () => {
    let written = null
    const resolved = await copyToClipboard('real text', {
      async writeText(val) { written = val }
    })
    assert.equal(resolved, true)
    assert.equal(written, 'real text')

    await assert.rejects(
      () => copyToClipboard('real text', { async writeText() { throw new Error('Permission denied') } }),
      /Permission denied/
    )
    await assert.rejects(() => copyToClipboard('real text', null), /Clipboard API unavailable/)
  })
})

describe('static wiring & locale parity checks', () => {
  it('ensures zh.json and en.json are valid JSON with matching chat.ai keys', async () => {
    const zh = JSON.parse(await readFile(new URL('../../locales/zh.json', import.meta.url), 'utf8'))
    const en = JSON.parse(await readFile(new URL('../../locales/en.json', import.meta.url), 'utf8'))
    assert.deepEqual(Object.keys(zh.chat.ai).sort(), Object.keys(en.chat.ai).sort())
    for (const key of ['copyText', 'copyCode', 'codeLines', 'copied', 'copyFailed', 'refreshingMessages']) {
      assert.equal(typeof zh.chat[key], 'string')
      assert.equal(typeof en.chat[key], 'string')
    }
  })

  it('verifies no auto confirmScope/saveScope/sendMessage inside ChatAiActions, MiddlePanel, or handoff wiring', async () => {
    const chatAiSfc = await readFile(new URL('./ChatAiActions.vue', import.meta.url), 'utf8')
    const agentChatSfc = await readFile(new URL('../agent/AgentChatView.vue', import.meta.url), 'utf8')
    const mainSfc = await readFile(new URL('../../views/Main.vue', import.meta.url), 'utf8')
    const middleSfc = await readFile(new URL('../layout/MiddlePanel.vue', import.meta.url), 'utf8')
    const msgListSfc = await readFile(new URL('./MessageList.vue', import.meta.url), 'utf8')
    const msgInputSfc = await readFile(new URL('./MessageInput.vue', import.meta.url), 'utf8')

    assert.equal(chatAiSfc.includes('confirmScope'), false)
    assert.equal(chatAiSfc.includes('saveScope'), false)
    assert.equal(chatAiSfc.includes('sendMessage'), false)
    assert.equal(chatAiSfc.includes('replyPublish'), false)
    assert.equal(chatAiSfc.includes('chat-ai-meta'), false)
    assert.equal(chatAiSfc.includes('result.messageCount'), false)
    assert.equal(chatAiSfc.includes('result.participants'), false)
    assert.equal(chatAiSfc.includes('result.summary'), true)
    assert.equal(chatAiSfc.includes('result.todos'), true)
    assert.equal(chatAiSfc.includes('result.suggestions'), true)
    assert.equal(middleSfc.includes('action-btn-label'), true)
    assert.equal(middleSfc.includes('chat.ai.replySuggest'), true)
    assert.equal(msgListSfc.includes('v-html'), false)
    assert.equal(msgListSfc.includes('message-code-ln'), true)
    assert.equal(msgInputSfc.includes('defineExpose({ prefill })'), true)
    assert.match(agentChatSfc, /defineExpose\(\{[^}]*openWorkbenchAction[^}]*prepareHandoff[^}]*\}\)/)
    assert.equal(agentChatSfc.includes('captureSession().revision'), true)
    assert.equal(agentChatSfc.includes('isLivePendingAgentReply'), true)
    assert.equal(middleSfc.includes('class="chat-stage nx-chat-reference"'), true)
    assert.equal(mainSfc.includes('prepareAgentHandoff'), true)
    assert.equal(mainSfc.includes('shouldCancelHandoffOnNavigation'), true)
    assert.equal(mainSfc.includes('handoffDestination'), true)
    assert.equal(mainSfc.includes('confirmScope'), false)
    assert.equal(mainSfc.includes('saveScope'), false)
  })
})

describe('reply-suggest parsing, target selection, and code block line splitting', () => {
  it('validates positive integer server IDs and selects reply target with replyTo priority', () => {
    assert.equal(isValidServerMessageId(101), true)
    assert.equal(isValidServerMessageId('202'), true)
    assert.equal(isValidServerMessageId('temp_1'), false)
    assert.equal(isValidServerMessageId(0), false)

    const messages = [
      { id: 10, type: 'TEXT', isSelf: true, isRecalled: false },
      { id: 11, type: 'TEXT', isSelf: false, isRecalled: false },
      { id: 'temp_9', type: 'TEXT', isSelf: false, isRecalled: false },
      { id: 12, type: 'TEXT', isSelf: false, isRecalled: true },
      { id: 13, type: 'TEXT', isSelf: true, isRecalled: false }
    ]
    assert.equal(pickReplySuggestTarget(messages, null), 11)
    assert.equal(pickReplySuggestTarget(messages, { id: 10, isRecalled: false }), 10)
    assert.equal(pickReplySuggestTarget([{ id: 13, type: 'TEXT', isSelf: true, isRecalled: false }], null), 13)
    assert.deepEqual(buildReplySuggestRequest('11'), {
      targetMessageId: 11,
      tone: 'PROFESSIONAL',
      length: 'SHORT',
      visibility: 'PRIVATE_ONLY'
    })
    assert.equal(buildReplySuggestRequest('temp_9'), null)
  })

  it('parses reply-suggest draft and deduplicated alternatives, rejecting empty responses', () => {
    const ok = parseReplySuggestResult({
      draft: '  好的，我今天下午整理完同步给你。 ',
      alternatives: ['好的，我今天下午整理完同步给你。', '收到，下午确认后发你。', '  ', 123]
    })
    assert.equal(ok.ok, true)
    assert.equal(ok.draft, '好的，我今天下午整理完同步给你。')
    assert.deepEqual(ok.alternatives, ['收到，下午确认后发你。'])
    assert.deepEqual(ok.suggestions, ['好的，我今天下午整理完同步给你。', '收到，下午确认后发你。'])

    for (const bad of [null, {}, { draft: '', alternatives: [] }, { draft: '   ', alternatives: ['  '] }]) {
      const parsed = parseReplySuggestResult(bad)
      assert.equal(parsed.ok, false)
      assert.equal(parsed.errorKey, 'chat.ai.errorInvalidOutput')
    }
  })

  it('computes real line arrays for fenced code blocks without HTML injection', () => {
    assert.deepEqual(codeBlockLines('line1\nline2\r\nline3'), ['line1', 'line2', 'line3'])
    assert.deepEqual(codeBlockLines('<b>raw</b>'), ['<b>raw</b>'])
  })
})

describe('workbench full-context sync, partial retry idempotency, task progress, and schedule helpers', () => {
  it('builds deterministic sourceKey, untruncated markdown attachment, and plain-text owner task items', async () => {
    const longSummary = '要点：' + '长内容'.repeat(2000)
    const key1 = buildSyncSourceKey({ chatId: 12, mode: 'summary', result: { summary: longSummary } })
    const key2 = buildSyncSourceKey({ chatId: 12, mode: 'summary', result: { summary: longSummary } })
    assert.equal(key1, key2)
    assert.ok(key1.length <= 128)

    const zhLabels = { summaryTitle: '会话纪要', sourcePrefix: '来源会话' }
    const markdown = buildSyncAttachmentMarkdown({
      mode: 'summary',
      chatName: '研发群',
      result: { summary: longSummary },
      labels: zhLabels
    })
    assert.ok(markdown.length > MAX_WORKBENCH_DRAFT_CHARS)
    assert.ok(markdown.includes(longSummary))
    assert.ok(markdown.startsWith('# 研发群 · 会话纪要\n'))

    const file = buildSyncAttachmentFile({
      chatId: 12,
      mode: 'summary',
      chatName: '研发群',
      result: { summary: longSummary },
      labels: zhLabels
    })
    assert.equal(file.name, 'chat-summary-12.md')
    assert.equal(await file.text(), markdown)

    const enFile = buildSyncAttachmentFile({
      chatId: 12,
      mode: 'summary',
      chatName: 'R&D Group',
      result: { summary: 'English summary' },
      labels: { summaryTitle: 'Summary' }
    })
    assert.ok((await enFile.text()).startsWith('# R&D Group · Summary\n'))

    const defaultFile = buildSyncAttachmentFile({
      chatId: 12,
      mode: 'summary',
      chatName: '研发群',
      result: { summary: 'Default label fallback' }
    })
    assert.ok((await defaultFile.text()).startsWith('# 研发群 · Summary\n'))

    const items = buildSyncTaskItems({
      mode: 'todos',
      chatName: '研发群',
      result: { todos: [{ task: '补齐接口测试', owner: 'Alice', dueAt: '本周五' }] },
      labels: { sourcePrefix: '来源会话' }
    })
    assert.deepEqual(items, [{
      title: '补齐接口测试',
      detail: '来源会话: 研发群',
      owner: 'Alice',
      dueAt: '本周五',
      status: 'pending',
      scheduleConfirmed: false
    }])
  })

  it('reuses session & attachment across partial failure retries and reads back server tasks idempotently', async () => {
    let createdSessions = 0
    let uploadedFiles = 0
    let taskBatchCalls = 0
    const serverTasks = []

    const firstAttempt = await syncChatResultToWorkbench({
      chatId: 88,
      chatName: '发布群',
      mode: 'todos',
      title: '发布群 · 待办提炼',
      result: { todos: [{ task: '核对发布清单', owner: 'Bob', dueAt: '2026-12-20T10:00:00Z' }] },
      createSession: async () => { createdSessions++; return 'as_sync_1' },
      uploadAttachment: async (sid, file) => { uploadedFiles++; return { id: 'att_full_1', fileName: file.name } },
      createTasksFromItems: async () => { taskBatchCalls++; throw new Error('temporary network error') },
      listTasks: async () => serverTasks,
      isCurrent: () => true
    })

    assert.equal(firstAttempt.ok, false)
    assert.equal(firstAttempt.step, 'tasks')
    assert.equal(firstAttempt.state.sid, 'as_sync_1')
    assert.equal(firstAttempt.state.attachment.id, 'att_full_1')
    assert.equal(createdSessions, 1)
    assert.equal(uploadedFiles, 1)

    const retryAttempt = await syncChatResultToWorkbench({
      chatId: 88,
      chatName: '发布群',
      mode: 'todos',
      title: '发布群 · 待办提炼',
      result: { todos: [{ task: '核对发布清单', owner: 'Bob', dueAt: '2026-12-20T10:00:00Z' }] },
      existing: firstAttempt.state,
      createSession: async () => { createdSessions++; return 'as_sync_dup' },
      uploadAttachment: async () => { uploadedFiles++; return { id: 'att_dup' } },
      createTasksFromItems: async (sid, payload) => {
        taskBatchCalls++
        const created = [{ id: 'task_srv_1', title: payload.items[0].title, status: 'pending', sourceKey: payload.sourceKey, dueAt: payload.items[0].dueAt, scheduleConfirmed: false }]
        serverTasks.splice(0, serverTasks.length, ...created)
        return { tasks: created }
      },
      listTasks: async () => serverTasks,
      isCurrent: () => true
    })

    assert.equal(retryAttempt.ok, true)
    assert.equal(createdSessions, 1)
    assert.equal(uploadedFiles, 1)
    assert.equal(taskBatchCalls, 2)
    assert.equal(retryAttempt.state.sid, 'as_sync_1')
    assert.equal(retryAttempt.state.tasks.length, 1)
    assert.equal(retryAttempt.state.tasks[0].id, 'task_srv_1')
    assert.deepEqual(summarizeTaskProgress(retryAttempt.state.tasks), { total: 1, done: 0, percent: 0 })
    assert.deepEqual(summarizeTaskProgress([{ status: 'done' }, { status: 'pending' }]), { total: 2, done: 1, percent: 50 })
  })

  it('requires explicit-timezone absolute ISO timestamps for confirmed schedules and rejects relative/negative/invalid calendar dates', async () => {
    assert.equal(isValidTaskDueAt('2026-12-20T10:00:00Z'), true)
    assert.equal(isValidTaskDueAt('2026-12-20T18:00:00+08:00'), true)
    assert.equal(isValidTaskDueAt('2026-12-20T18:00+08:00'), true)
    for (const invalid of [
      'PT2H', 'P1D', '-PT1H', '-P2D',
      '2026-12-20', '2026-12-20T09:00',
      '2026-02-30T10:00:00Z', '2026-04-31T10:00:00+08:00',
      '2026-12-20T10:00:00+25:00', '本周五', ''
    ]) {
      assert.equal(isValidTaskDueAt(invalid), false, `expected invalid dueAt: ${invalid}`)
    }
    // Legacy/corrupt tasks with relative or raw dueAt must never render as confirmed
    assert.equal(isTaskScheduleConfirmed({ scheduleConfirmed: true, dueAt: '2026-12-20T10:00:00Z' }), true)
    assert.equal(isTaskScheduleConfirmed({ scheduleConfirmed: true, dueAt: 'PT2H' }), false)
    assert.equal(isTaskScheduleConfirmed({ scheduleConfirmed: true, dueAt: '本周五' }), false)
    assert.equal(isTaskScheduleConfirmed({ scheduleConfirmed: false, dueAt: '2026-12-20T10:00:00Z' }), false)

    assert.equal(toDateTimeLocalInput('本周五'), '')
    assert.equal(toDateTimeLocalInput('PT2H'), '')
    assert.equal(toDateTimeLocalInput('-PT1H'), '')
    assert.equal(toDateTimeLocalInput('2026-02-30T10:00:00Z'), '')
    assert.match(toDateTimeLocalInput('2026-12-20T10:00:00Z'), /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/)
    assert.equal(formatTaskDueAt('本周五'), '本周五')
    assert.equal(formatTaskDueAt('PT2H'), 'PT2H')
    assert.ok(localInputToIsoInstant('2026-12-20T10:30')?.endsWith('Z'))
    assert.equal(localInputToIsoInstant('2026-02-30T10:30'), null)
    assert.equal(localInputToIsoInstant('2026-04-31T09:00'), null)
    assert.equal(localInputToIsoInstant('PT2H'), null)

    let capturedNotice = null
    let capturedMeta = null
    const workspace = {
      scopeSelection: { targets: [], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } },
      scopeResources: { contacts: [], groups: [] },
      select() {},
      async load() {},
      async loadScope() {},
      setScope(selection) { this.scopeSelection = selection },
      setHandoffNotice(notice) { capturedNotice = notice }
    }
    const ok = await executeWorkbenchHandoff({
      sid: 'sid_unauth',
      targets: [{ type: 'contact', id: 404 }],
      chatType: 'DIRECT',
      draftText: 'follow up',
      attachmentId: 'att_1',
      attachmentName: 'chat-todos-12.md',
      taskCount: 2,
      waitReady: () => Promise.resolve(),
      isCurrent: () => true,
      workspace,
      nextTick: () => Promise.resolve(),
      prefill: (_, meta) => { capturedMeta = meta; return true }
    })
    assert.equal(ok, true)
    assert.deepEqual(workspace.scopeSelection.targets, [])
    assert.equal(capturedNotice?.scopeReason, 'target_not_authorized')
    assert.equal(capturedNotice?.attachmentId, 'att_1')
    assert.equal(capturedMeta?.attachmentId, 'att_1')
    assert.equal(capturedMeta?.scopeReason, 'target_not_authorized')
  })

  it('completes contacts->chat->ai and groups->chat->ai handoff without self-cancelling while cancelling external navigation', async () => {
    // Entering a direct chat from Contacts clears contactId/groupId query while preserving unrelated query params
    const contactChatLoc = mainLocation('chats', { view: 'contacts', contactId: '3', custom: 'keep' }, { clearDirectorySelection: true })
    assert.equal(contactChatLoc.query.view, 'chats')
    assert.equal(contactChatLoc.query.contactId, undefined)
    assert.equal(contactChatLoc.query.groupId, undefined)
    assert.equal(contactChatLoc.query.custom, 'keep')
    assert.equal(readMainState(contactChatLoc.query).contactId, null)

    // Entering a group chat from Groups clears groupId while keeping real group target resolution
    const groupChatLoc = mainLocation('chats', { view: 'groups', groupId: '9', custom: 'keep' }, { clearDirectorySelection: true })
    assert.equal(groupChatLoc.query.groupId, undefined)
    assert.equal(groupChatLoc.query.custom, 'keep')

    // Own handoff transition ticket allows clearing stale selection & moving from startPath -> ai destination
    const aiLoc = mainLocation('ai', { view: 'chats', contactId: '3', custom: 'keep' }, { clearDirectorySelection: true })
    assert.equal(aiLoc.query.view, 'ai')
    assert.equal(aiLoc.query.contactId, undefined)
    assert.equal(aiLoc.query.custom, 'keep')

    assert.equal(shouldCancelHandoffOnNavigation({
      destination: '/?view=ai&custom=keep',
      path: '/?view=chats&contactId=3&custom=keep',
      chatId: 10,
      contactId: null,
      groupId: null,
      internalTicket: 5,
      activeTicket: 5,
      startPath: '/?view=chats&contactId=3&custom=keep',
      startChatId: 10
    }), false)
    assert.equal(shouldCancelHandoffOnNavigation({
      destination: '/?view=ai&custom=keep',
      path: '/?view=ai&custom=keep',
      chatId: 'ai-assistant',
      contactId: 3,
      groupId: null,
      internalTicket: 5,
      activeTicket: 5,
      startPath: '/?view=chats&contactId=3&custom=keep',
      startChatId: 10
    }), false)
    // External navigation or different chat or mismatched ticket cancels immediately
    assert.equal(shouldCancelHandoffOnNavigation({
      destination: '/?view=ai&custom=keep',
      path: '/settings',
      chatId: 10,
      contactId: null,
      groupId: null,
      internalTicket: 5,
      activeTicket: 5,
      startPath: '/?view=chats&contactId=3&custom=keep',
      startChatId: 10
    }), true)
    assert.equal(shouldCancelHandoffOnNavigation({
      destination: '/?view=ai&custom=keep',
      path: '/?view=chats&contactId=3&custom=keep',
      chatId: 999,
      contactId: null,
      groupId: null,
      internalTicket: 5,
      activeTicket: 5,
      startPath: '/?view=chats&contactId=3&custom=keep',
      startChatId: 10
    }), true)

    // Real handoff from both direct chat (entered from contacts) and group chat (entered from groups) applies draft & scope
    for (const scenario of [
      { chat: { id: 10, type: 'DIRECT', contactId: 3 }, expected: [{ type: 'contact', id: 3 }], resources: { contacts: [{ type: 'contact', id: 3 }], groups: [] } },
      { chat: { id: 9, type: 'GROUP' }, expected: [{ type: 'group', id: 9 }], resources: { contacts: [], groups: [{ type: 'group', id: 9 }] } }
    ]) {
      const targets = resolveHandoffTargets(scenario.chat, 1)
      let prefilled = ''
      const workspace = {
        scopeSelection: { targets: [], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } },
        scopeResources: scenario.resources,
        select() {},
        async load() {},
        async loadScope() {},
        setScope(selection) { this.scopeSelection = selection },
        setHandoffNotice() {}
      }
      const ok = await executeWorkbenchHandoff({
        sid: `sid_${scenario.chat.id}`,
        targets,
        chatType: scenario.chat.type,
        draftText: '带入工作台草稿',
        waitReady: () => Promise.resolve(),
        isCurrent: () => true,
        workspace,
        nextTick: () => Promise.resolve(),
        prefill: value => { prefilled = value; return true }
      })
      assert.equal(ok, true)
      assert.equal(prefilled, '带入工作台草稿')
      assert.deepEqual(workspace.scopeSelection.targets, scenario.expected)
    }
  })

  it('recovers sid & attachment across refresh via ensureSyncSession, keeps sid on abort, and returns full serverTasks across two sources', async () => {
    const sourceKeyA = buildSyncSourceKey({ chatId: 10, mode: 'todos', result: { todos: [{ task: 'A任务' }] } })
    const sourceKeyB = buildSyncSourceKey({ chatId: 10, mode: 'todos', result: { todos: [{ task: 'B任务' }] } })
    const allTasks = [
      { id: 'task_a1', title: 'A任务', status: 'pending', sourceKey: sourceKeyA },
      { id: 'task_b1', title: 'B任务', status: 'done', sourceKey: sourceKeyB }
    ]

    // 1. Mid-creation abort still preserves newly created sid on outcome.state
    let alive = true
    const aborted = await syncChatResultToWorkbench({
      chatId: 10,
      chatName: '研发群',
      mode: 'summary',
      title: '研发群 · 会话纪要',
      result: { summary: '纪要正文' },
      ensureSyncSession: async () => {
        alive = false
        return { sessionId: 'as_created_before_abort', reused: false, attachment: null, tasks: [] }
      },
      uploadAttachment: async () => { throw new Error('must not upload after abort') },
      createTasksFromItems: async () => { throw new Error('must not create tasks after abort') },
      listTasks: async () => [],
      isCurrent: () => alive
    })
    assert.equal(aborted.aborted, true)
    assert.equal(aborted.state.sid, 'as_created_before_abort')

    // 2. Refresh recovery via ensureSyncSession reuses sid + attachment without re-upload and preserves multi-source serverTasks
    let uploads = 0
    const recovered = await syncChatResultToWorkbench({
      chatId: 10,
      chatName: '研发群',
      mode: 'todos',
      title: '研发群 · 待办提炼',
      result: { todos: [{ task: 'B任务' }] },
      existing: null,
      ensureSyncSession: async ({ sourceKey }) => ({
        sessionId: 'as_shared_1',
        reused: true,
        attachment: { id: 'att_saved_b', fileName: 'chat-todos-10.md', sourceKey },
        tasks: allTasks
      }),
      uploadAttachment: async () => { uploads++; return { id: 'att_dup' } },
      createTasksFromItems: async () => ({ tasks: [allTasks[1]] }),
      listTasks: async () => allTasks,
      isCurrent: () => true
    })
    assert.equal(recovered.ok, true)
    assert.equal(uploads, 0)
    assert.equal(recovered.state.sid, 'as_shared_1')
    assert.equal(recovered.state.attachment.id, 'att_saved_b')
    // Chat UI state.tasks is projected to sourceKeyB while outcome.serverTasks preserves BOTH sources
    assert.deepEqual(recovered.state.tasks.map(t => t.id), ['task_b1'])
    assert.deepEqual(recovered.serverTasks.map(t => t.id), ['task_a1', 'task_b1'])
  })
})
