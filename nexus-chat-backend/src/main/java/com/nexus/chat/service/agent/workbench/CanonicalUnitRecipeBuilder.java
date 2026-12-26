package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Pure deterministic builder and exact verifier for 15-key {@code UnitRouteDefinitionV2}
 * piece and merge-layer recipes.
 *
 * <p>Foundation algorithm only: consumes explicit server-owned budget material,
 * raw UTF-8 message slices, and already-completed parent payloads. Never fabricates
 * model outputs, future parent payloads, or client-asserted budgets, and is not yet
 * wired into {@link SummaryUnitDagOwner} or {@link WorkbenchRuntimePorts.RoleResolver}.
 */
public final class CanonicalUnitRecipeBuilder {
    public static final String ROUTE_SCHEMA_VERSION = "wb-unit-route-v2";
    public static final String OUTPUT_SCHEMA_VERSION = "wb-summary-1";
    public static final int MAX_RAW_SLICE_BYTES = 4096;
    public static final int MAX_RAW_SOURCES_PER_PIECE = 64;
    public static final int MAX_PARENTS_PER_UNIT = 8;
    public static final int MAX_UNIT_ORDINAL = 511;
    private static final int DYNAMIC_MESSAGE_ENVELOPE_OVERHEAD = 33; // 32 per-message + 1 array comma

    private static final Comparator<RawSourceMessage> RAW_SOURCE_ORDER = Comparator
            .comparingLong(RawSourceMessage::timestampMs)
            .thenComparingLong(RawSourceMessage::chatId)
            .thenComparingLong(RawSourceMessage::messageId)
            .thenComparingLong(RawSourceMessage::startByte)
            .thenComparingLong(RawSourceMessage::endByte)
            .thenComparingLong(RawSourceMessage::contentRevision)
            .thenComparingInt(RawSourceMessage::logicalInputRefIndex);

    private final ObjectMapper objectMapper;

    public CanonicalUnitRecipeBuilder(ObjectMapper objectMapper) {
        if (objectMapper == null) throw WorkbenchException.unavailable("reader_config_invalid");
        this.objectMapper = objectMapper;
    }

    /** Server-owned budget capacity after single deduction of output reserve and fixed frame. */
    public record BudgetInput(
            int totalEstimateBudgetTokens,
            int reservedOutputTokens,
            int fixedFrameEstimatedTokens,
            int effectiveInputEstimateCapacity,
            String semanticBudgetHash,
            String estimationMethod) {

        public BudgetInput {
            if (totalEstimateBudgetTokens < 1
                    || reservedOutputTokens < 1
                    || fixedFrameEstimatedTokens < 256
                    || effectiveInputEstimateCapacity < 1) {
                throw WorkbenchException.unavailable("reader_config_invalid");
            }
            long expected = (long) totalEstimateBudgetTokens - (long) reservedOutputTokens - (long) fixedFrameEstimatedTokens;
            if (expected != effectiveInputEstimateCapacity) {
                throw WorkbenchException.unavailable("reader_config_invalid");
            }
            if (!WorkbenchBudgetMaterialService.ESTIMATION_METHOD.equals(estimationMethod)) {
                throw WorkbenchException.unavailable("reader_config_invalid");
            }
            if (semanticBudgetHash == null || !semanticBudgetHash.matches("[a-f0-9]{64}")) {
                throw WorkbenchException.unavailable("reader_config_invalid");
            }
        }

        public static BudgetInput fromMaterial(WorkbenchBudgetMaterialService.BudgetMaterial material) {
            if (material == null || !material.fixedFrameDeductedOnce()) {
                throw WorkbenchException.unavailable("reader_config_invalid");
            }
            return new BudgetInput(
                    material.totalEstimateBudgetTokens(),
                    material.reservedOutputTokens(),
                    material.fixedFrameEstimatedTokens(),
                    material.effectiveInputEstimateCapacity(),
                    material.semanticBudgetHash(),
                    material.estimationMethod());
        }
    }

    /** Server-owned logical node identity and coverage requirements for route building. */
    public record LogicalRouteContext(
            String logicalNodeId,
            String nodeTaskInputHash,
            String nodeBindingsHash,
            String outputSchemaVersion,
            Set<Integer> userTaskInputRefIndexes,
            Set<Integer> requiredLogicalInputRefIndexes,
            Set<String> requiredCatalogIds) {

        public LogicalRouteContext {
            if (isBlank(logicalNodeId) || !logicalNodeId.matches("[A-Za-z0-9_-]{1,64}")) {
                throw WorkbenchException.invalid("bad_plan_node");
            }
            requireSha256(nodeTaskInputHash, "input_proof_mismatch");
            requireSha256(nodeBindingsHash, "input_proof_mismatch");
            if (!OUTPUT_SCHEMA_VERSION.equals(outputSchemaVersion)) {
                throw WorkbenchException.invalid("bad_plan_node");
            }
            if (userTaskInputRefIndexes == null
                    || requiredLogicalInputRefIndexes == null
                    || requiredCatalogIds == null) {
                throw WorkbenchException.invalid("bad_plan_node");
            }
            userTaskInputRefIndexes = copyNonNegativeInts(userTaskInputRefIndexes);
            requiredLogicalInputRefIndexes = copyNonNegativeInts(requiredLogicalInputRefIndexes);
            requiredCatalogIds = copyNonBlankIds(requiredCatalogIds);
        }
    }

