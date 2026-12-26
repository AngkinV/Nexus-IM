package com.nexus.chat.service.agent;

import com.nexus.chat.model.agent.KnowledgeDocument;
import com.nexus.chat.repository.agent.KnowledgeBaseRepository;
import com.nexus.chat.repository.agent.KnowledgeDocumentRepository;
import com.nexus.chat.service.PublicQuotaLedger;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.nio.file.*;
import java.io.IOException;
import java.util.*;

/** Durable source lease. All callers hold the stable KB UploadMutex, including recovery.
 * The journal is local Java source storage only; it says nothing about Python vectors. */
@Service
@org.springframework.context.annotation.DependsOn("sourceJournalSchemaInitializer")
@RequiredArgsConstructor
public class KnowledgeSourceLifecycle {
    private final JdbcTemplate jdbc;
    private final PublicQuotaLedger quota;
    private final KnowledgeDocumentRepository docs;
    private final KnowledgeBaseRepository bases;
    @Value("${nexus.quota.enabled:false}") private boolean enabled;
    @Value("${nexus.quota.storage-bytes:5368709120}") private long storageCap;
    @Value("${nexus.quota.upload-bytes-per-user-per-day:524288000}") private long dailyCap;
    @org.springframework.beans.factory.annotation.Autowired
    private com.nexus.chat.service.PublicStorageBaseline storageBaseline;
    @Value("${nexus.quota.storage-roots:uploads,storage}") private List<String> storageRoots;

