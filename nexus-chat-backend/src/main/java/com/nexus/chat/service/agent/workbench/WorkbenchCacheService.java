package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.Map;
import java.util.Set;

/** Original Java L2 coordination owner. Permanent global fencing sequence,
 * retained exact old owner/history, authenticated ledger reconciliation and
 * first-durable cache payload/quota CAS. No direct Python SQLite/model text use. */
@Service
public final class WorkbenchCacheService {
    private final WorkbenchStateRepository db;
    private final WorkbenchResourceGuard guard;
    private final WorkbenchInputSemanticVerifier input;
    private final SummaryUnitDagOwner units;
    private final SummaryResultMetadataVerifier metadata;
    private final WorkbenchQuotaService quota;
    private final WorkbenchLeaseService execution;
    private final WorkbenchOperationOwner operations;
    private final WorkbenchSummaryPayload payloads;
    private final WorkbenchSourceRefs sources;
    private final WorkbenchMessageReader reader;
    private final WorkbenchCrypto crypto;
    private final WorkbenchLedgerRpc rpc;
    private final ObjectProvider<WorkbenchRuntimePorts.ReplayAuthorizer> replay;
    private final TransactionTemplate tx;
    public WorkbenchCacheService(WorkbenchStateRepository db,WorkbenchResourceGuard guard,WorkbenchInputSemanticVerifier input,SummaryUnitDagOwner units,SummaryResultMetadataVerifier metadata,WorkbenchQuotaService quota,WorkbenchLeaseService execution,WorkbenchOperationOwner operations,WorkbenchSummaryPayload payloads,WorkbenchSourceRefs sources,WorkbenchMessageReader reader,WorkbenchCrypto crypto,WorkbenchLedgerRpc rpc,ObjectProvider<WorkbenchRuntimePorts.ReplayAuthorizer> replay,PlatformTransactionManager manager){this.db=db;this.guard=guard;this.input=input;this.units=units;this.metadata=metadata;this.quota=quota;this.execution=execution;this.operations=operations;this.payloads=payloads;this.sources=sources;this.reader=reader;this.crypto=crypto;this.rpc=rpc;this.replay=replay;this.tx=new TransactionTemplate(manager);this.tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);}
    private ObjectNode object(){return db.mapper().createObjectNode();}
    private String env(ObjectNode n){String env=WorkbenchJson.text(n.get("environmentId"),64,"environment_id_unconfigured");if(!env.matches("[A-Za-z0-9_-]{1,64}"))throw WorkbenchException.fail("environment_id_unconfigured");return env;}
    private String key(ObjectNode n){String key=WorkbenchJson.text(n.get("cacheKey"),64,"cache_key_conflict");if(!key.matches("[a-f0-9]{64}"))throw WorkbenchException.fail("cache_key_conflict");return key;}
    private void begin(WorkbenchResourceGuard.Context c,ObjectNode n,String access){guard.recheck(c,access);input.acceptedCacheIdentity(c,n);String env=env(n);key(n);var m=db.row("SELECT manifest_id FROM agent_workbench_manifest WHERE manifest_id=? AND actor_user_id=? AND run_id=? FOR UPDATE",c.authority().path("manifestId").asText(),c.caller().actorUserId(),c.caller().runId());if(m==null)throw WorkbenchException.fail("manifest_foreign");for(var id:c.caller().scope().chatIds().stream().sorted().toList())db.row("SELECT chat_id FROM agent_fact_chat_versions WHERE chat_id=? FOR UPDATE",id);quota.lock(env,c.caller().actorUserId());}
    private void beginReconcile(WorkbenchResourceGuard.Context current,ObjectNode request,WorkbenchReplayAuthorizerService retryOwner){retryOwner.recheckCurrent(current);input.acceptedCacheIdentity(current,request);key(request);quota.lock(env(request),current.caller().actorUserId());}
    private ObjectNode owner(WorkbenchResourceGuard.Context c,ObjectNode n,long fence){ObjectNode o=object();o.put("actorUserId",c.caller().actorUserId());o.put("environmentId",env(n));o.put("ownerRunId",c.caller().runId());o.set("ownerCallId",n.get("ownerCallId"));o.put("ownerAttemptId",c.caller().attemptId());o.set("fingerprint",n.get("fingerprint"));o.set("ledgerOwnerId",n.get("ledgerOwnerId"));o.put("fencingToken",fence);return o;}
    private ObjectNode owner(Map<String,Object> r){ObjectNode o=object();o.put("actorUserId",WorkbenchResourceGuard.number(r.get("actor_user_id")));o.put("environmentId",(String)r.get("environment_id"));o.put("ownerRunId",(String)r.get("owner_run_id"));o.put("ownerCallId",(String)r.get("owner_call_id"));o.put("ownerAttemptId",(String)r.get("owner_attempt_id"));o.put("fingerprint",(String)r.get("fingerprint"));o.put("ledgerOwnerId",(String)r.get("ledger_owner_id"));o.put("fencingToken",WorkbenchResourceGuard.number(r.get("fencing_token")));return o;}
    private void ledgerOwner(WorkbenchResourceGuard.Context c,ObjectNode n){WorkbenchJson.id(n.get("ownerCallId"));WorkbenchJson.hash(n.get("fingerprint"));String id=WorkbenchJson.id(n.get("ledgerOwnerId"));if(db.row("SELECT ledger_owner_id FROM agent_workbench_ledger_owner WHERE actor_user_id=? AND run_id=? AND ledger_owner_id=?",c.caller().actorUserId(),c.caller().runId(),id)==null)throw WorkbenchException.fail("unknown_previous_attempt");}
    private Map<String,Object> coordination(WorkbenchResourceGuard.Context c,ObjectNode n){db.update("INSERT IGNORE INTO agent_summary_cache_lease(environment_id,actor_user_id,cache_key,fencing_token,state,evidence_required) VALUES(?,?,?,0,'vacant',FALSE)",env(n),c.caller().actorUserId(),key(n));return db.row("SELECT *,CAST(UNIX_TIMESTAMP(expires_at)*1000 AS UNSIGNED) AS expires_ms,CAST(UNIX_TIMESTAMP(reconcile_expiry)*1000 AS UNSIGNED) AS reconcile_expires_ms FROM agent_summary_cache_lease WHERE environment_id=? AND actor_user_id=? AND cache_key=? FOR UPDATE",env(n),c.caller().actorUserId(),key(n));}
    private void fenceLock(){db.row("SELECT fencing_token FROM agent_workbench_fence_sequence WHERE id=1 FOR UPDATE");}
    private boolean exact(ObjectNode wanted,Map<String,Object> row){return wanted.path("ownerRunId").asText().equals(row.get("owner_run_id"))&&wanted.path("ownerCallId").asText().equals(row.get("owner_call_id"))&&wanted.path("ownerAttemptId").asText().equals(row.get("owner_attempt_id"))&&wanted.path("fingerprint").asText().equals(row.get("fingerprint"))&&wanted.path("ledgerOwnerId").asText().equals(row.get("ledger_owner_id"));}
    private Map<String,Object> cached(WorkbenchResourceGuard.Context c,ObjectNode n){return db.row("SELECT *,expires_at<=NOW(3) AS expired FROM agent_summary_cache WHERE environment_id=? AND actor_user_id=? AND cache_key=? FOR UPDATE",env(n),c.caller().actorUserId(),key(n));}
    private ObjectNode present(){ObjectNode out=object();out.put("acquired",false);out.put("mayDispatch",false);out.put("state","cache_present");out.put("lookupRequired",true);return out;}
    private ObjectNode grant(WorkbenchResourceGuard.Context c,ObjectNode n,Map<String,Object> r){ObjectNode out=object();out.put("acquired",true);out.put("mayDispatch",true);out.put("fencingToken",WorkbenchResourceGuard.number(r.get("fencing_token")));out.put("expiresAt",WorkbenchResourceGuard.number(r.get("expires_ms")));out.set("owner",owner(r));out.putNull("previous");ObjectNode q=object();if(r.get("quota_reservation_id")==null){q.putNull("reservationId");q.put("bytes",0);q.put("entries",0);q.put("cacheWriteAllowed",false);}else{var reserved=db.row("SELECT reserved_bytes,reserved_entries,state FROM agent_workbench_cache_reservation WHERE reservation_id=?",r.get("quota_reservation_id"));if(reserved==null||!"reserved".equals(reserved.get("state")))throw WorkbenchException.fail("cache_lease_lost");q.put("reservationId",(String)r.get("quota_reservation_id"));q.put("bytes",WorkbenchResourceGuard.number(reserved.get("reserved_bytes")));q.put("entries",WorkbenchResourceGuard.number(reserved.get("reserved_entries")));q.put("cacheWriteAllowed",true);}out.set("quota",q);return out;}
    private ObjectNode newGrant(WorkbenchResourceGuard.Context c,ObjectNode n,int ttl,int maxBytes,String requestHash){var stale=cached(c,n);if(stale!=null&&WorkbenchResourceGuard.expired(stale.get("expired"))){db.update("UPDATE agent_summary_cache_lease SET state='closed',evidence_required=FALSE WHERE environment_id=? AND actor_user_id=? AND cache_key=? AND state='reconcile_required'",env(n),c.caller().actorUserId(),key(n));if(!quota.deleteUnprotected(env(n),c.caller().actorUserId(),key(n)))throw WorkbenchException.fail("cache_lease_busy");}long fence=db.number("SELECT fencing_token FROM agent_workbench_fence_sequence WHERE id=1");if(fence==Long.MAX_VALUE)throw WorkbenchException.fail("cache_lease_lost");fence++;if(db.update("UPDATE agent_workbench_fence_sequence SET fencing_token=? WHERE id=1 AND fencing_token=?",fence,fence-1)!=1)throw WorkbenchException.fail("cache_lease_lost");var reservation=quota.reserve(env(n),c.caller().actorUserId(),key(n),fence,maxBytes);ObjectNode original=object();original.set("operationId",n.get("operationId"));original.put("requestHash",requestHash);original.set("unitRouteHash",n.get("unitRouteHash"));original.put("nodeId",c.caller().nodeId());db.update("UPDATE agent_summary_cache_lease SET owner_run_id=?,owner_call_id=?,owner_attempt_id=?,fingerprint=?,ledger_owner_id=?,fencing_token=?,state='held',acquired_at=NOW(3),renewed_at=NOW(3),expires_at=TIMESTAMPADD(SECOND,?,NOW(3)),reconcile_token_hash=NULL,contender_identity=NULL,reconcile_expiry=NULL,quota_reservation_id=?,last_commit_operation_id=NULL,payload_sha256=NULL,evidence_required=TRUE,metadata_json=? WHERE environment_id=? AND actor_user_id=? AND cache_key=?",c.caller().runId(),n.path("ownerCallId").asText(),c.caller().attemptId(),n.path("fingerprint").asText(),n.path("ledgerOwnerId").asText(),fence,ttl,reservation.id(),db.encode(original),env(n),c.caller().actorUserId(),key(n));return grant(c,n,coordination(c,n));}
    private String reconcileToken(Map<String,Object> row,ObjectNode contender){return crypto.hmac(WorkbenchBytes.encode("WB-RECONCILE\n"+row.get("environment_id")+"\n"+row.get("actor_user_id")+"\n"+row.get("cache_key")+"\n"+row.get("fencing_token")+"\n"+CanonicalJsonV3.text(contender)+"\n"+row.get("reconcile_expires_ms")));}
    public ObjectNode acquire(WorkbenchResourceGuard.Context c,ObjectNode n,String requestHash){int ttl=(int)WorkbenchJson.integer(n.get("ttlSeconds"),1,120,"bad_plan_node"),bytes=(int)WorkbenchJson.integer(n.get("cacheWriteMaxBytes"),1,65536,"payload_too_large");WorkbenchJson.id(n.get("operationId"));ledgerOwner(c,n);input.acceptedCacheIdentity(c,n);return tx.execute(status->{begin(c,n,"summary-cache.lease");fenceLock();var r=coordination(c,n);var cache=cached(c,n);if(cache!=null&&!WorkbenchResourceGuard.expired(cache.get("expired")))return present();ObjectNode wanted=owner(c,n,WorkbenchResourceGuard.number(r.get("fencing_token")));if("held".equals(r.get("state"))&&WorkbenchResourceGuard.number(r.get("expires_ms"))>db.now()){if(!exact(wanted,r))throw WorkbenchException.fail("cache_lease_busy");ObjectNode meta=db.tree(r.get("metadata_json"));if(!meta.path("operationId").equals(n.get("operationId"))||!requestHash.equals(meta.path("requestHash").asText())||!meta.path("unitRouteHash").equals(n.get("unitRouteHash")))throw WorkbenchException.fail("cache_lease_busy");return grant(c,n,r);}if("vacant".equals(r.get("state"))||("closed".equals(r.get("state"))&&!WorkbenchResourceGuard.expired(r.get("evidence_required"))))return newGrant(c,n,ttl,bytes,requestHash);
        ObjectNode previous=owner(r);if("held".equals(r.get("state")))quota.release(env(n),c.caller().actorUserId(),(String)r.get("quota_reservation_id"));db.update("INSERT IGNORE INTO agent_summary_cache_lease_history(environment_id,actor_user_id,cache_key,fencing_token,owner_identity_json,closing_state,evidence_required,closed_at) VALUES(?,?,?,?,?,'reconcile_required',TRUE,NOW(3))",env(n),c.caller().actorUserId(),key(n),r.get("fencing_token"),db.encode(previous));ObjectNode contender=owner(c,n,0);contender.set("operationId",n.get("operationId"));contender.put("requestHash",requestHash);contender.put("ttlSeconds",ttl);contender.put("cacheWriteMaxBytes",bytes);if("reconcile_required".equals(r.get("state"))&&r.get("contender_identity")!=null&&r.get("reconcile_expires_ms")!=null&&WorkbenchResourceGuard.number(r.get("reconcile_expires_ms"))>db.now()){WorkbenchJson.same(db.tree(r.get("contender_identity")),contender,"cache_lease_busy");}else{db.update("UPDATE agent_summary_cache_lease SET state='reconcile_required',contender_identity=?,reconcile_expiry=TIMESTAMPADD(SECOND,60,NOW(3)) WHERE environment_id=? AND actor_user_id=? AND cache_key=?",db.encode(contender),env(n),c.caller().actorUserId(),key(n));r=coordination(c,n);String token=reconcileToken(r,contender);db.update("UPDATE agent_summary_cache_lease SET reconcile_token_hash=? WHERE environment_id=? AND actor_user_id=? AND cache_key=?",WorkbenchCrypto.sha(token),env(n),c.caller().actorUserId(),key(n));}ObjectNode out=object();out.put("acquired",false);out.put("mayDispatch",false);out.put("state","reconcile_required");out.set("previous",previous);out.put("reconcileToken",reconcileToken(r,contender));out.put("expiresAt",WorkbenchResourceGuard.number(r.get("reconcile_expires_ms")));return out;});}
    private ObjectNode requireReconcileReplay(WorkbenchResourceGuard.Context c,ObjectNode n,ObjectNode old){if(old!=null&&old.path("acquired").asBoolean()){var lease=coordination(c,n);if(!"held".equals(lease.get("state"))||WorkbenchResourceGuard.number(lease.get("expires_ms"))<=db.now()||old.path("fencingToken").asLong()!=WorkbenchResourceGuard.number(lease.get("fencing_token"))||!exact(owner(c,n,old.path("fencingToken").asLong()),lease))throw WorkbenchException.fail("cache_lease_lost");}return old;}
    private boolean completedOwnedSummary(WorkbenchResourceGuard.Context current,ObjectNode request,Map<String,Object> coordination,ObjectNode previous,ObjectNode proof){
        if(!"data".equals(current.kind())||coordination.get("metadata_json")==null||!proof.hasNonNull("resultRef")||!proof.hasNonNull("resultSha256"))return false;
        ObjectNode meta=db.tree(coordination.get("metadata_json"));
        if(!current.caller().nodeId().equals(meta.path("nodeId").asText())||!request.path("unitRouteHash").equals(meta.get("unitRouteHash")))return false;
        var node=db.row("SELECT state,receipt_json FROM agent_workbench_summary_node WHERE corpus_view_id=? AND runtime_node_id=? AND unit_route_hash=?",current.projection().path("corpusViewId").asText(),current.caller().nodeId(),request.path("unitRouteHash").asText());
        if(node==null||!"complete".equals(node.get("state"))||node.get("receipt_json")==null)return false;
        ObjectNode receipt=db.tree(node.get("receipt_json"));
        return receipt.path("actorUserId").asLong()==current.caller().actorUserId()
                &&current.caller().sessionId().equals(receipt.path("sessionId").asText())
                &&current.caller().runId().equals(receipt.path("runId").asText())
                &&current.authority().path("manifestId").equals(receipt.get("manifestId"))
                &&current.caller().attemptId().equals(receipt.path("committerAttemptId").asText())
                &&"model_call".equals(receipt.path("producerKind").asText())
                &&"complete".equals(receipt.path("resultState").asText())
                &&previous.path("ownerCallId").equals(receipt.get("producerCallId"))
                &&previous.path("fingerprint").equals(receipt.get("callFingerprint"))
                &&receipt.path("resultRef").equals(proof.get("resultRef"))
                &&receipt.path("semanticPayloadSha256").equals(proof.get("resultSha256"));
    }
    private void closePrevious(WorkbenchResourceGuard.Context c,ObjectNode n,Map<String,Object> r,ObjectNode proof){quota.release(env(n),c.caller().actorUserId(),(String)r.get("quota_reservation_id"));db.update("UPDATE agent_summary_cache_lease_history SET closing_state='closed',closure_proof_ref=?,dispatch_evidence_json=?,evidence_required=FALSE,closed_at=NOW(3) WHERE environment_id=? AND actor_user_id=? AND cache_key=? AND fencing_token=?",proof.path("proofId").asText(),db.encode(proof),env(n),c.caller().actorUserId(),key(n),r.get("fencing_token"));}
    private void validateLedgerProof(ObjectNode proof){WorkbenchJson.integer(proof.get("version"),2,2,"unknown_previous_attempt");WorkbenchJson.id(proof.get("proofId"));WorkbenchJson.id(proof.get("requestNonce"));WorkbenchJson.text(proof.get("reconcileToken"),256,"unknown_previous_attempt");WorkbenchJson.text(proof.get("proofSignature"),256,"unknown_previous_attempt");WorkbenchJson.enumValue(proof.get("status"),Set.of("absent","inflight","unknown","conflict","committed","failed","rejected"),"unknown_previous_attempt");long observed=WorkbenchJson.integer(proof.get("observedAt"),0,db.now(),"unknown_previous_attempt"),expiry=WorkbenchJson.integer(proof.get("expiresAt"),observed,Long.MAX_VALUE,"unknown_previous_attempt");if(expiry<=db.now()||expiry-observed>60000)throw WorkbenchException.fail("unknown_previous_attempt");for(String field:new String[]{"dispatchReceiptExists","everClaimed","streamClosed"})if(proof.hasNonNull(field)&&!proof.path(field).isBoolean())throw WorkbenchException.fail("unknown_previous_attempt");if(proof.hasNonNull("closedAt"))WorkbenchJson.integer(proof.get("closedAt"),0,observed,"unknown_previous_attempt");if(proof.hasNonNull("resultSha256"))WorkbenchJson.hash(proof.get("resultSha256"));WorkbenchJson.object(proof.get("storeIdentity"),"unknown_previous_attempt");ObjectNode previous=WorkbenchJson.object(proof.get("previous"),"unknown_previous_attempt");WorkbenchJson.exact(previous,"actorUserId","environmentId","ownerRunId","ownerCallId","ownerAttemptId","fingerprint","ledgerOwnerId","fencingToken");WorkbenchJson.integer(previous.get("actorUserId"),1,Long.MAX_VALUE,"unknown_previous_attempt");WorkbenchJson.integer(previous.get("fencingToken"),1,Long.MAX_VALUE,"unknown_previous_attempt");for(String field:new String[]{"environmentId","ownerRunId","ownerCallId","ownerAttemptId","ledgerOwnerId"})WorkbenchJson.id(previous.get(field));WorkbenchJson.hash(previous.get("fingerprint"));}
    private void requireFreshReconcileProof(WorkbenchResourceGuard.Context c,ObjectNode n,Map<String,Object> row,ObjectNode proof){long now=db.now(),observed=proof.path("observedAt").asLong(),expiry=proof.path("expiresAt").asLong();if(expiry<=now||observed>now||expiry-observed>60000)throw WorkbenchException.fail("unknown_previous_attempt");if(!"reconcile_required".equals(row.get("state"))||row.get("reconcile_expires_ms")==null||WorkbenchResourceGuard.number(row.get("reconcile_expires_ms"))<=now||row.get("reconcile_token_hash")==null||!WorkbenchCrypto.equal((String)row.get("reconcile_token_hash"),WorkbenchCrypto.sha(n.path("reconcileToken").asText()))||!proof.path("reconcileToken").equals(n.get("reconcileToken")))throw WorkbenchException.fail("lease_reconcile_conflict");WorkbenchJson.same(owner(row),proof.get("previous"),"lease_reconcile_conflict");}
    public ObjectNode reconcile(WorkbenchResourceGuard.Context supplied,ObjectNode request,String requestHash) {
        String operation=WorkbenchJson.id(request.get("operationId"));
        WorkbenchResourceGuard.Context current=guard.recheck(supplied,"summary-cache.reconcile");
        var authorizer=replay.getIfAvailable();
        if(!(authorizer instanceof WorkbenchReplayAuthorizerService retryOwner))throw WorkbenchException.fail("caller_not_ready");
        ledgerOwner(current,request);
        ObjectNode repeated=tx.execute(status->{
            beginReconcile(current,request,retryOwner);fenceLock();
            return requireReconcileReplay(current,request,operations.replay(current,"cache.reconcile",operation,requestHash));
        });
        if(repeated!=null)return repeated;
        ObjectNode proof=WorkbenchJson.object(request.get("ledgerProof"),"unknown_previous_attempt");
        WorkbenchJson.keys(proof,Set.of("version","proofId","previous","storeIdentity","lookupAuthority","status","dispatchReceiptExists","everClaimed","streamClosed","closedAt","resultRef","resultSha256","observedAt","expiresAt","requestNonce","reconcileToken","proofSignature"),Set.of("version","proofId","previous","storeIdentity","lookupAuthority","status","dispatchReceiptExists","everClaimed","streamClosed","observedAt","expiresAt","requestNonce","reconcileToken","proofSignature"));
        validateLedgerProof(proof);
        ObjectNode signed=proof.deepCopy();signed.remove("proofSignature");
        if(!WorkbenchCrypto.equal(proof.path("proofSignature").asText(),crypto.hmac(CanonicalJsonV3.bytes(signed)))
                ||!"exact_verified_store".equals(proof.path("lookupAuthority").asText()))
            throw WorkbenchException.fail("unknown_previous_attempt");
        ObjectNode previous=WorkbenchJson.object(proof.get("previous"),"unknown_previous_attempt");
        if(previous.path("actorUserId").asLong()!=current.caller().actorUserId()
                ||!previous.path("environmentId").asText().equals(env(request)))throw WorkbenchException.fail("unknown_previous_attempt");
        var registered=db.row("SELECT store_identity_json FROM agent_workbench_ledger_owner WHERE actor_user_id=? AND run_id=? AND ledger_owner_id=?",
                current.caller().actorUserId(),previous.path("ownerRunId").asText(),previous.path("ledgerOwnerId").asText());
        if(registered==null)throw WorkbenchException.fail("unknown_previous_attempt");
        WorkbenchJson.same(db.tree(registered.get("store_identity_json")),proof.get("storeIdentity"),"unknown_previous_attempt");
        boolean closed=Set.of("failed","rejected","committed").contains(proof.path("status").asText())
                &&proof.path("streamClosed").isBoolean()&&proof.path("streamClosed").asBoolean()&&proof.hasNonNull("closedAt");
        boolean freshRequest=!current.caller().runId().equals(previous.path("ownerRunId").asText())
                &&!request.path("ownerCallId").asText().equals(previous.path("ownerCallId").asText());
        var existing=db.row("SELECT expires_at<=NOW(3) AS expired FROM agent_summary_cache WHERE environment_id=? AND actor_user_id=? AND cache_key=?",
                env(request),current.caller().actorUserId(),key(request));
        boolean presentBefore="committed".equals(proof.path("status").asText())&&existing!=null&&!WorkbenchResourceGuard.expired(existing.get("expired"));
        boolean replayPermitted=closed&&freshRequest&&!presentBefore&&authorizer.permitsNewCall(current,previous,proof);
        WorkbenchReplayAuthorizerService.ReplayPermit permit=replayPermitted
                ?retryOwner.bindReconcile(current,previous,proof,request,requestHash):null;
        return tx.execute(status->{
            beginReconcile(current,request,retryOwner);fenceLock();
            ObjectNode racing=operations.replay(current,"cache.reconcile",operation,requestHash);
            if(racing!=null)return requireReconcileReplay(current,request,racing);
            var coordination=coordination(current,request);
            requireFreshReconcileProof(current,request,coordination,proof);
            ObjectNode contender=db.tree(coordination.get("contender_identity")),wanted=owner(current,request,0);
            for(String field:new String[]{"actorUserId","environmentId","ownerRunId","ownerCallId","ownerAttemptId","fingerprint","ledgerOwnerId"})
                WorkbenchJson.same(contender.get(field),wanted.get(field),"lease_reconcile_conflict");
            String state=proof.path("status").asText();
            boolean absent="absent".equals(state)&&proof.path("dispatchReceiptExists").isBoolean()&&!proof.path("dispatchReceiptExists").asBoolean()
                    &&proof.path("everClaimed").isBoolean()&&!proof.path("everClaimed").asBoolean();
            if(!absent&&!closed)throw WorkbenchException.fail("unknown_previous_attempt");
            var cache=cached(current,request);
            if("committed".equals(state)&&cache!=null&&!WorkbenchResourceGuard.expired(cache.get("expired"))) {
                closePrevious(current,request,coordination,proof);
                db.update("UPDATE agent_summary_cache_lease SET state='closed',evidence_required=FALSE,reconcile_token_hash=NULL,contender_identity=NULL,reconcile_expiry=NULL WHERE environment_id=? AND actor_user_id=? AND cache_key=? AND fencing_token=? AND state='reconcile_required'",
                        env(request),current.caller().actorUserId(),key(request),coordination.get("fencing_token"));
                ObjectNode result=present();operations.accepted(current,"cache.reconcile",operation,requestHash,result);return result;
            }
            boolean sameCompletedOwner="committed".equals(state)&&closed
                    &&current.caller().runId().equals(previous.path("ownerRunId").asText())
                    &&current.caller().attemptId().equals(previous.path("ownerAttemptId").asText())
                    &&request.path("ownerCallId").asText().equals(previous.path("ownerCallId").asText())
                    &&request.path("fingerprint").asText().equals(previous.path("fingerprint").asText())
                    &&request.path("ledgerOwnerId").asText().equals(previous.path("ledgerOwnerId").asText())
                    &&completedOwnedSummary(current,request,coordination,previous,proof);
            if(closed&&!sameCompletedOwner) {
                if(!freshRequest||permit==null)throw WorkbenchException.fail("previous_result_incomplete");
                retryOwner.recheckPermit(permit,current,request,requestHash,coordination,proof);
            }
            if(absent)retryOwner.recheckUnattemptedDispatch(current);
            requireFreshReconcileProof(current,request,coordination,proof);
            closePrevious(current,request,coordination,proof);
            ObjectNode grantRequest=request.deepCopy();grantRequest.set("operationId",contender.get("operationId"));
            ObjectNode result=newGrant(current,grantRequest,
                    (int)WorkbenchJson.integer(contender.get("ttlSeconds"),1,120,"lease_reconcile_conflict"),
                    (int)WorkbenchJson.integer(contender.get("cacheWriteMaxBytes"),1,65536,"lease_reconcile_conflict"),
                    contender.path("requestHash").asText());
            operations.accepted(current,"cache.reconcile",operation,requestHash,result);return result;
        });
    }
    private Map<String,Object> live(WorkbenchResourceGuard.Context c,ObjectNode n){var r=coordination(c,n);ObjectNode wanted=owner(c,n,WorkbenchJson.integer(n.get("fencingToken"),1,Long.MAX_VALUE,"cache_lease_lost"));if(!exact(wanted,r)||wanted.path("fencingToken").asLong()!=WorkbenchResourceGuard.number(r.get("fencing_token"))||!"held".equals(r.get("state"))||WorkbenchResourceGuard.number(r.get("expires_ms"))<=db.now())throw WorkbenchException.fail("cache_lease_lost");return r;}
    public ObjectNode renew(WorkbenchResourceGuard.Context c,ObjectNode n){input.acceptedCacheIdentity(c,n);return tx.execute(status->{begin(c,n,"summary-cache.renew");fenceLock();var r=live(c,n);int ttl=(int)WorkbenchJson.integer(n.get("ttlSeconds"),1,120,"bad_plan_node");int changed=db.update("UPDATE agent_summary_cache_lease SET renewed_at=NOW(3),expires_at=TIMESTAMPADD(SECOND,?,NOW(3)) WHERE environment_id=? AND actor_user_id=? AND cache_key=? AND fencing_token=? AND owner_run_id=? AND owner_call_id=? AND owner_attempt_id=? AND fingerprint=? AND ledger_owner_id=? AND state='held' AND expires_at>NOW(3)",ttl,env(n),c.caller().actorUserId(),key(n),r.get("fencing_token"),c.caller().runId(),n.path("ownerCallId").asText(),c.caller().attemptId(),n.path("fingerprint").asText(),n.path("ledgerOwnerId").asText());if(changed!=1)throw WorkbenchException.fail("cache_lease_lost");ObjectNode out=object();out.put("renewed",true);out.put("fencingToken",WorkbenchResourceGuard.number(r.get("fencing_token")));out.put("expiresAt",db.now()+ttl*1000L);return out;});}
    private ObjectNode recordMiss(WorkbenchResourceGuard.Context c,ObjectNode n,Map<String,Object> location,String reason){
        String verificationId=(String)location.get("original_input_verification_id");
        if(verificationId==null||verificationId.isBlank())throw WorkbenchException.fail("input_proof_mismatch");
        var prior=db.row("SELECT actor_user_id,run_id,response_json FROM agent_workbench_operation_receipt WHERE manifest_id=? AND attempt_id=? AND runtime_node_id=? AND operation_kind='cache.miss' AND operation_id=? FOR UPDATE",c.authority().path("manifestId").asText(),c.caller().attemptId(),c.caller().nodeId(),verificationId);
        ObjectNode miss;
        if(prior!=null){
            if(c.caller().actorUserId()!=WorkbenchResourceGuard.number(prior.get("actor_user_id"))||!c.caller().runId().equals(prior.get("run_id")))throw WorkbenchException.fail("page_request_conflict");
            miss=db.tree(prior.get("response_json"));
        }else{
            miss=object();miss.put("receiptVersion",1);miss.put("missReceiptId","cm_"+verificationId);
            miss.put("actorUserId",c.caller().actorUserId());miss.put("sessionId",c.caller().sessionId());
            miss.put("runId",c.caller().runId());miss.put("attemptId",c.caller().attemptId());
            miss.put("manifestId",c.authority().path("manifestId").asText());miss.put("nodeId",c.caller().nodeId());
            miss.put("summaryNodeId",(String)location.get("summary_node_id"));miss.set("unitRouteHash",n.get("unitRouteHash"));
            miss.put("inputVerificationId",verificationId);miss.set("environmentId",n.get("environmentId"));
            miss.set("cacheKey",n.get("cacheKey"));miss.put("reason",reason);miss.put("observedAt",db.now());
            operations.accepted(c,"cache.miss",verificationId,CanonicalJsonV3.hash(miss),miss);
        }
        ObjectNode out=object();out.put("hit",false);out.set("missReceipt",miss);return out;
    }
    public ObjectNode lookup(WorkbenchResourceGuard.Context c,ObjectNode n){
        ObjectNode currentEvidence=input.acceptedCacheIdentity(c,n);
        return tx.execute(status->{
            begin(c,n,"summary-cache.lookup");
            ObjectNode lockedEvidence=input.acceptedCacheIdentity(c,n);
            WorkbenchJson.same(lockedEvidence,currentEvidence,"source_changed");
            fenceLock();coordination(c,n);
            var location=db.row("SELECT summary_node_id,original_input_verification_id FROM agent_workbench_summary_node WHERE corpus_view_id=? AND runtime_node_id=? AND unit_route_hash=?",c.projection().path("corpusViewId").asText(),c.caller().nodeId(),n.path("unitRouteHash").asText());
            if(location==null)throw WorkbenchException.fail("summary_identity_mismatch");
            var cached=cached(c,n);ObjectNode out=object();
            if(cached==null)return recordMiss(c,n,location,"absent");
            if(WorkbenchResourceGuard.expired(cached.get("expired"))){quota.deleteExpiredUnprotected(env(n),c.caller().actorUserId(),key(n));return recordMiss(c,n,location,"expired");}
            ObjectNode cachedEvidence=db.tree(cached.get("cache_identity_json"));
            if(!cachedEvidence.path("semanticIdentity").isObject()||!cachedEvidence.path("historyIdentity").isObject()
                    ||!cachedEvidence.path("semanticIdentity").equals(n.get("cacheIdentity"))
                    ||!cachedEvidence.path("historyIdentity").equals(lockedEvidence.get("historyIdentity")))return recordMiss(c,n,location,"identity_mismatch");
            String leaseId=WorkbenchJson.id(n.get("leaseId"));
            String ownerToken=WorkbenchJson.text(n.get("ownerToken"),256,"lease_lost");
            var executionLease=execution.requireLive(c,leaseId,ownerToken,true);
            if(!"execute".equals(executionLease.get("kind")))throw WorkbenchException.fail("lease_lost");
            long leaseVersion=WorkbenchResourceGuard.number(executionLease.get("lease_version"));
            String ownerTokenHash=WorkbenchCrypto.sha(ownerToken);
            if(!WorkbenchCrypto.equal((String)executionLease.get("owner_token_hash"),ownerTokenHash))throw WorkbenchException.fail("lease_lost");
            ArrayNode closure;
            try{closure=WorkbenchJson.array(db.mapper().readTree((String)cached.get("source_refs_json")),32768,"summary_result_invalid");}
            catch(java.io.IOException e){throw WorkbenchException.fail("summary_result_invalid");}
            for(var ref:closure)sources.requireCurrent(c,ref);
            ObjectNode payload=db.tree(cached.get("payload")),receipt=db.tree(cached.get("semantic_receipt_json"));
            String digest=CanonicalJsonV3.hash(payload);
            if(!digest.equals(cached.get("payload_sha256"))||!digest.equals(receipt.path("semanticPayloadSha256").asText())
                    ||!CanonicalJsonV3.hash(closure).equals(receipt.path("stableSourceRefsHash").asText()))throw WorkbenchException.fail("cache_key_conflict");
            String holder=WorkbenchJson.text(n.get("holderId"),128,"lease_lost");
            ObjectNode pin=object();pin.set("leaseId",n.get("leaseId"));pin.set("ownerToken",n.get("ownerToken"));pin.put("holderId",holder);pin.put("operationId",WorkbenchBootstrapService.id("hp"));
            ArrayNode targets=db.mapper().createArrayNode();ObjectNode target=object();target.put("refKind","cache");target.put("refId",key(n));targets.add(target);pin.set("refs",targets);
            ObjectNode holds=execution.pin(c,pin,WorkbenchCrypto.sha(db.encode(pin)));
            var inputRow=db.row("SELECT receipt_json FROM agent_workbench_input_verification WHERE verification_id=?",location.get("original_input_verification_id"));
            if(inputRow==null)throw WorkbenchException.fail("input_proof_mismatch");
            ObjectNode i=db.tree(inputRow.get("receipt_json")),hit=object();
            hit.put("receiptVersion",2);hit.put("cacheHitReceiptId",WorkbenchBootstrapService.id("ch"));hit.put("actorUserId",c.caller().actorUserId());
            hit.set("environmentId",n.get("environmentId"));hit.put("runId",c.caller().runId());hit.put("attemptId",c.caller().attemptId());hit.put("nodeId",c.caller().nodeId());
            hit.put("summaryNodeId",(String)location.get("summary_node_id"));hit.set("unitRouteHash",n.get("unitRouteHash"));hit.set("unitParentBindingsHash",i.get("unitParentBindingsHash"));
            hit.set("modelInputSemanticHash",i.get("modelInputSemanticHash"));hit.set("cacheKey",n.get("cacheKey"));hit.put("cachePayloadSha256",digest);hit.put("semanticPayloadSha256",digest);
            hit.set("outputSchemaVersion",receipt.get("outputSchemaVersion"));hit.set("stableSourceRefsHash",receipt.get("stableSourceRefsHash"));hit.set("inputVerificationId",i.get("verificationId"));
            hit.set("refHold",holds.path("holds").get(0));hit.put("issuedAt",db.now());hit.put("expiresAt",db.now()+120000);hit.put("receiptSignature",crypto.sign("WBCH1",hit,"receiptSignature"));
            operations.accepted(c,"cache.hit",hit.path("cacheHitReceiptId").asText(),WorkbenchCrypto.sha(db.encode(hit)),hit);
            db.update("UPDATE agent_workbench_ref SET metadata_json=? WHERE manifest_id=? AND ref_kind='cache' AND ref_id=? AND holder_id=? AND lease_id=? AND actor_user_id=? AND run_id=? AND attempt_id=? AND state='active'",db.encode(hit),c.authority().path("manifestId").asText(),key(n),holder,leaseId,c.caller().actorUserId(),c.caller().runId(),c.caller().attemptId());
            db.update("UPDATE agent_summary_cache SET last_used_at=NOW(3) WHERE environment_id=? AND actor_user_id=? AND cache_key=?",env(n),c.caller().actorUserId(),key(n));
            out.put("hit",true);out.set("payload",payload);out.set("receipt",hit);out.set("refHold",hit.get("refHold"));out.put("leaseVersion",leaseVersion);out.put("ownerTokenHash",ownerTokenHash);return out;
        });
    }
    private void requireChatVersion(WorkbenchResourceGuard.Context c,long chat,long append,long mutation){
        var version=db.row("SELECT s.append_version,s.mutation_version,v.mutation_version AS current_mutation FROM agent_workbench_snapshot s JOIN agent_workbench_manifest_chat mc ON mc.manifest_id=s.manifest_id AND mc.chat_id=s.chat_id AND mc.latest_snapshot_seq=s.snapshot_seq JOIN agent_fact_chat_versions v ON v.chat_id=s.chat_id WHERE s.manifest_id=? AND s.chat_id=? AND s.state='valid'",c.authority().path("manifestId").asText(),chat);
        if(version==null||append!=WorkbenchResourceGuard.number(version.get("append_version"))||mutation!=WorkbenchResourceGuard.number(version.get("mutation_version"))||mutation!=WorkbenchResourceGuard.number(version.get("current_mutation")))throw WorkbenchException.fail("source_changed");
    }
    private void requireSourceVersion(WorkbenchResourceGuard.Context c,ObjectNode request,ObjectNode unit){
        if(unit.hasNonNull("catalogId")){
            WorkbenchJson.exact(request.get("sourceVersion"),"appendVersion","mutationVersion");
            long append=WorkbenchJson.integer(request.path("sourceVersion").get("appendVersion"),0,Long.MAX_VALUE,"source_changed"),mutation=WorkbenchJson.integer(request.path("sourceVersion").get("mutationVersion"),0,Long.MAX_VALUE,"source_changed");
            var catalog=db.row("SELECT chat_id FROM agent_fact_chunk_catalog WHERE catalog_id=?",unit.path("catalogId").asText());
            if(catalog==null)throw WorkbenchException.fail("source_changed");
            requireChatVersion(c,WorkbenchResourceGuard.number(catalog.get("chat_id")),append,mutation);
            return;
        }
        if(!"root".equals(unit.path("unitKind").asText())||!unit.path("exportsLogical").asBoolean())throw WorkbenchException.fail("source_changed");
        WorkbenchJson.exact(request.get("sourceVersion"),"chats");
        ArrayNode chats=WorkbenchJson.array(request.path("sourceVersion").get("chats"),200,"source_changed");
        var expectedChats=c.caller().scope().chatIds().stream().sorted().toList();
        if(expectedChats.isEmpty()||chats.size()!=expectedChats.size())throw WorkbenchException.fail("source_changed");
        for(int idx=0;idx<expectedChats.size();idx++){
            ObjectNode item=WorkbenchJson.object(chats.get(idx),"source_changed");
            WorkbenchJson.exact(item,"chatId","appendVersion","mutationVersion");
            long chat=WorkbenchJson.integer(item.get("chatId"),1,Long.MAX_VALUE,"source_changed");
            if(chat!=expectedChats.get(idx))throw WorkbenchException.fail("source_changed");
            requireChatVersion(c,chat,WorkbenchJson.integer(item.get("appendVersion"),0,Long.MAX_VALUE,"source_changed"),WorkbenchJson.integer(item.get("mutationVersion"),0,Long.MAX_VALUE,"source_changed"));
        }
    }
    private void requireBoundProofs(WorkbenchResourceGuard.Context c,ObjectNode request,ObjectNode unit){reader.requireCompletionProofIds(c,request.get("completionProofIds"),new WorkbenchProofNamespaceResolver(db,crypto).resolve(c,unit));}
    public ObjectNode commit(WorkbenchResourceGuard.Context c,ObjectNode n,String requestHash){ObjectNode currentEvidence=input.acceptedCacheIdentity(c,n);String route=WorkbenchJson.hash(n.get("unitRouteHash"));var location=db.row("SELECT summary_node_id FROM agent_workbench_summary_node WHERE corpus_view_id=? AND runtime_node_id=? AND unit_route_hash=?",c.projection().path("corpusViewId").asText(),c.caller().nodeId(),route);if(location==null)throw WorkbenchException.fail("summary_identity_mismatch");ObjectNode unit=units.resolveUnit(c,(String)location.get("summary_node_id"),route);var i=db.row("SELECT receipt_json,step_context_json,stable_source_refs_json FROM agent_workbench_input_verification WHERE verification_id=?",unit.path("originalInputVerificationId").asText());if(i==null||!unit.path("originalInputVerificationId").equals(n.get("originalInputVerificationId")))throw WorkbenchException.fail("input_proof_mismatch");requireSourceVersion(c,n,unit);String operation=WorkbenchJson.id(n.get("operationId"));ObjectNode accepted=tx.execute(status->{begin(c,n,"summary-cache.commit");requireSourceVersion(c,n,unit);fenceLock();ObjectNode replay=operations.replay(c,"cache.commit",operation,requestHash);if(replay!=null)return replay;requireBoundProofs(c,n,unit);return null;});if(accepted!=null)return accepted;var execute=db.row("SELECT lease_id,holder_id FROM agent_workbench_lease WHERE manifest_id=? AND actor_user_id=? AND run_id=? AND attempt_id=? AND kind='execute' AND state='active' AND expires_at>NOW(3)",c.authority().path("manifestId").asText(),c.caller().actorUserId(),c.caller().runId(),c.caller().attemptId());if(execute==null)throw WorkbenchException.fail("lease_lost");var verified=metadata.own(c,unit,db.tree(i.get("step_context_json")),n.get("summaryResultRef"),"cache_commit",operation,key(n),(String)execute.get("lease_id"),(String)execute.get("holder_id"));if(!verified.receipt().path("producerCallId").equals(n.get("ownerCallId"))||!verified.receipt().path("callFingerprint").equals(n.get("fingerprint"))||!verified.receipt().path("receiptDigest").equals(n.get("summaryReceiptDigest"))||!"complete".equals(verified.receipt().path("resultState").asText()))throw WorkbenchException.fail("summary_result_invalid");ObjectNode payload=WorkbenchJson.object(n.get("payload"),"summary_result_invalid");ObjectNode envelope=n.deepCopy();envelope.remove("payload");if(db.encode(envelope).getBytes(java.nio.charset.StandardCharsets.UTF_8).length>32768)throw WorkbenchException.fail("body_too_large");byte[] bytes=payloads.validate(payload,verified.sources(),verified.receipt().path("stableSourceRefsHash").asText(),unit.path("rawSourceBindings").size()+unit.path("parentEdges").size());String sha=CanonicalJsonV3.sha256(bytes);if(!sha.equals(WorkbenchJson.hash(n.get("payloadSha256")))||!sha.equals(verified.receipt().path("semanticPayloadSha256").asText())||bytes.length!=verified.receipt().path("payloadBytes").asInt())throw WorkbenchException.fail("cache_key_conflict");WorkbenchJson.same(verified.sources(),n.get("sourceRefs"),"input_proof_mismatch");
        return tx.execute(status->{begin(c,n,"summary-cache.commit");requireSourceVersion(c,n,unit);fenceLock();ObjectNode repeated=operations.replay(c,"cache.commit",operation,requestHash);if(repeated!=null)return repeated;requireBoundProofs(c,n,unit);var lease=live(c,n);for(var ref:verified.sources())sources.requireCurrent(c,ref);var existing=cached(c,n);boolean existingCompatible=false;if(existing!=null&&!WorkbenchResourceGuard.expired(existing.get("expired"))){ObjectNode oldEvidence=db.tree(existing.get("cache_identity_json"));existingCompatible=oldEvidence.path("semanticIdentity").equals(currentEvidence.path("semanticIdentity"))&&oldEvidence.path("historyIdentity").equals(currentEvidence.path("historyIdentity"));}if(existingCompatible&&!sha.equals(existing.get("payload_sha256")))throw WorkbenchException.fail("cache_key_conflict");boolean cached=lease.get("quota_reservation_id")!=null;boolean saved=existingCompatible||(cached&&existing==null);if(cached&&existing==null){var reservation=db.row("SELECT reserved_bytes FROM agent_workbench_cache_reservation WHERE reservation_id=?",lease.get("quota_reservation_id"));if(reservation==null||bytes.length>WorkbenchResourceGuard.number(reservation.get("reserved_bytes")))throw WorkbenchException.fail("payload_too_large");db.update("INSERT INTO agent_summary_cache(environment_id,actor_user_id,cache_key,cache_identity_json,payload,payload_sha256,payload_bytes,source_refs_json,semantic_receipt_json,producer_run_id,created_at,last_used_at,expires_at) VALUES(?,?,?,?,?,?,?,?,?,?,NOW(3),NOW(3),TIMESTAMPADD(DAY,30,NOW(3)))",env(n),c.caller().actorUserId(),key(n),db.encode(currentEvidence),new String(bytes,java.nio.charset.StandardCharsets.UTF_8),sha,bytes.length,db.encode(verified.sources()),db.encode(verified.receipt()),c.caller().runId());quota.commit(env(n),c.caller().actorUserId(),(String)lease.get("quota_reservation_id"),bytes.length,true);}else if(cached)quota.commit(env(n),c.caller().actorUserId(),(String)lease.get("quota_reservation_id"),0,false);int closed=db.update("UPDATE agent_summary_cache_lease SET state='closed',last_commit_operation_id=?,payload_sha256=?,evidence_required=FALSE WHERE environment_id=? AND actor_user_id=? AND cache_key=? AND fencing_token=? AND owner_run_id=? AND owner_call_id=? AND owner_attempt_id=? AND fingerprint=? AND ledger_owner_id=? AND state='held' AND expires_at>NOW(3)",operation,sha,env(n),c.caller().actorUserId(),key(n),lease.get("fencing_token"),c.caller().runId(),n.path("ownerCallId").asText(),c.caller().attemptId(),n.path("fingerprint").asText(),n.path("ledgerOwnerId").asText());if(closed!=1)throw WorkbenchException.fail("cache_lease_lost");db.update("INSERT INTO agent_summary_cache_lease_history(environment_id,actor_user_id,cache_key,fencing_token,owner_identity_json,closing_state,closure_proof_ref,dispatch_evidence_json,evidence_required,closed_at) VALUES(?,?,?,?,?,'closed',?,?,FALSE,NOW(3)) ON DUPLICATE KEY UPDATE closing_state='closed',closure_proof_ref=VALUES(closure_proof_ref),dispatch_evidence_json=VALUES(dispatch_evidence_json),evidence_required=FALSE,closed_at=NOW(3)",env(n),c.caller().actorUserId(),key(n),lease.get("fencing_token"),db.encode(owner(lease)),verified.receipt().path("receiptId").asText(),db.encode(verified.receipt()));ObjectNode out=object();out.put("accepted",true);out.put("cached",saved);out.put("status",saved?"cached":"not_cached");out.set("fencingToken",n.get("fencingToken"));operations.accepted(c,"cache.commit",operation,requestHash,out);return out;});}
    public ObjectNode release(ObjectNode n){String env=env(n),key=key(n);WorkbenchJson.id(n.get("ownerCallId"));WorkbenchJson.hash(n.get("fingerprint"));WorkbenchJson.id(n.get("ledgerOwnerId"));long fence=WorkbenchJson.integer(n.get("fencingToken"),1,Long.MAX_VALUE,"cache_lease_lost");return tx.execute(status->{quota.lock(env,n.path("actorUserId").asLong());fenceLock();var r=db.row("SELECT * FROM agent_summary_cache_lease WHERE environment_id=? AND actor_user_id=? AND cache_key=? FOR UPDATE",env,n.path("actorUserId").asLong(),key);if(r==null||!n.path("runId").asText().equals(r.get("owner_run_id"))||!n.path("attemptId").asText().equals(r.get("owner_attempt_id"))||!n.path("ownerCallId").asText().equals(r.get("owner_call_id"))||!n.path("fingerprint").asText().equals(r.get("fingerprint"))||!n.path("ledgerOwnerId").asText().equals(r.get("ledger_owner_id"))||fence!=WorkbenchResourceGuard.number(r.get("fencing_token")))throw WorkbenchException.fail("cache_lease_lost");if(!"closed".equals(r.get("state"))){quota.release(env,n.path("actorUserId").asLong(),(String)r.get("quota_reservation_id"));db.update("UPDATE agent_summary_cache_lease SET state='closed',evidence_required=TRUE WHERE environment_id=? AND actor_user_id=? AND cache_key=? AND fencing_token=?",env,n.path("actorUserId").asLong(),key,fence);db.update("INSERT IGNORE INTO agent_summary_cache_lease_history(environment_id,actor_user_id,cache_key,fencing_token,owner_identity_json,closing_state,evidence_required,closed_at) VALUES(?,?,?,?,?,'closed',TRUE,NOW(3))",env,n.path("actorUserId").asLong(),key,fence,db.encode(owner(r)));}ObjectNode out=object();out.put("released",true);out.put("state","closed");out.put("fencingToken",fence);return out;});}
}
