package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.dto.agent.WorkbenchDtos;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.repository.agent.WorkbenchMessageQueryRepository;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.agent.AgentProviderService;
import com.nexus.chat.service.agent.AgentRunService;
import com.nexus.chat.service.agent.facts.AgentMessageReader;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Isolated source-level regression tests exercising real
 * {@link WorkbenchRoleResolverService}, {@link WorkbenchRoleRuntimeSigner},
 * {@link WorkbenchProfileReader}, {@link WorkbenchBuiltinRoleCatalog},
 * {@link WorkbenchBudgetMaterialService}, {@link WorkbenchBudgetMaterialValidator},
 * {@link WorkbenchProjectionService}, {@link TaskSemanticMapper}, and
 * {@link WorkbenchInputSemanticVerifier}.
 * Uses synthetic keys/DB doubles only; not real MySQL, HTTP, or live model verification.
 */
class WorkbenchRoleResolverServiceTest {
    private static final String SYNTHETIC_TOKEN = "synthetic-internal-token-value-for-unit-test";
    private static final String SYNTHETIC_SECRET = "synthetic-signing-secret-value-for-unit-test";
    private static final String REQUEST_PATH = "/internal/agent/workbench/role-runtime/resolve";
    private static final String REQUEST_NONCE = "req_nonce_0123456789abcdef";

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final WorkbenchStateRepository db = mock(WorkbenchStateRepository.class);
    private final WorkbenchResourceGuard guard = mock(WorkbenchResourceGuard.class);
    private final AgentProviderService providers = mock(AgentProviderService.class);
    private final AgentScopeService scopes = mock(AgentScopeService.class);
    private final AgentRunService runs = mock(AgentRunService.class);
    private final WorkbenchMessageQueryRepository facts = mock(WorkbenchMessageQueryRepository.class);
    private final AgentMessageReader messageReader = mock(AgentMessageReader.class);
    private final PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);

    private static final Object NULL_METADATA_MARKER = new Object();

    private final AtomicLong nowMs = new AtomicLong(1_765_500_000_000L);
    private final AtomicReference<ObjectNode> manifestMetadata = new AtomicReference<>();
    private final AtomicReference<Object> rawManifestMetadataOverride = new AtomicReference<>();
    private final Map<String, Map<String, Object>> projectionRows = new LinkedHashMap<>();

    private WorkbenchProfileReader profileReader;
    private WorkbenchCrypto crypto;
    private WorkbenchRoleRuntimeSigner signer;
    private TaskSemanticMapper taskMapper;
    private WorkbenchBudgetProperties budgetProps;
    private WorkbenchBudgetMaterialService budgetService;
    private WorkbenchProjectionService realProjections;
    private WorkbenchRoleResolverService resolver;

    @BeforeEach
    void setup() {
        manifestMetadata.set(mapper.createObjectNode().put("corpusViewId", "cv_test_1"));
        rawManifestMetadataOverride.set(null);
        projectionRows.clear();
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        when(db.mapper()).thenReturn(mapper);
        when(db.now()).thenAnswer(inv -> nowMs.get());
        when(db.encode(any())).thenAnswer(inv -> CanonicalJsonV3.text((JsonNode) inv.getArgument(0)));
        when(db.tree(any())).thenAnswer(inv -> {
            try {
                return WorkbenchJson.object(mapper.readTree((String) inv.getArgument(0)), "not_object");
            } catch (java.io.IOException e) {
                throw WorkbenchException.unavailable("reader_config_invalid");
            }
        });

        // Manifest metadata read & atomic update inside real WorkbenchProjectionService tx (4-arg FOR UPDATE)
        // plus 3-arg read for frozen WorkbenchInputSemanticVerifier.
        when(db.row(contains("FROM agent_workbench_manifest"), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("actor_user_id", inv.getArgument(2));
                    row.put("session_id", inv.getArgument(3));
                    row.put("run_id", inv.getArgument(4));
                    Object override = rawManifestMetadataOverride.get();
                    if (override == NULL_METADATA_MARKER) {
                        row.put("metadata_json", null);
                    } else if (override != null) {
                        row.put("metadata_json", override);
                    } else {
                        row.put("metadata_json", CanonicalJsonV3.text(manifestMetadata.get()));
                    }
                    return row;
                });
        when(db.row(contains("FROM agent_workbench_manifest"), any(), any(), any()))
                .thenAnswer(inv -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    Object override = rawManifestMetadataOverride.get();
                    if (override == NULL_METADATA_MARKER) {
                        row.put("metadata_json", null);
                    } else if (override != null) {
                        row.put("metadata_json", override);
                    } else {
                        row.put("metadata_json", CanonicalJsonV3.text(manifestMetadata.get()));
                    }
                    return row;
                });
        when(db.update(startsWith("UPDATE agent_workbench_manifest SET metadata_json=?"), any(), any()))
                .thenAnswer(inv -> {
                    manifestMetadata.set((ObjectNode) mapper.readTree((String) inv.getArgument(1)));
                    return 1;
                });

        // Fact view & source gate rows for real WorkbenchProjectionService (chatIds = [] in unit fixture).
        when(db.row(contains("FROM agent_workbench_fact_view"), any(), any(), any()))
                .thenAnswer(inv -> Map.of(
                        "view_id", "cv_test_1",
                        "view_version", 1L,
                        "manifest_id", "mf_test_1",
                        "actor_user_id", 7L,
                        "state", "valid",
                        "expires_ms", nowMs.get() + 600_000L));
        when(db.rows(contains("FROM agent_workbench_manifest_chat"), any())).thenReturn(List.of());
        when(db.rows(contains("FROM agent_manifest_chunk_ref"), any())).thenReturn(List.of());
        when(db.rows(contains("FROM agent_fact_chunk_piece_source"), any())).thenReturn(List.of());

        // Projection row lookup & upsert inside real WorkbenchProjectionService tx.
        when(db.row(contains("FROM agent_workbench_node_projection WHERE corpus_view_id=?"), any(), any(), any(), any()))
                .thenAnswer(inv -> projectionRows.get(inv.getArgument(2)));
        when(db.row(contains("SELECT safe_runtime_json FROM agent_workbench_node_projection WHERE projection_id=?"), any()))
                .thenAnswer(inv -> {
                    String pid = inv.getArgument(1);
                    for (Map<String, Object> row : projectionRows.values()) {
                        if (pid.equals(row.get("projection_id"))) return row;
                    }
                    return null;
                });
        when(db.update(startsWith("INSERT INTO agent_workbench_node_projection"), any(Object[].class)))
                .thenAnswer(inv -> {
                    Object[] args = inv.getArguments();
                    // varargs in Mockito: args[0] is sql, args[1..] are params (or single Object[] when invoked directly)
                    Object[] p = args.length == 2 && args[1] instanceof Object[] arr ? arr : java.util.Arrays.copyOfRange(args, 1, args.length);
                    String projectionId = (String) p[0];
                    String nodeId = (String) p[5];
                    Map<String, Object> saved = new LinkedHashMap<>();
                    saved.put("projection_id", projectionId);
                    saved.put("projection_version", p[12]);
                    saved.put("owned_node_json", p[15]);
                    saved.put("safe_runtime_json", p[16]);
                    projectionRows.put(nodeId, saved);
                    return 1;
                });
        when(scopes.validate(anyLong(), anyString(), anyString(), any())).thenAnswer(inv -> inv.getArgument(3));

        profileReader = new WorkbenchProfileReader(jdbc);
        crypto = new WorkbenchCrypto(SYNTHETIC_TOKEN, SYNTHETIC_SECRET, db, txManager);
        signer = new WorkbenchRoleRuntimeSigner(crypto, db);
        taskMapper = new TaskSemanticMapper(db);
        budgetProps = new WorkbenchBudgetProperties(16_000, 1_024, "wb-budget-test-v1");
        budgetService = new WorkbenchBudgetMaterialService(
                providers, budgetProps, mapper, Clock.fixed(Instant.ofEpochMilli(1_765_500_000_000L), ZoneOffset.UTC));
        realProjections = new WorkbenchProjectionService(db, guard, scopes, runs, facts, messageReader, txManager);
        resolver = new WorkbenchRoleResolverService(
                db, guard, profileReader, providers, budgetService, realProjections, taskMapper, signer, crypto);

        when(providers.resolveForRequest(7L, 50L)).thenReturn(Optional.of(
                new AgentProviderService.ResolvedProvider(50L, "openai-compatible", "Default Chat", "https://synthetic.invalid/v1", "gpt-synthetic", "sk-synthetic-default")));
        when(providers.resolveForRequest(7L, 60L)).thenReturn(Optional.of(
                new AgentProviderService.ResolvedProvider(60L, "anthropic", "Profile Chat", "https://synthetic-alt.invalid/v1", "claude-synthetic", "sk-synthetic-profile")));
        when(providers.catalog(eq(7L), anyLong())).thenReturn(mapper.createObjectNode().put("revision", "cat-rev-1"));
    }

    private void stubOwnedProfile(long id, long owner, String role, long version, Long providerId, Object skillIdsJson) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("owner_user_id", owner);
        row.put("name", "Role-" + id);
        row.put("role", role);
        row.put("system_prompt", "Owned prompt for " + role);
        row.put("skill_ids_json", skillIdsJson);
        row.put("provider_id", providerId);
        row.put("enabled", Boolean.TRUE);
        row.put("version", version);
        when(jdbc.queryForList(contains("FROM agent_role_profiles"), eq(id), eq(owner))).thenReturn(List.of(row));
    }

    private void stubPublishedSkill(long skillId, long owner, int revision, String body) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", skillId);
        row.put("revision", revision);
        row.put("package_json", body);
        when(jdbc.queryForList(contains("FROM companion_skills"), eq(skillId), eq(owner))).thenReturn(List.of(row));
    }

    private ScopeDtos.AuthorizedScope emptyChatScope(String sessionId, String runId) {
        ScopeDtos.TimeRange range = new ScopeDtos.TimeRange(
                Instant.parse("2026-12-01T00:00:00Z"),
                Instant.parse("2026-12-02T00:00:00Z"),
                "Asia/Shanghai");
        return new ScopeDtos.AuthorizedScope(
                1, "gr_1", 7L, sessionId, runId, 1L, 1L, 1L, List.of(), List.of(9L), range, "a".repeat(64));
    }

    private WorkbenchResourceGuard.Context controlContext(String runId, String sessionId, Double temperature) {
        ScopeDtos.AuthorizedScope scope = emptyChatScope(sessionId, runId);
        WorkbenchDtos.ActualCaller caller = new WorkbenchDtos.ActualCaller(
                7L, "tr_test_1", sessionId, runId, "att_1", "coordinator", "coordinator-0", scope);

        ObjectNode config = mapper.createObjectNode();
        config.put("configSchemaVersion", "wb-safe-config-v1");
        config.put("taskSchemaVersion", "wb-task-2");
        config.put("promptVersion", "wb-prompt-1");
        config.put("pieceInstructionVersion", "wb-piece-render-v2");
        config.put("outputSchemaVersion", "wb-summary-1");
        config.put("outputLanguage", "auto");
        config.put("visibilityPolicyVersion", "wb-visible-text-v1");
        config.put("outputLimitPolicyVersion", "wb-output-limit-v1");
        config.put("configHash", CanonicalJsonV3.hash(config));

        ObjectNode options = mapper.createObjectNode();
        options.put("visibility", "PRIVATE_ONLY");
        options.put("maxOutputTokens", 512);
        if (temperature == null) {
            options.putNull("temperature");
        } else {
            options.put("temperature", temperature);
        }
        options.put("maxIterations", 6);
        options.put("collaborationEnabled", false);
        options.put("webSearchEnabled", false);

        ObjectNode taskRequest = mapper.createObjectNode();
        taskRequest.put("requestSchemaVersion", "wb-task-request-v1");
        taskRequest.put("operationType", "ASSISTANT_CHAT");
        taskRequest.putArray("goals").add("summary");
        taskRequest.put("historyMode", "day7");
        taskRequest.put("mediaPolicy", "metadata_only");
        taskRequest.set("options", options);

        ObjectNode bootstrap = mapper.createObjectNode().put("defaultProviderId", 50L);
        ObjectNode authority = mapper.createObjectNode();
        authority.put("manifestId", "mf_test_1");
        authority.put("authorityVersion", 1L);
        authority.put("userInput", "Summarize team chat");
        authority.set("acceptedMetaReceipt", mapper.createObjectNode().put("metaReceiptId", "mr_1"));
        authority.set("configRef", config);
        authority.set("taskRequest", taskRequest);
        authority.set("workbenchRun", mapper.createObjectNode()
                .put("environmentId", "env_test_1")
                .put("storageZone", "UTC")
                .put("userTaskSha256", WorkbenchCrypto.sha("Summarize team chat"))
                .set("bootstrap", bootstrap));

        return new WorkbenchResourceGuard.Context(
                "control", caller, scope, authority, mapper.createObjectNode(), mapper.createObjectNode());
    }

    private ObjectNode resolveRequest(String phase, String sessionId, String runId, ObjectNode... nodes) {
        List<ObjectNode> sorted = new ArrayList<>(List.of(nodes));
        sorted.sort(java.util.Comparator.comparing(n -> n.path("nodeId").asText()));
        ArrayNode arr = mapper.createArrayNode();
        ArrayNode scopeBindings = mapper.createArrayNode();
        ScopeDtos.AuthorizedScope scope = emptyChatScope(sessionId, runId);
        for (ObjectNode n : sorted) {
            arr.add(n);
            ObjectNode sb = mapper.createObjectNode();
            sb.put("nodeId", n.path("nodeId").asText());
            sb.set("scope", mapper.valueToTree(scope));
            scopeBindings.add(sb);
        }
        ObjectNode plan = mapper.createObjectNode();
        plan.put("planSchemaVersion", "wb-logical-v3");
        plan.put("planPhase", phase);
        plan.set("nodes", arr);

        ObjectNode req = mapper.createObjectNode();
        req.put("catalogVersion", WorkbenchBuiltinRoleCatalog.CATALOG_VERSION);
        req.put("planPhase", phase);
        req.put("planSchemaVersion", "wb-logical-v3");
        req.put("planHash", CanonicalJsonV3.hash(plan));
        req.set("nodes", arr);
        req.set("scopeBindings", scopeBindings);
        return req;
    }

    private ObjectNode planNode(String nodeId, String role, Long profileId, Long expectedVersion) {
        ObjectNode readScope = mapper.createObjectNode();
        readScope.putArray("chatIds");
        readScope.putArray("contactUserIds").add(9L);
        readScope.put("fromInclusiveMs", 1764547200000L);
        readScope.put("toExclusiveMs", 1764633600000L);
        readScope.put("timeZone", "Asia/Shanghai");
        readScope.put("visibilityPolicyVersion", "wb-visible-text-v1");

        ArrayNode refs = mapper.createArrayNode();
        refs.add(mapper.createObjectNode().put("kind", "user_task").put("taskSha256", WorkbenchCrypto.sha("Summarize team chat")));

        ObjectNode task = mapper.createObjectNode();
        task.put("userTaskSha256", WorkbenchCrypto.sha("Summarize team chat"));
        task.put("goal", "Goal for " + nodeId);
        task.set("inputRefs", refs);
        task.set("readScope", readScope);

        ObjectNode node = mapper.createObjectNode();
        node.put("nodeId", nodeId);
        node.put("role", role);
        node.put("goal", "Goal for " + nodeId);
        node.putArray("parentIds");
        node.set("inputRefs", refs);
        node.put("required", true);
        if (profileId == null) node.putNull("profileId"); else node.put("profileId", profileId);
        if (expectedVersion == null) node.putNull("expectedProfileVersion"); else node.put("expectedProfileVersion", expectedVersion);
        node.put("taskInputHash", CanonicalJsonV3.hash(task));
        node.set("readScope", readScope);
        return node;
    }

    @Test
    void resolvesBuiltinSystemCustomProfileAndFactOnlyThroughRealProjectionAndWb2r() throws Exception {
        stubOwnedProfile(11L, 7L, "summary", 3L, null, "[202, 101]");
        stubPublishedSkill(101L, 7L, 2, "{\"instructions\":\"Skill A\"}");
        stubPublishedSkill(202L, 7L, 1, "{\"instructions\":\"Skill B\"}");

        // 1) System builtin planner node (profileId = null -> builtin:system:planner / builtin-v1).
        ObjectNode plannerNode = planNode("planner-0", "planner", null, null);
        ObjectNode sysReq = resolveRequest("system", "as_wb_01", "run_wb_01", plannerNode);
        WorkbenchRuntimePorts.SignedRoleResponse sysResp;
        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            sysResp = resolver.resolve(controlContext("run_wb_01", "as_wb_01", 0.2), sysReq, CanonicalJsonV3.bytes(sysReq));
        }
        assertTrue(sysResp.body().path("roleRuntime").get(0).path("profileId").isNull());
        ObjectNode plannerBudget = (ObjectNode) manifestMetadata.get().path("budgetMaterials").get("planner-0");
        assertEquals("builtin:system:planner", plannerBudget.path("profileId").asText());
        assertEquals("builtin-v1", plannerBudget.path("profileVersion").asText());
        WorkbenchBudgetMaterialValidator.validateStrict(plannerBudget);

        // 2) Logical mix: builtin default summary-0 + custom profile summary-1 + fact_only fact-0.
        ObjectNode factNode = planNode("fact-0", "fact", null, null);
        ObjectNode builtinSummary = planNode("summary-0", "summary", null, null);
        ObjectNode customSummary = planNode("summary-1", "summary", 11L, 3L);
        ObjectNode req = resolveRequest("logical", "as_wb_01", "run_wb_01", factNode, builtinSummary, customSummary);
        byte[] raw = CanonicalJsonV3.bytes(req);

        WorkbenchRuntimePorts.SignedRoleResponse response;
        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            response = resolver.resolve(controlContext("run_wb_01", "as_wb_01", 0.2), req, raw);
        }

        assertEquals(Set.of(
                "version", "manifestId", "runId", "attemptId", "catalogVersion", "safeConfig",
                "planPhase", "planSchemaVersion", "planHash", "nodeBindingsHash", "runtimeBindingHash",
                "authorityVersion", "bindings", "expiresAt", "roleRuntime"),
                Set.copyOf(iterableKeys(response.body())));
        assertFalse(new String(response.rawBody(), StandardCharsets.UTF_8).contains("sk-synthetic"));

        // X-Model-Bundle contains summary-0 and summary-1 (both inheriting defaultProviderId=50), never fact-0.
        String encodedBundle = response.headers().get(WorkbenchRoleRuntimeSigner.HEADER_MODEL_BUNDLE);
        assertNotNull(encodedBundle);
        assertFalse(encodedBundle.contains("\n"));
        ArrayNode bundle = (ArrayNode) mapper.readTree(Base64.getDecoder().decode(encodedBundle));
        assertEquals(2, bundle.size());
        assertEquals("summary-0", bundle.get(0).path("nodeId").asText());
        assertEquals("summary-1", bundle.get(1).path("nodeId").asText());
        assertEquals(50L, bundle.get(1).path("providerId").asLong());
        assertEquals(Set.of("nodeId", "providerId", "provider", "baseUrl", "model", "apiKey"),
                Set.copyOf(iterableKeys((ObjectNode) bundle.get(0))));

        // WB2R exact canonical byte order and HMAC signature.
        String expectedPayload = signer.canonicalPayload(
                200, REQUEST_PATH, REQUEST_NONCE, raw,
                response.headers().get(WorkbenchRoleRuntimeSigner.HEADER_TIMESTAMP),
                response.headers().get(WorkbenchRoleRuntimeSigner.HEADER_NONCE),
                "7", "tr_test_1", response.rawBody(), encodedBundle);
        assertEquals(crypto.hmac(expectedPayload.getBytes(StandardCharsets.UTF_8)),
                response.headers().get(WorkbenchRoleRuntimeSigner.HEADER_SIGNATURE));

        // Verify persisted fact-0 has no budgetMaterial, builtin summary-0 has builtin:logical:summary.
        ObjectNode savedFact = (ObjectNode) mapper.readTree((String) projectionRows.get("fact-0").get("safe_runtime_json"));
        assertFalse(savedFact.has("budgetMaterial"));
        assertFalse(manifestMetadata.get().path("budgetMaterials").has("fact-0"));

        ObjectNode savedBuiltin = (ObjectNode) mapper.readTree((String) projectionRows.get("summary-0").get("safe_runtime_json"));
        assertEquals("builtin:logical:summary", savedBuiltin.path("budgetMaterial").path("profileId").asText());
        assertTrue(savedBuiltin.path("profileId").isNull());

        ObjectNode savedCustom = (ObjectNode) mapper.readTree((String) projectionRows.get("summary-1").get("safe_runtime_json"));
        ObjectNode resolvedInputs = resolver.semanticInputs(controlContext("run_wb_01", "as_wb_01", 0.2), customSummary, savedCustom);
        assertFalse(resolvedInputs.has("budgetMaterial"));
        assertDoesNotThrow(() -> taskMapper.systemText(resolvedInputs));
    }

    @Test
    void strict24KeyValidatorRejectsMissingExtraMutatedHashAndNonBoolean() throws Exception {
        ObjectNode req = resolveRequest("logical", "as_wb_01", "run_wb_01", planNode("summary-0", "summary", null, null));
        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            resolver.resolve(controlContext("run_wb_01", "as_wb_01", 0.2), req, CanonicalJsonV3.bytes(req));
        }
        ObjectNode valid = (ObjectNode) manifestMetadata.get().path("budgetMaterials").get("summary-0").deepCopy();
        assertEquals(24, iterableKeys(valid).size());
        assertDoesNotThrow(() -> WorkbenchBudgetMaterialValidator.validateStrict(valid));

        ObjectNode missingKey = valid.deepCopy();
        missingKey.remove("catalogRevision");
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> WorkbenchBudgetMaterialValidator.validateStrict(missingKey)).reason());

        ObjectNode extraKey = valid.deepCopy().put("extra", 1);
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> WorkbenchBudgetMaterialValidator.validateStrict(extraKey)).reason());

        ObjectNode mutatedKeepHash = valid.deepCopy().put("effectiveInputEstimateCapacity",
                valid.path("effectiveInputEstimateCapacity").asInt() - 1);
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> WorkbenchBudgetMaterialValidator.validateStrict(mutatedKeepHash)).reason());

        ObjectNode stringBool = valid.deepCopy().put("fixedFrameDeductedOnce", "true");
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> WorkbenchBudgetMaterialValidator.validateStrict(stringBool)).reason());

        ObjectNode intBool = valid.deepCopy().put("fixedFrameDeductedOnce", 1);
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> WorkbenchBudgetMaterialValidator.validateStrict(intBool)).reason());
    }

    @Test
    void recoveryUsesPersistedBudgetWhenCatalogIsDownAndSameTxAdoptsConcurrentWinner() throws Exception {
        stubOwnedProfile(11L, 7L, "summary", 3L, 60L, "[]");
        ObjectNode node = planNode("summary-0", "summary", 11L, 3L);
        ObjectNode req = resolveRequest("logical", "as_wb_01", "run_wb_01", node);
        byte[] raw = CanonicalJsonV3.bytes(req);

        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            resolver.resolve(controlContext("run_wb_01", "as_wb_01", 0.2), req, raw);
        }
        ObjectNode firstBudget = (ObjectNode) manifestMetadata.get().path("budgetMaterials").get("summary-0").deepCopy();

        // Recovery with catalog completely unavailable + later clock: succeeds without live catalog call.
        reset(providers);
        when(providers.resolveForRequest(7L, 60L)).thenReturn(Optional.of(
                new AgentProviderService.ResolvedProvider(60L, "anthropic", "Profile Chat", "https://synthetic-alt.invalid/v1", "claude-synthetic", "sk-synthetic-profile")));
        when(providers.catalog(7L, 60L)).thenThrow(new AgentException(AgentErrorCode.AGENT_MODEL_50202, "catalog down"));
        nowMs.set(1_765_500_099_999L);

        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            resolver.resolve(controlContext("run_wb_01", "as_wb_01", 0.2), req, raw);
        }
        verify(providers, never()).catalog(7L, 60L);
        ObjectNode reloaded = (ObjectNode) manifestMetadata.get().path("budgetMaterials").get("summary-0");
        assertEquals(firstBudget.path("issuedAtEpochMs").asLong(), reloaded.path("issuedAtEpochMs").asLong());
        assertEquals(firstBudget.path("provenanceHash").asText(), reloaded.path("provenanceHash").asText());

        // Same-tx concurrency: true identical-material race (same catalogRevision, caps, frame,
        // semanticBudgetHash, provenanceHash — differing ONLY in issuedAtEpochMs) must adopt the
        // already-committed manifest winner inside FOR UPDATE and preserve original issuedAtEpochMs.
        WorkbenchBudgetMaterialService racingBudgetSvc = new WorkbenchBudgetMaterialService(
                providers, budgetProps, mapper, Clock.fixed(Instant.ofEpochMilli(1_765_500_555_000L), ZoneOffset.UTC));
        ObjectNode savedSemantic = (ObjectNode) mapper.readTree((String) projectionRows.get("summary-0").get("safe_runtime_json"));
        ObjectNode racingSemantic = savedSemantic.deepCopy();
        ArrayNode fixedMessages = mapper.createArrayNode()
                .add(mapper.createObjectNode().put("role", "system").put("content",
                        taskMapper.renderSystemPromptAndSkills("Owned prompt for summary", mapper.createArrayNode())))
                .add(mapper.createObjectNode().put("role", "user").put("content",
                        taskMapper.renderFixedNodeTask(taskMapper.fixedNodeTask(
                                controlContext("run_wb_01", "as_wb_01", 0.2).authority(),
                                node,
                                (ObjectNode) controlContext("run_wb_01", "as_wb_01", 0.2).authority().get("configRef")))));
        ObjectNode racingBudget = racingBudgetSvc.produce(new WorkbenchBudgetMaterialService.BudgetMaterialRequest(
                7L, "as_wb_01", "run_wb_01", 60L, "11", "3",
                mapper.getNodeFactory().numberNode(512), fixedMessages, mapper.createArrayNode())).toMetadataJson(mapper);
        assertNotEquals(firstBudget.path("issuedAtEpochMs").asLong(), racingBudget.path("issuedAtEpochMs").asLong());
        assertEquals(firstBudget.path("semanticBudgetHash").asText(), racingBudget.path("semanticBudgetHash").asText());
        assertEquals(firstBudget.path("provenanceHash").asText(), racingBudget.path("provenanceHash").asText());
        racingSemantic.set("budgetMaterial", racingBudget);
        racingSemantic.put("modelSettingsHash", TaskSemanticMapper.modelSettingsBudgetHash(
                (ObjectNode) racingSemantic.get("modelSettings"), racingBudget.path("semanticBudgetHash").asText()));
        TaskSemanticMapper.FixedFrame expectedSummaryFrame = taskMapper.buildFixedFrame(
                controlContext("run_wb_01", "as_wb_01", 0.2).authority(),
                node,
                (ObjectNode) controlContext("run_wb_01", "as_wb_01", 0.2).authority().get("configRef"),
                "Owned prompt for summary",
                mapper.createArrayNode(),
                "result_only");
        WorkbenchProjectionService.VerifiedFrameBindings summaryFrameBindings =
                new WorkbenchProjectionService.VerifiedFrameBindings(Map.of("summary-0", expectedSummaryFrame.digest()));
        projectionRows.clear(); // simulate second racer before projection row check
        // Missing VerifiedFrameBindings for non-fact node MUST fail closed (never self-sign incoming fixedFrameDigest).
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> realProjections.approveResolvedPlan(
                        controlContext("run_wb_01", "as_wb_01", 0.2), req, mapper.createArrayNode().add(racingSemantic))).reason());
        ObjectNode approved = realProjections.approveResolvedPlan(
                controlContext("run_wb_01", "as_wb_01", 0.2), req, mapper.createArrayNode().add(racingSemantic), summaryFrameBindings);
        ObjectNode winnerInManifest = (ObjectNode) manifestMetadata.get().path("budgetMaterials").get("summary-0");
        assertEquals(firstBudget.path("issuedAtEpochMs").asLong(), winnerInManifest.path("issuedAtEpochMs").asLong());
        assertEquals("cat-rev-1", winnerInManifest.path("catalogRevision").asText());
        assertEquals(firstBudget.path("issuedAtEpochMs").asLong(),
                approved.path("effectiveSemantics").get(0).path("budgetMaterial").path("issuedAtEpochMs").asLong());
        assertEquals(firstBudget.path("provenanceHash").asText(),
                approved.path("effectiveSemantics").get(0).path("budgetMaterial").path("provenanceHash").asText());

        // Catalog revision drift (changes provenanceHash even with same fixedFrameDigest/semanticBudgetHash)
        // must be rejected rather than silently adopted.
        when(providers.catalog(7L, 60L)).thenReturn(mapper.createObjectNode().put("revision", "cat-rev-2"));
        ObjectNode driftedProvenanceBudget = racingBudgetSvc.produce(new WorkbenchBudgetMaterialService.BudgetMaterialRequest(
                7L, "as_wb_01", "run_wb_01", 60L, "11", "3",
                mapper.getNodeFactory().numberNode(512), fixedMessages, mapper.createArrayNode())).toMetadataJson(mapper);
        ObjectNode driftedSemantic = savedSemantic.deepCopy();
        driftedSemantic.set("budgetMaterial", driftedProvenanceBudget);
        projectionRows.clear();
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> realProjections.approveResolvedPlan(
                        controlContext("run_wb_01", "as_wb_01", 0.2), req, mapper.createArrayNode().add(driftedSemantic), summaryFrameBindings)).reason());
        assertEquals("cat-rev-1", manifestMetadata.get().path("budgetMaterials").path("summary-0").path("catalogRevision").asText());
    }

    @Test
    void projectionRejectsCorruptMetadataOmittedBudgetAndFactOnlyWithBudget() throws Exception {
        ObjectNode node = planNode("summary-0", "summary", null, null);
        ObjectNode req = resolveRequest("logical", "as_wb_01", "run_wb_01", node);
        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            resolver.resolve(controlContext("run_wb_01", "as_wb_01", 0.2), req, CanonicalJsonV3.bytes(req));
        }
        ObjectNode savedSemantic = (ObjectNode) mapper.readTree((String) projectionRows.get("summary-0").get("safe_runtime_json"));

        // Non-fact omitting budgetMaterial must fail even with valid frame bindings.
        ObjectNode omitted = savedSemantic.deepCopy();
        omitted.remove("budgetMaterial");
        WorkbenchProjectionService.VerifiedFrameBindings summaryFrame =
                new WorkbenchProjectionService.VerifiedFrameBindings(
                        Map.of("summary-0", savedSemantic.path("budgetMaterial").path("fixedFrameDigest").asText()));
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> realProjections.approveResolvedPlan(
                        controlContext("run_wb_01", "as_wb_01", 0.2), req, mapper.createArrayNode().add(omitted), summaryFrame)).reason());

        // fact_only carrying budgetMaterial must fail.
        ObjectNode factNode = planNode("fact-0", "fact", null, null);
        ObjectNode factReq = resolveRequest("logical", "as_wb_01", "run_wb_01", factNode);
        ObjectNode badFactSem = savedSemantic.deepCopy();
        badFactSem.put("nodeId", "fact-0").put("role", "fact").put("nodePolicyKind", "fact_only")
                .put("taskInputHash", factNode.path("taskInputHash").asText());
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> realProjections.approveResolvedPlan(
                        controlContext("run_wb_01", "as_wb_01", 0.2), factReq, mapper.createArrayNode().add(badFactSem))).reason());

        // Corrupt non-object manifest.metadata_json.budgetMaterials must fail and never be wiped.
        ObjectNode corrupt = manifestMetadata.get().deepCopy();
        corrupt.putArray("budgetMaterials").add("corrupt");
        manifestMetadata.set(corrupt);
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> realProjections.loadOwnedBudgetMaterials(controlContext("run_wb_01", "as_wb_01", 0.2))).reason());
        assertTrue(manifestMetadata.get().get("budgetMaterials").isArray());
    }

    @Test
    void inputVerifierChecksDualStorageActualOutputAndSplitsTaskVsProofErrors() throws Exception {
        stubOwnedProfile(11L, 7L, "summary", 3L, 60L, "[]");
        ObjectNode node = planNode("summary-0", "summary", 11L, 3L);
        ObjectNode req = resolveRequest("logical", "as_wb_01", "run_wb_01", node);
        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            resolver.resolve(controlContext("run_wb_01", "as_wb_01", 0.2), req, CanonicalJsonV3.bytes(req));
        }
        String projectionId = (String) projectionRows.get("summary-0").get("projection_id");
        ObjectNode savedSemantic = (ObjectNode) mapper.readTree((String) projectionRows.get("summary-0").get("safe_runtime_json"));

        SummaryUnitDagOwner units = mock(SummaryUnitDagOwner.class);
        WorkbenchSourceRefs sources = mock(WorkbenchSourceRefs.class);
        SummaryResultMetadataVerifier metaVerifier = mock(SummaryResultMetadataVerifier.class);
        WorkbenchRuntimePorts.StepEvidence stepEvidence = mock(WorkbenchRuntimePorts.StepEvidence.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<WorkbenchRuntimePorts.RoleResolver> roleProvider = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<WorkbenchRuntimePorts.StepEvidence> stepProvider = mock(ObjectProvider.class);
        when(roleProvider.getIfAvailable()).thenReturn(resolver);
        when(stepProvider.getIfAvailable()).thenReturn(stepEvidence);

        WorkbenchInputSemanticVerifier inputVerifier = new WorkbenchInputSemanticVerifier(
                db, guard, units, mock(WorkbenchMessageReader.class), sources, metaVerifier,
                taskMapper, crypto, roleProvider, stepProvider, txManager);

        ScopeDtos.AuthorizedScope scope = emptyChatScope("as_wb_01", "run_wb_01");
        WorkbenchDtos.ActualCaller nodeCaller = new WorkbenchDtos.ActualCaller(
                7L, "tr_test_1", "as_wb_01", "run_wb_01", "att_1", "summary", "summary-0", scope);
        WorkbenchResourceGuard.Context nodeCtx = new WorkbenchResourceGuard.Context(
                "node", nodeCaller, scope,
                controlContext("run_wb_01", "as_wb_01", 0.2).authority(),
                mapper.createObjectNode().put("projectionId", projectionId).put("corpusViewId", "cv_test_1"),
                mapper.createObjectNode());

        String routeHash = "b".repeat(64);
        ObjectNode unit = mapper.createObjectNode();
        unit.put("summaryNodeId", "su_01").put("unitKind", "root").put("unitRole", "logical_terminal")
                .put("unitRouteHash", routeHash).put("corpusViewId", "cv_test_1").put("summaryIdentityHash", "c".repeat(64));
        unit.putArray("rawSourceBindings");
        unit.putArray("parentEdges");
        when(units.resolveUnit(nodeCtx, "su_01", routeHash)).thenReturn(unit);
        when(units.ownedLogical(nodeCtx)).thenReturn(node);
        when(units.parents(nodeCtx, unit)).thenReturn(mapper.createArrayNode());
        when(units.routeBinding(nodeCtx, unit)).thenReturn(mapper.createObjectNode());
        when(sources.union(anyList())).thenReturn(mapper.createArrayNode());
        when(db.row(contains("FROM agent_workbench_lease"), any(), any(), any(), any()))
                .thenReturn(Map.of("lease_id", "ls_1", "holder_id", "h_1"));

        ObjectNode verifyReq = buildVerifyRequest(nodeCtx, node, unit, savedSemantic, routeHash,
                savedSemantic.path("modelSettingsHash").asText(), 512);

        // Normal dual-storage pass + cacheIdentity excludes runId/provenanceHash.
        WorkbenchInputSemanticVerifier.Expanded expanded = inputVerifier.expand(nodeCtx, verifyReq);
        assertFalse(expanded.cacheIdentity().toString().contains("provenanceHash"));
        assertFalse(expanded.cacheIdentity().toString().contains("run_wb_01"));

        // 1) Client proof modelSettingsHash tampered -> input_proof_mismatch.
        ObjectNode badProofReq = buildVerifyRequest(nodeCtx, node, unit, savedSemantic, routeHash, "f".repeat(64), 512);
        assertEquals("input_proof_mismatch", assertThrows(WorkbenchException.class,
                () -> inputVerifier.expand(nodeCtx, badProofReq)).reason());

        // 2) Dual-storage conflict (manifest budgetMaterials differs from safe_runtime_json) -> task_params_mismatch.
        ObjectNode metaConflict = manifestMetadata.get().deepCopy();
        ((ObjectNode) metaConflict.get("budgetMaterials")).remove("summary-0");
        manifestMetadata.set(metaConflict);
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> inputVerifier.expand(nodeCtx, verifyReq)).reason());

        // Restore manifest, then create actualOutputLimit vs reservedOutputTokens mismatch -> task_params_mismatch.
        ObjectNode metaRestored = manifestMetadata.get().deepCopy();
        ((ObjectNode) metaRestored.get("budgetMaterials")).set("summary-0", savedSemantic.get("budgetMaterial").deepCopy());
        manifestMetadata.set(metaRestored);
        ObjectNode badLimitSemantic = savedSemantic.deepCopy().put("actualOutputLimit", 256);
        projectionRows.get("summary-0").put("safe_runtime_json", CanonicalJsonV3.text(badLimitSemantic));
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> inputVerifier.expand(nodeCtx, verifyReq)).reason());
    }

    private ObjectNode buildVerifyRequest(
            WorkbenchResourceGuard.Context ctx,
            ObjectNode node,
            ObjectNode unit,
            ObjectNode semantic,
            String routeHash,
            String proofSettingsHash,
            int actualOutput) {
        TaskSemanticMapper.Mapped mapped = taskMapper.fromOwnedRequestNodeAndUnit(
                ctx.authority(), node, unit, (ObjectNode) ctx.authority().get("configRef"));
        ObjectNode resolved = resolver.semanticInputs(ctx, node, semantic);
        String system = taskMapper.systemText(resolved);
        ObjectNode descriptor = taskMapper.descriptor(unit, mapper.createArrayNode(), mapper.createArrayNode(), actualOutput);
        String instruction = taskMapper.render(mapped, descriptor);
        String systemHash = WorkbenchCrypto.sha(system);
        String instructionHash = WorkbenchCrypto.sha(instruction);

        ObjectNode frame = mapper.createObjectNode();
        frame.put("frameSchemaVersion", "wb-input-frame-v2");
        frame.set("unitKind", unit.get("unitKind"));
        frame.set("unitRole", unit.get("unitRole"));
        frame.set("task", mapped.task());
        frame.put("systemPromptSha256", systemHash);
        frame.put("pieceInstructionSha256", instructionHash);
        frame.putArray("orderedFacts");
        frame.putArray("orderedParentSummaries");
        frame.set("toolSchemaHash", resolved.get("toolSchemaHash"));
        frame.set("modelSettings", semantic.get("modelSettings"));
        frame.put("actualOutputLimit", actualOutput);
        frame.set("effectiveScopeIdentity", node.get("readScope"));
        frame.set("mediaPolicy", mapped.params().get("mediaPolicy"));
        frame.set("language", mapped.params().get("language"));

        ObjectNode goal = mapper.createObjectNode();
        goal.set("goal", node.get("goal"));
        goal.set("params", mapped.params());

        ObjectNode proof = mapper.createObjectNode();
        proof.put("proofSchemaVersion", "wb-input-proof-v3");
        proof.put("unitRouteHash", routeHash);
        proof.put("unitParentBindingsHash", CanonicalJsonV3.hash(mapper.createArrayNode()));
        proof.set("safeTaskParams", mapped.params());
        proof.set("userTaskSha256", mapped.task().get("userTaskSha256"));
        proof.put("goalAndParamsHash", CanonicalJsonV3.hash(goal));
        proof.put("systemPromptSha256", systemHash);
        proof.put("pieceInstructionVersion", "wb-piece-render-v2");
        proof.put("pieceInstructionSha256", instructionHash);
        proof.set("toolSchemaHash", resolved.get("toolSchemaHash"));
        proof.put("modelSettingsHash", proofSettingsHash);
        proof.put("actualOutputLimit", actualOutput);
        proof.putArray("orderedSourceIndexes");
        proof.putArray("orderedParents");
        proof.put("modelInputSemanticHash", CanonicalJsonV3.hash(frame));

        ObjectNode step = mapper.createObjectNode();
        step.put("jobStepSeq", 1).put("stepId", "st_1").put("nodeId", "summary-0")
                .put("entryPhase", "summary_unit").put("inputVersion", routeHash)
                .put("entryAttemptId", "att_1").put("epoch", 1L);

        ObjectNode req = mapper.createObjectNode();
        req.put("verificationPhase", "dispatch").putNull("originalInputVerificationId")
                .put("unitKind", "root").put("summaryNodeId", "su_01").put("unitRouteHash", routeHash)
                .putNull("readerId");
        req.set("stepContext", step);
        req.putArray("sourceMembers");
        req.putArray("parentResultBindings");
        req.set("inputSemanticProof", proof);
        return req;
    }

    @Test
    void foreignDisabledMissingVersionSkillsNullAndTemperatureAndSystemNonPlannerBoundaries() throws Exception {
        when(jdbc.queryForList(contains("FROM agent_role_profiles"), eq(99L), eq(7L))).thenReturn(List.of());
        WorkbenchException missing = assertThrows(WorkbenchException.class,
                () -> profileReader.requireOwnedProfile(7L, 99L, 1L, "summary"));
        assertEquals(AgentErrorCode.AGENT_ROLE_40406, missing.getCode());
        assertEquals("profile_not_found", missing.reason());

        stubOwnedProfile(12L, 7L, "summary", 4L, 60L, "[]");
        WorkbenchException stale = assertThrows(WorkbenchException.class,
                () -> profileReader.requireOwnedProfile(7L, 12L, 3L, "summary"));
        assertEquals(AgentErrorCode.AGENT_ROLE_40905, stale.getCode());
        assertEquals("profile_version_conflict", stale.reason());

        // DDL skill_ids_json is NOT NULL: SQL NULL and malformed JSON must both be rejected; "[]" is valid empty.
        stubOwnedProfile(13L, 7L, "summary", 1L, 60L, null);
        assertEquals("bad_role_profile", assertThrows(WorkbenchException.class,
                () -> profileReader.requireOwnedProfile(7L, 13L, 1L, "summary")).reason());
        stubOwnedProfile(14L, 7L, "summary", 1L, 60L, "{}");
        assertEquals("bad_role_profile", assertThrows(WorkbenchException.class,
                () -> profileReader.requireOwnedProfile(7L, 14L, 1L, "summary")).reason());
        assertTrue(profileReader.requireOwnedProfile(7L, 12L, 4L, "summary").skillIds().isEmpty());

        // Missing temperature uses accepted default 0.2; out-of-range temperature fails closed.
        ObjectNode node = planNode("summary-0", "summary", null, null);
        ObjectNode req = resolveRequest("logical", "as_wb_01", "run_wb_01", node);
        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            WorkbenchRuntimePorts.SignedRoleResponse resp = resolver.resolve(
                    controlContext("run_wb_01", "as_wb_01", null), req, CanonicalJsonV3.bytes(req));
            assertEquals(0.2, resp.body().path("roleRuntime").get(0).path("modelSettings").path("temperature").asDouble());
        }
        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                    () -> resolver.resolve(controlContext("run_wb_01", "as_wb_01", 3.5), req, CanonicalJsonV3.bytes(req))).reason());
        }

        // System phase non-planner node rejected consistently in both resolve and semanticInputs.
        ObjectNode badSysNode = planNode("summary-0", "summary", null, null);
        ObjectNode badSysReq = resolveRequest("system", "as_wb_01", "run_wb_01", badSysNode);
        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            assertEquals("bad_plan_node", assertThrows(WorkbenchException.class,
                    () -> resolver.resolve(controlContext("run_wb_01", "as_wb_01", 0.2), badSysReq, CanonicalJsonV3.bytes(badSysReq))).reason());
        }
        ObjectNode badSysSemantic = mapper.createObjectNode()
                .put("nodeId", "summary-0").put("role", "summary")
                .put("taskInputHash", badSysNode.path("taskInputHash").asText())
                .put("nodePolicyKind", "system");
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> resolver.semanticInputs(controlContext("run_wb_01", "as_wb_01", 0.2), badSysNode, badSysSemantic)).reason());
    }

    @Test
    void missingAuthoritativeBudgetConfigFailsClosedWithoutDefaultFallback() throws Exception {
        WorkbenchBudgetMaterialService unconfigured = new WorkbenchBudgetMaterialService(
                providers, new WorkbenchBudgetProperties(null, null, null), mapper);
        WorkbenchRoleResolverService strictResolver = new WorkbenchRoleResolverService(
                db, guard, profileReader, providers, unconfigured, realProjections, taskMapper, signer, crypto);

        ObjectNode req = resolveRequest("logical", "as_wb_01", "run_wb_unconf", planNode("summary-0", "summary", null, null));
        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            WorkbenchException ex = assertThrows(WorkbenchException.class,
                    () -> strictResolver.resolve(controlContext("run_wb_unconf", "as_wb_01", 0.2), req, CanonicalJsonV3.bytes(req)));
            assertEquals(AgentErrorCode.AGENT_WORKBENCH_50306, ex.getCode());
            assertEquals("reader_config_invalid", ex.reason());
        }
    }

    @Test
    void rejectsMissingTransportContextAndOversizedBundleWithoutEchoingSecrets() {
        ObjectNode req = resolveRequest("logical", "as_wb_01", "run_wb_01", planNode("summary-0", "summary", null, null));
        WorkbenchException noTransport = assertThrows(WorkbenchException.class,
                () -> resolver.resolve(controlContext("run_wb_01", "as_wb_01", 0.2), req, CanonicalJsonV3.bytes(req)));
        assertEquals("internal_identity_mismatch", noTransport.reason());

        ArrayNode huge = mapper.createArrayNode();
        String secretValue = "sk-synthetic-" + "x".repeat(13_000);
        huge.add(mapper.createObjectNode().put("nodeId", "n1").put("apiKey", secretValue));
        WorkbenchException tooLarge = assertThrows(WorkbenchException.class, () -> signer.encodeBundle(huge));
        assertEquals(AgentErrorCode.AGENT_WORKBENCH_41307, tooLarge.getCode());
        assertEquals("role_bundle_too_large", tooLarge.reason());
        assertFalse(tooLarge.getMessage().contains("sk-synthetic"));
    }

    @Test
    void projectionRejectsSameFrameSelfConsistentH1ToH2BudgetDrift() throws Exception {
        stubOwnedProfile(11L, 7L, "summary", 3L, 60L, "[]");
        ObjectNode node = planNode("summary-0", "summary", 11L, 3L);
        ObjectNode req = resolveRequest("logical", "as_wb_01", "run_wb_01", node);
        WorkbenchResourceGuard.Context ctx = controlContext("run_wb_01", "as_wb_01", 0.2);

        // H1 commits legally (total=16000, output=512).
        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            resolver.resolve(ctx, req, CanonicalJsonV3.bytes(req));
        }
        ObjectNode h1Budget = (ObjectNode) manifestMetadata.get().path("budgetMaterials").get("summary-0").deepCopy();
        assertEquals(512, h1Budget.path("reservedOutputTokens").asInt());
        assertEquals(16_000, h1Budget.path("totalEstimateBudgetTokens").asInt());

        // Construct self-consistent H2 with the EXACT SAME fixedFrameDigest but drifted caps (total=32000, output=1024).
        WorkbenchBudgetMaterialService h2Service = new WorkbenchBudgetMaterialService(
                providers,
                new WorkbenchBudgetProperties(32_000, 2_048, "wb-budget-test-v1"),
                mapper,
                Clock.fixed(Instant.ofEpochMilli(1_765_500_000_000L), ZoneOffset.UTC));
        ArrayNode fixedMessages = mapper.createArrayNode()
                .add(mapper.createObjectNode().put("role", "system").put("content",
                        taskMapper.renderSystemPromptAndSkills("Owned prompt for summary", mapper.createArrayNode())))
                .add(mapper.createObjectNode().put("role", "user").put("content",
                        taskMapper.renderFixedNodeTask(taskMapper.fixedNodeTask(
                                ctx.authority(), node, (ObjectNode) ctx.authority().get("configRef")))));
        ObjectNode h2Budget = h2Service.produce(new WorkbenchBudgetMaterialService.BudgetMaterialRequest(
                7L, "as_wb_01", "run_wb_01", 60L, "11", "3",
                mapper.getNodeFactory().numberNode(1_024), fixedMessages, mapper.createArrayNode())).toMetadataJson(mapper);
        assertEquals(h1Budget.path("fixedFrameDigest").asText(), h2Budget.path("fixedFrameDigest").asText());
        assertNotEquals(h1Budget.path("semanticBudgetHash").asText(), h2Budget.path("semanticBudgetHash").asText());
        assertEquals(1_024, h2Budget.path("reservedOutputTokens").asInt());

        ObjectNode h2Semantic = ((ObjectNode) mapper.readTree((String) projectionRows.get("summary-0").get("safe_runtime_json"))).deepCopy();
        h2Semantic.put("actualOutputLimit", 1_024);
        h2Semantic.set("budgetMaterial", h2Budget);
        h2Semantic.put("modelSettingsHash", TaskSemanticMapper.modelSettingsBudgetHash(
                (ObjectNode) h2Semantic.get("modelSettings"), h2Budget.path("semanticBudgetHash").asText()));

        // Even with cleared projection row and valid VerifiedFrameBindings (simulating cross-attempt or racing write),
        // H1 -> self-consistent H2 with the same fixedFrameDigest MUST fail closed.
        TaskSemanticMapper.FixedFrame sameFrame = taskMapper.buildFixedFrame(
                ctx.authority(), node, (ObjectNode) ctx.authority().get("configRef"),
                "Owned prompt for summary", mapper.createArrayNode(), "result_only");
        WorkbenchProjectionService.VerifiedFrameBindings frameBindings =
                new WorkbenchProjectionService.VerifiedFrameBindings(Map.of("summary-0", sameFrame.digest()));
        projectionRows.clear();
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> realProjections.approveResolvedPlan(ctx, req, mapper.createArrayNode().add(h2Semantic), frameBindings)).reason());
        assertEquals(h1Budget, manifestMetadata.get().path("budgetMaterials").get("summary-0"));
    }

    @Test
    void loadOwnedBudgetMaterialsRunsInTxWithGuardRechecksAndRejectsForeignBadKeyNullAndCorrupt() throws Exception {
        WorkbenchResourceGuard.Context ctx = controlContext("run_wb_01", "as_wb_01", 0.2);

        // Legal initial production: metadata object without budgetMaterials returns empty map,
        // inside tx, with guard.recheck called both before and after FOR UPDATE lock.
        reset(guard, txManager);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        assertTrue(realProjections.loadOwnedBudgetMaterials(ctx).isEmpty());
        verify(txManager, times(1)).getTransaction(any());
        verify(guard, times(2)).recheck(ctx, "manifest.validate");
        verify(db, atLeastOnce()).row(
                contains("actor_user_id=? AND session_id=? AND run_id=? FOR UPDATE"),
                eq("mf_test_1"), eq(7L), eq("as_wb_01"), eq("run_wb_01"));

        ArrayNode fixedMessages = mapper.createArrayNode()
                .add(mapper.createObjectNode().put("role", "system").put("content", "sys"))
                .add(mapper.createObjectNode().put("role", "user").put("content", "usr"));

        // Self-consistent cross-run budget injected into manifest metadata MUST be rejected.
        ObjectNode crossRunBudget = budgetService.produce(new WorkbenchBudgetMaterialService.BudgetMaterialRequest(
                7L, "as_wb_01", "run_wb_foreign", 60L, "11", "3",
                mapper.getNodeFactory().numberNode(512), fixedMessages, mapper.createArrayNode())).toMetadataJson(mapper);
        manifestMetadata.get().set("budgetMaterials", mapper.createObjectNode().set("summary-0", crossRunBudget));
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> realProjections.loadOwnedBudgetMaterials(ctx)).reason());

        // Self-consistent cross-session budget injected into manifest metadata MUST be rejected.
        ObjectNode crossSessionBudget = budgetService.produce(new WorkbenchBudgetMaterialService.BudgetMaterialRequest(
                7L, "as_wb_foreign", "run_wb_01", 60L, "11", "3",
                mapper.getNodeFactory().numberNode(512), fixedMessages, mapper.createArrayNode())).toMetadataJson(mapper);
        manifestMetadata.get().set("budgetMaterials", mapper.createObjectNode().set("summary-0", crossSessionBudget));
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> realProjections.loadOwnedBudgetMaterials(ctx)).reason());

        // Self-consistent cross-owner budget injected into manifest metadata MUST be rejected.
        when(providers.resolveForRequest(99L, 60L)).thenReturn(Optional.of(
                new AgentProviderService.ResolvedProvider(60L, "anthropic", "Foreign", "https://synthetic-alt.invalid/v1", "claude-synthetic", "sk-synthetic-foreign")));
        when(providers.catalog(99L, 60L)).thenReturn(mapper.createObjectNode().put("revision", "cat-rev-1"));
        ObjectNode crossOwnerBudget = budgetService.produce(new WorkbenchBudgetMaterialService.BudgetMaterialRequest(
                99L, "as_wb_01", "run_wb_01", 60L, "11", "3",
                mapper.getNodeFactory().numberNode(512), fixedMessages, mapper.createArrayNode())).toMetadataJson(mapper);
        manifestMetadata.get().set("budgetMaterials", mapper.createObjectNode().set("summary-0", crossOwnerBudget));
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> realProjections.loadOwnedBudgetMaterials(ctx)).reason());

        // Illegal nodeKey in budgetMaterials MUST be rejected by WorkbenchJson.id.
        ObjectNode ownBudget = budgetService.produce(new WorkbenchBudgetMaterialService.BudgetMaterialRequest(
                7L, "as_wb_01", "run_wb_01", 60L, "11", "3",
                mapper.getNodeFactory().numberNode(512), fixedMessages, mapper.createArrayNode())).toMetadataJson(mapper);
        manifestMetadata.get().set("budgetMaterials", mapper.createObjectNode().set("bad key!", ownBudget));
        assertEquals("bad_plan_node", assertThrows(WorkbenchException.class,
                () -> realProjections.loadOwnedBudgetMaterials(ctx)).reason());

        // Explicit null budgetMaterials is NOT treated as initial production; MUST reject.
        manifestMetadata.get().putNull("budgetMaterials");
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> realProjections.loadOwnedBudgetMaterials(ctx)).reason());

        // SQL NULL metadata_json MUST fail closed with task_params_mismatch.
        rawManifestMetadataOverride.set(NULL_METADATA_MARKER);
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> realProjections.loadOwnedBudgetMaterials(ctx)).reason());

        // Corrupt JSON and non-object JSON metadata_json MUST fail closed with task_params_mismatch.
        rawManifestMetadataOverride.set("{corrupt-json");
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> realProjections.loadOwnedBudgetMaterials(ctx)).reason());
        rawManifestMetadataOverride.set("[]");
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> realProjections.loadOwnedBudgetMaterials(ctx)).reason());
        rawManifestMetadataOverride.set(null);
    }

    @Test
    void validatorRejectsSingleSidedNullAndEnforcesNonNullSemanticBinding() {
        ArrayNode fixedMessages = mapper.createArrayNode()
                .add(mapper.createObjectNode().put("role", "system").put("content", "sys"))
                .add(mapper.createObjectNode().put("role", "user").put("content", "usr"));
        ObjectNode budget = budgetService.produce(new WorkbenchBudgetMaterialService.BudgetMaterialRequest(
                7L, "as_wb_01", "run_wb_01", 60L, "11", "3",
                mapper.getNodeFactory().numberNode(512), fixedMessages, mapper.createArrayNode())).toMetadataJson(mapper);
        ObjectNode settings = mapper.createObjectNode().put("temperature", 0.2);
        String settingsHash = TaskSemanticMapper.modelSettingsBudgetHash(
                settings, budget.path("semanticBudgetHash").asText());

        // Single-sided null between modelSettings and expectedModelSettingsHash MUST be rejected.
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> WorkbenchBudgetMaterialValidator.validateForNodeBinding(budget,
                        new WorkbenchBudgetMaterialValidator.ExpectedNodeBinding(
                                7L, "as_wb_01", "run_wb_01", 60L, "anthropic", "claude-synthetic",
                                "11", "3", 512, null, settings, null))).reason());
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> WorkbenchBudgetMaterialValidator.validateForNodeBinding(budget,
                        new WorkbenchBudgetMaterialValidator.ExpectedNodeBinding(
                                7L, "as_wb_01", "run_wb_01", 60L, "anthropic", "claude-synthetic",
                                "11", "3", 512, null, null, settingsHash))).reason());

        // Pre-hash node binding allows both-null, whereas validateForSemanticBinding forbids null output/frame/settings/hash.
        String frameDigest = budget.path("fixedFrameDigest").asText();
        assertDoesNotThrow(() -> WorkbenchBudgetMaterialValidator.validateForNodeBinding(budget,
                new WorkbenchBudgetMaterialValidator.ExpectedNodeBinding(
                        7L, "as_wb_01", "run_wb_01", 60L, "anthropic", "claude-synthetic",
                        "11", "3", null, null, null, null)));
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> WorkbenchBudgetMaterialValidator.validateForSemanticBinding(budget,
                        new WorkbenchBudgetMaterialValidator.ExpectedNodeBinding(
                                7L, "as_wb_01", "run_wb_01", 60L, "anthropic", "claude-synthetic",
                                "11", "3", 512, frameDigest, null, null))).reason());
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> WorkbenchBudgetMaterialValidator.validateForSemanticBinding(budget,
                        new WorkbenchBudgetMaterialValidator.ExpectedNodeBinding(
                                7L, "as_wb_01", "run_wb_01", 60L, "anthropic", "claude-synthetic",
                                "11", "3", null, frameDigest, settings, settingsHash))).reason());
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> WorkbenchBudgetMaterialValidator.validateForSemanticBinding(budget,
                        new WorkbenchBudgetMaterialValidator.ExpectedNodeBinding(
                                7L, "as_wb_01", "run_wb_01", 60L, "anthropic", "claude-synthetic",
                                "11", "3", 512, null, settings, settingsHash))).reason());
        WorkbenchBudgetMaterialValidator.VerifiedBudgetMaterial verified =
                WorkbenchBudgetMaterialValidator.validateForSemanticBinding(budget,
                        new WorkbenchBudgetMaterialValidator.ExpectedNodeBinding(
                                7L, "as_wb_01", "run_wb_01", 60L, "anthropic", "claude-synthetic",
                                "11", "3", 512, frameDigest, settings, settingsHash));

        // First-writer equivalence permits issuedAtEpochMs clock skew only; rejects any non-clock drift.
        WorkbenchBudgetMaterialService laterClock = new WorkbenchBudgetMaterialService(
                providers, budgetProps, mapper, Clock.fixed(Instant.ofEpochMilli(1_765_500_999_000L), ZoneOffset.UTC));
        ObjectNode sameOtherClock = laterClock.produce(new WorkbenchBudgetMaterialService.BudgetMaterialRequest(
                7L, "as_wb_01", "run_wb_01", 60L, "11", "3",
                mapper.getNodeFactory().numberNode(512), fixedMessages, mapper.createArrayNode())).toMetadataJson(mapper);
        assertDoesNotThrow(() -> WorkbenchBudgetMaterialValidator.requireEquivalentForFirstWriter(
                verified, WorkbenchBudgetMaterialValidator.validateStrict(sameOtherClock)));

        ObjectNode diffOutput = laterClock.produce(new WorkbenchBudgetMaterialService.BudgetMaterialRequest(
                7L, "as_wb_01", "run_wb_01", 60L, "11", "3",
                mapper.getNodeFactory().numberNode(256), fixedMessages, mapper.createArrayNode())).toMetadataJson(mapper);
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> WorkbenchBudgetMaterialValidator.requireEquivalentForFirstWriter(
                        verified, WorkbenchBudgetMaterialValidator.validateStrict(diffOutput))).reason());
    }

    @Test
    void verifyNodeInputsSupportsBuiltinCustomFactOnlyAndCompat16KeysWhileRejectingPromptSkillsToolsDrift() throws Exception {
        stubPublishedSkill(201L, 7L, 1, "{\"instructions\":\"Skill body v1\"}");
        stubOwnedProfile(11L, 7L, "summary", 3L, 60L, "[201]");

        ObjectNode customNode = planNode("summary-0", "summary", 11L, 3L);
        ObjectNode builtinNode = planNode("review-0", "review", null, null);
        ObjectNode factNode = planNode("fact-0", "fact", null, null);
        ObjectNode req = resolveRequest("logical", "as_wb_01", "run_wb_01", customNode, builtinNode, factNode);
        WorkbenchResourceGuard.Context ctx = controlContext("run_wb_01", "as_wb_01", 0.2);

        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            resolver.resolve(ctx, req, CanonicalJsonV3.bytes(req));
        }

        // 1) Custom node with skill: typed receipt succeeds, 16-key compat method succeeds & feeds systemText.
        ObjectNode customSem = (ObjectNode) mapper.readTree((String) projectionRows.get("summary-0").get("safe_runtime_json"));
        WorkbenchRuntimePorts.VerifiedNodeInputs customVerified = resolver.verifyNodeInputs(ctx, customNode, customSem);
        assertFalse(customVerified.factOnly());
        assertEquals(16, customVerified.semanticInputs16().size());
        assertEquals(customSem.path("budgetMaterial").path("fixedFrameDigest").asText(), customVerified.actualFixedFrameDigest());
        ObjectNode compat16 = resolver.semanticInputs(ctx, customNode, customSem);
        assertEquals(16, compat16.size());
        assertFalse(compat16.has("budgetMaterial"));
        assertTrue(taskMapper.systemText(compat16).contains("Skill body v1"));

        // 2) Builtin logical node: succeeds via explicit CATALOG_VERSION + phase + role.
        ObjectNode builtinSem = (ObjectNode) mapper.readTree((String) projectionRows.get("review-0").get("safe_runtime_json"));
        WorkbenchRuntimePorts.VerifiedNodeInputs builtinVerified = resolver.verifyNodeInputs(ctx, builtinNode, builtinSem);
        assertFalse(builtinVerified.factOnly());
        assertEquals(16, builtinVerified.semanticInputs16().size());
        assertEquals("builtin:logical:review", builtinVerified.verifiedBudgetMaterial().profileId());

        // 3) fact_only node: explicit factOnly=true receipt with null material/digest (never fabricated).
        ObjectNode factSem = (ObjectNode) mapper.readTree((String) projectionRows.get("fact-0").get("safe_runtime_json"));
        WorkbenchRuntimePorts.VerifiedNodeInputs factVerified = resolver.verifyNodeInputs(ctx, factNode, factSem);
        assertTrue(factVerified.factOnly());
        assertNull(factVerified.budgetMaterial());
        assertNull(factVerified.verifiedBudgetMaterial());
        assertNull(factVerified.actualFixedFrameDigest());
        assertEquals(16, resolver.semanticInputs(ctx, factNode, factSem).size());

        // 4) Prompt changed while persisted fixedFrameDigest stays old (even if promptSha256 is forged to match) -> MUST reject.
        Map<String, Object> mutatedPromptProfile = new LinkedHashMap<>();
        mutatedPromptProfile.put("id", 11L);
        mutatedPromptProfile.put("owner_user_id", 7L);
        mutatedPromptProfile.put("name", "Role-11");
        mutatedPromptProfile.put("role", "summary");
        mutatedPromptProfile.put("system_prompt", "Mutated prompt for summary");
        mutatedPromptProfile.put("skill_ids_json", "[201]");
        mutatedPromptProfile.put("provider_id", 60L);
        mutatedPromptProfile.put("enabled", Boolean.TRUE);
        mutatedPromptProfile.put("version", 3L);
        when(jdbc.queryForList(contains("FROM agent_role_profiles"), eq(11L), eq(7L))).thenReturn(List.of(mutatedPromptProfile));
        ObjectNode forgedPromptSem = customSem.deepCopy().put("promptSha256", WorkbenchCrypto.sha("Mutated prompt for summary"));
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> resolver.verifyNodeInputs(ctx, customNode, forgedPromptSem)).reason());
        stubOwnedProfile(11L, 7L, "summary", 3L, 60L, "[201]");

        // 5) Skills changed while persisted fixedFrameDigest stays old (even if skillsHash is forged) -> MUST reject.
        String mutatedSkillBody = "{\"instructions\":\"Mutated skill body v1\"}";
        stubPublishedSkill(201L, 7L, 1, mutatedSkillBody);
        ArrayNode mutatedSkills = mapper.createArrayNode().add(mapper.createObjectNode()
                .put("skillId", "sk_201").put("version", 1L)
                .put("text", mutatedSkillBody)
                .put("textSha256", WorkbenchCrypto.sha(mutatedSkillBody)));
        ObjectNode forgedSkillsSem = customSem.deepCopy().put("skillsHash", CanonicalJsonV3.hash(mutatedSkills));
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> resolver.verifyNodeInputs(ctx, customNode, forgedSkillsSem)).reason());
        stubPublishedSkill(201L, 7L, 1, "{\"instructions\":\"Skill body v1\"}");

        // 6) Tool schema hash tampered OR nodePolicyKind flipped (changing tools from [] to 3 workbench_mcp_read while digest stays old) -> MUST reject.
        ObjectNode tamperedToolHashSem = customSem.deepCopy().put("toolSchemaHash", "a".repeat(64));
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> resolver.verifyNodeInputs(ctx, customNode, tamperedToolHashSem)).reason());
        String dataToolsHash = CanonicalJsonV3.hash(TaskSemanticMapper.toolsForPolicyKind(mapper, "data"));
        ObjectNode flippedPolicySem = customSem.deepCopy()
                .put("nodePolicyKind", "data")
                .put("toolSchemaHash", dataToolsHash);
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> resolver.verifyNodeInputs(ctx, customNode, flippedPolicySem)).reason());
    }

    @Test
    void inputVerifierRejectsMissingOrTamperedTypedReceiptAndDefaultRoleResolverFailsClosed() throws Exception {
        stubOwnedProfile(11L, 7L, "summary", 3L, 60L, "[]");
        ObjectNode node = planNode("summary-0", "summary", 11L, 3L);
        ObjectNode req = resolveRequest("logical", "as_wb_01", "run_wb_01", node);
        try (var ignored = signer.bindTransport(REQUEST_PATH, REQUEST_NONCE)) {
            resolver.resolve(controlContext("run_wb_01", "as_wb_01", 0.2), req, CanonicalJsonV3.bytes(req));
        }
        String projectionId = (String) projectionRows.get("summary-0").get("projection_id");
        ObjectNode savedSemantic = (ObjectNode) mapper.readTree((String) projectionRows.get("summary-0").get("safe_runtime_json"));

        // Default RoleResolver#verifyNodeInputs fails closed (never fabricates null/echo).
        WorkbenchRuntimePorts.RoleResolver legacyOnlyStub = new WorkbenchRuntimePorts.RoleResolver() {
            @Override public WorkbenchRuntimePorts.SignedRoleResponse resolve(WorkbenchResourceGuard.Context c, ObjectNode r, byte[] raw) { return null; }
            @Override public ObjectNode semanticInputs(WorkbenchResourceGuard.Context c, ObjectNode n, ObjectNode s) { return mapper.createObjectNode(); }
        };
        assertEquals("caller_not_ready", assertThrows(WorkbenchException.class,
                () -> legacyOnlyStub.verifyNodeInputs(controlContext("run_wb_01", "as_wb_01", 0.2), node, savedSemantic)).reason());

        // VerifiedNodeInputs record invariants: reject factOnly with material and non-fact with missing/mismatched frame digest.
        WorkbenchRuntimePorts.VerifiedNodeInputs legitReceipt = resolver.verifyNodeInputs(
                controlContext("run_wb_01", "as_wb_01", 0.2), node, savedSemantic);
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> new WorkbenchRuntimePorts.VerifiedNodeInputs(
                        legitReceipt.semanticInputs16(), true, legitReceipt.budgetMaterial(),
                        legitReceipt.verifiedBudgetMaterial(), legitReceipt.actualFixedFrameDigest())).reason());
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> new WorkbenchRuntimePorts.VerifiedNodeInputs(
                        legitReceipt.semanticInputs16(), false, null,
                        legitReceipt.verifiedBudgetMaterial(), legitReceipt.actualFixedFrameDigest())).reason());
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> new WorkbenchRuntimePorts.VerifiedNodeInputs(
                        legitReceipt.semanticInputs16(), false, legitReceipt.budgetMaterial(),
                        legitReceipt.verifiedBudgetMaterial(), "0".repeat(64))).reason());

        // Wire WorkbenchInputSemanticVerifier with controllable RoleResolver to prove V rejects null, factOnly, and tampered receipt material.
        SummaryUnitDagOwner units = mock(SummaryUnitDagOwner.class);
        WorkbenchSourceRefs sources = mock(WorkbenchSourceRefs.class);
        SummaryResultMetadataVerifier metaVerifier = mock(SummaryResultMetadataVerifier.class);
        WorkbenchRuntimePorts.StepEvidence stepEvidence = mock(WorkbenchRuntimePorts.StepEvidence.class);
        WorkbenchRuntimePorts.RoleResolver mockRole = mock(WorkbenchRuntimePorts.RoleResolver.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<WorkbenchRuntimePorts.RoleResolver> roleProvider = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<WorkbenchRuntimePorts.StepEvidence> stepProvider = mock(ObjectProvider.class);
        when(roleProvider.getIfAvailable()).thenReturn(mockRole);
        when(stepProvider.getIfAvailable()).thenReturn(stepEvidence);

        WorkbenchInputSemanticVerifier inputVerifier = new WorkbenchInputSemanticVerifier(
                db, guard, units, mock(WorkbenchMessageReader.class), sources, metaVerifier,
                taskMapper, crypto, roleProvider, stepProvider, txManager);

        ScopeDtos.AuthorizedScope scope = emptyChatScope("as_wb_01", "run_wb_01");
        WorkbenchDtos.ActualCaller nodeCaller = new WorkbenchDtos.ActualCaller(
                7L, "tr_test_1", "as_wb_01", "run_wb_01", "att_1", "summary", "summary-0", scope);
        WorkbenchResourceGuard.Context nodeCtx = new WorkbenchResourceGuard.Context(
                "node", nodeCaller, scope,
                controlContext("run_wb_01", "as_wb_01", 0.2).authority(),
                mapper.createObjectNode().put("projectionId", projectionId).put("corpusViewId", "cv_test_1"),
                mapper.createObjectNode());

        String routeHash = "b".repeat(64);
        ObjectNode unit = mapper.createObjectNode()
                .put("unitKind", "chat_summary")
                .put("unitRole", "summary")
                .put("outputSchemaVersion", "wb-summary-v1");
        unit.putArray("rawSourceBindings");
        unit.putArray("parentEdges");
        when(units.resolveUnit(nodeCtx, "su_01", routeHash)).thenReturn(unit);
        when(units.ownedLogical(nodeCtx)).thenReturn(node);
        when(units.parents(nodeCtx, unit)).thenReturn(mapper.createArrayNode());
        when(units.routeBinding(nodeCtx, unit)).thenReturn(mapper.createObjectNode());
        when(sources.union(anyList())).thenReturn(mapper.createArrayNode());
        when(db.row(contains("FROM agent_workbench_lease"), any(), any(), any(), any()))
                .thenReturn(Map.of("lease_id", "ls_1", "holder_id", "h_1"));

        ObjectNode verifyReq = buildVerifyRequest(nodeCtx, node, unit, savedSemantic, routeHash,
                savedSemantic.path("modelSettingsHash").asText(), 512);

        // Null receipt -> task_params_mismatch.
        when(mockRole.verifyNodeInputs(nodeCtx, node, savedSemantic)).thenReturn(null);
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> inputVerifier.expand(nodeCtx, verifyReq)).reason());

        // factOnly receipt entering model verifier -> task_params_mismatch.
        when(mockRole.verifyNodeInputs(nodeCtx, node, savedSemantic)).thenReturn(
                new WorkbenchRuntimePorts.VerifiedNodeInputs(legitReceipt.semanticInputs16(), true, null, null, null));
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> inputVerifier.expand(nodeCtx, verifyReq)).reason());

        // Tampered receipt budgetMaterial (different issuedAtEpochMs / different object) -> task_params_mismatch.
        ObjectNode tamperedReceiptBudget = legitReceipt.budgetMaterial().put("issuedAtEpochMs", 1_765_500_888_000L);
        when(mockRole.verifyNodeInputs(nodeCtx, node, savedSemantic)).thenReturn(
                new WorkbenchRuntimePorts.VerifiedNodeInputs(
                        legitReceipt.semanticInputs16(), false, tamperedReceiptBudget,
                        WorkbenchBudgetMaterialValidator.validateStrict(tamperedReceiptBudget),
                        legitReceipt.actualFixedFrameDigest()));
        assertEquals("task_params_mismatch", assertThrows(WorkbenchException.class,
                () -> inputVerifier.expand(nodeCtx, verifyReq)).reason());
    }

    private static List<String> iterableKeys(ObjectNode node) {
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }
}
