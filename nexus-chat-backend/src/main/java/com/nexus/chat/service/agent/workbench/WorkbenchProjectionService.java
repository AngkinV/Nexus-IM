package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.repository.agent.WorkbenchMessageQueryRepository;
import com.nexus.chat.service.agent.facts.AgentMessageReader;
import com.nexus.chat.service.agent.AgentRunService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** T1 owned projection producer called after the real T3 resolver. Full logical
 * nodes/refs/parent DAG and scopeBindings are independently validated here.
 * Runtime locators never replace the complete semantic node in plan hashing. */
@Service
public final class WorkbenchProjectionService {
    private final WorkbenchStateRepository db;
    private final WorkbenchResourceGuard guard;
    private final AgentScopeService scopes;
    private final AgentRunService runs;
    private final TransactionTemplate tx;
    private final WorkbenchProjectionSourceGate sourceGate;
    public WorkbenchProjectionService(WorkbenchStateRepository db,WorkbenchResourceGuard guard,AgentScopeService scopes,AgentRunService runs,WorkbenchMessageQueryRepository facts,AgentMessageReader reader,PlatformTransactionManager manager){this.db=db;this.guard=guard;this.scopes=scopes;this.runs=runs;this.sourceGate=new WorkbenchProjectionSourceGate(db,facts,reader);this.tx=new TransactionTemplate(manager);this.tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);}
    /** Server-owned verified fixed-frame digests computed via TaskSemanticMapper#buildFixedFrame. */
    public record VerifiedFrameBindings(Map<String,String> fixedFrameDigestsByNodeId){
        public VerifiedFrameBindings{
            if(fixedFrameDigestsByNodeId==null)throw WorkbenchException.fail("task_params_mismatch");
            Map<String,String> copy=new java.util.LinkedHashMap<>();
            for(var e:fixedFrameDigestsByNodeId.entrySet()){
                if(e.getKey()==null||!e.getKey().matches("[A-Za-z0-9_-]{1,64}")
                        ||e.getValue()==null||!e.getValue().matches("[a-f0-9]{64}"))throw WorkbenchException.fail("task_params_mismatch");
                copy.put(e.getKey(),e.getValue());
            }
            fixedFrameDigestsByNodeId=java.util.Collections.unmodifiableMap(copy);
        }
        public static VerifiedFrameBindings empty(){return new VerifiedFrameBindings(Map.of());}
        public String requireDigest(String nodeId){
            String digest=fixedFrameDigestsByNodeId.get(nodeId);
            if(digest==null)throw WorkbenchException.fail("task_params_mismatch");
            return digest;
        }
    }
    public ObjectNode approveResolvedPlan(WorkbenchResourceGuard.Context control,ObjectNode request,JsonNode resolvedSemanticBindings){
        return approveResolvedPlan(control,request,resolvedSemanticBindings,VerifiedFrameBindings.empty());
    }
    public ObjectNode approveResolvedPlan(WorkbenchResourceGuard.Context control,ObjectNode request,JsonNode resolvedSemanticBindings,VerifiedFrameBindings frameBindings){
        if(frameBindings==null)throw WorkbenchException.fail("task_params_mismatch");
        String phase=WorkbenchJson.text(request.get("planPhase"),16,"bad_plan_node");if(!Set.of("system","logical").contains(phase)||!"wb-logical-v3".equals(request.path("planSchemaVersion").asText()))throw WorkbenchException.fail("bad_plan_node");guard.recheck(control,"system".equals(phase)?"role.system-resolve":"role.logical-resolve");
        ArrayNode nodes=normalize(request.get("nodes"),control,phase);ObjectNode plan=db.mapper().createObjectNode();plan.put("planSchemaVersion","wb-logical-v3");plan.put("planPhase",phase);plan.set("nodes",nodes);String hash=CanonicalJsonV3.hash(plan);if(!hash.equals(WorkbenchJson.hash(request.get("planHash"))))throw WorkbenchException.fail("plan_hash_mismatch");
        Map<String,ScopeDtos.AuthorizedScope> child=new HashMap<>();for(var binding:WorkbenchJson.array(request.get("scopeBindings"),8,"bad_plan_node")){WorkbenchJson.exact(binding,"nodeId","scope");WorkbenchEnvelopes.strictScope(binding.get("scope"));String node=WorkbenchJson.id(binding.get("nodeId"));var s=db.mapper().convertValue(binding.get("scope"),ScopeDtos.AuthorizedScope.class);scopes.validate(control.caller().actorUserId(),control.caller().sessionId(),control.caller().runId(),s);if(child.putIfAbsent(node,s)!=null)throw WorkbenchException.fail("bad_plan_node");}
        Map<String,ObjectNode> semantics=new HashMap<>();for(var s:WorkbenchJson.array(resolvedSemanticBindings,8,"bad_plan_node")){ObjectNode semantic=WorkbenchJson.object(s,"bad_plan_node").deepCopy();String node=WorkbenchJson.id(s.get("nodeId"));if(semantics.putIfAbsent(node,semantic)!=null)throw WorkbenchException.fail("bad_plan_node");}
        if(child.size()!=nodes.size()||semantics.size()!=nodes.size())throw WorkbenchException.fail("bad_plan_node");
        for(var n:nodes){String id=n.path("nodeId").asText();if(!child.containsKey(id)||!semantics.containsKey(id))throw WorkbenchException.fail("bad_plan_node");WorkbenchJson.same(WorkbenchBootstrapService.semantic(child.get(id)),n.get("readScope"),"projection_scope_denied");validateSemanticBinding(control,(ObjectNode)n,semantics.get(id),phase,frameBindings);}
        return tx.execute(status->{guard.recheck(control,"system".equals(phase)?"role.system-resolve":"role.logical-resolve");ObjectNode metadata=lockOwnedManifestMetadata(control);if("logical".equals(phase)&&metadata.hasNonNull("planHash")&&!hash.equals(metadata.path("planHash").asText()))throw WorkbenchException.fail("plan_hash_mismatch");ObjectNode existingBudgets=readValidatedManifestBudgetMap(control,metadata);boolean budgetsChanged=false;ArrayNode semanticHashes=db.mapper().createArrayNode();ArrayNode effectiveSemantics=db.mapper().createArrayNode();for(var n:nodes){String nodeId=n.path("nodeId").asText();ObjectNode semantic=semantics.get(nodeId);String kind=semantic.path("nodePolicyKind").asText();if("fact_only".equals(kind)){if(existingBudgets.has(nodeId)||frameBindings.fixedFrameDigestsByNodeId().containsKey(nodeId))throw WorkbenchException.fail("task_params_mismatch");}else{String expectedFrameDigest=frameBindings.requireDigest(nodeId);ObjectNode incoming=WorkbenchJson.object(semantic.get("budgetMaterial"),"task_params_mismatch");var verifiedIncoming=validateBudgetForSemantic(control,semantic,incoming,expectedFrameDigest);if(existingBudgets.has(nodeId)){ObjectNode persisted=WorkbenchJson.object(existingBudgets.get(nodeId),"task_params_mismatch");var verifiedPersisted=validateBudgetForSemantic(control,semantic,persisted,expectedFrameDigest);WorkbenchBudgetMaterialValidator.requireEquivalentForFirstWriter(verifiedPersisted,verifiedIncoming);semantic.set("budgetMaterial",persisted.deepCopy());}else{existingBudgets.set(nodeId,incoming.deepCopy());budgetsChanged=true;}}ObjectNode row=db.mapper().createObjectNode();for(String key:new String[]{"nodeId","role","profileId","profileVersion","providerId","providerAdapter","model","modelSettingsHash","promptSha256","skillsHash","toolSchemaHash"})row.set(key,semantic.get(key));semanticHashes.add(row);effectiveSemantics.add(semantic.deepCopy());}String nodeBindingsHash=CanonicalJsonV3.hash(semanticHashes);String view=metadata.path("corpusViewId").asText();var locked=sourceGate.lock(control,view,child,nodes);var v=db.row("SELECT view_id,view_version,manifest_id,actor_user_id,state,CAST(UNIX_TIMESTAMP(expires_at)*1000 AS UNSIGNED) AS expires_ms FROM agent_workbench_fact_view WHERE view_id=? AND manifest_id=? AND actor_user_id=? FOR UPDATE",view,control.authority().path("manifestId").asText(),control.caller().actorUserId());if(v==null)throw WorkbenchException.fail("bootstrap_incomplete");sourceGate.fresh(control,locked,v);
            // Recheck retains the same original parent corpus and refreshes its
            // snapshot/version binding; no child manufactures a new parent.
            var snapshotIds=sourceGate.snapshotIds(locked);String snapshotHash=CanonicalJsonV3.hash(snapshotIds);db.update("UPDATE agent_workbench_fact_view SET snapshot_set_hash=?,view_hash=?,state='valid' WHERE view_id=?",snapshotHash,snapshotHash,view);
            ArrayNode bindings=db.mapper().createArrayNode();for(var node:nodes){String nodeId=node.path("nodeId").asText();var scope=child.get(nodeId);scopes.validate(control.caller().actorUserId(),control.caller().sessionId(),control.caller().runId(),scope);ObjectNode semantic=semantics.get(nodeId);String kind=semantic.path("nodePolicyKind").asText();if("system".equals(phase)&&!"system".equals(kind)||"logical".equals(phase)&&!Set.of("data","result_only","fact_only").contains(kind))throw WorkbenchException.fail("projection_scope_denied");ObjectNode policy=policy(kind);String policyHash=CanonicalJsonV3.hash(policy),scopeHash=CanonicalJsonV3.hash(node.get("readScope"));ObjectNode partition=db.mapper().createObjectNode();partition.put("actorUserId",control.caller().actorUserId());partition.put("runId",control.caller().runId());partition.put("parentGrantId",control.parent().grantId());partition.put("authorizationVersion",control.parent().authorizationVersion());partition.put("bindingVersion",control.parent().bindingVersion());partition.put("sessionGeneration",control.parent().sessionGeneration());partition.put("childScopeKey",scope.scopeKey());partition.put("readPolicyHash",policyHash);String partitionHash=CanonicalJsonV3.hash(partition);var old=db.row("SELECT projection_id,projection_version,owned_node_json,safe_runtime_json FROM agent_workbench_node_projection WHERE corpus_view_id=? AND runtime_node_id=? AND attempt_id=? AND child_scope_key=? FOR UPDATE",view,nodeId,control.caller().attemptId(),scope.scopeKey());sourceGate.fresh(control,locked,v);String projection=old==null?WorkbenchBootstrapService.id("pr"):(String)old.get("projection_id");long version=old==null?1:WorkbenchResourceGuard.number(old.get("projection_version"));if(old!=null){WorkbenchJson.same(db.tree(old.get("owned_node_json")),node,"plan_hash_mismatch");ObjectNode oldSemantic=db.tree(old.get("safe_runtime_json"));if(!"fact_only".equals(kind)){if(!oldSemantic.hasNonNull("budgetMaterial"))throw WorkbenchException.fail("task_params_mismatch");WorkbenchBudgetMaterialValidator.validateStrict(oldSemantic.get("budgetMaterial"));}WorkbenchJson.same(oldSemantic,semantic,"task_params_mismatch");}
                ObjectNode binding=db.mapper().createObjectNode();binding.put("bindingVersion",1);binding.put("permitKind","system".equals(kind)?"system":"data");binding.put("nodePolicyKind",kind);binding.put("nodeId",nodeId);binding.put("agentId",node.path("role").asText());binding.put("projectionId",projection);binding.put("projectionVersion",version);binding.put("corpusViewId",view);binding.put("corpusVersion",WorkbenchResourceGuard.number(v.get("view_version")));binding.put("manifestId",control.authority().path("manifestId").asText());binding.put("actorUserId",control.caller().actorUserId());binding.put("runId",control.caller().runId());binding.put("attemptId",control.caller().attemptId());binding.set("validatedChildScope",db.mapper().valueToTree(scope));binding.put("childSemanticScopeHash",scopeHash);binding.put("authorizationPartitionHash",partitionHash);binding.put("policyHash",policyHash);binding.put("authorityVersion",control.authority().path("authorityVersion").asLong());binding.put("nodeBindingsHash",nodeBindingsHash);binding.put("issuedAt",db.now());binding.put("expiresAt",db.now()+120000);
                db.update("INSERT INTO agent_workbench_node_projection(projection_id,corpus_view_id,actor_user_id,run_id,attempt_id,runtime_node_id,child_scope_key,validated_child_scope_json,child_semantic_scope_hash,read_policy_hash,authorization_partition_hash,projection_kind,projection_version,accepted_meta_receipt_id,policy_json,owned_node_json,safe_runtime_json,state,expires_at,metadata_json) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'active',TIMESTAMPADD(SECOND,120,NOW(3)),?) ON DUPLICATE KEY UPDATE state='active',expires_at=VALUES(expires_at),metadata_json=VALUES(metadata_json)",projection,view,control.caller().actorUserId(),control.caller().runId(),control.caller().attemptId(),nodeId,scope.scopeKey(),db.encode(scope),scopeHash,policyHash,partitionHash,binding.path("permitKind").asText(),version,control.authority().path("acceptedMetaReceipt").path("metaReceiptId").asText(),db.encode(policy),db.encode(node),db.encode(semantic),db.encode(binding));bindings.add(binding);}
            sourceGate.fresh(control,locked,v);if(budgetsChanged)metadata.set("budgetMaterials",existingBudgets);if("logical".equals(phase)){metadata.put("planHash",hash);metadata.put("nodeBindingsHash",nodeBindingsHash);metadata.set("workbenchPlan",plan);db.update("UPDATE agent_workbench_manifest SET metadata_json=? WHERE manifest_id=?",db.encode(metadata),control.authority().path("manifestId").asText());runs.publishWorkbenchPlan(control.caller(),plan,nodeBindingsHash,bindings);}else if(budgetsChanged){db.update("UPDATE agent_workbench_manifest SET metadata_json=? WHERE manifest_id=?",db.encode(metadata),control.authority().path("manifestId").asText());}
            sourceGate.finish(control,locked,v);ObjectNode out=db.mapper().createObjectNode();out.put("planHash",hash);out.put("nodeBindingsHash",nodeBindingsHash);out.set("bindings",bindings);out.set("effectiveSemantics",effectiveSemantics);return out;});
    }
    /** Owned recovery reader for persisted manifest budget materials; runs in-tx with guard rechecks and FOR UPDATE. */
    public Map<String,ObjectNode> loadOwnedBudgetMaterials(WorkbenchResourceGuard.Context control){
        return loadOwnedBudgetMaterials(control,"manifest.validate");
    }
    public Map<String,ObjectNode> loadOwnedBudgetMaterials(WorkbenchResourceGuard.Context control,String access){
        if(access==null||access.isBlank())throw WorkbenchException.fail("task_params_mismatch");
        return tx.execute(status->{
            guard.recheck(control,access);
            ObjectNode metadata=lockOwnedManifestMetadata(control);
            ObjectNode budgets=readValidatedManifestBudgetMap(control,metadata);
            Map<String,ObjectNode> out=new java.util.LinkedHashMap<>();
            budgets.fields().forEachRemaining(e->out.put(e.getKey(),(ObjectNode)e.getValue().deepCopy()));
            guard.recheck(control,access);
            return java.util.Collections.unmodifiableMap(out);
        });
    }
    private ObjectNode lockOwnedManifestMetadata(WorkbenchResourceGuard.Context control){
        if(control==null||control.authority()==null||control.caller()==null)throw WorkbenchException.fail("manifest_foreign");
        var m=db.row("SELECT actor_user_id,session_id,run_id,metadata_json FROM agent_workbench_manifest WHERE manifest_id=? AND actor_user_id=? AND session_id=? AND run_id=? FOR UPDATE",control.authority().path("manifestId").asText(),control.caller().actorUserId(),control.caller().sessionId(),control.caller().runId());
        if(m==null)throw WorkbenchException.fail("manifest_foreign");
        if(m.get("actor_user_id")!=null&&WorkbenchResourceGuard.number(m.get("actor_user_id"))!=control.caller().actorUserId()
                ||m.get("session_id")!=null&&!control.caller().sessionId().equals(String.valueOf(m.get("session_id")))
                ||m.get("run_id")!=null&&!control.caller().runId().equals(String.valueOf(m.get("run_id"))))throw WorkbenchException.fail("manifest_foreign");
        Object rawMeta=m.get("metadata_json");
        if(!(rawMeta instanceof String text)||text.isBlank())throw WorkbenchException.fail("task_params_mismatch");
        try{return db.tree(text);}
        catch(WorkbenchException ex){throw WorkbenchException.fail("task_params_mismatch");}
    }
    private ObjectNode readValidatedManifestBudgetMap(WorkbenchResourceGuard.Context control,ObjectNode metadata){
        if(!metadata.has("budgetMaterials"))return db.mapper().createObjectNode();
        JsonNode raw=metadata.get("budgetMaterials");
        if(raw==null||!raw.isObject())throw WorkbenchException.fail("task_params_mismatch");
        ObjectNode out=db.mapper().createObjectNode();
        raw.fields().forEachRemaining(e->{
            WorkbenchJson.id(db.mapper().getNodeFactory().textNode(e.getKey()));
            var verified=WorkbenchBudgetMaterialValidator.validateStrict(e.getValue());
            if(verified.ownerUserId()!=control.caller().actorUserId()
                    ||!verified.sessionId().equals(control.caller().sessionId())
                    ||!verified.runId().equals(control.caller().runId()))throw WorkbenchException.fail("task_params_mismatch");
            out.set(e.getKey(),e.getValue().deepCopy());
        });
        return out;
    }
    private void validateSemanticBinding(WorkbenchResourceGuard.Context control,ObjectNode node,ObjectNode semantic,String phase,VerifiedFrameBindings frameBindings){
        WorkbenchJson.keys(semantic,Set.of("nodeId","role","taskInputHash","profileId","profileVersion","providerId","providerAdapter","model","modelSettings","modelSettingsHash","promptSha256","skillsHash","toolSchemaHash","configHash","outputLimitPolicyVersion","nodePolicyKind","actualOutputLimit","budgetMaterial"),Set.of("nodeId","role","taskInputHash","profileId","profileVersion","providerId","providerAdapter","model","modelSettings","modelSettingsHash","promptSha256","skillsHash","toolSchemaHash","configHash","outputLimitPolicyVersion","nodePolicyKind","actualOutputLimit"));
        if(!semantic.path("taskInputHash").equals(node.get("taskInputHash"))||!semantic.path("role").equals(node.get("role"))||!semantic.path("profileId").equals(node.get("profileId")))throw WorkbenchException.fail("task_params_mismatch");
        String kind=WorkbenchJson.text(semantic.get("nodePolicyKind"),16,"task_params_mismatch");
        if("system".equals(phase)&&!"system".equals(kind)||"logical".equals(phase)&&!Set.of("data","result_only","fact_only").contains(kind))throw WorkbenchException.fail("projection_scope_denied");
        ObjectNode settings=WorkbenchJson.object(semantic.get("modelSettings"),"task_params_mismatch");
        WorkbenchJson.exact(settings,"temperature");
        if(!settings.path("temperature").isNumber()||!Double.isFinite(settings.path("temperature").asDouble())||settings.path("temperature").asDouble()<0||settings.path("temperature").asDouble()>2)throw WorkbenchException.fail("task_params_mismatch");
        String nodeId=node.path("nodeId").asText();
        if("fact_only".equals(kind)){
            if(semantic.has("budgetMaterial")||frameBindings.fixedFrameDigestsByNodeId().containsKey(nodeId))throw WorkbenchException.fail("task_params_mismatch");
            if(!CanonicalJsonV3.hash(settings).equals(semantic.path("modelSettingsHash").asText()))throw WorkbenchException.fail("task_params_mismatch");
            return;
        }
        if(!semantic.hasNonNull("budgetMaterial"))throw WorkbenchException.fail("task_params_mismatch");
        validateBudgetForSemantic(control,semantic,semantic.get("budgetMaterial"),frameBindings.requireDigest(nodeId));
    }
    private WorkbenchBudgetMaterialValidator.VerifiedBudgetMaterial validateBudgetForSemantic(WorkbenchResourceGuard.Context control,ObjectNode semantic,JsonNode budgetNode,String expectedFrameDigest){
        String[] profile=WorkbenchBudgetMaterialValidator.expectedProfileIdentity(semantic);
        long providerId=WorkbenchJson.integer(semantic.get("providerId"),1,Long.MAX_VALUE,"task_params_mismatch");
        String adapter=WorkbenchJson.text(semantic.get("providerAdapter"),64,"task_params_mismatch");
        String model=WorkbenchJson.text(semantic.get("model"),128,"task_params_mismatch");
        int actualOutput=(int)WorkbenchJson.integer(semantic.get("actualOutputLimit"),1,WorkbenchBudgetProperties.MAX_FINITE_OUTPUT_TOKENS,"task_params_mismatch");
        ObjectNode settings=WorkbenchJson.object(semantic.get("modelSettings"),"task_params_mismatch");
        String settingsHash=WorkbenchJson.hash(semantic.get("modelSettingsHash"),"task_params_mismatch");
        return WorkbenchBudgetMaterialValidator.validateForSemanticBinding(budgetNode,new WorkbenchBudgetMaterialValidator.ExpectedNodeBinding(
                control.caller().actorUserId(),control.caller().sessionId(),control.caller().runId(),
                providerId,adapter,model,profile[0],profile[1],
                actualOutput,expectedFrameDigest,settings,settingsHash));
    }
    private ArrayNode normalize(JsonNode proposals,WorkbenchResourceGuard.Context control,String phase){
        List<ObjectNode> nodes=new ArrayList<>();for(var n:WorkbenchJson.array(proposals,8,"bad_plan_node")){ObjectNode node=WorkbenchJson.object(n,"bad_plan_node").deepCopy();WorkbenchJson.exact(node,"nodeId","role","goal","parentIds","inputRefs","required","profileId","expectedProfileVersion","taskInputHash","readScope");WorkbenchJson.id(node.get("nodeId"));String role=WorkbenchJson.text(node.get("role"),32,"bad_plan_node");if("system".equals(phase)){if(!"planner".equals(role)||!Set.of("planner-0","planner-repair-1").contains(node.path("nodeId").asText()))throw WorkbenchException.fail("bad_plan_node");}else if(!Set.of("fact","summary","todo","reply","review","synth").contains(role))throw WorkbenchException.fail("bad_plan_node");WorkbenchJson.text(node.get("goal"),8192,"bad_plan_node");WorkbenchJson.bool(node.get("required"));for(String key:new String[]{"profileId","expectedProfileVersion"})if(!node.path(key).isNull())WorkbenchJson.integer(node.get(key),1,Long.MAX_VALUE,"bad_role_profile");semanticScope(node.get("readScope"),control.parent());ArrayNode parents=db.mapper().createArrayNode();List<String> ids=new ArrayList<>();for(var id:WorkbenchJson.array(node.get("parentIds"),8,"bad_plan_node"))ids.add(WorkbenchJson.id(id));ids.stream().distinct().sorted().forEach(parents::add);node.set("parentIds",parents);List<JsonNode> refs=new ArrayList<>();for(var ref:WorkbenchJson.array(node.get("inputRefs"),32,"bad_plan_node")){String kind=WorkbenchJson.text(ref.get("kind"),32,"bad_plan_node");switch(kind){case "corpus"->{WorkbenchJson.exact(ref,"kind","readScope");semanticScope(ref.get("readScope"),control.parent());if(!within(ref.get("readScope"),node.get("readScope")))throw WorkbenchException.fail("input_scope_denied");}case "user_task"->{WorkbenchJson.exact(ref,"kind","taskSha256");if(!control.authority().path("workbenchRun").path("userTaskSha256").equals(ref.get("taskSha256")))throw WorkbenchException.fail("task_params_mismatch");}case "node_result"->{WorkbenchJson.exact(ref,"kind","nodeId","outputSchemaVersion");WorkbenchJson.id(ref.get("nodeId"));WorkbenchJson.text(ref.get("outputSchemaVersion"),32,"bad_plan_node");}default->throw WorkbenchException.fail("bad_plan_node");}refs.add(ref);}
            refs=refs.stream().distinct().sorted(Comparator.comparing((JsonNode r)->r.path("kind").asText()).thenComparing(CanonicalJsonV3::text)).toList();ArrayNode normalized=db.mapper().createArrayNode();refs.forEach(normalized::add);node.set("inputRefs",normalized);ObjectNode task=db.mapper().createObjectNode();task.set("userTaskSha256",control.authority().path("workbenchRun").get("userTaskSha256"));task.set("goal",node.get("goal"));task.set("inputRefs",normalized);task.set("readScope",node.get("readScope"));if(!CanonicalJsonV3.hash(task).equals(WorkbenchJson.hash(node.get("taskInputHash"))))throw WorkbenchException.fail("task_params_mismatch");nodes.add(node);}
        nodes.sort(Comparator.comparing(n->n.path("nodeId").asText()));Map<String,ObjectNode> byId=new HashMap<>();for(var n:nodes)if(byId.putIfAbsent(n.path("nodeId").asText(),n)!=null)throw WorkbenchException.fail("bad_plan_node");for(var n:nodes){for(var parent:n.path("parentIds"))if(!byId.containsKey(parent.asText())||n.path("nodeId").asText().equals(parent.asText()))throw WorkbenchException.fail("bad_plan_node");Set<String> declared=new HashSet<>();for(var ref:n.path("inputRefs"))if("node_result".equals(ref.path("kind").asText()))declared.add(ref.path("nodeId").asText());Set<String> parents=new HashSet<>();n.path("parentIds").forEach(p->parents.add(p.asText()));if(!declared.equals(parents))throw WorkbenchException.fail("bad_plan_node");visit(n.path("nodeId").asText(),byId,new HashSet<>(),new HashSet<>());}
        if("logical".equals(phase)&&nodes.isEmpty())throw WorkbenchException.fail("bad_plan_node");ArrayNode out=db.mapper().createArrayNode();nodes.forEach(out::add);return out;
    }
    private void visit(String id,Map<String,ObjectNode> nodes,Set<String> visiting,Set<String> done){if(done.contains(id))return;if(!visiting.add(id))throw WorkbenchException.fail("bad_plan_node");for(var p:nodes.get(id).path("parentIds"))visit(p.asText(),nodes,visiting,done);visiting.remove(id);done.add(id);}
    public static boolean within(JsonNode child,JsonNode parent){Set<Long> chats=new HashSet<>(),users=new HashSet<>();parent.path("chatIds").forEach(n->chats.add(n.asLong()));parent.path("contactUserIds").forEach(n->users.add(n.asLong()));for(var n:child.path("chatIds"))if(!chats.contains(n.asLong()))return false;for(var n:child.path("contactUserIds"))if(!users.contains(n.asLong()))return false;return (parent.path("fromInclusiveMs").isNull()||!child.path("fromInclusiveMs").isNull()&&child.path("fromInclusiveMs").asLong()>=parent.path("fromInclusiveMs").asLong())&&(parent.path("toExclusiveMs").isNull()||!child.path("toExclusiveMs").isNull()&&child.path("toExclusiveMs").asLong()<=parent.path("toExclusiveMs").asLong())&&child.path("visibilityPolicyVersion").equals(parent.path("visibilityPolicyVersion"));}
    private void semanticScope(JsonNode n,ScopeDtos.AuthorizedScope parent){WorkbenchJson.exact(n,"chatIds","contactUserIds","fromInclusiveMs","toExclusiveMs","timeZone","visibilityPolicyVersion");for(String k:new String[]{"chatIds","contactUserIds"}){WorkbenchJson.uniqueIds(n.get(k),8);long prior=0;for(var id:n.get(k)){if(id.asLong()<=prior)throw WorkbenchException.fail("bad_plan_node");prior=id.asLong();}}for(String k:new String[]{"fromInclusiveMs","toExclusiveMs"})if(!n.path(k).isNull())WorkbenchJson.integer(n.get(k),Long.MIN_VALUE,Long.MAX_VALUE,"bad_time_range");if(n.hasNonNull("fromInclusiveMs")&&n.hasNonNull("toExclusiveMs")&&n.path("fromInclusiveMs").asLong()>=n.path("toExclusiveMs").asLong())throw WorkbenchException.fail("bad_time_range");WorkbenchJson.text(n.get("visibilityPolicyVersion"),64,"bad_plan_node");String zone=WorkbenchJson.text(n.get("timeZone"),128,"missing_timezone");if(!ZoneId.getAvailableZoneIds().contains(zone)||!within(n,WorkbenchBootstrapService.semantic(parent)))throw WorkbenchException.fail("input_scope_denied");}
    private ObjectNode policy(String kind){ObjectNode p=db.mapper().createObjectNode();boolean raw=Set.of("data","fact_only").contains(kind);p.put("rawRead",raw);p.put("modelDispatch",!"fact_only".equals(kind));ArrayNode accesses=db.mapper().createArrayNode();List<String> common=List.of("caller.node-confirm","manifest.validate","manifest.coverage","manifest.account","leases.renew","refs.pin","refs.renew","facts.read-state");common.forEach(accesses::add);if("system".equals(kind))accesses.add("model.dispatch");else {List.of("manifest.seal","chunks.list","chunks.commit","chunks.dirty","summary-input.verify","summary-results.authorize","summary-cache.lookup","summary-cache.lease","summary-cache.reconcile","summary-cache.renew","summary-cache.commit").forEach(accesses::add);if(raw)List.of("mcp:get_chat_history_page","mcp:get_chat_message_part","mcp:get_chat_coverage","facts.page-ack","facts.body-ack").forEach(accesses::add);if(!"fact_only".equals(kind))accesses.add("model.dispatch");}p.set("allowedAccessKinds",accesses);return p;}
}
