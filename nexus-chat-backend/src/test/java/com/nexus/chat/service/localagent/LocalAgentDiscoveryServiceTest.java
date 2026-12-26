package com.nexus.chat.service.localagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.ProcessDto;
import org.mockito.Mockito;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.ProductConsent;
import static org.mockito.ArgumentMatchers.anyString;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.DiscoveryResponse;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.NativeProcessMetadata;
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
import java.util.function.LongFunction;

import static org.junit.jupiter.api.Assertions.*;

class LocalAgentDiscoveryServiceTest {
    @TempDir Path temp;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String epoch = UUID.randomUUID().toString();
    private Path home;
    private String osUser;
    private LocalDiscoveryFiles files;
    private boolean piWorkspaceBinding;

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
        privateDirectory(home.resolve(".nexus/local-agent-discovery/codex"));
        privateDirectory(home.resolve(".nexus/local-agent-discovery/codex/sessions"));
        files = new LocalDiscoveryFiles(home, osUser);
        Map<String, Object> grant = new LinkedHashMap<>();
        grant.put("version", 1); grant.put("serverInstanceId", UUID.randomUUID().toString());
        grant.put("secret", "0".repeat(64)); grant.put("apiPrefix", "/api/local-agent-discovery");
        grant.put("owner", "7"); grant.put("device", UUID.randomUUID().toString()); grant.put("authorizationEpoch", epoch);
        writePrivate(home.resolve(".nexus/local-agent-discovery/server.json"), mapper.writeValueAsBytes(grant));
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
    void claudeWorkspaceSessionKeepsReportedLifecycleAndIdentityWithoutInferringAnAttachCapability() throws IOException {
        writeClaudeConsent(true, epoch, true);
        writeClaudeSession("SessionStart", "/workspace/claude-project");
        DiscoveryResponse result = service(this::fixtureProcesses).discoverAuthorized(epoch);
        var session = result.sessions().get(0);
        assertEquals("live", session.lifecycle());
        assertEquals("claude-code", session.agentKind());
        assertEquals("claude_fixture", session.sessionId());
        assertEquals("claude-hook", session.source());
        assertEquals("SessionStart", session.event());
        assertEquals("startup", session.startSource());
        assertEquals("101@1704067200.0", session.processId());
        assertTrue(session.processAlive());
        assertEquals(1L, session.lifecycleGeneration());
        assertEquals("/workspace/claude-project", session.cwd());
        assertNull(session.sessionFile());
        assertTrue(session.capabilities().isEmpty());
        assertTrue(session.observationOnly());
    }

    @Test
    void endedClaudeSessionDoesNotEraseAStillVerifiedProcessIdentity() throws IOException {
        writeClaudeConsent(true, epoch, true);
        writeClaudeSession("SessionEnd", "/workspace/claude-project");
        var session = service(this::fixtureProcesses).discoverAuthorized(epoch).sessions().get(0);
        assertEquals("ended", session.lifecycle());
        assertEquals("SessionEnd", session.event());
        assertTrue(session.processAlive());
        assertEquals("101@1704067200.0", session.processId());
    }

    @Test
    void legacyMetadataConsentNeverInventsAWorkspaceForLiveClaudeOrPiSessions() throws IOException {
        writeClaudeConsent(true, epoch);
        writeClaudeSession("SessionStart", null);
        writePiConsent(true, epoch);
        writePiSession();
        ProcessHandle pi = process(201, "node", Instant.ofEpochSecond(1_700_000_000L));
        DiscoveryResponse result = service(this::fixtureProcesses, pid -> pid == 201 ? Optional.of(pi) : Optional.empty()).discoverAuthorized(epoch);
        assertEquals(2, result.sessions().size());
        assertTrue(result.sessions().stream().allMatch(session -> session.lifecycle().equals("live") && session.processAlive()));
        assertTrue(result.sessions().stream().allMatch(session -> session.cwd() == null && session.sessionFile() == null));
    }

    @Test
    void workspaceScopeDowngradeDuringInventoryStripsPathsWithoutErasingLifecycleMetadata() throws IOException {
        writeClaudeConsent(true, epoch, true);
        writeClaudeSession("SessionStart", "/workspace/claude-project");
        writePiConsent(true, epoch, true);
        writePiSession();
        Supplier<Stream<ProcessHandle>> inventory = () -> {
            try { writeClaudeConsent(true, epoch); writePiConsent(true, epoch); }
            catch (IOException error) { throw new IllegalStateException(error); }
            return fixtureProcesses();
        };
        ProcessHandle pi = process(201, "node", Instant.ofEpochSecond(1_700_000_000L));
        DiscoveryResponse result = service(inventory, pid -> pid == 201 ? Optional.of(pi) : Optional.empty()).discoverAuthorized(epoch);
        assertEquals(2, result.sessions().size());
        assertTrue(result.sessions().stream().allMatch(session -> session.cwd() == null && session.sessionFile() == null));
        assertTrue(result.sessions().stream().allMatch(session -> session.lifecycle().equals("live") && session.processAlive()));
    }

