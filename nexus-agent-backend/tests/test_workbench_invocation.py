"""Source-only definitions; WB_EDGE_2 executes none of these tests.

Scope transport, legacy graph and legacy engine are explicit test doubles.
Routes, WB orchestration and SQLite RunStore use their actual implementations.
"""

from contextlib import asynccontextmanager
from copy import deepcopy
import json
import time

import pytest
from langgraph.checkpoint.sqlite.aio import AsyncSqliteSaver
from pydantic import ValidationError

from app import orchestrator, routes
from app.checkpoint import RunStore, thread_id_for
from app.efficiency.jcs import jcs_sha256
from app.schemas import InvokeRequest, ResumeRequest, RunQuery, WorkbenchRunSnapshot
from app.scope import ScopeClient, scope_hash
from test_scope_authority_paths import Authority
from test_scope_v1 import grant


def invocation_payload():
    scope = grant()
    options = dict(maxIterations=4, maxOutputTokens=512, temperature=0.4,
                   collaborationEnabled=True, webSearchEnabled=True)
    workbench = dict(version=2, executionMode="auto", goals=["summary"], historyMode="day1",
                     mediaPolicy="metadata_only", roleProfileIds=[])
    config = dict(configSchemaVersion="wb-safe-config-v1", taskSchemaVersion="wb-task-2",
                  promptVersion="wb-prompt-1", pieceInstructionVersion="wb-piece-render-v2",
                  outputSchemaVersion="wb-summary-1", outputLanguage="auto",
                  visibilityPolicyVersion="wb-visible-text-v1", outputLimitPolicyVersion="wb-output-limit-v1")
    config["configHash"] = jcs_sha256(config)
    access = ["caller.control-confirm", "manifest.open-existing", "manifest.validate", "manifest.coverage",
              "manifest.account", "role.system-resolve", "role.logical-resolve", "leases.acquire",
              "leases.renew", "refs.pin", "refs.renew"]
    created = int(time.time() * 1000)
    control = dict(definitionVersion=1, controlDefinitionId="control-1", actorUserId=scope.actorUserId,
                   sessionId=scope.sessionId, runId=scope.runId, controlNodeId="coordinator-0",
                   controlAgentId="coordinator", nodePolicyKind="control", policyVersion="wb-control-1",
                   authorizationScope=dict(chatIds=scope.chatIds, contactUserIds=scope.contactUserIds,
                       fromInclusiveMs=None, toExclusiveMs=None, timeZone=scope.timeRange.timeZone,
                       visibilityPolicyVersion="wb-visible-text-v1"),
                   dataReadScope=None, rawRead=False, modelDispatch=False, allowedAccessKinds=access,
                   manifestId="manifest-1", configHash=config["configHash"], catalogVersion="wb-role-catalog-v1",
                   safeConfig=config, taskRequest=dict(requestSchemaVersion="wb-task-request-v1",
                       operationType="ASSISTANT_CHAT", goals=workbench["goals"], historyMode="day1",
                       mediaPolicy="metadata_only", options={**options, "visibility": "PRIVATE_ONLY"}),
                   createdAt=created, expiresAt=created + 604800000,
                   policyHash=jcs_sha256(dict(allowedAccessKinds=access, rawRead=False, modelDispatch=False)))
    return dict(traceId="invoke-trace", actor=dict(userId=scope.actorUserId), scope=scope.model_dump(),
                runId=scope.runId, retryOfRunId="prior-0001",
                session=dict(sessionId=scope.sessionId, operationType="ASSISTANT_CHAT", linkedKbId="kb-1"),
                input=dict(text="synthetic workbench input", chatId=101,
                    attachments=[dict(id="attachment-1", fileName="note.txt", content="original attachment")],
                    knowledgeResult=dict(status="ready-hits", chunks=[dict(content="original knowledge")]),
                    contextMemory=dict(scopeKey=scope.scopeKey, sessionGeneration=scope.sessionGeneration,
                        messages=[dict(role="user", content="original context")], source="mysql")),
                options=options, workbench=workbench,
                workbenchBootstrap=dict(version=2, catalogVersion="wb-role-catalog-v1", defaultProviderId=None,
                    capabilities=[], configHash=config["configHash"], manifestId="manifest-1", controlDefinition=control))


