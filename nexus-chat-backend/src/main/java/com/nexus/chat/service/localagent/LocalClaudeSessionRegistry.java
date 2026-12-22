package com.nexus.chat.service.localagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
    private static final Set<String> STATE_FIELDS = Set.of("version", "enabled", "authorizationEpoch");
    private static final String UUID = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private static final Set<String> FIELDS = Set.of("version", "sessionId", "pid", "processStartEpochSeconds",
            "instanceId", "generation", "firstSeenAtMs", "observedAtMs", "event", "source", "authorizationEpoch");
    private final LocalDiscoveryFiles files;
    private final ObjectMapper mapper;
    public LocalClaudeSessionRegistry(LocalDiscoveryFiles files, ObjectMapper mapper) { this.files = files; this.mapper = mapper; }

    public boolean isAuthorizedForEpoch(String epoch) throws IOException {
        if (epoch == null || !epoch.matches(UUID)) return false;
        byte[] stateBytes = files.read("claude/hook-state.json", 16384);
        if (stateBytes == null) return false;
        JsonNode state = mapper.readTree(stateBytes);
        if (!state.isObject() || !fieldNames(state).equals(STATE_FIELDS) ||
                !state.path("version").isIntegralNumber() || state.path("version").intValue() != 1 ||
                !state.path("enabled").isBoolean() || !state.path("authorizationEpoch").isTextual() ||
                !state.path("authorizationEpoch").asText().matches(UUID)) return false;
        return state.path("enabled").booleanValue() && epoch.equals(state.path("authorizationEpoch").asText());
    }

    public List<Record> read(String epoch) throws IOException {
        if (!isAuthorizedForEpoch(epoch)) throw new SetupRequired();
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
                if (node.size() != FIELDS.size() || node.path("version").asInt() != 1 ||
                        !id(node, "sessionId") || !id(node, "instanceId") || !id(node, "authorizationEpoch") ||
                        !positive(node, "pid") || !positive(node, "processStartEpochSeconds") ||
                        !positive(node, "generation") || !positive(node, "firstSeenAtMs") || !positive(node, "observedAtMs") ||
                        node.path("observedAtMs").longValue() < node.path("firstSeenAtMs").longValue() ||
                        !Set.of("SessionStart", "SessionEnd").contains(node.path("event").asText()) ||
                        !Set.of("startup", "resume", "clear", "compact", "fork", "end").contains(node.path("source").asText())) throw new IOException("Invalid hook metadata");
                if (!epoch.equals(node.path("authorizationEpoch").asText())) continue;
                String expected = LocalDiscoveryAccessService.sha256(node.path("sessionId").asText() + "\n"
                        + node.path("pid").longValue() + "\n" + node.path("processStartEpochSeconds").longValue());
                if (!name.equals(expected + ".json")) throw new IOException("Invalid hook identity");
                records.add(new Record(expected, node.path("sessionId").asText(), node.path("pid").longValue(),
                        node.path("processStartEpochSeconds").longValue(), node.path("instanceId").asText(),
                        node.path("generation").longValue(), node.path("firstSeenAtMs").longValue(),
                        node.path("observedAtMs").longValue(), node.path("event").asText(), node.path("source").asText()));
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

    private static boolean id(JsonNode node, String field) {
        return node.path(field).isTextual() && node.path(field).asText().matches("[A-Za-z0-9_.:-]{1,160}");
    }
    private static boolean positive(JsonNode node, String field) { return node.path(field).isIntegralNumber() && node.path(field).canConvertToLong() && node.path(field).longValue() > 0; }
    public record Record(String id, String sessionId, long pid, long processStartEpochSeconds, String instanceId,
                         long generation, long firstSeenAtMs, long observedAtMs, String event, String source) {}
    public static final class SetupRequired extends IOException {}
}
