package com.nexus.chat.controller.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.agent.AgentScopeTestDouble;
import com.nexus.chat.dto.agent.AgentEnums;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.security.JwtTokenProvider;
import com.nexus.chat.service.agent.AgentGatewayService;
import com.nexus.chat.service.agent.AgentRunService;
import com.nexus.chat.service.agent.AgentSessionService;
import com.nexus.chat.service.agent.AgentWorkspaceService;
import com.nexus.chat.service.agent.memory.AgentMemoryService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import com.nexus.chat.service.agent.workbench.WorkbenchCandidateService;
import com.nexus.chat.service.agent.workbench.WorkbenchException;
import com.nexus.chat.service.agent.workbench.WorkbenchProfileReader;
import com.nexus.chat.service.agent.workbench.WorkbenchRequestParser;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.MethodArgumentNotValidException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Isolated source-level regression tests for the first workbench backend fix batch
 * (40902 binding conflict, optional chatContext.chatId, roleProfileIds split, legacy DTO preservation).
 * Uses in-memory doubles/mocks; not real MySQL, HTTP servlet, or live model verification.
 */
class WorkbenchFirstFixRegressionTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final WorkbenchRequestParser parser = new WorkbenchRequestParser(mapper, new WorkbenchProfileReader(jdbc), validator);

    private final AgentGatewayService gateway = mock(AgentGatewayService.class);
    private final JwtTokenProvider jwt = mock(JwtTokenProvider.class);
    private final AgentSessionService sessions = mock(AgentSessionService.class);
    private final AgentRunService runs = mock(AgentRunService.class);
    private final AgentMemoryService memory = mock(AgentMemoryService.class);
    private final AgentWorkspaceService workspace = mock(AgentWorkspaceService.class);
    private final WorkbenchCandidateService candidates = mock(WorkbenchCandidateService.class);
    private final MockHttpServletRequest httpRequest = new MockHttpServletRequest();

    private AgentScopeTestDouble scopes;
    private AgentController controller;

    @BeforeEach
    void setup() {
        httpRequest.addHeader("Authorization", "Bearer test-token");
        when(jwt.getUserIdFromToken("test-token")).thenReturn(7L);
        when(jwt.getUsernameFromToken("test-token")).thenReturn("alice");
        when(jdbc.queryForList(anyString(), eq(11L), eq(7L))).thenReturn(List.of(Map.of("id", 11L)));
        when(jdbc.queryForList(anyString(), eq(99L), eq(7L))).thenReturn(List.of());

        scopes = new AgentScopeTestDouble();
        scopes.service().create(7L, "as_wb", new ScopeDtos.Selection(
                List.of(new ScopeDtos.Target("contact", 9L)), ScopeDtos.TimeRange.unbounded()));

        controller = new AgentController(gateway, jwt, mock(ChatMemberRepository.class),
                mock(MessageRepository.class), memory, sessions, runs, workspace);
        ReflectionTestUtils.setField(controller, "scopeService", scopes.service());
        ReflectionTestUtils.setField(controller, "workbenchParser", parser);
        ReflectionTestUtils.setField(controller, "workbenchCandidates", candidates);
    }

    private ObjectNode validWorkbenchRoot() throws Exception {
        return (ObjectNode) mapper.readTree("""
                {
                  "operationType": "ASSISTANT_CHAT",
                  "input": "Summarize recent messages",
                  "scopeConfirmed": true,
                  "expectedBindingVersion": 1,
                  "scopeSelection": {
                    "targets": [{"type": "contact", "id": 9}],
                    "timeRange": {
                      "fromInclusive": "2026-12-01T00:00:00Z",
                      "toExclusive": "2026-12-02T00:00:00Z",
                      "timeZone": "Asia/Shanghai"
                    }
                  },
                  "workbench": {
                    "version": 2,
                    "executionMode": "single",
                    "goals": ["summary"],
                    "historyMode": "day7",
                    "mediaPolicy": "metadata_only",
                    "roleProfileIds": [11]
                  }
                }
                """);
    }

    @Test
    void workbenchAndLegacyAuthorizeTurnBothThrowAgentScope40902OnBindingConflict() throws Exception {
        ObjectNode wbMismatch = validWorkbenchRoot();
        wbMismatch.put("expectedBindingVersion", 99L);
        AgentException wbEx = assertThrows(AgentException.class,
                () -> controller.chatStreamRaw("as_wb", wbMismatch, null, httpRequest, new MockHttpServletResponse()));
        assertEquals(AgentErrorCode.AGENT_SCOPE_40902, wbEx.getCode());
        assertEquals("Binding version conflict", wbEx.getMessage());

        ObjectNode wbNullVersion = validWorkbenchRoot();
        wbNullVersion.putNull("expectedBindingVersion");
        AgentException wbNullEx = assertThrows(AgentException.class,
                () -> controller.chatStreamRaw("as_wb", wbNullVersion, null, httpRequest, new MockHttpServletResponse()));
        assertEquals(AgentErrorCode.AGENT_SCOPE_40902, wbNullEx.getCode());

        AgentSessionAndChatDtos.SessionChatRequest legacy = new AgentSessionAndChatDtos.SessionChatRequest();
        legacy.setOperationType(AgentEnums.OperationType.ASSISTANT_CHAT);
        legacy.setInput("Legacy question");
        legacy.setScopeConfirmed(true);
        legacy.setExpectedBindingVersion(99L);
        AgentException legacyChatEx = assertThrows(AgentException.class,
                () -> controller.chat("as_wb", legacy, httpRequest));
        assertEquals(AgentErrorCode.AGENT_SCOPE_40902, legacyChatEx.getCode());
        assertEquals("Binding version conflict", legacyChatEx.getMessage());

        AgentException legacyStreamEx = assertThrows(AgentException.class,
                () -> controller.chatStream("as_wb", legacy, null, httpRequest, new MockHttpServletResponse()));
        assertEquals(AgentErrorCode.AGENT_SCOPE_40902, legacyStreamEx.getCode());

        verifyNoInteractions(gateway);
        verify(runs, never()).beginWriter(anyLong(), anyString(), anyString(), any());
        verify(runs, never()).beginWorkbenchWriter(anyLong(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void parserAllowsEmptyAndNullChatContextChatIdWhileRejectingBadTypesAndNonObject() throws Exception {
        ObjectNode emptyCtx = validWorkbenchRoot();
        emptyCtx.set("chatContext", mapper.createObjectNode());
        var parsedEmpty = parser.parse(emptyCtx, 7L);
        assertNotNull(parsedEmpty.workbench());
        assertNotNull(parsedEmpty.request().getChatContext());
        assertNull(parsedEmpty.request().getChatContext().getChatId());

        ObjectNode nullChatId = validWorkbenchRoot();
        nullChatId.set("chatContext", mapper.createObjectNode().putNull("chatId"));
        var parsedNull = parser.parse(nullChatId, 7L);
        assertNotNull(parsedNull.request().getChatContext());
        assertNull(parsedNull.request().getChatContext().getChatId());

        ObjectNode badChatId = validWorkbenchRoot();
        badChatId.set("chatContext", mapper.createObjectNode().put("chatId", "not-a-number"));
        WorkbenchException badTypeEx = assertThrows(WorkbenchException.class, () -> parser.parse(badChatId, 7L));
        assertEquals(AgentErrorCode.AGENT_WORKBENCH_40003, badTypeEx.getCode());
        assertEquals("bad_targets", badTypeEx.reason());

        ObjectNode nonObjectCtx = validWorkbenchRoot();
        nonObjectCtx.put("chatContext", "invalid");
        WorkbenchException nonObjEx = assertThrows(WorkbenchException.class, () -> parser.parse(nonObjectCtx, 7L));
        assertEquals(AgentErrorCode.AGENT_WORKBENCH_40003, nonObjEx.getCode());
        assertEquals("not_object", nonObjEx.reason());
    }

    @Test
    void roleProfileIdsSeparatesShapeErrors40003FromUnavailableProfiles40406() throws Exception {
        ObjectNode badShape = validWorkbenchRoot();
        ((ObjectNode) badShape.get("workbench")).putArray("roleProfileIds").add(0);
        WorkbenchException shapeEx = assertThrows(WorkbenchException.class, () -> parser.parse(badShape, 7L));
        assertEquals(AgentErrorCode.AGENT_WORKBENCH_40003, shapeEx.getCode());
        assertEquals("bad_role_profile", shapeEx.reason());

        ObjectNode unavailable = validWorkbenchRoot();
        ((ObjectNode) unavailable.get("workbench")).putArray("roleProfileIds").add(99L);
        WorkbenchException missingEx = assertThrows(WorkbenchException.class, () -> parser.parse(unavailable, 7L));
        assertEquals(AgentErrorCode.AGENT_ROLE_40406, missingEx.getCode());
        assertEquals("profile_not_found", missingEx.reason());
    }

    @Test
    void oldDtoLegacyValidationAndScopeCandidates40001RemainPreserved() throws Exception {
        ObjectNode legacyBlankInput = (ObjectNode) mapper.readTree("""
                {"operationType": "ASSISTANT_CHAT", "input": "   "}
                """);
        assertThrows(MethodArgumentNotValidException.class,
                () -> controller.chatStreamRaw("as_wb", legacyBlankInput, null, httpRequest, new MockHttpServletResponse()));

        ObjectNode legacyBadEnum = (ObjectNode) mapper.readTree("""
                {"operationType": "NO_SUCH_OP", "input": "hello"}
                """);
        assertThrows(HttpMessageNotReadableException.class, () -> parser.parse(legacyBadEnum, 7L));

        ObjectNode wbBlankInput = validWorkbenchRoot();
        wbBlankInput.put("input", " ");
        assertThrows(MethodArgumentNotValidException.class,
                () -> controller.chatStreamRaw("as_wb", wbBlankInput, null, httpRequest, new MockHttpServletResponse()));

        WorkbenchException candidateEx = assertThrows(WorkbenchException.class,
                () -> controller.scopeCandidates("", "all", "abc", null, httpRequest));
        assertEquals(AgentErrorCode.AGENT_PARAM_40001, candidateEx.getCode());
        assertEquals("bad_targets", candidateEx.reason());
        assertFalse(candidateEx.retryable());
    }
}
