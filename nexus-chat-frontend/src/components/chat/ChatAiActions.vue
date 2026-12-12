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
          {{ mode === 'todos' ? 'checklist' : 'summarize' }}
        </span>
        <span class="chat-ai-name">{{ panelTitle }}</span>
        <span class="chat-ai-private">{{ $t('chat.ai.privateOnly') }}</span>
      </div>
      <div class="chat-ai-bar-controls">
        <button
          v-if="canActOnResult"
          type="button"
          class="chat-ai-btn"
          :disabled="Boolean(busy)"
          @click="copyResult"
        >
          <span class="material-symbols-outlined" aria-hidden="true">content_copy</span>
          <span>{{ $t('chat.ai.copyResult') }}</span>
        </button>
        <button
          v-if="canActOnResult"
          type="button"
          class="chat-ai-btn chat-ai-btn--primary"
          :disabled="Boolean(busy) || handoffBusy"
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

    <div v-if="busy" class="chat-ai-loading">
      <ParticleSphereLoader
        size="sm"
        :visible="Boolean(busy)"
        :active="Boolean(busy)"
        :aria-label="busy === 'todos' ? $t('chat.ai.loadingTodos') : $t('chat.ai.loadingSummary')"
      />
    </div>

    <div v-else-if="status === 'error'" class="chat-ai-feedback chat-ai-feedback--error" role="alert">
      <span class="material-symbols-outlined" aria-hidden="true">error_outline</span>
      <span>{{ $t(errorKey) }}</span>
    </div>

    <div v-else-if="status === 'empty'" class="chat-ai-feedback" role="status">
      <span class="material-symbols-outlined" aria-hidden="true">check_circle_outline</span>
      <span>{{ $t('chat.ai.emptyTodos') }}</span>
    </div>

    <div v-else-if="status === 'ready' && mode === 'summary' && result" class="chat-ai-body">
      <div class="chat-ai-summary">{{ result.summary }}</div>
    </div>

    <div v-else-if="status === 'ready' && mode === 'todos' && result" class="chat-ai-body">
      <ul class="chat-ai-todo-list">
        <li v-for="(item, idx) in result.todos" :key="idx" class="chat-ai-todo-item">
          <span class="chat-ai-todo-index">{{ idx + 1 }}.</span>
          <div class="chat-ai-todo-main">
            <span class="chat-ai-todo-task">{{ item.task }}</span>
            <span v-if="item.owner || item.dueAt" class="chat-ai-todo-meta">
              <template v-if="item.owner">{{ $t('chat.ai.ownerLabel') }}: {{ item.owner }}</template>
              <template v-if="item.owner && item.dueAt"> · </template>
              <template v-if="item.dueAt">{{ $t('chat.ai.dueAtLabel') }}: {{ item.dueAt }}</template>
            </span>
          </div>
        </li>
      </ul>
    </div>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { agentAPI, agentData, agentOwnerId } from '@/services/agentApi'
import { useUserStore } from '@/stores/user'
import ParticleSphereLoader from '@/components/common/ParticleSphereLoader.vue'
import {
  SUMMARY_REQUEST,
  TODO_EXTRACT_REQUEST,
  buildWorkbenchHandoff,
  copyToClipboard,
  formatSummaryText,
  formatTodosText,
  isAbortError,
  mapChatAiErrorKey,
  parseSummaryResult,
  parseTodoExtractResult
} from './chatAi.mjs'

const props = defineProps({
  chat: { type: Object, default: null },
  handoffBusy: { type: Boolean, default: false }
})

const emit = defineEmits(['handoff', 'update:busy'])
const { t } = useI18n()
const route = useRoute()
const userStore = useUserStore()

const open = ref(false)
const mode = ref(null)
const busy = ref(null)
const status = ref('idle')
const result = ref(null)
const errorKey = ref('')

let alive = true
let requestSeq = 0
let abortController = null

const panelTitle = computed(() =>
  mode.value === 'todos' ? t('chat.ai.todosTitle') : t('chat.ai.summaryTitle')
)

const canActOnResult = computed(() =>
  !busy.value && status.value === 'ready' && Boolean(result.value)
)

const setBusy = (next) => {
  busy.value = next
  emit('update:busy', Boolean(next))
}

