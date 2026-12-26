<template>
  <section class="terminal-targets" :aria-label="t('title')">
    <div class="terminal-list-heading">
      <strong>{{ t('title') }}</strong>
    </div>

    <section class="terminal-section" aria-labelledby="local-processes-heading">
      <div class="terminal-section-heading">
        <strong id="local-processes-heading">{{ t('localProcesses') }}</strong>
        <div class="terminal-actions">
          <span class="terminal-online-count">{{ t('sessionsOnline', { count: localVisibleLiveSessionCount }) }}</span>
          <el-button v-if="localMonitorNeedsEnable" size="small" :disabled="terminal.localSetupBusy || !localSelectionCanEnable" @click="enableSelectedLocalObservation">{{ t('enableLocalObservation') }}</el-button>
          <el-popconfirm v-if="localMonitorSelectionEnabled" :title="t('confirmRevokeLocalObservation', { products: selectedLocalProductNames })" @confirm="revokeSelectedLocalObservation">
            <template #reference><el-button size="small" :disabled="terminal.localSetupBusy" @click="prepareSelectedLocalObservationRevoke">{{ t('revokeLocalObservation') }}</el-button></template>
          </el-popconfirm>
          <button type="button" :disabled="terminal.localDiscovery.status === 'loading'" @click="refreshLocal" :title="t('refreshLocal')" :aria-label="t('refreshLocal')">↻</button>
        </div>
      </div>
      <div class="terminal-product-selection" role="group" :aria-label="t('localProductSelection')">
        <el-checkbox v-for="product in localProductOptions" :key="product.id" class="terminal-product-choice"
          :data-local-product="product.id" :model-value="selectedLocalProducts.includes(product.id)"
          :disabled="terminal.localSetupBusy" @change="selectLocalProduct(product.id, $event)">
          <span class="terminal-product-copy"><span>{{ t(product.labelKey) }}</span><small>{{ t(localProductStatusKey(product.id)) }}</small></span>
        </el-checkbox>
      </div>
      <p class="terminal-hint" role="status">{{ t(localMonitorMessageKey, { products: localMonitorProductNames }) }}</p>
      <p v-if="localProductActionMessageKey" class="terminal-hint terminal-hint--error" role="status">{{ t(localProductActionMessageKey) }}</p>
      <p v-if="terminal.localDiscovery.observationErrors?.length" class="terminal-hint terminal-hint--error" role="status">{{ t('discoveryInvalidSessions', { count: terminal.localDiscovery.observationErrors.length }) }}</p>
      <p v-else-if="terminal.localDiscovery.status === 'degraded' && terminal.localProcesses.length" class="terminal-hint" role="status">{{ t('discoveryDegraded') }}</p>
      <div v-if="localSessionGroups.length" class="terminal-session-groups">
        <el-card v-for="group in localSessionGroups" :key="group.agentKind" class="terminal-session-card" shadow="never">
          <div class="terminal-session-card-heading">
            <strong>{{ processName(group.agentKind) }}</strong>
            <span>{{ t('unassignedProject') }}</span>
          </div>
          <ul class="terminal-local-session-list">
            <li v-for="session in group.sessions" :key="session.id + ':' + session.instanceId + ':' + session.lifecycleGeneration" class="terminal-local-session">
              <div class="terminal-local-session-heading">
                <strong>{{ t('observedSession', { product: processName(session.agentKind) }) }}</strong>
                <code v-if="session.sessionId" class="terminal-session-id">{{ session.sessionId }}</code>
                <span class="terminal-session-state" :class="session.lifecycle === 'live' ? 'is-online' : ''">{{ t(sessionLifecycleKey(session)) }}</span>
              </div>
              <small>{{ t(sessionTaskStateKey(session)) }}<template v-if="session.startedAt"> · {{ settings.format(session.startedAt, 'MM-DD HH:mm:ss') }}</template></small>
            </li>
          </ul>
        </el-card>
      </div>
      <ul v-else-if="terminal.localProcesses.length" class="terminal-process-list">
        <li v-for="process in terminal.localProcesses" :key="process.id" class="terminal-process">
          <strong>{{ processName(process.agentKind) }}</strong>
          <span class="terminal-process-state" :class="process.processAlive ? 'is-online' : 'is-offline'">
            <span class="terminal-state-dot" aria-hidden="true"></span>{{ process.processAlive ? t('processOnline') : t('processOffline') }}
          </span>
          <small>{{ t('taskUnknown') }}</small>
        </li>
      </ul>
      <div v-else class="terminal-empty-state" role="status">
        <span class="terminal-empty-mark" aria-hidden="true">⌁</span>
        <strong>{{ t(localEmptyKey) }}</strong>
        <p>{{ t('localObservationUnavailable') }}</p>
        <small>{{ t('discoveryBoundary') }}</small>
      </div>
    </section>

    <section class="terminal-section" aria-labelledby="remote-sessions-heading">
      <div class="terminal-section-heading">
        <strong id="remote-sessions-heading">{{ t('remoteSessions') }}</strong>
        <div class="terminal-actions">
          <button type="button" @click="refreshRemote" :title="t('refresh')" :aria-label="t('refresh')">↻</button>
          <button type="button" class="terminal-pair-button" @click="showHosts" :title="t('pairRemoteHost')" :aria-label="t('pairRemoteHost')">＋ {{ t('pairRemoteHost') }}</button>
        </div>
      </div>
      <p v-if="terminal.error" role="status" class="terminal-hint terminal-hint--error">{{ terminal.error }}</p>
      <ul v-if="filteredRemoteTargets.length" class="terminal-target-list">
        <li v-for="target in filteredRemoteTargets" :key="target.targetId + ':' + target.instanceId">
          <button type="button" class="terminal-target" :class="{ selected: terminal.selected?.targetId === target.targetId }" :aria-pressed="terminal.selected?.targetId === target.targetId" @click="terminal.select(target)">
            <strong>{{ target.name }}</strong><span>{{ target.kind }} · {{ t(target.location) }} · {{ target.hostName }}</span>
            <span>{{ t(target.connectionState) }} · {{ t(target.taskState) }}</span>
            <time v-if="target.lastSeenAt" :datetime="target.lastSeenAt">{{ settings.format(target.lastSeenAt, 'MM-DD HH:mm:ss') }}</time>
          </button>
        </li>
      </ul>
      <div v-else class="terminal-empty-state" role="status">
        <span class="terminal-empty-mark" aria-hidden="true">⌁</span>
        <strong>{{ t(remoteEmptyKey) }}</strong>
        <p>{{ t('remoteEmptyHelp') }}</p>
        <small>{{ t('discoveryBoundary') }}</small>
      </div>
    </section>

    <el-dialog v-model="hostsOpen" append-to-body destroy-on-close width="min(480px, 94vw)" :title="t('pairRemoteHost')" class="wb-overlay" @keydown.esc.stop="hostsOpen = false">
      <div class="terminal-hosts">
        <p>{{ t('hostSetup') }}</p>
        <div v-for="host in terminal.hosts" :key="host.hostId" class="terminal-host">
          <span>{{ host.name }} · {{ t(host.connectionState) }}</span>
          <button v-if="host.registered && host.connectionState !== 'revoked'" type="button" @click="prepareRevoke(host)">{{ t('revokeHost') }}</button>
        </div>
        <form @submit.prevent="register">
          <label>{{ t('hostId') }}<select v-model="hostId" required><option value="" disabled>—</option><option v-for="host in availableHosts" :key="host.hostId" :value="host.hostId">{{ host.hostId }}</option></select></label>
          <label>{{ t('name') }}<input v-model="hostName" maxlength="100" required /></label>
          <label class="terminal-checkbox"><input v-model="confirmed" type="checkbox" required />{{ t('registered') }}</label>
          <button type="submit" :disabled="hostBusy || !confirmed">{{ t('pairRemoteHost') }}</button>
        </form>
        <p v-if="hostError" role="alert">{{ hostError }}</p><small>{{ t('retention') }}</small>
      </div>
    </el-dialog>
    <el-dialog v-model="revokeOpen" append-to-body destroy-on-close width="min(480px, 94vw)" :title="t('revokeHost')" class="wb-overlay" @keydown.esc.stop="revokeOpen = false">
      <p v-if="revokeTicket">{{ t('confirmRevoke') }} · {{ revokeTicket.name }} ({{ revokeTicket.hostId }})</p>
      <button type="button" @click="revokeOpen = false">{{ t('cancel') }}</button>
      <button type="button" :disabled="!revokeTicket || !accountCurrent(revokeTicket.account)" @click="revokeHost">{{ t('confirm') }}</button>
    </el-dialog>
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useExternalTerminalStore } from '@/stores/externalTerminal'
import { useSettingsStore } from '@/stores/settings'
import { useUserStore } from '@/stores/user'
import { resetHostRegistrationDraft } from './externalTerminalModel.mjs'
import { terminalMessages } from './terminalMessages.mjs'
import { enabledLocalObservationProducts, LEGACY_LOCAL_OBSERVATION_PRODUCT_IDS,
  LOCAL_OBSERVATION_PRODUCT_IDS, normalizeLocalObservationProducts } from '@/services/terminalApi'

