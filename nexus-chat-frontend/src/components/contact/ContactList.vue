<template>
  <div class="contact-directory">
    <div ref="listRef" class="directory-list">
      <!-- Portal: incoming friend requests -->
      <div class="portal-list">
        <button class="portal-row" type="button" @click="showRequests = !showRequests">
          <span class="portal-main">
            <span class="portal-icon">
              <span class="material-symbols-outlined">person_add</span>
            </span>
            <span class="portal-label">{{ $t('contact.newContacts') }}</span>
          </span>
          <span v-if="contactStore.pendingRequests.length > 0" class="portal-badge">
            {{ contactStore.pendingRequests.length }}
          </span>
          <span v-else class="portal-count">0</span>
        </button>

        <template v-if="showRequests">
          <div
            v-for="request in contactStore.pendingRequests"
            :key="request.id"
            class="contact-row request-row"
          >
            <div class="avatar-wrap">
              <IdentityAvatar :src="request.fromAvatarUrl" :entity-id="request.fromUserId" :label="request.fromNickname || request.fromUsername" class="avatar-img" />
            </div>
            <div class="contact-info">
              <span class="contact-name">{{ request.fromNickname }}</span>
              <p class="contact-sub">{{ request.message || '@' + request.fromUsername }}</p>
            </div>
            <div class="request-actions">
              <button class="req-btn accept" :title="$t('common.accept')" type="button" @click="acceptRequest(request)">
                <span class="material-symbols-outlined">check</span>
              </button>
              <button class="req-btn" :title="$t('common.reject')" type="button" @click="rejectRequest(request)">
                <span class="material-symbols-outlined">close</span>
              </button>
            </div>
          </div>
        </template>
      </div>

      <div class="directory-divider"></div>

      <div v-if="filteredContacts.length === 0" class="empty-state">
        <div class="empty-icon">
          <span class="material-symbols-outlined">person</span>
        </div>
        <p class="empty-text">{{ $t('contact.noContacts') }}</p>
      </div>

      <!-- A–Z sections -->
      <div
        v-for="group in contactGroups"
        :key="group.letter"
        class="letter-group"
        :data-letter="group.letter"
      >
        <div class="letter-head">
          <span class="letter-key">{{ group.letter }}</span>
          <span class="letter-count">{{ $t('contact.memberCount', { n: group.items.length }) }}</span>
        </div>

        <div
          v-for="contact in group.items"
          :key="contact.id"
          class="contact-row"
          :class="{ selected: contact.id === selectedId }"
          @click="selectContact(contact)"
        >
          <div class="avatar-wrap">
            <IdentityAvatar :src="contact.avatarUrl || contact.avatar" :entity-id="contact.id" :label="contact.nickname || contact.username" kind="user" class="avatar-img" />
            <PresenceDot class="presence-dot" :value="contact.isOnline" />
          </div>
          <div class="contact-info">
            <span class="contact-name">{{ contact.nickname }}</span>
            <p class="contact-sub">
              {{ contact.isOnline || !contact.lastSeen ? '@' + contact.username : formatLastSeen(contact.lastSeen) }}
            </p>
          </div>
          <div class="contact-actions">
            <button class="row-btn" type="button" :title="$t('chat.sendMessage')" @click.stop="startChat(contact)">
              <span class="material-symbols-outlined">chat_bubble</span>
            </button>
            <button class="row-btn danger" type="button" :title="$t('contact.removeContact')" @click.stop="deleteContact(contact)">
              <span class="material-symbols-outlined">delete</span>
            </button>
          </div>
        </div>
      </div>
    </div>

    <!-- Fast alphabet index rail -->
    <div class="index-rail">
      <span class="rail-top" @click="scrollToTop">☆</span>
      <span
        v-for="letter in railLetters"
        :key="letter"
        :class="{ active: activeLetters.has(letter) }"
        @click="activeLetters.has(letter) && scrollToLetter(letter)"
      >{{ letter }}</span>
    </div>
  </div>
</template>

<script setup>
import IdentityAvatar from '@/components/identity/IdentityAvatar.vue'
import PresenceDot from '@/components/identity/PresenceDot.vue'
import { isGroup, presence } from '@/components/identity/presentation.mjs'
import { computed, ref } from 'vue'
import { useContactStore } from '@/stores/contact'
import { useUserStore } from '@/stores/user'
import { useI18n } from 'vue-i18n'
import { ElMessageBox, ElMessage } from 'element-plus'
import dayjs from 'dayjs'
import relativeTime from 'dayjs/plugin/relativeTime'

dayjs.extend(relativeTime)

const { t } = useI18n()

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

const emit = defineEmits(['select', 'chat'])

const contactStore = useContactStore()
const userStore = useUserStore()

