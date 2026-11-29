package com.nexus.chat.dto;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class ModelOutputTokens {
    private ModelOutputTokens() {}

    public static Integer parse(JsonNode value) {
        if (value.isNull() || value.isTextual() && value.textValue().equals("auto")) return null;
        if (value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0) return value.intValue();
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Output tokens must be auto or a positive integer");
    }
}
