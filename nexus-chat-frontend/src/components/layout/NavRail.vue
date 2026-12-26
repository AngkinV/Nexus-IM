<template>
  <aside
    id="primary-navigation"
    class="nav-rail workbench-nav shrink-0 h-full bg-surface-container-lowest flex flex-col select-none"
    :class="{ 'is-collapsed': collapsed }"
  >
    <div class="rail-middle flex-1 w-full min-h-0">
      <nav class="rail-list" :aria-label="$t('nav.sectionLabel')">
        <div class="rail-section text-on-surface-variant/40 font-label-sm text-[11px] uppercase tracking-wider font-medium">
          <span>{{ $t('nav.sectionLabel') }}</span>
          <!-- The title bar takes over when either column is folded. -->
          <button
            v-if="!collapsed && !listCollapsed"
            type="button"
            class="rail-collapse-btn no-drag"
            data-nav-toggle
            aria-controls="primary-navigation"
            :aria-expanded="!navCollapsed"
            :title="$t('rail.collapse')"
            :aria-label="$t('rail.collapse')"
            @click="toggleNav"
          >
            <span class="material-symbols-outlined text-[16px]" aria-hidden="true">dock_to_left</span>
          </button>
        </div>
        <a
          v-for="item in navItems"
          :key="item.key"
          class="rail-item"
          :class="{ 'is-active': activeView === item.key }"
          :aria-current="activeView === item.key ? 'page' : undefined"
          :aria-label="item.label"
          :title="collapsed ? item.label : undefined"
          href="#"
          @click.prevent="isMobile && activeView === item.key ? returnToMobileList() : setActiveView(item.key)"
        >
          <svg v-if="item.key === 'chats'" class="wb-nav-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M7.5 8.25h9m-9 3H12m-9.75 1.51c0 1.6 1.123 2.994 2.707 3.227 1.129.166 2.27.293 3.423.379.35.026.67.21.865.501L12 21l2.755-4.133a1.14 1.14 0 0 1 .865-.501 48.172 48.172 0 0 0 3.423-.379c1.584-.233 2.707-1.626 2.707-3.228V6.741c0-1.602-1.123-2.995-2.707-3.228A48.394 48.394 0 0 0 12 3c-2.392 0-4.744.175-7.043.513C3.373 3.746 2.25 5.14 2.25 6.741v6.018Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <svg v-else-if="item.key === 'contacts'" class="wb-nav-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M15.75 6a3.75 3.75 0 1 1-7.5 0 3.75 3.75 0 0 1 7.5 0ZM4.501 20.118a7.5 7.5 0 0 1 14.998 0A17.933 17.933 0 0 1 12 21.75c-2.676 0-5.216-.584-7.499-1.632Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <svg v-else-if="item.key === 'groups'" class="wb-nav-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M15 19.128a9.38 9.38 0 0 0 2.625.372 9.337 9.337 0 0 0 4.121-.952 4.125 4.125 0 0 0-7.533-2.493M15 19.128v-.003c0-1.113-.285-2.16-.786-3.07M15 19.128v.106A12.318 12.318 0 0 1 8.624 21c-2.331 0-4.512-.645-6.374-1.766l-.001-.109a6.375 6.375 0 0 1 11.964-3.07M12 6.375a3.375 3.375 0 1 1-6.75 0 3.375 3.375 0 0 1 6.75 0Zm8.25 2.25a2.625 2.625 0 1 1-5.25 0 2.625 2.625 0 0 1 5.25 0Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <svg v-else-if="item.key === 'ai'" class="wb-nav-svg wb-nav-bolt" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="m3.75 13.5 10.5-11.25L12 10.5h8.25L9.75 21.75 12 13.5H3.75Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <svg v-else class="wb-nav-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M13.5 21v-7.5a.75.75 0 0 1 .75-.75h3a.75.75 0 0 1 .75.75V21m-4.5 0H2.36m11.14 0H18m0 0h3.64m-1.39 0V9.349M3.75 21V9.349m0 0a3.001 3.001 0 0 0 3.75-.615A2.993 2.993 0 0 0 9.75 9.75c.896 0 1.7-.393 2.25-1.016a2.993 2.993 0 0 0 2.25 1.016c.896 0 1.7-.393 2.25-1.015a3.001 3.001 0 0 0 3.75.614m-16.5 0a3.004 3.004 0 0 1-.621-4.72l1.189-1.19A1.5 1.5 0 0 1 5.378 3h13.243a1.5 1.5 0 0 1 1.06.44l1.19 1.189a3 3 0 0 1-.621 4.72M6.75 18h3.75a.75.75 0 0 0 .75-.75V13.5a.75.75 0 0 0-.75-.75H6.75a.75.75 0 0 0-.75.75v3.75c0 .414.336.75.75.75Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <span class="rail-item-label">{{ item.label }}</span>
          <span v-if="item.key === 'chats' && chatStore.totalUnreadCount > 0" class="rail-item-tail">
            <span
              class="rail-badge shrink-0 h-4 min-w-[1rem] px-1.5 rounded-full bg-primary text-on-primary text-[10px] font-bold flex items-center justify-center"
            >{{ chatStore.totalUnreadCount > 99 ? '99+' : chatStore.totalUnreadCount }}</span>
          </span>
          <span v-else-if="item.key === 'ai'" class="rail-item-tail">
            <span class="wb-nav-new">NEW</span>
          </span>
          <!-- Collapsed form of the unread badge -->
          <span
            v-if="item.key === 'chats' && chatStore.totalUnreadCount > 0"
            class="dock-dot"
          ></span>
        </a>
      </nav>
    </div>

  </aside>
