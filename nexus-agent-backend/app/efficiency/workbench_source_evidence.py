"""Pure WB page/receive evidence and Java-shaped input material; no runtime adapter.

Only consume responses correlated by the existing authenticated Java transport and
its captured ReadBinding. This module neither authenticates that transport nor
issues Scope/write grants, HMACs, completed runs, cache entries, usage or Step IDs.
Every produced proof is material for Java's current source/Scope/receipt recheck.
No IO, async worker, timer, ordinary _drive, RunStore, ledger or model is wired here.

Body sourceRef (six keys), receive ACK, typed author and fixed boundary are distinct.
Local replay fingerprints use the existing lossless compact JSON serializer, NOT
an alternate semantic/cache canonicalization. Semantic frames use existing JCS.
Required-context fitting/sealing, three Ports and full-history/required closure
still belong to the future real runtime; a received message is not a complete job.
"""
from __future__ import annotations

import copy
import hashlib
import json
import math
import re
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, replace
from datetime import datetime, timezone
from typing import Any
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from .jcs import jcs_bytes, jcs_sha256, jcs_text
from .results import BudgetLimited, json_bytes
from .workbench_budget import fixed_frame_digest, semantic_budget_hash, serialized_byte_cost

SOURCE_REF_KEYS = frozenset({"chatId", "messageId", "contentRevision", "bodySha256", "startByte", "endByte"})
FRAME_KEYS = frozenset({"frameSchemaVersion", "unitKind", "unitRole", "task", "systemPromptSha256", "pieceInstructionSha256",
                        "orderedFacts", "orderedParentSummaries", "toolSchemaHash", "modelSettings", "actualOutputLimit",
                        "effectiveScopeIdentity", "mediaPolicy", "language"})
PROOF_KEYS = frozenset({"proofSchemaVersion", "unitRouteHash", "unitParentBindingsHash", "safeTaskParams", "userTaskSha256",
                        "goalAndParamsHash", "systemPromptSha256", "pieceInstructionVersion", "pieceInstructionSha256",
                        "toolSchemaHash", "modelSettingsHash", "actualOutputLimit", "orderedSourceIndexes", "orderedParents",
                        "modelInputSemanticHash"})
_PAGE_KEYS = frozenset({"pageVersion", "snapshotId", "sourceVersion", "snapshotSeq", "readerId", "pageRequestId", "chatId",
                        "watermark", "storageTimeZone", "timezone", "window", "messages", "readCount", "returnedCount",
                        "truncatedCount", "probeCount", "contentTruncatedCount", "hasMore", "pageProgress", "bodyProgress", "resultBytes"})
_MESSAGE_KEYS = frozenset({"messageId", "chatId", "timestamp", "createdAt", "senderId", "senderName", "messageType",
                           "contentRevision", "messageRevision", "content", "bodySha256", "totalBytes", "originalContentBytes",
                           "bodyComplete", "previewBytes", "receiptId"})
_PART_KEYS = frozenset({"readerId", "pageRequestId", "receiptId", "messageId", "chatId", "snapshotId", "snapshotSeq", "contentRevision",
                        "sha256", "totalBytes", "startByte", "endByte", "partBytes", "content", "contentSha256", "nextPartCursor", "complete"})
_LONG_MAX = (1 << 63) - 1
_ID = re.compile(r"[A-Za-z0-9_-]{1,64}")
_ACTOR_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")
_HASH = re.compile(r"[a-f0-9]{64}")
_OFFSET_TIME = re.compile(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2}(?:\.\d{1,9})?)?(?:Z|[+-]\d{2}:\d{2}(?::\d{2})?)")
_EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)
_JAVA_WHITESPACE = frozenset("\t\n\v\f\r\x1c\x1d\x1e\x1f \u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2008\u2009\u200a\u2028\u2029\u205f\u3000")


def _java_blank(value: str) -> bool:
    # String.isBlank excludes NBSP, figure space and narrow NBSP; Python strip does not.
    return all(character in _JAVA_WHITESPACE for character in value)


class SourceEvidenceError(ValueError):
    """Fixed reason only; never include bodies, credentials or raw backend errors."""
    def __init__(self, reason: str) -> None:
        self.reason = reason
        super().__init__(reason)


def _fail(reason: str = "body_proof_invalid") -> None:
    raise SourceEvidenceError(reason)


def _int(value: Any, low: int = 0, high: int = _LONG_MAX, reason: str = "body_proof_invalid") -> int:
    if type(value) is not int or not low <= value <= high:
        _fail(reason)
    return value


def _bool(value: Any) -> bool:
    if type(value) is not bool:
        _fail()
    return value


def _text(value: Any, cap: int, reason: str = "body_proof_invalid", *, nonblank: bool = False) -> str:
    if type(value) is not str:
        _fail(reason)
    try:
        units = len(value.encode("utf-16-le")) // 2
        value.encode("utf-8")
    except UnicodeError:
        _fail(reason)
    if units > cap or (nonblank and _java_blank(value)):
        _fail(reason)
    return value


def _id(value: Any, *, nullable: bool = False) -> str | None:
    if nullable and value is None:
        return None
    if not _ID.fullmatch(_text(value, 64)):
        _fail()
    return value


def _hash(value: Any, reason: str = "body_proof_invalid") -> str:
    if not _HASH.fullmatch(_text(value, 64, reason)):
        _fail(reason)
    return value


def _object(value: Any, keys: frozenset[str] | set[str], reason: str = "unknown_field") -> dict[str, Any]:
    if not isinstance(value, Mapping) or set(value) != keys:
        _fail(reason)
    result = copy.deepcopy(dict(value))
    try:
        json_bytes(result)
    except BudgetLimited:
        _fail(reason)
    return result


def _array(value: Any, cap: int) -> list[Any]:
    if type(value) is not list or len(value) > cap:
        _fail()
    return value


def _items(value: Any, cap: int) -> list[Any]:
    if type(value) not in (list, tuple) or len(value) > cap:
        _fail()
    return list(value)


def _sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _fingerprint(value: Any) -> str:
    # Lossless local replay comparison, not JCS, a Java signature or a cache key.
    return _sha(json_bytes(value, sort_keys=True))


def _zone(value: str) -> ZoneInfo:
    try:
        return ZoneInfo(_text(value, 128, "reader_config_invalid", nonblank=True))
    except (ZoneInfoNotFoundError, ValueError):
        _fail("reader_config_invalid")


def _instant_ms(value: Any, zone: str | None = None) -> int:
    text = _text(value, 64)
    if not _OFFSET_TIME.fullmatch(text):
        _fail()
    try:
        instant = datetime.fromisoformat(text.replace("Z", "+00:00"))
        utc = instant.astimezone(timezone.utc)
    except (ValueError, OverflowError):
        _fail()
    if zone is not None:
        storage = _zone(zone)
        local = instant.replace(tzinfo=None)
        first, second = local.replace(tzinfo=storage, fold=0), local.replace(tzinfo=storage, fold=1)
        try:
            valid = (first.utcoffset() == second.utcoffset() == instant.utcoffset()
                     and utc.astimezone(storage).replace(tzinfo=None) == local)
        except (ValueError, OverflowError):
            valid = False
        if not valid:
            _fail("reader_config_invalid")  # Java requires exactly one storage-zone offset.
    delta = utc - _EPOCH
    return delta.days * 86400000 + delta.seconds * 1000 + delta.microseconds // 1000


