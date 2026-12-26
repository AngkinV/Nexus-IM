"""SOURCE_ONLY fixtures for the N19 native producer/consumer gates.

No live provider, service, database or network is used by these fixtures. The
SQL-shaped store is deliberately fake; production helpers are called unchanged.
This file has been written, not executed. It is not a PASS receipt.
"""
from __future__ import annotations

import asyncio
import base64
import copy
import hashlib
import hmac
import json
import time
from dataclasses import dataclass
from types import SimpleNamespace

import pytest

from app import checkpoint
from app.checkpoint import RunStore, WorkbenchOwnedInputStep, WorkbenchRegistryError, ModelLifecycleError
from app.efficiency.jcs import jcs_bytes, jcs_sha256
from app.efficiency.workbench_transport import WorkbenchResponse, WorkbenchTransport


# Public fixture material only, never deployment credentials.
_FIXTURE_SIGNING_MATERIAL = "n19-public-fixture-signing-material"
_PATH = "/internal/agent/workbench/chunks/commit"
_INPUT_PATH = "/internal/agent/workbench/summary-input/verify"


def signed_object(domain, value, field):
    value = copy.deepcopy(value)
    value[field] = hmac.new(_FIXTURE_SIGNING_MATERIAL.encode(),
        domain.encode() + b"\n" + jcs_bytes(value) + b"\n", hashlib.sha256).hexdigest()
    return value


def signed_headers(path, request_nonce, request_raw, response_raw, timestamp, audience, actor=7, trace="trace_fixture", status=200):
    nonce = "response_nonce_fixture_0001"
    signed = "\n".join(("WBSR1", str(status), path, request_nonce, hashlib.sha256(request_raw).hexdigest(),
        str(timestamp), nonce, hashlib.sha256(audience.encode()).hexdigest(), str(actor), trace,
        hashlib.sha256(response_raw).hexdigest())) + "\n"
    return {"x-workbench-metadata-timestamp": str(timestamp), "x-workbench-metadata-nonce": nonce,
        "x-workbench-metadata-audience": audience,
        "x-workbench-metadata-signature": hmac.new(_FIXTURE_SIGNING_MATERIAL.encode(), signed.encode(), hashlib.sha256).hexdigest()}


class SignedTransport(WorkbenchTransport):
    """Real signature/receipt verifiers, with public fixture material and no HTTP."""
    def __init__(self, **unused):
        self._base_url = "http://fixture.invalid/internal/agent"
        self._token = "public-fixture-token-not-a-deployment-token"
        self._secret = _FIXTURE_SIGNING_MATERIAL
        self._skew_ms = 300000
        self._response_nonces = set()
        self._http_transport = None

    async def post(self, *args, **kwargs):
        raise AssertionError("This read-gate fixture must not make an HTTP call")


class FakeSDK:
    """Explicit accepted HTTP ACK, cleanup, EOF and persisted ModelResponse."""
    @staticmethod
    def evidence(payload, now):
        return (
            {"provider": "fixture-sdk", "outcome": "accepted", "observed_at_ms": now - 20,
             "request_id": "fixture_request", "http_status": 200, "response_observation": "http_response"},
            {"stream_closed": True, "connection_closed": True, "cleanup_failed": False},
            {"kind": "ModelResponse", "text": jcs_bytes(payload).decode(), "toolCalls": [],
             "finishReason": "stop", "errorCode": None, "endKind": "eof"},
        )


class FakeCursor:
    rowcount = 1
    def __init__(self, row=None):
        self.row = row
    async def fetchone(self):
        return self.row
    async def fetchall(self):
        return [] if self.row is None else [self.row]


