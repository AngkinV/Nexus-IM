package com.nexus.chat.service.localagent;

import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.DiscoveryResponse;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.ProcessDto;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.ObservationErrorDto;
import org.springframework.beans.factory.annotation.Autowired;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.SessionDto;
import java.time.Clock;
import java.io.IOException;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

@Service
@Profile("!public & !funnel")
public class LocalAgentDiscoveryService {
    private static final String DISABLED_MESSAGE = "Local agent discovery is disabled";
    private static final String UNAVAILABLE_MESSAGE = "Local process discovery is unavailable";
    private static final String DEGRADED_MESSAGE = "Some local processes could not be identified safely";

    private final boolean enabled;
    private final Supplier<Stream<ProcessHandle>> processInventory;
    private final Supplier<String> currentOsUser;
    private final LocalClaudeSessionRegistry registry;
    private final LocalPiSessionRegistry piRegistry;
    private final Clock clock;
    private final java.util.function.LongFunction<Optional<ProcessHandle>> hookProcessLookup;
    private final java.util.function.LongFunction<Optional<ProcessHandle>> piProcessLookup;

    @Autowired
    public LocalAgentDiscoveryService(LocalClaudeSessionRegistry registry, LocalPiSessionRegistry piRegistry) {
        this(true, ProcessHandle::allProcesses, LocalAgentDiscoveryService::currentProcessUser, registry, piRegistry,
                Clock.systemUTC(), ProcessHandle::of, ProcessHandle::of);
    }

    /** Retained for existing callers and focused tests; Spring uses the explicit two-registry constructor above. */
    public LocalAgentDiscoveryService(LocalClaudeSessionRegistry registry) {
        this(true, ProcessHandle::allProcesses, LocalAgentDiscoveryService::currentProcessUser, registry, null,
                Clock.systemUTC(), ProcessHandle::of, pid -> Optional.empty());
    }

    LocalAgentDiscoveryService(boolean enabled, Supplier<Stream<ProcessHandle>> processInventory, Supplier<String> currentOsUser) {
        this(enabled, processInventory, currentOsUser, null, null, Clock.systemUTC(), pid -> Optional.empty(), pid -> Optional.empty());
    }

    LocalAgentDiscoveryService(boolean enabled, Supplier<Stream<ProcessHandle>> processInventory,
                               Supplier<String> currentOsUser, LocalClaudeSessionRegistry registry, Clock clock) {
        this(enabled, processInventory, currentOsUser, registry, null, clock, pid -> Optional.empty(), pid -> Optional.empty());
    }

    LocalAgentDiscoveryService(boolean enabled, Supplier<Stream<ProcessHandle>> processInventory,
                               Supplier<String> currentOsUser, LocalClaudeSessionRegistry registry, Clock clock,
                               java.util.function.LongFunction<Optional<ProcessHandle>> hookProcessLookup) {
        this(enabled, processInventory, currentOsUser, registry, null, clock, hookProcessLookup, pid -> Optional.empty());
    }

    LocalAgentDiscoveryService(boolean enabled, Supplier<Stream<ProcessHandle>> processInventory,
                               Supplier<String> currentOsUser, LocalClaudeSessionRegistry registry,
                               LocalPiSessionRegistry piRegistry, Clock clock,
                               java.util.function.LongFunction<Optional<ProcessHandle>> hookProcessLookup,
                               java.util.function.LongFunction<Optional<ProcessHandle>> piProcessLookup) {
        this.enabled = enabled; this.processInventory = processInventory; this.currentOsUser = currentOsUser;
        this.registry = registry; this.piRegistry = piRegistry; this.clock = clock;
        this.hookProcessLookup = hookProcessLookup; this.piProcessLookup = piProcessLookup;
    }

