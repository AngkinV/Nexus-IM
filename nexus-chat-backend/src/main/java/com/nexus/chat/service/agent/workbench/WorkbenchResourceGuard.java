package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.dto.agent.WorkbenchDtos;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.agent.AgentRunService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.springframework.stereotype.Service;
import java.util.Objects;
import java.util.Set;

/** Actual transport identities are compared to accepted authority, never filled
 * in from the run's current row. Control/system/data are distinct capabilities.
 */
@Service
public final class WorkbenchResourceGuard {
    public record Context(String kind,WorkbenchDtos.ActualCaller caller,ScopeDtos.AuthorizedScope parent,
                          ObjectNode authority,ObjectNode projection,ObjectNode policy) {}
    private static final Set<String> CONTROL=Set.of("caller.control-confirm","manifest.open-existing","manifest.validate",
            "manifest.coverage","manifest.account","role.system-resolve","role.logical-resolve","leases.acquire","leases.renew","refs.pin","refs.renew");
    private final AgentRunService runs;
    private final AgentScopeService scopes;
    private final WorkbenchStateRepository db;
    private final ObjectMapper json;
    public WorkbenchResourceGuard(AgentRunService runs,AgentScopeService scopes,WorkbenchStateRepository db,ObjectMapper json){
        this.runs=runs;this.scopes=scopes;this.db=db;this.json=json;
    }
    public Context validateCurrent(WorkbenchDtos.ActualCaller actual,String access,String manifest,String selector,String callerKind) {
        if (!Set.of("control", "node").contains(callerKind)) throw WorkbenchException.denied("caller_context_invalid");
        if(actual==null||actual.actorUserId()==null||actual.scope()==null||actual.attemptId()==null||actual.traceId()==null
                ||actual.agentId()==null||actual.nodeId()==null)throw WorkbenchException.denied("caller_context_missing");
        ObjectNode authority;try{authority=runs.snapshotWorkbenchAuthority(actual.actorUserId(),actual.sessionId(),actual.runId());}catch(WorkbenchException wb){throw wb;}catch(com.nexus.chat.exception.agent.AgentException legacy){throw WorkbenchException.fail(legacy.getCode()==com.nexus.chat.exception.agent.AgentErrorCode.AGENT_PARAM_40001?"manifest_foreign":"scope_denied");}
        if(!authority.path("liveWriter").asBoolean()||authority.path("sealed").asBoolean()||authority.path("resuming").asBoolean())
            throw WorkbenchException.denied("caller_retired");
        for(var old:authority.path("retiredAttempts"))if(actual.attemptId().equals(old.path("id").asText()))throw WorkbenchException.denied("caller_retired");
        if(!actual.attemptId().equals(authority.path("eventAttempt").asText())||!actual.traceId().equals(authority.path("traceId").asText()))
            throw WorkbenchException.denied("caller_retired");
        ScopeDtos.AuthorizedScope parent=json.convertValue(authority.get("parentScope"),ScopeDtos.AuthorizedScope.class);
        validateScope(actual,parent);
        if(!Objects.equals(manifest,authority.path("manifestId").asText()))throw WorkbenchException.denied("manifest_foreign");
        var record=db.row("SELECT state,expires_at<=NOW(3) AS expired FROM agent_workbench_manifest WHERE manifest_id=? AND actor_user_id=? AND run_id=?",manifest,actual.actorUserId(),actual.runId());
        if(record==null||"deleted".equals(record.get("state")))throw WorkbenchException.fail("manifest_foreign");
        if(expired(record.get("expired")))throw WorkbenchException.fail("manifest_expired");
        String kind;ObjectNode projection;ObjectNode policy;
        if("control".equals(callerKind)){
            if (!CONTROL.contains(access)) throw WorkbenchException.denied("control_access_denied");
            var row=db.row("SELECT metadata_json FROM agent_workbench_control_permit WHERE manifest_id=? AND attempt_id=? AND control_definition_id=? AND state='active' AND expires_at>NOW(3)",manifest,actual.attemptId(),selector);
            if(row==null)throw WorkbenchException.conflict("caller_not_ready");projection=db.tree(row.get("metadata_json"));kind="control";
            if(!actual.nodeId().equals(projection.path("nodeId").asText())||!actual.agentId().equals(projection.path("agentId").asText()))
                throw WorkbenchException.denied("caller_identity_mismatch");
            if(!actual.scope().equals(parent)||!CONTROL.contains(access))throw WorkbenchException.denied("control_access_denied");
            policy = authority.path("controlDefinition").deepCopy();
        }else{
            var row=db.row("SELECT metadata_json,policy_json FROM agent_workbench_node_projection WHERE projection_id=? AND actor_user_id=? AND run_id=? AND attempt_id=? AND runtime_node_id=? AND state='active' AND expires_at>NOW(3)",selector,actual.actorUserId(),actual.runId(),actual.attemptId(),actual.nodeId());
            if(row==null)throw WorkbenchException.denied("projection_scope_denied");projection=db.tree(row.get("metadata_json"));policy=db.tree(row.get("policy_json"));kind=projection.path("permitKind").asText();
            if(!Set.of("system","data").contains(kind)||!actual.agentId().equals(projection.path("agentId").asText()))throw WorkbenchException.denied("caller_identity_mismatch");
            validateScope(actual,actual.scope());
            WorkbenchJson.same(json.valueToTree(actual.scope()),projection.get("validatedChildScope"),"projection_scope_denied");
            if("system".equals(kind)&&!Set.of("caller.node-confirm","model.dispatch","leases.renew").contains(access))throw WorkbenchException.denied("control_access_denied");
            if("data".equals(kind)&&!"caller.node-confirm".equals(access)){
                boolean allowed=false;for(var a:policy.path("allowedAccessKinds"))if(access.equals(a.asText()))allowed=true;
                if(!allowed)throw WorkbenchException.denied("projection_scope_denied");
            }
        }
        return new Context(kind,actual,parent,authority,projection,policy);
    }
    private void validateScope(WorkbenchDtos.ActualCaller caller,ScopeDtos.AuthorizedScope scope){try{scopes.validate(caller.actorUserId(),caller.sessionId(),caller.runId(),scope);}catch(WorkbenchException wb){throw wb;}catch(org.springframework.web.server.ResponseStatusException legacy){throw WorkbenchException.fail("scope_denied");}catch(com.nexus.chat.exception.agent.AgentException legacy){throw WorkbenchException.fail("scope_denied");}}
    public Context recheck(Context ctx,String access) {
        String selector="control".equals(ctx.kind)?ctx.projection.path("controlDefinitionId").asText():ctx.projection.path("projectionId").asText();
        Context current=validateCurrent(ctx.caller,access,ctx.authority.path("manifestId").asText(),selector,"control".equals(ctx.kind)?"control":"node");if(!ctx.kind.equals(current.kind)||ctx.authority.path("authorityVersion").asLong()!=current.authority.path("authorityVersion").asLong())throw WorkbenchException.fail("caller_context_invalid");ObjectNode original=ctx.projection.deepCopy(),actual=current.projection.deepCopy();original.remove(java.util.List.of("issuedAt","expiresAt"));actual.remove(java.util.List.of("issuedAt","expiresAt"));WorkbenchJson.same(original,actual,"projection_scope_denied");WorkbenchJson.same(ctx.policy,current.policy,"projection_scope_denied");WorkbenchJson.same(ctx.authority.get("configRef"),current.authority.get("configRef"),"task_params_mismatch");return current;
    }
    public WorkbenchDtos.TrustedBoundary boundary(Context ctx,String snapshot,long chat,boolean raw) {
        var row=db.row("SELECT * FROM agent_workbench_snapshot WHERE snapshot_id=?",snapshot);
        if(row==null||!ctx.authority.path("manifestId").asText().equals(row.get("manifest_id"))
                ||ctx.caller.actorUserId()!=number(row.get("actor_user_id"))||!ctx.caller.runId().equals(row.get("run_id"))
                ||!ctx.caller.sessionId().equals(row.get("session_id")))throw WorkbenchException.fail("snapshot_foreign");
        if(chat!=number(row.get("chat_id")))throw WorkbenchException.fail("snapshot_chat_mismatch");
        java.time.ZoneId zone=java.time.ZoneId.of((String)row.get("storage_zone"));
        Long from=epoch(row.get("boundary_from"),zone),to=epoch(row.get("boundary_to"),zone);
        from=max(from,ms(ctx.parent.timeRange().fromInclusive()));from=max(from,ms(ctx.caller.scope().timeRange().fromInclusive()));
        to=min(to,ms(ctx.parent.timeRange().toExclusive()));to=min(to,ms(ctx.caller.scope().timeRange().toExclusive()));
        if(from!=null&&to!=null&&from>=to)throw WorkbenchException.fail("scope_denied");
        var boundary=new WorkbenchDtos.TrustedBoundary((String)row.get("manifest_id"),snapshot,number(row.get("snapshot_seq")),chat,number(row.get("boundary_watermark")),from,to,zone.getId(),number(row.get("append_version")),number(row.get("mutation_version")));
        requireSource(ctx,boundary,raw);return boundary;
    }
    private static Long ms(java.time.Instant i){return i==null?null:i.toEpochMilli();}
    private static Long max(Long a,Long b){return a==null?b:b==null?a:Math.max(a,b);}
    private static Long min(Long a,Long b){return a==null?b:b==null?a:Math.min(a,b);}
    public static Long epoch(Object value,java.time.ZoneId zone){
        if(value==null)return null;
        java.time.LocalDateTime local=value instanceof java.sql.Timestamp t?t.toLocalDateTime():(java.time.LocalDateTime)value;
        var offsets=zone.getRules().getValidOffsets(local);if(offsets.size()!=1)throw WorkbenchException.fail("reader_config_invalid");
        return local.toInstant(offsets.get(0)).toEpochMilli();
    }
    public void requireSource(Context ctx,WorkbenchDtos.TrustedBoundary boundary,boolean raw){
        if(!"data".equals(ctx.kind))throw WorkbenchException.denied("control_access_denied");
        if(raw&&!ctx.policy.path("rawRead").asBoolean())throw WorkbenchException.denied("projection_scope_denied");
        if(!ctx.caller.scope().chatIds().contains(boundary.chatId())||!ctx.parent.chatIds().contains(boundary.chatId()))throw WorkbenchException.denied("input_scope_denied");
        var row=db.row("SELECT s.*,s.expires_at<=NOW(3) AS expired,v.mutation_version AS current_mutation,v.deleted AS source_deleted,mc.latest_snapshot_seq "
                + "FROM agent_workbench_snapshot s JOIN agent_fact_chat_versions v ON v.chat_id=s.chat_id JOIN agent_workbench_manifest_chat mc ON mc.manifest_id=s.manifest_id AND mc.chat_id=s.chat_id "
                + "WHERE s.snapshot_id=? AND s.manifest_id=? AND s.chat_id=?",boundary.snapshotId(),boundary.manifestId(),boundary.chatId());
        if(row==null)throw WorkbenchException.fail("snapshot_foreign");
        if(expired(row.get("expired")))throw WorkbenchException.fail("snapshot_expired");
        if(!"valid".equals(row.get("state"))||expired(row.get("source_deleted"))||number(row.get("snapshot_seq"))!=number(row.get("latest_snapshot_seq")))throw WorkbenchException.fail("snapshot_not_usable");
        if(number(row.get("mutation_version"))!=number(row.get("current_mutation")))throw WorkbenchException.fail("source_changed");
    }
    public static boolean expired(Object value){return Boolean.TRUE.equals(value)||value instanceof Number n&&n.intValue()!=0;}
    public static long number(Object value){if(!(value instanceof Number n))throw WorkbenchException.unavailable("reader_config_invalid");return n.longValue();}
}
