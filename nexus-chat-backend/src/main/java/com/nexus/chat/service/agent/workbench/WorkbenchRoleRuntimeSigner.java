package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * WB2R role-runtime response signer and verified HTTP transport context carrier.
 * Reuses {@link WorkbenchCrypto#hmac(byte[])} without altering WB2/WBSR1 or the
 * existing 6-domain metadata allowlist.
 */
@Service
public final class WorkbenchRoleRuntimeSigner {
    public static final String DOMAIN = "WB2R";
    public static final String AUDIENCE = "workbench-role-runtime";
    public static final String HEADER_TIMESTAMP = "X-Workbench-Role-Timestamp";
    public static final String HEADER_NONCE = "X-Workbench-Role-Nonce";
    public static final String HEADER_AUDIENCE = "X-Workbench-Role-Audience";
    public static final String HEADER_SIGNATURE = "X-Workbench-Role-Signature";
    public static final String HEADER_MODEL_BUNDLE = "X-Model-Bundle";

    public static final int MAX_BUNDLE_DECODED_BYTES = 12288;
    public static final int MAX_BUNDLE_ENCODED_BYTES = 16384;
    public static final int MAX_HEADERS_BYTES = 32768;
    public static final int MAX_RESPONSE_BODY_BYTES = 262144;

    public record TransportContext(String path, String requestNonce) {}

    private final WorkbenchCrypto crypto;
    private final WorkbenchStateRepository db;
    private final ThreadLocal<TransportContext> transport = new ThreadLocal<>();

    public WorkbenchRoleRuntimeSigner(WorkbenchCrypto crypto, WorkbenchStateRepository db) {
        this.crypto = crypto;
        this.db = db;
    }

    public AutoCloseable bindTransport(String path, String requestNonce) {
        if (transport.get() != null) {
            throw WorkbenchException.denied("internal_identity_mismatch");
        }
        validateTransport(path, requestNonce);
        transport.set(new TransportContext(path, requestNonce));
        return transport::remove;
    }

    public TransportContext requireTransport() {
        TransportContext current = transport.get();
        if (current == null) {
            throw WorkbenchException.denied("internal_identity_mismatch");
        }
        validateTransport(current.path(), current.requestNonce());
        return current;
    }

    public String encodeBundle(ArrayNode bundleEntries) {
        if (bundleEntries == null || bundleEntries.isEmpty()) {
            return null;
        }
        byte[] raw = CanonicalJsonV3.bytes(bundleEntries);
        if (raw.length > MAX_BUNDLE_DECODED_BYTES) {
            throw WorkbenchException.fail("role_bundle_too_large");
        }
        String encoded = Base64.getEncoder().encodeToString(raw);
        if (encoded.length() > MAX_BUNDLE_ENCODED_BYTES || encoded.contains("\n") || encoded.contains("\r")) {
            throw WorkbenchException.fail("role_bundle_too_large");
        }
        return encoded;
    }

    public String canonicalPayload(
            int status,
            String path,
            String requestNonce,
            byte[] requestRaw,
            String timestampMs,
            String responseNonce,
            String actor,
            String trace,
            byte[] responseRaw,
            String bundleEncoded) {
        validateTransport(path, requestNonce);
        if (requestRaw == null || responseRaw == null
                || timestampMs == null || !timestampMs.matches("[1-9][0-9]{0,18}")
                || responseNonce == null || !responseNonce.matches("[A-Za-z0-9_-]{16,128}")
                || actor == null || !actor.matches("[1-9][0-9]{0,18}")
                || trace == null || !trace.matches("[A-Za-z0-9_-]{1,128}")) {
            throw WorkbenchException.denied("internal_identity_mismatch");
        }
        return String.join("\n",
                DOMAIN,
                Integer.toString(status),
                path,
                requestNonce,
                CanonicalJsonV3.sha256(requestRaw),
                timestampMs,
                responseNonce,
                WorkbenchCrypto.sha(AUDIENCE),
                actor,
                trace,
                CanonicalJsonV3.sha256(responseRaw),
                WorkbenchCrypto.sha(bundleEncoded == null ? "" : bundleEncoded)) + "\n";
    }

    public Map<String, String> signHeaders(
            int status,
            String path,
            String requestNonce,
            byte[] requestRaw,
            String actor,
            String trace,
            byte[] responseRaw,
            String bundleEncoded) {
        if (responseRaw == null || responseRaw.length > MAX_RESPONSE_BODY_BYTES) {
            throw WorkbenchException.fail("role_runtime_too_large");
        }
        if (bundleEncoded != null) {
            if (bundleEncoded.length() > MAX_BUNDLE_ENCODED_BYTES || bundleEncoded.contains("\n") || bundleEncoded.contains("\r")) {
                throw WorkbenchException.fail("role_bundle_too_large");
            }
            try {
                if (Base64.getDecoder().decode(bundleEncoded).length > MAX_BUNDLE_DECODED_BYTES) {
                    throw WorkbenchException.fail("role_bundle_too_large");
                }
            } catch (IllegalArgumentException invalid) {
                throw WorkbenchException.fail("model_bundle_conflict");
            }
        }
        String timestampMs = Long.toString(db.now());
        String responseNonce = UUID.randomUUID().toString().replace("-", "");
        String payload = canonicalPayload(status, path, requestNonce, requestRaw, timestampMs, responseNonce, actor, trace, responseRaw, bundleEncoded);
        String signature = crypto.hmac(payload.getBytes(StandardCharsets.UTF_8));

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(HEADER_TIMESTAMP, timestampMs);
        headers.put(HEADER_NONCE, responseNonce);
        headers.put(HEADER_AUDIENCE, AUDIENCE);
        headers.put(HEADER_SIGNATURE, signature);
        if (bundleEncoded != null) {
            headers.put(HEADER_MODEL_BUNDLE, bundleEncoded);
        }
        int totalHeaderBytes = 0;
        for (var entry : headers.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (value.contains("\n") || value.contains("\r")) {
                throw WorkbenchException.fail("model_bundle_conflict");
            }
            if (key.toLowerCase(Locale.ROOT).startsWith("x-model-") && !HEADER_MODEL_BUNDLE.equals(key)) {
                throw WorkbenchException.fail("model_bundle_conflict");
            }
            totalHeaderBytes += key.length() + value.getBytes(StandardCharsets.UTF_8).length + 4;
        }
        if (totalHeaderBytes > MAX_HEADERS_BYTES) {
            throw WorkbenchException.fail("role_bundle_too_large");
        }
        return Collections.unmodifiableMap(headers);
    }

    private static void validateTransport(String path, String requestNonce) {
        if (path == null || !path.startsWith("/internal/agent/workbench/")
                || path.contains("\n") || path.contains("\r")
                || requestNonce == null || !requestNonce.matches("[A-Za-z0-9_-]{16,128}")) {
            throw WorkbenchException.denied("internal_identity_mismatch");
        }
    }
}
