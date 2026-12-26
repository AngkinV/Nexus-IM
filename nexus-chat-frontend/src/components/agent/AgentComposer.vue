<template>
  <footer class="composer-foot" :class="{ 'wb-composer': isWorkbench, 'stars-on': starsVisible }" :data-purpose="isWorkbench ? 'bottom-input-dock' : undefined">
    <div v-if="starsVisible" class="wb-dock-stars" :class="{ 'is-reduced-motion': reducedMotion }" aria-hidden="true"></div>
    <div v-if="isWorkbench" class="wb-dock-heading">
      <span v-if="starNotice" class="wb-stars-feedback" role="status">{{ starNotice }}</span>
      <button v-if="isWorkbench" type="button" class="wb-stars-toggle" :disabled="!starOwner || !starsReady" :aria-pressed="starsEnabled" :title="t('starsHint')" @click="toggleStars">
        <span>{{ t(starsEnabled ? 'hideStars' : 'showStars') }}</span>
        <span aria-hidden="true">{{ starsEnabled ? '×' : '+' }}</span>
      </button>
    </div>
    <!-- One input card: textarea above, with controls contained in the same outer shell. -->
    <div class="prompt-box" :class="{ 'wb-prompt-card': isWorkbench }">
      <!-- Always-mounted zero-footprint scope anchor so openScope() measures valid coordinates from any entry -->
      <div v-if="isWorkbench" class="wb-scope-host">
        <AgentScopePanel ref="scopePanel" :submitting="submitting" workbench />
      </div>
      <div v-if="selected.length || (isWorkbench && hasActiveContextChips)" class="selected-files">
        <button v-for="file in selected" :key="file.id" type="button" :title="t('removeContext')" @click="toggle(file)"><span aria-hidden="true" class="material-symbols-outlined">draft</span>{{ file.fileName }} <span aria-hidden="true">×</span></button>
        <template v-if="isWorkbench">
          <button v-if="workspace.scopeSelection.targets.length" type="button" class="wb-ctx-chip" :class="{ pending: scopePending }" :title="t('scopeAbout')" @click="openScope"><span class="material-symbols-outlined" aria-hidden="true">mark_chat_read</span>{{ scopeChipText }}</button>
          <button v-if="workspace.scopeSelection.targets.length" type="button" class="wb-ctx-chip" :class="{ active: workbenchSummary }" :aria-pressed="workbenchSummary" :title="t('fullHistorySummaryHint')" @click="workbenchSummary = !workbenchSummary"><span class="material-symbols-outlined" aria-hidden="true">summarize</span>{{ workbenchSummary ? t('fullHistorySummaryOn') : t('fullHistorySummaryOff') }}</button>
          <button v-if="knowledge.activeKb" type="button" class="wb-ctx-chip" :title="t('clearKb')" @click="knowledge.setActiveKb(null)"><span class="material-symbols-outlined" aria-hidden="true">menu_book</span>{{ knowledge.activeKb.name }} <span aria-hidden="true">×</span></button>
          <button v-if="web" type="button" class="wb-ctx-chip" :title="t('webHint')" @click="web = false"><span class="material-symbols-outlined" aria-hidden="true">language</span>{{ t('web') }} <span aria-hidden="true">×</span></button>
          <button v-if="collaboration" type="button" class="wb-ctx-chip" :title="t('collaborationHint')" @click="collaboration = false"><span class="material-symbols-outlined" aria-hidden="true">hub</span>{{ t('collaboration') }} <span aria-hidden="true">×</span></button>
        </template>
      </div>
      <label class="sr-only" for="agent-workbench-prompt">{{ t('prompt') }}</label>
      <div class="prompt-row">
        <textarea id="agent-workbench-prompt" ref="input" rows="1" :value="draft" :placeholder="g('agent.placeholder')" @input="inputChanged" @keydown="keyDown" @compositionstart="composing = true" @compositionend="endComposition"></textarea>
        <span v-if="isWorkbench && count > 0" class="wb-inline-count">{{ count }}/4000</span>
      </div>
      <div class="control-line">
        <template v-if="isWorkbench">
          <!-- Strictly 2 left controls matching code.html: '+' attach/tools button + model pill -->
          <div class="tools wb-dock-left">
            <div ref="attachMenuHost" class="wb-attach-host">
              <button type="button" class="wb-attach-btn" :class="{ 'is-open': toolsMenuOpen }" :aria-label="t('attachAndTools')" :title="t('attachAndTools')" :aria-expanded="toolsMenuOpen" aria-haspopup="menu" :disabled="uploading || busy" @click="toolsMenuOpen = !toolsMenuOpen">
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M12 4.5v15m7.5-7.5h-15" stroke-linecap="round" stroke-linejoin="round" /></svg>
              </button>
              <div v-if="toolsMenuOpen" class="wb-attach-menu wb-overlay" role="menu" :aria-label="t('attachAndTools')" @keydown.esc.stop.prevent="toolsMenuOpen = false">
                <div class="wb-menu-group">{{ t('menuAttachments') }}</div>
                <button type="button" class="wb-menu-item" role="menuitem" :disabled="uploading || busy" @click="triggerFileUpload">
                  <span class="material-symbols-outlined" aria-hidden="true">attach_file</span>
                  <span>{{ t('attach') }}</span>
                  <small>{{ selected.length }}/4</small>
                </button>
                <button type="button" class="wb-menu-item" role="menuitem" :disabled="agent.switching" @click="openWorkspaceFromMenu">
                  <span class="material-symbols-outlined" aria-hidden="true">folder_open</span>
                  <span>{{ t('workspace') }}</span>
                  <small v-if="workspace.attachments.length || workspace.tasks.length">{{ workspace.attachments.length }}/{{ workspace.tasks.length }}</small>
                </button>
                <div class="wb-menu-sep"></div>
                <div class="wb-menu-group">{{ t('menuContext') }}</div>
                <button type="button" class="wb-menu-item" role="menuitem" :disabled="agent.switching" @click="openScopeFromMenu">
                  <span class="material-symbols-outlined" aria-hidden="true">mark_chat_read</span>
                  <span>{{ g('agentScope.title') }}</span>
                  <small>{{ scopeChipText }}</small>
                </button>
                <div class="wb-menu-kb-row">
                  <KnowledgeBaseSelector class="wb-kb-anchor" popper-class="wb-overlay wb-kb-popper" @manage="openKbManagerFromMenu" />
                </div>
                <div class="wb-menu-sep"></div>
                <div class="wb-menu-group">{{ t('menuCapabilities') }}</div>
                <button type="button" class="wb-menu-item" role="menuitemcheckbox" :aria-checked="web" @click="web = !web">
                  <span class="material-symbols-outlined" aria-hidden="true">language</span>
                  <span>{{ t('web') }}</span>
                  <small class="wb-toggle-pill" :class="{ on: web }">{{ web ? t('on') : t('off') }}</small>
                </button>
                <button type="button" class="wb-menu-item" role="menuitemcheckbox" :aria-checked="collaboration" @click="collaboration = !collaboration">
                  <span class="material-symbols-outlined" aria-hidden="true">hub</span>
                  <span>{{ t('collaboration') }}</span>
                  <small class="wb-toggle-pill" :class="{ on: collaboration }">{{ collaboration ? t('on') : t('off') }}</small>
                </button>
                <button type="button" class="wb-menu-item" role="menuitem" :disabled="agent.switching" @click="openMcpFromMenu">
                  <span class="material-symbols-outlined" aria-hidden="true">extension</span>
                  <span>{{ t('mcp') }}</span>
                </button>
              </div>
            </div>
            <input ref="picker" type="file" multiple hidden @change="uploadFiles" />
            <ModelChannelSwitcher ref="modelPicker" :channels="props.channels" :active-id="props.activeProviderId" :label="props.modelLabel" :configuration="props.modelConfiguration" :effort-label="props.effortLabel" :effort-short="props.effortShort" variant="dock" workbench placement="top-start" :disabled="busy" @select="emit('select-provider', $event)" @manage="emit('manage-providers')" />
          </div>
          <!-- Strictly 2 right controls matching code.html: voice (disabled unwired) + circular send/stop -->
          <div class="send-tools wb-dock-right">
            <button type="button" class="wb-voice-btn" disabled :aria-label="t('voiceUnavailable')" :title="t('voiceUnavailable')">
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M12 18.75a6 6 0 0 0 6-6v-1.5m-6 7.5a6 6 0 0 1-6-6v-1.5m6 7.5v3.75m-3.75 0h7.5M12 15.75a3 3 0 0 1-3-3V4.5a3 3 0 1 1 6 0v8.25a3 3 0 0 1-3 3Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
            </button>
            <button v-if="!agent.streaming" type="button" class="send wb-send-btn" :aria-label="g('agent.send')" :title="g('agent.send')" :disabled="!draft.trim() || busy || uploading || scopePending || (props.modelConfiguration && props.modelConfiguration.state !== 'configured')" @click="send">
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" aria-hidden="true"><path d="M4.5 10.5 12 3m0 0 7.5 7.5M12 3v18" stroke-linecap="round" stroke-linejoin="round" /></svg>
            </button>
            <button v-else type="button" class="send wb-send-btn is-stop" :aria-label="g(agent.messages.at(-1)?.status === 'stop_requested' ? 'agent.stopping' : 'agent.stop')" :title="g(agent.messages.at(-1)?.status === 'stop_requested' ? 'agent.stopping' : 'agent.stop')" :disabled="agent.messages.at(-1)?.status === 'stop_requested'" @click="agent.cancelStream()?.catch?.(() => {})">
              <span class="wb-stop-sq" aria-hidden="true"></span>
            </button>
          </div>
        </template>
      </div>
    </div>
    <div v-if="activeHandoff" class="handoff-banner" role="status">
      <div class="handoff-banner-main">
        <span class="material-symbols-outlined" aria-hidden="true">task_alt</span>
        <span class="handoff-banner-text">
          {{ g('chat.ai.workbenchSyncedBanner', { files: workspace.attachments.length, done: taskProgress.done, total: taskProgress.total }) }}
        </span>
      </div>
      <div class="handoff-banner-actions">
        <button type="button" class="scope-guide-btn" @click="openWorkspace">{{ t('workspace') }}</button>
        <button type="button" class="scope-guide-close" :aria-label="g('common.close')" @click="workspace.clearHandoffNotice?.()"><span class="material-symbols-outlined" aria-hidden="true">close</span></button>
      </div>
    </div>
    <p v-if="activeHandoff?.scopeReason" class="scope-reason-banner" role="status">
      <span class="material-symbols-outlined" aria-hidden="true">info</span>
      <span>{{ g(activeHandoff.scopeReason === 'peer_unresolvable' ? 'chat.ai.scopePeerUnresolvable' : 'chat.ai.scopeTargetNotAuthorized') }}</span>
      <button type="button" class="scope-guide-btn" @click="openScope">{{ g('agentScope.openPanel') }}</button>
    </p>
    <div v-if="scopePending && !busy" class="scope-pending-banner" role="status">
      <span class="material-symbols-outlined" aria-hidden="true">mark_chat_read</span>
      <span class="scope-pending-text">{{ scopePendingSummary }} {{ g('agentScope.confirmFirst') }}</span>
      <div class="scope-pending-actions"><button type="button" class="scope-primary-btn" @click="openScope">{{ g('agentScope.openPanel') }}</button>
        <button type="button" class="scope-guide-btn" :disabled="clearingScope || !agent.sessionId" @click="useSyncedContextOnly">{{ g('chat.ai.useSyncedOnly') }}</button>
      </div>
    </div>
    <p v-if="uploading" role="status" class="feedback">{{ t('uploading') }}</p>
    <p v-if="errorText" class="feedback" role="alert">{{ errorText }} <button v-if="retryFile" type="button" @click="upload([retryFile])">{{ t('retry') }}</button></p>
    <div v-if="web || collaboration" class="disclosure" role="status"><span v-if="web">{{ t('webHint') }}</span><span v-if="collaboration">{{ t('collaborationHint') }}</span></div>
    <el-dialog v-model="workspaceOpen" :title="t('workspace')" width="min(92vw, 560px)" append-to-body :class="isWorkbench ? 'wb-overlay wb-workspace-dialog' : undefined">
      <section class="workspace"><h4>{{ t('files') }}</h4><p v-if="!workspace.attachments.length">{{ t('noFiles') }}</p>
        <div v-for="file in workspace.attachments" :key="file.id" class="file-row" :class="{ 'is-highlighted': activeHandoff?.attachmentId === file.id }"><label><input type="checkbox" :checked="selection.includes(file.id)" :disabled="!selection.includes(file.id) && selection.length >= 4" @change="toggle(file)" /> {{ file.fileName }}</label><button type="button" :title="g('common.delete')" @click="removeFile(file)">{{ g('common.delete') }}</button></div>
        <div class="workspace-task-head">
          <h4>{{ t('tasks') }}</h4>
          <span v-if="workspace.tasks.length" class="workspace-task-progress">{{ g('chat.ai.taskProgress', { done: taskProgress.done, total: taskProgress.total }) }}</span>
        </div>
        <p v-if="!workspace.tasks.length">{{ t('noTasks') }}</p>
        <div v-for="task in workspace.tasks" :key="task.id" class="task-row-wrap" :class="{ 'is-highlighted': Boolean(task.sourceKey && activeHandoff) }">
          <label class="task-row" :aria-busy="taskPending(task) || isTaskBusy(task.id) || undefined"><input type="checkbox" :data-task-id="task.id" :checked="task.status === 'done'" :disabled="taskPending(task) || isTaskBusy(task.id) || agent.switching || !user.isLoggedIn || !agent.sessionId || workspace.sessionId !== agent.sessionId" @change="changeTask(task, $event)" /> <span :class="{ 'task-done': task.status === 'done' }">{{ task.title }}</span><small v-if="taskPending(task) || isTaskBusy(task.id)" role="status">{{ t('taskSaving') }}</small></label>
          <div class="task-meta-line">
            <span v-if="task.owner" class="task-meta-text">{{ g('chat.ai.ownerLabel') }}: {{ task.owner }}</span>
            <span class="task-sched-pill" :class="isTaskScheduleConfirmed(task) ? 'is-confirmed' : ''">{{ isTaskScheduleConfirmed(task) ? g('chat.ai.scheduleConfirmed') : task.dueAt ? g('chat.ai.scheduleSuggested') : g('chat.ai.scheduleUnset') }}</span>
            <span v-if="task.dueAt" class="task-meta-text">{{ formatTaskDueAt(task.dueAt) }}</span>
            <button v-if="task.dueAt && !isTaskScheduleConfirmed(task) && isValidTaskDueAt(task.dueAt)" type="button" class="task-mini-btn" :disabled="taskPending(task) || isTaskBusy(task.id)" @click="confirmTaskSchedule(task)">{{ g('chat.ai.confirmSchedule') }}</button>
            <button type="button" class="task-mini-btn" :disabled="taskPending(task) || isTaskBusy(task.id)" @click="openTaskSchedule(task)">{{ g(task.dueAt ? 'chat.ai.adjustSchedule' : 'chat.ai.pickSchedule') }}</button>
          </div>
          <div v-if="editingTaskId === task.id" class="task-sched-editor">
            <input v-model="taskScheduleValue" type="datetime-local" :disabled="taskPending(task) || isTaskBusy(task.id)" :aria-label="g('chat.ai.dueAtLabel')" />
            <button type="button" class="task-mini-btn" :disabled="taskPending(task) || isTaskBusy(task.id) || !taskScheduleValue" @click="saveTaskSchedule(task)">{{ g('chat.ai.confirmSchedule') }}</button>
            <button v-if="task.dueAt" type="button" class="task-mini-btn" :disabled="taskPending(task) || isTaskBusy(task.id)" @click="clearTaskSchedule(task)">{{ g('chat.ai.clearSchedule') }}</button>
            <button type="button" class="task-mini-btn" :disabled="taskPending(task) || isTaskBusy(task.id)" @click="closeTaskSchedule">{{ g('common.cancel') }}</button>
          </div>
        </div>
        <p v-if="errorText" role="alert">{{ errorText }}</p>
      </section>
    </el-dialog>
    <AgentMcpManager v-model="mcpOpen" :run-authorization="mcpRunAuthorization" :class="isWorkbench ? 'wb-overlay wb-mcp-drawer' : undefined" />
  </footer>