const localMessages = {
  zh: {
    ...terminalMessages.zh,
    localProcesses: '本机终端进程', remoteSessions: '已配对的远程终端会话', pairRemoteHost: '配对远程主机',
    refreshLocal: '刷新本机进程', onlineCount: '在线 {count}', processOnline: '在线', processOffline: '离线', taskUnknown: '任务状态未知',
    taskIdle: '任务状态：空闲', taskRunning: '任务状态：运行中', taskAborted: '任务状态：已中止', taskEnded: '会话已结束，不代表任务已完成',
    discoveryLoading: '正在查询本机终端进程…', discoveryDisabled: '自动发现未启用',
    discoveryAuth: '登录状态不可用，请重新登录后再查看。', discoveryForbidden: '当前账号无权读取本机终端进程。',
    discoveryUnavailable: '自动发现暂不可用，可手动刷新重试。', discoveryDegraded: '部分进程无法安全识别；下方只显示已确认的进程。',
    discoveryInvalidSessions: 'Pi 监控有 {count} 项记录或来源未通过校验，已拒收；其余有效会话与进程仍保留。',
    noLocalProcesses: '当前没有已确认的 Claude Code、Pi CLI 或 Codex 本机进程。',
    localObservationUnavailable: '授权并安装对应监控组件后才会观察 CLI 会话；没有可信任务事件时显示未知。',
    discoveryBoundary: '未授权工作区归组时，真实会话显示在“未归属项目”；不读取正文或会话历史。',
    enableLocalObservation: '启用本机监控', revokeLocalObservation: '撤销本机监控',
    localMonitorChecking: '正在检查本机桥接与授权状态…', localMonitorBridgeRequired: '需要 Nexus 桌面本机桥；网页不会扫描本机。',
    localProductSelection: '本机观察产品选择', localProductClaude: 'Claude Code', localProductPi: 'Pi CLI', localProductCodex: 'Codex',
    localProductUnknown: '状态尚未从本机桥读取', localProductInstalled: '本机观察组件已安装', localProductNotInstalled: '本机观察组件未安装',
    localProductUnavailable: '本机观察组件暂不可用', localProductConflict: '检测到冲突；不会覆盖现有文件',
    localCodexUnsupported: 'Unsupported · consent required · dry-run only',
    localProductFailed: '本机观察启用失败，其他产品不受影响', localProductConsentCancelled: '所选产品的原生确认已取消，未新增授权。',
    localProductCleanupPending: '所选产品清理尚未完成；其新会话不再展示，其他产品继续观察。',
    localProductActionUnavailable: '所选产品的操作未确认完成；不会将未确认状态视为成功。',
    localMonitorSetupRequired: '本机会话来源尚未就绪，请检查监控安装与授权状态。',
    localMonitorForbidden: '当前账号没有这台设备的观察授权。', localMonitorBoundElsewhere: '本机观察设备已绑定到其他账号，请先在原账号撤销。', localMonitorUnavailable: '本机观察暂不可用；可重试查询授权状态。',
    localMonitorNeedsEnable: '尚未启用本机监控。启用时会由系统原生对话框说明并确认安装 metadata-only 观察钩子。',
    confirmRevokeLocalObservation: '撤销所选产品（{products}）的本机观察组件？',
    localMonitorActive: '本机观察已授权；已安装监控：{products}。只接收安装后新建或恢复会话的 metadata，不回溯扫描。',
    localMonitorRevoked: '本机监控已撤销。', localMonitorRevocationPending: '本机监控已停止；账号撤销将在桥接恢复后完成。',
    sessionsOnline: '会话在线 {count}', unassignedProject: '未归属项目 · 工作区未授权', observedSession: '{product} 会话',
    sessionObservedLive: '会话进程在线', sessionEnded: '会话已结束', sessionUnmatched: '进程状态未确认',
    remoteEmpty: '暂无已配对的远程终端会话。', remoteEmptyHelp: '配对远程主机后，已连接的会话会显示在这里。',
    noMatch: '没有匹配的远程会话。'
  },
  en: {
    ...terminalMessages.en,
    localProcesses: 'Local terminal processes', remoteSessions: 'Paired remote terminal sessions', pairRemoteHost: 'Pair remote host',
    refreshLocal: 'Refresh local processes', onlineCount: 'Online {count}', processOnline: 'Online', processOffline: 'Offline', taskUnknown: 'Task status unknown',
    taskIdle: 'Task state: idle', taskRunning: 'Task state: running', taskAborted: 'Task state: aborted', taskEnded: 'Session ended; task completion is not confirmed',
    discoveryLoading: 'Checking local terminal processes…', discoveryDisabled: 'Automatic discovery is not enabled',
    discoveryAuth: 'Your sign-in is unavailable. Sign in again to view local processes.', discoveryForbidden: 'This account cannot read local terminal processes.',
    discoveryUnavailable: 'Automatic discovery is unavailable. Refresh to retry.', discoveryDegraded: 'Some processes could not be identified safely; only confirmed processes are shown.',
    discoveryInvalidSessions: '{count} Pi records or sources failed validation and were rejected; other valid sessions and processes were retained.',
    noLocalProcesses: 'No confirmed local Claude Code, Pi CLI or Codex processes.',
    localObservationUnavailable: 'CLI sessions require authorization and the corresponding monitor; task state stays unknown without trusted events.',
    discoveryBoundary: 'Without separate workspace permission, real sessions stay under “Unassigned project”; no body or session history is read.',
    enableLocalObservation: 'Enable local monitoring', revokeLocalObservation: 'Revoke local monitoring',
    localMonitorChecking: 'Checking the local bridge and authorization…', localMonitorBridgeRequired: 'The Nexus desktop bridge is required; the web page does not scan this machine.',
    localProductSelection: 'Local observation product selection', localProductClaude: 'Claude Code', localProductPi: 'Pi CLI', localProductCodex: 'Codex',
    localProductUnknown: 'Status not returned by the local bridge', localProductInstalled: 'Local observation component installed', localProductNotInstalled: 'Local observation component not installed',
    localProductUnavailable: 'Local observation component unavailable', localProductConflict: 'Conflict detected; existing files will not be overwritten',
    localCodexUnsupported: 'Unsupported · consent required · dry-run only',
    localProductFailed: 'Local observation failed; other products are unaffected', localProductConsentCancelled: 'Native confirmation for the selected products was cancelled; no new consent was granted.',
    localProductCleanupPending: 'Selected product cleanup is pending; its new sessions are hidden while other products remain observed.',
    localProductActionUnavailable: 'The selected product operation is not confirmed; an unknown result is not success.',
    localMonitorSetupRequired: 'Local session sources are not ready; check the monitor installation and consent state.',
    localMonitorForbidden: 'This account is not authorized to observe this device.', localMonitorBoundElsewhere: 'This device is bound to another account. Revoke it from that account first.', localMonitorUnavailable: 'Local observation is unavailable; retry the authorization check.',
    localMonitorNeedsEnable: 'Local monitoring is off. Enabling it opens a native confirmation for metadata-only observation hooks.',
    confirmRevokeLocalObservation: 'Revoke local observation components for the selected products ({products})?',
    localMonitorActive: 'Local observation is authorized. Installed monitors: {products}. Only metadata from sessions started or resumed after installation is observed; no history is scanned.',
    localMonitorRevoked: 'Local monitoring has been revoked.', localMonitorRevocationPending: 'Local monitoring is stopped; account revocation will complete when the bridge reconnects.',
    sessionsOnline: 'Sessions online {count}', unassignedProject: 'Unassigned project · workspace access not granted', observedSession: '{product} session',
    sessionObservedLive: 'Session process online', sessionEnded: 'Session ended', sessionUnmatched: 'Process not confirmed',
    remoteEmpty: 'No paired remote terminal sessions yet.', remoteEmptyHelp: 'Paired remote hosts appear here when they have connected sessions.',
    noMatch: 'No remote sessions match.'
  }
}

