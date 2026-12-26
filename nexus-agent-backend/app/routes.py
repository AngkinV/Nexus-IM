"""FastAPI routes for the Python Agent backend."""
from __future__ import annotations

import asyncio
import contextlib
import json
import logging
import re
import sqlite3
import uuid
from datetime import datetime, timezone
from typing import AsyncIterator, Literal
from zoneinfo import ZoneInfoNotFoundError

from pydantic import BaseModel, ConfigDict, Field, StrictInt
from fastapi import APIRouter, Depends, HTTPException
from fastapi.responses import JSONResponse, StreamingResponse

from .checkpoint import WorkbenchRegistryError, WorkbenchStepQuery, open_run_store, thread_id_for
from .scope import AuthorizedScope, ScopeClient, ScopeDenied
from .config import get_settings
from .knowledge.ingestion import IngestionError, delete_document, ingest_document
from .orchestrator import Event, active_thread_ids, cancel_run, is_run_active, resume_agent, run_agent
from .rag import knowledge_rag, memory_rag
from .memory import get_memory
from .artifacts import ArtifactError, apply_unified_patch
from .attachments import extract_attachment
from .schemas import (
    AttachmentExtractRequest,
    AttachmentExtractResponse,
    InvokeRequest,
    InvokeResponse,
    InvokeResult,
    KnowledgeChunk,
    KnowledgeDeleteRequest,
    KnowledgeDeleteResponse,
    KnowledgeIngestRequest,
    KnowledgeIngestResponse,
    KnowledgeQueryRequest,
    KnowledgeQueryResponse,
    PatchPreviewRequest,
    PatchPreviewResponse,
    ResumeRequest,
    RunQuery,
    TokenUsage,
)
from .security import (
    WORKBENCH_STORE_ROUTE, WorkbenchLedgerAuthentication, verify_internal_signature,
    verify_workbench_ledger_signature, workbench_store_response_headers,
    WORKBENCH_STEP_ROUTE, verify_workbench_step_signature, workbench_step_response_headers,
    WORKBENCH_SUMMARY_ROUTE, WORKBENCH_SUMMARY_RENEW_ROUTE, WORKBENCH_SUMMARY_RELEASE_ROUTE,
    verify_workbench_summary_signature, verify_workbench_summary_authority, workbench_summary_response_headers,
)
from .schemas import WorkbenchRunSnapshot
from .sse import sse_encoder

log = logging.getLogger(__name__)
router = APIRouter()

_SSE_HEADERS = {"Cache-Control": "no-cache, no-transform", "X-Accel-Buffering": "no"}


class WorkbenchStoreRegistrationRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, strict=True)
    actorUserId: StrictInt = Field(gt=0, le=9223372036854775807)
    sessionId: str = Field(min_length=1, max_length=256)
    runId: str = Field(min_length=1, max_length=64)
    traceId: str = Field(pattern=r"^[A-Za-z0-9_-]{1,128}$")
    scope: AuthorizedScope


def _workbench_registration_response(
    auth: WorkbenchLedgerAuthentication, body: dict[str, object], status_code: int,
) -> JSONResponse:
    response = JSONResponse(status_code=status_code, content=body)
    response.headers.update(workbench_store_response_headers(auth, response.body, status_code))
    return response


@router.post(WORKBENCH_STORE_ROUTE)
async def register_workbench_run_store(
    auth: WorkbenchLedgerAuthentication = Depends(verify_workbench_ledger_signature),
):
    def unique_fields(pairs: list[tuple[str, object]]) -> dict[str, object]:
        fields: dict[str, object] = {}
        for name, value in pairs:
            if name in fields:
                raise ValueError("duplicate_field")
            fields[name] = value
        return fields

    try:
        request = WorkbenchStoreRegistrationRequest.model_validate(
            json.loads(auth.raw_body.decode("utf-8"), object_pairs_hook=unique_fields)
        )
    except (ValueError, ZoneInfoNotFoundError):
        return _workbench_registration_response(auth, {"reason": "registered_route_request_invalid"}, 400)
    if (request.actorUserId, request.traceId) != (auth.actor_user_id, auth.trace_id):
        return _workbench_registration_response(auth, {"reason": "internal_identity_mismatch"}, 403)
    try:
        request.scope.bind(auth.actor_user_id, request.sessionId, request.runId)
        scope = await ScopeClient().validate(request.scope)
    except ScopeDenied:
        return _workbench_registration_response(auth, {"reason": "scope_denied"}, 403)
    try:
        async with open_run_store() as store:
            registration = await store.register_workbench_route(
                auth.actor_user_id, request.sessionId, request.runId, auth.trace_id, scope,
                nonce=auth.nonce, request_raw_sha256=auth.raw_sha256,
                request_valid_until_ms=auth.request_valid_until_ms, nonce_expires_at_ms=auth.nonce_expires_at_ms,
            )
    except WorkbenchRegistryError as failure:
        return _workbench_registration_response(auth, {"reason": failure.reason}, failure.status_code)
    except (OSError, sqlite3.Error):
        return _workbench_registration_response(auth, {"reason": "registered_store_unavailable"}, 503)
    return _workbench_registration_response(auth, registration.response_body(auth.nonce), 200)


