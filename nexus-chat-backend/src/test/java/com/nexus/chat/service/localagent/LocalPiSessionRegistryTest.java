package com.nexus.chat.service.localagent;

import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.DiscoveryResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LocalPiSessionRegistryTest {
    private static final String INSTANCE = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
    private static final long PROCESS_START = 1000;
    private static final long FIRST_SEEN = 1_000_100;
    private static final String USER = ProcessHandle.current().info().user().orElseThrow();

    @TempDir Path home;

    @Test
    void absentPiDirectoryAndMissingInstallStateAreAnOptionalEmptyProduct() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant();
        var registry = new LocalPiSessionRegistry(fixture.files, fixture.mapper);

        assertFalse(Files.exists(home.resolve(".nexus/local-agent-discovery/pi")));
        assertTrue(registry.read(epoch).isEmpty());
        Files.createDirectory(home.resolve(".nexus/local-agent-discovery/pi"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        assertTrue(registry.read(epoch).isEmpty());
    }

    @Test
    void readsOnlyTheCurrentEnabledEpochAndPreservesSeparateTaskMetadata() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant();
        createPiDirectories();
        writeState(fixture, true, epoch);
        writeRecord(fixture, record("fixture-session", 120, "agent_start", null, "running", 2, epoch));
        writeRecord(fixture, record("stale-session", 121, "agent_start", null, "running", 2,
                "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"));

        writeState(fixture, false, epoch);
        assertTrue(new LocalPiSessionRegistry(fixture.files, fixture.mapper).read(epoch).isEmpty());
        writeState(fixture, true, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
        assertTrue(new LocalPiSessionRegistry(fixture.files, fixture.mapper).read(epoch).isEmpty());
        writeState(fixture, true, epoch);
        var rows = new LocalPiSessionRegistry(fixture.files, fixture.mapper).read(epoch);

        assertEquals(1, rows.size());
        assertEquals("fixture-session", rows.get(0).sessionId());
        assertEquals("running", rows.get(0).taskState());
        assertEquals("agent_start", rows.get(0).event());
        assertEquals(120, rows.get(0).pid());
        assertEquals(INSTANCE, rows.get(0).instanceId());
        assertEquals(1, rows.get(0).generation());
    }

    @Test
    void rejectsUnlistedContentAndUnsafeEntries() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant();
        createPiDirectories();
        writeState(fixture, true, epoch);
        var content = record("fixture-session", 120, "agent_start", null, "running", 2, epoch);
        content.put("cwd", "/fixture/private");
        writeRecord(fixture, content);
        var registry = new LocalPiSessionRegistry(fixture.files, fixture.mapper);
        assertThrows(java.io.IOException.class, () -> registry.read(epoch));

        Path file = home.resolve(".nexus/local-agent-discovery/pi/sessions/"
                + sessionKey("fixture-session", 120, PROCESS_START) + ".json");
        Files.delete(file);
        Files.writeString(file.getParent().resolve("unexpected.tmp"), "fixture");
        assertThrows(java.io.IOException.class, () -> registry.read(epoch));
    }

    @Test
    void missingPiInstallationDoesNotBreakAnAuthorizedClaudeSnapshot() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant();
        enableClaudeRegistry(fixture, epoch);
        String sessionId = "fixture-claude-session";
        writeClaudeRecord(fixture, sessionId, 120, epoch);
        ProcessHandle claude = process(120, true, USER, Instant.ofEpochSecond(PROCESS_START));
        when(claude.info().command()).thenReturn(Optional.of("/opt/bin/claude"));
        var service = service(fixture, () -> Stream.of(claude), pid -> {
            throw new AssertionError("Pi process lookup should not run without Pi metadata");
        });

        DiscoveryResponse result = service.discoverAuthorized(epoch);

        assertEquals("ready", result.status());
        assertEquals(1, result.sessions().size());
        assertEquals("claude-code", result.sessions().get(0).agentKind());
        assertEquals("live", result.sessions().get(0).lifecycle());
        assertFalse(Files.exists(home.resolve(".nexus/local-agent-discovery/pi")));
    }

    @Test
    void onlyLooksUpTheRegisteredPiPidAndKeepsLivenessSeparateFromTaskState() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant();
        enableClaudeRegistry(fixture, epoch);
        createPiDirectories();
        writeState(fixture, true, epoch);
        writeRecord(fixture, record("fixture-session", 120, "agent_start", null, "running", 2, epoch));

        ProcessHandle registeredPi = process(120, true, USER, Instant.ofEpochSecond(PROCESS_START));
        ProcessHandle unrelatedNode = process(920, true, USER, Instant.ofEpochSecond(PROCESS_START));
        when(unrelatedNode.info().command()).thenReturn(Optional.of("/usr/local/bin/node"));
        List<Long> lookups = new ArrayList<>();
        var service = service(fixture, () -> Stream.of(unrelatedNode), pid -> {
            lookups.add(pid);
            return pid == 120 ? Optional.of(registeredPi) : Optional.empty();
        });

        DiscoveryResponse result = service.discoverAuthorized(epoch);

        assertEquals(List.of(120L), lookups);
        assertEquals(1, result.processes().size());
        assertEquals("pi-cli", result.processes().get(0).agentKind());
        assertEquals(1, result.sessions().size());
        var session = result.sessions().get(0);
        assertEquals("pi-cli", session.agentKind());
        assertEquals("fixture-session", session.sessionId());
        assertEquals("live", session.lifecycle());
        assertTrue(session.processAlive());
        assertEquals("running", session.taskState());
        assertEquals(INSTANCE, session.instanceId());
        assertEquals(1, session.lifecycleGeneration());
        assertTrue(session.capabilities().isEmpty());
        assertTrue(session.observationOnly());
        verify(registeredPi.info(), never()).arguments();
        verify(registeredPi.info(), never()).commandLine();
        verify(registeredPi.info(), never()).command();
    }

    @Test
    void shutdownIsStickyAcrossDuplicateLateTaskRecordsForTheSameProductGeneration() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant();
        enableClaudeRegistry(fixture, epoch);
        createPiDirectories();
        writeState(fixture, true, epoch);
        writeRecord(fixture, record("fixture-session", 210, "session_shutdown", "quit", "ended", 2, epoch));
        var late = record("fixture-session", 211, "agent_start", null, "running", 99, epoch);
        late.put("observedAtMs", FIRST_SEEN + 500);
        writeRecord(fixture, late);

        ProcessHandle shutdownProcess = process(210, true, USER, Instant.ofEpochSecond(PROCESS_START));
        List<Long> lookups = new ArrayList<>();
        var service = service(fixture, Stream::empty, pid -> {
            lookups.add(pid);
            return pid == 210 ? Optional.of(shutdownProcess) : Optional.empty();
        });

        DiscoveryResponse result = service.discoverAuthorized(epoch);

        assertEquals(1, result.sessions().size());
        var session = result.sessions().get(0);
        assertEquals("ended", session.lifecycle());
        assertEquals("ended", session.taskState());
        assertEquals("session_shutdown", session.event());
        assertNull(session.sessionId());
        assertTrue(session.processAlive());
        assertEquals(List.of(210L), lookups);
    }

    @Test
    void wrongRegisteredProcessOwnerOrBirthSecondCannotMakeTheSessionLive() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant();
        enableClaudeRegistry(fixture, epoch);
        createPiDirectories();
        writeState(fixture, true, epoch);
        writeRecord(fixture, record("wrong-owner", 310, "agent_start", null, "running", 2, epoch));
        var second = record("wrong-start", 311, "agent_start", null, "running", 2, epoch);
        second.put("instanceId", "cccccccc-cccc-4ccc-8ccc-cccccccccccc");
        writeRecord(fixture, second);

        ProcessHandle wrongOwner = process(310, true, "other-user", Instant.ofEpochSecond(PROCESS_START));
        ProcessHandle wrongStart = process(311, true, USER, Instant.ofEpochSecond(PROCESS_START + 1));
        var service = service(fixture, Stream::empty, pid -> pid == 310 ? Optional.of(wrongOwner)
                : pid == 311 ? Optional.of(wrongStart) : Optional.empty());

        DiscoveryResponse result = service.discoverAuthorized(epoch);

        assertTrue(result.processes().isEmpty());
        assertEquals(2, result.sessions().size());
        assertTrue(result.sessions().stream().allMatch(row -> row.agentKind().equals("pi-cli")));
        assertTrue(result.sessions().stream().allMatch(row -> row.lifecycle().equals("unmatched")));
        assertTrue(result.sessions().stream().allMatch(row -> !row.processAlive()));
        assertTrue(result.sessions().stream().allMatch(row -> row.sessionId() == null));
        assertTrue(result.sessions().stream().allMatch(row -> row.taskState().equals("running")));
    }

    private void createPiDirectories() throws Exception {
        Path base = home.resolve(".nexus/local-agent-discovery/pi");
        var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        Files.createDirectory(base, mode);
        Files.createDirectory(base.resolve("sessions"), mode);
    }

    private static void writeState(LocalDiscoveryTestSupport fixture, boolean enabled, String epoch) throws Exception {
        fixture.write("pi/monitor-state.json", Map.of("version", 1, "enabled", enabled, "authorizationEpoch", epoch));
    }

    private static void enableClaudeRegistry(LocalDiscoveryTestSupport fixture, String epoch) throws Exception {
        fixture.write("claude/hook-state.json", Map.of("version", 1, "enabled", true, "authorizationEpoch", epoch));
    }

    private static void writeClaudeRecord(LocalDiscoveryTestSupport fixture, String sessionId, long pid,
                                          String epoch) throws Exception {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("version", 1);
        value.put("sessionId", sessionId);
        value.put("pid", pid);
        value.put("processStartEpochSeconds", PROCESS_START);
        value.put("instanceId", "dddddddd-dddd-4ddd-8ddd-dddddddddddd");
        value.put("generation", 1);
        value.put("firstSeenAtMs", FIRST_SEEN);
        value.put("observedAtMs", FIRST_SEEN + 100);
        value.put("event", "SessionStart");
        value.put("source", "startup");
        value.put("authorizationEpoch", epoch);
        fixture.write("claude/sessions/" + sessionKey(sessionId, pid, PROCESS_START) + ".json", value);
    }

    private static Map<String, Object> record(String sessionId, long pid, String event, String reason,
                                               String taskState, long sequence, String epoch) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("version", 1);
        value.put("agentKind", "pi-cli");
        value.put("sessionId", sessionId);
        value.put("pid", pid);
        value.put("processStartEpochSeconds", PROCESS_START);
        value.put("instanceId", INSTANCE);
        value.put("generation", 1);
        value.put("firstSeenAtMs", FIRST_SEEN);
        value.put("observedAtMs", FIRST_SEEN + 100);
        value.put("event", event);
        value.put("startReason", "startup");
        value.put("reason", reason);
        value.put("taskState", taskState);
        value.put("sequence", sequence);
        value.put("authorizationEpoch", epoch);
        return value;
    }

    private static void writeRecord(LocalDiscoveryTestSupport fixture, Map<String, Object> value) throws Exception {
        String name = sessionKey((String) value.get("sessionId"), (long) value.get("pid"), PROCESS_START) + ".json";
        fixture.write("pi/sessions/" + name, value);
    }

    private static String sessionKey(String sessionId, long pid, long start) {
        return LocalDiscoveryAccessService.sha256(sessionId + "\n" + pid + "\n" + start);
    }

    private static LocalAgentDiscoveryService service(LocalDiscoveryTestSupport fixture,
            java.util.function.Supplier<Stream<ProcessHandle>> inventory,
            java.util.function.LongFunction<Optional<ProcessHandle>> piLookup) {
        var mapper = fixture.mapper;
        return new LocalAgentDiscoveryService(true, inventory, () -> USER,
                new LocalClaudeSessionRegistry(fixture.files, mapper), new LocalPiSessionRegistry(fixture.files, mapper),
                Clock.fixed(Instant.ofEpochMilli(FIRST_SEEN + 10_000), ZoneOffset.UTC), pid -> Optional.empty(), piLookup);
    }

    private static ProcessHandle process(long pid, boolean alive, String user, Instant start) {
        ProcessHandle process = mock(ProcessHandle.class);
        ProcessHandle.Info info = mock(ProcessHandle.Info.class);
        when(process.pid()).thenReturn(pid);
        when(process.isAlive()).thenReturn(alive);
        when(process.info()).thenReturn(info);
        when(info.user()).thenReturn(Optional.of(user));
        when(info.startInstant()).thenReturn(Optional.of(start));
        return process;
    }
}
