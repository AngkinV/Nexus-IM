import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import {
  ACTIVITY_BAR_COUNT,
  HEATMAP_CAPACITY_FUSED,
  HEATMAP_CAPACITY_RUN,
  HEATMAP_COLUMNS,
  HEATMAP_ROWS_FUSED,
  HEATMAP_ROWS_RUN,
  buildProcessActivityBars,
  buildSparklinePath,
  collectWorkbenchTelemetry
} from './workbenchTelemetry.js'

const source = readFileSync(new URL('./workbenchTelemetry.js', import.meta.url), 'utf8')

test('heatmap capacities support 64-cell fused (16x4) and 32-cell run view (16x2) with zero randomness or wall timers', () => {
  assert.equal(HEATMAP_COLUMNS, 16)
  assert.equal(HEATMAP_ROWS_FUSED, 4)
  assert.equal(HEATMAP_ROWS_RUN, 2)
  assert.equal(HEATMAP_CAPACITY_FUSED, 64)
  assert.equal(HEATMAP_CAPACITY_RUN, 32)
  assert.equal(ACTIVITY_BAR_COUNT, 10)
  assert.doesNotMatch(source, /Math\.random|setInterval|setTimeout|requestAnimationFrame|performance\.now\(\)/)
})

test('strictly scopes telemetry to current owner and current session without fabricating runs from legacy snapshots', () => {
  const result = collectWorkbenchTelemetry({
    activeSessionId: 's1',
    activeOwner: 7,
    activeMessages: [
      { id: 'legacy-1', role: 'assistant', content: 'Old answer without trace or runId' },
      { id: 'other-sess', role: 'assistant', sessionId: 's2', runId: 'r-other', trace: [{ kind: 'model', ms: 100, status: 'done' }] },
      { id: 'other-user', role: 'assistant', sessionId: 's1', actorUserId: 99, runId: 'r-user', trace: [{ kind: 'model', ms: 200, status: 'done' }] }
    ]
  })
  assert.equal(result.runCount, 0)
  assert.equal(result.legacySnapshotCount, 1)
  assert.equal(result.hasSamples, false)
  assert.equal(result.cells.length, 64)
  assert.equal(result.runHeatmap.cells.length, 32)
  assert.equal(result.hasProcessSamples, false)
  assert.ok(result.activityBars.every(bar => bar.tone === 'idle' && bar.heightPct === 22))
})

