package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkbenchCacheServiceTest {
    @Test void committedValidResultIsReadOnlyWithoutNewRetryApproval() throws Exception {
        var fixture=new CacheFixture(false);fixture.owner.db.cache=Map.of("expired",false);
        ObjectNode result=fixture.reconcile();
        assertEquals("cache_present",result.path("state").asText());
        assertFalse(result.path("acquired").asBoolean());assertFalse(result.path("mayDispatch").asBoolean());
        assertTrue(result.path("lookupRequired").asBoolean());assertEquals(0,fixture.owner.db.grants);
        assertEquals(0,fixture.owner.db.confirmations);assertEquals(1,fixture.owner.db.fence);
        fixture.assertNoRpc();
    }

    @Test void expiredCommittedResultRequiresActualStartRetryAndDistinctBoundCall() throws Exception {
        var denied=new CacheFixture(false);denied.owner.db.cache=Map.of("expired",true);
        assertEquals("previous_result_incomplete",assertThrows(WorkbenchException.class,denied::reconcile).reason());
        assertEquals(0,denied.owner.db.grants);
        var accepted=new CacheFixture(true);accepted.owner.db.cache=Map.of("expired",true);
        ObjectNode result=accepted.reconcile();
        assertTrue(result.path("acquired").asBoolean());assertTrue(result.path("mayDispatch").asBoolean());
        assertEquals(WorkbenchReplayAuthorizerServiceTest.Fixture.CURRENT,result.path("owner").path("ownerRunId").asText());
        assertEquals("current_call_0001",result.path("owner").path("ownerCallId").asText());
        assertEquals(1,accepted.owner.db.grants);assertEquals(2,accepted.owner.db.fence);
        accepted.assertNoRpc();
    }

    @Test void failedAndRejectedClosedCallsCannotBypassExplicitConfirmation() throws Exception {
        for(String state:List.of("failed","rejected")) {
            var denied=new CacheFixture(false);denied.owner.proof.put("status",state);denied.owner.signProof();
            assertEquals("previous_result_incomplete",assertThrows(WorkbenchException.class,denied::reconcile).reason());
            assertEquals(0,denied.owner.db.grants);
            var accepted=new CacheFixture(true);accepted.owner.proof.put("status",state);accepted.owner.signProof();
            assertTrue(accepted.reconcile().path("mayDispatch").asBoolean());assertEquals(1,accepted.owner.db.grants);
            accepted.assertNoRpc();
        }
    }

    @Test void manualSameRunNewCallAndSameCallNewRunAreNotRetryPermits() throws Exception {
        var sameRun=new CacheFixture(true);
        sameRun.owner.previous.put("ownerRunId",WorkbenchReplayAuthorizerServiceTest.Fixture.CURRENT);
        sameRun.owner.proof.set("previous",sameRun.owner.previous.deepCopy());sameRun.owner.signProof();
        sameRun.owner.db.coordination.put("owner_run_id",WorkbenchReplayAuthorizerServiceTest.Fixture.CURRENT);
        assertEquals("previous_result_incomplete",assertThrows(WorkbenchException.class,sameRun::reconcile).reason());
        var sameCall=new CacheFixture(true);sameCall.owner.request.put("ownerCallId","previous_call_0001");
        sameCall.owner.contender.put("ownerCallId","previous_call_0001");sameCall.owner.db.coordination.put("contender_identity",sameCall.owner.db.encode(sameCall.owner.contender));
        assertEquals("previous_result_incomplete",assertThrows(WorkbenchException.class,sameCall::reconcile).reason());
    }

    @Test void exactNeverDispatchedAbsenceKeepsOriginalUnattemptedPath() throws Exception {
        var fixture=new CacheFixture(false);fixture.owner.proof.put("status","absent");
        fixture.owner.proof.put("dispatchReceiptExists",false);fixture.owner.proof.put("everClaimed",false);
        fixture.owner.proof.put("streamClosed",false);fixture.owner.proof.remove("closedAt");fixture.owner.signProof();
        assertTrue(fixture.reconcile().path("mayDispatch").asBoolean());
        assertEquals(0,fixture.owner.db.confirmations);assertEquals(1,fixture.owner.db.grants);
        fixture.assertNoRpc();
    }

    @Test void absentRowAndUnknownUsageDoNotProveNeverClaimed() throws Exception {
        for(String field:List.of("dispatchReceiptExists","everClaimed")) {
            var fixture=new CacheFixture(false);fixture.owner.proof.put("status","absent");
            fixture.owner.proof.put("dispatchReceiptExists",false);fixture.owner.proof.put("everClaimed",false);
            fixture.owner.proof.putNull(field);fixture.owner.proof.put("streamClosed",false);fixture.owner.proof.remove("closedAt");fixture.owner.signProof();
            assertEquals("unknown_previous_attempt",assertThrows(WorkbenchException.class,fixture::reconcile).reason());
            assertEquals(0,fixture.owner.db.grants);
        }
        var claimed=new CacheFixture(false);claimed.owner.proof.put("status","absent");claimed.owner.proof.put("dispatchReceiptExists",false);claimed.owner.proof.put("everClaimed",true);claimed.owner.proof.put("streamClosed",false);claimed.owner.proof.remove("closedAt");claimed.owner.signProof();
        assertEquals("unknown_previous_attempt",assertThrows(WorkbenchException.class,claimed::reconcile).reason());
    }

    @Test void unknownInflightConflictAndClaimedNeverBlindlyResend() throws Exception {
        for(String state:List.of("unknown","inflight","conflict","claimed")) {
            var fixture=new CacheFixture(true);fixture.owner.proof.put("status",state);fixture.owner.signProof();
            assertThrows(WorkbenchException.class,fixture::reconcile);assertEquals(0,fixture.owner.db.grants);
            fixture.assertNoRpc();
        }
    }

    @Test void operationReplayIsIdempotentAndDoesNotIssueAnotherUserApproval() throws Exception {
        var fixture=new CacheFixture(true);ObjectNode first=fixture.reconcile();ObjectNode repeated=fixture.reconcile();
        assertEquals(first,repeated);assertEquals(1,fixture.owner.db.grants);assertEquals(1,fixture.owner.db.confirmations);
        ObjectNode other=fixture.owner.request.deepCopy();other.put("operationId","different_operation_0002");
        assertThrows(WorkbenchException.class,()->fixture.cache.reconcile(fixture.owner.context,other,"a".repeat(64)));
        assertEquals(1,fixture.owner.db.grants);assertEquals(2,fixture.owner.db.fence);
        assertThrows(WorkbenchException.class,()->fixture.cache.reconcile(fixture.owner.context,fixture.owner.request,"a".repeat(64)));
        fixture.assertNoRpc();
    }

    @Test void contenderOrFenceCompetitionAfterConfirmationIsRejectedBeforeGrant() throws Exception {
        var contender=new CacheFixture(true);contender.transactions.beforeSecond=()->{
            ObjectNode changed=contender.owner.contender.deepCopy();changed.put("ownerCallId","competing_call_0002");
            contender.owner.db.coordination.put("contender_identity",contender.owner.db.encode(changed));
        };
        assertEquals("lease_reconcile_conflict",assertThrows(WorkbenchException.class,contender::reconcile).reason());
        assertEquals(0,contender.owner.db.grants);assertEquals(0,contender.owner.db.closures);
        var fence=new CacheFixture(true);fence.transactions.beforeSecond=()->fence.owner.db.coordination.put("fencing_token",2L);
        assertEquals("lease_reconcile_conflict",assertThrows(WorkbenchException.class,fence::reconcile).reason());
        assertEquals(0,fence.owner.db.grants);assertEquals(1,fence.owner.db.fence);
    }

    @Test void leaseRevocationOrProofExpiryBetweenOutsideAndInsideChecksCannotDispatch() throws Exception {
        var lease=new CacheFixture(true);lease.transactions.beforeSecond=()->lease.owner.db.lease.put("lease_version",2L);
        assertEquals("lease_lost",assertThrows(WorkbenchException.class,lease::reconcile).reason());assertEquals(0,lease.owner.db.grants);
        var expiry=new CacheFixture(true);expiry.transactions.beforeSecond=()->expiry.owner.now+=60000;
        assertThrows(WorkbenchException.class,expiry::reconcile);assertEquals(0,expiry.owner.db.grants);
        lease.assertNoRpc();expiry.assertNoRpc();
    }

    @Test void originalProofSignatureExactStoreAndRawOperationArePreserved() throws Exception {
        var signature=new CacheFixture(true);signature.owner.proof.put("requestNonce","changed_nonce_0002");
        assertEquals("unknown_previous_attempt",assertThrows(WorkbenchException.class,signature::reconcile).reason());
        var store=new CacheFixture(true);((ObjectNode)store.owner.proof.get("storeIdentity")).put("storeId","foreign_store");store.owner.signProof();
        assertEquals("unknown_previous_attempt",assertThrows(WorkbenchException.class,store::reconcile).reason());
        var actor=new CacheFixture(true);((ObjectNode)actor.owner.proof.get("previous")).put("actorUserId",99);actor.owner.signProof();
        assertEquals("unknown_previous_attempt",assertThrows(WorkbenchException.class,actor::reconcile).reason());
        assertEquals(0,signature.owner.db.grants);assertEquals(0,store.owner.db.grants);assertEquals(0,actor.owner.db.grants);
    }

    static final class CacheFixture {
        final WorkbenchReplayAuthorizerServiceTest.Fixture owner;
        final FakeTransactions transactions=new FakeTransactions();
        final WorkbenchLedgerRpc rpc=mock(WorkbenchLedgerRpc.class);
        final WorkbenchResourceGuard guard=mock(WorkbenchResourceGuard.class);
        final WorkbenchInputSemanticVerifier input=mock(WorkbenchInputSemanticVerifier.class);
        final WorkbenchQuotaService quota=mock(WorkbenchQuotaService.class);
        final WorkbenchCacheService cache;
        @SuppressWarnings("unchecked") CacheFixture(boolean retry) throws Exception {
            owner=new WorkbenchReplayAuthorizerServiceTest.Fixture(retry);
            when(guard.recheck(eq(owner.context),eq("summary-cache.reconcile"))).thenAnswer(invocation->{assertFalse(TransactionSynchronizationManager.isActualTransactionActive());return owner.context;});
            when(input.acceptedCacheIdentity(eq(owner.context),any(ObjectNode.class))).thenAnswer(invocation->{
                ObjectNode request=invocation.getArgument(1);assertEquals(owner.cacheIdentity,request.get("cacheIdentity"));
                assertEquals(owner.inputProof,request.get("inputSemanticProof"));return owner.cacheIdentity;
            });
            when(quota.deleteUnprotected(anyString(),anyLong(),anyString())).thenAnswer(invocation->{owner.db.cache=null;return true;});
            when(quota.reserve(anyString(),anyLong(),anyString(),anyLong(),anyLong())).thenReturn(new WorkbenchQuotaService.Reservation("reservation_fixture_0001",1024,1,true));
            ObjectProvider<WorkbenchRuntimePorts.ReplayAuthorizer> provider=mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(owner.authorizer);
            cache=new WorkbenchCacheService(owner.db,guard,input,mock(SummaryUnitDagOwner.class),mock(SummaryResultMetadataVerifier.class),quota,
                    mock(WorkbenchLeaseService.class),new WorkbenchOperationOwner(owner.db),mock(WorkbenchSummaryPayload.class),mock(WorkbenchSourceRefs.class),
                    mock(WorkbenchMessageReader.class),owner.crypto,rpc,provider,transactions);
        }
        ObjectNode reconcile(){return cache.reconcile(owner.context,owner.request,WorkbenchReplayAuthorizerServiceTest.Fixture.REQUEST_HASH);}
        void assertNoRpc(){verifyNoInteractions(rpc);assertFalse(TransactionSynchronizationManager.isActualTransactionActive());}
    }

    static final class FakeTransactions implements PlatformTransactionManager {
        int transactions;
        Runnable beforeSecond=()->{};
        @Override public TransactionStatus getTransaction(TransactionDefinition definition){
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            transactions++;if(transactions==2)beforeSecond.run();
            TransactionSynchronizationManager.setActualTransactionActive(true);return new SimpleTransactionStatus(true);
        }
        @Override public void commit(TransactionStatus status){TransactionSynchronizationManager.setActualTransactionActive(false);}
        @Override public void rollback(TransactionStatus status){TransactionSynchronizationManager.setActualTransactionActive(false);}
    }
}