<template>
  <!-- Prism role conversation: the companion lives in the main area now, with
       its own dossier beside it instead of a floating window. -->
  <section ref="roleChatEl" class="role-chat" :class="{ 'is-narrow': narrow }">
    <header class="role-chat-head">
      <button
        class="role-chat-back"
        type="button"
        :aria-label="$t('common.back')"
        @click="emit('back')"
      >
        <span class="material-symbols-outlined">arrow_back</span>
      </button>

      <div class="role-chat-avatar">
        <img v-if="activeRole?.avatarUrl" :src="activeRole.avatarUrl" alt="" />
        <span v-else class="material-symbols-outlined">person</span>
      </div>

      <div class="role-chat-id">
        <div class="role-chat-name">{{ activeRole?.name || $t('companion.defaultName') }}</div>
        <div class="role-chat-sub">{{ headerSubText }}</div>
      </div>

      <button
        v-if="stageVisible"
        class="role-mini-badge"
        :class="{ 'is-visible': stageCollapsed }"
        type="button"
        :aria-label="$t('companion.stage.expand')"
        :aria-hidden="!stageCollapsed"
        :tabindex="stageCollapsed ? 0 : -1"
        :title="$t('companion.stage.expand')"
        @click="expandStage"
      >
        <span class="role-mini-visual" aria-hidden="true">
          <img v-if="portraitUrl && !portraitFailed" :key="portraitUrl" class="role-mini-portrait" :src="portraitUrl" alt="" v-on="{ error: portraitImage?.onError }" />
          <span v-else-if="hasStageModel" ref="miniHoloHost" class="role-mini-canvas"></span>
          <span v-else class="material-symbols-outlined">{{ portraitFailed ? 'broken_image' : 'image' }}</span>
          <span class="role-mini-radar"></span>
          <!-- Lit only while an evening is actually open. -->
          <span v-if="activeSession" class="role-mini-node"></span>
        </span>
        <span class="role-mini-copy">
          <span>{{ sceneName }}</span>
          <span class="role-mini-value">{{ moodLabel || eveningShort }}</span>
        </span>
        <span class="material-symbols-outlined role-mini-expand">expand_more</span>
      </button>

      <div class="role-chat-actions">
        <!-- The model capsule from the design export: which engine is behind
             this character, one click from its settings. -->
        <button
          class="role-model-capsule"
          type="button"
          :title="$t('companion.modelSettings.trigger')" :aria-label="$t('companion.modelSettings.trigger')" :aria-expanded="modelPanelOpen"
          @click="modelPanelOpen = true"
        >
          <span class="material-symbols-outlined role-model-icon">memory</span>
          <span class="role-model-text">
            <span class="role-model-name">{{ modelLabel }}</span>
            <span class="role-model-sub">{{ modelSubLabel }}</span>
          </span>
          <span class="material-symbols-outlined role-model-chevron">expand_more</span>
        </button>

        <button
          class="role-chat-tool"
          type="button"
          :class="{ 'is-active': skillsRoleId !== null }"
          :disabled="!activeRoleId || sending || closing"
          :title="roleText('skills')"
          :aria-label="roleText('skills')"
          aria-haspopup="dialog"
          :aria-expanded="skillsRoleId !== null"
          @click="skillsRoleId = activeRoleId"
        >
          <span class="material-symbols-outlined" aria-hidden="true">tune</span>
          <span class="role-chat-tool-label">{{ roleText('skillsShort') }}</span>
        </button>

        <button
          class="role-chat-tool"
          type="button"
          :disabled="!renameReady || sending || closing"
          :title="renameReady ? roleText('rename') : companionStore.sessionProtocolError || roleText('renameUnavailable')"
          :aria-label="roleText('rename')"
          @click="renameRole"
        >
          <span class="material-symbols-outlined" aria-hidden="true">edit</span>
          <span class="role-chat-tool-label">{{ roleText('rename') }}</span>
        </button>

        <button
          class="role-chat-switch"
          type="button"
          :title="$t('companion.goAssistant')"
          :aria-label="$t('companion.goAssistant')"
          @click="emit('goAi')"
        >
          <span class="material-symbols-outlined" aria-hidden="true">auto_awesome</span>
          <span>{{ $t('companion.goAssistant') }}</span>
        </button>
        <button
          class="role-chat-icon"
          type="button"
          :class="{ 'is-on': dossierOpen }"
          :title="$t('companion.dossier')"
          :aria-label="$t('companion.dossier')"
          :aria-expanded="dossierOpen"
          @click="dossierOpen = !dossierOpen"
        >
          <span class="material-symbols-outlined">badge</span>
        </button>
      </div>
    </header>
    <p v-if="activeRoleId && !renameReady && !companionStore.sessionProtocolError" class="role-tools-note" role="status">{{ roleText('renameUnavailable') }}</p>
    <p v-if="companionStore.sessionProtocolError" role="alert">{{ companionStore.sessionProtocolError }}</p>
    <p v-if="companionStore.sessionNotice" role="status">{{ companionStore.sessionNotice }}</p>
    <CompanionContextNote :receipt="contextReceipt" style="padding-inline:16px" />

    <ModelSettingsPanel v-model:open="modelPanelOpen" @saved="refreshModelChannel" />
    <el-dialog :model-value="skillsRoleId !== null" :title="`${activeRole?.name || ''} · ${roleText('skills')}`" width="min(640px, calc(100vw - 32px))" append-to-body @close="skillsRoleId = null">
      <RoleSkillsPanel v-if="skillsRoleId !== null" :key="skillsRoleId" :role-id="skillsRoleId" :role-name="activeRole?.name || ''" :role-version="activeRole?.version" conversation-scoped :tavern-session-id="activeSession?.id ?? null" :disabled="sending || closing" @applied="skillsApplied" />
    </el-dialog>

    <div
      v-if="stageVisible"
      class="role-stage"
      :class="{ 'is-collapsed': stageCollapsed }"
      :aria-hidden="stageCollapsed"
      :inert="stageCollapsed"
    >
      <div class="role-stage-frame">
        <div class="role-stage-glow" aria-hidden="true"></div>
        <!-- Only an explicitly assigned 3D model opens a WebGL stage. -->
        <div v-if="hasStageModel" ref="stageHost" class="role-stage-canvas" aria-hidden="true"></div>
        <img
          v-else-if="portraitUrl && !portraitFailed"
          :key="portraitUrl"
          class="role-stage-portrait"
          :src="portraitUrl"
          :alt="activeRole?.name || $t('companion.defaultName')"
          v-on="{ error: portraitImage?.onError }"
        />
        <el-empty
          v-else
          class="role-stage-empty"
          role="status"
          :image-size="40"
          :description="$t(portraitFailed ? 'companion.portraitImageFailed' : portraitSource ? 'common.loading' : 'companion.portraitEmpty')"
        />
        <span class="role-stage-corner is-tl" aria-hidden="true"></span>
        <span class="role-stage-corner is-tr" aria-hidden="true"></span>
        <span class="role-stage-corner is-bl" aria-hidden="true"></span>
        <span class="role-stage-corner is-br" aria-hidden="true"></span>

        <div class="role-stage-sync">
          <span class="role-stage-live-dot" :class="{ 'is-on': !!activeSession }"></span>
          <span>{{ sceneName }}</span>
          <span class="role-stage-sync-code">{{ eveningText }}</span>
        </div>

        <button
          class="role-stage-collapse"
          type="button"
          :title="$t('companion.stage.collapse')"
          @click="setStageCollapsed(true)"
        >
          <span class="material-symbols-outlined">expand_less</span>
          <span>{{ $t('companion.stage.collapse') }}</span>
        </button>

        <div class="role-stage-detail">
          <div class="role-stage-kicker">{{ $t('companion.stage.now') }}</div>
          <div class="role-stage-title">{{ activeRole?.name || $t('companion.defaultName') }}</div>
          <p class="role-stage-summary">{{ stageStatusText }}</p>
          <!-- Which memories the server put in front of the model for the last
               reply. Opens the dossier, where they can be read and removed. -->
          <button
            v-if="memoriesUsed.length"
            class="role-stage-memory"
            type="button"
            :title="memoriesUsedTitle"
            @click="dossierOpen = true"
          >
            <span class="material-symbols-outlined">bookmark</span>
            <span>{{ $t('companion.stage.memoriesUsed', { n: memoriesUsed.length }) }}</span>
          </button>
          <div class="role-stage-metrics">
            <div class="role-stage-metric">
              <span>{{ $t('companion.intimacy') }}</span>
              <strong>{{ growth?.intimacy != null ? `${growth.intimacy}%` : '—' }}</strong>
            </div>
            <div class="role-stage-metric">
              <span>{{ $t('companion.stage.mood') }}</span>
              <strong>{{ moodLabel || '—' }}</strong>
            </div>
            <div class="role-stage-metric">
              <span>{{ $t('companion.stage.evening') }}</span>
              <strong>{{ eveningShort }}</strong>
            </div>
          </div>
        </div>

        <div v-if="actorStatus === 'loading' || actorStatus === 'error'" class="role-stage-mesh" role="status">
          <span>{{ $t(actorStatus === 'loading' ? 'companion.stage.loadingCharacter' : 'companion.stage.characterUnavailable') }}</span>
        </div>
        <div v-else-if="sending" class="role-stage-mesh" aria-hidden="true">
          <span class="role-stage-live-dot is-on"></span>
          <span>{{ $t('companion.typing') }}</span>
        </div>
      </div>
    </div>

    <MindOrbit
      ref="orbitRef"
      @mood="onOrbitMood"
      :text="draft"
      :sending="sending"
      :intimacy="growth?.intimacy ?? null"
      :status-type="status?.statusType || ''"
      :status-summary="status?.summary || ''"
      :memory="latestMemory"
      :last-role-reply="lastRoleReply"
      :load-whisper="loadWhisper"
    />

    <div class="role-chat-body">
      <div class="role-chat-main">
        <div
          ref="scrollEl"
          class="role-chat-stream"
          tabindex="-1"
          @scroll.passive="onStreamScroll"
          @wheel.passive="noteUserScroll"
          @touchmove.passive="noteUserScroll"
          @keydown="noteUserScroll"
          @pointerdown="onStreamPointerDown"
        >
          <!-- The room, stated once at the top of the stream. This is the scene
               the character is actually in — the same text goes into the prompt. -->
          <div class="role-scene-anchor">
            <div class="role-scene-rule"></div>
            <span class="role-scene-text">SCENE // {{ $t(`companion.sceneAmbience.${scene.key}`) }}</span>
            <div class="role-scene-rule"></div>
          </div>

          <!-- Loading and "nothing said yet" are different rooms. Without the
               spinner the tavern looks frozen for the first second. -->
          <div v-if="isLoadingRoleData" class="role-loading">
            <ParticleSphereLoader
              size="sm"
              :visible="isLoadingRoleData"
              :active="isLoadingRoleData"
              decorative
            />
            <span>{{ $t('companion.loadingConversation') }}</span>
          </div>
          <p v-else-if="!streamItems.length && !openingPreview" class="role-chat-empty">{{ $t('companion.chatEmpty') }}</p>

          <template v-for="item in streamItems" :key="item.key">
            <!-- Where one evening starts: when, and in which room. -->
            <div v-if="item.type === 'divider'" class="role-session-divider">
              <span class="role-session-rule"></span>
              <span class="role-session-label">{{ item.label }}</span>
              <span class="role-session-rule"></span>
            </div>
            <div v-else-if="item.type === 'end'" class="role-session-end">{{ $t('companion.session.closed') }}</div>
            <div
              v-else
              class="role-msg"
              :class="[item.msg.senderType === 'user' ? 'is-user' : 'is-role', { 'is-failed': item.msg.failed }]"
            >
              <div class="role-bubble">
                <!-- Kept on one line: the paragraph preserves whitespace. -->
                <p class="role-text"><span v-for="(seg, i) in segmentsOf(item.msg.content)" :key="i" :class="seg.narration ? 'role-narr' : 'role-speech'">{{ seg.text }}</span></p>
                <span v-if="item.msg.senderType !== 'user' && item.msg.fallback" class="role-tag">
                  {{ $t('companion.session.cannedTag') }}
                </span>
              </div>
              <div class="role-meta">
                <span>{{ settings.format(item.msg.createdAt, 'HH:mm') }}</span>
                <!-- The mood she reported with this reply. Absent when she reported none. -->
                <span v-if="item.msg.state?.mood" class="role-mood">{{ $t(`companion.mood.${item.msg.state.mood}`) }}</span>
                <span v-if="item.msg.stopped">{{ $t('companion.session.stopped') }}</span>
                <span v-else-if="item.msg.partial">{{ $t('companion.session.partialReply') }}</span>
                <template v-if="item.msg.modelError">
                  <span role="alert" class="role-model-error">{{ modelErrorText(item.msg.modelError) }}</span>
                  <span>{{ describeModelError(item.msg.modelError).detail }}</span>
                  <button
                    v-if="describeModelError(item.msg.modelError).settings"
                    class="role-retry"
                    type="button"
                    @click="modelPanelOpen = true"
                  >
                    <span class="material-symbols-outlined">tune</span>
                    <span>{{ $t('modelError.openSettings') }}</span>
                  </button>
                </template>
                <!-- What this exchange changed, read back from the server after the reply. -->
                <template v-if="growthGain?.messageId === item.msg.id">
                  <span v-for="gain in growthGain.items" :key="gain.key" class="role-gain">
                    {{ $t(`companion.${gain.key}`) }} +{{ gain.delta }}
                  </span>
                </template>
                <button
                  v-if="item.retry && !item.ended"
                  class="role-retry"
                  type="button"
                  :disabled="sending || waitSeconds(item.msg.retryAt) > 0"
                  @click="send(item.msg)"
                >
                  <span class="material-symbols-outlined">refresh</span>
                  <span v-if="waitSeconds(item.msg.retryAt) > 0">{{ $t('companion.session.retryAfter', { seconds: waitSeconds(item.msg.retryAt) }) }}</span>
                  <span v-else>{{ $t(item.msg.modelError ? 'common.retry' : item.msg.failed ? 'companion.session.sendFailed' : 'companion.session.noReply') }}</span>
                </button>
                <span v-if="item.ended">{{ $t('companion.session.endedRetry') }}</span>
              </div>
            </div>
          </template>

          <!-- Her opening line for an evening that has not started yet. It is
               filed as a real message the moment the first line is sent. -->
          <div v-if="openingPreview" class="role-msg is-role is-preview">
            <div class="role-bubble">
              <p class="role-text"><span v-for="(seg, i) in segmentsOf(openingPreview)" :key="i" :class="seg.narration ? 'role-narr' : 'role-speech'">{{ seg.text }}</span></p>
              <span class="role-tag">{{ $t('companion.session.openingTag') }}</span>
            </div>
          </div>

          <div v-if="awaitingFirstWord" class="role-msg is-role">
            <div class="role-bubble role-typing">
              <span class="material-symbols-outlined">progress_activity</span>
              <span>{{ $t('companion.typing') }}</span>
            </div>
          </div>
        </div>

        <div class="role-composer">
          <!-- Scene switch: sits above the input like the design export's
               "切换场景氛围", because changing the room is a choice about the
               next message, not about the conversation's history. -->
          <div class="role-scene-bar">
            <button
              class="role-scene-btn"
              type="button"
              :aria-expanded="scenePickerOpen"
              @click="scenePickerOpen = !scenePickerOpen"
            >
              <span class="material-symbols-outlined">{{ scene.icon }}</span>
              <span>{{ $t('companion.scene.switchTo', { name: $t(`companion.sceneNames.${scene.key}`) }) }}</span>
              <span class="material-symbols-outlined role-scene-caret">
                {{ scenePickerOpen ? 'expand_less' : 'expand_more' }}
              </span>
            </button>

            <!-- Closing the evening: only when one is actually open. -->
            <button
              v-if="activeSession"
              class="role-close-btn"
              type="button"
              :disabled="closing"
              :title="$t('companion.session.closeHint')"
              @click="closeEvening"
            >
              <span class="material-symbols-outlined">{{ closing ? 'progress_activity' : 'door_open' }}</span>
              <span>{{ closing ? $t('companion.session.closing') : $t('companion.session.close') }}</span>
            </button>
          </div>

          <Transition name="role-scene-fold">
            <div v-if="scenePickerOpen" class="role-scene-menu">
              <button
                v-for="option in scenes"
                :key="option.key"
                class="role-scene-option"
                :class="{ 'is-active': option.key === sceneKey }"
                type="button"
                @click="chooseScene(option.key)"
              >
                <span class="material-symbols-outlined">{{ option.icon }}</span>
                <span class="role-scene-option-text">
                  <span class="role-scene-option-name">{{ $t(`companion.sceneNames.${option.key}`) }}</span>
                  <span class="role-scene-option-desc">{{ $t(`companion.sceneAmbience.${option.key}`) }}</span>
                </span>
                <span v-if="option.key === sceneKey" class="material-symbols-outlined role-scene-check">check</span>
              </button>
            </div>
          </Transition>

          <div class="role-composer-box">
            <textarea
              ref="inputEl"
              v-model="draft"
              class="role-input-area"
              :placeholder="$t('companion.inputPlaceholder')"
              rows="1"
              :disabled="sending"
              @keydown.enter="onEnter"
              @keydown="orbitRef?.noteKeystroke()"
            ></textarea>
            <!-- While she is writing, the same button stops her. What she has
                 said so far stays. -->
            <button
              v-if="sending"
              class="role-send is-stop"
              type="button"
              :title="$t('companion.session.stop')"
              :aria-label="$t('companion.session.stop')"
              @click="stop"
            >
              <span class="material-symbols-outlined" aria-hidden="true">stop</span>
            </button>
            <button
              v-else
              class="role-send"
              type="button"
              :title="$t('companion.send')"
              :aria-label="$t('companion.send')"
              :disabled="!draft.trim()"
              @click="send()"
            >
              <span class="material-symbols-outlined" aria-hidden="true">arrow_upward</span>
            </button>
          </div>
        </div>
      </div>

      <TavernBusy
        :visible="closing"
        :title="$t('companion.session.closingTitle')"
        :hint="$t('companion.session.closingHint')"
      />

      <div v-if="dossierOpen && narrow" class="role-chat-scrim" @click="dossierOpen = false"></div>
      <RoleDossier v-if="dossierOpen" @close="dossierOpen = false" />
    </div>
  </section>