def test_workbench_fields_are_retained_and_legacy_shapes_defaults_and_extras_are_unchanged():
    payload = invocation_payload()
    request = InvokeRequest(**payload)
    assert request.model_dump()["workbench"] == payload["workbench"]
    assert request.model_dump()["workbenchBootstrap"] == payload["workbenchBootstrap"]
    resume = ResumeRequest(traceId="resume-trace", actor=payload["actor"], sessionId=payload["session"]["sessionId"],
                           runId=payload["runId"], scope=payload["scope"], workbench=payload["workbench"],
                           workbenchBootstrap=payload["workbenchBootstrap"])
    assert resume.model_dump()["workbenchBootstrap"] == payload["workbenchBootstrap"]
    legacy = InvokeRequest(traceId="legacy", actor=dict(userId="1", ignored=True),
                           session=dict(sessionId="legacy-session", operationType="ASSISTANT_CHAT"),
                           input=dict(text="legacy", ignored=True), options=dict(maxOutputTokens="auto", ignored=True),
                           ignored=True, workbenchEnabled=True)
    assert legacy.actor.userId == 1 and legacy.options.maxOutputTokens is None
    assert legacy.options.maxIterations == 6 and legacy.options.temperature == 0.2
    assert legacy.options.collaborationEnabled is False and legacy.options.webSearchEnabled is False
    assert legacy.input.attachments == [] and legacy.retryOfRunId is None
    assert not {"workbench", "workbenchBootstrap", "ignored", "workbenchEnabled"}.intersection(legacy.model_dump())
    legacy_resume = ResumeRequest(traceId="legacy", actor=dict(userId=1), sessionId="legacy-session",
                                  runId="legacy-0001", ignored=True, workbenchEnabled=True)
    assert not {"workbench", "workbenchBootstrap", "ignored", "workbenchEnabled"}.intersection(legacy_resume.model_dump())


@pytest.mark.parametrize("missing", ["workbench", "workbenchBootstrap"])
def test_invoke_and_resume_reject_unpaired_fields(missing):
    payload = invocation_payload()
    payload.pop(missing)
    with pytest.raises(ValidationError, match="workbench_pair_required"):
        InvokeRequest(**payload)
    payload["sessionId"] = payload["session"]["sessionId"]
    with pytest.raises(ValidationError, match="workbench_pair_required"):
        ResumeRequest(**payload)


@pytest.mark.parametrize("path,value", [
    (("workbench",), None), (("workbenchBootstrap",), None),
    (("workbench",), []), (("workbenchBootstrap",), "bootstrap"),
    (("workbench", "version"), 2.0), (("workbench", "version"), True),
    (("workbench", "roleProfileIds"), [True]), (("workbench", "goals"), ["summary", "summary"]),
    (("workbench", "clientProtocol"), True),
    (("workbenchBootstrap", "version"), "2"),
    (("workbenchBootstrap", "manifestId"), "other-manifest"),
    (("workbenchBootstrap", "controlDefinition", "actorUserId"), 2),
    (("workbenchBootstrap", "controlDefinition", "sessionId"), "other-session"),
    (("workbenchBootstrap", "controlDefinition", "runId"), "other-run-0001"),
    (("workbenchBootstrap", "controlDefinition", "rawRead"), 0),
    (("workbenchBootstrap", "controlDefinition", "modelDispatch"), True),
    (("workbenchBootstrap", "controlDefinition", "authorizationScope", "chatIds"), [102]),
    (("workbenchBootstrap", "controlDefinition", "safeConfig", "taskSchemaVersion"), "wb-task-1"),
    (("workbenchBootstrap", "controlDefinition", "taskRequest", "options", "maxOutputTokens"), "auto"),
])
def test_new_workbench_rejects_types_versions_scope_and_unknown_keys(path, value):
    payload = invocation_payload()
    target = payload
    for part in path[:-1]:
        target = target[part]
    target[path[-1]] = value
    with pytest.raises(ValidationError):
        InvokeRequest(**payload)


