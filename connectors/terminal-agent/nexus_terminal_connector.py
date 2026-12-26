#!/usr/bin/env python3
"""Observe or control an explicitly configured Codex app-server; never starts an Agent."""
from __future__ import annotations

import base64
import hashlib
import ipaddress
import json
import os
import re
import socket
import ssl
import struct
import sys
import time
import urllib.parse
import urllib.request
import uuid
from collections import deque
from datetime import datetime, timezone

ALLOWED_NOTIFICATIONS = {
    "thread/started", "thread/closed", "thread/name/updated", "thread/status/changed", "turn/started", "turn/completed",
    "item/started", "item/completed", "item/agentMessage/delta",
    "codex/server-request-unsupported",
}
CONNECTOR_EVENTS = {"connector/history-gap"}
OBSERVED_METHODS = ALLOWED_NOTIFICATIONS | CONNECTOR_EVENTS
PROTOCOL_COMMIT = "9cba57fcb74d4c6fece8140ad4bc11ee0f7fc255"
CONTROL_SEMANTICS = {"send": "active-turn-steer", "stop": "interrupt-await-interrupted-event",
                     "reconnect": "reattach-best-effort-observation-replay"}
SUPPORTED_CONTROLS = frozenset(CONTROL_SEMANTICS)
RPC_METHODS = frozenset({"initialize", "thread/loaded/list", "thread/resume", "turn/steer", "turn/interrupt"})
WRITE_METHODS = frozenset({"thread/resume", "turn/steer", "turn/interrupt"})
MAX_TARGETS, MAX_EVENT_BATCH, MAX_RECEIPT_BATCH, MAX_RETAINED_EVENTS = 16, 128, 64, 256
# Shared wire limits count UTF-16 code units, as Java String.length() does.
MAX_NAME_UNITS, MAX_EVENT_TEXT_UNITS = 160, 4096
HOST_LEASE_SECONDS, RPC_TIMEOUT_SECONDS = 15, 5
NEXUS_TIMEOUT_SECONDS, LEASE_MARGIN_SECONDS = 8, 2
READ_ROUND_SECONDS = HOST_LEASE_SECONDS - NEXUS_TIMEOUT_SECONDS - LEASE_MARGIN_SECONDS
SECRET_TEXT = re.compile(
    r"(?i)bearer\s+\S+|(?:api[_-]?key|access[_-]?token|password|secret|authorization)\s*[:=]\s*[^\s,;]+|"
    r"\b(?:sk-[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9_]{20,})\b"
)


class RpcRejected(Exception):
    """An explicit error response with the matching request ID."""


class RpcUnknown(ConnectionError):
    """A send was attempted; whether the control surface accepted it is unknown."""


class UnsupportedControl(Exception):
    pass


class ProtocolMismatch(Exception):
    pass


def truncate_utf16(value: str, limit: int) -> str:
    """Validate all text, then truncate without splitting a UTF-16 surrogate pair."""
    encoded = value.encode("utf-16-le")  # strict: reject malformed Unicode before any truncation
    if len(encoded) <= limit * 2:
        return value
    encoded = encoded[:limit * 2]
    if encoded and 0xD800 <= int.from_bytes(encoded[-2:], "little") <= 0xDBFF:
        encoded = encoded[:-2]
    return encoded.decode("utf-16-le")


def scrub_text(value: object) -> str:
    return truncate_utf16(SECRET_TEXT.sub("[redacted]", str(value or "")), MAX_EVENT_TEXT_UNITS)


class ReadRoundExpired(ConnectionError):
    pass


def require_read_budget(deadline):
    if time.monotonic() >= deadline:
        raise ReadRoundExpired("Read round exceeded the safe heartbeat lease budget")


def status_from_turn(turn: dict | None) -> tuple[str, str | None]:
    if not isinstance(turn, dict):
        return "unknown", None
    state = {"inProgress": "running", "completed": "completed", "interrupted": "interrupted",
             "failed": "failed"}.get(turn.get("status"), "unknown")
    turn_id = turn.get("id") if isinstance(turn.get("id"), str) else None
    return state, turn_id


def thread_snapshot(thread: dict, instance_id: str, adapter=None) -> dict:
    thread_id = thread.get("id")
    if not isinstance(thread_id, str) or not thread_id:
        raise ValueError("Missing Codex thread.id")
    turns = thread.get("turns")
    latest = turns[-1] if isinstance(turns, list) and turns else None
    state, turn_id = status_from_turn(latest)
    complete_snapshot = thread.get("_snapshotComplete") is True
    if isinstance(turns, list) and not turns:
        state = "idle" if complete_snapshot else "unknown"
    active_turn = turn_id if state == "running" else None
    capabilities, reason = [], "CODEX_PROTOCOL_NOT_ALLOWED"
    if adapter is not None:
        reason = adapter.reason
        if adapter.ready:
            if thread.get("_listed") is not True:
                reason = thread.get("_unsupportedReason") or "CODEX_THREAD_NOT_FOUND"
            elif state == "running" and active_turn:
                capabilities = ["send", "stop"]
            elif state in {"idle", "completed", "interrupted", "failed", "unknown"} and active_turn is None:
                capabilities = ["reconnect"]
            else:
                reason = "CODEX_THREAD_STATE_UNSUPPORTED"
    return {"externalSessionId": thread_id, "instanceId": instance_id, "kind": "codex", "product": "codex",
            "name": truncate_utf16(scrub_text(thread.get("name") or thread.get("preview") or thread_id), MAX_NAME_UNITS),
            "taskState": state, "activeTurnId": active_turn, "capabilities": capabilities,
            "unsupportedReason": reason or thread.get("_unsupportedReason"), "protocolCommit": PROTOCOL_COMMIT,
            "serverUserAgent": adapter.user_agent if adapter else None, "protocolVerified": bool(adapter and adapter.observation_ready)}
