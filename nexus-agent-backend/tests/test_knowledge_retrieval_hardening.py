"""AI01–03 contracts; synthetic only. Not executed without a CPU window."""
from types import SimpleNamespace

import pytest

from app.rag import knowledge_rag as rag


@pytest.fixture
def settings(monkeypatch):
    value = SimpleNamespace(knowledge_rag_enabled=True, knowledge_rag_top_k=4)
    monkeypatch.setattr(rag, "get_settings", lambda: value)
    return value


async def test_account_embedding_and_read_only_collection(monkeypatch, settings):
    seen = {}
    monkeypatch.setattr(rag, "get_embeddings", lambda **kw: seen.update(kw) or object())
    monkeypatch.setattr(rag, "get_chroma_client", lambda: object())
    monkeypatch.setattr(rag, "Chroma", lambda **kw: seen.update(kw) or object())
    rag._build_store("kb_one", {"apiKey": "synthetic", "baseUrl": "https://embedding.invalid/v1"}, "kb-model")
    assert seen["api_key"] == "synthetic"
    assert seen["base_url"] == "https://embedding.invalid/v1"
    assert seen["model"] == "kb-model"
    assert seen["collection_name"] == rag.knowledge_collection_for("kb_one")
    assert seen["create_collection_if_not_exists"] is False


@pytest.mark.parametrize("status", ["disabled", "unconfigured", "failed"])
async def test_errors_are_not_empty_hits(monkeypatch, settings, status):
    if status == "disabled":
        settings.knowledge_rag_enabled = False
    def store(*args):
        raise RuntimeError("synthetic upstream failure")
    monkeypatch.setattr(rag, "_build_store", store)
    provider = None if status == "unconfigured" else {"apiKey": "synthetic", "baseUrl": "https://embedding.invalid"}
    with pytest.raises(rag.KnowledgeRetrievalError) as caught:
        await rag.retrieve("kb", "query", user_id=1, provider=provider, embedding_model="model", active_doc_ids=["live"])
    assert caught.value.status == status


async def test_deleted_chunks_excluded_in_store_filter(monkeypatch, settings):
    seen = {}
    class Store:
        def similarity_search_with_score(self, query, **kw):
            seen.update(kw)
            return []
    monkeypatch.setattr(rag, "_build_store", lambda *args: Store())
    result = await rag.retrieve("kb", "query", user_id=1, embedding_model="model",
                               provider={"apiKey": "synthetic", "baseUrl": "https://embedding.invalid"},
                               active_doc_ids=["live"])
    assert result == []
    assert seen["filter"] == {"$and": [{"kbId": "kb"}, {"userId": 1}, {"docId": {"$in": ["live"]}}]}


async def test_no_active_documents_never_opens_store(monkeypatch, settings):
    def forbidden(*args):
        pytest.fail("no active documents must not open a collection")
    monkeypatch.setattr(rag, "_build_store", forbidden)
    assert await rag.retrieve("kb", "query", user_id=1, embedding_model="model",
                              provider={"apiKey": "synthetic", "baseUrl": "https://embedding.invalid"}, active_doc_ids=[]) == []
