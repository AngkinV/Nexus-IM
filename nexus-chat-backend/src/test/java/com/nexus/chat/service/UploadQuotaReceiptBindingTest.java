package com.nexus.chat.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic binding-boundary checks only; NOT RUN. */
class UploadQuotaReceiptBindingTest {
    @AfterEach void clearRequest() { RequestContextHolder.resetRequestAttributes(); }

    @Test void enabledWriterCannotProceedWithoutBinder() {
        RequestContextHolder.resetRequestAttributes();
        assertThrows(IllegalStateException.class, () -> UploadQuotaReceipt.writingFile("id", true));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        assertThrows(IllegalStateException.class, () -> UploadQuotaReceipt.writingFile("id", true));
    }

    @Test void releasedBindingFailurePreventsFollowingWrite() {
        var request = new MockHttpServletRequest();
        request.setAttribute(UploadQuotaReceipt.RESOURCE_ATTRIBUTE, (Consumer<String>) resource -> {
            throw new IllegalStateException("Reservation binding rejected");
        });
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        boolean[] wrote = {false};
        assertThrows(IllegalStateException.class, () -> {
            UploadQuotaReceipt.writingFile("id", true);
            wrote[0] = true;
        });
        assertFalse(wrote[0]);
    }

    @Test void binderReceivesServerResourceBeforeWrite() {
        var request = new MockHttpServletRequest();
        String[] bound = {null};
        request.setAttribute(UploadQuotaReceipt.RESOURCE_ATTRIBUTE, (Consumer<String>) resource -> bound[0] = resource);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        UploadQuotaReceipt.writingFile("id", true);
        assertEquals("file:id", bound[0]);
    }

    @Test void disabledQuotaRetainsLocalUploadCompatibility() {
        RequestContextHolder.resetRequestAttributes();
        assertDoesNotThrow(() -> UploadQuotaReceipt.writingFile("id", false));
    }
}
