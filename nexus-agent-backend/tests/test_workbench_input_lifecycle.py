"""Signed fake Java and SDK vectors with future temporary SQLite fixtures."""
from __future__ import annotations

import asyncio
import base64
import contextlib
import copy
import dataclasses
import hashlib
import hmac
import json
import tempfile
import time
import unittest
import uuid
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch
from urllib.parse import urlsplit

from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

from app.checkpoint import ModelLifecycleError, RunStore, WorkbenchRegistryError, WorkbenchStepQuery, thread_id_for
from app.efficiency import workbench_source_evidence as evidence
from app.efficiency import workbench_transport as transport_module
from app.efficiency.jcs import jcs_bytes, jcs_sha256
from app.efficiency.results import BudgetLimited
from app.efficiency.workbench_budget import fixed_frame_digest, semantic_budget_hash
from app.efficiency.workbench_transport import WorkbenchInputOwner, WorkbenchResponse, WorkbenchTransport, WorkbenchTransportError
from app.mcp_tools import ToolExecutor
from app.llm.base import LLMChunk, LLMToolCall, ProviderModelAck
from app.llm.gemini_client import _to_gemini
from app.orchestrator import _MeteredClient, _call_stats
from app.subagents.contracts import NotReady
from app.subagents.owner_adapters import WorkbenchSourceAdapter
import test_provider_model_ack as provider_fixtures
from test_workbench_source_evidence import ack_payload, binding, ingredients, message, page_payload, raw_binding
from test_workbench_step_owner import ATTEMPT_ID, FAKE_SECRET, FAKE_TOKEN, NOW_MS, RUN_ID, FakeHeaders, SignedFakeJava, fake_scope, fake_snapshot


class FixtureToolExecutor(ToolExecutor):
    def __init__(self, transport, context):
        self._workbench_transport, self._workbench_context = transport, context

    async def schemas(self):
        caller = self._workbench_context.caller_request
        await self._workbench_transport.revalidate_caller(self._workbench_context,
            actor_user_id=caller["actorUserId"], trace_id=caller["traceId"])
        return [{"type": "function", "function": {"name": name, "description": "Explicit fake catalog schema",
            "parameters": {"type": "object", "properties": {}, "additionalProperties": False}}}
            for name in ("get_chat_coverage", "get_chat_history_page", "get_chat_message_part")]


class InputFixtureJava(SignedFakeJava):
    def __init__(self, parent_scope, material, owned, *, provider="openai"):
        super().__init__(parent_scope)
        self.provider = provider
        self.caller["scope"] = fake_scope(chat_ids=(12,)).model_dump(mode="json")
        self.material, self.owned = material, owned
        self.verification_id = "explicit-fake-iv-1"
        self.receipt_changes = {}
        self.completion_evidence = None

    def role_body(self):
        body = super().role_body()
        body["roleRuntime"][0].update({"profileId": "11", "profileVersion": "3",
            "promptText": self.owned.prompt_text, "promptSha256": hashlib.sha256(self.owned.prompt_text.encode()).hexdigest(),
            "skills": list(self.owned.skills), "skillsHash": jcs_sha256(list(self.owned.skills)),
            "providerId": 50, "providerAdapter": self.provider, "model": "fake-model",
            "modelSettings": dict(self.owned.model_settings), "modelSettingsHash": self.owned.model_settings_hash,
            "toolSchemaHash": self.owned.tool_schema_hash, "actualOutputLimit": self.owned.actual_output_limit})
        return body

    def signed_response(self, path, request_nonce, request_raw, body, *, role=False, status=200):
        request = json.loads(request_raw)
        raw = jcs_bytes(body)
        timestamp, nonce = str(int(time.time() * 1000)), uuid.uuid4().hex
        audience = ("workbench-role-runtime" if role else
            "workbench-input-verification" if path.endswith("/summary-input/verify") else "workbench-source-receipt")
        prefix = "x-workbench-role-" if role else "x-workbench-metadata-"
        bundle = base64.b64encode(jcs_bytes([{"nodeId": self.caller["nodeId"], "providerId": 50,
            "provider": self.provider, "baseUrl": None, "model": "fake-model", "apiKey": "fixture-private-key"}])).decode() if role else ""
        signed = ["WB2R" if role else "WBSR1", str(status), path, request_nonce,
            hashlib.sha256(request_raw).hexdigest(), timestamp, nonce, hashlib.sha256(audience.encode()).hexdigest(),
            str(request["actorUserId"]), request["traceId"], hashlib.sha256(raw).hexdigest()]
        if role:
            signed.append(hashlib.sha256(bundle.encode()).hexdigest())
        headers = {prefix + "timestamp": timestamp, prefix + "nonce": nonce, prefix + "audience": audience,
            prefix + "signature": hmac.new(FAKE_SECRET.encode(), ("\n".join(signed) + "\n").encode(), hashlib.sha256).hexdigest()}
        if role:
            headers["x-model-bundle"] = bundle
        return SimpleNamespace(status_code=status, content=raw, headers=FakeHeaders(headers))

    def input_receipt(self, payload):
        proof = self.material.proof
        receipt = {"receiptVersion": 2, "verificationId": self.verification_id,
            **{key: self.caller[key] for key in ("actorUserId", "sessionId", "runId", "attemptId", "agentId", "nodeId", "manifestId")},
            "summaryNodeId": self.route["summaryNodeId"], "unitRouteHash": self.route["unitRouteHash"],
            "unitParentBindingsHash": jcs_sha256(json.loads(self.material.parent_bindings_json)),
            "logicalInputCoverage": self.route["logicalInputCoverage"], "corpusViewId": "fake-corpus",
            "projectionId": "fake-projection", "authorityVersion": self.authority_version,
            "unitKind": self.owned.unit_kind, "stepId": payload["stepContext"]["stepId"],
            "jobStepSeq": payload["stepContext"]["jobStepSeq"], "taskInputHash": self.route["nodeTaskInputHash"],
            "taskParamsHash": jcs_sha256(proof["safeTaskParams"]),
            **{key: proof[key] for key in ("userTaskSha256", "goalAndParamsHash", "systemPromptSha256",
                "pieceInstructionSha256", "toolSchemaHash", "modelSettingsHash", "actualOutputLimit", "modelInputSemanticHash")},
            "inputProofDigest": jcs_sha256(proof),
            "stableSourceRefsCount": len(json.loads(self.material.source_members_json)),
            "stableSourceRefsHash": jcs_sha256(json.loads(self.material.source_members_json)),
            "parentReceiptDigests": [parent["receiptDigest"] for parent in json.loads(self.material.parent_bindings_json)],
            "outputSchemaVersion": "wb-summary-1", "cacheEligible": False, "cacheKey": None,
            "issuedAt": NOW_MS, "expiresAt": NOW_MS + 120000, **self.receipt_changes}
        receipt["receiptSignature"] = hmac.new(FAKE_SECRET.encode(), b"WBI1\n" + jcs_bytes(receipt) + b"\n", hashlib.sha256).hexdigest()
        return receipt

    def respond(self, url, raw, headers):
        path = urlsplit(url).path
        if not path.endswith("/workbench/summary-input/verify"):
            return super().respond(url, raw, headers)
        assert not urlsplit(url).query
        signed = ["WB2", "POST", path, headers["X-Internal-Timestamp"], headers["X-Internal-Nonce"],
            hashlib.sha256(b"workbench").hexdigest(), headers["X-Actor-User-Id"], headers["X-Trace-Id"], hashlib.sha256(raw).hexdigest()]
        assert headers["Authorization"] == "Bearer " + FAKE_TOKEN
        assert hmac.compare_digest(headers["X-Internal-Signature"],
            hmac.new(FAKE_SECRET.encode(), ("\n".join(signed) + "\n").encode(), hashlib.sha256).hexdigest())
        payload = json.loads(raw)
        self.requests.append({"path": path, "payload": payload, "raw": raw})
        if payload["verificationPhase"] == "completion":
            if self.completion_evidence is None:
                return self.signed_response(path, headers["X-Internal-Nonce"], raw,
                    {"error": "explicit fake Java completion producer not installed"}, status=503)
            closed = self.completion_evidence
            assert closed["state"] == "closed_candidate"
            receipt = closed["originalReceipt"]
            assert payload["originalInputVerificationId"] == receipt["verificationId"]
            assert payload["inputSemanticProof"] == self.material.proof
            assert closed["providerAck"]["response_observation"] in {"http_response", "sdk_protocol"}
            assert closed["transportClosure"] == {"stream_closed": True, "connection_closed": True, "cleanup_failed": False}
            assert closed["modelResult"]["endKind"] == "eof"
            assert jcs_sha256(closed["modelResult"]) == closed["modelResultHash"]
            permit = {"permitVersion": 2, "completionVerificationId": "explicit-fake-closed-completion",
                "originalInputVerificationId": receipt["verificationId"],
                "originalInputProofDigest": receipt["inputProofDigest"],
                **{key: receipt[key] for key in ("actorUserId", "sessionId", "runId", "nodeId", "summaryNodeId",
                    "unitRouteHash", "unitParentBindingsHash", "manifestId", "modelInputSemanticHash",
                    "stableSourceRefsCount", "stableSourceRefsHash")},
                "consumerAttemptId": self.caller["attemptId"], "projectionId": self.caller["projectionId"],
                "authorityVersion": self.authority_version, "issuedAt": int(time.time() * 1000),
                "expiresAt": int(time.time() * 1000) + 120000}
            permit["permitSignature"] = hmac.new(FAKE_SECRET.encode(), b"WBCV1\n" + jcs_bytes(permit) + b"\n", hashlib.sha256).hexdigest()
            return self.signed_response(path, headers["X-Internal-Nonce"], raw,
                {"verificationPhase": "completion", "receipt": None, "completionPermit": permit})
        assert all(payload[key] == value for key, value in self.material.verification_fields().items())
        return self.signed_response(path, headers["X-Internal-Nonce"], raw,
            {"verificationPhase": "dispatch", "receipt": self.input_receipt(payload), "completionPermit": None})


