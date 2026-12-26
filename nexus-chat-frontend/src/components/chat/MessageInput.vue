<template>
  <div class="input-container">
    <div v-if="replyTo" class="replying-bar">
      <div class="replying-body">
        <span class="replying-label">{{ $t('chat.replyingTo', { name: replyTo.senderName || $t('chat.unknownUser') }) }}</span>
        <span class="replying-text">{{ replyTo.content }}</span>
      </div>
      <button class="replying-close" @click="$emit('cancelReply')" :title="$t('chat.cancelReply')">
        <span class="material-symbols-outlined">close</span>
      </button>
    </div>

    <!-- The phone capsule stays one row; the existing actions live in its + menu. -->
    <div class="composer">
      <el-popover v-if="isMobile" v-model:visible="mobileToolsVisible" placement="top-start" trigger="click" :width="224" :show-arrow="false" popper-class="compact-compose-popover">
        <template #reference>
          <el-button ref="mobileMoreRef" text circle class="phone-compose-more" :title="$t('chat.composerActions')" :aria-label="$t('chat.composerActions')">
            <span class="material-symbols-outlined">add</span>
          </el-button>
        </template>
        <div class="compact-compose-menu">
          <el-button text :aria-label="$t('chat.attachFile')" @click="chooseMobileAction('file')"><span class="material-symbols-outlined">attach_file</span><span>{{ $t('chat.attachFile') }}</span></el-button>
          <el-button text :aria-label="$t('chat.emoji')" @click="chooseMobileAction('emoji')"><span class="material-symbols-outlined">sentiment_satisfied</span><span>{{ $t('chat.emoji') }}</span></el-button>
          <el-button text :aria-label="$t('chat.image')" @click="chooseMobileAction('image')"><span class="material-symbols-outlined">image</span><span>{{ $t('chat.image') }}</span></el-button>
          <el-button text :aria-label="$t('chat.voiceMessage')" @click="chooseMobileAction('voice')"><span class="material-symbols-outlined">mic</span><span>{{ $t('chat.voiceMessage') }}</span></el-button>
        </div>
      </el-popover>
      <button v-else class="tool-btn tool-add" type="button" @click="triggerUpload" :title="$t('chat.attachFile')" :aria-label="$t('chat.attachFile')">
        <span class="material-symbols-outlined">add</span>
      </button>

      <div class="input-field">
        <el-input
          ref="editorRef"
          v-model="content"
          type="textarea"
          :autosize="{ minRows: 1, maxRows: isMobile ? 4 : 5 }"
          :placeholder="$t(isMobile ? 'chat.mobileComposerPlaceholder' : 'chat.composerPlaceholder')"
          resize="none"
          class="custom-textarea"
          @keydown.enter="handleEnter"
        />
      </div>

      <div class="composer-tools">
        <el-popover
          placement="top-end"
          :trigger="isMobile ? [] : 'click'"
          :visible="isMobile ? mobileEmojiVisible : undefined"
          :virtual-triggering="isMobile"
          :virtual-ref="isMobile ? mobileMoreRef?.$el : undefined"
          :width="isMobile ? 288 : 320"
          :show-arrow="false"
          :popper-class="isMobile ? 'emoji-popper compact-emoji-popper' : 'emoji-popper'"
          @update:visible="value => { if (isMobile) mobileEmojiVisible = value }"
        >
          <template #reference>
            <button class="tool-btn" type="button" :title="$t('chat.emoji')" :aria-label="$t('chat.emoji')">
              <span class="material-symbols-outlined">sentiment_satisfied</span>
            </button>
          </template>
          <div ref="emojiPanelRef" :class="{ 'compact-emoji-panel': isMobile }" :tabindex="isMobile ? -1 : undefined" @keydown.esc.stop="mobileEmojiVisible = false">
            <div v-if="isMobile" class="compact-emoji-heading">
              <span>{{ $t('chat.emoji') }}</span>
              <el-button text circle :aria-label="$t('common.close')" @click="mobileEmojiVisible = false"><span class="material-symbols-outlined">close</span></el-button>
            </div>
            <EmojiPicker :key="pickerTheme" :native="true" :theme="pickerTheme" :disable-skin-tones="true" @select="onEmoji" />
          </div>
        </el-popover>
        <button class="tool-btn" type="button" @click="triggerUpload" :title="$t('chat.image')" :aria-label="$t('chat.image')">
          <span class="material-symbols-outlined">image</span>
        </button>
        <button class="tool-btn" type="button" :title="$t('chat.voiceMessage')" :aria-label="$t('chat.voiceMessage')" @click="showComingSoon">
          <span class="material-symbols-outlined">mic</span>
        </button>
      </div>

      <button
        class="send-btn"
        type="button"
        @click="sendMessage"
        :title="$t('chat.sendMessage')"
        :aria-label="$t('chat.sendMessage')"
      >
        <span class="material-symbols-outlined">arrow_upward</span>
      </button>
    </div>

    <FileUpload
      ref="fileUploadRef"
      @complete="handleUploadComplete"
      @error="handleUploadError"
    />
  </div>
