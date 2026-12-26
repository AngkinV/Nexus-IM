"""Temporary SQLite and signed fake Java fixtures; no real service or model."""
from __future__ import annotations

import base64
import contextlib
import copy
import hashlib
import hmac
import json
import tempfile
import time
import unittest
import uuid
from dataclasses import replace
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch
from urllib.parse import urlsplit

from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

from app import checkpoint as checkpoint_module
from app.checkpoint import RunStore, WorkbenchRegistryError, thread_id_for
from app.efficiency import workbench_source_evidence as source_evidence
from app.efficiency import workbench_transport as transport_module
from app.efficiency.jcs import jcs_sha256
from app.efficiency.workbench_transport import (
    WorkbenchInputOwner, WorkbenchMcpContext, WorkbenchTransport, WorkbenchTransportError,
)
from app.schemas import InvokeRequest, Options, WorkbenchRunSnapshot
from app.scope import AuthorizedScope, scope_hash
from app.subagents.contracts import NotReady
from app.subagents.owner_adapters import WorkbenchSourceAdapter

NOW_MS = 1_800_000_000_000
RUN_ID = "a" * 32
ATTEMPT_ID = "b" * 32
RESUME_ID = "c" * 32
SECOND_RESUME_ID = "d" * 32
FAKE_TOKEN = "step-test-only-token"
FAKE_SECRET = "step-test-only-secret"
FAKE_SETTINGS = SimpleNamespace(java_internal_base_url="http://fake.invalid/internal/agent",
    java_internal_token=FAKE_TOKEN, internal_signing_secret=FAKE_SECRET, nonce_skew_ms=300000)


