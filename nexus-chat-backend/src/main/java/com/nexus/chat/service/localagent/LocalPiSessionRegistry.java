package com.nexus.chat.service.localagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/** Reads only the consented, bounded Pi monitor registry; it never opens Pi history or process arguments. */
@Service
@Profile("!public & !funnel")
public class LocalPiSessionRegistry {
    private static final Set<String> STATE_FIELDS = Set.of("version", "enabled", "authorizationEpoch");
    private static final Set<String> FIELDS = Set.of("version", "agentKind", "sessionId", "pid",
            "processStartEpochSeconds", "instanceId", "generation", "firstSeenAtMs", "observedAtMs",
            "event", "startReason", "reason", "taskState", "sequence", "authorizationEpoch");
    private static final Set<String> EVENTS = Set.of("session_start", "session_shutdown", "agent_start", "agent_settled",
            "turn_start", "turn_end", "tool_execution_start", "tool_execution_update", "tool_execution_end");
    private static final Set<String> START_REASONS = Set.of("startup", "reload", "new", "resume", "fork");
    private static final Set<String> SHUTDOWN_REASONS = Set.of("quit", "reload", "new", "resume", "fork");
    private static final Set<String> OUTCOMES = Set.of("completed", "aborted", "error");
    private static final String UUID = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private static final int MAX_ENTRIES = 64;

    private final LocalDiscoveryFiles files;
    private final ObjectMapper mapper;

    public LocalPiSessionRegistry(LocalDiscoveryFiles files, ObjectMapper mapper) {
        this.files = files;
        this.mapper = mapper;
    }

    public boolean isAuthorizedForEpoch(String epoch) throws IOException {
        if (epoch == null || !epoch.matches(UUID)) return false;
        var piDirectory = files.path("pi");
        if (!Files.exists(piDirectory, LinkOption.NOFOLLOW_LINKS)) return false;
        byte[] stateBytes = files.read("pi/monitor-state.json", 16384);
        if (stateBytes == null) return false;
        JsonNode state = mapper.readTree(stateBytes);
        if (!state.isObject() || !fieldNames(state).equals(STATE_FIELDS) || !positiveInt(state, "version") ||
                state.path("version").intValue() != 1 || !state.path("enabled").isBoolean() ||
                !state.path("authorizationEpoch").isTextual() || !state.path("authorizationEpoch").asText().matches(UUID)) {
            return false;
        }
        return state.path("enabled").booleanValue() && epoch.equals(state.path("authorizationEpoch").asText());
    }

