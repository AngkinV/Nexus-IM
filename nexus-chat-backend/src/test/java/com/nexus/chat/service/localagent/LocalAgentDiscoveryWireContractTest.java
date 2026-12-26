package com.nexus.chat.service.localagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.controller.localagent.LocalAgentDiscoveryController;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.DiscoveryResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static com.nexus.chat.service.localagent.LocalDiscoveryTestSupport.caller;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Actual controller/service/registry DTO serialization, but synthetic files and process handles only. */
class LocalAgentDiscoveryWireContractTest {
    private static final String CLAUDE_INSTANCE = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
    private static final String PI_INSTANCE = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
    private static final String OLD_EPOCH = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";
    private static final String FIXTURE_EPOCH = "55555555-5555-4555-8555-555555555555";
    private static final long CLAUDE_GENERATION = 7;
    private static final long PI_GENERATION = 13;
    private static final Set<String> RESPONSE_FIELDS = Set.of("status", "message", "processes", "sessions", "observationErrors");
    private static final Set<String> PROCESS_FIELDS = Set.of("id", "agentKind", "status", "taskState", "sessionId", "capabilities", "processAlive");
    private static final Set<String> SESSION_FIELDS = Set.of("id", "agentKind", "sessionId", "lifecycle", "source", "instanceId",
            "lifecycleGeneration", "processId", "processAlive", "event", "startSource", "startedAt", "observedAt",
            "taskState", "capabilities", "observationOnly");
    private static final Instant START = Instant.ofEpochSecond(1000, 123_000);
    private static final long FIRST_SEEN = 1_000_100;
    private static final String OS_USER = ProcessHandle.current().info().user().orElseThrow();
    @TempDir Path home;

    @Test
    void serializesCurrentAuthorizedProductsAndEndsForTheFrontendContract() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant();
        fixture.write("claude/hook-state.json", Map.of("version", 1, "enabled", true, "authorizationEpoch", epoch));
        var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        Files.createDirectory(home.resolve(".nexus/local-agent-discovery/pi"), mode);
        Files.createDirectory(home.resolve(".nexus/local-agent-discovery/pi/sessions"), mode);
        fixture.write("pi/monitor-state.json", Map.of("version", 1, "enabled", true, "authorizationEpoch", epoch));
        writeClaude(fixture, "fixture-claude-session", 120, "SessionStart", "startup", epoch);
        writePi(fixture, "fixture-pi-session", 121, "agent_start", null, "running", epoch);
        writeClaude(fixture, "fixture-stale-claude", 122, "SessionStart", "startup", OLD_EPOCH);
        writePi(fixture, "fixture-stale-pi", 123, "agent_start", null, "running", OLD_EPOCH);

        ProcessHandle claude = process(120, "/fixture/bin/claude");
        ProcessHandle pi = process(121, "/fixture/bin/node");
        var service = new LocalAgentDiscoveryService(true, () -> Stream.of(claude), () -> OS_USER,
                new LocalClaudeSessionRegistry(fixture.files, fixture.mapper), new LocalPiSessionRegistry(fixture.files, fixture.mapper),
                new LocalCodexSessionRegistry(fixture.files, fixture.mapper), Clock.fixed(Instant.ofEpochMilli(FIRST_SEEN + 10_000), ZoneOffset.UTC), pid -> Optional.empty(), pid -> {
                    assertEquals(121, pid, "Old authorization epochs must never reach Pi process binding");
                    return Optional.of(pi);
                });
        var controller = new LocalAgentDiscoveryController(service, fixture.access);
        var setup = controller.setup(caller(41), fixture.signed("GET", "/setup", "")).getBody();
        assertNotNull(setup);
        assertTrue(setup.authorized());
        assertTrue(setup.observationOnly());
        assertEquals("41", setup.accountId());
        assertEquals(epoch, setup.authorizationEpoch());
        DiscoveryResponse ready = snapshot(controller, fixture);
        assertEquals("ready", ready.status());
        assertEquals(2, ready.sessions().size());
        assertEquals(2, ready.processes().size());
        assertTrue(ready.sessions().stream().allMatch(row -> row.lifecycle().equals("live") && row.observationOnly()));
        assertTrue(ready.sessions().stream().allMatch(row -> row.capabilities().isEmpty()));
        assertTrue(ready.processes().stream().allMatch(row -> row.sessionId() == null && row.capabilities().isEmpty()));
        assertTrue(ready.observationErrors().isEmpty());

