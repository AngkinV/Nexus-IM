package com.nexus.chat.service.agent;

import com.nexus.chat.controller.agent.AgentController;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.CompanionRole;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.CompanionRoleRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.security.JwtTokenProvider;
import com.nexus.chat.service.agent.memory.AgentMemoryService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Isolated authored source, NOT executed in this batch. Only the existing
 * snapshotting test store, Mockito and synthetic roles; no Spring app/DB/HTTP/model.
 */
class AgentPresetCatalogTest {
    private static final String EXTRA_MARKER = "_synthetic_" + "catalog_extra_741852";
    private final AgentWorkbenchTestStore store = new AgentWorkbenchTestStore();
    private final AgentMemoryService memory = mock(AgentMemoryService.class);
    private final CompanionRoleRepository roles = mock(CompanionRoleRepository.class);

    private AgentSessionService withCatalog() throws ReflectiveOperationException {
        // Keep exercising the old production constructor, not a new test-only overload.
        AgentSessionService service = new AgentSessionService(store.sessions, memory);
        Field field = AgentSessionService.class.getDeclaredField("presetRoleRepository");
        field.setAccessible(true);
        field.set(service, roles);
        return service;
    }

    private AgentController controller(AgentSessionService sessions, JwtTokenProvider jwt) {
        return new AgentController(mock(AgentGatewayService.class), jwt,
                mock(ChatMemberRepository.class), mock(MessageRepository.class), memory, sessions,
                mock(AgentRunService.class), mock(AgentWorkspaceService.class));
    }

    private static CompanionRole role(Long owner, Long id, Long version) {
        CompanionRole role = new CompanionRole();
        role.setUserId(owner);
        role.setId(id);
        role.setName("Owned role " + id);
        role.setVersion(version);
        return role;
    }

    @Test
    void ownedCatalogProjectsActualFieldsInRepositoryOrder() throws Exception {
        CompanionRole first = role(7L, 41L, 0L);
        first.setTraits("Thoughtful and precise");
        first.setTone("Warm");
        first.setBackground("A user-authored backstory");
        CompanionRole second = role(7L, 42L, 8L);
        when(roles.findByUserIdOrderByIdAsc(7L)).thenReturn(List.of(first, second));

        var items = withCatalog().listPresetsForUser(7L);

        assertEquals(List.of(41L, 42L), items.stream().map(AgentSessionService.PresetCatalogItem::id).toList());
        assertEquals(new AgentSessionService.PresetCatalogItem(41L, first.getName(), 0L,
                first.getTraits(), first.getTone(), first.getBackground()), items.get(0));
        assertEquals(Long.valueOf(8L), items.get(1).version());
        verify(roles).findByUserIdOrderByIdAsc(7L);
        verifyNoInteractions(store.sessions, memory);
    }

    @Test
    void foreignAndMissingOwnersAreFilteredBeforeProjection() throws Exception {
        CompanionRole foreign = role(8L, 99L, 4L);
        foreign.setName(EXTRA_MARKER);
        CompanionRole missingOwner = role(null, 100L, 1L);
        when(roles.findByUserIdOrderByIdAsc(7L))
                .thenReturn(Arrays.asList(foreign, role(7L, 41L, 3L), missingOwner, null));

        var items = withCatalog().listPresetsForUser(7L);

        assertEquals(1, items.size());
        assertEquals(Long.valueOf(41L), items.get(0).id());
        assertFalse(store.mapper.writeValueAsString(items).contains(EXTRA_MARKER));
        verify(roles).findByUserIdOrderByIdAsc(7L);
        verify(roles, never()).findByIdAndUserId(anyLong(), anyLong());
    }

    @Test
    void genuinelyEmptyCatalogRemainsAnEmptyArray() throws Exception {
        when(roles.findByUserIdOrderByIdAsc(7L)).thenReturn(List.of());

        var items = withCatalog().listPresetsForUser(7L);

        assertTrue(items.isEmpty());
        assertEquals("[]", store.mapper.writeValueAsString(items));
        verifyNoInteractions(store.sessions, memory);
    }

    @Test
    void repositoryFailureIsControlledAndNeverReportedAsEmpty() throws Exception {
        when(roles.findByUserIdOrderByIdAsc(7L)).thenThrow(new RuntimeException(EXTRA_MARKER));
        AgentSessionService service = withCatalog();

        AgentException error = assertThrows(AgentException.class, () -> service.listPresetsForUser(7L));

        assertEquals(AgentErrorCode.AGENT_SYS_50001, error.getCode());
        assertEquals("Preset catalog unavailable", error.getMessage());
        assertFalse(error.getMessage().contains(EXTRA_MARKER));
        assertNull(error.getCause());
        assertTrue(error.getDetails().isEmpty());
    }

    @Test
    void unexpectedNullRepositoryResultIsNotAFalseEmptySuccess() throws Exception {
        when(roles.findByUserIdOrderByIdAsc(7L)).thenReturn(null);
        AgentSessionService service = withCatalog();

        AgentException error = assertThrows(AgentException.class, () -> service.listPresetsForUser(7L));

        assertEquals(AgentErrorCode.AGENT_SYS_50001, error.getCode());
    }

