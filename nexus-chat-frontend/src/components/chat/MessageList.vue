<template>
  <div class="message-list" ref="listRef" tabindex="0" @scroll="handleScroll"
    @wheel.passive="noteUserScroll" @touchmove.passive="noteUserScroll" @pointerdown="noteUserScroll" @keydown="noteUserScroll">
    <el-button v-if="pendingNew" class="new-message-notice" @click="scrollToBottom" aria-live="polite">{{ pendingNew }} ↓</el-button>
    <div class="message-stream" ref="streamRef">
    <el-button v-if="hasOlder && !loadingOlder" class="older-message-entry" :aria-label="$t('historyLoadOlder')" @click="$emit('loadMore')">{{ $t('historyLoadOlder') }} ↑</el-button>
    <div v-else-if="loadingOlder" class="older-message-loading">
      <ParticleSphereLoader
        size="sm"
        :visible="loadingOlder"
        :active="loadingOlder"
        :aria-label="$t('historyLoadOlder')"
      />
    </div>
    <template v-for="(msg, i) in messages" :key="messageTailKey(msg)">
    <div v-if="startsNewDay(i)" class="date-divider">
      <span class="date-pill">{{ formatDayLabel(msg.timestamp) }}</span>
    </div>
    <div
      class="message-wrapper" :data-message-id="msg.id"
      :class="{ 'sent': isSelfMessage(msg), 'grouped': isGroupedWithPrev(i), 'picker-open': openPicker === msg.id }"
    >
      <!-- Avatar for received messages; no portrait → monochrome initial -->
      <div v-if="!isSelfMessage(msg)" class="message-avatar">
        <IdentityAvatar :src="msg.senderAvatar" :entity-id="msg.senderId" :label="msg.senderName" :size="32" class="clickable-avatar" @click="handleAvatarClick(msg.senderId)" />
      </div>

      <div class="message-content">
        <div class="message-meta" :class="{ 'meta-sent': isSelfMessage(msg) }">
          <span class="head-name">{{ messageAuthorLabel(msg, userStore.currentUser?.id, { selfLabel: $t('group.me'), unknownLabel: $t('chat.unknownUser') }) }}</span>
          <span class="message-time">{{ formatTime(msg.timestamp) }}</span>
          <button
            v-if="msg.isEdited && !msg.isRecalled"
            class="edited-label clickable"
            :title="$t('chat.editHistory')"
            @click="$emit('viewEditHistory', msg)"
          >{{ $t('chat.editedCount', { count: msg.editCount || 1 }) }}</button>
          <!-- Sending indicator -->
          <span v-if="isSelfMessage(msg) && msg.status === 'sending'" class="sending-status" :title="$t('chat.sending')">
            <el-icon :size="14" class="spin"><Loading /></el-icon>
          </span>
          <!-- Failed indicator (click to resend) -->
          <button v-else-if="isSelfMessage(msg) && msg.failed" class="failed-status" :title="$t('chat.clickToResend')" @click="$emit('resend', msg)">
            <el-icon :size="16"><WarningFilled /></el-icon>
          </button>
          <!-- Read status -->
          <span v-else-if="isSelfMessage(msg)" class="read-status">
            <svg v-if="msg.read || msg.readCount > 0" class="check-icon read" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5">
              <path d="M2 12l5 5L20 4M7 12l5 5L22 4" />
            </svg>
            <svg v-else class="check-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5">
              <path d="M5 12l5 5L20 7" />
            </svg>
          </span>
          <div class="message-actions">
            <button
              v-if="canCopyMessage(msg)"
              type="button"
              class="inline-action"
              :title="$t('chat.copyText')"
              :aria-label="$t('chat.copyText')"
              @click="handleCopyText(msg.content)"
            ><span class="material-symbols-outlined">content_copy</span></button>
            <button
              v-if="canSuggestReply(msg)"
              type="button"
              class="inline-action"
              :title="$t('chat.ai.replySuggest')"
              :aria-label="$t('chat.ai.replySuggest')"
              @click="$emit('suggestReply', msg)"
            ><span class="material-symbols-outlined">quickreply</span></button>
            <el-button
              v-if="canGenerateAgentDraft(msg)"
              text
              class="inline-action agent-draft-action"
              :disabled="agentDraftBusy"
              :title="`为 @${agentDraftBinding.agentId} 生成草稿（不会发送）`"
              :aria-label="`为 @${agentDraftBinding.agentId} 生成助手回复草稿`"
              @click="generateAgentDraft(msg)"
            >@{{ agentDraftBinding.agentId }}</el-button>
            <el-dropdown v-if="canSummarizeFrom(msg)" trigger="click"
              @visible-change="visible => captureSummaryMenu(msg, visible)"
              @command="command => command === 'summary-from' && summarizeFrom(msg)">
              <el-button text class="inline-action" :disabled="summaryBusy" title="消息菜单" aria-label="消息菜单" aria-haspopup="menu">
                <span class="material-symbols-outlined" aria-hidden="true">more_horiz</span>
              </el-button>
              <template #dropdown>
                <el-dropdown-menu><el-dropdown-item command="summary-from" :disabled="summaryBusy">从这里总结</el-dropdown-item></el-dropdown-menu>
              </template>
            </el-dropdown>
            <button class="inline-action" :title="$t('chat.reply')" :aria-label="$t('chat.reply')" @click="$emit('reply', msg)"><span class="material-symbols-outlined">reply</span></button>
            <el-popover
              placement="top"
              trigger="manual"
              :visible="openPicker === msg.id"
              :width="300"
              :show-arrow="false"
              popper-class="emoji-popper"
            >
              <template #reference>
                <button class="inline-action react-trigger" :title="$t('chat.react')" :aria-label="$t('chat.react')" @click.stop="togglePicker(msg.id)"><span class="material-symbols-outlined">add_reaction</span></button>
              </template>
              <div class="emoji-grid">
                <EmojiPicker
                  :key="pickerTheme"
                  :native="true"
                  :theme="pickerTheme"
                  :disable-skin-tones="true"
                  @select="(e) => pickEmoji(msg, e.i)"
                />
              </div>
            </el-popover>
            <button v-if="canEditMessage(msg)" class="inline-action" :title="$t('chat.edit')" :aria-label="$t('chat.edit')" @click="$emit('edit', msg)"><span class="material-symbols-outlined">edit</span></button>
            <button v-if="canRecallMessage(msg)" class="inline-action danger" :title="$t('chat.recall')" :aria-label="$t('chat.recall')" @click="$emit('recall', msg)"><span class="material-symbols-outlined">undo</span></button>
          </div>
        </div>
        <div class="message-bubble" :class="[isSelfMessage(msg) ? 'bubble-out' : 'bubble-in', { 'grp-cont': isGroupedWithPrev(i) }]">

          <div v-if="msg.replyToMessage" class="reply-preview">
            <span class="material-symbols-outlined reply-icon">reply</span>
            <div class="reply-body">
              <span class="reply-author">{{ messageAuthorLabel(msg.replyToMessage, userStore.currentUser?.id, { unknownLabel: $t('chat.unknownUser') }) }}</span>
              <span class="reply-text">{{ msg.replyToMessage.isRecalled ? $t('chat.messageRecalled') : msg.replyToMessage.content }}</span>
            </div>
          </div>

          <div v-if="msg.isRecalled" class="message-recalled">
            {{ isSelfMessage(msg)
              ? $t('chat.messageRecalledByYou')
              : $t('chat.messageRecalledBy', { name: msg.senderName || $t('chat.unknownUser') }) }}
          </div>

          <!-- Text Message -->
          <div v-else-if="msg.type === 'TEXT'" class="message-text">
            <template v-if="messageSegments(msg.content)">
              <template v-for="(seg, segIdx) in messageSegments(msg.content)" :key="segIdx">
                <span v-if="seg.type === 'text'" class="message-text-segment">{{ seg.text }}</span>
                <div v-else class="message-code-block">
                  <div class="message-code-header">
                    <span class="message-code-title">
                      <span class="message-code-lang">{{ seg.lang || 'code' }}</span>
                      <span class="message-code-lines">{{ $t('chat.codeLines', { count: codeLines(seg.code).length }) }}</span>
                    </span>
                    <button
                      type="button"
                      class="message-code-copy"
                      :title="$t('chat.copyCode')"
                      :aria-label="$t('chat.copyCode')"
                      @click="handleCopyText(seg.code)"
                    >
                      <span class="material-symbols-outlined">content_copy</span>
                      <span>{{ $t('chat.copyCode') }}</span>
                    </button>
                  </div>
                  <div class="message-code-pre" role="region" :aria-label="seg.lang || 'code'">
                    <div v-for="(line, lineIdx) in codeLines(seg.code)" :key="lineIdx" class="message-code-row">
                      <span class="message-code-ln" aria-hidden="true">{{ lineIdx + 1 }}</span>
                      <code class="message-code-line">{{ line || ' ' }}</code>
                    </div>
                  </div>
                </div>
              </template>
            </template>
            <template v-else>{{ msg.content }}</template>
          </div>

          <!-- Image Message -->
          <div v-else-if="msg.type === 'IMAGE'" class="message-image">
            <el-image
              :src="getPreviewSrc(msg)"
              :preview-src-list="[getPreviewSrc(msg)]"
              :alt="msg.fileName || $t('chat.image')"
              fit="cover"
              class="image-content"
              loading="lazy"
            >
              <template #error>
                <div class="image-error">
                  <el-icon :size="32"><PictureFilled /></el-icon>
                  <span>{{ $t('chat.failedToLoad') }}</span>
                </div>
              </template>
            </el-image>
          </div>

          <!-- Video Message -->
          <div v-else-if="msg.type === 'VIDEO'" class="message-video">
            <video
              :src="getPreviewSrc(msg)"
              controls
              preload="metadata"
              class="video-content"
            />
            <div class="file-name-row" v-if="msg.fileName">
              <span class="file-label">{{ msg.fileName }}</span>
              <a :href="getDownloadSrc(msg)" download class="download-link" :title="$t('chat.download')">
                <el-icon><Download /></el-icon>
              </a>
            </div>
          </div>

          <!-- Audio Message -->
          <div v-else-if="msg.type === 'AUDIO'" class="message-audio">
            <audio :src="getPreviewSrc(msg)" controls preload="metadata" class="audio-content" />
            <div class="file-name-row" v-if="msg.fileName">
              <span class="file-label">{{ msg.fileName }}</span>
            </div>
          </div>

          <!-- File Message -->
          <div v-else-if="msg.type === 'FILE'" class="message-file" @click="handleFileClick(msg)">
            <div class="file-icon-wrapper">
              <span class="material-symbols-outlined">description</span>
            </div>
            <div class="file-details">
              <span class="file-name">{{ msg.fileName || msg.content }}</span>
              <span class="file-meta">{{ formatFileSize(msg.fileSize) }}</span>
            </div>
            <a
              :href="getDownloadSrc(msg)"
              download
              class="file-download-btn"
              :title="$t('chat.download')"
              @click.stop
            >
              <span class="material-symbols-outlined">download</span>
            </a>
          </div>
        </div>

        <div v-if="msg.reactions?.length" class="reaction-row" :class="{ 'reaction-sent': isSelfMessage(msg) }">
          <button
            v-for="reaction in msg.reactions"
            :key="reaction.emoji"
            class="reaction-pill"
            :class="{ active: reaction.reactedByMe }"
            @click="$emit('react', msg, reaction.emoji)"
          >
            <span>{{ reaction.emoji }}</span>
            <span>{{ reaction.count }}</span>
          </button>
        </div>

      </div>
    </div>
    </template>
    </div>

  </div>
