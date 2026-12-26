package com.nexus.chat.service;

import com.nexus.chat.config.ChatParticipantSchema;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.AgentSessionActorBinding;
import com.nexus.chat.repository.JdbcAgentParticipantRepository;
import com.nexus.chat.security.CurrentUser;
import com.nexus.chat.service.agent.AgentProviderService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Explicit authenticated management, not an author claim or a message-write authorization. */
@Service
@ConditionalOnProperty(prefix = "agent.chat-participant", name = "enabled", havingValue = "true")
public class AgentSessionActorBindingService {
    private final ChatParticipantSchema schema;
    private final JdbcTemplate jdbc;
    private final JdbcAgentParticipantRepository actors;
    private final AgentProviderService providers;
    private final AgentScopeService scopes;
    private final TransactionTemplate transaction;
    private final Clock clock;

    @Autowired
    public AgentSessionActorBindingService(ChatParticipantSchema schema, JdbcTemplate jdbc,
            JdbcAgentParticipantRepository actors, AgentProviderService providers, AgentScopeService scopes,
            PlatformTransactionManager transactions) {
        this(schema, jdbc, actors, providers, scopes, transactions, Clock.systemUTC());
    }

    AgentSessionActorBindingService(ChatParticipantSchema schema, JdbcTemplate jdbc,
            JdbcAgentParticipantRepository actors, AgentProviderService providers, AgentScopeService scopes,
            PlatformTransactionManager transactions, Clock clock) {
        this.schema = Objects.requireNonNull(schema); this.jdbc = Objects.requireNonNull(jdbc);
        this.actors = Objects.requireNonNull(actors); this.providers = Objects.requireNonNull(providers);
        this.scopes = Objects.requireNonNull(scopes); this.clock = Objects.requireNonNull(clock);
        this.transaction = new TransactionTemplate(Objects.requireNonNull(transactions));
    }

    public Optional<AgentSessionActorBinding> get(String sessionId) {
        schema.requireEnabled();
        Long owner = CurrentUser.require();
        requireSessionId(sessionId);
        return Objects.requireNonNull(transaction.execute(status -> {
            Long target = lockOwnedSession(owner, sessionId);
            var binding = actors.lockStoredSessionActorBinding(sessionId, owner);
            requireMember(owner, target);
            return binding;
        }));
    }

    /** Usable generation binding is re-read separately; management GET may show an old relation for explicit repair. */
    public AgentSessionActorBinding requireCurrent(String sessionId) {
        schema.requireEnabled();
        Long owner = CurrentUser.require(); requireSessionId(sessionId);
        return Objects.requireNonNull(transaction.execute(status -> {
            Long target = lockOwnedSession(owner, sessionId);
            var binding = actors.findSessionActorBinding(sessionId, owner).orElseThrow(AgentSessionActorBindingService::denied);
            requireMember(owner, target);
            if (!target.equals(binding.targetChatId()) || actors.findActiveActor(binding.agentId()).isEmpty()
                    || !actors.isParticipant(target, binding.agentId())) throw denied();
            return binding;
        }));
    }

    public List<com.nexus.chat.model.AgentActor> availableActors(String sessionId) {
        schema.requireEnabled();
        Long owner = CurrentUser.require(); requireSessionId(sessionId);
        return Objects.requireNonNull(transaction.execute(status -> {
            Long target = lockOwnedSession(owner, sessionId);
            requireMember(owner, target);
            return actors.findActiveForChat(target);
        }));
    }

