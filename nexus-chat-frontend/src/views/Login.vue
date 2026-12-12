<template>
  <div class="login-container">
    <!-- Drag region for window dragging -->
    <div class="drag-region"></div>
    <button
      type="button"
      class="login-theme-toggle"
      :disabled="themeToggleDisabled"
      :aria-busy="themeToggleDisabled"
      :title="themeToggleLabel"
      :aria-label="themeToggleLabel"
      :aria-pressed="settings.resolvedTheme === 'light'"
      @click="settings.toggleTheme()"
    >
      <span class="material-symbols-outlined" aria-hidden="true">{{ settings.resolvedTheme === 'light' ? 'dark_mode' : 'light_mode' }}</span>
    </button>
    <div class="login-card">
      <div class="logo-area">
        <div class="logo-circle">
          <img src="@/assets/images/nexus-emblem.png" alt="Nexus" class="logo-img" />
        </div>
        <h1>{{ $t('app.name') }}</h1>
        <p>{{ $t('app.tagline') }}</p>
      </div>

      <div class="form-area">
        <!-- Avatar Upload (Register Mode Only) -->
        <div
          v-if="!isLoginMode"
          class="avatar-upload"
          role="button"
          tabindex="0"
          :aria-label="$t('auth.addPhoto')"
          @click="triggerFileInput"
          @keydown.enter="triggerFileInput"
          @keydown.space.prevent="triggerFileInput"
        >
          <img v-if="avatarPreview" :src="avatarPreview" class="avatar-preview" />
          <div v-else class="avatar-placeholder">
            <el-icon :size="40"><Camera /></el-icon>
            <span>{{ $t('auth.addPhoto') }}</span>
          </div>
          <input
            type="file"
            ref="fileInput"
            accept="image/*"
            class="hidden-input"
            @change="handleFileChange"
          />
        </div>

        <!-- Login Form -->
        <div v-if="isLoginMode" class="input-group">
          <p v-if="signOutMessage" role="alert" class="login-feedback">{{ $t(signOutMessage) }}</p>
          <el-input
            v-model="loginForm.usernameOrEmail"
            autocomplete="username"
            :disabled="loading"
            :placeholder="$t('auth.usernameOrEmail')"
            size="large"
            class="custom-input"
            @keyup.enter="handleLogin"
          >
            <template #prefix>
              <el-icon><User /></el-icon>
            </template>
          </el-input>
          <el-input
            v-model="loginForm.password"
            autocomplete="current-password"
            :disabled="loading"
            :placeholder="$t('auth.password')"
            size="large"
            type="password"
            class="custom-input mt-3"
            show-password
            @keyup.enter="handleLogin"
          >
            <template #prefix>
              <el-icon><Lock /></el-icon>
            </template>
          </el-input>
          <div v-if="secondFactorRequired" class="second-factor mt-3">
            <label for="login-second-factor">{{ $t('auth.twoFactorCode') }}</label>
            <el-input
              id="login-second-factor" ref="factorInput" v-model="loginForm.twoFactorCode"
              size="large" class="custom-input mt-3" maxlength="32"
              autocomplete="one-time-code" :disabled="loading"
              :placeholder="$t('auth.twoFactorPlaceholder')"
              aria-describedby="login-factor-help" @keyup.enter="handleLogin"
            ><template #prefix><el-icon><Key /></el-icon></template></el-input>
            <p id="login-factor-help">{{ $t('auth.twoFactorHelp') }}</p>
          </div>
          <p v-if="loginError" role="alert" class="login-feedback">{{ $t(loginError) }}</p>
          <el-button v-if="recoveryEnabled" text :disabled="loading" @click="openRecovery">{{ $t('auth.recovery.title') }}</el-button>
        </div>

        <!-- Register Form -->
        <div v-else class="input-group">
          <el-input
            v-model="registerForm.username"
            :placeholder="$t('auth.username')"
            size="large"
            class="custom-input"
          >
            <template #prefix>
              <el-icon><User /></el-icon>
            </template>
          </el-input>

          <el-input
            v-if="registrationPolicy.inviteRequired"
            v-model="registerForm.inviteCode"
            :placeholder="$t('auth.inviteCode')"
            size="large"
            class="custom-input mt-3"
            maxlength="64"
          >
            <template #prefix>
              <el-icon><Ticket /></el-icon>
            </template>
          </el-input>

          <div class="email-code-row">
            <el-input
              v-model="registerForm.email"
              :placeholder="$t('auth.email')"
              size="large"
              class="custom-input email-input"
            >
              <template #prefix>
                <el-icon><Message /></el-icon>
              </template>
            </el-input>
            <el-button
              v-if="registrationPolicy.emailCodeRequired"
              type="primary"
              size="large"
              class="send-code-btn"
              :loading="sendingCode"
              :disabled="!canSendCode"
              @click="handleSendCode"
            >
              {{ countdown > 0 ? `${countdown}s` : $t('auth.sendCode') }}
            </el-button>
          </div>

          <el-input
            v-if="registrationPolicy.emailCodeRequired"
            v-model="registerForm.verificationCode"
            :placeholder="$t('auth.enterCode')"
            size="large"
            class="custom-input mt-3"
            maxlength="6"
          >
            <template #prefix>
              <el-icon><Key /></el-icon>
            </template>
          </el-input>

          <el-input
            v-model="registerForm.nickname"
            :placeholder="$t('auth.nickname')"
            size="large"
            class="custom-input mt-3"
          >
            <template #prefix>
              <el-icon><Postcard /></el-icon>
            </template>
          </el-input>

          <el-input
            v-model="registerForm.phone"
            :placeholder="$t('auth.phone') + ' ' + $t('auth.optional')"
            size="large"
            class="custom-input mt-3"
          >
            <template #prefix>
              <el-icon><Iphone /></el-icon>
            </template>
          </el-input>

          <el-input
            v-model="registerForm.password"
            :placeholder="$t('auth.password')"
            size="large"
            type="password"
            class="custom-input mt-3"
            show-password
          >
            <template #prefix>
              <el-icon><Lock /></el-icon>
            </template>
          </el-input>

          <el-input
            v-model="registerForm.confirmPassword"
            :placeholder="$t('auth.confirmPassword')"
            size="large"
            type="password"
            class="custom-input mt-3"
            show-password
          >
            <template #prefix>
              <el-icon><Lock /></el-icon>
            </template>
          </el-input>
        </div>

        <!-- Action Buttons -->
        <el-button
          type="primary"
          size="large"
          class="login-btn"
          :loading="loading"
          @click="isLoginMode ? handleLogin() : handleRegister()"
          :disabled="isLoginMode ? !isLoginValid : !isRegisterValid"
        >
          {{ isLoginMode ? $t('auth.loginButton') : $t('auth.registerButton') }}
        </el-button>

        <!-- Toggle Mode -->
        <div class="toggle-mode">
          <span>{{ isLoginMode ? $t('auth.noAccount') : $t('auth.haveAccount') }}</span>
          <a href="#" @click.prevent="toggleMode">{{ isLoginMode ? $t('auth.register') : $t('auth.login') }}</a>
        </div>
      </div>
    </div>
    <el-dialog v-model="recoveryVisible" :title="$t('auth.recovery.title')" width="min(420px, 92vw)" append-to-body @close="clearRecovery">
      <p>{{ $t('auth.recovery.help') }}</p>
      <p v-if="!recoveryEnabled">{{ $t('auth.recovery.unavailable') }}</p>
      <el-form v-else label-position="top" @submit.prevent="handleRecoveryReset">
        <el-form-item :label="$t('auth.email')">
          <el-input v-model="recoveryForm.email" autocomplete="email" maxlength="100" :disabled="recoveryBusy" />
        </el-form-item>
        <el-button :disabled="!recoveryEmailValid || recoveryBusy" @click="handleRecoveryCode">{{ $t('auth.sendCode') }}</el-button>
        <el-form-item :label="$t('auth.verificationCode')">
          <el-input v-model="recoveryForm.code" autocomplete="one-time-code" maxlength="6" :disabled="recoveryBusy" />
        </el-form-item>
        <el-form-item :label="$t('auth.recovery.newPassword')">
          <el-input v-model="recoveryForm.newPassword" type="password" show-password autocomplete="new-password" maxlength="128" :disabled="recoveryBusy" />
        </el-form-item>
        <el-form-item :label="$t('auth.confirmPassword')">
          <el-input v-model="recoveryForm.confirmPassword" type="password" show-password autocomplete="new-password" maxlength="128" :disabled="recoveryBusy" />
        </el-form-item>
        <el-form-item :label="$t('auth.twoFactorCode')">
          <el-input v-model="recoveryForm.twoFactorCode" autocomplete="one-time-code" maxlength="32" :disabled="recoveryBusy" />
        </el-form-item>
        <p>{{ $t('auth.recovery.factorHelp') }}</p>
        <el-button type="primary" native-type="submit" :loading="recoveryBusy" :disabled="!recoveryValid">{{ $t('auth.recovery.reset') }}</el-button>
      </el-form>
      <p v-if="recoveryFeedback" role="status">{{ $t(recoveryFeedback) }}</p>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, computed, reactive, onUnmounted, watch, nextTick } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { loginDestination } from '@/router/navigation'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { useSettingsStore } from '@/stores/settings'
