"""SOURCE ONLY / NOT RUN: real source adapters with synthetic scoped tool bodies, no model or HTTP."""
import asyncio
import hashlib
import json
import time
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from pydantic import ValidationError

from app import orchestrator
from app.schemas import Actor, Session, InputPayload, InvokeRequest, ContextMemory
from app.scope import ScopeDenied
from scope_support import make_scope, next_run_id


def message_body(message_id=101, chat_id=10, revision=11):
    return {"messageId": message_id, "chatId": chat_id, "revision": revision,
            "createdAt": "2026-12-18T10:00:00", "content": "Actual synthetic source returned by the tool"}


def test_receipt_is_derived_from_actual_payload_and_never_copies_source_text():
    payload = message_body()
    receipt = orchestrator._tool_result_receipt("get_message_by_id", payload)
    assert receipt["messageId"] == 101 and receipt["chatId"] == 10 and receipt["revision"] == 11
    assert receipt["payloadHash"] == hashlib.sha256(json.dumps(payload, sort_keys=True, ensure_ascii=False).encode()).hexdigest()
    assert "content" not in receipt and payload["content"] not in json.dumps(receipt)
    assert orchestrator._tool_result_receipt("get_recent_messages", {"messages": [payload]}) == {
        "payloadHash": hashlib.sha256(json.dumps({"messages": [payload]}, sort_keys=True, ensure_ascii=False).encode()).hexdigest()}


@pytest.mark.parametrize("change", [
    {"content": None}, {"content": " "}, {"revision": None}, {"revision": True}, {"revision": -1},
    {"messageId": "101"}, {"chatId": 0}, {"createdAt": None}, {"error": "failed"}, {"isError": True},
])
def test_empty_unknown_or_failed_tool_body_cannot_become_a_receipt(change):
    assert orchestrator._tool_result_receipt("get_message_by_id", {**message_body(), **change}) is None
    assert orchestrator._tool_result_receipt("get_message_by_id", {}) is None
    assert orchestrator._tool_result_receipt("get_message_by_id", None) is None


@pytest.mark.parametrize("ids", [[True], ["101"], [0], [-1], [101, 101], [1, 2, 3], [9223372036854775808]])
def test_required_message_ids_are_canonical_bounded_and_not_write_claims(ids):
    with pytest.raises(ValidationError):
        InputPayload(text="generate", requiredMessageIds=ids)


def context(monkeypatch, *, ids=None, operation="REPLY_SUGGEST", payload=None):
    run = next_run_id("run_m3_read")
    scope = make_scope(7, session_id="as_source", run_id=run, chats=[10])
    request = InvokeRequest(traceId="trace-source", actor=Actor(userId=7),
        session=Session(sessionId="as_source", operationType=operation),
        input=InputPayload(text="Generate using the selected message", chatId=10, requiredMessageIds=ids or [101]),
        runId=run, scope=scope)
    events = []

    async def emit(name, data):
        events.append((name, data))

    monkeypatch.setattr(orchestrator, "get_settings", lambda: SimpleNamespace(
        memory_rag_enabled=False, tool_timeout_sec=5, knowledge_rag_enabled=False))
    ctx = SimpleNamespace(request=request, memory=SimpleNamespace(recent=AsyncMock(return_value=[]), append=AsyncMock()),
        run_id=run, attempt_id="synthetic-attempt", outbox=SimpleNamespace(emit=emit), provider=None,
        store=None, budget_policy={"deadline": time.time() + 60}, tool_schemas=None,
        tools=SimpleNamespace(schemas=AsyncMock(return_value=[{"function": {"name": "get_message_by_id"}}]),
            execute=AsyncMock(return_value=(payload if payload is not None else message_body(), 2))),
        client=SimpleNamespace(complete=AsyncMock()))
    return ctx, events


