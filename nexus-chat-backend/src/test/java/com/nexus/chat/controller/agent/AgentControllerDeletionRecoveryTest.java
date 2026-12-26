package com.nexus.chat.controller.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.agent.AgentSessionDtos;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.security.JwtTokenProvider;
import com.nexus.chat.service.agent.AgentGatewayService;
import com.nexus.chat.service.agent.AgentRunService;
import com.nexus.chat.service.agent.AgentSessionService;
import com.nexus.chat.service.agent.AgentWorkspaceService;
import com.nexus.chat.service.agent.memory.AgentMemoryService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Source regressions for scope-denied session visibility and a failed-purge DELETE retry. */
class AgentControllerDeletionRecoveryTest {
    private final AgentGatewayService gateway = mock(AgentGatewayService.class);
    private final AgentRunService runs = mock(AgentRunService.class);
    private final AgentWorkspaceService workspace = mock(AgentWorkspaceService.class);
    private final AgentMemoryService memory = mock(AgentMemoryService.class);
    private final AgentSessionService sessions = mock(AgentSessionService.class);
    private final JwtTokenProvider jwt = mock(JwtTokenProvider.class);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final AgentController controller = new AgentController(gateway, jwt, mock(ChatMemberRepository.class),
            mock(MessageRepository.class), memory, sessions, runs, workspace);
    private AgentScopeService scopes;

    @BeforeEach
    void setup() {
        request.addHeader("Authorization", "Bearer test-token");
        when(jwt.getUserIdFromToken("test-token")).thenReturn(7L);
        scopes = mock(AgentScopeService.class);
        ReflectionTestUtils.setField(controller, "scopeService", scopes);
    }

    @Test
    void listIsolatesRevokedChildAndReturnsOnlySafeRetryMetadata() throws Exception {
        var root = row("as_root001", null);
        var revoked = row("as_child01", "as_root001");
        var sibling = row("as_sibling1", "as_root001");
        when(sessions.listForUser(7L)).thenReturn(List.of(root, revoked, sibling));
        var safeScope = new ScopeDtos.Binding(1, 1,
                new ScopeDtos.Selection(List.of(new ScopeDtos.Target("group", 701L)), ScopeDtos.TimeRange.unbounded()));
        when(scopes.get(7L, "as_root001")).thenReturn(safeScope);
        when(scopes.get(7L, "as_child01")).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Scope denied; private scope details must not be returned"));
        when(scopes.get(7L, "as_sibling1")).thenReturn(safeScope);
        when(scopes.isDeletePending(7L, "as_child01")).thenReturn(true);

        var response = controller.listSessions(request);
        var rows = response.getBody().getData();
        assertEquals(200, response.getStatusCode().value());
        assertEquals(3, rows.size(), "one tombstoned child cannot hide its owner or siblings");
        assertNotNull(rows.get(0).getScope());
        assertNull(rows.get(1).getScope(), "never serialize an unavailable or revoked scope");
        assertTrue(rows.get(1).isScopeUnavailable());
        assertTrue(rows.get(1).isDeletePending());
        assertNotNull(rows.get(2).getScope());
        String safeWire = new ObjectMapper().writeValueAsString(rows.get(1));
        assertFalse(safeWire.contains("701"), "a sibling's scope cannot leak into the unavailable row");
        assertFalse(safeWire.contains("private scope details"));
        verify(scopes).isDeletePending(7L, "as_child01");
    }

    @Test
    void ownerAndScopeDatabaseFailuresAreNotSwallowed() {
        when(sessions.listForUser(7L)).thenThrow(new DataAccessResourceFailureException("owner query failed"));
        assertThrows(DataAccessResourceFailureException.class, () -> controller.listSessions(request));

        when(sessions.listForUser(7L)).thenReturn(List.of(row("as_child01", "as_root001")));
        when(scopes.get(eq(7L), anyString())).thenThrow(new DataAccessResourceFailureException("scope query failed"));
        assertThrows(DataAccessResourceFailureException.class, () -> controller.listSessions(request));
        verify(scopes, never()).isDeletePending(anyLong(), anyString());
    }

    @Test
    void cleanupFailureLeavesEntityUndeletedAndASecondDeleteCanFinish() {
        doThrow(new IllegalStateException("workspace cleanup failed")).doNothing()
                .when(workspace).deleteSession(7L, "as_child01");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> controller.deleteSession("as_child01", request));
        assertEquals("workspace cleanup failed", failure.getMessage());
        verify(sessions, never()).delete(7L, "as_child01");

        var response = controller.deleteSession("as_child01", request);
        assertEquals(Boolean.TRUE, response.getBody().getData().get("deleted"));
        verify(sessions, times(2)).prepareDelete(7L, "as_child01");
        verify(workspace, times(2)).deleteSession(7L, "as_child01");
        verify(sessions).delete(7L, "as_child01");
    }

    private static AgentSessionDtos.SessionView row(String sid, String parent) {
        var row = new AgentSessionDtos.SessionView();
        row.setSessionId(sid);
        row.setParentSessionId(parent);
        return row;
    }
}