    @Test
    void actualZeroAndNullVersionAndNullablePersonaFieldsArePreserved() throws Exception {
        when(roles.findByUserIdOrderByIdAsc(7L)).thenReturn(List.of(role(7L, 41L, 0L), role(7L, 42L, null)));

        var items = withCatalog().listPresetsForUser(7L);

        assertEquals(Long.valueOf(0L), items.get(0).version());
        assertNull(items.get(1).version());
        assertNull(items.get(0).traits());
        assertNull(items.get(0).tone());
        assertNull(items.get(0).background());
        var json = store.mapper.readTree(store.mapper.writeValueAsString(items));
        assertEquals(0L, json.get(0).get("version").longValue());
        assertTrue(json.get(1).get("version").isNull());
        assertTrue(json.get(0).get("background").isNull());
    }

    @Test
    void serializationContainsOnlyTheSixWhitelistedProperties() throws Exception {
        CompanionRole role = role(7L, 41L, 3L);
        role.setGreeting(EXTRA_MARKER);
        role.setBaselineMood(EXTRA_MARKER);
        role.setOriginSessionId(991234L); // Tavern origin, never a workbench binding.
        when(roles.findByUserIdOrderByIdAsc(7L)).thenReturn(List.of(role));

        String serialized = store.mapper.writeValueAsString(withCatalog().listPresetsForUser(7L));
        var node = store.mapper.readTree(serialized).get(0);
        Set<String> keys = new HashSet<>();
        node.fieldNames().forEachRemaining(keys::add);

        assertEquals(Set.of("id", "name", "version", "traits", "tone", "background"), keys);
        assertFalse(serialized.contains(EXTRA_MARKER));
        for (String forbidden : List.of("userId", "originSessionId", "greeting", "baselineMood",
                "modelUrl", "provider", "credential", "params", "allowedTools")) {
            assertFalse(node.has(forbidden), forbidden);
        }
        verifyNoInteractions(store.sessions, memory);
    }

    @Test
    void absentOrInvalidAuthenticatedOwnerIsRejectedBeforeAnyLookup() throws Exception {
        AgentSessionService service = withCatalog();
        for (Long owner : Arrays.asList(null, 0L, -1L)) {
            AgentException error = assertThrows(AgentException.class, () -> service.listPresetsForUser(owner));
            assertEquals(AgentErrorCode.AGENT_AUTH_40101, error.getCode());
        }
        verifyNoInteractions(roles);
    }

    @Test
    void controllerUsesOnlyJwtOwnerNotClientUserId() throws Exception {
        when(roles.findByUserIdOrderByIdAsc(7L)).thenReturn(List.of(role(7L, 41L, 3L)));
        JwtTokenProvider jwt = mock(JwtTokenProvider.class);
        when(jwt.getUserIdFromToken("unit_token")).thenReturn(7L);
        HttpServletRequest http = mock(HttpServletRequest.class);
        when(http.getHeader("Authorization")).thenReturn("Bearer unit_token");
        when(http.getHeader("X-Request-Id")).thenReturn("unit_request_001");
        when(http.getParameter("userId")).thenReturn("8"); // Deliberately ignored.

        var response = controller(withCatalog(), jwt).listPresets(http);
        var body = response.getBody();

        assertNotNull(body);
        assertEquals("OK", body.getCode());
        assertEquals("unit_request_001", body.getRequestId());
        assertEquals(Long.valueOf(41L), body.getData().get(0).id());
        verify(roles).findByUserIdOrderByIdAsc(7L);
        verify(http, never()).getParameter(anyString());
        verifyNoInteractions(store.sessions, memory);
    }

    @Test
    void controllerRejectsMissingJwtBeforeCallingTheService() {
        AgentSessionService sessions = mock(AgentSessionService.class);
        HttpServletRequest http = mock(HttpServletRequest.class);

        AgentException error = assertThrows(AgentException.class,
                () -> controller(sessions, mock(JwtTokenProvider.class)).listPresets(http));

        assertEquals(AgentErrorCode.AGENT_AUTH_40101, error.getCode());
        verifyNoInteractions(sessions, roles);
    }

    @Test
    void oldTwoArgumentConstructorStillSupportsOwnedSessionsAndCreation() {
        AgentSessionService service = new AgentSessionService(store.sessions, memory);
        assertTrue(service.findOwned(7L, "as_test").isPresent());
        assertEquals("as_test", service.mustOwn(7L, "as_test").getSessionId());
        AgentException foreign = assertThrows(AgentException.class, () -> service.mustOwn(7L, "as_foreign"));
        assertEquals(AgentErrorCode.AGENT_AUTHZ_40301, foreign.getCode());
        when(store.sessions.save(any(AgentSession.class))).thenAnswer(invocation -> invocation.getArgument(0));

        var created = service.create(7L, "Unchanged session");

        assertEquals("Unchanged session", created.getTitle());
        assertTrue(created.getSessionId().startsWith("as_"));
        verifyNoInteractions(roles);
    }

    @Test
    void missingOptionalRepositoryFailsClosedWithoutBreakingTheOldConstructor() {
        AgentSessionService service = new AgentSessionService(store.sessions, memory);

        AgentException error = assertThrows(AgentException.class, () -> service.listPresetsForUser(7L));

        assertEquals(AgentErrorCode.AGENT_SYS_50001, error.getCode());
        assertTrue(service.findOwned(7L, "as_test").isPresent());
        verifyNoInteractions(roles);
    }
}
