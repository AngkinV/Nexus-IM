<template>
  <div class="middle-panel" :class="{ 'module-middle': !isAiAssistant }">
    <div class="middle-panel-content" :inert="creationVisible" :aria-hidden="creationVisible || undefined">
    <!-- External targets have their own entry; the internal session keeps its mounted state. -->
    <template v-if="isAiAssistant || isTerminalDetail">
      <ExternalTerminalDetail v-if="isTerminalDetail" />
      <AgentChatView v-if="isAiAssistant" :key="navigationGeneration" v-show="!isTerminalDetail" ref="agentChatRef" />
    </template>

    <!-- Prism c2 / c3: directory detail cards for the selected contact / group -->
    <ContactDetail
      v-else-if="detailContact"
      :contact="detailContact"
      @message="openContactChat"
      @call="callContact"
      @remove="removeContact"
      @select="selectMutual"
      @close="selectedContactId = null"
    />
    <GroupDetail
      v-else-if="detailGroup"
      :group="detailGroup"
      @enter="enterGroup"
      @close="selectedGroupId = null"
    />

    <div v-else-if="isImConversation" class="chat-stage nx-chat-reference">
      <!-- Conversation header — Prism 56px bar -->
      <header class="chat-header">
        <div class="header-info" @click="toggleRightPanel">
          <button v-if="isMobile" class="mobile-back-btn" :aria-label="$t('common.back')" @click.stop="handleMobileBack">
            <span class="material-symbols-outlined">arrow_back</span>
          </button>

          <!-- The message blade is folded into its ribbon: offer a restore. -->
          <button
            v-if="!isMobile && listCollapsed"
            class="action-btn blade-restore-btn"
            :title="$t('leftPanel.expandList')"
            :aria-label="$t('leftPanel.expandList')"
            @click.stop="toggleList"
          >
            <span class="material-symbols-outlined">dock_to_left</span>
          </button>

          <div class="avatar-wrapper">
            <div class="avatar-frame">
              <IdentityAvatar :src="chatStore.activeChat.avatarUrl || chatStore.activeChat.avatar" :entity-id="chatStore.activeChat.id" :label="chatStore.activeChat.name" :kind="isGroup(chatStore.activeChat.type) ? 'group' : 'user'" class="chat-avatar" />
            </div>
            <PresenceDot class="status-dot" :value="chatPresence(chatStore.activeChat)" :type="chatStore.activeChat.type" />
          </div>

          <div class="chat-meta">
            <div class="name-row">
              <span class="chat-name">{{ chatStore.activeChat.name }}</span>
              <span v-if="isGroup(chatStore.activeChat.type)" class="role-chip">
                {{ t('chat.memberCount', { n: chatStore.activeChat.memberCount || 0 }) }}
              </span>
            </div>
            <div class="status-row">
              <PresenceDot class="status-pip" :value="chatPresence(chatStore.activeChat)" :type="chatStore.activeChat.type" />
              <span class="chat-status">
                <template v-if="isGroup(chatStore.activeChat.type)">
                  {{ chatStore.activeChat.memberCount || 0 }} {{ $t('group.members') }}
                </template>
                <template v-else>
                  {{ chatPresence(chatStore.activeChat) === null ? '' : $t(chatPresence(chatStore.activeChat) === true ? 'chat.activeNow' : 'chat.offline') }}
                </template>
              </span>
              <span class="chat-status" role="status" aria-live="polite" :aria-busy="readStateBusy" :title="readStateDetail">{{ readStateText }}</span>
            </div>
          </div>
        </div>

        <div class="header-actions">
          <el-button text size="small" :loading="readStateBusy" aria-label="只读刷新当前聊天的服务端读状态" @click="refreshReadState">读状态</el-button>
          <el-button text size="small" :disabled="aiActionBusy || props.handoffBusy || agentStore.streaming"
            aria-label="总结未读：先只读核验当前聊天，再明确确认一次读取范围" @click="handleUnreadSummary">总结未读</el-button>
          <button
            type="button"
            class="action-btn action-btn--ai"
            :title="$t('chat.ai.summarize')"
            :aria-label="$t('chat.ai.summarize')"
            :disabled="aiActionBusy || props.handoffBusy"
            @click="handleChatAiAction('summary')"
          >
            <span class="material-symbols-outlined" aria-hidden="true">summarize</span>
            <span class="action-btn-label">{{ $t('chat.ai.summarize') }}</span>
          </button>
          <button
            type="button"
            class="action-btn action-btn--ai"
            :title="$t('chat.ai.todoExtract')"
            :aria-label="$t('chat.ai.todoExtract')"
            :disabled="aiActionBusy || props.handoffBusy"
            @click="handleChatAiAction('todos')"
          >
            <span class="material-symbols-outlined" aria-hidden="true">checklist</span>
            <span class="action-btn-label">{{ $t('chat.ai.todoExtract') }}</span>
          </button>
          <button
            type="button"
            class="action-btn action-btn--ai"
            :title="$t('chat.ai.replySuggest')"
            :aria-label="$t('chat.ai.replySuggest')"
            :disabled="aiActionBusy || props.handoffBusy || !suggestTargetMessageId"
            @click="handleChatAiAction('reply', { targetMessageId: suggestTargetMessageId })"
          >
            <span class="material-symbols-outlined" aria-hidden="true">quickreply</span>
            <span class="action-btn-label">{{ $t('chat.ai.replySuggest') }}</span>
          </button>
          <AgentScopePanel
            :chat-id="chatStore.activeChat.id"
            :submitting="aiActionBusy || props.handoffBusy"
            :message-author-context="messageAuthorInfo"
            :message-author-loading="messageAuthorLoading"
            :message-author-error="messageAuthorError"
            @message-author-load="loadMessageAuthor"
            @message-author-bind="bindMessageAuthor"
            @message-author-selection-changed="messageAuthorVerified = false"
          />
          <div class="action-divider"></div>
          <button class="action-btn" :title="$t('chat.audioCall')" :aria-label="$t('chat.audioCall')" @click="startAudioCall" :disabled="!canCall">
            <span class="material-symbols-outlined">call</span>
          </button>
          <button class="action-btn" :title="$t('chat.videoCall')" :aria-label="$t('chat.videoCall')" @click="startVideoCall" :disabled="!canCall">
            <span class="material-symbols-outlined">videocam</span>
          </button>
          <div class="action-divider"></div>
          <button class="action-btn" @click="requestSearch" :title="$t('group.searchMessages')" :aria-label="$t('group.searchMessages')">
            <span class="material-symbols-outlined">search</span>
          </button>
          <button class="action-btn" @click="toggleRightPanel" :title="$t('chat.moreInfo')" :aria-label="$t('chat.moreInfo')">
            <span class="material-symbols-outlined">info</span>
          </button>
        </div>
      </header>

      <ChatAiActions
        ref="chatAiRef"
        :chat="chatStore.activeChat"
        :messages="currentMessages"
        :reply-to-message="replyToMessage"
        :message-author-context="messageAuthorVerified ? messageAuthorInfo : null"
        :owned-read-state="currentOwnedRead"
        :handoff-busy="props.handoffBusy"
        @update:busy="aiActionBusy = $event"
        @handoff="emit('handoffToWorkbench', $event)"
        @prefill-input="handlePrefillInput"
        @message-published="handleAiMessagePublished"
        @agent-message-published="handleAgentMessagePublished"
        @locate-summary-source="handleSummarySource"
        @owned-read-state="handleOwnedReadState"
        @unread-summary-active="unreadSummaryActive = $event"
      />

      <!-- Message stream -->
      <div class="messages-container">
        <div class="grid-overlay"></div>

        <!-- Cached list refresh indicator (non-blocking, local sm loader) -->
        <div v-if="isLoadingMessages && currentMessages.length" class="msg-refresh-indicator">
          <ParticleSphereLoader
            size="sm"
            :visible="isLoadingMessages && currentMessages.length > 0"
            :active="isLoadingMessages && currentMessages.length > 0"
            :aria-label="$t('chat.refreshingMessages')"
          />
        </div>

        <!-- Loading (cold start) -->
        <div v-if="isLoadingMessages && !currentMessages.length" class="msg-state msg-state--loading">
          <ParticleSphereLoader
            size="md"
            :visible="isLoadingMessages && !currentMessages.length"
            :active="isLoadingMessages && !currentMessages.length"
            :aria-label="$t('common.loading')"
          />
        </div>
        <!-- Load error -->
        <div v-else-if="messageLoadError && !currentMessages.length" class="msg-state">
          <span class="material-symbols-outlined msg-state-icon msg-state-icon--error">cloud_off</span>
          <p class="msg-state-text">{{ $t('chat.messagesLoadFailed') }}</p>
          <button class="msg-retry" @click="retryLoadMessages">{{ $t('common.retry') }}</button>
        </div>
        <!-- Empty conversation -->
        <div v-else-if="!currentMessages.length" class="msg-state">
          <span class="material-symbols-outlined msg-state-icon">forum</span>
          <p class="msg-state-text">{{ $t('chat.noMessagesYet') }}</p>
        </div>
        <!-- Messages -->
        <MessageList ref="messageListRef"
          v-else
          :messages="currentMessages"
          :chat-id="chatStore.activeChat.id"
          :has-older="hasOlder"
          :loading-older="loadingOlder"
          :agent-draft-binding="agentDraftBinding"
          :agent-draft-busy="aiActionBusy || props.handoffBusy || !workspace.scopeConfirmed"
          :summary-busy="aiActionBusy || props.handoffBusy || agentStore.streaming"
          :summary-context-key="summaryGestureContextKey"
          @load-more="loadMoreMessages"
          @reply="handleReply"
          @edit="handleEditMessage"
          @recall="handleRecallMessage"
          @react="handleReactMessage"
          @view-edit-history="handleViewEditHistory"
          @resend="handleResend"
          @suggest-reply="handleSuggestReply"
          @agent-draft="handleAgentDraft"
          @summary-from="handleSummaryFrom"
          @visible-ready="handleVisibleReady"
        />
      </div>

      <!-- Composer -->
      <div class="input-area">
        <MessageInput
          ref="messageInputRef"
          :chat-id="chatStore.activeChat.id"
          :reply-to="replyToMessage"
          @send="handleSendMessage"
          @cancel-reply="replyToMessage = null"
        />
      </div>
    </div>

    <!-- Target/session transition loading stage (prevents HomeWelcome flash before target is ready). -->
    <div v-else-if="isContentLoading" class="middle-loading-stage" role="status" aria-busy="true">
      <ParticleSphereLoader
        size="md"
        :visible="isContentLoading"
        :active="isContentLoading && !creationVisible"
        :aria-label="$t('common.loading')"
      />
    </div>

    <!-- Unified welcome empty state for unselected chats, directory views, and AI transient empty state. -->
    <div v-else class="welcome-empty-stage">
      <HomeWelcome
        :model-value="props.welcomeDraft"
        :busy="props.welcomeBusy"
        :error="props.welcomeError"
        :files="props.welcomeFiles"
        :channels="props.welcomeChannels"
        :active-provider-id="props.welcomeActiveProviderId"
        :model-label="props.welcomeModelLabel"
        :model-configuration="props.welcomeModelConfiguration"
        :effort-label="props.welcomeEffortLabel"
        :effort-short="props.welcomeEffortShort"
        :options="props.welcomeOptions"
        @update:model-value="emit('update:welcomeDraft', $event)"
        @submit="(text, payload) => emit('submitAiPrompt', text, payload)"
        @open-ai="emit('openAi')"
        @add-attachment="emit('welcomeAddAttachment', $event)"
        @remove-attachment="(file, index) => emit('welcomeRemoveAttachment', file, index)"
        @select-provider="emit('welcomeSelectProvider', $event)"
        @manage-providers="emit('welcomeManageProviders')"
        @update-options="emit('welcomeUpdateOptions', $event)"
      />
    </div>
    </div>
    <!-- Stable sibling, never part of the target/welcome conditional chain. -->
    <div v-if="creationVisible" class="agent-creation-overlay" data-agent-creation-overlay :data-phase="agentCreation.phase" :aria-busy="agentCreation.phase !== 'error'">
      <template v-if="agentCreation.phase !== 'error'">
        <ParticleSphereLoader size="md" :aria-label="creationText('creating')" />
        <p role="status">{{ creationText('creating') }}</p>
      </template>
      <template v-else>
        <p role="alert">{{ agentCreation.error }}</p>
        <div class="agent-creation-actions">
          <button type="button" @click="retryAgentCreation">{{ $t('common.retry') }}</button>
          <button type="button" @click="dismissAgentCreation">{{ $t('common.cancel') }}</button>
        </div>
      </template>
    </div>
  </div>
