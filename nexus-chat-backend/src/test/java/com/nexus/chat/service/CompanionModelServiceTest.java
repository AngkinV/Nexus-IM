package com.nexus.chat.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.model.CompanionMessage;
import com.nexus.chat.model.CompanionModelBinding;
import com.nexus.chat.model.CompanionRole;
import com.nexus.chat.model.ModelCredential;
import com.nexus.chat.service.agent.AgentProviderService.ResolvedProvider;
import com.nexus.chat.service.agent.PythonModelGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** At the gateway boundary: no supplier, socket, environment credential or database. */
class CompanionModelServiceTest {
    private static final long OWNER = 7;
    private static final String BASE = "https://fixture.invalid/custom-root/";
    private static final String STATE = "<state>{\"mood\":\"warm\"}</state>\n";
    private final PythonModelGateway gateway = mock(PythonModelGateway.class);
    private final CompanionCryptoService crypto = mock(CompanionCryptoService.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final CompanionModelService service = new CompanionModelService(crypto, gateway, 23);
    private final ModelCredential credential = new ModelCredential();
    private final CompanionModelBinding binding = new CompanionModelBinding();
    private final CompanionRole role = new CompanionRole();
    private final CompanionMessage user = new CompanionMessage();

    @BeforeEach void setup() {
        role.setName("旅人");
        binding.setUserId(OWNER);
        binding.setProvider("gemini");
        binding.setModelName("role-model");
        binding.setTemperature(.65);
        binding.setMaxOutputTokens(1777);
        credential.setId(42L);
        credential.setUserId(OWNER);
        credential.setProvider("gemini");
        credential.setDisplayName("Fixture channel");
        credential.setBaseUrl(BASE);
        credential.setDefaultModel("channel-model");
        credential.setApiKeyEncrypted("test-ciphertext");
        when(crypto.decrypt("test-ciphertext")).thenReturn("test-key");
        user.setSenderType(CompanionMessage.SenderType.user);
        user.setContent("你好。");
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void projectedPayloadIsPassedUnchangedToTheGateway(boolean streaming) {
        user.setId(11L);
        var assistant = new CompanionMessage();
        assistant.setId(12L); assistant.setSenderType(CompanionMessage.SenderType.role);
        assistant.setContent("合成角色猜测，不是用户事实");
        var fallback = new CompanionMessage();
        fallback.setId(13L); fallback.setSenderType(CompanionMessage.SenderType.role);
        fallback.setContent("兜底反例"); fallback.setFallback(true);
        var empty = new CompanionMessage();
        empty.setId(14L); empty.setSenderType(CompanionMessage.SenderType.role); empty.setContent(" ");
        var ctx = context();
        var projection = CompanionPromptBuilder.project(ctx, List.of(user, assistant, fallback, empty));
        assertEquals(List.of(11L, 12L), projection.rawMessageIds());
        assertEquals("assistant", projection.messages().get(2).get("role"));
        // Mutating original entities cannot silently change the payload/provenance snapshot.
        user.setContent("装配之后的交错修改"); assistant.setFallback(true);
        when(gateway.complete(eq(OWNER), any(), same(projection.messages()), anyDouble(), anyInt(), anyInt()))
                .thenReturn(envelope("嗯。"));
        when(gateway.stream(eq(OWNER), any(), same(projection.messages()), anyDouble(), anyInt(), anyInt(), any()))
                .thenReturn(envelope("嗯。"));
        var reply = streaming ? service.streamProjectedReply(ctx, projection, binding, credential, piece -> {})
                : service.generateProjectedReply(ctx, projection, binding, credential);
        assertTrue(reply.success());
        assertEquals("你好。", projection.messages().get(1).get("content"));
        if (streaming) verify(gateway).stream(eq(OWNER), any(), same(projection.messages()), anyDouble(), anyInt(), anyInt(), any());
        else verify(gateway).complete(eq(OWNER), any(), same(projection.messages()), anyDouble(), anyInt(), anyInt());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void budgetFittingFreezesExactlyTheRowsAndIdsSentToEitherTransport(boolean streaming) {
        var oldUser = new CompanionMessage();
        oldUser.setId(11L); oldUser.setSenderType(CompanionMessage.SenderType.user); oldUser.setContent("旧".repeat(10000));
        var oldRole = new CompanionMessage();
        oldRole.setId(12L); oldRole.setSenderType(CompanionMessage.SenderType.role); oldRole.setContent("旧角色回复");
        var transientUser = new CompanionMessage();
        transientUser.setSenderType(CompanionMessage.SenderType.user); transientUser.setContent("尚无持久ID");
        var transientReply = new CompanionMessage();
        transientReply.setId(13L); transientReply.setSenderType(CompanionMessage.SenderType.role); transientReply.setContent("中间回复");
        var fallback = new CompanionMessage();
        fallback.setId(14L); fallback.setSenderType(CompanionMessage.SenderType.role); fallback.setContent("不应装配"); fallback.setFallback(true);
        user.setId(15L);
        var ctx = context();
        var history = List.of(oldUser, oldRole, transientUser, transientReply, fallback, user);
        var unfitted = CompanionPromptBuilder.project(ctx, history);
        long input = CompanionPromptBuilder.estimatedInputTokens(CompanionPromptBuilder.project(ctx, List.of(user)).messages());
        binding.setContextHorizon(Math.toIntExact(input + binding.getMaxOutputTokens()));
        var fitted = CompanionPromptBuilder.project(ctx, history, CompanionModelService.inputBudget(binding));
        assertEquals(List.of(15L), fitted.rawMessageIds());
        assertEquals(2, fitted.messages().size());
        assertEquals(Map.of("role", "user", "content", "你好。"), fitted.messages().get(1));
        assertEquals(List.of(11L, 12L, 13L, 15L), unfitted.rawMessageIds());
        assertEquals(6, unfitted.messages().size());
        assertEquals("旧".repeat(10000), oldUser.getContent());
        assertThrows(UnsupportedOperationException.class, () -> fitted.messages().remove(1));
        assertThrows(UnsupportedOperationException.class, () -> fitted.rawMessageIds().clear());
        when(gateway.complete(eq(OWNER), any(), same(fitted.messages()), anyDouble(), anyInt(), anyInt())).thenReturn(envelope("预算内"));
        when(gateway.stream(eq(OWNER), any(), same(fitted.messages()), anyDouble(), anyInt(), anyInt(), any())).thenReturn(envelope("预算内"));
        var result = streaming ? service.streamProjectedReply(ctx, fitted, binding, credential, piece -> {})
                : service.generateProjectedReply(ctx, fitted, binding, credential);
        assertTrue(result.success());
        if (streaming) verify(gateway).stream(eq(OWNER), any(), same(fitted.messages()), anyDouble(), anyInt(), anyInt(), any());
        else verify(gateway).complete(eq(OWNER), any(), same(fitted.messages()), anyDouble(), anyInt(), anyInt());
        reset(gateway);
        when(gateway.complete(eq(OWNER), any(), eq(fitted.messages()), anyDouble(), anyInt(), anyInt())).thenReturn(envelope("预算内"));
        when(gateway.stream(eq(OWNER), any(), eq(fitted.messages()), anyDouble(), anyInt(), anyInt(), any())).thenReturn(envelope("预算内"));
        var direct = streaming ? service.streamReply(ctx, history, binding, credential, piece -> {})
                : service.generateReply(ctx, history, binding, credential);
        assertTrue(direct.success(), "direct entry must fit history before making its projection");
        if (streaming) verify(gateway).stream(eq(OWNER), any(), eq(fitted.messages()), anyDouble(), anyInt(), anyInt(), any());
        else verify(gateway).complete(eq(OWNER), any(), eq(fitted.messages()), anyDouble(), anyInt(), anyInt());
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void anOversizedFrozenProjectionIsRejectedRatherThanSilentlyChangingItsReceipt(boolean streaming) {
        user.setId(11L); user.setContent("不能省略的当前输入".repeat(10000));
        var ctx = context();
        var projection = CompanionPromptBuilder.project(ctx, List.of(user));
        binding.setContextHorizon(32000); binding.setMaxOutputTokens(Integer.MAX_VALUE);
        var result = streaming ? service.streamProjectedReply(ctx, projection, binding, credential, piece -> fail("zero deltas on refusal"))
                : service.generateProjectedReply(ctx, projection, binding, credential);
        assertFalse(result.success());
        assertEquals("CONTEXT_LENGTH", result.error().path("code").asText());
        assertEquals(List.of(11L), projection.rawMessageIds());
        assertEquals(user.getContent(), projection.messages().get(1).get("content"));
        verifyNoInteractions(gateway);
    }

    @Test void blockingReplyUsesCredentialOwnerStoredChannelRolePromptAndSampling() {
        when(gateway.complete(eq(OWNER), eq(cfg("role-model")), argThat(messages ->
                messages.size() == 2 && messages.get(0).get("content").contains("你是旅人")
                        && messages.get(0).get("content").contains("<state>")
                        && messages.get(1).equals(Map.of("role", "user", "content", "你好。"))),
                eq(.65), eq(1777), eq(23))).thenReturn(envelope(STATE + "坐吧。"));
        var result = service.generateReply(context(), List.of(user), binding, credential);
        assertTrue(result.success());
        assertEquals(STATE + "坐吧。", result.content());
        assertNull(result.error());
    }

    @Test void automaticOutputIsPassedAsAbsentAndLargeExplicitBudgetsAreNotClamped() {
        binding.setContextHorizon(1000000);
        binding.setMaxOutputTokens(null);
        when(gateway.complete(eq(OWNER), any(), anyList(), eq(.65), isNull(), eq(23))).thenReturn(envelope("Automatic reply"));
        assertTrue(service.generateReply(context(), List.of(user), binding, credential).success());
        binding.setMaxOutputTokens(131072);
        when(gateway.complete(eq(OWNER), any(), anyList(), eq(.65), eq(131072), eq(23))).thenReturn(envelope("Large reply"));
        assertTrue(service.generateReply(context(), List.of(user), binding, credential).success());
    }

    @ParameterizedTest @ValueSource(strings = {"", "   ", "<state>{\"mood\":\"warm\"}</state>\n"})
    void probeRequiresVisibleTextEvenWithSuccessfulCompletion(String raw) {
        probeResult(raw);
        var reply = service.probe(context(), List.of(user), binding, credential);
        assertFalse(reply.success());
        assertEquals("EMPTY_CONTENT", reply.error().path("code").asText());
    }

    @Test void probeUsesRoleReplyParametersAndReturnsOnlyVisibleText() {
        probeResult(STATE + "坐吧。");
        var reply = service.probe(context(), List.of(user), binding, credential);
        assertTrue(reply.success());
        assertEquals("坐吧。", reply.content());
    }

    @Test void missingStoredModelFailsWithoutGuessingOrCallingPython() {
        binding.setModelName("   ");
        credential.setDefaultModel(null);
        var result = service.generateReply(context(), List.of(user), binding, credential);
        assertFalse(result.success());
        assertNotNull(result.error());
        verifyNoInteractions(gateway);
    }

    @Test void noRoleOverrideUsesOnlyTheSavedModelOnTheSameChannel() {
        binding.setModelName(null);
        when(gateway.complete(eq(OWNER), eq(cfg("channel-model")), anyList(), eq(.65), eq(1777), eq(23)))
                .thenReturn(envelope("来了。"));
        assertEquals("来了。", service.generateReply(context(), List.of(user), binding, credential).content());
    }

    @Test void keylessLocalChannelDoesNotBorrowAnotherCredential() {
        binding.setProvider("ollama");
        credential.setProvider("ollama");
        credential.setApiKeyEncrypted(null);
        when(gateway.complete(eq(OWNER), argThat(c -> c.provider().equals("ollama") && c.apiKeyPlain() == null),
                anyList(), anyDouble(), anyInt(), anyInt())).thenReturn(envelope("你好"));
        assertTrue(service.generateReply(context(), List.of(user), binding, credential).success());
        verifyNoInteractions(crypto);
    }

    @Test void nonStopResponseCannotBeTreatedAsCompleted() {
        var raw = mapper.createObjectNode().put("text", "partial").put("finishReason", "length");
        var outcome = CompanionModelService.ModelReply.from(raw);
        assertFalse(outcome.success());
        assertTrue(outcome.partial());
    }

    @Test void aMismatchedBindingCannotConstructACallEvenIfPassedToModelServiceDirectly() {
        binding.setEndpoint("https://old.invalid/root");
        assertFalse(service.generateReply(context(), List.of(user), binding, credential).success());
        binding.setEndpoint(null);
        binding.setProvider("other");
        assertFalse(service.generateReply(context(), List.of(user), binding, credential).success());
        verifyNoInteractions(gateway);
    }

    @Test void preservesTypedErrorAndAlreadyStreamedDeltasWithoutCallingCompletionAgain() {
        var rate = mapper.createObjectNode().put("code", "RATE_LIMIT").put("summary", "wait")
                .put("httpStatus", 429).put("upstreamCode", "slow_down").put("retryAfterSeconds", 5);
        when(gateway.stream(eq(OWNER), eq(cfg("role-model")), anyList(), eq(.65), eq(1777), eq(23), any()))
                .thenAnswer(inv -> {
                    Consumer<String> out = inv.getArgument(6);
                    out.accept(STATE);
                    out.accept("半句");
                    return mapper.createObjectNode().put("text", STATE + "半句").put("finishReason", "error")
                            .put("partial", true).set("error", rate);
                });
        var deltas = new ArrayList<String>();
        var reply = service.streamReply(context(), List.of(user), binding, credential, deltas::add);
        assertEquals(List.of(STATE, "半句"), deltas);
        assertEquals(STATE + "半句", reply.content());
        assertTrue(reply.partial());
        assertFalse(reply.success());
        assertEquals(rate, reply.error());
        verify(gateway, never()).complete(anyLong(), any(), anyList(), anyDouble(), anyInt(), anyInt());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void callbackExceptionUnwindsTheStreamImmediately(boolean readerGone) {
        RuntimeException failure = readerGone ? new CompanionModelService.ReaderGone() : new IllegalStateException("consumer");
        int[] delivered = {0};
        when(gateway.stream(anyLong(), any(), anyList(), anyDouble(), anyInt(), anyInt(), any())).thenAnswer(inv -> {
            Consumer<String> out = inv.getArgument(6);
            out.accept("第一段");
            out.accept("第二段");
            fail("callback must abort the read, not be treated as a model error");
            return null;
        });
        assertSame(failure, assertThrows(RuntimeException.class, () -> service.streamReply(
                context(), List.of(user), binding, credential, piece -> {
                    if (++delivered[0] == 2) throw failure;
                })));
        assertEquals(2, delivered[0]);
    }

    @Test void voiceClosingAndGuestUseTheSameChannelAndKeepTheirExistingFormats() {
        when(gateway.complete(eq(OWNER), eq(cfg("role-model")), anyList(), eq(.9), eq(400), eq(23)))
                .thenReturn(envelope("（我想留下。）"));
        when(gateway.complete(eq(OWNER), eq(cfg("role-model")), anyList(), eq(.8), eq(300), eq(8)))
                .thenReturn(envelope("再见。===他们在雨中道别。"));
        when(gateway.complete(eq(OWNER), eq(cfg("role-model")), anyList(), eq(.95), eq(400), eq(8)))
                .thenReturn(envelope("名字：木叶\n性格：坦诚\n语气：短句\n开场：你好。"));
        assertEquals("（我想留下。）", service.generateInnerVoice(role, List.of(user), binding, credential, null, 20).content());
        assertEquals(new CompanionModelService.ClosingReply("再见。", "他们在雨中道别。"),
                service.generateClosing(role, List.of(user), binding, credential, "late-rain"));
        var guest = service.generateRole(binding, credential, "empty-bar");
        assertEquals("木叶", guest.name());
        assertEquals("你好。", guest.greeting());
    }

    private void probeResult(String content) {
        when(gateway.complete(eq(OWNER), eq(cfg("role-model")), argThat(messages ->
                messages.get(0).get("content").contains("<state>")
                        && messages.get(1).equals(Map.of("role", "user", "content", "你好。"))),
                eq(.65), eq(1777), eq(23))).thenReturn(envelope(content));
    }

    private JsonNode envelope(String text) {
        return mapper.createObjectNode().put("text", text).put("finishReason", "stop").put("partial", false).putNull("error");
    }

    private ResolvedProvider cfg(String model) {
        return new ResolvedProvider(42L, "gemini", "Fixture channel", BASE, model, "test-key");
    }

    private CompanionPromptBuilder.Context context() {
        return new CompanionPromptBuilder.Context(role, "empty-bar", 95, null, null, List.of(), true);
    }
}
