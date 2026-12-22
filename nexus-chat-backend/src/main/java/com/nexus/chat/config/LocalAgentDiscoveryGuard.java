package com.nexus.chat.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.nexus.chat.service.localagent.LocalDiscoveryAccessService;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;

@Component
@Profile("!public & !funnel")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LocalAgentDiscoveryGuard extends OncePerRequestFilter {
    private static final String ROUTE_PREFIX = "/api/local-agent-discovery/";
    private static final String TOMCAT_REQUEST_FACADE = "org.apache.catalina.connector.RequestFacade";
    private static final String DENIED_BODY = "Local agent discovery requires a direct loopback connection";
    private static final Set<String> FORWARDED_HEADERS = Set.of(
            "forwarded",
            "x-real-ip",
            "x-original-host",
            "x-original-proto",
            "x-original-port",
            "x-original-url",
            "x-rewrite-url",
            "x-host",
            "true-client-ip",
            "cf-connecting-ip",
            "fastly-client-ip",
            "x-client-ip",
            "x-cluster-client-ip",
            "client-ip",
            "x-proxyuser-ip",
            "front-end-https"
    );

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !isLocalAgentDiscoveryRequest(request);
    }

    static boolean isLocalAgentDiscoveryRequest(HttpServletRequest request) {
        String requestUri = request.getRequestURI();
        if (requestUri == null) {
            return false;
        }

        String contextPath = request.getContextPath();
        if (contextPath == null || contextPath.isEmpty()) {
            return requestUri.startsWith(ROUTE_PREFIX);
        }
        if (!requestUri.startsWith(contextPath)) {
            return false;
        }
        int contextPathEnd = contextPath.length();
        if (requestUri.length() > contextPathEnd && requestUri.charAt(contextPathEnd) != '/') {
            return false;
        }
        return requestUri.substring(contextPathEnd).startsWith(ROUTE_PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        HttpServletRequest rawRequest = unwrapToContainerRequest(request);
        if (rawRequest == null
                || !isRawTomcatRequest(rawRequest)
                || hasForwardingHeaders(rawRequest)
                || rawRequest.getAttribute("org.apache.tomcat.request.forwarded") != null
                || !isLoopbackLiteral(rawRequest.getRemoteAddr())
                || !LocalDiscoveryAccessService.ORIGIN.equals(rawRequest.getHeader("Origin"))
                || rawRequest.getContentLengthLong() > 256
                || ("POST".equals(rawRequest.getMethod()) && rawRequest.getContentLengthLong() < 0)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setHeader("Cache-Control", "no-store");
            response.setContentType("text/plain;charset=UTF-8");
            response.getWriter().write(DENIED_BODY);
            return;
        }
        filterChain.doFilter(request, response);
    }

    static HttpServletRequest unwrapToContainerRequest(HttpServletRequest request) {
        ServletRequest current = request;
        Set<ServletRequest> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        while (current instanceof ServletRequestWrapper wrapper && seen.add(current)) {
            current = wrapper.getRequest();
        }
        return current instanceof HttpServletRequest rawRequest ? rawRequest : null;
    }

    static boolean isRawTomcatRequest(HttpServletRequest request) {
        return request != null && TOMCAT_REQUEST_FACADE.equals(request.getClass().getName());
    }

    static boolean hasForwardingHeaders(HttpServletRequest rawRequest) {
        Enumeration<String> names = rawRequest.getHeaderNames();
        if (names == null) {
            return false;
        }
        while (names.hasMoreElements()) {
            String name = names.nextElement().toLowerCase(Locale.ROOT);
            if (name.startsWith("x-forwarded-") || FORWARDED_HEADERS.contains(name)) {
                return true;
            }
        }
        return false;
    }

    static boolean isLoopbackLiteral(String address) {
        if (address == null || address.isBlank() || address.indexOf('%') >= 0) {
            return false;
        }
        if (address.indexOf(':') < 0) {
            if (!address.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
                return false;
            }
            String[] octets = address.split("\\.");
            try {
                int first = Integer.parseInt(octets[0]);
                for (String octet : octets) {
                    if (Integer.parseInt(octet) > 255) {
                        return false;
                    }
                }
                return first == 127;
            } catch (NumberFormatException exception) {
                return false;
            }
        }
        if (!address.matches("[0-9a-fA-F:.]+")) {
            return false;
        }
        try {
            return InetAddress.getByName(address).isLoopbackAddress();
        } catch (UnknownHostException exception) {
            return false;
        }
    }
}
