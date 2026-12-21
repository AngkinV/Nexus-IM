package com.nexus.chat.service.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.agent.AgentSessionDtos;
import com.nexus.chat.dto.agent.AgentSessionDtos.PresetSnapshot;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.CompanionRole;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.CompanionRoleRepository;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.service.agent.memory.AgentMemoryService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** NEW-03 source regressions. H2/JPA fixtures contain only synthetic rows, never application config. */
class AgentPresetSessionTest {
    private AgentSessionRepository sessions;
    private CompanionRoleRepository roles;
    private EntityManager em;
    private AgentMemoryService memory;
    private AgentSessionService service;

    @BeforeEach
    void setUp() {
        sessions = mock(AgentSessionRepository.class);
        roles = mock(CompanionRoleRepository.class);
        em = mock(EntityManager.class);
        memory = mock(AgentMemoryService.class);
        service = new AgentSessionService(sessions, memory);
        ReflectionTestUtils.setField(service, "presetRoleRepository", roles);
        ReflectionTestUtils.setField(service, "presetEntityManager", em);
    }

    private static CompanionRole role(Long owner, Long version) {
        var role = new CompanionRole();
        role.setId(41L); role.setUserId(owner); role.setVersion(version);
        role.setName("写作助手"); role.setTraits("严谨"); role.setTone(null); role.setBackground("角色设定，不是用户事实");
        role.setActive(true);
        return role;
    }

    private void offer(CompanionRole role) {
        when(roles.findByIdAndUserId(41L, 7L)).thenReturn(Optional.of(role));
    }

    @Test
    void createsOwnedVersionZeroSnapshotOnceAndNeverReloadsChangedOrDeletedRole() {
        var role = role(7L, 0L); offer(role);
        var saved = new AtomicReference<AgentSession>();
        when(sessions.save(any())).thenAnswer(i -> { var row = (AgentSession) i.getArgument(0); row.setId(1L); saved.set(row); return row; });
        var view = service.createWithPreset(7L, "  文案  ", 41L, 0L);
        var expected = new PresetSnapshot(41L, 0L, "写作助手", "严谨", null, "角色设定，不是用户事实");
        assertEquals(expected, view.getPresetSnapshot());
        assertEquals(expected, PresetSnapshot.fromJson(saved.get().getPresetSnapshotJson()));
        assertNull(saved.get().getBoundChatId(), "a persona does not grant chat access");
        assertEquals("文案", view.getTitle());
        assertThrows(IllegalStateException.class, () -> saved.get().bindPresetSnapshotJson(expected.toJson()));
        verify(em).refresh(role, LockModeType.PESSIMISTIC_READ);
        verify(roles).findByIdAndUserId(41L, 7L);
        clearInvocations(roles, em);

        role.setName("修改后"); role.setTraits("已变更"); role.setVersion(1L); role.setActive(false);
        when(sessions.findBySessionId(view.getSessionId())).thenReturn(Optional.of(saved.get()));
        assertEquals(expected, service.presetSnapshotForUser(7L, view.getSessionId()));
        when(roles.findByIdAndUserId(41L, 7L)).thenReturn(Optional.empty()); // Deleted directory entry.
        assertEquals(expected, service.rename(7L, view.getSessionId(), "新标题").getPresetSnapshot());
        verifyNoInteractions(roles, em, memory);
    }

    @Test
    void directoryUsesOnlyActiveOwnedRowsWithTheirRealVersions() {
        var own = role(7L, 0L);
        var inactive = role(7L, 3L); inactive.setId(42L); inactive.setActive(false);
        var foreign = role(8L, 9L); foreign.setId(43L);
        when(roles.findByUserIdOrderByIdAsc(7L)).thenReturn(List.of(own, inactive, foreign));
        var directory = service.listPresetsForUser(7L);
        assertEquals(List.of(new AgentSessionService.PresetCatalogItem(41L, "写作助手", 0L,
                "严谨", null, "角色设定，不是用户事实")), directory);
        verify(roles).findByUserIdOrderByIdAsc(7L);
        verifyNoInteractions(sessions, em, memory);
    }

    @Test
    void corruptCatalogVersionIsNotInventedAsZeroOrHiddenAsSuccess() {
        when(roles.findByUserIdOrderByIdAsc(7L)).thenReturn(List.of(role(7L, null)));
        assertEquals(AgentErrorCode.AGENT_SYS_50001,
                assertThrows(AgentException.class, () -> service.listPresetsForUser(7L)).getCode());
    }

    static Stream<Arguments> invalidSelections() {
        return Stream.of(Arguments.of(null, 0L), Arguments.of(41L, null), Arguments.of(0L, 0L),
                Arguments.of(-1L, 0L), Arguments.of(41L, -1L));
    }

