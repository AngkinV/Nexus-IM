package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.service.agent.AgentProviderService;
import com.nexus.chat.service.agent.workbench.WorkbenchBudgetMaterialService.BudgetMaterial;
import com.nexus.chat.service.agent.workbench.WorkbenchBudgetMaterialService.BudgetMaterialRequest;
import com.nexus.chat.service.agent.workbench.WorkbenchBudgetMaterialValidator.VerifiedBudgetMaterial;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkbenchBudgetPolicyVersionTest {
    private static final String EMOJI = new String(Character.toChars(0x1F600));
    private static final String PUA_E000 = String.valueOf((char) 0xE000);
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

    private WorkbenchBudgetMaterialService serviceWith(
            Integer policyInput,
            Integer policyOutput,
            String configuredPolicyVersion,
            Integer catalogInput,
            Integer catalogOutput,
            String catalogRevision) {
        AgentProviderService.ResolvedProvider resolved = new AgentProviderService.ResolvedProvider(
                7L, "openai", "Test Channel", "https://secret.example.invalid/v1", "gpt-test", "sk-secret-raw-key");
        ObjectNode catalog = mapper.createObjectNode();
        catalog.put("status", "ready");
        if (catalogRevision == null) {
            catalog.putNull("revision");
        } else {
            catalog.put("revision", catalogRevision);
        }
        ArrayNode models = catalog.putArray("models");
        ObjectNode model = models.addObject().put("id", "gpt-test");
        if (catalogInput != null) {
            model.put("maxInputTokens", catalogInput);
        }
        if (catalogOutput != null) {
            model.put("maxOutputTokens", catalogOutput);
        }
        WorkbenchBudgetProperties props = new WorkbenchBudgetProperties(policyInput, policyOutput, configuredPolicyVersion);
        return new WorkbenchBudgetMaterialService(new StubProviderService(mapper, resolved, catalog), props, mapper, fixedClock);
    }

    private BudgetMaterialRequest sampleRequest(JsonNode requestedMaxOutputTokens) {
        return new BudgetMaterialRequest(
                42L, "sess-1", "run-1", 7L, "prof-1", "3",
                requestedMaxOutputTokens, sampleMessages(), sampleTools());
    }

    private ArrayNode sampleMessages() {
        ArrayNode messages = mapper.createArrayNode();
        messages.addObject().put("role", "system").put("content", "be concise");
        return messages;
    }

    private ArrayNode sampleTools() {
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

    private ObjectNode recomputeHashes(ObjectNode meta) {
        ObjectNode semantic = mapper.createObjectNode();
        semantic.set("schemaVersion", meta.get("schemaVersion"));
        semantic.set("providerId", meta.get("providerId"));
        semantic.set("providerAdapter", meta.get("providerAdapter"));
        semantic.set("model", meta.get("model"));
        semantic.set("profileId", meta.get("profileId"));
        semantic.set("profileVersion", meta.get("profileVersion"));
        semantic.set("policyVersion", meta.get("policyVersion"));
        semantic.set("inputCapSource", meta.get("inputCapSource"));
        semantic.set("outputCapSource", meta.get("outputCapSource"));
        semantic.set("requestedOutputMode", meta.get("requestedOutputMode"));
        semantic.set("estimationMethod", meta.get("estimationMethod"));
        semantic.set("totalEstimateBudgetTokens", meta.get("totalEstimateBudgetTokens"));
        semantic.set("reservedOutputTokens", meta.get("reservedOutputTokens"));
        semantic.set("fixedFrameEstimatedTokens", meta.get("fixedFrameEstimatedTokens"));
        semantic.set("effectiveInputEstimateCapacity", meta.get("effectiveInputEstimateCapacity"));
        semantic.set("fixedFrameDeductedOnce", meta.get("fixedFrameDeductedOnce"));
        semantic.set("fixedFrameDigest", meta.get("fixedFrameDigest"));
        String semanticHash = CanonicalJsonV3.hash(semantic);
        meta.put("semanticBudgetHash", semanticHash);

        ObjectNode provenance = mapper.createObjectNode();
        provenance.set("schemaVersion", meta.get("schemaVersion"));
        provenance.set("ownerUserId", meta.get("ownerUserId"));
        provenance.set("sessionId", meta.get("sessionId"));
        provenance.set("runId", meta.get("runId"));
        provenance.set("providerId", meta.get("providerId"));
        provenance.set("policyVersion", meta.get("policyVersion"));
        provenance.set("catalogRevision", meta.get("catalogRevision"));
        provenance.put("semanticBudgetHash", semanticHash);
        meta.put("provenanceHash", CanonicalJsonV3.hash(provenance));
        return meta;
    }

    @Test
    void catalogOnlyBoundary120InlineAnd121And128Sha256PassStrictValidation() {
        String rev120 = "a".repeat(120);
        BudgetMaterial mat120 = serviceWith(null, null, null, 8192, 1024, rev120)
                .produce(sampleRequest(NullNode.getInstance()));
        assertEquals("catalog:" + rev120, mat120.policyVersion());
        assertEquals(128, mat120.policyVersion().length());
        assertEquals(rev120, mat120.catalogRevision());
        VerifiedBudgetMaterial verified120 = WorkbenchBudgetMaterialValidator.validateStrict(mat120.toMetadataJson(mapper));
        assertEquals("catalog:" + rev120, verified120.policyVersion());
        assertEquals(rev120, verified120.catalogRevision());

        String rev121 = "a".repeat(120) + "b";
        BudgetMaterial mat121 = serviceWith(null, null, null, 8192, 1024, rev121)
                .produce(sampleRequest(NullNode.getInstance()));
        String expected121 = "catalog-sha256:" + WorkbenchCrypto.sha(rev121);
        assertEquals(expected121, mat121.policyVersion());
        assertEquals(79, mat121.policyVersion().length());
        assertEquals(rev121, mat121.catalogRevision());
        VerifiedBudgetMaterial verified121 = WorkbenchBudgetMaterialValidator.validateStrict(mat121.toMetadataJson(mapper));
        assertEquals(expected121, verified121.policyVersion());
        assertEquals(rev121, verified121.catalogRevision());

        String rev128 = "z".repeat(128);
        BudgetMaterial mat128 = serviceWith(null, null, null, 8192, 1024, rev128)
                .produce(sampleRequest(NullNode.getInstance()));
        String expected128 = "catalog-sha256:" + WorkbenchCrypto.sha(rev128);
        assertEquals(expected128, mat128.policyVersion());
        assertEquals(79, mat128.policyVersion().length());
        assertEquals(rev128, mat128.catalogRevision());
        VerifiedBudgetMaterial verified128 = WorkbenchBudgetMaterialValidator.validateStrict(mat128.toMetadataJson(mapper));
        assertEquals(expected128, verified128.policyVersion());
        assertEquals(rev128, verified128.catalogRevision());
    }

    @Test
    void catalogOnlyNonAsciiUtf8Revision128And120PassStrictValidation() {
        String rev128Utf8 = "中".repeat(127) + "界";
        assertEquals(128, rev128Utf8.length());
        BudgetMaterial mat128 = serviceWith(null, null, null, 8192, 1024, rev128Utf8)
                .produce(sampleRequest(NullNode.getInstance()));
        String expected128 = "catalog-sha256:" + WorkbenchCrypto.sha(rev128Utf8);
        assertEquals(expected128, mat128.policyVersion());
        assertEquals(79, mat128.policyVersion().length());
        assertEquals(rev128Utf8, mat128.catalogRevision());
        VerifiedBudgetMaterial verified128 = WorkbenchBudgetMaterialValidator.validateStrict(mat128.toMetadataJson(mapper));
        assertEquals(expected128, verified128.policyVersion());
        assertEquals(rev128Utf8, verified128.catalogRevision());

        String rev120Utf8 = "中".repeat(120);
        BudgetMaterial mat120 = serviceWith(null, null, null, 8192, 1024, rev120Utf8)
                .produce(sampleRequest(NullNode.getInstance()));
        assertEquals("catalog:" + rev120Utf8, mat120.policyVersion());
        assertEquals(128, mat120.policyVersion().length());
        assertEquals(rev120Utf8, mat120.catalogRevision());
        VerifiedBudgetMaterial verified120 = WorkbenchBudgetMaterialValidator.validateStrict(mat120.toMetadataJson(mapper));
        assertEquals("catalog:" + rev120Utf8, verified120.policyVersion());
        assertEquals(rev120Utf8, verified120.catalogRevision());
    }

    @Test
    void nullBlankAnd129CatalogRevisionAndPolicyVersionUseControlledReasonsNotUnchecked500() {
        for (String catalogRev : new String[]{null, "", "   ", "r".repeat(129)}) {
            BudgetMaterial produced = serviceWith(null, null, null, 8192, 1024, catalogRev)
                    .produce(sampleRequest(NullNode.getInstance()));
            assertEquals("catalog-only", produced.policyVersion());
            assertNull(produced.catalogRevision());
            VerifiedBudgetMaterial verified = WorkbenchBudgetMaterialValidator.validateStrict(produced.toMetadataJson(mapper));
            assertEquals("catalog-only", verified.policyVersion());
            assertNull(verified.catalogRevision());
        }

        assertEquals("catalog-only", WorkbenchBudgetProperties.deriveCatalogPolicyVersion(null));

        for (String invalidExplicit : List.of("", "   ", "p".repeat(129))) {
            WorkbenchException ex = assertThrows(WorkbenchException.class,
                    () -> serviceWith(4096, 512, invalidExplicit, 8192, 1024, "rev-1")
                            .produce(sampleRequest(NullNode.getInstance())));
            assertEquals("reader_config_invalid", ex.reason());
        }

        BudgetMaterial validBase = serviceWith(null, null, null, 8192, 1024, "rev-1")
                .produce(sampleRequest(NullNode.getInstance()));
        for (String badCatalogRevision : List.of("", "   ", "r".repeat(129))) {
            ObjectNode tampered = validBase.toMetadataJson(mapper);
            tampered.put("catalogRevision", badCatalogRevision);
            recomputeHashes(tampered);
            WorkbenchException ex = assertThrows(WorkbenchException.class,
                    () -> WorkbenchBudgetMaterialValidator.validateStrict(tampered));
            assertEquals("task_params_mismatch", ex.reason());
        }
        for (String badPolicyVersion : new String[]{null, "", "   ", "p".repeat(129)}) {
            ObjectNode tampered = validBase.toMetadataJson(mapper);
            if (badPolicyVersion == null) {
                tampered.putNull("policyVersion");
            } else {
                tampered.put("policyVersion", badPolicyVersion);
            }
            recomputeHashes(tampered);
            WorkbenchException ex = assertThrows(WorkbenchException.class,
                    () -> WorkbenchBudgetMaterialValidator.validateStrict(tampered));
            assertEquals("task_params_mismatch", ex.reason());
        }
    }

    @Test
    void explicit64Allowed65RejectedAndShortCatalogPrefixesRemainValidAndPrioritized() {
        String explicit64 = "v".repeat(64);
        BudgetMaterial mixed64 = serviceWith(4096, null, explicit64, 8192, 1024, "rev-1")
                .produce(sampleRequest(NullNode.getInstance()));
        assertEquals(explicit64, mixed64.policyVersion());
        assertEquals("clamped_policy_and_catalog", mixed64.inputCapSource());
        assertEquals("provider_catalog", mixed64.outputCapSource());
        assertEquals(explicit64, WorkbenchBudgetMaterialValidator.validateStrict(mixed64.toMetadataJson(mapper)).policyVersion());

        String explicit65 = "v".repeat(65);
        WorkbenchException prod65 = assertThrows(WorkbenchException.class,
                () -> serviceWith(4096, 512, explicit65, 8192, 1024, "rev-1")
                        .produce(sampleRequest(NullNode.getInstance())));
        assertEquals("reader_config_invalid", prod65.reason());

        ObjectNode forged65 = mixed64.toMetadataJson(mapper);
        forged65.put("policyVersion", explicit65);
        recomputeHashes(forged65);
        WorkbenchException val65 = assertThrows(WorkbenchException.class,
                () -> WorkbenchBudgetMaterialValidator.validateStrict(forged65));
        assertEquals("task_params_mismatch", val65.reason());

        for (String shortExplicit : List.of("catalog:custom-v1", "catalog-sha256:x")) {
            BudgetMaterial explicitCaps = serviceWith(4096, 512, shortExplicit, 8192, 1024, "rev-different")
                    .produce(sampleRequest(NullNode.getInstance()));
            assertEquals(shortExplicit, explicitCaps.policyVersion());
            assertEquals(shortExplicit,
                    WorkbenchBudgetMaterialValidator.validateStrict(explicitCaps.toMetadataJson(mapper)).policyVersion());

            BudgetMaterial dualCatalogWithExplicit = serviceWith(null, null, shortExplicit, 8192, 1024, "r".repeat(128))
                    .produce(sampleRequest(NullNode.getInstance()));
            assertEquals(shortExplicit, dualCatalogWithExplicit.policyVersion());
            assertEquals("provider_catalog", dualCatalogWithExplicit.inputCapSource());
            assertEquals("provider_catalog", dualCatalogWithExplicit.outputCapSource());
            assertEquals(shortExplicit,
                    WorkbenchBudgetMaterialValidator.validateStrict(dualCatalogWithExplicit.toMetadataJson(mapper)).policyVersion());
        }
    }

    @Test
    void forgedLongDerivedPolicyVersionsAndMixedSourceDerivedVersionsAreRejected() {
        String rev128 = "x".repeat(128);
        BudgetMaterial validLong = serviceWith(null, null, null, 8192, 1024, rev128)
                .produce(sampleRequest(NullNode.getInstance()));

        ObjectNode forgedWrongHash = validLong.toMetadataJson(mapper);
        forgedWrongHash.put("policyVersion", "catalog-sha256:" + "0".repeat(64));
        recomputeHashes(forgedWrongHash);
        assertEquals("task_params_mismatch",
                assertThrows(WorkbenchException.class,
                        () -> WorkbenchBudgetMaterialValidator.validateStrict(forgedWrongHash)).reason());

        String rev120 = "y".repeat(120);
        BudgetMaterial valid120 = serviceWith(null, null, null, 8192, 1024, rev120)
                .produce(sampleRequest(NullNode.getInstance()));

        ObjectNode forgedHashFor120 = valid120.toMetadataJson(mapper);
        forgedHashFor120.put("policyVersion", "catalog-sha256:" + WorkbenchCrypto.sha(rev120));
        recomputeHashes(forgedHashFor120);
        assertEquals("task_params_mismatch",
                assertThrows(WorkbenchException.class,
                        () -> WorkbenchBudgetMaterialValidator.validateStrict(forgedHashFor120)).reason());

        ObjectNode forgedDifferent120 = valid120.toMetadataJson(mapper);
        forgedDifferent120.put("policyVersion", "catalog:" + "z".repeat(120));
        recomputeHashes(forgedDifferent120);
        assertEquals("task_params_mismatch",
                assertThrows(WorkbenchException.class,
                        () -> WorkbenchBudgetMaterialValidator.validateStrict(forgedDifferent120)).reason());

        ObjectNode forgedHashForNullRev = validLong.toMetadataJson(mapper);
        forgedHashForNullRev.putNull("catalogRevision");
        forgedHashForNullRev.put("policyVersion", "catalog-sha256:" + WorkbenchCrypto.sha("x"));
        recomputeHashes(forgedHashForNullRev);
        assertEquals("task_params_mismatch",
                assertThrows(WorkbenchException.class,
                        () -> WorkbenchBudgetMaterialValidator.validateStrict(forgedHashForNullRev)).reason());

        for (String nonCatalogSource : List.of("explicit_policy", "clamped_policy_and_catalog")) {
            ObjectNode mixedDerivedSha = validLong.toMetadataJson(mapper);
            mixedDerivedSha.put("inputCapSource", nonCatalogSource);
            mixedDerivedSha.put("outputCapSource", "provider_catalog");
            recomputeHashes(mixedDerivedSha);
            assertEquals("task_params_mismatch",
                    assertThrows(WorkbenchException.class,
                            () -> WorkbenchBudgetMaterialValidator.validateStrict(mixedDerivedSha)).reason());

            ObjectNode mixedDerivedInline = valid120.toMetadataJson(mapper);
            mixedDerivedInline.put("inputCapSource", "provider_catalog");
            mixedDerivedInline.put("outputCapSource", nonCatalogSource);
            recomputeHashes(mixedDerivedInline);
            assertEquals("task_params_mismatch",
                    assertThrows(WorkbenchException.class,
                            () -> WorkbenchBudgetMaterialValidator.validateStrict(mixedDerivedInline)).reason());
        }
    }

    @Test
    void same120PrefixDifferentLast8TailKeepsDistinctIdentityAndRejectsCrossBinding() {
        String sharedPrefix = "p".repeat(120);
        String revA = sharedPrefix + "00000001";
        String revB = sharedPrefix + "00000002";

        BudgetMaterial matA = serviceWith(null, null, null, 8192, 1024, revA)
                .produce(sampleRequest(NullNode.getInstance()));
        BudgetMaterial matB = serviceWith(null, null, null, 8192, 1024, revB)
                .produce(sampleRequest(NullNode.getInstance()));

        assertEquals(revA, matA.catalogRevision());
        assertEquals(revB, matB.catalogRevision());
        assertEquals(79, matA.policyVersion().length());
        assertEquals(79, matB.policyVersion().length());
        assertNotEquals(matA.policyVersion(), matB.policyVersion());
        assertNotEquals(matA.semanticBudgetHash(), matB.semanticBudgetHash());
        assertNotEquals(matA.provenanceHash(), matB.provenanceHash());

        WorkbenchBudgetMaterialValidator.validateStrict(matA.toMetadataJson(mapper));
        WorkbenchBudgetMaterialValidator.validateStrict(matB.toMetadataJson(mapper));

        ObjectNode crossBound = matB.toMetadataJson(mapper);
        crossBound.put("policyVersion", matA.policyVersion());
        recomputeHashes(crossBound);
        assertEquals("task_params_mismatch",
                assertThrows(WorkbenchException.class,
                        () -> WorkbenchBudgetMaterialValidator.validateStrict(crossBound)).reason());
    }

    @Test
    void shortHistoricalValidMaterialAndCrossLanguageSemanticHashRemainStable() {
        BudgetMaterial shortCatalog = serviceWith(null, null, null, 8192, 1024, "rev-1")
                .produce(sampleRequest(NullNode.getInstance()));
        assertEquals("catalog:rev-1", shortCatalog.policyVersion());
        assertEquals("rev-1", shortCatalog.catalogRevision());
        assertEquals(EXPECTED_FRAME_SHA256, shortCatalog.fixedFrameDigest());
        ObjectNode shortCatalogJson = shortCatalog.toMetadataJson(mapper);
        assertEquals(24, shortCatalogJson.size());
        VerifiedBudgetMaterial verifiedShort = WorkbenchBudgetMaterialValidator.validateStrict(shortCatalogJson);
        assertEquals(shortCatalog.semanticBudgetHash(), verifiedShort.semanticBudgetHash());
        assertEquals(shortCatalog.provenanceHash(), verifiedShort.provenanceHash());

        BudgetMaterial explicitShort = serviceWith(4096, 512, "wb-budget-v1", 8192, 2048, "rev-1")
                .produce(sampleRequest(IntNode.valueOf(512)));
        assertEquals("wb-budget-v1", explicitShort.policyVersion());
        assertEquals(EXPECTED_FRAME_SHA256, explicitShort.fixedFrameDigest());
        WorkbenchBudgetMaterialValidator.validateStrict(explicitShort.toMetadataJson(mapper));

        ObjectNode historical24 = mapper.createObjectNode();
        historical24.put("schemaVersion", WorkbenchBudgetMaterialService.SCHEMA_VERSION);
        historical24.put("ownerUserId", 42L);
        historical24.put("sessionId", "sess-1");
        historical24.put("runId", "run-1");
        historical24.put("providerId", 7L);
        historical24.put("providerAdapter", "openai");
        historical24.put("model", "gpt-test");
        historical24.put("profileId", "prof-1");
        historical24.put("profileVersion", "3");
        historical24.put("policyVersion", "wb-budget-v1");
        historical24.put("inputCapSource", "clamped_policy_and_catalog");
        historical24.put("outputCapSource", "explicit_policy");
        historical24.put("requestedOutputMode", "explicit");
        historical24.put("estimationMethod", WorkbenchBudgetMaterialService.ESTIMATION_METHOD);
        historical24.put("totalEstimateBudgetTokens", 4096);
        historical24.put("reservedOutputTokens", 512);
        historical24.put("fixedFrameEstimatedTokens", 512);
        historical24.put("effectiveInputEstimateCapacity", 3072);
        historical24.put("fixedFrameDeductedOnce", true);
        historical24.put("fixedFrameDigest", EXPECTED_FRAME_SHA256);
        historical24.put("catalogRevision", "rev-1");
        historical24.put("issuedAtEpochMs", 1_700_000_000_000L);
        recomputeHashes(historical24);

        assertEquals(EXPECTED_SEMANTIC_17_SHA256, historical24.get("semanticBudgetHash").textValue());
        VerifiedBudgetMaterial verifiedHistorical = WorkbenchBudgetMaterialValidator.validateStrict(historical24);
        assertEquals(EXPECTED_SEMANTIC_17_SHA256, verifiedHistorical.semanticBudgetHash());
        assertTrue(verifiedHistorical.provenanceHash().matches("[0-9a-f]{64}"));
    }

    @Test
    void explicitPolicyVersionPredicateIsNullSafeAndKeepsThe64CharacterBoundary() {
        assertEquals(false, WorkbenchBudgetProperties.isValidExplicitPolicyVersion(null));
        assertNull(new WorkbenchBudgetProperties(null, null, null).validatedPolicyVersion());
        for (String invalid : List.of("", "   ", "\t\r\n", "v".repeat(65), "v".repeat(129), "v/1", "版本")) {
            assertEquals(false, WorkbenchBudgetProperties.isValidExplicitPolicyVersion(invalid), invalid);
        }
        for (String valid : List.of("v1", "v".repeat(64), "catalog:custom-v1", "catalog-sha256:x")) {
            assertTrue(WorkbenchBudgetProperties.isValidExplicitPolicyVersion(valid), valid);
        }
    }

    @Test
    void catalogPolicyVersionHelperRejectsBlankAndOver128RevisionsAtItsOwnEntry() {
        assertEquals("catalog-only", WorkbenchBudgetProperties.deriveCatalogPolicyVersion(null));
        for (String invalid : List.of("", " ", "   ", "\t\r\n", "\u2003",
                "r".repeat(129), "中".repeat(129), "r".repeat(256))) {
            WorkbenchException ex = assertThrows(WorkbenchException.class,
                    () -> WorkbenchBudgetProperties.deriveCatalogPolicyVersion(invalid));
            assertEquals("task_params_mismatch", ex.reason());
        }
        String inline120 = "中".repeat(120);
        assertEquals("catalog:" + inline120, WorkbenchBudgetProperties.deriveCatalogPolicyVersion(inline120));
    }

    @Test
    void longUtf8RevisionFixedVectorsBindHelperProducerAndValidatorWithoutSelfHashing() {
        String[] revisions = {"中".repeat(120) + "界", "中".repeat(127) + "界"};
        // Independently fixed SHA-256 vectors over the full UTF-8 bytes (363 and 384 bytes).
        // Expected values must not be computed by WorkbenchCrypto.sha or the helper under test.
        String[] expectedVersions = {
                "catalog-sha256:3263f1bb7b0c9af8c04e3c220e50d61921bd6a938b6770d95f1d6d982653d9b8",
                "catalog-sha256:e674fdd07c22d18cf75b5771c333c99a0a650e8b263786c2a5cfc012e4e3e771"
        };
        int[] expectedLengths = {121, 128};
        for (int i = 0; i < revisions.length; i++) {
            String revision = revisions[i];
            String expectedVersion = expectedVersions[i];
            assertEquals(expectedLengths[i], revision.length());
            assertEquals(expectedVersion, WorkbenchBudgetProperties.deriveCatalogPolicyVersion(revision));

            BudgetMaterial catalogOnly = serviceWith(null, null, null, 8192, 1024, revision)
                    .produce(sampleRequest(NullNode.getInstance()));
            assertEquals(expectedVersion, catalogOnly.policyVersion());
            assertEquals(79, catalogOnly.policyVersion().length());
            assertEquals(revision, catalogOnly.catalogRevision());
            VerifiedBudgetMaterial verified = WorkbenchBudgetMaterialValidator.validateStrict(catalogOnly.toMetadataJson(mapper));
            assertEquals(expectedVersion, verified.policyVersion());
            assertEquals(revision, verified.catalogRevision());

            String explicit64 = "v".repeat(64);
            BudgetMaterial explicit = serviceWith(null, null, explicit64, 8192, 1024, revision)
                    .produce(sampleRequest(NullNode.getInstance()));
            assertEquals(explicit64, explicit.policyVersion());
            assertEquals(revision, explicit.catalogRevision());
            assertEquals("provider_catalog", explicit.inputCapSource());
            assertEquals("provider_catalog", explicit.outputCapSource());
            VerifiedBudgetMaterial verifiedExplicit = WorkbenchBudgetMaterialValidator.validateStrict(explicit.toMetadataJson(mapper));
            assertEquals(explicit64, verifiedExplicit.policyVersion());
            assertEquals(revision, verifiedExplicit.catalogRevision());
        }
    }

    @Test
    void typedCatalogRevisionsNormalizeAtTheProducerAndAreRejectedInStrictMetadata() {
        ObjectNode typedRevisions = mapper.createObjectNode();
        typedRevisions.put("integer", 128);
        typedRevisions.put("longInteger", 128L);
        typedRevisions.put("decimal", 128.5d);
        typedRevisions.put("booleanTrue", true);
        typedRevisions.put("booleanFalse", false);
        typedRevisions.putArray("emptyArray");
        typedRevisions.putArray("array").addObject().put("revision", "rev-1");
        typedRevisions.putObject("emptyObject");
        typedRevisions.putObject("object").put("revision", "rev-1");
        for (String type : List.of("integer", "longInteger", "decimal", "booleanTrue", "booleanFalse",
                "emptyArray", "array", "emptyObject", "object")) {
            JsonNode revision = typedRevisions.get(type);
            BudgetMaterial produced = serviceWithCatalogRevisionNode(revision)
                    .produce(sampleRequest(NullNode.getInstance()));
            assertEquals("catalog-only", produced.policyVersion(), type);
            assertNull(produced.catalogRevision(), type);
            VerifiedBudgetMaterial verified = WorkbenchBudgetMaterialValidator.validateStrict(produced.toMetadataJson(mapper));
            assertEquals("catalog-only", verified.policyVersion(), type);
            assertNull(verified.catalogRevision(), type);

            ObjectNode tampered = produced.toMetadataJson(mapper);
            tampered.set("catalogRevision", revision.deepCopy());
            recomputeHashes(tampered);
            assertEquals("task_params_mismatch",
                    assertThrows(WorkbenchException.class,
                            () -> WorkbenchBudgetMaterialValidator.validateStrict(tampered)).reason(), type);
        }
    }

    @Test
    void strictMetadataRejectsExtraMissingAndSubstitutedKeysAgainstTheExact24FieldSet() {
        BudgetMaterial material = serviceWith(4096, 512, "wb-budget-v1", 8192, 2048, null)
                .produce(sampleRequest(IntNode.valueOf(512)));
        ObjectNode exact24 = material.toMetadataJson(mapper);
        List<String> requiredFields = List.of(
                "schemaVersion", "ownerUserId", "sessionId", "runId", "providerId", "providerAdapter",
                "model", "profileId", "profileVersion", "policyVersion", "inputCapSource", "outputCapSource",
                "requestedOutputMode", "estimationMethod", "totalEstimateBudgetTokens", "reservedOutputTokens",
                "fixedFrameEstimatedTokens", "effectiveInputEstimateCapacity", "fixedFrameDeductedOnce",
                "fixedFrameDigest", "catalogRevision", "issuedAtEpochMs", "semanticBudgetHash", "provenanceHash");
        assertEquals(24, requiredFields.size());
        assertEquals(24, exact24.size());
        assertTrue(exact24.get("catalogRevision").isNull());
        WorkbenchBudgetMaterialValidator.validateStrict(exact24);

        ObjectNode extra = exact24.deepCopy();
        extra.put("unexpectedField", true);
        recomputeHashes(extra);
        assertEquals(25, extra.size());
        assertEquals(exact24.get("semanticBudgetHash"), extra.get("semanticBudgetHash"));
        assertEquals(exact24.get("provenanceHash"), extra.get("provenanceHash"));
        assertEquals("task_params_mismatch",
                assertThrows(WorkbenchException.class,
                        () -> WorkbenchBudgetMaterialValidator.validateStrict(extra)).reason());

        for (String requiredField : requiredFields) {
            assertTrue(exact24.has(requiredField), requiredField);
            ObjectNode missing = exact24.deepCopy();
            missing.remove(requiredField);
            recomputeHashes(missing);
            // Recomputing hashes must not restore a deliberately omitted hash field.
            missing.remove(requiredField);
            assertEquals(23, missing.size(), requiredField);
            assertEquals("task_params_mismatch",
                    assertThrows(WorkbenchException.class,
                            () -> WorkbenchBudgetMaterialValidator.validateStrict(missing)).reason(), requiredField);

            ObjectNode substituted = missing.deepCopy();
            substituted.put("unexpectedField", true);
            assertEquals(24, substituted.size(), requiredField);
            assertEquals("task_params_mismatch",
                    assertThrows(WorkbenchException.class,
                            () -> WorkbenchBudgetMaterialValidator.validateStrict(substituted)).reason(), requiredField);
        }
    }

    private WorkbenchBudgetMaterialService serviceWithCatalogRevisionNode(JsonNode catalogRevision) {
        AgentProviderService.ResolvedProvider resolved = new AgentProviderService.ResolvedProvider(
                7L, "openai", "Test Channel", "https://secret.example.invalid/v1", "gpt-test", "sk-secret-raw-key");
        ObjectNode catalog = mapper.createObjectNode();
        catalog.put("status", "ready");
        catalog.set("revision", catalogRevision.deepCopy());
        catalog.putArray("models").addObject().put("id", "gpt-test")
                .put("maxInputTokens", 8192).put("maxOutputTokens", 1024);
        WorkbenchBudgetProperties props = new WorkbenchBudgetProperties(null, null, null);
        return new WorkbenchBudgetMaterialService(new StubProviderService(mapper, resolved, catalog), props, mapper, fixedClock);
    }
}
