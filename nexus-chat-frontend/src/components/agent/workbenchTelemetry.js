import { buildRunPresentation } from './runPresentation.js'
import { buildRunView, traceAttempts } from './runView.js'

// Reference HTML heatmap capacities by tab:
// - nexus_fused_workspace.html ("all"): 32 preset + 32 appended = 64 cells (16x4)
// - nexus_run_view.html ("pulse"): innerHTML cleared then 32 appended = 32 cells (16x2)
export const HEATMAP_COLUMNS = 16
export const HEATMAP_ROWS_FUSED = 4
export const HEATMAP_ROWS_RUN = 2
export const HEATMAP_CAPACITY_FUSED = HEATMAP_COLUMNS * HEATMAP_ROWS_FUSED
export const HEATMAP_CAPACITY_RUN = HEATMAP_COLUMNS * HEATMAP_ROWS_RUN
export const HEATMAP_ROWS = HEATMAP_ROWS_FUSED
export const HEATMAP_CAPACITY = HEATMAP_CAPACITY_FUSED
export const ACTIVITY_BAR_COUNT = 10

const finiteNonNeg = value => Number.isFinite(value) && value >= 0
const nonEmptyText = value => typeof value === 'string' && value.trim() ? value.trim() : ''
const own = (obj, key) => obj != null && typeof obj === 'object' && Object.hasOwn(obj, key)
const pendingStates = new Set(['queued', 'running', 'waiting_tool', 'waiting_approval', 'stop_requested'])
const nonSuccessReasons = new Set([
  'error', 'failed', 'timeout', 'invalid_output',
  'cancel', 'canceled', 'cancelled', 'aborted',
  'interrupted', 'partial',
  'length', 'limit', 'limited', 'truncated', 'max_tokens', 'max_output_tokens', 'max_iterations', 'content_filter'
])

function isHandoverAttempt(attempt) {
  if (!attempt) return false
  const id = String(attempt.reportedAttemptId ?? attempt.attemptId ?? '').toLowerCase()
  if (id === 'handover-run') return true
  if (String(attempt.meta?.deliveryMode || '').toLowerCase() === 'handover') return true
  return (attempt.events || []).some(e =>
    String(e.deliveryMode || '').toLowerCase() === 'handover' ||
    String(e.attemptId || '').toLowerCase() === 'handover-run'
  )
}

function isReusedNode(node) {
  return Boolean(node && (node.reused === true || nonEmptyText(node.producerAttemptId)))
}

function isTerminalModelFrame(raw) {
  const payload = raw?.data && typeof raw.data === 'object' ? raw.data : raw
  if (!payload || typeof payload !== 'object') return false
  const kind = raw?.name || raw?.event || raw?.kind || payload.kind
  const phase = kind === 'stage' ? payload.phase : kind
  if (phase !== 'model') return false
  const status = String(payload.status || '').toLowerCase()
  if (!status || status === 'start' || status === 'running' || status === 'queued' || status === 'pending' || status === 'streaming') return false
  return finiteNonNeg(payload.ms) && !payload.local && !payload.transport && payload.reused !== true && !nonEmptyText(payload.producerAttemptId)
}

function isBackendTraceFrame(raw) {
  if (!raw || typeof raw !== 'object') return false
  const data = raw.data && typeof raw.data === 'object' ? raw.data : raw
  const kind = raw.name || raw.event || raw.kind || data.kind
  if (!kind) return false
  if (raw.local === true || data.local === true || raw.transport === true || data.transport === true) return false
  if (kind === 'error' && (raw.scope === 'transport' || data.scope === 'transport' || raw.errorScope === 'transport' || data.errorScope === 'transport')) return false
  return true
}

function isTransportErrorFrame(raw) {
  if (!raw || typeof raw !== 'object') return false
  const data = raw.data && typeof raw.data === 'object' ? raw.data : raw
  const kind = raw.name || raw.event || raw.kind || data.kind
  return raw.transport === true || data.transport === true ||
    (kind === 'error' && (raw.scope === 'transport' || data.scope === 'transport' || raw.errorScope === 'transport' || data.errorScope === 'transport'))
}