@dataclass(frozen=True)
class ReadBinding:
    """Captured transport/run/snapshot namespace, NOT a grant or a model input."""
    actor_user_id: int
    session_id: str
    run_id: str
    manifest_id: str
    authorization_partition_hash: str
    snapshot_id: str
    snapshot_seq: int
    reader_id: str
    page_request_id: str
    chat_id: int
    watermark: int
    append_version: int
    mutation_version: int
    storage_zone: str
    timezone: str
    from_inclusive_ms: int | None
    to_exclusive_ms: int | None
    limit: int
    max_result_bytes: int
    request_cursor: str | None = None

    def __post_init__(self) -> None:
        for value in (self.actor_user_id, self.snapshot_seq, self.chat_id):
            _int(value, 1)
        for value in (self.session_id, self.run_id, self.manifest_id, self.snapshot_id, self.reader_id, self.page_request_id):
            _id(value)
        _hash(self.authorization_partition_hash)
        for value in (self.watermark, self.append_version, self.mutation_version):
            _int(value)
        _zone(self.storage_zone); _zone(self.timezone)
        for value in (self.from_inclusive_ms, self.to_exclusive_ms):
            if value is not None:
                _int(value, -_LONG_MAX - 1)
        if self.from_inclusive_ms is not None and self.to_exclusive_ms is not None and self.from_inclusive_ms >= self.to_exclusive_ms:
            _fail()
        _int(self.limit, 1, 200); _int(self.max_result_bytes, 1, 65536); _id(self.request_cursor, nullable=True)

    def namespace(self) -> tuple[Any, ...]:
        # Page request/cursor/size may vary; the original source/run boundary may not.
        return (self.actor_user_id, self.session_id, self.run_id, self.manifest_id, self.authorization_partition_hash,
                self.snapshot_id, self.snapshot_seq, self.reader_id, self.chat_id, self.watermark, self.append_version,
                self.mutation_version, self.storage_zone, self.timezone, self.from_inclusive_ms, self.to_exclusive_ms)


@dataclass(frozen=True)
class SourceRef:
    chat_id: int
    message_id: int
    content_revision: int
    body_sha256: str
    start_byte: int
    end_byte: int

    def __post_init__(self) -> None:
        _int(self.chat_id, 1); _int(self.message_id, 1); _int(self.content_revision, 1); _hash(self.body_sha256)
        _int(self.start_byte); _int(self.end_byte, self.start_byte)

    def to_dict(self) -> dict[str, Any]:
        return dict(chatId=self.chat_id, messageId=self.message_id, contentRevision=self.content_revision,
                    bodySha256=self.body_sha256, startByte=self.start_byte, endByte=self.end_byte)


def parse_source_ref(value: Mapping[str, Any]) -> SourceRef:
    ref = _object(value, SOURCE_REF_KEYS)
    return SourceRef(ref["chatId"], ref["messageId"], ref["contentRevision"], ref["bodySha256"], ref["startByte"], ref["endByte"])


@dataclass(frozen=True)
class RawFact:
    message_id: int
    chat_id: int
    content_revision: int
    message_revision: int
    body_sha256: str
    total_bytes: int
    timestamp_ms: int
    timestamp: str
    sender_id: int | None
    sender_name: str | None
    author_type: str
    author_id: str
    author_display_name: str | None
    receipt_id: str
    body: bytes | None

    def __post_init__(self) -> None:
        for value in (self.message_id, self.chat_id, self.content_revision):
            _int(value, 1)
        _int(self.message_revision); _int(self.total_bytes); _hash(self.body_sha256); _id(self.receipt_id)
        _int(self.timestamp_ms, -_LONG_MAX - 1)
        if _instant_ms(self.timestamp) != self.timestamp_ms:
            _fail("source_changed")
        if self.sender_name is not None:
            _text(self.sender_name, 1024)
        if self.author_display_name is not None:
            _text(self.author_display_name, 1024)
        _text(self.author_id, 64)
        if self.author_type == "USER":
            _int(self.sender_id, 1)
            if self.author_id != str(self.sender_id) or self.author_display_name != self.sender_name:
                _fail("source_changed")
        elif self.author_type == "AGENT":
            if (self.sender_id is not None or self.sender_name is not None or not _ACTOR_ID.fullmatch(self.author_id)
                    or self.author_display_name is None or _java_blank(self.author_display_name)):
                _fail("source_changed")
        else:
            _fail("source_changed")
        if self.body is not None:
            if type(self.body) is not bytes or len(self.body) != self.total_bytes or _sha(self.body) != self.body_sha256:
                _fail("source_changed")
            try:
                self.body.decode("utf-8")
            except UnicodeError:
                _fail()
        elif self.total_bytes == 0:
            _fail()

    def source_ref(self, start: int = 0, end: int | None = None) -> SourceRef:
        return SourceRef(self.chat_id, self.message_id, self.content_revision, self.body_sha256,
                         start, self.total_bytes if end is None else end)


@dataclass(frozen=True)
class PageEvidence:
    binding: ReadBinding
    facts: tuple[RawFact, ...]
    has_more_messages: bool
    pending_message_id: int | None
    next_page_cursor: str | None
    replay_fingerprint: str

    def fact(self, message_id: int) -> RawFact:
        found = [fact for fact in self.facts if fact.message_id == message_id]
        if len(found) != 1:
            _fail()
        return found[0]


@dataclass(frozen=True)
class ReceivedFact:
    binding: ReadBinding
    fact: RawFact
    body: bytes
    completion_proof_id: str

    def __post_init__(self) -> None:
        if not isinstance(self.binding, ReadBinding) or not isinstance(self.fact, RawFact):
            _fail()
        _id(self.completion_proof_id)
        if type(self.body) is not bytes or len(self.body) != self.fact.total_bytes or _sha(self.body) != self.fact.body_sha256:
            _fail("source_changed")
        try:
            self.body.decode("utf-8")
        except UnicodeError:
            _fail()
        if (self.fact.chat_id != self.binding.chat_id or self.fact.message_id > self.binding.watermark
                or (self.binding.from_inclusive_ms is not None and self.fact.timestamp_ms < self.binding.from_inclusive_ms)
                or (self.binding.to_exclusive_ms is not None and self.fact.timestamp_ms >= self.binding.to_exclusive_ms)
                or (self.fact.body is not None and self.fact.body != self.body)):
            _fail("source_changed")

    def slice(self, ref: SourceRef) -> bytes:
        if (ref.chat_id, ref.message_id, ref.content_revision, ref.body_sha256) != (
                self.fact.chat_id, self.fact.message_id, self.fact.content_revision, self.fact.body_sha256):
            _fail("source_changed")
        if ref.end_byte > len(self.body):
            _fail()
        for offset in (ref.start_byte, ref.end_byte):
            if 0 < offset < len(self.body) and self.body[offset] & 0xC0 == 0x80:
                _fail()  # Java also rejects an empty range inside a UTF-8 code point.
        value = self.body[ref.start_byte:ref.end_byte]
        try:
            value.decode("utf-8")
        except UnicodeError:
            _fail()  # No split code point or preview can become a fact slice.
        return value


