"""Day 14 tests for orchestrator + Module B (knowledge base) integration.

Companion to test_orchestrator_rag.py — same monkeypatch shape, but
focuses on the kb_context path triggered by Session.linkedKbId.
"""
from __future__ import annotations

import asyncio
import os
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

os.environ.pop("OPENAI_API_KEY", None)
os.environ["USE_REAL_MODEL"] = "false"
os.environ["REDIS_URL"] = "redis://127.0.0.1:1"


from app import orchestrator  # noqa: E402
from app.config import get_settings  # noqa: E402
from app.rag import knowledge_rag, memory_rag  # noqa: E402
from app.schemas import Actor, InputPayload, InvokeRequest, Options, Session  # noqa: E402


class _FakeToolExecutor:
    def __init__(self, *_a, **_kw):
        pass

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc):
        return False

    async def schemas(self):
        return []

    async def execute(self, name, args, *, call_id=None):
        return {"chatId": args.get("chat_id"), "messages": []}, 5


def _scope(session_id="s_kb", run_id="run_kb_0001"):
    """A synthetic, internally consistent grant: these tests have no Java authority."""
    from app.scope import AuthorizedScope, scope_hash
    data = dict(schemaVersion=1, grantId="g_kb", actorUserId=7, sessionId=session_id,
                runId=run_id, bindingVersion=1, authorizationVersion=1, sessionGeneration=1,
                chatIds=[], contactUserIds=[],
                timeRange=dict(fromInclusive=None, toExclusive=None, timeZone="Asia/Shanghai"))
    data["scopeKey"] = scope_hash(data)
    return AuthorizedScope.model_validate(data)


def _req(*, text="合同里的违约条款是什么", linked_kb_id=None):
    return InvokeRequest(
        traceId="tr_kb_int",
        actor=Actor(userId=7, username="alice"),
        session=Session(sessionId="s_kb", operationType="ASSISTANT_CHAT", linkedKbId=linked_kb_id),
        input=InputPayload(text=text),
        options=Options(),
        runId="run_kb_0001",
        scope=_scope(),
    )


@pytest.fixture(autouse=True)
def _patch_tools(monkeypatch):
    monkeypatch.setattr(orchestrator, "ToolExecutor", _FakeToolExecutor)
    # Accept exactly the synthetic scope the requests carry.
    async def _validate(self, scope, tool=None):
        from app.scope import ScopeDenied
        if scope is None:
            raise ScopeDenied()
        return scope
    monkeypatch.setattr(orchestrator.ScopeClient, "validate", _validate)


@pytest.fixture(autouse=True)
def _isolated_checkpoints(tmp_path, monkeypatch):
    # Every request here carries the same run id, and a run id is only usable once per store.
    monkeypatch.setattr(get_settings(), "checkpoint_path", str(tmp_path / "runs.sqlite"))


@pytest.fixture(autouse=True)
def _enable_rag(monkeypatch):
    s = get_settings()
    monkeypatch.setattr(s, "memory_rag_enabled", True)
    monkeypatch.setattr(s, "knowledge_rag_enabled", True)
    monkeypatch.setattr(s, "knowledge_rag_top_k", 3)


@pytest.fixture(autouse=True)
def _silence_memory_rag(monkeypatch):
    """We're testing Module B here; stub Module A so it neither writes nor
    retrieves. Saves us from having to seed ChromaDB for each test."""
    async def _empty_retrieve(*a, **kw):
        return []

    async def _empty_write(*a, **kw):
        return None

    monkeypatch.setattr(memory_rag, "retrieve", _empty_retrieve)
    monkeypatch.setattr(memory_rag, "write", _empty_write)


@pytest.fixture(autouse=True)
def _isolate_pending_writes():
    orchestrator._pending_rag_writes.clear()
    yield
    orchestrator._pending_rag_writes.clear()


