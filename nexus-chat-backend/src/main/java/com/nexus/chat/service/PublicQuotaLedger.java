package com.nexus.chat.service;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.time.Clock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Durable admission ledger. Unknown write outcomes remain reserved, never guessed free. */
@Service
public class PublicQuotaLedger {
    private final JdbcTemplate jdbc;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public PublicQuotaLedger(JdbcTemplate jdbc) {
        this(jdbc, Clock.systemUTC());
    }

    public PublicQuotaLedger(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = java.util.Objects.requireNonNull(clock).withZone(ZoneOffset.UTC);
    }

    @Transactional
    public String reserveUpload(long user, long incoming, long baseline, long storageCap, long dailyCap) {
        if (incoming < 0 || incoming > Long.MAX_VALUE / 2) reject(HttpStatus.BAD_REQUEST);
        // Chunk merge temporarily holds both chunks and final output. Conservative physical reservation.
        long physical = incoming * 2;
        lockStorage(baseline);
        long used = jdbc.queryForObject("SELECT occupied_bytes FROM public_storage_ledger WHERE id=1", Long.class);
        if (physical > storageCap || used > storageCap - physical) reject(HttpStatus.INSUFFICIENT_STORAGE);
        LocalDate day = LocalDate.now(clock);
        lockDay(user, day);
        long uploaded = jdbc.queryForObject("SELECT upload_bytes FROM public_day_ledger WHERE user_id=? AND usage_day=?", Long.class, user, day);
        if (incoming > dailyCap || uploaded > dailyCap - incoming) reject(HttpStatus.TOO_MANY_REQUESTS);
        String id = UUID.randomUUID().toString();
        jdbc.update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes+? WHERE id=1", physical);
        jdbc.update("UPDATE public_day_ledger SET upload_bytes=upload_bytes+? WHERE user_id=? AND usage_day=?", incoming, user, day);
        jdbc.update("INSERT INTO public_storage_reservations (reservation_id,user_id,reserved_bytes,state,resource_key) VALUES (?,?,?,'admitted',NULL)", id,user,physical);
        return id;
    }

    /** Single raster write: charge decoded bytes, with no chunk-merge multiplier. */
    @Transactional
    public String reserveAvatar(long user, long incoming, long baseline, long storageCap, long dailyCap) {
        if (incoming <= 0 || incoming > 5L * 1024 * 1024) reject(HttpStatus.BAD_REQUEST);
        return reserveSingleSource(user, incoming, baseline, storageCap, dailyCap);
    }

    /** KB source only: one physical entity, not HTTP envelope, chunks or Python vectors. */
    @Transactional
    public String reserveKnowledgeSource(long user, long incoming, long baseline, long storageCap, long dailyCap) {
        if (incoming <= 0 || incoming > 50L * 1024 * 1024) reject(HttpStatus.BAD_REQUEST);
        return reserveSingleSource(user, incoming, baseline, storageCap, dailyCap);
    }

    private String reserveSingleSource(long user, long incoming, long baseline, long storageCap, long dailyCap) {
        lockStorage(baseline);
        long used = jdbc.queryForObject("SELECT occupied_bytes FROM public_storage_ledger WHERE id=1", Long.class);
        if (incoming > storageCap || used > storageCap - incoming) reject(HttpStatus.INSUFFICIENT_STORAGE);
        LocalDate day = LocalDate.now(clock);
        lockDay(user, day);
        long uploaded = jdbc.queryForObject("SELECT upload_bytes FROM public_day_ledger WHERE user_id=? AND usage_day=?", Long.class, user, day);
        if (incoming > dailyCap || uploaded > dailyCap - incoming) reject(HttpStatus.TOO_MANY_REQUESTS);
        String id = UUID.randomUUID().toString();
        jdbc.update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes+? WHERE id=1", incoming);
        jdbc.update("UPDATE public_day_ledger SET upload_bytes=upload_bytes+? WHERE user_id=? AND usage_day=?", incoming, user, day);
        jdbc.update("INSERT INTO public_storage_reservations (reservation_id,user_id,reserved_bytes,state,resource_key) VALUES (?,?,?,'admitted',NULL)", id, user, incoming);
        return id;
    }

