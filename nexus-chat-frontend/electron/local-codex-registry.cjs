'use strict'
// Controlled, app-owned Codex lifecycle metadata only. No CLI entrypoint, installer, settings,
// history, process inventory or renderer-selected filename. Merely requiring this file writes nothing.
const path = require('node:path')
const F = require('./local-discovery-files.cjs')
const C = require('./local-codex-hook.cjs')

const MAX_ENTRIES = 64
const MAX_REGISTRY_BYTES = 128 * 1024
const ACCOUNT = /^[1-9][0-9]{0,18}$/
const UUID = /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/
const GRANT_FIELDS = ['version', 'serverInstanceId', 'secret', 'apiPrefix', 'owner', 'device', 'authorizationEpoch']
const STATE_FIELDS = ['version', 'accountId', 'authorizationEpoch', 'records']
function fail(code) { throw new Error(code) }

function validRegistry(value) {
  try {
    const state = C.ownData(value, STATE_FIELDS)
    if (Object.keys(state).length !== STATE_FIELDS.length || state.version !== 1 ||
        typeof state.accountId !== 'string' || !ACCOUNT.test(state.accountId) ||
        typeof state.authorizationEpoch !== 'string' || !UUID.test(state.authorizationEpoch) ||
        !Array.isArray(state.records) || Object.getPrototypeOf(state.records) !== Array.prototype ||
        state.records.length > MAX_ENTRIES || Reflect.ownKeys(state.records).length !== state.records.length + 1) return false
    const seen = new Set()
    for (let index = 0; index < state.records.length; index++) {
      const descriptor = Object.getOwnPropertyDescriptor(state.records, String(index))
      if (!descriptor?.enumerable || !Object.hasOwn(descriptor, 'value')) return false
      const record = descriptor.value
      if (!C.validLifecycleRecord(record) || record.accountId !== state.accountId ||
          record.authorizationEpoch !== state.authorizationEpoch || seen.has(record.sessionId)) return false
      seen.add(record.sessionId)
    }
    return true
  } catch { return false }
}

function readGrant(p, context) {
  const bytes = F.readBytes(p.server, 16384)
  let value
  try { value = JSON.parse(bytes.toString('utf8')) } catch { fail('CODEX_REGISTRY_AUTHORIZATION_UNAVAILABLE') }
  const compact = JSON.stringify(value)
  if (!bytes.equals(Buffer.from(compact)) && !bytes.equals(Buffer.from(compact + '\n'))) {
    fail('CODEX_REGISTRY_AUTHORIZATION_UNAVAILABLE')
  }
  const grant = C.ownData(value, GRANT_FIELDS, 'CODEX_REGISTRY_AUTHORIZATION_UNAVAILABLE')
  if (Object.keys(grant).length !== GRANT_FIELDS.length || grant.version !== 1 ||
      typeof grant.serverInstanceId !== 'string' || !UUID.test(grant.serverInstanceId) ||
      typeof grant.secret !== 'string' || !/^[a-f0-9]{64}$/.test(grant.secret) ||
      typeof grant.apiPrefix !== 'string' || !/^(\/[A-Za-z0-9_-]{1,64})*\/api\/local-agent-discovery$/.test(grant.apiPrefix) ||
      typeof grant.device !== 'string' || !UUID.test(grant.device) ||
      grant.owner !== context.accountId || grant.authorizationEpoch !== context.authorizationEpoch) {
    fail('CODEX_REGISTRY_STALE_AUTHORIZATION')
  }
  return F.digest(bytes)
}

function decodeRegistry(bytes, context) {
  if (bytes === null) return { version: 1, accountId: context.accountId, authorizationEpoch: context.authorizationEpoch, records: [] }
  let state
  try { state = JSON.parse(bytes.toString('utf8')) } catch { fail('CODEX_REGISTRY_INVALID_RECORD') }
  // Our writer's single canonical JSON line also rejects duplicate JSON keys and trailing values.
  if (!validRegistry(state) || !bytes.equals(Buffer.from(JSON.stringify(state) + '\n'))) fail('CODEX_REGISTRY_INVALID_RECORD')
  if (state.accountId !== context.accountId || state.authorizationEpoch !== context.authorizationEpoch) {
    // Rotation/cleanup is an explicitly consented installer operation, never an implicit overwrite here.
    fail('CODEX_REGISTRY_STALE_AUTHORIZATION')
  }
  return state
}