function hasDurableBackendRecord(msg) {
  if (!msg || !msg.runId) return false
  if (msg.recordSource === 'durable' || msg.statusSource === 'backend') return true
  return Boolean(nonEmptyText(msg.startedAt) || nonEmptyText(msg.finishedAt))
}

// Re-order late-arriving sequenced events within each (runId, attemptId) group,
// reject foreign-run frames, and deduplicate strictly by (runId, attemptId, sequence)
// — never by per-connection SSE `id`.
function normalizeTraceFrames(trace = [], defaultRunId = null) {
  if (!Array.isArray(trace) || !trace.length) return []
  const buckets = new Map()
  const order = []
  let boundRunId = defaultRunId
  let lastAttemptKey = 'legacy:0'
  let legacyCounter = 0

  for (let idx = 0; idx < trace.length; idx++) {
    const raw = trace[idx]
    if (!raw || typeof raw !== 'object') continue
    const data = raw.data && typeof raw.data === 'object' ? raw.data : raw
    const kind = raw.name || raw.event || raw.kind || data.kind
    const frameRunId = data.runId ?? raw.runId ?? null
    if (boundRunId != null && frameRunId != null && frameRunId !== boundRunId) {
      // Drop foreign-run frames so another run cannot contaminate this run card.
      continue
    }
    if (boundRunId == null && frameRunId != null) boundRunId = frameRunId
    const runId = boundRunId

    let attemptKey = data.attemptId ?? raw.attemptId ?? data.traceId ?? raw.traceId ?? null
    if (attemptKey == null) {
      if (kind === 'meta' && data.resumed) attemptKey = `legacy:${++legacyCounter}`
      else attemptKey = lastAttemptKey
    }
    lastAttemptKey = String(attemptKey)
    const bucketId = JSON.stringify([runId ?? null, lastAttemptKey])
    let bucket = buckets.get(bucketId)
    if (!bucket) {
      bucket = { sequenced: new Map(), unsequenced: [] }
      buckets.set(bucketId, bucket)
      order.push(bucketId)
    }
    const seq = Number.isInteger(data.sequence) ? data.sequence : Number.isInteger(raw.sequence) ? raw.sequence : null
    if (seq != null) {
      if (!bucket.sequenced.has(seq)) bucket.sequenced.set(seq, raw)
      continue
    }
    bucket.unsequenced.push({ idx, raw })
  }

  const normalized = []
  for (const bucketId of order) {
    const bucket = buckets.get(bucketId)
    const seqEntries = [...bucket.sequenced.entries()].sort((a, b) => a[0] - b[0]).map(([, frame]) => frame)
    normalized.push(...seqEntries, ...bucket.unsequenced.map(item => item.raw))
  }
  return normalized
}

function modelMsByNodeIdentity(normalizedTrace = [], defaultRunId = null) {
  const byIdentity = new Map()
  let lastRunId = defaultRunId
  let lastAttemptId = null
  for (const raw of normalizedTrace) {
    const payload = raw?.data && typeof raw.data === 'object' ? raw.data : raw
    if (!payload || typeof payload !== 'object') continue
    const runId = payload.runId ?? raw.runId ?? lastRunId
    if (runId != null) lastRunId = runId
    const attemptId = payload.attemptId ?? raw.attemptId ?? payload.traceId ?? raw.traceId ?? lastAttemptId
    if (attemptId != null) lastAttemptId = attemptId
    if (!isTerminalModelFrame(raw)) continue
    const keys = [
      JSON.stringify([runId ?? null, attemptId ?? null, payload.nodeId ?? null, payload.agentId ?? null, payload.iteration ?? null]),
      payload.nodeId ? JSON.stringify([runId ?? null, attemptId ?? null, payload.nodeId]) : null
    ].filter(Boolean)
    for (const k of keys) byIdentity.set(k, Math.round(payload.ms))
  }
  return byIdentity
}