def event_report(thread_id, instance_id, sequence, method, params):
    if method not in OBSERVED_METHODS or params.get("threadId") != thread_id:
        return None
    turn = params.get("turn") if isinstance(params.get("turn"), dict) else {}
    turn_id = params.get("turnId") or turn.get("id")
    state = status_from_turn(turn)[0] if method == "turn/completed" else None
    if method in {"turn/started", "turn/completed"} and (not valid_id(turn.get("id")) or turn_id != turn.get("id") or
            turn.get("status") not in ({"inProgress"} if method == "turn/started" else {"completed", "interrupted", "failed"})):
        raise ProtocolMismatch("CODEX_TURN_SCHEMA_UNSUPPORTED")
    if method == "turn/started":
        state = "running" if turn.get("status") == "inProgress" and valid_id(turn_id) else "unknown"
    if method == "item/agentMessage/delta":
        if not isinstance(params.get("delta"), str) or not valid_id(turn_id):
            raise ProtocolMismatch("CODEX_EVENT_SCHEMA_UNSUPPORTED")
        text = params["delta"]
    elif method in {"item/started", "item/completed"}:
        item = params.get("item")
        if not isinstance(item, dict) or not valid_id(item.get("id")) or not isinstance(item.get("type"), str):
            raise ProtocolMismatch("CODEX_ITEM_SCHEMA_UNSUPPORTED")
        # Observe identity/type only. Never leak tool arguments, command output, or approval parameters.
        text = "Item " + scrub_text(item["type"]) + " " + scrub_text(item["id"])
    elif method == "codex/server-request-unsupported":
        requested = scrub_text(params.get("method") or "unknown-method")[:120]
        text = f"Unsupported Codex server request rejected: {requested}. No approval or command was supplied."
    elif method == "thread/closed":
        text = "Thread unloaded from the connected app-server."
    elif method == "thread/status/changed":
        status = params.get("status")
        text = "Thread status: " + scrub_text(status.get("type", "unknown") if isinstance(status, dict) else "unknown")
    elif method == "connector/history-gap":
        text = "A new observation epoch started; earlier events may be unavailable."
    else:
        text = ""
    return {"externalSessionId": thread_id, "instanceId": instance_id, "sequence": sequence,
            "type": method, "text": scrub_text(text), "turnId": turn_id if isinstance(turn_id, str) else None,
            "taskState": state, "occurredAt": None, "sourceGap": method == "connector/history-gap"}


def apply_notification(known, method, params):
    """Only real notifications change the observed turn; no accepted RPC invents a terminal state."""
    thread_id = params.get("threadId")
    thread = known.get(thread_id)
    if not isinstance(thread, dict):
        return
    if method == "thread/status/changed":
        status = params.get("status")
        if not isinstance(status, dict) or not isinstance(status.get("type"), str):
            raise ProtocolMismatch("CODEX_STATUS_SCHEMA_UNSUPPORTED")
        thread["status"] = dict(status)
    elif method in {"turn/started", "turn/completed"}:
        turn = params.get("turn")
        expected_states = {"inProgress"} if method == "turn/started" else {"completed", "interrupted", "failed"}
        if not isinstance(turn, dict) or not valid_id(turn.get("id")) or turn.get("status") not in expected_states:
            raise ProtocolMismatch("CODEX_TURN_SCHEMA_UNSUPPORTED")
        turns = thread.get("turns")
        if not isinstance(turns, list):
            return  # No validated snapshot yet: do not invent an empty task history.
        existing = next((row for row in turns if row.get("id") == turn["id"]), None)
        if existing is not None:
            existing.update(turn)
        elif method in {"turn/started", "turn/completed"}:
            turns.append(dict(turn))
        # A real completed event closes a known active turn; no RPC receipt does so.


def valid_id(value):
    return isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9_.:-]{1,160}", value) is not None


def validate_rpc_request(method, params):
    if method not in RPC_METHODS or not isinstance(params, dict):
        raise UnsupportedControl("RPC_METHOD_UNSUPPORTED")
    if method == "initialize":
        client = params.get("clientInfo")
        valid = (set(params) == {"clientInfo", "capabilities"} and isinstance(client, dict) and
                 set(client) == {"name", "version"} and all(isinstance(client[k], str) and client[k] for k in client) and
                 params["capabilities"] == {"experimentalApi": False} and
                 params["capabilities"].get("experimentalApi") is False)
    elif method == "thread/loaded/list":
        valid = (set(params) <= {"limit", "cursor"} and type(params.get("limit")) is int and
                 1 <= params["limit"] <= MAX_TARGETS and ("cursor" not in params or
                 isinstance(params["cursor"], str) and 0 < len(params["cursor"]) <= 512))
    elif method == "thread/resume":
        valid = set(params) == {"threadId"} and valid_id(params.get("threadId"))
    elif method == "turn/interrupt":
        valid = set(params) == {"threadId", "turnId"} and all(valid_id(params.get(k)) for k in params)
    else:
        inputs = params.get("input")
        valid = (set(params) == {"threadId", "expectedTurnId", "input"} and
                 valid_id(params.get("threadId")) and valid_id(params.get("expectedTurnId")) and
                 isinstance(inputs, list) and len(inputs) == 1 and isinstance(inputs[0], dict) and
                 set(inputs[0]) == {"type", "text"} and inputs[0].get("type") == "text" and
                 isinstance(inputs[0].get("text"), str) and bool(inputs[0]["text"].strip()) and
                 len(inputs[0]["text"].encode("utf-16-le")) <= 16000)
    if not valid:
        raise UnsupportedControl("RPC_SCHEMA_UNSUPPORTED")


