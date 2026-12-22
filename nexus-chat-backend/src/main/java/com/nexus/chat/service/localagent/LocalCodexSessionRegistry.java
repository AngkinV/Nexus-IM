package com.nexus.chat.service.localagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.ProductConsent;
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
import java.util.Optional;
import java.util.Set;

/** Reads only the explicitly enabled Nexus Codex hook registry, never Codex config or transcript files. */
@Service
@Profile("!public & !funnel")
public class LocalCodexSessionRegistry {
    private static final Set<String> STATE_FIELDS = Set.of("version", "enabled", "authorizationEpoch", "hookProfile", "workspaceBinding", "terminalFocus");
    private static final Set<String> REQUIRED_FIELDS = Set.of("version", "sessionId", "pid", "processStartEpochSeconds", "processStartNanos",
            "instanceId", "generation", "firstSeenAtMs", "observedAtMs", "eventStartedAtUs", "event", "source", "authorizationEpoch");
    private static final Set<String> FIELDS = Set.of("version", "sessionId", "pid", "processStartEpochSeconds", "processStartNanos",
            "instanceId", "generation", "firstSeenAtMs", "observedAtMs", "eventStartedAtUs", "event", "source", "authorizationEpoch", "cwd", "controllingTty");
    private static final String UUID = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private final LocalDiscoveryFiles files;
    private final ObjectMapper mapper;

    public LocalCodexSessionRegistry(LocalDiscoveryFiles files, ObjectMapper mapper) {
        this.files = files;
        this.mapper = mapper;
    }