def consume_page(payload: Mapping[str, Any], binding: ReadBinding, *, previous: PageEvidence | None = None) -> PageEvidence:
    """Parse the actual immutable Java pageVersion2 response, not legacy FactPage."""
    if not isinstance(binding, ReadBinding) or (previous is not None and not isinstance(previous, PageEvidence)):
        _fail()
    p = _object(payload, _PAGE_KEYS)
    if _int(p["pageVersion"], 1) != 2:
        _fail("bad_version")
    version = _object(p["sourceVersion"], {"appendVersion", "mutationVersion"})
    for key, expected in (("snapshotId", binding.snapshot_id), ("snapshotSeq", binding.snapshot_seq), ("readerId", binding.reader_id),
                          ("pageRequestId", binding.page_request_id), ("chatId", binding.chat_id), ("watermark", binding.watermark),
                          ("storageTimeZone", binding.storage_zone), ("timezone", binding.timezone)):
        if p[key] != expected or (type(expected) is int and type(p[key]) is not int):
            _fail("source_changed")
    if (_int(version["appendVersion"]), _int(version["mutationVersion"])) != (binding.append_version, binding.mutation_version):
        _fail("source_changed")
    window = _object(p["window"], {"startAt", "endAt", "semantics"})
    if window["semantics"] != "[startAt,endAt)":
        _fail()
    for key, expected in (("startAt", binding.from_inclusive_ms), ("endAt", binding.to_exclusive_ms)):
        actual = None if window[key] is None else _instant_ms(window[key])
        if actual != expected:
            _fail("source_changed")
    raw = _array(p["messages"], binding.limit)
    read, returned = _int(p["readCount"], 0, binding.limit + 1), _int(p["returnedCount"], 0, binding.limit)
    if (returned != len(raw) or read < returned or _int(p["truncatedCount"]) != read - returned
            or _int(p["probeCount"], 0, 1) != int(read > binding.limit)):
        _fail()
    progress = _object(p["pageProgress"], {"hasMoreMessages", "nextPageCursor"})
    body_progress = _object(p["bodyProgress"], {"hasPendingBody", "pendingBodyPart", "resumeCursorAfterBody", "completionProofId"})
    more, pending = _bool(progress["hasMoreMessages"]), _bool(body_progress["hasPendingBody"])
    if (more != (read > returned) or _bool(p["hasMore"]) != (more or pending)
            or _int(p["contentTruncatedCount"], 0, 1) != int(pending)
            or body_progress["resumeCursorAfterBody"] is not None or body_progress["completionProofId"] is not None):
        _fail()
    cursor = _id(progress["nextPageCursor"], nullable=True)
    if (cursor is not None) != (more and not pending) or (cursor is not None and cursor == binding.request_cursor):
        _fail()
    facts: list[RawFact] = []; positions: list[tuple[int, int]] = []; ids: set[int] = set(); receipts: set[str] = set()
    for raw_fact in raw:
        if not isinstance(raw_fact, Mapping):
            _fail()
        agent = raw_fact.get("senderId") is None
        m = _object(raw_fact, _MESSAGE_KEYS | ({"author", "authorDisplayName"} if agent else set()))
        message, chat = _int(m["messageId"], 1), _int(m["chatId"], 1)
        receipt = _id(m["receiptId"])
        timestamp = _text(m["timestamp"], 64)
        at = _instant_ms(timestamp, binding.storage_zone)
        if (message in ids or receipt in receipts or chat != binding.chat_id or message > binding.watermark
                or m["createdAt"] != timestamp or (binding.from_inclusive_ms is not None and at < binding.from_inclusive_ms)
                or (binding.to_exclusive_ms is not None and at >= binding.to_exclusive_ms)):
            _fail("source_changed")
        if positions and (at, message) >= positions[-1]:
            _fail()
        positions.append((at, message)); ids.add(message); receipts.add(receipt)
        revision, im_revision = _int(m["contentRevision"], 1), _int(m["messageRevision"])
        total, sha = _int(m["totalBytes"]), _hash(m["bodySha256"])
        full = _bool(m["bodyComplete"])
        if m["messageType"] not in ("text", "emoji") or _int(m["previewBytes"]) != 0 or _int(m["originalContentBytes"]) != total:
            _fail()
        name = None if m["senderName"] is None else _text(m["senderName"], 1024)
        if agent:
            author = _object(m["author"], {"type", "id"})
            actor_id = _text(author["id"], 64)
            display = _text(m["authorDisplayName"], 1024, nonblank=True)
            if author["type"] != "AGENT" or not _ACTOR_ID.fullmatch(actor_id) or name is not None:
                _fail()
            sender = None
        else:
            sender = _int(m["senderId"], 1)
            actor_id, display = str(sender), name
        data = None
        if full:
            data = _text(m["content"], _LONG_MAX).encode("utf-8")
            if len(data) != total or _sha(data) != sha:
                _fail("source_changed")
        elif m["content"] is not None or total == 0:
            _fail()
        facts.append(RawFact(message, chat, revision, im_revision, sha, total, at, timestamp, sender, name,
                             "AGENT" if agent else "USER", actor_id, display, receipt, data))
    incomplete = [fact for fact in facts if fact.body is None]
    if pending:
        ref = _object(body_progress["pendingBodyPart"], {"messageId", "contentRevision", "bodySha256", "totalBytes", "partCursor"})
        if len(incomplete) != 1 or incomplete[0] != facts[-1] or ref["partCursor"] is not None:
            _fail()
        last = incomplete[0]
        if (_int(ref["messageId"], 1), _int(ref["contentRevision"], 1), _hash(ref["bodySha256"]), _int(ref["totalBytes"])) != (
                last.message_id, last.content_revision, last.body_sha256, last.total_bytes):
            _fail("source_changed")
    elif incomplete or body_progress["pendingBodyPart"] is not None:
        _fail()
    size = serialized_byte_cost(p)
    if _int(p["resultBytes"], 1) != size or size > binding.max_result_bytes:
        _fail("payload_too_large")
    page = PageEvidence(binding, tuple(facts), more, incomplete[0].message_id if incomplete else None, cursor, _fingerprint(p))
    if previous is not None and (previous.binding != binding or previous.replay_fingerprint != page.replay_fingerprint):
        _fail("source_changed")
    return page


def inline_ack_material(page: PageEvidence, message_ids: Sequence[int] | None = None) -> list[dict[str, Any]]:
    selected = [fact.message_id for fact in page.facts if fact.body is not None] if message_ids is None else _items(message_ids, 200)
    selected = [_int(message, 1) for message in selected]
    if len(set(selected)) != len(selected):
        _fail()
    result = []
    for message in selected:
        fact = page.fact(message)
        if fact.body is None or _sha(fact.body) != fact.body_sha256:
            _fail()
        result.append(dict(receiptId=fact.receipt_id, messageId=message, contentRevision=fact.content_revision,
                           bodySha256=fact.body_sha256, utf8Bytes=fact.total_bytes))
    return result


