<template>
  <!-- Prism role dossier: who the companion is, how far the bond has come, and
       what the role remembers. Lives beside the role conversation, replacing
       the floating panel's memory + growth tabs. -->
  <aside class="dossier">
    <div class="dossier-head">
      <div class="dossier-avatar">
        <img v-if="activeRole?.avatarUrl" :src="activeRole.avatarUrl" alt="" />
        <span v-else class="material-symbols-outlined">person</span>
      </div>
      <div class="dossier-id">
        <div class="dossier-name">{{ activeRole?.name || $t('companion.defaultName') }}</div>
        <div class="dossier-sub">{{ activeRole?.presence || activeRole?.tone || $t('companion.defaultStatus') }}</div>
      </div>
      <button class="dossier-close" type="button" :title="$t('common.close')" @click="emit('close')">
        <span class="material-symbols-outlined">close</span>
      </button>
    </div>

    <div class="dossier-scroll">
      <section class="dossier-section">
        <div class="dossier-section-head">{{ $t('companion.coGrowth') }}</div>
        <div v-if="growth" class="growth-list">
          <div v-for="stat in growthStats" :key="stat.key" class="growth-row">
            <div class="growth-label">
              <span>{{ stat.label }}</span>
              <span class="growth-value">{{ stat.value }}%</span>
            </div>
            <div class="growth-track">
              <div class="growth-fill" :style="{ width: `${stat.value}%` }"></div>
            </div>
          </div>
        </div>
        <p v-else class="dossier-empty">{{ $t('companion.emptyGrowth') }}</p>
      </section>

      <!-- The character card: what she is told about herself. Both fields go
           into the prompt as written; empty means nothing is invented for her. -->
      <section v-if="activeRole" class="dossier-section">
        <div class="dossier-section-head">{{ $t('companion.card.title') }}</div>
        <label class="card-label" for="dossier-card-background">{{ $t('companion.card.background') }}</label>
        <textarea
          id="dossier-card-background"
          v-model="cardBackground"
          class="dossier-textarea nx-field"
          rows="3"
          maxlength="600"
          :placeholder="$t('companion.card.backgroundPlaceholder')"
        ></textarea>
        <label class="card-label" for="dossier-card-greeting">{{ $t('companion.card.greeting') }}</label>
        <textarea
          id="dossier-card-greeting"
          v-model="cardGreeting"
          class="dossier-textarea nx-field"
          rows="2"
          maxlength="300"
          :placeholder="$t('companion.card.greetingPlaceholder')"
        ></textarea>
        <div class="card-foot">
          <button class="dossier-btn" type="button" :disabled="!cardDirty || cardSaving" @click="saveCard">
            {{ $t('companion.card.save') }}
          </button>
        </div>
      </section>

      <!-- Past evenings. Read-only: the archive is for remembering, not editing. -->
      <section v-if="sessions.length" class="dossier-section">
        <div class="dossier-section-head">
          <span>{{ $t('companion.session.history') }}</span>
          <span class="dossier-count">{{ sessions.length }}</span>
        </div>
        <div class="session-list">
          <div v-for="item in sessions" :key="item.id" class="session-row">
            <div class="session-row-head">
              <span class="session-scene">{{ $t(`companion.sceneNames.${item.sceneKey}`) }}</span>
              <span class="session-when">{{ dayjs(item.closedAt).format('MM-DD HH:mm') }}</span>
            </div>
            <p v-if="item.closingLine" class="session-line">{{ item.closingLine }}</p>
            <p v-if="item.summary" class="session-summary">{{ item.summary }}</p>
          </div>
        </div>
      </section>

      <section class="dossier-section">
        <div class="dossier-section-head">
          <span>{{ $t('companion.memorySection') }}</span>
          <span class="dossier-count">{{ memories.length }}</span>
        </div>

        <p class="memory-provenance">{{ semantics }}</p>
        <p v-if="mutationReceipt" class="memory-provenance" role="status">{{ mutationText }}</p>
        <div class="memory-new">
          <select v-model="newMemoryType" class="dossier-select nx-field nx-field-sm">
            <option value="short_term">{{ $t('companion.shortTerm') }}</option>
            <option value="mid">{{ $t('companion.midTerm') }}</option>
            <option value="long_term">{{ $t('companion.longTerm') }}</option>
          </select>
          <input
            v-model="newMemoryContent"
            class="dossier-input nx-field nx-field-sm"
            type="text"
            :placeholder="$t('companion.memoryPlaceholder')"
            @keyup.enter="addMemory"
          />
          <button class="dossier-btn" type="button" @click="addMemory">{{ $t('companion.saveMemory') }}</button>
        </div>

        <p v-if="!memories.length" class="dossier-empty">{{ $t('companion.emptyMemory') }}</p>
        <div v-else class="memory-list">
          <div v-for="memory in memories" :key="memory.id" class="memory-card">
            <div class="memory-content">{{ memory.content }}</div>
            <small class="memory-provenance">{{ memory.confirmed ? mt('confirmed') : mt('candidate') }}<span v-if="memory.sourceMessageId"> · {{ mt('source', {id:memory.sourceMessageId}) }}</span><span v-if="memory.sourceCreatedAt"> · {{ mt('sent', {time:dayjs(memory.sourceCreatedAt).format('YYYY-MM-DD HH:mm')}) }}</span><span v-if="memory.correctsId"> · {{ mt('corrected', {id:memory.correctsId}) }}</span></small>
            <div class="memory-foot">
              <span class="memory-type">{{ typeLabel(memory.type) }}</span>
              <span v-if="memory.confirmed" class="memory-chip">{{ $t('companion.confirmed') }}</span>
              <div class="memory-actions">
                <el-button link size="small" :disabled="memoryBusy" @click="correctMemory(memory)">{{ mt('correct') }}</el-button>
                <button
                  v-if="!memory.confirmed"
                  class="memory-act"
                  type="button"
                  :title="$t('companion.confirm')"
                  @click="confirmMemory(memory)"
                >
                  <span class="material-symbols-outlined">check</span>
                </button>
                <button
                  class="memory-act"
                  type="button"
                  :title="$t('companion.delete')"
                  @click="removeMemory(memory)"
                >
                  <span class="material-symbols-outlined">delete</span>
                </button>
              </div>
            </div>
          </div>
        </div>
      </section>
    </div>
  </aside>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { storeToRefs } from 'pinia'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import api from '@/services/api'
