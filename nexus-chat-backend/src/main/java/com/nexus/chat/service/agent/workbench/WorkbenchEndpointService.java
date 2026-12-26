package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import java.util.List;

/** All original WB Java producer entry points with strict A/K/M/O/E/L keys.
 * Only the actual T3 role resolver is a runtime port; source/unit/input/cache/
 * lease/ref/quota/GC implementations are the T1 services, never placeholders. */
@Service
public final class WorkbenchEndpointService {
    private static final String[] E={"environmentId","cacheKey","cacheIdentity","unitRouteHash","inputSemanticProof","readerId","parentResultBindings"};
    private static final String[] L={"ownerCallId","fingerprint","ledgerOwnerId"};
    private final WorkbenchEnvelopes envelopes;
    private final com.nexus.chat.repository.agent.WorkbenchStateRepository db;
    private final WorkbenchResourceGuard guard;
    private final WorkbenchCorpusService corpus;
    private final SummaryUnitDagOwner units;
    private final WorkbenchInputSemanticVerifier input;
    private final WorkbenchSummaryReadService summaries;
    private final WorkbenchCacheService cache;
    private final WorkbenchLeaseService leases;
    private final ObjectProvider<WorkbenchRuntimePorts.RoleResolver> roles;
    public WorkbenchEndpointService(WorkbenchEnvelopes envelopes,com.nexus.chat.repository.agent.WorkbenchStateRepository db,WorkbenchResourceGuard guard,WorkbenchCorpusService corpus,SummaryUnitDagOwner units,WorkbenchInputSemanticVerifier input,WorkbenchSummaryReadService summaries,WorkbenchCacheService cache,WorkbenchLeaseService leases,ObjectProvider<WorkbenchRuntimePorts.RoleResolver> roles){this.envelopes=envelopes;this.db=db;this.guard=guard;this.corpus=corpus;this.units=units;this.input=input;this.summaries=summaries;this.cache=cache;this.leases=leases;this.roles=roles;}
    private String[] extra(String[] base,String... fields){java.util.ArrayList<String> all=new java.util.ArrayList<>(List.of(base));all.addAll(List.of(fields));return all.toArray(String[]::new);}
    private String[] cacheFields(boolean ledger,String... fields){return extra(ledger?extra(E,L):E,fields);}
    private String id(ObjectNode n,String k){return WorkbenchJson.id(n.get(k));}
    private String text(ObjectNode n,String k,int cap){return WorkbenchJson.text(n.get(k),cap,"bad_plan_node");}
    private int integer(ObjectNode n,String k,int lo,int hi){return (int)WorkbenchJson.integer(n.get(k),lo,hi,"bad_plan_node");}
    private String nullableText(ObjectNode n,String k){if(!n.has(k))throw WorkbenchException.fail("unknown_field");return n.path(k).isNull()?null:id(n,k);}
    public ObjectNode invoke(String suffix,ObjectNode n,byte[] raw){String hash=CanonicalJsonV3.sha256(raw);return switch(suffix){
        case "chunks/list" -> corpus.list(envelopes.current(n,"chunks.list","chatId","cursor","limit","summaryIdentity"),WorkbenchJson.integer(n.get("chatId"),1,Long.MAX_VALUE,"bad_plan_node"),nullableText(n,"cursor"),integer(n,"limit",1,64),n.get("summaryIdentity"));
        case "chunks/dirty" -> corpus.dirty(envelopes.current(n,"chunks.dirty","catalogIds","summaryIdentity"),n.get("catalogIds"),n.get("summaryIdentity"));
        case "chunks/commit" -> chunks(n,hash);
        case "summary-input/verify" -> summaryInput(n);
        case "summary-results/authorize" -> summaries.authorize(envelopes.current(n,"summary-results.authorize","receiverSummaryNodeId","unitRouteHash","stepContext","parentResultBindings","leaseId","ownerToken","holderId","operationId"),n);
        case "summary-cache/lookup" -> cache.lookup(envelopes.current(n,"summary-cache.lookup",cacheFields(false,"leaseId","ownerToken","holderId")),n);
        case "summary-cache/lease" -> cache.acquire(envelopes.current(n,"summary-cache.lease",cacheFields(true,"operationId","ttlSeconds","cacheWriteMaxBytes")),n,hash);
        case "summary-cache/reconcile" -> cache.reconcile(envelopes.current(n,"summary-cache.reconcile",cacheFields(true,"operationId","reconcileToken","ledgerProof")),n,hash);
        case "summary-cache/renew" -> cache.renew(envelopes.current(n,"summary-cache.renew",cacheFields(true,"fencingToken","ttlSeconds")),n);
        case "summary-cache/commit" -> cache.commit(envelopes.current(n,"summary-cache.commit",cacheFields(true,"operationId","fencingToken","payload","payloadSha256","sourceRefs","sourceVersion","completionProofIds","originalInputVerificationId","summaryResultRef","summaryReceiptDigest")),n,hash);
        case "summary-cache/release" -> releaseCache(n);
        case "leases/acquire" -> leases.acquire(envelopes.current(n,"leases.acquire","kind","holderId","operationId","ttlSeconds"),n,hash);
        case "leases/renew" -> leases.renew(envelopes.current(n,"leases.renew","leaseId","ownerToken","leaseVersion","ttlSeconds"),n);
        case "leases/release" -> releaseLease(n);
        case "refs/pin" -> leases.pin(envelopes.current(n,"refs.pin","leaseId","ownerToken","holderId","operationId","refs"),n,hash);
        case "refs/renew" -> leases.renewRefs(envelopes.current(n,"refs.renew","leaseId","ownerToken","holderId","holds"),n);
        case "refs/unpin" -> unpin(n);
        default -> throw WorkbenchException.fail("unknown_field");
    };}
    private ObjectNode summaryInput(ObjectNode n){
        String phase=WorkbenchJson.text(n.get("verificationPhase"),32,"bad_plan_node");
        if("lease_recheck".equals(phase)){
            WorkbenchResourceGuard.Context c=envelopes.current(n,"summary-input.verify","verificationPhase","summaryNodeId","unitRouteHash","stepContext",
                "expectedStoreId","expectedLedgerOwnerId","expectedLeaseId","expectedHolderId","expectedLeaseVersion","expectedOwnerTokenHash");
            return input.recheckLeaseStep(c,n);
        }
        if(!java.util.Set.of("dispatch","completion").contains(phase))throw WorkbenchException.fail("bad_plan_node");
        WorkbenchResourceGuard.Context c=envelopes.current(n,"summary-input.verify","verificationPhase","originalInputVerificationId","unitKind","summaryNodeId","unitRouteHash","stepContext","historyClosure","sourceMembers","readerId","parentResultBindings","inputSemanticProof","cacheHitReceiptId","cacheHitLeaseId","cacheHitHolderId","cacheHitLeaseVersion","cacheHitOwnerTokenHash");
        return input.verify(c,n);
    }
    private ObjectNode chunks(ObjectNode n,String hash){String operation=text(n,"operation",16);if(!java.util.Set.of("register","finish").contains(operation))throw WorkbenchException.fail("bad_plan_node");String[] common={"operation","operationId","catalogId","expectedCatalogVersion","corpusViewId","expectedCorpusVersion","projectionId","expectedProjectionVersion","projectionHash","summaryIdentity"};var c=envelopes.current(n,"chunks.commit",extra(common,"register".equals(operation)?new String[]{"registrationPhase","registrations"}:new String[]{"summaryNodeId","unitRouteHash","expectedNodeVersion","inputHash","originalInputVerificationId","state","resultRef","completionProofIds"}));id(n,"operationId");id(n,"corpusViewId");id(n,"projectionId");WorkbenchJson.hash(n.get("projectionHash"));WorkbenchJson.integer(n.get("expectedCorpusVersion"),1,Long.MAX_VALUE,"catalog_version_conflict");WorkbenchJson.integer(n.get("expectedProjectionVersion"),1,Long.MAX_VALUE,"catalog_version_conflict");if(!n.has("catalogId")||!n.has("expectedCatalogVersion"))throw WorkbenchException.fail("unknown_field");if(!n.path("catalogId").isNull()){id(n,"catalogId");WorkbenchJson.integer(n.get("expectedCatalogVersion"),1,Long.MAX_VALUE,"catalog_version_conflict");}else if(!n.path("expectedCatalogVersion").isNull())throw WorkbenchException.fail("bad_plan_node");return "register".equals(operation)?units.registerRoutes(c,n,hash):units.finish(c,n,hash);}
    private ObjectNode releaseCache(ObjectNode n){envelopes.release(n,"environmentId","cacheKey","ownerCallId","fingerprint","ledgerOwnerId","fencingToken");return cache.release(n);}
    private ObjectNode releaseLease(ObjectNode n){envelopes.release(n,"leaseId","ownerToken");return leases.release(n);}
    private ObjectNode unpin(ObjectNode n){envelopes.release(n,"leaseId","ownerToken","holderId","holds");return leases.unpin(n);}
    public ResponseEntity<?> resolveRoleRuntime(ObjectNode n,byte[] raw){var c=envelopes.current(n,"system".equals(n.path("planPhase").asText())?"role.system-resolve":"role.logical-resolve","catalogVersion","planPhase","planSchemaVersion","planHash","nodes","scopeBindings");WorkbenchJson.hash(n.get("planHash"));var resolver=roles.getIfAvailable();if(resolver==null)throw WorkbenchException.fail("caller_not_ready");var response=resolver.resolve(c,n,raw);guard.recheck(c,"system".equals(n.path("planPhase").asText())?"role.system-resolve":"role.logical-resolve");byte[] responseRaw=response.rawBody();if(responseRaw.length>262144)throw WorkbenchException.fail("role_runtime_too_large");ObjectNode body=response.body();WorkbenchJson.same(WorkbenchJson.parse(db.mapper(),responseRaw),body,"model_bundle_conflict");WorkbenchJson.exact(body,"version","manifestId","runId","attemptId","catalogVersion","safeConfig","planPhase","planSchemaVersion","planHash","nodeBindingsHash","runtimeBindingHash","authorityVersion","bindings","expiresAt","roleRuntime");if(body.path("version").asInt()!=2||!c.caller().runId().equals(body.path("runId").asText())||!c.caller().attemptId().equals(body.path("attemptId").asText())||!body.path("planHash").equals(n.get("planHash")))throw WorkbenchException.fail("model_bundle_conflict");WorkbenchJson.integer(body.get("version"),2,2,"model_bundle_conflict");WorkbenchJson.integer(body.get("authorityVersion"),1,Long.MAX_VALUE,"model_bundle_conflict");WorkbenchJson.integer(body.get("expiresAt"),db.now()+1,db.now()+120000,"model_bundle_conflict");for(String key:new String[]{"manifestId","planPhase","planSchemaVersion","catalogVersion"})WorkbenchJson.same(body.get(key),"manifestId".equals(key)?c.authority().get("manifestId"):n.get(key),"model_bundle_conflict");WorkbenchJson.same(body.get("safeConfig"),c.authority().get("configRef"),"model_bundle_conflict");if(body.path("authorityVersion").asLong()!=c.authority().path("authorityVersion").asLong())throw WorkbenchException.fail("model_bundle_conflict");for(String key:new String[]{"nodeBindingsHash","runtimeBindingHash"})WorkbenchJson.hash(body.get(key),"model_bundle_conflict");WorkbenchJson.array(body.get("bindings"),8,"model_bundle_conflict");WorkbenchJson.array(body.get("roleRuntime"),8,"model_bundle_conflict");int headerBytes=0;for(var h:response.headers().entrySet()){if(h.getValue().contains("\n")||h.getValue().contains("\r"))throw WorkbenchException.fail("model_bundle_conflict");if(h.getKey().toLowerCase(java.util.Locale.ROOT).startsWith("x-model-")&&!"X-Model-Bundle".equals(h.getKey()))throw WorkbenchException.fail("model_bundle_conflict");headerBytes+=h.getKey().length()+h.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8).length+4;}if(headerBytes>32768)throw WorkbenchException.fail("role_bundle_too_large");String bundle=response.headers().get("X-Model-Bundle");if(bundle!=null){if(bundle.length()>16384||bundle.contains("\n")||bundle.contains("\r"))throw WorkbenchException.fail("role_bundle_too_large");try{if(java.util.Base64.getDecoder().decode(bundle).length>12288)throw WorkbenchException.fail("role_bundle_too_large");}catch(IllegalArgumentException e){throw WorkbenchException.fail("model_bundle_conflict");}}if(CanonicalJsonV3.bytes(body).length>262144)throw WorkbenchException.fail("role_runtime_too_large");ResponseEntity.BodyBuilder result=ResponseEntity.ok().contentType(org.springframework.http.MediaType.APPLICATION_JSON);response.headers().forEach(result::header);return result.body(responseRaw);}
}
