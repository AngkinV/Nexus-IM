package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.agent.facts.AgentMessageReader;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/** Accepted-run/control definition producer. Actual leased meta acceptance and
 * logical resolver hooks belong to T3; readonly Caller never manufactures them.
 */
@Service
public final class WorkbenchBootstrapService {
    public record Accepted(ObjectNode run,ObjectNode control,ObjectNode task,com.nexus.chat.dto.agent.WorkbenchDtos.AcceptedContext context) {}
    private final WorkbenchStateRepository db;
    private final AgentScopeService scopes;
    private final AgentMessageReader reader;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final String environment;
    private final org.springframework.beans.factory.ObjectProvider<WorkbenchRuntimePorts.AcceptedLedgerRouteResolver> ledgerRoutes;
    public WorkbenchBootstrapService(WorkbenchStateRepository db,AgentScopeService scopes,AgentMessageReader reader,
            ObjectMapper json,PlatformTransactionManager manager,org.springframework.beans.factory.ObjectProvider<WorkbenchRuntimePorts.AcceptedLedgerRouteResolver> ledgerRoutes,@Value("${agent.workbench.environment-id:}") String environment){
        this.db=db;this.scopes=scopes;this.reader=reader;this.json=json;this.tx=new TransactionTemplate(manager);this.tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);this.environment=environment;this.ledgerRoutes=ledgerRoutes;
    }
    public <T> T atomic(Supplier<T> action){return tx.execute(status->action.get());}
    public Accepted captureAcceptedRun(long actor,String session,String run,String trace,AgentSessionAndChatDtos.SessionChatRequest request){
        if(request.getWorkbench()==null||request.getAuthorizedScope()==null)throw WorkbenchException.invalid("not_object");
        reader.availability().requireReady();
        var routeOwner=ledgerRoutes.getIfAvailable();if(routeOwner==null)throw WorkbenchException.fail("caller_not_ready");var route=routeOwner.requireRegistered(actor,session,run,trace);if(route==null)throw WorkbenchException.fail("caller_not_ready");WorkbenchJson.id(json.valueToTree(route.ledgerOwnerId()));WorkbenchJson.object(route.storeIdentity(),"summary_result_invalid");
        var context=new com.nexus.chat.dto.agent.WorkbenchDtos.AcceptedContext(actor,session,run,trace,new com.nexus.chat.dto.agent.WorkbenchDtos.ParsedChatRequest(request,request.getWorkbench()),route.ledgerOwnerId(),route.storeIdentity());
        // A missing environment disables only L2. The same-run fact/result
        // chain must not acquire a fabricated environment or be disabled.
        String ownedEnvironment = environment.matches("[A-Za-z0-9_-]{1,64}") ? environment : null;
        var p=scopes.validate(actor,session,run,request.getAuthorizedScope());
        Long chosen=request.getProviderId();var provider=chosen==null?db.row("SELECT id FROM model_credentials WHERE user_id=? AND purpose='chat' AND is_default=TRUE LIMIT 1",actor):db.row("SELECT id FROM model_credentials WHERE user_id=? AND id=? AND purpose='chat'",actor,chosen);if(chosen!=null&&provider==null)throw WorkbenchException.fail("model_bundle_conflict");if(provider!=null)request.setProviderId(WorkbenchResourceGuard.number(provider.get("id"))); // Safe owned id only; no credential decryption or provider/SDK call.
        String manifest=id("mf"),definition=id("cd"),corpus=id("cv");long now=db.now();
        ObjectNode config=json.createObjectNode();config.put("configSchemaVersion","wb-safe-config-v1");
        config.put("taskSchemaVersion","wb-task-2");config.put("promptVersion","wb-prompt-1");config.put("pieceInstructionVersion","wb-piece-render-v2");
        config.put("outputSchemaVersion","wb-summary-1");config.put("outputLanguage","auto");config.put("visibilityPolicyVersion","wb-visible-text-v1");
        config.put("outputLimitPolicyVersion","wb-output-limit-v1");config.put("configHash",CanonicalJsonV3.hash(config));
        ObjectNode options=json.createObjectNode();var given=request.getOptions();
        options.put("visibility",given==null||given.getVisibility()==null?"PRIVATE_ONLY":given.getVisibility().name());
        if(given==null||given.getMaxOutputTokens()==null)options.putNull("maxOutputTokens");else options.put("maxOutputTokens",given.getMaxOutputTokens());
        options.put("temperature",given==null||given.getTemperature()==null?0.2:given.getTemperature());
        options.put("maxIterations",given==null||given.getMaxIterations()==null?6:given.getMaxIterations());
        options.put("collaborationEnabled",given!=null&&Boolean.TRUE.equals(given.getCollaborationEnabled()));
        options.put("webSearchEnabled",given!=null&&Boolean.TRUE.equals(given.getWebSearchEnabled()));
        ObjectNode task=json.createObjectNode();task.put("requestSchemaVersion","wb-task-request-v1");task.put("operationType",request.getOperationType().name());
        if (given != null && given.getReasoningEffort() != null) options.put("reasoningEffort", given.getReasoningEffort());
        task.set("goals",json.valueToTree(request.getWorkbench().goals()));task.put("historyMode",request.getWorkbench().historyMode());task.put("mediaPolicy","metadata_only");task.set("options",options);
        ObjectNode semantic=semantic(p);String scopeHash=CanonicalJsonV3.hash(semantic);
        ObjectNode record=json.valueToTree(request.getWorkbench());if (ownedEnvironment == null) record.putNull("environmentId"); else record.put("environmentId",ownedEnvironment);record.put("storageZone",reader.availability().storageZone().getId());
        record.put("manifestId",manifest);record.put("corpusViewId",corpus);record.set("configRef",config.deepCopy());
        record.put("userTaskSha256",WorkbenchCrypto.sha(request.getInput()));
        var snapshots=json.createArrayNode();
        var range=boundaryRange(p.timeRange(),request.getWorkbench().historyMode(),now);
        for(long chat:p.chatIds()){
            // Empty newly-created chats are initialized by this owned accepted
            // producer; existing versions are never reset by the bootstrap.
            db.update("INSERT IGNORE INTO agent_fact_chat_versions(chat_id,append_version,mutation_version,last_message_id,deleted,updated_at) VALUES(?,0,0,0,FALSE,NOW(3))",chat);
            var version=db.row("SELECT append_version,mutation_version,deleted FROM agent_fact_chat_versions WHERE chat_id=? FOR UPDATE",chat);
            if(version==null||WorkbenchResourceGuard.expired(version.get("deleted")))throw WorkbenchException.unavailable("reader_config_invalid");
            long watermark=db.number("SELECT COALESCE(MAX(id),0) FROM messages WHERE chat_id=?",chat);String snapshot=id("ss");
            ObjectNode snap=json.createObjectNode();snap.put("snapshotId",snapshot);snap.put("manifestId",manifest);snap.put("runId",run);snap.put("sessionId",session);
            snap.put("snapshotSeq",1);snap.put("actorId",actor);snap.put("scopeKey",p.scopeKey());snap.put("sessionGeneration",p.sessionGeneration());snap.put("bindingVersion",p.bindingVersion());snap.put("authorizationVersion",p.authorizationVersion());
            snap.put("chatId",chat);snap.put("watermark",watermark);snap.put("boundaryAt",now);snap.put("storageTimeZone",reader.availability().storageZone().getId());snap.put("expiresAt",now+604800000);
            snap.put("appendVersion",WorkbenchResourceGuard.number(version.get("append_version")));snap.put("mutationVersion",WorkbenchResourceGuard.number(version.get("mutation_version")));
            snap.put("boundaryWatermark",watermark);
            snap.set("boundaryTimeRange",json.valueToTree(range));
            snap.put("boundaryCreatedAt",now);snap.put("sourceRunId",run);
            snap.put("readerConfigVersion","wb-reader-1");
            snapshots.add(snap);
            db.update("INSERT INTO agent_workbench_manifest_chat(manifest_id,chat_id,boundary_watermark,boundary_from,boundary_to,boundary_created_at,source_run_id,latest_snapshot_seq) VALUES(?,?,?,?,?,NOW(3),?,1)",
                    manifest,chat,watermark,range.fromLocal(reader.availability().storageZone()),range.toLocal(reader.availability().storageZone()),run);
            db.update("INSERT INTO agent_workbench_snapshot(snapshot_id,manifest_id,chat_id,snapshot_seq,actor_user_id,session_id,run_id,scope_key,session_generation,binding_version,authorization_version,boundary_watermark,boundary_from,boundary_to,storage_zone,append_version,mutation_version,state,created_at,expires_at,metadata_json) VALUES(?,?,?,1,?,?,?,?,?,?,?,?,?,?,?, ?,?,'valid',NOW(3),TIMESTAMPADD(DAY,7,NOW(3)),?)",
                    snapshot,manifest,chat,actor,session,run,p.scopeKey(),p.sessionGeneration(),p.bindingVersion(),p.authorizationVersion(),watermark,
                    range.fromLocal(reader.availability().storageZone()),range.toLocal(reader.availability().storageZone()),reader.availability().storageZone().getId(),version.get("append_version"),version.get("mutation_version"),db.encode(snap));
        }
        record.set("snapshots",snapshots);
        db.update("INSERT INTO agent_workbench_manifest(manifest_id,actor_user_id,session_id,run_id,scope_identity_hash,state,job_status,created_at,expires_at,metadata_json) VALUES(?,?,?,?,?,'open','running',NOW(3),TIMESTAMPADD(DAY,7,NOW(3)),?)",manifest,actor,session,run,scopeHash,db.encode(record));
        String snapshotHash=CanonicalJsonV3.hash(snapshots);
        db.update("INSERT INTO agent_workbench_fact_view(view_id,manifest_id,actor_user_id,environment_id,parent_semantic_scope_hash,snapshot_set_hash,view_hash,view_version,state,expires_at) VALUES(?,?,?,?,?,?,?,1,'valid',TIMESTAMPADD(DAY,7,NOW(3)))",corpus,manifest,actor,ownedEnvironment,scopeHash,snapshotHash,snapshotHash);
        ObjectNode control=json.createObjectNode();control.put("definitionVersion",1);control.put("controlDefinitionId",definition);control.put("actorUserId",actor);control.put("sessionId",session);control.put("runId",run);
        control.put("controlNodeId","coordinator-0");control.put("controlAgentId","coordinator");control.put("nodePolicyKind","control");control.put("policyVersion","wb-control-1");
        control.set("authorizationScope",semantic);control.putNull("dataReadScope");control.put("rawRead",false);control.put("modelDispatch",false);
        control.set("allowedAccessKinds",json.valueToTree(java.util.List.of("caller.control-confirm","manifest.open-existing","manifest.validate","manifest.coverage","manifest.account","role.system-resolve","role.logical-resolve","leases.acquire","leases.renew","refs.pin","refs.renew")));
        control.put("manifestId",manifest);control.put("configHash",config.path("configHash").asText());control.put("catalogVersion","wb-role-catalog-v1");control.set("safeConfig",config);control.set("taskRequest",task);control.put("createdAt",now);control.put("expiresAt",now+604800000);
        ObjectNode policy=json.createObjectNode();policy.set("allowedAccessKinds",control.get("allowedAccessKinds"));policy.put("rawRead",false);policy.put("modelDispatch",false);control.put("policyHash",CanonicalJsonV3.hash(policy));
        // No attempt/trace/node permission is guessed here. T3 passes real
        // accepted meta to the explicit owner hook before creating any permit.
        record.put("invokeTraceId",trace);ObjectNode acceptedRoute=json.createObjectNode();acceptedRoute.put("actorUserId",actor);acceptedRoute.put("sessionId",session);acceptedRoute.put("runId",run);acceptedRoute.put("invokeTraceId",trace);acceptedRoute.put("ledgerOwnerId",context.ledgerOwnerId());acceptedRoute.set("storeIdentity",context.storeIdentity());record.set("acceptedLedgerRoute",acceptedRoute); // Full validatedRequest remains the actual typed context/original run payload, not a second input copy.
        ObjectNode bootstrap=json.createObjectNode();bootstrap.put("version",2);bootstrap.put("catalogVersion","wb-role-catalog-v1");
        if(request.getProviderId()==null)bootstrap.putNull("defaultProviderId");else bootstrap.put("defaultProviderId",request.getProviderId());
        var capabilities=json.createArrayNode();for(Long profile:request.getWorkbench().roleProfileIds()){
            var owned=db.row("SELECT id,version,role FROM agent_role_profiles WHERE id=? AND owner_user_id=? AND enabled=TRUE",profile,actor);
            if(owned==null)throw WorkbenchException.fail("profile_not_found");ObjectNode capability=json.createObjectNode();capability.put("profileId",profile);capability.put("profileVersion",WorkbenchResourceGuard.number(owned.get("version")));capability.put("role",(String)owned.get("role"));capabilities.add(capability);
        }
        bootstrap.set("capabilities",capabilities);bootstrap.set("configHash",config.get("configHash"));bootstrap.put("manifestId",manifest);bootstrap.set("controlDefinition",control.deepCopy());record.set("bootstrap",bootstrap);
        return new Accepted(record,control,task,context);
    }
    public static ObjectNode semantic(com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope s){
        ObjectMapper j=new ObjectMapper();ObjectNode n=j.createObjectNode();n.set("chatIds",j.valueToTree(s.chatIds().stream().sorted().toList()));n.set("contactUserIds",j.valueToTree(s.contactUserIds().stream().sorted().toList()));
        if(s.timeRange().fromInclusive()==null)n.putNull("fromInclusiveMs");else n.put("fromInclusiveMs",s.timeRange().fromInclusive().toEpochMilli());
        if(s.timeRange().toExclusive()==null)n.putNull("toExclusiveMs");else n.put("toExclusiveMs",s.timeRange().toExclusive().toEpochMilli());
        n.put("timeZone",s.timeRange().timeZone());n.put("visibilityPolicyVersion","wb-visible-text-v1");return n;
    }
    private static com.nexus.chat.service.agent.scope.ScopeDtos.TimeRange boundaryRange(com.nexus.chat.service.agent.scope.ScopeDtos.TimeRange parent,String history,long now) {
        java.time.Instant from=parent.fromInclusive(),to=parent.toExclusive();
        if("day1".equals(history)||"day7".equals(history)) {
            var lower=java.time.Instant.ofEpochMilli(now-("day1".equals(history)?86400000L:604800000L));
            var upper=java.time.Instant.ofEpochMilli(now);
            if(from==null||from.isBefore(lower))from=lower;
            if(to==null||to.isAfter(upper))to=upper;
        }
        if(from!=null&&to!=null&&!from.isBefore(to))throw WorkbenchException.fail("bad_time_range");
        return new com.nexus.chat.service.agent.scope.ScopeDtos.TimeRange(from,to,parent.timeZone());
    }
    public static String id(String prefix){return prefix+"_"+UUID.randomUUID().toString().replace("-","");}
}
