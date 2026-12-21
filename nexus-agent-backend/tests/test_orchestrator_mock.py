"""Smoke test for the orchestrator under the mock pathway.

We patch `ToolExecutor` so we don't need the real Java backend. Redis is also
absent — the memory module gracefully degrades to a no-op when it can't reach
Redis at construction time.
"""
from __future__ import annotations

import asyncio
import os
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from scope_support import install_scope_authority, make_scope, next_run_id  # noqa: E402

# Force mock pathway (no OpenAI key) regardless of host environment.
os.environ.pop("OPENAI_API_KEY", None)
os.environ["USE_REAL_MODEL"] = "false"
os.environ["REDIS_URL"] = "redis://127.0.0.1:1"  # unreachable -> graceful degrade


from app import orchestrator  # noqa: E402
from app.schemas import Actor, InputPayload, InvokeRequest, Options, Session  # noqa: E402


class _FakeToolExecutor:
    def __init__(self, *_args, scope=None, **_kwargs):
        self._scope = scope

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc_info):
        return False

    async def schemas(self):
        chat_ids = list(self._scope.chatIds) if self._scope and self._scope.chatIds else []
        if not chat_ids:
            return []
        return [
            {
                "type": "function",
                "function": {
                    "name": "get_recent_messages",
                    "description": "Fetch recent messages",
                    "parameters": {
                        "type": "object",
                        "properties": {"chat_id": {"type": "integer", "enum": chat_ids}},
                        "required": ["chat_id"],
                    },
                },
            },
            {
                "type": "function",
                "function": {
                    "name": "get_message_by_id",
                    "description": "Read an existing fixture message in the granted chat",
                    "parameters": {"type": "object", "properties": {
                        "message_id": {"type": "integer", "enum": [99]}},
                        "required": ["message_id"]},
                },
            },
        ]

    async def execute(self, tool_name: str, args: dict, *, call_id=None):
        if tool_name == "get_message_by_id":
            if not self._scope or not self._scope.chatIds or args.get("message_id") != 99:
                raise ValueError("Unknown or ungranted fixture message")
            return {"actorUserId": self._scope.actorUserId, "chatId": self._scope.chatIds[0],
                    "messageId": 99, "content": "Synthetic authorized fixture message"}, 12
        return {
            "chatId": args.get("chat_id"),
            "messages": [
                {"messageId": 1, "senderId": 10, "senderName": "张三", "content": "明天前确认报价", "createdAt": "2026-05-01T10:00:00+08:00"},
                {"messageId": 2, "senderId": 11, "senderName": "李四", "content": "周五前交付初稿", "createdAt": "2026-05-01T10:05:00+08:00"},
            ],
        }, 12


@pytest.fixture(autouse=True)
def _patch_tools(monkeypatch):
    monkeypatch.setattr(orchestrator, "ToolExecutor", _FakeToolExecutor)
    install_scope_authority(monkeypatch, [orchestrator])


@pytest.mark.asyncio
async def test_chat_summary_fails_closed_without_real_model():
    req = InvokeRequest(
        traceId="tr_test_1",
        actor=Actor(userId=1001, username="alice"),
        session=Session(sessionId="as_test_1", operationType="CHAT_SUMMARY"),
        input=InputPayload(text="总结一下", chatId=20001, outputStyle="BULLET"),
        options=Options(),
        runId=(run_id := next_run_id("run_mock")),
        scope=make_scope(1001, session_id="as_test_1", run_id=run_id, chats=[20001]),
    )
    events = [e async for e in orchestrator.run_agent(req)]
    names = [e.name for e in events]
    assert names[0] == "meta"
    assert "error" in names
    assert "delta" not in names
    assert names[-2] == "done"
    assert names[-1] == "__final__"

    err = next(e for e in events if e.name == "error")
    assert err.data["code"] == "AGENT_PARAM_40001"
    assert err.data["reason"] == "CONFIG"
    final = events[-1].data["result"]
    assert final["finishReason"] == "error"
    assert final["answer"] == ""


