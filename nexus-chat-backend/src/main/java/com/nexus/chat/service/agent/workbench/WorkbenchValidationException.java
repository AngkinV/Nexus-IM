package com.nexus.chat.service.agent.workbench;

import org.springframework.validation.BindingResult;

/** Carries the same Bean Validation field errors to the original MVC handler. */
public final class WorkbenchValidationException extends RuntimeException {
    private final BindingResult errors;
    public WorkbenchValidationException(BindingResult errors) { this.errors = errors; }
    public BindingResult errors() { return errors; }
}
