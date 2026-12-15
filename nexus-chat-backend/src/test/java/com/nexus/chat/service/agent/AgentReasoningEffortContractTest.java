package com.nexus.chat.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.dto.agent.AgentEnums;
import com.nexus.chat.dto.agent.AgentProviderDtos;
import com.nexus.chat.model.ModelCredential;
import com.nexus.chat.model.agent.AgentRunRecord;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.agent.AgentRunRecordRepository;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;

import static org.mockito.Mockito.*;

import static org.junit.jupiter.api.Assertions.*;

/** Source-only synthetic regressions; no Spring/App/Store/DB/provider execution. */
class AgentReasoningEffortContractTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void absentAndNullKeepAutomaticReasoning() throws Exception {
        assertNull(json.readValue("{}", AgentSessionAndChatDtos.Options.class).getReasoningEffort());
        assertNull(json.readValue("{\"reasoningEffort\":null}", AgentSessionAndChatDtos.Options.class).getReasoningEffort());
    }

    @Test
    void requestEnumsRemainExactIncludingMaxAndXhigh() throws Exception {
        for (String effort : new String[]{"none", "minimal", "low", "medium", "high", "xhigh", "max"}) {
            var options = json.readValue("{\"reasoningEffort\":\"" + effort + "\"}", AgentSessionAndChatDtos.Options.class);
            assertEquals(effort, options.getReasoningEffort());
        }
    }

    @Test
    void invalidJsonEnumsAndTypesAreRejected() {
        for (String value : new String[]{"\"\"", "\"HIGH\"", "\"auto\"", "\"maximum\"", "\" high \"", "1", "true", "[]", "{}"}) {
            assertThrows(Exception.class, () -> json.readValue("{\"reasoningEffort\":" + value + "}", AgentSessionAndChatDtos.Options.class));
        }
    }

    @Test
    void programmaticInvalidEffortCannotBypassJsonValidation() {
        var options = new AgentSessionAndChatDtos.Options();
        assertThrows(IllegalArgumentException.class, () -> options.setReasoningEffort("maximum"));
        options.setReasoningEffort("max");
        assertEquals("max", options.getReasoningEffort());
        options.setReasoningEffort(null);
        assertNull(options.getReasoningEffort());
    }

    @Test
    void legacyThinkingConflictsAreRejectedInEitherJsonOrder() {
        for (String payload : new String[]{
                "{\"thinking\":false,\"reasoningEffort\":\"high\"}",
                "{\"reasoningEffort\":\"high\",\"thinking\":false}",
                "{\"thinking\":true,\"reasoningEffort\":\"none\"}",
                "{\"reasoningEffort\":\"none\",\"thinking\":true}"}) {
            assertThrows(Exception.class, () -> json.readValue(payload, AgentSessionAndChatDtos.Options.class));
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> gatewayOptions(AgentSessionAndChatDtos.SessionChatRequest request) throws Exception {
        AgentGatewayService gateway = mock(AgentGatewayService.class, CALLS_REAL_METHODS);
        Method build = AgentGatewayService.class.getDeclaredMethod("buildInvokeBody",
                Long.class, String.class, String.class, String.class, AgentSessionAndChatDtos.SessionChatRequest.class);
        build.setAccessible(true);
        Map<String, Object> body = (Map<String, Object>) build.invoke(gateway, 17L, "synthetic", "trace", "session", request);
        return (Map<String, Object>) body.get("options");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> runOptions(AgentSessionAndChatDtos.SessionChatRequest request) throws Exception {
        AgentRunService runs = mock(AgentRunService.class, CALLS_REAL_METHODS);
        Method options = AgentRunService.class.getDeclaredMethod("optionsOf", AgentSessionAndChatDtos.SessionChatRequest.class);
        options.setAccessible(true);
        return (Map<String, Object>) options.invoke(runs, request);
    }

    private AgentSessionAndChatDtos.SessionChatRequest request(AgentSessionAndChatDtos.Options options) {
        var request = new AgentSessionAndChatDtos.SessionChatRequest();
        request.setAuthorizedScope(mock(ScopeDtos.AuthorizedScope.class));
        request.setOperationType(AgentEnums.OperationType.ASSISTANT_CHAT);
        request.setOptions(options);
        request.setInput("synthetic question");
        request.setRunId("synthetic_run_30");
        return request;
    }

    @Test
    void bothIndependentManualMappingsCarryTheExactRequest() throws Exception {
        for (String effort : new String[]{"none", "minimal", "low", "medium", "high", "xhigh", "max"}) {
            var options = new AgentSessionAndChatDtos.Options();
            options.setReasoningEffort(effort);
            var request = request(options);
            assertEquals(effort, gatewayOptions(request).get("reasoningEffort"));
            assertEquals(effort, runOptions(request).get("reasoningEffort"));
            assertEquals(gatewayOptions(request), runOptions(request));
        }
    }

    @Test
    void absentNullAndLegacyThinkingDoNotAddMappingKeys() throws Exception {
        for (AgentSessionAndChatDtos.Options given : new AgentSessionAndChatDtos.Options[]{
                null, new AgentSessionAndChatDtos.Options(),
                json.readValue("{\"thinking\":false,\"reasoningEffort\":null}", AgentSessionAndChatDtos.Options.class)}) {
            var request = request(given);
            for (Map<String, Object> mapped : java.util.List.of(gatewayOptions(request), runOptions(request))) {
                assertEquals(Set.of("maxIterations", "maxOutputTokens", "temperature",
                        "collaborationEnabled", "webSearchEnabled"), mapped.keySet());
                assertEquals(6, mapped.get("maxIterations"));
                assertEquals(0.2, mapped.get("temperature"));
                assertNull(mapped.get("maxOutputTokens"));
                assertEquals(false, mapped.get("collaborationEnabled"));
                assertEquals(false, mapped.get("webSearchEnabled"));
            }
        }
        assertFalse(runOptions(null).containsKey("reasoningEffort"));
    }

    @Test
    void mappingForANewRetryPreservesEffortWhileChangingProvider() throws Exception {
        var options = new AgentSessionAndChatDtos.Options();
        options.setReasoningEffort("max");
        var request = request(options);
        request.setProviderId(51L);
        request.setRetryOfRunId("synthetic_old_30");
        Map<String, Object> original = runOptions(request);
        request.setProviderId(52L);
        request.setRunId("synthetic_new_30");
        assertEquals(original, runOptions(request));
        assertEquals("max", gatewayOptions(request).get("reasoningEffort"));
        // These mappings retain the request; they do NOT claim that provider 52 supports max.
    }

    @Test
    void providerProjectionDistinguishesUnreportedReportedAndUnsupported() throws Exception {
        ObjectNode unknown = json.createObjectNode().put("id", "synthetic-model");
        AgentProviderService.projectReasoningCapability(unknown);
        assertTrue(unknown.get("supportedReasoningEfforts").isNull());
        assertEquals("not_reported", unknown.path("reasoningEffortSource").asText());
        assertEquals("unreported", unknown.path("reasoningEffortStatus").asText());

        ObjectNode reported = (ObjectNode) json.readTree("{\"id\":\"synthetic-model\",\"reasoningCapability\":{\"model\":\"synthetic-model\",\"source\":\"provider_reported\",\"supportedReasoningEfforts\":[\"low\",\"high\"]}}");
        AgentProviderService.projectReasoningCapability(reported);
        assertEquals("provider_reported", reported.path("reasoningEffortSource").asText());
        assertEquals("supported", reported.path("reasoningEffortStatus").asText());
        assertEquals(json.readTree("[\"low\",\"high\"]"), reported.get("supportedReasoningEfforts"));

        ObjectNode unsupported = (ObjectNode) json.readTree("{\"id\":\"synthetic-model\",\"reasoningCapability\":{\"model\":\"synthetic-model\",\"source\":\"provider_reported\",\"supportedReasoningEfforts\":[]}}");
        AgentProviderService.projectReasoningCapability(unsupported);
        assertEquals("unsupported", unsupported.path("reasoningEffortStatus").asText());
        assertEquals("provider_reported", unsupported.path("reasoningEffortSource").asText());
    }

    @Test
    void malformedProviderReportsCannotBecomeSupportedChoices() throws Exception {
        for (String value : new String[]{"[1]", "[\"maximum\"]", "[\"max\",\"max\"]", "\"high\""}) {
            ObjectNode model = json.createObjectNode().put("id", "synthetic-model");
            model.putObject("reasoningCapability").put("model", "synthetic-model").put("source", "provider_reported")
                    .set("supportedReasoningEfforts", json.readTree(value));
            AgentProviderService.projectReasoningCapability(model);
            assertTrue(model.get("supportedReasoningEfforts").isNull());
            assertEquals("invalid_report", model.path("reasoningEffortStatus").asText());
            assertEquals("not_reported", model.path("reasoningEffortSource").asText());
        }
    }

    @Test
    void savedProviderWithoutCapabilityStorageIsExplicitlyUnreported() throws Exception {
        var saved = new ModelCredential();
        saved.setId(30L);
        saved.setDefaultModel("synthetic-max-looking-model");
        var service = mock(AgentProviderService.class, CALLS_REAL_METHODS);
        Method toView = AgentProviderService.class.getDeclaredMethod("toView", ModelCredential.class);
        toView.setAccessible(true);
        AgentProviderDtos.ProviderView view = (AgentProviderDtos.ProviderView) toView.invoke(service, saved);
        assertNull(view.getSupportedReasoningEfforts());
        assertEquals("not_reported", view.getReasoningEffortSource());
        assertEquals("unreported", view.getReasoningEffortStatus());
    }

    @Test
    void durableRunOptionsSurviveResumeAndANewRetryProvider() throws Exception {
        var repository = mock(AgentRunRecordRepository.class);
        var sessions = mock(AgentSessionRepository.class);
        Map<String, AgentRunRecord> saved = new java.util.HashMap<>();
        when(sessions.findBySessionIdAndUserId("synthetic-session", 17L))
                .thenReturn(java.util.Optional.of(new AgentSession()));
        when(repository.existsByRunId(anyString())).thenAnswer(invocation -> saved.containsKey(invocation.getArgument(0)));
        when(repository.saveAndFlush(any(AgentRunRecord.class))).thenAnswer(invocation -> {
            AgentRunRecord record = invocation.getArgument(0);
            saved.put(record.getRunId(), record);
            return record;
        });
        when(repository.findByUserIdAndSessionIdAndRunId(eq(17L), eq("synthetic-session"), anyString()))
                .thenAnswer(invocation -> java.util.Optional.ofNullable(saved.get(invocation.getArgument(2))));
        var service = new AgentRunService(json, repository, sessions);
        var options = new AgentSessionAndChatDtos.Options();
        options.setReasoningEffort("max");
        var request = request(options);
        // Metadata-only fixture: no scope authority, private output or model is authorized.
        request.setAuthorizedScope(null);
        request.setProviderId(51L);
        service.begin(17L, "synthetic-session", "synthetic_old_30", request);
        var before = json.readTree(saved.get("synthetic_old_30").getPayloadJson()).get("options");
        assertEquals("max", before.path("reasoningEffort").asText());

        service.resume(17L, "synthetic-session", "synthetic_old_30", "synthetic-resume-trace");
        assertEquals(before, json.readTree(saved.get("synthetic_old_30").getPayloadJson()).get("options"));

        request.setProviderId(52L);
        request.setRetryOfRunId("synthetic_old_30");
        service.begin(17L, "synthetic-session", "synthetic_new_30", request);
        var retry = json.readTree(saved.get("synthetic_new_30").getPayloadJson());
        assertEquals(before, retry.get("options"));
        assertEquals(52L, retry.path("providerRef").path("providerId").asLong());
        assertEquals("synthetic_old_30", retry.path("retryOfRunId").asText());
    }
}