async def test_real_prepare_context_reads_before_model_and_records_minimal_evidence(monkeypatch):
    ctx, events = context(monkeypatch)
    result = await orchestrator._prepare_context({}, ctx)
    ctx.tools.execute.assert_awaited_once_with("get_message_by_id", {"message_id": 101}, call_id="message-reference-101")
    ctx.client.complete.assert_not_awaited()
    assert result["tool_calls"][0]["status"] == "SUCCESS"
    assert any(message_body()["content"] in item["content"] for item in result["messages"])
    assert any(item["messageId"] == 101 and item["revision"] == 11 for item in result["sources"])
    call = next(data for name, data in events if name == "tool_call")
    receipt = next(data for name, data in events if name == "tool_result")
    assert call["args"] == {"message_id": 101} and call["nodeId"] == "tool-message-reference-101"
    assert receipt["status"] == "SUCCESS" and receipt["result"]["messageId"] == 101
    assert "content" not in receipt["result"]


async def test_wrong_chat_empty_source_and_nonreply_operation_stop_before_model(monkeypatch):
    for body in (message_body(chat_id=11), {**message_body(), "content": ""}):
        ctx, _ = context(monkeypatch, payload=body)
        with pytest.raises(orchestrator._RunFailed):
            await orchestrator._prepare_context({}, ctx)
        ctx.client.complete.assert_not_awaited()
        ctx.memory.append.assert_not_awaited()
    ctx, _ = context(monkeypatch, operation="ASSISTANT_CHAT")
    with pytest.raises(ScopeDenied):
        await orchestrator._prepare_context({}, ctx)
    ctx.tools.execute.assert_not_awaited()
    ctx.client.complete.assert_not_awaited()


def anchored_body(scope, count=2):
    """Synthetic actual-tool body, not an executed database query or generated model answer."""
    refs = [{"messageId": 101 + i, "sequenceNumber": 8 + i, "revision": 15 + i,
             "createdAt": f"2026-12-18T10:{i % 60:02d}:00"} for i in range(count)]
    return {"schemaVersion": 1, "chatId": scope.chatIds[0], "scopeKey": scope.scopeKey,
            "anchor": refs[0], "through": refs[-1], "references": refs,
            "messages": [{**ref, "chatId": scope.chatIds[0], "senderId": None, "senderName": None,
                          "content": f"Actual synthetic bounded row {ref['messageId']}"} for ref in refs],
            "messageCount": count, "complete": True}


def summary_context(monkeypatch, count=2):
    ctx, events = context(monkeypatch, operation="CHAT_SUMMARY")
    body = anchored_body(ctx.request.scope, count)
    ctx.request.input.requiredMessageIds = list(dict.fromkeys([body["anchor"]["messageId"], body["through"]["messageId"]]))
    ctx.request.input.targetMessageId = body["anchor"]["messageId"]
    ctx.request.input.text = "Java-selected inclusive range; generate a private summary only"
    ctx.request.input.contextMemory = ContextMemory(scopeKey="f" * 64, sessionGeneration=99, source="mysql",
        summary="OLD_COMPACTION_IGNORED", messages=[{"role": "user", "content": "OLD_HISTORY_IGNORED"}],
        recalled=["OLD_RECALL_IGNORED"])
    ctx.memory.recent.return_value = [{"role": "user", "content": "OLD_REDIS_IGNORED"}]
    ctx.tools.schemas.return_value = [{"type": "function", "function": {"name": "get_messages_from_anchor"}}]
    ctx.tools.execute.return_value = (body, 2)
    validate = AsyncMock(return_value=ctx.request.scope)
    monkeypatch.setattr(orchestrator, "ScopeClient", lambda: SimpleNamespace(validate=validate))
    return ctx, events, body, validate


