<template>
  <div
    ref="layoutRoot"
    class="main-layout workbench-layout workbench-theme"
    :data-view="activeView"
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
          v-if="isRoleConversation && (!isMobile || mobileRoleChatOpen)"
          class="panel-middle"
          :class="{ 'mobile-active': mobileMiddleVisible }"
          :inert="isMobile && !mobileMiddleVisible"
          :aria-hidden="isMobile && !mobileMiddleVisible || undefined"
          @back="closeRoleChat"
          @go-ai="openAiAssistant"
          @mood="tavernMood = $event"
        />
        <MiddlePanel
          v-else
          ref="middlePanelRef"
          class="panel-middle"
          :class="{ 'mobile-active': mobileMiddleVisible }"
          :inert="isMobile && !mobileMiddleVisible"
          :aria-hidden="isMobile && !mobileMiddleVisible || undefined"
          v-model:welcome-draft="welcomeDraft"
          :content-pending="contentPending"
          :welcome-busy="welcomeBusy || contentPending || agentStore.streaming || agentStore.switching"
          :welcome-error="welcomeError"
          :welcome-files="welcomeFiles"
          :welcome-channels="agentProvidersStore.chatProviders"
          :welcome-active-provider-id="welcomeActiveProviderId"
          :welcome-model-label="welcomeModelLabel"
          :welcome-model-configuration="welcomeModelConfiguration"
          :welcome-effort-label="welcomeEffortLabel"
          :welcome-effort-short="welcomeEffortShort"
          :welcome-options="welcomeOptions"
          :handoff-busy="handoffBusy"
          @open-new-chat="handleOpenNewChat"
          @submit-ai-prompt="sendWelcomePrompt"
          @open-ai="openAiAssistant"
          @handoff-to-workbench="handleChatAiHandoff"
          @welcome-add-attachment="handleWelcomeAddAttachment"
          @welcome-remove-attachment="handleWelcomeRemoveAttachment"
          @welcome-select-provider="handleWelcomeSelectProvider"
          @welcome-manage-providers="handleWelcomeManageProviders"
          @welcome-update-options="handleWelcomeUpdateOptions"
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
    <AgentProviderSettings
      v-if="welcomeProvidersOpen"
      :key="userStore.currentUser?.id"
      v-model:visible="welcomeProvidersOpen"
    />
  </div>
</template>

<script setup>
import { ref, shallowRef, inject, provide, nextTick, onBeforeUnmount, onMounted, onUnmounted, computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { mainLocation, readMainState, goBackToMain, hasBlockingOverlay, createNavigationIntent, sameAccountSession } from '@/router/navigation'
import { resolveHandoffTargets, shouldCancelHandoffOnNavigation } from '@/components/chat/chatAi.mjs'
import { agentAPI, agentData } from '@/services/agentApi'
import { creationPaintBarrier } from '@/components/agent/creationPaintBarrier.mjs'
import { chatAPI } from '@/services/api'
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
import AgentProviderSettings from '@/components/agent/AgentProviderSettings.vue'
import { useTavernEntrance, ENTRANCE_PHASE } from '@/composables/useTavernEntrance'
import { useUserStore } from '@/stores/user'
import { useContactStore } from '@/stores/contact'
import { useChatStore } from '@/stores/chat'
import { useMessageStore } from '@/stores/message'
import { useCallStore, CallStatus } from '@/stores/call'
import { useCompanionStore } from '@/stores/companion'
import { useSettingsStore } from '@/stores/settings'
import { AI_ASSISTANT_CHAT_ID, useAgentStore } from '@/stores/agent'
import { useAgentProvidersStore } from '@/stores/agentProviders'
import { useAgentWorkspaceStore } from '@/stores/agentWorkspace'
import { useExternalTerminalStore } from '@/stores/externalTerminal'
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
const tavernEntrance = useTavernEntrance()
const { t } = useI18n()
const route = useRoute()
const router = useRouter()
let mainAlive = true
const navigationIntent = createNavigationIntent()
const middlePanelRef = ref(null)
const handoffBusy = ref(false)
let handoffRequest = 0
let handoffDestination = null
let handoffSessionId = null
let handoffTransitionTicket = null
let handoffStartPath = null
let handoffStartChatId = null
let handoffSourceGeneration = null
let handoffTargetGeneration = null
let handoffTransition = null
const resetHandoffState = () => {
  handoffRequest++
  handoffDestination = null
  handoffSessionId = null
  handoffTransitionTicket = null
  handoffStartPath = null
  handoffStartChatId = null
  handoffSourceGeneration = null
  handoffTargetGeneration = null
  handoffTransition = null
  handoffBusy.value = false
}
onBeforeUnmount(() => {
  mainAlive = false
  cancelAgentCreation()
  resetHandoffState()
  navigationIntent.invalidate()
  invalidatePendingNavigation()
  ++navigationGeneration.value
})
// The existing /main route carries its module; a remount must not reset it.
const activeView = computed(() => readMainState(route.query).view)
// This is display ownership, never the Agent's real session/cache/workspace pointer.
// Immutable display tickets retain their exact identity for owned URL promotion.
const displayTarget = shallowRef(null), navigationGeneration = ref(0), contentPending = ref(false)
const selectedContactId = ref(null), selectedGroupId = ref(null), messageLocation = ref(null)
let syncingSelection = false, pendingNavigation = null, pendingCanonical = null, contactRequest = 0
function captureMainContext() {
  const account = userStore.captureSession(), generation = navigationGeneration.value, path = route.fullPath
  return () => mainAlive && route.name === 'Main' && route.fullPath === path && generation === navigationGeneration.value &&
    sameAccountSession(account, userStore.captureSession())
}
function canonicalCurrent(ticket) {
  return mainAlive && route.name === 'Main' && activeView.value === 'ai' && ticket.generation === navigationGeneration.value &&
    (route.fullPath === ticket.from || route.fullPath === ticket.path) && displayTarget.value === ticket.target &&
    agentStore.sessionId === ticket.sid && chatStore.activeChat?.id === AI_ASSISTANT_CHAT_ID && sameAccountSession(ticket.account, userStore.captureSession())
}
function invalidatePendingNavigation() {
  pendingNavigation?.finish?.(false)
  // A duplicate current-location request cancels a still-pending owned rewrite
  // without adding history or changing the new navigation's display intent.
  if (pendingCanonical && route.name === 'Main') router.replace(route.fullPath).catch(() => {})
  pendingNavigation = null; pendingCanonical = null
}
function clearDisplayedSelection() {
  syncingSelection = true
  try { selectedContactId.value = selectedGroupId.value = null } finally { syncingSelection = false }
  displayTarget.value = null; contentPending.value = false
  chatStore.clearActiveChat()
  messageLocation.value = null
  showRightPanel.value = false
  mobileRoleChatOpen.value = false
}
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
  const current = captureMainContext()
  await nextTick()
  if (current() && !isMobile.value && (document.activeElement === source || document.activeElement === document.body)) {
    layoutRoot.value?.querySelector(target)?.focus({ preventScroll: true })
  }
})