</template>

<script setup>
import { ref, computed, inject, watch, nextTick, onMounted, onBeforeUnmount } from 'vue'
import { ElMessage } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { useSettingsStore } from '@/stores/settings'
import { useChatStore } from '@/stores/chat'
import { useUserStore } from '@/stores/user'
import { sameAccountSession } from '@/router/navigation'
import FileUpload from '@/components/common/FileUpload.vue'
import EmojiPicker from 'vue3-emoji-picker'
import 'vue3-emoji-picker/css'

const { t } = useI18n()
const showComingSoon = () => ElMessage.info(t('common.comingSoon'))

const emit = defineEmits(['send', 'cancelReply'])
const props = defineProps({
  chatId: { type: [Number, String], default: null },
  replyTo: {
    type: Object,
    default: null
  }
})
const content = ref('')
const chatStore = useChatStore(), userStore = useUserStore(), navigationGeneration = inject('navigationGeneration', ref(0)), displayTarget = inject('displayTarget', null)
let alive = true, restoringDraft = false, draftAccount = userStore.captureSession()
const draftContext = () => {
  const account = userStore.captureSession(), generation = navigationGeneration.value, id = props.chatId
  return () => alive && generation === navigationGeneration.value && id === props.chatId &&
    (displayTarget == null || displayTarget.value?.kind === 'chat' && String(displayTarget.value.id) === String(id) &&
      displayTarget.value.generation === generation && sameAccountSession(displayTarget.value.account, userStore.captureSession())) && sameAccountSession(account, userStore.captureSession())
}
watch(() => [props.chatId, userStore.currentUser?.id, userStore.currentUser, userStore.token], () => {
  draftAccount = userStore.captureSession(); restoringDraft = true
  try { if (props.chatId != null) content.value = chatStore.getInputDraft(props.chatId) } finally { restoringDraft = false }
}, { immediate: true, flush: 'sync' })
watch(content, value => { if (alive && !restoringDraft) chatStore.saveInputDraft(props.chatId, value, draftAccount) }, { flush: 'sync' })
const fileUploadRef = ref(null)
const editorRef = ref(null)
const mobileMoreRef = ref(null)
const emojiPanelRef = ref(null)
const mobileToolsVisible = ref(false)
const mobileEmojiVisible = ref(false)
const readPhoneViewport = () => typeof window !== 'undefined' && (window.innerWidth <= 768 || Boolean(window.matchMedia?.('(max-width: 1024px) and (max-height: 480px) and (pointer: coarse)')?.matches))
const fallbackMobile = ref(readPhoneViewport())
const isMobile = inject('isMobile', fallbackMobile)
const paneVisible = inject('mobileMiddleVisible', ref(true))
const updatePhoneFallback = () => { fallbackMobile.value = readPhoneViewport() }
onMounted(() => { if (typeof window !== 'undefined') window.addEventListener?.('resize', updatePhoneFallback) })
onBeforeUnmount(() => { chatStore.saveInputDraft(props.chatId, content.value, draftAccount); alive = false; if (typeof window !== 'undefined') window.removeEventListener?.('resize', updatePhoneFallback) })
const closeMobilePopovers = () => { mobileToolsVisible.value = false; mobileEmojiVisible.value = false }
watch([isMobile, paneVisible, navigationGeneration], closeMobilePopovers, { flush: 'sync' })
watch(mobileEmojiVisible, async shown => {
  const current = draftContext()
  await nextTick()
  if (!current()) return
  if (shown) emojiPanelRef.value?.focus()
  else if (isMobile.value && paneVisible.value) mobileMoreRef.value?.$el?.focus()
})
const chooseMobileAction = action => {
  mobileToolsVisible.value = false
  if (action === 'emoji') mobileEmojiVisible.value = true
  else if (action === 'file' || action === 'image') triggerUpload()
  else if (action === 'voice') showComingSoon()
}