    /** The target is the current owned session's entry chat; model name is read from the owned channel. */
    public AgentSessionActorBinding bind(String sessionId, String selectedAgentId, Long selectedProviderId,
                                         Long expectedBindingVersion) {
        schema.requireEnabled(); // Before any new-table lookup, including manual feature-off calls.
        Long owner = CurrentUser.require();
        requireSessionId(sessionId);
        ActorRef.agent(selectedAgentId);
        if (selectedProviderId == null || selectedProviderId < 1 || expectedBindingVersion == null
                || expectedBindingVersion < 0 || expectedBindingVersion == Long.MAX_VALUE) throw denied();
        return Objects.requireNonNull(transaction.execute(status -> {
            // Session row serializes creation/rebinding with the draft/confirmation resolver.
            Long target = lockOwnedSession(owner, sessionId);
            AgentSessionActorBinding previous = actors.lockStoredSessionActorBinding(sessionId, owner).orElse(null);
            long version = previous == null ? 0 : previous.bindingVersion();
            if (version != expectedBindingVersion) throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.CONFLICT, "Agent author binding version conflict");
            List<String> models = jdbc.query("SELECT default_model FROM model_credentials WHERE id = ? "
                            + "AND user_id = ? AND purpose = 'chat' FOR UPDATE",
                    (rs, row) -> rs.getString(1), selectedProviderId, owner);
            if (models.size() != 1 || models.get(0) == null || models.get(0).isBlank()) throw denied();
            var provider = providers.resolveForRequest(owner, selectedProviderId).orElseThrow(AgentSessionActorBindingService::denied);
            if (!selectedProviderId.equals(provider.id()) || !models.get(0).equals(provider.defaultModel())) throw denied();
            List<String> catalog = jdbc.query("SELECT id FROM agent_actors WHERE id = ? AND active = TRUE FOR UPDATE",
                    (rs, row) -> rs.getString(1), selectedAgentId);
            if (catalog.size() != 1 || !selectedAgentId.equals(catalog.get(0))) throw denied();
            List<String> participants = jdbc.query("SELECT agent_id FROM chat_agent_participants "
                            + "WHERE chat_id = ? AND agent_id = ? FOR UPDATE",
                    (rs, row) -> rs.getString(1), target, selectedAgentId);
            if (participants.size() != 1 || !selectedAgentId.equals(participants.get(0))) throw denied();
            requireMember(owner, target);
            scopes.get(owner, sessionId); // Existing owned Scope only; never create an implicit selection/grant.
            LocalDateTime at = LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
            if (previous != null && !at.isAfter(previous.createdAt())) at = previous.createdAt().plusNanos(1_000);
            AgentSessionActorBinding next = new AgentSessionActorBinding(sessionId, owner, target, selectedAgentId,
                    selectedProviderId, models.get(0), version + 1, at);
            actors.storeSessionActorBinding(next, version);
            if (previous != null) {
                // Keep the user's selection, but invalidate old run receipts and every unconsumed write grant.
                scopes.invalidate(owner, sessionId, false);
                scopes.revokeSession(owner, sessionId);
                jdbc.update("UPDATE message_write_authorizations SET state = 'REVOKED' WHERE invoking_user_id = ? "
                                + "AND agent_session_id = ? AND state = 'DRAFT' AND consumed_client_msg_id IS NULL "
                                + "AND consumed_message_id IS NULL AND consumed_at IS NULL", owner, sessionId);
            }
            return next; // No model HTTP, message insert, clock advance, unread or publication.
        }));
    }

    private Long lockOwnedSession(Long owner, String sessionId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !(TransactionSynchronizationManager.getResource(jdbc.getDataSource())
                instanceof org.springframework.jdbc.datasource.ConnectionHolder)) {
            throw new IllegalStateException("Author binding requires the same writable JDBC transaction");
        }
        List<Long> targets = jdbc.query("SELECT bound_chat_id FROM agent_session WHERE session_id = ? AND user_id = ? FOR UPDATE",
                (rs, row) -> { long value = rs.getLong(1); return rs.wasNull() ? null : value; }, sessionId, owner);
        if (targets.size() != 1 || targets.get(0) == null || targets.get(0) < 1) throw denied();
        return targets.get(0);
    }

    private void requireMember(Long owner, Long target) {
        List<Long> members = jdbc.query("SELECT user_id FROM chat_members WHERE chat_id = ? AND user_id = ? FOR UPDATE",
                (rs, row) -> rs.getLong(1), target, owner);
        if (members.size() != 1 || !owner.equals(members.get(0))) throw denied();
    }

    private static void requireSessionId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}")) throw denied();
    }
    private static BusinessException denied() { return new BusinessException("error.message.agent.binding.invalid"); }
}
