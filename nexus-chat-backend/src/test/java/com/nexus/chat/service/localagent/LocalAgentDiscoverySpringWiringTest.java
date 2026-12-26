package com.nexus.chat.service.localagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.config.LocalAgentDiscoveryGuard;
import com.nexus.chat.controller.localagent.LocalAgentDiscoveryController;
import com.nexus.chat.service.localagent.LocalDiscoveryAccessService.Denied;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real Spring constructor selection with isolated local files and no process enumeration. */
class LocalAgentDiscoverySpringWiringTest {
    private static final String EPOCH = "fixture-authorization-epoch";
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path home;

    @Test
    void defaultContextWiresRealControllerServiceAndAutowiredRegistryConstructor() throws Exception {
        try (Fixture fixture = localContext(new MockEnvironment())) {
            var context = fixture.context();
            LocalAgentDiscoveryService service = context.getBean(LocalAgentDiscoveryService.class);
            LocalClaudeSessionRegistry registry = context.getBean(LocalClaudeSessionRegistry.class);
            LocalPiSessionRegistry piRegistry = context.getBean(LocalPiSessionRegistry.class);
            LocalCodexSessionRegistry codexRegistry = context.getBean(LocalCodexSessionRegistry.class);
            LocalAgentDiscoveryController controller = context.getBean(LocalAgentDiscoveryController.class);

            assertSame(registry, ReflectionTestUtils.getField(service, "registry"));
            assertSame(piRegistry, ReflectionTestUtils.getField(service, "piRegistry"));
            assertSame(codexRegistry, ReflectionTestUtils.getField(service, "codexRegistry"));
            assertSame(service, ReflectionTestUtils.getField(controller, "discoveryService"));
            assertSame(fixture.access(), ReflectionTestUtils.getField(controller, "access"));
            assertNotNull(LocalAgentDiscoveryService.class
                    .getConstructor(LocalClaudeSessionRegistry.class, LocalPiSessionRegistry.class, LocalCodexSessionRegistry.class)
                    .getAnnotation(Autowired.class));
            assertNotNull(LocalAgentDiscoveryService.class.getConstructor(LocalClaudeSessionRegistry.class, LocalPiSessionRegistry.class));
            assertNotNull(LocalAgentDiscoveryService.class.getConstructor(LocalClaudeSessionRegistry.class));
            assertEquals(2, LocalAgentDiscoveryController.class.getConstructors()[0].getParameterCount());
            verifyNoInteractions(fixture.files());
        }
    }

    @Test
    void anonymousRequestIsRejectedBeforeRegistryOrProcessDiscovery() {
        try (Fixture fixture = localContext(new MockEnvironment())) {
            var inventory = preventProcessEnumeration(fixture.context());
            MockHttpServletRequest request = request("/api/local-agent-discovery/processes");
            when(fixture.access().requireAuthorization(null, request))
                    .thenThrow(new Denied(401, "LOCAL_SIGN_IN_REQUIRED"));

            Denied failure = assertThrows(Denied.class,
                    () -> fixture.context().getBean(LocalAgentDiscoveryController.class).processes(null, request));
            var response = fixture.context().getBean(LocalAgentDiscoveryController.class).denied(failure);

            assertEquals(401, response.getStatusCode().value());
            assertEquals("no-store", response.getHeaders().getCacheControl());
            verify(fixture.access()).requireAuthorization(null, request);
            verifyNoInteractions(fixture.files(), inventory);
        }
    }

    @Test
    void authenticatedRequestWithoutDeviceProofDoesNotReadFilesOrEnumerateProcesses() {
        try (Fixture fixture = localContext(new MockEnvironment())) {
            var inventory = preventProcessEnumeration(fixture.context());
            MockHttpServletRequest request = request("/api/local-agent-discovery/processes");
            Authentication caller = mock(Authentication.class);
            when(fixture.access().requireAuthorization(caller, request))
                    .thenThrow(new Denied(403, "LOCAL_DEVICE_PROOF_REQUIRED"));

            Denied failure = assertThrows(Denied.class,
                    () -> fixture.context().getBean(LocalAgentDiscoveryController.class).processes(caller, request));

            assertEquals(403, failure.status);
            verify(fixture.access()).requireAuthorization(caller, request);
            verifyNoInteractions(fixture.files(), inventory);
        }
    }