const showRightPanel = ref(false)
const mobileRoleChatOpen = ref(false)
watch(isMobile, mobile => {
  if (mobile && isRoleConversation.value) mobileRoleChatOpen.value = true
})
// The on-screen companion is a shortcut into the same place the nav goes, so
// there is exactly one way in and one source of truth for "where am I".
const openRoleChat = () => companionStore.activeRole
  ? openMainTarget({ kind: 'role', id: companionStore.activeRole.id }) : setActiveView('companion')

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

const closeRoleChat = () => {
  if (!mainAlive || route.name !== 'Main') return
  const state = readMainState(route.query), remembered = chatBeforeTavern.value
  const previous = state.returnView || viewBeforeTavern.value
  const chatId = state.returnChat || remembered?.id
  const target = chatId === AI_ASSISTANT_CHAT_ID ? 'ai' : previous && previous !== 'companion' ? previous : 'chats'
  const content = target === 'ai' && (state.returnSessionId || remembered?.sessionId || chatId === AI_ASSISTANT_CHAT_ID)
    ? { kind: 'agent', sessionId: state.returnSessionId || remembered?.sessionId || null }
    : target === 'chats' && chatId ? { kind: 'chat', id: chatId }
      : target === 'contacts' && state.returnContactId ? { kind: 'contact', id: state.returnContactId }
        : target === 'groups' && state.returnGroupId ? { kind: 'group', id: state.returnGroupId } : null
  // No post-await selection write: the returned URL itself owns the explicit target.
  const fallback = mainLocation(target, {}, {}, content).query
  viewBeforeTavern.value = null; chatBeforeTavern.value = null
  return goBackToMain(router, target, fallback)
}
const paletteOpen = ref(false)

// What the tavern's mind orbit reads right now. The desktop pet's face follows
// it, so the character on screen and the character in the pet agree.
const tavernMood = ref('idle')

function navigationCurrent(ticket, transitioning = false) {
  return mainAlive && route.name === 'Main' && ticket.generation === navigationGeneration.value &&
    (route.fullPath === ticket.path || transitioning && route.fullPath === ticket.from) &&
    sameAccountSession(ticket.account, userStore.captureSession())
}
function showTarget(target, ticket) {
  if (!navigationCurrent(ticket)) return false
  displayTarget.value = { ...target, owner: ticket.account.owner, account: ticket.account, generation: ticket.generation }
  return true
}
async function resolveMainTarget(ticket, hint = null) {
  const state = readMainState(route.query), target = state.target
  const current = () => navigationCurrent(ticket)
  if (!target || !current() || !userStore.isLoggedIn) return false
  contentPending.value = true
  try {
    if (target.kind === 'contact' || target.kind === 'group') {
      syncingSelection = true
      try {
        if (target.kind === 'contact') selectedContactId.value = target.id
        else selectedGroupId.value = target.id
      } finally { syncingSelection = false }
      return showTarget(target, ticket)
    }
    if (target.kind === 'chat') {
      const revision = chatStore.captureChatRevision(), identity = contactStore.captureIdentityRevision()
      const chat = (await chatAPI.getChatById(target.id, ticket.account.owner)).data
      if (!current() || !chat || String(chat.id) !== String(target.id) || chat.id === AI_ASSISTANT_CHAT_ID || chat.type === 'AI') return false
      chatStore.unhideChat(chat.id)
      chatStore.mergeChats([chat], ticket.account.owner, revision, identity)
      chatStore.setActiveChat(chatStore.chats.find(c => String(c.id) === String(target.id)) || chat)
      return showTarget(target, ticket)
    }
    if (target.kind === 'agent') {
      const sid = target.sessionId
      if (!sid && agentStore.sessionId && !hint) return false // an empty URL cannot guess a cached conversation
      // Cold/history URLs prove ownership via the existing GET, never by a cached pointer.
      if (sid && !hint?.verified) {
        const owned = agentData(await agentAPI.getSession(sid))
        if (!current() || owned?.sessionId !== sid) return false
        if (!agentStore.sessions.some(s => s.sessionId === sid)) agentStore.sessions.push(owned)
      }
      if (!current()) return false
      const pending = sid && sid !== agentStore.sessionId ? agentStore.switchSession(sid) : null
      if (!current() || sid && agentStore.sessionId !== sid) return false
      const ai = chatStore.sortedChats.find(c => c.id === AI_ASSISTANT_CHAT_ID)
      if (!ai) return false
      chatStore.setActiveChat(ai)
      showTarget({ ...target, sessionId: sid || agentStore.sessionId || null }, ticket)
      if (pending) {
        await pending
        if (!current() || agentStore.sessionId !== sid) return false
      }
      return true
    }
    if (target.kind === 'role' && String(companionStore.rolesOwnerId) === String(ticket.account.owner) &&
      String(companionStore.activeRole?.id) === String(target.id)) {
      mobileRoleChatOpen.value = true
      return showTarget(target, ticket)
    }
  } catch (error) {
    if (current()) {
      ++navigationGeneration.value; clearDisplayedSelection()
      ElMessage.error(error?.response?.data?.message || error?.message || t('common.failed'))
    }
  } finally { if (current()) contentPending.value = false }
  return false
}
function applyMainRoute(ownedTicket = null) {
  const own = ownedTicket && navigationCurrent(ownedTicket)
  if (!own) { cancelAgentCreation(); invalidatePendingNavigation(); ++navigationGeneration.value }
  clearDisplayedSelection()
  if (route.name !== 'Main') return Promise.resolve(false)
  const ticket = own ? ownedTicket : {
    generation: navigationGeneration.value, account: userStore.captureSession(), path: route.fullPath
  }
  ticket.task = resolveMainTarget(ticket, own ? ticket.target : null)
  return ticket.task
}
function navigateMain(view, target = null, replace = false, creationTicket = null) {
  if (!mainAlive || route.name !== 'Main') return Promise.resolve(false)
  if (view === 'companion' && activeView.value !== 'companion' && tavernEntrance.state.phase !== ENTRANCE_PHASE.IDLE) return Promise.resolve(false)
  if (view === 'companion' && activeView.value !== 'companion') {
    viewBeforeTavern.value = activeView.value
    const selected = displayTarget.value
    chatBeforeTavern.value = selected?.kind === 'agent' ? { id: AI_ASSISTANT_CHAT_ID, sessionId: selected.sessionId }
      : selected?.kind === 'chat' ? chatStore.activeChat : null
  }
  if (creationFlight && creationTicket !== creationFlight) cancelAgentCreation()
  const state = readMainState(route.query)
  const location = mainLocation(view, route.query, {
    view: viewBeforeTavern.value, chatId: chatBeforeTavern.value?.id, sessionId: chatBeforeTavern.value?.sessionId,
    contactId: state.contactId, groupId: state.groupId
  }, target)
  invalidatePendingNavigation()
  const ticket = { generation: ++navigationGeneration.value, account: userStore.captureSession(), view, committed: false,
    from: route.fullPath, path: router.resolve(location).fullPath, target }
  if (creationTicket === creationFlight && creationTicket) creationTicket.generation = ticket.generation
  clearDisplayedSelection(); contentPending.value = Boolean(target) || view === 'companion'
  return new Promise(resolve => {
    ticket.finish = resolve; pendingNavigation = ticket
    const commit = async () => {
      let opened = false
      try {
        if (!navigationCurrent(ticket, true)) return
        ticket.committed = true
        if (route.fullPath !== ticket.path) await router[replace ? 'replace' : 'push'](location)
        if (creationTicket && creationTicket === creationFlight && route.fullPath === ticket.path) creationTicket.path = route.fullPath
        if (!navigationCurrent(ticket)) return
        opened = await (ticket.task || applyMainRoute(ticket))
        if (!navigationCurrent(ticket)) return
        opened = target ? opened : true
      } catch (error) { if (navigationCurrent(ticket, true)) ElMessage.error(error?.message || t('common.failed')) }
      finally {
        if (navigationCurrent(ticket, true)) contentPending.value = false
        if (pendingNavigation === ticket) pendingNavigation = null
        resolve(opened && navigationCurrent(ticket))
      }
    }
    if (view === 'companion') {
      const intent = navigationIntent.capture()
      enterTavern(() => {
        if (navigationIntent.current(intent)) commit()
        else {
          if (navigationCurrent(ticket, true)) contentPending.value = false
          if (pendingNavigation === ticket) pendingNavigation = null
          resolve(false)
        }
      })
    } else {
      navigationIntent.invalidate()
      if (tavernEntrance.state.phase !== ENTRANCE_PHASE.IDLE) tavernEntrance.cancel()
      commit()
    }
  })
}
// Public navigation is bare; content entries use the separate, ordered target commit.
const setActiveView = view => navigateMain(view)
function openMainTarget(target, { replace = false, creationTicket = null } = {}) {
  const view = { agent: 'ai', chat: 'chats', contact: 'contacts', group: 'groups', role: 'companion' }[target?.kind]
  if (!view || !readMainState(mainLocation(view, {}, {}, target).query).target) return Promise.resolve(false)
  return navigateMain(view, target, replace, creationTicket)
}
async function openContactConversation(contact) {
  if (!mainAlive || route.name !== 'Main' || !userStore.isLoggedIn) return false
  const request = ++contactRequest, context = captureMainContext()
  const current = () => request === contactRequest && context()
  try {
    const chat = await chatStore.createDirectChat(userStore.currentUser.id, contact, { select: false })
    if (!current() || !chat) return false
    return openMainTarget({ kind: 'chat', id: chat.id, chat })
  } catch (error) { if (current()) ElMessage.error(error?.message || t('common.failed')); return false }
}
const isAiChat = computed(() => activeView.value === 'ai' && displayTarget.value?.kind === 'agent' &&
  displayTarget.value.generation === navigationGeneration.value && String(displayTarget.value.owner) === String(userStore.currentUser?.id) &&
  sameAccountSession(displayTarget.value.account, userStore.captureSession()) && displayTarget.value.sessionId === (agentStore.sessionId || null) && chatStore.activeChat?.id === AI_ASSISTANT_CHAT_ID)
