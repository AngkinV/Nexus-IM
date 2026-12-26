package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.dto.agent.WorkbenchDtos;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;

class WorkbenchRegisteredStepEvidenceServiceTest {
    private static final String TOKEN = "step-query-test-only-token", SECRET = "step-query-test-only-secret";
    private static final String BASE = "http://fake.invalid", PATH = "/v1/agent/workbench/steps/query";
    private static final String RUN = "a".repeat(32), ATTEMPT = "b".repeat(32);
    private static final String CALLER_NONCE = "caller_request_nonce_0001", CALLER_RESPONSE_NONCE = "caller_response_nonce_0001";
    private enum Vector { OK, RAW, STATUS, PATH, AUDIENCE, NONCE, TIME, CALLER_QUERY_NONCE, CALLER_LEASE_NONCE,
        CALLER_RESPONSE_NONCE, CALLER_RAW, ACTOR, SCOPE, STORE, ATTEMPT, EPOCH, LEASE, EXPIRED, STATE, UNKNOWN,
        ROLE, ROLE_PROFILE, ROLE_POLICY,
        BODY_BOUNDARY, BODY_TOO_LARGE, HEADER_BOUNDARY, HEADERS_TOO_LARGE, SIGNED_ERROR }
    private ObjectMapper json;
    private WorkbenchStateRepository fakeDb;
    private WorkbenchCrypto crypto;
    private WorkbenchLedgerRpc rpc;
    private WorkbenchRegisteredStepEvidenceService service;
    private WorkbenchResourceGuard.Context caller;
    private ObjectNode step, route, projection, safeRuntime, originalStep, originalReceipt;
    private boolean completionEnabled;
    private java.util.function.Consumer<ObjectNode> completionChanges;
    private MockRestServiceServer fakeHttp;
    private RestClient fakeClient;
    private AtomicInteger httpCalls, sqlCalls;
    private long now;

