package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Objects;
import java.util.Set;

/**
 * Shared strict validator for persisted {@link WorkbenchBudgetMaterialService.BudgetMaterial}
 * metadata blocks. Recomputes the exact 17-key {@code semanticBudgetHash} and
 * 8-key {@code provenanceHash} definitions from {@link WorkbenchBudgetMaterialService}
 * without forking budget format or hash semantics.
 */
public final class WorkbenchBudgetMaterialValidator {
    private static final ObjectMapper HASH_MAPPER = new ObjectMapper();
    private static final Set<String> CAP_SOURCES = Set.of(
            "explicit_policy", "provider_catalog", "clamped_policy_and_catalog");
    private static final Set<String> OUTPUT_MODES = Set.of("auto", "explicit");
    private static final String[] EXACT_KEYS = {
            "schemaVersion", "ownerUserId", "sessionId", "runId",
            "providerId", "providerAdapter", "model",
            "profileId", "profileVersion", "policyVersion",
            "inputCapSource", "outputCapSource", "requestedOutputMode", "estimationMethod",
            "totalEstimateBudgetTokens", "reservedOutputTokens",
            "fixedFrameEstimatedTokens", "effectiveInputEstimateCapacity",
            "fixedFrameDeductedOnce", "fixedFrameDigest",
            "semanticBudgetHash", "provenanceHash", "catalogRevision", "issuedAtEpochMs"
    };

    public record VerifiedBudgetMaterial(
            long ownerUserId,
            String sessionId,
            String runId,
            long providerId,
            String providerAdapter,
            String model,
            String profileId,
            String profileVersion,
            String policyVersion,
            String inputCapSource,
            String outputCapSource,
            String requestedOutputMode,
            String estimationMethod,
            int totalEstimateBudgetTokens,
            int reservedOutputTokens,
            int fixedFrameEstimatedTokens,
            int effectiveInputEstimateCapacity,
            String fixedFrameDigest,
            String semanticBudgetHash,
            String provenanceHash,
            String catalogRevision,
            long issuedAtEpochMs) {}

    public record ExpectedNodeBinding(
            long ownerUserId,
            String sessionId,
            String runId,
            long providerId,
            String providerAdapter,
            String model,
            String profileId,
            String profileVersion,
            Integer expectedActualOutputLimit,
            String expectedFixedFrameDigest,
            ObjectNode modelSettings,
            String expectedModelSettingsHash) {}

    private WorkbenchBudgetMaterialValidator() {}

