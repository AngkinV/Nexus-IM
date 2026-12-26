package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** SOURCE_ONLY fixtures. Written, not executed; no PASS receipt, HTTP service,
 * provider, database or JVM run is implied. The actual native WBSR1 validator,
 * structural payload consumer and typed-ref gate are used, not valid=true mocks.
 */
class WorkbenchJobCompletionEvidenceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    // Public fixture material, not deployment credentials.
    private static final String SIGNING_MATERIAL = "n19-public-fixture-signing-material";
    private static final String PATH = "/v1/agent/workbench/summary-results/metadata";
    private static final String REQUEST_NONCE = "request_nonce_fixture_0001";
    private static final String RESPONSE_NONCE = "response_nonce_fixture_0001";

    private static String hmac(byte[] bytes) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SIGNING_MATERIAL.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(bytes));
        } catch (java.security.GeneralSecurityException failure) {
            throw new AssertionError(failure);
        }
    }

    private static final class FakeSignedTransport {
        final WorkbenchStateRepository db = mock(WorkbenchStateRepository.class);
        final WorkbenchCrypto crypto = mock(WorkbenchCrypto.class);
        final WorkbenchLedgerRpc nativeRpc;
        final long now = System.currentTimeMillis();
        final byte[] request = "{\"actorUserId\":7,\"traceId\":\"trace_fixture\"}".getBytes(StandardCharsets.UTF_8);
        final byte[] response = "{\"proofVersion\":2,\"status\":\"durable\"}".getBytes(StandardCharsets.UTF_8);
        final HttpHeaders headers = new HttpHeaders();

        FakeSignedTransport() {
            when(db.now()).thenReturn(now);
            when(crypto.hmac(any(byte[].class))).thenAnswer(invocation -> hmac(invocation.getArgument(0)));
            nativeRpc = new WorkbenchLedgerRpc(db, crypto, "http://fixture.invalid", "public-fixture-token");
            headers.set("X-Workbench-Metadata-Timestamp", Long.toString(now));
            headers.set("X-Workbench-Metadata-Nonce", RESPONSE_NONCE);
            headers.set("X-Workbench-Metadata-Audience", "workbench-summary-results");
            String signed = String.join("\n", "WBSR1", "200", PATH, REQUEST_NONCE,
                CanonicalJsonV3.sha256(request), Long.toString(now), RESPONSE_NONCE,
                WorkbenchCrypto.sha("workbench-summary-results"), "7", "trace_fixture",
                CanonicalJsonV3.sha256(response)) + "\n";
            headers.set("X-Workbench-Metadata-Signature", hmac(signed.getBytes(StandardCharsets.UTF_8)));
        }

        String verify(HttpHeaders returned, int status, String path, String nonce,
                      byte[] rawRequest, String actor, String trace, byte[] rawResponse) {
            try {
                Method method = WorkbenchLedgerRpc.class.getDeclaredMethod("verifyMetadataHeaders", HttpHeaders.class,
                    int.class, String.class, String.class, byte[].class, String.class, String.class, byte[].class);
                method.setAccessible(true);
                return (String)method.invoke(nativeRpc, returned, status, path, nonce, rawRequest, actor, trace, rawResponse);
            } catch (InvocationTargetException failure) {
                if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
                throw new AssertionError(failure.getCause());
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        }
        String verify() { return verify(headers, 200, PATH, REQUEST_NONCE, request, "7", "trace_fixture", response); }
        HttpHeaders copyHeaders() { HttpHeaders copy = new HttpHeaders(); headers.forEach((k,v) -> copy.put(k, new java.util.ArrayList<>(v))); return copy; }
    }

    @Test
    void fixedSignedMetadataHeadersBindStatusPathBothRawBodiesNonceAudienceActorAndTrace() {
        FakeSignedTransport fixture = new FakeSignedTransport();
        assertEquals(fixture.headers.getFirst("X-Workbench-Metadata-Signature"), fixture.verify());
        assertThrows(RuntimeException.class, () -> fixture.verify(fixture.headers, 503, PATH, REQUEST_NONCE,
            fixture.request, "7", "trace_fixture", fixture.response));
        assertThrows(RuntimeException.class, () -> fixture.verify(fixture.headers, 200,
            "/v1/agent/workbench/summary-results/holds/renew", REQUEST_NONCE,
            fixture.request, "7", "trace_fixture", fixture.response));
        assertThrows(RuntimeException.class, () -> fixture.verify(fixture.headers, 200, PATH, "another_nonce_fixture_0001",
            fixture.request, "7", "trace_fixture", fixture.response));
        assertThrows(RuntimeException.class, () -> fixture.verify(fixture.headers, 200, PATH, REQUEST_NONCE,
            "{}".getBytes(StandardCharsets.UTF_8), "7", "trace_fixture", fixture.response));
        assertThrows(RuntimeException.class, () -> fixture.verify(fixture.headers, 200, PATH, REQUEST_NONCE,
            fixture.request, "8", "trace_fixture", fixture.response));
        assertThrows(RuntimeException.class, () -> fixture.verify(fixture.headers, 200, PATH, REQUEST_NONCE,
            fixture.request, "7", "other_trace", fixture.response));
        assertThrows(RuntimeException.class, () -> fixture.verify(fixture.headers, 200, PATH, REQUEST_NONCE,
            fixture.request, "7", "trace_fixture", "{}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void duplicateMissingOversizedAndWrongAudienceHeadersAreRejected() {
        FakeSignedTransport fixture = new FakeSignedTransport();
        HttpHeaders duplicate = fixture.copyHeaders(); duplicate.add("X-Workbench-Metadata-Nonce", RESPONSE_NONCE);
        assertThrows(RuntimeException.class, () -> fixture.verify(duplicate, 200, PATH, REQUEST_NONCE, fixture.request, "7", "trace_fixture", fixture.response));
        HttpHeaders missing = fixture.copyHeaders(); missing.remove("X-Workbench-Metadata-Signature");
        assertThrows(RuntimeException.class, () -> fixture.verify(missing, 200, PATH, REQUEST_NONCE, fixture.request, "7", "trace_fixture", fixture.response));
        HttpHeaders audience = fixture.copyHeaders(); audience.set("X-Workbench-Metadata-Audience", "workbench-source-receipt");
        assertThrows(RuntimeException.class, () -> fixture.verify(audience, 200, PATH, REQUEST_NONCE, fixture.request, "7", "trace_fixture", fixture.response));
        HttpHeaders forged = fixture.copyHeaders(); forged.set("X-Workbench-Metadata-Signature", "e".repeat(64));
        assertThrows(RuntimeException.class, () -> fixture.verify(forged, 200, PATH, REQUEST_NONCE, fixture.request, "7", "trace_fixture", fixture.response));
        HttpHeaders oversized = fixture.copyHeaders(); oversized.set("X-Fixture-Extra", "x".repeat(32769));
        assertThrows(RuntimeException.class, () -> fixture.verify(oversized, 200, PATH, REQUEST_NONCE, fixture.request, "7", "trace_fixture", fixture.response));
    }

    private static ObjectNode source() {
        ObjectNode source = JSON.createObjectNode();
        source.put("chatId", 9); source.put("messageId", 11); source.put("contentRevision", 1);
        source.put("bodySha256", "a".repeat(64)); source.put("startByte", 0); source.put("endByte", 13);
        return source;
    }
    private static ArrayNode closure() { return JSON.createArrayNode().add(source()); }
    private static ObjectNode payload() {
        ObjectNode payload = JSON.createObjectNode(); payload.put("outputSchemaVersion", "wb-summary-1");
        ObjectNode theme = JSON.createObjectNode(); theme.put("text", "validated parent");
        theme.set("sourceRefIndexes", JSON.createArrayNode().add(0)); payload.set("themes", JSON.createArrayNode().add(theme));
        for (String key : new String[]{"decisions", "risks", "todos", "unknowns"}) payload.set(key, JSON.createArrayNode());
        payload.set("sourceRefs", closure());
        ObjectNode coverage = JSON.createObjectNode(); coverage.put("inputSourceRefsHash", CanonicalJsonV3.hash(closure()));
        coverage.put("declaredInputCount", 1); coverage.put("receivedInputCount", 1); coverage.put("complete", true);
        coverage.set("incompleteReasons", JSON.createArrayNode()); payload.set("coverage", coverage); return payload;
    }

    @Test
    void genuineStructuralPayloadAndSourceClosureAreAcceptedNotOrdinaryModelText() {
        WorkbenchSummaryPayload validator = new WorkbenchSummaryPayload();
        assertArrayEquals(CanonicalJsonV3.bytes(payload()), validator.validate(payload(), closure(), CanonicalJsonV3.hash(closure()), 1));
        ObjectNode ordinary = JSON.createObjectNode(); ordinary.put("kind", "ModelResponse"); ordinary.put("text", "ordinary final");
        assertThrows(RuntimeException.class, () -> validator.validate(ordinary, closure(), CanonicalJsonV3.hash(closure()), 1));
        ObjectNode incomplete = payload(); ((ObjectNode)incomplete.get("coverage")).put("complete", false);
        assertThrows(RuntimeException.class, () -> validator.validate(incomplete, closure(), CanonicalJsonV3.hash(closure()), 1));
        ObjectNode missingInput = payload(); ((ObjectNode)missingInput.get("coverage")).put("receivedInputCount", 0);
        assertThrows(RuntimeException.class, () -> validator.validate(missingInput, closure(), CanonicalJsonV3.hash(closure()), 1));
        ObjectNode foreign = payload(); ((ObjectNode)foreign.path("sourceRefs").get(0)).put("messageId", 12);
        assertThrows(RuntimeException.class, () -> validator.validate(foreign, closure(), CanonicalJsonV3.hash(closure()), 1));
    }

    @Test
    void ordinaryResultsAndLocalIdsCannotBePromotedToSummaryResultRefs() {
        ObjectNode ref = JSON.createObjectNode(); ref.put("refVersion", 1); ref.put("refKind", "run_summary");
        ref.put("ledgerOwnerId", "owner_fixture"); ref.put("resultId", "result_fixture");
        assertDoesNotThrow(() -> SummaryResultMetadataVerifier.resultRef(ref));
        ObjectNode ordinary = JSON.createObjectNode(); ordinary.put("kind", "ModelResponse"); ordinary.put("text", "ordinary final");
        assertThrows(RuntimeException.class, () -> SummaryResultMetadataVerifier.resultRef(ordinary));
        ObjectNode local = ref.deepCopy(); local.put("producerCallId", "local_call");
        assertThrows(RuntimeException.class, () -> SummaryResultMetadataVerifier.resultRef(local));
        ObjectNode wrongKind = ref.deepCopy(); wrongKind.put("refKind", "ModelResponse");
        assertThrows(RuntimeException.class, () -> SummaryResultMetadataVerifier.resultRef(wrongKind));
    }
}