def _coverage(payload: Any, binding: ReadBinding) -> bytes:
    fields = {"eligibleTextMessages", "allSourceRows", "excludedRecalledMessages", "unprocessedMediaMessages", "excludedUnreadableSourceRows",
              "processedTextMessages", "pendingBodyParts", "bodiesComplete", "completedPages", "scanComplete", "countKnown",
              "sourceConsistent", "sourceRechecks", "completedChunks", "pendingChunks", "scanProofs"}
    c = _object(payload, fields)
    known = _bool(c["countKnown"])
    if _bool(c["scanComplete"]) != known or _bool(c["bodiesComplete"]) != (_int(c["pendingBodyParts"]) == 0):
        _fail()
    _bool(c["sourceConsistent"])
    for field in fields - {"eligibleTextMessages", "allSourceRows", "bodiesComplete", "scanComplete", "countKnown", "sourceConsistent", "scanProofs"}:
        _int(c[field])
    if known:
        eligible, all_rows = _int(c["eligibleTextMessages"]), _int(c["allSourceRows"])
        if (all_rows != eligible + c["excludedRecalledMessages"] + c["unprocessedMediaMessages"] + c["excludedUnreadableSourceRows"]
                or c["processedTextMessages"] > eligible):
            _fail()
    elif c["eligibleTextMessages"] is not None or c["allSourceRows"] is not None:
        _fail()
    scans = _array(c["scanProofs"], 1)
    if bool(scans) != known:
        _fail()
    for proof in scans:
        proof = _object(proof, {"chatId", "snapshotId", "scanId", "terminalCursorHash"})
        if (_int(proof["chatId"], 1), _id(proof["snapshotId"])) != (binding.chat_id, binding.snapshot_id):
            _fail()
        _id(proof["scanId"])
        if _hash(proof["terminalCursorHash"]) != jcs_sha256(None):
            _fail()
    return json_bytes(c)


@dataclass(frozen=True)
class InlineReceipt:
    page: PageEvidence
    received_facts: tuple[ReceivedFact, ...]
    page_complete_proof_id: str | None
    state_version: int
    coverage_json: bytes


def consume_page_ack(page: PageEvidence, payload: Mapping[str, Any], *, binding: ReadBinding,
                     requested_ids: Sequence[int], known_facts: Sequence[ReceivedFact] = (),
                     previous: InlineReceipt | None = None) -> InlineReceipt:
    """Correlate the actual ACK response with the request/transport, not accepted=True alone."""
    if binding != page.binding or (previous is not None and previous.page != page):
        _fail()
    requests = inline_ack_material(page, requested_ids)
    a = _object(payload, {"accepted", "ackedMessageIds", "completionProofs", "pageCompleteProofId", "stateVersion", "coverage"})
    if not _bool(a["accepted"]) or _array(a["ackedMessageIds"], 200) != [request["messageId"] for request in requests]:
        _fail()
    for message in a["ackedMessageIds"]:
        _int(message, 1)
    known: dict[int, ReceivedFact] = {}
    prior_facts = [] if previous is None else list(previous.received_facts)
    for received in prior_facts + _items(known_facts, 200):
        if not isinstance(received, ReceivedFact) or received.binding != binding or received.fact != page.fact(received.fact.message_id):
            _fail()
        prior = known.get(received.fact.message_id)
        if prior is not None and prior != received:
            _fail("source_changed")
        known[received.fact.message_id] = received
    received_facts: list[ReceivedFact] = []; seen: set[int] = set(); proof_ids: set[str] = set()
    for proof in _array(a["completionProofs"], 200):
        proof = _object(proof, {"messageId", "contentRevision", "completionProofId"})
        message, completion = _int(proof["messageId"], 1), _id(proof["completionProofId"])
        fact = page.fact(message)
        if message in seen or completion in proof_ids or _int(proof["contentRevision"], 1) != fact.content_revision:
            _fail()
        seen.add(message); proof_ids.add(completion)
        prior = known.get(message)
        if prior is not None and prior.completion_proof_id != completion:
            _fail("source_changed")
        data = fact.body if fact.body is not None else None if prior is None else prior.body
        if data is None:
            _fail("pending_body_unfinished")
        received_facts.append(ReceivedFact(binding, fact, data, completion))
    if not set(requested_ids).issubset(seen) or not set(known).issubset(seen):
        _fail()
    complete = _id(a["pageCompleteProofId"], nullable=True)
    if (complete is not None) != (len(seen) == len(page.facts)):
        _fail()  # This proves only this issued page, never scan/full-history completion.
    state = _int(a["stateVersion"], 1)
    if previous is not None and (state < previous.state_version or (previous.page_complete_proof_id is not None and complete != previous.page_complete_proof_id)):
        _fail("source_changed")
    return InlineReceipt(page, tuple(received_facts), complete, state, _coverage(a["coverage"], binding))


@dataclass(frozen=True)
class BodyAssembly:
    page: PageEvidence
    fact: RawFact
    data: bytes
    last_start: int
    last_end: int
    last_receipt_id: str
    last_content_sha256: str
    last_part_fingerprint: str
    request_cursor: str | None
    request_max_bytes: int
    next_part_cursor: str | None
    acked_through: int
    last_ack_fingerprint: str | None = None
    completion_proof_id: str | None = None
    resume_cursor_after_body: str | None = None

    def __post_init__(self) -> None:
        if not isinstance(self.page, PageEvidence) or self.page.pending_message_id != self.fact.message_id or self.page.fact(self.fact.message_id) != self.fact:
            _fail()
        _int(self.last_start); _int(self.last_end, self.last_start + 1, self.fact.total_bytes)
        _id(self.last_receipt_id); _hash(self.last_content_sha256); _hash(self.last_part_fingerprint)
        _id(self.request_cursor, nullable=True); _id(self.next_part_cursor, nullable=True); _int(self.request_max_bytes, 1, 4096)
        if type(self.data) is not bytes or len(self.data) != self.last_end or _sha(self.data[self.last_start:self.last_end]) != self.last_content_sha256:
            _fail("source_changed")
        try:
            self.data.decode("utf-8"); self.data[self.last_start:self.last_end].decode("utf-8")
        except UnicodeError:
            _fail()
        final = self.last_end == self.fact.total_bytes
        if (self.next_part_cursor is None) != final or self.acked_through not in (self.last_start, self.last_end):
            _fail()
        _int(self.acked_through)
        acked = self.acked_through == self.last_end
        if (self.last_ack_fingerprint is not None) != acked or (self.completion_proof_id is not None) != (final and acked):
            _fail()
        if self.last_ack_fingerprint is not None:
            _hash(self.last_ack_fingerprint)
        _id(self.completion_proof_id, nullable=True); _id(self.resume_cursor_after_body, nullable=True)
        if final and _sha(self.data) != self.fact.body_sha256:
            _fail("source_changed")
        if self.resume_cursor_after_body is not None and (not final or not acked or not self.page.has_more_messages):
            _fail()

    def received_fact(self) -> ReceivedFact:
        if self.completion_proof_id is None or self.acked_through != self.fact.total_bytes:
            _fail("pending_body_unfinished")
        return ReceivedFact(self.page.binding, self.fact, self.data, self.completion_proof_id)


