'use strict'

const EVENTS = Object.freeze(['SessionStart', 'UserPromptSubmit', 'Stop', 'Interrupt', 'SessionEnd'])
const INPUT_FIELDS = Object.freeze(['hook_event_name', 'session_id', 'source', 'reason', 'turn_id', 'cwd', 'model', 'transcript_path'])
const CONTEXT_FIELDS = Object.freeze(['accountId', 'authorizationEpoch', 'hmacKey', 'previous', 'expectedGeneration'])
const BLOCKERS = Object.freeze([
  'CODEX_PRODUCT_SELECTION_IPC_PENDING',
  'CODEX_PRODUCT_CONSENT_PENDING',
  'CODEX_METADATA_WRITER_PENDING',
  'CODEX_JAVA_REGISTRY_PENDING',
  'CODEX_PARSER_PENDING',
  'CODEX_REAL_CLIENT_VALIDATION_PENDING'
])
const ALLOWED_OPTIONS = new Set(['selected', 'consented'])

function invalid() { throw new Error('CODEX_INVALID_OPT_IN_DESCRIPTOR') }
function buildCodexConsentDescriptor(options = {}) {
  if (!options || typeof options !== 'object' || Array.isArray(options)) invalid()
  const prototype = Object.getPrototypeOf(options)
  if (prototype !== Object.prototype && prototype !== null) invalid()
  const keys = Reflect.ownKeys(options)
  if (keys.some(key => typeof key !== 'string' || !ALLOWED_OPTIONS.has(key))) invalid()
  for (const key of keys) {
    const descriptor = Object.getOwnPropertyDescriptor(options, key)
    if (!descriptor || !descriptor.enumerable || !Object.hasOwn(descriptor, 'value') || typeof descriptor.value !== 'boolean') invalid()
  }
  const selected = Object.hasOwn(options, 'selected') ? options.selected : false
  const consented = Object.hasOwn(options, 'consented') ? options.consented : false
  if (consented && !selected) throw new Error('CODEX_CONSENT_REQUIRES_EXPLICIT_SELECTION')

  const status = !selected ? 'not_selected' : consented ? 'blocked_dry_run_only' : 'consent_required'
  return Object.freeze({
    product: 'codex',
    selected,
    consented,
    status,
    dryRun: true,
    requiresExplicitOptIn: true,
    requiresExplicitConsent: true,
    requiresCodexHookReviewAndTrust: true,
    installable: false,
    hookDefinition: null,
    writesUserConfig: false,
    writesUserDirectory: false,
    metadataSinkAvailable: false,
    identityPolicy: 'account_scoped_hmac_required',
    generationPolicy: 'trusted_previous_metadata_and_expected_generation_required',
    observationOnly: true,
    capabilities: Object.freeze([]),
    processId: null,
    lifecycle: 'unmatched',
    taskState: 'unknown',
    events: EVENTS,
    inputFields: INPUT_FIELDS,
    contextFields: CONTEXT_FIELDS,
    blockers: BLOCKERS
  })
}

module.exports = Object.freeze({ buildCodexConsentDescriptor })
