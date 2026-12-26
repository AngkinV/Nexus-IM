<template>
  <!--
    Model channel switcher for the session header.
    One row per saved chat channel, grouped by where it comes from (official vendor,
    aggregator, local server, custom endpoint), with a search box so the list stays
    usable with dozens of channels. A channel that cannot answer yet (no model chosen,
    no key) is shown with the reason instead of being hidden.
  -->
  <span class="model-switcher" :class="{ 'wb-model-switcher': workbench, 'is-dock': workbench && variant === 'dock', 'is-header': workbench && variant !== 'dock' }">
    <el-popover
      v-model:visible="open"
      trigger="click"
      :placement="placement"
      :width="340"
      :show-arrow="false"
      :offset="6"
      :disabled="disabled"
      :teleported="true"
      :popper-class="workbench ? 'mcs-popper wb-overlay wb-model-popper' : 'mcs-popper'"
      @show="onShow"
    >
      <template #reference>
        <button
          type="button" class="mcs-trigger" :class="{ 'is-open': open }" :disabled="disabled" :title="[configuration ? $t('agent.providers.configuration.' + configuration.state) : '', configuration?.stale ? $t('agent.providers.configuration.stale') : configuration?.state === 'configured' ? $t('agent.providers.configuration.hint') : '', label, workbench ? effortLabel : ''].filter(Boolean).join(' · ')" :data-configuration-state="configuration?.state" :aria-busy="configuration?.state === 'loading' || undefined"
          :aria-label="[$t('agent.providers.switcher.title'), configuration ? $t('agent.providers.configuration.' + configuration.state) : '', label].filter(Boolean).join(' · ')" :aria-expanded="open"
        >
          <svg v-if="workbench" class="mcs-star" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M12 2.5v5.2m0 8.6v5.2M4.3 6.2l4.4 2.8m6.6 6 4.4 2.8m-15.4 0 4.4-2.8m6.6-6 4.4-2.8M2.5 12h5.2m8.6 0h5.2" stroke="currentColor" stroke-linecap="round" stroke-width="2" /></svg>
          <span v-else class="material-symbols-outlined" aria-hidden="true">memory</span>
          <span class="mcs-trigger-text"><template v-if="configuration">{{ $t('agent.providers.configuration.' + configuration.state) }} · </template>{{ label }}</span>
          <span v-if="!configuration && workbench && variant !== 'dock' && (effortShort || effortLabel)" class="mcs-sep" aria-hidden="true">|</span>
          <span v-if="!configuration && workbench && (effortShort || effortLabel)" class="mcs-effort" :aria-label="effortLabel">{{ effortShort || effortLabel }}</span>
          <svg v-if="workbench" class="mcs-caret" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="m19.5 8.25-7.5 7.5-7.5-7.5" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <span v-else class="material-symbols-outlined" aria-hidden="true">arrow_drop_down</span>
        </button>
      </template>

      <div ref="popupContent" class="mcs" @keydown.down.prevent="move(1)" @keydown.up.prevent="move(-1)" @keydown.enter.prevent="pick(cursorId)" @keydown.esc.stop.prevent="open = false">
        <div class="mcs-head"><el-input
          ref="search" v-model="query" size="small" clearable
          :placeholder="$t('agent.providers.switcher.search')" :aria-label="$t('agent.providers.switcher.search')"
        >
          <template #prefix><span class="material-symbols-outlined mcs-search-icon" aria-hidden="true">search</span></template>
        </el-input><el-button text circle :aria-label="$t('common.close')" @click="open = false"><span class="material-symbols-outlined" aria-hidden="true">close</span></el-button></div>

        <p v-if="configuration?.state === 'failed'" class="mcs-effort-note" role="status">{{ $t('agent.providers.configuration.failed') }}<template v-if="configuration.stale"> · {{ $t('agent.providers.configuration.stale') }}</template></p>
        <p v-if="workbench && effortLabel" class="mcs-effort-note">{{ effortLabel }}</p>
        <el-scrollbar max-height="320px" class="mcs-scroll">
          <div role="listbox" :aria-label="$t('agent.providers.switcher.title')">
            <template v-for="group in groups" :key="group.key">
              <div class="mcs-group" aria-hidden="true">
                <span>{{ $t(`agent.providers.group.${group.key}`) }}</span><span>{{ group.items.length }}</span>
              </div>
              <button
                v-for="c in group.items" :key="c.id" type="button" class="mcs-row" role="option"
                :class="{ 'is-active': same(c.id, activeId), 'is-cursor': same(c.id, cursorId) }"
                :aria-selected="same(c.id, activeId)" :aria-disabled="!!c.issue" :disabled="!!c.issue"
                :data-channel="c.id" @click="pick(c.id)" @mousemove="cursorId = c.id"
              >
                <span class="mcs-mark material-symbols-outlined" aria-hidden="true">{{ same(c.id, activeId) ? 'check' : '' }}</span>
                <span class="mcs-main">
                  <span class="mcs-name">
                    <span class="mcs-name-text">{{ c.displayName || c.provider }}</span>
                    <span v-if="c.isDefault" class="mcs-tag">{{ $t('agent.providers.default') }}</span>
                  </span>
                  <span class="mcs-sub" :class="{ 'is-issue': c.issue }">
                    {{ c.issue ? $t(`agent.providers.switcher.issue.${c.issue}`) : c.defaultModel }}
                  </span>
                </span>
                <span class="mcs-vendor">{{ c.vendorLabel }}</span>
              </button>
            </template>
            <p v-if="configuration?.state === 'loading'" class="mcs-empty" role="status">{{ $t('agent.providers.configuration.loading') }}</p>
            <p v-else-if="configuration?.state === 'failed'" class="mcs-empty" role="status">{{ $t('agent.providers.configuration.failed') }}</p>
            <p v-else-if="!channels.length" class="mcs-empty">{{ $t('agent.providers.switcher.none') }}</p>
            <p v-else-if="!groups.length" class="mcs-empty">{{ $t('agent.providers.switcher.noMatch') }}</p>
          </div>
        </el-scrollbar>

        <div class="mcs-foot">
          <span v-if="!configuration || !['loading', 'failed'].includes(configuration.state) || configuration.stale" class="mcs-count">{{ $t('agent.providers.switcher.count', { n: channels.length }) }}</span>
          <button type="button" class="mcs-manage" @click="manage">
            <span class="material-symbols-outlined" aria-hidden="true">tune</span>{{ $t('agent.providers.manage') }}
          </button>
        </div>
      </div>
    </el-popover>
  </span>
