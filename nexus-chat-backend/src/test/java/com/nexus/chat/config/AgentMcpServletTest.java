package com.nexus.chat.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.agent.AgentToolFixture;
import com.nexus.chat.service.agent.tool.AgentToolRegistry;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.nexus.chat.agent.AgentToolFixture.CHAT;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import com.nexus.chat.controller.agent.AgentController;
import com.nexus.chat.dto.agent.AgentEnums;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.MessageReadStatus;
import com.nexus.chat.repository.*;
import com.nexus.chat.repository.agent.AgentScopeGrantRepository;
import com.nexus.chat.service.MessageRevisionService;
import com.nexus.chat.service.MessagePublicationService;
import com.nexus.chat.service.MessageSequenceService;
import com.nexus.chat.service.MessageWriteAuthorizationService;
import com.nexus.chat.service.FileAccessService;
import com.nexus.chat.model.agent.AgentRunRecord;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.agent.AgentRunRecordRepository;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.security.JwtTokenProvider;
import com.nexus.chat.service.MessageService;
import com.nexus.chat.service.AgentMessageDraftService;
import com.nexus.chat.service.agent.*;
import com.nexus.chat.service.agent.memory.AgentMemoryService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import java.io.OutputStream;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.time.LocalDateTime;
import java.util.Comparator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.web.client.RestTemplateBuilder;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.verifyNoInteractions;

