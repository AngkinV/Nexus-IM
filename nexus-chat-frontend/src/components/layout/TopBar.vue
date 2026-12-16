<template>
  <!-- Shared window chrome; module actions stay separate from AI session actions. -->
  <header
    class="top-bar workbench-app-bar drag-region shrink-0 h-14 bg-surface/90 backdrop-blur-md border-b border-outline-variant/30 flex items-center justify-between px-space-lg select-none"
    :class="{ 'module-bar': activeView !== 'ai', 'wb-mac': isElectron && isMac }"
  >
    <div class="wb-titlebar-left flex items-center gap-space-sm font-label-md text-label-md text-on-surface-variant min-w-0">
      <div class="wb-app-brand no-drag">
        <div class="wb-brand-mark" aria-hidden="true">
          <svg viewBox="0 0 16 16" fill="none" xmlns="http://www.w3.org/2000/svg"><path d="M3.25 12.75V3.25H5.2L10.8 10.65V3.25H12.75V12.75H10.8L5.2 5.35V12.75H3.25Z" fill="currentColor" /></svg>
        </div>
        <span class="wb-brand-name">Nexus</span>
        <button
          v-if="activeView === 'ai'"
          class="wb-brand-edit"
          type="button"
          :disabled="creatingAgentSession || agentStore.streaming || agentStore.switching"
          :title="`${$t('agent.history.newConversation')} · ${shortcutModifier}N`"
          :aria-label="$t('agent.history.newConversation')"
          @click="newAgentSession"
        >
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="m16.862 4.487 1.687-1.688a1.875 1.875 0 1 1 2.652 2.652L10.582 16.07a4.5 4.5 0 0 1-1.897 1.13L6 18l.8-2.685a4.5 4.5 0 0 1 1.13-1.897l8.932-8.931Zm0 0L19.5 7.125M18 14v4.75A2.25 2.25 0 0 1 15.75 21H5.25A2.25 2.25 0 0 1 3 18.75V8.25A2.25 2.25 0 0 1 5.25 6H10" stroke-linecap="round" stroke-linejoin="round" /></svg>
        </button>
        <button
          v-else
          class="wb-brand-edit"
          type="button"
          :title="brandActionLabel"
          :aria-label="brandActionLabel"
          @click="handleBrandAction"
        >
          <span class="material-symbols-outlined text-[16px]" aria-hidden="true">{{ brandActionIcon }}</span>
        </button>
      </div>
      <div class="wb-brand-divider" aria-hidden="true"></div>
      <button
        v-if="!isMobile && (navCollapsed || listCollapsed)"
        class="no-drag quick-expand-btn"
        type="button"
        data-nav-toggle
        aria-controls="primary-navigation"
        :aria-expanded="!navCollapsed"
        :title="navCollapsed ? $t('rail.expand') : $t('rail.collapse')"
        :aria-label="navCollapsed ? $t('rail.expand') : $t('rail.collapse')"
        @click="toggleNav"
      >
        <span class="material-symbols-outlined text-[18px]" aria-hidden="true">{{ navCollapsed ? 'dock_to_right' : 'dock_to_left' }}</span>
      </button>
      <el-button
        v-if="isMobile && mobileMiddleVisible"
        text
        circle
        class="mobile-list-back no-drag"
        :aria-label="$t('common.back')"
        :title="$t('common.back')"
        @click="returnToMobileList"
      >
        <span class="material-symbols-outlined" aria-hidden="true">arrow_back</span>
      </el-button>
      <div class="wb-breadcrumb">
        <span class="workspace-prefix wb-bc-root">{{ $t('topBar.workspace') }}</span>
        <span class="workspace-prefix wb-bc-sep" aria-hidden="true">›</span>
        <span class="wb-workspace-title truncate">{{ title }}</span>
      </div>

      <!-- Live view-mode pill: both collapse states at a glance. -->
      <div class="view-mode-pill hidden md:flex">
        <span class="w-1.5 h-1.5 rounded-full" :class="activeView === 'ai' ? 'wb-mode-dot' : 'bg-primary'"></span>
        <span>{{ viewModeLabel }}</span>
      </div>
    </div>

    <div class="top-actions flex items-center gap-space-sm no-drag shrink-0">
      <!-- No health contract exists here: the workbench reports unknown, without an online light. -->
      <div
        class="workspace-status flex items-center gap-space-xs px-2 py-1 rounded bg-surface-container-low border border-outline-variant/30 text-on-surface-variant font-code text-code"
        :role="activeView === 'ai' ? 'status' : undefined"
        :title="activeView === 'ai' ? wb('healthUnknownHint') : undefined"
      >
        <span v-if="activeView !== 'ai'" class="w-1.5 h-1.5 rounded-full bg-primary inline-block"></span>
        <span>{{ status }}</span>
      </div>

      <!-- One click into the clean canvas: folds both the rail and the blade. -->
      <button
        class="cinematic-btn no-drag"
        type="button"
        :title="$t('topBar.cinematic')"
        @click="toggleCinematic"
      >
        <svg v-if="activeView === 'ai'" class="wb-tb-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M3.75 3.75v4.5m0-4.5h4.5m-4.5 0L9 9M3.75 20.25v-4.5m0 4.5h4.5m-4.5 0L9 15M20.25 3.75h-4.5m4.5 0v4.5m0-4.5L15 9m5.25 11.25h-4.5m4.5 0v-4.5m0 4.5L15 15" stroke-linecap="round" stroke-linejoin="round" /></svg>
        <span v-else class="material-symbols-outlined text-[15px]">fullscreen</span>
        <span class="hidden sm:inline">{{ $t('topBar.cinematic') }}</span>
      </button>

      <!-- Inline search box only on the screens that have one (群组). -->
      <div
        v-if="searchPlaceholder && !isMobile"
        class="nx-field-shell group-search"
      >
        <span class="material-symbols-outlined text-[16px] text-on-surface-variant/60">search</span>
        <input
          v-model="topBarSearch"
          @input="listCollapsed && toggleList()"
          type="text"
          :aria-label="searchPlaceholder"
          :placeholder="searchPlaceholder"
          class="bg-transparent outline-none"
        />
      </div>

      <button
        v-else
        class="top-search wb-tb-icon w-8 h-8 flex items-center justify-center rounded text-on-surface-variant hover:text-on-surface hover:bg-surface-container transition-colors"
        type="button"
        :title="activeView === 'ai' ? wb('commands') : $t('topBar.search')"
        :aria-label="activeView === 'ai' ? wb('commands') : $t('topBar.search')"
        @click="emit('open-command')"
      >
        <svg v-if="activeView === 'ai'" class="wb-tb-svg-md" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="m21 21-5.197-5.197m0 0A7.5 7.5 0 1 0 5.196 5.196a7.5 7.5 0 0 0 10.607 10.607Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
        <span v-else class="material-symbols-outlined text-[18px]">search</span>
      </button>

      <button
        class="wb-tb-icon w-8 h-8 flex items-center justify-center rounded text-on-surface-variant hover:text-on-surface hover:bg-surface-container transition-colors"
        type="button"
        :title="activeView === 'ai' ? wb('commands') : $t('topBar.filter')"
        :aria-label="activeView === 'ai' ? wb('commands') : $t('topBar.filter')"
        @click="emit('open-command')"
      >
        <svg v-if="activeView === 'ai'" class="wb-tb-svg-md" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M10.5 6h9.75M10.5 6a1.5 1.5 0 1 1-3 0m3 0a1.5 1.5 0 1 0-3 0M3.75 6H7.5m3 12h9.75m-9.75 0a1.5 1.5 0 0 1-3 0m3 0a1.5 1.5 0 0 0-3 0m-3.75 0H7.5m9-6h3.75m-3.75 0a1.5 1.5 0 0 1-3 0m3 0a1.5 1.5 0 0 0-3 0m-9.75 0h9.75" stroke-linecap="round" stroke-linejoin="round" /></svg>
        <span v-else class="material-symbols-outlined text-[18px]">tune</span>
      </button>

      <button
        class="theme-toggle-btn wb-tb-icon w-8 h-8 flex items-center justify-center rounded text-on-surface-variant hover:text-on-surface hover:bg-surface-container transition-colors"
        type="button"
        :disabled="themeToggleDisabled"
        :aria-busy="themeToggleDisabled"
        :title="themeToggleLabel"
        :aria-label="themeToggleLabel"
        :aria-pressed="settings.resolvedTheme === 'light'"
        @click="settings.toggleTheme()"
      >
        <template v-if="activeView === 'ai'">
          <svg v-if="settings.resolvedTheme === 'dark'" class="wb-tb-svg-md" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M21.752 15.002A9.72 9.72 0 0 1 18 15.75c-5.385 0-9.75-4.365-9.75-9.75 0-1.33.266-2.597.748-3.752A9.753 9.753 0 0 0 3 11.25C3 16.635 7.365 21 12.75 21a9.753 9.753 0 0 0 9.002-5.998Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <svg v-else class="wb-tb-svg-md" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M12 3v2.25m6.364.386-1.591 1.591M21 12h-2.25m-.386 6.364-1.591-1.591M12 18.75V21m-4.773-4.227-1.591 1.591M5.25 12H3m4.227-4.773L5.636 5.636M15.75 12a3.75 3.75 0 1 1-7.5 0 3.75 3.75 0 0 1 7.5 0Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
        </template>
        <span v-else class="material-symbols-outlined text-[18px]" aria-hidden="true">{{ settings.resolvedTheme === 'light' ? 'dark_mode' : 'light_mode' }}</span>
      </button>

      <el-button
        v-if="activeView !== 'ai'"
        text
        circle
        class="module-settings"
        :title="$t('nav.settings')"
        :aria-label="$t('nav.settings')"
        @click="$router.push('/settings')"
      >
        <span class="material-symbols-outlined" aria-hidden="true">settings</span>
      </el-button>

      <!-- Workbench variant moves user profile + settings into the existing avatar menu
           so the primary nav rail bottom stays clean as in code.html. -->
      <el-dropdown
        v-if="activeView === 'ai'"
        trigger="click"
        placement="bottom-end"
        popper-class="wb-overlay wb-profile-menu"
        @command="handleProfileCommand"
      >
        <button
          type="button"
          class="wb-profile-btn"
          :title="displayName"
          :aria-label="displayName"
        >
          <img
            v-if="userStore.currentUser?.avatar"
            class="w-full h-full object-cover rounded-full"
            :src="userStore.currentUser.avatar"
            alt=""
          />
          <span v-else class="wb-profile-initial">{{ profileInitial }}</span>
        </button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item disabled class="wb-profile-meta-item">
              <div class="wb-profile-meta">
                <strong>{{ displayName }}</strong>
                <small v-if="displayMail">{{ displayMail }}</small>
              </div>
            </el-dropdown-item>
            <el-dropdown-item command="profile" divided>{{ wb('profile') }}</el-dropdown-item>
            <el-dropdown-item command="settings">{{ $t('nav.settings') }}</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
      <el-button
        v-else
        text
        circle
        class="top-profile w-8 h-8 rounded-full bg-primary flex items-center justify-center shrink-0 overflow-hidden cursor-pointer"
        :title="displayName"
        :aria-label="displayName"
        @click="$router.push('/profile')"
      >
        <img
          v-if="userStore.currentUser?.avatar"
          class="w-full h-full object-cover"
          :src="userStore.currentUser.avatar"
          alt=""
        />
        <span v-else class="material-symbols-outlined text-[18px] text-on-primary">person</span>
      </el-button>

      <!-- Frameless-window controls (Windows/Linux only; macOS keeps its traffic lights). -->
      <div v-if="isElectron && !isMac" class="win-controls no-drag">
        <button class="window-ctrl-btn" :title="$t('topBar.minimize')" type="button" @click="minimizeWindow">
          <svg width="10" height="10" viewBox="0 0 12 12">
            <rect width="10" height="1" x="1" y="6" fill="currentColor" />
          </svg>
        </button>
        <button class="window-ctrl-btn" :title="$t('topBar.maximize')" type="button" @click="maximizeWindow">
          <svg width="10" height="10" viewBox="0 0 12 12">
            <rect width="9" height="9" x="1.5" y="1.5" fill="none" stroke="currentColor" stroke-width="1" />
          </svg>
        </button>
        <button class="window-ctrl-btn close" :title="$t('topBar.close')" type="button" @click="closeWindow">
          <svg width="10" height="10" viewBox="0 0 12 12">
            <path d="M1 1 L11 11 M1 11 L11 1" stroke="currentColor" stroke-width="1.5" />
          </svg>
        </button>
      </div>
    </div>
  </header>
