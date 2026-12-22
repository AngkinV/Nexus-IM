<template>
  <section class="external-terminal workbench-theme" :aria-label="t('title')">
    <header class="terminal-header">
      <button type="button" @click="terminal.select(null)" :title="t('back')" :aria-label="t('back')">‹</button>
      <div><strong>{{ detail?.name || t('title') }}</strong><span v-if="detail">{{ detail.kind }} · {{ t(detail.location) }} · {{ detail.hostName }}</span></div>
      <span v-if="detail" class="terminal-status">{{ t(detail.connectionState) }} · {{ t(detail.taskState) }}</span>
      <button type="button" @click="terminal.refreshDetail" :aria-label="t('refresh')">↻</button>
    </header>
    <div v-if="detail" class="terminal-meta">
      <code>{{ detail.externalSessionId }}</code><span>{{ t('cursor') }} {{ state?.liveCursor || 0 }}</span>
      <time v-if="detail.lastSeenAt" :datetime="detail.lastSeenAt">{{ t('lastSeen') }} {{ settings.format(detail.lastSeenAt, 'YYYY-MM-DD HH:mm:ss') }}</time>
    </div>
    <p v-if="state?.error" class="terminal-notice" role="alert">{{ state.error }}</p>
    <p v-if="detail?.kind === 'claude'" class="terminal-notice">{{ t('unsupportedNote') }} <a href="https://code.claude.com/docs/en/remote-control" target="_blank" rel="noopener noreferrer">{{ t('official') }}</a></p>
    <p v-if="detail?.unsupportedReason" class="terminal-notice" role="status">{{ t(detail.unsupportedReason) }}</p>
    <p v-if="state?.receipts.some(receipt => receipt.status === 'unknown')" class="terminal-notice" role="alert">{{ t('controlUnknown') }}</p>
    <p v-if="state?.gap" class="terminal-notice" role="status">{{ t('gap') }}</p>
    <div ref="feed" class="terminal-feed" @scroll.passive="rememberScroll">
      <h3>{{ t('history') }}</h3>
      <p v-if="!state?.events.length" class="terminal-empty">{{ t('noEvents') }}</p>
      <article v-for="event in state?.events || []" :key="event.cursor" class="terminal-event">
        <div><code>{{ event.cursor }} · {{ event.type }}</code><small v-if="event.turnId">{{ event.turnId }}</small><time v-if="event.occurredAt" :datetime="event.occurredAt">{{ settings.format(event.occurredAt, 'HH:mm:ss') }}</time></div>
        <pre v-if="event.text">{{ event.text }}</pre>
      </article>
      <button v-if="state?.historyHasMore" type="button" :disabled="state.historyLoading" @click="terminal.loadMoreHistory">{{ t(state.historyLoading ? 'loading' : 'more') }}</button>
    </div>
    <button v-if="state?.unread || state?.historyHasMore" class="terminal-new-output" type="button" @click="followOutput">{{ state.unread }} {{ t('newOutput') }} ↓</button>
    <details class="terminal-receipts"><summary>{{ t('receipts') }} ({{ state?.receipts.length || 0 }})</summary>
      <p v-if="!state?.receipts.length">{{ t('noReceipts') }}</p>
      <p v-for="receipt in state?.receipts || []" :key="receipt.requestId"><strong>{{ actionLabel(receipt.action) }} · {{ t(receipt.status) }}</strong><code>{{ receipt.requestId }} · {{ receipt.code }}</code></p>
      <p v-if="state?.pending?.state === 'unknown'" role="status">{{ t('controlUnknown') }} <code>{{ state.pending.requestId }}</code></p>
    </details>
    <div class="terminal-controls">
      <textarea v-if="state" v-model="state.draft" rows="3" maxlength="8000" :placeholder="t('draft')" :aria-label="t('draft')"></textarea>
      <div class="terminal-buttons">
        <button type="button" :disabled="!allowed('send') || !state?.draft.trim() || terminal.busy" :title="allowed('send') ? t('sendNote') : t('denied')" @click="prepare('send')">{{ t('send') }}</button>
        <button type="button" :disabled="!allowed('stop') || terminal.busy" :title="t('stopNote')" @click="prepare('stop')">{{ t('stop') }}</button>
        <button type="button" :disabled="!allowed('reconnect') || terminal.busy" :title="t('reconnectNote')" @click="prepare('reconnect')">{{ t('connect') }}</button>
        <button type="button" :disabled="terminal.busy || !detail" @click="terminal.revokeSelectedGrant().catch(reportError)">{{ t('revoke') }}</button>
      </div>
      <small>{{ t('resumeReason') }} {{ t('retention') }}</small>
    </div>
    <el-dialog v-model="confirmationOpen" append-to-body destroy-on-close :close-on-press-escape="true" width="min(540px, 94vw)" :title="t('confirmation')" class="wb-overlay" @closed="ticket = null">
      <div v-if="ticket" class="terminal-confirm">
        <p>{{ t('target') }}: <strong>{{ ticket.name }}</strong> · {{ ticket.hostName }} ({{ ticket.hostId }})</p>
        <code>{{ ticket.externalSessionId }} · {{ ticket.instanceId }}</code>
        <p>{{ t('action') }}: {{ actionLabel(ticket.action) }}</p>
        <p>{{ t(ticket.action === 'stop' ? 'stopNote' : ticket.action === 'send' ? 'sendNote' : 'reconnectNote') }}</p>
        <pre v-if="ticket.input">{{ ticket.input }}</pre>
        <div><button type="button" @click="confirmationOpen = false">{{ t('cancel') }}</button><button type="button" :disabled="!terminal.confirmationCurrent(ticket) || terminal.busy" @click="issue">{{ t('confirm') }}</button></div>
      </div>
    </el-dialog>
  </section>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useExternalTerminalStore } from '@/stores/externalTerminal'
