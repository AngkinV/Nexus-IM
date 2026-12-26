package com.nexus.chat.service.localagent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;

import static com.nexus.chat.service.localagent.LocalDiscoveryTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class LocalDiscoveryAccessServiceTest {
    @TempDir Path home;

    @Test void jwtAloneGetsMetadataFreeSetupAndCannotEnumerateOrAuthorize() throws Exception {
        var f = new LocalDiscoveryTestSupport(home);
        var setup = f.access.setup(caller(41), f.unsigned("GET", "/setup"));
        assertEquals("bridge_required", setup.status()); assertFalse(setup.authorized()); assertNull(setup.authorizationEpoch());
        assertEquals("41", setup.accountId());
        assertEquals(403, assertThrows(LocalDiscoveryAccessService.Denied.class,
                () -> f.access.requireAuthorization(caller(41), f.unsigned("GET", "/processes"))).status);
        assertEquals(403, assertThrows(LocalDiscoveryAccessService.Denied.class,
                () -> f.access.authorize(caller(41), f.unsigned("POST", "/authorization"), "{\"confirmed\":true}")).status);
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(f.files.path("server.json")));
        assertFalse(f.mapper.writeValueAsString(setup).contains("secret"));
    }

    @Test void onlyAuthenticatedLongJwtPrincipalIsAnAccountIdentity() {
        var f = new LocalDiscoveryTestSupport(home);
        for (var caller : List.of(UsernamePasswordAuthenticationToken.authenticated("41", null, List.of()),
                new AnonymousAuthenticationToken("fixture", "anonymous", List.of(() -> "ROLE_ANONYMOUS")))) {
            assertEquals(401, assertThrows(LocalDiscoveryAccessService.Denied.class,
                    () -> f.access.setup(caller, f.unsigned("GET", "/setup"))).status);
        }
        assertEquals(401, assertThrows(LocalDiscoveryAccessService.Denied.class,
                () -> f.access.setup(null, f.unsigned("GET", "/setup"))).status);
        assertFalse(Files.exists(home.resolve(".nexus")));
    }

    @Test void nativeProofBindsExactlyOneOwnerAndDeviceAndRevokeRotatesCapability() throws Exception {
        var f = new LocalDiscoveryTestSupport(home); String epoch = f.grant();
        assertEquals(epoch, f.access.requireAuthorization(caller(41), f.signed("GET", "/processes", "")));
        assertEquals(403, assertThrows(LocalDiscoveryAccessService.Denied.class,
                () -> f.access.requireAuthorization(caller(42), f.signed("GET", "/processes", "", "other.jwt.signature", DEVICE, NOW.toEpochMilli()))).status);
        assertEquals(403, assertThrows(LocalDiscoveryAccessService.Denied.class,
                () -> f.access.requireAuthorization(caller(41), f.signed("GET", "/processes", "", TOKEN, OTHER_DEVICE, NOW.toEpochMilli()))).status);
        assertEquals(409, assertThrows(LocalDiscoveryAccessService.Denied.class,
                () -> f.access.authorize(caller(42), f.signed("POST", "/authorization", "{\"confirmed\":true}", "other.jwt.signature", DEVICE, NOW.toEpochMilli()), "{\"confirmed\":true}")).status);
        MockHttpServletRequest old = f.signed("GET", "/processes", "");
        String priorInstance = f.server().path("serverInstanceId").asText();
        var revoked = f.access.revoke(caller(41), f.signed("POST", "/authorization/revoke", "{}"), "{}");
        assertEquals("revoked", revoked.status()); assertFalse(revoked.authorized());
        assertNotEquals(priorInstance, f.server().path("serverInstanceId").asText());
        assertEquals(403, assertThrows(LocalDiscoveryAccessService.Denied.class,
                () -> f.access.requireAuthorization(caller(41), old)).status);
        assertEquals(403, assertThrows(LocalDiscoveryAccessService.Denied.class,
                () -> f.access.requireAuthorization(caller(41), f.signed("GET", "/processes", ""))).status);
    }

    @Test void signaturesCoverTokenMethodPathBodyAndRejectReplayDuplicateHeadersAndExpiredProof() throws Exception {
        var f = new LocalDiscoveryTestSupport(home);
        var replay = f.signed("GET", "/setup", "");
        assertEquals("authorization_required", f.access.setup(caller(41), replay).status());
        assertEquals("LOCAL_DEVICE_PROOF_REPLAY", assertThrows(LocalDiscoveryAccessService.Denied.class,
                () -> f.access.setup(caller(41), replay)).getMessage());
        for (String changed : List.of("Authorization", "X-Nexus-Local-Nonce", "X-Nexus-Local-Proof", "Origin")) {
            var request = f.signed("GET", "/setup", "");
            request.removeHeader(changed);
            request.addHeader(changed, switch (changed) {
                case "Authorization" -> "Bearer other.jwt.signature";
                case "X-Nexus-Local-Nonce" -> "f".repeat(32);
                case "X-Nexus-Local-Proof" -> "0".repeat(64);
                default -> "http://127.0.0.1:5173";
            });
            assertThrows(LocalDiscoveryAccessService.Denied.class, () -> f.access.setup(caller(41), request));
        }
        var path = f.signed("GET", "/setup", ""); path.setRequestURI(f.prefix + "/processes");
        assertThrows(LocalDiscoveryAccessService.Denied.class, () -> f.access.setup(caller(41), path));
        var method = f.signed("GET", "/setup", ""); method.setMethod("POST");
        assertThrows(LocalDiscoveryAccessService.Denied.class, () -> f.access.setup(caller(41), method));
        var duplicate = f.signed("GET", "/setup", ""); duplicate.addHeader("X-Nexus-Local-Proof", duplicate.getHeader("X-Nexus-Local-Proof"));
        assertThrows(LocalDiscoveryAccessService.Denied.class, () -> f.access.setup(caller(41), duplicate));
        var expired = f.signed("GET", "/setup", "", TOKEN, DEVICE, NOW.minusSeconds(31).toEpochMilli());
        assertEquals("LOCAL_DEVICE_PROOF_EXPIRED", assertThrows(LocalDiscoveryAccessService.Denied.class,
                () -> f.access.setup(caller(41), expired)).getMessage());
        var body = f.signed("POST", "/authorization", "{\"confirmed\":true}");
        assertThrows(LocalDiscoveryAccessService.Denied.class, () -> f.access.authorize(caller(41), body, "{\"confirmed\": true}"));
    }

    @Test void backendRestartKeepsExplicitOwnerBindingButInvalidatesOldInstanceProof() throws Exception {
        var f = new LocalDiscoveryTestSupport(home); String epoch = f.grant();
        var old = f.signed("GET", "/processes", "");
        var restarted = new LocalDiscoveryAccessService(f.files, f.mapper, Clock.fixed(NOW, ZoneOffset.UTC), "");
        assertEquals("bridge_required", restarted.setup(caller(41), f.unsigned("GET", "/setup")).status());
        assertThrows(LocalDiscoveryAccessService.Denied.class, () -> restarted.requireAuthorization(caller(41), old));
        assertEquals(epoch, restarted.requireAuthorization(caller(41), f.signed("GET", "/processes", "")));
    }

    @Test void malformedConsentQueryAndStoragePermissionsFailClosed() throws Exception {
        var f = new LocalDiscoveryTestSupport(home);
        assertThrows(LocalDiscoveryAccessService.Denied.class, () -> f.access.authorize(caller(41), f.signed("POST", "/authorization", "{\"confirmed\":false}"), "{\"confirmed\":false}"));
        var query = f.signed("GET", "/setup", ""); query.setQueryString("anything=true");
        assertThrows(LocalDiscoveryAccessService.Denied.class, () -> f.access.setup(caller(41), query));
        Files.setPosixFilePermissions(f.files.path("server.json"), PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals(503, assertThrows(LocalDiscoveryAccessService.Denied.class,
                () -> f.access.setup(caller(41), f.unsigned("GET", "/setup"))).status);
        var restarted = new LocalDiscoveryAccessService(f.files, f.mapper, Clock.fixed(NOW, ZoneOffset.UTC), "");
        assertEquals(503, assertThrows(LocalDiscoveryAccessService.Denied.class,
                () -> restarted.setup(caller(41), f.unsigned("GET", "/setup"))).status);
    }

    @Test void symlinkOrHardlinkedCapabilityNeverGetsReadOrReplaced() throws Exception {
        var f = new LocalDiscoveryTestSupport(home); f.access.setup(caller(41), f.unsigned("GET", "/setup"));
        Path server = f.files.path("server.json"), alias = home.resolve("fixture-server.json");
        Files.move(server, alias); Files.createSymbolicLink(server, alias);
        assertThrows(java.io.IOException.class, () -> f.files.read("server.json", 16384));
        assertThrows(java.io.IOException.class, () -> f.files.write("server.json", new byte[]{1}));
        assertTrue(Files.isSymbolicLink(server));
        Files.delete(server); Files.createLink(server, alias);
        assertThrows(java.io.IOException.class, () -> f.files.read("server.json", 16384));
    }
}