</template>

<script setup>
import IdentityAvatar from '@/components/identity/IdentityAvatar.vue'
import ParticleSphereLoader from '@/components/common/ParticleSphereLoader.vue'
import { ref, computed, nextTick, onMounted, onBeforeUnmount, watch } from 'vue'
import { useRouter } from 'vue-router'
import { WarningFilled, Download, PictureFilled, Loading } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { SERVER_BASE_URL } from '@/services/runtimeConfig'
import { fileAPI } from '@/services/api'
import { useSettingsStore } from '@/stores/settings'
import { useUserStore } from '@/stores/user'
import { sameAccountSession } from '@/router/navigation'
import { createMessageFiles } from '@/utils/messageFiles.mjs'
import { agentMessageBindingKey, agentMessageReference, canonicalSummaryMessageId, summaryAnchorReference,
  codeBlockLines, copyToClipboard, isValidServerMessageId, splitMessageCodeBlocks } from './chatAi.mjs'
import { isMessageSelf, messageAuthorLabel, messageTailKey, sameMessageAuthor } from '@/utils/messageAuthor.mjs'

import dayjs from 'dayjs'
import { useI18n } from 'vue-i18n'
import EmojiPicker from 'vue3-emoji-picker'
import 'vue3-emoji-picker/css'