import { useSettingsStore } from '@/stores/settings'
import { useUserStore } from '@/stores/user'
import { mayIssueControl, canFollowTerminal } from './externalTerminalModel.mjs'
import { terminalMessages } from './terminalMessages.mjs'
const terminal = useExternalTerminalStore(), settings = useSettingsStore(), user = useUserStore()
const { t } = useI18n({ useScope: 'local', messages: terminalMessages })
const state = computed(() => terminal.pane), detail = computed(() => state.value?.detail)
const feed = ref(null), confirmationOpen = ref(false), ticket = ref(null)
const stopObserving = terminal.observe()
let restoring = false
function allowed(action) {
  return mayIssueControl(detail.value, action) && !terminal.hasUnresolvedCommand(state.value)
}
function reportError(error) { if (state.value) state.value.error = error.message }
function actionLabel(action) { return t(action === 'reconnect' ? 'connect' : action) }
function prepare(action) { if (!allowed(action)) return; ticket.value = terminal.confirmation(action); confirmationOpen.value = Boolean(ticket.value) }
async function issue() { const captured = ticket.value; confirmationOpen.value = false; if (captured) await terminal.issue(captured) }
function rememberScroll() {
  if (restoring || !feed.value || !state.value) return
  state.value.scrollTop = feed.value.scrollTop
  state.value.follow = !state.value.historyHasMore && !state.value.liveHasMore &&
    feed.value.scrollHeight - feed.value.scrollTop - feed.value.clientHeight < 60
  if (canFollowTerminal(state.value)) state.value.unread = 0
}
async function scrollToLive() {
  const captured = state.value
  await nextTick()
  if (captured === state.value && feed.value && canFollowTerminal(captured)) feed.value.scrollTop = feed.value.scrollHeight
}
async function followOutput() { terminal.followLive(); await scrollToLive() }
watch(() => terminal.selectedKey, async () => {
  confirmationOpen.value = false; ticket.value = null; restoring = true
  await nextTick()
  if (feed.value && state.value) feed.value.scrollTop = canFollowTerminal(state.value) ? feed.value.scrollHeight : state.value.scrollTop
  restoring = false
}, { immediate: true, flush: 'post' })
watch(() => state.value?.liveCursor, async () => { if (canFollowTerminal(state.value)) await scrollToLive() })
watch(() => [user.currentUser?.id, user.token, user.captureSession().revision], () => { confirmationOpen.value = false; ticket.value = null }, { flush: 'sync' })
onMounted(() => { terminal.refreshDetail().catch(reportError) })
onBeforeUnmount(() => { stopObserving(); confirmationOpen.value = false })
</script>

