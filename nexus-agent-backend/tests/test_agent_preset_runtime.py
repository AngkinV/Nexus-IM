"""NEW-03 actual internal routes + LangGraph + model.complete contract.

Only HMAC/ASGI and ScopeClient MockTransport are used. No socket, Redis, real model,
private config, Java service, or user checkpoint is opened by these tests.
"""
from __future__ import annotations

import copy
import hashlib
import hmac
import json
import time
import uuid
from dataclasses import dataclass, field

import httpx
import pytest
from fastapi import FastAPI

from app import checkpoint, config, orchestrator, routes, scope, security
from app.config import Settings
from app.llm import LLMChunk, LLMUsage
from app.scope import ScopeClient
from test_agent_preset_contract import SNAPSHOT_JSON, payload


class RecordingMemory:
    def __init__(self):
        self.turns = []

    async def recent(self, user_id, session_id, *, scope=None):
        assert user_id == 7 and session_id == "as_new03"
        return []

    async def append(self, user_id, session_id, role, content, *, run_id=None, scope=None):
        assert user_id == 7 and session_id == "as_new03"
        self.turns.append((role, content))
        return True


class NoTools:
    calls = 0

    def __init__(self, *_args, **_kwargs):
        pass

    async def __aenter__(self):
        return self

    async def __aexit__(self, *_args):
        return False

    async def schemas(self):
        return []

    async def execute(self, *_args, **_kwargs):
        NoTools.calls += 1
        raise AssertionError("A persona snapshot cannot authorize a tool read")


class RecordingModel:
    def __init__(self):
        self.calls = []
        self.fail = False

    async def complete(self, messages, **kwargs):
        self.calls.append(copy.deepcopy(messages))
        if self.fail:
            raise RuntimeError("synthetic model failure")
        yield LLMChunk(kind="text", text="fixture answer")
        yield LLMChunk(kind="usage", usage=LLMUsage(input_tokens=10, output_tokens=2, total_tokens=12))
        yield LLMChunk(kind="finish", finish_reason="stop")


@dataclass
class RuntimeFixture:
    settings: Settings
    model: RecordingModel
    memory: RecordingMemory
    app: FastAPI
    authorization_calls: list = field(default_factory=list)

    def headers(self, body: bytes, *, provider=True, actor="7", trace="trace_new03"):
        timestamp = str(int(time.time() * 1000))
        nonce = uuid.uuid4().hex
        canonical = timestamp + "." + nonce + "." + hashlib.sha256(body).hexdigest()
        headers = {"Content-Type": "application/json", "X-Internal-Service": "nexus-chat-backend",
                   "X-Internal-Timestamp": timestamp, "X-Internal-Nonce": nonce,
                   "X-Trace-Id": trace, "X-Actor-User-Id": actor}
        if provider:
            headers.update({"X-Model-Provider": "ollama", "X-Model-Base-URL": "http://model.invalid",
                            "X-Model-Name": "fixture-model"})
            canonical += "." + hashlib.sha256(b"ollama|http://model.invalid|fixture-model|").hexdigest()
        headers["X-Internal-Signature"] = hmac.new(
            self.settings.internal_signing_secret.encode(), canonical.encode(), hashlib.sha256).hexdigest()
        return headers

    async def post(self, path, value, *, provider=True, actor="7", trace="trace_new03", headers=None):
        body = json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        actual_headers = headers if headers is not None else self.headers(body, provider=provider, actor=actor, trace=trace)
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=self.app), base_url="http://asgi.invalid") as client:
            return await client.post(path, content=body, headers=actual_headers)


