package com.nexus.chat.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

final class InternalRequestSigner {
    private InternalRequestSigner() {}

    static HttpHeaders headers(String secret, long actor, String trace, String body, AgentProviderService.ResolvedProvider channel) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String timestamp = Long.toString(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String payload = timestamp + "." + nonce + "." + hexDigest(digest, body);
            if (channel != null) {
                String base = Objects.toString(channel.baseUrl(), "");
                String model = Objects.toString(channel.defaultModel(), "");
                String key = Base64.getEncoder().encodeToString(Objects.toString(channel.apiKeyPlain(), "").getBytes(StandardCharsets.UTF_8));
                headers.set("X-Model-Provider", channel.provider());
                headers.set("X-Model-Base-URL", base);
                headers.set("X-Model-Name", model);
                headers.set("X-Model-Api-Key", key);
                payload += "." + hexDigest(digest, String.join("|", channel.provider(), base, model, key));
                if (channel.reasoningCapability() != null) {
                    if (actor <= 0 || trace == null || trace.isBlank() || trace.length() > 512
                            || trace.chars().anyMatch(c -> c < 32)) {
                        throw new IllegalArgumentException("Invalid model capability context");
                    }
                    String encoded = encodeCapability(channel);
                    headers.set("X-Model-Capabilities", encoded);
                    payload += "." + hexDigest(digest, capabilitySignatureContext(
                            "nexus-chat-backend", Long.toString(actor), trace, encoded));
                }
            }
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            headers.set("X-Internal-Signature", HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8))));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Internal request signing unavailable", ex);
        }
        headers.set("X-Internal-Service", "nexus-chat-backend");
        headers.set("X-Internal-Timestamp", timestamp);
        headers.set("X-Internal-Nonce", nonce);
        headers.set("X-Trace-Id", trace);
        headers.set("X-Actor-User-Id", Long.toString(actor));
        return headers;
    }

    static String encodeCapability(AgentProviderService.ResolvedProvider channel) {
        var capability = channel.reasoningCapability();
        if (capability == null || channel.id() == null || channel.id() <= 0
                || channel.revision() == null || !channel.revision().matches("[0-9a-f]{64}")
                || !capability.model().equals(channel.defaultModel())
                || !java.util.Set.of("anthropic", "claude").contains(channel.provider())) {
            throw new IllegalArgumentException("Invalid model capability context");
        }
        ObjectNode metadata = new ObjectMapper().createObjectNode()
                .put("providerId", channel.id()).put("revision", channel.revision())
                .put("model", capability.model()).put("source", capability.source());
        var levels = metadata.putArray("supportedReasoningEfforts");
        capability.supportedReasoningEfforts().forEach(levels::add);
        if (!capability.unreportedReasoningEfforts().isEmpty()) {
            var unknown = metadata.putArray("unreportedReasoningEfforts");
            capability.unreportedReasoningEfforts().forEach(unknown::add);
        }
        return Base64.getEncoder().encodeToString(metadata.toString().getBytes(StandardCharsets.UTF_8));
    }

    static String capabilitySignatureContext(String service, String actor, String trace, String encoded) {
        return String.join("|", "model-capability-v1", b64(service), actor, b64(trace), encoded);
    }

    private static String b64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String hexDigest(MessageDigest digest, String text) {
        return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
    }
}