    @ParameterizedTest
    @MethodSource("invalidSelections")
    void rejectsBadIdOrMissingVersionBeforeReadingOrSaving(Long id, Long version) {
        assertEquals(AgentErrorCode.AGENT_PARAM_40001,
                assertThrows(AgentException.class, () -> service.createWithPreset(7L, "title", id, version)).getCode());
        verifyNoInteractions(roles, sessions, em, memory);
    }

    @Test
    void rejectsUnknownAndForeignPresetsWithoutLookingUpAnUnownedRow() {
        when(roles.findByIdAndUserId(41L, 7L)).thenReturn(Optional.empty());
        assertEquals(AgentErrorCode.AGENT_AUTHZ_40301,
                assertThrows(AgentException.class, () -> service.createWithPreset(7L, "title", 41L, 0L)).getCode());
        offer(role(8L, 0L));
        assertEquals(AgentErrorCode.AGENT_AUTHZ_40301,
                assertThrows(AgentException.class, () -> service.createWithPreset(7L, "title", 41L, 0L)).getCode());
        verify(roles, never()).findById(anyLong());
        verifyNoInteractions(sessions, em, memory);
    }

    @Test
    void rejectsDisabledMissingVersionAndChangedPresetsWithoutCreatingSession() {
        var role = role(7L, 0L); offer(role);
        role.setActive(false);
        assertEquals(AgentErrorCode.AGENT_PARAM_40001,
                assertThrows(AgentException.class, () -> service.createWithPreset(7L, "title", 41L, 0L)).getCode());
        role.setActive(true); role.setVersion(null);
        assertEquals(AgentErrorCode.AGENT_SYS_50001,
                assertThrows(AgentException.class, () -> service.createWithPreset(7L, "title", 41L, 0L)).getCode());
        role.setVersion(1L);
        assertEquals(HttpStatus.CONFLICT,
                assertThrows(ResponseStatusException.class, () -> service.createWithPreset(7L, "title", 41L, 0L)).getStatusCode());
        verifyNoInteractions(sessions, memory);
    }

    @Test
    void refreshUnderLockRejectsChangeAfterTheInitialOwnedRead() {
        var role = role(7L, 0L); offer(role);
        doAnswer(i -> { role.setVersion(1L); return null; }).when(em).refresh(role, LockModeType.PESSIMISTIC_READ);
        assertEquals(HttpStatus.CONFLICT,
                assertThrows(ResponseStatusException.class, () -> service.createWithPreset(7L, "title", 41L, 0L)).getStatusCode());
        verifyNoInteractions(sessions, memory);
    }

    @Test
    void missingAuthorityCannotDowngradeBindingToLegacyButLegacyRemainsUnchanged() {
        ReflectionTestUtils.setField(service, "presetEntityManager", null);
        assertEquals(AgentErrorCode.AGENT_SYS_50001,
                assertThrows(AgentException.class, () -> service.createWithPreset(7L, "title", 41L, 0L)).getCode());
        ReflectionTestUtils.setField(service, "presetRoleRepository", null);
        when(sessions.save(any())).thenAnswer(i -> i.getArgument(0));
        var legacy = service.createWithPreset(7L, "legacy", null, null);
        assertNull(legacy.getPresetSnapshot());
        assertFalse(new ObjectMapper().valueToTree(legacy).has("presetSnapshot"));
        verifyNoInteractions(roles, em, memory);
    }

    @Test
    void createWithPresetCoexistsWithHierarchyStringOverloadForUntypedNullArguments() throws Exception {
        class HierarchySessionService extends AgentSessionService {
            HierarchySessionService(AgentSessionRepository repository, AgentMemoryService memoryService) {
                super(repository, memoryService);
            }

            public AgentSessionDtos.SessionView create(Long userId, String title, String parentSessionId, String sessionType) {
                throw new AssertionError("hierarchy overload must not be invoked by createWithPreset");
            }
        }
        var hierarchyService = new HierarchySessionService(sessions, memory);
        ReflectionTestUtils.setField(hierarchyService, "presetRoleRepository", roles);
        ReflectionTestUtils.setField(hierarchyService, "presetEntityManager", em);
        when(sessions.save(any())).thenAnswer(i -> i.getArgument(0));

        var legacy = hierarchyService.createWithPreset(7L, "legacy", null, null);
        assertNull(legacy.getPresetSnapshot());
        assertEquals("legacy", legacy.getTitle());
        assertFalse(new ObjectMapper().valueToTree(legacy).has("presetSnapshot"));
        assertThrows(NoSuchMethodException.class,
                () -> AgentSessionService.class.getDeclaredMethod("create", Long.class, String.class, Long.class, Long.class));
        assertNotNull(AgentSessionService.class.getDeclaredMethod("create", Long.class, String.class));
        assertNotNull(AgentSessionService.class.getDeclaredMethod("createWithPreset", Long.class, String.class, Long.class, Long.class));
        verifyNoInteractions(roles, em, memory);
    }

