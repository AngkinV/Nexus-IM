package com.nexus.chat.service.agent;

import com.nexus.chat.dto.agent.KnowledgeBaseDtos;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.agent.KnowledgeBase;
import com.nexus.chat.model.agent.KnowledgeDocument;
import com.nexus.chat.model.agent.KnowledgeDocument.IngestionStatus;
import com.nexus.chat.repository.agent.KnowledgeBaseRepository;
import com.nexus.chat.repository.agent.KnowledgeDocumentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import com.nexus.chat.storage.UploadMutex;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Knowledge-base CRUD + per-document upload/list/delete.
 *
 * <p>Files are stored under {@code uploads/agent-kb/<kbId>/<docId>.<ext>} so a
 * KB delete can {@code rm -r} cleanly without scanning the date-partitioned
 * tree the regular FileUploadController uses.
 *
 * <p>Python ingestion (text extraction → chunking → embedding → ChromaDB
 * write) is wired in Day 11. Until then a fresh document row stays in
 * {@link IngestionStatus#PENDING} and the {@code chunkCount} counters on the
 * parent KB stay at the value they had before the upload.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeBaseService {

    private static final String UPLOAD_BASE = "uploads/agent-kb";
    private static final long MAX_DOC_SIZE = 50L * 1024 * 1024; // 50 MB
    private static final int MAX_KB_PER_USER = 50;
    private static final int MAX_DOCS_PER_KB = 200;
    private static final Set<String> ALLOWED_EXT = Set.of("pdf", "md", "markdown", "txt", "docx", "doc");

    private final KnowledgeBaseRepository kbRepo;
    private final KnowledgeDocumentRepository docRepo;
    private final AgentProviderService providerService;
    private final KnowledgeSourceLifecycle sourceLifecycle;

    // --------------- KB CRUD ---------------

    public List<KnowledgeBaseDtos.KbView> listForUser(Long userId) {
        return kbRepo.findByUserIdOrderByUpdatedAtDesc(userId).stream()
                .filter(kb -> !kb.isDeleting())
                .map(this::toKbView)
                .toList();
    }

    public KnowledgeBaseDtos.KbView get(Long userId, String kbId) {
        return toKbView(mustOwn(userId, kbId));
    }

    @Transactional
    public KnowledgeBaseDtos.KbView create(Long userId, KnowledgeBaseDtos.CreateKbRequest req) {
        if (kbRepo.countByUserIdAndDeletingFalse(userId) >= MAX_KB_PER_USER) {
            throw new AgentException(AgentErrorCode.AGENT_KB_QUOTA_42902,
                    "knowledge base count exceeds per-user quota",
                    Map.of("max", MAX_KB_PER_USER));
        }
        KnowledgeBase kb = new KnowledgeBase();
        kb.setUserId(userId);
        kb.setKbId(generateKbId());
        kb.setName(req.getName().trim());
        kb.setDescription(blankToNull(req.getDescription()));
        if (req.getEmbeddingModel() != null && !req.getEmbeddingModel().isBlank()) {
            kb.setEmbeddingModel(req.getEmbeddingModel().trim());
        }
        if (req.getEmbeddingCredentialId() != null) {
            // Verify the credential exists, belongs to the user, and is purpose=embedding.
            providerService.resolveEmbeddingCredential(userId, req.getEmbeddingCredentialId())
                    .orElseThrow(() -> new AgentException(AgentErrorCode.AGENT_PARAM_40001,
                            "embeddingCredentialId not found or not an embedding credential"));
            kb.setEmbeddingCredentialId(req.getEmbeddingCredentialId());
        }
        if (req.getChunkSize() != null) kb.setChunkSize(req.getChunkSize());
        if (req.getChunkOverlap() != null) kb.setChunkOverlap(req.getChunkOverlap());
        return toKbView(kbRepo.save(kb));
    }

    @Transactional
    public KnowledgeBaseDtos.KbView update(Long userId, String kbId, KnowledgeBaseDtos.UpdateKbRequest req) {
        KnowledgeBase kb = kbRepo.findOwnedForUpdate(kbId, userId).filter(k -> !k.isDeleting()).orElseThrow(() ->
                new AgentException(AgentErrorCode.AGENT_KB_40402, "knowledge base not found"));
        if (req.getName() != null && !req.getName().isBlank()) {
            kb.setName(req.getName().trim());
        }
        if (req.getDescription() != null) {
            kb.setDescription(blankToNull(req.getDescription()));
        }
        // Embedding credential / model can only change when no documents have produced
        // vectors yet — once embedding_dimension is set, Chroma has locked the collection's
        // vector dim and a swap would corrupt subsequent retrieval.
        boolean wantsCredentialChange = req.getEmbeddingCredentialId() != null
                && !Objects.equals(req.getEmbeddingCredentialId(), kb.getEmbeddingCredentialId());
        boolean wantsModelChange = req.getEmbeddingModel() != null
                && !req.getEmbeddingModel().trim().isEmpty()
                && !req.getEmbeddingModel().trim().equals(kb.getEmbeddingModel());
        if ((wantsCredentialChange || wantsModelChange) && (kb.getEmbeddingDimension() != null
                || docRepo.countByKbId(kbId) > 0)) {
            throw new AgentException(AgentErrorCode.AGENT_KB_VALIDATION_42201,
                    "cannot change embedding configuration after the KB has ingested documents — "
                            + "create a new KB instead");
        }
        if (wantsCredentialChange) {
            providerService.resolveEmbeddingCredential(userId, req.getEmbeddingCredentialId())
                    .orElseThrow(() -> new AgentException(AgentErrorCode.AGENT_PARAM_40001,
                            "embeddingCredentialId not found or not an embedding credential"));
            kb.setEmbeddingCredentialId(req.getEmbeddingCredentialId());
        }
        if (wantsModelChange) {
            kb.setEmbeddingModel(req.getEmbeddingModel().trim());
        }
        return toKbView(kbRepo.save(kb));
    }

    public void delete(Long userId, String kbId) {
        withSourceLock(kbId, () -> {
            kbRepo.findByKbIdAndUserId(kbId, userId).orElseThrow(() ->
                    new AgentException(AgentErrorCode.AGENT_KB_40402, "knowledge base not found"));
            // Commit read revocation before touching disk. Keep KB/paths for retry;
            // never recursively delete an unknown residual file or the stable lock inode.
            sourceLifecycle.revokeBase(userId, kbId);
            boolean failed = false;
            for (var doc : docRepo.findByKbIdOrderByCreatedAtDesc(kbId))
                failed |= !cleanupSource(userId, doc);
            if (!failed) {
                try {
                    Path dir = kbDir(kbId);
                    // Delete only an empty, non-symlink directory. Unknown residuals are not ours to erase.
                    rejectSymlinkAncestors(dir.toAbsolutePath().normalize());
                    Files.deleteIfExists(dir);
                    if (!Files.notExists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        throw new IOException("KB source directory absence uncertain");
                } catch (IOException ex) {
                    failed = true;
                    log.warn("KB source directory retained for retry: {}", kbId, ex);
                }
            }
            sourceLifecycle.baseReceipt(userId, kbId, false, !failed);
            if (failed) throw new AgentException(AgentErrorCode.AGENT_KB_FILE_40002,
                    "source cleanup failed; deletion metadata retained for retry");
            return null;
        });
    }

    // --------------- Document operations ---------------

    public List<KnowledgeBaseDtos.DocumentView> listDocuments(Long userId, String kbId) {
        mustOwn(userId, kbId);
        return docRepo.findByKbIdOrderByCreatedAtDesc(kbId).stream()
                .filter(d -> d.getStatus() != IngestionStatus.DELETING)
                .map(KnowledgeBaseService::toDocView)
                .toList();
    }

    public KnowledgeBaseDtos.DocumentView uploadDocument(Long userId, String kbId, MultipartFile file) {
        return withSourceLock(kbId, () -> uploadSource(userId, kbId, file));
    }

    private KnowledgeBaseDtos.DocumentView uploadSource(Long userId, String kbId, MultipartFile file) {
        KnowledgeBase kb = mustOwn(userId, kbId);
        if (file == null || file.isEmpty()) {
            throw new AgentException(AgentErrorCode.AGENT_KB_FILE_40002, "file is empty");
        }
        if (file.getSize() > MAX_DOC_SIZE) {
            throw new AgentException(AgentErrorCode.AGENT_KB_FILE_40002,
                    "file exceeds size limit",
                    Map.of("size", file.getSize(), "max", MAX_DOC_SIZE));
        }
        if (docRepo.countActiveByKbId(kbId) >= MAX_DOCS_PER_KB) {
            throw new AgentException(AgentErrorCode.AGENT_KB_QUOTA_42902,
                    "document count exceeds per-kb quota",
                    Map.of("max", MAX_DOCS_PER_KB));
        }

        String originalName = sanitizeOriginalName(file.getOriginalFilename());
        String ext = extractExtension(originalName);
        if (!ALLOWED_EXT.contains(ext)) {
            throw new AgentException(AgentErrorCode.AGENT_KB_FILE_40002,
                    "unsupported file type",
                    Map.of("ext", ext, "allowed", ALLOWED_EXT));
        }

        String docId = generateDocId();
        Path target = kbDir(kbId).resolve(docId + "." + ext);
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setKbId(kbId);
        doc.setDocId(docId);
        doc.setFileName(originalName);
        doc.setFilePath(target.toString());
        doc.setFileSize(file.getSize());
        doc.setFileType(normalizeFileType(ext));
        // Separate transaction commits ownership, journal and bound reservation BEFORE CREATE_NEW.
        sourceLifecycle.begin(userId, doc);
        try {
            safeSourcePath(doc);
            Files.createDirectories(target.getParent());
            try (InputStream in = file.getInputStream();
                 var out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                copyBounded(in, out, file.getSize());
            }
            if (Files.size(target) != file.getSize()) throw new IOException("Source size mismatch");
            sourceLifecycle.written(userId, doc, Files.size(target));
        } catch (IOException | RuntimeException ex) {
            // Existing CREATE_NEW collisions/partial sources remain occupied and mapped.
            // Do not unlink here: a preexisting source is not a failed upload's disposable temp.
            sourceLifecycle.revoke(userId, kbId, docId);
            sourceLifecycle.sourceReceipt(docId, "write failed; source inspection/retry pending");
            log.warn("KB source write failed; durable lease retained: kb={}, doc={}", kbId, docId, ex);
            throw new AgentException(AgentErrorCode.AGENT_KB_FILE_40002, "failed to persist file; cleanup pending");
        }
        return toDocView(docRepo.findByDocId(docId).orElseThrow());
    }

    public void deleteDocument(Long userId, String kbId, String docId) {
        withSourceLock(kbId, () -> {
            kbRepo.findByKbIdAndUserId(kbId, userId).orElseThrow(() ->
                    new AgentException(AgentErrorCode.AGENT_KB_40402, "knowledge base not found"));
            var doc = docRepo.findByKbIdAndDocId(kbId, docId).orElseThrow(() ->
                    new AgentException(AgentErrorCode.AGENT_KB_DOC_40403, "knowledge document not found"));
            doc = sourceLifecycle.revoke(userId, kbId, docId);
            if (!cleanupSource(userId, doc)) throw new AgentException(AgentErrorCode.AGENT_KB_FILE_40002,
                    "source cleanup failed; deletion metadata retained for retry");
            return null;
        });
    }

    /** Both explicit retries and bounded scheduler recovery use the writer's OS lock. */
    public void retrySourceCleanup(Long userId, String kbId, String docId) {
        deleteDocument(userId, kbId, docId);
    }

    public void recoverPendingSource(Long userId, String kbId, String docId) {
        withSourceLock(kbId, () -> {
            // Recheck after acquiring the live writer's lock; a stale scan is not authority.
            if (!sourceLifecycle.writing(userId, docId)) return null;
            var doc = sourceLifecycle.revoke(userId, kbId, docId);
            cleanupSource(userId, doc);
            return null;
        });
    }

    public void recordBaseVectorCleanup(Long owner, String kbId, boolean success) {
        sourceLifecycle.baseReceipt(owner, kbId, true, success);
    }

    public KnowledgeBaseDtos.DocumentStatusView getDocumentStatus(Long userId, String kbId, String docId) {
        mustOwn(userId, kbId);
        KnowledgeDocument doc = docRepo.findByKbIdAndDocId(kbId, docId)
                .orElseThrow(() -> new AgentException(AgentErrorCode.AGENT_KB_DOC_40403,
                        "knowledge document not found"));
        KnowledgeBaseDtos.DocumentStatusView v = new KnowledgeBaseDtos.DocumentStatusView();
        v.setDocId(doc.getDocId());
        v.setStatus(doc.getStatus().name());
        v.setChunkCount(doc.getChunkCount());
        v.setErrorMessage(doc.getErrorMessage());
        v.setIngestionAttempt(doc.getIngestionAttempt());
        v.setIngestionDeadline(doc.getIngestionDeadline() == null ? null : doc.getIngestionDeadline().toString());
        v.setIngestionRetryAt(doc.getIngestionRetryAt() == null ? null : doc.getIngestionRetryAt().toString());
        v.setUpdatedAt(doc.getUpdatedAt() == null ? null : doc.getUpdatedAt().toString());
        return v;
    }

    // --------------- Ingestion-status reconciliation ---------------
    //
    // Called by KnowledgeIngestionScheduler from a different thread once the
    // Python /v1/knowledge/ingest call completes. They live here (not on the
    // scheduler) to dodge the Spring AOP self-invocation trap: @Transactional
    // on a `this.method()` call from within an @Async method is silently
    // ignored, but going through an injected proxy bean works correctly.

    // Ingestion publication lives exclusively in KnowledgeIngestionWork:
    // owner-scoped, lease-token-fenced transactions. No unfenced callback API remains.

    @Transactional
    public void recordVectorCleanup(String docId, boolean success) {
        docRepo.findForUpdateByDocId(docId).ifPresent(d -> {
            if (d.getStatus() != IngestionStatus.DELETING) return;
            d.setVectorCleanupStatus(success ? "confirmed (rechecked for late writers)" : "failed; retry pending");
            KnowledgeSourceLifecycle.summary(d);
            // Rotate the bounded retry queue, including unchanged success receipts.
            d.setUpdatedAt(java.time.LocalDateTime.now());
            docRepo.save(d);
        });
    }

    // --------------- Internals ---------------

    private KnowledgeBase mustOwn(Long userId, String kbId) {
        return kbRepo.findByKbIdAndUserId(kbId, userId)
                .filter(kb -> !kb.isDeleting())
                .orElseThrow(() -> new AgentException(AgentErrorCode.AGENT_KB_40402,
                        "knowledge base not found"));
    }

    private static Path kbDir(String kbId) {
        return Paths.get(UPLOAD_BASE, kbId);
    }

    private static String generateKbId() {
        return "kb_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static String generateDocId() {
        return "doc_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static String sanitizeOriginalName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unnamed";
        }
        // Strip any path component that may have leaked through (browsers usually
        // do this already, but the IE family historically did not).
        String name = raw.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        return name.length() > 255 ? name.substring(0, 255) : name;
    }

    private static String extractExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** Normalise the on-disk extension to the short suffix the schema documents. */
    private static String normalizeFileType(String ext) {
        return "markdown".equals(ext) ? "md" : ext;
    }

    private static String blankToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private <T> T withSourceLock(String kbId, java.util.function.Supplier<T> action) {
        if (kbId == null || !kbId.matches("kb_[a-f0-9]{16}"))
            throw new AgentException(AgentErrorCode.AGENT_KB_40402, "knowledge base not found");
        try (var lock = UploadMutex.acquire(Path.of("uploads/kb-source-locks"), kbId.replace('_', '-'))) {
            return action.get();
        } catch (IOException ex) {
            throw new AgentException(AgentErrorCode.AGENT_KB_FILE_40002, "source busy or lock unavailable; retry later");
        }
    }

    static void copyBounded(InputStream in, java.io.OutputStream out, long expected) throws IOException {
        long total = 0;
        byte[] buffer = new byte[8192];
        int count;
        while ((count = in.read(buffer)) != -1) {
            if (count > expected - total) throw new IOException("Source exceeds admitted bytes");
            out.write(buffer, 0, count);
            total += count;
        }
        if (total != expected) throw new IOException("Short source stream");
    }

    private static Path safeSourcePath(KnowledgeDocument doc) throws IOException {
        KnowledgeSourceLifecycle.relative(doc);
        Path target = Path.of(doc.getFilePath()).toAbsolutePath().normalize();
        // Lexical safety alone does not protect against a symlinked parent.
        rejectSymlinkAncestors(target);
        return target;
    }

    private static void rejectSymlinkAncestors(Path target) throws IOException {
        for (Path part = target; part != null; part = part.getParent())
            if (Files.isSymbolicLink(part)) throw new IOException("Symbolic source path");
    }

    private boolean cleanupSource(long owner, KnowledgeDocument doc) {
        try {
            Path target = safeSourcePath(doc);
            if (Files.exists(target) && !Files.isRegularFile(target)) throw new IOException("Unknown source entry");
            Files.deleteIfExists(target);
            if (!Files.notExists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Source absence not confirmed");
            sourceLifecycle.absent(owner, doc);
            sourceLifecycle.sourceReceipt(doc.getDocId(), "absent (Java source only)");
            return true;
        } catch (IOException | RuntimeException ex) {
            // Keep original filePath, owner, journal/reservation and DELETING state.
            sourceLifecycle.sourceReceipt(doc.getDocId(), "failed; retry pending");
            log.warn("KB source cleanup failed: kb={}, doc={}", doc.getKbId(), doc.getDocId(), ex);
            return false;
        }
    }

    private KnowledgeBaseDtos.KbView toKbView(KnowledgeBase kb) {
        KnowledgeBaseDtos.KbView v = new KnowledgeBaseDtos.KbView();
        v.setKbId(kb.getKbId());
        v.setName(kb.getName());
        v.setDescription(kb.getDescription());
        v.setEmbeddingModel(kb.getEmbeddingModel());
        v.setEmbeddingCredentialId(kb.getEmbeddingCredentialId());
        v.setEmbeddingDimension(kb.getEmbeddingDimension());
        if (kb.getEmbeddingCredentialId() != null) {
            providerService.resolveEmbeddingCredential(kb.getUserId(), kb.getEmbeddingCredentialId())
                    .ifPresent(p -> {
                        String label = p.displayName() == null || p.displayName().isBlank()
                                ? p.provider() : p.displayName();
                        v.setEmbeddingProviderLabel(label);
                    });
        }
        v.setChunkSize(kb.getChunkSize());
        v.setChunkOverlap(kb.getChunkOverlap());
        v.setDocumentCount(kb.getDocumentCount());
        v.setChunkCount(kb.getChunkCount());
        v.setCreatedAt(kb.getCreatedAt() == null ? null : kb.getCreatedAt().toString());
        v.setUpdatedAt(kb.getUpdatedAt() == null ? null : kb.getUpdatedAt().toString());
        return v;
    }

    private static KnowledgeBaseDtos.DocumentView toDocView(KnowledgeDocument d) {
        KnowledgeBaseDtos.DocumentView v = new KnowledgeBaseDtos.DocumentView();
        v.setDocId(d.getDocId());
        v.setKbId(d.getKbId());
        v.setFileName(d.getFileName());
        v.setFileType(d.getFileType());
        v.setFileSize(d.getFileSize());
        v.setChunkCount(d.getChunkCount());
        v.setStatus(d.getStatus() == null ? IngestionStatus.PENDING.name() : d.getStatus().name());
        v.setErrorMessage(d.getErrorMessage());
        v.setCreatedAt(d.getCreatedAt() == null ? null : d.getCreatedAt().toString());
        v.setUpdatedAt(d.getUpdatedAt() == null ? null : d.getUpdatedAt().toString());
        return v;
    }
}
