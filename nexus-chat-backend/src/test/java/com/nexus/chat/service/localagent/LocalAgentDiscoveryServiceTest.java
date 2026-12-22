package com.nexus.chat.service.localagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.DiscoveryResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class LocalAgentDiscoveryServiceTest {
    @TempDir Path temp;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String epoch = UUID.randomUUID().toString();
    private Path home;
    private String osUser;
    private LocalDiscoveryFiles files;

    @BeforeEach
    void prepareMetadataTree() throws IOException {
        home = temp.resolve("home");
        Files.createDirectory(home);
        osUser = Files.getOwner(home).getName();
        privateDirectory(home.resolve(".nexus"));
        privateDirectory(home.resolve(".nexus/local-agent-discovery"));
        privateDirectory(home.resolve(".nexus/local-agent-discovery/claude"));
        privateDirectory(home.resolve(".nexus/local-agent-discovery/claude/sessions"));
        privateDirectory(home.resolve(".nexus/local-agent-discovery/pi"));
        privateDirectory(home.resolve(".nexus/local-agent-discovery/pi/sessions"));
        files = new LocalDiscoveryFiles(home, osUser);
    }

    @Test
    void multipleProductConsentsReturnOnlyTheirProcessMetadataAndNeverInferCodexConsent() throws IOException {
        writeClaudeConsent(true, epoch);
        writePiConsent(true, epoch);
        writePiSession();

        DiscoveryResponse result = service(this::fixtureProcesses).discoverAuthorized(epoch);

        assertEquals(Set.of("claude-code"), result.processes().stream()
                .map(process -> process.agentKind()).collect(java.util.stream.Collectors.toSet()));
        assertEquals(Set.of("pi-cli"), result.sessions().stream()
                .map(session -> session.agentKind()).collect(java.util.stream.Collectors.toSet()));
        assertFalse(result.processes().stream().anyMatch(process -> process.agentKind().equals("codex")));
    }

    @Test
    void claudeOnlyConsentDoesNotReturnPiOrCodexMetadata() throws IOException {
        writeClaudeConsent(true, epoch);
        writePiConsent(false, epoch);
        writePiSession();

        DiscoveryResponse result = service(this::fixtureProcesses).discoverAuthorized(epoch);

        assertEquals(Set.of("claude-code"), result.processes().stream()
                .map(process -> process.agentKind()).collect(java.util.stream.Collectors.toSet()));
        assertTrue(result.sessions().isEmpty());
    }

    @Test
    void piOnlyConsentWorksWithoutClaudeSetupAndDoesNotReturnOtherProducts() throws IOException {
        writeClaudeConsent(false, epoch);
        writePiConsent(true, epoch);
        writePiSession();

        AtomicInteger scans = new AtomicInteger();
        Supplier<Stream<ProcessHandle>> inventory = () -> {
            scans.incrementAndGet();
            return fixtureProcesses();
        };
        DiscoveryResponse result = service(inventory).discoverAuthorized(epoch);

        assertEquals(0, scans.get());
        assertTrue(result.processes().isEmpty());
        assertEquals(Set.of("pi-cli"), result.sessions().stream()
                .map(session -> session.agentKind()).collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void emptyOrWrongEpochConsentDoesNotScanOrReturnProcesses() throws IOException {
        writeClaudeConsent(false, epoch);
        writePiConsent(false, epoch);
        AtomicInteger scans = new AtomicInteger();
        Supplier<Stream<ProcessHandle>> inventory = () -> {
            scans.incrementAndGet();
            return fixtureProcesses();
        };

        DiscoveryResponse empty = service(inventory).discoverAuthorized(epoch);
        assertEquals("setup_required", empty.status());
        assertTrue(empty.processes().isEmpty());
        assertEquals(0, scans.get());

        writeClaudeConsent(true, UUID.randomUUID().toString());
        writePiConsent(true, UUID.randomUUID().toString());
        DiscoveryResponse stale = service(inventory).discoverAuthorized(epoch);
        assertEquals("setup_required", stale.status());
        assertTrue(stale.processes().isEmpty());
        assertEquals(0, scans.get());
    }

    @Test
    void productRevocationKeepsOnlyStillEnabledSibling() throws IOException {
        writeClaudeConsent(true, epoch);
        writePiConsent(false, epoch);
        writePiSession();

        DiscoveryResponse result = service(this::fixtureProcesses).discoverAuthorized(epoch);

        assertEquals(Set.of("claude-code"), result.processes().stream()
                .map(process -> process.agentKind()).collect(java.util.stream.Collectors.toSet()));
        assertTrue(result.sessions().isEmpty());
    }

    @Test
    void consentRevokedDuringInventoryReadRemovesThatProductsRows() throws IOException {
        writeClaudeConsent(true, epoch);
        Supplier<Stream<ProcessHandle>> inventory = () -> {
            try { writeClaudeConsent(false, epoch); }
            catch (IOException error) { throw new IllegalStateException(error); }
            return fixtureProcesses();
        };

        DiscoveryResponse result = service(inventory).discoverAuthorized(epoch);

        assertEquals("setup_required", result.status());
        assertTrue(result.processes().isEmpty());
        assertTrue(result.sessions().isEmpty());
    }

    private LocalAgentDiscoveryService service(Supplier<Stream<ProcessHandle>> inventory) {
        return new LocalAgentDiscoveryService(true, inventory, () -> osUser,
                new LocalClaudeSessionRegistry(files, mapper), new LocalPiSessionRegistry(files, mapper),
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
                ignored -> Optional.empty(), ignored -> Optional.empty());
    }

    private Stream<ProcessHandle> fixtureProcesses() {
        return Stream.of(process(101, "claude"), process(102, "codex"));
    }

    private ProcessHandle process(long pid, String command) {
        ProcessHandle.Info info = new ProcessHandle.Info() {
            @Override public Optional<String> command() { return Optional.of(command); }
            @Override public Optional<String> commandLine() { return Optional.empty(); }
            @Override public Optional<String[]> arguments() { return Optional.empty(); }
            @Override public Optional<Instant> startInstant() { return Optional.of(Instant.parse("2024-01-01T00:00:00Z")); }
            @Override public Optional<java.time.Duration> totalCpuDuration() { return Optional.empty(); }
            @Override public Optional<String> user() { return Optional.of(osUser); }
        };
        return new ProcessHandle() {
            @Override public long pid() { return pid; }
            @Override public Optional<ProcessHandle> parent() { return Optional.empty(); }
            @Override public Stream<ProcessHandle> children() { return Stream.empty(); }
            @Override public Stream<ProcessHandle> descendants() { return Stream.empty(); }
            @Override public Info info() { return info; }
            @Override public CompletableFuture<ProcessHandle> onExit() { return CompletableFuture.completedFuture(this); }
            @Override public boolean supportsNormalTermination() { return false; }
            @Override public boolean destroy() { return false; }
            @Override public boolean destroyForcibly() { return false; }
            @Override public boolean isAlive() { return true; }
            @Override public int compareTo(ProcessHandle other) { return Long.compare(pid, other.pid()); }
        };
    }

    private void writeClaudeConsent(boolean enabled, String consentEpoch) throws IOException {
        writePrivate(home.resolve(".nexus/local-agent-discovery/claude/hook-state.json"),
                mapper.writeValueAsBytes(Map.of("version", 1, "enabled", enabled, "authorizationEpoch", consentEpoch)));
    }

    private void writePiConsent(boolean enabled, String consentEpoch) throws IOException {
        writePrivate(home.resolve(".nexus/local-agent-discovery/pi/monitor-state.json"),
                mapper.writeValueAsBytes(Map.of("version", 1, "enabled", enabled, "authorizationEpoch", consentEpoch)));
    }

    private void writePiSession() throws IOException {
        long pid = 201, processStart = 1_700_000_000L, firstSeen = processStart * 1000L + 1_000L;
        String sessionId = "pi_fixture", instanceId = UUID.randomUUID().toString();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("version", 1); row.put("agentKind", "pi-cli"); row.put("sessionId", sessionId);
        row.put("pid", pid); row.put("processStartEpochSeconds", processStart); row.put("instanceId", instanceId);
        row.put("generation", 1); row.put("firstSeenAtMs", firstSeen); row.put("observedAtMs", firstSeen + 1_000L);
        row.put("event", "session_start"); row.put("startReason", "startup"); row.put("reason", "startup");
        row.put("taskState", "idle"); row.put("sequence", 1); row.put("authorizationEpoch", epoch);
        String name = LocalDiscoveryAccessService.sha256(sessionId + "\n" + pid + "\n" + processStart) + ".json";
        writePrivate(home.resolve(".nexus/local-agent-discovery/pi/sessions").resolve(name), mapper.writeValueAsBytes(row));
    }

    private static void privateDirectory(Path path) throws IOException {
        Files.createDirectories(path);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    }

    private static void writePrivate(Path path, byte[] bytes) throws IOException {
        Files.write(path, bytes);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
    }
}