test('multi-iteration and multi-agent calls with iteration 1 stay distinct and tool calls track by callId', () => {
  const result = collectWorkbenchTelemetry({
    activeSessionId: 's1',
    activeOwner: 7,
    heatmapCapacity: HEATMAP_CAPACITY_RUN,
    activeMessages: [
      {
        id: 'm1',
        runId: 'r1',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        startedAt: '2026-12-19T10:00:00Z',
        trace: [
          { name: 'meta', data: { runId: 'r1', attemptId: 'a1', sequence: 1, model: 'meta-fallback-model' } },
          { name: 'stage', data: { runId: 'r1', attemptId: 'a1', sequence: 2, phase: 'model', nodeId: 'n-p1', agentId: 'planner', iteration: 1, status: 'start' } },
          { name: 'stage', data: { runId: 'r1', attemptId: 'a1', sequence: 3, phase: 'model', nodeId: 'n-p1', agentId: 'planner', iteration: 1, status: 'done', ms: 120, model: 'model-planner' } },
          { name: 'stage', data: { runId: 'r1', attemptId: 'a1', sequence: 4, phase: 'model', nodeId: 'n-r1', agentId: 'researcher', iteration: 1, status: 'done', ms: 240 } },
          { name: 'tool_call', data: { runId: 'r1', attemptId: 'a1', sequence: 5, callId: 'c-1', toolName: 'search', agentId: 'researcher', status: 'running' } },
          { name: 'tool_result', data: { runId: 'r1', attemptId: 'a1', sequence: 6, callId: 'c-1', toolName: 'search', agentId: 'researcher', status: 'SUCCESS', latencyMs: 55 } },
          { name: 'stage', data: { runId: 'r1', attemptId: 'a1', sequence: 7, phase: 'model', nodeId: 'n-p2', agentId: 'planner', iteration: 2, status: 'done', ms: 360, model: 'model-planner' } },
          { name: 'done', data: { runId: 'r1', attemptId: 'a1', sequence: 8, finishReason: 'stop', at: 900 } }
        ],
        usage: { inputTokens: 800, outputTokens: 200, totalTokens: 1000, usageReported: true, usageComplete: true, usageScope: 'run' }
      }
    ]
  })

  assert.equal(result.capacity, 32)
  assert.equal(result.cells.length, 32)
  assert.equal(result.sampleCount, 3)
  assert.equal(result.minMs, 120)
  assert.equal(result.maxMs, 360)
  assert.equal(result.latestMs, 360)
  const steps = result.selectedRun.steps
  assert.equal(steps.filter(step => step.kind === 'model').length, 3)
  // Missing node.model falls back to attempt.meta.model, never latest global config.
  const researcherStep = steps.find(step => step.agentId === 'researcher' && step.kind === 'model')
  assert.equal(researcherStep.model, 'meta-fallback-model')
  assert.equal(researcherStep.ms, 240)
  const toolStep = steps.find(step => step.kind === 'tool' && step.callId === 'c-1')
  assert.equal(toolStep.ms, 55)
  assert.equal(result.selectedRun.latestModelMs, 360)
  // Model latency never drives process activity bars.
  assert.equal(result.hasProcessSamples, false)
  assert.ok(result.activityBars.every(bar => bar.tone === 'idle'))
})

test('deduplicates by (runId, attemptId, sequence), handles late out-of-order sequences, and ignores per-connection SSE id', () => {
  const result = collectWorkbenchTelemetry({
    activeSessionId: 's1',
    activeOwner: 7,
    activeMessages: [
      {
        id: 'm-late',
        runId: 'r-seq',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        trace: [
          { id: '1', name: 'stage', data: { runId: 'r-seq', attemptId: 'a1', sequence: 3, phase: 'model', nodeId: 'm-1', agentId: 'assistant', iteration: 1, status: 'done', ms: 410, model: 'm-real' } },
          { id: '2', name: 'stage', data: { runId: 'r-seq', attemptId: 'a1', sequence: 2, phase: 'model', nodeId: 'm-1', agentId: 'assistant', iteration: 1, status: 'start' } },
          // Replayed sequence 3 with a brand-new SSE connection id must not duplicate samples.
          { id: '1', name: 'stage', data: { runId: 'r-seq', attemptId: 'a1', sequence: 3, phase: 'model', nodeId: 'm-1', agentId: 'assistant', iteration: 1, status: 'done', ms: 410, model: 'm-real' } },
          // New attempt a2 restarts sequence at 1 with the same SSE id '1' and must be kept.
          { id: '1', name: 'meta', data: { runId: 'r-seq', attemptId: 'a2', sequence: 1, resumed: true, model: 'm-a2' } },
          { id: '2', name: 'stage', data: { runId: 'r-seq', attemptId: 'a2', sequence: 2, phase: 'model', nodeId: 'm-2', agentId: 'assistant', iteration: 1, status: 'done', ms: 530 } },
          { id: '3', name: 'done', data: { runId: 'r-seq', attemptId: 'a2', sequence: 3, finishReason: 'stop', at: 700 } }
        ]
      }
    ]
  })
  assert.equal(result.runCount, 1)
  assert.equal(result.sampleCount, 2)
  assert.equal(result.selectedRun.attemptId, 'a2')
  assert.equal(result.selectedRun.model, 'm-a2')
  assert.equal(result.selectedRun.latestModelMs, 530)
  // Latest attempt steps only (a2).
  assert.equal(result.selectedRun.steps.length, 1)
  assert.equal(result.selectedRun.steps[0].nodeId, 'm-2')
})

