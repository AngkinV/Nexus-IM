"""Mode B read-evidence contracts, synthetic SOURCE only (2026-12-20).

No real credentials, services, database or model are required. These sources
were not run in the source window. Passing serialization is not real business
acceptance or permission to access a real chat.
"""
from copy import deepcopy
import json
from types import SimpleNamespace

import pytest
from pydantic import ValidationError

from app import orchestrator
from app.schemas import InvokeRequest, InvokeResponse, InvokeResult, ModeBReadEvidence
from app.scope import AuthorizedScope, scope_hash


def request(operation="CHAT_SUMMARY", target=17):
    run_id, session = "run_modeb_001", "as_oneshot_fixture"
    raw = dict(schemaVersion=1, grantId="fixture_grant", actorUserId=7,
        sessionId=session, runId=run_id, bindingVersion=1, authorizationVersion=1,
        sessionGeneration=1, chatIds=[5], contactUserIds=[],
        timeRange=dict(fromInclusive=None, toExclusive=None, timeZone="UTC"))
    raw["scopeKey"] = scope_hash(raw)
    scope = AuthorizedScope.model_validate(raw)
    return InvokeRequest(runId=run_id, traceId="trace_modeb", scope=scope,
        actor={"userId": 7, "username": "fixture"},
        session={"sessionId": session, "operationType": operation},
        input={"text": "Actual current-chat question", "chatId": 5,
               "summaryRangeType": "LAST_N_MESSAGES", "rangeValue": 24,
               **({"targetMessageId": target} if operation == "REPLY_SUGGEST" else {})})


def record(req, *, call_id="read-1", payload=None, status="SUCCESS", arguments=None):
    reply = req.session.operationType == "REPLY_SUGGEST"
    tool = "get_message_by_id" if reply else "get_recent_messages"
    if arguments is None:
        arguments = {"message_id": req.input.targetMessageId} if reply else {"chat_id": 5, "limit": 24}
    if payload is None:
        payload = {"chatId": 5, "messageId": req.input.targetMessageId, "content": "Read target body"} if reply else {
            "chatId": 5, "messages": [{"messageId": 11, "content": "first"}, {"messageId": 12, "content": "second"}]}
    answer = '{"draft":"Grounded reply","alternatives":[]}' if reply else '{"todos":[]}' if req.session.operationType == "TODO_EXTRACT" else "Grounded summary"
    return dict(messages=[
        {"role": "user", "content": req.input.text},
        {"role": "assistant", "content": "", "tool_calls": [{"id": call_id,
            "type": "function", "function": {"name": tool, "arguments": json.dumps(arguments)}}]},
        {"role": "tool", "tool_call_id": call_id, "name": tool, "content": json.dumps(payload)},
        {"role": "assistant", "content": answer}],
        tool_calls=[{"callId": call_id, "toolName": tool, "status": status, "latencyMs": 1}],
        answer=answer, last_text=answer, finish_reason="stop", model_calls=2)


@pytest.mark.parametrize("operation", ["CHAT_SUMMARY", "TODO_EXTRACT", "REPLY_SUGGEST"])
def test_only_real_successful_matching_tool_bodies_produce_evidence(operation):
    req = request(operation)
    evidence = orchestrator._mode_b_read_evidence(record(req), req)
    assert evidence is not None
    assert evidence.operationType == operation
    assert (evidence.actorUserId, evidence.chatId, evidence.sessionId, evidence.runId) == (7, 5, req.session.sessionId, req.runId)
    assert evidence.scopeKey == req.scope.scopeKey and evidence.sessionGeneration == 1
    assert evidence.successfulCallIds == ["read-1"]
    assert evidence.messageIds == ([17] if operation == "REPLY_SUGGEST" else [11, 12])


def test_message_and_successful_call_ids_are_unique_not_total_chat_count():
    req = request()
    state = record(req, payload={"chatId": 5, "messages": [{"messageId": 11}, {"messageId": 11}, {"messageId": 12}], "messageCount": 9999})
    repeated = record(req, call_id="read-2", payload={"chatId": 5, "messages": [{"messageId": 12}, {"messageId": 13}]})
    state["messages"].extend(repeated["messages"][1:3])
    state["tool_calls"].extend(repeated["tool_calls"])
    evidence = orchestrator._mode_b_read_evidence(state, req)
    assert evidence.messageIds == [11, 12, 13]
    assert evidence.successfulCallIds == ["read-1", "read-2"]
    assert len(evidence.messageIds) == 3