    /** Called only AFTER JWT + local device proof + account/device grant checks. */
    public DiscoveryResponse discoverAuthorized(String authorizationEpoch) {
        if (!enabled) return new DiscoveryResponse("disabled", DISABLED_MESSAGE, List.of());
        if (authorizationEpoch == null || (registry == null && piRegistry == null)) {
            return new DiscoveryResponse("unavailable", UNAVAILABLE_MESSAGE, List.of());
        }

        Set<String> authorizedKinds = new HashSet<>();
        List<LocalClaudeSessionRegistry.Record> records = List.of();
        List<LocalPiSessionRegistry.Record> piRecords = List.of();
        List<ObservationErrorDto> observationErrors = new ArrayList<>();
        if (registry != null) {
            try {
                if (registry.isAuthorizedForEpoch(authorizationEpoch)) {
                    try {
                        records = registry.read(authorizationEpoch);
                        if (registry.isAuthorizedForEpoch(authorizationEpoch)) authorizedKinds.add("claude-code");
                        else records = List.of();
                    } catch (LocalClaudeSessionRegistry.SetupRequired revokedOrDisabled) {
                        records = List.of();
                    }
                }
            } catch (IOException | RuntimeException e) {
                return new DiscoveryResponse("unavailable", "Local Claude consent metadata is unavailable", List.of());
            }
        }
        if (piRegistry != null) {
            try {
                if (piRegistry.isAuthorizedForEpoch(authorizationEpoch)) {
                    piRecords = piRegistry.read(authorizationEpoch);
                    if (piRegistry.isAuthorizedForEpoch(authorizationEpoch)) authorizedKinds.add("pi-cli");
                    else piRecords = List.of();
                }
            } catch (IOException | RuntimeException e) {
                observationErrors.add(new ObservationErrorDto("pi-cli", "LOCAL_PI_REGISTRY_UNAVAILABLE"));
                piRecords = List.of();
            }
        }
        if (authorizedKinds.isEmpty()) {
            return new DiscoveryResponse(observationErrors.isEmpty() ? "setup_required" : "degraded",
                    "No enabled local product consent for this authorization epoch", List.of(), List.of(), observationErrors);
        }

        // Keep generic discover() unchanged for its existing callers. The authorized route scans only
        // process types backed by a saved, enabled product state bound to this exact authorization epoch.
        DiscoveryResponse inventory = authorizedKinds.contains("claude-code")
                ? discover(Set.of("claude-code"))
                : new DiscoveryResponse("ready", "Authorized Pi registry snapshot", List.of());
        if (!java.util.Set.of("ready", "degraded").contains(inventory.status())) {
            return new DiscoveryResponse(inventory.status(), inventory.message(), List.of(), List.of(), observationErrors);
        }
        List<SessionDto> sessions = new ArrayList<>();
        List<ProcessDto> verifiedProcesses = new ArrayList<>(inventory.processes());
        if (authorizedKinds.contains("claude-code")) for (var record : records) {
            ProcessDto matched = verifiedProcesses.stream().filter(p -> p.agentKind().equals("claude-code")
                    && p.id().startsWith(record.pid() + "@" + record.processStartEpochSeconds() + ".")).findFirst().orElse(null);
            if (matched == null && record.event().equals("SessionStart")) {
                matched = verifiedHookRuntime(record);
                if (matched != null) verifiedProcesses.add(matched);
            }
            boolean live = matched != null && record.event().equals("SessionStart")
                    && record.firstSeenAtMs() > processStart(matched.id()).toEpochMilli()
                    && record.observedAtMs() <= clock.millis() + 30_000;
            // firstSeen > the full live start instant rejects PID reuse even within ps's one-second precision.
            String lifecycle = record.event().equals("SessionEnd") ? "ended" : live ? "live" : "unmatched";
            sessions.add(new SessionDto(record.id(), "claude-code", live ? record.sessionId() : null, lifecycle,
                    "claude-hook", record.instanceId(), record.generation(), live ? matched.id() : null, live,
                    record.event(), record.source(), Instant.ofEpochMilli(record.firstSeenAtMs()).toString(),
                    Instant.ofEpochMilli(record.observedAtMs()).toString(), "unknown", List.of(), true));
        }
        if (authorizedKinds.contains("pi-cli")) for (var record : collapsePiRecords(piRecords)) {
            ProcessDto matched = verifiedPiRuntime(record);
            if (matched != null) verifiedProcesses.add(matched);
            boolean ended = record.event().equals("session_shutdown");
            boolean alive = matched != null;
            String lifecycle = ended ? "ended" : alive ? "live" : "unmatched";
            String sessionId = lifecycle.equals("live") ? record.sessionId() : null;
            String id = LocalDiscoveryAccessService.sha256("pi-cli\n" + record.sessionId() + "\n" +
                    record.instanceId() + "\n" + record.generation());
            sessions.add(new SessionDto(id, "pi-cli", sessionId, lifecycle, "pi-monitor", record.instanceId(),
                    record.generation(), matched == null ? null : matched.id(), alive, record.event(), record.startReason(),
                    Instant.ofEpochMilli(record.firstSeenAtMs()).toString(), Instant.ofEpochMilli(record.observedAtMs()).toString(),
                    record.taskState(), List.of(), true));
        }

        // Recheck saved product state after process and registry reads so a concurrent product revoke
        // removes that product's rows even while a sibling product remains authorized.
        Set<String> currentKinds = new HashSet<>();
        if (authorizedKinds.contains("claude-code")) {
            try {
                if (registry != null && registry.isAuthorizedForEpoch(authorizationEpoch)) currentKinds.add("claude-code");
            } catch (IOException | RuntimeException e) {
                return new DiscoveryResponse("unavailable", "Local Claude consent metadata is unavailable", List.of());
            }
        }
        if (authorizedKinds.contains("pi-cli")) {
            try {
                if (piRegistry != null && piRegistry.isAuthorizedForEpoch(authorizationEpoch)) currentKinds.add("pi-cli");
            } catch (IOException | RuntimeException e) {
                if (observationErrors.stream().noneMatch(error -> error.agentKind().equals("pi-cli"))) {
                    observationErrors.add(new ObservationErrorDto("pi-cli", "LOCAL_PI_REGISTRY_UNAVAILABLE"));
                }
            }
        }
        verifiedProcesses.removeIf(process -> !currentKinds.contains(process.agentKind()));
        sessions.removeIf(session -> !currentKinds.contains(session.agentKind()));
        if (currentKinds.isEmpty()) {
            return new DiscoveryResponse(observationErrors.isEmpty() ? "setup_required" : "degraded",
                    "No enabled local product consent for this authorization epoch", List.of(), List.of(), observationErrors);
        }
        sessions.sort(Comparator.comparing(SessionDto::id));
        verifiedProcesses.sort(Comparator.comparing(ProcessDto::id));
        return new DiscoveryResponse(observationErrors.isEmpty() ? inventory.status() : "degraded",
                "Local hook-backed session snapshot; observation only", verifiedProcesses, sessions, observationErrors);
    }