function parseUsageCandidate(source, attemptId = null) {
  if (!source || typeof source !== 'object') return null
  const nested = source.usage && typeof source.usage === 'object' ? source.usage : source
  const reported = own(source, 'usageReported') ? source.usageReported : own(nested, 'usageReported') ? nested.usageReported : null
  const complete = own(source, 'usageComplete') ? source.usageComplete : own(nested, 'usageComplete') ? nested.usageComplete : null
  const scope = source.usageScope ?? nested.usageScope ?? null
  const inputTokens = finiteNonNeg(nested.inputTokens) ? Math.round(nested.inputTokens) : null
  const outputTokens = finiteNonNeg(nested.outputTokens) ? Math.round(nested.outputTokens) : null
  const totalTokens = finiteNonNeg(nested.totalTokens) ? Math.round(nested.totalTokens) : null
  const modelCalls = finiteNonNeg(nested.modelCalls) ? Math.round(nested.modelCalls) : null
  const usageReportedCalls = finiteNonNeg(nested.usageReportedCalls) ? Math.round(nested.usageReportedCalls) : null
  const cacheHits = finiteNonNeg(nested.cacheHits) ? Math.round(nested.cacheHits) : null
  const cacheMisses = finiteNonNeg(nested.cacheMisses) ? Math.round(nested.cacheMisses) : null
  const cacheLookups = finiteNonNeg(nested.cacheLookups) ? Math.round(nested.cacheLookups) : null
  const cacheHitRate = finiteNonNeg(nested.cacheHitRate) && nested.cacheHitRate <= 1 ? nested.cacheHitRate : null
  return { inputTokens, outputTokens, totalTokens, modelCalls, usageReportedCalls, cacheHits, cacheMisses, cacheLookups, cacheHitRate, usageReported: reported, usageComplete: complete, usageScope: scope, attemptId }
}

function isUsableUsageCandidate(candidate) {
  if (!candidate) return false
  if (candidate.usageReported === false) return false
  const allZeroWithoutExplicitFlag =
    candidate.usageReported !== true &&
    (candidate.inputTokens === 0 || candidate.inputTokens === null) &&
    (candidate.outputTokens === 0 || candidate.outputTokens === null) &&
    (candidate.totalTokens === 0 || candidate.totalTokens === null) &&
    (candidate.inputTokens === 0 || candidate.outputTokens === 0 || candidate.totalTokens === 0)
  if (allZeroWithoutExplicitFlag) return false
  return candidate.inputTokens != null || candidate.outputTokens != null || candidate.totalTokens != null
}

function finalizeUsageCandidate(candidate, view, { provenance = 'none', priorReceipt = null } = {}) {
  const cacheFields = candidate ? {
    modelCalls: candidate.modelCalls ?? null,
    usageReportedCalls: candidate.usageReportedCalls ?? null,
    cacheHits: candidate.cacheHits ?? null,
    cacheMisses: candidate.cacheMisses ?? null,
    cacheLookups: candidate.cacheLookups ?? null,
    cacheHitRate: candidate.cacheHitRate ?? null
  } : {
    modelCalls: null,
    usageReportedCalls: null,
    cacheHits: null,
    cacheMisses: null,
    cacheLookups: null,
    cacheHitRate: null
  }
  if (!candidate) {
    return {
      inputTokens: null,
      outputTokens: null,
      totalTokens: null,
      ...cacheFields,
      usageReported: null,
      usageComplete: null,
      usageScope: null,
      attemptId: null,
      provenance,
      partial: false,
      stalePriorReceipt: Boolean(priorReceipt),
      priorReceipt,
      state: priorReceipt ? 'prior_receipt_only' : 'missing'
    }
  }
  if (candidate.usageReported === false) {
    return {
      inputTokens: null,
      outputTokens: null,
      totalTokens: null,
      ...cacheFields,
      usageReported: false,
      usageComplete: candidate.usageComplete ?? false,
      usageScope: candidate.usageScope,
      attemptId: candidate.attemptId,
      provenance,
      partial: false,
      stalePriorReceipt: false,
      priorReceipt: null,
      state: 'unreported'
    }
  }
  if (!isUsableUsageCandidate(candidate)) {
    return {
      inputTokens: null,
      outputTokens: null,
      totalTokens: null,
      ...cacheFields,
      usageReported: candidate.usageReported === true ? true : null,
      usageComplete: candidate.usageComplete ?? null,
      usageScope: candidate.usageScope,
      attemptId: candidate.attemptId,
      provenance,
      partial: false,
      stalePriorReceipt: Boolean(priorReceipt),
      priorReceipt,
      state: priorReceipt ? 'prior_receipt_only' : 'missing'
    }
  }
  const partial = candidate.usageComplete === false
  return {
    inputTokens: candidate.inputTokens,
    outputTokens: candidate.outputTokens,
    totalTokens: candidate.totalTokens,
    ...cacheFields,
    usageReported: candidate.usageReported === true ? true : view?.summary?.usageReported ?? null,
    usageComplete: candidate.usageComplete,
    usageScope: candidate.usageScope,
    attemptId: candidate.attemptId,
    provenance,
    partial,
    stalePriorReceipt: false,
    priorReceipt: null,
    state: partial ? 'partial' : 'reported'
  }
}