@pytest.fixture
def runtime_fixture(tmp_path, monkeypatch):
    settings = Settings(
        _env_file=None, engine="langgraph", openai_api_key=None,
        internal_signing_secret=hashlib.sha256(b"new03-synthetic-hmac-fixture").hexdigest(),
        java_internal_token="new03-" + "synthetic-callback",
        expected_caller="nexus-chat-backend", java_internal_base_url="http://java.invalid/api/internal/agent",
        checkpoint_path=str(tmp_path / "new03.sqlite"), chroma_persist_dir=str(tmp_path / "unused-chroma"),
        memory_rag_enabled=False, knowledge_rag_enabled=False, trace_capture_content=False,
        model_endpoint_allow_private_network=False, max_iterations=6,
    )
    for module in (config, orchestrator, routes, scope, security, checkpoint):
        monkeypatch.setattr(module, "get_settings", lambda: settings)
    monkeypatch.setattr(security, "_seen_nonces", {})
    model = RecordingModel()
    memory = RecordingMemory()
    app = FastAPI()
    app.include_router(routes.router)
    rig = RuntimeFixture(settings, model, memory, app)
    monkeypatch.setattr(orchestrator, "build_client", lambda cfg: model)
    monkeypatch.setattr(orchestrator, "get_memory", lambda: memory)
    monkeypatch.setattr(orchestrator, "ToolExecutor", NoTools)
    monkeypatch.setattr(NoTools, "calls", 0)
    original_validate = ScopeClient.validate
    trusted = payload()["scope"]

    async def authority(request):
        value = json.loads(request.content)
        rig.authorization_calls.append(value)
        # This is the isolated Java-owned authority fixture, not an allow-all validator.
        # ScopeClient's real body/response/identity/version checks still execute.
        expected = {"actorUserId": 7, "sessionId": "as_new03", "runId": "run_new03_001", "scope": trusted}
        if (value != expected or request.headers.get("X-Actor-User-Id") != "7"
                or request.headers.get("Authorization") != "Bearer " + settings.java_internal_token):
            return httpx.Response(403, json={"message": "fixture authority denied"})
        return httpx.Response(200, json={"valid": True, "scope": trusted})

    async def validate(self, candidate, tool=None):
        async with httpx.AsyncClient(transport=httpx.MockTransport(authority)) as client:
            return await original_validate(ScopeClient(client=client), candidate, tool)

    monkeypatch.setattr(ScopeClient, "validate", validate)
    return rig


def stream_events(response):
    events = []
    for frame in response.text.split("\n\n"):
        lines = frame.splitlines()
        name = next((line[7:] for line in lines if line.startswith("event: ")), None)
        data = "\n".join(line[6:] for line in lines if line.startswith("data: "))
        if name and data:
            events.append((name, json.loads(data)))
    return events


def assert_model_prompt(rig, index=0):
    messages = rig.model.calls[index]
    blocks = [m for m in messages if "【会话角色预设｜创建时冻结】" in m.get("content", "")]
    assert len(blocks) == 1
    assert blocks[0]["role"] == "system"
    assert json.loads(blocks[0]["content"].splitlines()[-1]) == json.loads(SNAPSHOT_JSON)
    assert "actorUserId=7" in messages[-1]["content"]
    assert NoTools.calls == 0
    assert rig.authorization_calls
    assert all(call["scope"] == payload()["scope"] for call in rig.authorization_calls)


@pytest.mark.parametrize("path", ["/v1/agent/invoke", "/v1/agent/invoke/stream"])
async def test_signed_gateway_payload_reaches_actual_model_complete_with_frozen_prompt(runtime_fixture, path):
    rig = runtime_fixture
    response = await rig.post(path, payload(json.loads(SNAPSHOT_JSON)))
    assert response.status_code == 200
    assert len(rig.model.calls) == 1
    assert_model_prompt(rig)
    if path.endswith("/stream"):
        events = stream_events(response)
        assert "".join(data["text"] for name, data in events if name == "delta") == "fixture answer"
        assert next(data for name, data in events if name == "done")["finishReason"] == "stop"
        assert not any(name == "error" for name, _ in events)
    else:
        result = response.json()["result"]
        assert result["answer"] == "fixture answer"
        assert result["finishReason"] == "stop"
        assert result["scope"] == payload()["scope"]
    assert rig.memory.turns == [("user", "请审阅这段文字"), ("assistant", "fixture answer")]


