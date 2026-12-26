"""Adapt the existing RunStore ledger to T4B's durable CallJournal protocol.

Construct only in trusted service composition, with the current run attempt,
owned Java session and complete secret quarantine. This is NOT an authority:
GuardedExecutor must still reauthorize before lookup/replay, claim, every wire
request, commit and export. No app, settings, database or network is opened here.

Ledger status is the execution receipt. Small identity/audit receipts use the
SAME RunStore.agent_call_commits table; they never supply execution outcomes.
There is no in-memory production journal, takeover or second persistence layer.
Reject invalidates a LOCAL receipt, never a remote read or third-party effect.
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import re
from collections.abc import Mapping
from dataclasses import is_dataclass, replace
from typing import Any, TYPE_CHECKING

from .mcp_security.redaction import SecretRedactor
from .mcp_security.types import (
    CallIdentity, CommittedCall, ExecutionContext, SecurityViolation,
    frozen_json, plain_json, require_id,
)

if TYPE_CHECKING:
    from .checkpoint import McpRunLease, RunStore

_VERSION = 1
_CLAIM_KIND = "mcp_journal_claim_v1"
_AUDIT_KIND = "mcp_journal_audit_v1"
_READ_CLASSES = {"internal_read": "mcp_internal", "external_read": "mcp_external"}
_ENVELOPE_KEYS = {"source", "dataClass", "untrusted", "content", "truncated"}
_EVENT_KEYS = {"runId", "attemptId", "agentId", "callId", "serviceId", "toolId",
               "classification", "status", "code", "dispatchCount", "latencyMs"}
_FAILURE_CODES = frozenset({
    "FORBIDDEN", "AUTHORITY_UNAVAILABLE", "SCOPE_DENIED", "EGRESS_DENIED",
    "SECRET_EGRESS", "BAD_SCHEMA", "BAD_ARGUMENTS", "UNSAFE_ENDPOINT",
    "DNS_DENIED", "REDIRECT_DENIED", "HEADER_DENIED", "PROTOCOL_DENIED",
    "TIMEOUT", "TRANSPORT_ERROR", "REMOTE_ERROR", "JOURNAL_UNAVAILABLE",
    "CALL_CONFLICT", "CANCELLED",
})
_STORE_METHODS = ("mcp_lookup", "mcp_claim", "mcp_finish", "mcp_reject")


def _canonical(value: Any) -> str:
    text = json.dumps(plain_json(frozen_json(value)), sort_keys=True,
                      separators=(",", ":"), ensure_ascii=True, allow_nan=False)
    if len(text.encode("utf-8")) > 512 * 1024:
        raise SecurityViolation("JOURNAL_UNAVAILABLE")
    return text


def _hash(value: Any) -> str:
    return hashlib.sha256(_canonical(value).encode("utf-8")).hexdigest()


class CheckpointCallJournal:
    """One owned run attempt, backed exclusively by the supplied live RunStore.

    IDs, scope_key and the immutable lease come from trusted producer composition.
    A producer registers once, pins the returned server epoch, and resumes only
    by explicit old-epoch/old-attempt CAS. This adapter never accepts latest by
    runId. The store checks that pin inside every ledger/receipt transaction.
    """

    def __init__(self, store: RunStore, *, context: ExecutionContext,
                 session_id: str, redactor: SecretRedactor,
                 lease: McpRunLease | None = None) -> None:
        if (not isinstance(context, ExecutionContext) or lease is None
                or not isinstance(redactor, SecretRedactor) or not redactor.configured
                or any(not callable(getattr(store, name, None)) for name in _STORE_METHODS)):
            raise SecurityViolation("AUTHORITY_UNAVAILABLE")
        require_id(session_id)
        thread_id = f"u{context.principal.user_id}:{context.run_id}"
        if (not is_dataclass(lease) or not getattr(lease.__dataclass_params__, "frozen", False)
                or type(getattr(lease, "epoch", None)) is not int or not 1 <= lease.epoch < 2**63
                or type(getattr(lease, "expires_at", None)) is not int
                or not 1 <= lease.expires_at < 2**63
                or type(getattr(lease, "actor_user_id", None)) is not int
                or lease.actor_user_id != context.principal.user_id
                or getattr(lease, "thread_id", None) != thread_id
                or getattr(lease, "run_id", None) != context.run_id
                or getattr(lease, "session_id", None) != session_id
                or getattr(lease, "attempt_id", None) != context.attempt_id
                or getattr(lease, "scope_key", None) != context.scope_key
                or getattr(lease, "agent_id", None) != context.agent_id):
            raise SecurityViolation("CALL_CONFLICT")
        self._store = store
        self._context = context
        self._session_id = session_id
        self._thread_id = thread_id
        self._lease = lease
        self._redactor = redactor
        self._safe_metadata(self._binding())

    def __repr__(self) -> str:
        return "CheckpointCallJournal(<bound durable run>)"

    def _binding(self) -> dict[str, Any]:
        c = self._context
        return {"actorUserId": c.principal.user_id, "sessionId": self._session_id,
                "runId": c.run_id, "agentId": c.agent_id, "attemptId": c.attempt_id,
                "scopeKey": c.scope_key, "leaseEpoch": self._lease.epoch,
                "leaseExpiry": self._lease.expires_at}

    def _check_context(self, context: ExecutionContext) -> None:
        if not isinstance(context, ExecutionContext) or context != self._context:
            raise SecurityViolation("CALL_CONFLICT")

    def _identity(self, identity: CallIdentity) -> dict[str, Any]:
        if not isinstance(identity, CallIdentity):
            raise SecurityViolation("CALL_CONFLICT")
        self._check_context(identity.context)
        value = {**self._binding(), "callId": identity.call_id,
                 "serviceId": identity.key.service_id, "toolId": identity.key.tool_id,
                 "serviceVersion": identity.service_version,
                 "schemaVersion": identity.schema_version,
                 "argumentDigest": identity.argument_digest}
        self._safe_metadata(value)
        return value

    @staticmethod
    def _fingerprint(identity: Mapping[str, Any]) -> str:
        # A completed authorized read may be reused by a new attempt, never by
        # a different actor/session/run/agent/scope/config/schema/argument set.
        return _hash({"version": _VERSION, "identity": {
            k: v for k, v in identity.items() if k != "attemptId"}})

    def _receipt_key(self, call_id: str) -> str:
        require_id(call_id)
        binding = {k: v for k, v in self._binding().items() if k != "attemptId"}
        return _hash({"version": _VERSION, "binding": binding, "callId": call_id})

    def _safe_metadata(self, value: Mapping[str, Any]) -> None:
        if self._redactor.scrub(value) != plain_json(value):
            raise SecurityViolation("SECRET_EGRESS")
        _canonical(value)

    def _checked_identity_value(self, value: Any) -> dict[str, Any]:
        keys = set(self._binding()) | {"callId", "serviceId", "toolId", "serviceVersion",
                                      "schemaVersion", "argumentDigest"}
        if (not isinstance(value, dict) or set(value) != keys
                or type(value.get("actorUserId")) is not int or value["actorUserId"] <= 0
                or type(value.get("serviceVersion")) is not int or value["serviceVersion"] < 1
                or type(value.get("argumentDigest")) is not str
                or not re.fullmatch(r"[0-9a-f]{64}", value["argumentDigest"])):
            raise SecurityViolation("CALL_CONFLICT")
        for key in ("leaseEpoch", "leaseExpiry"):
            if type(value.get(key)) is not int or not 1 <= value[key] < 2**63:
                raise SecurityViolation("CALL_CONFLICT")
        for key in keys - {"actorUserId", "serviceVersion", "argumentDigest", "leaseEpoch", "leaseExpiry"}:
            require_id(value[key])
        self._safe_metadata(value)
        return value

    async def _stored(self, method: str, *args, **kwargs):
        code = "JOURNAL_UNAVAILABLE"
        try:
            return await getattr(self._store, method)(*args, **kwargs)
        except asyncio.CancelledError:
            raise  # Cancellation is not a store miss or permission to replay.
        except SecurityViolation as error:
            if error.code in {"CALL_CONFLICT", "TIMEOUT", "JOURNAL_UNAVAILABLE"}:
                code = error.code
        except Exception:
            pass
        # Copy only an allowlisted code, never a raw exception/cause/context.
        raise SecurityViolation(code)

    async def _state(self, call_id: str, fingerprint: str) -> dict[str, Any]:
        row = await self._stored("mcp_lookup", self._lease, call_id, fingerprint)
        if (not isinstance(row, dict) or type(row.get("status")) is not str
                or row["status"] not in {
                    "absent", "inflight", "unknown", "committed", "failed", "rejected", "conflict"}):
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        return row

    def _event(self, call_id: str, event: Mapping[str, Any], *,
               identity: Mapping[str, Any] | None = None) -> dict[str, Any]:
        if not isinstance(event, Mapping):
            raise SecurityViolation("CALL_CONFLICT")
        expected = {"runId": self._context.run_id, "attemptId": self._context.attempt_id,
                    "agentId": self._context.agent_id, "callId": call_id}
        if identity is not None:
            expected.update(serviceId=identity["serviceId"], toolId=identity["toolId"])
        if any(event.get(k) != v for k, v in expected.items()):
            raise SecurityViolation("CALL_CONFLICT")
        # Deliberately discard all extras, especially args/headers/results/URLs.
        clean = {k: event[k] for k in _EVENT_KEYS if k in event}
        if set(clean) != _EVENT_KEYS:
            raise SecurityViolation("CALL_CONFLICT")
        for key in ("serviceId", "toolId"):
            require_id(clean[key])
        if (type(clean["classification"]) is not str
                or clean["classification"] not in {*_READ_CLASSES, "unclassified"}
                or type(clean["status"]) is not str
                or clean["status"] not in {"started", "succeeded", "failed", "denied", "cancelled"}
                or type(clean["code"]) is not str
                or clean["code"] not in _FAILURE_CODES | {"PENDING", "OK"}
                or type(clean["dispatchCount"]) is not int or clean["dispatchCount"] not in (0, 1)
                or type(clean["latencyMs"]) is not int or not 0 <= clean["latencyMs"] < 2**63):
            raise SecurityViolation("CALL_CONFLICT")
        self._safe_metadata(clean)
        return clean

    def _envelope(self, result: Mapping[str, Any], identity: Mapping[str, Any],
                  classification: str) -> dict[str, Any]:
        if (not isinstance(result, Mapping) or set(result) != _ENVELOPE_KEYS
                or type(classification) is not str or classification not in _READ_CLASSES
                or result.get("source") != f"mcp:{identity['serviceId']}/{identity['toolId']}"
                or result.get("dataClass") != _READ_CLASSES[classification]
                or result.get("untrusted") is not True or type(result.get("truncated")) is not bool
                or type(result.get("content")) is not str or len(result["content"]) > 64000):
            raise SecurityViolation("CALL_CONFLICT")
        clean = plain_json(frozen_json(result))
        # Accept already masked text; refuse a raw or newly learned secret.
        if self._redactor.scrub(clean) != clean:
            raise SecurityViolation("SECRET_EGRESS")
        _canonical(clean)
        return clean

    async def lookup(self, identity: CallIdentity) -> CommittedCall | None:
        expected = self._identity(identity)
        state = await self._state(identity.call_id, self._fingerprint(expected))
        if state["status"] == "absent":
            return None  # Only a proven absent ledger row is a cache miss.
        if state["status"] != "committed":
            raise SecurityViolation("CALL_CONFLICT")
        payload = state.get("result")
        # A committed SQL NULL, {}, legacy body or corrupt result is NOT absent.
        if (not isinstance(payload, dict) or set(payload) != {
                "version", "identity", "classification", "result", "latencyMs", "replayable", "event"}
                or type(payload.get("version")) is not int or payload["version"] != _VERSION
                or not isinstance(payload.get("identity"), dict)
                or payload.get("replayable") is not True
                or type(payload.get("latencyMs")) is not int or not 0 <= payload["latencyMs"] < 2**63):
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        recorded = self._checked_identity_value(payload["identity"])
        if (recorded["attemptId"] != state.get("attemptId")
                or self._fingerprint(recorded) != self._fingerprint(expected)
                or {k: v for k, v in recorded.items() if k != "attemptId"}
                != {k: v for k, v in expected.items() if k != "attemptId"}):
            raise SecurityViolation("CALL_CONFLICT")
        self._safe_metadata(recorded)
        old_context = replace(identity.context, attempt_id=recorded["attemptId"])
        old_identity = replace(identity, context=old_context)
        # Validate historical event against its REAL producer, not this attempt.
        producer = CheckpointCallJournal(self._store, context=old_context,
                                         session_id=self._session_id, redactor=self._redactor,
                                         lease=replace(self._lease, attempt_id=recorded["attemptId"]))
        event = producer._event(identity.call_id, payload["event"], identity=recorded)
        if (event["status"] != "succeeded" or event["code"] != "OK"
                or event["dispatchCount"] != 1 or event["classification"] != payload["classification"]):
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        envelope = self._envelope(payload["result"], recorded, payload["classification"])
        return CommittedCall(old_identity, envelope, payload["latencyMs"], replayable=True)

    async def begin(self, identity: CallIdentity, event: Mapping[str, Any]) -> bool:
        value = self._identity(identity)
        clean = self._event(identity.call_id, event, identity=value)
        if (clean["status"] != "started" or clean["code"] != "PENDING"
                or clean["classification"] not in _READ_CLASSES or clean["dispatchCount"] != 0):
            raise SecurityViolation("CALL_CONFLICT")
        fingerprint = self._fingerprint(value)
        receipt = {"version": _VERSION, "identity": value,
                   "fingerprint": fingerprint, "event": clean}
        # Claim and producer identity are a single SQLite transaction. No
        # ownership check before/after another await is a production boundary.
        state = await self._stored("mcp_claim", self._lease, identity.call_id,
                                   fingerprint, receipt)
        if (not isinstance(state, dict) or type(state.get("status")) is not str
                or state["status"] not in {
                    "claimed", "inflight", "unknown", "committed", "failed", "rejected", "conflict"}):
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        return state["status"] == "claimed"

    async def finish(self, call: CommittedCall, event: Mapping[str, Any]) -> None:
        if not isinstance(call, CommittedCall) or call.replayable is not True:
            raise SecurityViolation("CALL_CONFLICT")
        value = self._identity(call.identity)
        clean = self._event(call.identity.call_id, event, identity=value)
        if (clean["status"] != "succeeded" or clean["code"] != "OK"
                or clean["dispatchCount"] != 1 or clean["classification"] not in _READ_CLASSES
                or type(call.latency_ms) is not int or not 0 <= call.latency_ms < 2**63):
            raise SecurityViolation("CALL_CONFLICT")
        envelope = self._envelope(call.result, value, clean["classification"])
        payload = {"version": _VERSION, "identity": value, "classification": clean["classification"],
                   "result": envelope, "latencyMs": call.latency_ms, "replayable": True, "event": clean}
        _canonical(payload)
        committed = await self._stored("mcp_finish", self._lease, call.identity.call_id,
                                       self._fingerprint(value), payload)
        if committed is not True:
            raise SecurityViolation("CALL_CONFLICT")

    async def reject(self, context: ExecutionContext, call_id: str,
                     event: Mapping[str, Any], *, invalidate: bool) -> None:
        self._check_context(context)
        require_id(call_id)
        if type(invalidate) is not bool:
            raise SecurityViolation("CALL_CONFLICT")
        clean = self._event(call_id, event)
        if clean["status"] not in {"denied", "failed", "cancelled"} or clean["code"] not in _FAILURE_CODES:
            raise SecurityViolation("CALL_CONFLICT")
        # Store checks the original claim identity and performs withdrawal +
        # full-hash audit insertion/readback atomically, or rolls both back.
        invalidated = await self._stored("mcp_reject", self._lease, call_id, clean,
                                        invalidate=invalidate)
        if type(invalidated) is not bool:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
