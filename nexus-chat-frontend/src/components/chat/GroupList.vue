<template>
  <div class="group-list">
    <div v-if="filteredGroups.length === 0" class="empty-state">
      <div class="empty-mark">
        <span class="material-symbols-outlined">group</span>
      </div>
      <p class="empty-title">{{ $t('group.noGroups') }}</p>
      <p class="empty-text">{{ $t('group.noGroupsDesc') }}</p>
    </div>

    <template v-else>
      <div
        v-for="group in filteredGroups"
        :key="group.id"
        class="group-item"
        :class="{ active: selectedId != null ? selectedId === group.id : chatStore.activeChat?.id === group.id }"
        @click="selectGroup(group)"
      >
        <div class="avatar-frame">
          <IdentityAvatar :src="group.avatarUrl || group.avatar" :entity-id="group.id" :label="group.name" kind="group" class="avatar-img" />
          <span class="member-badge">{{ group.memberCount || 0 }}</span>
        </div>

        <div class="group-content">
          <div class="group-header">
            <span class="group-name">{{ group.name }}</span>
            <span class="group-time">{{ formatTime(group.lastMessageTime) }}</span>
          </div>
          <div class="group-footer">
            <span class="group-message">{{ group.lastMessage || $t('group.noMessages') }}</span>
            <span v-if="group.unreadCount > 0" class="unread-badge">
              {{ group.unreadCount > 99 ? '99+' : group.unreadCount }}
            </span>
          </div>
          <div class="group-meta">
            <span class="group-chip">
              <span v-if="group.isPrivate" class="material-symbols-outlined">lock</span>
              {{ group.memberCount || 0 }} {{ $t('group.members') }}
            </span>
            <div class="group-flags">
              <span v-if="chatStore.isChatMuted?.(group.id)" class="material-symbols-outlined">notifications_off</span>
              <span v-if="chatStore.isChatPinned(group.id)" class="material-symbols-outlined pinned">push_pin</span>
            </div>
          </div>
        </div>
      </div>
    </template>
  </div>
</template>

<script setup>
import IdentityAvatar from '@/components/identity/IdentityAvatar.vue'
import { computed } from 'vue'
import { useChatStore } from '@/stores/chat'
import { useSettingsStore } from '@/stores/settings'
import dayjs from 'dayjs'

const settings = useSettingsStore()

const props = defineProps({
  searchQuery: {
    type: String,
    default: ''
  },
  selectedId: {
    type: [Number, String],
    default: null
  }
})

const emit = defineEmits(['select'])

const chatStore = useChatStore()

const filteredGroups = computed(() => {
  const groups = chatStore.groupChats
  if (!props.searchQuery) {
    return groups
  }
  const query = props.searchQuery.toLowerCase()
  return groups.filter(group =>
    group.name.toLowerCase().includes(query)
  )
})

const selectGroup = (group) => {
  // The parent decides what a selection means (detail card on desktop,
  // straight into the conversation on phones).
  emit('select', group)
}

const getGroupInitials = (name) => {
  if (!name) return 'G'
  return name.split(' ').map(word => word[0]).join('').toUpperCase().slice(0, 2)
}

const formatTime = (time) => {
  if (!time) return ''
  const date = dayjs(time)
  const now = dayjs()

  if (date.isSame(now, 'day')) {
    return settings.format(time)
  } else if (date.isSame(now.subtract(1, 'day'), 'day')) {
    return date.format('MM-DD')
  } else if (date.isSame(now, 'week')) {
    return date.format('ddd')
  } else {
    return date.format('MMM D')
  }
}
</script>

<style scoped>
/* Prism c3 group rows — exported Tailwind classes resolved to CSS. */
.group-list {
  padding: 4px 0;
}

/* ── Empty state ────────────────────────────────────────── */
.empty-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 64px 24px;
  text-align: center;
}

.empty-mark {
  width: 52px;
  height: 52px;
  border-radius: 12px;
  background: var(--nx-surface);
  border: 1px solid var(--nx-border);
  color: var(--nx-text-subtle);
  display: flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 16px;
}

