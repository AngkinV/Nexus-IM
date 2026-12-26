package com.nexus.chat.model;

import java.time.LocalDateTime;
import java.util.Objects;

/** Explicit server-owned session/author/model relation. JDBC entity; never inferred from the invoker or a model label. */
public record AgentSessionActorBinding(String sessionId, Long ownerUserId, Long targetChatId,
                                       String agentId, Long providerId, String modelName,
                                       long bindingVersion, LocalDateTime createdAt) {
    public AgentSessionActorBinding {
        if (sessionId == null || !sessionId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("Canonical owned session required");
        }
        if (ownerUserId == null || ownerUserId < 1 || targetChatId == null || targetChatId < 1
                || providerId == null || providerId < 1 || bindingVersion < 1) {
            throw new IllegalArgumentException("Positive owner/target/model and binding version required");
        }
        ActorRef.agent(agentId);
        if (modelName == null || modelName.isBlank() || modelName.length() > 120
                || !modelName.equals(modelName.trim())) {
            throw new IllegalArgumentException("Explicit canonical model name required");
        }
        Objects.requireNonNull(createdAt, "Server binding time required");
        if (createdAt.getNano() % 1_000 != 0) throw new IllegalArgumentException("DATETIME(6) binding time required");
    }

    public ActorRef author() { return ActorRef.agent(agentId); }
}
