"""Authored regression source for CheckpointCallJournal; NOT executed this batch.

Only synthetic in-memory fixtures live here. The production adapter uses the
existing durable RunStore. No real App/RunStore/SQLite/settings/network/model is
constructed by this file. The pure source loader bypasses app/__init__.py and
writes no bytecode; future execution still requires the leader's separate gate.
"""
from __future__ import annotations

import asyncio
import copy
import hashlib
import importlib.machinery
import importlib.util
import json
import sys
import types
import unittest
from contextlib import asynccontextmanager
from dataclasses import dataclass, replace
from pathlib import Path

_ROOT = Path(__file__).resolve().parents[1] / "app"
_PACKAGE = "_mcp_checkpoint_journal_source_tests"
_SYNTHETIC_SECRET = "unit_provider_secret_not_a_real_credential_741852"


def _namespace(name: str, path: Path) -> None:
    module = types.ModuleType(name)
    module.__path__ = [str(path)]
    module.__package__ = name
    module.__spec__ = importlib.machinery.ModuleSpec(name, loader=None, is_package=True)
    sys.modules[name] = module


def _pure_source(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    # No SourceFileLoader.get_code(): do not create __pycache__ during future tests.
    exec(compile(path.read_text(encoding="utf-8"), str(path), "exec"), module.__dict__)
    return module


_namespace(_PACKAGE, _ROOT)
_namespace(_PACKAGE + ".mcp_security", _ROOT / "mcp_security")
_TYPES = _pure_source(_PACKAGE + ".mcp_security.types", _ROOT / "mcp_security/types.py")
_REDACTION = _pure_source(_PACKAGE + ".mcp_security.redaction", _ROOT / "mcp_security/redaction.py")
_ADAPTER = _pure_source(_PACKAGE + ".mcp_checkpoint_journal", _ROOT / "mcp_checkpoint_journal.py")
CallIdentity, CommittedCall = _TYPES.CallIdentity, _TYPES.CommittedCall
ExecutionContext, Principal, ToolKey = _TYPES.ExecutionContext, _TYPES.Principal, _TYPES.ToolKey
SecurityViolation, SecretRedactor = _TYPES.SecurityViolation, _REDACTION.SecretRedactor
CheckpointCallJournal = _ADAPTER.CheckpointCallJournal


def _context(attempt: str = "attempt_001", *, run: str = "run_journal_001"):
    return ExecutionContext(Principal(7), "assistant", run, attempt, "scope_revision_001")


def _identity(context, call_id: str = "call_journal_001"):
    return CallIdentity(context, call_id, ToolKey("service_001", "tool_001"), 1,
                        "schema_digest_001", hashlib.sha256(b'{"q":"safe"}').hexdigest())


def _event(identity, status: str = "started", *, code=None, dispatch=None,
           classification: str = "external_read", **extras):
    return {"runId": identity.context.run_id, "attemptId": identity.context.attempt_id,
            "agentId": identity.context.agent_id, "callId": identity.call_id,
            "serviceId": identity.key.service_id, "toolId": identity.key.tool_id,
            "classification": classification, "status": status,
            "code": code or {"started": "PENDING", "succeeded": "OK",
                             "cancelled": "CANCELLED", "denied": "FORBIDDEN",
                             "failed": "TIMEOUT"}[status],
            "dispatchCount": (1 if status == "succeeded" else 0) if dispatch is None else dispatch,
            "latencyMs": 12, **extras}


def _envelope(identity, content: str = "safe result", *, classification="external_read"):
    return {"source": f"mcp:{identity.key.service_id}/{identity.key.tool_id}",
            "dataClass": "mcp_external" if classification == "external_read" else "mcp_internal",
            "untrusted": True, "content": content, "truncated": False}


def _store_json(records: dict) -> str:
    """Keep every tuple-key component AND its full value; never hide fields."""
    return json.dumps([{"key": list(key), "value": value}
                       for key, value in records.items()],
                      ensure_ascii=False, sort_keys=True)


@dataclass(frozen=True, repr=False)
class _TestMcpLease:
    thread_id: str
    run_id: str
    actor_user_id: int
    session_id: str
    epoch: int
    attempt_id: str
    scope_key: str
    expires_at: int
    agent_id: str


class MemoryRunStore:
    """Test-only atomic protocol fake; real SQLite coverage is in the new file."""

    def __init__(self):
        self.runs, self.leases, self.ledger, self.receipts = {}, {}, {}, {}
        self.calls, self.fault, self.cancel = [], None, None
        self.before_finish = self.after_finish = self.after_state = self.before_commit = None
        self.lock = asyncio.Lock()

    def owned_run(self, context, session_id="as_unit_001"):
        thread = f"u{context.principal.user_id}:{context.run_id}"
        self.runs[thread] = types.SimpleNamespace(
            thread_id=thread, run_id=context.run_id, actor_user_id=context.principal.user_id,
            session_id=session_id, operation_type="ASSISTANT_CHAT", created_at=1, updated_at=1)
        self.leases.setdefault(thread, _TestMcpLease(
            thread, context.run_id, context.principal.user_id, session_id, 1,
            context.attempt_id, context.scope_key, 4_000_000_000, context.agent_id))
        return thread

    def pin(self, context, session_id):
        # Synthetic producer supplies a candidate. NEVER implicit latest/resume.
        thread = f"u{context.principal.user_id}:{context.run_id}"
        base = self.leases.get(thread)
        if base is None:
            base = _TestMcpLease(thread, context.run_id, context.principal.user_id, session_id,
                                 1, context.attempt_id, context.scope_key, 4_000_000_000, context.agent_id)
        return replace(base, thread_id=thread, run_id=context.run_id,
                       actor_user_id=context.principal.user_id, session_id=session_id,
                       attempt_id=context.attempt_id, scope_key=context.scope_key, agent_id=context.agent_id)

    def resume_pin(self, old_context, new_context):
        thread = f"u{old_context.principal.user_id}:{old_context.run_id}"
        old = self.leases[thread]
        assert old == self.pin(old_context, old.session_id)
        assert replace(new_context, attempt_id=old_context.attempt_id) == old_context
        self.leases[thread] = replace(old, attempt_id=new_context.attempt_id)

    def _enter(self, method):
        self.calls.append(method)
        if self.cancel == method:
            raise asyncio.CancelledError()
        if self.fault == method:
            raise RuntimeError(_SYNTHETIC_SECRET)

    def _check(self, lease):
        self._enter("lease_check")
        row = self.runs.get(lease.thread_id)
        if (self.leases.get(lease.thread_id) != lease or row is None
                or type(row.actor_user_id) is not int or row.actor_user_id != lease.actor_user_id
                or row.session_id != lease.session_id or row.run_id != lease.run_id
                or row.thread_id != lease.thread_id):
            raise SecurityViolation("CALL_CONFLICT")

    @staticmethod
    def _binding(lease):
        return {"actorUserId": lease.actor_user_id, "sessionId": lease.session_id,
                "runId": lease.run_id, "agentId": lease.agent_id, "attemptId": lease.attempt_id,
                "scopeKey": lease.scope_key, "leaseEpoch": lease.epoch, "leaseExpiry": lease.expires_at}

    def _key(self, lease, call_id):
        binding = {k: v for k, v in self._binding(lease).items() if k != "attemptId"}
        return _ADAPTER._hash({"version": 1, "binding": binding, "callId": call_id})

    @asynccontextmanager
    async def _atomic(self):
        async with self.lock:
            ledger, receipts = copy.deepcopy(self.ledger), copy.deepcopy(self.receipts)
            try:
                yield
            except BaseException:
                self.ledger.clear()
                self.ledger.update(ledger)
                self.receipts.clear()
                self.receipts.update(receipts)
                raise

    def _view(self, lease, call_id, fingerprint):
        row = self.ledger.get((lease.thread_id, call_id))
        if row is None:
            return {"status": "absent"}
        holder, status = row["attempt_id"], row["status"]
        if row["fingerprint"] != fingerprint:
            return {"status": "conflict", "attemptId": holder}
        if status == "claimed":
            return {"status": "inflight" if holder == lease.attempt_id else "unknown", "attemptId": holder}
        view = {"status": status, "attemptId": holder}
        if status == "committed":
            if not isinstance(row["result"], dict) or not row["result"]:
                raise SecurityViolation("JOURNAL_UNAVAILABLE")
            view["result"] = copy.deepcopy(row["result"])
        return view

    def _claim(self, lease, call_id, fingerprint, attempt, *, missing="CALL_CONFLICT"):
        self._enter("receipt_read")
        key = self._key(lease, call_id)
        row = self.receipts.get((lease.thread_id, _ADAPTER._CLAIM_KIND, key))
        if row is None:
            raise SecurityViolation(missing)
        value = row["result"]
        if (row["fingerprint"] != key or not isinstance(value, dict)
                or set(value) != {"version", "identity", "fingerprint", "event"}):
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        binding = self._binding(replace(lease, attempt_id=attempt))
        if (any(value["identity"].get(k) != v for k, v in binding.items())
                or value["identity"].get("callId") != call_id
                or value["fingerprint"] != fingerprint
                or CheckpointCallJournal._fingerprint(value["identity"]) != fingerprint):
            raise SecurityViolation("CALL_CONFLICT")
        return copy.deepcopy(value)

    async def _write(self, lease, kind, key, value):
        self._enter("receipt_write")
        if self.before_commit:
            await self.before_commit()
        self.receipts.setdefault((lease.thread_id, kind, key),
                                 {"fingerprint": key, "result": copy.deepcopy(value)})
        self._enter("receipt_read")
        if self.receipts[(lease.thread_id, kind, key)] != {"fingerprint": key, "result": value}:
            raise SecurityViolation("JOURNAL_UNAVAILABLE")
        if kind == _ADAPTER._AUDIT_KIND:
            assert _ADAPTER._hash(value) == key  # Full audit, not only identity.

    async def mcp_lookup(self, lease, call_id, fingerprint):
        self._enter("mcp_lookup")
        async with self._atomic():
            self._check(lease)
            view = self._view(lease, call_id, fingerprint)
            if self.after_state:
                await self.after_state()  # Synthetic corruption INSIDE fake transaction.
            self._check(lease)
            if view["status"] in {"inflight", "unknown", "committed", "failed", "rejected"}:
                claim = self._claim(lease, call_id, fingerprint, view["attemptId"],
                                    missing="JOURNAL_UNAVAILABLE")
                if view["status"] == "committed" and view["result"].get("identity") != claim["identity"]:
                    raise SecurityViolation("CALL_CONFLICT")
            elif view["status"] == "absent" and (lease.thread_id, _ADAPTER._CLAIM_KIND,
                                                self._key(lease, call_id)) in self.receipts:
                raise SecurityViolation("JOURNAL_UNAVAILABLE")
            return view

    async def mcp_claim(self, lease, call_id, fingerprint, receipt):
        self._enter("mcp_claim")
        async with self._atomic():
            self._check(lease)
            view = self._view(lease, call_id, fingerprint)
            if view["status"] != "absent":
                if view["status"] != "conflict":
                    self._claim(lease, call_id, fingerprint, view["attemptId"],
                                missing="JOURNAL_UNAVAILABLE")
                return view
            key = self._key(lease, call_id)
            if (lease.thread_id, _ADAPTER._CLAIM_KIND, key) in self.receipts:
                raise SecurityViolation("JOURNAL_UNAVAILABLE")
            self.ledger[(lease.thread_id, call_id)] = {
                "fingerprint": fingerprint, "attempt_id": lease.attempt_id,
                "status": "claimed", "result": None}
            await self._write(lease, _ADAPTER._CLAIM_KIND, key, receipt)
            self._claim(lease, call_id, fingerprint, lease.attempt_id)
            return {"status": "claimed", "attemptId": lease.attempt_id}

    async def mcp_finish(self, lease, call_id, fingerprint, result):
        self._enter("mcp_finish")
        if self.before_finish:
            await self.before_finish()  # Before transaction, allowing the race.
        async with self._atomic():
            self._check(lease)
            row = self.ledger.get((lease.thread_id, call_id))
            if (row is None or row["fingerprint"] != fingerprint or row["attempt_id"] != lease.attempt_id
                    or row["status"] != "claimed"):
                return False
            claim = self._claim(lease, call_id, fingerprint, lease.attempt_id)
            if (claim["identity"] != result["identity"]
                    or claim["event"]["classification"] != result["classification"]):
                raise SecurityViolation("CALL_CONFLICT")
            row.update(status="committed", result=copy.deepcopy(result))
            audit = {"version": 1, "binding": self._binding(lease), "event": result["event"],
                     "localReceiptCommitted": True}
            await self._write(lease, _ADAPTER._AUDIT_KIND, _ADAPTER._hash(audit), audit)
        if self.after_finish:
            await self.after_finish()  # Post-commit uncertainty, never a cache miss.
        return True

    async def mcp_reject(self, lease, call_id, event, *, invalidate):
        self._enter("mcp_reject")
        async with self._atomic():
            self._check(lease)
            invalidated = False
            if invalidate:
                row = self.ledger.get((lease.thread_id, call_id))
                if row is None or row["attempt_id"] != lease.attempt_id:
                    raise SecurityViolation("CALL_CONFLICT")
                claim = self._claim(lease, call_id, row["fingerprint"], lease.attempt_id)
                if (event["serviceId"] != claim["identity"]["serviceId"]
                        or event["toolId"] != claim["identity"]["toolId"]
                        or event["classification"] != claim["event"]["classification"]):
                    raise SecurityViolation("CALL_CONFLICT")
                if row["status"] in {"claimed", "committed"}:
                    self._enter("reject_mutation")
                    row.update(status="rejected", result=None)
                    invalidated = True
                elif row["status"] not in {"rejected", "failed"}:
                    raise SecurityViolation("CALL_CONFLICT")
            audit = {"version": 1, "binding": self._binding(lease), "event": event,
                     "requestedInvalidation": invalidate, "localReceiptInvalidated": invalidated}
            await self._write(lease, _ADAPTER._AUDIT_KIND, _ADAPTER._hash(audit), audit)
            return invalidated


class CheckpointJournalTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.context = _context()
        self.identity = _identity(self.context)
        self.store = MemoryRunStore()
        self.thread = self.store.owned_run(self.context)
        self.redactor = SecretRedactor((_SYNTHETIC_SECRET,))
        self.journal = self.make_journal()

    def make_journal(self, context=None, session_id="as_unit_001"):
        return CheckpointCallJournal(self.store, context=context or self.context,
                                     session_id=session_id, redactor=self.redactor,
                                     lease=self.store.pin(context or self.context, session_id))

    async def violation(self, operation, code=None):
        with self.assertRaises(SecurityViolation) as raised:
            await operation
        if code is not None:
            self.assertEqual(raised.exception.code, code)
        self.assertNotIn(_SYNTHETIC_SECRET, str(raised.exception))
        return raised.exception

    async def commit_read(self, identity=None, *, content="safe result", classification="external_read"):
        identity = identity or self.identity
        self.assertTrue(await self.journal.begin(identity, _event(identity, classification=classification)))
        call = CommittedCall(identity, _envelope(identity, content, classification=classification), 9)
        await self.journal.finish(call, _event(identity, "succeeded", classification=classification))
        return call

    async def test_only_absent_is_a_miss(self):
        self.assertIsNone(await self.journal.lookup(self.identity))
        self.assertNotIn("mcp_claim", self.store.calls)

    async def test_claim_commit_and_recreated_adapter_lookup(self):
        call = await self.commit_read()
        recreated = self.make_journal()
        cached = await recreated.lookup(self.identity)
        self.assertEqual(cached.identity, self.identity)
        self.assertEqual(dict(cached.result), dict(call.result))
        self.assertEqual(cached.latency_ms, 9)
        self.assertTrue(cached.replayable)
        self.assertFalse(await recreated.begin(self.identity, _event(self.identity)))

    async def test_prior_attempt_cache_retains_real_producer(self):
        await self.commit_read()
        next_context = replace(self.context, attempt_id="attempt_002")
        self.store.resume_pin(self.context, next_context)
        identity = replace(self.identity, context=next_context)
        cached = await self.make_journal(next_context).lookup(identity)
        self.assertEqual(cached.identity.context.attempt_id, "attempt_001")
        self.assertNotEqual(cached.identity.context, next_context)
        self.assertFalse(await self.make_journal(next_context).begin(identity, _event(identity)))

    async def test_pending_and_unknown_never_replay_or_reclaim(self):
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))
        await self.violation(self.journal.lookup(self.identity), "CALL_CONFLICT")
        self.assertFalse(await self.journal.begin(self.identity, _event(self.identity)))
        new_context = replace(self.context, attempt_id="attempt_002")
        new_identity = replace(self.identity, context=new_context)
        self.store.resume_pin(self.context, new_context)
        new_journal = self.make_journal(new_context)
        await self.violation(new_journal.lookup(new_identity), "CALL_CONFLICT")
        self.assertFalse(await new_journal.begin(new_identity, _event(new_identity)))
        self.assertEqual(self.store.ledger[(self.thread, self.identity.call_id)]["status"], "claimed")

    async def test_concurrent_begin_has_one_cas_winner(self):
        results = await asyncio.gather(*(self.journal.begin(self.identity, _event(self.identity))
                                         for _ in range(2)))
        self.assertEqual(sorted(results), [False, True])
        self.assertEqual(len(self.store.ledger), 1)

    async def test_different_digest_config_schema_and_tool_conflict(self):
        await self.commit_read()
        variants = [replace(self.identity, argument_digest=hashlib.sha256(b"different").hexdigest()),
                    replace(self.identity, service_version=2),
                    replace(self.identity, schema_version="schema_digest_002"),
                    replace(self.identity, key=ToolKey("service_002", "tool_001")),
                    replace(self.identity, key=ToolKey("service_001", "tool_002"))]
        original = copy.deepcopy(self.store.ledger)
        for identity in variants:
            with self.subTest(identity=identity.key, version=identity.service_version):
                await self.violation(self.journal.lookup(identity), "CALL_CONFLICT")
                self.assertFalse(await self.journal.begin(identity, _event(identity)))
                await self.violation(self.journal.finish(CommittedCall(identity, _envelope(identity), 1),
                                                         _event(identity, "succeeded")), "CALL_CONFLICT")
        self.assertEqual(self.store.ledger, original)

    async def test_foreign_caller_context_fails_before_store(self):
        variants = [replace(self.context, principal=Principal(8)),
                    replace(self.context, run_id="run_other"), replace(self.context, agent_id="agent_other"),
                    replace(self.context, scope_key="scope_other"),
                    replace(self.context, attempt_id="attempt_other")]
        for context in variants:
            identity = replace(self.identity, context=context)
            before = list(self.store.calls)
            await self.violation(self.journal.lookup(identity), "CALL_CONFLICT")
            await self.violation(self.journal.finish(CommittedCall(identity, _envelope(identity), 1),
                                                     _event(identity, "succeeded")), "CALL_CONFLICT")
            await self.violation(self.journal.reject(context, identity.call_id,
                                                     _event(identity, "cancelled"), invalidate=True), "CALL_CONFLICT")
            self.assertEqual(self.store.calls, before)

    async def test_rebound_agent_or_scope_cannot_reuse_same_ledger(self):
        await self.commit_read()
        for context in (replace(self.context, agent_id="other_agent"),
                        replace(self.context, scope_key="scope_revision_002")):
            identity = replace(self.identity, context=context)
            await self.violation(self.make_journal(context).lookup(identity), "CALL_CONFLICT")

    async def test_run_index_owner_session_run_and_thread_are_checked(self):
        for field, value in (("actor_user_id", 8), ("actor_user_id", True), ("session_id", "as_other"),
                             ("run_id", "run_other"), ("thread_id", "u8:run_other")):
            self.store.owned_run(self.context)
            setattr(self.store.runs[self.thread], field, value)
            await self.violation(self.journal.lookup(self.identity), "CALL_CONFLICT")
        self.store.runs.clear()
        await self.violation(self.journal.lookup(self.identity), "CALL_CONFLICT")

    async def test_run_thread_namespace_does_not_import_another_result(self):
        await self.commit_read()
        other = _context(run="run_journal_002")
        other_thread = self.store.owned_run(other)
        other_identity = _identity(other)
        journal = self.make_journal(other)
        self.assertIsNone(await journal.lookup(other_identity))
        # Simulate a corrupt store transplant, not an authorized new execution.
        self.store.ledger[(other_thread, other_identity.call_id)] = copy.deepcopy(
            self.store.ledger[(self.thread, self.identity.call_id)])
        await self.violation(journal.lookup(other_identity), "CALL_CONFLICT")

    async def test_owner_is_rechecked_after_store_await(self):
        await self.commit_read()

        async def change_owner():
            self.store.runs[self.thread].session_id = "as_other"

        self.store.after_state = change_owner
        await self.violation(self.journal.lookup(self.identity), "CALL_CONFLICT")

    async def test_old_attempt_cannot_finish_reject_or_release_new_holder(self):
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))
        row = self.store.ledger[(self.thread, self.identity.call_id)]
        # Synthetic fixture models a holder replaced by some separately authorized service.
        row["attempt_id"] = "attempt_002"
        before = copy.deepcopy(row)
        await self.violation(self.journal.finish(CommittedCall(self.identity, _envelope(self.identity), 1),
                                                 _event(self.identity, "succeeded")), "CALL_CONFLICT")
        await self.violation(self.journal.reject(self.context, self.identity.call_id,
                                                 _event(self.identity, "cancelled"), invalidate=True), "CALL_CONFLICT")
        await self.journal.reject(self.context, self.identity.call_id,
                                  _event(self.identity, "denied", code="CALL_CONFLICT"), invalidate=False)
        self.assertEqual(row, before)
        self.assertNotIn("reject_mutation", self.store.calls)

    async def test_loser_audit_does_not_invalidate_cached_prior_attempt(self):
        await self.commit_read()
        before = copy.deepcopy(self.store.ledger)
        context = replace(self.context, attempt_id="attempt_002")
        identity = replace(self.identity, context=context)
        self.store.resume_pin(self.context, context)
        journal = self.make_journal(context)
        await journal.reject(context, identity.call_id, _event(identity, "denied", code="CALL_CONFLICT"),
                             invalidate=False)
        await self.violation(journal.reject(context, identity.call_id, _event(identity, "cancelled"),
                                             invalidate=True), "CALL_CONFLICT")
        self.assertEqual(self.store.ledger, before)
        self.assertNotIn("reject_mutation", self.store.calls)

    async def test_reject_then_late_finish_cannot_resurrect(self):
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))
        await self.journal.reject(self.context, self.identity.call_id,
                                  _event(self.identity, "cancelled"), invalidate=True)
        await self.violation(self.journal.finish(CommittedCall(self.identity, _envelope(self.identity), 1),
                                                 _event(self.identity, "succeeded")), "CALL_CONFLICT")
        await self.violation(self.journal.lookup(self.identity), "CALL_CONFLICT")
        self.assertFalse(await self.journal.begin(self.identity, _event(self.identity)))
        self.assertEqual(self.store.ledger[(self.thread, self.identity.call_id)]["status"], "rejected")

    async def test_finish_then_reject_tombstones_local_result_not_remote_effect(self):
        await self.commit_read()
        event = _event(self.identity, "failed", code="SCOPE_DENIED", dispatch=1)
        await self.journal.reject(self.context, self.identity.call_id, event, invalidate=True)
        row = self.store.ledger[(self.thread, self.identity.call_id)]
        self.assertEqual(row["status"], "rejected")
        self.assertIsNone(row["result"])
        audit = [r["result"] for k, r in self.store.receipts.items() if k[1] == _ADAPTER._AUDIT_KIND][-1]
        self.assertTrue(audit["localReceiptInvalidated"])
        self.assertEqual(audit["event"]["dispatchCount"], 1)  # The remote operation did occur.
        await self.violation(self.journal.lookup(self.identity), "CALL_CONFLICT")

    async def test_cancel_wins_against_delayed_finish(self):
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))
        entered, release = asyncio.Event(), asyncio.Event()

        async def delay():
            entered.set()
            await release.wait()

        self.store.before_finish = delay
        finishing = asyncio.create_task(self.journal.finish(
            CommittedCall(self.identity, _envelope(self.identity), 1), _event(self.identity, "succeeded")))
        await entered.wait()
        try:
            await self.journal.reject(self.context, self.identity.call_id,
                                      _event(self.identity, "cancelled"), invalidate=True)
        finally:
            release.set()
        await self.violation(finishing, "CALL_CONFLICT")
        self.assertEqual(self.store.ledger[(self.thread, self.identity.call_id)]["status"], "rejected")

    async def test_repeated_rejection_is_monotone_and_audit_idempotent(self):
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))
        event = _event(self.identity, "cancelled")
        for _ in range(3):
            await self.journal.reject(self.context, self.identity.call_id, event, invalidate=True)
        self.assertEqual(self.store.ledger[(self.thread, self.identity.call_id)]["status"], "rejected")
        # First mutation and later already-terminal observation are distinct facts, not fake rollbacks.
        audits = [r["result"] for k, r in self.store.receipts.items() if k[1] == _ADAPTER._AUDIT_KIND]
        self.assertEqual(len(audits), 2)
        self.assertEqual({a["localReceiptInvalidated"] for a in audits}, {True, False})

    async def test_failed_and_rejected_records_cannot_replay(self):
        for status in ("failed", "rejected"):
            self.store.ledger.clear()
            self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))
            self.store.ledger[(self.thread, self.identity.call_id)].update(status=status, result=None)
            await self.violation(self.journal.lookup(self.identity), "CALL_CONFLICT")
            self.assertFalse(await self.journal.begin(self.identity, _event(self.identity)))

    async def test_committed_null_empty_or_corrupt_payload_never_becomes_absent(self):
        fingerprint = self.journal._fingerprint(self.journal._identity(self.identity))
        for result in (None, {}, {"legacy": "text"}):
            self.store.ledger[(self.thread, self.identity.call_id)] = {
                "fingerprint": fingerprint, "attempt_id": self.context.attempt_id,
                "status": "committed", "result": result}
            await self.violation(self.journal.lookup(self.identity), "JOURNAL_UNAVAILABLE")
            await self.violation(self.journal.begin(self.identity, _event(self.identity)),
                                 "JOURNAL_UNAVAILABLE")
            self.assertEqual(self.store.ledger[(self.thread, self.identity.call_id)]["status"], "committed")

    async def test_empty_content_and_json_null_are_real_committed_hits(self):
        for number, content in enumerate(("", "null", "{}")):
            identity = replace(self.identity, call_id=f"call_empty_{number}")
            await self.commit_read(identity, content=content)
            cached = await self.journal.lookup(identity)
            self.assertIsNotNone(cached)
            self.assertEqual(cached.result["content"], content)
            self.assertFalse(await self.journal.begin(identity, _event(identity)))

    async def test_empty_call_result_is_not_a_replay_permission(self):
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))
        await self.violation(self.journal.finish(CommittedCall(self.identity, {}, 1),
                                                 _event(self.identity, "succeeded")), "CALL_CONFLICT")
        await self.violation(self.journal.lookup(self.identity), "CALL_CONFLICT")
        self.assertFalse(await self.journal.begin(self.identity, _event(self.identity)))

    async def test_malformed_cached_identity_event_and_envelope_fail_closed(self):
        await self.commit_read()
        row = self.store.ledger[(self.thread, self.identity.call_id)]
        original = copy.deepcopy(row["result"])
        changes = [("replayable", False), ("version", True), ("latencyMs", None),
                   ("result", {}), ("result", None)]
        for key, value in changes:
            row["result"] = {**copy.deepcopy(original), key: value}
            await self.violation(self.journal.lookup(self.identity))
        row["result"] = copy.deepcopy(original)
        row["result"]["identity"]["serviceVersion"] = True
        await self.violation(self.journal.lookup(self.identity), "CALL_CONFLICT")
        row["result"] = copy.deepcopy(original)
        row["result"]["identity"]["attemptId"] = "not_the_recorded_producer"
        await self.violation(self.journal.lookup(self.identity), "CALL_CONFLICT")
        row["result"] = copy.deepcopy(original)
        row["result"]["event"]["dispatchCount"] = 0
        await self.violation(self.journal.lookup(self.identity), "JOURNAL_UNAVAILABLE")

    async def test_missing_or_corrupt_claim_identity_cannot_finish_or_invalidate(self):
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))
        self.store.receipts.clear()
        await self.violation(self.journal.finish(CommittedCall(self.identity, _envelope(self.identity), 1),
                                                 _event(self.identity, "succeeded")), "CALL_CONFLICT")
        await self.violation(self.journal.reject(self.context, self.identity.call_id,
                                                 _event(self.identity, "cancelled"), invalidate=True), "CALL_CONFLICT")
        self.assertEqual(self.store.ledger[(self.thread, self.identity.call_id)]["status"], "claimed")

    async def test_store_failures_are_controlled_and_do_not_leak_exception_context(self):
        for method in ("mcp_lookup", "lease_check"):
            self.store.fault = method
            error = await self.violation(self.journal.lookup(self.identity), "JOURNAL_UNAVAILABLE")
            self.assertIsNone(error.__context__)
            self.assertIsNone(error.__cause__)
        self.store.fault = None
        for method in ("mcp_claim", "receipt_write", "receipt_read"):
            self.store.ledger.clear()
            self.store.receipts.clear()
            self.store.fault = method
            error = await self.violation(self.journal.begin(self.identity, _event(self.identity)),
                                         "JOURNAL_UNAVAILABLE")
            self.assertIsNone(error.__context__)
        self.store.fault = None

    async def test_claim_receipt_store_failure_leaves_unknown_not_new_execution(self):
        self.store.fault = "receipt_write"
        await self.violation(self.journal.begin(self.identity, _event(self.identity)), "JOURNAL_UNAVAILABLE")
        self.store.fault = None
        # Atomic failure was before begin returned any permission to dispatch.
        self.assertEqual(self.store.ledger, {})
        self.assertEqual(self.store.receipts, {})
        self.assertIsNone(await self.journal.lookup(self.identity))
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))

    async def test_finish_and_reject_store_failure_preserve_no_replay_boundary(self):
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))
        self.store.fault = "mcp_finish"
        await self.violation(self.journal.finish(CommittedCall(self.identity, _envelope(self.identity), 1),
                                                 _event(self.identity, "succeeded")), "JOURNAL_UNAVAILABLE")
        self.store.fault = "mcp_reject"
        await self.violation(self.journal.reject(self.context, self.identity.call_id,
                                                 _event(self.identity, "cancelled"), invalidate=True), "JOURNAL_UNAVAILABLE")
        self.store.fault = None
        await self.violation(self.journal.lookup(self.identity), "CALL_CONFLICT")

    async def test_post_commit_store_error_can_be_tombstoned_not_retried(self):
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))

        async def fail_after_write():
            raise RuntimeError(_SYNTHETIC_SECRET)

        self.store.after_finish = fail_after_write
        await self.violation(self.journal.finish(CommittedCall(self.identity, _envelope(self.identity), 1),
                                                 _event(self.identity, "succeeded")), "JOURNAL_UNAVAILABLE")
        self.store.after_finish = None
        await self.journal.reject(self.context, self.identity.call_id,
                                  _event(self.identity, "failed", dispatch=1), invalidate=True)
        self.assertEqual(self.store.ledger[(self.thread, self.identity.call_id)]["status"], "rejected")

    async def test_audit_store_failure_never_changes_somebody_elses_result(self):
        await self.commit_read()
        before = copy.deepcopy(self.store.ledger)
        for method in ("receipt_write", "receipt_read"):
            self.store.fault = method
            await self.violation(self.journal.reject(self.context, self.identity.call_id,
                                                     _event(self.identity, "denied"), invalidate=False),
                                 "JOURNAL_UNAVAILABLE")
            self.assertEqual(self.store.ledger, before)
        self.store.fault = None

    async def test_cancellation_is_not_a_store_miss_and_abandoned_claim_is_blocked(self):
        self.store.cancel = "mcp_lookup"
        with self.assertRaises(asyncio.CancelledError):
            await self.journal.lookup(self.identity)
        self.store.cancel = None

        async def cancel_receipt():
            raise asyncio.CancelledError()

        self.store.before_commit = cancel_receipt
        with self.assertRaises(asyncio.CancelledError):
            await self.journal.begin(self.identity, _event(self.identity))
        self.store.before_commit = None
        # Cancellation rolls ledger + identity back; no dispatch was authorized.
        self.assertEqual(self.store.ledger, {})
        self.assertEqual(self.store.receipts, {})
        self.assertIsNone(await self.journal.lookup(self.identity))
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))

    async def test_only_allowlisted_event_metadata_is_persisted(self):
        extras = {"args": {"token": _SYNTHETIC_SECRET}, "headers": {"Authorization": _SYNTHETIC_SECRET},
                  "result": _SYNTHETIC_SECRET, "url": "https://invalid.test/private"}
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity, **extras)))
        await self.journal.reject(self.context, self.identity.call_id,
                                  _event(self.identity, "denied", **extras), invalidate=False)
        text = _store_json(self.store.receipts)
        self.assertEqual(json.loads(text), [{"key": list(key), "value": value}
                                           for key, value in self.store.receipts.items()])
        self.assertNotIn(_SYNTHETIC_SECRET, text)
        for receipt in self.store.receipts.values():
            self.assertEqual(set(receipt["result"]["event"]), _ADAPTER._EVENT_KEYS)

    async def test_unscrubbed_result_refuses_and_masked_result_is_accepted(self):
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))
        call = CommittedCall(self.identity, _envelope(self.identity, _SYNTHETIC_SECRET), 1)
        await self.violation(self.journal.finish(call, _event(self.identity, "succeeded")), "SECRET_EGRESS")
        clean = CommittedCall(self.identity, _envelope(self.identity, "[REDACTED]"), 1)
        await self.journal.finish(clean, _event(self.identity, "succeeded"))
        self.assertEqual((await self.journal.lookup(self.identity)).result["content"], "[REDACTED]")
        text = _store_json(self.store.ledger)
        self.assertEqual(json.loads(text), [{"key": list(key), "value": value}
                                           for key, value in self.store.ledger.items()])
        self.assertNotIn(_SYNTHETIC_SECRET, text)

    async def test_malformed_status_and_event_values_are_controlled(self):
        for key in ("classification", "status", "code"):
            event = _event(self.identity)
            event[key] = []
            await self.violation(self.journal.begin(self.identity, event), "CALL_CONFLICT")

        async def bad_state(*_args):
            return {"status": []}

        self.store.mcp_lookup = bad_state
        await self.violation(self.journal.lookup(self.identity), "JOURNAL_UNAVAILABLE")

    async def test_unconfigured_quarantine_and_incomplete_store_are_not_defaults(self):
        with self.assertRaises(SecurityViolation) as error:
            CheckpointCallJournal(self.store, context=self.context, session_id="as_unit_001",
                                   redactor=SecretRedactor(), lease=self.store.pin(self.context, "as_unit_001"))
        self.assertEqual(error.exception.code, "AUTHORITY_UNAVAILABLE")
        self.store.mcp_reject = None
        with self.assertRaises(SecurityViolation) as error:
            self.make_journal()
        self.assertEqual(error.exception.code, "AUTHORITY_UNAVAILABLE")

    async def test_internal_read_uses_the_real_internal_envelope_class(self):
        await self.commit_read(classification="internal_read")
        cached = await self.journal.lookup(self.identity)
        self.assertEqual(cached.result["dataClass"], "mcp_internal")
        self.assertEqual(cached.identity, self.identity)

    async def test_envelope_identity_class_and_flags_cannot_be_spoofed(self):
        self.assertTrue(await self.journal.begin(self.identity, _event(self.identity)))
        base = _envelope(self.identity)
        for field, value in (("source", "mcp:other/other"), ("dataClass", "mcp_internal"),
                             ("untrusted", False), ("truncated", 1), ("content", None)):
            call = CommittedCall(self.identity, {**base, field: value}, 1)
            await self.violation(self.journal.finish(call, _event(self.identity, "succeeded")),
                                 "CALL_CONFLICT")
        self.assertEqual(self.store.ledger[(self.thread, self.identity.call_id)]["status"], "claimed")

    async def test_denial_without_claim_is_audit_only_not_a_new_execution(self):
        await self.journal.reject(self.context, self.identity.call_id,
                                  _event(self.identity, "denied", classification="unclassified"),
                                  invalidate=False)
        self.assertEqual(self.store.ledger, {})
        self.assertNotIn("mcp_claim", self.store.calls)
        self.assertNotIn("reject_mutation", self.store.calls)
        audit = next(iter(self.store.receipts.values()))["result"]
        self.assertFalse(audit["requestedInvalidation"])
        self.assertFalse(audit["localReceiptInvalidated"])
        self.assertEqual(audit["event"]["dispatchCount"], 0)

    async def test_pure_loader_does_not_open_real_app_or_checkpoint(self):
        self.assertNotIn(_PACKAGE + ".checkpoint", sys.modules)
        self.assertNotIn(_PACKAGE + ".config", sys.modules)
        self.assertEqual(self.journal.__class__.__module__, _PACKAGE + ".mcp_checkpoint_journal")
        self.assertNotIn(_SYNTHETIC_SECRET, repr(self.journal))


if __name__ == "__main__":
    unittest.main()
