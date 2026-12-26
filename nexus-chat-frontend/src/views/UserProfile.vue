<template>
  <div class="user-profile-page custom-scrollbar">
    <!-- Drag region for window dragging -->
    <div class="drag-region"></div>

    <div class="profile-container animate-fade-in">
      <!-- Back button -->
      <el-button class="back-btn glass-btn" circle :aria-label="$t('common.back')" @click="goBack">
        <el-icon><ArrowLeft /></el-icon>
      </el-button>

      <!-- Cover image -->
      <div class="cover-section" :style="coverStyle" :class="{ 'default-gradient': !userProfile?.profileBackground }">
        <div class="cover-overlay"></div>
      </div>

      <!-- User card -->
      <div class="user-card glass-panel">
        <div class="avatar-section">
          <IdentityAvatar :size="120" :src="userProfile?.avatarUrl" :entity-id="userProfile?.id ?? userId" :label="userProfile?.nickname || userProfile?.username" class="avatar-img" />
          <div class="status-dot" :class="{ online: isOnline }" v-if="showOnlineStatus"></div>
        </div>

        <div class="user-info">
          <h1 class="nickname">{{ userProfile?.nickname || $t('common.loading') }}</h1>
          <p class="username">@{{ userProfile?.username }}</p>
          <p class="bio" v-if="userProfile?.bio">{{ userProfile.bio }}</p>

          <!-- Online status text -->
          <div class="status-text" v-if="showOnlineStatus">
            <span v-if="isOnline" class="online-text">{{ $t('chat.online') }}</span>
            <span v-else-if="userProfile?.lastSeen" class="offline-text">
              {{ $t('profile.lastSeen') }}: {{ formatLastSeen(userProfile.lastSeen) }}
            </span>
          </div>
        </div>

        <!-- Action buttons -->
        <div class="action-buttons">
          <template v-if="!isBlocked">
            <!-- Already a contact: Send message -->
            <el-button v-if="isContact" type="primary" class="action-btn" @click="startChat">
              <el-icon><ChatDotRound /></el-icon>
              {{ $t('chat.sendMessage') }}
            </el-button>

            <!-- Not a contact: Add friend -->
            <el-button v-else type="primary" class="action-btn" @click="addContact" :loading="addingContact">
              <el-icon><Plus /></el-icon>
              {{ $t('contact.addContact') }}
            </el-button>

            <!-- Block -->
            <el-button type="danger" plain class="action-btn" @click="blockUser" :loading="blocking">
              <el-icon><CircleClose /></el-icon>
              {{ $t('profile.blockUser') }}
            </el-button>
          </template>

          <!-- Blocked: Unblock -->
          <el-button v-else class="action-btn" @click="unblockUser" :loading="blocking">
            <el-icon><CircleCheck /></el-icon>
            {{ $t('profile.unblock') }}
          </el-button>
        </div>
      </div>

      <!-- Details section -->
      <div class="details-section glass-panel">
        <h3 class="section-title">{{ $t('profile.about') }}</h3>

        <div class="detail-grid">
          <!-- Email (based on privacy settings) -->
          <div class="detail-item" v-if="userProfile?.showEmail && userProfile?.email">
            <el-icon><Message /></el-icon>
            <div class="detail-content">
              <span class="label">{{ $t('auth.email') }}</span>
              <span class="value">{{ userProfile.email }}</span>
            </div>
          </div>

          <!-- Phone (based on privacy settings) -->
          <div class="detail-item" v-if="userProfile?.showPhone && userProfile?.phone">
            <el-icon><Phone /></el-icon>
            <div class="detail-content">
              <span class="label">{{ $t('auth.phone') }}</span>
              <span class="value">{{ userProfile.phone }}</span>
            </div>
          </div>

          <!-- Join date -->
          <div class="detail-item" v-if="userProfile?.createdAt">
            <el-icon><Calendar /></el-icon>
            <div class="detail-content">
              <span class="label">{{ $t('profile.joined') }}</span>
              <span class="value">{{ formatDate(userProfile.createdAt) }}</span>
            </div>
          </div>
        </div>

        <!-- Stats row -->
        <div class="stats-row" v-if="userStats">
          <div class="stat">
            <span class="stat-value">{{ userStats.contactCount || 0 }}</span>
            <span class="stat-label">{{ $t('profile.contacts') }}</span>
          </div>
          <div class="stat">
            <span class="stat-value">{{ userStats.groupCount || 0 }}</span>
            <span class="stat-label">{{ $t('profile.groups') }}</span>
          </div>
        </div>

        <!-- Mutual contacts -->
        <div class="mutual-section" v-if="mutualContacts.length > 0">
          <h4 class="mutual-title">{{ $t('profile.mutualContacts') }} ({{ mutualContacts.length }})</h4>
          <div class="mutual-list">
            <IdentityAvatar
              v-for="contact in mutualContacts.slice(0, 5)"
              :key="contact.id"
              :size="36"
              :src="contact.avatarUrl || contact.avatar"
              :entity-id="contact.id"
              :label="contact.nickname || contact.username"
              class="mutual-avatar"
            />
            <span v-if="mutualContacts.length > 5" class="mutual-more">+{{ mutualContacts.length - 5 }}</span>
          </div>
        </div>
      </div>

      <!-- Social links section -->
      <div class="social-section glass-panel" v-if="socialLinks && Object.keys(socialLinks).length > 0">
        <h3 class="section-title">{{ $t('profile.socialLinks') }}</h3>
        <div class="social-links">
          <a
            v-for="(url, platform) in socialLinks"
            :key="platform"
            :href="url"
            target="_blank"
            rel="noopener noreferrer"
            class="social-link"
          >
            <el-icon><Link /></el-icon>
            <span>{{ platform }}</span>
          </a>
        </div>
      </div>

      <div v-if="loading" class="profile-loading-overlay">
        <ParticleSphereLoader
          size="md"
          :visible="Boolean(loading)"
          :active="Boolean(loading)"
        />
      </div>
    </div>
  </div>