def vector_bytes(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def fake_scope(*, run_id=RUN_ID, chat_ids=(101, 102), authorization_version=1):
    material = {"schemaVersion": 1, "grantId": "fake-step-grant", "actorUserId": 7,
        "sessionId": "fake-step-session", "runId": run_id, "bindingVersion": 1,
        "authorizationVersion": authorization_version, "sessionGeneration": 1,
        "chatIds": list(chat_ids), "contactUserIds": [],
        "timeRange": {"fromInclusive": None, "toExclusive": None, "timeZone": "UTC"}}
    return AuthorizedScope.model_validate({**material, "scopeKey": scope_hash(material)})


def fake_config():
    config = {"configSchemaVersion": "wb-safe-config-v1", "taskSchemaVersion": "wb-task-2",
        "promptVersion": "wb-prompt-1", "pieceInstructionVersion": "wb-piece-render-v2",
        "outputSchemaVersion": "wb-summary-1", "outputLanguage": "auto",
        "visibilityPolicyVersion": "wb-visible-text-v1",
        "outputLimitPolicyVersion": "wb-output-limit-v1"}
    return {**config, "configHash": jcs_sha256(config)}


def fake_snapshot(scope):
    config = fake_config()
    options = Options().model_dump()
    access = ["caller.control-confirm", "manifest.open-existing", "manifest.validate",
        "manifest.coverage", "manifest.account", "role.system-resolve", "role.logical-resolve",
        "leases.acquire", "leases.renew", "refs.pin", "refs.renew"]
    control = {"definitionVersion": 1, "controlDefinitionId": "fake-control",
        "actorUserId": 7, "sessionId": "fake-step-session", "runId": RUN_ID,
        "controlNodeId": "coordinator-0", "controlAgentId": "coordinator",
        "nodePolicyKind": "control", "policyVersion": "wb-control-1",
        "authorizationScope": {"chatIds": scope.chatIds, "contactUserIds": scope.contactUserIds,
            "fromInclusiveMs": None, "toExclusiveMs": None, "timeZone": "UTC",
            "visibilityPolicyVersion": "wb-visible-text-v1"},
        "dataReadScope": None, "rawRead": False, "modelDispatch": False,
        "allowedAccessKinds": access, "manifestId": "fake-manifest",
        "configHash": config["configHash"], "catalogVersion": "wb-role-catalog-v1",
        "safeConfig": config, "createdAt": NOW_MS, "expiresAt": NOW_MS + 300000,
        "policyHash": jcs_sha256({"allowedAccessKinds": access, "rawRead": False, "modelDispatch": False}),
        "taskRequest": {"requestSchemaVersion": "wb-task-request-v1",
            "operationType": "CHAT_SUMMARY", "goals": ["summary"], "historyMode": "day1",
            "mediaPolicy": "metadata_only", "options": {"visibility": "SELF", **options}}}
    request = InvokeRequest.model_validate({"scope": scope, "traceId": "fake-invoke-trace",
        "actor": {"userId": 7}, "session": {"sessionId": "fake-step-session", "operationType": "CHAT_SUMMARY"},
        "input": {"text": "Explicit fake Workbench fixture"}, "options": options, "runId": RUN_ID,
        "workbench": {"version": 2, "executionMode": "auto", "goals": ["summary"],
            "historyMode": "day1", "mediaPolicy": "metadata_only", "roleProfileIds": []},
        "workbenchBootstrap": {"version": 2, "catalogVersion": "wb-role-catalog-v1",
            "defaultProviderId": None, "capabilities": [], "configHash": config["configHash"],
            "manifestId": "fake-manifest", "controlDefinition": control}})
    return WorkbenchRunSnapshot.model_validate({"protocol": "workbench-v2", "request": request,
        "model": None, "producerAttemptId": ATTEMPT_ID})


class FakeHeaders(dict):
    def get_list(self, name):
        return [value for key, value in self.items() if key.lower() == name.lower()]

    def multi_items(self):
        return tuple(self.items())


class FakeJavaClient:
    def __init__(self, java):
        self.java = java

    async def __aenter__(self):
        return self

    async def __aexit__(self, exception_type, exception, traceback):
        return False

    async def post(self, url, *, content, headers):
        return self.java.respond(url, content, headers)


class SignedFakeJava:
    def __init__(self, parent_scope):
        self.parent_scope = parent_scope.model_dump(mode="json")
        self.caller = {"actorUserId": 7, "sessionId": "fake-step-session", "runId": RUN_ID,
            "attemptId": ATTEMPT_ID, "agentId": "summarizer", "nodeId": "summary-0",
            "traceId": "fake-invoke-trace", "callerKind": "node", "manifestId": "fake-manifest",
            "projectionId": "fake-projection", "scope": fake_scope(chat_ids=(101,)).model_dump(mode="json")}
        self.binding_hash = "1" * 64
        self.partition_hash = "2" * 64
        self.expires_at = NOW_MS + 300000
        self.lease_expires_at = NOW_MS + 250000
        self.authority_version = 1
        self.permit_kind = "data"
        self.requests = []
        self.route = {"authorityKind": "unit_route", "routeVersion": 2, "actorUserId": 7,
            "sessionId": "fake-step-session", "runId": RUN_ID, "manifestId": "fake-manifest",
            "corpusViewId": "fake-corpus", "summaryIdentityHash": "3" * 64,
            "logicalNodeId": "summary-0", "summaryNodeId": "fake-summary-unit",
            "nodeTaskInputHash": "4" * 64, "unitDefinitionHash": "5" * 64,
            "unitRouteHash": "6" * 64, "logicalInputCoverage": [0],
            "issuedAt": NOW_MS, "expiresAt": NOW_MS + 260000}

    def client(self, **options):
        return FakeJavaClient(self)

    def unit_route_raw(self):
        signed = b"WBSQ1\n" + vector_bytes(self.route) + b"\n"
        return vector_bytes({**self.route, "routeSignature": hmac.new(
            FAKE_SECRET.encode(), signed, hashlib.sha256).hexdigest()})

    def role_body(self):
        binding = {"nodeId": self.caller["nodeId"], "agentId": self.caller["agentId"],
            "permitKind": "data", "validatedChildScope": self.caller["scope"],
            "authorizationPartitionHash": self.partition_hash, "projectionId": "fake-projection",
            "projectionVersion": 1, "authorityVersion": self.authority_version,
            "corpusViewId": "fake-corpus", "expiresAt": self.expires_at - 30000}
        role = {"nodeId": self.caller["nodeId"], "role": self.caller["agentId"],
            "profileId": 91, "profileVersion": 1, "promptSha256": digest(b"fake prompt"),
            "skillsHash": digest(b"[]"), "taskInputHash": self.route["nodeTaskInputHash"],
            "configHash": fake_config()["configHash"], "nodePolicyKind": "data"}
        return {"version": 2, "manifestId": "fake-manifest", "runId": RUN_ID,
            "attemptId": self.caller["attemptId"], "catalogVersion": "wb-role-catalog-v1",
            "safeConfig": fake_config(), "planPhase": "fake-plan-phase",
            "planSchemaVersion": "fake-plan-schema", "planHash": "7" * 64,
            "nodeBindingsHash": "8" * 64, "runtimeBindingHash": "9" * 64,
            "authorityVersion": self.authority_version, "bindings": [binding],
            "expiresAt": self.expires_at - 20000, "roleRuntime": [role]}

    def signed_response(self, path, request_nonce, request_raw, body, *, role=False, status=200):
        request = json.loads(request_raw)
        raw = vector_bytes(body)
        timestamp = str(int(time.time() * 1000))
        nonce = uuid.uuid4().hex
        audience = "workbench-role-runtime" if role else "workbench-source-receipt"
        prefix = "x-workbench-role-" if role else "x-workbench-metadata-"
        bundle = base64.b64encode(b"{\"fixture\":\"fake-no-model-dispatch\"}").decode() if role else ""
        material = ["WB2R" if role else "WBSR1", str(status), path, request_nonce, digest(request_raw),
            timestamp, nonce, digest(audience.encode()), str(request["actorUserId"]), request["traceId"], digest(raw)]
        if role:
            material.append(digest(bundle.encode()))
        signature = hmac.new(FAKE_SECRET.encode(), ("\n".join(material) + "\n").encode(), hashlib.sha256).hexdigest()
        headers = FakeHeaders({prefix + "timestamp": timestamp, prefix + "nonce": nonce,
            prefix + "audience": audience, prefix + "signature": signature, "content-type": "application/json"})
        if role:
            headers["x-model-bundle"] = bundle
        return SimpleNamespace(status_code=status, content=raw, headers=headers)

    def resign(self, response, body, *, role=False):
        signed = self.signed_response(response.path, response.request_nonce, response.request_raw, body, role=role)
        return replace(response, body=body, raw_body=signed.content, headers=signed.headers)

    def respond(self, url, raw, headers):
        parsed = urlsplit(url)
        assert not parsed.query and not parsed.fragment
        assert headers["Authorization"] == "Bearer " + FAKE_TOKEN
        assert headers["X-Internal-Service"] == "nexus-agent-backend"
        assert headers["X-Internal-Audience"] == "workbench"
        signed = "\n".join(["WB2", "POST", parsed.path, headers["X-Internal-Timestamp"],
            headers["X-Internal-Nonce"], digest(b"workbench"), headers["X-Actor-User-Id"],
            headers["X-Trace-Id"], digest(raw)]) + "\n"
        assert hmac.compare_digest(headers["X-Internal-Signature"],
            hmac.new(FAKE_SECRET.encode(), signed.encode(), hashlib.sha256).hexdigest())
        payload = json.loads(raw)
        self.requests.append({"path": parsed.path, "payload": payload, "raw": raw})
        role = parsed.path.endswith("/workbench/role-runtime/resolve")
        status = 200
        if parsed.path.endswith("/workbench/caller/validate"):
            assert payload == self.caller
            body = {"valid": True, "callerKind": "node", "permitKind": self.permit_kind,
                "callerBindingHash": self.binding_hash, "authorizationPartitionHash": self.partition_hash,
                "manifestId": "fake-manifest", "corpusViewId": "fake-corpus",
                "projectionId": "fake-projection", "projectionVersion": 1, "corpusVersion": 1,
                "authorityVersion": self.authority_version, "expiresAt": self.expires_at,
                "echoCaller": {key: self.caller[key] for key in ("actorUserId", "sessionId", "runId",
                    "attemptId", "agentId", "nodeId", "traceId")}}
        elif role:
            body = self.role_body()
        elif parsed.path.endswith("/workbench/leases/acquire"):
            body = {"leaseId": "fake-lease", "ownerToken": "fake-lease-owner-token",
                "leaseVersion": 1, "expiresAt": self.lease_expires_at, "kind": "execute"}
        elif parsed.path.endswith("/workbench/summary-input/verify"):
            status = 503
            body = {"error": "explicit fake Java consumer not installed"}
        else:
            raise AssertionError("Unexpected fake Java path: " + parsed.path)
        return self.signed_response(parsed.path, headers["X-Internal-Nonce"], raw, body, role=role, status=status)


class WorkbenchStepOwnerTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.directory = tempfile.TemporaryDirectory(prefix="workbench-step-owner-test-")
        self.addCleanup(self.directory.cleanup)
        self.patches = contextlib.ExitStack()
        self.addCleanup(self.patches.close)
        self.patches.enter_context(patch.object(checkpoint_module.time, "time", return_value=NOW_MS / 1000))
        self.patches.enter_context(patch.object(transport_module, "get_settings", return_value=FAKE_SETTINGS))
        self.scope = fake_scope()
        self.snapshot = fake_snapshot(self.scope)
        self.java = SignedFakeJava(self.scope)
        self.patches.enter_context(patch.object(transport_module.httpx2, "AsyncClient", self.java.client))
        self.transport = WorkbenchTransport()
        self.database = Path(self.directory.name) / "steps.sqlite"
        self.database_stack = contextlib.AsyncExitStack()
        self.addAsyncCleanup(self.close_store)
        await self.open_store()
        self.thread_id = thread_id_for(7, RUN_ID)

    async def open_store(self):
        saver = await self.database_stack.enter_async_context(AsyncSqliteSaver.from_conn_string(str(self.database)))
        self.store = RunStore(saver)
        await self.store._setup()

    async def close_store(self):
        await self.database_stack.aclose()

    async def reopen_store(self):
        await self.close_store()
        self.database_stack = contextlib.AsyncExitStack()
        await self.open_store()

    async def register_route(self, *, scope=None, trace="fake-invoke-trace"):
        scope = self.scope if scope is None else scope
        now = int(time.time() * 1000)
        return await self.store.register_workbench_route(7, "fake-step-session", scope.runId, trace, scope,
            nonce=uuid.uuid4().hex, request_raw_sha256=digest(vector_bytes(scope.model_dump(mode="json"))),
            request_valid_until_ms=now + 300000, nonce_expires_at_ms=now + 600000)

    async def claim(self):
        return await self.store.register(self.thread_id, RUN_ID, 7, "fake-step-session", "CHAT_SUMMARY",
                                         workbench_snapshot=self.snapshot)

    async def claim_registered(self):
        registration = await self.register_route()
        self.assertTrue(await self.claim())
        return registration

    async def context_and_owner(self):
        caller = copy.deepcopy(self.java.caller)
        context = await self.transport.confirm_caller(caller, actor_user_id=7, trace_id=caller["traceId"])
        role_request = {key: caller[key] for key in ("actorUserId", "sessionId", "runId",
            "attemptId", "traceId", "manifestId")}
        role = await self.transport.post("workbench/role-runtime/resolve",
            {**role_request, "scope": self.java.parent_scope}, actor_user_id=7, trace_id=caller["traceId"], role_runtime=True)
        lease = await self.transport.post("workbench/leases/acquire",
            {**caller, "kind": "execute", "holderId": "fake-runtime-holder"}, actor_user_id=7,
            trace_id=caller["traceId"], response_audience="workbench-source-receipt")
        return context, WorkbenchInputOwner(self.java.unit_route_raw(), role, lease)

    async def test_actual_claim_is_stable_after_reopen_and_registration_gc(self):
        registration = await self.claim_registered()
        stored = await self.store.get(self.thread_id)
        self.assertEqual(stored.snapshot_json, self.snapshot.model_dump_json())
        self.assertEqual(stored.attempt_id, ATTEMPT_ID)
        self.assertFalse(await self.claim())
        with patch.object(checkpoint_module.time, "time", return_value=(NOW_MS + 120001) / 1000):
            await self.register_route(scope=fake_scope(run_id="e" * 32), trace="fake-other-invoke")
            await self.reopen_store()
            context, owner = await self.context_and_owner()
            entered = await self.store.enter_workbench_step(self.transport, context, owner)
        accepted = json.loads(entered.record_json)["registeredRun"]
        self.assertEqual(accepted["registrationId"], registration.registration_id)
        self.assertEqual(accepted["storeId"], registration.store_id)
        self.assertEqual(accepted["ledgerOwnerId"], registration.ledger_owner_id)
        self.assertEqual(accepted["producerAttemptId"], ATTEMPT_ID)
        self.assertEqual((await self.store.get(self.thread_id)).snapshot_json, stored.snapshot_json)

    async def test_expired_unconsumed_registration_does_not_claim(self):
        await self.register_route()
        with patch.object(checkpoint_module.time, "time", return_value=(NOW_MS + 120000) / 1000):
            with self.assertRaisesRegex(WorkbenchRegistryError, "registered_route_expired"):
                await self.claim()
        self.assertIsNone(await self.store.get(self.thread_id))

    async def test_claim_without_registration_and_changed_scope_are_rejected(self):
        with self.assertRaisesRegex(WorkbenchRegistryError, "registered_run_store_route_missing"):
            await self.claim()
        await self.register_route(scope=fake_scope(chat_ids=(101,)))
        with self.assertRaisesRegex(WorkbenchRegistryError, "registered_scope_mismatch"):
            await self.claim()
        self.assertIsNone(await self.store.get(self.thread_id))

    async def test_legacy_claim_has_no_workbench_binding(self):
        self.assertTrue(await self.store.register(self.thread_id, RUN_ID, 7, "fake-step-session", "ASSISTANT_CHAT"))
        self.assertFalse(await self.store.register(self.thread_id, RUN_ID, 7, "fake-step-session", "ASSISTANT_CHAT"))
        record = await self.store.get(self.thread_id)
        self.assertEqual(record.protocol, "legacy")
        self.assertIsNone(record.snapshot_json)
        self.assertIsNone(record.attempt_id)
        cursor = await self.store.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_accepted_run")
        self.assertEqual((await cursor.fetchone())[0], 0)

    async def test_step_owner_allocates_seven_keys_and_keeps_signed_witnesses(self):
        await self.claim_registered()
        context, owner = await self.context_and_owner()
        capsule = context.headers["X-Agent-Workbench-Context"]
        capsule_body = json.loads(base64.urlsafe_b64decode(capsule + "=" * (-len(capsule) % 4)))
        self.assertEqual(capsule_body["expiresAtMs"], self.java.expires_at)
        entered = await self.store.enter_workbench_step(self.transport, context, owner)
        repeated = await self.store.enter_workbench_step(self.transport, context, owner)
        self.assertEqual(entered, repeated)
        self.assertEqual(set(entered.step_context), {"jobStepSeq", "stepId", "nodeId", "entryPhase",
            "inputVersion", "entryAttemptId", "epoch"})
        self.assertEqual(entered.step_context["entryPhase"], "summary_unit")
        self.assertEqual(entered.expires_at_ms, self.java.lease_expires_at)
        approved = await self.store.route_approved(entered)
        self.assertEqual(approved, await self.store.route_approved(approved))
        evidence = await self.store.workbench_step_evidence(actor_user_id=7, session_id="fake-step-session",
            run_id=RUN_ID, attempt_id=ATTEMPT_ID, agent_id="summarizer", node_id="summary-0",
            trace_id="fake-invoke-trace", step_id=entered.step_id)
        self.assertEqual(evidence["state"], "approved_input")
        self.assertEqual(base64.b64decode(evidence["unitRouteRaw"]), owner.unit_route_raw)
        self.assertEqual(base64.b64decode(evidence["callerRequestRaw"]), context.response.request_raw)
        self.assertEqual(evidence["newCallApproval"], "not_provided")
        self.assertNotIn("ownerToken", json.dumps(evidence))
        self.assertNotIn("x-model-bundle", json.dumps(evidence))
        with self.assertRaisesRegex(WorkbenchRegistryError, "workbench_step_caller_mismatch"):
            await self.store.workbench_step_evidence(actor_user_id=7, session_id="fake-step-session", run_id=RUN_ID,
                attempt_id=ATTEMPT_ID, agent_id="coordinator", node_id="summary-0",
                trace_id="fake-invoke-trace", step_id=entered.step_id)

    async def test_resume_attempt_epoch_cas_and_unknown_call_are_preserved(self):
        await self.claim_registered()
        snapshot_json = (await self.store.get(self.thread_id)).snapshot_json
        await self.store.claim_call(self.thread_id, "fake-call", "fake-fingerprint", ATTEMPT_ID)
        context, owner = await self.context_and_owner()
        first = await self.store.enter_workbench_step(self.transport, context, owner)
        with self.assertRaisesRegex(WorkbenchRegistryError, "workbench_step_entry_conflict"):
            await self.store.route_approved(replace(first, epoch=first.epoch + 1))
        for attempt, trace, expected_epoch in ((RESUME_ID, "fake-resume-trace", 2),
                                               (SECOND_RESUME_ID, "fake-second-resume", 3)):
            await self.store.start_workbench_attempt(self.thread_id, "fake-step-session", attempt)
            self.java.caller.update(attemptId=attempt, traceId=trace)
            context, owner = await self.context_and_owner()
            entered = await self.store.enter_workbench_step(self.transport, context, owner)
            self.assertEqual(entered.epoch, expected_epoch)
            self.assertEqual(entered.job_step_seq, expected_epoch)
            self.assertEqual(entered.step_context["entryAttemptId"], attempt)
            record = json.loads(entered.record_json)
            self.assertEqual(record["registeredRun"]["producerAttemptId"], ATTEMPT_ID)
            self.assertEqual(record["callObservations"][0]["status"], "unknown")
            self.assertEqual(record["newCallApproval"], "not_provided")
            self.assertEqual((await self.store.call_state(self.thread_id, "fake-call",
                "fake-fingerprint", attempt))["status"], "unknown")
        with self.assertRaisesRegex(WorkbenchRegistryError, "workbench_attempt_retired"):
            await self.store.start_workbench_attempt(self.thread_id, "fake-step-session", ATTEMPT_ID)
        with self.assertRaisesRegex(WorkbenchRegistryError, "workbench_step_not_current"):
            await self.store.route_approved(first)
        self.assertEqual((await self.store.get(self.thread_id)).snapshot_json, snapshot_json)

    async def test_conflicting_authenticated_route_does_not_replace_existing_step(self):
        await self.claim_registered()
        context, owner = await self.context_and_owner()
        first = await self.store.enter_workbench_step(self.transport, context, owner)
        self.java.route["unitDefinitionHash"] = "f" * 64
        changed = replace(owner, unit_route_raw=self.java.unit_route_raw())
        with self.assertRaisesRegex(WorkbenchRegistryError, "workbench_step_entry_conflict"):
            await self.store.enter_workbench_step(self.transport, context, changed)
        self.assertEqual((await self.store.route_approved(first)).unit_route_raw, owner.unit_route_raw)

    async def test_missing_caller_owner_role_route_or_lease_is_precise(self):
        await self.claim_registered()
        context, owner = await self.context_and_owner()
        unsigned_context = WorkbenchMcpContext(context.caller_request, context.caller_binding_hash,
            context.authorization_partition_hash, context.headers)
        cases = [(unsigned_context, owner, "workbench_caller_witness_missing"),
            (context, None, "workbench_step_owner_missing"),
            (context, replace(owner, unit_route_raw=None), "workbench_signed_unit_route_missing"),
            (context, replace(owner, role_response=None), "workbench_role_runtime_missing"),
            (context, replace(owner, lease_response=None), "workbench_execution_lease_missing")]
        for candidate, candidate_owner, reason in cases:
            with self.subTest(reason=reason), self.assertRaisesRegex(WorkbenchTransportError, reason):
                await self.store.enter_workbench_step(self.transport, candidate, candidate_owner)

    async def test_raw_status_path_nonce_time_audience_and_account_tampering_reject(self):
        await self.claim_registered()
        context, owner = await self.context_and_owner()
        response = context.response
        audience = {**response.headers, "x-workbench-metadata-audience": "wrong-audience"}
        timestamp = {**response.headers, "x-workbench-metadata-timestamp": str(NOW_MS - 300001)}
        cases = [replace(context, response=replace(response, raw_body=response.raw_body + b" ")),
            replace(context, response=replace(response, request_raw=response.request_raw + b" ")),
            replace(context, response=replace(response, status_code=503)),
            replace(context, response=replace(response, path="/wrong-path")),
            replace(context, response=replace(response, request_nonce="f" * 32)),
            replace(context, response=replace(response, headers=audience)),
            replace(context, response=replace(response, headers=timestamp)),
            replace(context, caller_request={**context.caller_request, "actorUserId": 8}),
            replace(context, caller_request={**context.caller_request, "traceId": "foreign-trace"})]
        previous_calls = len(self.java.requests)
        for candidate in cases:
            with self.subTest(candidate=candidate.response.path), self.assertRaises(WorkbenchTransportError):
                await self.store.enter_workbench_step(self.transport, candidate, owner)
        self.assertEqual(len(self.java.requests), previous_calls)

    async def test_route_tamper_expiry_foreign_actor_and_retired_attempt_reject(self):
        await self.claim_registered()
        context, owner = await self.context_and_owner()
        changed = json.loads(owner.unit_route_raw)
        changed["actorUserId"] = 8
        with self.assertRaisesRegex(WorkbenchTransportError, "internal_signature_invalid"):
            await self.store.enter_workbench_step(self.transport, context, replace(owner, unit_route_raw=vector_bytes(changed)))
        original = copy.deepcopy(self.java.route)
        for fields in ({"expiresAt": NOW_MS}, {"actorUserId": 8}):
            self.java.route = {**original, **fields}
            with self.assertRaisesRegex(WorkbenchTransportError, "workbench_signed_unit_route_changed_or_expired"):
                await self.store.enter_workbench_step(self.transport, context, replace(owner, unit_route_raw=self.java.unit_route_raw()))
        self.java.route = original
        await self.store.start_workbench_attempt(self.thread_id, "fake-step-session", RESUME_ID)
        with self.assertRaisesRegex(WorkbenchRegistryError, "workbench_attempt_retired"):
            await self.store.enter_workbench_step(self.transport, context, owner)

    async def test_signed_parent_scope_child_role_bundle_and_lease_changes_reject(self):
        await self.claim_registered()
        context, owner = await self.context_and_owner()
        role_body = copy.deepcopy(owner.role_response.body)
        role_body["bindings"][0]["validatedChildScope"] = self.scope.model_dump(mode="json")
        changed_role = self.java.resign(owner.role_response, role_body, role=True)
        with self.assertRaisesRegex(WorkbenchTransportError, "workbench_role_binding_changed"):
            await self.store.enter_workbench_step(self.transport, context, replace(owner, role_response=changed_role))
        role_body = copy.deepcopy(owner.role_response.body)
        role_body["roleRuntime"][0]["role"] = "coordinator"
        with self.assertRaisesRegex(WorkbenchTransportError, "workbench_role_binding_changed"):
            await self.store.enter_workbench_step(self.transport, context,
                replace(owner, role_response=self.java.resign(owner.role_response, role_body, role=True)))
        bundle_headers = {**owner.role_response.headers, "x-model-bundle": base64.b64encode(b"[]").decode()}
        with self.assertRaisesRegex(WorkbenchTransportError, "internal_signature_invalid"):
            await self.store.enter_workbench_step(self.transport, context,
                replace(owner, role_response=replace(owner.role_response, headers=bundle_headers)))
        with self.assertRaisesRegex(WorkbenchTransportError, "workbench_execution_lease_witness_missing"):
            await self.store.enter_workbench_step(self.transport, context,
                replace(owner, lease_response=replace(owner.lease_response, headers={})))
        lease_body = {**owner.lease_response.body, "expiresAt": NOW_MS}
        with self.assertRaisesRegex(WorkbenchTransportError, "workbench_step_authority_expired"):
            await self.store.enter_workbench_step(self.transport, context,
                replace(owner, lease_response=self.java.resign(owner.lease_response, lease_body)))
        self.java.parent_scope = fake_scope(authorization_version=2).model_dump(mode="json")
        context, owner = await self.context_and_owner()
        with self.assertRaisesRegex(WorkbenchRegistryError, "workbench_registered_scope_changed"):
            await self.store.enter_workbench_step(self.transport, context, owner)

    async def test_fresh_revocation_and_control_caller_cannot_enter_data_step(self):
        await self.claim_registered()
        context, owner = await self.context_and_owner()
        self.java.binding_hash = "f" * 64
        with self.assertRaisesRegex(WorkbenchTransportError, "caller_identity_mismatch"):
            await self.store.enter_workbench_step(self.transport, context, owner)
        self.java.binding_hash = context.caller_binding_hash
        self.java.permit_kind = "control"
        with self.assertRaisesRegex(WorkbenchTransportError, "control_access_denied"):
            await self.store.enter_workbench_step(self.transport, context, owner)

    async def test_adapter_uses_material_source_refs_and_persisted_step_then_keeps_refusal(self):
        await self.claim_registered()
        context, owner = await self.context_and_owner()
        text = "Explicit fixture 文本"
        raw_text = text.encode("utf-8")
        source = source_evidence.SourceRef(101, 11, 1, digest(raw_text), 0, len(raw_text)).to_dict()
        raw_bindings = [{"sourceIndex": 0, "logicalInputRefIndex": 0, "source": source}]
        parents = [{"summaryNodeId": "fake-parent", "inputVerificationId": "fake-parent-receipt"}]
        material = source_evidence.InputMaterial(vector_bytes({"fixture": "input-frame"}),
            vector_bytes({"modelInputSemanticHash": "e" * 64}), vector_bytes([source]), vector_bytes(parents),
            "fake-reader", (text,), (), (), "fake-system", "fake-piece")
        fields = material.verification_fields()
        self.assertEqual(fields["sourceMembers"], [source])
        self.assertEqual(fields["parentResultBindings"], parents)
        adapter = WorkbenchSourceAdapter(self.transport, run_store=self.store)
        with patch.object(source_evidence, "build_input_material", return_value=material), \
                self.assertRaisesRegex(NotReady, "workbench_http_503"):
            await adapter.verify_input(context, owner=owner, ingredients=SimpleNamespace(unit_kind="summary"),
                raw_bindings=raw_bindings, received_facts=(), snapshot_ids=["fake-snapshot"])
        request = self.java.requests[-1]["payload"]
        self.assertEqual(request["sourceMembers"], [source])
        self.assertNotEqual(request["sourceMembers"], raw_bindings)
        self.assertEqual(request["parentResultBindings"], parents)
        self.assertEqual(request["inputSemanticProof"], material.proof)
        self.assertEqual(request["readerId"], material.reader_id)
        self.assertEqual(request["stepContext"]["entryAttemptId"], ATTEMPT_ID)
        self.assertEqual(request["stepContext"]["entryPhase"], "summary_unit")
        self.assertEqual(request["unitRouteHash"], self.java.route["unitRouteHash"])
        evidence = await self.store.workbench_step_evidence(actor_user_id=7, session_id="fake-step-session",
            run_id=RUN_ID, attempt_id=ATTEMPT_ID, agent_id="summarizer", node_id="summary-0",
            trace_id="fake-invoke-trace", step_id=request["stepContext"]["stepId"])
        self.assertEqual(evidence["state"], "approved_input")
        self.assertEqual(evidence["newCallApproval"], "not_provided")

    async def test_adapter_without_owned_store_rejects_before_transport(self):
        adapter = WorkbenchSourceAdapter(self.transport)
        previous_calls = len(self.java.requests)
        with self.assertRaisesRegex(NotReady, "registered_run_store_route_missing"):
            await adapter.verify_input(None, owner=WorkbenchInputOwner(None, None, None), ingredients=None,
                raw_bindings=(), received_facts=(), snapshot_ids=())
        self.assertEqual(len(self.java.requests), previous_calls)

    async def test_shorter_fresh_authority_does_not_reuse_old_step_expiry(self):
        await self.claim_registered()
        context, owner = await self.context_and_owner()
        entered = await self.store.enter_workbench_step(self.transport, context, owner)
        self.java.expires_at = entered.expires_at_ms - 1
        with self.assertRaisesRegex(WorkbenchRegistryError, "workbench_step_entry_conflict"):
            await self.store.enter_workbench_step(self.transport, context, owner)

    async def test_unconfigured_trust_rejects_before_fake_http(self):
        transport = WorkbenchTransport(internal_token="", signing_secret="")
        previous_calls = len(self.java.requests)
        with self.assertRaisesRegex(WorkbenchTransportError, "internal_trust_unavailable"):
            await transport.confirm_caller(self.java.caller, actor_user_id=7, trace_id="fake-invoke-trace")
        self.assertEqual(len(self.java.requests), previous_calls)
