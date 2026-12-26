"""Signed fake HTTP and real temporary SQLite fixtures; source-only delivery."""
from __future__ import annotations

import base64
import contextlib
import copy
import hashlib
import hmac
import json
import tempfile
import unittest
import uuid
from dataclasses import astuple
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from fastapi import HTTPException, Request
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

from app import checkpoint as checkpoint_module, routes, security
from app.checkpoint import RunStore, thread_id_for
from app.efficiency import workbench_transport as transport_module
from app.efficiency.workbench_transport import WorkbenchInputOwner, WorkbenchTransport
from test_workbench_step_owner import (
    NOW_MS, RUN_ID, ATTEMPT_ID, FAKE_SETTINGS, FAKE_SECRET, FAKE_TOKEN,
    SignedFakeJava, digest, fake_scope, fake_snapshot, vector_bytes,
)


def signed_request(raw, *, path=security.WORKBENCH_STEP_ROUTE, delivered=None, nonce=None, extra_headers=(), query=b""):
    nonce = uuid.uuid4().hex if nonce is None else nonce
    timestamp = str(NOW_MS)
    signed = "\n".join(("WB2", "POST", path, timestamp, nonce, digest(b"workbench-ledger"),
        "7", "fake-invoke-trace", digest(raw))) + "\n"
    headers = {"Authorization": "Bearer " + FAKE_TOKEN, "X-Internal-Service": "nexus-chat-backend",
        "X-Internal-Audience": "workbench-ledger", "X-Internal-Timestamp": timestamp,
        "X-Internal-Nonce": nonce, "X-Actor-User-Id": "7", "X-Trace-Id": "fake-invoke-trace",
        "X-Internal-Signature": hmac.new(FAKE_SECRET.encode(), signed.encode(), hashlib.sha256).hexdigest()}

    async def receive():
        return {"type": "http.request", "body": raw if delivered is None else delivered, "more_body": False}

    return Request({"type": "http", "method": "POST", "scheme": "http", "server": ("fake.invalid", 80),
        "path": path, "raw_path": path.encode(), "query_string": query,
        "headers": [(name.lower().encode(), value.encode()) for name, value in headers.items()] + list(extra_headers)}, receive)


class WorkbenchStepQueryTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.stack = contextlib.AsyncExitStack()
        self.addAsyncCleanup(self.stack.aclose)
        directory = self.stack.enter_context(tempfile.TemporaryDirectory(prefix="workbench-query-test-"))
        self.stack.enter_context(patch.object(checkpoint_module.time, "time", return_value=NOW_MS / 1000))
        self.stack.enter_context(patch.object(security, "get_settings", return_value=FAKE_SETTINGS))
        self.stack.enter_context(patch.object(transport_module, "get_settings", return_value=FAKE_SETTINGS))
        self.scope = fake_scope()
        self.java = SignedFakeJava(self.scope)
        self.stack.enter_context(patch.object(transport_module.httpx2, "AsyncClient", self.java.client))
        saver = await self.stack.enter_async_context(AsyncSqliteSaver.from_conn_string(str(Path(directory) / "query.sqlite")))
        self.store = RunStore(saver)
        await self.store._setup()
        self.registration = await self.store.register_workbench_route(7, "fake-step-session", RUN_ID, "fake-invoke-trace",
            self.scope, nonce=uuid.uuid4().hex, request_raw_sha256=digest(b"explicit registered fixture"),
            request_valid_until_ms=NOW_MS + 300000, nonce_expires_at_ms=NOW_MS + 600000)
        self.thread_id = thread_id_for(7, RUN_ID)
        self.assertTrue(await self.store.register(self.thread_id, RUN_ID, 7, "fake-step-session", "CHAT_SUMMARY",
            workbench_snapshot=fake_snapshot(self.scope)))
        transport = WorkbenchTransport()
        caller = self.java.caller
        self.context = await transport.confirm_caller(caller, actor_user_id=7, trace_id=caller["traceId"])
        role = await transport.post("workbench/role-runtime/resolve", {**caller, "scope": self.scope.model_dump(mode="json")},
            actor_user_id=7, trace_id=caller["traceId"], role_runtime=True)
        lease = await transport.post("workbench/leases/acquire", {**caller, "kind": "execute", "holderId": "fake-runtime-holder"},
            actor_user_id=7, trace_id=caller["traceId"], response_audience="workbench-source-receipt")
        self.owner = WorkbenchInputOwner(self.java.unit_route_raw(), role, lease)
        self.entered = await self.store.enter_workbench_step(transport, self.context, self.owner)
        self.approved = await self.store.route_approved(self.entered)

        @contextlib.asynccontextmanager
        async def fake_open_store():
            yield self.store

        async def fake_validate(scope):
            self.assertFalse(self.store.saver.lock.locked())
            self.assertFalse(self.store.saver.conn.in_transaction)
            return scope

        self.stack.enter_context(patch.object(routes, "open_run_store", fake_open_store))
        self.stack.enter_context(patch.object(routes, "ScopeClient", return_value=SimpleNamespace(validate=fake_validate)))

    def body(self):
        caller = self.java.caller
        return {**{key: caller[key] for key in ("actorUserId", "sessionId", "runId", "attemptId", "agentId", "nodeId", "traceId")},
            "scope": caller["scope"], "manifestId": caller["manifestId"], "projectionId": caller["projectionId"],
            "storeIdentity": {"identityVersion": 1, "issuer": "nexus-agent-backend", "storeId": self.registration.store_id},
            "ledgerOwnerId": self.registration.ledger_owner_id, "summaryNodeId": self.entered.summary_node_id,
            "unitRouteHash": self.entered.unit_route_hash, "stepContext": self.entered.step_context}

    async def call(self, body=None, *, raw=None, nonce=None):
        raw = vector_bytes(self.body() if body is None else body) if raw is None else raw
        auth = await security.verify_workbench_step_signature(signed_request(raw, nonce=nonce))
        response = await routes.query_workbench_step(auth)
        self.assert_signature(response, auth)
        return response, auth

    def assert_signature(self, response, auth):
        headers = response.headers
        material = "\n".join(("WBSR1", str(response.status_code), security.WORKBENCH_STEP_ROUTE, auth.nonce, auth.raw_sha256,
            headers["X-Workbench-Metadata-Timestamp"], headers["X-Workbench-Metadata-Nonce"],
            digest(b"workbench-step-evidence"), str(auth.actor_user_id), auth.trace_id, digest(response.body))) + "\n"
        self.assertEqual(headers["X-Workbench-Metadata-Audience"], "workbench-step-evidence")
        self.assertEqual(headers["X-Workbench-Metadata-Signature"],
            hmac.new(FAKE_SECRET.encode(), material.encode(), hashlib.sha256).hexdigest())
        self.assertLessEqual(len(response.body), 32768)

    async def test_dispatch_query_preserves_actual_caller_nonce_and_raw_evidence(self):
        response, auth = await self.call()
        self.assertEqual(response.status_code, 200)
        body = json.loads(response.body)
        self.assertEqual(body["callerRequestNonce"], self.approved.caller_request_nonce)
        self.assertNotEqual(body["callerRequestNonce"], auth.nonce)
        self.assertNotEqual(body["callerRequestNonce"], self.owner.lease_response.request_nonce)
        self.assertNotEqual(body["callerRequestNonce"], response.headers["X-Workbench-Metadata-Nonce"])
        self.assertEqual(base64.b64decode(body["callerRequestRaw"]), self.approved.caller_request_raw)
        self.assertEqual(base64.b64decode(body["callerResponseRaw"]), self.approved.caller_response_raw)
        self.assertEqual(body["verificationPhase"], "dispatch")
        self.assertIsNone(body["originalInputVerificationId"])
        self.assertEqual(body["completionEvidence"], "not_provided")
        self.assertEqual(body["jobCompletion"], "not_provided")
        self.assertNotIn("ownerToken", response.body.decode())
        self.assertNotIn("x-model-bundle", response.body.decode())

    async def test_real_time_call_ledger_not_entry_snapshot_and_no_absent_inference(self):
        await self.store.claim_call(self.thread_id, "fake-older-call", "fake-old-fingerprint", "f" * 32)
        await self.store.claim_call(self.thread_id, "fake-current-call", "fake-fingerprint", ATTEMPT_ID)
        response, auth = await self.call()
        states = {entry["callId"]: entry for entry in json.loads(response.body)["callObservations"]}
        self.assertEqual(states["fake-older-call"]["state"], "unknown")
        self.assertEqual(states["fake-current-call"]["state"], "inflight")
        self.assertEqual(states["fake-current-call"]["durableResultKinds"], [])
        self.assertEqual(json.loads(response.body)["newCallApproval"], "not_provided")

    async def test_replay_nonce_is_persistent_and_errors_are_signed(self):
        nonce = uuid.uuid4().hex
        self.assertEqual((await self.call(nonce=nonce))[0].status_code, 200)
        response, auth = await self.call(nonce=nonce)
        self.assertEqual(response.status_code, 403)
        self.assertEqual(json.loads(response.body)["reason"], "internal_replay")

    async def test_store_scope_seven_keys_epoch_and_route_tampering_reject(self):
        base = self.body()
        cases = [{**base, "actorUserId": 8}, {**base, "attemptId": "e" * 32}, {**base, "agentId": "coordinator"},
            {**base, "nodeId": "foreign-node"}, {**base, "runId": "e" * 32}, {**base, "sessionId": "foreign-session"},
            {**base, "traceId": "foreign-trace"}, {**base, "manifestId": "foreign-manifest"},
            {**base, "scope": fake_scope(chat_ids=(101,), authorization_version=2).model_dump(mode="json")},
            {**base, "storeIdentity": {**base["storeIdentity"], "storeId": "foreign-store"}},
            {**base, "ledgerOwnerId": "foreign-ledger"}, {**base, "unitRouteHash": "0" * 64},
            {**base, "stepContext": {**base["stepContext"], "epoch": 2}},
            {**base, "stepContext": {**base["stepContext"], "inputVersion": "0" * 64}}]
        for candidate in cases:
            with self.subTest(candidate=candidate["runId"]):
                response, auth = await self.call(candidate)
                self.assertNotEqual(response.status_code, 200)

    async def test_notapproved_expired_and_retired_steps_reject(self):
        await self.store.saver.conn.execute("UPDATE agent_workbench_step SET state=? WHERE step_id=?", ("entered", self.approved.step_id))
        await self.store.saver.conn.commit()
        self.assertEqual(json.loads((await self.call())[0].body)["reason"], "workbench_step_not_approved")
        await self.store.saver.conn.execute("UPDATE agent_workbench_step SET state=?,expires_at_ms=? WHERE step_id=?",
            ("approved_input", NOW_MS, self.approved.step_id))
        await self.store.saver.conn.commit()
        self.assertEqual(json.loads((await self.call())[0].body)["reason"], "workbench_step_expired_or_retired")

    async def test_old_row_nonce_migration_never_invents_or_overwrites_witness(self):
        values = astuple(self.approved)[:-1]
        await self.store.saver.conn.execute("DROP TABLE agent_workbench_step")
        await self.store.saver.conn.execute("CREATE TABLE agent_workbench_step (thread_id TEXT,job_step_seq INTEGER,step_id TEXT,"
            "node_id TEXT,summary_node_id TEXT,entry_attempt_id TEXT,epoch INTEGER,unit_route_hash TEXT,expires_at_ms INTEGER,"
            "state TEXT,record_json TEXT,unit_route_raw BLOB,caller_request_raw BLOB,caller_response_raw BLOB,caller_headers_json TEXT)")
        await self.store.saver.conn.execute("INSERT INTO agent_workbench_step VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", values)
        await self.store.saver.conn.commit()
        await self.store._setup()
        cursor = await self.store.saver.conn.execute("SELECT caller_request_nonce,caller_response_raw FROM agent_workbench_step")
        row = await cursor.fetchone()
        self.assertIsNone(row[0])
        self.assertEqual(row[1], self.approved.caller_response_raw)
        response, auth = await self.call()
        self.assertEqual(json.loads(response.body)["reason"], "workbench_step_caller_nonce_not_provided")

    async def test_raw_path_query_duplicate_headers_and_model_headers_reject_before_store(self):
        raw = vector_bytes(self.body())
        requests = [signed_request(raw, delivered=raw + b" "), signed_request(raw, path="/wrong"),
            signed_request(raw, query=b"extra=1"), signed_request(raw, extra_headers=((b"x-trace-id", b"duplicate"),)),
            signed_request(raw, extra_headers=((b"x-model-name", b"fake-model"),))]
        for request in requests:
            with self.assertRaises(HTTPException):
                await security.verify_workbench_step_signature(request)

    async def test_duplicate_json_and_strict_integer_errors_are_signed(self):
        raw = vector_bytes(self.body())
        response, auth = await self.call(raw=raw[:-1] + b",\"actorUserId\":7}")
        self.assertEqual(response.status_code, 400)
        body = self.body()
        body["stepContext"]["epoch"] = True
        self.assertEqual((await self.call(body))[0].status_code, 400)

    async def test_request_body_and_header_exact_limits_and_signed_response_limit(self):
        raw = vector_bytes(self.body())
        self.assertEqual((await self.call(raw=raw + b" " * (32768 - len(raw))))[0].status_code, 200)
        with self.assertRaises(HTTPException):
            await security.verify_workbench_step_signature(signed_request(raw + b" " * (32769 - len(raw))))
        request = signed_request(raw)
        used = sum(len(name) + len(value) + 4 for name, value in request.scope["headers"])
        request.scope["headers"].append((b"x-padding", b"x" * (32768 - used - len(b"x-padding") - 4)))
        await security.verify_workbench_step_signature(request)
        request = signed_request(raw, extra_headers=((b"x-padding", b"x" * 32768),))
        with self.assertRaises(HTTPException):
            await security.verify_workbench_step_signature(request)
        auth = await security.verify_workbench_step_signature(signed_request(raw))
        response = routes._workbench_step_response(auth, {"fixture": "x" * 32768}, 200)
        self.assertEqual(response.status_code, 413)
        self.assert_signature(response, auth)

    async def test_original_registration_and_legacy_signature_shapes_remain(self):
        raw = b"{\"fixture\":\"legacy\"}"
        auth = await security.verify_workbench_ledger_signature(signed_request(raw, path=security.WORKBENCH_STORE_ROUTE))
        self.assertEqual(auth.raw_body, raw)
        nonce = uuid.uuid4().hex
        self.addCleanup(security._seen_nonces.pop, nonce, None)
        legacy_signature = hmac.new(FAKE_SECRET.encode(), f"{NOW_MS}.{nonce}.{digest(raw)}".encode(), hashlib.sha256).hexdigest()
        settings = SimpleNamespace(**vars(FAKE_SETTINGS), expected_caller="nexus-chat-backend")
        with patch.object(security, "get_settings", return_value=settings):
            accepted = await security.verify_internal_signature(signed_request(raw), x_internal_service="nexus-chat-backend",
                x_internal_timestamp=str(NOW_MS), x_internal_nonce=nonce, x_internal_signature=legacy_signature,
                x_trace_id="fake-invoke-trace", x_actor_user_id="7", x_model_provider=None, x_model_base_url=None,
                x_model_name=None, x_model_api_key=None)
        self.assertIsInstance(accepted, dict)