function resolveCanonicalUsage(msg, view, realAttempts, latestAttempt) {
  const latestAttemptId = latestAttempt ? (latestAttempt.reportedAttemptId ?? latestAttempt.attemptId ?? null) : null
  const latestUsageFrames = latestAttempt
    ? (latestAttempt.events || []).filter(event => event.kind === 'usage' && !event.local && !event.transport)
    : []

  const latestRunScoped = latestUsageFrames.findLast(event => event.usageScope === 'run')
  const latestFrame = latestRunScoped || latestUsageFrames.at(-1) || null
  if (latestFrame) {
    return finalizeUsageCandidate(parseUsageCandidate(latestFrame, latestAttemptId), view, { provenance: 'attempt' })
  }

  // Only allow msg.usage when provenance belongs to the selected attempt:
  // never borrow stale msg.usage across a resumed or multi-attempt run because
  // stores/agent.js does not clear msg.usage on resumed meta frames.
  const msgUsageEligible =
    realAttempts.length === 0 ||
    (realAttempts.length === 1 && !latestAttempt?.meta?.resumed) ||
    (msg?.usageAttemptId != null && latestAttemptId != null && msg.usageAttemptId === latestAttemptId)

  if (msgUsageEligible && msg?.usage) {
    const msgCandidate = parseUsageCandidate({
      ...msg.usage,
      usageReported: msg.usageReported ?? msg.usage.usageReported,
      usageComplete: msg.usageComplete ?? msg.usage.usageComplete,
      usageScope: msg.usageScope ?? msg.usage.usageScope
    }, latestAttemptId)
    return finalizeUsageCandidate(msgCandidate, view, {
      provenance: realAttempts.length === 0 ? 'durable_summary' : 'run_summary'
    })
  }

  // If a prior attempt reported a receipt before a new/resumed attempt started,
  // expose it strictly as an incomplete prior receipt without faking current-attempt usage.
  let priorReceipt = null
  for (let i = realAttempts.length - 2; i >= 0; i--) {
    const priorAttempt = realAttempts[i]
    const priorId = priorAttempt.reportedAttemptId ?? priorAttempt.attemptId ?? null
    const frames = (priorAttempt.events || []).filter(event => event.kind === 'usage' && !event.local && !event.transport)
    const frame = frames.findLast(event => event.usageScope === 'run') || frames.at(-1)
    if (!frame) continue
    const parsed = parseUsageCandidate(frame, priorId)
    if (isUsableUsageCandidate(parsed)) {
      priorReceipt = {
        attemptId: priorId,
        inputTokens: parsed.inputTokens,
        outputTokens: parsed.outputTokens,
        totalTokens: parsed.totalTokens,
        usageScope: parsed.usageScope,
        usageComplete: false
      }
      break
    }
  }

  return finalizeUsageCandidate(null, view, {
    provenance: priorReceipt ? 'prior_attempt' : 'none',
    priorReceipt
  })
}