const isRoleConversation = computed(() => activeView.value === 'companion' && displayTarget.value?.kind === 'role' &&
  displayTarget.value.generation === navigationGeneration.value && String(displayTarget.value.owner) === String(userStore.currentUser?.id) &&
  sameAccountSession(displayTarget.value.account, userStore.captureSession()) && String(companionStore.rolesOwnerId) === String(userStore.currentUser?.id) &&
  String(displayTarget.value.id) === String(companionStore.activeRole?.id))
const mobileMiddleVisible = computed(() => {
  if (!isMobile.value) return false
  if (activeView.value === 'companion') return mobileRoleChatOpen.value && isRoleConversation.value
  if (activeView.value === 'ai') return isAiChat.value || Boolean(agentCreation.value) || contentPending.value || agentStore.switching
  return activeView.value === 'chats' && (contentPending.value || displayTarget.value?.kind === 'chat' && String(displayTarget.value.id) === String(chatStore.activeChat?.id))
})
const returnToMobileList = () => {
  showRightPanel.value = false
  if (activeView.value === 'companion') {
    mobileRoleChatOpen.value = false
    return
  }
  setActiveView(activeView.value)
}
provide('mobileMiddleVisible', mobileMiddleVisible)
provide('returnToMobileList', returnToMobileList)
provide('openRoleConversation', (callerCurrent = () => true) => {
  if (mainAlive && route.name === 'Main' && activeView.value === 'companion' && companionStore.activeRole && callerCurrent()) {
    return openMainTarget({ kind: 'role', id: companionStore.activeRole.id })
  }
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

// ESC/call cancellation before the stage commits must also settle its navigation
// promise. A legitimate committed own transition is not an external cancellation.
watch(() => tavernEntrance.state.phase, phase => {
  if (phase === ENTRANCE_PHASE.IDLE && pendingNavigation?.view === 'companion' && !pendingNavigation.committed) {
    navigationIntent.invalidate(); invalidatePendingNavigation(); ++navigationGeneration.value; contentPending.value = false
  }
}, { flush: 'sync' })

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

const openAiAssistant = () => openMainTarget({ kind: 'agent', sessionId: agentStore.sessionId || null })


// Welcome empty-state prompts use the same owned session, scope binding and SSE turn as the workbench.
// No persisted chat, attachment, KB selection or read authorization is fabricated here.
const agentProvidersStore = useAgentProvidersStore()
const { locale: welcomeLocale } = useI18n()
const welcomeZh = computed(() => String(welcomeLocale.value || '').startsWith('zh'))
const WELCOME_MAX_FILES = 4
const WELCOME_MAX_FILE_BYTES = 5 * 1024 * 1024
const welcomeDraft = ref(''), welcomeBusy = ref(false), welcomeError = ref('')
const welcomeFiles = ref([])
const welcomeOptions = ref({ webSearchEnabled: false, collaborationEnabled: false })
const welcomeProvidersOpen = ref(false)
const WELCOME_EMPTY_VIEWS = new Set(['chats', 'contacts', 'groups', 'ai'])
let welcomeRequest = 0, welcomeDestination = null, welcomePrepared = null
let welcomeProvidersRequest = 0, welcomeProvidersOwner = null
const isWelcomeEmptyView = (view = activeView.value) =>
  WELCOME_EMPTY_VIEWS.has(view) &&
  !displayTarget.value && !contentPending.value &&
  !chatStore.activeChat &&
  !isAiChat.value &&
  !(view === 'contacts' && (selectedContactId.value != null || Boolean(route.query?.contactId))) &&
  !(view === 'groups' && (selectedGroupId.value != null || Boolean(route.query?.groupId)))
const welcomeModelConfiguration = computed(() =>
  agentProvidersStore.configurationFor(agentStore.activeProviderId)
)
const welcomeActiveChannel = computed(() => welcomeModelConfiguration.value.provider || null)
const welcomeActiveProviderId = computed(() =>
  welcomeActiveChannel.value?.id ?? null
)
const welcomeModelLabel = computed(() => {
  const channel = welcomeActiveChannel.value
  return channel ? [channel.displayName || channel.provider, channel.defaultModel].filter(Boolean).join(' · ') : ''
})
const welcomeEffortLabel = computed(() =>
  welcomeZh.value
    ? '使用供应商默认思考档位；当前不提供独立调节。'
    : 'Uses the provider’s default reasoning effort; separate adjustment is not available.'
)
const welcomeEffortShort = computed(() => welcomeZh.value ? '默认' : 'default')
const syncWelcomeProviders = async (ownerKey) => {
  if (!mainAlive || route.name !== 'Main' || !userStore.isLoggedIn || !isWelcomeEmptyView() || agentProvidersStore.loading) return
  const req = ++welcomeProvidersRequest
  const account = userStore.captureSession()
  try {
    const fetched = await agentProvidersStore.fetchAll()
    if (!mainAlive || req !== welcomeProvidersRequest || !sameAccountSession(account, userStore.captureSession())) return
    if (fetched && !agentProvidersStore.lastError) {
      welcomeProvidersOwner = ownerKey
      if (agentStore.activeProviderId != null && !agentProvidersStore.chatProviders.some((p) => String(p.id) === String(agentStore.activeProviderId))) {
        agentStore.setActiveProviderId(agentProvidersStore.defaultProvider?.id ?? null)
      }
    }
  } catch {
    // Keep store error state intact; never fabricate fallback channels.
  }
}
const handleWelcomeAddAttachment = (picked) => {
  if (welcomeBusy.value || agentStore.streaming || agentStore.switching) return
  const incoming = Array.isArray(picked) ? picked.filter(Boolean) : []
  if (!incoming.length) return
  welcomeError.value = ''
  if (welcomeFiles.value.length + incoming.length > WELCOME_MAX_FILES) {
    welcomeError.value = welcomeZh.value ? '单轮最多附加 4 个文件' : 'Up to 4 files per turn'
    return
  }
  if (incoming.some((file) => !(file instanceof File) || file.size > WELCOME_MAX_FILE_BYTES)) {
    welcomeError.value = welcomeZh.value ? '单个文件不能超过 5MB' : 'Each file must be 5 MB or smaller'
    return
  }
  welcomeFiles.value = [...welcomeFiles.value, ...incoming]
}
const handleWelcomeRemoveAttachment = (file, index) => {
  if (welcomeBusy.value || agentStore.streaming || agentStore.switching) return
  welcomeError.value = ''
  if (typeof index === 'number' && index >= 0 && index < welcomeFiles.value.length) {
    welcomeFiles.value = welcomeFiles.value.filter((_, i) => i !== index)
    return
  }
  welcomeFiles.value = welcomeFiles.value.filter((item) => item !== file)
}
const handleWelcomeSelectProvider = (id) => {
  if (id === 'settings') {
    if (userStore.isLoggedIn) welcomeProvidersOpen.value = true
    return
  }
  if (welcomeBusy.value || agentStore.streaming || agentStore.switching) return
  const matched = agentProvidersStore.chatProviders.find((p) => String(p.id) === String(id))
  if (matched) agentStore.setActiveProviderId(matched.id)
}
const handleWelcomeManageProviders = () => {
  if (!mainAlive || !userStore.isLoggedIn || welcomeBusy.value || agentStore.streaming || agentStore.switching) return
  welcomeProvidersOpen.value = true
}
const handleWelcomeUpdateOptions = (next) => {
  if (!next || typeof next !== 'object') return
  welcomeOptions.value = {
    webSearchEnabled: Boolean(next.webSearchEnabled),
    collaborationEnabled: Boolean(next.collaborationEnabled)
  }
}
watch(() => [route.fullPath, chatStore.activeChat?.id, selectedContactId.value, selectedGroupId.value], ([path, chatId, contactId, groupId]) => {
  if (welcomeDestination === path && (!chatId || chatId === AI_ASSISTANT_CHAT_ID) && contactId == null && groupId == null) return
  welcomeRequest++; welcomeDestination = null; welcomeBusy.value = false
}, { flush: 'sync' })
watch(() => [navigationGeneration.value, route.name, route.fullPath, chatStore.activeChat?.id, selectedContactId.value, selectedGroupId.value], ([generation, name, path, chatId, contactId, groupId]) => {
  if (!handoffBusy.value && handoffDestination === null && handoffSessionId === null) return
  const transition = handoffTransition
  // Only this request's exact from→owned-target navigation may advance its generation.
  // Generic callers and any later same-item/ABA navigation keep the ordinary guard.
  const ownTransition = transition && mainAlive && name === 'Main' &&
    transition.request === handoffRequest && handoffTransitionTicket === handoffRequest &&
    generation === transition.generation && handoffSourceGeneration === transition.fromGeneration &&
    handoffTargetGeneration === transition.generation && handoffSessionId === transition.sid &&
    sameAccountSession(transition.account, userStore.captureSession()) &&
    (path === transition.from || path === transition.path) && contactId == null && groupId == null &&
    (!chatId || chatId === AI_ASSISTANT_CHAT_ID || path === transition.from && String(chatId) === String(handoffStartChatId))
  if (ownTransition) return
  if (name === 'Main' && (generation === handoffSourceGeneration || generation === handoffTargetGeneration) &&
    !shouldCancelHandoffOnNavigation({
      destination: handoffDestination, path, chatId, contactId, groupId,
      aiChatId: AI_ASSISTANT_CHAT_ID, startPath: handoffStartPath, startChatId: handoffStartChatId
    })) return
  resetHandoffState()
}, { flush: 'sync' })
watch(() => agentStore.sessionId, (sid) => {
  if (handoffSessionId !== null && sid !== handoffSessionId) {
    resetHandoffState()
  }
}, { flush: 'sync' })
watch(
  () => {
    const id = userStore.currentUser?.id
    return [id == null ? '' : typeof id === 'symbol' ? id : String(id), userStore.token]
  },
  (nextOwner, prevOwner) => {
    if (Array.isArray(nextOwner) && Array.isArray(prevOwner) && Object.is(nextOwner[0], prevOwner[0]) && Object.is(nextOwner[1], prevOwner[1])) return
    welcomeRequest++; welcomeDestination = null
    welcomeProvidersRequest++; welcomeProvidersOwner = null
    welcomeDraft.value = ''; welcomeError.value = ''; welcomeBusy.value = false
    welcomeFiles.value = []
    welcomeOptions.value = { webSearchEnabled: false, collaborationEnabled: false }
    welcomePrepared = null
    welcomeProvidersOpen.value = false
    resetHandoffState()
  },
  { flush: 'sync' }
)
watch(
  () => [userStore.isLoggedIn, userStore.currentUser?.id, userStore.currentUser, userStore.token, agentProvidersStore.accountEpoch, activeView.value, displayTarget.value, contentPending.value, chatStore.activeChat?.id, selectedContactId.value, selectedGroupId.value],
  () => {
    if (!userStore.isLoggedIn || !isWelcomeEmptyView()) return
    const id = userStore.currentUser?.id
    const ownerKey = [id == null ? '' : typeof id === 'symbol' ? id : String(id), userStore.token, agentProvidersStore.accountEpoch]
    if (Array.isArray(welcomeProvidersOwner) && Object.is(welcomeProvidersOwner[0], ownerKey[0]) && Object.is(welcomeProvidersOwner[1], ownerKey[1]) && Object.is(welcomeProvidersOwner[2], ownerKey[2])) return
    void syncWelcomeProviders(ownerKey)
  },
  { immediate: true, flush: 'post' }
)

// Manual workbench handoff from regular chat private AI extraction:
// reuses an already-synced session (or creates one if needed), commits an explicit owned AI target,
// waits for AgentChatView mount/hydration, then preselects scope and draft (never auto-confirms or sends).
const handleChatAiHandoff = async ({ chat, title, draftText, sid: syncedSid = null, attachmentId = null, attachmentName = '', taskCount = 0 } = {}) => {
  if (!chat?.id || !draftText || !mainAlive || route.name !== 'Main' || !userStore.isLoggedIn) return
  if (handoffBusy.value || agentStore.streaming || agentStore.switching || tavernEntrance.state.phase !== ENTRANCE_PHASE.IDLE) {
    ElMessage.warning(t('chat.ai.handoffBusy'))
    return
  }
  if (activeView.value !== 'chats' || displayTarget.value?.kind !== 'chat' ||
    String(displayTarget.value.id) !== String(chat.id) || String(chatStore.activeChat?.id) !== String(chat.id)) {
    ElMessage.error(t('chat.ai.handoffFailed'))
    return
  }

  const request = ++handoffRequest
  const account = userStore.captureSession(), sourceCurrent = captureMainContext()
  const startChatId = chat.id, startPath = route.fullPath, sourceGeneration = navigationGeneration.value
  const targets = resolveHandoffTargets(chat, userStore.currentUser?.id)
  const sameAccount = () => mainAlive && sameAccountSession(account, userStore.captureSession())
  const stillOnSource = () =>
    request === handoffRequest && sourceCurrent() && sameAccount() &&
    navigationGeneration.value === sourceGeneration &&
    String(chatStore.activeChat?.id) === String(startChatId) &&
    tavernEntrance.state.phase === ENTRANCE_PHASE.IDLE
  const stillOnAi = sid =>
    request === handoffRequest && sameAccount() && route.name === 'Main' &&
    activeView.value === 'ai' && navigationGeneration.value === handoffTargetGeneration &&
    handoffDestination !== null && route.fullPath === handoffDestination &&
    handoffSessionId === sid && agentStore.sessionId === sid &&
    isAiChat.value && displayTarget.value?.sessionId === sid &&
    tavernEntrance.state.phase === ENTRANCE_PHASE.IDLE

  handoffDestination = null
  handoffSessionId = null
  handoffTransitionTicket = null
  handoffTransition = null
  handoffStartPath = startPath
  handoffStartChatId = startChatId
  handoffSourceGeneration = sourceGeneration
  handoffTargetGeneration = null
  handoffBusy.value = true
  try {
    let sid = syncedSid
    if (sid) {
      await agentStore.switchSession(sid)
      agentStore.loadSessions().catch(() => {})
    } else {
      sid = await agentStore.newSession(title, stillOnSource)
    }
    if (!stillOnSource()) return
    if (agentStore.sessionId !== sid) {
      ElMessage.error(t('chat.ai.handoffFailed'))
      return
    }
    const target = { kind: 'agent', sessionId: sid, verified: true }
    handoffSessionId = sid
    handoffDestination = router.resolve(mainLocation('ai', route.query, {}, target)).fullPath
    handoffTargetGeneration = sourceGeneration + 1
    handoffTransition = { request, account, sid, from: startPath, path: handoffDestination,
      fromGeneration: sourceGeneration, generation: handoffTargetGeneration }
    handoffTransitionTicket = request
    let opened = false
    try {
      opened = await openMainTarget(target)
    } finally {
      if (handoffTransitionTicket === request) { handoffTransitionTicket = null; handoffTransition = null }
    }
    if (!opened || !stillOnAi(sid)) {
      if (request === handoffRequest && sameAccount()) ElMessage.error(t('chat.ai.handoffFailed'))
      return
    }
    await nextTick()
    if (!stillOnAi(sid)) return
    const prepared = await middlePanelRef.value?.prepareAgentHandoff({
      sid, targets, chatType: chat.type, draftText, attachmentId, attachmentName, taskCount,
      isCurrent: () => stillOnAi(sid)
    })
    if (!prepared && stillOnAi(sid)) ElMessage.error(t('chat.ai.handoffFailed'))
  } catch {
    if (request === handoffRequest && sameAccount()) ElMessage.error(t('chat.ai.handoffFailed'))
  } finally {
    if (request === handoffRequest) {
      handoffDestination = null
      handoffSessionId = null
      handoffTransitionTicket = null
      handoffTransition = null
      handoffStartPath = null
      handoffStartChatId = null
      handoffSourceGeneration = null
      handoffTargetGeneration = null
      handoffBusy.value = false
    }
  }
}
const sendWelcomePrompt = async (value, payload = {}) => {
  const text = typeof value === 'string' ? value.trim() : ''
  if (!text || Array.from(text).length > 4000 || !mainAlive || route.name !== 'Main' || !isWelcomeEmptyView(activeView.value) || tavernEntrance.state.phase !== ENTRANCE_PHASE.IDLE || !userStore.isLoggedIn || welcomeBusy.value || agentStore.streaming || agentStore.switching) return
  const rawFiles = Array.isArray(payload?.files) ? payload.files : welcomeFiles.value
  if (rawFiles.length > WELCOME_MAX_FILES) {
    welcomeError.value = welcomeZh.value ? '单轮最多附加 4 个文件' : 'Up to 4 files per turn'
    return
  }
  if (rawFiles.some((file) => !(file instanceof File) || file.size > WELCOME_MAX_FILE_BYTES)) {
    welcomeError.value = welcomeZh.value ? '单个文件不能超过 5MB' : 'Each file must be 5 MB or smaller'
    return
  }
  const submittedFiles = [...rawFiles]
  const rawOptions = payload?.options && typeof payload.options === 'object' ? payload.options : welcomeOptions.value
  const submittedOptions = {
    webSearchEnabled: Boolean(rawOptions?.webSearchEnabled),
    collaborationEnabled: Boolean(rawOptions?.collaborationEnabled)
  }
  if (welcomeModelConfiguration.value.state !== 'configured') { welcomeError.value = t('agent.providers.configuration.' + welcomeModelConfiguration.value.state); return }
  const entryView = activeView.value
  const request = ++welcomeRequest, original = welcomeDraft.value, account = userStore.captureSession(), originCurrent = captureMainContext()
  const sameAccount = () => mainAlive && sameAccountSession(account, userStore.captureSession())
  const preparing = () => request === welcomeRequest && originCurrent() && activeView.value === entryView && isWelcomeEmptyView(activeView.value) && tavernEntrance.state.phase === ENTRANCE_PHASE.IDLE
  let sid, turnCurrent = preparing
  welcomeBusy.value = true; welcomeError.value = ''
  try {
    const workspace = useAgentWorkspaceStore()
    const canReusePrepared =
      Boolean(welcomePrepared?.sid) &&
      welcomePrepared.accountRevision === account.revision &&
      welcomePrepared.accountOwner === account.owner &&
      agentStore.sessionId === welcomePrepared.sid
    if (canReusePrepared) {
      sid = welcomePrepared.sid
      const needsWorkspaceLoad =
        workspace.sessionId !== sid ||
        (welcomePrepared.uploadedByFile.size > 0 && workspace.attachments.length === 0)
      if (needsWorkspaceLoad) {
        if (!preparing() || agentStore.sessionId !== sid) return
        await workspace.load(sid)
        if (!preparing() || agentStore.sessionId !== sid) return
      }
    } else {
      if (!preparing()) return
      sid = await agentStore.newSession(undefined, preparing)
      if (!preparing() || agentStore.sessionId !== sid) return
      workspace.select(sid)
      await workspace.loadScope(sid, preparing)
      if (!preparing() || agentStore.sessionId !== sid) return
      welcomePrepared = {
        sid,
        accountRevision: account.revision,
        accountOwner: account.owner,
        uploadedByFile: new Map()
      }
    }
    const attachmentIds = []
    for (const file of submittedFiles) {
      if (!preparing() || agentStore.sessionId !== sid) return
      const cachedId = welcomePrepared.uploadedByFile.get(file)
      const reusable = cachedId && workspace.sessionId === sid && workspace.attachments.some((item) => item.id === cachedId)
      if (reusable) {
        if (!attachmentIds.includes(cachedId)) attachmentIds.push(cachedId)
        continue
      }
      const stored = await workspace.upload(sid, file)
      if (!preparing() || agentStore.sessionId !== sid) return
      const storedId = typeof stored?.id === 'string' ? stored.id.trim() : ''
      if (!storedId) {
        throw new Error(welcomeZh.value ? '附件上传未返回有效 ID，已取消发送' : 'Attachment upload did not return a valid ID')
      }
      welcomePrepared.uploadedByFile.set(file, storedId)
      if (!attachmentIds.includes(storedId)) attachmentIds.push(storedId)
    }
    if (!preparing() || agentStore.sessionId !== sid) return
    if (submittedFiles.length > 0 && attachmentIds.length !== submittedFiles.length) {
      throw new Error(welcomeZh.value ? '附件未能全部上传，已取消发送' : 'Not all attachments were uploaded')
    }
    const target = { kind: 'agent', sessionId: sid, verified: true }
    welcomeDestination = router.resolve(mainLocation('ai', route.query, {}, target)).fullPath
    const pending = openMainTarget(target), generation = navigationGeneration.value
    const opened = await pending
    if (!opened || generation !== navigationGeneration.value || request !== welcomeRequest || !sameAccount() || !isAiChat.value || tavernEntrance.state.phase !== ENTRANCE_PHASE.IDLE || agentStore.sessionId !== sid || agentStore.streaming || agentStore.switching) return
    turnCurrent = captureMainContext(); welcomeDestination = null
    const live = await agentStore.sendMessage(text, {
      attachmentIds,
      webSearchEnabled: submittedOptions.webSearchEnabled,
      collaborationEnabled: submittedOptions.collaborationEnabled
    })
    if (!turnCurrent() || !sameAccount() || agentStore.sessionId !== sid) return
    const hasUserMessage = Boolean(
      live &&
      typeof live.userMessageId === 'string' &&
      live.userMessageId &&
      Array.isArray(agentStore.messages) &&
      agentStore.messages.some((msg) => msg?.role === 'user' && msg.id === live.userMessageId)
    )
    if (!hasUserMessage) {
      throw new Error(
        agentStore.lastError?.message ||
        (welcomeZh.value ? '消息未能发送，已保留草稿，请重试' : 'Message was not sent; draft preserved for retry')
      )
    }
    const hasServerTrace = Array.isArray(live.trace) && live.trace.some(
      (entry) => entry && !entry.transport && entry.scope !== 'transport'
    )
    const serverAccepted = Boolean(
      hasServerTrace ||
      live.status === 'done' ||
      live.finishReason != null ||
      live.resumable === true ||
      (typeof live.content === 'string' && live.content.length > 0) ||
      (live.error && !live.error.transport && live.error.scope !== 'transport')
    )
    if (!serverAccepted) {
      const transportEntry = Array.isArray(live.trace)
        ? live.trace.findLast((entry) => entry && (entry.transport || entry.scope === 'transport') && entry.message)
        : null
      throw new Error(
        agentStore.lastError?.message ||
        transportEntry?.message ||
        (welcomeZh.value ? '消息未能送达服务端，已保留草稿，请重试' : 'Message did not reach the server; draft preserved for retry')
      )
    }
    if (welcomeDraft.value === original) welcomeDraft.value = ''
    const submittedSet = new Set(submittedFiles)
    welcomeFiles.value = welcomeFiles.value.filter((file) => !submittedSet.has(file))
    welcomePrepared = null
  } catch (err) {
    if (request !== welcomeRequest || !turnCurrent() || !sameAccount() || sid && agentStore.sessionId !== sid) return
    welcomeError.value = err?.response?.data?.message || err?.message || t('common.failed')
    if (isAiChat.value) ElMessage.error(welcomeError.value)
  } finally {
    if (request === welcomeRequest) { welcomeBusy.value = false; welcomeDestination = null }
  }
}

const agentHistoryFocusSignal = ref(0)
const focusAgentHistory = () => {
  if (activeView.value !== 'ai') return
  if (isMobile.value) setActiveView('ai')
  else if (listCollapsed.value) listCollapsed.value = false
  agentHistoryFocusSignal.value++
}

const creatingAgentSession = ref(false), agentCreation = shallowRef(null)
let creationFlight = null, creationRequest = 0
function cancelAgentCreation() {
  const flight = creationFlight
  if (flight) {
    flight.controller.abort()
    creationFlight = null
    ++creationRequest
  }
  agentCreation.value = null; creatingAgentSession.value = false
}
function creationCurrent(flight) {
  return mainAlive && creationFlight === flight && !flight.controller.signal.aborted && route.name === 'Main' &&
    activeView.value === 'ai' && flight.generation === navigationGeneration.value && route.fullPath === flight.path &&
    sameAccountSession(flight.account, userStore.captureSession())
}
async function performAgentCreation(flight) {
  if (!creationCurrent(flight) || creatingAgentSession.value) return
  const current = () => creationCurrent(flight)
  const paint = creationPaintBarrier({ signal: flight.controller.signal })
  creatingAgentSession.value = true
  agentCreation.value = { id: flight.id, parentSessionId: flight.parentSessionId, sessionId: flight.sid, phase: 'creating', error: '' }
  try {
    // This overlay is outside Middle's target branches. It must paint before
    // POST or an immediate response can replace the content underneath it.
    await nextTick(); await paint.painted()
    if (!current()) return
    if (!flight.sid) {
      const sid = await agentStore.newSession(flight.title, current, {
        parentSessionId: flight.parentSessionId, creationRequestId: flight.creationRequestId, signal: flight.controller.signal
      })
      // A late create stays in owned history, never deleted or selected again.
      if (!current() || sid !== agentStore.sessionId) return
      flight.sid = sid
    }
    agentCreation.value = { ...agentCreation.value, sessionId: flight.sid, phase: 'hydrating' }
    const opened = await openMainTarget({ kind: 'agent', sessionId: flight.sid, verified: true }, { creationTicket: flight })
    if (!current()) return
    if (!opened || !isAiChat.value || agentStore.sessionId !== flight.sid) throw new Error(t('common.failed'))
    await nextTick()
    const ready = await middlePanelRef.value?.waitForAgentReady(flight.sid, current)
    if (!current()) return
    if (!ready) throw new Error(t('common.failed'))
    await nextTick(); await paint.reveal()
    if (!current() || !isAiChat.value || agentStore.sessionId !== flight.sid) return
    cancelAgentCreation()
    ElMessage.success(t(flight.parentSessionId == null ? 'agent.history.created' : 'agent.history.childCreated'))
    return flight.sid
  } catch (err) {
    if (current()) {
      // Keep the same loader visible before presenting an immediate request failure.
      try { await paint.reveal() } catch { /* an invalidated intent owns no error surface */ }
      if (!current()) return
      // Retain a confirmed sid on hydration failure: retry opens the same
      // server-created session, not a second POST. Previous drafts stay owned.
      agentCreation.value = { ...agentCreation.value, phase: 'error', error: err?.response?.data?.message || err?.message || t('common.failed') }
    }
  } finally { if (creationFlight === flight) creatingAgentSession.value = false }
}
const newAgentSession = (options = {}) => {
  const parentSessionId = options?.parentSessionId ?? null
  if (parentSessionId != null && (!agentStore.sessions.some(s => s.sessionId === parentSessionId && s.parentSessionId == null) || agentStore.isDeletingSession(parentSessionId))) return
  if (!mainAlive || route.name !== 'Main' || activeView.value !== 'ai' || !userStore.isLoggedIn || creatingAgentSession.value || agentStore.streaming || agentStore.switching) return
  cancelAgentCreation()
  useExternalTerminalStore().select(null)
  const flight = creationFlight = { id: ++creationRequest, account: userStore.captureSession(), parentSessionId, sid: null,
    title: t('agent.title'), creationRequestId: globalThis.crypto.randomUUID(),
    generation: navigationGeneration.value + 1, path: route.fullPath, controller: new AbortController() }
  // Arm before invalidating display ownership; no welcome/empty frame escapes.
  agentCreation.value = { id: flight.id, parentSessionId, sessionId: null, phase: 'creating', error: '' }
  invalidatePendingNavigation(); ++navigationGeneration.value; clearDisplayedSelection()
  return performAgentCreation(flight)
}
const retryAgentCreation = () => creationFlight && agentCreation.value?.phase === 'error' ? performAgentCreation(creationFlight) : undefined
const dismissAgentCreation = async () => {
  const flight = creationFlight
  if (!flight || creatingAgentSession.value || !creationCurrent(flight)) return false
  const destination = mainLocation('ai', route.query, {}, null)
  const path = router.resolve(destination).fullPath
  if (route.fullPath === path) { cancelAgentCreation(); return true }
  try {
    await router.replace(destination)
    if (route.name !== 'Main' || route.fullPath !== path || !sameAccountSession(flight.account, userStore.captureSession())) return false
    if (creationFlight === flight) cancelAgentCreation()
    return true
  } catch (error) {
    if (creationFlight === flight && creationCurrent(flight)) {
      agentCreation.value = { ...agentCreation.value, phase: 'error', error: error?.message || t('common.failed') }
    }
    return false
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
      Promise.resolve(setActiveView('chats')).then(async opened => {
        if (!opened) return
        const current = captureMainContext()
        if (!current() || activeView.value !== 'chats') return
        if (!isMobile.value && listCollapsed.value) toggleList()
        await nextTick()
        if (!current() || activeView.value !== 'chats') return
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
      setActiveView('ai')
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
  if (!mainAlive || route.name !== 'Main') return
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
  if (!mainAlive || route.name !== 'Main' || event.defaultPrevented || event.isComposing || hasBlockingOverlay()) return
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
    setActiveView('ai')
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
provide('messageLocation', messageLocation)
provide('locateMessage', async message => {
  if (!message || !mainAlive || route.name !== 'Main') return
  const chat = chatStore.sortedChats.find(c => String(c.id) === String(message.chatId) && c.id !== AI_ASSISTANT_CHAT_ID && c.type !== 'AI')
  const account = userStore.captureSession(), pending = openMainTarget({ kind: 'chat', id: message.chatId, chat }), generation = navigationGeneration.value
  const opened = await pending
  if (opened && generation === navigationGeneration.value && sameAccountSession(account, userStore.captureSession()) && activeView.value === 'chats' && String(displayTarget.value?.id) === String(message.chatId)) {
    messageLocation.value = { ...message, request: navigationGeneration.value }
  }
})
provide('toggleRightPanel', toggleRightPanel)
provide('showRightPanel', showRightPanel)
provide('isMobile', isMobile)
provide('activeView', activeView)
provide('setActiveView', setActiveView)
provide('displayTarget', displayTarget)
provide('navigationGeneration', navigationGeneration)
provide('captureMainContext', captureMainContext)
provide('openMainTarget', openMainTarget)
provide('openAiAssistant', openAiAssistant)
provide('openContactConversation', openContactConversation)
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
provide('agentCreation', agentCreation)
provide('retryAgentCreation', retryAgentCreation)
provide('dismissAgentCreation', dismissAgentCreation)

// Sibling panes share this ancestor-owned dispatcher, never ChatView's private state.
// Opening an existing panel does not send a turn, confirm scope, or save anything.
const workbenchActions = new Set(['providers', 'knowledge', 'memory', 'tune', 'scope', 'workspace', 'files', 'tasks', 'mcp', 'artifacts'])
let workbenchActionGeneration = 0
// Values alone cannot detect ai→other→ai or A→B→A during an await.
watch(() => [navigationGeneration.value, activeView.value, agentStore.sessionId, userStore.currentUser?.id, userStore.token], () => {
  ++workbenchActionGeneration
}, { flush: 'sync' })
onUnmounted(() => { ++workbenchActionGeneration })
const openWorkbenchAction = async (action, context = {}) => {
  if (!workbenchActions.has(action)) return false
  if (!mainAlive || route.name !== 'Main' || activeView.value !== 'ai' || !userStore.isLoggedIn || !context || typeof context !== 'object') return false
  if (context.ownerId != null && String(context.ownerId) !== String(userStore.currentUser?.id)) return false
  if (Object.hasOwn(context, 'sessionId') && String(context.sessionId ?? '') !== String(agentStore.sessionId ?? '')) return false
  const account = userStore.captureSession(), sid = agentStore.sessionId
  let current = captureMainContext()
  try {
    if (!isAiChat.value) {
      const pending = openAiAssistant(), navigation = navigationGeneration.value
      const opened = await pending
      if (!opened || navigation !== navigationGeneration.value || !sameAccountSession(account, userStore.captureSession()) || agentStore.sessionId !== sid) return false
    }
    const generation = ++workbenchActionGeneration, target = displayTarget.value, contextCurrent = captureMainContext()
    current = () => contextCurrent() && generation === workbenchActionGeneration && target === displayTarget.value && isAiChat.value && agentStore.sessionId === sid
    await nextTick()
    if (!current()) return false
    return middlePanelRef.value?.openWorkbenchAction(action) ?? false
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
  const pending = setActiveView('groups'), generation = navigationGeneration.value, account = userStore.captureSession()
  const opened = await pending
  if (opened && mainAlive && generation === navigationGeneration.value && sameAccountSession(account, userStore.captureSession()) && route.name === 'Main' && activeView.value === 'groups') createGroupSignal.value += 1
}
provide('requestCreateGroup', requestCreateGroup)

// Which contact / group the directory panes have selected. The middle pane
// shows that record's detail card (Prism c2 / c3); null keeps the old view.
provide('selectedContactId', selectedContactId)
provide('selectedGroupId', selectedGroupId)
watch([selectedContactId, selectedGroupId], ([contactId, groupId]) => {
  if (syncingSelection || !mainAlive || route.name !== 'Main') return
  const target = activeView.value === 'contacts' && contactId ? { kind: 'contact', id: contactId }
    : activeView.value === 'groups' && groupId ? { kind: 'group', id: groupId } : null
  // One ordered commit, not competing ref→query and route→ref replace writers.
  navigateMain(activeView.value, target, true)
}, { flush: 'sync' })
watch(() => [route.name, route.fullPath], () => {
  // This owned first-sid replacement changes only its address, not its UI intent.
  if (pendingCanonical && route.fullPath === pendingCanonical.path && canonicalCurrent(pendingCanonical)) return
  if (tavernEntrance.state.phase !== ENTRANCE_PHASE.IDLE && (route.name !== 'Main' || activeView.value !== 'companion')) {
    navigationIntent.invalidate(); tavernEntrance.cancel()
  }
  const owned = pendingNavigation && navigationCurrent(pendingNavigation) ? pendingNavigation : null
  applyMainRoute(owned)
}, { immediate: true, flush: 'sync' })
watch(() => [userStore.currentUser?.id, userStore.token], () => {
  cancelAgentCreation(); invalidatePendingNavigation(); ++navigationGeneration.value; clearDisplayedSelection()
}, { flush: 'sync' })
watch(() => agentStore.sessionId, async (sid, previous) => {
  const before = displayTarget.value
  if (!sid || previous || before?.kind !== 'agent' || before.sessionId || before.generation !== navigationGeneration.value ||
    activeView.value !== 'ai' || chatStore.activeChat?.id !== AI_ASSISTANT_CHAT_ID || !sameAccountSession(before.account, userStore.captureSession())) return
  const promoted = { ...before, sessionId: sid }
  displayTarget.value = promoted
  const location = mainLocation('ai', route.query, {}, { kind: 'agent', sessionId: sid })
  const ticket = { target: promoted, sid, account: before.account, generation: before.generation, from: route.fullPath, path: router.resolve(location).fullPath }
  pendingCanonical = ticket
  try {
    if (canonicalCurrent(ticket) && ticket.path !== ticket.from) await router.replace(location)
    if (!canonicalCurrent(ticket)) return
  } catch (error) { if (canonicalCurrent(ticket)) ElMessage.error(error?.message || t('common.failed')) }
  finally { if (pendingCanonical === ticket) pendingCanonical = null }
}, { flush: 'sync' })
watch(() => [chatStore.activeChat?.id, agentStore.sessionId], () => {
  if (!mainAlive || route.name !== 'Main' || !displayTarget.value) return
  const target = displayTarget.value
  const lost = target.kind === 'agent' ? chatStore.activeChat?.id !== AI_ASSISTANT_CHAT_ID || target.sessionId !== (agentStore.sessionId || null)
    : target.kind === 'chat' ? String(target.id) !== String(chatStore.activeChat?.id) : false
  // RoleList owns its asynchronous role-data transition; that is not navigation.
  if (lost) { cancelAgentCreation(); invalidatePendingNavigation(); ++navigationGeneration.value; clearDisplayedSelection() }
}, { flush: 'sync' })

// Title-bar and palette actions open the same contact dialog.
const addContactSignal = ref(0)
provide('addContactSignal', addContactSignal)
provide('requestAddContact', async () => {
  const pending = setActiveView('contacts'), generation = navigationGeneration.value, account = userStore.captureSession()
  const opened = await pending
  if (opened && mainAlive && generation === navigationGeneration.value && sameAccountSession(account, userStore.captureSession()) && route.name === 'Main' && activeView.value === 'contacts') addContactSignal.value += 1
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
  const identityToken = contactStore.captureIdentityRevision(), account = userStore.captureSession()
  const currentSync = () => mainAlive && sameAccountSession(account, userStore.captureSession()) && userStore.currentUser?.id === userId && contactStore.isIdentityRevisionCurrent(identityToken)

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
  border-left: 0;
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
