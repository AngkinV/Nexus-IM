package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import org.springframework.stereotype.Service;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Frozen A/K/M/O discriminants. M finds the already-owned active projection by
 * actual node and exact child scope; it does not invent or fill caller identity. */
@Service
public final class WorkbenchEnvelopes {
    private static final Set<String> A=Set.of("actorUserId","traceId","sessionId","runId","attemptId","agentId","nodeId","scope");
    private static final Set<String> K=Set.of("callerKind","manifestId","controlDefinitionId","controlPermitId","controlProjectionId","authorityVersion");
    private static final Set<String> M=Set.of("manifestId","snapshotIds");
    private static final Set<String> O=Set.of("actorUserId","traceId","sessionId","runId","attemptId","manifestId");
    private final WorkbenchStateRepository db;
    private final WorkbenchResourceGuard guard;
    public WorkbenchEnvelopes(WorkbenchStateRepository db,WorkbenchResourceGuard guard){this.db=db;this.guard=guard;}
    public WorkbenchResourceGuard.Context current(ObjectNode n,String access,String... extra){
        boolean control="control".equals(n.path("callerKind").asText());Set<String> required=new HashSet<>(A);required.addAll(control?K:M);Set<String> allowed=new HashSet<>(required);allowed.addAll(Arrays.asList(extra));for(String field:extra)if(!("facts.body-ack".equals(access)&&"assembledBodySha256".equals(field)))required.add(field);WorkbenchJson.keys(n,allowed,required);
        strictScope(n.get("scope"));var actual=WorkbenchCallerService.caller(n,db.mapper());String manifest=WorkbenchJson.id(n.get("manifestId")),selector;
        if(control){selector=WorkbenchJson.id(n.get("controlDefinitionId"));WorkbenchJson.id(n.get("controlPermitId"));WorkbenchJson.id(n.get("controlProjectionId"));WorkbenchJson.integer(n.get("authorityVersion"),1,Long.MAX_VALUE,"caller_context_invalid");}
        else{WorkbenchJson.array(n.get("snapshotIds"),8,"bad_plan_node").forEach(WorkbenchJson::id);var rows=db.rows("SELECT projection_id FROM agent_workbench_node_projection WHERE actor_user_id=? AND run_id=? AND attempt_id=? AND runtime_node_id=? AND child_scope_key=? AND state='active' AND expires_at>NOW(3)",actual.actorUserId(),actual.runId(),actual.attemptId(),actual.nodeId(),actual.scope().scopeKey());if(rows.size()!=1)throw WorkbenchException.fail("projection_scope_denied");selector=(String)rows.get(0).get("projection_id");}
        var ctx=guard.validateCurrent(actual,access,manifest,selector,control?"control":"node");
        if(control&&(!n.path("controlPermitId").equals(ctx.projection().get("controlPermitId"))||!n.path("controlProjectionId").equals(ctx.projection().get("controlProjectionId"))||n.path("authorityVersion").asLong()!=ctx.projection().path("authorityVersion").asLong()))throw WorkbenchException.fail("caller_context_invalid");
        if(!control){Set<String> seen=new HashSet<>();for(var value:n.path("snapshotIds")){String snapshot=WorkbenchJson.id(value);if(!seen.add(snapshot))throw WorkbenchException.fail("snapshot_not_usable");var row=db.row("SELECT chat_id FROM agent_workbench_snapshot WHERE snapshot_id=? AND manifest_id=?",snapshot,manifest);if(row==null)throw WorkbenchException.fail("snapshot_foreign");long chat=WorkbenchResourceGuard.number(row.get("chat_id"));if("manifest.validate".equals(access)){if(!ctx.parent().chatIds().contains(chat)||!ctx.caller().scope().chatIds().contains(chat))throw WorkbenchException.fail("input_scope_denied");}else guard.boundary(ctx,snapshot,chat,false);}}
        return ctx;
    }
    public void release(ObjectNode n,String... extra){Set<String> keys=new HashSet<>(O);keys.addAll(Arrays.asList(extra));WorkbenchJson.keys(n,keys,keys);WorkbenchJson.integer(n.get("actorUserId"),1,Long.MAX_VALUE,"caller_context_invalid");for(String k:ListKeys.IDENTITY)WorkbenchJson.id(n.get(k));WorkbenchJson.text(n.get("traceId"),128,"caller_context_invalid");}
    private static class ListKeys {private static final String[] IDENTITY={"sessionId","runId","attemptId","manifestId"};}
    public static void strictScope(JsonNode n){
        WorkbenchJson.exact(n,"schemaVersion","grantId","actorUserId","sessionId","runId","bindingVersion","authorizationVersion","sessionGeneration","chatIds","contactUserIds","timeRange","scopeKey");
        WorkbenchJson.integer(n.get("schemaVersion"),1,1,"caller_context_invalid");for(String k:new String[]{"actorUserId","bindingVersion","authorizationVersion","sessionGeneration"})WorkbenchJson.integer(n.get(k),1,Long.MAX_VALUE,"caller_context_invalid");
        for(String k:new String[]{"grantId","sessionId","runId"})WorkbenchJson.id(n.get(k));WorkbenchJson.hash(n.get("scopeKey"));WorkbenchJson.uniqueIds(n.get("chatIds"),200);WorkbenchJson.uniqueIds(n.get("contactUserIds"),200);WorkbenchJson.exact(n.get("timeRange"),"fromInclusive","toExclusive","timeZone");WorkbenchJson.text(n.path("timeRange").get("timeZone"),128,"caller_context_invalid");
        String zone=n.path("timeRange").path("timeZone").asText();if(!java.time.ZoneId.getAvailableZoneIds().contains(zone))throw WorkbenchException.fail("caller_context_invalid");java.time.Instant from=null,to=null;try{for(String k:new String[]{"fromInclusive","toExclusive"})if(!n.path("timeRange").path(k).isNull()){java.time.Instant time=java.time.Instant.parse(WorkbenchJson.text(n.path("timeRange").get(k),64,"caller_context_invalid"));if(time.getNano()%1000000!=0)throw WorkbenchException.fail("caller_context_invalid");if("fromInclusive".equals(k))from=time;else to=time;}}catch(java.time.DateTimeException invalid){throw WorkbenchException.fail("caller_context_invalid");}if(from!=null&&to!=null&&!from.isBefore(to))throw WorkbenchException.fail("caller_context_invalid");
    }
    public static ObjectNode without(ObjectNode n,String... fields){ObjectNode copy=n.deepCopy();copy.remove(Arrays.asList(fields));return copy;}
}
