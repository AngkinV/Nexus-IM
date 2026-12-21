"""NEW-03 closed snapshot/Java wire contract and prompt assembly (source-only regressions)."""
from __future__ import annotations

import json

import pytest
from pydantic import ValidationError

from app.orchestrator import _validate_resume_persona
from app.scope import ScopeDenied
from app.prompts import BUSINESS_PROMPT, SYSTEM_PROMPT, build_messages
from app.schemas import InvokeRequest, PresetSnapshot, ResumeRequest
from scope_support import make_scope

# Same six keys and nullable content as AgentPresetGatewayTest's Java record.
SNAPSHOT_JSON = '{"presetId":41,"presetVersion":0,"name":"写作助手","traits":"严谨","tone":null,"background":"虚构角色背景"}'


def payload(snapshot=...):
    session = {"sessionId": "as_new03", "operationType": "ASSISTANT_CHAT"}
    if snapshot is not ...:
        session["presetSnapshot"] = snapshot
    return {
        "scope": make_scope(7, session_id="as_new03", run_id="run_new03_001").model_dump(),
        "traceId": "trace_new03",
        "runId": "run_new03_001",
        "actor": {"userId": 7, "username": "alice"},
        "session": session,
        "input": {"text": "请审阅这段文字", "chatId": None},
        "options": {"maxIterations": 6, "maxOutputTokens": None, "temperature": 0.2,
                    "collaborationEnabled": False, "webSearchEnabled": False},
    }


def test_java_snapshot_round_trips_all_six_fields_without_nullable_defaults():
    snapshot = PresetSnapshot.model_validate_json(SNAPSHOT_JSON)
    assert snapshot.model_dump() == json.loads(SNAPSHOT_JSON)
    assert set(snapshot.model_dump()) == {"presetId", "presetVersion", "name", "traits", "tone", "background"}
    assert snapshot.presetVersion == 0
    assert snapshot.tone is None
    assert json.loads(snapshot.model_dump_json()) == json.loads(SNAPSHOT_JSON)


@pytest.mark.parametrize("key", ["presetId", "presetVersion", "name", "traits", "tone", "background"])
def test_every_snapshot_key_is_required_even_when_content_is_nullable(key):
    value = json.loads(SNAPSHOT_JSON)
    del value[key]
    with pytest.raises(ValidationError):
        PresetSnapshot.model_validate(value)


@pytest.mark.parametrize("key,value", [
    ("presetId", 0), ("presetId", -1), ("presetId", "41"), ("presetId", 41.0), ("presetId", True),
    ("presetId", 9223372036854775808), ("presetVersion", None), ("presetVersion", -1),
    ("presetVersion", "0"), ("presetVersion", 0.0), ("presetVersion", False),
    ("presetVersion", 9223372036854775808), ("name", None), ("name", 123),
    ("name", ""), ("name", " \u3000\u00a0\u0085"), ("name", "x" * 51),
    ("traits", []), ("tone", 123), ("background", {}), ("traits", "x" * 4097),
    ("name", "\ud800"),
])
def test_strict_identity_version_text_and_java_long_limits(key, value):
    candidate = json.loads(SNAPSHOT_JSON)
    candidate[key] = value
    with pytest.raises(ValidationError):
        PresetSnapshot.model_validate(candidate)


@pytest.mark.parametrize("key", ["ownerUserId", "chatIds", "linkedKbId", "allowedTools", "scope", "apiKey"])
def test_snapshot_is_not_a_second_authority_or_credential_container(key):
    candidate = json.loads(SNAPSHOT_JSON)
    candidate[key] = "forged"
    with pytest.raises(ValidationError):
        PresetSnapshot.model_validate(candidate)


def test_content_limits_count_unicode_codepoints_and_enforce_utf8_storage_budget():
    candidate = json.loads(SNAPSHOT_JSON)
    candidate.update(name="😀" * 50, traits="😀" * 4096, tone=None, background=None)
    assert PresetSnapshot.model_validate(candidate).name == "😀" * 50
    candidate.update(traits="\x00" * 4096, tone="\x00" * 4096, background="\x00" * 4096)
    with pytest.raises(ValidationError, match="storage limit"):
        PresetSnapshot.model_validate(candidate)


def test_snapshot_is_frozen_in_memory_as_well_as_persisted_in_java():
    snapshot = PresetSnapshot.model_validate_json(SNAPSHOT_JSON)
    with pytest.raises(ValidationError):
        snapshot.name = "modified"
    assert snapshot.name == "写作助手"