class WorkbenchQueryStoreIdentity(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, strict=True)
    identityVersion: StrictInt = Field(ge=1, le=1)
    issuer: Literal["nexus-agent-backend"]
    storeId: str = Field(min_length=1, max_length=128)


class WorkbenchQueryStepContext(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, strict=True)
    jobStepSeq: StrictInt = Field(ge=1, le=512)
    stepId: str = Field(min_length=1, max_length=128)
    nodeId: str = Field(min_length=1, max_length=128)
    entryPhase: Literal["summary_unit"]
    inputVersion: str = Field(pattern=r"^[a-f0-9]{64}$")
    entryAttemptId: str = Field(min_length=8, max_length=64)
    epoch: StrictInt = Field(ge=1, le=9007199254740991)


class WorkbenchStepQueryRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, strict=True)
    actorUserId: StrictInt = Field(gt=0, le=9223372036854775807)
    sessionId: str = Field(min_length=1, max_length=256)
    runId: str = Field(min_length=8, max_length=64)
    attemptId: str = Field(min_length=8, max_length=64)
    agentId: str = Field(min_length=1, max_length=128)
    nodeId: str = Field(min_length=1, max_length=128)
    traceId: str = Field(pattern=r"^[A-Za-z0-9_-]{1,128}$")
    scope: AuthorizedScope
    storeIdentity: WorkbenchQueryStoreIdentity
    ledgerOwnerId: str = Field(min_length=1, max_length=128)
    manifestId: str = Field(min_length=1, max_length=256)
    projectionId: str = Field(min_length=1, max_length=256)
    summaryNodeId: str = Field(min_length=1, max_length=256)
    unitRouteHash: str = Field(pattern=r"^[a-f0-9]{64}$")
    stepContext: WorkbenchQueryStepContext


def _workbench_step_response(auth: WorkbenchLedgerAuthentication, body: dict[str, object], status_code: int) -> JSONResponse:
    response = JSONResponse(status_code=status_code, content=body)
    response.headers.update(workbench_step_response_headers(auth, response.body, status_code))
    if len(response.body) > 32768 or sum(len(name) + len(value) + 4 for name, value in response.raw_headers) > 32768:
        response = JSONResponse(status_code=413, content={"reason": "workbench_step_evidence_too_large"})
        response.headers.update(workbench_step_response_headers(auth, response.body, 413))
    return response


@router.post(WORKBENCH_STEP_ROUTE)
async def query_workbench_step(auth: WorkbenchLedgerAuthentication = Depends(verify_workbench_step_signature)):
    def unique_fields(pairs: list[tuple[str, object]]) -> dict[str, object]:
        fields: dict[str, object] = {}
        for name, value in pairs:
            if name in fields:
                raise ValueError("duplicate_field")
            fields[name] = value
        return fields

    try:
        async with open_run_store() as store:
            await store.accept_workbench_query_nonce(nonce=auth.nonce, actor_user_id=auth.actor_user_id,
                trace_id=auth.trace_id, raw_sha256=auth.raw_sha256, valid_until_ms=auth.request_valid_until_ms,
                nonce_expires_at_ms=auth.nonce_expires_at_ms)
            try:
                request = WorkbenchStepQueryRequest.model_validate(
                    json.loads(auth.raw_body.decode("utf-8"), object_pairs_hook=unique_fields))
            except (ValueError, ZoneInfoNotFoundError):
                return _workbench_step_response(auth, {"reason": "workbench_step_query_invalid"}, 400)
            if (request.actorUserId, request.traceId) != (auth.actor_user_id, auth.trace_id):
                return _workbench_step_response(auth, {"reason": "internal_identity_mismatch"}, 403)
            try:
                request.scope.bind(auth.actor_user_id, request.sessionId, request.runId)
                scope = await ScopeClient().validate(request.scope)
            except ScopeDenied:
                return _workbench_step_response(auth, {"reason": "scope_denied"}, 403)
            evidence = await store.workbench_step_evidence(actor_user_id=request.actorUserId, session_id=request.sessionId,
                run_id=request.runId, attempt_id=request.attemptId, agent_id=request.agentId, node_id=request.nodeId,
                trace_id=request.traceId, step_id=request.stepContext.stepId,
                query=WorkbenchStepQuery(request.storeIdentity.model_dump(), request.ledgerOwnerId, scope,
                    request.manifestId, request.projectionId, request.summaryNodeId, request.unitRouteHash,
                    request.stepContext.model_dump()))
    except WorkbenchRegistryError as failure:
        return _workbench_step_response(auth, {"reason": failure.reason}, failure.status_code)
    except (OSError, sqlite3.Error):
        return _workbench_step_response(auth, {"reason": "registered_store_unavailable"}, 503)
    return _workbench_step_response(auth, {**evidence, "requestNonce": auth.nonce}, 200)


class WorkbenchSummaryRef(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, strict=True)
    refVersion: StrictInt = Field(ge=1, le=1)
    refKind: Literal["run_summary"]
    ledgerOwnerId: str = Field(min_length=1, max_length=128)
    resultId: str = Field(min_length=1, max_length=128)


