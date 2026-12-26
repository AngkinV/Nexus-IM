package com.nexus.chat.service;

import com.nexus.chat.config.ChatParticipantSchema;
import com.nexus.chat.dto.agent.AgentMessageDtos;
import com.nexus.chat.repository.JdbcAgentParticipantRepository;
import com.nexus.chat.service.agent.AgentProviderService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** SOURCE ONLY / NOT RUN. Synthetic H2 domain fixture, not MySQL DDL or real account/model validation. */
class AgentSessionActorBindingServiceTest {
    @BeforeEach void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(7L, "synthetic", List.of()));
    }
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test void onlyExplicitCatalogAndOwnedChannelBindTheCurrentSessionTarget() {
        Fixture f = new Fixture();
        var binding = f.service.bind("as_owned", "research-bot", 42L, 0L);
        assertEquals(7L, binding.ownerUserId());
        assertEquals(10L, binding.targetChatId());
        assertEquals("research-bot", binding.agentId());
        assertEquals("real-configured-name", binding.modelName());
        assertEquals(42L, binding.providerId());
        assertEquals(1L, binding.bindingVersion());
        assertEquals(binding, f.service.get("as_owned").orElseThrow());
        verify(f.scopes, never()).invalidate(anyLong(), anyString(), anyBoolean());
        assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM message_write_authorizations", Integer.class));
    }

    @Test void explicitRebindingAdvancesVersionAndRevokesOnlyUnconsumedGrants() {
        Fixture f = new Fixture();
        var first = f.service.bind("as_owned", "research-bot", 42L, 0L);
        f.jdbc.update("INSERT INTO message_write_authorizations VALUES (7, 'as_owned', 'DRAFT', NULL, NULL, NULL)");
        f.jdbc.update("INSERT INTO message_write_authorizations VALUES (7, 'as_owned', 'CONSUMED', 'original', 99, CURRENT_TIMESTAMP)");
        f.jdbc.update("UPDATE model_credentials SET default_model='changed-after-binding' WHERE id=42");
        var second = f.service.bind("as_owned", "research-bot", 43L, 1L);
        assertEquals(2L, second.bindingVersion());
        assertEquals(43L, second.providerId());
        assertTrue(second.createdAt().isAfter(first.createdAt())); // Fixed clock cannot recreate an old version/time.
        verify(f.scopes).invalidate(7L, "as_owned", false);
        verify(f.scopes).revokeSession(7L, "as_owned");
        assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM message_write_authorizations WHERE state='REVOKED'", Integer.class));
        assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM message_write_authorizations WHERE state='CONSUMED' AND consumed_message_id=99", Integer.class));
        assertThrows(RuntimeException.class, () -> f.service.bind("as_owned", "research-bot", 43L, 1L));
        assertEquals(second, f.service.get("as_owned").orElseThrow());
    }

    @Test void missingForeignInactiveParticipantAndModelNeverInferAnAuthor() {
        for (String mutation : List.of(
                "UPDATE agent_session SET user_id=8", "UPDATE agent_session SET bound_chat_id=NULL",
                "DELETE FROM chat_members", "DELETE FROM chat_agent_participants", "UPDATE agent_actors SET active=FALSE",
                "UPDATE model_credentials SET user_id=8 WHERE id=42", "UPDATE model_credentials SET purpose='embedding' WHERE id=42",
                "UPDATE model_credentials SET default_model='' WHERE id=42")) {
            Fixture f = new Fixture(); f.jdbc.update(mutation);
            assertThrows(RuntimeException.class, () -> f.service.bind("as_owned", "research-bot", 42L, 0L), mutation);
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_session_actor_bindings", Integer.class));
        }
        Fixture f = new Fixture();
        assertThrows(RuntimeException.class, () -> f.service.bind("as_owned", "missing-agent", 42L, 0L));
        assertThrows(RuntimeException.class, () -> f.service.bind("as_owned", "research-bot", null, 0L));
        assertThrows(RuntimeException.class, () -> f.service.bind("as_owned", "research-bot", 42L, null));
        assertThrows(RuntimeException.class, () -> f.service.bind("as_owned", "research-bot", 42L, 1L));
        assertThrows(RuntimeException.class, () -> f.service.bind("as_owned", "research-bot", 42L, Long.MAX_VALUE));
    }

    @Test void scopeFailureRollsBackBindingAndNoOldGrantIsConsumedOrReissued() {
        Fixture f = new Fixture();
        var original = f.service.bind("as_owned", "research-bot", 42L, 0L);
        f.jdbc.update("INSERT INTO message_write_authorizations VALUES (7, 'as_owned', 'DRAFT', NULL, NULL, NULL)");
        doThrow(new IllegalStateException("synthetic revoke failure")).when(f.scopes).revokeSession(7L, "as_owned");
        assertThrows(RuntimeException.class, () -> f.service.bind("as_owned", "research-bot", 43L, 1L));
        assertEquals(original, f.service.get("as_owned").orElseThrow());
        assertEquals("DRAFT", f.jdbc.queryForObject("SELECT state FROM message_write_authorizations", String.class));
    }

    @Test void featureOffAndClosedBodyRejectBeforeRepositoryOrProviderUse() {
        Fixture f = new Fixture();
        doThrow(new IllegalStateException("disabled")).when(f.schema).requireEnabled();
        assertThrows(RuntimeException.class, () -> f.service.get("as_owned"));
        assertThrows(RuntimeException.class, () -> f.service.bind("as_owned", "research-bot", 42L, 0L));
        verifyNoInteractions(f.models, f.scopes);
        assertThrows(RuntimeException.class, () -> f.actors.lockStoredSessionActorBinding("as_owned", 7L));
        var valid = Map.<String, Object>of("agentId", "research-bot", "providerId", 42, "expectedBindingVersion", 0);
        assertEquals(42L, AgentMessageDtos.BindingSelection.read(valid).providerId());
        var forged = new java.util.LinkedHashMap<>(valid); forged.put("targetChatId", 11L);
        assertThrows(IllegalArgumentException.class, () -> AgentMessageDtos.BindingSelection.read(forged));
        var fractional = new java.util.LinkedHashMap<>(valid); fractional.put("providerId", 42.0);
        assertThrows(IllegalArgumentException.class, () -> AgentMessageDtos.BindingSelection.read(fractional));
    }

    private static final class Fixture {
        final JdbcTemplate jdbc;
        final ChatParticipantSchema schema = mock(ChatParticipantSchema.class);
        final AgentProviderService models = mock(AgentProviderService.class);
        final AgentScopeService scopes = mock(AgentScopeService.class);
        final JdbcAgentParticipantRepository actors;
        final AgentSessionActorBindingService service;
        Fixture() {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:binding_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            jdbc = new JdbcTemplate(ds);
            jdbc.execute("CREATE TABLE agent_session(session_id VARCHAR(64) PRIMARY KEY, user_id BIGINT, bound_chat_id BIGINT)");
            jdbc.execute("CREATE TABLE model_credentials(id BIGINT PRIMARY KEY, user_id BIGINT, purpose VARCHAR(30), default_model VARCHAR(120))");
            jdbc.execute("CREATE TABLE agent_actors(id VARCHAR(64) PRIMARY KEY, active BOOLEAN, display_name VARCHAR(120), avatar_url VARCHAR(512))");
            jdbc.execute("CREATE TABLE chat_agent_participants(chat_id BIGINT, agent_id VARCHAR(64), PRIMARY KEY(chat_id, agent_id))");
            jdbc.execute("CREATE TABLE chat_members(chat_id BIGINT, user_id BIGINT, PRIMARY KEY(chat_id,user_id))");
            jdbc.execute("CREATE TABLE agent_session_actor_bindings(session_id VARCHAR(64) PRIMARY KEY, owner_user_id BIGINT, target_chat_id BIGINT, "
                    + "agent_id VARCHAR(64), provider_id BIGINT, model_name VARCHAR(120), binding_version BIGINT, created_at TIMESTAMP(6))");
            jdbc.execute("CREATE TABLE message_write_authorizations(invoking_user_id BIGINT, agent_session_id VARCHAR(64), state VARCHAR(20), "
                    + "consumed_client_msg_id VARCHAR(128), consumed_message_id BIGINT, consumed_at TIMESTAMP(6))");
            jdbc.update("INSERT INTO agent_session VALUES('as_owned',7,10)");
            jdbc.update("INSERT INTO model_credentials VALUES(42,7,'chat','real-configured-name'),(43,7,'chat','second-configured-name')");
            jdbc.update("INSERT INTO agent_actors VALUES('research-bot',TRUE,'Synthetic assistant',NULL)");
            jdbc.update("INSERT INTO chat_agent_participants VALUES(10,'research-bot')");
            jdbc.update("INSERT INTO chat_members VALUES(10,7)");
            when(models.resolveForRequest(7L,42L)).thenReturn(Optional.of(new AgentProviderService.ResolvedProvider(
                    42L,"openai","synthetic",null,"real-configured-name","synthetic")));
            when(models.resolveForRequest(7L,43L)).thenReturn(Optional.of(new AgentProviderService.ResolvedProvider(
                    43L,"openai","synthetic",null,"second-configured-name","synthetic")));
            actors = new JdbcAgentParticipantRepository(jdbc);
            service = new AgentSessionActorBindingService(schema,jdbc,actors,models,scopes,
                    new DataSourceTransactionManager(ds),Clock.fixed(Instant.parse("2026-12-19T00:00:00Z"), ZoneOffset.UTC));
        }
    }
}
