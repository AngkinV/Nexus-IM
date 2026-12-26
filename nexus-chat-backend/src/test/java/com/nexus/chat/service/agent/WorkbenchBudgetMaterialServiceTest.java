package com.nexus.chat.service.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.service.agent.AgentProviderService.ResolvedProvider;
import com.nexus.chat.service.agent.workbench.CanonicalJsonV3;
import com.nexus.chat.service.agent.workbench.WorkbenchBudgetMaterialService;
import com.nexus.chat.service.agent.workbench.WorkbenchBudgetMaterialService.BudgetMaterial;
import com.nexus.chat.service.agent.workbench.WorkbenchBudgetMaterialService.BudgetMaterialRequest;
import com.nexus.chat.service.agent.workbench.WorkbenchBudgetProperties;
import com.nexus.chat.service.agent.workbench.WorkbenchException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WorkbenchBudgetMaterialServiceTest {
    // Shared hardcoded RFC 8785 cross-language vectors (verified identically in Python test)
    private static final String EXPECTED_NUMBERS_TEXT =
            "{\"a\":0,\"b\":0,\"c\":5e-324,\"d\":0.000001,\"e\":1e-7,\"f\":100000000000000000000,\"g\":1e+21}";
    private static final String EXPECTED_NUMBERS_SHA256 =
            "ef6dac4b4ceeb36eea2eeb02d7d889d44f0bb3c659987222227c134fa97b9b54";

    private static final String EMOJI = new String(Character.toChars(0x1F600));
    private static final String PUA_E000 = String.valueOf((char) 0xE000);
    private static final String NONCHAR_FFFF = String.valueOf((char) 0xFFFF);
    private static final String EXPECTED_UTF16_TEXT =
            "{\"a\":1,\"" + EMOJI + "\":2,\"" + PUA_E000 + "\":3,\"" + NONCHAR_FFFF + "\":4}";
    private static final String EXPECTED_UTF16_SHA256 =
            "51208543cd7e49b25dd75813a4212d908b0c7c7d07ca6eadd645f87cc17768f7";

    private static final String EXPECTED_FRAME_SHA256 =
            "de61147e17ec03846069174318191cbfa50480ae8b0194af58a78050b5c8a780";
    private static final String EXPECTED_SEMANTIC_17_SHA256 =
            "df7d6ec0d04ff54c303fce1545749f185dbda09a010a1fe4f56cf7be384e5896";

    private final ObjectMapper mapper = new ObjectMapper();
    private final Clock fixedClock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC);

    private static final class StubProviderService extends AgentProviderService {
        private final ResolvedProvider resolved;
        private final ObjectNode catalogResponse;

        StubProviderService(ObjectMapper mapper, ResolvedProvider resolved, ObjectNode catalogResponse) {
            super(null, null, mapper, null, null, null);
            this.resolved = resolved;
            this.catalogResponse = catalogResponse;
        }

        @Override
        public Optional<ResolvedProvider> resolveForRequest(Long userId, Long providerId) {
            return Optional.ofNullable(resolved);
        }

        @Override
        public ObjectNode catalog(Long userId, Long providerId) {
            return catalogResponse == null ? null : catalogResponse.deepCopy();
        }
    }

    private WorkbenchBudgetMaterialService serviceWith(int policyInput, int policyOutput, int catalogInput, int catalogOutput) {
        ResolvedProvider resolved = new ResolvedProvider(
                7L, "openai", "Test Channel", "https://secret.example.invalid/v1", "gpt-test", "sk-secret-raw-key");
        ObjectNode catalog = mapper.createObjectNode();
        catalog.put("status", "ready");
        catalog.put("revision", "rev-1");
        ArrayNode models = catalog.putArray("models");
        models.addObject()
                .put("id", "gpt-test")
                .put("maxInputTokens", catalogInput)
                .put("maxOutputTokens", catalogOutput);

        WorkbenchBudgetProperties props = new WorkbenchBudgetProperties(policyInput, policyOutput, "wb-budget-v1");
        return new WorkbenchBudgetMaterialService(new StubProviderService(mapper, resolved, catalog), props, mapper, fixedClock);
    }

    private ArrayNode sampleMessages() {
        ArrayNode messages = mapper.createArrayNode();
        messages.addObject().put("role", "system").put("content", "be concise");
        return messages;
    }

    private ArrayNode sampleToolsWithFloatZeroAndUtf16Keys() {
        ArrayNode tools = mapper.createArrayNode();
        ObjectNode tool = tools.addObject();
        tool.put("name", "fetch");
        ObjectNode params = tool.putObject("parameters");
        params.put("type", "object");
        ObjectNode limit = params.putObject("properties").putObject("limit");
        limit.put(PUA_E000, 1);
        limit.put("type", "number");
        limit.put("minimum", 0.0d);
        limit.put(EMOJI, 2);
        return tools;
    }

    @Test
    void canonicalJsonV3MatchesCrossLanguageHardcodedRfc8785Vectors() {
        ObjectNode numbers = mapper.createObjectNode();
        numbers.put("g", 1e21d);
        numbers.put("f", 1e20d);
        numbers.put("e", 1e-7d);
        numbers.put("d", 1e-6d);
        numbers.put("c", Double.MIN_VALUE);
        numbers.put("b", -0.0d);
        numbers.put("a", 0.0d);
        assertArrayEquals(EXPECTED_NUMBERS_TEXT.getBytes(StandardCharsets.UTF_8), CanonicalJsonV3.bytes(numbers));
        assertEquals(EXPECTED_NUMBERS_SHA256, CanonicalJsonV3.hash(numbers));

        ObjectNode utf16 = mapper.createObjectNode();
        utf16.put(NONCHAR_FFFF, 4);
        utf16.put(PUA_E000, 3);
        utf16.put(EMOJI, 2);
        utf16.put("a", 1);
        assertArrayEquals(EXPECTED_UTF16_TEXT.getBytes(StandardCharsets.UTF_8), CanonicalJsonV3.bytes(utf16));
        assertEquals(EXPECTED_UTF16_SHA256, CanonicalJsonV3.hash(utf16));

        ObjectNode frame = mapper.createObjectNode();
        frame.set("messages", sampleMessages());
        frame.set("tools", sampleToolsWithFloatZeroAndUtf16Keys());
        assertEquals(EXPECTED_FRAME_SHA256, CanonicalJsonV3.hash(frame));

        ObjectNode semantic17 = mapper.createObjectNode();
        semantic17.put("schemaVersion", WorkbenchBudgetMaterialService.SCHEMA_VERSION);
        semantic17.put("providerId", 7L);
        semantic17.put("providerAdapter", "openai");
        semantic17.put("model", "gpt-test");
        semantic17.put("profileId", "prof-1");
        semantic17.put("profileVersion", "3");
        semantic17.put("policyVersion", "wb-budget-v1");
        semantic17.put("inputCapSource", "clamped_policy_and_catalog");
        semantic17.put("outputCapSource", "explicit_policy");
        semantic17.put("requestedOutputMode", "explicit");
        semantic17.put("estimationMethod", WorkbenchBudgetMaterialService.ESTIMATION_METHOD);
        semantic17.put("totalEstimateBudgetTokens", 4096);
        semantic17.put("reservedOutputTokens", 512);
        semantic17.put("fixedFrameEstimatedTokens", 512);
        semantic17.put("effectiveInputEstimateCapacity", 3072);
        semantic17.put("fixedFrameDeductedOnce", true);
        semantic17.put("fixedFrameDigest", EXPECTED_FRAME_SHA256);
        assertEquals(EXPECTED_SEMANTIC_17_SHA256, CanonicalJsonV3.hash(semantic17));
    }

    @Test
    void illegalRequestedMaxOutputTokensFailsWith40003BadPlanNodeNot40903() {
        WorkbenchBudgetMaterialService service = serviceWith(8192, 1024, 16384, 2048);
        List<JsonNode> invalidInputs = List.of(
                BooleanNode.FALSE,
                BooleanNode.TRUE,
                IntNode.valueOf(0),
                IntNode.valueOf(-1),
                DoubleNode.valueOf(1.5d),
                DoubleNode.valueOf(128.0d),
                TextNode.valueOf("unknown"),
                TextNode.valueOf("128"),
                TextNode.valueOf("AUTO"),
                LongNode.valueOf(3_000_000_000L),
                mapper.createObjectNode(),
                mapper.createArrayNode());

        for (JsonNode badValue : invalidInputs) {
            BudgetMaterialRequest request = new BudgetMaterialRequest(
                    42L, "sess-1", "run-1", 7L, "prof-1", "3",
                    badValue, sampleMessages(), mapper.createArrayNode());
            WorkbenchException ex = assertThrows(WorkbenchException.class, () -> service.produce(request));
            assertEquals(AgentErrorCode.AGENT_WORKBENCH_40003, ex.getCode());
            assertNotEquals(AgentErrorCode.AGENT_WORKBENCH_40903, ex.getCode());
            assertEquals("bad_plan_node", ex.reason());
        }
    }

    @Test
    void validNullAutoAndPositiveOutputClampStrictlyAndMatchCrossLanguageFrameDigest() {
        WorkbenchBudgetMaterialService service = serviceWith(4096, 512, 8192, 2048);

        BudgetMaterial fromNull = service.produce(new BudgetMaterialRequest(
                42L, "sess-1", "run-1", 7L, "prof-1", "3",
                NullNode.getInstance(), sampleMessages(), sampleToolsWithFloatZeroAndUtf16Keys()));
        BudgetMaterial fromAuto = service.produce(new BudgetMaterialRequest(
                42L, "sess-2", "run-2", 7L, "prof-1", "3",
                TextNode.valueOf("auto"), sampleMessages(), sampleToolsWithFloatZeroAndUtf16Keys()));
        BudgetMaterial fromClampedInt = service.produce(new BudgetMaterialRequest(
                42L, "sess-1", "run-1", 7L, "prof-1", "3",
                IntNode.valueOf(9999), sampleMessages(), sampleToolsWithFloatZeroAndUtf16Keys()));
        BudgetMaterial fromTighterInt = service.produce(new BudgetMaterialRequest(
                42L, "sess-1", "run-1", 7L, "prof-1", "3",
                IntNode.valueOf(256), sampleMessages(), sampleToolsWithFloatZeroAndUtf16Keys()));

        assertEquals(512, fromNull.reservedOutputTokens());
        assertEquals("auto", fromNull.requestedOutputMode());
        assertEquals(512, fromAuto.reservedOutputTokens());
        assertEquals(fromNull.semanticBudgetHash(), fromAuto.semanticBudgetHash());
        assertNotEquals(fromNull.provenanceHash(), fromAuto.provenanceHash());

        assertEquals(512, fromClampedInt.reservedOutputTokens());
        assertEquals("explicit", fromClampedInt.requestedOutputMode());
        assertEquals(256, fromTighterInt.reservedOutputTokens());
        assertEquals(EXPECTED_FRAME_SHA256, fromNull.fixedFrameDigest());

        String serializedMetadata = fromNull.toMetadataJson(mapper).toString();
        assertFalse(serializedMetadata.contains("sk-secret-raw-key"));
        assertFalse(serializedMetadata.contains("secret.example.invalid"));
    }
}
