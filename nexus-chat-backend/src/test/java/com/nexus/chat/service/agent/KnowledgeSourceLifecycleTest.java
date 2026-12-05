package com.nexus.chat.service.agent;

import com.nexus.chat.model.agent.*;
import com.nexus.chat.repository.agent.*;
import com.nexus.chat.service.PublicQuotaLedger;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Synthetic JDBC/transaction annotation contracts. Written, NOT EXECUTED. */
class KnowledgeSourceLifecycleTest {
    static final String KB = "kb_0123456789abcdef", DOC = "doc_0123456789abcdef";
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PublicQuotaLedger quota = mock(PublicQuotaLedger.class);
    private final KnowledgeDocumentRepository docs = mock(KnowledgeDocumentRepository.class);
    private final KnowledgeBaseRepository bases = mock(KnowledgeBaseRepository.class);
    private final KnowledgeSourceLifecycle lifecycle = new KnowledgeSourceLifecycle(jdbc, quota, docs, bases);
    private KnowledgeDocument source() {
        var d = new KnowledgeDocument();
        d.setKbId(KB); d.setDocId(DOC); d.setFilePath("uploads/agent-kb/" + KB + "/" + DOC + ".txt");
        d.setFileName("sample.txt"); d.setFileSize(3L); d.setFileType("txt");
        return d;
    }
    private void base() {
        var b = new KnowledgeBase(); b.setKbId(KB); b.setUserId(7L);
        when(bases.findOwnedForUpdate(KB, 7L)).thenReturn(Optional.of(b));
        when(docs.countActiveByKbId(KB)).thenReturn(0L);
    }
    private void lease(String state, String reservation) {
        Map<String,Object> row = new HashMap<>();
        row.put("doc_id", DOC); row.put("owner_id", 7L);
        row.put("kb_id", KB); row.put("root_alias", "agent-kb");
        row.put("target_relative", KB + "/" + DOC + ".txt");
        row.put("state", state); row.put("reservation_id", reservation);
        when(jdbc.queryForList("SELECT * FROM kb_source_journal WHERE doc_id=? AND owner_id=? FOR UPDATE", DOC, 7L)).thenReturn(List.of(row));
    }
    @Test void admissionUsesSharedBaselineAndBindsOnlyItsOwnerSource() throws Exception {
        base();
        var baseline = mock(com.nexus.chat.service.PublicStorageBaseline.class);
        when(baseline.measure()).thenReturn(73L);
        ReflectionTestUtils.setField(lifecycle, "storageBaseline", baseline);
        ReflectionTestUtils.setField(lifecycle, "enabled", true);
        ReflectionTestUtils.setField(lifecycle, "storageCap", 100L);
        ReflectionTestUtils.setField(lifecycle, "dailyCap", 50L);
        when(quota.reserveKnowledgeSource(7L, 3L, 73L, 100L, 50L)).thenReturn("source-lease");
        lifecycle.begin(7, source());
        var order = inOrder(baseline, quota, jdbc);
        order.verify(baseline).measure();
        order.verify(quota).reserveKnowledgeSource(7L, 3L, 73L, 100L, 50L);
        order.verify(quota).bindResource("source-lease", "kb-source:7:" + DOC);
        order.verify(jdbc).update("INSERT INTO kb_source_journal (doc_id,kb_id,owner_id,root_alias,target_relative,reservation_id,state) VALUES (?,?,?,'agent-kb',?,?,'writing')",
                DOC, KB, 7L, KB + "/" + DOC + ".txt", "source-lease");
    }