    @Transactional
    public void chargeModel(long user, int dailyCap) {
        LocalDate day = LocalDate.now(clock);
        lockDay(user, day);
        long count = jdbc.queryForObject("SELECT model_calls FROM public_day_ledger WHERE user_id=? AND usage_day=?", Long.class,user,day);
        if (count >= dailyCap) reject(HttpStatus.TOO_MANY_REQUESTS);
        jdbc.update("UPDATE public_day_ledger SET model_calls=model_calls+1 WHERE user_id=? AND usage_day=?",user,day);
    }

    @Transactional
    public void settleVerifiedWrite(String id, long bytes, String resource) {
        lockInitializedStorage();
        if (releaseUnboundAdmitted(id)) return;
        var rows = jdbc.queryForList("SELECT reserved_bytes,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE",id);
        if (rows.isEmpty() || !"pending".equals(rows.get(0).get("state"))) return;
        long reserved = ((Number) rows.get(0).get("reserved_bytes")).longValue();
        if (bytes < 0 || bytes > reserved) throw new IllegalStateException("Write exceeded reservation");
        jdbc.update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1",reserved-bytes);
        jdbc.update("UPDATE public_storage_reservations SET reserved_bytes=?,state=?,resource_key=? WHERE reservation_id=?",bytes,bytes == 0 ? "released" : "retained",resource,id);
    }

    /** Exact merge receipt requires confirmed removal of every chunk, not merely HTTP 200. */
    @Transactional
    public void settleVerifiedMerge(String id, long bytes, String resource) {
        lockInitializedStorage();
        var rows = jdbc.queryForList("SELECT reservation_id,reserved_bytes FROM public_storage_reservations WHERE resource_key=? AND state IN ('pending','uncertain','retained') FOR UPDATE", resource);
        long reserved = 0;
        boolean current = false;
        for (var row : rows) {
            reserved = Math.addExact(reserved, ((Number) row.get("reserved_bytes")).longValue());
            current |= id.equals(String.valueOf(row.get("reservation_id")));
        }
        if (!current || bytes < 0 || bytes > reserved) throw new IllegalStateException("Invalid merge receipt");
        jdbc.update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1", reserved - bytes);
        jdbc.update("UPDATE public_storage_reservations SET reserved_bytes=0,state='released' WHERE resource_key=? AND state IN ('pending','uncertain','retained')", resource);
        jdbc.update("UPDATE public_storage_reservations SET reserved_bytes=?,state='retained' WHERE reservation_id=?", bytes, id);
    }

    @Transactional
    public void releaseDeletedFile(String fileId) {
        lockInitializedStorage();
        var rows = jdbc.queryForList("SELECT reservation_id FROM public_storage_reservations WHERE resource_key=? AND state IN ('retained','uncertain') FOR UPDATE","file:" + fileId);
        for (var row : rows) releaseConfirmedAbsent(String.valueOf(row.get("reservation_id")));
    }

    /** Caller holds UploadMutex and has confirmed all mapped artifacts absent. */
    @Transactional
    public void releaseInactiveDeletedFile(String fileId) {
        lockInitializedStorage();
        var rows = jdbc.queryForList("SELECT reservation_id FROM public_storage_reservations WHERE resource_key=? AND state IN ('pending','retained','uncertain') FOR UPDATE", "file:" + fileId);
        for (var row : rows) releaseConfirmedAbsent(String.valueOf(row.get("reservation_id")));
    }

