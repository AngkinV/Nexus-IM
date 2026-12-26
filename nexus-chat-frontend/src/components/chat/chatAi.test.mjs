import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { describe, it } from 'node:test'
import { normalizeMessageReadState } from '../../utils/messageReadState.mjs'
import {
  MAX_WORKBENCH_DRAFT_CHARS,
  SUMMARY_REQUEST,
  TODO_EXTRACT_REQUEST,
  READ_SUMMARY_SOURCE,
  buildReadSummaryContext,
  isCurrentReadSummaryContext,
  currentReadSummaryBinding,
  captureReadSummaryProvider,
  captureReadSummaryReferences,
  isCurrentReadSummaryReferences,
  buildReadSummaryScopeRequest,
  buildReadSummaryRequest,
  parseReadSummaryScopeAuthorization,
  parseReadSummaryContext,
  parseReadSummaryContextEvent,
  parseReadSummaryRun,
  parseReadSummaryArtifact,
  currentReadSummaryState,
  isCurrentReadSummaryState,
  verifyReadSummaryScopeAuthorization,
  verifyReadSummaryArtifactHash,
  canonicalSummaryMessageId,
  summaryAnchorReference,
  buildAnchoredSummaryContext,
  buildAnchoredSummaryRequest,
  isCurrentAnchoredSummaryContext,
  parseAnchoredSummaryContext,
  parseAnchoredSummaryContextEvent,
  parseAnchoredSummaryRun,
  parseAnchoredSummaryArtifact,
  buildReplySuggestRequest,
  buildChatAiRequest,
  captureChatAiRequest,
  describeChatAiError,
  isChatAiRetryCurrent,
  redactChatAiDiagnostic,
  resolveChatAiProvider,
  verifyChatAiReadEvidence,
  buildReplyPublishPayload,
  beginReplyPublishAttempt,
  agentDraftExpiryMillis,
  agentMessageBindingKey,
  agentMessageReference,
  agentMessageScopeKey,
  beginAgentMessageConfirmation,
  buildAgentMessageConfirmation,
  isCurrentAgentDraftContext,
  isValidAgentMessageConfirmationResponse,
  parseAuthorizedAgentMessageDraft,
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
  isValidUserReplyPublishResponse,
  localInputToIsoInstant,
  mapChatAiErrorKey,
  parseReplySuggestResult,
  parseSummaryResult,
  parseTodoExtractResult,
  pickReplySuggestTarget,
  resolveHandoffTargets,
  shouldCancelHandoffOnNavigation,
  splitMessageCodeBlocks,
  sameReplyPublishPayload,
  summarizeTaskProgress,
  syncChatResultToWorkbench,
  toDateTimeLocalInput
} from './chatAi.mjs'
import { createHash } from 'node:crypto'
import { authorizedScope } from '../agent/scopeSelection.mjs'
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

