package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.agent.AgentRunRecord;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.agent.AgentRunRecordRepository;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.agent.AgentRunService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkbenchLeasedMetaHookTest {
    private static final Long ACTOR = 7L;
    private static final String SESSION = "fake_session", RUN = "fake_run", TRACE = "fake_trace";
    private static final String GENERATION = "fake_handler_generation";
    private static final String ATTEMPT = "0123456789abcdef0123456789abcdef";
    private static final String NEXT_ATTEMPT = "fedcba9876543210fedcba9876543210";
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final AgentRunRecordRepository fakeRuns = mock(AgentRunRecordRepository.class);
    private final AgentSessionRepository fakeSessions = mock(AgentSessionRepository.class);
    private final AgentScopeService fakeScopes = mock(AgentScopeService.class);
    private final WorkbenchBootstrapService fakeBootstrap = mock(WorkbenchBootstrapService.class);
    private final WorkbenchStateRepository fakeDb = mock(WorkbenchStateRepository.class);
    private final PlatformTransactionManager fakeManager = mock(PlatformTransactionManager.class);
    private final ObjectProvider<WorkbenchMetaAcceptanceService> fakeMetaProvider = mock(ObjectProvider.class);
    private final Map<String, String> fakeWriters = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> fakePending = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> fakePermits = new LinkedHashMap<>();
    private final AgentRunRecord record = new AgentRunRecord();
    private AgentRunService service;
    private WorkbenchMetaAcceptanceService metaProducer;

    @BeforeEach void setup() throws Exception {
        service = new AgentRunService(json, fakeRuns, fakeSessions);
        ReflectionTestUtils.setField(service, "writers", fakeWriters);
        ReflectionTestUtils.setField(service, "pending", fakePending);
        ReflectionTestUtils.setField(service, "scopes", fakeScopes);
        ReflectionTestUtils.setField(service, "workbenchBootstrap", fakeBootstrap);
        ReflectionTestUtils.setField(service, "workbenchMetaAcceptance", fakeMetaProvider);
        when(fakeSessions.findBySessionIdAndUserId(SESSION, ACTOR)).thenReturn(Optional.of(mock(AgentSession.class)));
        when(fakeRuns.findByUserIdAndSessionIdAndRunId(ACTOR, SESSION, RUN)).thenReturn(Optional.of(record));
        when(fakeRuns.saveAndFlush(any(AgentRunRecord.class))).thenAnswer(call -> call.getArgument(0));
        when(fakeScopes.validate(anyLong(), anyString(), anyString(), any(ScopeDtos.AuthorizedScope.class)))
                .thenAnswer(call -> call.getArgument(3));
        when(fakeManager.getTransaction(any(TransactionDefinition.class))).thenAnswer(call -> {
            boolean newTransaction = !TransactionSynchronizationManager.isActualTransactionActive();
            if (newTransaction) {
                TransactionSynchronizationManager.initSynchronization();
                TransactionSynchronizationManager.setActualTransactionActive(true);
            }
            return new SimpleTransactionStatus(newTransaction);
        });
        doAnswer(call -> {
            TransactionStatus status = call.getArgument(0);
            if (!status.isNewTransaction()) return null;
            TransactionSynchronizationManager.getSynchronizations().forEach(synchronization -> synchronization.afterCommit());
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
            return null;
        }).when(fakeManager).commit(any(TransactionStatus.class));
        doAnswer(call -> {
            TransactionStatus status = call.getArgument(0);
            if (!status.isNewTransaction()) return null;
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
            return null;
        }).when(fakeManager).rollback(any(TransactionStatus.class));
        TransactionTemplate transaction = new TransactionTemplate(fakeManager);
        when(fakeBootstrap.atomic(any())).thenAnswer(call -> {
            Object stripe = ReflectionTestUtils.invokeMethod(service, "lock", RUN);
            assertTrue(Thread.holdsLock(stripe));
            Supplier<?> action = call.getArgument(0);
            return transaction.execute(status -> action.get());
        });
        when(fakeDb.now()).thenReturn(1234567890L);
        when(fakeDb.encode(any())).thenAnswer(call -> json.writeValueAsString(call.getArgument(0)));
        when(fakeDb.tree(any())).thenAnswer(call -> (ObjectNode) json.readTree(call.getArgument(0).toString()));
        when(fakeDb.row(anyString(), any(Object[].class))).thenAnswer(call -> {
            Object[] parameters = (Object[]) call.getRawArguments()[1];
            return fakePermits.get((String) parameters[1]);
        });
        when(fakeDb.update(anyString(), any(Object[].class))).thenAnswer(call -> {
            Object[] parameters = (Object[]) call.getRawArguments()[1];
            fakePermits.put((String) parameters[5], Map.of("metadata_json", parameters[9]));
            return 1;
        });
        metaProducer = spy(new WorkbenchMetaAcceptanceService(service, fakeDb, json, fakeManager));
        when(fakeMetaProvider.getIfAvailable()).thenReturn(metaProducer);
        var range = new ScopeDtos.TimeRange(null, null, "UTC");
        var scope = new ScopeDtos.AuthorizedScope(1, "fake_grant", ACTOR, SESSION, RUN, 1, 1, 1,
                List.of(101L), List.of(), range, AgentScopeService.key(ACTOR, SESSION, 1, List.of(101L), List.of(), range));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("runId", RUN); payload.put("status", "running"); payload.put("traceId", TRACE);
        payload.put("scope", json.valueToTree(scope));
        payload.put("workbenchRun", Map.of("executionMode", "manual", "invokeTraceId", TRACE,
                "manifestId", "fake_manifest", "corpusViewId", "fake_corpus", "producerAttemptId", ATTEMPT));
        payload.put("workbenchControl", Map.of("controlDefinitionId", "fake_control_definition",
                "controlAgentId", "fake_control_agent", "controlNodeId", "fake_control_node", "policyHash", "fake_policy"));
        payload.put("workbenchTaskRequest", Map.of("operationType", "summary"));
        payload.put("workbenchAuthority", Map.of("authorityVersion", 37L));
        record.setUserId(ACTOR); record.setSessionId(SESSION); record.setRunId(RUN); record.setStatus("running");
        record.setPayloadJson(json.writeValueAsString(payload));
        fakePending.put(RUN, payload); fakeWriters.put(RUN, GENERATION);
    }

    @AfterEach void noTransactionLeftOpen() {
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertFalse(TransactionSynchronizationManager.isSynchronizationActive());
    }

    @Test void selectedLeasedMetaDelegatesAfterAccountingAndProjectsOwnedAuthority() {
        Map<String, Object> received = meta(ATTEMPT, TRACE, 1);
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", received);
        var context = ArgumentCaptor.forClass(WorkbenchMetaAcceptanceService.MetaAcceptanceContext.class);
        var order = inOrder(fakeRuns, metaProducer, fakeDb);
        order.verify(fakeRuns).saveAndFlush(record);
        order.verify(metaProducer).acceptMetaAndProject(context.capture());
        order.verify(fakeDb).update(anyString(), any(Object[].class));
        order.verify(fakeRuns).saveAndFlush(record);
        assertEquals(ACTOR.longValue(), context.getValue().handlerActor());
        assertEquals(SESSION, context.getValue().handlerSession());
        assertEquals(RUN, context.getValue().handlerRun());
        assertEquals(GENERATION, context.getValue().handlerGeneration());
        assertEquals(37L, context.getValue().expectedAuthorityVersion());
        assertEquals(json.valueToTree(received), context.getValue().receivedMeta());
        assertEquals(38L, authority().path("authorityVersion").asLong());
        assertEquals(ATTEMPT, authority().path("acceptedMetaReceipt").path("attemptId").asText());
        assertEquals("fake_control_agent", authority().path("controlPermit").path("agentId").asText());
        assertEquals(ACTOR.longValue(), authority().path("controlPermit").path("actorUserId").asLong());
        assertEquals(1, fakePermits.size());
    }

    @Test void unleasedWorkbenchRecordNeverPublishesAuthority() {
        service.record(ACTOR, SESSION, RUN, "meta", meta(ATTEMPT, TRACE, 1));
        verifyNoInteractions(metaProducer, fakeBootstrap);
        assertTrue(fakePermits.isEmpty());
        assertEquals(37L, authority().path("authorityVersion").asLong());
    }

    @Test void leasedLegacyRecordDoesNotResolveWorkbenchProducer() {
        current().remove("workbenchRun"); current().remove("workbenchAuthority");
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", meta(ATTEMPT, TRACE, 1));
        verifyNoInteractions(fakeMetaProvider, metaProducer, fakeBootstrap);
        assertTrue(fakePermits.isEmpty());
    }

    @Test void staleNullAndCancelledGenerationsDoNotAccountOrDelegate() {
        service.record(ACTOR, SESSION, RUN, "fake_stale_generation", "meta", meta(ATTEMPT, TRACE, 1));
        service.record(ACTOR, SESSION, RUN, null, "meta", meta(ATTEMPT, TRACE, 1));
        fakeWriters.remove(RUN);
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", meta(ATTEMPT, TRACE, 1));
        verify(fakeRuns, never()).saveAndFlush(any());
        verifyNoInteractions(metaProducer, fakeBootstrap);
        assertFalse(current().containsKey("trace"));
        assertTrue(fakePermits.isEmpty());
    }

    @Test void unselectedRetiredAndPendingResumeMetaDoNotDelegate() {
        current().put("eventAttempt", NEXT_ATTEMPT);
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", meta(ATTEMPT, TRACE, 1));
        current().put("resuming", true); current().put("resumeTraceId", TRACE);
        current().put("retiredAttempts", List.of(Map.of("id", ATTEMPT)));
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", meta(ATTEMPT, TRACE, 2));
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", meta(NEXT_ATTEMPT, TRACE, 3));
        verifyNoInteractions(metaProducer, fakeBootstrap);
        assertEquals(NEXT_ATTEMPT, current().get("eventAttempt"));
        assertTrue(fakePermits.isEmpty());
    }

    @Test void terminalOrSealedMetaDoesNotPublish() {
        current().put("eventAttempt", ATTEMPT); current().put("terminalAttempt", ATTEMPT);
        current().put("status", "cancelled"); current().put("resumable", true);
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", meta(ATTEMPT, TRACE, 1));
        current().remove("terminalAttempt"); current().put("status", "done");
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", meta(ATTEMPT, TRACE, 2));
        verifyNoInteractions(metaProducer, fakeBootstrap);
        assertTrue(fakePermits.isEmpty());
    }

    @Test void sequenceConflictDoesNotReplaceAcceptedPermit() {
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", meta(ATTEMPT, TRACE, 1));
        ObjectNode accepted = authority();
        Map<String, Object> conflict = meta(ATTEMPT, TRACE, 1); conflict.put("at", 99L);
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", conflict);
        verify(metaProducer).acceptMetaAndProject(any());
        verify(fakeDb).update(anyString(), any(Object[].class));
        assertEquals(accepted, authority());
        assertEquals(1, fakePermits.size());
    }

    @Test void foreignRunIsRejectedBeforeProducer() {
        Map<String, Object> received = meta(ATTEMPT, TRACE, 1); received.put("runId", "fake_foreign_run");
        assertThrows(AgentException.class, () -> service.record(ACTOR, SESSION, RUN, GENERATION, "meta", received));
        verifyNoInteractions(metaProducer, fakeBootstrap);
        assertTrue(fakePermits.isEmpty());
    }

    @Test void foreignSessionIsNotPromotedToHandlerIdentity() {
        Map<String, Object> received = meta(ATTEMPT, TRACE, 1); received.put("sessionId", "fake_foreign_session");
        assertEquals("caller_context_invalid", assertThrows(WorkbenchException.class,
                () -> service.record(ACTOR, SESSION, RUN, GENERATION, "meta", received)).reason());
        assertTrue(fakePermits.isEmpty());
    }

    @Test void foreignScopeDoesNotIssuePermit() {
        Map<String, Object> received = meta(ATTEMPT, TRACE, 1);
        ObjectNode foreign = json.valueToTree(received.get("scope")); foreign.put("bindingVersion", 99); received.put("scope", foreign);
        assertEquals("caller_context_invalid", assertThrows(WorkbenchException.class,
                () -> service.record(ACTOR, SESSION, RUN, GENERATION, "meta", received)).reason());
        verify(fakeDb, never()).update(anyString(), any(Object[].class));
        assertTrue(fakePermits.isEmpty());
    }

    @Test void foreignTraceCannotAuthorizeTheSelectedAttempt() {
        Map<String, Object> received = meta(ATTEMPT, "fake_foreign_trace", 1);
        assertEquals("caller_context_invalid", assertThrows(WorkbenchException.class,
                () -> service.record(ACTOR, SESSION, RUN, GENERATION, "meta", received)).reason());
        assertTrue(fakePermits.isEmpty());
    }

    @Test void rawMetaIsNotReplacedBySanitizedAccountingData() {
        Map<String, Object> received = meta(ATTEMPT, TRACE, 1); received.put("headers", Map.of("fixture", "synthetic_field"));
        assertThrows(WorkbenchException.class, () -> service.record(ACTOR, SESSION, RUN, GENERATION, "meta", received));
        var context = ArgumentCaptor.forClass(WorkbenchMetaAcceptanceService.MetaAcceptanceContext.class);
        verify(metaProducer).acceptMetaAndProject(context.capture());
        assertTrue(context.getValue().receivedMeta().has("headers"));
        assertFalse(json.valueToTree(current().get("trace")).get(0).path("data").has("headers"));
        assertTrue(fakePermits.isEmpty());
    }

    @Test void currentPythonWorkbenchEnvelopeIsNotSilentlyRepaired() {
        Map<String, Object> received = meta(ATTEMPT, TRACE, 1);
        received.remove("executionMode"); received.remove("deliveryMode"); received.remove("producerAttemptId");
        received.put("protocol", "workbench_v1"); received.put("manifestId", "fake_manifest"); received.put("configHash", "fake_config");
        assertEquals(16, received.size());
        assertThrows(WorkbenchException.class, () -> service.record(ACTOR, SESSION, RUN, GENERATION, "meta", received));
        assertTrue(fakePermits.isEmpty());
    }

    @Test void exactAcceptedReplayUsesOwnedVersionAndExistingCasReceipt() {
        Map<String, Object> received = meta(ATTEMPT, TRACE, 1);
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", received);
        ObjectNode accepted = authority();
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", received);
        var context = ArgumentCaptor.forClass(WorkbenchMetaAcceptanceService.MetaAcceptanceContext.class);
        verify(metaProducer, times(2)).acceptMetaAndProject(context.capture());
        assertEquals(37L, context.getAllValues().get(0).expectedAuthorityVersion());
        assertEquals(38L, context.getAllValues().get(1).expectedAuthorityVersion());
        verify(fakeDb).update(anyString(), any(Object[].class));
        assertEquals(accepted, authority());
        assertEquals(1, json.valueToTree(current().get("trace")).size());
    }

    @Test void manualResumeRotatesRealHandlerLeaseAndKeepsProducerAttemptSeparate() {
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", meta(ATTEMPT, TRACE, 1));
        service.record(ACTOR, SESSION, RUN, GENERATION, "done", Map.of("runId", RUN, "attemptId", ATTEMPT,
                "sequence", 2, "at", 10L, "finishReason", "error", "resumable", true));
        String resumedTrace = "fake_resume_trace";
        String resumedGeneration = service.resumeWriter(ACTOR, SESSION, RUN, resumedTrace);
        assertNotEquals(GENERATION, resumedGeneration);
        service.record(ACTOR, SESSION, RUN, GENERATION, "meta", meta(NEXT_ATTEMPT, resumedTrace, 1));
        service.record(ACTOR, SESSION, RUN, resumedGeneration, "meta", meta(NEXT_ATTEMPT, resumedTrace, 1));
        verify(metaProducer, times(2)).acceptMetaAndProject(any());
        assertEquals(NEXT_ATTEMPT, current().get("eventAttempt"));
        assertEquals(39L, authority().path("authorityVersion").asLong());
        assertEquals(resumedTrace, authority().path("acceptedMetaReceipt").path("traceId").asText());
        assertEquals(ATTEMPT, json.valueToTree(current().get("workbenchRun")).path("producerAttemptId").asText());
        assertEquals(2, fakePermits.size());
    }

    @Test void missingOwnedVersionDoesNotDefaultToZero() {
        current().put("workbenchAuthority", Map.of());
        assertEquals("caller_not_ready", assertThrows(WorkbenchException.class,
                () -> service.record(ACTOR, SESSION, RUN, GENERATION, "meta", meta(ATTEMPT, TRACE, 1))).reason());
        verifyNoInteractions(metaProducer, fakeBootstrap);
        assertTrue(fakePermits.isEmpty());
    }

    @Test void missingProducerIsAnExplicitRefusal() {
        when(fakeMetaProvider.getIfAvailable()).thenReturn(null);
        assertEquals("caller_not_ready", assertThrows(WorkbenchException.class,
                () -> service.record(ACTOR, SESSION, RUN, GENERATION, "meta", meta(ATTEMPT, TRACE, 1))).reason());
        verifyNoInteractions(metaProducer, fakeBootstrap);
        assertTrue(fakePermits.isEmpty());
    }

    private Map<String, Object> current() { return fakePending.get(RUN); }
    private ObjectNode authority() { return json.valueToTree(current().get("workbenchAuthority")); }
    private Map<String, Object> meta(String attempt, String trace, long sequence) {
        Map<String, Object> received = new LinkedHashMap<>();
        received.put("runtimeContractVersion", 1); received.put("runId", RUN); received.put("attemptId", attempt);
        received.put("sequence", sequence); received.put("at", 5L); received.put("traceId", trace); received.put("sessionId", SESSION);
        received.put("operationType", "summary"); received.put("engine", "fake_engine"); received.put("scope", current().get("scope"));
        received.put("provider", null); received.put("model", null); received.put("executionMode", "manual");
        received.put("resumed", !TRACE.equals(trace)); received.put("deliveryMode", "execute"); received.put("producerAttemptId", null);
        return received;
    }
}