</template>

<script setup>
import { computed, inject, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { useChatStore } from '@/stores/chat'

const { t } = useI18n()
const chatStore = useChatStore()
const activeView = inject('activeView', ref('chats'))
const setActiveView = inject('setActiveView', () => {})
const returnToMobileList = inject('returnToMobileList', () => {})
const navCollapsed = inject('navCollapsed', ref(false))
const listCollapsed = inject('listCollapsed', ref(false))
const toggleNav = inject('toggleNav', () => {})
const isMobile = inject('isMobile', ref(false))
const collapsed = computed(() => navCollapsed.value || isMobile.value)

const navItems = computed(() => [
  { key: 'chats', label: t('leftPanel.navChats') },
  { key: 'contacts', label: t('leftPanel.navContacts') },
  { key: 'groups', label: t('leftPanel.navGroups') },
  { key: 'ai', label: t('leftPanel.navAi') },
  { key: 'companion', label: t('leftPanel.navCompanion') }
])

</script>

<style scoped>
.nav-rail {
  --rail-dur: 320ms;
  --rail-ease: cubic-bezier(0.16, 1, 0.3, 1);
  width: var(--rail-expanded);
  position: relative;
  z-index: 12;
}

.nav-rail.is-collapsed {
  width: var(--rail-collapsed);
}

.rail-middle { position: relative; }
.rail-list {
  display: flex;
  flex-direction: column;
  scrollbar-width: none;
}
.rail-list::-webkit-scrollbar { width: 0; }

/* Anchor the button out of flow: the section and all five item baselines stay put. */
.rail-section {
  display: flex;
  align-items: center;
  white-space: nowrap;
}

.rail-collapse-btn {
  position: absolute;
  top: 9px;
  right: 12px;
  width: 22px;
  height: 22px;
  display: grid;
  place-items: center;
  padding: 0;
  border: 0;
  border-radius: 5px;
  background: transparent;
  color: var(--wb-text-secondary);
  cursor: pointer;
  -webkit-app-region: no-drag;
}
.rail-collapse-btn:hover {
  background: var(--wb-surface-hover);
  color: var(--wb-text-strong);
}

.rail-item {
  position: relative;
  display: flex;
  align-items: center;
  box-sizing: border-box;
  width: 100%;
  min-width: 0;
  flex-shrink: 0;
  color: var(--nx-text-secondary);
  letter-spacing: 0.01em;
  text-decoration: none;
  cursor: pointer;
}

.rail-item-label {
  flex: 1 1 0%;
  min-width: 0;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
  text-align: left;
  opacity: 1;
  transition: opacity 180ms ease 110ms;
}

.nav-rail.is-collapsed .rail-item-label {
  opacity: 0;
  transition: opacity 110ms ease;
}

.rail-item-tail {
  display: flex;
  align-items: center;
  flex-shrink: 0;
  overflow: hidden;
  max-width: 72px;
  max-height: 24px;
  opacity: 1;
  transition:
    max-width var(--rail-dur) var(--rail-ease),
    opacity 180ms ease 110ms;
}

.nav-rail.is-collapsed .rail-item-tail {
  max-width: 0;
  max-height: 18px;
  opacity: 0;
  transition:
    max-width var(--rail-dur) var(--rail-ease),
    opacity 110ms ease;
}

.dock-dot {
  position: absolute;
  top: 3px;
  right: 3px;
  width: 6px;
  height: 6px;
  border-radius: 9999px;
  /* Monochrome only: this is an unread marker, not a status colour. */
  background: var(--nx-primary);
  box-shadow: 0 0 0 2px var(--wb-rail, var(--nx-bg-rail));
  opacity: 0;
  transform: scale(0.4);
  pointer-events: none;
  transition: opacity 110ms ease, transform 160ms ease;
}

.nav-rail.is-collapsed .dock-dot {
  opacity: 1;
  transform: scale(1);
  transition: opacity 180ms ease 160ms, transform 220ms ease 160ms;
}

/* The phone dock is a persistent five-column tab bar, not a folded desktop list. */
@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
  .nav-rail,
  .nav-rail.is-collapsed {
    width: calc(100% - 2 * var(--mobile-nav-inset, 16px));
    max-width: 520px;
    height: auto;
    min-height: 60px;
    padding: 6px;
    border: 1px solid var(--nx-floating-border);
    border-radius: 34px;
    background: var(--nx-floating-bg);
    box-shadow: var(--nx-floating-shadow), var(--nx-inset-highlight);
    -webkit-backdrop-filter: blur(18px) saturate(120%);
    backdrop-filter: blur(18px) saturate(120%);
    transition: none;
  }

  .rail-section {
    display: none;
  }

  .rail-middle {
    flex: none;
  }

  .nav-rail .rail-list,
  .nav-rail.is-collapsed .rail-list {
    position: static;
    display: grid;
    grid-template-columns: repeat(5, minmax(0, 1fr));
    gap: var(--mobile-nav-gap, 4px);
    width: 100%;
    max-height: none;
    padding: 0;
    border: 0;
    background: transparent;
    box-shadow: none;
    backdrop-filter: none;
    transform: none;
    overflow: visible;
    transition: none;
  }

  .nav-rail .rail-item,
  .nav-rail.is-collapsed .rail-item {
    width: 100%;
    min-width: 44px;
    min-height: 48px;
    margin: 0;
    padding: 5px 2px;
    flex-direction: column;
    gap: 3px;
    border: 1px solid transparent;
    border-radius: 26px;
    transform: none;
    transition: color 0.15s ease, background-color 0.15s ease;
  }

  .nav-rail .rail-item-label,
  .nav-rail.is-collapsed .rail-item-label {
    flex: none;
    max-width: 100%;
    font-size: 11px;
    line-height: 14px;
    opacity: 1;
    text-align: center;
    transition: none;
  }

  .nav-rail .rail-item-tail,
  .nav-rail.is-collapsed .rail-item-tail {
    position: absolute;
    top: 0;
    right: 0;
    max-width: 36px;
    max-height: 18px;
    opacity: 1;
    transition: none;
  }

  .nav-rail .rail-item-tail > span:not(.rail-badge),
  .nav-rail .dock-dot {
    display: none;
  }

  .nav-rail .rail-item.is-active,
  .nav-rail.is-collapsed .rail-item.is-active {
    background: var(--nx-tint-3);
    border-color: var(--nx-floating-border);
    color: var(--nx-text-strong);
    box-shadow: var(--nx-inset-highlight);
  }
  .nav-rail .rail-item.is-active > .rail-item-label {
    color: inherit;
  }
  .rail-item:focus-visible {
    outline: 2px solid var(--tg-primary);
    outline-offset: -2px;
  }
}

@supports not ((backdrop-filter: blur(1px)) or (-webkit-backdrop-filter: blur(1px))) {
  @media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
    .nav-rail, .nav-rail.is-collapsed { background: var(--nx-floating-bg-solid); }
  }
}

@media (prefers-reduced-transparency: reduce) and (max-width: 768px), (prefers-reduced-transparency: reduce) and (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
  .nav-rail, .nav-rail.is-collapsed {
    background: var(--nx-floating-bg-solid);
    -webkit-backdrop-filter: none;
    backdrop-filter: none;
  }
}

@media (prefers-reduced-motion: reduce) {
  .nav-rail,
  .nav-rail * {
    transition-duration: 0.01ms !important;
    transition-delay: 0s !important;
  }
}
</style>
