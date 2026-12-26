"""Durable run checkpoints: lets an interrupted turn resume without redoing finished steps.

A thread is one run (one user turn), not a conversation. Conversation memory
stays in Redis / Chroma / Java; nothing here replaces it. Checkpoints are kept
only for unfinished runs; a finished run leaves just its outcome behind. Both
expire, because they hold chat content.

SQLite on the agent data volume: single agent instance only.
"""
from __future__ import annotations

import asyncio
import base64
import contextlib
import dataclasses
import hashlib
import hmac
import json
import logging
import math
import re
import time
import uuid
from enum import Enum
from pathlib import Path
from typing import AsyncIterator, Literal, Protocol
from uuid import uuid4

from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

from .config import get_settings
from .efficiency.jcs import jcs_bytes, jcs_sha256
from .efficiency.results import BudgetLimited
from .efficiency.workbench_source_evidence import InputMaterial
from .efficiency.workbench_transport import WorkbenchInputOwner, WorkbenchLeaseStepRecheck, WorkbenchMcpContext, WorkbenchResponse, WorkbenchTransport, WorkbenchTransportError
from .schemas import WorkbenchRunSnapshot
from .llm.base import ProviderModelAck, ProviderModelClosure
from .scope import AuthorizedScope
from .mcp_security.types import SecurityViolation, require_id

log = logging.getLogger(__name__)

_PURGE_INTERVAL_SEC = 600
_last_purge = 0.0

# Private rows, not model/usage receipts. Cleanup must retain the watermark.
_LIFECYCLE_KIND = "__nexus_mcp_lifecycle_v1__"
_WATERMARK_KEY = "watermark"
_ACTIVE_KEY = "active"
_CLAIM_KIND = "mcp_journal_claim_v1"
_AUDIT_KIND = "mcp_journal_audit_v1"
_MAX_EPOCH = (1 << 63) - 1
_GRANT_KIND = "__nexus_mcp_run_grant_v1__"
_MAX_GRANT_TTL = 3600
_MAX_GRANT_TOOLS = 32
_MAX_GRANT_JSON = 65536


@dataclasses.dataclass(frozen=True, repr=False)
class McpRunLease:
    """Producer-pinned private identity. Not a RunRecord or public run DTO."""

    thread_id: str
    run_id: str
    actor_user_id: int
    session_id: str
    epoch: int
    attempt_id: str
    scope_key: str
    expires_at: int
    agent_id: str

    def __repr__(self) -> str:
        return "McpRunLease(<private producer pin>)"


def _private_json(value) -> str:
    return json.dumps(value, sort_keys=True, separators=(",", ":"),
                      ensure_ascii=True, allow_nan=False)


def _private_hash(value) -> str:
    return hashlib.sha256(_private_json(value).encode("utf-8")).hexdigest()


def _grant_int(value, *, minimum: int = 1, maximum: int = _MAX_EPOCH) -> None:
    if type(value) is not int or not minimum <= value <= maximum:
        raise SecurityViolation("CALL_CONFLICT")


def _grant_id(value: str) -> None:
    if type(value) is not str or re.fullmatch(r"[A-Za-z0-9_-]{1,96}", value) is None:
        raise SecurityViolation("CALL_CONFLICT")


def _grant_model_id(value: str) -> None:
    if (type(value) is not str or not 1 <= len(value) <= 128
            or re.fullmatch(r"[A-Za-z0-9_-]+(?:[./][A-Za-z0-9_-]+)*", value) is None):
        raise SecurityViolation("CALL_CONFLICT")


def _grant_time(value) -> float:
    if (type(value) not in (int, float) or not 0 < value <= _MAX_EPOCH
            or not math.isfinite(value)):
        raise SecurityViolation("CALL_CONFLICT")
    return float(value)


def _grant_digest(value: str) -> None:
    if type(value) is not str or re.fullmatch(r"[0-9a-f]{64}", value) is None:
        raise SecurityViolation("CALL_CONFLICT")


def _grant_owned(cls, value):
    if type(value) is not cls:
        raise SecurityViolation("CALL_CONFLICT")
    return dataclasses.replace(value)  # Revalidate and own all nested descendants.


@dataclasses.dataclass(frozen=True, slots=True, repr=False)
class McpGrantTool:
    service_id: str
    tool_id: str
    config_version: int
    authorization_version: int
    catalog_version: str
    schema_version: str

    def __post_init__(self) -> None:
        _grant_id(self.service_id)
        _grant_id(self.tool_id)
        for value in (self.config_version, self.authorization_version):
            _grant_int(value)
        for value in (self.catalog_version, self.schema_version):
            _grant_id(value)  # Native opaque version IDs, not schema_digest or an integer mapping.


@dataclasses.dataclass(frozen=True, slots=True, repr=False)
class McpGrantContext:
    scope_key: str
    scope_version: int
    session_generation: int
    binding_version: int
    tools: tuple[McpGrantTool, ...]
    provider_id: str
    model_id: str
    model_revision: str
    egress_categories: tuple[str, ...] = ()

    def __post_init__(self) -> None:
        _grant_id(self.scope_key)
        for value in (self.scope_version, self.session_generation, self.binding_version):
            _grant_int(value)
        for value in (self.provider_id, self.model_id, self.model_revision):
            _grant_model_id(value)
        if type(self.tools) not in (tuple, list) or not 1 <= len(self.tools) <= _MAX_GRANT_TOOLS:
            raise SecurityViolation("CALL_CONFLICT")
        tools = tuple(_grant_owned(McpGrantTool, tool) for tool in self.tools)
        if len({(tool.service_id, tool.tool_id) for tool in tools}) != len(tools):
            raise SecurityViolation("CALL_CONFLICT")
        object.__setattr__(self, "tools", tuple(sorted(tools, key=lambda t: (t.service_id, t.tool_id))))
        # No egress taxonomy is adopted by this primitive. Empty means no egress.
        if type(self.egress_categories) not in (tuple, list) or len(self.egress_categories) != 0:
            raise SecurityViolation("CALL_CONFLICT")
        object.__setattr__(self, "egress_categories", ())


@dataclasses.dataclass(frozen=True, slots=True, repr=False)
class McpGrantIssue:
    request_id: str
    ttl_seconds: int
    context: McpGrantContext

    def __post_init__(self) -> None:
        _grant_id(self.request_id)
        _grant_int(self.ttl_seconds, maximum=_MAX_GRANT_TTL)
        object.__setattr__(self, "context", _grant_owned(McpGrantContext, self.context))


@dataclasses.dataclass(frozen=True, slots=True, repr=False)
class McpGrantPin:
    """Deeply immutable snapshot of ALL lease fields, including issued attempt."""

    thread_id: str
    run_id: str
    actor_user_id: int
    session_id: str
    epoch: int
    attempt_id: str
    scope_key: str
    expires_at: int
    agent_id: str

    def __post_init__(self) -> None:
        for value in (self.actor_user_id, self.epoch, self.expires_at):
            _grant_int(value)
        for value in (self.run_id, self.session_id, self.attempt_id, self.scope_key, self.agent_id):
            _grant_id(value)
        if type(self.thread_id) is not str or self.thread_id != f"u{self.actor_user_id}:{self.run_id}":
            raise SecurityViolation("CALL_CONFLICT")


@dataclasses.dataclass(frozen=True, slots=True, repr=False)
class McpGrantProof:
    """Verifier output, NOT a signature or a dataclass assertion of trust."""

    pin: McpGrantPin
    context: McpGrantContext
    run_deadline: int
    owner_intent_id: str
    intent_digest: str

    def __post_init__(self) -> None:
        object.__setattr__(self, "pin", _grant_owned(McpGrantPin, self.pin))
        object.__setattr__(self, "context", _grant_owned(McpGrantContext, self.context))
        _grant_int(self.run_deadline)
        _grant_id(self.owner_intent_id)
        _grant_digest(self.intent_digest)
        if self.pin.scope_key != self.context.scope_key:
            raise SecurityViolation("CALL_CONFLICT")


class McpGrantRevokeReason(str, Enum):
    """Local primitive reasons; not a claim about an official policy catalog."""

    OWNER_REVOKED = "owner_revoked"
    CONFIG_CHANGED = "config_changed"
    SCOPE_CHANGED = "scope_changed"


class McpGrantProducer(Protocol):
    """Only a trusted server caller may inject this; never request/model data.

    Implementations must verify explicit owner intent, fixed original deadline,
    exact lease identity and current scope/session/binding, service/config/auth/
    catalog/schema and model/provider/revision. No production implementation or
    factory is installed here; the primitive cannot verify accounts/databases.
    """

    async def verify_issue(self, *, lease: McpRunLease, issue: McpGrantIssue,
                           intent_digest: str) -> McpGrantProof: ...

    async def verify_revoke(self, *, lease: McpRunLease, request_id: str,
                            reason: McpGrantRevokeReason, intent_digest: str) -> McpGrantProof: ...


def _grant_pin(lease: McpRunLease) -> McpGrantPin:
    if type(lease) is not McpRunLease:
        raise SecurityViolation("CALL_CONFLICT")
    return McpGrantPin(**dataclasses.asdict(lease))


def _grant_identity(pin: McpGrantPin) -> dict:
    value = dataclasses.asdict(pin)
    del value["attempt_id"]  # Only explicit resume may change this audit field.
    return value


def _grant_issue_digest(pin: McpGrantPin, issue: McpGrantIssue) -> str:
    return _private_hash({"operation": "issue", "pin": dataclasses.asdict(pin),
                          "issue": dataclasses.asdict(issue)})


def _grant_revoke_digest(pin: McpGrantPin, request_id: str, reason: McpGrantRevokeReason) -> str:
    return _private_hash({"operation": "revoke", "pin": dataclasses.asdict(pin),
                          "request_id": request_id, "reason": reason.value})


@dataclasses.dataclass(frozen=True, slots=True, repr=False)
class McpGrantRecord:
    version: int
    issue: McpGrantIssue | None
    issue_proof: McpGrantProof | None
    issued_at: float | None
    expires_at: float | None
    revoke_request_id: str | None = None
    revoke_reason: McpGrantRevokeReason | None = None
    revoke_proof: McpGrantProof | None = None
    revoked_at: float | None = None

    def __post_init__(self) -> None:
        _grant_int(self.version, maximum=2)
        if self.issue is None:
            if any(v is not None for v in (self.issue_proof, self.issued_at, self.expires_at)):
                raise SecurityViolation("CALL_CONFLICT")
        else:
            object.__setattr__(self, "issue", _grant_owned(McpGrantIssue, self.issue))
            object.__setattr__(self, "issue_proof", _grant_owned(McpGrantProof, self.issue_proof))
            object.__setattr__(self, "issued_at", _grant_time(self.issued_at))
            object.__setattr__(self, "expires_at", _grant_time(self.expires_at))
            proof = self.issue_proof
            if (proof.context != self.issue.context
                    or proof.intent_digest != _grant_issue_digest(proof.pin, self.issue)
                    or self.issued_at >= self.expires_at
                    or self.expires_at != min(self.issued_at + self.issue.ttl_seconds,
                                              proof.pin.expires_at, proof.run_deadline)):
                raise SecurityViolation("CALL_CONFLICT")
        if self.revoke_request_id is None:
            if (self.issue is None or self.version != 1
                    or any(v is not None for v in (self.revoke_reason, self.revoke_proof, self.revoked_at))):
                raise SecurityViolation("CALL_CONFLICT")
        else:
            _grant_id(self.revoke_request_id)
            if type(self.revoke_reason) is not McpGrantRevokeReason:
                raise SecurityViolation("CALL_CONFLICT")
            object.__setattr__(self, "revoke_proof", _grant_owned(McpGrantProof, self.revoke_proof))
            object.__setattr__(self, "revoked_at", _grant_time(self.revoked_at))
            proof = self.revoke_proof
            if (self.version != (1 if self.issue is None else 2)
                    or proof.intent_digest != _grant_revoke_digest(proof.pin, self.revoke_request_id,
                                                                   self.revoke_reason)):
                raise SecurityViolation("CALL_CONFLICT")
            if self.issue is not None and (
                    _grant_identity(proof.pin) != _grant_identity(self.issue_proof.pin)
                    or proof.run_deadline != self.issue_proof.run_deadline
                    or self.revoked_at < self.issued_at):
                raise SecurityViolation("CALL_CONFLICT")

    @property
    def state(self) -> Literal["active", "revoked"]:
        return "active" if self.revoke_request_id is None else "revoked"

    @property
    def pin(self) -> McpGrantPin:
        proof = self.issue_proof if self.issue_proof is not None else self.revoke_proof
        if proof is None:
            raise SecurityViolation("CALL_CONFLICT")
        return proof.pin


@dataclasses.dataclass(frozen=True, slots=True, repr=False)
class McpGrantReadResult:
    state: Literal["active", "absent", "revoked", "expired"]
    version: int
    grant: McpGrantRecord | None = None

    def __post_init__(self) -> None:
        _grant_int(self.version, minimum=0, maximum=2)
        if type(self.state) is not str or self.state not in {"active", "absent", "revoked", "expired"}:
            raise SecurityViolation("CALL_CONFLICT")
        if self.state == "active":
            grant = _grant_owned(McpGrantRecord, self.grant)
            object.__setattr__(self, "grant", grant)
            if grant.state != "active" or self.version != grant.version:
                raise SecurityViolation("CALL_CONFLICT")
        elif self.grant is not None or (self.version == 0) != (self.state == "absent"):
            raise SecurityViolation("CALL_CONFLICT")


def _grant_shape(value, cls) -> dict:
    if type(value) is not dict or set(value) != {f.name for f in dataclasses.fields(cls)}:
        raise SecurityViolation("CALL_CONFLICT")
    return dict(value)


def _grant_context_row(value) -> McpGrantContext:
    value = _grant_shape(value, McpGrantContext)
    tools = value["tools"]
    if type(tools) is not list or not 1 <= len(tools) <= _MAX_GRANT_TOOLS:
        raise SecurityViolation("CALL_CONFLICT")
    value["tools"] = tuple(McpGrantTool(**_grant_shape(t, McpGrantTool)) for t in tools)
    return McpGrantContext(**value)


def _grant_issue_row(value) -> McpGrantIssue:
    value = _grant_shape(value, McpGrantIssue)
    value["context"] = _grant_context_row(value["context"])
    return McpGrantIssue(**value)


def _grant_proof_row(value) -> McpGrantProof:
    value = _grant_shape(value, McpGrantProof)
    value["pin"] = McpGrantPin(**_grant_shape(value["pin"], McpGrantPin))
    value["context"] = _grant_context_row(value["context"])
    return McpGrantProof(**value)


def _grant_record_row(value) -> McpGrantRecord:
    value = _grant_shape(value, McpGrantRecord)
    if value["issue"] is not None:
        value["issue"] = _grant_issue_row(value["issue"])
    for key in ("issue_proof", "revoke_proof"):
        if value[key] is not None:
            value[key] = _grant_proof_row(value[key])
    if value["revoke_reason"] is not None:
        if type(value["revoke_reason"]) is not str:
            raise SecurityViolation("CALL_CONFLICT")
        value["revoke_reason"] = McpGrantRevokeReason(value["revoke_reason"])
    return McpGrantRecord(**value)


def _grant_object(pairs) -> dict:
    value = {}
    for key, item in pairs:
        if key in value:
            raise SecurityViolation("CALL_CONFLICT")
        value[key] = item
    return value


def _reserved_kind(kind: str) -> bool:
    return (not isinstance(kind, str) or kind.startswith("__nexus_mcp_")
            or kind in {_CLAIM_KIND, _AUDIT_KIND})


def thread_id_for(actor_user_id: int, run_id: str) -> str:
    return f"u{int(actor_user_id)}:{run_id}"


@dataclasses.dataclass(frozen=True)
class RunRecord:
    thread_id: str
    run_id: str
    actor_user_id: int
    session_id: str
    operation_type: str
    created_at: int
    updated_at: int
    protocol: str = "legacy"
    snapshot_json: str | None = None
    attempt_id: str | None = None


@dataclasses.dataclass(frozen=True)
class ModelRuntimeOwner:
    thread_id: str
    store_id: str
    ledger_owner_id: str
    actor_user_id: int
    session_id: str
    run_id: str
    current_attempt_id: str
    producer_attempt_id: str | None
    protocol: str


@dataclasses.dataclass(frozen=True)
class ModelLifecycleReceipt:
    owner: ModelRuntimeOwner
    call_id: str
    fingerprint: str
    state: str
    claimed_at_ms: int
    send_entered_at_ms: int | None
    ack: ProviderModelAck | None
    closure: ProviderModelClosure | None
    ended_at_ms: int | None
    version: int

    @property
    def response_state(self) -> str:
        return "unknown" if self.ack is None else self.ack.outcome

    @property
    def transport_state(self) -> str:
        return "closed" if (self.closure is not None and self.closure.stream_closed is True
            and self.closure.connection_closed is True and not self.closure.cleanup_failed) else "unknown"


_WORKBENCH_INPUT_FACTORY = object()


@dataclasses.dataclass(frozen=True)
class WorkbenchModelInput:
    binding_id: str
    thread_id: str
    step_id: str
    epoch: int
    entry_attempt_id: str
    verification_id: str
    fingerprint: str | None
    record_json: str
    expires_at_ms: int
    messages_json: bytes | None
    tools_json: bytes
    transport: WorkbenchTransport = dataclasses.field(repr=False, compare=False)
    caller_context: WorkbenchMcpContext = dataclasses.field(repr=False, compare=False)
    _factory: object = dataclasses.field(repr=False, compare=False)

    def __post_init__(self) -> None:
        if self._factory is not _WORKBENCH_INPUT_FACTORY:
            raise ModelLifecycleError("workbench_input_factory_required")

    @property
    def messages(self) -> list[dict[str, object]]:
        if self.messages_json is None:
            raise ModelLifecycleError(json.loads(self.record_json)["modelGateReason"])
        return json.loads(self.messages_json)

    @property
    def tools(self) -> list[dict[str, object]]:
        return json.loads(self.tools_json)


@dataclasses.dataclass(frozen=True)
class WorkbenchModelResult:
    text: str
    tool_calls_json: str
    finish_reason: str | None
    error_code: str | None
    end_kind: Literal["eof", "interrupted"]


@dataclasses.dataclass(frozen=True)
class WorkbenchCacheHit:
    """Typed, non-model cache result accepted only after WBCH1 verification."""
    payload_json: bytes
    receipt_json: bytes
    ref_hold_json: bytes
    lease_id: str
    holder_id: str
    lease_version: int
    owner_token_hash: str

    @property
    def payload(self) -> dict[str, object]:
        return json.loads(self.payload_json)

    @property
    def receipt(self) -> dict[str, object]:
        return json.loads(self.receipt_json)

    @property
    def ref_hold(self) -> dict[str, object]:
        return json.loads(self.ref_hold_json)


class ModelLifecycleError(RuntimeError):
    def __init__(self, reason: str) -> None:
        self.reason = reason
        super().__init__(reason)


class WorkbenchRegistryError(RuntimeError):
    def __init__(self, reason: str, status_code: int) -> None:
        self.reason = reason
        self.status_code = status_code
        super().__init__(reason)


@dataclasses.dataclass(frozen=True)
class WorkbenchStoreRegistration:
    registration_id: str
    actor_user_id: int
    session_id: str
    run_id: str
    invoke_trace_id: str
    scope_binding_hash: str
    registered_at_ms: int
    expires_at_ms: int
    store_id: str
    ledger_owner_id: str

    def response_body(self, request_nonce: str) -> dict[str, object]:
        return {
            "registrationVersion": 1, "issuer": "nexus-agent-backend",
            "registrationId": self.registration_id, "actorUserId": self.actor_user_id,
            "sessionId": self.session_id, "runId": self.run_id,
            "invokeTraceId": self.invoke_trace_id, "scopeBindingHash": self.scope_binding_hash,
            "registeredAt": self.registered_at_ms, "expiresAt": self.expires_at_ms,
            "storeIdentity": {"identityVersion": 1, "issuer": "nexus-agent-backend", "storeId": self.store_id},
            "ledgerOwnerId": self.ledger_owner_id, "requestNonce": request_nonce,
        }


@dataclasses.dataclass(frozen=True)
class WorkbenchStepQuery:
    store_identity: dict[str, object]
    ledger_owner_id: str
    scope: AuthorizedScope
    manifest_id: str
    projection_id: str
    summary_node_id: str
    unit_route_hash: str
    step_context: dict[str, object]


@dataclasses.dataclass(frozen=True)
class WorkbenchOwnedInputStep:
    thread_id: str
    job_step_seq: int
    step_id: str
    node_id: str
    summary_node_id: str
    entry_attempt_id: str
    epoch: int
    unit_route_hash: str
    expires_at_ms: int
    state: str
    record_json: str
    unit_route_raw: bytes
    caller_request_raw: bytes
    caller_response_raw: bytes
    caller_headers_json: str
    caller_request_nonce: str | None

    @property
    def step_context(self) -> dict[str, object]:
        return json.loads(self.record_json)["stepContext"]

    @property
    def caller_request(self) -> dict[str, object]:
        return json.loads(self.caller_request_raw)

    @property
    def verification_phase(self) -> str:
        return json.loads(self.record_json)["verificationPhase"]

    @property
    def original_input_verification_id(self) -> str | None:
        return json.loads(self.record_json)["originalInputVerificationId"]

    def evidence(self) -> dict[str, object]:
        return {**json.loads(self.record_json), "state": self.state, "expiresAt": self.expires_at_ms,
                "unitRouteRaw": base64.b64encode(self.unit_route_raw).decode("ascii"),
                "callerRequestRaw": base64.b64encode(self.caller_request_raw).decode("ascii"),
                "callerResponseRaw": base64.b64encode(self.caller_response_raw).decode("ascii"),
                "callerResponseHeaders": json.loads(self.caller_headers_json),
                "callerRequestNonce": self.caller_request_nonce}


_WORKBENCH_EXECUTION_FACTORY = object()
_WORKBENCH_SYSTEM_FACTORY = object()


@dataclasses.dataclass(frozen=True)
class WorkbenchRunOwner:
    runtime: ModelRuntimeOwner
    trace_id: str
    manifest_id: str
    scope_json: str
    snapshot_hash: str
    snapshot_ids: tuple[str, ...]
    policy_json: str
    control_response: WorkbenchResponse
    transport: WorkbenchTransport
    _factory: object = dataclasses.field(repr=False, compare=False)

    def __post_init__(self) -> None:
        if self._factory is not _WORKBENCH_EXECUTION_FACTORY:
            raise WorkbenchRegistryError("workbench_execution_factory_required", 403)


@dataclasses.dataclass(frozen=True)
class WorkbenchSystemInput:
    binding_id: str
    thread_id: str
    entry_attempt_id: str
    node_id: str
    fingerprint: str
    record_json: str
    model_messages_json: bytes
    model_tools_json: bytes
    transport: WorkbenchTransport
    caller_context: WorkbenchMcpContext
    role_response: WorkbenchResponse
    lease_response: WorkbenchResponse
    _factory: object = dataclasses.field(repr=False, compare=False)

    def __post_init__(self) -> None:
        if self._factory is not _WORKBENCH_SYSTEM_FACTORY:
            raise ModelLifecycleError("workbench_system_input_factory_required")

    @property
    def messages(self) -> list[dict[str, object]]:
        return json.loads(self.model_messages_json)

    @property
    def tools(self) -> list[dict[str, object]]:
        return json.loads(self.model_tools_json)


_WORKBENCH_SUMMARY_FACTORY = object()


@dataclasses.dataclass(frozen=True)
class WorkbenchOwnedSummary:
    thread_id: str
    store_id: str
    ledger_owner_id: str
    plan_hash: str
    binding_id: str
    receipt_json: bytes
    payload_json: bytes
    sources_json: bytes
    provenance_json: bytes
    finish_json: bytes | None
    _factory: object = dataclasses.field(repr=False, compare=False)

    def __post_init__(self) -> None:
        if self._factory is not _WORKBENCH_SUMMARY_FACTORY:
            raise ModelLifecycleError("workbench_summary_factory_required")

    @property
    def receipt(self) -> dict[str, object]:
        return json.loads(self.receipt_json)

    @property
    def payload(self) -> dict[str, object]:
        return json.loads(self.payload_json)

    @property
    def sources(self) -> list[dict[str, object]]:
        return json.loads(self.sources_json)