    @Test
    void authorizedButUnconfiguredRegistryReturnsSetupRequiredWithoutProcessInventory() throws Exception {
        try (Fixture fixture = localContext(new MockEnvironment())) {
            var inventory = preventProcessEnumeration(fixture.context());
            MockHttpServletRequest request = request("/api/local-agent-discovery/processes");
            Authentication caller = mock(Authentication.class);
            when(fixture.access().requireAuthorization(caller, request)).thenReturn(EPOCH);
            when(fixture.files().read("claude/hook-state.json", 16384)).thenReturn(null);

            var response = fixture.context().getBean(LocalAgentDiscoveryController.class).processes(caller, request);

            assertEquals(200, response.getStatusCode().value());
            assertEquals("no-store", response.getHeaders().getCacheControl());
            assertEquals("setup_required", response.getBody().status());
            verify(fixture.files()).read("claude/hook-state.json", 16384);
            verifyNoMoreInteractions(fixture.files());
            verifyNoInteractions(inventory);
            verify(fixture.access()).requireCurrentEpoch(caller, request, EPOCH);
        }
    }

    @Test
    void contextFailsWithoutThePiRegistryRatherThanSilentlySelectingTheLegacyConstructor() {
        var context = new AnnotationConfigApplicationContext();
        context.setEnvironment(new MockEnvironment());
        context.getBeanFactory().registerSingleton("isolatedLocalDiscoveryFiles", mock(LocalDiscoveryFiles.class));
        context.getBeanFactory().registerSingleton("isolatedObjectMapper", new ObjectMapper());
        context.register(LocalClaudeSessionRegistry.class, LocalCodexSessionRegistry.class, LocalAgentDiscoveryService.class);
        assertThrows(org.springframework.beans.factory.BeanCreationException.class, context::refresh);
        context.close();
    }