    /** Accepted raw message slice with verified UTF-8 bytes covering [startByte, endByte). */
    public record RawSourceMessage(
            int logicalInputRefIndex,
            long chatId,
            long messageId,
            long contentRevision,
            long timestampMs,
            byte[] utf8Body,
            String bodySha256,
            long startByte,
            long endByte) {

        public RawSourceMessage {
            if (logicalInputRefIndex < 0 || chatId < 1 || messageId < 1 || contentRevision < 1) {
                throw WorkbenchException.invalid("bad_plan_node");
            }
            if (startByte < 0 || endByte < startByte || utf8Body == null || utf8Body.length != (endByte - startByte)) {
                throw WorkbenchException.invalid("bad_plan_node");
            }
            requireSha256(bodySha256, "input_proof_mismatch");
            utf8Body = utf8Body.clone();
            validateStrictUtf8(utf8Body);
        }

        @Override
        public byte[] utf8Body() {
            return utf8Body.clone();
        }
    }

    /** Already-completed, owner-accepted parent unit entering a merge layer. */
    public record CompletedParentUnit(
            String edgeKind,
            Integer logicalInputRefIndex,
            String producerNodeId,
            String producerSummaryNodeId,
            String producerUnitRouteHash,
            String producerInputHash,
            String outputSchemaVersion,
            boolean producerComplete,
            int producerOrdinal,
            Set<Integer> producerLogicalInputCoverage,
            Set<String> coveredCatalogIds,
            JsonNode completedPayload) {

        public CompletedParentUnit {
            if (!Set.of("internal_unit", "logical_result").contains(edgeKind)) {
                throw WorkbenchException.invalid("bad_plan_node");
            }
            if (isBlank(producerNodeId) || !producerNodeId.matches("[A-Za-z0-9_-]{1,64}")
                    || isBlank(producerSummaryNodeId) || !producerSummaryNodeId.matches("[A-Za-z0-9_-]{1,64}")) {
                throw WorkbenchException.invalid("bad_plan_node");
            }
            requireSha256(producerUnitRouteHash, "summary_result_invalid");
            requireSha256(producerInputHash, "summary_result_invalid");
            if (!OUTPUT_SCHEMA_VERSION.equals(outputSchemaVersion)) {
                throw WorkbenchException.fail("summary_result_invalid");
            }
            if (!producerComplete || completedPayload == null || completedPayload.isNull()) {
                throw WorkbenchException.fail("previous_result_incomplete");
            }
            if (producerOrdinal < 0 || producerOrdinal > MAX_UNIT_ORDINAL) {
                throw WorkbenchException.invalid("bad_plan_node");
            }
            if (producerLogicalInputCoverage == null || coveredCatalogIds == null) {
                throw WorkbenchException.invalid("bad_plan_node");
            }
            producerLogicalInputCoverage = copyNonNegativeInts(producerLogicalInputCoverage);
            coveredCatalogIds = copyNonBlankIds(coveredCatalogIds);
            completedPayload = completedPayload.deepCopy();
        }
    }

    public record BuiltUnitRoute(
            ObjectNode definition,
            String summaryNodeId,
            String unitDefinitionHash,
            int unitOrdinal,
            int estimatedDynamicInputTokens) {
        public BuiltUnitRoute {
            definition = definition.deepCopy();
        }
    }

    private record PackedRawSlice(
            int logicalInputRefIndex,
            long chatId,
            long messageId,
            long contentRevision,
            long timestampMs,
            String bodySha256,
            long startByte,
            long endByte,
            String text) {}

    /**
     * Binds {@code semanticBudgetHash} into {@code nodeBindingsHash} deterministically
     * without introducing any extra wire field on {@code UnitRouteDefinitionV2}.
     */
    public String bindSemanticBudgetToNodeBindingsHash(ObjectNode baseNodeBindings, String semanticBudgetHash) {
        if (baseNodeBindings == null) throw WorkbenchException.invalid("bad_plan_node");
        requireSha256(semanticBudgetHash, "input_proof_mismatch");
        ObjectNode combined = baseNodeBindings.deepCopy();
        combined.put("semanticBudgetHash", semanticBudgetHash);
        return CanonicalJsonV3.hash(combined);
    }