const settings = useSettingsStore()
const pickerTheme = computed(() => settings.resolvedTheme)
const onEmoji = (e) => {
  if (!draftContext()()) return
  content.value += e.i
  if (isMobile.value) { const current = draftContext(); mobileEmojiVisible.value = false; nextTick(() => { if (current()) editorRef.value?.focus() }) }
}

const handleEnter = (e) => {
  // Phone Return inserts a line; desktop Enter sends. Never send during IME composition.
  if (e.isComposing || e.keyCode === 229 || e.shiftKey || isMobile.value) return
  e.preventDefault()
  sendMessage()
}

const sendMessage = () => {
  if (!alive || !draftContext()() || !content.value.trim()) return
  emit('send', content.value)
  content.value = ''
}

const prefill = (text) => {
  const current = draftContext()
  if (!current()) return false
  content.value = typeof text === 'string' ? text : ''
  nextTick(() => { if (current()) editorRef.value?.focus() })
  return true
}

defineExpose({ prefill })

const triggerUpload = () => {
  fileUploadRef.value?.trigger()
}

const handleUploadComplete = (fileData) => {
  if (!draftContext()()) return
  // Determine message type based on mime type
  let type = 'FILE'
  if (fileData.type?.startsWith('image/')) {
    type = 'IMAGE'
  } else if (fileData.type?.startsWith('video/')) {
    type = 'VIDEO'
  } else if (fileData.type?.startsWith('audio/')) {
    type = 'AUDIO'
  }

  // Emit with file data for the message
  emit('send', {
    content: fileData.name,  // Use filename as content
    type: type,
    fileUrl: fileData.downloadUrl,
    fileId: fileData.fileId,
    fileName: fileData.name,
    fileSize: fileData.size,
    mimeType: fileData.mimeType || fileData.type,
    previewUrl: fileData.previewUrl
  })
}

const handleUploadError = (error) => {
  console.error('Upload error:', error)
}
</script>

<style scoped>
.input-container {
  width: 100%;
}

/* ── Reply banner ───────────────────────────────────────── */
.replying-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 10px;
  margin-bottom: 8px;
  background: var(--nx-surface-raised);
  border-radius: 10px;
}

.replying-body {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
  flex: 1;
}

.replying-label {
  font-size: 11px;
  font-weight: 600;
  color: var(--nx-text-strong);
}