</template>

<script setup>
import IdentityAvatar from '@/components/identity/IdentityAvatar.vue'
import PresenceDot from '@/components/identity/PresenceDot.vue'
import { isGroup, presence, chatPresence } from '@/components/identity/presentation.mjs'
import { inject, watch, computed, ref, h, nextTick, onBeforeUnmount } from 'vue'
import { useChatStore } from '@/stores/chat'
import { useMessageStore } from '@/stores/message'
import { useUserStore } from '@/stores/user'
import { useConnectionStore } from '@/stores/connection'
import syncService from '@/services/syncService'
import { AI_ASSISTANT_CHAT_ID, useAgentStore } from '@/stores/agent'
import { sameAccountSession } from '@/router/navigation'
import { useCallStore } from '@/stores/call'
import { messageAPI, resolveFileUrl } from '@/services/api'
import websocket from '@/services/websocket'
import offlineStore from '@/services/offlineStore'
import MessageList from '@/components/chat/MessageList.vue'
import MessageInput from '@/components/chat/MessageInput.vue'
import ChatAiActions from '@/components/chat/ChatAiActions.vue'
import { agentMessageBindingKey, agentMessageReference, agentMessageScopeKey, buildAnchoredSummaryContext,
  canonicalSummaryMessageId, summaryAnchorReference, isValidAgentMessageConfirmationResponse,
  isValidServerMessageId, pickReplySuggestTarget } from '@/components/chat/chatAi.mjs'
import AgentScopePanel from '@/components/agent/AgentScopePanel.vue'
import { useAgentWorkspaceStore } from '@/stores/agentWorkspace'
import { agentAPI, agentData } from '@/services/agentApi'
import ParticleSphereLoader from '@/components/common/ParticleSphereLoader.vue'
import HomeWelcome from '@/components/standby/HomeWelcome.vue'
import '@/styles/chat-reference.css'
import AgentChatView from '@/components/agent/AgentChatView.vue'
import ExternalTerminalDetail from '@/components/agent/ExternalTerminalDetail.vue'
import { useExternalTerminalStore } from '@/stores/externalTerminal'
import ContactDetail from '@/components/contact/ContactDetail.vue'
import GroupDetail from '@/components/chat/GroupDetail.vue'
import { useContactStore } from '@/stores/contact'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { isMessageSelf, resolveMessageAuthor } from '@/utils/messageAuthor.mjs'

const props = defineProps({
  contentPending: Boolean,
  welcomeDraft: { type: String, default: '' },
  welcomeBusy: Boolean,
  welcomeError: { type: String, default: '' },
  welcomeFiles: { type: Array, default: () => [] },
  welcomeChannels: { type: Array, default: () => [] },
  welcomeActiveProviderId: { type: [Number, String], default: null },
  welcomeModelLabel: { type: String, default: '' },
  welcomeModelConfiguration: { type: Object, default: null },
  welcomeEffortLabel: { type: String, default: '' },
  welcomeEffortShort: { type: String, default: '' },
  welcomeOptions: {
    type: Object,
    default: () => ({ webSearchEnabled: false, collaborationEnabled: false })
  },
  handoffBusy: Boolean
})
const chatStore = useChatStore()
const messageStore = useMessageStore()
const userStore = useUserStore()
const callStore = useCallStore(), agentStore = useAgentStore()
const terminalStore = useExternalTerminalStore()
const activeView = inject('activeView', ref('chats'))
const displayTarget = inject('displayTarget', ref(null)), navigationGeneration = inject('navigationGeneration', ref(0))
const openMainTarget = inject('openMainTarget', async () => false)
const openContactConversation = inject('openContactConversation', async () => false)
const captureMainContext = inject('captureMainContext', () => () => false)
let panelAlive = true, ownedMessageBox = null
function closeOwnedMessageBox() { if (ownedMessageBox) { ownedMessageBox = null; ElMessageBox.close?.() } }
function messageContext(msg) {
  const current = captureMainContext(), chatId = chatStore.activeChat?.id
  return () => panelAlive && current() && isImConversation.value && String(chatId) === String(chatStore.activeChat?.id) &&
    (msg?.chatId == null || String(msg.chatId) === String(chatId))
}
watch(() => [navigationGeneration.value, activeView.value, userStore.currentUser, userStore.token], closeOwnedMessageBox, { flush: 'sync' })
const ownsTarget = kind => panelAlive && displayTarget.value?.kind === kind && displayTarget.value.generation === navigationGeneration.value &&
  String(displayTarget.value.owner) === String(userStore.currentUser?.id) && sameAccountSession(displayTarget.value.account, userStore.captureSession())
const isAiAssistant = computed(() => activeView.value === 'ai' && ownsTarget('agent') &&
  displayTarget.value.sessionId === (agentStore.sessionId || null) && chatStore.activeChat?.id === AI_ASSISTANT_CHAT_ID)
const isTerminalDetail = computed(() => activeView.value === 'ai' && userStore.isLoggedIn &&
  Boolean(terminalStore.selected && terminalStore.selectedTarget))
const isImConversation = computed(() => activeView.value === 'chats' && ownsTarget('chat') &&
  String(displayTarget.value.id) === String(chatStore.activeChat?.id) && chatStore.activeChat?.id !== AI_ASSISTANT_CHAT_ID && chatStore.activeChat?.type !== 'AI')
const { t } = useI18n()
const { t: creationText } = useI18n({ useScope: 'local', messages: {
  en: { creating: 'Creating session…' }, zh: { creating: '正在创建会话…' }
} })
const agentCreation = inject('agentCreation', ref(null))
const retryAgentCreation = inject('retryAgentCreation', () => {})
const dismissAgentCreation = inject('dismissAgentCreation', () => {})
const creationVisible = computed(() => activeView.value === 'ai' && Boolean(agentCreation.value) && userStore.isLoggedIn)
const isContentLoading = computed(() => props.contentPending || (activeView.value === 'ai' && agentStore.switching))
const messageListRef = ref(null)
const messageInputRef = ref(null)
const agentChatRef = ref(null)
const chatAiRef = ref(null)
const aiActionBusy = ref(false)
const unreadSummaryActive = ref(false)
const workspace = useAgentWorkspaceStore()
const connectionStore = useConnectionStore()
// D UI: only owned CORE2 results. These refs never initialize, clear or write a chat badge/history.
const ownedReadSnapshot = ref(null), readStateError = ref(''), readUiPending = ref(0)
const readUiControllers = new Map()
let readUiGeneration = 0, readUiRequest = 0, visibleReadGeneration = 0
const readStateBusy = computed(() => readUiPending.value > 0)
function captureReadUiTicket(extraCurrent = () => true) {
  const account = Object.freeze({ ...userStore.captureSession() }), chatId = chatStore.activeChat?.id
  const current = captureMainContext(), generation = readUiGeneration
  return { account, chatId, generation, current: () => panelAlive && current() && extraCurrent() && isImConversation.value &&
    generation === readUiGeneration && String(chatId) === String(chatStore.activeChat?.id) &&
    sameAccountSession(account, userStore.captureSession()) }
}
function acceptOwnedReadState(result, ticket = captureReadUiTicket()) {
  if (!ticket.current() || !result || !['CURRENT', 'UNKNOWN'].includes(result.status) ||
      !syncService.isDeltaSyncReceiptCurrent({ userStore }, result.receipt) ||
      (result.state?.chatId != null && String(result.state.chatId) !== String(ticket.chatId))) return false
  const previous = ownedReadSnapshot.value
  if (previous?.ticket.current() && previous.result.state?.revision != null && result.state?.revision != null &&
      BigInt(previous.result.state.revision) > BigInt(result.state.revision)) return false
  ownedReadSnapshot.value = { result, ticket }
  return true
}
const currentOwnedRead = computed(() => {
  const snapshot = ownedReadSnapshot.value
  if (!snapshot?.ticket.current() || !syncService.isDeltaSyncReceiptCurrent({ userStore }, snapshot.result.receipt)) return null
  const state = snapshot.result.state
  try {
    if (state.revision != null && currentMessages.value.some(row => row.revision != null && BigInt(row.revision) > BigInt(state.revision))) return null
    if (state.proof === 'PROVEN' && String(chatStore.activeChat?.unreadCount) !== state.unreadCount) return null
  } catch { return null }
  return snapshot.result
})
const readStateText = computed(() => {
  if (readStateBusy.value) return '读状态加载中…'
  if (readStateError.value) return readStateError.value
  const result = currentOwnedRead.value
  if (!result) return ownedReadSnapshot.value ? '读状态已过期，请刷新' : '读状态待获取'
  return result.status === 'UNKNOWN' ? `UNKNOWN：${result.state.issues.slice(0, 2).join('、') || '读证据不足'}` :
    `PROVEN · 水位 ${result.state.readWatermark} · 准确未读 ${result.state.unreadCount}`
})
const readStateDetail = computed(() => readStateError.value || (currentOwnedRead.value ?
  `owned GET 修订 ${currentOwnedRead.value.state.revision ?? '未知'}；已提交 delta ${currentOwnedRead.value.receipt.coveredRevision}；${currentOwnedRead.value.state.issues.join('、') || '完整读证据'}` : '尚无当前 account/chat 的 owned GET 读证据'))
