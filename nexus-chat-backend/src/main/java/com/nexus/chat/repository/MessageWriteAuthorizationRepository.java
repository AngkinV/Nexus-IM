package com.nexus.chat.repository;

import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageSource;
import com.nexus.chat.model.MessageWriteAuthorization;
import com.nexus.chat.model.MessageWriteAuthorization.Draft;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** C2's sole durable authorization source. No JPA mapping, cache, schema creation or autonomous transaction. */
@Repository
@ConditionalOnProperty(prefix = "agent.chat-participant", name = "enabled", havingValue = "true")
public class MessageWriteAuthorizationRepository {
    private static final String COLUMNS = "id, action, state, actor_type, actor_id, invoking_user_id, "
            + "target_chat_id, payload_hash, trigger_type, agent_session_id, run_id, source_message_id, "
            + "reply_to_message_id, created_at, expires_at, consumed_client_msg_id, consumed_message_id, consumed_at";
    private static final String FACTS = "id = ? AND action = ? AND actor_type = ? AND actor_id = ? "
            + "AND invoking_user_id = ? AND target_chat_id = ? AND payload_hash = ? AND trigger_type = ? "
            + "AND (agent_session_id = ? OR (agent_session_id IS NULL AND ? IS NULL)) "
            + "AND (run_id = ? OR (run_id IS NULL AND ? IS NULL)) "
            + "AND (source_message_id = ? OR (source_message_id IS NULL AND ? IS NULL)) "
            + "AND (reply_to_message_id = ? OR (reply_to_message_id IS NULL AND ? IS NULL)) "
            + "AND created_at = ? AND expires_at = ?";
    private static final String UNBOUND = " AND state = 'DRAFT' AND consumed_client_msg_id IS NULL "
            + "AND consumed_message_id IS NULL AND consumed_at IS NULL";
    private final JdbcTemplate jdbc;

    public MessageWriteAuthorizationRepository(JdbcTemplate jdbc) { this.jdbc = Objects.requireNonNull(jdbc); }