class WorkbenchSummaryProducer(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, strict=True)
    runId: str = Field(min_length=8, max_length=64)
    nodeId: str = Field(min_length=1, max_length=128)
    summaryNodeId: str = Field(min_length=1, max_length=256)
    unitRouteHash: str = Field(pattern=r"^[a-f0-9]{64}$")
    inputVerificationId: str = Field(min_length=1, max_length=128)
    inputProofDigest: str = Field(pattern=r"^[a-f0-9]{64}$")
    modelInputSemanticHash: str = Field(pattern=r"^[a-f0-9]{64}$")
    outputSchemaVersion: Literal["wb-summary-1"]


class WorkbenchSummaryTarget(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, strict=True)
    operation: Literal["own_finish", "cache_commit", "parent_read", "input_verify"]
    nodeId: str = Field(min_length=1, max_length=128)
    summaryNodeId: str = Field(min_length=1, max_length=256)
    unitRouteHash: str = Field(pattern=r"^[a-f0-9]{64}$")
    operationId: str | None = Field(max_length=128)
    cacheKey: str | None = Field(max_length=128)


class WorkbenchSummaryBinding(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, strict=True)
    purpose: Literal["self_publish", "parent_input"]
    inputRelation: Literal["self_unit", "internal_unit", "logical_result"]
    bindingIndex: StrictInt | None = Field(ge=0, le=7)
    logicalInputRefIndex: StrictInt | None = Field(ge=0, le=511)
    receiverStepContext: WorkbenchQueryStepContext
    unitParentBindingsHash: str = Field(pattern=r"^[a-f0-9]{64}$")
    operationTarget: WorkbenchSummaryTarget
    actorUserId: StrictInt = Field(gt=0, le=9223372036854775807)
    sessionId: str = Field(min_length=1, max_length=256)
    runId: str = Field(min_length=8, max_length=64)
    manifestId: str = Field(min_length=1, max_length=256)
    projectionId: str = Field(min_length=1, max_length=256)
    resultRef: WorkbenchSummaryRef
    expectedProducer: WorkbenchSummaryProducer
    metadataQueryId: str = Field(min_length=1, max_length=128)
    leaseId: str = Field(min_length=1, max_length=128)
    holderId: str = Field(min_length=1, max_length=256)


class WorkbenchSummaryAuthority(WorkbenchSummaryBinding):
    authorityKind: Literal["summary_metadata"]
    permitVersion: StrictInt = Field(ge=2, le=2)
    queryPermitId: str = Field(min_length=1, max_length=128)
    consumerAttemptId: str = Field(min_length=8, max_length=64)
    consumerAgentId: str = Field(min_length=1, max_length=128)
    consumerNodeId: str = Field(min_length=1, max_length=128)
    receiverSummaryNodeId: str = Field(min_length=1, max_length=256)
    authorityVersion: StrictInt = Field(ge=1, le=9007199254740991)
    parentLeaseExpiresAt: StrictInt = Field(gt=0, le=9007199254740991)
    issuedAt: StrictInt = Field(gt=0, le=9007199254740991)
    expiresAt: StrictInt = Field(gt=0, le=9007199254740991)
    permitSignature: str = Field(pattern=r"^[a-f0-9]{64}$")


class WorkbenchSummaryMetadataRequest(WorkbenchSummaryBinding):
    traceId: str = Field(pattern=r"^[A-Za-z0-9_-]{1,128}$")
    attemptId: str = Field(min_length=8, max_length=64)
    agentId: str = Field(min_length=1, max_length=128)
    nodeId: str = Field(min_length=1, max_length=128)
    readAuthority: WorkbenchSummaryAuthority
    sourceCursor: str | None = Field(min_length=1, max_length=128)


class WorkbenchSummaryHoldBinding(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, strict=True)
    metadataHoldId: str = Field(min_length=1, max_length=128)
    purpose: Literal["self_publish", "parent_input"]
    inputRelation: Literal["self_unit", "internal_unit", "logical_result"]
    bindingIndex: StrictInt | None = Field(ge=0, le=7)
    operationTargetHash: str = Field(pattern=r"^[a-f0-9]{64}$")


class WorkbenchSummaryHoldToken(WorkbenchSummaryHoldBinding):
    holdToken: str = Field(min_length=16, max_length=256)


class WorkbenchSummaryRenewToken(WorkbenchSummaryHoldToken):
    holdVersion: StrictInt = Field(ge=1, le=9007199254740991)


class WorkbenchSummaryRenewBinding(WorkbenchSummaryHoldBinding):
    holdVersion: StrictInt = Field(ge=1, le=9007199254740991)
    holdTokenHash: str = Field(pattern=r"^[a-f0-9]{64}$")


class WorkbenchSummaryHoldOwner(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, strict=True)
    actorUserId: StrictInt = Field(gt=0, le=9223372036854775807)
    sessionId: str = Field(min_length=1, max_length=256)
    runId: str = Field(min_length=8, max_length=64)
    attemptId: str = Field(min_length=8, max_length=64)
    manifestId: str = Field(min_length=1, max_length=256)
    leaseId: str = Field(min_length=1, max_length=128)
    holderId: str = Field(min_length=1, max_length=256)


class WorkbenchSummaryRenewAuthority(WorkbenchSummaryHoldOwner):
    permitVersion: StrictInt = Field(ge=2, le=2)
    parentLeaseExpiresAt: StrictInt = Field(gt=0, le=9007199254740991)
    issuedAt: StrictInt = Field(gt=0, le=9007199254740991)
    expiresAt: StrictInt = Field(gt=0, le=9007199254740991)
    holds: list[WorkbenchSummaryRenewBinding] = Field(min_length=1, max_length=64)
    permitSignature: str = Field(pattern=r"^[a-f0-9]{64}$")


