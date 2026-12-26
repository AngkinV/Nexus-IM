package com.nexus.chat.repository;

import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.MessageAuthorMetadata;
import com.nexus.chat.model.MessageSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/** Explicit M3 JDBC persistence; no Hibernate mapping or automatic DDL path. */
@Repository
@ConditionalOnProperty(prefix = "agent.chat-participant", name = "enabled", havingValue = "true")
public class JdbcMessageAuthorMetadataRepository {
    private final JdbcTemplate jdbc;

    public JdbcMessageAuthorMetadataRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public void insert(MessageAuthorMetadata metadata) {
        jdbc.update("INSERT INTO message_author_metadata " +
                        "(message_id, author_type, author_id, invoking_user_id, trigger_type, agent_session_id, run_id, source_message_id) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                metadata.messageId(), metadata.author().type().name(), metadata.author().id(),
                metadata.invokingUserId(), metadata.source().trigger().name(), metadata.source().agentSessionId(),
                metadata.source().runId(), metadata.source().sourceMessageId());
    }

    public Optional<MessageAuthorMetadata> findByMessageId(Long messageId) {
        return jdbc.query("SELECT message_id, author_type, author_id, invoking_user_id, trigger_type, " +
                        "agent_session_id, run_id, source_message_id FROM message_author_metadata WHERE message_id = ?",
                (rs, row) -> map(rs), messageId).stream().findFirst();
    }

    /** One query for a preview batch; an empty input never touches the M3 table. */
    public Map<Long, MessageAuthorMetadata> findByMessageIds(Collection<Long> messageIds) {
        List<Long> ids = messageIds == null ? List.of() : messageIds.stream()
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (ids.isEmpty()) return Map.of();

        String placeholders = ids.stream().map(ignored -> "?").collect(Collectors.joining(", "));
        List<MessageAuthorMetadata> rows = jdbc.query(
                "SELECT message_id, author_type, author_id, invoking_user_id, trigger_type, " +
                        "agent_session_id, run_id, source_message_id FROM message_author_metadata " +
                        "WHERE message_id IN (" + placeholders + ")",
                (rs, row) -> map(rs), ids.toArray());
        Map<Long, MessageAuthorMetadata> result = new LinkedHashMap<>();
        for (MessageAuthorMetadata row : rows) result.put(row.messageId(), row);
        return result;
    }

    private MessageAuthorMetadata map(ResultSet rs) throws SQLException {
        ActorRef author = new ActorRef(ActorRef.Type.valueOf(rs.getString("author_type")), rs.getString("author_id"));
        long sourceId = rs.getLong("source_message_id");
        Long nullableSource = rs.wasNull() ? null : sourceId;
        return new MessageAuthorMetadata(rs.getLong("message_id"), author, rs.getLong("invoking_user_id"),
                new MessageSource(MessageSource.Trigger.valueOf(rs.getString("trigger_type")),
                        rs.getString("agent_session_id"), rs.getString("run_id"), nullableSource));
    }
}