        writeClaude(fixture, "fixture-claude-session", 120, "SessionEnd", "end", epoch);
        writePi(fixture, "fixture-pi-session", 121, "session_shutdown", "quit", "ended", epoch);
        DiscoveryResponse ended = snapshot(controller, fixture);
        assertTrue(ended.sessions().stream().allMatch(row -> row.lifecycle().equals("ended") && row.sessionId() == null));

        writeClaude(fixture, "fixture-claude-session", 120, "SessionStart", "startup", epoch);
        var invalid = piRecord("fixture-pi-session", 121, "agent_start", null, "running", epoch);
        invalid.put("cwd", "/fixture/private-content-must-not-escape");
        fixture.write("pi/sessions/" + key("fixture-pi-session", 121) + ".json", invalid);
        DiscoveryResponse piUnavailable = snapshot(controller, fixture);
        assertEquals("degraded", piUnavailable.status());
        assertEquals(1, piUnavailable.sessions().size());
        assertEquals("claude-code", piUnavailable.sessions().get(0).agentKind());
        assertEquals("LOCAL_PI_REGISTRY_UNAVAILABLE", piUnavailable.observationErrors().get(0).code());

        // Independent new snapshots: retain all four legacy objects above in the shared fixture.
        writePi(fixture, "fixture-pi-session", 121, "agent_start", null, "running", epoch);
        var privateMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        Files.createDirectory(home.resolve(".nexus/local-agent-discovery/codex"), privateMode);
        ObjectNode codexMetadata = codexMetadata(fixture, epoch);
        fixture.write("codex/registry.json", codexMetadata);
        DiscoveryResponse codexMixed = snapshot(controller, fixture);
        assertEquals("ready", codexMixed.status()); assertEquals(3, codexMixed.sessions().size());
        assertEquals(ready.processes(), codexMixed.processes());
        assertEquals(ready.sessions(), codexMixed.sessions().stream().filter(row -> !row.agentKind().equals("codex")).toList());
        var codex = codexMixed.sessions().stream().filter(row -> row.agentKind().equals("codex")).findFirst().orElseThrow();
        assertEquals("SessionEnd", codex.event()); assertEquals("unmatched", codex.lifecycle());
        assertEquals("unknown", codex.taskState()); assertNull(codex.sessionId()); assertNull(codex.processId());
        assertFalse(codex.processAlive()); assertTrue(codex.observationOnly()); assertTrue(codex.capabilities().isEmpty());
        assertEquals(17, codex.lifecycleGeneration()); assertEquals(epoch, codex.authorizationEpoch());
        assertEquals(epoch, codexMixed.authorizationEpoch());

        ObjectNode invalidCodex = codexMetadata.deepCopy();
        ((ObjectNode) invalidCodex.path("records").get(0)).put("cwd", "/synthetic/private-codex-content");
        fixture.write("codex/registry.json", invalidCodex);
        DiscoveryResponse codexUnavailable = snapshot(controller, fixture);
        assertEquals("degraded", codexUnavailable.status()); assertEquals(ready.sessions(), codexUnavailable.sessions());
        assertEquals(ready.processes(), codexUnavailable.processes());
        assertEquals(List.of(new com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.ObservationErrorDto(
                "codex", "LOCAL_CODEX_REGISTRY_UNAVAILABLE")), codexUnavailable.observationErrors());