</template>

<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { storeToRefs } from 'pinia'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import dayjs from 'dayjs'
import { useCompanionStore } from '@/stores/companion'
import { describeModelError } from '@/stores/agentProviders'
import { useUserStore } from '@/stores/user'
import { useSettingsStore } from '@/stores/settings'
import { SERVER_BASE_URL } from '@/services/runtimeConfig'
import { assetRequest } from '@/utils/assetRequest'
import { usePortraitImages } from '@/composables/usePortraitImages'
import RoleDossier from '@/components/companion/RoleDossier.vue'
import CompanionContextNote from '@/components/companion/CompanionContextNote.vue'
import RoleSkillsPanel from '@/components/companion/RoleSkillsPanel.vue'
import MindOrbit from '@/components/companion/MindOrbit.vue'
import ModelSettingsPanel from '@/components/companion/ModelSettingsPanel.vue'
import TavernBusy from '@/components/companion/TavernBusy.vue'
import ParticleSphereLoader from '@/components/common/ParticleSphereLoader.vue'
import { mountTavernStage, mountTavernMini, characterModelSource } from '@/components/companion/tavernStage'
import { characterPortrait } from '@/components/companion/rolePortrait'
import { stageReplyMeta, interruptedStageReply } from '@/components/companion/tavernEvents'
import { TAVERN_SCENES, findScene, readSceneKey, writeSceneKey } from '@/components/companion/tavernScenes'
// Narration — （…）, (…) or *…* — is set apart from what is said aloud. The role
// list previews a line through the same cut.
import { segmentsOf } from '@/components/companion/roleText'

const emit = defineEmits(['back', 'goAi', 'mood'])

const { t, locale } = useI18n()
const userStore = useUserStore()
const companionStore = useCompanionStore()
const settings = useSettingsStore()
const {
  activeRole, activeRoleId, messages, growth, status, memories, activeSession, sessionHistory,
  isLoadingRoleData, isSending: sending, speaking, liveState, lastContext
} = storeToRefs(companionStore)