    public Optional<ProductConsent> consentForEpoch(String epoch) throws IOException {
        if (epoch == null || !epoch.matches(UUID)) return Optional.empty();
        if (!Files.exists(files.path("codex"), LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        byte[] bytes = files.read("codex/monitor-state.json", 16384);
        if (bytes == null) return Optional.empty();
        JsonNode state = mapper.readTree(bytes);
        if (!validState(state) || !state.path("enabled").booleanValue() || !epoch.equals(state.path("authorizationEpoch").asText())) return Optional.empty();
        return Optional.of(new ProductConsent(state.path("workspaceBinding").asBoolean(false), state.path("terminalFocus").asBoolean(false)));
    }

    public List<Record> read(String epoch) throws IOException {
        Optional<ProductConsent> scope = consentForEpoch(epoch);
        if (scope.isEmpty()) return List.of();
        var sessionsDirectory = files.path("codex/sessions");
        if (!Files.isDirectory(sessionsDirectory, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Record> records = new ArrayList<>();
        int count = 0;
        try (DirectoryStream<java.nio.file.Path> entries = Files.newDirectoryStream(sessionsDirectory)) {
            for (var entry : entries) {
                if (++count > 64) throw new IOException("Codex registry limit");
                String name = entry.getFileName().toString();
                if (!name.matches("[a-f0-9]{64}\\.json")) throw new IOException("Unsafe Codex registry entry");
                byte[] bytes = files.read("codex/sessions/" + name, 16384);
                if (bytes == null) continue;
                JsonNode node = mapper.readTree(bytes);
                if (!validRecord(node) || (node.has("cwd") && !scope.get().workspaceBinding()) ||
                        (node.has("controllingTty") && !scope.get().terminalFocus())) throw new IOException("Invalid Codex hook metadata");
                String expected = LocalDiscoveryAccessService.sha256(node.path("sessionId").asText() + "\n" +
                        node.path("pid").longValue() + "\n" + node.path("processStartEpochSeconds").longValue() + "." + node.path("processStartNanos").longValue());
                if (!name.equals(expected + ".json")) throw new IOException("Invalid Codex session identity");
                if (!epoch.equals(node.path("authorizationEpoch").asText())) continue;
                records.add(new Record(expected, node.path("sessionId").asText(), node.path("pid").longValue(),
                        node.path("processStartEpochSeconds").longValue(), node.path("processStartNanos").longValue(), node.path("instanceId").asText(),
                        node.path("generation").longValue(), node.path("firstSeenAtMs").longValue(),
                        node.path("observedAtMs").longValue(), node.path("event").asText(), node.path("source").asText(),
                        node.has("cwd") ? node.path("cwd").asText() : null, node.has("controllingTty") ? node.path("controllingTty").asText() : null));
            }
        }
        return List.copyOf(records);
    }

    private static boolean validState(JsonNode state) {
        if (state == null || !state.isObject()) return false;
        Set<String> fields = fieldNames(state);
        return fields.containsAll(Set.of("version", "enabled", "authorizationEpoch", "hookProfile")) && STATE_FIELDS.containsAll(fields) &&
                fields.size() == 4 + (fields.contains("workspaceBinding") ? 1 : 0) + (fields.contains("terminalFocus") ? 1 : 0) &&
                (!fields.contains("workspaceBinding") || state.path("workspaceBinding").isBoolean() && state.path("workspaceBinding").booleanValue()) &&
                (!fields.contains("terminalFocus") || state.path("terminalFocus").isBoolean() && state.path("terminalFocus").booleanValue()) &&
                state.path("version").isIntegralNumber() && state.path("version").intValue() == 1 &&
                state.path("enabled").isBoolean() && "codex-hooks-json-0.173.0".equals(state.path("hookProfile").asText()) &&
                state.path("authorizationEpoch").isTextual() && state.path("authorizationEpoch").asText().matches(UUID);
    }

    private static boolean validRecord(JsonNode node) {
        Set<String> fields = node.isObject() ? fieldNames(node) : Set.of();
        return node.isObject() && fields.containsAll(REQUIRED_FIELDS) && FIELDS.containsAll(fields) &&
                fields.size() == REQUIRED_FIELDS.size() + (fields.contains("cwd") ? 1 : 0) + (fields.contains("controllingTty") ? 1 : 0) &&
                (!node.has("cwd") || metadataPath(node.path("cwd"))) && positive(node, "version") && node.path("version").intValue() == 1 &&
                (!node.has("controllingTty") || text(node, "controllingTty").matches("/dev/ttys[0-9]+")) &&
                text(node, "sessionId").matches("[A-Za-z0-9](?:[A-Za-z0-9_.:-]{0,158}[A-Za-z0-9])?") &&
                positive(node, "pid") && node.path("pid").longValue() > 1 && positive(node, "processStartEpochSeconds") &&
                node.path("processStartNanos").isIntegralNumber() && node.path("processStartNanos").canConvertToLong() &&
                node.path("processStartNanos").longValue() >= 0 && node.path("processStartNanos").longValue() < 1_000_000_000L &&
                node.path("processStartNanos").longValue() % 1000 == 0 &&
                text(node, "instanceId").matches(UUID) && positive(node, "generation") && positive(node, "firstSeenAtMs") && positive(node, "eventStartedAtUs") &&
                positive(node, "observedAtMs") && node.path("observedAtMs").longValue() >= node.path("firstSeenAtMs").longValue() &&
                node.path("firstSeenAtMs").longValue() > node.path("processStartEpochSeconds").longValue() * 1000L &&
                Set.of("SessionStart", "SessionEnd").contains(text(node, "event")) &&
                ("SessionStart".equals(text(node, "event")) && Set.of("startup", "resume", "clear", "compact", "fork").contains(text(node, "source")) ||
                        "SessionEnd".equals(text(node, "event")) && "end".equals(text(node, "source"))) && text(node, "authorizationEpoch").matches(UUID);
    }

    private static boolean metadataPath(JsonNode value) {
        return value.isTextual() && value.asText().length() <= 4096 && value.asText().startsWith("/") &&
                value.asText().chars().noneMatch(ch -> ch < 0x20 || ch == 0x7f);
    }
    private static Set<String> fieldNames(JsonNode node) {
        Set<String> fields = new HashSet<>();
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) fields.add(names.next());
        return fields;
    }
    private static String text(JsonNode node, String name) { return node.path(name).isTextual() ? node.path(name).asText() : ""; }
    private static boolean positive(JsonNode node, String name) { return node.path(name).isIntegralNumber() && node.path(name).canConvertToLong() && node.path(name).longValue() > 0; }

    public record Record(String id, String sessionId, long pid, long processStartEpochSeconds, long processStartNanos, String instanceId,
                         long generation, long firstSeenAtMs, long observedAtMs, String event, String source, String cwd, String controllingTty) {}
}
