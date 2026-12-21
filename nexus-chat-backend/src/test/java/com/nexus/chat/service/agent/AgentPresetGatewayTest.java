package com.nexus.chat.service.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.agent.AgentEnums;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos.SessionChatRequest;
import com.nexus.chat.dto.agent.AgentSessionDtos.PresetSnapshot;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.service.agent.memory.AgentMemoryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

/** Signed Java transport contract. HttpClient is mocked; this suite opens no listener or model. */
class AgentPresetGatewayTest {
    private static final String SIGNING = "new03-synthetic-signing-material";
    private final ObjectMapper mapper = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private final PresetSnapshot snapshot = new PresetSnapshot(41L, 0L, "写作助手", "严谨", null, "虚构角色背景");
    private final AgentSessionRepository repository = mock(AgentSessionRepository.class);
    private final AgentProviderService providers = mock(AgentProviderService.class);
    private final Map<String, AgentSession> sessions = new LinkedHashMap<>();
    private final RestTemplate transport = new RestTemplate();
    private final MockRestServiceServer python = MockRestServiceServer.bindTo(transport).build();
    private AgentGatewayService gateway;

    @BeforeEach
    void setUp() {
        addSession("as_preset", 7L, snapshot.toJson());
        addSession("as_legacy", 7L, null);
        addSession("as_foreign", 8L, snapshot.toJson());
        addSession("as_corrupt", 7L, "{}");
        when(repository.findBySessionId(anyString())).thenAnswer(i -> Optional.ofNullable(sessions.get(i.getArgument(0))));
        gateway = new AgentGatewayService(mapper, new RestTemplateBuilder(), providers);
        ReflectionTestUtils.setField(gateway, "sessionService", new AgentSessionService(repository, mock(AgentMemoryService.class)));
        ReflectionTestUtils.setField(gateway, "restTemplate", transport);
        ReflectionTestUtils.setField(gateway, "pythonBaseUrl", "http://python.invalid");
        ReflectionTestUtils.setField(gateway, "signingSecret", SIGNING);
        ReflectionTestUtils.setField(gateway, "connectTimeoutMs", 1000L);
        ReflectionTestUtils.setField(gateway, "readTimeoutMs", 1000L);
    }

    private void addSession(String sid, Long owner, String json) {
        var row = new AgentSession(); row.setSessionId(sid); row.setUserId(owner);
        if (json != null) row.bindPresetSnapshotJson(json);
        row.setId((long) sessions.size() + 1); sessions.put(sid, row);
    }

    private SessionChatRequest request(String sid) {
        var request = new SessionChatRequest(); request.setOperationType(AgentEnums.OperationType.ASSISTANT_CHAT);
        request.setInput("请审阅这段文字"); request.setRunId("run_new03_001");
        com.nexus.chat.agent.AgentScopeWireFixture.bind(request, 7L, sid);
        return request;
    }

    private void channel() {
        // Keyless Ollama is a supported real channel shape. Transport itself is strictly mocked.
        when(providers.resolveForRequest(7L, null)).thenReturn(Optional.of(new AgentProviderService.ResolvedProvider(
                91L, "ollama", "fixture", "http://model.invalid", "fixture-model", null)));
    }

    private void assertBody(byte[] bytes, String sid, boolean preset) throws Exception {
        JsonNode body = mapper.readTree(bytes);
        assertEquals(7L, body.at("/actor/userId").longValue());
        assertEquals(sid, body.at("/session/sessionId").textValue());
        assertEquals("请审阅这段文字", body.at("/input/text").textValue());
        assertFalse(body.has("presetSnapshot")); assertFalse(body.get("input").has("presetSnapshot"));
        assertFalse(body.get("options").has("presetSnapshot"));
        if (preset) {
            assertEquals(mapper.readTree(snapshot.toJson()), body.at("/session/presetSnapshot"));
            assertEquals(6, body.at("/session/presetSnapshot").size());
            assertTrue(body.at("/session/presetSnapshot/tone").isNull());
            assertFalse(body.at("/session/presetSnapshot").has("ownerUserId"));
            assertFalse(body.at("/session/presetSnapshot").has("allowedTools"));
        } else assertFalse(body.get("session").has("presetSnapshot"));
    }

