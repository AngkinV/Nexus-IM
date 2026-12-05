package com.nexus.chat.service.agent;

import com.nexus.chat.model.agent.*;
import com.nexus.chat.repository.agent.*;
import com.nexus.chat.storage.UploadMutex;
import com.nexus.chat.exception.agent.AgentException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Synthetic filesystem faults and adapter contracts; no real library touched. NOT EXECUTED. */
class KnowledgeBaseSourceQuotaTest {
    private final String kbId = "kb_0123456789abcdef", docId = "doc_0123456789abcdef";
    private final KnowledgeBaseRepository bases = mock(KnowledgeBaseRepository.class);
    private final KnowledgeDocumentRepository docs = mock(KnowledgeDocumentRepository.class);
    private final KnowledgeSourceLifecycle lifecycle = mock(KnowledgeSourceLifecycle.class);
    private final KnowledgeBaseService service = new KnowledgeBaseService(bases, docs, mock(AgentProviderService.class), lifecycle);
    private KnowledgeDocument setup() {
        var kb = new KnowledgeBase(); kb.setKbId(kbId); kb.setUserId(7L);
        var doc = new KnowledgeDocument(); doc.setKbId(kbId); doc.setDocId(docId);
        doc.setFilePath("uploads/agent-kb/" + kbId + "/" + docId + ".txt");
        doc.setFileSize(3L); doc.setFileType("txt"); doc.setFileName("source.txt");
        doc.setStatus(KnowledgeDocument.IngestionStatus.DELETING);
        when(bases.findByKbIdAndUserId(kbId, 7L)).thenReturn(Optional.of(kb));
        when(docs.findByKbIdAndDocId(kbId, docId)).thenReturn(Optional.of(doc));
        when(docs.findByKbIdOrderByCreatedAtDesc(kbId)).thenReturn(List.of(doc));
        when(lifecycle.revoke(7, kbId, docId)).thenReturn(doc);
        return doc;
    }
    @Test void sourceDeleteFailureKeepsPathAndTombstoneWithoutRelease() throws Exception {
        var doc = setup();
        try (var mutex = mockStatic(UploadMutex.class); var files = mockStatic(Files.class)) {
            mutex.when(() -> UploadMutex.acquire(any(Path.class), anyString())).thenReturn(mock(UploadMutex.class));
            files.when(() -> Files.deleteIfExists(any(Path.class))).thenThrow(new IOException("synthetic denied"));
            assertThrows(AgentException.class, () -> service.deleteDocument(7L, kbId, docId));
            verify(lifecycle, never()).absent(anyLong(), any());
            verify(lifecycle).sourceReceipt(docId, "failed; retry pending");
            assertEquals(KnowledgeDocument.IngestionStatus.DELETING, doc.getStatus());
            assertTrue(doc.getFilePath().endsWith(docId + ".txt"));
        }
    }
    @Test void absenceUncertaintyDoesNotReleaseButConfirmedRestartRetryDoes() throws Exception {
        var doc = setup();
        try (var mutex = mockStatic(UploadMutex.class); var files = mockStatic(Files.class)) {
            mutex.when(() -> UploadMutex.acquire(any(Path.class), anyString())).thenReturn(mock(UploadMutex.class));
            assertThrows(AgentException.class, () -> service.deleteDocument(7L, kbId, docId));
            verify(lifecycle, never()).absent(anyLong(), any());
            files.when(() -> Files.notExists(any(Path.class), eq(LinkOption.NOFOLLOW_LINKS))).thenReturn(true);
            service.retrySourceCleanup(7L, kbId, docId);
            verify(lifecycle).absent(7, doc);
            verify(lifecycle).sourceReceipt(docId, "absent (Java source only)");
        }
    }
    @Test void wholeBaseFailureNeverDeletesMetadataAndRecordsSourceFailure() throws Exception {
        setup();
        try (var mutex = mockStatic(UploadMutex.class); var files = mockStatic(Files.class)) {
            mutex.when(() -> UploadMutex.acquire(any(Path.class), anyString())).thenReturn(mock(UploadMutex.class));
            files.when(() -> Files.deleteIfExists(any(Path.class))).thenThrow(new IOException("synthetic denied"));
            assertThrows(AgentException.class, () -> service.delete(7L, kbId));
            verify(lifecycle).revokeBase(7, kbId);
            verify(lifecycle).baseReceipt(7, kbId, false, false);
            verify(bases, never()).delete(any());
            verify(docs, never()).deleteAllByKbId(anyString());
        }
    }
    @Test void stalePendingScanCannotDeleteACompletedSource() throws Exception {
        setup(); when(lifecycle.writing(7, docId)).thenReturn(false);
        try (var mutex = mockStatic(UploadMutex.class)) {
            mutex.when(() -> UploadMutex.acquire(any(Path.class), anyString())).thenReturn(mock(UploadMutex.class));
            service.recoverPendingSource(7L, kbId, docId);
            verify(lifecycle, never()).revoke(anyLong(), anyString(), anyString());
            verify(lifecycle, never()).absent(anyLong(), any());
        }
    }
    @Test void admissionFailurePreventsPayloadOpen() throws Exception {
        setup(); doThrow(new IllegalStateException("synthetic admission rejection")).when(lifecycle).begin(eq(7L), any());
        try (var mutex = mockStatic(UploadMutex.class); var files = mockStatic(Files.class)) {
            mutex.when(() -> UploadMutex.acquire(any(Path.class), anyString())).thenReturn(mock(UploadMutex.class));
            assertThrows(IllegalStateException.class, () -> service.uploadDocument(7L, kbId,
                    new MockMultipartFile("file", "source.txt", "text/plain", new byte[]{1,2,3})));
            files.verifyNoInteractions();
        }
    }
    @Test void createNewCollisionOccursOnlyAfterDurableAdmissionAndNeverUnlinksExistingSource() throws Exception {
        setup(); var admitted = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(i -> { admitted.set(true); return null; }).when(lifecycle).begin(eq(7L), any());
        try (var mutex = mockStatic(UploadMutex.class); var files = mockStatic(Files.class)) {
            mutex.when(() -> UploadMutex.acquire(any(Path.class), anyString())).thenReturn(mock(UploadMutex.class));
            files.when(() -> Files.newOutputStream(any(Path.class), eq(StandardOpenOption.CREATE_NEW), eq(StandardOpenOption.WRITE)))
                    .thenAnswer(i -> { assertTrue(admitted.get()); throw new FileAlreadyExistsException("synthetic collision"); });
            assertThrows(AgentException.class, () -> service.uploadDocument(7L, kbId,
                    new MockMultipartFile("file", "source.txt", "text/plain", new byte[]{1,2,3})));
            verify(lifecycle, never()).absent(anyLong(), any());
            files.verify(() -> Files.deleteIfExists(any(Path.class)), never());
            verify(lifecycle).revoke(eq(7L), eq(kbId), anyString());
        }
    }