import { authAPI, userAPI, resolveFileUrl } from '@/services/api'
import {
  DEFAULT_REGISTRATION_POLICY, normalizeRegistrationPolicy, isRegisterFormComplete, registerPayload, inviteForEmailCode
} from '@/services/registrationPolicy'
import { Camera, User, Lock, Message, Iphone, Postcard, Key, Ticket } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { needsSecondFactor, loginErrorKey, takeSignOutMessage } from '@/utils/loginSecurity.js'

const { t } = useI18n()
const router = useRouter()
const route = useRoute()
const userStore = useUserStore()
const settings = useSettingsStore()
const themeToggleDisabled = computed(() => !settings.ready || settings.busy)
const themeToggleLabel = computed(() => {
  if (themeToggleDisabled.value) return t('topBar.themeBusy')
  return settings.resolvedTheme === 'light' ? t('topBar.switchToDark') : t('topBar.switchToLight')
})

const isLoginMode = ref(true)
const loading = ref(false)
const sendingCode = ref(false)
const avatarPreview = ref(null)
const avatarFile = ref(null)  // 保存原始文件对象用于上传
const fileInput = ref(null)
const countdown = ref(0)
let countdownTimer = null

const loginForm = reactive({
  usernameOrEmail: '',
  password: '',
  twoFactorCode: ''
})