    @Test
    void contextFailsWithoutCodexRatherThanSilentlySelectingACompatibilityConstructor() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(new MockEnvironment());
            context.getBeanFactory().registerSingleton("isolatedLocalDiscoveryFiles", mock(LocalDiscoveryFiles.class));
            context.getBeanFactory().registerSingleton("isolatedObjectMapper", new ObjectMapper());
            context.register(LocalClaudeSessionRegistry.class, LocalPiSessionRegistry.class, LocalAgentDiscoveryService.class);
            assertThrows(org.springframework.beans.factory.BeanCreationException.class, context::refresh);
        }
    }

    @Test
    void realThreeRegistryContextReadsSyntheticCodexMetadataThroughTheActualController() throws Exception {
        var fixture = new LocalDiscoveryTestSupport(home);
        String epoch = fixture.grant();
        fixture.write("claude/hook-state.json", java.util.Map.of("version", 1, "enabled", true, "authorizationEpoch", epoch));
        java.nio.file.Files.createDirectory(home.resolve(".nexus/local-agent-discovery/codex"),
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        com.fasterxml.jackson.databind.node.ObjectNode state;
        try (var input = getClass().getResourceAsStream("/local-agent-discovery/wire-contract.json")) {
            assertNotNull(input);
            state = fixture.mapper.readTree(input).path("codexMetadata").deepCopy();
        }
        state.put("authorizationEpoch", epoch);
        for (var row : state.path("records")) ((com.fasterxml.jackson.databind.node.ObjectNode) row).put("authorizationEpoch", epoch);
        fixture.write("codex/registry.json", state);
        try (var context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(new MockEnvironment());
            context.getBeanFactory().registerSingleton("isolatedLocalDiscoveryFiles", fixture.files);
            context.getBeanFactory().registerSingleton("isolatedObjectMapper", fixture.mapper);
            context.getBeanFactory().registerSingleton("isolatedLocalDiscoveryAccess", fixture.access);
            context.register(LocalClaudeSessionRegistry.class, LocalPiSessionRegistry.class, LocalCodexSessionRegistry.class,
                    LocalAgentDiscoveryService.class, LocalAgentDiscoveryController.class);
            context.refresh();
            var service = context.getBean(LocalAgentDiscoveryService.class);
            java.util.function.Supplier<java.util.stream.Stream<ProcessHandle>> inventory = java.util.stream.Stream::empty;
            ReflectionTestUtils.setField(service, "processInventory", inventory);
            assertSame(context.getBean(LocalCodexSessionRegistry.class), ReflectionTestUtils.getField(service, "codexRegistry"));
            var response = context.getBean(LocalAgentDiscoveryController.class).processes(
                    LocalDiscoveryTestSupport.caller(41), fixture.signed("GET", "/processes", ""));
            assertEquals("no-store", response.getHeaders().getCacheControl());
            assertEquals("ready", response.getBody().status());
            assertTrue(response.getBody().processes().isEmpty());
            assertEquals(1, response.getBody().sessions().size());
            var codex = response.getBody().sessions().get(0);
            assertEquals("codex", codex.agentKind()); assertEquals("codex-hook", codex.source());
            assertEquals("unmatched", codex.lifecycle()); assertEquals("unknown", codex.taskState());
            assertNull(codex.sessionId()); assertNull(codex.processId()); assertFalse(codex.processAlive());
            assertTrue(codex.observationOnly()); assertTrue(codex.capabilities().isEmpty());
            assertEquals(epoch, codex.authorizationEpoch());
        }
    }

    @Test
    void publicProfileDoesNotRegisterLocalDiscoveryBeans() {
        assertExcluded("public");
    }

    @Test
    void funnelProfileDoesNotRegisterLocalDiscoveryBeans() {
        assertExcluded("funnel");
    }

    @Test
    void mixedLocalAndPublicProfilesRemainFailClosed() {
        assertExcluded("local", "public");
        assertExcluded("local", "funnel");
        assertExcluded("public", "funnel");
    }

    private static Fixture localContext(MockEnvironment environment) {
        var context = new AnnotationConfigApplicationContext();
        context.setEnvironment(environment);
        var files = mock(LocalDiscoveryFiles.class);
        var access = mock(LocalDiscoveryAccessService.class);
        context.getBeanFactory().registerSingleton("isolatedLocalDiscoveryFiles", files);
        context.getBeanFactory().registerSingleton("isolatedObjectMapper", new ObjectMapper());
        context.getBeanFactory().registerSingleton("isolatedLocalDiscoveryAccess", access);
        // Registering the actual production classes exercises their declared constructors and profiles.
        context.register(LocalClaudeSessionRegistry.class, LocalPiSessionRegistry.class, LocalCodexSessionRegistry.class, LocalAgentDiscoveryService.class,
                LocalAgentDiscoveryController.class);
        context.refresh();
        return new Fixture(context, files, access);
    }

    private static void assertExcluded(String... profiles) {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles(profiles);
            context.register(LocalDiscoveryFiles.class, LocalDiscoveryAccessService.class,
                    LocalClaudeSessionRegistry.class, LocalPiSessionRegistry.class, LocalCodexSessionRegistry.class, LocalAgentDiscoveryService.class,
                    LocalAgentDiscoveryGuard.class, LocalAgentDiscoveryController.class);
            context.refresh();
            assertTrue(context.getBeansOfType(LocalDiscoveryFiles.class).isEmpty());
            assertTrue(context.getBeansOfType(LocalDiscoveryAccessService.class).isEmpty());
            assertTrue(context.getBeansOfType(LocalClaudeSessionRegistry.class).isEmpty());
            assertTrue(context.getBeansOfType(LocalPiSessionRegistry.class).isEmpty());
            assertTrue(context.getBeansOfType(LocalCodexSessionRegistry.class).isEmpty());
            assertTrue(context.getBeansOfType(LocalAgentDiscoveryService.class).isEmpty());
            assertTrue(context.getBeansOfType(LocalAgentDiscoveryGuard.class).isEmpty());
            assertTrue(context.getBeansOfType(LocalAgentDiscoveryController.class).isEmpty());
        }
    }

    private static java.util.function.Supplier<java.util.stream.Stream<ProcessHandle>> preventProcessEnumeration(
            AnnotationConfigApplicationContext context) {
        var inventory = mock(java.util.function.Supplier.class);
        ReflectionTestUtils.setField(context.getBean(LocalAgentDiscoveryService.class), "processInventory", inventory);
        return inventory;
    }

    private static MockHttpServletRequest request(String uri) {
        return new MockHttpServletRequest("GET", uri);
    }

    private record Fixture(AnnotationConfigApplicationContext context, LocalDiscoveryFiles files,
                           LocalDiscoveryAccessService access) implements AutoCloseable {
        @Override public void close() { context.close(); }
    }
}