    @Test void deleted200TombstonesAllowNewUploadBut200ActiveRowsReject() throws Exception {
        setup();
        when(docs.countByKbId(kbId)).thenReturn(200L);
        when(docs.countActiveByKbId(kbId)).thenReturn(0L);
        doThrow(new IllegalStateException("admission reached")).when(lifecycle).begin(eq(7L), any());
        try (var mutex = mockStatic(UploadMutex.class)) {
            mutex.when(() -> UploadMutex.acquire(any(Path.class), anyString())).thenReturn(mock(UploadMutex.class));
            var file = new MockMultipartFile("file", "source.txt", "text/plain", new byte[]{1});
            assertThrows(IllegalStateException.class, () -> service.uploadDocument(7L, kbId, file));
            verify(lifecycle).begin(eq(7L), any());
            clearInvocations(lifecycle);
            when(docs.countActiveByKbId(kbId)).thenReturn(200L);
            assertThrows(AgentException.class, () -> service.uploadDocument(7L, kbId, file));
            verify(lifecycle, never()).begin(anyLong(), any());
            verify(docs, never()).countByKbId(kbId);
        }
    }

    @Test void oversizedStreamNeverWritesBeyondItsLeaseAndShortStreamFails() throws Exception {
        var out = new ByteArrayOutputStream();
        assertThrows(IOException.class, () -> KnowledgeBaseService.copyBounded(new ByteArrayInputStream(new byte[4]), out, 3));
        assertEquals(0, out.size());
        assertThrows(IOException.class, () -> KnowledgeBaseService.copyBounded(new ByteArrayInputStream(new byte[2]), new ByteArrayOutputStream(), 3));
        KnowledgeBaseService.copyBounded(new ByteArrayInputStream(new byte[3]), out, 3);
        assertEquals(3, out.size());
    }
    @Test void vectorReceiptCannotEraseSourceFailureOrReviveTombstone() {
        var doc = setup(); doc.setSourceCleanupStatus("failed; retry pending");
        when(docs.findForUpdateByDocId(docId)).thenReturn(Optional.of(doc));
        service.recordVectorCleanup(docId, true);
        assertEquals("failed; retry pending", doc.getSourceCleanupStatus());
        assertTrue(doc.getErrorMessage().contains("source=failed"));
        assertEquals(KnowledgeDocument.IngestionStatus.DELETING, doc.getStatus());
        // Late READY and old-claim rejection are covered by KnowledgeIngestionWorkTest.
    }
}