const registerForm = reactive({
  username: '',
  email: '',
  nickname: '',
  phone: '',
  password: '',
  confirmPassword: '',
  verificationCode: '',
  inviteCode: ''
})

const recoveryEnabled = ref(false)
const recoveryVisible = ref(false)
const recoveryBusy = ref(false)
const recoveryFeedback = ref('')
const recoveryForm = reactive({ email: '', code: '', newPassword: '', confirmPassword: '', twoFactorCode: '' })
let recoveryGeneration = 0
let recoveryPolicyGeneration = 0
const recoveryEmailValid = computed(() => recoveryForm.email.length <= 100 && /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(recoveryForm.email))
const recoveryValid = computed(() => recoveryEnabled.value && recoveryEmailValid.value &&
  /^\d{6}$/.test(recoveryForm.code) && recoveryForm.newPassword.length >= 8 &&
  recoveryForm.newPassword.length <= 128 && recoveryForm.newPassword === recoveryForm.confirmPassword)
const loadRecoveryPolicy = async () => {
  const generation = ++recoveryPolicyGeneration
  recoveryEnabled.value = false
  try {
    const { data } = await authAPI.getRecoveryPolicy()
    if (generation === recoveryPolicyGeneration) recoveryEnabled.value = data?.enabled === true
  } catch { /* Fail closed, never infer availability from registration or deployment. */ }
  return generation === recoveryPolicyGeneration && recoveryEnabled.value
}
const clearRecovery = () => {
  recoveryGeneration++
  recoveryBusy.value = false
  recoveryFeedback.value = ''
  Object.keys(recoveryForm).forEach(key => { recoveryForm[key] = '' })
}
const openRecovery = async () => {
  clearRecovery()
  recoveryVisible.value = true
  await loadRecoveryPolicy()
}
const handleRecoveryCode = async () => {
  if (!recoveryEmailValid.value || recoveryBusy.value || !recoveryEnabled.value) return
  const generation = recoveryGeneration
  const email = recoveryForm.email
  recoveryBusy.value = true
  recoveryFeedback.value = ''
  try {
    if (!await loadRecoveryPolicy() || generation !== recoveryGeneration) return
    const { data } = await authAPI.sendRecoveryCode(email)
    if (generation === recoveryGeneration) recoveryFeedback.value = data?.accepted === true
      ? 'auth.recovery.accepted' : 'auth.recovery.failed'
  } catch {
    if (generation === recoveryGeneration) recoveryFeedback.value = 'auth.recovery.failed'
  } finally {
    if (generation === recoveryGeneration) recoveryBusy.value = false
  }
}
const handleRecoveryReset = async () => {
  if (!recoveryValid.value || recoveryBusy.value) return
  const generation = recoveryGeneration
  recoveryBusy.value = true
  recoveryFeedback.value = ''
  try {
    if (!await loadRecoveryPolicy() || generation !== recoveryGeneration) return
    const { data } = await authAPI.resetPassword({ email: recoveryForm.email, code: recoveryForm.code,
      newPassword: recoveryForm.newPassword, twoFactorCode: recoveryForm.twoFactorCode.trim() })
    if (generation !== recoveryGeneration) return
    if (data?.success !== true || data?.sessionsRevoked !== true) {
      recoveryFeedback.value = 'auth.recovery.failed'
      return
    }
    recoveryVisible.value = false
    clearRecovery()
    // Anonymous recovery never mutates a possibly newer signed-in account.
    ElMessage.success(t('auth.recovery.success'))
  } catch {
    if (generation === recoveryGeneration) recoveryFeedback.value = 'auth.recovery.failed'
  } finally {
    if (generation === recoveryGeneration) recoveryBusy.value = false
  }
}
loadRecoveryPolicy()

