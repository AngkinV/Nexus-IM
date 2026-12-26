package com.nexus.chat.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.agent.AgentEnums;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.dto.agent.AgentSessionDtos.PresetSnapshot;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Base64;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class AgentGatewayService {

    private final ObjectMapper objectMapper;
    private final RestTemplateBuilder restTemplateBuilder;
    private final AgentProviderService providerService;
    @org.springframework.beans.factory.annotation.Autowired
    private KnowledgeGatewayService knowledgeGateway;
    // Optional for contexts without scope authority; one-shot invokes fail closed.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @lombok.Setter
    private com.nexus.chat.service.agent.scope.AgentScopeService scopeService;
    @org.springframework.beans.factory.annotation.Autowired
    @lombok.Setter
    private com.nexus.chat.service.agent.memory.AgentMemoryService memoryService;

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.nexus.chat.service.agent.memory.AgentContextMemoryService contextMemory;

    // Legacy one-shot calls do not have a persistent session. Every session invoke below
    // requires this authority; a missing dependency must never turn a bound preset into legacy.
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private AgentSessionService sessionService;

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private AgentRunService workbenchRuns;

    @Value("${agent.python.base-url:http://localhost:8100}")
    private String pythonBaseUrl;

    @Value("${agent.internal.signing-secret:dev-signing-secret-change-me}")
    private String signingSecret;

    @Value("${agent.python.connect-timeout-ms:3000}")
    private long connectTimeoutMs;

    @Value("${agent.python.read-timeout-ms:120000}")
    private long readTimeoutMs;

    private RestTemplate restTemplate;

    private RestTemplate restTemplate() {
        if (restTemplate == null) {
            restTemplate = restTemplateBuilder
                    .setConnectTimeout(Duration.ofMillis(connectTimeoutMs))
                    .setReadTimeout(Duration.ofMillis(readTimeoutMs))
                    .build();
        }
        return restTemplate;
    }

    public Map<String, Object> invokeNonStream(Long actorUserId,
                                                String username,
                                                String traceId,
                                                String sessionId,
                                                AgentSessionAndChatDtos.SessionChatRequest request) {
        try {
            Map<String, Object> body = buildOwnedInvokeBody(actorUserId, username, traceId, sessionId, request);
            String bodyJson = objectMapper.writeValueAsString(body);
            AgentProviderService.ResolvedProvider provider =
                    resolveInvokeChannel(actorUserId, request.getProviderId(), body);
            HttpHeaders headers = buildInternalHeaders(actorUserId, traceId, bodyJson, provider);

            HttpEntity<String> entity = new HttpEntity<>(bodyJson, headers);
            ResponseEntity<Map> response = restTemplate().exchange(
                    pythonBaseUrl + "/v1/agent/invoke",
                    HttpMethod.POST,
                    entity,
                    Map.class
            );
            if (!response.getStatusCode().is2xxSuccessful()) {
                throw new AgentException(AgentErrorCode.AGENT_MODEL_50202, "Python agent returned non-2xx");
            }
            Map<String, Object> returned = response.getBody();
            if (snapshotInBody(body) != null) requireValidPresetInvokeResponse(returned);
            return returned == null ? Map.of() : returned;
        } catch (AgentException e) {
            throw e;
        } catch (Exception e) {
            log.error("invoke agent failed", e);
            throw new AgentException(AgentErrorCode.AGENT_MODEL_50202, "Agent service unavailable");
        }
    }

    /** Called only in an owned persisted-preset context; never selected by a client flag. */
    public static void requireValidPresetInvokeResponse(Map<String, Object> response) {
        if (response == null || !(response.get("result") instanceof Map<?, ?> result)
                || !(result.get("answer") instanceof String)
                || !(result.get("finishReason") instanceof String finish) || finish.isBlank())
            throw new AgentException(AgentErrorCode.AGENT_MODEL_50202,
                    "Preset invoke returned an invalid response protocol",
                    Map.of("finishReason", "invalid_output", "reason", "PROTOCOL"));
        // An explicitly complete answer="", finishReason="stop" is legal; absence is not.
    }

    /**
     * 轻量级一次性调用，封装了一个合成的 SessionChatRequest。
     * 供模式 B 的端点（摘要 / 待办提取 / 回复建议）使用，这些端点无需持久的代理会话，
     * 仅需与模型进行一次往返通信。
     */
    public Map<String, Object> invokeOneShot(Long actorUserId,
                                             String username,
                                             AgentEnums.OperationType operationType,
                                             String input,
                                             Long chatId,
                                             Map<String, Object> extra) {
        return invokeOneShot(actorUserId, username, operationType, input, chatId, null, extra);
    }

    public Map<String, Object> invokeOneShot(Long actorUserId,
                                             String username,
                                             AgentEnums.OperationType operationType,
                                             String input,
                                             Long chatId,
                                             Long providerId,
                                             Map<String, Object> extra) {
        return invokeOneShot(actorUserId, username, operationType, input, chatId, providerId, null, extra);
    }

    public Map<String, Object> invokeOneShot(Long actorUserId,
                                             String username,
                                             AgentEnums.OperationType operationType,
                                             String input,
                                             Long chatId,
                                             Long providerId,
                                             String expectedProviderRevision,
                                             Map<String, Object> extra) {
        if (operationType != AgentEnums.OperationType.CHAT_SUMMARY
                && operationType != AgentEnums.OperationType.TODO_EXTRACT
                && operationType != AgentEnums.OperationType.REPLY_SUGGEST) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Unsupported one-shot operation");
        }
        if (expectedProviderRevision != null && (providerId == null || providerId < 1
                || expectedProviderRevision.length() != 64
                || !expectedProviderRevision.matches("^[a-fA-F0-9]{64}$"))) {
            throw providerConfigurationChanged();
        }
        if (chatId == null || chatId < 1 || (providerId != null && providerId < 1)) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Invalid chat or model channel");
        }
        AgentSessionAndChatDtos.SessionChatRequest req = new AgentSessionAndChatDtos.SessionChatRequest();
        req.setOperationType(operationType);
        req.setProviderId(providerId);
        req.setInput(input);
        AgentSessionAndChatDtos.ChatContext ctx = new AgentSessionAndChatDtos.ChatContext();
        ctx.setChatId(chatId);
        req.setChatContext(ctx);
        req.setOptions(new AgentSessionAndChatDtos.Options());

        String traceId = "tr_" + UUID.randomUUID().toString().replace("-", "");
        String ephemeralSessionId = "as_oneshot_" + UUID.randomUUID().toString().replace("-", "");

        if (expectedProviderRevision == null && scopeService == null)
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Scope authority unavailable");
        java.util.Set<String> allowedExtra = operationType == AgentEnums.OperationType.CHAT_SUMMARY
                ? java.util.Set.of("summaryRangeType", "rangeValue", "outputStyle", "targetMessageId", "tone", "length")
                : java.util.Set.of("summaryRangeType", "rangeValue", "targetMessageId", "tone", "length");
        if (extra != null && extra.keySet().stream().anyMatch(k -> !allowedExtra.contains(k)))
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Reserved one-shot input");
        // Resolve the authenticated actor's channel before creating ephemeral
        // authority. An absent default is configuration failure, not permission
        // to borrow a Python environment key or a different user's model.
        AgentProviderService.ResolvedProvider provider;
        try {
            provider = resolveChannel(actorUserId, providerId, expectedProviderRevision);
        } catch (AgentException e) {
            if (expectedProviderRevision != null && e.getCode() == AgentErrorCode.AGENT_PARAM_40001)
                throw providerConfigurationChanged();
            throw e;
        }
        // Compare the actual immutable selection, not a fresh lookup or echoed
        // client version. This guard precedes every Scope/Python call in Mode B.
        if (expectedProviderRevision != null && (provider == null || provider.revision() == null
                || provider.revision().length() != 64
                || !provider.revision().matches("^[a-fA-F0-9]{64}$")
                || !expectedProviderRevision.equals(provider.revision()))) {
            throw providerConfigurationChanged();
        }
        if (provider == null) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001,
                    "No chat model channel configured", Map.of("reason", "CONFIG"));
        }
        if (scopeService == null)
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Scope authority unavailable");
        req.setRunId("r_"+UUID.randomUUID().toString().replace("-", ""));
        req.setAuthorizedScope(scopeService.authorizeOneShotChat(actorUserId,ephemeralSessionId,req.getRunId(),chatId));

        RuntimeException invokeFailure = null;
        try {
        Map<String, Object> body = buildInvokeBody(actorUserId, username, traceId, ephemeralSessionId, req);
        if (extra != null && !extra.isEmpty()) {
            Map<String, Object> input2 = new LinkedHashMap<>((Map<String, Object>) body.get("input"));
            input2.putAll(extra);
            body.put("input", input2);
        }

        try {
            String bodyJson = objectMapper.writeValueAsString(body);
            HttpHeaders headers = buildInternalHeaders(actorUserId, traceId, bodyJson, provider);
            HttpEntity<String> entity = new HttpEntity<>(bodyJson, headers);
            ResponseEntity<Map> response = restTemplate().exchange(
                    pythonBaseUrl + "/v1/agent/invoke",
                    HttpMethod.POST,
                    entity,
                    Map.class
            );
            if (!response.getStatusCode().is2xxSuccessful()) {
                throw new AgentException(AgentErrorCode.AGENT_MODEL_50202, "Python agent returned non-2xx");
            }
            // The result may quote chat content; revoke/late responses must not
            // escape merely because the Python transport completed successfully.
            scopeService.validate(actorUserId, ephemeralSessionId, req.getRunId(), req.getAuthorizedScope());
            Map<String, Object> responseBody = response.getBody() == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(response.getBody());
            responseBody.put("providerId", provider.id());
            responseBody.put("providerRevision", provider.revision());
            responseBody.put("scope", req.getAuthorizedScope());
            return responseBody;
        } catch (org.springframework.web.client.HttpStatusCodeException e) {
            throw translateOneShotHttpError(e, provider);
        } catch (org.springframework.web.server.ResponseStatusException e) {
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301,
                    "The one-shot reading authority is no longer available", Map.of("reason", "SCOPE_REVOKED"));
        } catch (AgentException e) {
            throw e;
        } catch (Exception e) {
            log.error("one-shot agent invoke failed", e);
            throw new AgentException(AgentErrorCode.AGENT_MODEL_50202, "Agent service unavailable");
        }
        } catch(RuntimeException e) { invokeFailure=e; throw e; }
        finally {
            // Generation/tombstone commits first; independent cleanup must not mask invoke error.
            try { scopeService.invalidate(actorUserId,ephemeralSessionId,true); }
            catch(RuntimeException e) { if(invokeFailure!=null) invokeFailure.addSuppressed(e); else throw e; }
            finally {
                for(Runnable cleanup : java.util.List.<Runnable>of(
                        () -> scopeService.revokeSession(actorUserId,ephemeralSessionId),
                        () -> purgeRuns(actorUserId,traceId,ephemeralSessionId),
                        () -> { if(memoryService!=null) memoryService.purgeSession(actorUserId,ephemeralSessionId); })) {
                    try { cleanup.run(); } catch(RuntimeException e) { log.warn("one-shot cleanup failed",e); }
                }
            }
        }
    }

    private AgentException providerConfigurationChanged() {
        return new AgentException(AgentErrorCode.AGENT_PARAM_40001,
                "The selected chat model configuration changed; review it before retrying",
                Map.of("reason", "CONFIG_CHANGED"));
    }

    private AgentException translateOneShotHttpError(org.springframework.web.client.HttpStatusCodeException ex,
                                                     AgentProviderService.ResolvedProvider provider) {
        int status = ex.getStatusCode().value();
        AgentErrorCode code = switch (status) {
            case 400 -> AgentErrorCode.AGENT_PARAM_40001;
            case 403 -> AgentErrorCode.AGENT_AUTHZ_40301;
            case 504 -> AgentErrorCode.AGENT_TIMEOUT_50401;
            default -> AgentErrorCode.AGENT_MODEL_50202;
        };
        String message = "Python agent returned " + status;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("upstreamStatus", status);
        String raw = ex.getResponseBodyAsString();
        if (raw != null && !raw.isBlank()) {
            try {
                Map<?, ?> parsed = objectMapper.readValue(raw, Map.class);
                Map<?, ?> nested = parsed.get("details") instanceof Map<?, ?> map ? map : Map.of();
                if (parsed.get("code") instanceof String rawCode) {
                    for (AgentErrorCode candidate : AgentErrorCode.values()) {
                        if (candidate.name().equals(rawCode)) { code = candidate; break; }
                    }
                }
                if (parsed.get("message") instanceof String rawMsg && !rawMsg.isBlank()) {
                    message = sanitizeOneShotDiagnostic(rawMsg, provider);
                }
                for (String key : java.util.List.of("reason", "finishReason", "outputError")) {
                    Object value = nested.containsKey(key) ? nested.get(key) : parsed.get(key);
                    if (value instanceof String val && !val.isBlank()) {
                        details.put(key, sanitizeOneShotDiagnostic(val, provider));
                    }
                }
                Object retry = nested.containsKey("retryAfterSeconds")
                        ? nested.get("retryAfterSeconds") : parsed.get("retryAfterSeconds");
                if (retry instanceof Number n && n.doubleValue() > 0 && Double.isFinite(n.doubleValue())) {
                    details.put("retryAfterSeconds", n.doubleValue());
                }
            } catch (Exception ignored) {
                // Never expose an unstructured response body, headers or credentials.
            }
        }
        return new AgentException(code, message, details);
    }

    private String sanitizeOneShotDiagnostic(String text, AgentProviderService.ResolvedProvider provider) {
        String safe = text;
        if (provider != null && provider.apiKeyPlain() != null && !provider.apiKeyPlain().isBlank()) {
            safe = safe.replace(provider.apiKeyPlain(), "[redacted]");
        }
        safe = safe.replaceAll("(?i)\\b(?:Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]+", "[redacted]")
                .replaceAll("(?i)\\b(?:sk-[A-Za-z0-9_-]+|AIza[A-Za-z0-9_-]+|gh[pousr]_[A-Za-z0-9_]+)", "[redacted]")
                .replaceAll("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+", "[redacted]")
                .replaceAll("(?i)((?:api[_-]?key|access[_-]?token|refresh[_-]?token|token|password|secret|authorization)(?:[\\\"']\\s*)?\\s*[=:]\\s*)(?:\\\"[^\\\"]*\\\"|'[^']*'|[^\\s,;&]+)", "$1[redacted]")
                .replaceAll("(?i)https?://[^\\s<>]+", "[endpoint]")
                .replaceAll("[\\p{Cntrl}]", " ").trim();
        return safe.length() > 300 ? safe.substring(0, 300) : safe;
    }

    public Map<String, Object> pendingRuns(Long actorUserId, String traceId, String sessionId) {
        return postRunRequest("/v1/agent/runs/pending", actorUserId, traceId,
                Map.of("actor", Map.of("userId", actorUserId), "sessionId", sessionId, "traceId", traceId));
    }

    public void purgeRuns(Long actorUserId, String traceId, String sessionId) {
        postRunRequest("/v1/agent/runs/purge", actorUserId, traceId,
                Map.of("actor", Map.of("userId", actorUserId), "sessionId", sessionId, "traceId", traceId));
    }

    /** Lifecycle RPC: no provider resolution or model credentials. Preserve upstream errors. */
    public ResponseEntity<?> cancelRun(Long actorUserId, String traceId, String sessionId, String runId) {
        try {
            String json = objectMapper.writeValueAsString(Map.of("actor", Map.of("userId", actorUserId),
                    "traceId", traceId, "sessionId", sessionId, "runId", runId));
            return restTemplate().exchange(pythonBaseUrl + "/v1/agent/runs/cancel", HttpMethod.POST,
                    new HttpEntity<>(json, buildInternalHeaders(actorUserId, traceId, json)), Map.class);
        } catch (org.springframework.web.client.HttpStatusCodeException e) {
            return ResponseEntity.status(e.getStatusCode()).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .body(e.getResponseBodyAsByteArray());
        } catch (Exception e) {
            throw new AgentException(AgentErrorCode.AGENT_MODEL_50202, "Python cancellation service unavailable");
        }
    }

    private Map<String, Object> postRunRequest(String path, Long actorUserId, String traceId, Map<String, Object> body) {
        try {
            String bodyJson = objectMapper.writeValueAsString(body);
            ResponseEntity<Map> response = restTemplate().exchange(pythonBaseUrl + path, HttpMethod.POST,
                    new HttpEntity<>(bodyJson, buildInternalHeaders(actorUserId, traceId, bodyJson)), Map.class);
            if (response.getBody() == null) {
                throw new AgentException(AgentErrorCode.AGENT_MODEL_50202, "Python returned no response");
            }
            return response.getBody();
        } catch (org.springframework.web.client.HttpStatusCodeException e) {
            if (e.getStatusCode().value() == 409) {
                throw new AgentException(AgentErrorCode.AGENT_STREAM_40901, "Session has a running task; stop it before clearing");
            }
            throw new AgentException(AgentErrorCode.AGENT_MODEL_50202, "Python run API returned " + e.getStatusCode().value());
        } catch (AgentException e) {
            throw e;
        } catch (Exception e) {
            throw new AgentException(AgentErrorCode.AGENT_MODEL_50202, "Python agent service unavailable");
        }
    }

    public void resumePythonRaw(Long actorUserId, String username, String traceId, String sessionId,
                                String runId, Long providerId, OutputStream out) throws IOException {
        if (runId == null || !runId.matches("[A-Za-z0-9_-]{8,64}")) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Invalid run id");
        }
        throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Resume requires current scope");
    }

    public void resumePythonRaw(Long actorUserId, String username, String traceId, String sessionId,
                                String runId, Long providerId, com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope scope, OutputStream out) throws IOException {
        streamInternal("/v1/agent/runs/resume/stream", actorUserId, traceId,
                buildOwnedResumeBody(actorUserId, username, traceId, sessionId, runId, scope), providerId, out);
    }

    public void streamPythonRaw(Long actorUserId, String username, String traceId, String sessionId,
                                AgentSessionAndChatDtos.SessionChatRequest request, OutputStream out) throws IOException {
        streamInternal("/v1/agent/invoke/stream", actorUserId, traceId,
                buildOwnedInvokeBody(actorUserId, username, traceId, sessionId, request), request.getProviderId(), out);
    }

    private void streamInternal(String path, Long actorUserId, String traceId, Map<String, Object> body,
                                Long providerId, OutputStream out) throws IOException {
        String bodyJson = objectMapper.writeValueAsString(body);
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .version(HttpClient.Version.HTTP_1_1).build();
        HttpRequest.Builder rb = HttpRequest.newBuilder().uri(URI.create(pythonBaseUrl + path))
                .timeout(Duration.ofMillis(Math.max(readTimeoutMs, 120_000L)))
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8));
        boolean handover = false;
        boolean resume = path.equals("/v1/agent/runs/resume/stream");
        if (resume) {
            try {
                Map<String, Object> lifecycle = pendingRuns(actorUserId, traceId, String.valueOf(body.get("sessionId")));
                Object finished = lifecycle.get("finished");
                handover = finished instanceof java.util.List<?> ids && ids.contains(body.get("runId"));
            } catch (AgentException e) {
                writeGatewayFailure(out, body, e.getCode().name(), "Python run lifecycle unavailable", "transport", null);
                return;
            }
        }
        try {
            AgentProviderService.ResolvedProvider provider = handover && snapshotInBody(body) == null
                    ? null : resolveInvokeChannel(actorUserId, providerId, body);
            for (Map.Entry<String, java.util.List<String>> entry : buildInternalHeaders(actorUserId, traceId, bodyJson, provider).entrySet()) {
                rb.header(entry.getKey(), entry.getValue().get(0));
            }
        } catch (AgentException e) {
            // The channel cannot be used as configured (e.g. no model set). The response is
            // already an event stream, so say so in-band with the real reason. "CONFIG" is the
            // same reason Python reports for an unusable channel, so the client offers the settings.
            // A resume that never reached Python leaves the unfinished run exactly as it was.
            writeGatewayFailure(out, Map.of("runId", body.get("runId"), "resumable", resume),
                    e.getCode().name(), e.getMessage(), "run", "CONFIG");
            return;
        } catch (Exception e) {
            writeGatewayFailure(out, body, "INTERNAL_AUTH", "Failed to authenticate internal request", "transport", null);
            return;
        }
        HttpResponse<InputStream> response;
        try {
            response = client.send(rb.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writeGatewayFailure(out, body, "PYTHON_INTERRUPTED", "Interrupted while contacting Python", "transport", null);
            return;
        } catch (IOException e) {
            writeGatewayFailure(out, body, "PYTHON_UNAVAILABLE", "Python agent service unavailable", "transport", null);
            return;
        }
        try (InputStream in = response.body()) {
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                writeGatewayFailure(out, body, "PYTHON_HTTP_" + response.statusCode(), "Python agent returned " + response.statusCode(), "transport", null);
                return;
            }
            byte[] buffer = new byte[4096];
            int count;
            while ((count = in.read(buffer)) != -1) {
                out.write(buffer, 0, count);
                out.flush();
            }
        }
    }

    private void writeGatewayFailure(OutputStream out, Map<String, Object> body, String code,
                                     String message, String scope, String reason) throws IOException {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("runtimeContractVersion", 1);
        data.put("runId", body.get("runId"));
        data.put("attemptId", "gateway_" + UUID.randomUUID().toString().replace("-", ""));
        data.put("sequence", 1); data.put("at", 0);
        data.put("scope", scope); data.put("code", code); data.put("message", message);
        if (reason != null) data.put("reason", reason);
        out.write(("event: error\ndata: " + objectMapper.writeValueAsString(data) + "\n\n").getBytes(StandardCharsets.UTF_8));
        // An unavailable transport is not a confirmed execution terminal.
        if ("run".equals(scope)) {
            data = new LinkedHashMap<>(data);
            data.remove("scope"); data.remove("code"); data.remove("message"); data.remove("reason");
            data.put("sequence", 2); data.put("finishReason", "error");
            data.put("resumable", Boolean.TRUE.equals(body.get("resumable")));
            out.write(("event: done\ndata: " + objectMapper.writeValueAsString(data) + "\n\n").getBytes(StandardCharsets.UTF_8));
        }
        out.flush();
    }

    private PresetSnapshot ownedPresetSnapshot(Long actorUserId, String sessionId) {
        if (sessionService == null)
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Session authority unavailable");
        return sessionService.presetSnapshotForUser(actorUserId, sessionId);
    }

    private Map<String, Object> buildOwnedResumeBody(Long actorUserId, String username, String traceId, String sessionId,
                                                    String runId, com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope scope) {
        if (scope == null || !actorUserId.equals(scope.actorUserId()) || !sessionId.equals(scope.sessionId())
                || !runId.equals(scope.runId()))
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Resume requires the current owned session scope");
        PresetSnapshot snapshot = ownedPresetSnapshot(actorUserId, sessionId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("actor", Map.of("userId", actorUserId, "username", username));
        body.put("sessionId", sessionId); body.put("runId", runId); body.put("traceId", traceId); body.put("scope", scope);
        // Server-only metadata. The public ResumeRequest explicitly rejects this field.
        if (snapshot != null) body.put("sessionPresetSnapshot", snapshot);
        return body;
    }

    private Map<String, Object> buildOwnedInvokeBody(Long actorUserId, String username, String traceId,
                                                      String sessionId, AgentSessionAndChatDtos.SessionChatRequest request) {
        PresetSnapshot snapshot = ownedPresetSnapshot(actorUserId, sessionId);
        Map<String, Object> body = buildInvokeBody(actorUserId, username, traceId, sessionId, request);
        if (snapshot != null) {
            @SuppressWarnings("unchecked")
            Map<String, Object> session = (Map<String, Object>) body.get("session");
            session.put("presetSnapshot", snapshot);
        }
        return body;
    }

    private Map<String, Object> buildInvokeBody(Long actorUserId,
                                                String username,
                                                String traceId,
                                                String sessionId,
                                                AgentSessionAndChatDtos.SessionChatRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (request.getAuthorizedScope() == null) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Explicit scope required");
        var summary = request.getSummaryContext();
        if (request.getSummarySource() != null || request.getAnchorMessageId() != null || summary != null
                || request.getOperationType() == AgentEnums.OperationType.CHAT_SUMMARY
                    && request.getRequiredMessageIds() != null && !request.getRequiredMessageIds().isEmpty()) {
            var ids = request.getRequiredMessageIds();
            if (request.getOperationType() != AgentEnums.OperationType.CHAT_SUMMARY || summary == null
                    || ids == null || ids.isEmpty() || ids.size() > 2 || ids.stream().anyMatch(id -> id == null || id < 1)
                    || !ids.get(0).equals(request.getAnchorMessageId())
                    || request.getChatContext() == null || request.getChatContext().getChatId() == null
                    || !request.getChatContext().getChatId().equals(summary.get("chatId"))
                    || !request.getAuthorizedScope().chatIds().equals(java.util.List.of(request.getChatContext().getChatId()))
                    || !actorUserId.equals(summary.get("actorUserId")) || !sessionId.equals(summary.get("sessionId"))
                    || !java.util.Objects.equals(request.getRunId(), summary.get("runId"))
                    || !request.getAuthorizedScope().scopeKey().equals(summary.get("scopeKey"))
                    || !(summary.get("anchor") instanceof Map<?, ?> anchorRef) || !ids.get(0).equals(anchorRef.get("messageId"))
                    || !(summary.get("through") instanceof Map<?, ?> throughRef) || !ids.get(ids.size() - 1).equals(throughRef.get("messageId"))) {
                throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Anchored summary requires the Java-owned run snapshot");
            }
            if (summary.get("origin") != null && (!"READ_WATERMARK".equals(summary.get("origin"))
                    || request.getSummarySource() != AgentSessionAndChatDtos.SummarySource.READ_WATERMARK)
                    || request.getSummarySource() == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK
                    && (!"READ_WATERMARK".equals(summary.get("origin")) || !(summary.get("schemaVersion") instanceof Number version)
                        || !(version instanceof Integer || version instanceof Long) || version.longValue() != 1
                        || !(summary.get("bindingVersion") instanceof Number binding) || binding.longValue() != request.getAuthorizedScope().bindingVersion()
                        || !(summary.get("authorizationVersion") instanceof Number authorization) || authorization.longValue() != request.getAuthorizedScope().authorizationVersion()
                        || !(summary.get("sessionGeneration") instanceof Number generation) || generation.longValue() != request.getAuthorizedScope().sessionGeneration()
                        || !(summary.get("readCursor") instanceof Map<?, ?> cursor)
                        || !request.getAuthorizedScope().grantId().equals(cursor.get("grantId"))
                        || !(cursor.get("reader") instanceof Map<?, ?> reader) || !"USER".equals(reader.get("type"))
                        || !actorUserId.toString().equals(reader.get("id"))
                        || !(cursor.get("readWatermark") instanceof Number watermark)
                        || !(watermark instanceof Integer || watermark instanceof Long) || watermark.longValue() < 0
                        || !(summary.get("anchor") instanceof Map<?, ?> readAnchor) || !(readAnchor.get("sequenceNumber") instanceof Number sequence)
                        || !(sequence instanceof Integer || sequence instanceof Long) || sequence.longValue() <= watermark.longValue()
                        || !(summary.get("references") instanceof java.util.List<?> refs) || refs.isEmpty()
                        || refs.size() > AgentToolService.MAX_ANCHORED_SUMMARY_MESSAGES
                        || !(refs.get(0) instanceof Map<?, ?> first) || !ids.get(0).equals(first.get("messageId"))
                        || !(refs.get(refs.size() - 1) instanceof Map<?, ?> last) || !ids.get(ids.size() - 1).equals(last.get("messageId")))) {
                throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "READ_WATERMARK requires the Java-owned current read cursor and complete range");
            }
        }
        body.put("scope", request.getAuthorizedScope());
        // The client's run id when it has one: a retry must be a new run of the same question,
        // and the record of it already exists on this side.
        body.put("runId", request.getRunId() != null && !request.getRunId().isBlank()
                ? request.getRunId() : UUID.randomUUID().toString().replace("-", ""));
        if (request.getRetryOfRunId() != null) {
            body.put("retryOfRunId", request.getRetryOfRunId());
        }
        body.put("traceId", traceId);
        body.put("actor", Map.of("userId", actorUserId, "username", username == null ? "unknown" : username));
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("sessionId", sessionId);
        session.put("operationType", request.getOperationType().name());
        // Module B: forward the optional kbId so the Python orchestrator can
        // decide whether to run knowledge_rag.retrieve. We omit the field
        // when not bound — Pydantic on the other side treats absent as null.
        if (request.getLinkedKbId() != null && !request.getLinkedKbId().isBlank()) {
            session.put("linkedKbId", request.getLinkedKbId());
        }
        body.put("session", session);
        if (scopeService == null) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Scope authority unavailable");
        scopeService.validate(actorUserId, sessionId, String.valueOf(body.get("runId")), request.getAuthorizedScope());
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("text", request.getInput());
        if (request.getLinkedKbId() != null && !request.getLinkedKbId().isBlank()) {
            // Dedicated signed RPC carries embedding credentials, never the chat key or checkpoints.
            try {
                var result = knowledgeGateway.query(actorUserId, KnowledgeGatewayService.QueryRequest.builder()
                        .kbId(request.getLinkedKbId()).query(request.getInput()).topK(4).build());
                input.put("knowledgeResult", result);
            } catch (KnowledgeGatewayService.KnowledgeGatewayException ex) {
                input.put("knowledgeResult", Map.of("status", "failed", "chunks", java.util.List.of()));
            }
        }
        // Both summary sources use the SAME v1 canonical range. origin/readCursor stay in Java, never Python input or memory.
        if (contextMemory != null && summary == null) input.put("contextMemory", contextMemory.context(request.getAuthorizedScope(),request.getInput()));
        input.put("chatId", request.getChatContext() != null ? request.getChatContext().getChatId() : null);
        if (request.getRequiredMessageIds() != null) {
            input.put("requiredMessageIds", request.getRequiredMessageIds());
            Long anchor = request.getOperationType() == AgentEnums.OperationType.CHAT_SUMMARY && !request.getRequiredMessageIds().isEmpty()
                    ? request.getRequiredMessageIds().get(0)
                    : request.getReplyToMessageId() != null ? request.getReplyToMessageId() : request.getSourceMessageId();
            if (anchor != null) input.put("targetMessageId", anchor);
        }
        if (request.getResolvedAttachments() != null && !request.getResolvedAttachments().isEmpty()) {
            // Only what the workspace resolved; a client cannot put its own text here.
            input.put("attachments", request.getResolvedAttachments());
        }
        body.put("input", input);
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("maxIterations", request.getOptions() != null && request.getOptions().getMaxIterations() != null ? request.getOptions().getMaxIterations() : 6);
        options.put("maxOutputTokens", request.getOptions() == null ? null : request.getOptions().getMaxOutputTokens());
        options.put("temperature", request.getOptions() != null && request.getOptions().getTemperature() != null ? request.getOptions().getTemperature() : 0.2);
        options.put("collaborationEnabled", request.getOptions() != null && Boolean.TRUE.equals(request.getOptions().getCollaborationEnabled()));
        options.put("webSearchEnabled", request.getOptions() != null && Boolean.TRUE.equals(request.getOptions().getWebSearchEnabled()));
        if (request.getOptions() != null) {
            request.getOptions().validateReasoningEffort();
            if (request.getOptions().getReasoningEffort() != null) {
                options.put("reasoningEffort", request.getOptions().getReasoningEffort());
            }
        }
        body.put("options", options);
        if (request.getWorkbench() != null) {
            // Only the server @JsonIgnore value produced by the complete root parser.
            body.put("workbench", objectMapper.convertValue(request.getWorkbench(), Map.class));
            if (workbenchRuns == null) throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("bootstrap_incomplete");
            body.put("workbenchBootstrap", workbenchRuns.workbenchBootstrap(actorUserId, sessionId, request.getRunId()));
        }
        return body;
    }

    private static PresetSnapshot snapshotInBody(Map<String, Object> body) {
        if (body.get("sessionPresetSnapshot") instanceof PresetSnapshot snapshot) return snapshot;
        if (body.get("session") instanceof Map<?, ?> session && session.get("presetSnapshot") instanceof PresetSnapshot snapshot)
            return snapshot;
        return null;
    }

    private AgentProviderService.ResolvedProvider resolveInvokeChannel(Long actorUserId, Long providerId,
                                                                        Map<String, Object> body) {
        var provider = resolveChannel(actorUserId, providerId);
        if (provider == null && snapshotInBody(body) != null)
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001,
                    "A preset session requires a configured account model channel");
        return provider;
    }

    /**
     * The channel to use. A channel the user explicitly chose must resolve: silently
     * dropping to the service's own default would answer with a different model than
     * the one on screen.
     */
    private AgentProviderService.ResolvedProvider resolveChannel(Long actorUserId, Long providerId,
                                                                 String expectedProviderRevision) {
        if (expectedProviderRevision == null) return resolveChannel(actorUserId, providerId);
        if (providerService == null) throw providerConfigurationChanged();
        return providerService.resolveForRequest(actorUserId, providerId, expectedProviderRevision)
                .orElseThrow(this::providerConfigurationChanged);
    }

    private AgentProviderService.ResolvedProvider resolveChannel(Long actorUserId, Long providerId) {
        var resolved = providerService.resolveForRequest(actorUserId, providerId);
        if (resolved.isEmpty() && providerId != null) {
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301,
                    "The selected model channel is not available to this user");
        }
        return resolved.orElse(null);
    }

    /**
     * Extract the text of an uploaded file. The bytes go to Python, which owns every
     * document parser, and the answer is returned as it came: no local guessing.
     */
    public Map<String, Object> extractAttachment(Long actorUserId, String fileName, byte[] content) {
        return postInternal(actorUserId, "/v1/agent/attachments/extract",
                Map.of("fileName", fileName, "contentBase64", Base64.getEncoder().encodeToString(content)));
    }

    /** Dry-run a patch against the uploaded text. Nothing is written. */
    public Map<String, Object> previewArtifactPatch(Long actorUserId, String fileName, String original, String patch) {
        return postInternal(actorUserId, "/v1/agent/artifacts/patch-preview",
                Map.of("fileName", fileName, "original", original, "patch", patch));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> postInternal(Long actorUserId, String path, Map<String, Object> body) {
        String traceId = "tr_" + UUID.randomUUID().toString().replace("-", "");
        try {
            String bodyJson = objectMapper.writeValueAsString(body);
            HttpEntity<String> entity = new HttpEntity<>(bodyJson, buildInternalHeaders(actorUserId, traceId, bodyJson));
            ResponseEntity<Map> response = restTemplate().exchange(pythonBaseUrl + path, HttpMethod.POST, entity, Map.class);
            return response.getBody() == null ? Map.of() : (Map<String, Object>) response.getBody();
        } catch (org.springframework.web.client.HttpStatusCodeException ex) {
            // The document service says why (e.g. the old lines do not match); pass that on
            // with its status, and never echo the body it was given.
            String detail = ex.getResponseBodyAsString();
            String reason = "The document service refused the request";
            try {
                Object parsed = objectMapper.readValue(detail, Map.class).get("detail");
                if (parsed instanceof String text && !text.isBlank()) reason = text;
            } catch (Exception ignored) {
                // A body we cannot read leaves the generic reason.
            }
            AgentErrorCode code = ex.getStatusCode().value() == 422
                    ? AgentErrorCode.AGENT_DOCUMENT_42202 : AgentErrorCode.AGENT_PARAM_40001;
            throw new AgentException(code, reason, Map.of("upstreamStatus", ex.getStatusCode().value()));
        } catch (org.springframework.web.client.ResourceAccessException ex) {
            throw new AgentException(AgentErrorCode.AGENT_MODEL_50202, "The document service is unavailable");
        } catch (Exception ex) {
            throw new IllegalStateException("Internal document request failed", ex);
        }
    }

    private HttpHeaders buildInternalHeaders(Long actorUserId, String traceId, String bodyJson) throws Exception {
        return buildInternalHeaders(actorUserId, traceId, bodyJson, null);
    }

    /**
     * Builds the canonical Java->Python internal headers, optionally with provider credentials.
     *
     * Provider headers are included in the HMAC signature input so the Python side can detect
     * tampering. The API key is base64-encoded to be header-safe.
     */
    private HttpHeaders buildInternalHeaders(Long actorUserId,
                                             String traceId,
                                             String bodyJson,
                                             AgentProviderService.ResolvedProvider provider) throws Exception {
        // Both existing manual caller mappings feed this seam. Absent/null effort does no catalogue I/O.
        if (provider != null && objectMapper.readTree(bodyJson).path("options").hasNonNull("reasoningEffort")) {
            provider = providerService.withReasoningCapability(actorUserId, provider);
        }
        return InternalRequestSigner.headers(signingSecret, actorUserId, traceId, bodyJson, provider);
    }
}