async function requestReadState(visible = false, extraCurrent = () => true) {
  const ticket = captureReadUiTicket(extraCurrent)
  if (!ticket.current() || (visible && (document.visibilityState !== 'visible' || unreadSummaryActive.value))) return null
  const controller = new AbortController(), request = ++readUiRequest, visibleGeneration = visibleReadGeneration
  readUiControllers.set(controller, visible); ++readUiPending.value; readStateError.value = ''
  const assertCurrent = () => {
    if (controller.signal.aborted || !ticket.current() || (visible && (visibleGeneration !== visibleReadGeneration || unreadSummaryActive.value))) {
      throw Object.assign(new Error('当前聊天读请求已取消'), { code: 'CHAT_READ_CANCELLED' })
    }
  }
  try {
    const options = { signal: controller.signal, assertCurrent }
    const result = await (visible ? chatStore.markVisibleChatAsRead(ticket.chatId, options) : chatStore.syncChatReadState(ticket.chatId, options))
    assertCurrent()
    if (!acceptOwnedReadState(result, ticket)) throw Object.assign(new Error('读状态回执已过期'), { code: 'CHAT_READ_CANCELLED' })
    return result
  } catch (error) {
    if (ticket.current() && request === readUiRequest && !controller.signal.aborted) {
      const status = error.response?.status
      readStateError.value = status === 409 ? '409：缺少可靠读证据，原未读保留' : status === 403 ? '403：当前读权限被拒绝，原未读保留' :
        error.code === 'CHAT_READ_CANCELLED' || error.code === 'CHAT_READ_STALE' ? '读请求已取消／状态过期，未作已读推断' : '读状态请求失败，原消息与未读保留'
    }
    throw error
  } finally {
    readUiControllers.delete(controller)
    if (ticket.generation === readUiGeneration) readUiPending.value = Math.max(0, readUiPending.value - 1)
  }
}
const refreshReadState = () => requestReadState(false).catch(() => null)
const handleVisibleReady = event => {
  const account = userStore.captureSession()
  if (event && (String(event.chatId) !== String(chatStore.activeChat?.id) || String(event.owner) !== String(account.owner) ||
      event.sessionRevision !== account.revision)) return Promise.resolve(null)
  return requestReadState(true).catch(() => null)
}
const handleOwnedReadState = event => String(event?.chatId) === String(chatStore.activeChat?.id) && acceptOwnedReadState(event.result)
function cancelVisibleReads() {
  ++visibleReadGeneration; messageListRef.value?.cancelVisibleReady?.()
  for (const [controller, visible] of readUiControllers) if (visible) controller.abort()
}
function cancelReadUi() {
  ++readUiGeneration; ++readUiRequest
  for (const controller of readUiControllers.keys()) controller.abort()
  readUiControllers.clear(); readUiPending.value = 0; ownedReadSnapshot.value = null; readStateError.value = ''
}
async function awaitReadOnlyNavigation(current) {
  cancelVisibleReads()
  const result = await requestReadState(false, current)
  if (!current() || !result || result.mode !== 'REFRESH') throw Object.assign(new Error('只读补洞回执已失效'), { code: 'CHAT_READ_CANCELLED' })
  return result
}
function readSummaryNavigationCurrent(binding, target = null) {
  const source = binding?.source
  if (binding?.summarySource !== 'READ_WATERMARK' || !source || source.kind !== 'message'
      || source.id !== `M${source.messageId}` || !isValidServerMessageId(source.messageId)
      || !isValidServerMessageId(source.sequenceNumber) || source.revision == null
      || typeof source.createdAt !== 'string' || !source.createdAt
      || typeof binding.runId !== 'string' || !binding.runId
      || ['isCurrent', 'acceptReadState', 'verifySource'].some(key => typeof binding[key] !== 'function')) return false
  try {
    return panelAlive && isImConversation.value && String(binding.owner) === String(userStore.currentUser?.id)
      && binding.sessionId === agentStore.sessionId && binding.sessionId === workspace.sessionId
      && String(binding.chatId) === String(chatStore.activeChat?.id) && String(source.chatId) === String(binding.chatId)
      && typeof binding.scopeKey === 'string' && binding.scopeKey === summaryGestureContextKey.value
      && (!target || String(target.chatId) === String(binding.chatId) && String(target.id) === String(source.messageId))
      && binding.isCurrent() === true
  } catch { return false }
}
async function verifySummarySourceNavigation(binding, current) {
  const owned = await awaitReadOnlyNavigation(current)
  if (!current() || binding && (binding.acceptReadState(owned) !== true || !current())) return false
  if (binding && ((await binding.verifySource()) !== true || !current())) return false
  return current()
}
function matchesReadSummarySource(rows, binding) {
  const source = binding.source, matches = rows.filter(row => String(row.id) === String(source.messageId))
  const row = matches[0]
  return matches.length === 1 && rows.every(item => item.chatId == null || String(item.chatId) === String(source.chatId))
    && String(row.chatId) === String(source.chatId) && String(row.sequenceNumber) === String(source.sequenceNumber)
    && String(row.revision) === String(source.revision) && (row.createdAt ?? row.timestamp) === source.createdAt
    && !row.isRecalled && !row.failed && row.error == null
    && !['pending', 'sending', 'streaming', 'failed', 'error', 'cancelled'].includes(row.status)
}
const cancelHiddenReads = () => { if (document.visibilityState !== 'visible') cancelVisibleReads() }
document.addEventListener('visibilitychange', cancelHiddenReads)
watch([() => navigationGeneration.value, () => activeView.value, () => displayTarget.value, () => chatStore.activeChat?.id,
  () => userStore.currentUser, () => userStore.token], cancelReadUi, { flush: 'sync' })
watch(() => connectionStore.status, (status, previous) => {
  if (status === 'connected' && previous !== 'connected' && isImConversation.value) {
    void requestReadState(true, () => connectionStore.status === 'connected').catch(() => null)
  }
}, { flush: 'post' })
// End D UI owned-read callbacks.
const messageAuthorInfo = ref(null), messageAuthorVerified = ref(false), messageAuthorLoading = ref(false), messageAuthorError = ref('')
let messageAuthorRequest = 0, messageAuthorAbort = null
const agentDraftBinding = computed(() => {
  const info = messageAuthorInfo.value, binding = info?.binding
  return messageAuthorVerified.value && isImConversation.value && agentMessageBindingKey(binding)
    && binding.sessionId === agentStore.sessionId && binding.sessionId === workspace.sessionId
    && String(binding.ownerUserId) === String(userStore.currentUser?.id)
    && String(binding.targetChatId) === String(chatStore.activeChat?.id)
    && info.agents.some(actor => actor.id === binding.agentId)
    && info.providers.some(channel => channel.id === binding.providerId && channel.defaultModel === binding.modelName)
      ? binding : null
})
function clearMessageAuthor() {
  ++messageAuthorRequest; messageAuthorAbort?.abort(); messageAuthorAbort = null
  messageAuthorInfo.value = null; messageAuthorVerified.value = false
  messageAuthorLoading.value = false; messageAuthorError.value = ''
}
watch(() => [navigationGeneration.value, activeView.value, userStore.currentUser?.id, userStore.token,
  agentStore.sessionId, chatStore.activeChat?.id], clearMessageAuthor, { flush: 'sync' })