</template>

<script setup>
import IdentityAvatar from '@/components/identity/IdentityAvatar.vue'
import ParticleSphereLoader from '@/components/common/ParticleSphereLoader.vue'
import { ref, computed, onMounted, onBeforeUnmount, watch } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { goBack as returnToSource, mainLocation, readMainState, sameAccountSession } from '@/router/navigation'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { useContactStore } from '@/stores/contact'
import { useChatStore } from '@/stores/chat'
import { userAPI, contactAPI, chatAPI } from '@/services/api'
import { ElMessage, ElMessageBox } from 'element-plus'
import dayjs from 'dayjs'
import relativeTime from 'dayjs/plugin/relativeTime'
import {
  ArrowLeft, ChatDotRound, Plus, Message, Phone,
  Calendar, Link, CircleClose, CircleCheck
} from '@element-plus/icons-vue'

dayjs.extend(relativeTime)

const props = defineProps({
  id: {
    type: [String, Number],
    required: true
  }
})

const router = useRouter()
const route = useRoute()
const { t } = useI18n()
const userStore = useUserStore()
const contactStore = useContactStore()
const chatStore = useChatStore()

const loading = ref(true)
const addingContact = ref(false)
const userProfile = ref(null)
const userStats = ref(null)
const isContact = ref(false)
const isBlocked = ref(false)
const blocking = ref(false)
const mutualContacts = ref([])
const socialLinks = ref({})


// Computed properties
const userId = computed(() => Number(props.id) || Number(route.params.id))
const isSelf = computed(() => userStore.currentUser?.id != null && userId.value === Number(userStore.currentUser.id))
const isOnline = computed(() => userProfile.value?.isOnline)
const showOnlineStatus = computed(() => userProfile.value?.showOnlineStatus !== false)

const coverStyle = computed(() => {
  const bg = userProfile.value?.profileBackground
  if (bg) {
    if (bg.startsWith('http') || bg.startsWith('data:image')) {
      return { backgroundImage: `url(${bg})` }
    }
    return { background: bg }
  }
  return {}
})