    @Test
    void malformedClaudeWorkspaceDoesNotHideTheValidAuthorizedPiSibling() throws IOException {
        writeClaudeConsent(true, epoch, true);
        writeClaudeSession("SessionStart", "guessed-relative-workspace");
        writePiConsent(true, epoch, true);
        writePiSession();
        ProcessHandle pi = process(201, "node", Instant.ofEpochSecond(1_700_000_000L));
        DiscoveryResponse result = service(this::fixtureProcesses, pid -> pid == 201 ? Optional.of(pi) : Optional.empty()).discoverAuthorized(epoch);
        assertEquals("degraded", result.status());
        assertEquals(1, result.sessions().size());
        assertEquals("pi-cli", result.sessions().get(0).agentKind());
        assertEquals("/workspace/pi-project", result.sessions().get(0).cwd());
        assertTrue(result.observationErrors().stream().anyMatch(error -> error.agentKind().equals("claude-code")));
    }

    @Test
    void workspaceBindingReturnsOnlyThePathReportedUnderProductConsent() throws IOException {
        writeClaudeConsent(false, epoch);
        writePiConsent(true, epoch, true);
        writePiSession();

        DiscoveryResponse result = service(this::fixtureProcesses).discoverAuthorized(epoch);

        assertEquals(1, result.sessions().size());
        assertEquals("/workspace/pi-project", result.sessions().get(0).cwd());
        assertEquals("/workspace/pi-project/.pi/session.jsonl", result.sessions().get(0).sessionFile());
        assertTrue(result.sessions().get(0).observationOnly());
        assertTrue(result.sessions().get(0).capabilities().isEmpty());
    }