    /** Missing/disabled Pi metadata is an optional product with no observed sessions. */
    public List<Record> read(String epoch) throws IOException {
        if (epoch == null || !epoch.matches(UUID)) return List.of();
        var piDirectory = files.path("pi");
        if (!Files.exists(piDirectory, LinkOption.NOFOLLOW_LINKS)) return List.of();

        byte[] stateBytes = files.read("pi/monitor-state.json", 16384);
        if (stateBytes == null) return List.of();
        JsonNode state = mapper.readTree(stateBytes);
        if (!state.isObject() || !fieldNames(state).equals(STATE_FIELDS) || !positiveInt(state, "version") ||
                state.path("version").intValue() != 1 || !state.path("enabled").isBoolean() ||
                !state.path("authorizationEpoch").isTextual() || !state.path("authorizationEpoch").asText().matches(UUID)) {
            throw new IOException("Invalid Pi monitor state");
        }
        if (!state.path("enabled").booleanValue() || !epoch.equals(state.path("authorizationEpoch").asText())) return List.of();

        var sessionsDirectory = files.path("pi/sessions");
        if (!Files.isDirectory(sessionsDirectory, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Record> records = new ArrayList<>();
        int count = 0;
        try (DirectoryStream<java.nio.file.Path> entries = Files.newDirectoryStream(sessionsDirectory)) {
            for (var entry : entries) {
                if (++count > MAX_ENTRIES) throw new IOException("Pi registry limit");
                String name = entry.getFileName().toString();
                if (!name.matches("[a-f0-9]{64}\\.json")) throw new IOException("Unsafe Pi registry entry");
                byte[] bytes = files.read("pi/sessions/" + name, 16384);
                if (bytes == null) continue;
                JsonNode node = mapper.readTree(bytes);
                if (!validRecord(node)) throw new IOException("Invalid Pi monitor metadata");
                String expected = LocalDiscoveryAccessService.sha256(node.path("sessionId").asText() + "\n" +
                        node.path("pid").longValue() + "\n" + node.path("processStartEpochSeconds").longValue());
                if (!name.equals(expected + ".json")) throw new IOException("Invalid Pi session identity");
                if (!epoch.equals(node.path("authorizationEpoch").asText())) continue;
                records.add(new Record(expected, node.path("sessionId").asText(), node.path("pid").longValue(),
                        node.path("processStartEpochSeconds").longValue(), node.path("instanceId").asText(),
                        node.path("generation").longValue(), node.path("firstSeenAtMs").longValue(),
                        node.path("observedAtMs").longValue(), node.path("event").asText(),
                        node.path("startReason").asText(), nullableText(node.path("reason")),
                        node.path("taskState").asText(), node.path("sequence").longValue()));
            }
        }
        return List.copyOf(records);
    }

    private static boolean validRecord(JsonNode node) {
        if (!node.isObject() || !fieldNames(node).equals(FIELDS) || !positiveInt(node, "version") ||
                node.path("version").intValue() != 1 || !"pi-cli".equals(text(node, "agentKind")) ||
                !text(node, "sessionId").matches("[A-Za-z0-9](?:[A-Za-z0-9_.:-]{0,158}[A-Za-z0-9])?") ||
                !positiveInt(node, "pid") || node.path("pid").longValue() <= 1 ||
                !positiveInt(node, "processStartEpochSeconds") || !text(node, "instanceId").matches(UUID) ||
                !positiveInt(node, "generation") || !positiveInt(node, "firstSeenAtMs") ||
                !positiveInt(node, "observedAtMs") || node.path("observedAtMs").longValue() < node.path("firstSeenAtMs").longValue() ||
                !positiveInt(node, "sequence") || !text(node, "authorizationEpoch").matches(UUID) ||
                !EVENTS.contains(text(node, "event")) || !START_REASONS.contains(text(node, "startReason"))) return false;
        long processStartMs;
        try { processStartMs = Math.multiplyExact(node.path("processStartEpochSeconds").longValue(), 1000L); }
        catch (ArithmeticException e) { return false; }
        if (node.path("firstSeenAtMs").longValue() <= processStartMs) return false;

        String event = text(node, "event");
        String reason = nullableText(node.path("reason"));
        if (node.path("reason").isNull() && !node.has("reason")) return false;
        if (event.equals("session_start")) {
            if (!START_REASONS.contains(reason) || !reason.equals(text(node, "startReason"))) return false;
        } else if (event.equals("session_shutdown")) {
            if (!SHUTDOWN_REASONS.contains(reason)) return false;
        } else if (event.equals("agent_settled")) {
            if (!Set.of("aborted", "settled").contains(reason)) return false;
        } else if (event.equals("turn_end")) {
            if (reason != null && !OUTCOMES.contains(reason)) return false;
        } else if (reason != null) return false;

        String expectedTaskState = switch (event) {
            case "session_start" -> "idle";
            case "session_shutdown" -> "ended";
            case "agent_settled" -> "aborted".equals(reason) ? "aborted" : "idle";
            default -> "running";
        };
        return expectedTaskState.equals(text(node, "taskState"));
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> fields = new HashSet<>();
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) fields.add(names.next());
        return fields;
    }

    private static String text(JsonNode node, String name) {
        return node.path(name).isTextual() ? node.path(name).asText() : "";
    }

    private static String nullableText(JsonNode node) {
        return node.isNull() ? null : node.isTextual() ? node.asText() : "invalid";
    }

    private static boolean positiveInt(JsonNode node, String name) {
        return node.path(name).isIntegralNumber() && node.path(name).canConvertToLong() && node.path(name).longValue() > 0;
    }

    public record Record(String id, String sessionId, long pid, long processStartEpochSeconds, String instanceId,
                         long generation, long firstSeenAtMs, long observedAtMs, String event, String startReason,
                         String reason, String taskState, long sequence) {}
}
