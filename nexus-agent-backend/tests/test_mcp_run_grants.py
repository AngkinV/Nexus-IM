"""GAP01 persistent run-grant regression SOURCE; not run in this writer gate.

Selected checkpoint/types source only: never app.__init__, real settings, an
on-disk database, a real account, a production verifier, a service or network.
SyntheticGrantVerifier belongs ONLY to this isolated test source. It is not a
production authority implementation or a default installed into RunStore.
"""
from __future__ import annotations

import asyncio
import dataclasses
import importlib.machinery
import importlib.util
import json
import sys
import types
import unittest
from contextlib import AsyncExitStack, asynccontextmanager
from pathlib import Path
from unittest.mock import patch
from uuid import uuid4

import aiosqlite
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

_ROOT = Path(__file__).resolve().parents[1] / "app"
_PACKAGE = "_mcp_run_grant_source_tests"


def _namespace(name, path):
    module = types.ModuleType(name)
    module.__path__ = [str(path)]
    module.__package__ = name
    module.__spec__ = importlib.machinery.ModuleSpec(name, loader=None, is_package=True)
    sys.modules[name] = module


def _source(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    exec(compile(path.read_text(encoding="utf-8"), str(path), "exec"), module.__dict__)
    return module


_namespace(_PACKAGE, _ROOT)
_namespace(_PACKAGE + ".mcp_security", _ROOT / "mcp_security")
_TYPES = _source(_PACKAGE + ".mcp_security.types", _ROOT / "mcp_security/types.py")
_config = types.ModuleType(_PACKAGE + ".config")


def _deny_settings():
    raise AssertionError("Production settings must not be opened by this fixture")


_config.get_settings = _deny_settings
sys.modules[_PACKAGE + ".config"] = _config
_CHECKPOINT = _source(_PACKAGE + ".checkpoint", _ROOT / "checkpoint.py")
SecurityViolation = _TYPES.SecurityViolation


class SyntheticGrantVerifier:
    """Explicit fixed fixture authority, NOT a production trust assertion."""

    def __init__(self, lease, context, *, deadline, owner_intent_id):
        self.lease = dataclasses.replace(lease)
        self.context = dataclasses.replace(context)
        self.deadline = deadline
        self.owner_intent_id = owner_intent_id
        self.calls = []

    def proof(self, lease, intent_digest):
        if lease != self.lease:
            raise SecurityViolation("FORBIDDEN")
        return _CHECKPOINT.McpGrantProof(
            _CHECKPOINT.McpGrantPin(**dataclasses.asdict(self.lease)), self.context,
            self.deadline, self.owner_intent_id, intent_digest)

    async def verify_issue(self, *, lease, issue, intent_digest):
        self.calls.append("issue")
        if issue.context != self.context:
            raise SecurityViolation("FORBIDDEN")
        return self.proof(lease, intent_digest)

    async def verify_revoke(self, *, lease, request_id, reason, intent_digest):
        self.calls.append("revoke")
        return self.proof(lease, intent_digest)


class McpRunGrantSqliteTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.stack = AsyncExitStack()
        self.addAsyncCleanup(self.stack.aclose)
        self.clock = self.stack.enter_context(patch.object(_CHECKPOINT.time, "time", return_value=1000.0))
        self.saver = await self.stack.enter_async_context(AsyncSqliteSaver.from_conn_string(":memory:"))
        self.store = _CHECKPOINT.RunStore(self.saver)
        await self.store._setup()
        self.lease = await self.register(self.store)
        self.tool = _CHECKPOINT.McpGrantTool("service_001", "tool_001", 1, 1, "catalog_001", "catalog_001")
        self.context = _CHECKPOINT.McpGrantContext(
            "scope_001", 1, 1, 1, (self.tool,), "provider_001", "model_001", "revision_001")
        self.issue = _CHECKPOINT.McpGrantIssue("issue_001", 30, self.context)
        self.verifier = self.verifier_for(self.lease)

    async def register(self, store, *, attempt="attempt_001", ttl=60):
        return await store.register_mcp(
            _CHECKPOINT.thread_id_for(7, "run_grant_001"), "run_grant_001", 7,
            "session_001", "ASSISTANT_CHAT", attempt_id=attempt, scope_key="scope_001",
            agent_id="assistant", ttl_sec=ttl)

    def verifier_for(self, lease, *, deadline=1015, context=None):
        return SyntheticGrantVerifier(lease, context or self.context, deadline=deadline,
                                      owner_intent_id="owner_intent_001")

    async def issue_grant(self, *, store=None, lease=None, issue=None, expected=0, verifier=None):
        return await (store or self.store).mcp_grant_issue(
            lease or self.lease, issue or self.issue, expected_version=expected,
            producer=verifier or self.verifier)

    async def revoke_grant(self, *, store=None, lease=None, expected=1, request_id="revoke_001",
                           reason=None, verifier=None):
        return await (store or self.store).mcp_grant_revoke(
            lease or self.lease, expected_version=expected, request_id=request_id,
            reason=reason or _CHECKPOINT.McpGrantRevokeReason.OWNER_REVOKED,
            producer=verifier or self.verifier)

    async def reject(self, awaitable, code):
        with self.assertRaises(SecurityViolation) as raised:
            await awaitable
        self.assertEqual(raised.exception.code, code)
        self.assertIsNone(raised.exception.__cause__)
        self.assertIsNone(raised.exception.__context__)

    async def grant_rows(self, saver=None):
        saver = saver or self.saver
        async with saver.lock:
            cursor = await saver.conn.execute(
                "SELECT call_id, fingerprint, result_json FROM agent_call_commits "
                "WHERE thread_id = ? AND kind = ?",
                (self.lease.thread_id, _CHECKPOINT._GRANT_KIND))
            return await cursor.fetchall()

    async def test_missing_producer_refuses_issue_and_revoke_without_rows(self):
        await self.reject(self.store.mcp_grant_issue(self.lease, self.issue, expected_version=0),
                          "AUTHORITY_UNAVAILABLE")
        await self.reject(self.store.mcp_grant_revoke(
            self.lease, expected_version=0, request_id="revoke_001",
            reason=_CHECKPOINT.McpGrantRevokeReason.OWNER_REVOKED), "AUTHORITY_UNAVAILABLE")
        self.assertEqual(await self.grant_rows(), [])

    async def test_absent_is_only_version_zero_and_has_no_grant(self):
        view = await self.store.mcp_grant_read(self.lease, expected_version=0)
        self.assertEqual((view.state, view.version, view.grant), ("absent", 0, None))
        await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "CALL_CONFLICT")

    async def test_first_issue_is_private_version_one_with_fixed_deadline(self):
        grant = await self.issue_grant()
        self.assertEqual((grant.version, grant.state, grant.issued_at, grant.expires_at),
                         (1, "active", 1000.0, 1015.0))
        view = await self.store.mcp_grant_read(self.lease, expected_version=1)
        self.assertEqual((view.state, view.version, view.grant), ("active", 1, grant))
        rows = await self.grant_rows()
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0][0], "grant_e1")
        self.assertEqual(rows[0][1], _CHECKPOINT._private_hash(json.loads(rows[0][2])))

    async def test_same_request_old_expected_zero_replays_without_renewal(self):
        grant = await self.issue_grant()
        self.clock.return_value = 1004.0
        self.assertEqual(await self.issue_grant(), grant)
        self.assertEqual(len(await self.grant_rows()), 1)
        await self.reject(self.issue_grant(expected=1), "CALL_CONFLICT")

    async def test_self_declared_trust_or_mapping_is_not_a_producer(self):
        for producer in (True, {"trusted": True}, types.SimpleNamespace(trusted=True)):
            with self.subTest(producer_type=type(producer).__name__):
                await self.reject(self.store.mcp_grant_issue(
                    self.lease, self.issue, expected_version=0, producer=producer),
                    "AUTHORITY_UNAVAILABLE")
        self.assertEqual(await self.grant_rows(), [])

    async def test_pseudo_proof_is_not_authority(self):
        async def fake(**kwargs):
            return {"trusted": True, "pin": dataclasses.asdict(self.lease)}
        producer = types.SimpleNamespace(verify_issue=fake, verify_revoke=fake)
        await self.reject(self.issue_grant(verifier=producer), "AUTHORITY_UNAVAILABLE")
        await self.reject(self.revoke_grant(expected=0, verifier=producer), "AUTHORITY_UNAVAILABLE")
        self.assertEqual(await self.grant_rows(), [])

    async def test_proof_must_match_every_lease_field_and_intent(self):
        changes = [{"run_id": "other_run", "thread_id": "u7:other_run"},
                   {"actor_user_id": 8, "thread_id": "u8:run_grant_001"},
                   {"thread_id": "u8:other_run", "actor_user_id": 8, "run_id": "other_run"},
                   {"session_id": "other_session"}, {"epoch": 2}, {"attempt_id": "other_attempt"},
                   {"scope_key": "other_scope"}, {"expires_at": 1059}, {"agent_id": "other_agent"}]
        for change in changes:
            async def wrong_pin(*, lease, issue, intent_digest):
                pin = dataclasses.replace(_CHECKPOINT.McpGrantPin(**dataclasses.asdict(lease)), **change)
                context = dataclasses.replace(self.context, scope_key=pin.scope_key)
                return _CHECKPOINT.McpGrantProof(pin, context, 1015, "owner_intent_001", intent_digest)
            with self.subTest(fields=tuple(change)):
                await self.reject(self.issue_grant(verifier=types.SimpleNamespace(verify_issue=wrong_pin)),
                                  "AUTHORITY_UNAVAILABLE")
        async def wrong_digest(*, lease, issue, intent_digest):
            return dataclasses.replace(self.verifier.proof(lease, intent_digest), intent_digest="0" * 64)
        await self.reject(self.issue_grant(verifier=types.SimpleNamespace(verify_issue=wrong_digest)),
                          "AUTHORITY_UNAVAILABLE")
        self.assertEqual(await self.grant_rows(), [])

    async def test_proof_current_context_must_equal_all_requested_versions(self):
        alternate = [dataclasses.replace(self.context, scope_version=2),
                     dataclasses.replace(self.context, session_generation=2),
                     dataclasses.replace(self.context, binding_version=2),
                     dataclasses.replace(self.context, provider_id="other_provider"),
                     dataclasses.replace(self.context, model_id="other_model"),
                     dataclasses.replace(self.context, model_revision="other_revision")]
        alternate += [dataclasses.replace(self.context, tools=(dataclasses.replace(self.tool, **{key: value}),))
                      for key, value in (("config_version", 2), ("authorization_version", 2),
                                         ("catalog_version", "catalog_002"),
                                         ("schema_version", "catalog_002"))]
        for context in alternate:
            async def wrong_context(*, lease, issue, intent_digest):
                return dataclasses.replace(self.verifier.proof(lease, intent_digest), context=context)
            await self.reject(self.issue_grant(verifier=types.SimpleNamespace(verify_issue=wrong_context)),
                              "AUTHORITY_UNAVAILABLE")
        self.assertEqual(await self.grant_rows(), [])

    async def test_verifier_failure_is_controlled_not_absence(self):
        async def broken(**kwargs):
            raise RuntimeError("synthetic private verifier detail")
        producer = types.SimpleNamespace(verify_issue=broken, verify_revoke=broken)
        await self.reject(self.issue_grant(verifier=producer), "AUTHORITY_UNAVAILABLE")
        await self.reject(self.revoke_grant(expected=0, verifier=producer), "AUTHORITY_UNAVAILABLE")
        self.assertEqual(await self.grant_rows(), [])

    async def test_verifier_await_owns_no_sqlite_lock_or_transaction(self):
        entered, release = asyncio.Event(), asyncio.Event()
        async def delayed(*, lease, issue, intent_digest):
            entered.set()
            await release.wait()
            return self.verifier.proof(lease, intent_digest)
        task = asyncio.create_task(self.issue_grant(verifier=types.SimpleNamespace(verify_issue=delayed)))
        try:
            await asyncio.wait_for(entered.wait(), 1)
            self.assertFalse(self.saver.lock.locked())
            self.assertFalse(self.saver.conn.in_transaction)
            view = await self.store.mcp_grant_read(self.lease, expected_version=0)
            self.assertEqual(view.state, "absent")
        finally:
            release.set()
            await task

    async def test_cancel_during_verifier_creates_no_grant(self):
        entered, release = asyncio.Event(), asyncio.Event()
        async def delayed(**kwargs):
            entered.set()
            await release.wait()
            raise AssertionError("Cancelled verifier must not resume")
        task = asyncio.create_task(self.issue_grant(verifier=types.SimpleNamespace(verify_issue=delayed)))
        await asyncio.wait_for(entered.wait(), 1)
        task.cancel()
        with self.assertRaises(asyncio.CancelledError):
            await task
        self.assertFalse(self.saver.lock.locked())
        self.assertFalse(self.saver.conn.in_transaction)
        self.assertEqual(await self.grant_rows(), [])

    def test_request_ids_ttl_and_versions_are_bounded_exact_types(self):
        for request_id in ("", "a" * 97, "with space", "../path", "https://invalid", 1, True):
            with self.subTest(request_id_type=type(request_id).__name__):
                with self.assertRaises(SecurityViolation):
                    dataclasses.replace(self.issue, request_id=request_id)
        for ttl in (True, False, 0, -1, 3601, 1.0, "1", None):
            with self.subTest(ttl_type=type(ttl).__name__):
                with self.assertRaises(SecurityViolation):
                    dataclasses.replace(self.issue, ttl_seconds=ttl)
        for key in ("scope_version", "session_generation", "binding_version"):
            for value in (True, 0, -1, 1.0, 1 << 63):
                with self.assertRaises(SecurityViolation):
                    dataclasses.replace(self.context, **{key: value})
        for key in ("config_version", "authorization_version", "catalog_version", "schema_version"):
            with self.assertRaises(SecurityViolation):
                dataclasses.replace(self.tool, **{key: True})

    def test_exact_service_tool_model_ids_and_no_egress_only(self):
        for key in ("service_id", "tool_id"):
            for value in ("", "*", "https://invalid", "a" * 97, True):
                with self.assertRaises(SecurityViolation):
                    dataclasses.replace(self.tool, **{key: value})
        for key in ("provider_id", "model_id", "model_revision"):
            for value in ("", "*", "https://invalid", "a" * 129, True):
                with self.assertRaises(SecurityViolation):
                    dataclasses.replace(self.context, **{key: value})
        with self.assertRaises(SecurityViolation):
            dataclasses.replace(self.context, egress_categories=("anything",))
        with self.assertRaises(SecurityViolation):
            dataclasses.replace(self.context, tools=())
        with self.assertRaises(SecurityViolation):
            dataclasses.replace(self.context, tools=(self.tool, self.tool))
        with self.assertRaises(SecurityViolation):
            dataclasses.replace(self.context, tools=tuple(
                dataclasses.replace(self.tool, tool_id="tool_" + str(i)) for i in range(33)))

    def test_unknown_top_and_nested_fields_cannot_enter_typed_request(self):
        with self.assertRaises(TypeError):
            _CHECKPOINT.McpGrantIssue("issue_001", 30, self.context, allowedTools=["*"])
        with self.assertRaises(TypeError):
            _CHECKPOINT.McpGrantTool(**dataclasses.asdict(self.tool), headers={"x": "synthetic"})
        with self.assertRaises(TypeError):
            _CHECKPOINT.McpGrantContext(**dataclasses.asdict(self.context), modelargs={})
        with self.assertRaises(SecurityViolation):
            dataclasses.replace(self.context, tools=[{**dataclasses.asdict(self.tool), "url": "invalid"}])
        with self.assertRaises(SecurityViolation):
            dataclasses.replace(self.issue, context=dataclasses.asdict(self.context))

    async def test_mutable_inputs_are_owned_and_record_result_deeply_frozen(self):
        tools, egress = [self.tool], []
        context = dataclasses.replace(self.context, tools=tools, egress_categories=egress)
        issue = dataclasses.replace(self.issue, context=context)
        tools.clear()
        egress.append("late_mutation")
        self.assertEqual(issue.context.tools, (self.tool,))
        self.assertEqual(issue.context.egress_categories, ())
        grant = await self.issue_grant(issue=issue)
        view = await self.store.mcp_grant_read(self.lease, expected_version=1)
        for obj, field, value in ((issue, "ttl_seconds", 99), (issue.context, "scope_version", 9),
                                  (issue.context.tools[0], "config_version", 9),
                                  (grant, "version", 9), (grant.issue_proof, "run_deadline", 9999),
                                  (grant.issue_proof.pin, "epoch", 9),
                                  (grant.issue_proof.context, "binding_version", 9),
                                  (view, "state", "revoked")):
            with self.assertRaises(dataclasses.FrozenInstanceError):
                setattr(obj, field, value)
            self.assertFalse(hasattr(obj, "__dict__"))

    async def test_bool_and_out_of_range_expected_versions_reject_on_all_apis(self):
        for value in (True, False, -1, 1.0, "0", None, 1 << 63):
            await self.reject(self.issue_grant(expected=value), "CALL_CONFLICT")
            await self.reject(self.store.mcp_grant_read(self.lease, expected_version=value), "CALL_CONFLICT")
            await self.reject(self.revoke_grant(expected=value), "CALL_CONFLICT")
        self.assertEqual(await self.grant_rows(), [])

    async def test_untyped_request_or_lease_is_not_accepted(self):
        await self.reject(self.store.mcp_grant_issue(
            self.lease, dataclasses.asdict(self.issue), expected_version=0, producer=self.verifier),
            "CALL_CONFLICT")
        await self.reject(self.store.mcp_grant_read(dataclasses.asdict(self.lease), expected_version=0),
                          "CALL_CONFLICT")
        self.assertEqual(await self.grant_rows(), [])

    async def test_changed_id_ttl_or_context_cannot_replace_existing_grant(self):
        grant = await self.issue_grant()
        alternatives = [dataclasses.replace(self.issue, request_id="other_issue"),
                        dataclasses.replace(self.issue, ttl_seconds=31),
                        dataclasses.replace(self.issue, context=dataclasses.replace(self.context, binding_version=2)),
                        dataclasses.replace(self.issue, context=dataclasses.replace(
                            self.context, tools=(dataclasses.replace(self.tool, config_version=2),)))]
        for issue in alternatives:
            await self.reject(self.issue_grant(issue=issue,
                              verifier=self.verifier_for(self.lease, context=issue.context)), "CALL_CONFLICT")
        self.assertEqual((await self.store.mcp_grant_read(self.lease, expected_version=1)).grant, grant)
        self.assertEqual(len(await self.grant_rows()), 1)

    async def test_tool_order_is_canonical_but_duplicate_ids_are_rejected(self):
        second = dataclasses.replace(self.tool, tool_id="tool_002")
        context = dataclasses.replace(self.context, tools=[second, self.tool])
        issue = dataclasses.replace(self.issue, context=context)
        verifier = self.verifier_for(self.lease, context=context)
        grant = await self.issue_grant(issue=issue, verifier=verifier)
        reordered = dataclasses.replace(issue, context=dataclasses.replace(context, tools=[self.tool, second]))
        self.assertEqual(await self.issue_grant(issue=reordered, verifier=verifier), grant)

    async def test_changed_original_deadline_or_owner_intent_cannot_renew(self):
        grant = await self.issue_grant()
        await self.reject(self.issue_grant(verifier=self.verifier_for(self.lease, deadline=1020)),
                          "CALL_CONFLICT")
        other = self.verifier_for(self.lease)
        other.owner_intent_id = "other_owner_intent"
        await self.reject(self.issue_grant(verifier=other), "CALL_CONFLICT")
        self.assertEqual((await self.store.mcp_grant_read(self.lease, expected_version=1)).grant, grant)

    async def test_ttl_cap_is_exact(self):
        grant = await self.issue_grant(issue=dataclasses.replace(self.issue, ttl_seconds=5),
                                       verifier=self.verifier_for(self.lease, deadline=2000))
        self.assertEqual(grant.expires_at, 1005.0)

    async def test_lease_expiry_caps_requested_ttl(self):
        grant = await self.issue_grant(issue=dataclasses.replace(self.issue, ttl_seconds=90),
                                       verifier=self.verifier_for(self.lease, deadline=2000))
        self.assertEqual(grant.expires_at, 1060.0)

    async def test_original_deadline_already_reached_refuses_issue(self):
        await self.reject(self.issue_grant(verifier=self.verifier_for(self.lease, deadline=1000)), "TIMEOUT")
        self.assertEqual(await self.grant_rows(), [])

    def test_deadline_is_server_proof_only_and_timestamps_are_finite(self):
        with self.assertRaises(TypeError):
            _CHECKPOINT.McpGrantIssue("issue_001", 30, self.context, run_deadline=9999)
        pin = _CHECKPOINT.McpGrantPin(**dataclasses.asdict(self.lease))
        for value in (True, 0, -1, float("nan"), float("inf"), 1015.0, 1 << 63):
            with self.assertRaises(SecurityViolation):
                _CHECKPOINT.McpGrantProof(pin, self.context, value, "owner_intent_001", "a" * 64)
        for value in (True, False, 0, -1, float("nan"), float("inf"), "1000", 1 << 63):
            with self.assertRaises(SecurityViolation):
                _CHECKPOINT._grant_time(value)
        for value in ("", "a" * 97, True):
            with self.assertRaises(SecurityViolation):
                _CHECKPOINT.McpGrantProof(pin, self.context, 1015, value, "a" * 64)

    async def test_expired_read_has_no_grant_and_issue_cannot_revive(self):
        grant = await self.issue_grant()
        self.clock.return_value = grant.expires_at
        view = await self.store.mcp_grant_read(self.lease, expected_version=1)
        self.assertEqual((view.state, view.version, view.grant), ("expired", 1, None))
        await self.reject(self.issue_grant(), "TIMEOUT")
        await self.reject(self.issue_grant(issue=dataclasses.replace(self.issue, request_id="late_issue")), "TIMEOUT")
        self.assertEqual(len(await self.grant_rows()), 1)

    async def test_current_lease_expiry_refuses_reads_and_writes(self):
        await self.issue_grant()
        self.clock.return_value = self.lease.expires_at
        await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "TIMEOUT")
        await self.reject(self.issue_grant(), "TIMEOUT")
        await self.reject(self.revoke_grant(), "TIMEOUT")

    async def test_absent_revoke_tombstone_blocks_late_issue_and_replays_only_old_cas(self):
        tombstone = await self.revoke_grant(expected=0)
        self.assertEqual((tombstone.state, tombstone.version, tombstone.issue, tombstone.expires_at),
                         ("revoked", 1, None, None))
        self.clock.return_value = 1001.0
        self.assertEqual(await self.revoke_grant(expected=0), tombstone)
        await self.reject(self.revoke_grant(expected=0, request_id="other_revoke"), "CALL_CONFLICT")
        await self.reject(self.revoke_grant(expected=0, reason=_CHECKPOINT.McpGrantRevokeReason.SCOPE_CHANGED),
                          "CALL_CONFLICT")
        await self.reject(self.revoke_grant(expected=1), "CALL_CONFLICT")
        await self.reject(self.issue_grant(), "CALL_CONFLICT")
        view = await self.store.mcp_grant_read(self.lease, expected_version=1)
        self.assertEqual((view.state, view.version, view.grant), ("revoked", 1, None))
        await self.reject(self.store.mcp_grant_read(self.lease, expected_version=0), "CALL_CONFLICT")

    async def test_revoke_current_version_preserves_issue_audit_and_is_idempotent(self):
        grant = await self.issue_grant()
        revoked = await self.revoke_grant()
        self.assertEqual((revoked.state, revoked.version, revoked.issue, revoked.issue_proof, revoked.expires_at),
                         ("revoked", 2, grant.issue, grant.issue_proof, grant.expires_at))
        self.clock.return_value = 1002.0
        self.assertEqual(await self.revoke_grant(), revoked)
        view = await self.store.mcp_grant_read(self.lease, expected_version=2)
        self.assertEqual((view.state, view.version, view.grant), ("revoked", 2, None))
        await self.reject(self.issue_grant(), "CALL_CONFLICT")
        await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "CALL_CONFLICT")
        self.assertEqual(len(await self.grant_rows()), 1)

    async def test_revoke_replay_cannot_change_reason_request_or_identity(self):
        await self.issue_grant()
        revoked = await self.revoke_grant()
        await self.reject(self.revoke_grant(request_id="other_revoke"), "CALL_CONFLICT")
        await self.reject(self.revoke_grant(reason=_CHECKPOINT.McpGrantRevokeReason.CONFIG_CHANGED), "CALL_CONFLICT")
        await self.reject(self.revoke_grant(expected=0), "CALL_CONFLICT")
        await self.reject(self.revoke_grant(expected=2), "CALL_CONFLICT")
        resumed = await self.store.resume_mcp(self.lease, expected_epoch=1,
                      old_attempt_id=self.lease.attempt_id, new_attempt_id="attempt_002")
        await self.reject(self.revoke_grant(lease=resumed, verifier=self.verifier_for(resumed)), "CALL_CONFLICT")
        view = await self.store.mcp_grant_read(resumed, expected_version=2)
        self.assertEqual((view.state, view.grant), ("revoked", None))
        self.assertEqual(revoked.revoke_proof.pin.attempt_id, "attempt_001")

    async def test_revoke_strict_cas_and_closed_reason_enum(self):
        await self.reject(self.revoke_grant(expected=1), "CALL_CONFLICT")
        await self.issue_grant()
        for expected in (0, 2, (1 << 63) - 1):
            await self.reject(self.revoke_grant(expected=expected), "CALL_CONFLICT")
        for reason in ("owner_revoked", "unknown", True, 1):
            await self.reject(self.store.mcp_grant_revoke(
                self.lease, expected_version=1, request_id="revoke_001", reason=reason,
                producer=self.verifier), "CALL_CONFLICT")
        await self.reject(self.revoke_grant(verifier=self.verifier_for(self.lease, deadline=1020)), "CALL_CONFLICT")
        self.assertEqual((await self.store.mcp_grant_read(self.lease, expected_version=1)).state, "active")

    async def test_config_changed_revoke_does_not_update_active_grant_context(self):
        grant = await self.issue_grant()
        current = dataclasses.replace(self.context, tools=(dataclasses.replace(self.tool, config_version=2),))
        revoked = await self.revoke_grant(reason=_CHECKPOINT.McpGrantRevokeReason.CONFIG_CHANGED,
                                          verifier=self.verifier_for(self.lease, context=current))
        self.assertEqual(revoked.issue.context, grant.issue.context)
        self.assertEqual(revoked.revoke_proof.context, current)
        self.assertIsNone((await self.store.mcp_grant_read(self.lease, expected_version=2)).grant)

    async def test_expired_grant_can_be_revoked_without_renewal_before_lease_expiry(self):
        grant = await self.issue_grant(issue=dataclasses.replace(self.issue, ttl_seconds=5))
        self.clock.return_value = grant.expires_at
        revoked = await self.revoke_grant()
        self.assertEqual((revoked.version, revoked.expires_at), (2, grant.expires_at))
        self.assertEqual((await self.store.mcp_grant_read(self.lease, expected_version=2)).state, "revoked")

    async def test_explicit_resume_reads_same_epoch_without_extending_or_reissuing(self):
        grant = await self.issue_grant()
        resumed = await self.store.resume_mcp(self.lease, expected_epoch=1,
                      old_attempt_id=self.lease.attempt_id, new_attempt_id="attempt_002")
        view = await self.store.mcp_grant_read(resumed, expected_version=1)
        self.assertEqual(view.grant, grant)
        self.assertEqual(view.grant.issue_proof.pin.attempt_id, "attempt_001")
        self.assertEqual(resumed.expires_at, self.lease.expires_at)
        await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "CALL_CONFLICT")
        await self.reject(self.issue_grant(), "CALL_CONFLICT")
        await self.reject(self.issue_grant(lease=resumed, verifier=self.verifier_for(resumed)), "CALL_CONFLICT")
        revoked = await self.revoke_grant(lease=resumed, verifier=self.verifier_for(resumed))
        self.assertEqual((revoked.version, revoked.revoke_proof.pin.attempt_id), (2, "attempt_002"))

    async def test_unregistered_attempt_or_changed_immutable_binding_cannot_read(self):
        await self.issue_grant()
        for field, value in (("attempt_id", "unregistered"), ("session_id", "other_session"),
                             ("scope_key", "other_scope"), ("agent_id", "other_agent"), ("expires_at", 1061)):
            await self.reject(self.store.mcp_grant_read(dataclasses.replace(self.lease, **{field: value}),
                              expected_version=1), "CALL_CONFLICT")

    async def test_lease_is_rechecked_after_verification_await(self):
        entered, release = asyncio.Event(), asyncio.Event()
        async def delayed(*, lease, issue, intent_digest):
            entered.set()
            await release.wait()
            return self.verifier.proof(lease, intent_digest)
        task = asyncio.create_task(self.issue_grant(verifier=types.SimpleNamespace(verify_issue=delayed)))
        try:
            await asyncio.wait_for(entered.wait(), 1)
            resumed = await self.store.resume_mcp(self.lease, expected_epoch=1,
                          old_attempt_id=self.lease.attempt_id, new_attempt_id="attempt_002")
        finally:
            release.set()
        await self.reject(task, "CALL_CONFLICT")
        self.assertEqual((await self.store.mcp_grant_read(resumed, expected_version=0)).state, "absent")

    @asynccontextmanager
    async def shared_stores(self):
        # Driver URI support is required: two ordinary :memory: stores do not share rows.
        uri = "file:mcp_run_grant_" + uuid4().hex + "?mode=memory&cache=shared"
        async with aiosqlite.connect(uri, uri=True) as a, aiosqlite.connect(uri, uri=True) as b:
            first = _CHECKPOINT.RunStore(AsyncSqliteSaver(a))
            second = _CHECKPOINT.RunStore(AsyncSqliteSaver(b))
            await first._setup()
            await second._setup()
            yield first, second

    async def test_two_connections_issue_cas_has_one_winner_and_persistent_visibility(self):
        async with self.shared_stores() as (first, second):
            lease = await self.register(first)
            verifier = self.verifier_for(lease)
            other_issue = dataclasses.replace(self.issue, request_id="issue_002")
            outcomes = await asyncio.gather(
                self.issue_grant(store=first, lease=lease, verifier=verifier),
                self.issue_grant(store=second, lease=lease, issue=other_issue, verifier=verifier),
                return_exceptions=True)
            grants = [v for v in outcomes if type(v) is _CHECKPOINT.McpGrantRecord]
            self.assertEqual(len(grants), 1)
            failures = [v for v in outcomes if isinstance(v, SecurityViolation)]
            self.assertEqual(len(failures), 1)
            self.assertIn(failures[0].code, {"CALL_CONFLICT", "JOURNAL_UNAVAILABLE"})
            # Shared-cache SQLITE_LOCKED is a controlled refusal, never a fake CAS winner.
            for store in (first, second):
                self.assertFalse(store.saver.lock.locked())
                self.assertFalse(store.saver.conn.in_transaction)
                self.assertEqual((await store.mcp_grant_read(lease, expected_version=1)).grant, grants[0])
            self.clock.return_value = 1004.0
            self.assertEqual(await self.issue_grant(store=second, lease=lease, issue=grants[0].issue,
                                                   verifier=verifier), grants[0])
            loser = other_issue if grants[0].issue == self.issue else self.issue
            await self.reject(self.issue_grant(store=second, lease=lease, issue=loser, verifier=verifier),
                              "CALL_CONFLICT")
            self.assertEqual(len(await self.grant_rows(first.saver)), 1)

    async def test_two_connections_revoke_cas_increments_exactly_once(self):
        async with self.shared_stores() as (first, second):
            lease = await self.register(first)
            verifier = self.verifier_for(lease)
            await self.issue_grant(store=first, lease=lease, verifier=verifier)
            outcomes = await asyncio.gather(
                self.revoke_grant(store=first, lease=lease, verifier=verifier),
                self.revoke_grant(store=second, lease=lease, request_id="revoke_002", verifier=verifier),
                return_exceptions=True)
            revoked = [v for v in outcomes if type(v) is _CHECKPOINT.McpGrantRecord]
            failures = [v for v in outcomes if isinstance(v, SecurityViolation)]
            self.assertEqual((len(revoked), len(failures)), (1, 1))
            self.assertEqual(revoked[0].version, 2)
            self.assertIn(failures[0].code, {"CALL_CONFLICT", "JOURNAL_UNAVAILABLE"})
            for store in (first, second):
                view = await store.mcp_grant_read(lease, expected_version=2)
                self.assertEqual((view.state, view.grant), ("revoked", None))
                self.assertFalse(store.saver.conn.in_transaction)
            loser = "revoke_002" if revoked[0].revoke_request_id == "revoke_001" else "revoke_001"
            await self.reject(self.revoke_grant(store=second, lease=lease, request_id=loser, verifier=verifier),
                              "CALL_CONFLICT")
            self.assertEqual(len(await self.grant_rows(first.saver)), 1)

    async def test_two_connections_issue_vs_absent_revoke_cannot_both_win(self):
        async with self.shared_stores() as (first, second):
            lease = await self.register(first)
            verifier = self.verifier_for(lease)
            outcomes = await asyncio.gather(
                self.issue_grant(store=first, lease=lease, verifier=verifier),
                self.revoke_grant(store=second, lease=lease, expected=0, verifier=verifier),
                return_exceptions=True)
            records = [v for v in outcomes if type(v) is _CHECKPOINT.McpGrantRecord]
            failures = [v for v in outcomes if isinstance(v, SecurityViolation)]
            self.assertEqual((len(records), len(failures)), (1, 1))
            self.assertIn(failures[0].code, {"CALL_CONFLICT", "JOURNAL_UNAVAILABLE"})
            view = await second.mcp_grant_read(lease, expected_version=1)
            self.assertEqual(view.state, records[0].state)
            if records[0].state == "revoked":
                self.assertIsNone(view.grant)
                await self.reject(self.issue_grant(store=first, lease=lease, verifier=verifier), "CALL_CONFLICT")
            self.assertEqual(len(await self.grant_rows(first.saver)), 1)

    async def replace_grant_json(self, value, *, fingerprint=None):
        raw = value if type(value) is str else _CHECKPOINT._private_json(value)
        fingerprint = fingerprint if fingerprint is not None else _CHECKPOINT._private_hash(value)
        async with self.saver.lock:
            await self.saver.conn.execute(
                "UPDATE agent_call_commits SET fingerprint = ?, result_json = ? "
                "WHERE thread_id = ? AND kind = ? AND call_id = ?",
                (fingerprint, raw, self.lease.thread_id, _CHECKPOINT._GRANT_KIND, "grant_e1"))
            await self.saver.conn.commit()

    async def test_hash_corruption_is_not_absent_on_read_issue_or_revoke(self):
        grant = await self.issue_grant()
        await self.replace_grant_json(dataclasses.asdict(grant), fingerprint="0" * 64)
        await self.reject(self.store.mcp_grant_read(self.lease, expected_version=0), "JOURNAL_UNAVAILABLE")
        await self.reject(self.issue_grant(), "JOURNAL_UNAVAILABLE")
        await self.reject(self.revoke_grant(), "JOURNAL_UNAVAILABLE")
        self.assertEqual(len(await self.grant_rows()), 1)

    async def test_valid_hash_does_not_make_unknown_nested_shape_authorized(self):
        grant = await self.issue_grant()
        for path in ((), ("issue",), ("issue", "context"), ("issue_proof",),
                     ("issue_proof", "pin"), ("issue_proof", "context", "tools", 0)):
            value = json.loads(_CHECKPOINT._private_json(dataclasses.asdict(grant)))
            target = value
            for key in path:
                target = target[key]
            target["allowedTools"] = ["*"]
            await self.replace_grant_json(value)
            await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "JOURNAL_UNAVAILABLE")
        self.assertEqual(len(await self.grant_rows()), 1)

    async def test_malformed_json_duplicate_keys_and_invalid_values_fail_controlled(self):
        grant = await self.issue_grant()
        await self.replace_grant_json("{broken", fingerprint="0" * 64)
        await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "JOURNAL_UNAVAILABLE")
        value = json.loads(_CHECKPOINT._private_json(dataclasses.asdict(grant)))
        raw = _CHECKPOINT._private_json(value)
        duplicate = '{"version":1,' + raw[1:]
        await self.replace_grant_json(duplicate, fingerprint=_CHECKPOINT._private_hash(value))
        await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "JOURNAL_UNAVAILABLE")
        for key, item in (("version", True), ("version", 0), ("version", 3),
                          ("issued_at", 1001.0), ("expires_at", 1016.0), ("issued_at", True)):
            damaged = {**value, key: item}
            await self.replace_grant_json(damaged)
            await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "JOURNAL_UNAVAILABLE")
        for key, item in (("run_deadline", True), ("owner_intent_id", ""), ("intent_digest", "0" * 64)):
            damaged = json.loads(raw)
            damaged["issue_proof"][key] = item
            await self.replace_grant_json(damaged)
            await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "JOURNAL_UNAVAILABLE")

    async def test_sql_insert_failure_rolls_back_not_mock_success(self):
        async with self.saver.lock:
            await self.saver.conn.execute(
                "CREATE TRIGGER grant_insert_abort BEFORE INSERT ON agent_call_commits "
                "WHEN NEW.kind = '__nexus_mcp_run_grant_v1__' "
                "BEGIN SELECT RAISE(ABORT, 'synthetic insert abort'); END")
            await self.saver.conn.commit()
        await self.reject(self.issue_grant(), "JOURNAL_UNAVAILABLE")
        self.assertFalse(self.saver.conn.in_transaction)
        self.assertFalse(self.saver.lock.locked())
        self.assertEqual(await self.grant_rows(), [])
        self.assertEqual((await self.store.mcp_grant_read(self.lease, expected_version=0)).state, "absent")

    async def test_sql_revoke_update_failure_preserves_original_active_record(self):
        grant = await self.issue_grant()
        async with self.saver.lock:
            await self.saver.conn.execute(
                "CREATE TRIGGER grant_update_abort BEFORE UPDATE ON agent_call_commits "
                "WHEN NEW.kind = '__nexus_mcp_run_grant_v1__' "
                "BEGIN SELECT RAISE(ABORT, 'synthetic update abort'); END")
            await self.saver.conn.commit()
        await self.reject(self.revoke_grant(), "JOURNAL_UNAVAILABLE")
        self.assertFalse(self.saver.conn.in_transaction)
        self.assertEqual((await self.store.mcp_grant_read(self.lease, expected_version=1)).grant, grant)

    async def test_cancel_after_real_insert_rolls_back_grant(self):
        original = self.store._put_mcp_grant_record
        async def cancel_after_insert(*args):
            await original(*args)
            raise asyncio.CancelledError()
        with patch.object(self.store, "_put_mcp_grant_record", cancel_after_insert):
            with self.assertRaises(asyncio.CancelledError):
                await self.issue_grant()
        self.assertEqual(await self.grant_rows(), [])
        self.assertFalse(self.saver.conn.in_transaction)
        self.assertFalse(self.saver.lock.locked())
        self.assertEqual((await self.store.mcp_grant_read(self.lease, expected_version=0)).state, "absent")

    async def test_cancel_after_real_revoke_update_rolls_back_tombstone(self):
        grant = await self.issue_grant()
        original = self.store._put_mcp_grant_record
        async def cancel_after_update(*args):
            await original(*args)
            raise asyncio.CancelledError()
        with patch.object(self.store, "_put_mcp_grant_record", cancel_after_update):
            with self.assertRaises(asyncio.CancelledError):
                await self.revoke_grant()
        self.assertEqual((await self.store.mcp_grant_read(self.lease, expected_version=1)).grant, grant)
        self.assertFalse(self.saver.conn.in_transaction)

    async def test_repeated_cancel_holds_original_lock_until_real_rollback_settles(self):
        original_put, original_rollback = self.store._put_mcp_grant_record, self.saver.conn.rollback
        entered, release = asyncio.Event(), asyncio.Event()
        async def cancel_after_insert(*args):
            await original_put(*args)
            raise asyncio.CancelledError()
        async def delayed_real_rollback():
            entered.set()
            await release.wait()
            await original_rollback()
        with patch.object(self.store, "_put_mcp_grant_record", cancel_after_insert), \
                patch.object(self.saver.conn, "rollback", delayed_real_rollback):
            task = asyncio.create_task(self.issue_grant())
            try:
                await asyncio.wait_for(entered.wait(), 1)
                task.cancel()
                await asyncio.sleep(0)
                task.cancel()
                await asyncio.sleep(0)
                self.assertTrue(self.saver.lock.locked())
                self.assertFalse(task.done())
            finally:
                release.set()
                with self.assertRaises(asyncio.CancelledError):
                    await task
        self.assertFalse(self.saver.lock.locked())
        self.assertFalse(self.saver.conn.in_transaction)
        self.assertEqual(await self.grant_rows(), [])

    async def test_closing_rejects_all_effective_grant_reads_and_writes(self):
        await self.issue_grant()
        ticket = await self.store._begin_cleanup(self.lease.thread_id, lease=self.lease)
        self.assertIsNotNone(ticket)
        await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "CALL_CONFLICT")
        await self.reject(self.issue_grant(), "CALL_CONFLICT")
        await self.reject(self.revoke_grant(), "CALL_CONFLICT")
        self.assertIsNone(await self.store._begin_cleanup(self.lease.thread_id, lease=self.lease))
        self.assertTrue(await self.store._perform_cleanup(ticket))
        self.assertFalse(await self.store._perform_cleanup(ticket))
        self.assertEqual(await self.grant_rows(), [])

    async def test_cleanup_removes_grants_preserves_watermark_and_new_epoch_is_absent(self):
        await self.issue_grant()
        self.assertTrue(await self.store.forget(self.lease.thread_id, lease=self.lease))
        self.assertEqual(await self.grant_rows(), [])
        async with self.saver.lock:
            cursor = await self.saver.conn.execute(
                "SELECT kind, call_id, result_json FROM agent_call_commits WHERE thread_id = ?",
                (self.lease.thread_id,))
            rows = await cursor.fetchall()
        self.assertEqual([(r[0], r[1]) for r in rows], [(_CHECKPOINT._LIFECYCLE_KIND, "watermark")])
        self.assertEqual(json.loads(rows[0][2]), {"version": 1, "epoch": 1})
        new_lease = await self.register(self.store, attempt="attempt_002")
        self.assertEqual(new_lease.epoch, 2)
        await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "CALL_CONFLICT")
        self.assertEqual((await self.store.mcp_grant_read(new_lease, expected_version=0)).state, "absent")
        await self.reject(self.store.mcp_grant_read(new_lease, expected_version=1), "CALL_CONFLICT")

    async def test_cleanup_sql_failure_stays_closing_and_original_winner_can_finish(self):
        await self.issue_grant()
        ticket = await self.store._begin_cleanup(self.lease.thread_id, lease=self.lease)
        async with self.saver.lock:
            await self.saver.conn.execute(
                "CREATE TRIGGER grant_delete_abort BEFORE DELETE ON agent_call_commits "
                "WHEN OLD.kind = '__nexus_mcp_run_grant_v1__' "
                "BEGIN SELECT RAISE(ABORT, 'synthetic delete abort'); END")
            await self.saver.conn.commit()
        await self.reject(self.store._perform_cleanup(ticket), "JOURNAL_UNAVAILABLE")
        self.assertFalse(self.saver.conn.in_transaction)
        self.assertEqual(len(await self.grant_rows()), 1)
        await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "CALL_CONFLICT")
        self.assertFalse(await self.store.forget(self.lease.thread_id, lease=self.lease))
        async with self.saver.lock:
            await self.saver.conn.execute("DROP TRIGGER grant_delete_abort")
            await self.saver.conn.commit()
        self.assertTrue(await self.store._perform_cleanup(ticket))
        self.assertEqual(await self.grant_rows(), [])

    def test_read_result_never_attaches_grant_to_non_active_state(self):
        pin = _CHECKPOINT.McpGrantPin(**dataclasses.asdict(self.lease))
        proof = self.verifier.proof(self.lease, _CHECKPOINT._grant_issue_digest(pin, self.issue))
        grant = _CHECKPOINT.McpGrantRecord(1, self.issue, proof, 1000.0, 1015.0)
        for state in ("absent", "revoked", "expired"):
            with self.assertRaises(SecurityViolation):
                _CHECKPOINT.McpGrantReadResult(state, 1, grant)
        for state, version in (("absent", 1), ("revoked", 0), ("expired", 0), ("unknown", 1), ("active", 1)):
            with self.assertRaises(SecurityViolation):
                _CHECKPOINT.McpGrantReadResult(state, version)
        with self.assertRaises(SecurityViolation):
            _CHECKPOINT.McpGrantReadResult("active", 0, grant)

    async def test_scope_key_mismatch_rejects_before_verifier_and_creates_no_row(self):
        context = dataclasses.replace(self.context, scope_key="other_scope")
        verifier = self.verifier_for(self.lease, context=context)
        await self.reject(self.issue_grant(issue=dataclasses.replace(self.issue, context=context),
                                          verifier=verifier), "CALL_CONFLICT")
        self.assertEqual(verifier.calls, [])
        self.assertEqual(await self.grant_rows(), [])

    async def test_revoke_typed_proof_requires_exact_pin_and_digest(self):
        async def wrong_pin(*, lease, request_id, reason, intent_digest):
            proof = self.verifier.proof(lease, intent_digest)
            return dataclasses.replace(proof, pin=dataclasses.replace(proof.pin, attempt_id="other_attempt"))
        await self.reject(self.revoke_grant(expected=0, verifier=types.SimpleNamespace(verify_revoke=wrong_pin)),
                          "AUTHORITY_UNAVAILABLE")
        async def wrong_digest(*, lease, request_id, reason, intent_digest):
            return dataclasses.replace(self.verifier.proof(lease, intent_digest), intent_digest="0" * 64)
        await self.reject(self.revoke_grant(expected=0, verifier=types.SimpleNamespace(verify_revoke=wrong_digest)),
                          "AUTHORITY_UNAVAILABLE")
        self.assertEqual(await self.grant_rows(), [])

    async def test_closing_is_rechecked_after_verifier_await(self):
        entered, release = asyncio.Event(), asyncio.Event()
        async def delayed(*, lease, issue, intent_digest):
            entered.set()
            await release.wait()
            return self.verifier.proof(lease, intent_digest)
        task = asyncio.create_task(self.issue_grant(verifier=types.SimpleNamespace(verify_issue=delayed)))
        try:
            await asyncio.wait_for(entered.wait(), 1)
            ticket = await self.store._begin_cleanup(self.lease.thread_id, lease=self.lease)
            self.assertIsNotNone(ticket)
        finally:
            release.set()
        await self.reject(task, "CALL_CONFLICT")
        self.assertEqual(await self.grant_rows(), [])
        self.assertTrue(await self.store._perform_cleanup(ticket))

    # Expiry-await regression SOURCE appended after the original 53 test methods.
    def advance_grant_sql(self, prefix, to, *, after_fetch=False):
        """Delegate real SQLite execute/fetch; only the synthetic clock is delayed."""
        original = self.saver.conn.execute
        async def execute_and_advance(sql, *args, **kwargs):
            cursor = await original(sql, *args, **kwargs)
            params = args[0] if args else kwargs.get("parameters", ())
            if not (sql.startswith(prefix) and type(params) in (tuple, list)
                    and _CHECKPOINT._GRANT_KIND in params):
                return cursor
            if not after_fetch:
                self.clock.return_value = to
                return cursor
            class FetchClockCursor:
                async def fetchone(inner):
                    row = await cursor.fetchone()
                    self.clock.return_value = to
                    return row
                def __getattr__(inner, name):
                    return getattr(cursor, name)
            return FetchClockCursor()
        return patch.object(self.saver.conn, "execute", execute_and_advance)

    @asynccontextmanager
    async def settlement_clock(self, to):
        """Observe ACTUAL commit/rollback, not a mocked successful SQL outcome."""
        original_commit, original_rollback = self.saver.conn.commit, self.saver.conn.rollback
        events = []
        async def committed_then_advance():
            await original_commit()
            events.append("commit")
            self.clock.return_value = to
        async def rolled_back():
            await original_rollback()
            events.append("rollback")
        with patch.object(self.saver.conn, "commit", committed_then_advance), \
                patch.object(self.saver.conn, "rollback", rolled_back):
            yield events

    async def test_read_sql_execute_crosses_expiry_and_returns_no_grant(self):
        grant = await self.issue_grant()
        self.clock.return_value = 1014.0
        with self.advance_grant_sql("SELECT fingerprint, result_json", 1016.0):
            view = await self.store.mcp_grant_read(self.lease, expected_version=1)
        self.assertEqual((view.state, view.version, view.grant), ("expired", 1, None))
        self.assertEqual(json.loads((await self.grant_rows())[0][2])["expires_at"], grant.expires_at)

    async def test_read_sql_fetch_crosses_expiry_and_returns_no_grant(self):
        await self.issue_grant()
        self.clock.return_value = 1014.0
        with self.advance_grant_sql("SELECT fingerprint, result_json", 1016.0, after_fetch=True):
            view = await self.store.mcp_grant_read(self.lease, expected_version=1)
        self.assertEqual((view.state, view.version, view.grant), ("expired", 1, None))
        self.assertFalse(self.saver.conn.in_transaction)

    async def test_first_issue_sql_lookup_crosses_deadline_without_insert(self):
        self.clock.return_value = 1014.0
        async with self.settlement_clock(1016.0) as events:
            with self.advance_grant_sql("SELECT fingerprint, result_json", 1016.0, after_fetch=True):
                await self.reject(self.issue_grant(), "TIMEOUT")
        self.assertEqual(events, ["rollback"])
        self.assertEqual(await self.grant_rows(), [])
        self.assertFalse(self.saver.conn.in_transaction)

    async def test_first_issue_real_insert_crosses_deadline_and_rolls_back(self):
        self.clock.return_value = 1014.0
        async with self.settlement_clock(1016.0) as events:
            with self.advance_grant_sql("INSERT INTO agent_call_commits", 1016.0):
                await self.reject(self.issue_grant(), "TIMEOUT")
        self.assertEqual(events, ["rollback"])
        self.assertEqual(await self.grant_rows(), [])
        self.assertFalse(self.saver.lock.locked())
        self.assertFalse(self.saver.conn.in_transaction)

    async def test_issue_replay_sql_wait_crosses_expiry_without_renewal(self):
        grant = await self.issue_grant()
        before = await self.grant_rows()
        self.clock.return_value = 1014.0
        async with self.settlement_clock(1016.0) as events:
            with self.advance_grant_sql("SELECT fingerprint, result_json", 1016.0):
                await self.reject(self.issue_grant(), "TIMEOUT")
        self.assertEqual(events, ["rollback"])
        self.assertEqual(await self.grant_rows(), before)
        view = await self.store.mcp_grant_read(self.lease, expected_version=1)
        self.assertEqual((view.state, view.grant), ("expired", None))
        self.assertEqual(json.loads(before[0][2])["expires_at"], grant.expires_at)

    async def test_revoke_sql_wait_crosses_proof_deadline_and_rolls_back(self):
        await self.issue_grant()
        before = await self.grant_rows()
        self.clock.return_value = 1014.0
        async with self.settlement_clock(1016.0) as events:
            with self.advance_grant_sql("SELECT fingerprint, result_json", 1016.0, after_fetch=True):
                await self.reject(self.revoke_grant(), "TIMEOUT")
        self.assertEqual(events, ["rollback"])
        self.assertEqual(await self.grant_rows(), before)
        self.assertEqual((await self.store.mcp_grant_read(self.lease, expected_version=1)).state, "expired")

    async def test_revoke_real_update_crosses_lease_expiry_and_rolls_back(self):
        verifier = self.verifier_for(self.lease, deadline=2000)
        grant = await self.issue_grant(issue=dataclasses.replace(self.issue, ttl_seconds=90), verifier=verifier)
        before = await self.grant_rows()
        self.clock.return_value = 1059.0
        async with self.settlement_clock(1061.0) as events:
            with self.advance_grant_sql("UPDATE agent_call_commits", 1061.0):
                await self.reject(self.revoke_grant(verifier=verifier), "TIMEOUT")
        self.assertEqual(events, ["rollback"])
        self.assertEqual(await self.grant_rows(), before)
        self.assertEqual(grant.expires_at, 1060.0)
        await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "TIMEOUT")

    async def test_read_commit_crosses_expiry_returns_expired_after_actual_commit(self):
        grant = await self.issue_grant()
        self.clock.return_value = 1014.0
        async with self.settlement_clock(1016.0) as events:
            view = await self.store.mcp_grant_read(self.lease, expected_version=1)
        self.assertEqual(events, ["commit"])
        self.assertEqual((view.state, view.version, view.grant), ("expired", 1, None))
        self.assertEqual(json.loads((await self.grant_rows())[0][2])["expires_at"], grant.expires_at)
        self.assertFalse(self.saver.conn.in_transaction)

    async def test_first_issue_commit_crosses_expiry_is_committed_but_denied(self):
        self.clock.return_value = 1014.0
        async with self.settlement_clock(1016.0) as events:
            await self.reject(self.issue_grant(), "TIMEOUT")
        self.assertEqual(events, ["commit"])  # No rollback is claimed after a successful commit.
        rows = await self.grant_rows()
        self.assertEqual(len(rows), 1)
        value = json.loads(rows[0][2])
        self.assertEqual((value["version"], value["issued_at"], value["expires_at"]), (1, 1014.0, 1015.0))
        view = await self.store.mcp_grant_read(self.lease, expected_version=1)
        self.assertEqual((view.state, view.grant), ("expired", None))
        self.assertFalse(self.saver.conn.in_transaction)

    async def test_issue_replay_commit_crosses_expiry_preserves_committed_record(self):
        await self.issue_grant()
        before = await self.grant_rows()
        self.clock.return_value = 1014.0
        async with self.settlement_clock(1016.0) as events:
            await self.reject(self.issue_grant(), "TIMEOUT")
        self.assertEqual(events, ["commit"])
        self.assertEqual(await self.grant_rows(), before)
        view = await self.store.mcp_grant_read(self.lease, expected_version=1)
        self.assertEqual((view.state, view.grant), ("expired", None))

    async def test_revoke_commit_crosses_proof_deadline_keeps_durable_tombstone_but_denies(self):
        grant = await self.issue_grant()
        self.clock.return_value = 1014.0
        async with self.settlement_clock(1016.0) as events:
            await self.reject(self.revoke_grant(), "TIMEOUT")
        self.assertEqual(events, ["commit"])
        value = json.loads((await self.grant_rows())[0][2])
        self.assertEqual((value["version"], value["revoke_request_id"], value["expires_at"]),
                         (2, "revoke_001", grant.expires_at))
        view = await self.store.mcp_grant_read(self.lease, expected_version=2)
        self.assertEqual((view.state, view.grant), ("revoked", None))
        self.assertFalse(self.saver.conn.in_transaction)

    async def test_revoke_commit_crosses_lease_expiry_keeps_tombstone_but_denies(self):
        verifier = self.verifier_for(self.lease, deadline=2000)
        grant = await self.issue_grant(issue=dataclasses.replace(self.issue, ttl_seconds=90), verifier=verifier)
        self.clock.return_value = 1059.0
        async with self.settlement_clock(1061.0) as events:
            await self.reject(self.revoke_grant(verifier=verifier), "TIMEOUT")
        self.assertEqual(events, ["commit"])
        value = json.loads((await self.grant_rows())[0][2])
        self.assertEqual((value["version"], value["expires_at"]), (2, grant.expires_at))
        await self.reject(self.store.mcp_grant_read(self.lease, expected_version=2), "TIMEOUT")
        self.assertFalse(self.saver.conn.in_transaction)

    async def test_producer_await_crosses_deadline_before_any_sql_transaction(self):
        async def late_issue(*, lease, issue, intent_digest):
            proof = await self.verifier.verify_issue(lease=lease, issue=issue, intent_digest=intent_digest)
            self.clock.return_value = 1016.0
            return proof
        async def late_revoke(*, lease, request_id, reason, intent_digest):
            proof = await self.verifier.verify_revoke(lease=lease, request_id=request_id, reason=reason,
                                                       intent_digest=intent_digest)
            self.clock.return_value = 1016.0
            return proof
        producer = types.SimpleNamespace(verify_issue=late_issue, verify_revoke=late_revoke)
        async with self.settlement_clock(1016.0) as events:
            self.clock.return_value = 1014.0
            await self.reject(self.issue_grant(verifier=producer), "TIMEOUT")
            self.clock.return_value = 1014.0
            await self.reject(self.revoke_grant(expected=0, verifier=producer), "TIMEOUT")
        self.assertEqual(events, [])
        self.assertEqual(await self.grant_rows(), [])
        self.assertFalse(self.saver.lock.locked())
        self.assertFalse(self.saver.conn.in_transaction)

    async def test_real_lease_check_await_crosses_expiry_and_cannot_read_active(self):
        verifier = self.verifier_for(self.lease, deadline=2000)
        await self.issue_grant(issue=dataclasses.replace(self.issue, ttl_seconds=90), verifier=verifier)
        original = self.store._check_lease
        async def checked_then_advance(lease):
            active = await original(lease)
            self.clock.return_value = 1061.0
            return active
        self.clock.return_value = 1059.0
        async with self.settlement_clock(1061.0) as events:
            with patch.object(self.store, "_check_lease", checked_then_advance):
                await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1), "TIMEOUT")
        self.assertEqual(events, ["rollback"])
        self.assertEqual(len(await self.grant_rows()), 1)
        self.assertFalse(self.saver.conn.in_transaction)

    async def test_first_issue_lookup_wait_cannot_restart_ttl_before_proof_deadline(self):
        issue = dataclasses.replace(self.issue, ttl_seconds=5)
        async with self.settlement_clock(1006.0) as events:
            with self.advance_grant_sql("SELECT fingerprint, result_json", 1006.0, after_fetch=True):
                await self.reject(self.issue_grant(issue=issue), "TIMEOUT")
        self.assertEqual(events, ["rollback"])
        self.assertEqual(await self.grant_rows(), [])
        self.assertLess(self.clock.return_value, self.verifier.deadline)
        self.assertFalse(self.saver.conn.in_transaction)

    def test_native_catalog_and_schema_versions_are_strict_opaque_string_ids(self):
        for field in ("catalog_version", "schema_version"):
            for value in (1, 0, True, None, "", "with space", "a" * 97, "http://invalid"):
                with self.subTest(field=field, value_type=type(value).__name__):
                    with self.assertRaises(SecurityViolation) as raised:
                        dataclasses.replace(self.tool, **{field: value})
                    self.assertEqual(raised.exception.code, "CALL_CONFLICT")
            for value in ("v1", "release-A_2", "a" * 96):
                tool = dataclasses.replace(self.tool, **{field: value})
                self.assertEqual(getattr(tool, field), value)  # No mandatory 64hex digest coercion.

    async def test_native_version_strings_persist_exactly_and_replay_without_conversion(self):
        grant = await self.issue_grant()
        view = await self.store.mcp_grant_read(self.lease, expected_version=1)
        tool = view.grant.issue.context.tools[0]
        self.assertEqual((tool.catalog_version, tool.schema_version), ("catalog_001", "catalog_001"))
        value = json.loads((await self.grant_rows())[0][2])
        stored = value["issue"]["context"]["tools"][0]
        self.assertEqual((stored["catalog_version"], stored["schema_version"]),
                         ("catalog_001", "catalog_001"))
        self.assertEqual(await self.issue_grant(), grant)

    async def test_integer_none_or_empty_native_versions_in_rows_are_controlled_corruption(self):
        grant = await self.issue_grant()
        for field in ("catalog_version", "schema_version"):
            for value in (1, None, ""):
                damaged = json.loads(_CHECKPOINT._private_json(dataclasses.asdict(grant)))
                damaged["issue"]["context"]["tools"][0][field] = value
                damaged["issue_proof"]["context"]["tools"][0][field] = value
                await self.replace_grant_json(damaged)
                await self.reject(self.store.mcp_grant_read(self.lease, expected_version=1),
                                  "JOURNAL_UNAVAILABLE")
                await self.reject(self.issue_grant(), "JOURNAL_UNAVAILABLE")
                await self.reject(self.revoke_grant(), "JOURNAL_UNAVAILABLE")
        self.assertEqual(len(await self.grant_rows()), 1)