</template>

<script setup>
import { computed, inject, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElButton, ElMessageBox } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { agentOwnerId } from '@/services/agentApi'
import { useAgentStore } from '@/stores/agent'
import { useKnowledgeStore } from '@/stores/knowledge'
import { useAgentWorkspaceStore } from '@/stores/agentWorkspace'
import { useUserStore } from '@/stores/user'
import { useSettingsStore } from '@/stores/settings'
import { sameAccountSession } from '@/router/navigation'
import ModelChannelSwitcher from './ModelChannelSwitcher.vue'
import KnowledgeBaseSelector from './KnowledgeBaseSelector.vue'
import AgentScopePanel from './AgentScopePanel.vue'
import { sameScopeSelection } from './scopeSelection.mjs'
import AgentMcpManager from './AgentMcpManager.vue'
import { formatTaskDueAt, isTaskScheduleConfirmed, isValidTaskDueAt, localInputToIsoInstant, summarizeTaskProgress, toDateTimeLocalInput } from '../chat/chatAi.mjs'

const props = defineProps({
  options: { type: Object, required: true }, mcpRunAuthorization: { type: Object, default: null },
  channels: { type: Array, default: () => [] }, activeProviderId: { type: [Number, String], default: null },
  modelConfiguration: { type: Object, default: null },
  modelLabel: { type: String, default: '' }, effortLabel: { type: String, default: '' }, effortShort: { type: String, default: '' }, workbench: Boolean
})
const emit = defineEmits(['manage-kb', 'select-provider', 'manage-providers'])
const { t: g } = useI18n({ useScope: 'global' })
const { t } = useI18n({ useScope: 'local', messages: {
  en: { fullHistorySummaryOn:'Full-history summary · ON', fullHistorySummaryOff:'Full-history summary · OFF', fullHistorySummaryHint:'Runs the workbench full-history summary pipeline with server keyset pagination and permission/cache verification for the selected contacts and groups.', prompt:'Message', attach:'Attach context files', attachAndTools:'Attachments & tools', menuAttachments:'Files & workspace', menuContext:'Context & knowledge', menuCapabilities:'Capabilities', on:'ON', off:'OFF', clearKb:'Unlink knowledge base', scopeNoneShort:'None', scopePendingShort:'Selected {n} · confirm scope', scopeConfirmedShort:'Selected {n} · confirmed', scopeNextPending:'{n} selected; confirm this reading scope.', scopeAfterFailure:'Last request failed; {n} remain selected. This reading scope still needs confirmation.', scopeAbout:'Confirm selected chats and time once for this conversation; changing scope requires confirmation.', removeContext:'Remove from this prompt', web:'Web search', webHint:'Web search sends your question, not attachment contents, to the search service.', collaboration:'Collaboration', collaborationHint:'Collaboration runs three analyses and a synthesis using the selected model.', workspace:'Session files and tasks', mcp:'MCP services', uploading:'Uploading…', maxFiles:'Choose up to four files for this message.', fileSize:'Each attachment must be 5 MB or less.', files:'Context files', noFiles:'No files in this session.', tasks:'Session tasks', noTasks:'No tasks created from artifacts.', taskSaving:'Saving task…', taskSaveUnconfirmed:'Task save was not confirmed. The last known state is shown; refresh to check.', taskStateUnreported:'No authoritative task state was returned. Refresh to check.', retry:'Retry', deleteFile:'Remove this file from the session?', sendFailed:'Could not send the message.', voiceUnavailable:'Voice input is not connected.', hideStars:'Hide stars', showStars:'Show stars', starsDarkOnly:'Stars are shown only in dark mode.', starsHint:'Local to this account; shown only in dark mode. Reduced motion hides decoration. Cloud sync is not connected.', starsReadFailed:'Could not read the local preference; stars are off.', starsWriteFailed:'Changed for this page only; the local preference was not saved.' },
  zh: { fullHistorySummaryOn:'全历史摘要 · 已开启', fullHistorySummaryOff:'全历史摘要 · 已关闭', fullHistorySummaryHint:'对已选联系人与群组调用工作台全历史摘要链，按服务端游标分页读取并校验证据与缓存权限。', prompt:'消息', attach:'上传上下文附件', attachAndTools:'添加附件与工具', menuAttachments:'附件与工作区', menuContext:'上下文与知识库', menuCapabilities:'推理能力与工具', on:'已开启', off:'关闭', clearKb:'取消关联知识库', scopeNoneShort:'未选', scopePendingShort:'已选 {n} 个 · 范围待确认', scopeConfirmedShort:'已选 {n} 个 · 已确认', scopeNextPending:'已选 {n} 个对象，请确认当前读取范围。', scopeAfterFailure:'本次请求失败，已保留 {n} 个对象；当前读取范围尚未确认。', scopeAbout:'确认聊天和时间范围后，可在本会话连续使用；修改范围后重新确认。', removeContext:'从本轮移除', web:'联网检索', webHint:'联网检索只向搜索服务发送问题，不发送附件内容。', collaboration:'多智能体协同', collaborationHint:'协同模式将使用所选模型分别执行三次分析，再汇总回答。', workspace:'会话文件与任务', mcp:'MCP 服务', uploading:'正在上传…', maxFiles:'每轮最多选择四个文件。', fileSize:'单个附件不能超过 5 MB。', files:'上下文文件', noFiles:'会话中暂无文件。', tasks:'会话任务', noTasks:'尚未从产物创建任务。', taskSaving:'正在保存任务…', taskSaveUnconfirmed:'任务保存未确认，已显示最近已知状态，请刷新核对。', taskStateUnreported:'未返回权威任务状态，请刷新核对。', retry:'重试', deleteFile:'从本会话移除这个文件？', sendFailed:'消息未发送。', voiceUnavailable:'语音输入未接入。', hideStars:'隐藏星光', showStars:'显示星光', starsDarkOnly:'星光仅在暗色主题显示。', starsHint:'仅本账号本地保存、暗色显示；减少动态效果时关闭装饰，云同步未接入。', starsReadFailed:'本地偏好读取失败，星光已关闭。', starsWriteFailed:'仅本页生效，本地偏好未保存。' }
} })
const agent = useAgentStore(), knowledge = useKnowledgeStore(), workspace = useAgentWorkspaceStore(), user = useUserStore(), settings = useSettingsStore()
const activeView = inject('activeView', ref('ai'))
// Keep the public workbench prop for callers, but never select a retired input shell.
const isWorkbench = true
const navigationGeneration = inject('navigationGeneration', ref(0)), displayTarget = inject('displayTarget', null)
let epoch = 0, actionEpoch = 0, alive = true, confirmationPending = null
const uiVisible = () => alive && activeView.value === 'ai' && (displayTarget == null || displayTarget.value?.kind === 'agent' &&
  displayTarget.value.generation === navigationGeneration.value && String(displayTarget.value.owner) === String(user.currentUser?.id) &&
  displayTarget.value.sessionId === (agent.sessionId || null))