function resolveRunStatus(msg, presentation, view, latestAttempt) {
  const explicitReason = String(msg?.finishReason || '').toLowerCase()
  if (explicitReason && nonSuccessReasons.has(explicitReason)) {
    if (explicitReason === 'timeout') return 'interrupted'
    if (['error', 'failed', 'invalid_output'].includes(explicitReason)) return 'error'
    if (['cancel', 'canceled', 'cancelled', 'aborted'].includes(explicitReason)) return 'cancelled'
    if (['length', 'limit', 'limited', 'truncated', 'max_tokens', 'max_output_tokens', 'max_iterations', 'content_filter'].includes(explicitReason)) return 'limited'
    return explicitReason
  }
  const presState = presentation?.summary?.state
  if (presState === 'succeeded') return 'done'
  if (presState === 'failed') return 'error'
  if (presState && presState !== 'unknown') return presState
  return latestAttempt?.status || view?.summary?.status || 'idle'
}

function messageBelongsToScope(msg, activeOwner, activeSessionId) {
  if (!msg || msg.role !== 'assistant') return false
  if (activeSessionId && msg.sessionId != null && msg.sessionId !== activeSessionId) return false
  if (activeOwner != null && msg.actorUserId != null && String(msg.actorUserId) !== String(activeOwner)) return false
  if (activeOwner != null && msg.userId != null && String(msg.userId) !== String(activeOwner)) return false
  return true
}

function hasRecordedRunEvidence(msg, normalizedTrace) {
  if (!msg || msg.scopeState === 'unavailable') return false
  if (normalizedTrace.some(isBackendTraceFrame)) return true
  return hasDurableBackendRecord(msg)
}

function buildStepRecord(node, attempt, modelMsMap, runId) {
  const attemptId = attempt.reportedAttemptId ?? attempt.attemptId ?? null
  const exactKey = JSON.stringify([runId ?? null, attemptId, node.nodeId ?? null, node.agentId ?? null, node.iteration ?? null])
  const nodeKey = node.nodeId ? JSON.stringify([runId ?? null, attemptId, node.nodeId]) : null
  const isModel = node.kind === 'model'
  const reused = isReusedNode(node)
  const measuredModelMs = isModel && !reused ? (modelMsMap.get(exactKey) ?? (nodeKey ? modelMsMap.get(nodeKey) : null) ?? (finiteNonNeg(node.ms) && !pendingStates.has(node.state) ? Math.round(node.ms) : null)) : null
  const stepMs = isModel ? measuredModelMs : (!reused && finiteNonNeg(node.ms) ? Math.round(node.ms) : null)
  const stepKey = JSON.stringify([
    runId ?? null,
    attemptId,
    node.kind,
    node.nodeId ?? null,
    node.callId ?? null,
    node.agentId ?? null,
    node.iteration ?? null,
    node.id
  ])
  return {
    key: stepKey,
    id: node.id,
    kind: node.kind,
    nodeId: node.nodeId ?? null,
    callId: node.callId ?? null,
    agentId: node.agentId ?? null,
    iteration: node.iteration ?? null,
    title: nonEmptyText(node.toolName) || nonEmptyText(node.model) || nonEmptyText(node.reportedTitle) || nonEmptyText(node.title) || node.kind,
    model: isModel ? (nonEmptyText(node.model) || nonEmptyText(attempt.meta?.model)) : '',
    state: node.state || 'unknown',
    ms: stepMs,
    reused,
    producerAttemptId: node.producerAttemptId ?? null,
    at: finiteNonNeg(node.reportedAt) ? Math.round(node.reportedAt) : null
  }
}