@pytest.mark.parametrize("location", ["root", "input", "options"])
def test_misplaced_snapshot_is_rejected_not_ignored_into_legacy_fallback(location):
    value = payload()
    target = value if location == "root" else value[location]
    target["presetSnapshot"] = json.loads(SNAPSHOT_JSON)
    with pytest.raises(ValidationError):
        InvokeRequest.model_validate(value)


@pytest.mark.parametrize("key", ["presetId", "presetVersion", "expectedPresetVersion", "presetSnapshotJson"])
def test_mutable_session_binding_cannot_replace_the_signed_snapshot(key):
    value = payload()
    value["session"][key] = 41
    with pytest.raises(ValidationError):
        InvokeRequest.model_validate(value)


def test_real_prompt_builder_loads_snapshot_once_without_replacing_actor_or_grants():
    request = InvokeRequest.model_validate(payload(json.loads(SNAPSHOT_JSON)))
    before = request.scope.model_dump()
    messages = build_messages(request, [], [])
    blocks = [m for m in messages if "【会话角色预设｜创建时冻结】" in m["content"]]
    assert len(blocks) == 1
    assert blocks[0]["role"] == "system"
    assert json.loads(blocks[0]["content"].splitlines()[-1]) == json.loads(SNAPSHOT_JSON)
    assert "不允许扩大聊天、知识库、MCP 读取权限" in blocks[0]["content"]
    assert "不允许自动发送消息" in blocks[0]["content"]
    assert "不是 actor 身份" in blocks[0]["content"]
    assert "actorUserId=7" in messages[-1]["content"]
    assert "actorUsername=alice" in messages[-1]["content"]
    assert request.scope.model_dump() == before
    assert request.session.linkedKbId is None
    assert request.input.chatId is None


def test_legacy_absent_and_null_snapshot_keep_original_message_bytes():
    legacy = InvokeRequest.model_validate(payload())
    explicit_null = InvokeRequest.model_validate(payload(None))
    expected = [
        {"role": "system", "content": SYSTEM_PROMPT + "\n" + BUSINESS_PROMPT["ASSISTANT_CHAT"]},
        {"role": "user", "content": "请审阅这段文字\n\n[上下文]\nactorUserId=7\nactorUsername=alice"},
    ]
    assert build_messages(legacy, [], []) == expected
    assert build_messages(explicit_null, [], []) == expected
    expected_session = {"sessionId": "as_new03", "operationType": "ASSISTANT_CHAT", "linkedKbId": None}
    assert legacy.session.model_dump() == expected_session
    assert explicit_null.session.model_dump() == expected_session


@pytest.mark.parametrize("key,changed", [
    ("name", "同版本不同名称"), ("traits", None), ("tone", "不同语气"), ("background", "不同背景"),
])
def test_resume_compares_full_six_field_snapshot_not_only_preset_identity_and_version(key, changed):
    original = json.loads(SNAPSHOT_JSON)
    candidate = dict(original)
    candidate[key] = changed
    assert candidate["presetId"] == original["presetId"]
    assert candidate["presetVersion"] == original["presetVersion"]
    assert set(candidate) == set(original)
    request = InvokeRequest.model_validate(payload(original))
    with pytest.raises(ScopeDenied):
        _validate_resume_persona(request, request.scope, "run_new03_001", PresetSnapshot.model_validate(candidate))
    assert request.session.presetSnapshot.model_dump() == original


def test_resume_accepts_exact_frozen_persona_or_true_legacy_but_never_crosses_between_them():
    request = InvokeRequest.model_validate(payload(json.loads(SNAPSHOT_JSON)))
    same = PresetSnapshot.model_validate_json(SNAPSHOT_JSON)
    _validate_resume_persona(request, request.scope, "run_new03_001", same)
    legacy = InvokeRequest.model_validate(payload())
    _validate_resume_persona(legacy, legacy.scope, "run_new03_001", None)
    with pytest.raises(ScopeDenied):
        _validate_resume_persona(request, request.scope, "run_new03_001", None)
    with pytest.raises(ScopeDenied):
        _validate_resume_persona(legacy, legacy.scope, "run_new03_001", same)


@pytest.mark.parametrize("key", ["presetSnapshot", "presetSnapshotJson"])
def test_resume_cannot_accept_a_client_persona_instead_of_the_server_checkpoint(key):
    candidate = {"traceId": "trace_new03", "actor": {"userId": 7}, "sessionId": "as_new03",
                 "runId": "run_new03_001", "scope": payload()["scope"], key: json.loads(SNAPSHOT_JSON)}
    with pytest.raises(ValidationError):
        ResumeRequest.model_validate(candidate)
