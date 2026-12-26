package com.nexus.chat.config;

import com.nexus.chat.controller.localagent.LocalAgentDiscoveryController;
import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.DiscoveryResponse;
import com.nexus.chat.repository.UserSessionRepository;
import com.nexus.chat.security.JwtAuthenticationFilter;
import com.nexus.chat.security.JwtTokenProvider;
import com.nexus.chat.service.AuthSessionValidator;
import com.nexus.chat.service.localagent.*;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.RequestFacade;
import org.apache.catalina.core.StandardContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static com.nexus.chat.service.localagent.LocalDiscoveryTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real production Spring security chain and real Tomcat RequestFacade. No listening container/DB. */
class LocalAgentDiscoverySecurityChainTest {
    @TempDir Path home;

    @Configuration
    @org.springframework.web.servlet.config.annotation.EnableWebMvc
    static class FixtureSecurity {
        @Bean JwtAuthenticationFilter jwtAuthenticationFilter() {
            JwtTokenProvider jwt = mock(JwtTokenProvider.class);
            when(jwt.validateToken(TOKEN)).thenReturn(true);
            when(jwt.validateToken("other.jwt.signature")).thenReturn(true);
            when(jwt.getUserIdFromToken(TOKEN)).thenReturn(41L);
            when(jwt.getUserIdFromToken("other.jwt.signature")).thenReturn(42L);
            when(jwt.getSessionTokenFromToken(anyString())).thenReturn("fixture-sid");
            when(jwt.getUsernameFromToken(anyString())).thenReturn("fixture-user");
            AuthSessionValidator validator = mock(AuthSessionValidator.class);
            when(validator.active(anyLong(), eq("fixture-sid"))).thenReturn(true);
            return new JwtAuthenticationFilter(jwt, mock(UserSessionRepository.class), validator);
        }
        @Bean AllowedOrigins allowedOrigins() { return new AllowedOrigins("", "http://127.0.0.1:5173"); }
    }

    private AnnotationConfigWebApplicationContext context() {
        var context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(FixtureSecurity.class, SecurityConfig.class); context.refresh(); return context;
    }

