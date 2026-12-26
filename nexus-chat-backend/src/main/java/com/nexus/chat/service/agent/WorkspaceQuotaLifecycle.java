package com.nexus.chat.service.agent;

import com.nexus.chat.service.PublicStorageBaseline;
import com.nexus.chat.storage.UploadMutex;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Supplier;

/** The actual root is SQL, not a local attachment directory. All mutators and
 * recovery hold the same stable cross-process owner/session mutex. Journal
 * transactions commit before the repository transaction writes BLOBs/JSON. */
@Service
@org.springframework.context.annotation.DependsOn("sourceJournalSchemaInitializer")
@RequiredArgsConstructor
public class WorkspaceQuotaLifecycle {
    private final JdbcTemplate jdbc;
    private final PublicStorageBaseline baseline;
    @Value("${nexus.quota.enabled:false}") private boolean enabled;
    @Value("${nexus.quota.storage-bytes:5368709120}") private long storageCap;
    @Value("${nexus.quota.upload-bytes-per-user-per-day:524288000}") private long dailyCap;

    public <T> T locked(long owner, String session, Supplier<T> action) {
        identity(owner, session);
        String key = AgentWorkspaceService.sha256(owner + ":" + session);
        try (var ignored = UploadMutex.acquire(Path.of("storage/workspace-locks"), key)) {
            return action.get();
        } catch (java.io.IOException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Workspace active or lock unavailable", ex);
        }
    }