class FakeSQLite:
    """Exact queries used by the real durable-summary and parent consumers."""
    def __init__(self, rows):
        self.rows = rows
    async def execute(self, sql, params=()):
        sql = " ".join(sql.split())
        if sql in {"BEGIN", "BEGIN IMMEDIATE"}:
            return FakeCursor()
        if sql.startswith("SELECT r.thread_id"):
            row = self.rows.get("summary")
            if row is not None and (params[:2] != (row[0], row[10]) or row[1:3] != ("fixture_store", "fixture_owner")):
                row = None
            return FakeCursor(row)
        if sql.startswith("SELECT record_json FROM agent_workbench_owned_input"):
            return FakeCursor(self.rows.get("input"))
        if sql.startswith("SELECT call_id,fingerprint FROM agent_workbench_input_model_call"):
            return FakeCursor(self.rows.get("input_call"))
        if sql.startswith("SELECT node_id,binding_id,attempt_id,fingerprint,kind,runtime_call_id,state"):
            return FakeCursor(self.rows.get("graph_claim"))
        if sql.startswith("SELECT * FROM agent_model_lifecycle"):
            return FakeCursor(self.rows.get("lifecycle"))
        if sql.startswith("SELECT binding_id,fingerprint,result_json,result_sha256,observed_at_ms"):
            return FakeCursor(self.rows.get("model_result"))
        if sql.startswith("SELECT st.* FROM agent_workbench_step"):
            return FakeCursor(self.rows.get("receiver_step"))
        if sql.startswith("SELECT plan_hash,plan_json FROM agent_workbench_graph"):
            return FakeCursor(self.rows.get("graph"))
        raise AssertionError("Unregistered fake SQL query: " + sql)
    async def rollback(self):
        pass
    async def commit(self):
        pass


@dataclass(frozen=True)
class FakeBudgetSnapshot:
    model_calls_started: int = 1
    model_call_limit: int = 3
    pending_call_reservations: int = 0
    cleanup_pending: int = 0
    quarantined_slots: int = 0
    cleanup_failed: int = 0


