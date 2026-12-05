package com.nexus.chat.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.ZoneOffset;

/** Independent durable write leases. Caller holds the owner filesystem lock throughout. */
@Service
public class UserAssetLifecycle {
    private final JdbcTemplate jdbc;
    private final java.time.Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public UserAssetLifecycle(JdbcTemplate jdbc) {
        this(jdbc, java.time.Clock.systemUTC());
    }

    public UserAssetLifecycle(JdbcTemplate jdbc, java.time.Clock clock) {
        this.jdbc = jdbc;
        this.clock = java.util.Objects.requireNonNull(clock).withZone(ZoneOffset.UTC);
    }
    @Value("${nexus.quota.enabled:false}") private boolean enabled;
    @Value("${nexus.quota.storage-bytes:5368709120}") private long storageCap;
    @Value("${nexus.quota.upload-bytes-per-user-per-day:524288000}") private long dailyCap;

    private void storageLock(long baseline) {
        // Only initial admission supplies a measured deployment baseline.
        jdbc.update("INSERT IGNORE INTO public_storage_ledger (id,occupied_bytes) VALUES (1,?)", baseline);
        jdbc.queryForObject("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE", Integer.class);
    }
    private void capacity(long extra) {
        long used = jdbc.queryForObject("SELECT occupied_bytes FROM public_storage_ledger WHERE id=1", Long.class);
        if (extra < 0 || extra > storageCap || used > storageCap - extra)
            throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE, "Public quota exceeded");
    }
    private static void relative(String value) {
        if (value == null || !value.matches("[a-zA-Z0-9._-]{1,100}") || value.equals(".") || value.equals(".."))
            throw new IllegalArgumentException("Unsafe asset mapping");
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void begin(long owner, String operation, String target, String temporary,
                      long measured, long peak, long incoming, long baseline) {
        relative(target); relative(temporary);
        if (owner <= 0 || measured < 0 || peak < 0 || incoming < 0) throw new IllegalArgumentException("Invalid lease");
        if (enabled) storageLock(baseline);
        jdbc.update("INSERT IGNORE INTO user_asset_owner_ledger (owner_id,charged_bytes,quota_initialized) VALUES (?,0,FALSE)", owner);
        var row = jdbc.queryForMap("SELECT charged_bytes,quota_initialized FROM user_asset_owner_ledger WHERE owner_id=? FOR UPDATE", owner);
        long charged = ((Number) row.get("charged_bytes")).longValue();
        boolean initialized = Boolean.TRUE.equals(row.get("quota_initialized"))
                || (row.get("quota_initialized") instanceof Number n && n.intValue() != 0);
        if (enabled) {
            // The first global measurement already contains every pre-existing owner
            // directory. Adoption assigns that capacity to its owner; it does not add it again.
            // Once initialized, a positive discrepancy is explicitly funded as reconciliation.
            long adoption = initialized ? Math.max(0, measured - charged) : 0;
            long extra = Math.addExact(adoption, peak);
            capacity(extra);
            LocalDate day = LocalDate.now(clock);
            if (incoming > 0) {
                jdbc.update("INSERT IGNORE INTO public_day_ledger (user_id,usage_day,upload_bytes,model_calls) VALUES (?,?,0,0)", owner, day);
                long uploaded = jdbc.queryForObject("SELECT upload_bytes FROM public_day_ledger WHERE user_id=? AND usage_day=? FOR UPDATE", Long.class, owner, day);
                if (incoming > dailyCap || uploaded > dailyCap - incoming)
                    throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Public quota exceeded");
                jdbc.update("UPDATE public_day_ledger SET upload_bytes=upload_bytes+? WHERE user_id=? AND usage_day=?", incoming, owner, day);
            }
            jdbc.update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes+? WHERE id=1", extra);
            charged = Math.addExact(initialized ? charged : measured, extra);
            jdbc.update("UPDATE user_asset_owner_ledger SET charged_bytes=?,quota_initialized=TRUE WHERE owner_id=?", charged, owner);
        }
        jdbc.update("INSERT INTO user_asset_journal (operation_id,owner_id,root_alias,target_relative,temp_relative,state) VALUES (?,?,'user-assets',?,?,'pending')", operation, owner, target, temporary);
    }

    /** Bounded discovery; caller must hold the filesystem owner lock before using mappings. */
    public java.util.List<java.util.Map<String, Object>> pending(long owner) {
        return jdbc.queryForList("SELECT operation_id,target_relative,temp_relative FROM user_asset_journal WHERE owner_id=? AND root_alias='user-assets' AND state='pending' ORDER BY created_at,operation_id LIMIT 100", owner);
    }

    /** A deleted manifest entry remains retryable only through this owner's durable mapping. */
    public String motionTarget(long owner, String id) {
        if (id == null || !id.matches("[a-f0-9\\-]{36}"))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Asset not found");
        String target = id + ".fbx";
        var rows = jdbc.queryForList("SELECT operation_id FROM user_asset_journal WHERE owner_id=? AND root_alias='user-assets' AND target_relative=? LIMIT 1", owner, target);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Asset not found");
        return target;
    }

    /** No HTTP inference. Only a caller's verified whole-owner measurement settles. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void complete(long owner, String operation, long measured) {
        if (measured < 0) throw new IllegalArgumentException("Invalid receipt");
        if (enabled) jdbc.queryForObject("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE", Integer.class);
        var row = jdbc.queryForMap("SELECT charged_bytes,quota_initialized FROM user_asset_owner_ledger WHERE owner_id=? FOR UPDATE", owner);
        var pending = jdbc.queryForList("SELECT operation_id FROM user_asset_journal WHERE operation_id=? AND owner_id=? AND state='pending' FOR UPDATE", operation, owner);
        if (pending.size() != 1) throw new IllegalStateException("Missing asset lease");
        if (enabled && (Boolean.TRUE.equals(row.get("quota_initialized"))
                || row.get("quota_initialized") instanceof Number n && n.intValue() != 0)) {
            long charged = ((Number) row.get("charged_bytes")).longValue();
            if (measured > charged) throw new IllegalStateException("Asset write exceeded lease");
            jdbc.update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1", charged - measured);
            jdbc.update("UPDATE user_asset_owner_ledger SET charged_bytes=? WHERE owner_id=?", measured, owner);
        }
        // Old pending operations stay mapped. They are not blindly deleted/released;
        // the measured owner includes their surviving targets and temporary bytes.
        jdbc.update("UPDATE user_asset_journal SET state='verified' WHERE operation_id=? AND owner_id=?", operation, owner);
    }
}