import { useCompanionStore } from '@/stores/companion'
import { useUserStore } from '@/stores/user'
import dayjs from 'dayjs'

const emit = defineEmits(['close'])

const { t, locale } = useI18n({useScope:'global'})
const mutationReceipt = ref(null)
const semantics = computed(() => locale.value.startsWith('zh')
  ? '单条遗忘只移除该独立记忆，其他活跃记忆仍参与筛选。为防复活，本角色旧原文与摘要会较广隔离（档案摘要也会失效）；聊天历史与档案记录保留。档案删除是另一项操作，不等于遗忘独立记忆；这里不删除档案。'
  : 'Forgetting removes only this independent memory; other active memories remain eligible. To prevent revival, older raw context and summaries are broadly quarantined for this role (including archive summaries). Chat history and archive records stay. Archive deletion is a separate operation, not independent-memory forgetting; this panel does not delete archives.')
const mutationText = computed(() => {
  const r = mutationReceipt.value
  if (!r) return ''
  return locale.value.startsWith('zh')
    ? `服务端回执：移除条目 ${r.memoryIds.join('、')}；剩余活跃记忆 ${r.remainingActive}；旧上下文屏障至消息 ${r.contextBarrierThroughId}；失效场次 ${r.invalidatedSessionCount}；未删除档案。下一轮实际入选请看上下文回执。`
    : `Server receipt: removed items ${r.memoryIds.join(', ')}; ${r.remainingActive} active memories remain; old context barrier through message ${r.contextBarrierThroughId}; ${r.invalidatedSessionCount} sessions invalidated; archives not deleted. Check the next context receipt for actual selection.`
})
const {t:mt}=useI18n({useScope:'local',messages:{zh:{candidate:'未确认候选',confirmed:'已确认',source:'来源消息 {id}',sent:'发送于 {time}',corrected:'更正条目 {id}',correct:'更正',correctTitle:'确认新的记忆内容',correctHelp:'确认后仅替换这条独立记忆，其他活跃记忆保留。为防复活，本角色旧原文和摘要会较广隔离，档案摘要失效；原聊天和档案记录保留。',confirm:'确认更正',cancel:'取消',invalid:'请输入 1–4000 字的记忆'},en:{candidate:'Unconfirmed candidate',confirmed:'Confirmed',source:'Source message {id}',sent:'Sent {time}',corrected:'Corrects item {id}',correct:'Correct',correctTitle:'Confirm corrected memory',correctHelp:'Only this independent memory is replaced; other active memories remain. To prevent revival, older raw context and summaries are broadly quarantined for this role, including archive summaries. Chat and archive records stay.',confirm:'Confirm correction',cancel:'Cancel',invalid:'Enter 1–4000 characters'}}})
const memoryBusy=ref(false)
let memoryEpoch=0
const userStore = useUserStore()
const companionStore = useCompanionStore()
const { activeRole, activeRoleId, memories, growth, sessionHistory: sessions } = storeToRefs(companionStore)
watch(()=>[activeRoleId.value,userStore.currentUser?.id],()=>{memoryEpoch++;memoryBusy.value=false;mutationReceipt.value=null})