const props = defineProps({ query: { type: String, default: '' } })
const terminal = useExternalTerminalStore(), settings = useSettingsStore(), user = useUserStore()
const { t } = useI18n({ useScope: 'local', messages: localMessages })
const remoteTargets = computed(() => terminal.targets.filter(target => target.location === 'remote'))
const filteredRemoteTargets = computed(() => remoteTargets.value.filter(target =>
  [target.name, target.hostName, target.kind].join(' ').toLowerCase().includes(props.query.trim().toLowerCase())))
const localSessionGroups = computed(() => {
  const groups = new Map()
  for (const session of terminal.localSessions) {
    if (!LEGACY_LOCAL_OBSERVATION_PRODUCT_IDS.includes(session.agentKind)) continue
    const group = groups.get(session.agentKind) || { agentKind: session.agentKind, sessions: [] }
    group.sessions.push(session)
    groups.set(session.agentKind, group)
  }
  return [...groups.values()]
})
const localVisibleLiveSessionCount = computed(() => localSessionGroups.value.reduce((count, group) =>
  count + group.sessions.filter(session => session.lifecycle === 'live' && session.sessionId).length, 0))
const localMonitorProducts = computed(() => enabledLocalObservationProducts(terminal.localSetup, user.currentUser?.id))
const localMonitorEnabled = computed(() => localMonitorProducts.value.length > 0)
const localMonitorProductNames = computed(() => localMonitorProducts.value.map(processName).join(', '))
const productLabelKeys = { 'claude-code': 'localProductClaude', 'pi-cli': 'localProductPi', codex: 'localProductCodex' }
const localProductOptions = LOCAL_OBSERVATION_PRODUCT_IDS.map(id => ({ id, labelKey: productLabelKeys[id] }))
const selectedLocalProducts = ref([...LEGACY_LOCAL_OBSERVATION_PRODUCT_IDS]), localRevokeTicket = ref(null)
const selectedLocalProductNames = computed(() => selectedLocalProducts.value.map(processName).join(', '))
const localMonitorSelectionEnabled = computed(() => localMonitorProducts.value.some(kind => selectedLocalProducts.value.includes(kind)))
const localSelectionCanEnable = computed(() => selectedLocalProducts.value.some(kind => kind !== 'codex' &&
  terminal.localSetup.products?.[kind]?.available === true && !localMonitorProducts.value.includes(kind)))
