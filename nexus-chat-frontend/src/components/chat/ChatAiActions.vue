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
        <el-button v-if="summaryAnchorId != null && summaryRequest" :disabled="Boolean(busy) || syncing || handoffBusy" @click="reloadSummaryRun">读取持久 run</el-button>
        <span v-if="summaryAnchorId != null && status === 'error'" class="chat-ai-sync-note">新生成须回到原消息菜单重新选择并明确确认读取范围。</span>
        <el-button v-if="mode === 'unread-summary' && unreadSummary?.seal" :disabled="Boolean(busy) || syncing || handoffBusy" @click="reloadUnreadSummaryRun">只读重读本 run</el-button>
        <el-button v-if="mode === 'unread-summary' && unreadSummary && !['cancelled', 'unavailable'].includes(unreadSummary.phase)" @click="cancelUnreadSummary">取消本次未读摘要</el-button>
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

    <div v-if="mode === 'unread-summary'" class="chat-ai-body" aria-live="polite">
      <p class="chat-ai-sync-note">未读摘要：只消费服务端读取水位之后、当前明确同意 Scope 内的真实有界来源。不标读、不清未读、不发送 USER 或 AGENT 消息，也不自动发布到工作台。</p>
      <p v-if="summaryError" class="chat-ai-feedback chat-ai-feedback--error" role="alert">{{ summaryError }}</p>
      <p v-if="summaryReadState" class="chat-ai-sync-note" role="status">当前 owned 只读 GET：{{ summaryReadState.status === 'UNKNOWN' ? 'UNKNOWN，不能生成未读摘要' : `PROVEN · 水位 ${summaryReadState.state.readWatermark} · 准确未读 ${summaryReadState.state.unreadCount}` }}；只有原完整 delta barrier 后的真实 GET 可更新此读状态。</p>
      <p v-if="unreadSummary?.scopeReceipt" class="chat-ai-sync-note">明确同意的固定 run：{{ unreadSummary.scopeReceipt.runId }} · Scope {{ unreadSummary.scopeReceipt.scope.grantId }}。取消不自动删除已同意的读 Scope；它不是消息写授权。</p>
      <p v-if="summaryContext" class="chat-ai-sync-note">服务端 capture：#{{ summaryContext.anchor.messageId }} 至 #{{ summaryContext.through.messageId }} · capture 水位 {{ summaryContext.readCursor.readWatermark }}。此 cursor 不是当前未读数、delta covered 或摘要成功凭证。</p>
      <div v-if="busy && summaryWorking" class="chat-ai-summary">生成中（未 sealed／未核验）：{{ summaryWorking }}</div>
      <template v-if="summaryRun && status === 'ready'">
        <p class="chat-ai-sync-note">真实来源：#{{ summaryRun.range.anchor.messageId }}（序号 {{ summaryRun.range.anchor.sequenceNumber }}，{{ summaryRun.range.anchor.createdAt }}）至 #{{ summaryRun.range.through.messageId }}（序号 {{ summaryRun.range.through.sequenceNumber }}，{{ summaryRun.range.through.createdAt }}）· {{ summaryRun.sources.length }} 条 · 产物 {{ summaryRun.artifact.name }}</p>
        <details>
          <summary>跳转到实际读取的消息来源</summary>
          <div class="chat-ai-agent-actions">
            <el-button v-for="source in summaryRun.sources" :key="source.id" :disabled="Boolean(busy) || syncing || handoffBusy" @click="locateUnreadSummarySource(source.messageId)">消息 #{{ source.messageId }} · 序号 {{ source.sequenceNumber }}</el-button>
          </div>
        </details>
      </template>
    </div>

    <div v-if="summaryAnchorId != null" class="chat-ai-body" aria-live="polite">
      <p class="chat-ai-sync-note">从消息 #{{ summaryAnchorId }} 起总结（包含起点）；终点、序号、修订与时间由服务端重读。只生成私有产物，不发送消息，不清未读或推进读取水位。</p>
      <p v-if="summaryRequest" class="chat-ai-sync-note" role="status">持久 run：{{ summaryRequest.runId }} · {{ busy ? '生成／读取中' : status === 'ready' ? '完成' : status === 'error' ? '失败／不可用' : '等待' }}</p>
      <p v-if="summaryError" class="chat-ai-feedback chat-ai-feedback--error" role="alert">{{ summaryError }}</p>
      <p v-if="summaryReadState" class="chat-ai-sync-note" role="status">本次只读门禁已完成；{{ summaryReadState.status === 'UNKNOWN' ? 'UNKNOWN：仅读取明确所选消息 Scope，不宣称完整未读范围' : 'owned GET 为 PROVEN；读状态不是摘要区间或摘要完成凭证' }}。</p>
      <p v-if="summaryContext && !summaryRun" class="chat-ai-sync-note">服务端区间元数据：#{{ summaryContext.anchor.messageId }} 至 #{{ summaryContext.through.messageId }}；不是完成读取回执或摘要结果。</p>
      <div v-if="busy && summaryWorking" class="chat-ai-summary">生成中（未完成／未核验）：{{ summaryWorking }}</div>
      <template v-if="summaryRun && status === 'ready'">
        <p class="chat-ai-sync-note">真实来源区间：#{{ summaryRun.range.anchor.messageId }}（序号 {{ summaryRun.range.anchor.sequenceNumber }}，修订 {{ summaryRun.range.anchor.revision }}，{{ summaryRun.range.anchor.createdAt }}）至 #{{ summaryRun.range.through.messageId }}（序号 {{ summaryRun.range.through.sequenceNumber }}，修订 {{ summaryRun.range.through.revision }}，{{ summaryRun.range.through.createdAt }}）· {{ summaryRun.sources.length }} 条 · 产物 {{ summaryRun.artifact.name }}</p>
        <details>
          <summary>跳转到实际读取的消息来源</summary>
          <div class="chat-ai-agent-actions">
            <el-button v-for="source in summaryRun.sources" :key="source.id" :disabled="Boolean(busy) || syncing || handoffBusy" @click="locateSummarySource(source.messageId)">消息 #{{ source.messageId }} · 序号 {{ source.sequenceNumber }}</el-button>
          </div>
        </details>
      </template>
    </div>

    <div v-if="mode === 'agent-reply'" class="chat-ai-body" aria-live="polite">
      <p class="chat-ai-sync-note" role="status">{{ agentStatusText }}</p>
      <ParticleSphereLoader v-if="busy" size="sm" :visible="Boolean(busy)" :active="Boolean(busy)" :aria-label="agentStatusText" />
      <p v-if="agentError" class="chat-ai-feedback chat-ai-feedback--error" role="alert">{{ agentError }}</p>
      <template v-if="agentDraft">
        <p class="chat-ai-sync-note">服务端草稿 · @{{ agentDraft.actorId }} · 到期 {{ agentDraft.expiresAt }} UTC。生成不发送；正文不可作为确认请求重新提交。</p>
        <div class="chat-ai-summary">{{ agentDraft.content }}</div>
        <div class="chat-ai-agent-actions">
          <el-button :disabled="Boolean(busy)" @click="emit('prefillInput', agentDraft.content)">{{ $t('chat.ai.fillInput') }}（以用户身份编辑采纳）</el-button>
          <el-button type="primary" :disabled="!canConfirmAgentDraft" @click="confirmAgentDraft">{{ agentConfirmation?.status === 'failed' ? '重试发送为助手' : '发送为助手' }}</el-button>
        </div>
      </template>
    </div>

    <div v-else-if="busy || syncing" class="chat-ai-loading">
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

      <div v-if="mode === 'summary' || mode === 'unread-summary'" class="chat-ai-body">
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
        <div v-if="replyPublishState?.status === 'failed'" class="chat-ai-feedback chat-ai-feedback--error" role="alert">
          <span class="material-symbols-outlined" aria-hidden="true">error_outline</span>
          <span>{{ $t(replyPublishState.errorKey || 'chat.ai.errorFailed') }}</span>
        </div>
        <ul class="chat-ai-reply-list">
          <li v-for="(suggestion, idx) in result.suggestions" :key="idx" class="chat-ai-reply-item">
            <span class="chat-ai-reply-text">{{ suggestion }}</span>
            <button
              type="button"
              class="chat-ai-btn"
              :disabled="Boolean(busy) || syncing"
              @click="emit('prefillInput', suggestion)"
            >
              <span class="material-symbols-outlined" aria-hidden="true">edit_note</span>
              <span>{{ $t('chat.ai.fillInput') }}</span>
            </button>
            <button
              type="button"
              class="chat-ai-btn chat-ai-btn--primary"
              :disabled="isReplyPublishDisabled(suggestion)"
              @click="publishReply(suggestion)"
            >
              <span class="material-symbols-outlined" aria-hidden="true">send</span>
              <span>{{ replyPublishButtonLabel(suggestion) }}</span>
            </button>
          </li>
        </ul>
      </div>
    </template>
    <p v-if="!busy && !syncing && ['ready', 'empty'].includes(status) && result?.messageCount != null" class="chat-ai-sync-note" role="status">
      {{ t('runtime.readCount', { n: result.messageCount }) }}
    </p>
  </section>
  <el-dialog v-model="readScopeDialog" title="确认本次未读摘要的当前读取范围" width="min(560px,94vw)"
    append-to-body destroy-on-close :close-on-click-modal="false" @close="onReadScopeDialogClose">
    <template v-if="unreadSummary?.phase === 'awaiting-consent' && unreadSummary.binding">
      <p>当前聊天：{{ chat.name }}（{{ chat.type }} · #{{ unreadSummary.ticket.context.chatId }}）</p>
      <p>当前 owned 会话：{{ unreadSummary.ticket.context.sessionId }}</p>
      <p>真实 Scope target：{{ unreadSummary.binding.selection.targets[0].type }} #{{ unreadSummary.binding.selection.targets[0].id }}</p>
      <p>时间范围：[{{ unreadSummary.binding.selection.timeRange.fromInclusive ?? '无下界' }}, {{ unreadSummary.binding.selection.timeRange.toExclusive ?? '无上界' }}) · {{ unreadSummary.binding.selection.timeRange.timeZone }}</p>
      <p>当前 binding {{ unreadSummary.binding.bindingVersion }} · generation {{ unreadSummary.binding.sessionGeneration }} · 模型 {{ unreadSummary.provider.model }}</p>
      <p>确认仅授权以上当前读取范围；服务端返回唯一固定 run 后才开始本次私有未读摘要。不会改选择、标读、清未读或发送消息。</p>
    </template>
    <template #footer>
      <el-button @click="cancelUnreadSummary">取消（不发确认 POST）</el-button>
      <el-button type="primary" :disabled="unreadSummary?.phase !== 'awaiting-consent'" @click="confirmUnreadSummaryScope">确认当前范围并总结未读</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, inject, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { AGENT_OP, agentAPI, agentData, agentOwnerId, streamAgentChat, streamAgentMessageDraft } from '@/services/agentApi'