    /**
     * Validates exact 24-key schema, strict JSON scalar types/ranges/booleans,
     * arithmetic capacity invariant, and recomputes both 17-key semantic and
     * 8-key provenance SHA-256 hashes. Rejects any extra, missing, or mutated field.
     */
    public static VerifiedBudgetMaterial validateStrict(JsonNode raw) {
        ObjectNode bm = WorkbenchJson.object(raw, "task_params_mismatch");
        try {
            WorkbenchJson.exact(bm, EXACT_KEYS);
        } catch (WorkbenchException ex) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        String schemaVersion = strictNonBlankText(bm.get("schemaVersion"), 64);
        if (!WorkbenchBudgetMaterialService.SCHEMA_VERSION.equals(schemaVersion)) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        long ownerUserId = strictLong(bm.get("ownerUserId"), 1L, Long.MAX_VALUE);
        String sessionId = strictNonBlankText(bm.get("sessionId"), 128);
        String runId = strictNonBlankText(bm.get("runId"), 128);
        long providerId = strictLong(bm.get("providerId"), 1L, Long.MAX_VALUE);
        String providerAdapter = strictNonBlankText(bm.get("providerAdapter"), 64);
        String model = strictNonBlankText(bm.get("model"), 128);
        String profileId = strictNonBlankText(bm.get("profileId"), 128);
        String profileVersion = strictNonBlankText(bm.get("profileVersion"), 64);
        String policyVersion = strictNonBlankText(bm.get("policyVersion"), WorkbenchBudgetProperties.MAX_POLICY_VERSION_LENGTH);
        String inputCapSource = strictEnum(bm.get("inputCapSource"), CAP_SOURCES);
        String outputCapSource = strictEnum(bm.get("outputCapSource"), CAP_SOURCES);
        String requestedOutputMode = strictEnum(bm.get("requestedOutputMode"), OUTPUT_MODES);
        String estimationMethod = strictNonBlankText(bm.get("estimationMethod"), 128);
        if (!WorkbenchBudgetMaterialService.ESTIMATION_METHOD.equals(estimationMethod)) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        int totalBudget = strictInt(bm.get("totalEstimateBudgetTokens"), 2, WorkbenchBudgetProperties.MAX_FINITE_INPUT_TOKENS);
        int reservedOutput = strictInt(bm.get("reservedOutputTokens"), 1, WorkbenchBudgetProperties.MAX_FINITE_OUTPUT_TOKENS);
        if (reservedOutput >= totalBudget) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        int fixedFrameTokens = strictInt(bm.get("fixedFrameEstimatedTokens"), 1, WorkbenchBudgetProperties.MAX_FINITE_INPUT_TOKENS);
        int effectiveInputCapacity = strictInt(bm.get("effectiveInputEstimateCapacity"), 1, WorkbenchBudgetProperties.MAX_FINITE_INPUT_TOKENS);
        if ((long) totalBudget - (long) reservedOutput - (long) fixedFrameTokens != (long) effectiveInputCapacity) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        JsonNode deductedNode = bm.get("fixedFrameDeductedOnce");
        if (deductedNode == null || !deductedNode.isBoolean() || !deductedNode.booleanValue()) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        String fixedFrameDigest = WorkbenchJson.hash(bm.get("fixedFrameDigest"), "task_params_mismatch");
        String semanticBudgetHash = WorkbenchJson.hash(bm.get("semanticBudgetHash"), "task_params_mismatch");
        String provenanceHash = WorkbenchJson.hash(bm.get("provenanceHash"), "task_params_mismatch");
        JsonNode revisionNode = bm.get("catalogRevision");
        String catalogRevision;
        if (revisionNode.isNull()) {
            catalogRevision = null;
        } else {
            catalogRevision = strictNonBlankText(revisionNode, WorkbenchBudgetProperties.MAX_CATALOG_REVISION_LENGTH);
        }
        if (!WorkbenchBudgetProperties.isValidExplicitPolicyVersion(policyVersion)) {
            boolean catalogOnlySources = "provider_catalog".equals(inputCapSource)
                    && "provider_catalog".equals(outputCapSource);
            if (!catalogOnlySources
                    || !policyVersion.equals(WorkbenchBudgetProperties.deriveCatalogPolicyVersion(catalogRevision))) {
                throw WorkbenchException.fail("task_params_mismatch");
            }
        }
        long issuedAtEpochMs = strictLong(bm.get("issuedAtEpochMs"), 1L, Long.MAX_VALUE);

        // Exact 17-key semanticBudgetHash recomputation (matches WorkbenchBudgetMaterialService).
        ObjectNode semanticPayload = HASH_MAPPER.createObjectNode();
        semanticPayload.put("schemaVersion", schemaVersion);
        semanticPayload.put("providerId", providerId);
        semanticPayload.put("providerAdapter", providerAdapter);
        semanticPayload.put("model", model);
        semanticPayload.put("profileId", profileId);
        semanticPayload.put("profileVersion", profileVersion);
        semanticPayload.put("policyVersion", policyVersion);
        semanticPayload.put("inputCapSource", inputCapSource);
        semanticPayload.put("outputCapSource", outputCapSource);
        semanticPayload.put("requestedOutputMode", requestedOutputMode);
        semanticPayload.put("estimationMethod", estimationMethod);
        semanticPayload.put("totalEstimateBudgetTokens", totalBudget);
        semanticPayload.put("reservedOutputTokens", reservedOutput);
        semanticPayload.put("fixedFrameEstimatedTokens", fixedFrameTokens);
        semanticPayload.put("effectiveInputEstimateCapacity", effectiveInputCapacity);
        semanticPayload.put("fixedFrameDeductedOnce", true);
        semanticPayload.put("fixedFrameDigest", fixedFrameDigest);
        if (!CanonicalJsonV3.hash(semanticPayload).equals(semanticBudgetHash)) {
            throw WorkbenchException.fail("task_params_mismatch");
        }

        // Exact 8-key provenanceHash recomputation (matches WorkbenchBudgetMaterialService).
        ObjectNode provenancePayload = HASH_MAPPER.createObjectNode();
        provenancePayload.put("schemaVersion", schemaVersion);
        provenancePayload.put("ownerUserId", ownerUserId);
        provenancePayload.put("sessionId", sessionId);
        provenancePayload.put("runId", runId);
        provenancePayload.put("providerId", providerId);
        provenancePayload.put("policyVersion", policyVersion);
        if (catalogRevision == null) {
            provenancePayload.putNull("catalogRevision");
        } else {
            provenancePayload.put("catalogRevision", catalogRevision);
        }
        provenancePayload.put("semanticBudgetHash", semanticBudgetHash);
        if (!CanonicalJsonV3.hash(provenancePayload).equals(provenanceHash)) {
            throw WorkbenchException.fail("task_params_mismatch");
        }

        return new VerifiedBudgetMaterial(
                ownerUserId, sessionId, runId,
                providerId, providerAdapter, model,
                profileId, profileVersion, policyVersion,
                inputCapSource, outputCapSource, requestedOutputMode, estimationMethod,
                totalBudget, reservedOutput, fixedFrameTokens, effectiveInputCapacity,
                fixedFrameDigest, semanticBudgetHash, provenanceHash,
                catalogRevision, issuedAtEpochMs);
    }