    /**
     * Deterministically splits and packs accepted raw messages for a single catalog into
     * 15-key piece {@code UnitRouteDefinitionV2} definitions.
     *
     * @param serverVerifiedCatalogComplete server-owned completeness fact computed by the
     *                                      server caller from authoritative catalog/projection
     *                                      state (true only when {@code rawMessages} contains
     *                                      every required source interval for {@code catalogId});
     *                                      never sourced from client-proposed booleans
     */
    public List<BuiltUnitRoute> buildPieces(
            LogicalRouteContext context,
            BudgetInput budget,
            String catalogId,
            int startingOrdinal,
            boolean serverVerifiedCatalogComplete,
            List<RawSourceMessage> rawMessages) {
        if (context == null || budget == null) throw WorkbenchException.unavailable("reader_config_invalid");
        if (isBlank(catalogId) || !catalogId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw WorkbenchException.invalid("bad_plan_node");
        }
        if (!context.requiredCatalogIds().contains(catalogId)) {
            throw WorkbenchException.fail("input_scope_denied");
        }
        if (startingOrdinal < 0 || startingOrdinal > MAX_UNIT_ORDINAL) {
            throw WorkbenchException.invalid("bad_plan_node");
        }
        if (rawMessages == null || rawMessages.isEmpty()) {
            throw WorkbenchException.invalid("bad_plan_node");
        }

        List<RawSourceMessage> sorted = new ArrayList<>(rawMessages.size());
        for (RawSourceMessage message : rawMessages) {
            if (message == null) throw WorkbenchException.invalid("bad_plan_node");
            sorted.add(message);
        }
        sorted.sort(RAW_SOURCE_ORDER);
        verifyRawSourceConsistencyAndRanges(sorted);

        List<PackedRawSlice> slices = new ArrayList<>();
        for (RawSourceMessage message : sorted) {
            slices.addAll(splitMessageAtUtf8ScalarBoundaries(message, budget.effectiveInputEstimateCapacity()));
        }

        List<List<PackedRawSlice>> groups = packSlicesGreedily(slices, budget.effectiveInputEstimateCapacity());
        int nextOrdinal = startingOrdinal + groups.size() - 1;
        if (nextOrdinal > MAX_UNIT_ORDINAL) {
            throw WorkbenchException.invalid("bad_plan_node");
        }

        List<BuiltUnitRoute> built = new ArrayList<>(groups.size());
        boolean singlePiece = groups.size() == 1;
        for (int i = 0; i < groups.size(); i++) {
            List<PackedRawSlice> group = groups.get(i);
            int ordinal = startingOrdinal + i;
            TreeSet<Integer> coverage = new TreeSet<>(context.userTaskInputRefIndexes());
            for (PackedRawSlice slice : group) {
                coverage.add(slice.logicalInputRefIndex());
            }

            boolean exportsCatalog = singlePiece && serverVerifiedCatalogComplete;
            boolean exportsLogical = exportsCatalog
                    && coverage.containsAll(context.requiredLogicalInputRefIndexes())
                    && context.requiredCatalogIds().equals(Set.of(catalogId));
            String unitRole = resolveUnitRole("piece", exportsCatalog, exportsLogical);

            ArrayNode rawBindings = objectMapper.createArrayNode();
            for (int sourceIndex = 0; sourceIndex < group.size(); sourceIndex++) {
                PackedRawSlice slice = group.get(sourceIndex);
                ObjectNode ref = objectMapper.createObjectNode();
                ref.put("chatId", slice.chatId());
                ref.put("messageId", slice.messageId());
                ref.put("contentRevision", slice.contentRevision());
                ref.put("bodySha256", slice.bodySha256());
                ref.put("startByte", slice.startByte());
                ref.put("endByte", slice.endByte());
                WorkbenchSourceRefs.strict(ref);

                ObjectNode binding = objectMapper.createObjectNode();
                binding.put("sourceIndex", sourceIndex);
                binding.put("logicalInputRefIndex", slice.logicalInputRefIndex());
                binding.set("source", ref);
                rawBindings.add(binding);
            }

            ObjectNode definition = assembleUnitRouteDefinition(
                    context,
                    "piece",
                    unitRole,
                    catalogId,
                    ordinal,
                    rawBindings,
                    objectMapper.createArrayNode(),
                    coverage,
                    exportsCatalog,
                    exportsLogical);
            int estimatedCost = estimatePieceDynamicTokens(group);
            built.add(new BuiltUnitRoute(
                    definition,
                    definition.path("summaryNodeId").asText(),
                    CanonicalJsonV3.hash(definition),
                    ordinal,
                    estimatedCost));
        }
        return List.copyOf(built);
    }