const filteredContacts = computed(() => {
  if (!props.searchQuery) {
    return contactStore.contacts
  }
  const query = props.searchQuery.toLowerCase()
  return contactStore.contacts.filter(contact =>
    contact.nickname.toLowerCase().includes(query) ||
    contact.username.toLowerCase().includes(query)
  )
})

// ── Directory grouping: A–Z sections + index rail ──────────────────────────
// Chinese names are bucketed by pinyin initial using the locale collator, so
// no extra dependency or backend field is needed.
const LETTERS = 'ABCDEFGHJKLMNOPQRSTWXYZ'.split('')
const PINYIN_BOUNDARIES = '阿八嚓哒妸发旮哈讥咔垃痳拏噢妑七呥扨它穵夕丫帀'.split('')
const pinyinCollator = new Intl.Collator('zh-Hans-CN-u-co-pinyin')

const letterOf = (name) => {
  const ch = (name || '').trim().charAt(0)
  if (!ch) return '#'
  if (/[a-zA-Z]/.test(ch)) return ch.toUpperCase()
  if (/[\u4e00-\u9fa5]/.test(ch)) {
    for (let i = LETTERS.length - 1; i >= 0; i--) {
      if (pinyinCollator.compare(ch, PINYIN_BOUNDARIES[i]) >= 0) return LETTERS[i]
    }
  }
  return '#'
}

const initialOf = (name) => (name || '?').trim().charAt(0) || '?'

const contactGroups = computed(() => {
  const buckets = new Map()
  for (const c of filteredContacts.value) {
    const key = letterOf(c.nickname || c.username)
    if (!buckets.has(key)) buckets.set(key, [])
    buckets.get(key).push(c)
  }
  return [...buckets.entries()]
    .sort(([a], [b]) => (a === '#') - (b === '#') || a.localeCompare(b))
    .map(([letter, items]) => ({
      letter,
      items: items.sort((a, b) => pinyinCollator.compare(a.nickname || '', b.nickname || ''))
    }))
})

const activeLetters = computed(() => new Set(contactGroups.value.map((g) => g.letter)))
// The export's rail skips I/O/U/V (no pinyin initials); they appear only when
// a contact actually files under them.
const railLetters = computed(() => [
  ...'ABCDEFGHIJKLMNOPQRSTUVWXYZ'.split('').filter((l) => !'IOUV'.includes(l) || activeLetters.value.has(l)),
  '#'
])
const scrollToTop = () => listRef.value?.scrollTo({ top: 0, behavior: 'smooth' })

const listRef = ref(null)
const scrollToLetter = (letter) => {
  listRef.value
    ?.querySelector(`[data-letter="${letter}"]`)
    ?.scrollIntoView({ block: 'start', behavior: 'smooth' })
}

// Friend requests collapse behind the "新的联系人" portal row.
const showRequests = ref(true)
const failedAvatars = ref({})

const selectContact = (contact) => {
  emit('select', contact)
}

const startChat = (contact) => {
  emit('chat', contact)
}

const formatLastSeen = (lastSeen) => {
  if (!lastSeen) return ''
  return `${t('chat.lastSeen')} ${dayjs(lastSeen).fromNow()}`
}

// Accept friend request
const acceptRequest = async (request) => {
  try {
    await contactStore.acceptRequest(request.id, userStore.currentUser?.id)
    ElMessage.success(t('contact.requestAccepted'))
  } catch (error) {
    console.error('Failed to accept request:', error)
    ElMessage.error(t('contact.acceptFailed'))
  }
}

// Reject friend request
const rejectRequest = async (request) => {
  try {
    await ElMessageBox.confirm(
      t('contact.confirmReject', { name: request.fromNickname }),
      t('contact.rejectRequest'),
      {
        confirmButtonText: t('common.ok'),
        cancelButtonText: t('common.cancel'),
        type: 'warning'
      }
    )
    await contactStore.rejectRequest(request.id, userStore.currentUser?.id)
    ElMessage.success(t('contact.requestRejected'))
  } catch (error) {
    if (error !== 'cancel') {
      console.error('Failed to reject request:', error)
      ElMessage.error(t('contact.rejectFailed'))
    }
  }
}

// Delete contact with confirmation
const deleteContact = async (contact) => {
  try {
    await ElMessageBox.confirm(
      t('contact.confirmRemove', { name: contact.nickname }),
      t('contact.removeContact'),
      {
        confirmButtonText: t('common.confirm'),
        cancelButtonText: t('common.cancel'),
        type: 'warning'
      }
    )

    // Call store method to remove contact
    await contactStore.removeContactRequest(userStore.currentUser?.id, contact.id)
    ElMessage.success(t('contact.removeSuccess'))
  } catch (error) {
    if (error !== 'cancel') {
      console.error('Failed to remove contact:', error)
      ElMessage.error(t('contact.removeFailed'))
    }
  }
}
</script>