const localMonitorNeedsEnable = computed(() => localSelectionCanEnable.value &&
  !['bridge_required', 'forbidden', 'unavailable', 'bound_elsewhere', 'revocation_pending', 'auth', 'idle'].includes(terminal.localSetup.status))
function localProductStatusKey(kind) {
  const product = terminal.localSetup.products?.[kind]
  if (!product) return 'localProductUnknown'
  if (kind === 'codex') return product.status === 'unsupported' && product.available === false && product.installed === false &&
    product.installable === false && product.consentStatus === 'consent_required' && product.dryRun === true
    ? 'localCodexUnsupported' : 'localProductUnavailable'
  if (Object.hasOwn(terminal.localSetup.installErrors || {}, kind)) return 'localProductFailed'
  if (product.status === 'installed' && product.available === true && product.installed === true) return 'localProductInstalled'
  if (product.status === 'conflict') return 'localProductConflict'
  if (product.available !== true || product.status === 'unavailable' || product.status === 'recovery_required') return 'localProductUnavailable'
  return 'localProductNotInstalled'
}
function selectLocalProduct(kind, checked) {
  if (terminal.localSetupBusy || !LOCAL_OBSERVATION_PRODUCT_IDS.includes(kind) || typeof checked !== 'boolean') return
  const selected = new Set(selectedLocalProducts.value)
  if (checked) selected.add(kind)
  else selected.delete(kind)
  selectedLocalProducts.value = LOCAL_OBSERVATION_PRODUCT_IDS.filter(product => selected.has(product))
}
function currentLocalProductSelection() {
  try { return normalizeLocalObservationProducts([...selectedLocalProducts.value]) } catch { return [] }
}
function enableSelectedLocalObservation() {
  const products = currentLocalProductSelection()
  if (!products.length || terminal.localSetupBusy || !localMonitorNeedsEnable.value) return false
  return terminal.setupLocalObservation(products)
}
function prepareSelectedLocalObservationRevoke() {
  const products = currentLocalProductSelection(), account = user.captureSession()
  localRevokeTicket.value = null
  if (!products.length || terminal.localSetupBusy || !localMonitorSelectionEnabled.value ||
      !accountCurrent(account) || terminal.localSetup.accountId !== String(account.owner)) return false
  localRevokeTicket.value = { products, account, authorizationEpoch: terminal.localSetup.authorizationEpoch }
  return true
}
function revokeSelectedLocalObservation() {
  const products = currentLocalProductSelection(), ticket = localRevokeTicket.value
  localRevokeTicket.value = null
  if (!ticket || !products.length || terminal.localSetupBusy || !localMonitorSelectionEnabled.value ||
      !accountCurrent(ticket.account) || ticket.authorizationEpoch !== terminal.localSetup.authorizationEpoch ||
      products.join(',') !== ticket.products.join(',')) return false
  return terminal.revokeLocalObservation([...ticket.products])
}
const localProductActionMessageKey = computed(() => {
  const action = terminal.localProductAction
  if (action?.status === 'cancelled') return 'localProductConsentCancelled'
  if (action?.action === 'revoke' && action.cleanupPending === true) return 'localProductCleanupPending'
  if (action?.status === 'unavailable') return 'localProductActionUnavailable'
  return null
})
const localMonitorMessageKey = computed(() => {
  const setup = terminal.localSetup
  if (setup.status === 'idle') return 'localMonitorChecking'
  if (setup.status === 'bridge_required') return 'localMonitorBridgeRequired' // bridgeRequired describes the boundary, not absence.
  if (setup.status === 'forbidden' || setup.status === 'bound_elsewhere') return setup.status === 'bound_elsewhere' ? 'localMonitorBoundElsewhere' : 'localMonitorForbidden'
  if (setup.status === 'unavailable') return 'localMonitorUnavailable'
  if (setup.status === 'revocation_pending') return 'localMonitorRevocationPending'
  if (setup.status === 'revoked') return 'localMonitorRevoked'
  if (localMonitorEnabled.value) return 'localMonitorActive'
  return 'localMonitorNeedsEnable'
})
const remoteEmptyKey = computed(() => props.query.trim() && remoteTargets.value.length ? 'noMatch' : 'remoteEmpty')
const localEmptyKey = computed(() => ({
  idle: 'discoveryLoading', loading: 'discoveryLoading', disabled: 'discoveryDisabled',
  auth: 'discoveryAuth', forbidden: 'discoveryForbidden', unavailable: 'discoveryUnavailable',
  bridge_required: 'localMonitorBridgeRequired', authorization_required: 'localMonitorNeedsEnable',
  setup_required: 'localMonitorSetupRequired', bound_elsewhere: 'localMonitorForbidden',
  ready: 'noLocalProcesses', degraded: 'discoveryDegraded', revoked: 'localMonitorRevoked'
}[terminal.localDiscovery.status] || 'discoveryUnavailable'))
const stopObserving = terminal.observe()
const hostsOpen = ref(false), hostId = ref(''), hostName = ref(''), confirmed = ref(false), hostBusy = ref(false), hostError = ref('')
const revokeOpen = ref(false), revokeTicket = ref(null)
let dialogSequence = 0
const availableHosts = computed(() => terminal.hosts.filter(host => !host.registered))
const processNames = { 'claude-code': 'Claude Code', 'pi-cli': 'Pi CLI', codex: 'Codex' }
function processName(agentKind) { return processNames[agentKind] || agentKind }
function sessionLifecycleKey(session) {
  return session.lifecycle === 'live' ? 'sessionObservedLive' : session.lifecycle === 'ended' ? 'sessionEnded' : 'sessionUnmatched'
}
function sessionTaskStateKey(session) {
  if (session.agentKind !== 'pi-cli') return 'taskUnknown'
  if (session.lifecycle === 'ended') return session.taskState === 'ended' ? 'taskEnded' : 'taskUnknown'
  if (session.lifecycle !== 'live') return 'taskUnknown'
  return { idle: 'taskIdle', running: 'taskRunning', aborted: 'taskAborted' }[session.taskState] || 'taskUnknown'
}
function accountCurrent(ticket) {
  const current = user.captureSession()
  return Boolean(current.token) && ticket.owner === current.owner && ticket.token === current.token &&
    ticket.revision === current.revision && ticket.storedToken === current.storedToken && ticket.storedUser === current.storedUser
}
function resetHostDialog() {
  ++dialogSequence
  const draft = resetHostRegistrationDraft({ hostsOpen: hostsOpen.value, revokeOpen: revokeOpen.value,
    revokeTicket: revokeTicket.value, hostId: hostId.value, hostName: hostName.value, location: 'remote',
    confirmed: confirmed.value, hostBusy: hostBusy.value, hostError: hostError.value })
  hostsOpen.value = draft.hostsOpen; revokeOpen.value = draft.revokeOpen; revokeTicket.value = draft.revokeTicket
  hostId.value = draft.hostId; hostName.value = draft.hostName; confirmed.value = draft.confirmed
  hostBusy.value = draft.hostBusy; hostError.value = draft.hostError
}
watch(() => [user.currentUser?.id, user.token, user.captureSession().revision], () => {
  localRevokeTicket.value = null; selectedLocalProducts.value = [...LEGACY_LOCAL_OBSERVATION_PRODUCT_IDS]
  resetHostDialog()
}, { flush: 'sync' })
onBeforeUnmount(() => { localRevokeTicket.value = null; stopObserving(); resetHostDialog() })
async function refreshRemote() { await terminal.refreshList() }
function refreshLocal() { return terminal.refreshLocalProcesses() }
async function showHosts() {
  const ticket = user.captureSession(), request = ++dialogSequence
  hostsOpen.value = true; hostError.value = ''
  try { await terminal.refreshHosts() }
  catch (e) { if (accountCurrent(ticket) && request === dialogSequence) hostError.value = e.message }
}
async function register() {
  const ticket = user.captureSession(), request = dialogSequence
  if (!ticket.token || hostBusy.value || !confirmed.value) return
  const body = { hostId: hostId.value, name: hostName.value, location: 'remote', confirmed: confirmed.value }
  const current = () => accountCurrent(ticket) && request === dialogSequence
  hostBusy.value = true; hostError.value = ''
  try { await terminal.registerHost(body); if (current()) confirmed.value = false }
  catch (e) { if (current()) hostError.value = e.message }
  finally { if (current()) hostBusy.value = false }
}
function prepareRevoke(host) {
  revokeTicket.value = { account: user.captureSession(), hostId: host.hostId, name: host.name }
  revokeOpen.value = true
}
async function revokeHost() {
  const ticket = revokeTicket.value, request = dialogSequence
  revokeOpen.value = false; revokeTicket.value = null
  if (!ticket || !accountCurrent(ticket.account)) return
  try { await terminal.revokeHost(ticket.hostId) }
  catch (e) { if (accountCurrent(ticket.account) && request === dialogSequence) hostError.value = e.message }
}
</script>