        String json = fixture.mapper.writeValueAsString(Map.of("setup", setup, "ready", ready, "ended", ended,
                "piUnavailable", piUnavailable, "codexMixed", codexMixed, "codexUnavailable", codexUnavailable,
                "codexMetadata", codexMetadata));
        var wire = fixture.mapper.readTree(json);
        assertEquals(Set.of("status", "accountId", "authorized", "bridgeRequired", "observationOnly", "authorizationEpoch", "message"),
                fieldNames(wire.path("setup")));
        assertEquals("41", wire.path("setup").path("accountId").textValue());
        assertEquals(epoch, wire.path("setup").path("authorizationEpoch").textValue());
        assertTrue(wire.path("setup").path("observationOnly").booleanValue());
        for (String name : List.of("ready", "ended", "piUnavailable")) assertWireSnapshot(wire.path(name));
        assertCodexWireSnapshot(wire.path("codexMixed"), epoch);
        assertCodexWireSnapshot(wire.path("codexUnavailable"), epoch);

        // Both suites read this one fixture. Compare actual Jackson output, normalizing ONLY the random grant epoch.
        JsonNode normalized = wire.deepCopy();
        ((ObjectNode) normalized.path("setup")).put("authorizationEpoch", FIXTURE_EPOCH);
        // Only the same random authorization epoch is normalized, never identities/generations/PIDs/events/content.
        for (String name : List.of("codexMixed", "codexUnavailable")) {
            ((ObjectNode) normalized.path(name)).put("authorizationEpoch", FIXTURE_EPOCH);
            for (var row : normalized.path(name).path("sessions")) {
                if ("codex".equals(row.path("agentKind").textValue())) ((ObjectNode) row).put("authorizationEpoch", FIXTURE_EPOCH);
            }
        }
        ((ObjectNode) normalized.path("codexMetadata")).put("authorizationEpoch", FIXTURE_EPOCH);
        for (var row : normalized.path("codexMetadata").path("records")) ((ObjectNode) row).put("authorizationEpoch", FIXTURE_EPOCH);
        try (var input = getClass().getResourceAsStream("/local-agent-discovery/wire-contract.json")) {
            assertNotNull(input, "The shared Java/frontend wire fixture must be present");
            assertEquals(fixture.mapper.readTree(input), normalized, "Actual controller JSON drifted from the shared wire fixture");
        }
        assertFalse(json.contains("private-content"));
        assertFalse(json.contains("secret"));
        for (var handle : List.of(claude, pi)) {
            verify(handle.info(), never()).arguments();
            verify(handle.info(), never()).commandLine();
        }
        verify(pi.info(), never()).command();

        // A caller may export ONLY into this run's explicit temporary root, never a shared target.
        String output = System.getProperty("nexus.localDiscovery.contractOutput");
        if (output != null) {
            Path destination = Path.of(output).toAbsolutePath().normalize();
            Path root = Path.of(System.getProperty("nexus.localDiscovery.testRoot")).toAbsolutePath().normalize();
            assertEquals(root, destination.getParent());
            Files.createFile(destination, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(destination, json, StandardOpenOption.WRITE);
        }
    }

    private static ObjectNode codexMetadata(LocalDiscoveryTestSupport fixture, String epoch) throws Exception {
        try (var input = LocalAgentDiscoveryWireContractTest.class.getResourceAsStream("/local-agent-discovery/wire-contract.json")) {
            assertNotNull(input);
            ObjectNode state = fixture.mapper.readTree(input).path("codexMetadata").deepCopy();
            state.put("authorizationEpoch", epoch);
            for (var row : state.path("records")) ((ObjectNode) row).put("authorizationEpoch", epoch);
            return state;
        }
    }

