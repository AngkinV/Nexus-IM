package com.nexus.chat.config;

import com.nexus.chat.service.PublicQuotaLedger;
import com.nexus.chat.service.UploadQuotaReceipt;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** KB-only interceptor contract; synthetic, NOT EXECUTED. */
class KnowledgeQuotaInterceptorTest {
    @Test void kbMultipartGetsNeitherEnvelopeAdmissionNorUnwiredBinding() throws Exception {
        var ledger = mock(PublicQuotaLedger.class);
        var interceptor = new PublicQuotaInterceptor(true, 100, 100, 10, 2, 100, true, List.of(), () -> 1L);
        ReflectionTestUtils.setField(interceptor, "ledger", ledger);
        var request = new MockHttpServletRequest("POST", "/api/agent/knowledge/kb_0123456789abcdef/documents");
        request.setContentType("multipart/form-data"); // unknown HTTP length; payload admission belongs to service.
        var response = new MockHttpServletResponse();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(7L, null, List.of()));
        try {
            assertTrue(interceptor.preHandle(request, response, new Object()));
            assertNull(request.getAttribute(UploadQuotaReceipt.RESOURCE_ATTRIBUTE));
            interceptor.afterCompletion(request, response, new Object(), null);
            verifyNoInteractions(ledger);
        } finally { SecurityContextHolder.clearContext(); }
    }
    @Test void publicKnowledgeGateStaysClosedBeforeAnyQuotaAdmission() throws Exception {
        var ledger = mock(PublicQuotaLedger.class);
        var interceptor = new PublicQuotaInterceptor(true, 100, 100, 10, 2, 100, false, List.of(), () -> 1L);
        ReflectionTestUtils.setField(interceptor, "ledger", ledger);
        var request = new MockHttpServletRequest("POST", "/api/agent/knowledge/kb_0123456789abcdef/documents");
        request.setContentType("multipart/form-data");
        var response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(403, response.getStatus()); verifyNoInteractions(ledger);
    }
}