/** JSON-RPC through the real MCP servlet and server, as wired by {@link AgentMcpConfig}. */
@ExtendWith(OutputCaptureExtension.class)
class AgentMcpServletTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AgentToolFixture fixture = AgentToolFixture.create();
    private final AgentMcpConfig config = new AgentMcpConfig();
    private final HttpServletStatelessServerTransport transport = config.agentMcpTransport();
    private final McpStatelessSyncServer server =
            config.agentMcpServer(transport, new AgentToolRegistry(List.of(fixture.service())));

    @AfterEach
    void close() {
        try { server.close(); }
        finally { SecurityContextHolder.clearContext(); }
    }

    private MockHttpServletResponse post(String body, Map<String, String> headers) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", AgentMcpConfig.MCP_PATH);
        request.setContentType("application/json");
        request.addHeader("Accept", "application/json, text/event-stream");
        headers.forEach(request::addHeader);
        try { var header=fixture.scopeHeader(Long.parseLong(headers.getOrDefault("X-Actor-User-Id",""))); if(header!=null&&!headers.containsKey("X-Agent-Scope")) request.addHeader("X-Agent-Scope",header); } catch(NumberFormatException ignored) { }
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        transport.service(request, response);
        return response;
    }

    private JsonNode rpc(String method, Object params, Map<String, String> headers) throws Exception {
        ObjectNode body = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", method);
        if (params != null) body.set("params", JSON.valueToTree(params));
        MockHttpServletResponse response = post(body.toString(), headers);
        assertEquals(200, response.getStatus(), response.getContentAsString(StandardCharsets.UTF_8));
        return JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode call(String tool, Map<String, Object> arguments, String actor) throws Exception {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", tool);
        params.put("arguments", arguments);
        JsonNode response = rpc("tools/call", params, actor == null ? Map.of() : Map.of("X-Actor-User-Id", actor));
        assertTrue(response.path("error").isMissingNode(), "tool failures must not be protocol errors: " + response);
        return response.path("result");
    }

    private static JsonNode toolError(JsonNode result) throws Exception {
        assertTrue(result.path("isError").asBoolean(), result.toString());
        return JSON.readTree(result.at("/content/0/text").asText());
    }

    @Test
    void initializeAndListExposeExactlyTheElevenReadOnlyTools() throws Exception {
        JsonNode init = rpc("initialize", Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of(),
                "clientInfo", Map.of("name", "test", "version", "1")), Map.of());
        assertEquals("nexus-agent-tools", init.at("/result/serverInfo/name").asText());
        assertFalse(init.at("/result/capabilities/tools").isMissingNode());

        List<String> names = new ArrayList<>();
        rpc("tools/list", null, Map.of()).at("/result/tools").forEach(tool -> names.add(tool.path("name").asText()));
        assertEquals(List.of("find_direct_chat_with_user", "find_user_by_username",
                "get_chat_coverage", "get_chat_history_page", "get_chat_message_part",
                "get_chat_profile", "get_message_by_id", "get_messages_from_anchor",
                "get_recent_messages", "get_user_profile", "list_my_chats"), names);
        assertFalse(names.contains("publish"), "writes are not tools");
    }

    @Test
    void aCallAnswersWithStructuredContentAndTheSameJsonAsText(CapturedOutput output) throws Exception {
        Logger audit = (Logger) LoggerFactory.getLogger(AgentToolRegistry.class);
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        audit.addAppender(events);
        try {
            assertTrue(audit.isInfoEnabled(), "Tool audit INFO events must be enabled");
            Map<String, Object> params = Map.of("name", "get_recent_messages", "arguments", Map.of("chat_id", 5));
            JsonNode result = rpc("tools/call", params, Map.of("X-Actor-User-Id", "7", "X-Trace-Id", "trace-42",
                    "traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01")).path("result");

            assertFalse(result.path("isError").asBoolean());
            JsonNode payload = result.path("structuredContent");
            assertEquals(5, payload.path("chatId").intValue());
            assertEquals(2, payload.path("messages").size());
            assertEquals("hello alice", payload.at("/messages/0/content").asText());
            assertEquals("bob", payload.at("/messages/0/senderName").asText());
            assertEquals(payload, JSON.readTree(result.at("/content/0/text").asText()));

            // Spring test contexts may rebind ConsoleAppender to an earlier capture
            // stream. Verify the real audit event rather than global stdout timing.
            String line = events.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.contains("agent tool call:")).findFirst().orElseThrow();
            assertTrue(line.contains("tool=get_recent_messages actor=7 traceId=trace-42 "
                    + "traceparent=00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01 tookMs="), line);
            assertTrue(line.endsWith("result=OK"), line);
            assertFalse(line.contains("hello alice"), "chat content does not belong in the log line");
        } finally {
            audit.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void identityIsTheHeaderAndNothingElse() throws Exception {
        assertEquals(1, call("list_my_chats", Map.of(), "7").at("/structuredContent/chats").size());
        assertEquals("@bob", call("list_my_chats", Map.of(), "7").at("/structuredContent/chats/0/name").asText());
        assertEquals("@alice", call("list_my_chats", Map.of(), "9").at("/structuredContent/chats/0/name").asText());
        assertEquals(0, call("list_my_chats", Map.of(), "8").at("/structuredContent/chats").size());
    }

    @Test
    void aNonMemberIsForbidden() throws Exception {
        JsonNode error = toolError(call("get_recent_messages", Map.of("chat_id", 5), "8"));
        assertEquals("FORBIDDEN", error.path("toolError").asText());
        assertEquals("FORBIDDEN", toolError(call("get_chat_profile", Map.of("chat_id", 5), "8")).path("toolError").asText());
        assertEquals("FORBIDDEN", toolError(call("get_message_by_id", Map.of("message_id", 101), "8")).path("toolError").asText());
        verify(fixture.messages(), never()).findByChatIdOrderByCreatedAtDesc(anyLong(), any(Pageable.class));
    }

    @Test
    void anActorSmuggledIntoTheArgumentsNeverChangesWhoIsAsking() throws Exception {
        // Carol (8) is not in chat 5; alice (7) is. Carol's request claims to be alice in every way a model could.
        for (String forged : List.of("actor", "actorUserId", "actor_user_id", "X-Actor-User-Id", "user_id")) {
            Map<String, Object> arguments = new LinkedHashMap<>();
            arguments.put("chat_id", 5);
            arguments.put(forged, 7);
            JsonNode result = call("get_recent_messages", arguments, "8");
            // Refused either by the schema (BAD_ARG) or, before any schema check, by the
            // scope authority. What must never happen is a read performed as alice.
            String code = toolError(result).path("toolError").asText();
            assertTrue(List.of("BAD_ARG", "FORBIDDEN").contains(code), forged + " -> " + code);
            assertTrue(result.path("structuredContent").isMissingNode() || result.path("structuredContent").isNull());
        }

        // With a legitimate grant, the smuggled identity field is rejected as a bad argument.
        JsonNode withScope = rpc("tools/call", Map.of("name", "get_recent_messages",
                "arguments", Map.of("chat_id", 5, "actorUserId", 7)),
                Map.of("X-Actor-User-Id", "7", "X-Agent-Scope", fixture.scopeHeader(7L))).path("result");
        assertEquals("BAD_ARG", toolError(withScope).path("toolError").asText());

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", "get_recent_messages");
        params.put("arguments", Map.of("chat_id", 5));
        params.put("_meta", Map.of("actorUserId", 7, "X-Actor-User-Id", "7"));
        JsonNode viaMeta = rpc("tools/call", params, Map.of("X-Actor-User-Id", "8")).path("result");
        assertEquals("FORBIDDEN", toolError(viaMeta).path("toolError").asText());

        verify(fixture.messages(), never()).findByChatIdOrderByCreatedAtDesc(anyLong(), any(Pageable.class));
        verify(fixture.members(), never()).existsByChatIdAndUserId(CHAT, 7L);
    }

    @Test
    void withoutAUsableActorHeaderNothingIsQueried() throws Exception {
        assertEquals("NO_ACTOR", toolError(call("get_recent_messages", Map.of("chat_id", 5), null)).path("toolError").asText());
        assertEquals("NO_ACTOR", toolError(call("list_my_chats", Map.of(), "alice")).path("toolError").asText());
        assertEquals("NO_ACTOR", toolError(call("get_user_profile", Map.of("user_id", 9), "0")).path("toolError").asText());
        assertEquals("NO_ACTOR", toolError(call("get_user_profile", Map.of("user_id", 9), "-7")).path("toolError").asText());
        verifyNoInteractions(fixture.members(), fixture.messages(), fixture.chats(), fixture.users());
    }

    @Test
    void notFoundAndBadArgumentsAreToolErrorsNotProtocolErrors() throws Exception {
        assertEquals("FORBIDDEN", toolError(call("get_user_profile", Map.of("user_id", 404), "7")).path("toolError").asText());
        assertEquals("NOT_FOUND", toolError(call("find_direct_chat_with_user", Map.of("username", "carol"), "7")).path("toolError").asText());
        assertEquals("BAD_ARG", toolError(call("find_user_by_username", Map.of("username", "@"), "7")).path("toolError").asText());
        assertEquals("BAD_ARG", toolError(call("get_recent_messages", Map.of("chat_id", "5"), "7")).path("toolError").asText());
        assertEquals("BAD_ARG", toolError(call("get_recent_messages", Map.of(), "7")).path("toolError").asText());
        assertEquals("BAD_ARG", toolError(call("list_my_chats", Map.of("type", "channel"), "7")).path("toolError").asText());
        assertEquals(9, call("find_user_by_username", Map.of("username", "@bob"), "7").at("/structuredContent/userId").intValue());
    }

    @Test
    void anUnknownToolIsAProtocolError() throws Exception {
        JsonNode response = rpc("tools/call", Map.of("name", "publish", "arguments", Map.of()), Map.of("X-Actor-User-Id", "7"));
        assertFalse(response.path("error").isMissingNode(), response.toString());
        assertTrue(response.path("result").isMissingNode());
    }

    @Test
    void theTransportInsistsOnJsonAndTheStreamableAcceptHeader() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", AgentMcpConfig.MCP_PATH);
        request.setContentType("application/json");
        request.setContent("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        transport.service(request, response);
        assertEquals(400, response.getStatus());
    }

    /** B2 SOURCE_ONLY / NOT RUN: real servlet/registry read path; no database/model execution. */
    private List<Message> anchoredRows() {
        var first = fixture.messages().findById(101L).orElseThrow();
        var second = fixture.messages().findById(102L).orElseThrow();
        first.setSequenceNumber(8L); first.setRevision(15L); second.setSequenceNumber(9L); second.setRevision(16L);
        when(fixture.messages().summaryEnd(eq(5L), eq(8L), eq(101L), any(), any(), any(Pageable.class))).thenReturn(List.of(second));
        when(fixture.messages().summaryRange(eq(5L), eq(8L), eq(101L), eq(9L), eq(102L), any(), any(), any(Pageable.class)))
                .thenReturn(List.of(first, second));
        clearInvocations(fixture.messages());
        return List.of(first, second);
    }

    @Test
    void realMcpServletReadsTheInclusiveSequenceRangeWithoutPublishing() throws Exception {
        anchoredRows();
        var result = call("get_messages_from_anchor", Map.of("chat_id", 5, "anchor_message_id", 101, "through_message_id", 102), "7");
        assertFalse(result.path("isError").asBoolean());
        var data = result.path("structuredContent");
        assertEquals(101L, data.at("/messages/0/messageId").longValue());
        assertEquals(102L, data.at("/messages/1/messageId").longValue());
        assertEquals(8L, data.at("/messages/0/sequenceNumber").longValue());
        assertEquals(15L, data.at("/messages/0/revision").longValue());
        assertTrue(data.path("complete").booleanValue()); assertEquals(2, data.path("messageCount").intValue());
        assertEquals(data, JSON.readTree(result.at("/content/0/text").textValue()));
        verify(fixture.messages()).summaryRange(eq(5L), eq(8L), eq(101L), eq(9L), eq(102L), any(), any(), any());
        verify(fixture.messages(), never()).save(any(Message.class));
        assertEquals("FORBIDDEN", toolError(call("get_messages_from_anchor", Map.of("chat_id", 5, "anchor_message_id", 101, "through_message_id", 102), "8")).path("toolError").textValue());
        assertEquals("BAD_ARG", toolError(call("get_messages_from_anchor", Map.of("chat_id", 5, "anchor_message_id", 101, "through_message_id", 102, "content", "client body"), "7")).path("toolError").textValue());
    }

    /** Actual controller -> actual Scope -> actual RunService -> actual bounded tool; synthetic repository + gateway wire only. */
    private final class SummaryControllerFixture {
        final String sid = "fixture_7";
        final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        final AgentRunRecordRepository records = mock(AgentRunRecordRepository.class);
        final AgentSessionRepository sessions = mock(AgentSessionRepository.class);
        final AgentMemoryService memory = mock(AgentMemoryService.class);
        final MessageService messages = mock(MessageService.class);
        final AgentMessageDraftService drafts = mock(AgentMessageDraftService.class);
        final AgentGatewayService gateway = mock(AgentGatewayService.class);
        final AgentToolService tools = fixture.service();
        final AgentScopeService scopes = (AgentScopeService) ReflectionTestUtils.getField(tools, "scopeService");
        final AgentRunService runs = new AgentRunService(mapper, records, sessions);
        final AgentSession owned = new AgentSession();
        final AgentController controller;
        final Map<String, AgentRunRecord> saved = new LinkedHashMap<>();
        final AtomicInteger serial = new AtomicInteger();
        final List<Message> rows = anchoredRows();
        boolean complete = true;
        String finishReason = "stop";
        java.util.function.Consumer<AgentSessionAndChatDtos.SessionChatRequest> beforeModel = request -> { };
        java.util.function.Consumer<AgentSessionAndChatDtos.SessionChatRequest> beforeDone = request -> { };

        SummaryControllerFixture() throws Exception {
            owned.setSessionId(sid); owned.setUserId(7L); owned.setTitle("Synthetic B2 owned session"); // Unbound Mode A is still restricted to this confirmed chat.
            when(sessions.findBySessionId(sid)).thenReturn(Optional.of(owned));
            when(sessions.findBySessionIdAndUserId(sid, 7L)).thenReturn(Optional.of(owned));
            when(sessions.save(any(AgentSession.class))).thenAnswer(call -> call.getArgument(0));
            when(records.existsByRunId(anyString())).thenAnswer(call -> saved.containsKey(call.getArgument(0)));
            when(records.saveAndFlush(any(AgentRunRecord.class))).thenAnswer(call -> {
                AgentRunRecord row = call.getArgument(0); if (row.getId() == null) row.setId((long) saved.size() + 1);
                saved.put(row.getRunId(), row); return row;
            });
            when(records.findByUserIdAndSessionIdAndRunId(anyLong(), anyString(), anyString())).thenAnswer(call -> {
                AgentRunRecord row = saved.get(call.getArgument(2));
                return row != null && row.getUserId().equals(call.getArgument(0)) && row.getSessionId().equals(call.getArgument(1)) ? Optional.of(row) : Optional.empty();
            });
            when(records.findByUserIdAndSessionIdOrderByStartedAtAscIdAsc(anyLong(), anyString())).thenAnswer(call -> saved.values().stream()
                    .filter(row -> row.getUserId().equals(call.getArgument(0)) && row.getSessionId().equals(call.getArgument(1))).toList());
            ReflectionTestUtils.setField(runs, "scopes", scopes); ReflectionTestUtils.setField(runs, "messageReferences", fixture.messages());
            var jwt = mock(JwtTokenProvider.class);
            when(jwt.getUserIdFromToken("synthetic-b2-jwt")).thenReturn(7L); when(jwt.getUsernameFromToken("synthetic-b2-jwt")).thenReturn("synthetic");
            controller = new AgentController(gateway, jwt, fixture.members(), fixture.messages(), memory,
                    new AgentSessionService(sessions, memory), runs, mock(AgentWorkspaceService.class));
            ReflectionTestUtils.setField(controller, "scopeService", scopes);
            ReflectionTestUtils.setField(controller, "messageService", messages); ReflectionTestUtils.setField(controller, "messageDrafts", drafts);
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(7L, "synthetic", List.of()));
            doAnswer(call -> {
                AgentSessionAndChatDtos.SessionChatRequest request = call.getArgument(4); OutputStream out = call.getArgument(5);
                assertEquals(AgentEnums.OperationType.CHAT_SUMMARY, request.getOperationType());
                assertEquals(List.of(101L, 102L), request.getRequiredMessageIds(), "end came from Java's actual summaryEnd read, not the client");
                assertFalse(request.getInput().contains("CLIENT_BODY_IGNORED"));
                assertNull(request.getReplyToMessageId());
                beforeModel.accept(request);
                var scope = request.getAuthorizedScope();
                Map<String, Object> body;
                try (var ignored = AgentScopeService.runtime(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(mapper.writeValueAsBytes(scope)))) {
                    body = tools.getMessagesFromAnchor(7L, 5L, 101L, 102L);
                }
                Map<String, Object> receipt = new LinkedHashMap<>();
                for (String key : List.of("schemaVersion", "chatId", "scopeKey", "anchor", "through", "references", "messageCount", "complete")) receipt.put(key, body.get(key));
                receipt.put("payloadHash", digest(mapper.writeValueAsString(body)));
                String answer = "真实区间摘要：hi bob / hello alice";
                List<Map<String, Object>> sources = new ArrayList<>();
                for (Object raw : (List<?>) body.get("references")) {
                    Map<?, ?> reference = (Map<?, ?>) raw; Map<String, Object> source = new LinkedHashMap<>();
                    reference.forEach((key, value) -> source.put(String.valueOf(key), value));
                    source.put("id", "M" + reference.get("messageId")); source.put("kind", "message"); source.put("chatId", 5L); sources.add(source);
                }
                var args = Map.of("chat_id", 5L, "anchor_message_id", 101L, "through_message_id", 102L);
                var artifact = Map.of("id", "summary-" + request.getRunId(), "runId", request.getRunId(), "kind", "file", "language", "markdown",
                        "name", "chat-summary-101.md", "content", answer, "sha256", digest(answer), "callIds", List.of("summary-range-read"),
                        "sourceIds", sources.stream().map(item -> item.get("id")).toList());
                int sequence = 0;
                frame(out, request.getRunId(), ++sequence, "meta", Map.of("scope", scope, "provider", "synthetic", "model", "synthetic-model"));
                frame(out, request.getRunId(), ++sequence, "tool_call", Map.of("toolName", "get_messages_from_anchor", "args", args,
                        "callId", "summary-range-read", "nodeId", "tool-summary-range-read", "agentId", "assistant"));
                frame(out, request.getRunId(), ++sequence, "tool_result", Map.of("toolName", "get_messages_from_anchor", "status", "SUCCESS", "result", receipt,
                        "callId", "summary-range-read", "nodeId", "tool-summary-range-read", "agentId", "assistant"));
                frame(out, request.getRunId(), ++sequence, "sources", Map.of("items", sources));
                frame(out, request.getRunId(), ++sequence, "delta", Map.of("text", answer));
                if (complete) {
                    beforeDone.accept(request);
                    if ("stop".equals(finishReason)) frame(out, request.getRunId(), ++sequence, "artifact", Map.of("artifact", artifact));
                    else frame(out, request.getRunId(), ++sequence, "error", Map.of("scope", "run", "code", "SYNTHETIC_MODEL_ERROR", "message", "Synthetic boundary, not a real model invocation"));
                    frame(out, request.getRunId(), ++sequence, "done", Map.of("finishReason", finishReason));
                }
                return null;
            }).when(gateway).streamPythonRaw(eq(7L), anyString(), anyString(), eq(sid), any(), any());
        }
        AgentSessionAndChatDtos.SessionChatRequest request() {
            var request = new AgentSessionAndChatDtos.SessionChatRequest();
            request.setOperationType(AgentEnums.OperationType.CHAT_SUMMARY); request.setInput("CLIENT_BODY_IGNORED: fake body/date/author");
            request.setSourceMessageId(101L); request.setRunId("run_b2_summary_" + serial.incrementAndGet());
            request.setExpectedBindingVersion(1L); request.setScopeConfirmed(true); request.setScopeSelection(scopes.get(7L, sid).selection());
            request.setProviderId(42L); request.setOptions(new AgentSessionAndChatDtos.Options());
            var chat = new AgentSessionAndChatDtos.ChatContext(); chat.setChatId(5L); request.setChatContext(chat); return request;
        }
        MockHttpServletRequest http() {
            var http = new MockHttpServletRequest(); http.addHeader("Authorization", "Bearer synthetic-b2-jwt"); return http;
        }
        void frame(OutputStream out, String run, int sequence, String name, Map<String, Object> fields) throws Exception {
            var data = new LinkedHashMap<>(fields); data.put("runId", run); data.put("attemptId", "synthetic_b2_attempt");
            data.put("runtimeContractVersion", 1); data.put("sequence", sequence); data.put("at", sequence);
            out.write(("event: " + name + "\ndata: " + mapper.writeValueAsString(data) + "\n\n").getBytes(StandardCharsets.UTF_8));
        }
        String digest(String value) throws Exception {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        }
        Map<String, Object> run(String runId) {
            return runs.list(7L, sid).stream().filter(item -> runId.equals(item.get("runId"))).findFirst().orElseThrow();
        }
        Map<String, Object> generate() throws Exception {
            var request = request(); var response = new MockHttpServletResponse();
            controller.chatStream(sid, request, null, http(), response);
            assertEquals(200, response.getStatus());
            return controller.listRuns(sid, http()).getBody().getData().get("runs") instanceof List<?> list
                    ? (Map<String, Object>) list.get(list.size() - 1) : Map.of();
        }
    }

    /** Synthetic LEFT JOIN projection over actual message/status objects, not a replacement read algorithm. */
    private record SummaryReadFact(Message row, MessageReadStatus status) implements MessageRepository.ReadFact {
        public Long getMessageId() { return row.getId(); }
        public Long getSequenceNumber() { return row.getSequenceNumber(); }
        public Long getSenderId() { return row.getSenderId(); }
        public Long getReadStatusId() { return status == null ? null : status.getId(); }
        public Boolean getIsRead() { return status == null ? null : status.getIsRead(); }
    }

    /** Original read service -> current Scope -> original controller/run -> actual gateway body -> original bounded tool/SSE. */
    private final class UnreadControllerFixture {
        final SummaryControllerFixture base = new SummaryControllerFixture();
        final ChatMember member = new ChatMember();
        final MessageReadStatusRepository statuses = mock(MessageReadStatusRepository.class);
        final MessageRevisionService revisions = mock(MessageRevisionService.class);
        final MessagePublicationService publication = mock(MessagePublicationService.class);
        final MessageWriteAuthorizationService writeGrants = mock(MessageWriteAuthorizationService.class);
        final java.util.concurrent.atomic.AtomicLong revision = new java.util.concurrent.atomic.AtomicLong(20);
        final Map<Long, Message> rows = new LinkedHashMap<>();
        final Map<Long, MessageReadStatus> readRows = new LinkedHashMap<>();
        final List<MessageRepository.ReadFact> facts = new ArrayList<>();
        final List<Map<String, Object>> wireBodies = new ArrayList<>();
        final AgentProviderService wireProviders = mock(AgentProviderService.class);
        final AgentGatewayService wireGateway = new AgentGatewayService(base.mapper, new RestTemplateBuilder(), wireProviders);
        final AgentScopeGrantRepository grants = (AgentScopeGrantRepository) ReflectionTestUtils.getField(base.scopes, "grants");
        final Map<String, com.nexus.chat.model.agent.AgentScopeGrant> scopeRows = new LinkedHashMap<>();
        ScopeDtos.SummaryScopeAuthorization confirmation;
        final MessageService reader;
        AgentSessionAndChatDtos.SessionChatRequest selected;
        Runnable afterRange = () -> { };
        String wire;

        UnreadControllerFixture() throws Exception {
            member.setChatId(5L); member.setUserId(7L); member.setUnreadCount(1);
            when(fixture.members().findByChatIdAndUserId(5L, 7L)).thenReturn(Optional.of(member));
            when(fixture.members().lockReadMember(5L, 7L)).thenReturn(Optional.of(member));
            when(revisions.current()).thenAnswer(call -> revision.get());
            reader = new MessageService(fixture.messages(), fixture.users(), fixture.members(), statuses,
                    mock(FileUploadRepository.class), mock(MessageSequenceService.class), mock(MessageReactionRepository.class),
                    mock(MessageDeliveryStatusRepository.class), mock(MessageEditHistoryRepository.class), mock(FileAccessService.class),
                    revisions, publication, fixture.chats());
            ReflectionTestUtils.setField(reader, "messageDrafts", base.drafts); ReflectionTestUtils.setField(reader, "writeAuthorizations", writeGrants);
            ReflectionTestUtils.setField(base.runs, "readMembers", fixture.members()); ReflectionTestUtils.setField(base.runs, "readRevisions", revisions);
            var prefix = message(100L, 7L, 9L); register(prefix, true);
            register(base.rows.get(0), null); // Current USER's own row has only the existing implicit read evidence.
            var agent = base.rows.get(1); agent.setSenderId(null); agent.setSequenceNumber(8L); register(agent, false);
            when(fixture.messages().readFacts(5L, 7L)).thenAnswer(call -> List.copyOf(facts));
            when(fixture.messages().summaryEnd(eq(5L), anyLong(), anyLong(), any(), any(), any(Pageable.class))).thenAnswer(call -> scoped(call.getArgument(3), call.getArgument(4)).stream()
                    .filter(row -> after(row, call.getArgument(1), call.getArgument(2))).sorted(order().reversed()).limit(call.<Pageable>getArgument(5).getPageSize()).toList());
            when(fixture.messages().summaryRange(eq(5L), anyLong(), anyLong(), anyLong(), anyLong(), any(), any(), any(Pageable.class))).thenAnswer(call -> {
                var result = scoped(call.getArgument(5), call.getArgument(6)).stream()
                        .filter(row -> after(row, call.getArgument(1), call.getArgument(2)) && before(row, call.getArgument(3), call.getArgument(4)))
                        .sorted(order()).limit(call.<Pageable>getArgument(7).getPageSize()).toList();
                afterRange.run(); return result;
            });
            var original = base.mapper.readValue(java.util.Base64.getUrlDecoder().decode(fixture.scopeHeader(7L)), ScopeDtos.AuthorizedScope.class);
            var prior = grants.findById(original.grantId()).orElseThrow(); scopeRows.put(prior.grantId, prior);
            when(grants.findById(anyString())).thenAnswer(call -> Optional.ofNullable(scopeRows.get(call.getArgument(0))));
            when(grants.findBySessionId(anyString())).thenAnswer(call -> scopeRows.values().stream()
                    .filter(row -> row.sessionId.equals(call.getArgument(0))).toList());
            when(grants.findBySessionIdAndRunId(anyString(), any())).thenAnswer(call -> scopeRows.values().stream()
                    .filter(row -> row.sessionId.equals(call.getArgument(0)) && java.util.Objects.equals(row.runId, call.getArgument(1))).toList());
            doAnswer(call -> {
                com.nexus.chat.model.agent.AgentScopeGrant row = call.getArgument(0); scopeRows.put(row.grantId, row); return row;
            }).when(grants).saveAndFlush(any(com.nexus.chat.model.agent.AgentScopeGrant.class));
            doAnswer(call -> {
                com.nexus.chat.model.agent.AgentScopeGrant row = call.getArgument(0); scopeRows.put(row.grantId, row); return row;
            }).when(grants).save(any(com.nexus.chat.model.agent.AgentScopeGrant.class));
            base.beforeModel = request -> {
                selected = request;
                assertNotNull(confirmation); assertEquals(confirmation.scope(), request.getAuthorizedScope());
                Map<String, Object> body = ReflectionTestUtils.invokeMethod(wireGateway, "buildInvokeBody", 7L, "synthetic", "trace", base.sid, request);
                wireBodies.add(body); var input = (Map<?, ?>) body.get("input");
                assertEquals(java.util.Set.of("text", "chatId", "requiredMessageIds", "targetMessageId"), input.keySet());
                assertEquals(List.of(101L, 102L), input.get("requiredMessageIds")); assertEquals(101L, input.get("targetMessageId"));
                for (String key : List.of("readWatermark", "readCursor", "origin", "summaryContext", "references", "confirmed", "writeAuthorization")) assertFalse(input.containsKey(key), key);
                assertEquals(request.getAuthorizedScope().grantId(), grants.findById(request.getAuthorizedScope().grantId()).orElseThrow().grantId);
            };
        }
        Message message(Long id, Long sequence, Long sender) {
            var row = new Message(); row.setId(id); row.setChatId(5L); row.setSequenceNumber(sequence); row.setRevision(15L);
            row.setSenderId(sender); row.setCreatedAt(LocalDateTime.of(2026, 11, 20, 9, 30)); row.setContent("Synthetic row " + id);
            row.setMessageType(Message.MessageType.text); row.setIsRecalled(false); return row;
        }
        void register(Message row, Boolean read) {
            rows.put(row.getId(), row);
            MessageReadStatus status = null;
            if (read != null) { status = new MessageReadStatus(); status.setId(row.getId() + 1000); status.setMessageId(row.getId()); status.setUserId(7L); status.setIsRead(read); readRows.put(row.getId(), status); }
            facts.add(new SummaryReadFact(row, status));
            when(fixture.messages().findById(row.getId())).thenReturn(Optional.of(row));
            var attribution = mock(MessageRepository.ScopeAttribution.class);
            when(attribution.getChatId()).thenAnswer(call -> row.getChatId()); when(attribution.getCreatedAt()).thenAnswer(call -> row.getCreatedAt());
            when(fixture.messages().findScopeAttribution(row.getId())).thenReturn(Optional.of(attribution));
        }
        Comparator<Message> order() { return Comparator.comparing(Message::getSequenceNumber).thenComparing(Message::getId); }
        boolean after(Message row, long sequence, long id) { return row.getSequenceNumber() > sequence || row.getSequenceNumber() == sequence && row.getId() >= id; }
        boolean before(Message row, long sequence, long id) { return row.getSequenceNumber() < sequence || row.getSequenceNumber() == sequence && row.getId() <= id; }
        List<Message> scoped(LocalDateTime from, LocalDateTime to) {
            return rows.values().stream().filter(row -> row.getSequenceNumber() != null && row.getChatId().equals(5L)
                    && (from == null || !row.getCreatedAt().isBefore(from)) && (to == null || row.getCreatedAt().isBefore(to))).toList();
        }
        AgentSessionAndChatDtos.SessionChatRequest request() {
            var request = new AgentSessionAndChatDtos.SessionChatRequest(); request.setOperationType(AgentEnums.OperationType.CHAT_SUMMARY);
            request.setSummarySource(AgentSessionAndChatDtos.SummarySource.READ_WATERMARK); request.setRunId("run_d_unread_" + base.serial.incrementAndGet());
            request.setExpectedBindingVersion(base.scopes.get(7L, base.sid).bindingVersion()); request.setProviderId(42L);
            request.setOptions(new AgentSessionAndChatDtos.Options()); var chat = new AgentSessionAndChatDtos.ChatContext(); chat.setChatId(5L); request.setChatContext(chat);
            return request;
        }
        ScopeDtos.SummaryScopeAuthorization confirm(AgentSessionAndChatDtos.SessionChatRequest request) {
            var response = base.controller.confirmSummaryScope(base.sid, new ScopeDtos.SummaryScopeRequest(request.getChatContext().getChatId(),
                    request.getExpectedBindingVersion(), request.getRunId(), ScopeDtos.SummaryScopeConsent.CONFIRM_CURRENT_READ_SCOPE), base.http());
            assertEquals(200, response.getStatusCode().value()); assertNotNull(response.getBody());
            confirmation = response.getBody().getData(); assertEquals(request.getRunId(), confirmation.runId());
            assertEquals(request.getExpectedBindingVersion().longValue(), confirmation.scope().bindingVersion()); return confirmation;
        }
        Map<String, Object> generate() throws Exception {
            var request = request(); confirm(request); var response = new MockHttpServletResponse();
            base.controller.chatStream(base.sid, request, null, base.http(), response); wire = response.getContentAsString();
            assertEquals(1, wire.lines().filter(line -> line.equals("event: summary_context")).count());
            return base.run(request.getRunId());
        }
        void threeRows() {
            rows.get(102L).setSequenceNumber(9L); register(message(103L, 8L, 9L), false); member.setUnreadCount(2);
        }
        void rangeCount(int count) {
            facts.clear(); readRows.clear(); rows.clear();
            register(message(100L, 7L, 9L), true); register(message(101L, 8L, 9L), false);
            for (int i = 0; i < count - 2; i++) register(message(103L + i, 9L + i, 7L), null);
            register(message(102L, 8L + count, null), false); member.setUnreadCount(2);
        }
        void moveWatermark() { readRows.values().forEach(row -> row.setIsRead(true)); member.setUnreadCount(0); revision.incrementAndGet(); }
        void mutatePayload(String runId, java.util.function.Consumer<Map<String, Object>> change) throws Exception {
            var record = base.saved.get(runId); Map<String, Object> payload = base.mapper.readValue(record.getPayloadJson(), Map.class);
            change.accept(payload); record.setPayloadJson(base.mapper.writeValueAsString(payload));
        }
        RuntimeException controlled(org.junit.jupiter.api.function.Executable action) {
            var failure = assertThrows(RuntimeException.class, action);
            if (failure instanceof AgentException agent)
                assertTrue(java.util.Set.of(AgentErrorCode.AGENT_PARAM_40001, AgentErrorCode.AGENT_AUTHZ_40301, AgentErrorCode.AGENT_SESSION_40401).contains(agent.getCode()), failure.toString());
            else if (failure instanceof org.springframework.web.server.ResponseStatusException status)
                assertTrue(java.util.Set.of(400, 401, 403, 409).contains(status.getStatusCode().value()), failure.toString());
            else if (failure instanceof com.nexus.chat.service.agent.tool.AgentToolException tool)
                assertNotEquals(com.nexus.chat.service.agent.tool.AgentToolException.Code.INTERNAL, tool.getCode());
            else fail("Expected a controlled refusal, not an incidental exception: " + failure);
            return failure;
        }
        void noWrites() {
            verifyNoInteractions(statuses, publication, writeGrants, base.messages, base.drafts, base.memory, wireProviders);
            verify(revisions, never()).advance(); verify(fixture.messages(), never()).save(any(Message.class)); verify(fixture.messages(), never()).saveAll(any());
            verify(fixture.members(), never()).save(any(ChatMember.class)); verify(fixture.members(), never()).resetUnreadCount(anyLong(), anyLong());
            assertTrue(base.saved.values().stream().noneMatch(row -> row.getPayloadJson().contains("m3ReplyContext") || row.getPayloadJson().contains("writeAuthorization")));
        }
        void unavailable(String runId) {
            var stale = base.run(runId); assertEquals("unavailable", stale.get("scopeState")); assertEquals("READ_WATERMARK", stale.get("summarySource"));
            for (String key : List.of("answer", "artifacts", "sources", "toolCalls", "summaryContext")) assertFalse(stale.containsKey(key), key);
            controlled(() -> base.runs.findArtifact(7L, base.sid, "summary-" + runId)); noWrites();
        }
    }

    @Test
    void independentScopeControllerCreatesTheFirstRealGrantWithoutRunningAModelOrTouchingReadState() throws Exception {
        var test = new UnreadControllerFixture(); test.scopeRows.clear();
        var before = test.reader.getReadState(5L, 7L); var request = test.request();
        var bindingOnly = test.base.controller.getScope(test.base.sid, test.base.http()).getBody().getData();
        assertTrue(test.scopeRows.isEmpty()); assertEquals(request.getExpectedBindingVersion().longValue(), bindingOnly.bindingVersion());
        assertEquals(409, assertInstanceOf(org.springframework.web.server.ResponseStatusException.class,
                test.controlled(() -> test.base.controller.chatStream(test.base.sid, request, null, test.base.http(), new MockHttpServletResponse()))).getStatusCode().value());
        assertTrue(test.scopeRows.isEmpty()); verifyNoInteractions(test.base.gateway);
        clearInvocations(fixture.messages(), test.revisions, test.grants);
        var confirmed = test.confirm(request); assertEquals(1, test.scopeRows.size());
        assertEquals(List.of(5L), confirmed.scope().chatIds()); assertEquals(List.of(9L), confirmed.scope().contactUserIds());
        assertEquals(test.base.scopes.get(7L, test.base.sid), confirmed.binding());
        assertEquals(confirmed.binding().selection().timeRange(), confirmed.scope().timeRange());
        assertEquals(confirmed.runId(), confirmed.scope().runId()); assertEquals(test.base.sid, confirmed.scope().sessionId());
        assertEquals(7L, confirmed.scope().actorUserId()); assertEquals(1L, confirmed.scope().authorizationVersion());
        assertEquals(confirmed.scope().grantId(), java.util.UUID.fromString(confirmed.scope().grantId()).toString());
        assertEquals(confirmed, test.confirm(request));
        assertEquals(confirmed.scope(), test.base.scopes.authorizeCurrentSummary(7L, test.base.sid, request.getRunId(), 5L, 1L));
        verify(test.grants, times(1)).saveAndFlush(any()); verify(test.grants, never()).save(any());
        verify(fixture.messages(), never()).readFacts(anyLong(), anyLong()); verifyNoInteractions(test.revisions, test.base.gateway);
        assertTrue(test.base.saved.isEmpty()); assertTrue(test.wireBodies.isEmpty());
        assertEquals(before, test.reader.getReadState(5L, 7L)); test.noWrites();
        var mapping = AgentController.class.getMethod("confirmSummaryScope", String.class, ScopeDtos.SummaryScopeRequest.class,
                jakarta.servlet.http.HttpServletRequest.class).getAnnotation(org.springframework.web.bind.annotation.PostMapping.class);
        assertEquals(List.of("/sessions/{sessionId}/summary-scope"), List.of(mapping.value()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"consent", "run", "version", "chat", "session", "owner", "reader", "agentReader", "noUser", "member", "binding"})
    void independentScopeControllerRejectsConsentIdentityChatMembershipAndVersionBeforeAnyGrant(String change) throws Exception {
        var test = new UnreadControllerFixture(); test.scopeRows.clear();
        var readRequest = test.request(); String sid = test.base.sid;
        var body = new ScopeDtos.SummaryScopeRequest(5L, 1L, readRequest.getRunId(), ScopeDtos.SummaryScopeConsent.CONFIRM_CURRENT_READ_SCOPE);
        switch (change) {
            case "consent" -> body = new ScopeDtos.SummaryScopeRequest(5L, 1L, readRequest.getRunId(), null);
            case "run" -> body = new ScopeDtos.SummaryScopeRequest(5L, 1L, "bad run", ScopeDtos.SummaryScopeConsent.CONFIRM_CURRENT_READ_SCOPE);
            case "version" -> body = new ScopeDtos.SummaryScopeRequest(5L, 2L, readRequest.getRunId(), ScopeDtos.SummaryScopeConsent.CONFIRM_CURRENT_READ_SCOPE);
            case "chat" -> body = new ScopeDtos.SummaryScopeRequest(202L, 1L, readRequest.getRunId(), ScopeDtos.SummaryScopeConsent.CONFIRM_CURRENT_READ_SCOPE);
            case "session" -> sid = "as_other_owner";
            case "owner" -> test.base.owned.setUserId(8L);
            case "reader" -> SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(8L, "synthetic", List.of()));
            case "agentReader" -> SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(com.nexus.chat.model.ActorRef.agent("helper"), "synthetic", List.of()));
            case "noUser" -> SecurityContextHolder.clearContext();
            case "member" -> when(fixture.members().existsByChatIdAndUserId(5L, 7L)).thenReturn(false);
            case "binding" -> { var old = test.base.scopes.get(7L, sid); test.base.scopes.update(7L, sid, new ScopeDtos.Update(old.bindingVersion(), old.selection())); }
            default -> fail(change);
        }
        String session = sid; var request = body;
        var failure = test.controlled(() -> test.base.controller.confirmSummaryScope(session, request, test.base.http()));
        if ("consent".equals(change) || "run".equals(change)) assertEquals(400, assertInstanceOf(org.springframework.web.server.ResponseStatusException.class, failure).getStatusCode().value());
        if ("version".equals(change) || "binding".equals(change)) assertEquals(409, assertInstanceOf(org.springframework.web.server.ResponseStatusException.class, failure).getStatusCode().value());
        if ("session".equals(change)) assertEquals(AgentErrorCode.AGENT_SESSION_40401, assertInstanceOf(AgentException.class, failure).getCode());
        assertTrue(test.scopeRows.isEmpty()); assertTrue(test.base.saved.isEmpty()); assertTrue(test.wireBodies.isEmpty());
        verify(test.grants, never()).saveAndFlush(any()); verify(test.grants, never()).save(any()); verifyNoInteractions(test.base.gateway); test.noWrites();
    }

    @Test
    void actualSummaryScopeHttpBindingRejectsUnknownClaimsAndMissingConsentWithoutAnImplicitGrant() throws Exception {
        var test = new UnreadControllerFixture(); test.scopeRows.clear();
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(test.base.controller)
                .setControllerAdvice(new com.nexus.chat.exception.agent.AgentExceptionHandler()).build();
        var payload = test.base.mapper.createObjectNode().put("chatId", 5L).put("expectedBindingVersion", 1L)
                .put("runId", "run_http_read_scope").put("consent", "CONFIRM_CURRENT_READ_SCOPE");
        for (String key : List.of("uid", "userId", "reader", "selection", "scopeSelection", "timeRange", "upper", "readWatermark", "readCursor", "scope",
                "scopeConfirmed", "confirmed", "input", "throughMessageId", "upperSequence", "writeGrant", "writeAuthorization")) {
            var invalid = payload.deepCopy(); invalid.put(key, "client claim");
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/agent/sessions/{sid}/summary-scope", test.base.sid)
                    .header("Authorization", test.base.http().getHeader("Authorization")).contentType("application/json").content(invalid.toString()))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
        }
        var noConsent = payload.deepCopy(); noConsent.remove("consent");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/agent/sessions/{sid}/summary-scope", test.base.sid)
                .header("Authorization", test.base.http().getHeader("Authorization")).contentType("application/json").content(noConsent.toString()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
        assertTrue(test.scopeRows.isEmpty()); verify(test.grants, never()).saveAndFlush(any()); verify(test.grants, never()).save(any());
        assertEquals(1, test.member.getUnreadCount()); verifyNoInteractions(test.base.gateway); test.noWrites();
    }

    @Test
    void currentScopeConfirmationDoesNotFallbackAfterRevocationAndReadUsesOnlyItsFixedRun() throws Exception {
        var test = new UnreadControllerFixture(); test.scopeRows.clear(); var request = test.request();
        var confirmed = test.confirm(request); clearInvocations(test.grants);
        assertEquals(409, assertInstanceOf(org.springframework.web.server.ResponseStatusException.class,
                test.controlled(() -> test.base.scopes.authorizeCurrentSummary(7L, test.base.sid, "run_other_unconfirmed", 5L, 1L))).getStatusCode().value());
        test.base.scopes.revokeSession(7L, test.base.sid); clearInvocations(test.grants);
        assertEquals(403, assertInstanceOf(org.springframework.web.server.ResponseStatusException.class,
                test.controlled(() -> test.confirm(request))).getStatusCode().value());
        test.controlled(() -> test.base.controller.chatStream(test.base.sid, request, null, test.base.http(), new MockHttpServletResponse()));
        assertEquals(1, test.scopeRows.size()); assertEquals(confirmed.scope().grantId(), test.scopeRows.values().iterator().next().grantId);
        verify(test.grants, never()).saveAndFlush(any()); verify(test.grants, never()).save(any());
        verifyNoInteractions(test.base.gateway); assertTrue(test.base.saved.isEmpty()); test.noWrites();
    }

    @Test
    void controllerConfirmationBindingRaceIs409BeforeCreatingAReadGrant() throws Exception {
        var test = new UnreadControllerFixture(); test.scopeRows.clear(); var request = test.request();
        var bindings = (com.nexus.chat.repository.agent.AgentScopeBindingRepository) ReflectionTestUtils.getField(test.base.scopes, "bindings");
        var row = bindings.lockBySessionId(test.base.sid).orElseThrow(); var locks = new AtomicInteger();
        when(bindings.lockBySessionId(test.base.sid)).thenAnswer(call -> { if (locks.incrementAndGet() == 2) row.bindingVersion++; return Optional.of(row); });
        assertEquals(409, assertInstanceOf(org.springframework.web.server.ResponseStatusException.class,
                test.controlled(() -> test.confirm(request))).getStatusCode().value());
        assertTrue(test.scopeRows.isEmpty()); verify(test.grants, never()).saveAndFlush(any()); verify(test.grants, never()).save(any());
        assertTrue(test.base.saved.isEmpty()); verifyNoInteractions(test.base.gateway); test.noWrites();
    }

    @Test
    void explicitUnreadCommandUsesTheFirstStableIdAfterTheProvenPrefixIncludingUserAndNullAgentSiblings() throws Exception {
        var test = new UnreadControllerFixture(); var before = test.reader.getReadState(5L, 7L);
        assertEquals(MessageService.ReadProof.PROVEN, before.proof()); assertEquals(7L, before.readWatermark()); assertEquals(1L, before.unreadCount());
        assertTrue(test.wireBodies.isEmpty()); verifyNoInteractions(test.base.gateway);
        var run = test.generate(); assertEquals("done", run.get("status")); assertEquals("available", run.get("scopeState"));
        var context = (Map<?, ?>) run.get("summaryContext"); var cursor = (Map<?, ?>) context.get("readCursor");
        assertEquals(1, ((Number) context.get("schemaVersion")).intValue()); assertEquals("READ_WATERMARK", context.get("origin"));
        assertEquals(Map.of("type", "USER", "id", "7"), cursor.get("reader")); assertEquals(7L, ((Number) cursor.get("readWatermark")).longValue());
        assertEquals(before.readThrough().messageId().longValue(), ((Number) ((Map<?, ?>) cursor.get("readThrough")).get("messageId")).longValue());
        assertEquals(test.selected.getAuthorizedScope().grantId(), cursor.get("grantId"));
        assertEquals(101L, ((Number) ((Map<?, ?>) context.get("anchor")).get("messageId")).longValue());
        assertEquals(8L, ((Number) ((Map<?, ?>) context.get("anchor")).get("sequenceNumber")).longValue());
        assertEquals(102L, ((Number) ((Map<?, ?>) context.get("through")).get("messageId")).longValue());
        assertEquals(List.of(101L, 102L), ((List<?>) context.get("references")).stream().map(ref -> ((Number) ((Map<?, ?>) ref).get("messageId")).longValue()).toList());
        assertEquals(context, test.base.runs.findArtifact(7L, test.base.sid, "summary-" + run.get("runId")).get("summaryContext"));
        assertEquals(before, test.reader.getReadState(5L, 7L)); assertEquals(1, test.member.getUnreadCount());
        assertNull(test.rows.get(102L).getSenderId()); assertFalse(test.readRows.get(102L).getIsRead()); assertEquals(7L, test.rows.get(101L).getSenderId());
        assertEquals(1, test.wireBodies.size()); test.noWrites();
    }

    @Test
    void anAlreadyReadForeignSiblingStillAnchorsTheFirstSequenceAfterTheFullyReadPrefix() throws Exception {
        var test = new UnreadControllerFixture(); var sibling = test.rows.get(101L); sibling.setSenderId(9L);
        test.facts.removeIf(fact -> fact.getMessageId().equals(101L)); test.register(sibling, true);
        var before = test.reader.getReadState(5L, 7L); assertEquals(7L, before.readWatermark()); // Not MAX(read)=8.
        var run = test.generate(); var context = (Map<?, ?>) run.get("summaryContext");
        assertEquals(101L, ((Number) ((Map<?, ?>) context.get("anchor")).get("messageId")).longValue());
        assertEquals("available", run.get("scopeState")); assertTrue(test.readRows.get(101L).getIsRead()); assertFalse(test.readRows.get(102L).getIsRead());
        assertEquals(before, test.reader.getReadState(5L, 7L)); test.noWrites();
    }

    @ParameterizedTest
    @ValueSource(strings = {"missingStatus", "nullFlag", "missingSequence", "duplicate", "countMismatch", "noUnread", "empty"})
    void unknownOrEmptyReadEvidenceRefusesBeforeAnyRunArtifactOrModel(String change) throws Exception {
        var test = new UnreadControllerFixture();
        switch (change) {
            case "missingStatus" -> { test.facts.removeIf(fact -> fact.getMessageId().equals(102L)); test.facts.add(new SummaryReadFact(test.rows.get(102L), null)); }
            case "nullFlag" -> test.readRows.get(102L).setIsRead(null);
            case "missingSequence" -> test.rows.get(102L).setSequenceNumber(null);
            case "duplicate" -> test.facts.add(test.facts.get(0));
            case "countMismatch" -> test.member.setUnreadCount(2);
            case "noUnread" -> test.moveWatermark();
            case "empty" -> { test.facts.clear(); test.rows.clear(); test.member.setUnreadCount(0); }
            default -> fail(change);
        }
        var before = test.reader.getReadState(5L, 7L); var request = test.request(); test.confirm(request);
        var failure = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> test.base.controller.chatStream(test.base.sid, request, null, test.base.http(), new MockHttpServletResponse()));
        assertEquals(409, failure.getStatusCode().value()); assertTrue(failure.getReason().startsWith("UNREAD_SUMMARY_"));
        assertEquals(before, test.reader.getReadState(5L, 7L)); assertTrue(test.base.saved.isEmpty()); assertTrue(test.wireBodies.isEmpty());
        verifyNoInteractions(test.base.gateway); test.noWrites();
    }

    @ParameterizedTest
    @ValueSource(strings = {"input", "anchor", "source", "reply", "confirmed", "selection", "retry", "kb", "attachments", "web", "collaboration", "visibility", "missingChat", "wrongChat", "noGesture", "operation", "extraClaim", "nonStream", "binding", "foreignSession", "sessionOwner", "account", "agentReader", "noLiveScope"})
    void malformedUnreadGestureOrIdentityScopeCannotInvokeTheOriginalModel(String change) throws Exception {
        var test = new UnreadControllerFixture(); var request = test.request(); String sid = test.base.sid;
        switch (change) {
            case "input" -> request.setInput("client text");
            case "anchor" -> request.setAnchorMessageId(101L);
            case "source" -> request.setSourceMessageId(101L);
            case "reply" -> request.setReplyToMessageId(102L);
            case "confirmed" -> request.setScopeConfirmed(true);
            case "selection" -> request.setScopeSelection(test.base.scopes.get(7L, sid).selection());
            case "retry" -> request.setRetryOfRunId("run_old_read_snapshot");
            case "kb" -> request.setLinkedKbId("client-kb");
            case "attachments" -> request.setAttachmentIds(List.of("client-file"));
            case "web" -> request.getOptions().setWebSearchEnabled(true);
            case "collaboration" -> request.getOptions().setCollaborationEnabled(true);
            case "visibility" -> request.getOptions().setVisibility(null);
            case "missingChat" -> request.setChatContext(null);
            case "wrongChat" -> request.getChatContext().setChatId(202L);
            case "noGesture" -> request.setSummarySource(null);
            case "operation" -> request.setOperationType(AgentEnums.OperationType.REPLY_SUGGEST);
            case "extraClaim" -> request.getUnsupportedFields().add("readWatermark");
            case "nonStream" -> { test.controlled(() -> test.base.controller.chat(test.base.sid, request, test.base.http())); }
            case "binding" -> request.setExpectedBindingVersion(null);
            case "foreignSession" -> sid = "as_other_owner";
            case "sessionOwner" -> test.base.owned.setUserId(8L);
            case "account" -> SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(8L, "synthetic", List.of()));
            case "agentReader" -> SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(com.nexus.chat.model.ActorRef.agent("helper"), "synthetic", List.of()));
            case "noLiveScope" -> test.base.scopes.revokeSession(7L, sid);
            default -> fail(change);
        }
        String session = sid;
        if (!"nonStream".equals(change))
            test.controlled(() -> test.base.controller.chatStream(session, request, null, test.base.http(), new MockHttpServletResponse()));
        assertTrue(test.base.saved.isEmpty()); assertTrue(test.wireBodies.isEmpty()); verifyNoInteractions(test.base.gateway); test.noWrites();
    }

    @Test
    void exactlyTwoHundredRowsAreCompleteAndAllReferencesRemainInTheOriginalRunArtifact() throws Exception {
        var test = new UnreadControllerFixture(); test.rangeCount(200); var before = test.reader.getReadState(5L, 7L); var run = test.generate();
        assertEquals("available", run.get("scopeState")); var context = (Map<?, ?>) run.get("summaryContext");
        assertEquals(200, ((List<?>) context.get("references")).size()); assertEquals(200, ((List<?>) run.get("sources")).size());
        var artifact = test.base.runs.findArtifact(7L, test.base.sid, "summary-" + run.get("runId")); assertEquals(200, ((List<?>) artifact.get("sourceIds")).size());
        assertEquals(before, test.reader.getReadState(5L, 7L)); test.noWrites();
    }

    @Test
    void twoHundredAndOneRowsAreExplicitlyRefusedBeforeModelWithoutSilentTruncation() throws Exception {
        var test = new UnreadControllerFixture(); test.rangeCount(201); var before = test.reader.getReadState(5L, 7L); var request = test.request(); test.confirm(request);
        var failure = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> test.base.controller.chatStream(test.base.sid, request, null, test.base.http(), new MockHttpServletResponse()));
        assertEquals(409, failure.getStatusCode().value()); assertTrue(failure.getReason().contains("RANGE_EXCEEDS_200"));
        assertTrue(test.base.saved.isEmpty()); assertTrue(test.wireBodies.isEmpty()); assertEquals(before, test.reader.getReadState(5L, 7L));
        verifyNoInteractions(test.base.gateway); test.noWrites();
    }

    @ParameterizedTest
    @ValueSource(strings = {"lower", "upper", "wrongChat", "incomplete", "movedDuringCapture", "noUnreadInScope"})
    void firstRealUnreadAnchorCannotBeFilteredReplacedOrCapturedAcrossAChangingReadCursor(String change) throws Exception {
        var test = new UnreadControllerFixture();
        switch (change) {
            case "lower" -> test.rows.get(101L).setCreatedAt(LocalDateTime.of(1900, 1, 1, 0, 0));
            case "upper" -> test.rows.get(101L).setCreatedAt(LocalDateTime.of(2200, 1, 1, 0, 0));
            case "wrongChat" -> test.rows.get(101L).setChatId(202L);
            case "incomplete" -> when(fixture.messages().summaryRange(eq(5L), anyLong(), anyLong(), anyLong(), anyLong(), any(), any(), any())).thenReturn(List.of(test.rows.get(101L)));
            case "movedDuringCapture" -> { var calls = new AtomicInteger(); test.afterRange = () -> { if (calls.incrementAndGet() == 1) test.moveWatermark(); }; }
            case "noUnreadInScope" -> { } // The real bounded Scope below includes only the already-read 101 sibling.
            default -> fail(change);
        }
        if ("lower".equals(change) || "upper".equals(change) || "noUnreadInScope".equals(change)) {
            // A current bounded Scope is real authority; an out-of-bound first row must not be replaced by 102.
            var range = "noUnreadInScope".equals(change)
                    ? new ScopeDtos.TimeRange(java.time.Instant.parse("2026-11-20T01:29:00Z"), java.time.Instant.parse("2026-11-20T01:30:30Z"), "Asia/Shanghai")
                    : new ScopeDtos.TimeRange(java.time.Instant.parse("2026-11-20T00:00:00Z"), java.time.Instant.parse("2026-11-21T00:00:00Z"), "Asia/Shanghai");
            var binding = test.base.scopes.get(7L, test.base.sid);
            var selection = new ScopeDtos.Selection(binding.selection().targets(), range);
            var current = test.base.scopes.update(7L, test.base.sid, new ScopeDtos.Update(binding.bindingVersion(), selection));
            var scope = test.base.scopes.authorize(7L, test.base.sid, "run_bounded_original", selection, true, current.bindingVersion(), null, false);
            assertEquals(scope.grantId(), test.grants.findById(scope.grantId()).orElseThrow().grantId);
        }
        var request = test.request(); test.confirm(request);
        var failure = test.controlled(() -> test.base.controller.chatStream(test.base.sid, request, null, test.base.http(), new MockHttpServletResponse()));
        if ("noUnreadInScope".equals(change)) {
            var status = assertInstanceOf(org.springframework.web.server.ResponseStatusException.class, failure);
            assertEquals(409, status.getStatusCode().value()); assertTrue(status.getReason().contains("NO_UNREAD_IN_SCOPE"));
            assertEquals(1, test.member.getUnreadCount()); // The unread 102 is outside the chosen window, not cleared.
        }
        assertTrue(test.base.saved.isEmpty()); assertTrue(test.wireBodies.isEmpty()); verifyNoInteractions(test.base.gateway); test.noWrites();
    }

    @ParameterizedTest
    @ValueSource(strings = {"watermark", "prefixSibling", "middleRevision", "middleRecall", "member", "scope", "binding", "sessionChat", "sessionOwner", "sessionId", "reader", "uuid", "run", "missingContext"})
    void completedSuccessDoesNotReleaseAnOldReadBoundResultAfterCurrentEvidenceChanges(String change) throws Exception {
        var test = new UnreadControllerFixture(); test.threeRows(); var run = test.generate(); String runId = (String) run.get("runId");
        assertEquals("done", run.get("status")); assertEquals("available", run.get("scopeState"));
        switch (change) {
            case "watermark" -> test.moveWatermark();
            case "prefixSibling" -> { test.register(test.message(105L, 7L, 7L), null); test.revision.incrementAndGet(); assertEquals(7L, test.reader.getReadState(5L, 7L).readWatermark()); }
            case "middleRevision" -> test.rows.get(103L).setRevision(19L);
            case "middleRecall" -> test.rows.get(103L).setIsRecalled(true); // A recall without a changed revision still invalidates READ output.
            case "member" -> { when(fixture.members().existsByChatIdAndUserId(5L, 7L)).thenReturn(false); when(fixture.members().findByChatIdAndUserId(5L, 7L)).thenReturn(Optional.empty()); }
            case "scope" -> test.base.scopes.revokeSession(7L, test.base.sid);
            case "binding" -> { var binding = test.base.scopes.get(7L, test.base.sid); test.base.scopes.update(7L, test.base.sid, new ScopeDtos.Update(binding.bindingVersion(), binding.selection())); }
            case "sessionChat" -> test.base.owned.setBoundChatId(202L);
            case "sessionOwner" -> test.base.owned.setUserId(8L);
            case "sessionId" -> test.base.owned.setSessionId("as_other_session");
            case "reader", "uuid", "run", "missingContext" -> test.mutatePayload(runId, payload -> {
                if ("missingContext".equals(change)) { payload.remove("summaryContext"); return; }
                var context = (Map<String, Object>) payload.get("summaryContext"); var cursor = (Map<String, Object>) context.get("readCursor");
                if ("reader".equals(change)) cursor.put("reader", Map.of("type", "USER", "id", "8"));
                if ("uuid".equals(change)) cursor.put("grantId", "00000000-0000-0000-0000-000000000002");
                if ("run".equals(change)) context.put("runId", "run_other_binding");
            });
            default -> fail(change);
        }
        test.unavailable(runId);
    }

    @ParameterizedTest
    @ValueSource(longs = {8, 9})
    void newerMessagesAfterCapturedThroughDoNotExpandOrInvalidateTheOriginalReadBoundRange(long sequence) throws Exception {
        var test = new UnreadControllerFixture(); var run = test.generate(); String runId = (String) run.get("runId"); Object context = run.get("summaryContext");
        test.register(test.message(104L, sequence, 9L), false); test.member.setUnreadCount(2); test.revision.incrementAndGet();
        var current = test.base.run(runId); assertEquals("available", current.get("scopeState")); assertEquals(context, current.get("summaryContext"));
        var artifact = test.base.runs.findArtifact(7L, test.base.sid, "summary-" + runId); assertEquals(List.of("M101", "M102"), artifact.get("sourceIds"));
        assertEquals(2, test.member.getUnreadCount()); assertFalse(test.readRows.get(104L).getIsRead()); assertEquals(1, test.wireBodies.size()); test.noWrites();
    }

    @Test
    void modelSuccessAtFinishCannotOverrideAMovedWatermarkAndAnAccountChangeIsStill403() throws Exception {
        var test = new UnreadControllerFixture(); test.base.beforeDone = request -> test.moveWatermark(); var run = test.generate();
        test.unavailable((String) run.get("runId")); assertTrue(test.wire.contains("event: done"));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(8L, "synthetic", List.of()));
        assertEquals(403, assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> test.base.runs.list(7L, test.base.sid)).getStatusCode().value());
        test.controlled(() -> test.base.runs.findArtifact(7L, test.base.sid, "summary-" + run.get("runId"))); test.noWrites();
    }

    @Test
    void failedModelOutputHasNoSummaryArtifactAndDoesNotChangeAnyReadStateOrPublishGrant() throws Exception {
        var test = new UnreadControllerFixture(); test.base.finishReason = "error"; var before = test.reader.getReadState(5L, 7L); var run = test.generate();
        assertEquals("error", run.get("status")); assertTrue(((List<?>) run.get("artifacts")).isEmpty());
        test.controlled(() -> test.base.runs.findArtifact(7L, test.base.sid, "summary-" + run.get("runId")));
        assertEquals(before, test.reader.getReadState(5L, 7L)); assertFalse(test.wire.contains("event: artifact"));
        assertEquals("error", test.base.runs.resume(7L, test.base.sid, (String) run.get("runId"), "trace").get("status")); // Sealed hand-back is not another attempt.
        test.controlled(() -> test.base.runs.resumeWriter(7L, test.base.sid, (String) run.get("runId"), "trace", () -> { fail("must not issue a new summary Scope"); return null; }));
        test.controlled(() -> test.base.runs.replaceScope(7L, test.base.sid, (String) run.get("runId"), test.selected.getAuthorizedScope()));
        assertEquals(1, test.wireBodies.size()); test.noWrites();
    }

    @Test
    void provenZeroPrefixIsNotInventedHistoryAndCurrentWriterMetadataCannotSurviveMovedReadEvidence() throws Exception {
        var test = new UnreadControllerFixture(); test.readRows.get(100L).setIsRead(false); test.member.setUnreadCount(2);
        var state = test.reader.getReadState(5L, 7L); assertEquals(MessageService.ReadProof.PROVEN, state.proof());
        assertEquals(0L, state.readWatermark()); assertNull(state.readThrough());
        var request = test.request(); test.confirm(request); request.setAuthorizedScope(test.base.scopes.authorizeCurrentSummary(7L, test.base.sid,
                request.getRunId(), 5L, request.getExpectedBindingVersion()));
        var generation = test.base.runs.beginWriter(7L, test.base.sid, request.getRunId(), request);
        var metadata = test.base.runs.summaryContextForWriter(7L, test.base.sid, request.getRunId(), generation);
        var cursor = (Map<?, ?>) metadata.get("readCursor"); assertEquals(0L, ((Number) cursor.get("readWatermark")).longValue());
        assertNull(cursor.get("readThrough")); assertEquals(100L, ((Number) ((Map<?, ?>) metadata.get("anchor")).get("messageId")).longValue());
        test.controlled(() -> test.base.runs.summaryContextForWriter(7L, test.base.sid, request.getRunId(), "wrong-writer"));
        test.controlled(() -> test.base.runs.resume(7L, test.base.sid, request.getRunId(), "trace"));
        test.controlled(() -> test.base.runs.replaceScope(7L, test.base.sid, request.getRunId(), request.getAuthorizedScope()));
        test.moveWatermark();
        test.controlled(() -> test.base.runs.summaryContextForWriter(7L, test.base.sid, request.getRunId(), generation));
        var finished = test.base.runs.finish(7L, test.base.sid, request.getRunId(), generation); assertEquals("unavailable", finished.get("scopeState"));
        test.unavailable(request.getRunId()); assertTrue(test.wireBodies.isEmpty()); verifyNoInteractions(test.base.gateway); test.noWrites();
    }

    @Test
    void explicitMessageAnchorKeepsTheOriginalB2V1ShapeAndDoesNotAcquireReadCursorSemantics() throws Exception {
        var test = new SummaryControllerFixture(); var request = test.request(); request.setSummarySource(AgentSessionAndChatDtos.SummarySource.MESSAGE_ANCHOR);
        test.controller.chatStream(test.sid, request, null, test.http(), new MockHttpServletResponse()); var run = test.run(request.getRunId());
        assertEquals("available", run.get("scopeState")); var context = (Map<?, ?>) run.get("summaryContext");
        for (String key : List.of("origin", "readCursor", "references")) assertFalse(context.containsKey(key), key);
        assertEquals(1, ((Number) context.get("schemaVersion")).intValue()); verifyNoInteractions(test.messages, test.drafts, test.memory);
    }

    @Test
    void actualSummaryControllerPersistsOnlyARevalidatedReadArtifactAndOriginalMessagesStayUntouched() throws Exception {
        var test = new SummaryControllerFixture(); var run = test.generate();
        assertEquals("done", run.get("status")); assertEquals("available", run.get("scopeState"));
        var context = (Map<?, ?>) run.get("summaryContext");
        assertEquals(101L, ((Number) ((Map<?, ?>) context.get("anchor")).get("messageId")).longValue());
        assertEquals(102L, ((Number) ((Map<?, ?>) context.get("through")).get("messageId")).longValue());
        assertEquals(8L, ((Number) ((Map<?, ?>) context.get("anchor")).get("sequenceNumber")).longValue());
        assertEquals(15L, ((Number) ((Map<?, ?>) context.get("anchor")).get("revision")).longValue());
        assertEquals(2, ((List<?>) run.get("sources")).size());
        assertTrue(((List<?>) run.get("artifacts")).stream().anyMatch(item -> ("summary-" + run.get("runId")).equals(((Map<?, ?>) item).get("id"))));
        assertTrue(test.saved.values().stream().allMatch(row -> Boolean.TRUE.equals(row.getMemorySuppressed())));
        assertFalse(test.saved.values().stream().anyMatch(row -> row.getPayloadJson().contains("m3ReplyContext")));
        assertEquals("hi bob", test.rows.get(0).getContent()); assertEquals(8L, test.rows.get(0).getSequenceNumber()); assertEquals(15L, test.rows.get(0).getRevision());
        verifyNoInteractions(test.messages, test.drafts, test.memory);
        verify(fixture.messages(), never()).save(any(Message.class));
        verify(test.gateway, never()).invokeOneShot(anyLong(), anyString(), any(), anyString(), anyLong(), any());
        var page = org.mockito.ArgumentCaptor.forClass(Pageable.class);
        verify(fixture.messages()).summaryEnd(eq(5L), eq(8L), eq(101L), any(), any(), page.capture()); assertEquals(1, page.getValue().getPageSize());
        verify(fixture.messages(), atLeastOnce()).summaryRange(eq(5L), eq(8L), eq(101L), eq(9L), eq(102L), any(), any(), any());
        assertThrows(RuntimeException.class, () -> test.runs.resumeWriter(7L, test.sid, (String) run.get("runId"), "trace", () -> { fail("must not rotate a summary read grant"); return null; }));
    }

    @Test
    void summaryControllerRefusesOtherSidChatAccountUnconfirmedScopeAndBadReferenceBeforeModel() throws Exception {
        var test = new SummaryControllerFixture();
        var missing = test.request(); missing.setSourceMessageId(999L);
        var bad = assertThrows(AgentException.class, () -> test.controller.chatStream(test.sid, missing, null, test.http(), new MockHttpServletResponse()));
        assertEquals(AgentErrorCode.AGENT_PARAM_40001, bad.getCode());
        var crossChat = test.request(); crossChat.getChatContext().setChatId(202L);
        assertThrows(RuntimeException.class, () -> test.controller.chatStream(test.sid, crossChat, null, test.http(), new MockHttpServletResponse()));
        assertThrows(RuntimeException.class, () -> test.controller.chatStream("fixture_other", test.request(), null, test.http(), new MockHttpServletResponse()));
        var unconfirmed = test.request(); unconfirmed.setScopeConfirmed(false);
        assertThrows(RuntimeException.class, () -> test.controller.chatStream(test.sid, unconfirmed, null, test.http(), new MockHttpServletResponse()));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(8L, "synthetic", List.of()));
        var mismatch = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> test.controller.chatStream(test.sid, test.request(), null, test.http(), new MockHttpServletResponse()));
        assertEquals(403, mismatch.getStatusCode().value());
        verifyNoInteractions(test.gateway, test.messages, test.drafts, test.memory);
        verify(fixture.messages(), never()).summaryRange(anyLong(), anyLong(), anyLong(), anyLong(), anyLong(), any(), any(), any());
        assertTrue(test.saved.isEmpty());
    }

    @Test
    void interruptedSummaryHasNoSuccessfulArtifactAndNoReadOrSendSideEffects() throws Exception {
        var test = new SummaryControllerFixture(); test.complete = false;
        var run = test.generate(); assertEquals("interrupted", run.get("status"));
        assertTrue(((List<?>) run.get("artifacts")).isEmpty());
        assertThrows(RuntimeException.class, () -> test.runs.findArtifact(7L, test.sid, "summary-" + run.get("runId")));
        assertEquals("hi bob", test.rows.get(0).getContent()); assertEquals(8L, test.rows.get(0).getSequenceNumber()); assertEquals(15L, test.rows.get(0).getRevision());
        verifyNoInteractions(test.messages, test.drafts, test.memory); verify(fixture.messages(), never()).save(any(Message.class));
    }

    @Test
    void completedSummaryBecomesUnavailableAfterReferenceScopeOrAccountChanges() throws Exception {
        var test = new SummaryControllerFixture(); var run = test.generate();
        test.rows.get(0).setRevision(17L);
        var stale = test.runs.list(7L, test.sid).get(0); assertEquals("unavailable", stale.get("scopeState"));
        for (String key : List.of("answer", "sources", "toolCalls", "artifacts", "summaryContext")) assertFalse(stale.containsKey(key), key);
        assertThrows(RuntimeException.class, () -> test.runs.findArtifact(7L, test.sid, "summary-" + run.get("runId")));
        test.rows.get(0).setRevision(15L); test.scopes.update(7L, test.sid, new ScopeDtos.Update(1L, test.scopes.get(7L, test.sid).selection()));
        assertEquals("unavailable", test.runs.list(7L, test.sid).get(0).get("scopeState"));
        assertThrows(RuntimeException.class, () -> test.runs.list(8L, test.sid));
        verifyNoInteractions(test.messages, test.drafts, test.memory); verify(fixture.messages(), never()).save(any(Message.class));
    }

    @Test
    void explicitSummaryAnchorIgnoresClientSnapshotsAndEmitsOneJavaContextWithTheVerifiedArtifact() throws Exception {
        var test = new SummaryControllerFixture();
        ObjectNode json = test.mapper.valueToTree(test.request());
        json.putNull("sourceMessageId"); json.put("anchorMessageId", 101L);
        json.set("requiredMessageIds", test.mapper.valueToTree(List.of(999L)));
        json.set("summaryContext", test.mapper.valueToTree(Map.of("chatId", 202L, "anchor", Map.of("messageId", 999L))));
        var request = test.mapper.treeToValue(json, AgentSessionAndChatDtos.SessionChatRequest.class);
        assertNull(request.getSummaryContext()); assertNull(request.getRequiredMessageIds());
        var response = new MockHttpServletResponse();
        test.controller.chatStream(test.sid, request, null, test.http(), response);
        String wire = response.getContentAsString();
        assertEquals(1L, wire.lines().filter(line -> line.equals("event: summary_context")).count());
        assertEquals(1L, wire.lines().filter(line -> line.equals("event: delta")).count());
        String prefix = "event: summary_context\ndata: ";
        String body = wire.substring(wire.indexOf(prefix) + prefix.length());
        JsonNode metadata = test.mapper.readTree(body.substring(0, body.indexOf("\n\n")));
        var run = test.run(request.getRunId());
        assertEquals(test.mapper.valueToTree(run.get("summaryContext")), metadata.path("summaryContext"));
        assertEquals(request.getRunId(), metadata.path("runId").textValue());
        assertEquals(5L, metadata.at("/summaryContext/chatId").longValue());
        assertEquals(101L, metadata.at("/summaryContext/anchor/messageId").longValue());
        assertEquals(8L, metadata.at("/summaryContext/anchor/sequenceNumber").longValue());
        assertEquals(15L, metadata.at("/summaryContext/anchor/revision").longValue());
        assertEquals(test.rows.get(0).getCreatedAt().toString(), metadata.at("/summaryContext/anchor/createdAt").textValue());
        assertEquals(102L, metadata.at("/summaryContext/through/messageId").longValue());
        assertFalse(metadata.at("/summaryContext/capturedAt").textValue().isBlank());
        assertFalse(metadata.has("sequence")); assertFalse(metadata.has("attemptId"));
        assertFalse(metadata.path("summaryContext").has("author")); assertFalse(metadata.path("summaryContext").has("readWatermark"));
        var artifact = test.runs.findArtifact(7L, test.sid, "summary-" + request.getRunId());
        assertEquals(run.get("summaryContext"), artifact.get("summaryContext"));
        assertEquals(run.get("answer"), artifact.get("content"));
        assertEquals(List.of(101L, 102L), request.getRequiredMessageIds());
        verifyNoInteractions(test.messages, test.drafts, test.memory);
        verify(fixture.messages(), never()).save(any(Message.class));
        verify(fixture.members(), never()).resetUnreadCount(anyLong(), anyLong());
        verify(fixture.members(), never()).incrementUnreadForOthers(anyLong(), anyLong());
        verify(fixture.members(), never()).incrementUnreadForAll(anyLong());
    }

    @Test
    void summaryRejectsConflictingExplicitAnchorsNonSummaryAndNullSequenceBeforeAnyModelOrArtifact() throws Exception {
        var test = new SummaryControllerFixture();
        var conflict = test.request(); conflict.setAnchorMessageId(999L);
        assertEquals(AgentErrorCode.AGENT_PARAM_40001, assertThrows(AgentException.class,
                () -> test.controller.chatStream(test.sid, conflict, null, test.http(), new MockHttpServletResponse())).getCode());
        var otherOperation = test.request(); otherOperation.setOperationType(AgentEnums.OperationType.REPLY_SUGGEST); otherOperation.setAnchorMessageId(101L);
        assertEquals(AgentErrorCode.AGENT_PARAM_40001, assertThrows(AgentException.class,
                () -> test.controller.chatStream(test.sid, otherOperation, null, test.http(), new MockHttpServletResponse())).getCode());
        var nonStream = test.request(); nonStream.setSourceMessageId(null); nonStream.setAnchorMessageId(101L);
        assertEquals(AgentErrorCode.AGENT_PARAM_40001, assertThrows(AgentException.class,
                () -> test.controller.chat(test.sid, nonStream, test.http())).getCode());
        test.rows.get(0).setSequenceNumber(null);
        var legacy = test.request(); legacy.setSourceMessageId(null); legacy.setAnchorMessageId(101L);
        var response = new MockHttpServletResponse();
        assertEquals(AgentErrorCode.AGENT_PARAM_40001, assertThrows(AgentException.class,
                () -> test.controller.chatStream(test.sid, legacy, null, test.http(), response)).getCode());
        assertEquals("", response.getContentAsString()); assertTrue(test.saved.isEmpty());
        verifyNoInteractions(test.gateway, test.messages, test.drafts, test.memory);
        verify(fixture.messages(), never()).save(any(Message.class));
    }

    @Test
    void unknownSequenceCannotBeExcludedJustBecauseItsTimestampPredatesTheAnchor() throws Exception {
        // Query declaration + synthetic count only, NOT an executed JPA/database query.
        String query = com.nexus.chat.repository.MessageRepository.class.getMethod("unorderedSummaryRows", Long.class,
                java.time.LocalDateTime.class, java.time.LocalDateTime.class, java.time.LocalDateTime.class)
                .getAnnotation(org.springframework.data.jpa.repository.Query.class).value();
        assertTrue(query.contains("m.chatId = :chat")); assertTrue(query.contains("m.sequenceNumber is null"));
        assertTrue(query.contains("m.createdAt >= :from")); assertTrue(query.contains("m.createdAt < :to"));
        assertFalse(query.contains("m.createdAt >= :anchorTime"));
        var test = new SummaryControllerFixture();
        when(fixture.messages().unorderedSummaryRows(eq(5L), any(), any(), any())).thenReturn(1L);
        assertEquals(AgentErrorCode.AGENT_AUTHZ_40301, assertThrows(AgentException.class,
                () -> test.controller.chatStream(test.sid, test.request(), null, test.http(), new MockHttpServletResponse())).getCode());
        assertTrue(test.saved.isEmpty()); verifyNoInteractions(test.gateway, test.messages, test.drafts, test.memory);
        verify(fixture.messages(), never()).save(any(Message.class));
    }

    @Test
    void revocationDuringTheActualBoundedToolReadReleasesNoSummaryBodyArtifactOrMessage() throws Exception {
        var test = new SummaryControllerFixture();
        when(fixture.messages().summaryRange(eq(5L), eq(8L), eq(101L), eq(9L), eq(102L), any(), any(), any(Pageable.class)))
                .thenAnswer(call -> {
                    test.scopes.update(7L, test.sid, new ScopeDtos.Update(1L, test.scopes.get(7L, test.sid).selection()));
                    return test.rows;
                });
        var response = new MockHttpServletResponse();
        assertThrows(RuntimeException.class, () -> test.controller.chatStream(test.sid, test.request(), null, test.http(), response));
        assertFalse(response.getContentAsString().contains("event: delta"));
        assertFalse(response.getContentAsString().contains("event: artifact"));
        assertEquals(1, test.saved.size());
        var projection = test.runs.list(7L, test.sid).get(0);
        assertEquals("interrupted", projection.get("status")); assertEquals("unavailable", projection.get("scopeState"));
        for (String key : List.of("answer", "sources", "toolCalls", "artifacts", "summaryContext")) assertFalse(projection.containsKey(key), key);
        verifyNoInteractions(test.messages, test.drafts, test.memory);
        verify(fixture.messages(), never()).save(any(Message.class));
        verify(fixture.members(), never()).resetUnreadCount(anyLong(), anyLong());
        verify(fixture.members(), never()).incrementUnreadForAll(anyLong());
    }

    @Test
    void aDoneFrameAloneCannotReplaceTheActualRangeReceiptOrArtifactBytes() throws Exception {
        var test = new SummaryControllerFixture(); var run = test.generate();
        String runId = (String) run.get("runId"); var record = test.saved.get(runId); String original = record.getPayloadJson();
        for (String change : List.of("missingReceipt", "count", "through", "hash", "artifactBytes", "diagnostic")) {
            Map<String, Object> payload = test.mapper.readValue(original, Map.class);
            var calls = (List<Map<String, Object>>) payload.get("toolCalls");
            var receipt = (Map<String, Object>) calls.get(0).get("result");
            switch (change) {
                case "missingReceipt" -> calls.clear();
                case "count" -> receipt.put("messageCount", 99);
                case "through" -> receipt.put("through", receipt.get("anchor"));
                case "hash" -> receipt.remove("payloadHash");
                case "artifactBytes" -> ((List<Map<String, Object>>) payload.get("artifacts")).get(0).put("content", "changed bytes");
                case "diagnostic" -> payload.put("diagnostics", List.of(Map.of("scope", "tool", "code", "TOOL_FAILED")));
                default -> fail(change);
            }
            record.setPayloadJson(test.mapper.writeValueAsString(payload));
            var stale = test.run(runId);
            assertEquals("unavailable", stale.get("scopeState"), change);
            for (String key : List.of("answer", "sources", "toolCalls", "artifacts", "summaryContext")) assertFalse(stale.containsKey(key), change + ":" + key);
            assertThrows(RuntimeException.class, () -> test.runs.findArtifact(7L, test.sid, "summary-" + runId), change);
        }
        record.setPayloadJson(original);
        assertEquals("available", test.run(runId).get("scopeState"));
        verifyNoInteractions(test.messages, test.drafts, test.memory); verify(fixture.messages(), never()).save(any(Message.class));
    }

    @Test
    void summaryCurrentAccountFailuresRemainExplicitInsteadOfBecomingARevokedScopeProjection() throws Exception {
        var test = new SummaryControllerFixture(); var run = test.generate();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(8L, "synthetic", List.of()));
        assertEquals(403, assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> test.runs.list(7L, test.sid)).getStatusCode().value());
        assertEquals(403, assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> test.runs.findArtifact(7L, test.sid, "summary-" + run.get("runId"))).getStatusCode().value());
        SecurityContextHolder.clearContext();
        assertEquals(401, assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> test.runs.list(7L, test.sid)).getStatusCode().value());
        verifyNoInteractions(test.messages, test.drafts, test.memory); verify(fixture.messages(), never()).save(any(Message.class));
    }

    @Test
    void aRejectedRequestIsAnsweredWithoutAStackTrace() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", AgentMcpConfig.MCP_PATH);
        request.setContentType("text/plain");
        request.addHeader("Accept", "application/json, text/event-stream");
        request.setContent("{}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        transport.service(request, response);
        assertEquals(415, response.getStatus());
        JsonNode body = JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8));
        assertTrue(body.path("message").asText().contains("Content-Type"), body.toString());
        assertTrue(body.path("stackTrace").isMissingNode(), "no stack trace in a response body");
        assertTrue(body.path("cause").isMissingNode());
    }
}