const contextReceipt = computed(() => lastContext.value?.contextReceipt || [...messages.value].reverse().find(m => m.contextReceipt)?.contextReceipt || null)
const draft = ref('')
// The dossier is reference material, not something every message needs: closed
// until asked for.
const dossierOpen = ref(false)
// The model settings popover, opened from the header capsule.
const modelPanelOpen = ref(false)
const skillsRoleId = ref(null)
const renameReady = computed(() => !!activeRole.value && activeRoleId.value != null && activeRole.value.version != null && companionStore.activeSessionGeneration != null && (!activeSession.value || activeSession.value.version != null) && !companionStore.sessionProtocolError)
const roleText = key => ({ zh: { skills: 'Skills 与人格', skillsShort: 'Skills / 人格', tools: '角色对话设置', scope: '此角色的技能、人格与姓名', renameUnavailable: '当前场次信息未就绪，读取完成后可改名。', rename: '改名', name: '角色姓名', invalid: '姓名须为 1–50 个字符，不能只有空白或包含控制字符。', failed: '更新失败，请刷新后重试。' }, en: { skills: 'Skills & persona', skillsShort: 'Skills / persona', tools: 'Role conversation settings', scope: 'Skills, persona and name for this role', renameUnavailable: 'Rename is available when the current scene has finished loading.', rename: 'Rename', name: 'Role name', invalid: 'Use 1–50 characters without blank-only names or control characters.', failed: 'Update failed. Refresh and retry.' } }[locale.value.startsWith('en') ? 'en' : 'zh'][key])
watch(() => [activeRoleId.value, companionStore.ownerEpoch], () => { skillsRoleId.value = null }, { flush: 'sync' })
async function skillsApplied(receipt) {
  const account = userId(), role = skillsRoleId.value, epoch = companionStore.ownerEpoch
  if (receipt.roleId !== role || role !== activeRoleId.value) return
  companionStore.applySkillReceipt(account, receipt)
  try {
    const rolesLoaded = await companionStore.fetchRoles(account)
    if (account !== userId() || epoch !== companionStore.ownerEpoch || role !== activeRoleId.value) return
    const refreshed = await companionStore.fetchActiveSession(account, role)
    if (!rolesLoaded || refreshed === false || receipt.sessionId != null && refreshed?.id !== receipt.sessionId) {
      ElMessage.warning(locale.value.startsWith('en') ? 'Saved, but the current view could not be refreshed. The application receipt is retained.' : '已保存，但当前界面刷新失败。应用回执已保留，请刷新后核对。')
    }
  } catch {
    if (account === userId() && epoch === companionStore.ownerEpoch && role === activeRoleId.value) ElMessage.warning(locale.value.startsWith('en') ? 'Saved, but refresh failed. The application receipt is retained.' : '已保存，但刷新失败。应用回执已保留。')
  }
}
async function renameRole() {
  if (!renameReady.value) {
    ElMessage.warning(companionStore.sessionProtocolError || roleText('renameUnavailable'))
    return
  }
  const account = userId(), role = activeRoleId.value, epoch = companionStore.ownerEpoch
  const expectedSession = companionStore.sessionToken()
  const selection = companionStore.selectionEpoch
  const roleVersion = activeRole.value.version
  if (!expectedSession) {
    ElMessage.warning(companionStore.sessionProtocolError || roleText('renameUnavailable'))
    return
  }
  try {
    const result = await ElMessageBox.prompt(roleText('name'), roleText('rename'), {
      inputValue: activeRole.value.name,
      inputValidator: value => value.trim().length > 0 && Array.from(value.trim()).length <= 50 && !/[\u0000-\u001f\u007f-\u009f]/u.test(value) || roleText('invalid')
    })
    if (account !== userId() || epoch !== companionStore.ownerEpoch || role !== activeRoleId.value) return
    if (selection !== companionStore.selectionEpoch || roleVersion !== activeRole.value.version || JSON.stringify(expectedSession) !== JSON.stringify(companionStore.sessionToken())) {
      ElMessage.warning(locale.value.startsWith('en') ? 'The scene changed. Open Rename again.' : '场次已改变，请重新打开改名。'); return
    }
    await companionStore.updateRole(account, role, { name: result.value.trim(), expectedSession, version: roleVersion })
    if (account === userId() && epoch === companionStore.ownerEpoch && role === activeRoleId.value && selection === companionStore.selectionEpoch) {
      if (await companionStore.fetchActiveSession(account, role) === false || companionStore.sessionProtocolError) ElMessage.warning(locale.value.startsWith('en') ? 'Name saved, but refresh failed. Refresh before sending again.' : '姓名已保存，但刷新失败，请刷新后再发言。')
    }
  } catch (error) {
    if (error?.response?.status === 409 && account === userId() && epoch === companionStore.ownerEpoch && role === activeRoleId.value && selection === companionStore.selectionEpoch) {
      companionStore.activeSessionGeneration = null
      await companionStore.fetchRoles(account)
      if (role === activeRoleId.value && selection === companionStore.selectionEpoch) await companionStore.fetchActiveSession(account, role)
    }
    if (error !== 'cancel' && error !== 'close' && account === userId() && epoch === companionStore.ownerEpoch && role === activeRoleId.value) ElMessage.error(roleText('failed'))
  }
}
// What the tavern is actually wired to. Read from the server so the capsule can
// never claim a model the backend is not using.
const modelChannel = ref(null)
// { messageId, items: [{ key, delta }] } — growth the last exchange earned.
const growthGain = ref(null)
const scrollEl = ref(null)
const inputEl = ref(null)
// Mood reported by the orbit, handed up to the shell so the desktop pet's face
// follows the same reading as the light under the stage.
const onOrbitMood = (value) => emit('mood', value)

// ── Scene ────────────────────────────────────────────────────────────────────
// Which room this character is sitting in. Per role, so switching characters
// does not drag the room along.
const scenes = TAVERN_SCENES
// One source of truth: an open evening knows its own room. The stored choice is
// only what the next evening will open in.
const localSceneKey = ref(readSceneKey(activeRoleId.value))
const sceneKey = computed(() => {
  const open = activeSession.value?.sceneKey
  return open && TAVERN_SCENES.some((s) => s.key === open) ? open : localSceneKey.value
})
const scenePickerOpen = ref(false)
const scene = computed(() => findScene(sceneKey.value))
const sceneName = computed(() => t(`companion.sceneNames.${scene.value.key}`))

watch(activeRoleId, (roleId) => {
  localSceneKey.value = readSceneKey(roleId)
  scenePickerOpen.value = false
})

async function chooseScene(key) {
  localSceneKey.value = key
  writeSceneKey(activeRoleId.value, key)
  scenePickerOpen.value = false
  // Changing the room mid-evening is allowed — it is the same visit.
  if (activeSession.value) {
    await companionStore.openSession(userId(), activeRoleId.value, key)
  }
}

// ── The evening ──────────────────────────────────────────────────────────────
// An evening opens on the server when the first line is sent — never by looking
// at a character — and closes on request. Closing files her last line as the
// evening's final message and one sentence in the memory list.
const closing = ref(false)

async function closeEvening() {
  const session = activeSession.value
  if (!session || closing.value) return
  closing.value = true
  try {
    const closed = await companionStore.closeSession(userId(), session.id)
    if (!closed) {
      // A timeout may still have closed the evening server-side. Re-read before
      // claiming failure, otherwise the button stays on a session that is gone.
      const refreshed = await companionStore.fetchActiveSession(userId(), activeRoleId.value)
      if (refreshed !== false && (!refreshed || refreshed.status !== 'active')) {
        ElMessage.success(t('companion.session.closed'))
        return
      }
      ElMessage.error(t('common.operationFailed'))
      return
    }
    // Her last line is a stored message now; read the conversation back rather
    // than drawing a local copy that would vanish on reload.
    const roleId = activeRoleId.value
    await Promise.all([
      companionStore.fetchConversation(userId(), roleId),
      companionStore.fetchMemories(userId(), roleId),
      companionStore.fetchSessionHistory(userId(), roleId)
    ])
    await nextTick()
    scrollToBottom()
    ElMessage.success(t('companion.session.closed'))
  } finally {
    closing.value = false
  }
}

// Capsule copy. When nothing usable is configured the capsule says so plainly
// instead of showing a model that would not answer.
const modelLabel = computed(() => {
  const channel = modelChannel.value
  if (!channel) return t('companion.modelSettings.noModel')
  if (!channel.usable) return t('companion.modelSettings.notConnected')
  return channel.modelName || channel.provider || t('companion.modelSettings.noModel')
})

const modelSubLabel = computed(() => {
  const channel = modelChannel.value
  if (!channel) return t('companion.modelSettings.clickToConfigure')
  if (!channel.usable) return t('companion.modelSettings.clickToFix')
  return channel.borrowed
    ? t('companion.modelSettings.borrowedTag')
    : t('companion.modelSettings.boundTag')
})

let channelRequest = 0
const refreshModelChannel = async () => {
  const request = ++channelRequest
  const roleId = activeRoleId.value, accountId = userId()
  modelChannel.value = null
  if (!roleId || !accountId) return
  const description = await companionStore.fetchModelChannel(accountId, roleId)
  if (request === channelRequest && roleId === activeRoleId.value && accountId === userId()) modelChannel.value = description
}

watch(activeRoleId, refreshModelChannel)

// The whisper layer asks for a real monologue the first time it is opened. One
// model call, never on load; a server without the endpoint just returns null and
// the orbit falls back to her own words.
const loadWhisper = async () => {
  const roleId = activeRoleId.value
  if (!roleId || !userId()) return null
  return companionStore.fetchInnerVoice(userId(), roleId)
}

const stageHost = ref(null)
const miniHoloHost = ref(null)
const orbitRef = ref(null)
const stageCollapsed = ref(false)
const actorStatus = ref('none')
const hasStageModel = computed(() => !!characterModelSource(activeRole.value))
const portraitSource = computed(() => hasStageModel.value ? null : characterPortrait(activeRole.value))
const portraitImages = usePortraitImages({
  getSources: () => portraitSource.value ? [portraitSource.value] : [],
  getIdentity: () => [userStore.currentUser?.id, userStore.token, companionStore.ownerEpoch, activeRoleId.value, companionStore.selectionEpoch],
  serverBase: SERVER_BASE_URL
})
// Object-form v-on captures this image generation's handler. A cached member
// handler would look up the new portrait when an old image reports a late error.
const portraitImage = computed(() => portraitImages.value.get(portraitSource.value))
const portraitUrl = computed(() => portraitImage.value?.url || null)
const portraitFailed = computed(() => portraitImage.value?.failed || false)
const motionQuery = window.matchMedia('(prefers-reduced-motion: reduce)')
let reducedMotion = motionQuery.matches
const onMotionPreference = (event) => {
  reducedMotion = event.matches
  stage?.setReducedMotion(reducedMotion)
  mini?.setReducedMotion(reducedMotion)
}
motionQuery.addEventListener('change', onMotionPreference)
let stage = null
let mini = null
let scrollFrame = 0