    @Test void quotaOffCommitsLogicalOwnerJournalWithoutAnyQuotaCall() {
        base(); var d = source(); lifecycle.begin(7, d);
        verify(jdbc).update("INSERT INTO kb_source_journal (doc_id,kb_id,owner_id,root_alias,target_relative,reservation_id,state) VALUES (?,?,?,'agent-kb',?,?,'writing')",
                DOC, KB, 7L, KB + "/" + DOC + ".txt", null);
        assertEquals(KnowledgeDocument.IngestionStatus.FAILED, d.getStatus());
        lease("writing", null);
        when(docs.findForUpdateByDocId(DOC)).thenReturn(Optional.of(d));
        lifecycle.written(7, d, 3);
        // A crash now, before controller dispatch, leaves a durable eligible PENDING row.
        assertEquals(KnowledgeDocument.IngestionStatus.PENDING, d.getStatus());
        assertNotNull(d.getIngestionRetryAt());
        assertEquals(0, d.getIngestionAttempt());
        lease("retained", null);
        lifecycle.absent(7, d);
        verifyNoInteractions(quota);
        assertTrue(mockingDetails(jdbc).getInvocations().stream().noneMatch(i ->
                i.getArguments().length > 0 && i.getArguments()[0] instanceof String sql && sql.contains("public_")));
    }
    @Test void deletedSourceReleasesOnlyItsExactBoundReservationNeverBaselineOrVectors() {
        ReflectionTestUtils.setField(lifecycle, "enabled", true);
        lease("retained", "reservation-A");
        lifecycle.absent(7, source());
        verify(quota).releaseConfirmedAbsent("reservation-A");
        verifyNoMoreInteractions(quota);
        verify(jdbc).update("UPDATE kb_source_journal SET state='absent' WHERE doc_id=?", DOC);
    }
    @Test void legacySourceAbsenceCannotReleaseUnrelatedQuota() {
        ReflectionTestUtils.setField(lifecycle, "enabled", true);
        lifecycle.absent(7, source());
        verifyNoInteractions(quota);
    }
    @Test void mismatchedMappingRejectsReceiptAndKeepsReservation() {
        ReflectionTestUtils.setField(lifecycle, "enabled", true);
        lease("retained", "reservation-A");
        var d = source(); d.setFilePath("uploads/agent-kb/" + KB + "/other.txt");
        assertThrows(IllegalArgumentException.class, () -> lifecycle.absent(7, d));
        verifyNoInteractions(quota);
    }
    @Test void shortReceiptDoesNotSettleOrMakePending() {
        lease("writing", "reservation-A");
        assertThrows(IllegalStateException.class, () -> lifecycle.written(7, source(), 2));
        verifyNoInteractions(quota); verifyNoInteractions(docs);
    }
    @Test void sourceAndVectorFailuresRemainIndependent() {
        var d = source(); d.setStatus(KnowledgeDocument.IngestionStatus.DELETING);
        d.setVectorCleanupStatus("confirmed");
        when(docs.findForUpdateByDocId(DOC)).thenReturn(Optional.of(d));
        lifecycle.sourceReceipt(DOC, "failed; retry pending");
        assertEquals("confirmed", d.getVectorCleanupStatus());
        assertTrue(d.getErrorMessage().contains("source=failed"));
        assertEquals(KnowledgeDocument.IngestionStatus.DELETING, d.getStatus());
        assertEquals(source().getFilePath(), d.getFilePath());
    }
    @Test void admissionWriteReceiptAndRevocationHaveIndependentTransactionBoundaries() throws Exception {
        assertEquals(Propagation.REQUIRES_NEW, KnowledgeSourceLifecycle.class.getMethod("begin", long.class, KnowledgeDocument.class).getAnnotation(Transactional.class).propagation());
        assertEquals(Propagation.REQUIRES_NEW, KnowledgeSourceLifecycle.class.getMethod("written", long.class, KnowledgeDocument.class, long.class).getAnnotation(Transactional.class).propagation());
        assertEquals(Propagation.REQUIRES_NEW, KnowledgeSourceLifecycle.class.getMethod("absent", long.class, KnowledgeDocument.class).getAnnotation(Transactional.class).propagation());
        assertEquals(Propagation.REQUIRES_NEW, KnowledgeSourceLifecycle.class.getMethod("revoke", long.class, String.class, String.class).getAnnotation(Transactional.class).propagation());
    }
}