def consume_part(page: PageEvidence, payload: Mapping[str, Any], *, binding: ReadBinding, cursor: str | None,
                 max_part_bytes: int, max_body_bytes: int, assembly: BodyAssembly | None = None) -> BodyAssembly:
    if binding != page.binding or page.pending_message_id is None:
        _fail()
    _int(max_part_bytes, 1, 4096); _int(max_body_bytes, 1); _id(cursor, nullable=True)
    p = _object(payload, _PART_KEYS)
    fact = page.fact(page.pending_message_id)
    for key, expected in (("readerId", binding.reader_id), ("pageRequestId", binding.page_request_id), ("snapshotId", binding.snapshot_id),
                          ("snapshotSeq", binding.snapshot_seq), ("messageId", fact.message_id), ("chatId", fact.chat_id),
                          ("contentRevision", fact.content_revision), ("sha256", fact.body_sha256), ("totalBytes", fact.total_bytes)):
        if p[key] != expected or (type(expected) is int and type(p[key]) is not int):
            _fail("source_changed")
    if fact.total_bytes > max_body_bytes:
        _fail("payload_too_large")
    start, end = _int(p["startByte"]), _int(p["endByte"], 1, fact.total_bytes)
    data = _text(p["content"], _LONG_MAX).encode("utf-8")
    if end <= start or _int(p["partBytes"], 1, max_part_bytes) != len(data) or len(data) != end - start:
        _fail()
    sha, receipt, next_cursor = _hash(p["contentSha256"]), _id(p["receiptId"]), _id(p["nextPartCursor"], nullable=True)
    if sha != _sha(data) or _bool(p["complete"]) != (end == fact.total_bytes) or (next_cursor is None) != (end == fact.total_bytes):
        _fail()
    if next_cursor is not None and next_cursor == cursor:
        _fail()
    fingerprint = _fingerprint(p)
    if assembly is not None:
        if assembly.page != page or assembly.fact != fact or len(assembly.data) != assembly.last_end:
            _fail("source_changed")
        if fingerprint == assembly.last_part_fingerprint:
            if cursor != assembly.request_cursor or max_part_bytes != assembly.request_max_bytes:
                _fail()
            return assembly  # Immutable retry; no second append, ACK or usage.
        if (assembly.completion_proof_id is not None or assembly.last_ack_fingerprint is None
                or assembly.acked_through != assembly.last_end or start != assembly.acked_through or cursor != assembly.next_part_cursor):
            _fail("pending_body_unfinished")
        assembled = assembly.data + data
    else:
        if start != 0 or cursor is not None:
            _fail()
        assembled = data
    if len(assembled) != end or (end == fact.total_bytes and _sha(assembled) != fact.body_sha256):
        _fail("source_changed")
    return BodyAssembly(page, fact, assembled, start, end, receipt, sha, fingerprint, cursor, max_part_bytes, next_cursor, start)


def body_ack_material(assembly: BodyAssembly) -> dict[str, Any]:
    result = dict(receiptId=assembly.last_receipt_id, startByte=assembly.last_start, endByte=assembly.last_end,
                  partBytes=assembly.last_end - assembly.last_start, contentSha256=assembly.last_content_sha256)
    if assembly.last_end == assembly.fact.total_bytes:
        if len(assembly.data) != assembly.fact.total_bytes or _sha(assembly.data) != assembly.fact.body_sha256:
            _fail("source_changed")
        result["assembledBodySha256"] = assembly.fact.body_sha256
    return result


def consume_read_state(payload: Mapping[str, Any], *, binding: ReadBinding, page: PageEvidence) -> dict[str, Any]:
    """Correlate durable read-state after page/body ACKs with this page."""
    state = _object(payload, {"phase", "pendingBodyPart", "ackedThroughByte", "pageRequestId",
                              "completionProofId", "resumeCursorAfterBody", "stateVersion"})
    if (_text(state["phase"], 32) != "body_complete" or state["pendingBodyPart"] is not None
            or _int(state["ackedThroughByte"]) < 0 or state["pageRequestId"] != binding.page_request_id
            or _id(state["completionProofId"]) is None or _int(state["stateVersion"], 1) < 1):
        _fail("source_changed")
    cursor = _id(state["resumeCursorAfterBody"], nullable=True)
    if page.pending_message_id is None:
        if cursor != page.next_page_cursor:
            _fail("source_changed")
    elif page.has_more_messages != (cursor is not None):
        _fail("source_changed")
    return state


def build_history_closure(entries: Sequence[tuple[ReadBinding, Sequence[PageEvidence], Sequence[Mapping[str, Any]]]], *,
                          expected_chat_ids: Sequence[int] | None = None) -> dict[str, Any]:
    """Build a witness from every consumed page and its durable post-ACK state.

    This is not authority: Java reopens the page/read-state receipts and current
    source guards before accepting it. It never grants access or writes facts.
    """
    chats: list[dict[str, Any]] = []
    seen_chats: set[int] = set()
    for binding, pages, states in sorted(entries, key=lambda item: item[0].chat_id):
        if (not isinstance(binding, ReadBinding) or binding.chat_id in seen_chats or not pages
                or len(pages) != len(states)):
            _fail("source_changed")
        seen_chats.add(binding.chat_id)
        page_items: list[dict[str, Any]] = []
        cursor: str | None = None
        page_ids: set[str] = set()
        for index, (page, raw_state) in enumerate(zip(pages, states)):
            if (not isinstance(page, PageEvidence) or page.binding.namespace() != binding.namespace()
                    or page.binding.request_cursor != cursor or page.binding.chat_id != binding.chat_id):
                _fail("source_changed")
            state = _object(raw_state, {"phase", "pendingBodyPart", "ackedThroughByte", "pageRequestId",
                                        "completionProofId", "resumeCursorAfterBody", "stateVersion"})
            if (state["phase"] != "body_complete" or state["pendingBodyPart"] is not None
                    or state["pageRequestId"] != page.binding.page_request_id
                    or _id(state["completionProofId"]) is None or page.binding.page_request_id in page_ids):
                _fail("source_changed")
            page_ids.add(page.binding.page_request_id)
            effective_next = _id(state["resumeCursorAfterBody"], nullable=True)
            if page.pending_message_id is None:
                if effective_next != page.next_page_cursor:
                    _fail("source_changed")
            elif page.has_more_messages != (effective_next is not None):
                _fail("source_changed")
            if page.has_more_messages != (effective_next is not None) or (index + 1 < len(pages)) != (effective_next is not None):
                _fail("source_changed")
            refs = [fact.source_ref().to_dict() for fact in page.facts]
            page_items.append({"pageRequestId": page.binding.page_request_id, "requestCursor": cursor,
                "nextPageCursor": effective_next, "pageCompleteProofId": state["completionProofId"],
                "limit": page.binding.limit, "maxResultBytes": page.binding.max_result_bytes,
                "sourceRefsCount": len(refs), "sourceRefsHash": jcs_sha256(refs),
                "hasMoreMessages": page.has_more_messages})
            cursor = effective_next
        if pages[-1].has_more_messages or cursor is not None:
            _fail("source_changed")
        final = _object(states[-1], {"phase", "pendingBodyPart", "ackedThroughByte", "pageRequestId",
                                     "completionProofId", "resumeCursorAfterBody", "stateVersion"})
        read_state = {"phase": final["phase"], "pageRequestId": final["pageRequestId"],
                      "completionProofId": final["completionProofId"],
                      "resumeCursorAfterBody": final["resumeCursorAfterBody"],
                      "stateVersion": _int(final["stateVersion"], 1)}
        chats.append({"chatId": binding.chat_id, "snapshotId": binding.snapshot_id,
            "snapshotSeq": binding.snapshot_seq, "watermark": binding.watermark,
            "appendVersion": binding.append_version, "mutationVersion": binding.mutation_version,
            "readerId": binding.reader_id, "pages": page_items, "terminal": True,
            "terminalCursor": None, "readState": read_state})
    if not chats or expected_chat_ids is not None:
        expected = sorted(_int(chat, 1) for chat in (() if expected_chat_ids is None else expected_chat_ids))
        if not chats or [chat["chatId"] for chat in chats] != expected:
            _fail("source_changed")
    first = entries[0][0]
    root = {"version": 1, "actorUserId": first.actor_user_id, "sessionId": first.session_id,
            "runId": first.run_id, "manifestId": first.manifest_id,
            "authorizationPartitionHash": first.authorization_partition_hash, "chats": chats}
    for item, _, _ in entries:
        if (item.actor_user_id, item.session_id, item.run_id, item.manifest_id,
                item.authorization_partition_hash) != (root["actorUserId"], root["sessionId"], root["runId"],
                root["manifestId"], root["authorizationPartitionHash"]):
            _fail("source_changed")
    root["closureHash"] = jcs_sha256(root)
    return root