/** C2 SOURCE ONLY / NOT RUN: synthetic contracts and source wiring, no model/HTTP/browser execution. */
describe('C2 server-owned assistant message draft and explicit confirmation', () => {
  const now = Date.parse('2026-12-18T12:00:00.000Z')
  const binding = { sessionId: 'as_owned', ownerUserId: 7, targetChatId: 10, agentId: '7', providerId: 42,
    modelName: 'model-A', bindingVersion: 1, createdAt: '2026-12-18T10:00:00' }
  const scope = { bindingVersion: 1, sessionGeneration: 1, selection: { targets: [{ type: 'group', id: 10 }],
    timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } } }
  const rows = [{ id: 101, chatId: 10, revision: 7, createdAt: '2026-12-18T11:58:00', type: 'TEXT',
    content: 'Synthetic actual source', author: { type: 'USER', id: '7' } },
    { id: 102, chatId: 10, revision: 8, createdAt: '2026-12-18T11:59:00', type: 'TEXT',
      content: 'Synthetic actual reply target', author: { type: 'USER', id: '8' } }]
  const expected = { owner: '7', accountRevision: 1, sessionId: 'as_owned', chatId: '10', actorId: '7',
    bindingKey: agentMessageBindingKey(binding), scopeKey: agentMessageScopeKey(scope),
    sourceKey: agentMessageReference(rows, 101, 10).key, replyKey: agentMessageReference(rows, 102, 10).key,
    replySelectionKey: '', runId: 'run_owned_001', sourceMessageId: 101, replyToMessageId: 102 }
  const response = () => ({ authorizationId: 'deadbeef-0000-4000-8000-000000000001', payloadHash: 'a'.repeat(64),
    expiresAt: '2026-12-18T12:05:00.000001', draft: { action: 'AGENT_REPLY_PUBLISH', actor: { type: 'AGENT', id: '7' },
      invokingUserId: 7, targetChatId: 10, content: 'Canonical server draft', messageType: 'text', fileUrl: null,
      source: { trigger: 'AGENT_CONFIRMED_REPLY', agentSessionId: 'as_owned', runId: 'run_owned_001', sourceMessageId: 101 },
      replyToMessageId: 102 } })
  const parsed = () => parseAuthorizedAgentMessageDraft(response(), expected, now)

  it('accepts only a canonical server UUID and exact bound actor/owner/target/run/reference response', () => {
    const draft = parsed()
    assert.equal(draft.content, 'Canonical server draft')
    assert.equal(draft.authorizationId, response().authorizationId)
    assert.equal(draft.bindingKey, expected.bindingKey)
    assert.equal(draft.expiresAtMs, now + 300_000)
    const mutations = [data => { data.authorizationId = 'client-claim' },
      data => { data.authorizationId = 'DEADBEEF-0000-4000-8000-000000000001' },
      data => { data.authorizationId = '00000001-1-1-1-1' }, data => { data.payloadHash = 'not-a-hash' },
      data => { data.expiresAt = '2026-12-18T12:00:00' }, data => { data.expiresAt = '2026-02-30T12:05:00' },
      data => { data.draft.content = ' ' }, data => { data.draft.actor.type = 'USER' },
      data => { data.draft.actor.id = 'different-agent' }, data => { data.draft.invokingUserId = 8 },
      data => { data.draft.targetChatId = 11 }, data => { data.draft.source.agentSessionId = 'as_foreign' },
      data => { data.draft.source.runId = 'run_foreign_001' }, data => { data.draft.source.sourceMessageId = 999 },
      data => { data.draft.replyToMessageId = 999 }, data => { data.draft.source.trigger = 'USER_SEND' },
      data => { data.draft.messageType = 'image' }, data => { data.draft.fileUrl = 'client-attachment' }]
    for (const change of mutations) { const data = response(); change(data); assert.equal(parseAuthorizedAgentMessageDraft(data, expected, now), null) }
    for (const value of [null, {}, [], { draft: response().draft }]) assert.equal(parseAuthorizedAgentMessageDraft(value, expected, now), null)
    assert.equal(agentDraftExpiryMillis('2026-12-18T12:05:00'), now + 300_000)
    assert.equal(agentDraftExpiryMillis('2026-12-18T12:05:00Z'), now + 300_000)
    assert.ok(Number.isNaN(agentDraftExpiryMillis('2026-12-18T12:05:00+08:00')))
  })

  it('uses real live same-chat rows and invalidates account/session/actor/model/scope/target/reference/expiry changes', () => {
    assert.ok(agentMessageReference(rows, 101, 10))
    for (const id of ['temp-101', 0, 999]) assert.equal(agentMessageReference(rows, id, 10), null)
    for (const change of [{ isRecalled: true }, { failed: true }, { status: 'sending' }, { status: 'streaming' },
      { chatId: 11 }, { revision: null }, { revision: '7' }, { createdAt: null }]) {
      assert.equal(agentMessageReference([{ ...rows[0], ...change }], 101, 10), null)
    }
    assert.notEqual(agentMessageReference([{ ...rows[0], content: 'Changed source' }], 101, 10).key, expected.sourceKey)
    assert.equal(agentMessageBindingKey({ ...binding, bindingVersion: 0 }), null)
    assert.notEqual(agentMessageBindingKey({ ...binding, modelName: 'changed-model' }), expected.bindingKey)
    assert.equal(agentMessageScopeKey({ ...scope, bindingVersion: 0 }), null)
    assert.equal(agentMessageScopeKey({ ...scope, selection: { ...scope.selection, targets: [{ type: 'group', id: '10' }] } }), expected.scopeKey)
    const draft = parsed()
    assert.equal(isCurrentAgentDraftContext(draft, expected, now), true)
    for (const field of ['owner', 'accountRevision', 'sessionId', 'chatId', 'actorId', 'bindingKey', 'scopeKey', 'sourceKey', 'replyKey', 'replySelectionKey']) {
      assert.equal(isCurrentAgentDraftContext(draft, { ...expected, [field]: 'changed' }, now), false, field)
    }
    assert.equal(isCurrentAgentDraftContext(draft, null, now), false)
    assert.equal(isCurrentAgentDraftContext(draft, expected, draft.expiresAtMs), false)
    assert.equal(isCurrentAgentDraftContext(draft, expected, NaN), false)
  })

  it('permits one explicit confirmation and retains the same server UUID and stable key after failure', () => {
    const draft = parsed(), first = beginAgentMessageConfirmation(null, draft, 'stable-client-key')
    assert.equal(first.status, 'publishing')
    assert.deepEqual(buildAgentMessageConfirmation(first), { authorizationId: draft.authorizationId, clientMsgId: 'stable-client-key' })
    assert.equal(beginAgentMessageConfirmation(first, draft, 'another-key'), null)
    assert.equal(beginAgentMessageConfirmation({ ...first, status: 'published' }, draft, 'another-key'), null)
    const retry = beginAgentMessageConfirmation({ ...first, status: 'failed' }, draft, 'another-key')
    assert.equal(retry.clientMsgId, 'stable-client-key')
    assert.deepEqual(buildAgentMessageConfirmation(retry), buildAgentMessageConfirmation(first))
    assert.equal(beginAgentMessageConfirmation({ ...first, status: 'failed' }, { ...draft, payloadHash: 'b'.repeat(64) }, 'another-key'), null)
    assert.equal(beginAgentMessageConfirmation({ ...first, status: 'failed' }, { ...draft, runId: 'run_foreign_001' }, 'another-key'), null)
    for (const clientMsgId of ['', ' unstable', 'unstable ', 'with space', 'x'.repeat(129)]) {
      assert.equal(buildAgentMessageConfirmation({ ...draft, clientMsgId }), null)
    }
    assert.equal(buildAgentMessageConfirmation({ authorizationId: 'client-string', clientMsgId: 'stable-client-key' }), null)
  })

  it('validates real nested typed AGENT confirmation without accepting a same-id USER or a correct outer envelope hiding edits', () => {
    const attempt = beginAgentMessageConfirmation(null, parsed(), 'stable-client-key')
    const ack = () => ({ messageId: 201, chatId: 10, clientMsgId: 'stable-client-key', message: { id: 201, chatId: 10,
      clientMsgId: 'stable-client-key', author: { type: 'AGENT', id: '7' }, senderId: null, invokingUserId: 7,
      content: attempt.content, messageType: 'text', fileUrl: null, canEdit: false, canRecall: false,
      source: response().draft.source, replyToMessageId: 102 } })
    assert.equal(isValidAgentMessageConfirmationResponse(ack(), attempt), true)
    for (const change of [data => { data.message.author.type = 'USER' }, data => { data.message.senderId = 7 },
      data => { data.message.invokingUserId = 8 }, data => { data.message.author.id = 'other-agent' },
      data => { data.message.chatId = 11 }, data => { data.message.clientMsgId = 'other-key' },
      data => { data.message.content = 'client edit' }, data => { data.message.replyToMessageId = 999 },
      data => { data.message.source = { ...data.message.source, runId: 'run_foreign_001' } },
      data => { data.message.canEdit = true }, data => { data.message.canRecall = true },
      data => { data.messageId = 999 }, data => { data.clientMsgId = 'other-key' }]) {
      const data = ack(); change(data); assert.equal(isValidAgentMessageConfirmationResponse(data, attempt), false)
    }
    assert.equal(isValidAgentMessageConfirmationResponse({ messageId: 201, chatId: 10, clientMsgId: 'stable-client-key' }, attempt), false)
  })

  it('keeps the real endpoints, structured @Agent entry, existing USER adoption and separate no-auto-send UI wiring', async () => {
    const ui = await readFile(new URL('./ChatAiActions.vue', import.meta.url), 'utf8')
    const list = await readFile(new URL('./MessageList.vue', import.meta.url), 'utf8')
    const middle = await readFile(new URL('../layout/MiddlePanel.vue', import.meta.url), 'utf8')
    const panel = await readFile(new URL('../agent/AgentScopePanel.vue', import.meta.url), 'utf8')
    const api = await readFile(new URL('../../services/agentApi.js', import.meta.url), 'utf8')
    const generate = ui.slice(ui.indexOf('const triggerAgentDraft ='), ui.indexOf('const confirmAgentDraft ='))
    assert.match(generate, /streamAgentMessageDraft\(context\.sessionId/)
    assert.match(generate, /agentAPI\.resolveMessageDraft\(context\.sessionId, request\.runId, config\)/)
    assert.doesNotMatch(generate, /confirmMessageDraft|agentMessagePublished/)
    assert.equal((ui.match(/agentAPI\.confirmMessageDraft\(/g) || []).length, 1)
    assert.match(ui, /buildAgentMessageConfirmation\(state\)/)
    assert.match(ui, /agentConfirmation\.value\?\.clientMsgId \|\| newReplyClientMsgId\(\)/)
    assert.match(ui, /@click="confirmAgentDraft"/)
    assert.match(ui, /prefillInput', agentDraft\.content/)
    assert.match(ui, /isValidUserReplyPublishResponse\(data, state, guard\.owner\)/)
    assert.match(list, /emit\('agentDraft', \{ type: 'AGENT', actorId: props\.agentDraftBinding\.agentId/)
    assert.match(list, /sourceMessageId: msg\.id, replyToMessageId: msg\.id/)
    assert.match(list, /\$emit\('suggestReply', msg\)/)
    assert.doesNotMatch(list, /msg\.content\.(?:match|matchAll|search)\(/)
    assert.match(middle, /@agent-draft="handleAgentDraft"/)
    assert.match(middle, /@agent-message-published="handleAgentMessagePublished"/)
    assert.match(middle, /normalized\?\.author\?\.type !== 'USER'/)
    assert.match(middle, /isValidAgentMessageConfirmationResponse\(event, attempt\)/)
    assert.match(panel, /@click="bindSelectedAuthor"/)
    assert.doesNotMatch(panel, /agentAPI|takeScope|invalidateScope/)
    assert.match(api, /message-drafts\/stream/)
    assert.match(api, /message-draft`, \{\}, messageDraftConfig\(config\)/)
    assert.match(api, /\{ authorizationId, clientMsgId \}, messageDraftConfig\(config\)/)
    assert.match(api, /Authorization: `Bearer \$\{token\}`, \[HTTP_MESSAGE_PROTOCOL_HEADER\]: HTTP_MESSAGE_PROTOCOL/)
    assert.match(api, /Object\.assign\(headers, capturedHeaders\)/)
  })
})

/** B2 SOURCE_ONLY / NOT RUN: real SFC helpers and durable-read function; synthetic response contracts, no browser/model/HTTP. */
describe('B2 from-message summary: bounded source artifact, not a message', () => {
  const selection = { targets: [{ type: 'group', id: 10 }], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } }
  const binding = { bindingVersion: 1, sessionGeneration: 1, selection }
  const anchor = { messageId: 101, sequenceNumber: 8, revision: 15, createdAt: '2026-11-20T09:30' }
  const through = { messageId: 102, sequenceNumber: 9, revision: 16, createdAt: '2026-11-20T09:31' }
  const rows = [{ id: 101, chatId: 10, sequenceNumber: 8, revision: 15, createdAt: anchor.createdAt, type: 'TEXT', content: 'Original source', author: { type: 'USER', id: '7' } }]
  const chat = { id: 10, type: 'GROUP' }
  const sha = text => createHash('sha256').update(text, 'utf8').digest('hex')
  async function helpers() {
    const source = await readFile(new URL('./ChatAiActions.vue', import.meta.url), 'utf8')
    const start = source.indexOf('const currentSummaryContext =')
    const end = source.indexOf('const summaryGuard =', start)
    assert.ok(start >= 0 && end > start, 'extract the ACTUAL SFC shared-helper consumers, not a copied implementation')
    assert.match(source.slice(start, end), /buildAnchoredSummaryContext\([\s\S]*summaryAnchorReference\(props\.messages/)
    assert.doesNotMatch(source, /function (?:buildAnchoredSummaryContext|parseAnchoredSummaryRun)\(/)
    return { buildAnchoredSummaryContext, parseOwnedRun: parseAnchoredSummaryRun,
      parseAnchoredSummaryRun: (run, request) => parseAnchoredSummaryRun(run, request.context), source }
  }
  function request(buildAnchoredSummaryContext, overrides = {}) {
    const reference = summaryAnchorReference(rows, 101, 10)
    const context = buildAnchoredSummaryContext({ owner: '7', accountRevision: 1, sessionId: 'as_b2_owned', workspaceSessionId: 'as_b2_owned',
      chat, scope: binding, anchor: reference, providerId: 42, runId: 'run_b2_summary_001', ...overrides })
    return Object.freeze({ context, anchorMessageId: 101, runId: context?.runId ?? 'run_b2_summary_001', token: 'synthetic-b2-token',
      account: Object.freeze({ revision: 1, token: 'synthetic-b2-token', storedToken: 'synthetic-b2-token', owner: 7, storedUser: '{"id":7}' }),
      invalidation: { contextKey: 'synthetic-local-gesture', anchorKey: reference.key }, references: {} })
  }
  function wire() {
    const scopeKey = sha('v1|7|as_b2_owned|1|10||*|*')
    const scope = { schemaVersion: 1, grantId: 'synthetic_b2_grant', actorUserId: 7, sessionId: 'as_b2_owned', runId: 'run_b2_summary_001',
      bindingVersion: 1, authorizationVersion: 1, sessionGeneration: 1, chatIds: [10], contactUserIds: [], timeRange: selection.timeRange, scopeKey }
    const references = [{ ...anchor }, { ...through }]
    const sources = references.map(ref => ({ id: `M${ref.messageId}`, kind: 'message', chatId: 10, ...ref }))
    const answer = 'Summary from the real inclusive source through the bounded end.'
    return { runId: scope.runId, sessionId: scope.sessionId, operationType: 'CHAT_SUMMARY', status: 'done', finishReason: 'stop', scopeState: 'available',
      scope, scopeSelection: selection, providerRef: { providerId: 42 }, model: 'synthetic-model', error: null, answer,
      summaryContext: { schemaVersion: 1, actorUserId: 7, sessionId: scope.sessionId, runId: scope.runId, chatId: 10, scopeKey,
        bindingVersion: 1, authorizationVersion: 1, sessionGeneration: 1, anchor: { ...anchor }, through: { ...through }, capturedAt: '2026-11-20T09:32:00.123456Z' },
      toolCalls: [{ toolName: 'get_messages_from_anchor', status: 'SUCCESS', callId: 'summary-range-read',
        args: { chat_id: 10, anchor_message_id: 101, through_message_id: 102 },
        result: { schemaVersion: 1, chatId: 10, scopeKey, anchor: { ...anchor }, through: { ...through }, references,
          messageCount: 2, complete: true, payloadHash: sha('synthetic actual query body') } }], sources,
      artifacts: [{ id: `summary-${scope.runId}`, runId: scope.runId, name: 'chat-summary-101.md', kind: 'file', language: 'markdown',
        content: answer, sha256: sha(answer), callIds: ['summary-range-read'], sourceIds: ['M101', 'M102'] }] }
  }
  it('accepts only the completed owned scoped run, inclusive anchor, fixed end and actual query receipt/artifact', async () => {
    const { buildAnchoredSummaryContext, parseAnchoredSummaryRun } = await helpers()
    const req = request(buildAnchoredSummaryContext), result = parseAnchoredSummaryRun(wire(), req)
    assert.ok(req.context)
    assert.equal(result.status, 'ready'); assert.equal(result.summary, wire().answer)
    assert.equal(result.messageCount, 2)
    assert.equal(result.range.anchor.messageId, 101); assert.equal(result.range.anchor.sequenceNumber, 8)
    assert.equal(result.range.through.messageId, 102); assert.equal(result.range.through.sequenceNumber, 9)
    assert.deepEqual(result.sources.map(source => source.messageId), [101, 102])
    assert.equal(result.artifact.id, 'summary-run_b2_summary_001')
  })
  it('rejects other chat/sid/account, incomplete/legacy/unordered/failed receipts and fabricated source artifacts', async () => {
    const { buildAnchoredSummaryContext, parseAnchoredSummaryRun } = await helpers(), req = request(buildAnchoredSummaryContext)
    const mutations = [data => { data.status = 'interrupted' }, data => { data.status = 'error' }, data => { data.finishReason = 'length' },
      data => { data.error = { code: 'FAILED' } }, data => { data.scopeState = 'unavailable' }, data => { data.runId = 'other-run' },
      data => { data.sessionId = 'as_foreign' }, data => { data.operationType = 'REPLY_SUGGEST' }, data => { data.model = '' },
      data => { data.scope.actorUserId = 8 }, data => { data.scope.chatIds = [11] }, data => { data.scope.chatIds = [10, 11] },
      data => { data.scope.sessionId = 'as_foreign' }, data => { data.scope.bindingVersion = 2 }, data => { data.providerRef.providerId = 43 },
      data => { data.summaryContext.actorUserId = 8 }, data => { data.summaryContext.chatId = 11 },
      data => { data.summaryContext.runId = 'other-run' }, data => { data.summaryContext.scopeKey = 'b'.repeat(64) },
      data => { data.summaryContext.authorizationVersion = 2 }, data => { data.summaryContext.anchor.messageId = 999 },
      data => { data.summaryContext.anchor.sequenceNumber = null }, data => { data.summaryContext.anchor.sequenceNumber = 0 },
      data => { data.summaryContext.anchor.revision = null }, data => { data.summaryContext.anchor.createdAt = '' },
      data => { data.toolCalls = [] }, data => { data.toolCalls[0].toolName = 'get_recent_messages' },
      data => { data.toolCalls[0].status = 'success' }, data => { data.toolCalls[0].args.anchor_message_id = 999 },
      data => { data.toolCalls[0].args.through_message_id = 999 }, data => { data.toolCalls[0].result.complete = false },
      data => { data.toolCalls[0].result.messageCount = 1 }, data => { data.toolCalls[0].result.payloadHash = 'not-a-hash' },
      data => { data.toolCalls[0].result.references = [through, anchor] }, data => { data.toolCalls[0].result.references = [anchor, anchor] },
      data => { data.sources[0].messageId = 999 }, data => { data.sources[0].chatId = 11 }, data => { data.sources[0].revision = 99 },
      data => { data.sources[0].id = 'M999' }, data => { data.artifacts = [] }, data => { data.artifacts[0].content = 'client body' },
      data => { data.artifacts[0].runId = 'other-run' }, data => { data.artifacts[0].sourceIds = ['M999'] },
      data => { data.artifacts[0].callIds = ['unrelated-call'] }]
    for (const mutate of mutations) { const data = structuredClone(wire()); mutate(data); assert.equal(parseAnchoredSummaryRun(data, req), null) }
    for (const data of [null, {}, { answer: 'A prompt-only summary' }]) assert.equal(parseAnchoredSummaryRun(data, req), null)
  })
  it('treats current account/session/Scope/model/binding/reference changes as invalidation, not authority', async () => {
    const { buildAnchoredSummaryContext } = await helpers(), req = request(buildAnchoredSummaryContext)
    for (const change of [{ owner: '8' }, { accountRevision: 2 }, { sessionId: 'as_other', workspaceSessionId: 'as_other' },
      { providerId: 43 }, { runId: 'run_b2_other_001' }, { anchor: { id: 101, chatId: 10, key: 'changed sequence/revision/time/body' } },
      { scope: { ...binding, bindingVersion: 2 } }, { scope: { ...binding, sessionGeneration: 2 } }]) {
      assert.notDeepEqual(request(buildAnchoredSummaryContext, change).context, req.context)
    }
    for (const change of [{ sessionId: null }, { workspaceSessionId: 'as_other' }, { anchor: null }, { providerId: 'unsafe-provider' },
      { chat: { id: 11, type: 'GROUP' } }, { scope: { ...binding, selection: { ...selection, targets: [] } } },
      { scope: { ...binding, selection: { ...selection, targets: [{ type: 'group', id: 10 }, { type: 'group', id: 11 }] } } }]) {
      assert.equal(request(buildAnchoredSummaryContext, change).context, null)
    }
  })
  it('the actual durable-read function drops late account/Scope changes and failed artifacts without markRead/send or source events', async () => {
    const { buildAnchoredSummaryContext, parseOwnedRun, source } = await helpers()
    const guardCode = source.slice(source.indexOf('const summaryGuard ='), source.indexOf('function invalidateAnchoredSummary()'))
    const readCode = source.slice(source.indexOf('async function awaitSummaryReadState('), source.indexOf('function anchoredSummaryFailure('))
    const apiSource = await readFile(new URL('../../services/agentApi.js', import.meta.url), 'utf8')
    const envelopeCode = apiSource.slice(apiSource.indexOf('export function agentData('), apiSource.indexOf('export function agentOwnerId(')).replace('export function', 'function')
    const make = (req, get, current) => {
      const state = { summaryRun: { value: null }, result: { value: null }, status: { value: 'loading' }, summaryError: { value: '' }, errorKey: { value: '' },
        summaryContext: { value: null }, summaryMetadataInvalid: { value: false }, summaryWorking: { value: '' }, summaryRequest: { value: req }, summaryReadState: { value: null } }
      const calls = [], account = { context: req.context }, effects = { markRead: 0, send: 0, events: 0 }
      let entered
      const started = new Promise(resolve => { entered = resolve }), envelope = data => ({ data: { code: 'OK', data } })
      const api = { getSession: async () => envelope({ sessionId: req.context.sessionId, boundChatId: 10, scope: binding }),
        getScope: async () => envelope(binding), listRuns: (sid, config) => { calls.push(sid); assert.equal(config.token, req.token); entered(); return get() },
        getRunArtifact: async () => { const run = wire(); return { run, artifact: run.artifacts[0], summaryContext: run.summaryContext } },
        markRead: () => effects.markRead++, send: () => effects.send++ }
      // SOURCE_ONLY: the old durable-read unit now supplies an owned read-only HTTP/cache boundary;
      // the new UI regression below executes the actual barrier, preserving every original assertion.
      const receipt = Object.freeze({ status: 'COMPLETE', owner: '7', sessionRevision: 1, namespace: 'unit-read', coveredRevision: '16', pages: 1 })
      const chatStore = { async syncChatReadState(chatId, config) {
        config.assertCurrent()
        return { status: 'CURRENT', mode: 'REFRESH', receipt, state: normalizeMessageReadState({ chatId, reader: { type: 'USER', id: 7 },
          userId: 7, proof: 'PROVEN', readWatermark: 9, readThrough: { messageId: 102, sequenceNumber: 9 }, latest: { messageId: 102, sequenceNumber: 9 },
          unreadCount: 0, knownUnreadCount: 0, unknownMessageCount: 0, storedUnreadCount: 0, revision: 16, issues: [] }, { chatId, userId: 7 }) }
      } }
      const syncService = { isDeltaSyncReceiptCurrent: (_stores, value) => value === receipt }
      const env = { ...state, chatStore, syncService, emit: () => {}, agentAPI: api, currentSummaryContext: () => account.context,
        captureGuard: () => ({ isCurrent: current || (() => true) }), parseAnchoredSummaryRun: parseOwnedRun, parseAnchoredSummaryArtifact,
        agentMessageScopeKey, isCurrentAnchoredSummaryContext, userStore: { captureSession: () => req.account },
        currentSummaryGestureKey: () => req.invalidation.contextKey, summaryReferencesCurrent: () => true, rememberSummaryReferences: () => {},
        invalidateAnchoredSummary: () => { state.summaryRequest.value = null }, requestSeq: 1 }
      const actual = new Function('env', `const { agentAPI, summaryRequest, currentSummaryContext, captureGuard, parseAnchoredSummaryRun,
        parseAnchoredSummaryArtifact, agentMessageScopeKey, isCurrentAnchoredSummaryContext, userStore, currentSummaryGestureKey,
        summaryReferencesCurrent, rememberSummaryReferences, invalidateAnchoredSummary, requestSeq, summaryRun, result, status, summaryError, errorKey,
        summaryContext, summaryMetadataInvalid, summaryWorking, summaryReadState, chatStore, syncService, emit } = env;\n${envelopeCode}\n${guardCode}\n${readCode}\nreturn { summaryGuard, readAnchoredSummaryRun }`)(env)
      return { ...actual, state, calls, account, effects, started }
    }
    const req = request(buildAnchoredSummaryContext)
    let resolve
    const held = new Promise(done => { resolve = done })
    const late = make(req, () => held)
    const reading = late.readAnchoredSummaryRun(req, late.summaryGuard(1, req))
    await late.started
    late.account.context = request(buildAnchoredSummaryContext, { accountRevision: 2 }).context
    resolve({ data: { code: 'OK', data: { runs: [wire()] } } })
    assert.equal(await reading, null); assert.equal(late.state.result.value, null)
    assert.deepEqual(late.effects, { markRead: 0, send: 0, events: 0 })
    const revoked = make(req, async () => ({ data: { code: 'OK', data: { runs: [{ ...wire(), scope: null, scopeState: 'unavailable' }] } } }))
    await assert.rejects(revoked.readAnchoredSummaryRun(req, revoked.summaryGuard(1, req)), { code: 'SUMMARY_CONTEXT' })
    assert.equal(revoked.state.result.value, null); assert.equal(revoked.state.summaryRun.value, null)
    assert.deepEqual(revoked.effects, { markRead: 0, send: 0, events: 0 }); assert.equal(rows[0].content, 'Original source')
    const changedScope = make(req, async () => { assert.fail('stale scope must not start a request') })
    changedScope.account.context = request(buildAnchoredSummaryContext, { scope: { ...binding, bindingVersion: 2 } }).context
    assert.equal(await changedScope.readAnchoredSummaryRun(req, changedScope.summaryGuard(1, req)), null)
    assert.deepEqual(changedScope.calls, [])
  })
  it('uses the real menu, Scope, persistent CHAT_SUMMARY stream/tool/run and source navigation with no fallback writes', async () => {
    const ui = await readFile(new URL('./ChatAiActions.vue', import.meta.url), 'utf8')
    const list = await readFile(new URL('./MessageList.vue', import.meta.url), 'utf8')
    const middle = await readFile(new URL('../layout/MiddlePanel.vue', import.meta.url), 'utf8')
    const backendRoot = new URL('../../../../nexus-chat-backend/src/main/java/com/nexus/chat/', import.meta.url)
    const pythonRoot = new URL('../../../../nexus-agent-backend/app/', import.meta.url)
    const controller = await readFile(new URL('controller/agent/AgentController.java', backendRoot), 'utf8')
    const gateway = await readFile(new URL('service/agent/AgentGatewayService.java', backendRoot), 'utf8')
    const python = await readFile(new URL('orchestrator.py', pythonRoot), 'utf8')
    const generate = ui.slice(ui.indexOf('const triggerSummaryFrom ='), ui.indexOf('async function reloadSummaryRun()'))
    const sourceRead = ui.slice(ui.indexOf('async function readAnchoredSummaryRun('), ui.indexOf('const trigger = async'))
    assert.match(list, /从这里总结/); assert.match(list, /emit\('summaryFrom', \{ anchorMessageId: anchor\.id, invalidation: \{ contextKey: ticket\.contextKey, anchorKey: anchor\.key \} \}\)/)
    assert.doesNotMatch(list, /emit\('summaryFrom'.*(?:content|createdAt|sender|sequenceNumber)/)
    assert.match(middle, /@summary-from="handleSummaryFrom"/); assert.match(middle, /@locate-summary-source="handleSummarySource"/)
    assert.match(middle, /messageLocation\.value = readBound \? \{ chatId, id: source\.messageId, summarySource: 'READ_WATERMARK', readSource \}\s*: \{ chatId, id: source\.messageId \}/)
    assert.match(generate, /readCurrentSummaryScope\(request, guard, config\)/); assert.match(generate, /workspace\.takeScope\(true\)/)
    assert.match(generate, /streamAgentChat\(context\.sessionId, payload/); assert.match(generate, /buildAnchoredSummaryRequest\(context, scope\)/)
    assert.match(generate, /anchorMessageId: anchor\.id/); assert.match(generate, /readAnchoredSummaryRun\(request, guard\)/)
    assert.match(sourceRead, /parseAnchoredSummaryRun\(records\[0\], request\.context, summaryContext\.value\)/)
    assert.match(sourceRead, /await reloadSummaryRun\(\)/); assert.match(ui, /anchor: summaryAnchorReference\(props\.messages, anchorMessageId, props\.chat\?\.id\)/)
    assert.doesNotMatch(generate, /suggestReply|replySuggest|\.summarize\(|confirmMessageDraft|replyPublish|messagePublished|markRead|sendMessage|addMessage|createSession|ensureSession/)
    assert.doesNotMatch(sourceRead, /markRead|markAsRead|sendMessage|addMessage|confirmMessageDraft|replyPublish/)
    assert.match(controller, /request\.setInput\("总结本聊天从明确选中的真实消息起/)
    assert.match(controller, /com\.nexus\.chat\.security\.CurrentUser\.require\(userId\)/)
    assert.match(gateway, /input\.put\("requiredMessageIds", request\.getRequiredMessageIds\(\)\)/)
    const prepare = python.slice(python.indexOf('async def _prepare_context('), python.indexOf('async def _tool_service_failed('))
    assert.match(prepare, /"name": "get_messages_from_anchor"/); assert.match(prepare, /await _run_tool\(ctx, call, "summary-range"\)/)
    assert.match(prepare, /receipt\["through"\]\["messageId"\] != request\.input\.requiredMessageIds\[-1\]/)
    assert.match(prepare, /await ScopeClient\(\)\.validate\(request\.scope\)/)
    assert.match(python, /forced, offered = None, \[\]/)
    assert.match(python, /if name == "get_messages_from_anchor":\n[\s\S]*?raise ToolTransportError\("Anchored summary requires a fresh run/)
    assert.match(python, /"id": f"summary-\{run_id\}"/)
    assert.match(python, /return \{"artifacts": artifacts\}  # Anchored summaries persist only as run artifacts/)
    assert.match(ui, /agentAPI\.summarize\(guard\.chatId, SUMMARY_REQUEST/)
    assert.match(ui, /agentAPI\.todoExtract\(guard\.chatId, TODO_EXTRACT_REQUEST/)
    assert.match(ui, /agentAPI\.replySuggest\(guard\.chatId, replyPayload/)
    assert.match(ui, /@click="confirmAgentDraft"/); assert.match(ui, /prefillInput', agentDraft\.content/)
  })
})

/** B2 PURE HELPER SOURCE_ONLY / NOT RUN: synthetic current rows and actual Java field shapes; no HTTP/model/browser. */
describe('B2 pure anchored summary helper contracts', () => {
  const selection = { targets: [{ type: 'group', id: 10 }], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } }
  const binding = { bindingVersion: 1, sessionGeneration: 1, selection }
  const chat = { id: 10, type: 'GROUP' }
  const anchor = { messageId: 101, sequenceNumber: 8, revision: 15, createdAt: '2026-12-18T10:00:00.123456' }
  const through = { messageId: 102, sequenceNumber: 9, revision: 16, createdAt: '2026-12-18T10:01' }
  const rows = [anchor, through].map(ref => ({ id: ref.messageId, chatId: 10, revision: ref.revision,
    sequenceNumber: ref.sequenceNumber, createdAt: ref.createdAt, content: 'LOCAL_BODY_NOT_SENT', type: 'TEXT', author: { type: 'USER', id: '7' } }))
  const hash = value => createHash('sha256').update(value, 'utf8').digest('hex')
  const capture = (change = {}) => buildAnchoredSummaryContext({ owner: '7', accountRevision: 1, sessionId: 'as_b2_helper',
    workspaceSessionId: 'as_b2_helper', chat, scope: binding, anchor: summaryAnchorReference(rows, 101, 10),
    providerId: 42, runId: 'run_b2_helper_001', ...change })
  const authorization = () => ({ scopeSelection: structuredClone(selection), scopeConfirmed: true, expectedBindingVersion: 1 })
  function metadata() {
    return { schemaVersion: 1, actorUserId: 7, sessionId: 'as_b2_helper', runId: 'run_b2_helper_001', chatId: 10,
      scopeKey: hash('v1|7|as_b2_helper|1|10||*|*'), bindingVersion: 1, authorizationVersion: 2, sessionGeneration: 1,
      anchor: { ...anchor }, through: { ...through }, capturedAt: '2026-12-18T13:34:00.123456Z' }
  }
  function wire() {
    const context = metadata(), references = [{ ...anchor }, { ...through }]
    const answer = '\nSynthetic complete owned summary [M101] [M102].\n'
    return { runId: context.runId, sessionId: context.sessionId, operationType: 'CHAT_SUMMARY', status: 'done', finishReason: 'stop',
      scopeState: 'available', error: null, diagnostics: [], model: 'synthetic-model', providerRef: { providerId: 42 }, answer,
      scopeSelection: structuredClone(selection), summaryContext: context,
      scope: { schemaVersion: 1, grantId: 'synthetic_summary_grant', actorUserId: 7, sessionId: context.sessionId, runId: context.runId,
        bindingVersion: 1, authorizationVersion: 2, sessionGeneration: 1, chatIds: [10], contactUserIds: [],
        timeRange: structuredClone(selection.timeRange), scopeKey: context.scopeKey },
      toolCalls: [{ toolName: 'get_messages_from_anchor', status: 'SUCCESS', callId: 'summary-range-read',
        args: { chat_id: 10, anchor_message_id: 101, through_message_id: 102 },
        result: { schemaVersion: 1, chatId: 10, scopeKey: context.scopeKey, anchor: { ...anchor }, through: { ...through },
          references, messageCount: 2, complete: true, payloadHash: hash('synthetic actual bounded tool body') } }],
      sources: references.map(ref => ({ id: `M${ref.messageId}`, kind: 'message', chatId: 10, ...ref })),
      artifacts: [{ id: `summary-${context.runId}`, runId: context.runId, name: 'chat-summary-101.md', language: 'markdown', kind: 'file',
        content: answer, sha256: hash(answer), callIds: ['summary-range-read'], sourceIds: ['M101', 'M102'] }] }
  }

  it('canonicalizes positive numeric/string IDs only for B2 and rejects temporary, pending, recalled, failed or cross-chat anchors', () => {
    for (const id of [101, '101']) {
      assert.equal(canonicalSummaryMessageId(id), 101)
      assert.deepEqual(summaryAnchorReference(rows, id, '10'), summaryAnchorReference(rows, 101, 10))
    }
    assert.equal(canonicalSummaryMessageId(Number.MAX_SAFE_INTEGER), Number.MAX_SAFE_INTEGER)
    for (const id of [null, undefined, true, false, 0, -1, 1.5, Infinity, NaN, [], {}, '01', ' 101 ', '+101', '1e2', 'temp-101',
      Number.MAX_SAFE_INTEGER + 1, '9223372036854775807']) assert.equal(canonicalSummaryMessageId(id), null)
    for (const change of [{ chatId: 11 }, { isRecalled: true }, { failed: true }, { error: {} },
      ...['pending', 'sending', 'streaming', 'failed', 'error', 'cancelled'].map(status => ({ status }))]) {
      assert.equal(summaryAnchorReference([{ ...rows[0], ...change }], 101, 10), null)
    }
    assert.equal(summaryAnchorReference([rows[0], { ...rows[0], id: '101' }], 101, 10), null)
    assert.equal(summaryAnchorReference(rows, 999, 10), null)
    assert.equal(summaryAnchorReference(null, 101, 10), null)
    const legacy = summaryAnchorReference([{ ...rows[0], sequenceNumber: null, revision: null, createdAt: null }], 101, 10)
    assert.equal(legacy.id, 101, 'Java, not a client sequence/date, decides whether this real ID is a usable anchor')
    assert.deepEqual(Object.keys(legacy).sort(), ['chatId', 'id', 'key'])
    assert.equal(isValidServerMessageId(' 00101 '), true, 'original legacy/C2 ID helper is unchanged')
  })

  it('builds only the real CHAT_SUMMARY stream request and never sends client body, sequence, dates, author or reply claims', () => {
    const context = capture(), auth = authorization(), before = structuredClone(auth)
    const request = buildAnchoredSummaryRequest({ ...context, content: 'CLIENT_BODY_IGNORED', sequenceNumber: 999, createdAt: 'fake-date' },
      { ...auth, sourceMessageId: 999, replyToMessageId: 999, confirmed: true })
    assert.equal(request.operationType, 'CHAT_SUMMARY'); assert.equal(request.anchorMessageId, 101)
    assert.equal(request.runId, context.runId); assert.deepEqual(request.chatContext, { chatId: 10 })
    assert.deepEqual(request.scopeSelection, selection); assert.equal(request.scopeConfirmed, true); assert.equal(request.expectedBindingVersion, 1)
    assert.equal(request.providerId, 42); assert.deepEqual(auth, before)
    for (const field of ['sourceMessageId', 'replyToMessageId', 'content', 'sequenceNumber', 'revision', 'createdAt', 'author', 'requiredMessageIds',
      'summaryContext', 'writeAuthorization', 'confirmed', 'readWatermark', 'unread']) assert.equal(Object.hasOwn(request, field), false, field)
    assert.doesNotMatch(JSON.stringify(request), /CLIENT_BODY_IGNORED|LOCAL_BODY_NOT_SENT|fake-date/)
    for (const bad of [{ ...auth, scopeConfirmed: false }, { ...auth, expectedBindingVersion: 2 }, { ...auth, scopeSelection: { ...selection, targets: [] } },
      { ...auth, scopeSelection: { ...selection, targets: [{ type: 'group', id: 11 }] } }]) assert.equal(buildAnchoredSummaryRequest(context, bad), null)
    assert.equal(buildAnchoredSummaryRequest(capture({ runId: null }), auth), null)
    assert.equal(capture({ sessionId: null }), null); assert.equal(capture({ workspaceSessionId: 'as_other' }), null)
    assert.equal(capture({ chat: { id: 11, type: 'GROUP' } }), null)
    assert.equal(capture({ scope: { ...binding, selection: { ...selection, targets: [...selection.targets, { type: 'group', id: 11 }] } } }), null)
    assert.equal(capture({ providerId: 'unknown-model' }), null)
    const noSelectedProvider = buildAnchoredSummaryRequest(capture({ providerId: null }), auth)
    assert.equal(Object.hasOwn(noSelectedProvider, 'providerId'), false, 'do not invent an actor/model/provider')
  })

  it('invalidates captured current account/session/chat/anchor/Scope/run keys without storing a capability boolean', () => {
    const snapshot = capture()
    assert.equal(isCurrentAnchoredSummaryContext(snapshot, capture()), true)
    for (const change of [{ owner: '8' }, { accountRevision: 2 }, { sessionId: 'as_other', workspaceSessionId: 'as_other' },
      { chat: { id: 11, type: 'GROUP' } }, { anchor: summaryAnchorReference(rows, 102, 10) }, { providerId: 43 }, { runId: 'run_b2_other_001' },
      { scope: { ...binding, bindingVersion: 2 } }, { scope: { ...binding, sessionGeneration: 2 } },
      { anchor: summaryAnchorReference([{ ...rows[0], content: 'Changed real row' }], 101, 10) },
      { scope: { ...binding, selection: { ...selection, timeRange: { ...selection.timeRange, fromInclusive: '2026-12-18T00:00:00Z' } } } }]) {
      assert.equal(isCurrentAnchoredSummaryContext(snapshot, capture(change)), false)
    }
    for (const value of [null, {}, { ...snapshot, runId: null }, { ...snapshot, anchorKey: '' }]) {
      assert.equal(isCurrentAnchoredSummaryContext(snapshot, value), false)
      assert.equal(isCurrentAnchoredSummaryContext(value, snapshot), false)
    }
    for (const field of ['canRead', 'capability', 'confirmed', 'writeAuthorization']) assert.equal(Object.hasOwn(snapshot, field), false)
  })

  it('parses one actual Java summary_context frame as range metadata, never a completed read or a result', () => {
    const expected = capture(), value = metadata(), before = structuredClone(value)
    const frame = { name: 'summary_context', data: { runId: expected.runId, summaryContext: value } }
    const parsed = parseAnchoredSummaryContextEvent(frame, expected)
    assert.deepEqual(parsed, value); assert.deepEqual(value, before)
    assert.equal(parsed.anchor.createdAt, '2026-12-18T10:00:00.123456', 'preserve Java sub-millisecond reference bytes')
    for (const field of ['summary', 'status', 'complete', 'references', 'messageCount', 'artifacts', 'author', 'readWatermark']) {
      assert.equal(Object.hasOwn(parsed, field), false, field)
    }
    const strings = { ...metadata(), actorUserId: '7', chatId: '10', anchor: { ...anchor, messageId: '101' }, through: { ...through, messageId: '102' } }
    assert.deepEqual(parseAnchoredSummaryContext(strings, expected), value)
    assert.equal(parseAnchoredSummaryContextEvent(frame, expected, parsed), null, 'no second metadata frame can be accepted')
    for (const name of ['delta', 'artifact', 'error', 'done', 'unknown_event']) assert.equal(parseAnchoredSummaryContextEvent({ ...frame, name }, expected), null)
    for (const data of [{ runId: 'run_b2_other_001', summaryContext: value }, { summaryContext: value },
      { runId: expected.runId, summaryContext: value, sequence: 1 }, { runId: expected.runId, summaryContext: value, complete: true }]) {
      assert.equal(parseAnchoredSummaryContextEvent({ name: 'summary_context', data }, expected), null)
    }
    const changes = [data => { data.schemaVersion = 2 }, data => { data.actorUserId = 8 }, data => { data.sessionId = 'as_other' },
      data => { data.runId = 'run_b2_other_001' }, data => { data.chatId = 11 }, data => { data.scopeKey = 'not-a-hash' },
      data => { data.bindingVersion = 2 }, data => { data.authorizationVersion = 0 }, data => { data.authorizationVersion = '2' },
      data => { data.sessionGeneration = 2 }, data => { data.anchor.messageId = 999 }, data => { data.anchor.sequenceNumber = null },
      data => { data.anchor.sequenceNumber = 0 }, data => { data.anchor.revision = true }, data => { data.anchor.revision = null },
      data => { data.anchor.createdAt = '2026-02-30T10:00' }, data => { data.anchor.createdAt = '' }, data => { data.anchor.content = 'fake-source' },
      data => { data.through.sequenceNumber = 7 }, data => { data.through.messageId = 101 }, data => { data.capturedAt = '2026-12-18T13:34:00' },
      data => { delete data.capturedAt }, data => { data.complete = true }, data => { data.author = { type: 'AGENT', id: 'fake-author' } }]
    for (const change of changes) {
      const bad = metadata(); change(bad)
      assert.equal(parseAnchoredSummaryContext(bad, expected), null)
      assert.equal(parseAnchoredSummaryContextEvent({ name: 'summary_context', data: { runId: expected.runId, summaryContext: bad } }, expected), null)
    }
    for (const bad of [null, {}, [], { summary: 'metadata-only' }]) assert.equal(parseAnchoredSummaryContext(bad, expected), null)
    assert.equal(parseAnchoredSummaryRun({ summaryContext: value }, expected), null)
  })

  it('converts the owned complete run and Java-owned artifact to the original summary format and actual source IDs without mutation', () => {
    const expected = capture(), run = wire(), before = structuredClone(run)
    const parsed = parseAnchoredSummaryRun(run, expected, metadata())
    assert.equal(parsed.ok, true); assert.equal(parsed.status, 'ready'); assert.equal(parsed.summary, run.answer.trim())
    assert.equal(parsed.artifact.content, run.answer, 'do not change recorded artifact bytes')
    assert.equal(parsed.messageCount, 2); assert.deepEqual(parsed.participants, [])
    assert.deepEqual(parsed.range, { anchor, through }); assert.deepEqual(parsed.sources.map(source => source.id), ['M101', 'M102'])
    assert.deepEqual(parsed.sources.map(source => source.messageId), [101, 102]); assert.deepEqual(parsed.summaryContext, metadata())
    const owned = { ...run.artifacts[0], summaryContext: metadata() }
    assert.deepEqual(parseAnchoredSummaryArtifact(owned, run, expected, metadata()), parsed)
    assert.deepEqual(run, before)
    for (const field of ['writeAuthorization', 'readWatermark', 'unread', 'author']) assert.equal(Object.hasOwn(parsed.artifact, field), false, field)
    const changed = { ...metadata(), authorizationVersion: 3 }
    assert.equal(parseAnchoredSummaryRun(run, expected, changed), null)
    assert.equal(parseAnchoredSummaryArtifact({ ...owned, summaryContext: changed }, run, expected), null)
    assert.equal(parseAnchoredSummaryArtifact(run.artifacts[0], run, expected), null, 'the service artifact reply must carry its own Java context')
    assert.equal(parseAnchoredSummaryArtifact(owned, { ...run, status: 'interrupted' }, expected), null)
  })

  it('rejects failed/unowned/unfinished runs, invalid actual receipts and changed or errored artifacts instead of promoting metadata', () => {
    const expected = capture()
    const changes = [data => { data.status = 'interrupted' }, data => { data.status = 'running' }, data => { data.status = 'cancelled' },
      data => { data.finishReason = 'error' }, data => { data.finishReason = 'timeout' }, data => { data.error = { code: 'FAILED' } },
      data => { data.diagnostics = [{ scope: 'tool', code: 'FAILED' }] }, data => { data.scopeState = 'unavailable' }, data => { data.scope = null },
      data => { data.runId = 'run_b2_other_001' }, data => { data.sessionId = 'as_other' }, data => { data.operationType = 'REPLY_SUGGEST' },
      data => { data.scope.actorUserId = 8 }, data => { data.scope.chatIds = [11] }, data => { data.scope.bindingVersion = 2 },
      data => { data.scope.authorizationVersion = 3 }, data => { data.scopeSelection.targets = [{ type: 'group', id: 11 }] },
      data => { data.summaryContext.anchor.messageId = 999 }, data => { data.providerRef.providerId = 43 }, data => { data.model = '' },
      data => { data.toolCalls = [] }, data => { data.toolCalls[0].status = 'FAILED' }, data => { data.toolCalls[0].status = 'success' },
      data => { data.toolCalls[0].reused = true }, data => { data.toolCalls[0].args.anchor_message_id = 999 },
      data => { data.toolCalls[0].result.complete = false }, data => { data.toolCalls[0].result.messageCount = '2' },
      data => { data.toolCalls[0].result.payloadHash = 'bad-hash' }, data => { data.toolCalls[0].result.references[0].sequenceNumber = null },
      data => { data.toolCalls[0].result.references = [through, anchor] }, data => { data.toolCalls[0].result.references = [anchor, anchor] },
      data => { data.toolCalls[0].result.references = Array.from({ length: 201 }, () => ({ ...anchor })); data.toolCalls[0].result.messageCount = 201 },
      data => { data.sources[0].chatId = 11 }, data => { data.sources[0].id = 'M999' }, data => { data.sources[0].revision = 999 },
      data => { data.artifacts = [] }, data => { data.artifacts.push({ ...data.artifacts[0] }) }, data => { data.artifacts[0].runId = 'run_b2_other_001' },
      data => { data.artifacts[0].content = 'Changed bytes' }, data => { data.artifacts[0].sha256 = 'bad-hash' },
      data => { data.artifacts[0].sourceIds = ['M999'] }, data => { data.artifacts[0].callIds = ['unrelated-read'] },
      data => { data.artifacts[0].error = 'failed artifact' }, data => { data.artifacts[0].summaryContext = { ...metadata(), chatId: 11 } }]
    for (const change of changes) {
      const bad = wire(); change(bad)
      assert.equal(parseAnchoredSummaryRun(bad, expected, metadata()), null)
      assert.equal(parseAnchoredSummaryArtifact({ ...wire().artifacts[0], summaryContext: metadata() }, bad, expected), null)
    }
    for (const bad of [null, {}, [], metadata(), { answer: 'Client-shaped summary', summaryContext: metadata() }]) {
      assert.equal(parseAnchoredSummaryRun(bad, expected), null)
    }
  })

  it('keeps the anchor inclusive, accepts one real message and orders by sequence/id rather than timestamp or global ID', () => {
    const fromReferences = refs => {
      const run = wire(), first = refs[0], last = refs.at(-1), call = run.toolCalls[0]
      run.summaryContext.anchor = first; run.summaryContext.through = last
      call.args.through_message_id = last.messageId
      Object.assign(call.result, { anchor: first, through: last, references: refs, messageCount: refs.length })
      run.sources = refs.map(ref => ({ id: `M${ref.messageId}`, kind: 'message', chatId: 10, ...ref }))
      run.answer = `Synthetic source summary ${run.sources.map(source => `[${source.id}]`).join(' ')}`
      Object.assign(run.artifacts[0], { content: run.answer, sha256: hash(run.answer), sourceIds: run.sources.map(source => source.id) })
      return run
    }
    const single = fromReferences([{ ...anchor, revision: 0 }])
    const parsed = parseAnchoredSummaryRun(single, capture(), single.summaryContext)
    assert.equal(parsed.messageCount, 1); assert.deepEqual(parsed.range.anchor, parsed.range.through)
    assert.deepEqual(parsed.sources.map(source => source.id), ['M101'])
    const sequenceOrder = fromReferences([{ ...anchor }, { ...through, messageId: 99, createdAt: '2026-12-17T09:00' }])
    assert.deepEqual(parseAnchoredSummaryRun(sequenceOrder, capture()).sources.map(source => source.messageId), [101, 99])
    const tieOrder = fromReferences([{ ...anchor }, { ...through, sequenceNumber: 8 }])
    assert.equal(parseAnchoredSummaryRun(tieOrder, capture()).messageCount, 2)
    const backwards = fromReferences([{ ...anchor }, { ...through, sequenceNumber: 8, messageId: 99 }])
    assert.equal(parseAnchoredSummaryRun(backwards, capture()), null)
  })

  it('has no mark-read/unread/send or network interface, drops invalid context and preserves all legacy/C2 helpers', () => {
    const effects = { markRead: 0, send: 0 }, context = capture(), run = wire(), original = structuredClone(run), originalRows = structuredClone(rows)
    const ignoredApi = { markRead: () => effects.markRead++, send: () => effects.send++ }
    const enriched = { ...context, api: ignoredApi }
    assert.ok(parseAnchoredSummaryRun(run, enriched, metadata()))
    assert.ok(buildAnchoredSummaryRequest(enriched, authorization()))
    const stale = capture({ accountRevision: 2 })
    const late = isCurrentAnchoredSummaryContext(context, stale) ? parseAnchoredSummaryRun(run, context) : null
    assert.equal(late, null); assert.deepEqual(effects, { markRead: 0, send: 0 })
    assert.deepEqual(run, original); assert.deepEqual(rows, originalRows)
    const helpers = [canonicalSummaryMessageId, summaryAnchorReference, buildAnchoredSummaryContext, buildAnchoredSummaryRequest,
      isCurrentAnchoredSummaryContext, parseAnchoredSummaryContext, parseAnchoredSummaryContextEvent, parseAnchoredSummaryRun, parseAnchoredSummaryArtifact]
    for (const helper of helpers) {
      assert.doesNotMatch(helper.toString(), /\b(?:fetch|localStorage|agentAPI|markRead|markAsRead|sendMessage|replyPublish|confirmMessageDraft|incrementUnread)\b/)
      assert.equal(helper.markRead, undefined); assert.equal(helper.send, undefined)
    }
    assert.deepEqual(buildReplySuggestRequest('102'), { targetMessageId: 102, tone: 'PROFESSIONAL', length: 'SHORT', visibility: 'PRIVATE_ONLY' })
    assert.equal(parseReplySuggestResult({ draft: 'Original USER suggestion', alternatives: [] }).draft, 'Original USER suggestion')
    assert.equal(parseSummaryResult({ summary: 'Legacy no-anchor summary' }).summary, 'Legacy no-anchor summary')
    assert.deepEqual(parseTodoExtractResult({ todos: [] }), { ok: true, status: 'empty', todos: [] })
    assert.ok(agentMessageReference(rows, 101, 10)); assert.ok(agentMessageScopeKey(binding))
    assert.equal(SUMMARY_REQUEST.summaryRangeType, 'LAST_N_MESSAGES'); assert.equal(TODO_EXTRACT_REQUEST.visibility, 'PRIVATE_ONLY')
  })
})

/** D READ SOURCE_ONLY / NOT RUN: actual pure helpers; fixture DTOs are wire boundaries, not a second read/Scope algorithm. */
describe('D strict READ v1, independent consent and full owned artifacts', () => {
  const sid = 'as_d_read_helper', runId = 'run_d_read_v1_001', grantId = 'deadbeef-0000-4000-8000-000000000007'
  const hash = text => createHash('sha256').update(text, 'utf8').digest('hex')
  const selection = { targets: [{ type: 'group', id: 10 }], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } }
  const binding = { bindingVersion: 1, sessionGeneration: 1, selection }
  const refs = [101, 102, 103].map((messageId, index) => ({ messageId, sequenceNumber: 8 + index, revision: 15 + index, createdAt: `2026-12-18T10:0${index}:00.123456` }))
  const capture = (change = {}) => buildReadSummaryContext({ owner: 7, accountRevision: 1, sessionId: sid, workspaceSessionId: sid,
    chat: { id: 10, type: 'GROUP' }, scope: binding, providerId: 42, runId, ...change })
  const scopeReply = () => ({ runId, binding: structuredClone(binding), scope: { schemaVersion: 1, grantId, actorUserId: 7, sessionId: sid, runId,
    bindingVersion: 1, authorizationVersion: 2, sessionGeneration: 1, chatIds: [10], contactUserIds: [],
    timeRange: structuredClone(selection.timeRange), scopeKey: hash(`v1|7|${sid}|1|10||*|*`) } })
  const metadata = () => ({ schemaVersion: 1, actorUserId: 7, sessionId: sid, runId, chatId: 10, scopeKey: scopeReply().scope.scopeKey,
    bindingVersion: 1, authorizationVersion: 2, sessionGeneration: 1, anchor: structuredClone(refs[0]), through: structuredClone(refs[2]),
    capturedAt: '2026-12-18T13:34:00.123456Z', origin: READ_SUMMARY_SOURCE, readCursor: { reader: { type: 'USER', id: '7' },
      readWatermark: 7, readThrough: { messageId: 100, sequenceNumber: 7 }, revision: 17, grantId }, references: structuredClone(refs) })
  const wire = () => {
    const answer = 'Synthetic complete private READ summary [M101] [M102] [M103].', scope = scopeReply().scope
    return { runId, sessionId: sid, operationType: 'CHAT_SUMMARY', summarySource: READ_SUMMARY_SOURCE, expectedBindingVersion: 1,
      status: 'done', finishReason: 'stop', scopeState: 'available', scopeSelection: null, scope, error: null, diagnostics: [], model: 'synthetic-model',
      providerRef: { providerId: 42 }, options: { collaborationEnabled: false, webSearchEnabled: false }, attachmentRefs: [], answer, summaryContext: metadata(),
      toolCalls: [{ toolName: 'get_messages_from_anchor', status: 'SUCCESS', callId: 'd-range-read', args: { chat_id: 10, anchor_message_id: 101, through_message_id: 103 },
        result: { schemaVersion: 1, chatId: 10, scopeKey: scope.scopeKey, anchor: refs[0], through: refs[2], references: refs, messageCount: 3, complete: true,
          payloadHash: hash('synthetic actual Java bounded tool payload') } }], sources: refs.map(ref => ({ id: `M${ref.messageId}`, kind: 'message', chatId: 10, ...ref })),
      artifacts: [{ id: `summary-${runId}`, runId, kind: 'file', language: 'markdown', name: 'synthetic-read.md', content: answer,
        sizeBytes: Buffer.byteLength(answer, 'utf8'), sha256: hash(answer), callIds: ['d-range-read'], sourceIds: ['M101', 'M102', 'M103'] }] }
  }
  const ownedState = (change = {}) => ({ status: 'CURRENT', mode: 'REFRESH', receipt: { status: 'COMPLETE', owner: '7', sessionRevision: 1, coveredRevision: '17', pages: 1 },
    state: { chatId: 10, reader: { type: 'USER', id: 7 }, userId: 7, proof: 'PROVEN', readWatermark: 7, readThrough: { messageId: 100, sequenceNumber: 7 },
      latest: { messageId: 103, sequenceNumber: 10 }, unreadCount: 3, knownUnreadCount: 3, unknownMessageCount: 0, storedUnreadCount: 3, revision: 17, issues: [], ...change } })
  it('uses exact current-consent and READ bodies, canonical fixed server run and byte-verified real scope/artifact', async () => {
    const expected = capture(), before = capture({ runId: null }), receipt = scopeReply()
    assert.deepEqual(buildReadSummaryScopeRequest(before), { chatId: 10, expectedBindingVersion: 1, consent: 'CONFIRM_CURRENT_READ_SCOPE' })
    assert.equal(parseReadSummaryScopeAuthorization(receipt, before).runId, runId)
    assert.ok(await verifyReadSummaryScopeAuthorization(receipt, before))
    const request = buildReadSummaryRequest({ ...expected, input: 'NEVER_WIRE', anchorMessageId: 999, readCursor: metadata().readCursor }, receipt)
    assert.deepEqual(request, { operationType: 'CHAT_SUMMARY', summarySource: 'READ_WATERMARK', chatContext: { chatId: 10 }, runId,
      expectedBindingVersion: 1, providerId: 42, options: { visibility: 'PRIVATE_ONLY', collaborationEnabled: false, webSearchEnabled: false } })
    assert.doesNotMatch(JSON.stringify(request), /NEVER_WIRE|anchor|sourceMessage|reader|watermark|readCursor|selection|confirmed|retry|attachment|linkedKb/)
    const context = parseReadSummaryContext(metadata(), expected, receipt)
    assert.equal(context.readCursor.readWatermark, '7'); assert.deepEqual(context.references.map(ref => ref.messageId), ['101', '102', '103'])
    const run = wire(), parsed = parseReadSummaryRun(run, expected, receipt, context)
    assert.ok(parsed); assert.equal(parsed.artifact.sourceIds.length, 3); assert.ok(await verifyReadSummaryArtifactHash(parsed.artifact))
    assert.deepEqual(parseReadSummaryArtifact({ ...run.artifacts[0], summaryContext: run.summaryContext }, run, expected, receipt, context), parsed)
    assert.equal(await verifyReadSummaryArtifactHash({ ...parsed.artifact, sha256: 'b'.repeat(64) }), false)
    assert.equal(parseReadSummaryRun({ summaryContext: metadata() }, expected, receipt), null)
    assert.equal(buildReadSummaryRequest(expected, binding), null, 'a binding GET is not a Scope POST response')
    assert.equal(currentReadSummaryBinding({ ...binding, live: true }, expected), null)
  })
  it('rejects every extra/base/cursor/ref schema error and unsafe JSON Long without rounding, while preserving canonical decimal Long text', () => {
    const expected = capture(), receipt = scopeReply(), frame = value => ({ name: 'summary_context', data: { runId, summaryContext: value } })
    const value = parseReadSummaryContextEvent(frame(metadata()), expected, receipt)
    assert.ok(value); assert.equal(parseReadSummaryContextEvent(frame(metadata()), expected, receipt, value), null)
    const mutations = [data => { data.complete = true }, data => { delete data.origin }, data => { data.origin = 'MESSAGE_ANCHOR' },
      data => { data.schemaVersion = 2 }, data => { data.actorUserId = 8 }, data => { data.chatId = 11 }, data => { data.bindingVersion = 2 },
      data => { data.authorizationVersion = 3 }, data => { data.scopeKey = 'b'.repeat(64) }, data => { data.capturedAt = '2026-02-30T00:00:00Z' },
      data => { data.readCursor.reader.type = 'AGENT' }, data => { data.readCursor.reader.id = 7 }, data => { data.readCursor.reader.id = '07' },
      data => { data.readCursor.reader.extra = true }, data => { data.readCursor.grantId = 'synthetic_grant' }, data => { data.readCursor.revision = -1 },
      data => { data.readCursor.extra = true }, data => { data.readCursor.readWatermark = Number.MAX_SAFE_INTEGER + 1 },
      data => { data.readCursor.readWatermark = '07' }, data => { data.readCursor.readThrough = null }, data => { data.readCursor.readThrough.extra = 1 },
      data => { data.readCursor.readThrough.sequenceNumber = 6 }, data => { data.anchor.sequenceNumber = 7 }, data => { data.references = [] },
      data => { data.references = Array.from({ length: 201 }, () => ({ ...refs[0] })) }, data => { data.references[1].reader = 'fake' },
      data => { data.references[1].messageId = Number.MAX_SAFE_INTEGER + 1 }, data => { data.references[1].revision = '9223372036854775808' },
      data => { data.references.reverse() }, data => { data.references[1] = { ...data.references[0] } }, data => { data.through.revision++ }]
    for (const mutate of mutations) { const data = metadata(); mutate(data); assert.equal(parseReadSummaryContext(data, expected, receipt), null) }
    const large = metadata(), ref = { messageId: '9007199254740993', sequenceNumber: '9007199254740993', revision: '9223372036854775807', createdAt: refs[0].createdAt }
    large.anchor = ref; large.through = ref; large.references = [ref]
    large.readCursor.readWatermark = '9007199254740992'; large.readCursor.readThrough = { messageId: '9007199254740989', sequenceNumber: '9007199254740992' }
    large.readCursor.revision = '9223372036854775807'
    assert.equal(parseReadSummaryContext(large, expected, receipt).anchor.messageId, '9007199254740993')
    const zero = metadata(); zero.readCursor.readWatermark = 0; zero.readCursor.readThrough = null
    assert.ok(parseReadSummaryContext(zero, expected, receipt)); zero.readCursor.readThrough = { messageId: 100, sequenceNumber: 7 }
    assert.equal(parseReadSummaryContext(zero, expected, receipt), null)
    const manual = metadata(); delete manual.origin; delete manual.readCursor; delete manual.references
    const anchored = buildAnchoredSummaryContext({ owner: 7, accountRevision: 1, sessionId: sid, workspaceSessionId: sid,
      chat: { id: 10, type: 'GROUP' }, scope: binding, anchor: { id: 101, chatId: 10, key: 'synthetic current selected reference' }, runId, providerId: 42 })
    assert.ok(parseAnchoredSummaryContext(manual, anchored)); assert.equal(parseAnchoredSummaryContext(metadata(), anchored), null)
    assert.equal(parseReadSummaryContext(manual, expected, receipt), null)
  })
  it('requires exact Scope POST identity/time/UUID/version and complete source schemas plus exactly one successful same-call v1 receipt', async () => {
    const expected = capture(), receipt = scopeReply()
    for (const mutate of [data => { data.extra = true }, data => { data.runId = 'bad' }, data => { data.scope.actorUserId = 8 },
      data => { data.scope.sessionId = 'foreign_sid' }, data => { data.scope.chatIds = [10, 11] }, data => { data.scope.contactUserIds = [8] },
      data => { data.scope.bindingVersion = 2 }, data => { data.scope.sessionGeneration = 2 }, data => { data.scope.grantId = grantId.toUpperCase() },
      data => { data.scope.readGrant = true }, data => { data.binding.selection.timeRange.fromInclusive = '2026-12-18T00:00:00Z' }]) {
      const data = scopeReply(); mutate(data); assert.equal(parseReadSummaryScopeAuthorization(data, expected), null)
    }
    const fake = scopeReply(); fake.scope.scopeKey = 'b'.repeat(64)
    assert.equal(await verifyReadSummaryScopeAuthorization(fake, expected), null, 'well-shaped fake key is not canonical Java v1 Scope')
    const mutations = [data => { data.summarySource = undefined }, data => { data.status = 'running' }, data => { data.scopeState = 'unavailable'; data.scope = null },
      data => { data.expectedBindingVersion = 2 }, data => { data.scope.grantId = 'deadbeef-0000-4000-8000-000000000008' }, data => { data.scopeSelection = selection },
      data => { data.toolCalls.push(structuredClone(data.toolCalls[0])) }, data => { data.toolCalls[0].status = 'FAILED' },
      data => { data.toolCalls[0].runId = 'run_foreign_001' }, data => { data.toolCalls[0].result.complete = false },
      data => { data.toolCalls[0].result.references.pop() }, data => { data.toolCalls[0].result.readCursor = metadata().readCursor },
      data => { data.sources.pop() }, data => { data.sources[1].reader = 'fake' }, data => { data.sources[1].revision++ },
      data => { data.artifacts[0].sourceIds.pop() }, data => { data.artifacts[0].callIds = ['foreign-call'] }, data => { data.artifacts[0].content = 'partial bytes' },
      data => { data.artifacts[0].sizeBytes = Number.MAX_SAFE_INTEGER + 1 }, data => { data.artifacts.push(structuredClone(data.artifacts[0])) }]
    for (const mutate of mutations) { const data = wire(); mutate(data); assert.equal(parseReadSummaryRun(data, expected, receipt, metadata()), null) }
  })
  it('uses original server PROVEN read state, not metadata/ref counts; invalidates prefix/reader but permits a later cut outside the captured range', () => {
    const expected = capture(), cursor = parseReadSummaryContext(metadata(), expected, scopeReply()).readCursor, before = ownedState()
    assert.ok(currentReadSummaryState(before, expected, cursor))
    assert.equal(isCurrentReadSummaryState(before, ownedState({ readWatermark: 8, readThrough: { messageId: 100, sequenceNumber: 8 } }), expected, cursor), false)
    assert.equal(isCurrentReadSummaryState(before, ownedState({ readThrough: { messageId: 99, sequenceNumber: 7 } }), expected, cursor), false)
    assert.equal(currentReadSummaryState(ownedState({ reader: { type: 'AGENT', id: 7 } }), expected, cursor), null)
    assert.equal(currentReadSummaryState(ownedState({ revision: 16 }), expected, cursor), null)
    assert.equal(currentReadSummaryState({ ...before, status: 'UNKNOWN' }, expected, cursor), null)
    const later = ownedState({ revision: 18, unreadCount: 4, knownUnreadCount: 4, storedUnreadCount: 4, latest: { messageId: 104, sequenceNumber: 11 } })
    assert.equal(isCurrentReadSummaryState(before, later, expected, cursor), true)
    const rows = refs.map(ref => ({ id: ref.messageId, chatId: 10, ...ref, content: 'synthetic unchanged row', author: { type: 'USER', id: '7' } }))
    const captured = captureReadSummaryReferences(rows, 10), parsed = parseReadSummaryContext(metadata(), expected, scopeReply())
    assert.equal(isCurrentReadSummaryReferences(rows, 10, captured, parsed), true)
    assert.equal(isCurrentReadSummaryReferences([...rows, { id: 104, chatId: 10, sequenceNumber: 11, revision: 18, createdAt: refs[2].createdAt }], 10, captured, parsed), true)
    const changed = structuredClone(rows); changed[1].revision++
    assert.equal(isCurrentReadSummaryReferences(changed, 10, captured, parsed), false)
    assert.equal(isCurrentReadSummaryReferences(rows.filter(row => row.id !== 102), 10, {}, parsed), true, 'unloaded refs are not fabricated')
    for (const change of [{ owner: 8 }, { providerId: 43 }, { accountRevision: 2 }, { scope: { ...binding, bindingVersion: 2 } }])
      assert.equal(isCurrentReadSummaryContext(expected, capture(change)), false)
  })
})

/** B2 MENU/MAIN SOURCE_ONLY / NOT RUN: extract actual two-SFC callbacks with synthetic state, not a Vue/browser/API test. */
describe('B2 canonical summary menu and independent main-panel anchor', () => {
  async function fixture() {
    const list = await readFile(new URL('./MessageList.vue', import.meta.url), 'utf8')
    const middle = await readFile(new URL('../layout/MiddlePanel.vue', import.meta.url), 'utf8')
    const menuStart = list.indexOf('let summaryMenuTicket ='), menuEnd = list.indexOf('const messageSegments =', menuStart)
    const coreStart = middle.indexOf('const summaryAnchorSelection ='), coreEnd = middle.indexOf('const suggestTargetMessageId =', coreStart)
    const handlerStart = middle.indexOf('const handleSummaryFrom ='), handlerEnd = middle.indexOf('const handleSummarySource =', handlerStart)
    assert.ok(menuStart >= 0 && menuEnd > menuStart); assert.ok(coreStart >= 0 && coreEnd > coreStart)
    assert.ok(handlerStart >= 0 && handlerEnd > handlerStart, 'use the real SFC callbacks, not copied UI implementations')
    const row = { id: 101, chatId: 10, revision: 15, sequenceNumber: 8, createdAt: '2026-12-18T10:00:00',
      content: 'Synthetic current real-row fixture', type: 'TEXT', author: { type: 'USER', id: '7' } }
    const account = { revision: 1 }, current = { value: true }, menuWatch = [], mainWatch = [], menuUnmount = [], mainUnmount = []
    const events = [], calls = { summary: [], legacy: [], close: 0 }
    const userStore = { currentUser: { id: 7 }, token: 'synthetic-token', isLoggedIn: true,
      captureSession: () => ({ token: userStore.token, revision: account.revision }) }
    const env = { canonicalSummaryMessageId, summaryAnchorReference, agentMessageScopeKey, buildAnchoredSummaryContext, userStore,
      chatStore: { activeChat: { id: 10, type: 'GROUP' } }, agentStore: { sessionId: 'as_menu_owned', streaming: false },
      workspace: { sessionId: 'as_menu_owned', bindingVersion: 1, sessionGeneration: 1,
        scopeSelection: { targets: [{ type: 'group', id: 10 }], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } } },
      navigationGeneration: { value: 1 }, currentMessages: { value: [row] }, isImConversation: { value: true }, aiActionBusy: { value: false },
      props: { handoffBusy: false }, chatAiRef: { value: { triggerSummaryFrom: value => calls.summary.push(value),
        trigger: (mode, options) => calls.legacy.push({ mode, options }), closePanel: () => calls.close++ } },
      messageContext: () => () => current.value, ref: value => ({ value }), computed: read => ({ get value() { return read() } }),
      watch: (source, callback, options) => mainWatch.push({ source, callback, options }), onBeforeUnmount: callback => mainUnmount.push(callback) }
    const main = new Function('env', `const { ref, computed, watch, onBeforeUnmount, canonicalSummaryMessageId, summaryAnchorReference,
      agentMessageScopeKey, buildAnchoredSummaryContext, userStore, chatStore, agentStore, workspace, navigationGeneration,
      currentMessages, isImConversation, aiActionBusy, props, chatAiRef, messageContext } = env; const panelAlive = true;
      const cancelVisibleReads = () => {}; // This original menu unit has no in-flight automatic read.
      ${middle.slice(coreStart, coreEnd)}\n${middle.slice(handlerStart, handlerEnd)}
      return { summaryAnchorSelection, summaryGestureContextKey, clearSummaryAnchorSelection, handleChatAiAction, handleSummaryFrom };`)(env)
    const props = { messages: env.currentMessages.value, chatId: 10, summaryBusy: false, summaryContextKey: main.summaryGestureContextKey.value }
    const menu = new Function('env', `const { props, userStore, canonicalSummaryMessageId, summaryAnchorReference, watch, onBeforeUnmount, emit } = env;
      ${list.slice(menuStart, menuEnd)}
      return { canSummarizeFrom, captureSummaryMenu, summarizeFrom, clearSummaryMenu };`)
      ({ ...env, props, watch: (source, callback, options) => menuWatch.push({ source, callback, options }),
        onBeforeUnmount: callback => menuUnmount.push(callback), emit: (name, data) => events.push({ name, data }) })
    const refresh = () => {
      props.messages = env.currentMessages.value; props.chatId = env.chatStore.activeChat.id; props.summaryContextKey = main.summaryGestureContextKey.value
    }
    return { list, middle, env, account, current, props, row, menu, main, events, calls, refresh, menuWatch, mainWatch, menuUnmount, mainUnmount }
  }

  it('emits one canonical anchor with local invalidation and revalidates the current row/chat/Scope before forwarding to the existing panel', async () => {
    const test = await fixture(), { menu, main, props, env, row } = test
    assert.equal(menu.canSummarizeFrom(row), true)
    menu.captureSummaryMenu({ ...row, id: '101' }, true); menu.summarizeFrom(row); menu.summarizeFrom(row)
    assert.equal(test.events.length, 1); assert.equal(test.events[0].name, 'summaryFrom')
    const selected = test.events[0].data
    assert.deepEqual(Object.keys(selected).sort(), ['anchorMessageId', 'invalidation']); assert.equal(selected.anchorMessageId, 101)
    assert.deepEqual(Object.keys(selected.invalidation).sort(), ['anchorKey', 'contextKey'])
    assert.equal(selected.invalidation.contextKey, props.summaryContextKey)
    assert.equal(selected.invalidation.anchorKey, summaryAnchorReference(env.currentMessages.value, 101, 10).key)
    assert.equal(main.handleSummaryFrom(selected), true); assert.equal(test.calls.summary.length, 1)
    assert.deepEqual(main.summaryAnchorSelection.value, selected); assert.deepEqual(test.calls.summary[0], selected)
    assert.deepEqual(test.calls.legacy, []); assert.equal(test.calls.close, 0)
    const captured = buildAnchoredSummaryContext({ owner: 7, accountRevision: 1, sessionId: env.agentStore.sessionId,
      workspaceSessionId: env.workspace.sessionId, chat: env.chatStore.activeChat, scope: { bindingVersion: 1, sessionGeneration: 1,
        selection: env.workspace.scopeSelection }, anchor: summaryAnchorReference(env.currentMessages.value, 101, 10), runId: 'run_menu_fixture_001' })
    const request = buildAnchoredSummaryRequest(captured, { scopeSelection: env.workspace.scopeSelection, scopeConfirmed: true, expectedBindingVersion: 1 })
    assert.equal(request.anchorMessageId, selected.anchorMessageId)
    for (const field of ['invalidation', 'sourceMessageId', 'replyToMessageId', 'content', 'sequenceNumber', 'createdAt', 'author']) {
      assert.equal(Object.hasOwn(request, field), false, field)
      assert.equal(Object.hasOwn(selected, field), field === 'invalidation', field)
    }
  })

  it('rejects stale account/session/chat/Scope/navigation/revision gestures, pending/bad/duplicate rows and C2-shaped payloads without retargeting', async () => {
    const changes = [test => { test.account.revision++; test.env.userStore.token = 'new-token' }, test => { test.env.userStore.currentUser.id = 8 },
      test => { test.env.agentStore.sessionId = 'as_other'; test.env.workspace.sessionId = 'as_other' }, test => { test.env.chatStore.activeChat.id = 11 },
      test => { test.env.workspace.bindingVersion++ }, test => { test.env.workspace.sessionGeneration++ }, test => { test.env.navigationGeneration.value++ },
      test => { test.env.currentMessages.value = [{ ...test.row, revision: 16 }] }, test => { test.env.currentMessages.value = [{ ...test.row, status: 'pending' }] },
      test => { test.env.currentMessages.value = [{ ...test.row, isRecalled: true }] }, test => { test.env.currentMessages.value = [test.row, { ...test.row, id: '101' }] }]
    for (const change of changes) {
      const test = await fixture(), old = { anchorMessageId: 101, invalidation: { contextKey: test.props.summaryContextKey,
        anchorKey: summaryAnchorReference(test.env.currentMessages.value, 101, 10).key } }
      test.menu.captureSummaryMenu(test.row, true); change(test); test.refresh(); test.menu.summarizeFrom(test.row)
      assert.deepEqual(test.events, []); assert.equal(test.main.handleSummaryFrom(old), false)
      assert.equal(test.main.summaryAnchorSelection.value, null); assert.deepEqual(test.calls.summary, []); assert.deepEqual(test.calls.legacy, [])
    }
    const test = await fixture(), valid = { anchorMessageId: 101, invalidation: { contextKey: test.props.summaryContextKey,
      anchorKey: summaryAnchorReference(test.env.currentMessages.value, 101, 10).key } }
    for (const bad of [{ ...valid, anchorMessageId: '0101' }, { ...valid, anchorMessageId: 'temp-101' }, { ...valid, confirmed: true },
      { sourceMessageId: 101, invalidation: valid.invalidation }, { ...valid, replyToMessageId: 101 }]) assert.equal(test.main.handleSummaryFrom(bad), false)
    test.menu.summarizeFrom(test.row); assert.deepEqual(test.events, [], 'a command without an opened menu ticket is not an explicit selection')
    test.current.value = false; assert.equal(test.main.handleSummaryFrom(valid), false)
    assert.deepEqual(test.calls.summary, []); assert.deepEqual(test.calls.legacy, [])
  })

  it('clears only its independent summary selection on actual registered context/reference/account/unmount callbacks', async () => {
    const select = test => {
      test.menu.captureSummaryMenu(test.row, true); test.menu.summarizeFrom(test.row)
      assert.equal(test.main.handleSummaryFrom(test.events[0].data), true)
    }
    for (const reason of ['scope', 'row', 'account', 'unmount']) {
      const test = await fixture(); select(test)
      if (reason === 'scope') { test.env.workspace.bindingVersion++; test.mainWatch[0].callback(test.main.summaryGestureContextKey.value) }
      if (reason === 'row') { test.env.currentMessages.value = [{ ...test.row, revision: 16 }]; test.mainWatch[1].callback() }
      if (reason === 'account') { test.env.userStore.token = 'other-token'; test.mainWatch[2].callback() }
      if (reason === 'unmount') test.mainUnmount[0]()
      assert.equal(test.main.summaryAnchorSelection.value, null); assert.equal(test.calls.close, 1)
      test.main.clearSummaryAnchorSelection(); assert.equal(test.calls.close, 1, 'an unrelated result/C2 panel is not closed without an owned summary selection')
      assert.deepEqual(test.calls.legacy, []); assert.equal(test.calls.summary.length, 1)
    }
    const menu = await fixture(); menu.menu.captureSummaryMenu(menu.row, true); menu.menuWatch[0].callback(); menu.menu.summarizeFrom(menu.row)
    assert.deepEqual(menu.events, [])
    menu.menu.captureSummaryMenu(menu.row, true); menu.env.currentMessages.value = [{ ...menu.row, revision: 16 }]; menu.refresh()
    menu.menuWatch[1].callback(); menu.menu.summarizeFrom(menu.row); assert.deepEqual(menu.events, [])
    const gone = await fixture(); gone.menu.captureSummaryMenu(gone.row, true); gone.menuUnmount[0](); gone.menu.summarizeFrom(gone.row)
    assert.deepEqual(gone.events, [])
    const legacy = await fixture(); select(legacy)
    legacy.main.handleChatAiAction('summary'); legacy.main.handleChatAiAction('todos'); legacy.main.handleChatAiAction('reply', { targetMessageId: 101 })
    assert.equal(legacy.main.summaryAnchorSelection.value, null); assert.equal(legacy.calls.close, 0)
    assert.deepEqual(legacy.calls.legacy, [{ mode: 'summary', options: {} }, { mode: 'todos', options: {} }, { mode: 'reply', options: { targetMessageId: 101 } }])
  })

  it('keeps the real menu/helper/independent-anchor wiring, old USER/C2 actions and source jump without a message/Scope/API bypass', async () => {
    const { list, middle } = await fixture()
    assert.match(list, /canonicalSummaryMessageId, summaryAnchorReference/)
    assert.match(list, /@visible-change="visible => captureSummaryMenu\(msg, visible\)"/)
    assert.match(list, /summaryAnchorReference\(props\.messages, id, props\.chatId\)/)
    assert.match(list, /emit\('summaryFrom', \{ anchorMessageId: anchor\.id, invalidation:/)
    assert.doesNotMatch(list, /emit\('summaryFrom'.*(?:sourceMessageId|replyToMessageId|content|createdAt|sequenceNumber|author|confirmed)/)
    assert.match(middle, /:summary-context-key="summaryGestureContextKey"/)
    assert.match(middle, /@summary-from="handleSummaryFrom"/)
    assert.match(middle, /const summaryAnchorSelection = ref\(null\)/)
    assert.match(middle, /summaryAnchorReference\(currentMessages\.value, id, chatStore\.activeChat\?\.id\)/)
    assert.match(middle, /triggerSummaryFrom\(summaryAnchorSelection\.value\)/)
    const handler = middle.slice(middle.indexOf('const handleSummaryFrom ='), middle.indexOf('const handleSummarySource ='))
    assert.doesNotMatch(handler, /\b(?:sourceMessageId|replyToMessageId|input|operationType|providerId|agentAPI|streamAgentChat|createSession|ensureSession|bindMessageAuthor|takeScope|markRead|sendMessage|confirmMessageDraft|replyPublish|suggestReply)\b/)
    for (const mode of ['summary', 'todos']) assert.ok(middle.includes(`@click="handleChatAiAction('${mode}')"`))
    assert.match(middle, /@click="handleChatAiAction\('reply', \{ targetMessageId: suggestTargetMessageId \}\)"/)
    assert.match(middle, /chatAiRef\.value\?\.trigger\(mode, options\)/)
    assert.match(list, /emit\('agentDraft', \{ type: 'AGENT', actorId: props\.agentDraftBinding\.agentId,/)
    assert.match(middle, /triggerAgentDraft\(\{ actorId: binding\.agentId, sourceMessageId: source\.id, replyToMessageId: reply\.id \}\)/)
    assert.match(middle, /messageInputRef\.value\?\.prefill\(text\)/)
    assert.match(middle, /normalized\?\.author\?\.type !== 'USER'/)
    assert.match(middle, /@agent-message-published="handleAgentMessagePublished"/)
    assert.match(middle, /@locate-summary-source="handleSummarySource"/)
    assert.match(middle, /messageLocation\.value = readBound \? \{ chatId, id: source\.messageId, summarySource: 'READ_WATERMARK', readSource \}\s*: \{ chatId, id: source\.messageId \}/)
  })
})

/** B2 PANEL/API SOURCE_ONLY / NOT RUN: execute actual SFC consumers against local transport/owned-GET boundaries only. */
describe('B2 result panel consumes shared contracts and current owned GETs', () => {
  const deferred = () => { let resolve; const promise = new Promise(done => { resolve = done }); return { promise, resolve } }
  async function panelFixture(options = {}) {
    const source = await readFile(new URL('./ChatAiActions.vue', import.meta.url), 'utf8')
    const apiSource = await readFile(new URL('../../services/agentApi.js', import.meta.url), 'utf8')
    const refs = [101, 102, 103].map((messageId, index) => ({ messageId, sequenceNumber: 8 + index, revision: 15 + index,
      createdAt: `2026-12-18T10:0${index}:00.123456` }))
    const selection = { targets: [{ type: 'group', id: 10 }], timeRange: { fromInclusive: null, toExclusive: null, timeZone: 'UTC' } }
    const binding = { bindingVersion: 1, sessionGeneration: 1, selection }, sid = 'as_panel_fixture', runId = 'run_panel_fixture_001'
    const flags = { status: 'done', ...options }, calls = [], events = [], watchers = [], unmount = []
    const effects = { messages: 0, read: 0, unread: 0, watermarks: 0, agentReplies: 0 }, zero = { ...effects }
    const posted = deferred(), entered = deferred(), held = deferred(), done = deferred(), consentEntered = deferred(), consentHeld = deferred()
    const readEntered = deferred(), readHeld = deferred(), heldReadEntered = deferred(), readCalls = [], readEvents = [], receiptScopes = new WeakMap()
    let handlers, cancelled = 0, runReads = 0, interceptor
    const storage = new Map([['token', 'fixture-token'], ['user', '{"id":7}']])
    const localStorage = { getItem: key => storage.get(key) ?? null }
    const userStore = { currentUser: { id: 7 }, token: 'fixture-token', revision: 1, isLoggedIn: true,
      captureSession() { return { revision: this.revision, token: this.token, owner: this.currentUser.id,
        storedToken: localStorage.getItem('token'), storedUser: localStorage.getItem('user') } } }
    const props = { chat: { id: 10, type: 'GROUP' }, messages: refs.map(ref => ({ id: ref.messageId, chatId: 10, ...ref,
      content: 'SYNTHETIC_LOCAL_BODY_NOT_SENT', type: 'TEXT', author: { type: 'USER', id: '7' } })), handoffBusy: false }
    const workspace = { sessionId: sid, bindingVersion: 1, sessionGeneration: 1, scopeSelection: structuredClone(selection), scopeConfirmed: true,
      takeScope(fresh) { assert.equal(fresh, true); assert.equal(this.scopeConfirmed, true); this.scopeConfirmed = false;
        return { scopeSelection: this.scopeSelection, scopeConfirmed: true, expectedBindingVersion: this.bindingVersion } } }
    const agentStore = { sessionId: sid, activeProviderId: 42, streaming: false }, route = { fullPath: '/chat/10' }, navigationGeneration = { value: 0 }
    const chatStore = { async syncChatReadState(chatId, config) {
      config.assertCurrent(); const account = { ...userStore.captureSession() }
      readCalls.push({ chatId, signal: config.signal }); readEntered.resolve()
      if (flags.holdReadState || flags.holdReadOrdinal === readCalls.length) { heldReadEntered.resolve(); await readHeld.promise }
      config.assertCurrent()
      if (flags.readFailure) throw flags.readFailure
      const receipt = Object.freeze({ status: 'COMPLETE', owner: String(account.owner), sessionRevision: account.revision,
        namespace: 'synthetic-panel-read-cache', coveredRevision: '17', pages: 1 })
      receiptScopes.set(receipt, account)
      const count = flags.unread && !flags.emptyUnread ? 3 : 0, prefix = count ? flags.watermark ?? 7 : 10
      const state = normalizeMessageReadState({ chatId, reader: { type: 'USER', id: account.owner }, userId: account.owner,
        proof: flags.readUnknown ? 'UNPROVABLE' : 'PROVEN', readWatermark: flags.readUnknown ? null : prefix,
        readThrough: flags.readUnknown ? null : { messageId: count ? flags.readThroughId ?? 100 : 103, sequenceNumber: prefix }, latest: { messageId: 103, sequenceNumber: 10 },
        unreadCount: flags.readUnknown ? null : count, knownUnreadCount: flags.readUnknown ? 0 : count, unknownMessageCount: flags.readUnknown ? 1 : 0,
        storedUnreadCount: count, revision: 17, issues: flags.readUnknown ? ['MISSING_READ_STATUS'] : [] }, { chatId, userId: account.owner })
      return { status: flags.readUnknown ? 'UNKNOWN' : 'CURRENT', mode: 'REFRESH', receipt, state }
    } }
    const syncService = { isDeltaSyncReceiptCurrent: (_stores, receipt) => {
      const captured = receiptScopes.get(receipt), now = userStore.captureSession()
      return Boolean(captured && ['owner', 'token', 'revision', 'storedToken', 'storedUser'].every(key => captured[key] === now[key]))
    } }
    const hash = text => createHash('sha256').update(text).digest('hex')
    function metadata() { return { schemaVersion: 1, actorUserId: 7, sessionId: sid, runId, chatId: 10,
      scopeKey: hash(flags.unread ? `v1|7|${sid}|1|10||*|*` : 'synthetic scope'),
      bindingVersion: 1, authorizationVersion: 2, sessionGeneration: 1, anchor: { ...refs[0] }, through: { ...refs[2] }, capturedAt: '2026-12-18T13:34:00.123456Z',
      ...(flags.unread ? { origin: READ_SUMMARY_SOURCE, readCursor: { reader: { type: 'USER', id: '7' }, readWatermark: 7,
        readThrough: { messageId: 100, sequenceNumber: 7 }, revision: 17, grantId: 'deadbeef-0000-4000-8000-000000000007' }, references: structuredClone(refs) } : {}) } }
    function scopeReceipt() { return { runId, binding: structuredClone(binding), scope: { schemaVersion: 1,
      grantId: 'deadbeef-0000-4000-8000-000000000007', actorUserId: 7, sessionId: sid, runId, bindingVersion: 1,
      authorizationVersion: 2, sessionGeneration: 1, chatIds: [10], contactUserIds: [], timeRange: structuredClone(selection.timeRange), scopeKey: metadata().scopeKey } } }
    function wire() {
      const context = metadata(), answer = 'Synthetic owned complete summary [M101] [M102] [M103].'
      const run = { runId, sessionId: sid, operationType: 'CHAT_SUMMARY', status: flags.status, finishReason: 'stop', scopeState: 'available',
        error: null, diagnostics: [], model: 'synthetic-model', providerRef: { providerId: 42 }, answer, scopeSelection: selection, summaryContext: context,
        scope: { schemaVersion: 1, grantId: 'synthetic_panel_grant', actorUserId: 7, sessionId: sid, runId,
          bindingVersion: 1, authorizationVersion: 2, sessionGeneration: 1, chatIds: [10], contactUserIds: [], timeRange: selection.timeRange, scopeKey: context.scopeKey },
        toolCalls: [{ toolName: 'get_messages_from_anchor', status: 'SUCCESS', callId: 'synthetic-range-read',
          args: { chat_id: 10, anchor_message_id: 101, through_message_id: 103 }, result: { schemaVersion: 1, chatId: 10, scopeKey: context.scopeKey,
            anchor: refs[0], through: refs[2], references: refs, messageCount: 3, complete: true, payloadHash: hash('synthetic actual tool body') } }],
        sources: refs.map(ref => ({ id: `M${ref.messageId}`, kind: 'message', chatId: 10, ...ref })),
        artifacts: [{ id: `summary-${runId}`, runId, kind: 'file', language: 'markdown', name: 'synthetic-summary.md', content: answer,
          sha256: hash(answer), callIds: ['synthetic-range-read'], sourceIds: ['M101', 'M102', 'M103'] }] }
      if (flags.unread) {
        run.summarySource = READ_SUMMARY_SOURCE; run.scopeSelection = null; run.expectedBindingVersion = 1; run.scope = scopeReceipt().scope
        run.options = { collaborationEnabled: false, webSearchEnabled: false }; run.attachmentRefs = []
        run.artifacts[0].sizeBytes = Buffer.byteLength(answer, 'utf8')
      }
      flags.mutateRun?.(run, runReads)
      return run
    }
    const envelope = data => ({ data: { code: 'OK', data } })
    const client = { interceptors: { request: { use: handler => { interceptor = handler } } }, async get(url, config = {}) {
      config.headers ??= {}; interceptor(config); calls.push({ method: 'GET', url, config })
      if (flags.rejectGet) throw flags.rejectGet
      if (url.endsWith('/runs')) { ++runReads; if (flags.holdRunRead === runReads) { entered.resolve(); await held.promise } return envelope({ runs: [wire()] }) }
      if (url.endsWith('/scope')) return envelope(flags.binding ?? binding)
      if (url === '/agent/providers') return envelope(flags.providers ?? [{ id: 42, purpose: 'chat', provider: 'synthetic-provider', displayName: 'Synthetic owned model',
        defaultModel: 'synthetic-model', hasApiKey: true, keyOptional: false, default: true, status: 'unknown', revision: 'synthetic-catalog-revision' }])
      assert.equal(url, `/agent/sessions/${sid}`); return envelope({ sessionId: sid, boundChatId: 10, scope: flags.binding ?? binding })
    }, async post(url, payload, config) {
      if (!flags.unread || !url.endsWith('/summary-scope')) { effects.agentReplies++; throw new Error('Unexpected non-stream write') }
      config.headers ??= {}; interceptor(config); calls.push({ method: 'POST', url, payload, config }); consentEntered.resolve()
      assert.deepEqual(payload, { chatId: 10, expectedBindingVersion: 1, consent: 'CONFIRM_CURRENT_READ_SCOPE' })
      if (flags.holdConsent) await consentHeld.promise
      if (flags.rejectConsent) throw flags.rejectConsent
      const data = scopeReceipt(); flags.mutateConsent?.(data); return envelope(data)
    } }
    const prefixEnd = apiSource.indexOf('/**\n * Streaming chat')
    assert.ok(prefixEnd > 0)
    const api = new Function('env', `const { axios, API_BASE_URL, i18n, HTTP_MESSAGE_PROTOCOL, HTTP_MESSAGE_PROTOCOL_HEADER, localStorage } = env;\n${apiSource.slice(0, prefixEnd).replace(/^import .*$/gm, '').replace(/^export /gm, '')}\nreturn { agentAPI, agentData, agentOwnerId };`)
      ({ axios: { create: () => client }, API_BASE_URL: '/api', i18n: { global: { t: key => key } },
        HTTP_MESSAGE_PROTOCOL: 'typed-author-v1', HTTP_MESSAGE_PROTOCOL_HEADER: 'X-Nexus-Message-Protocol', localStorage })
    const ref = value => ({ value }), state = Object.fromEntries(['open', 'mode', 'busy', 'syncing', 'status', 'result', 'errorKey',
      'summaryAnchorId', 'summaryRequest', 'summaryRun', 'summaryError', 'summaryContext', 'summaryWorking', 'summaryMetadataInvalid', 'summaryObservedReferences', 'summaryReadState',
      'syncState', 'syncErrorStep', 'replyTargetMessageId', 'replyPublishState', 'agentRequest', 'agentDraft', 'agentConfirmation', 'agentStatus', 'agentError', 'taskBusyIds', 'unreadSummary', 'readScopeDialog'].map(key => [key, ref(null)]))
    state.status.value = 'idle'; state.summaryMetadataInvalid.value = false; state.summaryWorking.value = ''; state.syncing.value = false
    const getValue = getter => Array.isArray(getter) ? getter.map(get => get()) : getter()
    const watch = (getter, callback, options) => watchers.push({ getter, callback, options, previous: getValue(getter), serialized: JSON.stringify(getValue(getter)) })
    const notify = () => { for (const watcher of watchers) { const next = getValue(watcher.getter), previous = watcher.previous, serialized = JSON.stringify(next);
      const changed = serialized !== watcher.serialized; watcher.previous = next; watcher.serialized = serialized; if (changed) watcher.callback(next, previous) } }
    const streamAgentChat = (sessionId, payload, actualHandlers, config) => {
      handlers = actualHandlers; calls.push({ method: 'POST', sessionId, payload, config }); posted.resolve()
      return { done: done.promise, cancel() { ++cancelled; done.resolve() } }
    }
    const env = { ...api, props, userStore, chatStore, syncService, agentStore, workspace, route, navigationGeneration, state, watch, onBeforeUnmount: callback => unmount.push(callback),
      canonicalSummaryMessageId, summaryAnchorReference, buildAnchoredSummaryContext, buildAnchoredSummaryRequest, isCurrentAnchoredSummaryContext,
      parseAnchoredSummaryContextEvent, parseAnchoredSummaryRun, parseAnchoredSummaryArtifact, agentMessageScopeKey, isAbortError, mapChatAiErrorKey,
      READ_SUMMARY_SOURCE, buildReadSummaryContext, isCurrentReadSummaryContext, currentReadSummaryBinding, captureReadSummaryProvider,
      captureReadSummaryReferences, isCurrentReadSummaryReferences, buildReadSummaryScopeRequest, buildReadSummaryRequest,
      parseReadSummaryContextEvent, parseReadSummaryRun, parseReadSummaryArtifact, currentReadSummaryState, isCurrentReadSummaryState,
      verifyReadSummaryScopeAuthorization, verifyReadSummaryArtifactHash,
      streamAgentChat, t: key => key, emit: (name, data) => {
        if (name === 'unreadSummaryActive') return // UI activity suppression is not a source/message/publication event.
        if (name === 'ownedReadState') { readEvents.push(data); if (flags.unread) props.ownedReadState = data.result; return } // Read-only evidence is not a message/source/publication event.
        events.push({ name, data }); if (/Published|prefillInput/.test(name)) effects.messages++
      } }
    const reset = source.slice(source.indexOf('const resetPanel = () =>'), source.indexOf('const newReplyClientMsgId = () =>'))
    const life = source.slice(source.indexOf('watch(\n  ['), source.indexOf('const captureGuard = (seq)'))
    const guard = source.slice(source.indexOf('const captureGuard = (seq)'), source.indexOf('// B2 local snapshots'))
    const core = source.slice(source.indexOf('const currentSummaryContext ='), source.indexOf('const trigger = async'))
    const readCore = source.slice(source.indexOf('// D READ:'), source.indexOf('const textLabels ='))
    assert.ok(reset && life && guard && core, 'actual reset/lifecycle/guard/B2 source is present')
    assert.ok(readCore.startsWith('// D READ:') && readCore.includes('const triggerUnreadSummary ='), 'consume ACTUAL READ SFC, not a copied authorization algorithm')
    const actual = new Function('env', `const { props, userStore, chatStore, syncService, agentStore, workspace, route, navigationGeneration, state, watch, onBeforeUnmount,
      agentAPI, agentData, agentOwnerId, canonicalSummaryMessageId, summaryAnchorReference, buildAnchoredSummaryContext, buildAnchoredSummaryRequest,
      isCurrentAnchoredSummaryContext, parseAnchoredSummaryContextEvent, parseAnchoredSummaryRun, parseAnchoredSummaryArtifact, agentMessageScopeKey,
      isAbortError, mapChatAiErrorKey, streamAgentChat, t, emit, READ_SUMMARY_SOURCE, buildReadSummaryContext, isCurrentReadSummaryContext,
      currentReadSummaryBinding, captureReadSummaryProvider, captureReadSummaryReferences, isCurrentReadSummaryReferences,
      buildReadSummaryScopeRequest, buildReadSummaryRequest, parseReadSummaryContextEvent, parseReadSummaryRun, parseReadSummaryArtifact,
      currentReadSummaryState, isCurrentReadSummaryState, verifyReadSummaryScopeAuthorization, verifyReadSummaryArtifactHash } = env;
      const { open, mode, busy, syncing, status, result, errorKey, summaryAnchorId, summaryRequest, summaryRun, summaryError, summaryContext, summaryWorking,
        summaryMetadataInvalid, summaryObservedReferences, summaryReadState, syncState, syncErrorStep, replyTargetMessageId, replyPublishState, agentRequest, agentDraft, agentConfirmation, agentStatus, agentError, taskBusyIds, unreadSummary, readScopeDialog } = state;
      let alive = true, requestSeq = 0, abortController = null, summaryStream = null, agentStream = null, agentExpiryTimer = null;
      const setBusy = value => { busy.value = value }, closeScheduleEditor = () => {}, newReplyClientMsgId = () => 'panel_fixture_001';
      ${reset}\n${life}\n${guard}\n${core}\n${readCore}\nreturn { triggerSummaryFrom, reloadSummaryRun, locateSummarySource, resetPanel,
        triggerUnreadSummary, confirmUnreadSummaryScope, cancelUnreadSummary, reloadUnreadSummaryRun, locateUnreadSummarySource };`)(env)
    const choose = () => ({ anchorMessageId: 101, invalidation: { anchorKey: summaryAnchorReference(props.messages, 101, 10).key,
      contextKey: JSON.stringify([7, userStore.revision, sid, 10, agentMessageScopeKey({ bindingVersion: 1, sessionGeneration: 1, selection }), navigationGeneration.value]) } })
    return { actual, state, env, source, calls, events, readCalls, readEvents, readEntered: readEntered.promise, heldReadEntered: heldReadEntered.promise, releaseRead: readHeld.resolve,
      effects, zero, flags, storage, notify, unmount, metadata, wire, choose, scopeReceipt,
      consentEntered: consentEntered.promise, releaseConsent: consentHeld.resolve, posted: posted.promise, entered: entered.promise, release: held.resolve, get cancelled() { return cancelled },
      frame: value => handlers.onEvent(value), delta: text => handlers.onDelta({ runId, text }),
      finish: () => { handlers.onDone({ runId, finishReason: 'stop' }); handlers.onClose({ completed: true, cancelled: false }); done.resolve() },
      interrupt: () => { handlers.onTransportError({ code: 'STREAM_INCOMPLETE', message: 'Synthetic interruption' }); done.resolve() } }
  }
  it('consumes one metadata frame and working delta, then only completed owned run/artifact GETs become a real summary and source jump', async () => {
    const f = await panelFixture(), running = f.actual.triggerSummaryFrom(f.choose())
    await f.posted
    const post = f.calls.find(call => call.method === 'POST')
    assert.equal(post.payload.anchorMessageId, 101); assert.equal(post.payload.operationType, 'CHAT_SUMMARY')
    assert.equal(post.config.token, 'fixture-token'); assert.equal(post.sessionId, 'as_panel_fixture')
    assert.deepEqual(post.payload.options, { visibility: 'PRIVATE_ONLY', collaborationEnabled: false, webSearchEnabled: false })
    for (const field of ['sourceMessageId', 'replyToMessageId', 'content', 'sequenceNumber', 'revision', 'summaryContext', 'author', 'model', 'writeAuthorization']) assert.equal(Object.hasOwn(post.payload, field), false, field)
    assert.equal(JSON.stringify(post.payload).includes('SYNTHETIC_LOCAL_BODY_NOT_SENT'), false)
    f.frame({ name: 'summary_context', data: { runId: post.payload.runId, summaryContext: f.metadata() } }); f.delta('Synthetic working bytes')
    assert.equal(f.state.status.value, 'loading'); assert.equal(f.state.result.value, null); assert.equal(f.state.summaryRun.value, null)
    assert.equal(f.state.summaryWorking.value, 'Synthetic working bytes'); assert.equal(f.calls.filter(call => call.url?.endsWith('/runs')).length, 0)
    f.finish(); await running
    assert.equal(f.state.status.value, 'ready'); assert.equal(f.state.result.value.summary, f.wire().answer)
    assert.deepEqual(f.state.summaryRun.value.sources.map(source => source.messageId), [101, 102, 103])
    assert.equal(f.state.summaryRun.value.range.anchor.messageId, 101); assert.equal(f.state.summaryRun.value.range.through.messageId, 103)
    assert.equal(f.calls.filter(call => call.url?.endsWith('/runs')).length, 2)
    assert.ok(f.calls.filter(call => call.method === 'GET').every(call => call.config.headers.Authorization === 'Bearer fixture-token' && call.config.signal instanceof AbortSignal))
    await f.actual.locateSummarySource(102)
    assert.equal(f.events.length, 1); assert.equal(f.events[0].name, 'locateSummarySource'); assert.equal(f.events[0].data.source.messageId, 102)
    assert.equal(f.calls.filter(call => call.method === 'POST').length, 1); assert.deepEqual(f.effects, f.zero)
  })
  it('manually recovers only via current owned session/Scope/list/artifact fields after an interruption, without another model POST or polling', async () => {
    const f = await panelFixture(), running = f.actual.triggerSummaryFrom(f.choose())
    await f.posted; f.frame({ name: 'summary_context', data: { runId: f.metadata().runId, summaryContext: f.metadata() } }); f.delta('Never a result')
    f.interrupt(); await running
    assert.equal(f.state.status.value, 'error'); assert.equal(f.state.result.value, null); assert.ok(f.cancelled > 0)
    assert.equal(f.calls.filter(call => call.url?.endsWith('/runs')).length, 0)
    const recovered = await f.actual.reloadSummaryRun()
    assert.equal(recovered.summary, f.wire().answer); assert.equal(f.state.status.value, 'ready')
    assert.equal(f.calls.filter(call => call.method === 'POST').length, 1); assert.deepEqual(f.effects, f.zero)
  })
  it('rejects duplicate/malformed metadata, unfinished/revoked/failed runs and disagreeing owned artifact bytes with cancellation and no result', async () => {
    for (const kind of ['duplicate', 'metadata', 'missing-metadata', 'unfinished', 'revoked', 'failed', 'artifact', 'artifact-context']) {
      const f = await panelFixture({ status: kind === 'unfinished' ? 'running' : 'done', mutateRun: (run, read) => {
        if (kind === 'revoked') { run.scope = null; run.scopeState = 'unavailable' }
        if (kind === 'failed') run.error = { code: 'SYNTHETIC_FAILED' }
        if (kind === 'artifact' && read === 2) run.artifacts[0].content = 'Synthetic changed artifact'
        if (kind === 'artifact-context' && read === 2) run.artifacts[0].summaryContext = { ...run.summaryContext, chatId: 11 }
      } }), running = f.actual.triggerSummaryFrom(f.choose())
      await f.posted
      const frame = { name: 'summary_context', data: { runId: f.metadata().runId, summaryContext: f.metadata() } }
      if (kind === 'metadata') frame.data.complete = true
      if (kind !== 'missing-metadata') f.frame(frame); if (kind === 'duplicate') f.frame(frame)
      f.finish(); await running
      assert.equal(f.state.status.value, 'error', kind); assert.equal(f.state.result.value, null, kind); assert.equal(f.state.summaryRun.value, null, kind)
      assert.ok(f.cancelled > 0, kind); assert.deepEqual(f.effects, f.zero); assert.deepEqual(f.events, [])
      if (kind === 'revoked') { assert.equal(f.state.summaryRequest.value, null); assert.equal(await f.actual.reloadSummaryRun(), null) }
      if (['metadata', 'duplicate'].includes(kind)) { assert.equal(await f.actual.reloadSummaryRun(), null); assert.equal(f.calls.filter(call => call.url?.endsWith('/runs')).length, 0) }
    }
  })
  it('cancels on actual owned-GET 401/403 and changed server binding/Scope, without retaining a recoverable old request or reading messages', async () => {
    for (const reason of [401, 403, 'scope']) {
      const f = await panelFixture(), running = f.actual.triggerSummaryFrom(f.choose())
      await f.posted; f.frame({ name: 'summary_context', data: { runId: f.metadata().runId, summaryContext: f.metadata() } })
      if (reason === 'scope') f.flags.binding = { bindingVersion: 2, sessionGeneration: 1, selection: f.env.workspace.scopeSelection }
      else f.flags.rejectGet = Object.assign(new Error('Synthetic owned-GET refusal'), { response: { status: reason, data: { code: 'AGENT_AUTHZ_40301' } } })
      f.finish(); await running
      assert.equal(f.state.status.value, 'error'); assert.equal(f.state.summaryRequest.value, null); assert.equal(f.state.result.value, null)
      assert.equal(await f.actual.reloadSummaryRun(), null); assert.ok(f.cancelled > 0)
      assert.equal(f.calls.filter(call => call.url?.endsWith('/runs')).length, 0); assert.deepEqual(f.events, []); assert.deepEqual(f.effects, f.zero)
    }
  })
  it('cancels the actual context/reference/lifecycle callbacks for account/session/chat/Scope/provider/anchor/interior-ref/navigation changes and unmount', async () => {
    const changes = [f => { f.env.userStore.token = 'fixture-other-token'; f.storage.set('token', 'fixture-other-token'); f.env.userStore.revision++ },
      f => { f.env.userStore.currentUser.id = 8; f.env.userStore.revision++ }, f => { f.env.agentStore.sessionId = 'as_other' },
      f => { f.env.props.chat = { id: 11, type: 'GROUP' } }, f => { f.env.workspace.bindingVersion++ }, f => { f.env.workspace.sessionGeneration++ },
      f => { f.env.workspace.scopeSelection = { ...f.env.workspace.scopeSelection, targets: [] } }, f => { f.env.agentStore.activeProviderId = 43 },
      f => { f.env.props.messages[0].revision++ }, f => { f.env.props.messages[1].revision++ }, f => { f.env.props.messages[0].isRecalled = true },
      f => { f.env.navigationGeneration.value++ }, f => { f.env.route.fullPath = '/chat/11' }, f => { f.unmount[0]() }]
    for (const change of changes) {
      const f = await panelFixture(), running = f.actual.triggerSummaryFrom(f.choose())
      await f.posted; f.frame({ name: 'summary_context', data: { runId: f.metadata().runId, summaryContext: f.metadata() } })
      change(f); f.notify(); f.finish(); await running
      assert.equal(f.state.summaryRequest.value, null); assert.equal(f.state.result.value, null); assert.equal(f.state.summaryRun.value, null)
      assert.equal(await f.actual.reloadSummaryRun(), null); assert.ok(f.cancelled > 0); assert.deepEqual(f.effects, f.zero); assert.deepEqual(f.events, [])
      assert.ok(f.env.state.summaryRequest.value == null); assert.ok(f.source.includes("{ flush: 'sync' }"))
    }
  })
  it('remembers a newly loaded source only as an invalidation key and cancels its later edits without fetching messages or inventing source facts', async () => {
    const f = await panelFixture(), middle = f.env.props.messages.splice(1, 1)[0], running = f.actual.triggerSummaryFrom(f.choose())
    await f.posted; f.frame({ name: 'summary_context', data: { runId: f.metadata().runId, summaryContext: f.metadata() } })
    f.env.props.messages.push(middle); f.notify(); assert.equal(f.state.summaryObservedReferences.value[102].id, 102)
    middle.content = 'Synthetic newly loaded source edited'; f.notify(); f.finish(); await running
    assert.equal(f.state.summaryRequest.value, null); assert.equal(f.state.result.value, null); assert.ok(f.cancelled > 0)
    assert.equal(f.calls.filter(call => call.url?.endsWith('/runs')).length, 0); assert.deepEqual(f.effects, f.zero); assert.deepEqual(f.events, [])
  })
  it('drops late actual owned GET completion and never revives an old result when a different chat is opened and the original returns', async () => {
    const late = await panelFixture({ holdRunRead: 2 }), running = late.actual.triggerSummaryFrom(late.choose())
    await late.posted; late.frame({ name: 'summary_context', data: { runId: late.metadata().runId, summaryContext: late.metadata() } }); late.finish()
    await late.entered; late.storage.set('token', 'fixture-other-token'); late.release(); await running
    assert.equal(late.state.summaryRequest.value, null); assert.equal(late.state.result.value, null); assert.ok(late.cancelled > 0)
    assert.deepEqual(late.effects, late.zero)
    const f = await panelFixture(), completed = f.actual.triggerSummaryFrom(f.choose())
    await f.posted; f.frame({ name: 'summary_context', data: { runId: f.metadata().runId, summaryContext: f.metadata() } }); f.finish(); await completed
    assert.equal(f.state.status.value, 'ready')
    f.env.props.chat = { id: 11, type: 'GROUP' }; f.notify(); f.env.props.chat = { id: 10, type: 'GROUP' }; f.notify()
    assert.equal(f.state.result.value, null); assert.equal(f.state.summaryRequest.value, null); assert.equal(await f.actual.reloadSummaryRun(), null)
    assert.equal(f.calls.filter(call => call.method === 'POST').length, 1); assert.deepEqual(f.effects, f.zero)
  })
  // D UI SOURCE_ONLY / NOT RUN: execute the actual SFC callbacks, never a copied generation algorithm.
  it('waits for owned read-only completion before the selected-anchor model call and permits UNKNOWN only as the explicit selected Scope', async () => {
    const f = await panelFixture({ holdReadState: true, readUnknown: true })
    const running = f.actual.triggerSummaryFrom(f.choose())
    await f.readEntered
    assert.equal(f.state.status.value, 'loading'); assert.equal(f.state.busy.value, 'summary')
    assert.deepEqual(f.calls, []); assert.deepEqual(f.effects, f.zero)
    f.releaseRead(); await f.posted
    assert.equal(f.readEvents[0].result.mode, 'REFRESH'); assert.equal(f.readEvents[0].result.status, 'UNKNOWN')
    assert.equal(f.readEvents[0].result.state.unreadCount, null)
    f.frame({ name: 'summary_context', data: { runId: f.metadata().runId, summaryContext: f.metadata() } }); f.finish(); await running
    assert.equal(f.state.status.value, 'ready'); assert.equal(f.state.summaryRun.value.range.anchor.messageId, 101)
    assert.equal(f.readCalls.length, 2, 'generation and owned run display each await the read-only barrier')
    assert.equal(f.calls.filter(call => call.method === 'POST').length, 1); assert.deepEqual(f.effects, f.zero)
  })
  it('read-only hole-fill/403/409 failure cannot jump, generate, clear unread or manufacture a result', async () => {
    for (const failure of [Object.assign(new Error('Synthetic hole-fill failure'), { code: 'DELTA_SYNC_CACHE_UNAVAILABLE' }),
      Object.assign(new Error('Synthetic refused read'), { response: { status: 403 } }),
      Object.assign(new Error('Synthetic unknown read'), { response: { status: 409 } })]) {
      const f = await panelFixture({ readFailure: failure })
      await f.actual.triggerSummaryFrom(f.choose())
      assert.equal(f.state.status.value, 'error'); assert.equal(f.state.result.value, null); assert.equal(f.state.summaryRun.value, null)
      assert.deepEqual(f.calls, []); assert.deepEqual(f.events, []); assert.deepEqual(f.effects, f.zero)
      assert.equal(f.readCalls.length, 1)
    }
  })
  it('account/chat/Scope/selection/navigation changes while read-only completion is held cancel the old selected-anchor callback without a model call', async () => {
    const changes = [f => { f.env.userStore.revision++ }, f => { f.env.props.chat.id = 11 },
      f => { f.env.workspace.bindingVersion++ }, f => { f.env.workspace.scopeSelection.targets = [] },
      f => { f.env.navigationGeneration.value++ }, f => { f.env.props.messages[0].revision++ }]
    for (const change of changes) {
      const f = await panelFixture({ holdReadState: true }), running = f.actual.triggerSummaryFrom(f.choose())
      await f.readEntered; change(f); f.notify(); f.releaseRead(); await running
      assert.deepEqual(f.calls, []); assert.deepEqual(f.events, []); assert.deepEqual(f.effects, f.zero)
      assert.equal(f.state.result.value, null); assert.equal(f.state.summaryRun.value, null)
      assert.equal(f.state.summaryReadState.value, null)
    }
  })
  it('a later source-read barrier failure preserves the old USER/messages/unread and never starts another model or emits a source jump', async () => {
    const f = await panelFixture(), running = f.actual.triggerSummaryFrom(f.choose())
    await f.posted; f.frame({ name: 'summary_context', data: { runId: f.metadata().runId, summaryContext: f.metadata() } }); f.finish(); await running
    const rows = structuredClone(f.env.props.messages)
    f.flags.readFailure = Object.assign(new Error('Synthetic later read refusal'), { response: { status: 409 } })
    await f.actual.locateSummarySource(102)
    assert.deepEqual(f.env.props.messages, rows); assert.deepEqual(f.effects, f.zero); assert.deepEqual(f.events, [])
    assert.equal(f.calls.filter(call => call.method === 'POST').length, 1)
    assert.equal(f.state.status.value, 'error')
  })
  // D READ SOURCE_ONLY / NOT RUN: same ACTUAL helper/SFC/API fixture, original B2 assertions above/below stay intact.
  const modelPosts = f => f.calls.filter(call => call.method === 'POST' && call.sessionId)
  const consentPosts = f => f.calls.filter(call => call.url?.endsWith('/summary-scope'))
  it('READ waits for the original read-only barrier, one human Dialog consent and fixed server run before private stream/owned completion/source reads', async () => {
    const f = await panelFixture({ unread: true }); f.env.workspace.scopeConfirmed = false
    assert.equal(await f.actual.triggerUnreadSummary(), true)
    assert.equal(f.state.readScopeDialog.value, true); assert.equal(f.state.unreadSummary.value.phase, 'awaiting-consent')
    assert.equal(modelPosts(f).length, 0); assert.equal(consentPosts(f).length, 0)
    const running = f.actual.confirmUnreadSummaryScope(); await f.posted
    const command = consentPosts(f)[0], post = modelPosts(f)[0]
    assert.equal(consentPosts(f).length, 1); assert.equal(modelPosts(f).length, 1)
    assert.deepEqual(command.payload, { chatId: 10, expectedBindingVersion: 1, consent: 'CONFIRM_CURRENT_READ_SCOPE' })
    assert.equal(command.config.headers.Authorization, 'Bearer fixture-token'); assert.ok(command.config.signal instanceof AbortSignal)
    assert.deepEqual(post.payload, { operationType: 'CHAT_SUMMARY', summarySource: 'READ_WATERMARK', chatContext: { chatId: 10 },
      runId: 'run_panel_fixture_001', expectedBindingVersion: 1, providerId: 42,
      options: { visibility: 'PRIVATE_ONLY', collaborationEnabled: false, webSearchEnabled: false } })
    assert.equal(post.config.token, 'fixture-token'); assert.equal(post.payload.runId, f.state.unreadSummary.value.scopeReceipt.runId)
    assert.equal(f.env.workspace.scopeConfirmed, false, 'READ never spends or auto-sets the old B2 local confirmation')
    assert.doesNotMatch(JSON.stringify(post.payload), /LOCAL_BODY|input|anchor|sourceMessage|UID|reader|watermark|readCursor|selection|confirmed|retry|attachment|linkedKb/)
    const readBefore = f.state.summaryReadState.value
    f.frame({ name: 'summary_context', data: { runId: post.payload.runId, summaryContext: f.metadata() } }); f.delta('Synthetic READ working bytes')
    assert.equal(f.state.summaryRun.value, null); assert.equal(f.state.status.value, 'loading'); assert.equal(f.state.result.value, null)
    assert.equal(f.state.summaryReadState.value, readBefore, 'metadata must not update the real read UI')
    assert.equal(f.state.summaryWorking.value, 'Synthetic READ working bytes')
    assert.equal(f.calls.filter(call => call.url?.endsWith('/runs')).length, 0)
    f.finish(); await running
    assert.equal(f.state.status.value, 'ready'); assert.equal(f.state.unreadSummary.value.seal.runId, post.payload.runId)
    assert.equal(f.state.summaryReadState.value.state.unreadCount, '3')
    assert.deepEqual(f.state.summaryRun.value.sources.map(source => source.messageId), ['101', '102', '103'])
    assert.equal(f.calls.filter(call => call.url?.endsWith('/runs')).length, 3, 'complete owned list/artifact plus final post-hash/read hand-back')
    await f.actual.locateUnreadSummarySource('102')
    const event = f.events.find(event => event.name === 'locateSummarySource')?.data
    assert.ok(event); assert.equal(event.summarySource, 'READ_WATERMARK'); assert.equal(event.source.messageId, '102')
    assert.equal(event.acceptReadState(f.readEvents.at(-1).result), true); assert.equal(await event.verifySource(), true)
    assert.equal(consentPosts(f).length, 1); assert.equal(modelPosts(f).length, 1); assert.deepEqual(f.effects, f.zero)
  })
  it('READ cancel/UNKNOWN/empty/missing owned sid/model/current binding never starts a model or confirmation/write, and cancel cannot be re-consented', async () => {
    for (const reason of ['cancel', 'unknown', 'empty', 'sid', 'model', 'binding']) {
      const f = await panelFixture({ unread: true, readUnknown: reason === 'unknown', emptyUnread: reason === 'empty', providers: reason === 'model' ? [] : undefined })
      if (reason === 'sid') f.env.agentStore.sessionId = null
      if (reason === 'binding') f.flags.binding = { ...f.scopeReceipt().binding, bindingVersion: 2 }
      await f.actual.triggerUnreadSummary()
      if (reason === 'cancel') { f.actual.cancelUnreadSummary(); assert.equal(f.state.unreadSummary.value.phase, 'cancelled') }
      assert.equal(await f.actual.confirmUnreadSummaryScope(), null); assert.equal(await f.actual.reloadUnreadSummaryRun(), null)
      assert.equal(f.state.result.value, null); assert.equal(f.state.summaryRun.value, null)
      assert.equal(modelPosts(f).length, 0, reason); assert.equal(consentPosts(f).length, 0, reason); assert.deepEqual(f.effects, f.zero)
    }
  })
  it('READ cancels late consent and already-confirmed scope before any model, without claiming the agreed read scope was deleted', async () => {
    for (const afterScope of [false, true]) {
      const f = await panelFixture({ unread: true, holdConsent: !afterScope, holdReadOrdinal: afterScope ? 3 : undefined })
      await f.actual.triggerUnreadSummary(); const running = f.actual.confirmUnreadSummaryScope()
      await (afterScope ? f.heldReadEntered : f.consentEntered)
      if (afterScope) assert.ok(f.state.unreadSummary.value.scopeReceipt)
      f.actual.cancelUnreadSummary(); f.releaseConsent(); f.releaseRead(); await running
      assert.equal(f.state.unreadSummary.value.phase, 'cancelled'); assert.equal(f.state.result.value, null)
      assert.equal(modelPosts(f).length, 0); assert.equal(consentPosts(f).length, 1); assert.match(f.state.summaryError.value, /不会.*自动删除/)
      assert.equal(await f.actual.confirmUnreadSummaryScope(), null); assert.deepEqual(f.effects, f.zero)
    }
  })
  it('READ rejects malformed/foreign/time/UUID/version/fake-hash consent replies and has no getter grant or alternate model fallback', async () => {
    const mutations = [data => { data.extra = true }, data => { data.runId = 'bad' }, data => { data.scope.actorUserId = 8 },
      data => { data.scope.chatIds = [11] }, data => { data.scope.sessionId = 'as_foreign' }, data => { data.scope.grantId = 'fake-grant' },
      data => { data.scope.bindingVersion = 2 }, data => { data.scope.timeRange.fromInclusive = '2026-12-18T00:00:00Z' },
      data => { data.scope.scopeKey = 'b'.repeat(64) }, data => { data.scope.live = true }, data => { data.binding.bindingVersion = Number.MAX_SAFE_INTEGER + 1 }]
    for (const mutateConsent of mutations) {
      const f = await panelFixture({ unread: true, mutateConsent }); await f.actual.triggerUnreadSummary(); await f.actual.confirmUnreadSummaryScope()
      assert.equal(consentPosts(f).length, 1); assert.equal(modelPosts(f).length, 0); assert.equal(f.state.unreadSummary.value.phase, 'unavailable')
      assert.equal(f.state.result.value, null); assert.equal(await f.actual.reloadUnreadSummaryRun(), null); assert.deepEqual(f.effects, f.zero)
    }
  })
  it('READ rejects duplicate/partial metadata, receipts/artifacts, 403/409/unavailable/current binding/readCursor/ref hand-back without zeroing or ready', async () => {
    const reasons = ['metadata', 'duplicate', 'missing', 'receipt', 'partial-artifact', 'hash', 'final-hash', 'source-extra', 'refs', 'cursor', 'unavailable', 403, 409, 'binding']
    for (const reason of reasons) {
      const f = await panelFixture({ unread: true, mutateRun: (run, read) => {
        if (reason === 'receipt') run.toolCalls.push(structuredClone(run.toolCalls[0]))
        if (reason === 'partial-artifact') run.artifacts[0].sourceIds.pop()
        if (reason === 'hash' || reason === 'final-hash' && read === 3) run.artifacts[0].sha256 = 'b'.repeat(64)
        if (reason === 'source-extra') run.sources[1].reader = 'fake'
        if (reason === 'refs') run.summaryContext.references[1].revision++
        if (reason === 'cursor') run.summaryContext.readCursor.readThrough.messageId = 99
        if (reason === 'unavailable') { run.scopeState = 'unavailable'; run.scope = null }
      } }); await f.actual.triggerUnreadSummary(); const running = f.actual.confirmUnreadSummaryScope(); await f.posted
      const frame = { name: 'summary_context', data: { runId: f.metadata().runId, summaryContext: f.metadata() } }
      if (reason === 'metadata') frame.data.summaryContext.readCursor.reader.type = 'AGENT'
      if (reason !== 'missing') f.frame(frame); if (reason === 'duplicate') f.frame(frame)
      if ([403, 409].includes(reason)) f.flags.rejectGet = Object.assign(new Error('Synthetic owned refusal'), { response: { status: reason } })
      if (reason === 'binding') f.flags.binding = { ...f.scopeReceipt().binding, bindingVersion: 2 }
      f.finish(); await running
      assert.equal(f.state.result.value, null, String(reason)); assert.equal(f.state.summaryRun.value, null, String(reason))
      assert.notEqual(f.state.status.value, 'ready', String(reason)); assert.equal(await f.actual.reloadUnreadSummaryRun(), null)
      assert.equal(modelPosts(f).length, 1); assert.equal(consentPosts(f).length, 1); assert.deepEqual(f.events, []); assert.deepEqual(f.effects, f.zero)
    }
  })
  it('READ only recovers a previously sealed same run by explicit current owned GETs; an interrupted SSE cannot use historical done as a seal', async () => {
    const interrupted = await panelFixture({ unread: true }); await interrupted.actual.triggerUnreadSummary()
    const cut = interrupted.actual.confirmUnreadSummaryScope(); await interrupted.posted
    interrupted.frame({ name: 'summary_context', data: { runId: interrupted.metadata().runId, summaryContext: interrupted.metadata() } })
    interrupted.interrupt(); await cut
    assert.equal(await interrupted.actual.reloadUnreadSummaryRun(), null); assert.equal(interrupted.calls.filter(call => call.url?.endsWith('/runs')).length, 0)
    const f = await panelFixture({ unread: true }); await f.actual.triggerUnreadSummary(); const running = f.actual.confirmUnreadSummaryScope(); await f.posted
    f.frame({ name: 'summary_context', data: { runId: f.metadata().runId, summaryContext: f.metadata() } })
    f.flags.rejectGet = Object.assign(new Error('Synthetic later transport failure'), { code: 'NETWORK' }); f.finish(); await running
    assert.equal(f.state.unreadSummary.value.phase, 'error'); assert.ok(f.state.unreadSummary.value.seal); assert.equal(f.state.result.value, null)
    delete f.flags.rejectGet
    assert.ok(await f.actual.reloadUnreadSummaryRun()); assert.equal(f.state.status.value, 'ready')
    assert.equal(consentPosts(f).length, 1); assert.equal(modelPosts(f).length, 1); assert.deepEqual(f.effects, f.zero)
  })
  it('READ unloads no invented data, captures newly loaded refs only as invalidation keys and drops late account/chat/Scope/ref/source read changes', async () => {
    const unloaded = await panelFixture({ unread: true }), row = unloaded.env.props.messages.splice(1, 1)[0]
    await unloaded.actual.triggerUnreadSummary(); const running = unloaded.actual.confirmUnreadSummaryScope(); await unloaded.posted
    unloaded.frame({ name: 'summary_context', data: { runId: unloaded.metadata().runId, summaryContext: unloaded.metadata() } }); unloaded.finish(); await running
    assert.equal(unloaded.env.props.messages.length, 2); assert.equal(unloaded.state.summaryRun.value.sources.length, 3)
    unloaded.env.props.messages.push(row); unloaded.notify(); row.content = 'Synthetic changed newly loaded ref'; unloaded.notify()
    assert.equal(unloaded.state.result.value, null); assert.equal(await unloaded.actual.reloadUnreadSummaryRun(), null)
    const changes = [f => { f.env.userStore.revision++; f.storage.set('token', 'other-fixture-token') },
      f => { f.env.props.chat.id = 11 }, f => { f.env.workspace.bindingVersion++ }, f => { f.env.agentStore.activeProviderId = 43 },
      f => { f.env.props.messages[1].revision++ }, f => { f.env.props.ownedReadState = { ...f.readEvents.at(-1).result, status: 'UNKNOWN' } }]
    for (const change of changes) {
      const f = await panelFixture({ unread: true, holdRunRead: 2 }); await f.actual.triggerUnreadSummary()
      const generating = f.actual.confirmUnreadSummaryScope(); await f.posted
      f.frame({ name: 'summary_context', data: { runId: f.metadata().runId, summaryContext: f.metadata() } }); f.finish(); await f.entered
      change(f); f.notify(); f.release(); await generating
      assert.equal(f.state.result.value, null); assert.equal(await f.actual.reloadUnreadSummaryRun(), null)
      assert.equal(modelPosts(f).length, 1); assert.deepEqual(f.events, []); assert.deepEqual(f.effects, f.zero)
    }
  })

  it('keeps the existing USER/C2/unanchored paths and actual parent source jump, without a summary writer or fake retry entry', async () => {
    const f = await panelFixture(), middle = await readFile(new URL('../layout/MiddlePanel.vue', import.meta.url), 'utf8')
    const b2 = f.source.slice(f.source.indexOf('const currentSummaryContext ='), f.source.indexOf('const trigger = async'))
    assert.doesNotMatch(b2, /sourceMessageId|replyToMessageId|suggestReply|replySuggest|confirmMessageDraft|replyPublish|messagePublished|agentMessagePublished|markRead|markAsRead|sendMessage|addMessage|setInterval|setTimeout|bindMessageAuthor|putScope/)
    assert.doesNotMatch(f.source, /function (?:buildAnchoredSummaryContext|parseAnchoredSummaryRun)\(/)
    assert.doesNotMatch(f.source, /triggerSummaryFrom\(\{ sourceMessageId/)
    assert.match(f.source, /canCopyResult\.value && summaryAnchorId\.value == null/)
    assert.match(f.source, /@click="confirmAgentDraft"/); assert.match(f.source, /prefillInput', agentDraft\.content/)
    assert.match(f.source, /agentAPI\.summarize\(guard\.chatId, SUMMARY_REQUEST/); assert.match(f.source, /agentAPI\.todoExtract\(guard\.chatId, TODO_EXTRACT_REQUEST/)
    assert.match(f.source, /agentAPI\.replySuggest\(guard\.chatId, replyPayload/); assert.match(f.source, /agentAPI\.replyPublish/)
    assert.match(middle, /scrollToMessage\(source\.messageId, \{ isCurrent: current \}\)/); assert.match(middle, /messageLocation\.value = readBound \? \{ chatId, id: source\.messageId, summarySource: 'READ_WATERMARK', readSource \}\s*: \{ chatId, id: source\.messageId \}/)
    assert.match(f.source, /summaryRun\.range\.through\.revision/); assert.match(f.source, /summaryRun\.sources/); assert.match(f.source, /\{\{ result\.summary \}\}/)
    assert.equal(await f.actual.triggerSummaryFrom({ sourceMessageId: 101 }), undefined); assert.deepEqual(f.calls, [])
    assert.deepEqual(f.effects, f.zero)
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
    assert.equal(chatAiSfc.includes('replyPublish'), true)
    assert.equal(chatAiSfc.includes('messagePublished'), true)
    assert.equal(chatAiSfc.includes('_settingsSession'), false)
    assert.equal(chatAiSfc.includes('_settingsOwner'), false)
    assert.equal(chatAiSfc.includes('result.messageCount'), false)
    assert.equal(chatAiSfc.includes('result.participants'), false)
    assert.equal(chatAiSfc.includes('result.summary'), true)
    assert.equal(chatAiSfc.includes('result.todos'), true)
    assert.equal(chatAiSfc.includes('result.suggestions'), true)
    assert.equal(middleSfc.includes('action-btn-label'), true)
    assert.equal(middleSfc.includes('chat.ai.replySuggest'), true)
    assert.equal(chatAiSfc.includes('isValidUserReplyPublishResponse(data, state, guard.owner)'), true)
    const resendHandler = middleSfc.match(/const handleResend = \(msg\) => \{([\s\S]*?)\n\}/)?.[1] || ''
    assert.match(resendHandler, /!isMessageSelf\(msg, userStore.currentUser\?\.id\)/)
    assert.match(resendHandler, /const author = resolveMessageAuthor\(msg\)/)
    assert.match(resendHandler, /updateMessageByClientMsgId\(chatId, msg\.clientMsgId, \{ author,/)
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

  it('keeps one USER publish payload across a duplicate click and a retry', () => {
    const first = beginReplyPublishAttempt(null, {
      chatId: 7,
      replyToMessageId: 42,
      draft: '收到，我下午确认。',
      clientMsgId: 'reply-client-1'
    })
    assert.equal(first.accepted, true)
    assert.deepEqual(buildReplyPublishPayload(first.state), {
      draft: '收到，我下午确认。',
      clientMsgId: 'reply-client-1',
      replyToMessageId: 42
    })
    const duplicate = beginReplyPublishAttempt(first.state, { ...first.state })
    assert.equal(duplicate.accepted, false)
    const failed = { ...first.state, status: 'failed', errorKey: 'chat.ai.errorFailed' }
    const retry = beginReplyPublishAttempt(failed, { ...failed })
    assert.equal(retry.accepted, true)
    assert.equal(retry.state.clientMsgId, 'reply-client-1')
    assert.deepEqual(buildReplyPublishPayload(retry.state), buildReplyPublishPayload(first.state))
    assert.equal(sameReplyPublishPayload(retry.state, first.state), true)
  })

  it('accepts the real USER reply-publish envelope and legacy author fallback without trusting source', () => {
    const attempt = { chatId: 7, clientMsgId: 'reply-client-1', replyToMessageId: 42 }
    const data = {
      messageId: 101,
      chatId: 7,
      clientMsgId: 'reply-client-1',
      message: {
        id: 101,
        chatId: 7,
        clientMsgId: 'reply-client-1',
        replyToMessageId: 42,
        senderId: 9,
        author: { type: 'USER', id: '9' }
      }
    }
    assert.equal(isValidUserReplyPublishResponse(data, attempt, '9'), true)
    assert.equal(isValidUserReplyPublishResponse({
      ...data,
      message: { ...data.message, chatId: '7', replyToMessageId: '42', author: null }
    }, attempt, 9), true)
    assert.equal(isValidUserReplyPublishResponse({
      ...data,
      message: { ...data.message, author: undefined, source: 'AGENT_REPLY_SUGGEST' }
    }, attempt, 9), true)
  })

  it('rejects missing or mismatched envelope/nested chat, request, reply and USER identity', () => {
    const attempt = { chatId: 7, clientMsgId: 'reply-client-1', replyToMessageId: 42 }
    const data = {
      messageId: 101,
      chatId: 7,
      clientMsgId: 'reply-client-1',
      message: {
        id: 101,
        chatId: 7,
        clientMsgId: 'reply-client-1',
        replyToMessageId: 42,
        senderId: 9,
        author: { type: 'USER', id: '9' }
      }
    }
    for (const [field, value] of [
      ['messageId', 102], ['messageId', undefined],
      ['chatId', 8], ['chatId', undefined],
      ['clientMsgId', 'other-request'], ['clientMsgId', undefined],
      ['message', null], ['message', []]
    ]) {
      assert.equal(isValidUserReplyPublishResponse({ ...data, [field]: value }, attempt, 9), false,
        `must reject invalid envelope ${field}`)
    }
    for (const [field, value] of [
      ['id', undefined], ['id', 'temp-1'],
      ['chatId', 8], ['chatId', undefined],
      ['clientMsgId', 'other-request'], ['clientMsgId', undefined],
      ['replyToMessageId', 43], ['replyToMessageId', null], ['replyToMessageId', undefined],
      ['senderId', 10],
      ['author', { type: 'USER', id: '10' }],
      ['author', { type: 'AGENT', id: '9' }],
      ['author', 'USER:9'], ['author', false]
    ]) {
      assert.equal(isValidUserReplyPublishResponse({
        ...data, message: { ...data.message, [field]: value }
      }, attempt, 9), false, `must reject invalid MessageDTO ${field}`)
    }
    assert.equal(isValidUserReplyPublishResponse(null, attempt, 9), false)
    assert.equal(isValidUserReplyPublishResponse(data, { ...attempt, replyToMessageId: null }, 9), false)
    assert.equal(isValidUserReplyPublishResponse(data, attempt, null), false)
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
