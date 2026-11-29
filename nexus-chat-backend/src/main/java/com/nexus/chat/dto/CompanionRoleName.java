package com.nexus.chat.dto;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public record CompanionRoleName(String value) {
    public CompanionRoleName {
        if (value == null || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Role name must contain 1–50 characters without control characters");
        }
        value = value.strip();
        if (value.isBlank() || value.codePointCount(0, value.length()) > 50) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Role name must contain 1–50 characters without control characters");
        }
    }
}