def consume_body_ack(assembly: BodyAssembly, payload: Mapping[str, Any], *, binding: ReadBinding, receipt_id: str) -> BodyAssembly:
    if binding != assembly.page.binding or _id(receipt_id) != assembly.last_receipt_id:
        _fail()
    body_ack_material(assembly)
    a = _object(payload, {"accepted", "ackedThroughByte", "bodyComplete", "completionProofId", "resumeCursorAfterBody", "hasMoreMessages"})
    final = assembly.last_end == assembly.fact.total_bytes
    completion = _id(a["completionProofId"], nullable=True); cursor = _id(a["resumeCursorAfterBody"], nullable=True)
    if (not _bool(a["accepted"]) or _int(a["ackedThroughByte"]) != assembly.last_end or _bool(a["bodyComplete"]) != final
            or (completion is not None) != final or _bool(a["hasMoreMessages"]) != assembly.page.has_more_messages
            or (cursor is not None and (not final or not assembly.page.has_more_messages))):
        _fail()
    fingerprint = _fingerprint(a)
    if assembly.last_ack_fingerprint is not None and assembly.last_ack_fingerprint != fingerprint:
        _fail("source_changed")
    # A null resume cursor may mean other inline messages remain unacked. Do not
    # infer page/history completion, advance a read watermark or create a cursor.
    return replace(assembly, acked_through=assembly.last_end, last_ack_fingerprint=fingerprint,
                   completion_proof_id=completion, resume_cursor_after_body=cursor)


@dataclass(frozen=True)
class InputIngredients:
    """Owned Java/T3 material supplied by a future adapter, not model-selected defaults.

    task is TaskSemanticMapper.Mapped.task; budget is the existing exact 17-key
    semantic projection of the captured Java budget material. No secrets/usage.
    Parent triples come from verified parent receipts; full bindings remain in
    proof hashes, not semantic parent frames. Runtime authentication is not here.
    """
    task: Mapping[str, Any]
    user_task_text: str
    prompt_text: str
    skills: Sequence[Mapping[str, Any]]
    unit_kind: str
    unit_role: str
    unit_route_hash: str
    effective_scope_identity: Mapping[str, Any]
    parent_result_bindings: Sequence[Mapping[str, Any]]
    parent_semantics: Sequence[Mapping[str, Any]]
    model_settings: Mapping[str, Any]
    tool_schemas: Sequence[Mapping[str, Any]]
    tool_schema_hash: str
    model_settings_hash: str
    semantic_budget_binding: Mapping[str, Any]
    actual_output_limit: int
    source_binding: ReadBinding | None


def render_system_text(prompt: str, skills: Sequence[Mapping[str, Any]]) -> str:
    prompt = _text(prompt, 65536, "task_params_mismatch")
    values = _items(skills, 32); validated = []; previous: tuple[str, int] | None = None
    for skill in values:
        s = _object(skill, {"skillId", "version", "text", "textSha256"})
        position = (_id(s["skillId"]), _int(s["version"], 1))
        text = _text(s["text"], 32768, "task_params_mismatch")
        if _hash(s["textSha256"]) != _sha(text.encode("utf-8")) or (previous is not None and position <= previous):
            _fail("task_params_mismatch")
        previous = position; validated.append(s)
    try:
        return prompt + "\nWB_SKILLS_V1\n" + jcs_text(validated)
    except (TypeError, ValueError, OverflowError) as error:
        raise SourceEvidenceError("task_params_mismatch") from error


def render_piece_instruction(task: Mapping[str, Any], unit_kind: str, unit_role: str,
                             raw_sources: Sequence[Mapping[str, Any]], parent_semantics: Sequence[Mapping[str, Any]], output: int) -> str:
    task = _object(task, {"userTaskSha256", "goal", "params"})
    sources = [parse_source_ref(source).to_dict() for source in _items(raw_sources, 64)]
    parents = [_object(parent, {"outputSchemaVersion", "semanticPayloadSha256", "stableSourceRefsHash"}) for parent in _items(parent_semantics, 8)]
    descriptor = dict(unitKind=unit_kind, unitRole=unit_role, orderedSources=sources,
                      orderedParents=parents, actualOutputLimit=_int(output, 1, (1 << 31) - 1))
    try:
        return "WB_TASK_V2\n" + jcs_text(task) + "\nWB_UNIT_V2\n" + jcs_text(descriptor)
    except (TypeError, ValueError, OverflowError) as error:
        raise SourceEvidenceError("input_proof_mismatch") from error


def _scope(value: Any) -> dict[str, Any]:
    scope = _object(value, {"chatIds", "contactUserIds", "fromInclusiveMs", "toExclusiveMs", "timeZone", "visibilityPolicyVersion"})
    for name in ("chatIds", "contactUserIds"):
        ids = _array(scope[name], 8)
        for item in ids:
            _int(item, 1)
        if ids != sorted(set(ids)):
            _fail("input_scope_denied")
    for name in ("fromInclusiveMs", "toExclusiveMs"):
        if scope[name] is not None:
            _int(scope[name], -_LONG_MAX - 1)
    if scope["fromInclusiveMs"] is not None and scope["toExclusiveMs"] is not None and scope["fromInclusiveMs"] >= scope["toExclusiveMs"]:
        _fail("input_scope_denied")
    _zone(scope["timeZone"]); _text(scope["visibilityPolicyVersion"], 64, nonblank=True)
    return scope


def _within(child: Mapping[str, Any], parent: Mapping[str, Any]) -> bool:
    return (set(child["chatIds"]).issubset(parent["chatIds"]) and set(child["contactUserIds"]).issubset(parent["contactUserIds"])
            and child["visibilityPolicyVersion"] == parent["visibilityPolicyVersion"]
            and (parent["fromInclusiveMs"] is None or child["fromInclusiveMs"] is not None and child["fromInclusiveMs"] >= parent["fromInclusiveMs"])
            and (parent["toExclusiveMs"] is None or child["toExclusiveMs"] is not None and child["toExclusiveMs"] <= parent["toExclusiveMs"]))


