package com.nexus.chat.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** One deployment-wide baseline for every admission path. Never writes or creates roots. */
@Component
public class PublicStorageBaseline {
    private final List<Path> roots;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Value("${companion.assets.models-dir:../nexus-chat-frontend/public/models}") private String sharedModels;
    @Value("${companion.assets.motions-dir:../nexus-chat-frontend/public/motions}") private String sharedMotions;
    @Value("${companion.assets.motions-config:../nexus-chat-frontend/public/motions/motions.json}") private String sharedMotionConfig;

    @org.springframework.beans.factory.annotation.Autowired
    public PublicStorageBaseline(
            @Value("${nexus.quota.storage-roots:uploads,storage}") List<String> configured,
            @Value("${nexus.uploads.dir:uploads}") String uploads,
            @Value("${companion.assets.user-dir:storage/companion-user-assets}") String userAssets) {
        this.pathsCheck(configured, uploads, userAssets);
        Set<Path> all = new LinkedHashSet<>();
        for (String root : configured) all.add(Path.of(root).toAbsolutePath().normalize());
        all.add(Path.of(uploads).toAbsolutePath().normalize());
        all.add(Path.of(userAssets).toAbsolutePath().normalize());
        // This is the actual KnowledgeBaseService source root; Python vectors are separate.
        all.add(Path.of("uploads/agent-kb").toAbsolutePath().normalize());
        roots = List.copyOf(all);
    }

    /** Explicit isolated roots for tests; Spring always uses the configured constructor above. */
    public PublicStorageBaseline(List<Path> roots) {
        if (roots == null || roots.stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("Missing controlled storage root");
        this.roots = roots.stream().map(p -> p.toAbsolutePath().normalize()).distinct().toList();
    }

    private void pathsCheck(List<String> configured, String uploads, String userAssets) {
        if (configured == null || uploads == null || userAssets == null
                || uploads.isBlank() || userAssets.isBlank()
                || configured.stream().anyMatch(p -> p == null || p.isBlank()))
            throw new IllegalArgumentException("Missing controlled storage root");
    }

    public long measure() throws IOException {
        long total = 0;
        Set<Path> counted = new HashSet<>();
        List<Path> actualRoots = new ArrayList<>(roots);
        if (sharedModels != null) actualRoots.add(Path.of(sharedModels).toAbsolutePath().normalize());
        if (sharedMotions != null) actualRoots.add(Path.of(sharedMotions).toAbsolutePath().normalize());
        if (sharedMotionConfig != null) actualRoots.add(Path.of(sharedMotionConfig).toAbsolutePath().normalize());
        if (jdbc != null) actualRoots.add(Path.of("storage/workspace-locks").toAbsolutePath().normalize());
        for (Path root : actualRoots) {
            if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) continue;
            try (var walk = Files.walk(root)) {
                var entries = walk.iterator();
                while (entries.hasNext()) {
                    Path entry = entries.next();
                    BasicFileAttributes attributes = Files.readAttributes(entry,
                            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attributes.isSymbolicLink()) throw new IOException("Unsafe storage entry");
                    if (attributes.isDirectory()) continue;
                    if (!attributes.isRegularFile()) throw new IOException("Unknown storage entry");
                    if (counted.add(entry.toRealPath()))
                        total = Math.addExact(total, attributes.size());
                }
            } catch (java.io.UncheckedIOException unavailable) {
                throw unavailable.getCause();
            }
        }
        // Workspace originals are database BLOBs, not files under any local root.
        // SQL failure must fail admission closed, never manufacture a zero baseline.
        if (jdbc != null) total = Math.addExact(total, jdbc.queryForObject(
                "SELECT COALESCE(SUM(OCTET_LENGTH(w.attachments_json)+OCTET_LENGTH(w.tasks_json)+COALESCE((SELECT SUM(OCTET_LENGTH(u.file_bytes)) FROM agent_workspace_upload u WHERE u.workspace_id=w.id),0)),0) FROM agent_workspace w", Long.class));
        return total;
    }
}
