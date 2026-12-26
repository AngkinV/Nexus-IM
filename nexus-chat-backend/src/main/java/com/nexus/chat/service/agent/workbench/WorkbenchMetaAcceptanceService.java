package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.agent.AgentRunService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.LinkedHashMap;
import java.util.Map;

/** T1 producer for T3's actual leased-record hook. No public RPC accepts an
 * attempt; caller confirmation only reads rows this transaction already made.
 */
@Service
public final class WorkbenchMetaAcceptanceService {
    public record MetaAcceptanceContext(long handlerActor,String handlerSession,String handlerRun,
            String handlerGeneration,ObjectNode receivedMeta,long expectedAuthorityVersion) {}
    private final AgentRunService runs;
    private final WorkbenchStateRepository db;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    public WorkbenchMetaAcceptanceService(AgentRunService runs,WorkbenchStateRepository db,ObjectMapper json,PlatformTransactionManager manager){this.runs=runs;this.db=db;this.json=json;this.tx=new TransactionTemplate(manager);this.tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);}
    public void acceptMetaAndProject(MetaAcceptanceContext c){
        ObjectNode m=c.receivedMeta();WorkbenchJson.exact(m,"runtimeContractVersion","runId","attemptId","sequence","at","traceId","sessionId","operationType","engine","scope","provider","model","executionMode","resumed","deliveryMode","producerAttemptId");
        WorkbenchJson.integer(m.get("runtimeContractVersion"),1,1,"caller_context_invalid");WorkbenchJson.integer(m.get("sequence"),1,Long.MAX_VALUE,"caller_context_invalid");
        WorkbenchJson.integer(m.get("at"),0,Long.MAX_VALUE,"caller_context_invalid");WorkbenchJson.id(m.get("attemptId"));
        WorkbenchJson.text(m.get("engine"),128,"caller_context_invalid");
        WorkbenchJson.text(m.get("operationType"),64,"caller_context_invalid");
        WorkbenchJson.enumValue(m.get("executionMode"),java.util.Set.of("auto","single","manual"),"caller_context_invalid");
        WorkbenchJson.bool(m.get("resumed"));
        for(String nullable : new String[]{"provider","model"})
            if (!m.path(nullable).isNull()) WorkbenchJson.text(m.get(nullable),256,"caller_context_invalid");
        if(!"execute".equals(m.path("deliveryMode").asText())||!m.path("producerAttemptId").isNull()
                ||!c.handlerRun().equals(m.path("runId").asText())||!c.handlerSession().equals(m.path("sessionId").asText()))throw WorkbenchException.denied("caller_context_invalid");
        tx.executeWithoutResult(status->runs.acceptWorkbenchMeta(c.handlerActor(),c.handlerSession(),c.handlerRun(),c.handlerGeneration(),m,c.expectedAuthorityVersion(),payload->{
            ObjectNode control=json.valueToTree(payload.get("workbenchControl"));ObjectNode run=json.valueToTree(payload.get("workbenchRun"));
            ObjectNode task=json.valueToTree(payload.get("workbenchTaskRequest"));if(!m.path("operationType").equals(task.get("operationType"))||!m.path("executionMode").equals(run.get("executionMode")))throw WorkbenchException.fail("caller_context_invalid");
            WorkbenchJson.same(m.get("scope"),json.valueToTree(payload.get("scope")),"caller_context_invalid");
            String expectedTrace = payload.get("resumeTraceId") instanceof String resume ? resume : run.path("invokeTraceId").asText();
            if (!expectedTrace.equals(m.path("traceId").asText())) throw WorkbenchException.denied("caller_context_invalid");
            String hash=CanonicalJsonV3.hash(m),attempt=m.path("attemptId").asText(),definition=control.path("controlDefinitionId").asText(),manifest=run.path("manifestId").asText();
            var existing=db.row("SELECT metadata_json FROM agent_workbench_control_permit WHERE run_id=? AND attempt_id=? AND control_definition_id=?",c.handlerRun(),attempt,definition);
            if(existing!=null){ObjectNode old=db.tree(existing.get("metadata_json"));if(!hash.equals(old.path("acceptedMetaDataHash").asText()))throw WorkbenchException.denied("caller_context_invalid");return;}
            long now=db.now(),version=c.expectedAuthorityVersion()+1;String receiptId=WorkbenchBootstrapService.id("mr"),permitId=WorkbenchBootstrapService.id("cp"),projectionId=WorkbenchBootstrapService.id("cq");
            ObjectNode receipt=json.createObjectNode();receipt.put("receiptVersion",1);receipt.put("metaReceiptId",receiptId);receipt.put("actorUserId",c.handlerActor());receipt.put("sessionId",c.handlerSession());receipt.put("runId",c.handlerRun());
            receipt.put("attemptId",attempt);receipt.set("traceId",m.get("traceId"));receipt.put("runtimeContractVersion",1);receipt.set("sequence",m.get("sequence"));receipt.put("metaDataHash",hash);receipt.put("controlDefinitionId",definition);receipt.put("authorityVersion",version);receipt.put("acceptedAt",now);
            ObjectNode permit=json.createObjectNode();permit.put("permitVersion",1);permit.put("permitKind","control");permit.put("controlPermitId",permitId);permit.put("controlDefinitionId",definition);permit.put("metaReceiptId",receiptId);
            permit.put("actorUserId",c.handlerActor());permit.put("sessionId",c.handlerSession());permit.put("runId",c.handlerRun());permit.put("attemptId",attempt);permit.set("traceId",m.get("traceId"));permit.set("agentId",control.get("controlAgentId"));permit.set("nodeId",control.get("controlNodeId"));
            permit.put("controlProjectionId",projectionId);permit.put("controlProjectionVersion",1);permit.set("corpusViewId",run.get("corpusViewId"));permit.put("corpusVersion",1);permit.put("authorityVersion",version);permit.set("policyHash",control.get("policyHash"));permit.put("state","active");permit.put("issuedAt",now);permit.put("expiresAt",now+120000);
            ObjectNode stored=permit.deepCopy();stored.put("acceptedMetaDataHash",hash);
            db.update("INSERT INTO agent_workbench_control_permit(control_permit_id,control_definition_id,manifest_id,actor_user_id,run_id,attempt_id,accepted_meta_receipt_id,control_projection_id,authority_version,state,expires_at,metadata_json) VALUES(?,?,?,?,?,?,?,?,?,'active',TIMESTAMPADD(SECOND,120,NOW(3)),?)",permitId,definition,manifest,c.handlerActor(),c.handlerRun(),attempt,receiptId,projectionId,version,db.encode(stored));
            Map<String,Object> authority=new LinkedHashMap<>();authority.put("authorityVersion",version);authority.put("acceptedMetaReceipt",json.convertValue(receipt,Map.class));authority.put("controlPermit",json.convertValue(permit,Map.class));authority.put("registeredSystemNodes",java.util.List.of());authority.put("nodeScopes",Map.of());payload.put("workbenchAuthority",authority);
        }));
    }
}