def _task(value: Any, user_text: str, raw_count: int, parents: list[dict[str, Any]], scope: dict[str, Any]) -> dict[str, Any]:
    task = _object(value, {"userTaskSha256", "goal", "params"})
    if _hash(task["userTaskSha256"]) != _sha(_text(user_text, _LONG_MAX).encode("utf-8")):
        _fail("task_params_mismatch")
    _text(task["goal"], 8192)
    params = _object(task["params"], {"paramsSchemaVersion", "operationType", "goals", "historyMode", "mediaPolicy", "options", "language",
                                      "nodeRole", "readScope", "inputRoutes", "unitRoutes"})
    if params["paramsSchemaVersion"] != "wb-task-params-v2" or params["mediaPolicy"] != "metadata_only" or _scope(params["readScope"]) != scope:
        _fail("task_params_mismatch")
    for field in ("operationType", "historyMode", "language", "nodeRole"):
        _text(params[field], 128, nonblank=True)
    for goal in _array(params["goals"], 4):
        _text(goal, 32, nonblank=True)
    option_keys = {"visibility", "maxOutputTokens", "temperature", "maxIterations", "collaborationEnabled", "webSearchEnabled"}
    if isinstance(params["options"], dict) and "reasoningEffort" in params["options"]:
        option_keys.add("reasoningEffort")
        if params["options"]["reasoningEffort"] not in ("none", "minimal", "low", "medium", "high", "xhigh", "max"):
            _fail()
    options = _object(params["options"], option_keys)
    if options["visibility"] not in ("PRIVATE_ONLY", "PUBLISH_TO_CHAT"):
        _fail()
    if options["maxOutputTokens"] is not None:
        _int(options["maxOutputTokens"], 1, (1 << 31) - 1)
    temperature = options["temperature"]
    if temperature is not None and (type(temperature) not in (int, float) or not math.isfinite(temperature) or not 0 <= temperature <= 2):
        _fail()
    _int(options["maxIterations"], 1, 32); _bool(options["collaborationEnabled"]); _bool(options["webSearchEnabled"])
    routes = _array(params["inputRoutes"], 32)
    parent_index = 0
    for route in routes:
        if not isinstance(route, Mapping):
            _fail()
        kind = route.get("kind")
        if kind == "corpus":
            child = _scope(_object(route, {"kind", "readScope"})["readScope"])
            if not _within(child, scope):
                _fail("input_scope_denied")
        elif kind == "user_task":
            if _object(route, {"kind", "taskSha256"})["taskSha256"] != task["userTaskSha256"]:
                _fail("task_params_mismatch")
        elif kind == "node_result":
            r = _object(route, {"kind", "bindingIndex", "outputSchemaVersion"})
            _int(r["bindingIndex"], parent_index, parent_index); _text(r["outputSchemaVersion"], 32)
            parent_index += 1
        else:
            _fail("unknown_field")
    expected = [dict(kind="raw_fact", sourceIndex=i) for i in range(raw_count)]
    expected += [dict(kind="summary_parent", bindingIndex=i, outputSchemaVersion=parent["outputSchemaVersion"]) for i, parent in enumerate(parents)]
    if _array(params["unitRoutes"], 72) != expected:
        _fail("task_params_mismatch")
    task["params"] = params
    return task


def _parents(ingredients: InputIngredients) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    parents, bindings = [], []
    for p in _items(ingredients.parent_semantics, 8):
        p = _object(p, {"outputSchemaVersion", "semanticPayloadSha256", "stableSourceRefsHash"})
        _text(p["outputSchemaVersion"], 32, nonblank=True); _hash(p["semanticPayloadSha256"]); _hash(p["stableSourceRefsHash"])
        parents.append(p)
    for index, b in enumerate(_items(ingredients.parent_result_bindings, 8)):
        b = _object(b, {"bindingIndex", "edgeKind", "logicalInputRefIndex", "producerNodeId", "producerSummaryNodeId", "producerUnitRouteHash", "resultRef", "receiptDigest"})
        _int(b["bindingIndex"], index, index); _id(b["producerNodeId"]); _id(b["producerSummaryNodeId"])
        _hash(b["producerUnitRouteHash"]); _hash(b["receiptDigest"])
        if b["edgeKind"] == "internal_unit":
            if b["logicalInputRefIndex"] is not None:
                _fail()
        elif b["edgeKind"] == "logical_result":
            _int(b["logicalInputRefIndex"])
        else:
            _fail()
        ref = _object(b["resultRef"], {"refVersion", "refKind", "ledgerOwnerId", "resultId"})
        if _int(ref["refVersion"], 1, 1) != 1 or ref["refKind"] != "run_summary":
            _fail()
        _id(ref["ledgerOwnerId"]); _id(ref["resultId"]); bindings.append(b)
    if len(parents) != len(bindings):
        _fail("input_proof_mismatch")
    return parents, bindings


@dataclass(frozen=True)
class InputMaterial:
    frame_json: bytes
    proof_json: bytes
    source_members_json: bytes
    parent_bindings_json: bytes
    reader_id: str | None
    ordered_contents: tuple[str, ...]
    completion_proof_ids: tuple[str, ...]
    source_namespaces: tuple[ReadBinding, ...]
    system_text: str
    piece_instruction: str

    @property
    def frame(self) -> dict[str, Any]:
        return json.loads(self.frame_json)

    @property
    def proof(self) -> dict[str, Any]:
        return json.loads(self.proof_json)

    def verification_fields(self) -> dict[str, Any]:
        # A field subset for the actual adapter. It must still supply Java-owned
        # unit IDs, current caller/envelope and real approved StepContext, not invent them.
        return dict(inputSemanticProof=self.proof, sourceMembers=json.loads(self.source_members_json),
                    readerId=self.reader_id, parentResultBindings=json.loads(self.parent_bindings_json))