test('excludes reused/producerAttemptId nodes, handover delivery attempts, and scopeState=unavailable cached runs', () => {
  const result = collectWorkbenchTelemetry({
    activeSessionId: 's1',
    activeOwner: 7,
    activeMessages: [
      {
        id: 'm-revoked',
        runId: 'r-revoked',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        scopeState: 'unavailable',
        trace: [{ name: 'stage', data: { runId: 'r-revoked', attemptId: 'a1', sequence: 1, phase: 'model', nodeId: 'm-sec', status: 'done', ms: 99, model: 'secret-model' } }],
        usage: { inputTokens: 999, usageReported: true }
      },
      {
        id: 'm-handover',
        runId: 'r-handover',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        trace: [
          { name: 'meta', data: { runId: 'r-handover', attemptId: 'handover-run', deliveryMode: 'handover', sequence: 1, model: 'handover-model' } },
          { name: 'stage', data: { runId: 'r-handover', attemptId: 'handover-run', sequence: 2, phase: 'model', nodeId: 'm-ho', status: 'done', ms: 88, model: 'handover-model' } }
        ]
      },
      {
        id: 'm-reused',
        runId: 'r-reused',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        trace: [
          { name: 'meta', data: { runId: 'r-reused', attemptId: 'a2', sequence: 1, model: 'real-model' } },
          { name: 'stage', data: { runId: 'r-reused', attemptId: 'a2', sequence: 2, phase: 'model', nodeId: 'm-old', status: 'done', ms: 111, reused: true, producerAttemptId: 'a1' } },
          { name: 'stage', data: { runId: 'r-reused', attemptId: 'a2', sequence: 3, phase: 'model', nodeId: 'm-new', status: 'done', ms: 222 } },
          { name: 'done', data: { runId: 'r-reused', attemptId: 'a2', sequence: 4, finishReason: 'stop', at: 500 } }
        ]
      }
    ]
  })
  assert.equal(result.runCount, 1)
  assert.equal(result.runs[0].runId, 'r-reused')
  assert.equal(result.sampleCount, 1)
  assert.equal(result.latestMs, 222)
  assert.equal(result.selectedRun.latestModelMs, 222)
  const reusedStep = result.selectedRun.steps.find(step => step.nodeId === 'm-old')
  assert.equal(reusedStep.reused, true)
  assert.equal(reusedStep.ms, null)
})

test('canonical usage distinguishes explicit reported zero, partial usageComplete=false, legacy zero without flags, and missing model', () => {
  const result = collectWorkbenchTelemetry({
    activeSessionId: 's1',
    activeOwner: 7,
    activeMessages: [
      {
        id: 'm-zero-real',
        runId: 'r1',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        trace: [
          { name: 'usage', data: { runId: 'r1', attemptId: 'a1', sequence: 1, inputTokens: 0, outputTokens: 0, totalTokens: 0, usageReported: true, usageComplete: true, usageScope: 'run' } },
          { name: 'done', data: { runId: 'r1', attemptId: 'a1', sequence: 2, finishReason: 'stop' } }
        ]
      },
      {
        id: 'm-partial',
        runId: 'r2',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        trace: [
          { name: 'usage', data: { runId: 'r2', attemptId: 'a1', sequence: 1, inputTokens: 450, usageReported: true, usageComplete: false, usageScope: 'run' } },
          { name: 'done', data: { runId: 'r2', attemptId: 'a1', sequence: 2, finishReason: 'stop' } }
        ]
      },
      {
        id: 'm-legacy-zero',
        runId: 'r3',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        elapsedMs: 9999,
        usage: { inputTokens: 0, outputTokens: 0, totalTokens: 0 },
        trace: [{ name: 'done', data: { runId: 'r3', attemptId: 'a1', sequence: 1, finishReason: 'stop', at: 8888 } }]
      }
    ]
  })
  const r1 = result.runs.find(r => r.runId === 'r1')
  const r2 = result.runs.find(r => r.runId === 'r2')
  const r3 = result.runs.find(r => r.runId === 'r3')

  assert.equal(r1.usage.inputTokens, 0)
  assert.equal(r1.usage.partial, false)
  assert.equal(r1.model, '')
  assert.equal(r2.usage.inputTokens, 450)
  assert.equal(r2.usage.partial, true)
  assert.equal(r3.usage.inputTokens, null)
  // Run elapsedMs / done.at never leak into model ms.
  assert.equal(r3.latestModelMs, null)
  assert.equal(result.hasSamples, false)
})

