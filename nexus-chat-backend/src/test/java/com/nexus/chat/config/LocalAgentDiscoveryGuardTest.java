package com.nexus.chat.config;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.core.annotation.Order;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalAgentDiscoveryGuardTest {
    @Test
    void onlyLiteralLoopbackPeersAreAccepted() {
        assertTrue(LocalAgentDiscoveryGuard.isLoopbackLiteral("127.0.0.1"));
        assertTrue(LocalAgentDiscoveryGuard.isLoopbackLiteral("::1"));
        assertTrue(LocalAgentDiscoveryGuard.isLoopbackLiteral("0:0:0:0:0:0:0:1"));
        assertFalse(LocalAgentDiscoveryGuard.isLoopbackLiteral("192.168.1.2"));
        assertFalse(LocalAgentDiscoveryGuard.isLoopbackLiteral("localhost"));
        assertFalse(LocalAgentDiscoveryGuard.isLoopbackLiteral("127.0.0.1%en0"));
    }

    @Test
    void rejectsForwardingHeadersIncludingHostOverrides() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Forwarded-For", "127.0.0.1");
        request.addHeader("X-Forwarded-Host", "localhost");
        assertTrue(LocalAgentDiscoveryGuard.hasForwardingHeaders(request));

        MockHttpServletRequest ordinary = new MockHttpServletRequest();
        ordinary.addHeader("Host", "localhost");
        assertFalse(LocalAgentDiscoveryGuard.hasForwardingHeaders(ordinary));
    }

    @Test
    void refusesRequestsWhenTheOriginalContainerPeerCannotBeProven() throws Exception {
        LocalAgentDiscoveryGuard guard = new LocalAgentDiscoveryGuard();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/local-agent-discovery/processes");
        request.setRemoteAddr("127.0.0.1");
        MockHttpServletResponse response = new MockHttpServletResponse();

        guard.doFilter(request, response, new MockFilterChain());

        assertEquals(403, response.getStatus());
        assertEquals("no-store", response.getHeader("Cache-Control"));
    }

    @Test
    void nonDiscoveryPathsContinueThroughTheFilterChain() throws Exception {
        LocalAgentDiscoveryGuard guard = new LocalAgentDiscoveryGuard();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/health");
        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean[] chainInvoked = {false};

        guard.doFilter(request, response, (servletRequest, servletResponse) -> chainInvoked[0] = true);

        assertTrue(chainInvoked[0]);
        assertEquals(200, response.getStatus());
    }

    @Test
    void contextPathDoesNotHideDiscoveryRequestsFromPeerChecks() throws Exception {
        LocalAgentDiscoveryGuard guard = new LocalAgentDiscoveryGuard();
        MockHttpServletRequest nonLoopback = contextPathDiscoveryRequest("192.0.2.10");
        assertTrue(LocalAgentDiscoveryGuard.isLocalAgentDiscoveryRequest(nonLoopback));
        assertFalse(LocalAgentDiscoveryGuard.isLoopbackLiteral(nonLoopback.getRemoteAddr()));
        assertRejectedByGuard(guard, nonLoopback);

        MockHttpServletRequest spoofedPeer = contextPathDiscoveryRequest("127.0.0.1");
        spoofedPeer.addHeader("X-Forwarded-For", "127.0.0.1");
        assertTrue(LocalAgentDiscoveryGuard.isLocalAgentDiscoveryRequest(spoofedPeer));
        assertTrue(LocalAgentDiscoveryGuard.hasForwardingHeaders(spoofedPeer));
        assertRejectedByGuard(guard, spoofedPeer);
    }

    @Test
    void discoveryPathWithoutContextPathKeepsItsExistingMatch() throws Exception {
        LocalAgentDiscoveryGuard guard = new LocalAgentDiscoveryGuard();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/local-agent-discovery/processes");
        request.setRemoteAddr("127.0.0.1");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertTrue(LocalAgentDiscoveryGuard.isLocalAgentDiscoveryRequest(request));
        guard.doFilter(request, response, new MockFilterChain());

        assertEquals(403, response.getStatus());
        assertEquals("no-store", response.getHeader("Cache-Control"));
    }

    private static MockHttpServletRequest contextPathDiscoveryRequest(String remoteAddr) {
        MockHttpServletRequest request = new MockHttpServletRequest(
                "GET", "/nexus/api/local-agent-discovery/processes");
        request.setContextPath("/nexus");
        request.setRemoteAddr(remoteAddr);
        return request;
    }

    private static void assertRejectedByGuard(LocalAgentDiscoveryGuard guard,
                                               MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean[] chainInvoked = {false};

        guard.doFilter(request, response, (servletRequest, servletResponse) -> chainInvoked[0] = true);

        assertEquals(403, response.getStatus());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertFalse(chainInvoked[0]);
    }

    @Test
    void guardIsLocalProfileOnlyAndUsesEarliestServletOrder() {
        assertEquals("!public & !funnel", AnnotationUtils.findAnnotation(LocalAgentDiscoveryGuard.class, Profile.class).value()[0]);
        assertEquals(Ordered.HIGHEST_PRECEDENCE, AnnotationUtils.findAnnotation(LocalAgentDiscoveryGuard.class, Order.class).value());
    }
}
