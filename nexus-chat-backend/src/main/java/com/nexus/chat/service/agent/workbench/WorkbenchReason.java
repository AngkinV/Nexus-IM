package com.nexus.chat.service.agent.workbench;

import com.nexus.chat.exception.agent.AgentErrorCode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Frozen C §16 mapping. Only WB errors use it; the global mapper and legacy
 * AgentToolException five-code protocol are not altered. No invented reason. */
public final class WorkbenchReason {
    private static final Map<String,AgentErrorCode> CODES;
    private static final Set<String> RETRYABLE=Set.of("cursor_unknown","cursor_foreign","cursor_mismatch","cursor_expired","cursor_stale","caller_not_ready","cache_lease_busy");
    static {
        Map<String,AgentErrorCode> m=new LinkedHashMap<>();
        add(m,AgentErrorCode.AGENT_SCOPE_40902,"cursor_unknown,cursor_foreign,cursor_mismatch,cursor_expired,cursor_stale");
        add(m,AgentErrorCode.AGENT_WORKBENCH_40003,"not_object,unknown_key,bad_version,bad_mode,bad_goals,bad_history_mode,bad_media_policy,bad_role_profile,missing_timezone,empty_selection,bad_targets,bad_time_range,bad_trace_id,bad_plan_node,part_zero_progress,part_cursor_invalid");
        add(m,AgentErrorCode.AGENT_WORKBENCH_40303,"snapshot_foreign,snapshot_chat_mismatch,snapshot_not_usable,scope_denied,boundary_mismatch,manifest_foreign,summary_identity_mismatch,internal_signature_invalid,internal_replay,internal_identity_mismatch,unknown_field,model_bundle_conflict,caller_context_missing,caller_context_invalid,caller_identity_mismatch,caller_retired,control_access_denied,projection_scope_denied,input_scope_denied,summary_result_invalid");
        add(m,AgentErrorCode.AGENT_WORKBENCH_40903,"source_changed,pending_body_unfinished,body_proof_invalid,page_request_conflict,source_rechecks_exhausted,catalog_version_conflict,unknown_previous_attempt,cache_key_conflict,cache_lease_busy,cache_lease_lost,lease_reconcile_conflict,previous_result_incomplete,lease_lost,caller_not_ready,bootstrap_incomplete,plan_hash_mismatch,task_params_mismatch,input_proof_mismatch,summary_result_unavailable,summary_result_conflict");
        add(m,AgentErrorCode.AGENT_WORKBENCH_41001,"manifest_expired,snapshot_expired,caller_context_expired");
        add(m,AgentErrorCode.AGENT_WORKBENCH_41307,"body_too_large,role_bundle_too_large,role_runtime_too_large,payload_too_large,caller_context_too_large");
        add(m,AgentErrorCode.AGENT_WORKBENCH_50306,"storage_zone_unconfigured,storage_zone_invalid,reader_config_invalid,environment_id_unconfigured,internal_trust_unavailable,internal_nonce_capacity,summary_result_capacity");
        add(m,AgentErrorCode.AGENT_ROLE_40905,"profile_version_conflict");
        add(m,AgentErrorCode.AGENT_ROLE_40406,"profile_not_found");
        CODES=Map.copyOf(m);
    }
    private WorkbenchReason() {}
    private static void add(Map<String,AgentErrorCode> m,AgentErrorCode code,String reasons){for(String r:reasons.split(","))if(m.putIfAbsent(r,code)!=null)throw new ExceptionInInitializerError("Duplicate WB reason: "+r);}
    public static AgentErrorCode code(String reason){AgentErrorCode code=CODES.get(reason);if(code==null)throw new IllegalArgumentException("Unregistered WB reason");return code;}
    public static boolean retryable(String reason){code(reason);return RETRYABLE.contains(reason);}
    public static Map<String,AgentErrorCode> fixedMapping(){return CODES;}
}
