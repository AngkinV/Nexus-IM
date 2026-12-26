package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.dto.agent.AgentEnums;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.dto.agent.WorkbenchDtos;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.agent.AgentRunRecord;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.agent.AgentRunRecordRepository;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.agent.AgentRunService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkbenchReplayAuthorizerServiceTest {
    @Test void authenticatedStartPersistsOnlySafeOwnedRetryConfirmation() throws Exception {
        var fixture=new Fixture();
        ObjectNode confirmation=(ObjectNode)fixture.context.authority().get("retryConfirmation");
        assertEquals(Fixture.PREVIOUS,confirmation.path("previousRunId").asText());
        assertEquals(Fixture.CURRENT,confirmation.path("currentRunId").asText());
        assertEquals(Fixture.ACTOR,confirmation.path("actorUserId").asLong());
        assertEquals(Fixture.SESSION,confirmation.path("sessionId").asText());
        assertEquals(fixture.store,confirmation.get("previousStoreIdentity"));
        assertFalse(confirmation.toString().contains(Fixture.USER_TASK));
        assertFalse(confirmation.has("userInput"));assertFalse(confirmation.has("modelBundle"));
        assertFalse(confirmation.has("writerGeneration"));assertFalse(confirmation.has("confirmed"));
        verify(fixture.registration).complete(any());
        assertTrue(fixture.runs.workbenchRetryAuthority(Fixture.ACTOR,Fixture.SESSION,Fixture.CURRENT).isPresent());
    }

    @Test void distinctRegisteredCallWithRealClosedProofCanBePermitted() throws Exception {
        for(String state:List.of("committed","failed","rejected")) {
            var fixture=new Fixture();fixture.proof.put("status",state);fixture.signProof();
            String originalInput=fixture.db.encode(fixture.oldReceipt);
            assertTrue(fixture.authorizer.permitsNewCall(fixture.context,fixture.previous,fixture.proof));
            assertNotNull(fixture.authorizer.bindReconcile(fixture.context,fixture.previous,fixture.proof,fixture.request,Fixture.REQUEST_HASH));
            assertEquals(originalInput,fixture.db.encode(fixture.oldReceipt));
            assertTrue(fixture.oldReceipt.path("expiresAt").asLong()<fixture.now);
        }
    }

    @Test void absenceOfAuthenticatedRetryIntentCannotBeReplacedByRunOrAttemptNames() throws Exception {
        var fixture=new Fixture(false);
        assertFalse(fixture.authorizer.permitsNewCall(fixture.context,fixture.previous,fixture.proof));
        fixture.request.put("confirmed",true);
        assertFalse(fixture.authorizer.permitsNewCall(fixture.context,fixture.previous,fixture.proof));
    }

    @Test void authenticatedStartRejectsForeignPreviousOwnershipBeforeConfirmation() {
        assertThrows(AgentException.class,()->new Fixture(true,record->record.setUserId(99L)));
        assertThrows(AgentException.class,()->new Fixture(true,record->record.setSessionId("foreign_session")));
    }

    @Test void foreignActorOrSessionCannotSupplyPreviousOwnedRun() throws Exception {
        var actor=new Fixture();actor.records.get(Fixture.PREVIOUS).setUserId(99L);
        assertThrows(AgentException.class,()->actor.authorizer.permitsNewCall(actor.context,actor.previous,actor.proof));
        var session=new Fixture();session.records.get(Fixture.PREVIOUS).setSessionId("foreign_session");
        assertThrows(AgentException.class,()->session.authorizer.permitsNewCall(session.context,session.previous,session.proof));
    }

    @Test void changedParentScopeOrTaskFailsActualOwnedLookup() throws Exception {
        var scope=new Fixture();scope.changePrevious(payload->payload.set("scope",scope.json.valueToTree(scope.scope(Fixture.PREVIOUS,List.of(202L)))));
        assertEquals("scope_denied",assertThrows(WorkbenchException.class,()->scope.authorizer.permitsNewCall(scope.context,scope.previous,scope.proof)).reason());
        var task=new Fixture();task.changePrevious(payload->((ObjectNode)payload.get("workbenchTaskRequest")).put("historyMode","changed"));
        assertEquals("task_params_mismatch",assertThrows(WorkbenchException.class,()->task.authorizer.permitsNewCall(task.context,task.previous,task.proof)).reason());
    }

    @Test void manualAttemptAndInternalEpochDoNotCreateNewUserRetryConfirmation() throws Exception {
        var manual=new Fixture();manual.changeCurrent(payload->{
            payload.putArray("retiredAttempts").addObject().put("id",Fixture.ATTEMPT);
            payload.put("eventAttempt","manual_attempt_0002");payload.put("traceId","manual_trace_0002");
        });
        assertEquals("caller_retired",assertThrows(WorkbenchException.class,()->manual.authorizer.permitsNewCall(manual.context,manual.previous,manual.proof)).reason());
        var epoch=new Fixture();epoch.previous.put("ownerRunId",Fixture.CURRENT);epoch.proof.set("previous",epoch.previous.deepCopy());epoch.signProof();
        assertFalse(epoch.authorizer.permitsNewCall(epoch.context,epoch.previous,epoch.proof));
    }

    @Test void plannerSystemAndFactOnlyCannotObtainDataReplay() throws Exception {
        var system=new Fixture();var context=system.context;
        assertFalse(system.authorizer.permitsNewCall(new WorkbenchResourceGuard.Context("system",context.caller(),context.parent(),context.authority(),context.projection(),context.policy()),system.previous,system.proof));
        for(String kind:List.of("fact_only","planner","control","system")) {
            var fixture=new Fixture();fixture.runtime.put("nodePolicyKind",kind);
            assertFalse(fixture.authorizer.permitsNewCall(fixture.context,fixture.previous,fixture.proof));
        }
    }

    @Test void unknownInflightAndUnclosedEvidenceNeverPermitAnotherCall() throws Exception {
        for(String state:List.of("unknown","inflight","claimed","conflict","absent")) {
            var fixture=new Fixture();fixture.proof.put("status",state);fixture.signProof();
            assertFalse(fixture.authorizer.permitsNewCall(fixture.context,fixture.previous,fixture.proof));
        }
        var fixture=new Fixture();fixture.proof.put("streamClosed",false);fixture.signProof();
        assertFalse(fixture.authorizer.permitsNewCall(fixture.context,fixture.previous,fixture.proof));
    }

    @Test void signedProofStoreNonceTimingAndOwnerTamperAreRejected() throws Exception {
        var signature=new Fixture();signature.proof.put("requestNonce","tampered_nonce");
        assertEquals("unknown_previous_attempt",assertThrows(WorkbenchException.class,()->signature.authorizer.permitsNewCall(signature.context,signature.previous,signature.proof)).reason());
        var store=new Fixture();((ObjectNode)store.proof.get("storeIdentity")).put("issuer","foreign_issuer");store.signProof();
        assertThrows(WorkbenchException.class,()->store.authorizer.permitsNewCall(store.context,store.previous,store.proof));
        var expired=new Fixture();expired.proof.put("expiresAt",expired.now-1);expired.signProof();
        assertThrows(WorkbenchException.class,()->expired.authorizer.permitsNewCall(expired.context,expired.previous,expired.proof));
        var fence=new Fixture();fence.previous.put("fencingToken",9);fence.proof.set("previous",fence.previous.deepCopy());fence.signProof();
        assertEquals("lease_reconcile_conflict",assertThrows(WorkbenchException.class,()->fence.authorizer.permitsNewCall(fence.context,fence.previous,fence.proof)).reason());
    }

    @Test void currentMetadataNodeStepAndInputMustMatchOwnedAuthority() throws Exception {
        var meta=new Fixture();meta.changeCurrent(payload->((ObjectNode)((ObjectNode)payload.get("workbenchAuthority")).get("acceptedMetaReceipt")).put("metaReceiptId","changed_meta_0001"));
        assertEquals("caller_context_invalid",assertThrows(WorkbenchException.class,()->meta.authorizer.permitsNewCall(meta.context,meta.previous,meta.proof)).reason());
        var node=new Fixture();node.oldMetadata.put("nodeId","foreign_node_0001");
        assertEquals("caller_identity_mismatch",assertThrows(WorkbenchException.class,()->node.authorizer.permitsNewCall(node.context,node.previous,node.proof)).reason());
        var step=new Fixture();step.step.put("epoch",0);
        assertEquals("input_proof_mismatch",assertThrows(WorkbenchException.class,()->step.authorizer.permitsNewCall(step.context,step.previous,step.proof)).reason());
        var input=new Fixture();input.receipt.put("expiresAt",input.now-1);input.signInput(input.receipt);
        assertEquals("input_proof_mismatch",assertThrows(WorkbenchException.class,()->input.authorizer.permitsNewCall(input.context,input.previous,input.proof)).reason());
    }

    @Test void permissionIsBoundToActualContenderCallFrameAndRawOperation() throws Exception {
        var fixture=new Fixture();assertTrue(fixture.authorizer.permitsNewCall(fixture.context,fixture.previous,fixture.proof));
        ObjectNode call=fixture.request.deepCopy();call.put("ownerCallId","different_call_0002");
        assertEquals("lease_reconcile_conflict",assertThrows(WorkbenchException.class,()->fixture.authorizer.bindReconcile(fixture.context,fixture.previous,fixture.proof,call,Fixture.REQUEST_HASH)).reason());
        ObjectNode frame=fixture.request.deepCopy();((ObjectNode)frame.get("inputSemanticProof")).put("frame","changed");
        assertEquals("input_proof_mismatch",assertThrows(WorkbenchException.class,()->fixture.authorizer.bindReconcile(fixture.context,fixture.previous,fixture.proof,frame,Fixture.REQUEST_HASH)).reason());
        var permit=fixture.authorizer.bindReconcile(fixture.context,fixture.previous,fixture.proof,fixture.request,Fixture.REQUEST_HASH);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(WorkbenchException.class,()->fixture.authorizer.recheckPermit(permit,fixture.context,fixture.request,"different_raw_hash",fixture.db.coordination,fixture.proof));
            fixture.db.lease.put("lease_version",2L);
            assertEquals("lease_lost",assertThrows(WorkbenchException.class,()->fixture.authorizer.recheckPermit(permit,fixture.context,fixture.request,Fixture.REQUEST_HASH,fixture.db.coordination,fixture.proof)).reason());
        } finally { TransactionSynchronizationManager.setActualTransactionActive(false); }
    }

    @Test void retiredWriterAndTransactionEntryCannotBeUsedForRpcOrApproval() throws Exception {
        var fixture=new Fixture();assertTrue(fixture.authorizer.permitsNewCall(fixture.context,fixture.previous,fixture.proof));
        var permit=fixture.authorizer.bindReconcile(fixture.context,fixture.previous,fixture.proof,fixture.request,Fixture.REQUEST_HASH);
        fixture.writerMap().put(Fixture.CURRENT,"replacement_generation");
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(IllegalStateException.class,()->fixture.authorizer.permitsNewCall(fixture.context,fixture.previous,fixture.proof));
            assertEquals("previous_result_incomplete",assertThrows(WorkbenchException.class,()->fixture.authorizer.recheckPermit(permit,fixture.context,fixture.request,Fixture.REQUEST_HASH,fixture.db.coordination,fixture.proof)).reason());
        } finally { TransactionSynchronizationManager.setActualTransactionActive(false); }
    }

    static final class Fixture {
        static final long ACTOR=7;
        static final String SESSION="fake_session_0001",CURRENT="current_run_0001",PREVIOUS="previous_run_0001";
        static final String ATTEMPT="current_attempt_0001",OLD_ATTEMPT="previous_attempt_0001",TRACE="current_trace_0001";
        static final String NODE="logical_node_0001",ROLE="summary_agent",MANIFEST="manifest_current_0001",OLD_MANIFEST="manifest_previous_0001";
        static final String CORPUS="corpus_current_0001",LEDGER="ledger_fixture_0001",ENVIRONMENT="fake_environment";
        static final String REQUEST_HASH="c".repeat(64),ROUTE="d".repeat(64),OLD_ROUTE="e".repeat(64),FINGERPRINT="f".repeat(64);
        static final String USER_TASK="fake private user task";
        final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
        final Map<String,AgentRunRecord> records=new LinkedHashMap<>();
        final AgentRunRecordRepository repository=mock(AgentRunRecordRepository.class);
        final AgentSessionRepository sessions=mock(AgentSessionRepository.class);
        final AgentScopeService scopes=mock(AgentScopeService.class);
        final WorkbenchBootstrapService bootstrap=mock(WorkbenchBootstrapService.class);
        final WorkbenchRegisteredRunStoreRouteResolver registration=mock(WorkbenchRegisteredRunStoreRouteResolver.class);
        final AgentRunService runs=new AgentRunService(json,repository,sessions);
        final FakeDb db=new FakeDb(this);
        final WorkbenchCrypto crypto=new WorkbenchCrypto("fake-test-token","unit-only-hmac-vector-N18",db,mock(PlatformTransactionManager.class));
        final WorkbenchReplayAuthorizerService authorizer=new WorkbenchReplayAuthorizerService(runs,db,scopes,crypto);
        final ObjectNode store=json.createObjectNode().put("identityVersion",1).put("issuer","nexus-agent-backend").put("storeId","opaque_fixture_store");
        final ObjectNode task=json.createObjectNode().put("requestSchemaVersion","wb-task-request-v1").put("operationType","CHAT_SUMMARY").put("historyMode","all");
        final ObjectNode policy=json.createObjectNode().put("modelDispatch",true);
        final ObjectNode runtime=json.createObjectNode().put("nodeId",NODE).put("role",ROLE).put("nodePolicyKind","summary");
        final ObjectNode oldMetadata=json.createObjectNode().put("nodeId",NODE).put("unitRouteHash",OLD_ROUTE);
        final ObjectNode cacheIdentity=json.createObjectNode().put("environmentId",ENVIRONMENT).put("semantic","fake_bound_input");
        final String cacheKey=CanonicalJsonV3.hash(cacheIdentity);
        final ObjectNode inputProof=json.createObjectNode().put("frame","sealed_fixture_frame");
        final ObjectNode step=json.createObjectNode().put("jobStepSeq",1).put("stepId","current_step_0001").put("nodeId",NODE).put("entryPhase","summary_unit").put("inputVersion",ROUTE).put("entryAttemptId",ATTEMPT).put("epoch",1);
        final ObjectNode previous=json.createObjectNode().put("actorUserId",ACTOR).put("environmentId",ENVIRONMENT).put("ownerRunId",PREVIOUS).put("ownerCallId","previous_call_0001").put("ownerAttemptId",OLD_ATTEMPT).put("fingerprint",FINGERPRINT).put("ledgerOwnerId",LEDGER).put("fencingToken",1);
        final ObjectNode contender=json.createObjectNode().put("actorUserId",ACTOR).put("environmentId",ENVIRONMENT).put("ownerRunId",CURRENT).put("ownerCallId","current_call_0001").put("ownerAttemptId",ATTEMPT).put("fingerprint",FINGERPRINT).put("ledgerOwnerId",LEDGER).put("fencingToken",0).put("operationId","acquire_operation_0001").put("requestHash","a".repeat(64)).put("ttlSeconds",60).put("cacheWriteMaxBytes",1024);
        ObjectNode projection,oldRuntime,receipt,oldReceipt,proof,request;
        WorkbenchResourceGuard.Context context;
        long now;

        Fixture() throws Exception { this(true); }
        Fixture(boolean retry) throws Exception { this(retry,record->{}); }
        Fixture(boolean retry,Consumer<AgentRunRecord> previousBeforeStart) throws Exception {
            task.putArray("goals").add("summarize");task.set("options",json.createObjectNode());
            for(String field:List.of("taskInputHash","promptSha256","skillsHash","configHash","toolSchemaHash","modelSettingsHash","outputLimitPolicyVersion"))runtime.put(field,"b".repeat(64));
            runtime.put("profileId",1);runtime.put("profileVersion",1);oldRuntime=runtime.deepCopy();
            ObjectNode prior=payload(PREVIOUS,OLD_MANIFEST,OLD_ATTEMPT,"previous_trace_0001");
            addRecord(PREVIOUS,prior,"error",Instant.now().minusSeconds(30));previousBeforeStart.accept(records.get(PREVIOUS));
            when(sessions.findBySessionIdAndUserId(eq(SESSION),eq(ACTOR))).thenReturn(Optional.of(new AgentSession()));
            when(repository.existsByRunId(anyString())).thenAnswer(invocation->records.containsKey(invocation.getArgument(0)));
            when(repository.findByUserIdAndSessionIdAndRunId(anyLong(),anyString(),anyString())).thenAnswer(invocation->{
                AgentRunRecord record=records.get(invocation.getArgument(2));
                return record!=null&&record.getUserId().equals(invocation.getArgument(0))&&record.getSessionId().equals(invocation.getArgument(1))?Optional.of(record):Optional.empty();
            });
            when(repository.saveAndFlush(any(AgentRunRecord.class))).thenAnswer(invocation->{AgentRunRecord record=invocation.getArgument(0);records.put(record.getRunId(),record);return record;});
            when(scopes.validate(eq(ACTOR),eq(SESSION),eq(CURRENT),any())).thenAnswer(invocation->{
                ScopeDtos.AuthorizedScope supplied=invocation.getArgument(3);
                if(!scope(CURRENT,List.of(101L)).equals(supplied))throw WorkbenchException.fail("scope_denied");return supplied;
            });
            when(bootstrap.atomic(any())).thenAnswer(invocation->((Supplier<?>)invocation.getArgument(0)).get());
            when(registration.register(eq(ACTOR),eq(SESSION),eq(CURRENT),eq(TRACE),any())).thenReturn(mock(WorkbenchRegisteredRunStoreRouteResolver.Registration.class));
            when(bootstrap.captureAcceptedRun(eq(ACTOR),eq(SESSION),eq(CURRENT),eq(TRACE),any())).thenAnswer(invocation->{
                AgentSessionAndChatDtos.SessionChatRequest accepted=invocation.getArgument(4);
                ObjectNode owned=workbench(CURRENT,MANIFEST,TRACE);
                var owner=new WorkbenchDtos.AcceptedContext(ACTOR,SESSION,CURRENT,TRACE,new WorkbenchDtos.ParsedChatRequest(accepted,accepted.getWorkbench()),LEDGER,store);
                return new WorkbenchBootstrapService.Accepted(owned,control(),task.deepCopy(),owner);
            });
            ReflectionTestUtils.setField(runs,"scopes",scopes);ReflectionTestUtils.setField(runs,"workbenchBootstrap",bootstrap);
            ReflectionTestUtils.setField(runs,"workbenchRegisteredRoutes",registration);
            var accepted=new AgentSessionAndChatDtos.SessionChatRequest();accepted.setInput(USER_TASK);
            accepted.setOperationType(AgentEnums.OperationType.CHAT_SUMMARY);accepted.setAuthorizedScope(scope(CURRENT,List.of(101L)));
            accepted.setWorkbench(new WorkbenchDtos.WorkbenchRequest(1,"single_agent",List.of("summarize"),"all","metadata_only",List.of(1L)));
            if(retry)accepted.setRetryOfRunId(PREVIOUS);
            runs.beginWorkbenchWriter(ACTOR,SESSION,CURRENT,accepted,TRACE);
            now=records.get(CURRENT).getStartedAt().toEpochMilli()+1000;
            changeCurrent(payload->{payload.put("eventAttempt",ATTEMPT);payload.put("traceId",TRACE);payload.put("resuming",false);
                payload.set("workbenchAuthority",authority(CURRENT,ATTEMPT,TRACE,now-400));payload.set("workbenchPlan",plan());});
            projection=json.createObjectNode().put("projectionId","projection_current_0001").put("permitKind","data").put("agentId",ROLE).put("nodeId",NODE).put("corpusViewId",CORPUS);
            projection.set("validatedChildScope",json.valueToTree(scope(CURRENT,List.of(101L))));
            context=new WorkbenchResourceGuard.Context("data",new WorkbenchDtos.ActualCaller(ACTOR,TRACE,SESSION,CURRENT,ATTEMPT,ROLE,NODE,scope(CURRENT,List.of(101L))),scope(CURRENT,List.of(101L)),runs.snapshotWorkbenchAuthority(ACTOR,SESSION,CURRENT),projection,policy);
            receipt=input(CURRENT,ATTEMPT,MANIFEST,ROUTE,"current_input_0001",now-200,now+60000);
            oldReceipt=input(PREVIOUS,OLD_ATTEMPT,OLD_MANIFEST,OLD_ROUTE,"previous_input_0001",now-200000,now-80000);
            oldReceipt.put("projectionId","projection_previous_0001");signInput(oldReceipt);
            proof=json.createObjectNode().put("version",2).put("proofId","closed_proof_0001").put("lookupAuthority","exact_verified_store").put("status","committed").put("dispatchReceiptExists",true).put("everClaimed",true).put("streamClosed",true).put("closedAt",now-500).put("observedAt",now).put("expiresAt",now+30000).put("requestNonce","proof_request_nonce_0001").put("reconcileToken","reconcile_fixture_token");
            proof.set("previous",previous.deepCopy());proof.set("storeIdentity",store.deepCopy());signProof();
            request=json.createObjectNode().put("operationId","reconcile_operation_0001").put("environmentId",ENVIRONMENT).put("cacheKey",cacheKey).put("ownerCallId","current_call_0001").put("fingerprint",FINGERPRINT).put("ledgerOwnerId",LEDGER).put("reconcileToken","reconcile_fixture_token").put("unitRouteHash",ROUTE);
            request.set("cacheIdentity",cacheIdentity.deepCopy());request.set("inputSemanticProof",inputProof.deepCopy());request.set("parentResultBindings",json.createArrayNode());request.putNull("readerId");request.set("ledgerProof",proof);
            db.initialize();
        }

        ScopeDtos.AuthorizedScope scope(String run,List<Long> chats) {
            var range=new ScopeDtos.TimeRange(null,null,"UTC");
            return new ScopeDtos.AuthorizedScope(1,"grant_"+run,ACTOR,SESSION,run,1,1,1,chats,List.of(),range,AgentScopeService.key(ACTOR,SESSION,1,chats,List.of(),range));
        }
        ObjectNode control(){return json.createObjectNode().put("controlDefinitionId","control_definition_0001");}
        ObjectNode plan(){ObjectNode plan=json.createObjectNode().put("planVersion",1);plan.putArray("nodes").addObject().put("nodeId",NODE).put("role",ROLE);return plan;}
        ObjectNode workbench(String run,String manifest,String trace) {
            ObjectNode record=json.createObjectNode().put("manifestId",manifest).put("invokeTraceId",trace).put("userTaskSha256",WorkbenchCrypto.sha(USER_TASK));
            record.set("configRef",json.createObjectNode().put("configHash","b".repeat(64)));
            ObjectNode route=json.createObjectNode().put("actorUserId",ACTOR).put("sessionId",SESSION).put("runId",run).put("invokeTraceId",trace).put("ledgerOwnerId",LEDGER);route.set("storeIdentity",store.deepCopy());record.set("acceptedLedgerRoute",route);return record;
        }
        ObjectNode authority(String run,String attempt,String trace,long at) {
            ObjectNode authority=json.createObjectNode().put("authorityVersion",1);
            authority.set("acceptedMetaReceipt",json.createObjectNode().put("receiptVersion",1).put("metaReceiptId","meta_"+run).put("actorUserId",ACTOR).put("sessionId",SESSION).put("runId",run).put("attemptId",attempt).put("traceId",trace).put("authorityVersion",1).put("acceptedAt",at));
            authority.set("controlPermit",json.createObjectNode().put("controlDefinitionId","control_definition_0001"));return authority;
        }
        ObjectNode payload(String run,String manifest,String attempt,String trace) {
            ObjectNode payload=json.createObjectNode().put("runId",run).put("status","error").put("eventAttempt",attempt).put("traceId",trace).put("input",USER_TASK);
            payload.set("scope",json.valueToTree(scope(run,List.of(101L))));payload.set("workbenchRun",workbench(run,manifest,trace));
            payload.set("workbenchTaskRequest",task.deepCopy());payload.set("workbenchAuthority",authority(run,attempt,trace,System.currentTimeMillis()-1000));payload.set("workbenchPlan",plan());return payload;
        }
        void addRecord(String run,ObjectNode payload,String status,Instant started) {
            var record=new AgentRunRecord();record.setUserId(ACTOR);record.setSessionId(SESSION);record.setRunId(run);record.setStartedAt(started);record.setStatus(status);record.setPayloadJson(db.encode(payload));records.put(run,record);
        }
        void changeCurrent(Consumer<ObjectNode> change) throws Exception {
            ObjectNode payload=(ObjectNode)json.readTree(records.get(CURRENT).getPayloadJson());change.accept(payload);records.get(CURRENT).setPayloadJson(db.encode(payload));
            Map<String,Map<String,Object>> pending=castPending();pending.put(CURRENT,json.convertValue(payload,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
        }
        void changePrevious(Consumer<ObjectNode> change) throws Exception {ObjectNode payload=(ObjectNode)json.readTree(records.get(PREVIOUS).getPayloadJson());change.accept(payload);records.get(PREVIOUS).setPayloadJson(db.encode(payload));}
        @SuppressWarnings("unchecked") Map<String,Map<String,Object>> castPending(){return (Map<String,Map<String,Object>>)ReflectionTestUtils.getField(runs,"pending");}
        @SuppressWarnings("unchecked") Map<String,String> writerMap(){return (Map<String,String>)ReflectionTestUtils.getField(runs,"writers");}
        void signProof(){proof.remove("proofSignature");proof.put("proofSignature",crypto.hmac(CanonicalJsonV3.bytes(proof)));}
        void signInput(ObjectNode input){input.remove("receiptSignature");input.put("receiptSignature",crypto.sign("WBI1",input,"receiptSignature"));}
        ObjectNode input(String run,String attempt,String manifest,String route,String id,long issued,long expires) {
            ObjectNode receipt=json.createObjectNode().put("receiptVersion",2).put("verificationId",id).put("actorUserId",ACTOR).put("sessionId",SESSION).put("runId",run).put("attemptId",attempt).put("agentId",ROLE).put("nodeId",NODE).put("summaryNodeId","summary_unit_0001").put("unitRouteHash",route).put("unitParentBindingsHash","b".repeat(64)).put("manifestId",manifest).put("corpusViewId",CORPUS).put("projectionId","projection_current_0001").put("authorityVersion",1).put("unitKind","piece").put("stepId","current_step_0001").put("jobStepSeq",1).put("taskInputHash","b".repeat(64)).put("userTaskSha256",WorkbenchCrypto.sha(USER_TASK)).put("modelInputSemanticHash","b".repeat(64)).put("inputProofDigest",CanonicalJsonV3.hash(inputProof)).put("stableSourceRefsCount",0).put("stableSourceRefsHash",CanonicalJsonV3.hash(json.createArrayNode())).put("outputSchemaVersion","wb-summary-1").put("cacheEligible",true).put("cacheKey",cacheKey).put("issuedAt",issued).put("expiresAt",expires);
            receipt.putArray("logicalInputCoverage").add(0);receipt.putArray("parentReceiptDigests");signInput(receipt);return receipt;
        }
    }

    static final class FakeDb extends WorkbenchStateRepository {
        final Fixture fixture;
        final Map<String,Object> coordination=new LinkedHashMap<>(),lease=new LinkedHashMap<>();
        final Map<String,Map<String,Object>> operations=new LinkedHashMap<>();
        Map<String,Object> cache;
        long fence=1;
        int grants,closures,confirmations;
        FakeDb(Fixture fixture){super(mock(JdbcTemplate.class),fixture.json);this.fixture=fixture;}
        void initialize(){
            coordination.put("environment_id",Fixture.ENVIRONMENT);coordination.put("actor_user_id",Fixture.ACTOR);coordination.put("cache_key",fixture.cacheKey);
            coordination.put("owner_run_id",Fixture.PREVIOUS);coordination.put("owner_call_id","previous_call_0001");coordination.put("owner_attempt_id",Fixture.OLD_ATTEMPT);
            coordination.put("fingerprint",Fixture.FINGERPRINT);coordination.put("ledger_owner_id",Fixture.LEDGER);coordination.put("fencing_token",1L);coordination.put("state","reconcile_required");
            coordination.put("reconcile_token_hash",WorkbenchCrypto.sha("reconcile_fixture_token"));coordination.put("reconcile_expires_ms",fixture.now+30000);
            coordination.put("contender_identity",encode(fixture.contender));coordination.put("expires_ms",fixture.now-1);coordination.put("metadata_json",encode(fixture.oldMetadata));
            lease.put("lease_id","execute_lease_0001");lease.put("holder_id","execution_holder_0001");lease.put("lease_version",1L);lease.put("owner_token_hash",WorkbenchCrypto.sha("fake-owner-token"));lease.put("expires_ms",fixture.now+60000);
            lease.put("metadata_json",encode(fixture.json.createObjectNode().put("callerKind","control").put("controlDefinitionId","control_definition_0001").put("authorityVersion",1)));
        }
        @Override public long now(){return fixture.now;}
        @Override public Map<String,Object> row(String sql,Object... args){
            if(sql.contains("FROM agent_workbench_ledger_owner"))return args[0].equals(Fixture.ACTOR)&&List.of(Fixture.CURRENT,Fixture.PREVIOUS).contains(args[1])&&args[2].equals(Fixture.LEDGER)?Map.of("store_identity_json",encode(fixture.store)):null;
            if(sql.contains("FROM agent_summary_cache_lease")){
                if(sql.contains("owner_run_id=?"))confirmations++;
                if(sql.contains("owner_run_id=?")&&( !"reconcile_required".equals(coordination.get("state"))||!args[0].equals(Fixture.ACTOR)||!args[1].equals(Fixture.ENVIRONMENT)||!args[2].equals(coordination.get("owner_run_id"))||!args[3].equals(coordination.get("owner_call_id"))||!args[4].equals(coordination.get("owner_attempt_id"))||!args[5].equals(coordination.get("fingerprint"))||!args[6].equals(coordination.get("ledger_owner_id"))||((Number)args[7]).longValue()!=((Number)coordination.get("fencing_token")).longValue()||!args[8].equals(coordination.get("reconcile_token_hash"))))return null;
                return coordination;
            }
            if(sql.contains("FROM agent_workbench_input_verification")){
                boolean historical=sql.contains("JOIN agent_workbench_fact_view");
                if(!args[0].equals(Fixture.ACTOR)||!args[1].equals(historical?Fixture.PREVIOUS:Fixture.CURRENT)||!args[2].equals(historical?Fixture.OLD_ATTEMPT:Fixture.ATTEMPT)||!args[3].equals(Fixture.NODE))return null;
                if(historical){if(!args[4].equals(Fixture.OLD_ROUTE)||!args[5].equals(Fixture.OLD_MANIFEST))return null;return Map.of("receipt_json",encode(fixture.oldReceipt));}
                if(!args[4].equals(Fixture.MANIFEST)||!args[5].equals(Fixture.CORPUS)||!args[6].equals(fixture.cacheKey))return null;
                return Map.of("receipt_json",encode(fixture.receipt),"step_context_json",encode(fixture.step));
            }
            if(sql.contains("FROM agent_workbench_node_projection p JOIN")){
                if(!args[0].equals(Fixture.ACTOR)||!args[1].equals(Fixture.PREVIOUS)||!args[2].equals(Fixture.OLD_ATTEMPT)||!args[3].equals(Fixture.NODE)||!args[4].equals(Fixture.OLD_MANIFEST))return null;
                return Map.of("safe_runtime_json",encode(fixture.oldRuntime),"owned_node_json",encode(fixture.json.createObjectNode().put("taskInputHash","b".repeat(64))));
            }
            if(sql.contains("FROM agent_workbench_node_projection WHERE")){
                if(!args[0].equals("projection_current_0001")||!args[1].equals(Fixture.ACTOR)||!args[2].equals(Fixture.CURRENT)||!args[3].equals(Fixture.ATTEMPT)||!args[4].equals(Fixture.NODE))return null;
                return Map.of("metadata_json",encode(fixture.projection),"policy_json",encode(fixture.policy),"safe_runtime_json",encode(fixture.runtime),"owned_node_json",encode(fixture.json.createObjectNode().put("taskInputHash","b".repeat(64))),"expires_ms",fixture.now+60000);
            }
            if(sql.contains("FROM agent_workbench_lease WHERE"))return args[0].equals(Fixture.MANIFEST)&&args[1].equals(Fixture.ACTOR)&&args[2].equals(Fixture.CURRENT)&&args[3].equals(Fixture.ATTEMPT)&&((Number)lease.get("expires_ms")).longValue()>fixture.now?lease:null;
            if(sql.contains("FROM agent_run WHERE")){
                AgentRunRecord record=fixture.records.get(args[2]);return record!=null&&record.getUserId().equals(args[0])&&record.getSessionId().equals(args[1])?Map.of("payload_json",record.getPayloadJson(),"status",record.getStatus()):null;
            }
            if(sql.contains("FROM agent_workbench_manifest WHERE"))return args[0].equals(Fixture.MANIFEST)&&args[1].equals(Fixture.ACTOR)&&args[2].equals(Fixture.SESSION)&&args[3].equals(Fixture.CURRENT)?Map.of("state","open","expired",false):null;
            if(sql.contains("FROM agent_summary_cache WHERE"))return cache;
            if(sql.contains("FROM agent_workbench_fence_sequence"))return Map.of("fencing_token",fence);
            if(sql.contains("FROM agent_fact_chat_versions"))return Map.of("chat_id",101L);
            if(sql.contains("FROM agent_workbench_cache_reservation"))return Map.of("state","reserved","reserved_bytes",1024L,"reserved_entries",1L);
            if(sql.contains("FROM agent_workbench_operation_receipt"))return operations.get(args[4].toString());
            throw new AssertionError("Unmapped fake query: "+sql);
        }
        @Override public long number(String sql,Object... args){if(sql.contains("FROM agent_workbench_fence_sequence"))return fence;throw new AssertionError("Unmapped fake scalar: "+sql);}
        @Override public int update(String sql,Object... args){
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            if(sql.startsWith("INSERT IGNORE INTO agent_summary_cache_lease"))return 0;
            if(sql.startsWith("UPDATE agent_workbench_fence_sequence")){if(fence!=((Number)args[1]).longValue())return 0;fence=((Number)args[0]).longValue();return 1;}
            if(sql.startsWith("UPDATE agent_summary_cache_lease_history")){closures++;return 1;}
            if(sql.startsWith("UPDATE agent_summary_cache_lease SET owner_run_id=")){
                coordination.put("owner_run_id",args[0]);coordination.put("owner_call_id",args[1]);coordination.put("owner_attempt_id",args[2]);coordination.put("fingerprint",args[3]);coordination.put("ledger_owner_id",args[4]);coordination.put("fencing_token",args[5]);coordination.put("state","held");coordination.put("expires_ms",fixture.now+((Number)args[6]).longValue()*1000);coordination.put("quota_reservation_id",args[7]);coordination.put("metadata_json",args[8]);coordination.put("reconcile_token_hash",null);coordination.put("contender_identity",null);coordination.put("reconcile_expires_ms",null);grants++;return 1;
            }
            if(sql.startsWith("UPDATE agent_summary_cache_lease SET state='closed'")){
                coordination.put("state","closed");
                if(sql.contains("reconcile_token_hash=NULL")){coordination.put("reconcile_token_hash",null);coordination.put("contender_identity",null);coordination.put("reconcile_expires_ms",null);}
                return 1;
            }
            if(sql.startsWith("INSERT INTO agent_workbench_operation_receipt")){operations.put(args[6].toString(),Map.of("actor_user_id",args[1],"run_id",args[2],"request_sha256",args[7],"response_json",args[8]));return 1;}
            throw new AssertionError("Unmapped fake update: "+sql);
        }
    }
}