@pytest.fixture
def durable(monkeypatch):
    monkeypatch.setattr(checkpoint, "WorkbenchTransport", SignedTransport)
    now = int(time.time() * 1000)
    thread, attempt, binding = "u7:fixture_run", "attempt_fixture_0001", "binding_fixture"
    source = {"chatId": 9, "messageId": 11, "contentRevision": 1,
        "bodySha256": hashlib.sha256(b"approved fact").hexdigest(), "startByte": 0, "endByte": 13}
    sources = [source]
    coverage = {"inputSourceRefsHash": jcs_sha256(sources), "declaredInputCount": 1,
        "receivedInputCount": 1, "complete": True, "incompleteReasons": []}
    payload = {"outputSchemaVersion": "wb-summary-1", "themes": [{"text": "validated parent", "sourceRefIndexes": [0]}],
        "decisions": [], "risks": [], "todos": [], "unknowns": [], "sourceRefs": sources, "coverage": coverage}
    descriptor = {"summaryNodeId": "summary_parent", "outputSchemaVersion": "wb-summary-1", "exportsLogical": True,
        "rawSourceBindings": [{"sourceIndex": 0, "logicalInputRefIndex": 0, "source": source}], "parentEdges": []}
    step_context = {"jobStepSeq": 1, "stepId": "step_parent", "nodeId": "parent", "entryPhase": "summary_unit",
        "inputVersion": "a" * 64, "entryAttemptId": attempt, "epoch": 1}
    frame = {"modelSettings": {"temperature": 0.2}}
    proof = {"modelInputSemanticHash": jcs_sha256(frame), "actualOutputLimit": 32}
    original = signed_object("WBI1", {"receiptVersion": 2, "verificationId": "input_fixture", "actorUserId": 7,
        "sessionId": "fixture_session", "runId": "fixture_run", "attemptId": attempt, "agentId": "summary",
        "manifestId": "fixture_manifest", "nodeId": "parent", "summaryNodeId": "summary_parent", "unitRouteHash": "a" * 64,
        "unitParentBindingsHash": jcs_sha256([]), "logicalInputCoverage": [0], "inputProofDigest": jcs_sha256(proof),
        "taskInputHash": "b" * 64, "modelInputSemanticHash": jcs_sha256(frame), "outputSchemaVersion": "wb-summary-1",
        "stableSourceRefsCount": 1, "stableSourceRefsHash": jcs_sha256(sources), "issuedAt": now - 1000,
        "expiresAt": now + 60000, "stepId": "step_parent", "jobStepSeq": 1, "unitKind": "piece"}, "receiptSignature")
    route = signed_object("WBSQ1", {"unitDefinitionHash": jcs_sha256(descriptor), "unitRouteHash": "a" * 64,
        "summaryNodeId": "summary_parent", "issuedAt": now - 1000, "expiresAt": now + 60000}, "routeSignature")
    request_raw = jcs_bytes({"actorUserId": 7, "traceId": "trace_fixture"})
    input_response = jcs_bytes({"verificationPhase": "dispatch", "completionPermit": None, "receipt": original})
    request_nonce = "request_nonce_fixture_0001"
    input_record = {"receipt": original, "frame": frame, "proof": proof, "planHash": "c" * 64,
        "stepEvidence": {"stepContext": step_context, "registeredRun": {"producerAttemptId": attempt},
            "unitRouteRaw": base64.b64encode(jcs_bytes(route)).decode()},
        "inputRequestRaw": base64.b64encode(request_raw).decode(), "inputResponseRaw": base64.b64encode(input_response).decode(),
        "inputPath": _INPUT_PATH, "inputRequestNonce": request_nonce,
        "inputResponseHeaders": signed_headers(_INPUT_PATH, request_nonce, request_raw, input_response,
            now - 990, "workbench-input-verification")}
    ack, cleanup, model_result = FakeSDK.evidence(payload, now)
    fingerprint = "d" * 64
    permit = signed_object("WBCV1", {"completionVerificationId": "completion_fixture", "consumerAttemptId": attempt,
        "originalInputVerificationId": original["verificationId"], "originalInputProofDigest": original["inputProofDigest"],
        "issuedAt": now - 100, "expiresAt": now + 60000}, "permitSignature")
    ref = {"refVersion": 1, "refKind": "run_summary", "ledgerOwnerId": "fixture_owner", "resultId": "result_fixture"}
    receipt = {key: original[key] for key in ("actorUserId", "sessionId", "runId", "manifestId", "nodeId", "summaryNodeId",
        "unitRouteHash", "unitParentBindingsHash", "logicalInputCoverage", "inputProofDigest", "taskInputHash",
        "modelInputSemanticHash", "stableSourceRefsCount", "stableSourceRefsHash", "outputSchemaVersion")}
    receipt.update(receiptVersion=2, producerKind="model_call", resultState="complete", resultRef=ref,
        storeIdentity={"identityVersion": 1, "issuer": "nexus-agent-backend", "storeId": "fixture_store"},
        producerAttemptId=attempt, committerAttemptId=attempt, producerCallId="sdk_call_fixture", callFingerprint=fingerprint,
        inputVerificationId="input_fixture", completionVerificationId="completion_fixture", completionVerification=permit,
        createdAt=now - 5, expiresAt=now + 60000, payloadBytes=len(jcs_bytes(payload)), semanticPayloadSha256=jcs_sha256(payload))
    receipt["receiptDigest"] = jcs_sha256(receipt)
    closed = {"modelResult": model_result, "modelResultHash": jcs_sha256(model_result), "runtimeCallId": "sdk_call_fixture",
        "modelClaimedAt": now - 40, "modelSendEnteredAt": now - 30, "modelEndedAt": now - 10,
        "providerAck": ack, "transportClosure": cleanup}
    provenance = {"input": input_record, "descriptor": descriptor, "closed": closed, "graphCallId": "graph_call_fixture"}
    commit = {key: receipt[key] for key in ("actorUserId", "sessionId", "runId", "manifestId", "nodeId", "summaryNodeId", "unitRouteHash")}
    commit.update(operation="finish", resultRef=ref, originalInputVerificationId="input_fixture",
        inputHash=receipt["modelInputSemanticHash"], summaryIdentity={"planHash": "c" * 64}, attemptId=attempt, traceId="trace_fixture")
    evidence = {key: receipt[key] for key in ("actorUserId", "sessionId", "runId", "nodeId", "summaryNodeId", "unitRouteHash",
        "resultRef", "receiptDigest", "producerAttemptId")}
    evidence.update(epoch=1, planHash="c" * 64, attemptId=attempt, leaseId="lease_fixture", leaseVersion=1)
    logical = {key: receipt[key] for key in ("nodeId", "summaryNodeId", "unitRouteHash", "resultRef", "receiptDigest", "outputSchemaVersion")}
    commit_response = {"accepted": True, "finishEvidence": evidence, "logicalOutput": logical}
    commit_raw, response_raw = jcs_bytes(commit), jcs_bytes(commit_response)
    finish = {"request": commit, "response": commit_response, "path": _PATH, "statusCode": 200,
        "requestNonce": request_nonce, "requestRaw": base64.b64encode(commit_raw).decode(),
        "responseRaw": base64.b64encode(response_raw).decode(), "responseHeaders": signed_headers(_PATH, request_nonce,
            commit_raw, response_raw, now, "workbench-source-receipt"), "requestRawSHA256": hashlib.sha256(commit_raw).hexdigest(),
        "responseRawSHA256": hashlib.sha256(response_raw).hexdigest(), "observedAt": now}
    lifecycle = (thread, "sdk_call_fixture", fingerprint, "fixture_store", "fixture_owner", 7, "fixture_session", "fixture_run",
        attempt, attempt, "workbench-v2", "closed", now - 40, now - 30, json.dumps(ack), json.dumps(cleanup), now - 10, now - 10, 4)
    rows = {"summary": (thread, "fixture_store", "fixture_owner", "c" * 64, binding, jcs_bytes(receipt), jcs_bytes(payload),
        jcs_bytes(sources), jcs_bytes(provenance), jcs_bytes(finish), "result_fixture", "parent", "summary_parent", attempt, 1,
        now + 60000, 7, "fixture_session", "fixture_run", attempt), "input": (jcs_bytes(input_record).decode(),),
        "input_call": ("sdk_call_fixture", fingerprint),
        "graph_claim": ("parent", binding, attempt, fingerprint, "data", "sdk_call_fixture", "claimed"),
        "lifecycle": lifecycle, "model_result": (binding, fingerprint, jcs_bytes(model_result).decode(), jcs_sha256(model_result), now - 7)}
    conn = FakeSQLite(rows)
    store = RunStore(SimpleNamespace(conn=conn, lock=asyncio.Lock()))
    return SimpleNamespace(store=store, rows=rows, receipt=receipt, payload=payload, sources=sources,
        finish=finish, attempt=attempt, now=now, thread=thread)