    private RequestFacade raw(String method, String uri, String contextPath, String peer, Map<String, String> headers, String body) {
        var coyote = new org.apache.coyote.Request();
        coyote.method().setString(method); coyote.requestURI().setString(uri); coyote.decodedURI().setString(uri);
        coyote.scheme().setString("http"); coyote.serverName().setString("127.0.0.1"); coyote.setServerPort(8080);
        coyote.remoteAddr().setString(peer); coyote.setContentLength(body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        headers.forEach((k, v) -> coyote.getMimeHeaders().addValue(k).setString(v));
        // Complete the servlet metadata hierarchy without init/start or a listening connector.
        var connector = new Connector();
        var service = new org.apache.catalina.core.StandardService();
        var engine = new org.apache.catalina.core.StandardEngine(); engine.setName("fixture");
        var host = new org.apache.catalina.core.StandardHost(); host.setName("fixture");
        service.setContainer(engine); service.addConnector(connector); engine.addChild(host);
        var context = new StandardContext(); context.setPath(contextPath); host.addChild(context);
        assertEquals(org.apache.catalina.LifecycleState.NEW, connector.getState());
        assertEquals(org.apache.catalina.LifecycleState.NEW, engine.getState());
        var request = new Request(connector); request.setCoyoteRequest(coyote);
        request.getMappingData().context = context;
        request.getMappingData().wrapperPath.setString(uri.substring(contextPath.length()));
        return new RequestFacade(request);
    }

    private MockHttpServletResponse invoke(FilterChainProxy security, LocalAgentDiscoveryController controller,
                                          HttpServletRequest request, String body) throws Exception {
        var response = new MockHttpServletResponse();
        new LocalAgentDiscoveryGuard().doFilter(request, response, (r, s) -> security.doFilter(r, s, (authorized, out) -> {
            try {
                var caller = SecurityContextHolder.getContext().getAuthentication();
                var req = (HttpServletRequest) authorized;
                var result = request.getRequestURI().endsWith("/authorization")
                        ? controller.authorize(caller, req, body) : controller.processes(caller, req);
                response.setStatus(result.getStatusCode().value());
                response.setHeader("Cache-Control", result.getHeaders().getCacheControl());
            } catch (LocalDiscoveryAccessService.Denied e) {
                response.setStatus(e.status); response.setHeader("Cache-Control", "no-store");
            }
        }));
        return response;
    }

    @Test void actualChainRequiresJwtAndDeviceProofBeforeAnyProcessRead() throws Exception {
        var f = new LocalDiscoveryTestSupport(home); var service = mock(LocalAgentDiscoveryService.class);
        var controller = new LocalAgentDiscoveryController(service, f.access);
        try (var context = context()) {
            var security = context.getBean(FilterChainProxy.class);
            var anonymous = raw("GET", f.prefix + "/processes", "", "127.0.0.1", Map.of("Origin", LocalDiscoveryAccessService.ORIGIN), "");
            assertEquals(403, invoke(security, controller, anonymous, "").getStatus());
            var jwtOnly = raw("GET", f.prefix + "/processes", "", "127.0.0.1", Map.of("Origin", LocalDiscoveryAccessService.ORIGIN, "Authorization", "Bearer " + TOKEN), "");
            var denied = invoke(security, controller, jwtOnly, "");
            assertEquals(403, denied.getStatus()); assertEquals("no-store", denied.getHeader("Cache-Control"));
            verifyNoInteractions(service);
        }
    }

    @Test void actualChainNativeConsentEnablesOnlyTheAuthenticatedOwnerAndContextPath() throws Exception {
        var f = new LocalDiscoveryTestSupport(home, "/nexus");
        var service = mock(LocalAgentDiscoveryService.class); var controller = new LocalAgentDiscoveryController(service, f.access);
        try (var context = context()) {
            var security = context.getBean(FilterChainProxy.class);
            String body = "{\"confirmed\":true}", uri = f.prefix + "/authorization";
            var consent = raw("POST", uri, "/nexus", "127.0.0.1", f.headers("POST", uri, body, TOKEN, DEVICE, NOW.toEpochMilli()), body);
            assertEquals(200, invoke(security, controller, consent, body).getStatus());
            String epoch = f.server().path("authorizationEpoch").asText();
            when(service.discoverAuthorized(epoch)).thenReturn(new DiscoveryResponse("ready", "fixture", List.of()));
            uri = f.prefix + "/processes";
            var owner = raw("GET", uri, "/nexus", "127.0.0.1", f.headers("GET", uri, "", TOKEN, DEVICE, NOW.toEpochMilli()), "");
            var accepted = invoke(security, controller, owner, "");
            assertEquals(200, accepted.getStatus()); assertEquals("no-store", accepted.getHeader("Cache-Control"));
            var other = raw("GET", uri, "/nexus", "127.0.0.1", f.headers("GET", uri, "", "other.jwt.signature", DEVICE, NOW.toEpochMilli()), "");
            assertEquals(403, invoke(security, controller, other, "").getStatus());
            verify(service, times(1)).discoverAuthorized(epoch);
        }
    }

    @Test void rawProxyPeerForwardedHeadersAndRemoteIpValveMarkerFailClosedEvenWithValidProof() throws Exception {
        var f = new LocalDiscoveryTestSupport(home); f.grant();
        var service = mock(LocalAgentDiscoveryService.class); var controller = new LocalAgentDiscoveryController(service, f.access);
        try (var context = context()) {
            var security = context.getBean(FilterChainProxy.class); String uri = f.prefix + "/processes";
            var remote = raw("GET", uri, "", "192.0.2.10", f.headers("GET", uri, "", TOKEN, DEVICE, NOW.toEpochMilli()), "");
            assertEquals(403, invoke(security, controller, remote, "").getStatus());
            var forwarded = new java.util.LinkedHashMap<>(f.headers("GET", uri, "", TOKEN, DEVICE, NOW.toEpochMilli()));
            forwarded.put("X-Forwarded-For", "127.0.0.1");
            assertEquals(403, invoke(security, controller, raw("GET", uri, "", "127.0.0.1", forwarded, ""), "").getStatus());
            var valve = raw("GET", uri, "", "127.0.0.1", f.headers("GET", uri, "", TOKEN, DEVICE, NOW.toEpochMilli()), "");
            valve.setAttribute("org.apache.tomcat.request.forwarded", Boolean.TRUE);
            assertEquals(403, invoke(security, controller, valve, "").getStatus());
            verifyNoInteractions(service);
        }
    }

    @Test void nativeOriginIsScopedAndWrongOriginsNeverReachMetadata() throws Exception {
        var f = new LocalDiscoveryTestSupport(home); f.grant();
        var service = mock(LocalAgentDiscoveryService.class); var controller = new LocalAgentDiscoveryController(service, f.access);
        try (var context = context()) {
            var security = context.getBean(FilterChainProxy.class); String uri = f.prefix + "/processes";
            var headers = new java.util.LinkedHashMap<>(f.headers("GET", uri, "", TOKEN, DEVICE, NOW.toEpochMilli()));
            headers.put("Origin", "http://127.0.0.1:5173");
            assertEquals(403, invoke(security, controller, raw("GET", uri, "", "127.0.0.1", headers, ""), "").getStatus());
            verifyNoInteractions(service);
        }
    }

    @Test void publicAndFunnelProfilesInstantiateNoLocalBridgeRegistryGuardOrController() {
        for (String profile : List.of("public", "funnel")) {
            try (var context = new AnnotationConfigApplicationContext()) {
                context.getEnvironment().setActiveProfiles(profile);
                context.register(LocalDiscoveryFiles.class, LocalDiscoveryAccessService.class, LocalClaudeSessionRegistry.class,
                        LocalAgentDiscoveryService.class, LocalAgentDiscoveryGuard.class, LocalAgentDiscoveryController.class);
                context.refresh();
                assertTrue(context.getBeansOfType(LocalDiscoveryFiles.class).isEmpty());
                assertTrue(context.getBeansOfType(LocalDiscoveryAccessService.class).isEmpty());
                assertTrue(context.getBeansOfType(LocalAgentDiscoveryController.class).isEmpty());
                assertTrue(context.getBeansOfType(LocalAgentDiscoveryGuard.class).isEmpty());
            }
        }
    }
}