class CodexAdapter:
    """Explicit profile lock, not clientInfo.version negotiation. No TUI attachment."""
    def __init__(self, ws, protocol_commit="", allowed_user_agents=(), *, observation_only=True, thread_filter=()):
        self.ws, self.protocol_commit = ws, protocol_commit
        self.allowed_user_agents = frozenset(allowed_user_agents)
        self.initialized, self.user_agent = False, None
        self.control_denied, self.loaded_supported = False, False
        self.observation_only, self.thread_filter = observation_only, frozenset(thread_filter)
        self.listed_threads, self.loaded_ids, self.list_incomplete = {}, [], False
        self.reason = "CODEX_PROTOCOL_NOT_ALLOWED"

    @property
    def observation_ready(self):
        return (self.initialized and self.loaded_supported and self.ws.sock is not None and
                self.protocol_commit == PROTOCOL_COMMIT and self.user_agent in self.allowed_user_agents)

    @property
    def ready(self):
        return (self.observation_ready and not self.observation_only and not self.control_denied and self.reason is None and
                self.ws.control_authorized and self.ws.control_transport_allowed)

    def refresh_loaded(self, deadline=None):
        # Fixed profile, read-only RPC only. Persistent thread/list is NEVER a live registry.
        if not self.initialized or self.protocol_commit != PROTOCOL_COMMIT or self.user_agent not in self.allowed_user_agents:
            raise UnsupportedControl("CODEX_PROTOCOL_NOT_ALLOWED")
        deadline = time.monotonic() + READ_ROUND_SECONDS if deadline is None else deadline
        cursor, cursors, ids = None, set(), set()
        try:
            for page in range(16):
                require_read_budget(deadline)
                params = {"limit": MAX_TARGETS}
                if cursor is not None:
                    params["cursor"] = cursor
                result = self.ws.request("thread/loaded/list", params, deadline=deadline)
                require_read_budget(deadline)
                data, next_cursor = result.get("data"), result.get("nextCursor")
                if (set(result) != {"data", "nextCursor"} or not isinstance(data, list) or len(data) > MAX_TARGETS or
                        any(not valid_id(t) for t in data) or len(set(data)) != len(data) or ids.intersection(data) or
                        next_cursor is not None and (not isinstance(next_cursor, str) or not 0 < len(next_cursor) <= 512)):
                    raise ProtocolMismatch("CODEX_LOADED_LIST_SCHEMA_UNSUPPORTED")
                ids.update(data)
                if len(ids) > 256:
                    raise ProtocolMismatch("CODEX_LOADED_THREAD_LIMIT")
                if next_cursor is None:
                    selected = sorted(ids & self.thread_filter if self.thread_filter else ids)
                    if len(selected) > MAX_TARGETS:
                        raise ProtocolMismatch("CODEX_LOADED_TARGET_LIMIT")
                    self.loaded_ids, self.loaded_supported = selected, True
                    self.listed_threads = {t: self.listed_threads.get(t, {"id": t, "turns": [], "_listed": True, "_loaded": True})
                                           for t in selected}
                    return selected
                if next_cursor in cursors:
                    raise ProtocolMismatch("CODEX_LOADED_CURSOR_LOOP")
                cursors.add(next_cursor)
                cursor = next_cursor
            raise ProtocolMismatch("CODEX_LOADED_PAGE_LIMIT")
        except RpcRejected as error:
            self.loaded_supported = False
            self.readonly("CODEX_LOADED_LIST_UNSUPPORTED")
            raise UnsupportedControl("CODEX_LOADED_LIST_UNSUPPORTED") from error
        except ProtocolMismatch as error:
            self.loaded_supported = False
            self.readonly(str(error))
            raise

    def readonly(self, reason):
        self.control_denied = True
        self.reason = reason
        self.ws.control_authorized = False

    def handshake(self):
        # A previous protocol/security refusal is sticky for this adapter lifetime.
        if self.control_denied:
            return False
        result = self.ws.request("initialize", {"clientInfo": {"name": "nexus-terminal-connector", "version": "1.0.0"},
                                                "capabilities": {"experimentalApi": False}})
        required = ("userAgent", "codexHome", "platformFamily", "platformOs")
        if not all(isinstance(result.get(key), str) and result[key] for key in required):
            self.readonly("CODEX_HANDSHAKE_UNSUPPORTED")
            return False
        self.user_agent = truncate_utf16(result["userAgent"], 160)
        self.ws.notify("initialized")
        self.initialized = True
        if self.protocol_commit != PROTOCOL_COMMIT or result["userAgent"] not in self.allowed_user_agents:
            self.readonly("CODEX_PROTOCOL_NOT_ALLOWED")
            return False
        try:
            self.refresh_loaded()
        except (UnsupportedControl, ProtocolMismatch):
            return False
        # A server request during either read is a sticky denial; observation never clears it.
        if self.control_denied:
            return False
        if self.observation_only:
            self.reason = "CODEX_OBSERVATION_ONLY"
            return False
        if not self.ws.control_transport_allowed:
            self.readonly("CODEX_CONTROL_TRANSPORT_NOT_ALLOWED")
            return False
        self.reason = None
        self.ws.control_authorized = True
        return True

    def perform(self, thread, dispatch, deadline):
        action = dispatch.get("action")
        snapshot = thread_snapshot(thread, dispatch.get("instanceId"), self)
        if not self.ready or action not in snapshot["capabilities"] or dispatch.get("expectedTurnId") != snapshot["activeTurnId"]:
            raise UnsupportedControl("CONTROL_UNSUPPORTED_OR_STALE")
        thread_id = thread["id"]
        if thread_id not in self.listed_threads:
            raise UnsupportedControl("CODEX_THREAD_NOT_FOUND")
        if thread_id != dispatch.get("externalSessionId"):
            raise UnsupportedControl("STALE_BINDING")
        if action == "send":
            params = {"threadId": thread_id, "expectedTurnId": snapshot["activeTurnId"],
                      "input": [{"type": "text", "text": dispatch.get("input")}]}
            validate_rpc_request("turn/steer", params)
            result = self.ws.request("turn/steer", params, deadline=deadline)
            if set(result) != {"turnId"} or result.get("turnId") != snapshot["activeTurnId"]:
                self.readonly("CODEX_RESPONSE_SCHEMA_UNSUPPORTED")
                raise RpcUnknown("STEER_OUTCOME_UNKNOWN")
            return {"status": "accepted", "code": "TURN_STEER_ACCEPTED", "turnId": result["turnId"]}
        if action == "stop":
            result = self.ws.request("turn/interrupt", {"threadId": thread_id, "turnId": snapshot["activeTurnId"]}, deadline=deadline)
            if result != {}:
                self.readonly("CODEX_RESPONSE_SCHEMA_UNSUPPORTED")
                raise RpcUnknown("INTERRUPT_OUTCOME_UNKNOWN")
            return {"status": "accepted", "code": "INTERRUPT_ACCEPTED_AWAIT_EVENT", "turnId": snapshot["activeTurnId"]}
        result = self.ws.request("thread/resume", {"threadId": thread_id}, deadline=deadline)
        required = {"thread", "approvalPolicy", "approvalsReviewer", "cwd", "model", "modelProvider", "sandbox"}
        valid = required <= result.keys() and all(isinstance(result.get(k), str) and result[k] for k in ("approvalsReviewer", "cwd", "model", "modelProvider"))
        valid = valid and isinstance(result.get("approvalPolicy"), (str, dict)) and bool(result["approvalPolicy"])
        valid = valid and isinstance(result.get("sandbox"), dict) and isinstance(result["sandbox"].get("type"), str)
        resumed = result.get("thread")
        if not valid or not isinstance(resumed, dict) or resumed.get("id") != thread_id or not isinstance(resumed.get("turns"), list):
            self.readonly("CODEX_RESPONSE_SCHEMA_UNSUPPORTED")
            raise RpcUnknown("REATTACH_OUTCOME_UNKNOWN")
        if any(not isinstance(turn, dict) or not valid_id(turn.get("id")) or
               turn.get("status") not in {"inProgress", "completed", "interrupted", "failed"} for turn in resumed["turns"]):
            self.readonly("CODEX_RESPONSE_SCHEMA_UNSUPPORTED")
            raise RpcUnknown("REATTACH_OUTCOME_UNKNOWN")
        resumed = dict(resumed)
        resumed.update(_listed=True, _snapshotComplete=True)
        active = thread_snapshot(resumed, dispatch["instanceId"], self)["activeTurnId"]
        return {"status": "accepted", "code": "THREAD_REATTACHED_OBSERVATION", "turnId": active, "thread": resumed}


