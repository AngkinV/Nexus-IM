package com.nexus.chat.service.localagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.NativeProcessMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real fixed-path reader and DTO/Jackson, using only synthetic private metadata and handles. */
class LocalCodexSessionRegistryTest {
    private static final String OTHER_EPOCH = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
    private static final String USER = ProcessHandle.current().info().user().orElseThrow();
    @TempDir Path home;

    @Test
    void missingCodexDirectoryAndRegistryAreOptionalAndNeverCreateMetadata() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant();
        Files.delete(directory().resolve("sessions")); Files.delete(directory());
        var reader = reader(fixture);
        assertTrue(reader.read(epoch).isEmpty());
        assertFalse(Files.exists(directory()));
        createDirectory();
        assertTrue(reader.read(epoch).isEmpty());
        assertFalse(Files.exists(filename()));
    }

    @Test
    void sharedActualWriterContractFlowsThroughRealReaderServiceAndJacksonWithoutAnyProcessBinding() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant();
        fixture.write("claude/hook-state.json", java.util.Map.of("version", 1, "enabled", true, "authorizationEpoch", epoch));
        createDirectory();
        ObjectNode metadata = sharedMetadata(fixture, epoch);
        write(fixture, metadata);
        var records = reader(fixture).read(epoch);
        assertEquals(1, records.size());
        var record = records.get(0);
        assertEquals(17, record.generation());
        assertEquals("SessionEnd", record.event(), "End remains an observation candidate, not confirmed completion");
        assertNull(record.startSource());
        String digest = metadata.path("records").get(0).path("sessionId").textValue();
        assertEquals(LocalDiscoveryAccessService.sha256("codex\n41\n" + digest + "\n" +
                record.instanceId() + "\n17"), record.id());
        assertThrows(UnsupportedOperationException.class, () -> records.clear());

        ProcessHandle codex = mock(ProcessHandle.class);
        ProcessHandle.Info info = mock(ProcessHandle.Info.class);
        when(codex.info()).thenReturn(info); when(codex.pid()).thenReturn(3102L); when(codex.isAlive()).thenReturn(true);
        when(info.user()).thenReturn(Optional.of(USER)); when(info.command()).thenReturn(Optional.of("/synthetic/bin/codex"));
        when(info.startInstant()).thenReturn(Optional.of(Instant.ofEpochSecond(1000)));
        var service = new LocalAgentDiscoveryService(true, () -> Stream.of(codex), () -> USER,
                new LocalClaudeSessionRegistry(fixture.files, fixture.mapper), new LocalPiSessionRegistry(fixture.files, fixture.mapper),
                reader(fixture), Clock.fixed(Instant.ofEpochMilli(1_010_000), ZoneOffset.UTC),
                pid -> { throw new AssertionError("Codex must not use Claude PID lookup"); },
                pid -> { throw new AssertionError("Codex must not use Pi PID lookup"); },
                pid -> { throw new AssertionError("Legacy metadata must not bind a Codex PID"); },
                pid -> { throw new AssertionError("Legacy metadata has no native birth proof"); });
        var response = service.discoverAuthorized(epoch);
        assertEquals("ready", response.status());
        assertTrue(response.processes().isEmpty(), "An inventory-only executable is not a verified process for legacy metadata");
        assertEquals(1, response.sessions().size());
        var session = response.sessions().get(0);
        assertEquals("codex", session.agentKind()); assertEquals("codex-hook", session.source());
        assertEquals(record.id(), session.id()); assertEquals("unmatched", session.lifecycle());
        assertEquals("unknown", session.taskState()); assertNull(session.sessionId()); assertNull(session.processId());
        assertFalse(session.processAlive()); assertTrue(session.observationOnly()); assertTrue(session.capabilities().isEmpty());
        assertEquals(epoch, session.authorizationEpoch()); assertEquals(epoch, response.authorizationEpoch());
        JsonNode json = fixture.mapper.readTree(fixture.mapper.writeValueAsBytes(response));
        assertTrue(json.path("sessions").get(0).path("sessionId").isNull());
        assertTrue(json.path("sessions").get(0).path("processId").isNull());
        assertEquals(epoch, json.path("sessions").get(0).path("authorizationEpoch").textValue());
        assertFalse(json.has("accountId")); assertFalse(json.toString().contains(digest));
        assertFalse(json.toString().contains("synthetic-codex-session"));
        verify(info, never()).arguments(); verify(info, never()).commandLine();
    }

    @Test
    void nativeBirthProofReturnsOneVerifiedProcessAndTheRealSessionIdentity() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant(); writeNativeSession(fixture, epoch);
        var proof = nativeProof();
        var response = nativeService(fixture, nativeProcess(USER), Optional.of(proof)).discoverAuthorized(epoch);
        assertEquals("ready", response.status()); assertEquals(1, response.processes().size());
        assertEquals(1, response.sessions().size());
        var process = response.processes().get(0); var session = response.sessions().get(0);
        assertEquals("3102@1000.123456000", process.id()); assertTrue(process.processAlive());
        assertEquals("codex", process.agentKind()); assertTrue(process.capabilities().isEmpty());
        assertEquals("native-codex-session", session.sessionId()); assertEquals(process.id(), session.processId());
        assertEquals("live", session.lifecycle()); assertTrue(session.processAlive());
        assertEquals(epoch, session.authorizationEpoch()); assertEquals(epoch, response.authorizationEpoch());
        assertTrue(session.observationOnly()); assertTrue(session.capabilities().isEmpty());
    }

    @Test
    void nativeSessionWithoutBirthProofDoesNotPromoteAnAliveHandleToVerified() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant(); writeNativeSession(fixture, epoch);
        var response = nativeService(fixture, nativeProcess(USER), Optional.empty()).discoverAuthorized(epoch);
        assertTrue(response.processes().isEmpty()); assertEquals(1, response.sessions().size());
        var session = response.sessions().get(0);
        assertEquals("native-codex-session", session.sessionId()); assertEquals("live", session.lifecycle());
        assertFalse(session.processAlive()); assertNull(session.processId()); assertTrue(session.capabilities().isEmpty());
    }

    @Test
    void sameMillisecondPidReuseFailsTheExactNativeBirthBinding() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant(); writeNativeSession(fixture, epoch);
        var original = nativeProof();
        var replacement = new NativeProcessMetadata(original.pid(), original.uid(), original.startEpochSeconds(),
                123457000, original.executable(), original.executablePath());
        var response = nativeService(fixture, nativeProcess(USER), Optional.of(replacement)).discoverAuthorized(epoch);
        assertTrue(response.processes().isEmpty()); assertEquals(1, response.sessions().size());
        assertFalse(response.sessions().get(0).processAlive()); assertNull(response.sessions().get(0).processId());
    }

    @Test
    void nativeRecordFromAnotherOsUserIsNotVerified() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant(); writeNativeSession(fixture, epoch);
        var response = nativeService(fixture, nativeProcess("synthetic-other-os-user"), Optional.of(nativeProof())).discoverAuthorized(epoch);
        assertTrue(response.processes().isEmpty()); assertEquals(1, response.sessions().size());
        assertFalse(response.sessions().get(0).processAlive()); assertNull(response.sessions().get(0).processId());
    }

    @Test
    void disabledNativeStateNeverFallsBackToLegacyDiagnosticRecords() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant(); createDirectory(); write(fixture, sharedMetadata(fixture, epoch));
        byte[] legacy = Files.readAllBytes(filename());
        fixture.write("codex/monitor-state.json", Map.of("version", 1, "enabled", false,
                "authorizationEpoch", epoch, "hookProfile", "codex-hooks-json-0.173.0"));
        assertTrue(reader(fixture).read(epoch).isEmpty());
        assertArrayEquals(legacy, Files.readAllBytes(filename()));
    }

    @Test
    void currentAccountEpochAndRevocationHideOldMetadataRatherThanLeakingItsIdentity() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant(); createDirectory();
        ObjectNode state = sharedMetadata(fixture, epoch);
        write(fixture, state);
        assertTrue(reader(fixture).read(OTHER_EPOCH).isEmpty());
        state.put("authorizationEpoch", OTHER_EPOCH);
        ((ObjectNode) state.path("records").get(0)).put("authorizationEpoch", OTHER_EPOCH);
        write(fixture, state); assertTrue(reader(fixture).read(epoch).isEmpty());
        state = sharedMetadata(fixture, epoch); state.put("accountId", "42");
        ((ObjectNode) state.path("records").get(0)).put("accountId", "42");
        write(fixture, state); assertTrue(reader(fixture).read(epoch).isEmpty());
        write(fixture, sharedMetadata(fixture, epoch));
        var grant = (ObjectNode) fixture.server();
        grant.putNull("owner"); grant.putNull("device"); grant.putNull("authorizationEpoch");
        fixture.write("server.json", grant);
        assertTrue(reader(fixture).read(epoch).isEmpty());
    }

    @Test
    void malformedOrContentBearingCodexRowsFailClosedWithOneFixedContentFreeCode() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant(); createDirectory();
        for (String field : List.of("cwd", "prompt", "last_assistant", "transcript_path", "model", "unexpected")) {
            ObjectNode state = sharedMetadata(fixture, epoch);
            ((ObjectNode) state.path("records").get(0)).put(field, "synthetic-private-content");
            write(fixture, state); unavailable(reader(fixture), epoch);
        }
        for (String[] change : List.of(new String[]{"lifecycle", "live"}, new String[]{"lifecycle", "ended"},
                new String[]{"taskState", "running"}, new String[]{"source", "pi-monitor"},
                new String[]{"accountId", "42"}, new String[]{"authorizationEpoch", OTHER_EPOCH},
                new String[]{"sessionId", "raw-private-id"}, new String[]{"instanceId", "invalid"},
                new String[]{"event", "Stop"})) {
            ObjectNode state = sharedMetadata(fixture, epoch);
            ((ObjectNode) state.path("records").get(0)).put(change[0], change[1]);
            write(fixture, state); unavailable(reader(fixture), epoch);
        }
        ObjectNode state = sharedMetadata(fixture, epoch);
        ((ObjectNode) state.path("records").get(0)).put("generation", 9_007_199_254_740_992L);
        write(fixture, state); unavailable(reader(fixture), epoch);
        state = sharedMetadata(fixture, epoch);
        ((ObjectNode) state.path("records").get(0)).put("processId", "3102@1000.0");
        write(fixture, state); unavailable(reader(fixture), epoch);
        state = sharedMetadata(fixture, epoch);
        ((ObjectNode) state.path("records").get(0)).withArray("capabilities").add("send");
        write(fixture, state); unavailable(reader(fixture), epoch);
    }

    @Test
    void legacyPositiveFieldsRejectMissingNonIntegralUnsafeOrNonPositiveValues() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant(); createDirectory();
        ObjectNode limit = sharedMetadata(fixture, epoch);
        ((ObjectNode) limit.path("records").get(0)).put("generation", 9_007_199_254_740_991L);
        write(fixture, limit);
        assertEquals(9_007_199_254_740_991L, reader(fixture).read(epoch).get(0).generation());
        for (String field : List.of("generation", "firstSeenAtMs", "observedAtMs")) {
            ObjectNode missing = sharedMetadata(fixture, epoch);
            ((ObjectNode) missing.path("records").get(0)).remove(field);
            write(fixture, missing); unavailable(reader(fixture), epoch);
            for (String literal : List.of("null", "\"17\"", "1.0", "1.5", "0", "-1",
                    "9007199254740992", "9223372036854775808")) {
                ObjectNode invalid = sharedMetadata(fixture, epoch);
                ((ObjectNode) invalid.path("records").get(0)).set(field, fixture.mapper.readTree(literal));
                write(fixture, invalid); unavailable(reader(fixture), epoch);
            }
        }
    }

    @Test
    void duplicateIdentityJsonKeysTrailingValuesAndWrongRootSchemaAreRejected() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant(); createDirectory();
        ObjectNode state = sharedMetadata(fixture, epoch);
        ((ArrayNode) state.path("records")).add(state.path("records").get(0).deepCopy());
        write(fixture, state); unavailable(reader(fixture), epoch);
        String original = fixture.mapper.writeValueAsString(sharedMetadata(fixture, epoch));
        for (String json : List.of(original.replaceFirst("\"version\":1", "\"version\":1,\"version\":1"),
                original + " {}", "null", "[]", "{\"version\":1}")) {
            writeBytes(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            unavailable(reader(fixture), epoch);
        }
    }

    @Test
    void recordCountAndFileSizeBoundsAreEnforcedWithoutPartialCodexSuccess() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant(); createDirectory();
        ObjectNode state = sharedMetadata(fixture, epoch);
        ArrayNode records = (ArrayNode) state.path("records");
        JsonNode original = records.get(0).deepCopy();
        for (int index = 1; index <= LocalCodexSessionRegistry.MAX_ENTRIES; index++) {
            ObjectNode row = original.deepCopy();
            row.put("sessionId", String.format("%064x", index));
            records.add(row);
        }
        write(fixture, state); unavailable(reader(fixture), epoch);
        writeBytes(new byte[LocalCodexSessionRegistry.MAX_REGISTRY_BYTES + 1]);
        unavailable(reader(fixture), epoch);
    }

    @Test
    void symlinkHardlinkPermissionsAndWrongOsOwnerAreRejectedBeforeReturningAnyRecord() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant(); createDirectory();
        write(fixture, sharedMetadata(fixture, epoch));
        byte[] original = Files.readAllBytes(filename());
        Path victim = home.resolve("synthetic-victim");
        Files.writeString(victim, "synthetic-victim-content");
        Files.delete(filename()); Files.createSymbolicLink(filename(), victim);
        unavailable(reader(fixture), epoch);
        assertEquals("synthetic-victim-content", Files.readString(victim));
        Files.delete(filename()); writeBytes(original);
        Path link = home.resolve("synthetic-hardlink");
        Files.createLink(link, filename()); unavailable(reader(fixture), epoch); Files.delete(link);
        Files.setPosixFilePermissions(filename(), PosixFilePermissions.fromString("rw-r--r--"));
        unavailable(reader(fixture), epoch);
        Files.setPosixFilePermissions(filename(), PosixFilePermissions.fromString("rw-------"));
        Files.setPosixFilePermissions(directory(), PosixFilePermissions.fromString("rwxr-xr-x"));
        unavailable(reader(fixture), epoch);
        Files.setPosixFilePermissions(directory(), PosixFilePermissions.fromString("rwx------"));
        Path nexus = home.resolve(".nexus");
        Files.setPosixFilePermissions(nexus, PosixFilePermissions.fromString("rwxr-xr-x"));
        unavailable(reader(fixture), epoch);
        Files.setPosixFilePermissions(nexus, PosixFilePermissions.fromString("rwx------"));
        unavailable(new LocalCodexSessionRegistry(new LocalDiscoveryFiles(home, "synthetic-other-os-user"), fixture.mapper), epoch);
    }

    @Test
    void directorySymlinkNeverSearchesAnotherMetadataRoot() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant();
        Path victim = home.resolve("synthetic-other-directory");
        Files.createDirectory(victim);
        Files.delete(directory().resolve("sessions")); Files.delete(directory());
        Files.createSymbolicLink(directory(), victim);
        unavailable(reader(fixture), epoch);
        try (var entries = Files.list(victim)) { assertTrue(entries.findAny().isEmpty()); }
    }

    @Test
    void changedCurrentGrantDuringReadRejectsTheWholeOptionalSnapshot() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant(); createDirectory();
        write(fixture, sharedMetadata(fixture, epoch));
        LocalDiscoveryFiles files = spy(fixture.files);
        var changed = (ObjectNode) fixture.server(); changed.put("authorizationEpoch", OTHER_EPOCH);
        byte[] changedBytes = fixture.mapper.writeValueAsBytes(changed);
        AtomicInteger reads = new AtomicInteger();
        doAnswer(call -> reads.incrementAndGet() == 2 ? changedBytes : call.callRealMethod())
                .when(files).read("server.json", 16384);
        unavailable(new LocalCodexSessionRegistry(files, fixture.mapper), epoch);
        assertEquals(2, reads.get());
    }

    private LocalCodexSessionRegistry reader(LocalDiscoveryTestSupport fixture) {
        return new LocalCodexSessionRegistry(fixture.files, fixture.mapper);
    }

    private static void unavailable(LocalCodexSessionRegistry reader, String epoch) {
        IOException failure = assertThrows(IOException.class, () -> reader.read(epoch));
        assertNull(failure.getCause(), "Diagnostics must not retain private OS exceptions");
        String code = failure.getMessage();
        if (!LocalCodexSessionRegistry.UNAVAILABLE_CODE.equals(code)) {
            var service = new LocalAgentDiscoveryService(true, Stream::empty, () -> USER, null, null, reader,
                    Clock.fixed(Instant.ofEpochMilli(1_010_000), ZoneOffset.UTC), pid -> Optional.empty(),
                    pid -> Optional.empty(), pid -> Optional.empty(), pid -> Optional.empty());
            var response = service.discoverAuthorized(epoch);
            assertEquals("degraded", response.status()); assertTrue(response.processes().isEmpty()); assertTrue(response.sessions().isEmpty());
            assertEquals(1, response.observationErrors().size()); code = response.observationErrors().get(0).code();
        }
        assertEquals(LocalCodexSessionRegistry.UNAVAILABLE_CODE, code);
        assertFalse(failure.getMessage().contains("synthetic"));
    }

    private ObjectNode sharedMetadata(LocalDiscoveryTestSupport fixture, String epoch) throws Exception {
        try (var input = getClass().getResourceAsStream("/local-agent-discovery/wire-contract.json")) {
            assertNotNull(input);
            ObjectNode state = fixture.mapper.readTree(input).path("codexMetadata").deepCopy();
            assertTrue(state.isObject(), "The shared real-writer synthetic contract must be present");
            state.put("authorizationEpoch", epoch);
            for (JsonNode row : state.path("records")) ((ObjectNode) row).put("authorizationEpoch", epoch);
            return state;
        }
    }

    private void createDirectory() throws IOException {
        Files.createDirectories(directory(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private void writeNativeSession(LocalDiscoveryTestSupport fixture, String epoch) throws Exception {
        fixture.write("codex/monitor-state.json", Map.of("version", 1, "enabled", true,
                "authorizationEpoch", epoch, "hookProfile", "codex-hooks-json-0.173.0"));
        ObjectNode row = fixture.mapper.createObjectNode();
        row.put("version", 1); row.put("sessionId", "native-codex-session"); row.put("pid", 3102);
        row.put("processStartEpochSeconds", 1000); row.put("processStartNanos", 123456000);
        row.put("instanceId", "cccccccc-cccc-4ccc-8ccc-cccccccccccc"); row.put("generation", 17);
        row.put("firstSeenAtMs", 1_000_200); row.put("observedAtMs", 1_000_210); row.put("eventStartedAtUs", 1_000_210_000);
        row.put("event", "SessionStart"); row.put("source", "startup"); row.put("authorizationEpoch", epoch);
        String key = LocalDiscoveryAccessService.sha256("native-codex-session\n3102\n1000.123456000");
        fixture.write("codex/sessions/" + key + ".json", row);
    }

    private NativeProcessMetadata nativeProof() throws IOException {
        return new NativeProcessMetadata(3102, ((Number) Files.getAttribute(home, "unix:uid")).longValue(),
                1000, 123456000, "codex", "/synthetic/bin/codex");
    }

    private static ProcessHandle nativeProcess(String owner) {
        ProcessHandle process = mock(ProcessHandle.class); ProcessHandle.Info info = mock(ProcessHandle.Info.class);
        when(process.pid()).thenReturn(3102L); when(process.isAlive()).thenReturn(true); when(process.info()).thenReturn(info);
        when(info.user()).thenReturn(Optional.of(owner)); when(info.command()).thenReturn(Optional.of("/synthetic/bin/codex"));
        when(info.startInstant()).thenReturn(Optional.of(Instant.ofEpochSecond(1000, 123000000)));
        return process;
    }

    private LocalAgentDiscoveryService nativeService(LocalDiscoveryTestSupport fixture, ProcessHandle process,
                                                     Optional<NativeProcessMetadata> proof) {
        return new LocalAgentDiscoveryService(true, Stream::empty, () -> USER,
                new LocalClaudeSessionRegistry(fixture.files, fixture.mapper), new LocalPiSessionRegistry(fixture.files, fixture.mapper),
                reader(fixture), Clock.fixed(Instant.ofEpochMilli(1_010_000), ZoneOffset.UTC),
                pid -> { throw new AssertionError("Codex must not use Claude PID lookup"); },
                pid -> { throw new AssertionError("Codex must not use Pi PID lookup"); },
                pid -> { assertEquals(3102, pid); return Optional.of(process); },
                pid -> { assertEquals(3102, pid); return proof; });
    }
    private Path directory() { return home.resolve(".nexus/local-agent-discovery/codex"); }
    private Path filename() { return directory().resolve("registry.json"); }
    private void write(LocalDiscoveryTestSupport fixture, JsonNode state) throws Exception {
        writeBytes(fixture.mapper.writeValueAsBytes(state));
    }
    private void writeBytes(byte[] bytes) throws IOException {
        if (!Files.exists(filename())) Files.createFile(filename(),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.write(filename(), bytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
    }
}