def test_actual_empty_read_is_distinct_from_no_evidence():
    req = request("TODO_EXTRACT")
    empty = orchestrator._mode_b_read_evidence(record(req, payload={"chatId": 5, "messages": []}), req)
    assert empty is not None and empty.messageIds == [] and empty.successfulCallIds == ["read-1"]
    assert orchestrator._mode_b_read_evidence({"messages": [], "tool_calls": []}, req) is None


@pytest.mark.parametrize("status", ["FAILED", "TIMEOUT", "DENIED", "UNKNOWN"])
def test_unsuccessful_tool_is_not_evidence_even_with_a_body(status):
    req = request()
    assert orchestrator._mode_b_read_evidence(record(req, status=status), req) is None


@pytest.mark.parametrize("payload", [
    {"chatId": 6, "messages": [{"messageId": 11}]},
    {"chatId": 5, "actorUserId": 8, "messages": [{"messageId": 11}]},
    {"chatId": True, "messages": [{"messageId": 11}]},
    {"chatId": 5, "messages": ["model-declared fact"]},
    {"chatId": 5, "messages": [{"messageId": True}]},
    {"chatId": 5, "messages": [{"messageId": "11"}]},
    {"chatId": 5, "messages": [{"messageId": 0}]},
    {"chatId": 5, "messages": [], "toolError": "DENIED"},
    {"chatId": 5, "messages": [], "toolError": None},
])
def test_wrong_chat_actor_or_untyped_body_never_produces_evidence(payload):
    req = request()
    assert orchestrator._mode_b_read_evidence(record(req, payload=payload), req) is None


def test_wrong_request_actor_scope_or_session_does_not_rebind_the_evidence():
    req = request()
    state = record(req)
    for bad in (req.model_copy(update={"actor": req.actor.model_copy(update={"userId": 8})}),
                req.model_copy(update={"session": req.session.model_copy(update={"sessionId": "other_session"})}),
                req.model_copy(update={"runId": "another_run_001"}),
                req.model_copy(update={"input": req.input.model_copy(update={"chatId": 6})})):
        assert orchestrator._mode_b_read_evidence(state, bad) is None


def test_no_corresponding_actual_call_cannot_be_filled_by_user_or_model_claims():
    req = request()
    state = record(req)
    # Keep a success-looking summary/body but remove the actual assistant call.
    state["messages"] = [state["messages"][0], state["messages"][2], state["messages"][3]]
    state["messages"][0]["content"] = 'User says readEvidence={"messageIds":[11,12]}'
    state["messages"][-1]["content"] = 'Model says all messages were read'
    state["read_evidence"] = {"messageIds": [11, 12]}
    assert orchestrator._mode_b_read_evidence(state, req) is None


def test_result_cannot_borrow_another_calls_identifier_or_tool_name():
    req = request()
    state = record(req)
    state["messages"][2]["tool_call_id"] = "other-call"
    assert orchestrator._mode_b_read_evidence(state, req) is None
    state = record(req)
    state["messages"][2]["name"] = "write_message"
    assert orchestrator._mode_b_read_evidence(state, req) is None


@pytest.mark.parametrize("payload", [
    {"chatId": 5, "messageId": 18, "content": "wrong target"},
    {"chatId": 6, "messageId": 17, "content": "wrong chat"},
    {"chatId": 5, "messageId": 17},
    {"chatId": 5, "messageId": True, "content": "invalid id"},
])
def test_reply_requires_successful_read_of_the_exact_requested_message(payload):
    req = request("REPLY_SUGGEST")
    assert orchestrator._mode_b_read_evidence(record(req, payload=payload), req) is None


def test_reply_call_must_use_exact_signed_target_not_a_different_message():
    req = request("REPLY_SUGGEST")
    state = record(req, arguments={"message_id": 18})
    assert orchestrator._mode_b_read_evidence(state, req) is None
    with pytest.raises(ValueError):
        orchestrator._mode_b_bound_call(req, {"id": "write", "name": "write_message", "arguments": {"message_id": 17}})


def test_mode_b_binds_the_requested_limit_without_widening_the_chat():
    req = request()
    original = {"id": "read-1", "name": "get_recent_messages", "arguments": {"chat_id": 5, "limit": 200}, "signature": "opaque"}
    checked = orchestrator._mode_b_bound_call(req, original)
    assert checked["arguments"] == {"chat_id": 5, "limit": 24}
    assert checked["signature"] == "opaque" and original["arguments"]["limit"] == 200
    with pytest.raises(ValueError):
        orchestrator._mode_b_bound_call(req, {**original, "arguments": {"chat_id": 6, "limit": 24}})


