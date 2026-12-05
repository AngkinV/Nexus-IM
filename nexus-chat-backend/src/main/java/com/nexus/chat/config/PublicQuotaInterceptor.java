package com.nexus.chat.config;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Per-account limits for a deployment strangers can reach: how much one account may upload
 * in a day, how much the server stores in total, and how many model requests one account may
 * start. Off unless {@code nexus.quota.enabled} is true (the {@code public} profile sets it).
 * Counters live in memory and start again after a restart; the storage total is read from disk.
 */
@Component
public class PublicQuotaInterceptor implements HandlerInterceptor {
    static final String SLOT = PublicQuotaInterceptor.class.getName() + ".slot";
    private static final long DAY = 24 * 60 * 60_000L;
    /** A model request that never reports completion stops counting as running after this long. */
    private static final long SLOT_EXPIRY = 15 * 60_000L;
    private static final long STORAGE_CACHE = 30_000L;
    /** Every request that makes the server call a model on the account's behalf. */
    private static final List<String> MODEL_CALLS = List.of(
            "/api/agent/sessions/*/chat", "/api/agent/sessions/*/chat/stream", "/api/agent/sessions/*/runs/*/resume/stream",
            "/api/agent/chats/*/summarize", "/api/agent/chats/*/todo-extract", "/api/agent/chats/*/reply-suggest",
            "/api/agent/providers/*/test", "/api/agent/mcp/servers/*/test", "/api/agent/mcp/servers/*/tools/refresh",
            "/api/companion/messages", "/api/companion/messages/stream", "/api/companion/inner-voice/*",
            "/api/companion/model-test/*", "/api/companion/skills/*/versions/*/trial");
    private static final AntPathMatcher PATHS = new AntPathMatcher();

    private static final class Usage {
        long windowStart;

        Usage(long firstUse) {
            windowStart = firstUse;
        }

        long uploadedBytes;
        int modelCalls;
        final ArrayDeque<Long> running = new ArrayDeque<>();
    }

    @Autowired
    private com.nexus.chat.service.PublicQuotaLedger ledger;
    @Autowired
    private com.nexus.chat.service.PublicStorageBaseline storageBaseline;
    private static final String RESERVATION = PublicQuotaInterceptor.class.getName() + ".reservation";

    private final Map<Long, Usage> usage = new ConcurrentHashMap<>();
    private final boolean enabled;
    private final long uploadBytesPerDay;
    private final long storageBytes;
    private final int modelCallsPerDay;
    private final int concurrentModelCalls;
    private final long assumedUploadBytes;
    private final boolean knowledgeBaseWritable;
    private final List<Path> storageRoots;
    private final LongSupplier clock;
    private long storageMeasuredAt = Long.MIN_VALUE;
    private long storageUsed;

    @Autowired
    public PublicQuotaInterceptor(@Value("${nexus.quota.enabled:false}") boolean enabled,
                                  @Value("${nexus.quota.upload-bytes-per-user-per-day:524288000}") long uploadBytesPerDay,
                                  @Value("${nexus.quota.storage-bytes:5368709120}") long storageBytes,
                                  @Value("${nexus.quota.model-calls-per-user-per-day:200}") int modelCallsPerDay,
                                  @Value("${nexus.quota.concurrent-model-calls-per-user:2}") int concurrentModelCalls,
                                  @Value("${nexus.quota.assumed-upload-bytes:68157440}") long assumedUploadBytes,
                                  @Value("${nexus.quota.knowledge-base-writable:true}") boolean knowledgeBaseWritable,
                                  @Value("${nexus.quota.storage-roots:uploads,storage}") List<String> storageRoots) {
        this(enabled, uploadBytesPerDay, storageBytes, modelCallsPerDay, concurrentModelCalls, assumedUploadBytes,
                knowledgeBaseWritable, storageRoots.stream().map(Path::of).toList(), System::currentTimeMillis);
    }