</template>

<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { groupChannels } from '@/stores/agentProviders'

const props = defineProps({
  channels: { type: Array, default: () => [] },
  activeId: { type: [Number, String], default: null },
  label: { type: String, default: '' },
  configuration: { type: Object, default: null },
  placement: { type: String, default: 'bottom-end' },
  effortLabel: { type: String, default: '' },
  effortShort: { type: String, default: '' },
  variant: { type: String, default: 'header' },
  workbench: Boolean,
  disabled: Boolean
})
const emit = defineEmits(['select', 'manage'])

const open = ref(false), query = ref(''), cursorId = ref(null), search = ref(null), popupContent = ref(null)
const same = (a, b) => a != null && b != null && String(a) === String(b)

const groups = computed(() => groupChannels(props.channels, query.value))
const usable = computed(() => groups.value.flatMap(g => g.items).filter(c => !c.issue))

function settleCursor() {
  const list = usable.value
  if (list.some(c => same(c.id, cursorId.value))) return
  cursorId.value = (list.find(c => same(c.id, props.activeId)) || list[0])?.id ?? null
}
watch(groups, settleCursor)

function onShow() {
  query.value = ''
  cursorId.value = null
  settleCursor()
  nextTick(() => search.value?.focus?.())
}

function move(step) {
  const list = usable.value
  if (!list.length) return
  const at = list.findIndex(c => same(c.id, cursorId.value))
  cursorId.value = list[(at + step + list.length) % list.length].id
  // Top and bottom pickers share the provider, not each other's popup DOM.
  nextTick(() => popupContent.value?.querySelector(`[data-channel="${cursorId.value}"]`)?.scrollIntoView?.({ block: 'nearest' }))
}

function pick(id) {
  const channel = usable.value.find(c => same(c.id, id))
  if (!channel) return
  open.value = false
  if (!same(channel.id, props.activeId)) emit('select', channel.id)
}

function manage() {
  open.value = false
  emit('manage')
}

function close() { open.value = false }
defineExpose({ close })
watch(() => props.disabled, off => { if (off) close() })
watch(() => props.workbench, (now, was) => { if (was && !now) close() })
</script>

