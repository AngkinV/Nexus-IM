package com.nexus.chat.service.localagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.SetupResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.*;

/** File capability + one native consent + authenticated JWT owner. Loopback is NEVER identity. */
@Service
@Profile("!public & !funnel")
public class LocalDiscoveryAccessService {
    public static final String ORIGIN = "nexus-local-agent://device";
    private static final long PROOF_WINDOW_MS = 30_000;
    private final LocalDiscoveryFiles files;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final String apiPrefix;
    private final Map<String, Long> nonces = new HashMap<>();
    private State state;

    @Autowired
    public LocalDiscoveryAccessService(LocalDiscoveryFiles files, ObjectMapper mapper,
                                       @Value("${server.servlet.context-path:}") String contextPath) {
        this(files, mapper, Clock.systemUTC(), contextPath);
    }

    LocalDiscoveryAccessService(LocalDiscoveryFiles files, ObjectMapper mapper, Clock clock, String contextPath) {
        this.files = files; this.mapper = mapper; this.clock = clock;
        if (contextPath == null || !contextPath.matches("(/[A-Za-z0-9_-]{1,64})*")) throw new IllegalArgumentException("Unsupported local context path");
        this.apiPrefix = contextPath + "/api/local-agent-discovery";
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public synchronized void publishLocalBridge() {
        // Local profile only. Publishing a private capability does not grant observation or touch Claude settings.
        try { ensureState(); } catch (Denied ignored) { /* Unavailable storage remains fail-closed. */ }
    }

    public synchronized SetupResponse setup(Authentication caller, HttpServletRequest request) {
        String owner = owner(caller);
        ensureState();
        if (request.getHeader("X-Nexus-Local-Proof") == null) return response("bridge_required", owner, false, null);
        Proof proof = verify(caller, request, "", false);
        if (state.owner != null && (!state.owner.equals(proof.owner) || !state.device.equals(proof.device))) {
            return response("bound_elsewhere", owner, false, null);
        }
        boolean authorized = state.owner != null;
        return response(authorized ? "ready" : "authorization_required", owner, authorized, authorized ? state.epoch : null);
    }

    public synchronized SetupResponse authorize(Authentication caller, HttpServletRequest request, String body) {
        requireBody(body, true);
        Proof proof = verify(caller, request, body, false);
        if (state.owner != null && (!state.owner.equals(proof.owner) || !state.device.equals(proof.device))) throw denied(409, "LOCAL_SOURCE_ALREADY_BOUND");
        State next = new State(state.instance, state.secret, proof.owner, proof.device, UUID.randomUUID().toString());
        persist(next); state = next;
        return response("ready", proof.owner, true, state.epoch);
    }

    public synchronized SetupResponse revoke(Authentication caller, HttpServletRequest request, String body) {
        requireBody(body, false);
        Proof proof = verify(caller, request, body, false);
        if (state.owner == null) return response("revoked", proof.owner, false, null);
        if (!state.owner.equals(proof.owner) || !state.device.equals(proof.device)) throw denied(403, "LOCAL_OBSERVATION_NOT_AUTHORIZED");
        State next = fresh(null, null, null);
        persist(next); state = next; nonces.clear();
        return response("revoked", proof.owner, false, null);
    }

    public synchronized String requireAuthorization(Authentication caller, HttpServletRequest request) {
        verify(caller, request, "", true);
        return state.epoch;
    }

    /** Explicit selection uses the same device proof, with the entire POST body signed. */
    public synchronized String requireAuthorization(Authentication caller, HttpServletRequest request, String body) {
        if (!"POST".equals(request.getMethod()) || body == null || body.length() > 128) {
            throw denied(400, "LOCAL_DISCOVERY_INVALID_PRODUCTS");
        }
        verify(caller, request, body, true);
        return state.epoch;
    }

    public List<String> readObservationProducts(String body) {
        try {
            JsonNode value = mapper.readTree(body);
            // Native emits compact JSON; round-trip equality rejects duplicate keys and trailing material.
            if (value == null || !value.isObject() || value.size() != 1 || !value.path("products").isArray() ||
                    !value.toString().equals(body.trim())) throw denied(400, "LOCAL_DISCOVERY_INVALID_PRODUCTS");
            List<String> products = new ArrayList<>();
            for (JsonNode product : value.path("products")) {
                if (!product.isTextual()) throw denied(400, "LOCAL_DISCOVERY_INVALID_PRODUCTS");
                products.add(product.asText());
            }
            return LocalAgentDiscoveryService.normalizeObservationProducts(products);
        } catch (Denied e) { throw e; }
        catch (Exception e) { throw denied(400, "LOCAL_DISCOVERY_INVALID_PRODUCTS"); }
    }

    private Proof verify(Authentication caller, HttpServletRequest request, String body, boolean grantRequired) {
        String owner = owner(caller); ensureState();
        String instance = header(request, "X-Nexus-Local-Instance");
        String device = header(request, "X-Nexus-Local-Device");
        String timestamp = header(request, "X-Nexus-Local-Timestamp");
        String nonce = header(request, "X-Nexus-Local-Nonce");
        String signature = header(request, "X-Nexus-Local-Proof");
        String authorization = header(request, "Authorization");
        String origin = header(request, "Origin");
        if (!ORIGIN.equals(origin) || !state.instance.equals(instance) ||
                !device.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}") ||
                !timestamp.matches("[0-9]{13}") || !nonce.matches("[a-f0-9]{32}") || !signature.matches("[a-f0-9]{64}") ||
                !authorization.startsWith("Bearer ") || authorization.length() > 8192 ||
                request.getQueryString() != null || !Set.of("GET", "POST").contains(request.getMethod())) throw denied(403, "LOCAL_DEVICE_PROOF_REQUIRED");
        long now = clock.millis(), issued = Long.parseLong(timestamp);
        if (issued < now - PROOF_WINDOW_MS || issued > now + PROOF_WINDOW_MS) throw denied(403, "LOCAL_DEVICE_PROOF_EXPIRED");
        String canonical = String.join("\n", "v1", instance, device, timestamp, nonce, request.getMethod(),
                request.getRequestURI(), sha256(authorization), sha256(body));
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(HexFormat.of().parseHex(state.secret), "HmacSHA256"));
            if (!MessageDigest.isEqual(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)), HexFormat.of().parseHex(signature))) {
                throw denied(403, "LOCAL_DEVICE_PROOF_INVALID");
            }
        } catch (Denied e) { throw e; }
        catch (Exception e) { throw denied(503, "LOCAL_DEVICE_PROOF_UNAVAILABLE"); }
        nonces.entrySet().removeIf(e -> e.getValue() < now);
        String replayKey = device + ":" + nonce;
        if (nonces.containsKey(replayKey) || nonces.size() >= 1024) throw denied(403, "LOCAL_DEVICE_PROOF_REPLAY");
        nonces.put(replayKey, issued + PROOF_WINDOW_MS);
        if (grantRequired && (state.owner == null || !state.owner.equals(owner) || !state.device.equals(device))) {
            throw denied(403, "LOCAL_OBSERVATION_NOT_AUTHORIZED");
        }
        return new Proof(owner, device);
    }

    private void ensureState() {
        if (state != null) { validatePublishedState(); return; }
        try {
            files.prepare();
            byte[] prior = files.read("server.json", 16384);
            String owner = null, device = null, epoch = null;
            if (prior != null) {
                JsonNode node = mapper.readTree(prior);
                if (!node.isObject() || node.path("version").asInt() != 1) throw new IllegalStateException();
                if (!node.path("owner").isNull() && node.has("owner")) {
                    owner = node.path("owner").asText(); device = node.path("device").asText(); epoch = node.path("authorizationEpoch").asText();
                    if (!owner.matches("[1-9][0-9]{0,18}") || !validUuid(device) || !validUuid(epoch)) throw new IllegalStateException();
                }
            }
            State next = fresh(owner, device, epoch);
            persist(next); state = next;
        } catch (Exception e) { throw denied(503, "LOCAL_BRIDGE_STORAGE_UNAVAILABLE"); }
    }

    private void validatePublishedState() {
        try {
            byte[] bytes = files.read("server.json", 16384);
            if (bytes == null) throw new IllegalStateException();
            JsonNode node = mapper.readTree(bytes);
            if (!state.instance.equals(node.path("serverInstanceId").asText()) ||
                    !MessageDigest.isEqual(state.secret.getBytes(StandardCharsets.US_ASCII), node.path("secret").asText().getBytes(StandardCharsets.US_ASCII)) ||
                    !Objects.equals(state.owner, node.path("owner").isNull() ? null : node.path("owner").asText()) ||
                    !Objects.equals(state.device, node.path("device").isNull() ? null : node.path("device").asText()) ||
                    !Objects.equals(state.epoch, node.path("authorizationEpoch").isNull() ? null : node.path("authorizationEpoch").asText())) {
                throw new IllegalStateException();
            }
        } catch (Exception e) { throw denied(503, "LOCAL_BRIDGE_STORAGE_UNAVAILABLE"); }
    }

    public synchronized void requireCurrentEpoch(Authentication caller, HttpServletRequest request, String epoch) {
        ensureState();
        if (!Objects.equals(state.epoch, epoch) || !Objects.equals(state.owner, owner(caller)) ||
                !Objects.equals(state.device, request.getHeader("X-Nexus-Local-Device")) ||
                !Objects.equals(state.instance, request.getHeader("X-Nexus-Local-Instance"))) {
            throw denied(403, "LOCAL_OBSERVATION_REVOKED");
        }
    }

    private State fresh(String owner, String device, String epoch) {
        byte[] key = new byte[32]; new SecureRandom().nextBytes(key);
        return new State(UUID.randomUUID().toString(), HexFormat.of().formatHex(key), owner, device, epoch);
    }

    private void persist(State next) {
        try {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("version", 1); data.put("serverInstanceId", next.instance); data.put("secret", next.secret);
            data.put("apiPrefix", apiPrefix); data.put("owner", next.owner); data.put("device", next.device);
            data.put("authorizationEpoch", next.epoch);
            files.write("server.json", mapper.writeValueAsBytes(data));
        } catch (Exception e) { throw denied(503, "LOCAL_BRIDGE_STORAGE_UNAVAILABLE"); }
    }

    private SetupResponse response(String status, String owner, boolean authorized, String epoch) {
        return new SetupResponse(status, owner, authorized, true, true, epoch,
                "Local metadata-only observation; Claude hooks require native confirmation");
    }

    private void requireBody(String body, boolean consent) {
        if (body == null || body.length() > 128) throw denied(400, "LOCAL_SETUP_INVALID_REQUEST");
        try {
            JsonNode value = mapper.readTree(body);
            if (!value.isObject() || (consent ? value.size() != 1 || !value.path("confirmed").isBoolean() || !value.path("confirmed").booleanValue() : value.size() != 0)) {
                throw denied(400, "LOCAL_SETUP_INVALID_REQUEST");
            }
        } catch (Denied e) { throw e; }
        catch (Exception e) { throw denied(400, "LOCAL_SETUP_INVALID_REQUEST"); }
    }

    private static String header(HttpServletRequest request, String name) {
        List<String> values = Collections.list(request.getHeaders(name));
        if (values.size() != 1 || values.get(0) == null) throw denied(403, "LOCAL_DEVICE_PROOF_REQUIRED");
        return values.get(0);
    }
    private static String owner(Authentication caller) {
        if (caller == null || !caller.isAuthenticated() || caller instanceof AnonymousAuthenticationToken ||
                !(caller.getPrincipal() instanceof Long id) || id <= 0) throw denied(401, "LOCAL_SIGN_IN_REQUIRED");
        return caller.getPrincipal().toString();
    }
    private static boolean validUuid(String value) {
        try { return UUID.fromString(value).toString().equals(value); } catch (Exception e) { return false; }
    }
    public static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    private record State(String instance, String secret, String owner, String device, String epoch) {}
    private record Proof(String owner, String device) {}
    private static Denied denied(int status, String code) { return new Denied(status, code); }
    public static final class Denied extends RuntimeException {
        public final int status;
        public Denied(int status, String code) { super(code); this.status = status; }
    }
}