    @BeforeEach void setup() {
        json = new ObjectMapper().findAndRegisterModules();
        now = System.currentTimeMillis();
        httpCalls = new AtomicInteger(); sqlCalls = new AtomicInteger();
        fakeDb = mock(WorkbenchStateRepository.class);
        when(fakeDb.mapper()).thenReturn(json);
        when(fakeDb.now()).thenAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return now;
        });
        when(fakeDb.encode(any(ObjectNode.class))).thenAnswer(invocation -> json.writeValueAsString(invocation.getArgument(0)));
        when(fakeDb.tree(any())).thenAnswer(invocation -> (ObjectNode)json.readTree((String)invocation.getArgument(0)));
        crypto = new WorkbenchCrypto(TOKEN, SECRET, fakeDb, mock(PlatformTransactionManager.class));
        rpc = new WorkbenchLedgerRpc(fakeDb, crypto, BASE, TOKEN);
        var builder = RestClient.builder().baseUrl(BASE);
        fakeHttp = MockRestServiceServer.bindTo(builder).build(); fakeClient = builder.build();
        ReflectionTestUtils.setField(rpc, "http", fakeClient);
        ScopeDtos.TimeRange range = new ScopeDtos.TimeRange(null, null, "UTC");
        ScopeDtos.AuthorizedScope scope = new ScopeDtos.AuthorizedScope(1, "fake_grant", 7L, "fake_session", RUN, 1, 1, 1,
            List.of(101L), List.of(), range, AgentScopeService.key(7L, "fake_session", 1, List.of(101L), List.of(), range));
        ObjectNode accepted = object(); accepted.put("actorUserId", 7); accepted.put("sessionId", "fake_session");
        accepted.put("runId", RUN); accepted.put("invokeTraceId", "fake_trace"); accepted.put("ledgerOwnerId", "2".repeat(32));
        ObjectNode store = object(); store.put("identityVersion", 1); store.put("issuer", "nexus-agent-backend");
        store.put("storeId", "1".repeat(32)); accepted.set("storeIdentity", store);
        ObjectNode authority = object(); authority.put("manifestId", "fake_manifest"); authority.put("authorityVersion", 1);
        ObjectNode run = object(); run.set("acceptedLedgerRoute", accepted); authority.set("workbenchRun", run);
        projection = object(); projection.put("projectionId", "fake_projection"); projection.put("projectionVersion", 1);
        projection.put("corpusViewId", "fake_corpus"); projection.put("corpusVersion", 1);
        projection.put("authorizationPartitionHash", "2".repeat(64)); projection.put("authorityVersion", 1);
        projection.put("expiresAt", now + 120000);
        caller = new WorkbenchResourceGuard.Context("data", new WorkbenchDtos.ActualCaller(7L, "fake_trace",
            "fake_session", RUN, ATTEMPT, "summarizer", "summary-0", scope), scope, authority, projection, object());
        step = object(); step.put("jobStepSeq", 1); step.put("stepId", "fake_step"); step.put("nodeId", "summary-0");
        step.put("entryPhase", "summary_unit"); step.put("inputVersion", "6".repeat(64));
        step.put("entryAttemptId", ATTEMPT); step.put("epoch", 1);
        route = object(); route.put("authorityKind", "unit_route"); route.put("routeVersion", 2); route.put("actorUserId", 7);
        route.put("sessionId", "fake_session"); route.put("runId", RUN); route.put("manifestId", "fake_manifest");
        route.put("corpusViewId", "fake_corpus"); route.put("summaryIdentityHash", "3".repeat(64));
        route.put("logicalNodeId", "summary-0"); route.put("summaryNodeId", "fake_summary");
        route.put("nodeTaskInputHash", "4".repeat(64)); route.put("unitDefinitionHash", "5".repeat(64));
        route.put("unitRouteHash", "6".repeat(64)); route.set("logicalInputCoverage", json.createArrayNode().add(0));
        route.put("issuedAt", now); route.put("expiresAt", now + 120000);
        route.put("routeSignature", crypto.sign("WBSQ1", route, "routeSignature"));
        originalStep = step.deepCopy(); originalStep.put("stepId", "fake_original_step");
        originalStep.put("entryAttemptId", "d".repeat(32)); originalReceipt = originalInput();
        safeRuntime = object(); safeRuntime.put("nodeId", "summary-0"); safeRuntime.put("profileVersion", 1);
        safeRuntime.putNull("profileId"); safeRuntime.put("nodePolicyKind", "data");
        safeRuntime.put("promptSha256", "7".repeat(64)); safeRuntime.put("skillsHash", "8".repeat(64));
        safeRuntime.put("taskInputHash", "4".repeat(64)); safeRuntime.put("configHash", "9".repeat(64));
        when(fakeDb.row(anyString(), any(Object[].class))).thenAnswer(invocation -> {
            sqlCalls.incrementAndGet();
            String sql = invocation.getArgument(0);
            if (sql.startsWith("SELECT safe_runtime_json")) return Map.of("safe_runtime_json", json.writeValueAsString(safeRuntime));
            if (sql.startsWith("SELECT step_context_json")) return Map.of("step_context_json", json.writeValueAsString(originalStep));
            if (sql.startsWith("SELECT lease_id")) return Map.of("lease_id", "fake_lease", "holder_id", "fake_holder",
                "lease_version", 1L, "expires_ms", now + 120000);
            throw new AssertionError("Unexpected fake SQL");
        });
        WorkbenchResourceGuard fakeGuard = mock(WorkbenchResourceGuard.class);
        when(fakeGuard.recheck(any(), anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        service = new WorkbenchRegisteredStepEvidenceService(fakeDb, crypto, rpc, fakeGuard);
    }

    @AfterEach void cleanup() { TransactionSynchronizationManager.setActualTransactionActive(false); fakeHttp.verify(); }
    private ObjectNode object() { return json.createObjectNode(); }
    private static String hmac(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException impossible) { throw new AssertionError(impossible); }
    }

    private ObjectNode identity() {
        ObjectNode identity = object(); identity.put("actorUserId", 7); identity.put("sessionId", "fake_session");
        identity.put("runId", RUN); identity.put("attemptId", ATTEMPT); identity.put("agentId", "summarizer");
        identity.put("nodeId", "summary-0"); identity.put("traceId", "fake_trace"); return identity;
    }

    private ObjectNode mirror() throws IOException {
        ObjectNode original = identity(); original.set("scope", json.valueToTree(caller.caller().scope()));
        original.put("callerKind", "node"); original.put("manifestId", "fake_manifest"); original.put("projectionId", "fake_projection");
        byte[] requestRaw = json.writeValueAsBytes(original);
        ObjectNode confirmed = projection.deepCopy(); confirmed.put("valid", true); confirmed.put("callerKind", "node");
        confirmed.put("permitKind", "data"); confirmed.put("manifestId", "fake_manifest"); confirmed.set("echoCaller", identity());
        confirmed.put("callerBindingHash", CanonicalJsonV3.hash(confirmed));
        byte[] responseRaw = json.writeValueAsBytes(confirmed);
        String signed = String.join("\n", "WBSR1", "200", "/internal/agent/workbench/caller/validate", CALLER_NONCE,
            CanonicalJsonV3.sha256(requestRaw), Long.toString(now), CALLER_RESPONSE_NONCE, WorkbenchCrypto.sha("workbench-source-receipt"),
            "7", "fake_trace", CanonicalJsonV3.sha256(responseRaw)) + "\n";
        ObjectNode headers = object(); headers.put("x-workbench-metadata-timestamp", Long.toString(now));
        headers.put("x-workbench-metadata-nonce", CALLER_RESPONSE_NONCE); headers.put("x-workbench-metadata-audience", "workbench-source-receipt");
        headers.put("x-workbench-metadata-signature", hmac(signed));
        ObjectNode body = object(); body.put("evidenceVersion", 1); body.put("state", "approved_input"); body.set("stepContext", step.deepCopy());
        ObjectNode accepted = (ObjectNode)caller.authority().path("workbenchRun").path("acceptedLedgerRoute");
        ObjectNode registered = accepted.deepCopy(); registered.remove("storeIdentity"); registered.put("storeId", "1".repeat(32));
        registered.put("currentAttemptId", ATTEMPT); registered.put("producerAttemptId", "c".repeat(32));
        registered.put("scopeBindingHash", CanonicalJsonV3.hash(json.valueToTree(caller.parent()))); body.set("registeredRun", registered);
        body.put("callerRequestRaw", Base64.getEncoder().encodeToString(requestRaw));
        body.put("callerResponseRaw", Base64.getEncoder().encodeToString(responseRaw)); body.set("callerResponseHeaders", headers);
        body.put("callerRequestNonce", CALLER_NONCE); body.set("callerBindingHash", confirmed.get("callerBindingHash"));
        body.set("authorizationPartitionHash", projection.get("authorizationPartitionHash"));
        body.put("unitRouteRaw", Base64.getEncoder().encodeToString(json.writeValueAsBytes(route)));
        ObjectNode role = safeRuntime.deepCopy(); role.put("role", "summarizer"); role.put("nodePolicyKind", "data");
        role.put("runtimeBindingHash", "a".repeat(64)); role.put("responseRawSHA256", "b".repeat(64)); body.set("roleBinding", role);
        ObjectNode lease = object(); lease.put("leaseId", "fake_lease"); lease.put("holderId", "fake_holder"); lease.put("leaseVersion", 1);
        body.set("lease", lease); body.put("expiresAt", now + 100000); body.put("observedAt", now); body.put("validUntil", now + 5000);
        body.put("verificationPhase", "dispatch"); body.putNull("originalInputVerificationId"); body.put("completionEvidence", "not_provided");
        body.put("newCallApproval", "not_provided"); body.put("jobCompletion", "not_provided"); body.putNull("logicalPlanHash");
        body.set("callObservations", json.createArrayNode()); return body;
    }

    private ObjectNode originalInput() {
        ObjectNode receipt = identity(); receipt.remove("traceId");
        receipt.put("receiptVersion", 2); receipt.put("verificationId", "fake_original_iv");
        receipt.put("attemptId", originalStep.path("entryAttemptId").asText());
        receipt.put("manifestId", "fake_manifest"); receipt.put("projectionId", "fake_original_projection");
        receipt.put("corpusViewId", "fake_corpus"); receipt.put("authorityVersion", 1);
        receipt.put("summaryNodeId", "fake_summary"); receipt.put("unitRouteHash", "6".repeat(64));
        receipt.set("stepId", originalStep.get("stepId")); receipt.set("jobStepSeq", originalStep.get("jobStepSeq"));
        receipt.put("unitKind", "piece"); receipt.put("taskInputHash", "4".repeat(64));
        receipt.put("unitParentBindingsHash", CanonicalJsonV3.hash(json.createArrayNode()));
        receipt.put("modelInputSemanticHash", "a".repeat(64)); receipt.put("inputProofDigest", "b".repeat(64));
        receipt.put("stableSourceRefsCount", 1); receipt.put("stableSourceRefsHash", "c".repeat(64));
        receipt.set("logicalInputCoverage", route.get("logicalInputCoverage"));
        receipt.set("parentReceiptDigests", json.createArrayNode()); receipt.put("outputSchemaVersion", "wb-summary-1");
        receipt.put("cacheEligible", false); receipt.putNull("cacheKey");
        receipt.put("issuedAt", now - 600000); receipt.put("expiresAt", now - 480000);
        receipt.put("receiptSignature", crypto.sign("WBI1", receipt, "receiptSignature"));
        return receipt;
    }

    private ObjectNode completion() throws IOException {
        long accepted = originalReceipt.path("issuedAt").asLong() + 20;
        ObjectNode input = identity(); input.set("attemptId", originalReceipt.get("attemptId"));
        input.put("traceId", "fake_original_trace"); input.put("callerKind", "node");
        input.set("scope", json.valueToTree(caller.caller().scope())); input.put("manifestId", "fake_manifest");
        input.put("projectionId", "fake_original_projection"); input.put("verificationPhase", "dispatch");
        input.putNull("originalInputVerificationId"); input.set("stepContext", originalStep);
        input.set("summaryNodeId", originalReceipt.get("summaryNodeId")); input.set("unitRouteHash", originalReceipt.get("unitRouteHash"));
        byte[] requestRaw = json.writeValueAsBytes(input);
        ObjectNode response = object().put("verificationPhase", "dispatch");
        response.set("receipt", originalReceipt); response.putNull("completionPermit");
        byte[] responseRaw = json.writeValueAsBytes(response);
        String timestamp = Long.toString(accepted), requestNonce = "original_input_nonce_0001", responseNonce = "original_input_response_nonce_0001";
        String path = "/internal/agent/workbench/summary-input/verify";
        String signed = String.join("\n", "WBSR1", "200", path, requestNonce, CanonicalJsonV3.sha256(requestRaw), timestamp,
            responseNonce, WorkbenchCrypto.sha("workbench-input-verification"), "7", "fake_original_trace",
            CanonicalJsonV3.sha256(responseRaw)) + "\n";
        ObjectNode headers = object(); headers.put("x-workbench-metadata-timestamp", timestamp);
        headers.put("x-workbench-metadata-nonce", responseNonce); headers.put("x-workbench-metadata-audience", "workbench-input-verification");
        headers.put("x-workbench-metadata-signature", hmac(signed));
        ObjectNode witness = object(); witness.put("witnessVersion", 1); witness.put("statusCode", 200); witness.put("path", path);
        witness.put("requestNonce", requestNonce); witness.put("requestRawSHA256", CanonicalJsonV3.sha256(requestRaw));
        witness.put("actorUserId", 7); witness.put("traceId", "fake_original_trace");
        witness.put("responseRaw", Base64.getEncoder().encodeToString(responseRaw));
        witness.put("responseRawSHA256", CanonicalJsonV3.sha256(responseRaw)); witness.set("responseHeaders", headers);
        ObjectNode result = object(); result.put("kind", "ModelResponse"); result.put("text", "Explicit fake ordinary response");
        result.set("toolCalls", json.createArrayNode()); result.put("finishReason", "stop"); result.putNull("errorCode"); result.put("endKind", "eof");
        ObjectNode ack = object(); ack.put("provider", "fake_provider"); ack.put("outcome", "accepted");
        ack.put("observed_at_ms", accepted + 30); ack.putNull("request_id"); ack.put("http_status", 200);
        ack.put("response_observation", "http_response");
        ObjectNode closure = object(); closure.put("stream_closed", true); closure.put("connection_closed", true); closure.put("cleanup_failed", false);
        ObjectNode closed = object(); closed.put("evidenceVersion", 1); closed.put("state", "closed_candidate"); closed.putNull("reason");
        closed.put("bindingId", "f".repeat(32)); closed.set("originalInputVerificationId", originalReceipt.get("verificationId"));
        closed.set("originalReceipt", originalReceipt.deepCopy()); closed.set("originalStepContext", originalStep.deepCopy());
        closed.put("producerAttemptId", "c".repeat(32)); closed.set("modelAttemptId", originalReceipt.get("attemptId"));
        closed.put("runtimeCallId", "1"); closed.put("inputFingerprint", "e".repeat(64)); closed.put("modelInputFingerprint", "e".repeat(64));
        closed.put("inputAcceptedAt", accepted); closed.put("modelClaimedAt", accepted + 10); closed.put("modelBoundAt", accepted + 10);
        closed.put("modelSendEnteredAt", accepted + 20); closed.put("modelEndedAt", accepted + 50); closed.put("modelResultObservedAt", accepted + 60);
        closed.set("providerAck", ack); closed.set("transportClosure", closure); closed.set("modelResult", result);
        closed.put("modelResultHash", CanonicalJsonV3.hash(result)); closed.put("modelResultKind", "ModelResponse");
        closed.put("finishReason", "stop"); closed.put("sourceNamespacesHash", CanonicalJsonV3.hash(object()));
        closed.set("inputWitness", witness); closed.put("newCallApproval", "not_provided"); return closed;
    }

    private ObjectNode closed(ObjectNode body) { return (ObjectNode)body.get("completionEvidence"); }
    private ObjectNode witness(ObjectNode body) { return (ObjectNode)closed(body).get("inputWitness"); }

    private void expect(Vector vector) {
        fakeHttp.verify();
        fakeHttp.reset();
        fakeHttp.expect(requestTo(BASE + PATH)).andExpect(method(HttpMethod.POST))
            .andRespond(request -> response((MockClientHttpRequest)request, vector));
    }

    private MockClientHttpResponse response(MockClientHttpRequest request, Vector vector) throws IOException {
        httpCalls.incrementAndGet(); assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        byte[] requestRaw = request.getBodyAsBytes(); var inbound = request.getHeaders(); String queryNonce = inbound.getFirst("X-Internal-Nonce");
        assertEquals("Bearer " + TOKEN, inbound.getFirst("Authorization"));
        assertEquals("nexus-chat-backend", inbound.getFirst("X-Internal-Service"));
        assertEquals("workbench-ledger", inbound.getFirst("X-Internal-Audience"));
        String wb2 = String.join("\n", "WB2", "POST", PATH, inbound.getFirst("X-Internal-Timestamp"), queryNonce,
            WorkbenchCrypto.sha("workbench-ledger"), "7", "fake_trace", CanonicalJsonV3.sha256(requestRaw)) + "\n";
        assertEquals(hmac(wb2), inbound.getFirst("X-Internal-Signature"));
        ObjectNode body = mirror(); body.put("requestNonce", queryNonce);
        switch (vector) {
            case CALLER_QUERY_NONCE -> body.put("callerRequestNonce", queryNonce);
            case CALLER_LEASE_NONCE -> body.put("callerRequestNonce", "lease_request_nonce_0001");
            case CALLER_RESPONSE_NONCE -> body.put("callerRequestNonce", CALLER_RESPONSE_NONCE);
            case CALLER_RAW -> body.put("callerResponseRaw", Base64.getEncoder().encodeToString("{}".getBytes(StandardCharsets.UTF_8)));
            case ACTOR -> ((ObjectNode)body.get("registeredRun")).put("actorUserId", 8);
            case SCOPE -> ((ObjectNode)body.get("registeredRun")).put("scopeBindingHash", "f".repeat(64));
            case STORE -> ((ObjectNode)body.get("registeredRun")).put("storeId", "foreign_store");
            case ATTEMPT -> ((ObjectNode)body.get("registeredRun")).put("currentAttemptId", "e".repeat(32));
            case EPOCH -> ((ObjectNode)body.get("stepContext")).put("epoch", 2);
            case LEASE -> ((ObjectNode)body.get("lease")).put("leaseVersion", 2);
            case ROLE -> ((ObjectNode)body.get("roleBinding")).put("role", "coordinator");
            case ROLE_PROFILE -> ((ObjectNode)body.get("roleBinding")).put("profileId", 42);
            case ROLE_POLICY -> ((ObjectNode)body.get("roleBinding")).put("nodePolicyKind", "system");
            case EXPIRED -> body.put("expiresAt", now);
            case STATE -> body.put("state", "entered");
            case UNKNOWN -> body.set("callObservations", json.createArrayNode().add(object().put("state", "unknown")));
            default -> {}
        }
        if (completionEnabled) {
            body.set("completionEvidence", completion());
            if (completionChanges != null) completionChanges.accept(body);
        }
        int status = vector == Vector.SIGNED_ERROR ? 409 : 200;
        if (vector == Vector.SIGNED_ERROR) body = object().put("reason", "workbench_step_not_current");
        byte[] raw = json.writeValueAsBytes(body);
        if (vector == Vector.BODY_BOUNDARY || vector == Vector.BODY_TOO_LARGE) {
            int length = vector == Vector.BODY_BOUNDARY ? 32768 : 32769;
            byte[] padded = Arrays.copyOf(raw, length); Arrays.fill(padded, raw.length, padded.length, (byte)32); raw = padded;
        }
        String audience = vector == Vector.AUDIENCE ? "wrong-audience" : "workbench-step-evidence";
        String timestamp = Long.toString(vector == Vector.TIME ? now - 300001 : now), nonce = "query_response_nonce_0001";
        String path = vector == Vector.PATH ? "/wrong" : PATH, requestNonce = vector == Vector.NONCE ? CALLER_NONCE : queryNonce;
        String signature = hmac(String.join("\n", "WBSR1", Integer.toString(status), path, requestNonce, CanonicalJsonV3.sha256(requestRaw),
            timestamp, nonce, WorkbenchCrypto.sha(audience), "7", "fake_trace", CanonicalJsonV3.sha256(raw)) + "\n");
        if (vector == Vector.RAW) raw = "{}".getBytes(StandardCharsets.UTF_8);
        MockClientHttpResponse response = new MockClientHttpResponse(raw, vector == Vector.STATUS ? HttpStatus.CONFLICT : HttpStatus.valueOf(status));
        response.getHeaders().setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        response.getHeaders().set("X-Workbench-Metadata-Timestamp", timestamp); response.getHeaders().set("X-Workbench-Metadata-Nonce", nonce);
        response.getHeaders().set("X-Workbench-Metadata-Audience", audience); response.getHeaders().set("X-Workbench-Metadata-Signature", signature);
        if (vector == Vector.HEADER_BOUNDARY || vector == Vector.HEADERS_TOO_LARGE) {
            int bytes = 0;
            for (var header : response.getHeaders().entrySet()) for (String value : header.getValue())
                bytes += header.getKey().getBytes(StandardCharsets.UTF_8).length + value.getBytes(StandardCharsets.UTF_8).length + 4;
            response.getHeaders().set("X-Padding", "x".repeat(32768 - bytes - 13 + (vector == Vector.HEADERS_TOO_LARGE ? 1 : 0)));
        }
        return response;
    }

    @Test void closedA1WithExpiredDispatchWindowAllowsFreshA2CompletionOnly() {
        completionEnabled = true; byte[] originalBytes = CanonicalJsonV3.bytes(originalReceipt);
        assertTrue(originalReceipt.path("expiresAt").asLong() < now);
        expect(Vector.OK); service.requireApprovedRouteStep(caller, route, step);
        service.requireInputPhase(caller, "completion", originalReceipt.deepCopy(), step);
        assertArrayEquals(originalBytes, CanonicalJsonV3.bytes(originalReceipt));
        assertEquals(1, httpCalls.get());
        assertTrue(assertThrows(AgentException.class, () -> service.requireInputPhase(caller, "dispatch", originalReceipt, step))
            .getMessage().contains("workbench_new_call_approval_not_provided"));
    }

    @Test void parsedProtocolAckWithUnknownHttpMetadataAllowsCompletion() {
        completionEnabled = true;
        completionChanges = body -> {
            ObjectNode ack = (ObjectNode)closed(body).get("providerAck");
            ack.put("response_observation", "sdk_protocol"); ack.putNull("http_status"); ack.putNull("request_id");
        };
        expect(Vector.OK); service.requireApprovedRouteStep(caller, route, step);
        service.requireInputPhase(caller, "completion", originalReceipt, step); assertEquals(1, httpCalls.get());
    }

    @Test void legacyAckAndMissingOrUnknownClosedEvidenceRemainPreciseRefusals() {
        completionEnabled = true;
        for (java.util.function.Consumer<ObjectNode> change : List.<java.util.function.Consumer<ObjectNode>>of(
                body -> ((ObjectNode)closed(body).get("providerAck")).putNull("response_observation"),
                body -> closed(body).put("state", "unknown").put("reason", "workbench_provider_ack_not_observed"),
                body -> body.put("completionEvidence", "not_provided"))) {
            completionChanges = change; expect(Vector.OK); service.requireApprovedRouteStep(caller, route, step);
            assertThrows(AgentException.class, () -> service.requireInputPhase(caller, "completion", originalReceipt, step));
        }
    }

    @Test void completionRejectsOriginalNonceRawIdentityStepInputAckClosureAndResultTampering() {
        completionEnabled = true;
        for (java.util.function.Consumer<ObjectNode> change : List.<java.util.function.Consumer<ObjectNode>>of(
                body -> witness(body).set("requestNonce", body.get("requestNonce")),
                body -> witness(body).put("requestNonce", "fake_execute_lease_nonce"),
                body -> witness(body).set("requestNonce", witness(body).path("responseHeaders").get("x-workbench-metadata-nonce")),
                body -> witness(body).put("requestRawSHA256", "0".repeat(64)),
                body -> witness(body).put("responseRawSHA256", "0".repeat(64)),
                body -> witness(body).put("responseRaw", Base64.getEncoder().encodeToString("{}".getBytes(StandardCharsets.UTF_8))),
                body -> witness(body).put("statusCode", 503),
                body -> witness(body).put("path", "/wrong"),
                body -> witness(body).put("actorUserId", 8),
                body -> witness(body).put("traceId", "foreign_original_trace"),
                body -> ((ObjectNode)witness(body).get("responseHeaders")).put("x-workbench-metadata-audience", "workbench-source-receipt"),
                body -> ((ObjectNode)witness(body).get("responseHeaders")).put("x-workbench-metadata-signature", "0".repeat(64)),
                body -> ((ObjectNode)witness(body).get("responseHeaders")).put("x-workbench-metadata-timestamp", Long.toString(now + 300001)),
                body -> closed(body).put("originalInputVerificationId", "foreign_iv"),
                body -> closed(body).put("bindingId", ""),
                body -> closed(body).put("runtimeCallId", ""),
                body -> closed(body).put("modelInputFingerprint", "0".repeat(64)),
                body -> closed(body).put("modelAttemptId", ATTEMPT),
                body -> closed(body).put("producerAttemptId", "0".repeat(32)),
                body -> ((ObjectNode)closed(body).get("originalStepContext")).put("epoch", 2),
                body -> ((ObjectNode)closed(body).get("originalReceipt")).put("receiptSignature", "0".repeat(64)),
                body -> ((ObjectNode)closed(body).get("originalReceipt")).put("modelInputSemanticHash", "0".repeat(64)),
                body -> ((ObjectNode)closed(body).get("originalReceipt")).put("inputProofDigest", "0".repeat(64)),
                body -> ((ObjectNode)closed(body).get("originalReceipt")).put("stableSourceRefsHash", "0".repeat(64)),
                body -> closed(body).put("modelSendEnteredAt", now),
                body -> ((ObjectNode)closed(body).get("providerAck")).put("observed_at_ms", now),
                body -> closed(body).putNull("providerAck"),
                body -> ((ObjectNode)closed(body).get("providerAck")).putNull("http_status"),
                body -> ((ObjectNode)closed(body).get("providerAck")).put("http_status", 403),
                body -> ((ObjectNode)closed(body).get("transportClosure")).put("stream_closed", false),
                body -> ((ObjectNode)closed(body).get("transportClosure")).put("connection_closed", false),
                body -> ((ObjectNode)closed(body).get("transportClosure")).put("cleanup_failed", true),
                body -> closed(body).putNull("modelEndedAt"),
                body -> ((ObjectNode)closed(body).get("modelResult")).put("endKind", "interrupted"),
                body -> ((ObjectNode)closed(body).get("modelResult")).put("errorCode", "TIMEOUT"),
                body -> ((ObjectNode)closed(body).get("modelResult")).put("kind", "SummaryResultRef"),
                body -> closed(body).put("modelResultHash", "0".repeat(64)))) {
            completionChanges = change; expect(Vector.OK); service.requireApprovedRouteStep(caller, route, step);
            assertThrows(AgentException.class, () -> service.requireInputPhase(caller, "completion", originalReceipt, step));
        }
    }

    @Test void specificClosedCallDoesNotTreatAnotherCallInflightAsItsOwnCompletion() {
        completionEnabled = true;
        completionChanges = body -> body.set("callObservations", json.createArrayNode().add(object()
            .put("callId", "another_agent_call").put("attemptId", ATTEMPT).put("state", "inflight")));
        expect(Vector.OK); service.requireApprovedRouteStep(caller, route, step);
        service.requireInputPhase(caller, "completion", originalReceipt, step);
        int requests = httpCalls.get(), queries = sqlCalls.get();
        try {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            assertThrows(IllegalStateException.class, () -> service.requireInputPhase(caller, "completion", originalReceipt, step));
            assertEquals(requests, httpCalls.get()); assertEquals(queries, sqlCalls.get());
        } finally { TransactionSynchronizationManager.setActualTransactionActive(false); }
    }

    @Test void firstDispatchUsesSignedQueryAndOriginalCallerNonce() {
        expect(Vector.OK); service.requireApprovedRouteStep(caller, route, step);
        service.requireInputPhase(caller, "dispatch", null, step); assertEquals(1, httpCalls.get());
    }

    @Test void nonceRawIdentityScopeStoreEpochLeaseAndExpiryTamperingReject() {
        for (Vector vector : List.of(Vector.RAW, Vector.STATUS, Vector.PATH, Vector.AUDIENCE, Vector.NONCE, Vector.TIME,
                Vector.CALLER_QUERY_NONCE, Vector.CALLER_LEASE_NONCE, Vector.CALLER_RESPONSE_NONCE, Vector.CALLER_RAW,
                Vector.ACTOR, Vector.SCOPE, Vector.STORE, Vector.ATTEMPT, Vector.EPOCH, Vector.LEASE, Vector.EXPIRED, Vector.STATE,
                Vector.ROLE, Vector.ROLE_PROFILE, Vector.ROLE_POLICY)) {
            expect(vector); assertThrows(AgentException.class, () -> service.requireApprovedRouteStep(caller, route, step), vector.name());
        }
    }

    @Test void completionAndSealedDispatchDoNotInventClosedOrReplayApproval() {
        expect(Vector.OK); service.requireApprovedRouteStep(caller, route, step);
        assertTrue(assertThrows(AgentException.class, () -> service.requireInputPhase(caller, "completion", object(), step))
            .getMessage().contains("workbench_completion_evidence_not_provided"));
        assertTrue(assertThrows(AgentException.class, () -> service.requireInputPhase(caller, "dispatch", object(), step))
            .getMessage().contains("workbench_new_call_approval_not_provided"));
    }

    @Test void unknownCallCannotBeBlindlyRedispatched() {
        expect(Vector.UNKNOWN); service.requireApprovedRouteStep(caller, route, step);
        assertTrue(assertThrows(AgentException.class, () -> service.requireInputPhase(caller, "dispatch", null, step))
            .getMessage().contains("workbench_call_unknown"));
    }

    @Test void jobObservationInsideTransactionIsLocalAndNeverManufacturesCompletion() {
        expect(Vector.OK); service.requireApprovedRouteStep(caller, route, step);
        int requests = httpCalls.get(), queries = sqlCalls.get();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        assertFalse(service.jobCompletionObserved(caller, object()));
        assertThrows(IllegalStateException.class, () -> service.requireApprovedRouteStep(caller, route, step));
        assertEquals(requests, httpCalls.get()); assertEquals(queries, sqlCalls.get());
    }

    @Test void signedLifecycleFailureKeepsExactReason() {
        expect(Vector.SIGNED_ERROR);
        assertTrue(assertThrows(AgentException.class, () -> service.requireApprovedRouteStep(caller, route, step))
            .getMessage().contains("workbench_step_not_current"));
    }

    @Test void responseBodyAndHeaderLimitsAreInclusiveAndBounded() {
        for (Vector vector : List.of(Vector.BODY_BOUNDARY, Vector.HEADER_BOUNDARY)) {
            expect(vector); service.requireApprovedRouteStep(caller, route, step);
        }
        for (Vector vector : List.of(Vector.BODY_TOO_LARGE, Vector.HEADERS_TOO_LARGE)) {
            expect(vector); assertThrows(AgentException.class, () -> service.requireApprovedRouteStep(caller, route, step));
        }
    }

    @Test void requestHeaderOverflowIsRejectedBeforeFakeHttp() {
        WorkbenchLedgerRpc oversized = new WorkbenchLedgerRpc(fakeDb, crypto, BASE, "x".repeat(32768));
        ReflectionTestUtils.setField(oversized, "http", fakeClient);
        assertThrows(AgentException.class, () -> oversized.metadata(PATH, identity()));
        assertEquals(0, httpCalls.get());
    }
}