@pytest.mark.parametrize("path", [
    ("workbenchBootstrap", "defaultProviderId"), ("workbenchBootstrap", "capabilities"),
    ("workbenchBootstrap", "controlDefinition", "dataReadScope"),
    ("workbenchBootstrap", "controlDefinition", "safeConfig", "configHash"),
    ("workbenchBootstrap", "controlDefinition", "taskRequest", "options", "maxIterations"),
])
def test_new_workbench_rejects_incomplete_bootstrap_instead_of_defaulting(path):
    payload = invocation_payload()
    target = payload
    for part in path[:-1]:
        target = target[part]
    target.pop(path[-1])
    with pytest.raises(ValidationError):
        InvokeRequest(**payload)


@asynccontextmanager
async def invocation_store(tmp_path, monkeypatch, scope):
    authority = Authority(scope)
    client = ScopeClient(authority)

    @asynccontextmanager
    async def opened():
        async with AsyncSqliteSaver.from_conn_string(str(tmp_path / "workbench.sqlite")) as saver:
            store = RunStore(saver)
            await store._setup()
            yield store

    monkeypatch.setattr(orchestrator, "open_run_store", opened)
    monkeypatch.setattr(routes, "open_run_store", opened)
    monkeypatch.setattr(orchestrator, "ScopeClient", lambda: client)
    monkeypatch.setattr(routes, "ScopeClient", lambda: client)
    yield opened, authority


async def stream_data(response):
    return [json.loads(line[6:]) async for chunk in response.body_iterator
            for line in chunk.splitlines() if line.startswith("data: ")]


@pytest.mark.asyncio
async def test_real_route_orchestrator_store_and_resume_preserve_independent_owned_snapshot(tmp_path, monkeypatch):
    payload = invocation_payload()
    request = InvokeRequest(**payload)
    provider = dict(name="ollama", baseUrl="http://127.0.0.1:11434", model="synthetic-model")
    async with invocation_store(tmp_path, monkeypatch, request.scope) as (opened, authority):
        frames = await stream_data(await routes.invoke_stream(request, dict(
            actorUserId=request.actor.userId, traceId=request.traceId, provider=provider)))
        assert frames[-1]["resumable"] is True
        assert any(frame.get("reason") == "workbench_owned_input_ports_unwired" for frame in frames)
        async with opened() as store:
            before = await store.get(thread_id_for(request.actor.userId, request.runId))
        captured = WorkbenchRunSnapshot.model_validate_json(before.snapshot_json)
        assert before.protocol == "workbench-v2"
        assert captured.request.model_dump() == request.model_dump()
        assert captured.model.model == provider["model"] and captured.model.provider == provider["name"]
        assert captured.producerAttemptId == before.attempt_id == frames[0]["attemptId"]
        request.input.attachments[0].content = "mutated caller object"
        assert captured.request.input.attachments[0].content == "original attachment"
        listed = await routes.pending_runs(RunQuery(actor=payload["actor"], sessionId=request.session.sessionId),
                                           dict(actorUserId=request.actor.userId))
        assert [entry["runId"] for entry in listed["runs"]] == [request.runId]
        resume = ResumeRequest(traceId="resume-trace", actor=payload["actor"], scope=payload["scope"],
                               sessionId=request.session.sessionId, runId=request.runId)
        continued = await stream_data(await routes.resume_stream(resume, dict(
            actorUserId=request.actor.userId, traceId=resume.traceId, provider=provider)))
        async with opened() as store:
            after = await store.get(before.thread_id)
        assert continued[0]["resumed"] is True and continued[-1]["resumable"] is True
        assert before.snapshot_json == after.snapshot_json
        assert after.attempt_id == continued[0]["attemptId"] and after.attempt_id != before.attempt_id
        assert captured.request.retryOfRunId == payload["retryOfRunId"]
        assert captured.request.options.model_dump() == payload["options"]
        assert captured.request.session.linkedKbId == "kb-1"
        assert captured.request.input.knowledgeResult.chunks == payload["input"]["knowledgeResult"]["chunks"]
        assert captured.request.input.contextMemory.messages[0].content == "original context"
        assert authority.calls >= 3


