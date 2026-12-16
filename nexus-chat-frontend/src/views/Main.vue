<template>
  <div
    ref="layoutRoot"
    class="main-layout workbench-layout workbench-theme"
    :class="{
      'module-shell': activeView !== 'ai',
      'wb-mobile': isMobile,
      'wb-list-collapsed': !isMobile && listCollapsed
    }"
  >
    <!-- Only the visual shell is shared. Route and chat state still own the content. -->
    <TopBar class="workbench-app-bar" @open-command="openPalette" @open-new-chat="handleOpenNewChat" />
    <NavRail class="panel-nav" />
    <div class="shell-column">
      <div class="shell-panes">
        <LeftPanel
          class="panel-left"
          :inert="isMobile && mobileMiddleVisible"
          :aria-hidden="isMobile && mobileMiddleVisible || undefined"
        />
        <RoleChatView
          v-if="activeView === 'companion' && companionStore.activeRole"
          class="panel-middle"
          :class="{ 'mobile-active': mobileMiddleVisible }"
          :inert="isMobile && !mobileMiddleVisible"
          :aria-hidden="isMobile && !mobileMiddleVisible || undefined"
          @back="closeRoleChat"
          @go-ai="openAiAssistant"
          @mood="tavernMood = $event"
        />
        <div
          v-else-if="activeView === 'companion'"
          class="panel-middle flex flex-col items-center justify-center gap-3 text-on-surface-variant"
          role="status"
        >
          <span class="material-symbols-outlined text-[32px]" aria-hidden="true">chat_bubble_outline</span>
          <p>{{ $t('chat.selectChat') }}</p>
        </div>
        <MiddlePanel
          v-else
          ref="middlePanel"
          class="panel-middle"
          :class="{ 'mobile-active': mobileMiddleVisible }"
          :inert="isMobile && !mobileMiddleVisible"
          :aria-hidden="isMobile && !mobileMiddleVisible || undefined"
          v-model:welcome-draft="welcomeDraft"
          :welcome-busy="welcomeBusy || agentStore.streaming || agentStore.switching"
          :welcome-error="welcomeError"
          :handoff-busy="handoffBusy"
          @open-new-chat="handleOpenNewChat"
          @submit-ai-prompt="sendWelcomePrompt"
          @open-ai="openAiAssistant"
          @handoff-to-workbench="handleChatAiHandoff"
        />
        <RightPanel class="panel-right" :class="{ 'collapsed': !showRightPanel || isAiChat }" />
      </div>
    </div>

    <!-- Desktop pet. v-if, not v-show: turning it off must release the WebGL
         context and the loaded VRM, not just hide them. -->
    <CompanionAvatar3D
      v-if="settings.ready && userStore.isLoggedIn && String(companionStore.rolesOwnerId) === String(userStore.currentUser.id) && settings.petVisible && activeView !== 'companion'"
      :active-role="companionStore.activeRole"
      :status="companionStore.status"
      :growth="companionStore.growth"
      :mood="tavernMood"
      @open="openRoleChat"
    />

    <!-- Prism c5: ⌘K command palette (global, overlays whatever is beneath). -->
    <CommandPalette v-model="paletteOpen" @action="handlePaletteAction" />

    <!-- Creator's Eye: fullscreen transition played when entering the AI section -->
    <TavernEntrance :sound-enabled="settings.soundEnabled" />

    <!-- Mobile overlay for right panel -->
    <div
      v-if="isMobile && showRightPanel && !isAiChat"
      class="mobile-overlay"
      @click="toggleRightPanel"
    ></div>

    <!-- Call components -->
    <IncomingCallModal />
    <OutgoingCallModal />
    <CallView />
    <CallEndModal />
  </div>
</template>