class WorkbenchInputFixture:
    def __init__(self, *, provider="openai"):
        self.provider = provider
        self.now_ms = NOW_MS
        self.stack = contextlib.AsyncExitStack()
        self.directory = tempfile.TemporaryDirectory(prefix="workbench-input-lifecycle-")
        self.database = str(Path(self.directory.name) / "input.sqlite")
        self.parent_scope = fake_scope(chat_ids=(12,))
        self.thread = thread_id_for(7, RUN_ID)
        self.make_material()

    def make_material(self, *, typed=False, parents=(), parent_bindings=()):
        capture = binding(actor_user_id=7, session_id="fake-step-session", run_id=RUN_ID,
            manifest_id="fake-manifest", authorization_partition_hash="2" * 64, snapshot_id="fake-snapshot", timezone="UTC")
        page = evidence.consume_page(page_payload([message(4, agent=typed)], capture=capture), capture)
        self.received = evidence.consume_page_ack(page, ack_payload(page), binding=capture, requested_ids=[4]).received_facts
        self.raw_bindings = [raw_binding(0, page.fact(4))]
        owned = ingredients(1, source_binding=capture, parents=parents, parent_bindings=parent_bindings)
        effective = {"chatIds": [12], "contactUserIds": [], "fromInclusiveMs": None, "toExclusiveMs": None,
            "timeZone": "UTC", "visibilityPolicyVersion": "wb-visible-text-v1"}
        task = copy.deepcopy(owned.task)
        task["params"]["readScope"] = effective
        task["params"]["inputRoutes"][0]["readScope"] = effective
        fixed_task = copy.deepcopy(task)
        del fixed_task["params"]["unitRoutes"]
        fixed = [{"role": "system", "content": evidence.render_system_text(owned.prompt_text, owned.skills)},
                 {"role": "user", "content": "WB_TASK_V2\n" + jcs_bytes(fixed_task).decode()}]
        budget = {**owned.semantic_budget_binding, "providerAdapter": self.provider, "model": "fake-model",
            "totalEstimateBudgetTokens": 8192, "effectiveInputEstimateCapacity": 7168,
            "fixedFrameDigest": fixed_frame_digest(fixed, owned.tool_schemas)}
        settings_hash = jcs_sha256({"schemaVersion": "wb-model-settings-budget-v1",
            "modelSettings": dict(owned.model_settings), "semanticBudgetHash": semantic_budget_hash(budget)})
        self.ingredients = dataclasses.replace(owned, task=task, effective_scope_identity=effective,
            unit_route_hash="6" * 64, semantic_budget_binding=budget, model_settings_hash=settings_hash)
        self.material = evidence.build_input_material(self.raw_bindings, self.received, self.ingredients)

    async def __aenter__(self):
        self.stack.enter_context(patch("time.time", side_effect=lambda: self.now_ms / 1000))
        settings = SimpleNamespace(java_internal_base_url="http://fake.invalid/internal/agent", java_internal_token=FAKE_TOKEN,
            internal_signing_secret=FAKE_SECRET, nonce_skew_ms=300000)
        self.stack.enter_context(patch.object(transport_module, "get_settings", return_value=settings))
        self.stack.enter_context(patch("app.orchestrator.get_settings", return_value=SimpleNamespace(model_timeout_sec=30)))
        self.java = InputFixtureJava(self.parent_scope, self.material, self.ingredients, provider=self.provider)
        self.stack.enter_context(patch.object(transport_module.httpx2, "AsyncClient", side_effect=self.java.client))
        self.transport = WorkbenchTransport()
        self.saver = await self.stack.enter_async_context(AsyncSqliteSaver.from_conn_string(self.database))
        self.store = RunStore(self.saver)
        await self.store._setup()
        await self.store.register_workbench_route(7, "fake-step-session", RUN_ID, "fake-invoke-trace", self.parent_scope,
            nonce="explicit-fake-register-nonce", request_raw_sha256="a" * 64,
            request_valid_until_ms=NOW_MS + 300000, nonce_expires_at_ms=NOW_MS + 600000)
        assert await self.store.register(self.thread, RUN_ID, 7, "fake-step-session", "CHAT_SUMMARY",
            workbench_snapshot=fake_snapshot(self.parent_scope))
        self.runtime_owner = await self.store.bind_model_runtime(self.thread, ATTEMPT_ID)
        self.stats = await _call_stats(self.store, self.thread)
        self.context, self.owner = await self.context_and_owner()
        self.adapter = WorkbenchSourceAdapter(self.transport, run_store=self.store)
        return self

    async def __aexit__(self, exception_type, exception, traceback):
        try:
            await self.stack.aclose()
        finally:
            self.directory.cleanup()

    async def context_and_owner(self):
        caller = copy.deepcopy(self.java.caller)
        context = await self.transport.confirm_caller(caller, actor_user_id=7, trace_id=caller["traceId"])
        role_request = {key: caller[key] for key in ("actorUserId", "sessionId", "runId", "attemptId", "traceId", "manifestId")}
        role = await self.transport.post("workbench/role-runtime/resolve", {**role_request, "scope": self.java.parent_scope},
            actor_user_id=7, trace_id=caller["traceId"], role_runtime=True)
        lease = await self.transport.post("workbench/leases/acquire", {**caller, "kind": "execute", "holderId": "fake-runtime-holder"},
            actor_user_id=7, trace_id=caller["traceId"], response_audience="workbench-source-receipt")
        return context, WorkbenchInputOwner(self.java.unit_route_raw(), role, lease)

    async def verify(self, *, with_tools=True):
        return await self.adapter.verify_input(self.context, owner=self.owner, ingredients=self.ingredients,
            raw_bindings=self.raw_bindings, received_facts=self.received, snapshot_ids=["fake-snapshot"],
            executor=FixtureToolExecutor(self.transport, self.context) if with_tools else None)

    async def input_packet(self):
        step = await self.store.enter_workbench_step(self.transport, self.context, self.owner)
        step = await self.store.route_approved(step)
        response = await self.transport.post("workbench/summary-input/verify",
            self.adapter._envelope(step.caller_request, "fake-snapshot", verificationPhase="dispatch",
                originalInputVerificationId=None, unitKind=self.ingredients.unit_kind, summaryNodeId=step.summary_node_id,
                unitRouteHash=step.unit_route_hash, stepContext=step.step_context, **self.material.verification_fields()),
            actor_user_id=7, trace_id=self.java.caller["traceId"], response_audience="workbench-input-verification")
        return step, response

    def model(self, **faults):
        client, modules, sdk = provider_fixtures.ProviderModelAckTest().setup_sdk(self.provider, **faults)
        metered = _MeteredClient(client, self.store, self.thread, self.stats,
            policy={"calls": 8, "output": 512, "context": 8192, "deadline": time.time() + 300},
            attempt_id=self.runtime_owner.current_attempt_id, lifecycle_owner=self.runtime_owner, model_config=client.cfg)
        return metered, modules, sdk

    async def collect(self, metered, modules, owned_input, **kwargs):
        with patch.dict("sys.modules", modules):
            return [chunk async for chunk in metered.complete(owned_input.messages, tools=owned_input.tools,
                max_tokens=512, _workbench_input=owned_input, **kwargs)]


