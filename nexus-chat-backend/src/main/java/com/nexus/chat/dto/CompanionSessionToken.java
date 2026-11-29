package com.nexus.chat.dto;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public record CompanionSessionToken(Long sessionId, Long version, Long generation) {
    public CompanionSessionToken {
        if ((sessionId == null) != (version == null) || sessionId != null && (sessionId <= 0 || version < 0) || generation == null || generation < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid expected session token");
        }
    }

    public boolean matches(Long currentId, Long currentVersion, long currentGeneration) {
        return java.util.Objects.equals(sessionId, currentId) && java.util.Objects.equals(version, currentVersion)
                && generation == currentGeneration;
    }
}