const secondFactorRequired = ref(false)
const factorInput = ref(null)
const loginError = ref('')
const signOutMessage = ref(takeSignOutMessage())
watch([() => loginForm.usernameOrEmail, () => loginForm.password], () => {
  secondFactorRequired.value = false
  loginForm.twoFactorCode = ''
  loginError.value = ''
}, { flush: 'sync' })
const isLoginValid = computed(() => Boolean(loginForm.usernameOrEmail && loginForm.password &&
  (!secondFactorRequired.value || loginForm.twoFactorCode.trim())))

// What this backend asks of a new account; until it answers, the form is the usual one.
const registrationPolicy = ref(DEFAULT_REGISTRATION_POLICY)

const loadRegistrationPolicy = async () => {
  try {
    registrationPolicy.value = normalizeRegistrationPolicy((await authAPI.getRegistrationPolicy()).data)
  } catch {
    registrationPolicy.value = DEFAULT_REGISTRATION_POLICY
  }
}

const isRegisterValid = computed(() => isRegisterFormComplete(registerForm, registrationPolicy.value))

const canSendCode = computed(() => {
  const emailRegex = /^[^\s@]+@[^\s@]+\.[^\s@]+$/
  return emailRegex.test(registerForm.email) && countdown.value === 0 && !sendingCode.value &&
         (!registrationPolicy.value.inviteRequired || Boolean(registerForm.inviteCode.trim()))
})

const toggleMode = () => {
  if (loading.value) return
  loginError.value = ''
  signOutMessage.value = null
  secondFactorRequired.value = false
  loginForm.twoFactorCode = ''
  isLoginMode.value = !isLoginMode.value
  // Reset forms
  loginForm.usernameOrEmail = ''
  loginForm.password = ''
  Object.keys(registerForm).forEach(key => registerForm[key] = '')
  avatarPreview.value = null
  avatarFile.value = null  // 重置文件对象
  countdown.value = 0
  if (countdownTimer) {
    clearInterval(countdownTimer)
    countdownTimer = null
  }
  if (!isLoginMode.value) loadRegistrationPolicy()
}

const triggerFileInput = () => {
  fileInput.value.click()
}

const handleFileChange = (event) => {
  const file = event.target.files[0]
  if (file) {
    if (file.size > 2 * 1024 * 1024) {
      ElMessage.warning(t('auth.imageSizeWarning'))
      return
    }
    avatarFile.value = file  // 保存文件对象用于上传
    const reader = new FileReader()
    reader.onload = (e) => {
      avatarPreview.value = e.target.result
    }
    reader.readAsDataURL(file)
  }
}

const startCountdown = () => {
  countdown.value = 60
  countdownTimer = setInterval(() => {
    countdown.value--
    if (countdown.value <= 0) {
      clearInterval(countdownTimer)
      countdownTimer = null
    }
  }, 1000)
}

const handleSendCode = async () => {
  if (!canSendCode.value) return

  const emailRegex = /^[^\s@]+@[^\s@]+\.[^\s@]+$/
  if (!emailRegex.test(registerForm.email)) {
    ElMessage.error(t('auth.invalidEmail'))
    return
  }

  sendingCode.value = true
  try {
    await authAPI.sendVerificationCode(registerForm.email, 'REGISTER', inviteForEmailCode(registerForm, registrationPolicy.value))
    ElMessage.success(t('auth.codeSent'))
    startCountdown()
  } catch (error) {
    ElMessage.error(error.response?.data?.message || t('auth.codeSendFailed'))
  } finally {
    sendingCode.value = false
  }
}

