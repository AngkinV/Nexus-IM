package com.nexus.chat.service.localagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

public final class LocalDiscoveryTestSupport {
    public static final String DEVICE = "11111111-1111-4111-8111-111111111111";
    public static final String OTHER_DEVICE = "33333333-3333-4333-8333-333333333333";
    public static final String TOKEN = "fixture.jwt.signature";
    public static final Instant NOW = Instant.parse("2026-12-16T08:00:00Z");
    public final ObjectMapper mapper = new ObjectMapper();
    public final LocalDiscoveryFiles files;
    public final LocalDiscoveryAccessService access;
    public final String prefix;
    private final Path home;
    private int nonce;

    public LocalDiscoveryTestSupport(Path home) { this(home, ""); }
    public LocalDiscoveryTestSupport(Path home, String context) {
        String configuredRoot = System.getProperty("nexus.localDiscovery.testRoot");
        Path fixtureHome = home.toAbsolutePath().normalize();
        Path fixtureRoot = configuredRoot == null ? null : Path.of(configuredRoot).toAbsolutePath().normalize();
        if (fixtureRoot == null || !fixtureRoot.equals(Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize())
                || fixtureHome.equals(fixtureRoot) || !fixtureHome.startsWith(fixtureRoot)
                || !java.nio.file.Files.isDirectory(fixtureRoot, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || java.nio.file.Files.isSymbolicLink(fixtureRoot) || java.nio.file.Files.isSymbolicLink(fixtureHome)) {
            throw new IllegalStateException("Explicit owned temporary fixture directory required");
        }
        this.home = home;
        prefix = context + "/api/local-agent-discovery";
        files = new LocalDiscoveryFiles(home, ProcessHandle.current().info().user().orElseThrow());
        access = new LocalDiscoveryAccessService(files, mapper, Clock.fixed(NOW, ZoneOffset.UTC), context);
    }
    public static Authentication caller(long id) {
        return UsernamePasswordAuthenticationToken.authenticated(id, null, List.of());
    }
    public JsonNode server() throws Exception { return mapper.readTree(files.read("server.json", 16384)); }
    public MockHttpServletRequest unsigned(String method, String route) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, prefix + route);
        request.addHeader("Origin", LocalDiscoveryAccessService.ORIGIN);
        request.addHeader("Authorization", "Bearer " + TOKEN);
        request.setRemoteAddr("127.0.0.1");
        return request;
    }
    public MockHttpServletRequest signed(String method, String route, String body) throws Exception {
        return signed(method, route, body, TOKEN, DEVICE, NOW.toEpochMilli());
    }
    public MockHttpServletRequest signed(String method, String route, String body, String token, String device, long timestamp) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, prefix + route);
        for (var e : headers(method, prefix + route, body, token, device, timestamp).entrySet()) request.addHeader(e.getKey(), e.getValue());
        request.setRemoteAddr("127.0.0.1");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }
    public Map<String, String> headers(String method, String uri, String body, String token, String device, long timestamp) throws Exception {
        if (!java.nio.file.Files.exists(home.resolve(".nexus/local-agent-discovery/server.json"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) access.setup(caller(41), unsigned("GET", "/setup"));
        JsonNode server = server();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + token); headers.put("Origin", LocalDiscoveryAccessService.ORIGIN);
        headers.put("X-Nexus-Local-Instance", server.path("serverInstanceId").asText());
        headers.put("X-Nexus-Local-Device", device); headers.put("X-Nexus-Local-Timestamp", Long.toString(timestamp));
        headers.put("X-Nexus-Local-Nonce", String.format("%032x", ++nonce));
        String canonical = String.join("\n", "v1", headers.get("X-Nexus-Local-Instance"), device, Long.toString(timestamp),
                headers.get("X-Nexus-Local-Nonce"), method, uri, LocalDiscoveryAccessService.sha256(headers.get("Authorization")),
                LocalDiscoveryAccessService.sha256(body));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(HexFormat.of().parseHex(server.path("secret").asText()), "HmacSHA256"));
        headers.put("X-Nexus-Local-Proof", HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8))));
        return headers;
    }
    public String grant() throws Exception {
        return access.authorize(caller(41), signed("POST", "/authorization", "{\"confirmed\":true}"), "{\"confirmed\":true}").authorizationEpoch();
    }
    public void write(String relative, Object value) throws Exception { files.write(relative, mapper.writeValueAsBytes(value)); }
}