    @Test
    void storedSnapshotMustBeOwnedAndValidNeverSilentlyLegacy() {
        var row = new AgentSession(); row.setUserId(7L); row.setSessionId("as_bad");
        row.bindPresetSnapshotJson("{}");
        when(sessions.findBySessionId("as_bad")).thenReturn(Optional.of(row));
        assertEquals(AgentErrorCode.AGENT_AUTHZ_40301,
                assertThrows(AgentException.class, () -> service.presetSnapshotForUser(8L, "as_bad")).getCode());
        assertEquals(AgentErrorCode.AGENT_SYS_50001,
                assertThrows(AgentException.class, () -> service.presetSnapshotForUser(7L, "as_bad")).getCode());
        verifyNoInteractions(roles, em, memory);
    }

    @Test
    void nullableContentIsAlwaysOnWireEvenWhenApplicationMapperOmitsNulls() throws Exception {
        var snapshot = new PresetSnapshot(Long.MAX_VALUE, 0L, "角色😀", null, null, null);
        var mapper = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
        var wire = mapper.readTree(mapper.writeValueAsBytes(snapshot));
        assertEquals(6, wire.size());
        assertTrue(wire.get("traits").isNull()); assertTrue(wire.get("tone").isNull()); assertTrue(wire.get("background").isNull());
        assertEquals(snapshot, PresetSnapshot.fromJson(snapshot.toJson()));
        var legacy = new AgentSession(); legacy.setId(2L);
        assertThrows(IllegalStateException.class, () -> legacy.bindPresetSnapshotJson(snapshot.toJson()));
    }

    @Test
    void scopeContractIsNullableServerOnlyAndCanOnlyAdvanceOnceWithoutChangingPersona() throws Exception {
        var row = new ObjectMapper().readValue("{\"userId\":7,\"sessionId\":\"as_old\",\"scopeContractVersion\":99}", AgentSession.class);
        assertNull(row.getScopeContractVersion(), "client JSON cannot write a lifecycle fact");
        var field = AgentSession.class.getDeclaredField("scopeContractVersion");
        var column = field.getAnnotation(jakarta.persistence.Column.class);
        assertEquals("scope_contract_version", column.name()); assertTrue(column.nullable()); assertFalse(column.updatable());
        assertThrows(NoSuchMethodException.class, () -> AgentSession.class.getMethod("setScopeContractVersion", Integer.class));
        row.initializeScopeContractV1();
        assertEquals(1, row.getScopeContractVersion());
        assertThrows(IllegalStateException.class, row::initializeScopeContractV1);
        assertEquals(1, row.getScopeContractVersion()); assertNull(row.getPresetSnapshotJson());
        assertEquals(7L, row.getUserId()); assertEquals("as_old", row.getSessionId());
        assertFalse(new ObjectMapper().readTree(new ObjectMapper().writeValueAsBytes(row)).has("scopeContractVersion"));
    }

    static Stream<String> invalidSnapshots() {
        String valid = new PresetSnapshot(41L, 0L, "角色", null, null, null).toJson();
        return Stream.of("{}", valid.replace("41", "\"41\""), valid.replace("41", "41.0"),
                valid.replace("\"presetVersion\":0", "\"presetVersion\":true"),
                valid.replace("\"presetVersion\":0", "\"presetVersion\":-1"),
                valid.replace("\"traits\":null,", ""), valid.replace("\"tone\":null", "\"tone\":[]"),
                valid.replace("\"name\":\"角色\"", "\"name\":\"　 \""),
                valid.replaceFirst("\\{", "{\"ownerUserId\":7,"),
                valid.replaceFirst("\\{", "{\"presetId\":41,"), valid + " {}");
    }

    @ParameterizedTest
    @MethodSource("invalidSnapshots")
    void storedSnapshotParserEnforcesClosedStrictContract(String json) {
        assertThrows(IllegalArgumentException.class, () -> PresetSnapshot.fromJson(json));
    }

