<template>
  <el-dialog
    v-model="visible"
    :title="$t('group.searchHistory')"
    width="420px"
    :close-on-click-modal="false"
    append-to-body
    class="search-messages-dialog"
    @close="handleClose"
  >
    <div class="search-container">
      <!-- Search Input -->
      <div class="search-box">
        <el-input
          v-model="searchQuery"
          :placeholder="$t('group.enterKeyword')"
          prefix-icon="Search"
          clearable
          @input="handleSearch"
        />
      </div>

      <!-- Search Results -->
      <div class="results-host">
        <div class="results-container">
          <template v-if="searchQuery && searchResults.length > 0">
          <div class="results-header">
            {{ searchResults.length }} {{ $t('group.searchMessages') }}
          </div>
          <div class="results-list">
            <div
              v-for="message in searchResults"
              :key="message.id"
              class="message-item"
              @click="handleMessageClick(message)"
            >
              <div class="message-avatar">
                <div class="avatar-frame"><IdentityAvatar :src="message.senderAvatar" :entity-id="message.senderId" :label="message.senderName" /></div>
              </div>
              <div class="message-content">
                <div class="message-header">
                  <span class="sender-name">{{ message.senderName }}</span>
                  <span class="message-time">{{ formatTime(message.createdAt) }}</span>
                </div>
                <div class="message-text">
                  <template v-for="(part, index) in highlightParts(message.content)" :key="index">
                    <mark v-if="part.matched">{{ part.text }}</mark>
                    <template v-else>{{ part.text }}</template>
                  </template>
                </div>
              </div>
            </div>
          </div>
          <el-button v-if="hasMore" :loading="loading" @click="loadMore">{{ t('group.searchMessages') }}</el-button>
        </template>

        <!-- Empty State -->
        <div v-else-if="searchQuery && !loading" class="empty-state">
          <span class="material-symbols-outlined">search_off</span>
          <p>{{ $t('group.noMessagesFound') }}</p>
        </div>

        <!-- Initial State -->
        <div v-else-if="!searchQuery" class="initial-state">
          <span class="material-symbols-outlined">manage_search</span>
          <p>{{ $t('group.enterKeyword') }}</p>
        </div>
        </div>
        <div v-if="loading" class="results-loading-overlay">
          <ParticleSphereLoader
            size="md"
            :visible="Boolean(loading)"
            :active="Boolean(loading)"
          />
        </div>
      </div>
    </div>
  </el-dialog>
</template>

<script setup>
import IdentityAvatar from '@/components/identity/IdentityAvatar.vue'
import ParticleSphereLoader from '@/components/common/ParticleSphereLoader.vue'
import { ref, computed, watch, onBeforeUnmount } from 'vue'
import { messageAPI } from '@/services/api'
import { useUserStore } from '@/stores/user'
import { useI18n } from 'vue-i18n'
import { useMessageStore } from '@/stores/message'
import { useSettingsStore } from '@/stores/settings'
import dayjs from 'dayjs'

const { t } = useI18n()
const settings = useSettingsStore()
const messageStore = useMessageStore()

const props = defineProps({
  modelValue: {
    type: Boolean,
    default: false
  },
  chatId: {
    type: [String, Number],
    required: true
  }
})

const emit = defineEmits(['update:modelValue', 'message-selected'])

const visible = computed({
  get: () => props.modelValue,
  set: (val) => emit('update:modelValue', val)
})

const searchQuery = ref('')
const searchResults = ref([])
const loading = ref(false)
const page = ref(0)
const hasMore = ref(false)
let requestRevision = 0
const userStore = useUserStore()
let searchTimeout = null

// Reset when dialog opens
watch(visible, (newVal) => {
  if (newVal) {
    searchQuery.value = ''
    searchResults.value = []
  }
})

const handleSearch = () => {
  ++requestRevision
  page.value = 0
  hasMore.value = false
  // Debounce search
  if (searchTimeout) clearTimeout(searchTimeout)

  if (!searchQuery.value.trim()) {
    searchResults.value = []
    return
  }

  loading.value = true
  searchTimeout = setTimeout(() => {
    performSearch()
  }, 300)
}

const performSearch = async (append = false) => {
  const query = searchQuery.value.trim()
  const revision = ++requestRevision
  const chatId = props.chatId
  const session = userStore.captureSession()
  const current = () => revision === requestRevision && visible.value && chatId === props.chatId && session.revision === userStore.captureSession().revision
  if (!query) { loading.value = false; return }
  loading.value = true
  try {
    const response = await messageAPI.searchMessages(chatId, query, page.value, 30)
    if (!current()) return
    const results = (response.data || []).map(m => ({ ...m, senderName: m.senderNickname, type: m.messageType?.toUpperCase() }))
    searchResults.value = append ? [...searchResults.value, ...results] : results
    hasMore.value = results.length === 30
  } catch {
    if (current()) hasMore.value = false
  } finally { if (current()) loading.value = false }
}
const loadMore = () => { if (loading.value || !hasMore.value) return; ++page.value; performSearch(true) }
watch([() => props.chatId, () => userStore.currentUser?.id], () => { ++requestRevision; searchResults.value = []; loading.value = false })
onBeforeUnmount(() => { ++requestRevision; clearTimeout(searchTimeout) })