onBeforeUnmount(clearMessageAuthor)
function messageAuthorTicket(sid) {
  const request = ++messageAuthorRequest, account = userStore.captureSession(), context = captureMainContext()
  messageAuthorAbort?.abort(); const controller = new AbortController(); messageAuthorAbort = controller
  return { config: { token: account.token, signal: controller.signal },
    current: () => panelAlive && context() && isImConversation.value && request === messageAuthorRequest
      && sid === agentStore.sessionId && sameAccountSession(account, userStore.captureSession()) }
}
async function readMessageAuthor(sid, ticket) {
  const session = agentData(await agentAPI.getSession(sid, ticket.config))
  if (!ticket.current()) return null
  const localScope = agentMessageScopeKey({ bindingVersion: workspace.bindingVersion,
    sessionGeneration: workspace.sessionGeneration, selection: workspace.scopeSelection })
  if (session?.sessionId !== sid || String(session.boundChatId) !== String(chatStore.activeChat?.id)
      || !localScope || agentMessageScopeKey(session.scope) !== localScope) throw new Error('请加载并明确保存本聊天的当前读取范围')
  const authors = agentData(await agentAPI.getMessageAuthor(sid, ticket.config))
  if (!ticket.current()) return null
  if (!authors || !Array.isArray(authors.agents) || !Object.hasOwn(authors, 'binding')
      || authors.agents.some(actor => typeof actor?.id !== 'string' || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$/.test(actor.id))) {
    throw new Error('服务端未返回可用的助手消息能力')
  }
  const channels = agentData(await agentAPI.messageAuthorProviders(ticket.config))
  if (!ticket.current()) return null
  if (!Array.isArray(channels)) throw new Error('服务端未返回对话通道')
  if (authors.binding != null && (!agentMessageBindingKey(authors.binding) || authors.binding.sessionId !== sid
      || String(authors.binding.ownerUserId) !== String(userStore.currentUser?.id))) throw new Error('服务端助手绑定不匹配')
  return { sessionId: sid, binding: authors.binding, agents: authors.agents,
    providers: channels.filter(channel => channel?.purpose === 'chat' && isValidServerMessageId(channel.id)
      && typeof channel.defaultModel === 'string' && channel.defaultModel.trim()) }
}
async function loadMessageAuthor({ sessionId: sid } = {}) {
  if (!isImConversation.value || !sid || sid !== agentStore.sessionId || workspace.sessionId !== sid) return
  const ticket = messageAuthorTicket(sid)
  messageAuthorVerified.value = false; messageAuthorLoading.value = true; messageAuthorError.value = ''
  try {
    const info = await readMessageAuthor(sid, ticket)
    if (!ticket.current() || !info) return
    messageAuthorInfo.value = info; messageAuthorVerified.value = true
  } catch (error) {
    if (ticket.current()) { messageAuthorInfo.value = null; messageAuthorError.value = '无法读取服务端助手绑定；不生成或发送。' }
  } finally { if (ticket.current()) { messageAuthorLoading.value = false; messageAuthorAbort = null } }
}
async function bindMessageAuthor(selection) {
  const info = messageAuthorInfo.value, sid = info?.sessionId
  if (!isImConversation.value || messageAuthorLoading.value || aiActionBusy.value || props.handoffBusy || !sid
      || sid !== agentStore.sessionId || workspace.sessionId !== sid
      || selection?.expectedBindingVersion !== (info.binding?.bindingVersion ?? 0)
      || !info.agents.some(actor => actor.id === selection.agentId)
      || !info.providers.some(channel => channel.id === selection.providerId)) return
  const ticket = messageAuthorTicket(sid)
  messageAuthorVerified.value = false; messageAuthorLoading.value = true; messageAuthorError.value = ''
  try {
    const binding = agentData(await agentAPI.bindMessageAuthor(sid, selection, ticket.config))
    if (!ticket.current()) return
    if (!agentMessageBindingKey(binding) || binding.sessionId !== sid || binding.agentId !== selection.agentId
        || binding.providerId !== selection.providerId || binding.bindingVersion !== selection.expectedBindingVersion + 1
        || String(binding.ownerUserId) !== String(userStore.currentUser?.id)
        || String(binding.targetChatId) !== String(chatStore.activeChat?.id)) throw new Error('助手绑定回执不匹配')
    workspace.invalidateScope() // Explicit rebinding revoked old server grants; no automatic confirmation or generation.
    await workspace.loadScope(sid, ticket.current)
    if (!ticket.current()) return
    const fresh = await readMessageAuthor(sid, ticket)
    if (!ticket.current() || !fresh) return
    messageAuthorInfo.value = fresh; messageAuthorVerified.value = true
  } catch (error) {
    if (ticket.current()) messageAuthorError.value = '绑定失败或回执不可用；请显式重新加载，旧草稿不可发送。'
  } finally { if (ticket.current()) { messageAuthorLoading.value = false; messageAuthorAbort = null } }
}
const messageLocation = inject('messageLocation', ref(null))
watch(messageLocation, async target => {
  if (!target || !isImConversation.value || String(target.chatId) !== String(chatStore.activeChat?.id)) return
  const historyCurrent = beginHistoryRequest(chatStore.activeChat)
  const readBound = target.summarySource === 'READ_WATERMARK' || target.readSource?.summarySource === 'READ_WATERMARK'
  const binding = readBound ? target.readSource : null
  const current = () => historyCurrent() && target === messageLocation.value &&
    (!readBound || readSummaryNavigationCurrent(binding, target))
  if (!current()) return
  isLoadingMessages.value = true
  loadingOlder.value = false
  try {
    if (!await verifySummarySourceNavigation(binding, current)) return
    const response = await messageAPI.aroundMessage(target.chatId, target.id)
    if (!current()) return
    const rows = normalizeRows(response.data)
    if (readBound && !matchesReadSummarySource(rows, binding)) throw Object.assign(new Error('READ 来源引用已变化'), { code: 'CHAT_READ_CANCELLED' })
    if (readBound && !await verifySummarySourceNavigation(binding, current)) return
    messageStore.mergeMessages(target.chatId, rows, false)
    if (!current()) return
    if (!await persistHistory(rows, current, binding) || !current()) return
    // Around windows are not offset pages. Resume older traversal at page zero
    // (deduped) rather than pretending the sparse window is a complete page.
    nextHistoryPage = 0
    hasOlder.value = true
    await nextTick()
    if (!current() || readBound && !await verifySummarySourceNavigation(binding, current)) return
    if (current()) await messageListRef.value?.scrollToMessage(target.id, { isCurrent: current })
  } catch {
    if (current()) ElMessage.error(t('chat.messagesLoadFailed'))
  } finally {
    if (historyCurrent() && target === messageLocation.value) isLoadingMessages.value = false
  }
})
const toggleRightPanel = inject('toggleRightPanel')
const requestSearch = inject('requestSearch', () => {})
const isMobile = inject('isMobile', { value: false })
const listCollapsed = inject('listCollapsed', ref(false))
const toggleList = inject('toggleList', () => {})
const returnToMobileList = inject('returnToMobileList', () => {})
const replyToMessage = ref(null)

// ── Directory detail panes (Prism c2 / c3) ───────────────────────────────────
// The left pane owns the selection; records are re-read from the stores so
// presence and member counts stay live while a card is open.
const contactStore = useContactStore()
const router = useRouter()
const setActiveView = inject('setActiveView', () => {})
const selectedContactId = inject('selectedContactId', ref(null))
const selectedGroupId = inject('selectedGroupId', ref(null))

function openWorkbenchAction(action) {
  if (activeView.value !== 'ai' || !isAiAssistant.value || terminalStore.selected || !userStore.isLoggedIn) return false
  return agentChatRef.value?.openWorkbenchAction(action) ?? false
}

const detailContact = computed(() => {
  if (activeView.value !== 'contacts' || !ownsTarget('contact') || selectedContactId.value == null || String(displayTarget.value.id) !== String(selectedContactId.value)) return null
  return contactStore.contacts.find((c) => String(c.id) === String(selectedContactId.value)) || null
})
const detailGroup = computed(() => {
  if (activeView.value !== 'groups' || !ownsTarget('group') || selectedGroupId.value == null || String(displayTarget.value.id) !== String(selectedGroupId.value)) return null
  return chatStore.groupChats.find((g) => String(g.id) === String(selectedGroupId.value)) || null
})

const openContactChat = contact => openContactConversation(contact)

const callContact = async (contact, type) => {
  const current = captureMainContext()
  if (!panelAlive || !current()) return
  try {
    await callStore.initiateCall(
      {
        id: contact.id,
        name: contact.nickname,
        nickname: contact.nickname,
        avatar: contact.avatar,
        avatarUrl: contact.avatar
      },
      type
    )
  } catch (error) {
    if (!panelAlive || !current()) return
    console.error('Failed to start call:', error)
    ElMessage.error(error.message || 'Failed to start call')
  }
}

const removeContact = async (contact) => {
  const current = captureMainContext(), account = userStore.captureSession(), box = {}
  if (!panelAlive || !current() || ownedMessageBox) return
  ownedMessageBox = box
  try {
    await ElMessageBox.confirm(
      t('contact.confirmRemove', { name: contact.nickname }),
      t('contact.removeContact'),
      { confirmButtonText: t('common.confirm'), cancelButtonText: t('common.cancel'), type: 'warning' }
    )
    if (ownedMessageBox === box) ownedMessageBox = null
    if (!panelAlive || !current()) return
    await contactStore.removeContactRequest(account.owner, contact.id)
    if (!panelAlive || !current()) return
    selectedContactId.value = null
    ElMessage.success(t('contact.removeSuccess'))
  } catch (error) {
    if (panelAlive && current() && error !== 'cancel' && error !== 'close') {
      console.error('Failed to remove contact:', error)
      ElMessage.error(t('contact.removeFailed'))
    }
  } finally { if (ownedMessageBox === box) ownedMessageBox = null }
}

// A mutual contact opens in place when it is one of ours, else its profile page.
const selectMutual = (user) => {
  if (contactStore.contacts.some((c) => c.id === user.id)) selectedContactId.value = user.id
  else router.push(`/user/${user.id}`)
}

const enterGroup = group => openMainTarget({ kind: 'chat', id: group.id, chat: group })

// Handle mobile back - clear active chat to return to chat list
const handleMobileBack = () => {
  returnToMobileList()
}

// Can only call in direct chats (not groups)
const canCall = computed(() => {
  return isImConversation.value && chatStore.activeChat.type !== 'GROUP'
})

// Get remote user info for calling
const remoteUser = computed(() => {
  if (!chatStore.activeChat || isGroup(chatStore.activeChat.type)) return null
  return {
    id: chatStore.activeChat.contactId,
    name: chatStore.activeChat.name,
    nickname: chatStore.activeChat.name,
    avatar: chatStore.activeChat.avatar,
    avatarUrl: chatStore.activeChat.avatar
  }
})

