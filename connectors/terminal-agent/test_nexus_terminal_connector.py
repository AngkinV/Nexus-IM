"""Offline regression source only: Unicode wire limits and bounded observation rounds."""
import importlib.util
import io
import json
import os
import time
from contextlib import redirect_stderr
from pathlib import Path
from unittest import TestCase
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location("terminal_connector_under_test", Path(__file__).with_name("nexus_terminal_connector.py"))
connector = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(connector)


class TerminalConnectorTest(TestCase):
    def test_target_reports_explicit_product(self):
        self.assertEqual("codex", connector.thread_snapshot({"id": "thread_1", "turns": []}, "instance_1")["product"])

    def test_name_and_event_utf16_boundaries_preserve_whole_characters(self):
        for limit in (connector.MAX_NAME_UNITS, connector.MAX_EVENT_TEXT_UNITS):
            for value, expected in (("a" * limit, "a" * limit),
                                    ("😀" * (limit // 2), "😀" * (limit // 2)),
                                    ("a" * (limit - 1) + "😀", "a" * (limit - 1)),
                                    ("a" * (limit - 2) + "😀z", "a" * (limit - 2) + "😀")):
                with self.subTest(limit=limit, units=len(value.encode("utf-16-le")) // 2):
                    if limit == connector.MAX_NAME_UNITS:
                        actual = connector.thread_snapshot({"id": "thread_1", "name": value, "turns": []}, "instance_1")["name"]
                    else:
                        actual = connector.event_report("thread_1", "instance_1", 1, "item/agentMessage/delta",
                                                        {"threadId": "thread_1", "turnId": "turn_1", "delta": value})["text"]
                    self.assertEqual(expected, actual)
                    self.assertLessEqual(len(actual.encode("utf-16-le")) // 2, limit)

    def test_malformed_unicode_is_rejected_even_beyond_the_cut(self):
        for value in ("\ud800", "\udc00", "a" * 5000 + "\ud800"):
            with self.subTest(value_length=len(value)), self.assertRaises(UnicodeError):
                connector.scrub_text(value)

    def test_cached_list_round_stays_inside_one_deadline_without_unknown_rpcs(self):
        now = [0.0]
        ids = [f"thread_{i}" for i in range(16)]
        known = {thread_id: {"id": thread_id, "turns": [], "_listed": True} for thread_id in ids}
        with patch.object(connector.time, "monotonic", side_effect=lambda: now[0]):
            result = connector.read_round(ids, 5.0, known)
        self.assertEqual(ids, list(result))
        self.assertTrue(all(row["taskState"] == "unknown" for row in
                            (connector.thread_snapshot(known[t], "instance_1") for t in ids)))
        self.assertEqual(15, connector.READ_ROUND_SECONDS + connector.NEXUS_TIMEOUT_SECONDS + connector.LEASE_MARGIN_SECONDS)

    def test_over_budget_round_pauses_unknown_with_gap_without_exchange_or_replay(self):
        now, posts, methods = [0.0], [], []
        buffer = connector.EventBuffer()

        class Socket:
            sock = object()
            closed = False
            control_authorized = False
            control_transport_allowed = True

            def connect(self):
                pass

            def notify(self, method):
                pass

            def request(self, method, params, deadline=None):
                methods.append(method)
                if method == "initialize":
                    return {"userAgent": "fixture-codex", "codexHome": "/fixture", "platformFamily": "unix", "platformOs": "macos"}
                if method == "thread/loaded/list":
                    return {"data": [f"thread_{i}" for i in range(16)], "nextCursor": None}
                raise AssertionError("Only the locked initialize/loaded-list reads are supported")

            def close(self):
                self.sock, self.closed = None, True

        ws = Socket()

        def post(base, path, token, body, **kwargs):
            posts.append(path)
            now[0] += 6.0
            return {"host": {"hostEpoch": "epoch_1"}}

        ids = [f"thread_{i}" for i in range(16)]
        env = {"NEXUS_TERMINAL_BASE_URL": "http://127.0.0.1:8080",
               "NEXUS_TERMINAL_HOST_ID": "host_1", "NEXUS_TERMINAL_HOST_TOKEN": "fixture-only-" * 4,
               "CODEX_APP_SERVER_WS_URL": "ws://127.0.0.1:9000", "CODEX_THREAD_IDS": ",".join(ids),
               "CODEX_PROTOCOL_COMMIT": connector.PROTOCOL_COMMIT,
               "CODEX_ALLOWED_USER_AGENTS": json.dumps(["fixture-codex"])}
        output = io.StringIO()
        with patch.dict(os.environ, env, clear=True), \
                patch.object(connector.time, "monotonic", side_effect=lambda: now[0]), \
                patch.object(connector.time, "sleep", side_effect=KeyboardInterrupt), \
                patch.object(connector, "JsonRpcWebSocket", return_value=ws), \
                patch.object(connector, "post_json", side_effect=post), \
                patch.object(connector, "EventBuffer", return_value=buffer), redirect_stderr(output):
            connector.run()
        self.assertEqual(["/api/terminal-connector/connect"], posts)
        self.assertEqual(["initialize", "thread/loaded/list"], methods)
        self.assertTrue(ws.closed)
        self.assertEqual(set(ids), buffer.gaps)
        gaps = [event for event in buffer.items if event["taskState"] == "unknown"]
        self.assertEqual(set(ids), {event["externalSessionId"] for event in gaps})
        self.assertTrue(all(event["sourceGap"] for event in gaps))
        self.assertIn("locally unknown/history gap", output.getvalue())
        self.assertIn("no automatic reconnect or replay", output.getvalue())


class WireSocket(connector.JsonRpcWebSocket):
    """Production request/notify serialization; no socket or real app-server is created."""
    def __init__(self, responses=(), *, experimental_ws=True):
        super().__init__("ws://127.0.0.1:9000", lambda *_: None, experimental_ws=experimental_ws)
        self.sock = self
        self.sent, self.responses = [], list(responses)

    def _send_frame(self, opcode, payload):
        self.sent.append(json.loads(payload))

    def receive(self, deadline=None):
        if not self.responses:
            raise ConnectionError("Fixture disconnected after send")
        response = self.responses.pop(0)
        return response(self) if callable(response) else response

    def close(self):
        self.sock = None
        self.control_authorized = False


def hello():
    return {"userAgent": "fixture-codex-pinned", "codexHome": "/fixture", "platformFamily": "unix", "platformOs": "macos"}


def ready_adapter():
    ws = WireSocket([{"id": 0, "result": hello()}, {"id": 1, "result": {"data": ["thread_1"], "nextCursor": None}}])
    adapter = connector.CodexAdapter(ws, connector.PROTOCOL_COMMIT, [hello()["userAgent"]], observation_only=False)
    assert adapter.handshake()
    return ws, adapter


def managed_thread(active=True):
    return {"id": "thread_1", "turns": [{"id": "turn_1", "status": "inProgress"}] if active else [],
            "_listed": True, "_snapshotComplete": True}


def control(action, active=True):
    return {"action": action, "instanceId": "instance_1", "externalSessionId": "thread_1",
            "expectedTurnId": "turn_1" if active else None, "input": "actual input" if action == "send" else ""}


class CodexPinnedAdapterTest(TestCase):
    def test_exact_initialize_id_zero_initialized_without_params_and_thread_list(self):
        ws, adapter = ready_adapter()
        self.assertTrue(adapter.ready)
        self.assertEqual([
            {"id": 0, "method": "initialize", "params": {"clientInfo": {"name": "nexus-terminal-connector", "version": "1.0.0"}, "capabilities": {"experimentalApi": False}}},
            {"method": "initialized"}, {"id": 1, "method": "thread/loaded/list", "params": {"limit": 16}}
        ], ws.sent)
        self.assertTrue(all("jsonrpc" not in row for row in ws.sent))

    def test_missing_handshake_fields_and_unpinned_server_are_readonly(self):
        for field in ("userAgent", "codexHome", "platformFamily", "platformOs"):
            result = hello(); result.pop(field)
            ws = WireSocket([{"id": 0, "result": result}])
            adapter = connector.CodexAdapter(ws, connector.PROTOCOL_COMMIT, [hello()["userAgent"]], observation_only=False)
            self.assertFalse(adapter.handshake()); self.assertFalse(adapter.ready)
            self.assertEqual([], connector.thread_snapshot(managed_thread(), "instance_1", adapter)["capabilities"])
        for commit, agents in (("unknown-commit", [hello()["userAgent"]]), (connector.PROTOCOL_COMMIT, [])):
            ws = WireSocket([{"id": 0, "result": hello()}, {"id": 1, "result": {"data": [], "nextCursor": None}}])
            adapter = connector.CodexAdapter(ws, commit, agents)
            self.assertFalse(adapter.handshake())
            with self.assertRaises(connector.UnsupportedControl):
                adapter.perform(managed_thread(), control("send"), time.monotonic() + 1)
            self.assertFalse(any(row.get("method") in connector.WRITE_METHODS for row in ws.sent))

    def test_control_transport_must_be_explicitly_enabled(self):
        ws = WireSocket([{"id": 0, "result": hello()},
                         {"id": 1, "result": {"data": ["thread_1"], "nextCursor": None}}],
                        experimental_ws=False)
        adapter = connector.CodexAdapter(ws, connector.PROTOCOL_COMMIT, [hello()["userAgent"]], observation_only=False)
        self.assertFalse(adapter.handshake())
        self.assertTrue(adapter.initialized)  # Observation handshake remains available.
        self.assertEqual("CODEX_CONTROL_TRANSPORT_NOT_ALLOWED", adapter.reason)
        self.assertFalse(adapter.ready)
        self.assertFalse(ws.control_authorized)
        with self.assertRaises(connector.UnsupportedControl):
            adapter.perform(managed_thread(), control("send"), time.monotonic() + 1)
        self.assertFalse(any(row.get("method") in connector.WRITE_METHODS for row in ws.sent))

    def test_unsupported_server_request_during_handshake_is_sticky_readonly(self):
        ws = WireSocket([{"id": 0, "result": hello()},
                         {"id": 1, "result": {"data": ["thread_1"], "nextCursor": None}}])
        adapter = connector.CodexAdapter(ws, connector.PROTOCOL_COMMIT, [hello()["userAgent"]], observation_only=False)
        def latch_unsupported(method, params):
            if method == "codex/server-request-unsupported":
                adapter.readonly("CODEX_SERVER_REQUEST_UNSUPPORTED")
        ws.on_notification = latch_unsupported
        request = ws.request
        def request_with_unsupported(method, params, deadline=None):
            if method == "thread/loaded/list":
                ws._reject_server_request({"id": "server_1", "method": "unsupported/approval", "params": {"threadId": "thread_1"}})
            return request(method, params, deadline)
        ws.request = request_with_unsupported
        with redirect_stderr(io.StringIO()):
            self.assertFalse(adapter.handshake())
        self.assertEqual("CODEX_SERVER_REQUEST_UNSUPPORTED", adapter.reason)
        self.assertFalse(adapter.ready)
        sent = list(ws.sent)
        self.assertFalse(adapter.handshake())
        self.assertEqual(sent, ws.sent)  # A second initialize cannot clear a security refusal.
        self.assertFalse(any(row.get("method") in connector.WRITE_METHODS for row in ws.sent))

    def test_unsupported_request_after_ready_latches_readonly(self):
        ws, adapter = ready_adapter()
        def latch_unsupported(method, params):
            if method == "codex/server-request-unsupported":
                adapter.readonly("CODEX_SERVER_REQUEST_UNSUPPORTED")
        ws.on_notification = latch_unsupported
        with redirect_stderr(io.StringIO()):
            ws._reject_server_request({"id": "server_1", "method": "unsupported/approval", "params": {"threadId": "thread_1"}})
        sent = list(ws.sent)
        self.assertFalse(adapter.ready)
        self.assertFalse(adapter.handshake())
        self.assertEqual(sent, ws.sent)
        self.assertEqual("CODEX_SERVER_REQUEST_UNSUPPORTED", adapter.reason)

    def test_resume_uses_only_thread_id_and_validates_every_required_response_field(self):
        result = {"thread": managed_thread(False), "approvalPolicy": "on-request", "approvalsReviewer": "user",
                  "cwd": "/fixture", "model": "fixture-model", "modelProvider": "fixture", "sandbox": {"type": "fixture"}}
        ws, adapter = ready_adapter(); ws.responses.append({"id": 2, "result": result})
        receipt = adapter.perform(managed_thread(False), control("reconnect", False), time.monotonic() + 1)
        self.assertEqual({"id": 2, "method": "thread/resume", "params": {"threadId": "thread_1"}}, ws.sent[-1])
        self.assertEqual("THREAD_REATTACHED_OBSERVATION", receipt["code"])
        for field in result:
            ws, adapter = ready_adapter(); invalid = dict(result); invalid.pop(field)
            ws.responses.append({"id": 2, "result": invalid})
            with self.subTest(field=field), self.assertRaises(connector.RpcUnknown):
                adapter.perform(managed_thread(False), control("reconnect", False), time.monotonic() + 1)
            self.assertFalse(adapter.ready)

    def test_steer_requires_matching_active_turn_and_never_starts_idle_turn(self):
        ws, adapter = ready_adapter(); ws.responses.append({"id": 2, "result": {"turnId": "turn_1"}})
        receipt = adapter.perform(managed_thread(), control("send"), time.monotonic() + 1)
        self.assertEqual("accepted", receipt["status"])
        self.assertEqual({"id": 2, "method": "turn/steer", "params": {"threadId": "thread_1", "expectedTurnId": "turn_1", "input": [{"type": "text", "text": "actual input"}]}}, ws.sent[-1])
        for thread, dispatch in ((managed_thread(False), control("send", False)),
                                  (managed_thread(), {**control("send"), "expectedTurnId": "obsolete"})):
            sent = len(ws.sent)
            with self.assertRaises(connector.UnsupportedControl):
                adapter.perform(thread, dispatch, time.monotonic() + 1)
            self.assertEqual(sent, len(ws.sent))
        with self.assertRaises(connector.UnsupportedControl):
            ws.request("turn/start", {})

    def test_interrupt_acceptance_does_not_invent_terminal_state(self):
        ws, adapter = ready_adapter(); ws.responses.append({"id": 2, "result": {}})
        thread = managed_thread(); receipt = adapter.perform(thread, control("stop"), time.monotonic() + 1)
        self.assertEqual({"status": "accepted", "code": "INTERRUPT_ACCEPTED_AWAIT_EVENT", "turnId": "turn_1"}, receipt)
        self.assertEqual("running", connector.thread_snapshot(thread, "instance_1", adapter)["taskState"])
        params = {"threadId": "thread_1", "turn": {"id": "turn_1", "status": "interrupted"}}
        event = connector.event_report("thread_1", "instance_1", 2, "turn/completed", params)
        self.assertEqual("interrupted", event["taskState"])
        connector.apply_notification({"thread_1": thread}, "turn/completed", params)
        self.assertEqual("interrupted", connector.thread_snapshot(thread, "instance_1", adapter)["taskState"])

    def test_server_requests_are_explicit_errors_and_disable_control(self):
        ws, adapter = ready_adapter(); activity = []
        ws.on_notification = lambda method, params: activity.append((method, params))
        with redirect_stderr(io.StringIO()):
            ws._reject_server_request({"id": "server_1", "method": "item/commandExecution/requestApproval", "params": {"threadId": "thread_1", "command": "never inspect or execute"}})
        self.assertEqual({"id": "server_1", "error": {"code": -32601, "message": "Unsupported request; use the official Codex control surface"}}, ws.sent[-1])
        self.assertFalse(adapter.ready)
        self.assertEqual("codex/server-request-unsupported", activity[0][0])
        self.assertNotIn("command", activity[0][1])

    def test_lost_write_result_is_unknown_and_has_no_automatic_retry(self):
        ws, adapter = ready_adapter()
        with self.assertRaises(connector.RpcUnknown):
            adapter.perform(managed_thread(), control("send"), time.monotonic() + 1)
        self.assertEqual(1, sum(row.get("method") == "turn/steer" for row in ws.sent))
        self.assertFalse(adapter.ready)

    def test_receive_rejects_jsonrpc_version_and_partial_frame_retires_socket(self):
        class Raw:
            closed = False
            def settimeout(self, timeout): pass
            def recv(self, size): raise connector.socket.timeout()
            def close(self): self.closed = True
        for message in ({"jsonrpc": "2.0", "id": 0, "result": {}}, {"id": 0, "method": "x", "result": {}}):
            ws = connector.JsonRpcWebSocket("ws://127.0.0.1:9000", lambda *_: None)
            ws.sock = Raw(); payload = json.dumps(message).encode()
            ws.pending_fragments = bytearray(bytes([0x81, len(payload)]) + payload)
            with self.assertRaises(ConnectionError): ws.receive(time.monotonic() + 1)
        ws = connector.JsonRpcWebSocket("ws://127.0.0.1:9000", lambda *_: None)
        raw = Raw(); ws.sock = raw; ws.pending_fragments = bytearray(b"\x81")
        with self.assertRaises(ConnectionError): ws.receive(time.monotonic() + 1)
        self.assertTrue(raw.closed); self.assertIsNone(ws.sock)

    def test_remote_requires_tls_allowlisted_origin_and_authentication(self):
        for url, options in (("ws://192.0.2.1:9000", {}), ("wss://remote.invalid/control", {}),
                             ("wss://remote.invalid/control", {"remote_origin": "wss://remote.invalid"})):
            with self.assertRaises(ValueError): connector.JsonRpcWebSocket(url, lambda *_: None, **options)
        ws = connector.JsonRpcWebSocket("wss://remote.invalid/control", lambda *_: None,
            remote_origin="wss://remote.invalid", bearer_token="x" * 48, experimental_ws=True)
        self.assertTrue(ws.control_transport_allowed)

    def test_dispatch_binding_rejects_wrong_connector_generation_and_expired_grant(self):
        base = {**control("send"), "hostId": "host_1", "connectorInstanceId": "connector_1", "hostEpoch": "epoch_1",
                "targetGeneration": 3, "protocolCommit": connector.PROTOCOL_COMMIT, "controlSemantics": connector.CONTROL_SEMANTICS["send"],
                "requestId": "request_1", "targetId": "target_1", "grantId": "grant_1", "expiresAt": "2099-01-01T00:00:00Z"}
        connector.validate_dispatch(base, "host_1", "connector_1", "epoch_1", {"thread_1": "instance_1"}, {"thread_1": 3})
        for field, value in (("connectorInstanceId", "other"), ("targetGeneration", 2), ("expiresAt", "2000-01-01T00:00:00Z")):
            with self.subTest(field=field), self.assertRaises(connector.UnsupportedControl):
                connector.validate_dispatch({**base, field: value}, "host_1", "connector_1", "epoch_1", {"thread_1": "instance_1"}, {"thread_1": 3})

    def test_event_and_receipt_ack_remain_batch_bound_and_gap_visible(self):
        buffer = connector.EventBuffer()
        for seq in range(1, 270):
            buffer.add(connector.event_report("thread_1", "instance_1", seq, "item/agentMessage/delta", {"threadId": "thread_1", "turnId": "turn_1", "delta": str(seq)}))
        batch = buffer.batch({"thread_1": 3})
        self.assertEqual(128, len(batch)); self.assertTrue(batch[0]["sourceGap"])
        buffer.ack(batch, [{**row, "targetGeneration": 2} for row in batch])
        self.assertEqual(256, len(buffer.items))
        buffer.ack(batch, batch)
        self.assertEqual(128, len(buffer.items))
