<template>
  <section class="home-welcome" :class="{ 'motion-paused': motionPaused }" aria-labelledby="home-welcome-title">
    <div class="welcome-content">
      <div class="welcome-avatar">
        <img :src="welcomeAvatar" :alt="t('avatar')" width="80" height="80" decoding="async" />
      </div>
      <h1 id="home-welcome-title">{{ displayName ? t('greeting', { name: displayName }) : t('greetingWithoutName') }}</h1>
      <p class="welcome-description">{{ t('description') }}</p>

      <form class="welcome-composer" :aria-busy="busy" @submit.prevent="submit">
        <div v-if="files.length" class="welcome-attachments" role="list" :aria-label="t('attachments')">
          <span v-for="(file, index) in files" :key="attachmentKey(file, index)" class="attachment-chip" role="listitem">
            <span class="material-symbols-outlined attachment-icon" aria-hidden="true">draft</span>
            <span class="attachment-name" :title="attachmentName(file)">{{ attachmentName(file) }}</span>
            <button
              type="button"
              class="attachment-remove"
              :disabled="busy"
              :aria-label="t('removeAttachment', { name: attachmentName(file) })"
              :title="t('removeAttachment', { name: attachmentName(file) })"
              @click="removeAttachment(file, index)"
            >
              <span class="material-symbols-outlined" aria-hidden="true">close</span>
            </button>
          </span>
        </div>

        <label class="welcome-sr-only" for="home-welcome-prompt">{{ t('prompt') }}</label>
        <ElInput
          id="home-welcome-prompt"
          ref="input"
          type="textarea"
          :model-value="modelValue"
          :autosize="{ minRows: 1, maxRows: 5 }"
          :maxlength="4000"
          :placeholder="t('placeholder')"
          :readonly="busy"
          :aria-describedby="displayedError ? 'home-welcome-help home-welcome-error' : 'home-welcome-help'"
          resize="none"
          @update:model-value="onInputUpdate"
          @keydown="keyDown"
          @compositionstart="composing = true"
          @compositionend="composing = false"
        />

        <div class="composer-actions">
          <div class="composer-tools">
            <input ref="fileInput" type="file" multiple hidden @change="onFilesChange" />
            <button
              type="button"
              class="tool-icon-btn"
              :class="{ 'is-active': files.length > 0 }"
              :disabled="busy"
              :aria-label="t('attach')"
              :title="files.length ? `${t('attach')} (${files.length}/4)` : t('attach')"
              @click="openFilePicker"
            >
              <span class="material-symbols-outlined" aria-hidden="true">attach_file</span>
            </button>

            <div ref="moreMenuHost" class="more-menu-host">
              <button
                ref="moreButton"
                type="button"
                class="tool-icon-btn"
                :class="{ 'is-open': moreOpen, 'is-active': hasActiveOptions }"
                :disabled="busy"
                :aria-label="t('moreActions')"
                :title="t('moreActions')"
                :aria-expanded="moreOpen"
                aria-haspopup="menu"
                @click="toggleMoreMenu"
              >
                <span class="material-symbols-outlined" aria-hidden="true">more_horiz</span>
              </button>
              <div
                v-if="moreOpen"
                ref="moreMenu"
                class="more-menu"
                role="menu"
                :aria-label="t('moreActions')"
                @keydown="onMoreMenuKeydown"
              >
                <button
                  type="button"
                  class="more-menu-item"
                  role="menuitemcheckbox"
                  :aria-checked="webSearchEnabled"
                  @click="toggleOption('webSearchEnabled')"
                >
                  <span class="material-symbols-outlined" aria-hidden="true">language</span>
                  <span>{{ t('webSearch') }}</span>
                  <span class="more-toggle-state" :class="{ 'is-on': webSearchEnabled }">{{ t(webSearchEnabled ? 'on' : 'off') }}</span>
                </button>
                <button
                  type="button"
                  class="more-menu-item"
                  role="menuitemcheckbox"
                  :aria-checked="collaborationEnabled"
                  @click="toggleOption('collaborationEnabled')"
                >
                  <span class="material-symbols-outlined" aria-hidden="true">hub</span>
                  <span>{{ t('collaboration') }}</span>
                  <span class="more-toggle-state" :class="{ 'is-on': collaborationEnabled }">{{ t(collaborationEnabled ? 'on' : 'off') }}</span>
                </button>
                <button type="button" class="more-menu-item" role="menuitem" @click="triggerMenuAction('open-ai')">
                  <span class="material-symbols-outlined" aria-hidden="true">auto_awesome</span>
                  <span>{{ t('openAi') }}</span>
                </button>
                <button type="button" class="more-menu-item" role="menuitem" @click="triggerMenuAction('manage-providers')">
                  <span class="material-symbols-outlined" aria-hidden="true">tune</span>
                  <span>{{ t('manageProviders') }}</span>
                </button>
              </div>
            </div>

            <ModelChannelSwitcher
              class="home-model-switcher"
              :channels="channels"
              :active-id="activeProviderId"
              :label="resolvedModelLabel"
              :configuration="modelConfiguration"
              :effort-label="effortLabel"
              :effort-short="effortShort"
              variant="dock"
              workbench
              placement="top-start"
              :disabled="busy"
              @select="emit('select-provider', $event)"
              @manage="emit('manage-providers')"
            />
          </div>

          <div class="composer-submit-group">
            <span id="home-welcome-help" class="composer-help">{{ t(isMobile ? 'mobileHelp' : 'keyboardHelp') }}</span>
            <ElButton class="welcome-send" circle native-type="submit" :disabled="!canSubmit" :aria-label="t(busy ? 'opening' : 'send')" :title="t(busy ? 'opening' : 'send')">
              <span class="material-symbols-outlined" aria-hidden="true">{{ busy ? 'hourglass_empty' : 'arrow_upward' }}</span>
            </ElButton>
          </div>
        </div>
      </form>
      <p v-if="displayedError" id="home-welcome-error" class="welcome-error" role="alert">{{ displayedError }}</p>

      <div class="welcome-suggestions" :aria-label="t('suggestions')">
        <div v-for="(row, index) in suggestionRows" :key="index" class="suggestion-row" :class="`suggestion-row-${index + 1}`">
          <div class="suggestion-track">
            <div class="suggestion-group">
              <ElButton v-for="suggestion in row" :key="suggestion" class="suggestion-pill" native-type="button" :disabled="busy" @click="prefill(suggestion)">{{ suggestion }}</ElButton>
            </div>
            <!-- Only the first group participates in keyboard / screen-reader navigation. -->
            <div class="suggestion-group suggestion-copy" aria-hidden="true">
              <ElButton v-for="suggestion in row" :key="suggestion" class="suggestion-pill" native-type="button" tabindex="-1" :disabled="busy" @click="prefill(suggestion)">{{ suggestion }}</ElButton>
            </div>
          </div>
        </div>
      </div>
    </div>
  </section>
