package com.nexus.chat.service.terminal;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;

import static com.nexus.chat.service.terminal.TerminalDtos.*;

/** Bounded, account-scoped process memory. No database, Agent process or outbound socket access. */
@Service
public class TerminalAgentService {
    static final int MAX_HOSTS = 16, MAX_TARGETS = 16, MAX_EVENTS = 128, MAX_RECEIPTS = 64, MAX_COMMANDS = 64;
    // Wire lengths are UTF-16 code units; reject malformed Unicode instead of splitting a pair.
    static final int MAX_NAME_UNITS = 160, MAX_EVENT_TEXT_UNITS = 4096;
    private static final Set<String> STATES = Set.of("idle", "running", "waiting_approval", "completed", "interrupted", "failed", "unknown", "unsupported");
    private static final Set<String> ACTIONS = Set.of("send", "stop", "reconnect");
    private final TerminalConnectorProperties config;
    private final Clock clock;
    private final Function<String, String> environment;
    private final Map<String, Host> hosts = new LinkedHashMap<>();
    private final Map<String, String> ownerRequests = new HashMap<>();

    @Autowired
    public TerminalAgentService(TerminalConnectorProperties config) { this(config, Clock.systemUTC(), System::getenv); }
    TerminalAgentService(TerminalConnectorProperties config, Clock clock, Function<String, String> environment) {
        this.config = config; this.clock = clock; this.environment = environment;
    }
    private static final class Host {
        Long owner; String id, name, location, epoch, connector; Instant seen; boolean revoked;
        final Map<String, Target> targets = new LinkedHashMap<>();
    }
    private static final class Target {
        final String id = "et_" + UUID.randomUUID();
        String external, instance, kind, product, name, state = "unknown", turn, reason, protocolCommit, serverUserAgent;
        long generation, cursor, sequence; Instant seen; boolean present;
        Set<String> capabilities = Set.of();
        final Deque<Event> events = new ArrayDeque<>();
        final Map<String, Grant> grants = new HashMap<>();
        final Map<String, Command> commands = new LinkedHashMap<>();
    }
    private record Grant(String id, String action, String epoch, String instance, long generation, String turn, String state, Instant expires) {}
    private static final class Command {
        CommandRequest request; String stateAtCreation, status = "queued", code = "QUEUED", turn;
        Instant created, updated, expires; boolean offered, claimed;
    }
    private Instant now() { return clock.instant(); }
    private static ResponseStatusException error(HttpStatus status, String code) { return new ResponseStatusException(status, code); }
    private void enabled() { if (!config.isEnabled()) throw error(HttpStatus.SERVICE_UNAVAILABLE, "TERMINAL_DISABLED"); }
    private static String id(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_.:-]{1,160}")) throw error(HttpStatus.BAD_REQUEST, "TERMINAL_INVALID_ID");
        return value;
    }
    private static String product(String value) {
        if (value == null) return "unknown";
        if (!value.matches("[A-Za-z0-9_.:-]{1,80}")) throw error(HttpStatus.BAD_REQUEST, "TERMINAL_INVALID_PRODUCT");
        return value;
    }
    private static boolean validUnicode(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i))) return false;
            } else if (Character.isLowSurrogate(c)) return false;
        }
        return true;
    }
    private static String label(String value, int max) {
        if (value == null || value.isBlank() || value.length() > max || !validUnicode(value) || value.chars().anyMatch(c -> c < 32 && c != 10 && c != 9))
            throw error(HttpStatus.BAD_REQUEST, "TERMINAL_INVALID_TEXT");
        return value;
    }
    private TerminalConnectorProperties.HostBinding configured(String hostId) {
        enabled(); var binding = config.getHosts().get(id(hostId));
        if (binding == null || binding.getOwnerUserId() == null || binding.getCredentialEnv() == null ||
                !binding.getCredentialEnv().matches("[A-Z][A-Z0-9_]{2,100}")) throw error(HttpStatus.FORBIDDEN, "TERMINAL_HOST_DENIED");
        return binding;
    }
    private void ownerConfigured(Long owner, String hostId) {
        if (owner == null || !owner.equals(configured(hostId).getOwnerUserId())) throw error(HttpStatus.FORBIDDEN, "TERMINAL_HOST_DENIED");
    }
    private Host ownerHost(Long owner, String hostId) {
        ownerConfigured(owner, hostId); Host host = hosts.get(hostId);
        if (host == null || !owner.equals(host.owner)) throw error(HttpStatus.NOT_FOUND, "TERMINAL_HOST_NOT_REGISTERED");
        expire(host); return host;
    }
    private Host connectorHost(String hostId, String authorization) {
        var binding = configured(hostId);
        String secret = environment.apply(binding.getCredentialEnv());
        String supplied = authorization != null && authorization.startsWith("Bearer ") ? authorization.substring(7) : "";
        if (secret == null || secret.length() < 32 || !MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8)))
            throw error(HttpStatus.UNAUTHORIZED, "TERMINAL_CONNECTOR_DENIED");
        Host host = hosts.get(hostId);
        if (host == null || host.revoked || !binding.getOwnerUserId().equals(host.owner)) throw error(HttpStatus.FORBIDDEN, "TERMINAL_HOST_REVOKED");
        expire(host); return host;
    }
    private boolean live(Host h) { return !h.revoked && h.epoch != null && h.seen != null && h.seen.plusSeconds(15).isAfter(now()); }
    private void invalidate(Target t, String code) {
        t.grants.clear();
        for (Command c : t.commands.values()) if (Set.of("queued", "dispatched", "executing").contains(c.status) || awaitingInterrupt(c)) {
            c.status = c.claimed || c.offered ? "unknown" : "rejected"; c.code = code; c.updated = now();
        }
    }
    private void expire(Host h) {
        if (!live(h)) for (Target t : h.targets.values()) invalidate(t, "CONNECTION_STALE");
        for (Target t : h.targets.values()) {
            t.grants.values().removeIf(g -> !g.expires().isAfter(now()));
            for (Command c : t.commands.values()) if ((Set.of("queued", "dispatched", "executing").contains(c.status) || awaitingInterrupt(c)) && !c.expires.isAfter(now())) {
                c.status = c.claimed || c.offered ? "unknown" : "rejected"; c.code = "COMMAND_EXPIRED"; c.updated = now();
            }
        }
    }
    private Host hostOf(Long owner, String targetId) {
        enabled();
        for (Host h : hosts.values()) if (Objects.equals(owner, h.owner) && h.targets.values().stream().anyMatch(t -> t.id.equals(targetId))) {
            ownerConfigured(owner, h.id); expire(h); return h;
        }
        throw error(HttpStatus.NOT_FOUND, "TERMINAL_TARGET_NOT_FOUND");
    }
    private Target targetOf(Host h, String targetId) {
        return h.targets.values().stream().filter(t -> t.id.equals(targetId)).findFirst().orElseThrow(() -> error(HttpStatus.NOT_FOUND, "TERMINAL_TARGET_NOT_FOUND"));
    }
    private void binding(Host h, Target t, String epoch, String external, String instance, long generation) {
        if (!live(h) || !t.present || !Objects.equals(h.epoch, epoch) || !Objects.equals(t.external, external) ||
                !Objects.equals(t.instance, instance) || t.generation != generation) throw error(HttpStatus.CONFLICT, "TERMINAL_STALE_BINDING");
    }
    private static boolean awaitingInterrupt(Command c) {
        return "stop".equals(c.request.action()) && "accepted".equals(c.status);
    }
    private static boolean unresolved(Target t) {
        return t.commands.values().stream().anyMatch(c -> "unknown".equals(c.status) || awaitingInterrupt(c));
    }
    private boolean controlAllowed(Host h, Target t) {
        var policy = configured(h.id);
        return "codex".equals(t.kind) && policy.isCodexControlEnabled() &&
                CODEX_PROTOCOL_COMMIT.equals(policy.getCodexProtocolCommit()) && CODEX_PROTOCOL_COMMIT.equals(t.protocolCommit) &&
                t.serverUserAgent != null && policy.getCodexUserAgents().contains(t.serverUserAgent);
    }
    private static String safeUnsupportedReason(String reason) {
        return reason != null && Set.of("CODEX_THREAD_NOT_FOUND", "CODEX_THREAD_LIST_INCOMPLETE", "CODEX_THREAD_STATE_UNSUPPORTED",
                "CODEX_SERVER_REQUEST_UNSUPPORTED", "CODEX_DISCONNECTED", "CODEX_CONTROL_NOT_CONFIGURED").contains(reason)
                ? reason : "CODEX_THREAD_STATE_UNSUPPORTED";
    }
    private void reportCapabilities(Host h, Target t, TargetReport report) {
        t.capabilities = Set.of();
        t.protocolCommit = null; t.serverUserAgent = null;
        if (!"codex".equals(t.kind)) { t.reason = "CLAUDE_ATTACH_UNSUPPORTED"; return; }
        var hostConfig = configured(h.id);
        if (!hostConfig.isCodexControlEnabled()) { t.reason = "CODEX_CONTROL_NOT_CONFIGURED"; return; }
        if (!CODEX_PROTOCOL_COMMIT.equals(hostConfig.getCodexProtocolCommit()) ||
                !CODEX_PROTOCOL_COMMIT.equals(report.protocolCommit()) || !report.protocolVerified() ||
                report.serverUserAgent() == null || report.serverUserAgent().length() > 160 || !validUnicode(report.serverUserAgent()) ||
                !hostConfig.getCodexUserAgents().contains(report.serverUserAgent())) {
            t.reason = "CODEX_PROTOCOL_NOT_ALLOWED"; return;
        }
        t.protocolCommit = report.protocolCommit(); t.serverUserAgent = report.serverUserAgent();
        Set<String> caps = new HashSet<>();
        List<String> supplied = report.capabilities() == null ? List.of() : report.capabilities();
        if (supplied.stream().anyMatch(cap -> cap == null || !ACTIONS.contains(cap)) || new HashSet<>(supplied).size() != supplied.size()) {
            t.reason = "CODEX_CAPABILITIES_UNSUPPORTED"; return;
        }
        if ("running".equals(t.state) && t.turn != null && supplied.contains("send")) caps.add("send");
        if ("running".equals(t.state) && t.turn != null && supplied.contains("stop")) caps.add("stop");
        if (Set.of("idle", "unknown", "completed", "interrupted", "failed").contains(t.state) && t.turn == null && supplied.contains("reconnect")) caps.add("reconnect");
        t.capabilities = Set.copyOf(caps); t.reason = caps.isEmpty() ? safeUnsupportedReason(report.unsupportedReason()) : null;
    }

    private static String cursorToken(Host h, Target t, long cursor) {
        String raw = String.join("|", h.id, h.epoch, t.id, t.instance, Long.toString(t.generation), Long.toString(cursor));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }
    private static long parseCursor(String token, Host h, Target t) {
        if (token == null || token.isEmpty()) return 0;
        try {
            if (token.length() > 2048) throw new IllegalArgumentException();
            String decoded = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
            String[] fields = decoded.split("[|]", -1);
            if (fields.length != 6 || !fields[0].equals(h.id) || !fields[1].equals(h.epoch) ||
                    !fields[2].equals(t.id) || !fields[3].equals(t.instance) || Long.parseLong(fields[4]) != t.generation)
                throw new IllegalArgumentException();
            long cursor = Long.parseLong(fields[5]);
            if (cursor < 0 || cursor > t.cursor) throw new IllegalArgumentException();
            return cursor;
        } catch (RuntimeException invalid) { throw error(HttpStatus.CONFLICT, "TERMINAL_CURSOR_EXPIRED"); }
    }

    public synchronized List<HostView> hosts(Long owner) {
        enabled(); List<HostView> result = new ArrayList<>();
        config.getHosts().forEach((key, b) -> {
            if (Objects.equals(owner, b.getOwnerUserId())) {
                Host h = hosts.get(key); if (h != null) expire(h);
                result.add(h == null ? new HostView(key, key, "remote", "unregistered", null, null, false) : view(h));
            }
        });
        return result;
    }
    public synchronized HostView register(Long owner, RegisterHost r) {
        ownerConfigured(owner, r.hostId());
        if (!r.confirmed() || !("local".equals(r.location()) || "remote".equals(r.location()))) throw error(HttpStatus.BAD_REQUEST, "TERMINAL_CONFIRM_HOST");
        if (hosts.containsKey(r.hostId())) throw error(HttpStatus.CONFLICT, "TERMINAL_HOST_ALREADY_REGISTERED");
        if (hosts.size() >= MAX_HOSTS) throw error(HttpStatus.TOO_MANY_REQUESTS, "TERMINAL_HOST_LIMIT");
        Host h = new Host(); h.owner = owner; h.id = r.hostId(); h.name = label(r.name(), 100); h.location = r.location(); hosts.put(h.id, h);
        return view(h);
    }
    public synchronized HostView revoke(Long owner, String hostId) {
        Host h = ownerHost(owner, hostId); h.revoked = true;
        h.targets.values().forEach(t -> invalidate(t, "HOST_REVOKED")); return view(h);
    }
    public synchronized HostView connect(String authorization, Connect r) {
        Host h = connectorHost(r.hostId(), authorization); String connector = id(r.connectorInstanceId());
        if (live(h) && !Objects.equals(h.connector, connector)) throw error(HttpStatus.CONFLICT, "TERMINAL_CONNECTOR_ALREADY_ACTIVE");
        h.targets.values().forEach(t -> {
            invalidate(t, "HOST_RECONNECTED"); t.generation++; t.present = false;
            t.state = "unknown"; t.turn = null; t.events.clear(); t.cursor = t.sequence = 0;
        });
        h.epoch = UUID.randomUUID().toString(); h.connector = connector; h.seen = now(); return view(h);
    }
    private void requireConnection(Host h, String connector, String epoch) {
        if (!live(h) || !Objects.equals(h.connector, connector) || !Objects.equals(h.epoch, epoch)) throw error(HttpStatus.CONFLICT, "TERMINAL_CONNECTION_EXPIRED");
    }
    public synchronized ExchangeResult exchange(String authorization, Exchange r) {
        Host h = connectorHost(r.hostId(), authorization); requireConnection(h, r.connectorInstanceId(), r.hostEpoch());
        var reports = r.targets() == null ? List.<TargetReport>of() : r.targets();
        var eventBatch = r.events() == null ? List.<EventReport>of() : r.events();
        var receiptBatch = r.receipts() == null ? List.<ReceiptReport>of() : r.receipts();
        if (reports.size() > MAX_TARGETS || eventBatch.size() > MAX_EVENTS || receiptBatch.size() > MAX_RECEIPTS)
            throw error(HttpStatus.PAYLOAD_TOO_LARGE, "TERMINAL_BATCH_LIMIT");
        Set<String> reported = new HashSet<>();
        int newTargets = 0;
        for (TargetReport report : reports) {
            if (report == null) throw error(HttpStatus.BAD_REQUEST, "TERMINAL_INVALID_TARGET");
            id(report.externalSessionId()); id(report.instanceId()); label(report.name(), MAX_NAME_UNITS);
            if (report.taskState() == null || !STATES.contains(report.taskState()) || !("codex".equals(report.kind()) || "claude".equals(report.kind())) ||
                    !reported.add(report.externalSessionId())) throw error(HttpStatus.BAD_REQUEST, "TERMINAL_INVALID_TARGET");
            product(report.product());
            if (report.activeTurnId() != null) id(report.activeTurnId());
            if (!h.targets.containsKey(report.externalSessionId())) newTargets++;
        }
        if (h.targets.size() + newTargets > MAX_TARGETS) throw error(HttpStatus.TOO_MANY_REQUESTS, "TERMINAL_TARGET_LIMIT");
        for (EventReport e : eventBatch) {
            if (e == null || e.text() == null || e.text().length() > MAX_EVENT_TEXT_UNITS || !validUnicode(e.text()) || e.sequence() < 1 || e.type() == null ||
                    !e.type().matches("[A-Za-z0-9_./-]{1,100}")) throw error(HttpStatus.BAD_REQUEST, "TERMINAL_EVENT_INVALID");
        }
        for (ReceiptReport receipt : receiptBatch) if (receipt == null || receipt.status() == null ||
                !Set.of("accepted", "rejected", "unknown").contains(receipt.status())) throw error(HttpStatus.BAD_REQUEST, "TERMINAL_RECEIPT_INVALID");
        h.seen = now();
        for (Target t : h.targets.values()) if (!reported.contains(t.external)) {
            invalidate(t, "TARGET_DISAPPEARED"); t.present = false; t.state = "unknown";
        }
        for (TargetReport report : reports) {
            Target t = h.targets.computeIfAbsent(report.externalSessionId(), key -> { Target created = new Target(); created.external = key; return created; });
            if (!Objects.equals(t.instance, report.instanceId())) {
                invalidate(t, "INSTANCE_REPLACED"); t.instance = report.instanceId(); t.generation++;
                t.events.clear(); t.cursor = t.sequence = 0;
            }
            t.kind = report.kind(); t.product = product(report.product()); t.name = report.name(); t.state = report.taskState(); t.turn = report.activeTurnId(); t.seen = now(); t.present = true;
            reportCapabilities(h, t, report);
        }
        List<EventAck> eventAcks = new ArrayList<>();
        for (EventReport e : eventBatch) if (record(h, e))
            eventAcks.add(new EventAck(e.externalSessionId(), e.instanceId(), e.targetGeneration(), e.sequence()));
        List<ReceiptAck> receiptAcks = new ArrayList<>();
        for (ReceiptReport receipt : receiptBatch) if (receipt(h, receipt))
            receiptAcks.add(new ReceiptAck(receipt.targetId(), receipt.instanceId(), receipt.targetGeneration(), receipt.requestId()));
        List<Dispatch> commands = new ArrayList<>();
        for (Target t : h.targets.values()) for (Command c : t.commands.values()) if (!c.offered && "queued".equals(c.status)) {
            try { validateCommand(h, t, c); }
            catch (ResponseStatusException refused) { c.status = "rejected"; c.code = "NOT_SENT_STALE"; c.updated = now(); continue; }
            c.offered = true; c.status = "dispatched"; c.updated = now(); commands.add(dispatch(h, t, c));
        }
        return new ExchangeResult(h.targets.values().stream().map(t -> view(h, t)).toList(), commands, eventAcks, receiptAcks);
    }
    private boolean record(Host h, EventReport e) {
        Target t = h.targets.get(e.externalSessionId());
        if (t == null || !Objects.equals(t.instance, e.instanceId()) || t.generation != e.targetGeneration() || !t.present) return false;
        if (e.sequence() <= t.sequence) return true; // idempotent ACK after a lost HTTP response
        boolean gap = e.sourceGap() || e.sequence() != t.sequence + 1;
        t.sequence = e.sequence();
        t.events.add(new Event(++t.cursor, e.sequence(), t.instance, e.type(), e.text(), e.turnId(), e.occurredAt(), gap));
        while (t.events.size() > MAX_EVENTS) t.events.removeFirst();
        // Terminal state is proved by a terminal event, never by the interrupt RPC's empty result.
        if (Objects.equals(t.turn, e.turnId()) && "turn/completed".equals(e.type()) &&
                Set.of("completed", "interrupted", "failed").contains(e.taskState() == null ? "" : e.taskState())) {
            t.state = e.taskState(); t.turn = null; t.grants.clear();
        }
        if ("codex/server-request-unsupported".equals(e.type())) {
            t.capabilities = Set.of(); t.reason = "CODEX_SERVER_REQUEST_UNSUPPORTED";
            invalidate(t, "SERVER_REQUEST_UNSUPPORTED");
        }
        if ("turn/completed".equals(e.type()) && ("completed".equals(e.taskState()) || "interrupted".equals(e.taskState()) || "failed".equals(e.taskState()))) {
            for (Command c : t.commands.values()) if (c.claimed && "stop".equals(c.request.action()) &&
                    Objects.equals(c.request.hostEpoch(), h.epoch) && c.request.targetGeneration() == t.generation &&
                    Objects.equals(c.request.instanceId(), t.instance) && Objects.equals(c.request.expectedTurnId(), e.turnId()) &&
                    Set.of("accepted", "unknown", "executing").contains(c.status)) {
                if ("interrupted".equals(e.taskState())) {
                    c.status = "interrupted"; c.code = "TURN_INTERRUPTED";
                } else {
                    c.status = "rejected"; c.code = "INTERRUPT_NOT_CONFIRMED_TURN_TERMINATED";
                }
                c.turn = e.turnId(); c.updated = now();
            }
        }
        return true;
    }
    private boolean receipt(Host h, ReceiptReport r) {
        Target t = h.targets.values().stream().filter(x -> x.id.equals(r.targetId())).findFirst().orElse(null);
        if (t == null || !Objects.equals(t.instance, r.instanceId()) || t.generation != r.targetGeneration()) return false;
        Command c = t.commands.get(r.requestId());
        if (c == null || !Objects.equals(c.request.instanceId(), r.instanceId()) || c.request.targetGeneration() != r.targetGeneration()) return false;
        if (!c.claimed) {
            if (!c.offered) return false;
            if ("unknown".equals(r.status())) {
                c.status = "unknown"; c.code = safeCode(r.code()); c.turn = null; c.updated = now(); return true;
            }
            if ("rejected".equals(r.status()) && Set.of("READ_REJECTED", "CONTROL_UNSUPPORTED_OR_STALE").contains(r.code())) {
                c.status = "rejected"; c.code = safeCode(r.code()); c.turn = null; c.updated = now(); return true;
            }
            return false;
        }
        if (!Objects.equals(c.request.hostEpoch(), h.epoch)) return false;
        if (Set.of("accepted", "rejected", "interrupted").contains(c.status)) return true;
        if (!Set.of("executing", "unknown").contains(c.status)) return false;
        if (Set.of("send", "stop").contains(c.request.action()) && "accepted".equals(r.status()) && !Objects.equals(c.request.expectedTurnId(), r.turnId())) {
            c.status = "unknown"; c.code = "RECEIPT_TURN_MISMATCH"; c.updated = now(); return true;
        }
        String acceptedCode = switch (c.request.action()) {
            case "send" -> "TURN_STEER_ACCEPTED";
            case "stop" -> "INTERRUPT_ACCEPTED_AWAIT_EVENT";
            case "reconnect" -> "THREAD_REATTACHED_OBSERVATION";
            default -> "UNSUPPORTED";
        };
        if ("accepted".equals(r.status()) && !acceptedCode.equals(r.code())) {
            c.status = "unknown"; c.code = "RECEIPT_SCHEMA_UNSUPPORTED"; c.updated = now(); return true;
        }
        // Receipt status, code, and the real upstream turn ID remain separate fields.
        c.status = r.status(); c.code = safeCode(r.code());
        c.turn = r.turnId(); c.updated = now();
        return true;
    }
    private static String safeCode(String code) { return code != null && code.matches("[A-Z0-9_]{1,100}") ? code : "NOT_REPORTED"; }
    public synchronized List<TargetView> targets(Long owner) {
        enabled(); List<TargetView> result = new ArrayList<>();
        for (Host h : hosts.values()) if (Objects.equals(owner, h.owner)) { ownerConfigured(owner, h.id); expire(h); h.targets.values().forEach(t -> result.add(view(h, t))); }
        return result;
    }
    public synchronized TargetView target(Long owner, String targetId) { Host h = hostOf(owner, targetId); return view(h, targetOf(h, targetId)); }
    public synchronized EventPage events(Long owner, String targetId, String hostEpoch, String instance, long generation, String cursorToken, int limit) {
        Host h = hostOf(owner, targetId); Target t = targetOf(h, targetId);
        if (!Objects.equals(hostEpoch, h.epoch) || !Objects.equals(instance, t.instance) || generation != t.generation)
            throw error(HttpStatus.CONFLICT, "TERMINAL_CURSOR_EXPIRED");
        long after = parseCursor(cursorToken, h, t);
        int count = Math.max(1, Math.min(limit, 100)); long first = t.events.isEmpty() ? t.cursor + 1 : t.events.getFirst().cursor();
        var rows = t.events.stream().filter(e -> e.cursor() > after).limit(count).toList();
        long cursor = rows.isEmpty() ? Math.max(after, first - 1) : rows.get(rows.size() - 1).cursor();
        return new EventPage(t.id, h.epoch, t.instance, t.generation, rows, cursor, cursorToken(h, t, cursor), first,
                after < first - 1 || rows.stream().anyMatch(Event::sourceGap), cursor < t.cursor);
    }
    private void action(Host h, Target t, String action, String turn) {
        if (!controlAllowed(h, t)) throw error(HttpStatus.CONFLICT, "TERMINAL_UNSUPPORTED");
        if (unresolved(t)) throw error(HttpStatus.CONFLICT, "TERMINAL_OUTCOME_UNKNOWN");
        if (action == null || !ACTIONS.contains(action) || !t.capabilities.contains(action) || t.reason != null) throw error(HttpStatus.CONFLICT, "TERMINAL_UNSUPPORTED");
        if (!Objects.equals(t.turn, turn)) throw error(HttpStatus.CONFLICT, "TERMINAL_TURN_CHANGED");
        if (("send".equals(action) && !("running".equals(t.state) && t.turn != null)) ||
                ("stop".equals(action) && !("running".equals(t.state) && t.turn != null)))
            throw error(HttpStatus.CONFLICT, "TERMINAL_NOT_RUNNING");
        if ("reconnect".equals(action) && !(Set.of("idle", "unknown", "completed", "interrupted", "failed").contains(t.state) && t.turn == null))
            throw error(HttpStatus.CONFLICT, "TERMINAL_REATTACH_UNAVAILABLE");
    }
    public synchronized Map<String, Object> grant(Long owner, String targetId, GrantRequest r) {
        Host h = hostOf(owner, targetId); Target t = targetOf(h, targetId);
        binding(h, t, r.hostEpoch(), r.externalSessionId(), r.instanceId(), r.targetGeneration());
        if (!r.confirmed()) throw error(HttpStatus.BAD_REQUEST, "TERMINAL_CONFIRM_REQUIRED");
        action(h, t, r.action(), r.expectedTurnId()); t.grants.clear();
        String grantId = UUID.randomUUID().toString();
        Grant g = new Grant(grantId, r.action(), h.epoch, t.instance, t.generation, t.turn, t.state, now().plusSeconds(30)); t.grants.put(grantId, g);
        return Map.of("grantId", grantId, "expiresAt", g.expires(), "action", g.action());
    }
    public synchronized void revokeGrant(Long owner, String targetId) {
        Host h = hostOf(owner, targetId); Target t = targetOf(h, targetId); t.grants.clear();
        for (Command c : t.commands.values()) {
            if ("queued".equals(c.status) && !c.offered) {
                c.status = "rejected"; c.code = "NOT_SENT_GRANT_REVOKED"; c.updated = now();
            } else if ("dispatched".equals(c.status) || "executing".equals(c.status) || awaitingInterrupt(c)) {
                c.status = "unknown"; c.code = "GRANT_REVOKED_AFTER_DISPATCH"; c.updated = now();
            }
        }
    }
    public synchronized Receipt command(Long owner, String targetId, CommandRequest r) {
        Host h = hostOf(owner, targetId); Target t = targetOf(h, targetId); id(r.requestId());
        String requestKey = owner + ":" + r.requestId();
        if (ownerRequests.containsKey(requestKey) && !targetId.equals(ownerRequests.get(requestKey))) throw error(HttpStatus.CONFLICT, "TERMINAL_IDEMPOTENCY_CONFLICT");
        Command previous = t.commands.get(r.requestId());
        if (previous != null) {
            if (!previous.request.equals(r)) throw error(HttpStatus.CONFLICT, "TERMINAL_IDEMPOTENCY_CONFLICT");
            return view(t, previous); // never redispatch, including an unknown outcome
        }
        binding(h, t, r.hostEpoch(), r.externalSessionId(), r.instanceId(), r.targetGeneration());
        if (!r.confirmed()) throw error(HttpStatus.BAD_REQUEST, "TERMINAL_CONFIRM_REQUIRED");
        action(h, t, r.action(), r.expectedTurnId());
        if ("send".equals(r.action())) label(r.input(), 8000);
        else if (r.input() != null && !r.input().isEmpty()) throw error(HttpStatus.BAD_REQUEST, "TERMINAL_INPUT_UNSUPPORTED");
        if (t.commands.size() >= MAX_COMMANDS) throw error(HttpStatus.TOO_MANY_REQUESTS, "TERMINAL_COMMAND_RETENTION_FULL");
        if (t.commands.values().stream().anyMatch(c -> Set.of("queued", "dispatched", "executing", "unknown").contains(c.status) || awaitingInterrupt(c))) throw error(HttpStatus.CONFLICT, "TERMINAL_COMMAND_IN_FLIGHT_OR_UNKNOWN");
        Grant g = t.grants.get(r.grantId());
        if (g == null || !g.action().equals(r.action()) || !Objects.equals(g.epoch(), h.epoch) || !Objects.equals(g.instance(), t.instance) ||
                g.generation() != t.generation || !Objects.equals(g.turn(), t.turn) || !Objects.equals(g.state(), t.state) || !g.expires().isAfter(now())) throw error(HttpStatus.FORBIDDEN, "TERMINAL_GRANT_REQUIRED");
        Command c = new Command(); c.request = r; c.stateAtCreation = t.state; c.created = c.updated = now(); c.expires = g.expires();
        t.commands.put(r.requestId(), c); ownerRequests.put(requestKey, targetId); return view(t, c);
    }
    private void validateCommand(Host h, Target t, Command c) {
        var r = c.request; binding(h, t, r.hostEpoch(), r.externalSessionId(), r.instanceId(), r.targetGeneration()); action(h, t, r.action(), r.expectedTurnId());
        if (!Objects.equals(c.stateAtCreation, t.state) || !c.expires.isAfter(now()) || !t.grants.containsKey(r.grantId())) throw error(HttpStatus.CONFLICT, "TERMINAL_COMMAND_EXPIRED");
    }
    public synchronized Dispatch claim(String authorization, Claim r) {
        Host h = connectorHost(r.hostId(), authorization); requireConnection(h, r.connectorInstanceId(), r.hostEpoch());
        Target t = targetOf(h, r.targetId()); Command c = t.commands.get(r.requestId());
        if (c == null || !Objects.equals(t.instance, r.instanceId()) || t.generation != r.targetGeneration() ||
                !Objects.equals(c.request.hostEpoch(), r.hostEpoch()) || c.request.targetGeneration() != r.targetGeneration() ||
                !Objects.equals(t.external, r.externalSessionId()) || !Objects.equals(c.request.grantId(), r.grantId()) ||
                !Objects.equals(c.request.expectedTurnId(), r.expectedTurnId()) ||
                c.claimed || !"dispatched".equals(c.status)) throw error(HttpStatus.CONFLICT, "TERMINAL_CLAIM_DENIED");
        validateCommand(h, t, c); t.grants.remove(c.request.grantId()); c.claimed = true;
        c.status = "executing"; c.code = "CLAIMED_OUTCOME_PENDING"; c.updated = now(); return dispatch(h, t, c);
    }
    public synchronized List<Receipt> receipts(Long owner, String targetId) {
        Host h = hostOf(owner, targetId); Target t = targetOf(h, targetId); return t.commands.values().stream().map(c -> view(t, c)).toList();
    }
    private HostView view(Host h) { return new HostView(h.id, h.name, h.location, h.revoked ? "revoked" : live(h) ? "connected" : h.seen == null ? "offline" : "stale", h.epoch, h.seen, true); }
    private TargetView view(Host h, Target t) {
        String connection = !t.present && live(h) ? "offline" : view(h).connectionState();
        List<String> caps = new ArrayList<>();
        if (live(h) && t.present && t.reason == null && controlAllowed(h, t) && !unresolved(t)) {
            if (t.capabilities.contains("reconnect")) caps.add("reconnect");
            if (t.capabilities.contains("send") && "running".equals(t.state) && t.turn != null) caps.add("send");
            if (t.capabilities.contains("stop") && "running".equals(t.state) && t.turn != null) caps.add("stop");
        }
        return new TargetView(t.id, h.id, h.name, h.location, h.epoch, t.external, t.instance, t.generation, t.kind, t.product, t.name,
                connection, live(h) && t.present ? t.state : "unknown", t.turn, caps,
                unresolved(t) ? (t.commands.values().stream().anyMatch(TerminalAgentService::awaitingInterrupt) ? "INTERRUPT_AWAITING_EVENT" : "COMMAND_OUTCOME_UNKNOWN") : t.reason, t.seen, t.cursor, t.events.isEmpty() ? t.cursor + 1 : t.events.getFirst().cursor(),
                t.protocolCommit, t.serverUserAgent, CODEX_CONTROL_SEMANTICS);
    }
    private Receipt view(Target t, Command c) { return new Receipt(c.request.requestId(), t.id, c.request.instanceId(), c.request.targetGeneration(), c.request.action(), c.status, c.code, c.turn, c.created, c.updated); }
    private Dispatch dispatch(Host h, Target t, Command c) {
        var r = c.request;
        return new Dispatch(h.id, h.connector, t.id, r.hostEpoch(), r.externalSessionId(), r.instanceId(), r.targetGeneration(),
                r.requestId(), r.grantId(), r.action(), CODEX_CONTROL_SEMANTICS.get(r.action()), t.protocolCommit, r.input(), r.expectedTurnId(), c.expires);
    }
}