@pytest.mark.asyncio
async def test_durable_summary_requires_real_signed_original_claim_sdk_eof_result_and_finish(durable):
    summary = await durable.store._read_workbench_summary(durable.thread, "result_fixture", finished=True)
    assert summary.payload == durable.payload
    assert summary.receipt["resultRef"]["refKind"] == "run_summary"
    assert json.loads(summary.finish_json)["response"]["accepted"] is True


@pytest.mark.asyncio
@pytest.mark.parametrize("missing", ["graph_claim", "input_call", "lifecycle", "model_result", "input", "summary"])
async def test_missing_claim_or_result_is_not_an_unattempted_or_finished_summary(durable, missing):
    durable.rows[missing] = None
    with pytest.raises(WorkbenchRegistryError):
        await durable.store._read_workbench_summary(durable.thread, "result_fixture", finished=True)


@pytest.mark.asyncio
@pytest.mark.parametrize("field", ["ack", "stream", "connection", "cleanup", "eof", "result_hash", "store", "epoch", "actor"])
async def test_actual_durable_evidence_tampering_is_rejected(durable, field):
    if field in {"ack", "stream", "connection", "cleanup"}:
        lifecycle = list(durable.rows["lifecycle"])
        if field == "ack":
            lifecycle[14] = None
        else:
            closure = json.loads(lifecycle[15])
            closure[{"stream": "stream_closed", "connection": "connection_closed", "cleanup": "cleanup_failed"}[field]] = field == "cleanup"
            lifecycle[15] = json.dumps(closure)
        durable.rows["lifecycle"] = tuple(lifecycle)
    elif field in {"eof", "result_hash"}:
        result = list(durable.rows["model_result"])
        if field == "result_hash":
            result[3] = "e" * 64
        else:
            body = json.loads(result[2]); body["endKind"] = "interrupted"; result[2] = json.dumps(body)
        durable.rows["model_result"] = tuple(result)
    else:
        summary = list(durable.rows["summary"])
        if field == "store": summary[1] = "another_store"
        if field == "epoch": summary[14] = 2
        if field == "actor": summary[16] = 8
        durable.rows["summary"] = tuple(summary)
    with pytest.raises(WorkbenchRegistryError):
        await durable.store._read_workbench_summary(durable.thread, "result_fixture", finished=True)


