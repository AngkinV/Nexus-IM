"""Future temporary-SQLite and explicit fake lifecycle callbacks; source-only."""
from __future__ import annotations

import asyncio
import contextlib
import dataclasses
import json
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

import httpx
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

from app.checkpoint import ModelLifecycleError, RunStore, thread_id_for
from app.llm.base import LLMChunk, LLMUsage, ProviderModelClosure, model_ack
from app.orchestrator import _MeteredClient, _call_stats
from app import scope as scope_module
from app.scope import ScopedModel
from test_workbench_step_owner import RUN_ID, ATTEMPT_ID, fake_scope, fake_snapshot


class FakeLifecycleClient:
    signals_dispatch = True
    signals_model_lifecycle = True

    def __init__(self, *, acknowledge=True, cleanup=True, duplicate=False, cleanup_failed=False):
        self.acknowledge = acknowledge
        self.cleanup = cleanup
        self.duplicate = duplicate
        self.cleanup_failed = cleanup_failed
        self.received_kwargs = None

    async def complete(self, messages, **kwargs):
        self.received_kwargs = kwargs
        await kwargs["on_dispatch"]()
        if self.acknowledge and kwargs.get("on_provider_ack") is not None:
            ack = model_ack("fake-sdk", httpx.Response(200, headers={"x-request-id": "fake-sdk-id"}), accepted=True)
            await kwargs["on_provider_ack"](ack)
            if self.duplicate:
                await kwargs["on_provider_ack"](ack)
        if self.cleanup and kwargs.get("on_transport_close") is not None:
            closure = ProviderModelClosure(None if self.cleanup_failed else True, True, self.cleanup_failed)
            await kwargs["on_transport_close"](closure)
            if self.duplicate:
                await kwargs["on_transport_close"](closure)
        yield LLMChunk(kind="usage", usage=LLMUsage(9, 3, 12))
        yield LLMChunk(kind="finish", finish_reason="stop")


class OldDispatchClient:
    signals_dispatch = True

    async def complete(self, messages, *, tools, max_tokens, timeout_sec, on_dispatch):
        await on_dispatch()
        yield LLMChunk(kind="finish", finish_reason="stop")


class ModelLifecycleTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.directory = tempfile.TemporaryDirectory(prefix="model-lifecycle-test-")
        self.addCleanup(self.directory.cleanup)
        self.database = str(Path(self.directory.name) / "lifecycle.sqlite")
        self.run_id = "c" * 32
        self.attempt = "d" * 32
        self.thread = thread_id_for(7, self.run_id)

    @contextlib.asynccontextmanager
    async def store(self):
        async with AsyncSqliteSaver.from_conn_string(self.database) as saver:
            store = RunStore(saver)
            await store._setup()
            yield store

    async def register(self, store):
        self.assertTrue(await store.register(self.thread, self.run_id, 7, "fake-step-session", "CHAT_SUMMARY"))
        return await store.bind_model_runtime(self.thread, self.attempt)

    @staticmethod
    def policy():
        return {"calls": 8, "output": 64, "context": 4096, "deadline": time.time() + 60}

    async def test_production_metered_class_persists_without_double_budget_or_usage(self):
        async with self.store() as store:
            owner = await self.register(store)
            await store.claim_call(self.thread, "old-tool", "old-fingerprint", self.attempt)
            before = await store.call_state(self.thread, "old-tool", "old-fingerprint", self.attempt)
            stats = await _call_stats(store, self.thread)
            client = FakeLifecycleClient(duplicate=True)
            metered = _MeteredClient(client, store, self.thread, stats, policy=self.policy(),
                attempt_id=self.attempt, lifecycle_owner=owner)
            chunks = [chunk async for chunk in metered.complete([{"role": "user", "content": "fake input"}], tools=[])]
            receipt = await store.model_lifecycle(owner, "1")
            self.assertEqual(receipt.state, "closed")
            self.assertEqual(receipt.response_state, "accepted")
            self.assertEqual(receipt.transport_state, "closed")
            self.assertIsNotNone(receipt.send_entered_at_ms)
            self.assertIsNotNone(receipt.ended_at_ms)
            self.assertEqual(stats, {"modelCalls": 1, "reportedCalls": 1, "inputTokens": 9, "outputTokens": 3})
            self.assertEqual(await _call_stats(store, self.thread), stats)
            self.assertEqual(await store.receipt_count(self.thread, "model_attempt"), 1)
            self.assertEqual(await store.receipt_count(self.thread, "model_usage"), 1)
            self.assertEqual(await store.call_state(self.thread, "old-tool", "old-fingerprint", self.attempt), before)
            self.assertEqual(chunks[-1].finish_reason, "stop")
            self.assertNotIn("messages", json.dumps(dataclasses.asdict(receipt)))
            self.assertNotIn("inputVerificationId", dataclasses.asdict(receipt))
            self.assertEqual(receipt.version, 5)

    async def test_reopen_preserves_physical_identity_ack_and_actual_cleanup(self):
        async with self.store() as store:
            owner = await self.register(store)
            await store.claim_model_lifecycle(owner, "1", "actual-runtime-fingerprint")
            await store.record_model_send_entry(owner, "1", "actual-runtime-fingerprint")
            ack = model_ack("fake-sdk", httpx.Response(200, headers={"request-id": "fake-closed-id"}), accepted=True)
            await store.record_provider_model_ack(owner, "1", "actual-runtime-fingerprint", ack)
            await store.record_model_transport_close(owner, "1", "actual-runtime-fingerprint", ProviderModelClosure(True, True, False))
            original = await store.finish_model_lifecycle(owner, "1", "actual-runtime-fingerprint")
        async with self.store() as reopened:
            same_owner = await reopened.bind_model_runtime(self.thread, self.attempt)
            self.assertEqual(same_owner, owner)
            self.assertEqual(await reopened.model_lifecycle(same_owner, "1"), original)

    async def test_finished_outcome_retains_only_exact_owned_model_receipt(self):
        async with self.store() as store:
            owner = await self.register(store)
            await store.claim_model_lifecycle(owner, "1", "fingerprint")
            original = await store.finish_model_lifecycle(owner, "1", "fingerprint")
            await store.saver.conn.execute("INSERT INTO agent_run_results VALUES(?,?,?,?,?,?)",
                (self.thread, owner.actor_user_id, owner.session_id, "CHAT_SUMMARY", "{}", int(time.time())))
            await store.saver.conn.execute("DELETE FROM agent_runs WHERE thread_id=?", (self.thread,))
            await store.saver.conn.commit()
            self.assertEqual(await store.model_lifecycle(owner, "1"), original)
            with self.assertRaisesRegex(ModelLifecycleError, "model_run_not_live"):
                await store.record_provider_model_ack(owner, "1", "fingerprint", model_ack("fake-sdk", None, accepted=True))
            await store.saver.conn.execute("UPDATE agent_run_results SET actor_user_id=? WHERE thread_id=?", (8, self.thread))
            await store.saver.conn.commit()
            with self.assertRaisesRegex(ModelLifecycleError, "model_run_not_live"):
                await store.model_lifecycle(owner, "1")

    async def test_claim_send_ack_and_cleanup_are_separate_idempotent_cas_events(self):
        async with self.store() as store:
            owner = await self.register(store)
            claimed = await store.claim_model_lifecycle(owner, "1", "fingerprint")
            self.assertEqual((claimed.state, claimed.response_state, claimed.transport_state), ("claimed", "unknown", "unknown"))
            self.assertEqual(await store.claim_model_lifecycle(owner, "1", "fingerprint"), claimed)
            entered = await store.record_model_send_entry(owner, "1", "fingerprint")
            self.assertIsNone(entered.ack)
            self.assertIsNone(entered.closure)
            self.assertEqual(await store.record_model_send_entry(owner, "1", "fingerprint"), entered)
            ack = model_ack("fake-sdk", None, accepted=True)
            observed = await store.record_provider_model_ack(owner, "1", "fingerprint", ack)
            self.assertIsNone(observed.ack.http_status)
            self.assertIsNone(observed.ack.request_id)
            self.assertEqual(await store.record_provider_model_ack(owner, "1", "fingerprint", ack), observed)
            with self.assertRaisesRegex(ModelLifecycleError, "model_ack_conflict"):
                await store.record_provider_model_ack(owner, "1", "fingerprint",
                    dataclasses.replace(ack, request_id="different-observation"))
            closure = ProviderModelClosure(True, True, False)
            closed = await store.record_model_transport_close(owner, "1", "fingerprint", closure)
            self.assertEqual(await store.record_model_transport_close(owner, "1", "fingerprint", closure), closed)
            with self.assertRaisesRegex(ModelLifecycleError, "model_cleanup_conflict"):
                await store.record_model_transport_close(owner, "1", "fingerprint", ProviderModelClosure(None, True, True))

    async def test_end_or_finish_chunk_without_ack_and_cleanup_never_means_absent(self):
        async with self.store() as store:
            owner = await self.register(store)
            await store.claim_model_lifecycle(owner, "old-claim", "fingerprint")
            ended = await store.finish_model_lifecycle(owner, "old-claim", "fingerprint")
            self.assertEqual((ended.state, ended.response_state, ended.transport_state), ("unknown", "unknown", "unknown"))
            with self.assertRaisesRegex(ModelLifecycleError, "model_call_already_entered"):
                await store.claim_model_lifecycle(owner, "old-claim", "fingerprint")
            stats = await _call_stats(store, self.thread)
            metered = _MeteredClient(FakeLifecycleClient(acknowledge=False, cleanup=False), store, self.thread, stats,
                policy=self.policy(), attempt_id=self.attempt, lifecycle_owner=owner)
            [chunk async for chunk in metered.complete([], tools=[])]
            self.assertEqual((await store.model_lifecycle(owner, "1")).state, "unknown")
            self.assertIsNone(await store.model_lifecycle(owner, "not-provided"))

    async def test_cleanup_failure_and_http_rejection_are_not_success_or_new_call_approval(self):
        async with self.store() as store:
            owner = await self.register(store)
            await store.claim_model_lifecycle(owner, "reject", "fingerprint")
            await store.record_model_send_entry(owner, "reject", "fingerprint")
            rejected = model_ack("fake-sdk", httpx.Response(403), accepted=False)
            await store.record_provider_model_ack(owner, "reject", "fingerprint", rejected)
            receipt = await store.finish_model_lifecycle(owner, "reject", "fingerprint")
            self.assertEqual(receipt.state, "rejected")
            self.assertEqual(receipt.transport_state, "unknown")
            metered = _MeteredClient(FakeLifecycleClient(cleanup_failed=True), store, self.thread, await _call_stats(store, self.thread),
                policy=self.policy(), attempt_id=self.attempt, lifecycle_owner=owner)
            [chunk async for chunk in metered.complete([], tools=[])]
            receipt = await store.model_lifecycle(owner, "1")
            self.assertEqual(receipt.state, "unknown")
            self.assertTrue(receipt.closure.cleanup_failed)
            self.assertNotIn("newCallApproval", dataclasses.asdict(receipt))

    async def test_cross_attempt_and_foreign_store_owner_cannot_overwrite_receipt(self):
        async with self.store() as store:
            old = await self.register(store)
            await store.claim_model_lifecycle(old, "1", "fingerprint")
            await store.record_model_send_entry(old, "1", "fingerprint")
            current = await store.bind_model_runtime(self.thread, "e" * 32)
            with self.assertRaisesRegex(ModelLifecycleError, "model_runtime_owner_retired"):
                await store.record_provider_model_ack(old, "1", "fingerprint", model_ack("fake-sdk", None, accepted=True))
            with self.assertRaisesRegex(ModelLifecycleError, "model_runtime_owner_retired"):
                await store.claim_model_lifecycle(dataclasses.replace(current, store_id="fake-foreign-store"), "2", "fingerprint")
            with self.assertRaisesRegex(ModelLifecycleError, "model_lifecycle_identity_conflict"):
                await store.claim_model_lifecycle(current, "1", "fingerprint")
            cursor = await store.saver.conn.execute("SELECT attempt_id,ack_json FROM agent_model_lifecycle WHERE call_id=?", ("1",))
            self.assertEqual(await cursor.fetchone(), (old.current_attempt_id, None))
            self.assertIsNone((await store.get(self.thread)).attempt_id)

    async def test_workbench_producer_and_resume_attempt_stay_independent(self):
        async with self.store() as store:
            scope = fake_scope()
            now = int(time.time() * 1000)
            await store.register_workbench_route(7, "fake-step-session", RUN_ID, "fake-invoke-trace", scope,
                nonce="explicit-fake-nonce", request_raw_sha256="a" * 64, request_valid_until_ms=now + 300000,
                nonce_expires_at_ms=now + 600000)
            thread = thread_id_for(7, RUN_ID)
            self.assertTrue(await store.register(thread, RUN_ID, 7, "fake-step-session", "CHAT_SUMMARY", workbench_snapshot=fake_snapshot(scope)))
            original = await store.get(thread)
            owner = await store.bind_model_runtime(thread, ATTEMPT_ID)
            await store.start_workbench_attempt(thread, "fake-step-session", "e" * 32)
            current = await store.bind_model_runtime(thread, "e" * 32)
            self.assertEqual(current.producer_attempt_id, owner.producer_attempt_id)
            self.assertNotEqual(current.current_attempt_id, current.producer_attempt_id)
            self.assertEqual((await store.get(thread)).snapshot_json, original.snapshot_json)
            with self.assertRaisesRegex(ModelLifecycleError, "model_attempt_retired"):
                await store.bind_model_runtime(thread, ATTEMPT_ID)

    async def test_old_clients_and_constructor_receive_no_new_unsupported_kwargs(self):
        async with self.store() as store:
            owner = await self.register(store)
            stats = await _call_stats(store, self.thread)
            old = _MeteredClient(OldDispatchClient(), store, self.thread, stats, policy=self.policy(),
                attempt_id=self.attempt, lifecycle_owner=owner)
            [chunk async for chunk in old.complete([], tools=[])]
            self.assertIsNone(await store.model_lifecycle(owner, "1"))
            client = FakeLifecycleClient()
            compatible = _MeteredClient(client, store, self.thread, stats, policy=self.policy())
            [chunk async for chunk in compatible.complete([], tools=[])]
            self.assertNotIn("on_provider_ack", client.received_kwargs)
            self.assertNotIn("on_transport_close", client.received_kwargs)
            self.assertIsNone(await store.model_lifecycle(owner, "2"))

    async def test_scoped_model_forwards_owned_callbacks_and_checks_grant_twice(self):
        async with self.store() as store:
            owner = await self.register(store)
            scope = fake_scope(run_id=self.run_id)
            validations = []

            async def fake_validate(current):
                self.assertEqual(current, scope)
                validations.append(current)
                return current

            real_fixture = FakeLifecycleClient()
            scoped = ScopedModel(real_fixture, scope)
            scoped.signals_dispatch = real_fixture.signals_dispatch
            scoped.signals_model_lifecycle = real_fixture.signals_model_lifecycle
            metered = _MeteredClient(scoped, store, self.thread, await _call_stats(store, self.thread),
                policy=self.policy(), attempt_id=self.attempt, lifecycle_owner=owner)
            with patch.object(scope_module.ScopeClient, "validate", side_effect=fake_validate):
                [chunk async for chunk in metered.complete([], tools=[])]
            self.assertEqual(len(validations), 2)
            self.assertEqual((await store.model_lifecycle(owner, "1")).state, "closed")

    async def test_truthy_mock_capability_is_not_a_lifecycle_capability(self):
        class TruthyCapabilityClient(OldDispatchClient):
            signals_model_lifecycle = object()

        async with self.store() as store:
            owner = await self.register(store)
            metered = _MeteredClient(TruthyCapabilityClient(), store, self.thread, await _call_stats(store, self.thread),
                policy=self.policy(), attempt_id=self.attempt, lifecycle_owner=owner)
            [chunk async for chunk in metered.complete([], tools=[])]
            self.assertIsNone(await store.model_lifecycle(owner, "1"))

    async def test_current_run_account_change_refuses_late_callback(self):
        async with self.store() as store:
            owner = await self.register(store)
            await store.claim_model_lifecycle(owner, "1", "fingerprint")
            await store.record_model_send_entry(owner, "1", "fingerprint")
            await store.saver.conn.execute("UPDATE agent_runs SET actor_user_id=? WHERE thread_id=?", (8, self.thread))
            await store.saver.conn.commit()
            with self.assertRaisesRegex(ModelLifecycleError, "model_run_not_live"):
                await store.record_provider_model_ack(owner, "1", "fingerprint", model_ack("fake-sdk", None, accepted=True))
            with self.assertRaisesRegex(ModelLifecycleError, "model_run_not_live"):
                await store.model_lifecycle(owner, "1")

    async def test_legacy_optional_input_gate_preserves_sdk_kwargs_and_single_usage_owner(self):
        async with self.store() as store:
            owner = await self.register(store)
            client = FakeLifecycleClient()
            stats = await _call_stats(store, self.thread)
            metered = _MeteredClient(client, store, self.thread, stats, policy=self.policy(),
                attempt_id=self.attempt, lifecycle_owner=owner)
            _ = [chunk async for chunk in metered.complete([{"role": "user", "content": "legacy input"}], tools=[])]
            self.assertNotIn("_workbench_input", client.received_kwargs)
            self.assertEqual(stats["modelCalls"], 1)
            self.assertEqual(stats["reportedCalls"], 1)
            cursor = await store.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_input_model_call")
            self.assertEqual((await cursor.fetchone())[0], 0)

    async def test_workbench_transport_only_lifecycle_is_not_a_wbi1_or_model_permission(self):
        from test_workbench_input_lifecycle import WorkbenchInputFixture

        async with WorkbenchInputFixture() as fixture:
            await fixture.store.claim_model_lifecycle(fixture.runtime_owner, "unbound", "unbound-fingerprint")
            await fixture.store.record_model_send_entry(fixture.runtime_owner, "unbound", "unbound-fingerprint")
            await fixture.store.record_provider_model_ack(fixture.runtime_owner, "unbound", "unbound-fingerprint",
                model_ack("explicit-fake-sdk", None, accepted=True))
            await fixture.store.record_model_transport_close(fixture.runtime_owner, "unbound", "unbound-fingerprint",
                ProviderModelClosure(True, True, False))
            await fixture.store.finish_model_lifecycle(fixture.runtime_owner, "unbound", "unbound-fingerprint")
            closed = await fixture.store.closed_workbench_input_evidence(fixture.transport, fixture.context, "no-owned-input")
            self.assertEqual(closed, "not_provided")
            client = FakeLifecycleClient()
            metered = _MeteredClient(client, fixture.store, fixture.thread, fixture.stats,
                policy=self.policy(), attempt_id=ATTEMPT_ID, lifecycle_owner=fixture.runtime_owner)
            with self.assertRaisesRegex(ModelLifecycleError, "workbench_model_input_not_provided"):
                _ = [chunk async for chunk in metered.complete([{"role": "user", "content": "no original I"}], tools=[])]
            self.assertIsNone(client.received_kwargs)
            self.assertEqual(fixture.stats["modelCalls"], 0)

    async def test_forged_prepared_binding_and_late_attempt_callback_cannot_replace_original_input(self):
        from test_workbench_input_lifecycle import WorkbenchInputFixture

        async with WorkbenchInputFixture() as fixture:
            owned_input = (await fixture.verify())[3].owned_input
            metered, modules, sdk = fixture.model()
            with self.assertRaisesRegex(ModelLifecycleError, "workbench_prepared_model_input_changed"):
                await fixture.collect(metered, modules, dataclasses.replace(owned_input, fingerprint="0" * 64))
            await fixture.collect(metered, modules, owned_input)
            original_owner = fixture.runtime_owner
            await fixture.store.start_workbench_attempt(fixture.thread, "fake-step-session", "e" * 32)
            await fixture.store.bind_model_runtime(fixture.thread, "e" * 32)
            with self.assertRaisesRegex(ModelLifecycleError, "model_runtime_owner_retired"):
                await fixture.store.record_provider_model_ack(original_owner, "1", owned_input.fingerprint,
                    model_ack("explicit-fake-sdk", None, accepted=True), workbench_input=owned_input)
            cursor = await fixture.saver.conn.execute("SELECT record_json FROM agent_workbench_owned_input WHERE binding_id=?",
                (owned_input.binding_id,))
            self.assertEqual((await cursor.fetchone())[0], owned_input.record_json)

    async def test_unregistered_run_and_unclaimed_ack_are_precise_refusals(self):
        async with self.store() as store:
            with self.assertRaisesRegex(ModelLifecycleError, "model_run_not_live"):
                await store.bind_model_runtime(self.thread, self.attempt)
            owner = await self.register(store)
            with self.assertRaisesRegex(ModelLifecycleError, "model_call_not_claimed"):
                await store.record_provider_model_ack(owner, "not-provided", "fingerprint", model_ack("fake-sdk", None, accepted=True))
            await store.claim_model_lifecycle(owner, "1", "fingerprint")
            with self.assertRaisesRegex(ModelLifecycleError, "model_send_entry_not_provided"):
                await store.record_provider_model_ack(owner, "1", "fingerprint", model_ack("fake-sdk", None, accepted=True))