// The archive is fetched when the panel opens, not on app load — it is
// reference material, and most visits never look at it.
onMounted(async () => {
  const userId = userStore.currentUser?.id
  if (userId && activeRoleId.value) {
    await companionStore.fetchSessionHistory(userId, activeRoleId.value)
  }
})

watch(activeRoleId, async (roleId) => {
  const userId = userStore.currentUser?.id
  if (userId && roleId) await companionStore.fetchSessionHistory(userId, roleId)
})

// ── Character card ──────────────────────────────────────────────────────────
const cardBackground = ref('')
const cardGreeting = ref('')
const cardSaving = ref(false)
const cardDirty = computed(() =>
  cardBackground.value.trim() !== (activeRole.value?.background || '') ||
  cardGreeting.value.trim() !== (activeRole.value?.greeting || '')
)

// Follow the character on screen; a saved card comes back through the store.
watch(
  () => [activeRole.value?.id, activeRole.value?.background, activeRole.value?.greeting],
  () => {
    cardBackground.value = activeRole.value?.background || ''
    cardGreeting.value = activeRole.value?.greeting || ''
  },
  { immediate: true }
)

async function saveCard() {
  const roleId = activeRoleId.value
  if (!roleId || cardSaving.value) return
  cardSaving.value = true
  try {
    // Empty strings on purpose: the server reads "" as "clear this field".
    await companionStore.updateRole(userStore.currentUser?.id, roleId, {
      background: cardBackground.value.trim(),
      greeting: cardGreeting.value.trim()
    })
    ElMessage.success(t('companion.card.saved'))
  } catch {
    ElMessage.error(t('common.operationFailed'))
  } finally {
    cardSaving.value = false
  }
}

const newMemoryType = ref('short_term')
const newMemoryContent = ref('')

const growthStats = computed(() => [
  { key: 'intimacy', label: t('companion.intimacy'), value: growth.value?.intimacy ?? 0 },
  { key: 'trust', label: t('companion.trust'), value: growth.value?.trust ?? 0 },
  { key: 'stability', label: t('companion.stability'), value: growth.value?.stability ?? 0 },
  { key: 'coGrowth', label: t('companion.coGrowth'), value: growth.value?.coGrowth ?? 0 }
])

const TYPE_LABEL = {
  short_term: 'companion.shortTerm',
  mid: 'companion.midTerm',
  long_term: 'companion.longTerm'
}
const typeLabel = (type) => (TYPE_LABEL[type] ? t(TYPE_LABEL[type]) : type)

const userId = () => userStore.currentUser?.id

async function reload() {
  const roleId = activeRoleId.value
  if (!userId() || !roleId) return
  await Promise.all([
    companionStore.fetchMemories(userId(), roleId),
    companionStore.fetchGrowth(userId(), roleId)
  ])
}

watch(activeRoleId, reload, { immediate: true })

async function addMemory() {
  const content = newMemoryContent.value.trim()
  if (!content || !activeRoleId.value) return
  await companionStore.createMemory(userId(), activeRoleId.value, newMemoryType.value, content)
  newMemoryContent.value = ''
  ElMessage.success(t('common.savedSuccess'))
}

async function confirmMemory(memory) {
  await companionStore.confirmMemory(userId(), memory.id)
}

