"""Authenticated Java Workbench transport and receipt verification."""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import time
import uuid
from collections.abc import Mapping
from dataclasses import dataclass
from typing import TYPE_CHECKING
from urllib.parse import urlsplit

if TYPE_CHECKING:
    from ..checkpoint import WorkbenchModelInput, WorkbenchOwnedInputStep, WorkbenchRunOwner
    from ..schemas import WorkbenchRunSnapshot
    from ..mcp_tools import ToolExecutor
    from .workbench_source_evidence import InputIngredients, InputMaterial

import httpx2

from ..config import get_settings
from .jcs import jcs_bytes, jcs_sha256

_METADATA_AUDIENCES = frozenset({"workbench-source-receipt", "workbench-input-verification"})
_ROLE_AUDIENCE = "workbench-role-runtime"
_HEADER_LIMIT = 32768
_ROLE_BODY_LIMIT = 262144


class WorkbenchTransportError(RuntimeError):
    def __init__(self, reason: str) -> None:
        self.reason = reason
        super().__init__(reason)


@dataclass(frozen=True)
class WorkbenchResponse:
    body: dict[str, object]
    raw_body: bytes
    path: str
    request_nonce: str
    request_raw: bytes
    headers: Mapping[str, str]
    status_code: int = 200
    owned_input: WorkbenchModelInput | None = None


@dataclass(frozen=True)
class WorkbenchVerifiedInput:
    response: WorkbenchResponse
    caller_context: WorkbenchMcpContext
    material: InputMaterial
    receipt_json: bytes
    model_identity_json: bytes
    model_tools_json: bytes
    model_messages_json: bytes | None
    model_fingerprint: str | None
    model_gate_reason: str | None


@dataclass(frozen=True)
class WorkbenchCompletion:
    response: WorkbenchResponse
    permit_json: bytes


@dataclass(frozen=True)
class WorkbenchVerifiedSystem:
    node_id: str
    caller: WorkbenchMcpContext
    role_response: WorkbenchResponse
    lease_response: WorkbenchResponse
    record_json: bytes
    messages_json: bytes
    tools_json: bytes
    fingerprint: str


class _ReceiptHeaders:
    def __init__(self, headers: Mapping[str, str]) -> None:
        self._items = tuple(headers.items())

    def get_list(self, name: str) -> list[str]:
        return [value for key, value in self._items if key.lower() == name.lower()]

    def multi_items(self) -> tuple[tuple[str, str], ...]:
        return self._items


@dataclass(frozen=True)
class WorkbenchInputOwner:
    unit_route_raw: bytes | None
    role_response: WorkbenchResponse | None
    lease_response: WorkbenchResponse | None


@dataclass(frozen=True)
class WorkbenchStepAuthority:
    caller_request_raw: bytes
    caller_response_raw: bytes
    caller_headers_json: str
    parent_scope_json: str
    caller_binding_hash: str
    authorization_partition_hash: str
    unit_route_raw: bytes
    role_binding_json: str
    lease_id: str
    holder_id: str
    lease_version: int
    owner_token_hash: str
    lease_witness_json: str
    expires_at_ms: int
    caller_request_nonce: str


@dataclass(frozen=True)
class WorkbenchMcpContext:
    caller_request: dict[str, object]
    caller_binding_hash: str
    authorization_partition_hash: str
    headers: Mapping[str, str]
    response: WorkbenchResponse | None = None


@dataclass(frozen=True)
class WorkbenchLeaseStepRecheck:
    response: WorkbenchResponse
    caller_context: WorkbenchMcpContext
    valid_until_ms: int