// Start audio call
async function startAudioCall() {
  if (!canCall.value || !remoteUser.value) return
  try {
    await callStore.initiateCall(remoteUser.value, 'audio')
  } catch (error) {
    console.error('Failed to start audio call:', error)
    ElMessage.error(error.message || 'Failed to start call')
  }
}

// Start video call
async function startVideoCall() {
  if (!canCall.value || !remoteUser.value) return
  try {
    await callStore.initiateCall(remoteUser.value, 'video')
  } catch (error) {
    console.error('Failed to start video call:', error)
    ElMessage.error(error.message || 'Failed to start call')
  }
}

// Emit event to open new chat modal (will be handled by parent)
const emit = defineEmits([
  'openNewChat',
  'update:welcomeDraft',
  'submitAiPrompt',
  'openAi',
  'handoffToWorkbench',
  'welcomeAddAttachment',
  'welcomeRemoveAttachment',
  'welcomeSelectProvider',
  'welcomeManageProviders',
  'welcomeUpdateOptions'
])
async function waitForAgentReady(sid, callerCurrent) {
  const current = captureMainContext(), view = agentChatRef.value
  if (!panelAlive || !isAiAssistant.value || agentStore.sessionId !== sid || !view || !callerCurrent()) return false
  const ready = await view.waitUntilReady?.(sid, callerCurrent)
  await nextTick()
  return ready === true && panelAlive && current() && callerCurrent() && isAiAssistant.value && agentChatRef.value === view && agentStore.sessionId === sid
}
defineExpose({
  openWorkbenchAction, waitForAgentReady,
  prepareAgentHandoff: payload => isAiAssistant.value && panelAlive
    ? agentChatRef.value?.prepareHandoff(payload) ?? Promise.resolve(false) : Promise.resolve(false)
})
const wakeAi = () => emit('openAi')

// Get messages for current chat from messageStore
const currentMessages = computed(() => {
  if (!isImConversation.value) return []
  return messageStore.getMessages(chatStore.activeChat.id)
})

// A local selected anchor, not a generated result, USER reply target or Agent write capability.
const summaryAnchorSelection = ref(null)
const summaryGestureContextKey = computed(() => {
  const owner = canonicalSummaryMessageId(userStore.currentUser?.id), chatId = canonicalSummaryMessageId(chatStore.activeChat?.id)
  const account = userStore.captureSession(), sid = agentStore.sessionId
  const scopeKey = agentMessageScopeKey({ bindingVersion: workspace.bindingVersion,
    sessionGeneration: workspace.sessionGeneration, selection: workspace.scopeSelection })
  if (!isImConversation.value || !userStore.isLoggedIn || owner == null || chatId == null
      || typeof sid !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(sid) || sid !== workspace.sessionId
      || !scopeKey || !Number.isSafeInteger(account.revision) || account.revision < 0) return null
  return JSON.stringify([owner, account.revision, sid, chatId, scopeKey, navigationGeneration.value])
})
function clearSummaryAnchorSelection(cancel = true) {
  if (!summaryAnchorSelection.value) return
  summaryAnchorSelection.value = null
  if (cancel) chatAiRef.value?.closePanel()
}
watch(summaryGestureContextKey, next => {
  if (summaryAnchorSelection.value && next !== summaryAnchorSelection.value.invalidation.contextKey) clearSummaryAnchorSelection()
}, { flush: 'sync' })
watch(() => currentMessages.value, () => {
  const selected = summaryAnchorSelection.value
  if (selected && summaryAnchorReference(currentMessages.value, selected.anchorMessageId, chatStore.activeChat?.id)?.key !== selected.invalidation.anchorKey) clearSummaryAnchorSelection()
}, { deep: true, flush: 'sync' })
watch(() => userStore.token, () => clearSummaryAnchorSelection(), { flush: 'sync' })
onBeforeUnmount(() => clearSummaryAnchorSelection())
function handleChatAiAction(mode, options = {}) {
  if (!panelAlive || !isImConversation.value || aiActionBusy.value || props.handoffBusy) return
  clearSummaryAnchorSelection(false)
  cancelVisibleReads()
  chatAiRef.value?.trigger(mode, options) // Original unanchored summary/todos/reply remains a separate explicit action.
}

function handleUnreadSummary() {
  if (!panelAlive || !isImConversation.value || aiActionBusy.value || props.handoffBusy || agentStore.streaming) return false
  clearSummaryAnchorSelection(false)
  cancelVisibleReads() // This gesture must not finish an older automatic visible-read command.
  chatAiRef.value?.triggerUnreadSummary()
  return true
}

const suggestTargetMessageId = computed(() =>
  pickReplySuggestTarget(currentMessages.value, replyToMessage.value)
)

const handlePrefillInput = (text) => {
  if (!panelAlive || !isImConversation.value) return false
  return messageInputRef.value?.prefill(text) ?? false
}

const handleAiMessagePublished = (event) => {
  const chatId = event?.chatId
  const active = chatStore.activeChat
  if (!event?.message || !active || !chatId || String(chatId) !== String(active.id)) return false
  const normalized = {
    ...messageStore.normalizeServerMessage(event.message),
    senderAvatar: resolveFileUrl(event.message.senderAvatar)
  }
  // reply-publish is a USER action. The source label is never used to derive authorship.
  if (normalized?.author?.type !== 'USER' || !isMessageSelf(normalized, userStore.currentUser?.id)) return false
  messageStore.addMessage(chatId, normalized)
  chatStore.updateChat(chatId, {
    lastMessage: normalized.content,
    lastMessageTime: normalized.createdAt || normalized.timestamp
  })
  nextTick(() => {
    if (messageContext(normalized)()) messageListRef.value?.scrollToBottom()
  })
  return true
}

const handleSuggestReply = (msg) => {
  if (!msg?.id) return
  clearSummaryAnchorSelection(false)
  chatAiRef.value?.trigger('reply', { targetMessageId: msg.id })
}

const handleSummaryFrom = selection => {
  if (!panelAlive || !isImConversation.value || aiActionBusy.value || props.handoffBusy || agentStore.streaming) return false
  const id = canonicalSummaryMessageId(selection?.anchorMessageId), contextKey = summaryGestureContextKey.value
  const anchor = summaryAnchorReference(currentMessages.value, id, chatStore.activeChat?.id)
  if (!anchor || !contextKey || !selection || Object.keys(selection).length !== 2
      || selection.invalidation?.contextKey !== contextKey || selection.invalidation?.anchorKey !== anchor.key
      || !messageContext({ chatId: chatStore.activeChat.id })()) return false
  const context = buildAnchoredSummaryContext({ owner: userStore.currentUser?.id, accountRevision: userStore.captureSession().revision,
    sessionId: agentStore.sessionId, workspaceSessionId: workspace.sessionId, chat: chatStore.activeChat, anchor,
    scope: { bindingVersion: workspace.bindingVersion, sessionGeneration: workspace.sessionGeneration, selection: workspace.scopeSelection } })
  if (!context) return false // No guessed sid/model/actor and no automatic Scope binding or confirmation.
  cancelVisibleReads() // An explicit summary gesture does not finish an older automatic visible-read command.
  summaryAnchorSelection.value = Object.freeze({ anchorMessageId: anchor.id,
    invalidation: Object.freeze({ contextKey, anchorKey: anchor.key }) })
  chatAiRef.value?.triggerSummaryFrom(summaryAnchorSelection.value)
  // The child awaits the read-only barrier and current owned Scope/run contract; never fall back to reply or unanchored generation here.
  return true
}
const handleSummarySource = async event => {
  const context = captureMainContext(), source = event?.source, chatId = chatStore.activeChat?.id
  if (!panelAlive || !context() || !isImConversation.value || String(event?.owner) !== String(userStore.currentUser?.id)
      || event.sessionId !== agentStore.sessionId || event.sessionId !== workspace.sessionId
      || String(event.chatId) !== String(chatId) || String(source?.chatId) !== String(chatId)
      || !isValidServerMessageId(source?.messageId)) return false
  const scopeKey = summaryGestureContextKey.value, readBound = event.summarySource === 'READ_WATERMARK'
  const readSource = readBound ? Object.freeze({ summarySource: 'READ_WATERMARK', owner: event.owner,
    sessionId: event.sessionId, runId: event.runId, chatId, scopeKey, source: Object.freeze({ ...source }),
    isCurrent: event.isCurrent, acceptReadState: event.acceptReadState, verifySource: event.verifySource }) : null
  if (readBound && !readSummaryNavigationCurrent(readSource)) return false
  const current = () => panelAlive && context() && isImConversation.value && String(chatStore.activeChat?.id) === String(chatId) &&
    event.sessionId === agentStore.sessionId && event.sessionId === workspace.sessionId && scopeKey === summaryGestureContextKey.value &&
    (!readBound || readSummaryNavigationCurrent(readSource))
  // Direct and around-message READ navigation share the same original sealed-run/read/hash callbacks.
  try {
    if (!await verifySummarySourceNavigation(readSource, current)) return false
    if (await messageListRef.value?.scrollToMessage(source.messageId, { isCurrent: current })) return current()
  } catch { if (current()) ElMessage.error('只读补洞未完成，未跳转；原消息与未读保留'); return false }
  if (!current()) return false
  messageLocation.value = readBound ? { chatId, id: source.messageId, summarySource: 'READ_WATERMARK', readSource }
    : { chatId, id: source.messageId }
  return true
}

const handleAgentDraft = (selection) => {
  const binding = agentDraftBinding.value, chatId = chatStore.activeChat?.id
  if (!binding || selection?.type !== 'AGENT' || selection.actorId !== binding.agentId || aiActionBusy.value || props.handoffBusy) return
  const source = agentMessageReference(currentMessages.value, selection.sourceMessageId, chatId)
  const reply = agentMessageReference(currentMessages.value, replyToMessage.value?.id ?? selection.replyToMessageId, chatId)
  if (!source || !reply) return
  clearSummaryAnchorSelection(false)
  chatAiRef.value?.triggerAgentDraft({ actorId: binding.agentId, sourceMessageId: source.id, replyToMessageId: reply.id })
}

