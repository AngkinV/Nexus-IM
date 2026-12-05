package com.nexus.chat.service;

import com.nexus.chat.model.FileUpload;
import com.nexus.chat.repository.*;
import com.nexus.chat.storage.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.io.IOException;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.UUID;

/** Durable avatar ownership is committed before any physical artifact is created. */
@Slf4j
@Service
@RequiredArgsConstructor
public class AvatarLifecycleService {
    private final FileUploadRepository files;
    private final UserRepository users;
    private final ChatRepository chats;
    private final UploadStorage storage;
    private final PublicQuotaLedger ledger;
    @Value("${nexus.quota.enabled:false}") private boolean quotaEnabled;
    @Value("${nexus.quota.storage-bytes:5368709120}") private long storageCap;
    @Value("${nexus.quota.upload-bytes-per-user-per-day:524288000}") private long dailyCap;
    @org.springframework.beans.factory.annotation.Autowired
    private PublicStorageBaseline storageBaseline;
    @Value("${nexus.quota.storage-roots:uploads,storage}") private java.util.List<String> roots;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public FileUpload begin(long owner, String extension, String mime, long bytes) throws IOException {
        String id = quotaEnabled ? ledger.reserveAvatar(owner, bytes, baseline(), storageCap, dailyCap)
                : UUID.randomUUID().toString();
        FileUpload row = new FileUpload();
        row.setFileId(id);
        row.setUploaderId(owner);
        row.setFilename("avatar_" + owner + "_" + id + extension);
        row.setStoredName(row.getFilename());
        row.setOriginalName(row.getFilename());
        row.setFilePath("avatars/" + row.getFilename());
        row.setMimeType(mime);
        row.setFileSize(bytes);
        row.setUploadComplete(false);
        row.setExpiresAt(LocalDateTime.now().plusDays(1));
        if (quotaEnabled) ledger.bindResource(id, "file:" + id);
        return files.saveAndFlush(row);
    }

    private long baseline() throws IOException {
        return storageBaseline.measure();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void complete(String id) throws IOException {
        try (var lock = UploadMutex.acquire(storage, id)) {
            FileUpload row = files.findByFileId(id).orElseThrow();
            String url = UploadStorage.URL_PREFIX + row.getFilePath();
            if (!users.existsByAvatarUrl(url) && !chats.existsByAvatarUrl(url)) return;
            if (Files.size(storage.resolve(row.getFilePath())) != row.getFileSize())
                throw new IOException("Avatar receipt mismatch");
            if (quotaEnabled) ledger.settleVerifiedWrite(id, row.getFileSize(), "file:" + id);
            row.setUploadComplete(true);
            // Unreferenced completed avatars remain discoverable by the existing cleanup.
            row.setExpiresAt(LocalDateTime.now());
            files.saveAndFlush(row);
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void retire(String url) throws IOException {
        if (url == null || !url.startsWith(UploadStorage.URL_PREFIX + "avatars/")) return;
        if (users.existsByAvatarUrl(url) || chats.existsByAvatarUrl(url)) return;
        FileUpload row = files.findByFilePath(url.substring(UploadStorage.URL_PREFIX.length())).orElse(null);
        // Adopt legacy files into the existing ownership table for deletion retries,
        // without reserving capacity or inventing a ledger resource for them.
        if (row == null) {
            Path path = storage.fileOf(url);
            if (path == null || Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return;
            row = new FileUpload();
            row.setFileId(UUID.randomUUID().toString());
            row.setFilename(path.getFileName().toString());
            row.setStoredName(row.getFilename());
            row.setFilePath(url.substring(UploadStorage.URL_PREFIX.length()));
            row.setFileSize(Files.size(path));
            row.setUploadComplete(true);
            row.setExpiresAt(LocalDateTime.now());
            files.saveAndFlush(row);
            // Checked deletion IOException commits this recovery row in REQUIRES_NEW.
        }
        try (var lock = UploadMutex.acquire(storage, row.getFileId())) {
            if (users.existsByAvatarUrl(url) || chats.existsByAvatarUrl(url)) return;
            Path path = storage.resolve(row.getFilePath());
            Files.deleteIfExists(path);
            if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Deletion unknown");
            if (quotaEnabled) ledger.releaseInactiveDeletedFile(row.getFileId());
            files.delete(row);
        }
    }
}