class WorkbenchSummaryReleaseRequest(WorkbenchSummaryHoldOwner):
    traceId: str = Field(pattern=r"^[A-Za-z0-9_-]{1,128}$")
    holds: list[WorkbenchSummaryHoldToken] = Field(min_length=1, max_length=64)


class WorkbenchSummaryRenewRequest(WorkbenchSummaryHoldOwner):
    traceId: str = Field(pattern=r"^[A-Za-z0-9_-]{1,128}$")
    holds: list[WorkbenchSummaryRenewToken] = Field(min_length=1, max_length=64)
    renewAuthority: WorkbenchSummaryRenewAuthority


def _workbench_summary_response(auth: WorkbenchLedgerAuthentication, path: str, body: dict[str, object],
                                status_code: int) -> JSONResponse:
    response = JSONResponse(status_code=status_code, content=body)
    response.headers.update(workbench_summary_response_headers(auth, response.body, status_code, path))
    if len(response.body) + sum(len(name) + len(value) + 4 for name, value in response.raw_headers) > 32768:
        response = JSONResponse(status_code=413, content={"reason": "workbench_summary_response_too_large"})
        response.headers.update(workbench_summary_response_headers(auth, response.body, 413, path))
    return response


async def _workbench_summary_request(auth: WorkbenchLedgerAuthentication, path: str) -> JSONResponse:
    import hashlib

    from .efficiency.workbench_transport import WorkbenchTransport, WorkbenchTransportError

    def unique_fields(pairs):
        fields = {}
        for name, value in pairs:
            if name in fields:
                raise ValueError("duplicate_field")
            fields[name] = value
        return fields

    def nonfinite(value):
        raise ValueError("nonfinite_number")

    request_model = {WORKBENCH_SUMMARY_ROUTE: WorkbenchSummaryMetadataRequest,
        WORKBENCH_SUMMARY_RENEW_ROUTE: WorkbenchSummaryRenewRequest,
        WORKBENCH_SUMMARY_RELEASE_ROUTE: WorkbenchSummaryReleaseRequest}[path]
    try:
        async with open_run_store() as store:
            await store.accept_workbench_query_nonce(nonce=auth.nonce, actor_user_id=auth.actor_user_id,
                trace_id=auth.trace_id, raw_sha256=auth.raw_sha256, valid_until_ms=auth.request_valid_until_ms,
                nonce_expires_at_ms=auth.nonce_expires_at_ms)
            if len(auth.raw_body) + auth.header_bytes > 32768:
                return _workbench_summary_response(auth, path, {"reason": "workbench_summary_request_too_large"}, 413)
            try:
                request = request_model.model_validate(json.loads(auth.raw_body.decode("utf-8"),
                    object_pairs_hook=unique_fields, parse_constant=nonfinite)).model_dump()
            except ValueError:
                return _workbench_summary_response(auth, path, {"reason": "workbench_summary_request_invalid"}, 400)
            if (request["actorUserId"], request["traceId"]) != (auth.actor_user_id, auth.trace_id):
                return _workbench_summary_response(auth, path, {"reason": "internal_identity_mismatch"}, 403)
            if path == WORKBENCH_SUMMARY_ROUTE:
                authority = request["readAuthority"]
                verify_workbench_summary_authority("WBSQ1", authority)
                target = request["operationTarget"]
                if (any(request[key] != authority[key] for key in WorkbenchSummaryBinding.model_fields)
                        or any(request[key] != authority[other] for key, other in
                            (("attemptId", "consumerAttemptId"), ("agentId", "consumerAgentId"), ("nodeId", "consumerNodeId")))
                        or request["nodeId"] != target["nodeId"]
                        or request["nodeId"] != request["receiverStepContext"]["nodeId"]
                        or target["summaryNodeId"] != authority["receiverSummaryNodeId"]
                        or target["unitRouteHash"] != request["receiverStepContext"]["inputVersion"]
                        or request["expectedProducer"]["runId"] != request["runId"]):
                    raise WorkbenchRegistryError("workbench_summary_authority_binding_mismatch", 403)
                if request["purpose"] == "self_publish":
                    if (request["inputRelation"] != "self_unit" or request["bindingIndex"] is not None
                            or request["logicalInputRefIndex"] is not None
                            or target["operation"] not in {"own_finish", "cache_commit"}
                            or any(request["expectedProducer"][key] != target[key] for key in
                                ("nodeId", "summaryNodeId", "unitRouteHash"))):
                        raise WorkbenchRegistryError("workbench_summary_self_binding_mismatch", 403)
                if request["purpose"] == "parent_input":
                    if (request["inputRelation"] == "self_unit" or request["bindingIndex"] is None
                            or target["operation"] not in {"parent_read", "input_verify"}
                            or (request["inputRelation"] == "logical_result") != (request["logicalInputRefIndex"] is not None)):
                        raise WorkbenchRegistryError("workbench_summary_parent_binding_mismatch", 403)
                body = await store.workbench_summary_metadata(WorkbenchTransport(), request, auth.nonce)
                return _workbench_summary_response(auth, path, body, 200)
            if len({token["metadataHoldId"] for token in request["holds"]}) != len(request["holds"]):
                raise WorkbenchRegistryError("workbench_summary_duplicate_hold", 400)
            if path == WORKBENCH_SUMMARY_RENEW_ROUTE:
                authority = request["renewAuthority"]
                verify_workbench_summary_authority("WBSH1", authority)
                bound = [{**{key: token[key] for key in (*WorkbenchSummaryHoldBinding.model_fields, "holdVersion")},
                    "holdTokenHash": hashlib.sha256(token["holdToken"].encode()).hexdigest()} for token in request["holds"]]
                if (any(request[key] != authority[key] for key in WorkbenchSummaryHoldOwner.model_fields)
                        or bound != authority["holds"]):
                    raise WorkbenchRegistryError("workbench_summary_renew_binding_mismatch", 403)
            body = await store.workbench_summary_holds(WorkbenchTransport(), request, renew=path == WORKBENCH_SUMMARY_RENEW_ROUTE)
            return _workbench_summary_response(auth, path, body, 200)
    except WorkbenchRegistryError as failure:
        return _workbench_summary_response(auth, path, {"reason": failure.reason}, failure.status_code)
    except WorkbenchTransportError as failure:
        return _workbench_summary_response(auth, path, {"reason": failure.reason}, 403)
    except HTTPException as failure:
        detail = failure.detail
        reason = detail.get("reason") if isinstance(detail, dict) else None
        if not isinstance(reason, str) or re.fullmatch(r"[a-z_]{1,128}", reason) is None:
            reason = "workbench_summary_authority_invalid"
        return _workbench_summary_response(auth, path, {"reason": reason}, failure.status_code)
    except (OSError, sqlite3.Error):
        return _workbench_summary_response(auth, path, {"reason": "registered_store_unavailable"}, 503)
    except (ValueError, TypeError, KeyError, IndexError, OverflowError):
        return _workbench_summary_response(auth, path, {"reason": "workbench_durable_summary_evidence_invalid"}, 503)


