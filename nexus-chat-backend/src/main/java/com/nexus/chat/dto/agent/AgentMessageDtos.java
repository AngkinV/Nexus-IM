package com.nexus.chat.dto.agent;

import java.util.Map;
import java.util.Set;

/** Closed request adapters: no body-provided owner, target, model name or message author. */
public final class AgentMessageDtos {
    private AgentMessageDtos() {}

    public record BindingSelection(String agentId, Long providerId, Long expectedBindingVersion) {
        public static BindingSelection read(Map<String, Object> body) {
            requireFields(body, Set.of("agentId", "providerId", "expectedBindingVersion"));
            Object agent = body.get("agentId");
            if (!(agent instanceof String id)) throw invalid();
            return new BindingSelection(id, integer(body.get("providerId")), integer(body.get("expectedBindingVersion")));
        }
    }

    public record Generation(String input, String runId, Long sourceMessageId, Long replyToMessageId,
                             Long expectedBindingVersion, Boolean scopeConfirmed) {
        public static Generation read(Map<String, Object> body) {
            Set<String> required = Set.of("input", "runId", "expectedBindingVersion", "scopeConfirmed");
            Set<String> allowed = Set.of("input", "runId", "expectedBindingVersion", "scopeConfirmed", "sourceMessageId", "replyToMessageId");
            if (body == null || !body.keySet().containsAll(required) || !allowed.containsAll(body.keySet())
                    || !(body.get("input") instanceof String input) || input.isBlank()
                    || !(body.get("runId") instanceof String run) || !run.matches("[A-Za-z0-9_-]{8,64}")
                    || !(body.get("scopeConfirmed") instanceof Boolean confirmed)) throw invalid();
            Long version = integer(body.get("expectedBindingVersion"));
            if (version < 1) throw invalid();
            return new Generation(input, run, optionalPositive(body.get("sourceMessageId")),
                    optionalPositive(body.get("replyToMessageId")), version, confirmed);
        }

        public AgentSessionAndChatDtos.SessionChatRequest command(Long providerId, Long targetChatId) {
            var command = new AgentSessionAndChatDtos.SessionChatRequest();
            command.setInput(input); command.setRunId(runId);
            command.setOperationType(AgentEnums.OperationType.REPLY_SUGGEST);
            command.setProviderId(providerId); command.setSourceMessageId(sourceMessageId);
            command.setReplyToMessageId(replyToMessageId); command.setExpectedBindingVersion(expectedBindingVersion);
            command.setScopeConfirmed(scopeConfirmed);
            var context = new AgentSessionAndChatDtos.ChatContext(); context.setChatId(targetChatId);
            command.setChatContext(context);
            return command;
        }
    }

    public record Confirmation(java.util.UUID authorizationId, String clientMsgId) {
        public static Confirmation read(Map<String, Object> body) {
            requireFields(body, Set.of("authorizationId", "clientMsgId"));
            if (!(body.get("authorizationId") instanceof String id) || !(body.get("clientMsgId") instanceof String client)) throw invalid();
            java.util.UUID uuid;
            try { uuid = java.util.UUID.fromString(id); } catch (IllegalArgumentException malformed) { throw invalid(); }
            if (!uuid.toString().equals(id)) throw invalid();
            com.nexus.chat.model.MessageWriteAuthorization.requireClientMsgId(client);
            return new Confirmation(uuid, client);
        }
    }

    private static Long optionalPositive(Object value) {
        if (value == null) return null;
        Long number = integer(value);
        if (number < 1) throw invalid();
        return number;
    }

    private static void requireFields(Map<String, Object> body, Set<String> fields) {
        if (body == null || !body.keySet().equals(fields)) throw invalid();
    }
    private static Long integer(Object value) {
        if (value instanceof Integer number) return number.longValue();
        if (value instanceof Long number) return number;
        throw invalid(); // No numeric strings, fractions, lossy floating-point ids or implicit defaults.
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Only canonical Agent message request fields are accepted");
    }
}
