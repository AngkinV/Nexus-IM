package com.nexus.chat.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.config.ChatParticipantSchema;
import com.nexus.chat.dto.agent.AgentEnums;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.AgentSessionActorBinding;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageWriteAuthorization;
import com.nexus.chat.model.agent.AgentRunRecord;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.JdbcAgentParticipantRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.repository.MessageWriteAuthorizationRepository;
import com.nexus.chat.repository.agent.AgentRunRecordRepository;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.service.agent.AgentProviderService;
import com.nexus.chat.service.agent.AgentRunService;
import com.nexus.chat.service.agent.AgentSessionService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** SOURCE ONLY / NOT RUN. Real run producer/resolver/issuer/JDBC, synthetic H2 rows + Mock scope/model/session boundaries.
 * Synthetic recorded model events are NOT a real model call, MySQL migration, service boot or publication test. */
class AgentMessageDraftServiceTest {
    private static final String SESSION = "as_trusted";
    private static final String RUN = "run_trusted_001";
    private static final String ACTOR = "research-bot";
    private static final String OUTPUT = "Synthetic generated server reply";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-18T12:00:00Z"), ZoneOffset.UTC);

    @BeforeEach void principal() { authenticate(7L); }
    @AfterEach void clearPrincipal() { SecurityContextHolder.clearContext(); }
    private static void authenticate(Long id) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(id, "synthetic", List.of()));
    }

    @Test
    void actualOwnedProducerOutputBecomesOneStableCanonicalAuthorizationNotAMessage() throws Exception {
        try (Fixture f = new Fixture()) {
            f.complete(RUN, 101L, 102L);
            ObjectNode before = f.payload(RUN);
            assertEquals(ACTOR, before.path("m3ReplyContext").path("actorId").asText());
            assertEquals(42L, before.path("m3ReplyContext").path("providerId").asLong());
            assertEquals(11L, before.path("m3ReplyContext").path("sourceRevision").asLong());
            assertFalse(before.has("m3WriteAuthorizationId"));
            var first = f.resolver.resolveGenerated(SESSION, RUN);
            assertEquals(ActorRef.agent(ACTOR), first.draft().actor());
            assertEquals(7L, first.draft().invokingUserId());
            assertEquals(10L, first.draft().targetChatId());
            assertEquals(MessageWriteAuthorization.Action.AGENT_REPLY_PUBLISH, first.draft().action());
            assertEquals(OUTPUT, first.draft().content());
            assertNotEquals(before.path("input").asText(), first.draft().content());
            assertEquals(SESSION, first.draft().source().agentSessionId());
            assertEquals(RUN, first.draft().source().runId());
            assertEquals(101L, first.draft().source().sourceMessageId());
            assertEquals(102L, first.draft().replyToMessageId());
            assertEquals(first.draft().payloadHash(), first.payloadHash());
            assertEquals(LocalDateTime.ofInstant(CLOCK.instant(), ZoneOffset.UTC).plusMinutes(5), first.expiresAt());
            assertEquals(first.authorizationId().toString(), f.payload(RUN).path("m3WriteAuthorizationId").asText());
            assertEquals(first, f.resolver.resolveGenerated(SESSION, RUN));
            assertEquals(1, f.grantCount());
            assertEquals("DRAFT", f.jdbc.queryForObject("SELECT state FROM message_write_authorizations", String.class));
            assertEquals(3, f.jdbc.queryForObject("SELECT COUNT(*) FROM messages", Integer.class));
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM message_write_authorizations WHERE consumed_message_id IS NOT NULL", Integer.class));
        }
    }

    @Test
    void currentSessionRunOwnerScopeActorModelAndParticipantAreRecheckedBeforeIssuance() throws Exception {
        for (Consumer<Fixture> mutation : List.<Consumer<Fixture>>of(
                f -> f.jdbc.update("UPDATE agent_session SET user_id=8 WHERE session_id=?", SESSION),
                f -> f.jdbc.update("UPDATE agent_run SET user_id=8 WHERE run_id=?", RUN),
                f -> f.scopeLive = false,
                f -> f.jdbc.update("UPDATE agent_actors SET active=FALSE WHERE id=?", ACTOR),
                f -> f.jdbc.update("DELETE FROM chat_agent_participants WHERE chat_id=10 AND agent_id=?", ACTOR),
                f -> f.jdbc.update("UPDATE agent_session_actor_bindings SET provider_id=43 WHERE session_id=?", SESSION),
                f -> f.jdbc.update("UPDATE agent_session_actor_bindings SET binding_version=2 WHERE session_id=?", SESSION),
                f -> f.jdbc.update("UPDATE model_credentials SET default_model='changed-model' WHERE id=42"),
                f -> f.jdbc.update("UPDATE agent_session SET bound_chat_id=11 WHERE session_id=?", SESSION),
                f -> when(f.models.resolveForRequest(7L, 42L)).thenReturn(Optional.of(new AgentProviderService.ResolvedProvider(
                        42L, "openai", "synthetic", "http://synthetic.invalid", "changed-model", "synthetic-key"))))) {
            try (Fixture f = new Fixture()) {
                f.complete(RUN, 101L, 102L); mutation.accept(f);
                assertThrows(RuntimeException.class, () -> f.resolver.resolveGenerated(SESSION, RUN));
                assertEquals(0, f.grantCount());
                assertFalse(f.payload(RUN).has("m3WriteAuthorizationId"));
            }
        }
        try (Fixture f = new Fixture()) {
            f.complete(RUN, null, null); authenticate(8L);
            assertThrows(RuntimeException.class, () -> f.resolver.resolveGenerated(SESSION, RUN));
            assertEquals(0, f.grantCount());
            authenticate(7L);
        }
    }

    @Test
    void nullEmptyUnknownModelFailedSourceAndNonSuccessfulTerminalNeverProduceAGrant() throws Exception {
        for (Consumer<ObjectNode> mutation : List.<Consumer<ObjectNode>>of(
                p -> p.putNull("answer"), p -> p.put("answer", " "), p -> p.put("answer", "<b></b>"),
                p -> p.put("finishReason", "timeout"), p -> p.put("status", "partial"), p -> p.remove("m3ReplyContext"),
                p -> p.putArray("toolCalls"),
                p -> {
                    var call = p.putArray("toolCalls").addObject();
                    call.put("toolName", "get_message_by_id").put("status", "success").putNull("result");
                    call.putObject("args").put("message_id", 101L);
                },
                p -> p.put("provider", "unverified-adapter"), p -> p.put("model", "unverified-model"),
                p -> p.putObject("error").put("code", "SOURCE_FAILED"),
                p -> p.putArray("diagnostics").addObject().put("scope", "tool").put("code", "SCOPE_DENIED"),
                p -> p.putArray("toolCalls").addObject().put("toolName", "get_message_by_id").put("status", "failed"))) {
            try (Fixture f = new Fixture()) {
                f.complete(RUN, 101L, null);
                ObjectNode payload = f.payload(RUN); mutation.accept(payload); f.savePayload(RUN, payload);
                assertThrows(RuntimeException.class, () -> f.resolver.resolveGenerated(SESSION, RUN));
                assertEquals(0, f.grantCount());
                assertFalse(f.payload(RUN).has("m3WriteAuthorizationId"));
            }
        }
        try (Fixture f = new Fixture()) {
            f.complete(RUN, null, null);
            f.jdbc.update("UPDATE agent_run SET status='running',finished_at=NULL WHERE run_id=?", RUN);
            assertThrows(RuntimeException.class, () -> f.resolver.resolveGenerated(SESSION, RUN));
            assertEquals(0, f.grantCount());
        }
    }

    @Test
    void legacyUserOutputCannotAcquireAnActorFromALaterBindingOrClientShapedMetadata() throws Exception {
        try (Fixture f = new Fixture()) {
            f.jdbc.update("DELETE FROM agent_session_actor_bindings WHERE session_id=?", SESSION);
            f.completeLegacy(RUN);
            assertEquals(OUTPUT, f.payload(RUN).path("answer").asText());
            assertFalse(f.payload(RUN).has("m3ReplyContext"));
            f.insertBinding(); // Explicitly attaching an actor later cannot reinterpret the old USER run.
            assertThrows(RuntimeException.class, () -> f.resolver.resolveGenerated(SESSION, RUN));
            assertEquals(0, f.grantCount());
        }
        try (Fixture f = new Fixture()) {
            f.complete(RUN, null, null);
            ObjectNode p = f.payload(RUN);
            ((ObjectNode) p.get("m3ReplyContext")).put("actorType", "USER").put("actorId", "7");
            p.put("confirmed", true).put("writeAuthorization", "client-string"); f.savePayload(RUN, p);
            assertThrows(RuntimeException.class, () -> f.resolver.resolveGenerated(SESSION, RUN));
            assertEquals(0, f.grantCount());
        }
    }

    @Test
    void changedCanonicalPayloadOrReferencesNeverRenewOrRebindTheStoredAuthorization() throws Exception {
        try (Fixture f = new Fixture()) {
            f.complete(RUN, 101L, 102L);
            var first = f.resolver.resolveGenerated(SESSION, RUN);
            ObjectNode p = f.payload(RUN); p.put("answer", "changed after server issuance"); f.savePayload(RUN, p);
            assertThrows(RuntimeException.class, () -> f.resolver.resolveGenerated(SESSION, RUN));
            assertEquals(1, f.grantCount());
            assertEquals(first.payloadHash(), f.jdbc.queryForObject("SELECT payload_hash FROM message_write_authorizations", String.class));
        }
        try (Fixture f = new Fixture()) {
            f.complete(RUN, 101L, 102L);
            f.jdbc.update("UPDATE messages SET revision=20 WHERE id=101");
            assertThrows(RuntimeException.class, () -> f.resolver.resolveGenerated(SESSION, RUN));
            assertEquals(0, f.grantCount());
        }
        try (Fixture f = new Fixture()) {
            f.complete(RUN, 101L, null);
            ObjectNode p = f.payload(RUN); ((ObjectNode) p.get("m3ReplyContext")).put("sourceMessageId", 103L).put("sourceRevision", 13L);
            f.savePayload(RUN, p);
            assertThrows(RuntimeException.class, () -> f.resolver.resolveGenerated(SESSION, RUN));
            assertEquals(0, f.grantCount());
        }
    }

    @Test
    void producerChecksReadScopeReferencesModelAndParticipantBeforePersistingDraftContext() throws Exception {
        try (Fixture f = new Fixture()) {
            var request = f.request(RUN);
            assertThrows(RuntimeException.class, () -> f.producer.beginReplyWriter(7L, SESSION, RUN, request, 103L, null));
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertEquals(0, f.grantCount());
        }
        try (Fixture f = new Fixture()) {
            var request = f.request(RUN); request.setProviderId(43L);
            assertThrows(RuntimeException.class, () -> f.producer.beginReplyWriter(7L, SESSION, RUN, request, null, null));
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        }
        try (Fixture f = new Fixture()) {
            var request = f.request(RUN); f.scopeLive = false;
            assertThrows(RuntimeException.class, () -> f.producer.beginReplyWriter(7L, SESSION, RUN, request, null, null));
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        }
        try (Fixture f = new Fixture()) {
            f.jdbc.update("DELETE FROM chat_agent_participants WHERE chat_id=10 AND agent_id=?", ACTOR);
            var request = f.request(RUN);
            assertThrows(RuntimeException.class, () -> f.producer.beginReplyWriter(7L, SESSION, RUN, request, null, null));
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        }
        try (Fixture f = new Fixture()) {
            var request = f.request(RUN);
            var original = request.getAuthorizedScope();
            var range = new ScopeDtos.TimeRange(Instant.parse("2026-12-18T03:00:00Z"),
                    Instant.parse("2026-12-18T04:00:00Z"), "Asia/Shanghai");
            var narrowed = new ScopeDtos.AuthorizedScope(1, original.grantId(), 7L, SESSION, RUN, 1, 1, 1,
                    List.of(10L), List.of(), range, AgentScopeService.key(7L, SESSION, 1, List.of(10L), List.of(), range));
            f.receipts.put(RUN, narrowed); request.setAuthorizedScope(narrowed);
            assertThrows(RuntimeException.class, () -> f.producer.beginReplyWriter(7L, SESSION, RUN, request, 101L, null));
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertEquals(0, f.grantCount());
        }
    }

    @Test
    void issuanceAndRunUuidLinkRollbackTogetherAndRevokedOrExpiredDraftsAreNotReissued() throws Exception {
        try (Fixture f = new Fixture()) {
            f.complete(RUN, null, null);
            f.jdbc.execute("ALTER TABLE agent_run ADD CONSTRAINT reject_grant_link CHECK (payload_json NOT LIKE '%m3WriteAuthorizationId%')");
            assertThrows(RuntimeException.class, () -> f.resolver.resolveGenerated(SESSION, RUN));
            assertEquals(0, f.grantCount());
            assertFalse(f.payload(RUN).has("m3WriteAuthorizationId"));
        }
        for (String change : List.of("state='REVOKED'", "created_at=TIMESTAMP '2026-12-18 11:50:00',expires_at=TIMESTAMP '2026-12-18 11:59:59'")) {
            try (Fixture f = new Fixture()) {
                f.complete(RUN, null, null); f.resolver.resolveGenerated(SESSION, RUN);
                f.jdbc.update("UPDATE message_write_authorizations SET " + change);
                assertThrows(RuntimeException.class, () -> f.resolver.resolveGenerated(SESSION, RUN));
                assertEquals(1, f.grantCount());
            }
        }
    }

    @Test
    void disabledResolverHasNoNewTableInteractionsAndBindingEntityDoesNotInferDefaults() {
        ChatParticipantSchema schema = mock(ChatParticipantSchema.class);
        doThrow(new BusinessException("disabled")).when(schema).requireEnabled();
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        JdbcAgentParticipantRepository actors = mock(JdbcAgentParticipantRepository.class);
        MessageWriteAuthorizationService issuer = mock(MessageWriteAuthorizationService.class);
        MessageWriteAuthorizationRepository grants = mock(MessageWriteAuthorizationRepository.class);
        AgentSessionService sessions = mock(AgentSessionService.class); AgentScopeService scopes = mock(AgentScopeService.class);
        AgentProviderService models = mock(AgentProviderService.class); MessageRepository messages = mock(MessageRepository.class);
        var resolver = new AgentMessageDraftService(schema, jdbc, actors, issuer, grants, sessions, scopes, models,
                messages, new ObjectMapper(), mock(org.springframework.transaction.PlatformTransactionManager.class), CLOCK);
        assertThrows(BusinessException.class, () -> resolver.resolveGenerated(SESSION, RUN));
        verifyNoInteractions(jdbc, actors, issuer, grants, sessions, scopes, models, messages);
        assertThrows(IllegalArgumentException.class, () -> new AgentSessionActorBinding(SESSION, 7L, 10L, ACTOR, null,
                "model-A", 1, LocalDateTime.of(2026, 12, 18, 10, 0)));
        assertThrows(IllegalArgumentException.class, () -> new AgentSessionActorBinding(SESSION, 7L, 10L, ACTOR, 42L,
                " ", 1, LocalDateTime.of(2026, 12, 18, 10, 0)));
    }

    @Test
    void realUppercaseStatusStructuredReplyAndMinimalReadReceiptStayStrict() throws Exception {
        try (Fixture f = new Fixture()) {
            f.complete(RUN, 101L, 102L);
            assertTrue(f.payload(RUN).path("answer").asText().startsWith("{\"draft\":"));
            assertEquals("SUCCESS", f.payload(RUN).path("toolCalls").get(0).path("status").asText());
            assertEquals(OUTPUT, f.resolver.resolveGenerated(SESSION, RUN).draft().content());
        }
        for (Consumer<ObjectNode> mutate : List.<Consumer<ObjectNode>>of(
                receipt -> receipt.put("messageId", 102L), receipt -> receipt.put("chatId", 11L),
                receipt -> receipt.put("revision", 12L), receipt -> receipt.remove("revision"),
                receipt -> receipt.put("payloadHash", "not-a-receipt"), receipt -> receipt.removeAll())) {
            try (Fixture f = new Fixture()) {
                f.complete(RUN, 101L, null); ObjectNode payload = f.payload(RUN);
                mutate.accept((ObjectNode) payload.path("toolCalls").get(0).path("result"));
                f.savePayload(RUN, payload);
                assertThrows(RuntimeException.class, () -> f.resolver.resolveGenerated(SESSION, RUN));
                assertEquals(0, f.grantCount());
            }
        }
        for (String invalid : List.of(OUTPUT, "{\"draft\":\"\",\"alternatives\":[]}",
                "{\"draft\":\"valid\",\"alternatives\":{}}", "{\"draft\":true}")) {
            try (Fixture f = new Fixture()) {
                f.complete(RUN, null, null); ObjectNode payload = f.payload(RUN); payload.put("answer", invalid);
                f.savePayload(RUN, payload);
                assertThrows(RuntimeException.class, () -> f.resolver.resolveGenerated(SESSION, RUN));
                assertEquals(0, f.grantCount());
            }
        }
    }

    @Test
    void explicitSameScopeResumeRotatesContextButNeverLosesTheDurableAuthorizationLink() throws Exception {
        try (Fixture f = new Fixture()) {
            f.complete(RUN, 101L, 102L);
            var old = f.receipts.get(RUN);
            var fresh = new ScopeDtos.AuthorizedScope(1, "synthetic_fresh_grant", 7L, SESSION, RUN,
                    old.bindingVersion(), old.authorizationVersion() + 1, old.sessionGeneration(),
                    old.chatIds(), old.contactUserIds(), old.timeRange(), old.scopeKey());
            f.receipts.put(RUN, fresh);
            f.producer.replaceScope(7L, SESSION, RUN, fresh);
            assertEquals(fresh.grantId(), f.payload(RUN).path("m3ReplyContext").path("grantId").asText());
            assertEquals(fresh.authorizationVersion(), f.payload(RUN).path("m3ReplyContext").path("authorizationVersion").asLong());
            var issued = f.resolver.resolveGenerated(SESSION, RUN);
            assertEquals(OUTPUT, issued.draft().content());
            assertEquals(42L, f.producer.messageProviderForResume(7L, SESSION, RUN, null));
            assertThrows(RuntimeException.class, () -> f.producer.messageProviderForResume(7L, SESSION, RUN, 43L));
            var again = new ScopeDtos.AuthorizedScope(1, "synthetic_next_grant", 7L, SESSION, RUN,
                    fresh.bindingVersion(), fresh.authorizationVersion() + 1, fresh.sessionGeneration(),
                    fresh.chatIds(), fresh.contactUserIds(), fresh.timeRange(), fresh.scopeKey());
            f.receipts.put(RUN, again); f.producer.replaceScope(7L, SESSION, RUN, again);
            assertEquals(issued.authorizationId().toString(), f.payload(RUN).path("m3WriteAuthorizationId").asText());
            assertEquals(issued.authorizationId(), f.resolver.resolveGenerated(SESSION, RUN).authorizationId());
            assertEquals(1, f.grantCount());
        }
        try (Fixture f = new Fixture()) {
            f.complete(RUN, 101L, null); var old = f.receipts.get(RUN);
            var changed = new ScopeDtos.AuthorizedScope(1, "synthetic_changed_grant", 7L, SESSION, RUN,
                    1, 2, 1, List.of(10L, 11L), List.of(), old.timeRange(),
                    AgentScopeService.key(7L, SESSION, 1, List.of(10L, 11L), List.of(), old.timeRange()));
            f.receipts.put(RUN, changed);
            assertThrows(RuntimeException.class, () -> f.producer.replaceScope(7L, SESSION, RUN, changed));
            assertEquals(0, f.grantCount());
        }
        try (Fixture f = new Fixture()) {
            f.complete(RUN, 101L, null); var old = f.receipts.get(RUN);
            var fresh = new ScopeDtos.AuthorizedScope(1, "synthetic_fresh_grant", 7L, SESSION, RUN,
                    1, 2, 1, old.chatIds(), old.contactUserIds(), old.timeRange(), old.scopeKey());
            f.receipts.put(RUN, fresh); f.jdbc.update("UPDATE agent_session_actor_bindings SET binding_version=2 WHERE session_id=?", SESSION);
            assertThrows(RuntimeException.class, () -> f.producer.replaceScope(7L, SESSION, RUN, fresh));
            assertEquals(0, f.grantCount());
        }
    }

    @Test
    void successfulReauthorizedResumeKeepsOldFailuresInTraceNotInTheCurrentDraft() throws Exception {
        try (Fixture f = new Fixture()) {
            f.complete(RUN, 101L, null); ObjectNode payload = f.payload(RUN);
            payload.put("status", "error").put("resumable", true);
            payload.putObject("error").put("scope", "run").put("code", "synthetic-old-error");
            payload.putArray("diagnostics").addObject().put("scope", "tool").put("code", "synthetic-old-tool-error");
            ((com.fasterxml.jackson.databind.node.ArrayNode) payload.path("toolCalls")).addObject()
                    .put("toolName", "get_recent_messages").put("status", "FAILED").put("error", "synthetic failure");
            ((com.fasterxml.jackson.databind.node.ArrayNode) payload.path("trace")).addObject().put("name", "error")
                    .putObject("data").put("code", "synthetic-old-tool-error").put("scope", "tool");
            f.savePayload(RUN,payload);f.jdbc.update("UPDATE agent_run SET status='error' WHERE run_id=?",RUN);
            var old=f.receipts.get(RUN);var fresh=new ScopeDtos.AuthorizedScope(1,"synthetic_resume_grant",7L,SESSION,RUN,
                    1,2,1,old.chatIds(),old.contactUserIds(),old.timeRange(),old.scopeKey());
            f.receipts.put(RUN,fresh);
            var lease=f.producer.resumeWriter(7L,SESSION,RUN,"synthetic_resume_trace",()->fresh);
            assertNotNull(lease.generation());
            f.producer.record(7L,SESSION,RUN,lease.generation(),"meta",Map.of("runId",RUN,"attemptId","synthetic_new_attempt",
                    "traceId","synthetic_resume_trace","provider","openai","model","model-A"));
            f.producer.record(7L,SESSION,RUN,lease.generation(),"delta",Map.of("runId",RUN,"attemptId","synthetic_new_attempt",
                    "text","{\"draft\":\"Resumed canonical reply\",\"alternatives\":[]}"));
            f.producer.record(7L,SESSION,RUN,lease.generation(),"done",Map.of("runId",RUN,"attemptId","synthetic_new_attempt","finishReason","stop"));
            f.producer.finish(7L,SESSION,RUN,lease.generation());
            assertTrue(f.payload(RUN).path("diagnostics").isEmpty());
            assertTrue(f.payload(RUN).path("trace").toString().contains("synthetic-old-tool-error"));
            assertEquals("Resumed canonical reply",f.resolver.resolveGenerated(SESSION,RUN).draft().content());
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final JdbcDataSource dataSource = new JdbcDataSource();
        private final JdbcTemplate jdbc;
        private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        private final ChatParticipantSchema schema = mock(ChatParticipantSchema.class);
        private final AgentSessionService sessions = mock(AgentSessionService.class);
        private final AgentSessionRepository sessionRows = mock(AgentSessionRepository.class);
        private final AgentRunRecordRepository runRows = mock(AgentRunRecordRepository.class);
        private final AgentScopeService scopes = mock(AgentScopeService.class);
        private final AgentProviderService models = mock(AgentProviderService.class);
        private final MessageRepository messages = mock(MessageRepository.class);
        private final Map<String, ScopeDtos.AuthorizedScope> receipts = new ConcurrentHashMap<>();
        private final AgentRunService producer;
        private final AgentMessageDraftService resolver;
        private boolean scopeLive = true;

        private Fixture() {
            dataSource.setURL("jdbc:h2:mem:m3_draft_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
            jdbc = new JdbcTemplate(dataSource);
            jdbc.execute("CREATE TABLE users(id BIGINT PRIMARY KEY)");
            jdbc.execute("CREATE TABLE chats(id BIGINT PRIMARY KEY)");
            jdbc.execute("CREATE TABLE chat_members(chat_id BIGINT,user_id BIGINT)");
            jdbc.execute("CREATE TABLE agent_actors(id VARCHAR(64) PRIMARY KEY,display_name VARCHAR(100),avatar_url VARCHAR(500),active BOOLEAN)");
            jdbc.execute("CREATE TABLE chat_agent_participants(chat_id BIGINT,agent_id VARCHAR(64))");
            jdbc.execute("CREATE TABLE model_credentials(id BIGINT PRIMARY KEY,user_id BIGINT,purpose VARCHAR(20),default_model VARCHAR(120))");
            jdbc.execute("CREATE TABLE agent_session(session_id VARCHAR(64) PRIMARY KEY,user_id BIGINT,bound_chat_id BIGINT)");
            jdbc.execute("CREATE TABLE agent_session_actor_bindings(session_id VARCHAR(64) PRIMARY KEY,owner_user_id BIGINT,target_chat_id BIGINT,"
                    + "agent_id VARCHAR(64),provider_id BIGINT,model_name VARCHAR(120),binding_version BIGINT,created_at TIMESTAMP(6))");
            jdbc.execute("CREATE TABLE messages(id BIGINT PRIMARY KEY,chat_id BIGINT,revision BIGINT,created_at TIMESTAMP(6))");
            jdbc.execute("CREATE TABLE agent_run(id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,user_id BIGINT,session_id VARCHAR(64),"
                    + "run_id VARCHAR(64) UNIQUE,status VARCHAR(24),started_at TIMESTAMP(6),finished_at TIMESTAMP(6),updated_at TIMESTAMP(6),payload_json CLOB)");
            jdbc.execute("CREATE TABLE message_write_authorizations(id CHAR(36) PRIMARY KEY,action VARCHAR(32),state VARCHAR(16),actor_type VARCHAR(16),"
                    + "actor_id VARCHAR(64),invoking_user_id BIGINT,target_chat_id BIGINT,payload_hash CHAR(64),trigger_type VARCHAR(32),"
                    + "agent_session_id VARCHAR(64),run_id VARCHAR(64),source_message_id BIGINT,reply_to_message_id BIGINT,"
                    + "created_at TIMESTAMP(6),expires_at TIMESTAMP(6),consumed_client_msg_id VARCHAR(128),consumed_message_id BIGINT,consumed_at TIMESTAMP(6))");
            jdbc.update("INSERT INTO users VALUES(7),(8)"); jdbc.update("INSERT INTO chats VALUES(10),(11)");
            jdbc.update("INSERT INTO chat_members VALUES(10,7),(11,7)");
            jdbc.update("INSERT INTO agent_actors VALUES(?, 'Synthetic researcher', NULL, TRUE)", ACTOR);
            jdbc.update("INSERT INTO chat_agent_participants VALUES(10,?)", ACTOR);
            jdbc.update("INSERT INTO model_credentials VALUES(42,7,'chat','model-A'),(43,8,'chat','other-model')");
            jdbc.update("INSERT INTO agent_session VALUES(?,7,10)", SESSION); insertBinding();
            jdbc.update("INSERT INTO messages VALUES(101,10,11,TIMESTAMP '2026-12-18 10:10:00'),"
                    + "(102,10,12,TIMESTAMP '2026-12-18 10:11:00'),(103,11,13,TIMESTAMP '2026-12-18 10:12:00')");
            when(schema.enabled()).thenReturn(true);
            when(sessions.mustOwn(anyLong(), anyString())).thenAnswer(call -> ownedSession(call.getArgument(0), call.getArgument(1)).orElseThrow(() -> new BusinessException("owner")));
            when(sessionRows.findBySessionIdAndUserId(anyString(), anyLong())).thenAnswer(call -> ownedSession(call.getArgument(1), call.getArgument(0)));
            when(models.resolveForRequest(7L, 42L)).thenReturn(Optional.of(new AgentProviderService.ResolvedProvider(
                    42L, "openai", "synthetic", "http://synthetic.invalid", "model-A", "synthetic-key")));
            when(scopes.validate(anyLong(), anyString(), anyString(), any())).thenAnswer(call -> {
                Long owner = call.getArgument(0); String session = call.getArgument(1), run = call.getArgument(2);
                ScopeDtos.AuthorizedScope asked = call.getArgument(3), trusted = receipts.get(run);
                if (!scopeLive || trusted == null || !trusted.equals(asked) || !owner.equals(trusted.actorUserId())
                        || !session.equals(trusted.sessionId()) || !run.equals(trusted.runId())) throw new BusinessException("scope");
                return trusted;
            });
            when(messages.findById(anyLong())).thenAnswer(call -> jdbc.query("SELECT id,chat_id,revision,created_at FROM messages WHERE id=?", (rs, row) -> {
                Message m = new Message(); m.setId(rs.getLong("id")); m.setChatId(rs.getLong("chat_id"));
                m.setRevision(rs.getLong("revision")); m.setCreatedAt(rs.getTimestamp("created_at").toLocalDateTime()); return m;
            }, call.<Long>getArgument(0)).stream().findFirst());
            when(runRows.existsByRunId(anyString())).thenAnswer(call -> jdbc.queryForObject("SELECT COUNT(*) FROM agent_run WHERE run_id=?", Integer.class, call.getArgument(0)) > 0);
            when(runRows.saveAndFlush(any(AgentRunRecord.class))).thenAnswer(call -> saveRun(call.getArgument(0)));
            when(runRows.findByUserIdAndSessionIdAndRunId(anyLong(), anyString(), anyString())).thenAnswer(call -> findRun(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
            producer = new AgentRunService(json, runRows, sessionRows);
            JdbcAgentParticipantRepository actors = new JdbcAgentParticipantRepository(jdbc);
            ReflectionTestUtils.setField(producer, "scopes", scopes); ReflectionTestUtils.setField(producer, "participantSchema", schema);
            ReflectionTestUtils.setField(producer, "messageActors", actors); ReflectionTestUtils.setField(producer, "messageProviders", models);
            ReflectionTestUtils.setField(producer, "messageReferences", messages);
            MessageWriteAuthorizationRepository grants = new MessageWriteAuthorizationRepository(jdbc);
            MessageWriteAuthorizationService issuer = new MessageWriteAuthorizationService(grants, schema, CLOCK);
            resolver = new AgentMessageDraftService(schema, jdbc, actors, issuer, grants, sessions, scopes, models,
                    messages, json, new DataSourceTransactionManager(dataSource), CLOCK);
        }

        private void insertBinding() {
            jdbc.update("INSERT INTO agent_session_actor_bindings VALUES(?,7,10,?,42,'model-A',1,TIMESTAMP '2026-12-18 10:00:00')", SESSION, ACTOR);
        }
        private AgentSessionAndChatDtos.SessionChatRequest request(String run) {
            var range = ScopeDtos.TimeRange.unbounded();
            var receipt = new ScopeDtos.AuthorizedScope(1, UUID.randomUUID().toString(), 7L, SESSION, run, 1, 1, 1,
                    List.of(10L), List.of(), range, AgentScopeService.key(7L, SESSION, 1, List.of(10L), List.of(), range));
            receipts.put(run, receipt);
            var request = new AgentSessionAndChatDtos.SessionChatRequest(); request.setOperationType(AgentEnums.OperationType.REPLY_SUGGEST);
            request.setInput("Synthetic generation prompt, not the published content"); request.setRunId(run); request.setProviderId(42L);
            var chat = new AgentSessionAndChatDtos.ChatContext(); chat.setChatId(10L); request.setChatContext(chat);
            request.setAuthorizedScope(receipt); request.setOptions(new AgentSessionAndChatDtos.Options());
            return request;
        }
        private void complete(String run, Long source, Long reply) {
            String lease = producer.beginReplyWriter(7L, SESSION, run, request(run), source, reply);
            ObjectNode output = json.createObjectNode(); output.put("draft", OUTPUT); output.putArray("alternatives");
            completeEvents(run, lease, source, reply, output.toString());
        }
        private void completeLegacy(String run) {
            String lease = producer.beginWriter(7L, SESSION, run, request(run)); completeEvents(run, lease, null, null, OUTPUT);
        }
        private void completeEvents(String run, String lease, Long source, Long reply, String output) {
            producer.record(7L, SESSION, run, lease, "meta", Map.of("runId", run, "attemptId", "synthetic_attempt", "provider", "openai", "model", "model-A"));
            java.util.Set<Long> reads = new java.util.LinkedHashSet<>();
            if (source != null) reads.add(source); if (reply != null) reads.add(reply);
            for (Long id : reads) {
                String callId = "synthetic_read_" + id;
                producer.record(7L, SESSION, run, lease, "tool_call", Map.of("runId", run, "attemptId", "synthetic_attempt",
                        "callId", callId, "toolName", "get_message_by_id", "args", Map.of("message_id", id)));
                producer.record(7L, SESSION, run, lease, "tool_result", Map.of("runId", run, "attemptId", "synthetic_attempt",
                        "callId", callId, "toolName", "get_message_by_id", "status", "SUCCESS", "result", Map.of(
                                "messageId", id, "chatId", 10L, "revision", jdbc.queryForObject("SELECT revision FROM messages WHERE id=?", Long.class, id),
                                "payloadHash", "0".repeat(64))));
            }
            producer.record(7L, SESSION, run, lease, "delta", Map.of("runId", run, "attemptId", "synthetic_attempt", "text", output));
            producer.record(7L, SESSION, run, lease, "done", Map.of("runId", run, "attemptId", "synthetic_attempt", "finishReason", "stop"));
            producer.finish(7L, SESSION, run, lease);
        }
        private Optional<AgentSession> ownedSession(Long owner, String session) {
            return jdbc.query("SELECT session_id,user_id,bound_chat_id FROM agent_session WHERE session_id=? AND user_id=?", (rs, row) -> {
                AgentSession s = new AgentSession(); s.setId(1L); s.setSessionId(rs.getString("session_id"));
                s.setUserId(rs.getLong("user_id")); s.setBoundChatId(rs.getLong("bound_chat_id")); return s;
            }, session, owner).stream().findFirst();
        }
        private AgentRunRecord saveRun(AgentRunRecord r) {
            if (r.getId() == null) {
                jdbc.update("INSERT INTO agent_run(user_id,session_id,run_id,status,started_at,finished_at,updated_at,payload_json) VALUES(?,?,?,?,?,?,?,?)",
                        r.getUserId(), r.getSessionId(), r.getRunId(), r.getStatus(), Timestamp.from(r.getStartedAt()),
                        r.getFinishedAt() == null ? null : Timestamp.from(r.getFinishedAt()), Timestamp.from(r.getUpdatedAt()), r.getPayloadJson());
                r.setId(jdbc.queryForObject("SELECT id FROM agent_run WHERE run_id=?", Long.class, r.getRunId()));
            } else jdbc.update("UPDATE agent_run SET status=?,finished_at=?,updated_at=?,payload_json=? WHERE id=?", r.getStatus(),
                    r.getFinishedAt() == null ? null : Timestamp.from(r.getFinishedAt()), Timestamp.from(r.getUpdatedAt()), r.getPayloadJson(), r.getId());
            return r;
        }
        private Optional<AgentRunRecord> findRun(Long owner, String session, String run) {
            return jdbc.query("SELECT * FROM agent_run WHERE user_id=? AND session_id=? AND run_id=?", (rs, row) -> {
                AgentRunRecord r = new AgentRunRecord(); r.setId(rs.getLong("id")); r.setUserId(rs.getLong("user_id"));
                r.setSessionId(rs.getString("session_id")); r.setRunId(rs.getString("run_id")); r.setStatus(rs.getString("status"));
                r.setStartedAt(rs.getTimestamp("started_at").toInstant()); r.setUpdatedAt(rs.getTimestamp("updated_at").toInstant());
                Timestamp end = rs.getTimestamp("finished_at"); r.setFinishedAt(end == null ? null : end.toInstant()); r.setPayloadJson(rs.getString("payload_json")); return r;
            }, owner, session, run).stream().findFirst();
        }
        private ObjectNode payload(String run) throws Exception {
            return (ObjectNode) json.readTree(jdbc.queryForObject("SELECT payload_json FROM agent_run WHERE run_id=?", String.class, run));
        }
        private void savePayload(String run, ObjectNode payload) throws Exception {
            jdbc.update("UPDATE agent_run SET payload_json=? WHERE run_id=?", json.writeValueAsString(payload), run);
        }
        private int grantCount() { return jdbc.queryForObject("SELECT COUNT(*) FROM message_write_authorizations", Integer.class); }
        @Override public void close() { jdbc.execute("SHUTDOWN"); }
    }
}
