"""Loaded-process discovery only: deterministic fake wire, no real Agent/socket/account."""
import io
import json
import os
import time
from contextlib import redirect_stderr
from unittest import TestCase
from unittest.mock import patch
from test_nexus_terminal_connector import connector, hello, WireSocket


class LoadedDiscoveryTest(TestCase):
    def adapter(self, pages, thread_filter=()):
        class Socket:
            sock = object()
            control_authorized = False
            control_transport_allowed = True
            def __init__(self):
                self.pages, self.calls = list(pages), []
            def request(self, method, params, deadline=None):
                self.calls.append((method, params))
                value = self.pages.pop(0)
                if isinstance(value, Exception):
                    raise value
                return value
        ws = Socket()
        adapter = connector.CodexAdapter(ws, connector.PROTOCOL_COMMIT, [hello()["userAgent"]], thread_filter=thread_filter)
        adapter.initialized, adapter.user_agent = True, hello()["userAgent"]
        return ws, adapter

    def test_readonly_loaded_rpc_is_allowlisted_but_history_and_start_are_not(self):
        connector.validate_rpc_request("thread/loaded/list", {"limit": 16, "cursor": "opaque"})
        for method, params in (("thread/list", {}), ("thread/read", {"threadId": "a"}), ("turn/start", {}),
                               ("thread/loaded/list", {"limit": 0}), ("thread/loaded/list", {"limit": 17}),
                               ("thread/loaded/list", {"limit": 16, "unexpected": True})):
            with self.subTest(method=method, params=params), self.assertRaises(connector.UnsupportedControl):
                connector.validate_rpc_request(method, params)

    def test_loaded_pagination_returns_only_live_ids_and_optional_filter_is_not_required(self):
        ws, adapter = self.adapter([{"data": ["live_1"], "nextCursor": "opaque-page"},
                                    {"data": ["live_2"], "nextCursor": None}])
        self.assertEqual(["live_1", "live_2"], adapter.refresh_loaded())
        self.assertEqual([("thread/loaded/list", {"limit": 16}), ("thread/loaded/list", {"limit": 16, "cursor": "opaque-page"})], ws.calls)
        self.assertTrue(adapter.observation_ready)
        self.assertFalse(adapter.ready)
        self.assertTrue(all(row["turns"] == [] for row in adapter.listed_threads.values()))
        ws, filtered = self.adapter([{"data": ["live_1", "live_2"], "nextCursor": None}], ["live_2", "saved_but_not_loaded"])
        self.assertEqual(["live_2"], filtered.refresh_loaded())
        self.assertNotIn("saved_but_not_loaded", filtered.listed_threads)

    def test_uninitialized_or_unpinned_adapter_cannot_read_loaded_rpc(self):
        ws, adapter = self.adapter([])
        adapter.initialized = False
        with self.assertRaises(connector.UnsupportedControl):
            adapter.refresh_loaded()
        self.assertEqual([], ws.calls)

    def test_cursor_cycles_duplicates_page_count_and_target_limits_fail_closed(self):
        cases = [
            ([{"data": ["a"], "nextCursor": "same"}, {"data": ["b"], "nextCursor": "same"}], "CURSOR_LOOP"),
            ([{"data": ["a", "a"], "nextCursor": None}], "SCHEMA_UNSUPPORTED"),
            ([{"data": ["a"], "nextCursor": "next"}, {"data": ["a"], "nextCursor": None}], "SCHEMA_UNSUPPORTED"),
            ([{"data": [], "nextCursor": "cursor_" + str(i)} for i in range(16)], "PAGE_LIMIT"),
            ([{"data": ["id_" + str(i) for i in range(16)], "nextCursor": "next"}, {"data": ["overflow"], "nextCursor": None}], "TARGET_LIMIT"),
        ]
        for pages, reason in cases:
            ws, adapter = self.adapter(pages)
            with self.subTest(reason=reason), self.assertRaises(connector.ProtocolMismatch) as error:
                adapter.refresh_loaded()
            self.assertIn(reason, str(error.exception))
            self.assertFalse(adapter.observation_ready)
            self.assertFalse(adapter.ready)
            self.assertLessEqual(len(ws.calls), 16)

    def test_unsupported_loaded_list_never_falls_back_to_history_resume_or_start(self):
        ws, adapter = self.adapter([connector.RpcRejected("fixture unsupported")])
        with self.assertRaises(connector.UnsupportedControl):
            adapter.refresh_loaded()
        self.assertEqual("CODEX_LOADED_LIST_UNSUPPORTED", adapter.reason)
        self.assertTrue(adapter.control_denied)
        self.assertEqual(["thread/loaded/list"], [method for method, _ in ws.calls])

    def test_shared_deadline_expires_before_another_page_or_any_snapshot(self):
        ws, adapter = self.adapter([{"data": ["a"], "nextCursor": "next"}])
        now = [0.0]
        request = ws.request
        def slow(*args, **kwargs):
            value = request(*args, **kwargs); now[0] = 6.0; return value
        ws.request = slow
        with patch.object(connector.time, "monotonic", side_effect=lambda: now[0]), self.assertRaises(connector.ReadRoundExpired):
            adapter.refresh_loaded(5.0)
        self.assertEqual(1, len(ws.calls))
        self.assertEqual([], adapter.loaded_ids)

    def test_hot_join_close_notloaded_and_reopen_retire_old_instance_and_generation(self):
        events = connector.EventBuffer(); live = connector.LiveThreadInventory(events)
        live.reconcile(["a"], 0)
        old = live.instances["a"]; live.generations["a"] = 3
        live.notification("thread/started", {"thread": {"id": "b", "name": "Fixture live"}})
        self.assertEqual({"a", "b"}, set(live.known))
        live.notification("thread/closed", {"threadId": "a"})
        self.assertNotIn("a", live.known); self.assertNotIn("a", live.generations)
        live.notification("thread/started", {"thread": {"id": "a"}})
        self.assertNotEqual(old, live.instances["a"]); live.generations["a"] = 4
        self.assertFalse(any(e["instanceId"] == old for e in events.batch(live.generations, live.instances)))
        live.notification("thread/status/changed", {"threadId": "a", "status": {"type": "notLoaded"}})
        self.assertNotIn("a", live.known)

    def test_events_during_paginated_snapshot_are_not_lost_or_resurrected(self):
        live = connector.LiveThreadInventory(connector.EventBuffer())
        live.reconcile(["a"], 0); baseline = live.revision
        live.notification("thread/started", {"thread": {"id": "new_after_page"}})
        live.notification("thread/closed", {"threadId": "a"})
        live.reconcile(["a"], baseline)
        self.assertEqual({"new_after_page"}, set(live.known))
        live.reconcile([], live.revision)
        self.assertEqual({}, live.known)

    def test_parallel_connected_instances_do_not_share_identity_or_epoch(self):
        left = connector.LiveThreadInventory(connector.EventBuffer())
        right = connector.LiveThreadInventory(connector.EventBuffer())
        left.reconcile(["same_id"], 0); right.reconcile(["same_id"], 0)
        self.assertNotEqual(left.instances["same_id"], right.instances["same_id"])
        left.notification("thread/closed", {"threadId": "same_id"})
        self.assertIn("same_id", right.known)

    def test_default_observer_never_exposes_or_dispatches_control(self):
        ws = WireSocket([{"id": 0, "result": hello()}, {"id": 1, "result": {"data": ["a"], "nextCursor": None}}])
        adapter = connector.CodexAdapter(ws, connector.PROTOCOL_COMMIT, [hello()["userAgent"]])
        self.assertFalse(adapter.handshake()); self.assertTrue(adapter.observation_ready)
        row = connector.thread_snapshot(adapter.listed_threads["a"], "instance", adapter)
        self.assertEqual("unknown", row["taskState"]); self.assertEqual([], row["capabilities"])
        self.assertEqual("CODEX_OBSERVATION_ONLY", row["unsupportedReason"])
        self.assertFalse(any(message.get("method") in connector.WRITE_METHODS for message in ws.sent))

    def test_run_without_thread_ids_hot_adds_and_removes_real_loaded_targets(self):
        posts, methods = [], []
        class Socket:
            sock = object()
            control_authorized = False
            control_transport_allowed = True
            def __init__(self):
                self.round, self.receive_round, self.closed = 0, 0, False
            def connect(self): pass
            def notify(self, method): methods.append(method)
            def request(self, method, params, deadline=None):
                methods.append(method)
                if method == "initialize": return hello()
                if method != "thread/loaded/list": raise AssertionError("No history or writes")
                self.round += 1
                ids = ["a"] if self.round == 1 else ["a", "b"] if self.round == 2 else ["a", "b", "c"] if self.round == 3 else ["b", "c"]
                return {"data": ids, "nextCursor": None}
            def receive(self):
                self.receive_round += 1
                if self.receive_round == 1: return {"method": "thread/started", "params": {"thread": {"id": "c"}}}
                if self.receive_round == 2: return {"method": "thread/closed", "params": {"threadId": "a"}}
                raise KeyboardInterrupt()
            def close(self): self.closed = True; self.sock = None
        ws = Socket()
        def post(base, path, token, body, **kwargs):
            posts.append((path, body))
            if path.endswith("/connect"): return {"host": {"hostEpoch": "fixture_epoch"}}
            return {"targets": [{"externalSessionId": t["externalSessionId"], "instanceId": t["instanceId"], "targetGeneration": 1} for t in body["targets"]],
                    "commands": [], "eventAcks": body["events"], "receiptAcks": []}
        env = {"NEXUS_TERMINAL_BASE_URL": "http://127.0.0.1:8080", "NEXUS_TERMINAL_HOST_ID": "fixture_host",
               "NEXUS_TERMINAL_HOST_TOKEN": "fixture-only-" * 4, "CODEX_APP_SERVER_WS_URL": "ws://127.0.0.1:9000",
               "CODEX_PROTOCOL_COMMIT": connector.PROTOCOL_COMMIT, "CODEX_ALLOWED_USER_AGENTS": json.dumps([hello()["userAgent"]])}
        with patch.dict(os.environ, env, clear=True), patch.object(connector, "JsonRpcWebSocket", return_value=ws), patch.object(connector, "post_json", side_effect=post), redirect_stderr(io.StringIO()):
            connector.run()
        snapshots = [body["targets"] for path, body in posts if path.endswith("/exchange")]
        self.assertEqual([{"a", "b"}, {"a", "b", "c"}, {"b", "c"}], [{t["externalSessionId"] for t in rows} for rows in snapshots])
        self.assertTrue(all(not t["capabilities"] for rows in snapshots for t in rows))
        self.assertFalse(set(methods) & {"thread/list", "thread/resume", "turn/start", "turn/steer", "turn/interrupt"})
        self.assertTrue(ws.closed)
