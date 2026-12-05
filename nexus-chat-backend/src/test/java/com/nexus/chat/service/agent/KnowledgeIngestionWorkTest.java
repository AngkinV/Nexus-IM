package com.nexus.chat.service.agent;

import com.nexus.chat.model.agent.*;
import com.nexus.chat.repository.agent.*;
import org.junit.jupiter.api.Test;
import java.time.LocalDateTime;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Synthetic fixtures; execution evidence is recorded separately. No real provider, filesystem or database. */
class KnowledgeIngestionWorkTest {
    static final String KB = "kb_0123456789abcdef", DOC = "doc_0123456789abcdef";
    final KnowledgeDocumentRepository docs = mock(KnowledgeDocumentRepository.class);
    final KnowledgeBaseRepository bases = mock(KnowledgeBaseRepository.class);
    final KnowledgeIngestionWork work = new KnowledgeIngestionWork(docs, bases);
    final KnowledgeDocument d = new KnowledgeDocument();
    final KnowledgeBase b = new KnowledgeBase();
    KnowledgeIngestionWorkTest() {
        d.setKbId(KB); d.setDocId(DOC);
        b.setKbId(KB); b.setUserId(7L);
        when(docs.findForUpdateByDocId(DOC)).thenReturn(Optional.of(d));
        when(docs.findByDocId(DOC)).thenReturn(Optional.of(d));
        when(bases.findOwnedForUpdate(KB, 7L)).thenReturn(Optional.of(b));
        when(bases.findByKbIdAndUserId(KB, 7L)).thenReturn(Optional.of(b));
        when(bases.findByKbId(KB)).thenReturn(Optional.of(b));
    }
    @Test void pendingRecoveryAfterCrashBeforeScheduleUsesOwnerAndRealEmbeddingSpace() {
        // Represents the committed written() row; no controller dispatch ever happened.
        d.setFilePath("uploads/agent-kb/" + KB + "/" + DOC + ".txt"); d.setFileType("txt");
        b.setEmbeddingCredentialId(42L); b.setEmbeddingModel("owner-model");
        var gateway = mock(KnowledgeGatewayService.class);
        var response = new KnowledgeGatewayService.IngestResponse();
        response.setChunkCount(2); response.setEmbeddingDimension(128);
        when(gateway.ingest(eq(7L), any())).thenReturn(response);
        when(docs.findRecoverable(any(), any())).thenReturn(List.of(d));
        var scheduler = new KnowledgeIngestionScheduler(gateway, mock(KnowledgeBaseService.class), bases, docs,
                work, mock(KnowledgeSourceLifecycle.class));
        scheduler.recoverIngestion();
        verify(gateway).ingest(eq(7L), argThat(req -> req.getUserId().equals(7L)
                && req.getEmbeddingCredentialId().equals(42L) && req.getEmbeddingModel().equals("owner-model")));
        assertEquals(KnowledgeDocument.IngestionStatus.READY, d.getStatus());
        assertEquals(2, b.getChunkCount());
        assertEquals(1, d.getIngestionAttempt());
    }
    @Test void duplicatePendingDispatchAndForeignOwnerCannotSpend() {
        assertNotNull(work.claim(7, KB, DOC));
        assertNull(work.claim(7, KB, DOC));
        assertNull(work.claim(8, KB, DOC));
        assertNull(work.claim(7, "other", DOC));
        assertEquals(1, d.getIngestionAttempt());
    }
    @Test void staleProcessingReclaimsAndOldLeaseCannotPublish() {
        String old = work.claim(7, KB, DOC);
        d.setIngestionDeadline(LocalDateTime.now().minusSeconds(1));
        String fresh = work.claim(7, KB, DOC);
        assertNotEquals(old, fresh);
        assertFalse(work.finish(7, KB, DOC, old, 99, 999, null));
        assertEquals(0, b.getChunkCount());
        assertTrue(work.finish(7, KB, DOC, fresh, 3, 128, null));
        assertEquals(3, b.getChunkCount());
    }
    @Test void exhaustedRecoveryAndProviderFailureNeverRetryForever() {
        for (int i = 0; i < 3; i++) {
            assertNotNull(work.claim(7, KB, DOC));
            d.setIngestionDeadline(LocalDateTime.now().minusSeconds(1));
        }
        assertNull(work.claim(7, KB, DOC));
        assertEquals(KnowledgeDocument.IngestionStatus.FAILED, d.getStatus());
        assertNull(work.claim(7, KB, DOC));
        d.setStatus(KnowledgeDocument.IngestionStatus.PENDING); d.setIngestionAttempt(0);
        String token = work.claim(7, KB, DOC);
        assertTrue(work.finish(7, KB, DOC, token, null, null, "provider rejected"));
        assertNull(work.claim(7, KB, DOC));
        assertTrue(d.getErrorMessage().contains("explicit retry required"));
    }
    @Test void explicitRetryWaitsForOldLeaseAndCommitsRecoverableIntent() {
        String token = work.claim(7, KB, DOC);
        work.finish(7, KB, DOC, token, null, null, "provider rejected");
        assertThrows(com.nexus.chat.exception.agent.AgentException.class, () -> work.requestRetry(7, KB, DOC));
        d.setIngestionDeadline(LocalDateTime.now().minusSeconds(1));
        work.requestRetry(7, KB, DOC);
        assertEquals(KnowledgeDocument.IngestionStatus.PENDING, d.getStatus());
        assertEquals(0, d.getIngestionAttempt());
        assertNotNull(d.getIngestionRetryAt());
        assertNotNull(work.claim(7, KB, DOC));
        assertFalse(work.finish(7, KB, DOC, token, 50, 128, null));
    }
    @Test void repositoryAdmissionIsActualNonTombstoneQuery() {
        // The admission count is now a typed derived query, not an annotation
        // string. Exercise its real default-method delegation and both scopes.
        // The isolated repository regression also runs this against H2 rows.
        doCallRealMethod().when(docs).countActiveByKbId(anyString());
        when(docs.countByKbIdAndStatusNot(KB, KnowledgeDocument.IngestionStatus.DELETING)).thenReturn(2L);
        when(docs.countByKbIdAndStatusNot("other-kb", KnowledgeDocument.IngestionStatus.DELETING)).thenReturn(7L);
        assertEquals(2L, docs.countActiveByKbId(KB));
        assertEquals(7L, docs.countActiveByKbId("other-kb"));
        verify(docs).countByKbIdAndStatusNot(KB, KnowledgeDocument.IngestionStatus.DELETING);
        verify(docs).countByKbIdAndStatusNot("other-kb", KnowledgeDocument.IngestionStatus.DELETING);
        verify(docs, never()).countByKbId(anyString());
        verify(docs, never()).countByKbIdAndStatus(anyString(), any());
    }
    @Test void legacyProcessingWithoutDeadlineIsRecoverable() {
        d.setStatus(KnowledgeDocument.IngestionStatus.PROCESSING);
        assertNotNull(work.claim(7, KB, DOC));
        assertNotNull(d.getIngestionDeadline());
    }
    @Test void expiredWriterCannotPublishEvenBeforeReclaim() {
        String token = work.claim(7, KB, DOC);
        d.setIngestionDeadline(LocalDateTime.now().minusSeconds(1));
        assertFalse(work.finish(7, KB, DOC, token, 8, 128, null));
        assertEquals(KnowledgeDocument.IngestionStatus.PROCESSING, d.getStatus());
        assertEquals(0, b.getChunkCount());
    }
    @Test void lateReadyRechecksTombstoneAndDeletesVectorsImmediately() {
        d.setFilePath("uploads/agent-kb/" + KB + "/" + DOC + ".txt");
        var gateway = mock(KnowledgeGatewayService.class);
        var service = mock(KnowledgeBaseService.class);
        when(gateway.ingest(eq(7L), any())).thenAnswer(i -> {
            d.setStatus(KnowledgeDocument.IngestionStatus.DELETING);
            var response = new KnowledgeGatewayService.IngestResponse();
            response.setChunkCount(5); return response;
        });
        var scheduler = new KnowledgeIngestionScheduler(gateway, service, bases, docs, work,
                mock(KnowledgeSourceLifecycle.class));
        scheduler.scheduleIngestion(7L, KB, DOC);
        verify(gateway).delete(eq(7L), argThat(req -> KB.equals(req.getKbId()) && DOC.equals(req.getDocId())));
        verify(service).recordVectorCleanup(DOC, true);
        assertEquals(KnowledgeDocument.IngestionStatus.DELETING, d.getStatus());
        assertEquals(0, b.getChunkCount());
    }
    @Test void tombstoneAndBaseRevocationFenceLateReady() {
        String token = work.claim(7, KB, DOC);
        d.setStatus(KnowledgeDocument.IngestionStatus.DELETING);
        assertFalse(work.finish(7, KB, DOC, token, 9, 128, null));
        assertEquals(KnowledgeDocument.IngestionStatus.DELETING, d.getStatus());
        d.setStatus(KnowledgeDocument.IngestionStatus.PROCESSING); b.setDeleting(true);
        assertFalse(work.finish(7, KB, DOC, token, 9, 128, null));
        assertEquals(0, b.getChunkCount());
    }
}