<style scoped>
/* macOS contacts directory — borderless tonal hierarchy, 8px radius, system sans. */
.contact-directory {
  --nx-contact-sans: -apple-system, BlinkMacSystemFont, "SF Pro Text", "SF Pro Display", "Helvetica Neue", "PingFang SC", sans-serif;
  --nx-contact-bg: var(--nx-bg-rail);
  --nx-contact-hover: var(--nx-surface-hover);
  --nx-contact-active-bg: var(--nx-surface-active);
  --nx-contact-active-text: var(--nx-primary);
  --nx-contact-active-sub: var(--nx-text-secondary);
  --nx-contact-ring: var(--nx-bg-rail);
  --nx-contact-active-ring: var(--nx-surface-active);
  --nx-contact-focus-bg: var(--nx-tint-2);
  --nx-contact-focus-shadow: 0 0 10px 2px var(--nx-focus-glow);
  --nx-contact-actions-bg: var(--nx-popover-bg);
  --nx-contact-actions-shadow: var(--nx-shadow-sm);
  --nx-contact-badge-bg: var(--nx-surface-active);
  --nx-contact-badge-text: var(--nx-primary);
  --nx-contact-accent: var(--nx-primary);
  position: relative;
  display: flex;
  height: 100%;
  min-height: 0;
  overflow: hidden;
  background: var(--nx-contact-bg);
  font-family: var(--nx-contact-sans);
}

.directory-list {
  flex: 1;
  min-width: 0;
  overflow-y: auto;
  padding: 8px 24px 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  user-select: none;
  scrollbar-width: none;
}

.directory-list::-webkit-scrollbar {
  display: none;
}

/* ── Portal rows ────────────────────────────────────────── */
.portal-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.portal-row {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 10px;
  border: none;
  border-radius: 8px;
  background: transparent;
  text-align: left;
  cursor: pointer;
  transition: background-color 0.15s ease, box-shadow 0.15s ease;
}

.portal-row:hover {
  background: var(--nx-contact-hover);
}

.portal-row:focus-visible {
  outline: none;
  background: var(--nx-contact-focus-bg);
  box-shadow: var(--nx-contact-focus-shadow);
}

.portal-row:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.portal-main {
  display: flex;
  align-items: center;
  gap: 12px;
}

.portal-icon {
  width: 28px;
  height: 28px;
  border-radius: 8px;
  background: var(--nx-contact-hover);
  color: var(--nx-text-strong);
  display: flex;
  align-items: center;
  justify-content: center;
}

.portal-icon .material-symbols-outlined {
  font-size: 16px;
}

.portal-label {
  font-size: 14px;
  line-height: 18px;
  font-weight: 500;
  color: var(--nx-text-primary);
}

.portal-badge {
  padding: 1px 7px;
  border-radius: 8px;
  background: var(--nx-contact-badge-bg);
  color: var(--nx-contact-badge-text);
  font-family: var(--nx-contact-sans);
  font-variant-numeric: tabular-nums;
  font-size: 12px;
  line-height: 16px;
  font-weight: 600;
}

.portal-count {
  font-family: var(--nx-contact-sans);
  font-variant-numeric: tabular-nums;
  font-size: 12px;
  line-height: 16px;
  font-weight: 500;
  color: var(--nx-text-muted);
}

.directory-divider {
  height: 0;
  margin: 0;
  background: transparent;
  flex-shrink: 0;
}

/* ── Letter sections ────────────────────────────────────── */
.letter-group {
  display: flex;
  flex-direction: column;
  gap: 2px;
  scroll-margin-top: 8px;
}

.letter-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 4px 10px 2px;
}

.letter-key {
  font-family: var(--nx-contact-sans);
  font-size: 12px;
  line-height: 16px;
  font-weight: 600;
  letter-spacing: 0.02em;
  color: var(--nx-text-muted);
}

.letter-count {
  line-height: 16px;
  font-family: var(--nx-contact-sans);
  font-variant-numeric: tabular-nums;
  font-size: 11px;
  color: var(--nx-text-muted);
}

/* ── Contact row ────────────────────────────────────────── */
.contact-row {
  position: relative;
  display: flex;
  align-items: center;
  gap: 12px;
  min-height: 56px;
  box-sizing: border-box;
  padding: 10px;
  border-radius: 8px;
  cursor: pointer;
  transition: background-color 0.15s ease, box-shadow 0.15s ease;
}

.contact-row:hover {
  background: var(--nx-contact-hover);
}

.contact-row:focus-visible {
  outline: none;
  background: var(--nx-contact-focus-bg);
  box-shadow: var(--nx-contact-focus-shadow);
}

/* Selected: borderless tonal highlight */
.contact-row.selected {
  background: var(--nx-contact-active-bg);
}