    /**
     * Deterministically packs already-completed parents left-to-right into contiguous
     * 1..8 groups for the next merge layer ({@code block} or {@code root}).
     *
     * <p>Completeness booleans ({@code serverVerifiedLayerCompletesCatalog} and
     * {@code serverVerifiedLayerCompletesAllRequiredSources}) must be computed exclusively
     * by the server caller from authoritative catalog/DAG state; client-proposed terminal
     * flags are never authoritative.
     */
    public List<BuiltUnitRoute> buildNextMergeLayer(
            LogicalRouteContext context,
            BudgetInput budget,
            String targetUnitKind,
            String catalogId,
            int startingOrdinal,
            boolean serverVerifiedLayerCompletesCatalog,
            boolean serverVerifiedLayerCompletesAllRequiredSources,
            List<CompletedParentUnit> parents) {
        if (context == null || budget == null) throw WorkbenchException.unavailable("reader_config_invalid");
        if (!Set.of("block", "root").contains(targetUnitKind)) {
            throw WorkbenchException.invalid("bad_plan_node");
        }
        boolean isRoot = "root".equals(targetUnitKind);
        if (isRoot && catalogId != null) throw WorkbenchException.invalid("bad_plan_node");
        if (!isRoot && (isBlank(catalogId) || !catalogId.matches("[A-Za-z0-9_-]{1,64}"))) {
            throw WorkbenchException.invalid("bad_plan_node");
        }
        if (!isRoot && !context.requiredCatalogIds().contains(catalogId)) {
            throw WorkbenchException.fail("input_scope_denied");
        }
        if (startingOrdinal < 0 || startingOrdinal > MAX_UNIT_ORDINAL) {
            throw WorkbenchException.invalid("bad_plan_node");
        }
        if (parents == null || parents.isEmpty()) {
            throw WorkbenchException.invalid("bad_plan_node");
        }

        Set<String> seenParents = new HashSet<>();
        int lastInternalOrdinal = -1;
        for (CompletedParentUnit parent : parents) {
            lastInternalOrdinal = validateParentForLayer(
                    context, isRoot, catalogId, parent, startingOrdinal, lastInternalOrdinal, seenParents);
        }

        List<List<CompletedParentUnit>> groups = packParentsGreedily(
                parents, targetUnitKind, budget.effectiveInputEstimateCapacity());
        if (parents.size() >= 2 && groups.size() == parents.size()) {
            throw WorkbenchException.fail("payload_too_large");
        }
        if (startingOrdinal + groups.size() - 1 > MAX_UNIT_ORDINAL) {
            throw WorkbenchException.invalid("bad_plan_node");
        }

        List<BuiltUnitRoute> built = new ArrayList<>(groups.size());
        boolean singleUnitLayer = groups.size() == 1;
        for (int i = 0; i < groups.size(); i++) {
            List<CompletedParentUnit> group = groups.get(i);
            int ordinal = startingOrdinal + i;

            TreeSet<Integer> coverage = new TreeSet<>(context.userTaskInputRefIndexes());
            TreeSet<String> coveredCatalogs = new TreeSet<>();
            ArrayNode parentEdges = objectMapper.createArrayNode();
            for (int bindingIndex = 0; bindingIndex < group.size(); bindingIndex++) {
                CompletedParentUnit parent = group.get(bindingIndex);
                ObjectNode edge = objectMapper.createObjectNode();
                edge.put("bindingIndex", bindingIndex);
                edge.put("edgeKind", parent.edgeKind());
                if (parent.logicalInputRefIndex() == null) {
                    edge.putNull("logicalInputRefIndex");
                }
                if (parent.logicalInputRefIndex() != null) {
                    edge.put("logicalInputRefIndex", parent.logicalInputRefIndex());
                }
                edge.put("producerNodeId", parent.producerNodeId());
                edge.put("producerSummaryNodeId", parent.producerSummaryNodeId());
                edge.put("producerUnitRouteHash", parent.producerUnitRouteHash());
                edge.put("producerInputHash", parent.producerInputHash());
                edge.put("outputSchemaVersion", parent.outputSchemaVersion());
                parentEdges.add(edge);

                coveredCatalogs.addAll(parent.coveredCatalogIds());
                if ("internal_unit".equals(parent.edgeKind())) {
                    coverage.addAll(parent.producerLogicalInputCoverage());
                }
                if ("logical_result".equals(parent.edgeKind())) {
                    coverage.add(parent.logicalInputRefIndex());
                }
            }

            boolean exportsCatalog = !isRoot && singleUnitLayer && serverVerifiedLayerCompletesCatalog;
            boolean exportsLogical = singleUnitLayer
                    && (isRoot || exportsCatalog)
                    && serverVerifiedLayerCompletesAllRequiredSources
                    && coverage.containsAll(context.requiredLogicalInputRefIndexes())
                    && coveredCatalogs.containsAll(context.requiredCatalogIds());
            String unitRole = resolveUnitRole(targetUnitKind, exportsCatalog, exportsLogical);

            ObjectNode definition = assembleUnitRouteDefinition(
                    context,
                    targetUnitKind,
                    unitRole,
                    catalogId,
                    ordinal,
                    objectMapper.createArrayNode(),
                    parentEdges,
                    coverage,
                    exportsCatalog,
                    exportsLogical);

            String summaryNodeId = definition.path("summaryNodeId").asText();
            for (CompletedParentUnit parent : group) {
                if (summaryNodeId.equals(parent.producerSummaryNodeId())) {
                    throw WorkbenchException.invalid("bad_plan_node");
                }
            }

            int estimatedCost = estimateMergeDynamicTokens(targetUnitKind, group);
            built.add(new BuiltUnitRoute(
                    definition,
                    summaryNodeId,
                    CanonicalJsonV3.hash(definition),
                    ordinal,
                    estimatedCost));
        }
        return List.copyOf(built);
    }