// ── What the stage shows ─────────────────────────────────────────────────────
// Mood and motion come from the model: the state streaming in right now, or
// else the last one stored. No report, no pose — the figure stays neutral.
const stageState = computed(() => {
  if (liveState.value) return liveState.value
  const stored = status.value
  return stored?.mood || stored?.motion ? { mood: stored.mood, motion: stored.motion } : null
})
const stageMeta = computed(() => stageReplyMeta(activeRoleId.value, messages.value.at(-1), liveState.value, activeSession.value?.id))
const moodLabel = computed(() => (stageState.value?.mood ? t(`companion.mood.${stageState.value.mood}`) : ''))

// What she is doing: her own report first, then the presence line the server
// holds for her.
const stageStatusText = computed(() =>
  liveState.value?.doing || status.value?.summary || activeRole.value?.presence || t('companion.defaultStatus')
)
const headerSubText = computed(() =>
  status.value?.summary || activeRole.value?.presence || activeRole.value?.tone || t('companion.defaultStatus')
)

// How long tonight has been going, from the session's own start time.
const now = ref(Date.now())
const clockTimer = setInterval(() => {
  now.value = Date.now()
}, 30000)
const eveningMinutes = computed(() => {
  const startedAt = activeSession.value?.startedAt
  if (!startedAt) return 0
  const ms = now.value - new Date(startedAt).getTime()
  return Number.isFinite(ms) ? Math.max(0, Math.floor(ms / 60000)) : 0
})
const eveningLines = computed(() => {
  const id = activeSession.value?.id
  return id ? messages.value.filter((m) => m.sessionId === id).length : 0
})
const eveningText = computed(() =>
  activeSession.value
    ? t('companion.stage.eveningOpen', { min: eveningMinutes.value, n: eveningLines.value })
    : t('companion.stage.eveningNotOpen')
)
const eveningShort = computed(() =>
  activeSession.value ? t('companion.stage.eveningShort', { min: eveningMinutes.value }) : '—'
)

// Memories the server reported using for the last reply, resolved to the rows
// the dossier shows. Ids it no longer finds are simply not listed.
const memoriesUsed = computed(() =>
  (lastContext.value?.memoryIds || [])
    .map((id) => memories.value.find((m) => m.id === id))
    .filter(Boolean)
)
const memoriesUsedTitle = computed(() => memoriesUsed.value.map((m) => m.content).join('\n'))

function setStageCollapsed(collapsed) {
  if (stageCollapsed.value === collapsed) return
  const active = document.activeElement
  const focusWillBeHidden = collapsed
    ? active?.closest('.role-stage')
    : active?.closest('.role-mini-badge')
  if (focusWillBeHidden) scrollEl.value?.focus({ preventScroll: true })
  const pinned = isNearBottom()
  if (collapsed) stage?.pause()
  stageCollapsed.value = collapsed
  // The stream changes height with the stage; stay on the newest line if the
  // reader was there.
  if (pinned) setTimeout(scrollToBottom, reducedMotion ? 0 : 500)
}

// Only the reader's own scrolling folds the stage away. Following the
// conversation to its newest line is not a request to hide the room — without
// this distinction the stage collapsed on load for any character with history
// and was, in practice, never seen.
let userScrollUntil = 0
let draggingScrollbar = false
function noteUserScroll() {
  userScrollUntil = performance.now() + 400
}
function onStreamPointerDown(event) {
  // A press on the stream element itself (not on a message) is the scrollbar.
  if (event.target !== scrollEl.value) return
  draggingScrollbar = true
  window.addEventListener('pointerup', () => {
    draggingScrollbar = false
    noteUserScroll()
  }, { once: true })
}

function onStreamScroll() {
  if (scrollFrame) return
  scrollFrame = requestAnimationFrame(() => {
    scrollFrame = 0
    const byReader = draggingScrollbar || performance.now() < userScrollUntil
    if (!byReader) return
    const top = scrollEl.value?.scrollTop ?? 0
    if (top <= 5) setStageCollapsed(false)
    else if (top > 45) setStageCollapsed(true)
  })
}

function expandStage() {
  setStageCollapsed(false)
}

function isNearBottom() {
  const el = scrollEl.value
  return !el || el.scrollHeight - el.scrollTop - el.clientHeight < 80
}

// ── The stream ───────────────────────────────────────────────────────────────
const sessionsById = computed(() => {
  const map = new Map()
  for (const session of sessionHistory.value) map.set(session.id, session)
  if (activeSession.value) map.set(activeSession.value.id, activeSession.value)
  return map
})

// Messages, with a divider where each evening starts and a mark where a closed
// one ends. Derived from the session each message was filed under.
const streamItems = computed(() => {
  const items = []
  let current = null
  let ended = true
  const endCurrent = () => {
    if (!ended && current != null && sessionsById.value.get(current)?.status === 'closed') {
      items.push({ type: 'end', key: `end-${current}` })
    }
    ended = true
  }
  for (const msg of messages.value) {
    // The placeholder a reply streams into: nothing to show until it has words.
    if (msg.live && !msg.content) continue
    const sessionId = msg.sessionId ?? null
    if (sessionId !== current) {
      if (sessionId != null) {
        endCurrent()
        const session = sessionsById.value.get(sessionId)
        const known = session?.sceneKey && TAVERN_SCENES.some((s) => s.key === session.sceneKey)
        const label = [
          settings.format(session?.startedAt || msg.createdAt, 'MM-DD HH:mm'),
          known ? t(`companion.sceneNames.${session.sceneKey}`) : ''
        ].filter(Boolean).join(' · ')
        items.push({ type: 'divider', key: `start-${sessionId}`, label })
        current = sessionId
        ended = false
      } else if (!msg.pending && !msg.stopped) {
        // A stored message filed under no evening: from before sessions existed.
        endCurrent()
        current = null
      } else if (sessionsById.value.get(current)?.status === 'closed') {
        // A line just sent after a closed evening: that evening ends above it.
        endCurrent()
      }
    }
    items.push({ type: 'msg', key: `m-${msg.id}`, msg, retry: false })
  }
  endCurrent()

  // A line of yours that got no answer can be sent again: one that failed
  // outright, or the last line in the stream once nothing is in flight.
  let last = null
  for (let i = items.length - 1; i >= 0; i--) {
    if (items[i].type === 'msg') {
      last = items[i]
      break
    }
  }
  for (const item of items) {
    if (item.type !== 'msg' || item.msg.senderType !== 'user' || !item.msg.clientMsgId) continue
    item.ended = item.msg.sessionId != null && item.msg.sessionId !== activeSession.value?.id
    item.retry = !!item.msg.failed || item.msg.partialId != null || (item === last && !sending.value)
  }
  return items
})

// Her opening line, shown before the evening exists.
const openingPreview = computed(() => {
  if (isLoadingRoleData.value || activeSession.value || sending.value) return ''
  return activeRole.value?.greeting || ''
})

// Sent, and not a word back yet.
const awaitingFirstWord = computed(() => {
  if (!sending.value) return false
  const last = messages.value[messages.value.length - 1]
  return !(last?.live && last.content)
})

// The newest memory fragment, newest first as the server returns them.
const latestMemory = computed(() => memories.value[0] || null)
// Her latest reply. Used as the whisper body when no model is configured to
// write an inner monologue — her own words, not something we invented.
const lastRoleReply = computed(() => {
  for (let i = messages.value.length - 1; i >= 0; i--) {
    const msg = messages.value[i]
    if (msg.senderType !== 'user' && msg.content) return msg.content
  }
  return ''
})

// Switch the dossier to an overlay drawer based on the central pane's own width,
// so collapsing or expanding nav/list columns changes inline space immediately.
const roleChatEl = ref(null)
const DOSSIER_DRAWER_WIDTH = 720
const narrow = ref(window.innerWidth <= 899)
let paneObserver = null
const syncNarrow = (w) => {
  narrow.value = w < DOSSIER_DRAWER_WIDTH
}
const onNarrowResize = () => {
  if (!roleChatEl.value) {
    narrow.value = window.innerWidth <= 899
    return
  }
  const w = roleChatEl.value.getBoundingClientRect().width
  if (Number.isFinite(w) && w > 0) syncNarrow(w)
}

const userId = () => userStore.currentUser?.id

// The stage costs a WebGL context and a shader clock. Short windows keep the
// conversation room instead — the orbit below it stays, because that is cheap.
const SHORT_WINDOW_PX = 720
const stageVisible = ref(window.innerHeight >= SHORT_WINDOW_PX)
const onViewport = () => {
  const next = window.innerHeight >= SHORT_WINDOW_PX
  if (next === stageVisible.value) return
  stageVisible.value = next
}
window.addEventListener('resize', onViewport)

let stagesAlive = true
let stagesGeneration = 0
// Missing or failed portraits remain image states; only a model needs WebGL.
function mountStages() {
  if (!stagesAlive || !stageVisible.value || !hasStageModel.value) return
  try {
  if (stageHost.value && !stage) {
    stage = mountTavernStage(stageHost.value, {
      shouldRender: () => !stageCollapsed.value,
      reducedMotion,
      onActorStatus: (value) => { actorStatus.value = value },
      requestAsset: (url) => assetRequest(url, SERVER_BASE_URL, userStore.token)
    })
    stage.setCharacter(activeRole.value)
    stage.setScene(sceneKey.value)
    // Reopening the stage restores persistent mood, never an old one-shot cue.
    stage.setState(stageState.value, { ...stageMeta.value, replay: true })
    stage.setSpeaking(speaking.value)
    stage.setWaiting(awaitingFirstWord.value)
    // Lets the stage be checked by reading it instead of looking at it.
    if (import.meta.env.DEV) window.__tavernStage = stage
  }
  if (miniHoloHost.value && !mini) {
    mini = mountTavernMini(miniHoloHost.value, { shouldRender: () => stageCollapsed.value, reducedMotion })
    mini.setCharacter(activeRole.value)
    if (import.meta.env.DEV) window.__tavernMini = mini
  }
  } catch (error) {
    teardownStages()
    throw error
  }
}