test('failed, timeout, limited, cancelled, and interrupted verdicts never masquerade as done; read-only history selection keeps live run intact', () => {
  const messages = [
    {
      id: 'm-timeout',
      runId: 'r-timeout',
      sessionId: 's1',
      role: 'assistant',
      status: 'done',
      finishReason: 'timeout',
      trace: [
        { name: 'stage', data: { runId: 'r-timeout', attemptId: 'a1', sequence: 1, phase: 'model', nodeId: 'm1', status: 'done', ms: 300, model: 'm-1' } },
        { name: 'done', data: { runId: 'r-timeout', attemptId: 'a1', sequence: 2, finishReason: 'timeout' } }
      ]
    },
    {
      id: 'm-limited',
      runId: 'r-limited',
      sessionId: 's1',
      role: 'assistant',
      status: 'done',
      finishReason: 'max_output_tokens',
      trace: [{ name: 'done', data: { runId: 'r-limited', attemptId: 'a1', sequence: 1, finishReason: 'max_output_tokens' } }]
    },
    {
      id: 'm-cancel',
      runId: 'r-cancel',
      sessionId: 's1',
      role: 'assistant',
      status: 'cancelled',
      finishReason: 'canceled',
      trace: [{ name: 'done', data: { runId: 'r-cancel', attemptId: 'a1', sequence: 1, finishReason: 'canceled' } }]
    },
    {
      id: 'm-live',
      runId: 'r-live',
      sessionId: 's1',
      role: 'assistant',
      status: 'streaming',
      trace: [{ name: 'stage', data: { runId: 'r-live', attemptId: 'a1', sequence: 1, phase: 'model', nodeId: 'm-live', status: 'start', model: 'm-live' } }]
    }
  ]

  const inspected = collectWorkbenchTelemetry({
    activeSessionId: 's1',
    activeOwner: 7,
    streaming: true,
    activeMessages: messages,
    selectedRunKey: 'run:r-timeout'
  })

  assert.equal(inspected.runs.find(r => r.runId === 'r-timeout').status, 'interrupted')
  assert.equal(inspected.runs.find(r => r.runId === 'r-limited').status, 'limited')
  assert.equal(inspected.runs.find(r => r.runId === 'r-cancel').status, 'cancelled')
  assert.equal(inspected.liveRun.runId, 'r-live')
  assert.equal(inspected.liveRun.status, 'running')
  assert.equal(inspected.selectedRun.runId, 'r-timeout')
  assert.equal(inspected.isInspectingHistory, true)
  // Running model call without terminal ms must not pollute samples.
  assert.equal(inspected.sampleCount, 1)
  assert.equal(buildSparklinePath([10]), '')
  assert.equal(buildProcessActivityBars(null).hasProcessSamples, false)
  assert.equal(buildProcessActivityBars([12, 48, 96]).hasProcessSamples, true)
})