function createCodexRegistry({ home } = {}) {
  // home is trusted app/test configuration, NOT an event or renderer field. All files remain fixed
  // descendants of the existing Nexus metadata root; no arbitrary file/path option is accepted.
  const p = F.paths(home)
  const directory = path.join(p.root, 'codex')
  const filename = path.join(directory, 'registry.json')
  const lock = path.join(directory, 'registry.lock')
  const checkDirectories = () => {
    for (const dir of [p.nexus, p.root, directory]) F.ownedDir(dir, { privateDir: true })
    F.noSymlinkParents(directory)
  }
  function recordEvent(bytes, trustedContext) {
    try {
      const context = C.ownData(trustedContext,
        ['authorized', 'accountId', 'authorizationEpoch', 'hmacKey', 'now', 'receiver'], 'CODEX_HOOK_CONTEXT_UNAVAILABLE')
      // authorized is a product-specific decision supplied ONLY by the future trusted receiver.
      // It is not derived from stdin, process guesses, installation presence or Claude/Pi consent.
      if (context.authorized !== true || typeof context.accountId !== 'string' || !ACCOUNT.test(context.accountId) ||
          typeof context.authorizationEpoch !== 'string' || !UUID.test(context.authorizationEpoch) ||
          !Buffer.isBuffer(context.hmacKey) || context.hmacKey.length < 32 || context.hmacKey.length > 64) {
        fail('CODEX_HOOK_CONTEXT_UNAVAILABLE')
      }
      if (!Buffer.isBuffer(bytes)) fail('CODEX_HOOK_SCHEMA_UNSUPPORTED')
      const parsed = C.parseInput(bytes)
      if (!C.LIFECYCLE_EVENTS.has(parsed.event)) fail('CODEX_HOOK_LIFECYCLE_ONLY')
      F.ownedDir(p.nexus, { privateDir: true }); F.ownedDir(p.root, { privateDir: true })
      const grantDigest = readGrant(p, context)
      F.privateDir(directory)
      checkDirectories()
      return F.withLock(lock, () => {
        checkDirectories()
        const previousBytes = F.readBytes(filename, MAX_REGISTRY_BYTES, { missing: true })
        const state = decodeRegistry(previousBytes, context)
        const digest = C.sessionDigest(parsed.sessionId, context.accountId, context.hmacKey)
        const previous = state.records.find(record => record.sessionId === digest) ?? null
        if (previous === null && state.records.length >= MAX_ENTRIES) fail('CODEX_REGISTRY_LIMIT')
        const record = C.adaptLifecycleEvent(parsed, {
          accountId: context.accountId, authorizationEpoch: context.authorizationEpoch, hmacKey: context.hmacKey,
          ...(context.now === undefined ? {} : { now: context.now }), receiver: context.receiver, previous
        })
        const records = state.records.filter(item => item.sessionId !== digest).concat(record)
          .sort((first, second) => first.sessionId.localeCompare(second.sessionId))
        const next = { version: 1, accountId: context.accountId, authorizationEpoch: context.authorizationEpoch, records }
        if (!validRegistry(next)) fail('CODEX_REGISTRY_INVALID_RECORD')
        const data = Buffer.from(JSON.stringify(next) + '\n')
        if (data.length > MAX_REGISTRY_BYTES) fail('CODEX_REGISTRY_LIMIT')
        checkDirectories()
        if (readGrant(p, context) !== grantDigest) fail('CODEX_REGISTRY_STALE_AUTHORIZATION')
        F.atomicWrite(filename, data, { expected: previousBytes === null ? null : F.digest(previousBytes) })
        // Consent and the registry are different files, not a fictitious cross-file transaction.
        // A concurrent revoke may leave old-epoch bytes, which the Java reader MUST reject.
        if (readGrant(p, context) !== grantDigest) fail('CODEX_REGISTRY_STALE_AUTHORIZATION')
        return Object.freeze({ status: parsed.event === 'SessionEnd' ? 'candidate' : 'recorded', observationOnly: true })
      })
    } catch (error) {
      // Never expose an OS exception containing a real path, event content or credentials.
      const code = /^CODEX_(HOOK|REGISTRY)_[A-Z_]+$/.test(error?.message) ? error.message : 'CODEX_REGISTRY_UNAVAILABLE'
      fail(code)
    }
  }
  return Object.freeze({ recordEvent })
}

module.exports = { MAX_ENTRIES, MAX_REGISTRY_BYTES, validRegistry, createCodexRegistry }
