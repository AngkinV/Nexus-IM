"""Read-only KB retrieval using the KB's account embedding configuration."""
from __future__ import annotations

import asyncio
import logging
from typing import Optional, Tuple

from langchain_chroma import Chroma
from langchain_core.documents import Document

from ..config import get_settings
from .embeddings import get_embeddings
from .vectorstore import get_chroma_client, knowledge_collection_for

log = logging.getLogger(__name__)


class KnowledgeRetrievalError(RuntimeError):
    def __init__(self, status: str):
        super().__init__(status)
        self.status = status


def _build_store(kb_id: str, provider: Optional[dict] = None,
                 embedding_model: Optional[str] = None) -> Optional[Chroma]:
    # Never use chat credentials or silently fall back to server defaults.
    if not provider or not provider.get("apiKey") or not provider.get("baseUrl") or not embedding_model:
        return None
    embedder = get_embeddings(api_key=provider["apiKey"],
                              base_url=provider["baseUrl"], model=embedding_model)
    if embedder is None:
        return None
    return Chroma(client=get_chroma_client(),
                  collection_name=knowledge_collection_for(kb_id),
                  embedding_function=embedder, create_collection_if_not_exists=False)


async def retrieve(kb_id: str, query: str, top_k: Optional[int] = None, *,
                   user_id: Optional[int] = None,
                   embedding_model: Optional[str] = None,
                   provider: Optional[dict] = None,
                   active_doc_ids: Optional[list[str]] = None) -> list[Tuple[Document, float]]:
    settings = get_settings()
    if not settings.knowledge_rag_enabled:
        raise KnowledgeRetrievalError("disabled")
    if not kb_id or user_id is None or active_doc_ids is None:
        raise KnowledgeRetrievalError("unconfigured")
    if not provider or not provider.get("apiKey") or not provider.get("baseUrl") or not embedding_model:
        raise KnowledgeRetrievalError("unconfigured")
    if not query or not query.strip() or not active_doc_ids:
        return []
    where = {"$and": [{"kbId": str(kb_id)}, {"userId": int(user_id)},
                       {"docId": {"$in": list(active_doc_ids)}}]}
    try:
        store = _build_store(kb_id, provider, embedding_model)
        if store is None:
            raise KnowledgeRetrievalError("unconfigured")
        return await asyncio.to_thread(store.similarity_search_with_score,
                                       query, k=top_k if top_k is not None else settings.knowledge_rag_top_k,
                                       filter=where)
    except KnowledgeRetrievalError:
        raise
    except Exception as exc:
        log.warning("knowledge retrieval failed for kb_id=%s", kb_id)
        raise KnowledgeRetrievalError("failed") from exc
