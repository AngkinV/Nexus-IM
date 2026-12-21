<template>
  <section
    v-if="open"
    class="chat-ai-bar"
    :aria-label="panelTitle"
    role="region"
  >
    <header class="chat-ai-bar-head">
      <div class="chat-ai-bar-title">
        <span class="material-symbols-outlined chat-ai-icon" aria-hidden="true">
          {{ modeIcon }}
        </span>
        <span class="chat-ai-name">{{ panelTitle }}</span>
        <span class="chat-ai-private">{{ $t('chat.ai.privateOnly') }}</span>
        <span v-if="isSynced" class="chat-ai-synced-badge">
          <span class="material-symbols-outlined" aria-hidden="true">task_alt</span>
          <span>{{ $t('chat.ai.syncedToWorkbench') }}</span>
        </span>
      </div>
      <div class="chat-ai-bar-controls">
        <button
          v-if="canCopyResult"
          type="button"
          class="chat-ai-btn"
          :disabled="Boolean(busy) || syncing"
          @click="copyResult"
        >
          <span class="material-symbols-outlined" aria-hidden="true">content_copy</span>
          <span>{{ $t('chat.ai.copyResult') }}</span>
        </button>
        <button
          v-if="canSyncResult && !isSynced"
          type="button"
          class="chat-ai-btn chat-ai-btn--primary"
          :disabled="Boolean(busy) || syncing || handoffBusy"
          :title="$t('chat.ai.syncWorkbenchNote')"
          @click="syncToWorkbench"
        >
          <span class="material-symbols-outlined" aria-hidden="true">sync</span>
          <span>{{ $t(syncErrorStep ? 'chat.ai.retrySync' : 'chat.ai.syncWorkbench') }}</span>
        </button>
        <button
          v-if="canSyncResult"
          type="button"
          class="chat-ai-btn"
          :class="{ 'chat-ai-btn--primary': isSynced }"
          :disabled="Boolean(busy) || syncing || handoffBusy"
          :title="$t('chat.ai.handoffNote')"
          @click="openInWorkbench"
        >
          <span class="material-symbols-outlined" aria-hidden="true">open_in_new</span>
          <span>{{ $t('chat.ai.openWorkbench') }}</span>
        </button>
        <button
          type="button"
          class="chat-ai-close"
          :title="$t('chat.ai.closePanel')"
          :aria-label="$t('chat.ai.closePanel')"
          @click="closePanel"
        >
          <span class="material-symbols-outlined" aria-hidden="true">close</span>
        </button>
      </div>
    </header>

    <div v-if="busy || syncing" class="chat-ai-loading">
      <ParticleSphereLoader
        size="sm"
        :visible="Boolean(busy) || syncing"
        :active="Boolean(busy) || syncing"
        :aria-label="loadingAriaLabel"
      />
    </div>

    <div v-else-if="status === 'error'" class="chat-ai-feedback chat-ai-feedback--error" role="alert">
      <span class="material-symbols-outlined" aria-hidden="true">error_outline</span>
      <span>
        <span>{{ t(errorKey) }}</span>
        <span v-if="errorDiagnostic?.message"> · {{ errorDiagnostic.message }}</span>
        <span v-if="errorDiagnostic?.outputError && errorDiagnostic.outputError !== errorDiagnostic.message"> · {{ errorDiagnostic.outputError }}</span>
        <small v-if="errorDiagnostic?.detail"> ({{ errorDiagnostic.detail }})</small>
      </span>
      <button v-if="canRetryRequest" type="button" class="chat-ai-inline-link" :disabled="Boolean(busy) || syncing" @click="retryRequest">{{ t('runtime.retry') }}</button>
    </div>

    <div v-else-if="status === 'empty'" class="chat-ai-feedback" role="status">
      <span class="material-symbols-outlined" aria-hidden="true">check_circle_outline</span>
      <span>{{ $t('chat.ai.emptyTodos') }}</span>
    </div>

    <template v-else-if="status === 'ready' && result">
      <div v-if="syncErrorStep" class="chat-ai-feedback chat-ai-feedback--error" role="alert">
        <span class="material-symbols-outlined" aria-hidden="true">warning_amber</span>
        <span>{{ $t(syncErrorKey) }}</span>
        <button
          type="button"
          class="chat-ai-inline-link"
          :disabled="syncing"
          @click="syncToWorkbench"
        >{{ $t('chat.ai.retrySync') }}</button>
      </div>

      <div v-if="mode === 'summary'" class="chat-ai-body">
        <div class="chat-ai-summary">{{ result.summary }}</div>
        <p v-if="syncState?.attachment?.fileName" class="chat-ai-sync-note" role="status">
          <span class="material-symbols-outlined" aria-hidden="true">draft</span>
          <span>{{ $t('chat.ai.savedAttachment', { name: syncState.attachment.fileName }) }}</span>
        </p>
      </div>

      <div v-else-if="mode === 'todos'" class="chat-ai-body">
        <template v-if="syncedTasks.length">
          <div class="chat-ai-progress-row">
            <span class="chat-ai-progress-text">
              {{ $t('chat.ai.taskProgress', { done: progress.done, total: progress.total }) }}
            </span>
            <div class="chat-ai-progress-track" role="progressbar" :aria-valuenow="progress.done" :aria-valuemin="0" :aria-valuemax="progress.total">
              <div class="chat-ai-progress-fill" :style="{ width: `${progress.percent}%` }"></div>
            </div>
          </div>

          <ul class="chat-ai-todo-list">
            <li v-for="task in syncedTasks" :key="task.id" class="chat-ai-todo-item chat-ai-todo-item--synced">
              <input
                type="checkbox"
                class="chat-ai-checkbox"
                :checked="task.status === 'done'"
                :disabled="isTaskBusy(task.id)"
                :aria-label="task.title"
                @change="toggleTaskStatus(task, $event)"
              />
              <div class="chat-ai-todo-main">
                <span class="chat-ai-todo-task" :class="{ 'is-done': task.status === 'done' }">{{ task.title }}</span>
                <div class="chat-ai-todo-meta-row">
                  <span v-if="task.owner" class="chat-ai-todo-meta">{{ $t('chat.ai.ownerLabel') }}: {{ task.owner }}</span>
                  <span
                    class="chat-ai-sched-badge"
                    :class="isTaskScheduleConfirmed(task) ? 'is-confirmed' : task.dueAt ? 'is-suggested' : 'is-unset'"
                  >
                    {{ isTaskScheduleConfirmed(task)
                      ? $t('chat.ai.scheduleConfirmed')
                      : task.dueAt
                        ? $t('chat.ai.scheduleSuggested')
                        : $t('chat.ai.scheduleUnset') }}
                  </span>
                  <span v-if="task.dueAt" class="chat-ai-todo-meta">{{ formatTaskDueAt(task.dueAt) }}</span>
                  <button
                    v-if="task.dueAt && !isTaskScheduleConfirmed(task) && isValidTaskDueAt(task.dueAt)"
                    type="button"
                    class="chat-ai-mini-btn chat-ai-mini-btn--accent"
                    :disabled="isTaskBusy(task.id)"
                    @click="confirmExistingSchedule(task)"
                  >{{ $t('chat.ai.confirmSchedule') }}</button>
                  <button
                    type="button"
                    class="chat-ai-mini-btn"
                    :disabled="isTaskBusy(task.id)"
                    @click="openScheduleEditor(task)"
                  >{{ $t(task.dueAt ? 'chat.ai.adjustSchedule' : 'chat.ai.pickSchedule') }}</button>
                </div>

                <div v-if="editingScheduleId === task.id" class="chat-ai-sched-editor">
                  <input
                    v-model="scheduleInput"
                    type="datetime-local"
                    class="chat-ai-sched-input"
                    :disabled="isTaskBusy(task.id)"
                    :aria-label="$t('chat.ai.dueAtLabel')"
                  />
                  <button
                    type="button"
                    class="chat-ai-mini-btn chat-ai-mini-btn--accent"
                    :disabled="isTaskBusy(task.id) || !scheduleInput"
                    @click="saveSchedule(task)"
                  >{{ $t('chat.ai.confirmSchedule') }}</button>
                  <button
                    v-if="task.dueAt"
                    type="button"
                    class="chat-ai-mini-btn"
                    :disabled="isTaskBusy(task.id)"
                    @click="clearSchedule(task)"
                  >{{ $t('chat.ai.clearSchedule') }}</button>
                  <button
                    type="button"
                    class="chat-ai-mini-btn"
                    :disabled="isTaskBusy(task.id)"
                    @click="closeScheduleEditor"
                  >{{ $t('common.cancel') }}</button>
                </div>
              </div>
            </li>
          </ul>
        </template>

        <template v-else>
          <ul class="chat-ai-todo-list">
            <li v-for="(item, idx) in result.todos" :key="idx" class="chat-ai-todo-item">
              <span class="chat-ai-todo-index">{{ idx + 1 }}.</span>
              <div class="chat-ai-todo-main">
                <span class="chat-ai-todo-task">{{ item.task }}</span>
                <span v-if="item.owner || item.dueAt" class="chat-ai-todo-meta">
                  <template v-if="item.owner">{{ $t('chat.ai.ownerLabel') }}: {{ item.owner }}</template>
                  <template v-if="item.owner && item.dueAt"> · </template>
                  <template v-if="item.dueAt">{{ $t('chat.ai.scheduleSuggested') }}: {{ item.dueAt }}</template>
                </span>
              </div>
            </li>
          </ul>
          <p class="chat-ai-sync-note">{{ $t('chat.ai.syncToTrackHint') }}</p>
        </template>
      </div>

      <div v-else-if="mode === 'reply'" class="chat-ai-body">
        <p class="chat-ai-sync-note">{{ $t('chat.ai.replySuggestNote') }}</p>
        <ul class="chat-ai-reply-list">
          <li v-for="(suggestion, idx) in result.suggestions" :key="idx" class="chat-ai-reply-item">
            <span class="chat-ai-reply-text">{{ suggestion }}</span>
            <button
              type="button"
              class="chat-ai-btn chat-ai-btn--primary"
              @click="emit('prefillInput', suggestion)"
            >
              <span class="material-symbols-outlined" aria-hidden="true">edit_note</span>
              <span>{{ $t('chat.ai.fillInput') }}</span>
            </button>
          </li>
        </ul>
      </div>
    </template>
    <p v-if="!busy && !syncing && ['ready', 'empty'].includes(status) && result?.messageCount != null" class="chat-ai-sync-note" role="status">
      {{ t('runtime.readCount', { n: result.messageCount }) }}
    </p>
  </section>
