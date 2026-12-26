package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.service.agent.AgentProviderService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.Set;

/**
 * Produces verified, secret-free workbench budget material from an owned provider
 * binding, optional provider catalog caps, explicit {@link WorkbenchBudgetProperties},
 * accepted output options, and the actual fixed frame.
 *
 * <p>Foundation module only: persistence, {@link WorkbenchRuntimePorts.RoleResolver}
 * integration, and signed 15-key wire assembly belong to a later batch.
 */
@Service
public class WorkbenchBudgetMaterialService {
    public static final String SCHEMA_VERSION = "wb-budget-material-v1";
    public static final String ESTIMATION_METHOD = "compact-json-utf8-plus-envelope-not-actual-usage";
    private static final Set<String> TEXT_PART_TYPES = Set.of("text", "input_text", "output_text");
    private static final Set<String> MULTIMODAL_KEYS = Set.of("images", "audio", "video");

    private final AgentProviderService providerService;
    private final WorkbenchBudgetProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public WorkbenchBudgetMaterialService(
            AgentProviderService providerService,
            WorkbenchBudgetProperties properties,
            ObjectMapper objectMapper) {
        this(providerService, properties, objectMapper, Clock.systemUTC());
    }

    public WorkbenchBudgetMaterialService(
            AgentProviderService providerService,
            WorkbenchBudgetProperties properties,
            ObjectMapper objectMapper,
            Clock clock) {
        this.providerService = providerService;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public record BudgetMaterialRequest(
            long ownerUserId,
            String sessionId,
            String runId,
            Long providerId,
            String profileId,
            String profileVersion,
            JsonNode requestedMaxOutputTokens,
            ArrayNode fixedMessages,
            ArrayNode fixedTools) {
        public BudgetMaterialRequest {
            requestedMaxOutputTokens = requestedMaxOutputTokens == null ? null : requestedMaxOutputTokens.deepCopy();
            fixedMessages = fixedMessages == null ? null : fixedMessages.deepCopy();
            fixedTools = fixedTools == null ? null : fixedTools.deepCopy();
        }
    }

    public record BudgetMaterial(
            String schemaVersion,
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
            boolean fixedFrameDeductedOnce,
            String fixedFrameDigest,
            String semanticBudgetHash,
            String provenanceHash,
            String catalogRevision,
            long issuedAtEpochMs) {

        /**
         * Serializes safe primary metadata only: never emits provider credentials,
         * base URLs, raw prompts/messages, or actual token usage fields.
         */
        public ObjectNode toMetadataJson(ObjectMapper mapper) {
            ObjectNode out = mapper.createObjectNode();
            out.put("schemaVersion", schemaVersion);
            out.put("ownerUserId", ownerUserId);
            out.put("sessionId", sessionId);
            out.put("runId", runId);
            out.put("providerId", providerId);
            out.put("providerAdapter", providerAdapter);
            out.put("model", model);
            out.put("profileId", profileId);
            out.put("profileVersion", profileVersion);
            out.put("policyVersion", policyVersion);
            out.put("inputCapSource", inputCapSource);
            out.put("outputCapSource", outputCapSource);
            out.put("requestedOutputMode", requestedOutputMode);
            out.put("estimationMethod", estimationMethod);
            out.put("totalEstimateBudgetTokens", totalEstimateBudgetTokens);
            out.put("reservedOutputTokens", reservedOutputTokens);
            out.put("fixedFrameEstimatedTokens", fixedFrameEstimatedTokens);
            out.put("effectiveInputEstimateCapacity", effectiveInputEstimateCapacity);
            out.put("fixedFrameDeductedOnce", fixedFrameDeductedOnce);
            out.put("fixedFrameDigest", fixedFrameDigest);
            out.put("semanticBudgetHash", semanticBudgetHash);
            out.put("provenanceHash", provenanceHash);
            if (catalogRevision == null) {
                out.putNull("catalogRevision");
            }
            if (catalogRevision != null) {
                out.put("catalogRevision", catalogRevision);
            }
            out.put("issuedAtEpochMs", issuedAtEpochMs);
            return out;
        }
    }

    private record CatalogCaps(Integer maxInputTokens, Integer maxOutputTokens, String revision) {}

    public BudgetMaterial produce(BudgetMaterialRequest request) {
        if (request == null) throw WorkbenchException.invalid("bad_plan_node");
        properties.validateConfigured();
        validateRequest(request);

        Integer requestedOutput = parseRequestedMaxOutputTokens(request.requestedMaxOutputTokens());
        String requestedOutputMode = requestedOutput == null ? "auto" : "explicit";

        AgentProviderService.ResolvedProvider resolved = providerService
                .resolveForRequest(request.ownerUserId(), request.providerId())
                .orElseThrow(() -> WorkbenchException.unavailable("reader_config_invalid"));
        if (resolved.id() == null || isBlank(resolved.provider()) || isBlank(resolved.defaultModel())) {
            throw WorkbenchException.unavailable("reader_config_invalid");
        }
        long resolvedProviderId = resolved.id();
        String providerAdapter = resolved.provider();
        String model = resolved.defaultModel();

        CatalogCaps catalogCaps = fetchCatalogCaps(request.ownerUserId(), resolvedProviderId, model);

        Integer configuredInput = properties.validatedMaxInputEstimateTokens();
        Integer configuredOutput = properties.validatedMaxOutputTokens();
        Integer totalEstimateBudget = conservativeMin(configuredInput, catalogCaps.maxInputTokens());
        if (totalEstimateBudget == null) {
            throw WorkbenchException.unavailable("reader_config_invalid");
        }
        Integer authoritativeOutputCap = conservativeMin(configuredOutput, catalogCaps.maxOutputTokens());
        if (authoritativeOutputCap == null) {
            throw WorkbenchException.unavailable("reader_config_invalid");
        }

        int reservedOutput = requestedOutput == null
                ? authoritativeOutputCap
                : Math.min(requestedOutput, authoritativeOutputCap);
        if (reservedOutput >= totalEstimateBudget) {
            throw WorkbenchException.unavailable("reader_config_invalid");
        }

        String policyVersion = resolvePolicyVersion(configuredInput, configuredOutput, catalogCaps.revision());
        String inputCapSource = capSource(configuredInput, catalogCaps.maxInputTokens());
        String outputCapSource = capSource(configuredOutput, catalogCaps.maxOutputTokens());

        validateFixedMessages(request.fixedMessages());
        ObjectNode frameNode = objectMapper.createObjectNode();
        frameNode.set("messages", request.fixedMessages());
        frameNode.set("tools", request.fixedTools());
        String fixedFrameDigest = CanonicalJsonV3.hash(frameNode);
        long fixedFrameEstimate = estimateFixedFrameTokens(frameNode, request.fixedMessages().size(), request.fixedTools().size());

        long remainingInputCapacity = (long) totalEstimateBudget - (long) reservedOutput - fixedFrameEstimate;
        if (remainingInputCapacity < 1L) {
            throw WorkbenchException.fail("payload_too_large");
        }
        int fixedFrameEstimatedTokens = Math.toIntExact(fixedFrameEstimate);
        int effectiveInputEstimateCapacity = Math.toIntExact(remainingInputCapacity);

        ObjectNode semanticPayload = objectMapper.createObjectNode();
        semanticPayload.put("schemaVersion", SCHEMA_VERSION);
        semanticPayload.put("providerId", resolvedProviderId);
        semanticPayload.put("providerAdapter", providerAdapter);
        semanticPayload.put("model", model);
        semanticPayload.put("profileId", request.profileId());
        semanticPayload.put("profileVersion", request.profileVersion());
        semanticPayload.put("policyVersion", policyVersion);
        semanticPayload.put("inputCapSource", inputCapSource);
        semanticPayload.put("outputCapSource", outputCapSource);
        semanticPayload.put("requestedOutputMode", requestedOutputMode);
        semanticPayload.put("estimationMethod", ESTIMATION_METHOD);
        semanticPayload.put("totalEstimateBudgetTokens", totalEstimateBudget);
        semanticPayload.put("reservedOutputTokens", reservedOutput);
        semanticPayload.put("fixedFrameEstimatedTokens", fixedFrameEstimatedTokens);
        semanticPayload.put("effectiveInputEstimateCapacity", effectiveInputEstimateCapacity);
        semanticPayload.put("fixedFrameDeductedOnce", true);
        semanticPayload.put("fixedFrameDigest", fixedFrameDigest);
        String semanticBudgetHash = CanonicalJsonV3.hash(semanticPayload);

        ObjectNode provenancePayload = objectMapper.createObjectNode();
        provenancePayload.put("schemaVersion", SCHEMA_VERSION);
        provenancePayload.put("ownerUserId", request.ownerUserId());
        provenancePayload.put("sessionId", request.sessionId());
        provenancePayload.put("runId", request.runId());
        provenancePayload.put("providerId", resolvedProviderId);
        provenancePayload.put("policyVersion", policyVersion);
        if (catalogCaps.revision() == null) {
            provenancePayload.putNull("catalogRevision");
        }
        if (catalogCaps.revision() != null) {
            provenancePayload.put("catalogRevision", catalogCaps.revision());
        }
        provenancePayload.put("semanticBudgetHash", semanticBudgetHash);
        String provenanceHash = CanonicalJsonV3.hash(provenancePayload);

        return new BudgetMaterial(
                SCHEMA_VERSION,
                request.ownerUserId(),
                request.sessionId(),
                request.runId(),
                resolvedProviderId,
                providerAdapter,
                model,
                request.profileId(),
                request.profileVersion(),
                policyVersion,
                inputCapSource,
                outputCapSource,
                requestedOutputMode,
                ESTIMATION_METHOD,
                totalEstimateBudget,
                reservedOutput,
                fixedFrameEstimatedTokens,
                effectiveInputEstimateCapacity,
                true,
                fixedFrameDigest,
                semanticBudgetHash,
                provenanceHash,
                catalogCaps.revision(),
                clock.millis());
    }

    private CatalogCaps fetchCatalogCaps(long ownerUserId, long providerId, String model) {
        ObjectNode catalog;
        try {
            catalog = providerService.catalog(ownerUserId, providerId);
        } catch (AgentException ex) {
            if (ex.getCode() == AgentErrorCode.AGENT_MODEL_50202 || ex.getCode() == AgentErrorCode.AGENT_TIMEOUT_50401) {
                return new CatalogCaps(null, null, null);
            }
            throw ex;
        }
        if (catalog == null) return new CatalogCaps(null, null, null);
        String revision = catalog.path("revision").isTextual() && !catalog.path("revision").textValue().isBlank()
                && catalog.path("revision").textValue().length() <= WorkbenchBudgetProperties.MAX_CATALOG_REVISION_LENGTH
                ? catalog.path("revision").textValue()
                : null;
        if (!"ready".equals(catalog.path("status").asText()) || !catalog.path("models").isArray()) {
            return new CatalogCaps(null, null, revision);
        }
        JsonNode matched = matchCatalogModel(catalog.path("models"), model);
        if (matched == null) return new CatalogCaps(null, null, revision);
        Integer inputCap = strictPositiveBound(matched.get("maxInputTokens"), WorkbenchBudgetProperties.MAX_FINITE_INPUT_TOKENS);
        Integer outputCap = strictPositiveBound(matched.get("maxOutputTokens"), WorkbenchBudgetProperties.MAX_FINITE_OUTPUT_TOKENS);
        return new CatalogCaps(inputCap, outputCap, revision);
    }

    private static JsonNode matchCatalogModel(JsonNode models, String model) {
        String normalizedTarget = stripModelsPrefix(model);
        JsonNode normalizedMatch = null;
        int normalizedHits = 0;
        for (JsonNode entry : models) {
            if (!entry.isObject() || !entry.path("id").isTextual()) continue;
            String id = entry.path("id").textValue();
            if (model.equals(id)) return entry;
            if (normalizedTarget.equals(stripModelsPrefix(id))) {
                normalizedMatch = entry;
                normalizedHits++;
            }
        }
        return normalizedHits == 1 ? normalizedMatch : null;
    }

    private static String stripModelsPrefix(String modelId) {
        return modelId.startsWith("models/") ? modelId.substring("models/".length()) : modelId;
    }

    private static Integer strictPositiveBound(JsonNode node, int upperBound) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) return null;
        int value = node.intValue();
        return value >= 1 && value <= upperBound ? value : null;
    }

    private static Integer parseRequestedMaxOutputTokens(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (value.isTextual() && "auto".equals(value.textValue())) return null;
        if (value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0) {
            return value.intValue();
        }
        throw WorkbenchException.invalid("bad_plan_node");
    }

    private String resolvePolicyVersion(Integer configuredInput, Integer configuredOutput, String catalogRevision) {
        String configuredVersion = properties.validatedPolicyVersion();
        if ((configuredInput != null || configuredOutput != null) && configuredVersion == null) {
            throw WorkbenchException.unavailable("reader_config_invalid");
        }
        if (configuredVersion != null) return configuredVersion;
        return WorkbenchBudgetProperties.deriveCatalogPolicyVersion(catalogRevision);
    }

    private static Integer conservativeMin(Integer a, Integer b) {
        if (a != null && b != null) return Math.min(a, b);
        return a != null ? a : b;
    }

    private static String capSource(Integer configured, Integer catalog) {
        if (configured != null && catalog != null) return "clamped_policy_and_catalog";
        return configured != null ? "explicit_policy" : "provider_catalog";
    }

    private static void validateRequest(BudgetMaterialRequest request) {
        if (request.ownerUserId() < 1) throw WorkbenchException.invalid("bad_plan_node");
        if (isBlank(request.sessionId()) || request.sessionId().length() > 128) throw WorkbenchException.invalid("bad_plan_node");
        if (isBlank(request.runId()) || request.runId().length() > 128) throw WorkbenchException.invalid("bad_plan_node");
        if (isBlank(request.profileId()) || request.profileId().length() > 128) throw WorkbenchException.invalid("bad_plan_node");
        if (isBlank(request.profileVersion()) || request.profileVersion().length() > 64) throw WorkbenchException.invalid("bad_plan_node");
        if (request.fixedMessages() == null || request.fixedTools() == null) throw WorkbenchException.invalid("bad_plan_node");
    }

    private static void validateFixedMessages(ArrayNode fixedMessages) {
        for (JsonNode message : fixedMessages) {
            if (!message.isObject()) throw WorkbenchException.invalid("bad_plan_node");
            for (String key : MULTIMODAL_KEYS) {
                if (message.has(key)) throw WorkbenchException.unavailable("reader_config_invalid");
            }
            JsonNode content = message.get("content");
            if (content == null || !content.isArray()) continue;
            for (JsonNode part : content) {
                if (!part.isObject() || !part.path("type").isTextual()
                        || !TEXT_PART_TYPES.contains(part.path("type").textValue())) {
                    throw WorkbenchException.unavailable("reader_config_invalid");
                }
            }
        }
    }

    private long estimateFixedFrameTokens(ObjectNode frameNode, int messageCount, int toolCount) {
        try {
            byte[] compactUtf8 = objectMapper.writeValueAsBytes(frameNode);
            return (long) compactUtf8.length + 256L + 32L * messageCount + 64L * toolCount;
        } catch (JsonProcessingException ex) {
            throw WorkbenchException.invalid("bad_plan_node");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
