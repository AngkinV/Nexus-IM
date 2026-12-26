package com.nexus.chat.service.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.controller.agent.AgentController;
import com.nexus.chat.dto.agent.AgentEnums;
import com.nexus.chat.dto.agent.AgentSessionDtos.PresetSnapshot;
import com.nexus.chat.model.agent.AgentSession;
import java.util.Optional;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos.ResumeRequest;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos.SessionChatRequest;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.security.JwtTokenProvider;
import com.nexus.chat.service.agent.memory.AgentMemoryService;
import jakarta.validation.Validation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class AgentWorkbenchGatewayTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final AgentProviderService providers = mock(AgentProviderService.class);
    private final RestTemplate transport = new RestTemplate();
    private final MockRestServiceServer python = MockRestServiceServer.bindTo(transport).build();
    private final AgentGatewayService gateway = new AgentGatewayService(mapper, new RestTemplateBuilder(), providers);
    private final AgentWorkbenchTestStore owned = new AgentWorkbenchTestStore();

    AgentWorkbenchGatewayTest() {
        ReflectionTestUtils.setField(gateway, "sessionService", new AgentSessionService(owned.sessions, mock(AgentMemoryService.class)));
        ReflectionTestUtils.setField(gateway, "restTemplate", transport);
        ReflectionTestUtils.setField(gateway, "pythonBaseUrl", "http://python");
        ReflectionTestUtils.setField(gateway, "signingSecret", "test-key");
    }

    private SessionChatRequest presetRegressionRequest(String sid) {
        var request = new SessionChatRequest(); request.setOperationType(AgentEnums.OperationType.ASSISTANT_CHAT);
        request.setInput("hello"); request.setRunId("run_preset_reg01");
        com.nexus.chat.agent.AgentScopeWireFixture.bind(request, 7L, sid);
        return request;
    }

    @Test
    void ownedLegacyNullComesFromSuccessfulSessionReadAndKeepsOriginalWireShape() {
        python.expect(requestTo("http://python/v1/agent/invoke")).andExpect(r -> {
            var body = mapper.readTree(((MockClientHttpRequest) r).getBodyAsBytes());
            assertFalse(body.get("session").has("presetSnapshot"));
            assertEquals("as_test", body.at("/session/sessionId").textValue());
        }).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        gateway.invokeNonStream(7L, "alice", "trace", "as_test", presetRegressionRequest("as_test"));
        verify(owned.sessions).findBySessionId("as_test"); python.verify();
    }

    @Test
    void ownedPresetFixtureUsesRealSessionServiceAndSendsCompleteSnapshot() {
        var snapshot = new PresetSnapshot(41L, 0L, "fixture role", "careful", null, "fictional background");
        var row = new AgentSession(); row.setUserId(7L); row.setSessionId("as_test");
        row.bindPresetSnapshotJson(snapshot.toJson()); row.setId(1L);
        when(owned.sessions.findBySessionId("as_test")).thenReturn(Optional.of(row));
        when(providers.resolveForRequest(7L, null)).thenReturn(Optional.of(new AgentProviderService.ResolvedProvider(
                91L, "ollama", "fixture", "http://model.invalid", "fixture-model", null)));
        python.expect(requestTo("http://python/v1/agent/invoke")).andExpect(r -> {
            var body = mapper.readTree(((MockClientHttpRequest) r).getBodyAsBytes());
            assertEquals(mapper.readTree(snapshot.toJson()), body.at("/session/presetSnapshot"));
            assertEquals(6, body.at("/session/presetSnapshot").size());
            assertTrue(body.at("/session/presetSnapshot/tone").isNull());
        }).andRespond(withSuccess("{\"result\":{\"answer\":\"ok\",\"finishReason\":\"stop\"}}", MediaType.APPLICATION_JSON));
        gateway.invokeNonStream(7L, "alice", "trace", "as_test", presetRegressionRequest("as_test"));
        verify(owned.sessions).findBySessionId("as_test"); python.verify();
    }

    @Test
    void foreignAndMissingSessionAreNotNullPresetLegacyCases() {
        assertEquals(AgentErrorCode.AGENT_AUTHZ_40301, assertThrows(AgentException.class,
                () -> gateway.invokeNonStream(7L, "alice", "trace", "as_foreign", presetRegressionRequest("as_foreign"))).getCode());
        assertEquals(AgentErrorCode.AGENT_SESSION_40401, assertThrows(AgentException.class,
                () -> gateway.invokeNonStream(7L, "alice", "trace", "as_missing", presetRegressionRequest("as_missing"))).getCode());
        verifyNoInteractions(providers); python.verify();
    }

    @Test
    void storedSessionReadFailureCannotBeConvertedToNullPresetAndRpcSuccess() {
        when(owned.sessions.findBySessionId("as_test")).thenThrow(new IllegalStateException("synthetic storage read failure"));
        assertEquals(AgentErrorCode.AGENT_MODEL_50202, assertThrows(AgentException.class,
                () -> gateway.invokeNonStream(7L, "alice", "trace", "as_test", presetRegressionRequest("as_test"))).getCode());
        verify(owned.sessions).findBySessionId("as_test"); verifyNoInteractions(providers); python.verify();
    }

    @Test
    void corruptStoredPresetIsNotAQuietLegacyFallback() {
        var row = new AgentSession(); row.setUserId(7L); row.setSessionId("as_test"); row.bindPresetSnapshotJson("{}"); row.setId(1L);
        when(owned.sessions.findBySessionId("as_test")).thenReturn(Optional.of(row));
        assertEquals(AgentErrorCode.AGENT_SYS_50001, assertThrows(AgentException.class,
                () -> gateway.invokeNonStream(7L, "alice", "trace", "as_test", presetRegressionRequest("as_test"))).getCode());
        verifyNoInteractions(providers); python.verify();
    }

    /** Serialization-only fixture for the new Mode B contract; not model/DB evidence. */
    private Map<String, Object> oneShotFixture(AgentEnums.OperationType operation, Long target,
                                             List<Long> ids, Map<String, Object> fields) {
        String session = "as_oneshot_fixture", run = "run_modeb_fixture";
        var range = com.nexus.chat.service.agent.scope.ScopeDtos.TimeRange.unbounded();
        var scope = new com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope(1, "fixture_grant", 7L,
                session, run, 1, 1, 1, List.of(5L), List.of(), range,
                com.nexus.chat.service.agent.scope.AgentScopeService.key(7L, session, 1, List.of(5L), List.of(), range));
        Map<String, Object> evidence = new java.util.LinkedHashMap<>();
        evidence.put("operationType", operation.name()); evidence.put("actorUserId", 7L); evidence.put("chatId", 5L);
        evidence.put("sessionId", session); evidence.put("runId", run); evidence.put("scopeKey", scope.scopeKey());
        evidence.put("sessionGeneration", 1L); evidence.put("targetMessageId", target);
        evidence.put("messageIds", ids); evidence.put("successfulCallIds", List.of("read-1"));
        Map<String, Object> result = new java.util.LinkedHashMap<>(fields);
        result.putIfAbsent("finishReason", "stop"); result.put("readEvidence", evidence);
        result.put("toolCalls", List.of(Map.of("callId", "read-1", "toolName",
                target == null ? "get_recent_messages" : "get_message_by_id", "status", "SUCCESS", "latencyMs", 1)));
        return Map.of("result", result, "scope", scope, "providerId", 19L);
    }

    private AgentProviderService.ResolvedProvider oneShotModelFixture() {
        return new AgentProviderService.ResolvedProvider(19L, "openai", "fixture", "http://fixture-model",
                "business-model", "fixture-model-key");
    }

    private static final String PROVIDER_REVISION_A = "a".repeat(64);
    private static final String PROVIDER_REVISION_B = "b".repeat(64);

    private AgentProviderService.ResolvedProvider oneShotRevisionModelFixture(String revision) {
        var legacy = oneShotModelFixture();
        return new AgentProviderService.ResolvedProvider(legacy.id(), legacy.provider(), legacy.displayName(),
                legacy.baseUrl(), legacy.defaultModel(), legacy.apiKeyPlain(), revision);
    }

    private Map<String, Object> oneShotRevisionFixture(AgentEnums.OperationType operation, Long target,
                                                    List<Long> ids, Map<String, Object> fields, String revision) {
        var receipt = new java.util.LinkedHashMap<>(oneShotFixture(operation, target, ids, fields));
        receipt.put("providerRevision", revision);
        return receipt;
    }

    @Test
    void publicRequestValidatesBoundsAndNeverBindsExtractedContent() throws Exception {
        var request = mapper.readValue("""
                {"operationType":"ASSISTANT_CHAT","input":"hello","runId":"bad/","retryOfRunId":"short",
                 "attachmentIds":["att_test_1","att_test_2","att_test_3","att_test_4","att_test_5"],
                 "resolvedAttachments":[{"content":"forged"}],
                 "options":{"maxIterations":0,"temperature":2.1,"maxOutputTokens":8193}}
                """, SessionChatRequest.class);
        assertFalse(mapper.valueToTree(request).has("resolvedAttachments"));
        assertTrue(request.getResolvedAttachments() == null || request.getResolvedAttachments().isEmpty());
        try (var validators = Validation.buildDefaultValidatorFactory()) {
            var violations = validators.getValidator().validate(request);
            assertEquals(Set.of("runId", "retryOfRunId", "attachmentIds", "options.maxIterations", "options.temperature"),
                    violations.stream().map(v -> v.getPropertyPath().toString()).collect(Collectors.toSet()));
            request.setRunId("run_test_001");
            request.setRetryOfRunId(null);
            request.setAttachmentIds(List.of("att_test_1"));
            request.getOptions().setMaxIterations(12);
            request.getOptions().setTemperature(0.0);
            request.getOptions().setMaxOutputTokens(131072);
            assertTrue(validators.getValidator().validate(request).isEmpty());
        }
    }

    @Test
    void invokeCarriesOwnedAttachmentsOptionsAndRetryLineage() throws Exception {
        var request = mapper.readValue("""
                {"operationType":"ASSISTANT_CHAT","input":"hello","runId":"run_new_001","retryOfRunId":"run_old_001",
                 "attachmentIds":["att_test_1"],"options":{"maxIterations":3,"temperature":0,"maxOutputTokens":300,
                 "collaborationEnabled":true,"webSearchEnabled":false}}
                """, SessionChatRequest.class);
        com.nexus.chat.agent.AgentScopeWireFixture.bind(request,7L,"as_test");
        request.setResolvedAttachments(List.of(Map.of("id", "att_test_1", "content", "所有", "fileName", "demo.txt", "sha256", "a".repeat(64))));
        python.expect(requestTo("http://python/v1/agent/invoke")).andExpect(r -> {
            JsonNode body = mapper.readTree(((MockClientHttpRequest) r).getBodyAsBytes());
            assertEquals("run_new_001", body.path("runId").asText());
            assertEquals("run_old_001", body.path("retryOfRunId").asText());
            assertEquals(mapper.valueToTree(request.getResolvedAttachments()), body.at("/input/attachments"));
            assertEquals(mapper.readTree("{\"maxIterations\":3,\"temperature\":0.0,\"maxOutputTokens\":300,\"collaborationEnabled\":true,\"webSearchEnabled\":false}"), body.get("options"));
        }).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        gateway.invokeNonStream(7L, "alice", "trace_001", "as_test", request);
        python.verify();
    }

    @Test
    void linkedKnowledgeUsesDedicatedQueryAndSerializesAuthoritativeResultAtInvokeEntry() throws Exception {
        var knowledge = mock(KnowledgeGatewayService.class);
        ReflectionTestUtils.setField(gateway, "knowledgeGateway", knowledge);
        var request = mapper.readValue("""
                {"operationType":"ASSISTANT_CHAT","input":"contract terms","runId":"run_kb_wire01",
                 "options":{"maxOutputTokens":8192}}
                """, SessionChatRequest.class);
        com.nexus.chat.agent.AgentScopeWireFixture.bind(request, 7L, "as_test");
        request.setLinkedKbId("kb_legal");
        var result = new KnowledgeGatewayService.QueryResponse();
        result.setKbId("kb_legal");
        result.setQuery("contract terms");
        result.setStatus("ready-hits");
        var chunk = new KnowledgeGatewayService.Chunk();
        chunk.setChunkId("chunk_legal");
        chunk.setText("account-owned evidence");
        chunk.setScore(0.91);
        chunk.setMetadata(Map.of("kbId", "kb_legal", "docId", "doc_ready", "userId", 7L));
        result.setChunks(List.of(chunk));
        when(knowledge.query(eq(7L), any())).thenAnswer(inv -> {
            KnowledgeGatewayService.QueryRequest query = inv.getArgument(1);
            assertEquals("kb_legal", query.getKbId());
            assertEquals("contract terms", query.getQuery());
            assertEquals(4, query.getTopK());
            assertNull(query.getEmbeddingCredentialId(), "account credential is resolved by the dedicated gateway");
            return result;
        });
        python.expect(requestTo("http://python/v1/agent/invoke")).andExpect(r -> {
            var body = mapper.readTree(((MockClientHttpRequest) r).getBodyAsBytes());
            assertEquals("kb_legal", body.at("/session/linkedKbId").asText());
            // Compare JSON after the same byte serialization boundary as the HTTP body.
            // valueToTree retains LongNode for metadata.userId; readTree uses IntNode for 7.
            assertEquals(mapper.readTree(mapper.writeValueAsBytes(result)), body.at("/input/knowledgeResult"));
            assertTrue(body.at("/input/knowledgeResult/chunks/0/metadata/userId").isIntegralNumber());
            assertEquals(7L, body.at("/input/knowledgeResult/chunks/0/metadata/userId").longValue());
            assertTrue(body.at("/input/knowledgeResult/chunks/0/score").isFloatingPointNumber());
            assertEquals(0.91, body.at("/input/knowledgeResult/chunks/0/score").doubleValue());
            assertEquals(8192, body.at("/options/maxOutputTokens").asInt());
            assertFalse(body.at("/input/knowledgeResult").has("apiKey"));
        }).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        gateway.invokeNonStream(7L, "alice", "trace_kb", "as_test", request);
        verify(knowledge).query(eq(7L), any());
        python.verify();
    }

    @Test
    void parsesOnlyCompletePublicFramesWithoutChangingOrBufferingTheWire() throws Exception {
        var forwarded = new ByteArrayOutputStream();
        var events = new ArrayList<Map<String, Object>>();
        var stream = new SseRecordingOutputStream(forwarded, (name, data) -> events.add(Map.of("name", name, "data", data)));
        String wire = ": ping\r\nid: 3\r\nevent: delta\r\ndata: {\"text\":\r\ndata: \"你好\"}\r\n\r\n"
                + "event: private\ndata: {}\n\nevent: done\ndata: broken\n\nevent: usage\ndata: []\n\n"
                + "event: usage\ndata: {\"totalTokens\":3}\n\nevent: done\ndata: {\"finishReason\":\"stop\"}\n";
        byte[] bytes = wire.getBytes(StandardCharsets.UTF_8);
        for (byte b : bytes) stream.write(b);
        stream.flush();
        assertArrayEquals(bytes, forwarded.toByteArray());
        assertEquals(List.of(Map.of("name", "delta", "data", Map.of("text", "你好")),
                Map.of("name", "usage", "data", Map.of("totalTokens", 3))), events);
        stream.close();
        assertEquals(2, events.size(), "EOF is not an SSE frame delimiter");
    }

    @Test
    void recordingFailureDoesNotInjectAnErrorOrStopTheBytePipe() throws Exception {
        byte[] bytes = "event: delta\ndata: {\"text\":\"x\"}\n\nevent: done\ndata: {}\n\n".getBytes(StandardCharsets.UTF_8);
        var forwarded = new ByteArrayOutputStream();
        var stream = new SseRecordingOutputStream(forwarded, (name, data) -> { throw new IllegalStateException("private storage detail"); });
        stream.write(bytes, 0, 5);
        stream.flush();
        assertEquals(5, forwarded.size());
        stream.write(bytes, 5, bytes.length - 5);
        stream.flush();
        assertArrayEquals(bytes, forwarded.toByteArray());
    }

    @Test
    void workspaceCallsSignExactUtf8BytesWithoutSendingProviderCredentials() throws Exception {
        expectSigned("/v1/agent/attachments/extract", Map.of("fileName", "附件.pdf", "contentBase64", "AP8="), "{\"content\":\"读\"}");
        expectSigned("/v1/agent/artifacts/patch-preview", Map.of("fileName", "附件.txt", "original", "原", "patch", "差"), "{\"content\":\"新\"}");
        assertEquals("读", gateway.extractAttachment(7L, "附件.pdf", new byte[]{0, (byte) 255}).get("content"));
        assertEquals("新", gateway.previewArtifactPatch(7L, "附件.txt", "原", "差").get("content"));
        python.verify();
        verifyNoInteractions(providers);
    }

    private void expectSigned(String path, Map<String, String> expected, String response) {
        python.expect(requestTo("http://python" + path)).andExpect(method(HttpMethod.POST)).andExpect(r -> {
            byte[] body = ((MockClientHttpRequest) r).getBodyAsBytes();
            assertEquals(mapper.valueToTree(expected), mapper.readTree(body));
            var headers = r.getHeaders();
            assertEquals("7", headers.getFirst("X-Actor-User-Id"));
            assertNull(headers.getFirst("X-Model-Api-Key"));
            try {
                String canonical = headers.getFirst("X-Internal-Timestamp") + "." + headers.getFirst("X-Internal-Nonce") + "."
                        + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec("test-key".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                assertEquals(HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8))), headers.getFirst("X-Internal-Signature"));
            } catch (java.security.GeneralSecurityException e) { throw new AssertionError(e); }
        }).andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
    }

    @Test
    void unavailableExplicitProviderNeverFallsBackToThePythonDefault() {
        var request = new SessionChatRequest();
        request.setOperationType(AgentEnums.OperationType.ASSISTANT_CHAT);
        request.setInput("hello");
        request.setProviderId(19L);
        var failure = assertThrows(AgentException.class, () -> gateway.invokeNonStream(7L, "alice", "trace_001", "as_test", request));
        assertEquals(HttpStatus.FORBIDDEN, failure.getCode().getHttpStatus());
        python.verify();
    }

    @Nested
    class Controller {
        private final AgentGatewayService rpc = mock(AgentGatewayService.class);
        private final AgentRunService runs = mock(AgentRunService.class);
        private final AgentWorkspaceService workspace = mock(AgentWorkspaceService.class);
        private final AgentSessionService sessions = mock(AgentSessionService.class);
        private final AgentMemoryService memory = mock(AgentMemoryService.class);
        private final JwtTokenProvider jwt = mock(JwtTokenProvider.class);
        private final AgentController controller = new AgentController(rpc, jwt, mock(ChatMemberRepository.class), mock(MessageRepository.class), memory, sessions, runs, workspace);
        private final MockHttpServletRequest http = new MockHttpServletRequest();
        private final MockHttpServletResponse response = new MockHttpServletResponse();
        private final SessionChatRequest chat = new SessionChatRequest();

        private final com.nexus.chat.service.agent.scope.AgentScopeService scopes=mock(com.nexus.chat.service.agent.scope.AgentScopeService.class);
        @BeforeEach
        void setUp() {
            ReflectionTestUtils.setField(controller,"scopeService",scopes);
            when(scopes.authorize(anyLong(),anyString(),anyString(),any(),anyBoolean(),any(),any(),anyBoolean()))
                .thenAnswer(i->com.nexus.chat.agent.AgentScopeWireFixture.scope(i.getArgument(0),i.getArgument(1),i.getArgument(2)));
            // The binding version must match what the client confirmed, or the turn is a 409.
            when(scopes.get(anyLong(),anyString()))
                .thenAnswer(i->new com.nexus.chat.service.agent.scope.ScopeDtos.Binding(1L,1L,
                    new com.nexus.chat.service.agent.scope.ScopeDtos.Selection(List.of(),
                        com.nexus.chat.service.agent.scope.ScopeDtos.TimeRange.unbounded())));
            when(scopes.checkedSelection(anyLong(),any()))
                .thenAnswer(i->i.getArgument(1));
            http.addHeader("Authorization", "Bearer token");
            when(jwt.getUserIdFromToken("token")).thenReturn(7L);
            when(jwt.getUsernameFromToken("token")).thenReturn("alice");
            chat.setOperationType(AgentEnums.OperationType.ASSISTANT_CHAT);
            chat.setInput("question");
            // A turn must carry the confirmed selection and the binding version it saw.
            chat.setScopeConfirmed(true);
            chat.setExpectedBindingVersion(1L);
        }

        @Test
        void retryRequiresAnOwnedParentBeforeSendingOrAppendingHistory() {
            chat.setRetryOfRunId("run_foreign");
            assertThrows(AgentException.class, () -> controller.chatStream("as_test", chat, null, http, response));
            assertThrows(AgentException.class, () -> controller.chat("as_test", chat, http));
            verify(runs, never()).beginWriter(anyLong(), anyString(), anyString(), any());
            verifyNoInteractions(rpc, memory);
        }

        @Test
        void registersOneOwnedRetryAndFinishesEvenOnDisconnect() throws Exception {
            chat.setAttachmentIds(List.of("att_test_1"));
            chat.setRetryOfRunId("run_old_001");
            when(runs.list(7L, "as_test")).thenReturn(List.of(Map.of("runId", "run_old_001", "input", "question")));
            var attachments = List.of(Map.<String, Object>of("id", "att_test_1", "fileName", "demo.txt", "content", "真实", "sha256", "a".repeat(64)));
            when(workspace.resolveAttachments(7L, "as_test", chat.getAttachmentIds())).thenReturn(attachments);
            // The handler writes under the lease it was given when the run was registered.
            when(runs.beginWriter(eq(7L), eq("as_test"), anyString(), same(chat))).thenReturn("lease_a");
            doAnswer(inv -> {
                OutputStream out = inv.getArgument(5);
                out.write("event: delta\ndata: {\"text\":\"x\"}\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                assertEquals(attachments, chat.getResolvedAttachments());
                verify(runs).record(7L, "as_test", chat.getRunId(), "lease_a", "delta", Map.of("text", "x"));
                throw new IOException("disconnect");
            }).when(rpc).streamPythonRaw(eq(7L), eq("alice"), anyString(), eq("as_test"), same(chat), any());
            assertThrows(IOException.class, () -> controller.chatStream("as_test", chat, null, http, response));
            assertTrue(chat.getRunId().matches("[A-Za-z0-9_-]{8,64}"));
            assertNotEquals(chat.getRetryOfRunId(), chat.getRunId());
            var order = inOrder(sessions, workspace, runs, rpc);
            order.verify(sessions).mustOwn(7L, "as_test");
            order.verify(workspace).resolveAttachments(7L, "as_test", chat.getAttachmentIds());
            order.verify(runs).beginWriter(7L, "as_test", chat.getRunId(), chat);
            order.verify(rpc).streamPythonRaw(eq(7L), eq("alice"), anyString(), eq("as_test"), same(chat), any());
            order.verify(runs).finish(7L, "as_test", chat.getRunId(), "lease_a");
            verifyNoInteractions(memory);
        }

        @Test
        void resumeReauthorizesOwnedRunUnderItsLeaseAndRejectsLegacyCheckpoint() throws Exception {
            String frame = "event: done\r\ndata: {\"finishReason\":\"stop\"}\r\n\r\n";
            var selection = new ResumeRequest();
            selection.setProviderId(19L); selection.setScopeConfirmed(true); selection.setExpectedBindingVersion(1L);
            var receipt = com.nexus.chat.agent.AgentScopeWireFixture.scope(7L, "as_test", "run_local_01");
            when(runs.list(7L, "as_test")).thenReturn(List.of(Map.of("runId", "run_local_01")));
            when(runs.messageProviderForResume(7L, "as_test", "run_local_01", 19L)).thenReturn(19L);
            when(runs.resumeWriter(eq(7L), eq("as_test"), eq("run_local_01"), anyString(), any()))
                    .thenReturn(new AgentRunService.ResumeLease("lease_b", receipt));
            doAnswer(i -> { ((OutputStream) i.getArgument(7)).write(frame.getBytes(StandardCharsets.UTF_8)); return null; })
                    .when(rpc).resumePythonRaw(eq(7L), eq("alice"), anyString(), eq("as_test"), anyString(), eq(19L), eq(receipt), any());
            controller.resumeStream("as_test", "run_local_01", selection, http, response);
            // The grant is rotated by the run service, inside the resume it accepted — never by the controller first.
            verify(runs).resumeWriter(eq(7L), eq("as_test"), eq("run_local_01"), eq(response.getHeader("X-Trace-Id")), any());
            verify(runs, never()).replaceScope(anyLong(), anyString(), anyString(), any());
            verify(runs).record(7L, "as_test", "run_local_01", "lease_b", "done", Map.of("finishReason", "stop"));
            verify(runs).finish(7L, "as_test", "run_local_01", "lease_b");
            assertThrows(AgentException.class, () -> controller.resumeStream("as_test", "run_legacy01", selection, http, new MockHttpServletResponse()));
            verify(rpc, never()).resumePythonRaw(eq(7L), eq("alice"), anyString(), eq("as_test"), eq("run_legacy01"), any(), any(com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope.class), any());
            verify(runs, never()).resumeWriter(eq(7L), eq("as_test"), eq("run_legacy01"), anyString(), any());
            verify(runs, never()).beginWriter(anyLong(), anyString(), anyString(), any());
        }

        @Test
        void replySuggestProjectionRejectsBWithoutReadingBodyAndLegalAHasGroundedInput() {
            var members=(ChatMemberRepository)ReflectionTestUtils.getField(controller,"chatMemberRepository");
            var messages=(MessageRepository)ReflectionTestUtils.getField(controller,"messageRepository");
            when(members.existsByChatIdAndUserId(5L,7L)).thenReturn(true);
            var request=new com.nexus.chat.dto.agent.AgentModeBDtos.ReplySuggestRequest();request.setTargetMessageId(202L);request.setProviderId(19L);
            var b=mock(MessageRepository.ScopeAttribution.class);when(b.getChatId()).thenReturn(6L);when(b.getCreatedAt()).thenReturn(java.time.LocalDateTime.of(2026,11,20,8,0));
            when(messages.findScopeAttribution(202L)).thenReturn(java.util.Optional.of(b));
            assertThrows(AgentException.class,()->controller.replySuggest(5L,request,http));
            verify(messages,never()).findById(any());verifyNoInteractions(rpc);
            var a=mock(MessageRepository.ScopeAttribution.class);when(a.getChatId()).thenReturn(5L);when(a.getCreatedAt()).thenReturn(java.time.LocalDateTime.of(2026,11,20,8,0));
            when(messages.findScopeAttribution(101L)).thenReturn(java.util.Optional.of(a));request.setTargetMessageId(101L);
            when(rpc.invokeOneShot(eq(7L),eq("alice"),eq(AgentEnums.OperationType.REPLY_SUGGEST),anyString(),eq(5L),eq(19L),isNull(),anyMap()))
                .thenAnswer(i->{String input=i.getArgument(3);Map<?,?> extra=i.getArgument(7);assertTrue(input.contains("get_message_by_id"));assertTrue(input.contains("101"));assertFalse(extra.containsKey("targetMessageContent"));return oneShotFixture(AgentEnums.OperationType.REPLY_SUGGEST,101L,List.of(101L),Map.of("draft","A_ONLY_REPLY"));});
            assertEquals("A_ONLY_REPLY",controller.replySuggest(5L,request,http).getBody().getData().getDraft());
            verify(messages,never()).findById(any());
        }

        @Test
        void summarizeAndTodoExtractValidateInputsAndFailClosedWithoutCoercingNullTodos() {
            var members = (ChatMemberRepository) ReflectionTestUtils.getField(controller, "chatMemberRepository");
            var messages = (MessageRepository) ReflectionTestUtils.getField(controller, "messageRepository");
            when(members.existsByChatIdAndUserId(5L, 7L)).thenReturn(true);
            when(members.findByChatId(5L)).thenReturn(List.of());
            when(messages.countByChatId(5L)).thenReturn(12L);

            var badStyle = new com.nexus.chat.dto.agent.AgentModeBDtos.SummarizeRequest();
            badStyle.setSummaryRangeType(AgentEnums.SummaryRangeType.LAST_N_MESSAGES);
            badStyle.setOutputStyle("MARKDOWN_TABLE");
            assertEquals(AgentErrorCode.AGENT_PARAM_40001,
                    assertThrows(AgentException.class, () -> controller.summarize(5L, badStyle, http)).getCode());

            var badVis = new com.nexus.chat.dto.agent.AgentModeBDtos.SummarizeRequest();
            badVis.setSummaryRangeType(AgentEnums.SummaryRangeType.LAST_N_MESSAGES);
            badVis.setVisibility(AgentEnums.Visibility.PUBLISH_TO_CHAT);
            assertEquals(AgentErrorCode.AGENT_PARAM_40001,
                    assertThrows(AgentException.class, () -> controller.summarize(5L, badVis, http)).getCode());

            var sumReq = new com.nexus.chat.dto.agent.AgentModeBDtos.SummarizeRequest();
            sumReq.setSummaryRangeType(AgentEnums.SummaryRangeType.LAST_N_MESSAGES);
            sumReq.setRangeValue(50);
            sumReq.setProviderId(19L);
            when(rpc.invokeOneShot(eq(7L), eq("alice"), eq(AgentEnums.OperationType.CHAT_SUMMARY), anyString(), eq(5L), eq(19L), isNull(), anyMap()))
                    .thenReturn(Map.of("result", Map.of("finishReason", "error", "answer", "")))
                    .thenReturn(oneShotFixture(AgentEnums.OperationType.CHAT_SUMMARY, null, List.of(11L,12L,13L), Map.of("answer", "- 主题：对齐排期", "usage", Map.of("totalTokens", 42))));
            assertEquals(AgentErrorCode.AGENT_MODEL_50202,
                    assertThrows(AgentException.class, () -> controller.summarize(5L, sumReq, http)).getCode());
            var sumOk = controller.summarize(5L, sumReq, http).getBody().getData();
            assertEquals("- 主题：对齐排期", sumOk.get("summary"));
            assertEquals(3L, sumOk.get("messageCount"));
            verify(messages, never()).countByChatId(5L);

            var todoBadVis = new com.nexus.chat.dto.agent.AgentModeBDtos.TodoExtractRequest();
            todoBadVis.setSummaryRangeType(AgentEnums.SummaryRangeType.LAST_24H);
            todoBadVis.setVisibility(AgentEnums.Visibility.PUBLISH_TO_CHAT);
            assertEquals(AgentErrorCode.AGENT_PARAM_40001,
                    assertThrows(AgentException.class, () -> controller.todoExtract(5L, todoBadVis, http)).getCode());

            var todoReq = new com.nexus.chat.dto.agent.AgentModeBDtos.TodoExtractRequest();
            todoReq.setSummaryRangeType(AgentEnums.SummaryRangeType.LAST_24H);
            todoReq.setProviderId(19L);
            var invalidTodoResult = new java.util.LinkedHashMap<String, Object>();
            invalidTodoResult.put("finishReason", "invalid_output");
            invalidTodoResult.put("outputError", "输出中没有合法的 JSON");
            invalidTodoResult.put("todos", null);
            var nullTodoResult = new java.util.LinkedHashMap<String, Object>();
            nullTodoResult.put("finishReason", "stop");
            nullTodoResult.put("todos", null);
            when(rpc.invokeOneShot(eq(7L), eq("alice"), eq(AgentEnums.OperationType.TODO_EXTRACT), anyString(), eq(5L), eq(19L), isNull(), anyMap()))
                    .thenReturn(Map.of("result", invalidTodoResult))
                    .thenReturn(oneShotFixture(AgentEnums.OperationType.TODO_EXTRACT, null, List.of(11L), nullTodoResult))
                    .thenReturn(oneShotFixture(AgentEnums.OperationType.TODO_EXTRACT, null, List.of(), Map.of("todos", List.of(), "answer", "{\"todos\":[]}", "usage", Map.of("totalTokens", 18))));
            var invEx = assertThrows(AgentException.class, () -> controller.todoExtract(5L, todoReq, http));
            assertEquals(AgentErrorCode.AGENT_MODEL_50202, invEx.getCode());
            assertEquals("invalid_output", invEx.getDetails().get("finishReason"));
            assertEquals(AgentErrorCode.AGENT_MODEL_50202,
                    assertThrows(AgentException.class, () -> controller.todoExtract(5L, todoReq, http)).getCode());
            var emptyOk = controller.todoExtract(5L, todoReq, http).getBody().getData();
            assertEquals(List.of(), emptyOk.get("todos"));
            assertEquals(0L, emptyOk.get("messageCount"));
            verify(messages, never()).countByChatId(5L);
        }

        @Test
        void replySuggestEnforcesPrivateOnlyAndFailClosedDraftValidation() {
            var members = (ChatMemberRepository) ReflectionTestUtils.getField(controller, "chatMemberRepository");
            var messages = (MessageRepository) ReflectionTestUtils.getField(controller, "messageRepository");
            when(members.existsByChatIdAndUserId(5L, 7L)).thenReturn(true);
            var target = mock(MessageRepository.ScopeAttribution.class);
            when(target.getChatId()).thenReturn(5L);
            when(target.getCreatedAt()).thenReturn(java.time.LocalDateTime.of(2026, 11, 20, 8, 0));
            when(messages.findScopeAttribution(101L)).thenReturn(java.util.Optional.of(target));

            var badVis = new com.nexus.chat.dto.agent.AgentModeBDtos.ReplySuggestRequest();
            badVis.setTargetMessageId(101L);
            badVis.setVisibility(AgentEnums.Visibility.PUBLISH_TO_CHAT);
            assertEquals(AgentErrorCode.AGENT_PARAM_40001,
                    assertThrows(AgentException.class, () -> controller.replySuggest(5L, badVis, http)).getCode());
            verifyNoInteractions(rpc);

            var req = new com.nexus.chat.dto.agent.AgentModeBDtos.ReplySuggestRequest();
            req.setTargetMessageId(101L);
            req.setProviderId(19L);
            var badAltResult = new java.util.LinkedHashMap<String, Object>();
            badAltResult.put("finishReason", "stop");
            badAltResult.put("draft", "收到");
            badAltResult.put("alternatives", List.of("好的", 123));
            when(rpc.invokeOneShot(eq(7L), eq("alice"), eq(AgentEnums.OperationType.REPLY_SUGGEST), anyString(), eq(5L), eq(19L), isNull(), anyMap()))
                    .thenReturn(Map.of("result", Map.of("finishReason", "error", "answer", "fallback should not pass")))
                    .thenReturn(Map.of("result", Map.of("finishReason", "timeout")))
                    .thenReturn(oneShotFixture(AgentEnums.OperationType.REPLY_SUGGEST, 101L, List.of(101L), Map.of("draft", "   ", "answer", "fallback")))
                    .thenReturn(oneShotFixture(AgentEnums.OperationType.REPLY_SUGGEST, 101L, List.of(101L), badAltResult))
                    .thenReturn(oneShotFixture(AgentEnums.OperationType.REPLY_SUGGEST, 101L, List.of(101L), Map.of("draft", " 好的，稍后同步。 ", "alternatives", List.of(" 收到，晚点发你。 ", "  "))));

            assertEquals(AgentErrorCode.AGENT_MODEL_50202,
                    assertThrows(AgentException.class, () -> controller.replySuggest(5L, req, http)).getCode());
            assertEquals(AgentErrorCode.AGENT_TIMEOUT_50401,
                    assertThrows(AgentException.class, () -> controller.replySuggest(5L, req, http)).getCode());
            var blankEx = assertThrows(AgentException.class, () -> controller.replySuggest(5L, req, http));
            assertEquals(AgentErrorCode.AGENT_MODEL_50202, blankEx.getCode());
            assertEquals("invalid_output", blankEx.getDetails().get("finishReason"));
            assertEquals(AgentErrorCode.AGENT_MODEL_50202,
                    assertThrows(AgentException.class, () -> controller.replySuggest(5L, req, http)).getCode());

            var ok = controller.replySuggest(5L, req, http).getBody().getData();
            assertEquals("好的，稍后同步。", ok.getDraft());
            assertEquals(List.of("收到，晚点发你。"), ok.getAlternatives());
            assertEquals(19L, ok.getProviderId());
            assertEquals(101L, ok.getTargetMessageId());
            assertEquals(List.of(101L), ok.getReadEvidence().get("messageIds"));
        }

        @Test
        @SuppressWarnings("unchecked")
        void modeBRejectsUnknownWrongActorFailedReadAndWrongTargetEvidence() {
            var members = (ChatMemberRepository) ReflectionTestUtils.getField(controller, "chatMemberRepository");
            var messages = (MessageRepository) ReflectionTestUtils.getField(controller, "messageRepository");
            when(members.existsByChatIdAndUserId(5L, 7L)).thenReturn(true);
            when(members.findByChatId(5L)).thenReturn(List.of());
            var req = new com.nexus.chat.dto.agent.AgentModeBDtos.SummarizeRequest();
            req.setSummaryRangeType(AgentEnums.SummaryRangeType.LAST_N_MESSAGES); req.setProviderId(19L);
            var unknown = new java.util.LinkedHashMap<>(oneShotFixture(AgentEnums.OperationType.CHAT_SUMMARY, null, List.of(11L), Map.of("answer", "claim")));
            ((Map<String, Object>) unknown.get("result")).remove("readEvidence");
            var wrongOwner = oneShotFixture(AgentEnums.OperationType.CHAT_SUMMARY, null, List.of(11L), Map.of("answer", "claim"));
            ((Map<String, Object>) ((Map<?, ?>) wrongOwner.get("result")).get("readEvidence")).put("actorUserId", 8L);
            var failed = oneShotFixture(AgentEnums.OperationType.CHAT_SUMMARY, null, List.of(11L), Map.of("answer", "claim"));
            ((Map<String, Object>) failed.get("result")).put("toolCalls", List.of(Map.of("callId", "read-1", "toolName", "get_recent_messages", "status", "FAILED")));
            when(rpc.invokeOneShot(eq(7L), eq("alice"), eq(AgentEnums.OperationType.CHAT_SUMMARY), anyString(), eq(5L), eq(19L), isNull(), anyMap()))
                    .thenReturn(unknown).thenReturn(wrongOwner).thenReturn(failed);
            for (int i = 0; i < 3; i++) {
                var error = assertThrows(AgentException.class, () -> controller.summarize(5L, req, http));
                assertEquals(AgentErrorCode.AGENT_MODEL_50202, error.getCode());
                assertEquals("invalid_output", error.getDetails().get("finishReason"));
            }
            verify(messages, never()).countByChatId(5L);
            var target = mock(MessageRepository.ScopeAttribution.class);
            when(target.getChatId()).thenReturn(5L); when(target.getCreatedAt()).thenReturn(java.time.LocalDateTime.of(2026, 12, 20, 10, 0));
            when(messages.findScopeAttribution(101L)).thenReturn(java.util.Optional.of(target));
            var reply = new com.nexus.chat.dto.agent.AgentModeBDtos.ReplySuggestRequest();
            reply.setProviderId(19L); reply.setTargetMessageId(101L);
            when(rpc.invokeOneShot(eq(7L), eq("alice"), eq(AgentEnums.OperationType.REPLY_SUGGEST), anyString(), eq(5L), eq(19L), isNull(), anyMap()))
                    .thenReturn(oneShotFixture(AgentEnums.OperationType.REPLY_SUGGEST, 101L, List.of(102L), Map.of("draft", "wrong target")));
            assertEquals(AgentErrorCode.AGENT_MODEL_50202, assertThrows(AgentException.class, () -> controller.replySuggest(5L, reply, http)).getCode());
            verify(messages, never()).findById(any());
        }

        @Test
        void modeBUnknownFinishNeverPassesAndRevocationBeforeReturnRefuses() {
            var members = (ChatMemberRepository) ReflectionTestUtils.getField(controller, "chatMemberRepository");
            when(members.existsByChatIdAndUserId(5L, 7L)).thenReturn(true);
            var req = new com.nexus.chat.dto.agent.AgentModeBDtos.SummarizeRequest();
            req.setSummaryRangeType(AgentEnums.SummaryRangeType.LAST_N_MESSAGES); req.setProviderId(19L);
            when(rpc.invokeOneShot(eq(7L), eq("alice"), eq(AgentEnums.OperationType.CHAT_SUMMARY), anyString(), eq(5L), eq(19L), isNull(), anyMap()))
                    .thenReturn(Map.of("result", Map.of("answer", "no finish")));
            assertThrows(AgentException.class, () -> controller.summarize(5L, req, http));
            when(members.existsByChatIdAndUserId(5L, 7L)).thenReturn(true, false);
            when(rpc.invokeOneShot(eq(7L), eq("alice"), eq(AgentEnums.OperationType.CHAT_SUMMARY), anyString(), eq(5L), eq(19L), isNull(), anyMap()))
                    .thenReturn(oneShotFixture(AgentEnums.OperationType.CHAT_SUMMARY, null, List.of(), Map.of("answer", "No messages")));
            assertEquals(AgentErrorCode.AGENT_AUTHZ_40301, assertThrows(AgentException.class, () -> controller.summarize(5L, req, http)).getCode());
        }

        @Test
        void modeBForwardsExpectedRevisionAndProjectsActualGatewayRevisionForAllThreeEndpoints() {
            var members = (ChatMemberRepository) ReflectionTestUtils.getField(controller, "chatMemberRepository");
            var messages = (MessageRepository) ReflectionTestUtils.getField(controller, "messageRepository");
            when(members.existsByChatIdAndUserId(5L, 7L)).thenReturn(true);
            when(members.findByChatId(5L)).thenReturn(List.of());
            var target = mock(MessageRepository.ScopeAttribution.class);
            when(target.getChatId()).thenReturn(5L);
            when(target.getCreatedAt()).thenReturn(java.time.LocalDateTime.of(2026, 12, 21, 9, 0));
            when(messages.findScopeAttribution(101L)).thenReturn(java.util.Optional.of(target));
            var summary = new com.nexus.chat.dto.agent.AgentModeBDtos.SummarizeRequest();
            summary.setProviderId(19L); summary.setExpectedProviderRevision(PROVIDER_REVISION_A);
            summary.setSummaryRangeType(AgentEnums.SummaryRangeType.LAST_N_MESSAGES);
            var todo = new com.nexus.chat.dto.agent.AgentModeBDtos.TodoExtractRequest();
            todo.setProviderId(19L); todo.setExpectedProviderRevision(PROVIDER_REVISION_A);
            todo.setSummaryRangeType(AgentEnums.SummaryRangeType.LAST_N_MESSAGES);
            var reply = new com.nexus.chat.dto.agent.AgentModeBDtos.ReplySuggestRequest();
            reply.setProviderId(19L); reply.setExpectedProviderRevision(PROVIDER_REVISION_A); reply.setTargetMessageId(101L);
            // Deliberately different mocked metadata proves projection uses the
            // actual Gateway receipt, not the client expectation. The frontend
            // snapshot verifier must reject this mismatch; it is not an E2E success.
            when(rpc.invokeOneShot(eq(7L), eq("alice"), eq(AgentEnums.OperationType.CHAT_SUMMARY), anyString(),
                    eq(5L), eq(19L), eq(PROVIDER_REVISION_A), anyMap()))
                    .thenReturn(oneShotRevisionFixture(AgentEnums.OperationType.CHAT_SUMMARY, null, List.of(11L),
                            Map.of("answer", "summary"), PROVIDER_REVISION_B));
            when(rpc.invokeOneShot(eq(7L), eq("alice"), eq(AgentEnums.OperationType.TODO_EXTRACT), anyString(),
                    eq(5L), eq(19L), eq(PROVIDER_REVISION_A), anyMap()))
                    .thenReturn(oneShotRevisionFixture(AgentEnums.OperationType.TODO_EXTRACT, null, List.of(),
                            Map.of("todos", List.of()), PROVIDER_REVISION_B));
            when(rpc.invokeOneShot(eq(7L), eq("alice"), eq(AgentEnums.OperationType.REPLY_SUGGEST), anyString(),
                    eq(5L), eq(19L), eq(PROVIDER_REVISION_A), anyMap()))
                    .thenReturn(oneShotRevisionFixture(AgentEnums.OperationType.REPLY_SUGGEST, 101L, List.of(101L),
                            Map.of("draft", "reply"), PROVIDER_REVISION_B));
            var summaryData = controller.summarize(5L, summary, http).getBody().getData();
            var todoData = controller.todoExtract(5L, todo, http).getBody().getData();
            var replyData = controller.replySuggest(5L, reply, http).getBody().getData();
            assertEquals(19L, summaryData.get("providerId"));
            assertEquals(PROVIDER_REVISION_B, summaryData.get("providerRevision"));
            assertEquals(PROVIDER_REVISION_B, todoData.get("providerRevision"));
            assertEquals(PROVIDER_REVISION_B, replyData.getProviderRevision());
            assertNotEquals(summary.getExpectedProviderRevision(), summaryData.get("providerRevision"));
            assertEquals(101L, replyData.getTargetMessageId());
            verify(messages, never()).findById(any());
            verify(messages, never()).countByChatId(anyLong());
        }

        @Test
        void ensureSyncSessionValidatesChatMembershipReusesBySourceKeyAndEvictsOnDelete() {
            var members = (ChatMemberRepository) ReflectionTestUtils.getField(controller, "chatMemberRepository");
            var scopeResources = mock(com.nexus.chat.service.agent.scope.AgentScopeResources.class);
            var scopeService = (com.nexus.chat.service.agent.scope.AgentScopeService) ReflectionTestUtils.getField(controller, "scopeService");
            ReflectionTestUtils.setField(controller, "scopeResources", scopeResources);
            var emptySel = new com.nexus.chat.service.agent.scope.ScopeDtos.Selection(List.of(),
                    com.nexus.chat.service.agent.scope.ScopeDtos.TimeRange.unbounded());
            when(scopeResources.selectionForChat(7L, null)).thenReturn(emptySel);
            when(scopeService.checkedSelection(7L, emptySel)).thenReturn(emptySel);
            var binding = new com.nexus.chat.service.agent.scope.ScopeDtos.Binding(1L, 1L, emptySel);
            when(scopeService.create(eq(7L), anyString(), eq(emptySel))).thenReturn(binding);
            when(scopeService.get(eq(7L), anyString())).thenReturn(binding);

            var req = new com.nexus.chat.dto.agent.AgentSessionAndChatDtos.EnsureSyncSessionRequest();
            req.setChatId(5L);
            req.setSourceKey("chat_5_todos_0011223344556677");
            req.setTitle("研发群 · 待办提炼");

            // Non-member fails closed 403 without creating any session
            when(members.existsByChatIdAndUserId(5L, 7L)).thenReturn(false);
            assertEquals(AgentErrorCode.AGENT_AUTHZ_40301,
                    assertThrows(AgentException.class, () -> controller.ensureSyncSession(req, http)).getCode());
            verify(sessions, never()).create(anyLong(), anyString());
            verify(sessions, never()).createWithScope(anyLong(), anyString(), any(), any(), any(), any());

            // Member creates once through the atomic session+binding entry; repeat still reuses the same sessionId.
            when(members.existsByChatIdAndUserId(5L, 7L)).thenReturn(true);
            when(workspace.findSessionBySourceKey(7L, "chat_5_todos_0011223344556677")).thenReturn(java.util.Optional.empty());
            var createdView = new com.nexus.chat.dto.agent.AgentSessionDtos.SessionView();
            createdView.setSessionId("as_sync_1");
            createdView.setTitle("研发群 · 待办提炼");
            createdView.setScope(binding);
            createdView.setScopeContractVersion(1);
            when(sessions.createWithScope(7L, "研发群 · 待办提炼", null, null, null, emptySel)).thenReturn(createdView);
            var ownedEntity = new com.nexus.chat.model.agent.AgentSession();
            ownedEntity.setUserId(7L);
            ownedEntity.setSessionId("as_sync_1");
            ownedEntity.setTitle("研发群 · 待办提炼");
            ownedEntity.initializeScopeContractV1();
            when(sessions.findOwned(7L, "as_sync_1")).thenReturn(java.util.Optional.of(ownedEntity));
            when(sessions.mustOwn(7L, "as_sync_1")).thenReturn(ownedEntity);
            when(workspace.findAttachmentBySourceKey(7L, "as_sync_1", "chat_5_todos_0011223344556677")).thenReturn(java.util.Optional.empty());
            when(workspace.listTasks(7L, "as_sync_1")).thenReturn(List.of());

            var first = controller.ensureSyncSession(req, http).getBody().getData();
            assertEquals("as_sync_1", first.get("sessionId"));
            assertEquals(false, first.get("reused"));
            assertNull(first.get("boundChatId"));

            var second = controller.ensureSyncSession(req, http).getBody().getData();
            assertEquals("as_sync_1", second.get("sessionId"));
            assertEquals(true, second.get("reused"));
            verify(sessions, times(1)).createWithScope(7L, "研发群 · 待办提炼", null, null, null, emptySel);
            verify(sessions, never()).create(anyLong(), anyString());
            verify(sessions, never()).bindEntryChat(anyLong(), anyString(), any()); // Binding is inside the service transaction, not a separate controller write.
            assertEquals(binding, first.get("scope"));
            assertEquals(binding, second.get("scope"));
            assertEquals(1, ownedEntity.getScopeContractVersion());
            verify(scopeService, never()).create(anyLong(), anyString(), any());

            // Persisted workspace lookup recovers across fresh reservation state
            when(workspace.findSessionBySourceKey(7L, "chat_5_todos_0011223344556677")).thenReturn(java.util.Optional.of("as_sync_1"));
            var savedAtt = Map.<String, Object>of("id", "att_sync_1", "fileName", "chat-todos-5.md", "sourceKey", "chat_5_todos_0011223344556677");
            when(workspace.findAttachmentBySourceKey(7L, "as_sync_1", "chat_5_todos_0011223344556677")).thenReturn(java.util.Optional.of(savedAtt));
            var recovered = controller.ensureSyncSession(req, http).getBody().getData();
            assertEquals("as_sync_1", recovered.get("sessionId"));
            assertEquals(true, recovered.get("reused"));
            assertEquals(savedAtt, recovered.get("attachment"));
        }

        @Test
        void ownedListDoesNotReplaceLegacyMessages() {
            var rows = List.of(Map.<String, Object>of("runId", "run_test_01", "answer", "answer"));
            when(runs.list(7L, "as_test")).thenReturn(rows);
            assertEquals(rows, controller.listRuns("as_test", http).getBody().getData().get("runs"));
            when(sessions.mustOwn(7L, "as_other")).thenThrow(new AgentException(AgentErrorCode.AGENT_AUTHZ_40301));
            assertThrows(AgentException.class, () -> controller.listRuns("as_other", http));
            verify(runs, never()).list(7L, "as_other");
            var messages = List.of(Map.<String, Object>of("role", "user", "content", "question"));
            when(sessions.messagesOf(7L, "as_test")).thenReturn(messages);
            assertEquals(messages, controller.sessionMessages("as_test", http).getBody().getData().get("messages"));
        }

        @Test
        void clearAndDeletePurgeBeforeRemovingOwnedWorkspaceOrRuns() {
            controller.clearSessionMemory("as_clear", http);
            controller.deleteSession("as_delete", http);
            for (String sid : List.of("as_clear", "as_delete")) {
                var order = inOrder(sessions, rpc, runs, workspace);
                if(sid.equals("as_clear")) order.verify(sessions).mustOwn(7L, sid);
                order.verify(rpc).purgeRuns(eq(7L), anyString(), eq(sid));
                verify(runs).deleteSession(7L, sid);
                verify(workspace).deleteSession(7L, sid);
            }
            doThrow(new AgentException(AgentErrorCode.AGENT_STREAM_40901)).when(rpc).purgeRuns(eq(7L), anyString(), eq("as_busy"));
            assertThrows(AgentException.class, () -> controller.clearSessionMemory("as_busy", http));
            assertThrows(AgentException.class, () -> controller.deleteSession("as_busy", http));
            // A failed agent purge leaves business history untouched (baseline contract).
            verify(workspace, never()).deleteSession(7L, "as_busy");
            verify(runs, never()).deleteSession(7L, "as_busy");
            verify(scopes).invalidate(7L,"as_busy",false);verify(scopes).invalidate(7L,"as_busy",true);
        }
    }

    @Test
    void oneShotHasNonemptyInputMatchingScopeAndAlwaysRevokesWithoutMaskingFailure() {
        when(providers.resolveForRequest(7L, null)).thenReturn(java.util.Optional.of(oneShotModelFixture()));
        var scopes=mock(com.nexus.chat.service.agent.scope.AgentScopeService.class);gateway.setScopeService(scopes);
        when(scopes.authorizeOneShotChat(eq(7L),anyString(),anyString(),eq(5L))).thenAnswer(i->{
            String session=i.getArgument(1),run=i.getArgument(2);var range=com.nexus.chat.service.agent.scope.ScopeDtos.TimeRange.unbounded();
            return new com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope(1,"one_grant",7L,session,run,1,1,1,List.of(5L),List.of(),range,
                com.nexus.chat.service.agent.scope.AgentScopeService.key(7L,session,1,List.of(5L),List.of(),range));
        });
        var sessions=new ArrayList<String>();
        python.expect(requestTo("http://python/v1/agent/invoke")).andExpect(r->{
            var body=mapper.readTree(((MockClientHttpRequest)r).getBodyAsBytes());
            assertEquals(body.at("/session/sessionId"),body.at("/scope/sessionId"));assertEquals(body.get("runId"),body.at("/scope/runId"));
            assertEquals(7,body.at("/scope/actorUserId").asInt());assertEquals(5,body.at("/scope/chatIds/0").asInt());
            assertFalse(body.at("/input/text").asText().isBlank());assertFalse(body.at("/input").has("targetMessageContent"));
            sessions.add(body.at("/session/sessionId").asText());
        }).andRespond(withSuccess("{\"result\":{\"answer\":\"A_ONLY_NONEMPTY\"}}",MediaType.APPLICATION_JSON));
        python.expect(requestTo("http://python/v1/agent/runs/purge")).andRespond(withServerError());
        var result=gateway.invokeOneShot(7L,"alice",AgentEnums.OperationType.REPLY_SUGGEST,"读取 messageId=101 后回复",5L,Map.of("targetMessageId",101L));
        assertEquals("A_ONLY_NONEMPTY",((Map<?,?>)result.get("result")).get("answer"));
        verify(scopes).invalidate(7L,sessions.get(0),true);verify(scopes).revokeSession(7L,sessions.get(0));python.verify();
        assertThrows(AgentException.class,()->gateway.invokeOneShot(7L,"alice",AgentEnums.OperationType.REPLY_SUGGEST,"input",5L,Map.of("scope","forged")));
        verify(scopes,times(1)).authorizeOneShotChat(eq(7L),anyString(),anyString(),eq(5L));
    }

    @Test
    void oneShotAllowsOutputStyleOnlyForChatSummaryAndTranslatesPythonErrors() {
        when(providers.resolveForRequest(7L, null)).thenReturn(java.util.Optional.of(oneShotModelFixture()));
        var scopes = mock(com.nexus.chat.service.agent.scope.AgentScopeService.class);
        gateway.setScopeService(scopes);
        when(scopes.authorizeOneShotChat(eq(7L), anyString(), anyString(), eq(5L))).thenAnswer(i -> {
            String session = i.getArgument(1), run = i.getArgument(2);
            var range = com.nexus.chat.service.agent.scope.ScopeDtos.TimeRange.unbounded();
            return new com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope(1, "one_grant", 7L, session, run, 1, 1, 1, List.of(5L), List.of(), range,
                    com.nexus.chat.service.agent.scope.AgentScopeService.key(7L, session, 1, List.of(5L), List.of(), range));
        });

        // outputStyle rejected for non-CHAT_SUMMARY
        assertEquals(AgentErrorCode.AGENT_AUTHZ_40301,
                assertThrows(AgentException.class, () -> gateway.invokeOneShot(
                        7L, "alice", AgentEnums.OperationType.TODO_EXTRACT, "提取待办", 5L,
                        Map.of("outputStyle", "BULLET"))).getCode());
        verify(scopes, never()).authorizeOneShotChat(eq(7L), anyString(), anyString(), eq(5L));

        // CHAT_SUMMARY forwards outputStyle and translates Python 400 CONFIG failure while still revoking scope
        python.expect(requestTo("http://python/v1/agent/invoke")).andExpect(r -> {
            var body = mapper.readTree(((MockClientHttpRequest) r).getBodyAsBytes());
            assertEquals("BULLET", body.at("/input/outputStyle").asText());
        }).andRespond(withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"code\":\"AGENT_PARAM_40001\",\"reason\":\"CONFIG\",\"finishReason\":\"error\",\"message\":\"No model provider configured for this operation\"}"));
        python.expect(requestTo("http://python/v1/agent/runs/purge")).andRespond(withSuccess("{\"purged\":0}", MediaType.APPLICATION_JSON));

        var ex = assertThrows(AgentException.class, () -> gateway.invokeOneShot(
                7L, "alice", AgentEnums.OperationType.CHAT_SUMMARY, "总结最近消息", 5L,
                Map.of("summaryRangeType", "LAST_N_MESSAGES", "rangeValue", 80, "outputStyle", "BULLET")));
        assertEquals(AgentErrorCode.AGENT_PARAM_40001, ex.getCode());
        assertEquals("CONFIG", ex.getDetails().get("reason"));
        verify(scopes, times(1)).invalidate(eq(7L), anyString(), eq(true));
        verify(scopes, times(1)).revokeSession(eq(7L), anyString());
        python.verify();
    }

    @Test
    void modeBRevisionIsOptionalForLegacyButStrictWhenPresentAndNeverGrantsScope() {
        var summary = new com.nexus.chat.dto.agent.AgentModeBDtos.SummarizeRequest();
        summary.setSummaryRangeType(AgentEnums.SummaryRangeType.LAST_N_MESSAGES);
        var todo = new com.nexus.chat.dto.agent.AgentModeBDtos.TodoExtractRequest();
        todo.setSummaryRangeType(AgentEnums.SummaryRangeType.LAST_N_MESSAGES);
        var reply = new com.nexus.chat.dto.agent.AgentModeBDtos.ReplySuggestRequest();
        reply.setTargetMessageId(101L);
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            for (Object request : List.of(summary, todo, reply)) {
                assertTrue(factory.getValidator().validate(request).isEmpty());
                ReflectionTestUtils.setField(request, "expectedProviderRevision", PROVIDER_REVISION_A);
                assertTrue(factory.getValidator().validate(request).isEmpty());
                for (String invalid : List.of("bad", "g".repeat(64), PROVIDER_REVISION_A + "\n", "a".repeat(65))) {
                    ReflectionTestUtils.setField(request, "expectedProviderRevision", invalid);
                    assertEquals(Set.of("expectedProviderRevision"), factory.getValidator().validate(request).stream()
                            .map(v -> v.getPropertyPath().toString()).collect(Collectors.toSet()));
                }
                var json = mapper.valueToTree(request);
                for (String forbidden : List.of("scope", "scopeConfirmed", "authorizedScope", "writeConfirmed", "grantId")) {
                    assertFalse(json.has(forbidden));
                }
            }
        }
    }

    @Test
    void oneShotRevisionMismatchMissingSnapshotAndExplicitDeletionRejectBeforeScopeOrPython() {
        var scopes = mock(com.nexus.chat.service.agent.scope.AgentScopeService.class);
        gateway.setScopeService(scopes);
        when(providers.resolveForRequest(7L, 19L, PROVIDER_REVISION_A))
                .thenReturn(java.util.Optional.of(oneShotRevisionModelFixture(PROVIDER_REVISION_B)));
        for (var operation : List.of(AgentEnums.OperationType.CHAT_SUMMARY, AgentEnums.OperationType.TODO_EXTRACT,
                AgentEnums.OperationType.REPLY_SUGGEST)) {
            var error = assertThrows(AgentException.class, () -> gateway.invokeOneShot(7L, "alice", operation,
                    "read current chat", 5L, 19L, PROVIDER_REVISION_A, Map.of()));
            assertEquals(AgentErrorCode.AGENT_PARAM_40001, error.getCode());
            assertEquals("CONFIG_CHANGED", error.getDetails().get("reason"));
        }
        for (var selected : List.of(java.util.Optional.<AgentProviderService.ResolvedProvider>empty(),
                java.util.Optional.of(oneShotModelFixture()))) {
            when(providers.resolveForRequest(7L, 19L, PROVIDER_REVISION_A)).thenReturn(selected);
            var error = assertThrows(AgentException.class, () -> gateway.invokeOneShot(7L, "alice",
                    AgentEnums.OperationType.CHAT_SUMMARY, "read", 5L, 19L, PROVIDER_REVISION_A, Map.of()));
            assertEquals(AgentErrorCode.AGENT_PARAM_40001, error.getCode());
            assertEquals("CONFIG_CHANGED", error.getDetails().get("reason"));
        }
        verify(providers, never()).resolveForRequest(anyLong(), any());
        clearInvocations(providers);
        for (String invalid : List.of("bad", PROVIDER_REVISION_A + "\n", "a".repeat(65))) {
            var error = assertThrows(AgentException.class, () -> gateway.invokeOneShot(7L, "alice",
                    AgentEnums.OperationType.CHAT_SUMMARY, "read", 5L, 19L, invalid, Map.of()));
            assertEquals("CONFIG_CHANGED", error.getDetails().get("reason"));
        }
        var missingId = assertThrows(AgentException.class, () -> gateway.invokeOneShot(7L, "alice",
                AgentEnums.OperationType.CHAT_SUMMARY, "read", 5L, null, PROVIDER_REVISION_A, Map.of()));
        assertEquals("CONFIG_CHANGED", missingId.getDetails().get("reason"));
        verifyNoInteractions(providers, scopes);
        python.verify();
    }

    @Test
    void oneShotReturnsActualSelectedRevisionWithoutAddingItToPythonInputOptionsOrScope() throws Exception {
        when(providers.resolveForRequest(7L, 19L, PROVIDER_REVISION_A))
                .thenReturn(java.util.Optional.of(oneShotRevisionModelFixture(PROVIDER_REVISION_A)));
        var scopes = mock(com.nexus.chat.service.agent.scope.AgentScopeService.class);
        gateway.setScopeService(scopes);
        when(scopes.authorizeOneShotChat(eq(7L), anyString(), anyString(), eq(5L))).thenAnswer(i -> {
            String session = i.getArgument(1), run = i.getArgument(2);
            var range = com.nexus.chat.service.agent.scope.ScopeDtos.TimeRange.unbounded();
            return new com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope(1, "revision_grant", 7L, session, run,
                    1, 1, 1, List.of(5L), List.of(), range,
                    com.nexus.chat.service.agent.scope.AgentScopeService.key(7L, session, 1, List.of(5L), List.of(), range));
        });
        String response = mapper.writeValueAsString(Map.of("providerId", 999L, "providerRevision", PROVIDER_REVISION_B,
                "result", Map.of("finishReason", "stop", "answer", "receipt")));
        python.expect(requestTo("http://python/v1/agent/invoke")).andExpect(r -> {
            var body = mapper.readTree(((MockClientHttpRequest) r).getBodyAsBytes());
            assertFalse(body.has("expectedProviderRevision"));
            for (String part : List.of("input", "options", "scope")) {
                assertFalse(body.path(part).has("expectedProviderRevision"));
                assertFalse(body.path(part).has("providerRevision"));
            }
        }).andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
        python.expect(requestTo("http://python/v1/agent/runs/purge"))
                .andRespond(withSuccess("{\"purged\":0}", MediaType.APPLICATION_JSON));
        var receipt = gateway.invokeOneShot(7L, "alice", AgentEnums.OperationType.CHAT_SUMMARY, "read", 5L, 19L,
                PROVIDER_REVISION_A, Map.of("summaryRangeType", "LAST_N_MESSAGES", "rangeValue", 2));
        assertEquals(19L, receipt.get("providerId"));
        assertEquals(PROVIDER_REVISION_A, receipt.get("providerRevision"));
        verify(providers).resolveForRequest(7L, 19L, PROVIDER_REVISION_A);
        verify(providers, never()).resolveForRequest(anyLong(), any());
        verify(scopes).invalidate(eq(7L), anyString(), eq(true));
        verify(scopes).revokeSession(eq(7L), anyString());
        python.verify();
    }

    @Test
    void actualProviderUsesPublicRowRevisionBeforeDecryptAndRetainsSnapshotAcrossCallback() {
        var repository = mock(com.nexus.chat.repository.ModelCredentialRepository.class);
        var crypto = mock(com.nexus.chat.service.CompanionCryptoService.class);
        var modelGateway = mock(PythonModelGateway.class);
        var endpointGuard = mock(com.nexus.chat.util.ModelEndpointGuard.class);
        var addresses = mock(com.nexus.chat.util.CredentialAddressPolicy.class);
        var resolver = new AgentProviderService(repository, crypto, mapper, endpointGuard, modelGateway, addresses);
        var row = new com.nexus.chat.model.ModelCredential();
        row.setId(19L); row.setUserId(7L); row.setProvider("openai");
        row.setPurpose(com.nexus.chat.model.ModelCredential.PURPOSE_CHAT);
        row.setDefaultModel("business-model"); row.setBaseUrl("http://fixture-model");
        row.setApiKeyEncrypted("opaque-initial-fixture");
        when(repository.findByIdAndUserId(19L, 7L)).thenReturn(java.util.Optional.of(row));
        when(repository.findByUserIdOrderByIsDefaultDescUpdatedAtDesc(7L)).thenReturn(List.of(row));
        when(crypto.decrypt(anyString())).thenReturn(oneShotModelFixture().apiKeyPlain());
        String published = resolver.listForUser(7L).get(0).getRevision();
        assertEquals(64, published.length());
        clearInvocations(crypto);
        row.setDefaultModel("configured-later-model"); row.setBaseUrl("http://changed-model");
        row.setApiKeyEncrypted("opaque-changed-fixture");
        var error = assertThrows(AgentException.class, () -> resolver.resolveForRequest(7L, 19L, published));
        assertEquals(AgentErrorCode.AGENT_PARAM_40001, error.getCode());
        assertEquals("CONFIG_CHANGED", error.getDetails().get("reason"));
        verify(crypto, never()).decrypt(anyString());
        String savedRevision = resolver.listForUser(7L).get(0).getRevision();
        assertNotEquals(published, savedRevision);
        clearInvocations(crypto);
        when(crypto.decrypt("opaque-changed-fixture")).thenAnswer(i -> {
            row.setDefaultModel("mutation-after-selection"); row.setBaseUrl("http://mutated-after-selection");
            row.setApiKeyEncrypted("opaque-callback-fixture");
            return oneShotModelFixture().apiKeyPlain();
        });
        var selected = resolver.resolveForRequest(7L, 19L, savedRevision).orElseThrow();
        assertEquals(19L, selected.id());
        assertEquals("configured-later-model", selected.defaultModel());
        assertEquals("http://changed-model", selected.baseUrl());
        assertEquals(savedRevision, selected.revision());
        assertEquals(oneShotModelFixture().apiKeyPlain(), selected.apiKeyPlain());
        verify(crypto).decrypt("opaque-changed-fixture");
        verify(repository, never()).findFirstByUserIdAndPurposeAndIsDefaultTrue(anyLong(), anyString());
        verifyNoInteractions(modelGateway, endpointGuard, addresses);
        var legacy = oneShotModelFixture();
        assertNull(legacy.revision());
        assertFalse(mapper.valueToTree(legacy).has("revision"));
        assertFalse(legacy.toString().contains(legacy.apiKeyPlain()));
    }

    @Test
    void oneShotWithoutOwnedDefaultNeverBorrowsAnEnvironmentModel() {
        var scopes = mock(com.nexus.chat.service.agent.scope.AgentScopeService.class); gateway.setScopeService(scopes);
        when(providers.resolveForRequest(7L, null)).thenReturn(java.util.Optional.empty());
        var error = assertThrows(AgentException.class, () -> gateway.invokeOneShot(7L, "alice",
                AgentEnums.OperationType.CHAT_SUMMARY, "read", 5L, Map.of()));
        assertEquals(AgentErrorCode.AGENT_PARAM_40001, error.getCode());
        assertEquals("CONFIG", error.getDetails().get("reason"));
        verify(scopes, never()).authorizeOneShotChat(anyLong(), anyString(), anyString(), anyLong());
        python.verify();
    }

    @Test
    void oneShotDelegatesExactActorAndSelectedChannelAndSanitizesStructuredErrors() {
        var scopes = mock(com.nexus.chat.service.agent.scope.AgentScopeService.class); gateway.setScopeService(scopes);
        when(providers.resolveForRequest(7L, 19L)).thenReturn(java.util.Optional.of(oneShotModelFixture()));
        when(providers.resolveForRequest(8L, 19L)).thenThrow(new AgentException(AgentErrorCode.AGENT_PARAM_40001, "not owned"));
        assertThrows(AgentException.class, () -> gateway.invokeOneShot(8L, "other", AgentEnums.OperationType.CHAT_SUMMARY,
                "read", 5L, 19L, Map.of()));
        verify(scopes, never()).authorizeOneShotChat(eq(8L), anyString(), anyString(), anyLong());
        var response = new org.springframework.web.client.HttpClientErrorException(HttpStatus.BAD_REQUEST, "bad",
                "{\"code\":\"AGENT_PARAM_40001\",\"message\":\"Rejected fixture-model-key Bearer fixture-token\",\"details\":{\"reason\":\"CONFIG\",\"outputError\":\"Malformed structured output\"}}".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        AgentException error = ReflectionTestUtils.invokeMethod(gateway, "translateOneShotHttpError", response, oneShotModelFixture());
        assertNotNull(error); assertEquals("CONFIG", error.getDetails().get("reason"));
        assertFalse(error.getMessage().contains("fixture-model-key")); assertFalse(error.getMessage().contains("fixture-token"));
        assertFalse(String.valueOf(error.getDetails()).contains("fixture-model-key"));
    }

    @Test
    void validationErrorsGiveAUsefulReasonWithoutEchoingInputs() {
        python.expect(requestTo("http://python/v1/agent/artifacts/patch-preview")).andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY)
                .contentType(MediaType.APPLICATION_JSON).body("{\"detail\":\"old lines do not match\",\"input\":\"private file bytes\"}"));
        var failure = assertThrows(AgentException.class, () -> gateway.previewArtifactPatch(7L, "x.txt", "old", "patch"));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, failure.getCode().getHttpStatus());
        assertTrue(failure.getMessage().toLowerCase().contains("match"));
        assertFalse(failure.getMessage().contains("private"));
        python.verify();
    }
}
