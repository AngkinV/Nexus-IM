package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.agent.AgentRunService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

@Service
public final class WorkbenchReplayAuthorizerService implements WorkbenchRuntimePorts.ReplayAuthorizer {
    private record LeaseWitness(String id,String holder,long version,String tokenHash,long expiresAt) {}
    private record Prepared(AgentRunService.WorkbenchRetryAuthority start,String contextHash,String proofHash,
            String previousJson,String contenderJson,String environment,String cacheKey,String tokenHash,long fence,
            String inputHash,String stepJson,String runtimeHash,LeaseWitness lease,long expiresAt) {}
    public static final class ReplayPermit {
        private final Prepared prepared;
        private final String operationId;
        private final String requestHash;
        private ReplayPermit(Prepared prepared,String operationId,String requestHash) {
            this.prepared=prepared;this.operationId=operationId;this.requestHash=requestHash;
        }
    }
    private final AgentRunService runs;
    private final WorkbenchStateRepository db;
    private final AgentScopeService scopes;
    private final WorkbenchCrypto crypto;
    private final Map<String,Prepared> prepared=new LinkedHashMap<>();

    public WorkbenchReplayAuthorizerService(AgentRunService runs,WorkbenchStateRepository db,
            AgentScopeService scopes,WorkbenchCrypto crypto) {
        this.runs=runs;this.db=db;this.scopes=scopes;this.crypto=crypto;
    }

