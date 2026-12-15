"""Real SQLite lifecycle regression SOURCE; not executed in the writer gate.

Future execution constructs only synthetic :memory: / named shared-memory DBs.
No app/__init__, real settings, production store path, authority or network.
Two independent :memory: connections are NOT a cross-connection persistence test.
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
from contextlib import AsyncExitStack
from pathlib import Path
from unittest.mock import patch
from uuid import uuid4

import aiosqlite
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

_ROOT = Path(__file__).resolve().parents[1] / "app"
_PACKAGE = "_mcp_checkpoint_lifecycle_source_tests"
_SECRET = "_synthetic_" + "sqlite_failure_741852"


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
_REDACTION = _source(_PACKAGE + ".mcp_security.redaction", _ROOT / "mcp_security/redaction.py")
_config = types.ModuleType(_PACKAGE + ".config")


def _deny_settings():
    raise AssertionError("Production settings must not be opened by this fixture")


_config.get_settings = _deny_settings
sys.modules[_PACKAGE + ".config"] = _config
_CHECKPOINT = _source(_PACKAGE + ".checkpoint", _ROOT / "checkpoint.py")
_JOURNAL = _source(_PACKAGE + ".mcp_checkpoint_journal", _ROOT / "mcp_checkpoint_journal.py")
SecurityViolation = _TYPES.SecurityViolation


class McpCheckpointLifecycleSqliteTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.stack = AsyncExitStack()
        self.addAsyncCleanup(self.stack.aclose)
        self.clock = self.stack.enter_context(patch.object(_CHECKPOINT.time, "time", return_value=1000))
        self.saver = await self.stack.enter_async_context(AsyncSqliteSaver.from_conn_string(":memory:"))
        self.store = _CHECKPOINT.RunStore(self.saver)
        await self.store._setup()
        self.context = _TYPES.ExecutionContext(_TYPES.Principal(7), "assistant",
                                               "run_lifecycle_001", "attempt_001", "scope_001")
        self.thread = _CHECKPOINT.thread_id_for(7, self.context.run_id)
        self.lease = await self.register()
        self.journal = self.adapter(self.lease, self.context)
        self.identity = self.identity_for(self.context)

    async def register(self, store=None, context=None, ttl=60):
        store, context = store or self.store, context or self.context
        return await store.register_mcp(
            _CHECKPOINT.thread_id_for(context.principal.user_id, context.run_id), context.run_id,
            context.principal.user_id, "session_001", "ASSISTANT_CHAT",
            attempt_id=context.attempt_id, scope_key=context.scope_key,
            agent_id=context.agent_id, ttl_sec=ttl)

    def adapter(self, lease, context, store=None):
        return _JOURNAL.CheckpointCallJournal(
            store or self.store, context=context, session_id="session_001", lease=lease,
            redactor=_REDACTION.SecretRedactor((_SECRET,)))

    @staticmethod
    def identity_for(context):
        return _TYPES.CallIdentity(context, "call_001", _TYPES.ToolKey("service_001", "tool_001"),
                                   1, "schema_001", "a" * 64)

    def event(self, identity=None, status="started", *, dispatch=None):
        identity = identity or self.identity
        return {"runId": identity.context.run_id, "attemptId": identity.context.attempt_id,
                "agentId": identity.context.agent_id, "callId": identity.call_id,
                "serviceId": identity.key.service_id, "toolId": identity.key.tool_id,
                "classification": "external_read", "status": status,
                "code": {"started": "PENDING", "succeeded": "OK", "cancelled": "CANCELLED"}[status],
                "dispatchCount": (1 if status == "succeeded" else 0) if dispatch is None else dispatch,
                "latencyMs": 3}

    def committed(self, identity=None):
        identity = identity or self.identity
        return _TYPES.CommittedCall(identity, {
            "source": "mcp:service_001/tool_001", "dataClass": "mcp_external",
            "untrusted": True, "content": "synthetic safe result", "truncated": False}, 3)

    async def violation(self, awaitable, code):
        with self.assertRaises(SecurityViolation) as raised:
            await awaitable
        error = raised.exception
        self.assertEqual(error.code, code)
        self.assertNotIn(_SECRET, str(error))
        self.assertIsNone(error.__cause__)
        self.assertIsNone(error.__context__)
        return error

    async def rows(self, table):
        self.assertIn(table, {"agent_runs", "agent_run_results", "agent_call_ledger", "agent_call_commits"})
        async with self.saver.lock:
            cursor = await self.saver.conn.execute("SELECT * FROM " + table)
            return await cursor.fetchall()

    async def complete(self):
        self.assertTrue(await self.journal.begin(self.identity, self.event()))
        await self.journal.finish(self.committed(), self.event(status="succeeded"))

    async def seed_graph_rows(self, saver=None, *, marker="checkpoint_001"):
        """Actual 3.1.3 tables, two namespaces plus a different thread control."""
        saver = saver or self.saver
        records = [(self.thread, "", marker), (self.thread, "nested", marker),
                   ("u8:run_graph_control", "control", "checkpoint_control")]
        async with saver.lock:
            for thread, namespace, checkpoint in records:
                await saver.conn.execute(
                    "INSERT OR IGNORE INTO checkpoints (thread_id, checkpoint_ns, checkpoint_id) "
                    "VALUES (?, ?, ?)", (thread, namespace, checkpoint))
                await saver.conn.execute(
                    "INSERT OR IGNORE INTO writes "
                    "(thread_id, checkpoint_ns, checkpoint_id, task_id, idx, channel) "
                    "VALUES (?, ?, ?, 'task_001', 0, 'fixture')", (thread, namespace, checkpoint))
            await saver.conn.commit()

    async def graph_rows(self, saver=None):
        saver = saver or self.saver
        async with saver.lock:
            checkpoints = await saver.conn.execute(
                "SELECT thread_id, checkpoint_ns, checkpoint_id FROM checkpoints "
                "ORDER BY thread_id, checkpoint_ns, checkpoint_id")
            writes = await saver.conn.execute(
                "SELECT thread_id, checkpoint_ns, checkpoint_id FROM writes "
                "ORDER BY thread_id, checkpoint_ns, checkpoint_id")
            return await checkpoints.fetchall(), await writes.fetchall()

    async def abort_cleanup_writes(self, saver=None):
        saver = saver or self.saver
        # Fixture-only fault on the SECOND real DELETE, never a pre-SQL exception.
        async with saver.lock:
            await saver.conn.execute(
                "CREATE TEMP TRIGGER abort_cleanup_writes BEFORE DELETE ON writes "
                "WHEN OLD.thread_id = '" + self.thread + "' "
                "BEGIN SELECT RAISE(ABORT, '" + _SECRET + "'); END")
            await saver.conn.commit()

    def observe_first_delete(self, original_execute, on_first):
        async def execute(sql, parameters=None):
            cursor = await original_execute(sql, parameters)
            if sql == "DELETE FROM checkpoints WHERE thread_id = ?" and tuple(parameters or ()) == (self.thread,):
                probe = await original_execute(
                    "SELECT COUNT(*) FROM checkpoints WHERE thread_id = ?", (self.thread,))
                self.assertEqual((await probe.fetchone())[0], 0)  # Real uncommitted DELETE is visible.
                await on_first()
            return cursor
        return execute

    async def independent_committer(self, started, acquired):
        """A genuine SAME-connection write and commit, under the same saver lock."""
        started.set()
        async with self.saver.lock:
            acquired.set()
            cursor = await self.saver.conn.execute(
                "SELECT COUNT(*) FROM checkpoints WHERE thread_id = ?", (self.thread,))
            count = (await cursor.fetchone())[0]
            await self.saver.conn.execute(
                "INSERT INTO agent_run_results VALUES (?, 7, 'session_001', 'ASSISTANT_CHAT', ?, 1000)",
                ("u7:run_independent_writer", json.dumps({"independent": True})))
            await self.saver.conn.commit()
            return count

    async def test_register_is_immutable_server_epoch_not_second_timestamp(self):
        self.assertEqual(self.lease.epoch, 1)
        with self.assertRaises(dataclasses.FrozenInstanceError):
            self.lease.epoch = 99
        self.assertTrue(await self.store.forget(self.thread, lease=self.lease))
        next_lease = await self.register()
        self.assertEqual(next_lease.epoch, 2)
        self.assertEqual(next_lease.expires_at, self.lease.expires_at)  # Same mocked second.
        await self.violation(self.store.mcp_lookup(self.lease, "call_001", "a" * 64), "CALL_CONFLICT")

    async def test_resume_requires_old_pin_epoch_and_attempt_without_extending_expiry(self):
        self.clock.return_value = 1010
        await self.violation(self.store.resume_mcp(
            self.lease, expected_epoch=self.lease.epoch + 1,
            old_attempt_id="attempt_001", new_attempt_id="attempt_002"), "CALL_CONFLICT")
        await self.violation(self.store.resume_mcp(
            self.lease, expected_epoch=self.lease.epoch,
            old_attempt_id="attempt_wrong", new_attempt_id="attempt_002"), "CALL_CONFLICT")
        resumed = await self.store.resume_mcp(
            self.lease, expected_epoch=self.lease.epoch,
            old_attempt_id="attempt_001", new_attempt_id="attempt_002")
        self.assertEqual(resumed.epoch, self.lease.epoch)
        self.assertEqual(resumed.expires_at, self.lease.expires_at)
        await self.violation(self.journal.lookup(self.identity), "CALL_CONFLICT")

    async def test_completed_cache_on_resume_retains_original_producer(self):
        await self.complete()
        resumed = await self.store.resume_mcp(
            self.lease, expected_epoch=self.lease.epoch,
            old_attempt_id="attempt_001", new_attempt_id="attempt_002")
        context = dataclasses.replace(self.context, attempt_id="attempt_002")
        journal = self.adapter(resumed, context)
        identity = self.identity_for(context)
        cached = await journal.lookup(identity)
        self.assertEqual(cached.identity.context, self.context)
        self.assertFalse(await journal.begin(identity, self.event(identity)))
        await self.violation(journal.reject(context, "call_001", self.event(identity, "cancelled"),
                                            invalidate=True), "CALL_CONFLICT")

    async def test_claim_before_forget_is_deleted_but_watermark_survives(self):
        self.assertTrue(await self.journal.begin(self.identity, self.event()))
        self.assertTrue(await self.store.forget(self.thread, lease=self.lease))
        self.assertEqual(await self.rows("agent_call_ledger"), [])
        receipts = await self.rows("agent_call_commits")
        self.assertEqual(len(receipts), 1)
        self.assertEqual(receipts[0][1:3], (_CHECKPOINT._LIFECYCLE_KIND, _CHECKPOINT._WATERMARK_KEY))
        await self.violation(self.journal.finish(self.committed(), self.event(status="succeeded")),
                             "CALL_CONFLICT")

    async def test_forget_before_claim_has_closing_barrier_and_one_cleanup_winner(self):
        entered, release = asyncio.Event(), asyncio.Event()
        original = self.store._perform_cleanup
        calls = []

        async def delayed(ticket):
            calls.append(ticket[0])
            entered.set()
            await release.wait()
            return await original(ticket)

        with patch.object(self.store, "_perform_cleanup", delayed):
            forgetting = asyncio.create_task(self.store.forget(self.thread, lease=self.lease))
            await entered.wait()
            try:
                self.assertFalse(await self.store.forget(self.thread, lease=self.lease))
                self.assertFalse(await self.store.register(self.thread, self.context.run_id, 7,
                                                           "session_001", "ASSISTANT_CHAT"))
                await self.violation(self.journal.begin(self.identity, self.event()), "CALL_CONFLICT")
                await self.violation(self.store.save_result(
                    self.thread, 7, "session_001", "ASSISTANT_CHAT", {"late": True}), "CALL_CONFLICT")
            finally:
                release.set()
            self.assertTrue(await forgetting)
        self.assertEqual(calls, [self.thread])
        self.assertEqual(await self.rows("agent_call_ledger"), [])
        self.assertEqual(await self.rows("agent_run_results"), [])

    async def test_same_id_recreation_blocks_all_old_lease_writes_and_finalizer(self):
        ticket = await self.store._begin_cleanup(self.thread, lease=self.lease)
        self.assertTrue(await self.store._perform_cleanup(ticket))
        new_lease = await self.register()
        self.assertFalse(await self.store._perform_cleanup(ticket))
        self.assertEqual((await self.store.get(self.thread)).run_id, new_lease.run_id)
        await self.violation(self.journal.begin(self.identity, self.event()), "CALL_CONFLICT")
        await self.violation(self.journal.reject(
            self.context, "call_001", self.event(status="cancelled"), invalidate=False), "CALL_CONFLICT")
        await self.violation(self.store.save_result(
            self.thread, 7, "session_001", "ASSISTANT_CHAT", {"late": True}), "CALL_CONFLICT")
        self.assertEqual(await self.rows("agent_run_results"), [])

    async def test_old_attempt_cannot_finish_or_reject_new_active_attempt(self):
        self.assertTrue(await self.journal.begin(self.identity, self.event()))
        resumed = await self.store.resume_mcp(
            self.lease, expected_epoch=self.lease.epoch, old_attempt_id="attempt_001",
            new_attempt_id="attempt_002")
        await self.violation(self.journal.finish(self.committed(), self.event(status="succeeded")),
                             "CALL_CONFLICT")
        await self.violation(self.journal.reject(
            self.context, "call_001", self.event(status="cancelled"), invalidate=True), "CALL_CONFLICT")
        context = dataclasses.replace(self.context, attempt_id=resumed.attempt_id)
        journal = self.adapter(resumed, context)
        identity = self.identity_for(context)
        self.assertFalse(await journal.begin(identity, self.event(identity)))  # No takeover.

    async def test_finish_reject_two_serial_orders_and_concurrent_race(self):
        for order in ("reject_first", "finish_first", "concurrent"):
            with self.subTest(order=order):
                if order != "reject_first":
                    await self.store.forget(self.thread, lease=self.lease)
                    self.lease = await self.register()
                    self.journal = self.adapter(self.lease, self.context)
                self.assertTrue(await self.journal.begin(self.identity, self.event()))
                if order == "reject_first":
                    await self.journal.reject(self.context, "call_001",
                                              self.event(status="cancelled"), invalidate=True)
                    await self.violation(self.journal.finish(
                        self.committed(), self.event(status="succeeded")), "CALL_CONFLICT")
                elif order == "finish_first":
                    await self.journal.finish(self.committed(), self.event(status="succeeded"))
                    await self.journal.reject(self.context, "call_001",
                                              self.event(status="cancelled", dispatch=1), invalidate=True)
                else:
                    outcomes = await asyncio.gather(
                        self.journal.finish(self.committed(), self.event(status="succeeded")),
                        self.journal.reject(self.context, "call_001",
                                            self.event(status="cancelled"), invalidate=True),
                        return_exceptions=True)
                    self.assertTrue(all(o is None or isinstance(o, SecurityViolation) for o in outcomes))
                    self.assertTrue(all(not isinstance(o, SecurityViolation) or o.code == "CALL_CONFLICT"
                                        for o in outcomes))
                ledger = await self.rows("agent_call_ledger")
                self.assertEqual(ledger[0][4:], ("rejected", None))

    async def test_claim_identity_receipt_failure_rolls_back_the_real_ledger(self):
        original = self.store._write_receipt

        async def fail_after_insert(*args):
            await original(*args)
            raise RuntimeError(_SECRET)

        with patch.object(self.store, "_write_receipt", fail_after_insert):
            await self.violation(self.journal.begin(self.identity, self.event()), "JOURNAL_UNAVAILABLE")
        self.assertEqual(await self.rows("agent_call_ledger"), [])
        self.assertEqual(len(await self.rows("agent_call_commits")), 2)  # Only lifecycle metadata.
        self.assertIsNone(await self.journal.lookup(self.identity))
        self.assertTrue(await self.journal.begin(self.identity, self.event()))

    async def test_finish_and_reject_audit_failure_roll_back_ledger_and_receipt(self):
        self.assertTrue(await self.journal.begin(self.identity, self.event()))
        original = self.store._write_receipt

        async def fail_audit(*args):
            await original(*args)
            if args[1] == _CHECKPOINT._AUDIT_KIND:
                raise RuntimeError(_SECRET)

        with patch.object(self.store, "_write_receipt", fail_audit):
            await self.violation(self.journal.finish(self.committed(), self.event(status="succeeded")),
                                 "JOURNAL_UNAVAILABLE")
        self.assertEqual((await self.rows("agent_call_ledger"))[0][4:], ("claimed", None))
        await self.journal.finish(self.committed(), self.event(status="succeeded"))
        before = await self.rows("agent_call_ledger")
        with patch.object(self.store, "_write_receipt", fail_audit):
            await self.violation(self.journal.reject(
                self.context, "call_001", self.event(status="cancelled"), invalidate=True),
                "JOURNAL_UNAVAILABLE")
        self.assertEqual(await self.rows("agent_call_ledger"), before)

    async def test_sql_abort_is_controlled_and_does_not_leave_an_orphan_claim(self):
        async with self.saver.lock:
            await self.saver.conn.execute(
                "CREATE TEMP TRIGGER reject_claim_receipt BEFORE INSERT ON agent_call_commits "
                "WHEN NEW.kind = 'mcp_journal_claim_v1' BEGIN SELECT RAISE(ABORT, '" + _SECRET + "'); END")
            await self.saver.conn.commit()
        await self.violation(self.journal.begin(self.identity, self.event()), "JOURNAL_UNAVAILABLE")
        self.assertEqual(await self.rows("agent_call_ledger"), [])

    async def test_expired_without_purge_denies_lookup_claim_finish_reject_and_touch(self):
        self.assertTrue(await self.journal.begin(self.identity, self.event()))
        self.clock.return_value = self.lease.expires_at
        for awaitable in (
                self.journal.lookup(self.identity), self.journal.begin(self.identity, self.event()),
                self.journal.finish(self.committed(), self.event(status="succeeded")),
                self.journal.reject(self.context, "call_001", self.event(status="cancelled"), invalidate=True),
                self.store.touch(self.thread, lease=self.lease),
                self.store.resume_mcp(self.lease, expected_epoch=self.lease.epoch,
                                      old_attempt_id="attempt_001", new_attempt_id="attempt_002")):
            await self.violation(awaitable, "TIMEOUT")
        self.assertEqual((await self.rows("agent_call_ledger"))[0][4:], ("claimed", None))

    async def test_purge_uses_selected_epoch_and_rechecks_fixed_expiry(self):
        selected = await self.store._purge_snapshot()
        self.clock.return_value = 1010
        await self.store.touch(self.thread, lease=self.lease)
        self.assertEqual(await self.store.purge_expired(1), 0)  # updated_at != lease expiry.
        self.clock.return_value = self.lease.expires_at
        self.assertEqual(await self.store.purge_expired(100000), 1)
        new_lease = await self.register()
        ticket = await self.store._begin_cleanup(
            self.thread, expected_epoch=selected[self.thread]["epoch"], cutoff=100000, drop_result=True)
        self.assertIsNone(ticket)
        self.assertEqual(new_lease.epoch, self.lease.epoch + 1)

    async def test_cleanup_failure_remains_closing_and_duplicate_does_not_retry(self):
        await self.seed_graph_rows()
        before = await self.graph_rows()
        await self.abort_cleanup_writes()
        calls, tickets = [], []
        original_execute, original_cleanup = self.saver.conn.execute, self.store._perform_cleanup

        async def first_deleted():
            calls.append(self.thread)

        async def capture(ticket):
            tickets.append(ticket)
            return await original_cleanup(ticket)

        with patch.object(self.saver.conn, "execute", self.observe_first_delete(original_execute, first_deleted)), \
                patch.object(self.store, "_perform_cleanup", capture):
            await self.violation(self.store.forget(self.thread, lease=self.lease), "JOURNAL_UNAVAILABLE")
            self.assertFalse(await self.store.forget(self.thread, lease=self.lease))
        self.assertEqual(calls, [self.thread])  # First actual DELETE succeeded; second SQL aborted.
        self.assertEqual(await self.graph_rows(), before)
        self.assertEqual(len(tickets), 1)
        await self.violation(self.register(), "CALL_CONFLICT")
        await self.violation(self.journal.lookup(self.identity), "CALL_CONFLICT")
        async with self.store._transaction():
            watermark, active = await self.store._lifecycle(self.thread)
        self.assertEqual(watermark["epoch"], self.lease.epoch)
        self.assertEqual(active["state"], "closing")
        async with self.saver.lock:
            await self.saver.conn.execute("DROP TRIGGER abort_cleanup_writes")
            await self.saver.conn.commit()
        # Explicit fixture-held owner recovery, not automatic retry/takeover.
        self.assertTrue(await self.store._perform_cleanup(tickets[0]))
        new_lease = await self.register()
        await self.seed_graph_rows(marker="checkpoint_new_epoch")
        newer = await self.graph_rows()
        self.assertFalse(await self.store._perform_cleanup(tickets[0]))
        self.assertEqual(await self.graph_rows(), newer)
        self.assertEqual(new_lease.epoch, self.lease.epoch + 1)

    async def test_private_metadata_and_receipts_are_not_public_run_or_usage(self):
        await self.complete()
        record = dataclasses.asdict(await self.store.get(self.thread))
        self.assertEqual(set(record), {"thread_id", "run_id", "actor_user_id", "session_id",
                                       "operation_type", "created_at", "updated_at"})
        self.assertEqual(await self.store.receipt_count(self.thread, "model"), 0)
        self.assertEqual(await self.store.receipt_count(self.thread, "usage"), 0)
        for kind in (_CHECKPOINT._LIFECYCLE_KIND, _CHECKPOINT._CLAIM_KIND, _CHECKPOINT._AUDIT_KIND):
            await self.violation(self.store.commit(self.thread, kind, "active", "a" * 64, {}), "CALL_CONFLICT")
            await self.violation(self.store.committed(self.thread, kind, "active", "a" * 64), "CALL_CONFLICT")
        await self.store.save_result(self.thread, 7, "session_001", "ASSISTANT_CHAT",
                                     {"safe": True}, lease=self.lease)
        self.assertEqual(await self.store.result(self.thread, "session_001"),
                         {"operationType": "ASSISTANT_CHAT", "result": {"safe": True}})

    async def test_legacy_chat_apis_still_work_but_cannot_write_active_mcp(self):
        thread = _CHECKPOINT.thread_id_for(7, "run_legacy_001")
        self.assertTrue(await self.store.register(thread, "run_legacy_001", 7, "session_001", "ASSISTANT_CHAT"))
        await self.store.touch(thread)
        await self.store.commit(thread, "model", "call_001", "fp", {"safe": True})
        self.assertEqual(await self.store.receipt_count(thread, "model"), 1)
        self.assertEqual(await self.store.committed(thread, "model", "call_001", "fp"), {"safe": True})
        self.assertEqual(await self.store.claim_call(thread, "call_001", "fp", "attempt_001"),
                         {"status": "claimed"})
        self.assertTrue(await self.store.finish_call(thread, "call_001", "fp", "attempt_001", {"safe": True}))
        self.assertEqual(await self.store.claim_call(thread, "call_002", "fp", "attempt_001"),
                         {"status": "claimed"})
        self.assertTrue(await self.store.fail_call(thread, "call_002", "fp", "attempt_001"))
        self.assertEqual(await self.store.claim_call(thread, "call_002", "fp", "attempt_002", takeover=True),
                         {"status": "claimed"})
        self.assertTrue(await self.store.reject_call(thread, "call_002", "attempt_002"))
        self.assertFalse(await self.store.finish_call(thread, "call_002", "fp", "attempt_002", {}))
        await self.store.save_result(thread, 7, "session_001", "ASSISTANT_CHAT", {"safe": True})
        self.assertIsNone(await self.store.forget(thread))
        self.assertEqual((await self.store.result(thread, "session_001"))["result"], {"safe": True})
        for awaitable in (self.store.claim_call(self.thread, "call_001", "fp", "attempt_001"),
                          self.store.finish_call(self.thread, "call_001", "fp", "attempt_001", {}),
                          self.store.reject_call(self.thread, "call_001", "attempt_001"),
                          self.store.commit(self.thread, "model", "call_001", "fp", {}),
                          self.store.forget(self.thread)):
            await self.violation(awaitable, "CALL_CONFLICT")

    async def test_corrupt_watermark_and_overflow_refuse_without_reset(self):
        await self.store.forget(self.thread, lease=self.lease)
        for epoch in (True, _CHECKPOINT._MAX_EPOCH):
            async with self.store._transaction():
                await self.store._put_metadata(self.thread, _CHECKPOINT._WATERMARK_KEY,
                                               {"version": 1, "epoch": epoch})
            await self.violation(self.register(), "JOURNAL_UNAVAILABLE")

    async def test_two_savers_share_named_memory_and_sqlite_serializes_claims(self):
        # Local aiosqlite 0.22.1 connect() forwards **kwargs to sqlite3.connect.
        # from_conn_string() has no uri keyword, so use actual driver connections.
        uri = "file:mcp_lifecycle_" + uuid4().hex + "?mode=memory&cache=shared"
        async with aiosqlite.connect(uri, uri=True) as a, aiosqlite.connect(uri, uri=True) as b:
            sa, sb = AsyncSqliteSaver(a), AsyncSqliteSaver(b)
            first, second = _CHECKPOINT.RunStore(sa), _CHECKPOINT.RunStore(sb)
            await first._setup()
            await second._setup()
            lease = await self.register(first)
            journal = self.adapter(lease, self.context, first)
            other = self.adapter(lease, self.context, second)
            outcomes = await asyncio.gather(
                journal.begin(self.identity, self.event()), other.begin(self.identity, self.event()),
                return_exceptions=True)
            self.assertEqual(sum(o is True for o in outcomes), 1)
            self.assertTrue(all(o is True or o is False or isinstance(o, SecurityViolation) for o in outcomes))
            self.assertTrue(all(not isinstance(o, SecurityViolation) or o.code == "JOURNAL_UNAVAILABLE"
                                for o in outcomes))  # Shared-cache SQLITE_LOCKED is fail-closed, not takeover.
            await journal.finish(self.committed(), self.event(status="succeeded"))
            cached = await other.lookup(self.identity)
            self.assertEqual(cached.identity, self.identity)
            self.assertEqual(cached.result["content"], "synthetic safe result")

    async def test_real_claim_cancellation_rolls_back_identity_and_ledger(self):
        original = self.store._write_receipt

        async def cancel_after_insert(*args):
            await original(*args)
            raise asyncio.CancelledError()

        with patch.object(self.store, "_write_receipt", cancel_after_insert):
            with self.assertRaises(asyncio.CancelledError):
                await self.journal.begin(self.identity, self.event())
        self.assertEqual(await self.rows("agent_call_ledger"), [])
        self.assertEqual(len(await self.rows("agent_call_commits")), 2)
        self.assertIsNone(await self.journal.lookup(self.identity))

    async def test_real_corrupt_or_empty_cached_result_is_never_a_dispatch_miss(self):
        await self.complete()
        for raw in ("null", "{}", "not_json"):
            async with self.saver.lock:
                await self.saver.conn.execute(
                    "UPDATE agent_call_ledger SET result_json = ? WHERE thread_id = ? AND call_id = ?",
                    (raw, self.thread, "call_001"))
                await self.saver.conn.commit()
            await self.violation(self.journal.lookup(self.identity), "JOURNAL_UNAVAILABLE")
            await self.violation(self.journal.begin(self.identity, self.event()), "JOURNAL_UNAVAILABLE")
            self.assertEqual((await self.rows("agent_call_ledger"))[0][4], "committed")

    async def test_session_purge_keeps_live_run_and_clears_results_by_selected_epoch(self):
        await self.store.save_result(self.thread, 7, "session_001", "ASSISTANT_CHAT",
                                     {"safe": True}, lease=self.lease)
        self.assertEqual(await self.store.purge_session(7, "session_001", keep={self.thread}), 0)
        self.assertIsNotNone(await self.store.get(self.thread))
        self.assertIsNone(await self.store.result(self.thread, "session_001"))
        self.assertIsNone(await self.journal.lookup(self.identity))
        self.assertEqual(await self.store.purge_session(7, "session_001", keep=set()), 1)
        self.assertIsNone(await self.store.get(self.thread))
        new_lease = await self.register()
        self.assertEqual(new_lease.epoch, self.lease.epoch + 1)

    async def test_run_id_equal_to_private_key_does_not_collide_with_reserved_kind(self):
        context = dataclasses.replace(self.context, run_id="active")
        lease = await self.register(context=context)
        identity = dataclasses.replace(self.identity_for(context), call_id="watermark")
        journal = self.adapter(lease, context)
        self.assertTrue(await journal.begin(identity, self.event(identity)))
        async with self.store._transaction():
            watermark, active = await self.store._lifecycle(lease.thread_id)
        self.assertEqual(watermark["epoch"], lease.epoch)
        self.assertEqual(active["state"], "active")

    async def test_missing_claim_receipt_is_corrupt_not_an_absent_reexecution(self):
        self.assertTrue(await self.journal.begin(self.identity, self.event()))
        async with self.saver.lock:
            await self.saver.conn.execute(
                "DELETE FROM agent_call_commits WHERE thread_id = ? AND kind = ?",
                (self.thread, _CHECKPOINT._CLAIM_KIND))
            await self.saver.conn.commit()
        await self.violation(self.journal.lookup(self.identity), "JOURNAL_UNAVAILABLE")
        await self.violation(self.journal.begin(self.identity, self.event()), "JOURNAL_UNAVAILABLE")
        self.assertEqual((await self.rows("agent_call_ledger"))[0][4:], ("claimed", None))

    async def test_legacy_forget_cleans_unindexed_receipts_and_keeps_none_return(self):
        thread = _CHECKPOINT.thread_id_for(7, "run_unindexed_001")
        await self.store.commit(thread, "model", "call_001", "fp", {"safe": True})
        await self.store.claim_call(thread, "call_001", "fp", "attempt_001")
        self.assertIsNone(await self.store.forget(thread))
        self.assertEqual([r for r in await self.rows("agent_call_ledger") if r[0] == thread], [])
        retained = [r for r in await self.rows("agent_call_commits") if r[0] == thread]
        self.assertEqual(len(retained), 1)
        self.assertEqual(retained[0][1:3], (_CHECKPOINT._LIFECYCLE_KIND, _CHECKPOINT._WATERMARK_KEY))

    async def test_two_connection_cleanup_has_one_winner_and_cannot_delete_new_epoch(self):
        uri = "file:mcp_cleanup_" + uuid4().hex + "?mode=memory&cache=shared"
        async with aiosqlite.connect(uri, uri=True) as a, aiosqlite.connect(uri, uri=True) as b:
            sa, sb = AsyncSqliteSaver(a), AsyncSqliteSaver(b)
            self.assertIsNot(sa.lock, sb.lock)
            first, second = _CHECKPOINT.RunStore(sa), _CHECKPOINT.RunStore(sb)
            await first._setup()
            await second._setup()
            lease = await self.register(first)
            entered, release = asyncio.Event(), asyncio.Event()
            original, calls = first._perform_cleanup, []

            async def delayed(ticket):
                calls.append(ticket[0])
                entered.set()
                await release.wait()
                return await original(ticket)

            with patch.object(first, "_perform_cleanup", delayed):
                winner = asyncio.create_task(first.forget(lease.thread_id, lease=lease))
                await entered.wait()
                try:
                    self.assertFalse(await second.forget(lease.thread_id, lease=lease))
                    await self.violation(self.register(second), "CALL_CONFLICT")
                finally:
                    release.set()
                self.assertTrue(await winner)
            self.assertEqual(calls, [lease.thread_id])
            new_lease = await self.register(second)
            await self.violation(first.forget(lease.thread_id, lease=lease), "CALL_CONFLICT")
            self.assertEqual(new_lease.epoch, lease.epoch + 1)
            self.assertIsNotNone(await second.get(lease.thread_id))

    async def test_cleanup_second_sql_failure_blocks_same_connection_committer(self):
        await self.seed_graph_rows()
        before = await self.graph_rows()
        await self.abort_cleanup_writes()
        first_done, allow_second = asyncio.Event(), asyncio.Event()
        rollback_entered, allow_rollback = asyncio.Event(), asyncio.Event()
        writer_started, writer_acquired = asyncio.Event(), asyncio.Event()
        original_execute, original_rollback = self.saver.conn.execute, self.saver.conn.rollback

        async def first_deleted():
            first_done.set()
            await allow_second.wait()

        async def delayed_rollback():
            rollback_entered.set()
            await allow_rollback.wait()
            await original_rollback()

        with patch.object(self.saver.conn, "execute", self.observe_first_delete(original_execute, first_deleted)), \
                patch.object(self.saver.conn, "rollback", delayed_rollback):
            cleanup = asyncio.create_task(self.store.forget(self.thread, lease=self.lease))
            writer = None
            try:
                await first_done.wait()
                writer = asyncio.create_task(self.independent_committer(writer_started, writer_acquired))
                await writer_started.wait()
                await asyncio.sleep(0)
                self.assertTrue(self.saver.lock.locked())
                self.assertFalse(writer_acquired.is_set())
                allow_second.set()  # The REAL writes DELETE now raises SQLite ABORT.
                await rollback_entered.wait()
                self.assertFalse(writer_acquired.is_set())
                self.assertFalse(cleanup.done())
            finally:
                allow_second.set()
                allow_rollback.set()
                await asyncio.gather(cleanup, *(() if writer is None else (writer,)), return_exceptions=True)
            await self.violation(cleanup, "JOURNAL_UNAVAILABLE")
            self.assertEqual(await writer, 2)  # Its real commit cannot carry half a deletion.
        self.assertEqual(await self.graph_rows(), before)
        self.assertEqual((await self.store.result("u7:run_independent_writer", "session_001"))["result"],
                         {"independent": True})
        async with self.store._transaction():
            watermark, active = await self.store._lifecycle(self.thread)
        self.assertEqual(watermark["epoch"], self.lease.epoch)
        self.assertEqual(active["state"], "closing")

    async def test_cleanup_rollback_waits_through_second_cancel(self):
        await self.seed_graph_rows()
        before = await self.graph_rows()
        first_done, hold_delete = asyncio.Event(), asyncio.Event()
        rollback_entered, allow_rollback, rollback_finished = asyncio.Event(), asyncio.Event(), asyncio.Event()
        writer_started, writer_acquired = asyncio.Event(), asyncio.Event()
        original_execute, original_rollback = self.saver.conn.execute, self.saver.conn.rollback

        async def first_deleted():
            first_done.set()
            await hold_delete.wait()

        async def delayed_rollback():
            rollback_entered.set()
            await allow_rollback.wait()
            await original_rollback()
            rollback_finished.set()

        with patch.object(self.saver.conn, "execute", self.observe_first_delete(original_execute, first_deleted)), \
                patch.object(self.saver.conn, "rollback", delayed_rollback):
            cleanup = asyncio.create_task(self.store.forget(self.thread, lease=self.lease))
            writer = None
            try:
                await first_done.wait()  # Real checkpoints are currently deleted in the transaction.
                cleanup.cancel()
                await rollback_entered.wait()
                writer = asyncio.create_task(self.independent_committer(writer_started, writer_acquired))
                await writer_started.wait()
                cleanup.cancel()  # A second cancel interrupts the rollback waiter, not rollback itself.
                await asyncio.sleep(0)
                await asyncio.sleep(0)
                self.assertTrue(self.saver.lock.locked())
                self.assertFalse(rollback_finished.is_set())
                self.assertFalse(writer_acquired.is_set())
                self.assertFalse(cleanup.done())
            finally:
                hold_delete.set()
                allow_rollback.set()
                await asyncio.gather(cleanup, *(() if writer is None else (writer,)), return_exceptions=True)
            with self.assertRaises(asyncio.CancelledError):
                await cleanup
            self.assertTrue(rollback_finished.is_set())
            self.assertEqual(await writer, 2)
        self.assertEqual(await self.graph_rows(), before)
        async with self.store._transaction():
            watermark, active = await self.store._lifecycle(self.thread)
        self.assertEqual(watermark["epoch"], self.lease.epoch)
        self.assertEqual(active["state"], "closing")
        self.assertFalse(await self.store.forget(self.thread, lease=self.lease))

    async def test_sql_failure_then_cancel_in_cleanup_rollback_keeps_cancel_signal(self):
        await self.seed_graph_rows()
        before = await self.graph_rows()
        await self.abort_cleanup_writes()
        entered, release = asyncio.Event(), asyncio.Event()
        original = self.saver.conn.rollback

        async def delayed_rollback():
            entered.set()
            await release.wait()
            await original()

        with patch.object(self.saver.conn, "rollback", delayed_rollback):
            cleanup = asyncio.create_task(self.store.forget(self.thread, lease=self.lease))
            try:
                await entered.wait()  # Second real DELETE has already failed.
                cleanup.cancel()
                await asyncio.sleep(0)
                self.assertTrue(self.saver.lock.locked())
                self.assertFalse(cleanup.done())
            finally:
                release.set()
                await asyncio.gather(cleanup, return_exceptions=True)
            with self.assertRaises(asyncio.CancelledError):
                await cleanup
        self.assertEqual(await self.graph_rows(), before)

    async def test_cleanup_requires_existing_ready_tables_without_setup(self):
        await self.seed_graph_rows()
        before = await self.graph_rows()
        ticket = await self.store._begin_cleanup(self.thread, lease=self.lease)
        with patch.object(self.saver, "is_setup", False), \
                patch.object(self.saver, "setup", side_effect=AssertionError("No automatic setup")) as setup:
            await self.violation(self.store._perform_cleanup(ticket), "JOURNAL_UNAVAILABLE")
            setup.assert_not_called()
        self.assertEqual(await self.graph_rows(), before)
        # Isolated fixture-only missing schema, not a production migration.
        async with self.saver.lock:
            await self.saver.conn.execute("DROP TABLE writes")
            await self.saver.conn.commit()
        with patch.object(self.saver, "setup", side_effect=AssertionError("No schema repair")) as setup:
            await self.violation(self.store._perform_cleanup(ticket), "JOURNAL_UNAVAILABLE")
            setup.assert_not_called()
        async with self.saver.lock:
            cursor = await self.saver.conn.execute(
                "SELECT thread_id, checkpoint_ns, checkpoint_id FROM checkpoints "
                "ORDER BY thread_id, checkpoint_ns, checkpoint_id")
            self.assertEqual(await cursor.fetchall(), before[0])
        async with self.store._transaction():
            watermark, active = await self.store._lifecycle(self.thread)
        self.assertEqual(watermark["epoch"], self.lease.epoch)
        self.assertEqual(active["state"], "closing")

    async def test_failed_cleanup_rollback_safely_closes_the_same_connection(self):
        uri = "file:mcp_cleanup_close_" + uuid4().hex + "?mode=memory&cache=shared"
        async with aiosqlite.connect(uri, uri=True) as a, aiosqlite.connect(uri, uri=True) as b:
            sa, sb = AsyncSqliteSaver(a), AsyncSqliteSaver(b)
            first, second = _CHECKPOINT.RunStore(sa), _CHECKPOINT.RunStore(sb)
            await first._setup()
            await second._setup()
            lease = await self.register(first)
            await self.seed_graph_rows(sa)
            before = await self.graph_rows(sb)
            await self.abort_cleanup_writes(sa)
            original_close, closes = a.close, []

            async def fail_rollback():
                raise RuntimeError(_SECRET)

            async def close_real_connection():
                await original_close()
                closes.append(True)

            with patch.object(a, "rollback", fail_rollback), patch.object(a, "close", close_real_connection):
                await self.violation(first.forget(lease.thread_id, lease=lease), "JOURNAL_UNAVAILABLE")
            self.assertEqual(closes, [True])
            with self.assertRaises(ValueError):
                await a.commit()  # Closed proxy cannot commit an abandoned partial deletion.
            self.assertEqual(await self.graph_rows(sb), before)  # Real close rolled back SQLite.
            async with second._transaction():
                watermark, active = await second._lifecycle(lease.thread_id)
            self.assertEqual(watermark["epoch"], lease.epoch)
            self.assertEqual(active["state"], "closing")
            await self.violation(self.register(second), "CALL_CONFLICT")


if __name__ == "__main__":
    unittest.main()
