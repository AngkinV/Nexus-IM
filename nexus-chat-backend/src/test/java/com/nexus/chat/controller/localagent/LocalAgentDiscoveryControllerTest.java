package com.nexus.chat.controller.localagent;

import com.nexus.chat.dto.localagent.LocalAgentDiscoveryDtos.DiscoveryResponse;
import com.nexus.chat.service.localagent.LocalAgentDiscoveryService;
import com.nexus.chat.service.localagent.LocalDiscoveryAccessService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LocalAgentDiscoveryControllerTest {
    @Test void rejectsAnonymousCallerBeforeConsultingDiscoveryService() {
        var service = mock(LocalAgentDiscoveryService.class); var access = mock(LocalDiscoveryAccessService.class);
        var request = new MockHttpServletRequest();
        when(access.requireAuthorization(null, request)).thenThrow(new LocalDiscoveryAccessService.Denied(401, "LOCAL_SIGN_IN_REQUIRED"));
        var controller = new LocalAgentDiscoveryController(service, access);
        var error = assertThrows(LocalDiscoveryAccessService.Denied.class, () -> controller.processes(null, request));
        var response = controller.denied(error);
        assertEquals(401, response.getStatusCode().value()); assertEquals("unauthorized", response.getBody().get("status"));
        assertEquals("no-store", response.getHeaders().getCacheControl()); verifyNoInteractions(service);
    }

    @Test void authenticatedButUnprovedCallerCannotGetEvenProcessMetadata() {
        var service = mock(LocalAgentDiscoveryService.class); var access = mock(LocalDiscoveryAccessService.class);
        var request = new MockHttpServletRequest(); var caller = mock(Authentication.class);
        when(access.requireAuthorization(caller, request)).thenThrow(new LocalDiscoveryAccessService.Denied(403, "LOCAL_DEVICE_PROOF_REQUIRED"));
        var controller = new LocalAgentDiscoveryController(service, access);
        assertEquals(403, assertThrows(LocalDiscoveryAccessService.Denied.class, () -> controller.processes(caller, request)).status);
        verifyNoInteractions(service);
    }

    @Test void provenCallerReceivesExplicitDiscoveryStateWithoutCaching() {
        var service = mock(LocalAgentDiscoveryService.class); var access = mock(LocalDiscoveryAccessService.class);
        var request = new MockHttpServletRequest(); var caller = mock(Authentication.class);
        var disabled = new DiscoveryResponse("disabled", "Local agent discovery is disabled", List.of());
        when(access.requireAuthorization(caller, request)).thenReturn("fixture-epoch");
        when(service.discoverAuthorized("fixture-epoch")).thenReturn(disabled);
        var response = new LocalAgentDiscoveryController(service, access).processes(caller, request);
        assertEquals(200, response.getStatusCode().value()); assertEquals("no-store", response.getHeaders().getCacheControl());
        assertEquals(disabled, response.getBody());
    }

    @Test void routeIsLocalOnlyAndUsesTheExpectedGetPath() throws Exception {
        assertEquals("/api/local-agent-discovery", AnnotationUtils.findAnnotation(LocalAgentDiscoveryController.class, RequestMapping.class).value()[0]);
        assertEquals("/processes", AnnotationUtils.findAnnotation(LocalAgentDiscoveryController.class.getMethod("processes", Authentication.class, jakarta.servlet.http.HttpServletRequest.class), GetMapping.class).value()[0]);
        assertEquals("!public & !funnel", AnnotationUtils.findAnnotation(LocalAgentDiscoveryController.class, Profile.class).value()[0]);
        assertNotNull(AnnotationUtils.findAnnotation(LocalAgentDiscoveryService.class, Profile.class));
    }
}