export function buildSparklinePath(values, width = 40, height = 12, pad = 1.5) {
  const valid = (values || []).filter(finiteNonNeg)
  if (valid.length < 2) return ''
  const min = Math.min(...valid)
  const max = Math.max(...valid)
  const span = max - min
  const usableW = width - pad * 2
  const usableH = height - pad * 2
  return valid
    .map((v, idx) => {
      const x = pad + (usableW * idx) / (valid.length - 1)
      const ratio = span > 0 ? (v - min) / span : 0.5
      const y = height - pad - ratio * usableH
      return `${idx === 0 ? 'M' : 'L'} ${x.toFixed(1)} ${y.toFixed(1)}`
    })
    .join(' ')
}

export function buildHeatmapCells(samples = [], capacity = HEATMAP_CAPACITY_FUSED) {
  const recent = samples.slice(-capacity)
  const values = recent.map(item => item.ms)
  const minMs = values.length ? Math.min(...values) : null
  const maxMs = values.length ? Math.max(...values) : null
  const latestMs = values.length ? values.at(-1) : null
  const span = minMs != null && maxMs != null ? maxMs - minMs : 0
  const offset = capacity - recent.length

  const cells = Array.from({ length: capacity }, (_, index) => {
    const sample = index >= offset ? recent[index - offset] : null
    if (!sample) {
      return { index, filled: false, level: 0, ms: null, model: '', state: null, runId: null, attemptId: null, nodeId: null }
    }
    const level =
      recent.length < 2 || span === 0
        ? 2
        : Math.min(4, Math.max(1, Math.ceil(((sample.ms - minMs) / span) * 4) || 1))
    return {
      index,
      filled: true,
      level,
      ms: sample.ms,
      model: sample.model,
      state: sample.state,
      runId: sample.runId,
      attemptId: sample.attemptId,
      nodeId: sample.nodeId
    }
  })

  return {
    columns: HEATMAP_COLUMNS,
    rows: Math.max(1, Math.round(capacity / HEATMAP_COLUMNS)),
    capacity,
    sampleCount: recent.length,
    totalSamples: samples.length,
    hasSamples: recent.length > 0,
    hasDistribution: recent.length >= 2,
    latestMs,
    minMs,
    maxMs,
    cells
  }
}

export function buildProcessActivityBars(processSamples = null) {
  const valid = Array.isArray(processSamples) ? processSamples.filter(finiteNonNeg).slice(-ACTIVITY_BAR_COUNT) : []
  if (!valid.length) {
    return {
      hasProcessSamples: false,
      bars: Array.from({ length: ACTIVITY_BAR_COUNT }, (_, index) => ({
        index,
        heightPct: 22,
        tone: 'idle',
        sample: null
      }))
    }
  }
  const maxVal = Math.max(...valid, 1)
  const offset = ACTIVITY_BAR_COUNT - valid.length
  return {
    hasProcessSamples: true,
    bars: Array.from({ length: ACTIVITY_BAR_COUNT }, (_, index) => {
      const sample = index >= offset ? valid[index - offset] : null
      if (sample == null) return { index, heightPct: 22, tone: 'idle', sample: null }
      const heightPct = Math.max(24, Math.min(96, Math.round((sample / maxVal) * 88) + 8))
      return { index, heightPct, tone: index >= ACTIVITY_BAR_COUNT - 3 ? 'active' : 'bar', sample }
    })
  }
}