async def test_client_without_internal_auth_and_tampered_signed_snapshot_are_refused_before_model(runtime_fixture):
    rig = runtime_fixture
    value = payload(json.loads(SNAPSHOT_JSON))
    response = await rig.post("/v1/agent/invoke", value, headers={"Content-Type": "application/json"})
    assert response.status_code == 422  # Required internal HMAC headers are missing.
    original = json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode()
    headers = rig.headers(original)
    value["session"]["presetSnapshot"]["name"] = "tampered"
    response = await rig.post("/v1/agent/invoke", value, headers=headers)
    assert response.status_code == 403
    assert rig.model.calls == []
    assert rig.memory.turns == []
    assert rig.authorization_calls == []


async def test_signed_actor_trace_session_and_live_grant_must_match_existing_owner_contract(runtime_fixture):
    rig = runtime_fixture
    value = payload(json.loads(SNAPSHOT_JSON))
    value["actor"]["userId"] = 8
    response = await rig.post("/v1/agent/invoke", value, actor="7")
    assert response.status_code == 403
    value = payload(json.loads(SNAPSHOT_JSON))
    response = await rig.post("/v1/agent/invoke", value, trace="wrong_trace")
    assert response.status_code == 400
    value["session"]["sessionId"] = "as_other"
    response = await rig.post("/v1/agent/invoke", value)
    assert response.status_code == 403
    value = payload(json.loads(SNAPSHOT_JSON))
    value["scope"]["grantId"] = "forged-grant"  # Valid partition hash is not an owner grant.
    response = await rig.post("/v1/agent/invoke", value)
    assert response.status_code == 403
    assert response.json()["code"] == "AGENT_AUTHZ_40301"
    assert rig.model.calls == []
    assert rig.memory.turns == []
    assert len(rig.authorization_calls) == 1


@pytest.mark.parametrize("path", ["/v1/agent/invoke", "/v1/agent/invoke/stream"])
async def test_missing_account_model_is_config_error_not_env_fallback_or_mock_success(runtime_fixture, monkeypatch, path):
    rig = runtime_fixture

    def forbidden_fallback(_provider):
        raise AssertionError("A bound preset must not try env/default resolution")

    monkeypatch.setattr(orchestrator, "_resolve_provider_config", forbidden_fallback)
    response = await rig.post(path, payload(json.loads(SNAPSHOT_JSON)), provider=False)
    if path.endswith("/stream"):
        assert response.status_code == 200
        events = stream_events(response)
        assert next(data for name, data in events if name == "error")["reason"] == "CONFIG"
        assert next(data for name, data in events if name == "done")["finishReason"] == "error"
        assert not any(name == "delta" for name, _ in events)
    else:
        assert response.status_code == 400
        assert response.json()["code"] == "AGENT_PARAM_40001"
        assert response.json()["reason"] == "CONFIG"
    assert rig.model.calls == []
    assert rig.memory.turns == []


@pytest.mark.parametrize("invalid", [
    {"presetId": 41},
    {"presetId": True, "presetVersion": 0, "name": "role", "traits": None, "tone": None, "background": None},
    {"presetId": 41, "presetVersion": "0", "name": "role", "traits": None, "tone": None, "background": None},
    {"presetId": 41, "presetVersion": 0, "name": "role", "traits": None, "tone": None, "background": None, "ownerUserId": 7},
])
async def test_invalid_internal_preset_snapshot_is_422_and_never_enters_model(runtime_fixture, invalid):
    rig = runtime_fixture
    response = await rig.post("/v1/agent/invoke/stream", payload(invalid))
    assert response.status_code == 422
    assert rig.model.calls == []
    assert rig.memory.turns == []


@pytest.mark.parametrize("path", ["/v1/agent/invoke", "/v1/agent/invoke/stream"])
async def test_real_model_failure_for_preset_cannot_be_reported_as_success(runtime_fixture, path):
    rig = runtime_fixture
    rig.model.fail = True
    response = await rig.post(path, payload(json.loads(SNAPSHOT_JSON)))
    assert len(rig.model.calls) == 1
    assert_model_prompt(rig)
    if path.endswith("/stream"):
        events = stream_events(response)
        assert next(data for name, data in events if name == "done")["finishReason"] == "error"
        assert any(name == "error" for name, _ in events)
        assert not any(name == "delta" for name, _ in events)
    else:
        assert response.status_code == 502
        assert response.json()["finishReason"] == "error"
    assert not any(role == "assistant" for role, _ in rig.memory.turns)


