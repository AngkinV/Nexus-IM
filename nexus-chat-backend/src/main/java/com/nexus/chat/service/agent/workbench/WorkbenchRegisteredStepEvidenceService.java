package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

@Service
public final class WorkbenchRegisteredStepEvidenceService implements WorkbenchRuntimePorts.StepEvidence {
    private static final String QUERY_PATH = "/v1/agent/workbench/steps/query";
    private static final String CALLER_PATH = "/internal/agent/workbench/caller/validate";
    private record Mirror(String ownerKey, String stepKey, String bodyJson, long validUntil) {}
    private final WorkbenchStateRepository db;
    private final WorkbenchCrypto crypto;
    private final WorkbenchLedgerRpc rpc;
    private final WorkbenchResourceGuard guard;
    private final Map<String, Mirror> mirrors = new HashMap<>();

    public WorkbenchRegisteredStepEvidenceService(WorkbenchStateRepository db, WorkbenchCrypto crypto,
            WorkbenchLedgerRpc rpc, WorkbenchResourceGuard guard) {
        this.db = db;
        this.crypto = crypto;
        this.rpc = rpc;
        this.guard = guard;
    }

    private ObjectNode identity(WorkbenchResourceGuard.Context caller) {
        ObjectNode identity = db.mapper().createObjectNode();
        identity.put("actorUserId", caller.caller().actorUserId());
        identity.put("sessionId", caller.caller().sessionId());
        identity.put("runId", caller.caller().runId());
        identity.put("attemptId", caller.caller().attemptId());
        identity.put("agentId", caller.caller().agentId());
        identity.put("nodeId", caller.caller().nodeId());
        identity.put("traceId", caller.caller().traceId());
        return identity;
    }

    private String ownerKey(WorkbenchResourceGuard.Context caller) {
        ObjectNode owner = identity(caller);
        owner.set("scope", db.mapper().valueToTree(caller.caller().scope()));
        owner.set("projection", caller.projection());
        owner.set("authorityVersion", caller.authority().get("authorityVersion"));
        owner.set("acceptedLedgerRoute", caller.authority().path("workbenchRun").get("acceptedLedgerRoute"));
        return CanonicalJsonV3.hash(owner);
    }

    private static AgentException unavailable(String reason) {
        return new AgentException(WorkbenchReason.code("caller_not_ready"), reason,
            Map.of("reason", reason, "retryable", false, "counted", false));
    }

