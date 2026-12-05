package com.nexus.chat.service;

import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Server-only physical-write receipts, never read from client fields. */
public final class UploadQuotaReceipt {
    private UploadQuotaReceipt() {}
    public static final String ATTRIBUTE = UploadQuotaReceipt.class.getName();
    public static final String RESOURCE_ATTRIBUTE = ATTRIBUTE + ".resource";
    /** Bind before any write; even an interrupted write remains attributable for cleanup. */
    public static void writingFile(String fileId) {
        writingFile(fileId, false);
    }

    /** Quota-enabled file endpoints must fail closed if admission wiring is missing. */
    @SuppressWarnings("unchecked")
    public static void writingFile(String fileId, boolean quotaEnabled) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                && attributes.getRequest().getAttribute(RESOURCE_ATTRIBUTE) instanceof java.util.function.Consumer<?> binder) {
            ((java.util.function.Consumer<String>) binder).accept("file:" + fileId);
        } else if (quotaEnabled) {
            throw new IllegalStateException("Missing upload reservation binding");
        }
    }
    public record Receipt(long bytes, String resource, boolean consolidated) {
        public Receipt(long bytes, String resource) { this(bytes, resource, false); }
    }
    public static void mergedFileWritten(long bytes, String fileId) { record(new Receipt(bytes, "file:" + fileId, true)); }
    public static void singleFileWritten(long bytes, String fileId) { record(new Receipt(bytes,"file:" + fileId)); }
    public static void noWrite() { record(new Receipt(0,null)); }
    private static void record(Receipt receipt) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)
            attributes.getRequest().setAttribute(ATTRIBUTE,receipt);
    }
}