    private static List<LocalPiSessionRegistry.Record> collapsePiRecords(List<LocalPiSessionRegistry.Record> records) {
        Map<String, List<LocalPiSessionRegistry.Record>> groups = new HashMap<>();
        for (var record : records) {
            String key = record.sessionId() + "\n" + record.instanceId() + "\n" + record.generation() + "\npi-cli";
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(record);
        }
        List<LocalPiSessionRegistry.Record> collapsed = new ArrayList<>();
        Comparator<LocalPiSessionRegistry.Record> newest = Comparator.comparingLong(LocalPiSessionRegistry.Record::observedAtMs)
                .thenComparingLong(LocalPiSessionRegistry.Record::sequence).thenComparing(LocalPiSessionRegistry.Record::id);
        for (List<LocalPiSessionRegistry.Record> group : groups.values()) {
            LocalPiSessionRegistry.Record shutdown = group.stream().filter(row -> row.event().equals("session_shutdown"))
                    .max(newest).orElse(null);
            collapsed.add(shutdown != null ? shutdown : group.stream().max(newest).orElseThrow());
        }
        return collapsed;
    }

    private ProcessDto verifiedPiRuntime(LocalPiSessionRegistry.Record record) {
        try {
            ProcessHandle process = piProcessLookup.apply(record.pid()).orElse(null);
            if (process == null || process.pid() != record.pid() || !process.isAlive()) return null;
            ProcessHandle.Info info = process.info();
            String osUser = currentOsUser.get();
            Instant start = info.startInstant().orElse(null);
            if (osUser == null || osUser.isBlank() || !info.user().filter(osUser::equals).isPresent() || start == null ||
                    start.getEpochSecond() != record.processStartEpochSeconds() ||
                    record.firstSeenAtMs() <= start.toEpochMilli() || record.observedAtMs() > clock.millis() + 30_000 ||
                    !process.isAlive()) return null;
            String id = record.pid() + "@" + start.getEpochSecond() + "." + start.getNano();
            return new ProcessDto(id, "pi-cli", "online", "unknown", null, List.of(), true);
        } catch (RuntimeException e) { return null; }
    }

