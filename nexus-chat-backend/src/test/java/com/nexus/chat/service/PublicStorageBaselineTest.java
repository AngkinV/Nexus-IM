package com.nexus.chat.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** Isolated synthetic roots only. Written, NOT EXECUTED. */
class PublicStorageBaselineTest {
    @TempDir Path root;

    @Test void overlappingControlledRootsCountEveryPhysicalPathOnce() throws Exception {
        Path uploads = Files.createDirectories(root.resolve("uploads"));
        Path assets = Files.createDirectories(root.resolve("storage/companion-user-assets/7"));
        Path kb = Files.createDirectories(uploads.resolve("agent-kb/kb-fixture"));
        Files.write(uploads.resolve("avatar.png"), new byte[3]);
        Files.write(assets.resolve("motion.fbx"), new byte[5]);
        Files.write(kb.resolve("source.txt"), new byte[7]);
        PublicStorageBaseline baseline = new PublicStorageBaseline(List.of(root, uploads, assets, kb, root));
        assertEquals(15, baseline.measure());
        Files.write(kb.resolve("source.txt"), new byte[9]);
        assertEquals(17, baseline.measure(), "measurement is live, not a cached first-admission value");
    }

    @Test void missingRootsAreNotCreatedAndEmptyIsolationAddsNoProductionRoot() throws Exception {
        Path missing = root.resolve("missing");
        assertEquals(0, new PublicStorageBaseline(List.of(missing)).measure());
        assertTrue(Files.notExists(missing));
        assertEquals(0, new PublicStorageBaseline(List.of()).measure());
    }

    @Test void symbolicEntryFailsClosedWithoutReadingItsTarget() throws Exception {
        Path controlled = Files.createDirectories(root.resolve("controlled"));
        Path target = Files.write(root.resolve("synthetic-target"), new byte[11]);
        Files.createSymbolicLink(controlled.resolve("link"), target);
        assertThrows(IOException.class, () -> new PublicStorageBaseline(List.of(controlled)).measure());
    }

    @Test void sqlWorkspaceSnapshotIsPartOfBaselineAndFailureNeverBecomesZero() throws Exception {
        var jdbc = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var baseline = new PublicStorageBaseline(List.of());
        org.springframework.test.util.ReflectionTestUtils.setField(baseline, "jdbc", jdbc);
        String sql = "SELECT COALESCE(SUM(OCTET_LENGTH(w.attachments_json)+OCTET_LENGTH(w.tasks_json)+COALESCE((SELECT SUM(OCTET_LENGTH(u.file_bytes)) FROM agent_workspace_upload u WHERE u.workspace_id=w.id),0)),0) FROM agent_workspace w";
        Path locks = Path.of("storage/workspace-locks").toAbsolutePath().normalize();
        // The production-added lock root is explicitly synthetic absent; never read the real tree.
        try (var files = org.mockito.Mockito.mockStatic(Files.class)) {
            files.when(() -> Files.notExists(locks, LinkOption.NOFOLLOW_LINKS)).thenReturn(true);
            org.mockito.Mockito.when(jdbc.queryForObject(sql, Long.class)).thenReturn(37L);
            assertEquals(37L, baseline.measure());
            org.mockito.Mockito.when(jdbc.queryForObject(sql, Long.class)).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("synthetic SQL unavailable"));
            assertThrows(org.springframework.dao.DataAccessResourceFailureException.class, baseline::measure);
            org.mockito.Mockito.verify(jdbc, org.mockito.Mockito.times(2)).queryForObject(sql, Long.class);
            files.verify(() -> Files.walk(locks), org.mockito.Mockito.never());
        }
    }

    @Test void springKeepsTheConfiguredProductionConstructor() throws Exception {
        assertNotNull(PublicStorageBaseline.class.getConstructor(List.class, String.class, String.class)
                .getAnnotation(org.springframework.beans.factory.annotation.Autowired.class));
        assertNull(PublicStorageBaseline.class.getConstructor(List.class)
                .getAnnotation(org.springframework.beans.factory.annotation.Autowired.class));
    }
}