async def test_resume_rejects_client_snapshot_before_loading_or_running_checkpoint(runtime_fixture):
    rig = runtime_fixture
    candidate = {"traceId": "trace_new03", "actor": {"userId": 7}, "sessionId": "as_new03",
                 "runId": "run_new03_001", "scope": payload()["scope"], "presetSnapshot": json.loads(SNAPSHOT_JSON)}
    response = await rig.post("/v1/agent/runs/resume/stream", candidate)
    assert response.status_code == 422
    assert rig.model.calls == []
    assert rig.memory.turns == []


async def test_resume_keeps_checkpoint_persona_and_refuses_missing_model_without_rebinding(runtime_fixture):
    rig = runtime_fixture
    rig.model.fail = True
    first = await rig.post("/v1/agent/invoke/stream", payload(json.loads(SNAPSHOT_JSON)))
    first_events = stream_events(first)
    assert next(data for name, data in first_events if name == "done")["resumable"] is True
    assert len(rig.model.calls) == 1
    resume = {"traceId": "trace_new03", "actor": {"userId": 7, "username": "alice"},
              "sessionId": "as_new03", "runId": "run_new03_001", "scope": payload()["scope"],
              "sessionPresetSnapshot": json.loads(SNAPSHOT_JSON)}
    unavailable = await rig.post("/v1/agent/runs/resume/stream", resume, provider=False)
    unavailable_events = stream_events(unavailable)
    assert next(data for name, data in unavailable_events if name == "error")["reason"] == "CONFIG"
    assert next(data for name, data in unavailable_events if name == "done")["resumable"] is True
    assert len(rig.model.calls) == 1
    rig.model.fail = False
    continued = await rig.post("/v1/agent/runs/resume/stream", resume)
    continued_events = stream_events(continued)
    assert next(data for name, data in continued_events if name == "done")["finishReason"] == "stop"
    assert len(rig.model.calls) == 2
    assert_model_prompt(rig, 1)
    before_memory = copy.deepcopy(rig.memory.turns)
    handed_back = await rig.post("/v1/agent/runs/resume/stream", resume)
    handover_events = stream_events(handed_back)
    assert next(data for name, data in handover_events if name == "meta")["deliveryMode"] == "handover"
    meta = next(data for name, data in handover_events if name == "meta")
    assert meta["runId"] == "run_new03_001" and meta["attemptId"] == "handover-run_new03_001"
    assert meta["scope"] == payload()["scope"]
    assert "".join(data["text"] for name, data in handover_events if name == "delta") == "fixture answer"
    assert all(data["replayed"] is True for name, data in handover_events if name == "delta")
    assert next(data for name, data in handover_events if name == "done")["resumable"] is False
    assert len(rig.model.calls) == 2
    assert rig.memory.turns == before_memory
    async with checkpoint.open_run_store() as store:
        finished = await store.result(checkpoint.thread_id_for(7, "run_new03_001"), "as_new03")
        assert finished["result"]["_request"]["session"]["presetSnapshot"] == json.loads(SNAPSHOT_JSON)


def resume_payload(snapshot=...):
    return {"traceId": "trace_new03", "actor": {"userId": 7, "username": "alice"},
            "sessionId": "as_new03", "runId": "run_new03_001", "scope": payload()["scope"],
            "sessionPresetSnapshot": json.loads(SNAPSHOT_JSON) if snapshot is ... else snapshot}


async def stored_persona_state():
    # Read only this synthetic run's sealed result and graph values, never a user checkpoint.
    async with checkpoint.open_run_store() as store:
        thread_id = checkpoint.thread_id_for(7, "run_new03_001")
        finished = await store.result(thread_id, "as_new03")
        record = await store.get(thread_id)
        values, steps = None, None
        if record is not None:
            graph = orchestrator.get_graph_builder().compile(checkpointer=store.saver)
            state = await graph.aget_state({"configurable": {"thread_id": thread_id}})
            values, steps = copy.deepcopy(state.values), tuple(state.next)
        return copy.deepcopy(finished), values, steps