    private ProcessDto verifiedHookRuntime(LocalClaudeSessionRegistry.Record record) {
        // A Node runtime is considered only for the specific PID in an authorized, genuine hook record.
        try {
            ProcessHandle process = hookProcessLookup.apply(record.pid()).orElse(null);
            if (process == null || process.pid() != record.pid() || !process.isAlive()) return null;
            ProcessHandle.Info info = process.info();
            String osUser = currentOsUser.get();
            if (osUser == null || !info.user().filter(osUser::equals).isPresent()) return null;
            String command = info.command().orElse("");
            String basename = command.substring(Math.max(command.lastIndexOf('/'), command.lastIndexOf('\\')) + 1);
            Instant start = info.startInstant().orElse(null);
            if (!java.util.Set.of("node", "nodejs").contains(basename) || start == null ||
                    start.getEpochSecond() != record.processStartEpochSeconds() ||
                    record.firstSeenAtMs() <= start.toEpochMilli() || record.observedAtMs() > clock.millis() + 30_000 ||
                    !process.isAlive()) return null;
            return new ProcessDto(record.pid() + "@" + start.getEpochSecond() + "." + start.getNano(),
                    "claude-code", "online", "unknown", null, List.of(), true);
        } catch (RuntimeException e) { return null; }
    }

    private static Instant processStart(String id) {
        String[] parts = id.substring(id.indexOf('@') + 1).split("\\.", 2);
        return Instant.ofEpochSecond(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
    }

    DiscoveryResponse discover() {
        return discover(null);
    }

    private DiscoveryResponse discover(Set<String> authorizedKinds) {
        if (!enabled) {
            return new DiscoveryResponse("disabled", DISABLED_MESSAGE, List.of());
        }

        final String osUser;
        try {
            osUser = currentOsUser.get();
        } catch (SecurityException | UnsupportedOperationException exception) {
            return new DiscoveryResponse("unavailable", UNAVAILABLE_MESSAGE, List.of());
        }
        if (osUser == null || osUser.isBlank()) {
            return new DiscoveryResponse("unavailable", UNAVAILABLE_MESSAGE, List.of());
        }

        Map<String, ProcessDto> identified = new HashMap<>();
        boolean degraded = false;
        try (Stream<ProcessHandle> processes = processInventory.get()) {
            List<ProcessHandle> snapshot = processes.limit(4097).toList();
            if (snapshot.size() > 4096) degraded = true;
            for (ProcessHandle process : snapshot.subList(0, Math.min(4096, snapshot.size()))) {
                ProcessHandle.Info info = process.info();
                Optional<String> owner = info.user();
                if (owner.isEmpty() || !osUser.equals(owner.get())) {
                    continue;
                }

                Optional<String> executable = info.command();
                if (executable.isEmpty()) {
                    continue;
                }
                String agentKind = classifyExecutable(executable.get());
                if (agentKind == null || (authorizedKinds != null && !authorizedKinds.contains(agentKind))) {
                    continue;
                }

                Optional<Instant> startedAt = info.startInstant();
                if (startedAt.isEmpty()) {
                    degraded = true;
                    continue;
                }
                if (!process.isAlive()) {
                    continue;
                }

                long pid = process.pid();
                if (pid <= 0) {
                    degraded = true;
                    continue;
                }
                String id = pid + "@" + startedAt.get().getEpochSecond() + "." + startedAt.get().getNano();
                identified.putIfAbsent(id, new ProcessDto(
                        id,
                        agentKind,
                        "online",
                        "unknown",
                        null,
                        List.of(),
                        true));
            }
        } catch (SecurityException | UnsupportedOperationException exception) {
            return new DiscoveryResponse("unavailable", UNAVAILABLE_MESSAGE, List.of());
        } catch (RuntimeException exception) {
            return new DiscoveryResponse("unavailable", UNAVAILABLE_MESSAGE, List.of());
        }

        List<ProcessDto> processes = new ArrayList<>(identified.values());
        processes.sort(Comparator.comparing(ProcessDto::id));
        return new DiscoveryResponse(
                degraded ? "degraded" : "ready",
                degraded ? DEGRADED_MESSAGE : "Local process snapshot",
                processes);
    }

    private static String currentProcessUser() {
        return ProcessHandle.current().info().user().orElse(null);
    }

    private static String classifyExecutable(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        int separator = Math.max(command.lastIndexOf('/'), command.lastIndexOf('\\'));
        String basename = command.substring(separator + 1);
        return switch (basename) {
            case "claude", "claude.exe" -> "claude-code";
            case "codex", "codex.exe" -> "codex";
            default -> null;
        };
    }
}