const handleAgentMessagePublished = (event) => {
  const binding = agentDraftBinding.value, attempt = event?.confirmation, chatId = chatStore.activeChat?.id
  if (!binding || !isValidAgentMessageConfirmationResponse(event, attempt)
      || attempt.sessionId !== binding.sessionId || attempt.actorId !== binding.agentId
      || String(event.chatId) !== String(chatId) || attempt.owner !== String(userStore.currentUser?.id)) return false
  const normalized = { ...messageStore.normalizeServerMessage(event.message), senderAvatar: resolveFileUrl(event.message.senderAvatar) }
  if (normalized?.author?.type !== 'AGENT' || normalized.senderId != null) return false
  // Real confirmed response only. Generation/drafts add neither a pending message nor any unread state.
  messageStore.addMessage(chatId, normalized)
  chatStore.updateChat(chatId, { lastMessage: normalized.content, lastMessageTime: normalized.createdAt || normalized.timestamp })
  nextTick(() => { if (messageContext(normalized)()) messageListRef.value?.scrollToBottom() })
  return true
}

const isLoadingMessages = ref(false)
const messageLoadError = ref(false)
const loadingOlder = ref(false)
const hasOlder = ref(false)
let nextHistoryPage = 0
// All history writers share one generation, including around and account reset.
let historyRequest = 0
const beginHistoryRequest = chat => {
  const request = ++historyRequest
  const session = userStore.captureSession()
  const generation = messageStore.getChatGeneration(chat.id), navigation = navigationGeneration.value, target = displayTarget.value
  return () => panelAlive && isImConversation.value && request === historyRequest && navigation === navigationGeneration.value && target === displayTarget.value &&
    sameAccountSession(session, userStore.captureSession()) && generation === messageStore.getChatGeneration(chat.id) && String(chat.id) === String(chatStore.activeChat?.id)
}
const normalizeRows = rows => (rows || []).map(dto => {
  const normalized = messageStore.normalizeServerMessage(dto)
  return {
    ...normalized,
    senderAvatar: resolveFileUrl(dto.senderAvatar),
    isSelf: normalized.isSelf
  }
})
const persistHistory = async (rows, current, readSource = null) => {
  if (!current()) return false
  await offlineStore.saveMessages(rows)
  if (!current()) return false
  if (!readSource && offlineStore.isAvailable()) {
    for (const dto of rows.filter(m => !m.isSelf)) {
      messageAPI.markDelivered ? messageAPI.markDelivered(dto.id).catch(() => {}) : null
    }
  }
  return true
}
const loadMessages = async chat => {
  if (!isImConversation.value || !chat || chat.id === AI_ASSISTANT_CHAT_ID || chat.type === 'AI') return
  const current = beginHistoryRequest(chat), visibleGeneration = visibleReadGeneration
  isLoadingMessages.value = true
  loadingOlder.value = false
  hasOlder.value = false
  nextHistoryPage = 0
  messageLoadError.value = false
  try {
    await messageStore.loadFromCache(chat.id, 50, current)
    if (!current()) return
    hasOlder.value = currentMessages.value.length > 0
    const response = await messageAPI.getChatMessages(chat.id, userStore.currentUser?.id, 0, 50)
    if (!current()) return
    const rows = normalizeRows(response.data)
    // Merge, never replace the hydrated cache, live messages or pending outbox.
    messageStore.mergeMessages(chat.id, rows, false)
    hasOlder.value = rows.length === 50
    nextHistoryPage = 1
    if (!await persistHistory(rows, current) || !current()) return
  } catch (error) {
    if (current()) messageLoadError.value = true
  } finally {
    if (current()) {
      isLoadingMessages.value = false
      if (!messageLoadError.value && visibleGeneration === visibleReadGeneration) {
        void requestReadState(true, current).catch(() => null) // Once after this real load, never a delta watcher or a stale summary/jump callback.
      }
    }
  }
}
const loadMoreMessages = async () => {
  const chat = chatStore.activeChat
  if (!isImConversation.value || !chat || !hasOlder.value || loadingOlder.value || isLoadingMessages.value) return
  const current = beginHistoryRequest(chat), visibleGeneration = visibleReadGeneration
  const page = nextHistoryPage
  loadingOlder.value = true
  try {
    const response = await messageAPI.getChatMessages(chat.id, userStore.currentUser?.id, page, 50)
    if (!current()) return
    const rows = normalizeRows(response.data)
    messageStore.mergeMessages(chat.id, rows, false)
    nextHistoryPage = page + 1
    hasOlder.value = rows.length === 50
    if (!await persistHistory(rows, current) || !current()) return
    loadingOlder.value = false
    if (visibleGeneration === visibleReadGeneration) void requestReadState(true, current).catch(() => null)
  } catch {
    if (current()) ElMessage.error(t('chat.messagesLoadFailed'))
  } finally {
    if (current()) loadingOlder.value = false
  }
}
const retryLoadMessages = () => loadMessages(chatStore.activeChat)
watch([() => activeView.value, navigationGeneration, () => displayTarget.value, () => chatStore.activeChat?.id, () => userStore.currentUser?.id, () => userStore.token], () => {
  ++historyRequest
  isLoadingMessages.value = false
  loadingOlder.value = false
  hasOlder.value = false
  replyToMessage.value = null
  loadMessages(chatStore.activeChat)
}, { immediate: true, flush: 'sync' })
onBeforeUnmount(() => {
  cancelReadUi(); document.removeEventListener('visibilitychange', cancelHiddenReads)
  panelAlive = false; ++historyRequest; closeOwnedMessageBox()
})

const handleSendMessage = (data, type = 'TEXT') => {
  if (!isImConversation.value || !chatStore.activeChat || !userStore.currentUser) return

  const chatId = chatStore.activeChat.id
  const user = userStore.currentUser

  // Handle file message (data is an object) vs text message (data is a string)
  const isFileMessage = typeof data === 'object' && data.fileUrl
  const content = isFileMessage ? data.content : data
  const messageType = isFileMessage ? data.type : type
  const fileUrl = isFileMessage ? data.fileUrl : null

  const sendResult = websocket.sendMessage(
    chatId,
    user.id,
    content,
    messageType.toLowerCase(),
    fileUrl,
    replyToMessage.value?.id || null
  )

  // Create optimistic message (show immediately)
  const optimisticMessage = {
    id: `temp-${Date.now()}`,
    chatId: chatId,
    senderId: user.id,
    author: { type: 'USER', id: String(user.id) },
    senderName: user.nickname,
    senderAvatar: user.avatar,
    content: content,
    type: messageType,
    fileUrl: fileUrl,
    fileId: isFileMessage ? data.fileId : null,
    fileName: isFileMessage ? data.fileName : null,
    fileSize: isFileMessage ? data.fileSize : null,
    mimeType: isFileMessage ? data.mimeType : null,
    downloadUrl: isFileMessage ? data.fileUrl : null,
    previewUrl: isFileMessage ? data.previewUrl : null,
    timestamp: new Date().toISOString(),
    createdAt: new Date().toISOString(),
    isRead: false,
    isSelf: true,
    replyToMessageId: replyToMessage.value?.id || null,
    replyToMessage: replyToMessage.value || null,
    reactions: [],
    clientMsgId: sendResult.clientMsgId,
    status: 'sending'
  }

  // Add message to store immediately
  messageStore.addMessage(chatId, optimisticMessage)
  const sendSession = userStore.captureSession(), generation = messageStore.getChatGeneration(chatId), current = messageContext()
  nextTick(() => {
    if (current() && sameAccountSession(sendSession, userStore.captureSession())) messageListRef.value?.scrollToBottom()
  })

  // Consume the send promise so failures (not connected / ACK timeout) flip the
  // bubble to a retryable "failed" state right away instead of hanging.
  if (sendResult?.promise) {
    sendResult.promise.catch(() => {
      // Delivery state remains on its owned message generation while the canvas is absent.
      if (sameAccountSession(sendSession, userStore.captureSession()) && generation === messageStore.getChatGeneration(chatId)) messageStore.markMessageFailed(chatId, sendResult.clientMsgId)
    })
  }

  replyToMessage.value = null
}

const handleResend = (msg) => {
  if (!msg || !messageContext(msg)()) return
  const chatId = msg.chatId || chatStore.activeChat?.id
  if (!chatId) return
  if (!msg.clientMsgId || !isMessageSelf(msg, userStore.currentUser?.id)) return
  const author = resolveMessageAuthor(msg)
  const result = websocket.sendMessage(chatId, userStore.currentUser.id, msg.content,
    msg.type.toLowerCase(), msg.fileUrl, msg.replyToMessageId, msg.clientMsgId)
  messageStore.updateMessageByClientMsgId(chatId, msg.clientMsgId, { author, status: 'sending', failed: false })
  const account = userStore.captureSession(), generation = messageStore.getChatGeneration(chatId)
  result.promise.catch(() => { if (sameAccountSession(account, userStore.captureSession()) && generation === messageStore.getChatGeneration(chatId)) messageStore.markMessageFailed(chatId, msg.clientMsgId) })
}

const handleReply = (msg) => {
  if (!msg || msg.isRecalled || !messageContext(msg)()) return
  replyToMessage.value = msg
}

