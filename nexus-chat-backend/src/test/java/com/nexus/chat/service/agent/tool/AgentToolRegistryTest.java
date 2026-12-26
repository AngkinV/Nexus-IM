package com.nexus.chat.service.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.agent.AgentToolFixture;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import com.nexus.chat.model.Message;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.springframework.data.domain.Pageable;
import java.time.LocalDateTime;
import java.time.Instant;
import java.util.Optional;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentToolRegistryTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A second provider: one annotated method is the whole cost of a new tool. */
    public static class SampleTools implements AgentToolProvider {
        final AtomicInteger calls = new AtomicInteger();

        @AgentTool(name = "echo_sample", description = "Returns its arguments.")
        public Map<String, Object> echo(@Actor long actor,
                                        @ToolParam(name = "text", description = "Anything") String text,
                                        @ToolParam(name = "times", required = false) Integer times,
                                        @ToolParam(name = "big", required = false) Long big) {
            calls.incrementAndGet();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("actor", actor);
            out.put("text", text);
            out.put("times", times);
            out.put("big", big);
            return out;
        }

        @AgentTool(name = "boom_sample", description = "Always fails.")
        public Map<String, Object> boom(@Actor Long actor) {
            calls.incrementAndGet();
            throw new IllegalStateException("jdbc:mysql://db.internal:3306 password=hunter2");
        }

        public Map<String, Object> notATool(String ignored) {
            return Map.of();
        }
    }

    private final SampleTools sample = new SampleTools();
    private final AgentToolFixture fixture = AgentToolFixture.create();
    private final AgentToolRegistry registry = new AgentToolRegistry(List.of(fixture.service(), sample));

    private SyncToolSpecification spec(String name) {
        return registry.specifications().stream().filter(s -> s.tool().name().equals(name)).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> properties(String tool) {
        return (Map<String, Map<String, Object>>) spec(tool).tool().inputSchema().get("properties");
    }

    private McpSchema.CallToolResult call(String tool, Map<String, Object> context, Map<String, Object> arguments) {
        var scoped=new LinkedHashMap<String,Object>(context);
        try { var header=fixture.scopeHeader(Long.parseLong(String.valueOf(context.get(AgentToolRegistry.CTX_ACTOR)))); if(header!=null) scoped.put(AgentToolRegistry.CTX_SCOPE,header); } catch(NumberFormatException ignored) { }
        return spec(tool).callHandler().apply(McpTransportContext.create(scoped),
                new McpSchema.CallToolRequest(tool, arguments, null));
    }

    private static JsonNode text(McpSchema.CallToolResult result) throws Exception {
        assertEquals(1, result.content().size());
        return JSON.readTree(((McpSchema.TextContent) result.content().get(0)).text());
    }

    private static void assertToolError(String code, McpSchema.CallToolResult result) throws Exception {
        assertEquals(Boolean.TRUE, result.isError());
        assertNull(result.structuredContent());
        assertEquals(code, text(result).path("toolError").asText());
        assertFalse(text(result).path("message").asText().isBlank());
    }

    private void assertSchema(String tool, Map<String, String> types, List<String> required) {
        Map<String, Object> schema = spec(tool).tool().inputSchema();
        assertEquals("object", schema.get("type"), tool);
        assertEquals(false, schema.get("additionalProperties"), tool);
        assertEquals(required, schema.get("required"), tool);
        Map<String, String> actual = new LinkedHashMap<>();
        properties(tool).forEach((name, property) -> actual.put(name, (String) property.get("type")));
        assertEquals(types, actual, tool + ": exactly these arguments, and no actor among them");
        assertFalse(spec(tool).tool().description().isBlank(), tool);
    }

    @Test
    void theElevenChatToolsHaveTheAgreedNamesAndArguments() {
        assertEquals(List.of("boom_sample", "echo_sample", "find_direct_chat_with_user", "find_user_by_username",
                        "get_chat_coverage", "get_chat_history_page", "get_chat_message_part",
                        "get_chat_profile", "get_message_by_id", "get_messages_from_anchor",
                        "get_recent_messages", "get_user_profile", "list_my_chats"),
                registry.specifications().stream().map(s -> s.tool().name()).toList());

        Map<String, String> chatAndLimit = new LinkedHashMap<>();
        chatAndLimit.put("chat_id", "integer");
        chatAndLimit.put("limit", "integer");
        assertSchema("get_recent_messages", chatAndLimit, List.of("chat_id"));
        assertSchema("get_chat_profile", Map.of("chat_id", "integer"), List.of("chat_id"));
        assertSchema("get_user_profile", Map.of("user_id", "integer"), List.of("user_id"));
        assertSchema("get_message_by_id", Map.of("message_id", "integer"), List.of("message_id"));
        var range = new LinkedHashMap<String, String>();
        range.put("chat_id", "integer"); range.put("anchor_message_id", "integer"); range.put("through_message_id", "integer");
        assertSchema("get_messages_from_anchor", range, List.of("chat_id", "anchor_message_id", "through_message_id"));
        assertFalse(spec("get_messages_from_anchor").tool().inputSchema().toString().contains("confirmed"));
        assertSchema("find_user_by_username", Map.of("username", "string"), List.of("username"));
        assertSchema("find_direct_chat_with_user", Map.of("username", "string"), List.of("username"));
        Map<String, String> listing = new LinkedHashMap<>();
        listing.put("query", "string");
        listing.put("type", "string");
        listing.put("limit", "integer");
        assertSchema("list_my_chats", listing, List.of());

        assertEquals(List.of("direct", "group"), properties("list_my_chats").get("type").get("enum"));
        assertFalse(properties("list_my_chats").get("query").containsKey("enum"));
        assertEquals("Chat ID to read", properties("get_recent_messages").get("chat_id").get("description"));
    }

    @Test
    void noSchemaMentionsTheActor() {
        for (SyncToolSpecification spec : registry.specifications()) {
            String schema = JSON.valueToTree(spec.tool().inputSchema()).toString().toLowerCase();
            assertFalse(schema.contains("actor"), spec.tool().name() + ": " + schema);
        }
    }

    @Test
    void anAnnotatedMethodOnAnyProviderBecomesACallableTool() throws Exception {
        Map<String, String> echo = new LinkedHashMap<>();
        echo.put("text", "string");
        echo.put("times", "integer");
        echo.put("big", "integer");
        assertSchema("echo_sample", echo, List.of("text"));

        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("text", "hi");
        arguments.put("big", 9_000_000_000L);
        McpSchema.CallToolResult result = call("echo_sample", Map.of(AgentToolRegistry.CTX_ACTOR, "7"), arguments);

        assertNotEquals(Boolean.TRUE, result.isError());
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("actor", 7L);
        expected.put("text", "hi");
        expected.put("times", null);
        expected.put("big", 9_000_000_000L);
        assertEquals(expected, result.structuredContent());
        assertEquals(JSON.writeValueAsString(expected), text(result).toString(), "the text block is the same payload as JSON");

        McpSchema.CallToolResult ints = call("echo_sample", Map.of(AgentToolRegistry.CTX_ACTOR, "7"),
                Map.of("text", "hi", "times", 3, "big", 4));
        assertEquals(3, text(ints).path("times").intValue());
        assertEquals(4L, ((Map<?, ?>) ints.structuredContent()).get("big"), "a small JSON integer still arrives as a Long");
    }

    @Test
    void theActorComesFromTheContextAndArgumentsCannotOverrideIt() throws Exception {
        for (String forged : List.of("actor", "actorUserId", "actor_user_id", "X-Actor-User-Id")) {
            McpSchema.CallToolResult result = call("echo_sample", Map.of(AgentToolRegistry.CTX_ACTOR, "7"),
                    Map.of("text", "hi", forged, 9));
            assertToolError("BAD_ARG", result);
        }
        assertEquals(0, sample.calls.get(), "a rejected call never reaches the method");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0", "-7", "abc", "7.0", " 7", "07", "7;9", "99999999999999999999"})
    void anUnusableActorHeaderStopsTheCall(String header) throws Exception {
        assertToolError("NO_ACTOR", call("echo_sample", Map.of(AgentToolRegistry.CTX_ACTOR, header), Map.of("text", "hi")));
        assertEquals(0, sample.calls.get());
    }

    @Test
    void aMissingActorHeaderStopsTheCall() throws Exception {
        assertToolError("NO_ACTOR", call("echo_sample", Map.of(), Map.of("text", "hi")));
        assertToolError("NO_ACTOR", call("get_recent_messages", Map.of(AgentToolRegistry.CTX_TRACE_ID, "t-1"), Map.of("chat_id", 5)));
        assertEquals(0, sample.calls.get());
    }

    @Test
    void wrongArgumentsAreToolErrorsInTheSameShape() throws Exception {
        Map<String, Object> actor = Map.of(AgentToolRegistry.CTX_ACTOR, "7");
        assertToolError("BAD_ARG", call("echo_sample", actor, Map.of()));
        assertToolError("BAD_ARG", call("echo_sample", actor, Map.of("text", 5)));
        assertToolError("BAD_ARG", call("echo_sample", actor, Map.of("text", "hi", "times", "3")));
        assertToolError("BAD_ARG", call("list_my_chats", actor, Map.of("type", "channel")));
        assertToolError("BAD_ARG", call("echo_sample", actor, null));
        assertEquals(0, sample.calls.get());
    }

    @Test
    void serviceFailuresMapToCodesAndInternalDetailsStayInside() throws Exception {
        assertToolError("FORBIDDEN", call("get_recent_messages", Map.of(AgentToolRegistry.CTX_ACTOR, "8"), Map.of("chat_id", 5)));
        assertToolError("FORBIDDEN", call("get_user_profile", Map.of(AgentToolRegistry.CTX_ACTOR, "7"), Map.of("user_id", 404)));
        assertToolError("BAD_ARG", call("find_user_by_username", Map.of(AgentToolRegistry.CTX_ACTOR, "7"), Map.of("username", "@")));

        McpSchema.CallToolResult boom = call("boom_sample", Map.of(AgentToolRegistry.CTX_ACTOR, "7"), Map.of());
        assertToolError("INTERNAL", boom);
        assertEquals(Set.of("toolError", "message"), JSON.convertValue(text(boom), Map.class).keySet());
        assertEquals("Tool call failed", text(boom).path("message").asText());
        assertFalse(text(boom).toString().contains("hunter2"));
        assertFalse(text(boom).toString().contains("IllegalStateException"));
    }

    /** B2 SOURCE_ONLY / NOT RUN: actual registry + tool + authority, synthetic repository rows. */
    private List<Message> summaryRows() {
        Message first = fixture.messages().findById(101L).orElseThrow();
        Message second = fixture.messages().findById(102L).orElseThrow();
        first.setSequenceNumber(8L); first.setRevision(15L);
        second.setSequenceNumber(9L); second.setRevision(16L);
        when(fixture.messages().summaryRange(eq(5L), eq(8L), eq(101L), eq(9L), eq(102L), any(), any(), any(Pageable.class)))
                .thenReturn(List.of(first, second));
        clearInvocations(fixture.messages());
        return List.of(first, second);
    }

    @Test
    void anchoredSummaryActuallyUsesTheInclusiveBoundedSequenceQueryAndNeverWrites() throws Exception {
        var rows = summaryRows();
        var response = call("get_messages_from_anchor", Map.of(AgentToolRegistry.CTX_ACTOR, "7"),
                Map.of("chat_id", 5, "anchor_message_id", 101, "through_message_id", 102));
        assertNotEquals(Boolean.TRUE, response.isError());
        var body = text(response);
        assertEquals(1, body.path("schemaVersion").intValue());
        assertTrue(body.path("complete").booleanValue());
        assertEquals(101, body.at("/anchor/messageId").longValue());
        assertEquals(102, body.at("/through/messageId").longValue());
        assertEquals(8, body.at("/anchor/sequenceNumber").longValue());
        assertEquals(15, body.at("/anchor/revision").longValue());
        assertEquals(rows.get(0).getCreatedAt().toString(), body.at("/anchor/createdAt").textValue());
        assertEquals(101, body.at("/messages/0/messageId").longValue(), "inclusive: the first real message is not dropped");
        assertEquals("hi bob", body.at("/messages/0/content").textValue());
        assertEquals(102, body.at("/messages/1/messageId").longValue());
        assertEquals(2, body.path("messageCount").intValue());
        assertEquals(2, body.path("references").size());
        assertTrue(body.at("/references/0/content").isMissingNode(), "durable references never duplicate bodies");
        var page = org.mockito.ArgumentCaptor.forClass(Pageable.class);
        verify(fixture.messages()).summaryRange(eq(5L), eq(8L), eq(101L), eq(9L), eq(102L), any(), any(), page.capture());
        assertEquals(201, page.getValue().getPageSize(), "one overflow row detects truncation; 200 is not a silently shortened end");
        verify(fixture.messages(), never()).findScopedMessages(anyLong(), any(), any(), any(Pageable.class));
        verify(fixture.messages(), never()).save(any(Message.class));
        verify(fixture.messages(), never()).saveAndFlush(any(Message.class));
        assertEquals(8L, rows.get(0).getSequenceNumber()); assertEquals(15L, rows.get(0).getRevision());
    }

    @Test
    void summaryQueryDeclarationsHaveInclusiveStartFixedEndAndOriginalScopeWindow() throws Exception {
        // Query source contract only; this is NOT an executed JPA/H2/database test.
        String end = MessageRepository.class.getMethod("summaryEnd", Long.class, long.class, Long.class,
                LocalDateTime.class, LocalDateTime.class, Pageable.class).getAnnotation(org.springframework.data.jpa.repository.Query.class).value();
        String range = MessageRepository.class.getMethod("summaryRange", Long.class, long.class, Long.class,
                long.class, Long.class, LocalDateTime.class, LocalDateTime.class, Pageable.class)
                .getAnnotation(org.springframework.data.jpa.repository.Query.class).value();
        assertTrue(end.contains("m.sequenceNumber > :anchorSequence"));
        assertTrue(end.contains("m.sequenceNumber = :anchorSequence and m.id >= :anchorId"));
        assertTrue(end.endsWith("order by m.sequenceNumber desc, m.id desc"));
        assertTrue(range.contains("m.sequenceNumber > :anchorSequence"));
        assertTrue(range.contains("m.sequenceNumber = :anchorSequence and m.id >= :anchorId"));
        assertTrue(range.contains("m.sequenceNumber < :throughSequence"));
        assertTrue(range.contains("m.sequenceNumber = :throughSequence and m.id <= :throughId"));
        assertTrue(range.contains("m.chatId = :chat"));
        assertTrue(range.contains("m.createdAt >= :from")); assertTrue(range.contains("m.createdAt < :to"));
        assertTrue(range.endsWith("order by m.sequenceNumber asc, m.id asc"));
    }

    @Test
    void summaryRejectsClientBodiesWrongChatBadAnchorsLegacyAndIncompleteOrder() throws Exception {
        var rows = summaryRows(); var actor = Map.<String, Object>of(AgentToolRegistry.CTX_ACTOR, "7");
        var valid = Map.<String, Object>of("chat_id", 5, "anchor_message_id", 101, "through_message_id", 102);
        for (String field : List.of("content", "author", "createdAt", "sequenceNumber", "actorUserId", "scope", "confirmed")) {
            var forged = new LinkedHashMap<>(valid); forged.put(field, "client claim");
            assertToolError("BAD_ARG", call("get_messages_from_anchor", actor, forged));
        }
        verify(fixture.messages(), never()).summaryRange(anyLong(), anyLong(), anyLong(), anyLong(), anyLong(), any(), any(), any());
        assertToolError("NOT_FOUND", call("get_messages_from_anchor", actor,
                Map.of("chat_id", 5, "anchor_message_id", 999, "through_message_id", 102)));
        var attribution = mock(MessageRepository.ScopeAttribution.class);
        when(attribution.getChatId()).thenReturn(202L); when(attribution.getCreatedAt()).thenReturn(rows.get(0).getCreatedAt());
        when(fixture.messages().findScopeAttribution(999L)).thenReturn(Optional.of(attribution));
        assertToolError("FORBIDDEN", call("get_messages_from_anchor", actor,
                Map.of("chat_id", 5, "anchor_message_id", 999, "through_message_id", 102)));
        verify(fixture.messages(), never()).findById(999L);
        rows.get(0).setSequenceNumber(null);
        assertToolError("BAD_ARG", call("get_messages_from_anchor", actor, valid));
        rows.get(0).setSequenceNumber(8L); rows.get(0).setRevision(null);
        assertToolError("BAD_ARG", call("get_messages_from_anchor", actor, valid));
        rows.get(0).setRevision(15L); rows.get(0).setIsRecalled(true);
        assertToolError("BAD_ARG", call("get_messages_from_anchor", actor, valid));
        rows.get(0).setIsRecalled(false);
        when(fixture.messages().unorderedSummaryRows(eq(5L), any(), any(), any())).thenReturn(1L);
        assertToolError("BAD_ARG", call("get_messages_from_anchor", actor, valid));
        when(fixture.messages().unorderedSummaryRows(eq(5L), any(), any(), any())).thenReturn(0L);
        for (var malformed : List.of(List.of(rows.get(1)), List.of(rows.get(1), rows.get(0)), List.of(rows.get(0), rows.get(0), rows.get(1)))) {
            when(fixture.messages().summaryRange(eq(5L), eq(8L), eq(101L), eq(9L), eq(102L), any(), any(), any()))
                    .thenReturn(malformed);
            assertToolError("BAD_ARG", call("get_messages_from_anchor", actor, valid));
        }
        when(fixture.messages().summaryRange(eq(5L), eq(8L), eq(101L), eq(9L), eq(102L), any(), any(), any()))
                .thenReturn(java.util.Collections.nCopies(201, rows.get(0)));
        assertToolError("BAD_ARG", call("get_messages_from_anchor", actor, valid));
        verify(fixture.messages(), never()).save(any(Message.class));
    }

    @Test
    void summaryRechecksScopeAndMembershipAfterTheRealBodyQuery() throws Exception {
        var rows = summaryRows();
        when(fixture.messages().summaryRange(eq(5L), eq(8L), eq(101L), eq(9L), eq(102L), any(), any(), any()))
                .thenAnswer(invocation -> { when(fixture.members().existsByChatIdAndUserId(5L, 7L)).thenReturn(false); return rows; });
        assertToolError("FORBIDDEN", call("get_messages_from_anchor", Map.of(AgentToolRegistry.CTX_ACTOR, "7"),
                Map.of("chat_id", 5, "anchor_message_id", 101, "through_message_id", 102)));
        verify(fixture.messages()).summaryRange(eq(5L), eq(8L), eq(101L), eq(9L), eq(102L), any(), any(), any());
        verify(fixture.messages(), never()).save(any(Message.class));
    }

    @Test
    void summaryCannotUseAnAnchorOutsideTheCurrentScopeTimeWindow() throws Exception {
        summaryRows();
        var mapper = new ObjectMapper().findAndRegisterModules();
        var original = mapper.readValue(java.util.Base64.getUrlDecoder().decode(fixture.scopeHeader(7)), ScopeDtos.AuthorizedScope.class);
        var window = new ScopeDtos.TimeRange(Instant.parse("2026-11-20T01:31:00Z"), null, "UTC");
        var narrowed = new ScopeDtos.AuthorizedScope(1, original.grantId(), 7L, original.sessionId(), original.runId(),
                original.bindingVersion(), original.authorizationVersion(), original.sessionGeneration(), original.chatIds(), original.contactUserIds(), window,
                AgentScopeService.key(7L, original.sessionId(), original.sessionGeneration(), original.chatIds(), original.contactUserIds(), window));
        String header = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(mapper.writeValueAsBytes(narrowed));
        var result = spec("get_messages_from_anchor").callHandler().apply(McpTransportContext.create(Map.of(
                AgentToolRegistry.CTX_ACTOR, "7", AgentToolRegistry.CTX_SCOPE, header)),
                new McpSchema.CallToolRequest("get_messages_from_anchor", Map.of("chat_id", 5, "anchor_message_id", 101, "through_message_id", 102), null));
        assertToolError("FORBIDDEN", result);
        verify(fixture.messages(), never()).findById(101L);
        verify(fixture.messages(), never()).summaryRange(anyLong(), anyLong(), anyLong(), anyLong(), anyLong(), any(), any(), any());
    }

    // ---- declarations that must stop the application from starting ----

    public static class Duplicate implements AgentToolProvider {
        @AgentTool(name = "echo_sample", description = "Same name as SampleTools.")
        public Map<String, Object> again(@Actor Long actor) {
            return Map.of();
        }
    }

    public static class UnannotatedParameter implements AgentToolProvider {
        @AgentTool(name = "bad_param", description = "x")
        public Map<String, Object> tool(@Actor Long actor, String chatId) {
            return Map.of();
        }
    }

    public static class NotAMap implements AgentToolProvider {
        @AgentTool(name = "bad_return", description = "x")
        public String tool(@Actor Long actor) {
            return "";
        }
    }

    public static class UnsupportedType implements AgentToolProvider {
        @AgentTool(name = "bad_type", description = "x")
        public Map<String, Object> tool(@ToolParam(name = "flag") Boolean flag) {
            return Map.of();
        }
    }

    public static class OptionalPrimitive implements AgentToolProvider {
        @AgentTool(name = "bad_optional", description = "x")
        public Map<String, Object> tool(@ToolParam(name = "limit", required = false) int limit) {
            return Map.of();
        }
    }

    public static class Hidden implements AgentToolProvider {
        @AgentTool(name = "bad_visibility", description = "x")
        Map<String, Object> tool(@Actor Long actor) {
            return Map.of();
        }
    }

    @Test
    void invalidDeclarationsFailAtStartup() {
        assertTrue(assertThrows(IllegalStateException.class,
                () -> new AgentToolRegistry(List.of(sample, new Duplicate()))).getMessage().contains("echo_sample"));
        for (AgentToolProvider broken : List.of(new UnannotatedParameter(), new NotAMap(), new UnsupportedType(),
                new OptionalPrimitive(), new Hidden())) {
            assertThrows(IllegalStateException.class, () -> new AgentToolRegistry(List.of(broken)),
                    broken.getClass().getSimpleName());
        }
    }
}