@router.post(WORKBENCH_SUMMARY_ROUTE)
async def query_workbench_summary(auth: WorkbenchLedgerAuthentication = Depends(verify_workbench_summary_signature)):
    return await _workbench_summary_request(auth, WORKBENCH_SUMMARY_ROUTE)


@router.post(WORKBENCH_SUMMARY_RENEW_ROUTE)
async def renew_workbench_summary_holds(auth: WorkbenchLedgerAuthentication = Depends(verify_workbench_summary_signature)):
    return await _workbench_summary_request(auth, WORKBENCH_SUMMARY_RENEW_ROUTE)


@router.post(WORKBENCH_SUMMARY_RELEASE_ROUTE)
async def release_workbench_summary_holds(auth: WorkbenchLedgerAuthentication = Depends(verify_workbench_summary_signature)):
    return await _workbench_summary_request(auth, WORKBENCH_SUMMARY_RELEASE_ROUTE)


def _actor_mismatch_stream(run_id: str | None = None) -> StreamingResponse:
    async def err():
        encode = sse_encoder()
        identity = {"runId": run_id or uuid.uuid4().hex, "attemptId": uuid.uuid4().hex,
                    "at": 0, "runtimeContractVersion": 1}
        yield encode("error", {**identity, "sequence": 1, "scope": "run",
                               "code": "AGENT_AUTHZ_40301", "message": "actor mismatch"})
        yield encode("done", {**identity, "sequence": 2, "finishReason": "error", "resumable": False})
    return StreamingResponse(err(), media_type="text/event-stream")


def _event_stream(events: AsyncIterator[Event]) -> StreamingResponse:
    async def stream():
        encode = sse_encoder()
        # Closing the run when the client goes away is what cancels the model call.
        async with contextlib.aclosing(events) as source:
            async for event in source:
                if event.name != "__final__":
                    yield encode(event.name, event.data)

    return StreamingResponse(stream(), media_type="text/event-stream", headers=_SSE_HEADERS)


@router.get("/v1/agent/health")
def health():
    s = get_settings()
    return {
        "status": "UP",
        "modelProvider": s.model_provider if s.use_real_model else "mock",
        "model": s.model_name,
        "engine": s.engine,
        "time": datetime.now(timezone.utc).astimezone().isoformat(),
    }


_FAIL_CLOSED_INVOKE_OPS = {"CHAT_SUMMARY", "TODO_EXTRACT", "REPLY_SUGGEST"}


def _invoke_error_response(
    trace_id: str,
    *,
    code: str,
    message: str,
    finish_reason: str,
    reason: str | None = None,
    output_error: str | None = None,
    status_code: int = 502,
) -> JSONResponse:
    status = status_code
    if code == "AGENT_PARAM_40001":
        status = 400
    elif code == "AGENT_AUTHZ_40301":
        status = 403
    elif code == "AGENT_TIMEOUT_50401" or finish_reason == "timeout":
        status = 504
        code = "AGENT_TIMEOUT_50401"
    body: dict[str, object] = {
        "code": code,
        "message": message[:200],
        "traceId": trace_id,
        "finishReason": finish_reason,
    }
    if reason:
        body["reason"] = reason
    if output_error:
        body["outputError"] = output_error[:200]
    return JSONResponse(status_code=status, content=body)


