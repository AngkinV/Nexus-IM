package com.nexus.chat.repository;

import com.nexus.chat.model.AgentActor;
import com.nexus.chat.model.AgentSessionActorBinding;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/** JDBC-only system actor catalog and explicit chat participant relation. */
@Repository
@ConditionalOnProperty(prefix = "agent.chat-participant", name = "enabled", havingValue = "true")
public class JdbcAgentParticipantRepository {
    private final JdbcTemplate jdbc;

    public JdbcAgentParticipantRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** Explicit relation only. Missing/foreign session or model is never replaced by a default actor. */
    public Optional<AgentSessionActorBinding> findSessionActorBinding(String sessionId, Long ownerUserId) {
        return sessionActorBinding(sessionId, ownerUserId, false);
    }

    /** Issuance locks the same durable relation, session and owned channel until its short transaction ends. */
    public Optional<AgentSessionActorBinding> lockSessionActorBinding(String sessionId, Long ownerUserId) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !(org.springframework.transaction.support.TransactionSynchronizationManager.getResource(jdbc.getDataSource())
                instanceof org.springframework.jdbc.datasource.ConnectionHolder)) {
            throw new IllegalStateException("Trusted draft issuance requires the same writable JDBC transaction");
        }
        return sessionActorBinding(sessionId, ownerUserId, true);
    }

    private Optional<AgentSessionActorBinding> sessionActorBinding(String sessionId, Long ownerUserId, boolean lock) {
        if (sessionId == null || !sessionId.matches("[A-Za-z0-9_-]{1,64}") || ownerUserId == null || ownerUserId < 1) {
            throw new IllegalArgumentException("Owned canonical session required");
        }
        List<AgentSessionActorBinding> rows = jdbc.query("SELECT b.session_id, b.owner_user_id, b.target_chat_id, "
                        + "b.agent_id, b.provider_id, b.model_name, b.binding_version, b.created_at, m.default_model AS channel_model_name "
                        + "FROM agent_session_actor_bindings b JOIN agent_session s ON s.session_id = b.session_id "
                        + "AND s.user_id = b.owner_user_id AND s.bound_chat_id = b.target_chat_id "
                        + "JOIN model_credentials m ON m.id = b.provider_id AND m.user_id = b.owner_user_id AND m.purpose = 'chat' "
                        + "WHERE b.session_id = ? AND b.owner_user_id = ?" + (lock ? " FOR UPDATE" : ""),
                (rs, row) -> {
                    String model = rs.getString("model_name");
                    if (!java.util.Objects.equals(model, rs.getString("channel_model_name"))) {
                        throw new IllegalStateException("Bound model changed; no inferred channel/model replacement");
                    }
                    return new AgentSessionActorBinding(rs.getString("session_id"), rs.getLong("owner_user_id"),
                            rs.getLong("target_chat_id"), rs.getString("agent_id"), rs.getLong("provider_id"),
                            model, rs.getLong("binding_version"), rs.getTimestamp("created_at").toLocalDateTime());
                }, sessionId, ownerUserId);
        if (rows.size() > 1) throw new IllegalStateException("Conflicting durable session/actor/model bindings");
        return rows.stream().findFirst();
    }

    /** Raw stored relation for an explicit rebind, even when the old channel/model is no longer usable. */
    public Optional<AgentSessionActorBinding> lockStoredSessionActorBinding(String sessionId, Long ownerUserId) {
        requireBindingTransaction();
        List<AgentSessionActorBinding> rows = jdbc.query("SELECT session_id, owner_user_id, target_chat_id, agent_id, "
                        + "provider_id, model_name, binding_version, created_at FROM agent_session_actor_bindings "
                        + "WHERE session_id = ? AND owner_user_id = ? FOR UPDATE",
                (rs, row) -> new AgentSessionActorBinding(rs.getString("session_id"), rs.getLong("owner_user_id"),
                        rs.getLong("target_chat_id"), rs.getString("agent_id"), rs.getLong("provider_id"),
                        rs.getString("model_name"), rs.getLong("binding_version"),
                        rs.getTimestamp("created_at").toLocalDateTime()), sessionId, ownerUserId);
        if (rows.size() > 1) throw new IllegalStateException("Conflicting durable session/actor/model bindings");
        return rows.stream().findFirst();
    }

    /** The caller has locked the owned session; version zero is only the first explicit binding. */
    public void storeSessionActorBinding(AgentSessionActorBinding binding, long expectedVersion) {
        requireBindingTransaction();
        if (expectedVersion < 0 || expectedVersion == Long.MAX_VALUE
                || binding.bindingVersion() != expectedVersion + 1) {
            throw new IllegalArgumentException("Monotonic explicit binding version required");
        }
        int changed;
        if (expectedVersion == 0) {
            changed = jdbc.update("INSERT INTO agent_session_actor_bindings "
                            + "(session_id, owner_user_id, target_chat_id, agent_id, provider_id, model_name, binding_version, created_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", binding.sessionId(), binding.ownerUserId(),
                    binding.targetChatId(), binding.agentId(), binding.providerId(), binding.modelName(),
                    binding.bindingVersion(), java.sql.Timestamp.valueOf(binding.createdAt()));
        } else {
            changed = jdbc.update("UPDATE agent_session_actor_bindings SET target_chat_id = ?, agent_id = ?, "
                            + "provider_id = ?, model_name = ?, binding_version = ?, created_at = ? "
                            + "WHERE session_id = ? AND owner_user_id = ? AND binding_version = ?",
                    binding.targetChatId(), binding.agentId(), binding.providerId(), binding.modelName(),
                    binding.bindingVersion(), java.sql.Timestamp.valueOf(binding.createdAt()),
                    binding.sessionId(), binding.ownerUserId(), expectedVersion);
        }
        if (changed != 1) throw new IllegalStateException("Explicit session/actor/model binding CAS failed");
    }

    private void requireBindingTransaction() {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !(org.springframework.transaction.support.TransactionSynchronizationManager.getResource(jdbc.getDataSource())
                instanceof org.springframework.jdbc.datasource.ConnectionHolder)) {
            throw new IllegalStateException("Session/actor/model binding requires the same writable JDBC transaction");
        }
    }

    public Optional<AgentActor> findActor(String agentId) {
        return jdbc.query("SELECT id, display_name, avatar_url FROM agent_actors WHERE id = ? AND active = TRUE",
                (rs, row) -> actor(rs), agentId).stream().findFirst();
    }

    public Optional<AgentActor> findActiveActor(String agentId) {
        return findActor(agentId);
    }

    public List<AgentActor> findActiveForChat(Long chatId) {
        return jdbc.query("SELECT a.id, a.display_name, a.avatar_url FROM agent_actors a " +
                        "JOIN chat_agent_participants p ON p.agent_id = a.id " +
                        "WHERE p.chat_id = ? AND a.active = TRUE ORDER BY a.id",
                (rs, row) -> actor(rs), chatId);
    }

    /** Batch actor lookup constrained by each message's target chat; no per-message query. */
    public Map<ParticipantKey, AgentActor> findActiveForChatsAndAgents(Collection<Long> chatIds,
                                                                        Collection<String> agentIds) {
        List<Long> chats = chatIds == null ? List.of() : chatIds.stream()
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        List<String> agents = agentIds == null ? List.of() : agentIds.stream()
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (chats.isEmpty() || agents.isEmpty()) return Map.of();

        String chatPlaceholders = chats.stream().map(ignored -> "?").collect(Collectors.joining(", "));
        String agentPlaceholders = agents.stream().map(ignored -> "?").collect(Collectors.joining(", "));
        List<Object> parameters = new ArrayList<>(chats);
        parameters.addAll(agents);
        List<ParticipantRow> rows = jdbc.query(
                "SELECT p.chat_id, a.id, a.display_name, a.avatar_url FROM agent_actors a " +
                        "JOIN chat_agent_participants p ON p.agent_id = a.id " +
                        "WHERE p.chat_id IN (" + chatPlaceholders + ") " +
                        "AND a.id IN (" + agentPlaceholders + ") AND a.active = TRUE",
                (rs, row) -> new ParticipantRow(rs.getLong("chat_id"), actor(rs)),
                parameters.toArray());
        Map<ParticipantKey, AgentActor> result = new LinkedHashMap<>();
        for (ParticipantRow row : rows) result.put(new ParticipantKey(row.chatId(), row.actor().id()), row.actor());
        return result;
    }

    public record ParticipantKey(Long chatId, String agentId) {}

    private record ParticipantRow(Long chatId, AgentActor actor) {}

    public boolean isParticipant(Long chatId, String agentId) {
        Integer found = jdbc.queryForObject("SELECT COUNT(*) FROM chat_agent_participants " +
                "WHERE chat_id = ? AND agent_id = ?", Integer.class, chatId, agentId);
        return found != null && found == 1;
    }

    /** Called only by an authenticated Java participant-management flow; no client API in stage B. */
    public void addParticipant(Long chatId, String agentId) {
        jdbc.update("INSERT INTO chat_agent_participants (chat_id, agent_id) VALUES (?, ?)", chatId, agentId);
    }

    /** Called only by an authenticated Java participant-management flow; no client API in stage B. */
    public void removeParticipant(Long chatId, String agentId) {
        jdbc.update("DELETE FROM chat_agent_participants WHERE chat_id = ? AND agent_id = ?", chatId, agentId);
    }

    private AgentActor actor(ResultSet rs) throws SQLException {
        return new AgentActor(rs.getString("id"), rs.getString("display_name"), rs.getString("avatar_url"));
    }
}
