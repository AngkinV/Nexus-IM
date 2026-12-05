import { computed, reactive, ref } from 'vue'
import { characterModelSource } from '../components/companion/tavernStage.js'

// Synthetic UI-only state; no account, provider, asset or database transport.
export function roleEntryFixture() {
  const calls = [], warnings = []
  const roles = ref([{ id: 7, version: 3, name: '合成角色 · 仅用于入口测试', kind: 'guest', tone: '合成界面数据', modelUrl: null }])
  const companion = reactive({
    roles, activeRoleId: ref(7), activeRole: computed(() => roles.value.find(r => r.id === companion.activeRoleId)),
    messages: ref([]), growth: ref(null), status: ref(null), memories: ref([]), sessionHistory: ref([]),
    activeSession: ref({ id: 50, roleId: 7, version: 2, status: 'active', sceneKey: 'rain-fireplace' }),
    activeSessionGeneration: ref(50), ownerEpoch: ref(0), selectionEpoch: ref(0),
    sessionProtocolError: ref(null), sessionNotice: ref(''), isLoadingRoleData: ref(false), isSending: ref(false),
    speaking: ref(false), liveState: ref(null), lastContext: ref(null),
    ensureInitialized: async () => {}, fetchModelChannel: async () => ({ usable: false }),
    fetchRoles: async () => true, fetchActiveSession: async () => companion.activeSession,
    isUserCurrent: owner => owner === 11, stopStreaming() {},
    sessionToken() {
      return companion.activeSessionGeneration == null ? null : { sessionId: companion.activeSession?.id ?? null,
        version: companion.activeSession?.version ?? null, generation: companion.activeSessionGeneration }
    },
    async updateRole(owner, roleId, data) {
      calls.push({ owner, roleId, data })
      Object.assign(companion.activeRole, data, { version: companion.activeRole.version + 1 })
      return companion.activeRole
    }
  })
  const user = reactive({ currentUser: ref({ id: 11 }), token: ref('synthetic-ui-session') })
  const settings = reactive({ ready: true, busy: false, petMotion: '', format: () => '合成时间' })
  const api = { getRoles: async () => ({ data: roles.value }), getSettingModels: async () => ({ data: [] }),
    getSettingMotions: async () => ({ data: { motions: [] } }), getSettingPortraits: async () => ({ data: [] }) }
  const stage = { setCharacter() {}, setScene() {}, setState() {}, clearState() {}, setSpeaking() {},
    setWaiting() {}, setListening() {}, setReducedMotion() {}, hush() {}, speak() {}, destroy() { stageDestroys += 1 }, dispose() {} }
  // Counting stage creation, not reads: a character wearing a portrait must
  // open no WebGL stage at all.
  let stageMounts = 0, stageDestroys = 0
  const counted = () => { stageMounts += 1; return stage }
  const host = { companion, user, settings, api, characterModelSource, calls, warnings,
    stageMounts: () => stageMounts,
    stageDestroys: () => stageDestroys,
    stage: { create: counted },
    message: { success() {}, warning: value => warnings.push(value), error: value => warnings.push(value) },
    messageBox: { prompt: async () => ({ value: '合成改名' }), confirm: async () => true } }
  return host
}
