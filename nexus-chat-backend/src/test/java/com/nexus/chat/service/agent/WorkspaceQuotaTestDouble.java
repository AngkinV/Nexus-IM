package com.nexus.chat.service.agent;

import java.util.*;
import java.util.function.Supplier;
import java.nio.charset.StandardCharsets;

/** Synthetic workspace SQL source receipts only; no filesystem, Spring or real DB. */
final class WorkspaceQuotaTestDouble extends WorkspaceQuotaLifecycle {
    record Lease(long owner, String session, String attachment, long peak, long incoming) {}
    final Map<String, Lease> leases = new LinkedHashMap<>();
    final Set<String> verified = new HashSet<>();
    boolean quotaFail;
    boolean unknownCleanup;
    private final AgentWorkbenchTestStore store;
    WorkspaceQuotaTestDouble(AgentWorkbenchTestStore store) { super(null, null); this.store = store; }
    @Override public <T> T locked(long owner, String session, Supplier<T> action) {
        identity(owner, session);
        return action.get();
    }
    @Override public String begin(long owner, String session, String attachment, long peak, long incoming, boolean deleting) {
        identity(owner, session);
        if (attachment == null || !attachment.matches("[A-Za-z0-9_-]{1,64}") || peak < 0 || incoming < 0)
            throw new IllegalArgumentException("Invalid workspace lease");
        if (quotaFail) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.INSUFFICIENT_STORAGE);
        String operation = UUID.randomUUID().toString();
        leases.put(operation, new Lease(owner, session, attachment, peak, incoming));
        return operation;
    }
    @Override public void receipt(long owner, String session, String operation, long expected) {
        Lease lease = leases.get(operation);
        if (lease == null || lease.owner()!=owner || !lease.session().equals(session)) throw new IllegalStateException("Foreign lease");
        var workspace = store.savedWorkspaces.get(session);
        long actual = 0;
        if (workspace != null) {
            actual = workspace.getAttachmentsJson().getBytes(StandardCharsets.UTF_8).length + workspace.getTasksJson().getBytes(StandardCharsets.UTF_8).length;
            for (var bytes : workspace.getUploadBytes().values()) actual += bytes.length;
        }
        if (actual != expected) throw new IllegalStateException("Unknown snapshot");
        verified.add(operation);
    }
    @Override public void deleted(long owner, String session, String attachment, String operation) {
        identity(owner, session);
        if (unknownCleanup) throw new IllegalStateException("Unknown SQL cleanup");
        var workspace = store.savedWorkspaces.get(session);
        if (workspace != null && ("workspace".equals(attachment) || workspace.getUploadBytes().containsKey(attachment))) throw new IllegalStateException("Residual source");
        if (workspace != null) {
            try {
                for (var item : store.mapper.readTree(workspace.getAttachmentsJson()))
                    if (attachment.equals(item.path("id").asText())) throw new IllegalStateException("Residual attachment metadata");
            } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                throw new IllegalStateException("Unknown attachment metadata", ex);
            }
        }
        Lease lease = leases.get(operation);
        if (lease == null || lease.owner()!=owner || !lease.session().equals(session)) throw new IllegalStateException("Foreign lease");
        verified.add(operation);
    }
    @Override public boolean known(long owner, String session, String attachment) {
        return leases.values().stream().anyMatch(l -> l.owner()==owner && l.session().equals(session) && l.attachment().equals(attachment));
    }
}
