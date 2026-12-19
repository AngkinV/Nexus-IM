<template>
  <section class="terminal-targets" :aria-label="t('title')">
    <div class="terminal-list-heading"><strong>{{ t('title') }}</strong><button type="button" @click="refresh" :title="t('refresh')" :aria-label="t('refresh')">↻</button><button type="button" @click="showHosts" :title="t('register')" :aria-label="t('register')">＋</button></div>
    <p v-if="terminal.error" role="status" class="terminal-hint">{{ terminal.error }}</p>
    <ul v-if="filtered.length">
      <li v-for="target in filtered" :key="target.targetId + ':' + target.instanceId">
        <button type="button" class="terminal-target" :class="{ selected: terminal.selected?.targetId === target.targetId }" :aria-pressed="terminal.selected?.targetId === target.targetId" @click="terminal.select(target)">
          <strong>{{ target.name }}</strong><span>{{ target.kind }} · {{ t(target.location) }} · {{ target.hostName }}</span>
          <span>{{ t(target.connectionState) }} · {{ t(target.taskState) }}</span><time v-if="target.lastSeenAt" :datetime="target.lastSeenAt">{{ settings.format(target.lastSeenAt, 'MM-DD HH:mm:ss') }}</time>
        </button>
      </li>
    </ul>
    <p v-else class="terminal-hint">{{ t('empty') }}</p>
    <el-dialog v-model="hostsOpen" append-to-body destroy-on-close width="min(480px, 94vw)" :title="t('hosts')" class="wb-overlay" @keydown.esc.stop="hostsOpen = false">
      <div class="terminal-hosts">
        <p>{{ t('hostSetup') }}</p>
        <div v-for="host in terminal.hosts" :key="host.hostId" class="terminal-host">
          <span>{{ host.name }} · {{ t(host.connectionState) }}</span>
          <button v-if="host.registered && host.connectionState !== 'revoked'" type="button" @click="prepareRevoke(host)">{{ t('revokeHost') }}</button>
        </div>
        <form @submit.prevent="register">
          <label>{{ t('hostId') }}<select v-model="hostId" required><option value="" disabled>—</option><option v-for="host in availableHosts" :key="host.hostId" :value="host.hostId">{{ host.hostId }}</option></select></label>
          <label>{{ t('name') }}<input v-model="hostName" maxlength="100" required /></label>
          <label><select v-model="location"><option value="local">{{ t('local') }}</option><option value="remote">{{ t('remote') }}</option></select></label>
          <label class="terminal-checkbox"><input v-model="confirmed" type="checkbox" required />{{ t('registered') }}</label>
          <button type="submit" :disabled="hostBusy || !confirmed">{{ t('register') }}</button>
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
const props = defineProps({ query: { type: String, default: '' } })
const terminal = useExternalTerminalStore(), settings = useSettingsStore(), user = useUserStore()
const { t } = useI18n({ useScope: 'local', messages: terminalMessages })
const filtered = computed(() => terminal.targets.filter(target => [target.name, target.hostName, target.kind].join(' ').toLowerCase().includes(props.query.trim().toLowerCase())))
const stopObserving = terminal.observe()
const hostsOpen = ref(false), hostId = ref(''), hostName = ref(''), location = ref('remote'), confirmed = ref(false), hostBusy = ref(false), hostError = ref('')
const revokeOpen = ref(false), revokeTicket = ref(null)
let dialogSequence = 0
const availableHosts = computed(() => terminal.hosts.filter(h => !h.registered))
function accountCurrent(ticket) {
  const current = user.captureSession()
  return Boolean(current.token) && ticket.owner === current.owner && ticket.token === current.token &&
    ticket.revision === current.revision && ticket.storedToken === current.storedToken && ticket.storedUser === current.storedUser
}
function resetHostDialog() {
  ++dialogSequence
  const draft = resetHostRegistrationDraft({ hostsOpen: hostsOpen.value, revokeOpen: revokeOpen.value,
    revokeTicket: revokeTicket.value, hostId: hostId.value, hostName: hostName.value, location: location.value,
    confirmed: confirmed.value, hostBusy: hostBusy.value, hostError: hostError.value })
  hostsOpen.value = draft.hostsOpen; revokeOpen.value = draft.revokeOpen; revokeTicket.value = draft.revokeTicket
  hostId.value = draft.hostId; hostName.value = draft.hostName; location.value = draft.location; confirmed.value = draft.confirmed
  hostBusy.value = draft.hostBusy; hostError.value = draft.hostError
}
watch(() => [user.currentUser?.id, user.token, user.captureSession().revision], resetHostDialog, { flush: 'sync' })
onBeforeUnmount(() => { stopObserving(); resetHostDialog() })
async function refresh() { await terminal.refreshList() }
async function showHosts() {
  const ticket = user.captureSession(), request = ++dialogSequence
  hostsOpen.value = true; hostError.value = ''
  try { await terminal.refreshHosts() }
  catch (e) { if (accountCurrent(ticket) && request === dialogSequence) hostError.value = e.message }
}
async function register() {
  const ticket = user.captureSession(), request = dialogSequence
  if (!ticket.token || hostBusy.value || !confirmed.value) return
  const body = { hostId: hostId.value, name: hostName.value, location: location.value, confirmed: confirmed.value }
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
.terminal-targets{color:var(--nx-text-primary);font-size:12px}.terminal-list-heading{display:flex;align-items:center;gap:6px}.terminal-list-heading strong{flex:1;font-size:11px}.terminal-list-heading button{width:24px;height:24px;border-radius:4px}.terminal-targets ul{list-style:none;padding:0;margin:8px 0 0;display:grid;gap:4px}.terminal-target{display:grid;width:100%;text-align:left;gap:3px;padding:8px;border:1px solid var(--nx-border);border-radius:6px;background:var(--nx-surface);min-width:0}.terminal-target.selected,.terminal-target:hover{background:var(--nx-surface-hover);border-color:var(--nx-border-strong)}.terminal-target strong,.terminal-target span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.terminal-target span,.terminal-target time,.terminal-hint{font-size:10px;line-height:1.6;color:var(--nx-text-muted)}.terminal-hint{padding:6px 0;overflow-wrap:anywhere}.terminal-hosts,.terminal-hosts form{display:grid;gap:12px;color:var(--nx-text-primary);font-size:12px}.terminal-hosts p{overflow-wrap:anywhere}.terminal-hosts label{display:grid;gap:5px}.terminal-hosts input:not([type=checkbox]),.terminal-hosts select{border:1px solid var(--nx-border);background:var(--nx-surface);color:var(--nx-text-primary);padding:8px;border-radius:6px}.terminal-hosts button{padding:6px 8px;border:1px solid var(--nx-border);border-radius:6px}.terminal-host{display:flex;align-items:center;gap:8px;justify-content:space-between}.terminal-hosts label.terminal-checkbox{display:flex;gap:8px}.terminal-hosts small{color:var(--nx-text-muted)}button:focus-visible{outline:2px solid var(--nx-text-primary);outline-offset:2px}
</style>