test('usage binds strictly to selected attempt: a1 complete + a2 no-usage never borrows a1 or stale msg.usage; a2 partial and explicit 0 remain accurate', () => {
  const result = collectWorkbenchTelemetry({
    activeSessionId: 's1',
    activeOwner: 7,
    streaming: true,
    activeMessages: [
      {
        id: 'm-a2-pending',
        runId: 'r-pending-usage',
        sessionId: 's1',
        role: 'assistant',
        status: 'streaming',
        // Simulates stores/agent.js leaving a1 usage on msg.usage when a2 resumes.
        usage: { inputTokens: 800, outputTokens: 200, totalTokens: 1000, usageReported: true, usageComplete: true, usageScope: 'run' },
        trace: [
          { name: 'meta', data: { runId: 'r-pending-usage', attemptId: 'a1', sequence: 1, model: 'm-a1' } },
          { name: 'stage', data: { runId: 'r-pending-usage', attemptId: 'a1', sequence: 2, phase: 'model', nodeId: 'n1', status: 'done', ms: 200, model: 'm-a1' } },
          { name: 'usage', data: { runId: 'r-pending-usage', attemptId: 'a1', sequence: 3, inputTokens: 800, outputTokens: 200, totalTokens: 1000, usageReported: true, usageComplete: true, usageScope: 'run' } },
          { name: 'meta', data: { runId: 'r-pending-usage', attemptId: 'a2', sequence: 1, resumed: true, model: 'm-a2' } },
          { name: 'stage', data: { runId: 'r-pending-usage', attemptId: 'a2', sequence: 2, phase: 'model', nodeId: 'n2', status: 'start', model: 'm-a2' } }
        ]
      },
      {
        id: 'm-a2-partial',
        runId: 'r-a2-partial',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        usage: { inputTokens: 800, usageReported: true, usageComplete: true, usageScope: 'run' },
        trace: [
          { name: 'meta', data: { runId: 'r-a2-partial', attemptId: 'a1', sequence: 1 } },
          { name: 'usage', data: { runId: 'r-a2-partial', attemptId: 'a1', sequence: 2, inputTokens: 800, usageReported: true, usageComplete: true, usageScope: 'run' } },
          { name: 'meta', data: { runId: 'r-a2-partial', attemptId: 'a2', sequence: 1, resumed: true } },
          { name: 'usage', data: { runId: 'r-a2-partial', attemptId: 'a2', sequence: 2, inputTokens: 1250, usageReported: true, usageComplete: false, usageScope: 'run' } },
          { name: 'done', data: { runId: 'r-a2-partial', attemptId: 'a2', sequence: 3, finishReason: 'stop' } }
        ]
      },
      {
        id: 'm-a2-zero',
        runId: 'r-a2-zero',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        usage: { inputTokens: 800, usageReported: true, usageComplete: true, usageScope: 'run' },
        trace: [
          { name: 'meta', data: { runId: 'r-a2-zero', attemptId: 'a1', sequence: 1 } },
          { name: 'usage', data: { runId: 'r-a2-zero', attemptId: 'a1', sequence: 2, inputTokens: 800, usageReported: true, usageComplete: true, usageScope: 'run' } },
          { name: 'meta', data: { runId: 'r-a2-zero', attemptId: 'a2', sequence: 1, resumed: true } },
          { name: 'usage', data: { runId: 'r-a2-zero', attemptId: 'a2', sequence: 2, inputTokens: 0, outputTokens: 0, totalTokens: 0, usageReported: true, usageComplete: true, usageScope: 'run' } },
          { name: 'done', data: { runId: 'r-a2-zero', attemptId: 'a2', sequence: 3, finishReason: 'stop' } }
        ]
      }
    ]
  })

  const pendingRun = result.runs.find(r => r.runId === 'r-pending-usage')
  assert.equal(pendingRun.usage.inputTokens, null)
  assert.equal(pendingRun.usage.state, 'prior_receipt_only')
  assert.equal(pendingRun.usage.stalePriorReceipt, true)
  assert.equal(pendingRun.usage.priorReceipt.attemptId, 'a1')
  assert.equal(pendingRun.usage.priorReceipt.inputTokens, 800)
  assert.equal(pendingRun.usage.priorReceipt.usageComplete, false)
  assert.deepEqual(result.inputTokenSeries, [1250, 0])

  const partialRun = result.runs.find(r => r.runId === 'r-a2-partial')
  assert.equal(partialRun.usage.attemptId, 'a2')
  assert.equal(partialRun.usage.inputTokens, 1250)
  assert.equal(partialRun.usage.partial, true)
  assert.equal(partialRun.usage.state, 'partial')

  const zeroRun = result.runs.find(r => r.runId === 'r-a2-zero')
  assert.equal(zeroRun.usage.attemptId, 'a2')
  assert.equal(zeroRun.usage.inputTokens, 0)
  assert.equal(zeroRun.usage.partial, false)
  assert.equal(zeroRun.usage.state, 'reported')
})

