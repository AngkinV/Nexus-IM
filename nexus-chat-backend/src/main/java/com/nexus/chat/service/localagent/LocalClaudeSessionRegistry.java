package com.nexus.chat.service.localagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.ProductConsent;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.util.*;

/** Reads only our bounded hook registry. ~/.claude is never searched by Java. */
@Service
@Profile("!public & !funnel")
public class LocalClaudeSessionRegistry {
    private static final Set<String> STATE_FIELDS = Set.of("version", "enabled", "authorizationEpoch", "workspaceBinding", "terminalFocus");
    private static final Set<String> REQUIRED_FIELDS = Set.of("version", "sessionId", "pid", "processStartEpochSeconds",
            "instanceId", "generation", "firstSeenAtMs", "observedAtMs", "event", "source", "authorizationEpoch");
    private static final String UUID = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private static final Set<String> FIELDS = Set.of("version", "sessionId", "pid", "processStartEpochSeconds", "processStartNanos",
            "instanceId", "generation", "firstSeenAtMs", "observedAtMs", "eventStartedAtUs", "event", "source", "authorizationEpoch", "cwd", "controllingTty");
    private final LocalDiscoveryFiles files;
    private final ObjectMapper mapper;
    public LocalClaudeSessionRegistry(LocalDiscoveryFiles files, ObjectMapper mapper) { this.files = files; this.mapper = mapper; }

    public boolean isAuthorizedForEpoch(String epoch) throws IOException {
        return consentForEpoch(epoch).isPresent();
    }

    /** Empty means no current grant; otherwise one atomic state read supplies the workspace scope. */
    public Optional<ProductConsent> consentForEpoch(String epoch) throws IOException {
        if (epoch == null || !epoch.matches(UUID)) return Optional.empty();
        byte[] stateBytes = files.read("claude/hook-state.json", 16384);
        if (stateBytes == null) return Optional.empty();
        JsonNode state = mapper.readTree(stateBytes);
        if (!validState(state) || !state.path("enabled").booleanValue() ||
                !epoch.equals(state.path("authorizationEpoch").asText())) return Optional.empty();
        return Optional.of(new ProductConsent(state.path("workspaceBinding").asBoolean(false), state.path("terminalFocus").asBoolean(false)));
    }

