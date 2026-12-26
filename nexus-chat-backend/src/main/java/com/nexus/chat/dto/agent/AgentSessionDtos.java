package com.nexus.chat.dto.agent;

import jakarta.validation.constraints.Size;
import lombok.Data;

public final class AgentSessionDtos {

    private AgentSessionDtos() {}

    @Data
    public static class CreateSessionRequest {
        @Size(max = 100)
        private String title;
    }

    @Data
    public static class RenameRequest {
        @Size(max = 100)
        private String title;
    }

    @Data
    public static class SessionView {
        private com.nexus.chat.service.agent.scope.ScopeDtos.Binding scope;
        /** Scope reads can be denied after a committed deletion tombstone; never return old grants. */
        private boolean scopeUnavailable;
        /** True only while this owned session's tombstone is awaiting cleanup retry. */
        private boolean deletePending;
        private Long boundChatId;
        /** Server-only projection of the persisted lifecycle fact, never a client flag or grant. */
        @com.fasterxml.jackson.annotation.JsonIgnore
        private Integer scopeContractVersion;
        private String sessionId;
        /** Hierarchy metadata only; existing service projections leave both fields null. */
        private String parentSessionId;
        private String originRunId;
        private String title;
        private String createdAt;
        private String updatedAt;
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private PresetSnapshot presetSnapshot;
    }

    /** The only persisted preset fact; no provider, credential, resource grant or mutable role link. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record PresetSnapshot(Long presetId, Long presetVersion, String name,
                                 String traits, String tone, String background) {
        private static final int MAX_BYTES = 60_000;
        private static final java.util.Set<String> KEYS = java.util.Set.of(
                "presetId", "presetVersion", "name", "traits", "tone", "background");
        private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
                new com.fasterxml.jackson.databind.ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
                        .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
                        .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

        public PresetSnapshot {
            if (presetId == null || presetId < 1 || presetVersion == null || presetVersion < 0
                    || name == null || blankName(name) || invalidText(name, 50)
                    || invalidText(traits, 4096) || invalidText(tone, 4096) || invalidText(background, 4096))
                throw new IllegalArgumentException("Invalid preset snapshot");
        }

        private static boolean blankName(String name) {
            return name.codePoints().allMatch(ch -> Character.isWhitespace(ch) || Character.isSpaceChar(ch) || ch == 0x85);
        }

        private static boolean invalidText(String text, int limit) {
            if (text == null) return false;
            if (text.codePointCount(0, text.length()) > limit) return true;
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (Character.isHighSurrogate(ch)) {
                    if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) return true;
                } else if (Character.isLowSurrogate(ch)) return true;
            }
            return false;
        }

        public String toJson() {
            try {
                String json = JSON.writeValueAsString(this);
                if (json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_BYTES)
                    throw new IllegalArgumentException("Preset snapshot exceeds storage limit");
                return json;
            } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
                throw new IllegalArgumentException("Invalid preset snapshot", failure);
            }
        }

        /** Closed six-field contract shared by persistence, DTOs and the signed runtime payload. */
        public static PresetSnapshot fromJson(String json) {
            try {
                if (json == null || json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_BYTES)
                    throw new IllegalArgumentException();
                var node = JSON.readTree(json);
                if (node == null || !node.isObject() || node.size() != KEYS.size()) throw new IllegalArgumentException();
                var names = node.fieldNames();
                while (names.hasNext()) if (!KEYS.contains(names.next())) throw new IllegalArgumentException();
                if (!node.get("presetId").isIntegralNumber() || !node.get("presetId").canConvertToLong()
                        || !node.get("presetVersion").isIntegralNumber() || !node.get("presetVersion").canConvertToLong()
                        || !node.get("name").isTextual()) throw new IllegalArgumentException();
                for (String key : java.util.List.of("traits", "tone", "background"))
                    if (!node.get(key).isNull() && !node.get(key).isTextual()) throw new IllegalArgumentException();
                var snapshot = new PresetSnapshot(node.get("presetId").longValue(), node.get("presetVersion").longValue(),
                        node.get("name").textValue(), node.get("traits").textValue(),
                        node.get("tone").textValue(), node.get("background").textValue());
                snapshot.toJson();
                return snapshot;
            } catch (Exception failure) {
                throw new IllegalArgumentException("Invalid preset snapshot", failure);
            }
        }
    }
}
