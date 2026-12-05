package com.nexus.chat.storage;

import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.FileUpload;
import com.nexus.chat.model.User;
import com.nexus.chat.repository.ChatRepository;
import com.nexus.chat.repository.FileUploadRepository;
import com.nexus.chat.repository.UserRepository;
import com.nexus.chat.service.FileCleanupService;
import com.nexus.chat.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** An avatar a user or a group set must still be on disk, and at the same URL, later. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AvatarStorageTest {
    private static final long USER = 7L;
    private static final byte[] PNG = rasterFixture();

    private static byte[] rasterFixture() {
        try {
            var bytes = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB), "png", bytes);
            return bytes.toByteArray();
        } catch (java.io.IOException e) { throw new ExceptionInInitializerError(e); }
    }

    @TempDir static Path dir;
    @Mock UserRepository users;
    @Spy UploadStorage storage = new UploadStorage(dir.toString());
    @InjectMocks UserService service;
    private User user;
    private FileUploadRepository avatarFiles;
    private com.nexus.chat.service.AvatarLifecycleService lifecycle;
    private final java.util.Map<String, FileUpload> owned = new java.util.HashMap<>();

    @BeforeEach void user() {
        user = new User();
        user.setId(USER);
        when(users.findById(USER)).thenReturn(Optional.of(user));
        when(users.existsByAvatarUrl(any())).thenAnswer(call -> java.util.Objects.equals(user.getAvatarUrl(), call.getArgument(0)));
        avatarFiles = mock(FileUploadRepository.class);
        when(avatarFiles.saveAndFlush(any())).thenAnswer(call -> {
            FileUpload row = call.getArgument(0);
            owned.put(row.getFileId(), row);
            return row;
        });
        when(avatarFiles.findByFileId(any())).thenAnswer(call -> Optional.ofNullable(owned.get(call.getArgument(0))));
        when(avatarFiles.findByFilePath(any())).thenAnswer(call -> owned.values().stream()
                .filter(row -> row.getFilePath().equals(call.getArgument(0))).findFirst());
        lifecycle = new com.nexus.chat.service.AvatarLifecycleService(avatarFiles, users,
                mock(ChatRepository.class), storage, mock(com.nexus.chat.service.PublicQuotaLedger.class));
        org.springframework.test.util.ReflectionTestUtils.setField(lifecycle, "storageBaseline",
                new com.nexus.chat.service.PublicStorageBaseline(List.of(dir)));
        service.setAvatarLifecycle(lifecycle);
    }

    @Test void avatarAdmissionUsesSharedBaselineBeforeBindingAndOwnerPersistence() throws Exception {
        var baseline = mock(com.nexus.chat.service.PublicStorageBaseline.class);
        var quota = mock(com.nexus.chat.service.PublicQuotaLedger.class);
        var admission = new com.nexus.chat.service.AvatarLifecycleService(avatarFiles, users,
                mock(ChatRepository.class), storage, quota);
        org.springframework.test.util.ReflectionTestUtils.setField(admission, "storageBaseline", baseline);
        org.springframework.test.util.ReflectionTestUtils.setField(admission, "quotaEnabled", true);
        org.springframework.test.util.ReflectionTestUtils.setField(admission, "storageCap", 100L);
        org.springframework.test.util.ReflectionTestUtils.setField(admission, "dailyCap", 50L);
        when(baseline.measure()).thenReturn(73L);
        when(quota.reserveAvatar(USER, 3L, 73L, 100L, 50L)).thenReturn("avatar-lease");
        FileUpload row = admission.begin(USER, ".png", "image/png", 3L);
        assertEquals(USER, row.getUploaderId());
        assertEquals("avatar-lease", row.getFileId());
        var order = inOrder(baseline, quota, avatarFiles);
        order.verify(baseline).measure();
        order.verify(quota).reserveAvatar(USER, 3L, 73L, 100L, 50L);
        order.verify(quota).bindResource("avatar-lease", "file:avatar-lease");
        order.verify(avatarFiles).saveAndFlush(row);
    }

    private static String dataUri(String type, byte[] bytes) {
        return "data:" + type + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }

    @Test void theDirectoryDoesNotFollowTheWorkingDirectory() {
        assertTrue(storage.root().isAbsolute());
        assertEquals(dir.toAbsolutePath().normalize(), storage.root());
        assertEquals(storage.root().resolve("2026/11/22/a.jpeg"), storage.fileOf("/uploads/2026/11/22/a.jpeg"));
        assertNull(storage.fileOf("/uploads/../../etc/passwd"));
        assertNull(storage.fileOf("https://elsewhere.invalid/a.png"));
        assertNull(storage.fileOf("data:image/png;base64,AAAA"));
        assertThrows(IllegalArgumentException.class, () -> storage.resolve("../outside"));
    }

    @Test void aPastedImageIsSavedAsAFileAndOnlyItsUrlIsKept() throws Exception {
        String url = service.uploadAvatarBase64(USER, dataUri("image/png", PNG));

        assertTrue(url.matches("/uploads/avatars/avatar_7_[0-9a-f-]{36}\\.png"), url);
        assertEquals(url, user.getAvatarUrl());
        assertArrayEquals(PNG, Files.readAllBytes(storage.fileOf(url)));
        verify(users).save(user);
    }

    @Test void replacingAnAvatarRemovesOnlyTheFileThisServiceWrote() throws Exception {
        String first = service.uploadAvatarBase64(USER, dataUri("image/jpeg", PNG));
        String second = service.uploadAvatarBase64(USER, dataUri("image/webp", PNG));
        assertFalse(Files.exists(storage.fileOf(first)));
        assertTrue(Files.exists(storage.fileOf(second)));
        assertTrue(second.endsWith(".webp"));

        Path attachment = storage.resolve("2026/11/22/shared.png");
        Files.createDirectories(attachment.getParent());
        Files.write(attachment, PNG);
        user.setAvatarUrl("/uploads/2026/11/22/shared.png");
        service.uploadAvatarBase64(USER, dataUri("image/png", PNG));
        assertTrue(Files.exists(attachment), "an attachment has its own record and lifetime");
    }

    @Test void removingAnAvatarClearsTheRowAndTheFile() throws Exception {
        String url = service.uploadAvatarBase64(USER, dataUri("image/png", PNG));
        service.deleteAvatar(USER);
        assertNull(user.getAvatarUrl());
        assertFalse(Files.exists(storage.fileOf(url)));
    }

    @Test void whatIsNotASmallRasterImageIsRefusedAndTheOldAvatarStays() {
        user.setAvatarUrl("/uploads/avatars/kept.png");
        for (String bad : List.of(
                dataUri("image/svg+xml", "<svg onload='x'/>".getBytes()),
                dataUri("text/html", PNG),
                "https://elsewhere.invalid/a.png",
                "data:image/png;base64,***not-base64***",
                dataUri("image/png", new byte[0]),
                dataUri("image/png", new byte[5 * 1024 * 1024 + 1]))) {
            assertThrows(BusinessException.class, () -> service.uploadAvatarBase64(USER, bad));
        }
        assertEquals("/uploads/avatars/kept.png", user.getAvatarUrl());
        verify(users, never()).save(any());
    }

    @Test void anExpiredUploadIsKeptWhileItIsSomeonesAvatar() throws Exception {
        FileUploadRepository files = mock(FileUploadRepository.class);
        ChatRepository chats = mock(ChatRepository.class);
        var ledger = mock(com.nexus.chat.service.PublicQuotaLedger.class);
        FileCleanupService cleanup = new FileCleanupService(files, users, chats, storage, ledger);
        FileUpload groupAvatar = expired("2026/11/22/group.jpeg"), userAvatar = expired("2026/11/22/user.png"),
                attachment = expired("2026/11/22/attachment.png");
        when(files.findByFileId(groupAvatar.getFileId())).thenReturn(Optional.of(groupAvatar));
        when(files.findByFileId(userAvatar.getFileId())).thenReturn(Optional.of(userAvatar));
        when(files.findByFileId(attachment.getFileId())).thenReturn(Optional.of(attachment));
        when(files.findByExpiresAtBefore(any())).thenReturn(List.of(groupAvatar, userAvatar, attachment));
        when(files.findByUploadCompleteAndCreatedAtBefore(any(), any())).thenReturn(List.of());
        when(chats.existsByAvatarUrl("/uploads/2026/11/22/group.jpeg")).thenReturn(true);
        when(users.existsByAvatarUrl("/uploads/2026/11/22/user.png")).thenReturn(true);

        cleanup.cleanupExpiredFiles();

        assertTrue(Files.exists(storage.resolve(groupAvatar.getFilePath())));
        assertTrue(Files.exists(storage.resolve(userAvatar.getFilePath())));
        assertFalse(Files.exists(storage.resolve(attachment.getFilePath())));
        verify(files).delete(attachment);
        verify(files, never()).delete(groupAvatar);
        verify(files, never()).delete(userAvatar);
        verifyNoInteractions(ledger);
    }

    @Test void failedThumbnailDeletionKeepsRowAndReservationForRetry() throws Exception {
        FileUploadRepository files = mock(FileUploadRepository.class);
        ChatRepository chats = mock(ChatRepository.class);
        var ledger = mock(com.nexus.chat.service.PublicQuotaLedger.class);
        FileCleanupService cleanup = new FileCleanupService(files, users, chats, storage, ledger);
        FileUpload attachment = expired("2026/11/22/retry.png");
        attachment.setThumbnailPath("thumbnails/nonempty");
        Path thumbnail = storage.resolve(attachment.getThumbnailPath());
        Files.createDirectories(thumbnail);
        Files.write(thumbnail.resolve("child"), PNG);
        when(files.findByFileId(attachment.getFileId())).thenReturn(Optional.of(attachment));
        when(files.findByExpiresAtBefore(any())).thenReturn(List.of(attachment));
        when(files.findByUploadCompleteAndCreatedAtBefore(any(), any())).thenReturn(List.of());
        cleanup.cleanupExpiredFiles();
        assertFalse(Files.exists(storage.resolve(attachment.getFilePath())));
        assertTrue(Files.exists(thumbnail.resolve("child")));
        verify(files, never()).delete(attachment);
        verifyNoInteractions(ledger);
        Files.delete(thumbnail.resolve("child"));
        cleanup.cleanupExpiredFiles();
        verifyNoInteractions(ledger);
        verify(files).delete(attachment);
    }

    @Test void outerRollbackKeepsPendingOwnershipAndDoesNotRetireOldAvatar() throws Exception {
        String old = service.uploadAvatarBase64(USER, dataUri("image/png", PNG));
        var transactions = org.springframework.transaction.support.TransactionSynchronizationManager.class;
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        String next;
        try {
            next = service.uploadAvatarBase64(USER, dataUri("image/png", PNG));
            FileUpload row = owned.values().stream().filter(f -> next.equals("/uploads/" + f.getFilePath())).findFirst().orElseThrow();
            assertFalse(row.getUploadComplete());
            for (var sync : org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations())
                sync.afterCompletion(org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK);
            user.setAvatarUrl(old); // database rollback restores the old URL
            assertTrue(Files.exists(storage.fileOf(old)));
            assertTrue(Files.exists(storage.fileOf(next)));
            assertTrue(owned.containsKey(row.getFileId()));
            assertFalse(row.getUploadComplete());
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test void capacityRejectionCreatesNoPhysicalAvatarOrOwnership() {
        var rejected = mock(com.nexus.chat.service.AvatarLifecycleService.class);
        service.setAvatarLifecycle(rejected);
        try {
            when(rejected.begin(anyLong(), anyString(), anyString(), anyLong())).thenThrow(
                    new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.INSUFFICIENT_STORAGE));
            assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> service.uploadAvatarBase64(USER, dataUri("image/png", PNG)));
            verify(storage, never()).resolve(anyString());
            verifyNoInteractions(avatarFiles);
            verify(users, never()).save(any());
        } catch (java.io.IOException e) { throw new AssertionError(e); }
    }

    @Test void failedAvatarDeletionRetainsOwnershipAndCanBeRetried() throws Exception {
        String url = service.uploadAvatarBase64(USER, dataUri("image/png", PNG));
        FileUpload row = owned.values().iterator().next();
        Path path = storage.fileOf(url);
        Files.delete(path);
        Files.createDirectory(path);
        Files.write(path.resolve("blocked"), PNG);
        service.deleteAvatar(USER);
        verify(avatarFiles, never()).delete(row);
        assertTrue(Files.exists(path.resolve("blocked")));
        Files.delete(path.resolve("blocked"));
        lifecycle.retire(url);
        verify(avatarFiles).delete(row);
        assertFalse(Files.exists(path));
    }

    @Test void publicCleanupReleasesOnlyAfterEveryMappedArtifactIsConfirmedAbsent() throws Exception {
        FileUploadRepository files = mock(FileUploadRepository.class);
        var ledger = mock(com.nexus.chat.service.PublicQuotaLedger.class);
        FileCleanupService cleanup = new FileCleanupService(files, users, mock(ChatRepository.class), storage, ledger);
        org.springframework.test.util.ReflectionTestUtils.setField(cleanup, "quotaEnabled", true);
        org.springframework.test.util.ReflectionTestUtils.setField(cleanup, "avatarLifecycle", lifecycle);
        FileUpload attachment = expired("2026/11/22/public-retry.png");
        attachment.setThumbnailPath("thumbnails/public-nonempty");
        Path thumbnail = storage.resolve(attachment.getThumbnailPath());
        Files.createDirectories(thumbnail);
        Files.write(thumbnail.resolve("child"), PNG);
        when(files.findByFileId(attachment.getFileId())).thenReturn(Optional.of(attachment));
        when(files.findByExpiresAtBefore(any())).thenReturn(List.of(attachment));
        when(files.findByUploadCompleteAndCreatedAtBefore(any(), any())).thenReturn(List.of());
        cleanup.cleanupExpiredFiles();
        verify(ledger).recoverUnboundAdmissions();
        verify(ledger, never()).releaseInactiveDeletedFile(anyString());
        verify(files, never()).delete(attachment);
        assertTrue(Files.exists(thumbnail.resolve("child")));
        Files.delete(thumbnail.resolve("child"));
        cleanup.cleanupExpiredFiles();
        assertTrue(Files.notExists(storage.resolve(attachment.getFilePath())));
        assertTrue(Files.notExists(thumbnail));
        var order = inOrder(ledger, files);
        order.verify(ledger).releaseInactiveDeletedFile(attachment.getFileId());
        order.verify(files).delete(attachment);
    }

    private FileUpload expired(String path) throws Exception {
        Path file = storage.resolve(path);
        Files.createDirectories(file.getParent());
        Files.write(file, PNG);
        FileUpload upload = new FileUpload();
        upload.setFileId(java.util.UUID.randomUUID().toString());
        upload.setUploaderId(USER);
        upload.setUploadComplete(true);
        upload.setFilePath(path);
        upload.setExpiresAt(LocalDateTime.now().minusDays(1));
        return upload;
    }
}
