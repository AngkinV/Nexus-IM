<template>
  <section class="home-welcome" :class="{ 'motion-paused': motionPaused }" aria-labelledby="home-welcome-title">
    <div class="welcome-content">
      <div class="welcome-avatar">
        <img :src="welcomeAvatar" :alt="t('avatar')" width="112" height="112" decoding="async" />
      </div>
      <h1 id="home-welcome-title">{{ displayName ? t('greeting', { name: displayName }) : t('greetingWithoutName') }}</h1>
      <p class="welcome-description">{{ t('description') }}</p>

      <form class="welcome-composer" :aria-busy="busy" @submit.prevent="submit">
        <label class="welcome-sr-only" for="home-welcome-prompt">{{ t('prompt') }}</label>
        <ElInput
          id="home-welcome-prompt"
          ref="input"
          type="textarea"
          :model-value="modelValue"
          :autosize="{ minRows: 2, maxRows: 5 }"
          :maxlength="4000"
          :placeholder="t('placeholder')"
          :readonly="busy"
          :aria-describedby="error ? 'home-welcome-help home-welcome-error' : 'home-welcome-help'"
          resize="none"
          @update:model-value="emit('update:modelValue', $event)"
          @keydown="keyDown"
          @compositionstart="composing = true"
          @compositionend="composing = false"
        />
        <div class="composer-actions">
          <ElButton class="assistant-entry" text native-type="button" :disabled="busy" @click="emit('open-ai')">
            <span class="material-symbols-outlined" aria-hidden="true">auto_awesome</span>
            <span>Nexus AI</span>
          </ElButton>
          <ModelChannelSwitcher v-if="modelConfiguration || channels.length" class="home-model-switcher" :channels="channels" :active-id="activeProviderId" :label="resolvedModelLabel" :configuration="modelConfiguration" :effort-label="effortLabel" :effort-short="effortShort" variant="dock" workbench placement="top-start" :disabled="busy" @select="emit('select-provider', $event)" @manage="emit('manage-providers')" />
          <span id="home-welcome-help" class="composer-help">{{ t(isMobile ? 'mobileHelp' : 'keyboardHelp') }}</span>
          <ElButton class="welcome-send" circle native-type="submit" :disabled="!canSubmit" :aria-label="t(busy ? 'opening' : 'send')" :title="t(busy ? 'opening' : 'send')">
            <span class="material-symbols-outlined" aria-hidden="true">{{ busy ? 'hourglass_empty' : 'arrow_upward' }}</span>
          </ElButton>
        </div>
      </form>
      <p v-if="error" id="home-welcome-error" class="welcome-error" role="alert">{{ error }}</p>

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
import { computed, inject, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { ElButton, ElInput } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import ModelChannelSwitcher from '@/components/agent/ModelChannelSwitcher.vue'
import welcomeAvatar from '@/assets/home-welcome-avatar.jpg'

const props = defineProps({
  modelValue: { type: String, default: '' },
  busy: Boolean,
  error: { type: String, default: '' },
  channels: { type: Array, default: () => [] },
  activeProviderId: { type: [Number, String], default: null },
  modelLabel: { type: String, default: '' },
  modelConfiguration: { type: Object, default: null },
  effortLabel: { type: String, default: '' },
  effortShort: { type: String, default: '' }
})
const emit = defineEmits(['update:modelValue', 'submit', 'open-ai', 'select-provider', 'manage-providers'])
const user = useUserStore()
const isMobile = inject('isMobile', ref(false))
const mobileMiddleVisible = inject('mobileMiddleVisible', ref(true))
const input = ref(null), composing = ref(false)
const pageHidden = ref(typeof document !== 'undefined' && document.hidden)
const motionPaused = computed(() => pageHidden.value || (isMobile.value && !mobileMiddleVisible.value))
const displayName = computed(() => user.currentUser?.nickname?.trim() || user.currentUser?.username?.trim() || '')
const canSubmit = computed(() => !!props.modelValue.trim() && props.modelValue.trim().length <= 4000 && !props.busy && !composing.value && user.isLoggedIn && (!props.modelConfiguration || props.modelConfiguration.state === 'configured'))
const { t, locale } = useI18n({ useScope: 'local', messages: {
  zh: {
    avatar: 'Nexus AI 助手 · 黑白花卉人物插画',
    greeting: '你好，{name}，今天想聊点什么？', greetingWithoutName: '你好，今天想聊点什么？',
    description: '一个想法、半句话、一段粘贴——剩下交给 Nexus。',
    model: '模型',
    prompt: '想与 AI 助手聊的话题', placeholder: '输入话题，让 Nexus 帮你整理思路…',
    send: '新建 AI 会话并发送', opening: '正在打开 AI 会话',
    keyboardHelp: 'Enter 发送 · Shift+Enter 换行', mobileHelp: '点击箭头发送', suggestions: '话题建议，点击填入草稿'
  },
  en: {
    avatar: 'Nexus AI assistant · monochrome floral portrait',
    greeting: 'Hi, {name}. What’s on your mind?', greetingWithoutName: 'Hi. What’s on your mind?',
    description: 'An idea, half a sentence, something pasted in — take it from there with Nexus.',
    model: 'Model',
    prompt: 'A topic for the AI assistant', placeholder: 'Ask a question or share an idea…',
    send: 'Create an AI conversation and send', opening: 'Opening the AI conversation',
    keyboardHelp: 'Enter to send · Shift+Enter for a new line', mobileHelp: 'Tap the arrow to send', suggestions: 'Topic suggestions; select one to fill the draft'
  }
} })
const resolvedModelLabel = computed(() => props.modelLabel.trim() || t('model'))
const suggestionRows = computed(() => locale.value.startsWith('zh') ? [
  ['头脑风暴', '完善工作台多智能体与缓存优化方案', '梳理今日待办', '生成周报'],
  ['总结产品周会纪要', '代码审查', '排查接口延迟，整理诊断思路', '整理需求为 PRD'],
  ['探索角色灵感', '写个脚本', '草拟组件评审清单', '翻译润色']
] : [
  ['Brainstorm ideas', 'Plan collaboration and cache improvements', 'Organize today’s tasks', 'Draft a weekly report'],
  ['Summarize meeting notes', 'Review code', 'Investigate API latency', 'Outline a PRD'],
  ['Explore character ideas', 'Write a script', 'Draft a component review checklist', 'Polish a translation']
])

async function prefill(value) {
  if (props.busy) return
  emit('update:modelValue', value)
  await nextTick()
  input.value?.focus()
}
function submit() {
  if (canSubmit.value && !motionPaused.value) emit('submit', props.modelValue.trim())
}
function keyDown(event) {
  if (event.key !== 'Enter' || event.shiftKey || event.altKey || event.ctrlKey || event.metaKey || event.isComposing || composing.value || event.keyCode === 229 || isMobile.value) return
  event.preventDefault()
  if (!event.repeat) submit()
}
function updateVisibility() { pageHidden.value = document.hidden }
onMounted(() => {
  updateVisibility()
  document.addEventListener('visibilitychange', updateVisibility)
})
onUnmounted(() => document.removeEventListener('visibilitychange', updateVisibility))
</script>

<style scoped>
.home-welcome {
  --home-canvas: var(--nx-bg-chat, #131316);
  --home-surface: var(--nx-surface, #1b1b1e);
  --home-pill: var(--nx-surface-hover, #2a2a2d);
  --home-ink: var(--nx-text-primary, #e4e1e6);
  --home-muted: var(--nx-text-secondary, #c4c7c8);
  --home-border: var(--nx-border, #2c2c30);
  --home-accent: var(--nx-primary, #ffffff);
  --home-on-accent: var(--nx-on-primary, #2f3131);
  --home-disabled-bg: var(--nx-primary-disabled-bg, #353438);
  --home-disabled-fg: var(--nx-primary-disabled-fg, #6f7274);
  --home-shadow: var(--nx-shadow-md, 0 10px 30px rgb(0 0 0 / 12%));
  --home-error: var(--nx-danger, #f2b8b5);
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
  padding: 32px 24px max(32px, env(safe-area-inset-bottom, 0px));
  background: var(--home-canvas);
  color: var(--home-ink);
  color-scheme: dark;
}
:global([data-theme="light"]) .home-welcome {
  --home-canvas: var(--nx-bg-chat, #ffffff);
  --home-surface: var(--nx-surface, #ffffff);
  --home-pill: var(--nx-surface-raised, #f7f8fa);
  --home-ink: var(--nx-text-primary, #1c1c21);
  --home-muted: var(--nx-text-secondary, #45474e);
  --home-border: var(--nx-border, #e2e3e8);
  --home-accent: var(--nx-primary, #1c1c21);
  --home-on-accent: var(--nx-on-primary, #ffffff);
  --home-disabled-bg: var(--nx-primary-disabled-bg, #e2e4ea);
  --home-disabled-fg: var(--nx-primary-disabled-fg, #85858d);
  --home-shadow: var(--nx-shadow-md, 0 8px 24px rgb(28 28 33 / 8%));
  --home-error: var(--nx-danger, #ba1a1a);
  color-scheme: light;
}
.welcome-content { width: 100%; max-width: 672px; min-width: 0; margin: auto; flex-shrink: 0; text-align: center; }
.welcome-avatar { width: 96px; height: 96px; margin: 0 auto 24px; animation: welcome-breathe 3.6s ease-in-out infinite; }
.welcome-avatar img { display: block; width: 100%; height: 100%; object-fit: cover; object-position: center top; border-radius: 50%; border: 1px solid var(--home-surface); box-shadow: 0 0 0 4px var(--home-border), 0 12px 32px rgb(0 0 0 / 8%); }
h1 { margin: 0; font-size: 28px; font-weight: 600; line-height: 1.3; letter-spacing: -.02em; overflow-wrap: anywhere; }
.welcome-description { max-width: 448px; margin: 10px auto 32px; color: var(--home-muted); font-size: 14px; line-height: 1.7; }
.welcome-composer { min-width: 0; padding: 12px 16px; border: 1px solid var(--home-border); border-radius: 28px; background: var(--home-surface); box-shadow: var(--home-shadow); text-align: left; transition: border-color 150ms ease, box-shadow 150ms ease; }
.welcome-composer:focus-within { border-color: var(--home-accent); }
.welcome-composer :deep(.el-textarea__inner) { padding: 4px 6px; border: 0; border-radius: 0; background: transparent; color: var(--home-ink); box-shadow: none; font: inherit; font-size: 14px; line-height: 24px; caret-color: var(--home-ink); }
.welcome-composer :deep(.el-textarea__inner:hover), .welcome-composer :deep(.el-textarea__inner:focus) { box-shadow: none; }
.welcome-composer :deep(.el-textarea__inner::placeholder) { color: var(--home-muted); }
.composer-actions { display: flex; align-items: center; gap: 10px; margin-top: 8px; min-width: 0; }
.assistant-entry.el-button { flex-shrink: 0; height: 28px; padding: 0 12px; margin: 0; border: 1px solid var(--home-border); border-radius: 999px; background: var(--home-pill); color: var(--home-ink); }
.assistant-entry :deep(> span) { gap: 6px; }
.assistant-entry .material-symbols-outlined { font-size: 15px; color: var(--home-accent); }
.assistant-entry.el-button:hover:not(:disabled) { background: var(--home-surface); color: var(--home-ink); border-color: var(--home-muted); }
.home-model-switcher { display: inline-flex; min-width: 0; }
.home-model-switcher :deep(.mcs-trigger) { height: 28px; font-family: inherit; }
.composer-help { margin-left: auto; font-size: 11px; line-height: 16px; color: var(--home-muted); }
.welcome-send.el-button { flex-shrink: 0; width: 36px; height: 36px; padding: 0; margin: 0 0 0 auto; border: 0; border-radius: 50%; background: var(--home-accent); color: var(--home-on-accent); }
.welcome-send .material-symbols-outlined { font-size: 20px; }
.welcome-send.el-button:hover:not(:disabled) { background: var(--nx-primary-hover, var(--home-accent)); color: var(--home-on-accent); }
.welcome-send.el-button:disabled { background: var(--home-disabled-bg); color: var(--home-disabled-fg); }
.welcome-error { margin: 10px 12px 0; color: var(--home-error); font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; }
.welcome-suggestions { display: flex; flex-direction: column; gap: 12px; width: 100%; min-width: 0; margin-top: 24px; }
.suggestion-row { max-width: 100%; margin: 0 auto; overflow: hidden; mask-image: linear-gradient(to right, transparent, #000 10%, #000 90%, transparent); }
.suggestion-row-1 { width: 78%; }
.suggestion-row-2 { width: 100%; }
.suggestion-row-3 { width: 60%; }
.suggestion-track, .suggestion-group { display: flex; gap: 12px; width: max-content; align-items: center; }
.suggestion-track { animation: welcome-marquee 55s linear infinite; }
.suggestion-row-2 .suggestion-track { animation-duration: 65s; animation-direction: reverse; }
.suggestion-row-3 .suggestion-track { animation-duration: 50s; }
.suggestion-pill.el-button { flex-shrink: 0; height: 36px; margin: 0; padding: 0 16px; border: 1px solid var(--home-border); border-radius: 999px; background: var(--home-pill); color: var(--home-muted); font-size: 13px; line-height: 18px; transition: background-color 150ms ease, border-color 150ms ease, color 150ms ease; }
.suggestion-pill.el-button:hover:not(:disabled) { background: var(--home-surface); border-color: var(--home-muted); color: var(--home-ink); }
.suggestion-row:hover .suggestion-track, .motion-paused .suggestion-track, .motion-paused .welcome-avatar { animation-play-state: paused; }
/* Focus makes the full, non-duplicated row scrollable instead of moving a control. */
.suggestion-row:focus-within { mask-image: none; overflow-x: auto; }
.suggestion-row:focus-within .suggestion-track { animation: none; transform: none; }
.suggestion-row:focus-within .suggestion-copy { display: none; }
.home-welcome :deep(.el-button:focus-visible) { outline: 2px solid var(--home-accent); outline-offset: 3px; }
.welcome-sr-only { position: absolute; width: 1px; height: 1px; padding: 0; margin: -1px; overflow: hidden; clip: rect(0, 0, 0, 0); white-space: nowrap; border: 0; }
@keyframes welcome-breathe { 0%, 100% { transform: translateY(0) scale(1); } 50% { transform: translateY(-4px) scale(1.02); } }
@keyframes welcome-marquee { from { transform: translateX(0); } to { transform: translateX(calc(-50% - 6px)); } }
@media (min-width: 768px) { .welcome-avatar { width: 112px; height: 112px; } h1 { font-size: 32px; } }
@media (max-width: 767px) { .home-welcome { padding-inline: 16px; } .composer-help { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0, 0, 0, 0); } }
@media (max-width: 767px), (prefers-reduced-motion: reduce) {
  .suggestion-track { animation: none; transform: none; }
  .suggestion-row { width: 100%; overflow: visible; mask-image: none; }
  .suggestion-track, .suggestion-group { width: 100%; justify-content: center; flex-wrap: wrap; }
  .suggestion-copy { display: none; }
  .suggestion-pill.el-button { height: auto; min-height: 36px; max-width: 100%; padding-block: 8px; white-space: normal; }
  .suggestion-pill :deep(> span) { white-space: normal; overflow-wrap: anywhere; }
}
@media (pointer: coarse) { .welcome-composer :deep(.el-textarea__inner) { font-size: 16px; } .welcome-send.el-button { width: 44px; height: 44px; } .assistant-entry.el-button, .suggestion-pill.el-button { min-height: 44px; } }
@media (prefers-reduced-motion: reduce) {
  .welcome-avatar { animation: none; transform: none; }
  .welcome-composer, .suggestion-pill, .assistant-entry, .welcome-send { transition: none; }
}
</style>