@pytest.mark.asyncio
async def test_todo_extract_fails_closed_without_real_model():
    req = InvokeRequest(
        traceId="tr_test_todo_1",
        actor=Actor(userId=1001, username="alice"),
        session=Session(sessionId="as_test_todo_1", operationType="TODO_EXTRACT"),
        input=InputPayload(text="提取待办", chatId=20001),
        options=Options(),
        runId=(run_id := next_run_id("run_mock")),
        scope=make_scope(1001, session_id="as_test_todo_1", run_id=run_id, chats=[20001]),
    )
    events = [e async for e in orchestrator.run_agent(req)]
    err = next(e for e in events if e.name == "error")
    assert err.data["code"] == "AGENT_PARAM_40001"
    assert err.data["reason"] == "CONFIG"
    final = events[-1].data["result"]
    assert final["finishReason"] == "error"
    assert final["todos"] is None


@pytest.mark.asyncio
async def test_invoke_route_fail_closed_for_summary_and_todo_and_keeps_empty_todos(monkeypatch):
    import json
    from app import routes
    from app.llm import LLMChunk, LLMToolCall, ProviderConfig

    # 1. No configured model -> HTTP 400 AGENT_PARAM_40001 (never fake 200)
    sum_req = InvokeRequest(
        traceId="tr_route_1",
        actor=Actor(userId=1001, username="alice"),
        session=Session(sessionId="as_route_1", operationType="CHAT_SUMMARY"),
        input=InputPayload(text="总结", chatId=20001, outputStyle="BULLET"),
        options=Options(),
        runId=(rid := next_run_id("run_route")),
        scope=make_scope(1001, session_id="as_route_1", run_id=rid, chats=[20001]),
    )
    res_unconfigured = await routes.invoke(sum_req, ctx={"actorUserId": 1001, "traceId": "tr_route_1", "provider": None})
    assert res_unconfigured.status_code == 400
    body = json.loads(res_unconfigured.body)
    assert body["code"] == "AGENT_PARAM_40001"
    assert body["reason"] == "CONFIG"

    # 2. Real model returns invalid JSON for TODO_EXTRACT -> HTTP 502 invalid_output (never 200 with [])
    monkeypatch.setattr(
        orchestrator,
        "_resolve_provider_config",
        lambda provider: ProviderConfig(name="openai", base_url=None, model="m", api_key="sk-test"),
    )

    def _install_fake(chunks):
        class _Client:
            async def complete(self, messages, tools=None, **kw):
                if kw.get("tool_choice") == "required":
                    name = tools[0]["function"]["name"]
                    arguments = ({"message_id": 99} if name == "get_message_by_id"
                                 else {"chat_id": 20001, "limit": 50})
                    yield LLMChunk(kind="tool_call", tool_call=LLMToolCall(
                        id="read_route_fixture", name=name, arguments=arguments))
                    yield LLMChunk(kind="finish", finish_reason="tool_calls")
                    return
                for item in chunks:
                    if isinstance(item, Exception):
                        raise item
                    yield item

        monkeypatch.setattr(orchestrator, "build_client", lambda cfg: _Client())

    _install_fake([LLMChunk(kind="text", text="not json"), LLMChunk(kind="finish", finish_reason="stop")])
    todo_invalid = InvokeRequest(
        traceId="tr_route_2",
        actor=Actor(userId=1001, username="alice"),
        session=Session(sessionId="as_route_2", operationType="TODO_EXTRACT"),
        input=InputPayload(text="提取待办", chatId=20001),
        options=Options(maxIterations=2),
        runId=(rid2 := next_run_id("run_route")),
        scope=make_scope(1001, session_id="as_route_2", run_id=rid2, chats=[20001]),
    )
    res_invalid = await routes.invoke(todo_invalid, ctx={"actorUserId": 1001, "traceId": "tr_route_2", "provider": None})
    assert res_invalid.status_code == 502
    invalid_body = json.loads(res_invalid.body)
    assert invalid_body["code"] == "AGENT_MODEL_50202"
    assert invalid_body["finishReason"] == "invalid_output"
    assert invalid_body.get("outputError")

    # 3. Real model raises -> HTTP 502 AGENT_MODEL_50202 (never 200 with display error text)
    _install_fake([RuntimeError("upstream failure")])
    sum_err = InvokeRequest(
        traceId="tr_route_3",
        actor=Actor(userId=1001, username="alice"),
        session=Session(sessionId="as_route_3", operationType="CHAT_SUMMARY"),
        input=InputPayload(text="总结", chatId=20001, outputStyle="BULLET"),
        options=Options(),
        runId=(rid3 := next_run_id("run_route")),
        scope=make_scope(1001, session_id="as_route_3", run_id=rid3, chats=[20001]),
    )
    res_err = await routes.invoke(sum_err, ctx={"actorUserId": 1001, "traceId": "tr_route_3", "provider": None})
    assert res_err.status_code == 502
    assert json.loads(res_err.body)["code"] == "AGENT_MODEL_50202"

    # 4. Real model returns legitimate empty todos -> HTTP 200 with todos=[]
    _install_fake([LLMChunk(kind="text", text='```json\n{"todos": []}\n```'), LLMChunk(kind="finish", finish_reason="stop")])
    todo_empty = InvokeRequest(
        traceId="tr_route_4",
        actor=Actor(userId=1001, username="alice"),
        session=Session(sessionId="as_route_4", operationType="TODO_EXTRACT"),
        input=InputPayload(text="提取待办", chatId=20001),
        options=Options(),
        runId=(rid4 := next_run_id("run_route")),
        scope=make_scope(1001, session_id="as_route_4", run_id=rid4, chats=[20001]),
    )
    res_empty = await routes.invoke(todo_empty, ctx={"actorUserId": 1001, "traceId": "tr_route_4", "provider": None})
    assert res_empty.result.finishReason == "stop"
    assert res_empty.result.todos == []


