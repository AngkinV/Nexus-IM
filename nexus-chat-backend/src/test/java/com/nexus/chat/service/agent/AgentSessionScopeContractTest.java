package com.nexus.chat.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.controller.agent.AgentController;
import com.nexus.chat.dto.agent.AgentSessionDtos.PresetSnapshot;
import com.nexus.chat.model.agent.AgentScopeBinding;
import com.nexus.chat.model.agent.AgentScopeGrant;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.ChatRepository;
import com.nexus.chat.repository.ContactRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.repository.agent.AgentScopeBindingRepository;
import com.nexus.chat.repository.agent.AgentScopeGrantRepository;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.security.JwtTokenProvider;
import com.nexus.chat.service.agent.memory.AgentMemoryService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real session/binding/grant JPA repositories + real transactional services, isolated in-memory H2 only.
 * SOURCE ONLY in this delivery: no application context scan, private config, service or real DB.
 */
class AgentSessionScopeContractTest {
    private static final ScopeDtos.Selection EMPTY = new ScopeDtos.Selection(List.of(), ScopeDtos.TimeRange.unbounded());
    private static final PresetSnapshot PRESET = new PresetSnapshot(41L, 0L, "frozen", "careful", null, "fiction");

    private static MockHttpServletRequest ownerRequest() {
        var request = new MockHttpServletRequest(); request.addHeader("Authorization", "Bearer owner-token");
        return request;
    }

    @Test
    void realNewUnpresetSessionCommitsV1AndEmptyBindingTogetherWithoutCreatingAnyGrant() {
        try (var store = new Store()) {
            var view = store.service.createWithScope(7L, "new", null, null, null, EMPTY);
            assertEquals(1, view.getScopeContractVersion()); assertNull(view.getPresetSnapshot());
            assertEquals(EMPTY, view.getScope().selection());
            assertEquals(1L, view.getScope().bindingVersion()); assertEquals(1L, view.getScope().sessionGeneration());
            assertEquals(1, store.read(() -> store.sessions.findBySessionId(view.getSessionId()).orElseThrow().getScopeContractVersion()));
            assertEquals(view.getScope(), store.scopes.get(7L, view.getSessionId()));
            assertEquals(0L, store.read(store.grants::count).longValue());
            assertEquals(view.getScope(), store.controller.getSession(view.getSessionId(), ownerRequest()).getBody().getData().get("scope"));
            assertThrows(ResponseStatusException.class, () -> store.scopes.initializeSessionBinding(7L, view.getSessionId(), EMPTY));
            verifyNoInteractions(store.members, store.chats, store.contacts, store.memory);
        }
    }

    @Test
    void staleJpaWritesAndRenameCannotClearTheDurableProtocolVersion() {
        try (var store = new Store()) {
            var view = store.service.createWithScope(7L, "new", null, null, null, EMPTY);
            store.read(() -> {
                var row = store.sessions.findBySessionId(view.getSessionId()).orElseThrow();
                ReflectionTestUtils.setField(row, "scopeContractVersion", null); // Simulate a stale detached-field overwrite.
                row.setTitle("stale title"); store.sessions.saveAndFlush(row); return null;
            });
            assertEquals(1, store.read(() -> store.sessions.findBySessionId(view.getSessionId()).orElseThrow().getScopeContractVersion()));
            assertEquals(1, store.service.rename(7L, view.getSessionId(), "renamed").getScopeContractVersion());
            assertEquals(view.getScope(), store.scopes.get(7L, view.getSessionId()));
        }
    }

    @Test
    void realV1SessionWithLostBindingCannotMasqueradeAsLegacyOrReinitializeEvenWithoutPreset() {
        try (var store = new Store()) {
            var view = store.service.createWithScope(7L, "new", null, null, null, EMPTY);
            store.read(() -> { store.bindings.deleteById(view.getSessionId()); store.bindings.flush(); return null; });
            assertThrows(AgentScopeService.MissingScopeBindingException.class, () -> store.controller.listSessions(ownerRequest()));
            assertThrows(AgentScopeService.MissingScopeBindingException.class,
                    () -> store.controller.getSession(view.getSessionId(), ownerRequest()));
            assertThrows(ResponseStatusException.class, () -> store.scopes.initializeSessionBinding(7L, view.getSessionId(), EMPTY));
            var row = store.read(() -> store.sessions.findBySessionId(view.getSessionId()).orElseThrow());
            assertEquals(1, row.getScopeContractVersion()); assertNull(row.getPresetSnapshotJson());
            assertEquals(0L, store.read(store.bindings::count).longValue());
        }
    }

