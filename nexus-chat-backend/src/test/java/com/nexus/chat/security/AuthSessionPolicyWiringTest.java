package com.nexus.chat.security;

import com.nexus.chat.repository.UserSessionRepository;
import com.nexus.chat.service.AuthSessionValidator;
import com.nexus.chat.service.PublicAuthPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Synthetic real JWT/filter/validator contracts; no server or database. NOT EXECUTED. */
class AuthSessionPolicyWiringTest {
    private JwtTokenProvider signer() {
        var jwt = new JwtTokenProvider();
        ReflectionTestUtils.setField(jwt, "jwtSecret", UUID.randomUUID().toString() + UUID.randomUUID());
        ReflectionTestUtils.setField(jwt, "jwtExpiration", 120_000L);
        return jwt;
    }
    private void request(boolean publicMode, String kind, boolean accepted) throws Exception {
        var rows = mock(UserSessionRepository.class);
        var jwt = signer();
        var validator = new AuthSessionValidator(rows, new PublicAuthPolicy(publicMode, false));
        assertTrue(validator.enforced());
        assertEquals(publicMode, validator.requiresCurrentSessionPolicy());
        String sid = kind.equals("missing") ? null : UUID.randomUUID().toString();
        when(rows.isActiveSession(eq(7L), anyString(), any(), eq(publicMode)))
                .thenReturn(kind.equals("live"));
        if (kind.equals("expired-jwt")) ReflectionTestUtils.setField(jwt, "jwtExpiration", -60_000L);
        String token = jwt.generateToken(7L, "synthetic", sid);
        assertFalse(jwt.hasCurrentSessionPolicy(token), "local signer must not impersonate public issuance");
        var req = new MockHttpServletRequest("GET", "/api/users/me");
        req.addHeader("Authorization", "Bearer " + token);
        var res = new MockHttpServletResponse();
        var reached = new AtomicBoolean();
        SecurityContextHolder.clearContext();
        try {
            new JwtAuthenticationFilter(jwt, rows, validator).doFilter(req, res, (a, b) -> reached.set(true));
            assertEquals(accepted, SecurityContextHolder.getContext().getAuthentication() != null);
            if (accepted) {
                assertTrue(reached.get()); assertEquals(sid, req.getAttribute("sessionToken"));
            } else if (!kind.equals("expired-jwt")) {
                assertEquals(401, res.getStatus()); assertFalse(reached.get());
            }
            // Invalid JWT follows the existing unauthenticated security-chain path, never gains identity.
        } finally { SecurityContextHolder.clearContext(); }
    }
    @Test void realLocalSidTokenWithoutPublicPolicyIsAccepted() throws Exception { request(false, "live", true); }
    @Test void localMissingExpiredAndRevokedSessionsAreRejected() throws Exception {
        for (String kind : new String[]{"missing", "expired-row", "revoked", "wrong-owner", "expired-jwt"}) request(false, kind, false);
    }
    @Test void publicLegacySharedSidIsRejectedEvenWithAnActiveRow() throws Exception { request(true, "live", false); }
}
