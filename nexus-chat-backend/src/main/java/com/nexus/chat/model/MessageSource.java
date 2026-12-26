package com.nexus.chat.model;

/** Stable server-validated provenance, not an authorization or a client label. */
public record MessageSource(Trigger trigger, String agentSessionId, String runId, Long sourceMessageId) {
    public enum Trigger { USER_SEND, AGENT_CONFIRMED_REPLY }

    public MessageSource {
        if (trigger == null) throw new IllegalArgumentException("Structured message trigger required");
        checkReference(agentSessionId, "session");
        checkReference(runId, "run");
        if ((agentSessionId == null) != (runId == null)) {
            throw new IllegalArgumentException("Session and run must be supplied together");
        }
        if (sourceMessageId != null && sourceMessageId < 1) {
            throw new IllegalArgumentException("Positive source message id required");
        }
    }

    private static void checkReference(String value, String name) {
        if (value != null && !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")) {
            throw new IllegalArgumentException("Invalid " + name + " reference");
        }
    }

    public static MessageSource userSend() { return new MessageSource(Trigger.USER_SEND, null, null, null); }
}