function teardownStages() {
  stagesGeneration++
  const oldStage = stage, oldMini = mini
  stage = null
  mini = null
  try { oldStage?.destroy() } catch (error) { console.warn('Stage cleanup failed', error) }
  try { oldMini?.destroy() } catch (error) { console.warn('Mini cleanup failed', error) }
  if (import.meta.env.DEV) {
    delete window.__tavernStage
    delete window.__tavernMini
  }
}

watch(() => [activeRole.value?.id, activeRole.value?.name, activeRole.value?.modelUrl, activeRole.value?.modelType, activeRole.value?.kind], () => {
  stage?.setCharacter(activeRole.value)
  mini?.setCharacter(activeRole.value)
})
// The conditional canvas hosts must exist before a model is mounted. A sync
// watcher can run before Vue queues its DOM update, so nextTick alone may still
// see the old empty-state hosts. Post-flush keeps model/portrait switches real.
watch(hasStageModel, async (hasModel) => {
  if (!stagesAlive) return
  const generation = ++stagesGeneration
  if (!hasModel) {
    teardownStages()
    actorStatus.value = 'none'
    return
  }
  await nextTick()
  if (!stagesAlive || generation !== stagesGeneration) return
  mountStages()
  stage?.setCharacter(activeRole.value)
  mini?.setCharacter(activeRole.value)
  stage?.setScene(sceneKey.value)
}, { flush: 'post' })
watch(sceneKey, (key) => stage?.setScene(key))
watch(stageState, (state) => {
  if (state) stage?.setState(state, stageMeta.value)
  else stage?.clearState()
})
watch(speaking, (value) => stage?.setSpeaking(value))
// What is really happening in the conversation: she attends while the user
// writes, and thinks while the model has not yet answered.
let listeningTimer = 0
const settleListening = () => {
  clearTimeout(listeningTimer)
  const writing = !!draft.value.trim() && !sending.value
  stage?.setListening(writing)
  // Text left sitting in the box is not someone writing to her.
  if (writing) listeningTimer = setTimeout(() => stage?.setListening(false), 4000)
}
watch(draft, settleListening)
watch(() => awaitingFirstWord.value, (value) => stage?.setWaiting(value))
watch(sending, settleListening)
watch(activeRoleId, () => stage?.hush('role-change'), { flush: 'sync' })
watch(() => activeSession.value?.id, () => stage?.hush('session-change'), { flush: 'sync' })
watch(() => interruptedStageReply(messages.value.at(-1)), (interrupted) => {
  if (interrupted) stage?.hush('reply-interrupted')
}, { flush: 'sync' })
watch(() => messages.value.length, (length) => { if (!length) stage?.hush() })

watch(() => {
  const reply = messages.value.at(-1)
  return { id: reply?.live ? reply.id : null, text: reply?.live ? reply.content : '', roleId: activeRoleId.value }
}, (reply, previous) => {
  if (!reply.id || reply.roleId !== previous?.roleId) return
  if (reply.id !== previous?.id) stage?.hush()
  const offset = reply.id === previous?.id ? previous.text.length : 0
  if (reply.text.length > offset) stage?.speak(reply.text.slice(offset), { turnId: reply.id, roleId: reply.roleId })
}, { flush: 'sync' })

watch(stageVisible, async (visible) => {
  const generation = ++stagesGeneration
  if (visible) {
    await nextTick()
    if (!stagesAlive || generation !== stagesGeneration) return
    mountStages()
  } else {
    teardownStages()
  }
})

onMounted(async () => {
  if (roleChatEl.value) {
    const initialWidth = roleChatEl.value.getBoundingClientRect().width
    if (initialWidth > 0) syncNarrow(initialWidth)
    if (typeof ResizeObserver !== 'undefined') {
      paneObserver = new ResizeObserver((entries) => {
        const w = entries[0]?.contentRect?.width
        if (Number.isFinite(w) && w > 0) syncNarrow(w)
      })
      paneObserver.observe(roleChatEl.value)
    } else {
      window.addEventListener('resize', onNarrowResize)
    }
  }
  if (!userId()) return
  const generation = stagesGeneration
  await companionStore.ensureInitialized(userId())
  if (!stagesAlive) return
  await nextTick()
  if (!stagesAlive || generation !== stagesGeneration) return
  scrollToBottom()
  if (stageVisible.value) mountStages()
  // Which model is behind this character — shown in the header capsule.
  await refreshModelChannel()
})

onUnmounted(() => {
  stagesAlive = false
  paneObserver?.disconnect()
  paneObserver = null
  window.removeEventListener('resize', onNarrowResize)
  window.removeEventListener('resize', onViewport)
  motionQuery.removeEventListener('change', onMotionPreference)
  cancelAnimationFrame(scrollFrame)
  clearTimeout(listeningTimer)
  clearInterval(clockTimer)
  clearInterval(waitTimer)
  teardownStages()
})

// Follow the conversation: a new line, a reply starting, and a reply growing.
watch(
  () => [messages.value.length, sending.value, messages.value[messages.value.length - 1]?.content?.length],
  async () => {
    await nextTick()
    scrollToBottom()
  }
)

watch(draft, async () => {
  await nextTick()
  if (!inputEl.value) return
  inputEl.value.style.height = 'auto'
  inputEl.value.style.height = `${Math.min(inputEl.value.scrollHeight, 160)}px`
})

function scrollToBottom() {
  const el = scrollEl.value
  if (el) el.scrollTop = el.scrollHeight
}

// Enter sends, Shift+Enter breaks the line, and Enter that only confirms an IME
// candidate must not send.
function onEnter(event) {
  if (event.isComposing || event.shiftKey) return
  event.preventDefault()
  send()
}

function modelErrorText(error) {
  const described = describeModelError(error)
  return described.key ? t(described.key) : described.fallback
}

// A rate-limited line can be sent again once the wait the backend asked for is
// over. The clock only re-enables the button; it never sends anything itself.
const waitNow = ref(Date.now())
let waitTimer = 0
const waitSeconds = (retryAt) => Math.max(0, Math.ceil((retryAt - waitNow.value) / 1000))
watch(() => Math.max(0, ...messages.value.map(m => m.retryAt || 0)), (until) => {
  clearInterval(waitTimer)
  waitNow.value = Date.now()
  if (until <= waitNow.value) return
  waitTimer = setInterval(() => {
    waitNow.value = Date.now()
    if (waitNow.value >= until) clearInterval(waitTimer)
  }, 1000)
}, { immediate: true })

// Send a new line, or send one again. A retry goes out under the id the line
// was first sent with, so the server answers it without filing it twice.
async function send(retryOf = null) {
  const content = retryOf ? retryOf.content : draft.value.trim()
  const roleId = activeRoleId.value
  if (!content || !roleId || sending.value) return
  if (!retryOf) draft.value = ''
  growthGain.value = null
  const before = companionStore.growth
  const room = sceneKey.value

  let reply = await companionStore.sendMessageStream(userId(), roleId, content, room, retryOf?.clientMsgId || null)
  // Only a server without the stream endpoint is sent to again — it did nothing
  // with the first request. Any other failure may already be filed.
  if (reply?.unsupported && !reply.modelError) {
    reply = await companionStore.sendMessage(userId(), roleId, content, room, reply.clientMsgId)
  }
  if (activeRoleId.value !== roleId) return
  if (reply?.stopped) {
    stage?.hush()
    return
  }
  if (reply?.modelError) {
    stage?.hush()
    return // The inline diagnostic stays with this turn, including any partial reply.
  }
  if (!reply?.roleMessage) {
    stage?.hush()
    return ElMessage.error(t('companion.session.sendFailedToast'))
  }

  await companionStore.fetchGrowth(userId(), roleId)
  const after = companionStore.growth
  if (!before || !after) return
  growthGain.value = {
    messageId: reply.roleMessage.id,
    items: ['intimacy', 'trust', 'stability', 'coGrowth']
      .map((key) => ({ key, delta: after[key] - before[key] }))
      .filter((gain) => gain.delta > 0)
  }
}

function stop() {
  stage?.hush()
  companionStore.stopStreaming()
}
</script>

<style scoped>
.role-chat {
  flex: 1;
  min-width: 0;
  height: 100%;
  display: flex;
  flex-direction: column;
  background: var(--nx-bg-chat);
  container: role-chat / inline-size;
}

.role-chat-head {
  height: var(--wb-app-height, 44px);
  min-height: var(--wb-app-height, 44px);
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 0 16px;
  background: var(--nx-surface-header);
  backdrop-filter: blur(calc(12px * var(--glass-blur-scale, 1)));
  border-bottom: 1px solid var(--nx-border-subtle);
}

.role-chat-back {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--nx-text-secondary);
  cursor: pointer;
  flex-shrink: 0;
}

.role-chat-back:hover {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

.role-chat-avatar {
  width: 28px;
  height: 28px;
  border-radius: 9999px;
  overflow: hidden;
  flex-shrink: 0;
  background: var(--nx-surface-hover);
  border: 1px solid var(--nx-border);
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--nx-text-secondary);
}

.role-chat-avatar img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.role-chat-id {
  flex: 1;
  min-width: 0;
}