const handleLogin = async () => {
  if (!isLoginValid.value || loading.value) return

  loading.value = true
  loginError.value = ''
  let focusFactor = false
  try {
    await userStore.login(loginForm.usernameOrEmail, loginForm.password, loginForm.twoFactorCode.trim())
    if (route.name === 'Login') await router.replace(loginDestination(router, route.query))
  } catch (error) {
    loginError.value = loginErrorKey(error)
    if (needsSecondFactor(error)) {
      secondFactorRequired.value = true
      loginForm.twoFactorCode = ''
      focusFactor = true
    } else ElMessage.error(t(loginError.value))
  } finally {
    loading.value = false
    if (focusFactor) {
      await nextTick()
      factorInput.value?.focus()
    }
  }
}

const handleRegister = async () => {
  if (!isRegisterValid.value) return

  if (registerForm.password !== registerForm.confirmPassword) {
    ElMessage.error(t('auth.passwordMismatch'))
    return
  }

  // Basic email validation
  const emailRegex = /^[^\s@]+@[^\s@]+\.[^\s@]+$/
  if (!emailRegex.test(registerForm.email)) {
    ElMessage.error(t('auth.invalidEmail'))
    return
  }

  if (registrationPolicy.value.emailCodeRequired && !registerForm.verificationCode) {
    ElMessage.error(t('auth.codeRequired'))
    return
  }

  loading.value = true
  try {
    const chosenAvatar = avatarFile.value ? avatarPreview.value : null
    await userStore.register(registerPayload(registerForm, registrationPolicy.value))
    // Uploading needs a signed-in account, so the picture can only be sent once the
    // account exists. Sending it before registering was always refused.
    if (chosenAvatar?.startsWith('data:image/')) {
      const owner = userStore.currentUser?.id
      try {
        const { data } = await userAPI.uploadAvatar(owner, chosenAvatar)
        if (userStore.currentUser?.id === owner) await userStore.updateAvatar(resolveFileUrl(data?.avatarUrl))
      } catch (uploadError) {
        console.error('Avatar upload failed:', uploadError)
        // 头像上传失败不阻止注册，但提示用户可稍后设置
        ElMessage.warning(t('auth.avatarUploadFailed'))
      }
    }
    if (route.name === 'Login') await router.replace(loginDestination(router, route.query))
    ElMessage.success(t('auth.registerSuccess') || 'Registration successful')
  } catch (error) {
    ElMessage.error(error || t('auth.registerFailed'))
  } finally {
    loading.value = false
  }
}

onUnmounted(() => {
  clearRecovery()
  recoveryPolicyGeneration++
  loginForm.password = ''
  loginForm.twoFactorCode = ''
  if (countdownTimer) {
    clearInterval(countdownTimer)
  }
})
</script>

<style scoped>
.login-container {
  height: 100vh;
  display: flex;
  justify-content: center;
  align-items: center;
  background-color: var(--nx-bg);
  color: var(--nx-text-primary);
  font-family: 'Geist Sans', sans-serif;
  position: relative;
}