def validate_dispatch(dispatch, host_id, connector_id, epoch, instances, generations):
    if (not isinstance(dispatch, dict) or dispatch.get("hostId") != host_id or
            dispatch.get("connectorInstanceId") != connector_id or dispatch.get("hostEpoch") != epoch or
            dispatch.get("instanceId") != instances.get(dispatch.get("externalSessionId")) or
            type(dispatch.get("targetGeneration")) is not int or dispatch.get("targetGeneration") != generations.get(dispatch.get("externalSessionId")) or
            dispatch.get("protocolCommit") != PROTOCOL_COMMIT or dispatch.get("action") not in SUPPORTED_CONTROLS or
            dispatch.get("controlSemantics") != CONTROL_SEMANTICS.get(dispatch.get("action")) or
            not valid_id(dispatch.get("requestId")) or not valid_id(dispatch.get("targetId")) or not valid_id(dispatch.get("grantId"))):
        raise UnsupportedControl("STALE_BINDING")
    try:
        expires = datetime.fromisoformat(dispatch["expiresAt"].replace("Z", "+00:00"))
        if expires.tzinfo is None or expires <= datetime.now(timezone.utc):
            raise ValueError()
    except (KeyError, TypeError, ValueError, AttributeError):
        raise UnsupportedControl("STALE_GRANT") from None


