package com.nexus.chat.service;

import com.nexus.chat.config.ChatParticipantSchema;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageSource;
import com.nexus.chat.model.MessageWriteAuthorization;
import com.nexus.chat.model.MessageWriteAuthorization.Action;
import com.nexus.chat.model.MessageWriteAuthorization.Draft;
import com.nexus.chat.model.MessageWriteAuthorization.State;
import com.nexus.chat.repository.MessageWriteAuthorizationRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * SOURCE ONLY / NOT RUN. Existing H2 dependency, synthetic schema and a real LOCAL transaction manager.
 * No SpringBootTest, application resources, target DB, MySQL migration execution or message publication.
 * The message inserts below stand in for a future caller; they do NOT prove MessageService wiring.
 */
class MessageWriteAuthorizationServiceTest {
    private static final String CLIENT = "reply-1";
    private static final Duration TTL = Duration.ofMinutes(5);
    private JdbcTemplate jdbc;
    private MessageWriteAuthorizationRepository repository;
    private MessageWriteAuthorizationService service;
    private TransactionTemplate tx;
    private MutableClock clock;

    @BeforeEach
    void syntheticDatabase() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:c2_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        clock = new MutableClock(Instant.parse("2026-12-18T10:00:00Z"));
        repository = new MessageWriteAuthorizationRepository(jdbc);
        service = new MessageWriteAuthorizationService(repository, mock(ChatParticipantSchema.class), clock);
        // Deliberately NOT the MySQL v2 script: only the columns needed by the JDBC/domain contract.
        for (String ddl : new String[]{
                "CREATE TABLE users (id BIGINT PRIMARY KEY)",
                "CREATE TABLE chats (id BIGINT PRIMARY KEY)",
                "CREATE TABLE chat_members (chat_id BIGINT, user_id BIGINT, PRIMARY KEY(chat_id, user_id))",
                "CREATE TABLE agent_actors (id VARCHAR(64) PRIMARY KEY, active BOOLEAN NOT NULL)",
                "CREATE TABLE chat_agent_participants (chat_id BIGINT, agent_id VARCHAR(64), PRIMARY KEY(chat_id, agent_id))",
                """
                CREATE TABLE messages (
                    id BIGINT PRIMARY KEY, chat_id BIGINT NOT NULL, sender_id BIGINT NULL,
                    content VARCHAR(2048), message_type VARCHAR(16), file_url VARCHAR(500),
                    client_request_id VARCHAR(128), client_request_fingerprint VARCHAR(64),
                    client_message_id VARCHAR(36) UNIQUE, reply_to_message_id BIGINT,
                    FOREIGN KEY(sender_id) REFERENCES users(id), FOREIGN KEY(chat_id) REFERENCES chats(id))
                """,
                """
                CREATE TABLE message_author_metadata (
                    message_id BIGINT PRIMARY KEY, author_type VARCHAR(16), author_id VARCHAR(64),
                    invoking_user_id BIGINT, trigger_type VARCHAR(32), agent_session_id VARCHAR(64),
                    run_id VARCHAR(64), source_message_id BIGINT,
                    FOREIGN KEY(message_id) REFERENCES messages(id) ON DELETE CASCADE)
                """,
                """
                CREATE TABLE message_write_authorizations (
                    id VARCHAR(36) PRIMARY KEY, action VARCHAR(32) NOT NULL, state VARCHAR(16) NOT NULL,
                    actor_type VARCHAR(16) NOT NULL, actor_id VARCHAR(64) NOT NULL,
                    invoking_user_id BIGINT NOT NULL, target_chat_id BIGINT NOT NULL,
                    payload_hash VARCHAR(64) NOT NULL, trigger_type VARCHAR(32) NOT NULL,
                    agent_session_id VARCHAR(64), run_id VARCHAR(64), source_message_id BIGINT,
                    reply_to_message_id BIGINT, created_at TIMESTAMP(6) NOT NULL, expires_at TIMESTAMP(6) NOT NULL,
                    consumed_client_msg_id VARCHAR(128), consumed_message_id BIGINT, consumed_at TIMESTAMP(6),
                    UNIQUE(actor_type, actor_id, invoking_user_id, consumed_client_msg_id),
                    UNIQUE(consumed_message_id), FOREIGN KEY(consumed_message_id) REFERENCES messages(id),
                    CHECK(expires_at > created_at),
                    CHECK((state = 'CONSUMED' AND consumed_client_msg_id IS NOT NULL
                           AND consumed_message_id IS NOT NULL AND consumed_at IS NOT NULL
                           AND consumed_at >= created_at AND consumed_at < expires_at)
                          OR (state IN ('DRAFT', 'REVOKED') AND consumed_client_msg_id IS NULL
                              AND consumed_message_id IS NULL AND consumed_at IS NULL)))
                """
        }) jdbc.execute(ddl);
        jdbc.update("INSERT INTO users VALUES (1), (2)");
        jdbc.update("INSERT INTO chats VALUES (10), (11)");
        jdbc.update("INSERT INTO chat_members VALUES (10, 1), (10, 2), (11, 1), (11, 2)");
        jdbc.update("INSERT INTO agent_actors VALUES ('nexus-assistant', TRUE), ('other-agent', TRUE)");
        jdbc.update("INSERT INTO chat_agent_participants VALUES "
                + "(10, 'nexus-assistant'), (11, 'nexus-assistant'), (10, 'other-agent'), (11, 'other-agent')");
        for (long id : new long[]{90, 91, 92}) {
            jdbc.update("INSERT INTO messages (id, chat_id, sender_id, content, message_type) VALUES (?, ?, 1, 'anchor', 'text')",
                    id, id == 92 ? 11L : 10L);
        }
    }

    @AfterEach
    void closeSyntheticDatabase() { if (jdbc != null) jdbc.execute("SHUTDOWN"); }

    @Test
    void issuedFactsAndConsumptionBindingAreImmutableSnapshots() {
        Draft draft = draft();
        MessageWriteAuthorization issued = issue(draft);
        assertAll(() -> assertEquals(State.DRAFT, issued.state()),
                () -> assertNull(issued.binding()), () -> assertTrue(issued.matches(draft)),
                () -> assertEquals(draft.payloadHash(), issued.payloadHash()),
                () -> assertEquals(issued.createdAt().plus(TTL), issued.expiresAt()),
                () -> assertNotEquals(issued.id(), issue(draft).id()));
        MessageWriteAuthorization consumed = issued.consumed(CLIENT, 100L, issued.createdAt().plusSeconds(1));
        assertEquals(State.DRAFT, issued.state());
        assertEquals(100L, consumed.binding().messageId());
        assertSame(consumed, consumed.consumed(CLIENT, 100L, issued.expiresAt().plusSeconds(1)));
        assertThrows(IllegalStateException.class, () -> consumed.consumed("reply-2", 100L, issued.createdAt()));
        assertThrows(IllegalStateException.class, () -> consumed.consumed(CLIENT, 101L, issued.createdAt()));
        assertThrows(IllegalStateException.class, consumed::revoked);
    }

    @Test
    void everySubmissionFactMustMatchTheIssuedDraftIncludingSourceAndReply() {
        MessageWriteAuthorization issued = issue(draft());
        List<Draft> conflicts = List.of(
                with(ActorRef.agent("other-agent"), 1L, 10L, "approved draft", Message.MessageType.text, null, source(90L), 90L),
                with(ActorRef.agent("nexus-assistant"), 2L, 10L, "approved draft", Message.MessageType.text, null, source(90L), 90L),
                with(ActorRef.agent("nexus-assistant"), 1L, 11L, "approved draft", Message.MessageType.text, null, source(90L), 90L),
                with(ActorRef.agent("nexus-assistant"), 1L, 10L, "different", Message.MessageType.text, null, source(90L), 90L),
                with(ActorRef.agent("nexus-assistant"), 1L, 10L, "approved draft", Message.MessageType.emoji, null, source(90L), 90L),
                with(ActorRef.agent("nexus-assistant"), 1L, 10L, "approved draft", Message.MessageType.text, "other-ref", source(90L), 90L),
                with(ActorRef.agent("nexus-assistant"), 1L, 10L, "approved draft", Message.MessageType.text, null, source(91L), 90L),
                with(ActorRef.agent("nexus-assistant"), 1L, 10L, "approved draft", Message.MessageType.text, null,
                        new MessageSource(MessageSource.Trigger.AGENT_CONFIRMED_REPLY, "other-session", "other-run", 90L), 90L),
                with(ActorRef.agent("nexus-assistant"), 1L, 10L, "approved draft", Message.MessageType.text, null, source(90L), 91L));
        for (Draft conflict : conflicts) {
            assertNotEquals(draft().payloadHash(), conflict.payloadHash());
            assertThrows(BusinessException.class, () -> tx.execute(status -> service.lockAndValidate(issued.id(), conflict, CLIENT)));
        }
        assertEquals(State.DRAFT, read(issued.id()).state());
        assertEquals(0, agentMessageCount());
        assertThrows(IllegalArgumentException.class, () -> with(ActorRef.user(1L), 1L, 10L,
                "approved draft", Message.MessageType.text, null, source(90L), 90L));
        assertThrows(IllegalArgumentException.class, () -> with(ActorRef.agent("nexus-assistant"), 1L, 10L,
                "approved draft", Message.MessageType.text, null, MessageSource.userSend(), 90L));
        assertThrows(IllegalArgumentException.class, () -> new Draft(null, ActorRef.agent("nexus-assistant"),
                1L, 10L, "approved draft", Message.MessageType.text, null, source(90L), 90L));
    }

    @Test
    void expiryBoundaryAndRevocationDenyWithoutWritingMessages() {
        MessageWriteAuthorization expires = Objects.requireNonNull(tx.execute(status -> service.issue(draft(), Duration.ofMinutes(1))));
        clock.advance(Duration.ofMinutes(1));
        assertThrows(BusinessException.class, () -> tx.execute(status -> service.lockAndValidate(expires.id(), draft(), CLIENT)));
        MessageWriteAuthorization cancelled = issue(draft());
        MessageWriteAuthorization revoked = Objects.requireNonNull(tx.execute(status -> service.revoke(cancelled.id(), draft())));
        assertEquals(State.REVOKED, revoked.state());
        assertEquals(revoked, tx.execute(status -> service.revoke(cancelled.id(), draft())));
        assertThrows(BusinessException.class, () -> tx.execute(status -> service.lockAndValidate(cancelled.id(), draft(), CLIENT)));
        assertEquals(0, agentMessageCount());
    }

    @Test
    void consumptionRechecksExpiryAfterTheMessageWasPreparedAndRollsBackEverything() {
        MessageWriteAuthorization issued = Objects.requireNonNull(tx.execute(status -> service.issue(draft(), Duration.ofMinutes(1))));
        assertThrows(BusinessException.class, () -> tx.execute(status -> {
            var locked = service.lockAndValidate(issued.id(), draft(), CLIENT);
            persist(100L, draft(), CLIENT);
            clock.advance(Duration.ofMinutes(1));
            return service.consume(locked, 100L);
        }));
        assertEquals(State.DRAFT, read(issued.id()).state());
        assertEquals(0, agentMessageCount());
    }

    @Test
    void consumedRetryReturnsOriginalEvenAfterExpiryButNeverRebindsClientOrMessage() {
        MessageWriteAuthorization issued = issue(draft());
        assertEquals(100L, publish(issued.id(), draft(), CLIENT, 100L));
        MessageWriteAuthorization original = read(issued.id());
        clock.advance(Duration.ofMinutes(6));
        assertEquals(100L, tx.<Long>execute(status -> {
            var locked = service.lockAndValidate(issued.id(), draft(), CLIENT);
            assertEquals(100L, locked.existingMessageId().orElseThrow());
            return service.consume(locked, 100L);
        }));
        assertThrows(BusinessException.class, () -> tx.execute(status -> service.lockAndValidate(issued.id(), draft(), "reply-2")));
        assertThrows(BusinessException.class, () -> tx.execute(status -> {
            var locked = service.lockAndValidate(issued.id(), draft(), CLIENT);
            persist(101L, draft(), "extra-message");
            return service.consume(locked, 101L);
        }));
        assertThrows(BusinessException.class, () -> tx.execute(status -> service.revoke(issued.id(), draft())));
        assertEquals(original, read(issued.id()));
        assertEquals(1, agentMessageCount());
    }

    @Test
    void durableThreePartKeyReturnsOnlyTheIdenticalOriginalAcrossServerDraftIds() {
        MessageWriteAuthorization first = issue(draft());
        publish(first.id(), draft(), CLIENT, 100L);
        MessageWriteAuthorization another = issue(draft());
        assertEquals(100L, tx.<Long>execute(status -> {
            var locked = service.lockAndValidate(another.id(), draft(), CLIENT);
            assertEquals(100L, locked.existingMessageId().orElseThrow());
            return service.consume(locked, 100L);
        }));
        // A replay is NOT a second consumption or a second message; the independent draft stays unconsumed.
        assertEquals(State.DRAFT, read(another.id()).state());
        Draft changed = with(ActorRef.agent("nexus-assistant"), 1L, 10L, "different",
                Message.MessageType.text, null, source(90L), 90L);
        Draft otherTarget = with(ActorRef.agent("nexus-assistant"), 1L, 11L, "approved draft",
                Message.MessageType.text, null, source(92L), 92L);
        for (Draft conflict : List.of(changed, otherTarget)) {
            MessageWriteAuthorization conflictDraft = issue(conflict);
            assertThrows(BusinessException.class,
                    () -> tx.execute(status -> service.lockAndValidate(conflictDraft.id(), conflict, CLIENT)));
        }
        assertEquals(1, agentMessageCount());
    }

    @Test
    void callerRollbackRestoresDraftAndRemovesTheFutureMessageAndMetadata() {
        MessageWriteAuthorization issued = issue(draft());
        tx.execute(status -> {
            var locked = service.lockAndValidate(issued.id(), draft(), CLIENT);
            persist(100L, draft(), CLIENT);
            assertEquals(100L, service.consume(locked, 100L));
            assertEquals(State.CONSUMED, repository.findForUpdate(issued.id()).orElseThrow().state());
            status.setRollbackOnly();
            return null;
        });
        assertEquals(State.DRAFT, read(issued.id()).state());
        assertNull(read(issued.id()).binding());
        assertEquals(0, agentMessageCount());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM message_author_metadata", Integer.class));
        assertEquals(101L, publish(issued.id(), draft(), CLIENT, 101L));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM messages WHERE sender_id = 1", Integer.class));
    }

    @Test
    void sameTransactionDoubleConsumePerformsOnlyOneCas() {
        MessageWriteAuthorization issued = issue(draft());
        MessageWriteAuthorizationRepository observed = spy(repository);
        MessageWriteAuthorizationService observedService = new MessageWriteAuthorizationService(
                observed, mock(ChatParticipantSchema.class), clock);
        tx.execute(status -> {
            var locked = observedService.lockAndValidate(issued.id(), draft(), CLIENT);
            persist(100L, draft(), CLIENT);
            assertEquals(100L, observedService.consume(locked, 100L));
            assertEquals(100L, observedService.consume(locked, 100L));
            return null;
        });
        verify(observed, times(1)).compareAndConsume(any(MessageWriteAuthorization.class), eq(CLIENT), eq(100L),
                any(java.time.LocalDateTime.class));
        assertEquals(1, agentMessageCount());
    }

    @Test
    void failedAuthorizationCasPropagatesAndRollsBackThePreparedMessage() {
        MessageWriteAuthorization issued = issue(draft());
        MessageWriteAuthorizationRepository conflicting = spy(repository);
        doReturn(false).when(conflicting).compareAndConsume(any(MessageWriteAuthorization.class), eq(CLIENT), eq(100L),
                any(java.time.LocalDateTime.class));
        MessageWriteAuthorizationService failing = new MessageWriteAuthorizationService(
                conflicting, mock(ChatParticipantSchema.class), clock);
        assertThrows(BusinessException.class, () -> tx.execute(status -> {
            var locked = failing.lockAndValidate(issued.id(), draft(), CLIENT);
            persist(100L, draft(), CLIENT);
            return failing.consume(locked, 100L);
        }));
        assertEquals(State.DRAFT, read(issued.id()).state());
        assertNull(read(issued.id()).binding());
        assertEquals(0, agentMessageCount());
        verify(conflicting, times(1)).compareAndConsume(any(MessageWriteAuthorization.class), eq(CLIENT), eq(100L),
                any(java.time.LocalDateTime.class));
    }

    @Test
    void consumptionRequiresOriginatingWritableJdbcTransactionNotJustAnOldHandle() {
        MessageWriteAuthorization issued = issue(draft());
        assertThrows(IllegalStateException.class, () -> service.lockAndValidate(issued.id(), draft(), CLIENT));
        assertThrows(IllegalStateException.class, () -> service.issue(draft(), TTL));
        var escaped = Objects.requireNonNull(tx.execute(status -> service.lockAndValidate(issued.id(), draft(), CLIENT)));
        assertThrows(IllegalStateException.class, () -> tx.execute(status -> service.consume(escaped, 100L)));
        tx.setReadOnly(true);
        try {
            assertThrows(IllegalStateException.class, () -> tx.execute(status -> service.lockAndValidate(issued.id(), draft(), CLIENT)));
        } finally { tx.setReadOnly(false); }
        assertEquals(State.DRAFT, read(issued.id()).state());
        assertEquals(0, agentMessageCount());
    }

    @Test
    void liveHumanMembershipParticipantAndActiveCatalogAreRecheckedAtConsumption() {
        MessageWriteAuthorization issued = issue(draft());
        for (String removal : List.of(
                "DELETE FROM chat_members WHERE chat_id = 10 AND user_id = 1",
                "DELETE FROM chat_agent_participants WHERE chat_id = 10 AND agent_id = 'nexus-assistant'",
                "UPDATE agent_actors SET active = FALSE WHERE id = 'nexus-assistant'")) {
            assertThrows(BusinessException.class, () -> tx.execute(status -> {
                var locked = service.lockAndValidate(issued.id(), draft(), CLIENT);
                jdbc.update(removal);
                persist(100L, draft(), CLIENT);
                return service.consume(locked, 100L);
            }));
            assertEquals(State.DRAFT, read(issued.id()).state());
            assertEquals(0, agentMessageCount());
        }
        jdbc.update("DELETE FROM chat_members WHERE chat_id = 10 AND user_id = 1");
        assertThrows(BusinessException.class, () -> tx.execute(status -> service.lockAndValidate(issued.id(), draft(), CLIENT)));
        assertEquals(State.REVOKED, tx.execute(status -> service.revoke(issued.id(), draft())).state());
    }

    @Test
    void wrongPersistedMessageFactsOrMissingTypedMetadataNeverConsume() {
        MessageWriteAuthorization issued = issue(draft());
        for (String mutation : List.of(
                "UPDATE messages SET content = 'tampered' WHERE id = 100",
                "UPDATE messages SET sender_id = 1 WHERE id = 100",
                "UPDATE messages SET chat_id = 11 WHERE id = 100",
                "UPDATE messages SET client_request_id = 'reply-2' WHERE id = 100",
                "UPDATE messages SET client_request_fingerprint = 'bad-hash' WHERE id = 100",
                "UPDATE messages SET client_message_id = 'other-namespace' WHERE id = 100",
                "UPDATE messages SET reply_to_message_id = 91 WHERE id = 100",
                "UPDATE message_author_metadata SET author_id = 'other-agent' WHERE message_id = 100",
                "UPDATE message_author_metadata SET invoking_user_id = 2 WHERE message_id = 100",
                "UPDATE message_author_metadata SET run_id = 'other-run' WHERE message_id = 100",
                "DELETE FROM message_author_metadata WHERE message_id = 100")) {
            assertThrows(BusinessException.class, () -> tx.execute(status -> {
                var locked = service.lockAndValidate(issued.id(), draft(), CLIENT);
                persist(100L, draft(), CLIENT);
                jdbc.update(mutation);
                return service.consume(locked, 100L);
            }));
            assertNull(read(issued.id()).binding());
            assertEquals(0, agentMessageCount());
        }
    }

    @Test
    void crossChatReplyAndSourceAreRejectedBeforeIssuance() {
        for (Draft invalid : List.of(
                with(ActorRef.agent("nexus-assistant"), 1L, 10L, "approved draft", Message.MessageType.text, null, source(90L), 92L),
                with(ActorRef.agent("nexus-assistant"), 1L, 10L, "approved draft", Message.MessageType.text, null, source(92L), 90L))) {
            assertThrows(BusinessException.class, () -> issue(invalid));
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM message_write_authorizations", Integer.class));
    }

    @Test
    void disabledFeatureNeverTouchesRepositoryAndEntryPointsAreInternalMandatoryConsumers() throws Exception {
        ChatParticipantSchema disabled = mock(ChatParticipantSchema.class);
        doThrow(new BusinessException("error.message.agent.participant.disabled")).when(disabled).requireEnabled();
        MessageWriteAuthorizationRepository untouched = mock(MessageWriteAuthorizationRepository.class);
        MessageWriteAuthorizationService off = new MessageWriteAuthorizationService(untouched, disabled, clock);
        assertThrows(BusinessException.class, () -> off.issue(draft(), TTL));
        assertThrows(BusinessException.class, () -> off.lockAndValidate(UUID.randomUUID(), draft(), CLIENT));
        assertThrows(BusinessException.class, () -> off.consume(null, 100L));
        assertThrows(BusinessException.class, () -> off.revoke(UUID.randomUUID(), draft()));
        verifyNoInteractions(untouched);
        for (Class<?> type : List.of(MessageWriteAuthorizationService.class, MessageWriteAuthorizationRepository.class)) {
            ConditionalOnProperty condition = type.getAnnotation(ConditionalOnProperty.class);
            assertEquals("agent.chat-participant", condition.prefix());
            assertArrayEquals(new String[]{"enabled"}, condition.name());
            assertEquals("true", condition.havingValue());
            assertFalse(condition.matchIfMissing());
        }
        for (Method method : MessageWriteAuthorizationService.class.getDeclaredMethods()) {
            if (!Set.of("issue", "lockAndValidate", "consume", "revoke").contains(method.getName())) continue;
            assertFalse(Modifier.isPublic(method.getModifiers()) || Modifier.isProtected(method.getModifiers()));
            for (Class<?> parameter : method.getParameterTypes()) assertNotEquals(boolean.class, parameter);
            if (!method.getName().equals("issue")) {
                assertEquals(Propagation.MANDATORY, method.getAnnotation(Transactional.class).propagation());
            }
        }
        assertEquals(Propagation.REQUIRED, MessageWriteAuthorizationService.class
                .getDeclaredMethod("issue", Draft.class, Duration.class).getAnnotation(Transactional.class).propagation());
    }

    @Test
    void existingMessageServiceStillRejectsAgentEvenWithAClientAuthorizationString() {
        MessageService unchanged = mock(MessageService.class, CALLS_REAL_METHODS);
        MessageSubmission forged = new MessageSubmission(10L, ActorRef.agent("nexus-assistant"), 1L,
                "approved draft", Message.MessageType.text, null, CLIENT, 90L, source(90L), "confirmed=true:client-token");
        assertThrows(BusinessException.class, () -> unchanged.submit(forged));
        MessageSubmission userDraft = MessageSubmission.user(10L, 1L, "edited by human", Message.MessageType.text, null, CLIENT, 90L);
        assertEquals(ActorRef.user(1L), userDraft.author());
        assertEquals(MessageSource.userSend(), userDraft.source());
        assertNull(userDraft.writeAuthorization());
    }

    private MessageWriteAuthorization issue(Draft draft) {
        return Objects.requireNonNull(tx.execute(status -> service.issue(draft, TTL)));
    }

    private MessageWriteAuthorization read(UUID id) {
        return Objects.requireNonNull(tx.execute(status -> repository.findForUpdate(id).orElseThrow()));
    }

    private Long publish(UUID id, Draft request, String client, Long messageId) {
        return tx.execute(status -> {
            var locked = service.lockAndValidate(id, request, client);
            assertTrue(locked.existingMessageId().isEmpty());
            persist(messageId, request, client);
            return service.consume(locked, messageId);
        });
    }

    private void persist(Long messageId, Draft request, String client) {
        jdbc.update("INSERT INTO messages (id, chat_id, sender_id, content, message_type, file_url, client_request_id, "
                        + "client_request_fingerprint, client_message_id, reply_to_message_id) VALUES (?, ?, NULL, ?, ?, ?, ?, ?, ?, ?)",
                messageId, request.targetChatId(), request.content(), request.messageType().name(), request.fileUrl(),
                client, request.payloadHash(), request.messageNamespace(client), request.replyToMessageId());
        jdbc.update("INSERT INTO message_author_metadata (message_id, author_type, author_id, invoking_user_id, trigger_type, "
                        + "agent_session_id, run_id, source_message_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                messageId, request.actor().type().name(), request.actor().id(), request.invokingUserId(),
                request.source().trigger().name(), request.source().agentSessionId(), request.source().runId(), request.source().sourceMessageId());
    }

    private int agentMessageCount() {
        return Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM messages WHERE sender_id IS NULL", Integer.class));
    }

    private static Draft draft() {
        return with(ActorRef.agent("nexus-assistant"), 1L, 10L, "approved draft", Message.MessageType.text, null, source(90L), 90L);
    }

    private static Draft with(ActorRef actor, Long invoker, Long target, String content, Message.MessageType type,
                              String fileUrl, MessageSource source, Long reply) {
        return new Draft(Action.AGENT_REPLY_PUBLISH, actor, invoker, target, content, type, fileUrl, source, reply);
    }

    private static MessageSource source(Long id) {
        return new MessageSource(MessageSource.Trigger.AGENT_CONFIRMED_REPLY, "session-1", "run-1", id);
    }

    private static final class MutableClock extends Clock {
        private Instant instant;
        private MutableClock(Instant instant) { this.instant = instant; }
        private void advance(Duration duration) { instant = instant.plus(duration); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) {
            if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException("UTC fixture only");
            return this;
        }
        @Override public Instant instant() { return instant; }
    }
}