@pytest.mark.asyncio
async def test_reply_suggest_fails_closed_without_real_model():
    req = InvokeRequest(
        traceId="tr_test_2",
        actor=Actor(userId=1001, username="alice"),
        session=Session(sessionId="as_test_2", operationType="REPLY_SUGGEST"),
        input=InputPayload(text="生成回复", chatId=20001, targetMessageId=99, tone="PROFESSIONAL", length="SHORT"),
        options=Options(),
        runId=(run_id := next_run_id("run_mock")),
        scope=make_scope(1001, session_id="as_test_2", run_id=run_id, chats=[20001]),
    )
    events = [e async for e in orchestrator.run_agent(req)]
    names = [e.name for e in events]
    assert "error" in names
    assert "delta" not in names
    err = next(e for e in events if e.name == "error")
    assert err.data["code"] == "AGENT_PARAM_40001"
    assert err.data["reason"] == "CONFIG"
    final = events[-1].data["result"]
    assert final["finishReason"] == "error"
    assert final["draft"] is None
    assert final["alternatives"] is None


@pytest.mark.asyncio
async def test_invoke_route_fail_closed_for_reply_suggest_and_validates_draft(monkeypatch):
    import json
    from app import routes
    from app.llm import LLMChunk, LLMToolCall, ProviderConfig

    # 1. No configured model -> HTTP 400 AGENT_PARAM_40001 (never mock draft)
    unconfigured_req = InvokeRequest(
        traceId="tr_reply_1",
        actor=Actor(userId=1001, username="alice"),
        session=Session(sessionId="as_reply_1", operationType="REPLY_SUGGEST"),
        input=InputPayload(text="生成回复", chatId=20001, targetMessageId=99),
        options=Options(),
        runId=(rid1 := next_run_id("run_route")),
        scope=make_scope(1001, session_id="as_reply_1", run_id=rid1, chats=[20001]),
    )
    res_unconfigured = await routes.invoke(unconfigured_req, ctx={"actorUserId": 1001, "traceId": "tr_reply_1", "provider": None})
    assert res_unconfigured.status_code == 400
    body = json.loads(res_unconfigured.body)
    assert body["code"] == "AGENT_PARAM_40001"
    assert body["reason"] == "CONFIG"

    monkeypatch.setattr(
        orchestrator,
        "_resolve_provider_config",
        lambda provider: ProviderConfig(name="openai", base_url=None, model="m", api_key="sk-test"),
    )

    def _install_fake(chunks):
        class _Client:
            async def complete(self, messages, tools=None, **kw):
                if kw.get("tool_choice") == "required":
                    name = tools[0]["function"]["name"]
                    arguments = ({"message_id": 99} if name == "get_message_by_id"
                                 else {"chat_id": 20001, "limit": 50})
                    yield LLMChunk(kind="tool_call", tool_call=LLMToolCall(
                        id="read_route_fixture", name=name, arguments=arguments))
                    yield LLMChunk(kind="finish", finish_reason="tool_calls")
                    return
                for item in chunks:
                    if isinstance(item, Exception):
                        raise item
                    yield item

        monkeypatch.setattr(orchestrator, "build_client", lambda cfg: _Client())

    # 2. Whitespace-only draft -> HTTP 502 invalid_output
    _install_fake([LLMChunk(kind="text", text='{"draft":"   ","alternatives":["收到"]}'), LLMChunk(kind="finish", finish_reason="stop")])
    blank_req = InvokeRequest(
        traceId="tr_reply_2",
        actor=Actor(userId=1001, username="alice"),
        session=Session(sessionId="as_reply_2", operationType="REPLY_SUGGEST"),
        input=InputPayload(text="生成回复", chatId=20001, targetMessageId=99),
        options=Options(maxIterations=2),
        runId=(rid2 := next_run_id("run_route")),
        scope=make_scope(1001, session_id="as_reply_2", run_id=rid2, chats=[20001]),
    )
    res_blank = await routes.invoke(blank_req, ctx={"actorUserId": 1001, "traceId": "tr_reply_2", "provider": None})
    assert res_blank.status_code == 502
    blank_body = json.loads(res_blank.body)
    assert blank_body["code"] == "AGENT_MODEL_50202"
    assert blank_body["finishReason"] == "invalid_output"

    # 3. Non-string alternatives -> HTTP 502 invalid_output
    _install_fake([LLMChunk(kind="text", text='{"draft":"收到","alternatives":[123]}'), LLMChunk(kind="finish", finish_reason="stop")])
    bad_alt_req = InvokeRequest(
        traceId="tr_reply_3",
        actor=Actor(userId=1001, username="alice"),
        session=Session(sessionId="as_reply_3", operationType="REPLY_SUGGEST"),
        input=InputPayload(text="生成回复", chatId=20001, targetMessageId=99),
        options=Options(maxIterations=2),
        runId=(rid3 := next_run_id("run_route")),
        scope=make_scope(1001, session_id="as_reply_3", run_id=rid3, chats=[20001]),
    )
    res_bad_alt = await routes.invoke(bad_alt_req, ctx={"actorUserId": 1001, "traceId": "tr_reply_3", "provider": None})
    assert res_bad_alt.status_code == 502
    assert json.loads(res_bad_alt.body)["finishReason"] == "invalid_output"

    # 4. Valid structured output -> HTTP 200 with trimmed draft and alternatives
    _install_fake([LLMChunk(kind="text", text='{"draft":" 今天下午发你。 ","alternatives":["稍后同步。"]}'), LLMChunk(kind="finish", finish_reason="stop")])
    ok_req = InvokeRequest(
        traceId="tr_reply_4",
        actor=Actor(userId=1001, username="alice"),
        session=Session(sessionId="as_reply_4", operationType="REPLY_SUGGEST"),
        input=InputPayload(text="生成回复", chatId=20001, targetMessageId=99),
        options=Options(maxIterations=2),
        runId=(rid4 := next_run_id("run_route")),
        scope=make_scope(1001, session_id="as_reply_4", run_id=rid4, chats=[20001]),
    )
    res_ok = await routes.invoke(ok_req, ctx={"actorUserId": 1001, "traceId": "tr_reply_4", "provider": None})
    assert res_ok.result.finishReason == "stop"
    assert res_ok.result.draft == "今天下午发你。"
    assert res_ok.result.alternatives == ["稍后同步。"]


@pytest.mark.asyncio
async def test_assistant_chat_no_chat_id_skips_tool_call():
    req = InvokeRequest(
        traceId="tr_test_3",
        actor=Actor(userId=1001, username="alice"),
        session=Session(sessionId="as_test_3", operationType="ASSISTANT_CHAT"),
        input=InputPayload(text="你好"),
        options=Options(),
        runId=(run_id := next_run_id("run_mock")),
        scope=make_scope(1001, session_id="as_test_3", run_id=run_id),
    )
    events = [e async for e in orchestrator.run_agent(req)]
    assert all(e.name != "tool_call" for e in events), "no tool calls expected without chatId"
    final = events[-1].data["result"]
    assert "你说的是" in final["answer"]