<style scoped>
.terminal-targets{color:var(--nx-text-primary);font-size:12px;display:grid;gap:12px}.terminal-list-heading{display:flex;align-items:center;gap:6px}.terminal-list-heading strong,.terminal-section-heading>strong{flex:1;font-size:11px}.terminal-section{display:grid;gap:7px;padding:8px;border:1px solid var(--nx-border);border-radius:8px;background:color-mix(in srgb,var(--nx-surface) 60%,transparent)}.terminal-section-heading,.terminal-actions{display:flex;align-items:center;gap:6px;min-width:0}.terminal-actions{flex-wrap:wrap;justify-content:flex-end}.terminal-actions button,.terminal-list-heading button{min-height:24px;padding:2px 7px;border-radius:5px}.terminal-product-selection{display:grid;grid-template-columns:repeat(auto-fit,minmax(140px,1fr));gap:6px}.terminal-product-choice{display:flex;align-items:center;min-width:0;min-height:44px;height:auto;margin-right:0;padding:7px;border:1px solid var(--nx-border);border-radius:6px;background:var(--nx-surface)}.terminal-product-choice :deep(.el-checkbox__label){min-width:0;padding-left:6px;white-space:normal}.terminal-product-copy{display:grid;gap:3px;min-width:0}.terminal-product-copy>span{font-size:12px;font-weight:600}.terminal-product-copy small{font-size:11px;line-height:1.4;color:var(--nx-text-muted);overflow-wrap:anywhere}.terminal-product-choice:focus-within{outline:2px solid var(--nx-text-primary);outline-offset:2px}.terminal-online-count{font-size:10px;color:var(--nx-text-muted);white-space:nowrap}.terminal-process-list,.terminal-target-list{list-style:none;padding:0;margin:0;display:grid;gap:5px}.terminal-process{display:grid;grid-template-columns:minmax(0,1fr) auto;align-items:center;gap:3px 8px;padding:8px;border:1px solid var(--nx-border);border-radius:6px;background:var(--nx-surface);min-width:0}.terminal-process>strong,.terminal-target strong,.terminal-target span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.terminal-process-state{display:inline-flex;align-items:center;gap:5px;font-size:10px;color:var(--nx-text-muted)}.terminal-process-state.is-online{color:var(--nx-text-primary)}.terminal-state-dot{width:6px;height:6px;border-radius:50%;background:var(--nx-text-muted)}.terminal-process-state.is-online .terminal-state-dot{background:var(--nx-text-primary)}.terminal-process small{grid-column:1/-1;font-size:10px;color:var(--nx-text-muted)}.terminal-target{display:grid;width:100%;text-align:left;gap:3px;padding:8px;border:1px solid var(--nx-border);border-radius:6px;background:var(--nx-surface);min-width:0}.terminal-target.selected,.terminal-target:hover{background:var(--nx-surface-hover);border-color:var(--nx-border-strong)}.terminal-target span,.terminal-target time,.terminal-hint,.terminal-empty-state{font-size:10px;line-height:1.6;color:var(--nx-text-muted)}.terminal-hint{margin:0;overflow-wrap:anywhere}.terminal-hint--error{color:var(--nx-text-secondary)}.terminal-empty-state{display:grid;gap:4px;padding:12px 10px;border:1px dashed var(--nx-border);border-radius:8px;background:color-mix(in srgb,var(--nx-surface) 60%,transparent)}.terminal-empty-state strong{font-size:11px;color:var(--nx-text-primary);font-weight:600}.terminal-empty-state p,.terminal-empty-state small{margin:0;overflow-wrap:anywhere}.terminal-empty-mark{width:20px;height:20px;display:grid;place-items:center;border:1px solid var(--nx-border);border-radius:5px;color:var(--nx-text-muted);font-size:15px}.terminal-pair-button{white-space:nowrap}.terminal-hosts{display:grid;gap:10px}.terminal-hosts>p,.terminal-hosts form>label,.terminal-host{font-size:12px}.terminal-host{display:flex;justify-content:space-between;align-items:center;gap:8px}.terminal-hosts form{display:grid;gap:8px}.terminal-hosts form>label{display:grid;gap:4px}.terminal-hosts input,.terminal-hosts select{min-width:0;padding:7px;border:1px solid var(--nx-border);border-radius:5px;background:var(--nx-surface);color:var(--nx-text-primary)}.terminal-checkbox{display:flex!important;align-items:center}.terminal-checkbox input{min-width:auto}.terminal-hosts small{color:var(--nx-text-muted)}.terminal-targets button:focus-visible{outline:2px solid var(--nx-text-primary);outline-offset:2px}
.terminal-session-groups{display:grid;gap:6px}.terminal-session-card{border:1px solid var(--nx-border);border-radius:8px;background:var(--nx-surface);color:var(--nx-text-primary)}.terminal-session-card :deep(.el-card__body){padding:9px}.terminal-session-card-heading,.terminal-local-session-heading{display:flex;align-items:center;justify-content:space-between;gap:8px;min-width:0}.terminal-session-card-heading>strong{font-size:12px}.terminal-session-card-heading>span,.terminal-local-session small,.terminal-session-state{font-size:10px;color:var(--nx-text-muted)}.terminal-local-session-list{list-style:none;padding:0;margin:8px 0 0;display:grid}.terminal-local-session{position:relative;display:grid;gap:3px;padding:8px 0 8px 15px;border-top:1px solid var(--nx-border)}.terminal-local-session:before{content:"";position:absolute;left:4px;top:0;bottom:0;border-left:1px solid var(--nx-border)}.terminal-local-session:after{content:"";position:absolute;left:4px;top:17px;width:7px;border-top:1px solid var(--nx-border)}.terminal-local-session:last-child:before{bottom:calc(100% - 17px)}.terminal-session-state.is-online{color:var(--nx-text-primary)}.terminal-local-session-heading>strong{font-size:11px}.terminal-session-id{min-width:0;overflow-wrap:anywhere;color:var(--nx-text-muted);font-size:10px}</style>