.empty-mark .material-symbols-outlined {
  font-size: 24px;
}

.empty-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--nx-text-primary);
  margin: 0 0 6px;
}

.empty-text {
  color: var(--nx-text-muted);
  font-size: 14px;
  line-height: 1.6;
  margin: 0;
  max-width: 200px;
}

/* ── Group rows ─────────────────────────────────────────── */
.group-item {
  position: relative;
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 8px;
  border-radius: 8px;
  border: 1px solid transparent;
  cursor: pointer;
  transition: background-color 0.15s ease, border-color 0.15s ease;
}

.group-item:hover {
  background: var(--nx-surface-hover);
}

/* Selected: semantic active surface + border */
.group-item.active {
  background: var(--nx-surface-active);
  border-color: var(--nx-border);
}

.avatar-frame {
  position: relative;
  width: 44px;
  height: 44px;
  flex-shrink: 0;
  padding: 2px;
  border-radius: 4px;
  background: var(--nx-surface-hover);
  border: 1px solid var(--nx-border);
  display: flex;
  align-items: center;
  justify-content: center;
}

.avatar-img {
  width: 100%;
  height: 100%;
  border-radius: 4px;
  object-fit: cover;
}

.avatar-fallback {
  width: 100%;
  height: 100%;
  border-radius: 4px;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--nx-surface-hover);
  color: var(--nx-text-primary);
  font-size: 13px;
  font-weight: 500;
}

.member-badge {
  position: absolute;
  right: -4px;
  bottom: -4px;
  padding: 0 4px;
  border-radius: 4px;
  background: var(--nx-surface-active);
  border: 1px solid var(--nx-border);
  color: var(--nx-text-secondary);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 9px;
  line-height: 1.25;
}

.group-content {
  flex: 1;
  min-width: 0;
  padding-right: 4px;
}

.group-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
}

.group-name {
  font-size: 14px;
  line-height: 18px;
  letter-spacing: 0.01em;
  font-weight: 500;
  color: var(--nx-text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  transition: color 0.15s ease;
}

.group-item:hover .group-name {
  color: var(--nx-text-strong);
}

.group-item.active .group-name {
  color: var(--nx-text-strong);
  font-weight: 600;
}

.group-time {
  flex-shrink: 0;
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 12px;
  line-height: 16px;
  font-weight: 500;
  letter-spacing: 0.02em;
  color: var(--nx-text-muted);
}

.group-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
  margin-top: 2px;
}

.group-message {
  flex: 1;
  min-width: 0;
  font-size: 14px;
  line-height: 24px;
  color: var(--nx-text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.unread-badge {
  flex-shrink: 0;
  height: 16px;
  min-width: 16px;
  padding: 0 4px;
  border-radius: 9999px;
  background: var(--nx-primary);
  color: var(--nx-on-primary);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 11px;
  font-weight: 700;
  display: flex;
  align-items: center;
  justify-content: center;
}

.group-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 4px;
}

.group-chip {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 2px 6px;
  border-radius: 4px;
  background: var(--nx-surface-hover);
  color: var(--nx-text-secondary);
  font-size: 10px;
  line-height: 16px;
  font-weight: 500;
  letter-spacing: 0.02em;
}

.group-chip .material-symbols-outlined {
  font-size: 11px;
}

.group-flags {
  display: flex;
  align-items: center;
  gap: 4px;
  color: var(--nx-text-muted);
}

.group-flags .material-symbols-outlined {
  font-size: 14px;
}

.group-flags .pinned {
  color: var(--nx-text-strong);
}

/* ── Mobile ─────────────────────────────────────────────── */
@media (max-width: 768px) {
  .group-list {
    padding: 2px 0;
  }

  .empty-state {
    padding: 48px 20px;
  }

  .group-item {
    padding: 7px;
    margin: 0 6px;
  }

  .avatar-frame {
    width: 32px;
    height: 32px;
  }

  .group-time {
    font-size: 10px;
  }
}
</style>