// A reused /user/:id component must not return or fill data for an older ID.
let profileVersion = 0, profileAlive = true
onBeforeUnmount(() => { profileAlive = false; profileVersion += 1 })
const loadProfile = async () => {
  const version = ++profileVersion, path = route.path
  const targetId = userId.value, viewerId = userStore.currentUser?.id
  const current = () => profileAlive && profileVersion === version && route.path === path &&
    userId.value === targetId && userStore.currentUser?.id === viewerId
  loading.value = true
  userProfile.value = null
  try {
    if (isSelf.value) { await router.replace('/profile'); return }
    const response = await userAPI.getUserProfileForViewer(targetId, viewerId)
    if (!current()) return
    const quiet = promise => promise.then(result => result.data).catch(() => null)
    const [contact, blocked, mutual, links, stats] = await Promise.all([
      quiet(contactAPI.checkIsContact(viewerId, targetId)),
      quiet(contactAPI.checkBlocked(viewerId, targetId)),
      quiet(contactAPI.getMutualContacts(viewerId, targetId)),
      quiet(userAPI.getSocialLinks(targetId)), quiet(userAPI.getUserStats(targetId))
    ])
    if (!current()) return
    userProfile.value = response.data
    isContact.value = contact === true
    isBlocked.value = blocked?.isBlocked === true
    mutualContacts.value = mutual || []
    socialLinks.value = links || {}
    userStats.value = stats
  } catch (error) {
    if (!current()) return
    console.error('Failed to load user profile:', error)
    ElMessage.error(t('common.failed'))
    await returnToSource(router)
  } finally {
    if (current()) loading.value = false
  }
}

// Go back
const goBack = () => returnToSource(router)
watch(() => userStore.currentUser?.id, () => {
  profileVersion += 1
  if (profileAlive && route.name === 'UserProfile' && userStore.currentUser?.id) loadProfile()
}, { flush: 'sync' })

// Add contact
const addContact = async () => {
  addingContact.value = true
  try {
    await contactAPI.addContact(userStore.currentUser.id, userId.value)
    ElMessage.success('Friend request sent!')
    // Refresh contact status
    const contactCheck = await contactAPI.checkIsContact(userStore.currentUser.id, userId.value)
    isContact.value = contactCheck.data
  } catch (error) {
    console.error('Failed to add contact:', error)
    ElMessage.error('Failed to send friend request')
  } finally {
    addingContact.value = false
  }
}

// Block user
const blockUser = async () => {
  try {
    await ElMessageBox.confirm(
      t('profile.confirmBlock', { name: userProfile.value?.nickname }),
      t('profile.blockUser'),
      {
        confirmButtonText: t('common.confirm'),
        cancelButtonText: t('common.cancel'),
        type: 'warning'
      }
    )
  } catch (e) {
    return
  }
  blocking.value = true
  try {
    await contactAPI.blockUser(userStore.currentUser.id, userId.value)
    isBlocked.value = true
    ElMessage.success(t('profile.blockSuccess'))
  } catch (error) {
    ElMessage.error(t('profile.blockFailed'))
  } finally {
    blocking.value = false
  }
}

// Unblock user
const unblockUser = async () => {
  blocking.value = true
  try {
    await contactAPI.unblockUser(userStore.currentUser.id, userId.value)
    isBlocked.value = false
    ElMessage.success(t('profile.unblockSuccess'))
  } catch (error) {
    ElMessage.error(t('profile.unblockFailed'))
  } finally {
    blocking.value = false
  }
}

// Start chat
let chatRequest = 0
watch(() => [route.fullPath, userStore.currentUser, userStore.token], () => { ++chatRequest }, { flush: 'sync' })
const startChat = async () => {
  const request = ++chatRequest, version = profileVersion, path = route.fullPath, account = userStore.captureSession(), targetId = userId.value
  const current = () => profileAlive && request === chatRequest && profileVersion === version && route.fullPath === path &&
    sameAccountSession(account, userStore.captureSession()) && userId.value === targetId
  if (!current() || !userStore.isLoggedIn || !targetId) return
  try {
    const response = await chatAPI.createDirectChat(account.owner, targetId)
    if (!current()) return
    const location = mainLocation('chats', {}, {}, { kind: 'chat', id: response.data?.id })
    if (!readMainState(location.query).target) return
    // The remounted Main validates the existing owned chat GET. No stale Store
    // selection is used as an implicit cross-page navigation instruction.
    await router.push(location)
    if (!sameAccountSession(account, userStore.captureSession())) return
  } catch (error) {
    if (!current()) return
    console.error('Failed to start chat:', error)
    ElMessage.error(t('common.failed'))
  }
}