class WorkbenchInputLifecycleTest(unittest.IsolatedAsyncioTestCase):
    async def test_signed_input_real_adapter_callbacks_and_closed_evidence_are_one_binding(self):
        async with WorkbenchInputFixture() as fixture:
            frame, proof, receipt, response = await fixture.verify()
            owned_input = response.owned_input
            self.assertEqual(owned_input.verification_id, receipt["verificationId"])
            self.assertEqual(frame, fixture.material.frame)
            self.assertEqual(proof, fixture.material.proof)
            metered, modules, sdk = fixture.model()
            chunks = await fixture.collect(metered, modules, owned_input)
            closed = await fixture.store.closed_workbench_input_evidence(fixture.transport, fixture.context, owned_input.binding_id)
            self.assertEqual(closed["state"], "closed_candidate")
            self.assertEqual(closed["originalInputVerificationId"], owned_input.verification_id)
            self.assertEqual(closed["modelInputFingerprint"], owned_input.fingerprint)
            self.assertEqual(closed["newCallApproval"], "not_provided")
            self.assertEqual(closed["modelResultKind"], "ModelResponse")
            self.assertEqual(chunks[-1].finish_reason, "stop")
            self.assertEqual(sdk.events.count("sdk_create"), 1)
            self.assertEqual(fixture.stats, {"modelCalls": 1, "reportedCalls": 1, "inputTokens": 5, "outputTokens": 2})
            self.assertEqual(await _call_stats(fixture.store, fixture.thread), fixture.stats)
            cursor = await fixture.saver.conn.execute("SELECT record_json FROM agent_workbench_owned_input")
            self.assertNotIn("fixture-private-key", (await cursor.fetchone())[0])
            self.assertNotIn("modelBundle", json.dumps(closed))
            self.assertNotIn("text", closed)

    async def test_positive_sdk_protocol_without_http_metadata_persists_one_ack(self):
        async with WorkbenchInputFixture() as fixture:
            owned_input = (await fixture.verify())[3].owned_input
            metered, modules, sdk = fixture.model(response=False)
            await fixture.collect(metered, modules, owned_input)
            closed = await fixture.store.closed_workbench_input_evidence(fixture.transport, fixture.context, owned_input.binding_id)
            self.assertEqual(closed["state"], "closed_candidate")
            self.assertEqual(closed["providerAck"]["outcome"], "accepted")
            self.assertEqual(closed["providerAck"]["response_observation"], "sdk_protocol")
            self.assertIsNone(closed["providerAck"]["request_id"])
            self.assertIsNone(closed["providerAck"]["http_status"])
            self.assertEqual(fixture.stats["modelCalls"], 1)
            self.assertEqual(fixture.stats["reportedCalls"], 1)
            self.assertEqual(sdk.events.count("sdk_create"), 1)

    async def test_no_http_or_protocol_response_keeps_bound_input_unknown_after_cleanup(self):
        async with WorkbenchInputFixture() as fixture:
            owned_input = (await fixture.verify())[3].owned_input
            metered, modules, sdk = fixture.model(response=False, empty=True)
            await fixture.collect(metered, modules, owned_input)
            closed = await fixture.store.closed_workbench_input_evidence(fixture.transport, fixture.context, owned_input.binding_id)
            self.assertEqual(closed["state"], "unknown")
            self.assertIsNone(closed["providerAck"])
            self.assertEqual(closed["newCallApproval"], "not_provided")
            self.assertEqual(fixture.stats["modelCalls"], 1)
            self.assertEqual(fixture.stats["reportedCalls"], 0)
            self.assertEqual(sdk.events.count("sdk_create"), 1)

    async def test_wrong_ack_callback_type_is_refused_before_store_receipt(self):
        class InvalidAckClient:
            signals_dispatch = True
            signals_model_lifecycle = True

            def __init__(self, value: object):
                self.value = value

            async def complete(self, messages, tools, *, on_dispatch, on_provider_ack, **kwargs):
                await on_dispatch()
                await on_provider_ack(self.value)
                yield LLMChunk(kind="finish", finish_reason="stop")

        for invalid, reason in ((None, "provider_model_ack_invalid"), ({}, "provider_model_ack_invalid"),
                (True, "provider_model_ack_invalid"), (LLMChunk(kind="text", text="not an ACK"), "provider_model_ack_invalid"),
                (ProviderModelAck("explicit-fake-sdk", "accepted", NOW_MS, None, None), "provider_model_ack_not_observed")):
            async with WorkbenchInputFixture() as fixture:
                owned_input = (await fixture.verify())[3].owned_input
                metered, modules, sdk = fixture.model()
                metered.client = InvalidAckClient(invalid)
                with self.assertRaisesRegex(ModelLifecycleError, reason):
                    await fixture.collect(metered, modules, owned_input)
                cursor = await fixture.saver.conn.execute("SELECT ack_json FROM agent_model_lifecycle WHERE thread_id=? AND call_id=?",
                    (fixture.thread, "1"))
                self.assertIsNone((await cursor.fetchone())[0])
                closed = await fixture.store.closed_workbench_input_evidence(fixture.transport, fixture.context, owned_input.binding_id)
                self.assertEqual(closed["state"], "unknown")
                self.assertIsNone(closed["providerAck"])
                self.assertEqual(fixture.stats["modelCalls"], 1)
                self.assertEqual(fixture.stats["reportedCalls"], 0)

    async def test_gemini_tool_signature_survives_durable_roundtrip_without_summary_completion(self):
        async with WorkbenchInputFixture(provider="gemini") as fixture:
            owned_input = (await fixture.verify())[3].owned_input
            metered, modules, sdk = fixture.model()
            signature = b"explicit-fake-opaque-provider-token"
            function = SimpleNamespace(id="fake-gemini-call", name="get_chat_coverage", args={"chatId": 12})
            part = SimpleNamespace(function_call=function, thought_signature=signature, text=None, thought=False)
            sdk.stream.chunks = iter([SimpleNamespace(sdk_http_response=sdk.stream.response, usage_metadata=None,
                candidates=[SimpleNamespace(finish_reason=None, content=SimpleNamespace(parts=[part]))]),
                SimpleNamespace(sdk_http_response=sdk.stream.response,
                    usage_metadata=SimpleNamespace(prompt_token_count=5, candidates_token_count=2, total_token_count=7),
                    candidates=[SimpleNamespace(finish_reason=SimpleNamespace(name="STOP"), content=None)])])
            chunks = await fixture.collect(metered, modules, owned_input)
            actual_call = next(chunk.tool_call for chunk in chunks if chunk.kind == "tool_call")
            self.assertEqual(actual_call.signature, base64.b64encode(signature).decode())
            cursor = await fixture.saver.conn.execute("SELECT result_json,result_sha256 FROM agent_workbench_model_result WHERE binding_id=?",
                (owned_input.binding_id,))
            raw, digest = await cursor.fetchone()
            result = json.loads(raw)
            self.assertEqual(result["kind"], "ModelResponse")
            self.assertEqual(result["toolCalls"][0]["signature"], actual_call.signature)
            self.assertEqual(digest, jcs_sha256(result))
            closed = await fixture.store.closed_workbench_input_evidence(fixture.transport, fixture.context, owned_input.binding_id)
            self.assertEqual(closed["state"], "unknown")
            self.assertEqual(closed["modelResultHash"], digest)
            self.assertEqual(closed["newCallApproval"], "not_provided")
            async with AsyncSqliteSaver.from_conn_string(fixture.database) as reopened_saver:
                reopened = RunStore(reopened_saver)
                await reopened._setup()
                cursor = await reopened_saver.conn.execute("SELECT result_json,result_sha256 FROM agent_workbench_model_result WHERE binding_id=?",
                    (owned_input.binding_id,))
                restored_raw, restored_hash = await cursor.fetchone()
                self.assertEqual((restored_raw, restored_hash), (raw, digest))
                restored = LLMToolCall(**json.loads(restored_raw)["toolCalls"][0])
                self.assertEqual(restored.signature, actual_call.signature)
                _, contents = _to_gemini([{"role": "assistant", "content": "", "tool_calls": [{"id": restored.id,
                    "type": "function", "signature": restored.signature,
                    "function": {"name": restored.name, "arguments": json.dumps(restored.arguments)}}]}], modules["google.genai"].types)
                self.assertEqual(contents[0].parts[0].thought_signature, signature)
            self.assertEqual(fixture.stats["modelCalls"], 1)
            self.assertEqual(fixture.stats["reportedCalls"], 1)
            self.assertEqual(sdk.events.count("sdk_create"), 1)

    async def test_owned_input_and_closed_model_evidence_survive_store_reopen(self):
        async with WorkbenchInputFixture() as fixture:
            owned_input = (await fixture.verify())[3].owned_input
            metered, modules, sdk = fixture.model()
            await fixture.collect(metered, modules, owned_input)
            async with AsyncSqliteSaver.from_conn_string(fixture.database) as reopened_saver:
                reopened = RunStore(reopened_saver)
                await reopened._setup()
                current = await reopened.bind_model_runtime(fixture.thread, ATTEMPT_ID)
                self.assertEqual(current, fixture.runtime_owner)
                closed = await reopened.closed_workbench_input_evidence(fixture.transport, fixture.context, owned_input.binding_id)
                self.assertEqual(closed["state"], "closed_candidate")
                self.assertEqual(closed["originalInputVerificationId"], owned_input.verification_id)
                cursor = await reopened_saver.conn.execute("SELECT record_json FROM agent_workbench_owned_input WHERE binding_id=?",
                    (owned_input.binding_id,))
                self.assertEqual((await cursor.fetchone())[0], owned_input.record_json)
                self.assertEqual(await _call_stats(reopened, fixture.thread), fixture.stats)
                self.assertEqual(sdk.events.count("sdk_create"), 1)

    async def test_source_tuple_is_compatible_and_original_input_is_immutable_idempotent(self):
        async with WorkbenchInputFixture() as fixture:
            original = (await fixture.verify())[3].owned_input
            duplicate = (await fixture.verify())[3].owned_input
            self.assertEqual(duplicate.binding_id, original.binding_id)
            self.assertEqual(duplicate.record_json, original.record_json)
            fixture.java.verification_id = "explicit-fake-conflicting-iv"
            with self.assertRaisesRegex(NotReady, "workbench_original_input_conflict"):
                await fixture.verify()
            cursor = await fixture.saver.conn.execute("SELECT verification_id,record_json FROM agent_workbench_owned_input")
            self.assertEqual(await cursor.fetchall(), [(original.verification_id, original.record_json)])

    async def test_raw_status_path_audience_nonce_time_and_header_limit_fail_before_seal(self):
        async with WorkbenchInputFixture() as fixture:
            step, response = await fixture.input_packet()
            headers = dict(response.headers)
            changed = [dataclasses.replace(response, raw_body=response.raw_body + b" "),
                dataclasses.replace(response, request_raw=response.request_raw + b" "),
                dataclasses.replace(response, request_nonce="not-the-original-request-nonce"),
                dataclasses.replace(response, status_code=201), dataclasses.replace(response, path=response.path + "/other"),
                dataclasses.replace(response, headers={**headers, "x-workbench-metadata-audience": "workbench-source-receipt"}),
                dataclasses.replace(response, headers={**headers, "x-workbench-metadata-timestamp": "1"}),
                dataclasses.replace(response, headers={**headers, "x-extra": "x" * 32768})]
            for packet in changed:
                with self.subTest(packet=packet.path, status=packet.status_code), self.assertRaises(WorkbenchTransportError):
                    await fixture.store.accept_workbench_input(fixture.transport, fixture.context, step, fixture.owner,
                        fixture.material, packet, executor=FixtureToolExecutor(fixture.transport, fixture.context))
            cursor = await fixture.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_owned_input")
            self.assertEqual((await cursor.fetchone())[0], 0)

    async def test_signed_identity_step_frame_parent_and_output_changes_are_not_authority(self):
        cases = {"actorUserId": 8, "sessionId": "foreign", "runId": "f" * 32, "attemptId": "e" * 32,
            "agentId": "planner", "nodeId": "other-node", "manifestId": "other-manifest",
            "projectionId": "other-projection", "authorityVersion": 2, "stepId": "other-step",
            "jobStepSeq": 2, "unitRouteHash": "0" * 64, "inputProofDigest": "0" * 64,
            "modelInputSemanticHash": "0" * 64, "unitParentBindingsHash": "0" * 64, "actualOutputLimit": 511}
        for field, value in cases.items():
            async with WorkbenchInputFixture() as fixture:
                fixture.java.receipt_changes = {field: value}
                with self.subTest(field=field), self.assertRaises(NotReady):
                    await fixture.verify()
                cursor = await fixture.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_owned_input")
                self.assertEqual((await cursor.fetchone())[0], 0)

    async def test_role_bundle_and_actual_source_text_cannot_be_replaced_after_step_acceptance(self):
        async with WorkbenchInputFixture() as fixture:
            step, response = await fixture.input_packet()
            bad_role = dataclasses.replace(fixture.owner.role_response, headers={**fixture.owner.role_response.headers,
                "x-model-bundle": base64.b64encode(b"[]").decode()})
            with self.assertRaises(WorkbenchTransportError):
                await fixture.store.accept_workbench_input(fixture.transport, fixture.context, step,
                    dataclasses.replace(fixture.owner, role_response=bad_role), fixture.material, response)
            with self.assertRaisesRegex(WorkbenchTransportError, "workbench_model_input_material_changed"):
                await fixture.store.accept_workbench_input(fixture.transport, fixture.context, step, fixture.owner,
                    dataclasses.replace(fixture.material, ordered_contents=("unreceived replacement",)), response)
            cursor = await fixture.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_owned_input")
            self.assertEqual((await cursor.fetchone())[0], 0)

    async def test_no_wbi1_no_factory_and_fitted_input_change_cannot_dispatch_summary(self):
        async with WorkbenchInputFixture() as fixture:
            metered, modules, sdk = fixture.model()
            with patch.dict("sys.modules", modules), self.assertRaisesRegex(ModelLifecycleError, "workbench_model_input_not_provided"):
                _ = [chunk async for chunk in metered.complete([{"role": "user", "content": "not sealed"}], tools=[])]
            owned_input = (await fixture.verify())[3].owned_input
            for changes in ({"max_tokens": 511}, {"temperature": 0.4}, {"tool_choice": "auto"}):
                values = {"max_tokens": 512, **changes}
                with patch.dict("sys.modules", modules), self.assertRaisesRegex(ModelLifecycleError, "workbench_prepared_model_input_changed"):
                    _ = [chunk async for chunk in metered.complete(owned_input.messages, tools=owned_input.tools,
                        _workbench_input=owned_input, **values)]
            metered.policy["context"] = 1024
            with patch.dict("sys.modules", modules), self.assertRaises((BudgetLimited, ModelLifecycleError)):
                _ = [chunk async for chunk in metered.complete(owned_input.messages, tools=owned_input.tools,
                    max_tokens=512, _workbench_input=owned_input)]
            self.assertEqual(fixture.stats["modelCalls"], 0)
            self.assertEqual(sdk.events.count("sdk_create"), 0)

    async def test_unknown_error_empty_eof_and_cleanup_failure_never_become_completion(self):
        for faults in ({"empty": True}, {"create_failure": TimeoutError("explicit fake no response")},
                       {"close_failure": RuntimeError("explicit fake cleanup failure")}):
            async with WorkbenchInputFixture() as fixture:
                owned_input = (await fixture.verify())[3].owned_input
                metered, modules, sdk = fixture.model(**faults)
                try:
                    await fixture.collect(metered, modules, owned_input)
                except RuntimeError:
                    self.assertIn("close_failure", faults)
                closed = await fixture.store.closed_workbench_input_evidence(fixture.transport, fixture.context, owned_input.binding_id)
                self.assertEqual(closed["state"], "unknown")
                self.assertEqual(closed["newCallApproval"], "not_provided")

    async def test_second_call_and_expired_dispatch_do_not_extend_original_authority(self):
        async with WorkbenchInputFixture() as fixture:
            owned_input = (await fixture.verify())[3].owned_input
            metered, modules, sdk = fixture.model()
            await fixture.collect(metered, modules, owned_input)
            with self.assertRaisesRegex(ModelLifecycleError, "workbench_model_call_already_bound"):
                await fixture.collect(metered, modules, owned_input)
            self.assertEqual(sdk.events.count("sdk_create"), 1)
            self.assertEqual(fixture.stats["modelCalls"], 1)
        async with WorkbenchInputFixture() as fixture:
            owned_input = (await fixture.verify())[3].owned_input
            fixture.now_ms += 121000
            metered, modules, sdk = fixture.model()
            with self.assertRaisesRegex(ModelLifecycleError, "workbench_input_permission_expired"):
                await fixture.collect(metered, modules, owned_input)
            cursor = await fixture.saver.conn.execute("SELECT expires_at_ms FROM agent_workbench_owned_input")
            self.assertEqual((await cursor.fetchone())[0], NOW_MS + 120000)
            self.assertEqual(fixture.stats["modelCalls"], 0)

    async def test_a1_closed_input_is_authorized_read_only_in_a2_and_query_preserves_dispatch(self):
        async with WorkbenchInputFixture() as fixture:
            owned_input = (await fixture.verify())[3].owned_input
            metered, modules, sdk = fixture.model()
            await fixture.collect(metered, modules, owned_input)
            original_record = owned_input.record_json
            fixture.now_ms += 150000
            await fixture.store.start_workbench_attempt(fixture.thread, "fake-step-session", "e" * 32)
            fixture.runtime_owner = await fixture.store.bind_model_runtime(fixture.thread, "e" * 32)
            fixture.java.caller["attemptId"] = "e" * 32
            fixture.java.caller["traceId"] = "explicit-fake-resume-trace"
            fixture.context, fixture.owner = await fixture.context_and_owner()
            closed = await fixture.store.closed_workbench_input_evidence(fixture.transport, fixture.context, owned_input.binding_id)
            self.assertEqual(closed["state"], "closed_candidate")
            self.assertEqual(closed["modelAttemptId"], ATTEMPT_ID)
            self.assertEqual(closed["producerAttemptId"], ATTEMPT_ID)
            with self.assertRaisesRegex(ModelLifecycleError, "workbench_model_input_attempt_retired"):
                await fixture.store.claim_workbench_model_lifecycle(fixture.runtime_owner, "2", owned_input.fingerprint, owned_input)
            step = await fixture.store.route_approved(await fixture.store.enter_workbench_step(fixture.transport, fixture.context, fixture.owner))
            cursor = await fixture.saver.conn.execute("SELECT store_id,ledger_owner_id FROM agent_workbench_store WHERE id=1")
            store_id, ledger_id = await cursor.fetchone()
            query = WorkbenchStepQuery({"identityVersion": 1, "issuer": "nexus-agent-backend", "storeId": store_id},
                ledger_id, fake_scope(chat_ids=(12,)), "fake-manifest", "fake-projection", step.summary_node_id, step.unit_route_hash, step.step_context)
            result = await fixture.store.workbench_step_evidence(actor_user_id=7, session_id="fake-step-session", run_id=RUN_ID,
                attempt_id="e" * 32, agent_id="summarizer", node_id="summary-0", trace_id=fixture.java.caller["traceId"],
                step_id=step.step_id, query=query)
            self.assertEqual(result["verificationPhase"], "dispatch")
            self.assertIsNone(result["originalInputVerificationId"])
            self.assertEqual(result["completionEvidence"]["originalInputVerificationId"], owned_input.verification_id)
            self.assertEqual(result["newCallApproval"], "not_provided")
            cursor = await fixture.saver.conn.execute("SELECT record_json FROM agent_workbench_owned_input WHERE binding_id=?", (owned_input.binding_id,))
            self.assertEqual((await cursor.fetchone())[0], original_record)
            with self.assertRaisesRegex(NotReady, "workbench_http_503"):
                await fixture.adapter.verify_completion(fixture.context, owner=fixture.owner, original=owned_input, snapshot_ids=["fake-snapshot"])
            fixture.java.verification_id = "explicit-fake-resume-input"
            fixture.java.receipt_changes = {"issuedAt": fixture.now_ms, "expiresAt": fixture.now_ms + 120000}
            resumed_input = (await fixture.verify())[3].owned_input
            resumed_meter, modules, sdk = fixture.model()
            with self.assertRaisesRegex(ModelLifecycleError, "workbench_new_call_approval_not_provided"):
                await fixture.collect(resumed_meter, modules, resumed_input)
            self.assertEqual(sdk.events.count("sdk_create"), 0)
            self.assertEqual(fixture.stats["modelCalls"], 1)
            cursor = await fixture.saver.conn.execute("SELECT record_json FROM agent_workbench_owned_input WHERE binding_id=?",
                (owned_input.binding_id,))
            self.assertEqual((await cursor.fetchone())[0], original_record)

    async def test_missing_tool_owner_and_parent_payload_are_explicit_not_model_permissions(self):
        async with WorkbenchInputFixture() as fixture:
            owned_input = (await fixture.verify(with_tools=False))[3].owned_input
            with self.assertRaisesRegex(ModelLifecycleError, "workbench_model_tool_authority_not_provided"):
                _ = owned_input.messages
        async with WorkbenchInputFixture() as fixture:
            parent = {"outputSchemaVersion": "wb-summary-1", "semanticPayloadSha256": "a" * 64, "stableSourceRefsHash": "b" * 64}
            parent_binding = {"bindingIndex": 0, "edgeKind": "internal_unit", "logicalInputRefIndex": None,
                "producerNodeId": "fake-parent-node", "producerSummaryNodeId": "fake-parent-unit", "producerUnitRouteHash": "c" * 64,
                "resultRef": {"refVersion": 1, "refKind": "run_summary", "ledgerOwnerId": "fake-parent-ledger", "resultId": "fake-parent-result"},
                "receiptDigest": "d" * 64}
            fixture.make_material(parents=[parent], parent_bindings=[parent_binding])
            fixture.java.material, fixture.java.owned = fixture.material, fixture.ingredients
            fixture.context, fixture.owner = await fixture.context_and_owner()
            owned_input = (await fixture.verify())[3].owned_input
            with self.assertRaisesRegex(ModelLifecycleError, "workbench_parent_payload_not_provided"):
                _ = owned_input.messages

    async def test_finish_and_cleanup_without_consumer_eof_do_not_complete_input(self):
        async with WorkbenchInputFixture() as fixture:
            owned_input = (await fixture.verify())[3].owned_input
            metered, modules, sdk = fixture.model()
            with patch.dict("sys.modules", modules):
                async with contextlib.aclosing(metered.complete(owned_input.messages, tools=owned_input.tools,
                    max_tokens=512, _workbench_input=owned_input)) as chunks:
                    async for chunk in chunks:
                        if chunk.kind == "finish":
                            break
            closed = await fixture.store.closed_workbench_input_evidence(fixture.transport, fixture.context, owned_input.binding_id)
            self.assertEqual(closed["state"], "unknown")
            self.assertEqual(closed["finishReason"], "stop")
            self.assertEqual(closed["newCallApproval"], "not_provided")
            self.assertEqual(sdk.events.count("sdk_create"), 1)

    async def test_current_scope_epoch_and_lease_tampering_cannot_seal_input(self):
        async with WorkbenchInputFixture() as fixture:
            step, response = await fixture.input_packet()
            with self.assertRaisesRegex(WorkbenchRegistryError, "workbench_input_step_binding_mismatch"):
                await fixture.store.accept_workbench_input(fixture.transport, fixture.context,
                    dataclasses.replace(step, epoch=step.epoch + 1), fixture.owner, fixture.material, response,
                    executor=FixtureToolExecutor(fixture.transport, fixture.context))
            bad_lease = dataclasses.replace(fixture.owner.lease_response,
                raw_body=fixture.owner.lease_response.raw_body + b" ")
            with self.assertRaises(NotReady):
                await fixture.adapter.verify_input(fixture.context, owner=dataclasses.replace(fixture.owner, lease_response=bad_lease),
                    ingredients=fixture.ingredients, raw_bindings=fixture.raw_bindings, received_facts=fixture.received,
                    snapshot_ids=["fake-snapshot"], executor=FixtureToolExecutor(fixture.transport, fixture.context))
            cursor = await fixture.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_owned_input")
            self.assertEqual((await cursor.fetchone())[0], 0)
        async with WorkbenchInputFixture() as fixture:
            fixture.java.parent_scope = fake_scope(chat_ids=(13,)).model_dump(mode="json")
            fixture.java.caller["scope"] = copy.deepcopy(fixture.java.parent_scope)
            fixture.context, fixture.owner = await fixture.context_and_owner()
            with self.assertRaisesRegex(NotReady, "workbench_registered_scope_changed"):
                await fixture.verify()
            cursor = await fixture.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_owned_input")
            self.assertEqual((await cursor.fetchone())[0], 0)

    async def test_bound_sdk_cancellation_preserves_primary_error_and_unknown_result(self):
        for cleanup_failure in (None, RuntimeError("explicit fake cancelled cleanup failure")):
            async with WorkbenchInputFixture() as fixture:
                owned_input = (await fixture.verify())[3].owned_input
                metered, modules, sdk = fixture.model(stream_failure=asyncio.CancelledError(), close_failure=cleanup_failure)
                with self.assertRaises(asyncio.CancelledError):
                    await fixture.collect(metered, modules, owned_input)
                closed = await fixture.store.closed_workbench_input_evidence(fixture.transport, fixture.context, owned_input.binding_id)
                self.assertEqual(closed["state"], "unknown")
                self.assertEqual(closed["newCallApproval"], "not_provided")
                self.assertEqual(sdk.events.count("sdk_create"), 1)
                self.assertEqual(fixture.stats["modelCalls"], 1)
                cursor = await fixture.saver.conn.execute("SELECT result_json FROM agent_workbench_model_result WHERE binding_id=?",
                    (owned_input.binding_id,))
                self.assertEqual(json.loads((await cursor.fetchone())[0])["endKind"], "interrupted")

    async def test_wbcv1_is_a_distinct_completion_type_and_never_dispatch_authority(self):
        async with WorkbenchInputFixture() as fixture:
            owned_input = (await fixture.verify())[3].owned_input
            step = await fixture.store.route_approved(await fixture.store.enter_workbench_step(fixture.transport, fixture.context, fixture.owner))
            record = json.loads(owned_input.record_json)
            receipt = record["receipt"]
            request_raw = jcs_bytes(fixture.adapter._envelope(step.caller_request, "fake-snapshot",
                verificationPhase="completion", originalInputVerificationId=owned_input.verification_id,
                unitKind=receipt["unitKind"], summaryNodeId=step.summary_node_id, unitRouteHash=step.unit_route_hash,
                stepContext=step.step_context, inputSemanticProof=record["proof"], sourceMembers=record["sourceMembers"],
                readerId=record["sourceNamespaces"]["readerId"], parentResultBindings=record["parentResultBindings"]))
            unsigned = {"permitVersion": 2, "completionVerificationId": "explicit-fake-completion-1",
                "originalInputVerificationId": owned_input.verification_id, "originalInputProofDigest": receipt["inputProofDigest"],
                **{key: receipt[key] for key in ("actorUserId", "sessionId", "runId", "nodeId", "summaryNodeId",
                    "unitRouteHash", "unitParentBindingsHash", "manifestId", "projectionId", "authorityVersion",
                    "modelInputSemanticHash", "stableSourceRefsCount", "stableSourceRefsHash")},
                "consumerAttemptId": ATTEMPT_ID, "issuedAt": NOW_MS, "expiresAt": NOW_MS + 120000}
            permit = {**unsigned, "permitSignature": hmac.new(FAKE_SECRET.encode(), b"WBCV1\n" + jcs_bytes(unsigned) + b"\n",
                hashlib.sha256).hexdigest()}
            path, request_nonce = (await fixture.input_packet())[1].path, "explicit-fake-completion-request"
            body = {"verificationPhase": "completion", "receipt": None, "completionPermit": permit}
            signed = fixture.java.signed_response(path, request_nonce, request_raw, body)
            response = WorkbenchResponse(body, signed.content, path, request_nonce, request_raw, dict(signed.headers), signed.status_code)
            completed = await fixture.transport.verify_completion(fixture.context, owned_input, step, response)
            self.assertIsInstance(completed, transport_module.WorkbenchCompletion)
            self.assertEqual(json.loads(completed.permit_json), permit)
            self.assertIsNone(completed.response.owned_input)
            with self.assertRaisesRegex(WorkbenchTransportError, "workbench_dispatch_receipt_not_provided"):
                await fixture.transport.authenticate_input(fixture.context, fixture.owner, step, fixture.material, response)
            for wrong_domain, nonnull_receipt in ((True, False), (False, True)):
                changed = copy.deepcopy(body)
                if wrong_domain:
                    changed["completionPermit"]["permitSignature"] = hmac.new(FAKE_SECRET.encode(),
                        b"WBI1\n" + jcs_bytes(unsigned) + b"\n", hashlib.sha256).hexdigest()
                if nonnull_receipt:
                    changed["receipt"] = receipt
                signed = fixture.java.signed_response(path, request_nonce, request_raw, changed)
                packet = WorkbenchResponse(changed, signed.content, path, request_nonce, request_raw, dict(signed.headers), signed.status_code)
                with self.assertRaises(WorkbenchTransportError):
                    await fixture.transport.verify_completion(fixture.context, owned_input, step, packet)
            for field, value in (("summaryNodeId", "foreign-unit"), ("unitRouteHash", "0" * 64),
                                 ("unitKind", "root"), ("callerKind", "control")):
                changed_request = {**json.loads(request_raw), field: value}
                changed_raw = jcs_bytes(changed_request)
                signed = fixture.java.signed_response(path, request_nonce, changed_raw, body)
                packet = WorkbenchResponse(body, signed.content, path, request_nonce, changed_raw, dict(signed.headers), signed.status_code)
                with self.subTest(field=field), self.assertRaises(WorkbenchTransportError):
                    await fixture.transport.verify_completion(fixture.context, owned_input, step, packet)
            invalid = {**unsigned, "issuedAt": NOW_MS + 1000, "expiresAt": NOW_MS + 500}
            invalid["permitSignature"] = hmac.new(FAKE_SECRET.encode(), b"WBCV1\n" + jcs_bytes(invalid) + b"\n",
                hashlib.sha256).hexdigest()
            changed = {**body, "completionPermit": invalid}
            signed = fixture.java.signed_response(path, request_nonce, request_raw, changed)
            packet = WorkbenchResponse(changed, signed.content, path, request_nonce, request_raw, dict(signed.headers), signed.status_code)
            with self.assertRaisesRegex(WorkbenchTransportError, "workbench_completion_permission_expired"):
                await fixture.transport.verify_completion(fixture.context, owned_input, step, packet)

    async def test_old_or_unobserved_ack_cannot_promote_a_closed_row(self):
        for vector in ("legacy_ack", "unknown_http", "http_refusal", "bad_ack_time", "bad_bound_time",
                       "cleanup_failed", "not_eof", "model_error", "result_hash"):
            async with WorkbenchInputFixture() as fixture:
                owned_input = (await fixture.verify())[3].owned_input
                metered, modules, sdk = fixture.model()
                await fixture.collect(metered, modules, owned_input)
                cursor = await fixture.saver.conn.execute("SELECT ack_json,closure_json FROM agent_model_lifecycle")
                ack_raw, closure_raw = await cursor.fetchone()
                ack, closure = json.loads(ack_raw), json.loads(closure_raw)
                if vector == "legacy_ack":
                    del ack["response_observation"]
                if vector == "unknown_http":
                    ack["http_status"] = None
                if vector == "http_refusal":
                    ack["http_status"] = 403
                if vector == "bad_ack_time":
                    ack["observed_at_ms"] = NOW_MS - 1
                if vector == "cleanup_failed":
                    closure["cleanup_failed"] = True
                if vector == "bad_bound_time":
                    ack["observed_at_ms"] = NOW_MS + 2
                    await fixture.saver.conn.execute("UPDATE agent_model_lifecycle SET claimed_at_ms=?,send_entered_at_ms=?,ended_at_ms=?",
                        (NOW_MS + 1, NOW_MS + 2, NOW_MS + 2))
                    await fixture.saver.conn.execute("UPDATE agent_workbench_model_result SET observed_at_ms=?", (NOW_MS + 3,))
                    fixture.now_ms += 3
                await fixture.saver.conn.execute("UPDATE agent_model_lifecycle SET state=?,ack_json=?,closure_json=?",
                    ("closed", json.dumps(ack), json.dumps(closure)))
                if vector in {"not_eof", "model_error"}:
                    cursor = await fixture.saver.conn.execute("SELECT result_json FROM agent_workbench_model_result")
                    result = json.loads((await cursor.fetchone())[0])
                    if vector == "not_eof":
                        result["endKind"] = "interrupted"
                    if vector == "model_error":
                        result["errorCode"] = "TIMEOUT"
                    await fixture.saver.conn.execute("UPDATE agent_workbench_model_result SET result_json=?,result_sha256=?",
                        (jcs_bytes(result).decode(), jcs_sha256(result)))
                if vector == "result_hash":
                    await fixture.saver.conn.execute("UPDATE agent_workbench_model_result SET result_sha256=?", ("0" * 64,))
                await fixture.saver.conn.commit()
                closed = await fixture.store.closed_workbench_input_evidence(fixture.transport, fixture.context, owned_input.binding_id)
                self.assertEqual(closed["state"], "unknown", vector)
                self.assertIsNone(closed["modelResult"], vector)
                self.assertEqual(closed["newCallApproval"], "not_provided")
                with self.assertRaises(NotReady):
                    await fixture.adapter.verify_completion(fixture.context, owner=fixture.owner, original=owned_input,
                        snapshot_ids=["fake-snapshot"])
                cursor = await fixture.saver.conn.execute("SELECT record_json FROM agent_workbench_owned_input")
                self.assertEqual((await cursor.fetchone())[0], owned_input.record_json)
                if vector == "legacy_ack":
                    cursor = await fixture.saver.conn.execute("SELECT ack_json FROM agent_model_lifecycle")
                    self.assertNotIn("response_observation", json.loads((await cursor.fetchone())[0]))
                self.assertEqual(sdk.events.count("sdk_create"), 1)

    async def test_large_captured_request_uses_complete_compact_query_witness(self):
        async with WorkbenchInputFixture() as fixture:
            step, packet = await fixture.input_packet()
            original_raw = packet.request_raw + b" " * (32000 - len(packet.request_raw))
            signed = fixture.java.signed_response(packet.path, packet.request_nonce, original_raw, packet.body)
            packet = dataclasses.replace(packet, request_raw=original_raw, raw_body=signed.content, headers=dict(signed.headers))
            owned_input = await fixture.store.accept_workbench_input(fixture.transport, fixture.context, step, fixture.owner,
                fixture.material, packet, executor=FixtureToolExecutor(fixture.transport, fixture.context))
            metered, modules, sdk = fixture.model()
            await fixture.collect(metered, modules, owned_input)
            cursor = await fixture.saver.conn.execute("SELECT store_id,ledger_owner_id FROM agent_workbench_store WHERE id=1")
            store_id, ledger_id = await cursor.fetchone()
            query = WorkbenchStepQuery({"identityVersion": 1, "issuer": "nexus-agent-backend", "storeId": store_id},
                ledger_id, fake_scope(chat_ids=(12,)), "fake-manifest", "fake-projection", step.summary_node_id,
                step.unit_route_hash, step.step_context)
            result = await fixture.store.workbench_step_evidence(actor_user_id=7, session_id="fake-step-session", run_id=RUN_ID,
                attempt_id=ATTEMPT_ID, agent_id="summarizer", node_id="summary-0", trace_id=fixture.java.caller["traceId"],
                step_id=step.step_id, query=query)
            closed = result["completionEvidence"]
            record = json.loads(owned_input.record_json)
            self.assertGreater(len(record["inputRequestRaw"]), 32768)
            self.assertEqual(base64.b64decode(record["inputRequestRaw"]), original_raw)
            self.assertNotIn("inputRequestRaw", closed)
            self.assertLessEqual(len(jcs_bytes(result)), 32768)
            self.assertEqual(closed["inputWitness"]["requestRawSHA256"], hashlib.sha256(original_raw).hexdigest())
            self.assertEqual(record["proof"], fixture.material.proof)
            self.assertEqual(record["sourceMembers"], json.loads(fixture.material.source_members_json))
            fixture.transport.verify_historical_input_witness(closed["inputWitness"], closed["originalReceipt"])
            for field, value in (("requestNonce", "explicit_fake_query_nonce"), ("requestNonce", "explicit_fake_lease_nonce"),
                    ("requestNonce", closed["inputWitness"]["responseHeaders"]["x-workbench-metadata-nonce"]),
                    ("requestRawSHA256", "0" * 64), ("actorUserId", 8), ("traceId", "foreign-trace"),
                    ("path", "/wrong"), ("statusCode", 503), ("responseRaw", base64.b64encode(b"{}").decode())):
                changed = {**closed["inputWitness"], field: value}
                with self.assertRaises(WorkbenchTransportError):
                    fixture.transport.verify_historical_input_witness(changed, closed["originalReceipt"])
            self.assertEqual(fixture.stats["modelCalls"], 1)
            self.assertEqual(sdk.events.count("sdk_create"), 1)

    async def test_a2_consumes_fresh_wbcv1_without_renewing_a1_input_or_sending_a_model(self):
        async with WorkbenchInputFixture() as fixture:
            owned_input = (await fixture.verify())[3].owned_input
            metered, modules, sdk = fixture.model()
            await fixture.collect(metered, modules, owned_input)
            original_record = owned_input.record_json
            fixture.now_ms += 150000
            await fixture.store.start_workbench_attempt(fixture.thread, "fake-step-session", "e" * 32)
            fixture.runtime_owner = await fixture.store.bind_model_runtime(fixture.thread, "e" * 32)
            fixture.java.caller["attemptId"] = "e" * 32
            fixture.java.caller["traceId"] = "explicit-fake-resume-trace"
            fixture.context, fixture.owner = await fixture.context_and_owner()
            closed = await fixture.store.closed_workbench_input_evidence(fixture.transport, fixture.context, owned_input.binding_id)
            self.assertEqual(closed["state"], "closed_candidate")
            fixture.java.completion_evidence = closed
            completed = await fixture.adapter.verify_completion(fixture.context, owner=fixture.owner, original=owned_input,
                snapshot_ids=["fake-snapshot"])
            permit = json.loads(completed.permit_json)
            self.assertEqual(permit["consumerAttemptId"], "e" * 32)
            self.assertEqual(permit["originalInputVerificationId"], owned_input.verification_id)
            self.assertIsNone(completed.response.body["receipt"])
            self.assertIsNone(completed.response.owned_input)
            self.assertLess(owned_input.expires_at_ms, fixture.now_ms)
            cursor = await fixture.saver.conn.execute("SELECT record_json FROM agent_workbench_owned_input WHERE binding_id=?",
                (owned_input.binding_id,))
            self.assertEqual((await cursor.fetchone())[0], original_record)
            self.assertEqual(fixture.stats["modelCalls"], 1)
            self.assertEqual(sdk.events.count("sdk_create"), 1)
            with self.assertRaisesRegex(ModelLifecycleError, "workbench_model_input_attempt_retired"):
                await fixture.store.claim_workbench_model_lifecycle(fixture.runtime_owner, "2", owned_input.fingerprint, owned_input)

    async def test_raw_agent_keeps_v4_proof_v3_frame_and_same_owned_model_boundary(self):
        async with WorkbenchInputFixture() as fixture:
            fixture.make_material(typed=True)
            fixture.java.material, fixture.java.owned = fixture.material, fixture.ingredients
            fixture.context, fixture.owner = await fixture.context_and_owner()
            frame, proof, receipt, response = await fixture.verify()
            self.assertEqual(frame["frameSchemaVersion"], "wb-input-frame-v3")
            self.assertEqual(proof["proofSchemaVersion"], "wb-input-proof-v4")
            metered, modules, sdk = fixture.model()
            await fixture.collect(metered, modules, response.owned_input)
            self.assertEqual(fixture.stats["modelCalls"], 1)