def _build_input_material(raw_bindings: Sequence[Mapping[str, Any]], received_facts: Sequence[ReceivedFact], ingredients: InputIngredients) -> InputMaterial:
    """Produce the exact Java frame/proof from owned material and fully received raw facts.

    No requested typed/version bool: raw AGENT selects v4/v3; USER-only and
    parent-only select v3/v2. Required raw sources are never dropped or previewed.
    """
    raw, sources = _items(raw_bindings, 64), []
    if ingredients.unit_kind not in ("piece", "block", "root") or ingredients.unit_role not in ("piece", "merge", "catalog_terminal", "logical_terminal"):
        _fail("task_params_mismatch")
    if raw and ingredients.unit_kind != "piece":
        _fail("input_proof_mismatch")
    if bool(raw) != (ingredients.source_binding is not None):
        _fail("input_proof_mismatch")
    parents, parent_bindings = _parents(ingredients); scope = _scope(ingredients.effective_scope_identity)
    task = _task(ingredients.task, ingredients.user_task_text, len(raw), parents, scope)
    route = _hash(ingredients.unit_route_hash, "input_proof_mismatch")
    output = _int(ingredients.actual_output_limit, 1, (1 << 31) - 1)
    settings = _object(ingredients.model_settings, {"temperature"})
    temperature = settings["temperature"]
    if type(temperature) not in (int, float) or not math.isfinite(temperature) or not 0 <= temperature <= 2:
        _fail("task_params_mismatch")
    tools = copy.deepcopy(_items(ingredients.tool_schemas, 3))
    if tools:
        expected_tools = [dict(name=name, kind="workbench_mcp_read") for name in ("get_chat_coverage", "get_chat_history_page", "get_chat_message_part")]
        for tool in tools:
            _object(tool, {"name", "kind"})
        if tools != expected_tools:
            _fail("task_params_mismatch")
    if raw and not tools:
        _fail("task_params_mismatch")
    system = render_system_text(ingredients.prompt_text, ingredients.skills)
    fixed_task = copy.deepcopy(task); fixed_task["params"].pop("unitRoutes")
    fixed_messages = [dict(role="system", content=system), dict(role="user", content="WB_TASK_V2\n" + jcs_text(fixed_task))]
    try:
        budget_hash = semantic_budget_hash(ingredients.semantic_budget_binding)
        if (jcs_sha256(tools) != _hash(ingredients.tool_schema_hash) or fixed_frame_digest(fixed_messages, tools) != ingredients.semantic_budget_binding["fixedFrameDigest"]
                or jcs_sha256(dict(schemaVersion="wb-model-settings-budget-v1", modelSettings=settings, semanticBudgetHash=budget_hash)) != _hash(ingredients.model_settings_hash)):
            _fail("task_params_mismatch")
    except (TypeError, ValueError, OverflowError) as error:
        raise SourceEvidenceError("task_params_mismatch") from error
    maximum = task["params"]["options"]["maxOutputTokens"]
    if output > ingredients.semantic_budget_binding["reservedOutputTokens"] or (maximum is not None and output > maximum):
        _fail("input_proof_mismatch")
    by_source: dict[tuple[Any, ...], ReceivedFact] = {}
    for received in _items(received_facts, 200):
        if not isinstance(received, ReceivedFact):
            _fail()
        if ingredients.source_binding is not None and received.binding.namespace() != ingredients.source_binding.namespace():
            _fail("input_scope_denied")
        fact = received.fact; key = (fact.chat_id, fact.message_id, fact.content_revision, fact.body_sha256)
        if key in by_source and by_source[key] != received:
            _fail("source_changed")
        by_source[key] = received
    hydrated: list[tuple[int, SourceRef, ReceivedFact, bytes]] = []
    for index, binding in enumerate(raw):
        binding = _object(binding, {"sourceIndex", "logicalInputRefIndex", "source"})
        _int(binding["sourceIndex"], index, index); _int(binding["logicalInputRefIndex"], 0, len(task["params"]["inputRoutes"]) - 1)
        logical = task["params"]["inputRoutes"][binding["logicalInputRefIndex"]]
        ref = parse_source_ref(binding["source"])
        received = by_source.get((ref.chat_id, ref.message_id, ref.content_revision, ref.body_sha256))
        if received is None:
            _fail("pending_body_unfinished")
        if (logical["kind"] != "corpus" or ref.chat_id not in logical["readScope"]["chatIds"] or ref.chat_id not in scope["chatIds"]
                or (scope["fromInclusiveMs"] is not None and received.fact.timestamp_ms < scope["fromInclusiveMs"])
                or (scope["toExclusiveMs"] is not None and received.fact.timestamp_ms >= scope["toExclusiveMs"])
                or (logical["readScope"]["fromInclusiveMs"] is not None and received.fact.timestamp_ms < logical["readScope"]["fromInclusiveMs"])
                or (logical["readScope"]["toExclusiveMs"] is not None and received.fact.timestamp_ms >= logical["readScope"]["toExclusiveMs"])):
            _fail("input_scope_denied")
        data = received.slice(ref); sources.append(ref.to_dict()); hydrated.append((index, ref, received, data))
    typed = any(entry[2].fact.author_type == "AGENT" for entry in hydrated)
    hydrated.sort(key=lambda e: (e[2].fact.timestamp_ms, e[1].chat_id, e[1].message_id, e[1].start_byte, e[1].end_byte))
    ordered, contents, indexes, completions, namespaces = [], [], [], [], []
    for index, ref, received, data in hydrated:
        fact = received.fact
        if ((fact.author_type == "USER" and (type(fact.sender_id) is not int or fact.sender_id < 1 or fact.author_id != str(fact.sender_id)))
                or (fact.author_type == "AGENT" and (fact.sender_id is not None or fact.sender_name is not None or not _ACTOR_ID.fullmatch(fact.author_id)
                                                     or fact.author_display_name is None or _java_blank(fact.author_display_name)))
                or fact.author_type not in ("USER", "AGENT")):
            _fail("source_changed")
        f = ref.to_dict(); f.update(contentSha256=_sha(data), senderId=fact.sender_id, timestampMs=fact.timestamp_ms,
                                    senderNameSha256=_sha((fact.sender_name or "").encode("utf-8")))
        if typed:
            f.update(author=dict(type=fact.author_type, id=fact.author_id), authorDisplayNameSha256=_sha((fact.author_display_name or "").encode("utf-8")))
        ordered.append(f); contents.append(data.decode("utf-8")); indexes.append(index); completions.append(received.completion_proof_id); namespaces.append(received.binding)
    instruction = render_piece_instruction(task, ingredients.unit_kind, ingredients.unit_role, sources, parents, output)
    frame = dict(frameSchemaVersion="wb-input-frame-v3" if typed else "wb-input-frame-v2", unitKind=ingredients.unit_kind, unitRole=ingredients.unit_role,
                 task=task, systemPromptSha256=_sha(system.encode("utf-8")), pieceInstructionSha256=_sha(instruction.encode("utf-8")), orderedFacts=ordered,
                 orderedParentSummaries=parents, toolSchemaHash=ingredients.tool_schema_hash, modelSettings=settings, actualOutputLimit=output,
                 effectiveScopeIdentity=scope, mediaPolicy=task["params"]["mediaPolicy"], language=task["params"]["language"])
    try:
        proof = dict(proofSchemaVersion="wb-input-proof-v4" if typed else "wb-input-proof-v3", unitRouteHash=route,
                     unitParentBindingsHash=jcs_sha256(parent_bindings), safeTaskParams=task["params"], userTaskSha256=task["userTaskSha256"],
                     goalAndParamsHash=jcs_sha256(dict(goal=task["goal"], params=task["params"])), systemPromptSha256=frame["systemPromptSha256"],
                     pieceInstructionVersion="wb-piece-render-v2", pieceInstructionSha256=frame["pieceInstructionSha256"], toolSchemaHash=ingredients.tool_schema_hash,
                     modelSettingsHash=ingredients.model_settings_hash, actualOutputLimit=output, orderedSourceIndexes=indexes,
                     orderedParents=[dict(**parent, bindingIndex=i) for i, parent in enumerate(parents)], modelInputSemanticHash=jcs_sha256(frame))
        return InputMaterial(jcs_bytes(frame), jcs_bytes(proof), jcs_bytes(sources), jcs_bytes(parent_bindings),
                             None if ingredients.source_binding is None else ingredients.source_binding.reader_id, tuple(contents),
                             tuple(dict.fromkeys(completions)), tuple(namespaces), system, instruction)
    except (TypeError, ValueError, OverflowError) as error:
        raise SourceEvidenceError("input_proof_mismatch") from error


def build_input_material(raw_bindings: Sequence[Mapping[str, Any]], received_facts: Sequence[ReceivedFact], ingredients: InputIngredients) -> InputMaterial:
    """Produce pending-Java-verification material; no version override, dispatch or completion."""
    try:
        return _build_input_material(raw_bindings, received_facts, ingredients)
    except SourceEvidenceError:
        raise
    except (TypeError, ValueError, OverflowError) as error:
        raise SourceEvidenceError("input_proof_mismatch") from error


def verify_input_material(frame: Mapping[str, Any], proof: Mapping[str, Any], *, raw_bindings: Sequence[Mapping[str, Any]],
                          received_facts: Sequence[ReceivedFact], ingredients: InputIngredients) -> InputMaterial:
    """Compare a candidate to a fresh expansion; never trust an upgraded version/hash alone."""
    frame = _object(frame, FRAME_KEYS); proof = _object(proof, PROOF_KEYS)
    current = build_input_material(raw_bindings, received_facts, ingredients)
    try:
        if jcs_bytes(frame) != current.frame_json or jcs_bytes(proof) != current.proof_json:
            _fail("input_proof_mismatch")
    except (TypeError, ValueError, OverflowError) as error:
        raise SourceEvidenceError("input_proof_mismatch") from error
    return current