import { useUserStore } from '@/stores/user'
import { useChatStore } from '@/stores/chat'
import syncService from '@/services/syncService'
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
  parseAnchoredSummaryContextEvent,
  parseAnchoredSummaryRun,
  parseAnchoredSummaryArtifact,
  buildReplySuggestRequest,
  buildReplyPublishPayload,
  buildSyncSourceKey,
  buildWorkbenchHandoff,
  copyToClipboard,
  formatSummaryText,
  formatTaskDueAt,
  beginReplyPublishAttempt,
  agentMessageBindingKey,
  agentMessageReference,
  agentMessageScopeKey,
  beginAgentMessageConfirmation,
  buildAgentMessageConfirmation,
  isCurrentAgentDraftContext,
  isValidAgentMessageConfirmationResponse,
  parseAuthorizedAgentMessageDraft,
  formatTodosText,
  isAbortError,
  isTaskScheduleConfirmed,
  isValidTaskDueAt,
  isValidServerMessageId,
  isValidUserReplyPublishResponse,
  localInputToIsoInstant,
  parseReplySuggestResult,
  sameReplyPublishPayload,
  parseSummaryResult,
  resolveHandoffTargets,
  parseTodoExtractResult,
  summarizeTaskProgress,
  syncChatResultToWorkbench,
  toDateTimeLocalInput
} from './chatAi.mjs'

const props = defineProps({
  chat: { type: Object, default: null },
  messages: { type: Array, default: () => [] },
  replyToMessage: { type: Object, default: null },
  messageAuthorContext: { type: Object, default: null },
  ownedReadState: { type: Object, default: null },
  handoffBusy: { type: Boolean, default: false }
})

const emit = defineEmits(['handoff', 'update:busy', 'prefillInput', 'messagePublished', 'agentMessagePublished', 'locateSummarySource', 'ownedReadState', 'unreadSummaryActive'])
const { t } = useI18n({ useScope: 'local', messages: {
  en: { runtime: { retry: 'Retry this request', readCount: 'Actually read {n} messages from this chat.', changed: 'The chat or model settings changed. Start a new request.', wait: 'The provider asked to wait {n} seconds before retrying.' } },
  zh: { runtime: { retry: '重试本次请求', readCount: '本次实际读取当前聊天 {n} 条消息。', changed: '聊天或模型设置已改变，请重新发起请求。', wait: '服务商要求等待 {n} 秒后再重试。' } }
} })
const route = useRoute()
const userStore = useUserStore()
const chatStore = useChatStore()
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
const replyTargetMessageId = ref(null)
const replyPublishState = ref(null)
const agentRequest = ref(null), agentDraft = ref(null), agentConfirmation = ref(null), agentStatus = ref('idle'), agentError = ref('')
let agentStream = null, agentExpiryTimer = null
const summaryAnchorId = ref(null), summaryRequest = ref(null), summaryRun = ref(null), summaryError = ref('')
const summaryContext = ref(null), summaryWorking = ref(''), summaryMetadataInvalid = ref(false), summaryObservedReferences = ref(null)
const summaryReadState = ref(null) // A current owned read-only result, never a fabricated unread range/summary watermark.
let summaryStream = null
const unreadSummary = ref(null), readScopeDialog = ref(false)
const taskBusyIds = ref(new Set())
const editingScheduleId = ref(null)
const scheduleInput = ref('')

let alive = true
let requestSeq = 0
let abortController = null

const modeIcon = computed(() =>
  mode.value === 'todos' ? 'checklist' : ['reply', 'agent-reply'].includes(mode.value) ? 'quickreply' : 'summarize'
)

const panelTitle = computed(() => {
  if (mode.value === 'unread-summary') return '未读摘要'
  if (mode.value === 'agent-reply') return '助手回复草稿'
  if (mode.value === 'todos') return t('chat.ai.todosTitle')
  if (mode.value === 'reply') return t('chat.ai.replySuggestTitle')
  return t('chat.ai.summaryTitle')
})

const loadingAriaLabel = computed(() => {
  if (syncing.value) return t('chat.ai.syncWorkbench')
  if (busy.value === 'reply-publish') return t('chat.ai.publishingReply')
  if (busy.value === 'todos') return t('chat.ai.loadingTodos')
  if (busy.value === 'reply') return t('chat.ai.loadingReply')
  return t('chat.ai.loadingSummary')
})

const canCopyResult = computed(() =>
  !busy.value && status.value === 'ready' && Boolean(result.value)
)

const canSyncResult = computed(() =>
  canCopyResult.value && summaryAnchorId.value == null && (mode.value === 'summary' || mode.value === 'todos')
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
  replyTargetMessageId.value = null
  replyPublishState.value = null
  agentStream?.cancel(); agentStream = null
  if (agentExpiryTimer) clearTimeout(agentExpiryTimer)
  agentExpiryTimer = null
  agentRequest.value = null; agentDraft.value = null; agentConfirmation.value = null; agentStatus.value = 'idle'; agentError.value = ''
  summaryStream?.cancel(); summaryStream = null
  summaryAnchorId.value = null; summaryRequest.value = null; summaryRun.value = null; summaryError.value = ''; summaryReadState.value = null
  summaryContext.value = null; summaryWorking.value = ''; summaryMetadataInvalid.value = false; summaryObservedReferences.value = null
  unreadSummary.value = null; readScopeDialog.value = false; emit('unreadSummaryActive', false)
  taskBusyIds.value = new Set()
  closeScheduleEditor()
}

const closePanel = () => {
  resetPanel()
}

const newReplyClientMsgId = () => {
  try {
    if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID()
  } catch { /* use the local fallback below */ }
  return `reply-${Date.now()}-${Math.random().toString(16).slice(2)}`
}

const sameReplyDraft = suggestion => replyPublishState.value?.chatId != null
  && sameReplyPublishPayload(replyPublishState.value, {
    chatId: props.chat?.id,
    replyToMessageId: replyTargetMessageId.value,
    draft: suggestion,
    clientMsgId: replyPublishState.value.clientMsgId
  })

const isReplyPublishDisabled = suggestion => {
  if (!props.chat?.id || !replyTargetMessageId.value || !result.value || busy.value || syncing.value) return true
  if (!sameReplyDraft(suggestion)) return false
  return replyPublishState.value.status === 'publishing' || replyPublishState.value.status === 'published'
}

const replyPublishButtonLabel = suggestion => {
  if (sameReplyDraft(suggestion) && replyPublishState.value.status === 'publishing') return t('chat.ai.publishingReply')
  if (sameReplyDraft(suggestion) && replyPublishState.value.status === 'published') return t('chat.ai.replyPublishedAsUser')
  if (sameReplyDraft(suggestion) && replyPublishState.value.status === 'failed') return t('chat.ai.retryReplyPublish')
  return t('chat.ai.sendAsUser')
}