    @Transactional
    public void bindResource(String id, String resource) {
        if (resource == null || resource.isBlank()) throw new IllegalArgumentException("Missing resource");
        var rows = jdbc.queryForList("SELECT resource_key,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", id);
        if (rows.size() != 1) throw new IllegalStateException("Reservation binding rejected");
        var row = rows.get(0);
        if ("admitted".equals(row.get("state")) && row.get("resource_key") == null) {
            int changed = jdbc.update("UPDATE public_storage_reservations SET resource_key=?,state='pending' WHERE reservation_id=? AND state='admitted' AND resource_key IS NULL", resource, id);
            if (changed != 1) throw new IllegalStateException("Reservation binding rejected");
            return;
        }
        if (!"pending".equals(row.get("state")) || !resource.equals(row.get("resource_key")))
            throw new IllegalStateException("Reservation binding rejected");
    }

    @Transactional
    public void markOutcome(String id, boolean success) {
        lockInitializedStorage();
        if (releaseUnboundAdmitted(id)) return;
        // HTTP success without a physical receipt proves nothing about retained bytes.
        jdbc.update("UPDATE public_storage_reservations SET state='uncertain' WHERE reservation_id=? AND state='pending'",id);
    }

    /** Only an owner that has proved all reserved bytes absent may call this. No expiry-based release. */
    @Transactional
    public void releaseConfirmedAbsent(String id) {
        lockInitializedStorage();
        var rows = jdbc.queryForList("SELECT reserved_bytes,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE",id);
        if (rows.isEmpty() || "released".equals(rows.get(0).get("state"))) return;
        long bytes = ((Number) rows.get(0).get("reserved_bytes")).longValue();
        jdbc.update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1",bytes);
        jdbc.update("UPDATE public_storage_reservations SET state='released' WHERE reservation_id=?",id);
    }

    /** One bounded batch; never reclaims legacy pending rows or a bound writer. */
    @Transactional
    public int recoverUnboundAdmissions() {
        // Cleanup may run before the first admission. It must not seed an empty baseline.
        var storage = jdbc.queryForList("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE");
        if (storage.isEmpty()) return 0;
        var rows = jdbc.queryForList("SELECT reservation_id,reserved_bytes FROM public_storage_reservations WHERE state='admitted' AND resource_key IS NULL AND created_at < DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 1 HOUR) ORDER BY created_at,reservation_id LIMIT 100 FOR UPDATE");
        for (var row : rows) {
            releaseAdmission(String.valueOf(row.get("reservation_id")), ((Number) row.get("reserved_bytes")).longValue());
        }
        return rows.size();
    }

    // Caller holds the storage lock. Row lock serializes completion/cleanup against binding.
    private boolean releaseUnboundAdmitted(String id) {
        var rows = jdbc.queryForList("SELECT reserved_bytes,state,resource_key FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", id);
        if (rows.size() != 1 || !"admitted".equals(rows.get(0).get("state"))
                || rows.get(0).get("resource_key") != null) return false;
        releaseAdmission(id, ((Number) rows.get(0).get("reserved_bytes")).longValue());
        return true;
    }

    private void releaseAdmission(String id, long bytes) {
        jdbc.update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1", bytes);
        jdbc.update("UPDATE public_storage_reservations SET reserved_bytes=0,state='released' WHERE reservation_id=? AND state='admitted' AND resource_key IS NULL", id);
    }

    private void lockStorage(long baseline) {
        if (baseline < 0) throw new IllegalArgumentException("Invalid measured storage baseline");
        // Only admission, with a measurement of all controlled roots, initializes this row.
        jdbc.update("INSERT IGNORE INTO public_storage_ledger (id,occupied_bytes) VALUES (1,?)",baseline);
        lockInitializedStorage();
    }
    private void lockInitializedStorage() {
        // Missing initialization is an error, never a reason to manufacture free capacity.
        jdbc.queryForObject("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE",Integer.class);
    }
    private void lockDay(long user, LocalDate day) {
        jdbc.update("INSERT IGNORE INTO public_day_ledger (user_id,usage_day,upload_bytes,model_calls) VALUES (?,?,0,0)",user,day);
        jdbc.queryForObject("SELECT user_id FROM public_day_ledger WHERE user_id=? AND usage_day=? FOR UPDATE",Long.class,user,day);
    }
    private void reject(HttpStatus status) { throw new ResponseStatusException(status,"Public quota exceeded"); }
}