    @Test
    void realPreProtocolNullRowRetainsDisplayCompatibilityButNeverObtainsScopeAuthority() {
        try (var store = new Store()) {
            store.seed("as_old", null, false);
            var list = store.controller.listSessions(ownerRequest()).getBody().getData();
            assertEquals(1, list.size()); assertNull(list.get(0).getScope()); assertNull(list.get(0).getScopeContractVersion());
            assertNull(store.controller.getSession("as_old", ownerRequest()).getBody().getData().get("scope"));
            assertThrows(AgentScopeService.MissingScopeBindingException.class, () -> store.scopes.get(7L, "as_old"));
            assertEquals(0L, store.read(store.bindings::count).longValue()); assertEquals(0L, store.read(store.grants::count).longValue());
            verifyNoInteractions(store.members, store.chats, store.contacts, store.memory);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void realPresetSessionRequiresBindingRegardlessOfLifecycleMarker(boolean marked) {
        try (var store = new Store()) {
            store.seed("as_preset", PRESET, marked);
            assertThrows(AgentScopeService.MissingScopeBindingException.class, () -> store.controller.listSessions(ownerRequest()));
            assertThrows(AgentScopeService.MissingScopeBindingException.class,
                    () -> store.controller.getSession("as_preset", ownerRequest()));
            assertEquals(PRESET, store.service.presetSnapshotForUser(7L, "as_preset"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"owner", "tombstone", "decode"})
    void realRepositoryDenialsAreNeverTheTypedLegacyAbsence(String problem) throws Exception {
        String selectionJson = new ObjectMapper().writeValueAsString(EMPTY);
        try (var store = new Store()) {
            store.seed("as_old", null, false);
            store.read(() -> {
                var binding = new AgentScopeBinding(); binding.sessionId = "as_old";
                binding.actorUserId = problem.equals("owner") ? 8L : 7L; binding.bindingVersion = 1;
                binding.tombstone = problem.equals("tombstone");
                binding.selectionJson = problem.equals("decode") ? "not-json" : selectionJson;
                store.bindings.saveAndFlush(binding); return null;
            });
            var listFailure = assertThrows(ResponseStatusException.class, () -> store.controller.listSessions(ownerRequest()));
            var detailFailure = assertThrows(ResponseStatusException.class, () -> store.controller.getSession("as_old", ownerRequest()));
            assertFalse(listFailure instanceof AgentScopeService.MissingScopeBindingException);
            assertFalse(detailFailure instanceof AgentScopeService.MissingScopeBindingException);
            assertEquals(403, listFailure.getStatusCode().value()); assertEquals(403, detailFailure.getStatusCode().value());
            assertNull(store.read(() -> store.sessions.findBySessionId("as_old").orElseThrow().getScopeContractVersion()));
        }
    }

    @Test
    void repositoryStorageFailurePropagatesThroughRealScopeServiceWithoutLegacyFallback() {
        try (var store = new Store()) {
            store.seed("as_old", null, false);
            var failing = mock(AgentScopeBindingRepository.class, org.mockito.AdditionalAnswers.delegatesTo(store.bindings)); var failure = new DataAccessResourceFailureException("synthetic repository failure");
            doThrow(failure).when(failing).lockBySessionId("as_old");
            ReflectionTestUtils.setField(store.scopeTarget, "bindings", failing);
            assertSame(failure, assertThrows(DataAccessResourceFailureException.class, () -> store.controller.listSessions(ownerRequest())));
            assertSame(failure, assertThrows(DataAccessResourceFailureException.class,
                    () -> store.controller.getSession("as_old", ownerRequest())));
        }
    }

    @Test
    void markerFlushFailureRollsBackBothNewSessionAndAlreadyFlushedRealBinding() {
        try (var store = new Store()) {
            var failing = mock(AgentSessionRepository.class, org.mockito.AdditionalAnswers.delegatesTo(store.sessions)); var failure = new IllegalStateException("synthetic marker flush failure");
            doAnswer(call -> {
                store.sessions.saveAndFlush(call.getArgument(0)); // Marker and binding really reached the isolated transaction.
                throw failure;
            }).when(failing).saveAndFlush(any(AgentSession.class));
            ReflectionTestUtils.setField(store.scopeTarget, "scopeSessions", failing);
            assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> store.service.createWithScope(7L, "must roll back", null, null, null, EMPTY)));
            assertEquals(0L, store.read(store.sessions::count).longValue()); assertEquals(0L, store.read(store.bindings::count).longValue());
            assertEquals(0L, store.read(store.grants::count).longValue());
        }
    }

    @Test
    void bindingFlushFailureAlsoRollsBackNewSessionInsteadOfLeavingAFakeLegacyRow() {
        try (var store = new Store()) {
            var failing = mock(AgentScopeBindingRepository.class, org.mockito.AdditionalAnswers.delegatesTo(store.bindings)); var failure = new IllegalStateException("synthetic binding flush failure");
            doAnswer(call -> { store.bindings.saveAndFlush(call.getArgument(0)); throw failure; })
                    .when(failing).saveAndFlush(any(AgentScopeBinding.class));
            ReflectionTestUtils.setField(store.scopeTarget, "bindings", failing);
            assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> store.service.createWithScope(7L, "must roll back", null, null, null, EMPTY)));
            assertEquals(0L, store.read(store.sessions::count).longValue()); assertEquals(0L, store.read(store.bindings::count).longValue());
        }
    }