class RunStore:
    """The LangGraph saver plus an index of who owns each unfinished run."""

    def __init__(self, saver: AsyncSqliteSaver) -> None:
        self.saver = saver

    async def _setup(self) -> None:
        await self.saver.setup()
        async with self.saver.lock:
            await self.saver.conn.execute(
                """
                CREATE TABLE IF NOT EXISTS agent_runs (
                    thread_id TEXT PRIMARY KEY,
                    run_id TEXT NOT NULL,
                    actor_user_id INTEGER NOT NULL,
                    session_id TEXT NOT NULL,
                    operation_type TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    protocol TEXT NOT NULL DEFAULT 'legacy',
                    snapshot_json TEXT,
                    attempt_id TEXT
                )
                """
            )
            cursor = await self.saver.conn.execute("PRAGMA table_info(agent_runs)")
            columns = {row[1] for row in await cursor.fetchall()}
            for column, definition in (("protocol", "TEXT NOT NULL DEFAULT 'legacy'"),
                                       ("snapshot_json", "TEXT"), ("attempt_id", "TEXT")):
                if column not in columns:
                    await self.saver.conn.execute(f"ALTER TABLE agent_runs ADD COLUMN {column} {definition}")
            await self.saver.conn.execute(
                "CREATE INDEX IF NOT EXISTS agent_runs_owner ON agent_runs (actor_user_id, session_id)"
            )
            # Outcome of runs that ended, kept so a client that missed `done` can fetch it.
            await self.saver.conn.execute(
                """
                CREATE TABLE IF NOT EXISTS agent_run_results (
                    thread_id TEXT PRIMARY KEY,
                    actor_user_id INTEGER NOT NULL,
                    session_id TEXT NOT NULL,
                    operation_type TEXT NOT NULL,
                    result_json TEXT NOT NULL,
                    finished_at INTEGER NOT NULL
                )
                """
            )
            await self.saver.conn.execute(
                "CREATE INDEX IF NOT EXISTS agent_run_results_owner"
                " ON agent_run_results (actor_user_id, session_id)"
            )
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_call_commits ("
                "thread_id TEXT NOT NULL, kind TEXT NOT NULL, call_id TEXT NOT NULL, "
                "fingerprint TEXT NOT NULL, result_json TEXT NOT NULL, "
                "PRIMARY KEY(thread_id, kind, call_id))"
            )
            # One row per tool call: who holds it and how it ended.
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_call_ledger ("
                "thread_id TEXT NOT NULL, call_id TEXT NOT NULL, fingerprint TEXT NOT NULL, "
                "attempt_id TEXT NOT NULL, status TEXT NOT NULL, result_json TEXT, "
                "PRIMARY KEY(thread_id, call_id))"
            )
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_store ("
                "id INTEGER PRIMARY KEY CHECK(id = 1), store_id TEXT NOT NULL UNIQUE, "
                "ledger_owner_id TEXT NOT NULL UNIQUE)"
            )
            await self.saver.conn.execute(
                "INSERT OR IGNORE INTO agent_workbench_store VALUES (1, ?, ?)",
                (uuid.uuid4().hex, uuid.uuid4().hex),
            )
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_registered_route ("
                "actor_user_id INTEGER NOT NULL, session_id TEXT NOT NULL, run_id TEXT NOT NULL, "
                "invoke_trace_id TEXT NOT NULL, scope_binding_hash TEXT NOT NULL, scope_json TEXT NOT NULL, "
                "registration_id TEXT NOT NULL UNIQUE, registered_at_ms INTEGER NOT NULL, expires_at_ms INTEGER NOT NULL, "
                "PRIMARY KEY(actor_user_id, session_id, run_id))"
            )
            await self.saver.conn.execute(
                "CREATE INDEX IF NOT EXISTS agent_workbench_route_expiry "
                "ON agent_workbench_registered_route(expires_at_ms)"
            )
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_registry_nonce ("
                "nonce TEXT PRIMARY KEY, actor_user_id INTEGER NOT NULL, invoke_trace_id TEXT NOT NULL, "
                "request_raw_sha256 TEXT NOT NULL, expires_at_ms INTEGER NOT NULL)"
            )
            await self.saver.conn.execute(
                "CREATE INDEX IF NOT EXISTS agent_workbench_nonce_expiry "
                "ON agent_workbench_registry_nonce(expires_at_ms)"
            )
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_accepted_run ("
                "thread_id TEXT PRIMARY KEY, registration_id TEXT NOT NULL UNIQUE, "
                "store_id TEXT NOT NULL, ledger_owner_id TEXT NOT NULL, actor_user_id INTEGER NOT NULL, "
                "session_id TEXT NOT NULL, run_id TEXT NOT NULL, invoke_trace_id TEXT NOT NULL, "
                "scope_binding_hash TEXT NOT NULL, scope_json TEXT NOT NULL, producer_attempt_id TEXT NOT NULL, "
                "current_attempt_id TEXT NOT NULL, registered_at_ms INTEGER NOT NULL, "
                "registration_expires_at_ms INTEGER NOT NULL, accepted_at_ms INTEGER NOT NULL, state TEXT NOT NULL)"
            )
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_run_attempt ("
                "thread_id TEXT NOT NULL, attempt_id TEXT NOT NULL, attempt_seq INTEGER NOT NULL, "
                "started_at_ms INTEGER NOT NULL, PRIMARY KEY(thread_id,attempt_id), UNIQUE(thread_id,attempt_seq))"
            )
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_step ("
                "thread_id TEXT NOT NULL, job_step_seq INTEGER NOT NULL, step_id TEXT NOT NULL UNIQUE, "
                "node_id TEXT NOT NULL, summary_node_id TEXT NOT NULL, entry_attempt_id TEXT NOT NULL, "
                "epoch INTEGER NOT NULL, unit_route_hash TEXT NOT NULL, expires_at_ms INTEGER NOT NULL, "
                "state TEXT NOT NULL, record_json TEXT NOT NULL, unit_route_raw BLOB NOT NULL, "
                "caller_request_raw BLOB NOT NULL, caller_response_raw BLOB NOT NULL, caller_headers_json TEXT NOT NULL, "
                "caller_request_nonce TEXT, "
                "PRIMARY KEY(thread_id,job_step_seq), UNIQUE(thread_id,node_id,summary_node_id,entry_attempt_id))"
            )
            cursor = await self.saver.conn.execute("PRAGMA table_info(agent_workbench_step)")
            if "caller_request_nonce" not in {column[1] for column in await cursor.fetchall()}:
                await self.saver.conn.execute("ALTER TABLE agent_workbench_step ADD COLUMN caller_request_nonce TEXT")
            await self.saver.conn.execute(
                "CREATE INDEX IF NOT EXISTS agent_workbench_step_expiry ON agent_workbench_step(state,expires_at_ms)")
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_model_runtime_owner ("
                "thread_id TEXT PRIMARY KEY,store_id TEXT NOT NULL,ledger_owner_id TEXT NOT NULL,"
                "actor_user_id INTEGER NOT NULL,session_id TEXT NOT NULL,run_id TEXT NOT NULL,"
                "current_attempt_id TEXT NOT NULL,producer_attempt_id TEXT,protocol TEXT NOT NULL)")
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_model_lifecycle ("
                "thread_id TEXT NOT NULL,call_id TEXT NOT NULL,fingerprint TEXT NOT NULL,"
                "store_id TEXT NOT NULL,ledger_owner_id TEXT NOT NULL,actor_user_id INTEGER NOT NULL,"
                "session_id TEXT NOT NULL,run_id TEXT NOT NULL,attempt_id TEXT NOT NULL,producer_attempt_id TEXT,"
                "protocol TEXT NOT NULL,state TEXT NOT NULL,claimed_at_ms INTEGER NOT NULL,send_entered_at_ms INTEGER,"
                "ack_json TEXT,closure_json TEXT,ended_at_ms INTEGER,updated_at_ms INTEGER NOT NULL,version INTEGER NOT NULL,"
                "PRIMARY KEY(thread_id,call_id))")
            await self.saver.conn.execute(
                "CREATE INDEX IF NOT EXISTS agent_model_lifecycle_owner ON agent_model_lifecycle(thread_id,attempt_id)")
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_owned_input ("
                "binding_id TEXT PRIMARY KEY,thread_id TEXT NOT NULL,step_id TEXT NOT NULL,epoch INTEGER NOT NULL,"
                "entry_attempt_id TEXT NOT NULL,verification_id TEXT NOT NULL UNIQUE,fingerprint TEXT,record_json TEXT NOT NULL,"
                "accepted_at_ms INTEGER NOT NULL,expires_at_ms INTEGER NOT NULL,UNIQUE(thread_id,step_id))")
            await self.saver.conn.execute(
                "CREATE INDEX IF NOT EXISTS agent_workbench_owned_input_route ON agent_workbench_owned_input(thread_id,entry_attempt_id)")
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_input_model_call ("
                "binding_id TEXT PRIMARY KEY,thread_id TEXT NOT NULL,call_id TEXT NOT NULL,fingerprint TEXT NOT NULL,"
                "bound_at_ms INTEGER NOT NULL,UNIQUE(thread_id,call_id))")
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_model_result ("
                "thread_id TEXT NOT NULL,call_id TEXT NOT NULL,binding_id TEXT NOT NULL,fingerprint TEXT NOT NULL,"
                "result_json TEXT NOT NULL,result_sha256 TEXT NOT NULL,observed_at_ms INTEGER NOT NULL,PRIMARY KEY(thread_id,call_id))")
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_graph ("
                "thread_id TEXT PRIMARY KEY,attempt_id TEXT NOT NULL,snapshot_hash TEXT NOT NULL,"
                "plan_hash TEXT NOT NULL,plan_json TEXT NOT NULL,state_json TEXT NOT NULL,version INTEGER NOT NULL)")
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_graph_call ("
                "thread_id TEXT NOT NULL,call_id TEXT NOT NULL,node_id TEXT NOT NULL,binding_id TEXT NOT NULL,"
                "attempt_id TEXT NOT NULL,fingerprint TEXT NOT NULL,kind TEXT NOT NULL,"
                "runtime_call_id TEXT,state TEXT NOT NULL,result_json TEXT,PRIMARY KEY(thread_id,call_id))")
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_system_input ("
                "binding_id TEXT PRIMARY KEY,thread_id TEXT NOT NULL,node_id TEXT NOT NULL,attempt_id TEXT NOT NULL,"
                "fingerprint TEXT NOT NULL,record_json TEXT NOT NULL,expires_at_ms INTEGER NOT NULL,"
                "UNIQUE(thread_id,node_id,attempt_id))")
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_job ("
                "thread_id TEXT PRIMARY KEY,attempt_id TEXT NOT NULL,plan_hash TEXT NOT NULL,"
                "graph_version INTEGER NOT NULL,evidence_json TEXT NOT NULL)")
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_summary_result ("
                "result_id TEXT PRIMARY KEY,thread_id TEXT NOT NULL,binding_id TEXT NOT NULL UNIQUE,"
                "store_id TEXT NOT NULL,ledger_owner_id TEXT NOT NULL,plan_hash TEXT NOT NULL,"
                "node_id TEXT NOT NULL,summary_node_id TEXT NOT NULL,attempt_id TEXT NOT NULL,epoch INTEGER NOT NULL,"
                "receipt_json BLOB NOT NULL,payload_json BLOB NOT NULL,sources_json BLOB NOT NULL,"
                "provenance_json BLOB NOT NULL,finish_json BLOB,version INTEGER NOT NULL,expires_at_ms INTEGER NOT NULL)")
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_summary_hold ("
                "hold_id TEXT PRIMARY KEY,result_id TEXT NOT NULL,thread_id TEXT NOT NULL,attempt_id TEXT NOT NULL,"
                "lease_id TEXT NOT NULL,holder_id TEXT NOT NULL,query_id TEXT NOT NULL,context_json BLOB NOT NULL,"
                "hold_json BLOB NOT NULL,state TEXT NOT NULL,version INTEGER NOT NULL,pinned_until_ms INTEGER NOT NULL,"
                "UNIQUE(thread_id,query_id))")
            await self.saver.conn.execute(
                "CREATE TABLE IF NOT EXISTS agent_workbench_summary_cursor ("
                "cursor TEXT PRIMARY KEY,hold_id TEXT NOT NULL,ordinal INTEGER NOT NULL,expires_at_ms INTEGER NOT NULL)")
            await self.saver.conn.commit()

    async def _collect_model_lifecycle(self) -> None:
        now = int(time.time() * 1000)
        await self.saver.conn.execute("DELETE FROM agent_workbench_summary_cursor WHERE expires_at_ms<=?", (now,))
        await self.saver.conn.execute("DELETE FROM agent_workbench_summary_hold WHERE pinned_until_ms<=?", (now,))
        await self.saver.conn.execute("DELETE FROM agent_workbench_summary_result WHERE expires_at_ms<=? "
            "AND NOT EXISTS(SELECT 1 FROM agent_workbench_summary_hold h WHERE h.result_id=agent_workbench_summary_result.result_id "
            "AND h.state='active' AND h.pinned_until_ms>?)", (now, now))
        live = ("SELECT thread_id FROM agent_runs UNION SELECT thread_id FROM agent_run_results UNION "
                "SELECT thread_id FROM agent_workbench_summary_result")
        await self.saver.conn.execute("DELETE FROM agent_model_lifecycle WHERE thread_id NOT IN (" + live + ")")
        await self.saver.conn.execute("DELETE FROM agent_model_runtime_owner WHERE thread_id NOT IN (" + live + ")")
        await self.saver.conn.execute("DELETE FROM agent_workbench_model_result WHERE thread_id NOT IN (" + live + ")")
        await self.saver.conn.execute("DELETE FROM agent_workbench_input_model_call WHERE thread_id NOT IN (" + live + ")")
        await self.saver.conn.execute("DELETE FROM agent_workbench_owned_input WHERE thread_id NOT IN (" + live + ")")
        for table in ("agent_workbench_graph", "agent_workbench_graph_call", "agent_workbench_system_input", "agent_workbench_job"):
            await self.saver.conn.execute("DELETE FROM " + table + " WHERE thread_id NOT IN (" + live + ")")

    async def bind_model_runtime(self, thread_id: str, attempt_id: str) -> ModelRuntimeOwner:
        if not attempt_id:
            raise ModelLifecycleError("model_attempt_not_provided")
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._collect_model_lifecycle()
                cursor = await self.saver.conn.execute("SELECT * FROM agent_runs WHERE thread_id=?", (thread_id,))
                row = await cursor.fetchone()
                if row is None:
                    raise ModelLifecycleError("model_run_not_live")
                run = RunRecord(*row)
                if thread_id != thread_id_for(run.actor_user_id, run.run_id):
                    raise ModelLifecycleError("model_run_identity_mismatch")
                cursor = await self.saver.conn.execute("SELECT store_id,ledger_owner_id FROM agent_workbench_store WHERE id=1")
                physical = await cursor.fetchone()
                if physical is None:
                    raise ModelLifecycleError("model_store_not_provided")
                producer_attempt = None
                if run.protocol == "workbench-v2":
                    cursor = await self.saver.conn.execute(
                        "SELECT producer_attempt_id,current_attempt_id FROM agent_workbench_accepted_run "
                        "WHERE thread_id=? AND actor_user_id=? AND session_id=? AND run_id=? AND store_id=? "
                        "AND ledger_owner_id=? AND state=?",
                        (thread_id, run.actor_user_id, run.session_id, run.run_id, physical[0], physical[1], "accepted"))
                    registered = await cursor.fetchone()
                    if registered is None:
                        raise ModelLifecycleError("registered_run_store_route_missing")
                    if run.attempt_id != attempt_id or registered[1] != attempt_id:
                        raise ModelLifecycleError("model_attempt_retired")
                    producer_attempt = registered[0]
                owner = ModelRuntimeOwner(thread_id, physical[0], physical[1], run.actor_user_id, run.session_id,
                    run.run_id, attempt_id, producer_attempt, run.protocol)
                cursor = await self.saver.conn.execute("SELECT * FROM agent_model_runtime_owner WHERE thread_id=?", (thread_id,))
                previous = await cursor.fetchone()
                if previous is None:
                    cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_model_runtime_owner")
                    if (await cursor.fetchone())[0] >= 10000:
                        raise ModelLifecycleError("model_lifecycle_capacity")
                    await self.saver.conn.execute("INSERT INTO agent_model_runtime_owner VALUES(?,?,?,?,?,?,?,?,?)",
                        dataclasses.astuple(owner))
                if previous is not None:
                    earlier = ModelRuntimeOwner(*previous)
                    if dataclasses.replace(earlier, current_attempt_id=attempt_id) != owner:
                        raise ModelLifecycleError("model_run_identity_changed")
                    if earlier.current_attempt_id != attempt_id:
                        cursor = await self.saver.conn.execute(
                            "UPDATE agent_model_runtime_owner SET current_attempt_id=? WHERE thread_id=? AND current_attempt_id=?",
                            (attempt_id, thread_id, earlier.current_attempt_id))
                        if cursor.rowcount != 1:
                            raise ModelLifecycleError("model_attempt_conflict")
                await self.saver.conn.commit()
                return owner
            finally:
                await self.saver.conn.rollback()

    async def _require_model_runtime(self, owner: ModelRuntimeOwner, *, live: bool) -> None:
        cursor = await self.saver.conn.execute(
            "SELECT o.* FROM agent_model_runtime_owner o JOIN agent_workbench_store s ON s.id=1 "
            "AND s.store_id=o.store_id AND s.ledger_owner_id=o.ledger_owner_id WHERE o.thread_id=?", (owner.thread_id,))
        row = await cursor.fetchone()
        if row is None or ModelRuntimeOwner(*row) != owner:
            raise ModelLifecycleError("model_runtime_owner_retired")
        cursor = await self.saver.conn.execute(
            "SELECT actor_user_id,session_id,run_id,protocol,attempt_id FROM agent_runs WHERE thread_id=?", (owner.thread_id,))
        run = await cursor.fetchone()
        if run is None:
            if live:
                raise ModelLifecycleError("model_run_not_live")
            cursor = await self.saver.conn.execute(
                "SELECT actor_user_id,session_id FROM agent_run_results WHERE thread_id=?", (owner.thread_id,))
            finished = await cursor.fetchone()
            if finished != (owner.actor_user_id, owner.session_id):
                raise ModelLifecycleError("model_run_not_live")
            return
        if run[:4] != (owner.actor_user_id, owner.session_id, owner.run_id, owner.protocol):
            raise ModelLifecycleError("model_run_not_live")
        if owner.protocol == "workbench-v2" and run[4] != owner.current_attempt_id:
            raise ModelLifecycleError("model_attempt_retired")

    @staticmethod
    def _model_receipt(row: tuple) -> ModelLifecycleReceipt:
        return ModelLifecycleReceipt(ModelRuntimeOwner(row[0], *row[3:11]), row[1], row[2], row[11], row[12], row[13],
            None if row[14] is None else ProviderModelAck(**json.loads(row[14])),
            None if row[15] is None else ProviderModelClosure(**json.loads(row[15])), row[16], row[18])

    async def accept_workbench_input(self, transport: WorkbenchTransport, context: WorkbenchMcpContext,
        step: WorkbenchOwnedInputStep, owner: WorkbenchInputOwner, material: InputMaterial, response: WorkbenchResponse,
        *, executor=None, producer_unit=None, history_closure: dict[str, object] | None = None) -> WorkbenchModelInput:
        if owner.role_response is None:
            raise WorkbenchRegistryError("workbench_role_runtime_missing", 403)
        parents = await self.workbench_input_parents(step, material, owner.role_response)
        verified = await transport.authenticate_input(context, owner, step, material, response,
            executor=executor, parent_summaries=parents)
        receipt = json.loads(verified.receipt_json)
        plan_hash = json.loads(owner.role_response.request_raw)["planHash"]
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._collect_model_lifecycle()
                current = await self._read_workbench_step(step.thread_id, step.step_id)
                if (current.state != "approved_input" or current.epoch != step.epoch
                        or current.caller_request != verified.caller_context.caller_request
                        or current.entry_attempt_id != receipt["attemptId"]
                        or current.unit_route_raw != step.unit_route_raw):
                    raise WorkbenchRegistryError("workbench_input_step_binding_mismatch", 409)
                await self._require_completed_job_step_replay(current.thread_id, current.entry_attempt_id,
                    current.node_id, current.summary_node_id, current.unit_route_hash, current.step_context, current.state)
                cursor = await self.saver.conn.execute("SELECT plan_hash FROM agent_workbench_graph WHERE thread_id=? AND attempt_id=?",
                    (current.thread_id, current.entry_attempt_id))
                if await cursor.fetchone() != (plan_hash,):
                    raise WorkbenchRegistryError("workbench_input_plan_fence_changed", 409)
                if producer_unit is None or producer_unit.route_raw != current.unit_route_raw:
                    raise WorkbenchRegistryError("workbench_unit_producer_witness_not_provided", 409)
                descriptor = producer_unit.descriptor
                route = json.loads(producer_unit.route_raw)
                commit_context = json.loads(producer_unit.commit_context_json)
                node_version = producer_unit.registered_node_version(transport, verified.caller_context.caller_request)
                if (descriptor["logicalNodeId"] != current.node_id
                        or descriptor["summaryNodeId"] != current.summary_node_id
                        or descriptor["nodeTaskInputHash"] != receipt["taskInputHash"]
                        or descriptor["outputSchemaVersion"] != receipt["outputSchemaVersion"]
                        or route["summaryNodeId"] != receipt["summaryNodeId"]
                        or route["unitRouteHash"] != receipt["unitRouteHash"]
                        or commit_context.get("summaryIdentity", {}).get("planHash") != plan_hash):
                    raise WorkbenchRegistryError("workbench_unit_producer_binding_mismatch", 409)
                registration = producer_unit.registration_response
                unit_producer = {"descriptor": descriptor, "commitContext": commit_context,
                    "registration": {"requestRaw": base64.b64encode(registration.request_raw).decode(),
                        "responseRaw": base64.b64encode(registration.raw_body).decode(), "path": registration.path,
                        "requestNonce": registration.request_nonce, "statusCode": registration.status_code,
                        "responseHeaders": {key: value for key, value in registration.headers.items()
                            if key.lower().startswith("x-workbench-metadata-")}}, "nodeVersion": node_version}
                parent_seals = []
                for parent in parents:
                    fresh = await self._read_workbench_summary(current.thread_id, parent.receipt["resultRef"]["resultId"], finished=True)
                    if fresh != parent:
                        raise WorkbenchRegistryError("workbench_parent_payload_fence_changed", 409)
                    parent_seals.append({"resultRef": parent.receipt["resultRef"], "bindingId": parent.binding_id,
                        "receiptDigest": parent.receipt["receiptDigest"], "planHash": parent.plan_hash,
                        "semanticPayloadSha256": parent.receipt["semanticPayloadSha256"],
                        "stableSourceRefsHash": parent.receipt["stableSourceRefsHash"],
                        "finishResponseSHA256": json.loads(parent.finish_json)["responseRawSHA256"]})
                now = int(time.time() * 1000)
                if receipt["expiresAt"] <= now or verified.caller_context.response.body["expiresAt"] <= now:
                    raise WorkbenchRegistryError("workbench_input_permission_expired", 409)
                record = {"inputBindingVersion": 1, "stepEvidence": current.evidence(), "receipt": receipt,
                    "frame": material.frame, "proof": material.proof,
                    "sourceMembers": json.loads(material.source_members_json),
                    "parentResultBindings": json.loads(material.parent_bindings_json),
                    "parentPayloadSeals": parent_seals, "planHash": plan_hash,
                    "historyClosure": history_closure,
                    "historyIdentity": response.body.get("historyIdentity"),
                    "cacheIdentity": response.body.get("cacheIdentity"),
                    "modelMessages": None if verified.model_messages_json is None else json.loads(verified.model_messages_json),
                    "modelTools": json.loads(verified.model_tools_json), "modelFingerprint": verified.model_fingerprint,
                    "sourceNamespaces": {"readerId": material.reader_id,
                        "completionProofIds": list(material.completion_proof_ids),
                        "namespaces": [binding.namespace() for binding in material.source_namespaces]},
                    "modelIdentity": json.loads(verified.model_identity_json),
                    "modelToolsHash": jcs_sha256(json.loads(verified.model_tools_json)),
                    "modelGateReason": verified.model_gate_reason, "producerUnit": unit_producer,
                    "inputRequestRaw": base64.b64encode(response.request_raw).decode(),
                    "inputResponseRaw": base64.b64encode(response.raw_body).decode(),
                    "inputResponseHeaders": {key: value for key, value in response.headers.items()
                                             if key.lower().startswith("x-workbench-metadata-")},
                    "inputPath": response.path, "inputRequestNonce": response.request_nonce}
                record_json = jcs_bytes(record).decode()
                if len(record_json.encode()) > 262144:
                    raise WorkbenchRegistryError("workbench_owned_input_too_large", 413)
                cursor = await self.saver.conn.execute(
                    "SELECT * FROM agent_workbench_owned_input WHERE thread_id=? AND step_id=?",
                    (current.thread_id, current.step_id))
                row = await cursor.fetchone()
                if row is not None:
                    original = json.loads(row[7])
                    stable_keys = ("stepEvidence", "receipt", "frame", "proof", "sourceMembers",
                        "parentResultBindings", "sourceNamespaces", "modelIdentity", "modelToolsHash",
                        "parentPayloadSeals", "planHash", "historyIdentity", "cacheIdentity",
                        "modelMessages", "modelTools", "modelFingerprint",
                        "modelGateReason", "producerUnit", "inputRequestRaw", "inputPath")
                    if (row[3] != current.epoch or row[4] != current.entry_attempt_id
                            or row[5] != receipt["verificationId"] or row[6] != verified.model_fingerprint
                            or any(original.get(key) != record[key] for key in stable_keys)):
                        raise WorkbenchRegistryError("workbench_original_input_conflict", 409)
                    if row[9] <= now:
                        raise WorkbenchRegistryError("workbench_input_permission_expired", 409)
                    return WorkbenchModelInput(*row[:8], row[9], verified.model_messages_json,
                        verified.model_tools_json, transport, verified.caller_context, _WORKBENCH_INPUT_FACTORY)
                cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_owned_input")
                if (await cursor.fetchone())[0] >= 10000:
                    raise WorkbenchRegistryError("workbench_owned_input_capacity", 503)
                row = (uuid.uuid4().hex, current.thread_id, current.step_id, current.epoch, current.entry_attempt_id,
                       receipt["verificationId"], verified.model_fingerprint, record_json, now, receipt["expiresAt"])
                await self.saver.conn.execute("INSERT INTO agent_workbench_owned_input VALUES(?,?,?,?,?,?,?,?,?,?)", row)
                await self.saver.conn.commit()
                return WorkbenchModelInput(*row[:8], row[9], verified.model_messages_json,
                    verified.model_tools_json, transport, verified.caller_context, _WORKBENCH_INPUT_FACTORY)
            finally:
                await self.saver.conn.rollback()

    async def _require_owned_input(self, owner: ModelRuntimeOwner, binding: WorkbenchModelInput, *, dispatch: bool) -> dict[str, object]:
        cursor = await self.saver.conn.execute("SELECT * FROM agent_workbench_owned_input WHERE binding_id=?", (binding.binding_id,))
        row = await cursor.fetchone()
        if (row is None or row[:8] != (binding.binding_id, binding.thread_id, binding.step_id, binding.epoch,
                binding.entry_attempt_id, binding.verification_id, binding.fingerprint, binding.record_json)
                or row[9] != binding.expires_at_ms
                or (owner.thread_id, owner.current_attempt_id, owner.protocol) !=
                   (binding.thread_id, binding.entry_attempt_id, "workbench-v2")):
            raise ModelLifecycleError("workbench_model_input_binding_mismatch")
        record = json.loads(row[7])
        registered = record["stepEvidence"]["registeredRun"]
        if ((registered["storeId"], registered["ledgerOwnerId"], registered["actorUserId"],
             registered["sessionId"], registered["runId"], registered["producerAttemptId"]) !=
                (owner.store_id, owner.ledger_owner_id, owner.actor_user_id, owner.session_id, owner.run_id, owner.producer_attempt_id)):
            raise ModelLifecycleError("workbench_model_store_binding_mismatch")
        if dispatch:
            if (record.get("modelMessages") != binding.messages or record.get("modelTools") != binding.tools
                    or record.get("modelFingerprint") != binding.fingerprint
                    or record["modelToolsHash"] != jcs_sha256(binding.tools)
                    or binding.fingerprint != jcs_sha256({"messages": binding.messages, "tools": binding.tools,
                        "max_tokens": record["proof"]["actualOutputLimit"], "tool_choice": None,
                        "temperature": record["frame"]["modelSettings"]["temperature"]})):
                raise ModelLifecycleError("workbench_durable_model_seal_changed")
            cursor = await self.saver.conn.execute("SELECT plan_hash FROM agent_workbench_graph WHERE thread_id=? AND attempt_id=?",
                (owner.thread_id, owner.current_attempt_id))
            if await cursor.fetchone() != (record.get("planHash"),):
                raise ModelLifecycleError("workbench_model_plan_fence_changed")
            seals = record.get("parentPayloadSeals")
            if not isinstance(seals, list) or len(seals) != len(record["parentResultBindings"]):
                raise ModelLifecycleError("workbench_parent_payload_seal_not_provided")
            for binding_ref, seal in zip(record["parentResultBindings"], seals):
                parent = await self._read_workbench_summary(owner.thread_id, binding_ref["resultRef"]["resultId"], finished=True)
                if (seal["resultRef"] != parent.receipt["resultRef"] or seal["bindingId"] != parent.binding_id
                        or seal["planHash"] != record["planHash"] or seal["receiptDigest"] != binding_ref["receiptDigest"]
                        or seal["receiptDigest"] != parent.receipt["receiptDigest"]
                        or seal["semanticPayloadSha256"] != parent.receipt["semanticPayloadSha256"]
                        or seal["stableSourceRefsHash"] != parent.receipt["stableSourceRefsHash"]
                        or seal["finishResponseSHA256"] != json.loads(parent.finish_json)["responseRawSHA256"]):
                    raise ModelLifecycleError("workbench_parent_payload_seal_changed")
            current = await self._read_workbench_step(binding.thread_id, binding.step_id)
            if (current.state != "approved_input" or current.epoch != binding.epoch
                    or current.step_context != record["stepEvidence"]["stepContext"]
                    or current.evidence() != record["stepEvidence"]
                    or current.caller_request != binding.caller_context.caller_request):
                raise ModelLifecycleError("workbench_model_input_step_retired")
            if binding.expires_at_ms <= int(time.time() * 1000):
                raise ModelLifecycleError("workbench_input_permission_expired")
        return record

    @staticmethod
    def _require_workbench_lease_recheck(owner: ModelRuntimeOwner, binding: WorkbenchModelInput,
                                         step: WorkbenchOwnedInputStep,
                                         checked: WorkbenchLeaseStepRecheck) -> None:
        record = json.loads(binding.record_json)
        evidence = record.get("stepEvidence")
        body = checked.response.body
        if not isinstance(evidence, dict):
            raise ModelLifecycleError("workbench_lease_recheck_evidence_missing")
        registered, lease, receipt = evidence.get("registeredRun"), evidence.get("lease"), record.get("receipt")
        if not all(isinstance(value, dict) for value in (registered, lease, receipt)):
            raise ModelLifecycleError("workbench_lease_recheck_evidence_invalid")
        expected_owner = (owner.store_id, owner.ledger_owner_id, owner.actor_user_id,
            owner.session_id, owner.run_id, owner.current_attempt_id)
        recorded_owner = (registered.get("storeId"), registered.get("ledgerOwnerId"),
            registered.get("actorUserId"), registered.get("sessionId"), registered.get("runId"),
            registered.get("currentAttemptId"))
        expected_lease = (lease.get("leaseId"), lease.get("holderId"), lease.get("leaseVersion"),
            lease.get("ownerTokenHash"))
        returned_lease = (body.get("leaseId"), body.get("holderId"), body.get("leaseVersion"),
            body.get("ownerTokenHash"))
        if (recorded_owner != expected_owner
                or (body.get("storeId"), body.get("ledgerOwnerId")) != expected_owner[:2]
                or (body.get("actorUserId"), body.get("sessionId"), body.get("runId"), body.get("attemptId"))
                   != expected_owner[2:]
                or body.get("manifestId") != binding.caller_context.caller_request.get("manifestId")
                or body.get("traceId") != binding.caller_context.caller_request.get("traceId")
                or body.get("nodeId") != receipt.get("nodeId")
                or body.get("stepContext") != step.step_context
                or step.evidence() != evidence
                or body.get("stepExpiresAtMs") != step.expires_at_ms
                or step.state != "approved_input" or step.step_id != binding.step_id or step.epoch != binding.epoch
                or step.entry_attempt_id != binding.entry_attempt_id
                or step.summary_node_id != receipt.get("summaryNodeId")
                or step.unit_route_hash != receipt.get("unitRouteHash")
                or body.get("summaryNodeId") != step.summary_node_id
                or body.get("unitRouteHash") != step.unit_route_hash
                or expected_lease != returned_lease
                or step.caller_request != binding.caller_context.caller_request):
            raise ModelLifecycleError("workbench_lease_recheck_binding_changed")
        now = int(time.time() * 1000)
        if (type(checked.valid_until_ms) is not int or checked.valid_until_ms != body.get("validUntilMs")
                or now >= checked.valid_until_ms or checked.valid_until_ms > min(
                    body.get("leaseExpiresAtMs", 0), body.get("stepExpiresAtMs", 0))):
            raise ModelLifecycleError("workbench_lease_recheck_expired")

    async def recheck_workbench_model_input(self, owner: ModelRuntimeOwner, binding: WorkbenchModelInput,
                                            snapshot_ids: list[str] | None = None) -> WorkbenchLeaseStepRecheck:
        if (owner.thread_id, owner.current_attempt_id) != (binding.thread_id, binding.entry_attempt_id):
            raise ModelLifecycleError("workbench_model_input_attempt_retired")
        record = json.loads(binding.record_json)
        if snapshot_ids is None:
            try:
                request = json.loads(base64.b64decode(record["inputRequestRaw"], validate=True))
                snapshot_ids = request["snapshotIds"]
            except (KeyError, TypeError, ValueError, UnicodeDecodeError):
                raise ModelLifecycleError("workbench_lease_recheck_snapshot_witness_missing") from None
        if (not isinstance(snapshot_ids, list) or not snapshot_ids
                or any(not isinstance(value, str) or not value for value in snapshot_ids)):
            raise ModelLifecycleError("workbench_lease_recheck_snapshot_witness_missing")
        # Snapshot the local durable owner/step, leave the SQLite lock/transaction,
        # then ask Java for the live lease and return for a second local compare.
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN")
            try:
                await self._require_owned_input(owner, binding, dispatch=False)
                before = await self._read_workbench_step(binding.thread_id, binding.step_id)
                await self.saver.conn.commit()
            finally:
                await self.saver.conn.rollback()
        checked = await binding.transport.recheck_lease_step(binding.caller_context, record, snapshot_ids)
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN")
            try:
                await self._require_owned_input(owner, binding, dispatch=False)
                after = await self._read_workbench_step(binding.thread_id, binding.step_id)
                if after != before:
                    raise ModelLifecycleError("workbench_lease_recheck_local_race")
                self._require_workbench_lease_recheck(owner, binding, after, checked)
                await self.saver.conn.commit()
            finally:
                await self.saver.conn.rollback()
        return checked

    async def claim_workbench_model_lifecycle(self, owner: ModelRuntimeOwner, call_id: str, fingerprint: str,
                                            binding: WorkbenchModelInput) -> ModelLifecycleReceipt:
        if (owner.thread_id, owner.current_attempt_id) != (binding.thread_id, binding.entry_attempt_id):
            raise ModelLifecycleError("workbench_model_input_attempt_retired")
        if binding.fingerprint is None:
            raise ModelLifecycleError(json.loads(binding.record_json)["modelGateReason"])
        if binding.fingerprint != fingerprint:
            raise ModelLifecycleError("workbench_prepared_model_input_changed")
        record = json.loads(binding.record_json)
        caller = binding.caller_context.caller_request
        current = await binding.transport.confirm_caller(caller, actor_user_id=owner.actor_user_id,
            trace_id=caller["traceId"], expected_binding_hash=binding.caller_context.caller_binding_hash)
        receipt = record["receipt"]
        if (current.response.body["permitKind"] != "data"
                or current.caller_request != caller
                or current.authorization_partition_hash != record["stepEvidence"]["authorizationPartitionHash"]
                or any(current.response.body[key] != receipt[key] for key in
                       ("authorityVersion", "corpusViewId", "projectionId"))):
            raise ModelLifecycleError("workbench_model_caller_authority_changed")
        checked = await self.recheck_workbench_model_input(owner, binding)
        return await self._claim_model_lifecycle(owner, call_id, fingerprint, binding=binding,
                                                caller_expires_at=current.response.body["expiresAt"],
                                                lease_recheck=checked)

    async def claim_model_lifecycle(self, owner: ModelRuntimeOwner, call_id: str, fingerprint: str) -> ModelLifecycleReceipt:
        return await self._claim_model_lifecycle(owner, call_id, fingerprint)

    async def _claim_model_lifecycle(self, owner: ModelRuntimeOwner, call_id: str, fingerprint: str,
        *, binding: WorkbenchModelInput | WorkbenchSystemInput | None = None, caller_expires_at: int | None = None,
        lease_recheck: WorkbenchLeaseStepRecheck | None = None) -> ModelLifecycleReceipt:
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._collect_model_lifecycle()
                await self._require_model_runtime(owner, live=True)
                now = int(time.time() * 1000)
                if isinstance(binding, WorkbenchSystemInput):
                    await self._require_system_input(owner, binding, dispatch=True)
                    if caller_expires_at <= now:
                        raise ModelLifecycleError("workbench_system_caller_expired")
                if isinstance(binding, WorkbenchModelInput):
                    input_record = await self._require_owned_input(owner, binding, dispatch=True)
                    if caller_expires_at <= now:
                        raise ModelLifecycleError("workbench_model_caller_expired")
                    if lease_recheck is None:
                        raise ModelLifecycleError("workbench_lease_recheck_not_provided")
                    current_step = await self._read_workbench_step(binding.thread_id, binding.step_id)
                    self._require_workbench_lease_recheck(owner, binding, current_step, lease_recheck)
                    cursor = await self.saver.conn.execute(
                        "SELECT i.record_json FROM agent_workbench_owned_input i "
                        "JOIN agent_workbench_input_model_call m ON m.binding_id=i.binding_id "
                        "WHERE i.thread_id=? AND i.binding_id<>?", (owner.thread_id, binding.binding_id))
                    for previous in await cursor.fetchall():
                        original = json.loads(previous[0])["receipt"]
                        if all(original[key] == input_record["receipt"][key] for key in
                               ("nodeId", "summaryNodeId", "unitRouteHash")):
                            raise ModelLifecycleError("workbench_new_call_approval_not_provided")
                cursor = await self.saver.conn.execute(
                    "SELECT * FROM agent_model_lifecycle WHERE thread_id=? AND call_id=?", (owner.thread_id, call_id))
                row = await cursor.fetchone()
                receipt = None if row is None else self._model_receipt(row)
                if binding is not None and receipt is not None:
                    raise ModelLifecycleError("workbench_model_call_already_claimed")
                if receipt is not None:
                    if receipt.owner != owner or receipt.fingerprint != fingerprint:
                        raise ModelLifecycleError("model_lifecycle_identity_conflict")
                    if receipt.state != "claimed" or receipt.ended_at_ms is not None:
                        raise ModelLifecycleError("model_call_already_entered")
                if receipt is None:
                    if binding is not None:
                        cursor = await self.saver.conn.execute(
                            "SELECT result_json FROM agent_call_commits "
                            "WHERE thread_id=? AND kind='workbench_budget' AND call_id='run'",
                            (owner.thread_id,))
                        policy_row = await cursor.fetchone()
                        if policy_row is None:
                            raise ModelLifecycleError("workbench_budget_policy_not_provided")
                        persisted_policy = json.loads(policy_row[0])
                        cursor = await self.saver.conn.execute(
                            "SELECT snapshot_json FROM agent_runs WHERE thread_id=?", (owner.thread_id,))
                        snapshot_row = await cursor.fetchone()
                        if snapshot_row is None or not snapshot_row[0]:
                            raise ModelLifecycleError("workbench_snapshot_not_provided")
                        from .efficiency.budgets import BudgetLimits
                        snapshot = WorkbenchRunSnapshot.model_validate_json(snapshot_row[0])
                        task_options = snapshot.request.workbenchBootstrap.controlDefinition.taskRequest.options
                        call_limit = min(persisted_policy["calls"], BudgetLimits().max_model_calls,
                                         get_settings().max_iterations, snapshot.request.options.maxIterations,
                                         task_options.maxIterations)
                        cursor = await self.saver.conn.execute(
                            "SELECT COUNT(*) FROM agent_model_lifecycle WHERE thread_id=?", (owner.thread_id,))
                        started = (await cursor.fetchone())[0]
                        if started >= call_limit:
                            raise BudgetLimited("model-call-limit", limit=call_limit, observed=started)
                    cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_model_lifecycle")
                    if (await cursor.fetchone())[0] >= 10000:
                        raise ModelLifecycleError("model_lifecycle_capacity")
                    row = (owner.thread_id, call_id, fingerprint, *dataclasses.astuple(owner)[1:],
                           "claimed", now, None, None, None, None, now, 1)
                    await self.saver.conn.execute("INSERT INTO agent_model_lifecycle VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", row)
                    receipt = self._model_receipt(row)
                if isinstance(binding, WorkbenchModelInput):
                    cursor = await self.saver.conn.execute(
                        "SELECT binding_id,thread_id,call_id,fingerprint FROM agent_workbench_input_model_call "
                        "WHERE binding_id=? OR (thread_id=? AND call_id=?)", (binding.binding_id, owner.thread_id, call_id))
                    linked = await cursor.fetchall()
                    if linked and linked != [(binding.binding_id, owner.thread_id, call_id, fingerprint)]:
                        raise ModelLifecycleError("workbench_model_call_already_bound")
                    if not linked:
                        cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_input_model_call")
                        if (await cursor.fetchone())[0] >= 10000:
                            raise ModelLifecycleError("workbench_model_binding_capacity")
                        await self.saver.conn.execute("INSERT INTO agent_workbench_input_model_call VALUES(?,?,?,?,?)",
                            (binding.binding_id, owner.thread_id, call_id, fingerprint, now))
                await self.saver.conn.commit()
                return receipt
            finally:
                await self.saver.conn.rollback()

    async def record_model_send_entry(self, owner: ModelRuntimeOwner, call_id: str, fingerprint: str,
        *, workbench_input: WorkbenchModelInput | WorkbenchSystemInput | None = None) -> ModelLifecycleReceipt:
        checked = None
        if isinstance(workbench_input, WorkbenchModelInput):
            checked = await self.recheck_workbench_model_input(owner, workbench_input)
        return await self._advance_model_lifecycle(owner, call_id, fingerprint, "send_entry",
            binding=workbench_input, lease_recheck=checked)

    async def record_provider_model_ack(self, owner: ModelRuntimeOwner, call_id: str, fingerprint: str,
        ack: ProviderModelAck, *, workbench_input: WorkbenchModelInput | WorkbenchSystemInput | None = None) -> ModelLifecycleReceipt:
        return await self._advance_model_lifecycle(owner, call_id, fingerprint, ack, binding=workbench_input)

    async def record_model_transport_close(self, owner: ModelRuntimeOwner, call_id: str, fingerprint: str,
        closure: ProviderModelClosure, *, workbench_input: WorkbenchModelInput | WorkbenchSystemInput | None = None) -> ModelLifecycleReceipt:
        return await self._advance_model_lifecycle(owner, call_id, fingerprint, closure, binding=workbench_input)

    async def finish_model_lifecycle(self, owner: ModelRuntimeOwner, call_id: str, fingerprint: str,
        *, workbench_input: WorkbenchModelInput | WorkbenchSystemInput | None = None) -> ModelLifecycleReceipt:
        return await self._advance_model_lifecycle(owner, call_id, fingerprint, "end", binding=workbench_input)

    @staticmethod
    def _model_closed_state(receipt: ModelLifecycleReceipt) -> str:
        if receipt.ack is None:
            return "unknown"
        if receipt.ack.outcome == "rejected":
            return "rejected"
        if receipt.transport_state != "closed":
            return "unknown"
        return "closed"

    async def _advance_model_lifecycle(self, owner: ModelRuntimeOwner, call_id: str, fingerprint: str,
        event: Literal["send_entry", "end"] | ProviderModelAck | ProviderModelClosure,
        *, binding: WorkbenchModelInput | WorkbenchSystemInput | None = None,
        lease_recheck: WorkbenchLeaseStepRecheck | None = None) -> ModelLifecycleReceipt:
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(owner, live=True)
                cursor = await self.saver.conn.execute(
                    "SELECT binding_id,fingerprint FROM agent_workbench_input_model_call WHERE thread_id=? AND call_id=?",
                    (owner.thread_id, call_id))
                linked = await cursor.fetchone()
                if linked is not None:
                    if binding is None or linked != (binding.binding_id, fingerprint):
                        raise ModelLifecycleError("workbench_model_input_binding_missing")
                    await self._require_owned_input(owner, binding, dispatch=event == "send_entry")
                    if isinstance(binding, WorkbenchModelInput) and event == "send_entry":
                        if lease_recheck is None:
                            raise ModelLifecycleError("workbench_lease_recheck_not_provided")
                        current_step = await self._read_workbench_step(binding.thread_id, binding.step_id)
                        self._require_workbench_lease_recheck(owner, binding, current_step, lease_recheck)
                if isinstance(binding, WorkbenchModelInput) and linked is None:
                    raise ModelLifecycleError("workbench_model_call_not_bound")
                if isinstance(binding, WorkbenchSystemInput):
                    await self._require_system_input(owner, binding, dispatch=event == "send_entry")
                    cursor = await self.saver.conn.execute("SELECT fingerprint,attempt_id FROM agent_workbench_graph_call "
                        "WHERE thread_id=? AND binding_id=? AND runtime_call_id=? AND kind='system' AND state='claimed'",
                        (owner.thread_id, binding.binding_id, call_id))
                    if await cursor.fetchone() != (fingerprint, owner.current_attempt_id):
                        raise ModelLifecycleError("workbench_system_call_not_bound")
                cursor = await self.saver.conn.execute(
                    "SELECT * FROM agent_model_lifecycle WHERE thread_id=? AND call_id=?", (owner.thread_id, call_id))
                row = await cursor.fetchone()
                if row is None:
                    raise ModelLifecycleError("model_call_not_claimed")
                current = self._model_receipt(row)
                if current.owner != owner or current.fingerprint != fingerprint:
                    raise ModelLifecycleError("model_lifecycle_identity_conflict")
                updated = current
                now = int(time.time() * 1000)
                if event == "send_entry":
                    if current.send_entered_at_ms is not None:
                        return current
                    if current.state != "claimed" or current.ended_at_ms is not None:
                        raise ModelLifecycleError("model_call_already_entered")
                    updated = dataclasses.replace(current, state="send_entered", send_entered_at_ms=now)
                if isinstance(event, ProviderModelAck):
                    if current.ack is not None:
                        if current.ack != event:
                            raise ModelLifecycleError("model_ack_conflict")
                        return current
                    if current.send_entered_at_ms is None:
                        raise ModelLifecycleError("model_send_entry_not_provided")
                    if current.ended_at_ms is not None or current.closure is not None:
                        raise ModelLifecycleError("model_ack_after_cleanup")
                    updated = dataclasses.replace(current, ack=event,
                        state="acknowledged" if event.outcome == "accepted" else "rejected")
                if isinstance(event, ProviderModelClosure):
                    if current.closure is not None:
                        if current.closure != event:
                            raise ModelLifecycleError("model_cleanup_conflict")
                        return current
                    if current.ended_at_ms is not None:
                        raise ModelLifecycleError("model_cleanup_after_end")
                    updated = dataclasses.replace(current, closure=event)
                    updated = dataclasses.replace(updated, state=self._model_closed_state(updated))
                if event == "end":
                    if current.ended_at_ms is not None:
                        return current
                    updated = dataclasses.replace(current, state=self._model_closed_state(current), ended_at_ms=now)
                updated = dataclasses.replace(updated, version=current.version + 1)
                cursor = await self.saver.conn.execute(
                    "UPDATE agent_model_lifecycle SET state=?,send_entered_at_ms=?,ack_json=?,closure_json=?,"
                    "ended_at_ms=?,updated_at_ms=?,version=? WHERE thread_id=? AND call_id=? AND fingerprint=? AND version=? AND attempt_id=?",
                    (updated.state, updated.send_entered_at_ms,
                     None if updated.ack is None else json.dumps(dataclasses.asdict(updated.ack), separators=(",", ":")),
                     None if updated.closure is None else json.dumps(dataclasses.asdict(updated.closure), separators=(",", ":")),
                     updated.ended_at_ms, now, updated.version, owner.thread_id, call_id, fingerprint, current.version, owner.current_attempt_id))
                if cursor.rowcount != 1:
                    raise ModelLifecycleError("model_lifecycle_cas_conflict")
                await self.saver.conn.commit()
                return updated
            finally:
                await self.saver.conn.rollback()

    async def model_lifecycle(self, owner: ModelRuntimeOwner, call_id: str) -> ModelLifecycleReceipt | None:
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN")
            try:
                await self._require_model_runtime(owner, live=False)
                cursor = await self.saver.conn.execute(
                    "SELECT * FROM agent_model_lifecycle WHERE thread_id=? AND call_id=?", (owner.thread_id, call_id))
                row = await cursor.fetchone()
                if row is None:
                    return None
                receipt = self._model_receipt(row)
                if receipt.owner != owner:
                    raise ModelLifecycleError("model_lifecycle_identity_conflict")
                return receipt
            finally:
                await self.saver.conn.rollback()

    async def record_workbench_model_result(self, owner: ModelRuntimeOwner, call_id: str, fingerprint: str,
        binding: WorkbenchModelInput, result: WorkbenchModelResult) -> None:
        raw = jcs_bytes({"kind": "ModelResponse", "text": result.text,
            "toolCalls": json.loads(result.tool_calls_json), "finishReason": result.finish_reason,
            "errorCode": result.error_code, "endKind": result.end_kind})
        if len(raw) > 32768:
            raise ModelLifecycleError("workbench_model_result_too_large")
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(owner, live=True)
                await self._require_owned_input(owner, binding, dispatch=False)
                cursor = await self.saver.conn.execute(
                    "SELECT binding_id,fingerprint FROM agent_workbench_input_model_call WHERE thread_id=? AND call_id=?",
                    (owner.thread_id, call_id))
                if await cursor.fetchone() != (binding.binding_id, fingerprint):
                    raise ModelLifecycleError("workbench_model_call_not_bound")
                cursor = await self.saver.conn.execute(
                    "SELECT send_entered_at_ms FROM agent_model_lifecycle WHERE thread_id=? AND call_id=? AND fingerprint=? AND attempt_id=?",
                    (owner.thread_id, call_id, fingerprint, owner.current_attempt_id))
                lifecycle = await cursor.fetchone()
                if lifecycle is None or lifecycle[0] is None:
                    raise ModelLifecycleError("model_send_entry_not_provided")
                cursor = await self.saver.conn.execute(
                    "SELECT result_json FROM agent_workbench_model_result WHERE thread_id=? AND call_id=?", (owner.thread_id, call_id))
                previous = await cursor.fetchone()
                if previous is not None:
                    if previous[0] != raw.decode():
                        raise ModelLifecycleError("workbench_model_result_conflict")
                    return
                cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_model_result")
                if (await cursor.fetchone())[0] >= 10000:
                    raise ModelLifecycleError("workbench_model_result_capacity")
                await self.saver.conn.execute("INSERT INTO agent_workbench_model_result VALUES(?,?,?,?,?,?,?)",
                    (owner.thread_id, call_id, binding.binding_id, fingerprint, raw.decode(),
                     jcs_sha256(json.loads(raw)), int(time.time() * 1000)))
                await self.saver.conn.commit()
            finally:
                await self.saver.conn.rollback()

    async def _closed_workbench_input_evidence(self, caller: dict[str, object], *,
        unit_route_hash: str | None = None, summary_node_id: str | None = None, binding_id: str | None = None) -> dict[str, object] | str:
        thread_id = thread_id_for(caller["actorUserId"], caller["runId"])
        cursor = await self.saver.conn.execute(
            "SELECT a.store_id,a.ledger_owner_id,a.producer_attempt_id FROM agent_workbench_accepted_run a "
            "JOIN agent_runs r ON r.thread_id=a.thread_id JOIN agent_workbench_store s ON s.id=1 "
            "AND s.store_id=a.store_id AND s.ledger_owner_id=a.ledger_owner_id "
            "WHERE a.thread_id=? AND a.actor_user_id=? AND a.session_id=? AND a.run_id=? AND a.state=? "
            "AND a.current_attempt_id=? AND r.attempt_id=a.current_attempt_id AND r.protocol=?",
            (thread_id, caller["actorUserId"], caller["sessionId"], caller["runId"], "accepted", caller["attemptId"], "workbench-v2"))
        registered = await cursor.fetchone()
        if registered is None:
            raise WorkbenchRegistryError("workbench_closed_input_caller_not_current", 409)
        cursor = await self.saver.conn.execute(
            "SELECT i.binding_id,i.record_json,i.entry_attempt_id,i.fingerprint,i.accepted_at_ms,m.call_id,"
            "m.fingerprint,m.bound_at_ms,r.result_json,r.result_sha256,r.binding_id,r.fingerprint,r.observed_at_ms "
            "FROM agent_workbench_owned_input i "
            "JOIN agent_workbench_input_model_call m ON m.binding_id=i.binding_id AND m.thread_id=i.thread_id "
            "LEFT JOIN agent_workbench_model_result r ON r.thread_id=m.thread_id AND r.call_id=m.call_id "
            "WHERE i.thread_id=? AND (? IS NULL OR i.binding_id=?) ORDER BY i.accepted_at_ms DESC LIMIT 513",
            (thread_id, binding_id, binding_id))
        rows = await cursor.fetchall()
        if len(rows) > 512:
            raise WorkbenchRegistryError("workbench_closed_input_capacity", 413)
        for (input_id, raw_record, attempt, fingerprint, accepted_at, call_id, call_fingerprint, bound_at,
             raw_result, result_hash, result_binding, result_fingerprint, result_observed_at) in rows:
            record = json.loads(raw_record)
            original = record["receipt"]
            original_caller = json.loads(base64.b64decode(record["stepEvidence"]["callerRequestRaw"]))
            if (original["nodeId"] != caller["nodeId"] or original["agentId"] != caller["agentId"]
                    or unit_route_hash is not None and original["unitRouteHash"] != unit_route_hash
                    or summary_node_id is not None and original["summaryNodeId"] != summary_node_id):
                continue
            original_store = record["stepEvidence"]["registeredRun"]
            if ((original_store["storeId"], original_store["ledgerOwnerId"], original_store["producerAttemptId"]) != registered
                    or any(original[key] != caller[key] for key in ("actorUserId", "sessionId", "runId", "manifestId"))
                    or original_caller["scope"] != caller["scope"]):
                raise WorkbenchRegistryError("workbench_closed_input_scope_or_store_changed", 403)
            cursor = await self.saver.conn.execute(
                "SELECT * FROM agent_model_lifecycle WHERE thread_id=? AND call_id=?", (thread_id, call_id))
            row = await cursor.fetchone()
            if row is None:
                raise WorkbenchRegistryError("workbench_closed_model_lifecycle_not_provided", 409)
            lifecycle = self._model_receipt(row)
            if (lifecycle.fingerprint != fingerprint or call_fingerprint != fingerprint
                    or lifecycle.call_id != call_id or lifecycle.owner.current_attempt_id != attempt
                    or original["attemptId"] != attempt or lifecycle.owner.thread_id != thread_id
                    or (lifecycle.owner.actor_user_id, lifecycle.owner.session_id, lifecycle.owner.run_id)
                       != (caller["actorUserId"], caller["sessionId"], caller["runId"])
                    or lifecycle.owner.store_id != registered[0] or lifecycle.owner.ledger_owner_id != registered[1]
                    or lifecycle.owner.producer_attempt_id != registered[2] or lifecycle.owner.protocol != "workbench-v2"
                    or raw_result is not None and (result_binding != input_id or result_fingerprint != fingerprint)):
                raise WorkbenchRegistryError("workbench_closed_model_binding_conflict", 409)
            result = None if raw_result is None else json.loads(raw_result)
            ack, closure = lifecycle.ack, lifecycle.closure
            reason = None
            if (lifecycle.send_entered_at_ms is None or lifecycle.claimed_at_ms < accepted_at
                    or not lifecycle.claimed_at_ms <= bound_at <= lifecycle.send_entered_at_ms
                    or lifecycle.send_entered_at_ms < lifecycle.claimed_at_ms
                    or not original["issuedAt"] <= lifecycle.send_entered_at_ms < original["expiresAt"]):
                reason = "workbench_model_send_entry_not_provided"
            if reason is None and (ack is None or ack.response_observation not in {"http_response", "sdk_protocol"}):
                reason = "workbench_provider_ack_not_observed"
            if reason is None and (ack.outcome != "accepted"
                    or ack.response_observation == "http_response" and ack.http_status is None
                    or ack.http_status is not None and (type(ack.http_status) is not int or not 200 <= ack.http_status < 300)):
                reason = "workbench_provider_ack_not_accepted"
            if reason is None and (closure is None or closure.stream_closed is not True
                    or closure.connection_closed is not True or closure.cleanup_failed is not False):
                reason = "workbench_model_transport_not_closed"
            if reason is None and (lifecycle.ended_at_ms is None or result is None):
                reason = "workbench_closed_model_result_not_provided"
            if reason is None and (type(ack.observed_at_ms) is not int
                    or not lifecycle.send_entered_at_ms <= ack.observed_at_ms <= lifecycle.ended_at_ms):
                reason = "workbench_provider_ack_time_mismatch"
            if reason is None and (not lifecycle.ended_at_ms <= result_observed_at <= int(time.time() * 1000)):
                reason = "workbench_model_lifecycle_time_mismatch"
            if reason is None and jcs_sha256(result) != result_hash:
                reason = "workbench_model_result_hash_mismatch"
            if reason is None and (result["kind"] != "ModelResponse" or result["endKind"] != "eof"
                    or result["errorCode"] is not None or result["finishReason"] != "stop"
                    or not result["text"] or result["toolCalls"]):
                reason = "workbench_model_response_incomplete"
            try:
                witness = WorkbenchTransport.compact_input_witness(record)
            except WorkbenchTransportError as error:
                raise WorkbenchRegistryError(error.reason, 409) from None
            return {"evidenceVersion": 1, "state": "closed_candidate" if reason is None else "unknown",
                "reason": reason, "bindingId": input_id, "originalInputVerificationId": original["verificationId"],
                "originalReceipt": original, "originalStepContext": record["stepEvidence"]["stepContext"],
                "producerAttemptId": registered[2], "modelAttemptId": attempt, "runtimeCallId": call_id,
                "inputFingerprint": fingerprint, "modelInputFingerprint": lifecycle.fingerprint,
                "modelClaimedAt": lifecycle.claimed_at_ms, "modelBoundAt": bound_at,
                "modelSendEnteredAt": lifecycle.send_entered_at_ms, "modelResultObservedAt": result_observed_at,
                "modelResultHash": result_hash, "modelResultKind": "ModelResponse", "modelResult": result if reason is None else None,
                "providerAck": None if ack is None else dataclasses.asdict(ack),
                "transportClosure": None if closure is None else dataclasses.asdict(closure),
                "modelEndedAt": lifecycle.ended_at_ms, "finishReason": None if result is None else result["finishReason"],
                "inputAcceptedAt": accepted_at, "inputWitness": witness,
                "sourceNamespacesHash": jcs_sha256(record["sourceNamespaces"]), "newCallApproval": "not_provided"}
        return "not_provided"

    async def closed_workbench_input_evidence(self, transport: WorkbenchTransport, context: WorkbenchMcpContext,
                                             binding_id: str) -> dict[str, object] | str:
        caller = context.caller_request
        current = await transport.confirm_caller(caller, actor_user_id=caller["actorUserId"], trace_id=caller["traceId"],
                                                expected_binding_hash=context.caller_binding_hash)
        if current.response.body["permitKind"] != "data":
            raise WorkbenchRegistryError("control_access_denied", 403)
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN")
            try:
                return await self._closed_workbench_input_evidence(current.caller_request, binding_id=binding_id)
            finally:
                await self.saver.conn.rollback()

    async def register_workbench_route(
        self, actor_user_id: int, session_id: str, run_id: str, invoke_trace_id: str,
        scope: AuthorizedScope, *, nonce: str, request_raw_sha256: str,
        request_valid_until_ms: int, nonce_expires_at_ms: int,
    ) -> WorkbenchStoreRegistration:
        scope_json = scope.model_dump(mode="json")
        scope_binding_hash = jcs_sha256(scope_json)
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                now = int(time.time() * 1000)
                if now >= request_valid_until_ms:
                    raise WorkbenchRegistryError("internal_signature_expired", 403)
                await self.saver.conn.execute(
                    "DELETE FROM agent_workbench_registry_nonce WHERE expires_at_ms <= ?", (now,)
                )
                cursor = await self.saver.conn.execute(
                    "SELECT COUNT(*) FROM agent_workbench_registry_nonce"
                )
                if (await cursor.fetchone())[0] >= 10000:
                    raise WorkbenchRegistryError("internal_nonce_capacity", 503)
                cursor = await self.saver.conn.execute(
                    "INSERT OR IGNORE INTO agent_workbench_registry_nonce VALUES (?, ?, ?, ?, ?)",
                    (nonce, actor_user_id, invoke_trace_id, request_raw_sha256, nonce_expires_at_ms),
                )
                if cursor.rowcount != 1:
                    raise WorkbenchRegistryError("internal_replay", 403)
                cursor = await self.saver.conn.execute(
                    "SELECT registration_id, actor_user_id, session_id, run_id, invoke_trace_id, "
                    "scope_binding_hash, registered_at_ms, expires_at_ms "
                    "FROM agent_workbench_registered_route WHERE actor_user_id = ? AND session_id = ? AND run_id = ?",
                    (actor_user_id, session_id, run_id),
                )
                previous = await cursor.fetchone()
                if previous is not None and previous[7] <= now:
                    raise WorkbenchRegistryError("registered_route_expired", 409)
                if previous is not None and (previous[4], previous[5]) != (invoke_trace_id, scope_binding_hash):
                    raise WorkbenchRegistryError("registered_route_conflict", 409)
                cursor = await self.saver.conn.execute(
                    "SELECT 1 FROM agent_runs WHERE thread_id = ? UNION ALL "
                    "SELECT 1 FROM agent_run_results WHERE thread_id = ? LIMIT 1",
                    (thread_id_for(actor_user_id, run_id), thread_id_for(actor_user_id, run_id)),
                )
                if await cursor.fetchone() is not None:
                    raise WorkbenchRegistryError("registered_run_already_claimed", 409)
                await self.saver.conn.execute(
                    "DELETE FROM agent_workbench_registered_route WHERE expires_at_ms <= ?", (now,)
                )
                if previous is None:
                    cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_registered_route")
                    if (await cursor.fetchone())[0] >= 10000:
                        raise WorkbenchRegistryError("registered_route_capacity", 503)
                    await self.saver.conn.execute(
                        "INSERT INTO agent_workbench_registered_route VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        (actor_user_id, session_id, run_id, invoke_trace_id, scope_binding_hash,
                         json.dumps(scope_json, ensure_ascii=False, separators=(",", ":")), uuid.uuid4().hex, now, now + 120000),
                    )
                cursor = await self.saver.conn.execute(
                    "SELECT registration_id, actor_user_id, session_id, run_id, invoke_trace_id, "
                    "scope_binding_hash, registered_at_ms, expires_at_ms "
                    "FROM agent_workbench_registered_route WHERE actor_user_id = ? AND session_id = ? AND run_id = ?",
                    (actor_user_id, session_id, run_id),
                )
                route = await cursor.fetchone()
                cursor = await self.saver.conn.execute(
                    "SELECT store_id, ledger_owner_id FROM agent_workbench_store WHERE id = 1"
                )
                identity = await cursor.fetchone()
                await self.saver.conn.commit()
                return WorkbenchStoreRegistration(*route, *identity)
            finally:
                await self.saver.conn.rollback()
    @staticmethod
    async def _settle_locked(operation) -> tuple[bool, bool]:
        """Hold the caller's saver lock until ONE operation actually finishes.

        Repeated cancellation only interrupts shield's waiter, never the queued
        rollback/close. This waits on the same task, not retrying database work.
        Return (succeeded, cancellation_observed); never leave a background task.
        """
        task = asyncio.ensure_future(operation)
        cancelled = False
        while not task.done():
            try:
                await asyncio.shield(task)
            except asyncio.CancelledError:
                cancelled = True
            except BaseException:
                # shield forwards a completed operation's error; result below
                # observes it without ever treating an unfinished task as done.
                pass
        try:
            task.result()
        except BaseException:
            return False, cancelled
        return True, cancelled

    @contextlib.asynccontextmanager
    async def _transaction(self):
        """Own saver.lock continuously from BEGIN through commit or safe rollback.

        No public saver/RunStore method may relock or self-commit inside here.
        Preserve cancellation, including one arriving during an error rollback,
        but do not propagate it until rollback/safe connection closure settles.
        """
        failed = cancelled = False
        failure_code = "JOURNAL_UNAVAILABLE"
        async with self.saver.lock:
            try:
                await self.saver.conn.execute("BEGIN IMMEDIATE")
                yield
                await self.saver.conn.commit()
            except BaseException as error:
                cancelled = isinstance(error, asyncio.CancelledError)
                rollback_ok, extra_cancel = await self._settle_locked(self.saver.conn.rollback())
                cancelled |= extra_cancel
                if not rollback_ok:
                    # Installed aiosqlite 0.22.1 close() invalidates the proxy in
                    # finally and waits for worker stop. Settle the WHOLE close
                    # before releasing this same lock; never report success.
                    _, close_cancel = await self._settle_locked(self.saver.conn.close())
                    cancelled |= close_cancel
                if isinstance(error, SecurityViolation) and rollback_ok:
                    if error.code in {"CALL_CONFLICT", "TIMEOUT", "JOURNAL_UNAVAILABLE"}:
                        failure_code = error.code
                if not isinstance(error, Exception) and not cancelled:
                    raise
                failed = True
            # Outside the handler, still holding the original lock. A later
            # cancellation is not silently converted to JOURNAL_UNAVAILABLE.
            if cancelled:
                raise asyncio.CancelledError()
        if failed:
            raise SecurityViolation(failure_code)

    async def _metadata(self, thread_id: str, key: str):
        cursor = await self.saver.conn.execute(
            "SELECT fingerprint, result_json FROM agent_call_commits "
            "WHERE thread_id = ? AND kind = ? AND call_id = ?",
            (thread_id, _LIFECYCLE_KIND, key))
        row = await cursor.fetchone()
        if row is None:
            return None
        value = json.loads(row[1])
        if not isinstance(value, dict) or row[0] != _private_hash(value):
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        return value

    async def _put_metadata(self, thread_id: str, key: str, value: dict) -> None:
        await self.saver.conn.execute(
            "INSERT INTO agent_call_commits VALUES (?, ?, ?, ?, ?) "
            "ON CONFLICT(thread_id, kind, call_id) DO UPDATE SET "
            "fingerprint = excluded.fingerprint, result_json = excluded.result_json",
            (thread_id, _LIFECYCLE_KIND, key, _private_hash(value), _private_json(value)))

    async def _lifecycle(self, thread_id: str):
        watermark = await self._metadata(thread_id, _WATERMARK_KEY)
        active = await self._metadata(thread_id, _ACTIVE_KEY)
        if watermark is not None and (
                set(watermark) != {"version", "epoch"} or type(watermark["version"]) is not int
                or watermark["version"] != 1 or type(watermark["epoch"]) is not int
                or not 1 <= watermark["epoch"] <= _MAX_EPOCH):
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        if active is not None:
            if (watermark is None or set(active) != {"version", "epoch", "state", "lease", "cleanupOwner"}
                    or type(active["version"]) is not int or active["version"] != 1
                    or type(active["epoch"]) is not int or active["epoch"] != watermark["epoch"]
                    or active["state"] not in {"active", "closing"}):
                raise SecurityViolation("JOURNAL_UNAVAILABLE")
            if active["state"] == "active" and active["cleanupOwner"] is not None:
                raise SecurityViolation("JOURNAL_UNAVAILABLE")
            if active["state"] == "closing" and (
                    type(active["cleanupOwner"]) is not str or len(active["cleanupOwner"]) != 32
                    or any(c not in "0123456789abcdef" for c in active["cleanupOwner"])):
                raise SecurityViolation("JOURNAL_UNAVAILABLE")
            if active["lease"] is not None:
                value = active["lease"]
                if not isinstance(value, dict) or set(value) != {f.name for f in dataclasses.fields(McpRunLease)}:
                    raise SecurityViolation("JOURNAL_UNAVAILABLE")
                lease = McpRunLease(**value)
                self._valid_lease(lease, corruption=True)
                if lease.thread_id != thread_id or lease.epoch != active["epoch"]:
                    raise SecurityViolation("JOURNAL_UNAVAILABLE")
        return watermark, active

    @staticmethod
    def _valid_lease(lease: McpRunLease, *, corruption: bool = False) -> None:
        code = "JOURNAL_UNAVAILABLE" if corruption else "CALL_CONFLICT"
        if (type(lease) is not McpRunLease or type(lease.actor_user_id) is not int
                or lease.actor_user_id <= 0 or type(lease.epoch) is not int
                or not 1 <= lease.epoch <= _MAX_EPOCH or type(lease.expires_at) is not int
                or not 1 <= lease.expires_at <= _MAX_EPOCH):
            raise SecurityViolation(code)
        for value in (lease.run_id, lease.session_id, lease.attempt_id, lease.scope_key, lease.agent_id):
            try:
                require_id(value)
            except SecurityViolation:
                raise SecurityViolation(code) from None
        if lease.thread_id != thread_id_for(lease.actor_user_id, lease.run_id):
            raise SecurityViolation(code)

    async def _check_lease(self, lease: McpRunLease) -> dict:
        self._valid_lease(lease)
        watermark, active = await self._lifecycle(lease.thread_id)
        if (watermark is None or active is None or active["state"] != "active"
                or watermark["epoch"] != lease.epoch or active["lease"] != dataclasses.asdict(lease)):
            raise SecurityViolation("CALL_CONFLICT")
        if int(time.time()) >= lease.expires_at:
            raise SecurityViolation("TIMEOUT")
        cursor = await self.saver.conn.execute(
            "SELECT thread_id, run_id, actor_user_id, session_id FROM agent_runs WHERE thread_id = ?",
            (lease.thread_id,))
        row = await cursor.fetchone()
        if (row is None or type(row[2]) is not int
                or tuple(row) != (lease.thread_id, lease.run_id, lease.actor_user_id, lease.session_id)):
            raise SecurityViolation("CALL_CONFLICT")
        return active

    async def _legacy_write(self, thread_id: str, lease: McpRunLease | None = None) -> None:
        watermark, active = await self._lifecycle(thread_id)
        if lease is not None:
            self._valid_lease(lease)
            if lease.thread_id != thread_id:
                raise SecurityViolation("CALL_CONFLICT")
            await self._check_lease(lease)
        elif active is not None:
            if active["state"] != "active" or active["lease"] is not None:
                raise SecurityViolation("CALL_CONFLICT")
        elif watermark is not None:
            raise SecurityViolation("CALL_CONFLICT")  # A cleaned-up generation cannot revive.

    async def _register(self, thread_id: str, run_id: str, actor_user_id: int,
                        session_id: str, operation_type: str, *, pin: dict | None = None):
        async with self._transaction():
            now = int(time.time())
            watermark, active = await self._lifecycle(thread_id)
            cursor = await self.saver.conn.execute(
                "SELECT 1 FROM agent_runs WHERE thread_id = ? UNION ALL "
                "SELECT 1 FROM agent_run_results WHERE thread_id = ?", (thread_id, thread_id))
            if active is not None or await cursor.fetchone():
                if pin is None:
                    return False
                raise SecurityViolation("CALL_CONFLICT")
            epoch = 1 if watermark is None else watermark["epoch"] + 1
            if epoch > _MAX_EPOCH:
                raise SecurityViolation("JOURNAL_UNAVAILABLE")
            lease = None
            if pin is not None:
                ttl_sec = pin["ttl_sec"]
                if type(ttl_sec) is not int or ttl_sec < 1 or now + ttl_sec > _MAX_EPOCH:
                    raise SecurityViolation("CALL_CONFLICT")
                lease = McpRunLease(thread_id, run_id, actor_user_id, session_id, epoch,
                                    pin["attempt_id"], pin["scope_key"], now + ttl_sec, pin["agent_id"])
                self._valid_lease(lease)
            await self.saver.conn.execute(
                "INSERT INTO agent_runs (thread_id,run_id,actor_user_id,session_id,operation_type,created_at,updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                (thread_id, run_id, int(actor_user_id), session_id, operation_type, now, now))
            await self._put_metadata(thread_id, _WATERMARK_KEY, {"version": 1, "epoch": epoch})
            await self._put_metadata(thread_id, _ACTIVE_KEY, {
                "version": 1, "epoch": epoch, "state": "active",
                "lease": None if lease is None else dataclasses.asdict(lease), "cleanupOwner": None})
            return True if lease is None else lease

    async def register_mcp(self, thread_id: str, run_id: str, actor_user_id: int,
                           session_id: str, operation_type: str, *, attempt_id: str,
                           scope_key: str, agent_id: str, ttl_sec: int) -> McpRunLease:
        """Trusted producer only: allocate and return a pin, never look up latest."""
        return await self._register(thread_id, run_id, actor_user_id, session_id, operation_type,
                                    pin={"attempt_id": attempt_id, "scope_key": scope_key,
                                         "agent_id": agent_id, "ttl_sec": ttl_sec})

    async def resume_mcp(self, lease: McpRunLease, *, expected_epoch: int,
                         old_attempt_id: str, new_attempt_id: str) -> McpRunLease:
        """Explicit old pin + epoch/attempt CAS; fixed expiry is never extended."""
        self._valid_lease(lease)
        require_id(old_attempt_id)
        require_id(new_attempt_id)
        if (type(expected_epoch) is not int or expected_epoch != lease.epoch
                or old_attempt_id != lease.attempt_id or new_attempt_id == old_attempt_id):
            raise SecurityViolation("CALL_CONFLICT")
        async with self._transaction():
            active = await self._check_lease(lease)
            resumed = dataclasses.replace(lease, attempt_id=new_attempt_id)
            active["lease"] = dataclasses.asdict(resumed)
            await self._put_metadata(lease.thread_id, _ACTIVE_KEY, active)
            return resumed

    async def _mcp_grant_proof(self, pin: McpGrantPin, digest: str,
                               producer: McpGrantProducer | None, *, issue: McpGrantIssue | None = None,
                               request_id: str | None = None,
                               reason: McpGrantRevokeReason | None = None) -> McpGrantProof:
        """No SQLite lock/transaction across verifier await; no default authority."""
        if producer is None:
            raise SecurityViolation("AUTHORITY_UNAVAILABLE")
        proof = None
        failed = False
        try:
            verifier_lease = McpRunLease(**dataclasses.asdict(pin))
            if issue is not None:
                candidate = await producer.verify_issue(
                    lease=verifier_lease, issue=_grant_owned(McpGrantIssue, issue), intent_digest=digest)
            else:
                if request_id is None or reason is None:
                    raise SecurityViolation("CALL_CONFLICT")
                candidate = await producer.verify_revoke(
                    lease=verifier_lease, request_id=request_id, reason=reason, intent_digest=digest)
            proof = _grant_owned(McpGrantProof, candidate)
            failed = (proof.pin != pin or proof.intent_digest != digest
                      or (issue is not None and proof.context != issue.context))
        except asyncio.CancelledError:
            raise
        except Exception:
            failed = True
        if failed or proof is None:
            raise SecurityViolation("AUTHORITY_UNAVAILABLE")
        self._mcp_grant_time(pin, proof=proof)  # Fresh AFTER verifier await; TIMEOUT stays explicit.
        return proof

    def _mcp_grant_time(self, pin: McpGrantPin, *, proof: McpGrantProof | None = None,
                        record: McpGrantRecord | None = None, require_active: bool = False) -> float:
        """Sample now, never move a fixed expiry. Expired records remain audit, not authority."""
        now = _grant_time(time.time())
        if now >= pin.expires_at or (proof is not None and now >= proof.run_deadline):
            raise SecurityViolation("TIMEOUT")
        if require_active:
            if (record is None or record.state != "active" or record.expires_at is None
                    or record.issue_proof is None):
                raise SecurityViolation("JOURNAL_UNAVAILABLE")
            if now >= min(record.expires_at, record.issue_proof.run_deadline):
                raise SecurityViolation("TIMEOUT")
        return now

    async def _mcp_grant_record(self, pin: McpGrantPin, *,
                                proof: McpGrantProof | None = None) -> McpGrantRecord | None:
        """Private SQL only inside the existing transaction. Corruption is not absence."""
        cursor = await self.saver.conn.execute(
            "SELECT fingerprint, result_json FROM agent_call_commits "
            "WHERE thread_id = ? AND kind = ? AND call_id = ?",
            (pin.thread_id, _GRANT_KIND, f"grant_e{pin.epoch}"))
        self._mcp_grant_time(pin, proof=proof)
        row = await cursor.fetchone()
        now = self._mcp_grant_time(pin, proof=proof)
        if row is None:
            return None
        record = None
        failed = False
        try:
            _grant_digest(row[0])
            if type(row[1]) is not str or len(row[1]) > _MAX_GRANT_JSON:
                raise SecurityViolation("CALL_CONFLICT")
            value = json.loads(row[1], object_pairs_hook=_grant_object)
            if row[0] != _private_hash(value):
                raise SecurityViolation("CALL_CONFLICT")
            record = _grant_record_row(value)
            if (row[0] != _private_hash(dataclasses.asdict(record))
                    or _grant_identity(record.pin) != _grant_identity(pin)
                    or (record.issued_at is not None and record.issued_at > now)
                    or (record.revoked_at is not None and record.revoked_at > now)):
                raise SecurityViolation("CALL_CONFLICT")
        except Exception:
            failed = True
        if failed or record is None:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        self._mcp_grant_time(pin, proof=proof)
        return record

    async def _put_mcp_grant_record(self, pin: McpGrantPin, record: McpGrantRecord,
                                    previous: McpGrantRecord | None = None) -> None:
        proof = record.issue_proof if record.state == "active" else record.revoke_proof
        if proof is None:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        self._mcp_grant_time(pin, proof=proof, record=record, require_active=record.state == "active")
        value = dataclasses.asdict(record)
        fingerprint, result_json = _private_hash(value), _private_json(value)
        if len(result_json) > _MAX_GRANT_JSON:
            raise SecurityViolation("CALL_CONFLICT")
        key = (pin.thread_id, _GRANT_KIND, f"grant_e{pin.epoch}")
        if previous is None:
            cursor = await self.saver.conn.execute(
                "INSERT INTO agent_call_commits (thread_id, kind, call_id, fingerprint, result_json) "
                "VALUES (?, ?, ?, ?, ?)", (*key, fingerprint, result_json))
        else:
            # BEGIN IMMEDIATE + lock-internal version check + exact old-row hash CAS.
            cursor = await self.saver.conn.execute(
                "UPDATE agent_call_commits SET fingerprint = ?, result_json = ? "
                "WHERE thread_id = ? AND kind = ? AND call_id = ? AND fingerprint = ?",
                (fingerprint, result_json, *key, _private_hash(dataclasses.asdict(previous))))
        self._mcp_grant_time(pin, proof=proof, record=record, require_active=record.state == "active")
        if cursor.rowcount != 1:
            raise SecurityViolation("CALL_CONFLICT")

    async def mcp_grant_issue(self, lease: McpRunLease, issue: McpGrantIssue, *,
                              expected_version: int,
                              producer: McpGrantProducer | None = None) -> McpGrantRecord:
        """First authorization only; exact original-epoch/attempt retry is not renewal."""
        _grant_int(expected_version, minimum=0)
        pin, issue = _grant_pin(lease), _grant_owned(McpGrantIssue, issue)
        if expected_version != 0 or issue.context.scope_key != pin.scope_key:
            raise SecurityViolation("CALL_CONFLICT")
        digest = _grant_issue_digest(pin, issue)
        proof = await self._mcp_grant_proof(pin, digest, producer, issue=issue)
        async with self._transaction():
            await self._check_lease(McpRunLease(**dataclasses.asdict(pin)))
            issued_at = self._mcp_grant_time(pin, proof=proof)
            if proof.pin != pin or proof.context != issue.context or proof.intent_digest != digest:
                raise SecurityViolation("CALL_CONFLICT")
            record = await self._mcp_grant_record(pin, proof=proof)
            self._mcp_grant_time(pin, proof=proof)
            if record is not None:
                if record.state != "active":
                    raise SecurityViolation("CALL_CONFLICT")
                self._mcp_grant_time(pin, proof=proof, record=record, require_active=True)
                if record.issue != issue or record.issue_proof != proof:
                    raise SecurityViolation("CALL_CONFLICT")
                # Original expected0 replay; no UPDATE/expiry/version change.
            else:
                # Anchor TTL once BEFORE lookup waits; delayed SQL cannot restart it.
                expires_at = min(issued_at + issue.ttl_seconds, pin.expires_at, proof.run_deadline)
                record = McpGrantRecord(1, issue, proof, issued_at, expires_at)
                self._mcp_grant_time(pin, proof=proof, record=record, require_active=True)
                await self._put_mcp_grant_record(pin, record)
            self._mcp_grant_time(pin, proof=proof, record=record, require_active=True)
        # __aexit__ awaited commit. A later TIMEOUT is a denial, NOT rollback of that commit.
        self._mcp_grant_time(pin, proof=proof, record=record, require_active=True)
        return record

    async def mcp_grant_read(self, lease: McpRunLease, *, expected_version: int) -> McpGrantReadResult:
        """Current explicit lease only. No latest pin, authority refresh or expiry extension."""
        _grant_int(expected_version, minimum=0)
        pin = _grant_pin(lease)
        async with self._transaction():
            await self._check_lease(McpRunLease(**dataclasses.asdict(pin)))
            self._mcp_grant_time(pin)
            record = await self._mcp_grant_record(pin)
            self._mcp_grant_time(pin)
            if record is None:
                if expected_version != 0:
                    raise SecurityViolation("CALL_CONFLICT")
            elif expected_version != record.version:
                raise SecurityViolation("CALL_CONFLICT")
        # Do not construct/return active before the commit await has actually completed.
        now = self._mcp_grant_time(pin)
        if record is None:
            return McpGrantReadResult("absent", 0)
        if record.state == "revoked":
            return McpGrantReadResult("revoked", record.version)
        expires_at, proof = record.expires_at, record.issue_proof
        if expires_at is None or proof is None:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        if now >= min(expires_at, proof.run_deadline):
            return McpGrantReadResult("expired", record.version)
        view = McpGrantReadResult("active", record.version, record)
        self._mcp_grant_time(pin, proof=proof, record=record, require_active=True)
        return view

    async def mcp_grant_revoke(self, lease: McpRunLease, *, expected_version: int,
                               request_id: str, reason: McpGrantRevokeReason,
                               producer: McpGrantProducer | None = None) -> McpGrantRecord:
        """CAS tombstone, including absent v0; exact original-CAS retry never increments."""
        _grant_int(expected_version, minimum=0)
        _grant_id(request_id)
        if type(reason) is not McpGrantRevokeReason:
            raise SecurityViolation("CALL_CONFLICT")
        pin = _grant_pin(lease)
        digest = _grant_revoke_digest(pin, request_id, reason)
        proof = await self._mcp_grant_proof(pin, digest, producer, request_id=request_id, reason=reason)
        async with self._transaction():
            await self._check_lease(McpRunLease(**dataclasses.asdict(pin)))
            self._mcp_grant_time(pin, proof=proof)
            if proof.pin != pin or proof.intent_digest != digest:
                raise SecurityViolation("CALL_CONFLICT")
            record = await self._mcp_grant_record(pin, proof=proof)
            now = self._mcp_grant_time(pin, proof=proof)
            if record is None:
                if expected_version != 0:
                    raise SecurityViolation("CALL_CONFLICT")
                revoked = McpGrantRecord(1, None, None, None, None,
                                         request_id, reason, proof, now)
            elif record.state == "revoked":
                if (expected_version != record.version - 1 or record.revoke_request_id != request_id
                        or record.revoke_reason != reason or record.revoke_proof != proof):
                    raise SecurityViolation("CALL_CONFLICT")
                revoked = record  # Replay still passes commit/post-commit time checks.
            else:
                original_proof = record.issue_proof
                if (expected_version != record.version or original_proof is None
                        or proof.run_deadline != original_proof.run_deadline):
                    raise SecurityViolation("CALL_CONFLICT")
                # An expired grant may be tombstoned only while lease/proof remain valid.
                revoked = dataclasses.replace(record, version=record.version + 1,
                                               revoke_request_id=request_id, revoke_reason=reason,
                                               revoke_proof=proof, revoked_at=now)
            if record is None or record.state != "revoked":
                await self._put_mcp_grant_record(pin, revoked, record)
            self._mcp_grant_time(pin, proof=proof)
        # A post-commit TIMEOUT does not undo the already durable tombstone.
        self._mcp_grant_time(pin, proof=proof)
        return revoked

    @staticmethod
    def _lease_binding(lease: McpRunLease, *, attempt_id: str | None = None) -> dict:
        return {"actorUserId": lease.actor_user_id, "sessionId": lease.session_id,
                "runId": lease.run_id, "agentId": lease.agent_id,
                "attemptId": lease.attempt_id if attempt_id is None else attempt_id,
                "scopeKey": lease.scope_key, "leaseEpoch": lease.epoch, "leaseExpiry": lease.expires_at}

    @classmethod
    def _claim_key(cls, lease: McpRunLease, call_id: str) -> str:
        binding = {k: v for k, v in cls._lease_binding(lease).items() if k != "attemptId"}
        return _private_hash({"version": 1, "binding": binding, "callId": call_id})

    @staticmethod
    def _mcp_inputs(call_id: str, fingerprint: str) -> None:
        require_id(call_id)
        if (type(fingerprint) is not str or len(fingerprint) != 64
                or any(c not in "0123456789abcdef" for c in fingerprint)):
            raise SecurityViolation("CALL_CONFLICT")

    @classmethod
    def _mcp_identity(cls, lease: McpRunLease, call_id: str, value, *, attempt_id: str) -> dict:
        binding = cls._lease_binding(lease, attempt_id=attempt_id)
        keys = set(binding) | {"callId", "serviceId", "toolId", "serviceVersion",
                               "schemaVersion", "argumentDigest"}
        if not isinstance(value, dict) or set(value) != keys:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        if any(value[k] != v or type(value[k]) is not type(v) for k, v in binding.items()):
            raise SecurityViolation("CALL_CONFLICT")
        if value["callId"] != call_id:
            raise SecurityViolation("CALL_CONFLICT")
        for key in ("callId", "serviceId", "toolId", "schemaVersion"):
            require_id(value[key])
        if type(value["serviceVersion"]) is not int or value["serviceVersion"] < 1:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        cls._mcp_inputs(call_id, value["argumentDigest"])
        return value

    @staticmethod
    def _identity_fingerprint(identity: dict) -> str:
        return _private_hash({"version": 1, "identity": {
            k: v for k, v in identity.items() if k != "attemptId"}})

    @classmethod
    def _mcp_event(cls, lease: McpRunLease, call_id: str, event, *, identity: dict | None = None,
                   attempt_id: str | None = None) -> dict:
        keys = {"runId", "attemptId", "agentId", "callId", "serviceId", "toolId",
                "classification", "status", "code", "dispatchCount", "latencyMs"}
        if not isinstance(event, dict) or set(event) != keys:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        expected = {"runId": lease.run_id, "attemptId": attempt_id or lease.attempt_id,
                    "agentId": lease.agent_id, "callId": call_id}
        if identity is not None:
            expected.update(serviceId=identity["serviceId"], toolId=identity["toolId"])
        if any(event[k] != v for k, v in expected.items()):
            raise SecurityViolation("CALL_CONFLICT")
        for key in ("serviceId", "toolId"):
            require_id(event[key])
        if (type(event["dispatchCount"]) is not int or event["dispatchCount"] not in (0, 1)
                or type(event["latencyMs"]) is not int or not 0 <= event["latencyMs"] < 2**63
                or type(event["classification"]) is not str
                or event["classification"] not in {"internal_read", "external_read", "unclassified"}
                or type(event["status"]) is not str or type(event["code"]) is not str):
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        return event

    @classmethod
    def _checked_claim(cls, lease: McpRunLease, call_id: str, fingerprint: str,
                       value, *, attempt_id: str) -> dict:
        if (not isinstance(value, dict) or set(value) != {"version", "identity", "fingerprint", "event"}
                or type(value["version"]) is not int or value["version"] != 1):
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        identity = cls._mcp_identity(lease, call_id, value["identity"], attempt_id=attempt_id)
        if value["fingerprint"] != fingerprint or cls._identity_fingerprint(identity) != fingerprint:
            raise SecurityViolation("CALL_CONFLICT")
        event = cls._mcp_event(lease, call_id, value["event"], identity=identity, attempt_id=attempt_id)
        if (event["status"] != "started" or event["code"] != "PENDING"
                or event["dispatchCount"] != 0 or event["classification"] not in {"internal_read", "external_read"}):
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        return value

    async def _receipt_row(self, thread_id: str, kind: str, key: str):
        cursor = await self.saver.conn.execute(
            "SELECT fingerprint, result_json FROM agent_call_commits "
            "WHERE thread_id = ? AND kind = ? AND call_id = ?", (thread_id, kind, key))
        return await cursor.fetchone()

    async def _write_receipt(self, thread_id: str, kind: str, key: str, value: dict) -> None:
        await self.saver.conn.execute(
            "INSERT OR IGNORE INTO agent_call_commits VALUES (?, ?, ?, ?, ?)",
            (thread_id, kind, key, key, _private_json(value)))
        row = await self._receipt_row(thread_id, kind, key)
        if row is None or row[0] != key or json.loads(row[1]) != value:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        if kind == _AUDIT_KIND and _private_hash(json.loads(row[1])) != key:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")

    async def _read_claim(self, lease: McpRunLease, call_id: str, fingerprint: str, attempt_id: str,
                          *, missing_code: str = "CALL_CONFLICT") -> dict:
        key = self._claim_key(lease, call_id)
        row = await self._receipt_row(lease.thread_id, _CLAIM_KIND, key)
        if row is None:
            raise SecurityViolation(missing_code)
        if row[0] != key:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        return self._checked_claim(lease, call_id, fingerprint, json.loads(row[1]), attempt_id=attempt_id)

    @staticmethod
    def _mcp_view(row, fingerprint: str, attempt_id: str) -> dict:
        if row is None:
            return {"status": "absent"}
        recorded, holder, status, raw = row
        if (type(recorded) is not str or type(holder) is not str or type(status) is not str
                or status not in {"claimed", "committed", "failed", "rejected"}):
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        require_id(holder)
        if recorded != fingerprint:
            return {"status": "conflict", "attemptId": holder}
        if status == "claimed":
            if raw is not None:
                raise SecurityViolation("JOURNAL_UNAVAILABLE")
            return {"status": "inflight" if holder == attempt_id else "unknown", "attemptId": holder}
        view = {"status": status, "attemptId": holder}
        if status == "committed":
            result = json.loads(raw)
            if not isinstance(result, dict) or not result:
                raise SecurityViolation("JOURNAL_UNAVAILABLE")
            view["result"] = result
        elif raw is not None:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        return view

    async def mcp_lookup(self, lease: McpRunLease, call_id: str, fingerprint: str) -> dict:
        async with self._transaction():
            await self._check_lease(lease)
            self._mcp_inputs(call_id, fingerprint)
            row = await self._call_row(lease.thread_id, call_id)
            view = self._mcp_view(row, fingerprint, lease.attempt_id)
            if row is None:
                if await self._receipt_row(lease.thread_id, _CLAIM_KIND, self._claim_key(lease, call_id)):
                    raise SecurityViolation("JOURNAL_UNAVAILABLE")
            elif view["status"] in {"inflight", "unknown", "committed", "failed", "rejected"}:
                receipt = await self._read_claim(lease, call_id, fingerprint, row[1],
                                                 missing_code="JOURNAL_UNAVAILABLE")
                if view["status"] == "committed" and view["result"].get("identity") != receipt["identity"]:
                    raise SecurityViolation("CALL_CONFLICT")
            return view

    async def mcp_claim(self, lease: McpRunLease, call_id: str, fingerprint: str, receipt: dict) -> dict:
        """Only a genuinely absent call can be claimed; there is no takeover."""
        async with self._transaction():
            await self._check_lease(lease)
            self._mcp_inputs(call_id, fingerprint)
            receipt = json.loads(_private_json(receipt))  # Owned snapshot across SQL awaits.
            self._checked_claim(lease, call_id, fingerprint, receipt, attempt_id=lease.attempt_id)
            row = await self._call_row(lease.thread_id, call_id)
            if row is not None:
                view = self._mcp_view(row, fingerprint, lease.attempt_id)
                if view["status"] != "conflict":
                    await self._read_claim(lease, call_id, fingerprint, row[1],
                                           missing_code="JOURNAL_UNAVAILABLE")
                return view
            key = self._claim_key(lease, call_id)
            if await self._receipt_row(lease.thread_id, _CLAIM_KIND, key):
                raise SecurityViolation("JOURNAL_UNAVAILABLE")
            cursor = await self.saver.conn.execute(
                "INSERT INTO agent_call_ledger VALUES (?, ?, ?, ?, 'claimed', NULL)",
                (lease.thread_id, call_id, fingerprint, lease.attempt_id))
            if cursor.rowcount != 1:
                raise SecurityViolation("CALL_CONFLICT")
            await self._write_receipt(lease.thread_id, _CLAIM_KIND, key, receipt)
            return {"status": "claimed", "attemptId": lease.attempt_id}

    async def mcp_finish(self, lease: McpRunLease, call_id: str, fingerprint: str, result: dict) -> bool:
        async with self._transaction():
            await self._check_lease(lease)
            self._mcp_inputs(call_id, fingerprint)
            row = await self._call_row(lease.thread_id, call_id)
            if row is None or tuple(row[:3]) != (fingerprint, lease.attempt_id, "claimed"):
                return False
            receipt = await self._read_claim(lease, call_id, fingerprint, lease.attempt_id)
            result = json.loads(_private_json(result))
            if (not isinstance(result, dict) or set(result) != {
                    "version", "identity", "classification", "result", "latencyMs", "replayable", "event"}
                    or type(result["version"]) is not int or result["version"] != 1
                    or result["replayable"] is not True or type(result["latencyMs"]) is not int
                    or not 0 <= result["latencyMs"] < 2**63):
                raise SecurityViolation("JOURNAL_UNAVAILABLE")
            identity = self._mcp_identity(lease, call_id, result["identity"], attempt_id=lease.attempt_id)
            event = self._mcp_event(lease, call_id, result["event"], identity=identity)
            if (identity != receipt["identity"] or result["classification"] != receipt["event"]["classification"]
                    or result["classification"] != event["classification"]):
                raise SecurityViolation("CALL_CONFLICT")
            if event["status"] != "succeeded" or event["code"] != "OK" or event["dispatchCount"] != 1:
                raise SecurityViolation("JOURNAL_UNAVAILABLE")
            cursor = await self.saver.conn.execute(
                "UPDATE agent_call_ledger SET status = 'committed', result_json = ? "
                "WHERE thread_id = ? AND call_id = ? AND fingerprint = ? AND attempt_id = ? AND status = 'claimed'",
                (_private_json(result), lease.thread_id, call_id, fingerprint, lease.attempt_id))
            if cursor.rowcount != 1:
                return False
            audit = {"version": 1, "binding": self._lease_binding(lease), "event": event,
                     "localReceiptCommitted": True}
            await self._write_receipt(lease.thread_id, _AUDIT_KIND, _private_hash(audit), audit)
            return True

    async def mcp_reject(self, lease: McpRunLease, call_id: str, event: dict, *, invalidate: bool) -> bool:
        async with self._transaction():
            await self._check_lease(lease)
            require_id(call_id)
            if type(invalidate) is not bool:
                raise SecurityViolation("CALL_CONFLICT")
            clean = self._mcp_event(lease, call_id, json.loads(_private_json(event)))
            if clean["status"] not in {"denied", "failed", "cancelled"} or clean["code"] in {"OK", "PENDING"}:
                raise SecurityViolation("CALL_CONFLICT")
            invalidated = False
            if invalidate:
                row = await self._call_row(lease.thread_id, call_id)
                if row is None or row[1] != lease.attempt_id:
                    raise SecurityViolation("CALL_CONFLICT")
                receipt = await self._read_claim(lease, call_id, row[0], lease.attempt_id)
                self._mcp_event(lease, call_id, clean, identity=receipt["identity"])
                if clean["classification"] != receipt["event"]["classification"]:
                    raise SecurityViolation("CALL_CONFLICT")
                if row[2] in {"claimed", "committed"}:
                    cursor = await self.saver.conn.execute(
                        "UPDATE agent_call_ledger SET status = 'rejected', result_json = NULL "
                        "WHERE thread_id = ? AND call_id = ? AND fingerprint = ? AND attempt_id = ? "
                        "AND status IN ('claimed', 'committed')",
                        (lease.thread_id, call_id, row[0], lease.attempt_id))
                    if cursor.rowcount != 1:
                        raise SecurityViolation("CALL_CONFLICT")
                    invalidated = True
                elif row[2] not in {"rejected", "failed"}:
                    raise SecurityViolation("CALL_CONFLICT")
            audit = {"version": 1, "binding": self._lease_binding(lease), "event": clean,
                     "requestedInvalidation": invalidate, "localReceiptInvalidated": invalidated}
            await self._write_receipt(lease.thread_id, _AUDIT_KIND, _private_hash(audit), audit)
            return invalidated

    async def commit(self, thread_id: str, kind: str, call_id: str,
                     fingerprint: str, result: dict) -> None:
        """First durable result wins; a changed fingerprint never replaces it.

        Callers must reauthorize before retrieving or exposing a cached result.
        This is a local receipt, not a remote exactly-once guarantee.
        """
        if _reserved_kind(kind):
            raise SecurityViolation("CALL_CONFLICT")
        async with self._transaction():
            await self._legacy_write(thread_id)
            await self.saver.conn.execute(
                "INSERT OR IGNORE INTO agent_call_commits VALUES (?, ?, ?, ?, ?)",
                (thread_id, kind, call_id, fingerprint, json.dumps(result, ensure_ascii=False)),
            )

    async def committed(self, thread_id: str, kind: str, call_id: str,
                        fingerprint: str) -> dict | None:
        if _reserved_kind(kind):
            raise SecurityViolation("CALL_CONFLICT")
        async with self.saver.lock:
            cursor = await self.saver.conn.execute(
                "SELECT result_json FROM agent_call_commits "
                "WHERE thread_id = ? AND kind = ? AND call_id = ? AND fingerprint = ?",
                (thread_id, kind, call_id, fingerprint),
            )
            row = await cursor.fetchone()
        return json.loads(row[0]) if row else None

    @staticmethod
    def _call_view(row, fingerprint: str, attempt_id: str) -> dict:
        """What a caller may know about a call record. Its result is only for the same call."""
        if row is None:
            return {"status": "absent"}
        recorded, holder, status, result = row
        if recorded != fingerprint:
            return {"status": "conflict", "attemptId": holder}
        if status == "claimed":
            # Another attempt's claim says the call may have been sent; it does not say it was.
            return {"status": "inflight" if holder == attempt_id else "unknown", "attemptId": holder}
        view = {"status": status, "attemptId": holder}
        if status == "committed":
            view["result"] = json.loads(result)
        return view

    async def _call_row(self, thread_id: str, call_id: str):
        cursor = await self.saver.conn.execute(
            "SELECT fingerprint, attempt_id, status, result_json FROM agent_call_ledger "
            "WHERE thread_id = ? AND call_id = ?", (thread_id, call_id))
        return await cursor.fetchone()

    async def call_state(self, thread_id: str, call_id: str, fingerprint: str, attempt_id: str) -> dict:
        """absent | inflight | unknown | committed | failed | rejected | conflict.

        `absent` means no attempt ever claimed the call. `unknown` means an earlier
        attempt claimed it and never recorded how it ended.
        """
        async with self._transaction():
            await self._legacy_write(thread_id)
            row = await self._call_row(thread_id, call_id)
            return self._call_view(row, fingerprint, attempt_id)

    async def claim_call(self, thread_id: str, call_id: str, fingerprint: str, attempt_id: str,
                         *, takeover: bool = False) -> dict:
        """Legacy non-MCP semantics, including its explicitly authorized takeover."""
        async with self._transaction():
            await self._legacy_write(thread_id)
            cursor = await self.saver.conn.execute(
                "INSERT OR IGNORE INTO agent_call_ledger VALUES (?, ?, ?, ?, 'claimed', NULL)",
                (thread_id, call_id, fingerprint, attempt_id))
            if cursor.rowcount == 1:
                return {"status": "claimed"}
            row = await self._call_row(thread_id, call_id)
            view = self._call_view(row, fingerprint, attempt_id)
            if (not takeover or view["status"] in ("committed", "inflight")
                    or (view["status"] == "rejected" and view["attemptId"] == attempt_id)):
                return view
            cursor = await self.saver.conn.execute(
                "UPDATE agent_call_ledger SET fingerprint = ?, attempt_id = ?, status = 'claimed', "
                "result_json = NULL WHERE thread_id = ? AND call_id = ? AND attempt_id = ? AND status = ?",
                (fingerprint, attempt_id, thread_id, call_id, row[1], row[2]))
            return {"status": "claimed"} if cursor.rowcount == 1 else view

    async def _close_call(self, thread_id: str, call_id: str, fingerprint: str, attempt_id: str,
                          status: str, result: dict | None) -> bool:
        async with self._transaction():
            await self._legacy_write(thread_id)
            cursor = await self.saver.conn.execute(
                "UPDATE agent_call_ledger SET status = ?, result_json = ? WHERE thread_id = ? AND call_id = ? "
                "AND fingerprint = ? AND attempt_id = ? AND status = 'claimed'",
                (status, None if result is None else json.dumps(result, ensure_ascii=False),
                 thread_id, call_id, fingerprint, attempt_id))
            return cursor.rowcount == 1

    async def finish_call(self, thread_id: str, call_id: str, fingerprint: str, attempt_id: str,
                          result: dict) -> bool:
        """Record the result. False when this attempt no longer holds the call."""
        return await self._close_call(thread_id, call_id, fingerprint, attempt_id, "committed", result)

    async def fail_call(self, thread_id: str, call_id: str, fingerprint: str, attempt_id: str) -> bool:
        """Record that the call was answered with a refusal, so it is known not to have succeeded."""
        return await self._close_call(thread_id, call_id, fingerprint, attempt_id, "failed", None)

    async def reject_call(self, thread_id: str, call_id: str, attempt_id: str) -> bool:
        """Withdraw this attempt's call, with any result it recorded. A late result cannot undo it."""
        async with self._transaction():
            await self._legacy_write(thread_id)
            cursor = await self.saver.conn.execute(
                "UPDATE agent_call_ledger SET status = 'rejected', result_json = NULL WHERE thread_id = ? "
                "AND call_id = ? AND attempt_id = ? AND status IN ('claimed', 'committed')",
                (thread_id, call_id, attempt_id))
            return cursor.rowcount == 1

    async def receipt_count(self, thread_id: str, kind: str) -> int:
        if _reserved_kind(kind):
            raise SecurityViolation("CALL_CONFLICT")
        async with self.saver.lock:
            cursor = await self.saver.conn.execute(
                "SELECT COUNT(*) FROM agent_call_commits WHERE thread_id = ? AND kind = ?",
                (thread_id, kind),
            )
            return (await cursor.fetchone())[0]

    async def accept_registered_workbench(self, transport: WorkbenchTransport,
            captured: WorkbenchRunSnapshot, control: WorkbenchResponse, manifest: WorkbenchResponse,
            snapshot_ids: tuple[str, ...], *, attempt_id: str, trace_id: str) -> WorkbenchRunOwner:
        if not isinstance(control, WorkbenchResponse):
            raise WorkbenchRegistryError("workbench_control_witness_not_provided", 403)
        transport.authenticate_execution(captured, control, manifest, snapshot_ids,
                                         attempt_id=attempt_id, trace_id=trace_id)
        request = captured.request
        thread_id = thread_id_for(request.actor.userId, request.runId)
        runtime = await self.bind_model_runtime(thread_id, attempt_id)
        if runtime.protocol != "workbench-v2" or runtime.producer_attempt_id != captured.producerAttemptId:
            raise WorkbenchRegistryError("workbench_registered_snapshot_changed", 403)
        record = await self.get(thread_id)
        if record is None or record.snapshot_json != captured.model_dump_json():
            raise WorkbenchRegistryError("workbench_registered_snapshot_changed", 403)
        from .efficiency.budgets import BudgetLimits
        limits = BudgetLimits()
        snapshot_hash = jcs_sha256(json.loads(record.snapshot_json))
        def execution_witness(response: WorkbenchResponse) -> dict[str, object]:
            return {"statusCode": response.status_code, "path": response.path, "requestNonce": response.request_nonce,
                "requestRaw": base64.b64encode(response.request_raw).decode(),
                "responseRaw": base64.b64encode(response.raw_body).decode(),
                "requestRawSHA256": hashlib.sha256(response.request_raw).hexdigest(),
                "responseRawSHA256": hashlib.sha256(response.raw_body).hexdigest(),
                "responseHeaders": {key: value for key, value in response.headers.items()
                    if key.lower().startswith("x-workbench-metadata-")}}
        authority = {"authorityVersion": 1, "actorUserId": runtime.actor_user_id, "sessionId": runtime.session_id,
            "runId": runtime.run_id, "attemptId": runtime.current_attempt_id, "producerAttemptId": runtime.producer_attempt_id,
            "traceId": trace_id, "manifestId": request.workbenchBootstrap.manifestId, "snapshotHash": snapshot_hash,
            "storeIdentity": {"identityVersion": 1, "issuer": "nexus-agent-backend", "storeId": runtime.store_id},
            "ledgerOwnerId": runtime.ledger_owner_id, "snapshotIds": list(snapshot_ids),
            "control": execution_witness(control), "manifest": execution_witness(manifest)}
        authority_raw = jcs_bytes(authority).decode()
        if len(authority_raw.encode()) > 262144:
            raise WorkbenchRegistryError("workbench_execution_authority_too_large", 413)
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(runtime, live=True)
                cursor = await self.saver.conn.execute("SELECT snapshot_json,attempt_id FROM agent_runs WHERE thread_id=?",
                    (thread_id,))
                if await cursor.fetchone() != (record.snapshot_json, attempt_id):
                    raise WorkbenchRegistryError("workbench_execution_authority_fence_changed", 409)
                transport.authenticate_execution(captured, control, manifest, snapshot_ids,
                    attempt_id=attempt_id, trace_id=trace_id)
                cursor = await self.saver.conn.execute("SELECT fingerprint,result_json FROM agent_call_commits "
                    "WHERE thread_id=? AND kind='workbench_execution_authority' AND call_id=?", (thread_id, attempt_id))
                previous = await cursor.fetchone()
                if previous is not None and (previous[0] != snapshot_hash or previous[1] != authority_raw):
                    raise WorkbenchRegistryError("workbench_execution_authority_conflict", 409)
                if previous is None:
                    await self.saver.conn.execute("INSERT INTO agent_call_commits VALUES(?,?,?,?,?)",
                        (thread_id, "workbench_execution_authority", attempt_id, snapshot_hash, authority_raw))
                await self.saver.conn.commit()
            finally:
                await self.saver.conn.rollback()
        policy = await self.committed(thread_id, "workbench_budget", "run", snapshot_hash)
        task_options = request.workbenchBootstrap.controlDefinition.taskRequest.options
        approved_calls = min(limits.max_model_calls, get_settings().max_iterations,
                             request.options.maxIterations, task_options.maxIterations)
        output_candidates = [limits.output_reserve_tokens, get_settings().max_output_tokens]
        for value in (request.options.maxOutputTokens, task_options.maxOutputTokens):
            if value is not None:
                output_candidates.append(value)
        approved_output = min(output_candidates)
        if policy is None:
            policy = {"calls": approved_calls, "output": approved_output,
                "context": limits.context_total_tokens, "deadline": record.created_at + limits.run_timeout_seconds}
            await self.commit(thread_id, "workbench_budget", "run", snapshot_hash, policy)
            policy = await self.committed(thread_id, "workbench_budget", "run", snapshot_hash)
        policy = {**policy,
                  "calls": min(policy["calls"], approved_calls),
                  "output": min(policy["output"], approved_output),
                  "context": min(policy["context"], limits.context_total_tokens)}
        return WorkbenchRunOwner(runtime, trace_id, request.workbenchBootstrap.manifestId,
            jcs_bytes(request.scope.model_dump(mode="json")).decode(), snapshot_hash, snapshot_ids,
            jcs_bytes(policy).decode(), control, transport, _WORKBENCH_EXECUTION_FACTORY)

    async def accept_workbench_system_input(self, owner: WorkbenchRunOwner, roles: WorkbenchResponse,
            caller: WorkbenchMcpContext, lease: WorkbenchResponse) -> WorkbenchSystemInput:
        verified = await owner.transport.authenticate_system(owner, roles, caller, lease)
        record = json.loads(verified.record_json)
        record["modelMessages"] = json.loads(verified.messages_json)
        record["modelTools"] = json.loads(verified.tools_json)
        raw = jcs_bytes(record).decode()
        if len(raw.encode()) > 262144:
            raise ModelLifecycleError("workbench_system_input_too_large")
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(owner.runtime, live=True)
                cursor = await self.saver.conn.execute("SELECT * FROM agent_workbench_system_input "
                    "WHERE thread_id=? AND node_id=? AND attempt_id=?",
                    (owner.runtime.thread_id, verified.node_id, owner.runtime.current_attempt_id))
                row = await cursor.fetchone()
                if row is not None and (row[4], row[5]) != (verified.fingerprint, raw):
                    raise ModelLifecycleError("workbench_system_input_conflict")
                if row is None:
                    cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_system_input")
                    if (await cursor.fetchone())[0] >= 10000:
                        raise ModelLifecycleError("workbench_system_input_capacity")
                    row = (uuid.uuid4().hex, owner.runtime.thread_id, verified.node_id,
                        owner.runtime.current_attempt_id, verified.fingerprint, raw, record["expiresAt"])
                    await self.saver.conn.execute("INSERT INTO agent_workbench_system_input VALUES(?,?,?,?,?,?,?)", row)
                await self.saver.conn.commit()
                return WorkbenchSystemInput(row[0], row[1], row[3], row[2], row[4], row[5],
                    verified.messages_json, verified.tools_json, owner.transport, verified.caller,
                    verified.role_response, verified.lease_response, _WORKBENCH_SYSTEM_FACTORY)
            finally:
                await self.saver.conn.rollback()

    async def _require_system_input(self, owner: ModelRuntimeOwner, binding: WorkbenchSystemInput,
                                    *, dispatch: bool) -> dict[str, object]:
        cursor = await self.saver.conn.execute("SELECT * FROM agent_workbench_system_input WHERE binding_id=?", (binding.binding_id,))
        row = await cursor.fetchone()
        if (row is None or row[:6] != (binding.binding_id, binding.thread_id, binding.node_id,
                binding.entry_attempt_id, binding.fingerprint, binding.record_json)
                or (owner.thread_id, owner.current_attempt_id, owner.protocol) !=
                   (binding.thread_id, binding.entry_attempt_id, "workbench-v2")):
            raise ModelLifecycleError("workbench_system_input_binding_mismatch")
        if dispatch and row[6] <= int(time.time() * 1000):
            raise ModelLifecycleError("workbench_system_input_expired")
        return json.loads(row[5])

    async def claim_workbench_system_lifecycle(self, owner: ModelRuntimeOwner, call_id: str,
            fingerprint: str, binding: WorkbenchSystemInput) -> ModelLifecycleReceipt:
        caller = binding.caller_context.caller_request
        current = await binding.transport.confirm_caller(caller, actor_user_id=owner.actor_user_id,
            trace_id=caller["traceId"], expected_binding_hash=binding.caller_context.caller_binding_hash)
        record = json.loads(binding.record_json)
        if (fingerprint != binding.fingerprint or current.response.body["permitKind"] != "system"
                or current.authorization_partition_hash != record["authorizationPartitionHash"]
                or any(current.response.body[key] != record[key] for key in ("authorityVersion", "projectionId"))):
            raise ModelLifecycleError("workbench_system_caller_authority_changed")
        return await self._claim_model_lifecycle(owner, call_id, fingerprint, binding=binding,
            caller_expires_at=current.response.body["expiresAt"])

    async def save_workbench_graph(self, owner: WorkbenchRunOwner, roles: WorkbenchResponse,
                                  state: dict[str, object]) -> None:
        plan = owner.transport.authenticate_roles(owner, roles)
        raw = jcs_bytes(state).decode()
        if len(raw.encode()) > 1048576:
            raise WorkbenchRegistryError("workbench_graph_checkpoint_too_large", 413)
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(owner.runtime, live=True)
                cursor = await self.saver.conn.execute("SELECT attempt_id,plan_hash,version FROM agent_workbench_graph WHERE thread_id=?",
                                                      (owner.runtime.thread_id,))
                previous = await cursor.fetchone()
                if previous is not None and previous[1] != plan["planHash"]:
                    cursor = await self.saver.conn.execute("SELECT plan_json FROM agent_workbench_graph WHERE thread_id=?", (owner.runtime.thread_id,))
                    old_plan = json.loads((await cursor.fetchone())[0])
                    if old_plan["planPhase"] != "system" or plan["planPhase"] != "logical":
                        raise WorkbenchRegistryError("workbench_graph_plan_conflict", 409)
                await self.saver.conn.execute("INSERT INTO agent_workbench_graph VALUES(?,?,?,?,?,?,?) "
                    "ON CONFLICT(thread_id) DO UPDATE SET attempt_id=excluded.attempt_id,plan_hash=excluded.plan_hash,"
                    "plan_json=excluded.plan_json,state_json=excluded.state_json,version=excluded.version",
                    (owner.runtime.thread_id, owner.runtime.current_attempt_id, owner.snapshot_hash, plan["planHash"],
                     jcs_bytes(plan).decode(), raw, 1 if previous is None else previous[2] + 1))
                await self.saver.conn.commit()
            finally:
                await self.saver.conn.rollback()

    async def workbench_graph(self, owner: WorkbenchRunOwner) -> tuple[dict[str, object], dict[str, object]] | None:
        async with self.saver.lock:
            await self._require_model_runtime(owner.runtime, live=True)
            cursor = await self.saver.conn.execute("SELECT snapshot_hash,plan_json,state_json FROM agent_workbench_graph WHERE thread_id=?",
                                                  (owner.runtime.thread_id,))
            row = await cursor.fetchone()
            if row is None:
                return None
            if row[0] != owner.snapshot_hash:
                raise WorkbenchRegistryError("workbench_graph_snapshot_changed", 403)
            return json.loads(row[1]), json.loads(row[2])

    async def allocate_workbench_graph_call(self, owner: WorkbenchRunOwner, call_id: str,
            binding: WorkbenchModelInput | WorkbenchSystemInput) -> None:
        record = json.loads(binding.record_json)
        node_id = binding.node_id if isinstance(binding, WorkbenchSystemInput) else record["receipt"]["nodeId"]
        if binding.thread_id != owner.runtime.thread_id:
            raise ModelLifecycleError("workbench_graph_call_foreign")
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(owner.runtime, live=True)
                if isinstance(binding, WorkbenchModelInput):
                    await self._require_owned_input(owner.runtime, binding, dispatch=False)
                    cursor = await self.saver.conn.execute("SELECT call_id FROM agent_workbench_input_model_call WHERE binding_id=?",
                                                          (binding.binding_id,))
                else:
                    cursor = await self.saver.conn.execute("SELECT runtime_call_id FROM agent_workbench_graph_call "
                        "WHERE thread_id=? AND binding_id=?", (owner.runtime.thread_id, binding.binding_id))
                bound = await cursor.fetchone()
                cursor = await self.saver.conn.execute("SELECT node_id,binding_id,attempt_id,fingerprint FROM agent_workbench_graph_call WHERE thread_id=? AND call_id=?",
                                                      (owner.runtime.thread_id, call_id))
                existing = await cursor.fetchone()
                if existing is not None:
                    if existing != (node_id, binding.binding_id, binding.entry_attempt_id, binding.fingerprint):
                        raise ModelLifecycleError("workbench_graph_call_conflict")
                    await self.saver.conn.commit()
                    return
                cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_graph_call")
                if (await cursor.fetchone())[0] >= 10000:
                    raise ModelLifecycleError("workbench_graph_call_capacity")
                await self.saver.conn.execute("INSERT OR IGNORE INTO agent_workbench_graph_call VALUES(?,?,?,?,?,?,?,?,?,NULL)",
                    (owner.runtime.thread_id, call_id, node_id, binding.binding_id, binding.entry_attempt_id,
                     binding.fingerprint, "system" if isinstance(binding, WorkbenchSystemInput) else "data",
                     None if bound is None else bound[0], "allocated" if bound is None else "claimed"))
                cursor = await self.saver.conn.execute("SELECT node_id,binding_id,attempt_id,fingerprint FROM agent_workbench_graph_call WHERE thread_id=? AND call_id=?",
                                                      (owner.runtime.thread_id, call_id))
                if await cursor.fetchone() != (node_id, binding.binding_id, binding.entry_attempt_id, binding.fingerprint):
                    raise ModelLifecycleError("workbench_graph_call_conflict")
                await self.saver.conn.commit()
            finally:
                await self.saver.conn.rollback()

    async def claim_workbench_graph_call(self, owner: WorkbenchRunOwner, call_id: str,
                                         binding: WorkbenchModelInput | WorkbenchSystemInput | None = None) -> None:
        checked = None
        if isinstance(binding, WorkbenchModelInput):
            checked = await self.recheck_workbench_model_input(owner.runtime, binding, list(owner.snapshot_ids))
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(owner.runtime, live=True)
                cursor = await self.saver.conn.execute("SELECT binding_id,attempt_id,fingerprint,kind,state FROM agent_workbench_graph_call "
                    "WHERE thread_id=? AND call_id=?", (owner.runtime.thread_id, call_id))
                graph_call = await cursor.fetchone()
                if graph_call is None or graph_call[1] != owner.runtime.current_attempt_id or graph_call[4] != "allocated":
                    raise ModelLifecycleError("workbench_graph_call_already_claimed")
                if graph_call[3] == "data":
                    if (not isinstance(binding, WorkbenchModelInput) or checked is None
                            or (graph_call[0], graph_call[1], graph_call[2]) !=
                               (binding.binding_id, binding.entry_attempt_id, binding.fingerprint)):
                        raise ModelLifecycleError("workbench_model_input_binding_mismatch")
                    await self._require_owned_input(owner.runtime, binding, dispatch=True)
                    current_step = await self._read_workbench_step(binding.thread_id, binding.step_id)
                    self._require_workbench_lease_recheck(owner.runtime, binding, current_step, checked)
                elif binding is not None and graph_call[0] != binding.binding_id:
                    raise ModelLifecycleError("workbench_graph_call_binding_mismatch")
                cursor = await self.saver.conn.execute(
                    "SELECT result_json FROM agent_call_commits "
                    "WHERE thread_id=? AND kind='workbench_budget' AND call_id='run'",
                    (owner.runtime.thread_id,))
                policy_row = await cursor.fetchone()
                if policy_row is None:
                    raise ModelLifecycleError("workbench_budget_policy_not_provided")
                persisted_policy = json.loads(policy_row[0])
                owner_policy = json.loads(owner.policy_json)
                cursor = await self.saver.conn.execute(
                    "SELECT snapshot_json FROM agent_runs WHERE thread_id=?", (owner.runtime.thread_id,))
                snapshot_row = await cursor.fetchone()
                if snapshot_row is None or not snapshot_row[0]:
                    raise ModelLifecycleError("workbench_snapshot_not_provided")
                from .efficiency.budgets import BudgetLimits
                snapshot = WorkbenchRunSnapshot.model_validate_json(snapshot_row[0])
                task_options = snapshot.request.workbenchBootstrap.controlDefinition.taskRequest.options
                call_limit = min(persisted_policy["calls"], owner_policy["calls"], BudgetLimits().max_model_calls,
                                 get_settings().max_iterations, snapshot.request.options.maxIterations,
                                 task_options.maxIterations)
                cursor = await self.saver.conn.execute(
                    "SELECT COUNT(*) FROM agent_workbench_graph_call WHERE thread_id=? AND state='claimed'",
                    (owner.runtime.thread_id,))
                claimed_graph_calls = (await cursor.fetchone())[0]
                if claimed_graph_calls >= call_limit:
                    raise BudgetLimited("model-call-limit", limit=call_limit, observed=claimed_graph_calls)
                cursor = await self.saver.conn.execute(
                    "SELECT COUNT(*) FROM agent_model_lifecycle "
                    "WHERE thread_id=? AND call_id NOT IN ("
                    "SELECT runtime_call_id FROM agent_workbench_graph_call "
                    "WHERE thread_id=? AND runtime_call_id IS NOT NULL)",
                    (owner.runtime.thread_id, owner.runtime.thread_id))
                unbound_lifecycle_calls = (await cursor.fetchone())[0]
                if claimed_graph_calls + unbound_lifecycle_calls > call_limit:
                    raise BudgetLimited("model-call-limit", limit=call_limit,
                                        observed=claimed_graph_calls + unbound_lifecycle_calls)
                cursor = await self.saver.conn.execute("UPDATE agent_workbench_graph_call SET state='claimed' "
                    "WHERE thread_id=? AND call_id=? AND attempt_id=? AND binding_id=? AND fingerprint=? "
                    "AND state='allocated' AND runtime_call_id IS NULL",
                    (owner.runtime.thread_id, call_id, graph_call[1], graph_call[0], graph_call[2]))
                if cursor.rowcount != 1:
                    raise ModelLifecycleError("workbench_graph_call_already_claimed")
                await self.saver.conn.commit()
            finally:
                await self.saver.conn.rollback()

    async def bind_workbench_graph_call(self, owner: WorkbenchRunOwner, call_id: str,
                                       receipt: ModelLifecycleReceipt) -> None:
        if receipt.owner != owner.runtime:
            raise ModelLifecycleError("workbench_graph_runtime_call_foreign")
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(owner.runtime, live=True)
                cursor = await self.saver.conn.execute("UPDATE agent_workbench_graph_call SET runtime_call_id=? "
                    "WHERE thread_id=? AND call_id=? AND attempt_id=? AND fingerprint=? AND state='claimed' AND runtime_call_id IS NULL",
                    (receipt.call_id, owner.runtime.thread_id, call_id, receipt.owner.current_attempt_id, receipt.fingerprint))
                if cursor.rowcount != 1:
                    raise ModelLifecycleError("workbench_graph_runtime_call_conflict")
                await self.saver.conn.commit()
            finally:
                await self.saver.conn.rollback()

    async def query_workbench_graph_call(self, owner: WorkbenchRunOwner, call_id: str,
            context: WorkbenchMcpContext) -> dict[str, object]:
        context = await owner.transport.confirm_caller(context.caller_request,
            actor_user_id=owner.runtime.actor_user_id, trace_id=owner.trace_id,
            expected_binding_hash=context.caller_binding_hash)
        caller = context.caller_request
        if any(caller[key] != value for key, value in (("actorUserId", owner.runtime.actor_user_id),
                ("sessionId", owner.runtime.session_id), ("runId", owner.runtime.run_id),
                ("attemptId", owner.runtime.current_attempt_id), ("traceId", owner.trace_id),
                ("manifestId", owner.manifest_id))):
            raise ModelLifecycleError("workbench_graph_caller_foreign")
        async with self.saver.lock:
            await self._require_model_runtime(owner.runtime, live=True)
            cursor = await self.saver.conn.execute("SELECT * FROM agent_workbench_graph_call WHERE thread_id=? AND call_id=?",
                                                  (owner.runtime.thread_id, call_id))
            row = await cursor.fetchone()
            if row is None:
                return {"status": "unknown", "reason": "workbench_graph_call_not_registered"}
            if row[2] != context.caller_request["nodeId"]:
                raise ModelLifecycleError("workbench_graph_call_foreign")
            if row[7] is None:
                return {"status": "absent" if row[8] == "allocated" else
                    ("inflight" if row[4] == owner.runtime.current_attempt_id else "unknown"),
                    "everClaimed": row[8] != "allocated", "dispatchReceiptExists": False}
            cursor = await self.saver.conn.execute("SELECT * FROM agent_model_lifecycle WHERE thread_id=? AND call_id=?",
                                                  (owner.runtime.thread_id, row[7]))
            actual = await cursor.fetchone()
            if actual is None:
                return {"status": "unknown", "reason": "workbench_model_lifecycle_not_provided"}
            lifecycle = self._model_receipt(actual)
            if lifecycle.fingerprint != row[5] or lifecycle.owner.current_attempt_id != row[4]:
                raise ModelLifecycleError("workbench_graph_runtime_call_conflict")
            if row[6] == "data":
                closed = await self._closed_workbench_input_evidence(context.caller_request, binding_id=row[3])
                if isinstance(closed, str) or closed["state"] != "closed_candidate":
                    return {"status": "unknown", "reason": "workbench_closed_model_evidence_not_provided" if isinstance(closed, str) else closed["reason"]}
                return {"status": "committed", "response": closed["modelResult"], "closedEvidence": closed}
            if lifecycle.ack is None or lifecycle.ack.response_observation not in {"http_response", "sdk_protocol"}:
                return {"status": "unknown", "reason": "workbench_provider_ack_not_observed"}
            cursor = await self.saver.conn.execute("SELECT record_json FROM agent_workbench_system_input WHERE binding_id=?", (row[3],))
            system_row = await cursor.fetchone()
            if system_row is None:
                return {"status": "unknown", "reason": "workbench_system_input_not_provided"}
            system = json.loads(system_row[0])
            if (context.response.body["permitKind"] != "system" or caller["scope"] != system["scope"]
                    or context.authorization_partition_hash != system["authorizationPartitionHash"]):
                raise ModelLifecycleError("workbench_system_read_authority_changed")
            if (lifecycle.ack.outcome != "accepted" or lifecycle.transport_state != "closed" or lifecycle.ended_at_ms is None
                    or lifecycle.ack.response_observation == "http_response" and lifecycle.ack.http_status is None
                    or lifecycle.ack.http_status is not None and not 200 <= lifecycle.ack.http_status < 300
                    or lifecycle.send_entered_at_ms is None
                    or not lifecycle.claimed_at_ms <= lifecycle.send_entered_at_ms < system["expiresAt"]
                    or not lifecycle.send_entered_at_ms <= lifecycle.ack.observed_at_ms <= lifecycle.ended_at_ms
                    or row[9] is None):
                return {"status": "unknown", "reason": "workbench_system_model_not_closed"}
            result = json.loads(row[9])
            if result["kind"] != "ModelResponse" or not result["text"] or result["endKind"] != "eof" or result["errorCode"] is not None or result["finishReason"] != "stop" or result["toolCalls"]:
                return {"status": "unknown", "reason": "workbench_system_model_incomplete"}
            return {"status": "committed", "response": result}

    async def record_workbench_system_result(self, owner: ModelRuntimeOwner, receipt: ModelLifecycleReceipt,
            binding: WorkbenchSystemInput, result: WorkbenchModelResult) -> None:
        raw = jcs_bytes({"kind": "ModelResponse", "text": result.text, "toolCalls": json.loads(result.tool_calls_json),
            "finishReason": result.finish_reason, "errorCode": result.error_code, "endKind": result.end_kind}).decode()
        async with self.saver.lock:
            await self._require_model_runtime(owner, live=True)
            cursor = await self.saver.conn.execute("UPDATE agent_workbench_graph_call SET result_json=? "
                "WHERE thread_id=? AND binding_id=? AND runtime_call_id=? AND fingerprint=? AND attempt_id=? "
                "AND kind='system' AND (result_json IS NULL OR result_json=?)",
                (raw, owner.thread_id, binding.binding_id, receipt.call_id, receipt.fingerprint, owner.current_attempt_id, raw))
            if cursor.rowcount != 1:
                raise ModelLifecycleError("workbench_system_result_conflict")
            await self.saver.conn.commit()

    @staticmethod
    def _summary_sources(sources: list[dict[str, object]]) -> list[dict[str, object]]:
        stable = []
        for source in sorted(sources, key=lambda item: tuple(item[key] for key in
                ("chatId", "messageId", "contentRevision", "bodySha256", "startByte", "endByte"))):
            if (stable and all(stable[-1][key] == source[key] for key in
                    ("chatId", "messageId", "contentRevision", "bodySha256"))
                    and source["startByte"] <= stable[-1]["endByte"]):
                stable[-1]["endByte"] = max(stable[-1]["endByte"], source["endByte"])
                continue
            stable.append(dict(source))
        return stable

    @staticmethod
    def _summary_payload(text: str, sources: list[dict[str, object]], declared: int) -> bytes:
        def unique_fields(pairs):
            fields = {}
            for name, value in pairs:
                if name in fields:
                    raise ValueError("duplicate_field")
                fields[name] = value
            return fields

        try:
            payload = json.loads(text, object_pairs_hook=unique_fields,
                parse_constant=lambda value: (_ for _ in ()).throw(ValueError("nonfinite_number")))
            if (not isinstance(payload, dict) or set(payload) != {"outputSchemaVersion", "themes", "decisions",
                    "risks", "todos", "unknowns", "sourceRefs", "coverage"}
                    or payload["outputSchemaVersion"] != "wb-summary-1"):
                raise ValueError("summary_recipe_required")
            citations = payload["sourceRefs"]
            if not isinstance(citations, list) or len(citations) > 32768:
                raise ValueError("summary_citations_invalid")
            for source in citations:
                if (not isinstance(source, dict) or set(source) != {"chatId", "messageId", "contentRevision",
                        "bodySha256", "startByte", "endByte"}
                        or any(type(source[key]) is not int for key in
                            ("chatId", "messageId", "contentRevision", "startByte", "endByte"))
                        or not any(all(source[key] == owned[key] for key in
                            ("chatId", "messageId", "contentRevision", "bodySha256"))
                            and owned["startByte"] <= source["startByte"] < source["endByte"] <= owned["endByte"]
                            for owned in sources)):
                    raise ValueError("summary_citation_foreign")
            for name in ("themes", "decisions", "risks", "todos", "unknowns"):
                items = payload[name]
                if not isinstance(items, list) or len(items) > 1024:
                    raise ValueError("summary_items_invalid")
                for item in items:
                    keys = {"task", "owner", "dueAt", "sourceRefIndexes"} if name == "todos" else {"text", "sourceRefIndexes"}
                    if not isinstance(item, dict) or set(item) != keys:
                        raise ValueError("summary_item_invalid")
                    for key in keys - {"sourceRefIndexes"}:
                        if name == "todos" and key in {"owner", "dueAt"} and item[key] is None:
                            continue
                        if not isinstance(item[key], str) or not item[key].strip() or len(item[key]) > 8192:
                            raise ValueError("summary_item_text_invalid")
                    indexes = item["sourceRefIndexes"]
                    if (not isinstance(indexes, list) or not indexes or len(indexes) > 32768
                            or any(type(index) is not int or not 0 <= index < len(citations) for index in indexes)
                            or len(set(indexes)) != len(indexes)):
                        raise ValueError("summary_citation_index_invalid")
            coverage = {"inputSourceRefsHash": jcs_sha256(sources), "declaredInputCount": declared,
                "receivedInputCount": declared, "complete": True, "incompleteReasons": []}
            declared_coverage = payload["coverage"]
            if (not isinstance(declared_coverage, dict) or declared_coverage != coverage
                    or type(declared_coverage["complete"]) is not bool
                    or any(type(declared_coverage[key]) is not int for key in ("declaredInputCount", "receivedInputCount"))
                    or not 0 <= declared <= 72):
                raise ValueError("summary_coverage_incomplete")
            raw = jcs_bytes(payload)
            if len(raw) > 65536:
                raise ValueError("summary_payload_too_large")
            return raw
        except (ValueError, TypeError, KeyError, OverflowError) as error:
            raise ModelLifecycleError("workbench_typed_summary_payload_invalid") from error

    async def workbench_input_parents(self, step: WorkbenchOwnedInputStep, material: InputMaterial,
                                      roles: WorkbenchResponse) -> tuple[WorkbenchOwnedSummary, ...]:
        """Hydrate parent bodies only from this physical, registered durable store.

        The signed Java I owns the binding order and semantic hashes. A local
        node text, committed ModelResponse, or receipt digest is not a body.
        """
        bindings = json.loads(material.parent_bindings_json)
        semantics = material.frame["orderedParentSummaries"]
        if len(bindings) != len(semantics):
            raise WorkbenchRegistryError("workbench_parent_order_mismatch", 403)
        if not bindings:
            return ()
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN")
            try:
                if await self._read_workbench_step(step.thread_id, step.step_id) != step:
                    raise WorkbenchRegistryError("workbench_parent_receiver_fence_changed", 409)
                cursor = await self.saver.conn.execute("SELECT plan_hash,plan_json FROM agent_workbench_graph "
                    "WHERE thread_id=? AND attempt_id=?", (step.thread_id, step.entry_attempt_id))
                graph = await cursor.fetchone()
                if graph is None or graph[0] != json.loads(roles.request_raw)["planHash"]:
                    raise WorkbenchRegistryError("workbench_parent_plan_mismatch", 403)
                definition = next((node for node in json.loads(graph[1])["nodes"] if node["nodeId"] == step.node_id), None)
                if definition is None:
                    raise WorkbenchRegistryError("workbench_parent_receiver_not_owned", 403)
                registered = json.loads(step.record_json)["registeredRun"]
                parents = []
                for index, (binding, semantic) in enumerate(zip(bindings, semantics)):
                    if binding["bindingIndex"] != index:
                        raise WorkbenchRegistryError("workbench_parent_order_mismatch", 403)
                    parent = await self._read_workbench_summary(step.thread_id, binding["resultRef"]["resultId"], finished=True)
                    receipt = parent.receipt
                    if ((parent.store_id, parent.ledger_owner_id, parent.plan_hash) !=
                            (registered["storeId"], registered["ledgerOwnerId"], graph[0])
                            or receipt["resultRef"] != binding["resultRef"] or receipt["receiptDigest"] != binding["receiptDigest"]
                            or any(receipt[key] != binding[other] for key, other in (("nodeId", "producerNodeId"),
                                ("summaryNodeId", "producerSummaryNodeId"), ("unitRouteHash", "producerUnitRouteHash")))
                            or any(receipt[key] != semantic[key] for key in
                                ("outputSchemaVersion", "semanticPayloadSha256", "stableSourceRefsHash"))
                            or receipt["resultState"] != "complete"):
                        raise WorkbenchRegistryError("workbench_parent_durable_binding_mismatch", 403)
                    if binding["edgeKind"] == "internal_unit":
                        if (receipt["nodeId"] != step.node_id or receipt["summaryNodeId"] == step.summary_node_id
                                or binding["logicalInputRefIndex"] is not None):
                            raise WorkbenchRegistryError("workbench_parent_internal_scope_mismatch", 403)
                    elif binding["edgeKind"] == "logical_result":
                        logical = binding["logicalInputRefIndex"]
                        if (type(logical) is not int or not 0 <= logical < len(definition["inputRefs"])
                                or receipt["nodeId"] not in definition["parentIds"]
                                or definition["inputRefs"][logical].get("kind") != "node_result"
                                or definition["inputRefs"][logical].get("nodeId") != receipt["nodeId"]
                                or definition["inputRefs"][logical].get("outputSchemaVersion", "wb-summary-1") != receipt["outputSchemaVersion"]
                                or json.loads(parent.finish_json)["response"]["logicalOutput"] is None):
                            raise WorkbenchRegistryError("workbench_parent_logical_scope_mismatch", 403)
                    else:
                        raise WorkbenchRegistryError("workbench_parent_relation_invalid", 403)
                    parents.append(parent)
                return tuple(parents)
            finally:
                await self.saver.conn.rollback()

    async def prepare_workbench_summary_finish(self, owner: WorkbenchRunOwner, original: WorkbenchModelInput,
            call_id: str | None, request: dict[str, object] | None = None) -> tuple[WorkbenchOwnedSummary | None, dict[str, object] | None]:
        """Read or CAS-seal the exact original-owner request before any finish RPC."""
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(owner.runtime, live=True)
                await self._require_owned_input(owner.runtime, original, dispatch=False)
                cursor = await self.saver.conn.execute("SELECT result_id,version,provenance_json FROM agent_workbench_summary_result "
                    "WHERE thread_id=? AND binding_id=? AND store_id=? AND ledger_owner_id=? AND attempt_id=?",
                    (owner.runtime.thread_id, original.binding_id, owner.runtime.store_id,
                     owner.runtime.ledger_owner_id, owner.runtime.current_attempt_id))
                row = await cursor.fetchone()
                if row is None:
                    if request is not None:
                        raise ModelLifecycleError("workbench_summary_finish_winner_missing")
                    return None, None
                summary = await self._read_workbench_summary(owner.runtime.thread_id, row[0], finished=False)
                provenance = json.loads(summary.provenance_json)
                receipt = summary.receipt
                cache_evidence = provenance.get("cacheHit", {})
                producer_binding = ((receipt.get("producerKind") == "model_call" and call_id is not None
                    and provenance.get("graphCallId") == call_id)
                    or (receipt.get("producerKind") == "cache_hit" and call_id is None
                    and cache_evidence.get("receipt", {}).get("cacheHitReceiptId") == receipt.get("cacheHitReceiptId")
                    and cache_evidence.get("leaseId") == receipt.get("cacheHitLeaseId")
                    and cache_evidence.get("holderId") == receipt.get("cacheHitHolderId")
                    and cache_evidence.get("leaseVersion") == receipt.get("cacheHitLeaseVersion")
                    and cache_evidence.get("ownerTokenHash") == receipt.get("cacheHitOwnerTokenHash")))
                original_step = provenance["input"]["stepEvidence"]["stepContext"]
                cursor = await self.saver.conn.execute("SELECT plan_hash FROM agent_workbench_graph WHERE thread_id=? AND attempt_id=?",
                    (owner.runtime.thread_id, owner.runtime.current_attempt_id))
                step = await self._read_workbench_step(owner.runtime.thread_id, original.step_id)
                if (await cursor.fetchone() != (summary.plan_hash,) or not producer_binding
                        or provenance["input"] != json.loads(original.record_json)
                        or step.state != "approved_input" or step.step_context != original_step
                        or step.epoch != original.epoch or step.unit_route_raw != base64.b64decode(provenance["input"]["stepEvidence"]["unitRouteRaw"])):
                    raise ModelLifecycleError("workbench_summary_finish_fence_changed")
                sealed = provenance.get("finishRequest")
                if summary.finish_json is not None:
                    saved = json.loads(summary.finish_json)["request"]
                    if sealed is not None and sealed["request"] != saved:
                        raise ModelLifecycleError("workbench_summary_finish_request_conflict")
                    await self.saver.conn.commit()
                    return summary, saved
                if sealed is not None:
                    if sealed["stepContext"] != original_step or sealed["lease"] != json.loads(step.record_json)["lease"]:
                        raise ModelLifecycleError("workbench_summary_finish_fence_changed")
                    await self.saver.conn.commit()
                    return summary, sealed["request"]
                if request is None:
                    return summary, None
                if (request.get("operation") != "finish" or request.get("state") != "complete"
                        or request.get("resultRef") != receipt["resultRef"]
                        or request.get("originalInputVerificationId") != original.verification_id
                        or request.get("inputHash") != receipt["modelInputSemanticHash"]
                        or request.get("summaryNodeId") != receipt["summaryNodeId"]
                        or request.get("unitRouteHash") != receipt["unitRouteHash"]
                        or request.get("summaryIdentity", {}).get("planHash") != summary.plan_hash
                        or type(request.get("expectedNodeVersion")) is not int or request["expectedNodeVersion"] < 1
                        or any(request.get(key) != step.caller_request.get(key) for key in
                            ("actorUserId", "sessionId", "runId", "attemptId", "agentId", "nodeId", "traceId", "scope", "manifestId", "projectionId"))):
                    raise ModelLifecycleError("workbench_summary_finish_request_binding_mismatch")
                provenance["finishRequest"] = {"request": request, "stepContext": original_step,
                    "lease": json.loads(step.record_json)["lease"]}
                raw = jcs_bytes(provenance)
                if len(jcs_bytes(request)) > 32768 or len(raw) > 1048576:
                    raise ModelLifecycleError("workbench_summary_finish_request_too_large")
                cursor = await self.saver.conn.execute("UPDATE agent_workbench_summary_result SET provenance_json=?,version=version+1 "
                    "WHERE result_id=? AND thread_id=? AND binding_id=? AND store_id=? AND ledger_owner_id=? "
                    "AND attempt_id=? AND version=? AND provenance_json=? AND finish_json IS NULL",
                    (raw, row[0], owner.runtime.thread_id, original.binding_id, owner.runtime.store_id,
                     owner.runtime.ledger_owner_id, owner.runtime.current_attempt_id, row[1], row[2]))
                if cursor.rowcount != 1:
                    raise ModelLifecycleError("workbench_summary_finish_request_cas_conflict")
                await self.saver.conn.commit()
                return dataclasses.replace(summary, provenance_json=raw), json.loads(jcs_bytes(request))
            finally:
                await self.saver.conn.rollback()

    async def finish_workbench_summary(self, owner: WorkbenchRunOwner, summary: WorkbenchOwnedSummary,
                                       request: dict[str, object], response: WorkbenchResponse) -> WorkbenchOwnedSummary:
        """Record a real original-owner finish only after its fixed signed RPC.

        RPC is already over. Recheck the physical store, current attempt, input
        epoch, plan and durable winner under the same saver lock/connection.
        """
        if not isinstance(summary, WorkbenchOwnedSummary):
            raise ModelLifecycleError("workbench_owned_summary_required")
        body = owner.transport._metadata_witness(response, "workbench/chunks/commit",
            actor=owner.runtime.actor_user_id, trace=owner.trace_id)
        submitted = json.loads(response.request_raw)
        provenance = json.loads(summary.provenance_json)
        completion_request = json.loads(base64.b64decode(provenance["completionRequestRaw"], validate=True))
        receipt = summary.receipt
        original_step = provenance["input"]["stepEvidence"]["stepContext"]
        if (completion_request.get("stepContext") != original_step
                or submitted != request or submitted["operation"] != "finish" or submitted["state"] != "complete"
                or submitted["resultRef"] != receipt["resultRef"]
                or submitted["summaryIdentity"]["planHash"] != summary.plan_hash
                or submitted["inputHash"] != receipt["modelInputSemanticHash"]
                or submitted["originalInputVerificationId"] != receipt["inputVerificationId"]
                or provenance["descriptor"]["outputSchemaVersion"] != receipt["outputSchemaVersion"]
                or any(submitted[key] != value for key, value in (("actorUserId", owner.runtime.actor_user_id),
                    ("sessionId", owner.runtime.session_id), ("runId", owner.runtime.run_id),
                    ("attemptId", owner.runtime.current_attempt_id), ("traceId", owner.trace_id), ("manifestId", owner.manifest_id)))
                or body.get("accepted") is not True or type(body.get("nodeVersion")) is not int or body["nodeVersion"] < 1):
            raise ModelLifecycleError("workbench_summary_finish_binding_mismatch")
        expected = {"actorUserId": owner.runtime.actor_user_id, "sessionId": owner.runtime.session_id,
            "runId": owner.runtime.run_id, "attemptId": owner.runtime.current_attempt_id,
            "producerAttemptId": receipt["producerAttemptId"], "nodeId": receipt["nodeId"],
            "summaryNodeId": receipt["summaryNodeId"], "unitRouteHash": receipt["unitRouteHash"],
            "planHash": summary.plan_hash, "epoch": original_step["epoch"],
            "resultRef": receipt["resultRef"], "receiptDigest": receipt["receiptDigest"]}
        finish_evidence = body.get("finishEvidence")
        if (not isinstance(finish_evidence, dict) or set(finish_evidence) != set(expected) | {"leaseId", "leaseVersion"}
                or any(finish_evidence[key] != value for key, value in expected.items())):
            raise ModelLifecycleError("workbench_summary_finish_identity_mismatch")
        logical = body.get("logicalOutput")
        descriptor = provenance["descriptor"]
        if descriptor["exportsLogical"]:
            if (not isinstance(logical, dict) or any(logical[key] != receipt[key] for key in
                    ("nodeId", "summaryNodeId", "unitRouteHash", "resultRef", "receiptDigest", "outputSchemaVersion"))
                    or logical["inputHash"] != receipt["modelInputSemanticHash"]
                    or logical["logicalInputCoverage"] != receipt["logicalInputCoverage"]
                    or logical["nodeVersion"] != body["nodeVersion"]):
                raise ModelLifecycleError("workbench_summary_logical_finish_mismatch")
        elif logical is not None:
            raise ModelLifecycleError("workbench_summary_unowned_logical_export")
        now = int(time.time() * 1000)
        finish = {"request": submitted, "response": body, "path": response.path, "statusCode": response.status_code,
            "requestNonce": response.request_nonce, "requestRaw": base64.b64encode(response.request_raw).decode(),
            "responseRaw": base64.b64encode(response.raw_body).decode(),
            "responseHeaders": {key: value for key, value in response.headers.items()
                if key.lower().startswith("x-workbench-metadata-")},
            "requestRawSHA256": hashlib.sha256(response.request_raw).hexdigest(),
            "responseRawSHA256": hashlib.sha256(response.raw_body).hexdigest(), "observedAt": now}
        raw = jcs_bytes(finish)
        if len(raw) > 262144:
            raise ModelLifecycleError("workbench_summary_finish_too_large")
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(owner.runtime, live=True)
                current = await self._read_workbench_summary(owner.runtime.thread_id, receipt["resultRef"]["resultId"], finished=False)
                if dataclasses.replace(current, finish_json=None) != dataclasses.replace(summary, finish_json=None):
                    raise ModelLifecycleError("workbench_summary_finish_winner_changed")
                cursor = await self.saver.conn.execute("SELECT plan_hash FROM agent_workbench_graph WHERE thread_id=? AND attempt_id=?",
                    (owner.runtime.thread_id, owner.runtime.current_attempt_id))
                if await cursor.fetchone() != (summary.plan_hash,):
                    raise ModelLifecycleError("workbench_summary_finish_plan_changed")
                step = await self._read_workbench_step(owner.runtime.thread_id, original_step["stepId"])
                lease = json.loads(step.record_json)["lease"]
                if (step.state != "approved_input" or step.step_context != original_step
                        or step.caller_request.get("callerKind") != "node"
                        or any(step.caller_request[key] != submitted[key] for key in
                            ("actorUserId", "sessionId", "runId", "attemptId", "agentId", "nodeId", "traceId", "scope", "manifestId", "projectionId"))
                        or (finish_evidence["leaseId"], finish_evidence["leaseVersion"]) != (lease["leaseId"], lease["leaseVersion"])):
                    raise ModelLifecycleError("workbench_summary_finish_fence_changed")
                if current.finish_json is not None:
                    previous = json.loads(current.finish_json)
                    if previous["request"] != submitted or previous["response"] != body:
                        raise ModelLifecycleError("workbench_summary_finish_conflict")
                    await self.saver.conn.commit()
                    return current
                cursor = await self.saver.conn.execute("UPDATE agent_workbench_summary_result SET finish_json=?,version=version+1 "
                    "WHERE result_id=? AND thread_id=? AND binding_id=? AND store_id=? AND ledger_owner_id=? "
                    "AND plan_hash=? AND attempt_id=? AND finish_json IS NULL AND expires_at_ms>?",
                    (raw, receipt["resultRef"]["resultId"], owner.runtime.thread_id, summary.binding_id,
                     owner.runtime.store_id, owner.runtime.ledger_owner_id, summary.plan_hash, owner.runtime.current_attempt_id, now))
                if cursor.rowcount != 1:
                    raise ModelLifecycleError("workbench_summary_finish_cas_conflict")
                await self.saver.conn.commit()
                return dataclasses.replace(current, finish_json=raw)
            finally:
                await self.saver.conn.rollback()

    @staticmethod
    def _verify_summary_finish(summary: WorkbenchOwnedSummary, verifier: WorkbenchTransport, epoch: int) -> None:
        if summary.finish_json is None:
            return
        from urllib.parse import urlsplit

        finish = json.loads(summary.finish_json)
        request_raw = base64.b64decode(finish["requestRaw"], validate=True)
        response_raw = base64.b64decode(finish["responseRaw"], validate=True)
        request, response = json.loads(request_raw), json.loads(response_raw)
        receipt = summary.receipt
        path = urlsplit(verifier._base_url.rstrip("/") + "/workbench/chunks/commit").path
        headers = finish["responseHeaders"]
        names = {"x-workbench-metadata-timestamp", "x-workbench-metadata-nonce",
            "x-workbench-metadata-audience", "x-workbench-metadata-signature"}
        if (set(headers) != names or finish["statusCode"] != 200 or finish["path"] != path
                or len(request_raw) > 32768 or len(response_raw) > 32768
                or sum(len(key.encode()) + len(value.encode()) + 4 for key, value in headers.items()) > 32768
                or finish["request"] != request or finish["response"] != response
                or finish["requestRawSHA256"] != hashlib.sha256(request_raw).hexdigest()
                or finish["responseRawSHA256"] != hashlib.sha256(response_raw).hexdigest()
                or request["operation"] != "finish" or request["resultRef"] != receipt["resultRef"]
                or request["originalInputVerificationId"] != receipt["inputVerificationId"]
                or request["inputHash"] != receipt["modelInputSemanticHash"]
                or request["summaryIdentity"]["planHash"] != summary.plan_hash
                or request["attemptId"] != receipt["committerAttemptId"]
                or any(request[key] != receipt[key] for key in
                    ("actorUserId", "sessionId", "runId", "manifestId", "nodeId", "summaryNodeId", "unitRouteHash"))
                or response.get("accepted") is not True):
            raise WorkbenchRegistryError("workbench_durable_finish_witness_invalid", 409)
        timestamp, nonce, audience = (headers[name] for name in
            ("x-workbench-metadata-timestamp", "x-workbench-metadata-nonce", "x-workbench-metadata-audience"))
        request_nonce = finish["requestNonce"]
        if (not isinstance(timestamp, str) or not timestamp.isascii() or not timestamp.isdecimal()
                or not 1 <= len(timestamp) <= 19 or audience != "workbench-source-receipt"
                or any(not isinstance(value, str) or not value.isascii() or not 16 <= len(value) <= 128
                    or not value.replace("_", "a").replace("-", "a").isalnum() for value in (nonce, request_nonce))
                or not receipt["createdAt"] <= int(timestamp) <= finish["observedAt"] + verifier._skew_ms):
            raise WorkbenchRegistryError("workbench_durable_finish_witness_invalid", 409)
        signed = "\n".join(("WBSR1", "200", path, request_nonce, hashlib.sha256(request_raw).hexdigest(),
            timestamp, nonce, hashlib.sha256(audience.encode()).hexdigest(), str(request["actorUserId"]),
            request["traceId"], hashlib.sha256(response_raw).hexdigest())) + "\n"
        expected = hmac.new(verifier._secret.encode(), signed.encode(), hashlib.sha256).hexdigest()
        if not hmac.compare_digest(expected, headers["x-workbench-metadata-signature"]):
            raise WorkbenchRegistryError("workbench_durable_finish_signature_invalid", 403)
        evidence = response["finishEvidence"]
        if (evidence["epoch"] != epoch or evidence["planHash"] != summary.plan_hash
                or evidence["attemptId"] != receipt["committerAttemptId"]
                or evidence["producerAttemptId"] != receipt["producerAttemptId"]
                or any(evidence[key] != receipt[key] for key in
                    ("actorUserId", "sessionId", "runId", "nodeId", "summaryNodeId", "unitRouteHash", "resultRef", "receiptDigest"))):
            raise WorkbenchRegistryError("workbench_durable_finish_identity_invalid", 409)

    async def _read_workbench_summary(self, thread_id: str, result_id: str, *, finished: bool) -> WorkbenchOwnedSummary:
        from .efficiency.workbench_source_evidence import parse_source_ref

        cursor = await self.saver.conn.execute("SELECT r.thread_id,r.store_id,r.ledger_owner_id,r.plan_hash,r.binding_id,"
            "r.receipt_json,r.payload_json,r.sources_json,r.provenance_json,r.finish_json,r.result_id,r.node_id,"
            "r.summary_node_id,r.attempt_id,r.epoch,r.expires_at_ms,a.actor_user_id,a.session_id,a.run_id,a.producer_attempt_id "
            "FROM agent_workbench_summary_result r JOIN agent_workbench_store s ON s.id=1 AND s.store_id=r.store_id "
            "AND s.ledger_owner_id=r.ledger_owner_id JOIN agent_workbench_accepted_run a ON a.thread_id=r.thread_id "
            "AND a.store_id=r.store_id AND a.ledger_owner_id=r.ledger_owner_id AND a.state='accepted' "
            "WHERE r.thread_id=? AND r.result_id=? AND r.expires_at_ms>?", (thread_id, result_id, int(time.time() * 1000)))
        row = await cursor.fetchone()
        if row is None or finished and row[9] is None:
            raise WorkbenchRegistryError("workbench_owned_summary_not_available", 409)
        summary = WorkbenchOwnedSummary(*row[:10], _WORKBENCH_SUMMARY_FACTORY)
        receipt, provenance = summary.receipt, json.loads(summary.provenance_json)
        original_record = provenance["input"]
        original = original_record["receipt"]
        result_ref = {"refVersion": 1, "refKind": "run_summary", "ledgerOwnerId": summary.ledger_owner_id, "resultId": result_id}
        unsigned = {key: value for key, value in receipt.items() if key != "receiptDigest"}
        if (receipt["resultRef"] != result_ref or receipt["receiptVersion"] != 2 or receipt["producerKind"] not in {"model_call", "cache_hit"}
                or receipt["resultState"] != "complete" or receipt["storeIdentity"] !=
                   {"identityVersion": 1, "issuer": "nexus-agent-backend", "storeId": summary.store_id}
                or (receipt["nodeId"], receipt["summaryNodeId"], receipt["committerAttemptId"], receipt["expiresAt"],
                    receipt["actorUserId"], receipt["sessionId"], receipt["runId"]) != (*row[11:14], row[15], *row[16:19])
                or original_record["stepEvidence"]["stepContext"]["epoch"] != row[14]
                or (receipt["producerKind"] == "model_call" and original_record["stepEvidence"]["registeredRun"]["producerAttemptId"] != row[19])
                or original_record.get("planHash") != summary.plan_hash
                or receipt["receiptDigest"] != jcs_sha256(unsigned)
                or receipt["semanticPayloadSha256"] != jcs_sha256(summary.payload)
                or receipt["payloadBytes"] != len(summary.payload_json)
                or receipt["stableSourceRefsHash"] != jcs_sha256(summary.sources)
                or receipt["stableSourceRefsCount"] != len(summary.sources)
                or self._summary_sources(summary.sources) != summary.sources):
            raise WorkbenchRegistryError("workbench_durable_summary_conflict", 409)
        for source in summary.sources:
            try:
                parse_source_ref(source)
            except Exception as error:
                raise WorkbenchRegistryError("workbench_durable_summary_source_invalid", 403) from error
        verifier = WorkbenchTransport()
        verifier.verify_historical_input_witness(WorkbenchTransport.compact_input_witness(original_record), original)
        verifier.verify_signed_receipt("WBCV1", receipt["completionVerification"], "permitSignature")
        permit = receipt["completionVerification"]
        route = json.loads(base64.b64decode(original_record["stepEvidence"]["unitRouteRaw"], validate=True))
        verifier.verify_signed_receipt("WBSQ1", route, "routeSignature")
        if (route["unitDefinitionHash"] != jcs_sha256(provenance["descriptor"])
                or original["verificationId"] != receipt["inputVerificationId"]
                or (receipt["producerKind"] == "model_call" and original["attemptId"] != receipt["producerAttemptId"])
                or permit["completionVerificationId"] != receipt["completionVerificationId"]
                or permit["consumerAttemptId"] != receipt["committerAttemptId"]
                or permit["originalInputVerificationId"] != receipt["inputVerificationId"]
                or permit["originalInputProofDigest"] != receipt["inputProofDigest"]
                or not permit["issuedAt"] <= receipt["createdAt"] < permit["expiresAt"]
                or any(receipt[key] != original[key] for key in
                    ("actorUserId", "sessionId", "runId", "manifestId", "nodeId", "summaryNodeId", "unitRouteHash",
                     "unitParentBindingsHash", "logicalInputCoverage", "inputProofDigest", "taskInputHash",
                     "modelInputSemanticHash", "stableSourceRefsCount", "stableSourceRefsHash", "outputSchemaVersion"))):
            raise WorkbenchRegistryError("workbench_durable_summary_original_input_mismatch", 409)
        if receipt["producerKind"] == "cache_hit":
            cursor = await self.saver.conn.execute("SELECT record_json FROM agent_workbench_owned_input WHERE thread_id=? AND binding_id=?",
                (thread_id, summary.binding_id))
            input_row = await cursor.fetchone()
            if input_row is None or json.loads(input_row[0]) != original_record:
                raise WorkbenchRegistryError("workbench_durable_cache_hit_input_mismatch", 409)
            self._verify_workbench_cache_hit_summary(summary, provenance, original, verifier)
            self._verify_summary_finish(summary, verifier, row[14])
            return summary
        cursor = await self.saver.conn.execute("SELECT record_json FROM agent_workbench_owned_input WHERE thread_id=? AND binding_id=?",
            (thread_id, summary.binding_id))
        input_row = await cursor.fetchone()
        cursor = await self.saver.conn.execute("SELECT call_id,fingerprint FROM agent_workbench_input_model_call WHERE thread_id=? AND binding_id=?",
            (thread_id, summary.binding_id))
        linked = await cursor.fetchone()
        cursor = await self.saver.conn.execute("SELECT node_id,binding_id,attempt_id,fingerprint,kind,runtime_call_id,state "
            "FROM agent_workbench_graph_call WHERE thread_id=? AND call_id=?", (thread_id, provenance["graphCallId"]))
        claimed = await cursor.fetchone()
        if (input_row is None or json.loads(input_row[0]) != original_record
                or linked != (receipt["producerCallId"], receipt["callFingerprint"])
                or claimed != (receipt["nodeId"], summary.binding_id, receipt["producerAttemptId"],
                    receipt["callFingerprint"], "data", receipt["producerCallId"], "claimed")):
            raise WorkbenchRegistryError("workbench_durable_summary_claim_not_provided", 409)
        cursor = await self.saver.conn.execute("SELECT * FROM agent_model_lifecycle WHERE thread_id=? AND call_id=?",
            (thread_id, receipt["producerCallId"]))
        lifecycle_row = await cursor.fetchone()
        cursor = await self.saver.conn.execute("SELECT binding_id,fingerprint,result_json,result_sha256,observed_at_ms "
            "FROM agent_workbench_model_result WHERE thread_id=? AND call_id=?", (thread_id, receipt["producerCallId"]))
        result_row = await cursor.fetchone()
        if lifecycle_row is None or result_row is None:
            raise WorkbenchRegistryError("workbench_durable_summary_model_evidence_not_provided", 409)
        lifecycle, closed = self._model_receipt(lifecycle_row), provenance["closed"]
        result = json.loads(result_row[2])
        ack, closure = lifecycle.ack, lifecycle.closure
        if ((lifecycle.owner.store_id, lifecycle.owner.ledger_owner_id, lifecycle.owner.actor_user_id,
                lifecycle.owner.session_id, lifecycle.owner.run_id, lifecycle.owner.current_attempt_id,
                lifecycle.owner.producer_attempt_id, lifecycle.owner.protocol) !=
                (summary.store_id, summary.ledger_owner_id, *row[16:19], receipt["producerAttemptId"], row[19], "workbench-v2")
                or lifecycle.fingerprint != receipt["callFingerprint"] or lifecycle.send_entered_at_ms is None
                or lifecycle.ended_at_ms is None or ack is None or closure is None
                or ack.outcome != "accepted" or ack.response_observation not in {"http_response", "sdk_protocol"}
                or ack.response_observation == "http_response" and ack.http_status is None
                or ack.http_status is not None and (type(ack.http_status) is not int or not 200 <= ack.http_status < 300)
                or closure.stream_closed is not True or closure.connection_closed is not True or closure.cleanup_failed is not False
                or not original["issuedAt"] <= lifecycle.claimed_at_ms <= lifecycle.send_entered_at_ms < original["expiresAt"]
                or not lifecycle.send_entered_at_ms <= ack.observed_at_ms <= lifecycle.ended_at_ms <= result_row[4] <= receipt["createdAt"]
                or result_row[:2] != (summary.binding_id, receipt["callFingerprint"])
                or result != closed["modelResult"] or jcs_sha256(result) != result_row[3] or result_row[3] != closed["modelResultHash"]
                or result["kind"] != "ModelResponse" or result["endKind"] != "eof" or result["errorCode"] is not None
                or result["finishReason"] != "stop" or result["toolCalls"]
                or closed["runtimeCallId"] != lifecycle.call_id or closed["modelClaimedAt"] != lifecycle.claimed_at_ms
                or closed["modelSendEnteredAt"] != lifecycle.send_entered_at_ms or closed["modelEndedAt"] != lifecycle.ended_at_ms
                or closed["providerAck"] != dataclasses.asdict(ack) or closed["transportClosure"] != dataclasses.asdict(closure)):
            raise WorkbenchRegistryError("workbench_durable_summary_model_not_closed", 409)
        descriptor = provenance["descriptor"]
        if self._summary_payload(result["text"], summary.sources,
                len(descriptor["rawSourceBindings"]) + len(descriptor["parentEdges"])) != summary.payload_json:
            raise WorkbenchRegistryError("workbench_durable_summary_payload_invalid", 409)
        self._verify_summary_finish(summary, verifier, row[14])
        return summary

    def _verify_workbench_cache_hit_summary(self, summary: WorkbenchOwnedSummary,
            provenance: dict[str, object], original: dict[str, object], verifier: WorkbenchTransport) -> None:
        receipt = summary.receipt
        evidence = provenance.get("cacheHit")
        if (provenance.get("producerKind") != "cache_hit" or not isinstance(evidence, dict)
                or provenance.get("graphCallId") is not None):
            raise WorkbenchRegistryError("workbench_durable_cache_hit_evidence_missing", 409)
        hit = evidence.get("receipt")
        if not isinstance(hit, dict):
            raise WorkbenchRegistryError("workbench_durable_cache_hit_evidence_missing", 409)
        verifier.verify_signed_receipt("WBCH1", hit, "receiptSignature")
        input_receipt = original["receipt"] if isinstance(original.get("receipt"), dict) else original
        input_record = provenance.get("input", {})
        semantic_identity = input_record.get("cacheIdentity") if isinstance(input_record, dict) else None
        if not isinstance(semantic_identity, dict):
            raise WorkbenchRegistryError("workbench_durable_cache_hit_input_mismatch", 409)
        hit_id = hit.get("cacheHitReceiptId")
        permit = receipt["completionVerification"]
        fingerprint = jcs_sha256({"producerKind": "cache_hit", "cacheHitReceiptId": hit_id,
            "inputVerificationId": input_receipt["verificationId"]})
        completion_request = json.loads(base64.b64decode(provenance["completionRequestRaw"], validate=True))
        ref_hold = hit.get("refHold")
        if (not isinstance(ref_hold, dict) or evidence.get("leaseId") != completion_request.get("cacheHitLeaseId")
                or evidence.get("holderId") != completion_request.get("cacheHitHolderId")
                or type(evidence.get("leaseVersion")) is not int or evidence["leaseVersion"] < 1
                or not isinstance(evidence.get("ownerTokenHash"), str)
                or len(evidence["ownerTokenHash"]) != 64
                or any(char not in "0123456789abcdef" for char in evidence["ownerTokenHash"])
                or evidence.get("leaseVersion") != completion_request.get("cacheHitLeaseVersion")
                or evidence.get("ownerTokenHash") != completion_request.get("cacheHitOwnerTokenHash")
                or evidence.get("leaseId") != permit.get("cacheHitLeaseId")
                or evidence.get("holderId") != permit.get("cacheHitHolderId")
                or evidence.get("leaseVersion") != permit.get("cacheHitLeaseVersion")
                or evidence.get("ownerTokenHash") != permit.get("cacheHitOwnerTokenHash")
                or receipt.get("cacheHitLeaseId") != evidence.get("leaseId")
                or receipt.get("cacheHitHolderId") != evidence.get("holderId")
                or receipt.get("cacheHitLeaseVersion") != evidence.get("leaseVersion")
                or receipt.get("cacheHitOwnerTokenHash") != evidence.get("ownerTokenHash")
                or completion_request.get("cacheHitReceiptId") != hit_id
                or receipt.get("producerKind") != "cache_hit" or receipt.get("cacheHitReceiptId") != hit_id
                or receipt.get("producerCallId") != hit_id or receipt.get("callFingerprint") != fingerprint
                or receipt.get("dispatchReceiptId") is not None or receipt.get("producerAttemptId") != hit.get("attemptId")
                or receipt.get("inputVerificationId") != input_receipt.get("verificationId")
                or hit.get("inputVerificationId") != input_receipt.get("verificationId")
                or hit.get("cacheKey") != input_receipt.get("cacheKey")
                or hit.get("cacheKey") != jcs_sha256(semantic_identity)
                or hit.get("environmentId") != semantic_identity.get("environmentId")
                or hit.get("actorUserId") != input_receipt.get("actorUserId")
                or hit.get("runId") != input_receipt.get("runId")
                or hit.get("nodeId") != input_receipt.get("nodeId")
                or hit.get("summaryNodeId") != input_receipt.get("summaryNodeId")
                or hit.get("unitRouteHash") != input_receipt.get("unitRouteHash")
                or hit.get("unitParentBindingsHash") != input_receipt.get("unitParentBindingsHash")
                or hit.get("modelInputSemanticHash") != input_receipt.get("modelInputSemanticHash")
                or hit.get("stableSourceRefsHash") != input_receipt.get("stableSourceRefsHash")
                or hit.get("outputSchemaVersion") != input_receipt.get("outputSchemaVersion")
                or hit.get("semanticPayloadSha256") != receipt.get("semanticPayloadSha256")
                or hit.get("cachePayloadSha256") != receipt.get("semanticPayloadSha256")
                or receipt.get("committerAttemptId") != permit.get("consumerAttemptId")
                or not hit.get("issuedAt", 0) <= receipt.get("createdAt", 0) < hit.get("expiresAt", 0)
                or receipt.get("completionVerificationId") != permit.get("completionVerificationId")
                or permit.get("cacheHitReceiptId") != hit_id
                or permit.get("originalInputVerificationId") != receipt.get("inputVerificationId")
                or permit.get("originalInputProofDigest") != receipt.get("inputProofDigest")
                or permit.get("modelInputSemanticHash") != receipt.get("modelInputSemanticHash")
                or permit.get("stableSourceRefsHash") != receipt.get("stableSourceRefsHash")
                or receipt.get("semanticPayloadSha256") != jcs_sha256(summary.payload)
                or receipt.get("payloadBytes") != len(summary.payload_json)
                or not isinstance(summary.payload, dict)
                or summary.payload.get("outputSchemaVersion") != receipt.get("outputSchemaVersion")):
            raise WorkbenchRegistryError("workbench_durable_cache_hit_binding_invalid", 409)
        descriptor = provenance.get("descriptor")
        if not isinstance(descriptor, dict):
            raise WorkbenchRegistryError("workbench_durable_cache_hit_payload_invalid", 409)
        declared = len(descriptor.get("rawSourceBindings", [])) + len(descriptor.get("parentEdges", []))
        coverage = summary.payload.get("coverage")
        if (not isinstance(coverage, dict) or coverage != receipt.get("coverage")
                or coverage.get("inputSourceRefsHash") != receipt.get("stableSourceRefsHash")
                or coverage.get("declaredInputCount") != declared
                or coverage.get("receivedInputCount") != declared
                or coverage.get("complete") is not True or coverage.get("incompleteReasons") != []):
            raise WorkbenchRegistryError("workbench_durable_cache_hit_payload_invalid", 409)
        if (ref_hold.get("refKind") != "cache" or ref_hold.get("refId") != hit.get("cacheKey")
                or not isinstance(ref_hold.get("refToken"), str) or not ref_hold.get("refToken")
                or evidence.get("leaseId") != completion_request.get("cacheHitLeaseId")
                or evidence.get("holderId") != completion_request.get("cacheHitHolderId")):
            raise WorkbenchRegistryError("workbench_durable_cache_hit_hold_invalid", 409)

    async def require_workbench_parent_outputs(self, owner: WorkbenchRunOwner, context: WorkbenchMcpContext,
                                               node_ids: list[str]) -> tuple[WorkbenchOwnedSummary, ...]:
        caller = context.caller_request
        current = await owner.transport.confirm_caller(caller, actor_user_id=caller["actorUserId"],
            trace_id=caller["traceId"], expected_binding_hash=context.caller_binding_hash)
        if current.response.body["permitKind"] != "data":
            raise WorkbenchRegistryError("workbench_summary_data_authority_required", 403)
        async with self.saver.lock:
            await self._require_model_runtime(owner.runtime, live=True)
            cursor = await self.saver.conn.execute("SELECT plan_hash,plan_json FROM agent_workbench_graph WHERE thread_id=? AND attempt_id=?",
                (owner.runtime.thread_id, owner.runtime.current_attempt_id))
            graph = await cursor.fetchone()
            if graph is None:
                raise WorkbenchRegistryError("workbench_graph_plan_not_provided", 409)
            definition = next(node for node in json.loads(graph[1])["nodes"] if node["nodeId"] == caller["nodeId"])
            if set(node_ids) != set(definition["parentIds"]):
                raise WorkbenchRegistryError("workbench_parent_plan_binding_mismatch", 403)
            parents = []
            for node_id in node_ids:
                cursor = await self.saver.conn.execute("SELECT result_id FROM agent_workbench_summary_result "
                    "WHERE thread_id=? AND plan_hash=? AND node_id=? AND finish_json IS NOT NULL ORDER BY result_id",
                    (owner.runtime.thread_id, graph[0], node_id))
                logical = []
                for (result_id,) in await cursor.fetchall():
                    summary = await self._read_workbench_summary(owner.runtime.thread_id, result_id, finished=True)
                    if json.loads(summary.finish_json)["response"]["logicalOutput"] is not None:
                        logical.append(summary)
                if len(logical) != 1:
                    raise WorkbenchRegistryError("workbench_logical_parent_not_complete", 409)
                parents.append(logical[0])
            return tuple(parents)

    @staticmethod
    def _workbench_budget_evidence(owner: WorkbenchRunOwner, budget, *, actual_calls: int | None = None) -> dict[str, object]:
        if not dataclasses.is_dataclass(budget) or isinstance(budget, type):
            raise ModelLifecycleError("workbench_budget_snapshot_not_provided")
        evidence = dataclasses.asdict(budget)
        policy = json.loads(owner.policy_json)
        count, limit = evidence.get("model_calls_started"), evidence.get("model_call_limit")
        if (type(count) is not int or type(limit) is not int or not 0 <= count <= limit
                or limit != policy["calls"] or actual_calls is not None and count != actual_calls
                or any(type(evidence.get(key)) is not int or evidence[key] != 0 for key in
                    ("pending_call_reservations", "cleanup_pending", "quarantined_slots", "cleanup_failed"))):
            raise ModelLifecycleError("workbench_budget_outcome_not_closed")
        return evidence

    async def produce_workbench_summary(self, owner: WorkbenchRunOwner, original: WorkbenchModelInput,
            descriptor: dict[str, object], completion, call_id: str, *, budget) -> WorkbenchOwnedSummary:
        if not isinstance(original, WorkbenchModelInput):
            raise ModelLifecycleError("workbench_owned_data_input_required")
        if not dataclasses.is_dataclass(budget) or isinstance(budget, type):
            raise ModelLifecycleError("workbench_budget_snapshot_not_provided")
        record = json.loads(original.record_json)
        caller = original.caller_context.caller_request
        body = owner.transport._metadata_witness(completion.response, "workbench/summary-input/verify",
            actor=caller["actorUserId"], trace=caller["traceId"], audience="workbench-input-verification")
        permit = json.loads(completion.permit_json)
        owner.transport.verify_signed_receipt("WBCV1", permit, "permitSignature")
        route = json.loads(base64.b64decode(record["stepEvidence"]["unitRouteRaw"]))
        if (body["verificationPhase"] != "completion" or body["completionPermit"] != permit
                or route["unitDefinitionHash"] != jcs_sha256(descriptor)
                or descriptor["outputSchemaVersion"] != "wb-summary-1"
                or descriptor["summaryNodeId"] != record["receipt"]["summaryNodeId"]):
            raise ModelLifecycleError("workbench_summary_recipe_binding_mismatch")
        async with self.saver.lock:
            step = await self._read_workbench_step(owner.runtime.thread_id, original.step_id)
        verified = await owner.transport.verify_completion(original.caller_context, original, step, completion.response)
        if verified.permit_json != completion.permit_json:
            raise ModelLifecycleError("workbench_summary_completion_binding_mismatch")
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(owner.runtime, live=True)
                await self._require_owned_input(owner.runtime, original, dispatch=False)
                lifecycle_rows = await self.saver.conn.execute("SELECT * FROM agent_model_lifecycle WHERE thread_id=?",
                    (owner.runtime.thread_id,))
                actual_calls = 0
                for lifecycle_row in await lifecycle_rows.fetchall():
                    lifecycle = self._model_receipt(lifecycle_row)
                    if lifecycle.owner != owner.runtime:
                        raise ModelLifecycleError("workbench_budget_lifecycle_owner_mismatch")
                    if lifecycle.send_entered_at_ms is None:
                        continue
                    cursor = await self.saver.conn.execute("SELECT attempt_id,fingerprint,kind,state FROM agent_workbench_graph_call "
                        "WHERE thread_id=? AND runtime_call_id=?", (owner.runtime.thread_id, lifecycle.call_id))
                    graph_calls = await cursor.fetchall()
                    if (len(graph_calls) != 1 or graph_calls[0][0] != owner.runtime.current_attempt_id
                            or graph_calls[0][1] != lifecycle.fingerprint or graph_calls[0][2] not in {"data", "system"}
                            or graph_calls[0][3] != "claimed"):
                        raise ModelLifecycleError("workbench_budget_graph_call_binding_mismatch")
                    actual_calls += 1
                    if (lifecycle.ended_at_ms is None or lifecycle.closure is None
                            or lifecycle.transport_state != "closed"):
                        raise ModelLifecycleError("workbench_budget_outcome_not_closed")
                budget_evidence = self._workbench_budget_evidence(owner,
                    dataclasses.replace(budget, model_calls_started=actual_calls), actual_calls=actual_calls)
                if budget_evidence["model_calls_started"] < 1:
                    raise ModelLifecycleError("workbench_summary_model_budget_not_started")
                cursor = await self.saver.conn.execute("SELECT plan_hash,plan_json FROM agent_workbench_graph WHERE thread_id=? AND attempt_id=?",
                    (owner.runtime.thread_id, owner.runtime.current_attempt_id))
                graph = await cursor.fetchone()
                if graph is None or descriptor["nodeTaskInputHash"] != record["receipt"]["taskInputHash"]:
                    raise ModelLifecycleError("workbench_summary_plan_not_provided")
                definition = next(node for node in json.loads(graph[1])["nodes"] if node["nodeId"] == caller["nodeId"])
                if definition["taskInputHash"] != descriptor["nodeTaskInputHash"]:
                    raise ModelLifecycleError("workbench_summary_plan_changed")
                cursor = await self.saver.conn.execute("SELECT runtime_call_id,fingerprint,state,kind,binding_id,attempt_id "
                    "FROM agent_workbench_graph_call WHERE thread_id=? AND call_id=?", (owner.runtime.thread_id, call_id))
                call = await cursor.fetchone()
                closed = await self._closed_workbench_input_evidence(caller, binding_id=original.binding_id)
                if (isinstance(closed, str) or closed["state"] != "closed_candidate" or call is None
                        or call != (closed["runtimeCallId"], original.fingerprint, "claimed", "data", original.binding_id, original.entry_attempt_id)):
                    raise ModelLifecycleError("workbench_summary_closed_claim_not_provided")
                now = int(time.time() * 1000)
                step = await self._read_workbench_step(owner.runtime.thread_id, original.step_id)
                input_receipt = record["receipt"]
                if (step.epoch != original.epoch or step.unit_route_raw != base64.b64decode(record["stepEvidence"]["unitRouteRaw"])
                        or not permit["issuedAt"] <= now < permit["expiresAt"]
                        or permit["consumerAttemptId"] != owner.runtime.current_attempt_id
                        or permit["originalInputVerificationId"] != original.verification_id
                        or permit["originalInputProofDigest"] != input_receipt["inputProofDigest"]
                        or any(permit[key] != input_receipt[key] for key in ("actorUserId", "sessionId", "runId",
                            "manifestId", "nodeId", "summaryNodeId", "unitRouteHash", "unitParentBindingsHash",
                            "modelInputSemanticHash", "stableSourceRefsCount", "stableSourceRefsHash"))):
                    raise ModelLifecycleError("workbench_summary_completion_binding_mismatch")
                sources = list(record["sourceMembers"])
                for binding in record["parentResultBindings"]:
                    parent = await self._read_workbench_summary(owner.runtime.thread_id, binding["resultRef"]["resultId"], finished=True)
                    if (parent.plan_hash != graph[0] or parent.receipt["receiptDigest"] != binding["receiptDigest"]
                            or parent.receipt["resultRef"] != binding["resultRef"]):
                        raise ModelLifecycleError("workbench_summary_parent_changed")
                    sources.extend(parent.sources)
                sources = self._summary_sources(sources)
                if (input_receipt["stableSourceRefsCount"] != len(sources)
                        or input_receipt["stableSourceRefsHash"] != jcs_sha256(sources)):
                    raise ModelLifecycleError("workbench_summary_source_closure_mismatch")
                declared = len(descriptor["rawSourceBindings"]) + len(descriptor["parentEdges"])
                payload_raw = self._summary_payload(closed["modelResult"]["text"], sources, declared)
                cursor = await self.saver.conn.execute("SELECT result_id FROM agent_workbench_summary_result WHERE binding_id=?", (original.binding_id,))
                winner = await cursor.fetchone()
                if winner is not None:
                    summary = await self._read_workbench_summary(owner.runtime.thread_id, winner[0], finished=False)
                    if summary.payload_json != payload_raw or summary.plan_hash != graph[0]:
                        raise ModelLifecycleError("workbench_summary_winner_conflict")
                    await self.saver.conn.commit()
                    return summary
                result_id = "sr_" + uuid.uuid4().hex
                receipt = {"receiptVersion": 2, "receiptId": "srr_" + uuid.uuid4().hex,
                    "resultRef": {"refVersion": 1, "refKind": "run_summary", "ledgerOwnerId": owner.runtime.ledger_owner_id, "resultId": result_id},
                    "storeIdentity": {"identityVersion": 1, "issuer": "nexus-agent-backend", "storeId": owner.runtime.store_id},
                    **{key: input_receipt[key] for key in ("actorUserId", "sessionId", "runId", "manifestId", "nodeId",
                        "summaryNodeId", "unitRouteHash", "unitParentBindingsHash", "logicalInputCoverage", "inputProofDigest",
                        "taskInputHash", "modelInputSemanticHash", "outputSchemaVersion")},
                    "producerKind": "model_call", "producerAttemptId": original.entry_attempt_id,
                    "committerAttemptId": owner.runtime.current_attempt_id, "producerCallId": closed["runtimeCallId"],
                    "callFingerprint": original.fingerprint, "inputVerificationId": original.verification_id,
                    "completionVerificationId": permit["completionVerificationId"], "completionVerification": permit,
                    "resultState": "complete", "payloadBytes": len(payload_raw), "semanticPayloadSha256": jcs_sha256(json.loads(payload_raw)),
                    "stableSourceRefsCount": len(sources), "stableSourceRefsHash": jcs_sha256(sources),
                    "coverage": json.loads(payload_raw)["coverage"], "dispatchReceiptId": input_receipt["verificationId"],
                    "cacheHitReceiptId": None, "cacheHitLeaseId": None, "cacheHitHolderId": None,
                    "cacheHitLeaseVersion": None, "cacheHitOwnerTokenHash": None,
                    "createdAt": now, "expiresAt": now + get_settings().checkpoint_ttl_sec * 1000}
                receipt["receiptDigest"] = jcs_sha256(receipt)
                provenance = {"descriptor": descriptor, "input": record, "closed": closed, "graphCallId": call_id,
                    "budget": budget_evidence, "budgetPolicyHash": jcs_sha256(json.loads(owner.policy_json)),
                    "completionRequestRaw": base64.b64encode(completion.response.request_raw).decode(),
                    "completionResponseRaw": base64.b64encode(completion.response.raw_body).decode(),
                    "completionResponseHeaders": dict(completion.response.headers), "completionPath": completion.response.path,
                    "completionRequestNonce": completion.response.request_nonce}
                await self.saver.conn.execute("INSERT INTO agent_workbench_summary_result VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (result_id, owner.runtime.thread_id, original.binding_id, owner.runtime.store_id, owner.runtime.ledger_owner_id,
                     graph[0], caller["nodeId"], descriptor["summaryNodeId"], owner.runtime.current_attempt_id, original.epoch,
                     jcs_bytes(receipt), payload_raw, jcs_bytes(sources), jcs_bytes(provenance), None, 1, receipt["expiresAt"]))
                await self.saver.conn.commit()
                return WorkbenchOwnedSummary(owner.runtime.thread_id, owner.runtime.store_id, owner.runtime.ledger_owner_id,
                    graph[0], original.binding_id, jcs_bytes(receipt), payload_raw, jcs_bytes(sources), jcs_bytes(provenance), None, _WORKBENCH_SUMMARY_FACTORY)
            finally:
                await self.saver.conn.rollback()

    async def produce_workbench_cache_hit_summary(self, owner: WorkbenchRunOwner, original: WorkbenchModelInput,
            descriptor: dict[str, object], completion, hit: WorkbenchCacheHit) -> WorkbenchOwnedSummary:
        if (not isinstance(original, WorkbenchModelInput) or not isinstance(hit, WorkbenchCacheHit)
                or type(hit.lease_version) is not int or hit.lease_version < 1
                or not isinstance(hit.owner_token_hash, str) or len(hit.owner_token_hash) != 64
                or any(char not in "0123456789abcdef" for char in hit.owner_token_hash)):
            raise ModelLifecycleError("workbench_cache_hit_result_not_provided")
        record = json.loads(original.record_json)
        input_receipt = record["receipt"]
        if not input_receipt.get("cacheEligible") or record.get("historyClosure") is None:
            raise ModelLifecycleError("workbench_cache_hit_result_not_provided")
        caller = original.caller_context.caller_request
        body = owner.transport._metadata_witness(completion.response, "workbench/summary-input/verify",
            actor=caller["actorUserId"], trace=caller["traceId"], audience="workbench-input-verification")
        permit = json.loads(completion.permit_json)
        owner.transport.verify_signed_receipt("WBCV1", permit, "permitSignature")
        cache_receipt, payload = hit.receipt, hit.payload
        owner.transport.verify_signed_receipt("WBCH1", cache_receipt, "receiptSignature")
        request = json.loads(completion.response.request_raw)
        route = json.loads(base64.b64decode(record["stepEvidence"]["unitRouteRaw"], validate=True))
        if (body.get("verificationPhase") != "completion" or body.get("completionPermit") != permit
                or request.get("cacheHitReceiptId") != cache_receipt.get("cacheHitReceiptId")
                or request.get("cacheHitLeaseId") != hit.lease_id
                or request.get("cacheHitHolderId") != hit.holder_id
                or request.get("cacheHitLeaseVersion") != hit.lease_version
                or request.get("cacheHitOwnerTokenHash") != hit.owner_token_hash
                or permit.get("cacheHitLeaseId") != hit.lease_id
                or permit.get("cacheHitHolderId") != hit.holder_id
                or permit.get("cacheHitLeaseVersion") != hit.lease_version
                or permit.get("cacheHitOwnerTokenHash") != hit.owner_token_hash
                or route["unitDefinitionHash"] != jcs_sha256(descriptor)
                or descriptor.get("outputSchemaVersion") != "wb-summary-1"
                or descriptor.get("summaryNodeId") != input_receipt["summaryNodeId"]
                or cache_receipt.get("inputVerificationId") != original.verification_id
                or cache_receipt.get("modelInputSemanticHash") != input_receipt["modelInputSemanticHash"]
                or cache_receipt.get("unitRouteHash") != input_receipt["unitRouteHash"]
                or cache_receipt.get("unitParentBindingsHash") != input_receipt["unitParentBindingsHash"]
                or cache_receipt.get("attemptId") != owner.runtime.current_attempt_id
                or cache_receipt.get("actorUserId") != owner.runtime.actor_user_id
                or cache_receipt.get("runId") != owner.runtime.run_id
                or cache_receipt.get("nodeId") != caller["nodeId"]
                or cache_receipt.get("summaryNodeId") != descriptor["summaryNodeId"]
                or cache_receipt.get("cacheKey") != input_receipt["cacheKey"]
                or cache_receipt.get("outputSchemaVersion") != input_receipt["outputSchemaVersion"]
                or cache_receipt.get("stableSourceRefsHash") != input_receipt["stableSourceRefsHash"]
                or cache_receipt.get("semanticPayloadSha256") != jcs_sha256(payload)
                or cache_receipt.get("cachePayloadSha256") != jcs_sha256(payload)
                or not isinstance(payload, dict) or payload.get("outputSchemaVersion") != "wb-summary-1"):
            raise ModelLifecycleError("workbench_cache_hit_binding_mismatch")
        coverage = payload.get("coverage")
        if (not isinstance(coverage, dict) or coverage.get("inputSourceRefsHash") != input_receipt["stableSourceRefsHash"]
                or coverage.get("declaredInputCount") != len(descriptor["rawSourceBindings"]) + len(descriptor["parentEdges"])
                or coverage.get("receivedInputCount") != coverage.get("declaredInputCount")
                or coverage.get("complete") is not True or coverage.get("incompleteReasons") != []):
            raise ModelLifecycleError("workbench_cache_hit_payload_invalid")
        payload_raw = jcs_bytes(payload)
        if len(payload_raw) > 65536:
            raise ModelLifecycleError("workbench_cache_hit_payload_too_large")
        now = int(time.time() * 1000)
        if (body.get("receipt") is not None or not permit["issuedAt"] <= now < permit["expiresAt"]
                or permit["originalInputVerificationId"] != original.verification_id
                or permit["originalInputProofDigest"] != input_receipt["inputProofDigest"]
                or permit["consumerAttemptId"] != owner.runtime.current_attempt_id
                or any(permit[key] != input_receipt[value] for key, value in
                    (("actorUserId", "actorUserId"), ("sessionId", "sessionId"), ("runId", "runId"),
                     ("manifestId", "manifestId"), ("nodeId", "nodeId"), ("summaryNodeId", "summaryNodeId"),
                     ("unitRouteHash", "unitRouteHash"), ("unitParentBindingsHash", "unitParentBindingsHash"),
                     ("modelInputSemanticHash", "modelInputSemanticHash"), ("stableSourceRefsCount", "stableSourceRefsCount"),
                     ("stableSourceRefsHash", "stableSourceRefsHash")))):
            raise ModelLifecycleError("workbench_cache_hit_completion_binding_mismatch")
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(owner.runtime, live=True)
                await self._require_owned_input(owner.runtime, original, dispatch=False)
                cursor = await self.saver.conn.execute("SELECT plan_hash,plan_json FROM agent_workbench_graph WHERE thread_id=? AND attempt_id=?",
                    (owner.runtime.thread_id, owner.runtime.current_attempt_id))
                graph = await cursor.fetchone()
                if graph is None or descriptor["nodeTaskInputHash"] != input_receipt["taskInputHash"]:
                    raise ModelLifecycleError("workbench_summary_plan_not_provided")
                definition = next(node for node in json.loads(graph[1])["nodes"] if node["nodeId"] == caller["nodeId"])
                if definition["taskInputHash"] != descriptor["nodeTaskInputHash"]:
                    raise ModelLifecycleError("workbench_summary_plan_changed")
                step = await self._read_workbench_step(owner.runtime.thread_id, original.step_id)
                if (step.epoch != original.epoch or step.state != "approved_input"
                        or step.unit_route_raw != base64.b64decode(record["stepEvidence"]["unitRouteRaw"], validate=True)
                        or step.step_context != record["stepEvidence"]["stepContext"]):
                    raise ModelLifecycleError("workbench_cache_hit_step_fence_changed")
                sources = list(record["sourceMembers"])
                for binding in record["parentResultBindings"]:
                    parent = await self._read_workbench_summary(owner.runtime.thread_id,
                        binding["resultRef"]["resultId"], finished=True)
                    if (parent.plan_hash != graph[0] or parent.receipt["receiptDigest"] != binding["receiptDigest"]
                            or parent.receipt["resultRef"] != binding["resultRef"]):
                        raise ModelLifecycleError("workbench_summary_parent_changed")
                    sources.extend(parent.sources)
                sources = self._summary_sources(sources)
                if (input_receipt["stableSourceRefsCount"] != len(sources)
                        or input_receipt["stableSourceRefsHash"] != jcs_sha256(sources)):
                    raise ModelLifecycleError("workbench_summary_source_closure_mismatch")
                receipt_id = cache_receipt["cacheHitReceiptId"]
                fingerprint = jcs_sha256({"producerKind": "cache_hit", "cacheHitReceiptId": receipt_id,
                    "inputVerificationId": original.verification_id})
                cursor = await self.saver.conn.execute("SELECT result_id FROM agent_workbench_summary_result WHERE binding_id=?",
                    (original.binding_id,))
                winner = await cursor.fetchone()
                if winner is not None:
                    existing = await self._read_workbench_summary(owner.runtime.thread_id, winner[0], finished=False)
                    if (existing.plan_hash != graph[0] or existing.payload_json != payload_raw
                            or existing.receipt.get("producerKind") != "cache_hit"
                            or existing.receipt.get("stableSourceRefsHash") != jcs_sha256(sources)):
                        raise ModelLifecycleError("workbench_summary_winner_conflict")
                    await self.saver.conn.commit()
                    return existing
                result_id = "sr_" + uuid.uuid4().hex
                result_ref = {"refVersion": 1, "refKind": "run_summary", "ledgerOwnerId": owner.runtime.ledger_owner_id,
                    "resultId": result_id}
                receipt = {"receiptVersion": 2, "receiptId": "srr_" + uuid.uuid4().hex, "resultRef": result_ref,
                    "storeIdentity": {"identityVersion": 1, "issuer": "nexus-agent-backend", "storeId": owner.runtime.store_id},
                    **{key: input_receipt[key] for key in ("actorUserId", "sessionId", "runId", "manifestId", "nodeId",
                        "summaryNodeId", "unitRouteHash", "unitParentBindingsHash", "logicalInputCoverage", "inputProofDigest",
                        "taskInputHash", "modelInputSemanticHash", "outputSchemaVersion")},
                    "producerKind": "cache_hit", "producerAttemptId": cache_receipt["attemptId"],
                    "committerAttemptId": owner.runtime.current_attempt_id, "producerCallId": receipt_id,
                    "callFingerprint": fingerprint, "inputVerificationId": original.verification_id,
                    "completionVerificationId": permit["completionVerificationId"], "completionVerification": permit,
                    "resultState": "complete", "payloadBytes": len(payload_raw),
                    "semanticPayloadSha256": jcs_sha256(payload), "stableSourceRefsCount": len(sources),
                    "stableSourceRefsHash": jcs_sha256(sources), "coverage": coverage,
                    "dispatchReceiptId": None, "cacheHitReceiptId": receipt_id,
                    "cacheHitLeaseId": hit.lease_id, "cacheHitHolderId": hit.holder_id,
                    "cacheHitLeaseVersion": hit.lease_version, "cacheHitOwnerTokenHash": hit.owner_token_hash,
                    "createdAt": now,
                    "expiresAt": now + get_settings().checkpoint_ttl_sec * 1000}
                receipt["receiptDigest"] = jcs_sha256(receipt)
                provenance = {"descriptor": descriptor, "input": record, "producerKind": "cache_hit",
                    "cacheHit": {"receipt": cache_receipt, "leaseId": hit.lease_id, "holderId": hit.holder_id,
                        "leaseVersion": hit.lease_version, "ownerTokenHash": hit.owner_token_hash},
                    "completionRequestRaw": base64.b64encode(completion.response.request_raw).decode(),
                    "completionResponseRaw": base64.b64encode(completion.response.raw_body).decode(),
                    "completionResponseHeaders": dict(completion.response.headers),
                    "completionPath": completion.response.path, "completionRequestNonce": completion.response.request_nonce}
                await self.saver.conn.execute("INSERT INTO agent_workbench_summary_result VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (result_id, owner.runtime.thread_id, original.binding_id, owner.runtime.store_id,
                     owner.runtime.ledger_owner_id, graph[0], caller["nodeId"], descriptor["summaryNodeId"],
                     owner.runtime.current_attempt_id, original.epoch, jcs_bytes(receipt), payload_raw,
                     jcs_bytes(sources), jcs_bytes(provenance), None, 1, receipt["expiresAt"]))
                await self.saver.conn.commit()
                return WorkbenchOwnedSummary(owner.runtime.thread_id, owner.runtime.store_id,
                    owner.runtime.ledger_owner_id, graph[0], original.binding_id, jcs_bytes(receipt), payload_raw,
                    jcs_bytes(sources), jcs_bytes(provenance), None, _WORKBENCH_SUMMARY_FACTORY)
            finally:
                await self.saver.conn.rollback()

    async def _workbench_summary_access(self, transport: WorkbenchTransport, request: dict[str, object]):
        thread_id = thread_id_for(request["actorUserId"], request["runId"])
        async with self.saver.lock:
            step = await self._read_workbench_step(thread_id, request["receiverStepContext"]["stepId"])
            record = json.loads(step.record_json)
            if (step.state != "approved_input" or step.step_context != request["receiverStepContext"]
                    or any(step.caller_request[key] != request[key] for key in
                        ("actorUserId", "sessionId", "runId", "attemptId", "agentId", "nodeId", "traceId", "manifestId"))
                    or record["lease"]["leaseId"] != request["leaseId"]):
                raise WorkbenchRegistryError("workbench_summary_step_or_lease_changed", 403)
            cursor = await self.saver.conn.execute("SELECT plan_hash,plan_json FROM agent_workbench_graph WHERE thread_id=? AND attempt_id=?",
                (thread_id, request["attemptId"]))
            graph = await cursor.fetchone()
            if graph is None:
                raise WorkbenchRegistryError("workbench_summary_plan_not_provided", 409)
        current = await transport.confirm_caller(step.caller_request, actor_user_id=request["actorUserId"],
            trace_id=request["traceId"], expected_binding_hash=record["callerBindingHash"])
        if (current.response.body["permitKind"] != "data"
                or current.authorization_partition_hash != record["authorizationPartitionHash"]
                or current.response.body["projectionId"] != request["projectionId"]
                or current.response.body["authorityVersion"] != request["readAuthority"]["authorityVersion"]):
            raise WorkbenchRegistryError("workbench_summary_current_authority_changed", 403)
        return step, current, graph

    async def workbench_summary_metadata(self, transport: WorkbenchTransport, request: dict[str, object],
                                          request_nonce: str) -> dict[str, object]:
        step, current, graph = await self._workbench_summary_access(transport, request)
        authority = request["readAuthority"]
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                fresh = await self._read_workbench_step(step.thread_id, step.step_id)
                cursor = await self.saver.conn.execute("SELECT plan_hash FROM agent_workbench_graph WHERE thread_id=? AND attempt_id=?",
                    (step.thread_id, request["attemptId"]))
                current_graph = await cursor.fetchone()
                if fresh != step or current_graph != (graph[0],):
                    raise WorkbenchRegistryError("workbench_summary_fence_changed", 409)
                summary = await self._read_workbench_summary(step.thread_id, request["resultRef"]["resultId"],
                    finished=request["purpose"] != "self_publish" or request["operationTarget"]["operation"] != "own_finish")
                receipt = summary.receipt
                registered = json.loads(step.record_json)["registeredRun"]
                if (summary.plan_hash != graph[0] or summary.store_id != registered["storeId"]
                        or summary.ledger_owner_id != registered["ledgerOwnerId"]
                        or receipt["resultRef"] != request["resultRef"]
                        or any(receipt[key] != request[key] for key in ("actorUserId", "sessionId", "runId", "manifestId"))
                        or any(receipt[key] != value for key, value in request["expectedProducer"].items())):
                    raise WorkbenchRegistryError("workbench_summary_producer_binding_mismatch", 403)
                relation = request["inputRelation"]
                if relation == "self_unit":
                    if (request["purpose"] != "self_publish" or receipt["nodeId"] != step.node_id
                            or receipt["summaryNodeId"] != step.summary_node_id or receipt["unitRouteHash"] != step.unit_route_hash
                            or request["unitParentBindingsHash"] != receipt["unitParentBindingsHash"]):
                        raise WorkbenchRegistryError("workbench_summary_self_binding_mismatch", 403)
                if relation == "internal_unit" and (receipt["nodeId"] != step.node_id or receipt["summaryNodeId"] == step.summary_node_id):
                    raise WorkbenchRegistryError("workbench_summary_parent_binding_mismatch", 403)
                if relation == "logical_result":
                    definition = next(node for node in json.loads(graph[1])["nodes"] if node["nodeId"] == step.node_id)
                    logical = request["logicalInputRefIndex"]
                    if (type(logical) is not int or not 0 <= logical < len(definition["inputRefs"])
                            or receipt["nodeId"] not in definition["parentIds"]
                            or definition["inputRefs"][logical].get("kind") != "node_result"
                            or definition["inputRefs"][logical].get("nodeId") != receipt["nodeId"]
                            or definition["inputRefs"][logical].get("outputSchemaVersion") != receipt["outputSchemaVersion"]
                            or json.loads(summary.finish_json)["response"]["logicalOutput"] is None):
                        raise WorkbenchRegistryError("workbench_summary_logical_parent_not_owned", 403)
                now = int(time.time() * 1000)
                if not authority["issuedAt"] <= now < authority["expiresAt"]:
                    raise WorkbenchRegistryError("workbench_summary_authority_expired", 409)
                context = {key: value for key, value in request.items() if key != "sourceCursor"}
                context_raw = jcs_bytes(context)
                cursor = await self.saver.conn.execute("SELECT hold_id,context_json,hold_json,state,pinned_until_ms FROM agent_workbench_summary_hold "
                    "WHERE thread_id=? AND query_id=?", (step.thread_id, request["metadataQueryId"]))
                existing = await cursor.fetchone()
                if existing is not None:
                    if existing[1] != context_raw or existing[3] != "active" or existing[4] <= now:
                        raise WorkbenchRegistryError("workbench_summary_hold_conflict", 409)
                    hold = json.loads(existing[2])
                if existing is None:
                    cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_summary_hold")
                    if (await cursor.fetchone())[0] >= 10000:
                        raise WorkbenchRegistryError("workbench_summary_hold_capacity", 503)
                    hold = {"metadataHoldId": "sh_" + uuid.uuid4().hex,
                        **{key: request[key] for key in ("purpose", "inputRelation", "bindingIndex", "resultRef", "leaseId", "holderId")},
                        "operationTargetHash": jcs_sha256(request["operationTarget"]), "receiptDigest": receipt["receiptDigest"],
                        "holdToken": uuid.uuid4().hex + uuid.uuid4().hex,
                        "pinnedUntil": min(now + 300000, authority["parentLeaseExpiresAt"], receipt["expiresAt"]),
                        "parentLeaseExpiresAt": authority["parentLeaseExpiresAt"], "holdVersion": 1}
                    await self.saver.conn.execute("INSERT INTO agent_workbench_summary_hold VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                        (hold["metadataHoldId"], receipt["resultRef"]["resultId"], step.thread_id, request["attemptId"],
                         request["leaseId"], request["holderId"], request["metadataQueryId"], context_raw, jcs_bytes(hold), "active", 1, hold["pinnedUntil"]))
                ordinal = 0
                if request["sourceCursor"] is not None:
                    cursor = await self.saver.conn.execute("SELECT ordinal FROM agent_workbench_summary_cursor WHERE cursor=? AND hold_id=? AND expires_at_ms>?",
                        (request["sourceCursor"], hold["metadataHoldId"], now))
                    position = await cursor.fetchone()
                    if position is None:
                        raise WorkbenchRegistryError("workbench_summary_cursor_not_owned", 403)
                    ordinal = position[0]
                sources = summary.sources
                end = min(ordinal + 64, len(sources))
                while True:
                    next_cursor = None
                    if end < len(sources):
                        cursor = await self.saver.conn.execute("SELECT cursor FROM agent_workbench_summary_cursor WHERE hold_id=? AND ordinal=? AND expires_at_ms>?",
                            (hold["metadataHoldId"], end, now))
                        saved_cursor = await cursor.fetchone()
                        next_cursor = uuid.uuid4().hex if saved_cursor is None else saved_cursor[0]
                    page = {"purpose": request["purpose"], "inputRelation": relation, "bindingIndex": request["bindingIndex"],
                        "operationTargetHash": hold["operationTargetHash"], "receiptDigest": receipt["receiptDigest"],
                        "sourceRefsCount": len(sources), "sourceRefsHash": receipt["stableSourceRefsHash"],
                        "startOrdinal": ordinal, "endOrdinal": end, "refs": sources[ordinal:end],
                        "nextCursor": next_cursor, "terminal": end == len(sources)}
                    page["pageSha256"] = jcs_sha256({key: page[key] for key in ("receiptDigest", "startOrdinal", "endOrdinal", "refs")})
                    response = {"proofVersion": 2, **{key: request[key] for key in
                        ("purpose", "inputRelation", "bindingIndex", "logicalInputRefIndex", "unitParentBindingsHash", "metadataQueryId")},
                        "operationTargetHash": hold["operationTargetHash"], "requestNonce": request_nonce,
                        "storeIdentity": receipt["storeIdentity"], "lookupAuthority": "exact_verified_store", "status": "durable",
                        "receipt": receipt, "sourcePage": page, "hold": hold, "observedAt": now,
                        "expiresAt": min(now + 60000, authority["expiresAt"], step.expires_at_ms,
                            current.response.body["expiresAt"], hold["pinnedUntil"])}
                    if len(jcs_bytes(response)) <= 32768:
                        break
                    if end <= ordinal + 1:
                        raise WorkbenchRegistryError("workbench_summary_metadata_too_large", 413)
                    end -= 1
                if response["expiresAt"] <= now:
                    raise WorkbenchRegistryError("workbench_summary_lease_expired", 409)
                if next_cursor is not None and saved_cursor is None:
                    cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_summary_cursor")
                    if (await cursor.fetchone())[0] >= 10000:
                        raise WorkbenchRegistryError("workbench_summary_cursor_capacity", 503)
                    await self.saver.conn.execute("INSERT INTO agent_workbench_summary_cursor VALUES(?,?,?,?)",
                        (next_cursor, hold["metadataHoldId"], end, hold["pinnedUntil"]))
                await self.saver.conn.commit()
                return response
            finally:
                await self.saver.conn.rollback()

    async def workbench_summary_holds(self, transport: WorkbenchTransport, request: dict[str, object], *, renew: bool):
        thread_id = thread_id_for(request["actorUserId"], request["runId"])
        async with self.saver.lock:
            existing = []
            for token in request["holds"]:
                cursor = await self.saver.conn.execute("SELECT context_json,hold_json,state,version,pinned_until_ms FROM agent_workbench_summary_hold "
                    "WHERE thread_id=? AND hold_id=? AND attempt_id=? AND lease_id=? AND holder_id=?",
                    (thread_id, token["metadataHoldId"], request["attemptId"], request["leaseId"], request["holderId"]))
                row = await cursor.fetchone()
                if row is None:
                    raise WorkbenchRegistryError("workbench_summary_hold_not_owned", 403)
                context, hold = json.loads(row[0]), json.loads(row[1])
                if (any(context[key] != request[key] for key in ("actorUserId", "sessionId", "runId", "attemptId", "manifestId", "traceId"))
                        or not hmac.compare_digest(token["holdToken"], hold["holdToken"])
                        or any(token[key] != hold[key] for key in
                            ("metadataHoldId", "purpose", "inputRelation", "bindingIndex", "operationTargetHash"))):
                    raise WorkbenchRegistryError("workbench_summary_hold_binding_mismatch", 403)
                existing.append((token, row, context, hold))
        accesses = []
        if renew:
            for token, row, context, hold in existing:
                accesses.append(await self._workbench_summary_access(transport, context))
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                now = int(time.time() * 1000)
                renewed, released = [], 0
                for index, (token, previous, context, hold) in enumerate(existing):
                    cursor = await self.saver.conn.execute("SELECT context_json,hold_json,state,version,pinned_until_ms FROM agent_workbench_summary_hold WHERE hold_id=? AND thread_id=?",
                        (token["metadataHoldId"], thread_id))
                    row = await cursor.fetchone()
                    if row != previous:
                        raise WorkbenchRegistryError("workbench_summary_hold_version_conflict", 409)
                    if not renew:
                        cursor = await self.saver.conn.execute("UPDATE agent_workbench_summary_hold SET state=?,pinned_until_ms=?,version=version+1 "
                            "WHERE hold_id=? AND state=? AND version=?", ("released", now, token["metadataHoldId"], "active", row[3]))
                        released += cursor.rowcount
                        continue
                    step, current, graph = accesses[index]
                    fresh = await self._read_workbench_step(thread_id, step.step_id)
                    cursor = await self.saver.conn.execute("SELECT plan_hash FROM agent_workbench_graph WHERE thread_id=? AND attempt_id=?",
                        (thread_id, request["attemptId"]))
                    current_graph = await cursor.fetchone()
                    authority = request["renewAuthority"]
                    if (fresh != step or current_graph != (graph[0],) or row[2] != "active" or row[4] <= now
                            or token["holdVersion"] != row[3] or authority["expiresAt"] <= now):
                        raise WorkbenchRegistryError("workbench_summary_hold_or_fence_expired", 409)
                    summary = await self._read_workbench_summary(thread_id, hold["resultRef"]["resultId"], finished=False)
                    if summary.plan_hash != graph[0]:
                        raise WorkbenchRegistryError("workbench_summary_hold_plan_changed", 409)
                    hold = {**hold, "holdVersion": row[3] + 1, "parentLeaseExpiresAt": authority["parentLeaseExpiresAt"],
                        "pinnedUntil": min(now + 300000, authority["parentLeaseExpiresAt"], summary.receipt["expiresAt"],
                            current.response.body["expiresAt"], step.expires_at_ms)}
                    await self.saver.conn.execute("UPDATE agent_workbench_summary_hold SET hold_json=?,version=?,pinned_until_ms=? "
                        "WHERE hold_id=? AND version=? AND state=?",
                        (jcs_bytes(hold), hold["holdVersion"], hold["pinnedUntil"], token["metadataHoldId"], row[3], "active"))
                    renewed.append(hold)
                await self.saver.conn.commit()
                return {"renewed": True, "holds": renewed} if renew else {"released": True, "releasedCount": released}
            finally:
                await self.saver.conn.rollback()

    async def record_workbench_cache_miss(self, owner: WorkbenchRunOwner, original: WorkbenchModelInput,
                                          miss_receipt: dict[str, object]) -> None:
        record = json.loads(original.record_json)
        input_receipt = record.get("receipt", {})
        cache_identity = record.get("cacheIdentity", {})
        if (not isinstance(miss_receipt, dict) or miss_receipt.get("receiptVersion") != 1
                or miss_receipt.get("actorUserId") != owner.runtime.actor_user_id
                or miss_receipt.get("sessionId") != owner.runtime.session_id
                or miss_receipt.get("runId") != owner.runtime.run_id
                or miss_receipt.get("attemptId") != owner.runtime.current_attempt_id
                or miss_receipt.get("manifestId") != owner.manifest_id
                or miss_receipt.get("nodeId") != input_receipt.get("nodeId")
                or miss_receipt.get("summaryNodeId") != input_receipt.get("summaryNodeId")
                or miss_receipt.get("unitRouteHash") != input_receipt.get("unitRouteHash")
                or miss_receipt.get("inputVerificationId") != original.verification_id
                or miss_receipt.get("environmentId") != cache_identity.get("environmentId")
                or miss_receipt.get("cacheKey") != input_receipt.get("cacheKey")
                or miss_receipt.get("reason") not in {"absent", "expired", "identity_mismatch"}):
            raise ModelLifecycleError("workbench_cache_miss_receipt_invalid")
        raw = jcs_bytes(miss_receipt).decode()
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(owner.runtime, live=True)
                await self._require_owned_input(owner.runtime, original, dispatch=False)
                cursor = await self.saver.conn.execute(
                    "SELECT fingerprint,result_json FROM agent_call_commits "
                    "WHERE thread_id=? AND kind='workbench_cache_miss' AND call_id=?",
                    (owner.runtime.thread_id, original.binding_id))
                existing = await cursor.fetchone()
                if existing is not None:
                    prior = json.loads(existing[1])
                    if (existing[0] != owner.runtime.current_attempt_id
                            or prior.get("inputVerificationId") != original.verification_id
                            or prior.get("cacheKey") != input_receipt.get("cacheKey")):
                        raise ModelLifecycleError("workbench_cache_miss_conflict")
                    await self.saver.conn.commit()
                    return
                await self.saver.conn.execute(
                    "INSERT INTO agent_call_commits VALUES(?,?,?,?,?)",
                    (owner.runtime.thread_id, "workbench_cache_miss", original.binding_id,
                     owner.runtime.current_attempt_id, raw))
                await self.saver.conn.commit()
            finally:
                await self.saver.conn.rollback()

    async def workbench_cache_reconcile_proof(
        self,
        owner: WorkbenchRunOwner,
        previous: dict[str, object],
        reconcile_token: str,
    ) -> dict[str, object] | None:
        required_keys = {"actorUserId", "environmentId", "ownerRunId", "ownerCallId",
            "ownerAttemptId", "fingerprint", "ledgerOwnerId", "fencingToken"}
        if (not isinstance(previous, dict) or set(previous) != required_keys
                or not isinstance(reconcile_token, str) or not reconcile_token
                or type(previous.get("actorUserId")) is not int
                or type(previous.get("fencingToken")) is not int or previous["fencingToken"] < 1
                or any(not isinstance(previous.get(k), str) or not previous[k]
                    for k in ("environmentId", "ownerRunId", "ownerCallId", "ownerAttemptId", "fingerprint", "ledgerOwnerId"))):
            return None
        if (previous["actorUserId"] != owner.runtime.actor_user_id
                or previous["ledgerOwnerId"] != owner.runtime.ledger_owner_id):
            return None
        prev_thread_id = thread_id_for(previous["actorUserId"], previous["ownerRunId"])
        async with self.saver.lock:
            cursor = await self.saver.conn.execute(
                "SELECT 1 FROM agent_workbench_store WHERE id=1 AND store_id=? AND ledger_owner_id=?",
                (owner.runtime.store_id, owner.runtime.ledger_owner_id))
            if await cursor.fetchone() is None:
                return None
            cursor = await self.saver.conn.execute(
                "SELECT 1 FROM agent_workbench_accepted_run "
                "WHERE thread_id=? AND store_id=? AND ledger_owner_id=? AND actor_user_id=? "
                "AND session_id=? AND run_id=? AND state='accepted'",
                (prev_thread_id, owner.runtime.store_id, owner.runtime.ledger_owner_id,
                 owner.runtime.actor_user_id, owner.runtime.session_id, previous["ownerRunId"]))
            if await cursor.fetchone() is None:
                return None
            cursor = await self.saver.conn.execute(
                "SELECT * FROM agent_model_lifecycle WHERE thread_id=? AND call_id=?",
                (prev_thread_id, previous["ownerCallId"]))
            row = await cursor.fetchone()
            result_ref = None
            result_sha = None
            if row is None:
                cursor = await self.saver.conn.execute(
                    "SELECT 1 FROM agent_workbench_graph_call WHERE thread_id=? AND runtime_call_id=?",
                    (prev_thread_id, previous["ownerCallId"]))
                if await cursor.fetchone() is not None:
                    return None
                cursor = await self.saver.conn.execute(
                    "SELECT 1 FROM agent_call_ledger WHERE thread_id=? AND call_id=?",
                    (prev_thread_id, previous["ownerCallId"]))
                if await cursor.fetchone() is not None:
                    return None
                status, dispatch_exists, ever_claimed, stream_closed, closed_at = "absent", False, False, False, None
            else:
                lifecycle = self._model_receipt(row)
                if (lifecycle.fingerprint != previous["fingerprint"]
                        or lifecycle.owner.store_id != owner.runtime.store_id
                        or lifecycle.owner.ledger_owner_id != previous["ledgerOwnerId"]
                        or lifecycle.owner.actor_user_id != previous["actorUserId"]
                        or lifecycle.owner.session_id != owner.runtime.session_id
                        or lifecycle.owner.run_id != previous["ownerRunId"]):
                    return None
                if (lifecycle.ended_at_ms is None or lifecycle.transport_state != "closed"
                        or lifecycle.ack is None):
                    return None
                ever_claimed = True
                dispatch_exists = lifecycle.send_entered_at_ms is not None
                stream_closed = True
                closed_at = lifecycle.ended_at_ms
                if lifecycle.ack.outcome == "rejected":
                    status = "rejected"
                elif (lifecycle.closure is None or lifecycle.closure.error_code is not None
                        or lifecycle.closure.end_kind != "eof"):
                    status = "failed"
                else:
                    cursor = await self.saver.conn.execute(
                        "SELECT receipt_json FROM agent_workbench_summary_result "
                        "WHERE thread_id=? AND finish_json IS NOT NULL", (prev_thread_id,))
                    matched = []
                    for (receipt_raw,) in await cursor.fetchall():
                        receipt = json.loads(receipt_raw)
                        if (receipt.get("producerKind") == "model_call"
                                and receipt.get("resultState") == "complete"
                                and receipt.get("producerCallId") == previous["ownerCallId"]
                                and receipt.get("callFingerprint") == previous["fingerprint"]
                                and receipt.get("committerAttemptId") == previous["ownerAttemptId"]):
                            matched.append(receipt)
                    if len(matched) != 1:
                        return None
                    status = "committed"
                    result_ref = matched[0]["resultRef"]
                    result_sha = matched[0]["semanticPayloadSha256"]
        now = int(time.time() * 1000)
        if closed_at is not None and closed_at > now:
            return None
        unsigned: dict[str, object] = {
            "version": 2,
            "proofId": "lp_" + uuid.uuid4().hex,
            "previous": dict(previous),
            "storeIdentity": {"identityVersion": 1, "issuer": "nexus-agent-backend", "storeId": owner.runtime.store_id},
            "lookupAuthority": "exact_verified_store",
            "status": status,
            "dispatchReceiptExists": dispatch_exists,
            "everClaimed": ever_claimed,
            "streamClosed": stream_closed,
            "observedAt": now,
            "expiresAt": now + 30000,
            "requestNonce": uuid.uuid4().hex,
            "reconcileToken": reconcile_token,
        }
        if closed_at is not None:
            unsigned["closedAt"] = closed_at
        if result_ref is not None:
            unsigned["resultRef"] = result_ref
        if result_sha is not None:
            unsigned["resultSha256"] = result_sha
        return {**unsigned, "proofSignature": owner.transport.sign_canonical(unsigned)}

    async def _workbench_run_usage_locked(self, owner: WorkbenchRunOwner) -> dict[str, object]:
        cursor = await self.saver.conn.execute(
            "SELECT * FROM agent_model_lifecycle WHERE thread_id=? AND send_entered_at_ms IS NOT NULL",
            (owner.runtime.thread_id,))
        sent_call_ids: set[str] = set()
        for row in await cursor.fetchall():
            lifecycle = self._model_receipt(row)
            if lifecycle.owner == owner.runtime:
                sent_call_ids.add(lifecycle.call_id)
        model_calls = len(sent_call_ids)
        cursor = await self.saver.conn.execute(
            "SELECT call_id,result_json FROM agent_call_commits WHERE thread_id=? AND kind='model_usage'",
            (owner.runtime.thread_id,))
        reported_by_call: dict[str, dict[str, object]] = {}
        for call_id, result_json in await cursor.fetchall():
            payload = json.loads(result_json)
            if not isinstance(payload, dict):
                continue
            runtime_id = payload.get("runtimeCallId") if isinstance(payload.get("runtimeCallId"), str) else call_id
            if runtime_id in sent_call_ids and runtime_id not in reported_by_call:
                reported_by_call[runtime_id] = payload
        reported_calls = len(reported_by_call)
        cursor = await self.saver.conn.execute(
            "SELECT binding_id,receipt_json FROM agent_workbench_summary_result "
            "WHERE thread_id=? AND attempt_id=? AND finish_json IS NOT NULL",
            (owner.runtime.thread_id, owner.runtime.current_attempt_id))
        hit_bindings: set[str] = set()
        for binding_id, receipt_json in await cursor.fetchall():
            receipt = json.loads(receipt_json)
            if (receipt.get("producerKind") == "cache_hit"
                    and receipt.get("actorUserId") == owner.runtime.actor_user_id
                    and receipt.get("sessionId") == owner.runtime.session_id
                    and receipt.get("runId") == owner.runtime.run_id
                    and receipt.get("manifestId") == owner.manifest_id):
                hit_bindings.add(binding_id)
        cursor = await self.saver.conn.execute(
            "SELECT call_id,result_json FROM agent_call_commits "
            "WHERE thread_id=? AND kind='workbench_cache_miss' AND fingerprint=?",
            (owner.runtime.thread_id, owner.runtime.current_attempt_id))
        miss_bindings: set[str] = set()
        for binding_id, result_json in await cursor.fetchall():
            if binding_id in hit_bindings:
                continue
            miss = json.loads(result_json)
            if (isinstance(miss, dict)
                    and miss.get("actorUserId") == owner.runtime.actor_user_id
                    and miss.get("sessionId") == owner.runtime.session_id
                    and miss.get("runId") == owner.runtime.run_id
                    and miss.get("attemptId") == owner.runtime.current_attempt_id
                    and miss.get("manifestId") == owner.manifest_id):
                miss_bindings.add(binding_id)
        cache_hits = len(hit_bindings)
        cache_misses = len(miss_bindings)
        cache_lookups = cache_hits + cache_misses
        cache_hit_rate = round(cache_hits / cache_lookups, 4) if cache_lookups > 0 else None
        if model_calls == 0 and cache_hits > 0:
            input_tokens: int | None = 0
            output_tokens: int | None = 0
            total_tokens: int | None = 0
            usage_reported = True
            usage_complete = True
        elif reported_calls == 0:
            input_tokens = output_tokens = total_tokens = None
            usage_reported = False
            usage_complete = False
        else:
            def _sum_field(key: str) -> int | None:
                total = 0
                for entry in reported_by_call.values():
                    val = entry.get(key)
                    if type(val) is not int or val < 0:
                        return None
                    total += val
                return total

            input_tokens = _sum_field("inputTokens")
            output_tokens = _sum_field("outputTokens")
            total_tokens = _sum_field("totalTokens")
            usage_reported = True
            usage_complete = (reported_calls == model_calls
                and input_tokens is not None and output_tokens is not None)
        return {
            "modelCalls": model_calls,
            "usageReportedCalls": reported_calls,
            "usageReported": usage_reported,
            "usageComplete": usage_complete,
            "inputTokens": input_tokens,
            "outputTokens": output_tokens,
            "totalTokens": total_tokens,
            "cacheHits": cache_hits,
            "cacheMisses": cache_misses,
            "cacheLookups": cache_lookups,
            "cacheHitRate": cache_hit_rate,
        }

    async def workbench_run_usage(self, owner: WorkbenchRunOwner) -> dict[str, object]:
        async with self.saver.lock:
            await self._require_model_runtime(owner.runtime, live=True)
            return await self._workbench_run_usage_locked(owner)

    async def save_workbench_job(self, owner: WorkbenchRunOwner, roles: WorkbenchResponse,
                                 state: dict[str, object], budget) -> None:
        plan = owner.transport.authenticate_roles(owner, roles)
        definitions = {node["nodeId"]: node for node in plan["nodes"]}
        required_nodes = sorted(node["nodeId"] for node in plan["nodes"] if node["required"] is True)
        runtime_roles = {role["nodeId"]: role for role in json.loads(roles.raw_body)["roleRuntime"]}
        failure = None
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                await self._require_model_runtime(owner.runtime, live=True)
                cursor = await self.saver.conn.execute(
                    "SELECT a.store_id,a.ledger_owner_id,a.actor_user_id,a.session_id,a.run_id,"
                    "a.producer_attempt_id,a.current_attempt_id,a.state,"
                    "r.actor_user_id,r.session_id,r.run_id,r.protocol,r.attempt_id "
                    "FROM agent_workbench_accepted_run a JOIN agent_runs r ON r.thread_id=a.thread_id "
                    "JOIN agent_workbench_store s ON s.id=1 AND s.store_id=a.store_id AND s.ledger_owner_id=a.ledger_owner_id "
                    "WHERE a.thread_id=?", (owner.runtime.thread_id,))
                accepted = await cursor.fetchone()
                if accepted != (owner.runtime.store_id, owner.runtime.ledger_owner_id,
                        owner.runtime.actor_user_id, owner.runtime.session_id, owner.runtime.run_id,
                        owner.runtime.producer_attempt_id, owner.runtime.current_attempt_id, "accepted",
                        owner.runtime.actor_user_id, owner.runtime.session_id, owner.runtime.run_id,
                        owner.runtime.protocol, owner.runtime.current_attempt_id):
                    raise ModelLifecycleError("workbench_job_accepted_run_fence_changed")
                cursor = await self.saver.conn.execute(
                    "SELECT attempt_id,plan_hash,graph_version,evidence_json FROM agent_workbench_job WHERE thread_id=?",
                    (owner.runtime.thread_id,))
                existing_job = await cursor.fetchone()
                cursor = await self.saver.conn.execute("SELECT attempt_id,snapshot_hash,plan_hash,plan_json,state_json,version "
                    "FROM agent_workbench_graph WHERE thread_id=?", (owner.runtime.thread_id,))
                graph = await cursor.fetchone()
                if (graph is None or graph[:3] != (owner.runtime.current_attempt_id, owner.snapshot_hash, plan["planHash"])
                        or json.loads(graph[3]) != plan or jcs_bytes(json.loads(graph[4])) != jcs_bytes(state)):
                    raise ModelLifecycleError("workbench_job_graph_fence_changed")
                evidence = {"jobVersion": 1, "state": "unknown", "reason": None,
                    "actorUserId": owner.runtime.actor_user_id, "sessionId": owner.runtime.session_id,
                    "runId": owner.runtime.run_id, "manifestId": owner.manifest_id,
                    "threadId": owner.runtime.thread_id, "attemptId": owner.runtime.current_attempt_id,
                    "producerAttemptId": owner.runtime.producer_attempt_id, "planHash": plan["planHash"],
                    "storeIdentity": {"identityVersion": 1, "issuer": "nexus-agent-backend", "storeId": owner.runtime.store_id},
                    "ledgerOwnerId": owner.runtime.ledger_owner_id, "snapshotHash": owner.snapshot_hash,
                    "graphStateSHA256": jcs_sha256(state),
                    "graphVersion": graph[5], "requiredNodes": required_nodes, "nodes": {}, "calls": {},
                    "budget": None, "usage": None, "ordinaryFinal": None, "sourceClosureCount": None, "sourceClosureHash": None,
                    "observedAt": int(time.time() * 1000)}
                failure_state = "unknown"
                try:
                    if not required_nodes or set(state["nodes"]) != set(definitions):
                        raise ModelLifecycleError("workbench_logical_plan_node_mismatch")
                    if state.get("cancelled") or state.get("cancelRequested") or state.get("cancelError"):
                        raise ModelLifecycleError("workbench_job_cancelled_or_unconfirmed")
                    cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_model_lifecycle "
                        "WHERE thread_id=? AND send_entered_at_ms IS NOT NULL", (owner.runtime.thread_id,))
                    actual_sends = (await cursor.fetchone())[0]
                    if not dataclasses.is_dataclass(budget) or isinstance(budget, type):
                        raise ModelLifecycleError("workbench_budget_snapshot_not_provided")
                    persisted_budget = dataclasses.replace(budget, model_calls_started=actual_sends)
                    evidence["budget"] = self._workbench_budget_evidence(owner, persisted_budget, actual_calls=actual_sends)
                    cursor = await self.saver.conn.execute("SELECT * FROM agent_workbench_graph_call WHERE thread_id=? ORDER BY call_id LIMIT 513",
                        (owner.runtime.thread_id,))
                    allocated = await cursor.fetchall()
                    if len(allocated) > 512:
                        raise ModelLifecycleError("workbench_job_call_capacity")
                    units_by_node = {node_id: [] for node_id in definitions}
                    ordinary_by_call, closure = {}, []
                    closed_count = 0
                    for call in allocated:
                        call_id, node_id, binding_id, attempt, fingerprint, kind, runtime_call_id, call_state = call[1:9]
                        if attempt != owner.runtime.current_attempt_id:
                            raise ModelLifecycleError("workbench_job_call_attempt_retired")
                        if runtime_call_id is None:
                            if call_state != "allocated":
                                raise ModelLifecycleError("workbench_job_claim_without_runtime_receipt")
                            evidence["calls"][call_id] = {"state": "neverClaimed", "nodeId": node_id, "bindingId": binding_id,
                                "attemptId": attempt, "everClaimed": False, "runtimeCallId": None}
                            continue
                        if call_state != "claimed":
                            raise ModelLifecycleError("workbench_job_call_not_claimed")
                        cursor = await self.saver.conn.execute("SELECT * FROM agent_model_lifecycle WHERE thread_id=? AND call_id=?",
                            (owner.runtime.thread_id, runtime_call_id))
                        lifecycle_row = await cursor.fetchone()
                        if lifecycle_row is None:
                            raise ModelLifecycleError("workbench_job_lifecycle_not_provided")
                        lifecycle = self._model_receipt(lifecycle_row)
                        if lifecycle.owner != owner.runtime or lifecycle.fingerprint != fingerprint:
                            raise ModelLifecycleError("workbench_job_lifecycle_owner_mismatch")
                        if lifecycle.ack is not None and lifecycle.ack.outcome == "rejected":
                            failure_state = "failed"
                            raise ModelLifecycleError("workbench_provider_ack_not_accepted")
                        if kind != "data" or node_id not in definitions:
                            # A system ordinary result is never promoted to a data
                            # summary. Mixed-plan finalization needs its own proof.
                            raise ModelLifecycleError("workbench_job_data_summary_binding_not_provided")
                        cursor = await self.saver.conn.execute("SELECT record_json FROM agent_workbench_owned_input WHERE thread_id=? AND binding_id=?",
                            (owner.runtime.thread_id, binding_id))
                        input_row = await cursor.fetchone()
                        if input_row is None:
                            raise ModelLifecycleError("workbench_job_owned_input_not_provided")
                        input_record = json.loads(input_row[0])
                        original = input_record["receipt"]
                        caller = json.loads(base64.b64decode(input_record["stepEvidence"]["callerRequestRaw"], validate=True))
                        closed = await self._closed_workbench_input_evidence(caller, binding_id=binding_id)
                        if isinstance(closed, str) or closed["state"] != "closed_candidate":
                            if not isinstance(closed, str) and closed.get("finishReason") in {"error", "timeout", "cancelled"}:
                                failure_state = "failed"
                            raise ModelLifecycleError("workbench_closed_model_evidence_not_provided" if isinstance(closed, str) else closed["reason"])
                        step = await self._read_workbench_step(owner.runtime.thread_id, input_record["stepEvidence"]["stepContext"]["stepId"])
                        if (closed["runtimeCallId"] != runtime_call_id or closed["inputFingerprint"] != fingerprint
                                or input_record.get("planHash") != plan["planHash"]
                                or step.step_context != input_record["stepEvidence"]["stepContext"]
                                or step.epoch < 1 or step.entry_attempt_id != attempt
                                or original["taskInputHash"] != definitions[node_id]["taskInputHash"]):
                            raise ModelLifecycleError("workbench_job_input_epoch_or_plan_mismatch")
                        owner.transport.verify_historical_input_witness(WorkbenchTransport.compact_input_witness(input_record), original)
                        cursor = await self.saver.conn.execute("SELECT result_id FROM agent_workbench_summary_result WHERE thread_id=? AND binding_id=?",
                            (owner.runtime.thread_id, binding_id))
                        result_row = await cursor.fetchone()
                        if result_row is None:
                            raise ModelLifecycleError("workbench_summary_result_not_provided")
                        summary = await self._read_workbench_summary(owner.runtime.thread_id, result_row[0], finished=True)
                        receipt, provenance, finish = summary.receipt, json.loads(summary.provenance_json), json.loads(summary.finish_json)
                        if ((summary.store_id, summary.ledger_owner_id, summary.plan_hash, summary.binding_id) !=
                                (owner.runtime.store_id, owner.runtime.ledger_owner_id, plan["planHash"], binding_id)
                                or receipt["nodeId"] != node_id or receipt["producerCallId"] != runtime_call_id
                                or receipt["producerAttemptId"] != closed["modelAttemptId"]
                                or receipt["committerAttemptId"] != attempt or receipt["callFingerprint"] != fingerprint
                                or receipt["resultState"] != "complete" or receipt["inputVerificationId"] != closed["originalInputVerificationId"]
                                or receipt["resultRef"]["ledgerOwnerId"] != owner.runtime.ledger_owner_id
                                or provenance["graphCallId"] != call_id or provenance["input"] != input_record
                                or provenance["closed"] != closed or finish["response"]["accepted"] is not True
                                or finish["response"]["finishEvidence"]["epoch"] != step.epoch
                                or finish["response"]["finishEvidence"]["attemptId"] != attempt
                                or finish["response"]["finishEvidence"]["planHash"] != plan["planHash"]):
                            raise ModelLifecycleError("workbench_job_summary_binding_mismatch")
                        descriptor = provenance["descriptor"]
                        declared = len(descriptor["rawSourceBindings"]) + len(descriptor["parentEdges"])
                        if self._summary_payload(closed["modelResult"]["text"], summary.sources, declared) != summary.payload_json:
                            raise ModelLifecycleError("workbench_job_summary_payload_mismatch")
                        if (receipt["stableSourceRefsHash"] != original["stableSourceRefsHash"]
                                or receipt["stableSourceRefsCount"] != original["stableSourceRefsCount"]
                                or receipt["logicalInputCoverage"] != original["logicalInputCoverage"]):
                            raise ModelLifecycleError("workbench_job_required_source_closure_mismatch")
                        unit = {"summaryNodeId": receipt["summaryNodeId"], "unitRouteHash": receipt["unitRouteHash"],
                            "resultRef": receipt["resultRef"], "receiptDigest": receipt["receiptDigest"],
                            "semanticPayloadSha256": receipt["semanticPayloadSha256"], "sourceRefsHash": receipt["stableSourceRefsHash"],
                            "sourceRefsCount": receipt["stableSourceRefsCount"], "coverage": receipt["coverage"],
                            "logicalInputCoverage": receipt["logicalInputCoverage"], "stepContext": step.step_context,
                            "producerAttemptId": receipt["producerAttemptId"], "committerAttemptId": attempt,
                            "callId": call_id, "runtimeCallId": runtime_call_id, "bindingId": binding_id,
                            "inputVerificationId": receipt["inputVerificationId"], "inputFingerprint": fingerprint,
                            "modelResultHash": closed["modelResultHash"], "modelClaimedAt": closed["modelClaimedAt"],
                            "modelSendEnteredAt": closed["modelSendEnteredAt"], "modelEndedAt": closed["modelEndedAt"],
                            "providerAck": closed["providerAck"], "transportClosure": closed["transportClosure"],
                            "endKind": closed["modelResult"]["endKind"], "finishReason": closed["finishReason"],
                            "errorCode": closed["modelResult"]["errorCode"], "finishResponseSHA256": finish["responseRawSHA256"],
                            "logicalOutput": finish["response"]["logicalOutput"]}
                        units_by_node[node_id].append(unit)
                        evidence["calls"][call_id] = {"state": "closed", "nodeId": node_id, "bindingId": binding_id,
                            "attemptId": attempt, "everClaimed": True, "runtimeCallId": runtime_call_id,
                            "inputFingerprint": fingerprint, "modelResultHash": closed["modelResultHash"]}
                        ordinary_by_call[call_id] = closed["modelResult"]
                        closure.extend(summary.sources)
                        closed_count += 1
                    if closed_count != actual_sends:
                        raise ModelLifecycleError("workbench_job_unregistered_model_send")
                    cursor = await self.saver.conn.execute("SELECT result_id,binding_id FROM agent_workbench_summary_result "
                        "WHERE thread_id=? AND attempt_id=?", (owner.runtime.thread_id, owner.runtime.current_attempt_id))
                    for result_id, binding_id in await cursor.fetchall():
                        candidate = await self._read_workbench_summary(owner.runtime.thread_id, result_id, finished=True)
                        candidate_receipt = candidate.receipt
                        if candidate_receipt.get("producerKind") != "cache_hit":
                            continue
                        if (candidate.plan_hash != plan["planHash"] or candidate.binding_id != binding_id
                                or candidate_receipt.get("committerAttemptId") != owner.runtime.current_attempt_id
                                or candidate_receipt.get("nodeId") not in definitions):
                            raise ModelLifecycleError("workbench_job_cache_hit_owner_mismatch")
                        provenance = json.loads(candidate.provenance_json)
                        input_record = provenance.get("input")
                        if not isinstance(input_record, dict) or input_record.get("planHash") != plan["planHash"]:
                            raise ModelLifecycleError("workbench_job_cache_hit_input_mismatch")
                        cursor = await self.saver.conn.execute("SELECT record_json FROM agent_workbench_owned_input "
                            "WHERE thread_id=? AND binding_id=?", (owner.runtime.thread_id, binding_id))
                        input_row = await cursor.fetchone()
                        if input_row is None or json.loads(input_row[0]) != input_record:
                            raise ModelLifecycleError("workbench_job_cache_hit_input_mismatch")
                        self._verify_workbench_cache_hit_summary(candidate, provenance, input_record["receipt"], owner.transport)
                        step = await self._read_workbench_step(owner.runtime.thread_id,
                            input_record["stepEvidence"]["stepContext"]["stepId"])
                        descriptor = provenance["descriptor"]
                        node_id = candidate_receipt["nodeId"]
                        node = state["nodes"][node_id]
                        finish = json.loads(candidate.finish_json)
                        logical = finish["response"].get("logicalOutput")
                        cache_evidence = provenance["cacheHit"]
                        wbch = cache_evidence["receipt"]
                        fingerprint = candidate_receipt["callFingerprint"]
                        if (step.epoch != input_record["stepEvidence"]["stepContext"]["epoch"]
                                or step.state != "approved_input" or step.step_context != input_record["stepEvidence"]["stepContext"]
                                or descriptor["nodeTaskInputHash"] != definitions[node_id]["taskInputHash"]
                                or candidate_receipt["resultRef"] not in node.get("summaryResultRefs", [])):
                            raise ModelLifecycleError("workbench_job_cache_hit_graph_binding_mismatch")
                        if descriptor["exportsLogical"]:
                            if (node.get("cacheHitResultRef") != candidate_receipt["resultRef"]
                                    or node.get("cacheHitReceiptId") != wbch["cacheHitReceiptId"]
                                    or node.get("cacheHitReceiptDigest") != jcs_sha256(wbch)
                                    or node.get("summaryResultRef") != candidate_receipt["resultRef"]
                                    or not isinstance(logical, dict)
                                    or any(logical.get(key) != candidate_receipt.get(key) for key in
                                        ("nodeId", "summaryNodeId", "unitRouteHash", "resultRef", "receiptDigest", "outputSchemaVersion"))):
                                raise ModelLifecycleError("workbench_job_cache_hit_graph_binding_mismatch")
                        elif logical is not None:
                            raise ModelLifecycleError("workbench_job_cache_hit_graph_binding_mismatch")
                        declared = len(descriptor["rawSourceBindings"]) + len(descriptor["parentEdges"])
                        if (candidate.payload.get("coverage", {}).get("declaredInputCount") != declared
                                or candidate.payload.get("coverage", {}).get("receivedInputCount") != declared
                                or descriptor["exportsLogical"] and node.get("text") != candidate.payload_json.decode("utf-8")):
                            raise ModelLifecycleError("workbench_job_cache_hit_payload_mismatch")
                        unit = {"producerKind": "cache_hit", "summaryNodeId": candidate_receipt["summaryNodeId"],
                            "unitRouteHash": candidate_receipt["unitRouteHash"], "resultRef": candidate_receipt["resultRef"],
                            "receiptDigest": candidate_receipt["receiptDigest"],
                            "semanticPayloadSha256": candidate_receipt["semanticPayloadSha256"],
                            "sourceRefsHash": candidate_receipt["stableSourceRefsHash"],
                            "sourceRefsCount": candidate_receipt["stableSourceRefsCount"],
                            "coverage": candidate_receipt["coverage"], "logicalInputCoverage": candidate_receipt["logicalInputCoverage"],
                            "stepContext": step.step_context, "producerAttemptId": candidate_receipt["producerAttemptId"],
                            "committerAttemptId": candidate_receipt["committerAttemptId"],
                            "bindingId": binding_id, "inputVerificationId": candidate_receipt["inputVerificationId"],
                            "inputFingerprint": fingerprint, "cacheHitReceiptId": wbch["cacheHitReceiptId"],
                            "cacheHitReceiptDigest": jcs_sha256(wbch),
                            "completionVerificationId": candidate_receipt["completionVerificationId"],
                            "finishResponseSHA256": finish["responseRawSHA256"], "logicalOutput": logical}
                        units_by_node[node_id].append(unit)
                        closure.extend(candidate.sources)
                    for node_id in required_nodes:
                        node = state["nodes"][node_id]
                        units = sorted(units_by_node[node_id], key=lambda unit: unit["stepContext"]["jobStepSeq"])
                        cache_units = [unit for unit in units if unit.get("producerKind") == "cache_hit"]
                        model_units = [unit for unit in units if unit.get("producerKind", "model_call") == "model_call"]
                        if (runtime_roles[node_id]["nodePolicyKind"] == "fact_only" or node["status"] != "succeeded"
                                or node["errorCode"] is not None or node["finishReason"] != "stop" or not units
                                or node["callIds"] != [unit["callId"] for unit in model_units]
                                or node.get("summaryResultRefs") != [unit["resultRef"] for unit in units]
                                or cache_units and not model_units and node.get("modelPending") is not None
                                or model_units and (node["modelPending"] is None
                                    or node["modelPending"]["end"] is not True
                                    or node["modelPending"]["consume"] is not True
                                    or node["modelPending"]["streamClosed"] is not True
                                    or node["modelPending"]["callId"] != model_units[-1]["callId"])):
                            raise ModelLifecycleError("workbench_required_result_not_complete")
                        terminals = [unit for unit in units if unit["logicalOutput"] is not None]
                        if len(terminals) != 1 or node.get("summaryResultRef") != terminals[0]["resultRef"]:
                            raise ModelLifecycleError("workbench_required_logical_summary_not_complete")
                        terminal = terminals[0]
                        if terminal["logicalInputCoverage"] != list(range(len(definitions[node_id]["inputRefs"]))):
                            raise ModelLifecycleError("workbench_job_logical_input_closure_mismatch")
                        if terminal.get("producerKind") == "cache_hit":
                            if (node.get("cacheHitReceiptId") != terminal["cacheHitReceiptId"]
                                    or node.get("cacheHitReceiptDigest") != terminal["cacheHitReceiptDigest"]):
                                raise ModelLifecycleError("workbench_job_cache_hit_graph_binding_mismatch")
                            evidence["nodes"][node_id] = {"status": "succeeded", "version": node["version"],
                                "finishReason": "stop", "callIds": node["callIds"], "summaryResultRef": terminal["resultRef"],
                                "bindingId": terminal["bindingId"], "producerKind": "cache_hit",
                                "cacheHitReceiptId": terminal["cacheHitReceiptId"],
                                "cacheHitReceiptDigest": terminal["cacheHitReceiptDigest"],
                                "completionVerificationId": terminal["completionVerificationId"],
                                "requiredUnits": [unit["summaryNodeId"] for unit in units], "units": units}
                        else:
                            if (node["text"] != ordinary_by_call[terminal["callId"]]["text"]
                                    or node["modelPending"]["callId"] != terminal["callId"]):
                                raise ModelLifecycleError("workbench_job_logical_input_closure_mismatch")
                            evidence["nodes"][node_id] = {"status": "succeeded", "version": node["version"], "finishReason": "stop",
                                "callIds": node["callIds"], "summaryResultRef": terminal["resultRef"],
                                "bindingId": terminal["bindingId"], "runtimeCallId": terminal["runtimeCallId"],
                                "inputFingerprint": terminal["inputFingerprint"], "modelResultHash": terminal["modelResultHash"],
                                "providerAck": terminal["providerAck"], "transportClosure": terminal["transportClosure"],
                                "requiredUnits": [unit["summaryNodeId"] for unit in units], "units": units}
                    final_node = required_nodes[-1]
                    final_unit = next(unit for unit in evidence["nodes"][final_node]["units"] if unit["logicalOutput"] is not None)
                    if final_unit.get("producerKind") == "cache_hit":
                        output = state.get("output")
                        if (not isinstance(output, dict) or output.get("kind") != "WorkbenchCacheHit"
                                or output.get("resultRef") != final_unit["resultRef"]
                                or output.get("receiptDigest") != final_unit["receiptDigest"]
                                or output.get("cacheHitReceiptId") != final_unit["cacheHitReceiptId"]
                                or jcs_sha256(output.get("payload")) != final_unit["semanticPayloadSha256"]):
                            raise ModelLifecycleError("workbench_cache_hit_final_not_provided")
                        evidence["cacheHitFinal"] = {"nodeId": final_node, "resultRef": final_unit["resultRef"],
                            "receiptDigest": final_unit["receiptDigest"],
                            "cacheHitReceiptId": final_unit["cacheHitReceiptId"],
                            "cacheHitReceiptDigest": final_unit["cacheHitReceiptDigest"],
                            "completionVerificationId": final_unit["completionVerificationId"],
                            "semanticPayloadSha256": final_unit["semanticPayloadSha256"]}
                    else:
                        ordinary = ordinary_by_call[final_unit["callId"]]
                        if state.get("output") != ordinary or ordinary["kind"] != "ModelResponse" or not ordinary["text"]:
                            raise ModelLifecycleError("workbench_ordinary_final_not_provided")
                        evidence["ordinaryFinal"] = {"nodeId": final_node, "callId": final_unit["callId"],
                            "runtimeCallId": final_unit["runtimeCallId"], "inputFingerprint": final_unit["inputFingerprint"],
                            "modelResultHash": jcs_sha256(ordinary), "response": ordinary}
                    stable = self._summary_sources(closure)
                    evidence["usage"] = await self._workbench_run_usage_locked(owner)
                    evidence.update(state="complete", sourceClosureCount=len(stable), sourceClosureHash=jcs_sha256(stable))
                except (ModelLifecycleError, WorkbenchRegistryError, WorkbenchTransportError) as error:
                    failure = ModelLifecycleError(error.reason)
                    evidence.update(state=failure_state, reason=error.reason)
                raw = jcs_bytes(evidence).decode()
                if len(raw.encode()) > 262144:
                    raise ModelLifecycleError("workbench_job_evidence_too_large")
                if existing_job is not None and existing_job[0] == owner.runtime.current_attempt_id:
                    previous_evidence = json.loads(existing_job[3])
                    if previous_evidence.get("state") == "complete":
                        if failure is not None or evidence.get("state") != "complete":
                            raise ModelLifecycleError("workbench_job_complete_immutable")
                        if existing_job[1:3] != (plan["planHash"], graph[5]):
                            raise ModelLifecycleError("workbench_job_complete_identity_conflict")
                        candidate_evidence = json.loads(raw)
                        if (type(previous_evidence.get("observedAt")) is not int
                                or previous_evidence["observedAt"] < 1):
                            raise ModelLifecycleError("workbench_job_complete_evidence_invalid")
                        # observedAt belongs to the first durable completion;
                        # replay never refreshes it. Every other field, including
                        # the entire budget snapshot, must match without omission.
                        candidate_evidence["observedAt"] = previous_evidence["observedAt"]
                        if jcs_bytes(previous_evidence) != jcs_bytes(candidate_evidence):
                            raise ModelLifecycleError("workbench_job_complete_conflict")
                        await self.saver.conn.commit()
                        return
                await self.saver.conn.execute("INSERT INTO agent_workbench_job VALUES(?,?,?,?,?) "
                    "ON CONFLICT(thread_id) DO UPDATE SET attempt_id=excluded.attempt_id,plan_hash=excluded.plan_hash,"
                    "graph_version=excluded.graph_version,evidence_json=excluded.evidence_json",
                    (owner.runtime.thread_id, owner.runtime.current_attempt_id, plan["planHash"], graph[5], raw))
                await self.saver.conn.commit()
            finally:
                await self.saver.conn.rollback()
        if failure is not None:
            raise failure

    async def register(self, thread_id: str, run_id: str, actor_user_id: int,
                       session_id: str, operation_type: str, *,
                       workbench_snapshot: WorkbenchRunSnapshot | None = None) -> bool:
        """Claim a run id. False when it is already taken."""
        if workbench_snapshot is not None:
            request = workbench_snapshot.request
            if (thread_id != thread_id_for(actor_user_id, run_id)
                    or (request.actor.userId, request.session.sessionId, request.runId)
                    != (actor_user_id, session_id, run_id) or request.session.operationType != operation_type):
                raise WorkbenchRegistryError("registered_run_identity_mismatch", 403)
            scope_json = request.scope.model_dump(mode="json")
            scope_hash = jcs_sha256(scope_json)
            async with self.saver.lock:
                await self.saver.conn.execute("BEGIN IMMEDIATE")
                try:
                    watermark, active = await self._lifecycle(thread_id)
                    if active is not None:
                        return False
                    now_ms = int(time.time() * 1000)
                    cursor = await self.saver.conn.execute(
                        "SELECT 1 FROM agent_runs WHERE thread_id=? UNION ALL "
                        "SELECT 1 FROM agent_run_results WHERE thread_id=? LIMIT 1", (thread_id, thread_id))
                    if await cursor.fetchone() is not None:
                        return False
                    cursor = await self.saver.conn.execute(
                        "SELECT r.registration_id,r.scope_binding_hash,r.scope_json,r.registered_at_ms,"
                        "r.expires_at_ms,s.store_id,s.ledger_owner_id FROM agent_workbench_registered_route r "
                        "JOIN agent_workbench_store s ON s.id=1 "
                        "WHERE r.actor_user_id=? AND r.session_id=? AND r.run_id=? AND r.invoke_trace_id=?",
                        (actor_user_id, session_id, run_id, request.traceId))
                    registered = await cursor.fetchone()
                    if registered is None:
                        raise WorkbenchRegistryError("registered_run_store_route_missing", 503)
                    if registered[4] <= now_ms:
                        raise WorkbenchRegistryError("registered_route_expired", 409)
                    if registered[1] != scope_hash or json.loads(registered[2]) != scope_json:
                        raise WorkbenchRegistryError("registered_scope_mismatch", 403)
                    cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_accepted_run")
                    if (await cursor.fetchone())[0] >= 10000:
                        raise WorkbenchRegistryError("registered_run_store_capacity", 503)
                    await self.saver.conn.execute(
                        "INSERT INTO agent_runs(thread_id,run_id,actor_user_id,session_id,operation_type,"
                        "created_at,updated_at,protocol,snapshot_json,attempt_id) VALUES(?,?,?,?,?,?,?,?,?,?)",
                        (thread_id, run_id, actor_user_id, session_id, operation_type, now_ms // 1000,
                         now_ms // 1000, workbench_snapshot.protocol, workbench_snapshot.model_dump_json(),
                         workbench_snapshot.producerAttemptId))
                    await self.saver.conn.execute(
                        "INSERT INTO agent_workbench_accepted_run VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        (thread_id, registered[0], registered[5], registered[6], actor_user_id, session_id, run_id,
                         request.traceId, scope_hash, registered[2], workbench_snapshot.producerAttemptId,
                         workbench_snapshot.producerAttemptId, registered[3], registered[4], now_ms, "accepted"))
                    await self.saver.conn.execute(
                        "INSERT INTO agent_workbench_run_attempt VALUES(?,?,1,?)",
                        (thread_id, workbench_snapshot.producerAttemptId, now_ms))
                    cursor = await self.saver.conn.execute(
                        "DELETE FROM agent_workbench_registered_route WHERE registration_id=? AND expires_at_ms>?",
                        (registered[0], now_ms))
                    if cursor.rowcount != 1:
                        raise WorkbenchRegistryError("registered_route_conflict", 409)
                    epoch = 1 if watermark is None else watermark["epoch"] + 1
                    if epoch > _MAX_EPOCH:
                        raise SecurityViolation("JOURNAL_UNAVAILABLE")
                    await self._put_metadata(thread_id, _WATERMARK_KEY, {"version": 1, "epoch": epoch})
                    await self._put_metadata(thread_id, _ACTIVE_KEY, {
                        "version": 1, "epoch": epoch, "state": "active", "lease": None, "cleanupOwner": None})
                    await self.saver.conn.commit()
                    return True
                finally:
                    await self.saver.conn.rollback()
        return await self._register(thread_id, run_id, actor_user_id, session_id, operation_type)

    async def start_workbench_attempt(self, thread_id: str, session_id: str, attempt_id: str) -> None:
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                cursor = await self.saver.conn.execute(
                    "SELECT r.attempt_id,a.current_attempt_id FROM agent_runs r "
                    "JOIN agent_workbench_accepted_run a ON a.thread_id=r.thread_id "
                    "WHERE r.thread_id=? AND r.session_id=? AND r.protocol=? AND a.state=?",
                    (thread_id, session_id, "workbench-v2", "accepted"))
                current = await cursor.fetchone()
                if current is None or current[0] != current[1]:
                    raise WorkbenchRegistryError("registered_run_store_route_missing", 503)
                if attempt_id == current[0]:
                    return
                cursor = await self.saver.conn.execute(
                    "SELECT 1 FROM agent_workbench_run_attempt WHERE thread_id=? AND attempt_id=?",
                    (thread_id, attempt_id))
                if await cursor.fetchone() is not None:
                    raise WorkbenchRegistryError("workbench_attempt_retired", 409)
                cursor = await self.saver.conn.execute(
                    "SELECT COALESCE(MAX(attempt_seq),0)+1 FROM agent_workbench_run_attempt WHERE thread_id=?",
                    (thread_id,))
                sequence = (await cursor.fetchone())[0]
                if sequence > 512:
                    raise WorkbenchRegistryError("workbench_attempt_capacity", 503)
                now = int(time.time() * 1000)
                await self.saver.conn.execute("INSERT INTO agent_workbench_run_attempt VALUES(?,?,?,?)",
                                              (thread_id, attempt_id, sequence, now))
                cursor = await self.saver.conn.execute(
                    "UPDATE agent_runs SET attempt_id=?,updated_at=? WHERE thread_id=? AND attempt_id=?",
                    (attempt_id, now // 1000, thread_id, current[0]))
                if cursor.rowcount != 1:
                    raise WorkbenchRegistryError("workbench_attempt_conflict", 409)
                cursor = await self.saver.conn.execute(
                    "UPDATE agent_workbench_accepted_run SET current_attempt_id=? "
                    "WHERE thread_id=? AND current_attempt_id=? AND state=?",
                    (attempt_id, thread_id, current[0], "accepted"))
                if cursor.rowcount != 1:
                    raise WorkbenchRegistryError("workbench_attempt_conflict", 409)
                await self.saver.conn.execute(
                    "UPDATE agent_workbench_step SET state=? WHERE thread_id=? AND entry_attempt_id<>? AND state IN (?,?)",
                    ("retired", thread_id, attempt_id, "entered", "approved_input"))
                await self.saver.conn.commit()
            finally:
                await self.saver.conn.rollback()

    async def _require_completed_job_step_replay(self, thread_id: str, attempt_id: str, node_id: str,
                                                 summary_node_id: str, unit_route_hash: str,
                                                 step_context: dict[str, object], state: str) -> None:
        cursor = await self.saver.conn.execute(
            "SELECT evidence_json FROM agent_workbench_job WHERE thread_id=? AND attempt_id=? AND graph_version IS NOT NULL",
            (thread_id, attempt_id))
        row = await cursor.fetchone()
        if row is None:
            return
        evidence = json.loads(row[0])
        if evidence.get("state") != "complete":
            return
        required_nodes = evidence.get("requiredNodes")
        if (not isinstance(required_nodes, list) or any(not isinstance(value, str) for value in required_nodes)
                or len(required_nodes) != len(set(required_nodes))):
            raise WorkbenchRegistryError("workbench_job_evidence_invalid", 409)
        if node_id not in required_nodes:
            return
        if state != "approved_input":
            raise WorkbenchRegistryError("workbench_job_required_step_closed", 409)
        nodes = evidence.get("nodes")
        node = nodes.get(node_id) if isinstance(nodes, dict) else None
        units = node.get("units") if isinstance(node, dict) else None
        if not isinstance(units, list):
            raise WorkbenchRegistryError("workbench_job_evidence_invalid", 409)
        matches = [unit for unit in units if isinstance(unit, dict)
                   and unit.get("summaryNodeId") == summary_node_id
                   and unit.get("unitRouteHash") == unit_route_hash
                   and unit.get("stepContext") == step_context]
        if len(matches) != 1:
            raise WorkbenchRegistryError("workbench_job_required_step_closed", 409)

    async def enter_workbench_step(self, transport: WorkbenchTransport, caller_context: WorkbenchMcpContext,
                                   owner: WorkbenchInputOwner) -> WorkbenchOwnedInputStep:
        authority = await transport.authenticate_step(caller_context, owner)
        caller = json.loads(authority.caller_request_raw)
        route = json.loads(authority.unit_route_raw)
        thread_id = thread_id_for(caller["actorUserId"], caller["runId"])
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                now = int(time.time() * 1000)
                if authority.expires_at_ms <= now:
                    raise WorkbenchRegistryError("workbench_step_authority_expired", 409)
                cursor = await self.saver.conn.execute(
                    "SELECT a.registration_id,a.store_id,a.ledger_owner_id,a.scope_binding_hash,a.scope_json,"
                    "a.producer_attempt_id,a.current_attempt_id,r.attempt_id,a.invoke_trace_id "
                    "FROM agent_workbench_accepted_run a JOIN agent_runs r ON r.thread_id=a.thread_id "
                    "JOIN agent_workbench_store s ON s.id=1 AND s.store_id=a.store_id AND s.ledger_owner_id=a.ledger_owner_id "
                    "WHERE a.thread_id=? AND a.actor_user_id=? AND a.session_id=? AND a.run_id=? AND a.state=? AND r.protocol=?",
                    (thread_id, caller["actorUserId"], caller["sessionId"], caller["runId"], "accepted", "workbench-v2"))
                registered = await cursor.fetchone()
                if registered is None:
                    raise WorkbenchRegistryError("registered_run_store_route_missing", 503)
                if registered[6] != caller["attemptId"] or registered[7] != caller["attemptId"]:
                    raise WorkbenchRegistryError("workbench_attempt_retired", 409)
                parent_scope = json.loads(authority.parent_scope_json)
                if parent_scope != json.loads(registered[4]) or jcs_sha256(parent_scope) != registered[3]:
                    raise WorkbenchRegistryError("workbench_registered_scope_changed", 403)
                if caller["attemptId"] == registered[5] and caller["traceId"] != registered[8]:
                    raise WorkbenchRegistryError("workbench_trace_mismatch", 403)
                cursor = await self.saver.conn.execute(
                    "SELECT * FROM agent_workbench_step WHERE thread_id=? AND node_id=? AND summary_node_id=? AND entry_attempt_id=?",
                    (thread_id, caller["nodeId"], route["summaryNodeId"], caller["attemptId"]))
                previous = await cursor.fetchone()
                if previous is not None:
                    entered = WorkbenchOwnedInputStep(*previous)
                    record = json.loads(entered.record_json)
                    if entered.caller_request_nonce is None:
                        raise WorkbenchRegistryError("workbench_step_caller_nonce_not_provided", 409)
                    if entered.expires_at_ms <= now or entered.state not in {"entered", "approved_input"}:
                        raise WorkbenchRegistryError("workbench_step_expired_or_retired", 409)
                    if (authority.expires_at_ms < entered.expires_at_ms
                            or entered.unit_route_raw != authority.unit_route_raw or entered.caller_request != caller
                            or record["callerBindingHash"] != authority.caller_binding_hash
                            or record["authorizationPartitionHash"] != authority.authorization_partition_hash
                            or record["roleBinding"] != json.loads(authority.role_binding_json)
                            or record["lease"].get("ownerTokenHash") != authority.owner_token_hash
                            or (record["lease"]["leaseId"], record["lease"]["holderId"], record["lease"]["leaseVersion"])
                            != (authority.lease_id, authority.holder_id, authority.lease_version)):
                        raise WorkbenchRegistryError("workbench_step_entry_conflict", 409)
                    await self._require_completed_job_step_replay(entered.thread_id, entered.entry_attempt_id,
                        entered.node_id, entered.summary_node_id, entered.unit_route_hash, entered.step_context, entered.state)
                    return entered
                cursor = await self.saver.conn.execute(
                    "SELECT evidence_json FROM agent_workbench_job WHERE thread_id=? AND attempt_id=? AND graph_version IS NOT NULL",
                    (thread_id, caller["attemptId"]))
                completed_job = await cursor.fetchone()
                if completed_job is not None:
                    completed_evidence = json.loads(completed_job[0])
                    if completed_evidence.get("state") == "complete":
                        required_nodes = completed_evidence.get("requiredNodes")
                        if not isinstance(required_nodes, list) or any(not isinstance(node_id, str) for node_id in required_nodes):
                            raise WorkbenchRegistryError("workbench_job_evidence_invalid", 409)
                        if caller["nodeId"] in required_nodes:
                            raise WorkbenchRegistryError("workbench_job_required_step_closed", 409)
                cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_step")
                if (await cursor.fetchone())[0] >= 10000:
                    raise WorkbenchRegistryError("workbench_step_capacity", 503)
                cursor = await self.saver.conn.execute(
                    "SELECT COALESCE(MAX(job_step_seq),0)+1 FROM agent_workbench_step WHERE thread_id=?", (thread_id,))
                sequence = (await cursor.fetchone())[0]
                cursor = await self.saver.conn.execute(
                    "SELECT COALESCE(MAX(epoch),0)+1 FROM agent_workbench_step WHERE thread_id=? AND node_id=? AND summary_node_id=?",
                    (thread_id, caller["nodeId"], route["summaryNodeId"]))
                epoch = (await cursor.fetchone())[0]
                if sequence > 512 or epoch > 9007199254740991:
                    raise WorkbenchRegistryError("workbench_step_capacity", 503)
                step_id = uuid.uuid4().hex
                step_context = {"jobStepSeq": sequence, "stepId": step_id, "nodeId": caller["nodeId"],
                                "entryPhase": "summary_unit", "inputVersion": route["unitRouteHash"],
                                "entryAttemptId": registered[7], "epoch": epoch}
                cursor = await self.saver.conn.execute(
                    "SELECT call_id,attempt_id,status FROM agent_call_ledger WHERE thread_id=? ORDER BY call_id", (thread_id,))
                observations = [{"callId": call_id, "attemptId": attempt,
                                 "status": "unknown" if status == "claimed" and attempt != caller["attemptId"] else status}
                                for call_id, attempt, status in await cursor.fetchall()]
                record = {"evidenceVersion": 1, "stepContext": step_context,
                          "registeredRun": {"registrationId": registered[0], "storeId": registered[1],
                                            "ledgerOwnerId": registered[2], "actorUserId": caller["actorUserId"],
                                            "sessionId": caller["sessionId"], "runId": caller["runId"],
                                            "invokeTraceId": registered[8], "scopeBindingHash": registered[3],
                                            "producerAttemptId": registered[5], "currentAttemptId": registered[7]},
                          "callerBindingHash": authority.caller_binding_hash,
                          "authorizationPartitionHash": authority.authorization_partition_hash,
                          "roleBinding": json.loads(authority.role_binding_json),
                          "lease": {"leaseId": authority.lease_id, "holderId": authority.holder_id,
                                    "leaseVersion": authority.lease_version, "ownerTokenHash": authority.owner_token_hash,
                                    "witness": json.loads(authority.lease_witness_json)},
                          "verificationPhase": "dispatch", "originalInputVerificationId": None,
                          "newCallApproval": "not_provided", "callObservations": observations, "enteredAt": now}
                record_json = json.dumps(record, ensure_ascii=False, separators=(",", ":"))
                await self.saver.conn.execute(
                    "INSERT INTO agent_workbench_step VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (thread_id, sequence, step_id, caller["nodeId"], route["summaryNodeId"], caller["attemptId"],
                     epoch, route["unitRouteHash"], authority.expires_at_ms, "entered", record_json, authority.unit_route_raw,
                     authority.caller_request_raw, authority.caller_response_raw, authority.caller_headers_json,
                     authority.caller_request_nonce))
                await self.saver.conn.commit()
                return WorkbenchOwnedInputStep(thread_id, sequence, step_id, caller["nodeId"], route["summaryNodeId"],
                    caller["attemptId"], epoch, route["unitRouteHash"], authority.expires_at_ms, "entered", record_json,
                    authority.unit_route_raw, authority.caller_request_raw, authority.caller_response_raw, authority.caller_headers_json,
                    authority.caller_request_nonce)
            finally:
                await self.saver.conn.rollback()

    async def _read_workbench_step(self, thread_id: str, step_id: str) -> WorkbenchOwnedInputStep:
        cursor = await self.saver.conn.execute(
            "SELECT st.* FROM agent_workbench_step st JOIN agent_workbench_accepted_run a ON a.thread_id=st.thread_id "
            "JOIN agent_runs r ON r.thread_id=a.thread_id JOIN agent_workbench_store s ON s.id=1 "
            "AND s.store_id=a.store_id AND s.ledger_owner_id=a.ledger_owner_id "
            "WHERE st.thread_id=? AND st.step_id=? AND a.state=? AND r.protocol=? "
            "AND r.attempt_id=a.current_attempt_id AND st.entry_attempt_id=r.attempt_id",
            (thread_id, step_id, "accepted", "workbench-v2"))
        row = await cursor.fetchone()
        if row is None:
            raise WorkbenchRegistryError("workbench_step_not_current", 409)
        step = WorkbenchOwnedInputStep(*row)
        if step.caller_request_nonce is None:
            raise WorkbenchRegistryError("workbench_step_caller_nonce_not_provided", 409)
        if step.state not in {"entered", "approved_input"} or step.expires_at_ms <= int(time.time() * 1000):
            raise WorkbenchRegistryError("workbench_step_expired_or_retired", 409)
        return step

    async def route_approved(self, entered: WorkbenchOwnedInputStep) -> WorkbenchOwnedInputStep:
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                current = await self._read_workbench_step(entered.thread_id, entered.step_id)
                if (current.epoch, current.entry_attempt_id, current.unit_route_hash) != (
                        entered.epoch, entered.entry_attempt_id, entered.unit_route_hash):
                    raise WorkbenchRegistryError("workbench_step_entry_conflict", 409)
                await self._require_completed_job_step_replay(current.thread_id, current.entry_attempt_id,
                    current.node_id, current.summary_node_id, current.unit_route_hash, current.step_context, current.state)
                if current.state == "approved_input":
                    return current
                cursor = await self.saver.conn.execute(
                    "UPDATE agent_workbench_step SET state=? WHERE thread_id=? AND step_id=? AND epoch=? AND state=?",
                    ("approved_input", current.thread_id, current.step_id, current.epoch, "entered"))
                if cursor.rowcount != 1:
                    raise WorkbenchRegistryError("workbench_step_entry_conflict", 409)
                await self.saver.conn.commit()
                return dataclasses.replace(current, state="approved_input")
            finally:
                await self.saver.conn.rollback()

    async def accept_workbench_query_nonce(self, *, nonce: str, actor_user_id: int, trace_id: str,
                                          raw_sha256: str, valid_until_ms: int, nonce_expires_at_ms: int) -> None:
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN IMMEDIATE")
            try:
                now = int(time.time() * 1000)
                if now >= valid_until_ms:
                    raise WorkbenchRegistryError("internal_signature_expired", 403)
                await self.saver.conn.execute("DELETE FROM agent_workbench_registry_nonce WHERE expires_at_ms<=?", (now,))
                cursor = await self.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_registry_nonce")
                if (await cursor.fetchone())[0] >= 10000:
                    raise WorkbenchRegistryError("internal_nonce_capacity", 503)
                cursor = await self.saver.conn.execute(
                    "INSERT OR IGNORE INTO agent_workbench_registry_nonce VALUES(?,?,?,?,?)",
                    (nonce, actor_user_id, trace_id, raw_sha256, nonce_expires_at_ms))
                if cursor.rowcount != 1:
                    raise WorkbenchRegistryError("internal_replay", 403)
                await self.saver.conn.commit()
            finally:
                await self.saver.conn.rollback()

    async def workbench_step_evidence(self, *, actor_user_id: int, session_id: str, run_id: str,
                                      attempt_id: str, agent_id: str, node_id: str, trace_id: str, step_id: str,
                                      query: WorkbenchStepQuery | None = None) -> dict[str, object]:
        async with self.saver.lock:
            await self.saver.conn.execute("BEGIN")
            try:
                step = await self._read_workbench_step(thread_id_for(actor_user_id, run_id), step_id)
                caller = step.caller_request
                if tuple(caller[key] for key in ("actorUserId", "sessionId", "runId", "attemptId", "agentId", "nodeId", "traceId")) != (
                        actor_user_id, session_id, run_id, attempt_id, agent_id, node_id, trace_id):
                    raise WorkbenchRegistryError("workbench_step_caller_mismatch", 403)
                evidence = step.evidence()
                if query is None:
                    return evidence
                if step.state != "approved_input":
                    raise WorkbenchRegistryError("workbench_step_not_approved", 409)
                cursor = await self.saver.conn.execute(
                    "SELECT store_id,ledger_owner_id FROM agent_workbench_store WHERE id=1")
                physical = await cursor.fetchone()
                if query.store_identity != {"identityVersion": 1, "issuer": "nexus-agent-backend", "storeId": physical[0]} or query.ledger_owner_id != physical[1]:
                    raise WorkbenchRegistryError("registered_store_identity_mismatch", 403)
                if (caller["scope"] != query.scope.model_dump(mode="json")
                        or caller["manifestId"] != query.manifest_id or caller["projectionId"] != query.projection_id):
                    raise WorkbenchRegistryError("workbench_step_scope_or_manifest_changed", 403)
                if (step.step_context != query.step_context or step.unit_route_hash != query.unit_route_hash
                        or step.summary_node_id != query.summary_node_id):
                    raise WorkbenchRegistryError("workbench_step_entry_conflict", 409)
                if evidence["verificationPhase"] != "dispatch" or evidence["originalInputVerificationId"] is not None:
                    raise WorkbenchRegistryError("workbench_input_lifecycle_not_provided", 409)
                cursor = await self.saver.conn.execute(
                    "SELECT call_id,attempt_id,status,fingerprint FROM agent_call_ledger WHERE thread_id=? ORDER BY call_id LIMIT 513",
                    (step.thread_id,))
                rows = await cursor.fetchall()
                if len(rows) > 512:
                    raise WorkbenchRegistryError("workbench_step_evidence_too_large", 413)
                observations = []
                for call_id, attempt, state, fingerprint in rows:
                    cursor = await self.saver.conn.execute(
                        "SELECT kind FROM agent_call_commits WHERE thread_id=? AND call_id=? AND fingerprint=? ORDER BY kind",
                        (step.thread_id, call_id, fingerprint))
                    observations.append({"callId": call_id, "attemptId": attempt, "ledgerState": state,
                        "state": ("inflight" if attempt == attempt_id else "unknown") if state == "claimed" else state,
                        "durableResultKinds": [row[0] for row in await cursor.fetchall()]})
                cursor = await self.saver.conn.execute("SELECT plan_hash,graph_version,evidence_json FROM agent_workbench_job "
                    "WHERE thread_id=? AND attempt_id=?", (step.thread_id, attempt_id))
                job = await cursor.fetchone()
                cursor = await self.saver.conn.execute("SELECT attempt_id,plan_hash,version,snapshot_hash,state_json "
                    "FROM agent_workbench_graph WHERE thread_id=?", (step.thread_id,))
                graph = await cursor.fetchone()
                job_body = None if job is None else json.loads(job[2])
                if job_body is not None:
                    registered = evidence["registeredRun"]
                    if (graph is None or graph[:3] != (attempt_id, job[0], job[1])
                            or job_body["graphVersion"] != graph[2] or job_body["planHash"] != graph[1]
                            or job_body["snapshotHash"] != graph[3]
                            or job_body.get("graphStateSHA256") != jcs_sha256(json.loads(graph[4]))
                            or job_body["attemptId"] != registered["currentAttemptId"]
                            or job_body["producerAttemptId"] != registered["producerAttemptId"]
                            or job_body["ledgerOwnerId"] != physical[1]
                            or job_body["storeIdentity"] != query.store_identity
                            or any(job_body[key] != caller[key] for key in ("actorUserId", "sessionId", "runId", "manifestId"))):
                        raise WorkbenchRegistryError("workbench_job_mirror_fence_changed", 409)
                if job_body is not None and job_body["state"] == "complete":
                    required_node_ids = set(job_body["requiredNodes"])
                    required_steps = {}
                    for required_node_id in required_node_ids:
                        for unit in job_body["nodes"][required_node_id]["units"]:
                            step_context = unit["stepContext"]
                            step_id = step_context["stepId"]
                            if step_id in required_steps:
                                raise WorkbenchRegistryError("workbench_job_duplicate_required_step", 409)
                            required_steps[step_id] = (required_node_id, unit["summaryNodeId"],
                                unit["unitRouteHash"], step_context)
                    cursor = await self.saver.conn.execute(
                        "SELECT step_id,node_id,summary_node_id,unit_route_hash,record_json,state "
                        "FROM agent_workbench_step WHERE thread_id=? AND entry_attempt_id=? "
                        "AND state IN (?,?)", (step.thread_id, attempt_id, "entered", "approved_input"))
                    live_steps = await cursor.fetchall()
                    for step_id, step_node_id, summary_node_id, route_hash, record_raw, step_state in live_steps:
                        if step_node_id not in required_node_ids:
                            continue
                        expected = required_steps.get(step_id)
                        if (expected is None or expected[0] != step_node_id or expected[1] != summary_node_id
                                or expected[2] != route_hash or expected[3] != json.loads(record_raw).get("stepContext")
                                or step_state != "approved_input"):
                            raise WorkbenchRegistryError("workbench_job_required_step_not_closed", 409)
                # After a real job finish no new completion/dispatch permit is
                # minted. Keep the fixed query bounded instead of duplicating a
                # large ordinary ModelResponse in both job and input evidence.
                completion = "not_provided"
                if job_body is None or job_body["state"] != "complete":
                    completion = await self._closed_workbench_input_evidence(caller,
                        unit_route_hash=step.unit_route_hash, summary_node_id=step.summary_node_id)
                now = int(time.time() * 1000)
                return {**evidence, "callObservations": observations, "observedAt": now,
                    "validUntil": min(step.expires_at_ms, now + 5000), "completionEvidence": completion,
                    "newCallApproval": "not_provided", "jobCompletion": "not_provided" if job_body is None else job_body,
                    "logicalPlanHash": None if graph is None else graph[1],
                    "jobGraphVersion": None if job_body is None else graph[2],
                    "graphStateSHA256": None if graph is None else jcs_sha256(json.loads(graph[4]))}
            finally:
                await self.saver.conn.rollback()

    async def touch(self, thread_id: str, *, lease: McpRunLease | None = None) -> None:
        async with self._transaction():
            await self._legacy_write(thread_id, lease)
            await self.saver.conn.execute(
                "UPDATE agent_runs SET updated_at = ? WHERE thread_id = ?", (int(time.time()), thread_id))

    async def get(self, thread_id: str) -> RunRecord | None:
        async with self.saver.lock:
            cursor = await self.saver.conn.execute(
                "SELECT * FROM agent_runs WHERE thread_id = ?", (thread_id,))
            row = await cursor.fetchone()
        return RunRecord(*row) if row else None

    async def pending(self, actor_user_id: int, session_id: str) -> list[RunRecord]:
        async with self.saver.lock:
            cursor = await self.saver.conn.execute(
                "SELECT * FROM agent_runs WHERE actor_user_id = ? AND session_id = ? ORDER BY updated_at DESC",
                (int(actor_user_id), session_id),
            )
            rows = await cursor.fetchall()
        return [RunRecord(*row) for row in rows]

    async def _begin_cleanup(self, thread_id: str, *, lease: McpRunLease | None = None,
                             expected_epoch: int | None = None, cutoff: int | None = None,
                             owner_session: tuple[int, str] | None = None, drop_result: bool = False):
        """Elect once, persist closing BEFORE touching saver checkpoints.

        A failed/crashed winner stays closing. There is no timeout takeover.
        Epoch 0 is only the internal selection marker for a pre-lease legacy row.
        """
        async with self._transaction():
            watermark, active = await self._lifecycle(thread_id)
            epoch = 0 if watermark is None else watermark["epoch"]
            if expected_epoch is not None and (type(expected_epoch) is not int or epoch != expected_epoch):
                return None  # A stale purge selection cannot touch a newer epoch.
            if lease is not None:
                self._valid_lease(lease)
                if lease.thread_id != thread_id or lease.epoch != epoch:
                    raise SecurityViolation("CALL_CONFLICT")
                if active is not None and active["lease"] != dataclasses.asdict(lease):
                    raise SecurityViolation("CALL_CONFLICT")
            elif active is not None and active["lease"] is not None and expected_epoch is None:
                raise SecurityViolation("CALL_CONFLICT")  # No legacy latest-by-runId cleanup of MCP.
            if active is not None and active["state"] == "closing":
                return None
            run_cursor = await self.saver.conn.execute(
                "SELECT actor_user_id, session_id, updated_at FROM agent_runs WHERE thread_id = ?", (thread_id,))
            run = await run_cursor.fetchone()
            result_cursor = await self.saver.conn.execute(
                "SELECT actor_user_id, session_id, finished_at FROM agent_run_results WHERE thread_id = ?",
                (thread_id,))
            result = await result_cursor.fetchone()
            if run is None and result is None and active is None:
                if watermark is not None or lease is not None or expected_epoch is not None:
                    return None
                # Preserve legacy forget of unindexed receipts/checkpoints too.
            if lease is not None and active is None:
                return None  # Already cleaned up, not permission to claim a new generation.
            if owner_session is not None and any(
                    tuple(row[:2]) != owner_session for row in (run, result) if row is not None):
                return None
            if cutoff is not None:
                # Recheck the selected epoch's FIXED expiry, not a stale updated_at.
                if active is not None and active["lease"] is not None:
                    if int(time.time()) < active["lease"]["expires_at"]:
                        return None
                elif run is not None:
                    if run[2] >= cutoff:
                        return None
                elif result is None or result[2] >= cutoff:
                    return None
            if watermark is None:
                epoch = 1
                await self._put_metadata(thread_id, _WATERMARK_KEY, {"version": 1, "epoch": epoch})
            cleanup_owner = uuid4().hex
            await self._put_metadata(thread_id, _ACTIVE_KEY, {
                "version": 1, "epoch": epoch, "state": "closing",
                "lease": None if active is None else active["lease"], "cleanupOwner": cleanup_owner})
            return (thread_id, epoch, cleanup_owner, drop_result)

    async def _cleanup_ready(self) -> None:
        """Inspect existing setup only, under our transaction; never prepare schema.

        Saver.setup and RunStore._setup must have completed outside cleanup.
        A stale ready flag or a missing table is a refusal, not successful cleanup.
        """
        if getattr(self.saver, "is_setup", False) is not True:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        tables = {"checkpoints", "writes", "agent_runs", "agent_run_results",
                  "agent_call_commits", "agent_call_ledger"}
        cursor = await self.saver.conn.execute(
            "SELECT name FROM sqlite_master WHERE type = 'table' "
            "AND name IN (?, ?, ?, ?, ?, ?)", tuple(sorted(tables)))
        if {row[0] for row in await cursor.fetchall()} != tables:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")

    async def _perform_cleanup(self, ticket) -> bool:
        """One transaction deletes checkpoints AND finalizes the elected epoch.

        The two thread-wide DELETEs are the exact public saver 3.1.3 semantics,
        including all namespaces, without its self-lock/self-commit boundary.
        A failed operation rolls everything back while closing remains durable.
        """
        thread_id, epoch, cleanup_owner, drop_result = ticket
        async with self._transaction():
            watermark, active = await self._lifecycle(thread_id)
            if (watermark is None or watermark["epoch"] != epoch or active is None
                    or active["state"] != "closing" or active["cleanupOwner"] != cleanup_owner):
                return False
            await self._cleanup_ready()
            await self.saver.conn.execute("DELETE FROM checkpoints WHERE thread_id = ?", (thread_id,))
            await self.saver.conn.execute("DELETE FROM writes WHERE thread_id = ?", (thread_id,))
            await self.saver.conn.execute("DELETE FROM agent_runs WHERE thread_id = ?", (thread_id,))
            await self.saver.conn.execute(
                "DELETE FROM agent_call_commits WHERE thread_id = ? "
                "AND NOT (kind = ? AND call_id = ?)", (thread_id, _LIFECYCLE_KIND, _WATERMARK_KEY))
            await self.saver.conn.execute("DELETE FROM agent_call_ledger WHERE thread_id = ?", (thread_id,))
            if drop_result:
                await self.saver.conn.execute("DELETE FROM agent_run_results WHERE thread_id = ?", (thread_id,))
            await self._discard_workbench(thread_id)
            return True

    async def _discard_workbench(self, thread_id: str) -> None:
        cursor = await self.saver.conn.execute("SELECT 1 FROM agent_runs WHERE thread_id=?", (thread_id,))
        if await cursor.fetchone() is not None:
            return
        for table in ("agent_workbench_graph", "agent_workbench_graph_call", "agent_workbench_system_input", "agent_workbench_job"):
            await self.saver.conn.execute("DELETE FROM " + table + " WHERE thread_id=? AND NOT EXISTS "
                "(SELECT 1 FROM agent_run_results WHERE thread_id=?)", (thread_id, thread_id))
        await self.saver.conn.execute(
            "DELETE FROM agent_workbench_accepted_run WHERE thread_id=? AND NOT EXISTS "
            "(SELECT 1 FROM agent_run_results WHERE thread_id=?)", (thread_id, thread_id))
        await self.saver.conn.execute(
            "DELETE FROM agent_workbench_run_attempt WHERE thread_id=? AND NOT EXISTS "
            "(SELECT 1 FROM agent_workbench_accepted_run WHERE thread_id=?)", (thread_id, thread_id))
        await self.saver.conn.execute(
            "DELETE FROM agent_workbench_step WHERE thread_id=? AND NOT EXISTS "
            "(SELECT 1 FROM agent_workbench_accepted_run WHERE thread_id=?)", (thread_id, thread_id))

    async def forget(self, thread_id: str, *, lease: McpRunLease | None = None,
                     expected_epoch: int | None = None) -> bool | None:
        """Legacy default still returns None; explicit pinned cleanup reports its winner."""
        ticket = await self._begin_cleanup(thread_id, lease=lease, expected_epoch=expected_epoch)
        changed = False if ticket is None else await self._perform_cleanup(ticket)
        return changed if lease is not None or expected_epoch is not None else None

    async def save_result(self, thread_id: str, actor_user_id: int, session_id: str,
                          operation_type: str, result: dict, *, lease: McpRunLease | None = None) -> None:
        async with self._transaction():
            await self._legacy_write(thread_id, lease)
            if lease is not None and (type(actor_user_id) is not int or actor_user_id != lease.actor_user_id
                                      or session_id != lease.session_id):
                raise SecurityViolation("CALL_CONFLICT")
            await self.saver.conn.execute(
                "INSERT OR REPLACE INTO agent_run_results VALUES (?, ?, ?, ?, ?, ?)",
                (thread_id, int(actor_user_id), session_id, operation_type,
                 json.dumps(result, ensure_ascii=False), int(time.time())),
            )

    async def result(self, thread_id: str, session_id: str) -> dict | None:
        """The stored outcome of a finished run, or None. The thread id already binds the user."""
        async with self.saver.lock:
            cursor = await self.saver.conn.execute(
                "SELECT operation_type, result_json FROM agent_run_results WHERE thread_id = ? AND session_id = ?",
                (thread_id, session_id),
            )
            row = await cursor.fetchone()
        return {"operationType": row[0], "result": json.loads(row[1])} if row else None

    async def finished(self, actor_user_id: int, session_id: str) -> list[str]:
        """Run ids of the session's finished runs whose outcome is still kept."""
        prefix = thread_id_for(actor_user_id, "")
        async with self.saver.lock:
            cursor = await self.saver.conn.execute(
                "SELECT thread_id FROM agent_run_results WHERE actor_user_id = ? AND session_id = ?"
                " ORDER BY finished_at DESC",
                (int(actor_user_id), session_id),
            )
            rows = await cursor.fetchall()
        return [row[0][len(prefix):] for row in rows if row[0].startswith(prefix)]

    async def _purge_snapshot(self, owner_session: tuple[int, str] | None = None) -> dict:
        """Select identity epochs now; later cleanup may only use these epochs."""
        async with self._transaction():
            where = "" if owner_session is None else " WHERE actor_user_id = ? AND session_id = ?"
            args = () if owner_session is None else owner_session
            cursor = await self.saver.conn.execute("SELECT * FROM agent_runs" + where, args)
            runs = {row[0]: RunRecord(*row) for row in await cursor.fetchall()}
            cursor = await self.saver.conn.execute(
                "SELECT thread_id, finished_at FROM agent_run_results" + where, args)
            results = dict(await cursor.fetchall())
            selected = {}
            for thread_id in runs.keys() | results.keys():
                watermark, active = await self._lifecycle(thread_id)
                selected[thread_id] = {
                    "epoch": 0 if watermark is None else watermark["epoch"], "run": runs.get(thread_id),
                    "finished_at": results.get(thread_id), "active": active}
            return selected

    async def _delete_selected_result(self, thread_id: str, expected_epoch: int, *,
                                      owner_session: tuple[int, str] | None = None,
                                      cutoff: int | None = None) -> None:
        async with self._transaction():
            watermark, active = await self._lifecycle(thread_id)
            if ((0 if watermark is None else watermark["epoch"]) != expected_epoch
                    or (active is not None and active["state"] == "closing")):
                return
            sql = "DELETE FROM agent_run_results WHERE thread_id = ?"
            args = [thread_id]
            if owner_session is not None:
                sql += " AND actor_user_id = ? AND session_id = ?"
                args.extend(owner_session)
            if cutoff is not None:
                sql += " AND finished_at < ?"
                args.append(cutoff)
            await self.saver.conn.execute(sql, args)
            await self._discard_workbench(thread_id)

    async def purge_session(self, actor_user_id: int, session_id: str, *, keep: set[str]) -> int:
        """Preserve kept unfinished runs; close other selected epochs, never latest."""
        owner_session = (int(actor_user_id), session_id)
        selected = await self._purge_snapshot(owner_session)
        count = 0
        for thread_id, value in selected.items():
            if thread_id in keep and value["run"] is not None:
                await self._delete_selected_result(thread_id, value["epoch"], owner_session=owner_session)
                continue
            ticket = await self._begin_cleanup(thread_id, expected_epoch=value["epoch"],
                                               owner_session=owner_session, drop_result=True)
            if ticket is not None and await self._perform_cleanup(ticket) and value["run"] is not None:
                count += 1
        return count

    async def purge_expired(self, ttl_sec: int) -> int:
        cutoff = int(time.time()) - ttl_sec
        selected = await self._purge_snapshot()
        count = 0
        for thread_id, value in selected.items():
            active, run, finished_at = value["active"], value["run"], value["finished_at"]
            if active is not None and active["lease"] is not None:
                expired = int(time.time()) >= active["lease"]["expires_at"]
            else:
                expired = (run is not None and run.updated_at < cutoff
                           or run is None and finished_at is not None and finished_at < cutoff)
            if expired:
                ticket = await self._begin_cleanup(thread_id, expected_epoch=value["epoch"],
                                                   cutoff=cutoff, drop_result=True)
                if ticket is not None and await self._perform_cleanup(ticket) and run is not None:
                    count += 1
            elif (active is None or active["lease"] is None) and finished_at is not None and finished_at < cutoff:
                await self._delete_selected_result(thread_id, value["epoch"], cutoff=cutoff)
        return count


# How long leaving a run waits for a checkpoint write that is still in flight.
_SETTLE_TIMEOUT_SEC = 5.0


async def _close_settled(saver: AsyncSqliteSaver) -> None:
    """Close a run's connection without leaving a transaction, and so a lock, behind.

    When a run is cancelled the graph can still be saving that step's pending
    writes. Closing under such a write, or after one was cancelled between its
    statement and its commit, leaves the transaction open; and close() does not end
    it while a cursor of the connection is still referenced: the handle lingers
    with the file's write lock. The next run on this file (a resume, typically)
    then waits out its busy timeout and fails with "database is locked".

    So: wait for the write in flight (the saver holds its lock from statement to
    commit), drop whatever was abandoned, and only then close, still under the lock.
    """
    conn = saver.conn

    async def settle() -> None:
        async with saver.lock:
            await conn.rollback()
            await conn.close()

    try:
        await asyncio.wait_for(settle(), _SETTLE_TIMEOUT_SEC)
    except Exception:
        # A writer that never lets go, or a connection that is already unusable.
        # The lock is not ours to wait on forever; still end the transaction if we can.
        log.warning("closing a run store without waiting for its last write")
        with contextlib.suppress(Exception):
            await conn.rollback()


@contextlib.asynccontextmanager
async def open_run_store() -> AsyncIterator[RunStore]:
    """One connection per run: the saver is bound to the event loop that created it."""
    global _last_purge
    settings = get_settings()
    path = Path(settings.checkpoint_path)
    path.parent.mkdir(parents=True, exist_ok=True)
    async with AsyncSqliteSaver.from_conn_string(str(path)) as saver:
        try:
            # Per-run connections share this file; without WAL + busy timeout a
            # cancel/resume overlapping another run's write hits "database is locked".
            await saver.conn.execute("PRAGMA journal_mode=WAL")
            await saver.conn.execute("PRAGMA busy_timeout=5000")
            store = RunStore(saver)
            await store._setup()
            if time.monotonic() - _last_purge > _PURGE_INTERVAL_SEC:
                _last_purge = time.monotonic()
                try:
                    purged = await store.purge_expired(settings.checkpoint_ttl_sec)
                    if purged:
                        log.info("purged %d expired run checkpoint(s)", purged)
                except Exception:
                    log.exception("purging expired run checkpoints failed")
            yield store
        finally:
            await _close_settled(saver)
