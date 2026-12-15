"""Durable run checkpoints: lets an interrupted turn resume without redoing finished steps.

A thread is one run (one user turn), not a conversation. Conversation memory
stays in Redis / Chroma / Java; nothing here replaces it. Checkpoints are kept
only for unfinished runs; a finished run leaves just its outcome behind. Both
expire, because they hold chat content.

SQLite on the agent data volume: single agent instance only.
"""
from __future__ import annotations

import asyncio
import contextlib
import dataclasses
import hashlib
import json
import logging
import math
import re
import time
from enum import Enum
from pathlib import Path
from typing import AsyncIterator, Literal, Protocol
from uuid import uuid4

from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

from .config import get_settings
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
                    updated_at INTEGER NOT NULL
                )
                """
            )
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
            await self.saver.conn.commit()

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
                "INSERT INTO agent_runs VALUES (?, ?, ?, ?, ?, ?, ?)",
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

    async def register(self, thread_id: str, run_id: str, actor_user_id: int,
                       session_id: str, operation_type: str) -> bool:
        """Claim a run id. False when it is already taken."""
        return await self._register(thread_id, run_id, actor_user_id, session_id, operation_type)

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
            return True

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