.login-theme-toggle {
  position: absolute;
  top: 16px;
  right: 16px;
  z-index: 1001;
  width: 36px;
  height: 36px;
  border-radius: 999px;
  border: 1px solid var(--nx-border);
  background: var(--nx-surface);
  color: var(--nx-text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  -webkit-app-region: no-drag;
  transition: background-color 0.15s ease, color 0.15s ease, border-color 0.15s ease;
}

.login-theme-toggle:hover:not(:disabled) {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
  border-color: var(--nx-border-hover);
}

.login-theme-toggle:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.login-theme-toggle .material-symbols-outlined {
  font-size: 18px;
}

/* Drag region for window dragging */
.drag-region {
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  height: 32px;
  -webkit-app-region: drag;
  z-index: 1000;
}

.login-card {
  background: var(--nx-surface);
  border: 1px solid var(--nx-border);
  width: 100%;
  max-width: 420px;
  border-radius: 12px;
  box-shadow: var(--nx-shadow-lg);
  padding: 40px;
  text-align: center;
  max-height: 90vh;
  overflow-y: auto;
}

.logo-area {
  margin-bottom: 32px;
}

.logo-circle {
  width: 80px;
  height: 80px;
  display: flex;
  justify-content: center;
  align-items: center;
  margin: 0 auto 16px;
}

.logo-img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

h1 {
  font-size: 24px;
  font-weight: 700;
  color: var(--nx-text-primary);
  margin-bottom: 4px;
}

p {
  color: var(--nx-text-muted);
  font-size: 14px;
}

.avatar-upload {
  width: 80px;
  height: 80px;
  border-radius: 50%;
  background: var(--nx-surface-raised);
  margin: 0 auto 24px;
  display: flex;
  justify-content: center;
  align-items: center;
  cursor: pointer;
  overflow: hidden;
  transition: all 0.3s ease;
  border: 1px dashed var(--nx-outline-medium);
}

.avatar-upload:hover {
  border-color: var(--nx-primary);
  background: var(--nx-tint-2);
}

.avatar-preview {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.avatar-placeholder {
  display: flex;
  flex-direction: column;
  align-items: center;
  color: var(--nx-text-subtle);
  font-size: 10px;
}

.hidden-input {
  display: none;
}

.input-group {
  margin-bottom: 24px;
}

.mt-3 {
  margin-top: 12px;
}

.email-code-row {
  display: flex;
  gap: 8px;
  margin-top: 12px;
}

.email-input {
  flex: 1;
}

.send-code-btn {
  flex-shrink: 0;
  min-width: 100px;
  height: 44px;
  border-radius: 999px;
  font-size: 13px;
}

/* The fields take the shared capsule from prism.css (44px at this size); the
   two buttons beside and below them are rounded to match. */

.login-btn {
  width: 100%;
  height: 44px;
  border-radius: 999px;
  font-size: 16px;
  font-weight: 600;
  background: var(--nx-primary);
  color: var(--nx-on-primary);
  border: none;
  margin-bottom: 16px;
}

.login-btn:hover {
  background: var(--nx-primary-hover);
  color: var(--nx-on-primary);
}

.login-btn:disabled {
  background: var(--nx-primary-disabled-bg);
  color: var(--nx-primary-disabled-fg);
}

.toggle-mode {
  font-size: 14px;
  color: var(--nx-text-muted);
}

.toggle-mode a {
  color: var(--nx-text-strong);
  text-decoration: none;
  font-weight: 600;
  margin-left: 4px;
}

.toggle-mode a:hover {
  text-decoration: underline;
}

.second-factor, .login-feedback { text-align: left; }
.second-factor label { color: var(--nx-text-primary); font-size: 14px; }
.second-factor p, .login-feedback { line-height: 1.6; overflow-wrap: anywhere; }
.login-feedback { color: var(--nx-text-primary); }

/* Scrollbar styling for the card */
.login-card::-webkit-scrollbar {
  width: 4px;
}

.login-card::-webkit-scrollbar-thumb {
  background-color: var(--nx-surface-active);
  border-radius: 2px;
}

/* Mobile Responsive Styles */
@media (max-width: 768px) {
  .login-container {
    padding: 20px 16px;
    align-items: flex-start;
    padding-top: 60px;
  }

  .drag-region {
    height: 44px;
  }

  .login-card {
    max-width: 100%;
    padding: 24px 20px;
    border-radius: 20px;
    max-height: calc(100vh - 100px);
  }

  .logo-area {
    margin-bottom: 24px;
  }

  .logo-circle {
    width: 64px;
    height: 64px;
    margin-bottom: 12px;
  }

  h1 {
    font-size: 20px;
  }

  p {
    font-size: 13px;
  }

  .avatar-upload {
    width: 72px;
    height: 72px;
    margin-bottom: 20px;
  }

  .input-group {
    margin-bottom: 20px;
  }

  .custom-input :deep(.el-input__inner) {
    font-size: 16px; /* Prevent iOS zoom */
  }

  .email-code-row {
    flex-direction: column;
    gap: 12px;
  }

  .send-code-btn {
    width: 100%;
    min-width: unset;
  }

  .login-btn {
    height: 48px;
    font-size: 15px;
  }

  .toggle-mode {
    font-size: 13px;
  }
}

/* Small phones */
@media (max-width: 375px) {
  .login-container {
    padding: 16px 12px;
    padding-top: 50px;
  }

  .login-card {
    padding: 20px 16px;
  }

  .logo-circle {
    width: 56px;
    height: 56px;
  }

  h1 {
    font-size: 18px;
  }
}
</style>
