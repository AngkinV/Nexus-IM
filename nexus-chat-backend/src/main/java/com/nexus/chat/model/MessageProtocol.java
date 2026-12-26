package com.nexus.chat.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.security.Principal;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** Receive-protocol negotiation only. Neither value grants an AGENT author or message write permission. */
public enum MessageProtocol {
    LEGACY_USER, TYPED_AUTHOR_V1;

    public static final String HEADER = "X-Nexus-Message-Protocol";
    public static final String HTTP_TYPED = "typed-author-v1";
    public static final String HTTP_LEGACY = "legacy-user";
    private static final ObjectMapper HTTP_JSON = new ObjectMapper().registerModule(new JavaTimeModule());
    public static final String SESSION_PROTOCOL = MessageProtocol.class.getName() + ".protocol";
    public static final String SESSION_USER = MessageProtocol.class.getName() + ".user";
    public static final String SESSION_ID = MessageProtocol.class.getName() + ".session";

    /** Missing header is the unchanged USER client; blank, repeated or unknown declarations are rejected. */
    public static MessageProtocol declared(List<String> headers) {
        if (headers == null) return LEGACY_USER;
        if (headers.size() != 1 || headers.get(0) == null) throw new IllegalArgumentException("Malformed message protocol");
        try { return valueOf(headers.get(0)); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("Unsupported message protocol", invalid); }
    }

    /** Canonical HTTP tokens, with the same explicit enum spellings accepted for WS/HTTP callers. */
    public static MessageProtocol declaredHttp(List<String> headers) {
        if (headers == null) return LEGACY_USER;
        if (headers.size() != 1 || headers.get(0) == null) throw new IllegalArgumentException("Malformed HTTP message protocol");
        if (HTTP_TYPED.equals(headers.get(0))) return TYPED_AUTHOR_V1;
        if (HTTP_LEGACY.equals(headers.get(0))) return LEGACY_USER;
        return declared(headers); // No trim, case-fold, comma-list, confirmed bool or unknown-version fallback.
    }

    /**
     * Read-format gate only. The controller establishes the JWT user; the supplied original query
     * still performs membership/scope checks. Never filters a page, changes a cursor, or marks read.
     * Request-local lookup preserves the existing controller signatures and direct USER adapters.
     */
    public static <T> ResponseEntity<T> readHttp(Supplier<T> authorizedRead) {
        MessageProtocol protocol;
        try {
            List<String> headers = null;
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
                Enumeration<String> values = attributes.getRequest().getHeaders(HEADER);
                List<String> received = values == null ? List.of() : Collections.list(values);
                if (!received.isEmpty()) headers = received;
            }
            protocol = declaredHttp(headers);
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().build();
        }
        T page = Objects.requireNonNull(authorizedRead.get(), "Complete authorized read response required");
        // Wrap lists/windows/deltas identically; inspect nested replies and chat previews as well.
        if (protocol == LEGACY_USER && minimumFor(HTTP_JSON.valueToTree(Map.of("page", page))) == TYPED_AUTHOR_V1) {
            return ResponseEntity.status(HttpStatus.UPGRADE_REQUIRED)
                    .header(HttpHeaders.UPGRADE, HTTP_TYPED).header(HEADER, HTTP_TYPED).build();
        }
        return ResponseEntity.ok(page); // Original complete object, including all bounded revision/cursor fields.
    }

    /** Called only after JWT/login-session validation. A transport cannot renegotiate its identity or protocol. */
    public void bind(Map<String, Object> attributes, Long userId, String sessionId) {
        requireUser(userId);
        if (attributes == null || sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("Missing authenticated session");
        }
        synchronized (attributes) {
            if (attributes.containsKey(SESSION_PROTOCOL)) throw new IllegalArgumentException("Authenticated protocol is already negotiated");
            attributes.put(SESSION_USER, userId.toString());
            attributes.put(SESSION_ID, sessionId);
            attributes.put(SESSION_PROTOCOL, this);
        }
    }

    public static MessageProtocol authenticated(Map<String, Object> attributes, Principal user, String sessionId) {
        if (user == null) throw new IllegalArgumentException("Authenticated session required");
        // Existing authenticated legacy frames need no new capability attribute.
        if (attributes == null) return LEGACY_USER;
        synchronized (attributes) {
            if (!attributes.containsKey(SESSION_PROTOCOL)) return LEGACY_USER;
            if (!(attributes.get(SESSION_PROTOCOL) instanceof MessageProtocol protocol)
                    || !Objects.equals(attributes.get(SESSION_USER), user.getName())
                    || sessionId == null || !sessionId.equals(attributes.get(SESSION_ID))) {
                throw new IllegalArgumentException("Message protocol is not bound to this authenticated session");
            }
            return protocol;
        }
    }

    public static String legacyDestination(Long userId) {
        requireUser(userId);
        return "/topic/user." + userId + ".messages";
    }

    public static String typedDestination(Long userId) { return legacyDestination(userId) + ".typed-author-v1"; }

    /** A same-user Ant wildcard must not capture the reserved typed-only destination. */
    public static boolean literalDestination(String destination) {
        if (destination == null || !destination.startsWith("/")) return false;
        for (char character : destination.toCharArray()) {
            if (Character.isWhitespace(character) || Character.isISOControl(character)
                    || "*?{}[]".indexOf(character) >= 0) return false;
        }
        return true;
    }

    /** Server event inspection, not capability inference from presence or a client's author claim. */
    public static MessageProtocol minimumFor(JsonNode event) {
        if (event == null || !event.isObject()) throw new IllegalArgumentException("Structured server event required");
        return containsTypedAuthor(event) ? TYPED_AUTHOR_V1 : LEGACY_USER;
    }

    private static boolean containsTypedAuthor(JsonNode node) {
        if (node.isObject()) {
            if (node.has("author")) {
                JsonNode author = node.get("author");
                if (!author.isObject() || !"USER".equals(author.path("type").asText())
                        || !canonicalUser(author.path("id").asText())) return true;
            }
            // Also protect an AGENT/unknown nested reply or last-message DTO with a NULL sender.
            if (node.has("senderId") && node.get("senderId").isNull()) return true;
        }
        if (node.isContainerNode()) {
            for (JsonNode child : node) if (containsTypedAuthor(child)) return true;
        }
        return false;
    }

    private static boolean canonicalUser(String id) {
        if (id == null || !id.matches("[1-9][0-9]{0,18}")) return false;
        try { return Long.parseLong(id) > 0; }
        catch (NumberFormatException outsideUserRange) { return false; }
    }

    private static void requireUser(Long userId) {
        if (userId == null || userId < 1) throw new IllegalArgumentException("Positive authenticated recipient required");
    }
}