@pytest.mark.parametrize("sealed", [False, True])
@pytest.mark.parametrize("key,changed", [
    ("name", "同版本不同名称"), ("traits", None), ("tone", "不同语气"), ("background", "不同背景"),
])
async def test_signed_resume_and_finished_cache_reject_same_id_version_different_content_without_mutation(
        runtime_fixture, sealed, key, changed):
    rig = runtime_fixture
    rig.model.fail = not sealed
    first = await rig.post("/v1/agent/invoke/stream", payload(json.loads(SNAPSHOT_JSON)))
    first_done = next(data for name, data in stream_events(first) if name == "done")
    assert first_done["finishReason"] == ("stop" if sealed else "error")
    if not sealed:
        assert first_done["resumable"] is True
    before_store = await stored_persona_state()
    before_calls = copy.deepcopy(rig.model.calls)
    before_memory = copy.deepcopy(rig.memory.turns)
    candidate = json.loads(SNAPSHOT_JSON)
    candidate[key] = changed
    assert candidate["presetId"] == 41 and candidate["presetVersion"] == 0
    refused = await rig.post("/v1/agent/runs/resume/stream", resume_payload(candidate))
    assert refused.status_code == 200
    events = stream_events(refused)
    assert next(data for name, data in events if name == "error")["code"] == "AGENT_AUTHZ_40301"
    assert next(data for name, data in events if name == "done")["resumable"] is True
    assert not any(name in {"meta", "delta", "usage"} for name, _ in events)
    assert rig.model.calls == before_calls
    assert rig.memory.turns == before_memory
    assert await stored_persona_state() == before_store
    assert NoTools.calls == 0


async def test_finished_preset_cache_requires_current_model_and_failed_handover_preserves_original_snapshot(
        runtime_fixture, monkeypatch):
    rig = runtime_fixture
    first = await rig.post("/v1/agent/invoke/stream", payload(json.loads(SNAPSHOT_JSON)))
    assert next(data for name, data in stream_events(first) if name == "done")["finishReason"] == "stop"
    before_store = await stored_persona_state()
    before_memory = copy.deepcopy(rig.memory.turns)
    assert len(rig.model.calls) == 1
    assert before_store[0]["result"]["_request"]["session"]["presetSnapshot"] == json.loads(SNAPSHOT_JSON)
    original_resolver = orchestrator._resolve_provider_config

    def forbidden_env_fallback(_provider):
        raise AssertionError("a sealed preset outcome still requires the current account channel")

    monkeypatch.setattr(orchestrator, "_resolve_provider_config", forbidden_env_fallback)
    refused = await rig.post("/v1/agent/runs/resume/stream", resume_payload(), provider=False)
    assert refused.status_code == 200
    events = stream_events(refused)
    error = next(data for name, data in events if name == "error")
    assert error["code"] == "AGENT_PARAM_40001" and error["reason"] == "CONFIG"
    assert next(data for name, data in events if name == "done")["resumable"] is True
    assert not any(name in {"meta", "delta", "usage"} for name, _ in events)
    assert len(rig.model.calls) == 1 and rig.memory.turns == before_memory
    assert await stored_persona_state() == before_store
    monkeypatch.setattr(orchestrator, "_resolve_provider_config", original_resolver)
    handed_back = await rig.post("/v1/agent/runs/resume/stream", resume_payload())
    handover = stream_events(handed_back)
    assert next(data for name, data in handover if name == "meta")["deliveryMode"] == "handover"
    assert "".join(data["text"] for name, data in handover if name == "delta") == "fixture answer"
    assert all(data["replayed"] is True for name, data in handover if name == "delta")
    assert len(rig.model.calls) == 1 and rig.memory.turns == before_memory
    finished, _, _ = await stored_persona_state()
    assert finished["result"]["_request"]["session"]["presetSnapshot"] == json.loads(SNAPSHOT_JSON)
    assert NoTools.calls == 0