.role-chat-name {
  color: var(--nx-text-strong);
  font-size: 13px;
  line-height: 17px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.role-chat-sub {
  margin-top: 0;
  color: var(--nx-text-muted);
  font-size: 11px;
  line-height: 14px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.role-mini-badge {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  box-sizing: border-box;
  height: 28px;
  max-width: 0;
  min-width: 0;
  margin-left: 0;
  padding: 0;
  overflow: hidden;
  flex-shrink: 0;
  border: 0 solid var(--nx-border-hover);
  border-radius: 9999px;
  background: var(--nx-floating-bg-solid);
  color: var(--nx-text-primary);
  font-family: inherit;
  white-space: nowrap;
  opacity: 0;
  transform: translateX(-8px) scale(0.94);
  pointer-events: none;
  cursor: pointer;
  transition:
    max-width 0.46s cubic-bezier(0.4, 0, 0.2, 1),
    padding 0.46s cubic-bezier(0.4, 0, 0.2, 1),
    opacity 0.24s ease,
    transform 0.46s cubic-bezier(0.4, 0, 0.2, 1),
    border-color 0.15s,
    background 0.15s;
}

.role-mini-badge.is-visible {
  max-width: 180px;
  margin-left: 2px;
  padding: 3px 7px 3px 4px;
  border-width: 1px;
  opacity: 1;
  transform: translateX(0) scale(1);
  pointer-events: auto;
}

.role-mini-badge.is-visible:hover {
  border-color: var(--nx-primary);
  background: var(--nx-surface-hover);
}

.role-mini-badge:focus-visible {
  outline: 1px solid var(--nx-primary);
  outline-offset: 2px;
}

.role-mini-visual {
  position: relative;
  display: inline-block;
  width: 22px;
  height: 22px;
  flex: 0 0 22px;
  border: 1px solid var(--nx-border);
  border-radius: 9999px;
  background: var(--nx-bg-rail);
}

.role-mini-canvas {
  position: absolute;
  inset: 0;
  border-radius: inherit;
  overflow: hidden;
}

.role-mini-portrait {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  border-radius: inherit;
  object-fit: cover;
  object-position: center;
}

.role-mini-radar {
  position: absolute;
  inset: -3px;
  border: 1px dashed var(--nx-outline-soft);
  border-radius: inherit;
  animation: role-mini-radar-spin 8s linear infinite;
}

.role-mini-node {
  position: absolute;
  top: -2px;
  right: -2px;
  width: 5px;
  height: 5px;
  border-radius: 9999px;
  background: #ffffff;
  box-shadow: 0 0 7px rgba(255, 255, 255, 0.7);
  animation: role-mini-node-pulse 1.8s ease-in-out infinite;
}

.role-mini-copy {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 10.5px;
  font-weight: 500;
}

.role-mini-value {
  color: var(--nx-text-muted);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 9.5px;
  font-weight: 400;
}

.role-mini-expand {
  color: var(--nx-text-secondary);
  font-size: 14px;
}

@keyframes role-mini-radar-spin {
  to { transform: rotate(360deg); }
}

@keyframes role-mini-node-pulse {
  0%, 100% { opacity: 0.45; transform: scale(0.8); }
  50% { opacity: 1; transform: scale(1.25); }
}

.role-chat-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.role-chat-tool {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 10px;
  border-radius: 6px;
  border: 1px solid var(--nx-border-subtle);
  background: var(--nx-surface);
  color: var(--nx-text-secondary);
  font-family: inherit;
  font-size: 12px;
  white-space: nowrap;
  cursor: pointer;
  flex-shrink: 0;
  transition: background 0.15s, color 0.15s, border-color 0.15s;
}

.role-chat-tool:hover:not(:disabled),
.role-chat-tool.is-active {
  background: var(--nx-surface-hover);
  border-color: var(--nx-border-hover);
  color: var(--nx-text-strong);
}

.role-chat-tool:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.role-chat-tool:focus-visible {
  outline: 1px solid var(--nx-primary);
  outline-offset: 2px;
}

.role-chat-tool .material-symbols-outlined {
  font-size: 15px;
  flex-shrink: 0;
}

.role-tools-note {
  margin: 0;
  padding: 6px 16px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--nx-text-muted);
  background: var(--nx-surface-header);
  border-bottom: 1px solid var(--nx-border-subtle);
  overflow-wrap: anywhere;
}

@container role-chat (max-width: 560px) {
  .role-chat-tool {
    padding: 0 7px;
  }

  .role-chat-tool-label {
    display: none;
  }
}

/* Model capsule: the engine behind this character, plus a way into its
   settings. Two lines, like the design export, so the model name and its role
   both fit without a tooltip. */
.role-model-capsule {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 8px;
  border-radius: 6px;
  border: 1px solid var(--nx-border);
  background: var(--nx-surface);
  color: var(--nx-text-primary);
  font-family: inherit;
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s;
  max-width: 220px;
}

.role-model-capsule:hover {
  border-color: var(--nx-border-hover);
  background: var(--nx-surface-hover);
}

.role-model-icon {
  font-size: 16px;
  color: var(--nx-text-strong);
  flex-shrink: 0;
  transition: transform 0.2s;
}

.role-model-capsule:hover .role-model-icon {
  transform: rotate(45deg);
}

.role-model-text {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  line-height: 1.2;
  min-width: 0;
}

.role-model-name {
  max-width: 150px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 11px;
  font-weight: 600;
  color: var(--nx-text-strong);
}

.role-model-sub {
  max-width: 150px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 9px;
  color: var(--nx-text-muted);
}

.role-model-chevron {
  font-size: 15px;
  color: var(--nx-text-muted);
  flex-shrink: 0;
}

.role-model-capsule:hover .role-model-chevron {
  color: var(--nx-text-strong);
}

@container role-chat (max-width: 780px) {
  .role-model-text {
    display: none;
  }

  .role-model-capsule {
    max-width: none;
    padding: 0 6px;
  }
}

/* The way out to the other canvas is a labelled button, not a hidden icon:
   the two canvases look alike, so leaving one must be obvious. */
.role-chat-switch {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 8px;
  border-radius: 6px;
  border: 1px solid var(--nx-border);
  background: var(--nx-surface);
  color: var(--nx-text-secondary);
  font-family: inherit;
  font-size: 11.5px;
  cursor: pointer;
  transition: background 0.15s, color 0.15s, border-color 0.15s;
}

.role-chat-switch:hover {
  background: var(--nx-surface-hover);
  border-color: var(--nx-border-hover);
  color: var(--nx-text-strong);
}

.role-chat-switch .material-symbols-outlined {
  font-size: 15px;
}

@container role-chat (max-width: 640px) {
  .role-chat-switch span:last-child {
    display: none;
  }
}

.role-chat-icon {
  width: 28px;
  height: 28px;
  display: flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--nx-text-muted);
  cursor: pointer;
}