    public List<Record> read(String epoch) throws IOException {
        Optional<ProductConsent> scope = consentForEpoch(epoch);
        if (scope.isEmpty()) throw new SetupRequired();
        List<Record> records = new ArrayList<>();
        int count = 0;
        try (DirectoryStream<java.nio.file.Path> entries = Files.newDirectoryStream(files.path("claude/sessions"))) {
            for (var entry : entries) {
                if (++count > 64) throw new IOException("Registry limit");
                String name = entry.getFileName().toString();
                if (!name.matches("[a-f0-9]{64}\\.json")) throw new IOException("Unsafe registry entry");
                byte[] bytes = files.read("claude/sessions/" + name, 16384);
                if (bytes == null) continue;
                JsonNode node = mapper.readTree(bytes);
                if (!node.isObject()) throw new IOException("Invalid hook metadata");
                Iterator<String> keys = node.fieldNames();
                while (keys.hasNext()) if (!FIELDS.contains(keys.next())) throw new IOException("Unexpected hook field");
                Set<String> names = fieldNames(node);
                if (!names.containsAll(REQUIRED_FIELDS) || node.size() != REQUIRED_FIELDS.size() +
                        (node.has("processStartNanos") ? 1 : 0) + (node.has("eventStartedAtUs") ? 1 : 0) + (node.has("cwd") ? 1 : 0) + (node.has("controllingTty") ? 1 : 0) ||
                        (node.has("eventStartedAtUs") && !positive(node, "eventStartedAtUs")) ||
                        (node.has("cwd") && (!scope.get().workspaceBinding() || !metadataPath(node.path("cwd")))) ||
                        (node.has("controllingTty") && (!scope.get().terminalFocus() || !node.path("controllingTty").isTextual() ||
                                !node.path("controllingTty").asText().matches("/dev/ttys[0-9]+"))) ||
                        (node.has("processStartNanos") && (!node.path("processStartNanos").isIntegralNumber() ||
                                !node.path("processStartNanos").canConvertToLong() || node.path("processStartNanos").longValue() < 0 ||
                                node.path("processStartNanos").longValue() >= 1_000_000_000L || node.path("processStartNanos").longValue() % 1000 != 0)) ||
                        !node.path("version").isIntegralNumber() || node.path("version").asInt() != 1 ||
                        !id(node, "sessionId") || !node.path("instanceId").asText().matches(UUID) || !node.path("authorizationEpoch").asText().matches(UUID) ||
                        !positive(node, "pid") || !positive(node, "processStartEpochSeconds") ||
                        !positive(node, "generation") || !positive(node, "firstSeenAtMs") || !positive(node, "observedAtMs") ||
                        node.path("observedAtMs").longValue() < node.path("firstSeenAtMs").longValue() ||
                        !("SessionStart".equals(node.path("event").asText()) && Set.of("startup", "resume", "clear", "compact", "fork").contains(node.path("source").asText()) ||
                                "SessionEnd".equals(node.path("event").asText()) && "end".equals(node.path("source").asText()))) throw new IOException("Invalid hook metadata");
                if (!epoch.equals(node.path("authorizationEpoch").asText())) continue;
                String expected = LocalDiscoveryAccessService.sha256(node.path("sessionId").asText() + "\n"
                        + node.path("pid").longValue() + "\n" + node.path("processStartEpochSeconds").longValue() +
                        (node.has("processStartNanos") ? "." + node.path("processStartNanos").longValue() : ""));
                if (!name.equals(expected + ".json")) throw new IOException("Invalid hook identity");
                records.add(new Record(expected, node.path("sessionId").asText(), node.path("pid").longValue(),
                        node.path("processStartEpochSeconds").longValue(), node.has("processStartNanos") ? node.path("processStartNanos").longValue() : -1,
                        node.path("instanceId").asText(),
                        node.path("generation").longValue(), node.path("firstSeenAtMs").longValue(),
                        node.path("observedAtMs").longValue(), node.path("event").asText(), node.path("source").asText(),
                        node.has("cwd") ? node.path("cwd").asText() : null,
                        node.has("controllingTty") ? node.path("controllingTty").asText() : null));
            }
        }
        return List.copyOf(records);
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> fields = new HashSet<>();
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) fields.add(names.next());
        return fields;
    }

    private static boolean validState(JsonNode state) {
        if (state == null || !state.isObject()) return false;
        Set<String> fields = fieldNames(state);
        return fields.containsAll(Set.of("version", "enabled", "authorizationEpoch")) && STATE_FIELDS.containsAll(fields) &&
                fields.size() == 3 + (fields.contains("workspaceBinding") ? 1 : 0) + (fields.contains("terminalFocus") ? 1 : 0) &&
                (!fields.contains("workspaceBinding") || state.path("workspaceBinding").isBoolean() && state.path("workspaceBinding").booleanValue()) &&
                (!fields.contains("terminalFocus") || state.path("terminalFocus").isBoolean() && state.path("terminalFocus").booleanValue()) &&
                state.path("version").isIntegralNumber() && state.path("version").intValue() == 1 &&
                state.path("enabled").isBoolean() && state.path("authorizationEpoch").isTextual() &&
                state.path("authorizationEpoch").asText().matches(UUID);
    }

    private static boolean metadataPath(JsonNode value) {
        return value.isTextual() && value.asText().length() <= 4096 && value.asText().startsWith("/") &&
                value.asText().chars().noneMatch(ch -> ch < 0x20 || ch == 0x7f);
    }
    private static boolean id(JsonNode node, String field) {
        return node.path(field).isTextual() && node.path(field).asText().matches("[A-Za-z0-9](?:[A-Za-z0-9_.:-]{0,158}[A-Za-z0-9])?");
    }
    private static boolean positive(JsonNode node, String field) { return node.path(field).isIntegralNumber() && node.path(field).canConvertToLong() && node.path(field).longValue() > 0; }
    public record Record(String id, String sessionId, long pid, long processStartEpochSeconds, long processStartNanos, String instanceId,
                         long generation, long firstSeenAtMs, long observedAtMs, String event, String source,
                         String cwd, String controllingTty) {
        public Record(String id, String sessionId, long pid, long processStartEpochSeconds, String instanceId,
                      long generation, long firstSeenAtMs, long observedAtMs, String event, String source) {
            this(id, sessionId, pid, processStartEpochSeconds, -1, instanceId, generation, firstSeenAtMs, observedAtMs,
                    event, source, null, null);
        }
    }
    public static final class SetupRequired extends IOException {}
}