<script setup>
import { ref, inject, provide, nextTick, onMounted, onUnmounted, computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { mainLocation, readMainState, goBackToMain, hasBlockingOverlay, createNavigationIntent } from '@/router/navigation'
import { resolveHandoffTargets, shouldCancelHandoffOnNavigation } from '@/components/chat/chatAi.mjs'
import NavRail from '@/components/layout/NavRail.vue'
import TopBar from '@/components/layout/TopBar.vue'
import '@/styles/workbench-reference.css'
import LeftPanel from '@/components/layout/LeftPanel.vue'
import MiddlePanel from '@/components/layout/MiddlePanel.vue'
import RightPanel from '@/components/layout/RightPanel.vue'
import IncomingCallModal from '@/components/call/IncomingCallModal.vue'
import OutgoingCallModal from '@/components/call/OutgoingCallModal.vue'
import CallView from '@/components/call/CallView.vue'
import CallEndModal from '@/components/call/CallEndModal.vue'
import CompanionAvatar3D from '@/components/companion/CompanionAvatar3D.vue'
import RoleChatView from '@/views/companion/RoleChatView.vue'
import CommandPalette from '@/components/layout/CommandPalette.vue'
import TavernEntrance from '@/components/warp/TavernEntrance.vue'
import { useTavernEntrance, ENTRANCE_PHASE } from '@/composables/useTavernEntrance'
import { useUserStore } from '@/stores/user'
import { useContactStore } from '@/stores/contact'
import { useChatStore } from '@/stores/chat'
import { useMessageStore } from '@/stores/message'
import { useCallStore, CallStatus } from '@/stores/call'
import { useCompanionStore } from '@/stores/companion'
import { useSettingsStore } from '@/stores/settings'
import { AI_ASSISTANT_CHAT_ID, useAgentStore } from '@/stores/agent'
import { useAgentWorkspaceStore } from '@/stores/agentWorkspace'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import websocket from '@/services/websocket'
import syncService from '@/services/syncService'

const userStore = useUserStore()
const contactStore = useContactStore()
const chatStore = useChatStore()
const messageStore = useMessageStore()
const callStore = useCallStore()
const companionStore = useCompanionStore()
const settings = useSettingsStore()
const agentStore = useAgentStore()
const middlePanel = ref(null)
const tavernEntrance = useTavernEntrance()
const { t } = useI18n()
const route = useRoute()
const router = useRouter()
let mainAlive = true
const navigationIntent = createNavigationIntent()
const middlePanelRef = middlePanel
const handoffBusy = ref(false)
let handoffRequest = 0
let handoffDestination = null
let handoffSessionId = null
let handoffTransitionTicket = null
let handoffStartPath = null
let handoffStartChatId = null
const resetHandoffState = () => {
  handoffRequest++
  handoffDestination = null
  handoffSessionId = null
  handoffTransitionTicket = null
  handoffStartPath = null
  handoffStartChatId = null
  handoffBusy.value = false
}
onUnmounted(() => {
  mainAlive = false
  resetHandoffState()
  navigationIntent.invalidate()
})
// The existing /main route carries its module; a remount must not reset it.
const activeView = computed(() => readMainState(route.query).view)
const width = ref(window.innerWidth)
// App is authoritative in production; isolated mounts still need a real viewport fallback.
const readPhoneViewport = () => window.innerWidth <= 768 || Boolean(window.matchMedia?.('(max-width: 1024px) and (max-height: 480px) and (pointer: coarse)')?.matches)
const fallbackMobile = ref(readPhoneViewport())
const isMobile = inject('isMobile', fallbackMobile)
const handleResize = () => {
  width.value = window.innerWidth
  fallbackMobile.value = readPhoneViewport()
}
// Tablet AI navigation starts compact without writing through to desktop preferences.
const compactWorkbench = computed(() => activeView.value === 'ai' && !isMobile.value && width.value <= 1024)
const NAV_COLLAPSE_KEY = 'prism.navCollapsed'
const LIST_COLLAPSE_KEY = 'prism.listCollapsed'

function paneFold(key) {
  const saved = ref(localStorage.getItem(key) === '1')
  const tablet = ref(true)
  return computed({
    get: () => compactWorkbench.value ? tablet.value : saved.value,
    set: (folded) => {
      if (compactWorkbench.value) tablet.value = folded
      else {
        saved.value = folded
        localStorage.setItem(key, folded ? '1' : '0')
      }
    }
  })
}
const navCollapsed = paneFold(NAV_COLLAPSE_KEY)
const listCollapsed = paneFold(LIST_COLLAPSE_KEY)
const toggleNav = () => {
  if (isMobile.value) return
  navCollapsed.value = !navCollapsed.value
}
const toggleList = () => {
  if (isMobile.value) return returnToMobileList()
  listCollapsed.value = !listCollapsed.value
}

// One keystroke into a clean canvas: collapse both, or restore both.
const toggleCinematic = () => {
  if (isMobile.value) return
  const collapsing = !(navCollapsed.value && listCollapsed.value)
  navCollapsed.value = collapsing
  listCollapsed.value = collapsing
}

// The active control can move between the rail, ribbon and title bar on fold.
const layoutRoot = ref(null)
watch([navCollapsed, listCollapsed], async ([nav, list], [, oldList]) => {
  const source = document.activeElement
  if (isMobile.value || !layoutRoot.value?.contains(source)) return
  let target
  if (source.matches('[data-nav-toggle]')) {
    target = nav || list ? '.quick-expand-btn' : '.rail-collapse-btn'
  } else if (list !== oldList && source.matches('.blade-collapse-btn, .ribbon-expand, .blade-restore-btn, .wb-collapse-btn, .wb-hdr-restore, .wb-collapsed-list > button:first-child')) {
    target = list ? '.ribbon-expand, .wb-collapsed-list > button:first-child' : '.blade-collapse-btn, .wb-collapse-btn'
  }
  if (!target) return
  await nextTick()
  if (!isMobile.value && (document.activeElement === source || document.activeElement === document.body)) {
    layoutRoot.value?.querySelector(target)?.focus({ preventScroll: true })
  }
})

const showRightPanel = ref(false)
const mobileRoleChatOpen = ref(false)
watch(isMobile, mobile => {
  if (mobile && activeView.value === 'companion' && companionStore.activeRole) mobileRoleChatOpen.value = true
})
// The on-screen companion is a shortcut into the same place the nav goes, so
// there is exactly one way in and one source of truth for "where am I".
const openRoleChat = () => setActiveView('companion')

// ── Going back, one level ────────────────────────────────────────────────────
// The back arrow in the tavern is a step out of a room, not a jump to the front
// door. Where you were before you walked in is remembered and restored; falling
// back to the chat list only when there is nothing to return to (a cold start
// straight into the tavern, e.g. from a deep link).
const viewBeforeTavern = ref(readMainState(route.query).returnView)
// The conversation that was open when the user walked into the tavern. Entering
// clears the active chat (the tavern draws its own canvas), so without this the
// chat list comes back with nothing selected.
const chatBeforeTavern = ref(null)

const closeRoleChat = async () => {
  const state = readMainState(route.query)
  const previous = state.returnView || viewBeforeTavern.value
  const chatId = state.returnChat || chatBeforeTavern.value?.id
  const userId = userStore.currentUser?.id
  const target = previous && previous !== 'companion' ? previous : 'chats'
  // Back consumes this context instead of pushing a tavern/chat return loop.
  await goBackToMain(router, target, route.query)
  viewBeforeTavern.value = null
  chatBeforeTavern.value = null
  if (!mainAlive || route.name !== 'Main' || activeView.value !== target || userStore.currentUser?.id !== userId) return
  const previousChat = chatStore.sortedChats.find(chat => String(chat.id) === String(chatId))
  if (previousChat && target === 'chats') chatStore.setActiveChat(previousChat)
}
const paletteOpen = ref(false)

// What the tavern's mind orbit reads right now. The desktop pet's face follows
// it, so the character on screen and the character in the pet agree.
const tavernMood = ref('idle')

// The assistant is a virtual sortedChats item, not a persisted chat record.
const activateAssistantChat = () => {
  chatStore.setActiveChat(chatStore.sortedChats.find(c => c.id === AI_ASSISTANT_CHAT_ID))
}
const applyViewEffects = (view) => {
  if (view === 'companion' || (view === 'ai' && isMobile.value)) {
    chatStore.clearActiveChat()
  } else if (view === 'ai') activateAssistantChat()
}
const applyActiveView = (view, replace = false, options = {}) => {
  if (!mainAlive || route.name !== 'Main') return Promise.resolve()
  const location = mainLocation(view, route.query, {
    view: viewBeforeTavern.value,
    chatId: chatBeforeTavern.value?.id,
    clearDirectorySelection: Boolean(options?.clearDirectorySelection)
  })
  if (router.resolve(location).fullPath === route.fullPath) {
    applyViewEffects(view)
    return Promise.resolve()
  }
  return router[replace ? 'replace' : 'push'](location)
}
watch(activeView, view => { if (route.name === 'Main') applyViewEffects(view) }, { flush: 'sync' })
onMounted(() => applyViewEffects(activeView.value))

const setActiveView = (view, options = {}) => {
  if (!mainAlive || route.name !== 'Main') return
  mobileRoleChatOpen.value = false
  showRightPanel.value = false
  if (view === 'companion') {
    if (activeView.value !== 'companion' && tavernEntrance.state.phase !== ENTRANCE_PHASE.IDLE) return
    const intent = navigationIntent.capture()
    // Remember where we came from, so the back arrow can return there. Only the
    // first step in counts: navigating around inside the tavern must not
    // overwrite the place we are eventually returning to.
    if (activeView.value !== 'companion') {
      viewBeforeTavern.value = activeView.value
      chatBeforeTavern.value = chatStore.activeChat || null
    }
    const userId = userStore.currentUser?.id
    enterTavern(() => {
      if (mainAlive && navigationIntent.current(intent) && route.name === 'Main' && userStore.currentUser?.id === userId) applyActiveView('companion')
    })
    return
  }
  navigationIntent.invalidate()
  if (tavernEntrance.state.phase !== ENTRANCE_PHASE.IDLE) tavernEntrance.cancel()
  return applyActiveView(view, false, options)
}

// Is the AI assistant currently selected? Used to hide the right info panel for the virtual chat.
const isAiChat = computed(() => chatStore.activeChat?.id === AI_ASSISTANT_CHAT_ID || chatStore.activeChat?.type === 'AI')
const mobileMiddleVisible = computed(() => {
  if (!isMobile.value) return false
  if (activeView.value === 'companion') return mobileRoleChatOpen.value && !!companionStore.activeRole
  if (activeView.value === 'ai') return isAiChat.value
  return activeView.value === 'chats' && !!chatStore.activeChat
})
const returnToMobileList = () => {
  showRightPanel.value = false
  if (activeView.value === 'companion') {
    mobileRoleChatOpen.value = false
    return
  }
  chatStore.clearActiveChat()
}
provide('mobileMiddleVisible', mobileMiddleVisible)
provide('returnToMobileList', returnToMobileList)
provide('openRoleConversation', () => {
  if (mainAlive && route.name === 'Main' && activeView.value === 'companion') mobileRoleChatOpen.value = true
})

// ── Entering the tavern ──────────────────────────────────────────────────────
// The entrance plays where characters actually are: the companion roles. The AI
// assistant is a work tool and opens directly. Coming from outside, a painting
// is drawn over the app and `commit` runs by itself once it covers the screen;
// the painting is then crumpled away to show the tavern. There is nothing to
// confirm. ESC in the first moments, before `commit`, backs out and nothing
// changes. Already inside, `commit` runs straight away.
let enteringTavern = false
const enterTavern = (commit) => {
  if (enteringTavern || activeView.value === 'companion') {
    commit()
    return
  }
  if (tavernEntrance.state.phase !== ENTRANCE_PHASE.IDLE) return
  tavernEntrance.enter({
    onCommit: () => {
      enteringTavern = true
      try {
        commit()
      } finally {
        enteringTavern = false
      }
    }
  })
}

// A call must never ring behind the stage: the entrance yields to it immediately.
watch(
  () => callStore.callStatus,
  (status) => {
    // A ringing call outranks the picture, including the first, unskippable viewing.
    if (status !== CallStatus.IDLE && status !== CallStatus.ENDED) tavernEntrance.cancel(true)
  }
)

// Handle open new chat from MiddlePanel
const handleOpenNewChat = () => {
  // Switch to the contacts view so the user can pick someone to message.
  setActiveView('contacts')
}

// ── Prism c5: command palette ────────────────────────────────────────────────
const openPalette = () => {
  paletteOpen.value = true
}

const openAiAssistant = async () => {
  await setActiveView('ai')
  // The mobile view effect clears the active chat; this entry must still open the conversation.
  activateAssistantChat()
}

// Which contact / group the directory panes have selected. Declared before welcome/handoff guards
// so directory detail cards and route query sync stay authoritative before cancellation checks run.
const selectedContactId = ref(readMainState(route.query).contactId)
const selectedGroupId = ref(readMainState(route.query).groupId)
watch(() => route.fullPath, () => {
  if (tavernEntrance.state.phase !== ENTRANCE_PHASE.IDLE && (route.name !== 'Main' || activeView.value !== 'companion')) {
    navigationIntent.invalidate()
    tavernEntrance.cancel()
  }
  if (route.name !== 'Main') return
  const state = readMainState(route.query)
  selectedContactId.value = state.contactId
  selectedGroupId.value = state.groupId
}, { flush: 'sync' })

// Welcome empty-state prompts use the same owned session, scope binding and SSE turn as the workbench.
// No persisted chat, attachment, KB selection or read authorization is fabricated here.
const welcomeDraft = ref(''), welcomeBusy = ref(false), welcomeError = ref('')
const WELCOME_EMPTY_VIEWS = new Set(['chats', 'contacts', 'groups', 'ai'])
let welcomeRequest = 0, welcomeDestination = null
const isWelcomeEmptyView = (view) =>
  WELCOME_EMPTY_VIEWS.has(view) &&
  !chatStore.activeChat &&
  !isAiChat.value &&
  !(view === 'contacts' && (selectedContactId.value != null || Boolean(route.query?.contactId))) &&
  !(view === 'groups' && (selectedGroupId.value != null || Boolean(route.query?.groupId)))
watch(() => [route.fullPath, chatStore.activeChat?.id, selectedContactId.value, selectedGroupId.value], ([path, chatId, contactId, groupId]) => {
  if (welcomeDestination === path && (!chatId || chatId === AI_ASSISTANT_CHAT_ID) && contactId == null && groupId == null) return
  welcomeRequest++; welcomeDestination = null; welcomeBusy.value = false
}, { flush: 'sync' })
watch(() => [route.fullPath, chatStore.activeChat?.id, selectedContactId.value, selectedGroupId.value], ([path, chatId, contactId, groupId]) => {
  if (!handoffBusy.value && handoffDestination === null && handoffSessionId === null) return
  if (!shouldCancelHandoffOnNavigation({
    destination: handoffDestination,
    path,
    chatId,
    contactId,
    groupId,
    aiChatId: AI_ASSISTANT_CHAT_ID,
    internalTicket: handoffTransitionTicket,
    activeTicket: handoffRequest,
    startPath: handoffStartPath,
    startChatId: handoffStartChatId
  })) return
  resetHandoffState()
}, { flush: 'sync' })
watch(() => agentStore.sessionId, (sid) => {
  if (handoffSessionId !== null && sid !== handoffSessionId) {
    resetHandoffState()
  }
}, { flush: 'sync' })
watch(() => [userStore.currentUser?.id, userStore.token], () => {
  welcomeRequest++; welcomeDestination = null
  welcomeDraft.value = ''; welcomeError.value = ''; welcomeBusy.value = false
  resetHandoffState()
}, { flush: 'sync' })

// Manual workbench handoff from regular chat private AI extraction:
// reuses an already-synced session (or creates one if needed), navigates to AI workbench,
// waits for AgentChatView mount/hydration, then applies unconfirmed scope preselection and truncated draft (never auto-confirms or sends).
const handleChatAiHandoff = async ({ chat, title, draftText, sid: syncedSid = null, attachmentId = null, attachmentName = '', taskCount = 0 } = {}) => {
  if (!chat?.id || !draftText || !mainAlive || route.name !== 'Main' || !userStore.isLoggedIn) return
  if (handoffBusy.value || agentStore.streaming || agentStore.switching || tavernEntrance.state.phase !== ENTRANCE_PHASE.IDLE) {
    ElMessage.warning(t('chat.ai.handoffBusy'))
    return
  }
  if (String(chatStore.activeChat?.id) !== String(chat.id)) {
    ElMessage.error(t('chat.ai.handoffFailed'))
    return
  }

  const request = ++handoffRequest
  const account = userStore.captureSession()
  const startChatId = chat.id
  const startPath = route.fullPath
  const targets = resolveHandoffTargets(chat, userStore.currentUser?.id)
  const sameAccount = () => {
    const current = userStore.captureSession()
    return mainAlive && current.revision === account.revision && current.owner === account.owner && current.token === account.token && current.storedToken === account.storedToken && current.storedUser === account.storedUser
  }
  const stillOnSource = () =>
    request === handoffRequest &&
    sameAccount() &&
    route.name === 'Main' &&
    route.fullPath === startPath &&
    String(chatStore.activeChat?.id) === String(startChatId) &&
    tavernEntrance.state.phase === ENTRANCE_PHASE.IDLE
  const stillOnAi = (sid) =>
    request === handoffRequest &&
    sameAccount() &&
    route.name === 'Main' &&
    activeView.value === 'ai' &&
    handoffDestination !== null &&
    route.fullPath === handoffDestination &&
    handoffSessionId === sid &&
    agentStore.sessionId === sid &&
    tavernEntrance.state.phase === ENTRANCE_PHASE.IDLE

  handoffDestination = null
  handoffSessionId = null
  handoffTransitionTicket = null
  handoffStartPath = startPath
  handoffStartChatId = startChatId
  handoffBusy.value = true
  try {
    let sid = syncedSid
    if (sid) {
      await agentStore.switchSession(sid)
      agentStore.loadSessions().catch(() => {})
    } else {
      sid = await agentStore.newSession(title)
    }
    if (!stillOnSource()) return
    if (agentStore.sessionId !== sid) {
      ElMessage.error(t('chat.ai.handoffFailed'))
      return
    }
    handoffSessionId = sid
    handoffDestination = router.resolve(mainLocation('ai', route.query, {
      view: viewBeforeTavern.value,
      chatId: chatBeforeTavern.value?.id,
      clearDirectorySelection: true
    })).fullPath
    handoffTransitionTicket = request
    try {
      selectedContactId.value = null
      selectedGroupId.value = null
      await setActiveView('ai', { clearDirectorySelection: true })
    } finally {
      if (handoffTransitionTicket === request) handoffTransitionTicket = null
    }
    if (!stillOnAi(sid)) {
      if (request === handoffRequest && sameAccount()) ElMessage.error(t('chat.ai.handoffFailed'))
      return
    }
    activateAssistantChat()
    await nextTick()
    if (!stillOnAi(sid) || !isAiChat.value) {
      if (request === handoffRequest && sameAccount()) ElMessage.error(t('chat.ai.handoffFailed'))
      return
    }
    const prepared = await middlePanelRef.value?.prepareAgentHandoff({
      sid,
      targets,
      chatType: chat.type,
      draftText,
      attachmentId,
      attachmentName,
      taskCount,
      isCurrent: () => stillOnAi(sid)
    })
    if (!prepared && stillOnAi(sid) && isAiChat.value) {
      ElMessage.error(t('chat.ai.handoffFailed'))
    }
  } catch {
    if (request === handoffRequest && sameAccount()) {
      ElMessage.error(t('chat.ai.handoffFailed'))
    }
  } finally {
    if (request === handoffRequest) {
      handoffDestination = null
      handoffSessionId = null
      handoffTransitionTicket = null
      handoffStartPath = null
      handoffStartChatId = null
      handoffBusy.value = false
    }
  }
}
const sendWelcomePrompt = async (value) => {
  const text = (value || '').trim()
  if (!text || text.length > 4000 || !mainAlive || route.name !== 'Main' || !isWelcomeEmptyView(activeView.value) || tavernEntrance.state.phase !== ENTRANCE_PHASE.IDLE || !userStore.isLoggedIn || welcomeBusy.value || agentStore.streaming || agentStore.switching) return
  const entryView = activeView.value
  const request = ++welcomeRequest, original = welcomeDraft.value, account = userStore.captureSession()
  const sameAccount = () => {
    const current = userStore.captureSession()
    return mainAlive && current.revision === account.revision && current.owner === account.owner && current.token === account.token && current.storedToken === account.storedToken && current.storedUser === account.storedUser
  }
  const preparing = () => request === welcomeRequest && sameAccount() && route.name === 'Main' && activeView.value === entryView && isWelcomeEmptyView(activeView.value) && tavernEntrance.state.phase === ENTRANCE_PHASE.IDLE
  let sid
  welcomeBusy.value = true; welcomeError.value = ''
  try {
    sid = await agentStore.newSession()
    if (!preparing() || agentStore.sessionId !== sid) return
    const workspace = useAgentWorkspaceStore()
    // A new unbound session must not inherit the previous session's scope or files.
    workspace.select(sid)
    await workspace.loadScope(sid)
    if (!preparing() || agentStore.sessionId !== sid) return
    welcomeDestination = router.resolve(mainLocation('ai', route.query, {
      view: viewBeforeTavern.value, chatId: chatBeforeTavern.value?.id
    })).fullPath
    // Reuse the existing AI entry steps, but only activate after this request's navigation succeeds.
    await setActiveView('ai')
    if (request !== welcomeRequest || !sameAccount() || route.name !== 'Main' || activeView.value !== 'ai' || tavernEntrance.state.phase !== ENTRANCE_PHASE.IDLE || agentStore.sessionId !== sid || agentStore.streaming || agentStore.switching) return
    activateAssistantChat()
    if (!isAiChat.value) return
    welcomeDestination = null
    await agentStore.sendMessage(text)
    if (sameAccount() && agentStore.sessionId === sid && welcomeDraft.value === original) welcomeDraft.value = ''
  } catch (err) {
    if (request !== welcomeRequest || !sameAccount() || (sid && agentStore.sessionId !== sid)) return
    welcomeError.value = err?.response?.data?.message || err?.message || t('common.failed')
    // Before navigation this is inline; afterwards the existing AI view owns the turn.
    if (activeView.value === 'ai' && isAiChat.value) ElMessage.error(welcomeError.value)
  } finally {
    if (request === welcomeRequest) { welcomeBusy.value = false; welcomeDestination = null }
  }
}

const agentHistoryFocusSignal = ref(0)
const focusAgentHistory = () => {
  if (activeView.value !== 'ai') return
  if (isMobile.value) chatStore.clearActiveChat()
  else if (listCollapsed.value) listCollapsed.value = false
  agentHistoryFocusSignal.value++
}

const creatingAgentSession = ref(false)
const newAgentSession = async () => {
  if (activeView.value !== 'ai' || creatingAgentSession.value || agentStore.streaming || agentStore.switching) return
  creatingAgentSession.value = true
  try {
    await agentStore.newSession()
    // Don't navigate back into AI if the user left during the request.
    if (activeView.value === 'ai') {
      await openAiAssistant()
      // Visiting AI on mobile shows its list; a successful new session instead
      // opens that session. Wait for route effects so they cannot clear it again.
      if (mainAlive && route.name === 'Main' && activeView.value === 'ai') activateAssistantChat()
    }
    ElMessage.success(t('agent.history.created'))
  } catch (err) {
    ElMessage.error(err.message || t('common.failed'))
  } finally {
    creatingAgentSession.value = false
  }
}

const markAllRead = () => {
  // The store also persists the read state; a local-only reset came back on the
  // next snapshot merge.
  chatStore.markAllChatsRead()
}

const handlePaletteAction = (command) => {
  switch (command) {
    case 'search':
      // Focus the left-pane search field the palette points at.
      Promise.resolve(setActiveView('chats')).then(async () => {
        if (!mainAlive || route.name !== 'Main' || activeView.value !== 'chats') return
        if (!isMobile.value && listCollapsed.value) toggleList()
        await nextTick()
        if (!mainAlive || route.name !== 'Main' || activeView.value !== 'chats') return
        layoutRoot.value?.querySelector('.left-panel input[type="text"]')?.focus()
      })
      break
    case 'new-chat':
      handleOpenNewChat()
      break
    case 'new-group':
      requestCreateGroup()
      break
    case 'mark-read':
      markAllRead()
      break
    case 'ai':
      openAiAssistant()
      break
    case 'nav-1':
      setActiveView('chats')
      break
    case 'nav-2':
      setActiveView('contacts')
      break
    case 'nav-3':
      setActiveView('groups')
      break
    case 'nav-4':
      setActiveView('ai')
      break
    case 'nav-5':
      setActiveView('companion')
      break
    case 'help':
    case 'palette':
      paletteOpen.value = true
      break
    default:
      break
  }
}

// Bare [ / ] collapse the rail and the message blade, as in the design.
const isTypingTarget = (el) =>
  !!el && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA' || el.isContentEditable)

const handleCollapseKey = (event) => {
  if (event.metaKey || event.ctrlKey || event.altKey) return
  if (isTypingTarget(event.target)) return
  if (paletteOpen.value) return
  if (event.key === '[') {
    event.preventDefault()
    toggleNav()
  } else if (event.key === ']') {
    event.preventDefault()
    toggleList()
  }
}

// Global ⌘K / Ctrl+K + the shortcuts the palette advertises.
const handleGlobalKeydown = (event) => {
  // Bubble on window: document capture (e.g. artifact tabs 1–3) gets first refusal.
  if (event.defaultPrevented || event.isComposing || hasBlockingOverlay()) return
  handleCollapseKey(event)
  const mod = event.metaKey || event.ctrlKey
  if (!mod) return
  const key = event.key.toLowerCase()

  if (key === 'k') {
    event.preventDefault()
    if (activeView.value === 'ai') {
      paletteOpen.value = false
      focusAgentHistory()
    } else paletteOpen.value = !paletteOpen.value
    return
  }
  // While the palette is open it owns the keyboard.
  if (paletteOpen.value) return

  if (key === 'n') {
    event.preventDefault()
    if (activeView.value !== 'ai') return handleOpenNewChat()
    if (!event.repeat) newAgentSession()
  } else if (key === 'g') {
    event.preventDefault()
    setActiveView('groups')
  } else if (key === 'j') {
    event.preventDefault()
    openAiAssistant()
  } else if (key === '/') {
    event.preventDefault()
    paletteOpen.value = true
  } else if (['1', '2', '3', '4', '5'].includes(key)) {
    event.preventDefault()
    handlePaletteAction(`nav-${key}`)
  }
}

// Provide global state for panels
const toggleRightPanel = () => {
  showRightPanel.value = !showRightPanel.value
}
const messageLocation = ref(null)
provide('messageLocation', messageLocation)
provide('locateMessage', message => { messageLocation.value = { ...message, request: Date.now() } })
provide('toggleRightPanel', toggleRightPanel)
provide('showRightPanel', showRightPanel)
provide('isMobile', isMobile)
provide('activeView', activeView)
provide('setActiveView', setActiveView)
provide('openPalette', openPalette)
provide('topBarSearch', ref(''))
provide('navCollapsed', navCollapsed)
provide('toggleNav', toggleNav)
provide('listCollapsed', listCollapsed)
provide('toggleList', toggleList)
provide('toggleCinematic', toggleCinematic)
provide('focusAgentHistory', focusAgentHistory)
provide('agentHistoryFocusSignal', agentHistoryFocusSignal)
provide('newAgentSession', newAgentSession)
provide('creatingAgentSession', creatingAgentSession)

// Sibling panes share this ancestor-owned dispatcher, never ChatView's private state.
// Opening an existing panel does not send a turn, confirm scope, or save anything.
const workbenchActions = new Set(['providers', 'knowledge', 'memory', 'tune', 'scope', 'workspace', 'files', 'tasks', 'mcp', 'artifacts'])
let workbenchActionGeneration = 0
// Values alone cannot detect ai→other→ai or A→B→A during an await.
watch(() => [activeView.value, agentStore.sessionId, userStore.currentUser?.id, userStore.token], () => {
  ++workbenchActionGeneration
}, { flush: 'sync' })
onUnmounted(() => { ++workbenchActionGeneration })
const openWorkbenchAction = async (action, context = {}) => {
  if (!workbenchActions.has(action)) return false
  if (!mainAlive || route.name !== 'Main' || activeView.value !== 'ai' || !userStore.isLoggedIn || !context || typeof context !== 'object') return false
  if (context.ownerId != null && String(context.ownerId) !== String(userStore.currentUser?.id)) return false
  if (Object.hasOwn(context, 'sessionId') && String(context.sessionId ?? '') !== String(agentStore.sessionId ?? '')) return false
  const account = userStore.captureSession(), sid = agentStore.sessionId, generation = workbenchActionGeneration
  const current = () => {
    const now = userStore.captureSession()
    return mainAlive && generation === workbenchActionGeneration && route.name === 'Main' && activeView.value === 'ai' && agentStore.sessionId === sid &&
      now.revision === account.revision && now.owner === account.owner && now.token === account.token &&
      now.storedToken === account.storedToken && now.storedUser === account.storedUser
  }
  try {
    // A mobile list has no ChatView yet. Open the existing virtual chat, not a new session.
    if (!isAiChat.value) await openAiAssistant()
    await nextTick()
    if (!current()) return false
    return middlePanel.value?.openWorkbenchAction(action) ?? false
  } catch (error) {
    if (current()) ElMessage.error(error?.message || t('common.failed'))
    return false
  }
}
provide('openWorkbenchAction', openWorkbenchAction)

// A tiny event counter used by the standby screen to ask the left pane to open
// its create-group dialog (the dialog instance lives inside LeftPanel).
const createGroupSignal = ref(0)
provide('createGroupSignal', createGroupSignal)
const requestCreateGroup = async () => {
  await setActiveView('groups')
  if (mainAlive && route.name === 'Main' && activeView.value === 'groups') createGroupSignal.value += 1
}
provide('requestCreateGroup', requestCreateGroup)

// Directory selection refs and route.fullPath sync watcher are declared above welcome/handoff guards.
provide('selectedContactId', selectedContactId)
provide('selectedGroupId', selectedGroupId)
watch([selectedContactId, selectedGroupId], ([contactId, groupId]) => {
  if (!mainAlive || route.name !== 'Main') return
  const query = { ...route.query }
  if (contactId) query.contactId = String(contactId)
  else delete query.contactId
  if (groupId) query.groupId = String(groupId)
  else delete query.groupId
  const location = { name: 'Main', query }
  if (router.resolve(location).fullPath !== route.fullPath) router.replace(location)
})

// Title-bar and palette actions open the same contact dialog.
const addContactSignal = ref(0)
provide('addContactSignal', addContactSignal)
provide('requestAddContact', async () => {
  await setActiveView('contacts')
  if (mainAlive && route.name === 'Main' && activeView.value === 'contacts') addContactSignal.value += 1
})

// Same pattern for the chat header's search button: the search dialog lives
// inside RightPanel, so the header asks for it through a counter.
const searchSignal = ref(0)
provide('searchSignal', searchSignal)
provide('requestSearch', () => { searchSignal.value += 1 })

/**
 * Optimized startup flow (WeChat-style):
 *
 * Phase 1: Load from IndexedDB instantly (UI opens immediately)
 * Phase 2: Connect WebSocket (close message-loss window)
 * Phase 3: Serial delta, current snapshots, then pending requests
 * Phase 4: Flush offline outbox
 */
onMounted(async () => {
  // Add resize listener for mobile detection
  window.addEventListener('resize', handleResize)
  window.addEventListener('keydown', handleGlobalKeydown)

  // Ensure user is loaded
  if (!userStore.currentUser) {
    userStore.loadUserFromStorage()
  }

  const userId = userStore.currentUser?.id
  if (!userId) return
  const identityToken = contactStore.captureIdentityRevision()
  const currentSync = () => mainAlive && userStore.currentUser?.id === userId && contactStore.isIdentityRevisionCurrent(identityToken)

  try {
    // ── Phase 1: Instant load from IndexedDB cache ──
    await Promise.all([
      chatStore.loadFromCache(),
      contactStore.loadFromCache()
    ])

    // ── Phase 2: Connect WebSocket immediately ──
    // No more waiting for API fetches before connecting.
    // The unified channel receives all events from the moment of connect.
    if (!currentSync()) return
    let syncRun = 0
    websocket.connect(userId, async () => {
      if (!currentSync()) return
      const run = ++syncRun
      const currentRun = () => currentSync() && run === syncRun && websocket.isConnected()
      // Initialize call service after WebSocket connects
      callStore.initialize()

      // Initialize companion widget data
      companionStore.ensureInitialized(userId).catch(() => {})

      // ── Phase 3: Serial network sync (runs after WS is connected) ──
      try {
        // Historical delta first; current full snapshots are the final baseline.
        try {
          await syncService.performDeltaSync({ chatStore, messageStore, contactStore, userStore })
        } catch (error) {
          console.warn('[Main] Delta unavailable; continuing with current snapshots:', error)
        }
        if (!currentRun()) return
        await chatStore.fetchChats(userId)
        if (!currentRun()) return
        await contactStore.fetchContacts(userId)
        if (!currentRun()) return
        await contactStore.fetchPendingRequests(userId)
      } catch (error) {
        console.error('[Main] Network sync failed:', error)
        return
      }

      if (!currentRun()) return
      // ── Phase 4: Flush offline outbox ──
      try {
        await syncService.flushPendingMessages((msg) => {
          return websocket.sendMessage(
            msg.chatId, msg.senderId, msg.content, msg.messageType, msg.fileUrl, msg.replyToMessageId, msg.clientMsgId
          ).promise
        }, userId, currentRun)
      } catch (error) {
        console.error('[Main] Offline flush failed:', error)
      }
    })
  } catch (error) {
    console.error('[Main] Startup failed:', error)
  }
})

// Cleanup on unmount
onUnmounted(() => {
  window.removeEventListener('resize', handleResize)
  window.removeEventListener('keydown', handleGlobalKeydown)
  callStore.cleanup()
})
</script>

<style scoped>
.main-layout {
  display: flex;
  flex: 1;
  min-height: 0;
  width: 100%;
  height: 100%;
  background: var(--nx-bg);
  overflow: hidden;
  position: relative;
}

/* The pane column occupies the second track under the shared title bar. */
.shell-column {
  flex: 1;
  min-width: 0;
  height: 100%;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.shell-panes {
  flex: 1;
  min-height: 0;
  display: flex;
  overflow: hidden;
  /* Containing block for the mobile overlay pane, so the sliding chat panel
     covers only the pane area and never the nav rail. */
  position: relative;
}

.panel-nav {
  flex-shrink: 0;
  height: 100%;
  z-index: 11;
}

/* The reference shell sets the list track in both fold states. */
.panel-left {
  flex-shrink: 0;
  height: 100%;
  z-index: 10;
  position: relative;
}

.panel-middle {
  flex: 1;
  height: 100%;
  display: flex;
  flex-direction: column;
  min-width: 360px;
  position: relative;
  background: var(--nx-bg-chat);
  z-index: 1;
}

.panel-right {
  width: 25%;
  min-width: 280px;
  max-width: 380px;
  border-left: 1px solid var(--nx-outline-faint);
  height: 100%;
  background: var(--nx-bg);
  z-index: 5;
  position: relative;
}

.panel-right.collapsed {
  margin-right: -25%;
  display: none;
}

/* A narrow conversation must remain usable with its info panel open. */
.module-shell:not(.wb-mobile) .shell-panes {
  container: module-panes / inline-size;
}

@container module-panes (max-width: 895px) {
  .panel-left:not(.is-collapsed) ~ .panel-right:not(.collapsed) {
    position: absolute;
    top: 0;
    right: 0;
    bottom: 0;
    width: min(280px, 100%);
    min-width: 0;
    z-index: 25;
    box-shadow: var(--nx-floating-shadow);
  }
}

@container module-panes (max-width: 683px) {
  .panel-left.is-collapsed ~ .panel-right:not(.collapsed) {
    position: absolute;
    top: 0;
    right: 0;
    bottom: 0;
    width: min(280px, 100%);
    min-width: 0;
    z-index: 25;
    box-shadow: var(--nx-floating-shadow);
  }
}

.module-shell:not(.wb-mobile) .panel-right :deep(.panel-header) {
  height: var(--wb-app-height);
}

/* Tablet breakpoint */
@media (max-width: 1024px) {
  .panel-middle {
    min-width: 0;
  }

  .panel-right {
    width: 280px;
    min-width: 260px;
  }
}

/* Mobile breakpoint */
@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
  .main-layout {
    --composer-bottom-inset: 0px;
    --mobile-nav-inset: 16px;
    --mobile-nav-gap: 4px;
    position: relative;
    flex-direction: column-reverse;
    padding-top: env(safe-area-inset-top, 0px);
    padding-left: env(safe-area-inset-left, 0px);
    padding-right: env(safe-area-inset-right, 0px);
  }

  .shell-column {
    height: auto;
    min-height: 0;
    width: 100%;
  }

  .panel-nav {
    width: calc(100% - 2 * var(--mobile-nav-inset));
    max-width: 520px;
    height: auto;
    align-self: center;
    margin: 8px var(--mobile-nav-inset) max(10px, env(safe-area-inset-bottom, 0px));
  }

  .panel-left {
    position: relative;
    flex: 1;
    height: 100%;
    z-index: 10;
    min-width: 0;
  }

  .panel-middle {
    position: absolute;
    inset: 0;
    width: 100%;
    height: 100%;
    min-width: unset;
    z-index: 20;
    transform: translateX(100%);
    visibility: hidden;
    pointer-events: none;
    transition: transform 0.3s cubic-bezier(0.4, 0, 0.2, 1);
    background: var(--nx-bg-chat);
  }

  .panel-middle.mobile-active {
    transform: none;
    visibility: visible;
    pointer-events: auto;
  }

  .panel-right {
    position: fixed;
    right: 0;
    top: 0;
    bottom: auto;
    height: var(--app-height);
    width: 85%;
    max-width: 320px;
    min-width: unset;
    z-index: 100;
    transform: translateX(100%);
    visibility: hidden;
    pointer-events: none;
    padding-top: env(safe-area-inset-top, 0px);
    padding-bottom: env(safe-area-inset-bottom, 0px);
    transition: transform 0.3s cubic-bezier(0.4, 0, 0.2, 1);
    box-shadow: -4px 0 20px rgba(0, 0, 0, 0.15);
  }

  .panel-right:not(.collapsed) {
    transform: translateX(0);
    visibility: visible;
    pointer-events: auto;
  }

  .panel-right.collapsed {
    margin-right: 0;
    display: flex;
  }

  .panel-right {
    box-shadow: none;
  }
}

@media (prefers-reduced-motion: reduce) {
  .panel-middle,
  .panel-right {
    transition: none;
  }
}

/* Small phones */
@media (max-width: 375px) {
  .panel-right {
    width: 90%;
  }
}

/* Mobile overlay */
.mobile-overlay {
  display: none;
}

@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
  .mobile-overlay {
    display: block;
    position: fixed;
    inset: 0;
    background: rgba(0, 0, 0, 0.5);
    z-index: 99;
    animation: fadeIn 0.2s ease;
  }

  @keyframes fadeIn {
    from { opacity: 0; }
    to { opacity: 1; }
  }
}
</style>
