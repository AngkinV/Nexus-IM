<template>
  <div class="middle-panel" :class="{ 'module-middle': !isAiAssistant }">
    <!-- AI Assistant view (Mode A) -->
    <template v-if="isAiAssistant">
      <AgentChatView ref="agentChat" />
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

    <template v-else-if="isImConversation">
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
            </div>
          </div>
        </div>

        <div class="header-actions">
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

      <!-- Message stream -->
      <div class="messages-container">
        <div class="grid-overlay"></div>

        <!-- Loading (cold start) -->
        <div v-if="isLoadingMessages && !currentMessages.length" class="msg-state">
          <span class="msg-spinner"></span>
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
          :loading-older="loadingOlder || isLoadingMessages"
          @load-more="loadMoreMessages"
          @reply="handleReply"
          @edit="handleEditMessage"
          @recall="handleRecallMessage"
          @react="handleReactMessage"
          @view-edit-history="handleViewEditHistory"
          @resend="handleResend"
        />
      </div>

      <!-- Composer -->
      <div class="input-area">
        <MessageInput
          :chat-id="chatStore.activeChat.id"
          :reply-to="replyToMessage"
          @send="handleSendMessage"
          @cancel-reply="replyToMessage = null"
        />
      </div>
    </template>

    <!-- Only the chat homepage changes; directory standby and open conversations stay intact. -->
    <HomeWelcome
      v-else-if="activeView === 'chats'"
      :model-value="props.welcomeDraft"
      :busy="props.welcomeBusy"
      :error="props.welcomeError"
      @update:model-value="emit('update:welcomeDraft', $event)"
      @submit="emit('submitAiPrompt', $event)"
      @open-ai="emit('openAi')"
    />

    <!-- Existing standby is still used outside the chat homepage. -->
    <div v-else class="empty-state">
      <div class="grid-overlay"></div>

      <!-- Top alignment bar -->
      <div class="standby-topbar">
        <div class="standby-state">
          <span class="material-symbols-outlined">visibility</span>
          <span>{{ $t('chat.systemState') }}</span>
        </div>
        <div class="standby-telemetry">
          <div class="standby-ping">
            <span>{{ $t('chat.pingLabel') }}</span>
            <span class="bright">{{ $t('chat.pingValue') }}</span>
          </div>
          <div class="standby-sep"></div>
          <div>{{ $t('chat.cipherLabel') }}</div>
        </div>
      </div>

      <!-- Centerpiece visual & copy -->
      <div class="standby-center">
        <div class="standby-eye-wrap">
          <div class="standby-eye-halo"></div>
          <div class="standby-eye" aria-hidden="true"><ComputerEye /></div>
        </div>

        <div class="standby-copy">
          <div class="standby-pill">
            <span class="standby-dot"></span>
            {{ $t('chat.standbyMode') }}
          </div>

          <h2 class="welcome-title">{{ $t('chat.standbyTitle') }}</h2>

          <i18n-t keypath="chat.standbyDesc" tag="p" class="welcome-subtitle" scope="global">
            <template #kbd><kbd class="standby-inline-kbd">⌘N</kbd></template>
          </i18n-t>
        </div>

        <div class="standby-actions">
          <button class="standby-btn primary" type="button" @click="openNewChat">
            <span class="material-symbols-outlined">add</span>
            <span class="standby-btn-label">{{ $t('chat.startPrivateChat') }}</span>
            <span class="standby-kbd">⌘N</span>
          </button>
          <button class="standby-btn" type="button" @click="openNewGroup">
            <span class="material-symbols-outlined">group_add</span>
            <span class="standby-btn-label">{{ $t('chat.newGroup') }}</span>
            <span class="standby-kbd dim">⌘G</span>
          </button>
          <button class="standby-btn" type="button" @click="wakeAi">
            <span class="material-symbols-outlined">auto_awesome</span>
            <span class="standby-btn-label">{{ $t('chat.wakeAi') }}</span>
            <span class="standby-kbd dim">⌘J</span>
          </button>
        </div>
      </div>

      <!-- Bottom hardware-inspired status strip -->
      <div class="standby-strip">
        <div class="standby-rule"></div>
        <div class="standby-meta">
          <span class="standby-meta-item">
            <span class="material-symbols-outlined">lock</span>
            {{ $t('chat.encryptReady') }}
          </span>
          <span>·</span>
          <span>{{ $t('chat.latencyLabel') }}</span>
          <span>·</span>
          <span class="bright">{{ $t('chat.monoMode') }}</span>
        </div>
      </div>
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
import { AI_ASSISTANT_CHAT_ID, useAgentStore } from '@/stores/agent'
import { sameAccountSession } from '@/router/navigation'
import { useCallStore } from '@/stores/call'
import { messageAPI, resolveFileUrl } from '@/services/api'
import websocket from '@/services/websocket'
import offlineStore from '@/services/offlineStore'
import MessageList from '@/components/chat/MessageList.vue'
import MessageInput from '@/components/chat/MessageInput.vue'
import ComputerEye from '@/components/standby/ComputerEye.vue'
import HomeWelcome from '@/components/standby/HomeWelcome.vue'
import AgentChatView from '@/components/agent/AgentChatView.vue'
import ContactDetail from '@/components/contact/ContactDetail.vue'
import GroupDetail from '@/components/chat/GroupDetail.vue'
import { useContactStore } from '@/stores/contact'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useI18n } from 'vue-i18n'