@pytest.mark.parametrize("count", [1, 2])
async def test_anchored_summary_uses_the_actual_inclusive_range_and_only_creates_run_artifacts(monkeypatch, count):
    ctx, events, body, validate = summary_context(monkeypatch, count)
    state = await orchestrator._prepare_context({}, ctx)
    ctx.tools.execute.assert_awaited_once_with("get_messages_from_anchor",
        {"chat_id": 10, "anchor_message_id": body["anchor"]["messageId"], "through_message_id": body["through"]["messageId"]},
        call_id="summary-range-read")
    ctx.client.complete.assert_not_awaited(); ctx.memory.recent.assert_not_awaited(); ctx.memory.append.assert_not_awaited()
    validate.assert_awaited_once_with(ctx.request.scope)
    serialized = json.dumps(state["messages"], ensure_ascii=False)
    for marker in ("OLD_COMPACTION_IGNORED", "OLD_HISTORY_IGNORED", "OLD_RECALL_IGNORED", "OLD_REDIS_IGNORED"):
        assert marker not in serialized
    for row in body["messages"]:
        assert row["content"] in serialized
    receipt = next(data for name, data in events if name == "tool_result")
    call = next(data for name, data in events if name == "tool_call")
    assert call["nodeId"] == receipt["nodeId"] == "tool-summary-range-read"
    assert receipt["status"] == "SUCCESS" and receipt["result"]["references"] == body["references"]
    assert receipt["result"]["payloadHash"] == hashlib.sha256(json.dumps(body, sort_keys=True, ensure_ascii=False).encode()).hexdigest()
    assert "messages" not in receipt["result"] and "content" not in json.dumps(receipt["result"])
    answer = "Synthetic complete summary [M101], not a real model invocation"
    settled = await orchestrator._settle({**state, "answer": answer, "finish_reason": "stop", "model_calls": 1}, ctx)
    artifact = next(item for item in settled["artifacts"] if item["id"] == f"summary-{ctx.request.runId}")
    assert artifact["content"] == answer and artifact["runId"] == ctx.request.runId
    assert artifact["sha256"] == hashlib.sha256(answer.encode()).hexdigest()
    assert artifact["callIds"] == ["summary-range-read"]
    assert artifact["sourceIds"] == [f"M{ref['messageId']}" for ref in body["references"]]
    assert not any(key in artifact for key in ("author", "writeAuthorization", "readWatermark", "unread"))
    assert not any(name == "delta" for name, _ in events)
    ctx.client.complete.assert_not_awaited(); ctx.memory.recent.assert_not_awaited(); ctx.memory.append.assert_not_awaited()
    assert validate.await_count == 2


@pytest.mark.parametrize("change", ["complete", "count", "sequence", "revision", "time", "chat", "body", "duplicate", "order", "limit"])
def test_anchored_range_receipt_rejects_incomplete_legacy_mismatched_or_unbounded_rows(change):
    scope = make_scope(7, chats=[10])
    body = anchored_body(scope)
    if change == "complete": body["complete"] = False
    elif change == "count": body["messageCount"] = 99
    elif change == "sequence": body["references"][0]["sequenceNumber"] = None
    elif change == "revision": body["references"][0]["revision"] = None
    elif change == "time": body["references"][0]["createdAt"] = None
    elif change == "chat": body["messages"][0]["chatId"] = 11
    elif change == "body": body["messages"][0]["content"] = None
    elif change == "duplicate": body["references"][1]["messageId"] = 101
    elif change == "order":
        body["references"].reverse(); body["messages"].reverse()
        body["anchor"], body["through"] = body["references"][0], body["references"][-1]
    elif change == "limit": body = anchored_body(scope, 201)
    assert orchestrator._tool_result_receipt("get_messages_from_anchor", body) is None


def test_anchored_receipt_uses_sequence_then_id_not_timestamp_or_global_id_order():
    body = anchored_body(make_scope(7, chats=[10]))
    body["references"][1]["messageId"] = 99; body["messages"][1]["messageId"] = 99
    assert orchestrator._tool_result_receipt("get_messages_from_anchor", body) is not None
    body["references"][1]["sequenceNumber"] = 8; body["messages"][1]["sequenceNumber"] = 8
    assert orchestrator._tool_result_receipt("get_messages_from_anchor", body) is None