    /** Also rejects an unrelated transaction manager or synchronization-only pseudo-transaction. */
    public Object requireWriteTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("C2 requires the caller's active, writable JDBC/message transaction");
        }
        DataSource dataSource = Objects.requireNonNull(jdbc.getDataSource(), "C2 JDBC DataSource required");
        Object resource = TransactionSynchronizationManager.getResource(dataSource);
        if (!(resource instanceof ConnectionHolder)) {
            throw new IllegalStateException("C2 JDBC must participate in the same caller transaction");
        }
        return resource;
    }

    public void insert(MessageWriteAuthorization authorization) {
        requireWriteTransaction();
        if (authorization.state() != MessageWriteAuthorization.State.DRAFT || authorization.binding() != null) {
            throw new IllegalArgumentException("Only a server-issued, unbound DRAFT may be inserted");
        }
        int written = jdbc.update("INSERT INTO message_write_authorizations "
                        + "(id, action, state, actor_type, actor_id, invoking_user_id, target_chat_id, payload_hash, "
                        + "trigger_type, agent_session_id, run_id, source_message_id, reply_to_message_id, created_at, expires_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                authorization.id().toString(), authorization.action().name(), authorization.state().name(),
                authorization.actor().type().name(), authorization.actor().id(), authorization.invokingUserId(),
                authorization.targetChatId(), authorization.payloadHash(), authorization.source().trigger().name(),
                authorization.source().agentSessionId(), authorization.source().runId(),
                authorization.source().sourceMessageId(), authorization.replyToMessageId(),
                Timestamp.valueOf(authorization.createdAt()), Timestamp.valueOf(authorization.expiresAt()));
        if (written != 1) throw new IllegalStateException("C2 draft insert did not write exactly one row");
    }

    /** Non-locking owned lookup to locate immutable provenance before taking canonical binding/run/Scope locks. */
    public Optional<MessageWriteAuthorization> findOwned(UUID id, Long ownerUserId) {
        requireWriteTransaction();
        return only(jdbc.query("SELECT " + COLUMNS + " FROM message_write_authorizations WHERE id = ? AND invoking_user_id = ?",
                (rs, row) -> map(rs), Objects.requireNonNull(id).toString(), ownerUserId));
    }

    public Optional<MessageWriteAuthorization> findForUpdate(UUID id) {
        requireWriteTransaction();
        return only(jdbc.query("SELECT " + COLUMNS + " FROM message_write_authorizations WHERE id = ? FOR UPDATE",
                (rs, row) -> map(rs), Objects.requireNonNull(id).toString()));
    }

    /** Durable three-part request key: (typed AGENT actor, human invoker, client message id), across targets. */
    public Optional<MessageWriteAuthorization> findConsumedForRequest(Draft draft, String clientMsgId) {
        requireWriteTransaction();
        MessageWriteAuthorization.requireClientMsgId(clientMsgId);
        return only(jdbc.query("SELECT " + COLUMNS + " FROM message_write_authorizations "
                        + "WHERE actor_type = ? AND actor_id = ? AND invoking_user_id = ? "
                        + "AND consumed_client_msg_id = ? AND state = 'CONSUMED' FOR UPDATE",
                (rs, row) -> map(rs), draft.actor().type().name(), draft.actor().id(),
                draft.invokingUserId(), clientMsgId));
    }

    /** Locks the live catalog first, serializing same-actor request-key checks even across chats. */
    public boolean lockCurrentAccess(Draft draft) {
        requireWriteTransaction();
        List<String> actors = jdbc.query("SELECT id FROM agent_actors WHERE id = ? AND active = TRUE FOR UPDATE",
                (rs, row) -> rs.getString(1), draft.actor().id());
        if (actors.size() != 1 || !draft.actor().id().equals(actors.get(0))) return false;
        List<String> participants = jdbc.query("SELECT agent_id FROM chat_agent_participants "
                        + "WHERE chat_id = ? AND agent_id = ? FOR UPDATE",
                (rs, row) -> rs.getString(1), draft.targetChatId(), draft.actor().id());
        if (participants.size() != 1 || !draft.actor().id().equals(participants.get(0))) return false;
        List<Long> humans = jdbc.query("SELECT user_id FROM chat_members WHERE chat_id = ? AND user_id = ? FOR UPDATE",
                (rs, row) -> rs.getLong(1), draft.targetChatId(), draft.invokingUserId());
        return humans.size() == 1 && draft.invokingUserId().equals(humans.get(0));
    }

    public boolean lockMessageInTarget(Long messageId, Long targetChatId) {
        requireWriteTransaction();
        List<Long> targets = jdbc.query("SELECT chat_id FROM messages WHERE id = ? FOR UPDATE",
                (rs, row) -> rs.getLong(1), messageId);
        return targets.size() == 1 && targetChatId.equals(targets.get(0));
    }

    /** Future pipeline must flush message + typed metadata on this connection before consuming. */
    public Optional<PersistedMessage> lockBoundMessage(Long messageId) {
        requireWriteTransaction();
        return only(jdbc.query("SELECT m.id, m.chat_id, m.sender_id, m.content, m.message_type, m.file_url, "
                        + "m.client_request_id, m.client_request_fingerprint, m.client_message_id, m.reply_to_message_id, "
                        + "a.author_type, a.author_id, a.invoking_user_id, a.trigger_type, a.agent_session_id, "
                        + "a.run_id, a.source_message_id FROM messages m JOIN message_author_metadata a ON a.message_id = m.id "
                        + "WHERE m.id = ? AND a.author_type = 'AGENT' AND a.trigger_type = 'AGENT_CONFIRMED_REPLY' FOR UPDATE",
                (rs, row) -> new PersistedMessage(rs.getLong("id"), nullableLong(rs, "sender_id"),
                        rs.getString("client_request_id"), rs.getString("client_request_fingerprint"),
                        rs.getString("client_message_id"), new Draft(MessageWriteAuthorization.Action.AGENT_REPLY_PUBLISH,
                        new ActorRef(ActorRef.Type.valueOf(rs.getString("author_type")), rs.getString("author_id")),
                        rs.getLong("invoking_user_id"), rs.getLong("chat_id"), rs.getString("content"),
                        Message.MessageType.valueOf(rs.getString("message_type")), rs.getString("file_url"),
                        source(rs), nullableLong(rs, "reply_to_message_id"))), messageId));
    }

    /** Updates only state and the one-time binding; every issuance fact participates in the CAS. */
    public boolean compareAndConsume(MessageWriteAuthorization expected, String clientMsgId,
                                     Long messageId, LocalDateTime at) {
        requireWriteTransaction();
        if (expected.state() != MessageWriteAuthorization.State.DRAFT) {
            throw new IllegalArgumentException("Consumption CAS requires a DRAFT snapshot");
        }
        MessageWriteAuthorization next = expected.consumed(clientMsgId, messageId, at);
        List<Object> parameters = new ArrayList<>();
        Collections.addAll(parameters, next.state().name(), clientMsgId, messageId, Timestamp.valueOf(at));
        parameters.addAll(factParameters(expected));
        Collections.addAll(parameters, Timestamp.valueOf(at), Timestamp.valueOf(at));
        return jdbc.update("UPDATE message_write_authorizations SET state = ?, consumed_client_msg_id = ?, "
                        + "consumed_message_id = ?, consumed_at = ? WHERE " + FACTS + UNBOUND
                        + " AND created_at <= ? AND expires_at > ?", parameters.toArray()) == 1;
    }

    public boolean compareAndRevoke(MessageWriteAuthorization expected) {
        requireWriteTransaction();
        if (expected.state() != MessageWriteAuthorization.State.DRAFT) {
            throw new IllegalArgumentException("Revocation CAS requires a DRAFT snapshot");
        }
        return jdbc.update("UPDATE message_write_authorizations SET state = 'REVOKED' WHERE " + FACTS + UNBOUND,
                factParameters(expected).toArray()) == 1;
    }

    public record PersistedMessage(Long id, Long senderId, String clientMsgId, String fingerprint,
                                   String clientMessageId, Draft draft) { }

    private static List<Object> factParameters(MessageWriteAuthorization row) {
        List<Object> values = new ArrayList<>();
        Collections.addAll(values, row.id().toString(), row.action().name(), row.actor().type().name(), row.actor().id(),
                row.invokingUserId(), row.targetChatId(), row.payloadHash(), row.source().trigger().name());
        for (Object nullable : new Object[]{row.source().agentSessionId(), row.source().runId(),
                row.source().sourceMessageId(), row.replyToMessageId()}) {
            values.add(nullable);
            values.add(nullable);
        }
        Collections.addAll(values, Timestamp.valueOf(row.createdAt()), Timestamp.valueOf(row.expiresAt()));
        return values;
    }

    private static MessageWriteAuthorization map(ResultSet rs) throws SQLException {
        String client = rs.getString("consumed_client_msg_id");
        Long message = nullableLong(rs, "consumed_message_id");
        LocalDateTime consumed = nullableTime(rs, "consumed_at");
        MessageWriteAuthorization.Binding binding = client == null && message == null && consumed == null ? null
                : new MessageWriteAuthorization.Binding(client, message, consumed);
        return new MessageWriteAuthorization(UUID.fromString(rs.getString("id")),
                MessageWriteAuthorization.Action.valueOf(rs.getString("action")),
                MessageWriteAuthorization.State.valueOf(rs.getString("state")),
                new ActorRef(ActorRef.Type.valueOf(rs.getString("actor_type")), rs.getString("actor_id")),
                rs.getLong("invoking_user_id"), rs.getLong("target_chat_id"), rs.getString("payload_hash"),
                source(rs), nullableLong(rs, "reply_to_message_id"),
                rs.getTimestamp("created_at").toLocalDateTime(), rs.getTimestamp("expires_at").toLocalDateTime(), binding);
    }

    private static MessageSource source(ResultSet rs) throws SQLException {
        return new MessageSource(MessageSource.Trigger.valueOf(rs.getString("trigger_type")),
                rs.getString("agent_session_id"), rs.getString("run_id"), nullableLong(rs, "source_message_id"));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static LocalDateTime nullableTime(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toLocalDateTime();
    }

    private static <T> Optional<T> only(List<T> rows) {
        if (rows.size() > 1) throw new IllegalStateException("C2 expected one durable identity, found conflicting rows");
        return rows.stream().findFirst();
    }
}
