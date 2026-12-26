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
import java.security.MessageDigest;
import com.fasterxml.jackson.core.JsonParser;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;

/** Reads only the explicitly enabled Nexus Codex hook registry, never Codex config or transcript files. */
@Service
@Profile("!public & !funnel")
public class LocalCodexSessionRegistry {
    public static final int MAX_ENTRIES = 64;
    public static final int MAX_REGISTRY_BYTES = 128 * 1024;
    public static final String UNAVAILABLE_CODE = "LOCAL_CODEX_REGISTRY_UNAVAILABLE";
    private static final Set<String> GRANT_FIELDS = Set.of("version", "serverInstanceId", "secret", "apiPrefix", "owner", "device", "authorizationEpoch");
    private static final Set<String> STATE_FIELDS = Set.of("version", "enabled", "authorizationEpoch", "hookProfile", "workspaceBinding", "terminalFocus");
    private static final Set<String> REQUIRED_FIELDS = Set.of("version", "sessionId", "pid", "processStartEpochSeconds", "processStartNanos",
            "instanceId", "generation", "firstSeenAtMs", "observedAtMs", "eventStartedAtUs", "event", "source", "authorizationEpoch");
    private static final Set<String> FIELDS = Set.of("version", "sessionId", "pid", "processStartEpochSeconds", "processStartNanos",
            "instanceId", "generation", "firstSeenAtMs", "observedAtMs", "eventStartedAtUs", "event", "source", "authorizationEpoch", "cwd", "controllingTty");
    private static final String UUID = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final long MAX_TIME_MS = 8_640_000_000_000_000L;
    private static final String ACCOUNT = "[1-9][0-9]{0,18}";
    private static final Set<String> LEGACY_STATE_FIELDS = Set.of("version", "accountId", "authorizationEpoch", "records");
    private static final Set<String> LEGACY_RECORD_FIELDS = Set.of("version", "agentKind", "accountId", "authorizationEpoch",
            "sessionId", "instanceId", "generation", "event", "source", "startSource", "reason", "lifecycle",
            "processId", "taskState", "firstSeenAtMs", "observedAtMs", "observationOnly", "capabilities");
    private static final Set<String> START_SOURCES = Set.of("startup", "resume", "clear", "compact", "fork");
    private final LocalDiscoveryFiles files;
    private final ObjectMapper mapper;

    public LocalCodexSessionRegistry(LocalDiscoveryFiles files, ObjectMapper mapper) {
        this.files = files;
        this.mapper = mapper;
    }