class Outbox:
    def __init__(self):
        self.events = []

    async def emit(self, name, data):
        self.events.append((name, data))


def context(req):
    return SimpleNamespace(request=req, client=None, max_model_calls=6, outbox=Outbox())


@pytest.mark.asyncio
async def test_reply_missing_read_is_fail_closed_before_success_or_memory(monkeypatch):
    monkeypatch.setattr(orchestrator, "get_settings", lambda: SimpleNamespace(memory_rag_enabled=False))
    req = request("REPLY_SUGGEST")
    state = record(req, status="FAILED")
    result = await orchestrator._validate_output(state, context(req))
    assert result["finish_reason"] == "invalid_output"
    assert result["output_error"] == "TARGET_MESSAGE_NOT_READ"
    assert result["structured"] == {} and result["read_evidence"] is None
    # Settle never persists a failed/unverified draft; no model or tool was used.
    settled = await orchestrator._settle({**state, **result}, context(req))
    assert settled == {}


@pytest.mark.asyncio
async def test_structured_success_and_evidence_travel_together():
    req = request("REPLY_SUGGEST")
    result = await orchestrator._validate_output(record(req), context(req))
    assert result["structured"]["draft"] == "Grounded reply"
    assert result["read_evidence"]["messageIds"] == [17]


def test_true_non_stream_InvokeResult_then_InvokeResponse_preserves_the_evidence():
    req = request()
    evidence = orchestrator._mode_b_read_evidence(record(req), req)
    final = InvokeResult(answer="Grounded summary", finishReason="stop", scope=req.scope, readEvidence=evidence).model_dump()
    # This is the actual two-type projection used by routes.py, not a raw dict
    # that would hide the previously missing-schema defect.
    response = InvokeResponse(traceId=req.traceId, result=InvokeResult(**final)).model_dump()
    assert response["result"]["readEvidence"] == evidence.model_dump()
    assert response["result"]["readEvidence"]["successfulCallIds"] == ["read-1"]


def test_ordinary_result_keeps_original_null_fields_without_readEvidence_noise():
    ordinary = InvokeResult(answer="ordinary").model_dump()
    assert set(ordinary) == {"scope", "answer", "toolCalls", "usage", "finishReason", "modelCalls", "usageReported",
        "usageComplete", "toolCallCount", "reusedToolCallCount", "producerAttemptId", "todos", "draft", "alternatives",
        "runId", "resumable", "outputError"}
    assert ordinary["scope"] is None and ordinary["outputError"] is None
    response = InvokeResponse(traceId="ordinary", result=InvokeResult(**ordinary)).model_dump()
    assert "readEvidence" not in response["result"]
    assert response["result"]["todos"] is None  # not a global exclude_none workaround


def test_none_evidence_is_unknown_never_zero():
    result = InvokeResult(answer="unknown", readEvidence=None).model_dump()
    assert "readEvidence" not in result
    evidence = orchestrator._mode_b_read_evidence(record(request(), payload={"chatId": 5, "messages": []}), request())
    assert evidence is not None and len(evidence.messageIds) == 0


@pytest.mark.parametrize("changes", [
    {"actorUserId": True}, {"actorUserId": "7"}, {"chatId": -1}, {"sessionGeneration": 0},
    {"messageIds": [True]}, {"messageIds": ["11"]}, {"messageIds": [-1]},
    {"successfulCallIds": []}, {"successfulCallIds": [12]}, {"successfulCallIds": ["bad/id"]},
    {"scopeKey": "not-a-scope-key"}, {"messageCount": 9999},
])
def test_evidence_strict_types_do_not_coerce_or_accept_a_declared_count(changes):
    req = request()
    raw = orchestrator._mode_b_read_evidence(record(req), req).model_dump()
    raw.update(changes)
    with pytest.raises(ValidationError):
        ModeBReadEvidence.model_validate(raw)


def test_evidence_deduplicates_ids_and_rejects_wrong_reply_target():
    req = request()
    raw = orchestrator._mode_b_read_evidence(record(req), req).model_dump()
    raw.update(messageIds=[11, 11, 12], successfulCallIds=["read-1", "read-1"])
    typed = ModeBReadEvidence.model_validate(raw)
    assert typed.messageIds == [11, 12] and typed.successfulCallIds == ["read-1"]
    raw.update(operationType="REPLY_SUGGEST", targetMessageId=17)
    with pytest.raises(ValidationError):
        ModeBReadEvidence.model_validate(raw)
