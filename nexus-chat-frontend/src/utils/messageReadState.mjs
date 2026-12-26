// Pure representation checks for MessageService.ReadState; no HTTP, writes or inferred unread range.
const LONG_MAX = '9223372036854775807'
const hasOwn = (value, key) => Object.prototype.hasOwnProperty.call(value, key)
const isRecord = value => value != null && typeof value === 'object' && !Array.isArray(value)

/** Accept lossless JSON numbers or canonical decimal strings in the backend's signed-Long range. */
export function canonicalUnsignedDecimal(value) {
  const text = typeof value === 'number'
    ? Number.isSafeInteger(value) && value >= 0 && !Object.is(value, -0) ? String(value) : null
    : typeof value === 'string' ? value : null
  if (text == null || !/^(0|[1-9][0-9]*)$/.test(text) || text.length > LONG_MAX.length ||
      (text.length === LONG_MAX.length && text > LONG_MAX)) {
    throw new TypeError('Expected a canonical unsigned Long decimal')
  }
  return text
}

function invalid(reason) {
  throw Object.assign(new Error(`Invalid read state: ${reason}`), { code: 'INVALID_READ_STATE' })
}
function number(value, positive = false) {
  let text
  try { text = canonicalUnsignedDecimal(value) } catch { invalid('non-canonical number') }
  if (positive && text === '0') invalid('non-positive ID or sequence')
  return text
}
const nullableNumber = value => value == null ? null : number(value)
function boundary(value) {
  if (value == null) return null
  if (!isRecord(value)) invalid('boundary shape')
  return Object.freeze({ messageId: number(value.messageId, true), sequenceNumber: number(value.sequenceNumber, true) })
}
function order(left, right) {
  const sequence = BigInt(left.sequenceNumber) - BigInt(right.sequenceNumber)
  return sequence === 0n ? BigInt(left.messageId) - BigInt(right.messageId) : sequence
}
const fields = ['chatId', 'reader', 'userId', 'proof', 'readWatermark', 'readThrough', 'latest',
  'unreadCount', 'knownUnreadCount', 'unknownMessageCount', 'storedUnreadCount', 'revision', 'issues']

/**
 * The caller supplies the current human USER and chat, not an invoker/AGENT claim.
 * Numeric output is lossless decimal text. Client-only MISSING_READ_* issues describe absent
 * legacy evidence; they are not new backend fields or a successful read/initialization.
 */
export function normalizeMessageReadState(raw, { chatId, userId }) {
  const chat = number(chatId, true), user = number(userId, true)
  if (raw == null) return Object.freeze({ chatId: null, reader: null, userId: null, proof: 'UNPROVABLE',
    readWatermark: null, readThrough: null, latest: null, unreadCount: null, knownUnreadCount: null,
    unknownMessageCount: null, storedUnreadCount: null, revision: null, issues: Object.freeze(['MISSING_READ_STATE']) })
  if (!isRecord(raw) || !isRecord(raw.reader) || raw.reader.type !== 'USER' ||
      number(raw.chatId, true) !== chat || number(raw.userId, true) !== user || number(raw.reader.id, true) !== user) {
    invalid('current USER/chat identity')
  }
  if (raw.proof != null && raw.proof !== 'PROVEN' && raw.proof !== 'UNPROVABLE') invalid('proof')
  if (raw.issues != null && (!Array.isArray(raw.issues) || raw.issues.some(issue =>
    typeof issue !== 'string' || !issue || issue.trim() !== issue) || new Set(raw.issues).size !== raw.issues.length)) invalid('issues')
  const issues = [...(raw.issues || [])]
  let readWatermark = nullableNumber(raw.readWatermark), readThrough = boundary(raw.readThrough)
  const latest = boundary(raw.latest)
  let unreadCount = nullableNumber(raw.unreadCount)
  const knownUnreadCount = nullableNumber(raw.knownUnreadCount), unknownMessageCount = nullableNumber(raw.unknownMessageCount)
  const storedUnreadCount = nullableNumber(raw.storedUnreadCount), revision = nullableNumber(raw.revision)
  if (storedUnreadCount != null && BigInt(storedUnreadCount) > 2147483647n) invalid('stored count outside Integer range')
  let missing = fields.some(key => !hasOwn(raw, key) || raw[key] === undefined) || raw.proof == null ||
    raw.issues == null || knownUnreadCount == null || unknownMessageCount == null || revision == null
  if (unreadCount != null && knownUnreadCount != null && unreadCount !== knownUnreadCount) invalid('known/exact count disagreement')
  if (unknownMessageCount != null && unknownMessageCount !== '0' && unreadCount != null) invalid('unknown messages with exact count')
  if (issues.includes('AMBIGUOUS_MESSAGE') && unreadCount != null) invalid('ambiguous exact count')
  if ((issues.includes('MISSING_SEQUENCE') || issues.includes('AMBIGUOUS_MESSAGE')) && latest != null) invalid('unproven latest boundary')
  if (unknownMessageCount == null || knownUnreadCount == null) { unreadCount = null; missing = true }

  if (!missing && raw.proof === 'PROVEN') {
    if (issues.length || unknownMessageCount !== '0' || unreadCount == null || storedUnreadCount == null ||
        unreadCount !== knownUnreadCount || unreadCount !== storedUnreadCount || readWatermark == null) invalid('PROVEN counts/evidence')
    if ((readWatermark === '0') !== (readThrough == null) ||
        (readThrough != null && readThrough.sequenceNumber !== readWatermark)) invalid('fully-read prefix boundary')
    if (latest == null) {
      if (readThrough != null || readWatermark !== '0' || unreadCount !== '0') invalid('empty chat evidence')
    } else {
      if (BigInt(readWatermark) > BigInt(latest.sequenceNumber) ||
          (readThrough != null && (order(readThrough, latest) > 0n ||
            (readThrough.messageId === latest.messageId && readThrough.sequenceNumber !== latest.sequenceNumber)))) invalid('prefix beyond latest')
      if (unreadCount === '0' && (readThrough == null || order(readThrough, latest) !== 0n)) invalid('zero unread without full prefix')
      // A partially-read equal-sequence group cannot contribute any part of that sequence.
      if (unreadCount !== '0' && BigInt(readWatermark) >= BigInt(latest.sequenceNumber)) invalid('unread at or below a fully-read latest sequence')
    }
  } else {
    if (raw.proof === 'UNPROVABLE' && (readWatermark != null || readThrough != null)) invalid('UNPROVABLE prefix')
    readWatermark = null; readThrough = null
    if (missing && !issues.includes('MISSING_READ_EVIDENCE')) issues.push('MISSING_READ_EVIDENCE')
    if (!issues.length) invalid('UNPROVABLE without issues')
  }
  return Object.freeze({ chatId: chat, reader: Object.freeze({ type: 'USER', id: user }), userId: user,
    proof: !missing && raw.proof === 'PROVEN' ? 'PROVEN' : 'UNPROVABLE', readWatermark, readThrough, latest,
    unreadCount, knownUnreadCount, unknownMessageCount, storedUnreadCount, revision, issues: Object.freeze(issues) })
}