// Format time
const formatLastSeen = (time) => dayjs(time).fromNow()
const formatDate = (time) => dayjs(time).format('MMMM YYYY')

// Watch route changes
watch(() => route.params.id, (newId) => {
  if (newId) {
    loadProfile()
  }
})

onMounted(() => {
  loadProfile()
})
</script>

<style scoped>
/* Page container */
.user-profile-page {
  flex: 1;
  min-height: 0;
  height: 100%;
  background: var(--tg-background);
  overflow-y: auto;
}

.drag-region {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  height: 32px;
  -webkit-app-region: drag;
  z-index: 1000;
}

.profile-container {
  max-width: 680px;
  margin: 0 auto;
  padding: 48px 24px 32px;
  position: relative;
}

.profile-loading-overlay {
  position: absolute;
  inset: 0;
  z-index: 20;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--el-mask-color, rgba(255, 255, 255, 0.78));
  color: var(--nx-text-strong, var(--el-text-color-primary));
  pointer-events: auto;
}

.back-btn {
  position: fixed;
  top: 48px;
  left: 24px;
  z-index: 100;
  --el-button-bg-color: var(--nx-surface);
  --el-button-border-color: var(--nx-border);
  --el-button-text-color: var(--nx-text-primary);
  --el-button-hover-bg-color: var(--nx-surface-hover);
  --el-button-hover-border-color: var(--nx-border-hover);
  --el-button-hover-text-color: var(--nx-text-strong);
  background: var(--nx-surface);
  color: var(--nx-text-primary);
  border: 1px solid var(--nx-border);
  box-shadow: none;
}

.back-btn:hover {
  transform: scale(1.05);
}

/* Cover section */
.cover-section {
  height: 180px;
  border-radius: 16px;
  background-size: cover;
  background-position: center;
  position: relative;
  margin-bottom: -50px;
}

.default-gradient {
  background: linear-gradient(135deg, var(--nx-surface-active) 0%, var(--nx-surface-card) 50%, var(--nx-bg) 100%);
}

.cover-overlay {
  position: absolute;
  inset: 0;
  background: linear-gradient(to bottom, transparent 40%, var(--nx-scrim));
  opacity: 0.55;
  border-radius: 16px;
}

/* User card */
.user-card {
  position: relative;
  padding: 70px 32px 32px;
  text-align: center;
  border-radius: 16px;
  margin-bottom: 20px;
}

.avatar-section {
  position: absolute;
  top: -50px;
  left: 50%;
  transform: translateX(-50%);
}

.avatar-section .avatar-img {
  box-sizing: border-box;
  border-radius: 50%;
  font-size: 44px;
  border: 4px solid var(--tg-surface);
  box-shadow: var(--nx-shadow-md);
}

.status-dot {
  position: absolute;
  bottom: 6px;
  right: 6px;
  width: 18px;
  height: 18px;
  border-radius: 50%;
  background: var(--tg-offline);
  border: 3px solid var(--tg-surface);
}

.status-dot.online {
  background: var(--tg-online);
}

.user-info {
  margin-bottom: 20px;
}

.nickname {
  font-size: 26px;
  font-weight: 700;
  margin: 0 0 4px;
  color: var(--tg-text-primary);
}

.username {
  color: var(--tg-text-secondary);
  font-size: 14px;
  margin: 0 0 12px;
}

.bio {
  color: var(--tg-text-secondary);
  font-size: 15px;
  line-height: 1.6;
  margin: 0;
  max-width: 400px;
  margin-left: auto;
  margin-right: auto;
}

.status-text {
  margin-top: 12px;
  font-size: 13px;
}

.online-text {
  color: var(--tg-online);
  font-weight: 600;
}

.offline-text {
  color: var(--tg-text-tertiary);
}

/* Action buttons */
.action-buttons {
  display: flex;
  justify-content: center;
  gap: 12px;
}

