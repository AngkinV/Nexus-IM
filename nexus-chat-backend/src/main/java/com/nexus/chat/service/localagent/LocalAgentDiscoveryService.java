package com.nexus.chat.service.localagent;

import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.DiscoveryResponse;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.ProcessDto;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.ObservationErrorDto;
import org.springframework.beans.factory.annotation.Autowired;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.SessionDto;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.ProductConsent;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.NativeProcessMetadata;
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
    private final LocalCodexSessionRegistry codexRegistry;
    private final Clock clock;
    private final java.util.function.LongFunction<Optional<ProcessHandle>> hookProcessLookup;
    private final java.util.function.LongFunction<Optional<ProcessHandle>> piProcessLookup;
    private final java.util.function.LongFunction<Optional<ProcessHandle>> codexProcessLookup;
    private final java.util.function.LongFunction<Optional<NativeProcessMetadata>> nativeProcessLookup;

    @Autowired
    public LocalAgentDiscoveryService(LocalClaudeSessionRegistry registry, LocalPiSessionRegistry piRegistry,
                                      LocalCodexSessionRegistry codexRegistry, LocalDiscoveryFiles files) {
        this(true, ProcessHandle::allProcesses, LocalAgentDiscoveryService::currentProcessUser, registry, piRegistry, codexRegistry,
                Clock.systemUTC(), ProcessHandle::of, ProcessHandle::of, ProcessHandle::of, files::inspectProcess);
    }

    public LocalAgentDiscoveryService(LocalClaudeSessionRegistry registry, LocalPiSessionRegistry piRegistry) {
        this(true, ProcessHandle::allProcesses, LocalAgentDiscoveryService::currentProcessUser, registry, piRegistry, null,
                Clock.systemUTC(), ProcessHandle::of, ProcessHandle::of, pid -> Optional.empty());
    }

    /** Existing callers without a native probe remain observation-only and cannot verify a running instance. */
    public LocalAgentDiscoveryService(LocalClaudeSessionRegistry registry) {
        this(true, ProcessHandle::allProcesses, LocalAgentDiscoveryService::currentProcessUser, registry, null, null,
                Clock.systemUTC(), ProcessHandle::of, pid -> Optional.empty(), pid -> Optional.empty());
    }

    LocalAgentDiscoveryService(boolean enabled, Supplier<Stream<ProcessHandle>> processInventory, Supplier<String> currentOsUser) {
        this(enabled, processInventory, currentOsUser, null, null, null, Clock.systemUTC(), pid -> Optional.empty(), pid -> Optional.empty(), pid -> Optional.empty());
    }

    LocalAgentDiscoveryService(boolean enabled, Supplier<Stream<ProcessHandle>> processInventory,
                               Supplier<String> currentOsUser, LocalClaudeSessionRegistry registry, Clock clock) {
        this(enabled, processInventory, currentOsUser, registry, null, null, clock, pid -> Optional.empty(), pid -> Optional.empty(), pid -> Optional.empty());
    }

    LocalAgentDiscoveryService(boolean enabled, Supplier<Stream<ProcessHandle>> processInventory,
                               Supplier<String> currentOsUser, LocalClaudeSessionRegistry registry, Clock clock,
                               java.util.function.LongFunction<Optional<ProcessHandle>> hookProcessLookup) {
        this(enabled, processInventory, currentOsUser, registry, null, null, clock, hookProcessLookup, pid -> Optional.empty(), pid -> Optional.empty());
    }

    LocalAgentDiscoveryService(boolean enabled, Supplier<Stream<ProcessHandle>> processInventory,
                               Supplier<String> currentOsUser, LocalClaudeSessionRegistry registry,
                               LocalPiSessionRegistry piRegistry, Clock clock,
                               java.util.function.LongFunction<Optional<ProcessHandle>> hookProcessLookup,
                               java.util.function.LongFunction<Optional<ProcessHandle>> piProcessLookup) {
        this(enabled, processInventory, currentOsUser, registry, piRegistry, null, clock, hookProcessLookup, piProcessLookup, pid -> Optional.empty());
    }

    LocalAgentDiscoveryService(boolean enabled, Supplier<Stream<ProcessHandle>> processInventory,
                               Supplier<String> currentOsUser, LocalClaudeSessionRegistry registry,
                               LocalPiSessionRegistry piRegistry, LocalCodexSessionRegistry codexRegistry, Clock clock,
                               java.util.function.LongFunction<Optional<ProcessHandle>> hookProcessLookup,
                               java.util.function.LongFunction<Optional<ProcessHandle>> piProcessLookup) {
        this(enabled, processInventory, currentOsUser, registry, piRegistry, codexRegistry, clock,
                hookProcessLookup, piProcessLookup, pid -> Optional.empty());
    }

    LocalAgentDiscoveryService(boolean enabled, Supplier<Stream<ProcessHandle>> processInventory,
                               Supplier<String> currentOsUser, LocalClaudeSessionRegistry registry,
                               LocalPiSessionRegistry piRegistry, LocalCodexSessionRegistry codexRegistry, Clock clock,
                               java.util.function.LongFunction<Optional<ProcessHandle>> hookProcessLookup,
                               java.util.function.LongFunction<Optional<ProcessHandle>> piProcessLookup,
                               java.util.function.LongFunction<Optional<ProcessHandle>> codexProcessLookup) {
        this(enabled, processInventory, currentOsUser, registry, piRegistry, codexRegistry, clock,
                hookProcessLookup, piProcessLookup, codexProcessLookup, pid -> Optional.empty());
    }

    LocalAgentDiscoveryService(boolean enabled, Supplier<Stream<ProcessHandle>> processInventory,
                               Supplier<String> currentOsUser, LocalClaudeSessionRegistry registry,
                               LocalPiSessionRegistry piRegistry, LocalCodexSessionRegistry codexRegistry, Clock clock,
                               java.util.function.LongFunction<Optional<ProcessHandle>> hookProcessLookup,
                               java.util.function.LongFunction<Optional<ProcessHandle>> piProcessLookup,
                               java.util.function.LongFunction<Optional<ProcessHandle>> codexProcessLookup,
                               java.util.function.LongFunction<Optional<NativeProcessMetadata>> nativeProcessLookup) {
        this.enabled = enabled; this.processInventory = processInventory; this.currentOsUser = currentOsUser;
        this.registry = registry; this.piRegistry = piRegistry; this.codexRegistry = codexRegistry; this.clock = clock;
        this.hookProcessLookup = hookProcessLookup; this.piProcessLookup = piProcessLookup; this.codexProcessLookup = codexProcessLookup;
        this.nativeProcessLookup = nativeProcessLookup;
    }

    /** Called only AFTER JWT + local device proof + account/device grant checks. */
    private static final List<String> OBSERVATION_PRODUCTS = List.of("claude-code", "pi-cli", "codex");
    public static List<String> normalizeObservationProducts(List<String> products) {
        if (products == null || products.isEmpty() || products.size() > OBSERVATION_PRODUCTS.size() ||
                products.stream().anyMatch(kind -> kind == null || !OBSERVATION_PRODUCTS.contains(kind)) ||
                new java.util.HashSet<>(products).size() != products.size()) {
            throw new IllegalArgumentException("LOCAL_DISCOVERY_INVALID_PRODUCTS");
        }
        return OBSERVATION_PRODUCTS.stream().filter(products::contains).toList();
    }

    public DiscoveryResponse discoverAuthorized(String authorizationEpoch) {
        return discoverAuthorized(authorizationEpoch, OBSERVATION_PRODUCTS);
    }

    public DiscoveryResponse discoverAuthorized(String authorizationEpoch, List<String> products) {
        if (!enabled) return new DiscoveryResponse("disabled", DISABLED_MESSAGE, List.of());
        if (authorizationEpoch == null || (registry == null && piRegistry == null && codexRegistry == null)) {
            return new DiscoveryResponse("unavailable", UNAVAILABLE_MESSAGE, List.of());
        }

        Set<String> authorizedKinds = new HashSet<>();
        List<LocalClaudeSessionRegistry.Record> records = List.of();
        List<LocalPiSessionRegistry.Record> piRecords = List.of();
        List<LocalCodexSessionRegistry.Record> codexRecords = List.of();
        List<ObservationErrorDto> observationErrors = new ArrayList<>();
        if (products.contains("claude-code") && registry != null) {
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
                observationErrors.add(new ObservationErrorDto("claude-code", "LOCAL_CLAUDE_REGISTRY_UNAVAILABLE"));
                records = List.of();
            }
        }
        if (products.contains("pi-cli") && piRegistry != null) {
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
        if (products.contains("codex") && codexRegistry != null) {
            try {
                if (codexRegistry.consentForEpoch(authorizationEpoch).isPresent()) {
                    codexRecords = codexRegistry.read(authorizationEpoch);
                    if (codexRegistry.consentForEpoch(authorizationEpoch).isPresent()) authorizedKinds.add("codex");
                    else codexRecords = List.of();
                }
            } catch (IOException | RuntimeException e) {
                observationErrors.add(new ObservationErrorDto("codex", "LOCAL_CODEX_REGISTRY_UNAVAILABLE"));
                codexRecords = List.of();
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
            authorizedKinds.remove("claude-code");
            records = List.of();
            observationErrors.add(new ObservationErrorDto("claude-code", "LOCAL_CLAUDE_PROCESS_UNAVAILABLE"));
            inventory = new DiscoveryResponse("degraded", "Local Claude process metadata is unavailable", List.of());
        }
        List<SessionDto> sessions = new ArrayList<>();
        List<ProcessDto> verifiedProcesses = new ArrayList<>(inventory.processes());
        if (authorizedKinds.contains("claude-code")) for (var record : records) {
            ProcessDto matched = verifiedRuntime(record.pid(), record.processStartEpochSeconds(), record.processStartNanos(),
                    record.firstSeenAtMs(), record.observedAtMs(), "claude-code", hookProcessLookup);
            if (matched != null) verifiedProcesses.add(matched);
            boolean alive = matched != null && record.firstSeenAtMs() > processStart(matched.id()).toEpochMilli()
                    && record.observedAtMs() <= clock.millis() + 30_000;
            String lifecycle = record.event().equals("SessionEnd") ? "ended" : "live";
            sessions.add(new SessionDto(record.id(), "claude-code", record.sessionId(), lifecycle,
                    "claude-hook", record.instanceId(), record.generation(), alive ? matched.id() : null, alive,
                    record.event(), record.source(), Instant.ofEpochMilli(record.firstSeenAtMs()).toString(),
                    Instant.ofEpochMilli(record.observedAtMs()).toString(), "unknown", List.of(), true,
                    record.cwd(), null, record.controllingTty()));
        }
        if (authorizedKinds.contains("pi-cli")) for (var record : piRecords) {
            ProcessDto matched = verifiedRuntime(record.pid(), record.processStartEpochSeconds(), record.processStartNanos(),
                    record.firstSeenAtMs(), record.observedAtMs(), "pi-cli", piProcessLookup);
            if (matched != null) verifiedProcesses.add(matched);
            boolean ended = record.event().equals("session_shutdown");
            boolean alive = matched != null;
            String lifecycle = ended ? "ended" : "live";
            String sessionId = record.sessionId();
            String id = LocalDiscoveryAccessService.sha256("pi-cli\n" + record.sessionId() + "\n" +
                    record.instanceId() + "\n" + record.generation());
            sessions.add(new SessionDto(id, "pi-cli", sessionId, lifecycle, "pi-monitor", record.instanceId(),
                    record.generation(), matched == null ? null : matched.id(), alive, record.event(), record.startReason(),
                    Instant.ofEpochMilli(record.firstSeenAtMs()).toString(), Instant.ofEpochMilli(record.observedAtMs()).toString(),
                    record.taskState(), List.of(), true, record.cwd(), record.sessionFile(), record.controllingTty()));
        }
        if (authorizedKinds.contains("codex")) for (var record : codexRecords) {
            if (record.pid() == 0) {
                sessions.add(new SessionDto(record.id(), "codex", null, "unmatched", "codex-hook", record.instanceId(),
                        record.generation(), null, false, record.event(), record.source(),
                        Instant.ofEpochMilli(record.firstSeenAtMs()).toString(), Instant.ofEpochMilli(record.observedAtMs()).toString(),
                        "unknown", List.of(), true, null, null, null, record.authorizationEpoch()));
                continue;
            }
            ProcessDto matched = verifiedRuntime(record.pid(), record.processStartEpochSeconds(), record.processStartNanos(),
                    record.firstSeenAtMs(), record.observedAtMs(), "codex", codexProcessLookup);
            if (matched != null) verifiedProcesses.add(matched);
            boolean alive = matched != null;
            String lifecycle = record.event().equals("SessionEnd") ? "ended" : "live";
            String id = LocalDiscoveryAccessService.sha256("codex\n" + record.sessionId() + "\n" +
                    record.instanceId() + "\n" + record.generation());
            sessions.add(new SessionDto(id, "codex", record.sessionId(), lifecycle, "codex-hook", record.instanceId(),
                    record.generation(), alive ? matched.id() : null, alive, record.event(), record.source(),
                    Instant.ofEpochMilli(record.firstSeenAtMs()).toString(), Instant.ofEpochMilli(record.observedAtMs()).toString(),
                    "unknown", List.of(), true, record.cwd(), null, record.controllingTty(), authorizationEpoch));
        }

        // Recheck saved product state after process and registry reads so a concurrent product revoke
        // removes that product's rows even while a sibling product remains authorized.
        Set<String> currentKinds = new HashSet<>();
        if (authorizedKinds.contains("claude-code")) {
            try {
                Optional<ProductConsent> scope = registry.consentForEpoch(authorizationEpoch);
                if (scope.isPresent()) {
                    currentKinds.add("claude-code");
                    if (!scope.get().workspaceBinding()) {
                        sessions.replaceAll(session -> session.agentKind().equals("claude-code") ? withoutWorkspace(session) : session);
                    }
                    if (!scope.get().terminalFocus()) sessions.replaceAll(session -> session.agentKind().equals("claude-code") ? withoutTerminal(session) : session);
                }
            } catch (IOException | RuntimeException e) {
                currentKinds.remove("claude-code");
                if (observationErrors.stream().noneMatch(error -> error.agentKind().equals("claude-code"))) {
                    observationErrors.add(new ObservationErrorDto("claude-code", "LOCAL_CLAUDE_REGISTRY_UNAVAILABLE"));
                }
            }
        }
        if (authorizedKinds.contains("pi-cli")) {
            try {
                Optional<ProductConsent> scope = piRegistry.consentForEpoch(authorizationEpoch);
                if (scope.isPresent()) {
                    currentKinds.add("pi-cli");
                    if (!scope.get().workspaceBinding()) {
                        sessions.replaceAll(session -> session.agentKind().equals("pi-cli") ? withoutWorkspace(session) : session);
                    }
                    if (!scope.get().terminalFocus()) sessions.replaceAll(session -> session.agentKind().equals("pi-cli") ? withoutTerminal(session) : session);
                }
            } catch (IOException | RuntimeException e) {
                currentKinds.remove("pi-cli");
                if (observationErrors.stream().noneMatch(error -> error.agentKind().equals("pi-cli"))) {
                    observationErrors.add(new ObservationErrorDto("pi-cli", "LOCAL_PI_REGISTRY_UNAVAILABLE"));
                }
            }
        }
        if (authorizedKinds.contains("codex")) {
            try {
                Optional<ProductConsent> scope = codexRegistry.consentForEpoch(authorizationEpoch);
                if (scope.isPresent()) {
                    currentKinds.add("codex");
                    if (!scope.get().workspaceBinding()) sessions.replaceAll(session -> session.agentKind().equals("codex") ? withoutWorkspace(session) : session);
                    if (!scope.get().terminalFocus()) sessions.replaceAll(session -> session.agentKind().equals("codex") ? withoutTerminal(session) : session);
                }
            } catch (IOException | RuntimeException e) {
                if (observationErrors.stream().noneMatch(error -> error.agentKind().equals("codex"))) {
                    observationErrors.add(new ObservationErrorDto("codex", "LOCAL_CODEX_REGISTRY_UNAVAILABLE"));
                }
            }
        }
        verifiedProcesses.removeIf(process -> !currentKinds.contains(process.agentKind()));
        sessions.removeIf(session -> !currentKinds.contains(session.agentKind()));
        if (currentKinds.isEmpty()) {
            return new DiscoveryResponse(observationErrors.isEmpty() ? "setup_required" : "degraded",
                    "No enabled local product consent for this authorization epoch", List.of(), List.of(), observationErrors);
        }
        Map<String, Integer> identityCounts = new HashMap<>(), activeProcessCounts = new HashMap<>();
        for (SessionDto session : sessions) {
            String identity = session.agentKind() + "\n" + session.sessionId() + "\n" + session.instanceId() + "\n" + session.lifecycleGeneration();
            identityCounts.merge(identity, 1, Integer::sum);
            if (session.processAlive() && session.lifecycle().equals("live")) activeProcessCounts.merge(session.agentKind() + "\n" + session.processId(), 1, Integer::sum);
        }
        Set<String> ambiguousProducts = new HashSet<>();
        sessions.removeIf(session -> {
            String identity = session.agentKind() + "\n" + session.sessionId() + "\n" + session.instanceId() + "\n" + session.lifecycleGeneration();
            if (identityCounts.get(identity) == 1 && (!session.processAlive() || !session.lifecycle().equals("live") ||
                    activeProcessCounts.get(session.agentKind() + "\n" + session.processId()) == 1)) return false;
            ambiguousProducts.add(session.agentKind());
            return true;
        });
        for (String kind : ambiguousProducts) observationErrors.add(new ObservationErrorDto(kind, "LOCAL_SESSION_IDENTITY_AMBIGUOUS"));
        Map<String, ProcessDto> uniqueProcesses = new HashMap<>();
        for (ProcessDto process : verifiedProcesses) uniqueProcesses.put(process.id().substring(0, process.id().indexOf('@')), process);
        verifiedProcesses = new ArrayList<>(uniqueProcesses.values());
        sessions.sort(Comparator.comparing(SessionDto::id));
        verifiedProcesses.sort(Comparator.comparing(ProcessDto::id));
        return new DiscoveryResponse(observationErrors.isEmpty() ? inventory.status() : "degraded",
                "Local hook-backed session snapshot; observation only", verifiedProcesses, sessions, observationErrors,
                !codexRecords.isEmpty() || observationErrors.stream().anyMatch(error -> error.agentKind().equals("codex")) ? authorizationEpoch : null);
    }

    private static SessionDto withoutWorkspace(SessionDto session) {
        return new SessionDto(session.id(), session.agentKind(), session.sessionId(), session.lifecycle(), session.source(),
                session.instanceId(), session.lifecycleGeneration(), session.processId(), session.processAlive(), session.event(),
                session.startSource(), session.startedAt(), session.observedAt(), session.taskState(), session.capabilities(),
                session.observationOnly(), null, null, session.controllingTty(), session.authorizationEpoch());
    }

    private static SessionDto withoutTerminal(SessionDto session) {
        return new SessionDto(session.id(), session.agentKind(), session.sessionId(), session.lifecycle(), session.source(),
                session.instanceId(), session.lifecycleGeneration(), session.processId(), session.processAlive(), session.event(),
                session.startSource(), session.startedAt(), session.observedAt(), session.taskState(), session.capabilities(),
                session.observationOnly(), session.cwd(), session.sessionFile(), null, session.authorizationEpoch());
    }

    private ProcessDto verifiedRuntime(long pid, long seconds, long nanos, long firstSeenAtMs, long observedAtMs,
                                       String kind, java.util.function.LongFunction<Optional<ProcessHandle>> lookup) {
        if (nanos < 0) return null;
        try {
            ProcessHandle process = lookup.apply(pid).orElse(null);
            if (process == null || process.pid() != pid || !process.isAlive()) return null;
            ProcessHandle.Info info = process.info();
            String osUser = currentOsUser.get();
            Instant start = info.startInstant().orElse(null);
            NativeProcessMetadata nativeProcess = nativeProcessLookup.apply(pid).orElse(null);
            if (osUser == null || osUser.isBlank() || !info.user().filter(osUser::equals).isPresent() || start == null ||
                    nativeProcess == null || nativeProcess.pid() != pid || nativeProcess.startEpochSeconds() != seconds ||
                    nativeProcess.startNanos() != nanos ||
                    start.toEpochMilli() != seconds * 1000L + nanos / 1_000_000L ||
                    firstSeenAtMs <= start.toEpochMilli() || observedAtMs > clock.millis() + 30_000) return null;
            String command = info.command().orElse("");
            String basename = command.substring(Math.max(command.lastIndexOf('/'), command.lastIndexOf('\\')) + 1);
            Set<String> executables = switch (kind) {
                case "claude-code" -> Set.of("claude");
                case "codex" -> Set.of("codex");
                case "pi-cli" -> Set.of("node", "nodejs");
                default -> Set.of();
            };
            if (!executables.contains(basename) || !executables.contains(nativeProcess.executable()) || !process.isAlive()) return null;
            return new ProcessDto(pid + "@" + seconds + "." + nanos, kind, "online", "unknown", null, List.of(), true);
        } catch (RuntimeException unavailable) { return null; }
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