function composerContext() {
  const start = epoch, navigation = navigationGeneration.value, account = user.captureSession(), initialSid = agent.sessionId
  return sid => uiVisible() && start === epoch && navigation === navigationGeneration.value && sameAccountSession(account, user.captureSession()) &&
    (sid === undefined ? !initialSid || initialSid === agent.sessionId : sid === agent.sessionId)
}
const starsEnabled = ref(false), starsReady = ref(false), starNotice = ref(''), reducedMotion = ref(true)
const starOwner = computed(() => user.isLoggedIn && user.currentUser?.id != null ? String(user.currentUser.id) : null)
const starsVisible = computed(() => uiVisible() && isWorkbench && starOwner.value != null && starsEnabled.value)
// Follow nexus.settings.<owner>'s account-bucket convention, but never rewrite that settings bucket.
const starKey = owner => `nexus.workbench.stars.${encodeURIComponent(owner)}`
watch(starOwner, owner => {
  starsReady.value = false; starNotice.value = ''; starsEnabled.value = false
  if (owner == null) { starsReady.value = true; return }
  try { starsEnabled.value = localStorage.getItem(starKey(owner)) !== '0' }
  catch { starNotice.value = t('starsReadFailed') }
  starsReady.value = true
}, { immediate: true, flush: 'sync' })
function toggleStars() {
  const owner = starOwner.value
  if (!alive || activeView.value !== 'ai' || !isWorkbench || owner == null || !starsReady.value) return
  starsEnabled.value = !starsEnabled.value; starNotice.value = ''
  try { localStorage.setItem(starKey(owner), starsEnabled.value ? '1' : '0') }
  catch { starNotice.value = t('starsWriteFailed') }
}
let motionQuery = null
const motionChanged = () => { reducedMotion.value = motionQuery?.matches !== false }
function syncMotion(enabled) {
  motionQuery?.removeEventListener?.('change', motionChanged); motionQuery = null; reducedMotion.value = true
  if (!enabled || typeof window === 'undefined' || !window.matchMedia) return
  motionQuery = window.matchMedia('(prefers-reduced-motion: reduce)'); motionChanged(); motionQuery.addEventListener?.('change', motionChanged)
}
onMounted(() => syncMotion(isWorkbench))
watch(() => isWorkbench, syncMotion, { flush: 'sync' })
onBeforeUnmount(() => syncMotion(false))
const draft = ref(''), input = ref(null), picker = ref(null), composing = ref(false)
const selection = ref([]), web = ref(false), collaboration = ref(false), workbenchSummary = ref(true), workspaceOpen = ref(false)
const mcpOpen = ref(false), scopePanel = ref(null), modelPicker = ref(null), toolsMenuOpen = ref(false), attachMenuHost = ref(null)
const submitting = ref(false), uploading = ref(false), clearingScope = ref(false), errorText = ref(''), retryFile = ref(null), pendingSend = ref(null)
const editingTaskId = ref(null), taskScheduleValue = ref(''), taskBusyIds = ref(new Set())
const isTaskBusy = id => Boolean(id && taskBusyIds.value.has(id))
const markTaskBusy = (id, active) => {
  if (!id) return
  const next = new Set(taskBusyIds.value)
  if (active) next.add(id)
  else next.delete(id)
  taskBusyIds.value = next
}
const count = computed(() => Array.from(draft.value).length)
const busy = computed(() => agent.switching || submitting.value || agent.streaming || Boolean(pendingSend.value) || Boolean(agent.isDeletingSession?.(agent.sessionId)))
const selected = computed(() => workspace.attachments.filter(f => selection.value.includes(f.id)))
const activeHandoff = computed(() => workspace.handoffNotice && workspace.handoffNotice.sid === agent.sessionId ? workspace.handoffNotice : null)
const taskProgress = computed(() => summarizeTaskProgress(workspace.tasks))
// Confirmed reading intent survives consecutive messages in this conversation.
// Choosing a different scope still requires an explicit confirmation.
const scopePending = computed(() => workspace.scopeSelection.targets.length > 0 && !workspace.scopeConfirmed)
const lastTurnFailed = computed(() => {
  if (agent.streaming) return false
  const run = agent.messages.findLast(m => m.role === 'assistant')
  if (!run || run.scopeState === 'unavailable' || !run.scopeSelection) return false
  try { if (!sameScopeSelection(run.scopeSelection, workspace.scopeSelection)) return false } catch { return false }
  return Boolean(run.error || run.transportError || ['error', 'failed', 'interrupted'].includes(run.status))
})
const scopePendingSummary = computed(() => t(lastTurnFailed.value ? 'scopeAfterFailure' : 'scopeNextPending', { n: workspace.scopeSelection.targets.length }))
const scopeChipText = computed(() => {
  const n = workspace.scopeSelection.targets.length
  return !n ? t('scopeNoneShort') : t(workspace.scopeConfirmed ? 'scopeConfirmedShort' : 'scopePendingShort', { n })
})
const hasActiveContextChips = computed(() => Boolean(workspace.scopeSelection.targets.length || knowledge.activeKb || web.value || collaboration.value))
function onOutsideToolsMenu(event) {
  if (!toolsMenuOpen.value) return
  if (attachMenuHost.value?.contains(event.target)) return
  if (event.target?.closest?.('.wb-kb-popper')) return
  toolsMenuOpen.value = false
}
watch(toolsMenuOpen, open => {
  if (typeof document === 'undefined') return
  if (open) document.addEventListener('pointerdown', onOutsideToolsMenu, true)
  else document.removeEventListener('pointerdown', onOutsideToolsMenu, true)
})
onBeforeUnmount(() => {
  if (typeof document !== 'undefined') document.removeEventListener('pointerdown', onOutsideToolsMenu, true)
})
function triggerFileUpload() { toolsMenuOpen.value = false; picker.value?.click() }
function openScopeFromMenu() { toolsMenuOpen.value = false; openScope() }
function openWorkspaceFromMenu() { toolsMenuOpen.value = false; openWorkspace() }
function openMcpFromMenu() { toolsMenuOpen.value = false; openMcp() }
function openKbManagerFromMenu() { toolsMenuOpen.value = false; emit('manage-kb') }
// An instance never adopts a later account revision; only a new mount may bind it.
const composerAccount = user.captureSession()
let composerSid = agent.sessionId, restoringComposer = false, composerOptions = { ...props.options }
function composerSnapshot() {
  return { draft: draft.value, selection: [...selection.value], web: web.value, collaboration: collaboration.value, workbenchSummary: workbenchSummary.value,
    options: { ...composerOptions }, retryFile: retryFile.value, errorText: errorText.value, pendingSend: pendingSend.value }
}
function persistComposer(sid = composerSid) {
  if (!alive || restoringComposer || sid !== composerSid || !sameAccountSession(composerAccount, user.captureSession())) return
  agent.saveComposerState?.(sid, composerSnapshot(), composerAccount)
}
function restoreComposer(sid) {
  const state = alive && sameAccountSession(composerAccount, user.captureSession()) ? agent.getComposerState?.(sid) : null
  restoringComposer = true
  try {
    composerOptions = { ...props.options, ...(state?.options || {}) }
    draft.value = state?.draft || ''; selection.value = [...(state?.selection || [])]
    web.value = Boolean(state?.web); collaboration.value = Boolean(state?.collaboration); workbenchSummary.value = state?.workbenchSummary ?? true
    retryFile.value = state?.retryFile || null; errorText.value = state?.errorText || ''; pendingSend.value = state?.pendingSend || null
  } finally { restoringComposer = false }
}
restoreComposer(composerSid)
watch(() => [draft.value, [...selection.value], web.value, collaboration.value, workbenchSummary.value, retryFile.value, errorText.value, pendingSend.value], () => {
  if (alive && !restoringComposer && composerSid === agent.sessionId) persistComposer()
}, { flush: 'sync' })
watch(() => ({ ...props.options }), options => {
  // Parent sid restoration must not write new parameters into the old input bucket.
  if (alive && !restoringComposer && composerSid === agent.sessionId && sameAccountSession(composerAccount, user.captureSession())) {
    composerOptions = options; persistComposer()
  }
}, { flush: 'sync' })
watch(() => [user.currentUser?.id, agent.sessionId, agent.getComposerState?.(agent.sessionId)?.pendingSend?.token], ([owner, sid, now], [previousOwner, previousSid, was]) => {
  // A genuine send settles in the Store even while the canvas is absent. Only a
  // currently visible instance reads that owned result; old continuations never repaint it.
  if (owner === previousOwner && sid === previousSid && composerSid === sid && was && !now && uiVisible() && sameAccountSession(composerAccount, user.captureSession())) restoreComposer(sid)
}, { flush: 'sync' })
watch(() => [user.currentUser?.id, agent.sessionId, agent.getComposerState?.(agent.sessionId)?.version], ([owner, sid, now], [previousOwner, previousSid, was]) => {
  // Only a real clear/delete of this same bucket may blank its live input.
  if (owner === previousOwner && sid === previousSid && composerSid === sid && was != null && now == null && alive && sameAccountSession(composerAccount, user.captureSession())) restoreComposer(sid)
}, { flush: 'sync' })
// The plain Map keeps lock identity; the reactive Set drives only row-level pending UI.
const taskLocks = new Map(), pendingTaskKeys = ref(new Set())
const taskKey = (task, owner = user.currentUser?.id, sid = agent.sessionId) => JSON.stringify([String(owner ?? ''), String(sid ?? ''), String(task.id)])
const taskPending = task => pendingTaskKeys.value.has(taskKey(task)) || Boolean(workspace.isTaskUpdatePending?.(agent.sessionId, task.id))
function clearTaskLocks() { taskLocks.clear(); pendingTaskKeys.value = new Set() }
const messageOf = err => err?.response?.data?.message || err?.message || g('common.failed')
watch(() => agent.sessionId, (sid, previous) => {
  if (!alive || !sameAccountSession(composerAccount, user.captureSession())) return
  // Save the complete old input (including its own parameters) before any new restore.
  // createSession already migrates the empty-sid bucket, including an in-flight input.
  if (previous) persistComposer(previous)
  if (previous && previous !== sid) ++epoch
  composerSid = sid
  if (previous || agent.getComposerState?.(sid)) restoreComposer(sid)
  workspace.select(sid)
  if (previous) { closePanels(); uploading.value = submitting.value = clearingScope.value = false; editingTaskId.value = null; taskScheduleValue.value = ''; taskBusyIds.value = new Set() }
}, { flush: 'sync' })
watch(() => [user.currentUser?.id, user.currentUser, user.token], () => {
  ++epoch; alive = false; restoreComposer(composerSid)
  uploading.value = submitting.value = clearingScope.value = false; editingTaskId.value = null; taskScheduleValue.value = ''; taskBusyIds.value = new Set(); closePanels()
}, { flush: 'sync' })
watch(() => [navigationGeneration.value, activeView.value, agent.sessionId, user.currentUser?.id, user.currentUser, user.token], () => {
  ++actionEpoch; clearTaskLocks()
}, { flush: 'sync' })
function leaveUiContext() { persistComposer(); ++epoch; uploading.value = submitting.value = clearingScope.value = false; editingTaskId.value = null; taskScheduleValue.value = ''; taskBusyIds.value = new Set(); closePanels(); syncMotion(false) }
watch(() => [navigationGeneration.value, activeView.value], leaveUiContext, { flush: 'sync' })
onBeforeUnmount(() => { persistComposer(); closePanels(); alive = false; ++epoch; ++actionEpoch; clearTaskLocks() })
function updateDraft(value) { draft.value = Array.from(value).slice(0, 4000).join('') }
function inputChanged(event) {
  if (composing.value || event.isComposing) draft.value = event.target.value
  else { updateDraft(event.target.value); if (event.target.value !== draft.value) event.target.value = draft.value }
}
function endComposition(e) { composing.value = false; inputChanged(e) }
function keyDown(e) { if (e.key !== 'Enter' || e.shiftKey || e.isComposing || composing.value || e.keyCode === 229) return; e.preventDefault(); send() }
function prefill(value, meta = null) {
  if (!uiVisible() || !sameAccountSession(composerAccount, user.captureSession())) return false
  updateDraft(value)
  if (meta?.attachmentId && workspace.attachments.some(f => f.id === meta.attachmentId) && !selection.value.includes(meta.attachmentId) && selection.value.length < 4) {
    selection.value = [...selection.value, meta.attachmentId]
  }
  input.value?.focus()
  return true
}
function openScope(focusTarget = null) { if (!uiVisible() || !scopePanel.value) return false; return scopePanel.value.open(focusTarget?.focus ? focusTarget : input.value) !== false }
function openMcp() { if (!uiVisible() || agent.switching) return false; mcpOpen.value = true; return true }
function closePanels() {
  if (confirmationPending) { confirmationPending = null; ElMessageBox.close?.() }
  toolsMenuOpen.value = workspaceOpen.value = mcpOpen.value = false; scopePanel.value?.close?.(); modelPicker.value?.close?.()
}
defineExpose({ prefill, openScope, openWorkspace, openMcp, closePanels })
async function resizeInput() {
  const current = composerContext(); await nextTick()
  if (current() && input.value) { input.value.style.height = 'auto'; input.value.style.height = `${Math.min(132, input.value.scrollHeight)}px` }
}
watch(draft, resizeInput)
onMounted(resizeInput) // restored multi-line drafts use the same original height calculation
function toggle(file) {
  if (selection.value.includes(file.id)) selection.value = selection.value.filter(id => id !== file.id)
  else if (selection.value.length < 4) selection.value = [...selection.value, file.id]
  else errorText.value = t('maxFiles')
}
async function uploadFiles(e) { const files = [...(e.target.files || [])]; e.target.value = ''; await upload(files) }
async function upload(files) {
  if (!uiVisible() || uploading.value || !files.length || busy.value) return
  errorText.value = ''; retryFile.value = null
  if (files.length + selection.value.length > 4) { errorText.value = t('maxFiles'); return }
  if (files.some(f => f.size > 5 * 1024 * 1024)) { errorText.value = t('fileSize'); return }
  const current = composerContext(); uploading.value = true
  let processing, sid
  try {
    sid = await agent.ensureSession()
    if (!current(sid)) return
    for (const file of files) {
      processing = file; const stored = await workspace.upload(sid, file)
      if (!current(sid)) return
      if (stored?.id && !selection.value.includes(stored.id)) selection.value.push(stored.id)
    }
  } catch (e) { if (current(sid)) { errorText.value = messageOf(e); retryFile.value = processing } }
  finally { if (current()) uploading.value = false }
}
async function send() {
  const text = draft.value.trim()
  if (!uiVisible() || !text || busy.value || uploading.value || composing.value || scopePending.value) return
  if (props.modelConfiguration && props.modelConfiguration.state !== 'configured') { errorText.value = g('agent.providers.configuration.' + props.modelConfiguration.state); return }
  const current = composerContext(), original = draft.value, account = user.captureSession(), token = globalThis.crypto.randomUUID()
  const attachmentIds = [...selection.value]
  submitting.value = true; errorText.value = ''; pendingSend.value = { token, text: original, attachmentIds }; draft.value = ''
  try {
    await agent.sendMessage(text, { attachmentIds, linkedKbId: knowledge.activeKbId, webSearchEnabled: web.value, collaborationEnabled: collaboration.value, workbenchSummary: Boolean(workbenchSummary.value && workspace.scopeSelection.targets.length > 0), historyMode: workspace.scopeHistoryMode || 'all', ...props.options })
    agent.settleComposerSend?.(token, null, account)
    if (current()) { selection.value = selection.value.filter(id => !attachmentIds.includes(id)); pendingSend.value = null }
  } catch (e) {
    const error = messageOf(e)
    agent.settleComposerSend?.(token, error, account)
    if (current()) { errorText.value = error; if (!draft.value) draft.value = original; pendingSend.value = null }
  } finally { if (current()) submitting.value = false }
}
async function openWorkspace() {
  if (!uiVisible() || agent.switching) return false
  const current = composerContext(), sid = agent.sessionId
  workspaceOpen.value = true
  if (!sid) return true
  try { await workspace.load(sid); if (!current(sid)) return false } catch (e) { if (current(sid)) errorText.value = messageOf(e) }
  return current(sid)
}
async function removeFile(file) {
  const start = epoch, ticket = actionEpoch, sid = agent.sessionId, view = activeView.value, workbench = isWorkbench, account = user.captureSession()
  const current = () => {
    const now = user.captureSession()
    return uiVisible() && start === epoch && ticket === actionEpoch && sid === agent.sessionId && view === activeView.value && workbench === isWorkbench &&
      now.revision === account.revision && now.owner === account.owner && now.token === account.token &&
      now.storedToken === account.storedToken && now.storedUser === account.storedUser
  }
  if (!current() || confirmationPending) return
  const confirmation = {}; confirmationPending = confirmation
  try { await ElMessageBox.confirm(t('deleteFile'), g('common.delete'), { customClass: 'wb-overlay wb-confirm-dialog' }) } catch { return }
  finally { if (confirmationPending === confirmation) confirmationPending = null }
  if (!current()) return
  try { await workspace.removeAttachment(sid, file.id); if (current()) selection.value = selection.value.filter(id => id !== file.id) }
  catch(e) { if (current()) errorText.value = messageOf(e) }
}
async function changeTask(task, event) {
  const checkbox = event?.target
  if (checkbox?.type !== 'checkbox') return
  // Native inputs change first. Capture intent once, then show the Store's known state until PATCH settles.
  const targetStatus = checkbox.checked ? 'done' : 'pending', id = task.id
  const known = workspace.tasks.find(row => String(row.id) === String(id))
  const originalChecked = (known?.status ?? task.status) === 'done'
  checkbox.checked = originalChecked
  const account = user.captureSession(), sid = agent.sessionId, view = activeView.value, workbench = isWorkbench
  const ticket = actionEpoch, start = epoch, key = taskKey(task, account.owner, sid)
  if (!uiVisible() || !user.isLoggedIn || !sid || workspace.sessionId !== sid || agent.switching || id == null) return
  if (taskLocks.has(key) || workspace.isTaskUpdatePending?.(sid, id)) return
  if (targetStatus === (known?.status ?? task.status)) return
  const lock = {}
  const current = () => {
    const now = user.captureSession()
    return uiVisible() && ticket === actionEpoch && start === epoch && sid === agent.sessionId && workspace.sessionId === sid &&
      view === activeView.value && workbench === isWorkbench && now.revision === account.revision && now.owner === account.owner &&
      now.token === account.token && now.storedToken === account.storedToken && now.storedUser === account.storedUser
  }
  const ownsLock = () => taskLocks.get(key) === lock
  if (workspace.claimTaskUpdate && !workspace.claimTaskUpdate(sid, id, lock, account.owner)) return
  taskLocks.set(key, lock); pendingTaskKeys.value.add(key)
  try {
    const saved = await workspace.updateTask(sid, id, { status: targetStatus })
    if (!current() || !ownsLock()) return
    await workspace.refreshTasks(sid)
    if (!current() || !ownsLock()) return
    const authoritative = workspace.tasks.find(row => String(row.id) === String(id))
    if (String(saved?.id) !== String(id) || !['pending','done'].includes(authoritative?.status)) errorText.value = t('taskStateUnreported')
  } catch (error) {
    if (current() && ownsLock()) errorText.value = `${t('taskSaveUnconfirmed')} ${messageOf(error)}`
  } finally {
    // A→B→A may reuse this key. An old response cannot unlock or repaint a newer task operation.
    workspace.releaseTaskUpdate?.(sid, id, lock, account.owner)
    if (ownsLock()) {
      const canReflect = current(), authoritative = canReflect ? workspace.tasks.find(row => String(row.id) === String(id)) : null
      taskLocks.delete(key); pendingTaskKeys.value.delete(key)
      if (canReflect && checkbox.isConnected && String(checkbox.dataset.taskId) === String(id)) {
        checkbox.checked = authoritative ? authoritative.status === 'done' : originalChecked
        // Disabled is owned by the reactive binding, avoiding DOM/VNode drift on a rapid context round trip.
      }
    }
  }
}
async function patchComposerTask(task, patch) {
  const sid = agent.sessionId, account = user.captureSession(), context = composerContext(), ticket = actionEpoch
  const id = task?.id
  if (!context(sid) || !user.isLoggedIn || !sid || workspace.sessionId !== sid || agent.switching || id == null || taskPending(task) || isTaskBusy(id)) return false
  const key = taskKey(task, account.owner, sid), lock = {}
  const isCurrent = () => context(sid) && ticket === actionEpoch && workspace.sessionId === sid && sameAccountSession(account, user.captureSession())
  const ownsLock = () => taskLocks.get(key) === lock
  if (taskLocks.has(key) || workspace.claimTaskUpdate && !workspace.claimTaskUpdate(sid, id, lock, account.owner)) return false
  taskLocks.set(key, lock); pendingTaskKeys.value.add(key); markTaskBusy(id, true)
  errorText.value = ''
  try {
    await workspace.updateTask(sid, id, patch)
    if (sameAccountSession(account, user.captureSession()) && workspace.sessionId === sid) await workspace.refreshTasks(sid)
    return isCurrent() && ownsLock()
  } catch (e) {
    if (isCurrent() && ownsLock()) errorText.value = messageOf(e)
    return false
  } finally {
    workspace.releaseTaskUpdate?.(sid, id, lock, account.owner)
    if (ownsLock()) {
      taskLocks.delete(key); pendingTaskKeys.value.delete(key)
      if (isCurrent()) markTaskBusy(id, false)
    }
  }
}
function openTaskSchedule(task) { if (!uiVisible()) return; editingTaskId.value = task.id; taskScheduleValue.value = toDateTimeLocalInput(task.dueAt) }
function closeTaskSchedule() { editingTaskId.value = null; taskScheduleValue.value = '' }
async function confirmTaskSchedule(task) {
  if (!isValidTaskDueAt(task.dueAt)) { openTaskSchedule(task); return }
  await patchComposerTask(task, { dueAt: task.dueAt, scheduleConfirmed: true })
}
async function saveTaskSchedule(task) {
  const iso = localInputToIsoInstant(taskScheduleValue.value)
  if (!iso) { errorText.value = g('chat.ai.invalidSchedule'); return }
  if (await patchComposerTask(task, { dueAt: iso, scheduleConfirmed: true })) closeTaskSchedule()
}
async function clearTaskSchedule(task) {
  if (await patchComposerTask(task, { dueAt: null, scheduleConfirmed: false })) closeTaskSchedule()
}
async function useSyncedContextOnly() {
  const sid = agent.sessionId
  const context = composerContext()
  if (!context(sid) || !sid || !user.isLoggedIn || workspace.sessionId !== sid || clearingScope.value || busy.value) return
  const isCurrent = () => context(sid) && workspace.sessionId === sid
  clearingScope.value = true; errorText.value = ''
  try {
    await workspace.saveScopeSelection(sid, { targets: [], timeRange: workspace.scopeSelection.timeRange })
  } catch (e) {
    if (isCurrent()) errorText.value = messageOf(e)
  } finally {
    if (isCurrent()) clearingScope.value = false
  }
}
</script>