test('multi-iteration running model call never pairs its model name with an earlier completed call latency', () => {
  const result = collectWorkbenchTelemetry({
    activeSessionId: 's1',
    activeOwner: 7,
    streaming: true,
    activeMessages: [
      {
        id: 'm-multi-iter',
        runId: 'r-iter',
        sessionId: 's1',
        role: 'assistant',
        status: 'streaming',
        trace: [
          { name: 'meta', data: { runId: 'r-iter', attemptId: 'a1', sequence: 1 } },
          { name: 'stage', data: { runId: 'r-iter', attemptId: 'a1', sequence: 2, phase: 'model', nodeId: 'n1', agentId: 'planner', iteration: 1, status: 'done', ms: 180, model: 'model-alpha' } },
          { name: 'stage', data: { runId: 'r-iter', attemptId: 'a1', sequence: 3, phase: 'model', nodeId: 'n2', agentId: 'planner', iteration: 2, status: 'start', model: 'model-beta' } }
        ]
      }
    ]
  })

  const run = result.selectedRun
  assert.equal(run.model, 'model-beta')
  assert.equal(run.latestModelMs, null)
  assert.equal(run.latestModelState, 'running')
  assert.deepEqual(run.latestModelNode, { nodeId: 'n2', model: 'model-beta', ms: null, state: 'running' })
  assert.deepEqual(run.lastCompletedModel, { nodeId: 'n1', model: 'model-alpha', ms: 180, state: 'done' })
  assert.equal(result.sampleCount, 1)
  assert.equal(result.latestMs, 180)
})

test('rejects transport-only / client-generated IDs as recorded runs, accepts public meta and durable backend records, and never treats browser createdAt as server clock', () => {
  const result = collectWorkbenchTelemetry({
    activeSessionId: 's1',
    activeOwner: 7,
    activeMessages: [
      {
        id: 'm-http-fail',
        runId: 'run_client_generated_1',
        sessionId: 's1',
        role: 'assistant',
        status: 'interrupted',
        createdAt: '2026-12-19T12:00:00Z',
        trace: [{ kind: 'error', scope: 'transport', transport: true, code: 'STREAM', message: 'HTTP 500', runId: 'run_client_generated_1', at: 18 }]
      },
      {
        id: 'm-client-placeholder',
        runId: 'run_client_generated_2',
        sessionId: 's1',
        role: 'assistant',
        status: 'streaming',
        createdAt: '2026-12-19T12:01:00Z',
        trace: []
      },
      {
        id: 'm-public-meta-no-time',
        runId: 'r-public-1',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        createdAt: '2026-12-19T12:02:00Z',
        trace: [
          { name: 'meta', data: { runId: 'r-public-1', attemptId: 'a1', sequence: 1, model: 'model-pub' } },
          { name: 'done', data: { runId: 'r-public-1', attemptId: 'a1', sequence: 2, finishReason: 'stop' } }
        ]
      },
      {
        id: 'm-durable-with-startedAt',
        runId: 'r-durable-1',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        recordSource: 'durable',
        startedAt: '2026-12-19T08:15:00Z',
        createdAt: '2026-12-19T08:15:00Z',
        trace: []
      },
      {
        id: 'm-durable-missing-time',
        runId: 'r-durable-2',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        recordSource: 'durable',
        createdAt: '2026-12-19T09:00:00Z',
        trace: []
      }
    ]
  })

  assert.equal(result.runCount, 3)
  assert.equal(result.transportFailedCount, 1)
  assert.equal(result.runs.some(r => r.runId.startsWith('run_client_generated')), false)

  const pubRun = result.runs.find(r => r.runId === 'r-public-1')
  assert.equal(pubRun.recordedAt, null)
  assert.equal(pubRun.recordedAtSource, null)
  assert.equal(pubRun.submittedAt, '2026-12-19T12:02:00Z')

  const durableWithTime = result.runs.find(r => r.runId === 'r-durable-1')
  assert.equal(durableWithTime.recordedAt, '2026-12-19T08:15:00Z')
  assert.equal(durableWithTime.recordedAtSource, 'backend')
  assert.equal(durableWithTime.hasTrace, false)

  const durableNoTime = result.runs.find(r => r.runId === 'r-durable-2')
  assert.equal(durableNoTime.recordedAt, null)
  assert.equal(durableNoTime.recordedAtSource, null)
})

