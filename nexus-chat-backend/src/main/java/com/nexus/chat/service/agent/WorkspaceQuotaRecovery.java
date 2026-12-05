package com.nexus.chat.service.agent;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** Bounded confirmation retries; never deletes source data or reclaims writing leases. */
@Slf4j
@Component
@RequiredArgsConstructor
public class WorkspaceQuotaRecovery {
    private final WorkspaceQuotaLifecycle lifecycle;
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${nexus.quota.workspace-cleanup-delay-ms:60000}")
    public void retryDeletes() {
        for (var row : lifecycle.pendingDeletes()) {
            long owner = ((Number) row.get("owner_id")).longValue();
            String session = row.get("session_id").toString();
            try {
                lifecycle.locked(owner, session, () -> {
                    lifecycle.deleted(owner, session, row.get("attachment_id").toString(), row.get("operation_id").toString());
                    return null;
                });
            } catch (RuntimeException unknown) {
                // SQL unknown, residual source, or an active mutex: keep mapping + charge.
                try { lifecycle.deferDelete(owner, session, row.get("operation_id").toString()); }
                catch (RuntimeException unavailable) { log.debug("Workspace retry bookkeeping unavailable"); }
                log.debug("Workspace cleanup confirmation deferred for operation {}", row.get("operation_id"));
            }
        }
    }
}
