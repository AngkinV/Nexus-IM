package com.nexus.chat.service.agent;

import com.nexus.chat.model.agent.KnowledgeDocument;
import com.nexus.chat.model.agent.KnowledgeDocument.IngestionStatus;
import com.nexus.chat.repository.agent.KnowledgeBaseRepository;
import com.nexus.chat.repository.agent.KnowledgeDocumentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

/** Committed document intent is the queue, not the controller's best-effort async call.
 * Attempts are bounded even across process restarts. FAILED is an explicit manual-retry
 * state: never automatically dispatch a real provider failure. */
@Service
@RequiredArgsConstructor
public class KnowledgeIngestionWork {
    static final int MAX_ATTEMPTS = 3;
    private final KnowledgeDocumentRepository docs;
    private final KnowledgeBaseRepository bases;

    @Transactional
    public String claim(long owner, String kbId, String docId) {
        var kb = bases.findOwnedForUpdate(kbId, owner).orElse(null);
        var d = docs.findForUpdateByDocId(docId).orElse(null);
        if (d == null || !kbId.equals(d.getKbId()) || kb == null || kb.isDeleting()) return null;
        var now = LocalDateTime.now();
        boolean pending = d.getStatus() == IngestionStatus.PENDING;
        boolean expired = d.getStatus() == IngestionStatus.PROCESSING
                && (d.getIngestionDeadline() == null || !d.getIngestionDeadline().isAfter(now));
        if ((!pending && !expired) || (d.getIngestionRetryAt() != null && d.getIngestionRetryAt().isAfter(now))) return null;
        if (d.getIngestionAttempt() >= MAX_ATTEMPTS) {
            d.setStatus(IngestionStatus.FAILED);
            d.setIngestionToken(null);
            d.setErrorMessage("ingestion recovery exhausted; explicit retry required (provider may have completed)");
            docs.saveAndFlush(d);
            return null;
        }
        d.setIngestionAttempt(d.getIngestionAttempt() + 1);
        d.setIngestionToken(UUID.randomUUID().toString());
        d.setIngestionDeadline(now.plusMinutes(10));
        d.setIngestionRetryAt(null);
        d.setStatus(IngestionStatus.PROCESSING);
        d.setErrorMessage(null);
        docs.saveAndFlush(d);
        return d.getIngestionToken();
    }

    /** Explicit user-authorized retry, never used by the recovery scanner. A failed
     * source write (attempt=0) is not ingestible. Wait out the prior lease before reset. */
    @Transactional
    public void requestRetry(long owner, String kbId, String docId) {
        var kb = bases.findOwnedForUpdate(kbId, owner).filter(k -> !k.isDeleting()).orElseThrow(() ->
                new com.nexus.chat.exception.agent.AgentException(
                        com.nexus.chat.exception.agent.AgentErrorCode.AGENT_KB_40402, "knowledge base unavailable"));
        var d = docs.findForUpdateByDocId(docId).filter(doc -> kbId.equals(doc.getKbId())).orElseThrow(() ->
                new com.nexus.chat.exception.agent.AgentException(
                        com.nexus.chat.exception.agent.AgentErrorCode.AGENT_KB_DOC_40403, "document unavailable"));
        if (d.getStatus() != IngestionStatus.FAILED || d.getIngestionAttempt() == 0
                || (d.getIngestionDeadline() != null && d.getIngestionDeadline().isAfter(LocalDateTime.now())))
            throw new com.nexus.chat.exception.agent.AgentException(
                    com.nexus.chat.exception.agent.AgentErrorCode.AGENT_KB_VALIDATION_42201,
                    "retry requires failed ingestion and an expired prior lease");
        d.setIngestionAttempt(0);
        d.setIngestionToken(null);
        d.setIngestionDeadline(null);
        d.setIngestionRetryAt(LocalDateTime.now());
        d.setStatus(IngestionStatus.PENDING);
        d.setErrorMessage(null);
        docs.saveAndFlush(d);
    }

    /** Return false for revoked/expired claims; caller must recheck the tombstone and
     * clean vectors only for deletion, never erase a newer claim's vectors. */
    @Transactional
    public boolean finish(long owner, String kbId, String docId, String token,
                          Integer chunks, Integer dimension, String failure) {
        var kb = bases.findOwnedForUpdate(kbId, owner).orElse(null);
        var d = docs.findForUpdateByDocId(docId).orElse(null);
        if (d == null || !kbId.equals(d.getKbId()) || kb == null || kb.isDeleting()
                || d.getStatus() != IngestionStatus.PROCESSING || !Objects.equals(token, d.getIngestionToken())
                || token == null || d.getIngestionDeadline() == null
                || !d.getIngestionDeadline().isAfter(LocalDateTime.now())) return false;
        d.setIngestionToken(null);
        if (failure != null) {
            d.setStatus(IngestionStatus.FAILED);
            String reason = "explicit retry required: " + failure;
            d.setErrorMessage(reason.substring(0, Math.min(500, reason.length())));
            // Preserve attempt/deadline as diagnostic durable retry state, no automatic spend.
        } else {
            int produced = chunks == null ? 0 : chunks;
            kb.setChunkCount(Math.max(0, kb.getChunkCount() + produced - d.getChunkCount()));
            if (kb.getEmbeddingDimension() == null && dimension != null && dimension > 0)
                kb.setEmbeddingDimension(dimension);
            d.setChunkCount(produced);
            d.setStatus(IngestionStatus.READY);
            d.setErrorMessage(null);
            bases.saveAndFlush(kb);
        }
        docs.saveAndFlush(d);
        return true;
    }
}
