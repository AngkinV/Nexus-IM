package com.nexus.chat.exception.agent;

import lombok.Getter;
import org.springframework.http.HttpStatus;

@Getter
public enum AgentErrorCode {
    AGENT_AUTH_40101(HttpStatus.UNAUTHORIZED, "JWT invalid or expired"),
    AGENT_AUTHZ_40301(HttpStatus.FORBIDDEN, "No permission for this chat"),
    AGENT_PARAM_40001(HttpStatus.BAD_REQUEST, "Parameter validation failed"),
    AGENT_DOCUMENT_42202(HttpStatus.UNPROCESSABLE_ENTITY, "The document request was refused"),
    AGENT_SESSION_40401(HttpStatus.NOT_FOUND, "Session not found"),
    AGENT_KB_40402(HttpStatus.NOT_FOUND, "Knowledge base not found"),
    AGENT_KB_DOC_40403(HttpStatus.NOT_FOUND, "Knowledge document not found"),
    AGENT_KB_FILE_40002(HttpStatus.BAD_REQUEST, "Unsupported or invalid uploaded file"),
    AGENT_KB_QUOTA_42902(HttpStatus.TOO_MANY_REQUESTS, "Knowledge base quota exceeded"),
    AGENT_KB_VALIDATION_42201(HttpStatus.UNPROCESSABLE_ENTITY, "Knowledge base validation failed"),
    AGENT_KB_INGEST_50203(HttpStatus.BAD_GATEWAY, "Knowledge ingestion failed"),
    AGENT_TOOL_50201(HttpStatus.BAD_GATEWAY, "Tool call failed"),
    AGENT_MODEL_50202(HttpStatus.BAD_GATEWAY, "Model call failed"),
    AGENT_TIMEOUT_50401(HttpStatus.GATEWAY_TIMEOUT, "Agent timeout"),
    AGENT_STREAM_40901(HttpStatus.CONFLICT, "Stream replay window expired"),
    AGENT_RATE_42901(HttpStatus.TOO_MANY_REQUESTS, "Rate limited"),
    AGENT_SYS_50001(HttpStatus.INTERNAL_SERVER_ERROR, "System error"),
    AGENT_SCOPE_40902(HttpStatus.CONFLICT, "Scope binding or cursor conflict"),
    AGENT_WORKBENCH_40003(HttpStatus.BAD_REQUEST, "Invalid workbench request"),
    AGENT_WORKBENCH_40303(HttpStatus.FORBIDDEN, "Workbench authority denied"),
    AGENT_WORKBENCH_40903(HttpStatus.CONFLICT, "Workbench evidence or lease conflict"),
    AGENT_WORKBENCH_41001(HttpStatus.GONE, "Workbench source expired"),
    AGENT_WORKBENCH_41307(HttpStatus.PAYLOAD_TOO_LARGE, "Workbench payload too large"),
    AGENT_WORKBENCH_50306(HttpStatus.SERVICE_UNAVAILABLE, "Workbench authority unavailable"),
    AGENT_ROLE_40905(HttpStatus.CONFLICT, "Role profile version conflict"),
    AGENT_ROLE_40406(HttpStatus.NOT_FOUND, "Role profile not found");

    private final HttpStatus httpStatus;
    private final String defaultMessage;

    AgentErrorCode(HttpStatus httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }
}
