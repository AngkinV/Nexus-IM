package com.nexus.chat.service.agent;

import com.nexus.chat.service.PublicStorageBaseline;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Real lifecycle methods over synthetic SQL rows; no mutex, filesystem or DB. NOT RUN. */
class WorkspaceQuotaLifecycleTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PublicStorageBaseline baseline = mock(PublicStorageBaseline.class);
    private final WorkspaceQuotaLifecycle lifecycle = new WorkspaceQuotaLifecycle(jdbc, baseline);
    private static final String MEASURE = "SELECT COALESCE(SUM(OCTET_LENGTH(w.attachments_json)+OCTET_LENGTH(w.tasks_json)+COALESCE((SELECT SUM(OCTET_LENGTH(u.file_bytes)) FROM agent_workspace_upload u WHERE u.workspace_id=w.id),0)),0) FROM agent_workspace w WHERE w.user_id=? AND w.session_id=?";
    private static final String ACCOUNT = "SELECT charged_bytes,quota_initialized FROM workspace_quota_ledger WHERE owner_id=? AND session_id=? FOR UPDATE";
    private static final String JOURNAL = "SELECT * FROM workspace_source_journal WHERE operation_id=? AND owner_id=? AND session_id=? AND root_alias='workspace-sql' FOR UPDATE";

    private void account(long charged, boolean initialized, long measured) {
        when(jdbc.queryForMap(ACCOUNT, 7L, "as_test")).thenReturn(Map.of("charged_bytes", charged, "quota_initialized", initialized));
        when(jdbc.queryForObject(MEASURE, Long.class, 7L, "as_test")).thenReturn(measured);
    }
    private void enabled(long used) throws Exception {
        ReflectionTestUtils.setField(lifecycle, "enabled", true);
        ReflectionTestUtils.setField(lifecycle, "storageCap", 100L);
        ReflectionTestUtils.setField(lifecycle, "dailyCap", 50L);
        when(baseline.measure()).thenReturn(used);
        when(jdbc.queryForObject("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE", Integer.class)).thenReturn(1);
        when(jdbc.queryForObject("SELECT occupied_bytes FROM public_storage_ledger WHERE id=1", Long.class)).thenReturn(used);
    }
    private void lease(String operation, String attachment, String state) {
        when(jdbc.queryForList(JOURNAL, operation, 7L, "as_test")).thenReturn(List.of(Map.of(
                "operation_id", operation, "owner_id", 7L, "session_id", "as_test", "attachment_id", attachment,
                "root_alias", "workspace-sql", "target_relative", "as_test/" + attachment, "state", state)));
    }
    @Test void firstAdoptionFundsOnlyPeakAndExactSqlReceiptReturnsSlack() throws Exception {
        enabled(90); account(0, false, 30);
        String operation = lifecycle.begin(7, "as_test", "attachment", 10, 0, false);
        var order = inOrder(baseline, jdbc);
        order.verify(baseline).measure();
        order.verify(jdbc).update("INSERT IGNORE INTO public_storage_ledger (id,occupied_bytes) VALUES (1,?)", 90L);
        order.verify(jdbc).queryForObject("SELECT id FROM public_storage_ledger WHERE id=1 FOR UPDATE", Integer.class);
        order.verify(jdbc).queryForMap(ACCOUNT, 7L, "as_test");
        order.verify(jdbc).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes+? WHERE id=1", 10L);
        order.verify(jdbc).update("UPDATE workspace_quota_ledger SET charged_bytes=?,quota_initialized=TRUE WHERE owner_id=? AND session_id=?", 40L, 7L, "as_test");
        order.verify(jdbc).update("INSERT INTO workspace_source_journal (operation_id,owner_id,session_id,attachment_id,root_alias,target_relative,state) VALUES (?,?,?,?,'workspace-sql',?,?)", operation, 7L, "as_test", "attachment", "as_test/attachment", "writing");
        account(40, true, 35); lease(operation, "attachment", "writing");
        lifecycle.receipt(7, "as_test", operation, 35);
        verify(jdbc).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1", 5L);
        verify(jdbc).update("UPDATE workspace_quota_ledger SET charged_bytes=? WHERE owner_id=? AND session_id=?", 35L, 7L, "as_test");
        verify(jdbc).update("UPDATE workspace_source_journal SET state='verified' WHERE operation_id=?", operation);
        verify(baseline, times(1)).measure();
    }
    @Test void initializedPositiveDiscrepancyCannotInventCapacity() throws Exception {
        enabled(90); account(30, true, 41);
        assertEquals(507, assertThrows(ResponseStatusException.class,
                () -> lifecycle.begin(7, "as_test", "attachment", 0, 0, false)).getStatusCode().value());
        assertTrue(mockingDetails(jdbc).getInvocations().stream().noneMatch(i ->
                i.getArgument(0) instanceof String sql && sql.startsWith("INSERT INTO workspace_source_journal")));
    }
    @Test void uploadChargesRealSourceDayButDeletionDoesNotRecharge() throws Exception {
        enabled(30); account(30, true, 30);
        // Exact owner and query, dynamic UTC date only (lifecycle has no injected Clock).
        when(jdbc.queryForObject(eq("SELECT upload_bytes FROM public_day_ledger WHERE user_id=? AND usage_day=? FOR UPDATE"), eq(Long.class), eq(7L), any(LocalDate.class))).thenReturn(46L);
        String operation = lifecycle.begin(7, "as_test", "attachment", 20, 4, false);
        verify(jdbc).update(eq("UPDATE public_day_ledger SET upload_bytes=upload_bytes+? WHERE user_id=? AND usage_day=?"), eq(4L), eq(7L), any(LocalDate.class));
        // Persisted account after admission; physical SQL snapshot is 34 bytes.
        account(50, true, 34); lease(operation, "attachment", "writing");
        lifecycle.receipt(7, "as_test", operation, 34);
        account(34, true, 34);
        when(jdbc.queryForObject("SELECT occupied_bytes FROM public_storage_ledger WHERE id=1", Long.class)).thenReturn(34L);
        lifecycle.begin(7, "as_test", "attachment", 0, 0, true);
        verify(jdbc, times(1)).queryForObject(eq("SELECT upload_bytes FROM public_day_ledger WHERE user_id=? AND usage_day=? FOR UPDATE"), eq(Long.class), eq(7L), any(LocalDate.class));
    }
    @Test void missingOrMismatchedSqlReceiptNeverReleasesCapacity() throws Exception {
        enabled(40); account(40, true, 35);
        assertThrows(IllegalStateException.class, () -> lifecycle.receipt(7, "as_test", "missing", 35));
        lease("operation", "attachment", "writing");
        assertThrows(IllegalStateException.class, () -> lifecycle.receipt(7, "as_test", "operation", 34));
        verify(jdbc, never()).update(eq("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1"), anyLong());
        verify(jdbc, never()).update("UPDATE workspace_source_journal SET state='verified' WHERE operation_id=?", "operation");
    }
    @Test void deletionRequiresActualSqlAbsenceThenSettlesMeasuredRemainder() throws Exception {
        enabled(40); account(40, true, 4); lease("delete", "workspace", "deleting");
        when(jdbc.queryForObject("SELECT COUNT(*) FROM agent_workspace WHERE user_id=? AND session_id=?", Long.class, 7L, "as_test")).thenReturn(1L);
        assertThrows(IllegalStateException.class, () -> lifecycle.deleted(7, "as_test", "workspace", "delete"));
        verify(jdbc, never()).queryForList(JOURNAL, "delete", 7L, "as_test");
        when(jdbc.queryForObject("SELECT COUNT(*) FROM agent_workspace WHERE user_id=? AND session_id=?", Long.class, 7L, "as_test")).thenReturn(0L);
        account(40, true, 0);
        lifecycle.deleted(7, "as_test", "workspace", "delete");
        verify(jdbc).update("UPDATE public_storage_ledger SET occupied_bytes=occupied_bytes-? WHERE id=1", 40L);
    }
    @Test void quotaOffStillRequiresOwnerJournalAndExactSnapshot() {
        account(0, false, 4);
        String operation = lifecycle.begin(7, "as_test", "attachment", 20, 4, false);
        lease(operation, "attachment", "writing");
        lifecycle.receipt(7, "as_test", operation, 4);
        verify(jdbc).update("UPDATE workspace_source_journal SET state='verified' WHERE operation_id=?", operation);
        verifyNoInteractions(baseline);
        assertTrue(mockingDetails(jdbc).getInvocations().stream().noneMatch(i ->
                i.getArgument(0) instanceof String sql && sql.contains("public_")));
    }
}