    private static void assertCodexWireSnapshot(JsonNode response, String epoch) {
        Set<String> responseFields = new HashSet<>(RESPONSE_FIELDS); responseFields.add("authorizationEpoch");
        assertEquals(responseFields, fieldNames(response));
        assertEquals(epoch, response.path("authorizationEpoch").textValue()); assertFalse(response.has("accountId"));
        for (var row : response.path("processes")) assertEquals(PROCESS_FIELDS, fieldNames(row));
        for (var row : response.path("sessions")) {
            if (!"codex".equals(row.path("agentKind").textValue())) {
                assertEquals(SESSION_FIELDS, fieldNames(row), "Old Claude/Pi wire keys must not change");
                continue;
            }
            Set<String> codexFields = new HashSet<>(SESSION_FIELDS); codexFields.add("authorizationEpoch");
            assertEquals(codexFields, fieldNames(row)); assertEquals(epoch, row.path("authorizationEpoch").textValue());
            assertEquals("codex-hook", row.path("source").textValue()); assertEquals("unmatched", row.path("lifecycle").textValue());
            assertEquals("unknown", row.path("taskState").textValue()); assertEquals("SessionEnd", row.path("event").textValue());
            assertTrue(row.path("startSource").isNull()); assertTrue(row.path("sessionId").isNull()); assertTrue(row.path("processId").isNull());
            assertFalse(row.path("processAlive").booleanValue()); assertTrue(row.path("observationOnly").booleanValue());
            assertTrue(row.path("capabilities").isArray() && row.path("capabilities").isEmpty());
            assertEquals("dddddddd-dddd-4ddd-8ddd-dddddddddddd", row.path("instanceId").textValue());
            assertEquals(17, row.path("lifecycleGeneration").longValue());
            assertEquals(Instant.ofEpochMilli(FIRST_SEEN).toString(), row.path("startedAt").textValue());
            assertEquals(Instant.ofEpochMilli(FIRST_SEEN + 100).toString(), row.path("observedAt").textValue());
        }
        for (var error : response.path("observationErrors")) {
            assertEquals(Set.of("agentKind", "code"), fieldNames(error));
            assertEquals("codex", error.path("agentKind").textValue()); assertEquals("LOCAL_CODEX_REGISTRY_UNAVAILABLE", error.path("code").textValue());
        }
    }