</template>

<script setup>
import { computed, inject, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { AGENT_OP, agentAPI, agentData, agentOwnerId } from '@/services/agentApi'
import { useUserStore } from '@/stores/user'
import { useAgentWorkspaceStore } from '@/stores/agentWorkspace'
import { useAgentStore } from '@/stores/agent'
import { useAgentProvidersStore } from '@/stores/agentProviders'
import ParticleSphereLoader from '@/components/common/ParticleSphereLoader.vue'
import {
  captureChatAiRequest,
  describeChatAiError,
  isChatAiRetryCurrent,
  resolveChatAiProvider,
  verifyChatAiReadEvidence,
  buildSyncSourceKey,
  buildWorkbenchHandoff,
  copyToClipboard,
  formatSummaryText,
  formatTaskDueAt,
  formatTodosText,
  isAbortError,
  isTaskScheduleConfirmed,
  isValidTaskDueAt,
  localInputToIsoInstant,
  parseReplySuggestResult,
  parseSummaryResult,
  parseTodoExtractResult,
  summarizeTaskProgress,
  syncChatResultToWorkbench,
  toDateTimeLocalInput
} from './chatAi.mjs'

const props = defineProps({
  chat: { type: Object, default: null },
  handoffBusy: { type: Boolean, default: false }
})

const emit = defineEmits(['handoff', 'update:busy', 'prefillInput'])
const { t } = useI18n({ useScope: 'local', messages: {
  en: { runtime: { retry: 'Retry this request', readCount: 'Actually read {n} messages from this chat.', changed: 'The chat or model settings changed. Start a new request.', wait: 'The provider asked to wait {n} seconds before retrying.' } },
  zh: { runtime: { retry: '重试本次请求', readCount: '本次实际读取当前聊天 {n} 条消息。', changed: '聊天或模型设置已改变，请重新发起请求。', wait: '服务商要求等待 {n} 秒后再重试。' } }
} })
const route = useRoute()
const userStore = useUserStore()
const workspace = useAgentWorkspaceStore()
const agent = useAgentStore()
const providers = useAgentProvidersStore()
const navigationGeneration = inject('navigationGeneration', ref(0))

const open = ref(false)
const mode = ref(null)
const busy = ref(null)
const syncing = ref(false)
const status = ref('idle')
const result = ref(null)
const errorKey = ref('')
const errorDiagnostic = ref(null)
const lastRequest = ref(null)
let retryNotBefore = 0
const syncState = ref(null)
const syncErrorStep = ref(null)
const taskBusyIds = ref(new Set())
const editingScheduleId = ref(null)
const scheduleInput = ref('')

let alive = true
let requestSeq = 0
let abortController = null

const modeIcon = computed(() =>
  mode.value === 'todos' ? 'checklist' : mode.value === 'reply' ? 'quickreply' : 'summarize'
)

const panelTitle = computed(() => {
  if (mode.value === 'todos') return t('chat.ai.todosTitle')
  if (mode.value === 'reply') return t('chat.ai.replySuggestTitle')
  return t('chat.ai.summaryTitle')
})

const loadingAriaLabel = computed(() => {
  if (syncing.value) return t('chat.ai.syncWorkbench')
  if (busy.value === 'todos') return t('chat.ai.loadingTodos')
  if (busy.value === 'reply') return t('chat.ai.loadingReply')
  return t('chat.ai.loadingSummary')
})

const canCopyResult = computed(() =>
  !busy.value && status.value === 'ready' && Boolean(result.value)
)

const canSyncResult = computed(() =>
  canCopyResult.value && (mode.value === 'summary' || mode.value === 'todos')
)

const syncedTasks = computed(() => {
  if (mode.value !== 'todos' || !syncState.value?.sid) return []
  const record = workspace.getChatSyncRecord(syncState.value.sourceKey)
  if (record?.sid === syncState.value.sid && Array.isArray(record.tasks)) return record.tasks
  return Array.isArray(syncState.value.tasks) ? syncState.value.tasks : []
})

const isSynced = computed(() => {
  if (!syncState.value?.sid || !syncState.value?.attachment?.id || syncErrorStep.value) return false
  if (mode.value === 'todos') return syncedTasks.value.length > 0
  return true
})

const progress = computed(() => summarizeTaskProgress(syncedTasks.value))

const syncErrorKey = computed(() => {
  if (syncErrorStep.value === 'attachment' || syncErrorStep.value === 'tasks' || syncErrorStep.value === 'readback') {
    return 'chat.ai.syncPartialFailed'
  }
  return 'chat.ai.syncFailed'
})

const isTaskBusy = (taskId) => taskBusyIds.value.has(taskId) || Boolean(workspace.isTaskUpdatePending?.(syncState.value?.sid, taskId))

const markTaskBusy = (taskId, active) => {
  const next = new Set(taskBusyIds.value)
  if (active) next.add(taskId)
  else next.delete(taskId)
  taskBusyIds.value = next
}

const setBusy = (next) => {
  busy.value = next
  emit('update:busy', Boolean(next) || syncing.value)
}

const setSyncing = (next) => {
  syncing.value = next
  emit('update:busy', Boolean(busy.value) || next)
}

const closeScheduleEditor = () => {
  editingScheduleId.value = null
  scheduleInput.value = ''
}

const resetPanel = () => {
  requestSeq++
  if (abortController) {
    abortController.abort()
    abortController = null
  }
  syncing.value = false
  setBusy(null)
  open.value = false
  mode.value = null
  status.value = 'idle'
  result.value = null
  errorKey.value = ''
  errorDiagnostic.value = null
  lastRequest.value = null
  retryNotBefore = 0
  syncState.value = null
  syncErrorStep.value = null
  taskBusyIds.value = new Set()
  closeScheduleEditor()
}

const closePanel = () => {
  resetPanel()
}

watch(
  [
    () => props.chat?.id,
    () => props.chat?.type,
    () => agent.activeProviderId,
    () => userStore.currentUser?.id,
    () => userStore.token,
    () => route.fullPath,
    () => navigationGeneration.value
  ],
  () => {
    resetPanel()
  },
  { flush: 'sync' }
)

onBeforeUnmount(() => {
  alive = false
  resetPanel()
})

const captureGuard = (seq) => {
  const owner = agentOwnerId()
  const chatId = props.chat?.id
  const sessionRev = userStore.captureSession().revision
  const startPath = route.fullPath, navigation = navigationGeneration.value
  return {
    owner,
    chatId,
    sessionRevision: sessionRev,
    path: startPath,
    navigation,
    isCurrent: () =>
      alive &&
      owner != null &&
      seq === requestSeq &&
      navigation === navigationGeneration.value &&
      agentOwnerId() === owner &&
      userStore.captureSession().revision === sessionRev &&
      String(props.chat?.id) === String(chatId) &&
      route.fullPath === startPath
  }
}

const isRetrySnapshotCurrent = snapshot => {
  try {
    return isChatAiRetryCurrent(snapshot, {
      owner: agentOwnerId(), chatId: props.chat?.id,
      sessionRevision: userStore.captureSession().revision,
      path: route.fullPath, navigation: navigationGeneration.value,
      selectedProviderId: agent.activeProviderId,
      provider: resolveChatAiProvider(providers.chatProviders, agent.activeProviderId)
    })
  } catch { return false }
}
const canRetryRequest = computed(() => status.value === 'error' && !busy.value && !syncing.value
  && isRetrySnapshotCurrent(lastRequest.value))

const performRequest = async (targetMode, options = {}, retrySnapshot = null) => {
  if (busy.value || syncing.value || !props.chat?.id || !userStore.isLoggedIn) return
  if (!['summary', 'todos', 'reply'].includes(targetMode)) return
  const owner = agentOwnerId()
  if (!owner || (retrySnapshot && !isRetrySnapshotCurrent(retrySnapshot))) return

  const selectedProviderId = agent.activeProviderId ?? null
  const seq = ++requestSeq
  const guard = captureGuard(seq)
  const controller = new AbortController()
  abortController = controller

  open.value = true
  mode.value = targetMode
  status.value = 'loading'
  result.value = null
  errorKey.value = ''
  errorDiagnostic.value = null
  lastRequest.value = retrySnapshot
  retryNotBefore = 0
  syncState.value = null
  syncErrorStep.value = null
  closeScheduleEditor()
  setBusy(targetMode)

  try {
    // List only current-account channel metadata. Model choice is captured before
    // this first await; explicit choices never fall back to another model.
    await providers.fetchAll()
    if (!guard.isCurrent()) return
    if (providers.lastError) throw providers.lastError
    const provider = resolveChatAiProvider(providers.chatProviders, selectedProviderId)
    const current = { owner, chatId: guard.chatId, sessionRevision: guard.sessionRevision,
      path: guard.path, navigation: guard.navigation, selectedProviderId, provider }
    if (retrySnapshot && !isChatAiRetryCurrent(retrySnapshot, current)) {
      throw Object.assign(new Error(t('runtime.changed')), { code: 'AGENT_PARAM_40001', reason: 'CONFIG_CHANGED' })
    }
    const snapshot = retrySnapshot || captureChatAiRequest({ ...current, mode: targetMode, options })
    lastRequest.value = snapshot
    const response = targetMode === 'summary'
      ? await agentAPI.summarize(snapshot.chatId, snapshot.payload, { signal: controller.signal })
      : targetMode === 'todos'
        ? await agentAPI.todoExtract(snapshot.chatId, snapshot.payload, { signal: controller.signal })
        : await agentAPI.replySuggest(snapshot.chatId, snapshot.payload, { signal: controller.signal })
    if (!guard.isCurrent()) return
    if (!isRetrySnapshotCurrent(snapshot)) {
      throw Object.assign(new Error(t('runtime.changed')), { code: 'AGENT_PARAM_40001', reason: 'CONFIG_CHANGED' })
    }
    const data = agentData(response)
    const reading = verifyChatAiReadEvidence(data, snapshot)
    if (!reading.ok) {
      throw Object.assign(new Error('The response does not match the requested model or target'),
        { code: 'AGENT_MODEL_50202', reason: 'INVALID_RESPONSE' })
    }
    const parsed = targetMode === 'summary'
      ? parseSummaryResult(data)
      : targetMode === 'todos'
        ? parseTodoExtractResult(data)
        : parseReplySuggestResult(data)
    if (!parsed.ok) {
      status.value = 'error'
      errorKey.value = parsed.errorKey
      return
    }
    status.value = parsed.status
    result.value = { ...parsed, messageCount: reading.messageCount }
    if (parsed.status === 'ready' && (targetMode === 'summary' || targetMode === 'todos')) {
      const sourceKey = buildSyncSourceKey({ chatId: guard.chatId, mode: targetMode, result: parsed })
      const prior = workspace.getChatSyncRecord(sourceKey)
      if (prior?.sid) {
        syncState.value = { ...prior }
        if (targetMode === 'todos') {
          try {
            const fresh = agentData(await agentAPI.listTasks(prior.sid))?.tasks
            if (guard.isCurrent() && Array.isArray(fresh)) {
              workspace.syncSessionTasks(prior.sid, fresh)
              syncState.value = { ...prior, tasks: fresh.filter(item => item?.sourceKey === sourceKey) }
            }
          } catch (err) {
            if (guard.isCurrent() && (err?.response?.status === 404 || err?.code === 'AGENT_SESSION_40401')) {
              workspace.clearChatSyncRecordsForSession(prior.sid)
              syncState.value = null
            }
          }
        }
      }
    }
  } catch (error) {
    if (!guard.isCurrent() || isAbortError(error)) return
    status.value = 'error'
    errorDiagnostic.value = describeChatAiError(error)
    errorKey.value = errorDiagnostic.value.key
    retryNotBefore = errorDiagnostic.value.retryAfterSeconds == null ? 0 : Date.now() + errorDiagnostic.value.retryAfterSeconds * 1000
  } finally {
    if (abortController === controller) abortController = null
    if (seq === requestSeq) setBusy(null)
  }
}

// A retry is an explicit user click and the very same immutable payload. Closing
// the panel, changing account/chat/navigation/model invalidates the snapshot.
const trigger = (targetMode, options = {}) => performRequest(targetMode, options)
const retryRequest = () => {
  if (!canRetryRequest.value) return
  if (Date.now() < retryNotBefore) {
    errorDiagnostic.value = { ...errorDiagnostic.value,
      message: t('runtime.wait', { n: Math.ceil((retryNotBefore - Date.now()) / 1000) }) }
    return
  }
  return performRequest(lastRequest.value.mode, {}, lastRequest.value)
}

const textLabels = () => ({
  owner: t('chat.ai.ownerLabel'),
  dueAt: t('chat.ai.dueAtLabel'),
  summaryTitle: t('chat.ai.summaryTitle'),
  todosTitle: t('chat.ai.todosTitle'),
  summaryPromptLead: t('chat.ai.summaryPromptLead'),
  todosPromptLead: t('chat.ai.todosPromptLead'),
  sourcePrefix: t('chat.ai.sourceLabel'),
  fallbackChat: t('nav.messages')
})

const copyResult = async () => {
  if (!canCopyResult.value) return
  const text = mode.value === 'todos'
    ? formatTodosText(result.value.todos, textLabels())
    : mode.value === 'reply'
      ? result.value.suggestions.join('\n')
      : formatSummaryText(result.value)
  try {
    await copyToClipboard(text)
    ElMessage.success(t('chat.copied'))
  } catch {
    ElMessage.error(t('chat.copyFailed'))
  }
}

const syncToWorkbench = async () => {
  if (!canSyncResult.value || syncing.value || props.handoffBusy || !props.chat) return null
  const seq = requestSeq
  const guard = captureGuard(seq)
  if (!guard.owner) return null

  const labels = textLabels()
  const { title } = buildWorkbenchHandoff({
    mode: mode.value,
    chatName: props.chat.name,
    result: result.value,
    labels
  })
  const sourceKey = buildSyncSourceKey({ chatId: props.chat.id, mode: mode.value, result: result.value })
  const existing = syncState.value?.sourceKey === sourceKey
    ? syncState.value
    : workspace.getChatSyncRecord(sourceKey)

  syncErrorStep.value = null
  setSyncing(true)
  try {
    const outcome = await syncChatResultToWorkbench({
      chatId: props.chat.id,
      chatName: props.chat.name,
      mode: mode.value,
      title,
      result: result.value,
      labels,
      existing,
      ensureSyncSession: async payload => agentData(await agentAPI.ensureSyncSession({
        ...payload,
        entryMode: AGENT_OP.ASSISTANT_CHAT
      })),
      uploadAttachment: async (sid, file, opts) => agentData(await agentAPI.uploadAttachment(sid, file, opts)),
      createTasksFromItems: async (sid, payload) => agentData(await agentAPI.createTasksFromItems(sid, payload)),
      listTasks: async sid => agentData(await agentAPI.listTasks(sid))?.tasks || [],
      isCurrent: guard.isCurrent
    })
    if (outcome.aborted || !guard.isCurrent()) {
      // Preserve legally owned sid/attachment for the same owner so returning to this chat recovers without orphaning.
      if (agentOwnerId() === guard.owner && outcome.state?.sid) {
        workspace.setChatSyncRecord(outcome.state.sourceKey, outcome.state)
        if (Array.isArray(outcome.serverTasks)) {
          workspace.syncSessionTasks(outcome.state.sid, outcome.serverTasks)
        }
      }
      return null
    }
    if (outcome.state?.sid) {
      syncState.value = outcome.state
      workspace.setChatSyncRecord(outcome.state.sourceKey, outcome.state)
      if (Array.isArray(outcome.serverTasks)) {
        workspace.syncSessionTasks(outcome.state.sid, outcome.serverTasks)
      }
    }
    if (!outcome.ok) {
      syncErrorStep.value = outcome.step || 'session'
      return null
    }
    syncErrorStep.value = null
    ElMessage.success(t('chat.ai.syncSuccess'))
    return outcome.state
  } finally {
    if (seq === requestSeq) setSyncing(false)
  }
}

const openInWorkbench = async () => {
  if (!canSyncResult.value || syncing.value || props.handoffBusy || !props.chat) return
  const synced = isSynced.value ? syncState.value : await syncToWorkbench()
  if (!synced?.sid || !props.chat) return
  const { title, draftText } = buildWorkbenchHandoff({
    mode: mode.value,
    chatName: props.chat.name,
    result: result.value,
    labels: textLabels()
  })
  emit('handoff', {
    chat: props.chat,
    mode: mode.value,
    title,
    draftText,
    sid: synced.sid,
    attachmentId: synced.attachment?.id || null,
    attachmentName: synced.attachment?.fileName || '',
    taskCount: syncedTasks.value.length
  })
}

const patchSyncedTask = async (task, patch, { optimisticStatus = null } = {}) => {
  const sid = syncState.value?.sid
  const sourceKey = syncState.value?.sourceKey
  if (!sid || !sourceKey || !task?.id || isTaskBusy(task.id)) return false
  const seq = requestSeq
  const guard = captureGuard(seq)
  const lock = {}
  if (!guard.isCurrent() || workspace.claimTaskUpdate && !workspace.claimTaskUpdate(sid, task.id, lock, guard.owner)) return false
  const previous = syncedTasks.value.map(item => ({ ...item }))

  markTaskBusy(task.id, true)
  if (optimisticStatus) {
    const nextList = previous.map(item => item.id === task.id ? { ...item, status: optimisticStatus } : item)
    syncState.value = { ...syncState.value, tasks: nextList }
    workspace.setChatSyncRecord(sourceKey, syncState.value)
  }

  try {
    await agentAPI.updateTask(sid, task.id, patch)
    if (!guard.isCurrent()) return false
    const fresh = agentData(await agentAPI.listTasks(sid))?.tasks
    if (!guard.isCurrent()) return false
    if (!Array.isArray(fresh)) throw new Error('Invalid tasks readback')
    const scoped = fresh.filter(item => item?.sourceKey === sourceKey)
    syncState.value = { ...syncState.value, tasks: scoped }
    workspace.setChatSyncRecord(sourceKey, syncState.value)
    workspace.syncSessionTasks(sid, fresh)
    return true
  } catch {
    if (guard.isCurrent()) {
      syncState.value = { ...syncState.value, tasks: previous }
      workspace.setChatSyncRecord(sourceKey, syncState.value)
      ElMessage.error(t('chat.ai.taskUpdateFailed'))
    }
    return false
  } finally {
    workspace.releaseTaskUpdate?.(sid, task.id, lock, guard.owner)
    if (seq === requestSeq) markTaskBusy(task.id, false)
  }
}

const toggleTaskStatus = async (task, event) => {
  const nextStatus = task.status === 'done' ? 'pending' : 'done'
  const ok = await patchSyncedTask(task, { status: nextStatus }, { optimisticStatus: nextStatus })
  if (!ok && event?.target) {
    const latest = syncedTasks.value.find(item => item.id === task.id) || task
    event.target.checked = latest.status === 'done'
  }
}

const openScheduleEditor = (task) => {
  editingScheduleId.value = task.id
  scheduleInput.value = toDateTimeLocalInput(task.dueAt)
}

const confirmExistingSchedule = async (task) => {
  if (!isValidTaskDueAt(task.dueAt)) {
    openScheduleEditor(task)
    return
  }
  const ok = await patchSyncedTask(task, { dueAt: task.dueAt, scheduleConfirmed: true })
  if (ok) ElMessage.success(t('chat.ai.scheduleSaved'))
}

const saveSchedule = async (task) => {
  const iso = localInputToIsoInstant(scheduleInput.value)
  if (!iso) {
    ElMessage.error(t('chat.ai.invalidSchedule'))
    return
  }
  const ok = await patchSyncedTask(task, { dueAt: iso, scheduleConfirmed: true })
  if (ok) {
    closeScheduleEditor()
    ElMessage.success(t('chat.ai.scheduleSaved'))
  }
}

const clearSchedule = async (task) => {
  const ok = await patchSyncedTask(task, { dueAt: null, scheduleConfirmed: false })
  if (ok) {
    closeScheduleEditor()
    ElMessage.success(t('chat.ai.scheduleCleared'))
  }
}

defineExpose({ trigger, closePanel })
</script>

<style scoped>
.chat-ai-bar {
  flex-shrink: 0;
  border-bottom: 1px solid var(--nx-border-subtle);
  background: var(--nx-chat-pinned-bg, var(--nx-surface));
  padding: 10px 20px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  z-index: 15;
}

.chat-ai-bar-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.chat-ai-bar-title {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  flex-wrap: wrap;
}

.chat-ai-icon {
  font-size: 16px;
  color: var(--nx-chat-accent, var(--nx-text-strong));
}

.chat-ai-name {
  font-size: 12px;
  font-weight: 600;
  color: var(--nx-text-strong);
}

.chat-ai-private,
.chat-ai-synced-badge {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 10.5px;
  padding: 1px 7px;
  border-radius: 999px;
  border: 1px solid var(--nx-chat-pill-border, var(--nx-border));
  background: var(--nx-chat-pill-bg, var(--nx-surface-raised));
  color: var(--nx-text-secondary);
}

.chat-ai-synced-badge {
  border-color: var(--nx-chat-accent, var(--nx-border-hover));
  color: var(--nx-chat-accent, var(--nx-text-strong));
}

.chat-ai-synced-badge .material-symbols-outlined {
  font-size: 13px;
}

.chat-ai-bar-controls {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.chat-ai-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 4px 10px;
  border-radius: 999px;
  border: 1px solid var(--nx-chat-pill-border, var(--nx-border));
  background: var(--nx-chat-pill-bg, var(--nx-surface));
  color: var(--nx-text-primary);
  font-size: 11px;
  line-height: 1.4;
  cursor: pointer;
  transition: background-color 0.15s ease, border-color 0.15s ease;
}

.chat-ai-btn:hover:not(:disabled) {
  background: var(--nx-surface-hover);
  border-color: var(--nx-border-hover);
}

.chat-ai-btn--primary {
  border-color: var(--nx-chat-accent, var(--nx-primary));
  color: var(--nx-chat-accent, var(--nx-text-strong));
}

.chat-ai-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.chat-ai-btn .material-symbols-outlined {
  font-size: 14px;
}

.chat-ai-close {
  width: 24px;
  height: 24px;
  display: inline-grid;
  place-items: center;
  border: none;
  border-radius: 50%;
  background: transparent;
  color: var(--nx-text-secondary);
  cursor: pointer;
}

.chat-ai-close:hover {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

.chat-ai-close .material-symbols-outlined {
  font-size: 16px;
}

.chat-ai-loading {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 6px 0;
  color: var(--nx-text-strong);
}

.chat-ai-feedback {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--nx-text-secondary);
  flex-wrap: wrap;
}

.chat-ai-feedback--error {
  color: var(--nx-danger);
}

.chat-ai-feedback .material-symbols-outlined {
  font-size: 16px;
  flex-shrink: 0;
}

.chat-ai-inline-link {
  border: none;
  background: transparent;
  color: var(--nx-chat-accent, var(--nx-text-strong));
  font-size: 12px;
  font-weight: 500;
  text-decoration: underline;
  cursor: pointer;
  padding: 0 2px;
}

.chat-ai-body {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: 260px;
  overflow-y: auto;
}

.chat-ai-summary {
  font-size: 12px;
  line-height: 1.6;
  color: var(--nx-text-primary);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.chat-ai-sync-note {
  margin: 0;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11px;
  color: var(--nx-text-muted);
}

.chat-ai-sync-note .material-symbols-outlined {
  font-size: 14px;
}

.chat-ai-progress-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.chat-ai-progress-text {
  font-size: 11px;
  font-weight: 600;
  color: var(--nx-text-secondary);
  white-space: nowrap;
}

.chat-ai-progress-track {
  flex: 1;
  height: 5px;
  border-radius: 999px;
  background: var(--nx-surface-hover);
  overflow: hidden;
}

.chat-ai-progress-fill {
  height: 100%;
  border-radius: 999px;
  background: var(--nx-chat-accent, var(--nx-primary));
  transition: width 0.2s ease;
}

.chat-ai-todo-list,
.chat-ai-reply-list {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.chat-ai-todo-item {
  display: flex;
  align-items: flex-start;
  gap: 7px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--nx-text-primary);
}

.chat-ai-checkbox {
  margin-top: 3px;
  accent-color: var(--nx-chat-accent, var(--nx-primary));
  cursor: pointer;
  flex-shrink: 0;
}

.chat-ai-todo-index {
  color: var(--nx-text-muted);
  flex-shrink: 0;
}

.chat-ai-todo-main {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
  flex: 1;
}

.chat-ai-todo-task {
  overflow-wrap: anywhere;
}

.chat-ai-todo-task.is-done {
  text-decoration: line-through;
  color: var(--nx-text-muted);
}

.chat-ai-todo-meta-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.chat-ai-todo-meta {
  font-size: 11px;
  color: var(--nx-text-muted);
}

.chat-ai-sched-badge {
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 999px;
  border: 1px solid var(--nx-border);
  background: var(--nx-surface-raised);
  color: var(--nx-text-secondary);
}

.chat-ai-sched-badge.is-confirmed {
  border-color: var(--nx-chat-accent, var(--nx-primary));
  background: var(--nx-chat-accent-soft, var(--nx-surface-hover));
  color: var(--nx-chat-accent, var(--nx-text-strong));
}

.chat-ai-mini-btn {
  padding: 1px 7px;
  border-radius: 999px;
  border: 1px solid var(--nx-border);
  background: var(--nx-surface);
  color: var(--nx-text-secondary);
  font-size: 10.5px;
  line-height: 1.5;
  cursor: pointer;
}

.chat-ai-mini-btn:hover:not(:disabled) {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

.chat-ai-mini-btn--accent {
  border-color: var(--nx-chat-accent, var(--nx-primary));
  color: var(--nx-chat-accent, var(--nx-text-strong));
}

.chat-ai-mini-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.chat-ai-sched-editor {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin-top: 2px;
}

.chat-ai-sched-input {
  height: 26px;
  padding: 0 8px;
  border-radius: 6px;
  border: 1px solid var(--nx-border);
  background: var(--nx-surface);
  color: var(--nx-text-primary);
  font-size: 11px;
}

.chat-ai-reply-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 6px 10px;
  border-radius: 8px;
  border: 1px solid var(--nx-chat-pill-border, var(--nx-border));
  background: var(--nx-chat-pill-bg, var(--nx-surface));
}

.chat-ai-reply-text {
  font-size: 12px;
  line-height: 1.5;
  color: var(--nx-text-primary);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  min-width: 0;
  flex: 1;
}
</style>