    static String relative(KnowledgeDocument doc) {
        if (!doc.getKbId().matches("kb_[a-f0-9]{16}") || !doc.getDocId().matches("doc_[a-f0-9]{16}")
                || !doc.getFileType().matches("pdf|md|txt|docx|doc"))
            throw new IllegalArgumentException("Unsafe KB mapping");
        Path root = Path.of("uploads/agent-kb").toAbsolutePath().normalize();
        Path path = Path.of(doc.getFilePath()).toAbsolutePath().normalize();
        String name = path.getFileName().toString();
        if (!name.matches(java.util.regex.Pattern.quote(doc.getDocId()) + "\\.(pdf|md|markdown|txt|docx|doc)")
                || !path.equals(root.resolve(doc.getKbId()).resolve(name)))
            throw new IllegalArgumentException("Unsafe KB source path");
        return doc.getKbId() + "/" + name;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void begin(long owner, KnowledgeDocument doc) {
        String mapping = relative(doc);
        var kb = bases.findOwnedForUpdate(doc.getKbId(), owner).orElseThrow();
        if (kb.isDeleting()) throw new IllegalStateException("KB deleting");
        if (docs.countActiveByKbId(doc.getKbId()) >= 200)
            throw new com.nexus.chat.exception.agent.AgentException(
                    com.nexus.chat.exception.agent.AgentErrorCode.AGENT_KB_QUOTA_42902,
                    "document count exceeds per-kb quota");
        String reservation = null;
        if (enabled) {
            reservation = quota.reserveKnowledgeSource(owner, doc.getFileSize(), baseline(), storageCap, dailyCap);
            quota.bindResource(reservation, "kb-source:" + owner + ":" + doc.getDocId());
        }
        jdbc.update("INSERT INTO kb_source_journal (doc_id,kb_id,owner_id,root_alias,target_relative,reservation_id,state) VALUES (?,?,?,'agent-kb',?,?,'writing')",
                doc.getDocId(), doc.getKbId(), owner, mapping, reservation);
        // Never let ingestion consume a partially written source.
        doc.setStatus(KnowledgeDocument.IngestionStatus.FAILED);
        doc.setErrorMessage("source write pending");
        docs.saveAndFlush(doc);
        kb.setDocumentCount(kb.getDocumentCount() + 1);
        bases.saveAndFlush(kb);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void written(long owner, KnowledgeDocument source, long bytes) {
        var row = lease(owner, source);
        if (!"writing".equals(row.get("state")) || bytes != source.getFileSize())
            throw new IllegalStateException("Invalid source receipt");
        if (enabled && row.get("reservation_id") != null)
            quota.settleVerifiedWrite(row.get("reservation_id").toString(), bytes, "kb-source:" + owner + ":" + source.getDocId());
        var doc = docs.findForUpdateByDocId(source.getDocId()).orElseThrow();
        if (doc.getStatus() == KnowledgeDocument.IngestionStatus.DELETING) throw new IllegalStateException("Source revoked");
        doc.setStatus(KnowledgeDocument.IngestionStatus.PENDING);
        doc.setIngestionAttempt(0);
        doc.setIngestionToken(null);
        doc.setIngestionDeadline(null);
        doc.setIngestionRetryAt(java.time.LocalDateTime.now());
        doc.setErrorMessage(null);
        docs.saveAndFlush(doc);
        jdbc.update("UPDATE kb_source_journal SET state='retained' WHERE doc_id=?", source.getDocId());
    }

    /** Only a positive physical absence receipt under the source lock releases this exact lease. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void absent(long owner, KnowledgeDocument doc) {
        var rows = jdbc.queryForList("SELECT * FROM kb_source_journal WHERE doc_id=? AND owner_id=? FOR UPDATE", doc.getDocId(), owner);
        if (rows.isEmpty()) return; // Legacy source has no new reservation: never subtract baseline bytes.
        var row = lease(owner, doc);
        if (enabled && row.get("reservation_id") != null) quota.releaseConfirmedAbsent(row.get("reservation_id").toString());
        jdbc.update("UPDATE kb_source_journal SET state='absent' WHERE doc_id=?", doc.getDocId());
    }

    private Map<String,Object> lease(long owner, KnowledgeDocument doc) {
        var rows = jdbc.queryForList("SELECT * FROM kb_source_journal WHERE doc_id=? AND owner_id=? FOR UPDATE", doc.getDocId(), owner);
        if (rows.size() != 1 || !"agent-kb".equals(rows.get(0).get("root_alias"))
                || !doc.getKbId().equals(rows.get(0).get("kb_id"))
                || !relative(doc).equals(rows.get(0).get("target_relative"))) throw new IllegalStateException("Missing source lease");
        return rows.get(0);
    }

    public boolean writing(long owner, String docId) {
        return !jdbc.queryForList("SELECT doc_id FROM kb_source_journal WHERE doc_id=? AND owner_id=? AND state='writing'", docId, owner).isEmpty();
    }

    public List<Map<String,Object>> pendingWrites() {
        return jdbc.queryForList("SELECT doc_id,kb_id,owner_id FROM kb_source_journal WHERE state='writing' ORDER BY updated_at,doc_id LIMIT 50");
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void revokeBase(long owner, String kbId) {
        var kb = bases.findOwnedForUpdate(kbId, owner).orElseThrow();
        if (!kb.isDeleting()) {
            kb.setSourceCleanupStatus("pending");
            kb.setVectorCleanupStatus("pending");
        }
        kb.setDeleting(true);
        bases.saveAndFlush(kb);
        for (var doc : docs.findByKbIdOrderByCreatedAtDesc(kbId)) revoke(owner, kbId, doc.getDocId());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public KnowledgeDocument revoke(long owner, String kbId, String docId) {
        var kb = bases.findOwnedForUpdate(kbId, owner).orElseThrow();
        var doc = docs.findForUpdateByDocId(docId).filter(d -> kbId.equals(d.getKbId())).orElseThrow();
        if (doc.getStatus() != KnowledgeDocument.IngestionStatus.DELETING) {
            kb.setDocumentCount(Math.max(0, kb.getDocumentCount() - 1));
            kb.setChunkCount(Math.max(0, kb.getChunkCount() - doc.getChunkCount()));
            bases.saveAndFlush(kb);
            doc.setStatus(KnowledgeDocument.IngestionStatus.DELETING);
            doc.setSourceCleanupStatus("pending");
            doc.setVectorCleanupStatus("pending");
            summary(doc);
            docs.saveAndFlush(doc);
        }
        return doc;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void sourceReceipt(String docId, String status) {
        var doc = docs.findForUpdateByDocId(docId).orElseThrow();
        if (doc.getStatus() != KnowledgeDocument.IngestionStatus.DELETING) return;
        doc.setSourceCleanupStatus(status);
        summary(doc);
        doc.setUpdatedAt(java.time.LocalDateTime.now());
        docs.saveAndFlush(doc);
        jdbc.update("UPDATE kb_source_journal SET updated_at=CURRENT_TIMESTAMP WHERE doc_id=?", docId);
    }

    static void summary(KnowledgeDocument doc) {
        doc.setErrorMessage("source=" + Objects.toString(doc.getSourceCleanupStatus(), "pending")
                + "; vector=" + Objects.toString(doc.getVectorCleanupStatus(), "pending")
                + "; tombstone retained");
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void baseReceipt(long owner, String kbId, boolean vector, boolean success) {
        var kb = bases.findOwnedForUpdate(kbId, owner).orElseThrow();
        if (!kb.isDeleting()) return;
        if (vector) kb.setVectorCleanupStatus(success ? "confirmed; late-writer recheck retained" : "failed; retry pending");
        else kb.setSourceCleanupStatus(success ? "absent (Java sources only)" : "failed/residual; retry pending");
        kb.setUpdatedAt(java.time.LocalDateTime.now());
        bases.saveAndFlush(kb);
    }

    private long baseline() {
        if (!enabled) return 0;
        try {
            return storageBaseline.measure();
        } catch (IOException ex) {
            throw new java.io.UncheckedIOException("Storage baseline unavailable", ex);
        }
    }
}