const resetPanel = () => {
  requestSeq++
  if (abortController) {
    abortController.abort()
    abortController = null
  }
  setBusy(null)
  open.value = false
  mode.value = null
  status.value = 'idle'
  result.value = null
  errorKey.value = ''
}

const closePanel = () => {
  resetPanel()
}

watch(
  [
    () => props.chat?.id,
    () => userStore.currentUser?.id,
    () => userStore.token,
    () => route.fullPath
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

const trigger = async (targetMode) => {
  if (busy.value || !props.chat?.id || !userStore.isLoggedIn) return
  if (targetMode !== 'summary' && targetMode !== 'todos') return

  const owner = agentOwnerId()
  if (!owner) return
  const seq = ++requestSeq
  const chatId = props.chat.id
  const sessionRev = userStore.captureSession().revision
  const startPath = route.fullPath
  const controller = new AbortController()
  abortController = controller

  const isCurrent = () =>
    alive &&
    seq === requestSeq &&
    agentOwnerId() === owner &&
    userStore.captureSession().revision === sessionRev &&
    String(props.chat?.id) === String(chatId) &&
    route.fullPath === startPath

  open.value = true
  mode.value = targetMode
  status.value = 'loading'
  result.value = null
  errorKey.value = ''
  setBusy(targetMode)

  try {
    const response = targetMode === 'summary'
      ? await agentAPI.summarize(chatId, SUMMARY_REQUEST, { signal: controller.signal })
      : await agentAPI.todoExtract(chatId, TODO_EXTRACT_REQUEST, { signal: controller.signal })
    if (!isCurrent()) return
    const data = agentData(response)
    const parsed = targetMode === 'summary'
      ? parseSummaryResult(data)
      : parseTodoExtractResult(data)
    if (!parsed.ok) {
      status.value = 'error'
      errorKey.value = parsed.errorKey
      return
    }
    status.value = parsed.status
    result.value = parsed
  } catch (error) {
    if (!isCurrent() || isAbortError(error)) return
    status.value = 'error'
    errorKey.value = mapChatAiErrorKey(error)
  } finally {
    if (abortController === controller) abortController = null
    if (seq === requestSeq) setBusy(null)
  }
}

const textLabels = () => ({
  owner: t('chat.ai.ownerLabel'),
  dueAt: t('chat.ai.dueAtLabel'),
  summaryTitle: t('chat.ai.summaryTitle'),
  todosTitle: t('chat.ai.todosTitle'),
  summaryPromptLead: t('chat.ai.summaryPromptLead'),
  todosPromptLead: t('chat.ai.todosPromptLead'),
  fallbackChat: t('nav.messages')
})

const copyResult = async () => {
  if (!canActOnResult.value) return
  const text = mode.value === 'todos'
    ? formatTodosText(result.value.todos, textLabels())
    : formatSummaryText(result.value)
  try {
    await copyToClipboard(text)
    ElMessage.success(t('chat.copied'))
  } catch {
    ElMessage.error(t('chat.copyFailed'))
  }
}

const openInWorkbench = () => {
  if (!canActOnResult.value || props.handoffBusy || !props.chat) return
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
    draftText
  })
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

.chat-ai-private {
  font-size: 10.5px;
  padding: 1px 7px;
  border-radius: 999px;
  border: 1px solid var(--nx-chat-pill-border, var(--nx-border));
  background: var(--nx-chat-pill-bg, var(--nx-surface-raised));
  color: var(--nx-text-secondary);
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
}

.chat-ai-feedback--error {
  color: var(--nx-danger);
}

.chat-ai-feedback .material-symbols-outlined {
  font-size: 16px;
  flex-shrink: 0;
}

.chat-ai-body {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 220px;
  overflow-y: auto;
}

.chat-ai-summary {
  font-size: 12px;
  line-height: 1.6;
  color: var(--nx-text-primary);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.chat-ai-todo-list {
  margin: 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.chat-ai-todo-item {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--nx-text-primary);
}

.chat-ai-todo-index {
  color: var(--nx-text-muted);
  flex-shrink: 0;
}

.chat-ai-todo-main {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.chat-ai-todo-task {
  overflow-wrap: anywhere;
}

.chat-ai-todo-meta {
  font-size: 11px;
  color: var(--nx-text-muted);
}
</style>