@pytest.mark.asyncio
async def test_parent_payload_is_read_from_same_durable_store_not_node_text(durable):
    context = {"jobStepSeq": 2, "stepId": "step_child", "nodeId": "child", "entryPhase": "summary_unit",
        "inputVersion": "f" * 64, "entryAttemptId": durable.attempt, "epoch": 1}
    record = {"stepContext": context, "registeredRun": {"storeId": "fixture_store", "ledgerOwnerId": "fixture_owner"}}
    step = WorkbenchOwnedInputStep(durable.thread, 2, "step_child", "child", "summary_child", durable.attempt, 1,
        "f" * 64, durable.now + 60000, "approved_input", json.dumps(record), b"{}", b"{}", b"{}", "{}", "caller_nonce_fixture_0001")
    durable.rows["receiver_step"] = tuple(getattr(step, field) for field in step.__dataclass_fields__)
    durable.rows["graph"] = ("c" * 64, json.dumps({"nodes": [{"nodeId": "child", "parentIds": ["parent"],
        "inputRefs": [{"kind": "node_result", "nodeId": "parent", "outputSchemaVersion": "wb-summary-1"}]}]}))
    binding = {"bindingIndex": 0, "edgeKind": "logical_result", "logicalInputRefIndex": 0, "producerNodeId": "parent",
        "producerSummaryNodeId": "summary_parent", "producerUnitRouteHash": "a" * 64,
        "resultRef": durable.receipt["resultRef"], "receiptDigest": durable.receipt["receiptDigest"]}
    semantics = [{key: durable.receipt[key] for key in ("outputSchemaVersion", "semanticPayloadSha256", "stableSourceRefsHash")}]
    material = SimpleNamespace(parent_bindings_json=jcs_bytes([binding]), frame={"orderedParentSummaries": semantics})
    roles = WorkbenchResponse({}, b"{}", "/internal/agent/workbench/role-runtime/resolve", "role_nonce_fixture_0001",
        jcs_bytes({"planHash": "c" * 64}), {})
    parents = await durable.store.workbench_input_parents(step, material, roles)
    assert len(parents) == 1 and parents[0].payload == durable.payload
    durable.rows["summary"] = None
    with pytest.raises(WorkbenchRegistryError):
        await durable.store.workbench_input_parents(step, material, roles)


def test_plain_model_response_is_not_a_structural_summary_payload():
    with pytest.raises(ModelLifecycleError):
        RunStore._summary_payload("ordinary answer", [], 1)


def test_budget_gate_uses_snapshot_and_persisted_policy_not_usage():
    owner = SimpleNamespace(policy_json=json.dumps({"calls": 3}))
    assert RunStore._workbench_budget_evidence(owner, FakeBudgetSnapshot(), actual_calls=1)["model_calls_started"] == 1
    for snapshot in (FakeBudgetSnapshot(cleanup_pending=1), FakeBudgetSnapshot(quarantined_slots=1),
                     FakeBudgetSnapshot(cleanup_failed=1), FakeBudgetSnapshot(pending_call_reservations=1)):
        with pytest.raises(ModelLifecycleError):
            RunStore._workbench_budget_evidence(owner, snapshot, actual_calls=1)
    with pytest.raises(ModelLifecycleError):
        RunStore._workbench_budget_evidence(owner, {"usage": 1})


