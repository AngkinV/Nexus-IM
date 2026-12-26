package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.agent.AgentProviderService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Real {@link WorkbenchRuntimePorts.RoleResolver} implementation.
 *
 * <ul>
 *   <li>Uses explicit server-owned {@link WorkbenchBuiltinRoleCatalog} identities
 *       ({@code builtin:<phase>:<role>} / {@code builtin-v1}) when a node has no
 *       custom {@code profileId}, keeping wire {@code profileId}/{@code profileVersion}
 *       nullable.</li>
 *   <li>On recovery, loads and validates persisted budget materials first without
 *       requiring a live catalog call; on first issue, produces immutable budget
 *       materials outside DB locks and commits atomically inside
 *       {@link WorkbenchProjectionService#approveResolvedPlan}.</li>
 *   <li>Validates persisted materials strictly through
 *       {@link WorkbenchBudgetMaterialValidator} (24/17/8 keys + recomputed hashes)
 *       and aligns {@code modelSettingsHash} with {@link TaskSemanticMapper#modelSettingsBudgetHash}.</li>
 * </ul>
 */
@Service
public final class WorkbenchRoleResolverService implements WorkbenchRuntimePorts.RoleResolver {
    private static final double DEFAULT_TEMPERATURE = 0.2;

    private final WorkbenchStateRepository db;
    private final WorkbenchResourceGuard guard;
    private final WorkbenchProfileReader profiles;
    private final AgentProviderService providers;
    private final WorkbenchBudgetMaterialService budgetMaterials;
    private final WorkbenchProjectionService projections;
    private final TaskSemanticMapper taskMapper;
    private final WorkbenchRoleRuntimeSigner signer;
    private final WorkbenchCrypto crypto;

    public WorkbenchRoleResolverService(
            WorkbenchStateRepository db,
            WorkbenchResourceGuard guard,
            WorkbenchProfileReader profiles,
            AgentProviderService providers,
            WorkbenchBudgetMaterialService budgetMaterials,
            WorkbenchProjectionService projections,
            TaskSemanticMapper taskMapper,
            WorkbenchRoleRuntimeSigner signer,
            WorkbenchCrypto crypto) {
        this.db = db;
        this.guard = guard;
        this.profiles = profiles;
        this.providers = providers;
        this.budgetMaterials = budgetMaterials;
        this.projections = projections;
        this.taskMapper = taskMapper;
        this.signer = signer;
        this.crypto = crypto;
    }

    @Override
    public WorkbenchRuntimePorts.SignedRoleResponse resolve(
            WorkbenchResourceGuard.Context control,
            ObjectNode request,
            byte[] rawRequest) {
        if (control == null || request == null || rawRequest == null) {
            throw WorkbenchException.fail("bad_plan_node");
        }
        WorkbenchRoleRuntimeSigner.TransportContext transport = signer.requireTransport();
        String phase = WorkbenchJson.text(request.get("planPhase"), 16, "bad_plan_node");
        String catalogVersion = WorkbenchJson.text(request.get("catalogVersion"), 64, "bad_plan_node");
        if (!Set.of("system", "logical").contains(phase)
                || !"wb-logical-v3".equals(request.path("planSchemaVersion").asText())
                || !WorkbenchBuiltinRoleCatalog.CATALOG_VERSION.equals(catalogVersion)) {
            throw WorkbenchException.fail("bad_plan_node");
        }
        String access = "system".equals(phase) ? "role.system-resolve" : "role.logical-resolve";
        guard.recheck(control, access);

        ObjectMapper mapper = db.mapper();
        ObjectNode authority = control.authority();
        ObjectNode configRef = WorkbenchJson.object(authority.get("configRef"), "task_params_mismatch");
        ObjectNode taskRequest = WorkbenchJson.object(authority.get("taskRequest"), "task_params_mismatch");
        ObjectNode options = WorkbenchJson.object(taskRequest.get("options"), "task_params_mismatch");
        String configHash = WorkbenchJson.hash(configRef.get("configHash"), "task_params_mismatch");
        String outputLimitPolicyVersion = WorkbenchJson.text(configRef.get("outputLimitPolicyVersion"), 64, "task_params_mismatch");
        String manifestId = WorkbenchJson.id(authority.get("manifestId"));
        long actor = control.caller().actorUserId();
        String sessionId = control.caller().sessionId();
        String runId = control.caller().runId();
        String attemptId = control.caller().attemptId();
        String traceId = control.caller().traceId();

        Long defaultProviderId = null;
        JsonNode defaultProviderNode = authority.path("workbenchRun").path("bootstrap").get("defaultProviderId");
        if (defaultProviderNode != null && !defaultProviderNode.isNull()) {
            defaultProviderId = WorkbenchJson.integer(defaultProviderNode, 1, Long.MAX_VALUE, "model_bundle_conflict");
        }

        // Recovery-first: read and validate any already-persisted owned budget materials
        // before attempting any live provider catalog lookup.
        Map<String, ObjectNode> persistedBudgets = projections.loadOwnedBudgetMaterials(control, access);

        List<ObjectNode> sortedNodes = new ArrayList<>();
        for (JsonNode n : WorkbenchJson.array(request.get("nodes"), 8, "bad_plan_node")) {
            sortedNodes.add(WorkbenchJson.object(n, "bad_plan_node"));
        }
        sortedNodes.sort(Comparator.comparing(n -> n.path("nodeId").asText()));

        ObjectNode modelSettings = resolvedModelSettings(mapper, options);
        ArrayNode resolvedSemanticBindings = mapper.createArrayNode();
        Map<String, String> verifiedFrameDigestsByNodeId = new LinkedHashMap<>();
        Map<String, ObjectNode> runtimeByNodeId = new LinkedHashMap<>();
        ArrayNode bundleEntries = mapper.createArrayNode();

        for (ObjectNode node : sortedNodes) {
            String nodeId = WorkbenchJson.id(node.get("nodeId"));
            String role = WorkbenchJson.text(node.get("role"), 32, "bad_plan_node");
            if ("system".equals(phase) && (!"planner".equals(role) || !Set.of("planner-0", "planner-repair-1").contains(nodeId))) {
                throw WorkbenchException.fail("bad_plan_node");
            }
            if ("system".equals(phase)) {
                ObjectNode readScope = WorkbenchJson.object(node.get("readScope"), "projection_scope_denied");
                if (!readScope.path("chatIds").isEmpty() || !readScope.path("contactUserIds").isEmpty())
                    throw WorkbenchException.fail("projection_scope_denied");
                for (JsonNode inputRef : WorkbenchJson.array(node.get("inputRefs"), 32, "bad_plan_node"))
                    if (!"user_task".equals(inputRef.path("kind").asText()))
                        throw WorkbenchException.fail("input_scope_denied");
            }
            String taskInputHash = WorkbenchJson.hash(node.get("taskInputHash"), "task_params_mismatch");
            String nodePolicyKind = classifyPolicyKind(phase, role, node);
            boolean factOnly = "fact_only".equals(nodePolicyKind);

            Long profileId = node.path("profileId").isNull()
                    ? null
                    : WorkbenchJson.integer(node.get("profileId"), 1, Long.MAX_VALUE, "bad_role_profile");
            Long expectedProfileVersion = node.path("expectedProfileVersion").isNull()
                    ? null
                    : WorkbenchJson.integer(node.get("expectedProfileVersion"), 1, Long.MAX_VALUE, "bad_role_profile");

            String promptText;
            ArrayNode skillsArray = mapper.createArrayNode();
            Long profileProviderId = null;
            Long resolvedProfileVersion = null;
            String budgetProfileId;
            String budgetProfileVersion;

            if (profileId != null) {
                if ("system".equals(phase)) {
                    throw WorkbenchException.invalid("bad_role_profile");
                }
                WorkbenchProfileReader.OwnedRoleProfile profile = profiles.requireOwnedProfile(
                        actor, profileId, expectedProfileVersion, role);
                promptText = profile.systemPrompt();
                resolvedProfileVersion = profile.version();
                profileProviderId = profile.providerId();
                budgetProfileId = Long.toString(profileId);
                budgetProfileVersion = Long.toString(resolvedProfileVersion);
                for (WorkbenchProfileReader.OwnedSkill skill : profiles.loadOwnedSkills(actor, profile.skillIds())) {
                    ObjectNode s = mapper.createObjectNode();
                    s.put("skillId", skill.skillId());
                    s.put("version", skill.version());
                    s.put("text", skill.text());
                    s.put("textSha256", skill.textSha256());
                    skillsArray.add(s);
                }
            } else {
                if (expectedProfileVersion != null) {
                    throw WorkbenchException.invalid("bad_role_profile");
                }
                WorkbenchBuiltinRoleCatalog.BuiltinRole builtin = WorkbenchBuiltinRoleCatalog.require(catalogVersion, phase, role);
                promptText = builtin.systemPrompt();
                budgetProfileId = builtin.builtinProfileId();
                budgetProfileVersion = builtin.builtinProfileVersion();
            }

            String promptSha256 = WorkbenchCrypto.sha(promptText);
            String skillsHash = CanonicalJsonV3.hash(skillsArray);
            ArrayNode fixedTools = TaskSemanticMapper.toolsForPolicyKind(mapper, nodePolicyKind);
            String toolSchemaHash = CanonicalJsonV3.hash(fixedTools);

            ObjectNode semantic = mapper.createObjectNode();
            semantic.put("nodeId", nodeId);
            semantic.put("role", role);
            semantic.put("taskInputHash", taskInputHash);
            if (profileId == null) {
                semantic.putNull("profileId");
                semantic.putNull("profileVersion");
            } else {
                semantic.put("profileId", profileId);
                semantic.put("profileVersion", resolvedProfileVersion);
            }

            String providerAdapter;
            String model;
            Long resolvedProviderId;
            int actualOutputLimit;
            String modelSettingsHash;

            if (factOnly) {
                if (persistedBudgets.containsKey(nodeId)) {
                    throw WorkbenchException.fail("task_params_mismatch");
                }
                resolvedProviderId = null;
                providerAdapter = "none";
                model = "none";
                actualOutputLimit = 1;
                modelSettingsHash = CanonicalJsonV3.hash(modelSettings);
            } else {
                Long chosenProviderId = profileProviderId != null ? profileProviderId : defaultProviderId;
                AgentProviderService.ResolvedProvider resolvedProvider = resolveOwnedChatProvider(actor, chosenProviderId);
                resolvedProviderId = resolvedProvider.id();
                providerAdapter = resolvedProvider.provider();
                model = resolvedProvider.defaultModel();

                TaskSemanticMapper.FixedFrame fixedFrame = taskMapper.buildFixedFrame(
                        authority, node, configRef, promptText, skillsArray, nodePolicyKind);
                ArrayNode fixedMessages = fixedFrame.messages();
                String expectedFrameDigest = fixedFrame.digest();
                verifiedFrameDigestsByNodeId.put(nodeId, expectedFrameDigest);

                ObjectNode budgetJson;
                WorkbenchBudgetMaterialValidator.VerifiedBudgetMaterial verifiedBudget;
                ObjectNode existing = persistedBudgets.get(nodeId);
                if (existing != null) {
                    // Recovery path: validate persisted material directly without calling live catalog.
                    verifiedBudget = WorkbenchBudgetMaterialValidator.validateForNodeBinding(
                            existing,
                            new WorkbenchBudgetMaterialValidator.ExpectedNodeBinding(
                                    actor, sessionId, runId,
                                    resolvedProviderId, providerAdapter, model,
                                    budgetProfileId, budgetProfileVersion,
                                    null, expectedFrameDigest, null, null));
                    budgetJson = existing.deepCopy();
                } else {
                    WorkbenchBudgetMaterialService.BudgetMaterial produced = budgetMaterials.produce(
                            new WorkbenchBudgetMaterialService.BudgetMaterialRequest(
                                    actor, sessionId, runId,
                                    resolvedProviderId,
                                    budgetProfileId,
                                    budgetProfileVersion,
                                    options.get("maxOutputTokens"),
                                    fixedMessages,
                                    fixedTools));
                    budgetJson = produced.toMetadataJson(mapper);
                    verifiedBudget = WorkbenchBudgetMaterialValidator.validateForNodeBinding(
                            budgetJson,
                            new WorkbenchBudgetMaterialValidator.ExpectedNodeBinding(
                                    actor, sessionId, runId,
                                    resolvedProviderId, providerAdapter, model,
                                    budgetProfileId, budgetProfileVersion,
                                    produced.reservedOutputTokens(), expectedFrameDigest, null, null));
                }

                actualOutputLimit = verifiedBudget.reservedOutputTokens();
                modelSettingsHash = TaskSemanticMapper.modelSettingsBudgetHash(modelSettings, verifiedBudget.semanticBudgetHash());
                semantic.set("budgetMaterial", budgetJson);

                ObjectNode bundleEntry = mapper.createObjectNode();
                bundleEntry.put("nodeId", nodeId);
                bundleEntry.put("providerId", resolvedProviderId);
                bundleEntry.put("provider", providerAdapter);
                if (resolvedProvider.baseUrl() == null) {
                    bundleEntry.putNull("baseUrl");
                } else {
                    bundleEntry.put("baseUrl", resolvedProvider.baseUrl());
                }
                bundleEntry.put("model", model);
                if (resolvedProvider.apiKeyPlain() == null) {
                    bundleEntry.putNull("apiKey");
                } else {
                    bundleEntry.put("apiKey", resolvedProvider.apiKeyPlain());
                }
                bundleEntries.add(bundleEntry);
            }

            if (resolvedProviderId == null) {
                semantic.putNull("providerId");
            } else {
                semantic.put("providerId", resolvedProviderId);
            }
            semantic.put("providerAdapter", providerAdapter);
            semantic.put("model", model);
            semantic.set("modelSettings", modelSettings.deepCopy());
            semantic.put("modelSettingsHash", modelSettingsHash);
            semantic.put("promptSha256", promptSha256);
            semantic.put("skillsHash", skillsHash);
            semantic.put("toolSchemaHash", toolSchemaHash);
            semantic.put("configHash", configHash);
            semantic.put("outputLimitPolicyVersion", outputLimitPolicyVersion);
            semantic.put("nodePolicyKind", nodePolicyKind);
            semantic.put("actualOutputLimit", actualOutputLimit);
            resolvedSemanticBindings.add(semantic);

            ObjectNode runtime = mapper.createObjectNode();
            runtime.put("nodeId", nodeId);
            runtime.put("role", role);
            if (profileId == null) {
                runtime.putNull("profileId");
                runtime.putNull("profileVersion");
            } else {
                runtime.put("profileId", profileId);
                runtime.put("profileVersion", resolvedProfileVersion);
            }
            runtime.put("promptText", promptText);
            runtime.put("promptSha256", promptSha256);
            runtime.set("skills", skillsArray);
            runtime.put("skillsHash", skillsHash);
            if (resolvedProviderId == null) {
                runtime.putNull("providerId");
            } else {
                runtime.put("providerId", resolvedProviderId);
            }
            runtime.put("providerAdapter", providerAdapter);
            runtime.put("model", model);
            runtime.set("modelSettings", modelSettings.deepCopy());
            runtime.put("modelSettingsHash", modelSettingsHash);
            runtime.put("toolSchemaHash", toolSchemaHash);
            runtime.put("configHash", configHash);
            runtime.put("outputLimitPolicyVersion", outputLimitPolicyVersion);
            runtime.put("actualOutputLimit", actualOutputLimit);
            runtime.put("taskInputHash", taskInputHash);
            runtime.put("nodePolicyKind", nodePolicyKind);
            runtime.put("scopeIdentityHash", CanonicalJsonV3.hash(node.get("readScope")));
            runtimeByNodeId.put(nodeId, runtime);
        }

        // Single manifest FOR UPDATE transaction validates and atomically commits (or adopts winner on race).
        ObjectNode approved = projections.approveResolvedPlan(
                control, request, resolvedSemanticBindings,
                new WorkbenchProjectionService.VerifiedFrameBindings(verifiedFrameDigestsByNodeId));
        ArrayNode roleRuntimeEntries = mapper.createArrayNode();
        Map<String, ObjectNode> effectiveByNodeId = new LinkedHashMap<>();
        if (approved.has("effectiveSemantics") && approved.get("effectiveSemantics").isArray()) {
            for (JsonNode eff : approved.get("effectiveSemantics")) {
                effectiveByNodeId.put(eff.path("nodeId").asText(), (ObjectNode) eff);
            }
        }
        for (var entry : runtimeByNodeId.entrySet()) {
            ObjectNode runtime = entry.getValue();
            ObjectNode eff = effectiveByNodeId.get(entry.getKey());
            if (eff != null) {
                runtime.set("modelSettingsHash", eff.get("modelSettingsHash"));
                runtime.set("actualOutputLimit", eff.get("actualOutputLimit"));
            }
            ObjectNode ownedNode = sortedNodes.stream().filter(node -> entry.getKey().equals(node.path("nodeId").asText()))
                    .findFirst().orElseThrow(() -> WorkbenchException.fail("bad_plan_node"));
            ObjectNode fixedTask = taskMapper.fixedNodeTask(authority, ownedNode, configRef);
            runtime.set("fixedTask", fixedTask);
            runtime.set("policyTools", TaskSemanticMapper.toolsForPolicyKind(mapper, runtime.path("nodePolicyKind").asText()));
            if (!"fact_only".equals(runtime.path("nodePolicyKind").asText())) {
                ObjectNode material = WorkbenchJson.object(eff.get("budgetMaterial"), "task_params_mismatch");
                WorkbenchBudgetMaterialValidator.validateStrict(material);
                ObjectNode budgetBinding = mapper.createObjectNode();
                for (String field : List.of("schemaVersion", "providerId", "providerAdapter", "model", "profileId", "profileVersion",
                        "policyVersion", "inputCapSource", "outputCapSource", "requestedOutputMode", "estimationMethod",
                        "totalEstimateBudgetTokens", "reservedOutputTokens", "fixedFrameEstimatedTokens",
                        "effectiveInputEstimateCapacity", "fixedFrameDeductedOnce", "fixedFrameDigest"))
                    budgetBinding.set(field, material.get(field));
                runtime.set("semanticBudgetBinding", budgetBinding);
                TaskSemanticMapper.FixedFrame fixedFrame = taskMapper.buildFixedFrame(authority, ownedNode, configRef,
                        runtime.path("promptText").asText(), (ArrayNode) runtime.get("skills"), runtime.path("nodePolicyKind").asText());
                if (!fixedFrame.digest().equals(material.path("fixedFrameDigest").asText()))
                    throw WorkbenchException.fail("task_params_mismatch");
                runtime.set("fixedMessages", fixedFrame.messages());
                runtime.put("fixedFrameDigest", fixedFrame.digest());
                if ("system".equals(phase)) {
                    ArrayNode messages = fixedFrame.messages().deepCopy();
                    messages.add(mapper.createObjectNode().put("role", "user").put("content",
                            WorkbenchJson.text(authority.get("userInput"), 65536, "task_params_mismatch")));
                    ObjectNode systemInput = mapper.createObjectNode();
                    systemInput.set("messages", messages);
                    systemInput.set("tools", fixedFrame.tools());
                    systemInput.set("max_tokens", runtime.get("actualOutputLimit"));
                    systemInput.putNull("tool_choice");
                    systemInput.set("temperature", runtime.path("modelSettings").get("temperature"));
                    runtime.put("systemModelFingerprint", CanonicalJsonV3.hash(systemInput));
                    runtime.set("systemModelInput", systemInput);
                }
            }
            roleRuntimeEntries.add(runtime);
        }

        long now = db.now();
        long expiresAt = now + 120000L;
        long authorityVersion = authority.path("authorityVersion").asLong();
        String planHash = approved.path("planHash").asText();
        String nodeBindingsHash = approved.path("nodeBindingsHash").asText();
        JsonNode bindings = approved.get("bindings");

        ObjectNode runtimeHashPayload = mapper.createObjectNode();
        runtimeHashPayload.put("actorUserId", actor);
        runtimeHashPayload.put("sessionId", sessionId);
        runtimeHashPayload.put("runId", runId);
        runtimeHashPayload.put("attemptId", attemptId);
        runtimeHashPayload.put("traceId", traceId);
        runtimeHashPayload.put("manifestId", manifestId);
        runtimeHashPayload.put("authorityVersion", authorityVersion);
        runtimeHashPayload.put("parentGrantId", control.parent().grantId());
        runtimeHashPayload.put("planPhase", phase);
        runtimeHashPayload.put("planHash", planHash);
        runtimeHashPayload.put("nodeBindingsHash", nodeBindingsHash);
        runtimeHashPayload.set("bindings", bindings);
        runtimeHashPayload.put("expiresAt", expiresAt);
        String runtimeBindingHash = CanonicalJsonV3.hash(runtimeHashPayload);

        // Strictly 15 keys matching WorkbenchEndpointService#resolveRoleRuntime.
        ObjectNode body = mapper.createObjectNode();
        body.put("version", 2);
        body.put("manifestId", manifestId);
        body.put("runId", runId);
        body.put("attemptId", attemptId);
        body.set("catalogVersion", request.get("catalogVersion"));
        body.set("safeConfig", configRef.deepCopy());
        body.put("planPhase", phase);
        body.set("planSchemaVersion", request.get("planSchemaVersion"));
        body.put("planHash", planHash);
        body.put("nodeBindingsHash", nodeBindingsHash);
        body.put("runtimeBindingHash", runtimeBindingHash);
        body.put("authorityVersion", authorityVersion);
        body.set("bindings", bindings);
        body.put("expiresAt", expiresAt);
        body.set("roleRuntime", roleRuntimeEntries);

        byte[] responseRaw = crypto.responseBytes(body);
        String bundleEncoded = signer.encodeBundle(bundleEntries);
        Map<String, String> headers = signer.signHeaders(
                200,
                transport.path(),
                transport.requestNonce(),
                rawRequest,
                Long.toString(actor),
                traceId,
                responseRaw,
                bundleEncoded);
        return new WorkbenchRuntimePorts.SignedRoleResponse(body, headers, responseRaw);
    }

    @Override
    public ObjectNode semanticInputs(
            WorkbenchResourceGuard.Context caller,
            ObjectNode ownedNode,
            ObjectNode semanticBinding) {
        return verifyNodeInputs(caller, ownedNode, semanticBinding).semanticInputs16();
    }

    @Override
    public WorkbenchRuntimePorts.VerifiedNodeInputs verifyNodeInputs(
            WorkbenchResourceGuard.Context caller,
            ObjectNode ownedNode,
            ObjectNode semanticBinding) {
        if (caller == null || caller.authority() == null || caller.caller() == null
                || ownedNode == null || semanticBinding == null) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        guard.recheck(caller, "manifest.validate");

        String nodeId = WorkbenchJson.id(ownedNode.get("nodeId"));
        String role = WorkbenchJson.text(ownedNode.get("role"), 32, "task_params_mismatch");
        String taskInputHash = WorkbenchJson.hash(ownedNode.get("taskInputHash"), "task_params_mismatch");
        if (!nodeId.equals(semanticBinding.path("nodeId").asText())
                || !taskInputHash.equals(semanticBinding.path("taskInputHash").asText())
                || !role.equals(semanticBinding.path("role").asText())) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        String nodePolicyKind = WorkbenchJson.text(semanticBinding.get("nodePolicyKind"), 16, "task_params_mismatch");
        if (!Set.of("system", "data", "result_only", "fact_only").contains(nodePolicyKind)) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        String phase = "system".equals(nodePolicyKind) ? "system" : "logical";
        if ("system".equals(phase)) {
            if (!"planner".equals(role) || !Set.of("planner-0", "planner-repair-1").contains(nodeId)) {
                throw WorkbenchException.fail("task_params_mismatch");
            }
        } else if ("planner".equals(role)) {
            throw WorkbenchException.fail("task_params_mismatch");
        }

        ObjectMapper mapper = db.mapper();
        ObjectNode authority = caller.authority();
        ObjectNode configRef = WorkbenchJson.object(authority.get("configRef"), "task_params_mismatch");
        long actor = caller.caller().actorUserId();
        String promptText;
        ArrayNode skillsArray = mapper.createArrayNode();
        JsonNode profileIdNode = semanticBinding.get("profileId");
        JsonNode profileVersionNode = semanticBinding.get("profileVersion");
        String budgetProfileId;
        String budgetProfileVersion;

        if (profileIdNode != null && !profileIdNode.isNull()) {
            if ("system".equals(phase) || "planner".equals(role)) {
                throw WorkbenchException.fail("task_params_mismatch");
            }
            long profileId = WorkbenchJson.integer(profileIdNode, 1, Long.MAX_VALUE, "bad_role_profile");
            long expectedVersion = WorkbenchJson.integer(profileVersionNode, 1, Long.MAX_VALUE, "bad_role_profile");
            WorkbenchProfileReader.OwnedRoleProfile profile = profiles.requireOwnedProfile(
                    actor, profileId, expectedVersion, role);
            promptText = profile.systemPrompt();
            budgetProfileId = Long.toString(profileId);
            budgetProfileVersion = Long.toString(expectedVersion);
            for (WorkbenchProfileReader.OwnedSkill skill : profiles.loadOwnedSkills(actor, profile.skillIds())) {
                ObjectNode s = mapper.createObjectNode();
                s.put("skillId", skill.skillId());
                s.put("version", skill.version());
                s.put("text", skill.text());
                s.put("textSha256", skill.textSha256());
                skillsArray.add(s);
            }
        } else {
            if (profileVersionNode != null && !profileVersionNode.isNull()) {
                throw WorkbenchException.fail("task_params_mismatch");
            }
            WorkbenchBuiltinRoleCatalog.BuiltinRole builtin;
            try {
                builtin = WorkbenchBuiltinRoleCatalog.require(
                        WorkbenchBuiltinRoleCatalog.CATALOG_VERSION, phase, role);
            } catch (WorkbenchException ex) {
                throw WorkbenchException.fail("task_params_mismatch");
            }
            promptText = builtin.systemPrompt();
            budgetProfileId = builtin.builtinProfileId();
            budgetProfileVersion = builtin.builtinProfileVersion();
        }

        String promptSha256 = WorkbenchCrypto.sha(promptText);
        String skillsHash = CanonicalJsonV3.hash(skillsArray);
        ArrayNode fixedTools = TaskSemanticMapper.toolsForPolicyKind(mapper, nodePolicyKind);
        String expectedToolSchemaHash = CanonicalJsonV3.hash(fixedTools);
        String semanticToolSchemaHash = WorkbenchJson.hash(semanticBinding.get("toolSchemaHash"), "task_params_mismatch");
        if (!promptSha256.equals(semanticBinding.path("promptSha256").asText())
                || !skillsHash.equals(semanticBinding.path("skillsHash").asText())
                || !expectedToolSchemaHash.equals(semanticToolSchemaHash)) {
            throw WorkbenchException.fail("task_params_mismatch");
        }

        ObjectNode modelSettings = WorkbenchJson.object(semanticBinding.get("modelSettings"), "task_params_mismatch");
        WorkbenchJson.exact(modelSettings, "temperature");
        if (!modelSettings.path("temperature").isNumber()
                || !Double.isFinite(modelSettings.path("temperature").asDouble())
                || modelSettings.path("temperature").asDouble() < 0
                || modelSettings.path("temperature").asDouble() > 2) {
            throw WorkbenchException.fail("task_params_mismatch");
        }

        Map<String, ObjectNode> persistedBudgets = projections.loadOwnedBudgetMaterials(caller, "manifest.validate");
        boolean factOnly = "fact_only".equals(nodePolicyKind);
        ObjectNode verifiedBudgetJson = null;
        WorkbenchBudgetMaterialValidator.VerifiedBudgetMaterial verifiedBudget = null;
        String actualFixedFrameDigest = null;

        if (factOnly) {
            if (semanticBinding.has("budgetMaterial")
                    || persistedBudgets.containsKey(nodeId)
                    || !CanonicalJsonV3.hash(modelSettings).equals(semanticBinding.path("modelSettingsHash").asText())) {
                throw WorkbenchException.fail("task_params_mismatch");
            }
        } else {
            if (!semanticBinding.hasNonNull("budgetMaterial")) {
                throw WorkbenchException.fail("task_params_mismatch");
            }
            ObjectNode manifestBudget = persistedBudgets.get(nodeId);
            if (manifestBudget == null) {
                throw WorkbenchException.fail("task_params_mismatch");
            }
            WorkbenchJson.same(semanticBinding.get("budgetMaterial"), manifestBudget, "task_params_mismatch");
            TaskSemanticMapper.FixedFrame actualFrame = taskMapper.buildFixedFrame(
                    authority, ownedNode, configRef, promptText, skillsArray, nodePolicyKind);
            actualFixedFrameDigest = actualFrame.digest();
            long providerId = WorkbenchJson.integer(semanticBinding.get("providerId"), 1, Long.MAX_VALUE, "task_params_mismatch");
            String adapter = WorkbenchJson.text(semanticBinding.get("providerAdapter"), 64, "task_params_mismatch");
            String model = WorkbenchJson.text(semanticBinding.get("model"), 128, "task_params_mismatch");
            int actualOutput = (int) WorkbenchJson.integer(semanticBinding.get("actualOutputLimit"), 1, WorkbenchBudgetProperties.MAX_FINITE_OUTPUT_TOKENS, "task_params_mismatch");
            String expectedSettingsHash = WorkbenchJson.hash(semanticBinding.get("modelSettingsHash"), "task_params_mismatch");
            verifiedBudget = WorkbenchBudgetMaterialValidator.validateForSemanticBinding(
                    manifestBudget,
                    new WorkbenchBudgetMaterialValidator.ExpectedNodeBinding(
                            actor, caller.caller().sessionId(), caller.caller().runId(),
                            providerId, adapter, model,
                            budgetProfileId, budgetProfileVersion,
                            actualOutput, actualFixedFrameDigest, modelSettings, expectedSettingsHash));
            verifiedBudgetJson = manifestBudget.deepCopy();
        }

        // Strictly within TaskSemanticMapper#systemText allowed 16 keys; no budget wire keys added.
        ObjectNode resolved = mapper.createObjectNode();
        resolved.put("promptText", promptText);
        resolved.set("skills", skillsArray);
        resolved.set("modelSettings", modelSettings.deepCopy());
        resolved.set("modelSettingsHash", semanticBinding.get("modelSettingsHash"));
        resolved.put("toolSchemaHash", expectedToolSchemaHash);
        resolved.set("providerId", semanticBinding.get("providerId"));
        resolved.set("providerAdapter", semanticBinding.get("providerAdapter"));
        resolved.set("model", semanticBinding.get("model"));
        resolved.set("profileVersion", semanticBinding.get("profileVersion"));
        resolved.put("promptSha256", promptSha256);
        resolved.put("skillsHash", skillsHash);
        resolved.set("configHash", semanticBinding.get("configHash"));
        resolved.set("outputLimitPolicyVersion", semanticBinding.get("outputLimitPolicyVersion"));
        resolved.set("actualOutputLimit", semanticBinding.get("actualOutputLimit"));
        resolved.put("nodeId", nodeId);
        resolved.put("taskInputHash", taskInputHash);
        return new WorkbenchRuntimePorts.VerifiedNodeInputs(
                resolved, factOnly, verifiedBudgetJson, verifiedBudget, actualFixedFrameDigest);
    }

    private static ObjectNode resolvedModelSettings(ObjectMapper mapper, ObjectNode options) {
        ObjectNode modelSettings = mapper.createObjectNode();
        JsonNode tempNode = options.get("temperature");
        if (tempNode == null || tempNode.isNull()) {
            modelSettings.put("temperature", DEFAULT_TEMPERATURE);
            return modelSettings;
        }
        if (!tempNode.isNumber() || !Double.isFinite(tempNode.asDouble())
                || tempNode.asDouble() < 0 || tempNode.asDouble() > 2) {
            throw WorkbenchException.fail("task_params_mismatch");
        }
        modelSettings.set("temperature", tempNode.deepCopy());
        return modelSettings;
    }

    private AgentProviderService.ResolvedProvider resolveOwnedChatProvider(long actor, Long providerId) {
        try {
            AgentProviderService.ResolvedProvider resolved = providers.resolveForRequest(actor, providerId)
                    .orElseThrow(() -> WorkbenchException.fail("model_bundle_conflict"));
            if (resolved.id() == null || resolved.provider() == null || resolved.provider().isBlank()
                    || resolved.defaultModel() == null || resolved.defaultModel().isBlank()) {
                throw WorkbenchException.fail("model_bundle_conflict");
            }
            return resolved;
        } catch (WorkbenchException wb) {
            throw wb;
        } catch (AgentException invalid) {
            throw WorkbenchException.fail("model_bundle_conflict");
        }
    }

    private static String classifyPolicyKind(String phase, String role, ObjectNode node) {
        if ("system".equals(phase)) {
            return "system";
        }
        if ("fact".equals(role) && node.path("profileId").isNull()) {
            return "fact_only";
        }
        if ("synth".equals(role)) {
            return "result_only";
        }
        boolean hasCorpus = false;
        for (JsonNode ref : node.path("inputRefs")) {
            if ("corpus".equals(ref.path("kind").asText())) {
                hasCorpus = true;
                break;
            }
        }
        return hasCorpus ? "data" : "result_only";
    }
}
