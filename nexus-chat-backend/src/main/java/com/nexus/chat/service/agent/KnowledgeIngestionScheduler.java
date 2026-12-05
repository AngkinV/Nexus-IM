package com.nexus.chat.service.agent;

import com.nexus.chat.model.agent.KnowledgeBase;
import com.nexus.chat.model.agent.KnowledgeDocument;
import com.nexus.chat.repository.agent.KnowledgeBaseRepository;
import com.nexus.chat.repository.agent.KnowledgeDocumentRepository;
import com.nexus.chat.service.agent.KnowledgeGatewayService.DeleteRequest;
import com.nexus.chat.service.agent.KnowledgeGatewayService.IngestRequest;
import com.nexus.chat.service.agent.KnowledgeGatewayService.IngestResponse;
import com.nexus.chat.service.agent.KnowledgeGatewayService.KnowledgeGatewayException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Optional;

/**
 * Async bridge between the synchronous Java upload/delete CRUD and the
 * Python {@code /v1/knowledge/*} routes.
 *
 * <p>Why async: ingesting a 50 MB PDF can take 10-60 s (page extraction +
 * embedding). The user-visible upload endpoint must return promptly with
 * status=PENDING so the frontend can render the row and start polling
 * {@code GET .../documents/{docId}/status}. This scheduler runs the actual
 * Python call in another thread and flips the row to READY/FAILED via
 * {@link KnowledgeIngestionWork} using committed owner-scoped lease tokens.
 *
 * <p>Why call the scheduler from the controller (not from
 * {@link KnowledgeBaseService}): the upload service method is
 * {@code @Transactional}; the row is only visible to other threads
 * <i>after commit</i>. Calling the scheduler from the controller, after
 * the service method has returned, sidesteps the
 * "@Async sees uncommitted state" trap without registering a
 * TransactionSynchronization callback inside the service.
 *
 * <p>Status writes go through the injected {@link KnowledgeBaseService}
 * proxy so {@code @Transactional} actually kicks in — calling
 * {@code this.markXxx()} directly would bypass the AOP advice.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeIngestionScheduler {

    private final KnowledgeGatewayService gateway;
    private final KnowledgeBaseService kbService;
    private final KnowledgeBaseRepository kbRepo;
    private final KnowledgeDocumentRepository docRepo;
    private final KnowledgeIngestionWork ingestionWork;
    private final KnowledgeSourceLifecycle sourceLifecycle;

    public void requestRetry(Long userId, String kbId, String docId) {
        ingestionWork.requestRetry(userId, kbId, docId);
    }

    @Async
    public void scheduleIngestion(Long userId, String kbId, String docId) {
        // Claim commits before any real provider call; all dispatch paths use the same owner fence.
        String token = ingestionWork.claim(userId, kbId, docId);
        if (token == null) return;
        KnowledgeDocument doc = docRepo.findByDocId(docId).orElseThrow();
        KnowledgeBase kb = kbRepo.findByKbIdAndUserId(kbId, userId).orElseThrow();

        IngestRequest req = IngestRequest.builder()
                .kbId(kbId)
                .docId(docId)
                .filePath(toAbsolute(doc.getFilePath()))
                .fileType(doc.getFileType())
                .fileName(doc.getFileName())
                .userId(userId)
                .chunkSize(kb.getChunkSize())
                .chunkOverlap(kb.getChunkOverlap())
                .embeddingModel(kb.getEmbeddingModel())
                .embeddingCredentialId(kb.getEmbeddingCredentialId())
                .build();

        try {
            IngestResponse resp = gateway.ingest(userId, req);
            int produced = resp.getChunkCount() == null ? 0 : resp.getChunkCount();
            ingestionWork.finish(userId, kbId, docId, token, produced, resp.getEmbeddingDimension(), null);
            // Immediate late-writer deletion check, in addition to durable tombstone sweeps.
            if (docRepo.findByDocId(docId).map(d -> d.getStatus() == KnowledgeDocument.IngestionStatus.DELETING).orElse(false)
                    || kbRepo.findByKbIdAndUserId(kbId, userId).map(KnowledgeBase::isDeleting).orElse(false))
                scheduleDeletion(userId, kbId, docId);
            log.info("ingestion done: kb={}, doc={}, chunks={}, dim={}",
                    kbId, docId, produced, resp.getEmbeddingDimension());
        } catch (KnowledgeGatewayException ex) {
            log.warn("ingestion failed via python: kb={}, doc={}, err={}", kbId, docId, ex.getMessage());
            ingestionWork.finish(userId, kbId, docId, token, null, null, ex.getMessage() == null ? "gateway failure" : ex.getMessage());
        } catch (Exception ex) {
            log.error("ingestion failed unexpectedly: kb={}, doc={}", kbId, docId, ex);
            ingestionWork.finish(userId, kbId, docId, token, null, null,
                    "internal error: " + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
        }
    }

    /** Bounded scan also works after crash-before-controller-dispatch. Self invocation is
     * intentionally synchronous here: at most one recovery provider call at a time per node. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${agent.knowledge.ingestion-recovery-ms:60000}")
    public void recoverIngestion() {
        for (var doc : docRepo.findRecoverable(java.time.LocalDateTime.now(),
                org.springframework.data.domain.PageRequest.of(0, 50))) {
            kbRepo.findByKbId(doc.getKbId()).ifPresent(kb -> {
                try { scheduleIngestion(kb.getUserId(), doc.getKbId(), doc.getDocId()); }
                catch (Exception ex) { log.warn("durable ingestion recovery postponed: {}", doc.getDocId(), ex); }
            });
        }
    }

    /** Tombstones remain authoritative even if cleanup fails or an in-flight writer finishes later. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${agent.knowledge.cleanup-retry-ms:60000}")
    public void retryDocumentCleanup() {
        for (var row : sourceLifecycle.pendingWrites()) {
            try {
                kbService.recoverPendingSource(((Number) row.get("owner_id")).longValue(),
                        row.get("kb_id").toString(), row.get("doc_id").toString());
            } catch (Exception ex) { log.warn("source recovery postponed: {}", row.get("doc_id"), ex); }
        }
        for (var doc : docRepo.findTop50ByStatusOrderByUpdatedAtAsc(KnowledgeDocument.IngestionStatus.DELETING)) {
            kbRepo.findByKbId(doc.getKbId()).ifPresent(kb -> {
                try { kbService.retrySourceCleanup(kb.getUserId(), doc.getKbId(), doc.getDocId()); }
                catch (Exception ex) { log.warn("source cleanup retry failed: {}", doc.getDocId(), ex); }
                // Independent channel: a Java source failure must not suppress Python cleanup.
                scheduleDeletion(kb.getUserId(), doc.getKbId(), doc.getDocId());
            });
        }
        for (var kb : kbRepo.findTop50ByDeletingTrueOrderByUpdatedAtAsc()) {
            try { kbService.delete(kb.getUserId(), kb.getKbId()); }
            catch (Exception ex) { log.warn("KB source cleanup retry failed: {}", kb.getKbId(), ex); }
            scheduleDeletion(kb.getUserId(), kb.getKbId(), null);
        }
    }

    @Async
    public void scheduleDeletion(Long userId, String kbId, String docId) {
        DeleteRequest req = DeleteRequest.builder().kbId(kbId).docId(docId).build();
        try {
            gateway.delete(userId, req);
            if (docId != null) kbService.recordVectorCleanup(docId, true);
            else kbService.recordBaseVectorCleanup(userId, kbId, true);
        } catch (KnowledgeGatewayException ex) {
            if (docId != null) kbService.recordVectorCleanup(docId, false);
            else kbService.recordBaseVectorCleanup(userId, kbId, false);
            log.warn("vector cleanup failed: kb={}, doc={}, err={}", kbId, docId, ex.getMessage());
        } catch (Exception ex) {
            if (docId != null) kbService.recordVectorCleanup(docId, false);
            else kbService.recordBaseVectorCleanup(userId, kbId, false);
            log.error("vector cleanup failed unexpectedly: kb={}, doc={}", kbId, docId, ex);
        }
    }

    private static String toAbsolute(String filePath) {
        if (filePath == null || filePath.isBlank()) return filePath;
        Path p = Paths.get(filePath);
        return p.isAbsolute() ? p.toString() : p.toAbsolutePath().toString();
    }
}