export function collectWorkbenchTelemetry({
  activeMessages = [],
  activeSessionId = null,
  activeOwner = null,
  streaming = false,
  selectedRunKey = null,
  heatmapCapacity = HEATMAP_CAPACITY_FUSED,
  processSamples = null
} = {}) {
  const runs = []
  const seenRuns = new Set()
  const modelSamples = []
  const seenModelSamples = new Set()
  const inputTokenSeries = []
  let legacySnapshotCount = 0
  let transportFailedCount = 0

  const list = Array.isArray(activeMessages) ? activeMessages : []
  for (let msgIndex = 0; msgIndex < list.length; msgIndex++) {
    const msg = list[msgIndex]
    if (!messageBelongsToScope(msg, activeOwner, activeSessionId)) continue

    // Authoritative scope revocation excludes any cached private trace/usage/model.
    if (msg.scopeState === 'unavailable') continue

    const runId = msg.runId || null
    const runKey = runId ? `run:${runId}` : msg.id ? `msg:${msg.id}` : `idx:${msgIndex}`
    if (seenRuns.has(runKey)) continue
    seenRuns.add(runKey)

    const normalizedTrace = normalizeTraceFrames(msg.trace || [], runId)
    if (!hasRecordedRunEvidence(msg, normalizedTrace)) {
      if (normalizedTrace.some(isTransportErrorFrame)) transportFailedCount += 1
      else if (!msg.runId) legacySnapshotCount += 1
      continue
    }

    const isLiveMessage = Boolean(streaming && msg.status === 'streaming')
    const backendStartedAt = nonEmptyText(msg.startedAt) || null
    const options = {
      runId,
      live: isLiveMessage,
      status: msg.status,
      statusSource: msg.statusSource ?? (msg.recordSource === 'durable' ? 'backend' : undefined),
      finishReason: msg.finishReason,
      usage: msg.usage,
      usageAttemptId: msg.usageAttemptId,
      sources: msg.sources,
      artifacts: msg.artifacts,
      startedAt: backendStartedAt
    }

    const attempts = traceAttempts(normalizedTrace, options)
    const realAttempts = attempts.filter(attempt => !isHandoverAttempt(attempt))
    if (attempts.length > 0 && realAttempts.length === 0) {
      // Handover-only delivery replay is not a new execution run.
      continue
    }

    const view = buildRunView(normalizedTrace, options)
    const presentation = buildRunPresentation(normalizedTrace, options)
    const latestAttempt = realAttempts.at(-1) || null
    const modelMsMap = modelMsByNodeIdentity(normalizedTrace, runId)

    // Collect real non-reused model latency samples across all real attempts in this current session.
    for (const attempt of realAttempts) {
      const attemptId = attempt.reportedAttemptId ?? attempt.attemptId ?? null
      const attemptMetaModel = nonEmptyText(attempt.meta?.model)
      for (const node of attempt.nodes) {
        if (node.kind !== 'model' || isReusedNode(node)) continue
        const exactKey = JSON.stringify([runId ?? null, attemptId, node.nodeId ?? null, node.agentId ?? null, node.iteration ?? null])
        const nodeKey = node.nodeId ? JSON.stringify([runId ?? null, attemptId, node.nodeId]) : null
        const measuredMs = modelMsMap.get(exactKey) ?? (nodeKey ? modelMsMap.get(nodeKey) : null) ?? (finiteNonNeg(node.ms) && !pendingStates.has(node.state) ? Math.round(node.ms) : null)
        if (!finiteNonNeg(measuredMs)) continue
        const sampleIdentity = JSON.stringify([runId ?? null, attemptId, node.nodeId ?? node.id, node.agentId ?? null, node.iteration ?? null])
        if (seenModelSamples.has(sampleIdentity)) continue
        seenModelSamples.add(sampleIdentity)
        modelSamples.push({
          ms: measuredMs,
          model: nonEmptyText(node.model) || attemptMetaModel,
          state: node.state || attempt.status || 'unknown',
          runId,
          attemptId,
          nodeId: node.nodeId ?? node.id,
          agentId: node.agentId ?? null,
          iteration: node.iteration ?? null
        })
      }
    }

    const steps = latestAttempt
      ? latestAttempt.nodes.map(node => buildStepRecord(node, latestAttempt, modelMsMap, runId))
      : []
    const lastMeasuredModelStep = steps.findLast(step => step.kind === 'model' && !step.reused && finiteNonNeg(step.ms)) || null
    const lastModelStep = steps.findLast(step => step.kind === 'model' && !step.reused) || steps.findLast(step => step.kind === 'model') || null
    const attemptMetaModel = nonEmptyText(latestAttempt?.meta?.model)
    // Bind headline (model, ms, state) strictly to the same node so a running step never inherits a prior step's ms.
    const latestModelNode = lastModelStep
      ? {
          nodeId: lastModelStep.nodeId ?? lastModelStep.id,
          model: lastModelStep.model || attemptMetaModel || '',
          ms: lastModelStep.ms,
          state: lastModelStep.state
        }
      : null
    const lastCompletedModel = lastMeasuredModelStep
      ? {
          nodeId: lastMeasuredModelStep.nodeId ?? lastMeasuredModelStep.id,
          model: lastMeasuredModelStep.model || attemptMetaModel || '',
          ms: lastMeasuredModelStep.ms,
          state: lastMeasuredModelStep.state
        }
      : null
    const modelLabel = latestModelNode?.model || attemptMetaModel || ''
    const canonicalUsage = resolveCanonicalUsage(msg, view, realAttempts, latestAttempt)
    if (finiteNonNeg(canonicalUsage.inputTokens)) inputTokenSeries.push(canonicalUsage.inputTokens)

    const status = resolveRunStatus(msg, presentation, view, latestAttempt)
    const kbSources = view.sources.filter(source => source.kind === 'knowledge')
    const linkedKbId = latestAttempt?.meta?.linkedKbId || msg.linkedKbId || null
    // Strictly separate backend-recorded startedAt from browser submit createdAt.
    const recordedAt = nonEmptyText(latestAttempt?.meta?.startedAt) || backendStartedAt || null
    const recordedAtSource = recordedAt ? 'backend' : null
    const submittedAt = nonEmptyText(msg.createdAt) || null

    runs.push({
      key: runKey,
      runId,
      messageId: msg.id || null,
      attemptId: latestAttempt?.reportedAttemptId ?? latestAttempt?.attemptId ?? null,
      attemptCount: realAttempts.length,
      status,
      isLive: isLiveMessage,
      model: modelLabel,
      latestModelMs: latestModelNode ? latestModelNode.ms : null,
      latestModelState: latestModelNode ? latestModelNode.state : null,
      latestModelNode,
      lastCompletedModel,
      usage: canonicalUsage,
      steps,
      hasTrace: normalizedTrace.some(isBackendTraceFrame),
      kbSources,
      linkedKbId,
      recordedAt,
      recordedAtSource,
      submittedAt
    })
  }

  const orderedHistory = [...runs].reverse()
  const liveRun = runs.findLast(item => item.isLive) || runs.at(-1) || null
  const selectedRun = (selectedRunKey ? runs.find(item => item.key === selectedRunKey) : null) || liveRun
  const isInspectingHistory = Boolean(selectedRun && liveRun && selectedRun.key !== liveRun.key)

  const fusedHeatmap = buildHeatmapCells(modelSamples, HEATMAP_CAPACITY_FUSED)
  const runHeatmap = buildHeatmapCells(modelSamples, HEATMAP_CAPACITY_RUN)
  const activeHeatmap = heatmapCapacity === HEATMAP_CAPACITY_RUN ? runHeatmap : fusedHeatmap
  const processStrip = buildProcessActivityBars(processSamples)

  return {
    columns: activeHeatmap.columns,
    rows: activeHeatmap.rows,
    capacity: activeHeatmap.capacity,
    sampleCount: activeHeatmap.sampleCount,
    totalSamples: activeHeatmap.totalSamples,
    hasSamples: activeHeatmap.hasSamples,
    hasDistribution: activeHeatmap.hasDistribution,
    latestMs: activeHeatmap.latestMs,
    minMs: activeHeatmap.minMs,
    maxMs: activeHeatmap.maxMs,
    cells: activeHeatmap.cells,
    fusedHeatmap,
    runHeatmap,
    runs: orderedHistory,
    runCount: orderedHistory.length,
    legacySnapshotCount,
    transportFailedCount,
    liveRun,
    selectedRun,
    isInspectingHistory,
    inputTokenSeries: inputTokenSeries.slice(-16),
    tokenSparkline: buildSparklinePath(inputTokenSeries.slice(-16)),
    latencySparkline: buildSparklinePath(modelSamples.slice(-16).map(sample => sample.ms)),
    hasProcessSamples: processStrip.hasProcessSamples,
    activityBars: processStrip.bars
  }
}