test('filters out foreign runId frames while preserving multiple real attempts of the bound run', () => {
  const result = collectWorkbenchTelemetry({
    activeSessionId: 's1',
    activeOwner: 7,
    activeMessages: [
      {
        id: 'm-foreign-mix',
        runId: 'r1',
        sessionId: 's1',
        role: 'assistant',
        status: 'done',
        trace: [
          { name: 'meta', data: { runId: 'r1', attemptId: 'a1', sequence: 1, model: 'model-r1-a1' } },
          { name: 'stage', data: { runId: 'r1', attemptId: 'a1', sequence: 2, phase: 'model', nodeId: 'n1', status: 'done', ms: 200, model: 'model-r1-a1' } },
          // Foreign run r2 injected into r1's trace must be dropped completely.
          { name: 'meta', data: { runId: 'r2', attemptId: 'a9', sequence: 1, model: 'model-foreign' } },
          { name: 'stage', data: { runId: 'r2', attemptId: 'a9', sequence: 2, phase: 'model', nodeId: 'n-foreign', status: 'done', ms: 999, model: 'model-foreign' } },
          { name: 'usage', data: { runId: 'r2', attemptId: 'a9', sequence: 3, inputTokens: 9999, usageReported: true, usageComplete: true, usageScope: 'run' } },
          // Same-run resumed attempt a2 must still be preserved intact.
          { name: 'meta', data: { runId: 'r1', attemptId: 'a2', sequence: 1, resumed: true, model: 'model-r1-a2' } },
          { name: 'stage', data: { runId: 'r1', attemptId: 'a2', sequence: 2, phase: 'model', nodeId: 'n2', status: 'done', ms: 310, model: 'model-r1-a2' } },
          { name: 'usage', data: { runId: 'r1', attemptId: 'a2', sequence: 3, inputTokens: 320, usageReported: true, usageComplete: true, usageScope: 'run' } },
          { name: 'done', data: { runId: 'r1', attemptId: 'a2', sequence: 4, finishReason: 'stop' } }
        ]
      }
    ]
  })

  assert.equal(result.runCount, 1)
  const run = result.selectedRun
  assert.equal(run.runId, 'r1')
  assert.equal(run.attemptCount, 2)
  assert.equal(run.attemptId, 'a2')
  assert.equal(run.model, 'model-r1-a2')
  assert.equal(run.latestModelMs, 310)
  assert.equal(run.usage.inputTokens, 320)
  assert.equal(result.sampleCount, 2)
  assert.equal(result.minMs, 200)
  assert.equal(result.maxMs, 310)
  assert.equal(run.steps.some(step => step.model === 'model-foreign'), false)
})
