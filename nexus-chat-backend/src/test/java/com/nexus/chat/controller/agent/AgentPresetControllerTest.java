package com.nexus.chat.controller.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.dto.agent.AgentSessionDtos.PresetSnapshot;
import com.nexus.chat.exception.agent.AgentExceptionHandler;
import com.nexus.chat.model.CompanionRole;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.CompanionRoleRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.security.JwtTokenProvider;
import com.nexus.chat.service.agent.AgentGatewayService;
import com.nexus.chat.service.agent.AgentRunService;
import com.nexus.chat.service.agent.AgentSessionService;
import com.nexus.chat.service.agent.AgentWorkspaceService;
import com.nexus.chat.service.agent.memory.AgentMemoryService;
import com.nexus.chat.service.agent.scope.AgentScopeResources;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real controller + real session service and DTO conversion, with owner repositories isolated. */
class AgentPresetControllerTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final AgentSessionRepository repository = mock(AgentSessionRepository.class);
    private final CompanionRoleRepository roles = mock(CompanionRoleRepository.class);
    private final AgentMemoryService memory = mock(AgentMemoryService.class);
    private final AgentGatewayService gateway = mock(AgentGatewayService.class);
    private final AgentRunService runs = mock(AgentRunService.class);
    private final AgentWorkspaceService workspace = mock(AgentWorkspaceService.class);
    private final AgentScopeService scopes = mock(AgentScopeService.class);
    private final ChatMemberRepository members = mock(ChatMemberRepository.class);
    private final Map<String, AgentSession> rows = new LinkedHashMap<>();
    private CompanionRole role;
    private AgentController controller;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        var sessions = new AgentSessionService(repository, memory);
        ReflectionTestUtils.setField(sessions, "presetRoleRepository", roles);
        ReflectionTestUtils.setField(sessions, "presetEntityManager", mock(EntityManager.class));
        ReflectionTestUtils.setField(sessions, "scopeService", scopes);
        var jwt = mock(JwtTokenProvider.class);
        when(jwt.getUserIdFromToken("owner-token")).thenReturn(7L);
        controller = new AgentController(gateway, jwt, members,
                mock(MessageRepository.class), memory, sessions, runs, workspace);
        var resources = mock(AgentScopeResources.class);
        ReflectionTestUtils.setField(controller, "scopeService", scopes);
        ReflectionTestUtils.setField(controller, "scopeResources", resources);
        var selection = new ScopeDtos.Selection(List.of(), ScopeDtos.TimeRange.unbounded());
        when(resources.selectionForChat(7L, null)).thenReturn(selection);
        when(scopes.checkedSelection(eq(7L), any())).thenAnswer(i -> i.getArgument(1));
        when(scopes.create(eq(7L), anyString(), any())).thenReturn(new ScopeDtos.Binding(1L, 1L, selection));
        when(scopes.initializeSessionBinding(eq(7L), anyString(), any())).thenAnswer(i -> {
            rows.get(i.getArgument(1)).initializeScopeContractV1();
            return new ScopeDtos.Binding(1L, 1L, i.getArgument(2));
        });
        when(scopes.get(eq(7L), anyString())).thenReturn(new ScopeDtos.Binding(1L, 1L, selection));
        when(repository.save(any())).thenAnswer(i -> {
            AgentSession row = i.getArgument(0); if (row.getId() == null) row.setId((long) rows.size() + 1);
            rows.put(row.getSessionId(), row); return row;
        });
        when(repository.findBySessionId(anyString())).thenAnswer(i -> Optional.ofNullable(rows.get(i.getArgument(0))));
        when(repository.findByUserIdOrderByUpdatedAtDesc(7L)).thenAnswer(i -> rows.values().stream().filter(r -> r.getUserId().equals(7L)).toList());
        role = new CompanionRole(); role.setId(41L); role.setUserId(7L); role.setVersion(0L);
        role.setActive(true); role.setName("写作助手"); role.setTraits("严谨"); role.setTone(null); role.setBackground("虚构角色背景");
        when(roles.findByIdAndUserId(41L, 7L)).thenReturn(Optional.of(role));
        when(roles.findByUserIdOrderByIdAsc(7L)).thenReturn(List.of(role));
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new AgentExceptionHandler()).build();
    }

    private String createBody() {
        return "{\"entryMode\":\"ASSISTANT_CHAT\",\"title\":\"history\",\"presetId\":41,\"expectedPresetVersion\":0}";
    }

    @Test
    void catalogAndCreateUseJwtOwnerAndReturnTheSameSixFieldSnapshotAsHistory() throws Exception {
        mvc.perform(get("/api/agent/presets").param("userId", "8").header("Authorization", "Bearer owner-token"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].id").value(41))
                .andExpect(jsonPath("$.data[0].version").value(0));
        verify(roles).findByUserIdOrderByIdAsc(7L);
        var created = mvc.perform(post("/api/agent/sessions").header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON).content(createBody()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.ownerUserId").value(7)).andReturn();
        var data = mapper.readTree(created.getResponse().getContentAsByteArray()).get("data");
        String sid = data.get("sessionId").textValue();
        assertEquals(1, rows.get(sid).getScopeContractVersion());
        assertFalse(data.has("scopeContractVersion"), "lifecycle facts are not client-overridable flags");
        var expected = mapper.readTree(new PresetSnapshot(41L, 0L, "写作助手", "严谨", null, "虚构角色背景").toJson());
        assertEquals(expected, data.get("presetSnapshot"));
        assertTrue(data.get("boundChatId").isNull());
        var targets = data.at("/scope/selection/targets");
        assertTrue(targets.isArray());
        assertEquals(0, targets.size());
        role.setName("later"); role.setVersion(1L); role.setActive(false);
        when(roles.findByIdAndUserId(41L, 7L)).thenReturn(Optional.empty());
        clearInvocations(roles);
        var history = mvc.perform(get("/api/agent/sessions/" + sid).header("Authorization", "Bearer owner-token"))
                .andExpect(status().isOk()).andReturn();
        assertEquals(expected, mapper.readTree(history.getResponse().getContentAsByteArray()).at("/data/presetSnapshot"));
        var listed = mvc.perform(get("/api/agent/sessions").header("Authorization", "Bearer owner-token"))
                .andExpect(status().isOk()).andReturn();
        assertEquals(expected, mapper.readTree(listed.getResponse().getContentAsByteArray()).at("/data/0/presetSnapshot"));
        verifyNoInteractions(roles, gateway, runs, workspace, memory);
        verify(scopes, never()).authorize(anyLong(), anyString(), anyString(), any(), anyBoolean(), any(), any(), anyBoolean());
    }

    @Test
    void rejectsForeignDisabledMissingVersionAndConflictWithoutSaving() throws Exception {
        when(roles.findByIdAndUserId(41L, 7L)).thenReturn(Optional.empty());
        mvc.perform(post("/api/agent/sessions").header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON).content(createBody()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("AGENT_AUTHZ_40301"));
        when(roles.findByIdAndUserId(41L, 7L)).thenReturn(Optional.of(role)); role.setActive(false);
        mvc.perform(post("/api/agent/sessions").header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON).content(createBody())).andExpect(status().isBadRequest());
        role.setActive(true); role.setVersion(1L);
        mvc.perform(post("/api/agent/sessions").header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON).content(createBody())).andExpect(status().isConflict());
        mvc.perform(post("/api/agent/sessions").header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"entryMode\":\"ASSISTANT_CHAT\",\"title\":\"x\",\"presetId\":41}"))
                .andExpect(status().isBadRequest());
        verify(repository, never()).save(any());
        verifyNoInteractions(gateway, runs, workspace, memory);
    }

    @Test
    void rejectsClientSnapshotAndNonIntegralIdentityAtHttpDeserializationBoundary() throws Exception {
        for (String extra : List.of("\"presetSnapshot\":{}", "\"presetSnapshot\":null", "\"presetSnapshotJson\":\"{}\"", "\"sessionPresetSnapshot\":{}")) {
            mvc.perform(post("/api/agent/sessions").header("Authorization", "Bearer owner-token")
                            .contentType(MediaType.APPLICATION_JSON).content(createBody().replaceFirst("\\}", "," + extra + "}")))
                    .andExpect(status().isBadRequest());
            mvc.perform(post("/api/agent/sessions/as_owned/chat").header("Authorization", "Bearer owner-token")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"operationType\":\"ASSISTANT_CHAT\",\"input\":\"x\"," + extra + "}"))
                    .andExpect(status().isBadRequest());
            assertThrows(com.fasterxml.jackson.databind.JsonMappingException.class, () -> mapper.readValue(
                    "{" + extra + "}", AgentSessionAndChatDtos.ResumeRequest.class));
        }
        for (String invalid : List.of("\"41\"", "41.0", "true", "0", "9223372036854775808")) {
            mvc.perform(post("/api/agent/sessions").header("Authorization", "Bearer owner-token")
                            .contentType(MediaType.APPLICATION_JSON).content(createBody().replace("\"presetId\":41", "\"presetId\":" + invalid)))
                    .andExpect(status().isBadRequest());
        }
        for (String invalid : List.of("\"0\"", "0.0", "false", "-1")) {
            assertThrows(com.fasterxml.jackson.databind.JsonMappingException.class, () -> mapper.readValue(
                    createBody().replace("\"expectedPresetVersion\":0", "\"expectedPresetVersion\":" + invalid),
                    AgentSessionAndChatDtos.CreateSessionRequest.class));
        }
        verifyNoInteractions(roles, gateway, runs, workspace, memory);
        verify(repository, never()).save(any());
    }

    private static final String RPC_SESSION = "as_rpc_protocol";
    private static final String RPC_RUN = "run_new03_001";
    private static String chatBody() {
        return "{\"operationType\":\"ASSISTANT_CHAT\",\"input\":\"rpc question\",\"runId\":\"run_new03_001\","
                + "\"scopeConfirmed\":true,\"expectedBindingVersion\":1}";
    }

    private MockMvc chatMvc(AgentGatewayService selectedGateway, boolean withPreset) {
        var row = new AgentSession(); row.setUserId(7L); row.setSessionId(RPC_SESSION); row.setTitle("fixture");
        if (withPreset) row.bindPresetSnapshotJson(new PresetSnapshot(41L, 0L, "写作助手", "严谨", null, "虚构角色背景").toJson());
        row.setId(1L); row.initializeScopeContractV1(); rows.put(RPC_SESSION, row);
        var selected = new ScopeDtos.Selection(List.of(), ScopeDtos.TimeRange.unbounded());
        var authorized = com.nexus.chat.agent.AgentScopeWireFixture.scope(7L, RPC_SESSION, RPC_RUN);
        when(scopes.authorize(7L, RPC_SESSION, RPC_RUN, selected, true, 1L, null, false)).thenReturn(authorized);
        when(scopes.validate(7L, RPC_SESSION, RPC_RUN, authorized)).thenReturn(authorized);
        var sessions = (AgentSessionService) ReflectionTestUtils.getField(controller, "agentSessionService");
        var jwt = (JwtTokenProvider) ReflectionTestUtils.getField(controller, "jwtTokenProvider");
        var rpcController = new AgentController(selectedGateway, jwt, members, mock(MessageRepository.class), memory, sessions, runs, workspace);
        ReflectionTestUtils.setField(rpcController, "scopeService", scopes);
        return MockMvcBuilders.standaloneSetup(rpcController).setControllerAdvice(new AgentExceptionHandler()).build();
    }

    private record Rpc(MockMvc mvc, MockRestServiceServer server) {}
    private Rpc realRpc(String response, boolean withPreset) {
        var providers = mock(com.nexus.chat.service.agent.AgentProviderService.class);
        when(providers.resolveForRequest(7L, null)).thenReturn(Optional.of(new com.nexus.chat.service.agent.AgentProviderService.ResolvedProvider(
                91L, "ollama", "fixture", "http://model.invalid", "fixture-model", null)));
        var transport = new RestTemplate(); var server = MockRestServiceServer.bindTo(transport).build();
        var actual = new AgentGatewayService(mapper, new RestTemplateBuilder(), providers);
        ReflectionTestUtils.setField(actual, "sessionService", ReflectionTestUtils.getField(controller, "agentSessionService"));
        ReflectionTestUtils.setField(actual, "restTemplate", transport);
        ReflectionTestUtils.setField(actual, "pythonBaseUrl", "http://python.invalid");
        ReflectionTestUtils.setField(actual, "signingSecret", "new03-protocol-synthetic-signing");
        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("http://python.invalid/v1/agent/invoke"))
                .andExpect(request -> {
                    try {
                        var wire = mapper.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                        assertEquals(7L, wire.at("/actor/userId").longValue()); assertEquals(RPC_SESSION, wire.at("/session/sessionId").textValue());
                        assertEquals(withPreset, wire.get("session").has("presetSnapshot"));
                        if (withPreset) assertEquals(6, wire.at("/session/presetSnapshot").size());
                    } catch (Exception failure) { throw new AssertionError(failure); }
                }).andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(response, MediaType.APPLICATION_JSON));
        return new Rpc(chatMvc(actual, withPreset), server);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{}", "{\"result\":null}", "{\"result\":[]}", "{\"result\":{}}",
            "{\"result\":{\"answer\":\"\"}}", "{\"result\":{\"answer\":null,\"finishReason\":\"stop\"}}"})
    void realOwnedPresetRpcBadTwoXxIs502AtControllerNotAnEmptySuccessfulStop(String response) throws Exception {
        var rpc = realRpc(response, true);
        var returned = rpc.mvc().perform(post("/api/agent/sessions/" + RPC_SESSION + "/chat").header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON).content(chatBody()))
                .andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("AGENT_MODEL_50202")).andReturn();
        assertFalse("stop".equals(mapper.readTree(returned.getResponse().getContentAsByteArray()).at("/data/finishReason").asText()));
        rpc.server().verify(); verifyNoInteractions(roles);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "{\"result\":{}}", "{\"presetSnapshot\":null}"})
    void controllerAlsoRejectsBadPresetProtocolWhenAGatewayAdapterReturnsItDirectly(String response) throws Exception {
        Map<String, Object> returned = mapper.readValue(response, Map.class);
        when(gateway.invokeNonStream(eq(7L), nullable(String.class), anyString(), eq(RPC_SESSION), any())).thenReturn(returned);
        chatMvc(gateway, true).perform(post("/api/agent/sessions/" + RPC_SESSION + "/chat").header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON).content(chatBody()))
                .andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("AGENT_MODEL_50202"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "complete answer"})
    void realPresetRpcCompleteResultPreservesExplicitStopAndLegalEmptyAnswer(String answer) throws Exception {
        var rpc = realRpc(mapper.writeValueAsString(Map.of("result", Map.of("answer", answer, "finishReason", "stop"))), true);
        rpc.mvc().perform(post("/api/agent/sessions/" + RPC_SESSION + "/chat").header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON).content(chatBody()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.answer").value(answer)).andExpect(jsonPath("$.data.finishReason").value("stop"));
        rpc.server().verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{}", "{\"presetSnapshot\":{\"presetId\":999}}"})
    void realLegacyRpcRetainsDefaultsAndUntrustedRootMetadataCannotSelectPresetMode(String response) throws Exception {
        var rpc = realRpc(response, false);
        rpc.mvc().perform(post("/api/agent/sessions/" + RPC_SESSION + "/chat").header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON).content(chatBody()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.answer").value("")).andExpect(jsonPath("$.data.finishReason").value("stop"));
        rpc.server().verify(); assertNull(rows.get(RPC_SESSION).getPresetSnapshotJson());
    }

    @Test
    void onlyTrueNullContractWithoutPresetCanDisplayALiterallyMissingBinding() throws Exception {
        var old = new AgentSession(); old.setUserId(7L); old.setSessionId("as_old"); rows.put("as_old", old);
        when(scopes.get(7L, "as_old")).thenThrow(new AgentScopeService.MissingScopeBindingException());
        mvc.perform(get("/api/agent/sessions").header("Authorization", "Bearer owner-token"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].scope").isEmpty());
        mvc.perform(get("/api/agent/sessions/as_old").header("Authorization", "Bearer owner-token"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.scope").isEmpty());
        old.initializeScopeContractV1();
        mvc.perform(get("/api/agent/sessions").header("Authorization", "Bearer owner-token")).andExpect(status().isForbidden());
        mvc.perform(get("/api/agent/sessions/as_old").header("Authorization", "Bearer owner-token")).andExpect(status().isForbidden());
        assertNull(old.getPresetSnapshotJson());
        assertEquals(1, old.getScopeContractVersion(), "failed reads never clear the entered-protocol fact");
        verifyNoInteractions(roles, gateway, runs, workspace, memory);
    }

    @Test
    void presetMissingBindingRefusesWithOrWithoutProtocolMarker() throws Exception {
        var preset = new AgentSession(); preset.setUserId(7L); preset.setSessionId("as_unbound_preset");
        preset.bindPresetSnapshotJson(new PresetSnapshot(41L, 0L, "frozen", null, null, null).toJson());
        rows.put(preset.getSessionId(), preset);
        when(scopes.get(7L, preset.getSessionId())).thenThrow(new AgentScopeService.MissingScopeBindingException());
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(get("/api/agent/sessions").header("Authorization", "Bearer owner-token")).andExpect(status().isForbidden());
            mvc.perform(get("/api/agent/sessions/" + preset.getSessionId()).header("Authorization", "Bearer owner-token"))
                    .andExpect(status().isForbidden());
            if (attempt == 0) preset.initializeScopeContractV1();
        }
        verifyNoInteractions(roles, gateway, runs, workspace, memory);
    }

    @Test
    void nullContractDoesNotSwallowPermissionConflictOrSystemFailure() throws Exception {
        var old = new AgentSession(); old.setUserId(7L); old.setSessionId("as_old"); rows.put("as_old", old);
        for (var failure : List.of(
                new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN, "not owned"),
                new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "binding conflict"),
                new IllegalStateException("synthetic storage failure"))) {
            // Re-stubbing a throwing mock with when() invokes the previous exception.
            doThrow(failure).when(scopes).get(7L, "as_old");
            var http = new org.springframework.mock.web.MockHttpServletRequest(); http.addHeader("Authorization", "Bearer owner-token");
            assertSame(failure, assertThrows(RuntimeException.class, () -> controller.listSessions(http)));
            assertSame(failure, assertThrows(RuntimeException.class, () -> controller.getSession("as_old", http)));
        }
        assertNull(old.getScopeContractVersion());
    }

    @Test
    void syncCreationAlsoRecordsV1WithoutGrantingTheSourceChat() throws Exception {
        // The source is owned, but sync still initializes an EMPTY binding inside the service transaction.
        when(members.existsByChatIdAndUserId(101L, 7L)).thenReturn(true);
        when(workspace.findSessionBySourceKey(7L, "fixture:sync")).thenReturn(Optional.empty());
        var result = mvc.perform(post("/api/agent/sessions/sync").header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chatId\":101,\"sourceKey\":\"fixture:sync\",\"title\":\"sync\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.reused").value(false)).andReturn();
        var data = mapper.readTree(result.getResponse().getContentAsByteArray()).get("data");
        assertEquals(1, rows.get(data.get("sessionId").textValue()).getScopeContractVersion());
        assertEquals(0, data.at("/scope/selection/targets").size());
        assertTrue(data.get("boundChatId").isNull());
        verify(scopes, never()).authorize(anyLong(), anyString(), anyString(), any(), anyBoolean(), any(), any(), anyBoolean());
        verifyNoInteractions(roles, gateway, runs, memory);
    }

    @Test
    void legacyCreateOmitsSnapshotAndCannotExposeAnotherOwnersHistory() throws Exception {
        var response = mvc.perform(post("/api/agent/sessions").header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"entryMode\":\"ASSISTANT_CHAT\",\"title\":\"legacy\"}"))
                .andExpect(status().isOk()).andReturn();
        assertFalse(mapper.readTree(response.getResponse().getContentAsByteArray()).get("data").has("presetSnapshot"));
        var foreign = new AgentSession(); foreign.setUserId(8L); foreign.setSessionId("as_foreign"); rows.put("as_foreign", foreign);
        mvc.perform(get("/api/agent/sessions/as_foreign").header("Authorization", "Bearer owner-token"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/agent/presets")).andExpect(status().isUnauthorized());
        verifyNoInteractions(roles, gateway, runs, workspace, memory);
    }
}
