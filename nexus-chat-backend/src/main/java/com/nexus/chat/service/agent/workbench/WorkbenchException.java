package com.nexus.chat.service.agent.workbench;

import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import java.util.Map;

/** Fixed public machine reasons; never expose raw SQL, signatures or chat bodies. */
public final class WorkbenchException extends AgentException {
    private final String reason;
    private final boolean retryable;
    public WorkbenchException(AgentErrorCode code, String reason, boolean retryable) {
        super(checkedCode(code,reason), reason, Map.of("reason", reason, "retryable", fixedRetryable(code,reason), "counted", false));
        this.reason = reason;
        this.retryable = fixedRetryable(code,reason);
    }
    public String reason() { return reason; }
    public boolean retryable() { return retryable; }
    public Map<String,Object> body() {
        return Map.of("code", getCode().name(), "reason", reason, "retryable", retryable, "counted", false);
    }
    private static AgentErrorCode checkedCode(AgentErrorCode code,String reason) {
        // C §3.3 alone preserves AGENT_PARAM_40001 for candidate parameters.
        if(code==AgentErrorCode.AGENT_PARAM_40001&&"bad_targets".equals(reason))return code;
        if(code!=WorkbenchReason.code(reason))throw new IllegalArgumentException("WB reason/code mismatch");
        return code;
    }
    private static boolean fixedRetryable(AgentErrorCode code,String reason) {
        return code!=AgentErrorCode.AGENT_PARAM_40001&&WorkbenchReason.retryable(reason);
    }
    public static WorkbenchException fail(String reason) {
        return new WorkbenchException(WorkbenchReason.code(reason),reason,WorkbenchReason.retryable(reason));
    }
    // Compatibility names used only by new WB code; reason, not a guessed
    // category, determines the frozen HTTP/code. No legacy exception is routed here.
    public static WorkbenchException invalid(String reason) { return fail(reason); }
    public static WorkbenchException denied(String reason) { return fail(reason); }
    public static WorkbenchException conflict(String reason) { return fail(reason); }
    public static WorkbenchException unavailable(String reason) { return fail(reason); }
}
