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
        private Long boundChatId;
        private String sessionId;
        /** Hierarchy metadata only; existing service projections leave both fields null. */
        private String parentSessionId;
        private String originRunId;
        private String title;
        private String createdAt;
        private String updatedAt;
    }
}