@pytest.mark.parametrize("finish", ["error", "timeout", "cancelled", "limited"])
async def test_partial_or_failed_summary_never_becomes_an_artifact_or_memory(monkeypatch, finish):
    ctx, events, _, _ = summary_context(monkeypatch)
    state = await orchestrator._prepare_context({}, ctx)
    assert await orchestrator._settle({**state, "answer": "partial", "finish_reason": finish}, ctx) == {}
    assert not any(name == "artifact" for name, _ in events)
    ctx.client.complete.assert_not_awaited(); ctx.memory.append.assert_not_awaited()


async def test_summary_scope_revocation_after_the_actual_tool_body_stops_before_model_or_artifact(monkeypatch):
    ctx, events, _, validate = summary_context(monkeypatch)
    validate.side_effect = ScopeDenied()
    with pytest.raises(ScopeDenied):
        await orchestrator._prepare_context({}, ctx)
    ctx.tools.execute.assert_awaited_once()
    assert not any(name == "artifact" for name, _ in events)
    ctx.client.complete.assert_not_awaited(); ctx.memory.recent.assert_not_awaited(); ctx.memory.append.assert_not_awaited()


@pytest.mark.parametrize("kind", ["scope", "transport", "timeout", "cancel"])
async def test_anchored_reads_keep_the_original_tool_error_timeout_and_cancellation_semantics(monkeypatch, kind):
    ctx, events, _, _ = summary_context(monkeypatch)
    failures = {"scope": ScopeDenied(), "transport": orchestrator.ToolTransportError("synthetic transport failure"),
                "timeout": TimeoutError(), "cancel": asyncio.CancelledError()}
    ctx.tools.execute.side_effect = failures[kind]
    expected = {"scope": orchestrator._RunFailed, "transport": orchestrator.ToolTransportError,
                "timeout": orchestrator._RunFailed, "cancel": asyncio.CancelledError}[kind]
    with pytest.raises(expected) as failed:
        await orchestrator._prepare_context({}, ctx)
    if kind == "timeout": assert failed.value.finish_reason == "timeout"
    if kind == "scope": assert failed.value.finish_reason == "error"
    assert not any(name == "artifact" for name, _ in events)
    ctx.client.complete.assert_not_awaited(); ctx.memory.recent.assert_not_awaited(); ctx.memory.append.assert_not_awaited()


async def test_anchored_summary_cannot_reuse_a_cached_range_as_current_reference_evidence(monkeypatch):
    ctx, events, _, _ = summary_context(monkeypatch)
    ctx.store = SimpleNamespace(claim_call=AsyncMock(return_value={"status": "committed"}))
    with pytest.raises(orchestrator.ToolTransportError, match="fresh run"):
        await orchestrator._prepare_context({}, ctx)
    ctx.tools.execute.assert_not_awaited(); ctx.client.complete.assert_not_awaited(); ctx.memory.append.assert_not_awaited()
    assert not any(name == "artifact" for name, _ in events)


@pytest.mark.parametrize("change", ["scope", "chat", "target", "collaboration"])
async def test_summary_rejects_wrong_context_before_any_tool_model_or_memory(monkeypatch, change):
    ctx, _, _, _ = summary_context(monkeypatch)
    if change == "scope": ctx.request.scope = None
    elif change == "chat": ctx.request.input.chatId = 11
    elif change == "target": ctx.request.input.targetMessageId = 999
    elif change == "collaboration": ctx.request.options.collaborationEnabled = True
    with pytest.raises(ScopeDenied):
        await orchestrator._prepare_context({}, ctx)
    ctx.tools.execute.assert_not_awaited(); ctx.client.complete.assert_not_awaited()
    ctx.memory.recent.assert_not_awaited(); ctx.memory.append.assert_not_awaited()