const handleEditMessage = async (msg) => {
  const current = messageContext(msg), box = {}
  if (!msg || msg.isRecalled || !current() || ownedMessageBox) return
  try {
    if (msg.canEdit === false) {
      ElMessage.warning(t('chat.editExpired'))
      return
    }
    ownedMessageBox = box
    const { value } = await ElMessageBox.prompt(t('chat.editMessage'), t('chat.edit'), {
      inputValue: msg.content,
      inputType: 'textarea',
      confirmButtonText: t('chat.save'),
      cancelButtonText: t('chat.cancel')
    })
    if (ownedMessageBox === box) ownedMessageBox = null
    if (!current()) return
    const next = (value || '').trim()
    if (!next || next === msg.content) return
    const response = await messageAPI.editMessage(msg.id, next)
    if (!current()) return
    messageStore.applyServerMessage(msg.chatId, {
      ...response.data,
      senderNickname: msg.senderName,
      senderAvatar: msg.senderAvatar
    })
  } catch (error) {
    if (!current() || error === 'cancel' || error === 'close') return
    const key = error?.response?.data?.messageKey
    if (key === 'error.message.edit.too_many') {
      ElMessage.warning(t('chat.editTooMany'))
    } else if (key === 'error.message.edit.expired') {
      ElMessage.warning(t('chat.editExpired'))
    } else {
      console.error('Failed to edit message:', error)
      ElMessage.error(t('chat.editFailed'))
    }
  } finally { if (ownedMessageBox === box) ownedMessageBox = null }
}

const handleRecallMessage = async (msg) => {
  const current = messageContext(msg), box = {}
  if (!msg || msg.isRecalled || !current() || ownedMessageBox) return
  try {
    if (msg.canRecall === false) {
      ElMessage.warning(t('chat.recallExpired'))
      return
    }
    ownedMessageBox = box
    await ElMessageBox.confirm(t('chat.confirmRecallMessage'), t('chat.recallMessage'), {
      confirmButtonText: t('chat.recall'),
      cancelButtonText: t('chat.cancel'),
      type: 'warning'
    })
    if (ownedMessageBox === box) ownedMessageBox = null
    if (!current()) return
    const response = await messageAPI.recallMessage(msg.id)
    if (!current()) return
    messageStore.applyServerMessage(msg.chatId, {
      ...response.data,
      senderNickname: msg.senderName,
      senderAvatar: msg.senderAvatar
    })
  } catch (error) {
    if (!current() || error === 'cancel' || error === 'close') return
    const key = error?.response?.data?.messageKey
    if (key === 'error.message.recall.expired') {
      ElMessage.warning(t('chat.recallExpired'))
    } else {
      console.error('Failed to recall message:', error)
      ElMessage.error(t('chat.recallFailed'))
    }
  } finally { if (ownedMessageBox === box) ownedMessageBox = null }
}

const formatHistoryTime = (iso) => {
  if (!iso) return ''
  const d = new Date(iso)
  return Number.isFinite(d.getTime()) ? d.toLocaleString() : ''
}

const handleViewEditHistory = async (msg) => {
  const current = messageContext(msg), box = {}
  if (!msg || !msg.id || !current() || ownedMessageBox) return
  try {
    const response = await messageAPI.getEditHistory(msg.id)
    if (!current()) return
    const history = response.data || []
    if (!history.length) {
      ElMessage.info(t('chat.editHistoryEmpty'))
      return
    }
    const items = history.map((item, idx) => h('div', {
      key: item.id,
      style: {
        padding: '10px 0',
        borderBottom: idx === history.length - 1 ? 'none' : '1px solid rgba(68, 71, 72, 0.3)'
      }
    }, [
      h('div', {
        style: { fontSize: '12px', color: '#8e9192', marginBottom: '6px', fontWeight: '600' }
      }, `#${idx + 1} · ${formatHistoryTime(item.editedAt)}`),
      h('div', {
        style: { fontSize: '13px', color: '#f2b8b5', marginBottom: '4px', wordBreak: 'break-word' }
      }, `− ${item.previousContent || ''}`),
      h('div', {
        style: { fontSize: '13px', color: '#ffffff', wordBreak: 'break-word' }
      }, `+ ${item.newContent || ''}`)
    ]))
    ownedMessageBox = box
    await ElMessageBox.alert(
      h('div', { style: { maxHeight: '320px', overflowY: 'auto' } }, items),
      t('chat.editHistory'),
      {
        confirmButtonText: t('common.ok')
      }
    )
    if (!current()) return
  } catch (error) {
    if (!current() || error === 'cancel' || error === 'close') return
    console.error('Failed to load edit history:', error)
    ElMessage.error(t('chat.editHistoryFailed'))
  } finally { if (ownedMessageBox === box) ownedMessageBox = null }
}

const handleReactMessage = async (msg, emoji) => {
  const current = messageContext(msg)
  if (!msg || !emoji || !current()) return
  try {
    const response = await messageAPI.toggleReaction(msg.id, emoji)
    if (!current()) return
    messageStore.updateReactions(msg.chatId, msg.id, response.data || [])
  } catch (error) {
    if (!current()) return
    console.error('Failed to update reaction:', error)
    ElMessage.error(t('chat.reactionFailed'))
  }
}

</script>


<style scoped>
.middle-panel-content { display:flex; flex:1; flex-direction:column; width:100%; min-width:0; min-height:0; height:100%; }
.middle-panel-content[inert] { pointer-events:none; }
.agent-creation-overlay { position:absolute; inset:0; z-index:12; display:flex; flex-direction:column; align-items:center; justify-content:center; gap:12px; background:var(--wb-canvas); color:var(--nx-text-primary); }
.agent-creation-overlay p { max-width:min(400px, 85%); margin:0; font-size:13px; line-height:1.6; text-align:center; overflow-wrap:anywhere; }
.agent-creation-actions { display:flex; gap:10px; }
.agent-creation-actions button { padding:8px 16px; border:1px solid var(--nx-border); border-radius:8px; background:var(--nx-surface); color:var(--nx-text-primary); }
.agent-creation-actions button:focus-visible { outline:2px solid currentColor; outline-offset:3px; }
.middle-panel {
  display: flex;
  flex-direction: column;
  height: 100%;
  background: var(--nx-bg-chat);
  position: relative;
  min-width: 0;
}

.middle-panel.module-middle {
  container: middle-pane / inline-size;
}

.chat-stage {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  min-width: 0;
  background: var(--nx-bg-chat);
}

/* Faint monochrome dot grid used across Prism panes */
.grid-overlay {
  position: absolute;
  inset: 0;
  pointer-events: none;
  opacity: 0.025;
  background-image: radial-gradient(var(--nx-text-strong) 1px, transparent 1px);
  background-size: 24px 24px;
  z-index: 0;
}

/* ── Header ─────────────────────────────────────────────── */
.chat-header {
  height: var(--wb-app-height, 44px);
  min-height: var(--wb-app-height, 44px);
  padding: 0 16px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  background: var(--nx-surface-header);
  backdrop-filter: blur(calc(12px * var(--glass-blur-scale, 1)));
  -webkit-backdrop-filter: blur(calc(12px * var(--glass-blur-scale, 1)));
  border-bottom: 1px solid var(--nx-border-subtle);
  z-index: 20;
  flex-shrink: 0;
}

.header-info {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
  flex: 1;
  cursor: pointer;
}

.avatar-wrapper {
  position: relative;
  flex-shrink: 0;
}

.avatar-frame {
  width: 28px;
  height: 28px;
  border-radius: 9999px;
  overflow: hidden;
  background: var(--nx-surface-hover);
  box-shadow: 0 0 0 1px var(--nx-outline-soft);
}