const props = defineProps({
  welcomeDraft: { type: String, default: '' },
  welcomeBusy: Boolean,
  welcomeError: { type: String, default: '' }
})
const chatStore = useChatStore()
const messageStore = useMessageStore()
const userStore = useUserStore()
const callStore = useCallStore(), agentStore = useAgentStore()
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
const isImConversation = computed(() => activeView.value === 'chats' && ownsTarget('chat') &&
  String(displayTarget.value.id) === String(chatStore.activeChat?.id) && chatStore.activeChat?.id !== AI_ASSISTANT_CHAT_ID && chatStore.activeChat?.type !== 'AI')
const { t } = useI18n()
const messageListRef = ref(null)
const agentChat = ref(null)
const messageLocation = inject('messageLocation', ref(null))
watch(messageLocation, async target => {
  if (!target || !isImConversation.value || String(target.chatId) !== String(chatStore.activeChat?.id)) return
  const current = beginHistoryRequest(chatStore.activeChat)
  isLoadingMessages.value = true
  loadingOlder.value = false
  try {
    const response = await messageAPI.aroundMessage(target.chatId, target.id)
    if (!current() || target !== messageLocation.value) return
    const rows = normalizeRows(response.data)
    messageStore.mergeMessages(target.chatId, rows, false)
    await persistHistory(rows, current)
    if (!current()) return
    // Around windows are not offset pages. Resume older traversal at page zero
    // (deduped) rather than pretending the sparse window is a complete page.
    nextHistoryPage = 0
    hasOlder.value = true
    await nextTick()
    if (current()) await messageListRef.value?.scrollToMessage(target.id)
  } catch {
    if (current()) ElMessage.error(t('chat.messagesLoadFailed'))
  } finally {
    if (current()) isLoadingMessages.value = false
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
  if (activeView.value !== 'ai' || !isAiAssistant.value || !userStore.isLoggedIn) return false
  return agentChat.value?.openWorkbenchAction(action) ?? false
}
defineExpose({ openWorkbenchAction })

const detailContact = computed(() => {
  if (activeView.value !== 'contacts' || !ownsTarget('contact') || selectedContactId.value == null || String(displayTarget.value.id) !== String(selectedContactId.value)) return null
  return contactStore.contacts.find((c) => c.id === selectedContactId.value) || null
})
const detailGroup = computed(() => {
  if (activeView.value !== 'groups' || !ownsTarget('group') || selectedGroupId.value == null || String(displayTarget.value.id) !== String(selectedGroupId.value)) return null
  return chatStore.groupChats.find((g) => g.id === selectedGroupId.value) || null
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
const emit = defineEmits(['openNewChat', 'update:welcomeDraft', 'submitAiPrompt', 'openAi'])
const openNewChat = () => {
  emit('openNewChat')
}

// ── Prism c0: standby actions ────────────────────────────────────────────────
const requestCreateGroup = inject('requestCreateGroup', null)

const openNewGroup = () => {
  if (requestCreateGroup) {
    requestCreateGroup()
  } else {
    setActiveView('groups')
  }
}
const wakeAi = () => emit('openAi')

// Get messages for current chat from messageStore
const currentMessages = computed(() => {
  if (!isImConversation.value) return []
  return messageStore.getMessages(chatStore.activeChat.id)
})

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
const normalizeRows = rows => (rows || []).map(dto => ({
  ...messageStore.normalizeServerMessage(dto),
  senderAvatar: resolveFileUrl(dto.senderAvatar),
  isSelf: String(dto.senderId) === String(userStore.currentUser?.id)
}))
const persistHistory = async (rows, current) => {
  if (!current()) return false
  await offlineStore.saveMessages(rows)
  if (!current()) return false
  if (offlineStore.isAvailable()) {
    for (const dto of rows.filter(m => !m.isSelf)) {
      messageAPI.markDelivered ? messageAPI.markDelivered(dto.id).catch(() => {}) : null
    }
  }
  return true
}
const loadMessages = async chat => {
  if (!isImConversation.value || !chat || chat.id === AI_ASSISTANT_CHAT_ID || chat.type === 'AI') return
  const current = beginHistoryRequest(chat)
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
    await persistHistory(rows, current)
  } catch (error) {
    if (current()) messageLoadError.value = true
  } finally {
    if (current()) isLoadingMessages.value = false
  }
}
const loadMoreMessages = async () => {
  const chat = chatStore.activeChat
  if (!isImConversation.value || !chat || !hasOlder.value || loadingOlder.value || isLoadingMessages.value) return
  const current = beginHistoryRequest(chat)
  const page = nextHistoryPage
  loadingOlder.value = true
  try {
    const response = await messageAPI.getChatMessages(chat.id, userStore.currentUser?.id, page, 50)
    if (!current()) return
    const rows = normalizeRows(response.data)
    messageStore.mergeMessages(chat.id, rows, false)
    nextHistoryPage = page + 1
    hasOlder.value = rows.length === 50
    await persistHistory(rows, current)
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
onBeforeUnmount(() => { panelAlive = false; ++historyRequest; closeOwnedMessageBox() })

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
  if (!msg.clientMsgId || !userStore.currentUser || String(msg.senderId) !== String(userStore.currentUser.id)) return
  const result = websocket.sendMessage(chatId, msg.senderId, msg.content,
    msg.type.toLowerCase(), msg.fileUrl, msg.replyToMessageId, msg.clientMsgId)
  messageStore.updateMessageByClientMsgId(chatId, msg.clientMsgId, { status: 'sending', failed: false })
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

.msg-spinner {
  width: 22px;
  height: 22px;
  border-radius: 9999px;
  border: 2px solid var(--nx-surface-hover);
  border-top-color: var(--nx-primary);
  animation: spin 0.8s linear infinite;
}

@keyframes spin {
  to { transform: rotate(360deg); }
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

@container middle-pane (max-width: 760px) {
  .standby-eye {
    --eye-size: min(320px, 64cqi, 32vh);
  }
}

/* ── Standby state (Prism c0) ─────────────────────────────
   Values below are the exported screen's Tailwind classes resolved to CSS:
   section = flex-col justify-between items-center px-space-lg py-space-xl. */
.empty-state {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: space-between;
  position: relative;
  background: var(--nx-bg-chat);
  overflow: hidden;
  padding: 40px 24px;
}

.empty-state .grid-overlay {
  opacity: 0.03;
}

/* Top alignment bar: w-full max-w-3xl, font-code */
.standby-topbar {
  position: relative;
  z-index: 1;
  width: 100%;
  max-width: 768px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  color: var(--nx-text-secondary);
}

.standby-state {
  display: flex;
  align-items: center;
  gap: 4px;
  font-size: 13px;
  line-height: 22px;
  font-weight: 400;
  white-space: nowrap;
}

.standby-state .material-symbols-outlined {
  font-size: 16px;
  color: var(--nx-text-strong);
}

.standby-telemetry {
  display: flex;
  align-items: center;
  gap: 16px;
  font-size: 12px;
  line-height: 16px;
  font-weight: 500;
  letter-spacing: 0.02em;
  white-space: nowrap;
}

.standby-ping {
  display: flex;
  align-items: center;
  gap: 6px;
}

.standby-telemetry .bright {
  color: var(--nx-text-strong);
}

.standby-sep {
  width: 6px;
  height: 6px;
  border-radius: 9999px;
  background: var(--nx-outline-soft);
}

/* Centerpiece: my-auto max-w-xl */
.standby-center {
  position: relative;
  z-index: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  margin: auto 0;
  max-width: 576px;
}

.standby-eye-wrap {
  position: relative;
  cursor: crosshair;
  /* The bezel ring sits outside the canvas; keep it from clipping. */
  margin: 6% 0;
}

.standby-eye-halo {
  position: absolute;
  inset: -16px;
  border-radius: 9999px;
  background: var(--nx-floating-bg);
  filter: blur(24px);
  opacity: 0.5;
  transition: opacity 0.7s ease;
  pointer-events: none;
}

.standby-eye-wrap:hover .standby-eye-halo {
  opacity: 1;
}

.standby-eye {
  /* The canvas hugs the eye: a wide, short box. A square canvas would leave
     large empty bands above and below the almond and read as a panel. */
  --eye-size: min(620px, 84vw, 58vh);
  width: var(--eye-size);
  height: calc(var(--eye-size) * 0.667);
  position: relative;
  z-index: 1;
  flex-shrink: 0;
  margin: 0 auto;
}

.standby-copy {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  margin-top: -8px;
}

.standby-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 4px 12px;
  border-radius: 9999px;
  background: var(--nx-surface);
  color: var(--nx-text-secondary);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 12px;
  line-height: 16px;
  font-weight: 500;
  letter-spacing: 0.05em;
  text-transform: uppercase;
}

.standby-dot {
  width: 6px;
  height: 6px;
  border-radius: 9999px;
  background: var(--nx-primary);
  display: inline-block;
}

.welcome-title {
  font-size: 28px;
  line-height: 1.25;
  font-weight: 600;
  letter-spacing: -0.025em;
  color: var(--nx-text-strong);
  margin: 0;
}

.welcome-subtitle {
  max-width: 448px;
  font-size: 14px;
  line-height: 1.625;
  letter-spacing: -0.005em;
  font-weight: 400;
  color: var(--nx-text-secondary);
  margin: 0;
}

.standby-inline-kbd {
  padding: 2px 6px;
  border-radius: 4px;
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 12px;
  line-height: 16px;
  font-weight: 500;
  letter-spacing: 0.02em;
}

.standby-actions {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-top: 24px;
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

.standby-kbd {
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 12px;
  line-height: 16px;
  font-weight: 500;
  letter-spacing: 0.02em;
  opacity: 0.6;
  margin-left: 2px;
}

.standby-kbd.dim {
  color: var(--nx-text-secondary);
  opacity: 1;
}

/* Bottom strip: w-full max-w-2xl, in flow (justify-between pins it) */
.standby-strip {
  position: relative;
  z-index: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
  width: 100%;
  max-width: 672px;
}

.standby-rule {
  height: 1px;
  width: 96px;
  background: var(--nx-border-strong);
}

.standby-meta {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 16px;
  flex-wrap: wrap;
  color: var(--nx-text-muted);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 12px;
  line-height: 16px;
  font-weight: 500;
  letter-spacing: 0.02em;
  text-align: center;
}

.standby-meta-item {
  display: flex;
  align-items: center;
  gap: 6px;
}

.standby-meta .material-symbols-outlined {
  font-size: 14px;
}

.standby-meta .bright {
  color: var(--nx-text-primary);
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

/* ── Standby: compact layouts ───────────────────────────── */
@media (max-width: 900px) {
  .standby-eye {
    --eye-size: min(320px, 64vw, 32vh);
  }


  .welcome-title {
    font-size: 22px;
  }

  .welcome-subtitle {
    font-size: 13px;
  }

  .standby-actions {
    gap: 8px;
    margin-top: 20px;
  }

  .standby-btn {
    padding: 9px 13px;
    font-size: 12.5px;
  }
}

@media (max-width: 560px) {
  .standby-topbar {
    display: none;
  }

  .empty-state {
    padding: 16px;
    justify-content: flex-start;
    padding-top: 12px;
  }

  .standby-eye {
    --eye-size: min(200px, 58vw, 24vh);
    margin-bottom: -4px;
  }

  .standby-copy {
    gap: 6px;
  }

  .welcome-title {
    font-size: 18px;
  }

  .welcome-subtitle {
    font-size: 12px;
    line-height: 1.55;
  }

  .standby-actions {
    flex-direction: column;
    width: 100%;
    max-width: 260px;
    margin-top: 16px;
  }

  .standby-btn {
    width: 100%;
    justify-content: center;
  }

  .standby-strip {
    position: static;
    transform: none;
    margin-top: auto;
    padding-top: 16px;
    padding-bottom: 4px;
    max-width: 100%;
  }

  .standby-meta {
    gap: 8px;
    font-size: 10px;
  }
}

@media (max-height: 620px) and (min-width: 561px) {
  .standby-topbar {
    display: none;
  }

  .empty-state {
    padding: 16px 24px;
  }

  .standby-eye {
    --eye-size: min(220px, 55vw, 30vh);
  }

  .welcome-title {
    font-size: 20px;
  }

  .standby-actions {
    margin-top: 16px;
  }
}
</style>