    /**
     * Strict validation for non-fact semantic bindings: requires non-null
     * {@code expectedActualOutputLimit}, {@code expectedFixedFrameDigest},
     * {@code modelSettings}, and {@code expectedModelSettingsHash} so semantic
     * binding and actual fixed-frame checks can never be silently skipped by
     * passing null fields.
     */
    public static VerifiedBudgetMaterial validateForSemanticBinding(JsonNode raw, ExpectedNodeBinding expected) {
        if (expected == null
                || expected.expectedActualOutputLimit() == null
                || expected.expectedFixedFrameDigest() == null
                || expected.modelSettings() == null
                || expected.expectedModelSettingsHash() == null) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        return validateForNodeBinding(raw, expected);
    }

    /**
     * Strict validation plus exact binding checks against owned node identity,
     * provider/model, profile (custom or server builtin), output limit, optional
     * fixed frame digest, and paired {@code modelSettingsBudgetHash} (single-sided
     * null between {@code modelSettings} and {@code expectedModelSettingsHash} is
     * always rejected).
     */
    public static VerifiedBudgetMaterial validateForNodeBinding(JsonNode raw, ExpectedNodeBinding expected) {
        if (expected == null) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        VerifiedBudgetMaterial verified = validateStrict(raw);
        if (verified.ownerUserId() != expected.ownerUserId()
                || !verified.sessionId().equals(expected.sessionId())
                || !verified.runId().equals(expected.runId())
                || verified.providerId() != expected.providerId()
                || !verified.providerAdapter().equals(expected.providerAdapter())
                || !verified.model().equals(expected.model())
                || !verified.profileId().equals(expected.profileId())
                || !verified.profileVersion().equals(expected.profileVersion())) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        if (expected.expectedActualOutputLimit() != null
                && verified.reservedOutputTokens() != expected.expectedActualOutputLimit()) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        if (expected.expectedFixedFrameDigest() != null
                && !verified.fixedFrameDigest().equals(expected.expectedFixedFrameDigest())) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        boolean hasModelSettings = expected.modelSettings() != null;
        boolean hasModelSettingsHash = expected.expectedModelSettingsHash() != null;
        if (hasModelSettings != hasModelSettingsHash) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        if (hasModelSettings) {
            String computed = TaskSemanticMapper.modelSettingsBudgetHash(
                    expected.modelSettings(), verified.semanticBudgetHash());
            if (!computed.equals(expected.expectedModelSettingsHash())) {
                throw WorkbenchException.fail("task_params_mismatch");
            }
        }
        return verified;
    }