    private static void outsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("WB step evidence RPC must be outside Java owner transaction");
    }

    private byte[] raw(JsonNode value) {
        try {
            byte[] raw = Base64.getDecoder().decode(WorkbenchJson.text(value, 43692, "input_proof_mismatch"));
            if (raw.length > 32768) throw WorkbenchException.fail("body_too_large");
            return raw;
        } catch (IllegalArgumentException invalid) {
            throw WorkbenchException.fail("internal_signature_invalid");
        }
    }

    @Override
    public WorkbenchRuntimePorts.StepLeaseFence requireApprovedRouteStep(WorkbenchResourceGuard.Context caller, ObjectNode routeBinding, ObjectNode stepContext) {
        outsideTransaction();
        if (!"data".equals(caller.kind())) throw WorkbenchException.fail("control_access_denied");
        ObjectNode accepted = WorkbenchJson.object(caller.authority().path("workbenchRun").get("acceptedLedgerRoute"), "bootstrap_incomplete");
        ObjectNode request = identity(caller);
        request.set("scope", db.mapper().valueToTree(caller.caller().scope()));
        request.set("storeIdentity", accepted.get("storeIdentity"));
        request.set("ledgerOwnerId", accepted.get("ledgerOwnerId"));
        request.set("manifestId", caller.authority().get("manifestId"));
        request.set("projectionId", caller.projection().get("projectionId"));
        request.set("summaryNodeId", routeBinding.get("summaryNodeId"));
        request.set("unitRouteHash", routeBinding.get("unitRouteHash"));
        request.set("stepContext", stepContext);
        WorkbenchLedgerRpc.Response response = rpc.metadata(QUERY_PATH, request);
        ObjectNode body = response.body();
        guard.recheck(caller, "summary-input.verify");
        long now = db.now();
        if (!"approved_input".equals(body.path("state").asText())) throw unavailable("workbench_step_not_approved");
        WorkbenchJson.integer(body.get("evidenceVersion"), 1, 1, "input_proof_mismatch");
        WorkbenchJson.same(stepContext, body.get("stepContext"), "input_proof_mismatch");
        long expiresAt = WorkbenchJson.integer(body.get("expiresAt"), now + 1, Long.MAX_VALUE, "caller_context_expired");
        WorkbenchJson.integer(body.get("observedAt"), now - 300000, now + 300000, "internal_signature_invalid");
        long validUntil = WorkbenchJson.integer(body.get("validUntil"), now + 1, expiresAt, "caller_context_expired");
        ObjectNode registered = WorkbenchJson.object(body.get("registeredRun"), "input_proof_mismatch");
        for (String field : new String[]{"actorUserId", "sessionId", "runId", "invokeTraceId", "ledgerOwnerId"})
            WorkbenchJson.same(accepted.get(field), registered.get(field), "input_proof_mismatch");
        WorkbenchJson.same(accepted.path("storeIdentity").get("storeId"), registered.get("storeId"), "input_proof_mismatch");
        WorkbenchJson.same(request.get("attemptId"), registered.get("currentAttemptId"), "caller_retired");
        if (!CanonicalJsonV3.hash(db.mapper().valueToTree(caller.parent())).equals(registered.path("scopeBindingHash").asText()))
            throw WorkbenchException.fail("projection_scope_denied");
        WorkbenchJson.id(registered.get("producerAttemptId"));

        byte[] requestRaw = raw(body.get("callerRequestRaw")), responseRaw = raw(body.get("callerResponseRaw"));
        ObjectNode headers = WorkbenchJson.object(body.get("callerResponseHeaders"), "internal_signature_invalid");
        WorkbenchJson.exact(headers, "x-workbench-metadata-timestamp", "x-workbench-metadata-nonce",
            "x-workbench-metadata-audience", "x-workbench-metadata-signature");
        String timestamp = WorkbenchJson.text(headers.get("x-workbench-metadata-timestamp"), 19, "internal_signature_invalid");
        String responseNonce = WorkbenchJson.text(headers.get("x-workbench-metadata-nonce"), 128, "internal_signature_invalid");
        String requestNonce = WorkbenchJson.text(body.get("callerRequestNonce"), 128, "internal_signature_invalid");
        if (!timestamp.matches("[1-9][0-9]{0,18}") || !responseNonce.matches("[A-Za-z0-9_-]{16,128}")
                || !requestNonce.matches("[A-Za-z0-9_-]{16,128}")
                || !"workbench-source-receipt".equals(headers.path("x-workbench-metadata-audience").asText()))
            throw WorkbenchException.fail("internal_signature_invalid");
        long issuedAt;
        try { issuedAt = Long.parseLong(timestamp); }
        catch (NumberFormatException invalid) { throw WorkbenchException.fail("internal_signature_invalid"); }
        if (issuedAt < now - 300000 || issuedAt > now + 300000) throw WorkbenchException.fail("internal_signature_invalid");
        String signed = String.join("\n", "WBSR1", "200", CALLER_PATH, requestNonce, CanonicalJsonV3.sha256(requestRaw),
            timestamp, responseNonce, WorkbenchCrypto.sha("workbench-source-receipt"),
            Long.toString(caller.caller().actorUserId()), caller.caller().traceId(), CanonicalJsonV3.sha256(responseRaw)) + "\n";
        if (!WorkbenchCrypto.equal(WorkbenchJson.hash(headers.get("x-workbench-metadata-signature")),
                crypto.hmac(signed.getBytes(StandardCharsets.UTF_8)))) throw WorkbenchException.fail("internal_signature_invalid");
        ObjectNode originalCaller = WorkbenchJson.parse(db.mapper(), requestRaw);
        ObjectNode confirmed = WorkbenchJson.parse(db.mapper(), responseRaw);
        WorkbenchJson.same(identity(caller), confirmed.get("echoCaller"), "caller_identity_mismatch");
        for (String field : new String[]{"actorUserId", "sessionId", "runId", "attemptId", "agentId", "nodeId", "traceId",
                "scope", "manifestId", "projectionId"})
            WorkbenchJson.same(request.get(field), originalCaller.get(field), "caller_identity_mismatch");
        if (!"node".equals(originalCaller.path("callerKind").asText()) || !confirmed.path("valid").asBoolean()
                || !"node".equals(confirmed.path("callerKind").asText()) || !"data".equals(confirmed.path("permitKind").asText()))
            throw WorkbenchException.fail("control_access_denied");
        WorkbenchJson.same(confirmed.get("callerBindingHash"), body.get("callerBindingHash"), "caller_identity_mismatch");
        WorkbenchJson.same(confirmed.get("authorizationPartitionHash"), body.get("authorizationPartitionHash"), "projection_scope_denied");
        WorkbenchJson.same(confirmed.get("authorizationPartitionHash"), caller.projection().get("authorizationPartitionHash"), "projection_scope_denied");
        WorkbenchJson.same(confirmed.get("authorityVersion"), caller.authority().get("authorityVersion"), "caller_retired");
        for (String field : new String[]{"projectionId", "projectionVersion", "corpusViewId", "corpusVersion"})
            WorkbenchJson.same(confirmed.get(field), caller.projection().get(field), "projection_scope_denied");
        if (expiresAt > confirmed.path("expiresAt").asLong()) throw WorkbenchException.fail("caller_context_expired");

        ObjectNode originalRoute = WorkbenchJson.parse(db.mapper(), raw(body.get("unitRouteRaw")));
        crypto.verifySigned("WBSQ1", originalRoute, "routeSignature");
        ObjectNode originalDefinition = originalRoute.deepCopy(), currentDefinition = routeBinding.deepCopy();
        for (String field : new String[]{"issuedAt", "expiresAt", "routeSignature"}) {
            originalDefinition.remove(field);
            currentDefinition.remove(field);
        }
        WorkbenchJson.same(originalDefinition, currentDefinition, "input_proof_mismatch");
        if (expiresAt > originalRoute.path("expiresAt").asLong()) throw WorkbenchException.fail("caller_context_expired");
        WorkbenchJson.same(stepContext.get("inputVersion"), originalRoute.get("unitRouteHash"), "input_proof_mismatch");
        WorkbenchJson.same(stepContext.get("entryAttemptId"), request.get("attemptId"), "caller_retired");

        var projection = db.row("SELECT safe_runtime_json FROM agent_workbench_node_projection WHERE projection_id=? AND actor_user_id=? AND run_id=? AND attempt_id=? AND runtime_node_id=? AND state='active' AND expires_at>NOW(3)",
            caller.projection().path("projectionId").asText(), caller.caller().actorUserId(), caller.caller().runId(),
            caller.caller().attemptId(), caller.caller().nodeId());
        if (projection == null) throw WorkbenchException.fail("projection_scope_denied");
        ObjectNode safeRuntime = db.tree(projection.get("safe_runtime_json"));
        ObjectNode role = WorkbenchJson.object(body.get("roleBinding"), "input_proof_mismatch");
        for (String field : new String[]{"nodeId", "profileId", "profileVersion", "promptSha256", "skillsHash", "taskInputHash", "configHash", "nodePolicyKind"})
            WorkbenchJson.same(safeRuntime.get(field), role.get(field), "task_params_mismatch");
        if (!caller.caller().agentId().equals(role.path("role").asText()))
            throw WorkbenchException.fail("caller_identity_mismatch");
        WorkbenchJson.hash(role.get("runtimeBindingHash"));
        WorkbenchJson.hash(role.get("responseRawSHA256"));
        ObjectNode lease = WorkbenchJson.object(body.get("lease"), "lease_lost");
        String leaseId = WorkbenchJson.id(lease.get("leaseId"));
        String holderId = WorkbenchJson.text(lease.get("holderId"), 128, "lease_lost");
        long leaseVersion = WorkbenchJson.integer(lease.get("leaseVersion"), 1, Long.MAX_VALUE, "lease_lost");
        String ownerTokenHash = WorkbenchJson.hash(lease.get("ownerTokenHash"), "lease_lost");
        var row = db.row("SELECT lease_id,holder_id,lease_version,owner_token_hash,CAST(UNIX_TIMESTAMP(expires_at)*1000 AS UNSIGNED) AS expires_ms FROM agent_workbench_lease WHERE lease_id=? AND holder_id=? AND lease_version=? AND owner_token_hash=? AND manifest_id=? AND actor_user_id=? AND run_id=? AND attempt_id=? AND kind='execute' AND state='active' AND expires_at>NOW(3)",
            leaseId, holderId, leaseVersion, ownerTokenHash, caller.authority().path("manifestId").asText(), caller.caller().actorUserId(), caller.caller().runId(), caller.caller().attemptId());
        if (row == null) throw WorkbenchException.fail("lease_lost");
        long leaseExpiresAt = WorkbenchResourceGuard.number(row.get("expires_ms"));
        if (expiresAt > leaseExpiresAt) throw WorkbenchException.fail("lease_lost");
        long validFenceUntil = Math.min(Math.min(validUntil, leaseExpiresAt), now + 5000);
        String ownerKey = ownerKey(caller), stepKey = CanonicalJsonV3.hash(stepContext);
        synchronized (mirrors) {
            mirrors.values().removeIf(mirror -> mirror.validUntil() <= now);
            String key = ownerKey + stepKey;
            if (!mirrors.containsKey(key) && mirrors.size() >= 256) throw unavailable("workbench_step_mirror_capacity");
            mirrors.put(key, new Mirror(ownerKey, stepKey, db.encode(body), validFenceUntil));
        }
        return new WorkbenchRuntimePorts.StepLeaseFence(
            WorkbenchJson.id(registered.get("storeId")), WorkbenchJson.id(registered.get("ledgerOwnerId")),
            leaseId, holderId, leaseVersion, ownerTokenHash, leaseExpiresAt, expiresAt, now, validFenceUntil);
    }

    private ObjectNode currentMirror(WorkbenchResourceGuard.Context caller, ObjectNode stepContext) {
        synchronized (mirrors) {
            Mirror mirror = mirrors.get(ownerKey(caller) + CanonicalJsonV3.hash(stepContext));
            if (mirror == null || mirror.validUntil() <= System.currentTimeMillis()) throw unavailable("workbench_step_mirror_not_provided");
            return WorkbenchJson.parse(db.mapper(), mirror.bodyJson().getBytes(StandardCharsets.UTF_8));
        }
    }

    @Override
    public void requireInputPhase(WorkbenchResourceGuard.Context caller, String phase, ObjectNode originalReceipt, ObjectNode stepContext) {
        outsideTransaction();
        ObjectNode mirror = currentMirror(caller, stepContext);
        if ("completion".equals(phase)) {
            JsonNode supplied = mirror.get("completionEvidence");
            if (supplied == null || !supplied.isObject()) throw unavailable("workbench_completion_evidence_not_provided");
            ObjectNode closed = (ObjectNode)supplied;
            if (!"closed_candidate".equals(closed.path("state").asText()))
                throw unavailable(WorkbenchJson.text(closed.get("reason"), 128, "input_proof_mismatch"));
            WorkbenchJson.integer(closed.get("evidenceVersion"), 1, 1, "input_proof_mismatch");
            if (originalReceipt == null) throw WorkbenchException.fail("input_proof_mismatch");
            crypto.verifySigned("WBI1", originalReceipt, "receiptSignature");
            WorkbenchJson.same(originalReceipt, closed.get("originalReceipt"), "input_proof_mismatch");
            WorkbenchJson.integer(originalReceipt.get("receiptVersion"), 2, 2, "input_proof_mismatch");
            WorkbenchJson.same(originalReceipt.get("verificationId"), closed.get("originalInputVerificationId"), "input_proof_mismatch");
            WorkbenchJson.id(closed.get("bindingId"));
            WorkbenchJson.text(closed.get("runtimeCallId"), 128, "input_proof_mismatch");
            ObjectNode currentIdentity = identity(caller);
            for (String field : new String[]{"actorUserId", "sessionId", "runId", "agentId", "nodeId"})
                WorkbenchJson.same(currentIdentity.get(field), originalReceipt.get(field), "caller_identity_mismatch");
            WorkbenchJson.same(caller.authority().get("manifestId"), originalReceipt.get("manifestId"), "input_proof_mismatch");
            WorkbenchJson.same(originalReceipt.get("attemptId"), closed.get("modelAttemptId"), "input_proof_mismatch");
            WorkbenchJson.same(mirror.path("registeredRun").get("producerAttemptId"), closed.get("producerAttemptId"), "input_proof_mismatch");
            String fingerprint = WorkbenchJson.hash(closed.get("inputFingerprint"));
            if (!fingerprint.equals(WorkbenchJson.hash(closed.get("modelInputFingerprint"))))
                throw WorkbenchException.fail("input_proof_mismatch");
            ObjectNode unit = WorkbenchJson.parse(db.mapper(), raw(mirror.get("unitRouteRaw")));
            for (String field : new String[]{"summaryNodeId", "unitRouteHash"})
                WorkbenchJson.same(unit.get(field), originalReceipt.get(field), "input_proof_mismatch");
            var owned = db.row("SELECT step_context_json FROM agent_workbench_input_verification WHERE verification_id=? AND actor_user_id=? AND run_id=? AND runtime_node_id=? AND summary_node_id=? AND unit_route_hash=?",
                originalReceipt.path("verificationId").asText(), caller.caller().actorUserId(), caller.caller().runId(),
                caller.caller().nodeId(), originalReceipt.path("summaryNodeId").asText(), originalReceipt.path("unitRouteHash").asText());
            if (owned == null) throw WorkbenchException.fail("input_proof_mismatch");
            ObjectNode priorStep = db.tree(owned.get("step_context_json"));
            WorkbenchJson.same(priorStep, closed.get("originalStepContext"), "input_proof_mismatch");
            WorkbenchJson.same(priorStep.get("stepId"), originalReceipt.get("stepId"), "input_proof_mismatch");
            WorkbenchJson.same(priorStep.get("jobStepSeq"), originalReceipt.get("jobStepSeq"), "input_proof_mismatch");
            WorkbenchJson.same(priorStep.get("entryAttemptId"), originalReceipt.get("attemptId"), "input_proof_mismatch");
            WorkbenchJson.same(priorStep.get("nodeId"), originalReceipt.get("nodeId"), "input_proof_mismatch");
            WorkbenchJson.same(priorStep.get("inputVersion"), originalReceipt.get("unitRouteHash"), "input_proof_mismatch");
            WorkbenchJson.integer(priorStep.get("epoch"), 1, 9007199254740991L, "input_proof_mismatch");
            if (caller.caller().attemptId().equals(originalReceipt.path("attemptId").asText()))
                WorkbenchJson.same(stepContext, priorStep, "input_proof_mismatch");
            long issuedAt = WorkbenchJson.integer(originalReceipt.get("issuedAt"), 1, Long.MAX_VALUE - 1, "input_proof_mismatch");
            long expiresAt = WorkbenchJson.integer(originalReceipt.get("expiresAt"), issuedAt + 1, Long.MAX_VALUE, "input_proof_mismatch");
            long acceptedAt = WorkbenchJson.integer(closed.get("inputAcceptedAt"), issuedAt, expiresAt - 1, "input_proof_mismatch");
            long claimedAt = WorkbenchJson.integer(closed.get("modelClaimedAt"), acceptedAt, expiresAt - 1, "input_proof_mismatch");
            long boundAt = WorkbenchJson.integer(closed.get("modelBoundAt"), claimedAt, expiresAt - 1, "input_proof_mismatch");
            long sendAt = WorkbenchJson.integer(closed.get("modelSendEnteredAt"), boundAt, expiresAt - 1, "input_proof_mismatch");
            long observedAt = mirror.path("observedAt").asLong();
            long endedAt = WorkbenchJson.integer(closed.get("modelEndedAt"), sendAt, observedAt, "input_proof_mismatch");
            WorkbenchJson.integer(closed.get("modelResultObservedAt"), endedAt, observedAt, "input_proof_mismatch");
            ObjectNode ack = WorkbenchJson.object(closed.get("providerAck"), "input_proof_mismatch");
            String observation = ack.path("response_observation").asText();
            if (!java.util.Set.of("http_response", "sdk_protocol").contains(observation))
                throw unavailable("workbench_provider_ack_not_observed");
            WorkbenchJson.exact(ack, "provider", "outcome", "observed_at_ms", "request_id", "http_status", "response_observation");
            WorkbenchJson.text(ack.get("provider"), 256, "input_proof_mismatch");
            if (!"accepted".equals(ack.path("outcome").asText())
                    || "http_response".equals(observation) && ack.get("http_status").isNull())
                throw unavailable("workbench_provider_ack_not_accepted");
            if (!ack.get("http_status").isNull()) WorkbenchJson.integer(ack.get("http_status"), 200, 299, "input_proof_mismatch");
            if (!ack.get("request_id").isNull()) WorkbenchJson.text(ack.get("request_id"), 256, "input_proof_mismatch");
            WorkbenchJson.integer(ack.get("observed_at_ms"), sendAt, endedAt, "input_proof_mismatch");
            ObjectNode closure = WorkbenchJson.object(closed.get("transportClosure"), "input_proof_mismatch");
            WorkbenchJson.exact(closure, "stream_closed", "connection_closed", "cleanup_failed");
            WorkbenchJson.same(db.mapper().getNodeFactory().booleanNode(true), closure.get("stream_closed"), "input_proof_mismatch");
            WorkbenchJson.same(db.mapper().getNodeFactory().booleanNode(true), closure.get("connection_closed"), "input_proof_mismatch");
            WorkbenchJson.same(db.mapper().getNodeFactory().booleanNode(false), closure.get("cleanup_failed"), "input_proof_mismatch");
            ObjectNode result = WorkbenchJson.object(closed.get("modelResult"), "input_proof_mismatch");
            WorkbenchJson.exact(result, "kind", "text", "toolCalls", "finishReason", "errorCode", "endKind");
            if (!"ModelResponse".equals(closed.path("modelResultKind").asText())
                    || !"ModelResponse".equals(result.path("kind").asText())
                    || !"eof".equals(result.path("endKind").asText()) || !result.get("errorCode").isNull()
                    || !"stop".equals(result.path("finishReason").asText())
                    || !WorkbenchJson.array(result.get("toolCalls"), 0, "input_proof_mismatch").isEmpty())
                throw unavailable("workbench_model_response_incomplete");
            WorkbenchJson.text(result.get("text"), 32768, "input_proof_mismatch");
            WorkbenchJson.same(result.get("finishReason"), closed.get("finishReason"), "input_proof_mismatch");
            if (!CanonicalJsonV3.hash(result).equals(WorkbenchJson.hash(closed.get("modelResultHash"))))
                throw WorkbenchException.fail("input_proof_mismatch");
            WorkbenchJson.hash(closed.get("sourceNamespacesHash"));
            ObjectNode witness = WorkbenchJson.object(closed.get("inputWitness"), "internal_signature_invalid");
            WorkbenchJson.exact(witness, "witnessVersion", "statusCode", "path", "requestNonce", "requestRawSHA256",
                "actorUserId", "traceId", "responseRaw", "responseRawSHA256", "responseHeaders");
            WorkbenchJson.integer(witness.get("witnessVersion"), 1, 1, "internal_signature_invalid");
            WorkbenchJson.integer(witness.get("statusCode"), 200, 200, "internal_signature_invalid");
            String path = WorkbenchJson.text(witness.get("path"), 128, "internal_signature_invalid");
            if (!"/internal/agent/workbench/summary-input/verify".equals(path)) throw WorkbenchException.fail("internal_signature_invalid");
            WorkbenchJson.same(originalReceipt.get("actorUserId"), witness.get("actorUserId"), "caller_identity_mismatch");
            String requestNonce = WorkbenchJson.text(witness.get("requestNonce"), 128, "internal_signature_invalid");
            String requestHash = WorkbenchJson.hash(witness.get("requestRawSHA256"));
            String trace = WorkbenchJson.text(witness.get("traceId"), 128, "internal_signature_invalid");
            if (!requestNonce.matches("[A-Za-z0-9_-]{16,128}") || trace.contains("\n") || trace.contains("\r"))
                throw WorkbenchException.fail("internal_signature_invalid");
            byte[] responseRaw = raw(witness.get("responseRaw"));
            if (!CanonicalJsonV3.sha256(responseRaw).equals(WorkbenchJson.hash(witness.get("responseRawSHA256"))))
                throw WorkbenchException.fail("internal_signature_invalid");
            ObjectNode headers = WorkbenchJson.object(witness.get("responseHeaders"), "internal_signature_invalid");
            WorkbenchJson.exact(headers, "x-workbench-metadata-timestamp", "x-workbench-metadata-nonce",
                "x-workbench-metadata-audience", "x-workbench-metadata-signature");
            int headerBytes = 0;
            for (String name : new String[]{"x-workbench-metadata-timestamp", "x-workbench-metadata-nonce",
                    "x-workbench-metadata-audience", "x-workbench-metadata-signature"})
                headerBytes += name.getBytes(StandardCharsets.UTF_8).length
                    + WorkbenchJson.text(headers.get(name), 32768, "internal_signature_invalid").getBytes(StandardCharsets.UTF_8).length + 4;
            if (headerBytes > 32768) throw WorkbenchException.fail("body_too_large");
            String timestamp = WorkbenchJson.text(headers.get("x-workbench-metadata-timestamp"), 19, "internal_signature_invalid");
            String responseNonce = WorkbenchJson.text(headers.get("x-workbench-metadata-nonce"), 128, "internal_signature_invalid");
            if (!timestamp.matches("[1-9][0-9]{0,18}") || !responseNonce.matches("[A-Za-z0-9_-]{16,128}")
                    || !"workbench-input-verification".equals(headers.path("x-workbench-metadata-audience").asText()))
                throw WorkbenchException.fail("internal_signature_invalid");
            long responseAt;
            try { responseAt = Long.parseLong(timestamp); }
            catch (NumberFormatException invalid) { throw WorkbenchException.fail("internal_signature_invalid"); }
            if (responseAt < issuedAt || responseAt >= expiresAt || responseAt > observedAt + 300000)
                throw WorkbenchException.fail("internal_signature_invalid");
            String signed = String.join("\n", "WBSR1", "200", path, requestNonce, requestHash, timestamp, responseNonce,
                WorkbenchCrypto.sha("workbench-input-verification"), Long.toString(caller.caller().actorUserId()), trace,
                CanonicalJsonV3.sha256(responseRaw)) + "\n";
            if (!WorkbenchCrypto.equal(WorkbenchJson.hash(headers.get("x-workbench-metadata-signature")),
                    crypto.hmac(signed.getBytes(StandardCharsets.UTF_8)))) throw WorkbenchException.fail("internal_signature_invalid");
            ObjectNode response = WorkbenchJson.parse(db.mapper(), responseRaw);
            if (!"dispatch".equals(response.path("verificationPhase").asText()) || !response.path("completionPermit").isNull())
                throw WorkbenchException.fail("input_proof_mismatch");
            WorkbenchJson.same(originalReceipt, response.get("receipt"), "input_proof_mismatch");
            return;
        }
        if (!"dispatch".equals(phase)) throw WorkbenchException.fail("input_proof_mismatch");
        if (originalReceipt != null) throw unavailable("workbench_new_call_approval_not_provided");
        if (!"dispatch".equals(mirror.path("verificationPhase").asText()) || !mirror.path("originalInputVerificationId").isNull())
            throw unavailable("workbench_input_lifecycle_not_provided");
        for (JsonNode call : WorkbenchJson.array(mirror.get("callObservations"), 512, "input_proof_mismatch")) {
            if ("unknown".equals(call.path("state").asText())) throw unavailable("workbench_call_unknown");
            if ("inflight".equals(call.path("state").asText())) throw unavailable("workbench_call_inflight");
        }
    }

    @Override
    public ObjectNode requireJobCompletion(WorkbenchResourceGuard.Context caller, ObjectNode ownedLogicalPlan) {
        outsideTransaction();
        // A previous mirror locates a real owned step; it is never completion
        // authority. Fetch a fresh fixed signed query before entering owner TX.
        Mirror seed = null;
        String owner = ownerKey(caller);
        synchronized (mirrors) {
            for (Mirror candidate : mirrors.values()) if (owner.equals(candidate.ownerKey())
                    && (seed == null || candidate.validUntil() > seed.validUntil())) seed = candidate;
        }
        if (seed == null) throw unavailable("workbench_job_step_not_provided");
        ObjectNode previous = WorkbenchJson.parse(db.mapper(), seed.bodyJson().getBytes(StandardCharsets.UTF_8));
        ObjectNode route = WorkbenchJson.parse(db.mapper(), raw(previous.get("unitRouteRaw")));
        ObjectNode step = WorkbenchJson.object(previous.get("stepContext"), "input_proof_mismatch");
        requireApprovedRouteStep(caller, route, step);
        ObjectNode verified = verifiedCompletion(caller, ownedLogicalPlan);
        if (verified == null) throw unavailable("workbench_job_completion_not_provided");
        return verified;
    }

    private void requireJobUnit(WorkbenchResourceGuard.Context caller, String nodeId, ObjectNode unit, long observedAt) {
        SummaryResultMetadataVerifier.resultRef(unit.get("resultRef"));
        ObjectNode step = WorkbenchJson.object(unit.get("stepContext"), "input_proof_mismatch");
        WorkbenchJson.exact(step,"jobStepSeq","stepId","nodeId","entryPhase","inputVersion","entryAttemptId","epoch");
        WorkbenchJson.integer(step.get("jobStepSeq"),1,512,"input_proof_mismatch");
        WorkbenchJson.integer(step.get("epoch"),1,9007199254740991L,"input_proof_mismatch");
        if (!nodeId.equals(step.path("nodeId").asText()) || !"summary_unit".equals(step.path("entryPhase").asText())
                || !caller.caller().attemptId().equals(step.path("entryAttemptId").asText())
                || !caller.caller().attemptId().equals(unit.path("committerAttemptId").asText())
                || !unit.path("unitRouteHash").equals(step.get("inputVersion"))) throw WorkbenchException.fail("input_proof_mismatch");
        var saved = db.row("SELECT n.state,n.receipt_json,n.result_ref,n.logical_output_json FROM agent_workbench_summary_node n "
            + "JOIN agent_workbench_fact_view v ON v.view_id=n.corpus_view_id JOIN agent_workbench_manifest m ON m.manifest_id=v.manifest_id "
            + "WHERE n.corpus_view_id=? AND n.runtime_node_id=? AND n.summary_node_id=? AND n.unit_route_hash=? "
            + "AND m.manifest_id=? AND m.actor_user_id=? AND m.session_id=? AND m.run_id=? "
            + "AND v.state='valid' AND v.expires_at>NOW(3) AND m.state<>'deleted' AND m.expires_at>NOW(3)",
            caller.projection().path("corpusViewId").asText(),nodeId,unit.path("summaryNodeId").asText(),unit.path("unitRouteHash").asText(),
            caller.authority().path("manifestId").asText(),caller.caller().actorUserId(),caller.caller().sessionId(),caller.caller().runId());
        if (saved == null || !"complete".equals(saved.get("state")) || saved.get("receipt_json") == null)
            throw unavailable("workbench_job_java_finish_not_provided");
        ObjectNode receipt = db.tree(saved.get("receipt_json"));
        WorkbenchJson.same(db.tree(saved.get("result_ref")),unit.get("resultRef"),"summary_result_invalid");
        for (String key : new String[]{"summaryNodeId","unitRouteHash","resultRef","receiptDigest","semanticPayloadSha256",
                "coverage","logicalInputCoverage","producerAttemptId","committerAttemptId"})
            WorkbenchJson.same(receipt.get(key),unit.get(key),"summary_result_invalid");
        WorkbenchJson.same(receipt.get("callFingerprint"),unit.get("inputFingerprint"),"summary_result_invalid");
        boolean cached = "cache_hit".equals(receipt.path("producerKind").asText());
        if (!receipt.path("producerKind").asText().equals(unit.path("producerKind").asText("model_call")))
            throw WorkbenchException.fail("summary_result_invalid");
        WorkbenchJson.same(receipt.get("inputVerificationId"),unit.get("inputVerificationId"),"summary_result_invalid");
        WorkbenchJson.same(receipt.get("stableSourceRefsHash"),unit.get("sourceRefsHash"),"summary_result_invalid");
        WorkbenchJson.same(receipt.get("stableSourceRefsCount"),unit.get("sourceRefsCount"),"summary_result_invalid");
        WorkbenchJson.integer(unit.get("sourceRefsCount"),0,32768,"summary_result_invalid");
        for (String key : new String[]{"receiptDigest","semanticPayloadSha256","sourceRefsHash","inputFingerprint",
                "finishResponseSHA256"}) WorkbenchJson.hash(unit.get(key));
        ObjectNode completion = WorkbenchJson.object(receipt.get("completionVerification"),"summary_result_invalid");
        crypto.verifySigned("WBCV1",completion,"permitSignature");
        var originalRow = db.row("SELECT receipt_json FROM agent_workbench_input_verification WHERE verification_id=? AND actor_user_id=? "
            + "AND run_id=? AND runtime_node_id=? AND summary_node_id=? AND unit_route_hash=?",unit.path("inputVerificationId").asText(),
            caller.caller().actorUserId(),caller.caller().runId(),nodeId,unit.path("summaryNodeId").asText(),unit.path("unitRouteHash").asText());
        if (originalRow == null) throw unavailable("workbench_job_original_input_not_provided");
        ObjectNode original = db.tree(originalRow.get("receipt_json"));crypto.verifySigned("WBI1",original,"receiptSignature");
        for (String key : new String[]{"actorUserId","sessionId","runId","manifestId","nodeId","summaryNodeId","unitRouteHash"})
            WorkbenchJson.same(receipt.get(key),original.get(key),"input_proof_mismatch");
        WorkbenchJson.same(original.get("stepId"),step.get("stepId"),"input_proof_mismatch");
        WorkbenchJson.same(original.get("jobStepSeq"),step.get("jobStepSeq"),"input_proof_mismatch");
        WorkbenchJson.same(original.get("attemptId"),unit.get("producerAttemptId"),"input_proof_mismatch");
        JsonNode logical = saved.get("logical_output_json") == null ? db.mapper().nullNode() : db.tree(saved.get("logical_output_json"));
        WorkbenchJson.same(logical,unit.get("logicalOutput"),"summary_result_invalid");
        if (cached) {
            for (String key : new String[]{"cacheHitReceiptId", "completionVerificationId"}) {
                WorkbenchJson.same(receipt.get(key), unit.get(key), "summary_result_invalid");
                WorkbenchJson.same(receipt.get(key), completion.get(key), "summary_result_invalid");
            }
            var proof = db.row("SELECT response_json FROM agent_workbench_operation_receipt "
                    + "WHERE actor_user_id=? AND run_id=? AND operation_kind='cache.hit' AND operation_id=?",
                    caller.caller().actorUserId(), caller.caller().runId(), WorkbenchJson.id(unit.get("cacheHitReceiptId")));
            if (proof == null) throw WorkbenchException.fail("summary_result_invalid");
            ObjectNode hit = db.tree(proof.get("response_json"));
            crypto.verifySigned("WBCH1", hit, "receiptSignature");
            if (!CanonicalJsonV3.hash(hit).equals(WorkbenchJson.hash(unit.get("cacheHitReceiptDigest"))))
                throw WorkbenchException.fail("summary_result_invalid");
            for (String key : new String[]{"cacheHitReceiptId", "actorUserId", "runId", "inputVerificationId",
                    "semanticPayloadSha256", "summaryNodeId", "unitRouteHash", "stableSourceRefsHash"})
                WorkbenchJson.same(receipt.get(key), hit.get(key), "summary_result_invalid");
            return;
        }
        WorkbenchJson.same(receipt.get("producerCallId"),unit.get("runtimeCallId"),"summary_result_invalid");
        long issued = WorkbenchJson.integer(original.get("issuedAt"),1,Long.MAX_VALUE-1,"input_proof_mismatch");
        long expiry = WorkbenchJson.integer(original.get("expiresAt"),issued+1,Long.MAX_VALUE,"input_proof_mismatch");
        long claimed = WorkbenchJson.integer(unit.get("modelClaimedAt"),issued,expiry-1,"input_proof_mismatch");
        long send = WorkbenchJson.integer(unit.get("modelSendEnteredAt"),claimed,expiry-1,"input_proof_mismatch");
        long ended = WorkbenchJson.integer(unit.get("modelEndedAt"),send,observedAt,"input_proof_mismatch");
        ObjectNode ack = WorkbenchJson.object(unit.get("providerAck"),"input_proof_mismatch");
        WorkbenchJson.exact(ack,"provider","outcome","observed_at_ms","request_id","http_status","response_observation");
        if (!"accepted".equals(ack.path("outcome").asText()) || !Set.of("http_response","sdk_protocol").contains(ack.path("response_observation").asText())
                || "http_response".equals(ack.path("response_observation").asText()) && ack.path("http_status").isNull())
            throw unavailable("workbench_job_provider_ack_not_accepted");
        if (!ack.path("http_status").isNull()) WorkbenchJson.integer(ack.get("http_status"),200,299,"input_proof_mismatch");
        WorkbenchJson.integer(ack.get("observed_at_ms"),send,ended,"input_proof_mismatch");
        ObjectNode closure = WorkbenchJson.object(unit.get("transportClosure"),"input_proof_mismatch");
        WorkbenchJson.exact(closure,"stream_closed","connection_closed","cleanup_failed");
        if (!closure.path("stream_closed").isBoolean() || !closure.path("stream_closed").asBoolean()
                || !closure.path("connection_closed").isBoolean() || !closure.path("connection_closed").asBoolean()
                || !closure.path("cleanup_failed").isBoolean() || closure.path("cleanup_failed").asBoolean()
                || !"eof".equals(unit.path("endKind").asText()) || !"stop".equals(unit.path("finishReason").asText())
                || !unit.path("errorCode").isNull()) throw unavailable("workbench_job_model_not_closed");
    }

    @Override
    public boolean jobCompletionObserved(WorkbenchResourceGuard.Context caller, ObjectNode ownedLogicalPlan) {
        return verifiedCompletion(caller, ownedLogicalPlan) != null;
    }

    private ObjectNode verifiedCompletion(WorkbenchResourceGuard.Context caller, ObjectNode ownedLogicalPlan) {
        String owner = ownerKey(caller), planHash = CanonicalJsonV3.hash(ownedLogicalPlan);
        java.util.List<Mirror> snapshots;
        synchronized (mirrors) { snapshots = java.util.List.copyOf(mirrors.values()); }
        for (Mirror mirror : snapshots) {
            long now = System.currentTimeMillis();
            if (!owner.equals(mirror.ownerKey()) || mirror.validUntil() <= now) continue;
            ObjectNode body = WorkbenchJson.parse(db.mapper(),mirror.bodyJson().getBytes(StandardCharsets.UTF_8));
            if (!planHash.equals(body.path("logicalPlanHash").asText())) continue;
            JsonNode supplied = body.get("jobCompletion");
            if (supplied == null || !supplied.isObject() || !"complete".equals(supplied.path("state").asText())) continue;
            ObjectNode job = (ObjectNode)supplied;
            long observed = WorkbenchJson.integer(body.get("observedAt"),now-5000,now+300000,"internal_signature_invalid");
            long version = WorkbenchJson.integer(job.get("graphVersion"),1,Long.MAX_VALUE,"input_proof_mismatch");
            if (body.path("jobGraphVersion").asLong(-1) != version || !planHash.equals(job.path("planHash").asText())
                    || job.path("jobVersion").asInt() != 1 || !job.path("reason").isNull()
                    || !caller.caller().attemptId().equals(job.path("attemptId").asText())
                    || !job.path("producerAttemptId").equals(body.path("registeredRun").get("producerAttemptId"))
                    || !job.path("threadId").asText().equals("u"+caller.caller().actorUserId()+":"+caller.caller().runId()))
                throw unavailable("workbench_job_identity_or_fence_mismatch");
            for (String key : new String[]{"actorUserId","sessionId","runId"})
                WorkbenchJson.same(identity(caller).get(key),job.get(key),"caller_identity_mismatch");
            WorkbenchJson.same(caller.authority().get("manifestId"),job.get("manifestId"),"input_proof_mismatch");
            JsonNode route = caller.authority().path("workbenchRun").path("acceptedLedgerRoute");
            WorkbenchJson.same(route.get("storeIdentity"),job.get("storeIdentity"),"summary_result_invalid");
            WorkbenchJson.same(route.get("ledgerOwnerId"),job.get("ledgerOwnerId"),"summary_result_invalid");
            var expected = new TreeSet<String>();
            var actual = new TreeSet<String>();
            for (JsonNode node : ownedLogicalPlan.path("nodes")) if (node.path("required").asBoolean()) expected.add(node.path("nodeId").asText());
            var required = WorkbenchJson.array(job.get("requiredNodes"),512,"input_proof_mismatch");
            for (JsonNode node : required) if (!actual.add(WorkbenchJson.id(node))) throw WorkbenchException.fail("input_proof_mismatch");
            ObjectNode nodes = WorkbenchJson.object(job.get("nodes"),"input_proof_mismatch");
            if (expected.isEmpty() || !expected.equals(actual) || nodes.size()!=expected.size()) throw unavailable("workbench_job_required_nodes_missing");
            ObjectNode calls = WorkbenchJson.object(job.get("calls"),"input_proof_mismatch");int closedCalls=0;
            for (var fields=calls.fields();fields.hasNext();) {
                var entry=fields.next();JsonNode call=entry.getValue();
                if (!caller.caller().attemptId().equals(call.path("attemptId").asText())) throw WorkbenchException.fail("caller_retired");
                if ("neverClaimed".equals(call.path("state").asText())) {
                    if (!call.path("everClaimed").isBoolean() || call.path("everClaimed").asBoolean() || !call.path("runtimeCallId").isNull())
                        throw unavailable("workbench_job_unknown_claim");
                } else {
                    if (!"closed".equals(call.path("state").asText()) || !call.path("everClaimed").isBoolean() || !call.path("everClaimed").asBoolean())
                        throw unavailable("workbench_job_unknown_claim");
                    WorkbenchJson.id(call.get("runtimeCallId"));WorkbenchJson.hash(call.get("inputFingerprint"));WorkbenchJson.hash(call.get("modelResultHash"));closedCalls++;
                }
            }
            ObjectNode budget = WorkbenchJson.object(job.get("budget"),"input_proof_mismatch");
            long limit=WorkbenchJson.integer(budget.get("model_call_limit"),0,Long.MAX_VALUE,"input_proof_mismatch");
            if (WorkbenchJson.integer(budget.get("model_calls_started"),0,limit,"input_proof_mismatch")!=closedCalls)
                throw unavailable("workbench_job_budget_call_mismatch");
            for (String key : new String[]{"pending_call_reservations","cleanup_pending","quarantined_slots","cleanup_failed"})
                WorkbenchJson.integer(budget.get(key),0,0,"input_proof_mismatch");
            Set<String> unitCalls=new java.util.HashSet<>();
            ObjectNode terminal = null;
            for (String nodeId : expected) {
                ObjectNode node=WorkbenchJson.object(nodes.get(nodeId),"input_proof_mismatch");
                if (!"succeeded".equals(node.path("status").asText()) || !"stop".equals(node.path("finishReason").asText()))
                    throw unavailable("workbench_job_node_not_complete");
                var units=WorkbenchJson.array(node.get("units"),512,"input_proof_mismatch");
                var ids=WorkbenchJson.array(node.get("requiredUnits"),512,"input_proof_mismatch");
                var callIds=WorkbenchJson.array(node.get("callIds"),512,"input_proof_mismatch");
                if (units.isEmpty() || units.size()!=ids.size()) throw unavailable("workbench_job_required_units_missing");
                int terminals=0, modelIndex=0;
                for (int i=0;i<units.size();i++) {
                    ObjectNode unit=WorkbenchJson.object(units.get(i),"input_proof_mismatch");
                    WorkbenchJson.same(ids.get(i),unit.get("summaryNodeId"),"input_proof_mismatch");
                    requireJobUnit(caller,nodeId,unit,observed);
                    if (!unit.path("logicalOutput").isNull()) {
                        terminals++;
                        terminal = unit;
                        WorkbenchJson.same(node.get("summaryResultRef"),unit.get("resultRef"),"summary_result_invalid");
                        WorkbenchJson.same(node.get("bindingId"),unit.get("bindingId"),"input_proof_mismatch");
                    }
                    if ("cache_hit".equals(unit.path("producerKind").asText())) continue;
                    WorkbenchJson.same(callIds.get(modelIndex++),unit.get("callId"),"input_proof_mismatch");
                    String callId=WorkbenchJson.id(unit.get("callId"));
                    if (!unitCalls.add(callId)) throw WorkbenchException.fail("input_proof_mismatch");
                    JsonNode call=calls.get(callId);
                    if (call==null || !nodeId.equals(call.path("nodeId").asText()) || !"closed".equals(call.path("state").asText()))
                        throw unavailable("workbench_job_claim_missing");
                    for (String key : new String[]{"bindingId","runtimeCallId","inputFingerprint","modelResultHash"})
                        WorkbenchJson.same(call.get(key),unit.get(key),"input_proof_mismatch");
                }
                if (terminals!=1 || modelIndex != callIds.size()) throw unavailable("workbench_job_logical_finish_missing");
            }
            WorkbenchJson.integer(job.get("sourceClosureCount"),0,32768,"input_proof_mismatch");
            WorkbenchJson.hash(job.get("sourceClosureHash"));
            boolean cached = "cache_hit".equals(terminal.path("producerKind").asText());
            ObjectNode evidence = WorkbenchJson.object(job.get(cached ? "cacheHitFinal" : "ordinaryFinal"), "input_proof_mismatch");
            if (!expected.last().equals(evidence.path("nodeId").asText()) || job.hasNonNull(cached ? "ordinaryFinal" : "cacheHitFinal"))
                throw WorkbenchException.fail("summary_result_invalid");
            if (cached) {
                for (String key : new String[]{"resultRef", "receiptDigest", "cacheHitReceiptId", "cacheHitReceiptDigest",
                        "completionVerificationId", "semanticPayloadSha256"})
                    WorkbenchJson.same(terminal.get(key), evidence.get(key), "summary_result_invalid");
            }
            if (!cached) {
                WorkbenchJson.same(terminal.get("callId"), evidence.get("callId"), "summary_result_invalid");
                requireFinalResponse(evidence, calls);
            }
            ObjectNode seal = db.mapper().createObjectNode();
            for (String key : new String[]{"attemptId", "producerAttemptId", "planHash", "graphVersion", "sourceClosureHash"})
                seal.set(key, job.get(key));
            for (String key : new String[]{"summaryNodeId", "bindingId", "resultRef", "receiptDigest", "semanticPayloadSha256"})
                seal.set(key, terminal.get(key));
            seal.put("nodeId", expected.last());
            seal.put("producerKind", cached ? "cache_hit" : "model_call");
            return seal;
        }
        return null;
    }

    private static void requireFinalResponse(ObjectNode finalEvidence, ObjectNode calls) {
        ObjectNode result=WorkbenchJson.object(finalEvidence.get("response"),"input_proof_mismatch");
        WorkbenchJson.exact(result,"kind","text","toolCalls","finishReason","errorCode","endKind");
        if (!"ModelResponse".equals(result.path("kind").asText()) || !"stop".equals(result.path("finishReason").asText())
                || !"eof".equals(result.path("endKind").asText()) || !result.path("errorCode").isNull()
                || !WorkbenchJson.array(result.get("toolCalls"),0,"input_proof_mismatch").isEmpty()) throw unavailable("workbench_ordinary_final_not_provided");
        WorkbenchJson.text(result.get("text"),32768,"input_proof_mismatch");
        if (!CanonicalJsonV3.hash(result).equals(WorkbenchJson.hash(finalEvidence.get("modelResultHash")))) throw WorkbenchException.fail("input_proof_mismatch");
        JsonNode finalCall=calls.get(finalEvidence.path("callId").asText());
        for (String key : new String[]{"runtimeCallId","inputFingerprint","modelResultHash"}) WorkbenchJson.same(finalCall.get(key),finalEvidence.get(key),"input_proof_mismatch");
    }
}