    /**
     * Exact 15-key canonical JSON semantic comparison between server-rebuilt route
     * definitions and caller-proposed wire definitions. Accepts Jackson wire round-trips
     * where identical integral values deserialize as {@code IntNode} vs {@code LongNode},
     * while rejecting any extra, missing, reordered-array, type-mismatched, or altered field
     * and never treating client-proposed terminal booleans as authoritative.
     */
    public void verifyExact(List<BuiltUnitRoute> expectedRoutes, List<? extends JsonNode> proposedDefinitions) {
        if (expectedRoutes == null || proposedDefinitions == null) {
            throw WorkbenchException.fail("input_proof_mismatch");
        }
        if (expectedRoutes.size() != proposedDefinitions.size()) {
            throw WorkbenchException.fail("input_proof_mismatch");
        }
        for (int i = 0; i < expectedRoutes.size(); i++) {
            BuiltUnitRoute expectedRoute = expectedRoutes.get(i);
            if (expectedRoute == null) {
                throw WorkbenchException.fail("input_proof_mismatch");
            }
            JsonNode proposed = proposedDefinitions.get(i);
            ObjectNode proposalObj = WorkbenchJson.object(proposed, "bad_plan_node");
            WorkbenchJson.exact(
                    proposalObj,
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

            String claimedSummaryId = WorkbenchJson.id(proposalObj.get("summaryNodeId"));
            if (!claimedSummaryId.equals(computeSummaryNodeId(proposalObj))) {
                throw WorkbenchException.fail("summary_identity_mismatch");
            }
            ObjectNode expected = expectedRoute.definition();
            if (!CanonicalJsonV3.hash(expected).equals(CanonicalJsonV3.hash(proposalObj))
                    || !CanonicalJsonV3.text(expected).equals(CanonicalJsonV3.text(proposalObj))
                    || !canonicalJsonSemanticallyEqual(expected, proposalObj)) {
                throw WorkbenchException.fail("input_proof_mismatch");
            }
        }
    }

    private static boolean canonicalJsonSemanticallyEqual(JsonNode expected, JsonNode actual) {
        if (expected == null || actual == null) return expected == actual;
        if (expected.isNull()) return actual.isNull();
        if (expected.isBoolean()) return actual.isBoolean() && expected.booleanValue() == actual.booleanValue();
        if (expected.isTextual()) return actual.isTextual() && expected.textValue().equals(actual.textValue());
        if (expected.isIntegralNumber()) {
            return actual.isIntegralNumber() && expected.bigIntegerValue().equals(actual.bigIntegerValue());
        }
        if (expected.isNumber()) {
            return actual.isNumber()
                    && !actual.isIntegralNumber()
                    && Double.isFinite(expected.doubleValue())
                    && Double.isFinite(actual.doubleValue())
                    && expected.decimalValue().compareTo(actual.decimalValue()) == 0;
        }
        if (expected.isArray()) {
            if (!actual.isArray() || expected.size() != actual.size()) return false;
            for (int i = 0; i < expected.size(); i++) {
                if (!canonicalJsonSemanticallyEqual(expected.get(i), actual.get(i))) return false;
            }
            return true;
        }
        if (expected.isObject()) {
            if (!actual.isObject() || expected.size() != actual.size()) return false;
            var names = expected.fieldNames();
            while (names.hasNext()) {
                String key = names.next();
                if (!actual.has(key) || !canonicalJsonSemanticallyEqual(expected.get(key), actual.get(key))) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    public String computeSummaryNodeId(ObjectNode definition) {
        ObjectNode seed = definition.deepCopy();
        seed.remove("summaryNodeId");
        return "su_" + CanonicalJsonV3.hash(seed).substring(0, 32);
    }

    public String unitDefinitionHash(ObjectNode definition) {
        return CanonicalJsonV3.hash(definition);
    }

    public String unitRouteHash(
            long actorUserId,
            String sessionId,
            String runId,
            String manifestId,
            String corpusViewId,
            String summaryIdentityHash,
            String nodeTaskInputHash,
            String unitDefinitionHash) {
        if (actorUserId < 1 || isBlank(sessionId) || isBlank(runId)
                || isBlank(manifestId) || isBlank(corpusViewId)) {
            throw WorkbenchException.invalid("bad_plan_node");
        }
        requireSha256(summaryIdentityHash, "summary_identity_mismatch");
        requireSha256(nodeTaskInputHash, "input_proof_mismatch");
        requireSha256(unitDefinitionHash, "input_proof_mismatch");

        ObjectNode routeIdentity = objectMapper.createObjectNode();
        routeIdentity.put("routeVersion", 2);
        routeIdentity.put("actorUserId", actorUserId);
        routeIdentity.put("sessionId", sessionId);
        routeIdentity.put("runId", runId);
        routeIdentity.put("manifestId", manifestId);
        routeIdentity.put("corpusViewId", corpusViewId);
        routeIdentity.put("summaryIdentityHash", summaryIdentityHash);
        routeIdentity.put("nodeTaskInputHash", nodeTaskInputHash);
        routeIdentity.put("unitDefinitionHash", unitDefinitionHash);
        return CanonicalJsonV3.hash(routeIdentity);
    }

    /** Exact compact JSON UTF-8 serialization cost for one piece's dynamic user message. */
    private int estimatePieceDynamicTokens(List<PackedRawSlice> slices) {
        ObjectNode envelope = objectMapper.createObjectNode();
        envelope.put("unitKind", "piece");
        ArrayNode items = objectMapper.createArrayNode();
        for (int i = 0; i < slices.size(); i++) {
            PackedRawSlice slice = slices.get(i);
            ObjectNode item = objectMapper.createObjectNode();
            item.put("sourceIndex", i);
            item.put("logicalInputRefIndex", slice.logicalInputRefIndex());
            item.put("chatId", slice.chatId());
            item.put("messageId", slice.messageId());
            item.put("contentRevision", slice.contentRevision());
            item.put("timestampMs", slice.timestampMs());
            item.put("bodySha256", slice.bodySha256());
            item.put("startByte", slice.startByte());
            item.put("endByte", slice.endByte());
            item.put("text", slice.text());
            items.add(item);
        }
        envelope.set("sources", items);
        return estimateDynamicEnvelopeTokens(envelope);
    }

    /** Exact compact JSON UTF-8 serialization cost for one merge unit's dynamic user message. */
    public int estimateMergeDynamicTokens(String targetUnitKind, List<CompletedParentUnit> parents) {
        ObjectNode envelope = objectMapper.createObjectNode();
        envelope.put("unitKind", targetUnitKind);
        ArrayNode items = objectMapper.createArrayNode();
        for (int i = 0; i < parents.size(); i++) {
            CompletedParentUnit parent = parents.get(i);
            ObjectNode item = objectMapper.createObjectNode();
            item.put("bindingIndex", i);
            item.put("outputSchemaVersion", parent.outputSchemaVersion());
            item.set("payload", parent.completedPayload());
            items.add(item);
        }
        envelope.set("parents", items);
        return estimateDynamicEnvelopeTokens(envelope);
    }

    /**
     * Computes the exact incremental cost added to {@code ContextBudget.estimate} by
     * appending one user message carrying {@code envelope} as compact JSON text.
     */
    public int estimateDynamicEnvelopeTokens(ObjectNode envelope) {
        ObjectNode dynamicUserMessage = objectMapper.createObjectNode();
        dynamicUserMessage.put("role", "user");
        dynamicUserMessage.put("content", compactJsonString(envelope));
        return compactJsonBytes(dynamicUserMessage).length + DYNAMIC_MESSAGE_ENVELOPE_OVERHEAD;
    }

    private ObjectNode assembleUnitRouteDefinition(
            LogicalRouteContext context,
            String unitKind,
            String unitRole,
            String catalogId,
            int unitOrdinal,
            ArrayNode rawSourceBindings,
            ArrayNode parentEdges,
            TreeSet<Integer> coverage,
            boolean exportsCatalog,
            boolean exportsLogical) {
        ObjectNode definition = objectMapper.createObjectNode();
        definition.put("routeSchemaVersion", ROUTE_SCHEMA_VERSION);
        definition.put("logicalNodeId", context.logicalNodeId());
        definition.put("unitKind", unitKind);
        definition.put("unitRole", unitRole);
        if (catalogId == null) {
            definition.putNull("catalogId");
        }
        if (catalogId != null) {
            definition.put("catalogId", catalogId);
        }
        definition.put("unitOrdinal", unitOrdinal);
        definition.put("nodeTaskInputHash", context.nodeTaskInputHash());
        definition.put("nodeBindingsHash", context.nodeBindingsHash());
        definition.put("outputSchemaVersion", context.outputSchemaVersion());
        definition.set("rawSourceBindings", rawSourceBindings);
        definition.set("parentEdges", parentEdges);
        ArrayNode coverageArray = objectMapper.createArrayNode();
        for (Integer idx : coverage) {
            coverageArray.add(idx);
        }
        definition.set("logicalInputCoverage", coverageArray);
        definition.put("exportsCatalog", exportsCatalog);
        definition.put("exportsLogical", exportsLogical);

        String summaryNodeId = computeSummaryNodeId(definition);
        definition.put("summaryNodeId", summaryNodeId);
        return definition;
    }

    private List<PackedRawSlice> splitMessageAtUtf8ScalarBoundaries(
            RawSourceMessage message,
            int effectiveInputCapacity) {
        byte[] body = message.utf8Body();
        if (body.length == 0) {
            PackedRawSlice emptySlice = toSlice(message, 0, 0, "");
            if (estimatePieceDynamicTokens(List.of(emptySlice)) > effectiveInputCapacity) {
                throw WorkbenchException.fail("payload_too_large");
            }
            return List.of(emptySlice);
        }

        List<PackedRawSlice> result = new ArrayList<>();
        int pos = 0;
        while (pos < body.length) {
            List<Integer> scalarEnds = collectScalarBoundariesWithin(body, pos, MAX_RAW_SLICE_BYTES);
            if (scalarEnds.isEmpty()) {
                throw WorkbenchException.fail("payload_too_large");
            }
            int firstEnd = scalarEnds.get(0);
            PackedRawSlice singleScalar = toSlice(message, pos, firstEnd, utf8Slice(body, pos, firstEnd));
            if (estimatePieceDynamicTokens(List.of(singleScalar)) > effectiveInputCapacity) {
                throw WorkbenchException.fail("payload_too_large");
            }

            int lo = 0;
            int hi = scalarEnds.size() - 1;
            int bestIndex = 0;
            PackedRawSlice bestSlice = singleScalar;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                int candidateEnd = scalarEnds.get(mid);
                PackedRawSlice candidate = toSlice(message, pos, candidateEnd, utf8Slice(body, pos, candidateEnd));
                if (estimatePieceDynamicTokens(List.of(candidate)) <= effectiveInputCapacity) {
                    bestIndex = mid;
                    bestSlice = candidate;
                    lo = mid + 1;
                    continue;
                }
                hi = mid - 1;
            }
            result.add(bestSlice);
            pos = scalarEnds.get(bestIndex);
        }
        return result;
    }

    private List<List<PackedRawSlice>> packSlicesGreedily(
            List<PackedRawSlice> slices,
            int effectiveInputCapacity) {
        List<List<PackedRawSlice>> groups = new ArrayList<>();
        List<PackedRawSlice> current = new ArrayList<>();
        for (PackedRawSlice slice : slices) {
            if (current.isEmpty()) {
                current.add(slice);
                continue;
            }
            if (current.size() < MAX_RAW_SOURCES_PER_PIECE) {
                List<PackedRawSlice> candidate = new ArrayList<>(current.size() + 1);
                candidate.addAll(current);
                candidate.add(slice);
                if (estimatePieceDynamicTokens(candidate) <= effectiveInputCapacity) {
                    current = candidate;
                    continue;
                }
            }
            groups.add(List.copyOf(current));
            current = new ArrayList<>();
            current.add(slice);
        }
        if (!current.isEmpty()) {
            groups.add(List.copyOf(current));
        }
        return groups;
    }

    private List<List<CompletedParentUnit>> packParentsGreedily(
            List<CompletedParentUnit> parents,
            String targetUnitKind,
            int effectiveInputCapacity) {
        for (CompletedParentUnit parent : parents) {
            if (estimateMergeDynamicTokens(targetUnitKind, List.of(parent)) > effectiveInputCapacity) {
                throw WorkbenchException.fail("payload_too_large");
            }
        }
        List<List<CompletedParentUnit>> groups = new ArrayList<>();
        List<CompletedParentUnit> current = new ArrayList<>();
        for (CompletedParentUnit parent : parents) {
            if (current.isEmpty()) {
                current.add(parent);
                continue;
            }
            if (current.size() < MAX_PARENTS_PER_UNIT) {
                List<CompletedParentUnit> candidate = new ArrayList<>(current.size() + 1);
                candidate.addAll(current);
                candidate.add(parent);
                if (estimateMergeDynamicTokens(targetUnitKind, candidate) <= effectiveInputCapacity) {
                    current = candidate;
                    continue;
                }
            }
            groups.add(List.copyOf(current));
            current = new ArrayList<>();
            current.add(parent);
        }
        if (!current.isEmpty()) {
            groups.add(List.copyOf(current));
        }
        return groups;
    }

    private static int validateParentForLayer(
            LogicalRouteContext context,
            boolean isRoot,
            String catalogId,
            CompletedParentUnit parent,
            int startingOrdinal,
            int lastInternalOrdinal,
            Set<String> seenParents) {
        if (parent == null) throw WorkbenchException.invalid("bad_plan_node");
        if (!seenParents.add(parent.producerSummaryNodeId())) {
            throw WorkbenchException.invalid("bad_plan_node");
        }
        if (!isRoot && (parent.coveredCatalogIds().isEmpty()
                || !Set.of(catalogId).equals(parent.coveredCatalogIds()))) {
            throw WorkbenchException.fail("input_scope_denied");
        }
        if ("internal_unit".equals(parent.edgeKind())) {
            if (!context.logicalNodeId().equals(parent.producerNodeId())
                    || parent.logicalInputRefIndex() != null
                    || parent.producerOrdinal() <= lastInternalOrdinal
                    || parent.producerOrdinal() >= startingOrdinal) {
                throw WorkbenchException.fail("input_scope_denied");
            }
            return parent.producerOrdinal();
        }
        if (context.logicalNodeId().equals(parent.producerNodeId())
                || parent.logicalInputRefIndex() == null
                || parent.logicalInputRefIndex() < 0) {
            throw WorkbenchException.fail("input_scope_denied");
        }
        return lastInternalOrdinal;
    }

    private static void verifyRawSourceConsistencyAndRanges(List<RawSourceMessage> sorted) {
        Map<String, List<RawSourceMessage>> slicesByMessage = new HashMap<>();
        for (RawSourceMessage message : sorted) {
            String key = message.chatId() + ":" + message.messageId();
            slicesByMessage.computeIfAbsent(key, ignored -> new ArrayList<>()).add(message);
        }
        for (List<RawSourceMessage> group : slicesByMessage.values()) {
            RawSourceMessage first = group.get(0);
            long expectedRevision = first.contentRevision();
            String expectedBodySha = first.bodySha256();
            for (RawSourceMessage slice : group) {
                if (slice.contentRevision() != expectedRevision
                        || !expectedBodySha.equals(slice.bodySha256())) {
                    throw WorkbenchException.fail("input_proof_mismatch");
                }
            }
            group.sort(Comparator.comparingLong(RawSourceMessage::startByte)
                    .thenComparingLong(RawSourceMessage::endByte));
            if (group.size() == 1) {
                RawSourceMessage only = group.get(0);
                if (only.startByte() == only.endByte() && only.startByte() > 0) {
                    throw WorkbenchException.invalid("bad_plan_node");
                }
                continue;
            }
            for (RawSourceMessage slice : group) {
                if (slice.startByte() == slice.endByte()) {
                    throw WorkbenchException.invalid("bad_plan_node");
                }
            }
            for (int i = 1; i < group.size(); i++) {
                RawSourceMessage prev = group.get(i - 1);
                RawSourceMessage curr = group.get(i);
                if (curr.startByte() < prev.endByte()) {
                    throw WorkbenchException.invalid("bad_plan_node");
                }
            }
        }
    }

    private static List<Integer> collectScalarBoundariesWithin(byte[] utf8, int start, int maxBytes) {
        List<Integer> ends = new ArrayList<>();
        int limit = Math.min(utf8.length, start + maxBytes);
        int cursor = start;
        while (cursor < limit) {
            int len = utf8ScalarByteLength(utf8[cursor]);
            if (cursor + len > limit) break;
            cursor += len;
            ends.add(cursor);
        }
        return ends;
    }

    private static int utf8ScalarByteLength(byte lead) {
        int b = lead & 0xFF;
        if ((b & 0x80) == 0) return 1;
        if ((b & 0xE0) == 0xC0) return 2;
        if ((b & 0xF0) == 0xE0) return 3;
        if ((b & 0xF8) == 0xF0) return 4;
        throw WorkbenchException.invalid("bad_plan_node");
    }

    private static void validateStrictUtf8(byte[] bytes) {
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
        } catch (CharacterCodingException ex) {
            throw WorkbenchException.invalid("bad_plan_node");
        }
    }

    private static String utf8Slice(byte[] body, int start, int end) {
        return new String(body, start, end - start, StandardCharsets.UTF_8);
    }

    private static PackedRawSlice toSlice(RawSourceMessage message, int relStart, int relEnd, String text) {
        return new PackedRawSlice(
                message.logicalInputRefIndex(),
                message.chatId(),
                message.messageId(),
                message.contentRevision(),
                message.timestampMs(),
                message.bodySha256(),
                message.startByte() + relStart,
                message.startByte() + relEnd,
                text);
    }

    private static String resolveUnitRole(String unitKind, boolean exportsCatalog, boolean exportsLogical) {
        if (exportsCatalog) return "catalog_terminal";
        if (exportsLogical) return "logical_terminal";
        return "piece".equals(unitKind) ? "piece" : "merge";
    }

    private String compactJsonString(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            throw WorkbenchException.invalid("bad_plan_node");
        }
    }

    private byte[] compactJsonBytes(JsonNode node) {
        try {
            return objectMapper.writeValueAsBytes(node);
        } catch (JsonProcessingException ex) {
            throw WorkbenchException.invalid("bad_plan_node");
        }
    }

    private static void requireSha256(String value, String reason) {
        if (value == null || !value.matches("[a-f0-9]{64}")) {
            throw WorkbenchException.fail(reason);
        }
    }

    private static Set<Integer> copyNonNegativeInts(Set<Integer> values) {
        TreeSet<Integer> copy = new TreeSet<>();
        for (Integer v : values) {
            if (v == null || v < 0) throw WorkbenchException.invalid("bad_plan_node");
            copy.add(v);
        }
        return Set.copyOf(copy);
    }

    private static Set<String> copyNonBlankIds(Set<String> values) {
        TreeSet<String> copy = new TreeSet<>();
        for (String v : values) {
            if (isBlank(v) || !v.matches("[A-Za-z0-9_-]{1,64}")) {
                throw WorkbenchException.invalid("bad_plan_node");
            }
            copy.add(v);
        }
        return Set.copyOf(copy);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
