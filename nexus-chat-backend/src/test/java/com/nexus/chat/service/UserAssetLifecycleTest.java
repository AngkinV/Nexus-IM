package com.nexus.chat.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Synthetic JDBC and annotation contracts only; NOT EXECUTED. */
class UserAssetLifecycleTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final java.time.Clock clock = java.time.Clock.fixed(java.time.Instant.parse("2026-06-01T23:59:59Z"), java.time.ZoneId.of("Asia/Tokyo"));
    private final UserAssetLifecycle lifecycle = new UserAssetLifecycle(jdbc, clock);
    private void owner(long charged, boolean initialized) {
        when(jdbc.queryForMap("SELECT charged_bytes,quota_initialized FROM user_asset_owner_ledger WHERE owner_id=? FOR UPDATE", 7L))
                .thenReturn(Map.of("charged_bytes", charged, "quota_initialized", initialized));
    }
    private void enabled(long used) {
        ReflectionTestUtils.setField(lifecycle, "enabled", true);
        ReflectionTestUtils.setField(lifecycle, "storageCap", 100L);
        ReflectionTestUtils.setField(lifecycle, "dailyCap", 100L);
        when(jdbc.queryForObject("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE", Integer.class)).thenReturn(1);
        when(jdbc.queryForObject("SELECT occupied_bytes FROM public_storage_ledger WHERE id=1", Long.class)).thenReturn(used);
    }
    @Test void localUsesJournalButNeverAnyQuotaTable() {
        owner(0, false);
        lifecycle.begin(7, "op", "library.json", ".library-op.json", 30, 40, 0, 90);
        when(jdbc.queryForList("SELECT operation_id FROM user_asset_journal WHERE operation_id=? AND owner_id=? AND state='pending' FOR UPDATE", "op", 7L))
                .thenReturn(List.of(Map.of("operation_id", "op")));
        lifecycle.complete(7, "op", 30);
        for (var invocation : mockingDetails(jdbc).getInvocations()) {
            Object[] args = invocation.getArguments();
            assertFalse(args.length > 0 && args[0] instanceof String sql && sql.contains("public_"));
        }
    }
    @Test void renameReservesTheWholeReplacementManifestNotOnlyNetGrowth() {
        owner(30, true); enabled(90);
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> lifecycle.begin(7, "op", "library.json", ".library-op.json", 30, 11, 0, 90));
        assertEquals(507, error.getStatusCode().value());
        verify(jdbc, never()).update(startsWith("INSERT INTO user_asset_journal"), any(), any(), any(), any());
    }
    @Test void firstOwnerAdoptionCountsMeasuredGlobalBytesOnceAndReturnsRealSlack() {
        owner(0, false); enabled(90);
        lifecycle.begin(7, "op", "library.json", ".library-op.json", 30, 10, 0, 90);
        verify(jdbc).update("INSERT IGNORE INTO public_storage_ledger (id,occupied_bytes) VALUES (1,?)", 90L);
        verify(jdbc).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes+? WHERE id=1", 10L);
        verify(jdbc).update("UPDATE user_asset_owner_ledger SET charged_bytes=?,quota_initialized=TRUE WHERE owner_id=?", 40L, 7L);
        verify(jdbc, never()).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes+? WHERE id=1", 40L);
        owner(40, true);
        when(jdbc.queryForList("SELECT operation_id FROM user_asset_journal WHERE operation_id=? AND owner_id=? AND state='pending' FOR UPDATE", "op", 7L))
                .thenReturn(List.of(Map.of("operation_id", "op")));
        lifecycle.complete(7, "op", 35);
        verify(jdbc).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1", 5L);
        verify(jdbc).update("UPDATE user_asset_owner_ledger SET charged_bytes=? WHERE owner_id=?", 35L, 7L);
        verify(jdbc, times(1)).update(eq("INSERT IGNORE INTO public_storage_ledger (id,occupied_bytes) VALUES (1,?)"), anyLong());
    }
    @Test void initializedOwnerPositiveDiscrepancyStillRequiresCapacity() {
        owner(30, true); enabled(90);
        assertEquals(507, assertThrows(ResponseStatusException.class,
                () -> lifecycle.begin(7, "op", "library.json", ".library-op.json", 41, 0, 0, 90)).getStatusCode().value());
        verify(jdbc, never()).update(eq("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1"), anyLong());
    }
    @Test void journalBindingPrecedesReturnAndStoresOnlyLogicalPaths() {
        owner(0, false); enabled(10);
        lifecycle.begin(7, "op", "library.json", ".library-op.json", 10, 20, 0, 10);
        var order = inOrder(jdbc);
        order.verify(jdbc).update("INSERT IGNORE INTO public_storage_ledger (id,occupied_bytes) VALUES (1,?)", 10L);
        order.verify(jdbc).queryForObject("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE", Integer.class);
        order.verify(jdbc).update("INSERT IGNORE INTO user_asset_owner_ledger (owner_id,charged_bytes,quota_initialized) VALUES (?,0,FALSE)", 7L);
        order.verify(jdbc).queryForMap("SELECT charged_bytes,quota_initialized FROM user_asset_owner_ledger WHERE owner_id=? FOR UPDATE", 7L);
        order.verify(jdbc).queryForObject("SELECT occupied_bytes FROM public_storage_ledger WHERE id=1", Long.class);
        order.verify(jdbc).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes+? WHERE id=1", 20L);
        order.verify(jdbc).update("UPDATE user_asset_owner_ledger SET charged_bytes=?,quota_initialized=TRUE WHERE owner_id=?", 30L, 7L);
        order.verify(jdbc).update("INSERT INTO user_asset_journal (operation_id,owner_id,root_alias,target_relative,temp_relative,state) VALUES (?,?,'user-assets',?,?,'pending')", "op", 7L, "library.json", ".library-op.json");
        assertThrows(IllegalArgumentException.class,
                () -> lifecycle.begin(7, "op2", "../escape", "temp", 0, 0, 0, 0));
    }
    @Test void exactReceiptReleasesOnlySeparatelyFundedOwnerBytes() {
        enabled(90); owner(40, true);
        when(jdbc.queryForList("SELECT operation_id FROM user_asset_journal WHERE operation_id=? AND owner_id=? AND state='pending' FOR UPDATE", "op", 7L))
                .thenReturn(List.of(Map.of("operation_id", "op")));
        lifecycle.complete(7, "op", 35);
        verify(jdbc).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1", 5L);
        verify(jdbc).update("UPDATE user_asset_owner_ledger SET charged_bytes=? WHERE owner_id=?", 35L, 7L);
        assertTrue(mockingDetails(jdbc).getInvocations().stream().noneMatch(invocation ->
                invocation.getArguments().length > 0 && invocation.getArguments()[0] instanceof String sql && sql.startsWith("DELETE")));
    }
    @Test void missingReceiptLeaseCannotReleaseAnything() {
        enabled(90); owner(40, true);
        assertThrows(IllegalStateException.class, () -> lifecycle.complete(7, "missing", 0));
        verify(jdbc, never()).update(eq("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1"), anyLong());
    }
    @Test void uploadedAssetChargesSourceBytesOnStableUtcDayButRenameDoesNot() {
        owner(0, true); enabled(0);
        java.time.LocalDate day = java.time.LocalDate.of(2026, 6, 1);
        when(jdbc.queryForObject("SELECT upload_bytes FROM public_day_ledger WHERE user_id=? AND usage_day=? FOR UPDATE", Long.class, 7L, day)).thenReturn(0L);
        lifecycle.begin(7, "upload", "synthetic.fbx", ".library-upload.json", 0, 20, 4, 0);
        verify(jdbc).update("UPDATE public_day_ledger SET upload_bytes=upload_bytes+? WHERE user_id=? AND usage_day=?", 4L, 7L, day);
        // The first committed admission funded 20 bytes. The second lease must see them.
        owner(20, true);
        when(jdbc.queryForObject("SELECT occupied_bytes FROM public_storage_ledger WHERE id=1", Long.class)).thenReturn(20L);
        lifecycle.begin(7, "rename", "library.json", ".library-rename.json", 0, 10, 0, 0);
        verify(jdbc, times(1)).queryForObject("SELECT upload_bytes FROM public_day_ledger WHERE user_id=? AND usage_day=? FOR UPDATE", Long.class, 7L, day);
        verify(jdbc).update("INSERT INTO user_asset_journal (operation_id,owner_id,root_alias,target_relative,temp_relative,state) VALUES (?,?,'user-assets',?,?,'pending')", "upload", 7L, "synthetic.fbx", ".library-upload.json");
    }

    @Test void admissionAndCompletionAreIndependentTransactions() throws Exception {
        assertEquals(Propagation.REQUIRES_NEW, UserAssetLifecycle.class.getMethod("begin", long.class, String.class,
                String.class, String.class, long.class, long.class, long.class, long.class).getAnnotation(Transactional.class).propagation());
        assertEquals(Propagation.REQUIRES_NEW, UserAssetLifecycle.class.getMethod("complete", long.class, String.class,
                long.class).getAnnotation(Transactional.class).propagation());
    }
}
