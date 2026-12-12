import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { describe, it } from 'node:test'
import {
  MAX_WORKBENCH_DRAFT_CHARS,
  SUMMARY_REQUEST,
  TODO_EXTRACT_REQUEST,
  buildWorkbenchHandoff,
  copyToClipboard,
  executeWorkbenchHandoff,
  filterAuthorizedScopeTargets,
  isLivePendingAgentReply,
  mapChatAiErrorKey,
  parseSummaryResult,
  parseTodoExtractResult,
  resolveHandoffTargets,
  shouldCancelHandoffOnNavigation,
  splitMessageCodeBlocks
} from './chatAi.mjs'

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
    for (const key of ['copyText', 'copyCode', 'copied', 'copyFailed', 'refreshingMessages']) {
      assert.equal(typeof zh.chat[key], 'string')
      assert.equal(typeof en.chat[key], 'string')
    }
  })

  it('verifies no auto confirmScope/saveScope/sendMessage inside ChatAiActions, MiddlePanel, or handoff wiring', async () => {
    const chatAiSfc = await readFile(new URL('./ChatAiActions.vue', import.meta.url), 'utf8')
    const agentChatSfc = await readFile(new URL('../agent/AgentChatView.vue', import.meta.url), 'utf8')
    const mainSfc = await readFile(new URL('../../views/Main.vue', import.meta.url), 'utf8')

    assert.equal(chatAiSfc.includes('confirmScope'), false)
    assert.equal(chatAiSfc.includes('saveScope'), false)
    assert.equal(chatAiSfc.includes('sendMessage'), false)
    assert.equal(chatAiSfc.includes('chat-ai-meta'), false)
    assert.equal(chatAiSfc.includes('result.messageCount'), false)
    assert.equal(chatAiSfc.includes('result.participants'), false)
    assert.equal(chatAiSfc.includes('result.summary'), true)
    assert.equal(chatAiSfc.includes('result.todos'), true)
    assert.equal(agentChatSfc.includes('defineExpose({ prepareHandoff })'), true)
    assert.equal(agentChatSfc.includes('captureSession().revision'), true)
    assert.equal(agentChatSfc.includes('isLivePendingAgentReply'), true)
    assert.equal(agentChatSfc.includes('nx-chat-reference'), true)
    assert.equal(mainSfc.includes('prepareAgentHandoff'), true)
    assert.equal(mainSfc.includes('shouldCancelHandoffOnNavigation'), true)
    assert.equal(mainSfc.includes('handoffDestination'), true)
    assert.equal(mainSfc.includes('confirmScope'), false)
    assert.equal(mainSfc.includes('saveScope'), false)
  })
})