@router.post("/v1/agent/invoke", response_model=InvokeResponse)
async def invoke(request: InvokeRequest, ctx: dict = Depends(verify_internal_signature)):
    if request.actor.userId != ctx["actorUserId"]:
        if request.workbench is not None:
            return _invoke_error_response(request.traceId, code="AGENT_AUTHZ_40301",
                message="actor mismatch", finish_reason="error", reason="workbench_identity_mismatch")
        return JSONResponse(status_code=403, content={"code": "AGENT_AUTHZ_40301", "message": "actor mismatch"})
    if request.traceId != ctx["traceId"]:
        if request.workbench is not None:
            return _invoke_error_response(request.traceId, code="AGENT_PARAM_40001",
                message="trace mismatch", finish_reason="error", reason="workbench_trace_mismatch")
        return JSONResponse(status_code=400, content={"code": "AGENT_PARAM_40001", "message": "trace mismatch"})

    final: dict | None = None
    error_message: str | None = None
    error_code: str | None = None
    error_reason: str | None = None
    # Non-streaming callers have no way to continue a run, so a failed one is not kept.
    async for event in run_agent(request, provider=ctx.get("provider"), keep_failed=False):
        if event.name == "__final__":
            final = event.data["result"]
        elif event.name == "error":
            error_code = event.data.get("code") or error_code
            error_reason = event.data.get("reason") or error_reason
            error_message = event.data.get("message") or ("Workbench run failed" if request.workbench is not None else "model call failed")
    if request.workbench is not None and (final is None or error_message is not None or final.get("finishReason") != "stop"):
        return _invoke_error_response(
            request.traceId, code=error_code or "AGENT_SYS_50001",
            message=error_message or "Workbench run failed",
            finish_reason=(final or {}).get("finishReason") or "error",
            reason=error_reason or ("workbench_run_conflict" if error_code == "AGENT_RUN_40901" else "workbench_run_failed"),
            status_code={"AGENT_WORKBENCH_50301": 503, "AGENT_RUN_40901": 409, "AGENT_RUN_40902": 409}.get(error_code, 500),
        )
    op = request.session.operationType
    if op in _FAIL_CLOSED_INVOKE_OPS or request.session.presetSnapshot is not None:
        finish_reason = (final or {}).get("finishReason") or "error"
        output_error = (final or {}).get("outputError")
        if final is None or finish_reason != "stop" or error_message is not None:
            code = error_code or ("AGENT_TIMEOUT_50401" if finish_reason == "timeout" else "AGENT_MODEL_50202")
            message = output_error or error_message or f"{op} failed ({finish_reason})"
            return _invoke_error_response(
                request.traceId,
                code=code,
                message=message,
                finish_reason=finish_reason,
                reason=error_reason,
                output_error=output_error,
            )
        if op == "TODO_EXTRACT" and not isinstance(final.get("todos"), list):
            return _invoke_error_response(
                request.traceId,
                code="AGENT_MODEL_50202",
                message=output_error or "Todo extraction did not return a valid todo list",
                finish_reason="invalid_output",
                output_error=output_error,
            )
        if op == "CHAT_SUMMARY" and (not isinstance(final.get("answer"), str) or not final["answer"].strip()):
            return _invoke_error_response(
                request.traceId,
                code="AGENT_MODEL_50202",
                message="Chat summary returned empty content",
                finish_reason="invalid_output",
            )
        if op == "REPLY_SUGGEST":
            draft = final.get("draft")
            alternatives = final.get("alternatives")
            valid_alternatives = alternatives is None or (
                isinstance(alternatives, list) and all(isinstance(item, str) for item in alternatives)
            )
            if not isinstance(draft, str) or not draft.strip() or not valid_alternatives:
                return _invoke_error_response(
                    request.traceId,
                    code="AGENT_MODEL_50202",
                    message=output_error or "Reply suggestion did not return a valid draft",
                    finish_reason="invalid_output",
                    output_error=output_error,
                )
        return InvokeResponse(traceId=request.traceId, result=InvokeResult(**final))

    if final is None:
        final = InvokeResult(answer="", usage=TokenUsage(), finishReason="error").model_dump()
    if error_message and not final.get("answer"):
        # Display-only note for the non-streaming caller; the engine never
        # persists error text to memory. Partial streamed text is kept as-is.
        final["answer"] = f"（模型调用失败：{error_message}）"
    return InvokeResponse(traceId=request.traceId, result=InvokeResult(**final))


@router.post("/v1/agent/invoke/stream")
async def invoke_stream(request: InvokeRequest, ctx: dict = Depends(verify_internal_signature)):
    if request.actor.userId != ctx["actorUserId"]:
        return _actor_mismatch_stream(request.runId)
    if request.traceId != ctx["traceId"]:
        return JSONResponse(status_code=400, content={"code": "AGENT_PARAM_40001", "message": "trace mismatch"})
    return _event_stream(run_agent(request, provider=ctx.get("provider")))