@pytest.mark.asyncio
@pytest.mark.parametrize("change", ["model", "scope", "version", "manifest", "protocol", "protocol_field", "missing_snapshot", "attempt", "revoked"])
async def test_resume_does_not_switch_model_scope_version_or_downgrade_protocol(tmp_path, monkeypatch, change):
    request = InvokeRequest(**invocation_payload())
    provider = dict(name="ollama", baseUrl="http://127.0.0.1:11434", model="synthetic-model")
    async with invocation_store(tmp_path, monkeypatch, request.scope) as (opened, authority):
        original = [event async for event in orchestrator.run_agent(request, provider=provider)]
        assert any(event.data.get("boundarySaved") for event in original)
        async with opened() as store:
            before = await store.get(thread_id_for(request.actor.userId, request.runId))
        scope = request.scope
        if change == "model":
            provider = {**provider, "model": "different-model"}
        if change == "scope":
            changed_scope = request.scope.model_dump()
            changed_scope["grantId"] = "different-grant"
            changed_scope["scopeKey"] = scope_hash(changed_scope)
            scope = request.scope.__class__.model_validate(changed_scope)
            authority.scope = scope
        if change == "revoked":
            authority.revoked = True
        if change in {"version", "protocol", "protocol_field", "missing_snapshot", "attempt"}:
            snapshot = json.loads(before.snapshot_json)
            if change == "version":
                snapshot["request"]["workbench"]["version"] = 1
            if change == "protocol_field":
                snapshot.pop("protocol")
            attempt_id = None if change == "attempt" else before.attempt_id
            async with opened() as store:
                await store.saver.conn.execute(
                    "UPDATE agent_runs SET protocol = ?, snapshot_json = ?, attempt_id = ? WHERE thread_id = ?",
                    ("legacy" if change == "protocol" else "workbench-v2",
                     None if change == "missing_snapshot" else json.dumps(snapshot), attempt_id, before.thread_id))
                await store.saver.conn.commit()
                before = await store.get(before.thread_id)
        resume_fields = {}
        if change == "manifest":
            bootstrap = deepcopy(request.workbenchBootstrap.model_dump())
            bootstrap["manifestId"] = "other-manifest"
            bootstrap["controlDefinition"]["manifestId"] = "other-manifest"
            resume_fields = dict(workbench=request.workbench.model_dump(), workbenchBootstrap=bootstrap)
        resume = ResumeRequest(traceId="resume-trace", actor=dict(userId=request.actor.userId),
                               sessionId=request.session.sessionId, runId=request.runId, scope=scope, **resume_fields)
        frames = [event async for event in orchestrator.resume_agent(resume, provider=provider)]
        assert any(event.name == "error" and event.data["code"] == "AGENT_AUTHZ_40301" for event in frames)
        assert not any(event.data.get("boundarySaved") for event in frames)
        async with opened() as store:
            after = await store.get(before.thread_id)
        assert after.attempt_id == before.attempt_id