.contact-row.selected:focus-visible {
  outline: none;
  background: var(--nx-contact-active-bg);
  box-shadow: var(--nx-contact-focus-shadow);
}

.contact-row.selected .contact-name {
  color: var(--nx-contact-active-text);
}

.contact-row.selected .contact-sub {
  color: var(--nx-contact-active-sub);
}

.contact-row.selected .presence-dot {
  box-shadow: 0 0 0 2px var(--nx-contact-active-ring);
}

.request-row {
  cursor: default;
}

.avatar-wrap {
  position: relative;
  flex-shrink: 0;
  width: 36px;
  height: 36px;
}

.avatar-img,
.avatar-initial {
  width: 36px;
  height: 36px;
  border-radius: 9999px;
}

.avatar-img {
  display: block;
  object-fit: cover;
}

.avatar-initial {
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--nx-contact-hover);
  color: var(--nx-text-strong);
  font-weight: 500;
}

.avatar-initial[data-initial]::before {
  font-size: 13px;
}

.presence-dot {
  position: absolute;
  right: 0;
  bottom: 0;
  width: 8px;
  height: 8px;
  border-radius: 9999px;
  background: var(--tg-offline);
  box-shadow: 0 0 0 2px var(--nx-contact-ring);
}

.presence-dot.online {
  background: var(--tg-online);
}

.contact-info {
  flex: 1;
  min-width: 0;
}

.contact-name {
  display: block;
  font-size: 14px;
  line-height: 18px;
  font-weight: 500;
  color: var(--nx-text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.contact-sub {
  margin: 2px 0 0;
  font-size: 12px;
  line-height: 16px;
  font-weight: 400;
  color: var(--nx-text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* Row actions surface on hover/focus-within so the resting row stays clean. */
.contact-actions {
  position: absolute;
  top: 50%;
  right: 8px;
  transform: translateY(-50%);
  display: none;
  gap: 2px;
  padding: 2px;
  border-radius: 8px;
  background: var(--nx-contact-actions-bg);
  box-shadow: var(--nx-contact-actions-shadow);
}

.contact-row:hover .contact-actions,
.contact-row:focus-within .contact-actions {
  display: flex;
}

.request-actions {
  display: flex;
  gap: 4px;
  flex-shrink: 0;
}

.row-btn,
.req-btn {
  width: 26px;
  height: 26px;
  display: flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 8px;
  background: transparent;
  color: var(--nx-text-secondary);
  cursor: pointer;
  transition: background-color 0.15s ease, color 0.15s ease, box-shadow 0.15s ease;
}

.row-btn .material-symbols-outlined,
.req-btn .material-symbols-outlined {
  font-size: 16px;
}

.row-btn:hover,
.req-btn:hover {
  background: var(--nx-contact-hover);
  color: var(--nx-text-strong);
}

.row-btn:focus-visible,
.req-btn:focus-visible {
  outline: none;
  background: var(--nx-contact-focus-bg);
  box-shadow: var(--nx-contact-focus-shadow);
}

.row-btn:disabled,
.req-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.row-btn.danger:hover {
  background: var(--nx-danger-bg);
  color: var(--nx-danger);
}

.req-btn {
  background: var(--nx-contact-hover);
}

.req-btn.accept {
  background: var(--nx-primary);
  color: var(--nx-on-primary);
}

.req-btn.accept:hover {
  background: var(--nx-primary-hover);
  color: var(--nx-on-primary);
}

/* ── Index rail ─────────────────────────────────────────── */
.index-rail {
  position: absolute;
  top: 8px;
  right: 4px;
  bottom: 8px;
  width: 16px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: space-between;
  padding: 4px 0;
  font-family: var(--nx-contact-sans);
  font-size: 10px;
  color: var(--nx-text-subtle);
  user-select: none;
}

.index-rail span {
  transition: color 0.15s ease;
}

.index-rail .rail-top {
  cursor: pointer;
}

.index-rail .rail-top:hover {
  color: var(--nx-text-strong);
}

.index-rail span.active {
  color: var(--nx-contact-accent);
  font-weight: 600;
  cursor: pointer;
}

/* ── Empty ──────────────────────────────────────────────── */
.empty-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 12px;
  padding: 48px 16px;
  text-align: center;
}

.empty-icon {
  width: 48px;
  height: 48px;
  border-radius: 9999px;
  background: var(--nx-contact-hover);
  color: var(--nx-text-muted);
  display: flex;
  align-items: center;
  justify-content: center;
}

.empty-text {
  margin: 0;
  font-size: 14px;
  color: var(--nx-text-muted);
}

@media (max-height: 640px) {
  .index-rail {
    display: none;
  }

  .directory-list {
    padding-right: 10px;
  }
}
</style>