    private static void assertWireSnapshot(JsonNode response) {
        assertEquals(RESPONSE_FIELDS, fieldNames(response));
        // DiscoveryResponse is bare Java JSON. The native bridge adds the account from the proved setup response.
        assertFalse(response.has("accountId"));
        for (var row : response.path("processes")) {
            assertEquals(PROCESS_FIELDS, fieldNames(row));
            assertTrue(row.path("processAlive").isBoolean());
            assertTrue(row.path("processAlive").booleanValue());
            assertEquals("online", row.path("status").textValue());
            assertEquals("unknown", row.path("taskState").textValue());
            assertTrue(row.path("sessionId").isNull());
            assertTrue(row.path("capabilities").isArray() && row.path("capabilities").isEmpty());
        }
        for (var row : response.path("sessions")) {
            assertEquals(SESSION_FIELDS, fieldNames(row));
            boolean pi = row.path("agentKind").textValue().equals("pi-cli");
            assertEquals(pi ? "pi-monitor" : "claude-hook", row.path("source").textValue());
            assertEquals(pi ? PI_INSTANCE : CLAUDE_INSTANCE, row.path("instanceId").textValue());
            assertTrue(row.path("lifecycleGeneration").isIntegralNumber());
            assertEquals(pi ? PI_GENERATION : CLAUDE_GENERATION, row.path("lifecycleGeneration").longValue());
            assertTrue(row.path("observationOnly").isBoolean() && row.path("observationOnly").booleanValue());
            assertTrue(row.path("processAlive").isBoolean());
            assertTrue(row.path("capabilities").isArray() && row.path("capabilities").isEmpty());
            assertEquals(Instant.ofEpochMilli(FIRST_SEEN).toString(), row.path("startedAt").textValue());
            assertEquals(Instant.ofEpochMilli(FIRST_SEEN + 100).toString(), row.path("observedAt").textValue());
            if (row.path("lifecycle").textValue().equals("live")) {
                assertTrue(row.path("sessionId").isTextual());
                assertTrue(row.path("processAlive").booleanValue());
                assertEquals((pi ? 121 : 120) + "@1000.123000", row.path("processId").textValue());
                assertTrue(java.util.stream.StreamSupport.stream(response.path("processes").spliterator(), false)
                        .anyMatch(process -> process.path("id").equals(row.path("processId"))
                                && process.path("agentKind").equals(row.path("agentKind"))
                                && process.path("processAlive").booleanValue()));
            } else {
                assertEquals("ended", row.path("lifecycle").textValue());
                assertTrue(row.path("sessionId").isNull());
                // An ended Pi session may still report its live host process; the frontend removes live-session binding.
                assertEquals(pi, row.path("processAlive").booleanValue());
                if (pi) assertEquals("121@1000.123000", row.path("processId").textValue());
                else assertTrue(row.path("processId").isNull());
            }
        }
        for (var error : response.path("observationErrors")) {
            assertEquals(Set.of("agentKind", "code"), fieldNames(error));
            assertEquals("pi-cli", error.path("agentKind").textValue());
            assertEquals("LOCAL_PI_REGISTRY_UNAVAILABLE", error.path("code").textValue());
        }
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static DiscoveryResponse snapshot(LocalAgentDiscoveryController controller, LocalDiscoveryTestSupport fixture) throws Exception {
        var response = controller.processes(caller(41), fixture.signed("GET", "/processes", ""));
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertNotNull(response.getBody());
        return response.getBody();
    }

    private static String key(String sessionId, long pid) {
        return LocalDiscoveryAccessService.sha256(sessionId + "\n" + pid + "\n" + START.getEpochSecond());
    }

    private static void writeClaude(LocalDiscoveryTestSupport fixture, String sessionId, long pid,
                                    String event, String source, String epoch) throws Exception {
        Map<String, Object> row = baseRecord(sessionId, pid, CLAUDE_INSTANCE, event, epoch);
        row.put("source", source);
        fixture.write("claude/sessions/" + key(sessionId, pid) + ".json", row);
    }

    private static void writePi(LocalDiscoveryTestSupport fixture, String sessionId, long pid,
                                String event, String reason, String taskState, String epoch) throws Exception {
        fixture.write("pi/sessions/" + key(sessionId, pid) + ".json", piRecord(sessionId, pid, event, reason, taskState, epoch));
    }

    private static Map<String, Object> piRecord(String sessionId, long pid, String event, String reason, String taskState, String epoch) {
        Map<String, Object> row = baseRecord(sessionId, pid, PI_INSTANCE, event, epoch);
        row.put("agentKind", "pi-cli");
        row.put("startReason", "startup");
        row.put("reason", reason);
        row.put("taskState", taskState);
        row.put("sequence", 2);
        return row;
    }

    private static Map<String, Object> baseRecord(String sessionId, long pid, String instanceId, String event, String epoch) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("version", 1);
        row.put("sessionId", sessionId);
        row.put("pid", pid);
        row.put("processStartEpochSeconds", START.getEpochSecond());
        row.put("instanceId", instanceId);
        row.put("generation", instanceId.equals(PI_INSTANCE) ? PI_GENERATION : CLAUDE_GENERATION);
        row.put("firstSeenAtMs", FIRST_SEEN);
        row.put("observedAtMs", FIRST_SEEN + 100);
        row.put("event", event);
        row.put("authorizationEpoch", epoch);
        return row;
    }

    private static ProcessHandle process(long pid, String command) {
        ProcessHandle handle = mock(ProcessHandle.class);
        ProcessHandle.Info info = mock(ProcessHandle.Info.class);
        when(handle.pid()).thenReturn(pid);
        when(handle.isAlive()).thenReturn(true);
        when(handle.info()).thenReturn(info);
        when(info.user()).thenReturn(Optional.of(OS_USER));
        when(info.startInstant()).thenReturn(Optional.of(START));
        if (pid == 120) when(info.command()).thenReturn(Optional.of(command));
        return handle;
    }
}