.action-btn {
  min-width: 160px;
  height: 44px;
  font-size: 15px;
  font-weight: 600;
  border-radius: 12px;
}

/* Details section */
.details-section,
.social-section {
  border-radius: 16px;
  padding: 24px;
  margin-bottom: 20px;
}

.section-title {
  font-size: 13px;
  font-weight: 700;
  color: var(--tg-text-tertiary);
  margin: 0 0 16px;
  text-transform: uppercase;
  letter-spacing: 1px;
}

.detail-grid {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.detail-item {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 14px 16px;
  background: var(--tg-background);
  border-radius: 12px;
}

.detail-item .el-icon {
  font-size: 20px;
  color: var(--tg-primary);
}

.detail-content {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.detail-content .label {
  font-size: 12px;
  color: var(--tg-text-tertiary);
  font-weight: 600;
}

.detail-content .value {
  font-size: 14px;
  color: var(--tg-text-primary);
}

/* Stats row */
.stats-row {
  display: flex;
  justify-content: center;
  gap: 60px;
  margin-top: 24px;
  padding-top: 24px;
  border-top: 1px solid var(--tg-divider);
}

.stat {
  text-align: center;
}

.stat-value {
  display: block;
  font-size: 26px;
  font-weight: 700;
  color: var(--tg-primary);
}

.stat-label {
  font-size: 13px;
  color: var(--tg-text-tertiary);
  font-weight: 500;
}

/* Mutual contacts */
.mutual-section {
  margin-top: 24px;
  padding-top: 24px;
  border-top: 1px solid var(--tg-divider);
}

.mutual-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--tg-text-secondary);
  margin: 0 0 12px;
}

.mutual-list {
  display: flex;
  align-items: center;
  gap: 8px;
}

.mutual-avatar {
  box-sizing: border-box;
  border-radius: 50%;
  font-size: 14px;
  border: 2px solid var(--tg-surface);
}

.mutual-more {
  font-size: 13px;
  color: var(--tg-text-tertiary);
  font-weight: 600;
  margin-left: 4px;
}

/* Social links */
.social-links {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}

.social-link {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 10px 16px;
  background: var(--tg-background);
  border-radius: 10px;
  color: var(--tg-text-secondary);
  text-decoration: none;
  font-size: 14px;
  font-weight: 500;
  transition: all 0.2s ease;
}

.social-link:hover {
  background: var(--nx-primary);
  color: var(--nx-on-primary);
  transform: translateY(-2px);
}

.social-link .el-icon {
  font-size: 16px;
}

/* Glass panel */
.glass-panel {
  background: var(--tg-surface);
  border: 1px solid var(--tg-divider);
  box-shadow: var(--tg-shadow-soft);
}

/* Animation */
.animate-fade-in {
  animation: fadeIn 0.4s ease-out;
}

@keyframes fadeIn {
  from {
    opacity: 0;
    transform: translateY(10px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

/* Responsive */
@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
  .user-profile-page {
    padding: env(safe-area-inset-top, 0px) env(safe-area-inset-right, 0px) env(safe-area-inset-bottom, 0px) env(safe-area-inset-left, 0px);
    overflow-x: hidden;
    overscroll-behavior: contain;
  }

  .drag-region {
    display: none;
  }

  .back-btn {
    top: calc(8px + env(safe-area-inset-top, 0px));
    left: calc(8px + env(safe-area-inset-left, 0px));
    width: 44px;
    height: 44px;
  }

  .action-buttons {
    flex-direction: column;
    gap: 8px;
  }

  .action-btn {
    min-height: 44px;
    margin-left: 0;
    width: 100%;
  }

  .detail-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .detail-content {
    min-width: 0;
    overflow-wrap: anywhere;
  }
}

@media (max-width: 640px) {
  .profile-container {
    padding: 40px 16px 24px;
  }

  .cover-section {
    height: 140px;
    border-radius: 16px;
  }

  .user-card {
    padding: 60px 20px 24px;
  }

  .avatar-section .avatar-img {
    width: 100px !important;
    height: 100px !important;
  }

  .nickname {
    font-size: 22px;
  }

  .stats-row {
    gap: 40px;
  }

  .stat-value {
    font-size: 22px;
  }
}
</style>