    public Optional<ProductConsent> consentForEpoch(String epoch) throws IOException {
        if (epoch == null || !epoch.matches(UUID)) return Optional.empty();
        if (!Files.exists(files.path("codex"), LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        if (!Files.exists(files.path("codex/monitor-state.json"), LinkOption.NOFOLLOW_LINKS)) {
            return readLegacy(epoch).isEmpty() ? Optional.empty() : Optional.of(new ProductConsent(false, false));
        }
        byte[] bytes = files.read("codex/monitor-state.json", 16384);
        if (bytes == null) return Optional.empty();
        JsonNode state = mapper.readTree(bytes);
        if (!validState(state) || !state.path("enabled").booleanValue() || !epoch.equals(state.path("authorizationEpoch").asText())) return Optional.empty();
        if (authorizedGrant(epoch) == null) return Optional.empty();
        return Optional.of(new ProductConsent(state.path("workspaceBinding").asBoolean(false), state.path("terminalFocus").asBoolean(false)));
    }

    public List<Record> read(String epoch) throws IOException {
        if (!Files.exists(files.path("codex"), LinkOption.NOFOLLOW_LINKS)) return List.of();
        if (!Files.exists(files.path("codex/monitor-state.json"), LinkOption.NOFOLLOW_LINKS)) return readLegacy(epoch);
        Optional<ProductConsent> scope = consentForEpoch(epoch);
        if (scope.isEmpty()) return List.of();
        byte[] grantBytes = authorizedGrant(epoch);
        if (grantBytes == null) return List.of();
        String accountId = mapper.readTree(grantBytes).path("owner").asText();
        var sessionsDirectory = files.path("codex/sessions");
        if (!Files.isDirectory(sessionsDirectory, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Record> records = new ArrayList<>();
        int count = 0;
        try (DirectoryStream<java.nio.file.Path> entries = Files.newDirectoryStream(sessionsDirectory)) {
            for (var entry : entries) {
                if (++count > MAX_ENTRIES) throw new IOException("Codex registry limit");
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
                        node.has("cwd") ? node.path("cwd").asText() : null, node.has("controllingTty") ? node.path("controllingTty").asText() : null, accountId, epoch));
            }
        }
        if (!MessageDigest.isEqual(grantBytes, authorizedGrant(epoch))) throw new IOException(UNAVAILABLE_CODE);
        return List.copyOf(records);
    }

    private List<Record> readLegacy(String epoch) throws IOException {
        if (epoch == null || !epoch.matches(UUID)) return List.of();
        try {
            var directory = files.path("codex"); // Checks same-user private directory when present.
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return List.of();
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw unavailable();
            checkNexusDirectory(directory);
            var filename = files.path("codex/registry.json");
            if (!Files.exists(filename, LinkOption.NOFOLLOW_LINKS)) return List.of();
            BasicFileAttributes before = Files.readAttributes(filename, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            byte[] bytes = files.read("codex/registry.json", MAX_REGISTRY_BYTES);
            if (bytes == null) throw unavailable();
            byte[] grantBytes = files.read("server.json", 16384);
            JsonNode grant = json(grantBytes);
            if (!fieldNames(grant).equals(GRANT_FIELDS) || !version(grant) ||
                    !text(grant, "serverInstanceId").matches(UUID) || !text(grant, "secret").matches("[a-f0-9]{64}") ||
                    !text(grant, "apiPrefix").matches("(/[A-Za-z0-9_-]{1,64})*/api/local-agent-discovery")) throw unavailable();
            if (grant.path("owner").isNull() && grant.path("device").isNull() && grant.path("authorizationEpoch").isNull()) {
                return List.of(); // Revoked grant never exposes old registry records.
            }
            String account = text(grant, "owner");
            if (!account.matches(ACCOUNT) || !text(grant, "device").matches(UUID) ||
                    !text(grant, "authorizationEpoch").matches(UUID)) throw unavailable();
            if (!epoch.equals(text(grant, "authorizationEpoch"))) return List.of();

            JsonNode state = json(bytes);
            if (!fieldNames(state).equals(LEGACY_STATE_FIELDS) || !version(state) ||
                    !text(state, "accountId").matches(ACCOUNT) || !text(state, "authorizationEpoch").matches(UUID) ||
                    !state.path("records").isArray() || state.path("records").size() > MAX_ENTRIES) throw unavailable();
            if (!account.equals(text(state, "accountId")) || !epoch.equals(text(state, "authorizationEpoch"))) return List.of();
            List<Record> records = new ArrayList<>();
            Set<String> sessions = new HashSet<>();
            for (JsonNode row : state.path("records")) {
                if (!validLegacyRecord(row) || !account.equals(text(row, "accountId")) ||
                        !epoch.equals(text(row, "authorizationEpoch")) || !sessions.add(text(row, "sessionId"))) throw unavailable();
                // Namespaced safe observation identity only. The HMAC session digest is NOT an attach/session target.
                String id = LocalDiscoveryAccessService.sha256("codex\n" + account + "\n" +
                        text(row, "sessionId") + "\n" + text(row, "instanceId") + "\n" + row.path("generation").longValue());
                records.add(new Record(id, null, 0, 0, -1, text(row, "instanceId"), row.path("generation").longValue(),
                        row.path("firstSeenAtMs").longValue(), row.path("observedAtMs").longValue(), text(row, "event"),
                        row.path("startSource").isNull() ? "end" : text(row, "startSource"), null, null, account, epoch));
            }
            files.path("codex");
            checkNexusDirectory(directory);
            BasicFileAttributes after = Files.readAttributes(filename, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!Objects.equals(before.fileKey(), after.fileKey()) || before.size() != after.size() ||
                    !before.lastModifiedTime().equals(after.lastModifiedTime()) ||
                    !MessageDigest.isEqual(grantBytes, files.read("server.json", 16384))) throw unavailable();
            return List.copyOf(records);
        } catch (IOException | RuntimeException failure) {
            // Fixed code only, without a cause containing paths, contents, raw ids or server secrets.
            throw unavailable();
        }
    }

    private static void checkNexusDirectory(java.nio.file.Path codexDirectory) throws IOException {
        // LocalDiscoveryFiles checks the root and Codex directory. Also retain the app-owned
        // .nexus parent's same-user/private permissions; never expand into another metadata root.
        var root = codexDirectory.getParent();
        var nexus = root.getParent();
        BasicFileAttributes attributes = Files.readAttributes(nexus, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink() ||
                !Files.getOwner(nexus, LinkOption.NOFOLLOW_LINKS).equals(Files.getOwner(root, LinkOption.NOFOLLOW_LINKS)) ||
                Files.getPosixFilePermissions(nexus, LinkOption.NOFOLLOW_LINKS).stream()
                        .anyMatch(permission -> permission.name().startsWith("GROUP_") || permission.name().startsWith("OTHERS_"))) {
            throw unavailable();
        }
    }

    private static boolean validLegacyRecord(JsonNode row) {
        if (!fieldNames(row).equals(LEGACY_RECORD_FIELDS) || !version(row) || !"codex".equals(text(row, "agentKind")) ||
                !text(row, "accountId").matches(ACCOUNT) || !text(row, "authorizationEpoch").matches(UUID) ||
                !text(row, "sessionId").matches("[a-f0-9]{64}") || !text(row, "instanceId").matches(UUID) ||
                !positiveSafe(row, "generation") || !positiveSafe(row, "firstSeenAtMs") ||
                !positiveSafe(row, "observedAtMs") || row.path("observedAtMs").longValue() > MAX_TIME_MS ||
                row.path("observedAtMs").longValue() < row.path("firstSeenAtMs").longValue() ||
                !"codex-hook".equals(text(row, "source")) || !"unmatched".equals(text(row, "lifecycle")) ||
                !"unknown".equals(text(row, "taskState")) || !row.path("processId").isNull() ||
                !row.path("observationOnly").isBoolean() || !row.path("observationOnly").booleanValue() ||
                !row.path("capabilities").isArray() || !row.path("capabilities").isEmpty()) return false;
        return "SessionStart".equals(text(row, "event"))
                ? START_SOURCES.contains(text(row, "startSource")) && row.path("reason").isNull()
                : "SessionEnd".equals(text(row, "event")) && row.path("startSource").isNull() && "other".equals(text(row, "reason"));
    }

    private JsonNode json(byte[] bytes) throws IOException {
        if (bytes == null) throw unavailable();
        try (JsonParser parser = mapper.getFactory().createParser(bytes)) {
            parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            JsonNode value = mapper.readTree(parser);
            if (value == null || !value.isObject() || parser.nextToken() != null) throw unavailable();
            return value;
        }
    }

    private static boolean version(JsonNode node) {
        return node.path("version").isIntegralNumber() && node.path("version").canConvertToLong() &&
                node.path("version").longValue() == 1;
    }

    private static boolean positiveSafe(JsonNode node, String name) {
        return node.path(name).isIntegralNumber() && node.path(name).canConvertToLong() &&
                node.path(name).longValue() > 0 && node.path(name).longValue() <= MAX_SAFE_INTEGER;
    }

    private static IOException unavailable() { return new IOException(UNAVAILABLE_CODE); }

    private byte[] authorizedGrant(String epoch) throws IOException {
        byte[] bytes = files.read("server.json", 16384);
        if (bytes == null) return null;
        JsonNode grant = mapper.readTree(bytes);
        if (!grant.isObject() || !fieldNames(grant).equals(GRANT_FIELDS) || !grant.path("version").isIntegralNumber() ||
                grant.path("version").intValue() != 1 || !text(grant, "serverInstanceId").matches(UUID) ||
                !text(grant, "secret").matches("[a-f0-9]{64}") ||
                !text(grant, "apiPrefix").matches("(/[A-Za-z0-9_-]{1,64})*/api/local-agent-discovery")) throw new IOException(UNAVAILABLE_CODE);
        if (grant.path("owner").isNull() && grant.path("device").isNull() && grant.path("authorizationEpoch").isNull()) return null;
        if (!text(grant, "owner").matches("[1-9][0-9]{0,18}") || !text(grant, "device").matches(UUID) ||
                !text(grant, "authorizationEpoch").matches(UUID)) throw new IOException(UNAVAILABLE_CODE);
        return epoch.equals(text(grant, "authorizationEpoch")) ? bytes : null;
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
                         long generation, long firstSeenAtMs, long observedAtMs, String event, String source, String cwd, String controllingTty, String accountId, String authorizationEpoch) {
        public String startSource() { return pid == 0 && source.equals("end") ? null : source; }
    }
}