const router = useRouter()
const { t } = useI18n()
const settings = useSettingsStore()
const userStore = useUserStore()

const props = defineProps({
  messages: {
    type: Array,
    default: () => []
  },
  chatId: { type: [String, Number], default: null },
  hasOlder: { type: Boolean, default: false },
  loadingOlder: { type: Boolean, default: false },
  agentDraftBinding: { type: Object, default: null },
  agentDraftBusy: Boolean,
  summaryBusy: Boolean,
  summaryContextKey: { type: String, default: null }
})

const emit = defineEmits(['reply', 'edit', 'recall', 'react', 'viewEditHistory', 'resend', 'loadMore', 'suggestReply', 'agentDraft', 'summaryFrom', 'visibleReady'])

const listRef = ref(null)
const fileRevision = ref(0)
const messageFiles = createMessageFiles({
  serverBase: SERVER_BASE_URL,
  // Refreshing every minute needs enough headroom to renew before expiry.
  renewBeforeMs: 90_000,
  getAccess: async reference => (await fileAPI.getAccess(reference)).data,
  onChange: () => { fileRevision.value++ }
})
const refreshMessageFiles = () => {
  void messageFiles.refresh(userStore.token && userStore.currentUser?.id != null ? props.messages : [])
}

watch(() => props.messages, refreshMessageFiles, { deep: true, immediate: true })
watch([() => userStore.token, () => userStore.currentUser?.id], () => {
  messageFiles.reset()
  refreshMessageFiles()
}, { flush: 'sync' })

// Emoji reaction picker open state (keyed by message id).
const openPicker = ref(null)
const pickerTheme = computed(() => settings.resolvedTheme)
const togglePicker = (id) => {
  openPicker.value = openPicker.value === id ? null : id
}
const pickEmoji = (msg, emoji) => {
  emit('react', msg, emoji)
  openPicker.value = null
}
const handleDocPointerDown = (e) => {
  if (openPicker.value === null) return
  const target = e.target
  if (target?.closest?.('.emoji-popper') || target?.closest?.('.react-trigger')) return
  openPicker.value = null
}

// Reactive clock for auto-expiring edit/recall buttons.
// Backend windows: 15 min edit, 2 min recall. Tick at 15s precision is enough.
const EDIT_WINDOW_MS = 15 * 60 * 1000
const RECALL_WINDOW_MS = 2 * 60 * 1000
const MAX_EDIT_COUNT = 3
const now = ref(Date.now())
let clockTimer = null
let fileTimer = null
onMounted(() => {
  clockTimer = setInterval(() => { now.value = Date.now() }, 15000)
  fileTimer = setInterval(refreshMessageFiles, 60_000)
  document.addEventListener('mousedown', handleDocPointerDown)
})
onBeforeUnmount(() => {
  if (clockTimer) clearInterval(clockTimer)
  if (fileTimer) clearInterval(fileTimer)
  messageFiles.reset()
  document.removeEventListener('mousedown', handleDocPointerDown)
})

const messageCreatedMs = (msg) => {
  const raw = msg?.createdAt || msg?.timestamp
  if (!raw) return 0
  const t = new Date(raw).getTime()
  return Number.isFinite(t) ? t : 0
}

// Consecutive-message grouping: same typed author within the existing short window.
const GROUP_GAP_MS = 5 * 60 * 1000

const isGroupedWithPrev = (i) => {
  const cur = props.messages[i]
  const prev = props.messages[i - 1]
  if (!cur || !prev || !sameMessageAuthor(cur, prev)) return false
  return (messageCreatedMs(cur) - messageCreatedMs(prev)) < GROUP_GAP_MS
}

const canCopyMessage = (msg) =>
  Boolean(msg && !msg.isRecalled && msg.type === 'TEXT' && typeof msg.content === 'string' && msg.content.length > 0)

const canSuggestReply = (msg) =>
  Boolean(canCopyMessage(msg) && isValidServerMessageId(msg.id))

const canGenerateAgentDraft = msg => Boolean(canCopyMessage(msg) && agentMessageBindingKey(props.agentDraftBinding)
  && String(props.agentDraftBinding.targetChatId) === String(props.chatId)
  && String(props.agentDraftBinding.ownerUserId) === String(userStore.currentUser?.id)
  && agentMessageReference(props.messages, msg.id, props.chatId))
