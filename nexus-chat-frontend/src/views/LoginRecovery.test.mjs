import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import { isPublicAuthRequest } from '../utils/sessionGuard.js'

const source = readFileSync(new URL('./Login.vue', import.meta.url), 'utf8')
function fixture(api) {
  const notices = []
  const context = vm.createContext({
    ref: value => ({ value }), reactive: value => value,
    computed: fn => ({ get value() { return fn() } }), authAPI: api,
    ElMessage: { success: key => notices.push(key) }, t: key => key
  })
  const block = source.slice(source.indexOf('const recoveryEnabled ='), source.indexOf('const secondFactorRequired ='))
  vm.runInContext(block + '\nglobalThis.recovery = { recoveryEnabled, recoveryVisible, recoveryBusy, recoveryFeedback, recoveryForm, openRecovery, clearRecovery, handleRecoveryCode, handleRecoveryReset, loadRecoveryPolicy }', context)
  return { ...context.recovery, notices }
}
const tick = () => new Promise(resolve => setImmediate(resolve))
function fill(f) {
  Object.assign(f.recoveryForm, { email: 'synthetic@example.invalid', code: '123456', newPassword: 'synthetic-new-password', confirmPassword: 'synthetic-new-password', twoFactorCode: 'unused-factor' })
}

test('anonymous endpoints bypass only exact public auth paths', () => {
  for (const path of ['recovery-policy', 'recovery-code', 'reset-password', 'registration-policy']) {
    assert.equal(isPublicAuthRequest(`/auth/${path}`), true)
    assert.equal(isPublicAuthRequest(`/api/auth/${path}?x=1`), true)
    assert.equal(isPublicAuthRequest(`/auth/${path}/private`), false)
  }
  assert.equal(isPublicAuthRequest('/auth/change-password'), false)
  assert.equal(isPublicAuthRequest('/users/1/security'), false)
})

test('GET policy is strict, refreshed before sending, accepted is not delivery', async () => {
  let enabled = true
  const sent = []
  const f = fixture({ getRecoveryPolicy: async () => ({ data: { enabled } }), sendRecoveryCode: async email => { sent.push(email); return { data: { accepted: true } } } })
  await tick(); fill(f)
  await f.handleRecoveryCode()
  assert.equal(sent.length, 1)
  assert.equal(f.recoveryFeedback.value, 'auth.recovery.accepted')
  enabled = false
  await f.handleRecoveryCode()
  assert.equal(sent.length, 1)
  assert.equal(f.recoveryEnabled.value, false)
})

test('reset uses backend fields, confirms success, clears secrets without touching sessions', async () => {
  let payload
  const f = fixture({ getRecoveryPolicy: async () => ({ data: { enabled: true } }), resetPassword: async body => { payload = body; return { data: { success: true, sessionsRevoked: true } } } })
  await tick(); fill(f)
  await f.handleRecoveryReset()
  assert.deepEqual(JSON.parse(JSON.stringify(payload)), { email: 'synthetic@example.invalid', code: '123456', newPassword: 'synthetic-new-password', twoFactorCode: 'unused-factor' })
  assert.ok(Object.values(f.recoveryForm).every(value => value === ''))
  assert.deepEqual(f.notices, ['auth.recovery.success'])
  const block = source.slice(source.indexOf('const recoveryEnabled ='), source.indexOf('const secondFactorRequired ='))
  assert.doesNotMatch(block, /localStorage|sessionStorage|userStore\.|router\./)
})

test('closing dialog clears and ignores late reset success', async () => {
  let resolve
  const f = fixture({ getRecoveryPolicy: async () => ({ data: { enabled: true } }), resetPassword: () => new Promise(done => { resolve = done }) })
  await tick(); fill(f)
  const pending = f.handleRecoveryReset()
  await tick()
  f.clearRecovery()
  resolve({ data: { success: true, sessionsRevoked: true } })
  await pending
  assert.ok(Object.values(f.recoveryForm).every(value => value === ''))
  assert.deepEqual(f.notices, [])
})

test('policy failure and incomplete reset responses never claim success', async () => {
  const f = fixture({ getRecoveryPolicy: async () => ({ data: { enabled: true } }), resetPassword: async () => ({ data: { success: true } }) })
  await tick(); fill(f)
  await f.handleRecoveryReset()
  assert.equal(f.recoveryFeedback.value, 'auth.recovery.failed')
  assert.deepEqual(f.notices, [])
  const closed = fixture({ getRecoveryPolicy: async () => { throw new Error('offline') } })
  await tick()
  assert.equal(closed.recoveryEnabled.value, false)
})