    PublicQuotaInterceptor(boolean enabled, long uploadBytesPerDay, long storageBytes, int modelCallsPerDay,
                           int concurrentModelCalls, long assumedUploadBytes, boolean knowledgeBaseWritable,
                           List<Path> storageRoots, LongSupplier clock) {
        this.knowledgeBaseWritable = knowledgeBaseWritable;
        this.enabled = enabled;
        this.uploadBytesPerDay = uploadBytesPerDay;
        this.storageBytes = storageBytes;
        this.modelCallsPerDay = modelCallsPerDay;
        this.concurrentModelCalls = concurrentModelCalls;
        this.assumedUploadBytes = assumedUploadBytes;
        this.storageRoots = storageRoots;
        this.clock = clock;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        // A streamed answer is dispatched a second time when it completes; it was counted the first time.
        if (!enabled || request.getDispatcherType() != DispatcherType.REQUEST) return true;
        String method = request.getMethod();
        if (method.equals("GET") || method.equals("HEAD") || method.equals("OPTIONS")) return true;
        String path = request.getRequestURI().substring(request.getContextPath().length());

        // The shared model and motion catalog is served to every account, so no account may change it.
        if (path.startsWith("/api/companion/assets/")) {
            return refuse(response, HttpStatus.FORBIDDEN, "公共资源目录为只读");
        }
        // Ingesting a document runs third-party parsers and a vector store over a stranger's file.
        if (!knowledgeBaseWritable && (path.equals("/api/agent/knowledge") || path.startsWith("/api/agent/knowledge/"))) {
            return refuse(response, HttpStatus.FORBIDDEN, "此环境未开放知识库");
        }
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Long userId)) return true; // the handler answers 401

        long now = clock.getAsLong();
        Usage mine = usage.computeIfAbsent(userId, id -> new Usage(now));
        String contentType = request.getContentType();
        // Multipart write boundaries own their domain-specific lifecycle. Only
        // ordinary files/chunks use this request-to-physical-receipt adapter.
        if (contentType != null && contentType.toLowerCase(java.util.Locale.ROOT).startsWith("multipart/")
                && (path.equals("/api/files/upload") || path.equals("/api/files/upload/chunk"))) {
            // Admit used + incoming atomically in SQL; unknown Content-Length is conservatively bounded.
            if (request.getContentLengthLong() < 0)
                return refuse(response, HttpStatus.LENGTH_REQUIRED, "上传请求必须声明长度");
            long size = request.getContentLengthLong();
            String reservation = ledger.reserveUpload(userId, size, storageUsed(now), storageBytes, uploadBytesPerDay);
            request.setAttribute(RESERVATION, reservation);
            request.setAttribute(com.nexus.chat.service.UploadQuotaReceipt.RESOURCE_ATTRIBUTE,
                    (java.util.function.Consumer<String>) resource -> ledger.bindResource(reservation, resource));
        }
        if (method.equals("POST") && MODEL_CALLS.stream().anyMatch(pattern -> PATHS.match(pattern, path))) {
            synchronized (mine) {
                roll(mine, now);
                mine.running.removeIf(started -> now - started >= SLOT_EXPIRY);
                if (mine.running.size() >= concurrentModelCalls) {
                    return refuse(response, HttpStatus.TOO_MANY_REQUESTS, "同时进行的 AI 请求过多，请等上一个完成");
                }
                ledger.chargeModel(userId, modelCallsPerDay);
                mine.running.add(now);
                request.setAttribute(SLOT, new long[]{userId, now});
            }
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception failure) {
        if (request.getAttribute(RESERVATION) instanceof String reservation) {
            request.removeAttribute(RESERVATION);
            if (request.getAttribute(com.nexus.chat.service.UploadQuotaReceipt.ATTRIBUTE)
                    instanceof com.nexus.chat.service.UploadQuotaReceipt.Receipt receipt
                    && failure == null && response.getStatus() < 400) {
                if (receipt.consolidated()) ledger.settleVerifiedMerge(reservation, receipt.bytes(), receipt.resource());
                else ledger.settleVerifiedWrite(reservation, receipt.bytes(), receipt.resource());
            } else ledger.markOutcome(reservation, failure == null && response.getStatus() < 400);
        }
        if (!(request.getAttribute(SLOT) instanceof long[] slot)) return;
        request.removeAttribute(SLOT);
        Usage mine = usage.get(slot[0]);
        if (mine == null) return;
        synchronized (mine) {
            mine.running.removeFirstOccurrence(slot[1]);
        }
    }

    private void roll(Usage mine, long now) {
        if (now - mine.windowStart >= DAY) {
            mine.windowStart = now;
            mine.uploadedBytes = 0;
            mine.modelCalls = 0;
        }
    }

    private synchronized long storageUsed(long now) {
        if (storageMeasuredAt != Long.MIN_VALUE && now - storageMeasuredAt < STORAGE_CACHE) return storageUsed;
        try {
            storageUsed = storageBaseline.measure();
            storageMeasuredAt = now;
            return storageUsed;
        } catch (IOException | java.io.UncheckedIOException unreadable) {
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Storage baseline unavailable", unreadable);
        }
    }

    private static boolean refuse(HttpServletResponse response, HttpStatus status, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"message\":\"" + message + "\"}");
        return false;
    }
}