<style scoped>
.model-switcher { display: inline-flex; min-width: 0; }
.mcs-trigger {
  display: flex; align-items: center; gap: 6px; min-width: 0;
  font: 11px/1.4 'JetBrains Mono', ui-monospace, monospace; color: var(--nx-text-primary);
  background: var(--nx-surface); border: 1px solid var(--nx-border); border-radius: 5px; padding: 3px 6px; cursor: pointer;
}
.mcs-trigger:hover:not(:disabled), .mcs-trigger.is-open { border-color: var(--nx-border-hover); background: var(--nx-surface-hover); color: var(--nx-text-strong); }
.mcs-trigger:focus-visible { outline: 1px solid var(--nx-primary); outline-offset: 1px; }
.mcs-trigger:disabled { opacity: .5; cursor: not-allowed; }
.mcs-trigger .material-symbols-outlined { font-size: 16px; }
.mcs-trigger-text { max-width: 150px; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
@media (max-width: 1120px) { .mcs-trigger-text { max-width: 105px; } }
@media (max-width: 850px) { .mcs-trigger-text { max-width: 80px; } }
@media (max-width: 650px) { .mcs-trigger-text { display: none; } }
@media (pointer: coarse) { .mcs-trigger { min-height: 44px; } }
@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) { .mcs-trigger { min-height: 44px; } }
</style>

<!-- The list is teleported to <body>, outside this component's scope. -->
<style>
.el-popper.mcs-popper {
  width: min(340px, calc(100vw - 16px)) !important;
  padding: 8px; border-radius: 8px; /* surface and border come from the Prism popper theme */
}
.mcs { display: grid; gap: 8px; color: var(--nx-text-primary); font-family: 'Geist Sans', system-ui, sans-serif; }
.mcs-head { display: flex; align-items: center; gap: 4px; }
.mcs-head .el-input { flex: 1; min-width: 0; }
.mcs-head .el-button { flex: none; margin: 0; }
.mcs-search-icon { font-size: 16px; color: var(--nx-text-muted); }
.mcs-scroll { margin: 0 -4px; }
.mcs-group {
  display: flex; justify-content: space-between; padding: 6px 8px 4px;
  font: 10px/1.4 'JetBrains Mono', ui-monospace, monospace; letter-spacing: .06em; text-transform: uppercase; color: var(--nx-text-muted);
}
.mcs-row {
  display: grid; grid-template-columns: 16px minmax(0, 1fr) auto; align-items: center; gap: 8px;
  width: 100%; padding: 7px 8px; border: 0; border-radius: 6px; background: transparent; color: inherit; text-align: left; cursor: pointer;
}
.mcs-row.is-cursor:not(:disabled) { background: var(--nx-surface-hover); }
.mcs-row.is-active { background: var(--nx-tint-2); }
.mcs-row:focus-visible { outline: 1px solid var(--nx-primary); outline-offset: -1px; }
.mcs-row:disabled { cursor: not-allowed; opacity: .55; }
.mcs-mark { font-size: 15px; color: var(--nx-text-strong); }
.mcs-main { display: grid; gap: 1px; min-width: 0; }
.mcs-name { display: flex; align-items: center; gap: 6px; min-width: 0; font-size: 13px; font-weight: 500; }
.mcs-name-text, .mcs-sub { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.mcs-tag { flex: none; padding: 0 5px; border: 1px solid var(--nx-border); border-radius: 4px; font-size: 10px; font-weight: 400; color: var(--nx-text-secondary); }
.mcs-sub { font: 11px/1.5 'JetBrains Mono', ui-monospace, monospace; color: var(--nx-text-muted); }
.mcs-sub.is-issue { font-family: inherit; color: var(--nx-text-secondary); }
.mcs-vendor { max-width: 96px; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; font-size: 11px; color: var(--nx-text-muted); }
.mcs-empty { margin: 0; padding: 18px 8px; text-align: center; font-size: 12px; color: var(--nx-text-muted); }
.mcs-foot { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding-top: 8px; border-top: 1px solid var(--nx-border); }
.mcs-count { font: 11px/1.4 'JetBrains Mono', ui-monospace, monospace; color: var(--nx-text-muted); }
.mcs-manage {
  display: inline-flex; align-items: center; gap: 4px; padding: 4px 8px; border: 1px solid var(--nx-border); border-radius: 5px;
  background: transparent; color: var(--nx-text-primary); font-size: 12px; cursor: pointer;
}
.mcs-manage:hover { background: var(--nx-surface-hover); border-color: var(--nx-border-hover); color: var(--nx-text-strong); }
.mcs-manage:focus-visible { outline: 1px solid var(--nx-primary); outline-offset: 1px; }
.mcs-manage .material-symbols-outlined { font-size: 15px; }
@media (pointer: coarse) { .mcs-row { min-height: 44px; } .mcs-manage { min-height: 36px; } }
@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
  .mcs-row, .mcs-manage, .mcs-head .el-button { min-height: 44px; }
  .mcs-head .el-button { min-width: 44px; }
  .mcs-scroll .el-scrollbar__wrap { max-height: min(320px, calc(var(--app-height) - 160px - env(safe-area-inset-top, 0px) - env(safe-area-inset-bottom, 0px))) !important; }
}
</style>