class JsonRpcWebSocket:
    """Bounded RFC6455 text client. Fragmented/binary frames are unsupported, never guessed."""
    def __init__(self, url, on_notification, *, remote_origin="", bearer_token="", experimental_ws=False):
        parsed = urllib.parse.urlsplit(url)
        if parsed.scheme not in {"ws", "wss"} or not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment:
            raise ValueError("Invalid Codex WebSocket origin")
        try:
            local = ipaddress.ip_address(parsed.hostname).is_loopback
        except ValueError:
            local = False
        origin = f"{parsed.scheme}://{parsed.netloc}"
        if not local and (parsed.scheme != "wss" or origin != remote_origin or len(bearer_token) < 32):
            raise ValueError("Remote Codex requires an allowlisted TLS origin and capability/signed Bearer token")
        if bearer_token and (len(bearer_token) > 8192 or not re.fullmatch(r"[A-Za-z0-9._~+/-]+=*", bearer_token)):
            raise ValueError("Invalid Codex transport credential")
        self.parsed, self.on_notification = parsed, on_notification
        self.bearer_token = bearer_token
        self.sock, self.next_id, self.pending_fragments = None, 0, bytearray()
        self.control_authorized = False
        self.control_transport_allowed = experimental_ws is True and (local or bool(bearer_token))

    def connect(self):
        raw = socket.create_connection((self.parsed.hostname, self.parsed.port or (443 if self.parsed.scheme == "wss" else 80)), timeout=5)
        self.sock = raw  # close() also owns failures during the handshake
        if self.parsed.scheme == "wss":
            self.sock = raw = ssl.create_default_context().wrap_socket(raw, server_hostname=self.parsed.hostname)
        key = base64.b64encode(os.urandom(16)).decode()
        host = f"[{self.parsed.hostname}]" if ":" in self.parsed.hostname else self.parsed.hostname
        if self.parsed.port:
            host += f":{self.parsed.port}"
        auth = f"Authorization: Bearer {self.bearer_token}\r\n" if self.bearer_token else ""
        raw.sendall((f"GET {self.parsed.path or '/'} HTTP/1.1\r\nHost: {host}\r\n{auth}Upgrade: websocket\r\n"
                     f"Connection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n").encode("ascii"))
        response = bytearray()
        while b"\r\n\r\n" not in response:
            if len(response) >= 16384:
                raise ConnectionError("Oversized WebSocket handshake")
            part = raw.recv(1024)
            if not part:
                raise ConnectionError("WebSocket handshake closed")
            response.extend(part)
        header, _, remainder = response.partition(b"\r\n\r\n")
        lines = header.decode("iso-8859-1").split("\r\n")
        fields = dict((k.strip().lower(), v.strip()) for line in lines[1:] if ":" in line for k, v in [line.split(":", 1)])
        expected = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        if not lines[0].startswith("HTTP/1.1 101 ") or fields.get("sec-websocket-accept") != expected or fields.get("upgrade", "").lower() != "websocket":
            raise ConnectionError("WebSocket upgrade refused")
        raw.settimeout(1)
        self.pending_fragments = bytearray(remainder)

    def close(self):
        if self.sock:
            self.sock.close()
            self.sock = None
        self.pending_fragments.clear()

    def _send_frame(self, opcode, payload):
        if self.sock is None:
            raise ConnectionError("Codex disconnected")
        mask, size = os.urandom(4), len(payload)
        head = bytes([0x80 | opcode])
        if size < 126:
            head += bytes([0x80 | size])
        elif size < 65536:
            head += bytes([0x80 | 126]) + struct.pack("!H", size)
        else:
            head += bytes([0x80 | 127]) + struct.pack("!Q", size)
        self.sock.sendall(head + mask + bytes(v ^ mask[i % 4] for i, v in enumerate(payload)))

    def receive(self, deadline=None):
        deadline = time.monotonic() + 1 if deadline is None else deadline
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                if self.pending_fragments:
                    self.close()
                    raise ConnectionError("Partial frame exceeded receive budget; socket retired")
                raise TimeoutError("WebSocket receive budget expired")
            data = self.pending_fragments
            if len(data) >= 2:
                first, second = data[0], data[1]
                opcode, offset, size = first & 15, 2, second & 127
                if first & 0x70 or second & 0x80:
                    raise ConnectionError("Unsupported WebSocket frame")
                if size == 126:
                    size = struct.unpack("!H", data[2:4])[0] if len(data) >= 4 else None
                    offset = 4
                elif size == 127:
                    size = struct.unpack("!Q", data[2:10])[0] if len(data) >= 10 else None
                    offset = 10
                if size is not None:
                    if size > 2_000_000:
                        raise ConnectionError("Oversized frame")
                    if len(data) >= offset + size:
                        payload = bytes(data[offset:offset + size]); del data[:offset + size]
                        if not first & 0x80 or (opcode >= 8 and size > 125):
                            raise ConnectionError("Fragmented or invalid control frame unsupported")
                        if opcode == 9:
                            self._send_frame(10, payload); continue
                        if opcode == 10:
                            continue
                        if opcode != 1:
                            raise ConnectionError("Codex closed or sent an unsupported frame")
                        message = json.loads(payload.decode("utf-8"))
                        if not isinstance(message, dict) or "jsonrpc" in message:
                            raise ConnectionError("Invalid locked RPC envelope")
                        if "id" in message and (type(message["id"]) not in {str, int}):
                            raise ConnectionError("Invalid RPC response ID")
                        if "error" in message and "result" in message:
                            raise ConnectionError("Ambiguous RPC response")
                        if "method" in message:
                            if not isinstance(message["method"], str) or "result" in message or "error" in message:
                                raise ConnectionError("Invalid RPC method envelope")
                        elif "id" not in message or ("result" not in message and "error" not in message):
                            raise ConnectionError("Invalid RPC response envelope")
                        # Codex envelopes need not carry a jsonrpc field; never require a guessed field.
                        if "method" in message and "id" in message:
                            self._reject_server_request(message)
                            return {"unsupportedServerRequest": True}
                        return message
            try:
                self.sock.settimeout(min(1, max(0.001, deadline - time.monotonic())))
                part = self.sock.recv(4096)
            except socket.timeout:
                if data:
                    self.close()
                    raise ConnectionError("Partial frame timed out; socket retired")
                if time.monotonic() >= deadline:
                    raise
                continue
            if not part:
                self.close()
                raise ConnectionError("Codex disconnected")
            data.extend(part)

    def _reject_server_request(self, message):
        self.control_authorized = False
        request_id = message["id"]
        if not isinstance(request_id, (str, int)) or isinstance(request_id, bool):
            self.close()
            raise ConnectionError("Unsupported server request ID")
        # This is an RPC error, never a provider-specific approval decision or shell response.
        self._send_frame(1, json.dumps({"id": request_id, "error": {"code": -32601,
            "message": "Unsupported request; use the official Codex control surface"}}).encode())
        params = message.get("params") if isinstance(message.get("params"), dict) else {}
        method = message.get("method") if isinstance(message.get("method"), str) else "unknown-method"
        self.on_notification("codex/server-request-unsupported", {"threadId": params.get("threadId"), "method": method})
        print(f"Rejected unsupported Codex server request: {scrub_text(method)[:120]}", file=sys.stderr)

    def request(self, method, params, deadline=None):
        if method not in RPC_METHODS:
            raise UnsupportedControl("RPC_METHOD_UNSUPPORTED")
        if method in WRITE_METHODS and not self.control_authorized:
            raise UnsupportedControl("CODEX_PROTOCOL_NOT_ALLOWED")
        validate_rpc_request(method, params)
        if method == "initialize" and self.next_id != 0:
            raise ProtocolMismatch("initialize must use request id zero")
        deadline = min(time.monotonic() + RPC_TIMEOUT_SECONDS, deadline) if deadline is not None else time.monotonic() + RPC_TIMEOUT_SECONDS
        require_read_budget(deadline)
        request_id = self.next_id; self.next_id += 1
        try:
            self._send_frame(1, json.dumps({"id": request_id, "method": method, "params": params}).encode())
            while time.monotonic() < deadline:
                try:
                    message = self.receive(deadline)
                except socket.timeout:
                    continue
                if message.get("unsupportedServerRequest"):
                    continue
                if "method" in message:
                    self.on_notification(message["method"], message.get("params") if isinstance(message.get("params"), dict) else {})
                    continue
                if message.get("id") != request_id:
                    continue
                if "error" in message:
                    failure = message["error"]
                    if not isinstance(failure, dict) or type(failure.get("code")) is not int or not isinstance(failure.get("message"), str):
                        raise ProtocolMismatch("CODEX_ERROR_SCHEMA_UNSUPPORTED")
                    raise RpcRejected("RPC_REJECTED")
                if not isinstance(message.get("result"), dict):
                    raise ValueError("Unsupported result schema")
                return message["result"]
            raise TimeoutError("RPC deadline expired")
        except (RpcRejected, UnsupportedControl):
            raise
        except ProtocolMismatch as error:
            self.close()
            self.control_authorized = False
            if method in WRITE_METHODS:
                raise RpcUnknown("UPSTREAM_OUTCOME_UNKNOWN") from error
            raise
        except Exception as error:
            self.close()
            raise RpcUnknown("UPSTREAM_OUTCOME_UNKNOWN") from error

    def notify(self, method):
        if method != "initialized":
            raise UnsupportedControl("RPC_NOTIFICATION_UNSUPPORTED")
        self._send_frame(1, json.dumps({"method": method}).encode())