</template>

<script setup>
import { computed, inject, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { ElButton, ElInput } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import ModelChannelSwitcher from '@/components/agent/ModelChannelSwitcher.vue'
import welcomeAvatar from '@/assets/home-welcome-avatar.jpg'

const MAX_ATTACHMENTS = 4
const MAX_ATTACHMENT_BYTES = 5 * 1024 * 1024

const props = defineProps({
  modelValue: { type: String, default: '' },
  busy: Boolean,
  error: { type: String, default: '' },
  files: { type: Array, default: () => [] },
  channels: { type: Array, default: () => [] },
  activeProviderId: { type: [Number, String], default: null },
  modelLabel: { type: String, default: '' },
  modelConfiguration: { type: Object, default: null },
  effortLabel: { type: String, default: '' },
  effortShort: { type: String, default: '' },
  options: {
    type: Object,
    default: () => ({ webSearchEnabled: false, collaborationEnabled: false })
  }
})
const emit = defineEmits([
  'update:modelValue',
  'submit',
  'open-ai',
  'add-attachment',
  'remove-attachment',
  'select-provider',
  'manage-providers',
  'update-options'
])
const user = useUserStore()
const isMobile = inject('isMobile', ref(false))
const mobileMiddleVisible = inject('mobileMiddleVisible', ref(true))
const input = ref(null), fileInput = ref(null), moreMenuHost = ref(null), moreButton = ref(null), moreMenu = ref(null)
const composing = ref(false), moreOpen = ref(false), localError = ref('')
const pageHidden = ref(typeof document !== 'undefined' && document.hidden)
const motionPaused = computed(() => pageHidden.value || (isMobile.value && !mobileMiddleVisible.value))
const displayName = computed(() => user.currentUser?.nickname?.trim() || user.currentUser?.username?.trim() || '')
const webSearchEnabled = computed(() => Boolean(props.options?.webSearchEnabled))
const collaborationEnabled = computed(() => Boolean(props.options?.collaborationEnabled))
const hasActiveOptions = computed(() => webSearchEnabled.value || collaborationEnabled.value)
const displayedError = computed(() => props.error || localError.value)
const canSubmit = computed(() => !!props.modelValue.trim() && props.modelValue.trim().length <= 4000 && !props.busy && !composing.value && user.isLoggedIn && (!props.modelConfiguration || props.modelConfiguration.state === 'configured'))
const { t, locale } = useI18n({ useScope: 'local', messages: {
  zh: {
    avatar: 'Nexus AI 助手 · 黑白线稿人物插画',
    greeting: '你好，{name}，今天想聊点什么？', greetingWithoutName: '你好，今天想聊点什么？',
    description: '一个想法、半句话、一段粘贴——剩下交给 Nexus。',
    prompt: '想与 AI 助手聊的话题', placeholder: '输入话题，让 Nexus 帮你整理思路…',
    send: '新建 AI 会话并发送', opening: '正在打开 AI 会话',
    keyboardHelp: 'Enter 发送 · Shift+Enter 换行', mobileHelp: '点击箭头发送', suggestions: '话题建议，点击填入草稿',
    attach: '添加附件', attachments: '已选附件', removeAttachment: '移除附件 {name}',
    maxFiles: '单轮最多附加 4 个文件', fileSize: '单个文件不能超过 5MB',
    noModel: '未配置模型', modelLoading: '正在读取模型配置', modelLoadFailed: '模型配置读取失败', moreActions: '更多选项',
    webSearch: '联网搜索', collaboration: '多智能体协作',
    openAi: '进入 AI 工作台', manageProviders: '管理模型渠道',
    on: '开', off: '关'
  },
  en: {
    avatar: 'Nexus AI assistant · monochrome line-art portrait',
    greeting: 'Hi, {name}. What’s on your mind?', greetingWithoutName: 'Hi. What’s on your mind?',
    description: 'An idea, half a sentence, something pasted in — take it from there with Nexus.',
    prompt: 'A topic for the AI assistant', placeholder: 'Ask a question or share an idea…',
    send: 'Create an AI conversation and send', opening: 'Opening the AI conversation',
    keyboardHelp: 'Enter to send · Shift+Enter for a new line', mobileHelp: 'Tap the arrow to send', suggestions: 'Topic suggestions; select one to fill the draft',
    attach: 'Attach files', attachments: 'Selected attachments', removeAttachment: 'Remove attachment {name}',
    maxFiles: 'Up to 4 files per turn', fileSize: 'Each file must be 5 MB or smaller',
    noModel: 'No model', modelLoading: 'Loading model configuration', modelLoadFailed: 'Model configuration could not be loaded', moreActions: 'More options',
    webSearch: 'Web search', collaboration: 'Multi-agent collaboration',
    openAi: 'Open AI workspace', manageProviders: 'Manage model channels',
    on: 'On', off: 'Off'
  }
} })
const activeChannel = computed(() => props.channels.find(c => props.activeProviderId != null && String(c.id) === String(props.activeProviderId)) || null)
const resolvedModelLabel = computed(() => {
  const label = props.modelLabel.trim() || activeChannel.value?.defaultModel || activeChannel.value?.displayName || activeChannel.value?.provider
  if (label) return label
  if (props.modelConfiguration?.state === 'loading') return t('modelLoading')
  if (props.modelConfiguration?.state === 'failed') return t('modelLoadFailed')
  return t('noModel')
})
const suggestionRows = computed(() => locale.value.startsWith('zh') ? [
  ['生成周报', '头脑风暴', '完善工作台多智能体与缓存优化方案', '梳理今日待办'],
  ['排查接口延迟，整理诊断思路', '整理需求为 PRD', '总结产品周会纪要', '代码审查'],
  ['软件评审清单', '翻译润色', '探索角色灵感', '写个脚本']
] : [
  ['Draft a weekly report', 'Brainstorm ideas', 'Plan collaboration and cache improvements', 'Organize today’s tasks'],
  ['Investigate API latency', 'Outline a PRD', 'Summarize meeting notes', 'Review code'],
  ['Software review checklist', 'Polish a translation', 'Explore character ideas', 'Write a script']
])

function attachmentName(file) {
  return file?.name || file?.fileName || ''
}
function attachmentKey(file, index) {
  return file?.id ?? `${attachmentName(file)}-${file?.size ?? 0}-${file?.lastModified ?? index}`
}
function onInputUpdate(value) {
  if (localError.value) localError.value = ''
  emit('update:modelValue', value)
}
function openFilePicker() {
  if (props.busy) return
  fileInput.value?.click()
}
function onFilesChange(event) {
  const picked = [...(event.target.files || [])]
  event.target.value = ''
  if (!picked.length) return
  localError.value = ''
  if (props.files.length + picked.length > MAX_ATTACHMENTS) {
    localError.value = t('maxFiles')
    return
  }
  if (picked.some(file => file.size > MAX_ATTACHMENT_BYTES)) {
    localError.value = t('fileSize')
    return
  }
  emit('add-attachment', picked)
}
function removeAttachment(file, index) {
  if (props.busy) return
  localError.value = ''
  emit('remove-attachment', file, index)
}
async function toggleMoreMenu() {
  if (props.busy) return
  moreOpen.value = !moreOpen.value
  if (!moreOpen.value) return
  await nextTick()
  moreMenu.value?.querySelector('.more-menu-item')?.focus()
}
function toggleOption(key) {
  emit('update-options', {
    webSearchEnabled: webSearchEnabled.value,
    collaborationEnabled: collaborationEnabled.value,
    [key]: !props.options?.[key]
  })
}
function triggerMenuAction(action) {
  moreOpen.value = false
  emit(action)
}
function onMoreMenuKeydown(event) {
  if (event.key === 'Escape') {
    event.stopPropagation()
    event.preventDefault()
    moreOpen.value = false
    moreButton.value?.focus()
    return
  }
  if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return
  const items = [...(moreMenu.value?.querySelectorAll('.more-menu-item') || [])]
  if (!items.length) return
  event.preventDefault()
  const current = items.indexOf(document.activeElement)
  const step = event.key === 'ArrowDown' ? 1 : -1
  items[(current + step + items.length) % items.length].focus()
}
function handleDocumentPointerDown(event) {
  if (!moreOpen.value || moreMenuHost.value?.contains(event.target)) return
  moreOpen.value = false
}
async function prefill(value) {
  if (props.busy) return
  localError.value = ''
  emit('update:modelValue', value)
  await nextTick()
  input.value?.focus()
}
function submit() {
  if (!canSubmit.value || motionPaused.value) return
  localError.value = ''
  moreOpen.value = false
  emit('submit', props.modelValue.trim(), {
    files: [...props.files],
    options: {
      webSearchEnabled: webSearchEnabled.value,
      collaborationEnabled: collaborationEnabled.value
    }
  })
}
function keyDown(event) {
  if (event.key !== 'Enter' || event.shiftKey || event.altKey || event.ctrlKey || event.metaKey || event.isComposing || composing.value || event.keyCode === 229 || isMobile.value) return
  event.preventDefault()
  if (!event.repeat) submit()
}
function updateVisibility() { pageHidden.value = document.hidden }
watch(() => props.busy, busy => { if (busy) moreOpen.value = false })
onMounted(() => {
  updateVisibility()
  document.addEventListener('visibilitychange', updateVisibility)
  document.addEventListener('pointerdown', handleDocumentPointerDown)
})
onUnmounted(() => {
  document.removeEventListener('visibilitychange', updateVisibility)
  document.removeEventListener('pointerdown', handleDocumentPointerDown)
})
</script>

<style scoped>
.home-welcome {
  --home-canvas: var(--nx-bg-chat);
  --home-surface: var(--nx-surface-card);
  --home-surface-focus: var(--nx-surface-hover);
  --home-pill: var(--nx-surface-raised);
  --home-pill-hover: var(--nx-surface-hover);
  --home-inner-pill: var(--nx-surface-soft);
  --home-inner-pill-hover: var(--nx-surface-hover);
  --home-ink: var(--nx-text-primary);
  --home-muted: var(--nx-text-secondary);
  --home-accent: var(--nx-primary);
  --home-accent-hover: var(--nx-primary-hover);
  --home-on-accent: var(--nx-on-primary);
  --home-disabled-bg: var(--nx-primary-disabled-bg);
  --home-disabled-fg: var(--nx-primary-disabled-fg);
  --home-shadow: var(--nx-shadow-md);
  --home-shadow-focus: var(--nx-floating-shadow);
  --home-focus-tint: var(--nx-focus-glow);
  --home-error: var(--nx-danger);
  box-sizing: border-box;
  display: flex;
  flex: 1;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
  width: 100%;
  overflow-x: hidden;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 40px 24px max(40px, env(safe-area-inset-bottom, 0px));
  background: var(--home-canvas);
  color: var(--home-ink);
}
:global([data-theme="light"]) .home-welcome {
  --home-surface: var(--nx-surface-deep, #f4f4f6);
  --home-surface-focus: var(--nx-surface-hover, #eceef2);
}
.welcome-content { width: 100%; max-width: 672px; min-width: 0; margin: auto; flex-shrink: 0; text-align: center; }
.welcome-avatar { width: 80px; height: 80px; margin: 0 auto 20px; animation: welcome-breathe 3.6s ease-in-out infinite; }
.welcome-avatar img { display: block; width: 100%; height: 100%; object-fit: cover; object-position: center top; border-radius: 50%; border: 0; box-shadow: none; }
h1 { margin: 0; font-size: 24px; font-weight: 600; line-height: 32px; letter-spacing: -.025em; overflow-wrap: anywhere; }
.welcome-description { max-width: 448px; margin: 8px auto 28px; color: var(--home-muted); font-size: 12px; line-height: 16px; }
.welcome-composer { min-width: 0; padding: 12px 16px; border: 0; outline: 0; border-radius: 16px; background: var(--home-surface); box-shadow: none; text-align: left; transition: background-color 150ms ease; }
.welcome-composer:hover, .welcome-composer:focus-within { background: var(--home-surface-focus); }
.welcome-attachments { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 8px; }
.attachment-chip { display: inline-flex; align-items: center; gap: 6px; max-width: 100%; height: 26px; padding: 0 6px 0 10px; border: 0; border-radius: 999px; background: var(--home-inner-pill); color: var(--home-ink); font-size: 12px; line-height: 1; }
.attachment-icon { font-size: 15px; color: var(--home-muted); flex-shrink: 0; }
.attachment-name { max-width: 180px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.attachment-remove { display: inline-flex; align-items: center; justify-content: center; width: 18px; height: 18px; padding: 0; border: 0; border-radius: 50%; background: transparent; color: var(--home-muted); cursor: pointer; transition: background-color 150ms ease, color 150ms ease, box-shadow 150ms ease; }
.attachment-remove .material-symbols-outlined { font-size: 14px; }
.attachment-remove:hover:not(:disabled) { background: var(--home-inner-pill-hover); color: var(--home-ink); }
.attachment-remove:disabled { opacity: 0.5; cursor: not-allowed; }
.welcome-composer :deep(.el-textarea__inner) { padding: 0; min-height: 22.75px; border: 0; border-radius: 0; background: transparent; color: var(--home-ink); box-shadow: none; outline: none; font: inherit; font-size: 14px; line-height: 22.75px; caret-color: var(--home-ink); }
.welcome-composer :deep(.el-textarea__inner:hover), .welcome-composer :deep(.el-textarea__inner:focus), .welcome-composer :deep(.el-textarea__inner:focus-visible) { box-shadow: none; outline: none; }
.welcome-composer :deep(.el-textarea__inner::placeholder) { color: var(--home-muted); }
.composer-actions { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-top: 8px; min-width: 0; }
.composer-tools { display: flex; align-items: center; gap: 6px; min-width: 0; }
.composer-submit-group { display: flex; align-items: center; gap: 10px; margin-left: auto; flex-shrink: 0; }
.tool-icon-btn { display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; width: 28px; height: 28px; padding: 0; margin: 0; border: 0; border-radius: 50%; background: transparent; color: var(--home-muted); cursor: pointer; transition: background-color 150ms ease, color 150ms ease, box-shadow 150ms ease; }
.tool-icon-btn .material-symbols-outlined { font-size: 16px; }
.tool-icon-btn:hover:not(:disabled), .tool-icon-btn.is-open { background: var(--home-inner-pill-hover); color: var(--home-ink); }
.tool-icon-btn.is-active { background: var(--home-inner-pill); color: var(--home-ink); }
.tool-icon-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.more-menu-host { position: relative; display: inline-flex; }
.more-menu { position: absolute; bottom: calc(100% + 8px); left: 0; z-index: 20; min-width: 216px; padding: 6px; border: 0; border-radius: 12px; background: var(--home-surface); box-shadow: var(--home-shadow-focus); display: flex; flex-direction: column; gap: 2px; }
.more-menu-item { display: flex; align-items: center; gap: 8px; width: 100%; height: 34px; padding: 0 10px; border: 0; border-radius: 8px; background: transparent; color: var(--home-ink); font: inherit; font-size: 12px; font-weight: 500; text-align: left; cursor: pointer; transition: background-color 150ms ease, box-shadow 150ms ease; }
.more-menu-item .material-symbols-outlined { font-size: 16px; color: var(--home-muted); flex-shrink: 0; }
.more-menu-item:hover:not(:disabled) { background: var(--home-inner-pill-hover); }
.more-toggle-state { margin-left: auto; padding: 2px 8px; border-radius: 999px; background: var(--home-inner-pill); color: var(--home-muted); font-size: 11px; font-weight: 500; line-height: 1.4; }
.more-toggle-state.is-on { background: var(--home-accent); color: var(--home-on-accent); }
.home-model-switcher { display: inline-flex; min-width: 0; }
.home-model-switcher :deep(.mcs-trigger) { height: 28px; padding: 0 10px; border: 0; border-radius: 999px; background: var(--home-inner-pill); color: var(--home-ink); font-family: inherit; font-size: 12px; font-weight: 500; line-height: 1; gap: 6px; box-shadow: none; transition: background-color 150ms ease, color 150ms ease, box-shadow 150ms ease; }
.home-model-switcher :deep(.mcs-trigger:hover:not(:disabled)), .home-model-switcher :deep(.mcs-trigger.is-open) { border: 0; background: var(--home-inner-pill-hover); color: var(--home-ink); }
.home-model-switcher :deep(.mcs-trigger:focus-visible) { outline: none; background: var(--home-inner-pill-hover); color: var(--home-ink); box-shadow: 0 0 12px 2px var(--home-focus-tint); }
.home-model-switcher :deep(.mcs-star), .home-model-switcher :deep(.mcs-caret) { width: 14px; height: 14px; flex-shrink: 0; }
.home-model-switcher :deep(.mcs-star) { color: var(--home-accent); }
.home-model-switcher :deep(.mcs-caret), .home-model-switcher :deep(.mcs-effort) { color: var(--home-muted); }
.home-model-switcher :deep(.mcs-effort) { font-size: 11px; font-weight: 500; }
.home-model-switcher :deep(.mcs-trigger-text) { max-width: 160px; }
.composer-help { font-size: 11px; line-height: 16px; color: var(--home-muted); white-space: nowrap; }
.welcome-send.el-button { flex-shrink: 0; width: 32px; height: 32px; padding: 0; margin: 0; border: 0; border-radius: 50%; background: var(--home-accent); color: var(--home-on-accent); box-shadow: 0 1px 2px rgba(0, 0, 0, 0.08); transition: background-color 150ms ease, box-shadow 150ms ease; }
.welcome-send .material-symbols-outlined { font-size: 16px; }
.welcome-send.el-button:hover:not(:disabled) { background: var(--home-accent-hover); color: var(--home-on-accent); }
.welcome-send.el-button:disabled { background: var(--home-disabled-bg); color: var(--home-disabled-fg); box-shadow: none; }
.welcome-error { margin: 10px 12px 0; color: var(--home-error); font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; }
.welcome-suggestions { display: flex; flex-direction: column; gap: 10px; width: 100%; min-width: 0; margin-top: 24px; }
.suggestion-row { max-width: 100%; margin: 0 auto; overflow: hidden; -webkit-mask-image: linear-gradient(to right, transparent, #000 10%, #000 90%, transparent); mask-image: linear-gradient(to right, transparent, #000 10%, #000 90%, transparent); }
.suggestion-row-1 { width: 78%; }
.suggestion-row-2 { width: 100%; }
.suggestion-row-3 { width: 60%; }
.suggestion-track, .suggestion-group { display: flex; align-items: center; gap: 12px; width: max-content; }
.suggestion-track { animation: welcome-marquee 55s linear infinite; will-change: transform; }
.suggestion-row-2 .suggestion-track { animation-duration: 65s; animation-direction: reverse; }
.suggestion-row-3 .suggestion-track { animation-duration: 50s; }
.suggestion-pill.el-button { flex-shrink: 0; height: 28px; min-height: 28px; max-width: 100%; margin: 0; padding: 0 14px; border: 0; box-shadow: none; border-radius: 999px; background: var(--home-pill); color: var(--home-ink); font-size: 12px; line-height: 16px; transition: background-color 150ms ease, color 150ms ease; }
.suggestion-pill.el-button:hover:not(:disabled) { background: var(--home-pill-hover); border: 0; color: var(--home-ink); }
.suggestion-row:hover .suggestion-track, .motion-paused .suggestion-track, .motion-paused .welcome-avatar { animation-play-state: paused; }
/* Focus makes the full, non-duplicated row scrollable instead of moving a control. */
.suggestion-row:focus-within { -webkit-mask-image: none; mask-image: none; overflow-x: auto; scrollbar-width: none; }
.suggestion-row:focus-within::-webkit-scrollbar { display: none; }
.suggestion-row:focus-within .suggestion-track { animation: none; transform: none; }
.suggestion-row:focus-within .suggestion-copy { display: none; }
.home-welcome :deep(.el-button:focus-visible), .tool-icon-btn:focus-visible, .more-menu-item:focus-visible, .attachment-remove:focus-visible { outline: none; box-shadow: 0 0 12px 2px var(--home-focus-tint); }
.home-welcome :deep(.suggestion-pill.el-button:focus-visible) { background: var(--home-pill-hover); color: var(--home-ink); }
.tool-icon-btn:focus-visible, .more-menu-item:focus-visible, .attachment-remove:focus-visible { background: var(--home-inner-pill-hover); color: var(--home-ink); }
.welcome-sr-only { position: absolute; width: 1px; height: 1px; padding: 0; margin: -1px; overflow: hidden; clip: rect(0, 0, 0, 0); white-space: nowrap; border: 0; }
@keyframes welcome-breathe { 0%, 100% { transform: translateY(0) scale(1); } 50% { transform: translateY(-4px) scale(1.02); } }
@keyframes welcome-marquee { from { transform: translateX(0); } to { transform: translateX(calc(-50% - 6px)); } }
@media (max-width: 767px) {
  .home-welcome { padding-inline: 16px; }
  .composer-help { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0, 0, 0, 0); }
  .home-model-switcher :deep(.mcs-trigger-text) { display: inline; max-width: 112px; }
}
@media (max-width: 767px), (prefers-reduced-motion: reduce) {
  .suggestion-track { animation: none; transform: none; }
  .suggestion-row { width: 100%; overflow: visible; -webkit-mask-image: none; mask-image: none; }
  .suggestion-track, .suggestion-group { width: 100%; justify-content: center; flex-wrap: wrap; }
  .suggestion-copy { display: none; }
  .suggestion-pill.el-button { height: auto; padding-block: 6px; white-space: normal; }
  .suggestion-pill :deep(> span) { white-space: normal; overflow-wrap: anywhere; }
}
@media (pointer: coarse) {
  .welcome-composer :deep(.el-textarea__inner) { font-size: 16px; }
  .welcome-send.el-button { width: 44px; height: 44px; }
  .tool-icon-btn { width: 44px; height: 44px; }
  .home-model-switcher :deep(.mcs-trigger), .suggestion-pill.el-button { min-height: 44px; }
}
@media (prefers-reduced-motion: reduce) {
  .welcome-avatar { animation: none; transform: none; }
  .welcome-composer, .suggestion-pill, .tool-icon-btn, .more-menu-item, .attachment-remove, .home-model-switcher :deep(.mcs-trigger), .welcome-send { transition: none; }
}
</style>