async function correctMemory(memory) {
  if(memoryBusy.value)return
  const epoch=memoryEpoch, role=activeRoleId.value, owner=userStore.currentUser?.id, token=localStorage.getItem('token')
  const current=()=>epoch===memoryEpoch&&role===activeRoleId.value&&owner===userStore.currentUser?.id&&token===localStorage.getItem('token')
  let content
  try {const r=await ElMessageBox.prompt(mt('correctHelp'),mt('correctTitle'),{inputValue:memory.content,confirmButtonText:mt('confirm'),cancelButtonText:mt('cancel'),inputValidator:v=>!!v?.trim()&&v.length<=4000 || mt('invalid'),customClass:'memory-correction-confirm'});content=r.value}catch{return}
  if(!current())return
  memoryBusy.value=true
  try {const r=await api.put(`/companion/memories/${memory.id}`,{content},{_settingsOwner:owner,_settingsSession:token});if(current()&&r.data?.id){await companionStore.fetchMemories(owner,role);if(current())ElMessage.success(t('common.savedSuccess'))}}
  catch(e){if(current())ElMessage.error(t('common.failed'))}
  finally{if(current())memoryBusy.value=false}
}

async function removeMemory(memory) {
  if (memoryBusy.value) return
  const epoch=memoryEpoch, role=activeRoleId.value, owner=userId(), token=localStorage.getItem('token')
  const current=()=>epoch===memoryEpoch&&role===activeRoleId.value&&owner===userId()&&token===localStorage.getItem('token')
  try { await ElMessageBox.confirm(semantics.value, locale.value.startsWith('zh') ? '遗忘这条独立记忆？' : 'Forget this independent memory?', {type:'warning',customClass:'memory-correction-confirm'}) } catch { return }
  if (!current()) return
  memoryBusy.value=true
  mutationReceipt.value=null
  try {
    const response=await api.delete(`/companion/memories/${memory.id}`,{_settingsOwner:owner,_settingsSession:token})
    if (!current()) return
    const r=response.data
    if (r?.operation!=='forget_independent_memory' || !Array.isArray(r.memoryIds) || !r.memoryIds.includes(memory.id)
      || typeof r.remainingActive!=='number' || typeof r.contextBarrierThroughId!=='number'
      || typeof r.invalidatedSessionCount!=='number' || r.archiveDeleted!==false) throw new Error('Missing mutation receipt')
    mutationReceipt.value=r
    await companionStore.fetchMemories(owner,role)
    if (current()) await companionStore.fetchSessionHistory(owner,role)
  } catch { if (current()) ElMessage.error(t('common.operationFailed')) }
  finally { if (current()) memoryBusy.value=false }
}
</script>

<style scoped>
.memory-provenance{display:block;margin-top:5px;color:var(--el-text-color-secondary);font-size:12px;line-height:1.6;overflow-wrap:anywhere}

.dossier {
  width: 300px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  min-height: 0;
  background: var(--nx-bg-rail);
  border-left: 1px solid var(--nx-border);
}

.dossier-head {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 14px 14px 12px;
  border-bottom: 1px solid var(--nx-border-subtle);
  flex-shrink: 0;
}

.dossier-avatar {
  width: 36px;
  height: 36px;
  border-radius: 9999px;
  overflow: hidden;
  flex-shrink: 0;
  background: var(--nx-surface-hover);
  border: 1px solid var(--nx-outline-soft);
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--nx-text-secondary);
}

.dossier-avatar img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  filter: grayscale(1);
}

.dossier-id {
  flex: 1;
  min-width: 0;
}