def registration_fixture(node_version=2, *, age=0, headers=True, mutate=None):
    from app.subagents.owner_adapters import WorkbenchUnitRuntime
    caller = {"actorUserId": 7, "sessionId": "fixture_session", "runId": "fixture_run", "attemptId": "attempt_fixture_0001",
        "agentId": "summary", "nodeId": "parent", "traceId": "trace_fixture", "manifestId": "fixture_manifest", "scope": {"chatIds": [9]}}
    descriptor = {"summaryNodeId": "summary_parent", "outputSchemaVersion": "wb-summary-1"}
    context = {"catalogId": None, "expectedCatalogVersion": None, "corpusViewId": "fixture_view"}
    now = int(time.time() * 1000)
    route = signed_object("WBSQ1", {"summaryNodeId": descriptor["summaryNodeId"], "unitRouteHash": "a" * 64,
        "unitDefinitionHash": jcs_sha256(descriptor), "issuedAt": now, "expiresAt": now + 60000}, "routeSignature")
    request = {**caller, **context, "operation": "register", "operationId": "registration_fixture", "registrationPhase": "route",
        "registrations": [descriptor]}
    body = {"accepted": True, "registeredNodeIds": [descriptor["summaryNodeId"]], "unitRoutes": [route],
        "registeredNodeVersions": [{"summaryNodeId": descriptor["summaryNodeId"], "unitRouteHash": route["unitRouteHash"], "nodeVersion": node_version}]}
    if mutate is not None: mutate(request, body)
    request_raw, raw = jcs_bytes(request), jcs_bytes(body)
    nonce = "registration_request_nonce_0001"
    response = WorkbenchResponse(body, raw, _PATH, nonce, request_raw,
        signed_headers(_PATH, nonce, request_raw, raw, now - age, "workbench-source-receipt") if headers else {})
    unit = WorkbenchUnitRuntime(descriptor, jcs_bytes(route), None, (), (), jcs_bytes(context), response)
    return unit, caller


def test_registration_version_uses_signed_same_unit_owner_row_not_zero_or_first_version():
    unit, caller = registration_fixture(2)
    original_route = unit.route_raw
    assert unit.registered_node_version(SignedTransport(), caller) == 2
    assert unit.route_raw is original_route
    first, _ = registration_fixture(1)
    assert first.registered_node_version(SignedTransport(), caller) == 1
    assert first.registration_response.raw_body != unit.registration_response.raw_body


@pytest.mark.parametrize("version", [0, -1, True, "2", None, 9223372036854775808])
def test_registration_rejects_nonpositive_or_nonnative_versions(version):
    from app.subagents.owner_adapters import NotReady
    unit, caller = registration_fixture(version)
    with pytest.raises(NotReady): unit.registered_node_version(SignedTransport(), caller)


@pytest.mark.parametrize("change", ["unit", "route", "actor", "scope", "descriptor"])
def test_registration_rejects_signed_foreign_unit_or_owner(change):
    from app.subagents.owner_adapters import NotReady
    def mutate(request, body):
        if change == "unit": body["registeredNodeVersions"][0]["summaryNodeId"] = "foreign_unit"
        if change == "route": body["registeredNodeVersions"][0]["unitRouteHash"] = "b" * 64
        if change == "actor": request["actorUserId"] = 8
        if change == "scope": request["scope"] = {"chatIds": [10]}
        if change == "descriptor": request["registrations"] = []
    unit, caller = registration_fixture(mutate=mutate)
    with pytest.raises(NotReady): unit.registered_node_version(SignedTransport(), caller)


@pytest.mark.parametrize("missing", [True, False])
def test_registration_rejects_missing_headers_or_expired_signed_response(missing):
    from app.efficiency.workbench_transport import WorkbenchTransportError
    unit, caller = registration_fixture(headers=not missing, age=0 if missing else 600000)
    with pytest.raises(WorkbenchTransportError): unit.registered_node_version(SignedTransport(), caller)