</template>

<script setup>
import { computed, inject, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { useChatStore } from '@/stores/chat'
import { useSettingsStore } from '@/stores/settings'
import { useAgentStore } from '@/stores/agent'

const router = useRouter()
const { t } = useI18n()
const { t: wb } = useI18n({ useScope: 'local', messages: {
  en: { healthUnknown: 'ENGINE UNREPORTED', healthUnknownHint: 'No engine health endpoint is connected.', commands: 'Open command palette', profile: 'Profile' },
  zh: { healthUnknown: '状态未上报', healthUnknownHint: '当前未接入引擎健康探测接口。', commands: '打开命令面板', profile: '个人资料' }
} })

const emit = defineEmits(['open-command', 'open-new-chat'])

const userStore = useUserStore()
const chatStore = useChatStore()
const settings = useSettingsStore()
const agentStore = useAgentStore()

const themeToggleDisabled = computed(() => !settings.ready || settings.busy)
const themeToggleLabel = computed(() => {
  if (themeToggleDisabled.value) return t('topBar.themeBusy')
  return settings.resolvedTheme === 'light' ? t('topBar.switchToDark') : t('topBar.switchToLight')
})

const activeView = inject('activeView', ref('chats'))
const requestAddContact = inject('requestAddContact', () => {})
const requestCreateGroup = inject('requestCreateGroup', () => {})
const brandActionLabel = computed(() => {
  if (activeView.value === 'contacts') return t('leftPanel.addContact')
  if (activeView.value === 'groups') return t('chat.newGroup')
  return t('leftPanel.newConversation')
})
const brandActionIcon = computed(() => {
  if (activeView.value === 'contacts') return 'person_add'
  if (activeView.value === 'groups') return 'group_add'
  return 'edit_square'
})
const handleBrandAction = () => {
  if (activeView.value === 'contacts') return requestAddContact()
  if (activeView.value === 'groups') return requestCreateGroup()
  emit('open-new-chat')
}
const topBarSearch = inject('topBarSearch', ref(''))
const navCollapsed = inject('navCollapsed', ref(false))
const toggleNav = inject('toggleNav', () => {})
const listCollapsed = inject('listCollapsed', ref(false))
const toggleList = inject('toggleList', () => {})
const isMobile = inject('isMobile', ref(false))
const mobileMiddleVisible = inject('mobileMiddleVisible', ref(false))
const returnToMobileList = inject('returnToMobileList', () => {})
const toggleCinematic = inject('toggleCinematic', () => {})
const newAgentSession = inject('newAgentSession', () => {})
const creatingAgentSession = inject('creatingAgentSession', ref(false))
const shortcutModifier = /Mac|iPad|iPhone/.test(globalThis.navigator?.platform || '') ? '⌘' : 'Ctrl+'

// Mirrors the design's viewModeBadge: which panes are currently folded away.
const viewModeLabel = computed(() => {
  const nav = navCollapsed.value
  const list = listCollapsed.value
  if (nav && list) return t('topBar.modeCinematic')
  if (nav) return t('topBar.modeDockChat')
  if (list) return t('topBar.modeWideCanvas')
  return t('topBar.modeWorkspace')
})

const isElectron = ref(false)
const isMac = ref(false)

onMounted(() => {
  if (window.electronAPI) {
    isElectron.value = true
    isMac.value = window.electronAPI.platform === 'darwin'
  }
})

const minimizeWindow = () => window.electronAPI?.minimizeWindow?.()
const maximizeWindow = () => window.electronAPI?.maximizeWindow?.()
const closeWindow = () => window.electronAPI?.closeWindow?.()

const displayName = computed(() => {
  const u = userStore.currentUser
  return u?.nickname || u?.username || 'Developer'
})
const displayMail = computed(() => userStore.currentUser?.email || '')
const profileInitial = computed(() => (displayName.value.trim().charAt(0) || 'N').toUpperCase())
const handleProfileCommand = (cmd) => {
  if (cmd === 'profile') router.push('/profile')
  else if (cmd === 'settings') router.push('/settings')
}

const searchPlaceholder = computed(() =>
  activeView.value === 'groups' ? t('topBar.searchGroups') : ''
)

// Breadcrumb title + status mirror the six exported screens.
const title = computed(() => {
  const chat = chatStore.activeChat
  if (activeView.value === 'contacts') return t('topBar.contacts')
  if (activeView.value === 'groups') return t('topBar.groups')
  if (activeView.value === 'ai') return t('topBar.ai')
  if (activeView.value === 'companion') return t('topBar.companion')
  // chats
  if (!chat) return t('topBar.chats')
  const role =
    chat.role ||
    chat.memberRole ||
    (chat.type === 'GROUP' ? t('topBar.groupRole') : t('topBar.defaultRole'))
  return `${chat.name || chat.nickname || t('topBar.conversation')} (${role})`
})

const status = computed(() => {
  if (activeView.value === 'ai') return wb('healthUnknown')
  if (activeView.value === 'companion') return 'TAVERN OPEN'
  return 'SYNCED'
})
</script>

<style scoped>
.drag-region {
  -webkit-app-region: drag;
}

.no-drag {
  -webkit-app-region: no-drag;
}

.quick-expand-btn {
  width: 28px;
  height: 28px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  border: 1px solid var(--nx-border-subtle);
  border-radius: 4px;
  background: var(--nx-surface);
  color: var(--nx-text-secondary);
  cursor: pointer;
  transition: background 0.15s ease, color 0.15s ease;
}

.quick-expand-btn:hover {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}


.view-mode-pill {
  align-items: center;
  gap: 6px;
  margin-left: 8px;
  padding: 2px 8px;
  border-radius: 9999px;
  background: var(--nx-tint-2);
  border: 1px solid var(--nx-outline-soft);
  color: var(--nx-text-secondary);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 11px;
  line-height: 16px;
  letter-spacing: 0.02em;
  white-space: nowrap;
  flex-shrink: 0;
}

.cinematic-btn {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 4px 10px;
  margin-right: 6px;
  border-radius: 4px;
  border: 1px solid var(--nx-outline-soft);
  background: var(--nx-surface);
  color: var(--nx-text-secondary);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 12px;
  line-height: 16px;
  cursor: pointer;
  transition: background 0.15s ease, color 0.15s ease;
  flex-shrink: 0;
}

.cinematic-btn:hover {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

.cinematic-btn:active {
  transform: scale(0.95);
}

/* Frameless window controls — monochrome, 28px hit area. */
.win-controls {
  display: flex;
  align-items: center;
  gap: 2px;
  margin-left: 4px;
}

.window-ctrl-btn {
  width: 28px;
  height: 28px;
  display: flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 4px;
  background: transparent;
  color: var(--nx-text-muted);
  cursor: pointer;
  transition: background 0.15s ease, color 0.15s ease;
}

.window-ctrl-btn:hover {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

.window-ctrl-btn.close:hover {
  background: var(--nx-danger-solid);
  color: #ffffff;
}

.theme-toggle-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.theme-toggle-btn:disabled:hover {
  background: transparent;
  color: rgb(var(--prism-on-surface-variant));
}

.module-bar .group-search {
  width: clamp(128px, 16vw, 224px);
  height: 28px;
  padding: 0 10px;
  font-size: 12px;
  line-height: 16px;
}

.module-bar .group-search input { min-width: 0; }
.module-bar .top-profile.el-button.is-text,
.module-bar .module-settings.el-button.is-text {
  width: 28px;
  height: 28px;
  padding: 0;
  margin: 0;
}
.module-bar .top-profile.el-button.is-text { background: var(--tg-primary); }
.module-bar .top-profile.el-button.is-text:hover {
  background: var(--tg-primary);
  opacity: 0.9;
}
.module-bar .wb-tb-icon .material-symbols-outlined,
.module-bar .module-settings .material-symbols-outlined { font-size: 16px; }

@media (max-width: 1100px) {
  .module-bar .workspace-prefix,
  .module-bar .workspace-status,
  .module-bar .view-mode-pill { display: none; }
}
@media (max-width: 920px) {
  .module-bar .cinematic-btn span:last-child { display: none; }
  .module-bar .wb-titlebar-left { gap: 8px; }
}

@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
  .top-bar {
    padding: 0 8px;
    gap: 8px;
  }

  .workspace-prefix,
  .workspace-status,
  .view-mode-pill,
  .cinematic-btn,
  .top-search {
    display: none;
  }

  .top-actions {
    gap: 4px;
  }

  .top-actions > button,
  .mobile-list-back {
    width: 44px;
    height: 44px;
    padding: 0;
    margin: 0;
    flex-shrink: 0;
  }

  .module-bar .top-actions > button,
  .module-bar .mobile-list-back {
    min-width: 44px;
    min-height: 44px;
  }

  .module-bar .top-profile.el-button.is-text,
  .module-bar .module-settings.el-button.is-text {
    width: 44px;
    height: 44px;
  }

  .top-profile img {
    width: 32px;
    height: 32px;
    border-radius: 50%;
  }
}
</style>