@router.post("/v1/agent/runs/resume/stream")
async def resume_stream(request: ResumeRequest, ctx: dict = Depends(verify_internal_signature)):
    """Continue an unfinished run. Java re-checks session ownership and re-sends
    the provider credentials; the run itself stored neither."""
    if request.actor.userId != ctx["actorUserId"]:
        return _actor_mismatch_stream(request.runId)
    if request.traceId != ctx["traceId"]:
        return JSONResponse(status_code=400, content={"code": "AGENT_PARAM_40001", "message": "trace mismatch"})
    return _event_stream(resume_agent(request, provider=ctx.get("provider")))


@router.post("/v1/agent/runs/cancel")
async def cancel_run_route(request: ResumeRequest, ctx: dict = Depends(verify_internal_signature)):
    if request.actor.userId != ctx["actorUserId"]:
        return JSONResponse(status_code=403, content={"code": "AGENT_AUTHZ_40301", "message": "actor mismatch"})
    if request.traceId != ctx["traceId"]:
        return JSONResponse(status_code=400, content={"code": "AGENT_PARAM_40001", "message": "trace mismatch"})
    status = await cancel_run(request.actor.userId, request.sessionId, request.runId)
    return {"runId": request.runId, "status": status}


@router.post("/v1/agent/runs/pending")
async def pending_runs(request: RunQuery, ctx: dict = Depends(verify_internal_signature)):
    if request.actor.userId != ctx["actorUserId"]:
        return JSONResponse(status_code=403, content={"code": "AGENT_AUTHZ_40301", "message": "actor mismatch"})
    runs, finished, finished_scopes = [], [], {}
    async with open_run_store() as store:
        records = await store.pending(request.actor.userId, request.sessionId)
        graph = None
        for record in records:
            try:
                if record.protocol not in {"legacy", "workbench-v2"}:
                    raise ScopeDenied()
                if record.protocol == "legacy" and (record.snapshot_json is not None or record.attempt_id is not None):
                    raise ScopeDenied()
                if record.protocol == "workbench-v2":
                    if (type(record.attempt_id) is not str
                            or re.fullmatch(r"[0-9a-f]{32}", record.attempt_id) is None):
                        raise ScopeDenied()
                    invocation = WorkbenchRunSnapshot.model_validate_json(record.snapshot_json).request
                    if (record.thread_id != thread_id_for(request.actor.userId, record.run_id)
                            or (invocation.actor.userId, invocation.session.sessionId, invocation.runId,
                                invocation.session.operationType)
                            != (record.actor_user_id, record.session_id, record.run_id, record.operation_type)):
                        raise ScopeDenied()
                    scope = invocation.scope
                if record.protocol == "legacy":
                    if graph is None:
                        from .orchestrator import get_graph_builder
                        graph = get_graph_builder().compile(checkpointer=store.saver)
                    snapshot = await graph.aget_state({"configurable": {"thread_id": record.thread_id}})
                    scope = AuthorizedScope.model_validate(snapshot.values['request']['scope'])
                scope.bind(request.actor.userId, request.sessionId, record.run_id)
                scope = await ScopeClient().validate(scope)
            except (ScopeDenied, ValueError, TypeError, KeyError):
                continue
            runs.append({
                "runId": record.run_id, "operationType": record.operation_type,
                "updatedAt": record.updated_at,
                "active": is_run_active(record.actor_user_id, record.run_id),
                "scope": scope.model_dump(),
            })
        # Keep the original list[str] shape. Scope metadata is separate; never
        # expose terminal bodies during discovery, even for authorized runs.
        for run_id in await store.finished(request.actor.userId, request.sessionId):
            try:
                stored = await store.result(thread_id_for(request.actor.userId, run_id), request.sessionId)
                scope = AuthorizedScope.model_validate(stored['result']['scope'])
                scope.bind(request.actor.userId, request.sessionId, run_id)
                scope = await ScopeClient().validate(scope)
            except (ScopeDenied, ValueError, TypeError, KeyError):
                continue
            finished.append(run_id)
            finished_scopes[run_id] = scope.model_dump()
    return {"runs": runs, "finished": finished, "finishedScopes": finished_scopes}


@router.post("/v1/agent/runs/purge")
async def purge_runs(request: RunQuery, ctx: dict = Depends(verify_internal_signature)):
    """Drop a session's unfinished runs (called when the session is deleted)."""
    if request.actor.userId != ctx["actorUserId"]:
        return JSONResponse(status_code=403, content={"code": "AGENT_AUTHZ_40301", "message": "actor mismatch"})
    async with open_run_store() as store:
        records = await store.pending(request.actor.userId, request.sessionId)
        if any(record.thread_id in active_thread_ids() for record in records):
            return JSONResponse(status_code=409, content={"code": "AGENT_RUN_40901", "message": "session has an active run"})
        purged = await store.purge_session(
            request.actor.userId, request.sessionId, keep=set())
    await get_memory().clear(request.actor.userId, request.sessionId)
    try:
        await memory_rag.purge_session(request.actor.userId, request.sessionId)
    except Exception:
        # No bodies/credentials in the diagnostic. Java tombstone remains authority.
        log.warning("session memory physical cleanup incomplete")
    return {"purged": purged}


# ---------- Workbench documents ----------
#
# Java owns the uploaded bytes and the ownership checks; these two endpoints only
# read a file and dry-run a patch. Neither writes anything.