def read_round(thread_ids, deadline, known):
    """Return only cached loaded-thread or event snapshots; never invent an RPC schema."""
    for thread_id in thread_ids:
        require_read_budget(deadline)
        if thread_id not in known:
            known[thread_id] = {"id": thread_id, "turns": [], "_listed": False,
                                "_unsupportedReason": "CODEX_THREAD_LIST_INCOMPLETE"}
    return known


def rpc_action(adapter, thread, dispatch, deadline):
    require_read_budget(deadline)
    return adapter.perform(thread, dispatch, deadline)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, message, headers, new_url):
        raise ConnectionError("Connector redirects forbidden")


def validate_nexus_origin(base_url):
    parsed = urllib.parse.urlsplit(base_url)
    if not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment or parsed.path not in {"", "/"}:
        raise ValueError("Nexus base URL must be a credential-free origin")
    try:
        local = ipaddress.ip_address(parsed.hostname).is_loopback
    except ValueError:
        local = False
    if parsed.scheme != "https" and not (parsed.scheme == "http" and local):
        raise ValueError("Remote Nexus requires HTTPS; HTTP requires numeric loopback")
    return local


def post_json(base_url, path, token, body, timeout=NEXUS_TIMEOUT_SECONDS):
    local = validate_nexus_origin(base_url)  # before constructing/sending a Bearer request
    if path not in {"/api/terminal-connector/connect", "/api/terminal-connector/exchange", "/api/terminal-connector/claim"}:
        raise ValueError("Unsupported connector path")
    request = urllib.request.Request(base_url.rstrip("/") + path, data=json.dumps(body).encode(),
        headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"}, method="POST")
    handlers = [NoRedirect()]
    if local:
        handlers.append(urllib.request.ProxyHandler({}))
    with urllib.request.build_opener(*handlers).open(request, timeout=timeout) as response:
        raw = response.read(2_000_001)
        if len(raw) > 2_000_000:
            raise ConnectionError("Oversized Nexus response")
        payload = json.loads(raw)
    if not isinstance(payload, dict):
        raise ConnectionError("Invalid Nexus response")
    return payload


class EventBuffer:
    """Bounded local retention; Java batches are <=128 and deletion happens only after ACK."""
    def __init__(self):
        self.items = deque()
        self.gaps = set()

    def add(self, event):
        if len(self.items) >= MAX_RETAINED_EVENTS:
            dropped = self.items.popleft()
            self.gaps.add(dropped["externalSessionId"])
        self.items.append(event)

    def batch(self, generations, instances=None):
        rows = []
        for event in self.items:
            if instances is not None and instances.get(event["externalSessionId"]) != event["instanceId"]:
                continue  # A retired instance cannot be relabelled with its replacement generation.
            generation = generations.get(event["externalSessionId"])
            if generation is None:
                continue
            rows.append({**event, "targetGeneration": generation,
                         "sourceGap": event["sourceGap"] or event["externalSessionId"] in self.gaps})
            if len(rows) == MAX_EVENT_BATCH:
                break
        return rows

    def ack(self, sent_batch, acknowledgments):
        sent = {(e["externalSessionId"], e["instanceId"], e["targetGeneration"], e["sequence"])
                for e in sent_batch}
        accepted = {(a.get("externalSessionId"), a.get("instanceId"), a.get("targetGeneration"), a.get("sequence"))
                    for a in acknowledgments if isinstance(a, dict)}
        confirmed = sent & accepted
        confirmed_events = {(external, instance, sequence)
                            for external, instance, generation, sequence in confirmed}
        self.items = deque(event for event in self.items
                           if (event["externalSessionId"], event["instanceId"], event["sequence"]) not in confirmed_events)
        for event in sent_batch:
            key = (event["externalSessionId"], event["instanceId"], event["targetGeneration"], event["sequence"])
            if key in confirmed and event.get("sourceGap"):
                self.gaps.discard(event["externalSessionId"])


def ack_receipts(queue, sent_batch, acknowledgments):
    accepted = {(a.get("targetId"), a.get("instanceId"), a.get("targetGeneration"), a.get("requestId"))
                for a in acknowledgments if isinstance(a, dict)}
    sent = {(r["targetId"], r["instanceId"], r["targetGeneration"], r["requestId"])
            for r in sent_batch}
    confirmed = sent & accepted
    while queue:
        receipt = queue[0]
        key = (receipt["targetId"], receipt["instanceId"], receipt["targetGeneration"], receipt["requestId"])
        if key not in confirmed:
            break
        queue.popleft()


class LiveThreadInventory:
    """One explicitly connected process/epoch. No history scan, TUI attach, or process launch."""
    def __init__(self, events, thread_filter=()):
        self.events, self.thread_filter = events, frozenset(thread_filter)
        self.known, self.instances, self.generations, self.sequence = {}, {}, {}, {}
        self.revision, self.touched, self.closed = 0, {}, {}

    def add(self, thread_id, thread=None):
        if not valid_id(thread_id):
            raise ProtocolMismatch("CODEX_THREAD_ID_UNSUPPORTED")
        if self.thread_filter and thread_id not in self.thread_filter:
            return
        if thread_id not in self.known:
            if len(self.known) >= MAX_TARGETS:
                raise ProtocolMismatch("CODEX_LOADED_TARGET_LIMIT")
            self.known[thread_id] = {"id": thread_id, "turns": [], "_listed": True, "_loaded": True}
            self.instances[thread_id] = "ti_" + uuid.uuid4().hex
            self.sequence[thread_id] = 1
            self.events.gaps.add(thread_id)
            self.events.add(event_report(thread_id, self.instances[thread_id], 1, "connector/history-gap", {"threadId": thread_id}))
        if thread is not None:
            for field in ("name",):
                if field in thread:
                    if not isinstance(thread[field], str):
                        raise ProtocolMismatch("CODEX_THREAD_SCHEMA_UNSUPPORTED")
                    self.known[thread_id][field] = thread[field]

    def remove(self, thread_id):
        if thread_id in self.known:
            self.events.gaps.add(thread_id)
        for mapping in (self.known, self.instances, self.generations, self.sequence):
            mapping.pop(thread_id, None)

    def reconcile(self, loaded_ids, since):
        for thread_id in loaded_ids:
            if self.closed.get(thread_id, -1) <= since:
                self.add(thread_id)
        for thread_id in list(self.known):
            if thread_id not in loaded_ids and self.touched.get(thread_id, -1) <= since:
                self.remove(thread_id)

    def notification(self, method, params):
        if method not in ALLOWED_NOTIFICATIONS:
            return
        thread_id = params.get("threadId")
        if method == "thread/started":
            thread = params.get("thread")
            if not isinstance(thread, dict) or not valid_id(thread.get("id")):
                raise ProtocolMismatch("CODEX_THREAD_SCHEMA_UNSUPPORTED")
            thread_id = thread["id"]
            self.touch(thread_id, closed=False)
            self.add(thread_id, thread)
        elif method == "thread/closed" or method == "thread/status/changed" and isinstance(params.get("status"), dict) and params["status"].get("type") == "notLoaded":
            if not valid_id(thread_id):
                raise ProtocolMismatch("CODEX_THREAD_SCHEMA_UNSUPPORTED")
            self.touch(thread_id, closed=True)
            self.remove(thread_id)
            return
        ids = [thread_id] if thread_id in self.known else list(self.known) if method == "codex/server-request-unsupported" else []
        for t in ids:
            self.sequence[t] += 1
            event = event_report(t, self.instances[t], self.sequence[t], method, {**params, "threadId": t})
            if event:
                apply_notification(self.known, method, {**params, "threadId": t})
                self.events.add(event)

    def touch(self, thread_id, closed):
        if thread_id not in self.touched and len(self.touched) >= 256:
            raise ProtocolMismatch("CODEX_LIFECYCLE_LIMIT")
        self.revision += 1
        self.touched[thread_id] = self.revision
        if closed:
            self.closed[thread_id] = self.revision
        else:
            self.closed.pop(thread_id, None)


def run():
    base = os.environ.get("NEXUS_TERMINAL_BASE_URL", "").rstrip("/")
    host_id = os.environ.get("NEXUS_TERMINAL_HOST_ID", "")
    token = os.environ.get("NEXUS_TERMINAL_HOST_TOKEN", "")
    appserver_url = os.environ.get("CODEX_APP_SERVER_WS_URL", "")
    thread_filter = list(dict.fromkeys(s.strip() for s in os.environ.get("CODEX_THREAD_IDS", "").split(",") if s.strip()))
    validate_nexus_origin(base)
    if not valid_id(host_id) or len(token) < 32 or len(thread_filter) > MAX_TARGETS or not all(valid_id(t) for t in thread_filter):
        raise ValueError("Set host/token; CODEX_THREAD_IDS is an optional 1..16-ID advanced filter")
    connector_id = "tc_" + uuid.uuid4().hex
    events, receipts = EventBuffer(), deque()
    live = LiveThreadInventory(events, thread_filter)
    known, instances, generations, sequence = live.known, live.instances, live.generations, live.sequence
    epoch, ws, adapter = None, None, None
    lease_started = None
    attempted = set()

    def notification(method, params):
        if method == "codex/server-request-unsupported" and adapter is not None:
            adapter.readonly("CODEX_SERVER_REQUEST_UNSUPPORTED")
        live.notification(method, params)
        if adapter is not None:
            adapter.listed_threads = dict(known)

    def exchange(snapshots):
        nonlocal lease_started
        require_read_budget(lease_started + READ_ROUND_SECONDS)
        batch = events.batch(generations, instances)
        receipt_batch = list(receipts)[:MAX_RECEIPT_BATCH]
        if len(snapshots) > MAX_TARGETS or len(batch) > MAX_EVENT_BATCH or len(receipt_batch) > MAX_RECEIPT_BATCH:
            raise ConnectionError("Exchange batch exceeds Java limits")
        require_read_budget(lease_started + READ_ROUND_SECONDS)
        started = time.monotonic()
        result = post_json(base, "/api/terminal-connector/exchange", token,
            {"hostId": host_id, "connectorInstanceId": connector_id, "hostEpoch": epoch,
             "targets": snapshots, "events": batch, "receipts": receipt_batch})
        targets = result.get("targets")
        commands = result.get("commands")
        event_acks = result.get("eventAcks")
        receipt_acks = result.get("receiptAcks")
        if (not isinstance(targets, list) or not isinstance(commands, list) or
                not isinstance(event_acks, list) or not isinstance(receipt_acks, list) or
                len(targets) > MAX_TARGETS or len(commands) > MAX_TARGETS or
                len(event_acks) > len(batch) or len(receipt_acks) > len(receipt_batch)):
            raise ConnectionError("Invalid exchange acknowledgment")
        lease_started = started
        events.ack(batch, event_acks)
        ack_receipts(receipts, receipt_batch, receipt_acks)
        for target in targets:
            if target.get("externalSessionId") in instances and target.get("instanceId") == instances[target["externalSessionId"]]:
                generations[target["externalSessionId"]] = target["targetGeneration"]
        return commands

    try:
        allowed_agents = json.loads(os.environ.get("CODEX_ALLOWED_USER_AGENTS", "[]"))
        if not isinstance(allowed_agents, list) or any(not isinstance(agent, str) or not agent for agent in allowed_agents):
            raise ValueError("CODEX_ALLOWED_USER_AGENTS must be an exact JSON string allowlist")
        ws = JsonRpcWebSocket(appserver_url, notification,
            remote_origin=os.environ.get("CODEX_APP_SERVER_ALLOWED_ORIGIN", ""),
            bearer_token=os.environ.get("CODEX_APP_SERVER_BEARER_TOKEN", ""),
            experimental_ws=os.environ.get("CODEX_EXPERIMENTAL_WS", "") == "true")
        adapter = CodexAdapter(ws, os.environ.get("CODEX_PROTOCOL_COMMIT", ""), allowed_agents,
            observation_only=os.environ.get("CODEX_CONTROL_ENABLED", "") != "true", thread_filter=thread_filter)
        ws.connect()
        adapter.handshake()
        if not adapter.observation_ready:
            print("Codex live discovery unsupported: " + adapter.reason + "; no history fallback, resume, or start", file=sys.stderr)
            return
        live.reconcile(adapter.loaded_ids, 0)
        adapter.listed_threads = dict(known)
        started = time.monotonic()
        connected = post_json(base, "/api/terminal-connector/connect", token,
            {"hostId": host_id, "connectorInstanceId": connector_id})
        epoch = connected.get("host", {}).get("hostEpoch")
        if not isinstance(epoch, str) or not epoch:
            raise ConnectionError("No host lease")
        lease_started = started
        while True:
            baseline = live.revision
            loaded = adapter.refresh_loaded(lease_started + READ_ROUND_SECONDS)
            live.reconcile(loaded, baseline)
            adapter.listed_threads = dict(known)
            read_round(list(known), lease_started + READ_ROUND_SECONDS, known)
            snapshots = [thread_snapshot(known[t], instances[t], adapter) for t in known]
            pending_dispatches = deque(exchange(snapshots))
            require_read_budget(lease_started + READ_ROUND_SECONDS)
            while pending_dispatches:
                if len(receipts) + len(pending_dispatches) > MAX_RECEIPT_BATCH:
                    raise ConnectionError("Insufficient bounded receipt capacity; dispatch outcomes remain unknown")
                while pending_dispatches:
                    require_read_budget(lease_started + READ_ROUND_SECONDS)
                    dispatch = pending_dispatches.popleft()
                    request_id = dispatch.get("requestId") if isinstance(dispatch, dict) else None
                    if not valid_id(request_id) or request_id in attempted or len(attempted) >= MAX_RECEIPT_BATCH:
                        raise ConnectionError("Duplicate or unbounded dispatch; pause without any command replay")
                    attempted.add(request_id)  # includes a claim whose HTTP result may be lost
                    code, outcome, turn_id, claimed = "UPSTREAM_OUTCOME_UNKNOWN", "unknown", None, False
                    try:
                        validate_dispatch(dispatch, host_id, connector_id, epoch, instances, generations)
                        external_id = dispatch["externalSessionId"]
                        thread = known.get(external_id)
                        if not isinstance(thread, dict) or thread.get("_listed") is not True:
                            raise UnsupportedControl("CODEX_THREAD_NOT_FOUND")
                        if dispatch["action"] not in thread_snapshot(thread, instances[external_id], adapter)["capabilities"]:
                            raise UnsupportedControl("CONTROL_UNSUPPORTED_OR_STALE")
                        require_read_budget(lease_started + READ_ROUND_SECONDS)
                        claim = post_json(base, "/api/terminal-connector/claim", token,
                            {"hostId": host_id, "connectorInstanceId": connector_id, "hostEpoch": epoch,
                             "targetId": dispatch["targetId"], "externalSessionId": external_id, "instanceId": dispatch["instanceId"],
                             "targetGeneration": dispatch["targetGeneration"], "requestId": request_id,
                             "grantId": dispatch["grantId"], "expectedTurnId": dispatch["expectedTurnId"]})
                        claimed = True
                        if claim != dispatch:
                            raise RpcUnknown("CLAIM_BINDING_OUTCOME_UNKNOWN")
                        validate_dispatch(dispatch, host_id, connector_id, epoch, instances, generations)
                        result = rpc_action(adapter, thread, dispatch, lease_started + READ_ROUND_SECONDS)
                        outcome, code, turn_id = result["status"], result["code"], result["turnId"]
                        if "thread" in result:
                            resumed = dict(result["thread"])
                            resumed.update(_listed=True, _snapshotComplete=True)
                            known[external_id] = resumed
                            events.gaps.add(external_id)  # thread/resume replay is only best effort
                    except UnsupportedControl:
                        outcome, code = "rejected", "CONTROL_UNSUPPORTED_OR_STALE"
                    except RpcRejected:
                        outcome, code = "rejected", "RPC_REJECTED" if claimed else "READ_REJECTED"
                    except Exception:
                        outcome, code = "unknown", "UPSTREAM_OUTCOME_UNKNOWN"
                    receipts.append({"targetId": dispatch["targetId"], "instanceId": dispatch["instanceId"],
                        "targetGeneration": dispatch["targetGeneration"], "requestId": request_id,
                        "status": outcome, "code": code, "turnId": turn_id})
                    require_read_budget(lease_started + READ_ROUND_SECONDS)
                    if ws.sock is None:
                        offline = [{**s, "capabilities": [], "taskState": "unknown", "activeTurnId": None,
                                    "protocolVerified": False, "unsupportedReason": "CODEX_DISCONNECTED"} for s in snapshots]
                        exchange(offline)
                        raise ConnectionError("Control connection retired")
                snapshots = [thread_snapshot(known[t], instances[t], adapter) for t in known]
                pending_dispatches.extend(exchange(snapshots))
            try:
                message = ws.receive()
                if "method" in message:
                    notification(message["method"], message.get("params") if isinstance(message.get("params"), dict) else {})
            except socket.timeout:
                pass
    except KeyboardInterrupt:
        print(f"Connector stopped; pending events={len(events.items)}, receipts={len(receipts)} are not persisted or replayed; next epoch reports a history gap", file=sys.stderr)
        return
    except Exception as error:
        # Do not create a replacement epoch and silently discard the old unacknowledged queues.
        # Keep this process and its bounded buffers for diagnosis; it sends no further requests.
        if isinstance(error, ReadRoundExpired):
            known.clear()  # no complete, fresh target snapshot is available
            events.gaps.update(instances)
            for thread_id in instances:
                sequence[thread_id] += 1
                gap = event_report(thread_id, instances[thread_id], sequence[thread_id], "connector/history-gap", {"threadId": thread_id})
                gap.update(taskState="unknown", text="Read round budget expired; target state unknown and observation history incomplete.")
                events.add(gap)
            print("Read round budget expired; all targets locally unknown/history gap; no further snapshots or commands sent", file=sys.stderr)
        if ws:
            ws.close()
        print(f"Connector paused; events={len(events.items)}, receipts={len(receipts)} retained in memory; no automatic reconnect or replay", file=sys.stderr)
        try:
            while True:
                time.sleep(60)
        except KeyboardInterrupt:
            return
    finally:
        if ws:
            ws.close()


if __name__ == "__main__":
    run()