.role-chat-icon:hover,
.role-chat-icon.is-on {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

.role-chat-icon .material-symbols-outlined {
  font-size: 18px;
}

.role-stage {
  flex-shrink: 0;
  display: flex;
  justify-content: center;
  box-sizing: border-box;
  width: 100%;
  max-height: 324px;
  padding: 12px 20px;
  overflow: hidden;
  opacity: 1;
  transform: scale(1);
  transform-origin: top center;
  transition:
    max-height 0.48s cubic-bezier(0.4, 0, 0.2, 1),
    padding 0.48s cubic-bezier(0.4, 0, 0.2, 1),
    opacity 0.28s ease,
    transform 0.48s cubic-bezier(0.4, 0, 0.2, 1);
}

.role-stage.is-collapsed {
  max-height: 0;
  padding-top: 0;
  padding-bottom: 0;
  opacity: 0;
  transform: scale(0.96);
  pointer-events: none;
}

.role-stage-frame {
  position: relative;
  width: 100%;
  max-width: 840px;
  height: clamp(236px, 30vh, 300px);
  flex-shrink: 0;
  overflow: hidden;
  border: 1px solid rgba(68, 71, 72, 0.32);
  border-radius: 10px;
  background: rgba(14, 14, 17, 0.68);
}

.role-stage-glow {
  position: absolute;
  top: -48px;
  left: 24%;
  transform: translateX(-50%);
  width: 288px;
  height: 64px;
  border-radius: 9999px;
  background: rgba(255, 255, 255, 0.1);
  filter: blur(24px);
  pointer-events: none;
}

.role-stage-canvas {
  position: absolute;
  top: 0;
  bottom: 0;
  left: 0;
  z-index: 1;
  width: 58%;
  /* The room fades out toward the text beside it instead of ending on an edge. */
  -webkit-mask-image: linear-gradient(to right, #000 78%, transparent);
  mask-image: linear-gradient(to right, #000 78%, transparent);
}

.role-stage-portrait {
  position: absolute;
  inset: 0;
  z-index: 1;
  width: 100%;
  height: 100%;
  object-fit: contain;
  object-position: center;
}

.role-stage-empty {
  position: absolute;
  inset: 0;
  z-index: 1;
  padding: 48px 16px 16px;
}

.role-stage-corner {
  position: absolute;
  z-index: 4;
  width: 11px;
  height: 11px;
  border-color: rgba(228, 225, 230, 0.52);
  border-style: solid;
  pointer-events: none;
}

.role-stage-corner.is-tl {
  top: 8px;
  left: 8px;
  border-width: 1px 0 0 1px;
}

.role-stage-corner.is-tr {
  top: 8px;
  right: 8px;
  border-width: 1px 1px 0 0;
}

.role-stage-corner.is-bl {
  bottom: 8px;
  left: 8px;
  border-width: 0 0 1px 1px;
}

.role-stage-corner.is-br {
  right: 8px;
  bottom: 8px;
  border-width: 0 1px 1px 0;
}

.role-stage-sync,
.role-stage-mesh {
  position: absolute;
  left: 16px;
  z-index: 3;
  display: flex;
  align-items: center;
  gap: 6px;
  color: rgba(196, 199, 200, 0.82);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  pointer-events: none;
}

.role-stage-sync {
  top: 15px;
  font-size: 9px;
}

.role-stage-sync-code {
  color: rgba(142, 145, 146, 0.66);
  font-size: 8px;
  letter-spacing: 0.06em;
}

.role-stage-live-dot {
  display: inline-block;
  width: 5px;
  height: 5px;
  flex-shrink: 0;
  border-radius: 9999px;
  background: var(--rc-stage-dot, #1d1d1f);
  /* Dim and still until there is something live to mark. */
  opacity: 0.32;
}

.role-stage-live-dot.is-on {
  opacity: 1;
  box-shadow: 0 0 6px var(--rc-stage-dot-glow, rgba(0, 122, 255, 0.45));
  animation: role-mini-node-pulse 1.8s ease-in-out infinite;
}

.role-stage-collapse {
  position: absolute;
  top: 10px;
  right: 12px;
  z-index: 5;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 27px;
  padding: 0 10px;
  border: none;
  border-radius: 9999px;
  background: var(--rc-stage-chip, rgba(255, 255, 255, 0.86));
  color: var(--rc-text-primary, #1d1d1f);
  font-family: inherit;
  font-size: 11px;
  cursor: pointer;
  transition: background 0.15s, color 0.15s, box-shadow 0.15s;
}

.role-stage-collapse:hover {
  background: var(--rc-stage-chip-hover, #ffffff);
}

.role-stage-collapse:focus-visible {
  outline: none;
  box-shadow: var(--rc-focus-ring, 0 0 0 3px rgba(0, 122, 255, 0.22));
}

.role-stage-collapse .material-symbols-outlined {
  font-size: 14px;
}

.role-stage-detail {
  position: absolute;
  top: 48px;
  right: 16px;
  bottom: 14px;
  z-index: 3;
  display: flex;
  flex-direction: column;
  width: 40%;
  min-width: 0;
}

.role-stage-memory {
  display: inline-flex;
  align-items: center;
  align-self: flex-start;
  gap: 4px;
  margin: -4px 0 8px;
  padding: 3px 9px 3px 7px;
  border: none;
  border-radius: 9999px;
  background: var(--rc-stage-chip, rgba(255, 255, 255, 0.86));
  color: var(--rc-text-secondary, #86868b);
  font-family: inherit;
  font-size: 11px;
  line-height: 1.5;
  cursor: pointer;
  transition: background 0.15s, color 0.15s, box-shadow 0.15s;
}

.role-stage-memory:hover {
  background: var(--rc-stage-chip-hover, #ffffff);
  color: var(--rc-text-primary, #1d1d1f);
}

.role-stage-memory:focus-visible {
  outline: none;
  box-shadow: var(--rc-focus-ring, 0 0 0 3px rgba(0, 122, 255, 0.22));
}

.role-stage-memory .material-symbols-outlined {
  font-size: 12px;
}

.role-stage-kicker {
  color: var(--rc-text-secondary, #86868b);
  font-family: inherit;
  font-size: 10px;
  letter-spacing: 0.04em;
}

/* Batch 5: unified 5-page macOS palette & tonal surfaces for RoleChatView */
.role-chat {
  --rc-chrome: var(--nx-bg);
  --rc-canvas: var(--nx-bg-chat);
  --rc-surface: var(--nx-surface-raised);
  --rc-surface-hover: var(--nx-surface-hover);
  --rc-text-primary: var(--nx-text-primary);
  --rc-text-secondary: var(--nx-text-secondary);
  --rc-accent: var(--nx-accent);
  --rc-own-bg: var(--tg-message-out);
  --rc-own-fg: var(--tg-message-out-text);
  --rc-send-bg: var(--nx-primary);
  --rc-send-fg: var(--nx-on-primary);
  --rc-send-hover: var(--nx-primary-hover);
  --rc-stage-bg: var(--nx-surface-raised);
  --rc-stage-chip: var(--nx-floating-bg);
  --rc-stage-chip-hover: var(--nx-surface-hover);
  --rc-stage-dot: var(--nx-text-primary);
  --rc-stage-dot-glow: var(--nx-focus-glow);
  --rc-focus-ring: 0 0 0 3px var(--nx-focus-glow);
  background: var(--rc-canvas);
  color: var(--rc-text-primary);
  font-family: -apple-system, BlinkMacSystemFont, 'SF Pro Text', 'PingFang SC', 'Helvetica Neue', sans-serif;
}

.role-chat .role-chat-head {
  background: var(--rc-canvas);
  border-bottom: none;
}

.role-chat .role-chat-avatar {
  border: none;
  background: var(--rc-surface);
}

.role-chat .role-mini-badge,
.role-chat .role-mini-visual {
  border: none;
}

.role-chat .role-mini-badge.is-visible {
  border-width: 0;
  background: var(--rc-surface);
}

.role-chat .role-mini-badge.is-visible:hover {
  background: var(--rc-surface-hover);
}

.role-chat .role-chat-tool {
  border: none;
  border-radius: 10px;
  background: transparent;
  color: var(--rc-text-secondary);
}

.role-chat .role-chat-tool:hover:not(:disabled),
.role-chat .role-chat-tool.is-active {
  background: var(--rc-surface);
  color: var(--rc-text-primary);
}

.role-chat .role-tools-note {
  border-bottom: none;
  background: var(--rc-surface);
  color: var(--rc-text-secondary);
}

.role-chat .role-model-capsule {
  border: none;
  border-radius: 12px;
  background: var(--rc-surface);
  color: var(--rc-text-primary);
}

.role-chat .role-model-capsule:hover {
  background: var(--rc-surface-hover);
}

.role-chat .role-chat-switch {
  border: none;
  border-radius: 10px;
  background: var(--rc-surface);
  color: var(--rc-text-primary);
}

.role-chat .role-chat-switch:hover {
  background: var(--rc-surface-hover);
}

.role-chat .role-stage-frame {
  border: none;
  border-radius: 16px;
  background: var(--rc-stage-bg);
}

.role-chat .role-stage-metric {
  border: none;
  border-radius: 10px;
  background: var(--rc-stage-chip);
}

.role-chat .role-stage-metric span {
  color: var(--rc-text-secondary);
}

.role-chat .role-stage-metric strong {
  color: var(--rc-text-primary);
}

.role-chat .role-mini-value,
.role-chat .role-model-sub,
.role-chat .role-stage-sync,
.role-chat .role-stage-mesh {
  font-family: inherit;
  font-variant-numeric: tabular-nums;
}

.role-chat .role-tag {
  border: none;
  border-radius: 8px;
  background: var(--rc-surface);
  color: var(--rc-text-secondary);
}

.role-chat .role-msg.is-user .role-bubble {
  background: var(--rc-own-bg);
  color: var(--rc-own-fg);
  border: none;
  border-radius: 16px;
}

.role-chat .role-msg.is-role .role-bubble {
  background: var(--rc-surface);
  color: var(--rc-text-primary);
  border: none;
  border-radius: 16px;
}

.role-chat .role-composer-box {
  background: var(--rc-surface);
  border: none;
  border-radius: 16px;
  box-shadow: none;
}

.role-chat .role-composer-box:hover {
  background: var(--rc-surface-hover);
  box-shadow: none;
}

.role-chat .role-composer-box:focus-within {
  background: var(--rc-surface);
  box-shadow: var(--rc-focus-ring);
}

.role-chat .role-send {
  background: var(--rc-send-bg);
  color: var(--rc-send-fg);
  border: none;
  border-radius: 12px;
  box-shadow: none;
}

.role-chat .role-send:hover:not(:disabled) {
  background: var(--rc-send-hover);
}

.role-chat .role-send.is-stop {
  background: var(--rc-surface-hover);
  color: var(--rc-text-primary);
  box-shadow: none;
}

.role-chat .role-send.is-stop:hover {
  background: var(--rc-surface);
  box-shadow: none;
}

.role-chat .role-mini-badge:focus-visible,
.role-chat .role-chat-tool:focus-visible,
.role-chat .role-model-capsule:focus-visible,
.role-chat .role-chat-switch:focus-visible,
.role-chat .role-chat-icon:focus-visible,
.role-chat .role-chat-back:focus-visible,
.role-chat .role-send:focus-visible {
  outline: none;
  box-shadow: var(--rc-focus-ring);
}

.role-stage-title {
  margin-top: 4px;
  overflow: hidden;
  color: #ffffff;
  font-size: 14px;
  font-weight: 500;
  line-height: 1.35;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.role-stage-summary {
  display: -webkit-box;
  margin: 7px 0 10px;
  overflow: hidden;
  color: rgba(196, 199, 200, 0.82);
  font-size: 12px;
  line-height: 1.55;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
}

.role-stage-metrics {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 6px;
  margin-top: auto;
}

.role-stage-metric {
  min-width: 0;
  padding: 7px 8px;
  border: 1px solid rgba(68, 71, 72, 0.3);
  border-radius: 6px;
  background: rgba(27, 27, 30, 0.72);
}

.role-stage-metric span {
  display: block;
  overflow: hidden;
  color: rgba(142, 145, 146, 0.75);
  font-size: 9px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.role-stage-metric strong {
  display: block;
  margin-top: 4px;
  overflow: hidden;
  color: #e4e1e6;
  font-size: 12px;
  font-weight: 500;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.role-stage-mesh {
  bottom: 12px;
  font-size: 8.5px;
  letter-spacing: 0.04em;
}

@container role-chat (max-width: 780px) {
  .role-mini-copy,
  .role-stage-detail,
  .role-stage-sync-code {
    display: none;
  }

  .role-stage-canvas {
    width: 100%;
    -webkit-mask-image: none;
    mask-image: none;
  }
}

.role-chat-body {
  flex: 1;
  min-height: 0;
  display: flex;
  position: relative;
}

.role-chat-scrim {
  display: none;
}

.role-chat-main {
  position: relative;
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.role-chat-stream {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 16px 24px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  background: var(--rc-canvas);
}

.role-chat-stream::-webkit-scrollbar {
  width: 6px;
}

.role-chat-stream::-webkit-scrollbar-thumb {
  background: #353438;
  border-radius: 9999px;
}

/* Scene anchor: the room, stated once. Hairlines either side, like the design
   export's "SCENE //" divider. */
.role-scene-anchor {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 12px;
  margin: 4px 0 2px;
  flex-shrink: 0;
}

.role-scene-rule {
  height: 1px;
  width: 64px;
  background: rgba(68, 71, 72, 0.35);
  flex-shrink: 0;
}

.role-scene-text {
  color: var(--nx-text-muted);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 10.5px;
  letter-spacing: 0.08em;
  text-align: center;
  line-height: 1.5;
}

/* Scene switch bar above the composer. */
.role-scene-bar {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  padding: 0 2px 6px;
}

.role-scene-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border: none;
  border-radius: 4px;
  background: transparent;
  color: var(--nx-text-secondary);
  font-family: inherit;
  font-size: 11px;
  cursor: pointer;
  transition: color 0.15s, background 0.15s;
}

.role-scene-btn:hover {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

.role-scene-btn .material-symbols-outlined {
  font-size: 14px;
  color: var(--nx-text-strong);
}

.role-scene-caret {
  font-size: 13px !important;
  color: var(--nx-text-muted) !important;
}

/* Closing the evening. Quiet, not a red "delete" button: ending a visit is a
   normal thing to do, not a destructive one. */
.role-close-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-left: auto;
  padding: 2px 8px;
  border: 1px solid var(--nx-border);
  border-radius: 4px;
  background: transparent;
  color: var(--nx-text-muted);
  font-family: inherit;
  font-size: 11px;
  cursor: pointer;
  transition: color 0.15s, border-color 0.15s;
}

.role-close-btn:hover:not(:disabled) {
  color: var(--nx-text-strong);
  border-color: var(--nx-border-hover);
}

.role-close-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.role-close-btn .material-symbols-outlined {
  font-size: 14px;
}

.role-scene-menu {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 6px;
  margin-bottom: 6px;
  border-radius: 10px;
  background: var(--nx-popover-bg);
  border: 1px solid var(--nx-border);
  box-shadow: var(--nx-shadow-md);
}

.role-scene-option {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 8px 10px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  cursor: pointer;
  text-align: left;
  font-family: inherit;
  transition: background 0.15s, border-color 0.15s;
}

.role-scene-option:hover {
  background: var(--nx-surface-hover);
}

.role-scene-option.is-active {
  background: var(--nx-surface-active);
  border-color: var(--nx-border-hover);
}

.role-scene-option > .material-symbols-outlined {
  font-size: 16px;
  color: var(--nx-text-secondary);
  margin-top: 1px;
  flex-shrink: 0;
}

.role-scene-option.is-active > .material-symbols-outlined {
  color: var(--nx-text-strong);
}

.role-scene-option-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  flex: 1;
}

.role-scene-option-name {
  color: var(--nx-text-primary);
  font-size: 12.5px;
  font-weight: 500;
}

.role-scene-option.is-active .role-scene-option-name {
  color: var(--nx-text-strong);
}

.role-scene-option-desc {
  color: var(--nx-text-muted);
  font-size: 11px;
  line-height: 1.45;
}

.role-scene-check {
  font-size: 15px !important;
  color: var(--nx-text-strong) !important;
  flex-shrink: 0;
  margin-top: 1px;
}

.role-scene-fold-enter-active,
.role-scene-fold-leave-active {
  transition: opacity 0.18s ease, transform 0.18s ease;
}

.role-scene-fold-enter-from,
.role-scene-fold-leave-to {
  opacity: 0;
  transform: translateY(4px);
}

/* Loading a conversation: a spinner and a word, centred where the first
   message would be. Never a blank room with no explanation. */
.role-loading {
  margin: auto;
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--nx-text-muted);
  font-size: 12.5px;
}

.role-chat-empty {
  margin: auto;
  color: var(--nx-text-subtle);
  font-size: 12px;
  text-align: center;
}

.role-msg {
  display: flex;
  flex-direction: column;
  gap: 4px;
  max-width: 76%;
}

.role-msg.is-user {
  align-items: flex-end;
}

.role-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  padding: 0 4px;
  color: var(--nx-text-subtle);
  font-family: ui-monospace, 'SF Mono', Menlo, monospace;
  font-size: 11px;
}

.role-gain {
  padding: 0 6px;
  border-radius: 4px;
  background: var(--nx-surface);
  border: 1px solid var(--nx-border-subtle);
  color: var(--nx-text-primary);
}

.role-typing {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--nx-text-muted);
  font-size: 12px;
}

.role-typing .material-symbols-outlined {
  font-size: 15px;
  color: var(--nx-text-strong);
  animation: role-spin 0.9s linear infinite;
}

@keyframes role-spin {
  to { transform: rotate(360deg); }
}

.role-msg.is-user {
  align-self: flex-end;
}

.role-msg.is-role {
  align-self: flex-start;
}

.role-bubble {
  padding: 9px 12px;
  border-radius: 10px;
  border: 1px solid var(--nx-border);
}

.is-user .role-bubble {
  background: var(--nx-surface-hover);
}

.is-role .role-bubble {
  background: var(--nx-surface);
}

.role-text {
  margin: 0;
  color: var(--nx-text-primary);
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
}

/* What she does, as opposed to what she says. */
.role-narr {
  color: var(--nx-text-muted);
  font-style: italic;
}

.role-msg.is-preview .role-bubble {
  border-style: dashed;
}

.role-model-error {
  color: var(--nx-danger);
  overflow-wrap: anywhere;
}

.role-msg.is-failed .role-bubble {
  border-color: var(--nx-border-hover);
  border-style: dashed;
  opacity: 0.72;
}

.role-mood {
  padding: 0 6px;
  border-radius: 4px;
  border: 1px solid var(--nx-border-subtle);
  color: var(--nx-text-secondary);
}

.role-retry {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 0 6px;
  border: 1px solid var(--nx-border-hover);
  border-radius: 4px;
  background: transparent;
  color: var(--nx-text-primary);
  font-family: inherit;
  font-size: 11px;
  line-height: 1.6;
  cursor: pointer;
}

.role-retry:hover:not(:disabled) {
  border-color: var(--nx-primary);
  color: var(--nx-text-strong);
}

.role-retry:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

.role-retry:focus-visible {
  outline: 1px solid var(--nx-primary);
  outline-offset: 2px;
}

.role-retry .material-symbols-outlined {
  font-size: 12px;
}

.role-session-divider {
  display: flex;
  align-items: center;
  align-self: stretch;
  gap: 12px;
  margin: 10px 0 2px;
}

.role-session-rule {
  flex: 1;
  height: 1px;
  background: var(--nx-border);
}

.role-session-label {
  flex-shrink: 0;
  color: var(--nx-text-subtle);
  font-family: ui-monospace, 'SF Mono', Menlo, monospace;
  font-size: 10.5px;
  letter-spacing: 0.04em;
}

.role-session-end {
  align-self: center;
  margin: 2px 0 6px;
  color: var(--nx-text-subtle);
  font-size: 11px;
}

.role-tag {
  display: inline-block;
  margin-top: 8px;
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--nx-surface);
  border: 1px solid var(--nx-border-subtle);
  color: var(--nx-text-muted);
  font-size: 10px;
}






.role-composer {
  flex-shrink: 0;
  padding: 0 24px 14px;
  background: var(--rc-canvas);
}

.role-composer-box {
  display: flex;
  align-items: flex-end;
  gap: 8px;
  padding: 6px 6px 6px 16px;
  border-radius: 22px;
  /* The stage shows through behind the composer, so the fill stays a
     little translucent instead of taking the solid field colour. */
  background: var(--nx-floating-bg);
  box-shadow: 0 0 0 1px var(--field-ring) inset;
  transition: box-shadow var(--field-ease);
}

.role-composer-box:hover {
  box-shadow: 0 0 0 1px var(--field-ring-hover) inset;
}

.role-composer-box:focus-within {
  box-shadow: 0 0 0 1px var(--field-ring-focus) inset;
}

.role-input-area {
  flex: 1;
  min-width: 0;
  min-height: 32px;
  max-height: 160px;
  padding: 6px 0;
  border: none;
  background: transparent;
  color: var(--field-text);
  caret-color: var(--field-caret);
  font-family: inherit;
  font-size: 13.5px;
  line-height: 20px;
  resize: none;
  outline: none;
}

.role-input-area::placeholder {
  color: var(--field-placeholder);
}

.role-send {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: var(--field-btn);
  height: var(--field-btn);
  padding: 0;
  border: none;
  border-radius: 50%;
  background: var(--nx-primary);
  color: var(--nx-on-primary);
  cursor: pointer;
  transition: background-color var(--field-ease), color var(--field-ease), box-shadow var(--field-ease);
}

.role-send:hover:not(:disabled) {
  background: var(--nx-primary-hover);
}

.role-send:disabled {
  background: var(--nx-primary-disabled-bg);
  color: var(--nx-primary-disabled-fg);
  cursor: not-allowed;
}

.role-send:focus-visible {
  outline: 2px solid var(--nx-primary);
  outline-offset: 2px;
}

.role-send.is-stop {
  background: transparent;
  box-shadow: 0 0 0 1px var(--nx-border-hover) inset;
  color: var(--nx-text-strong);
}

.role-send.is-stop:hover {
  background: transparent;
  box-shadow: 0 0 0 1px var(--nx-primary) inset;
}

.role-send .material-symbols-outlined {
  font-size: 18px;
}

@media (max-width: 768px), (pointer: coarse) {
  .role-composer-box {
    border-radius: 28px;
  }

  .role-input-area {
    min-height: 44px;
    padding: 10px 0;
    font-size: 16px;
    line-height: 24px;
  }

  .role-send {
    width: 44px;
    height: 44px;
  }
}

.role-chat.is-narrow .role-stage {
  padding-left: 14px;
  padding-right: 14px;
}

.role-chat.is-narrow .role-chat-scrim {
  display: block;
  position: absolute;
  inset: 0;
  z-index: 19;
  background: var(--nx-scrim);
}

.role-chat.is-narrow .role-chat-body :deep(.dossier) {
  position: absolute;
  right: 0;
  top: 0;
  bottom: 0;
  width: min(300px, 86%);
  max-width: 320px;
  z-index: 20;
  box-shadow: var(--nx-shadow-lg);
}

.role-chat.is-narrow .role-msg {
  max-width: 88%;
}

.role-chat.is-narrow .role-chat-stream,
.role-chat.is-narrow .role-composer {
  padding-left: 14px;
  padding-right: 14px;
}

@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
  .role-chat {
    min-height: 0;
    overflow-y: auto;
    overflow-x: hidden;
    overscroll-behavior: contain;
  }

  .role-chat-head {
    height: auto;
    min-height: 56px;
    flex-wrap: wrap;
    gap: 6px;
    padding: 6px 8px;
  }

  .role-chat-actions {
    flex: 1 1 100%;
    flex-wrap: wrap;
    justify-content: flex-end;
    gap: 4px;
  }

  .role-chat-back,
  .role-chat-tool,
  .role-chat-switch,
  .role-chat-icon,
  .role-model-capsule {
    min-width: 44px;
    min-height: 44px;
  }

  .role-chat-body {
    flex: 1 0 280px;
  }

  .role-chat-main {
    min-height: 0;
  }

  .role-chat-stream {
    padding: 12px 8px;
    overflow-x: hidden;
  }

  .role-composer {
    padding: 0 8px 8px;
  }

  .role-input-area {
    max-height: min(160px, calc(var(--app-height) * 0.25));
  }

  .role-scene-bar {
    flex-wrap: wrap;
    gap: 6px;
  }

  .role-scene-btn,
  .role-close-btn,
  .role-scene-option {
    min-height: 44px;
    max-width: 100%;
  }

  .role-scene-btn {
    min-width: 0;
    height: auto;
  }

  .role-scene-btn span:not(.material-symbols-outlined) {
    min-width: 0;
    white-space: normal;
  }

  .role-scene-menu {
    max-height: min(240px, calc(var(--app-height) * 0.4));
    overflow-y: auto;
  }
}

@media (prefers-reduced-motion: reduce) {
  .role-stage,
  .role-mini-badge,
  .role-composer-box,
  .role-send {
    transition: none;
  }

  .role-mini-radar,
  .role-mini-node,
  .role-stage-live-dot {
    animation: none;
  }
}
</style>