class WorkbenchTransport:
    def __init__(self, *, base_url: str | None = None, internal_token: str | None = None,
                 signing_secret: str | None = None, http_transport=None) -> None:
        settings = get_settings()
        self._base_url = settings.java_internal_base_url if base_url is None else base_url
        self._token = settings.java_internal_token if internal_token is None else internal_token
        self._secret = settings.internal_signing_secret if signing_secret is None else signing_secret
        self._skew_ms = settings.nonce_skew_ms
        self._http_transport = http_transport
        self._response_nonces: set[str] = set()

    def _configured(self) -> None:
        if (not self._token or not self._secret or self._token == "dev-internal-token-change-me"
                or self._secret == "dev-signing-secret-change-me"):
            raise WorkbenchTransportError("internal_trust_unavailable")

    async def post(self, endpoint: str, payload: dict[str, object], *, actor_user_id: int,
                   trace_id: str, response_audience: str | None = None,
                   role_runtime: bool = False) -> WorkbenchResponse:
        self._configured()
        raw = jcs_bytes(payload)
        request_limit = 98304 if endpoint == "workbench/summary-cache/commit" else (
            65536 if endpoint == "workbench/chunks/commit" else 32768)
        if len(raw) > request_limit:
            raise WorkbenchTransportError("body_too_large")
        if (not endpoint.startswith("workbench/") or "?" in endpoint or "#" in endpoint
                or "\n" in endpoint or "\r" in endpoint):
            raise WorkbenchTransportError("internal_identity_mismatch")
        url = self._base_url.rstrip("/") + "/" + endpoint
        parsed = urlsplit(url)
        if parsed.query or parsed.fragment:
            raise WorkbenchTransportError("internal_signature_invalid")
        path = parsed.path
        timestamp = str(int(time.time() * 1000))
        request_nonce = uuid.uuid4().hex
        audience = "workbench"
        signed = "WB2\nPOST\n" + path + "\n" + timestamp + "\n" + request_nonce + "\n" + hashlib.sha256(audience.encode()).hexdigest() + "\n" + str(actor_user_id) + "\n" + trace_id + "\n" + hashlib.sha256(raw).hexdigest() + "\n"
        headers = {
            "Authorization": f"Bearer {self._token}",
            "Content-Type": "application/json",
            "X-Internal-Audience": audience,
            "X-Internal-Service": "nexus-agent-backend",
            "X-Internal-Timestamp": timestamp,
            "X-Internal-Nonce": request_nonce,
            "X-Internal-Signature": hmac.new(self._secret.encode(), signed.encode(), hashlib.sha256).hexdigest(),
            "X-Actor-User-Id": str(actor_user_id),
            "X-Trace-Id": trace_id,
        }
        if sum(len(key) + len(value.encode()) + 4 for key, value in headers.items()) > _HEADER_LIMIT:
            raise WorkbenchTransportError("body_too_large")
        async with httpx2.AsyncClient(timeout=httpx2.Timeout(30.0, read=300.0),
                                      follow_redirects=False, trust_env=False,
                                      transport=self._http_transport) as client:
            response = await client.post(url, content=raw, headers=headers)
        response_raw = response.content
        body_limit = _ROLE_BODY_LIMIT if role_runtime else (131072 if endpoint == "workbench/summary-cache/lookup" else 32768)
        if response.status_code != 200:
            raise WorkbenchTransportError(f"workbench_http_{response.status_code}")
        if len(response_raw) > body_limit:
            raise WorkbenchTransportError("role_runtime_too_large" if role_runtime else "body_too_large")
        if sum(len(key) + len(value.encode()) + 4 for key, value in response.headers.multi_items()) > _HEADER_LIMIT:
            raise WorkbenchTransportError("body_too_large")
        if role_runtime:
            self._verify_role_response(response.status_code, path, request_nonce, raw, str(actor_user_id),
                                       trace_id, response_raw, response.headers)
        elif response_audience is not None:
            if response_audience not in _METADATA_AUDIENCES:
                raise WorkbenchTransportError("internal_identity_mismatch")
            self._verify_metadata_response(response.status_code, path, request_nonce, raw,
                                           response_audience, str(actor_user_id), trace_id,
                                           response_raw, response.headers)
        try:
            body = json.loads(response_raw)
        except (UnicodeDecodeError, json.JSONDecodeError):
            raise WorkbenchTransportError("internal_signature_invalid") from None
        if not isinstance(body, dict):
            raise WorkbenchTransportError("internal_signature_invalid")
        return WorkbenchResponse(body, response_raw, path, request_nonce, raw,
                                 {key.lower(): value for key, value in response.headers.items()})

    def _verify_metadata_response(self, status: int, path: str, request_nonce: str,
                                  request_raw: bytes, audience: str, actor: str, trace: str,
                                  response_raw: bytes, headers, *, consume_nonce: bool = True) -> None:
        timestamp = self._one_header(headers, "X-Workbench-Metadata-Timestamp")
        nonce = self._one_header(headers, "X-Workbench-Metadata-Nonce")
        returned_audience = self._one_header(headers, "X-Workbench-Metadata-Audience")
        signature = self._one_header(headers, "X-Workbench-Metadata-Signature")
        now = int(time.time() * 1000)
        if (not timestamp.isdecimal() or not 1 <= len(timestamp) <= 19
                or not nonce.isascii() or not nonce.replace("_", "a").replace("-", "a").isalnum()
                or not 16 <= len(nonce) <= 128 or returned_audience != audience
                or len(signature) != 64 or any(char not in "0123456789abcdef" for char in signature)):
            raise WorkbenchTransportError("internal_signature_invalid")
        if abs(now - int(timestamp)) > self._skew_ms or (consume_nonce and nonce in self._response_nonces):
            raise WorkbenchTransportError("internal_signature_invalid")
        signed = "\n".join(("WBSR1", str(status), path, request_nonce, hashlib.sha256(request_raw).hexdigest(),
                            timestamp, nonce, hashlib.sha256(audience.encode()).hexdigest(), actor, trace,
                            hashlib.sha256(response_raw).hexdigest())) + "\n"
        expected = hmac.new(self._secret.encode(), signed.encode(), hashlib.sha256).hexdigest()
        if not hmac.compare_digest(expected, signature):
            raise WorkbenchTransportError("internal_signature_invalid")
        if consume_nonce:
            self._response_nonces.add(nonce)

    def _verify_role_response(self, status: int, path: str, request_nonce: str, request_raw: bytes,
                              actor: str, trace: str, response_raw: bytes, headers, *, consume_nonce: bool = True) -> None:
        timestamp = self._one_header(headers, "X-Workbench-Role-Timestamp")
        nonce = self._one_header(headers, "X-Workbench-Role-Nonce")
        audience = self._one_header(headers, "X-Workbench-Role-Audience")
        signature = self._one_header(headers, "X-Workbench-Role-Signature")
        bundles = headers.get_list("X-Model-Bundle")
        bundle = bundles[0] if bundles else ""
        header_bytes = sum(len(key) + len(value.encode()) + 4 for key, value in headers.multi_items())
        if (header_bytes > _HEADER_LIMIT or audience != _ROLE_AUDIENCE or len(bundles) > 1
                or not timestamp.isdecimal() or not 1 <= len(timestamp) <= 19
                or not nonce.isascii() or not nonce.replace("_", "a").replace("-", "a").isalnum()
                or not 16 <= len(nonce) <= 128 or len(signature) != 64
                or any(char not in "0123456789abcdef" for char in signature)
                or "\n" in bundle or "\r" in bundle or len(bundle) > 16384):
            raise WorkbenchTransportError("model_bundle_conflict")
        now = int(time.time() * 1000)
        if abs(now - int(timestamp)) > self._skew_ms or (consume_nonce and nonce in self._response_nonces):
            raise WorkbenchTransportError("internal_signature_invalid")
        if bundle:
            try:
                decoded = base64.b64decode(bundle, validate=True)
            except ValueError:
                raise WorkbenchTransportError("model_bundle_conflict") from None
            if len(decoded) > 12288:
                raise WorkbenchTransportError("role_bundle_too_large")
        signed = "\n".join(("WB2R", str(status), path, request_nonce,
                            hashlib.sha256(request_raw).hexdigest(), timestamp, nonce,
                            hashlib.sha256(_ROLE_AUDIENCE.encode()).hexdigest(), actor, trace,
                            hashlib.sha256(response_raw).hexdigest(),
                            hashlib.sha256(bundle.encode()).hexdigest())) + "\n"
        expected = hmac.new(self._secret.encode(), signed.encode(), hashlib.sha256).hexdigest()
        if not hmac.compare_digest(expected, signature):
            raise WorkbenchTransportError("internal_signature_invalid")
        if consume_nonce:
            self._response_nonces.add(nonce)

    @staticmethod
    def _one_header(headers, name: str) -> str:
        values = headers.get_list(name)
        if len(values) != 1:
            raise WorkbenchTransportError("internal_signature_invalid")
        return values[0]

    async def validate_control(self, caller_request: dict[str, object], *, actor_user_id: int,
                               trace_id: str) -> WorkbenchResponse:
        response = await self.post("workbench/caller/validate", caller_request,
                                   actor_user_id=actor_user_id, trace_id=trace_id,
                                   response_audience="workbench-source-receipt")
        identity = {key: caller_request[key] for key in
                    ("actorUserId", "sessionId", "runId", "attemptId", "agentId", "nodeId", "traceId")}
        if (response.body["valid"] is not True or response.body["callerKind"] != "control"
                or response.body["echoCaller"] != identity
                or response.body["manifestId"] != caller_request["manifestId"]
                or response.body["controlDefinitionId"] != caller_request["controlDefinitionId"]
                or not isinstance(response.body["controlPermitId"], str)
                or not isinstance(response.body["projectionId"], str)
                or type(response.body["authorityVersion"]) is not int):
            raise WorkbenchTransportError("caller_identity_mismatch")
        return response

    async def confirm_caller(self, caller_request: dict[str, object], *, actor_user_id: int,
                             trace_id: str, expected_binding_hash: str | None = None) -> WorkbenchMcpContext:
        response = await self.post("workbench/caller/validate", caller_request,
                                   actor_user_id=actor_user_id, trace_id=trace_id,
                                   response_audience="workbench-source-receipt")
        if response.body["valid"] is not True or caller_request["callerKind"] != "node" or response.body["callerKind"] != "node":
            raise WorkbenchTransportError("caller_identity_mismatch")
        binding_hash = response.body["callerBindingHash"]
        partition_hash = response.body["authorizationPartitionHash"]
        if (not isinstance(binding_hash, str) or len(binding_hash) != 64
                or not isinstance(partition_hash, str) or len(partition_hash) != 64
                or expected_binding_hash is not None and binding_hash != expected_binding_hash):
            raise WorkbenchTransportError("caller_identity_mismatch")
        echo = response.body["echoCaller"]
        if not isinstance(echo, dict):
            raise WorkbenchTransportError("caller_identity_mismatch")
        identity = {key: caller_request[key] for key in
                    ("actorUserId", "sessionId", "runId", "attemptId", "agentId", "nodeId", "traceId")}
        if echo != identity:
            raise WorkbenchTransportError("caller_identity_mismatch")
        expires_at = response.body["expiresAt"]
        if (type(expires_at) is not int or expires_at <= int(time.time() * 1000)
                or response.body["manifestId"] != caller_request["manifestId"]
                or response.body["projectionId"] != caller_request["projectionId"]
                or type(response.body["authorityVersion"]) is not int
                or type(response.body["projectionVersion"]) is not int
                or type(response.body["corpusVersion"]) is not int):
            raise WorkbenchTransportError("caller_context_expired_or_changed")
        verified_request = json.loads(response.request_raw)
        capsule = {
            "contextVersion": 1,
            "contextId": uuid.uuid4().hex,
            **identity,
            "scope": verified_request["scope"],
            "manifestId": verified_request["manifestId"],
            "corpusViewId": response.body["corpusViewId"],
            "projectionId": response.body["projectionId"],
            "issuedAtMs": int(response.headers["x-workbench-metadata-timestamp"]),
            "expiresAtMs": expires_at,
        }
        raw = jcs_bytes(capsule)
        if len(raw) > 6144:
            raise WorkbenchTransportError("caller_context_too_large")
        encoded = base64.urlsafe_b64encode(raw).decode().rstrip("=")
        signed = "WBMC1\n/internal/agent/mcp\n" + hashlib.sha256(raw).hexdigest() + "\n"
        headers = {
            "X-Agent-Workbench-Context": encoded,
            "X-Agent-Workbench-Signature": hmac.new(self._token.encode(), signed.encode("ascii"), hashlib.sha256).hexdigest(),
        }
        return WorkbenchMcpContext(verified_request, binding_hash, partition_hash, headers, response)

    async def recheck_lease_step(self, context: WorkbenchMcpContext, record: dict[str, object],
                                 snapshot_ids: list[str]) -> WorkbenchLeaseStepRecheck:
        caller = context.caller_request
        current = await self.confirm_caller(caller, actor_user_id=caller["actorUserId"],
            trace_id=caller["traceId"], expected_binding_hash=context.caller_binding_hash)
        if current.caller_request != caller or current.authorization_partition_hash != context.authorization_partition_hash:
            raise WorkbenchTransportError("workbench_lease_recheck_caller_changed")
        evidence = record.get("stepEvidence")
        receipt = record.get("receipt")
        if not isinstance(evidence, dict) or not isinstance(receipt, dict):
            raise WorkbenchTransportError("workbench_lease_recheck_owned_input_missing")
        step, registered, lease = evidence.get("stepContext"), evidence.get("registeredRun"), evidence.get("lease")
        if not all(isinstance(value, dict) for value in (step, registered, lease)):
            raise WorkbenchTransportError("workbench_lease_recheck_owned_input_invalid")
        if (evidence.get("callerRequestRaw") is None
                or json.loads(base64.b64decode(evidence["callerRequestRaw"], validate=True)) != caller
                or receipt.get("actorUserId") != caller["actorUserId"]
                or receipt.get("sessionId") != caller["sessionId"] or receipt.get("runId") != caller["runId"]
                or receipt.get("attemptId") != caller["attemptId"] or receipt.get("nodeId") != caller["nodeId"]
                or receipt.get("manifestId") != caller["manifestId"]
                or step.get("stepId") != receipt.get("stepId") or step.get("nodeId") != caller["nodeId"]
                or step.get("entryAttemptId") != caller["attemptId"]
                or registered.get("storeId") is None or registered.get("ledgerOwnerId") is None):
            raise WorkbenchTransportError("workbench_lease_recheck_owned_input_changed")
        if (not isinstance(lease.get("leaseId"), str) or not isinstance(lease.get("holderId"), str)
                or type(lease.get("leaseVersion")) is not int or lease["leaseVersion"] < 1
                or not isinstance(lease.get("ownerTokenHash"), str) or len(lease["ownerTokenHash"]) != 64
                or any(char not in "0123456789abcdef" for char in lease["ownerTokenHash"])):
            raise WorkbenchTransportError("workbench_lease_recheck_fence_invalid")
        payload = {**caller, "snapshotIds": list(snapshot_ids), "verificationPhase": "lease_recheck",
            "summaryNodeId": receipt["summaryNodeId"], "unitRouteHash": receipt["unitRouteHash"],
            "stepContext": step, "expectedStoreId": registered["storeId"],
            "expectedLedgerOwnerId": registered["ledgerOwnerId"], "expectedLeaseId": lease["leaseId"],
            "expectedHolderId": lease["holderId"], "expectedLeaseVersion": lease["leaseVersion"],
            "expectedOwnerTokenHash": lease["ownerTokenHash"]}
        response = await self.post("workbench/summary-input/verify", payload,
            actor_user_id=caller["actorUserId"], trace_id=caller["traceId"],
            response_audience="workbench-input-verification")
        body = response.body
        fields = {"actionVersion", "verificationPhase", "actorUserId", "sessionId", "runId", "attemptId",
            "manifestId", "nodeId", "traceId", "storeId", "ledgerOwnerId", "summaryNodeId", "unitRouteHash",
            "stepContext", "leaseId", "holderId", "leaseVersion", "ownerTokenHash", "leaseExpiresAtMs",
            "stepExpiresAtMs", "issuedAtMs", "validUntilMs"}
        if (set(body) != fields or response.request_raw != jcs_bytes(payload)
                or type(body.get("actionVersion")) is not int or body.get("actionVersion") != 1
                or type(body.get("leaseVersion")) is not int
                or any(type(body.get(key)) is not int for key in
                    ("leaseExpiresAtMs", "stepExpiresAtMs", "issuedAtMs", "validUntilMs"))):
            raise WorkbenchTransportError("workbench_lease_recheck_response_invalid")
        expected = {"actionVersion": 1, "verificationPhase": "lease_recheck",
            "actorUserId": caller["actorUserId"], "sessionId": caller["sessionId"],
            "runId": caller["runId"], "attemptId": caller["attemptId"], "manifestId": caller["manifestId"],
            "nodeId": caller["nodeId"], "traceId": caller["traceId"], "storeId": registered["storeId"],
            "ledgerOwnerId": registered["ledgerOwnerId"], "summaryNodeId": receipt["summaryNodeId"],
            "unitRouteHash": receipt["unitRouteHash"], "stepContext": step, "leaseId": lease["leaseId"],
            "holderId": lease["holderId"], "leaseVersion": lease["leaseVersion"],
            "ownerTokenHash": lease["ownerTokenHash"]}
        if any(body.get(key) != value for key, value in expected.items()):
            raise WorkbenchTransportError("workbench_lease_recheck_response_binding_mismatch")
        now = int(time.time() * 1000)
        lease_expires, step_expires = body.get("leaseExpiresAtMs"), body.get("stepExpiresAtMs")
        issued, valid_until = body.get("issuedAtMs"), body.get("validUntilMs")
        if (any(type(value) is not int for value in (lease_expires, step_expires, issued, valid_until))
                or lease_expires <= now or step_expires <= now or issued > now + self._skew_ms
                or issued < now - self._skew_ms or not issued <= now < valid_until
                or valid_until > min(lease_expires, step_expires, now + 5000)):
            raise WorkbenchTransportError("workbench_lease_recheck_expired")
        return WorkbenchLeaseStepRecheck(response, current, valid_until)

    def sign_canonical(self, body: dict[str, object]) -> str:
        self._configured()
        return hmac.new(self._secret.encode(), jcs_bytes(body), hashlib.sha256).hexdigest()

    def verify_signed_receipt(self, domain: str, body: dict[str, object], field: str) -> None:
        self._configured()
        if {"WBI1": "receiptSignature", "WBSQ1": "routeSignature", "WBCV1": "permitSignature", "WBCH1": "receiptSignature"}.get(domain) != field:
            raise WorkbenchTransportError("internal_identity_mismatch")
        signature = body[field]
        unsigned = dict(body)
        del unsigned[field]
        signed = domain.encode() + b"\n" + jcs_bytes(unsigned) + b"\n"
        expected = hmac.new(self._secret.encode(), signed, hashlib.sha256).hexdigest()
        if not isinstance(signature, str) or not hmac.compare_digest(expected, signature):
            raise WorkbenchTransportError("internal_signature_invalid")

    def _metadata_witness(self, response: WorkbenchResponse, endpoint: str, *, actor: int, trace: str,
                          audience: str = "workbench-source-receipt") -> dict[str, object]:
        self._configured()
        if audience not in _METADATA_AUDIENCES:
            raise WorkbenchTransportError("internal_identity_mismatch")
        path = urlsplit(self._base_url.rstrip("/") + "/" + endpoint).path
        if (response.status_code != 200 or response.path != path or len(response.raw_body) > 32768
                or len(response.request_raw) > 32768
                or sum(len(key.encode()) + len(value.encode()) + 4 for key, value in response.headers.items()) > _HEADER_LIMIT):
            raise WorkbenchTransportError("workbench_response_witness_invalid")
        self._verify_metadata_response(response.status_code, path, response.request_nonce, response.request_raw,
                                       audience, str(actor), trace, response.raw_body,
                                       _ReceiptHeaders(response.headers), consume_nonce=False)
        try:
            body = json.loads(response.raw_body)
        except (UnicodeDecodeError, json.JSONDecodeError):
            raise WorkbenchTransportError("internal_signature_invalid") from None
        if not isinstance(body, dict):
            raise WorkbenchTransportError("internal_signature_invalid")
        return body

    def authenticate_execution(self, captured: WorkbenchRunSnapshot, control: WorkbenchResponse,
            manifest: WorkbenchResponse, snapshot_ids: tuple[str, ...], *, attempt_id: str, trace_id: str) -> None:
        request = captured.request
        actor = request.actor.userId
        definition = request.workbenchBootstrap.controlDefinition
        caller = json.loads(control.request_raw)
        confirmed = self._metadata_witness(control, "workbench/caller/validate", actor=actor, trace=trace_id)
        identity = {"actorUserId": actor, "sessionId": request.session.sessionId, "runId": request.runId,
                    "attemptId": attempt_id, "agentId": definition.controlAgentId,
                    "nodeId": definition.controlNodeId, "traceId": trace_id}
        if (confirmed["echoCaller"] != identity or confirmed["callerKind"] != "control"
                or confirmed["valid"] is not True or any(caller[key] != value for key, value in identity.items())
                or caller["scope"] != request.scope.model_dump(mode="json")
                or caller["manifestId"] != request.workbenchBootstrap.manifestId
                or caller["controlDefinitionId"] != definition.controlDefinitionId
                or confirmed["controlDefinitionId"] != definition.controlDefinitionId
                or type(confirmed["authorityVersion"]) is not int):
            raise WorkbenchTransportError("workbench_control_authority_changed")
        opened = self._metadata_witness(manifest, "workbench/manifest/open", actor=actor, trace=trace_id)
        opening = json.loads(manifest.request_raw)
        if (opened["manifestId"] != caller["manifestId"]
                or any(opening[key] != value for key, value in caller.items())
                or opening["controlPermitId"] != confirmed["controlPermitId"]
                or opening["controlProjectionId"] != confirmed["projectionId"]
                or opening["authorityVersion"] != confirmed["authorityVersion"]
                or tuple(chat["latestSnapshotId"] for chat in opened["chats"]) != snapshot_ids
                or {chat["chatId"] for chat in opened["chats"]} != set(request.scope.chatIds)):
            raise WorkbenchTransportError("workbench_manifest_authority_changed")

    def authenticate_roles(self, owner: WorkbenchRunOwner, response: WorkbenchResponse) -> dict[str, object]:
        path = urlsplit(self._base_url.rstrip("/") + "/workbench/role-runtime/resolve").path
        if response.status_code != 200 or response.path != path or len(response.raw_body) > _ROLE_BODY_LIMIT:
            raise WorkbenchTransportError("workbench_role_runtime_invalid")
        self._verify_role_response(200, path, response.request_nonce, response.request_raw,
            str(owner.runtime.actor_user_id), owner.trace_id, response.raw_body,
            _ReceiptHeaders(response.headers), consume_nonce=False)
        request, body = json.loads(response.request_raw), json.loads(response.raw_body)
        control = json.loads(owner.control_response.raw_body)
        identity = {"actorUserId": owner.runtime.actor_user_id, "sessionId": owner.runtime.session_id,
                    "runId": owner.runtime.run_id, "attemptId": owner.runtime.current_attempt_id,
                    "traceId": owner.trace_id, "manifestId": owner.manifest_id}
        if (any(request[key] != value for key, value in identity.items())
                or request["scope"] != json.loads(owner.scope_json) or request["callerKind"] != "control"
                or request["controlPermitId"] != control["controlPermitId"]
                or request["controlProjectionId"] != control["projectionId"]
                or request["authorityVersion"] != control["authorityVersion"]
                or body["version"] != 2 or body["authorityVersion"] != control["authorityVersion"]
                or any(body[key] != request[key] for key in
                    ("runId", "attemptId", "manifestId", "catalogVersion", "planPhase", "planSchemaVersion", "planHash"))
                or body["expiresAt"] <= int(time.time() * 1000)
                or {role["nodeId"] for role in body["roleRuntime"]} != {node["nodeId"] for node in request["nodes"]}
                or {binding["nodeId"] for binding in body["bindings"]} != {node["nodeId"] for node in request["nodes"]}):
            raise WorkbenchTransportError("workbench_role_runtime_changed")
        return {key: request[key] for key in ("planPhase", "planSchemaVersion", "planHash", "nodes")}

    async def authenticate_system(self, owner: WorkbenchRunOwner, response: WorkbenchResponse,
            context: WorkbenchMcpContext, lease_response: WorkbenchResponse) -> WorkbenchVerifiedSystem:
        plan = self.authenticate_roles(owner, response)
        body = json.loads(response.raw_body)
        caller = context.caller_request
        if plan["planPhase"] != "system":
            raise WorkbenchTransportError("workbench_system_role_not_registered")
        roles = [role for role in body["roleRuntime"] if role["nodeId"] == caller["nodeId"]]
        bindings = [binding for binding in body["bindings"] if binding["nodeId"] == caller["nodeId"]]
        if len(roles) != 1 or len(bindings) != 1:
            raise WorkbenchTransportError("workbench_system_role_not_registered")
        role, binding = roles[0], bindings[0]
        current = await self.confirm_caller(caller, actor_user_id=owner.runtime.actor_user_id,
            trace_id=owner.trace_id, expected_binding_hash=context.caller_binding_hash)
        confirmed = current.response.body
        if (binding["permitKind"] != "system" or confirmed["permitKind"] != "system"
                or role["role"] != "planner" or caller["agentId"] != role["role"]
                or binding["agentId"] != caller["agentId"] or binding["validatedChildScope"] != caller["scope"]
                or caller["scope"]["chatIds"] or caller["scope"]["contactUserIds"]
                or binding["projectionId"] != confirmed["projectionId"]
                or binding["authorityVersion"] != confirmed["authorityVersion"]
                or any(caller[key] != value for key, value in
                    (("actorUserId", owner.runtime.actor_user_id), ("sessionId", owner.runtime.session_id),
                     ("runId", owner.runtime.run_id), ("attemptId", owner.runtime.current_attempt_id),
                     ("traceId", owner.trace_id), ("manifestId", owner.manifest_id)))):
            raise WorkbenchTransportError("workbench_system_role_binding_changed")
        lease = self._metadata_witness(lease_response, "workbench/leases/acquire",
            actor=owner.runtime.actor_user_id, trace=owner.trace_id)
        lease_request = json.loads(lease_response.request_raw)
        if (lease["kind"] != "execute" or lease_request["kind"] != "execute"
                or any(lease_request[key] != caller[key] for key in
                    ("actorUserId", "sessionId", "runId", "attemptId", "traceId", "manifestId"))
                or lease["expiresAt"] <= int(time.time() * 1000)
                or binding["expiresAt"] <= int(time.time() * 1000)):
            raise WorkbenchTransportError("workbench_system_execution_lease_changed")
        model_input = role["systemModelInput"]
        fingerprint = hashlib.sha256(jcs_bytes(model_input)).hexdigest()
        if fingerprint != role["systemModelFingerprint"]:
            raise WorkbenchTransportError("workbench_system_model_input_changed")
        bundle = json.loads(base64.b64decode(response.headers["x-model-bundle"], validate=True))
        entries = [entry for entry in bundle if entry["nodeId"] == caller["nodeId"]]
        if len(entries) != 1 or any(entries[0][key] != role[other] for key, other in
                (("providerId", "providerId"), ("provider", "providerAdapter"), ("model", "model"))):
            raise WorkbenchTransportError("workbench_model_role_binding_changed")
        record = {"kind": "system", "nodeId": caller["nodeId"], "attemptId": caller["attemptId"],
            "manifestId": owner.manifest_id, "snapshotHash": owner.snapshot_hash,
            "scope": caller["scope"], "callerBindingHash": current.caller_binding_hash,
            "authorizationPartitionHash": current.authorization_partition_hash,
            "projectionId": confirmed["projectionId"], "authorityVersion": confirmed["authorityVersion"],
            "roleResponseRawSHA256": hashlib.sha256(response.raw_body).hexdigest(),
            "modelIdentity": {key: entries[0][key] for key in ("providerId", "provider", "model", "baseUrl")},
            "modelFingerprint": fingerprint, "actualOutputLimit": model_input["max_tokens"],
            "temperature": model_input["temperature"], "leaseId": lease["leaseId"],
            "holderId": lease_request["holderId"], "leaseVersion": lease["leaseVersion"],
            "expiresAt": min(confirmed["expiresAt"], binding["expiresAt"], body["expiresAt"], lease["expiresAt"])}
        return WorkbenchVerifiedSystem(caller["nodeId"], current, response, lease_response,
            jcs_bytes(record), jcs_bytes(model_input["messages"]), jcs_bytes(model_input["tools"]), fingerprint)

    async def authenticate_step(self, context: WorkbenchMcpContext, owner: WorkbenchInputOwner) -> WorkbenchStepAuthority:
        if not isinstance(context, WorkbenchMcpContext) or context.response is None:
            raise WorkbenchTransportError("workbench_caller_witness_missing")
        if not isinstance(owner, WorkbenchInputOwner):
            raise WorkbenchTransportError("workbench_step_owner_missing")
        if owner.unit_route_raw is None:
            raise WorkbenchTransportError("workbench_signed_unit_route_missing")
        if owner.role_response is None:
            raise WorkbenchTransportError("workbench_role_runtime_missing")
        if owner.lease_response is None:
            raise WorkbenchTransportError("workbench_execution_lease_missing")
        caller = context.caller_request
        original = self._metadata_witness(context.response, "workbench/caller/validate",
                                          actor=caller["actorUserId"], trace=caller["traceId"])
        if (json.loads(context.response.request_raw) != caller or original["callerKind"] != "node"
                or original["callerBindingHash"] != context.caller_binding_hash
                or original["authorizationPartitionHash"] != context.authorization_partition_hash):
            raise WorkbenchTransportError("caller_identity_mismatch")
        current = await self.confirm_caller(caller, actor_user_id=caller["actorUserId"],
                                            trace_id=caller["traceId"], expected_binding_hash=context.caller_binding_hash)
        caller = current.caller_request
        confirmed = current.response.body
        if confirmed["permitKind"] != "data":
            raise WorkbenchTransportError("control_access_denied")
        now = int(time.time() * 1000)
        if len(owner.unit_route_raw) > 32768:
            raise WorkbenchTransportError("body_too_large")
        try:
            route = json.loads(owner.unit_route_raw)
        except (UnicodeDecodeError, json.JSONDecodeError):
            raise WorkbenchTransportError("workbench_signed_unit_route_invalid") from None
        route_fields = {"authorityKind", "routeVersion", "actorUserId", "sessionId", "runId", "manifestId",
                        "corpusViewId", "summaryIdentityHash", "logicalNodeId", "summaryNodeId",
                        "nodeTaskInputHash", "unitDefinitionHash", "unitRouteHash", "logicalInputCoverage",
                        "issuedAt", "expiresAt", "routeSignature"}
        if not isinstance(route, dict) or set(route) != route_fields:
            raise WorkbenchTransportError("workbench_signed_unit_route_invalid")
        self.verify_signed_receipt("WBSQ1", route, "routeSignature")
        if (route["authorityKind"] != "unit_route" or type(route["routeVersion"]) is not int or route["routeVersion"] != 2
                or any(route[key] != caller[key] for key in ("actorUserId", "sessionId", "runId", "manifestId"))
                or route["logicalNodeId"] != caller["nodeId"] or route["corpusViewId"] != confirmed["corpusViewId"]
                or type(route["issuedAt"]) is not int or type(route["expiresAt"]) is not int
                or route["issuedAt"] > now + self._skew_ms or route["expiresAt"] <= now
                or not isinstance(route["unitRouteHash"], str) or len(route["unitRouteHash"]) != 64):
            raise WorkbenchTransportError("workbench_signed_unit_route_changed_or_expired")
        role_response = owner.role_response
        role_path = urlsplit(self._base_url.rstrip("/") + "/workbench/role-runtime/resolve").path
        if role_response.status_code != 200 or role_response.path != role_path or len(role_response.raw_body) > _ROLE_BODY_LIMIT:
            raise WorkbenchTransportError("workbench_role_runtime_invalid")
        self._verify_role_response(200, role_path, role_response.request_nonce, role_response.request_raw,
                                   str(caller["actorUserId"]), caller["traceId"], role_response.raw_body,
                                   _ReceiptHeaders(role_response.headers), consume_nonce=False)
        try:
            role_body = json.loads(role_response.raw_body)
            role_request = json.loads(role_response.request_raw)
        except (UnicodeDecodeError, json.JSONDecodeError):
            raise WorkbenchTransportError("workbench_role_runtime_invalid") from None
        if (not isinstance(role_body, dict) or role_body["version"] != 2
                or any(role_request[key] != caller[key] for key in ("actorUserId", "sessionId", "runId", "attemptId", "traceId"))
                or any(role_body[key] != caller[key] for key in ("runId", "attemptId", "manifestId"))
                or role_body["authorityVersion"] != confirmed["authorityVersion"]):
            raise WorkbenchTransportError("workbench_role_runtime_changed")
        bindings = [binding for binding in role_body["bindings"] if binding["nodeId"] == caller["nodeId"]]
        roles = [role for role in role_body["roleRuntime"] if role["nodeId"] == caller["nodeId"]]
        if len(bindings) != 1 or len(roles) != 1:
            raise WorkbenchTransportError("workbench_role_runtime_missing")
        binding, role = bindings[0], roles[0]
        if (binding["agentId"] != caller["agentId"] or role["role"] != caller["agentId"]
                or binding["permitKind"] != "data" or binding["validatedChildScope"] != caller["scope"]
                or binding["authorizationPartitionHash"] != current.authorization_partition_hash
                or binding["projectionId"] != confirmed["projectionId"]
                or binding["projectionVersion"] != confirmed["projectionVersion"]
                or binding["authorityVersion"] != confirmed["authorityVersion"]
                or binding["corpusViewId"] != route["corpusViewId"]
                or role["taskInputHash"] != route["nodeTaskInputHash"]):
            raise WorkbenchTransportError("workbench_role_binding_changed")
        lease_response = owner.lease_response
        required_lease_headers = {"x-workbench-metadata-timestamp", "x-workbench-metadata-nonce",
                                  "x-workbench-metadata-audience", "x-workbench-metadata-signature"}
        if not required_lease_headers.issubset({key.lower() for key in lease_response.headers}):
            raise WorkbenchTransportError("workbench_execution_lease_witness_missing")
        lease = self._metadata_witness(lease_response, "workbench/leases/acquire",
                                      actor=caller["actorUserId"], trace=caller["traceId"])
        lease_request = json.loads(lease_response.request_raw)
        if (set(lease) != {"leaseId", "ownerToken", "leaseVersion", "expiresAt", "kind"}
                or lease["kind"] != "execute" or lease_request["kind"] != "execute"
                or any(lease_request[key] != caller[key] for key in
                       ("actorUserId", "sessionId", "runId", "attemptId", "traceId", "manifestId"))
                or not isinstance(lease_request["holderId"], str) or not lease_request["holderId"]
                or not isinstance(lease["leaseId"], str) or not lease["leaseId"]
                or not isinstance(lease["ownerToken"], str) or not lease["ownerToken"]
                or type(lease["leaseVersion"]) is not int or lease["leaseVersion"] < 1):
            raise WorkbenchTransportError("workbench_execution_lease_invalid")
        expiries = (confirmed["expiresAt"], binding["expiresAt"], role_body["expiresAt"],
                    route["expiresAt"], lease["expiresAt"])
        if any(type(expiry) is not int or expiry <= now for expiry in expiries):
            raise WorkbenchTransportError("workbench_step_authority_expired")
        role_binding = {key: role[key] for key in ("nodeId", "role", "profileId", "profileVersion",
                        "promptSha256", "skillsHash", "taskInputHash", "configHash", "nodePolicyKind")}
        role_binding["runtimeBindingHash"] = role_body["runtimeBindingHash"]
        role_binding["responseRawSHA256"] = hashlib.sha256(role_response.raw_body).hexdigest()
        lease_witness = {"path": lease_response.path, "requestNonce": lease_response.request_nonce,
                         "requestRawSHA256": hashlib.sha256(lease_response.request_raw).hexdigest(),
                         "responseRawSHA256": hashlib.sha256(lease_response.raw_body).hexdigest(),
                         "headers": {key: value for key, value in lease_response.headers.items()
                                     if key.lower().startswith("x-workbench-metadata-")}}
        return WorkbenchStepAuthority(current.response.request_raw, current.response.raw_body,
            json.dumps({key: value for key, value in current.response.headers.items()
                        if key.lower().startswith("x-workbench-metadata-")}, separators=(",", ":")),
            jcs_bytes(role_request["scope"]).decode(), current.caller_binding_hash, current.authorization_partition_hash, owner.unit_route_raw,
            json.dumps(role_binding, separators=(",", ":")), lease["leaseId"], lease_request["holderId"],
            lease["leaseVersion"], hashlib.sha256(lease["ownerToken"].encode()).hexdigest(),
            json.dumps(lease_witness, separators=(",", ":")), min(expiries), current.response.request_nonce)

    async def authenticate_input(self, context: WorkbenchMcpContext, owner: WorkbenchInputOwner,
                                 step: WorkbenchOwnedInputStep, material: InputMaterial,
                                 response: WorkbenchResponse, *, executor: ToolExecutor | None = None,
                                 parent_summaries: tuple = ()) -> WorkbenchVerifiedInput:
        from . import workbench_source_evidence as evidence

        caller = step.caller_request
        body = self._metadata_witness(response, "workbench/summary-input/verify",
            actor=caller["actorUserId"], trace=caller["traceId"], audience="workbench-input-verification")
        if body["verificationPhase"] != "dispatch" or body["completionPermit"] is not None or not isinstance(body["receipt"], dict):
            raise WorkbenchTransportError("workbench_dispatch_receipt_not_provided")
        receipt = body["receipt"]
        self.verify_signed_receipt("WBI1", receipt, "receiptSignature")
        request = json.loads(response.request_raw)
        frame, proof = material.frame, material.proof
        identity_keys = ("actorUserId", "sessionId", "runId", "attemptId", "agentId", "nodeId", "traceId")
        if (any(request[key] != caller[key] for key in (*identity_keys, "scope", "manifestId"))
                or request["verificationPhase"] != "dispatch"
                or request["originalInputVerificationId"] is not None
                or request["stepContext"] != step.step_context
                or request["summaryNodeId"] != step.summary_node_id or request["unitRouteHash"] != step.unit_route_hash
                or request["unitKind"] != frame["unitKind"]
                or any(request[key] != value for key, value in material.verification_fields().items())
                or type(receipt["receiptVersion"]) is not int or receipt["receiptVersion"] != 2):
            raise WorkbenchTransportError("workbench_input_request_binding_mismatch")
        current = await self.confirm_caller(caller, actor_user_id=caller["actorUserId"], trace_id=caller["traceId"],
                                            expected_binding_hash=context.caller_binding_hash)
        confirmed = current.response.body
        record = json.loads(step.record_json)
        if (confirmed["permitKind"] != "data" or current.authorization_partition_hash != record["authorizationPartitionHash"]
                or any(receipt[key] != caller[key] for key in identity_keys[:-1])
                or receipt["manifestId"] != caller["manifestId"]
                or any(receipt[key] != confirmed[key] for key in ("corpusViewId", "projectionId", "authorityVersion"))
                or receipt["summaryNodeId"] != step.summary_node_id or receipt["unitRouteHash"] != step.unit_route_hash
                or receipt["stepId"] != step.step_id or type(receipt["jobStepSeq"]) is not int
                or receipt["jobStepSeq"] != step.job_step_seq or receipt["unitKind"] != frame["unitKind"]
                or receipt["inputProofDigest"] != hashlib.sha256(material.proof_json).hexdigest()
                or receipt["modelInputSemanticHash"] != hashlib.sha256(material.frame_json).hexdigest()
                or receipt["unitParentBindingsHash"] != hashlib.sha256(material.parent_bindings_json).hexdigest()
                or receipt["taskParamsHash"] != hashlib.sha256(jcs_bytes(proof["safeTaskParams"])).hexdigest()
                or any(receipt[key] != proof[key] for key in ("userTaskSha256", "goalAndParamsHash",
                    "systemPromptSha256", "pieceInstructionSha256", "toolSchemaHash", "modelSettingsHash", "actualOutputLimit"))):
            raise WorkbenchTransportError("workbench_input_receipt_binding_mismatch")
        route = json.loads(step.unit_route_raw)
        if (receipt["taskInputHash"] != route["nodeTaskInputHash"]
                or receipt["logicalInputCoverage"] != route["logicalInputCoverage"]
                or proof["unitRouteHash"] != step.unit_route_hash
                or proof["modelInputSemanticHash"] != hashlib.sha256(material.frame_json).hexdigest()):
            raise WorkbenchTransportError("workbench_input_route_binding_mismatch")
        now = int(time.time() * 1000)
        if (type(receipt["issuedAt"]) is not int or type(receipt["expiresAt"]) is not int
                or receipt["issuedAt"] > now + self._skew_ms or receipt["expiresAt"] <= now
                or receipt["expiresAt"] <= receipt["issuedAt"]):
            raise WorkbenchTransportError("workbench_input_permission_expired")
        if owner.role_response is None or hashlib.sha256(owner.role_response.raw_body).hexdigest() != record["roleBinding"]["responseRawSHA256"]:
            raise WorkbenchTransportError("workbench_model_role_material_not_provided")
        role_response = owner.role_response
        role_path = urlsplit(self._base_url.rstrip("/") + "/workbench/role-runtime/resolve").path
        if role_response.status_code != 200 or role_response.path != role_path:
            raise WorkbenchTransportError("workbench_model_role_witness_invalid")
        self._verify_role_response(role_response.status_code, role_path, role_response.request_nonce,
            role_response.request_raw, str(caller["actorUserId"]), caller["traceId"],
            role_response.raw_body, _ReceiptHeaders(role_response.headers), consume_nonce=False)
        if (len(material.source_namespaces) != len(frame["orderedFacts"])
                or any((binding.actor_user_id, binding.session_id, binding.run_id, binding.manifest_id,
                        binding.authorization_partition_hash, binding.reader_id) !=
                       (caller["actorUserId"], caller["sessionId"], caller["runId"], caller["manifestId"],
                        current.authorization_partition_hash, material.reader_id)
                       or binding.snapshot_id not in request["snapshotIds"] for binding in material.source_namespaces)
                or receipt["parentReceiptDigests"] != [parent["receiptDigest"] for parent in json.loads(material.parent_bindings_json)]):
            raise WorkbenchTransportError("workbench_input_source_namespace_changed")
        role_body = json.loads(role_response.raw_body)
        role = next(role for role in role_body["roleRuntime"] if role["nodeId"] == caller["nodeId"])
        if (role["role"] != caller["agentId"] or role["taskInputHash"] != receipt["taskInputHash"]
                or role["modelSettings"] != frame["modelSettings"]
                or any(role[key] != proof[key] for key in ("modelSettingsHash", "toolSchemaHash", "actualOutputLimit"))
                or evidence.render_system_text(role["promptText"], role["skills"]) != material.system_text
                or hashlib.sha256(material.system_text.encode()).hexdigest() != frame["systemPromptSha256"]
                or hashlib.sha256(material.piece_instruction.encode()).hexdigest() != frame["pieceInstructionSha256"]
                or len(material.ordered_contents) != len(frame["orderedFacts"])
                or any(hashlib.sha256(content.encode()).hexdigest() != fact["contentSha256"]
                       for content, fact in zip(material.ordered_contents, frame["orderedFacts"]))):
            raise WorkbenchTransportError("workbench_model_input_material_changed")
        bundle = json.loads(base64.b64decode(role_response.headers["x-model-bundle"], validate=True))
        if not isinstance(bundle, list):
            raise WorkbenchTransportError("workbench_model_role_material_not_provided")
        entries = [entry for entry in bundle if entry["nodeId"] == caller["nodeId"]]
        if len(entries) != 1 or any(entries[0][key] != role[other] for key, other in
                (("providerId", "providerId"), ("provider", "providerAdapter"), ("model", "model"))):
            raise WorkbenchTransportError("workbench_model_role_binding_changed")
        model_identity = {key: entries[0][key] for key in ("providerId", "provider", "model", "baseUrl")}
        sources = list(json.loads(material.source_members_json))
        bindings = json.loads(material.parent_bindings_json)
        semantics = frame["orderedParentSummaries"]
        if not isinstance(parent_summaries, tuple) or len(parent_summaries) != len(bindings) or len(bindings) != len(semantics):
            raise WorkbenchTransportError("workbench_parent_payload_not_provided")
        from ..checkpoint import WorkbenchOwnedSummary

        registered = record["registeredRun"]
        role_request = json.loads(role_response.request_raw)
        definition = next((node for node in role_request["nodes"] if node["nodeId"] == caller["nodeId"]), None)
        if definition is None:
            raise WorkbenchTransportError("workbench_parent_receiver_not_owned")
        parent_messages = []
        for index, (parent, binding, semantic) in enumerate(zip(parent_summaries, bindings, semantics)):
            if not isinstance(parent, WorkbenchOwnedSummary) or parent.finish_json is None:
                raise WorkbenchTransportError("workbench_owned_parent_payload_required")
            parent_receipt = parent.receipt
            provenance = json.loads(parent.provenance_json)
            parent_input = provenance["input"]
            self.verify_historical_input_witness(self.compact_input_witness(parent_input), parent_input["receipt"])
            self.verify_signed_receipt("WBCV1", parent_receipt["completionVerification"], "permitSignature")
            permit = parent_receipt["completionVerification"]
            if ((parent.thread_id, parent.store_id, parent.ledger_owner_id, parent.plan_hash) !=
                    (step.thread_id, registered["storeId"], registered["ledgerOwnerId"], role_request["planHash"])
                    or binding["bindingIndex"] != index or parent_receipt["resultRef"] != binding["resultRef"]
                    or parent_receipt["receiptDigest"] != binding["receiptDigest"] or parent_receipt["resultState"] != "complete"
                    or any(parent_receipt[key] != caller[key] for key in ("actorUserId", "sessionId", "runId", "manifestId"))
                    or any(parent_receipt[key] != binding[other] for key, other in (("nodeId", "producerNodeId"),
                        ("summaryNodeId", "producerSummaryNodeId"), ("unitRouteHash", "producerUnitRouteHash")))
                    or any(parent_receipt[key] != semantic[key] for key in
                        ("outputSchemaVersion", "semanticPayloadSha256", "stableSourceRefsHash"))
                    or parent_receipt["semanticPayloadSha256"] != hashlib.sha256(parent.payload_json).hexdigest()
                    or parent_receipt["payloadBytes"] != len(parent.payload_json)
                    or parent_receipt["stableSourceRefsHash"] != hashlib.sha256(parent.sources_json).hexdigest()
                    or parent_receipt["stableSourceRefsCount"] != len(parent.sources)
                    or not permit["issuedAt"] <= parent_receipt["createdAt"] < permit["expiresAt"]
                    or parent_receipt["expiresAt"] <= now
                    or any(permit[key] != parent_receipt[other] for key, other in
                        (("originalInputVerificationId", "inputVerificationId"), ("originalInputProofDigest", "inputProofDigest"),
                         ("consumerAttemptId", "committerAttemptId"), ("modelInputSemanticHash", "modelInputSemanticHash")))):
                raise WorkbenchTransportError("workbench_parent_payload_binding_mismatch")
            if binding["edgeKind"] == "internal_unit":
                if (parent_receipt["nodeId"] != caller["nodeId"] or parent_receipt["summaryNodeId"] == step.summary_node_id
                        or binding["logicalInputRefIndex"] is not None):
                    raise WorkbenchTransportError("workbench_parent_internal_scope_mismatch")
            elif binding["edgeKind"] == "logical_result":
                logical = binding["logicalInputRefIndex"]
                if (type(logical) is not int or not 0 <= logical < len(definition["inputRefs"])
                        or parent_receipt["nodeId"] not in definition["parentIds"]
                        or definition["inputRefs"][logical].get("kind") != "node_result"
                        or definition["inputRefs"][logical].get("nodeId") != parent_receipt["nodeId"]
                        or json.loads(parent.finish_json)["response"]["logicalOutput"] is None):
                    raise WorkbenchTransportError("workbench_parent_logical_scope_mismatch")
            else:
                raise WorkbenchTransportError("workbench_parent_relation_invalid")
            if any(source["chatId"] not in caller["scope"]["chatIds"] for source in parent.sources):
                raise WorkbenchTransportError("workbench_parent_source_scope_mismatch")
            sources.extend(parent.sources)
            # These are the actual validated durable bytes, not a hash placeholder
            # or a reconstruction of an expired original input from a summary.
            parent_messages.append({"role": "user", "content": "WB_PARENT_V1\n" +
                jcs_bytes({"bindingIndex": index, "payload": parent.payload,
                    "stableSourceRefs": parent.sources}).decode("utf-8")})
        stable = []
        for source in sorted(sources, key=lambda item: tuple(item[key] for key in
                ("chatId", "messageId", "contentRevision", "bodySha256", "startByte", "endByte"))):
            if (stable and all(stable[-1][key] == source[key] for key in
                    ("chatId", "messageId", "contentRevision", "bodySha256"))
                    and source["startByte"] <= stable[-1]["endByte"]):
                stable[-1]["endByte"] = max(stable[-1]["endByte"], source["endByte"])
                continue
            stable.append(dict(source))
        if (receipt["parentReceiptDigests"] != [binding["receiptDigest"] for binding in bindings]
                or type(receipt["stableSourceRefsCount"]) is not int or receipt["stableSourceRefsCount"] != len(stable)
                or receipt["stableSourceRefsHash"] != hashlib.sha256(jcs_bytes(stable)).hexdigest()):
            raise WorkbenchTransportError("workbench_input_stable_sources_changed")
        names = ("get_chat_coverage", "get_chat_history_page", "get_chat_message_part")
        semantic_tools = [{"name": name, "kind": "workbench_mcp_read"} for name in names]
        tools = []
        gate_reason = None
        if proof["toolSchemaHash"] == hashlib.sha256(jcs_bytes(semantic_tools)).hexdigest():
            from ..mcp_tools import ToolExecutor

            if not isinstance(executor, ToolExecutor) or executor._workbench_context is None:
                gate_reason = "workbench_model_tool_authority_not_provided"
            else:
                if executor._workbench_context.caller_request != caller:
                    raise WorkbenchTransportError("workbench_model_tool_caller_changed")
                catalog = await executor.schemas()
                tools = [tool for name in names for tool in catalog if tool["function"]["name"] == name]
                if len(tools) != len(names) or len({tool["function"]["name"] for tool in tools}) != len(names):
                    raise WorkbenchTransportError("workbench_model_tool_schema_not_provided")
        elif proof["toolSchemaHash"] != hashlib.sha256(jcs_bytes([])).hexdigest() or frame["orderedFacts"]:
            raise WorkbenchTransportError("workbench_model_tool_schema_not_provided")
        messages = None
        fingerprint = None
        if gate_reason is None:
            messages = [{"role": "system", "content": material.system_text},
                        {"role": "user", "content": material.piece_instruction}]
            messages.extend({"role": "user", "content": content} for content in material.ordered_contents)
            messages.extend(parent_messages)
            fingerprint = hashlib.sha256(jcs_bytes({"messages": messages, "tools": tools,
                "max_tokens": proof["actualOutputLimit"], "tool_choice": None,
                "temperature": frame["modelSettings"]["temperature"]})).hexdigest()
        return WorkbenchVerifiedInput(response, current, material, jcs_bytes(receipt), jcs_bytes(model_identity),
            jcs_bytes(tools), None if messages is None else jcs_bytes(messages), fingerprint, gate_reason)

    @staticmethod
    def compact_input_witness(record: dict[str, object]) -> dict[str, object]:
        try:
            request_raw = base64.b64decode(record["inputRequestRaw"], validate=True)
            response_raw = base64.b64decode(record["inputResponseRaw"], validate=True)
            request = json.loads(request_raw)
        except (ValueError, UnicodeDecodeError):
            raise WorkbenchTransportError("workbench_original_input_witness_invalid") from None
        return {"witnessVersion": 1, "statusCode": 200, "path": record["inputPath"],
            "requestNonce": record["inputRequestNonce"], "requestRawSHA256": hashlib.sha256(request_raw).hexdigest(),
            "actorUserId": request["actorUserId"], "traceId": request["traceId"],
            "responseRaw": record["inputResponseRaw"], "responseRawSHA256": hashlib.sha256(response_raw).hexdigest(),
            "responseHeaders": record["inputResponseHeaders"]}

    def verify_historical_input_witness(self, witness: dict[str, object], receipt: dict[str, object]) -> None:
        self.verify_signed_receipt("WBI1", receipt, "receiptSignature")
        path = urlsplit(self._base_url.rstrip("/") + "/workbench/summary-input/verify").path
        if (type(witness["witnessVersion"]) is not int or witness["witnessVersion"] != 1
                or type(witness["statusCode"]) is not int or witness["statusCode"] != 200
                or witness["path"] != path or witness["actorUserId"] != receipt["actorUserId"]):
            raise WorkbenchTransportError("workbench_original_input_witness_invalid")
        request_nonce, request_hash, trace = witness["requestNonce"], witness["requestRawSHA256"], witness["traceId"]
        if (not isinstance(request_nonce, str) or not request_nonce.isascii()
                or not request_nonce.replace("_", "a").replace("-", "a").isalnum()
                or not 16 <= len(request_nonce) <= 128 or not isinstance(request_hash, str)
                or len(request_hash) != 64 or any(char not in "0123456789abcdef" for char in request_hash)
                or not isinstance(trace, str) or not 1 <= len(trace) <= 128 or "\n" in trace or "\r" in trace):
            raise WorkbenchTransportError("internal_signature_invalid")
        try:
            response_raw = base64.b64decode(witness["responseRaw"], validate=True)
        except ValueError:
            raise WorkbenchTransportError("internal_signature_invalid") from None
        header_values = witness["responseHeaders"]
        if (len(response_raw) > 32768 or len(header_values) != 4
                or sum(len(key.encode()) + len(value.encode()) + 4 for key, value in header_values.items()) > _HEADER_LIMIT
                or hashlib.sha256(response_raw).hexdigest() != witness["responseRawSHA256"]):
            raise WorkbenchTransportError("workbench_original_input_witness_invalid")
        headers = _ReceiptHeaders(header_values)
        timestamp = self._one_header(headers, "X-Workbench-Metadata-Timestamp")
        nonce = self._one_header(headers, "X-Workbench-Metadata-Nonce")
        audience = self._one_header(headers, "X-Workbench-Metadata-Audience")
        signature = self._one_header(headers, "X-Workbench-Metadata-Signature")
        if (not timestamp.isdecimal() or not 1 <= len(timestamp) <= 19
                or not nonce.isascii() or not nonce.replace("_", "a").replace("-", "a").isalnum()
                or not 16 <= len(nonce) <= 128 or audience != "workbench-input-verification"
                or len(signature) != 64 or any(char not in "0123456789abcdef" for char in signature)):
            raise WorkbenchTransportError("internal_signature_invalid")
        issued_at = int(timestamp)
        if (type(receipt["issuedAt"]) is not int or type(receipt["expiresAt"]) is not int
                or not receipt["issuedAt"] <= issued_at < receipt["expiresAt"]
                or issued_at > int(time.time() * 1000) + self._skew_ms):
            raise WorkbenchTransportError("workbench_original_input_witness_invalid")
        signed = "\n".join(("WBSR1", "200", path, request_nonce, request_hash, timestamp, nonce,
            hashlib.sha256(audience.encode()).hexdigest(), str(witness["actorUserId"]), trace,
            hashlib.sha256(response_raw).hexdigest())) + "\n"
        if not hmac.compare_digest(hmac.new(self._secret.encode(), signed.encode(), hashlib.sha256).hexdigest(), signature):
            raise WorkbenchTransportError("internal_signature_invalid")
        try:
            body = json.loads(response_raw)
        except (UnicodeDecodeError, json.JSONDecodeError):
            raise WorkbenchTransportError("internal_signature_invalid") from None
        if (not isinstance(body, dict) or body["verificationPhase"] != "dispatch"
                or body["completionPermit"] is not None or body["receipt"] != receipt):
            raise WorkbenchTransportError("workbench_original_input_witness_invalid")

    async def verify_cache_hit_result(self, context: WorkbenchMcpContext, original: WorkbenchModelInput,
                                      step: WorkbenchOwnedInputStep, response: WorkbenchResponse,
                                      *, lease_id: str, holder_id: str):
        body = self._metadata_witness(response, "workbench/summary-cache/lookup",
            actor=step.caller_request["actorUserId"], trace=step.caller_request["traceId"],
            audience="workbench-source-receipt")
        if body.get("hit") is False:
            return None
        if (body.get("hit") is not True or not isinstance(body.get("receipt"), dict)
                or not isinstance(body.get("payload"), dict) or not isinstance(body.get("refHold"), dict)):
            raise WorkbenchTransportError("workbench_cache_hit_result_invalid")
        receipt, payload, hold = body["receipt"], body["payload"], body["refHold"]
        self.verify_signed_receipt("WBCH1", receipt, "receiptSignature")
        record = json.loads(original.record_json)
        input_receipt, semantic = record["receipt"], record["cacheIdentity"]
        now = int(time.time() * 1000)
        if (receipt.get("actorUserId") != step.caller_request["actorUserId"]
                or receipt.get("runId") != step.caller_request["runId"]
                or receipt.get("attemptId") != step.caller_request["attemptId"]
                or receipt.get("nodeId") != step.caller_request["nodeId"]
                or receipt.get("summaryNodeId") != step.summary_node_id
                or receipt.get("inputVerificationId") != original.verification_id
                or receipt.get("cacheKey") != jcs_sha256(semantic)
                or receipt.get("environmentId") != semantic.get("environmentId")
                or receipt.get("modelInputSemanticHash") != input_receipt.get("modelInputSemanticHash")
                or receipt.get("unitRouteHash") != step.unit_route_hash
                or receipt.get("unitParentBindingsHash") != input_receipt.get("unitParentBindingsHash")
                or receipt.get("stableSourceRefsHash") != input_receipt.get("stableSourceRefsHash")
                or receipt.get("cachePayloadSha256") != hashlib.sha256(jcs_bytes(payload)).hexdigest()
                or receipt.get("semanticPayloadSha256") != hashlib.sha256(jcs_bytes(payload)).hexdigest()
                or not isinstance(receipt.get("issuedAt"), int) or receipt["issuedAt"] > now
                or not isinstance(receipt.get("expiresAt"), int) or receipt["expiresAt"] <= now
                or receipt["expiresAt"] - receipt["issuedAt"] > 120000
                or hold != receipt.get("refHold") or hold.get("refKind") != "cache"
                or hold.get("refId") != receipt.get("cacheKey")
                or not isinstance(hold.get("refToken"), str) or not hold["refToken"]
                or not isinstance(hold.get("pinnedUntil"), int) or hold["pinnedUntil"] <= now
                or receipt.get("inputVerificationId") != input_receipt.get("verificationId")):
            raise WorkbenchTransportError("workbench_cache_hit_binding_mismatch")
        return receipt, payload, hold, lease_id, holder_id

    async def verify_completion(self, context: WorkbenchMcpContext, original: WorkbenchModelInput,
                                step: WorkbenchOwnedInputStep, response: WorkbenchResponse, *,
                                cache_hit_receipt_id: str | None = None,
                                cache_hit_lease_id: str | None = None,
                                cache_hit_holder_id: str | None = None,
                                cache_hit_lease_version: int | None = None,
                                cache_hit_owner_token_hash: str | None = None) -> WorkbenchCompletion:
        caller = step.caller_request
        body = self._metadata_witness(response, "workbench/summary-input/verify",
            actor=caller["actorUserId"], trace=caller["traceId"], audience="workbench-input-verification")
        if body["verificationPhase"] != "completion" or body["receipt"] is not None or not isinstance(body["completionPermit"], dict):
            raise WorkbenchTransportError("workbench_completion_permit_not_provided")
        permit = body["completionPermit"]
        self.verify_signed_receipt("WBCV1", permit, "permitSignature")
        record = json.loads(original.record_json)
        receipt = record["receipt"]
        self.verify_historical_input_witness(self.compact_input_witness(record), receipt)
        request = json.loads(response.request_raw)
        current = await self.confirm_caller(caller, actor_user_id=caller["actorUserId"], trace_id=caller["traceId"],
                                            expected_binding_hash=context.caller_binding_hash)
        cache_fields = (cache_hit_receipt_id, cache_hit_lease_id, cache_hit_holder_id,
                        cache_hit_lease_version, cache_hit_owner_token_hash)
        if any(value is not None for value in cache_fields) != all(value is not None for value in cache_fields):
            raise WorkbenchTransportError("workbench_cache_hit_binding_mismatch")
        if cache_hit_receipt_id is not None and (
                type(cache_hit_lease_version) is not int or cache_hit_lease_version < 1
                or not isinstance(cache_hit_owner_token_hash, str)
                or len(cache_hit_owner_token_hash) != 64
                or any(char not in "0123456789abcdef" for char in cache_hit_owner_token_hash)):
            raise WorkbenchTransportError("workbench_cache_hit_binding_mismatch")
        if (type(permit["permitVersion"]) is not int or permit["permitVersion"] != 2
                or request["verificationPhase"] != "completion"
                or request["originalInputVerificationId"] != original.verification_id
                or request["stepContext"] != step.step_context
                or request["unitKind"] != receipt["unitKind"]
                or request["summaryNodeId"] != step.summary_node_id or step.summary_node_id != receipt["summaryNodeId"]
                or request["unitRouteHash"] != step.unit_route_hash or step.unit_route_hash != receipt["unitRouteHash"]
                or any(request[key] != caller[key] for key in
                       ("actorUserId", "sessionId", "runId", "attemptId", "agentId", "nodeId", "traceId", "scope", "manifestId"))
                or request["inputSemanticProof"] != record["proof"]
                or request["sourceMembers"] != record["sourceMembers"]
                or request["parentResultBindings"] != record["parentResultBindings"]
                or request["readerId"] != record["sourceNamespaces"]["readerId"]
                or request.get("cacheHitReceiptId") != cache_hit_receipt_id
                or request.get("cacheHitLeaseId") != cache_hit_lease_id
                or request.get("cacheHitHolderId") != cache_hit_holder_id
                or request.get("cacheHitLeaseVersion") != cache_hit_lease_version
                or request.get("cacheHitOwnerTokenHash") != cache_hit_owner_token_hash
                or permit.get("cacheHitReceiptId") != cache_hit_receipt_id
                or permit.get("cacheHitLeaseId") != cache_hit_lease_id
                or permit.get("cacheHitHolderId") != cache_hit_holder_id
                or permit.get("cacheHitLeaseVersion") != cache_hit_lease_version
                or permit.get("cacheHitOwnerTokenHash") != cache_hit_owner_token_hash
                or current.response.body["permitKind"] != "data"
                or permit["consumerAttemptId"] != caller["attemptId"]
                or any(permit[key] != caller[key] for key in ("actorUserId", "sessionId", "runId", "nodeId", "manifestId"))
                or any(permit[key] != current.response.body[key] for key in ("projectionId", "authorityVersion"))
                or permit["originalInputVerificationId"] != receipt["verificationId"]
                or permit["originalInputProofDigest"] != receipt["inputProofDigest"]
                or any(permit[key] != receipt[key] for key in ("summaryNodeId", "unitRouteHash", "unitParentBindingsHash",
                       "modelInputSemanticHash", "stableSourceRefsCount", "stableSourceRefsHash"))):
            raise WorkbenchTransportError("workbench_completion_binding_mismatch")
        now = int(time.time() * 1000)
        if (type(permit["issuedAt"]) is not int or type(permit["expiresAt"]) is not int
                or permit["issuedAt"] > now + self._skew_ms or permit["expiresAt"] <= now
                or permit["expiresAt"] <= permit["issuedAt"]):
            raise WorkbenchTransportError("workbench_completion_permission_expired")
        return WorkbenchCompletion(response, jcs_bytes(permit))

    async def revalidate_caller(self, context: WorkbenchMcpContext, *, actor_user_id: int,
                                trace_id: str) -> None:
        await self.confirm_caller(context.caller_request, actor_user_id=actor_user_id,
                                  trace_id=trace_id, expected_binding_hash=context.caller_binding_hash)