const generateAgentDraft = msg => {
  if (props.agentDraftBusy || !canGenerateAgentDraft(msg)) return
  // Structured selection of a bound actor and a real row, never an arbitrary body-text @Agent regex.
  emit('agentDraft', { type: 'AGENT', actorId: props.agentDraftBinding.agentId,
    sourceMessageId: msg.id, replyToMessageId: msg.id })
}

let summaryMenuTicket = null
const clearSummaryMenu = () => { summaryMenuTicket = null }
const canSummarizeFrom = msg => {
  const id = canonicalSummaryMessageId(msg?.id), current = summaryAnchorReference(props.messages, id, props.chatId)
  const rendered = summaryAnchorReference([msg], id, props.chatId)
  return Boolean(userStore.isLoggedIn && props.summaryContextKey && current && rendered && current.key === rendered.key)
}
const captureSummaryMenu = (msg, visible) => {
  if (!visible) return // A dropdown may hide before dispatching its command; the ticket is consumed below.
  clearSummaryMenu()
  if (props.summaryBusy || !canSummarizeFrom(msg)) return
  const anchor = summaryAnchorReference(props.messages, msg.id, props.chatId)
  summaryMenuTicket = { anchorMessageId: anchor.id, anchorKey: anchor.key, contextKey: props.summaryContextKey,
    account: userStore.captureSession() }
}
const summarizeFrom = msg => {
  const ticket = summaryMenuTicket
  clearSummaryMenu() // Exactly one explicit command may consume this local menu selection.
  if (props.summaryBusy || !ticket || !canSummarizeFrom(msg)) return
  const account = userStore.captureSession(), anchor = summaryAnchorReference(props.messages, msg.id, props.chatId)
  if (!anchor || anchor.id !== ticket.anchorMessageId || anchor.key !== ticket.anchorKey || props.summaryContextKey !== ticket.contextKey
      || account.token !== ticket.account.token || account.revision !== ticket.account.revision) return
  // ID plus LOCAL invalidation only. No body/reply claim, Scope confirmation, author or message mutation is emitted.
  emit('summaryFrom', { anchorMessageId: anchor.id, invalidation: { contextKey: ticket.contextKey, anchorKey: anchor.key } })
}
watch([() => userStore.token, () => userStore.currentUser?.id, () => userStore.captureSession().revision,
  () => props.chatId, () => props.summaryContextKey], clearSummaryMenu, { flush: 'sync' })
watch(() => props.messages, () => {
  if (summaryMenuTicket && summaryAnchorReference(props.messages, summaryMenuTicket.anchorMessageId, props.chatId)?.key !== summaryMenuTicket.anchorKey) clearSummaryMenu()
}, { deep: true, flush: 'sync' })
onBeforeUnmount(clearSummaryMenu)

const messageSegments = (content) => splitMessageCodeBlocks(content)
const codeLines = (code) => codeBlockLines(code)

const handleCopyText = async (text) => {
  try {
    await copyToClipboard(text)
    ElMessage.success(t('chat.copied'))
  } catch {
    ElMessage.error(t('chat.copyFailed'))
  }
}

const isSelfMessage = (msg) => isMessageSelf(msg, userStore.currentUser?.id)

const canEditMessage = (msg) => {
  if (!msg || !isSelfMessage(msg) || msg.isRecalled) return false
  if (msg.type !== 'TEXT') return false
  if (msg.canEdit === false) return false
  if ((msg.editCount || 0) >= MAX_EDIT_COUNT) return false
  const created = messageCreatedMs(msg)
  return created > 0 && (now.value - created) < EDIT_WINDOW_MS
}

const canRecallMessage = (msg) => {
  if (!msg || !isSelfMessage(msg) || msg.isRecalled) return false
  if (msg.canRecall === false) return false
  const created = messageCreatedMs(msg)
  return created > 0 && (now.value - created) < RECALL_WINDOW_MS
}