    private void assertSignature(byte[] bytes, java.util.function.Function<String, String> header) throws Exception {
        String canonical = header.apply("X-Internal-Timestamp") + "." + header.apply("X-Internal-Nonce") + "."
                + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        if (header.apply("X-Model-Provider") != null) {
            String blob = String.join("|", header.apply("X-Model-Provider"), header.apply("X-Model-Base-URL"),
                    header.apply("X-Model-Name"), Optional.ofNullable(header.apply("X-Model-Api-Key")).orElse(""));
            canonical += "." + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(blob.getBytes(StandardCharsets.UTF_8)));
        }
        Mac mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(SIGNING.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        assertEquals(HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8))), header.apply("X-Internal-Signature"));
        assertEquals("7", header.apply("X-Actor-User-Id"));
    }

    @Test
    void completeSendsOnlyTheOwnedPersistedSnapshotInsideSignedSession() throws Exception {
        channel();
        python.expect(requestTo("http://python.invalid/v1/agent/invoke")).andExpect(r -> {
            byte[] bytes = ((MockClientHttpRequest) r).getBodyAsBytes();
            try { assertBody(bytes, "as_preset", true); assertSignature(bytes, r.getHeaders()::getFirst); }
            catch (Exception failure) { throw new AssertionError(failure); }
        }).andRespond(withSuccess("{\"traceId\":\"trace_new03\",\"result\":{\"answer\":\"ok\",\"finishReason\":\"stop\"}}", MediaType.APPLICATION_JSON));
        var result = gateway.invokeNonStream(7L, "alice", "trace_new03", "as_preset", request("as_preset"));
        assertEquals("ok", ((Map<?, ?>) result.get("result")).get("answer"));
        verify(repository).findBySessionId("as_preset"); python.verify();
    }

    @Test
    void streamUsesSameSnapshotAndSignatureAndPreservesPythonSseBytes() throws Exception {
        channel();
        byte[] frames = "event: delta\ndata: {\"text\":\"ok\"}\n\nevent: done\ndata: {\"finishReason\":\"stop\"}\n\n".getBytes(StandardCharsets.UTF_8);
        var builder = mock(HttpClient.Builder.class, RETURNS_SELF);
        var client = mock(HttpClient.class);
        @SuppressWarnings("unchecked") HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(builder.build()).thenReturn(client); when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(new ByteArrayInputStream(frames));
        when(client.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any())).thenAnswer(i -> {
            HttpRequest sent = i.getArgument(0); byte[] bytes = bytesOf(sent);
            assertEquals("/v1/agent/invoke/stream", sent.uri().getPath());
            assertBody(bytes, "as_preset", true); assertSignature(bytes, k -> sent.headers().firstValue(k).orElse(null));
            return response;
        });
        try (MockedStatic<HttpClient> clients = mockStatic(HttpClient.class)) {
            clients.when(HttpClient::newBuilder).thenReturn(builder);
            var output = new ByteArrayOutputStream();
            gateway.streamPythonRaw(7L, "alice", "trace_new03", "as_preset", request("as_preset"), output);
            assertArrayEquals(frames, output.toByteArray());
        }
        verify(client).send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any());
    }

    private void expectInvoke(String sid, boolean preset, String response) {
        python.expect(requestTo("http://python.invalid/v1/agent/invoke")).andExpect(r -> {
            byte[] bytes = ((MockClientHttpRequest) r).getBodyAsBytes();
            try { assertBody(bytes, sid, preset); assertSignature(bytes, r.getHeaders()::getFirst); }
            catch (Exception failure) { throw new AssertionError(failure); }
        }).andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{}", "{\"result\":null}", "{\"result\":[]}", "{\"result\":\"invalid\"}",
            "{\"result\":{}}", "{\"result\":{\"answer\":null,\"finishReason\":\"stop\"}}",
            "{\"result\":{\"answer\":\"\"}}", "{\"result\":{\"answer\":\"\",\"finishReason\":null}}",
            "{\"result\":{\"answer\":\"\",\"finishReason\":\" \"}}"})
    void ownedPresetRejectsEmptyNullMissingOrMalformedTwoHundredResponse(String response) throws Exception {
        channel(); expectInvoke("as_preset", true, response);
        var failure = assertThrows(AgentException.class,
                () -> gateway.invokeNonStream(7L, "alice", "trace_new03", "as_preset", request("as_preset")));
        assertEquals(AgentErrorCode.AGENT_MODEL_50202, failure.getCode());
        assertTrue(failure.getMessage().contains("invalid response protocol"));
        python.verify(); verify(providers).resolveForRequest(7L, null);
    }

    @Test
    void ownedPresetRejectsBodylessNoContentTwoXxInsteadOfReportingAnEmptyStop() throws Exception {
        channel();
        python.expect(requestTo("http://python.invalid/v1/agent/invoke"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NO_CONTENT));
        assertEquals(AgentErrorCode.AGENT_MODEL_50202, assertThrows(AgentException.class,
                () -> gateway.invokeNonStream(7L, "alice", "trace_new03", "as_preset", request("as_preset"))).getCode());
        python.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "complete answer"})
    void ownedPresetAcceptsCompleteExplicitStopIncludingALegalEmptyAnswer(String answer) throws Exception {
        channel();
        expectInvoke("as_preset", true, mapper.writeValueAsString(Map.of("result", Map.of("answer", answer, "finishReason", "stop"))));
        var returned = gateway.invokeNonStream(7L, "alice", "trace_new03", "as_preset", request("as_preset"));
        assertEquals(answer, ((Map<?, ?>) returned.get("result")).get("answer"));
        assertEquals("stop", ((Map<?, ?>) returned.get("result")).get("finishReason")); python.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{}"})
    void ownedLegacyRetainsEmptyNullAndMissingResultTwoHundredBehavior(String response) throws Exception {
        when(providers.resolveForRequest(7L, null)).thenReturn(Optional.empty());
        expectInvoke("as_legacy", false, response);
        assertTrue(gateway.invokeNonStream(7L, "alice", "trace_new03", "as_legacy", request("as_legacy")).isEmpty());
        python.verify();
    }

    @Test
    void legacyNoContentTwoXxStillReturnsItsExistingEmptyMap() throws Exception {
        when(providers.resolveForRequest(7L, null)).thenReturn(Optional.empty());
        python.expect(requestTo("http://python.invalid/v1/agent/invoke"))
                .andRespond(withStatus(org.springframework.http.HttpStatus.NO_CONTENT));
        assertTrue(gateway.invokeNonStream(7L, "alice", "trace_new03", "as_legacy", request("as_legacy")).isEmpty()); python.verify();
    }

    @Test
    void corruptForeignOrMissingSessionNeverReachesProviderOrPython() throws Exception {
        assertEquals(AgentErrorCode.AGENT_AUTHZ_40301, assertThrows(AgentException.class,
                () -> gateway.invokeNonStream(7L, "alice", "trace", "as_foreign", request("as_foreign"))).getCode());
        assertEquals(AgentErrorCode.AGENT_SYS_50001, assertThrows(AgentException.class,
                () -> gateway.invokeNonStream(7L, "alice", "trace", "as_corrupt", request("as_corrupt"))).getCode());
        assertEquals(AgentErrorCode.AGENT_SESSION_40401, assertThrows(AgentException.class,
                () -> gateway.streamPythonRaw(7L, "alice", "trace", "as_missing", request("as_missing"), new ByteArrayOutputStream())).getCode());
        ReflectionTestUtils.setField(gateway, "sessionService", null);
        assertEquals(AgentErrorCode.AGENT_AUTHZ_40301, assertThrows(AgentException.class,
                () -> gateway.invokeNonStream(7L, "alice", "trace", "as_preset", request("as_preset"))).getCode());
        verifyNoInteractions(providers); python.verify();
    }

    @Test
    void presetWithoutAccountModelRefusesCompleteAndStreamInsteadOfEnvOrMockFallback() throws Exception {
        when(providers.resolveForRequest(7L, null)).thenReturn(Optional.empty());
        assertEquals(AgentErrorCode.AGENT_PARAM_40001, assertThrows(AgentException.class,
                () -> gateway.invokeNonStream(7L, "alice", "trace", "as_preset", request("as_preset"))).getCode());
        var builder = mock(HttpClient.Builder.class, RETURNS_SELF); var client = mock(HttpClient.class);
        when(builder.build()).thenReturn(client);
        try (MockedStatic<HttpClient> clients = mockStatic(HttpClient.class)) {
            clients.when(HttpClient::newBuilder).thenReturn(builder);
            var output = new ByteArrayOutputStream();
            gateway.streamPythonRaw(7L, "alice", "trace", "as_preset", request("as_preset"), output);
            String wire = output.toString(StandardCharsets.UTF_8);
            assertTrue(wire.contains("\"reason\":\"CONFIG\""));
            assertTrue(wire.contains("\"finishReason\":\"error\""));
            assertFalse(wire.contains("event: delta"));
        }
        verifyNoInteractions(client); python.verify();
    }

    @Test
    void legacyInvokeOmitsSnapshotAndRetainsExistingProviderAndPayloadBehavior() throws Exception {
        when(providers.resolveForRequest(7L, null)).thenReturn(Optional.empty());
        python.expect(requestTo("http://python.invalid/v1/agent/invoke")).andExpect(r -> {
            try { assertBody(((MockClientHttpRequest) r).getBodyAsBytes(), "as_legacy", false); }
            catch (Exception failure) { throw new AssertionError(failure); }
            assertNull(r.getHeaders().getFirst("X-Model-Provider"));
        }).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        assertTrue(gateway.invokeNonStream(7L, "alice", "trace", "as_legacy", request("as_legacy")).isEmpty());
        python.verify();
    }

    private void expectFinished(String sid) {
        python.expect(requestTo("http://python.invalid/v1/agent/runs/pending")).andExpect(r -> {
            byte[] bytes = ((MockClientHttpRequest) r).getBodyAsBytes();
            try {
                assertEquals(sid, mapper.readTree(bytes).get("sessionId").textValue());
                assertSignature(bytes, r.getHeaders()::getFirst);
            } catch (Exception failure) { throw new AssertionError(failure); }
            assertNull(r.getHeaders().getFirst("X-Model-Provider"));
        }).andRespond(withSuccess("{\"runs\":[],\"finished\":[\"run_new03_001\"]}", MediaType.APPLICATION_JSON));
    }

    @Test
    void resumeCapturesActualSignedJsonAndFrozenPersonaAfterDirectoryEditDeletionAndCacheHandover() throws Exception {
        channel();
        var directory = mock(com.nexus.chat.repository.CompanionRoleRepository.class);
        var service = (AgentSessionService) ReflectionTestUtils.getField(gateway, "sessionService");
        ReflectionTestUtils.setField(service, "presetRoleRepository", directory);
        var edited = new com.nexus.chat.model.CompanionRole(); edited.setId(41L); edited.setUserId(7L);
        edited.setVersion(1L); edited.setName("edited directory persona"); edited.setTone("different"); edited.setActive(false);
        when(directory.findByIdAndUserId(41L, 7L)).thenReturn(Optional.of(edited));
        expectFinished("as_preset"); expectFinished("as_preset");
        var scope = request("as_preset").getAuthorizedScope();
        byte[] frames = ("event: meta\ndata: {\"deliveryMode\":\"handover\"}\n\n"
                + "event: delta\ndata: {\"text\":\"original answer\",\"replayed\":true}\n\n"
                + "event: done\ndata: {\"finishReason\":\"stop\",\"resumable\":false}\n\n").getBytes(StandardCharsets.UTF_8);
        var builder = mock(HttpClient.Builder.class, RETURNS_SELF); var client = mock(HttpClient.class);
        when(builder.build()).thenReturn(client);
        when(client.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any())).thenAnswer(i -> {
            HttpRequest sent = i.getArgument(0); byte[] bytes = bytesOf(sent); var body = mapper.readTree(bytes);
            assertEquals("/v1/agent/runs/resume/stream", sent.uri().getPath());
            assertEquals("POST", sent.method()); assertEquals(6, body.size());
            assertEquals("as_preset", body.get("sessionId").textValue());
            assertEquals("run_new03_001", body.get("runId").textValue());
            assertEquals("trace_resume", body.get("traceId").textValue());
            assertEquals(7L, body.at("/actor/userId").longValue()); assertEquals("alice", body.at("/actor/username").textValue());
            // Match the actual JSON-byte boundary: valueToTree retains LongNode while readTree uses IntNode for small IDs/versions.
            assertEquals(mapper.readTree(mapper.writeValueAsBytes(scope)), body.get("scope"));
            assertEquals(mapper.readTree(snapshot.toJson()), body.get("sessionPresetSnapshot"));
            assertEquals(6, body.get("sessionPresetSnapshot").size()); assertTrue(body.at("/sessionPresetSnapshot/tone").isNull());
            assertFalse(body.has("presetSnapshot")); assertFalse(body.has("session")); assertFalse(body.has("input")); assertFalse(body.has("options"));
            assertSignature(bytes, key -> sent.headers().firstValue(key).orElse(null));
            @SuppressWarnings("unchecked") HttpResponse<InputStream> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(200); when(response.body()).thenReturn(new ByteArrayInputStream(frames));
            return response;
        });
        try (MockedStatic<HttpClient> clients = mockStatic(HttpClient.class)) {
            clients.when(HttpClient::newBuilder).thenReturn(builder);
            for (int state = 0; state < 2; state++) {
                if (state == 1) when(directory.findByIdAndUserId(41L, 7L)).thenReturn(Optional.empty());
                var out = new ByteArrayOutputStream();
                gateway.resumePythonRaw(7L, "alice", "trace_resume", "as_preset", "run_new03_001", null, scope, out);
                assertArrayEquals(frames, out.toByteArray());
                assertEquals(snapshot, service.presetSnapshotForUser(7L, "as_preset"));
            }
        }
        verify(client, times(2)).send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any());
        verify(providers, times(2)).resolveForRequest(7L, null);
        verifyNoInteractions(directory); python.verify();
    }

    @Test
    void finishedPresetCacheCannotBypassCurrentAccountModelGate() throws Exception {
        expectFinished("as_preset");
        when(providers.resolveForRequest(7L, null)).thenReturn(Optional.empty());
        var builder = mock(HttpClient.Builder.class, RETURNS_SELF); var client = mock(HttpClient.class);
        when(builder.build()).thenReturn(client);
        var scope = request("as_preset").getAuthorizedScope();
        try (MockedStatic<HttpClient> clients = mockStatic(HttpClient.class)) {
            clients.when(HttpClient::newBuilder).thenReturn(builder);
            var out = new ByteArrayOutputStream();
            gateway.resumePythonRaw(7L, "alice", "trace_resume", "as_preset", "run_new03_001", null, scope, out);
            String wire = out.toString(StandardCharsets.UTF_8);
            assertTrue(wire.contains("\"reason\":\"CONFIG\"")); assertTrue(wire.contains("\"finishReason\":\"error\""));
            assertTrue(wire.contains("\"resumable\":true")); assertFalse(wire.contains("event: delta")); assertFalse(wire.contains("handover"));
        }
        verifyNoInteractions(client); verify(providers).resolveForRequest(7L, null); python.verify();
        assertEquals(snapshot, PresetSnapshot.fromJson(sessions.get("as_preset").getPresetSnapshotJson()));
        assertEquals(scope, request("as_preset").getAuthorizedScope());
    }

    @Test
    void unownedCorruptOrMismatchedResumeNeverTouchesLifecycleProviderOrPython() throws Exception {
        assertEquals(AgentErrorCode.AGENT_AUTHZ_40301, assertThrows(AgentException.class,
                () -> gateway.resumePythonRaw(7L, "alice", "trace", "as_foreign", "run_new03_001", null,
                        request("as_foreign").getAuthorizedScope(), new ByteArrayOutputStream())).getCode());
        assertEquals(AgentErrorCode.AGENT_SYS_50001, assertThrows(AgentException.class,
                () -> gateway.resumePythonRaw(7L, "alice", "trace", "as_corrupt", "run_new03_001", null,
                        request("as_corrupt").getAuthorizedScope(), new ByteArrayOutputStream())).getCode());
        assertEquals(AgentErrorCode.AGENT_AUTHZ_40301, assertThrows(AgentException.class,
                () -> gateway.resumePythonRaw(7L, "alice", "trace", "as_preset", "run_other_001", null,
                        request("as_preset").getAuthorizedScope(), new ByteArrayOutputStream())).getCode());
        verifyNoInteractions(providers); python.verify();
    }

    @Test
    void finishedLegacyResumeStillHandsOverWithoutSnapshotOrModelResolution() throws Exception {
        expectFinished("as_legacy");
        byte[] frames = "event: delta\ndata: {\"text\":\"legacy answer\",\"replayed\":true}\n\n".getBytes(StandardCharsets.UTF_8);
        var builder = mock(HttpClient.Builder.class, RETURNS_SELF); var client = mock(HttpClient.class);
        when(builder.build()).thenReturn(client);
        when(client.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any())).thenAnswer(i -> {
            HttpRequest sent = i.getArgument(0); byte[] bytes = bytesOf(sent); var body = mapper.readTree(bytes);
            assertEquals("/v1/agent/runs/resume/stream", sent.uri().getPath()); assertEquals(5, body.size());
            assertFalse(body.has("sessionPresetSnapshot")); assertFalse(body.has("presetSnapshot"));
            assertEquals("as_legacy", body.get("sessionId").textValue());
            assertFalse(sent.headers().firstValue("X-Model-Provider").isPresent());
            assertSignature(bytes, key -> sent.headers().firstValue(key).orElse(null));
            @SuppressWarnings("unchecked") HttpResponse<InputStream> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(200); when(response.body()).thenReturn(new ByteArrayInputStream(frames));
            return response;
        });
        try (MockedStatic<HttpClient> clients = mockStatic(HttpClient.class)) {
            clients.when(HttpClient::newBuilder).thenReturn(builder);
            var out = new ByteArrayOutputStream();
            gateway.resumePythonRaw(7L, "alice", "trace", "as_legacy", "run_new03_001", null,
                    request("as_legacy").getAuthorizedScope(), out);
            assertArrayEquals(frames, out.toByteArray());
        }
        verifyNoInteractions(providers); python.verify();
    }

    private static byte[] bytesOf(HttpRequest request) throws Exception {
        var bytes = new CompletableFuture<byte[]>(); var output = new ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer part) { byte[] chunk = new byte[part.remaining()]; part.get(chunk); output.writeBytes(chunk); }
            @Override public void onError(Throwable failure) { bytes.completeExceptionally(failure); }
            @Override public void onComplete() { bytes.complete(output.toByteArray()); }
        });
        return bytes.get(3, TimeUnit.SECONDS);
    }
}