const publishReply = async (suggestion) => {
  if (isReplyPublishDisabled(suggestion) || !props.chat?.id || !replyTargetMessageId.value) return
  const seq = requestSeq
  const guard = captureGuard(seq)
  if (!guard.owner || !guard.isCurrent()) return

  const previous = sameReplyDraft(suggestion) ? replyPublishState.value : null
  const attempt = beginReplyPublishAttempt(previous, {
    chatId: guard.chatId,
    draft: suggestion,
    replyToMessageId: replyTargetMessageId.value,
    clientMsgId: previous?.clientMsgId || newReplyClientMsgId()
  })
  if (!attempt.accepted) return
  const state = attempt.state
  const payload = buildReplyPublishPayload(state)
  if (!payload) return
  const controller = new AbortController()
  abortController = controller
  replyPublishState.value = state
  setBusy('reply-publish')

  try {
    const response = await agentAPI.replyPublish(guard.chatId, payload, {
      signal: controller.signal,
      ...(guard.token ? { headers: { Authorization: `Bearer ${guard.token}` } } : {})
    })
    if (!guard.isCurrent()) return
    const data = agentData(response)
    const message = data?.message
    if (!isValidUserReplyPublishResponse(data, state, guard.owner)) {
      throw Object.assign(new Error('Reply publish response did not satisfy the USER contract'), { code: 'REPLY_PUBLISH_INVALID' })
    }
    emit('messagePublished', {
      chatId: guard.chatId,
      clientMsgId: state.clientMsgId,
      replyToMessageId: state.replyToMessageId,
      message
    })
    replyPublishState.value = { ...state, status: 'published', errorKey: null }
    ElMessage.success(t('chat.ai.replyPublishedAsUser'))
    // The user action is complete; reset aborts stale callbacks and closes the private panel.
    resetPanel()
  } catch (error) {
    if (!guard.isCurrent() || isAbortError(error)) return
    replyPublishState.value = {
      ...state,
      status: 'failed',
      errorKey: error?.code === 'REPLY_PUBLISH_INVALID' ? 'chat.ai.errorInvalidPublish' : mapChatAiErrorKey(error)
    }
  } finally {
    if (abortController === controller) abortController = null
    if (seq === requestSeq) setBusy(null)
  }
}

const currentAgentContext = (sourceMessageId, replyToMessageId) => {
  const info = props.messageAuthorContext, binding = info?.binding, owner = agentOwnerId()
  const bindingKey = agentMessageBindingKey(binding)
  const scopeKey = agentMessageScopeKey({ bindingVersion: workspace.bindingVersion,
    sessionGeneration: workspace.sessionGeneration, selection: workspace.scopeSelection })
  const source = agentMessageReference(props.messages, sourceMessageId, props.chat?.id)
  const reply = agentMessageReference(props.messages, replyToMessageId, props.chat?.id)
  if (!owner || !bindingKey || !scopeKey || !source || !reply
      || binding.sessionId !== agent.sessionId || binding.sessionId !== workspace.sessionId
      || String(binding.ownerUserId) !== owner || String(binding.targetChatId) !== String(props.chat?.id)
      || !info.agents?.some(actor => actor.id === binding.agentId)
      || !info.providers?.some(channel => channel.id === binding.providerId && channel.defaultModel === binding.modelName)) return null
  return { owner, accountRevision: userStore.captureSession().revision, sessionId: binding.sessionId,
    chatId: String(binding.targetChatId), actorId: binding.agentId, bindingKey, scopeKey,
    sourceKey: source.key, replyKey: reply.key, replySelectionKey: String(props.replyToMessage?.id ?? '') }
}
const agentStatusText = computed(() => ({ generating: '生成中：只生成持久草稿，不发送消息。',
  draft: '草稿就绪：等待一次明确的“发送为助手”。', sending: '正在确认发送；不再接受重复点击。',
  sent: '已收到服务端助手消息确认。', failed: '失败：没有推定发送成功。重试确认会复用原请求 key。',
  invalid: '旧草稿已不可发送，请重新明确选择并生成。' }[agentStatus.value] || '尚未生成助手草稿。'))
const canConfirmAgentDraft = computed(() => Boolean(mode.value === 'agent-reply' && agentDraft.value && ['draft', 'failed'].includes(agentStatus.value)
  && !busy.value && !syncing.value && !props.handoffBusy
  && isCurrentAgentDraftContext(agentDraft.value,
    currentAgentContext(agentDraft.value.sourceMessageId, agentDraft.value.replyToMessageId))))