const pendingNew = ref(0)
const streamRef = ref(null)
let followBottom = true
let savedAnchor = null
let resizeObserver = null
let resizeFrame = null
let scrollGeneration = 0
let disposed = false
let userScrollIntent = null, visibleReadyGeneration = 0
function cancelVisibleReady() { userScrollIntent = null; ++visibleReadyGeneration }
function noteUserScroll(event) {
  if (!event.isTrusted || disposed || document.visibilityState !== 'visible') return
  if (event.type === 'pointerdown' && event.target !== listRef.value) return // Only the scrollbar/list, not a summary/menu click.
  if (event.type === 'keydown' && (event.target !== listRef.value ||
      !['ArrowUp', 'ArrowDown', 'PageUp', 'PageDown', 'Home', 'End', ' '].includes(event.key))) return
  userScrollIntent = { chatId: props.chatId, account: userStore.captureSession() }
}
async function emitVisibleReady(reason) {
  const chatId = props.chatId, account = userStore.captureSession(), el = listRef.value, generation = scrollGeneration, readyGeneration = visibleReadyGeneration
  if (disposed || !el || !userStore.isLoggedIn || document.visibilityState !== 'visible') return false
  await nextTick()
  if (disposed || generation !== scrollGeneration || readyGeneration !== visibleReadyGeneration || el !== listRef.value || el.isConnected === false ||
      document.visibilityState !== 'visible' || String(chatId) !== String(props.chatId) ||
      !sameAccountSession(account, userStore.captureSession())) return false
  emit('visibleReady', { reason, chatId, owner: account.owner, sessionRevision: account.revision })
  return true // Readiness only; the parent/CORE2 gets the actual visible boundary and server proof.
}
const captureAnchor = () => {
  const el = listRef.value
  if (!el) return null
  const top = el.getBoundingClientRect().top
  const node = [...el.querySelectorAll('[data-message-id]')].find(n => n.getBoundingClientRect().bottom > top)
  return node ? { id: node.dataset.messageId, offset: node.getBoundingClientRect().top - top } : null
}
const restoreAnchor = anchor => {
  userScrollIntent = null // Programmatic anchor restoration is never a user read gesture.
  const el = listRef.value
  if (!el || !anchor) return
  const node = [...el.querySelectorAll('[data-message-id]')].find(n => n.dataset.messageId === anchor.id)
  if (node) el.scrollTop += node.getBoundingClientRect().top - el.getBoundingClientRect().top - anchor.offset
}
const handleScroll = () => {
  const el = listRef.value
  if (!el) return
  followBottom = el.scrollHeight - el.scrollTop - el.clientHeight < 60
  if (followBottom) pendingNew.value = 0
  savedAnchor = captureAnchor()
  if (el.scrollTop < 60 && !followBottom && props.hasOlder && !props.loadingOlder) emit('loadMore')
  const intent = userScrollIntent; userScrollIntent = null
  if (intent && String(intent.chatId) === String(props.chatId) && sameAccountSession(intent.account, userStore.captureSession())) {
    void emitVisibleReady('scroll') // One explicit intent, not a message/delta watcher or a poll.
  }
}
const scrollToBottom = () => {
  userScrollIntent = null
  if (listRef.value) listRef.value.scrollTop = listRef.value.scrollHeight
  followBottom = true
  pendingNew.value = 0
  savedAnchor = captureAnchor()
}
watch(() => [props.chatId, ...props.messages.map(m => messageTailKey(m))], async (keys, oldKeys = []) => {
  const generation = ++scrollGeneration
  const changedChat = keys[0] !== oldKeys[0]
  const oldIds = oldKeys.slice(1), ids = keys.slice(1)
  const shouldFollow = followBottom || changedChat
  const anchor = captureAnchor()
  const lastOld = oldIds.length ? ids.indexOf(oldIds[oldIds.length - 1]) : -1
  const appended = lastOld >= 0 ? props.messages.slice(lastOld + 1).filter(m => !oldIds.includes(messageTailKey(m))) : []
  // Prepending self history is not a send. Only a new optimistic tail is.
  const ownSend = appended.some(m => isSelfMessage(m) && m.status === 'sending')
  await nextTick()
  if (disposed || generation !== scrollGeneration) return
  if (shouldFollow || !oldIds.length || ownSend) { scrollToBottom(); return }
  restoreAnchor(anchor)
  savedAnchor = captureAnchor()
  pendingNew.value += appended.filter(m => !isSelfMessage(m)).length
}, { flush: 'pre' })
onMounted(() => {
  scrollToBottom()
  void emitVisibleReady('open')
  if (typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => {
      if (resizeFrame != null) cancelAnimationFrame(resizeFrame)
      resizeFrame = requestAnimationFrame(() => {
        resizeFrame = null
        if (disposed) return
        if (followBottom) scrollToBottom()
        else { restoreAnchor(savedAnchor); savedAnchor = captureAnchor() }
      })
    })
    resizeObserver.observe(listRef.value)
    resizeObserver.observe(streamRef.value)
  }
})
onBeforeUnmount(() => {
  disposed = true
  userScrollIntent = null
  ++scrollGeneration
  resizeObserver?.disconnect()
  if (resizeFrame != null) cancelAnimationFrame(resizeFrame)
})
const scrollToMessage = async (id, options = null) => {
  const current = typeof options?.isCurrent === 'function' ? options.isCurrent : () => true
  if (!current()) return false
  userScrollIntent = null // Source jump/summary navigation must stay read-only.
  const generation = ++scrollGeneration
  await nextTick()
  if (disposed || generation !== scrollGeneration || !current()) return false
  const el = listRef.value
  const node = [...(el?.querySelectorAll('[data-message-id]') || [])].find(n => n.dataset.messageId === String(id))
  if (node) {
    if (!current()) return false
    el.scrollTop += node.getBoundingClientRect().top - el.getBoundingClientRect().top - (el.clientHeight - node.offsetHeight) / 2
    followBottom = false
    savedAnchor = captureAnchor()
  }
  return !!node
}
defineExpose({ scrollToBottom, scrollToMessage, cancelVisibleReady })

// A day pill opens every calendar day in the stream ("今天 14:10").
const startsNewDay = (i) => {
  const cur = props.messages[i]
  if (!cur?.timestamp) return false
  if (i === 0) return true
  const prev = props.messages[i - 1]
  return !prev?.timestamp || !dayjs(cur.timestamp).isSame(dayjs(prev.timestamp), 'day')
}

const formatDayLabel = (time) => {
  const d = dayjs(time)
  const day = d.isSame(dayjs(), 'day') ? t('chat.today') : d.format('YYYY-MM-DD')
  return `${day} ${d.format('HH:mm')}`
}

const formatTime = (time) => settings.format(time)

const formatFileSize = (bytes) => {
  if (!bytes) return ''
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'
  if (bytes < 1024 * 1024 * 1024) return (bytes / (1024 * 1024)).toFixed(1) + ' MB'
  return (bytes / (1024 * 1024 * 1024)).toFixed(2) + ' GB'
}

const getPreviewSrc = (msg) => {
  void fileRevision.value
  return messageFiles.source(msg)
}

const getDownloadSrc = (msg) => {
  void fileRevision.value
  return messageFiles.source(msg, 'download') || '#'
}

const handleFileClick = (msg) => {
  const url = getDownloadSrc(msg)
  if (url && url !== '#') {
    window.open(url, '_blank', 'noopener,noreferrer')
  }
}

const handleAvatarClick = (senderId) => {
  if (senderId) {
    router.push(`/user/${senderId}`)
  }
}
</script>