    @Test
    void workspaceMetadataIsRejectedWithoutProductScopedConsent() throws IOException {
        writeClaudeConsent(false, epoch);
        writePiConsent(true, epoch);
        writePiSession(true);

        DiscoveryResponse result = service(this::fixtureProcesses).discoverAuthorized(epoch);

        assertEquals("degraded", result.status());
        assertTrue(result.sessions().isEmpty());
        assertTrue(result.observationErrors().stream().anyMatch(error -> error.agentKind().equals("pi-cli")));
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

    @Test
    void pidReuseWithinOneSecondDoesNotMatchEvenWhenObservedAfterTheReplacementStarted() throws IOException {
        writeClaudeConsent(true, epoch);
        writeClaudeSession("SessionStart", null);
        writePiConsent(true, epoch);
        writePiSession();
        ProcessHandle replacementPi = process(201, "node", Instant.ofEpochSecond(1_700_000_000L, 500_000_000));
        DiscoveryResponse result = service(() -> Stream.of(process(101, "claude", Instant.parse("2024-01-01T00:00:00.500Z"))),
                pid -> pid == 201 ? Optional.of(replacementPi) : Optional.empty()).discoverAuthorized(epoch);
        assertEquals(2, result.sessions().size());
        assertTrue(result.sessions().stream().allMatch(session -> !session.processAlive() && session.processId() == null));
        assertTrue(result.sessions().stream().allMatch(session -> session.lifecycle().equals("live")));
    }

    @Test
    void hookChildNodeRuntimeCannotBeMistakenForClaudeProductProcess() throws IOException {
        writeClaudeConsent(true, epoch);
        writeClaudeSession("SessionStart", null);
        LocalAgentDiscoveryService service = new LocalAgentDiscoveryService(true, Stream::empty, () -> osUser,
                new LocalClaudeSessionRegistry(files, mapper), Clock.systemUTC(), pid -> Optional.of(process(pid, "node")));
        var session = service.discoverAuthorized(epoch).sessions().get(0);
        assertEquals("live", session.lifecycle());
        assertFalse(session.processAlive());
        assertNull(session.processId());
    }

    @Test
    void codexRegistryUsesRealPidBirthAndCleanEndWithoutDependingOnAnObservationTtl() throws IOException {
        writeCodexConsent(true, epoch, true, true);
        writeCodexSession("SessionStart", 102, 0, "dddddddd-dddd-4ddd-8ddd-dddddddddddd");
        AtomicInteger scans = new AtomicInteger();
        Supplier<Stream<ProcessHandle>> inventory = () -> { scans.incrementAndGet(); return fixtureProcesses(); };
        var live = service(inventory).discoverAuthorized(epoch).sessions().get(0);
        assertEquals(0, scans.get());
        assertEquals("codex-hook", live.source());
        assertEquals("live", live.lifecycle());
        assertTrue(live.processAlive());
        assertEquals("102@1704067200.0", live.processId());
        assertEquals("/dev/ttys003", live.controllingTty());
        writeCodexSession("SessionEnd", 102, 0, live.instanceId());
        var ended = service(inventory).discoverAuthorized(epoch).sessions().get(0);
        assertEquals("ended", ended.lifecycle());
        assertTrue(ended.processAlive());
        assertEquals(live.processId(), ended.processId());
    }

    @Test
    void codexMissingPidAndDuplicateIdentitiesNeverBecomeLiveProcessRows() throws IOException {
        writeCodexConsent(true, epoch, true, true);
        writeCodexSession("SessionStart", 999, 0, "dddddddd-dddd-4ddd-8ddd-dddddddddddd");
        var missing = service(Stream::empty).discoverAuthorized(epoch).sessions().get(0);
        assertEquals("live", missing.lifecycle());
        assertFalse(missing.processAlive());
        assertNull(missing.processId());
        writeCodexSession("SessionStart", 102, 0, missing.instanceId());
        var duplicate = service(Stream::empty).discoverAuthorized(epoch);
        assertTrue(duplicate.sessions().isEmpty());
        assertEquals("degraded", duplicate.status());
        assertTrue(duplicate.observationErrors().stream().anyMatch(error -> error.code().equals("LOCAL_SESSION_IDENTITY_AMBIGUOUS")));
    }

    @Test
    void javaMillisecondStartDoesNotDiscardNativeMicrosecondsOrAcceptSameMillisecondPidReuse() throws IOException {
        writeCodexConsent(true, epoch, true, true);
        writeCodexSession("SessionStart", 102, 123_456_000, "dddddddd-dddd-4ddd-8ddd-dddddddddddd");
        long seconds = Instant.parse("2024-01-01T00:00:00Z").getEpochSecond();
        ProcessHandle javaHandle = process(102, "codex", Instant.ofEpochSecond(seconds, 123_000_000));
        for (long nativeNanos : new long[] {123_456_000, 123_457_000}) {
            LocalAgentDiscoveryService service = new LocalAgentDiscoveryService(true, Stream::empty, () -> osUser,
                    new LocalClaudeSessionRegistry(files, mapper), new LocalPiSessionRegistry(files, mapper), new LocalCodexSessionRegistry(files, mapper),
                    Clock.systemUTC(), pid -> Optional.empty(), pid -> Optional.empty(), pid -> Optional.of(javaHandle),
                    pid -> Optional.of(new NativeProcessMetadata(pid, 0, seconds, nativeNanos, "codex", "/fixture/codex")));
            var session = service.discoverAuthorized(epoch).sessions().get(0);
            assertEquals(nativeNanos == 123_456_000, session.processAlive());
            assertEquals(nativeNanos == 123_456_000 ? "102@1704067200.123456000" : null, session.processId());
        }
        LocalAgentDiscoveryService withoutNativeHelper = new LocalAgentDiscoveryService(true, Stream::empty, () -> osUser,
                new LocalClaudeSessionRegistry(files, mapper), new LocalPiSessionRegistry(files, mapper), new LocalCodexSessionRegistry(files, mapper),
                Clock.systemUTC(), pid -> Optional.empty(), pid -> Optional.empty(), pid -> Optional.of(javaHandle));
        assertFalse(withoutNativeHelper.discoverAuthorized(epoch).sessions().get(0).processAlive());
    }

    @Test
    void codexRevocationAndScopeDowngradeDuringPidLookupRemoveOrStripMetadata() throws IOException {
        writeCodexConsent(true, epoch, true, true);
        writeCodexSession("SessionStart", 102, 0, "dddddddd-dddd-4ddd-8ddd-dddddddddddd");
        LongFunction<Optional<ProcessHandle>> downgrade = pid -> {
            try { writeCodexConsent(true, epoch, false, false); }
            catch (IOException error) { throw new IllegalStateException(error); }
            return Optional.of(process(pid, "codex"));
        };
        LocalAgentDiscoveryService service = new LocalAgentDiscoveryService(true, Stream::empty, () -> osUser,
                new LocalClaudeSessionRegistry(files, mapper), new LocalPiSessionRegistry(files, mapper), new LocalCodexSessionRegistry(files, mapper),
                Clock.systemUTC(), pid -> Optional.empty(), pid -> Optional.empty(), downgrade,
                pid -> Optional.of(nativeMetadata(process(pid, "codex"))));
        var session = service.discoverAuthorized(epoch).sessions().get(0);
        assertTrue(session.processAlive());
        assertNull(session.cwd());
        assertNull(session.controllingTty());
        writeCodexConsent(false, epoch, false, false);
        assertTrue(service.discoverAuthorized(epoch).sessions().isEmpty());
    }

    private LocalAgentDiscoveryService service(Supplier<Stream<ProcessHandle>> inventory) {
        return service(inventory, ignored -> Optional.empty());
    }

    private LocalAgentDiscoveryService service(Supplier<Stream<ProcessHandle>> inventory,
                                               LongFunction<Optional<ProcessHandle>> piLookup) {
        LongFunction<Optional<ProcessHandle>> hookLookup = pid -> {
            if (pid != 101) return Optional.empty();
            try (Stream<ProcessHandle> processes = inventory.get()) { return processes.filter(process -> process.pid() == pid).findFirst(); }
        };
        LongFunction<Optional<ProcessHandle>> codexLookup = pid -> pid == 102 ? Optional.of(process(102, "codex")) : Optional.empty();
        return new LocalAgentDiscoveryService(true, inventory, () -> osUser,
                new LocalClaudeSessionRegistry(files, mapper), new LocalPiSessionRegistry(files, mapper), new LocalCodexSessionRegistry(files, mapper),
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
                hookLookup, piLookup, codexLookup,
                pid -> (pid == 101 ? hookLookup.apply(pid) : pid == 201 ? piLookup.apply(pid) : codexLookup.apply(pid)).map(this::nativeMetadata));
    }

    private NativeProcessMetadata nativeMetadata(ProcessHandle process) {
        ProcessHandle.Info info = process.info();
        Instant start = info.startInstant().orElseThrow();
        return new NativeProcessMetadata(process.pid(), 0, start.getEpochSecond(), start.getNano(),
                info.command().orElseThrow(), "/fixture/" + info.command().orElseThrow());
    }

    private Stream<ProcessHandle> fixtureProcesses() {
        return Stream.of(process(101, "claude"), process(102, "codex"));
    }

    private ProcessHandle process(long pid, String command) {
        return process(pid, command, Instant.parse("2024-01-01T00:00:00Z"));
    }

    private ProcessHandle process(long pid, String command, Instant startedAt) {
        ProcessHandle.Info info = new ProcessHandle.Info() {
            @Override public Optional<String> command() { return Optional.of(command); }
            @Override public Optional<String> commandLine() { return Optional.empty(); }
            @Override public Optional<String[]> arguments() { return Optional.empty(); }
            @Override public Optional<Instant> startInstant() { return Optional.of(startedAt); }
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
        writeClaudeConsent(enabled, consentEpoch, false);
    }

    private void writeClaudeConsent(boolean enabled, String consentEpoch, boolean workspaceBinding) throws IOException {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("version", 1); state.put("enabled", enabled); state.put("authorizationEpoch", consentEpoch);
        if (workspaceBinding) state.put("workspaceBinding", true);
        writePrivate(home.resolve(".nexus/local-agent-discovery/claude/hook-state.json"), mapper.writeValueAsBytes(state));
    }

    private void writeClaudeSession(String event, String cwd) throws IOException {
        long pid = 101, start = Instant.parse("2024-01-01T00:00:00Z").getEpochSecond();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("version", 1); row.put("sessionId", "claude_fixture"); row.put("pid", pid);
        row.put("processStartEpochSeconds", start); row.put("processStartNanos", 0); row.put("instanceId", "cccccccc-cccc-4ccc-8ccc-cccccccccccc");
        row.put("generation", 1); row.put("firstSeenAtMs", start * 1000L + 1000L); row.put("observedAtMs", start * 1000L + 2000L);
        row.put("event", event); row.put("source", event.equals("SessionStart") ? "startup" : "end"); row.put("authorizationEpoch", epoch);
        if (cwd != null) row.put("cwd", cwd);
        String name = LocalDiscoveryAccessService.sha256("claude_fixture\n" + pid + "\n" + start + ".0") + ".json";
        writePrivate(home.resolve(".nexus/local-agent-discovery/claude/sessions").resolve(name), mapper.writeValueAsBytes(row));
    }

    private void writePiConsent(boolean enabled, String consentEpoch) throws IOException {
        writePiConsent(enabled, consentEpoch, false);
    }

    private void writePiConsent(boolean enabled, String consentEpoch, boolean workspaceBinding) throws IOException {
        piWorkspaceBinding = workspaceBinding;
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("version", 1); state.put("enabled", enabled); state.put("authorizationEpoch", consentEpoch);
        if (workspaceBinding) state.put("workspaceBinding", true);
        writePrivate(home.resolve(".nexus/local-agent-discovery/pi/monitor-state.json"), mapper.writeValueAsBytes(state));
    }

    private void writePiSession() throws IOException { writePiSession(false); }

    private void writePiSession(boolean includeWorkspace) throws IOException {
        long pid = 201, processStart = 1_700_000_000L, firstSeen = processStart * 1000L + 1_000L;
        String sessionId = "pi_fixture", instanceId = UUID.randomUUID().toString();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("version", 1); row.put("agentKind", "pi-cli"); row.put("sessionId", sessionId);
        row.put("pid", pid); row.put("processStartEpochSeconds", processStart); row.put("processStartNanos", 0); row.put("instanceId", instanceId);
        row.put("generation", 1); row.put("firstSeenAtMs", firstSeen); row.put("observedAtMs", firstSeen + 1_000L);
        row.put("event", "session_start"); row.put("startReason", "startup"); row.put("reason", "startup");
        row.put("taskState", "idle"); row.put("sequence", 1); row.put("authorizationEpoch", epoch);
        if (includeWorkspace || piWorkspaceBinding) {
            row.put("cwd", "/workspace/pi-project");
            row.put("sessionFile", "/workspace/pi-project/.pi/session.jsonl");
        }
        String name = LocalDiscoveryAccessService.sha256(sessionId + "\n" + pid + "\n" + processStart + ".0") + ".json";
        writePrivate(home.resolve(".nexus/local-agent-discovery/pi/sessions").resolve(name), mapper.writeValueAsBytes(row));
    }

    private static void privateDirectory(Path path) throws IOException {
        Files.createDirectories(path);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
    }

    private void writeCodexConsent(boolean enabled, String consentEpoch, boolean workspaceBinding, boolean terminalFocus) throws IOException {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("version", 1); state.put("enabled", enabled); state.put("authorizationEpoch", consentEpoch);
        state.put("hookProfile", "codex-hooks-json-0.173.0");
        if (workspaceBinding) state.put("workspaceBinding", true);
        if (terminalFocus) state.put("terminalFocus", true);
        writePrivate(home.resolve(".nexus/local-agent-discovery/codex/monitor-state.json"), mapper.writeValueAsBytes(state));
    }

    private void writeCodexSession(String event, long pid, long nanos, String instanceId) throws IOException {
        long start = Instant.parse("2024-01-01T00:00:00Z").getEpochSecond();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("version", 1); row.put("sessionId", "codex_fixture"); row.put("pid", pid); row.put("processStartEpochSeconds", start);
        row.put("processStartNanos", nanos); row.put("instanceId", instanceId); row.put("generation", 1);
        row.put("firstSeenAtMs", start * 1000L + 1000L); row.put("observedAtMs", start * 1000L + 2000L);
        row.put("eventStartedAtUs", start * 1_000_000L + 1000000L);
        row.put("event", event); row.put("source", event.equals("SessionStart") ? "startup" : "end"); row.put("authorizationEpoch", epoch);
        row.put("cwd", "/workspace/codex-project"); row.put("controllingTty", "/dev/ttys003");
        String name = LocalDiscoveryAccessService.sha256("codex_fixture\n" + pid + "\n" + start + "." + nanos) + ".json";
        writePrivate(home.resolve(".nexus/local-agent-discovery/codex/sessions").resolve(name), mapper.writeValueAsBytes(row));
    }

    private static void writePrivate(Path path, byte[] bytes) throws IOException {
        Files.write(path, bytes);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
    }

    private static final String CURRENT_USER = "alma-test-user";
    private static final Instant STARTED_AT = Instant.parse("2026-12-16T06:00:00.123456Z");

    @Test
    void recognizesOnlyKnownExecutablesOwnedByCurrentOsUserAndNeverReadsArguments() {
        ProcessHandle claude = process(3101, true, CURRENT_USER, "/opt/tools/claude", STARTED_AT);
        ProcessHandle codex = process(3102, true, CURRENT_USER, "/opt/tools/codex", STARTED_AT);
        ProcessHandle nodeCodex = process(3103, true, CURRENT_USER, "/usr/local/bin/node", STARTED_AT);
        ProcessHandle otherUser = process(3104, true, "someone-else", "/opt/tools/claude", STARTED_AT);
        ProcessHandle noStartTime = process(3105, true, CURRENT_USER, "/opt/tools/codex", null);
        ProcessHandle ended = process(3106, false, CURRENT_USER, "/opt/tools/claude", STARTED_AT);

        DiscoveryResponse result = enabled(claude, codex, nodeCodex, otherUser, noStartTime, ended).discover();

        assertEquals("degraded", result.status());
        assertEquals(2, result.processes().size());
        assertEquals(List.of("claude-code", "codex"), result.processes().stream().map(ProcessDto::agentKind).sorted().toList());
        assertTrue(result.processes().stream().allMatch(process -> process.status().equals("online")));
        assertTrue(result.processes().stream().allMatch(ProcessDto::processAlive));
        assertTrue(result.processes().stream().allMatch(process -> process.taskState().equals("unknown")));
        assertTrue(result.processes().stream().allMatch(process -> process.sessionId() == null));
        assertTrue(result.processes().stream().allMatch(process -> process.capabilities().isEmpty()));
        assertFalse(result.processes().stream().anyMatch(process -> process.id().contains("/")));

        for (ProcessHandle process : List.of(claude, codex, nodeCodex, otherUser, noStartTime, ended)) {
            ProcessHandle.Info info = process.info();
            verify(info, never()).arguments();
            verify(info, never()).commandLine();
        }
        verify(otherUser.info(), never()).command();
    }

    @Test
    void ephemeralIdIsStableForTheSamePidAndStartInstantAndDuplicatesCollapse() {
        ProcessHandle first = process(42, true, CURRENT_USER, "/bin/claude", STARTED_AT);
        ProcessHandle duplicate = process(42, true, CURRENT_USER, "/another/path/claude", STARTED_AT);

        DiscoveryResponse result = enabled(first, duplicate).discover();

        assertEquals("ready", result.status());
        assertEquals(1, result.processes().size());
        assertEquals("42@" + STARTED_AT.getEpochSecond() + "." + STARTED_AT.getNano(), result.processes().get(0).id());
        assertEquals("claude-code", result.processes().get(0).agentKind());
    }

    @Test
    void disabledByDefaultDoesNotEnumerateProcesses() {
        @SuppressWarnings("unchecked")
        java.util.function.Supplier<Stream<ProcessHandle>> inventory = mock(java.util.function.Supplier.class);
        LocalAgentDiscoveryService service = legacyService(false, inventory, () -> CURRENT_USER);

        DiscoveryResponse result = service.discover();

        assertEquals("disabled", result.status());
        assertEquals("Local agent discovery is disabled", result.message());
        assertTrue(result.processes().isEmpty());
        verify(inventory, never()).get();
    }

    @Test
    void missingCurrentOsIdentityFailsClosed() {
        ProcessHandle claude = process(51, true, CURRENT_USER, "/bin/claude", STARTED_AT);
        LocalAgentDiscoveryService service = legacyService(true, () -> Stream.of(claude), () -> null);

        DiscoveryResponse result = service.discover();

        assertEquals("unavailable", result.status());
        assertTrue(result.processes().isEmpty());
        assertNull(result.processes().stream().findFirst().orElse(null));
        verify(claude, never()).info();
    }

    @Test
    void genuineHookSessionMatchesLiveSameUserProcessButNeverBecomesAControlTarget() throws Exception {
        ProcessHandle claude = process(120, true, CURRENT_USER, "/bin/claude", STARTED_AT);
        LocalClaudeSessionRegistry registry = mock(LocalClaudeSessionRegistry.class);
        var record = hook("SessionStart", STARTED_AT.toEpochMilli() + 10);
        when(registry.read("fixture-epoch")).thenReturn(List.of(record));
        var service = legacyService(true, () -> Stream.of(claude), () -> CURRENT_USER, registry,
                java.time.Clock.fixed(STARTED_AT.plusSeconds(60), java.time.ZoneOffset.UTC));
        var result = service.discoverAuthorized("fixture-epoch");
        assertEquals(1, result.sessions().size());
        var session = result.sessions().get(0);
        assertEquals("real-fixture-session", session.sessionId()); assertEquals("live", session.lifecycle());
        assertEquals("claude-hook", session.source()); assertTrue(session.observationOnly());
        assertEquals(record.instanceId(), session.instanceId()); assertEquals(record.generation(), session.lifecycleGeneration());
        assertEquals(result.processes().get(0).id(), session.processId());
        assertEquals("unknown", session.taskState()); assertTrue(session.capabilities().isEmpty());
        assertTrue(result.processes().stream().allMatch(p -> p.sessionId() == null));
        verify(claude.info(), never()).arguments(); verify(claude.info(), never()).commandLine();
    }

    @Test
    void crashEndAndPidReuseIncludingWithinOneSecondCloseTheLiveSessionIdentity() throws Exception {
        for (var candidate : List.of(process(120, false, CURRENT_USER, "/bin/claude", STARTED_AT),
                process(120, true, CURRENT_USER, "/bin/claude", STARTED_AT.plusSeconds(1)),
                process(120, true, CURRENT_USER, "/bin/claude", STARTED_AT.plusMillis(50)))) {
            LocalClaudeSessionRegistry registry = mock(LocalClaudeSessionRegistry.class);
            when(registry.read("fixture-epoch")).thenReturn(List.of(hook("SessionStart", STARTED_AT.toEpochMilli() + 10)));
            var service = legacyService(true, () -> Stream.of(candidate), () -> CURRENT_USER, registry,
                    java.time.Clock.fixed(STARTED_AT.plusSeconds(60), java.time.ZoneOffset.UTC));
            var session = service.discoverAuthorized("fixture-epoch").sessions().get(0);
            assertEquals("live", session.lifecycle()); assertEquals("real-fixture-session", session.sessionId());
            assertFalse(session.processAlive()); assertNull(session.processId()); assertTrue(session.capabilities().isEmpty());
        }
        var registry = mock(LocalClaudeSessionRegistry.class);
        when(registry.read("fixture-epoch")).thenReturn(List.of(hook("SessionEnd", STARTED_AT.toEpochMilli() + 10)));
        var live = process(120, true, CURRENT_USER, "/bin/claude", STARTED_AT);
        var ended = legacyService(true, () -> Stream.of(live), () -> CURRENT_USER, registry,
                java.time.Clock.fixed(STARTED_AT.plusSeconds(60), java.time.ZoneOffset.UTC)).discoverAuthorized("fixture-epoch").sessions().get(0);
        assertEquals("ended", ended.lifecycle()); assertEquals("real-fixture-session", ended.sessionId()); assertTrue(ended.capabilities().isEmpty());
        assertTrue(ended.processAlive());
    }

    @Test
    void missingOrRevokedHookSetupCannotFallBackToAProcessOnlineCompletion() throws Exception {
        @SuppressWarnings("unchecked")
        java.util.function.Supplier<Stream<ProcessHandle>> inventory = mock(java.util.function.Supplier.class);
        LocalClaudeSessionRegistry registry = mock(LocalClaudeSessionRegistry.class);
        when(registry.read("fixture-epoch")).thenThrow(new LocalClaudeSessionRegistry.SetupRequired());
        var result = legacyService(true, inventory, () -> CURRENT_USER, registry, java.time.Clock.systemUTC()).discoverAuthorized("fixture-epoch");
        assertEquals("setup_required", result.status()); assertTrue(result.processes().isEmpty()); assertTrue(result.sessions().isEmpty());
        verify(inventory, never()).get();
    }

    @Test
    void invalidOptionalPiRegistryIsReportedWithoutSuppressingClaudeOrConfirmedProcesses() throws Exception {
        for (Exception failure : List.of(new java.io.IOException("fixture-private-path"),
                new IllegalStateException("fixture-private-content"))) {
            ProcessHandle claude = process(120, true, CURRENT_USER, "/bin/claude", STARTED_AT);
            var registry = mock(LocalClaudeSessionRegistry.class);
            var piRegistry = mock(LocalPiSessionRegistry.class);
            when(registry.read("fixture-epoch")).thenReturn(List.of(hook("SessionStart", STARTED_AT.toEpochMilli() + 10)));
            when(piRegistry.read("fixture-epoch")).thenThrow(failure);
            var service = legacyService(true, () -> Stream.of(claude), () -> CURRENT_USER,
                    registry, piRegistry, java.time.Clock.fixed(STARTED_AT.plusSeconds(60), java.time.ZoneOffset.UTC),
                    pid -> Optional.empty(), pid -> { throw new AssertionError("Invalid Pi records must not bind a process"); });

            var result = service.discoverAuthorized("fixture-epoch");

            assertEquals("degraded", result.status());
            assertEquals(1, result.processes().size());
            assertEquals(1, result.sessions().size());
            assertEquals("claude-code", result.sessions().get(0).agentKind());
            assertEquals("live", result.sessions().get(0).lifecycle());
            assertEquals(List.of(new com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.ObservationErrorDto(
                    "pi-cli", "LOCAL_PI_REGISTRY_UNAVAILABLE")), result.observationErrors());
            assertFalse(result.message().contains("fixture-private"));
            assertTrue(result.sessions().get(0).observationOnly());
            assertTrue(result.sessions().get(0).capabilities().isEmpty());
        }
    }

    @Test
    void invalidCodexIsIsolatedWithoutClearingValidClaudePiOrVerifiedProcesses() throws Exception {
        for (Exception failure : List.of(new java.io.IOException("synthetic-private-path"),
                new IllegalStateException("synthetic-private-content"))) {
            var claude = process(120, true, CURRENT_USER, "/bin/claude", STARTED_AT);
            var pi = process(121, true, CURRENT_USER, "/bin/node", STARTED_AT);
            var registry = mock(LocalClaudeSessionRegistry.class);
            var piRegistry = mock(LocalPiSessionRegistry.class);
            var codexRegistry = mock(LocalCodexSessionRegistry.class);
            when(registry.read("fixture-epoch")).thenReturn(List.of(hook("SessionStart", STARTED_AT.toEpochMilli() + 10)));
            when(piRegistry.read("fixture-epoch")).thenReturn(List.of(new LocalPiSessionRegistry.Record(
                    "b".repeat(64), "synthetic-pi-session", 121, STARTED_AT.getEpochSecond(), STARTED_AT.getNano(),
                    "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", 13, STARTED_AT.toEpochMilli() + 10,
                    STARTED_AT.toEpochMilli() + 20, "agent_start", "startup", null, "running", 2, null, null, null)));
            when(codexRegistry.read("fixture-epoch")).thenThrow(failure);
            var service = legacyService(true, () -> Stream.of(claude), () -> CURRENT_USER,
                    registry, piRegistry, codexRegistry, java.time.Clock.fixed(STARTED_AT.plusSeconds(60), java.time.ZoneOffset.UTC),
                    pid -> Optional.empty(), pid -> pid == 121 ? Optional.of(pi) : Optional.empty());
            var result = service.discoverAuthorized("fixture-epoch");
            assertEquals("degraded", result.status()); assertEquals(2, result.processes().size());
            assertEquals(List.of("claude-code", "pi-cli"), result.sessions().stream().map(row -> row.agentKind()).sorted().toList());
            assertTrue(result.sessions().stream().allMatch(row -> row.lifecycle().equals("live")));
            assertEquals(List.of(new com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.ObservationErrorDto(
                    "codex", "LOCAL_CODEX_REGISTRY_UNAVAILABLE")), result.observationErrors());
            assertFalse(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(result).contains("synthetic-private"));
            verify(claude.info(), never()).arguments(); verify(claude.info(), never()).commandLine();
            verify(pi.info(), never()).arguments(); verify(pi.info(), never()).commandLine();
        }
    }

    @Test
    void claudeFailureDoesNotReadUnconsentedOptionalRegistriesOrProcessInventory() throws Exception {
        var registry = mock(LocalClaudeSessionRegistry.class);
        var piRegistry = mock(LocalPiSessionRegistry.class);
        var codexRegistry = mock(LocalCodexSessionRegistry.class);
        @SuppressWarnings("unchecked")
        java.util.function.Supplier<Stream<ProcessHandle>> inventory = mock(java.util.function.Supplier.class);
        when(registry.read("fixture-epoch")).thenThrow(new java.io.IOException("synthetic-private-content"));
        var service = legacyService(true, inventory, () -> CURRENT_USER, registry, piRegistry, codexRegistry,
                java.time.Clock.systemUTC(), pid -> Optional.empty(), pid -> Optional.empty());
        assertEquals("degraded", service.discoverAuthorized("fixture-epoch").status());
        verify(piRegistry, never()).read(anyString()); verify(codexRegistry, never()).read(anyString());
        verify(inventory, never()).get();
    }

    private static LocalClaudeSessionRegistry.Record hook(String event, long firstSeen) {
        return new LocalClaudeSessionRegistry.Record("a".repeat(64), "real-fixture-session", 120,
                STARTED_AT.getEpochSecond(), STARTED_AT.getNano(), "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", 7, firstSeen, firstSeen + 1,
                event, event.equals("SessionEnd") ? "end" : "startup", null, null);
    }

    private static LocalAgentDiscoveryService enabled(ProcessHandle... processes) {
        return legacyService(true, () -> Stream.of(processes), () -> CURRENT_USER);
    }

    private static ProcessHandle process(long pid, boolean alive, String user, String command, Instant start) {
        ProcessHandle process = mock(ProcessHandle.class);
        ProcessHandle.Info info = mock(ProcessHandle.Info.class);
        when(process.pid()).thenReturn(pid);
        when(process.isAlive()).thenReturn(alive);
        when(process.info()).thenReturn(info);
        when(info.user()).thenReturn(Optional.ofNullable(user));
        when(info.command()).thenReturn(Optional.ofNullable(command));
        when(info.startInstant()).thenReturn(Optional.ofNullable(start));
        return process;
    }
    private static LocalAgentDiscoveryService legacyService(boolean enabled, Supplier<Stream<ProcessHandle>> inventory,
            Supplier<String> user) {
        return new LocalAgentDiscoveryService(enabled, inventory, user);
    }

    private static LocalAgentDiscoveryService legacyService(boolean enabled, Supplier<Stream<ProcessHandle>> inventory,
            Supplier<String> user, LocalClaudeSessionRegistry claude, Clock clock) throws IOException {
        return legacyService(enabled, inventory, user, claude, clock, pid -> Optional.empty());
    }

    private static LocalAgentDiscoveryService legacyService(boolean enabled, Supplier<Stream<ProcessHandle>> inventory,
            Supplier<String> user, LocalClaudeSessionRegistry claude, Clock clock,
            LongFunction<Optional<ProcessHandle>> claudeLookup) throws IOException {
        return legacyService(enabled, inventory, user, claude, null, null, clock, claudeLookup, pid -> Optional.empty());
    }

    private static LocalAgentDiscoveryService legacyService(boolean enabled, Supplier<Stream<ProcessHandle>> inventory,
            Supplier<String> user, LocalClaudeSessionRegistry claude, LocalPiSessionRegistry pi, Clock clock,
            LongFunction<Optional<ProcessHandle>> claudeLookup, LongFunction<Optional<ProcessHandle>> piLookup) throws IOException {
        return legacyService(enabled, inventory, user, claude, pi, null, clock, claudeLookup, piLookup);
    }

    private static LocalAgentDiscoveryService legacyService(boolean enabled, Supplier<Stream<ProcessHandle>> inventory,
            Supplier<String> user, LocalClaudeSessionRegistry claude, LocalPiSessionRegistry pi, LocalCodexSessionRegistry codex,
            Clock clock, LongFunction<Optional<ProcessHandle>> claudeLookup, LongFunction<Optional<ProcessHandle>> piLookup) throws IOException {
        if (claude != null) {
            when(claude.isAuthorizedForEpoch(anyString())).thenReturn(true);
            when(claude.consentForEpoch(anyString())).thenReturn(Optional.of(new ProductConsent(false, false)));
        }
        if (pi != null) {
            boolean consented = mockingDetails(pi).getStubbings().stream().anyMatch(stub -> stub.getInvocation().getMethod().getName().equals("read"));
            when(pi.isAuthorizedForEpoch(anyString())).thenReturn(consented);
            when(pi.consentForEpoch(anyString())).thenReturn(consented ? Optional.of(new ProductConsent(false, false)) : Optional.empty());
        }
        if (codex != null) {
            boolean consented = mockingDetails(codex).getStubbings().stream().anyMatch(stub -> stub.getInvocation().getMethod().getName().equals("read"));
            when(codex.consentForEpoch(anyString())).thenReturn(consented ? Optional.of(new ProductConsent(false, false)) : Optional.empty());
        }
        LongFunction<Optional<ProcessHandle>> runtime = pid -> {
            try (Stream<ProcessHandle> snapshot = inventory.get()) {
                Optional<ProcessHandle> candidate = snapshot.filter(process -> process.pid() == pid).findFirst();
                if (candidate.isPresent()) return candidate;
            }
            return claudeLookup.apply(pid).or(() -> piLookup.apply(pid));
        };
        return new LocalAgentDiscoveryService(enabled, inventory, user, claude, pi, codex, clock,
                runtime, runtime, pid -> Optional.empty(), pid -> runtime.apply(pid).map(process -> {
                    ProcessHandle.Info info = process.info(); Instant start = info.startInstant().orElseThrow();
                    String command = info.command().orElseThrow();
                    return new NativeProcessMetadata(pid, 0, start.getEpochSecond(), start.getNano(),
                            command.substring(command.lastIndexOf('/') + 1), command);
                }));
    }
}