function invalidateAgentDraft() {
  if (mode.value !== 'agent-reply' || agentStatus.value === 'invalid') return
  ++requestSeq; agentStream?.cancel(); agentStream = null
  abortController?.abort(); abortController = null
  if (agentExpiryTimer) clearTimeout(agentExpiryTimer)
  agentExpiryTimer = null; setBusy(null); agentStatus.value = 'invalid'
  agentError.value = '账号、会话、绑定、目标、引用或有效期已变化；此草稿不可发送。'
}
watch(() => {
  const request = agentRequest.value
  return request ? JSON.stringify(currentAgentContext(request.sourceMessageId, request.replyToMessageId)) : null
}, next => {
  if (agentRequest.value && next !== JSON.stringify(agentRequest.value.context)) invalidateAgentDraft()
}, { flush: 'sync' })
function agentGuard(seq, request) {
  const guard = captureGuard(seq)
  return { ...guard, isCurrent: () => guard.isCurrent() && request === agentRequest.value
    && JSON.stringify(currentAgentContext(request.sourceMessageId, request.replyToMessageId)) === JSON.stringify(request.context) }
}
async function requireLiveAgentContext(request, guard, config) {
  const session = agentData(await agentAPI.getSession(request.context.sessionId, config))
  if (!guard.isCurrent()) return false
  const authors = agentData(await agentAPI.getMessageAuthor(request.context.sessionId, config))
  if (!guard.isCurrent()) return false
  const channels = agentData(await agentAPI.messageAuthorProviders(config))
  if (!guard.isCurrent()) return false
  if (session?.sessionId !== request.context.sessionId || String(session.boundChatId) !== request.context.chatId
      || agentMessageScopeKey(session.scope) !== request.context.scopeKey
      || agentMessageBindingKey(authors?.binding) !== request.context.bindingKey
      || !authors?.agents?.some(actor => actor.id === request.context.actorId)
      || !Array.isArray(channels) || !channels.some(channel => channel?.purpose === 'chat'
        && channel.id === authors.binding.providerId && channel.defaultModel === authors.binding.modelName)) {
    throw Object.assign(new Error('Agent draft context changed'), { code: 'AGENT_DRAFT_STALE' })
  }
  return true
}
const triggerAgentDraft = async ({ actorId, sourceMessageId, replyToMessageId } = {}) => {
  if (busy.value || syncing.value || props.handoffBusy || !userStore.isLoggedIn) return
  const context = currentAgentContext(sourceMessageId, replyToMessageId)
  if (!context || context.actorId !== actorId || workspace.scopeConfirmed !== true) return
  resetPanel()
  const request = { context, runId: `run_${newReplyClientMsgId()}`, sourceMessageId: Number(sourceMessageId), replyToMessageId: Number(replyToMessageId) }
  agentRequest.value = request; mode.value = 'agent-reply'; open.value = true; agentStatus.value = 'generating'
  const seq = ++requestSeq, guard = agentGuard(seq, request), controller = new AbortController()
  const config = { token: guard.token, signal: controller.signal }; abortController = controller; setBusy('agent-generation')
  let stream = null
  try {
    if (!await requireLiveAgentContext(request, guard, config) || !guard.isCurrent()) return
    const scope = workspace.takeScope(true) // Spend only this explicit generation's local confirmation, not a write grant.
    let finished = false, failure = null
    stream = streamAgentMessageDraft(context.sessionId, {
      input: '为明确选中的真实消息生成助手回复草稿，不要发送消息。', runId: request.runId,
      expectedBindingVersion: scope.expectedBindingVersion, scopeConfirmed: scope.scopeConfirmed,
      sourceMessageId: request.sourceMessageId, replyToMessageId: request.replyToMessageId
    }, {
      onDone: data => { if (guard.isCurrent()) finished = data.finishReason === 'stop' && (!data.runId || data.runId === request.runId) },
      onError: error => { if (guard.isCurrent()) failure = error },
      onTransportError: error => { if (guard.isCurrent()) failure = error }
    }, config)
    agentStream = stream
    await stream.done
    if (!guard.isCurrent()) return
    if (!finished || failure) throw failure || new Error('Persistent agent run is not complete')
    const data = agentData(await agentAPI.resolveMessageDraft(context.sessionId, request.runId, config))
    if (!guard.isCurrent()) return
    const draft = parseAuthorizedAgentMessageDraft(data, { ...context, runId: request.runId,
      sourceMessageId: request.sourceMessageId, replyToMessageId: request.replyToMessageId })
    if (!draft) throw Object.assign(new Error('No canonical authorized draft'), { code: 'AGENT_DRAFT_INVALID' })
    agentDraft.value = draft; agentStatus.value = 'draft'
    agentExpiryTimer = setTimeout(() => { if (agentDraft.value === draft) invalidateAgentDraft() }, Math.max(0, draft.expiresAtMs - Date.now()))
  } catch (error) {
    if (!guard.isCurrent() || isAbortError(error)) return
    if (error?.code === 'AGENT_DRAFT_STALE') invalidateAgentDraft()
    else { agentStatus.value = 'failed'; agentError.value = error?.code === 'AGENT_DRAFT_INVALID'
      ? '服务端没有返回真实授权 UUID 与 canonical 草稿，不能发送。' : t(mapChatAiErrorKey(error)) }
  } finally {
    if (agentStream === stream) agentStream = null
    if (abortController === controller) abortController = null
    if (seq === requestSeq) setBusy(null)
  }
}
const confirmAgentDraft = async () => {
  const draft = agentDraft.value, request = agentRequest.value
  if (!request || !draft || !canConfirmAgentDraft.value) return
  if (!isCurrentAgentDraftContext(draft, currentAgentContext(draft.sourceMessageId, draft.replyToMessageId))) { invalidateAgentDraft(); return }
  const state = beginAgentMessageConfirmation(agentConfirmation.value, draft, agentConfirmation.value?.clientMsgId || newReplyClientMsgId())
  const payload = buildAgentMessageConfirmation(state)
  if (!state || !payload) return
  const seq = requestSeq, guard = agentGuard(seq, request), controller = new AbortController()
  if (!guard.isCurrent()) return
  const config = { token: guard.token, signal: controller.signal }
  abortController = controller; agentConfirmation.value = state; agentStatus.value = 'sending'; agentError.value = ''; setBusy('agent-confirmation')
  try {
    if (!await requireLiveAgentContext(request, guard, config) || !guard.isCurrent()) return
    if (!isCurrentAgentDraftContext(draft, currentAgentContext(draft.sourceMessageId, draft.replyToMessageId))) { invalidateAgentDraft(); return }
    const data = agentData(await agentAPI.confirmMessageDraft(draft.sessionId, draft.runId, payload, config))
    if (!guard.isCurrent()) return
    if (!isValidAgentMessageConfirmationResponse(data, state)) throw Object.assign(new Error('Invalid typed confirmation'), { code: 'AGENT_CONFIRMATION_INVALID' })
    agentConfirmation.value = { ...state, status: 'published' }; agentStatus.value = 'sent'
    if (agentExpiryTimer) clearTimeout(agentExpiryTimer)
    agentExpiryTimer = null
    emit('agentMessagePublished', { ...data, confirmation: agentConfirmation.value })
  } catch (error) {
    if (!guard.isCurrent() || isAbortError(error)) return
    if (error?.code === 'AGENT_DRAFT_STALE') invalidateAgentDraft()
    else {
      agentConfirmation.value = { ...state, status: 'failed' }; agentStatus.value = 'failed'
      agentError.value = error?.code === 'AGENT_CONFIRMATION_INVALID'
        ? '服务端回执不满足真实助手消息契约；未推定成功，重试复用原 key。' : t(mapChatAiErrorKey(error))
    }
  } finally {
    if (abortController === controller) abortController = null
    if (seq === requestSeq) setBusy(null)
  }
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
  const session = userStore.captureSession()
  const sessionRev = session.revision
  const startPath = route.fullPath, navigation = navigationGeneration.value
  return {
    owner,
    token: session.token,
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

// B2 local snapshots are invalidation keys only; parsing/request contracts come from chatAi.mjs.
const currentSummaryContext = (anchorMessageId, runId = null) => buildAnchoredSummaryContext({
  owner: agentOwnerId(), accountRevision: userStore.captureSession().revision,
  sessionId: agent.sessionId, workspaceSessionId: workspace.sessionId, chat: props.chat,
  scope: { bindingVersion: workspace.bindingVersion, sessionGeneration: workspace.sessionGeneration, selection: workspace.scopeSelection },
  anchor: summaryAnchorReference(props.messages, anchorMessageId, props.chat?.id), providerId: agent.activeProviderId, runId
})
const currentSummaryGestureKey = () => {
  const owner = canonicalSummaryMessageId(userStore.currentUser?.id), chatId = canonicalSummaryMessageId(props.chat?.id)
  const account = userStore.captureSession(), sid = agent.sessionId
  const scopeKey = agentMessageScopeKey({ bindingVersion: workspace.bindingVersion,
    sessionGeneration: workspace.sessionGeneration, selection: workspace.scopeSelection })
  if (!userStore.isLoggedIn || owner == null || chatId == null || !scopeKey
      || typeof sid !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(sid) || sid !== workspace.sessionId
      || !Number.isSafeInteger(account.revision) || account.revision < 0) return null
  return JSON.stringify([owner, account.revision, sid, chatId, scopeKey, navigationGeneration.value])
}
const captureSummaryReferences = () => Object.freeze(Object.fromEntries(props.messages.flatMap(row => {
  const ref = summaryAnchorReference(props.messages, row?.id, props.chat?.id)
  return ref ? [[ref.id, Object.freeze({ id: ref.id, key: ref.key, sequenceNumber: row.sequenceNumber })]] : []
})))
const rememberSummaryReferences = request => {
  // Add newly loaded rows without replacing any prior reference key; observing a row cannot legitimize its later edits.
  summaryObservedReferences.value = Object.freeze({ ...captureSummaryReferences(), ...request.references, ...summaryObservedReferences.value })
}
const summaryReferencesCurrent = (request, metadata = summaryContext.value, sources = summaryRun.value?.sources) => {
  const captured = { ...request.references, ...summaryObservedReferences.value }
  const refs = sources ?? (metadata ? [metadata.anchor, metadata.through] : [{ messageId: request.anchorMessageId }])
  const ids = new Set(refs.map(ref => ref.messageId))
  if (metadata) for (const ref of Object.values(captured)) {
    const seq = ref.sequenceNumber
    if (Number.isSafeInteger(seq) && (seq > metadata.anchor.sequenceNumber || seq === metadata.anchor.sequenceNumber && ref.id >= metadata.anchor.messageId)
        && (seq < metadata.through.sequenceNumber || seq === metadata.through.sequenceNumber && ref.id <= metadata.through.messageId)) ids.add(ref.id)
  }
  return [...ids].every(id => {
    const baseline = captured[id], rows = props.messages.filter(row => canonicalSummaryMessageId(row?.id) === id)
    if (!baseline && rows.length === 0) return true // Unloaded refs remain the owned GET's responsibility, never invented locally.
    const current = summaryAnchorReference(props.messages, id, request.context.chatId), server = refs.find(ref => ref.messageId === id), row = rows[0]
    return current != null && (!baseline || baseline.key === current.key)
      && (server?.revision == null || !Number.isSafeInteger(row.revision) || row.revision === server.revision)
      && (server?.sequenceNumber == null || !Number.isSafeInteger(row.sequenceNumber) || row.sequenceNumber === server.sequenceNumber)
  })
}
const summaryGuard = (seq, request) => {
  const guard = captureGuard(seq)
  const matchesContext = () => {
    const account = userStore.captureSession()
    return guard.isCurrent() && request === summaryRequest.value && Boolean(request.token)
      && account.token === request.token && account.storedToken === request.token && account.storedUser === request.account.storedUser
      && String(account.owner) === request.context.owner && account.revision === request.account.revision
      && request.invalidation.contextKey === currentSummaryGestureKey()
      && isCurrentAnchoredSummaryContext(request.context, currentSummaryContext(request.anchorMessageId, request.runId))
      && summaryReferencesCurrent(request)
  }
  return { ...guard, token: request.token, matchesContext, isCurrent: () => {
    const current = matchesContext()
    // A stale old callback must not cancel a newer manual read; an observed change of THIS request cannot later revive.
    if (!current && seq === requestSeq && request === summaryRequest.value) invalidateAnchoredSummary()
    return current
  } }
}
function invalidateAnchoredSummary() {
  if (summaryAnchorId.value == null) return
  ++requestSeq; summaryStream?.cancel(); summaryStream = null; abortController?.abort(); abortController = null
  summaryRequest.value = null; summaryContext.value = null; summaryWorking.value = ''; summaryObservedReferences.value = null; summaryReadState.value = null
  result.value = null; summaryRun.value = null; status.value = 'error'; setBusy(null)
  summaryError.value = '账号、会话、聊天、Scope、provider 或消息引用已变化／撤权；旧总结不可恢复，请回原菜单重新选择并确认范围。'
  errorKey.value = 'chat.ai.errorInvalidRequest'
}
watch(() => summaryRequest.value ? summaryGuard(requestSeq, summaryRequest.value).matchesContext() : true,
  current => { if (!current && summaryRequest.value) invalidateAnchoredSummary() }, { flush: 'sync' })
watch(() => props.messages, () => {
  const request = summaryRequest.value
  if (!request) return
  if (!summaryGuard(requestSeq, request).matchesContext()) invalidateAnchoredSummary()
  else rememberSummaryReferences(request)
}, { deep: true, flush: 'sync' })
async function awaitSummaryReadState(request, guard) {
  const assertCurrent = () => {
    if (guard.signal?.aborted || !guard.isCurrent()) throw Object.assign(new Error('Selected summary context changed'), { code: 'SUMMARY_CONTEXT' })
  }
  assertCurrent()
  const result = await chatStore.syncChatReadState(request.context.chatId, { signal: guard.signal, assertCurrent })
  assertCurrent()
  if (!['CURRENT', 'UNKNOWN'].includes(result?.status) || result.mode !== 'REFRESH' ||
      String(result.receipt?.owner) !== request.context.owner || !syncService.isDeltaSyncReceiptCurrent({ userStore }, result.receipt) ||
      (result.state?.chatId != null && String(result.state.chatId) !== request.context.chatId)) {
    throw Object.assign(new Error('Owned read-only completion unavailable'), { code: 'SUMMARY_CONTEXT' })
  }
  // UNKNOWN still permits this explicit selected-message Scope. It never supplies a whole unread range.
  summaryReadState.value = result
  emit('ownedReadState', { chatId: request.context.chatId, result })
  return result
}
async function readCurrentSummaryScope(request, guard, config) {
  if (!guard.isCurrent()) return null
  const session = agentData(await agentAPI.getSession(request.context.sessionId, config))
  if (!guard.isCurrent()) return null
  if (session?.sessionId !== request.context.sessionId || session.boundChatId != null && String(session.boundChatId) !== request.context.chatId
      || agentMessageScopeKey(session.scope) !== request.context.scopeKey) throw Object.assign(new Error('Owned session changed'), { code: 'SUMMARY_CONTEXT' })
  const scope = agentData(await agentAPI.getScope(request.context.sessionId, config))
  if (!guard.isCurrent()) return null
  if (agentMessageScopeKey(scope) !== request.context.scopeKey) throw Object.assign(new Error('Current Scope changed'), { code: 'SUMMARY_CONTEXT' })
  return scope
}
async function readAnchoredSummaryRun(request, guard) {
  if (!guard.isCurrent()) return null
  if (summaryMetadataInvalid.value) throw Object.assign(new Error('Invalid or duplicate summary metadata'), { code: 'SUMMARY_INVALID' })
  await awaitSummaryReadState(request, guard)
  if (!guard.isCurrent()) return null
  const config = { token: request.token, signal: guard.signal }
  if (!await readCurrentSummaryScope(request, guard, config)) return null
  const data = agentData(await agentAPI.listRuns(request.context.sessionId, config))
  if (!guard.isCurrent()) return null
  const runs = data?.runs
  if (!Array.isArray(runs)) throw Object.assign(new Error('Invalid durable run list'), { code: 'SUMMARY_INVALID' })
  const records = runs.filter(run => run?.runId === request.runId)
  if (records.length === 1 && records[0].scopeState === 'unavailable') throw Object.assign(new Error('Owned run Scope revoked'), { code: 'SUMMARY_CONTEXT' })
  const parsed = records.length === 1 ? parseAnchoredSummaryRun(records[0], request.context, summaryContext.value) : null
  if (!parsed) throw Object.assign(new Error('No complete owned summary run'), { code: 'SUMMARY_INVALID' })
  if (!summaryReferencesCurrent(request, parsed.summaryContext, parsed.sources)) throw Object.assign(new Error('Message references changed'), { code: 'SUMMARY_CONTEXT' })
  const owned = await agentAPI.getRunArtifact(request.context.sessionId, request.runId, parsed.artifact.id, config)
  if (!guard.isCurrent()) return null
  if (!owned?.artifact || typeof owned.artifact !== 'object') throw Object.assign(new Error('Owned artifact unavailable'), { code: 'SUMMARY_INVALID' })
  // Java /runs returns artifact and summaryContext as sibling fields. Join ONLY this fresh same-run projection; never repair an explicit bad artifact context.
  const artifact = Object.hasOwn(owned.artifact, 'summaryContext') ? owned.artifact : { ...owned.artifact, summaryContext: owned.summaryContext }
  const verified = parseAnchoredSummaryArtifact(artifact, owned.run, request.context, parsed.summaryContext)
  if (!verified || JSON.stringify(verified) !== JSON.stringify(parsed)) throw Object.assign(new Error('Owned run/artifact disagree'), { code: 'SUMMARY_INVALID' })
  if (!await readCurrentSummaryScope(request, guard, config) || !guard.isCurrent()) return null
  if (!summaryReferencesCurrent(request, verified.summaryContext, verified.sources)) throw Object.assign(new Error('Message references changed'), { code: 'SUMMARY_CONTEXT' })
  rememberSummaryReferences(request); summaryContext.value = verified.summaryContext
  if (!guard.isCurrent()) return null
  summaryRun.value = verified
  if (!guard.isCurrent()) return null
  result.value = verified; status.value = 'ready'; summaryWorking.value = ''; summaryError.value = ''; errorKey.value = ''
  return verified
}
function anchoredSummaryFailure(error) {
  const code = error?.response?.data?.code || error?.code || '', httpStatus = error?.response?.status ?? error?.status
  if (summaryRequest.value && (code === 'SUMMARY_CONTEXT' || /AUTH|SCOPE/.test(code) || [401, 403].includes(httpStatus))) { invalidateAnchoredSummary(); return }
  ++requestSeq; summaryStream?.cancel(); summaryStream = null; abortController?.abort(); abortController = null; setBusy(null)
  status.value = 'error'; result.value = null; summaryRun.value = null; summaryWorking.value = ''; errorKey.value = mapChatAiErrorKey(error)
  summaryError.value = code === 'SUMMARY_CONTEXT' ? '请先在原读取范围面板加载当前 owned 会话，只选择本聊天并明确确认；不会自动创建会话或扩大范围。'
    : code === 'SUMMARY_INVALID' ? '没有完整且当前授权的真实区间产物；元数据／delta 不算成功。可手动重读本 run，或回原菜单明确选择新批。'
      : `${t(errorKey.value)} 原消息、未读与读取水位不变；不会自动重跑、轮询或恢复旧结果。`
}
const triggerSummaryFrom = async (selection = {}) => {
  const { anchorMessageId, invalidation } = selection ?? {}, anchor = summaryAnchorReference(props.messages, anchorMessageId, props.chat?.id)
  if (busy.value || syncing.value || props.handoffBusy || agent.streaming || !userStore.isLoggedIn
      || !anchor || Object.keys(selection).length !== 2 || !invalidation || Object.keys(invalidation).length !== 2
      || invalidation.contextKey !== currentSummaryGestureKey() || invalidation.anchorKey !== anchor.key) return
  const account = Object.freeze({ ...userStore.captureSession() }), runId = `run_${newReplyClientMsgId()}`
  const context = currentSummaryContext(anchor.id, runId)
  resetPanel(); summaryAnchorId.value = anchor.id; mode.value = 'summary'; open.value = true
  if (!context || !account.token || account.storedToken !== account.token || String(account.owner) !== context.owner || workspace.scopeConfirmed !== true) {
    anchoredSummaryFailure(Object.assign(new Error('Confirm current owned Scope/account'), { code: 'SUMMARY_CONTEXT' })); return
  }
  const request = Object.freeze({ context, anchorMessageId: anchor.id, runId, account, token: account.token,
    invalidation: Object.freeze({ ...invalidation }), references: captureSummaryReferences() })
  summaryRequest.value = request; status.value = 'loading'
  const seq = ++requestSeq, controller = new AbortController(), guard = { ...summaryGuard(seq, request), signal: controller.signal }
  const config = { token: request.token, signal: controller.signal }
  abortController = controller; setBusy('summary'); let stream = null, finished = false, failure = null
  const fail = error => {
    if (!guard.isCurrent() || failure) return
    failure = error; stream?.cancel(); anchoredSummaryFailure(error)
  }
  try {
    await awaitSummaryReadState(request, guard)
    if (!guard.isCurrent() || !await readCurrentSummaryScope(request, guard, config) || !guard.isCurrent()) return
    const scope = workspace.takeScope(true) // Only this explicit original confirmation; no session/Scope mutation or write grant.
    const payload = buildAnchoredSummaryRequest(context, scope)
    if (!payload) throw Object.assign(new Error('Invalid anchored summary request'), { code: 'SUMMARY_CONTEXT' })
    stream = streamAgentChat(context.sessionId, payload, {
      onEvent: frame => {
        if (!guard.isCurrent() || failure || frame.name !== 'summary_context') return
        const metadata = parseAnchoredSummaryContextEvent(frame, request.context, summaryContext.value)
        if (!metadata) { summaryMetadataInvalid.value = true; fail(Object.assign(new Error('Invalid or duplicate summary_context'), { code: 'SUMMARY_INVALID' })); return }
        if (!summaryReferencesCurrent(request, metadata)) { fail(Object.assign(new Error('Message references changed'), { code: 'SUMMARY_CONTEXT' })); return }
        rememberSummaryReferences(request); summaryContext.value = metadata // Metadata only: never result/status ready or a completed read receipt.
      },
      onDelta: data => { if (guard.isCurrent() && !failure && typeof data.text === 'string') summaryWorking.value += data.text },
      onDone: data => {
        if (!guard.isCurrent() || failure) return
        finished = summaryContext.value != null && data.runId === request.runId && data.finishReason === 'stop'
        if (!finished) fail(Object.assign(new Error('Unfinished anchored summary'), { code: 'SUMMARY_INVALID' }))
      },
      onError: fail, onTransportError: fail,
      onClose: data => { if (guard.isCurrent() && !failure && (!data.completed || data.cancelled)) fail(Object.assign(new Error('Summary stream interrupted'), { code: 'SUMMARY_INVALID' })) }
    }, config)
    summaryStream = stream
    if (!guard.isCurrent()) { stream.cancel(); if (summaryStream === stream) summaryStream = null; return }
    await stream.done
    if (!guard.isCurrent()) return
    if (!finished || failure) throw failure || Object.assign(new Error('Summary run interrupted'), { code: 'SUMMARY_INVALID' })
    await readAnchoredSummaryRun(request, guard) // Success only after SSE completion AND fresh owned run/artifact/Scope reads.
  } catch (error) {
    if (guard.isCurrent()) { if (isAbortError(error)) invalidateAnchoredSummary(); else anchoredSummaryFailure(error) }
  } finally {
    if (summaryStream === stream) summaryStream = null
    if (abortController === controller) abortController = null
    if (seq === requestSeq) setBusy(null)
  }
}
async function reloadSummaryRun() {
  const request = summaryRequest.value
  if (!request || busy.value || syncing.value || props.handoffBusy || agent.streaming) return null
  const seq = ++requestSeq, controller = new AbortController(), guard = { ...summaryGuard(seq, request), signal: controller.signal }
  if (!guard.isCurrent()) { invalidateAnchoredSummary(); return null }
  abortController = controller; result.value = null; summaryRun.value = null; status.value = 'loading'; setBusy('summary-read')
  try { return await readAnchoredSummaryRun(request, guard) } // Explicit read only; never another model stream or polling.
  catch (error) { if (guard.isCurrent()) { if (isAbortError(error)) invalidateAnchoredSummary(); else anchoredSummaryFailure(error) } return null }
  finally { if (abortController === controller) abortController = null; if (seq === requestSeq) setBusy(null) }
}
async function locateSummarySource(messageId) {
  const request = summaryRequest.value, parsed = await reloadSummaryRun()
  if (!parsed || !request || !summaryGuard(requestSeq, request).isCurrent()) return
  const source = parsed.sources.find(item => item.messageId === canonicalSummaryMessageId(messageId))
  if (source) emit('locateSummarySource', { owner: request.context.owner, sessionId: request.context.sessionId,
    runId: request.runId, chatId: request.context.chatId, source })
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
  const replyPayload = targetMode === 'reply' ? buildReplySuggestRequest(retrySnapshot?.payload.targetMessageId ?? options.targetMessageId) : null
  if (targetMode === 'reply' && !replyPayload) return
  if (mode.value === 'agent-reply' || mode.value === 'unread-summary' || summaryAnchorId.value != null) resetPanel()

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
  replyTargetMessageId.value = targetMode === 'reply' ? replyPayload.targetMessageId : null
  replyPublishState.value = null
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
// D READ: one explicit consent command, original owned read barrier/stream/run/artifact, no Scope/model fallback.
const currentReadSummaryContext = () => buildReadSummaryContext({
  owner: userStore.currentUser?.id, accountRevision: userStore.captureSession().revision,
  sessionId: agent.sessionId, workspaceSessionId: workspace.sessionId, chat: props.chat,
  scope: { bindingVersion: workspace.bindingVersion, sessionGeneration: workspace.sessionGeneration, selection: workspace.scopeSelection },
  providerId: agent.activeProviderId
})
const unreadSummaryExpected = ticket => {
  const state = unreadSummary.value
  if (!ticket || state?.ticket !== ticket) return null
  const provider = state.provider, runId = state.scopeReceipt?.runId ?? null
  if (provider != null && (typeof provider !== 'object' || Array.isArray(provider)
      || typeof provider.id !== 'string' || !/^[1-9][0-9]*$/.test(provider.id)
      || typeof provider.model !== 'string' || !provider.model.trim()
      || typeof provider.key !== 'string' || !provider.key)) return null
  // Initial checking has only an owned-read context, never a runnable provider default.
  if (provider == null && (state.phase !== 'checking' || runId != null)) return null
  return Object.freeze({ ...ticket.context, runId, providerId: provider?.id ?? null,
    providerModel: provider?.model ?? null })
}
const unreadReferencesCurrent = (ticket, metadata = summaryContext.value) => isCurrentReadSummaryReferences(props.messages, ticket.context.chatId,
  { ...ticket.references, ...summaryObservedReferences.value }, metadata)
const rememberUnreadReferences = ticket => {
  summaryObservedReferences.value = Object.freeze({ ...captureReadSummaryReferences(props.messages, ticket.context.chatId),
    ...ticket.references, ...summaryObservedReferences.value }) // Earliest local keys only; unloaded refs are never manufactured.
}
function unreadSummaryGuard(ticket, signal = null) {
  const base = captureGuard(ticket.seq)
  const matchesContext = () => {
    const state = unreadSummary.value, account = userStore.captureSession(), expected = unreadSummaryExpected(ticket)
    return expected != null && !signal?.aborted && base.isCurrent() && state?.ticket === ticket && !['cancelled', 'unavailable'].includes(state.phase)
      && userStore.isLoggedIn && account.token === ticket.token && account.storedToken === ticket.token
      && account.storedUser === ticket.account.storedUser && String(account.owner) === ticket.context.owner
      && account.revision === ticket.account.revision && route.fullPath === ticket.path && navigationGeneration.value === ticket.navigation
      && isCurrentReadSummaryContext(ticket.context, currentReadSummaryContext()) && unreadReferencesCurrent(ticket)
      && (!state.readState || syncService.isDeltaSyncReceiptCurrent({ userStore }, state.readState.receipt)
        && currentReadSummaryState(state.readState, expected, summaryContext.value?.readCursor) != null)
      && (!state.readState || !props.ownedReadState || isCurrentReadSummaryState(state.readState, props.ownedReadState, expected, summaryContext.value?.readCursor))
  }
  return { token: ticket.token, signal, matchesContext, isCurrent: () => {
    const current = matchesContext()
    if (!current && !signal?.aborted && ticket.seq === requestSeq && unreadSummary.value?.ticket === ticket
        && !['cancelled', 'unavailable'].includes(unreadSummary.value.phase)) stopUnreadSummary('unavailable', '账号、会话、聊天、Scope、模型、读取水位或来源引用已变化；旧未读摘要已丢弃，不能恢复。')
    return current
  } }
}
function stopUnreadSummary(phase, note) {
  const state = unreadSummary.value
  if (!state || mode.value !== 'unread-summary') return
  ++requestSeq; summaryStream?.cancel(); summaryStream = null; abortController?.abort(); abortController = null
  unreadSummary.value = Object.freeze({ ...state, phase }); readScopeDialog.value = false
  summaryRun.value = null; result.value = null; summaryWorking.value = ''; summaryContext.value = null
  summaryObservedReferences.value = null; summaryReadState.value = null; status.value = 'error'; setBusy(null)
  summaryError.value = note; errorKey.value = 'chat.ai.errorInvalidRequest'
}
function cancelUnreadSummary() {
  const state = unreadSummary.value
  if (!state || ['cancelled', 'unavailable'].includes(state.phase)) return
  stopUnreadSummary('cancelled', state.scopeCommand
    ? '已取消，不再调用模型或恢复结果。明确同意的确认请求已发出；可能已创建的读 Scope 不会被本地取消自动删除，仍由原撤权／Scope 变更处理。'
    : '已取消：未发 Scope 确认 POST，未调用模型，未标读或改未读。')
}
function onReadScopeDialogClose() {
  if (unreadSummary.value?.phase === 'awaiting-consent') cancelUnreadSummary()
}
function unreadSummaryFailure(error, ticket = unreadSummary.value?.ticket) {
  const state = unreadSummary.value
  if (!state || ticket && state.ticket !== ticket || ['cancelled', 'unavailable'].includes(state.phase)) return
  const code = String(error?.response?.data?.code || error?.code || ''), http = error?.response?.status ?? error?.status
  const note = code === 'UNREAD_UNKNOWN' ? 'UNKNOWN：缺少服务端完整读证据，不能继续生成／显示未读摘要；不调用新的模型，不标读或改未读。'
    : code === 'UNREAD_EMPTY' ? '当前真实 owned GET 没有未读；不继续生成／显示摘要、不标读或清未读。'
      : code === 'UNREAD_MODEL' ? '没有当前 owned 的已配置聊天模型；请在原模型面板明确配置／选择，不会自动换模型。'
        : code === 'UNREAD_SCOPE' || code === 'SUMMARY_CONTEXT' ? '当前真实 Scope／确认回包不合法或已失效；GET binding 不是 live grant，不会自动授权、改选择或重绑。'
          : code === 'UNREAD_INVALID' || code === 'SUMMARY_INVALID' ? '缺少同一 sealed run 的完整 READ v1 来源、唯一 SUCCESS 回执或真实 hash 产物；旧结果已丢弃，元数据／delta 不能签成功。'
            : '当前只读门禁、owned 会话／Scope 或 run 读取失败；不自动重试、重绑、换模型或恢复旧结果。'
  const permanent = !state.seal || /UNREAD_(?:CONTEXT|SCOPE|INVALID|UNKNOWN|EMPTY|MODEL)|SUMMARY_(?:CONTEXT|INVALID)|AUTH|SCOPE/.test(code) || [401, 403, 409].includes(http)
  if (permanent || isAbortError(error)) { stopUnreadSummary(isAbortError(error) ? 'cancelled' : 'unavailable', note); return }
  summaryStream?.cancel(); summaryStream = null; abortController?.abort(); abortController = null
  unreadSummary.value = Object.freeze({ ...state, phase: 'error' }); status.value = 'error'; summaryRun.value = null; result.value = null
  summaryWorking.value = ''; summaryError.value = `${note} 可明确只读重读这个已 sealed 的固定 run。`; errorKey.value = mapChatAiErrorKey(error); setBusy(null)
}
async function awaitUnreadSummaryReadState(ticket, guard) {
  const assertCurrent = () => { if (!guard.isCurrent()) throw Object.assign(new Error('Unread context changed'), { code: 'UNREAD_CONTEXT' }) }
  assertCurrent()
  const owned = await chatStore.syncChatReadState(ticket.context.chatId, { signal: guard.signal, assertCurrent })
  assertCurrent()
  if (!['CURRENT', 'UNKNOWN'].includes(owned?.status) || owned.mode !== 'REFRESH'
      || !syncService.isDeltaSyncReceiptCurrent({ userStore }, owned.receipt)) throw Object.assign(new Error('Owned read barrier unavailable'), { code: 'UNREAD_CONTEXT' })
  summaryReadState.value = owned; emit('ownedReadState', { chatId: ticket.context.chatId, result: owned }) // Actual GET only, never metadata.
  assertCurrent()
  const expected = unreadSummaryExpected(ticket), state = unreadSummary.value
  if (!currentReadSummaryState(owned, expected, summaryContext.value?.readCursor)) throw Object.assign(new Error('Unread proof unavailable'), {
    code: owned.status === 'UNKNOWN' ? 'UNREAD_UNKNOWN' : owned.state?.unreadCount === '0' ? 'UNREAD_EMPTY' : 'UNREAD_CONTEXT' })
  if (state.readState && !isCurrentReadSummaryState(state.readState, owned, expected, summaryContext.value?.readCursor))
    throw Object.assign(new Error('Read watermark/prefix changed'), { code: 'UNREAD_CONTEXT' })
  unreadSummary.value = Object.freeze({ ...state, readState: owned })
  assertCurrent(); return owned
}
async function readCurrentUnreadSummaryScope(ticket, guard, config) {
  if (!guard.isCurrent()) return null
  const sessionResponse = await agentAPI.getSession(ticket.context.sessionId, config)
  if (!guard.isCurrent()) return null
  const session = agentData(sessionResponse)
  // This real owned GET has no persistent entryMode or ownerUserId field. Its captured Authorization proves ownership.
  if (session?.sessionId !== ticket.context.sessionId || session.boundChatId != null && String(session.boundChatId) !== ticket.context.chatId
      || !currentReadSummaryBinding(session.scope, ticket.context)) throw Object.assign(new Error('Owned session/binding changed'), { code: 'UNREAD_SCOPE' })
  const bindingResponse = await agentAPI.getScope(ticket.context.sessionId, config)
  if (!guard.isCurrent()) return null
  const binding = currentReadSummaryBinding(agentData(bindingResponse), ticket.context)
  if (!binding) throw Object.assign(new Error('Current binding changed'), { code: 'UNREAD_SCOPE' })
  const providerResponse = await agentAPI.listProviders('chat', config)
  if (!guard.isCurrent()) return null
  const rows = agentData(providerResponse)
  const provider = captureReadSummaryProvider(rows, ticket.context.providerId), state = unreadSummary.value
  if (!provider) throw Object.assign(new Error('Current owned model unavailable'), { code: 'UNREAD_MODEL' })
  if (state.provider && state.provider.key !== provider.key) throw Object.assign(new Error('Current model changed'), { code: 'UNREAD_CONTEXT' })
  unreadSummary.value = Object.freeze({ ...state, binding, provider }) // Display snapshot only, NOT a live Scope/grant.
  return guard.isCurrent() ? binding : null
}
const triggerUnreadSummary = async () => {
  if (busy.value || syncing.value || props.handoffBusy || agent.streaming || !userStore.isLoggedIn || !props.chat?.id) return false
  resetPanel(); mode.value = 'unread-summary'; open.value = true; status.value = 'loading'; emit('unreadSummaryActive', true)
  const context = currentReadSummaryContext(), account = Object.freeze({ ...userStore.captureSession() })
  const references = context && captureReadSummaryReferences(props.messages, context.chatId), seq = ++requestSeq
  if (!context || !references || !account.token || account.storedToken !== account.token || String(account.owner) !== context.owner) {
    unreadSummary.value = Object.freeze({ phase: 'unavailable' }); status.value = 'error'; errorKey.value = 'chat.ai.errorInvalidRequest'
    summaryError.value = '请先在原面板加载当前 USER 的 owned 会话、真实本聊天 Scope 和聊天模型；不猜 session 或持久 entryMode，不自动创建／重绑。'; return false
  }
  const ticket = Object.freeze({ context, account, token: account.token, references, seq, path: route.fullPath, navigation: navigationGeneration.value })
  const controller = new AbortController(), guard = unreadSummaryGuard(ticket, controller.signal), config = { token: ticket.token, signal: controller.signal }
  unreadSummary.value = Object.freeze({ ticket, phase: 'checking' }); abortController = controller; setBusy('summary-read')
  try {
    await awaitUnreadSummaryReadState(ticket, guard)
    if (!guard.isCurrent() || !await readCurrentUnreadSummaryScope(ticket, guard, config) || !guard.isCurrent()) return false
    unreadSummary.value = Object.freeze({ ...unreadSummary.value, phase: 'awaiting-consent' })
    setBusy('summary-consent'); readScopeDialog.value = true; return true // Only this real Dialog's human click can POST.
  } catch (error) { if (guard.matchesContext()) unreadSummaryFailure(error, ticket); return false }
  finally { if (abortController === controller && unreadSummary.value?.phase !== 'awaiting-consent') abortController = null }
}
async function confirmUnreadSummaryScope() {
  const state = unreadSummary.value, ticket = state?.ticket
  if (!ticket || state.phase !== 'awaiting-consent' || !readScopeDialog.value) return null
  const controller = abortController, guard = unreadSummaryGuard(ticket, controller?.signal), config = { token: ticket.token, signal: controller?.signal }
  if (!guard.isCurrent()) return null
  unreadSummary.value = Object.freeze({ ...state, phase: 'authorizing' }); readScopeDialog.value = false; setBusy('summary-consent')
  let stream = null, doneFrame = null, closeFrame = null, failure = null
  const fail = error => { if (!guard.isCurrent() || failure) return; failure = error; stream?.cancel(); unreadSummaryFailure(error, ticket) }
  try {
    await awaitUnreadSummaryReadState(ticket, guard)
    if (!guard.isCurrent() || !await readCurrentUnreadSummaryScope(ticket, guard, config) || !guard.isCurrent()) return null
    const command = buildReadSummaryScopeRequest(ticket.context)
    if (!command) throw Object.assign(new Error('Invalid consent command'), { code: 'UNREAD_SCOPE' })
    unreadSummary.value = Object.freeze({ ...unreadSummary.value, scopeCommand: Object.freeze(command) })
    const consentResponse = await agentAPI.confirmSummaryScope(ticket.context.sessionId, command, config)
    if (!guard.isCurrent()) return null
    const scopeReceipt = await verifyReadSummaryScopeAuthorization(agentData(consentResponse), ticket.context)
    if (!guard.isCurrent()) return null
    if (!scopeReceipt) throw Object.assign(new Error('Invalid confirmed Scope'), { code: 'UNREAD_SCOPE' })
    unreadSummary.value = Object.freeze({ ...unreadSummary.value, scopeReceipt, phase: 'confirmed' })
    await awaitUnreadSummaryReadState(ticket, guard)
    if (!guard.isCurrent() || !await readCurrentUnreadSummaryScope(ticket, guard, config) || !guard.isCurrent()) return null
    const expected = unreadSummaryExpected(ticket)
    if (!expected || expected.providerId == null) throw Object.assign(new Error('Captured owned READ provider unavailable'), { code: 'UNREAD_MODEL' })
    const payload = buildReadSummaryRequest(expected, scopeReceipt)
    if (!payload) throw Object.assign(new Error('Invalid READ request'), { code: 'UNREAD_SCOPE' })
    unreadSummary.value = Object.freeze({ ...unreadSummary.value, phase: 'generating' }); setBusy('summary')
    stream = streamAgentChat(ticket.context.sessionId, payload, {
      onEvent: frame => {
        if (!guard.isCurrent() || failure || frame.name !== 'summary_context') return
        const metadata = parseReadSummaryContextEvent(frame, expected, scopeReceipt, summaryContext.value)
        if (!metadata) { summaryMetadataInvalid.value = true; fail(Object.assign(new Error('Invalid/duplicate READ metadata'), { code: 'UNREAD_INVALID' })); return }
        if (!currentReadSummaryState(unreadSummary.value.readState, expected, metadata.readCursor) || !unreadReferencesCurrent(ticket, metadata)) {
          fail(Object.assign(new Error('Read cursor/references changed'), { code: 'UNREAD_CONTEXT' })); return
        }
        rememberUnreadReferences(ticket); summaryContext.value = metadata // One capture only. Never update read UI/count or ready here.
      },
      onDelta: data => { if (guard.isCurrent() && !failure && data.runId === expected.runId && typeof data.text === 'string') summaryWorking.value += data.text },
      onDone: data => {
        if (!guard.isCurrent() || failure) return
        if (!summaryContext.value || data.runId !== expected.runId || data.finishReason !== 'stop') { fail(Object.assign(new Error('Unsealed READ stream'), { code: 'UNREAD_INVALID' })); return }
        doneFrame = data
      },
      onError: fail, onTransportError: fail,
      onClose: data => { if (!guard.isCurrent() || failure) return; closeFrame = data
        if (!data.completed || data.cancelled) fail(Object.assign(new Error('READ stream interrupted'), { code: 'UNREAD_INVALID' })) }
    }, config)
    summaryStream = stream
    if (!guard.isCurrent()) { stream.cancel(); return null }
    await stream.done
    if (!guard.isCurrent()) return null
    if (failure || !doneFrame || !closeFrame?.completed || closeFrame.cancelled || summaryMetadataInvalid.value)
      throw failure || Object.assign(new Error('No sealed READ completion'), { code: 'UNREAD_INVALID' })
    unreadSummary.value = Object.freeze({ ...unreadSummary.value, phase: 'sealed', seal: Object.freeze({ runId: expected.runId, finishReason: 'stop' }) })
    return await readUnreadSummaryRun(ticket, guard)
  } catch (error) { if (guard.matchesContext()) unreadSummaryFailure(error, ticket); return null }
  finally {
    if (summaryStream === stream) summaryStream = null
    if (abortController === controller) abortController = null
    if (ticket.seq === requestSeq) setBusy(null)
  }
}
async function readUnreadSummaryRun(ticket, guard) {
  const state = unreadSummary.value, expected = unreadSummaryExpected(ticket)
  if (!guard.isCurrent()) return null
  if (!state.seal || state.seal.runId !== expected.runId || !summaryContext.value || summaryMetadataInvalid.value)
    throw Object.assign(new Error('READ needs original sealed SSE capture'), { code: 'UNREAD_INVALID' })
  await awaitUnreadSummaryReadState(ticket, guard)
  if (!guard.isCurrent()) return null
  const config = { token: ticket.token, signal: guard.signal }
  if (!await readCurrentUnreadSummaryScope(ticket, guard, config) || !guard.isCurrent()) return null
  const runResponse = await agentAPI.listRuns(ticket.context.sessionId, config)
  if (!guard.isCurrent()) return null
  const data = agentData(runResponse)
  const records = Array.isArray(data?.runs) ? data.runs.filter(run => run?.runId === expected.runId) : []
  if (records.length === 1 && records[0].scopeState === 'unavailable') throw Object.assign(new Error('Owned READ Scope unavailable'), { code: 'UNREAD_SCOPE' })
  const parsed = records.length === 1 ? parseReadSummaryRun(records[0], expected, state.scopeReceipt, summaryContext.value) : null
  if (!parsed || !unreadReferencesCurrent(ticket, parsed.summaryContext)) throw Object.assign(new Error('Incomplete/current READ run unavailable'), { code: 'UNREAD_INVALID' })
  const owned = await agentAPI.getRunArtifact(ticket.context.sessionId, expected.runId, parsed.artifact.id, config)
  if (!guard.isCurrent()) return null
  const artifact = owned?.artifact && (Object.hasOwn(owned.artifact, 'summaryContext') ? owned.artifact : { ...owned.artifact, summaryContext: owned.summaryContext })
  const verified = parseReadSummaryArtifact(artifact, owned?.run, expected, state.scopeReceipt, parsed.summaryContext)
  if (!verified || JSON.stringify(verified) !== JSON.stringify(parsed)) throw Object.assign(new Error('READ artifact/run disagree'), { code: 'UNREAD_INVALID' })
  const hashValid = await verifyReadSummaryArtifactHash(verified.artifact)
  if (!guard.isCurrent()) return null
  if (!hashValid) throw Object.assign(new Error('READ artifact hash/size invalid'), { code: 'UNREAD_INVALID' })
  if (!await readCurrentUnreadSummaryScope(ticket, guard, config) || !guard.isCurrent()) return null
  await awaitUnreadSummaryReadState(ticket, guard)
  if (!guard.isCurrent() || !unreadReferencesCurrent(ticket, verified.summaryContext)) return null
  // Last network hand-back rechecks the SAME owned READ run after the hash/read barrier, never a binding-as-grant fallback.
  const finalOwned = await agentAPI.getRunArtifact(ticket.context.sessionId, expected.runId, verified.artifact.id, config)
  if (!guard.isCurrent()) return null
  const finalArtifact = finalOwned?.artifact && (Object.hasOwn(finalOwned.artifact, 'summaryContext') ? finalOwned.artifact
    : { ...finalOwned.artifact, summaryContext: finalOwned.summaryContext })
  const frozen = parseReadSummaryArtifact(finalArtifact, finalOwned?.run, expected, state.scopeReceipt, verified.summaryContext)
  if (!frozen || JSON.stringify(frozen) !== JSON.stringify(verified) || !unreadReferencesCurrent(ticket, frozen.summaryContext))
    throw Object.assign(new Error('Final owned READ hand-back changed'), { code: 'UNREAD_INVALID' })
  rememberUnreadReferences(ticket); summaryContext.value = frozen.summaryContext; summaryRun.value = frozen; result.value = frozen
  unreadSummary.value = Object.freeze({ ...unreadSummary.value, phase: 'ready' }); status.value = 'ready'; summaryWorking.value = ''; summaryError.value = ''; errorKey.value = ''
  return frozen // Only original sealed SSE + fresh owned GETs + current read proof + byte hash can render ready.
}
async function reloadUnreadSummaryRun() {
  const state = unreadSummary.value, previous = state?.ticket
  if (!previous || busy.value || syncing.value || props.handoffBusy || agent.streaming || ['cancelled', 'unavailable'].includes(state.phase)) return null
  if (!state.seal) { summaryError.value = '原 SSE 尚未 sealed，不能以历史 done／GET binding 恢复；不会重跑模型或另发确认。'; return null }
  if (!unreadSummaryGuard(previous).isCurrent()) return null
  const ticket = Object.freeze({ ...previous, seq: ++requestSeq }), controller = new AbortController()
  unreadSummary.value = Object.freeze({ ...state, ticket, phase: 'reading' }); abortController = controller
  const guard = unreadSummaryGuard(ticket, controller.signal)
  result.value = null; summaryRun.value = null; status.value = 'loading'; setBusy('summary-read')
  try { return await readUnreadSummaryRun(ticket, guard) }
  catch (error) { if (guard.matchesContext()) unreadSummaryFailure(error, ticket); return null }
  finally { if (abortController === controller) abortController = null; if (ticket.seq === requestSeq) setBusy(null) }
}
async function locateUnreadSummarySource(messageId) {
  const parsed = await reloadUnreadSummaryRun(), state = unreadSummary.value, ticket = state?.ticket
  if (!parsed || !ticket || !unreadSummaryGuard(ticket).isCurrent()) return
  const source = parsed.sources.find(item => String(item.messageId) === String(messageId))
  if (!source) return
  emit('locateSummarySource', { owner: ticket.context.owner, sessionId: ticket.context.sessionId, runId: state.scopeReceipt.runId,
    chatId: ticket.context.chatId, summarySource: READ_SUMMARY_SOURCE, source,
    isCurrent: () => unreadSummaryGuard(ticket).isCurrent(),
    acceptReadState: owned => {
      const guard = unreadSummaryGuard(ticket), current = unreadSummary.value
      if (!guard.isCurrent() || !isCurrentReadSummaryState(current.readState, owned, unreadSummaryExpected(ticket), summaryContext.value.readCursor)) {
        if (current?.ticket === ticket) stopUnreadSummary('unavailable', '来源跳转前真实只读 GET 的水位／reader 已失效；旧结果已丢弃，未跳转。')
        return false
      }
      unreadSummary.value = Object.freeze({ ...current, readState: owned }); summaryReadState.value = owned; return guard.isCurrent()
    },
    verifySource: async () => {
      const controller = new AbortController(), guard = unreadSummaryGuard(ticket, controller.signal)
      if (!guard.isCurrent()) return false
      abortController = controller; setBusy('summary-source')
      try {
        const current = await readUnreadSummaryRun(ticket, guard)
        return Boolean(guard.isCurrent() && current?.sources.some(item => JSON.stringify(item) === JSON.stringify(source)))
      } catch (error) { if (guard.matchesContext()) unreadSummaryFailure(error, ticket); return false }
      finally { if (abortController === controller) abortController = null; if (ticket.seq === requestSeq) setBusy(null) }
    } })
}
watch(() => {
  const state = unreadSummary.value
  return state?.ticket && !['cancelled', 'unavailable'].includes(state.phase) ? unreadSummaryGuard(state.ticket).matchesContext() : true
}, current => { if (!current && unreadSummary.value?.ticket) stopUnreadSummary('unavailable', '当前 USER／聊天／会话／Scope／模型／水位或 refs 已变化；旧未读摘要不能恢复。') }, { flush: 'sync' })
watch(() => props.messages, () => {
  const ticket = unreadSummary.value?.ticket
  if (!ticket || ['cancelled', 'unavailable'].includes(unreadSummary.value.phase)) return
  if (unreadSummaryGuard(ticket).isCurrent()) rememberUnreadReferences(ticket)
}, { deep: true, flush: 'sync' })
// End D READ. Original manual B2/C2/USER/unanchored actions remain independent.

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

defineExpose({ trigger, triggerAgentDraft, triggerSummaryFrom, reloadSummaryRun, triggerUnreadSummary, closePanel })
</script>

<style scoped>
.chat-ai-agent-actions { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 12px; }
.chat-ai-agent-actions :deep(.el-button) { min-height: 44px; margin-left: 0; white-space: normal; }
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