<style scoped>
.inline-action.agent-draft-action { width: auto; min-width: 44px; min-height: 32px; padding: 4px 8px; margin: 0; }
@media (pointer: coarse) { .inline-action.agent-draft-action { min-height: 44px; } }
.message-stream { display: flex; flex-direction: column; flex-shrink: 0; width: 100%; }
.older-message-entry { align-self: center; flex-shrink: 0; color: var(--nx-text-primary); background: var(--nx-chat-pill-bg, var(--nx-surface)); border-color: var(--nx-chat-pill-border, var(--nx-border)); }
.older-message-loading { align-self: center; flex-shrink: 0; display: inline-flex; align-items: center; justify-content: center; padding: 4px 0; color: var(--nx-text-strong); }
.new-message-notice { position: sticky; top: 8px; z-index: 2; display: block; margin: 0 auto; color: var(--nx-text-primary); background: var(--nx-chat-pill-bg, var(--nx-surface)); border-color: var(--nx-chat-pill-border, var(--nx-border)); }
.message-list {
  overflow-anchor: none;
  box-sizing: border-box;
  height: 100%;
  overflow-y: auto;
  overflow-x: hidden;
  padding: 16px 24px;
  display: flex;
  flex-direction: column;
  position: relative;
  z-index: 1;
  scrollbar-width: none;
  -ms-overflow-style: none;
}

.message-list::-webkit-scrollbar {
  width: 0;
  height: 0;
  display: none;
}

/* ── Row ────────────────────────────────────────────────── */
.date-divider {
  display: flex;
  align-items: center;
  justify-content: center;
  margin: 4px 0;
}

.date-divider + .message-wrapper {
  margin-top: 16px;
}

.message-wrapper + .date-divider {
  margin-top: 20px;
}

.date-pill {
  padding: 4px 12px;
  border-radius: 9999px;
  background: var(--nx-chat-pill-bg, var(--nx-surface));
  border: 1px solid var(--nx-chat-pill-border, var(--nx-border-subtle));
  color: var(--nx-text-muted);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 12px;
  line-height: 16px;
  font-weight: 500;
  letter-spacing: 0.02em;
}

.message-wrapper {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  max-width: 75%;
  margin-top: 16px;
  animation: fadeInUp 0.2s ease-out;
}

.message-list > .message-wrapper:first-child {
  margin-top: 0;
}

@keyframes fadeInUp {
  from { opacity: 0; transform: translateY(6px); }
  to { opacity: 1; transform: translateY(0); }
}

.message-wrapper.sent {
  margin-left: auto;
  flex-direction: row-reverse;
}

.message-avatar {
  flex-shrink: 0;
  align-self: flex-start;
  margin-top: 2px;
  width: 32px;
}

.message-avatar .identity-avatar {
  border-radius: 50%;
  background: var(--nx-surface-hover);
  box-shadow: 0 0 0 1px var(--nx-border);
}

.avatar-initial {
  width: 32px;
  height: 32px;
  border-radius: 9999px;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
  box-shadow: 0 0 0 1px var(--nx-border);
}

.clickable-avatar {
  cursor: pointer;
  transition: opacity 0.15s ease;
}

.clickable-avatar:hover {
  opacity: 0.8;
}

.message-content {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
  min-width: 0;
}

.message-wrapper.sent .message-content {
  align-items: flex-end;
}

/* ── Bubbles ──────────────────────────────────────────────
   Paired monochrome surfaces driven by --tg-message-in / --tg-message-out. */
.message-bubble {
  padding: 16px;
  position: relative;
  max-width: 100%;
  transition: border-color 0.15s ease;
}

.bubble-in {
  background: var(--tg-message-in);
  color: var(--tg-message-in-text);
  backdrop-filter: blur(calc(12px * var(--glass-blur-scale, 1)));
  -webkit-backdrop-filter: blur(calc(12px * var(--glass-blur-scale, 1)));
  border: 1px solid var(--nx-chat-bubble-in-border, var(--nx-border-subtle));
  border-radius: 0 12px 12px 12px;
  box-shadow: var(--nx-shadow-sm);
}

.bubble-in:hover {
  border-color: var(--nx-border-hover);
}

.bubble-out {
  background: var(--tg-message-out);
  border: 1px solid var(--nx-chat-bubble-out-border, transparent);
  border-radius: 12px 0 12px 12px;
  color: var(--tg-message-out-text);
  box-shadow: var(--nx-shadow-sm);
}

.bubble-out ::selection {
  background: var(--nx-surface-active);
  color: var(--nx-text-strong);
}

.bubble-in .message-text {
  color: var(--tg-message-in-text);
}

.bubble-out .message-text {
  color: var(--tg-message-out-text);
}

.bubble-out .reply-author {
  color: var(--tg-message-out-text);
}

.bubble-out .message-recalled {
  color: var(--tg-message-out-text);
  opacity: 0.65;
}

.message-text {
  font-size: 12px;
  line-height: 1.625;
  letter-spacing: -0.005em;
  word-wrap: break-word;
  white-space: pre-wrap;
}

.message-text-segment {
  white-space: pre-wrap;
}

.message-code-block {
  margin: 6px 0;
  border-radius: 8px;
  border: 1px solid var(--nx-chat-border, var(--nx-border));
  background: var(--nx-chat-code-bg, var(--nx-surface-deep));
  overflow: hidden;
  text-align: left;
}

.message-code-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 4px 10px;
  border-bottom: 1px solid var(--nx-chat-border, var(--nx-border-subtle));
  font-size: 11px;
  color: var(--nx-text-muted);
}