const highlightParts = (value) => {
  // Render text nodes, including historical markup. Never turn a search hit into HTML.
  const text = String(value ?? '')
  const query = searchQuery.value.trim()
  if (!query || !text) return [{ text, matched: false }]
  const escaped = query.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  const parts = []
  let cursor = 0
  for (const match of text.matchAll(new RegExp(escaped, 'gi'))) {
    if (match.index > cursor) parts.push({ text: text.slice(cursor, match.index), matched: false })
    parts.push({ text: match[0], matched: true })
    cursor = match.index + match[0].length
  }
  if (cursor < text.length) parts.push({ text: text.slice(cursor), matched: false })
  return parts.length ? parts : [{ text, matched: false }]
}

const formatTime = (time) => {
  if (!time) return ''
  const date = dayjs(time)
  const now = dayjs()

  if (date.isSame(now, 'day')) {
    return settings.format(time)
  } else if (date.isSame(now, 'year')) {
    return settings.format(time, 'MM-DD HH:mm')
  } else {
    return settings.format(time, 'YYYY-MM-DD HH:mm')
  }
}

const handleMessageClick = (message) => {
  emit('message-selected', message)
  // Could scroll to message in chat view
  handleClose()
}

const handleClose = () => {
  ++requestRevision
  clearTimeout(searchTimeout)
  loading.value = false
  visible.value = false
  searchQuery.value = ''
  searchResults.value = []
}
</script>

<style scoped>
.search-container {
  display: flex;
  flex-direction: column;
  max-height: 500px;
}

.search-box {
  margin-bottom: 12px;
}

.results-host {
  position: relative;
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.results-container {
  flex: 1;
  min-height: 200px;
  max-height: 400px;
  overflow-y: auto;
}

.results-loading-overlay {
  position: absolute;
  inset: 0;
  z-index: 5;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--el-mask-color, rgba(255, 255, 255, 0.78));
  color: var(--nx-text-strong, var(--el-text-color-primary));
  pointer-events: auto;
}

.results-header {
  font-size: 11px;
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  color: var(--nx-text-subtle);
  text-transform: uppercase;
  letter-spacing: 0.06em;
  margin-bottom: 10px;
  padding: 0 2px;
}

.results-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.message-item {
  display: flex;
  gap: 10px;
  padding: 9px 10px;
  border-radius: 8px;
  cursor: pointer;
  transition: background 0.15s ease;
}

.message-item:hover {
  background: var(--nx-surface-hover);
}

.message-avatar {
  flex-shrink: 0;
}

.avatar-frame {
  width: 28px;
  height: 28px;
  border-radius: 9999px;
  background: var(--nx-surface-hover);
  box-shadow: 0 0 0 1px var(--nx-border);
  overflow: hidden;
  font-size: 12px;
}

.avatar-fallback {
  width: 100%;
  height: 100%;
  border-radius: 9999px;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--nx-surface-hover);
  color: var(--nx-text-secondary);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 10px;
  text-transform: uppercase;
}

.message-content {
  flex: 1;
  min-width: 0;
}

.message-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  margin-bottom: 2px;
}

.sender-name {
  font-size: 12px;
  font-weight: 500;
  color: var(--nx-text-primary);
}

.message-time {
  font-size: 10px;
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  color: var(--nx-text-subtle);
}

.message-text {
  font-size: 12px;
  color: var(--nx-text-muted);
  line-height: 1.5;
  overflow: hidden;
  text-overflow: ellipsis;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}

.message-text :deep(mark) {
  background: var(--nx-tint-3);
  color: var(--nx-text-strong);
  padding: 0 2px;
  border-radius: 2px;
}

.empty-state,
.initial-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 56px 20px;
  color: var(--nx-text-muted);
}

.empty-state .material-symbols-outlined,
.initial-state .material-symbols-outlined {
  font-size: 32px;
  margin-bottom: 12px;
  color: var(--nx-text-subtle);
}

.empty-state p,
.initial-state p {
  margin: 0;
  font-size: 12px;
}

.results-container::-webkit-scrollbar {
  width: 4px;
}

.results-container::-webkit-scrollbar-track {
  background: transparent;
}

.results-container::-webkit-scrollbar-thumb {
  background: var(--nx-border-strong);
  border-radius: 20px;
}
</style>