<style scoped>
.external-terminal{height:100%;min-height:0;min-width:0;display:flex;flex-direction:column;overflow:hidden;color:var(--nx-text-primary);background:var(--nx-bg);font-size:12px}.terminal-header{height:44px;flex:none;display:flex;align-items:center;gap:10px;padding:0 12px;border-bottom:1px solid var(--nx-border);background:var(--nx-bg-rail)}.terminal-header>div{display:grid;flex:1;min-width:0;gap:2px}.terminal-header strong,.terminal-header span{white-space:nowrap;overflow:hidden;text-overflow:ellipsis}.terminal-header>div>span{font-size:10px;color:var(--nx-text-muted)}.terminal-header button{width:28px;height:28px;border-radius:5px}.terminal-status{font-size:10px;color:var(--nx-text-secondary)}.terminal-meta{display:flex;flex-wrap:wrap;gap:12px;padding:8px 14px;color:var(--nx-text-muted);font-size:10px;border-bottom:1px solid var(--nx-border)}.terminal-meta code{overflow-wrap:anywhere}.terminal-notice{padding:8px 14px;margin:0;border-bottom:1px solid var(--nx-border);color:var(--nx-text-secondary);font-size:11px;line-height:1.6;overflow-wrap:anywhere}.terminal-notice a{text-decoration:underline}.terminal-feed{flex:1;min-height:0;overflow:auto;padding:14px;overscroll-behavior:contain;overflow-anchor:none}.terminal-feed h3{font-size:11px;color:var(--nx-text-muted);margin:0 0 16px}.terminal-event{padding:8px 0;border-bottom:1px solid var(--nx-border-subtle)}.terminal-event>div{display:flex;gap:8px;align-items:center;flex-wrap:wrap;color:var(--nx-text-muted);font-size:10px}.terminal-event pre,.terminal-confirm pre{font:12px/1.7 ui-monospace,monospace;white-space:pre-wrap;overflow-wrap:anywhere;margin:5px 0 0}.terminal-event small{max-width:240px;overflow:hidden;text-overflow:ellipsis}.terminal-new-output{align-self:center;padding:5px 12px;border:1px solid var(--nx-border);border-radius:16px;background:var(--nx-surface-hover)}.terminal-receipts{max-height:150px;overflow:auto;flex:none;padding:8px 14px;border-top:1px solid var(--nx-border);font-size:11px}.terminal-receipts p{display:grid;gap:3px}.terminal-receipts code{font-size:10px;overflow-wrap:anywhere;color:var(--nx-text-muted)}.terminal-controls{padding:10px 14px;flex:none;border-top:1px solid var(--nx-border);display:grid;gap:8px}.terminal-controls textarea{width:100%;box-sizing:border-box;max-height:180px;resize:vertical;min-height:70px;color:var(--nx-text-primary);background:var(--nx-surface);border:1px solid var(--nx-border);border-radius:8px;padding:10px;font:12px/1.6 inherit}.terminal-controls small{font-size:10px;color:var(--nx-text-muted);line-height:1.6}.terminal-buttons{display:flex;flex-wrap:wrap;gap:6px}.terminal-buttons button,.terminal-confirm button{padding:6px 10px;border:1px solid var(--nx-border);border-radius:6px}.terminal-empty{color:var(--nx-text-muted)}.external-terminal button:hover{background:var(--nx-surface-hover)}.external-terminal button:disabled{opacity:.4;cursor:not-allowed}.external-terminal button:focus-visible{outline:2px solid var(--nx-text-primary);outline-offset:2px}.terminal-confirm{display:grid;gap:10px;font-size:12px;overflow-wrap:anywhere;color:var(--nx-text-primary)}.terminal-confirm>div{display:flex;gap:8px;justify-content:flex-end}.terminal-confirm code{color:var(--nx-text-muted);font-size:10px}.terminal-confirm pre{max-height:240px;overflow:auto;padding:8px;border:1px solid var(--nx-border);border-radius:6px}@media(max-width:650px){.terminal-header{padding:0 8px}.terminal-status{max-width:120px}.terminal-controls,.terminal-feed{padding:10px}.terminal-buttons button{min-height:36px}}
</style>
