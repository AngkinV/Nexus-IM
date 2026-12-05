import { computed, ref, watch } from 'vue'
import { tavernModelSupported } from '@/components/companion/modelAssetType'

/** Request-local UI state; no new persisted preference or store. */
export function useTavernInvite({ store, getUserId, getSceneKey, onSuccess = () => {}, onError = () => {}, onUnknown = () => {} }) {
  const models = ref([])
  const visible = ref(false)
  const loading = ref(false)
  const error = ref(null)
  const selectedUrl = ref(null)
  const portraits = ref([])
  // The portrait a guest wears when no 3D model was chosen. Null lets the
  // client pick a built-in one by her id.
  const selectedPortraitUrl = ref(null)
  const name = ref('')
  const nameValid = computed(() => !name.value || (name.value.trim().length > 0 &&
    Array.from(name.value.trim()).length <= 50 && !/[\u0000-\u001f\u007f-\u009f]/u.test(name.value)))
  let pickerVersion = 0, inviteVersion = 0, disposed = false

  const context = () => ({ userId: getUserId(), epoch: store.ownerEpoch })
  const owned = (request) => !disposed && request.userId != null &&
    String(getUserId()) === String(request.userId) && request.epoch === store.ownerEpoch &&
    store.isUserCurrent(request.userId)

  const stopAccountWatch = watch(() => [getUserId(), store.ownerEpoch], () => {
    pickerVersion += 1
    inviteVersion += 1
    visible.value = false
    loading.value = false
    models.value = []
    portraits.value = []
    selectedUrl.value = null
    selectedPortraitUrl.value = null
    name.value = ''
    error.value = null
  }, { flush: 'sync' })
  const stopVisibleWatch = watch(visible, value => {
    if (!value) {
      pickerVersion += 1
      loading.value = false
    }
  }, { flush: 'sync' })

  // "No 3D model" is a choice, not an absence: the guest is seated with a
  // portrait instead. Any other selection is a model that must still be listed.
  const NO_MODEL = 'none'
  const declinesModel = computed(() => selectedUrl.value === NO_MODEL)
  const canConfirm = computed(() => visible.value && !loading.value && !error.value && nameValid.value &&
    !store.isInviting && owned(context()) &&
    (selectedUrl.value === null || declinesModel.value ||
      models.value.some(model => model.fileUrl === selectedUrl.value)) &&
    (!declinesModel.value || selectedPortraitUrl.value === null ||
      portraits.value.some(portrait => portrait.fileUrl === selectedPortraitUrl.value)))

  async function open() {
    const request = context()
    if (!owned(request) || store.isInviting) return
    visible.value = true
    selectedUrl.value = null
    selectedPortraitUrl.value = null
    name.value = ''
    error.value = null
    // Keep old rows while refreshing, but never submit a stale selection.
    loading.value = true
    const version = ++pickerVersion
    try {
      const [list, portraitList] = await Promise.all([
        store.fetchInviteModels(request.userId),
        store.fetchInvitePortraits ? store.fetchInvitePortraits(request.userId) : []
      ])
      if (!owned(request) || version !== pickerVersion || !visible.value) return
      if (!Array.isArray(list)) throw new Error('Invalid model list response')
      if (!Array.isArray(portraitList)) throw new Error('Invalid portrait list response')
      models.value = list.filter(tavernModelSupported)
      portraits.value = portraitList
    } catch (cause) {
      if (owned(request) && version === pickerVersion && visible.value) error.value = cause
    } finally {
      if (owned(request) && version === pickerVersion) loading.value = false
    }
  }

  async function confirm() {
    if (!canConfirm.value) return null
    const request = context(), modelUrl = selectedUrl.value, sceneKey = getSceneKey(), roleName = name.value.trim() || null
    // A portrait only means anything when no 3D model was chosen.
    const portraitUrl = declinesModel.value ? selectedPortraitUrl.value : null
    const version = ++inviteVersion
    const current = () => owned(request) && version === inviteVersion
    visible.value = false
    try {
      const role = await store.inviteGuest(request.userId, sceneKey, modelUrl, roleName, portraitUrl)
      if (!current()) return null
      if (!role?.id || role.kind !== 'guest') {
        throw Object.assign(new Error('Unconfirmed invitation'), { code: 'INVITE_RESULT_UNKNOWN' })
      }
      // The POST response alone proves which guest this invitation created.
      // Neither the newest role nor an ID difference is evidence of success.
      await store.setActiveRole(request.userId, role.id)
      if (!current()) return null
      onSuccess(role)
      return role
    } catch (cause) {
      if (!current()) return null
      const status = Number(cause?.response?.status)
      if (cause?.code === 'INVITE_RESULT_UNKNOWN' || !status || status >= 500) onUnknown(cause)
      else onError(cause)
      return null
    }
  }

  function dispose() {
    disposed = true
    pickerVersion += 1
    inviteVersion += 1
    stopAccountWatch()
    stopVisibleWatch()
  }

  return { models, portraits, visible, loading, error, selectedUrl, selectedPortraitUrl, declinesModel, name, nameValid, canConfirm, open, confirm, dispose }
}
