package com.nexus.chat.repository;

import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageSource;
import com.nexus.chat.model.MessageWriteAuthorization;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** SOURCE ONLY / NOT RUN. Mock SQL contract; mock resource binding is not MySQL/rollback evidence. */
class MessageWriteAuthorizationRepositoryTest {
    private JdbcTemplate jdbc;
    private DataSource dataSource;
    private MessageWriteAuthorizationRepository repository;

    @BeforeEach
    void fixture() {
        jdbc = mock(JdbcTemplate.class);
        dataSource = mock(DataSource.class);
        when(jdbc.getDataSource()).thenReturn(dataSource);
        repository = new MessageWriteAuthorizationRepository(jdbc);
    }

    @AfterEach
    void clearMockTransaction() {
        if (TransactionSynchronizationManager.hasResource(dataSource)) {
            TransactionSynchronizationManager.unbindResource(dataSource);
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(false);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
    }

    @Test
    void constructorAndMissingTransactionDoNotReadAnyTable() {
        verifyNoInteractions(jdbc);
        assertThrows(IllegalStateException.class, () -> repository.findForUpdate(UUID.randomUUID()));
        assertThrows(IllegalStateException.class, () -> repository.insert(draft()));
        verifyNoInteractions(jdbc);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        assertThrows(IllegalStateException.class, () -> repository.findForUpdate(UUID.randomUUID()));
        assertTrue(mockingDetails(jdbc).getInvocations().stream()
                .allMatch(call -> call.getMethod().getName().equals("getDataSource")));
    }

    @Test
    void consumptionCasSetsOnlyBindingAndComparesEveryImmutableFactAndExpiry() {
        bindMockTransaction();
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        MessageWriteAuthorization expected = draft();
        LocalDateTime at = expected.createdAt().plusSeconds(1);
        assertTrue(repository.compareAndConsume(expected, "reply-1", 100L, at));
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(sql.capture(), args.capture());
        assertEquals("UPDATE message_write_authorizations SET state = ?, consumed_client_msg_id = ?, "
                + "consumed_message_id = ?, consumed_at = ?", sql.getValue().split(" WHERE ", 2)[0]);
        for (String fact : List.of("id", "action", "actor_type", "actor_id", "invoking_user_id", "target_chat_id",
                "payload_hash", "trigger_type", "agent_session_id", "run_id", "source_message_id",
                "reply_to_message_id", "created_at", "expires_at")) {
            assertTrue(sql.getValue().substring(sql.getValue().indexOf(" WHERE ")).contains(fact + " = ?"), fact);
        }
        assertTrue(sql.getValue().contains("state = 'DRAFT'"));
        assertTrue(sql.getValue().contains("consumed_client_msg_id IS NULL"));
        assertTrue(sql.getValue().contains("consumed_message_id IS NULL"));
        assertTrue(sql.getValue().contains("consumed_at IS NULL"));
        assertTrue(sql.getValue().contains("created_at <= ? AND expires_at > ?"));
        Object[] values = args.getValue();
        assertEquals(24, values.length);
        assertArrayEquals(new Object[]{"CONSUMED", "reply-1", 100L, Timestamp.valueOf(at)},
                java.util.Arrays.copyOfRange(values, 0, 4));
        assertEquals(expected.id().toString(), values[4]);
        assertEquals(expected.payloadHash(), values[10]);
        for (int index = 12; index < 20; index++) assertNull(values[index]);
        assertEquals(Timestamp.valueOf(expected.createdAt()), values[20]);
        assertEquals(Timestamp.valueOf(expected.expiresAt()), values[21]);
        assertEquals(Timestamp.valueOf(at), values[22]);
        assertEquals(Timestamp.valueOf(at), values[23]);
    }

    @Test
    void failedCasNeverRetriesOrUpdatesMessageRowsAndConsumedSnapshotCannotBeOverwritten() {
        bindMockTransaction();
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);
        MessageWriteAuthorization expected = draft();
        assertFalse(repository.compareAndConsume(expected, "reply-1", 100L, expected.createdAt().plusSeconds(1)));
        verify(jdbc, times(1)).update(startsWith("UPDATE message_write_authorizations SET"), any(Object[].class));
        MessageWriteAuthorization consumed = expected.consumed("reply-1", 100L, expected.createdAt().plusSeconds(1));
        assertThrows(IllegalArgumentException.class,
                () -> repository.compareAndConsume(consumed, "reply-2", 101L, expected.createdAt().plusSeconds(2)));
        assertThrows(IllegalArgumentException.class, () -> repository.compareAndRevoke(consumed));
        verify(jdbc, times(1)).update(anyString(), any(Object[].class));
        assertFalse(repository.compareAndRevoke(expected));
        verify(jdbc).update(startsWith("UPDATE message_write_authorizations SET state = 'REVOKED' WHERE id = ?"),
                any(Object[].class));
    }

    @Test
    void authorizationReadsAlwaysLockAndNeverUseAnInMemorySnapshotAsTruth() {
        bindMockTransaction();
        MessageWriteAuthorization first = draft();
        MessageWriteAuthorization revoked = first.revoked();
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<MessageWriteAuthorization>>any(), any(Object[].class)))
                .thenReturn(List.of(first), List.of(revoked));
        assertSame(first, repository.findForUpdate(first.id()).orElseThrow());
        assertSame(revoked, repository.findForUpdate(first.id()).orElseThrow());
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc, times(2)).query(sql.capture(), ArgumentMatchers.<RowMapper<MessageWriteAuthorization>>any(), any(Object[].class));
        for (String query : sql.getAllValues()) assertTrue(query.endsWith("WHERE id = ? FOR UPDATE"));
    }

    @Test
    void catalogParticipantAndHumanAreLockedAndCatalogSpellingMustMatchExactly() {
        bindMockTransaction();
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class)))
                .thenAnswer(call -> call.<String>getArgument(0).startsWith("SELECT user_id")
                        ? List.of(1L) : List.of("nexus-assistant"));
        assertTrue(repository.lockCurrentAccess(serverDraft()));
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc, times(3)).query(sql.capture(), ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class));
        assertTrue(sql.getAllValues().get(0).contains("agent_actors WHERE id = ? AND active = TRUE"));
        assertTrue(sql.getAllValues().get(1).contains("chat_agent_participants"));
        assertTrue(sql.getAllValues().get(2).contains("chat_members WHERE chat_id = ? AND user_id = ?"));
        for (String query : sql.getAllValues()) assertTrue(query.endsWith("FOR UPDATE"));
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class)))
                .thenReturn(List.of("NEXUS-assistant"));
        assertFalse(repository.lockCurrentAccess(serverDraft()));
    }

    private void bindMockTransaction() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.bindResource(dataSource, new ConnectionHolder(mock(Connection.class)));
    }

    private static MessageWriteAuthorization draft() {
        LocalDateTime created = LocalDateTime.of(2026, 12, 18, 10, 0);
        return MessageWriteAuthorization.issued(UUID.randomUUID(), serverDraft(), created, created.plusMinutes(5));
    }

    private static MessageWriteAuthorization.Draft serverDraft() {
        return new MessageWriteAuthorization.Draft(MessageWriteAuthorization.Action.AGENT_REPLY_PUBLISH,
                ActorRef.agent("nexus-assistant"), 1L, 10L, "approved draft", Message.MessageType.text, null,
                new MessageSource(MessageSource.Trigger.AGENT_CONFIRMED_REPLY, null, null, null), null);
    }
}