@pytest.mark.asyncio
async def test_runstore_migrates_existing_index_without_changing_legacy_run(tmp_path):
    async with AsyncSqliteSaver.from_conn_string(str(tmp_path / "legacy.sqlite")) as saver:
        await saver.conn.execute("CREATE TABLE agent_runs (thread_id TEXT PRIMARY KEY, run_id TEXT NOT NULL, "
            "actor_user_id INTEGER NOT NULL, session_id TEXT NOT NULL, operation_type TEXT NOT NULL, "
            "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
        await saver.conn.execute("INSERT INTO agent_runs VALUES (?, ?, ?, ?, ?, ?, ?)",
            ("u1:legacy-0001", "legacy-0001", 1, "legacy-session", "ASSISTANT_CHAT", 1, 2))
        await saver.conn.commit()
        store = RunStore(saver)
        await store._setup()
        record = await store.get("u1:legacy-0001")
        assert record.protocol == "legacy" and record.snapshot_json is None and record.attempt_id is None
        assert (record.created_at, record.updated_at, record.operation_type) == (1, 2, "ASSISTANT_CHAT")
        assert await store.register("u1:legacy-0002", "legacy-0002", 1, "legacy-session", "ASSISTANT_CHAT")
        assert (await store.get("u1:legacy-0002")).protocol == "legacy"


@pytest.fixture
def legacy_graph_calls(monkeypatch):
    calls = []

    def forbidden_legacy_graph():
        calls.append("legacy_graph")
        raise AssertionError("WB records must not enter the legacy graph")

    monkeypatch.setattr(orchestrator, "get_graph_builder", forbidden_legacy_graph)
    return calls


@pytest.mark.asyncio
async def test_workbench_nonstream_failure_is_structured_and_cleans_only_its_new_run(tmp_path, monkeypatch):
    request = InvokeRequest(**invocation_payload())
    provider = dict(name="ollama", baseUrl="http://127.0.0.1:11434", model="synthetic-model")
    async with invocation_store(tmp_path, monkeypatch, request.scope) as (opened, authority):
        other_id = thread_id_for(request.actor.userId, "other-run-0001")
        async with opened() as store:
            assert await store.register(other_id, "other-run-0001", request.actor.userId,
                                        request.session.sessionId, "ASSISTANT_CHAT")
            other_before = await store.get(other_id)
        events = [event async for event in orchestrator.run_agent(request, provider=provider, keep_failed=False)]
        assert events[-1].name == "done" and events[-1].data["resumable"] is False
        assert not any(event.name in {"usage", "__final__"} for event in events)
        assert next(event.data for event in events if event.name == "stage")["boundarySaved"] is False
        async with opened() as store:
            assert await store.get(thread_id_for(request.actor.userId, request.runId)) is None
        response = await routes.invoke(request, dict(actorUserId=request.actor.userId,
                                                     traceId=request.traceId, provider=provider))
        body = json.loads(response.body)
        assert response.status_code == 503 and body["code"] == "AGENT_WORKBENCH_50301"
        assert body["reason"] == "workbench_owned_input_ports_unwired"
        assert body["traceId"] == request.traceId and body["finishReason"] == "error"
        assert not {"result", "answer", "usage"}.intersection(body)
        assert "模型调用失败" not in body["message"] and "model call failed" not in body["message"]
        async with opened() as store:
            assert await store.get(thread_id_for(request.actor.userId, request.runId)) is None
            assert await store.get(other_id) == other_before
            assert await store.result(thread_id_for(request.actor.userId, request.runId), request.session.sessionId) is None


@pytest.mark.asyncio
@pytest.mark.parametrize("denial", ["actor", "trace", "scope", "expired"])
async def test_workbench_nonstream_identity_and_scope_errors_remain_structured(tmp_path, monkeypatch, denial):
    payload = invocation_payload()
    if denial == "expired":
        payload["workbenchBootstrap"]["controlDefinition"].update(createdAt=0, expiresAt=1)
    request = InvokeRequest(**payload)
    provider = dict(name="ollama", baseUrl="http://127.0.0.1:11434", model="synthetic-model")
    async with invocation_store(tmp_path, monkeypatch, request.scope) as (opened, authority):
        if denial == "scope":
            authority.revoked = True
        response = await routes.invoke(request, dict(
            actorUserId=2 if denial == "actor" else request.actor.userId,
            traceId="wrong-trace" if denial == "trace" else request.traceId, provider=provider))
        body = json.loads(response.body)
        assert response.status_code == (400 if denial == "trace" else 403)
        assert body["code"] == ("AGENT_PARAM_40001" if denial == "trace" else "AGENT_AUTHZ_40301")
        assert body["reason"] == dict(actor="workbench_identity_mismatch", trace="workbench_trace_mismatch",
                                      scope="workbench_scope_denied", expired="workbench_snapshot_invalid")[denial]
        assert body["traceId"] == request.traceId and body["finishReason"] == "error"
        assert not {"result", "answer", "usage"}.intersection(body)
        async with opened() as store:
            assert await store.get(thread_id_for(request.actor.userId, request.runId)) is None


@pytest.mark.asyncio
@pytest.mark.parametrize("existing_protocol", ["legacy", "workbench-v2"])
async def test_workbench_nonstream_conflict_never_deletes_the_existing_run(tmp_path, monkeypatch, existing_protocol):
    request = InvokeRequest(**invocation_payload())
    provider = dict(name="ollama", baseUrl="http://127.0.0.1:11434", model="synthetic-model")
    async with invocation_store(tmp_path, monkeypatch, request.scope) as (opened, authority):
        thread_id = thread_id_for(request.actor.userId, request.runId)
        if existing_protocol == "workbench-v2":
            events = [event async for event in orchestrator.run_agent(request, provider=provider)]
            assert events[-1].data["resumable"] is True
        if existing_protocol == "legacy":
            async with opened() as store:
                assert await store.register(thread_id, request.runId, request.actor.userId,
                                            request.session.sessionId, request.session.operationType)
        async with opened() as store:
            before = await store.get(thread_id)
        response = await routes.invoke(request, dict(actorUserId=request.actor.userId,
                                                     traceId=request.traceId, provider=provider))
        body = json.loads(response.body)
        assert response.status_code == 409 and body["code"] == "AGENT_RUN_40901"
        assert body["reason"] == "workbench_run_conflict" and "usage" not in body
        async with opened() as store:
            assert await store.get(thread_id) == before


@pytest.mark.asyncio
@pytest.mark.parametrize("hint", ["snapshot", "attempt", "both"])
async def test_legacy_protocol_with_any_workbench_hint_cannot_compile_legacy_graph(
    tmp_path, monkeypatch, legacy_graph_calls, hint,
):
    request = InvokeRequest(**invocation_payload())
    provider = dict(name="ollama", baseUrl="http://127.0.0.1:11434", model="synthetic-model")
    async with invocation_store(tmp_path, monkeypatch, request.scope) as (opened, authority):
        events = [event async for event in orchestrator.run_agent(request, provider=provider)]
        assert events[-1].data["resumable"] is True
        thread_id = thread_id_for(request.actor.userId, request.runId)
        async with opened() as store:
            original = await store.get(thread_id)
            await store.saver.conn.execute("UPDATE agent_runs SET protocol = 'legacy', snapshot_json = ?, "
                "attempt_id = ? WHERE thread_id = ?",
                (None if hint == "attempt" else original.snapshot_json,
                 None if hint == "snapshot" else original.attempt_id, thread_id))
            await store.saver.conn.commit()
            before = await store.get(thread_id)
        resume = ResumeRequest(traceId="resume-trace", actor=dict(userId=request.actor.userId),
            scope=request.scope, sessionId=request.session.sessionId, runId=request.runId)
        refused = [event async for event in orchestrator.resume_agent(resume, provider=provider)]
        assert any(event.name == "error" and event.data.get("reason") == "workbench_snapshot_invalid" for event in refused)
        assert not any(event.name == "meta" for event in refused)
        listed = await routes.pending_runs(RunQuery(actor=dict(userId=request.actor.userId),
            sessionId=request.session.sessionId), dict(actorUserId=request.actor.userId))
        assert listed["runs"] == [] and legacy_graph_calls == []
        async with opened() as store:
            assert await store.get(thread_id) == before


@pytest.mark.asyncio
@pytest.mark.parametrize("bad_attempt", [None, "", "short", "a" * 31, "a" * 33, "G" * 32, "a" * 32 + "\n", b"a" * 32, True, 42])
async def test_corrupt_current_attempt_is_rejected_without_rewriting_it(
    tmp_path, monkeypatch, legacy_graph_calls, bad_attempt,
):
    request = InvokeRequest(**invocation_payload())
    provider = dict(name="ollama", baseUrl="http://127.0.0.1:11434", model="synthetic-model")
    async with invocation_store(tmp_path, monkeypatch, request.scope) as (opened, authority):
        events = [event async for event in orchestrator.run_agent(request, provider=provider)]
        assert events[-1].data["resumable"] is True
        thread_id = thread_id_for(request.actor.userId, request.runId)
        async with opened() as store:
            await store.saver.conn.execute("UPDATE agent_runs SET attempt_id = ? WHERE thread_id = ?", (bad_attempt, thread_id))
            await store.saver.conn.commit()
            before = await store.get(thread_id)
        resume = ResumeRequest(traceId="resume-trace", actor=dict(userId=request.actor.userId),
            scope=request.scope, sessionId=request.session.sessionId, runId=request.runId)
        refused = [event async for event in orchestrator.resume_agent(resume, provider=provider)]
        assert any(event.name == "error" and event.data["code"] == "AGENT_AUTHZ_40301" for event in refused)
        assert not any(event.name == "meta" for event in refused)
        listed = await routes.pending_runs(RunQuery(actor=dict(userId=request.actor.userId),
            sessionId=request.session.sessionId), dict(actorUserId=request.actor.userId))
        assert listed["runs"] == [] and legacy_graph_calls == []
        async with opened() as store:
            assert await store.get(thread_id) == before


@pytest.mark.asyncio
async def test_two_manual_resumes_use_current_trace_and_new_attempt_without_changing_producer_snapshot(tmp_path, monkeypatch):
    request = InvokeRequest(**invocation_payload())
    provider = dict(name="ollama", baseUrl="http://127.0.0.1:11434", model="synthetic-model")
    async with invocation_store(tmp_path, monkeypatch, request.scope) as (opened, authority):
        frames = await stream_data(await routes.invoke_stream(request, dict(
            actorUserId=request.actor.userId, traceId=request.traceId, provider=provider)))
        assert frames[0]["traceId"] == request.traceId and frames[-1]["resumable"] is True
        thread_id = thread_id_for(request.actor.userId, request.runId)
        async with opened() as store:
            original = await store.get(thread_id)
        attempts = [original.attempt_id]
        for trace_id in ["resume-trace-1", "resume-trace-2"]:
            resume = ResumeRequest(traceId=trace_id, actor=dict(userId=request.actor.userId),
                scope=request.scope, sessionId=request.session.sessionId, runId=request.runId)
            continued = await stream_data(await routes.resume_stream(resume, dict(
                actorUserId=request.actor.userId, traceId=trace_id, provider=provider)))
            assert continued[0]["traceId"] == trace_id and continued[0]["resumed"] is True
            assert continued[-1]["resumable"] is True
            async with opened() as store:
                current = await store.get(thread_id)
            assert current.snapshot_json == original.snapshot_json
            assert current.attempt_id == continued[0]["attemptId"] and current.attempt_id not in attempts
            captured = WorkbenchRunSnapshot.model_validate_json(current.snapshot_json)
            assert captured.request.traceId == request.traceId
            assert captured.producerAttemptId == original.attempt_id
            attempts.append(current.attempt_id)
        assert len(set(attempts)) == 3


@pytest.mark.asyncio
@pytest.mark.parametrize("corruption", ["snapshot", "attempt", "protocol", "thread", "operation", "snapshot_owner"])
async def test_pending_requires_complete_workbench_protocol_and_owned_persistent_identity(
    tmp_path, monkeypatch, legacy_graph_calls, corruption,
):
    request = InvokeRequest(**invocation_payload())
    provider = dict(name="ollama", baseUrl="http://127.0.0.1:11434", model="synthetic-model")
    async with invocation_store(tmp_path, monkeypatch, request.scope) as (opened, authority):
        events = [event async for event in orchestrator.run_agent(request, provider=provider)]
        assert events[-1].data["resumable"] is True
        thread_id = thread_id_for(request.actor.userId, request.runId)
        async with opened() as store:
            original = await store.get(thread_id)
            if corruption == "snapshot":
                await store.saver.conn.execute("UPDATE agent_runs SET snapshot_json = NULL WHERE thread_id = ?", (thread_id,))
            if corruption == "attempt":
                await store.saver.conn.execute("UPDATE agent_runs SET attempt_id = '' WHERE thread_id = ?", (thread_id,))
            if corruption == "protocol":
                await store.saver.conn.execute("UPDATE agent_runs SET protocol = 'legacy' WHERE thread_id = ?", (thread_id,))
            if corruption == "thread":
                await store.saver.conn.execute("UPDATE agent_runs SET thread_id = ? WHERE thread_id = ?", ("u2:" + request.runId, thread_id))
            if corruption == "operation":
                await store.saver.conn.execute("UPDATE agent_runs SET operation_type = 'CHAT_SUMMARY' WHERE thread_id = ?", (thread_id,))
            if corruption == "snapshot_owner":
                captured = json.loads(original.snapshot_json)
                captured["request"]["actor"]["userId"] = 2
                captured["request"]["scope"]["actorUserId"] = 2
                captured["request"]["scope"]["scopeKey"] = scope_hash(captured["request"]["scope"])
                captured["request"]["workbenchBootstrap"]["controlDefinition"]["actorUserId"] = 2
                WorkbenchRunSnapshot.model_validate(captured)
                await store.saver.conn.execute("UPDATE agent_runs SET snapshot_json = ? WHERE thread_id = ?", (json.dumps(captured), thread_id))
            await store.saver.conn.commit()
        listed = await routes.pending_runs(RunQuery(actor=dict(userId=request.actor.userId),
            sessionId=request.session.sessionId), dict(actorUserId=request.actor.userId))
        assert listed["runs"] == [] and legacy_graph_calls == []
        async with opened() as store:
            assert len(await store.pending(request.actor.userId, request.session.sessionId)) == 1


@pytest.mark.asyncio
async def test_legacy_nonstream_response_and_engine_kwargs_keep_the_original_behavior(monkeypatch):
    calls = []

    async def legacy_engine(request, provider=None, *, keep_failed=True):
        calls.append((request, provider, keep_failed))
        yield orchestrator.Event("error", dict(code="AGENT_MODEL_50202", message="synthetic legacy failure"))
        yield orchestrator.Event("done", dict(finishReason="error", resumable=False))

    monkeypatch.setattr(routes, "run_agent", legacy_engine)
    request = InvokeRequest(traceId="legacy-trace", actor=dict(userId=1),
        session=dict(sessionId="legacy-session", operationType="ASSISTANT_CHAT"), input=dict(text="legacy"), ignored=True)
    response = await routes.invoke(request, dict(actorUserId=1, traceId=request.traceId))
    assert isinstance(response, routes.InvokeResponse)
    assert response.result.answer == "（模型调用失败：synthetic legacy failure）"
    assert response.result.finishReason == "error" and response.result.usage == routes.TokenUsage()
    assert calls == [(request, None, False)]
    assert request.options.maxIterations == 6 and request.options.temperature == 0.2
    assert request.options.maxOutputTokens is None and request.input.attachments == []


@pytest.mark.asyncio
async def test_workbench_error_without_message_does_not_use_legacy_model_failure_text(monkeypatch):
    async def workbench_events(request, provider=None, *, keep_failed=True):
        assert keep_failed is False
        yield orchestrator.Event("error", dict(code="AGENT_WORKBENCH_50301", reason="workbench_owned_input_ports_unwired"))
        yield orchestrator.Event("done", dict(finishReason="error", resumable=False))

    monkeypatch.setattr(routes, "run_agent", workbench_events)
    request = InvokeRequest(**invocation_payload())
    response = await routes.invoke(request, dict(actorUserId=request.actor.userId, traceId=request.traceId))
    body = json.loads(response.body)
    assert response.status_code == 503 and body["code"] == "AGENT_WORKBENCH_50301"
    assert body["message"] == "Workbench run failed" and body["reason"] == "workbench_owned_input_ports_unwired"
    assert not {"answer", "result", "usage"}.intersection(body)