.replying-text {
  font-size: 11px;
  color: var(--nx-text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.replying-close {
  flex-shrink: 0;
  width: 22px;
  height: 22px;
  display: flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 8px;
  background: transparent;
  color: var(--nx-text-subtle);
  cursor: pointer;
  transition: background-color 0.15s ease, color 0.15s ease, box-shadow 0.15s ease;
}

.replying-close .material-symbols-outlined {
  font-size: 15px;
}

.replying-close:hover {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

.replying-close:focus-visible {
  outline: none;
  background: var(--nx-tint-2);
  box-shadow: 0 0 10px 2px var(--nx-focus-glow);
}

/* ── Composer ───────────────────────────────────────────── */
.composer {
  display: flex;
  align-items: flex-end;
  gap: 8px;
  padding: 6px 8px;
  background: var(--nx-surface-raised);
  border: none;
  border-radius: 16px;
  box-shadow: none;
  transition: background-color var(--field-ease), box-shadow var(--field-ease);
}

.composer:hover {
  background: var(--nx-surface-hover);
  box-shadow: none;
}

.composer:focus-within {
  background: var(--field-bg);
  box-shadow: 0 0 12px 2px var(--nx-focus-glow);
}

.composer-tools {
  display: flex;
  align-items: center;
  flex-shrink: 0;
}

.tool-btn,
.send-btn {
  flex-shrink: 0;
  width: 32px;
  height: 32px;
  display: flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 50%;
  cursor: pointer;
  transition: background-color var(--field-ease), color var(--field-ease), box-shadow var(--field-ease), transform 0.1s ease;
}

.tool-btn {
  background: transparent;
  color: var(--field-icon);
}

.tool-btn .material-symbols-outlined,
.send-btn .material-symbols-outlined {
  font-size: 18px;
}

.tool-btn:hover {
  background: var(--field-btn-bg);
  color: var(--nx-text-strong);
}

.tool-add {
  background: var(--field-btn-bg);
  color: var(--field-btn-ink);
}

.tool-add:hover {
  background: var(--field-btn-bg-hover);
}

.tool-btn:active,
.send-btn:active {
  transform: scale(0.94);
}

.tool-btn:focus-visible,
.send-btn:focus-visible {
  outline: none;
  box-shadow: 0 0 10px 2px var(--nx-focus-glow);
}

.tool-btn:disabled,
.send-btn:disabled {
  opacity: 0.42;
  cursor: not-allowed;
}

.input-field {
  flex: 1;
  min-width: 0;
}

/* The composer card owns the tonal surface, so the textarea inside it is bare. */
.custom-textarea :deep(.el-textarea__inner) {
  min-height: 32px !important;
  max-height: 132px;
  padding: 6px 2px;
  border: none;
  border-radius: 0;
  box-shadow: none;
  background: transparent;
  color: var(--field-text);
  font-family: inherit;
  font-size: 13.5px;
  line-height: 20px;
  resize: none;
}

.custom-textarea :deep(.el-textarea__inner):hover,
.custom-textarea :deep(.el-textarea__inner):focus {
  outline: none;
  box-shadow: none;
}

.custom-textarea :deep(.el-textarea__inner)::placeholder {
  color: var(--field-placeholder);
}

.send-btn {
  background: var(--nx-primary);
  color: var(--nx-on-primary);
}

.send-btn:hover {
  background: var(--nx-primary-hover);
  color: var(--nx-on-primary);
}

@media (max-width: 768px), (pointer: coarse) {
  .composer {
    border-radius: 16px;
  }

  .tool-btn,
  .send-btn {
    width: 44px;
    height: 44px;
  }

  .custom-textarea :deep(.el-textarea__inner) {
    min-height: 44px !important;
    padding: 10px 2px;
    font-size: 16px;
    line-height: 24px;
  }
}

/* Compact phone row: 44px + action, usable editor, 44px send; no hidden functionality. */
@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
  .input-container { padding-inline: 8px; }
  .composer {
    display: grid;
    grid-template-columns: 44px minmax(0, 1fr) 44px;
    align-items: end;
    gap: 4px;
    padding: 6px;
    min-height: 56px;
    border-radius: 16px;
  }
  .input-field { grid-column: 2; grid-row: 1; align-self: center; }
  .phone-compose-more { grid-column: 1; grid-row: 1; }
  .phone-compose-more.el-button.is-text { width: 44px; height: 44px; margin: 0; padding: 0; border: 0; background: transparent; color: var(--field-icon); }
  .phone-compose-more .material-symbols-outlined { font-size: 22px; }
  .composer-tools { display: none; }
  .send-btn { grid-column: 3; grid-row: 1; width: 44px; height: 44px; }
  .custom-textarea :deep(.el-textarea__inner) { min-height: 28px !important; max-height: 96px; padding: 4px 2px; font-size: 16px; line-height: 22px; }
}
.compact-compose-menu { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 4px; }
.compact-compose-menu :deep(.el-button) { width: 100%; min-width: 0; min-height: 44px; margin: 0; padding: 6px; border-radius: 12px; font-size: 12px; }
.compact-compose-menu :deep(.el-button > span) { display: flex; align-items: center; gap: 6px; white-space: normal; text-align: left; }
.compact-compose-menu .material-symbols-outlined { flex: none; font-size: 18px; }
.compact-emoji-heading { display: flex; align-items: center; justify-content: space-between; padding: 4px 8px; font-size: 13px; }
.compact-emoji-heading :deep(.el-button) { min-width: 44px; min-height: 44px; margin: 0; }

@media (prefers-reduced-motion: reduce) {
  .composer,
  .tool-btn,
  .send-btn {
    transition: none;
  }
}
</style>

<style>
.compact-compose-popover { max-width: calc(100vw - 32px); }
.compact-emoji-popper { max-width: calc(100vw - 24px); }
.compact-emoji-popper .v3-emoji-picker { width: 100% !important; max-width: 100%; }
</style>