    @Override
    public boolean permitsNewCall(WorkbenchResourceGuard.Context current,ObjectNode previousOwner,ObjectNode closedLedgerProof) {
        if(TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("WB retry authority must be confirmed outside the cache transaction");
        if(!"data".equals(current.kind())||!current.policy().path("modelDispatch").asBoolean())return false;
        if(!Set.of("committed","failed","rejected").contains(closedLedgerProof.path("status").asText())
                ||!closedLedgerProof.path("streamClosed").isBoolean()||!closedLedgerProof.path("streamClosed").asBoolean()
                ||!closedLedgerProof.hasNonNull("closedAt"))return false;
        var ownedStart=runs.workbenchRetryAuthority(current.caller().actorUserId(),current.caller().sessionId(),current.caller().runId());
        if(ownedStart.isEmpty())return false;
        var start=ownedStart.get();
        if(!start.previousRunId().equals(previousOwner.path("ownerRunId").asText())
                ||start.currentRunId().equals(previousOwner.path("ownerRunId").asText())
                ||start.actorUserId()!=previousOwner.path("actorUserId").asLong()
                ||!start.previousLedgerOwnerId().equals(previousOwner.path("ledgerOwnerId").asText()))return false;
        if(!start.attemptId().equals(current.caller().attemptId())||!start.invokeTraceId().equals(current.caller().traceId())
                ||!start.manifestId().equals(current.authority().path("manifestId").asText())
                ||start.authorityVersion()!=current.authority().path("authorityVersion").asLong()
                ||!start.metaReceiptId().equals(current.authority().path("acceptedMetaReceipt").path("metaReceiptId").asText())
                ||!start.planHash().equals(CanonicalJsonV3.hash(current.authority().get("validatedLogicalPlan"))))
            throw WorkbenchException.fail("caller_context_invalid");
        WorkbenchJson.same(start.safeConfirmation(),current.authority().get("retryConfirmation"),"previous_result_incomplete");
        scopes.validate(current.caller().actorUserId(),current.caller().sessionId(),current.caller().runId(),current.caller().scope());
        ObjectNode signed=closedLedgerProof.deepCopy();signed.remove("proofSignature");
        long now=db.now(),observed=closedLedgerProof.path("observedAt").asLong(),expiry=closedLedgerProof.path("expiresAt").asLong();
        if(!WorkbenchCrypto.equal(closedLedgerProof.path("proofSignature").asText(),crypto.hmac(CanonicalJsonV3.bytes(signed)))
                ||closedLedgerProof.path("version").asInt()!=2||!"exact_verified_store".equals(closedLedgerProof.path("lookupAuthority").asText())
                ||observed>now||expiry<=now||expiry-observed>60000||closedLedgerProof.path("closedAt").asLong()>observed)
            throw WorkbenchException.fail("unknown_previous_attempt");
        WorkbenchJson.same(previousOwner,closedLedgerProof.get("previous"),"unknown_previous_attempt");
        var previousStore=db.row("SELECT store_identity_json FROM agent_workbench_ledger_owner WHERE actor_user_id=? AND run_id=? AND ledger_owner_id=?",
                start.actorUserId(),start.previousRunId(),start.previousLedgerOwnerId());
        var currentStore=db.row("SELECT store_identity_json FROM agent_workbench_ledger_owner WHERE actor_user_id=? AND run_id=? AND ledger_owner_id=?",
                start.actorUserId(),start.currentRunId(),start.ledgerOwnerId());
        if(previousStore==null||currentStore==null)throw WorkbenchException.fail("unknown_previous_attempt");
        WorkbenchJson.same(start.previousStoreIdentity(),db.tree(previousStore.get("store_identity_json")),"unknown_previous_attempt");
        WorkbenchJson.same(start.previousStoreIdentity(),closedLedgerProof.get("storeIdentity"),"unknown_previous_attempt");
        WorkbenchJson.same(start.storeIdentity(),db.tree(currentStore.get("store_identity_json")),"unknown_previous_attempt");
        String tokenHash=WorkbenchCrypto.sha(closedLedgerProof.path("reconcileToken").asText());
        var coordination=db.row("SELECT *,CAST(UNIX_TIMESTAMP(reconcile_expiry)*1000 AS UNSIGNED) AS reconcile_expires_ms FROM agent_summary_cache_lease WHERE actor_user_id=? AND environment_id=? AND owner_run_id=? AND owner_call_id=? AND owner_attempt_id=? AND fingerprint=? AND ledger_owner_id=? AND fencing_token=? AND state='reconcile_required' AND reconcile_token_hash=?",
                start.actorUserId(),previousOwner.path("environmentId").asText(),start.previousRunId(),previousOwner.path("ownerCallId").asText(),
                previousOwner.path("ownerAttemptId").asText(),previousOwner.path("fingerprint").asText(),start.previousLedgerOwnerId(),
                previousOwner.path("fencingToken").asLong(),tokenHash);
        if(coordination==null||WorkbenchResourceGuard.number(coordination.get("reconcile_expires_ms"))<=now)
            throw WorkbenchException.fail("lease_reconcile_conflict");
        ObjectNode contender=db.tree(coordination.get("contender_identity"));
        if(!start.currentRunId().equals(contender.path("ownerRunId").asText())
                ||!start.attemptId().equals(contender.path("ownerAttemptId").asText())
                ||start.actorUserId()!=contender.path("actorUserId").asLong()
                ||!start.ledgerOwnerId().equals(contender.path("ledgerOwnerId").asText())
                ||!previousOwner.path("environmentId").equals(contender.get("environmentId"))
                ||previousOwner.path("ownerCallId").equals(contender.get("ownerCallId")))return false;
        WorkbenchJson.id(contender.get("operationId"));WorkbenchJson.hash(contender.get("requestHash"));
        var projection=projection(current,false);ObjectNode runtime=db.tree(projection.get("safe_runtime_json"));
        if(Set.of("fact_only","planner","control","system").contains(runtime.path("nodePolicyKind").asText()))return false;
        if(!current.caller().nodeId().equals(runtime.path("nodeId").asText())
                ||!current.caller().agentId().equals(runtime.path("role").asText()))
            throw WorkbenchException.fail("caller_identity_mismatch");
        ObjectNode original=db.tree(coordination.get("metadata_json"));
        if(!current.caller().nodeId().equals(original.path("nodeId").asText()))
            throw WorkbenchException.fail("caller_identity_mismatch");
        var oldProjection=db.row("SELECT p.safe_runtime_json,p.owned_node_json FROM agent_workbench_node_projection p JOIN agent_workbench_fact_view v ON v.view_id=p.corpus_view_id WHERE p.actor_user_id=? AND p.run_id=? AND p.attempt_id=? AND p.runtime_node_id=? AND v.manifest_id=?",
                start.actorUserId(),start.previousRunId(),previousOwner.path("ownerAttemptId").asText(),original.path("nodeId").asText(),start.previousManifestId());
        if(oldProjection==null)throw WorkbenchException.fail("unknown_previous_attempt");
        ObjectNode oldRuntime=db.tree(oldProjection.get("safe_runtime_json"));
        if(!current.caller().agentId().equals(oldRuntime.path("role").asText()))
            throw WorkbenchException.fail("caller_identity_mismatch");
        for(String field:new String[]{"nodePolicyKind","taskInputHash","profileId","profileVersion","promptSha256","skillsHash","configHash","toolSchemaHash","modelSettingsHash","outputLimitPolicyVersion"})
            WorkbenchJson.same(runtime.get(field),oldRuntime.get(field),"task_params_mismatch");
        WorkbenchJson.same(db.tree(projection.get("owned_node_json")).get("taskInputHash"),
                db.tree(oldProjection.get("owned_node_json")).get("taskInputHash"),"task_params_mismatch");
        var input=input(current,(String)coordination.get("cache_key"));ObjectNode receipt=db.tree(input.get("receipt_json"));
        crypto.verifySigned("WBI1",receipt,"receiptSignature");
        if(!receipt.path("cacheEligible").asBoolean()||!start.currentRunId().equals(receipt.path("runId").asText())
                ||!start.sessionId().equals(receipt.path("sessionId").asText())||start.actorUserId()!=receipt.path("actorUserId").asLong()
                ||!start.attemptId().equals(receipt.path("attemptId").asText())||!current.caller().nodeId().equals(receipt.path("nodeId").asText())
                ||!current.caller().agentId().equals(receipt.path("agentId").asText())
                ||!current.projection().path("projectionId").equals(receipt.get("projectionId"))
                ||start.authorityVersion()!=receipt.path("authorityVersion").asLong()
                ||receipt.path("issuedAt").asLong()<current.authority().path("acceptedMetaReceipt").path("acceptedAt").asLong()
                ||receipt.path("issuedAt").asLong()>now||receipt.path("expiresAt").asLong()<=now)
            throw WorkbenchException.fail("input_proof_mismatch");
        ObjectNode step=db.tree(input.get("step_context_json"));
        if(!receipt.path("stepId").equals(step.get("stepId"))||!start.attemptId().equals(step.path("entryAttemptId").asText())
                ||!current.caller().nodeId().equals(step.path("nodeId").asText())||step.path("epoch").asLong()<1
                ||!"summary_unit".equals(step.path("entryPhase").asText())
                ||!receipt.path("unitRouteHash").equals(step.get("inputVersion"))
                ||!receipt.path("jobStepSeq").equals(step.get("jobStepSeq")))
            throw WorkbenchException.fail("input_proof_mismatch");
        var previousInput=db.row("SELECT i.receipt_json FROM agent_workbench_input_verification i JOIN agent_workbench_summary_node s ON s.original_input_verification_id=i.verification_id JOIN agent_workbench_fact_view v ON v.view_id=s.corpus_view_id WHERE i.actor_user_id=? AND i.run_id=? AND i.attempt_id=? AND i.runtime_node_id=? AND s.unit_route_hash=? AND v.manifest_id=?",
                start.actorUserId(),start.previousRunId(),previousOwner.path("ownerAttemptId").asText(),original.path("nodeId").asText(),
                original.path("unitRouteHash").asText(),start.previousManifestId());
        if(previousInput==null)throw WorkbenchException.fail("unknown_previous_attempt");
        ObjectNode oldReceipt=db.tree(previousInput.get("receipt_json"));crypto.verifySigned("WBI1",oldReceipt,"receiptSignature");
        if(start.actorUserId()!=oldReceipt.path("actorUserId").asLong()||!start.sessionId().equals(oldReceipt.path("sessionId").asText())
                ||!start.previousRunId().equals(oldReceipt.path("runId").asText())
                ||!previousOwner.path("ownerAttemptId").equals(oldReceipt.get("attemptId"))
                ||!start.previousManifestId().equals(oldReceipt.path("manifestId").asText())
                ||!original.path("nodeId").equals(oldReceipt.get("nodeId"))
                ||!original.path("unitRouteHash").equals(oldReceipt.get("unitRouteHash")))
            throw WorkbenchException.fail("unknown_previous_attempt");
        WorkbenchJson.same(receipt.get("cacheKey"),oldReceipt.get("cacheKey"),"cache_key_conflict");
        WorkbenchJson.same(receipt.get("taskInputHash"),oldReceipt.get("taskInputHash"),"task_params_mismatch");
        var lease=execution(current,false);
        var witness=new LeaseWitness((String)lease.get("lease_id"),(String)lease.get("holder_id"),
                WorkbenchResourceGuard.number(lease.get("lease_version")),(String)lease.get("owner_token_hash"),
                WorkbenchResourceGuard.number(lease.get("expires_ms")));
        long validUntil=Math.min(expiry,Math.min(WorkbenchResourceGuard.number(coordination.get("reconcile_expires_ms")),
                Math.min(receipt.path("expiresAt").asLong(),Math.min(witness.expiresAt(),WorkbenchResourceGuard.number(projection.get("expires_ms"))))));
        if(validUntil<=now)throw WorkbenchException.fail("lease_lost");
        var accepted=new Prepared(start,contextHash(current),CanonicalJsonV3.hash(closedLedgerProof),db.encode(previousOwner),
                db.encode(contender),(String)coordination.get("environment_id"),(String)coordination.get("cache_key"),tokenHash,
                WorkbenchResourceGuard.number(coordination.get("fencing_token")),
                CanonicalJsonV3.hash(receipt),db.encode(step),CanonicalJsonV3.hash(runtime),witness,validUntil);
        synchronized(prepared) {
            prepared.values().removeIf(value->value.expiresAt()<=now);
            String key=accepted.contextHash()+accepted.proofHash();
            if(!prepared.containsKey(key)&&prepared.size()>=256)throw WorkbenchException.fail("cache_lease_busy");
            prepared.put(key,accepted);
        }
        return true;
    }

    public ReplayPermit bindReconcile(WorkbenchResourceGuard.Context current,ObjectNode previousOwner,ObjectNode proof,
            ObjectNode request,String requestHash) {
        Prepared accepted;
        synchronized(prepared){accepted=prepared.get(contextHash(current)+CanonicalJsonV3.hash(proof));}
        if(accepted==null||accepted.expiresAt()<=db.now())throw WorkbenchException.fail("previous_result_incomplete");
        WorkbenchJson.same(previousOwner,db.tree(accepted.previousJson()),"lease_reconcile_conflict");
        ObjectNode contender=db.tree(accepted.contenderJson());
        if(!accepted.environment().equals(request.path("environmentId").asText())||!accepted.cacheKey().equals(request.path("cacheKey").asText()))
            throw WorkbenchException.fail("cache_key_conflict");
        for(String field:new String[]{"ownerCallId","fingerprint","ledgerOwnerId"})
            WorkbenchJson.same(request.get(field),contender.get(field),"lease_reconcile_conflict");
        var input=input(current,accepted.cacheKey());ObjectNode receipt=db.tree(input.get("receipt_json"));
        WorkbenchJson.same(request.get("unitRouteHash"),receipt.get("unitRouteHash"),"input_proof_mismatch");
        if(!accepted.cacheKey().equals(CanonicalJsonV3.hash(request.get("cacheIdentity")))
                ||!receipt.path("inputProofDigest").asText().equals(CanonicalJsonV3.hash(request.get("inputSemanticProof"))))
            throw WorkbenchException.fail("input_proof_mismatch");
        return new ReplayPermit(accepted,WorkbenchJson.id(request.get("operationId")),requestHash);
    }

    void recheckCurrent(WorkbenchResourceGuard.Context current) {
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("WB cache recheck requires a transaction");
        var row=db.row("SELECT payload_json,status FROM agent_run WHERE user_id=? AND session_id=? AND run_id=? FOR UPDATE",
                current.caller().actorUserId(),current.caller().sessionId(),current.caller().runId());
        if(row==null)throw WorkbenchException.fail("manifest_foreign");
        ObjectNode payload=db.tree(row.get("payload_json"));
        if(!"running".equals(row.get("status"))||payload.path("resuming").asBoolean()
                ||!current.caller().attemptId().equals(payload.path("eventAttempt").asText())
                ||!current.caller().traceId().equals(payload.path("traceId").asText()))throw WorkbenchException.fail("caller_retired");
        ObjectNode authority=WorkbenchJson.object(payload.get("workbenchAuthority"),"caller_not_ready");
        if(authority.path("authorityVersion").asLong()!=current.authority().path("authorityVersion").asLong())
            throw WorkbenchException.fail("caller_context_invalid");
        WorkbenchJson.same(authority.get("acceptedMetaReceipt"),current.authority().get("acceptedMetaReceipt"),"caller_context_invalid");
        WorkbenchJson.same(payload.get("scope"),db.mapper().valueToTree(current.parent()),"scope_denied");
        WorkbenchJson.same(payload.get("workbenchRun"),current.authority().get("workbenchRun"),"caller_context_invalid");
        WorkbenchJson.same(payload.get("workbenchTaskRequest"),current.authority().get("taskRequest"),"task_params_mismatch");
        WorkbenchJson.same(payload.get("workbenchPlan"),current.authority().get("validatedLogicalPlan"),"task_params_mismatch");
        WorkbenchJson.same(db.mapper().valueToTree(payload.get("workbenchRetryConfirmation")),current.authority().get("retryConfirmation"),"previous_result_incomplete");
        scopes.validate(current.caller().actorUserId(),current.caller().sessionId(),current.caller().runId(),current.caller().scope());
        var manifest=db.row("SELECT state,expires_at<=NOW(3) AS expired FROM agent_workbench_manifest WHERE manifest_id=? AND actor_user_id=? AND session_id=? AND run_id=? FOR UPDATE",
                current.authority().path("manifestId").asText(),current.caller().actorUserId(),current.caller().sessionId(),current.caller().runId());
        if(manifest==null||"deleted".equals(manifest.get("state")))throw WorkbenchException.fail("manifest_foreign");
        if(WorkbenchResourceGuard.expired(manifest.get("expired")))throw WorkbenchException.fail("manifest_expired");
        projection(current,true);
    }

    void recheckPermit(ReplayPermit permit,WorkbenchResourceGuard.Context current,ObjectNode request,String requestHash,
            Map<String,Object> coordination,ObjectNode proof) {
        Prepared accepted=permit.prepared;long now=db.now();
        if(!permit.operationId.equals(request.path("operationId").asText())||!permit.requestHash.equals(requestHash)
                ||!accepted.contextHash().equals(contextHash(current))||!accepted.proofHash().equals(CanonicalJsonV3.hash(proof))
                ||accepted.expiresAt()<=now||!runs.workbenchRetryWriterCurrent(accepted.start()))
            throw WorkbenchException.fail("previous_result_incomplete");
        var currentStore=db.row("SELECT store_identity_json FROM agent_workbench_ledger_owner WHERE actor_user_id=? AND run_id=? AND ledger_owner_id=? FOR UPDATE",
                accepted.start().actorUserId(),accepted.start().currentRunId(),accepted.start().ledgerOwnerId());
        var previousStore=db.row("SELECT store_identity_json FROM agent_workbench_ledger_owner WHERE actor_user_id=? AND run_id=? AND ledger_owner_id=? FOR UPDATE",
                accepted.start().actorUserId(),accepted.start().previousRunId(),accepted.start().previousLedgerOwnerId());
        if(currentStore==null||previousStore==null)throw WorkbenchException.fail("unknown_previous_attempt");
        WorkbenchJson.same(accepted.start().storeIdentity(),db.tree(currentStore.get("store_identity_json")),"unknown_previous_attempt");
        WorkbenchJson.same(accepted.start().previousStoreIdentity(),db.tree(previousStore.get("store_identity_json")),"unknown_previous_attempt");
        WorkbenchJson.same(db.tree(accepted.contenderJson()),db.tree(coordination.get("contender_identity")),"lease_reconcile_conflict");
        if(accepted.fence()!=WorkbenchResourceGuard.number(coordination.get("fencing_token"))
                ||!WorkbenchCrypto.equal(accepted.tokenHash(),(String)coordination.get("reconcile_token_hash")))
            throw WorkbenchException.fail("lease_reconcile_conflict");
        var input=input(current,accepted.cacheKey());
        if(!accepted.inputHash().equals(CanonicalJsonV3.hash(db.tree(input.get("receipt_json"))))
                ||!accepted.stepJson().equals(db.encode(db.tree(input.get("step_context_json")))))
            throw WorkbenchException.fail("input_proof_mismatch");
        if(!accepted.runtimeHash().equals(CanonicalJsonV3.hash(db.tree(projection(current,true).get("safe_runtime_json")))))
            throw WorkbenchException.fail("task_params_mismatch");
        var lease=execution(current,true);LeaseWitness witness=accepted.lease();
        if(!witness.id().equals(lease.get("lease_id"))||!witness.holder().equals(lease.get("holder_id"))
                ||witness.version()!=WorkbenchResourceGuard.number(lease.get("lease_version"))
                ||!WorkbenchCrypto.equal(witness.tokenHash(),(String)lease.get("owner_token_hash")))
            throw WorkbenchException.fail("lease_lost");
    }

    void recheckUnattemptedDispatch(WorkbenchResourceGuard.Context current) {
        if(!"data".equals(current.kind())||!current.policy().path("modelDispatch").asBoolean())
            throw WorkbenchException.fail("projection_scope_denied");
        execution(current,true);
    }

    private Map<String,Object> input(WorkbenchResourceGuard.Context current,String cacheKey) {
        var row=db.row("SELECT i.receipt_json,i.step_context_json FROM agent_workbench_input_verification i JOIN agent_workbench_summary_node s ON s.original_input_verification_id=i.verification_id AND s.runtime_node_id=i.runtime_node_id WHERE i.actor_user_id=? AND i.run_id=? AND i.attempt_id=? AND i.runtime_node_id=? AND i.manifest_id=? AND s.corpus_view_id=? AND s.state='input_bound' AND JSON_UNQUOTE(JSON_EXTRACT(i.receipt_json,'$.cacheKey'))=?",
                current.caller().actorUserId(),current.caller().runId(),current.caller().attemptId(),current.caller().nodeId(),
                current.authority().path("manifestId").asText(),current.projection().path("corpusViewId").asText(),cacheKey);
        if(row==null)throw WorkbenchException.fail("input_proof_mismatch");return row;
    }

    private Map<String,Object> projection(WorkbenchResourceGuard.Context current,boolean lock) {
        var row=db.row("SELECT metadata_json,policy_json,safe_runtime_json,owned_node_json,CAST(UNIX_TIMESTAMP(expires_at)*1000 AS UNSIGNED) AS expires_ms FROM agent_workbench_node_projection WHERE projection_id=? AND actor_user_id=? AND run_id=? AND attempt_id=? AND runtime_node_id=? AND state='active' AND expires_at>NOW(3)"+(lock?" FOR UPDATE":""),
                current.projection().path("projectionId").asText(),current.caller().actorUserId(),current.caller().runId(),current.caller().attemptId(),current.caller().nodeId());
        if(row==null)throw WorkbenchException.fail("projection_scope_denied");
        ObjectNode expected=current.projection().deepCopy(),actual=db.tree(row.get("metadata_json"));
        expected.remove(java.util.List.of("issuedAt","expiresAt"));actual.remove(java.util.List.of("issuedAt","expiresAt"));
        WorkbenchJson.same(expected,actual,"projection_scope_denied");
        WorkbenchJson.same(current.policy(),db.tree(row.get("policy_json")),"projection_scope_denied");
        WorkbenchJson.same(db.mapper().valueToTree(current.caller().scope()),actual.get("validatedChildScope"),"projection_scope_denied");
        return row;
    }

    private Map<String,Object> execution(WorkbenchResourceGuard.Context current,boolean lock) {
        var row=db.row("SELECT lease_id,holder_id,lease_version,owner_token_hash,metadata_json,CAST(UNIX_TIMESTAMP(expires_at)*1000 AS UNSIGNED) AS expires_ms FROM agent_workbench_lease WHERE manifest_id=? AND actor_user_id=? AND run_id=? AND attempt_id=? AND kind='execute' AND state='active' AND expires_at>NOW(3)"+(lock?" FOR UPDATE":""),
                current.authority().path("manifestId").asText(),current.caller().actorUserId(),current.caller().runId(),current.caller().attemptId());
        if(row==null)throw WorkbenchException.fail("lease_lost");
        ObjectNode metadata=db.tree(row.get("metadata_json"));
        if(metadata.path("authorityVersion").asLong()!=current.authority().path("authorityVersion").asLong())
            throw WorkbenchException.fail("lease_lost");
        boolean control="control".equals(metadata.path("callerKind").asText());
        boolean data="data".equals(metadata.path("callerKind").asText());
        if(control&&!metadata.path("controlDefinitionId").equals(current.authority().path("controlDefinition").get("controlDefinitionId"))
                ||data&&!metadata.path("projectionId").equals(current.projection().get("projectionId"))||!control&&!data)
            throw WorkbenchException.fail("lease_lost");
        return row;
    }

    private String contextHash(WorkbenchResourceGuard.Context current) {
        ObjectNode binding=db.mapper().valueToTree(current.caller());
        binding.put("kind",current.kind());binding.set("parentScope",db.mapper().valueToTree(current.parent()));
        binding.set("authorityVersion",current.authority().get("authorityVersion"));
        binding.set("acceptedMetaReceipt",current.authority().get("acceptedMetaReceipt"));
        binding.set("configRef",current.authority().get("configRef"));
        binding.put("planHash",CanonicalJsonV3.hash(current.authority().get("validatedLogicalPlan")));
        ObjectNode projection=current.projection().deepCopy();projection.remove(java.util.List.of("issuedAt","expiresAt"));
        binding.set("projection",projection);binding.set("policy",current.policy());return CanonicalJsonV3.hash(binding);
    }
}