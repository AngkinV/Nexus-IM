package com.nexus.chat.controller.agent;

import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.security.AgentInternalTokenFilter;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Internal agent write boundary.
 * Formal chat messages must never be persisted directly by internal callbacks;
 * all USER and AGENT messages go through {@code MessageSubmission -> MessageService.submit}.
 */
@RestController
@RequestMapping("/internal/agent")
public class InternalAgentController {

    @Value("${agent.internal.token}")
    private String internalToken;

    @PostMapping("/messages/publish")
    public ResponseEntity<Map<String, Object>> publish(
            @RequestBody PublishRequest request,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader("X-Actor-User-Id") Long actorUserId
    ) {
        if (!AgentInternalTokenFilter.bearerMatches(internalToken, authorization)) {
            throw new AgentException(AgentErrorCode.AGENT_AUTH_40101, "Internal token invalid");
        }
        throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301,
                "Internal direct message publish is disabled; formal messages must use MessageSubmission via MessageService.submit");
    }

    @Data
    public static class PublishRequest {
        @NotNull
        private Long chatId;
        @NotNull
        private Long senderUserId;
        @NotBlank
        private String content;
        private String messageType;
        private String source;
    }
}
