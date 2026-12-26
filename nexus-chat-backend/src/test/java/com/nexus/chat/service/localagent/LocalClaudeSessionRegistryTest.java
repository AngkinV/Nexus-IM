package com.nexus.chat.service.localagent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LocalClaudeSessionRegistryTest {
    private static final String INSTANCE = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
    @TempDir Path home;
    private Map<String, Object> record(String epoch) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("version", 1); value.put("sessionId", "real-fixture-session"); value.put("pid", 120);
        value.put("processStartEpochSeconds", 1000); value.put("instanceId", INSTANCE); value.put("generation", 7);
        value.put("firstSeenAtMs", 1000100); value.put("observedAtMs", 1000200); value.put("event", "SessionStart");
        value.put("source", "resume"); value.put("authorizationEpoch", epoch); return value;
    }
    private String name() { return LocalDiscoveryAccessService.sha256("real-fixture-session\n120\n1000") + ".json"; }

    @Test void onlyOwnedConsentEpochAndStrictMetadataFieldsAreRead() throws Exception {
        var f = new LocalDiscoveryTestSupport(home); String epoch = f.grant();
        var registry = new LocalClaudeSessionRegistry(f.files, f.mapper);
        assertThrows(LocalClaudeSessionRegistry.SetupRequired.class, () -> registry.read(epoch));
        f.write("claude/hook-state.json", Map.of("version", 1, "enabled", true, "authorizationEpoch", epoch));
        f.write("claude/sessions/" + name(), record(epoch));
        var rows = registry.read(epoch);
        assertEquals(1, rows.size()); assertEquals("real-fixture-session", rows.get(0).sessionId()); assertEquals(120, rows.get(0).pid());
        assertEquals(INSTANCE, rows.get(0).instanceId()); assertEquals(7, rows.get(0).generation());
        assertThrows(LocalClaudeSessionRegistry.SetupRequired.class, () -> registry.read("other-epoch"));
    }

    @Test void revokedOrMismatchedSourceConsentDoesNotReturnStaleSessions() throws Exception {
        var f = new LocalDiscoveryTestSupport(home); String epoch = f.grant();
        var registry = new LocalClaudeSessionRegistry(f.files, f.mapper);
        f.write("claude/hook-state.json", Map.of("version", 1, "enabled", true, "authorizationEpoch", epoch));
        f.write("claude/sessions/" + name(), record("old-epoch"));
        assertTrue(registry.read(epoch).isEmpty());
        assertThrows(LocalClaudeSessionRegistry.SetupRequired.class, () -> registry.read("other-epoch"));
        f.write("claude/hook-state.json", Map.of("version", 1, "enabled", false, "authorizationEpoch", epoch));
        assertThrows(LocalClaudeSessionRegistry.SetupRequired.class, () -> registry.read(epoch));
    }

    @Test void contentFieldsBadIdentitySymlinksAndPermissiveFilesAreRejected() throws Exception {
        var f = new LocalDiscoveryTestSupport(home); String epoch = f.grant();
        var registry = new LocalClaudeSessionRegistry(f.files, f.mapper);
        f.write("claude/hook-state.json", Map.of("version", 1, "enabled", true, "authorizationEpoch", epoch));
        var value = record(epoch); value.put("prompt", "fixture content must not be retained");
        f.write("claude/sessions/" + name(), value);
        assertThrows(java.io.IOException.class, () -> registry.read(epoch));
        f.write("claude/sessions/" + name(), record(epoch));
        Path file = f.files.path("claude/sessions/" + name());
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertThrows(java.io.IOException.class, () -> registry.read(epoch));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        Path alias = home.resolve("fixture-alias.json"); Files.move(file, alias); Files.createSymbolicLink(file, alias);
        assertThrows(java.io.IOException.class, () -> registry.read(epoch));
    }

    @Test void boundedEntryCountAndRegistryDirectorySymlinksFailClosed() throws Exception {
        var f = new LocalDiscoveryTestSupport(home); String epoch = f.grant();
        var registry = new LocalClaudeSessionRegistry(f.files, f.mapper);
        f.write("claude/hook-state.json", Map.of("version", 1, "enabled", true, "authorizationEpoch", epoch));
        for (int i = 0; i < 65; i++) f.write("claude/sessions/" + String.format("%064x", i) + ".json", Map.of("version", 1));
        assertThrows(java.io.IOException.class, () -> registry.read(epoch));
        Path sessions = f.files.path("claude/sessions"), moved = home.resolve("fixture-sessions");
        Files.move(sessions, moved); Files.createSymbolicLink(sessions, moved);
        assertThrows(java.io.IOException.class, () -> registry.read(epoch));
    }
}