    /**
     * Concurrent first-writer adoption policy: every non-clock field across the
     * 24-key schema ({@code schemaVersion} and {@code fixedFrameDeductedOnce} are
     * fixed by {@link #validateStrict}) plus {@code semanticBudgetHash} and
     * {@code provenanceHash} must match identically. Only {@code issuedAtEpochMs}
     * (already validated {@code > 0} on both sides) may differ when two identical
     * computations race into {@code FOR UPDATE}; in that case the persisted first
     * writer's material and original {@code issuedAtEpochMs} are retained verbatim.
     */
    public static void requireEquivalentForFirstWriter(
            VerifiedBudgetMaterial persisted, VerifiedBudgetMaterial incoming) {
        if (persisted == null || incoming == null) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        if (persisted.ownerUserId() != incoming.ownerUserId()
                || !persisted.sessionId().equals(incoming.sessionId())
                || !persisted.runId().equals(incoming.runId())
                || persisted.providerId() != incoming.providerId()
                || !persisted.providerAdapter().equals(incoming.providerAdapter())
                || !persisted.model().equals(incoming.model())
                || !persisted.profileId().equals(incoming.profileId())
                || !persisted.profileVersion().equals(incoming.profileVersion())
                || !persisted.policyVersion().equals(incoming.policyVersion())
                || !persisted.inputCapSource().equals(incoming.inputCapSource())
                || !persisted.outputCapSource().equals(incoming.outputCapSource())
                || !persisted.requestedOutputMode().equals(incoming.requestedOutputMode())
                || !persisted.estimationMethod().equals(incoming.estimationMethod())
                || persisted.totalEstimateBudgetTokens() != incoming.totalEstimateBudgetTokens()
                || persisted.reservedOutputTokens() != incoming.reservedOutputTokens()
                || persisted.fixedFrameEstimatedTokens() != incoming.fixedFrameEstimatedTokens()
                || persisted.effectiveInputEstimateCapacity() != incoming.effectiveInputEstimateCapacity()
                || !persisted.fixedFrameDigest().equals(incoming.fixedFrameDigest())
                || !Objects.equals(persisted.catalogRevision(), incoming.catalogRevision())
                || !persisted.semanticBudgetHash().equals(incoming.semanticBudgetHash())
                || !persisted.provenanceHash().equals(incoming.provenanceHash())) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
    }

    /**
     * Resolves expected budget profileId/profileVersion strings from a semantic
     * binding node (custom numeric IDs or server-owned builtin catalog entry).
     */
    public static String[] expectedProfileIdentity(ObjectNode semantic) {
        String role = WorkbenchJson.text(semantic.get("role"), 32, "task_params_mismatch");
        JsonNode profileIdNode = semantic.get("profileId");
        JsonNode profileVersionNode = semantic.get("profileVersion");
        if (profileIdNode != null && !profileIdNode.isNull()) {
            long id = strictLong(profileIdNode, 1L, Long.MAX_VALUE);
            long version = strictLong(profileVersionNode, 1L, Long.MAX_VALUE);
            return new String[]{Long.toString(id), Long.toString(version)};
        }
        if (profileVersionNode != null && !profileVersionNode.isNull()) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        WorkbenchBuiltinRoleCatalog.BuiltinRole builtin = WorkbenchBuiltinRoleCatalog.requireForNodeRole(role);
        return new String[]{builtin.builtinProfileId(), builtin.builtinProfileVersion()};
    }

    private static String strictNonBlankText(JsonNode node, int cap) {
        if (node == null || !node.isTextual()) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        String value = node.textValue();
        if (value.isBlank() || value.length() > cap) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        return value;
    }

    private static String strictEnum(JsonNode node, Set<String> allowed) {
        if (node == null || !node.isTextual() || !allowed.contains(node.textValue())) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        return node.textValue();
    }

    private static long strictLong(JsonNode node, long lo, long hi) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong()) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        long v = node.longValue();
        if (v < lo || v > hi) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        return v;
    }

    private static int strictInt(JsonNode node, int lo, int hi) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        int v = node.intValue();
        if (v < lo || v > hi) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        return v;
    }
}
