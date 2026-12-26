from __future__ import annotations

import contextlib
import hashlib
import hmac
import json
import tempfile
import time
import unittest
import uuid
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

from fastapi import HTTPException, Request
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver

from app import routes, security
from app.checkpoint import RunStore, WorkbenchRegistryError, thread_id_for
from app.scope import AuthorizedScope, ScopeDenied, scope_hash

FAKE_SECRET = "registry-test-only-secret"
FAKE_TOKEN = "registry-test-only-token"
FAKE_SETTINGS = SimpleNamespace(java_internal_token=FAKE_TOKEN, internal_signing_secret=FAKE_SECRET, nonce_skew_ms=300000)


def fake_scope(*, authorization_version: int = 1) -> AuthorizedScope:
    material = {
        "schemaVersion": 1, "grantId": "fake_grant", "actorUserId": 7, "sessionId": "fake_session", "runId": "fake_run",
        "bindingVersion": 1, "authorizationVersion": authorization_version, "sessionGeneration": 1,
        "chatIds": [101], "contactUserIds": [],
        "timeRange": {"fromInclusive": None, "toExclusive": None, "timeZone": "UTC"},
    }
    return AuthorizedScope.model_validate({**material, "scopeKey": scope_hash(material)})


def fake_request(
    raw: bytes, *, delivered: bytes | None = None, headers_override: dict[str, str] | None = None,
    path: str = security.WORKBENCH_STORE_ROUTE, query: bytes = b"", timestamp_ms: int | None = None,
) -> Request:
    timestamp = str(int(time.time() * 1000) if timestamp_ms is None else timestamp_ms)
    nonce = "fake_nonce_00000001"
    signed = "\n".join(("WB2", "POST", security.WORKBENCH_STORE_ROUTE, timestamp, nonce,
        hashlib.sha256(b"workbench-ledger").hexdigest(), "7", "fake_trace", hashlib.sha256(raw).hexdigest())) + "\n"
    headers = {
        "Authorization": "Bearer " + FAKE_TOKEN, "X-Internal-Service": "nexus-chat-backend",
        "X-Internal-Audience": "workbench-ledger", "X-Internal-Timestamp": timestamp, "X-Internal-Nonce": nonce,
        "X-Actor-User-Id": "7", "X-Trace-Id": "fake_trace",
        "X-Internal-Signature": hmac.new(FAKE_SECRET.encode(), signed.encode(), hashlib.sha256).hexdigest(),
    }
    if headers_override is not None:
        headers.update(headers_override)

    async def receive():
        return {"type": "http.request", "body": raw if delivered is None else delivered, "more_body": False}

    return Request({"type": "http", "method": "POST", "scheme": "http", "server": ("fake.invalid", 80),
        "path": path, "raw_path": path.encode(), "query_string": query,
        "headers": [(name.lower().encode(), value.encode()) for name, value in headers.items()]}, receive)


class WorkbenchRegisteredStoreTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.stack = contextlib.AsyncExitStack()
        self.addAsyncCleanup(self.stack.aclose)
        saver = await self.stack.enter_async_context(AsyncSqliteSaver.from_conn_string(":memory:"))
        self.fake_store = RunStore(saver)
        await self.fake_store._setup()
        self.scope = fake_scope()
        self.fake_scope_authority = AsyncMock(return_value=self.scope)

    def raw_body(self) -> bytes:
        return json.dumps({"actorUserId": 7, "sessionId": "fake_session", "runId": "fake_run",
            "traceId": "fake_trace", "scope": self.scope.model_dump(mode="json")}, separators=(",", ":")).encode()

    async def call_registry(self, raw: bytes):
        @contextlib.asynccontextmanager
        async def fake_open_store():
            yield self.fake_store

        with patch.object(security, "get_settings", return_value=FAKE_SETTINGS), \
                patch.object(routes, "open_run_store", fake_open_store), \
                patch.object(routes.ScopeClient, "validate", self.fake_scope_authority):
            authentication = await security.verify_workbench_ledger_signature(fake_request(raw))
            return await routes.register_workbench_run_store(authentication)

    async def register(self, *, nonce: str | None = None, trace: str = "fake_trace", scope: AuthorizedScope | None = None):
        now = int(time.time() * 1000)
        return await self.fake_store.register_workbench_route(7, "fake_session", "fake_run", trace,
            self.scope if scope is None else scope, nonce=uuid.uuid4().hex if nonce is None else nonce,
            request_raw_sha256=hashlib.sha256(b"fake authenticated request").hexdigest(),
            request_valid_until_ms=now + 300000, nonce_expires_at_ms=now + 600000)

    async def test_authenticated_route_returns_actual_store_row_and_raw_signature(self):
        raw = self.raw_body()
        response = await self.call_registry(raw)
        self.assertEqual(response.status_code, 200)
        body = json.loads(response.body)
        cursor = await self.fake_store.saver.conn.execute("SELECT store_id, ledger_owner_id FROM agent_workbench_store WHERE id = 1")
        identity = await cursor.fetchone()
        self.assertEqual((body["storeIdentity"]["storeId"], body["ledgerOwnerId"]), identity)
        self.assertEqual(body["invokeTraceId"], "fake_trace")
        self.fake_scope_authority.assert_awaited_once_with(self.scope)
        signed = "\n".join(("WBSR1", "200", security.WORKBENCH_STORE_ROUTE, "fake_nonce_00000001",
            hashlib.sha256(raw).hexdigest(), response.headers["X-Workbench-Metadata-Timestamp"],
            response.headers["X-Workbench-Metadata-Nonce"], hashlib.sha256(b"workbench-run-store-route").hexdigest(),
            "7", "fake_trace", hashlib.sha256(response.body).hexdigest())) + "\n"
        expected = hmac.new(FAKE_SECRET.encode(), signed.encode(), hashlib.sha256).hexdigest()
        self.assertEqual(response.headers["X-Workbench-Metadata-Signature"], expected)
        replay = await self.call_registry(raw)
        self.assertEqual(replay.status_code, 403)
        self.assertEqual(json.loads(replay.body), {"reason": "internal_replay"})

    async def test_physical_identity_and_route_survive_reopen(self):
        with tempfile.TemporaryDirectory(prefix="wb-fake-store-") as directory:
            database = str(Path(directory) / "fake.sqlite")
            identities = []
            for nonce in ("fake_reopen_nonce_01", "fake_reopen_nonce_02"):
                async with AsyncSqliteSaver.from_conn_string(database) as saver:
                    store = RunStore(saver)
                    await store._setup()
                    now = int(time.time() * 1000)
                    route = await store.register_workbench_route(7, "fake_session", "fake_run", "fake_trace", self.scope,
                        nonce=nonce, request_raw_sha256=hashlib.sha256(b"fake signed body").hexdigest(),
                        request_valid_until_ms=now + 300000, nonce_expires_at_ms=now + 600000)
                    identities.append((route.store_id, route.ledger_owner_id, route.registration_id))
            self.assertEqual(identities[0], identities[1])

    async def test_trace_scope_cas_and_nonce_replay_reject_without_replacing_route(self):
        first = await self.register(nonce="fake_persistent_nonce_01")
        with self.assertRaises(WorkbenchRegistryError) as replay:
            await self.register(nonce="fake_persistent_nonce_01")
        self.assertEqual((replay.exception.reason, replay.exception.status_code), ("internal_replay", 403))
        for trace, scope in (("other_trace", self.scope), ("fake_trace", fake_scope(authorization_version=2))):
            with self.subTest(trace=trace, authorization_version=scope.authorizationVersion):
                with self.assertRaises(WorkbenchRegistryError) as conflict:
                    await self.register(trace=trace, scope=scope)
                self.assertEqual(conflict.exception.reason, "registered_route_conflict")
        self.assertEqual((await self.register()).registration_id, first.registration_id)

    async def test_expired_route_is_not_renewed(self):
        first = await self.register()
        await self.fake_store.saver.conn.execute("UPDATE agent_workbench_registered_route SET expires_at_ms = ?",
            (int(time.time() * 1000) - 1,))
        await self.fake_store.saver.conn.commit()
        with self.assertRaises(WorkbenchRegistryError) as expired:
            await self.register()
        self.assertEqual(expired.exception.reason, "registered_route_expired")
        cursor = await self.fake_store.saver.conn.execute("SELECT registration_id FROM agent_workbench_registered_route")
        self.assertEqual((await cursor.fetchone())[0], first.registration_id)

    async def test_existing_legacy_claim_is_unchanged(self):
        await self.fake_store.saver.conn.execute(
            "INSERT INTO agent_runs(thread_id,run_id,actor_user_id,session_id,operation_type,created_at,updated_at,protocol,snapshot_json,attempt_id) VALUES(?,?,?,?,?,?,?,?,?,?)",
            (thread_id_for(7, "fake_run"), "fake_run", 7, "fake_session", "CHAT_REPLY", 1, 1, "legacy", "preserved", "old_attempt"))
        await self.fake_store.saver.conn.commit()
        with self.assertRaises(WorkbenchRegistryError) as claimed:
            await self.register()
        self.assertEqual(claimed.exception.reason, "registered_run_already_claimed")
        cursor = await self.fake_store.saver.conn.execute("SELECT protocol,snapshot_json,attempt_id FROM agent_runs")
        self.assertEqual(await cursor.fetchone(), ("legacy", "preserved", "old_attempt"))

    async def test_scope_revocation_and_unknown_owner_fields_do_not_register(self):
        self.fake_scope_authority.side_effect = ScopeDenied()
        denied = await self.call_registry(self.raw_body())
        self.assertEqual((denied.status_code, json.loads(denied.body)), (403, {"reason": "scope_denied"}))
        self.fake_scope_authority.reset_mock()
        for field in ("role", "attemptId", "storeIdentity", "lease"):
            material = json.loads(self.raw_body())
            material[field] = "fake untrusted owner"
            rejected = await self.call_registry(json.dumps(material).encode())
            self.assertEqual(rejected.status_code, 400)
        self.fake_scope_authority.assert_not_awaited()
        cursor = await self.fake_store.saver.conn.execute("SELECT COUNT(*) FROM agent_workbench_registered_route")
        self.assertEqual((await cursor.fetchone())[0], 0)

    async def test_duplicate_keys_and_non_strict_actor_reject(self):
        duplicate = self.raw_body().replace(b"{", b"{\"actorUserId\":7,", 1)
        self.assertEqual((await self.call_registry(duplicate)).status_code, 400)
        for actor in (True, 7.0, "7"):
            material = json.loads(self.raw_body())
            material["actorUserId"] = actor
            self.assertEqual((await self.call_registry(json.dumps(material).encode())).status_code, 400)
        self.fake_scope_authority.assert_not_awaited()

    async def test_wb2_raw_audience_actor_trace_path_time_and_model_header_tampering(self):
        raw = self.raw_body()
        requests = [
            fake_request(raw, delivered=raw + b" "),
            fake_request(raw, headers_override={"X-Internal-Audience": "workbench-summary-results"}),
            fake_request(raw, headers_override={"X-Actor-User-Id": "8"}),
            fake_request(raw, headers_override={"X-Trace-Id": "other_trace"}),
            fake_request(raw, headers_override={"X-Internal-Service": "nexus-agent-backend"}),
            fake_request(raw, headers_override={"X-Model-Provider": "fake"}),
            fake_request(raw, path=security.WORKBENCH_STORE_ROUTE + "/"),
            fake_request(raw, query=b"scope=other"),
            fake_request(raw, timestamp_ms=int(time.time() * 1000) - 300001),
        ]
        with patch.object(security, "get_settings", return_value=FAKE_SETTINGS):
            for request in requests:
                with self.subTest(headers=request.headers):
                    with self.assertRaises(HTTPException) as rejected:
                        await security.verify_workbench_ledger_signature(request)
                    self.assertEqual(rejected.exception.status_code, 403)

    async def test_raw_body_and_headers_have_exact_byte_limits(self):
        raw = self.raw_body()
        bounded = raw + b" " * (32768 - len(raw))
        self.assertEqual((await self.call_registry(bounded)).status_code, 200)
        requests = (fake_request(bounded + b" "),
            fake_request(raw, headers_override={"X-Fake-Padding": "x" * 32768}))
        with patch.object(security, "get_settings", return_value=FAKE_SETTINGS):
            for request in requests:
                with self.assertRaises(HTTPException) as rejected:
                    await security.verify_workbench_ledger_signature(request)
                self.assertEqual(rejected.exception.status_code, 413)

    async def test_unconfigured_shared_trust_rejects_without_model_key(self):
        unconfigured = SimpleNamespace(java_internal_token="", internal_signing_secret="", nonce_skew_ms=300000)
        with patch.object(security, "get_settings", return_value=unconfigured):
            with self.assertRaises(HTTPException) as rejected:
                await security.verify_workbench_ledger_signature(fake_request(self.raw_body()))
        self.assertEqual(rejected.exception.status_code, 503)
        self.assertEqual(rejected.exception.detail["reason"], "internal_trust_unavailable")