    @Test
    void h2PersistsImmutableSnapshotThroughRoleEditDeletionAndSessionRename() {
        try (var h2 = new H2Store()) {
            var em = h2.em; em.getTransaction().begin();
            var role = role(7L, null); role.setId(null); em.persist(role); em.flush();
            var view = h2.service.createWithPreset(7L, "history", role.getId(), role.getVersion()); em.flush();
            var expected = view.getPresetSnapshot();
            String sid = view.getSessionId(); em.getTransaction().commit();

            em.getTransaction().begin();
            role.setName("later persona"); role.setTone("later tone"); em.flush(); em.getTransaction().commit();
            em.getTransaction().begin(); em.remove(role); em.flush(); em.getTransaction().commit(); em.clear();

            em.getTransaction().begin();
            assertEquals(expected, h2.service.presetSnapshotForUser(7L, sid));
            assertEquals(expected, h2.service.rename(7L, sid, "renamed").getPresetSnapshot());
            var row = h2.sessions.findBySessionId(sid).orElseThrow();
            assertThrows(IllegalStateException.class, () -> row.bindPresetSnapshotJson(expected.toJson()));
            // Verify the real Hibernate updatable=false mapping, even against a field-level bypass.
            ReflectionTestUtils.setField(row, "presetSnapshotJson", new PresetSnapshot(99L, 9L, "tampered", null, null, null).toJson());
            em.flush(); em.getTransaction().commit(); em.clear();
            assertEquals(expected, h2.service.presetSnapshotForUser(7L, sid));
            assertEquals("renamed", h2.sessions.findBySessionId(sid).orElseThrow().getTitle());
            assertTrue(h2.roles.findById(role.getId()).isEmpty());
            assertEquals(AgentErrorCode.AGENT_AUTHZ_40301,
                    assertThrows(AgentException.class, () -> h2.service.presetSnapshotForUser(8L, sid)).getCode());
        }
    }

    @Test
    void h2RefreshRejectsStaleManagedVersionAndLegacyRowsStayNull() {
        try (var h2 = new H2Store()) {
            var em = h2.em; em.getTransaction().begin();
            var role = role(7L, null); role.setId(null); em.persist(role); em.flush(); em.getTransaction().commit();
            Long id = role.getId(); Long seenVersion = role.getVersion();
            em.getTransaction().begin(); // role is still managed with the catalog version.
            var other = h2.factory.createEntityManager();
            try {
                other.getTransaction().begin();
                other.find(CompanionRole.class, id).setTone("changed after catalog read");
                other.getTransaction().commit();
            } finally {
                if (other.getTransaction().isActive()) other.getTransaction().rollback();
                other.close();
            }
            assertEquals(HttpStatus.CONFLICT,
                    assertThrows(ResponseStatusException.class, () -> h2.service.createWithPreset(7L, "stale", id, seenVersion)).getStatusCode());
            em.getTransaction().rollback(); em.clear();
            assertEquals(0L, h2.sessions.count());
            em.getTransaction().begin();
            var legacy = h2.service.createWithPreset(7L, "legacy", null, null); em.flush(); em.getTransaction().commit(); em.clear();
            var row = h2.sessions.findBySessionId(legacy.getSessionId()).orElseThrow();
            assertNull(row.getPresetSnapshotJson());
            assertNull(h2.service.presetSnapshotForUser(7L, legacy.getSessionId()));
            assertThrows(IllegalStateException.class, () -> row.bindPresetSnapshotJson(new PresetSnapshot(id, 0L, "late", null, null, null).toJson()));
        }
    }

    private static final class H2Store implements AutoCloseable {
        final SessionFactory factory = new Configuration()
                .addAnnotatedClass(AgentSession.class).addAnnotatedClass(CompanionRole.class)
                .setProperty("hibernate.connection.driver_class", "org.h2.Driver")
                .setProperty("hibernate.connection.url", "jdbc:h2:mem:new03_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=MySQL;DB_CLOSE_DELAY=-1")
                .setProperty("hibernate.connection.username", "sa")
                .setProperty("hibernate.hbm2ddl.auto", "create-drop") // Isolated test schema only, not production DDL.
                .setProperty("hibernate.show_sql", "false")
                .buildSessionFactory();
        final EntityManager em = factory.createEntityManager();
        final AgentSessionRepository sessions = new JpaRepositoryFactory(em).getRepository(AgentSessionRepository.class);
        final CompanionRoleRepository roles = new JpaRepositoryFactory(em).getRepository(CompanionRoleRepository.class);
        final AgentSessionService service = new AgentSessionService(sessions, mock(AgentMemoryService.class));

        H2Store() {
            ReflectionTestUtils.setField(service, "presetRoleRepository", roles);
            ReflectionTestUtils.setField(service, "presetEntityManager", em);
        }
        @Override public void close() {
            try { if (em.getTransaction().isActive()) em.getTransaction().rollback(); }
            finally { try { em.close(); } finally { factory.close(); } }
        }
    }
}