    static void identity(long owner, String session) {
        if (owner <= 0 || session == null || !session.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("Invalid workspace identity");
    }

    /** Actual persisted BLOB + both JSON columns; no ORM cache or HTTP receipt. */
    long measured(long owner, String session) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(OCTET_LENGTH(w.attachments_json)+OCTET_LENGTH(w.tasks_json)+COALESCE((SELECT SUM(OCTET_LENGTH(u.file_bytes)) FROM agent_workspace_upload u WHERE u.workspace_id=w.id),0)),0) FROM agent_workspace w WHERE w.user_id=? AND w.session_id=?", Long.class, owner, session);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public String begin(long owner, String session, String attachment, long peak, long incoming, boolean deleting) {
        identity(owner, session);
        if (attachment == null || !attachment.matches("[A-Za-z0-9_-]{1,64}") || peak < 0 || incoming < 0)
            throw new IllegalArgumentException("Invalid workspace lease");
        long measured = measured(owner, session);
        if (enabled) {
            try {
                jdbc.update("INSERT IGNORE INTO public_storage_ledger (id,occupied_bytes) VALUES (1,?)", baseline.measure());
            } catch (java.io.IOException ex) { throw new java.io.UncheckedIOException(ex); }
            jdbc.queryForObject("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE", Integer.class);
        }
        jdbc.update("INSERT IGNORE INTO workspace_quota_ledger (owner_id,session_id,charged_bytes,quota_initialized) VALUES (?,?,0,FALSE)", owner, session);
        var row = jdbc.queryForMap("SELECT charged_bytes,quota_initialized FROM workspace_quota_ledger WHERE owner_id=? AND session_id=? FOR UPDATE", owner, session);
        if (enabled) {
            boolean initialized = Boolean.TRUE.equals(row.get("quota_initialized")) || row.get("quota_initialized") instanceof Number n && n.intValue()!=0;
            long charged = ((Number) row.get("charged_bytes")).longValue();
            long extra = Math.addExact(peak, initialized ? Math.max(0, measured-charged) : 0);
            long used = jdbc.queryForObject("SELECT occupied_bytes FROM public_storage_ledger WHERE id=1", Long.class);
            if (extra > storageCap || used > storageCap-extra) throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE, "Public quota exceeded");
            LocalDate day = LocalDate.now(ZoneOffset.UTC);
            if (incoming > 0) {
                jdbc.update("INSERT IGNORE INTO public_day_ledger (user_id,usage_day,upload_bytes,model_calls) VALUES (?,?,0,0)", owner, day);
                long uploaded = jdbc.queryForObject("SELECT upload_bytes FROM public_day_ledger WHERE user_id=? AND usage_day=? FOR UPDATE", Long.class, owner, day);
                if (incoming > dailyCap || uploaded > dailyCap-incoming) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Public quota exceeded");
                jdbc.update("UPDATE public_day_ledger SET upload_bytes=upload_bytes+? WHERE user_id=? AND usage_day=?", incoming, owner, day);
            }
            jdbc.update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes+? WHERE id=1", extra);
            jdbc.update("UPDATE workspace_quota_ledger SET charged_bytes=?,quota_initialized=TRUE WHERE owner_id=? AND session_id=?", Math.addExact(initialized ? charged : measured, extra), owner, session);
        }
        String operation = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workspace_source_journal (operation_id,owner_id,session_id,attachment_id,root_alias,target_relative,state) VALUES (?,?,?,?,'workspace-sql',?,?)", operation, owner, session, attachment, session + "/" + attachment, deleting ? "deleting" : "writing");
        return operation;
    }

    /** Caller holds mutex. Exact SQL read proves retained snapshot, including failed writes.
     * Unknown DB outcomes throw and leave the durable mapping and capacity untouched. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void receipt(long owner, String session, String operation, long expected) {
        if (enabled) jdbc.queryForObject("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE", Integer.class);
        var account = jdbc.queryForMap("SELECT charged_bytes,quota_initialized FROM workspace_quota_ledger WHERE owner_id=? AND session_id=? FOR UPDATE", owner, session);
        var rows = jdbc.queryForList("SELECT * FROM workspace_source_journal WHERE operation_id=? AND owner_id=? AND session_id=? AND root_alias='workspace-sql' FOR UPDATE", operation, owner, session);
        if (rows.size()!=1) throw new IllegalStateException("Missing workspace lease");
        long actual = measured(owner, session);
        if (actual != expected) throw new IllegalStateException("Workspace receipt unknown");
        if (enabled && (Boolean.TRUE.equals(account.get("quota_initialized")) || account.get("quota_initialized") instanceof Number n && n.intValue()!=0)) {
            long charged = ((Number) account.get("charged_bytes")).longValue();
            if (actual > charged) throw new IllegalStateException("Workspace exceeded lease");
            jdbc.update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1", charged-actual);
            jdbc.update("UPDATE workspace_quota_ledger SET charged_bytes=? WHERE owner_id=? AND session_id=?", actual, owner, session);
        }
        jdbc.update("UPDATE workspace_source_journal SET state='verified' WHERE operation_id=?", operation);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void deleted(long owner, String session, String attachment, String operation) {
        identity(owner, session);
        if ("workspace".equals(attachment)) {
            Long count = jdbc.queryForObject("SELECT COUNT(*) FROM agent_workspace WHERE user_id=? AND session_id=?", Long.class, owner, session);
            if (count != 0) throw new IllegalStateException("Workspace absence unknown");
        } else {
            Long count = jdbc.queryForObject("SELECT COUNT(*) FROM agent_workspace w WHERE w.user_id=? AND w.session_id=? AND (EXISTS (SELECT 1 FROM agent_workspace_upload u WHERE u.workspace_id=w.id AND u.attachment_id=?) OR JSON_SEARCH(w.attachments_json,'one',?,NULL,'$[*].id') IS NOT NULL)", Long.class, owner, session, attachment, attachment);
            if (count != 0) throw new IllegalStateException("Attachment absence unknown");
        }
        receipt(owner, session, operation, measured(owner, session));
    }

    public boolean known(long owner, String session, String attachment) {
        return !jdbc.queryForList("SELECT operation_id FROM workspace_source_journal WHERE owner_id=? AND session_id=? AND attachment_id=? AND root_alias='workspace-sql' LIMIT 1", owner, session, attachment).isEmpty();
    }

    /** Discovery only. No expiry-based release and no cleanup of active/uncertain writes. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void deferDelete(long owner, String session, String operation) {
        jdbc.update("UPDATE workspace_source_journal SET retry_attempts=retry_attempts+1,retry_at=DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 5 MINUTE) WHERE operation_id=? AND owner_id=? AND session_id=? AND state='deleting' AND retry_attempts<8", operation, owner, session);
    }

    public List<Map<String,Object>> pendingDeletes() {
        return jdbc.queryForList("SELECT operation_id,owner_id,session_id,attachment_id FROM workspace_source_journal WHERE state='deleting' AND retry_attempts<8 AND retry_at<=CURRENT_TIMESTAMP ORDER BY retry_at,operation_id LIMIT 50");
    }
}
