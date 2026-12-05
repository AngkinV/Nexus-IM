package com.nexus.chat.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** SQL adapter contract with mocked JDBC only. No connections or schema execution. NOT RUN. */
class PublicQuotaLedgerHardeningTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final java.time.Clock clock = java.time.Clock.fixed(java.time.Instant.parse("2026-06-01T23:59:59Z"), ZoneOffset.UTC);
    private final PublicQuotaLedger ledger = new PublicQuotaLedger(jdbc, clock);

    @org.junit.jupiter.api.BeforeEach
    void initializedStorage() {
        when(jdbc.queryForObject("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE", Integer.class)).thenReturn(1);
    }

    private Map<String, Object> unbound(long bytes) {
        var row = new java.util.HashMap<String, Object>();
        row.put("state", "admitted"); row.put("reserved_bytes", bytes); row.put("resource_key", null);
        return row;
    }

    @Test void completionWithMissingStorageFailsClosed() {
        when(jdbc.queryForObject("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE", Integer.class))
                .thenThrow(new org.springframework.dao.EmptyResultDataAccessException(1));
        assertThrows(org.springframework.dao.EmptyResultDataAccessException.class, () -> ledger.markOutcome("unbound", false));
        verify(jdbc, never()).queryForList("SELECT reserved_bytes,state,resource_key FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "unbound");
        verify(jdbc, never()).update(eq("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1"), anyLong());
    }

    private void pending(String id, long bytes, String resource) {
        when(jdbc.queryForList("SELECT reserved_bytes,state,resource_key FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", id))
                .thenReturn(List.of(Map.of("reserved_bytes", bytes, "state", "pending", "resource_key", resource)));
    }

    private void day(long user, LocalDate day) {
        when(jdbc.queryForObject("SELECT user_id FROM public_day_ledger WHERE user_id=? AND usage_day=? FOR UPDATE", Long.class, user, day)).thenReturn(user);
    }

    @Test void bindingRequiresExactlyOneChangedRow() {
        for (int changed : new int[]{0, 2}) {
            String id = "lost-bind-" + changed;
            when(jdbc.queryForList("SELECT resource_key,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", id))
                    .thenReturn(List.of(unbound(8L)));
            when(jdbc.update("UPDATE public_storage_reservations SET resource_key=?,state='pending' WHERE reservation_id=? AND state='admitted' AND resource_key IS NULL", "file:upload", id)).thenReturn(changed);
            assertThrows(IllegalStateException.class, () -> ledger.bindResource(id, "file:upload"));
        }
        verify(jdbc, never()).update(eq("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1"), anyLong());
    }

    private void storage(long occupied) {
        when(jdbc.queryForObject("SELECT occupied_bytes FROM public_storage_ledger WHERE id=1",Long.class)).thenReturn(occupied);
    }
    @Test void incomingReservationCannotCrossRemainingCapacity() {
        storage(95);
        ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> ledger.reserveUpload(7,4,95,100,100));
        assertEquals(507,error.getStatusCode().value());
        verify(jdbc,never()).update(eq("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes+? WHERE id=1"),anyLong());
    }
    @Test void admittedUploadLocksStorageThenChargesStableUtcDay() {
        storage(10); LocalDate today = LocalDate.now(clock);
        when(jdbc.queryForObject("SELECT upload_bytes FROM public_day_ledger WHERE user_id=? AND usage_day=?",Long.class,7L,today)).thenReturn(0L);
        day(7L, today);
        String reservation = ledger.reserveUpload(7,4,10,100,100);
        assertNotNull(reservation);
        verify(jdbc).update("INSERT INTO public_storage_reservations (reservation_id,user_id,reserved_bytes,state,resource_key) VALUES (?,?,?,'admitted',NULL)", reservation, 7L, 8L);
        var order = inOrder(jdbc);
        order.verify(jdbc).update("INSERT IGNORE INTO public_storage_ledger (id,occupied_bytes) VALUES (1,?)",10L);
        order.verify(jdbc).queryForObject("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE",Integer.class);
        verify(jdbc).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes+? WHERE id=1",8L);
        verify(jdbc).update("UPDATE public_day_ledger SET upload_bytes=upload_bytes+? WHERE user_id=? AND usage_day=?",4L,7L,today);
    }
    @Test void failedResponseNeverPretendsPartiallyWrittenBytesAreFree() {
        pending("synthetic-reservation", 8L, "file:synthetic-file");
        ledger.markOutcome("synthetic-reservation",false);
        verify(jdbc).update("UPDATE public_storage_reservations SET state='uncertain' WHERE reservation_id=? AND state='pending'","synthetic-reservation");
        verify(jdbc,never()).update(eq("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1"),anyLong());
    }
    @Test void confirmedAbsentReleaseIsIdempotent() {
        when(jdbc.queryForList("SELECT reserved_bytes,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE","synthetic"))
                .thenReturn(List.of(Map.of("reserved_bytes",8L,"state","retained")))
                .thenReturn(List.of(Map.of("reserved_bytes",8L,"state","released")));
        ledger.releaseConfirmedAbsent("synthetic"); ledger.releaseConfirmedAbsent("synthetic");
        verify(jdbc,times(1)).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1",8L);
    }
    @Test void successfulHttpWithoutReceiptStillRemainsUncertain() {
        pending("success-without-proof", 8L, "file:synthetic-file");
        ledger.markOutcome("success-without-proof", true);
        verify(jdbc).update("UPDATE public_storage_reservations SET state='uncertain' WHERE reservation_id=? AND state='pending'", "success-without-proof");
        verify(jdbc, never()).update(eq("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1"), anyLong());
    }
    @Test void confirmedMergeConsolidatesEarlierChunkReservations() {
        when(jdbc.queryForList("SELECT reservation_id,reserved_bytes FROM public_storage_reservations WHERE resource_key=? AND state IN ('pending','uncertain','retained') FOR UPDATE", "file:upload"))
                .thenReturn(List.of(Map.of("reservation_id", "first", "reserved_bytes", 8L),
                        Map.of("reservation_id", "last", "reserved_bytes", 8L)));
        ledger.settleVerifiedMerge("last", 8L, "file:upload");
        verify(jdbc).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1", 8L);
        verify(jdbc).update("UPDATE public_storage_reservations SET reserved_bytes=0,state='released' WHERE resource_key=? AND state IN ('pending','uncertain','retained')", "file:upload");
        verify(jdbc).update("UPDATE public_storage_reservations SET reserved_bytes=?,state='retained' WHERE reservation_id=?", 8L, "last");
    }

    @Test void inactivePhysicalCleanupIncludesCrashedPendingReservation() {
        when(jdbc.queryForList("SELECT reservation_id FROM public_storage_reservations WHERE resource_key=? AND state IN ('pending','retained','uncertain') FOR UPDATE", "file:upload"))
                .thenReturn(List.of(Map.of("reservation_id", "crashed")));
        when(jdbc.queryForList("SELECT reserved_bytes,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "crashed"))
                .thenReturn(List.of(Map.of("reserved_bytes", 8L, "state", "pending")));
        ledger.releaseInactiveDeletedFile("upload");
        verify(jdbc).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1", 8L);
    }

    @Test void failedBindingRejectsBeforeWriterCanProceed() {
        assertThrows(IllegalStateException.class, () -> ledger.bindResource("missing", "file:upload"));
        verify(jdbc, never()).update(eq("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1"), anyLong());
    }
    @Test void repeatedBindingOfSamePendingResourceIsIdempotent() {
        when(jdbc.queryForList("SELECT resource_key,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "same"))
                .thenReturn(List.of(Map.of("resource_key", "file:upload", "state", "pending")));
        assertDoesNotThrow(() -> ledger.bindResource("same", "file:upload"));
    }
    @Test void bindingCannotSwitchResourceOrReviveReleasedReservation() {
        when(jdbc.queryForList("SELECT resource_key,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "other"))
                .thenReturn(List.of(Map.of("resource_key", "file:other", "state", "pending")));
        assertThrows(IllegalStateException.class, () -> ledger.bindResource("other", "file:upload"));
        when(jdbc.queryForList("SELECT resource_key,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "released"))
                .thenReturn(List.of(Map.of("resource_key", "file:upload", "state", "released")));
        assertThrows(IllegalStateException.class, () -> ledger.bindResource("released", "file:upload"));
    }
    @Test void bindingDoesNotReleaseOrOverwriteAnExistingResource() {
        when(jdbc.queryForList("SELECT resource_key,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "synthetic"))
                .thenReturn(List.of(unbound(8L)));
        when(jdbc.update("UPDATE public_storage_reservations SET resource_key=?,state='pending' WHERE reservation_id=? AND state='admitted' AND resource_key IS NULL", "file:synthetic-file", "synthetic")).thenReturn(1);
        ledger.bindResource("synthetic", "file:synthetic-file");
        var order = inOrder(jdbc);
        order.verify(jdbc).queryForList("SELECT resource_key,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "synthetic");
        order.verify(jdbc).update("UPDATE public_storage_reservations SET resource_key=?,state='pending' WHERE reservation_id=? AND state='admitted' AND resource_key IS NULL", "file:synthetic-file", "synthetic");
        verify(jdbc, never()).update(eq("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1"), anyLong());
    }
    @Test void verifiedWriteRetainsExactPhysicalBytesAndResource() {
        pending("synthetic", 8L, "file:synthetic-file");
        when(jdbc.queryForList("SELECT reserved_bytes,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "synthetic"))
                .thenReturn(List.of(Map.of("reserved_bytes", 8L, "state", "pending")));
        ledger.settleVerifiedWrite("synthetic", 4L, "file:synthetic-file");
        verify(jdbc).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1", 4L);
        verify(jdbc).update("UPDATE public_storage_reservations SET reserved_bytes=?,state=?,resource_key=? WHERE reservation_id=?", 4L, "retained", "file:synthetic-file", "synthetic");
    }
    @Test void oversizePhysicalReceiptCannotReleaseCapacity() {
        pending("synthetic", 8L, "file:synthetic-file");
        when(jdbc.queryForList("SELECT reserved_bytes,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "synthetic"))
                .thenReturn(List.of(Map.of("reserved_bytes", 8L, "state", "pending")));
        assertThrows(IllegalStateException.class, () -> ledger.settleVerifiedWrite("synthetic", 9L, "file:synthetic-file"));
        verify(jdbc, never()).update(eq("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1"), anyLong());
    }
    @Test void unboundAdmissionIsReleasedOnAnyCompletionIncludingMissingReceipt() {
        for (boolean success : new boolean[]{false, true}) {
            String id = "unbound-" + success;
            when(jdbc.queryForList("SELECT reserved_bytes,state,resource_key FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", id))
                    .thenReturn(List.of(unbound(8L)));
            ledger.markOutcome(id, success);
            verify(jdbc).update("UPDATE public_storage_reservations SET reserved_bytes=0,state='released' WHERE reservation_id=? AND state='admitted' AND resource_key IS NULL", id);
            verify(jdbc, never()).update("UPDATE public_storage_reservations SET state='uncertain' WHERE reservation_id=? AND state='pending'", id);
        }
        verify(jdbc, times(2)).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1", 8L);
    }
    @Test void noWriteReceiptReleasesOnlyOwnUnboundAdmission() {
        when(jdbc.queryForList("SELECT reserved_bytes,state,resource_key FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "dedup"))
                .thenReturn(List.of(unbound(8L)));
        ledger.settleVerifiedWrite("dedup", 0, null);
        verify(jdbc).update("UPDATE public_storage_reservations SET reserved_bytes=0,state='released' WHERE reservation_id=? AND state='admitted' AND resource_key IS NULL", "dedup");
        verify(jdbc, never()).update(contains("WHERE resource_key=?"), any(Object[].class));
    }
    @Test void legacyPendingWithoutKeyCannotBindOrBeReclaimedAsAdmission() {
        when(jdbc.queryForList("SELECT resource_key,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "legacy"))
                .thenReturn(List.of(Map.of("state", "pending")));
        when(jdbc.queryForList("SELECT reserved_bytes,state,resource_key FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "legacy"))
                .thenReturn(List.of(Map.of("state", "pending", "reserved_bytes", 8L)));
        assertThrows(IllegalStateException.class, () -> ledger.bindResource("legacy", "file:upload"));
        ledger.markOutcome("legacy", false);
        verify(jdbc, never()).update(eq("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1"), anyLong());
    }
    @Test void boundPendingCompletionDoesNotReleaseCapacity() {
        when(jdbc.queryForList("SELECT reserved_bytes,state,resource_key FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "writer"))
                .thenReturn(List.of(Map.of("state", "pending", "resource_key", "file:upload", "reserved_bytes", 8L)));
        ledger.markOutcome("writer", false);
        verify(jdbc, never()).update(eq("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1"), anyLong());
    }
    @Test void boundedRecoveryLocksOnlyOldUnboundAdmissionsAndReleasedLoserCannotWrite() {
        String sql = "SELECT reservation_id,reserved_bytes FROM public_storage_reservations WHERE state='admitted' AND resource_key IS NULL AND created_at < DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 1 HOUR) ORDER BY created_at,reservation_id LIMIT 100 FOR UPDATE";
        when(jdbc.queryForList("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE"))
                .thenReturn(List.of(Map.of("id", 1)));
        when(jdbc.queryForList(sql)).thenReturn(List.of(Map.of("reservation_id", "expired", "reserved_bytes", 8L)));
        assertEquals(1, ledger.recoverUnboundAdmissions());
        var order = inOrder(jdbc);
        order.verify(jdbc).queryForList("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE");
        order.verify(jdbc).queryForList(sql);
        order.verify(jdbc).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1", 8L);
        order.verify(jdbc).update("UPDATE public_storage_reservations SET reserved_bytes=0,state='released' WHERE reservation_id=? AND state='admitted' AND resource_key IS NULL", "expired");
        when(jdbc.queryForList("SELECT resource_key,state FROM public_storage_reservations WHERE reservation_id=? FOR UPDATE", "expired"))
                .thenReturn(List.of(Map.of("state", "released")));
        assertThrows(IllegalStateException.class, () -> ledger.bindResource("expired", "file:upload"));
    }

    @Test void cleanupBeforeAdmissionDoesNotSeedZeroOrInspectReservations() {
        assertEquals(0, ledger.recoverUnboundAdmissions());
        verify(jdbc).queryForList("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE");
        verifyNoMoreInteractions(jdbc);
    }

    @Test void completionAndDeletionOnlyLockExistingStorageNeverInitializeIt() {
        ledger.markOutcome("missing", false);
        ledger.settleVerifiedWrite("missing", 0, null);
        ledger.releaseConfirmedAbsent("missing");
        ledger.releaseDeletedFile("missing");
        ledger.releaseInactiveDeletedFile("missing");
        assertThrows(IllegalStateException.class, () -> ledger.settleVerifiedMerge("missing", 0, "file:missing"));
        verify(jdbc, times(6)).queryForObject("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE", Integer.class);
        assertTrue(mockingDetails(jdbc).getInvocations().stream().noneMatch(i ->
                i.getArguments().length > 0 && i.getArguments()[0] instanceof String sql
                        && sql.startsWith("INSERT IGNORE INTO public_storage_ledger")));
    }

    @Test void knowledgeSourceReservesSingleEntityBytesWithoutChunkMultiplier() {
        storage(95); LocalDate day = LocalDate.now(clock);
        when(jdbc.queryForObject("SELECT upload_bytes FROM public_day_ledger WHERE user_id=? AND usage_day=?", Long.class, 7L, day)).thenReturn(0L);
        day(7L, day);
        String id = ledger.reserveKnowledgeSource(7, 4, 95, 100, 100);
        verify(jdbc).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes+? WHERE id=1", 4L);
        verify(jdbc).update("INSERT INTO public_storage_reservations (reservation_id,user_id,reserved_bytes,state,resource_key) VALUES (?,?,?,'admitted',NULL)", id, 7L, 4L);
        verify(jdbc).update("UPDATE public_day_ledger SET upload_bytes=upload_bytes+? WHERE user_id=? AND usage_day=?", 4L, 7L, day);
    }

    @Test void injectedNonUtcClockStillChargesUtcDayAcrossMidnightAndNewInstance() {
        storage(0);
        java.time.Instant before = java.time.Instant.parse("2026-06-01T23:59:59Z");
        LocalDate first = LocalDate.of(2026, 6, 1), next = first.plusDays(1);
        when(jdbc.queryForObject("SELECT model_calls FROM public_day_ledger WHERE user_id=? AND usage_day=?", Long.class, 7L, first)).thenReturn(3L);
        when(jdbc.queryForObject("SELECT model_calls FROM public_day_ledger WHERE user_id=? AND usage_day=?", Long.class, 7L, next)).thenReturn(0L);
        day(7L, first); day(7L, next);
        PublicQuotaLedger restarted = new PublicQuotaLedger(jdbc, java.time.Clock.fixed(before, java.time.ZoneId.of("Asia/Tokyo")));
        assertEquals(429, assertThrows(ResponseStatusException.class, () -> restarted.chargeModel(7, 3)).getStatusCode().value());
        PublicQuotaLedger tomorrow = new PublicQuotaLedger(jdbc, java.time.Clock.fixed(before.plusSeconds(1), java.time.ZoneId.of("America/Los_Angeles")));
        tomorrow.chargeModel(7, 3);
        verify(jdbc).update("UPDATE public_day_ledger SET model_calls=model_calls+1 WHERE user_id=? AND usage_day=?", 7L, next);
        verify(jdbc, never()).update("UPDATE public_day_ledger SET model_calls=model_calls+1 WHERE user_id=? AND usage_day=?", 7L, first);
    }

    @Test void modelRequestsAreChargedByPersistentDayNotMemoryWindow() {
        LocalDate day = LocalDate.now(clock);
        when(jdbc.queryForObject("SELECT model_calls FROM public_day_ledger WHERE user_id=? AND usage_day=?",Long.class,7L,day)).thenReturn(200L);
        day(7L, day);
        assertThrows(ResponseStatusException.class, () -> ledger.chargeModel(7,200));
        verify(jdbc,never()).update(eq("UPDATE public_day_ledger SET model_calls=model_calls+1 WHERE user_id=? AND usage_day=?"),anyLong(),any());
    }
}
