package com.nexus.chat.service;

import com.nexus.chat.model.FileUpload;
import com.nexus.chat.repository.ChatRepository;
import com.nexus.chat.repository.FileUploadRepository;
import com.nexus.chat.repository.UserRepository;
import com.nexus.chat.storage.UploadStorage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.File;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 文件清理服务
 * 定期清理过期文件和未完成上传的临时文件
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileCleanupService {


    private final FileUploadRepository fileUploadRepository;
    private final UserRepository userRepository;
    private final ChatRepository chatRepository;
    private final UploadStorage storage;
    private final PublicQuotaLedger quotaLedger;

    @org.springframework.beans.factory.annotation.Value("${nexus.quota.enabled:false}")
    private boolean quotaEnabled;

    @org.springframework.beans.factory.annotation.Autowired
    private AvatarLifecycleService avatarLifecycle;

    /**
     * 每天凌晨3点执行清理任务
     */
    @Scheduled(cron = "0 0 3 * * ?")
    public void cleanupExpiredFiles() {
        log.info("开始执行文件清理任务...");

        int deletedCount = 0;
        int failedCount = 0;

        try {
            if (quotaEnabled) quotaLedger.recoverUnboundAdmissions();
            // 1. 清理过期文件（超过30天）
            List<FileUpload> expiredFiles = fileUploadRepository.findByExpiresAtBefore(LocalDateTime.now());
            log.info("找到 {} 个过期文件待清理", expiredFiles.size());

            for (FileUpload fileUpload : expiredFiles) {
                if (recoverReferencedAvatar(fileUpload)) continue;
                try (var uploadLock = com.nexus.chat.storage.UploadMutex.acquire(storage, fileUpload.getFileId())) {
                    fileUpload = fileUploadRepository.findByFileId(fileUpload.getFileId()).orElse(null);
                    if (fileUpload == null || fileUpload.getExpiresAt() == null
                            || !fileUpload.getExpiresAt().isBefore(LocalDateTime.now())) continue;
                    // An avatar is uploaded like any attachment but must outlive the 30 days
                    // an attachment gets: keep the file for as long as a user or group shows it.
                    if (isAvatarInUse(fileUpload)) {
                        continue;
                    }
                    // Prove every owned physical artifact absent before releasing capacity.
                    deleteConfirmed(storage.resolve(fileUpload.getFilePath()));
                    if (fileUpload.getThumbnailPath() != null)
                        deleteConfirmed(storage.resolve(fileUpload.getThumbnailPath()));
                    deleteDirectory(storage.resolve("chunks/" + fileUpload.getUploaderId()
                            + "/" + fileUpload.getFileId()).toFile());
                    if (quotaEnabled) quotaLedger.releaseInactiveDeletedFile(fileUpload.getFileId());

                    // 删除数据库记录
                    fileUploadRepository.delete(fileUpload);
                    deletedCount++;

                } catch (Exception e) {
                    log.error("清理文件失败: fileId={}", fileUpload.getFileId(), e);
                    failedCount++;
                }
            }

            // 2. 清理未完成上传的临时文件（超过24小时）
            LocalDateTime oneDayAgo = LocalDateTime.now().minusDays(1);
            List<FileUpload> incompleteUploads = fileUploadRepository
                    .findByUploadCompleteAndCreatedAtBefore(false, oneDayAgo);

            log.info("找到 {} 个未完成上传待清理", incompleteUploads.size());

            for (FileUpload fileUpload : incompleteUploads) {
                if (recoverReferencedAvatar(fileUpload)) continue;
                try (var uploadLock = com.nexus.chat.storage.UploadMutex.acquire(storage, fileUpload.getFileId())) {
                    fileUpload = fileUploadRepository.findByFileId(fileUpload.getFileId()).orElse(null);
                    if (fileUpload == null || Boolean.TRUE.equals(fileUpload.getUploadComplete())
                            || fileUpload.getExpiresAt() == null
                            || !fileUpload.getExpiresAt().isBefore(LocalDateTime.now())) continue;
                    // 删除临时分片目录
                    File chunksDir = storage.resolve("chunks/" + fileUpload.getUploaderId() + "/" + fileUpload.getFileId()).toFile();
                    deleteDirectory(chunksDir);
                    if (fileUpload.getFilePath() != null)
                        deleteConfirmed(storage.resolve(fileUpload.getFilePath()));
                    if (fileUpload.getThumbnailPath() != null)
                        deleteConfirmed(storage.resolve(fileUpload.getThumbnailPath()));
                    if (quotaEnabled) quotaLedger.releaseInactiveDeletedFile(fileUpload.getFileId());

                    fileUploadRepository.delete(fileUpload);
                    deletedCount++;

                } catch (Exception e) {
                    log.error("清理未完成上传失败: fileId={}", fileUpload.getFileId(), e);
                    failedCount++;
                }
            }

            // 3. 清理孤立的临时分片目录
            cleanupOrphanedChunks();

        } catch (Exception e) {
            log.error("文件清理任务执行异常", e);
        }

        log.info("文件清理任务完成: 已删除 {} 个文件, 失败 {} 个", deletedCount, failedCount);
    }

    private boolean recoverReferencedAvatar(FileUpload row) {
        if (row.getFilePath() == null || !row.getFilePath().startsWith("avatars/") || !isAvatarInUse(row)) return false;
        if (!Boolean.TRUE.equals(row.getUploadComplete())) {
            try { avatarLifecycle.complete(row.getFileId()); }
            catch (Exception e) { log.warn("Referenced pending avatar retained for completion retry: {}", row.getFileId(), e); }
        }
        return true;
    }

    /** True while a user or a group still shows this file as its avatar. */
    private boolean isAvatarInUse(FileUpload fileUpload) {
        String url = UploadStorage.URL_PREFIX + fileUpload.getFilePath();
        return userRepository.existsByAvatarUrl(url) || chatRepository.existsByAvatarUrl(url);
    }

    /**
     * 清理孤立的临时分片目录
     */
    private void cleanupOrphanedChunks() throws java.io.IOException {
        var base = storage.resolve("chunks");
        if (java.nio.file.Files.notExists(base, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try (var owners = java.nio.file.Files.newDirectoryStream(base)) {
            for (var owner : owners) {
                if (!owner.getFileName().toString().matches("[0-9]+")
                        || !java.nio.file.Files.isDirectory(owner, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                try (var uploads = java.nio.file.Files.newDirectoryStream(owner)) {
                    for (var upload : uploads) {
                        String id = upload.getFileName().toString();
                        if (!id.matches("[A-Za-z0-9-]{1,64}")) continue;
                        try (var lock = com.nexus.chat.storage.UploadMutex.acquire(storage, id)) {
                            // New writers persist ownership before creating chunks. No mtime inference.
                            if (fileUploadRepository.findByFileId(id).isPresent()) continue;
                            deleteDirectory(upload.toFile());
                            // Legacy unmapped artifacts prove no ledger reservation absent: do not release.
                        } catch (java.io.IOException e) {
                            log.warn("Orphan upload retained for retry: {}", id);
                        }
                    }
                }
            }
        }
    }


    /**
     * 手动触发清理（供管理员调用）
     */
    public void triggerCleanup() {
        log.info("手动触发文件清理任务");
        cleanupExpiredFiles();
    }

    private void deleteConfirmed(java.nio.file.Path path) throws java.io.IOException {
        java.nio.file.Files.deleteIfExists(path);
        if (!java.nio.file.Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new java.io.IOException("Deletion outcome unknown: " + path);
    }

    private void deleteDirectory(File directory) throws java.io.IOException {
        var path = directory.toPath();
        if (java.nio.file.Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try (var children = java.nio.file.Files.newDirectoryStream(path)) {
                for (var child : children) deleteDirectory(child.toFile());
            }
        }
        deleteConfirmed(path);
    }
}
