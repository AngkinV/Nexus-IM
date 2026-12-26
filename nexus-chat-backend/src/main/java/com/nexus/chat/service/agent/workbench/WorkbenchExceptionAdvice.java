package com.nexus.chat.service.agent.workbench;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import java.util.Map;

/** Only the new WB subtype; legacy AgentException/validation mappings remain untouched. */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice
public final class WorkbenchExceptionAdvice {
    @ExceptionHandler(WorkbenchException.class)
    public ResponseEntity<Map<String,Object>> handle(WorkbenchException error) {
        return ResponseEntity.status(error.getCode().getHttpStatus()).body(error.body());
    }
}