.message-code-title {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.message-code-lang {
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  text-transform: lowercase;
}

.message-code-lines {
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 10.5px;
  color: var(--nx-text-subtle);
}

.message-code-copy {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 2px 6px;
  border: none;
  border-radius: 4px;
  background: transparent;
  color: var(--nx-text-secondary);
  font-size: 11px;
  cursor: pointer;
}

.message-code-copy:hover {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

.message-code-copy .material-symbols-outlined {
  font-size: 13px;
}

.message-code-pre {
  margin: 0;
  padding: 8px 0;
  overflow-x: auto;
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--nx-text-primary);
}

.message-code-row {
  display: flex;
  align-items: flex-start;
  padding: 0 10px;
  min-width: max-content;
}

.message-code-ln {
  flex: none;
  min-width: 26px;
  padding-right: 10px;
  text-align: right;
  color: var(--nx-text-subtle);
  user-select: none;
}

.message-code-line {
  white-space: pre;
  font-family: inherit;
}

.message-recalled {
  font-size: 12px;
  font-style: italic;
  color: var(--nx-text-subtle);
}

/* ── Reply quote ────────────────────────────────────────── */
.reply-preview {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  padding: 5px 8px;
  margin-bottom: 6px;
  background: var(--nx-tint-1);
  border-left: 2px solid var(--nx-border-hover);
  border-radius: 3px;
  max-width: 260px;
  overflow: hidden;
}

.bubble-out .reply-preview {
  background: color-mix(in srgb, var(--tg-message-out-text) 8%, transparent);
  border-left-color: color-mix(in srgb, var(--tg-message-out-text) 40%, transparent);
}

.reply-icon {
  font-size: 14px;
  color: var(--nx-text-muted);
  flex-shrink: 0;
  margin-top: 1px;
}

.bubble-out .reply-icon {
  color: var(--tg-message-out-text);
  opacity: 0.6;
}

.reply-body {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

.reply-author {
  font-size: 11px;
  font-weight: 600;
}

.reply-text {
  font-size: 11px;
  color: inherit;
  opacity: 0.75;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* ── Reactions ──────────────────────────────────────────── */
.reaction-row {
  display: flex;
  flex-wrap: wrap;
  gap: 3px;
  margin-top: 3px;
}

.reaction-row.reaction-sent {
  justify-content: flex-end;
}

.reaction-pill {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 1px 6px;
  border: 1px solid var(--nx-chat-pill-border, var(--nx-border));
  background: var(--nx-chat-pill-bg, var(--nx-surface));
  border-radius: 999px;
  font-size: 11px;
  color: var(--nx-text-secondary);
  cursor: pointer;
  transition: all 0.15s ease;
}

.reaction-pill:hover {
  border-color: var(--nx-border-hover);
}

.reaction-pill.active {
  border-color: var(--nx-chat-accent, var(--nx-primary));
  color: var(--nx-chat-accent, var(--nx-text-strong));
  background: var(--nx-chat-accent-soft, var(--nx-tint-2));
}

/* ── Attachments ────────────────────────────────────────── */
.message-image {
  max-width: 300px;
  border-radius: 8px;
  overflow: hidden;
  filter: grayscale(100%) contrast(1.05);
}

.image-content {
  width: 100%;
  height: auto;
  display: block;
}

.image-error {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  padding: 32px;
  color: var(--nx-text-subtle);
  font-size: 12px;
}

.message-video {
  max-width: 320px;
}

.video-content {
  width: 100%;
  max-height: 240px;
  border-radius: 8px;
  background: var(--nx-bg-rail);
  filter: grayscale(100%) contrast(1.05);
}

.message-audio {
  min-width: 240px;
}

.audio-content {
  width: 100%;
  height: 34px;
  filter: grayscale(100%);
}

.file-name-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 6px;
}

.file-label {
  font-size: 11px;
  color: var(--nx-text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  flex: 1;
}

.bubble-out .file-label {
  color: var(--tg-message-out-text);
  opacity: 0.7;
}

.download-link {
  color: var(--nx-text-muted);
  flex-shrink: 0;
  display: flex;
  align-items: center;
  transition: color 0.15s ease, opacity 0.15s ease;
}

.download-link:hover {
  color: var(--nx-text-strong);
}

.bubble-out .download-link {
  color: var(--tg-message-out-text);
  opacity: 0.65;
}

.bubble-out .download-link:hover {
  color: var(--tg-message-out-text);
  opacity: 1;
}

.message-file {
  display: flex;
  align-items: center;
  gap: 16px;
  cursor: pointer;
  min-width: 286px;
}

.file-icon-wrapper {
  width: 44px;
  height: 44px;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--nx-chat-code-bg, var(--nx-surface-hover));
  border: 1px solid var(--nx-chat-bubble-in-border, var(--nx-border));
  border-radius: 8px;
  color: var(--nx-text-strong);
  flex-shrink: 0;
}

.file-icon-wrapper .material-symbols-outlined {
  font-size: 22px;
}

.bubble-out .file-icon-wrapper {
  background: color-mix(in srgb, var(--tg-message-out-text) 10%, transparent);
  border-color: color-mix(in srgb, var(--tg-message-out-text) 18%, transparent);
  color: var(--tg-message-out-text);
}

.file-details {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.file-name {
  font-size: 12px;
  line-height: 18px;
  letter-spacing: 0.01em;
  font-weight: 500;
  color: var(--nx-text-strong);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.bubble-out .file-name {
  color: var(--tg-message-out-text);
}

.file-meta {
  font-size: 12px;
  line-height: 16px;
  font-weight: 500;
  letter-spacing: 0.02em;
  color: var(--nx-text-muted);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
}

.bubble-out .file-meta {
  color: var(--tg-message-out-text);
  opacity: 0.65;
}

.file-download-btn {
  width: 32px;
  height: 32px;
  display: flex;
  align-items: center;
  justify-content: center;
  border-radius: 4px;
  background: var(--nx-chat-code-bg, var(--nx-surface-hover));
  border: 1px solid var(--nx-chat-bubble-in-border, var(--nx-border));
  color: var(--nx-text-strong);
  transition: all 0.15s ease;
  flex-shrink: 0;
  text-decoration: none;
}

.file-download-btn:hover {
  background: var(--nx-surface-active);
  color: var(--nx-text-strong);
}

.file-download-btn .material-symbols-outlined {
  font-size: 18px;
}

.bubble-out .file-download-btn {
  background: color-mix(in srgb, var(--tg-message-out-text) 10%, transparent);
  border-color: color-mix(in srgb, var(--tg-message-out-text) 18%, transparent);
  color: var(--tg-message-out-text);
}

.bubble-out .file-download-btn:hover {
  background: color-mix(in srgb, var(--tg-message-out-text) 18%, transparent);
  color: var(--tg-message-out-text);
}

/* ── Head row: name + time above the bubble ─────────────── */
.message-meta {
  display: flex;
  align-items: center;
  gap: 4px;
  min-height: 16px;
}

.message-meta.meta-sent {
  justify-content: flex-end;
}

.head-name {
  font-size: 12px;
  line-height: 16px;
  font-weight: 500;
  letter-spacing: 0.02em;
  color: var(--nx-text-secondary);
}

/* Sent rows read "14:20 我": status → time → name */
.meta-sent .head-name {
  order: 3;
  color: var(--nx-text-strong);
}

.meta-sent .message-time {
  order: 2;
}

.message-time {
  font-size: 12px;
  line-height: 16px;
  font-weight: 500;
  letter-spacing: 0.02em;
  color: var(--nx-text-muted);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
}

.edited-label {
  font-size: 10px;
  color: var(--nx-text-subtle);
}

.edited-label.clickable {
  border: none;
  background: transparent;
  padding: 0;
  cursor: pointer;
  text-decoration: underline dotted;
  text-underline-offset: 2px;
}

.edited-label.clickable:hover {
  color: var(--nx-text-secondary);
}

.message-actions {
  display: inline-flex;
  align-items: center;
  gap: 1px;
}

.inline-action {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  border: none;
  background: transparent;
  color: var(--nx-text-subtle);
  border-radius: 4px;
  cursor: pointer;
  padding: 0;
  transition: background 0.15s ease, color 0.15s ease;
}

.inline-action:hover {
  background: var(--nx-tint-2);
  color: var(--nx-text-strong);
}

.inline-action.danger:hover {
  background: var(--nx-danger-bg);
  color: var(--nx-danger);
}

.inline-action .material-symbols-outlined {
  font-size: 16px;
}

/* Desktop: float the action toolbar beside the bubble */
@media (hover: hover) and (pointer: fine) {
  .message-content {
    position: relative;
  }

  .message-actions {
    position: absolute;
    top: 50%;
    transform: translateY(-50%);
    padding: 2px;
    background: var(--nx-chat-pill-bg, var(--nx-surface));
    border: 1px solid var(--nx-chat-pill-border, var(--nx-border));
    box-shadow: var(--nx-shadow-sm);
    border-radius: 6px;
    opacity: 0;
    pointer-events: none;
    transition: opacity 0.15s ease;
    z-index: 5;
  }

  .message-wrapper:not(.sent) .message-actions {
    left: calc(100% + 8px);
  }

  .message-wrapper.sent .message-actions {
    right: calc(100% + 8px);
  }

  .message-wrapper:hover .message-actions,
  .message-wrapper:focus-within .message-actions,
  .message-wrapper.picker-open .message-actions {
    opacity: 1;
    pointer-events: auto;
  }

  .message-actions::before {
    content: '';
    position: absolute;
    top: 0;
    bottom: 0;
    width: 14px;
  }

  .message-wrapper:not(.sent) .message-actions::before {
    left: -14px;
  }

  .message-wrapper.sent .message-actions::before {
    right: -14px;
  }
}

/* ── Delivery status ────────────────────────────────────── */
.read-status {
  display: flex;
  align-items: center;
}

.check-icon {
  width: 14px;
  height: 14px;
  color: var(--nx-text-subtle);
}

.check-icon.read {
  color: var(--nx-chat-accent, var(--nx-text-strong));
}

.failed-status {
  display: flex;
  align-items: center;
  cursor: pointer;
  border: none;
  background: transparent;
  color: var(--nx-danger);
  padding: 0;
}

.sending-status {
  display: flex;
  align-items: center;
  color: var(--nx-text-subtle);
}

.sending-status .spin {
  animation: msg-status-spin 0.9s linear infinite;
}

@keyframes msg-status-spin {
  to { transform: rotate(360deg); }
}

/* ── Mobile ─────────────────────────────────────────────── */
@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
  .message-list {
    padding: 10px 12px;
  }

  .message-wrapper {
    max-width: 88%;
  }

  .message-avatar {
    width: 28px;
  }

  .message-avatar .identity-avatar {
    width: 28px !important;
    height: 28px !important;
  }

  .message-bubble {
    padding: 7px 10px;
  }

  .message-text {
    font-size: 14px;
    line-height: 1.55;
  }

  .message-image {
    max-width: min(240px, 100%);
  }

  .message-video {
    max-width: min(260px, 100%);
  }

  .message-audio {
    min-width: 0;
    max-width: 100%;
  }

  .message-file {
    min-width: 0;
    max-width: 100%;
  }
}

@media (max-width: 375px) {
  .message-wrapper {
    max-width: 90%;
  }

  .message-list {
    padding: 8px 10px;
  }
}
</style>

<style>
/* Emoji picker popover is teleported to body, so it can't be scoped. */
.emoji-popper.el-popper {
  padding: 0 !important;
  border: none !important;
  background: transparent !important;
  box-shadow: none !important;
  min-width: unset !important;
}

.emoji-popper .v3-emoji-picker {
  width: 100% !important;
  border-radius: 8px !important;
  box-shadow: var(--nx-shadow-lg) !important;
}
</style>