.dossier-name {
  color: var(--nx-text-strong);
  font-size: 13px;
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.dossier-sub {
  margin-top: 2px;
  color: var(--nx-text-muted);
  font-size: 11.5px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.dossier-close {
  width: 26px;
  height: 26px;
  display: flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 4px;
  background: transparent;
  color: var(--nx-text-muted);
  cursor: pointer;
  flex-shrink: 0;
}

.dossier-close:hover {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

.dossier-close .material-symbols-outlined {
  font-size: 17px;
}

.dossier-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 14px;
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.dossier-scroll::-webkit-scrollbar {
  width: 6px;
}

.dossier-scroll::-webkit-scrollbar-thumb {
  background: var(--nx-border-strong);
  border-radius: 9999px;
}

/* Past evenings: a compact ledger. The closing line is what she said, the
   summary is what she kept — both are hers, neither is generated on the fly. */
.session-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.session-row {
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--nx-surface);
  border: 1px solid var(--nx-border);
}

.session-row-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.session-scene {
  color: var(--nx-text-primary);
  font-size: 12px;
  font-weight: 500;
}

.session-when {
  color: var(--nx-text-muted);
  font-family: 'JetBrains Mono', ui-monospace, monospace;
  font-size: 10px;
  flex-shrink: 0;
}

.session-line {
  margin: 4px 0 0;
  color: var(--nx-text-secondary);
  font-size: 11.5px;
  line-height: 1.55;
}

.session-summary {
  margin: 4px 0 0;
  padding-left: 8px;
  border-left: 1px solid var(--nx-outline-medium);
  color: var(--nx-text-muted);
  font-size: 11px;
  line-height: 1.5;
}

.dossier-section-head {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 10px;
  color: var(--nx-text-muted);
  font-size: 11px;
  text-transform: uppercase;
  letter-spacing: 0.06em;
}

.dossier-count {
  margin-left: auto;
  padding: 0 6px;
  border-radius: 4px;
  background: var(--nx-surface);
  border: 1px solid var(--nx-border);
  color: var(--nx-text-secondary);
  font-family: ui-monospace, 'SF Mono', Menlo, monospace;
  letter-spacing: 0;
}

.growth-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.growth-label {
  display: flex;
  justify-content: space-between;
  margin-bottom: 5px;
  color: var(--nx-text-secondary);
  font-size: 12px;
}

.growth-value {
  color: var(--nx-text-strong);
  font-family: ui-monospace, 'SF Mono', Menlo, monospace;
  font-size: 11px;
}

.growth-track {
  height: 3px;
  border-radius: 9999px;
  background: var(--nx-surface-hover);
  overflow: hidden;
}

.growth-fill {
  height: 100%;
  border-radius: 9999px;
  background: var(--nx-primary);
  transition: width 0.3s ease;
}

.memory-new {
  display: flex;
  gap: 6px;
  margin-bottom: 10px;
}

/* Shape and states come from the shared `nx-field`; only the layout is set here. */
.dossier-select,
.dossier-input {
  min-width: 0;
}

.dossier-select {
  flex: 0 0 76px;
  padding-right: 26px;
  background-position: right 10px center;
}

.dossier-input {
  flex: 1;
}

.dossier-btn {
  flex-shrink: 0;
  height: 30px;
  padding: 0 12px;
  border-radius: 999px;
  border: 1px solid var(--nx-border);
  background: var(--nx-surface);
  color: var(--nx-text-strong);
  font-family: inherit;
  font-size: 12px;
  cursor: pointer;
}

.dossier-btn:hover:not(:disabled) {
  background: var(--nx-surface-hover);
}

.dossier-btn:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

.card-label {
  display: block;
  margin: 8px 0 4px;
  color: var(--nx-text-muted);
  font-size: 11px;
}

.dossier-textarea {
  display: block;
  padding: 8px 12px;
  border-radius: 14px;
  font-size: 12.5px;
}

.card-foot {
  display: flex;
  justify-content: flex-end;
  margin-top: 8px;
}

.memory-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.memory-card {
  padding: 10px;
  border-radius: 8px;
  background: var(--nx-surface);
  border: 1px solid var(--nx-border);
}

.memory-content {
  color: var(--nx-text-primary);
  font-size: 12.5px;
  line-height: 1.55;
  word-break: break-word;
}

.memory-foot {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 8px;
}

.memory-type {
  color: var(--nx-text-muted);
  font-size: 11px;
}

.memory-chip {
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--nx-surface-hover);
  border: 1px solid var(--nx-border);
  color: var(--nx-text-secondary);
  font-size: 10px;
}

.memory-actions {
  margin-left: auto;
  display: flex;
  gap: 2px;
}

.memory-act {
  width: 22px;
  height: 22px;
  display: flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 4px;
  background: transparent;
  color: var(--nx-text-muted);
  cursor: pointer;
}

.memory-act:hover {
  background: var(--nx-surface-hover);
  color: var(--nx-text-strong);
}

.memory-act .material-symbols-outlined {
  font-size: 15px;
}

.dossier-empty {
  margin: 0;
  padding: 10px 0;
  color: var(--nx-text-subtle);
  font-size: 12px;
}
</style>

<style>
.memory-correction-confirm,.el-overlay:has(.memory-correction-confirm),.el-overlay-message-box:has(.memory-correction-confirm){z-index:23000 !important}
</style>