<style scoped>
.composer-foot{flex:none;padding:4px max(16px,calc((100% - 768px)/2)) max(10px,var(--composer-bottom-inset,env(safe-area-inset-bottom,0px)));background:var(--wb-base,var(--nx-bg));min-width:0;max-width:100%;box-sizing:border-box}
.prompt-box{padding:6px;min-width:0;max-width:100%;box-sizing:border-box;background:var(--field-bg);border-radius:22px;box-shadow:0 0 0 1px var(--field-ring) inset;transition:box-shadow var(--field-ease)}
.prompt-box:hover{box-shadow:0 0 0 1px var(--field-ring-hover) inset}
.prompt-box:focus-within{box-shadow:0 0 0 1px var(--field-ring-focus) inset}
.prompt-row{display:flex;align-items:flex-end;gap:8px}
textarea{display:block;flex:1;min-width:0;resize:none;background:transparent;border:0;outline:0;box-shadow:none;color:var(--field-text);caret-color:var(--field-caret);font:inherit;font-size:13.5px;line-height:20px;min-height:32px;max-height:132px;padding:6px 2px;overflow-y:auto}
/* The outer prompt card owns the field surface and focus ring, never the text area. */
.wb-prompt-card .prompt-row textarea:hover,.wb-prompt-card .prompt-row textarea:focus,.wb-prompt-card .prompt-row textarea:focus-visible{background:transparent;border:0;outline:0;box-shadow:none}
textarea::placeholder{color:var(--field-placeholder)}
.control-line,.tools,.send-tools,.selected-files{display:flex;align-items:center;gap:4px}
.control-line{justify-content:space-between;min-height:26px;margin-top:6px;padding:0 4px}
.tools{min-width:0;flex-wrap:wrap;gap:2px}
.scope-context-tools{display:inline-flex;align-items:center;gap:2px;min-width:0;max-width:100%}
.send-tools{gap:6px;flex:none}
.tool,.send{flex:none;display:grid;place-items:center;border-radius:50%;transition:background-color var(--field-ease),color var(--field-ease),opacity var(--field-ease)}
.tool{width:28px;height:28px;color:var(--field-icon)}
.tool:hover,.tool.on,.tool:focus-visible{color:var(--nx-text-strong);background:var(--field-btn-bg)}
.tool.attach,.send{width:var(--field-btn);height:var(--field-btn)}
.tool.attach{color:var(--field-btn-ink);background:var(--field-btn-bg)}
.tool.attach:hover,.tool.attach:focus-visible{color:var(--nx-text-strong);background:var(--field-btn-bg-hover)}
.send{background:var(--nx-primary);color:var(--nx-on-primary)}
.send:hover:not(:disabled){background:var(--nx-primary-hover)}
.send:disabled{background:var(--nx-primary-disabled-bg);color:var(--nx-primary-disabled-fg)}
.tool:disabled{opacity:.45}
.material-symbols-outlined{font-size:17px}
.tool.attach .material-symbols-outlined,.send .material-symbols-outlined{font-size:18px}
.mcp-entry.el-button{width:28px;height:28px;min-width:0;min-height:0;padding:0;margin:0;color:var(--field-icon);background:transparent;border:0;border-radius:50%}
.mcp-entry.el-button:hover,.mcp-entry.el-button:focus-visible{color:var(--nx-text-strong);background:var(--field-btn-bg)}
.count,.disclosure,.feedback{font:11px/1.5 var(--wb-mono,monospace);color:var(--field-icon)}
.count{padding:0 4px;color:var(--field-placeholder)}
.disclosure{display:flex;gap:6px;flex-wrap:wrap;margin:4px 8px 0}
.selected-files{flex-wrap:wrap;padding:2px 2px 6px}
.selected-files button{display:flex;align-items:center;gap:4px;min-width:0;max-width:100%;overflow-wrap:anywhere;border-radius:13px;padding:3px 9px;font-size:11px;color:var(--field-btn-ink);background:var(--field-btn-bg);transition:background-color var(--field-ease),color var(--field-ease)}
.selected-files button:hover{color:var(--nx-text-strong);background:var(--field-btn-bg-hover)}
.selected-files .material-symbols-outlined{font-size:14px}
.feedback button,.file-row button{text-decoration:underline}
.feedback{margin:5px 8px 0}
.handoff-banner,.scope-pending-banner,.scope-reason-banner{display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;margin:8px 2px 0;padding:8px 12px;border-radius:12px;border:1px solid var(--nx-border);background:var(--nx-surface);font-size:12px;line-height:1.45;color:var(--nx-text-primary)}
.scope-pending-banner{border-color:var(--nx-chat-accent,var(--nx-primary));background:var(--nx-chat-accent-soft,var(--nx-surface-hover))}
.handoff-banner-main,.handoff-banner-actions,.scope-pending-actions{display:inline-flex;align-items:center;gap:6px;flex-wrap:wrap}
.scope-pending-text{flex:1;min-width:160px;font-weight:500;color:var(--nx-text-strong)}
.scope-reason-banner{justify-content:flex-start;color:var(--nx-text-secondary)}
.scope-guide-btn,.scope-primary-btn{padding:4px 10px;border-radius:999px;border:1px solid var(--nx-border);background:var(--nx-surface);color:var(--nx-text-primary);font-size:11.5px;font-weight:500;cursor:pointer}
.scope-guide-btn:hover:not(:disabled){background:var(--nx-surface-hover);color:var(--nx-text-strong)}
.scope-primary-btn{border-color:var(--wb-text-strong,var(--nx-text-strong,var(--nx-primary)));background:var(--wb-text-strong,var(--nx-text-strong,var(--nx-primary)));color:var(--wb-canvas,var(--nx-on-primary))}
.scope-primary-btn:hover:not(:disabled){opacity:.92;color:var(--wb-canvas,var(--nx-on-primary))}
.scope-guide-close{width:24px;height:24px;display:inline-grid;place-items:center;border-radius:50%;color:var(--nx-text-secondary)}
.scope-guide-close:hover{background:var(--nx-surface-hover);color:var(--nx-text-strong)}
.workspace h4{font-weight:600;margin:14px 0 6px}
.workspace-task-head{display:flex;align-items:center;justify-content:space-between;gap:8px;margin-top:14px}
.workspace-task-head h4{margin:0}
.workspace-task-progress{font-size:11px;font-weight:600;color:var(--nx-text-secondary)}
.file-row,.task-row{display:flex;align-items:center;justify-content:space-between;gap:8px;padding:6px 0;overflow-wrap:anywhere}
.file-row.is-highlighted,.task-row-wrap.is-highlighted{padding:6px 8px;border-radius:8px;background:var(--nx-chat-accent-soft,var(--nx-surface-hover))}
.task-row-wrap{display:flex;flex-direction:column;gap:4px;padding:4px 0;border-bottom:1px solid var(--nx-border-subtle)}
.task-done{text-decoration:line-through;color:var(--nx-text-muted)}
.task-meta-line,.task-sched-editor{display:flex;align-items:center;gap:6px;flex-wrap:wrap;padding-left:22px}
.task-meta-text{font-size:11px;color:var(--nx-text-muted)}
.task-sched-pill{font-size:10px;padding:1px 6px;border-radius:999px;border:1px solid var(--nx-border);color:var(--nx-text-secondary)}
.task-sched-pill.is-confirmed{border-color:var(--nx-chat-accent,var(--nx-primary));color:var(--nx-chat-accent,var(--nx-text-strong))}
.task-mini-btn{padding:1px 7px;border-radius:999px;border:1px solid var(--nx-border);background:var(--nx-surface);color:var(--nx-text-secondary);font-size:10.5px;cursor:pointer}
.task-mini-btn:hover:not(:disabled){background:var(--nx-surface-hover);color:var(--nx-text-strong)}
.task-sched-editor input{height:26px;padding:0 6px;border-radius:6px;border:1px solid var(--nx-border);background:var(--nx-surface);color:var(--nx-text-primary);font-size:11px}
.workspace input{accent-color:var(--nx-primary)}
.task-row{justify-content:flex-start}
.composer-foot button:focus-visible{outline:2px solid var(--nx-primary);outline-offset:2px}
.tools :deep(.kb-text){max-width:110px}
@media(max-width:480px){.scope-context-tools :deep(.kb-text){display:none}}
@media(max-width:700px){.composer-foot{padding-inline:10px}.tools :deep(.kb-text){max-width:68px}}
@media(pointer:coarse){textarea{font-size:16px;line-height:24px;min-height:44px;padding:10px 2px}.prompt-box{border-radius:28px}.tool,.tool.attach,.send,.mcp-entry.el-button{width:44px;height:44px}.tools{gap:1px}.tools :deep(.kb-text){display:none}.count{font-size:10px}}
@media(prefers-reduced-motion:reduce){.prompt-box,.tool,.send,.selected-files button{transition:none}}
@media(max-width:768px),(max-width:1024px) and (max-height:480px) and (pointer:coarse){textarea{font-size:16px;min-height:44px}.tool,.tool.attach,.send,.mcp-entry.el-button{width:44px;height:44px}.control-line{align-items:flex-start;gap:4px}.tools{flex:1}.send-tools{align-self:flex-end}.scope-context-tools{flex-wrap:wrap}.selected-files button{max-width:100%;overflow-wrap:anywhere}}
</style>
