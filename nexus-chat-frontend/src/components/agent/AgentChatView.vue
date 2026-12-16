<template>
  <section ref="shell" class="agent-chat-view workbench" :class="{ 'workbench-theme': isWorkbench }" :aria-label="g('agent.title')">
    <header class="controls" data-purpose="chat-header">
      <template v-if="isWorkbench">
        <div class="breadcrumb wb-chat-left">
          <button v-if="isMobile || listCollapsed" type="button" class="wb-hdr-restore" :aria-label="isMobile ? g('common.back') : t('sessions')" :title="isMobile ? g('common.back') : t('sessions')" @click="toggleList"><span class="material-symbols-outlined" aria-hidden="true">{{ isMobile ? 'arrow_back' : 'side_navigation' }}</span></button>
          <svg class="wb-hdr-blob" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M12 2.5C7.2 2.5 4 6.2 4 11.2c0 3.2 1.2 6.8 2.8 8.3.9.8 2-.2 2.9-.8.7-.5 1.5-.5 2.3 0 .8.5 1.6.5 2.3 0 .9.6 2 1.6 2.9.8 1.6-1.5 2.8-5.1 2.8-8.3 0-5-3.2-8.7-8-8.7Z" fill="url(#nxChatHdrGrad)" /><circle cx="9.6" cy="10.8" class="wb-blob-eye" r="1.1" /><circle cx="14.4" cy="10.8" class="wb-blob-eye" r="1.1" /><defs><linearGradient id="nxChatHdrGrad" gradientUnits="userSpaceOnUse" x1="4" x2="20" y1="2.5" y2="20"><stop stop-color="#f472b6" /><stop offset="0.55" stop-color="#d946ef" /><stop offset="1" stop-color="#9333ea" /></linearGradient></defs></svg>
          <h2 class="wb-hdr-name" :title="sessionTitle">{{ sessionTitle }}</h2>
          <span class="wb-hdr-slash" aria-hidden="true">/</span>
          <button type="button" class="wb-hdr-scope" :class="{ pending: workspace.scopeSelection.targets.length > 0 && !workspace.scopeConfirmed, confirmed: workspace.scopeSelection.targets.length > 0 && workspace.scopeConfirmed }" :title="`${scopeLabel} · ${g('agentScope.about')}`" :aria-label="scopeLabel" :disabled="agent.switching" aria-haspopup="dialog" aria-controls="agent-scope-panel" @click="openWorkbenchAction('scope')">
            <span class="wb-scope-tag is-hash" aria-hidden="true">#</span>
            <span class="wb-scope-tag is-at" aria-hidden="true">@</span>
            <span class="wb-scope-text">{{ scopeLabel }}</span>
          </button>
        </div>
        <!-- Strictly 2 primary controls matching code.html: model pill + right panel button -->
        <div class="header-actions wb-chat-right">
          <ModelChannelSwitcher ref="headerModel" :channels="providers.chatProviders" :active-id="selectedProviderId" :label="modelLabel" :effort-label="t('effortUnavailable')" :effort-short="t('effortShort')" variant="header" workbench :disabled="agent.streaming || agent.switching" @select="selectProvider" @manage="providersOpen = true" />
          <el-dropdown trigger="click" placement="bottom-end" popper-class="wb-overlay wb-chat-menu" @command="more">
            <button ref="boardTrigger" type="button" class="wb-panel-btn" :title="`${t('rightPanel')} · ⌘E`" :aria-label="t('rightPanel')" :aria-expanded="executionBoard?.expanded ?? false" :aria-controls="executionBoard?.detailsId">
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M3.75 5.25h16.5m-16.5 13.5h16.5M15 5.25v13.5" stroke-linecap="round" stroke-linejoin="round" /></svg>
              <span v-if="files.length" class="wb-panel-badge">{{ files.length }}</span>
            </button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="artifacts" :disabled="!files.length">{{ t('outputs') }} ({{ files.length }}) · ⌘E</el-dropdown-item>
                <el-dropdown-item command="board">{{ executionBoard?.expanded ? t('hideBoard') : t('board') }}</el-dropdown-item>
                <el-dropdown-item command="reload" :disabled="agent.streaming || agent.switching || refreshing || !agent.sessionId">{{ t('reload') }}</el-dropdown-item>
                <el-dropdown-item command="tune">{{ t('tune') }}</el-dropdown-item>
                <el-dropdown-item command="providers" divided>{{ g('agent.providers.manage') }}</el-dropdown-item>
                <el-dropdown-item command="knowledge">{{ g('agent.knowledge.manage') }}</el-dropdown-item>
                <el-dropdown-item command="memory" :disabled="!agent.sessionId">{{ t('memories') }}</el-dropdown-item>
                <el-dropdown-item command="fullscreen" divided :disabled="!fullscreenSupported">{{ t('fullscreen') }}</el-dropdown-item>
                <el-dropdown-item command="export" :disabled="!agent.hasMessages">{{ g('agent.export') }}</el-dropdown-item>
                <el-dropdown-item command="clear" divided :disabled="agent.streaming || !agent.hasMessages">{{ g('agent.clearMemory') }}</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </template>
      <template v-else>
        <div class="breadcrumb">
          <button type="button" class="icon-btn" :aria-label="isMobile ? g('common.back') : t('sessions')" :title="isMobile ? g('common.back') : t('sessions')" @click="toggleList"><span class="material-symbols-outlined" aria-hidden="true">{{ isMobile ? 'arrow_back' : 'side_navigation' }}</span></button>
          <span class="root-name">{{ g('leftPanel.ai') }} /</span><h2 :title="sessionTitle">{{ sessionTitle }}</h2>
          <span class="state-pill" role="status"><i :class="{ active: currentState === 'running' }"></i>{{ stateLabel }}</span>
        </div>
        <div class="header-actions"><ModelChannelSwitcher ref="headerModel" :channels="providers.chatProviders" :active-id="selectedProviderId" :label="modelLabel" :disabled="agent.streaming || agent.switching" @select="selectProvider" @manage="providersOpen = true" />
        <button type="button" class="output-count" :disabled="!files.length" :title="`${t('outputs')} · ⌘E`" :aria-label="t('outputs')" @click="openLatest"><span class="material-symbols-outlined" aria-hidden="true">folder_zip</span>{{ files.length }}</button>
        <button type="button" class="icon-btn" :disabled="agent.streaming || agent.switching || refreshing || !agent.sessionId" :title="t('reload')" :aria-label="t('reload')" @click="refresh"><span class="material-symbols-outlined" aria-hidden="true">refresh</span></button>
        <button type="button" class="icon-btn" :title="t('tune')" :aria-label="t('tune')" @click="startTuning"><span class="material-symbols-outlined" aria-hidden="true">tune</span></button>
        <el-dropdown trigger="click" @command="more"><button type="button" class="icon-btn" :title="t('more')" :aria-label="t('more')"><span class="material-symbols-outlined" aria-hidden="true">more_vert</span></button><template #dropdown><el-dropdown-menu>
          <el-dropdown-item command="fullscreen" :disabled="!fullscreenSupported">{{ t('fullscreen') }}</el-dropdown-item><el-dropdown-item command="export" :disabled="!agent.hasMessages">{{ g('agent.export') }}</el-dropdown-item><el-dropdown-item command="providers">{{ g('agent.providers.manage') }}</el-dropdown-item><el-dropdown-item command="knowledge">{{ g('agent.knowledge.manage') }}</el-dropdown-item><el-dropdown-item command="memory" :disabled="!agent.sessionId">{{t('memories')}}</el-dropdown-item><el-dropdown-item command="clear" divided :disabled="agent.streaming || !agent.hasMessages">{{ g('agent.clearMemory') }}</el-dropdown-item>
        </el-dropdown-menu></template></el-dropdown></div>
      </template>
    </header>
    <div class="board-dock" :class="{ 'wb-board-dock': isWorkbench }"><AgentExecutionBoard ref="executionBoard" :run="lastReply" :model-label="modelLabel" :compact="isWorkbench" :trigger-element="boardTrigger" @preview="openArtifact" /></div>
    <div class="workbench-chat-surface nx-chat-reference">
      <div ref="feed" class="feed" @scroll.passive="checkScroll"><div class="reading-column">
        <div v-if="(agent.switching || refreshing) && !agent.hasMessages" class="feed-loading">
          <ParticleSphereLoader size="md" :visible="agent.switching || refreshing" :active="agent.switching || refreshing" :aria-label="g('common.loading')" />
        </div>
        <section v-else-if="!agent.hasMessages" class="welcome"><h3>{{ g('agent.welcomeTitle') }}</h3><p>{{ g('agent.welcomeBody') }}</p><div class="suggestions"><button v-for="item in examples" :key="item" type="button" @click="composer?.prefill(g(`agent.examples.${item}`))">{{ g(`agent.examples.${item}`) }} <span aria-hidden="true">↗</span></button></div></section>
        <div v-if="(agent.switching || refreshing) && agent.hasMessages" class="feed-refreshing">
          <ParticleSphereLoader size="sm" :visible="agent.switching || refreshing" :active="agent.switching || refreshing" :aria-label="g('common.loading')" />
        </div>
        <template v-for="msg in agent.messages" :key="msg.id">
          <div v-if="dateMarkers.has(msg.id)" class="date-divider" role="separator" :aria-label="dateMarkers.get(msg.id)"><span aria-hidden="true">{{ dateMarkers.get(msg.id) }}</span></div>
          <article :ref="el => rememberMessage(msg.id, el)" :class="msg.role === 'user' ? 'user-message' : 'assistant-message'">
            <template v-if="msg.role === 'user'">
              <div class="user-copy">
                <p>{{ msg.content }}</p>
                <small v-if="isWorkbench && msg.createdAt">{{ time(msg.createdAt) }}</small>
                <small v-else-if="!isWorkbench">{{ time(msg.createdAt) }}<span v-if="msg.createdAt"> · </span>{{ user.currentUser?.nickname || g('agent.you') }}</small>
              </div>
              <span v-if="!isWorkbench" class="avatar"><img v-if="user.currentUser?.avatar" :src="user.currentUser.avatar" alt="" /><span v-else aria-hidden="true" class="material-symbols-outlined">person</span></span>
            </template>
            <template v-else>
              <svg v-if="isWorkbench" class="wb-msg-blob" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M12 2.5C7.2 2.5 4 6.2 4 11.2c0 3.2 1.2 6.8 2.8 8.3.9.8 2-.2 2.9-.8.7-.5 1.5-.5 2.3 0 .8.5 1.6.5 2.3 0 .9.6 2 1.6 2.9.8 1.6-1.5 2.8-5.1 2.8-8.3 0-5-3.2-8.7-8-8.7Z" fill="url(#nxChatMsgGrad)" /><circle cx="9.6" cy="10.8" class="wb-blob-eye" r="1.1" /><circle cx="14.4" cy="10.8" class="wb-blob-eye" r="1.1" /><defs><linearGradient id="nxChatMsgGrad" gradientUnits="userSpaceOnUse" x1="4" x2="20" y1="2.5" y2="20"><stop stop-color="#f472b6" /><stop offset="0.55" stop-color="#d946ef" /><stop offset="1" stop-color="#9333ea" /></linearGradient></defs></svg>
              <span v-else class="avatar ai" aria-hidden="true"><span class="material-symbols-outlined">smart_toy</span></span>
              <div class="reply">
                <div class="answer-card">
                  <AgentTrace v-if="!isWorkbench && msg.scopeState !== 'unavailable' && (msg.trace?.length || msg.status === 'streaming')" :trace="msg.trace || []" :run-id="msg.runId" :live="msg.status === 'streaming'" :elapsed-ms="msg.elapsedMs" :usage="msg.usage" :status="msg.status" :run="msg" @preview="openArtifact" />
                  <p v-if="msg.scopeState !== 'unavailable' && msg.status === 'streaming' && !msg.content" class="reply-waiting" role="status">{{ t('waitingContent') }}</p>
                  <div v-if="isLivePendingReply(msg)" class="live-pending-loader"><ParticleSphereLoader size="sm" :visible="isLivePendingReply(msg)" :active="isLivePendingReply(msg)" :aria-label="g('common.loading')" /></div>
                  <AgentMarkdown v-if="msg.content" :content="msg.content" :sources="msg.sources || []" @source="s => openSources(msg, s)" />
                  <AgentTrace v-if="isWorkbench && msg.scopeState !== 'unavailable' && hasWorkbenchTrace(msg)" workbench :default-expanded="msg.id === lastReply?.id" :trace="msg.trace || []" :run-id="msg.runId" :live="msg.status === 'streaming'" :elapsed-ms="msg.elapsedMs" :usage="msg.usage" :status="msg.status" :run="msg" @preview="openArtifact" />

              <p v-if="msg.scopeState === 'unavailable'" class="diagnostic" role="status">{{ g('agentScope.resultUnavailable') }}</p>
              <p v-else-if="msg.error" class="diagnostic" role="alert">{{ errorText(msg.error) }}<small>{{ describeModelError(msg.error).detail }}</small></p>
              <p v-else-if="['interrupted','cancelled','limited','failed','partial','stop_requested'].includes(stateOfRun(msg))" class="diagnostic">{{ t('state.' + stateOfRun(msg)) }}<span v-if="msg.finishReason && stateOfRun(msg) !== 'stop_requested'"> · {{ msg.finishReason }}</span></p>
              <CompanionContextNote v-if="msg.scopeState !== 'unavailable'" :show-skills="false" :receipt="msg.trace?.findLast(s => s.kind === 'context') || null" />
              <div v-if="msg.artifacts?.length" class="reply-files"><button v-for="f in msg.artifacts" :key="f.id" type="button" @click="openArtifact(f)"><span class="material-symbols-outlined" aria-hidden="true">draft</span>{{ f.name }}</button></div>
              <div v-if="msg.status !== 'streaming'" class="reply-actions"><button type="button" :disabled="!msg.content" @click="copyAnswer(msg)"><span class="material-symbols-outlined" aria-hidden="true">content_copy</span>{{ t('copy') }}</button><button type="button" :aria-label="t('retry')" :disabled="agent.streaming || agent.switching" @click="retry(msg)"><span class="material-symbols-outlined" aria-hidden="true">refresh</span>{{ t('retry') }}</button><button type="button" :aria-label="t('sources')" @click="openSources(msg)"><span class="material-symbols-outlined" aria-hidden="true">link</span>{{ t('sources') }}</button><button v-if="msg.resumable && msg.runId" :disabled="agent.streaming || agent.switching || waitSeconds(msg.retryAt) > 0" type="button" @click="resume(msg)">{{ waitSeconds(msg.retryAt) > 0 ? g('modelError.retryAfter', { seconds: waitSeconds(msg.retryAt) }) : g('agent.resume') }}</button><button v-if="msg.error && describeModelError(msg.error).settings" type="button" @click="providersOpen = true"><span class="material-symbols-outlined" aria-hidden="true">tune</span>{{ g('modelError.openSettings') }}</button><small v-if="msg.createdAt">{{ time(msg.createdAt) }}</small></div>
            </div>

          </div>
        </template>
      </article>
      </template>
    </div></div>
    <div v-if="showRunStatus" class="run-status" role="status">
      <button type="button" :title="t('locateRun')" @click="locateRun">
        <svg v-if="isWorkbench" class="wb-run-blob" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M12 2.5C7.2 2.5 4 6.2 4 11.2c0 3.2 1.2 6.8 2.8 8.3.9.8 2-.2 2.9-.8.7-.5 1.5-.5 2.3 0 .8.5 1.6.5 2.3 0 .9.6 2 1.6 2.9.8 1.6-1.5 2.8-5.1 2.8-8.3 0-5-3.2-8.7-8-8.7Z" fill="url(#nxChatRunGrad)" /><circle cx="9.6" cy="10.8" class="wb-blob-eye" r="1.1" /><circle cx="14.4" cy="10.8" class="wb-blob-eye" r="1.1" /><defs><linearGradient id="nxChatRunGrad" gradientUnits="userSpaceOnUse" x1="4" x2="20" y1="2.5" y2="20"><stop stop-color="#f472b6" /><stop offset="0.55" stop-color="#d946ef" /><stop offset="1" stop-color="#9333ea" /></linearGradient></defs></svg>
        <span v-else class="material-symbols-outlined" aria-hidden="true">smart_toy</span>
        <span class="wb-run-label">{{ stateLabel }}</span>
        <span class="wb-run-arrow" aria-hidden="true">›</span>
      </button>
    </div>
    <AgentComposer ref="composer" :options="options" :channels="providers.chatProviders" :active-provider-id="selectedProviderId" :model-label="modelLabel" :effort-label="t('effortUnavailable')" :effort-short="t('effortShort')" :workbench="isWorkbench" @select-provider="selectProvider" @manage-providers="providersOpen = true" @manage-kb="kbOpen = true" />
    </div>
    <AgentArtifactDrawer v-if="isWorkbench || drawerOpen" :key="user.currentUser?.id" v-model:visible="drawerOpen" :session-id="agent.sessionId || ''" :artifact="selectedFile" :run="fileRun" :artifacts="files" :class="isWorkbench ? 'wb-overlay wb-artifact-drawer' : undefined" @select="openArtifact" />
    <AgentProviderSettings v-if="isWorkbench || providersOpen" :key="user.currentUser?.id" v-model:visible="providersOpen" :class="isWorkbench ? 'wb-overlay wb-provider-dialog' : undefined" />
    <KnowledgeBaseManager v-if="isWorkbench || kbOpen" :key="user.currentUser?.id" v-model:visible="kbOpen" :class="isWorkbench ? 'wb-overlay wb-knowledge-dialog' : undefined" />
    <el-dialog v-model="memoryOpen" :title="t('memories')" width="min(600px,94vw)" append-to-body destroy-on-close :class="isWorkbench ? 'wb-overlay wb-memory-dialog' : undefined"><AgentMemoryPanel v-if="memoryOpen" :session-id="agent.sessionId || ''" :class="isWorkbench ? 'wb-overlay wb-memory-panel' : undefined" /></el-dialog>
    <el-dialog v-model="tuneOpen" :title="t('tune')" width="min(460px, 92vw)" append-to-body :class="isWorkbench ? 'wb-overlay wb-tune-dialog' : undefined"><form class="params" @submit.prevent="saveTuning"><label>{{ t('temperature') }}<input v-model.number="tuning.temperature" name="temperature" type="number" step="0.1" min="0" max="2" required></label><el-form-item :label="t('tokens')"><el-checkbox :model-value="tuning.maxOutputTokens === null" @change="tuning.maxOutputTokens = $event ? null : 8192">{{ t('autoOutput') }}</el-checkbox><el-input-number v-if="tuning.maxOutputTokens !== null" v-model="tuning.maxOutputTokens" :min="1" :precision="0" :aria-label="t('tokens')" /></el-form-item><p>{{ g('companion.modelSettings.outputNote') }}</p><label>{{ t('iterations') }}<input v-model.number="tuning.maxIterations" name="maxIterations" type="number" min="1" max="12" required></label><button type="submit" class="action-primary">{{ g('common.confirm') }}</button></form></el-dialog>
    <el-dialog v-model="sourceOpen" :title="t('sources')" width="min(560px, 92vw)" append-to-body :class="isWorkbench ? 'wb-overlay wb-source-dialog' : undefined"><div class="source-list"><p v-if="!sourceItems.length">{{ t('noSources') }}</p><section v-for="s in sourceItems" :key="s.id"><strong>[{{ s.id }}] {{ s.title }}</strong><small>{{ s.kind }}</small><p v-if="s.excerpt">{{ s.excerpt }}</p><a v-if="webUrl(s.url)" :href="webUrl(s.url)" target="_blank" rel="noopener noreferrer">{{ s.url }}</a></section></div></el-dialog>
  </section>
</template>

<script setup>
import { computed, inject, nextTick, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import dayjs from 'dayjs'
import { useAgentStore } from '@/stores/agent'
import { describeModelError, useAgentProvidersStore } from '@/stores/agentProviders'
import { useChatStore } from '@/stores/chat'
import { useUserStore } from '@/stores/user'
import { useAgentWorkspaceStore } from '@/stores/agentWorkspace'
import { useSettingsStore } from '@/stores/settings'
import { agentOwnerId } from '@/services/agentApi'
import { executeWorkbenchHandoff, isLivePendingAgentReply } from '@/components/chat/chatAi.mjs'
import ParticleSphereLoader from '@/components/common/ParticleSphereLoader.vue'
import '@/styles/chat-reference.css'
import AgentComposer from './AgentComposer.vue'
import AgentTrace from './AgentTrace.vue'
import AgentExecutionBoard from './AgentExecutionBoard.vue'
import AgentMarkdown from './AgentMarkdown.vue'
import AgentArtifactDrawer from './AgentArtifactDrawer.vue'
import AgentProviderSettings from './AgentProviderSettings.vue'
import CompanionContextNote from '../companion/CompanionContextNote.vue'
import AgentMemoryPanel from './AgentMemoryPanel.vue'
import ModelChannelSwitcher from './ModelChannelSwitcher.vue'
import KnowledgeBaseManager from './KnowledgeBaseManager.vue'
import { buildRunPresentation } from './runPresentation.js'
import { processMessages } from './processMessages.js'

const { t: g } = useI18n({ useScope:'global' })
const { t } = useI18n({ useScope:'local', messages: {
  en:{state:processMessages.en.state,sessions:'Show or hide sessions',server:'Server default',reload:'Reload conversation',tune:'Tune request',more:'More actions',rightPanel:'Right panel & actions',fullscreen:'Toggle fullscreen',outputs:'Preview artifacts',copy:'Copy answer',retry:'Retry answer',sources:'Sources',noSources:'No sources were recorded for this answer.',temperature:'Temperature',tokens:'Maximum output tokens',autoOutput:'Auto (provider contract)',iterations:'Maximum model rounds',memories:'Session memory',today:'Today',yesterday:'Yesterday',waitingContent:'Waiting for reply content…',locateRun:'Locate this run in the conversation',effortUnavailable:'Reasoning effort is not connected.',effortShort:'default',scopeNone:'No scope selected',scopePending:'Confirm · {n} scope',scopeConfirmed:'Confirmed · {n} scope',board:'Execution board',hideBoard:'Hide execution board'},
  zh:{state:processMessages.zh.state,sessions:'展开或收起会话列表',server:'服务端默认模型',reload:'刷新会话',tune:'参数调优',more:'更多操作',rightPanel:'右侧面板与操作',fullscreen:'切换全屏',outputs:'预览产物',copy:'复制全文',retry:'重新推理',sources:'引用溯源',noSources:'这条回答没有记录可核查的来源。',temperature:'温度',tokens:'最大输出 Tokens',autoOutput:'自动（按服务商合同）',iterations:'最大调用轮数',memories:'会话记忆',today:'今天',yesterday:'昨天',waitingContent:'等待回复内容…',locateRun:'定位本轮消息',effortUnavailable:'思考档位暂未接入，仅支持参数调优。',effortShort:'未接入',scopeNone:'未选读取范围',scopePending:'待确认 · {n} 个范围',scopeConfirmed:'已确认 · {n} 个范围',board:'执行看板',hideBoard:'收起执行看板'}
} })
const agent = useAgentStore(), providers = useAgentProvidersStore(), workspace = useAgentWorkspaceStore(), chat = useChatStore(), user = useUserStore(), settings = useSettingsStore()
const isMobile = inject('isMobile', ref(false)), toggleList = inject('toggleList', () => {}), listCollapsed = inject('listCollapsed', ref(false)), activeView = inject('activeView', ref('ai'))
const isWorkbench = computed(() => activeView.value === 'ai')
// Show workbench trace card for live runs, non-trivial stages/tools/reasoning,
// metadata carrying real scope/task/agent/usage/evidence, or non-done outcomes;
// hide only plain completed turns whose trace holds bare meta/delta/done frames.
function hasWorkbenchTrace(msg) {
  if (msg.status === 'streaming') return true
  if (msg.error || msg.usage || msg.sources?.length || msg.artifacts?.length) return true
  if (msg.status && msg.status !== 'done' && msg.status !== 'succeeded') return true
  return Boolean(msg.trace?.some(s => (s.kind !== 'meta' && s.kind !== 'delta' && s.kind !== 'done') || (s.kind === 'meta' && (s.scope || s.task || s.agentId))))
}
const shell = ref(null), composer = ref(null), headerModel = ref(null), boardTrigger = ref(null), executionBoard = ref(null), feed = ref(null), follow = ref(true)
const messageElements = new Map()
function rememberMessage(id, element) { if (element) messageElements.set(id, element); else messageElements.delete(id) }
function locateRun() { messageElements.get(lastReply.value?.id)?.scrollIntoView({ block: 'end', behavior: 'auto' }) }
const memoryOpen = ref(false)
const drawerOpen = ref(false), sourceOpen = ref(false), kbOpen = ref(false), providersOpen = ref(false), tuneOpen = ref(false), refreshing = ref(false)
const sourceItems = ref([]), selectedFile = ref(null), fileRun = ref(null)
const examples = ['summarize','weeklyReport','quickReply']
const options = reactive({ temperature:0.2, maxOutputTokens:null, maxIterations:6 }), tuning = reactive({ ...options })
const lastReply = computed(() => agent.messages.findLast(m => m.role === 'assistant') || null)
const files = computed(() => agent.messages.flatMap(m => m.artifacts || []))
const activeChannel = computed(() => providers.chatProviders.find(x => x.id === agent.activeProviderId) || providers.defaultProvider || null)
const selectedProviderId = computed(() => agent.activeProviderId ?? activeChannel.value?.id ?? null)
const modelLabel = computed(() => { const p = activeChannel.value; return p ? [p.displayName || p.provider,p.defaultModel].filter(Boolean).join(' · ') : t('server') })
const scopeLabel = computed(() => { const n = workspace.scopeSelection.targets.length; return n ? t(workspace.scopeConfirmed ? 'scopeConfirmed' : 'scopePending', { n }) : t('scopeNone') })
const sessionTitle = computed(() => agent.activeSession?.title || g('agent.title'))
const stateOfRun = run => buildRunPresentation(run.trace || [], { runId: run.runId, status: run.status, live: agent.streaming && run.status === 'streaming' }).summary.state
const currentState = computed(() => { const run = lastReply.value; return run ? stateOfRun(run) : agent.streaming ? 'unknown' : 'idle' })
const stateLabel = computed(() => t('state.' + currentState.value))
const showRunStatus = computed(() => Boolean(lastReply.value && lastReply.value.scopeState !== 'unavailable' && (agent.streaming || ['queued','running','waiting_tool','waiting_approval','stop_requested'].includes(currentState.value))))
const isLivePendingReply = msg => isLivePendingAgentReply(msg, {
  lastReplyId: lastReply.value?.id,
  streaming: agent.streaming,
  runState: stateOfRun(msg)
})
// f387 elapsedMs can include the client's measured fallback; the new status bar
// does not present it as a backend-reported clock. Existing trace telemetry stays intact.
const time = date => settings.format(date, 'HH:mm')
const dateMarkers = computed(() => {
  const markers = new Map(); let previous = ''
  for (const msg of agent.messages) {
    if (msg.createdAt == null || msg.createdAt === '') { previous = ''; continue }
    const date = dayjs(msg.createdAt)
    if (!date.isValid()) { previous = ''; continue }
    const key = date.format('YYYY-MM-DD')
    if (key !== previous) markers.set(msg.id, date.isSame(dayjs(), 'day') ? t('today') : date.isSame(dayjs().subtract(1, 'day'), 'day') ? t('yesterday') : date.format('YYYY-MM-DD'))
    previous = key
  }
  return markers
})
// Declining a confirmation dialog is a decision, not a failure to report.
const fail = e => { if (e !== 'cancel' && e !== 'close') ElMessage.error(e?.response?.data?.message || e?.message || g('common.failed')) }
const fullscreenSupported = typeof document !== 'undefined' && typeof document.documentElement?.requestFullscreen === 'function'
function errorText(error) { const described = describeModelError(error); return described.key ? g(described.key) : described.fallback }
// Continuing a rate-limited turn waits for as long as the backend asked. The clock only
// re-enables the button; it never resumes anything itself.
const waitNow = ref(Date.now())
let waitTimer = 0
const waitSeconds = retryAt => Math.max(0, Math.ceil(((retryAt || 0) - waitNow.value) / 1000))
watch(() => Math.max(0, ...agent.messages.map(m => m.retryAt || 0)), until => {
  clearInterval(waitTimer); waitNow.value = Date.now()
  if (until <= waitNow.value) return
  waitTimer = setInterval(() => { waitNow.value = Date.now(); if (waitNow.value >= until) clearInterval(waitTimer) }, 1000)
}, { immediate: true })
function webUrl(url) { if (!url) return null; try { const p = new URL(url); return ['http:','https:'].includes(p.protocol) ? p.href : null } catch { return null } }
function startTuning() { Object.assign(tuning, options); tuneOpen.value = true }
function saveTuning() { Object.assign(options,tuning); tuneOpen.value = false }
function selectProvider(id) { if (id === 'settings') providersOpen.value = true; else if (!agent.streaming && !agent.switching && providers.chatProviders.some(p => p.id === id)) agent.setActiveProviderId(id) }
// Only opening methods are public. Dialog state stays in this view; scope/files/MCP stay in Composer.
function openWorkbenchAction(action) {
  if (!isWorkbench.value || !user.isLoggedIn) return false
  if (action === 'providers') providersOpen.value = true
  else if (action === 'knowledge') kbOpen.value = true
  else if (action === 'memory') { if (!agent.sessionId) return false; memoryOpen.value = true }
  else if (action === 'tune') startTuning()
  else if (action === 'scope') return composer.value?.openScope() ?? false
  else if (action === 'workspace' || action === 'files' || action === 'tasks') { if (!composer.value || agent.switching) return false; composer.value.openWorkspace() }
  else if (action === 'mcp') return composer.value?.openMcp() ?? false
  else if (action === 'artifacts') { if (!files.value.length) return false; openLatest() }
  else return false
  return true
}

async function refresh() { refreshing.value = true; try { await Promise.all([agent.refreshActiveSession(), workspace.load(agent.sessionId)]) } catch(e) { fail(e) } finally { refreshing.value = false } }
async function copyAnswer(msg) { try { await navigator.clipboard.writeText(msg.content); ElMessage.success(g('agent.copied')) } catch(e) { fail(e) } }
async function retry(msg) { try { await agent.retryMessage(msg.id) } catch(e) { fail(e) } }
async function resume(msg) { try { await agent.resumeMessage(msg.id) } catch(e) { fail(e) } }
function openSources(msg, selected) { const list = msg.sources || []; sourceItems.value = selected ? list.filter(s => s.id === selected.id) : list; sourceOpen.value = true }
function openArtifact(artifact) {
  if (!artifact) return
  const run = agent.messages.find(m => m.artifacts?.some(f => f.id === artifact.id))
  if (!run) return
  fileRun.value = run; selectedFile.value = run.artifacts.find(f => f.id === artifact.id); drawerOpen.value = true
}
function openLatest() { openArtifact(files.value.at(-1)) }
function shortcut(e) {
  if (e.defaultPrevented || activeView.value !== 'ai' || !(e.metaKey || e.ctrlKey) || e.key.toLowerCase() !== 'e' || e.altKey || !files.value.length || drawerOpen.value || sourceOpen.value || kbOpen.value || providersOpen.value || tuneOpen.value || memoryOpen.value) return
  e.preventDefault(); openLatest()
}
async function more(cmd) {
  try {
    if (cmd === 'artifacts' && files.value.length) openLatest()
    if (cmd === 'board') executionBoard.value?.toggle()
    if (cmd === 'reload') await refresh()
    if (cmd === 'tune') startTuning()
    if (cmd === 'providers') providersOpen.value = true
    if (cmd === 'knowledge') kbOpen.value = true
    if (cmd === 'memory') memoryOpen.value = true
    if (cmd === 'fullscreen') { if (document.fullscreenElement) await document.exitFullscreen(); else await document.documentElement.requestFullscreen() }
    if (cmd === 'clear') {
      const sid = agent.sessionId, account = user.captureSession(), view = activeView.value
      try { await ElMessageBox.confirm(g('agent.clearConfirm'),g('agent.clearMemory'), { customClass: isWorkbench.value ? 'wb-overlay wb-confirm-dialog' : '' }) } catch { return }
      const current = user.captureSession()
      if (agent.sessionId !== sid || activeView.value !== view || current.revision !== account.revision || current.owner !== account.owner || current.token !== account.token || current.storedToken !== account.storedToken || current.storedUser !== account.storedUser) return // late confirmation cannot clear another account, view, or session
      await agent.clearConversation(); await workspace.load(agent.sessionId); ElMessage.success(g('agent.cleared'))
    }
    if (cmd === 'export') {
      const text = agent.messages.map(m => `## ${m.role === 'user' ? g('agent.you') : g('agent.title')}\n\n${m.content}`).join('\n\n')
      const url = URL.createObjectURL(new Blob([`# ${sessionTitle.value}\n\n${text}\n`], {type:'text/markdown;charset=utf-8'}))
      const link = document.createElement('a'); link.href = url; link.download = `${sessionTitle.value.replace(/[\\/:*?"<>|]/g, '_')}.md`; link.click(); setTimeout(() => URL.revokeObjectURL(url), 1000)
    }
  } catch(e) { fail(e) }
}
function closeOwnedPanels() {
  memoryOpen.value = drawerOpen.value = sourceOpen.value = kbOpen.value = providersOpen.value = tuneOpen.value = false
  selectedFile.value = fileRun.value = null; sourceItems.value = []; headerModel.value?.close?.(); composer.value?.closePanels(); executionBoard.value?.close()
}
watch(activeView, (view, previous) => { if (previous === 'ai' && view !== 'ai') closeOwnedPanels() })
watch(() => [user.currentUser?.id, user.token], closeOwnedPanels, { flush: 'sync' })
function checkScroll() { const el = feed.value; if (el) follow.value = el.scrollHeight - el.scrollTop - el.clientHeight < 80 }
function bottom() { const el = feed.value; if (el) el.scrollTo({ top:el.scrollHeight, behavior:'auto' }) }
watch(() => agent.sessionId, sid => {
  memoryOpen.value = false; drawerOpen.value = sourceOpen.value = false; selectedFile.value = fileRun.value = null; sourceItems.value = []; follow.value = true; messageElements.clear(); executionBoard.value?.close()
  workspace.load(sid).catch(fail) // uploads and tasks belong to the session now shown
})
watch(() => agent.messages.length, async () => { await nextTick(); if (agent.hasMessages) bottom() })
watch(() => { const m = lastReply.value; return [m?.content?.length,m?.trace?.length,m?.trace?.at(-1)?.text?.length] }, async () => { if (follow.value) { await nextTick(); bottom() } })
let alive = true
let mountHydration = Promise.resolve()
onMounted(() => {
  window.addEventListener('keydown', shortcut)
  mountHydration = (async () => {
    try { await Promise.all([providers.fetchAll(), agent.hydrateActiveSession()]); /* Older pickers also stored embedding credential IDs. Never send those for chat. */ if (!providers.lastError && !providers.chatProviders.some(p => p.id === agent.activeProviderId)) agent.setActiveProviderId(providers.defaultProvider?.id ?? null); if (agent.sessionId) await workspace.load(agent.sessionId) } catch(e) { fail(e) }
  })()
})
onUnmounted(() => { alive = false; clearInterval(waitTimer); messageElements.clear(); window.removeEventListener('keydown', shortcut) })

function prepareHandoff({ sid, targets, chatType = null, draftText, attachmentId = null, attachmentName = '', taskCount = 0, isCurrent: callerCurrent } = {}) {
  const startOwner = agentOwnerId()
  const startRevision = user.captureSession().revision
  return executeWorkbenchHandoff({
    sid,
    targets,
    chatType,
    draftText,
    attachmentId,
    attachmentName,
    taskCount,
    waitReady: () => mountHydration,
    isCurrent: () =>
      alive &&
      activeView.value === 'ai' &&
      startOwner != null &&
      agentOwnerId() === startOwner &&
      user.captureSession().revision === startRevision &&
      agent.sessionId === sid &&
      (typeof callerCurrent !== 'function' || callerCurrent()),
    workspace,
    nextTick,
    prefill: (text, meta) => {
      if (!composer.value) return false
      composer.value.prefill(text, meta)
      return true
    }
  })
}
defineExpose({ openWorkbenchAction, prepareHandoff })
</script>

<style scoped>
.workbench{--wb-base:var(--nx-bg);--wb-panel:var(--nx-surface);--wb-card:var(--nx-surface-deep);--wb-line:var(--nx-border);--wb-mono:'JetBrains Mono',ui-monospace,monospace;display:flex;flex-flow:column;flex:1;min-width:0;height:100%;min-height:0;background:var(--wb-base);color:var(--nx-text-primary);overflow:hidden;font-family:'Geist Sans',system-ui,sans-serif}.controls{display:flex;align-items:center;justify-content:space-between;gap:8px;flex:none;min-height:44px;border-bottom:1px solid var(--wb-line);padding:3px 14px;background:var(--nx-bg-rail)}.breadcrumb,.header-actions,.state-pill,.model-btn,.output-count,.reply-actions,.reply-files{display:flex;align-items:center;gap:6px}.breadcrumb{min-width:0}.breadcrumb h2,.root-name,.model-text{font:12px/1.5 var(--wb-mono);overflow:hidden;white-space:nowrap;text-overflow:ellipsis}.root-name{color:var(--nx-text-muted);flex:none}.state-pill,.output-count,.model-btn,.icon-btn{border-radius:5px}.state-pill,.output-count,.model-btn{font:11px/1.4 var(--wb-mono);background:var(--nx-surface);border:1px solid var(--nx-border);color:var(--nx-text-primary);padding:3px 6px}.state-pill{white-space:nowrap;font-size:10px;gap:4px}.state-pill i{display:inline-block;background:var(--nx-text-muted);width:5px;height:5px;border-radius:50%}.state-pill i.active{background:var(--nx-primary)}.icon-btn{display:grid;place-items:center;width:28px;height:28px;flex:none;color:var(--nx-text-secondary)}.header-actions{flex:none}.model-text{max-width:150px;font-size:11px}.material-symbols-outlined{font-size:17px}.controls button:hover,.reply-actions button:hover,.suggestions button:hover,.reply-files button:hover{background:var(--nx-surface-hover);color:var(--nx-text-strong)}.workbench button:focus-visible{outline:2px solid var(--nx-primary);outline-offset:2px}.workbench button:disabled{opacity:.4;cursor:not-allowed}.board-dock{position:relative;z-index:3;flex:none;min-width:0;padding:8px 16px 0}.board-dock>*{max-width:1120px;margin:0 auto}
.feed{flex:1;min-height:0;overflow:auto;overscroll-behavior:contain;overflow-anchor:none;scrollbar-width:thin;scrollbar-color:var(--nx-border-strong) transparent;padding:16px}.reading-column{max-width:1120px;margin:0 auto;display:grid;gap:22px;min-width:0;padding-bottom:4px}.welcome h3{font-size:20px;font-weight:600;color:var(--nx-text-strong)}.welcome p,.source-list p{margin:7px 0;color:var(--nx-text-secondary);font-size:14px;line-height:1.6}.suggestions,.reply-files{display:flex;gap:6px;flex-wrap:wrap}.suggestions{margin-top:10px}.suggestions button,.reply-files button{font-size:12px;background:var(--nx-surface);border:1px solid var(--nx-border);color:var(--nx-text-primary);border-radius:16px;padding:4px 9px;overflow-wrap:anywhere}.user-message,.assistant-message{display:flex;align-items:flex-start;gap:10px;min-width:0}.user-message{justify-content:flex-end;padding-left:32px}.user-copy{min-width:0;text-align:right;max-width:84%}.user-copy p{text-align:start;background:var(--nx-surface-card);border:1px solid var(--nx-border);color:var(--nx-text-primary);padding:10px 14px;border-radius:14px 3px 14px 14px;white-space:pre-wrap;overflow-wrap:anywhere;font-size:14px;line-height:1.6}.user-copy small,.reply-actions small,.source-list small{font:10.5px/1.5 var(--wb-mono);color:var(--nx-text-muted)}.avatar{flex:none;display:grid;place-items:center;border:1px solid var(--nx-border);border-radius:50%;width:30px;height:30px;background:var(--nx-surface-hover);color:var(--nx-text-primary);overflow:hidden}.avatar img{width:100%;height:100%;object-fit:cover}.reply{display:grid;gap:9px;flex:1;min-width:0}.answer-card{max-width:768px;background:var(--nx-surface);border:1px solid var(--nx-border);color:var(--nx-text-primary);padding:14px;border-radius:12px}.reply-actions,.reply-files{margin-top:10px}.reply-actions{flex-wrap:wrap;border-top:1px solid var(--nx-border-subtle);padding-top:5px;gap:4px}.reply-actions button,.reply-files button{display:inline-flex;align-items:center;gap:3px}.reply-actions button{font-size:11px;padding:4px;border-radius:4px;color:var(--nx-text-secondary)}.reply-actions small{margin-left:auto}.reply-actions .material-symbols-outlined,.reply-files .material-symbols-outlined{font-size:14px}.diagnostic{font-size:13px;padding:6px 0;overflow-wrap:anywhere}.source-list section{display:grid;gap:4px;padding:10px 0;border-bottom:1px solid var(--nx-border)}.source-list p{white-space:pre-wrap}.source-list a{overflow-wrap:anywhere;text-decoration:underline;color:var(--nx-text-strong)}.params{display:grid;gap:12px}.params label{display:grid;gap:4px}.params input{height:36px;padding:0 14px;border-radius:var(--field-radius);background:var(--field-bg);box-shadow:0 0 0 1px var(--field-ring) inset;color:var(--field-text);caret-color:var(--field-caret);font-size:13.5px;transition:box-shadow var(--field-ease)}.params input:hover{box-shadow:0 0 0 1px var(--field-ring-hover) inset}.params input:focus{box-shadow:0 0 0 1px var(--field-ring-focus) inset}.params .action-primary{height:36px;padding:0 16px;border-radius:999px}.action-primary{background:var(--nx-primary);color:var(--nx-on-primary-strong);padding:7px 11px;border-radius:5px}.reading-column>*{min-width:0}@media(max-width:1120px){.root-name{display:none}.model-text{max-width:105px}}@media(max-width:850px){.state-pill{display:none}.model-text{max-width:80px}.controls{padding-inline:7px}.header-actions{gap:3px}}@media(max-width:650px){.model-text,.root-name{display:none}.board-dock{padding:6px 10px 0}.feed{padding:10px}.reading-column{gap:16px}.user-message{padding-left:16px}.assistant-message{gap:5px}.assistant-message>.avatar{display:none}.answer-card{padding:10px}.breadcrumb h2{font-size:11px}}
@media(pointer:coarse){.icon-btn,.reply-actions button,.model-btn,.output-count{min-height:44px}.icon-btn{min-width:38px}.user-copy p{font-size:16px}}
.workbench-chat-surface{flex:1;min-height:0;min-width:0;display:flex;flex-direction:column;background:var(--nx-chat-canvas,var(--wb-base))}
.workbench-chat-surface .feed{background:var(--nx-chat-canvas,var(--wb-base))}
.workbench-chat-surface :deep(.composer-foot){background:var(--nx-chat-canvas,var(--wb-base,var(--nx-bg)))}
.workbench-chat-surface .user-copy p{background:var(--nx-chat-bubble-out-bg,var(--nx-surface-card));border-color:var(--nx-chat-bubble-out-border,var(--nx-border));color:var(--nx-chat-bubble-out-text,var(--nx-text-primary))}
.workbench-chat-surface .answer-card{background:var(--nx-chat-bubble-in-bg,var(--nx-surface));border-color:var(--nx-chat-bubble-in-border,var(--nx-border));color:var(--nx-chat-bubble-in-text,var(--nx-text-primary))}
.feed-loading{min-height:180px;display:flex;align-items:center;justify-content:center;color:var(--nx-text-strong)}
.feed-refreshing{display:flex;align-items:center;justify-content:center;padding:2px 0;color:var(--nx-text-strong)}
.live-pending-loader{display:inline-flex;align-items:center;padding:4px 2px;color:var(--nx-text-strong)}
.diagnostic small{display:block;margin-top:2px;font-family:var(--wb-mono);font-size:11px;opacity:.6}
@media(max-width:768px),(max-width:1024px) and (max-height:480px) and (pointer:coarse){.controls{flex-wrap:wrap;padding:4px 8px}.breadcrumb{flex:1 1 100%}.header-actions{width:100%;min-width:0;justify-content:flex-end;gap:4px}.icon-btn,.output-count{min-width:44px;min-height:44px}.params input{font-size:16px;min-height:44px}.params .action-primary{min-height:44px}.feed{overflow-x:hidden}}
</style>