async def test_kb_retrieve_called_with_kb_id_query_and_user_id(monkeypatch):
    from app import routes
    from app.schemas import KnowledgeQueryRequest, KnowledgeResult
    seen: dict = {}

    async def _fake_kb_retrieve(*, kb_id, query, user_id=None, provider=None, **kw):
        seen.update(kb_id=kb_id, query=query, user_id=user_id, provider=provider, **kw)
        return []

    monkeypatch.setattr(knowledge_rag, "retrieve", _fake_kb_retrieve)
    embedding = {"apiKey": "synthetic-account-embedding", "baseUrl": "https://embedding.invalid/v1"}
    # The dedicated production query entry owns retrieval, not chat preparation.
    query_result = await routes.knowledge_query(KnowledgeQueryRequest(
        kbId="kb_legal", query="违约条款", userId=7,
        embeddingModel="synthetic-embedding", activeDocIds=["doc_legal"]),
        ctx={"actorUserId": 7, "provider": embedding})
    assert seen == {"kb_id": "kb_legal", "query": "违约条款", "user_id": 7,
                    "provider": embedding, "embedding_model": "synthetic-embedding",
                    "active_doc_ids": ["doc_legal"], "top_k": 4}
    req = _req(text="违约条款", linked_kb_id="kb_legal")
    req.input.knowledgeResult = KnowledgeResult.model_validate(query_result.model_dump())
    response = await routes.invoke(req, ctx={"actorUserId": 7, "traceId": req.traceId})
    assert response.result.finishReason == "stop"
    assert query_result.status == "ready-empty"


async def test_kb_retrieve_skipped_when_linkedKbId_absent(monkeypatch):
    calls: list = []

    async def _spy_kb_retrieve(*a, **kw):
        calls.append(kw)
        return []

    monkeypatch.setattr(knowledge_rag, "retrieve", _spy_kb_retrieve)

    req = _req(linked_kb_id=None)
    events = [e async for e in orchestrator.run_agent(req)]

    assert calls == []
    assert any(e.name == "done" for e in events)


async def test_kb_retrieve_failure_degrades_silently(monkeypatch):
    from app.schemas import KnowledgeResult
    req = _req(linked_kb_id="kb_x")
    req.input.knowledgeResult = KnowledgeResult(status="failed")
    events = [e async for e in orchestrator.run_agent(req)]
    names = [e.name for e in events]
    assert "done" in names
    assert "__final__" in names
    stage = next(e.data for e in events if e.name == "stage" and e.data.get("phase") == "knowledge")
    assert stage["status"] == "error" and stage["retrievalStatus"] == "failed"
    assert stage["chunks"] is None


async def test_kb_rag_disabled_flag_short_circuits(monkeypatch):
    s = get_settings()
    monkeypatch.setattr(s, "knowledge_rag_enabled", False)

    calls: list = []

    async def _spy_kb_retrieve(*a, **kw):
        calls.append(kw)
        return []

    monkeypatch.setattr(knowledge_rag, "retrieve", _spy_kb_retrieve)

    events = [e async for e in orchestrator.run_agent(_req(linked_kb_id="kb_x"))]
    assert calls == []
    assert any(e.name == "done" for e in events)


async def test_kb_chunks_reach_the_prompt(monkeypatch):
    from app.schemas import KnowledgeResult
    seen = {}
    build = orchestrator.build_messages

    def capture(*args, **kwargs):
        seen["kb_context"] = kwargs["kb_context"]
        return build(*args, **kwargs)

    monkeypatch.setattr(orchestrator, "build_messages", capture)
    req = _req(linked_kb_id="kb_legal")
    req.input.knowledgeResult = KnowledgeResult(status="ready-hits", chunks=[{
        "text": "违约金不超过合同总额 20%", "score": 0.91,
        "metadata": {"fileName": "contract.pdf", "chunkIndex": 3, "docId": "doc_legal"}}])
    events = [e async for e in orchestrator.run_agent(req)]
    names = [e.name for e in events]
    assert "meta" in names and "done" in names and "__final__" in names
    assert "违约金不超过合同总额 20%" in seen["kb_context"]
    assert "contract.pdf#3" in seen["kb_context"]
    stage = next(e.data for e in events if e.name == "stage" and e.data.get("phase") == "knowledge")
    assert stage["retrievalStatus"] == "ready-hits" and stage["chunks"] == 1