.avatar-fallback {
  width: 100%;
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

.chat-avatar {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.status-dot {
  position: absolute;
  bottom: 0;
  right: 0;
  width: 8px;
  height: 8px;
  border-radius: 9999px;
  background: var(--tg-offline);
  box-shadow: 0 0 0 2px var(--nx-bg-chat);
}

.status-dot.online {
  background: var(--tg-online);
}

.chat-meta {
  display: flex;
  flex-direction: column;
  gap: 0;
  min-width: 0;
}

.name-row {
  display: flex;
  align-items: center;
  gap: 6px;
  min-height: 18px;
  min-width: 0;
}

.chat-name {
  font-size: 13px;
  line-height: 18px;
  font-weight: 600;
  letter-spacing: -0.015em;
  color: var(--nx-text-strong);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.role-chip {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--nx-surface-hover);
  color: var(--nx-text-secondary);
  line-height: 14px;
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 10px;
}

.status-row {
  display: flex;
  align-items: center;
  gap: 5px;
}

.status-pip {
  width: 6px;
  height: 6px;
  border-radius: 9999px;
  background: var(--nx-text-subtle);
  flex-shrink: 0;
}

.status-pip.online {
  background: var(--tg-online);
}

.chat-status {
  font-size: 11px;
  line-height: 14px;
  font-weight: 500;
  letter-spacing: 0.01em;
  color: var(--nx-text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.blade-restore-btn {
  flex-shrink: 0;
  margin-right: 2px;
  background: transparent;
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}

.action-btn {
  width: 28px;
  height: 28px;
  display: flex;
  align-items: center;
  justify-content: center;
  border: none;
  background: var(--nx-surface);
  border-radius: 6px;
  color: var(--nx-text-secondary);
  cursor: pointer;
  transition: all 0.15s ease;
}

.action-btn .material-symbols-outlined {
  font-size: 16px;
}

.action-btn--ai {
  width: auto;
  height: 30px;
  padding: 0 10px;
  gap: 5px;
  border-radius: 999px;
  border: 1px solid var(--nx-chat-pill-border, var(--nx-border));
  background: var(--nx-chat-pill-bg, var(--nx-surface));
  color: var(--nx-chat-accent, var(--nx-text-strong));
  font-size: 12px;
  font-weight: 500;
  white-space: nowrap;
}

.action-btn--ai .material-symbols-outlined {
  font-size: 15px;
}

.action-btn--ai:hover:not(:disabled) {
  background: var(--nx-chat-accent-soft, var(--nx-surface-hover));
  border-color: var(--nx-chat-accent, var(--nx-border-hover));
  color: var(--nx-chat-accent, var(--nx-text-strong));
}

.action-btn-label {
  line-height: 1;
}

.action-btn:hover:not(:disabled) {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

.action-btn:disabled {
  opacity: 0.35;
  cursor: not-allowed;
}

.action-divider {
  width: 1px;
  height: 16px;
  background: var(--nx-outline-soft);
  margin: 0 4px;
}

/* ── Message stream ─────────────────────────────────────── */
.messages-container {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
  padding: 0;
  background: var(--nx-bg-chat);
  position: relative;
  z-index: 1;
}

.messages-container::-webkit-scrollbar {
  width: 6px;
}

.messages-container::-webkit-scrollbar-track {
  background: transparent;
}

.messages-container::-webkit-scrollbar-thumb {
  background: var(--nx-border-strong);
  border-radius: 9999px;
}

.messages-container::-webkit-scrollbar-thumb:hover {
  background: var(--nx-text-muted);
}

.msg-state {
  height: 100%;
  min-height: 240px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  text-align: center;
  padding: 24px;
  position: relative;
  z-index: 1;
}

.msg-state-icon {
  font-size: 40px;
  color: var(--nx-text-subtle);
}

.msg-state-icon--error {
  color: var(--nx-danger);
}

.msg-state-text {
  font-size: 12px;
  color: var(--nx-text-secondary);
  margin: 0;
}

.msg-retry {
  margin-top: 4px;
  padding: 6px 16px;
  border: 1px solid var(--nx-outline-medium);
  border-radius: 4px;
  background: var(--nx-surface);
  color: var(--nx-text-primary);
  font-size: 12px;
  cursor: pointer;
  transition: all 0.15s ease;
}

.msg-retry:hover {
  background: var(--nx-surface-hover);
}

.msg-state--loading {
  color: var(--nx-text-strong);
}

.msg-refresh-indicator {
  position: absolute;
  top: 10px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 4;
  pointer-events: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  color: var(--nx-text-strong);
}

/* ── Composer ───────────────────────────────────────────── */
.input-area {
  flex-shrink: 0;
  padding: 0 16px 12px;
  background: var(--nx-bg-chat);
  z-index: 20;
}

@container middle-pane (max-width: 480px) {
  .chat-header {
    padding: 0 10px;
    gap: 8px;
  }

  .header-info {
    gap: 8px;
  }

  .action-divider {
    margin: 0 2px;
  }
}

@container middle-pane (max-width: 420px) {
  .role-chip {
    display: none;
  }
}

/* ── Unified welcome empty state & directory actions ────── */
.middle-loading-stage {
  flex: 1;
  min-height: 0;
  min-width: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--wb-canvas, var(--nx-bg-chat));
  color: var(--nx-text-strong);
}

.welcome-empty-stage {
  flex: 1;
  min-height: 0;
  min-width: 0;
  display: flex;
  flex-direction: column;
  background: var(--nx-bg-chat);
}

.welcome-context-actions {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 0 24px 24px;
  background: var(--nx-bg-chat);
  flex-shrink: 0;
}

.standby-btn {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 16px;
  border: none;
  border-radius: 8px;
  background: var(--nx-surface-raised);
  color: var(--nx-text-strong);
  cursor: pointer;
  transition: all 0.15s cubic-bezier(0.4, 0, 0.2, 1);
}

.standby-btn-label {
  font-size: 12px;
  line-height: 18px;
  font-weight: 500;
  letter-spacing: 0.01em;
}

.standby-btn .material-symbols-outlined {
  font-size: 18px;
  color: var(--nx-text-secondary);
}

.standby-btn:hover {
  background: var(--nx-surface-hover);
}

.standby-btn:active {
  transform: scale(0.98);
}

.standby-btn.primary {
  background: var(--nx-primary);
  color: var(--nx-on-primary);
  box-shadow: var(--nx-shadow-sm);
}

.standby-btn.primary .material-symbols-outlined {
  color: var(--nx-on-primary);
}

.standby-btn.primary:hover {
  background: var(--nx-primary-hover);
}

/* ── Mobile back button ─────────────────────────────────── */
.mobile-back-btn {
  width: 32px;
  height: 32px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  border: none;
  background: var(--nx-surface);
  border-radius: 4px;
  color: var(--nx-text-secondary);
  cursor: pointer;
  transition: all 0.15s ease;
}

.mobile-back-btn .material-symbols-outlined {
  font-size: 18px;
}

.mobile-back-btn:hover {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
  .chat-header {
    height: auto;
    min-height: 56px;
    padding: 6px 8px;
    gap: 4px;
    flex-wrap: wrap;
  }

  .header-info {
    flex-basis: 100%;
    gap: 8px;
  }

  .header-actions {
    width: 100%;
    justify-content: flex-end;
  }

  .avatar-frame {
    width: 32px;
    height: 32px;
  }

  .action-btn,
  .mobile-back-btn {
    width: 44px;
    height: 44px;
  }

  .action-btn .material-symbols-outlined,
  .mobile-back-btn .material-symbols-outlined {
    font-size: 18px;
  }

  .input-area {
    padding: 0 8px 8px;
  }
}

/* ── Directory welcome actions: compact layouts ─────────── */
@media (max-width: 900px) {
  .welcome-context-actions {
    gap: 8px;
    padding: 0 16px 20px;
  }

  .standby-btn {
    padding: 9px 13px;
    font-size: 12.5px;
  }
}

@media (max-width: 560px) {
  .welcome-context-actions {
    flex-direction: column;
    align-items: stretch;
    padding: 0 16px 16px;
  }

  .standby-btn {
    width: 100%;
    justify-content: center;
  }
}

/* Batch 4C-3: macOS surface & typography alignment for MiddlePanel */
.middle-panel {
  --mp-canvas: var(--nx-bg-chat);
  --mp-surface: var(--nx-surface-raised);
  --mp-surface-hover: var(--nx-surface-hover);
  --mp-text-primary: var(--nx-text-primary);
  --mp-text-secondary: var(--nx-text-secondary);
  --mp-focus-ring: 0 0 0 3px var(--nx-focus-glow);
  background: var(--mp-canvas);
  font-family: -apple-system, BlinkMacSystemFont, 'SF Pro Text', 'PingFang SC', 'Helvetica Neue', sans-serif;
}

.middle-panel .grid-overlay,
.middle-panel .empty-state .grid-overlay {
  display: none;
  background-image: none;
}

.middle-panel .chat-header {
  height: 64px;
  min-height: 64px;
  padding: 0 24px;
  background: var(--mp-canvas);
  border-bottom: none;
  box-shadow: none;
}

.middle-panel .avatar-wrapper,
.middle-panel .avatar-frame {
  width: 36px;
  height: 36px;
}

.middle-panel .avatar-frame {
  border: none;
  box-shadow: none;
  background: var(--mp-surface);
}

.middle-panel .status-dot {
  box-shadow: 0 0 0 2px var(--mp-canvas);
}

.middle-panel .chat-name {
  font-family: inherit;
  font-size: 14px;
  font-weight: 600;
  line-height: 1.3;
  color: var(--mp-text-primary);
}

.middle-panel .chat-status {
  font-family: inherit;
  font-size: 12px;
  line-height: 1.35;
  color: var(--mp-text-secondary);
}

.middle-panel .role-chip {
  font-family: inherit;
  border: none;
  border-radius: 6px;
  background: var(--mp-surface);
  color: var(--mp-text-secondary);
}

.middle-panel .action-btn,
.middle-panel .blade-restore-btn {
  width: 32px;
  height: 32px;
  border: none;
  border-radius: 10px;
  background: transparent;
  color: var(--mp-text-secondary);
  box-shadow: none;
}

.middle-panel .action-btn:hover:not(:disabled),
.middle-panel .blade-restore-btn:hover:not(:disabled) {
  background: var(--mp-surface);
  color: var(--mp-text-primary);
}

.middle-panel .action-btn.action-btn--ai {
  width: auto;
  height: 30px;
  padding: 0 10px;
  border: none;
  border-radius: 999px;
  background: var(--mp-surface);
  color: var(--mp-text-primary);
}

.middle-panel .action-btn.action-btn--ai:hover:not(:disabled) {
  background: var(--mp-surface-hover);
  color: var(--mp-text-primary);
}

.middle-panel .action-divider {
  display: none;
}

.middle-panel .chat-stage,
.middle-panel .messages-container,
.middle-panel .input-area,
.middle-panel .welcome-empty-stage,
.middle-panel .welcome-context-actions,
.middle-panel .empty-state {
  background: var(--mp-canvas);
  border: none;
  box-shadow: none;
}

.middle-panel .msg-state-text {
  font-family: inherit;
  color: var(--mp-text-secondary);
}

.middle-panel .msg-retry {
  font-family: inherit;
  border: none;
  border-radius: 10px;
  background: var(--mp-surface);
  color: var(--mp-text-primary);
  box-shadow: none;
}

.middle-panel .msg-retry:hover:not(:disabled) {
  background: var(--mp-surface-hover);
}

.middle-panel .standby-topbar,
.middle-panel .standby-state,
.middle-panel .standby-telemetry,
.middle-panel .standby-copy,
.middle-panel .welcome-title,
.middle-panel .welcome-subtitle,
.middle-panel .standby-actions,
.middle-panel .standby-btn,
.middle-panel .standby-strip,
.middle-panel .standby-meta {
  font-family: inherit;
  border: none;
  box-shadow: none;
}

.middle-panel .standby-btn {
  border-radius: 12px;
}

.middle-panel .action-btn:focus-visible,
.middle-panel .blade-restore-btn:focus-visible,
.middle-panel .msg-retry:focus-visible,
.middle-panel .standby-btn:focus-visible {
  outline: none;
  box-shadow: var(--mp-focus-ring);
}

@media (max-width: 768px),
  (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
  .middle-panel .chat-header {
    height: auto;
    min-height: 0;
    flex-shrink: 1;
    overflow-y: auto;
    padding: 4px 8px;
  }

  .middle-panel .input-area {
    max-height: 100%;
    overflow-y: auto;
  }

  .middle-panel .header-actions {
    min-width: 0;
    max-width: 100%;
    overflow-x: auto;
    justify-content: flex-start;
  }

  .middle-panel .header-actions > * {
    flex: none;
  }

  .middle-panel .header-actions .action-btn,
  .middle-panel .header-actions .el-button {
    min-height: 44px;
  }
}
</style>