    @Test
    void failedExistingRowInitializationKeepsOriginalNullFactAndContent() {
        try (var store = new Store()) {
            store.seed("as_old", null, false);
            var failing = mock(AgentSessionRepository.class, org.mockito.AdditionalAnswers.delegatesTo(store.sessions));
            doAnswer(call -> { store.sessions.saveAndFlush(call.getArgument(0)); throw new IllegalStateException("synthetic marker failure"); })
                    .when(failing).saveAndFlush(any(AgentSession.class));
            ReflectionTestUtils.setField(store.scopeTarget, "scopeSessions", failing);
            assertThrows(IllegalStateException.class, () -> store.scopes.initializeSessionBinding(7L, "as_old", EMPTY));
            var row = store.read(() -> store.sessions.findBySessionId("as_old").orElseThrow());
            assertNull(row.getScopeContractVersion()); assertNull(row.getPresetSnapshotJson());
            assertEquals("original", row.getTitle()); assertEquals(7L, row.getUserId());
            assertEquals(0L, store.read(store.bindings::count).longValue());
            assertNull(store.controller.getSession("as_old", ownerRequest()).getBody().getData().get("scope"));
        }
    }

    private static final class Store implements AutoCloseable {
        final SessionFactory factory = new Configuration()
                .addAnnotatedClass(AgentSession.class).addAnnotatedClass(AgentScopeBinding.class).addAnnotatedClass(AgentScopeGrant.class)
                .setProperty("hibernate.connection.driver_class", "org.h2.Driver")
                .setProperty("hibernate.connection.url", "jdbc:h2:mem:scope_contract_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=MySQL;DB_CLOSE_DELAY=-1")
                .setProperty("hibernate.connection.username", "sa")
                .setProperty("hibernate.hbm2ddl.auto", "create-drop") // Isolated fixture only. Never a production migration.
                .setProperty("hibernate.show_sql", "false").buildSessionFactory();
        final JpaTransactionManager transactions = new JpaTransactionManager(factory);
        final TransactionTemplate transaction = new TransactionTemplate(transactions);
        final EntityManager em = SharedEntityManagerCreator.createSharedEntityManager(factory);
        final AgentSessionRepository sessions = new JpaRepositoryFactory(em).getRepository(AgentSessionRepository.class);
        final AgentScopeBindingRepository bindings = new JpaRepositoryFactory(em).getRepository(AgentScopeBindingRepository.class);
        final AgentScopeGrantRepository grants = new JpaRepositoryFactory(em).getRepository(AgentScopeGrantRepository.class);
        final ChatMemberRepository members = mock(ChatMemberRepository.class);
        final ChatRepository chats = mock(ChatRepository.class);
        final ContactRepository contacts = mock(ContactRepository.class);
        final AgentMemoryService memory = mock(AgentMemoryService.class);
        final AgentScopeService scopeTarget = new AgentScopeService(bindings, grants, members, chats, contacts, new ObjectMapper());
        final AgentScopeService scopes;
        final AgentSessionService service;
        final AgentController controller;

        Store() {
            ReflectionTestUtils.setField(scopeTarget, "scopeSessions", sessions);
            ReflectionTestUtils.setField(scopeTarget, "scopeEntityManager", em);
            scopes = transactional(scopeTarget, AgentScopeService.class);
            var target = new AgentSessionService(sessions, memory);
            ReflectionTestUtils.setField(target, "scopeService", scopes);
            service = transactional(target, AgentSessionService.class);
            var jwt = mock(JwtTokenProvider.class); when(jwt.getUserIdFromToken("owner-token")).thenReturn(7L);
            controller = new AgentController(mock(AgentGatewayService.class), jwt, members, mock(MessageRepository.class),
                    memory, service, mock(AgentRunService.class), mock(AgentWorkspaceService.class));
            ReflectionTestUtils.setField(controller, "scopeService", scopes);
        }

        private <T> T transactional(T target, Class<T> type) {
            var proxy = new ProxyFactory(target); proxy.setProxyTargetClass(true);
            proxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
            return type.cast(proxy.getProxy());
        }
        <T> T read(Supplier<T> operation) { return transaction.execute(status -> operation.get()); }
        void seed(String session, PresetSnapshot preset, boolean marked) {
            read(() -> {
                var row = new AgentSession(); row.setUserId(7L); row.setSessionId(session); row.setTitle("original");
                if (preset != null) row.bindPresetSnapshotJson(preset.toJson());
                if (marked) row.initializeScopeContractV1();
                sessions.saveAndFlush(row); return null;
            });
        }
        @Override public void close() { factory.close(); }
    }
}