@router.post("/v1/agent/attachments/extract", response_model=AttachmentExtractResponse)
async def extract_upload(
    request: AttachmentExtractRequest,
    ctx: dict = Depends(verify_internal_signature),
):
    import base64
    import binascii

    try:
        content = base64.b64decode(request.contentBase64, validate=True)
    except (binascii.Error, ValueError) as exc:
        raise HTTPException(status_code=400, detail="The upload is not valid base64") from exc
    try:
        extracted = await asyncio.to_thread(extract_attachment, request.fileName, content)
    except ValueError as exc:
        # The reason is meant for the person who uploaded the file.
        raise HTTPException(status_code=422, detail=str(exc)) from exc
    return extracted


@router.post("/v1/agent/artifacts/patch-preview", response_model=PatchPreviewResponse)
async def preview_patch(
    request: PatchPreviewRequest,
    ctx: dict = Depends(verify_internal_signature),
):
    import hashlib

    try:
        after = await asyncio.to_thread(apply_unified_patch, request.original, request.patch, request.fileName)
    except ArtifactError as exc:
        raise HTTPException(status_code=422, detail=str(exc)) from exc
    return {
        "content": after,
        "baseHash": hashlib.sha256(request.original.encode("utf-8")).hexdigest(),
        "patchHash": hashlib.sha256(request.patch.encode("utf-8")).hexdigest(),
    }


# ---------- Module B: knowledge base ----------
#
# All three routes share the same HMAC-verified internal contract used by
# /v1/agent/invoke. The kbId/docId in the body must already exist on the
# Java side (refused there for cross-user requests); Python is a dumb
# worker that trusts the HMAC and processes the file path it is given.


@router.post("/v1/knowledge/ingest", response_model=KnowledgeIngestResponse)
async def knowledge_ingest(
    request: KnowledgeIngestRequest,
    ctx: dict = Depends(verify_internal_signature),
):
    """Synchronous ingestion: load → split → embed → write to ChromaDB.

    On success returns chunkCount + status="READY".
    On any failure returns 502 with a short reason that fits the
    agent_knowledge_document.error_message column on the Java side.
    """
    try:
        result = await ingest_document(
            kb_id=request.kbId,
            doc_id=request.docId,
            file_path=request.filePath,
            file_type=request.fileType,
            file_name=request.fileName,
            user_id=request.userId,
            chunk_size=request.chunkSize,
            chunk_overlap=request.chunkOverlap,
            embedding_model=request.embeddingModel,
            provider=ctx.get("provider"),
        )
        return KnowledgeIngestResponse(
            kbId=request.kbId,
            docId=result.doc_id,
            chunkCount=result.chunk_count,
            status=result.status,
            embeddingDimension=result.embedding_dimension,
        )
    except IngestionError as exc:
        log.warning("knowledge_ingest failed: kb=%s doc=%s err=%s",
                    request.kbId, request.docId, exc)
        return JSONResponse(
            status_code=502,
            content={
                "code": "AGENT_KB_INGEST_50203",
                "message": str(exc)[:480],
            },
        )


@router.post("/v1/knowledge/delete", response_model=KnowledgeDeleteResponse)
async def knowledge_delete(
    request: KnowledgeDeleteRequest,
    ctx: dict = Depends(verify_internal_signature),
):
    """Delete vectors from ChromaDB.

    docId=None deletes the whole KB (used when Java drops a KnowledgeBase
    row); docId=<value> deletes a single document. Returning 0 deletedCount
    is a non-error result (the doc may have been PENDING and never ingested).
    """
    try:
        deleted = await delete_document(kb_id=request.kbId, doc_id=request.docId)
        return KnowledgeDeleteResponse(
            kbId=request.kbId, docId=request.docId, deletedCount=deleted,
        )
    except IngestionError as exc:
        log.warning("knowledge_delete failed: kb=%s doc=%s err=%s",
                    request.kbId, request.docId, exc)
        return JSONResponse(
            status_code=502,
            content={
                "code": "AGENT_KB_INGEST_50203",
                "message": str(exc)[:480],
            },
        )


@router.post("/v1/knowledge/query", response_model=KnowledgeQueryResponse)
async def knowledge_query(
    request: KnowledgeQueryRequest,
    ctx: dict = Depends(verify_internal_signature),
):
    """Read-only retrieval: empty matches are distinct from unavailable retrieval."""
    if request.userId != ctx.get("actorUserId"):
        raise HTTPException(status_code=403, detail="actor mismatch")
    status = "ready-empty"
    try:
        pairs = await knowledge_rag.retrieve(
            kb_id=request.kbId, query=request.query, top_k=request.topK,
            user_id=request.userId, embedding_model=request.embeddingModel,
            provider=ctx.get("provider"), active_doc_ids=request.activeDocIds,
        )
        status = "ready-hits" if pairs else "ready-empty"
    except knowledge_rag.KnowledgeRetrievalError as exc:
        status, pairs = exc.status, []
    chunks: list[KnowledgeChunk] = []
    for doc, score in pairs:
        meta = dict(doc.metadata or {})
        chunks.append(KnowledgeChunk(
            chunkId=str(meta.get("chunkId", "")),
            text=doc.page_content,
            score=float(score) if score is not None else None,
            metadata=meta,
        ))
    return KnowledgeQueryResponse(
        kbId=request.kbId, query=request.query, chunks=chunks, status=status,
    )
