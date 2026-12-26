package com.nexus.chat.service.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.service.agent.workbench.CanonicalJsonV3;
import com.nexus.chat.service.agent.workbench.CanonicalUnitRecipeBuilder;
import com.nexus.chat.service.agent.workbench.CanonicalUnitRecipeBuilder.BudgetInput;
import com.nexus.chat.service.agent.workbench.CanonicalUnitRecipeBuilder.BuiltUnitRoute;
import com.nexus.chat.service.agent.workbench.CanonicalUnitRecipeBuilder.CompletedParentUnit;
import com.nexus.chat.service.agent.workbench.CanonicalUnitRecipeBuilder.LogicalRouteContext;
import com.nexus.chat.service.agent.workbench.CanonicalUnitRecipeBuilder.RawSourceMessage;
import com.nexus.chat.service.agent.workbench.WorkbenchBudgetMaterialService;
import com.nexus.chat.service.agent.workbench.WorkbenchException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkbenchCanonicalRecipeTest {
    private static final Set<String> EXPECTED_15_KEYS = Set.of(
            "routeSchemaVersion",
            "logicalNodeId",
            "summaryNodeId",
            "unitKind",
            "unitRole",
            "catalogId",
            "unitOrdinal",
            "nodeTaskInputHash",
            "nodeBindingsHash",
            "outputSchemaVersion",
            "rawSourceBindings",
            "parentEdges",
            "logicalInputCoverage",
            "exportsCatalog",
            "exportsLogical");

    private static final String TASK_HASH = "a".repeat(64);
    private static final String BINDINGS_HASH = "b".repeat(64);
    private static final String SEMANTIC_BUDGET_HASH = "c".repeat(64);
    private static final String SUMMARY_IDENTITY_HASH = "d".repeat(64);

    private final ObjectMapper mapper = new ObjectMapper();
    private final CanonicalUnitRecipeBuilder builder = new CanonicalUnitRecipeBuilder(mapper);

    private BudgetInput budgetWithEffectiveInput(int effectiveInputCapacity) {
        int fixedFrame = 512;
        int reservedOutput = 256;
        int total = effectiveInputCapacity + fixedFrame + reservedOutput;
        return new BudgetInput(
                total,
                reservedOutput,
                fixedFrame,
                effectiveInputCapacity,
                SEMANTIC_BUDGET_HASH,
                WorkbenchBudgetMaterialService.ESTIMATION_METHOD);
    }

    private LogicalRouteContext singleCatalogContext(String catalogId) {
        return new LogicalRouteContext(
                "node_sum",
                TASK_HASH,
                BINDINGS_HASH,
                "wb-summary-1",
                Set.of(0),
                Set.of(0, 1),
                Set.of(catalogId));
    }

    private RawSourceMessage rawMessage(int refIdx, long chatId, long msgId, long ts, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return new RawSourceMessage(
                refIdx, chatId, msgId, 1L, ts, bytes, CanonicalJsonV3.sha256(bytes), 0L, bytes.length);
    }

    private Set<String> fieldNames(ObjectNode node) {
        Set<String> names = new HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private ObjectNode recomputeSummaryId(ObjectNode definition) {
        ObjectNode copy = definition.deepCopy();
        copy.remove("summaryNodeId");
        String recomputed = "su_" + CanonicalJsonV3.hash(copy).substring(0, 32);
        copy.put("summaryNodeId", recomputed);
        return copy;
    }

    @Test
    void sortsByTimestampChatMessageStartEndAndReconstructsDeterministically() {
        byte[] full = "alpha-beta-gamma".getBytes(StandardCharsets.UTF_8);
        String sha = CanonicalJsonV3.sha256(full);

        // Distinct message with smaller chatId (5 < 10) and later timestamp (2000 > 1000)
        // proves timestampMs takes precedence without colliding with (chat=10, msg=1).
        RawSourceMessage late = rawMessage(1, 5L, 1L, 2000L, "late");
        RawSourceMessage earlyChat2 = rawMessage(1, 20L, 1L, 1000L, "chat2");
        RawSourceMessage earlyChat1Msg2 = rawMessage(1, 10L, 2L, 1000L, "msg2");
        RawSourceMessage sliceSecond = new RawSourceMessage(
                1, 10L, 1L, 1L, 1000L, Arrays.copyOfRange(full, 6, 16), sha, 6L, 16L);
        RawSourceMessage sliceFirst = new RawSourceMessage(
                1, 10L, 1L, 1L, 1000L, Arrays.copyOfRange(full, 0, 6), sha, 0L, 6L);

        List<RawSourceMessage> shuffledA = List.of(late, earlyChat2, sliceSecond, earlyChat1Msg2, sliceFirst);
        List<RawSourceMessage> shuffledB = List.of(earlyChat1Msg2, sliceFirst, late, sliceSecond, earlyChat2);

        LogicalRouteContext ctx = singleCatalogContext("cat_1");
        BudgetInput budget = budgetWithEffectiveInput(16_384);

        List<BuiltUnitRoute> routesA = builder.buildPieces(ctx, budget, "cat_1", 0, true, shuffledA);
        List<BuiltUnitRoute> routesB = builder.buildPieces(ctx, budget, "cat_1", 0, true, shuffledB);

        assertEquals(1, routesA.size());
        ObjectNode def = routesA.get(0).definition();
        assertEquals(EXPECTED_15_KEYS, fieldNames(def));
        assertEquals("wb-unit-route-v2", def.path("routeSchemaVersion").asText());
        assertEquals("piece", def.path("unitKind").asText());
        assertEquals("catalog_terminal", def.path("unitRole").asText());
        assertTrue(def.path("exportsCatalog").asBoolean());
        assertTrue(def.path("exportsLogical").asBoolean());
        assertEquals(0, def.path("unitOrdinal").asInt());

        // Independent reference expected order: (ts, chat, msg, start, end) with zero overlap/duplication/omission
        long[][] expectedOrder = {
                {10L, 1L, 0L, 6L},
                {10L, 1L, 6L, 16L},
                {10L, 2L, 0L, 4L},
                {20L, 1L, 0L, 5L},
                {5L, 1L, 0L, 4L}
        };
        ArrayNode rawBindings = (ArrayNode) def.get("rawSourceBindings");
        assertEquals(expectedOrder.length, rawBindings.size());
        for (int i = 0; i < expectedOrder.length; i++) {
            assertEquals(i, rawBindings.get(i).path("sourceIndex").asInt());
            var src = rawBindings.get(i).get("source");
            assertEquals(expectedOrder[i][0], src.path("chatId").asLong());
            assertEquals(expectedOrder[i][1], src.path("messageId").asLong());
            assertEquals(expectedOrder[i][2], src.path("startByte").asLong());
            assertEquals(expectedOrder[i][3], src.path("endByte").asLong());
            assertEquals(1L, src.path("contentRevision").asLong());
        }
        // Same-message slices share the full-body sha256 and reconstruct [0, 16) contiguously
        assertEquals(sha, rawBindings.get(0).path("source").path("bodySha256").asText());
        assertEquals(sha, rawBindings.get(1).path("source").path("bodySha256").asText());
        assertEquals(rawBindings.get(0).path("source").path("endByte").asLong(),
                rawBindings.get(1).path("source").path("startByte").asLong());

        // Independent JCS determinism & summaryNodeId reference check
        assertEquals(routesA.get(0).summaryNodeId(), routesB.get(0).summaryNodeId());
        assertEquals(routesA.get(0).unitDefinitionHash(), routesB.get(0).unitDefinitionHash());
        ObjectNode seed = def.deepCopy();
        seed.remove("summaryNodeId");
        assertEquals("su_" + CanonicalJsonV3.hash(seed).substring(0, 32), def.path("summaryNodeId").asText());
    }

    @Test
    void splitsMultiByteUtf8OnScalarBoundaryWithoutOverlapGapOrReplacement() throws Exception {
        // 4094 ASCII bytes + 4-byte emoji (bytes 4094..4098 crosses 4096!) + 3-byte CJK + tail
        StringBuilder sb = new StringBuilder();
        sb.append("x".repeat(4094));
        sb.append("😀"); // U+1F600 (4 UTF-8 bytes)
        sb.append("中".repeat(1400)); // 4200 UTF-8 bytes of 3-byte CJK
        byte[] fullBytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        assertEquals(4094 + 4 + 4200, fullBytes.length);

        RawSourceMessage msg = new RawSourceMessage(
                1, 101L, 55L, 1L, 5000L, fullBytes, CanonicalJsonV3.sha256(fullBytes), 0L, fullBytes.length);

        List<BuiltUnitRoute> routes = builder.buildPieces(
                singleCatalogContext("cat_utf8"), budgetWithEffectiveInput(32_768), "cat_utf8", 0, true, List.of(msg));

        // All slices fit into 1 piece under large budget, each slice <= 4096 bytes on scalar boundaries
        assertEquals(1, routes.size());
        ArrayNode bindings = (ArrayNode) routes.get(0).definition().get("rawSourceBindings");
        assertEquals(3, bindings.size());

        // Independent exact boundary assertions:
        // Slice 0 must stop at 4094 (cannot split 4-byte emoji at 4096)
        assertEquals(0L, bindings.get(0).path("source").path("startByte").asLong());
        assertEquals(4094L, bindings.get(0).path("source").path("endByte").asLong());
        // Slice 1 starts at 4094, contains 4-byte emoji + floor(4092/3)=1364 CJK chars = 4096 bytes -> ends at 8190
        assertEquals(4094L, bindings.get(1).path("source").path("startByte").asLong());
        assertEquals(8190L, bindings.get(1).path("source").path("endByte").asLong());
        // Slice 2 covers remaining 36 CJK chars (108 bytes) -> 8190..8298
        assertEquals(8190L, bindings.get(2).path("source").path("startByte").asLong());
        assertEquals(fullBytes.length, bindings.get(2).path("source").path("endByte").asLong());

        ByteArrayOutputStream reconstructed = new ByteArrayOutputStream();
        long expectedCursor = 0L;
        for (int i = 0; i < bindings.size(); i++) {
            long start = bindings.get(i).path("source").path("startByte").asLong();
            long end = bindings.get(i).path("source").path("endByte").asLong();
            assertEquals(expectedCursor, start);
            assertTrue(end > start && (end - start) <= 4096);
            byte[] slice = Arrays.copyOfRange(fullBytes, (int) start, (int) end);
            // Must decode strictly as valid UTF-8 with zero U+FFFD replacement
            String decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(slice))
                    .toString();
            assertFalse(decoded.contains("\uFFFD"));
            reconstructed.write(slice);
            expectedCursor = end;
        }
        assertEquals(fullBytes.length, expectedCursor);
        assertArrayEquals(fullBytes, reconstructed.toByteArray());
    }

    @Test
    void rejectsInvalidUtf8AndBudgetTooSmallForSingleScalar() {
        byte[] truncatedCjk = new byte[]{(byte) 0xE4, (byte) 0xB8};
        WorkbenchException badUtf8 = assertThrows(WorkbenchException.class, () -> new RawSourceMessage(
                1, 1L, 1L, 1L, 100L, truncatedCjk, CanonicalJsonV3.sha256(truncatedCjk), 0L, 2L));
        assertEquals("bad_plan_node", badUtf8.reason());

        RawSourceMessage emojiMsg = rawMessage(1, 1L, 2L, 100L, "😀");
        WorkbenchException tooTight = assertThrows(WorkbenchException.class, () -> builder.buildPieces(
                singleCatalogContext("cat_tight"), budgetWithEffectiveInput(64), "cat_tight", 0, true, List.of(emojiMsg)));
        assertEquals("payload_too_large", tooTight.reason());
    }

    @Test
    void quotesAndControlCharsExpandCompactJsonWireCostBeyondRawPayloadBytes() {
        // Two 120-byte raw messages: plain ASCII vs dense quotes & control chars (\u0001)
        String plainText = "a".repeat(120);
        String escapedText = "\"\u0001".repeat(60); // 120 raw UTF-8 bytes, expands massively in JSON!
        assertEquals(120, plainText.getBytes(StandardCharsets.UTF_8).length);
        assertEquals(120, escapedText.getBytes(StandardCharsets.UTF_8).length);

        List<RawSourceMessage> plainBatch = List.of(
                rawMessage(1, 1L, 1L, 100L, plainText),
                rawMessage(1, 1L, 2L, 200L, plainText));
        List<RawSourceMessage> escapedBatch = List.of(
                rawMessage(1, 1L, 1L, 100L, escapedText),
                rawMessage(1, 1L, 2L, 200L, escapedText));

        // Measure plain single-piece budget so plain fits in 1 piece, while escaped MUST split
        List<BuiltUnitRoute> plainMeasure = builder.buildPieces(
                singleCatalogContext("cat_q"), budgetWithEffectiveInput(16_384), "cat_q", 0, true, plainBatch);
        int plainCost = plainMeasure.get(0).estimatedDynamicInputTokens();
        assertTrue(plainCost > 240, "real compact JSON wire cost must exceed raw 240 payload bytes");

        BudgetInput tightForEscaped = budgetWithEffectiveInput(plainCost + 40);
        List<BuiltUnitRoute> plainTight = builder.buildPieces(
                singleCatalogContext("cat_q"), tightForEscaped, "cat_q", 0, true, plainBatch);
        List<BuiltUnitRoute> escapedTight = builder.buildPieces(
                singleCatalogContext("cat_q"), tightForEscaped, "cat_q", 0, true, escapedBatch);

        assertEquals(1, plainTight.size());
        assertTrue(escapedTight.size() >= 2, "quote/control escaping must force splitting under the same budget");
        for (BuiltUnitRoute route : escapedTight) {
            assertTrue(route.estimatedDynamicInputTokens() <= tightForEscaped.effectiveInputEstimateCapacity());
            assertFalse(route.definition().path("exportsCatalog").asBoolean());
            assertFalse(route.definition().path("exportsLogical").asBoolean());
        }
    }

    @Test
    void enforces64RawLimitPerPieceAnd8ParentLimitPerMergeWithTransitiveClosureAndTerminal() {
        List<RawSourceMessage> seventyMessages = new ArrayList<>();
        for (int i = 1; i <= 70; i++) {
            seventyMessages.add(rawMessage(1, 5L, i, 1000L + i, "m" + i));
        }

        LogicalRouteContext ctxWithCrossLogical = new LogicalRouteContext(
                "node_sum",
                TASK_HASH,
                BINDINGS_HASH,
                "wb-summary-1",
                Set.of(0),
                Set.of(0, 1, 2),
                Set.of("cat_big"));

        List<BuiltUnitRoute> pieces = builder.buildPieces(
                ctxWithCrossLogical, budgetWithEffectiveInput(100_000), "cat_big", 0, true, seventyMessages);
        assertEquals(2, pieces.size());
        assertEquals(64, pieces.get(0).definition().path("rawSourceBindings").size());
        assertEquals(6, pieces.get(1).definition().path("rawSourceBindings").size());
        assertEquals(0, pieces.get(0).unitOrdinal());
        assertEquals(1, pieces.get(1).unitOrdinal());
        assertFalse(pieces.get(0).definition().path("exportsCatalog").asBoolean());
        assertFalse(pieces.get(1).definition().path("exportsCatalog").asBoolean());

        // Build 10 completed internal parents to test <= 8 greedy left-to-right merge packing
        List<CompletedParentUnit> tenParents = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ObjectNode payload = mapper.createObjectNode().put("summary", "chunk-" + i);
            tenParents.add(new CompletedParentUnit(
                    "internal_unit",
                    null,
                    "node_sum",
                    "su_" + String.format("%032d", i + 1),
                    String.format("%064x", i + 100),
                    String.format("%064x", i + 200),
                    "wb-summary-1",
                    true,
                    i,
                    Set.of(0, 1),
                    Set.of("cat_big"),
                    payload));
        }

        List<BuiltUnitRoute> mergeLayer1 = builder.buildNextMergeLayer(
                ctxWithCrossLogical, budgetWithEffectiveInput(100_000), "block", "cat_big", 10, true, false, tenParents);
        assertEquals(2, mergeLayer1.size());
        assertEquals(8, mergeLayer1.get(0).definition().path("parentEdges").size());
        assertEquals(2, mergeLayer1.get(1).definition().path("parentEdges").size());
        assertEquals(10, mergeLayer1.get(0).unitOrdinal());
        assertEquals(11, mergeLayer1.get(1).unitOrdinal());
        assertEquals("merge", mergeLayer1.get(0).definition().path("unitRole").asText());
        assertFalse(mergeLayer1.get(0).definition().path("exportsCatalog").asBoolean());
        assertFalse(mergeLayer1.get(0).definition().path("exportsLogical").asBoolean());
        // Verify exact left-to-right preservation (no resultRef/id resorting)
        assertEquals("su_" + String.format("%032d", 1),
                mergeLayer1.get(0).definition().path("parentEdges").get(0).path("producerSummaryNodeId").asText());
        assertEquals("su_" + String.format("%032d", 9),
                mergeLayer1.get(1).definition().path("parentEdges").get(0).path("producerSummaryNodeId").asText());

        // Final catalog block terminal (missing required cross-logical ref 2 -> exportsCatalog=true, exportsLogical=false)
        List<CompletedParentUnit> twoBlocks = List.of(
                new CompletedParentUnit("internal_unit", null, "node_sum", mergeLayer1.get(0).summaryNodeId(),
                        "1".repeat(64), "2".repeat(64), "wb-summary-1", true, 10, Set.of(0, 1), Set.of("cat_big"),
                        mapper.createObjectNode().put("summary", "b0")),
                new CompletedParentUnit("internal_unit", null, "node_sum", mergeLayer1.get(1).summaryNodeId(),
                        "3".repeat(64), "4".repeat(64), "wb-summary-1", true, 11, Set.of(0, 1), Set.of("cat_big"),
                        mapper.createObjectNode().put("summary", "b1")));

        List<BuiltUnitRoute> catalogTerminal = builder.buildNextMergeLayer(
                ctxWithCrossLogical, budgetWithEffectiveInput(100_000), "block", "cat_big", 12, true, true, twoBlocks);
        assertEquals(1, catalogTerminal.size());
        ObjectNode catDef = catalogTerminal.get(0).definition();
        assertEquals("catalog_terminal", catDef.path("unitRole").asText());
        assertTrue(catDef.path("exportsCatalog").asBoolean());
        assertFalse(catDef.path("exportsLogical").asBoolean(), "missing required logical ref 2 must block exportsLogical");

        // Final root combining catalog terminal + required cross-logical parent (ref 2) -> exportsLogical=true
        List<CompletedParentUnit> rootParents = List.of(
                new CompletedParentUnit("internal_unit", null, "node_sum", catalogTerminal.get(0).summaryNodeId(),
                        "5".repeat(64), "6".repeat(64), "wb-summary-1", true, 12, Set.of(0, 1), Set.of("cat_big"),
                        mapper.createObjectNode().put("summary", "cat-done")),
                new CompletedParentUnit("logical_result", 2, "node_prior", "su_" + "e".repeat(32),
                        "7".repeat(64), "8".repeat(64), "wb-summary-1", true, 4, Set.of(0, 1), Set.of(),
                        mapper.createObjectNode().put("summary", "prior-node")));

        List<BuiltUnitRoute> rootLayer = builder.buildNextMergeLayer(
                ctxWithCrossLogical, budgetWithEffectiveInput(100_000), "root", null, 13, false, true, rootParents);
        assertEquals(1, rootLayer.size());
        ObjectNode rootDef = rootLayer.get(0).definition();
        assertEquals(EXPECTED_15_KEYS, fieldNames(rootDef));
        assertTrue(rootDef.path("catalogId").isNull());
        assertEquals("root", rootDef.path("unitKind").asText());
        assertEquals("logical_terminal", rootDef.path("unitRole").asText());
        assertFalse(rootDef.path("exportsCatalog").asBoolean());
        assertTrue(rootDef.path("exportsLogical").asBoolean());
        assertEquals(List.of(0, 1, 2), List.of(
                rootDef.path("logicalInputCoverage").get(0).asInt(),
                rootDef.path("logicalInputCoverage").get(1).asInt(),
                rootDef.path("logicalInputCoverage").get(2).asInt()));
    }

    @Test
    void rejectsMissingInvalidBudgetOverlapsIncompleteParentsAndZeroProgressMerge() {
        // Missing budget
        WorkbenchException nullBudget = assertThrows(WorkbenchException.class, () -> builder.buildPieces(
                singleCatalogContext("cat_1"), null, "cat_1", 0, true, List.of(rawMessage(1, 1L, 1L, 1L, "hi"))));
        assertEquals("reader_config_invalid", nullBudget.reason());

        // Violated single-deduction invariant (double-deducted or inconsistent effectiveInputEstimateCapacity)
        WorkbenchException badDeduction = assertThrows(WorkbenchException.class, () -> new BudgetInput(
                2000, 256, 512, 1000, SEMANTIC_BUDGET_HASH, WorkbenchBudgetMaterialService.ESTIMATION_METHOD));
        assertEquals("reader_config_invalid", badDeduction.reason());

        // Overlapping slices on same (chatId, messageId)
        byte[] body = "abcdefgh".getBytes(StandardCharsets.UTF_8);
        String sha = CanonicalJsonV3.sha256(body);
        RawSourceMessage r1 = new RawSourceMessage(1, 1L, 1L, 1L, 10L, Arrays.copyOfRange(body, 0, 5), sha, 0L, 5L);
        RawSourceMessage r2 = new RawSourceMessage(1, 1L, 1L, 1L, 10L, Arrays.copyOfRange(body, 4, 8), sha, 4L, 8L);
        WorkbenchException overlap = assertThrows(WorkbenchException.class, () -> builder.buildPieces(
                singleCatalogContext("cat_1"), budgetWithEffectiveInput(4096), "cat_1", 0, true, List.of(r1, r2)));
        assertEquals("bad_plan_node", overlap.reason());

        // Incomplete parent rejected
        WorkbenchException incomplete = assertThrows(WorkbenchException.class, () -> new CompletedParentUnit(
                "internal_unit", null, "node_sum", "su_" + "1".repeat(32),
                "a".repeat(64), "b".repeat(64), "wb-summary-1", false, 0, Set.of(0, 1), Set.of("cat_1"),
                mapper.createObjectNode().put("summary", "pending")));
        assertEquals("previous_result_incomplete", incomplete.reason());

        // Zero-progress merge (2 parents each fit alone, but cannot fit together -> payload_too_large)
        ObjectNode bigPayload = mapper.createObjectNode().put("summary", "p".repeat(300));
        CompletedParentUnit p1 = new CompletedParentUnit("internal_unit", null, "node_sum", "su_" + "1".repeat(32),
                "1".repeat(64), "2".repeat(64), "wb-summary-1", true, 0, Set.of(0, 1), Set.of("cat_1"), bigPayload);
        CompletedParentUnit p2 = new CompletedParentUnit("internal_unit", null, "node_sum", "su_" + "2".repeat(32),
                "3".repeat(64), "4".repeat(64), "wb-summary-1", true, 1, Set.of(0, 1), Set.of("cat_1"), bigPayload);
        int singleParentCost = builder.estimateMergeDynamicTokens("block", List.of(p1));
        int twoParentCost = builder.estimateMergeDynamicTokens("block", List.of(p1, p2));
        assertTrue(twoParentCost > singleParentCost);

        WorkbenchException zeroProgress = assertThrows(WorkbenchException.class, () -> builder.buildNextMergeLayer(
                singleCatalogContext("cat_1"), budgetWithEffectiveInput(singleParentCost + 10),
                "block", "cat_1", 2, true, true, List.of(p1, p2)));
        assertEquals("payload_too_large", zeroProgress.reason());
    }

    @Test
    void verifyExactRejectsExtraMissingSubsetWrongOrdinalCoverageTerminalAndUnknownField() {
        List<RawSourceMessage> batch = List.of(
                rawMessage(1, 1L, 1L, 100L, "a".repeat(300)),
                rawMessage(1, 1L, 2L, 200L, "b".repeat(300)));
        List<BuiltUnitRoute> expected = builder.buildPieces(
                singleCatalogContext("cat_v"), budgetWithEffectiveInput(700), "cat_v", 0, true, batch);
        assertEquals(2, expected.size());

        List<ObjectNode> exactProposals = List.of(expected.get(0).definition(), expected.get(1).definition());
        assertDoesNotThrow(() -> builder.verifyExact(expected, exactProposals));

        // Subset / missing route rejected
        assertEquals("input_proof_mismatch", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(expected, List.of(expected.get(0).definition()))).reason());

        // Extra route rejected
        assertEquals("input_proof_mismatch", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(expected, List.of(
                        expected.get(0).definition(), expected.get(1).definition(), expected.get(1).definition()))).reason());

        // Wrong unitOrdinal (even with recomputed summaryNodeId!) rejected
        ObjectNode wrongOrdinal = expected.get(0).definition().deepCopy();
        wrongOrdinal.put("unitOrdinal", 9);
        assertEquals("input_proof_mismatch", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(expected, List.of(recomputeSummaryId(wrongOrdinal), expected.get(1).definition()))).reason());

        // Wrong logicalInputCoverage / closure (even with recomputed summaryNodeId!) rejected
        ObjectNode wrongCoverage = expected.get(0).definition().deepCopy();
        wrongCoverage.putArray("logicalInputCoverage").add(0);
        assertEquals("input_proof_mismatch", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(expected, List.of(recomputeSummaryId(wrongCoverage), expected.get(1).definition()))).reason());

        // False terminal claim (even with recomputed summaryNodeId!) rejected
        ObjectNode falseTerminal = expected.get(0).definition().deepCopy();
        falseTerminal.put("exportsCatalog", true).put("unitRole", "catalog_terminal");
        assertEquals("input_proof_mismatch", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(expected, List.of(recomputeSummaryId(falseTerminal), expected.get(1).definition()))).reason());

        // Tampered summaryNodeId rejected with summary_identity_mismatch
        ObjectNode badId = expected.get(0).definition().deepCopy();
        badId.put("summaryNodeId", "su_" + "f".repeat(32));
        assertEquals("summary_identity_mismatch", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(expected, List.of(badId, expected.get(1).definition()))).reason());

        // Extra 16th wire field rejected with unknown_field
        ObjectNode extraKey = expected.get(0).definition().deepCopy();
        extraKey.put("semanticBudgetHash", SEMANTIC_BUDGET_HASH);
        assertEquals("unknown_field", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(expected, List.of(extraKey, expected.get(1).definition()))).reason());
    }

    @Test
    void bindsSemanticBudgetIntoNodeBindingsHashWithoutExtraWireFieldAndComputesRouteHash() {
        ObjectNode baseBindings = mapper.createObjectNode()
                .put("model", "gpt-test")
                .put("modelSettingsHash", "1".repeat(64));
        String h1 = builder.bindSemanticBudgetToNodeBindingsHash(baseBindings, "c".repeat(64));
        String h2 = builder.bindSemanticBudgetToNodeBindingsHash(baseBindings, "f".repeat(64));
        assertEquals(64, h1.length());
        assertNotEquals(h1, h2);

        List<BuiltUnitRoute> built = builder.buildPieces(
                new LogicalRouteContext("node_sum", TASK_HASH, h1, "wb-summary-1", Set.of(0), Set.of(0, 1), Set.of("cat_1")),
                budgetWithEffectiveInput(8192), "cat_1", 0, true, List.of(rawMessage(1, 1L, 1L, 100L, "hello")));
        ObjectNode def = built.get(0).definition();
        assertEquals(EXPECTED_15_KEYS, fieldNames(def));
        assertEquals(h1, def.path("nodeBindingsHash").asText());

        String routeHash = builder.unitRouteHash(
                7L, "sess_1", "run_1", "man_1", "cv_1",
                SUMMARY_IDENTITY_HASH, TASK_HASH, built.get(0).unitDefinitionHash());
        ObjectNode independentIdentity = mapper.createObjectNode()
                .put("routeVersion", 2)
                .put("actorUserId", 7L)
                .put("sessionId", "sess_1")
                .put("runId", "run_1")
                .put("manifestId", "man_1")
                .put("corpusViewId", "cv_1")
                .put("summaryIdentityHash", SUMMARY_IDENTITY_HASH)
                .put("nodeTaskInputHash", TASK_HASH)
                .put("unitDefinitionHash", built.get(0).unitDefinitionHash());
        assertEquals(CanonicalJsonV3.hash(independentIdentity), routeHash);
    }

    @Test
    void verifyExactAcceptsJacksonWireRoundTripWithSmallAndLargeIntegersAndRejectsMutatedWire() throws Exception {
        RawSourceMessage smallIds = rawMessage(1, 10L, 1L, 100L, "small-id-payload");
        RawSourceMessage largeIds = rawMessage(1, 5_000_000_001L, 9_000_000_002L, 200L, "large-id-payload");
        List<BuiltUnitRoute> expected = builder.buildPieces(
                singleCatalogContext("cat_wire"), budgetWithEffectiveInput(16_384),
                "cat_wire", 0, true, List.of(smallIds, largeIds));
        assertEquals(1, expected.size());

        ObjectNode expectedDef = expected.get(0).definition();
        JsonNode wireNode = mapper.readTree(mapper.writeValueAsString(expectedDef));
        // Confirm Jackson put(long) vs readTree(small int) diverges under raw JsonNode.equals
        assertTrue(expectedDef.path("rawSourceBindings").get(0).path("source").path("chatId").isLong());
        assertTrue(wireNode.path("rawSourceBindings").get(0).path("source").path("chatId").isInt());
        assertTrue(wireNode.path("rawSourceBindings").get(1).path("source").path("chatId").isLong());
        assertFalse(expectedDef.equals(wireNode));

        assertDoesNotThrow(() -> builder.verifyExact(expected, List.of(wireNode)));
        JsonNode canonicalWireNode = mapper.readTree(CanonicalJsonV3.text(expectedDef));
        assertDoesNotThrow(() -> builder.verifyExact(expected, List.of(canonicalWireNode)));

        // Root merge route with null catalogId and parentEdges also survives wire round-trip
        LogicalRouteContext rootCtx = new LogicalRouteContext(
                "node_sum", TASK_HASH, BINDINGS_HASH, "wb-summary-1",
                Set.of(0), Set.of(0, 1, 2), Set.of("cat_wire"));
        List<CompletedParentUnit> rootParents = List.of(
                new CompletedParentUnit("internal_unit", null, "node_sum", expected.get(0).summaryNodeId(),
                        "1".repeat(64), "2".repeat(64), "wb-summary-1", true, 0,
                        Set.of(0, 1), Set.of("cat_wire"), mapper.createObjectNode().put("summary", "cat")),
                new CompletedParentUnit("logical_result", 2, "node_prior", "su_" + "e".repeat(32),
                        "3".repeat(64), "4".repeat(64), "wb-summary-1", true, 3,
                        Set.of(0, 1), Set.of(), mapper.createObjectNode().put("summary", "prior")));
        List<BuiltUnitRoute> rootExpected = builder.buildNextMergeLayer(
                rootCtx, budgetWithEffectiveInput(16_384), "root", null, 1, false, true, rootParents);
        JsonNode rootWire = mapper.readTree(mapper.writeValueAsString(rootExpected.get(0).definition()));
        assertDoesNotThrow(() -> builder.verifyExact(rootExpected, List.of(rootWire)));

        // Missing top-level field rejected
        ObjectNode missingTop = (ObjectNode) wireNode.deepCopy();
        missingTop.remove("exportsLogical");
        assertEquals("unknown_field", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(expected, List.of(missingTop))).reason());

        // Extra top-level field rejected
        ObjectNode extraTop = (ObjectNode) wireNode.deepCopy();
        extraTop.put("extraWire", 1);
        assertEquals("unknown_field", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(expected, List.of(extraTop))).reason());

        // Extra nested field inside rawSourceBindings[0].source rejected even with recomputed summaryNodeId
        ObjectNode extraNested = (ObjectNode) wireNode.deepCopy();
        ((ObjectNode) extraNested.path("rawSourceBindings").get(0).path("source")).put("extra", 1);
        assertEquals("input_proof_mismatch", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(expected, List.of(recomputeSummaryId(extraNested)))).reason());

        // Missing nested field inside rawSourceBindings[0].source rejected even with recomputed summaryNodeId
        ObjectNode missingNested = (ObjectNode) wireNode.deepCopy();
        ((ObjectNode) missingNested.path("rawSourceBindings").get(0).path("source")).remove("endByte");
        assertEquals("input_proof_mismatch", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(expected, List.of(recomputeSummaryId(missingNested)))).reason());

        // Floating-point 0.0 for integral unitOrdinal (same JCS text, wrong JSON numeric type) rejected
        ObjectNode floatOrdinal = (ObjectNode) wireNode.deepCopy();
        floatOrdinal.put("unitOrdinal", 0.0);
        assertEquals("input_proof_mismatch", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(expected, List.of(recomputeSummaryId(floatOrdinal)))).reason());

        // Altered nested field value rejected even with recomputed summaryNodeId
        ObjectNode alteredValue = (ObjectNode) wireNode.deepCopy();
        ((ObjectNode) alteredValue.path("rawSourceBindings").get(0).path("source")).put("chatId", 11);
        assertEquals("input_proof_mismatch", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(expected, List.of(recomputeSummaryId(alteredValue)))).reason());
    }

    @Test
    void rejectsBlockCrossCatalogEmptyCatalogOutOfOrderInternalOrdinalsAndClientTerminalClaims() {
        LogicalRouteContext multiCatCtx = new LogicalRouteContext(
                "node_sum", TASK_HASH, BINDINGS_HASH, "wb-summary-1",
                Set.of(0), Set.of(0, 1), Set.of("cat_a", "cat_b"));
        BudgetInput budget = budgetWithEffectiveInput(16_384);
        ObjectNode payload = mapper.createObjectNode().put("summary", "ok");

        // Out-of-scope catalog rejected on piece and block
        assertEquals("input_scope_denied", assertThrows(WorkbenchException.class,
                () -> builder.buildPieces(multiCatCtx, budget, "cat_unknown", 0, true,
                        List.of(rawMessage(1, 1L, 1L, 100L, "x")))).reason());

        CompletedParentUnit parentA0 = new CompletedParentUnit(
                "internal_unit", null, "node_sum", "su_" + "1".repeat(32),
                "1".repeat(64), "2".repeat(64), "wb-summary-1", true, 0, Set.of(0, 1), Set.of("cat_a"), payload);
        CompletedParentUnit parentA1 = new CompletedParentUnit(
                "internal_unit", null, "node_sum", "su_" + "2".repeat(32),
                "3".repeat(64), "4".repeat(64), "wb-summary-1", true, 1, Set.of(0, 1), Set.of("cat_a"), payload);
        CompletedParentUnit parentEmptyCat = new CompletedParentUnit(
                "internal_unit", null, "node_sum", "su_" + "3".repeat(32),
                "5".repeat(64), "6".repeat(64), "wb-summary-1", true, 2, Set.of(0, 1), Set.of(), payload);
        CompletedParentUnit parentForeignCat = new CompletedParentUnit(
                "internal_unit", null, "node_sum", "su_" + "4".repeat(32),
                "7".repeat(64), "8".repeat(64), "wb-summary-1", true, 2, Set.of(0, 1), Set.of("cat_b"), payload);
        CompletedParentUnit parentCrossCat = new CompletedParentUnit(
                "internal_unit", null, "node_sum", "su_" + "5".repeat(32),
                "9".repeat(64), "a".repeat(64), "wb-summary-1", true, 2, Set.of(0, 1), Set.of("cat_a", "cat_b"), payload);

        assertEquals("input_scope_denied", assertThrows(WorkbenchException.class,
                () -> builder.buildNextMergeLayer(multiCatCtx, budget, "block", "cat_unknown", 5, true, false,
                        List.of(parentA0, parentA1))).reason());
        assertEquals("input_scope_denied", assertThrows(WorkbenchException.class,
                () -> builder.buildNextMergeLayer(multiCatCtx, budget, "block", "cat_a", 5, true, false,
                        List.of(parentA0, parentEmptyCat))).reason());
        assertEquals("input_scope_denied", assertThrows(WorkbenchException.class,
                () -> builder.buildNextMergeLayer(multiCatCtx, budget, "block", "cat_a", 5, true, false,
                        List.of(parentA0, parentForeignCat))).reason());
        assertEquals("input_scope_denied", assertThrows(WorkbenchException.class,
                () -> builder.buildNextMergeLayer(multiCatCtx, budget, "block", "cat_a", 5, true, false,
                        List.of(parentA0, parentCrossCat))).reason());

        // Same-node internal_unit producerOrdinal must be strictly ascending and child-first (< startingOrdinal)
        assertEquals("input_scope_denied", assertThrows(WorkbenchException.class,
                () -> builder.buildNextMergeLayer(multiCatCtx, budget, "block", "cat_a", 5, true, false,
                        List.of(parentA1, parentA0))).reason());

        CompletedParentUnit duplicateOrdinal = new CompletedParentUnit(
                "internal_unit", null, "node_sum", "su_" + "6".repeat(32),
                "b".repeat(64), "c".repeat(64), "wb-summary-1", true, 1, Set.of(0, 1), Set.of("cat_a"), payload);
        assertEquals("input_scope_denied", assertThrows(WorkbenchException.class,
                () -> builder.buildNextMergeLayer(multiCatCtx, budget, "block", "cat_a", 5, true, false,
                        List.of(parentA1, duplicateOrdinal))).reason());

        CompletedParentUnit notChildFirst = new CompletedParentUnit(
                "internal_unit", null, "node_sum", "su_" + "7".repeat(32),
                "d".repeat(64), "e".repeat(64), "wb-summary-1", true, 5, Set.of(0, 1), Set.of("cat_a"), payload);
        assertEquals("input_scope_denied", assertThrows(WorkbenchException.class,
                () -> builder.buildNextMergeLayer(multiCatCtx, budget, "block", "cat_a", 5, true, false,
                        List.of(parentA0, notChildFirst))).reason());

        // Server-owned completeness: incomplete catalog block cannot export logical; client booleans rejected
        LogicalRouteContext singleCatCtx = singleCatalogContext("cat_a");
        List<BuiltUnitRoute> serverNonTerminal = builder.buildNextMergeLayer(
                singleCatCtx, budget, "block", "cat_a", 2, false, true, List.of(parentA0, parentA1));
        assertEquals(1, serverNonTerminal.size());
        ObjectNode serverDef = serverNonTerminal.get(0).definition();
        assertFalse(serverDef.path("exportsCatalog").asBoolean());
        assertFalse(serverDef.path("exportsLogical").asBoolean());
        assertEquals("merge", serverDef.path("unitRole").asText());

        ObjectNode clientTerminalClaim = serverDef.deepCopy();
        clientTerminalClaim.put("exportsCatalog", true)
                .put("exportsLogical", true)
                .put("unitRole", "catalog_terminal");
        assertEquals("input_proof_mismatch", assertThrows(WorkbenchException.class,
                () -> builder.verifyExact(serverNonTerminal, List.of(recomputeSummaryId(clientTerminalClaim)))).reason());
    }

    @Test
    void validatesRawSliceRevisionBodyHashConsistencyAndRejectsEmptyNonEmptyOrDuplicateEmpty() {
        LogicalRouteContext ctx = singleCatalogContext("cat_raw");
        BudgetInput budget = budgetWithEffectiveInput(16_384);

        byte[] full = "alpha-beta-gamma".getBytes(StandardCharsets.UTF_8);
        String fullSha = CanonicalJsonV3.sha256(full);
        String otherSha = CanonicalJsonV3.sha256("other-body-bytes".getBytes(StandardCharsets.UTF_8));
        String emptySha = CanonicalJsonV3.sha256(new byte[0]);

        // Valid contiguous non-overlapping full-body slices sharing revision & full-body hash are preserved
        RawSourceMessage s0 = new RawSourceMessage(
                1, 42L, 7L, 2L, 1000L, Arrays.copyOfRange(full, 0, 6), fullSha, 0L, 6L);
        RawSourceMessage s1 = new RawSourceMessage(
                1, 42L, 7L, 2L, 1000L, Arrays.copyOfRange(full, 6, 16), fullSha, 6L, 16L);
        List<BuiltUnitRoute> validRoutes = builder.buildPieces(ctx, budget, "cat_raw", 0, true, List.of(s1, s0));
        ArrayNode validBindings = (ArrayNode) validRoutes.get(0).definition().get("rawSourceBindings");
        assertEquals(2, validBindings.size());
        assertEquals(0L, validBindings.get(0).path("source").path("startByte").asLong());
        assertEquals(6L, validBindings.get(0).path("source").path("endByte").asLong());
        assertEquals(6L, validBindings.get(1).path("source").path("startByte").asLong());
        assertEquals(16L, validBindings.get(1).path("source").path("endByte").asLong());
        assertEquals(2L, validBindings.get(0).path("source").path("contentRevision").asLong());
        assertEquals(fullSha, validBindings.get(0).path("source").path("bodySha256").asText());
        assertEquals(fullSha, validBindings.get(1).path("source").path("bodySha256").asText());

        // Single legal empty message [0, 0) accepted
        RawSourceMessage singleEmpty = new RawSourceMessage(1, 42L, 8L, 1L, 1000L, new byte[0], emptySha, 0L, 0L);
        List<BuiltUnitRoute> emptyRoutes = builder.buildPieces(ctx, budget, "cat_raw", 0, true, List.of(singleEmpty));
        assertEquals(1, emptyRoutes.get(0).definition().path("rawSourceBindings").size());

        // Mixed contentRevision on same (chatId, messageId) rejected
        RawSourceMessage revMismatch = new RawSourceMessage(
                1, 42L, 7L, 3L, 1000L, Arrays.copyOfRange(full, 6, 16), fullSha, 6L, 16L);
        assertEquals("input_proof_mismatch", assertThrows(WorkbenchException.class,
                () -> builder.buildPieces(ctx, budget, "cat_raw", 0, true, List.of(s0, revMismatch))).reason());

        // Mixed bodySha256 on same (chatId, messageId) rejected
        RawSourceMessage shaMismatch = new RawSourceMessage(
                1, 42L, 7L, 2L, 1000L, Arrays.copyOfRange(full, 6, 16), otherSha, 6L, 16L);
        assertEquals("input_proof_mismatch", assertThrows(WorkbenchException.class,
                () -> builder.buildPieces(ctx, budget, "cat_raw", 0, true, List.of(s0, shaMismatch))).reason());

        // Empty [0, 0) + non-empty [0, 6) rejected
        RawSourceMessage emptyAtStart = new RawSourceMessage(1, 42L, 7L, 2L, 1000L, new byte[0], fullSha, 0L, 0L);
        assertEquals("bad_plan_node", assertThrows(WorkbenchException.class,
                () -> builder.buildPieces(ctx, budget, "cat_raw", 0, true, List.of(emptyAtStart, s0))).reason());

        // Non-empty [0, 6) + trailing empty [6, 6) rejected
        RawSourceMessage emptyAtEnd = new RawSourceMessage(1, 42L, 7L, 2L, 1000L, new byte[0], fullSha, 6L, 6L);
        assertEquals("bad_plan_node", assertThrows(WorkbenchException.class,
                () -> builder.buildPieces(ctx, budget, "cat_raw", 0, true, List.of(s0, emptyAtEnd))).reason());

        // Duplicate empty [0, 0) + [0, 0) rejected
        RawSourceMessage dupEmpty = new RawSourceMessage(1, 42L, 8L, 1L, 1000L, new byte[0], emptySha, 0L, 0L);
        assertEquals("bad_plan_node", assertThrows(WorkbenchException.class,
                () -> builder.buildPieces(ctx, budget, "cat_raw", 0, true, List.of(singleEmpty, dupEmpty))).reason());

        // Single non-zero empty [4, 4) rejected
        RawSourceMessage nonZeroEmpty = new RawSourceMessage(1, 42L, 9L, 1L, 1000L, new byte[0], emptySha, 4L, 4L);
        assertEquals("bad_plan_node", assertThrows(WorkbenchException.class,
                () -> builder.buildPieces(ctx, budget, "cat_raw", 0, true, List.of(nonZeroEmpty))).reason());
    }
}
