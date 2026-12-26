package com.nexus.chat.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.config.ChatParticipantSchema;
import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.model.*;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.*;
import com.nexus.chat.service.agent.AgentProviderService;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** SOURCE ONLY / NOT RUN. Actual submit/resolver/issuer/metadata/clock/afterCommit with a synthetic JDBC repository boundary.
 * Not Hibernate/JPA, MySQL migration, real model, broker, Redis or service validation. */
class AgentMessageSubmitPipelineTest {
    private static final String SESSION = "as_pipeline", RUN = "run_pipeline_001", CLIENT = "agent-request-1";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-18T12:00:00Z"), ZoneOffset.UTC);
    @BeforeEach void principal() { authenticate(7L); }
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }
    private static void authenticate(Long user) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(user, "synthetic", List.of()));
    }

    @Test void oneConfirmationUsesTheOriginalSubmitAndAllHumanRecipientsWithTypedAfterCommit() throws Exception {
        try (Fixture f = new Fixture()) {
            var grant = f.grant(CLIENT);
            assertEquals(0, f.count("messages")); assertEquals(0, f.clock()); assertTrue(f.events.isEmpty());
            MessageDTO saved = f.tx.execute(status -> {
                MessageDTO result = f.messagesService.submit(grant.submission());
                assertTrue(f.events.isEmpty()); // No ACK/message before actual transaction commit.
                assertEquals("CONSUMED", f.state());
                return result;
            });
            assertNotNull(saved); assertEquals(ActorRef.agent("7"), saved.getAuthor());
            assertNull(saved.getSenderId()); assertEquals(7L, saved.getInvokingUserId());
            assertEquals("Canonical synthetic generated reply", saved.getContent());
            assertEquals(1L, saved.getSequenceNumber()); assertEquals(1L, saved.getRevision());
            assertFalse(saved.getCanEdit()); assertFalse(saved.getCanRecall()); assertFalse(saved.getIsRead());
            assertEquals(1, f.count("messages")); assertEquals(1, f.count("message_author_metadata"));
            assertEquals(2, f.count("message_read_status")); assertEquals(2, f.count("message_delivery_status"));
            assertEquals(List.of(1L,1L), f.jdbc.query("SELECT unread_count FROM chat_members ORDER BY user_id", (rs,row)->rs.getLong(1)));
            assertEquals(3, f.events.size());
            assertEquals(1, f.events.stream().filter(e -> e.message().getType() == WebSocketMessage.MessageType.MESSAGE_ACK).count());
            assertEquals(List.of(7L,8L), f.events.stream().filter(e -> e.message().getType() == WebSocketMessage.MessageType.CHAT_MESSAGE)
                    .map(Event::user).sorted().toList());
            assertTrue(f.events.stream().allMatch(e -> e.destination().equals(MessageProtocol.typedDestination(e.user()))));
            assertEquals(saved.getId(), f.jdbc.queryForObject("SELECT consumed_message_id FROM message_write_authorizations", Long.class));
            verify(f.messages).flush();
            verify(f.members).incrementUnreadForAll(10L);
            verify(f.members, never()).incrementUnreadForOthers(anyLong(), any());
            verify(f.messages, never()).findRequest(isNull(), anyString());
            var retry = f.resolver.prepareConfirmation(SESSION, RUN, grant.authorizationId(), CLIENT);
            MessageDTO original = f.tx.execute(status -> f.messagesService.submit(retry.submission()));
            assertEquals(saved.getId(), original.getId()); assertEquals(1, f.count("messages")); assertEquals(1, f.clock());
            assertEquals(4, f.events.size()); assertEquals(WebSocketMessage.MessageType.MESSAGE_ACK, f.events.get(3).message().getType());
            assertEquals(2, f.count("message_read_status"));
        }
    }

    @Test void userAdoptionKeepsItsSenderFingerprintNamespaceAndExclusionEvenWithTheSameTypedId() throws Exception {
        try (Fixture f = new Fixture()) {
            var grant = f.grant(CLIENT);
            MessageDTO agent = f.tx.execute(status -> f.messagesService.submit(grant.submission()));
            MessageDTO user = f.tx.execute(status -> f.messagesService.sendMessage(10L,7L,
                    "Human edited adoption",Message.MessageType.text,null,CLIENT,null));
            assertEquals(ActorRef.user(7L), user.getAuthor()); assertEquals(7L, user.getSenderId());
            assertNotEquals(agent.getId(), user.getId()); assertEquals(2, f.count("messages"));
            assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(DISTINCT client_message_id) FROM messages", Integer.class));
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM message_read_status WHERE message_id=?", Integer.class, user.getId()));
            assertEquals(8L, f.jdbc.queryForObject("SELECT user_id FROM message_read_status WHERE message_id=?", Long.class, user.getId()));
            assertEquals(MessageSource.userSend(), user.getSource());
            verify(f.members).incrementUnreadForOthers(10L,7L);
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM message_write_authorizations WHERE state='CONSUMED'", Integer.class));
        }
    }

    @Test void currentBindingScopeMembershipParticipantAndCanonicalFieldsAreRecheckedInsideSubmit() throws Exception {
        for (Consumer<Fixture> change : List.<Consumer<Fixture>>of(
                f -> f.scopeLive=false, f -> f.jdbc.update("DELETE FROM chat_members WHERE user_id=7"),
                f -> f.jdbc.update("DELETE FROM chat_agent_participants"), f -> f.jdbc.update("UPDATE agent_actors SET active=FALSE"),
                f -> f.jdbc.update("UPDATE model_credentials SET default_model='changed'"),
                f -> f.jdbc.update("UPDATE agent_session_actor_bindings SET binding_version=2"))) {
            try (Fixture f = new Fixture()) {
                var grant = f.grant(CLIENT); change.accept(f);
                assertThrows(RuntimeException.class, () -> f.tx.execute(status -> f.messagesService.submit(grant.submission())));
                assertEquals(0, f.count("messages")); assertEquals(0, f.clock()); assertTrue(f.events.isEmpty());
                assertEquals("DRAFT", f.state());
            }
        }
        try (Fixture f = new Fixture()) {
            var grant=f.grant(CLIENT); var original=grant.submission();
            var edited=new MessageSubmission(10L,original.author(),7L,"client edit",Message.MessageType.text,null,CLIENT,null,original.source(),grant);
            assertThrows(RuntimeException.class, () -> f.tx.execute(status -> f.messagesService.submit(edited)));
            var wrongTarget=new MessageSubmission(11L,original.author(),7L,original.content(),Message.MessageType.text,null,CLIENT,null,original.source(),grant);
            assertThrows(RuntimeException.class, () -> f.tx.execute(status -> f.messagesService.submit(wrongTarget)));
            authenticate(8L);
            assertThrows(RuntimeException.class, () -> f.tx.execute(status -> f.messagesService.submit(original)));
            authenticate(7L); assertEquals(0,f.count("messages")); assertEquals("DRAFT",f.state());
            assertTrue(java.util.Arrays.stream(AgentMessageDraftService.WriteGrant.class.getDeclaredConstructors())
                    .allMatch(c -> java.lang.reflect.Modifier.isPrivate(c.getModifiers())));
            assertEquals(AgentMessageDraftService.WriteGrant.class, MessageSubmission.class.getRecordComponents()[9].getType());
        }
    }

    @Test void failedCasOrLaterRecipientFailureRollsBackMessageMetadataClockAndConsumption() throws Exception {
        try (Fixture f = new Fixture()) {
            var grant=f.grant(CLIENT);
            doReturn(false).when(f.authorizations).compareAndConsume(any(),anyString(),anyLong(),any());
            assertThrows(RuntimeException.class, () -> f.tx.execute(status -> f.messagesService.submit(grant.submission())));
            f.assertRolledBack();
        }
        try (Fixture f = new Fixture()) {
            var grant=f.grant(CLIENT);
            doThrow(new IllegalStateException("synthetic recipient failure")).when(f.deliveries).save(any(MessageDeliveryStatus.class));
            assertThrows(RuntimeException.class, () -> f.tx.execute(status -> f.messagesService.submit(grant.submission())));
            f.assertRolledBack();
        }
    }

    @Test void concurrentSameGrantRequestsSerializeOnTheOriginalClockAndProduceOneMessage() throws Exception {
        try (Fixture f = new Fixture()) {
            var grant=f.grant(CLIENT);
            var ready=new java.util.concurrent.CountDownLatch(2);var start=new java.util.concurrent.CountDownLatch(1);
            var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                java.util.concurrent.Callable<Long> send=()->{
                    authenticate(7L);ready.countDown();assertTrue(start.await(5,java.util.concurrent.TimeUnit.SECONDS));
                    try{return f.tx.execute(status->f.messagesService.submit(grant.submission()).getId());}
                    finally{SecurityContextHolder.clearContext();}
                };
                var first=pool.submit(send);var second=pool.submit(send);
                assertTrue(ready.await(5,java.util.concurrent.TimeUnit.SECONDS));start.countDown();
                assertEquals(first.get(5,java.util.concurrent.TimeUnit.SECONDS),second.get(5,java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(1,f.count("messages"));assertEquals(1,f.clock());assertEquals(1,f.count("message_author_metadata"));
                assertEquals(2,f.count("message_read_status"));assertEquals(4,f.events.size());assertEquals("CONSUMED",f.state());
            } finally{start.countDown();pool.shutdownNow();assertTrue(pool.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS));}
        }
    }

    @Test void realControllerResolvesCanonicalUuidThenConfirmsThroughTransactionalOriginalSubmit() throws Exception {
        try (Fixture f = new Fixture()) {
            var controller = f.controller(); var http = request(7L);
            var issued = controller.generatedMessageDraft(SESSION, RUN, Map.of(), http).getBody().getData();
            var readAgain = controller.generatedMessageDraft(SESSION, RUN, null, http).getBody().getData();
            assertEquals(issued.authorizationId(), readAgain.authorizationId());
            assertEquals("Canonical synthetic generated reply", issued.draft().content());
            assertEquals(ActorRef.agent("7"), issued.draft().actor());
            assertEquals(7L, issued.draft().invokingUserId()); assertEquals(10L, issued.draft().targetChatId());
            assertEquals(0, f.count("messages")); assertEquals(0, f.clock()); assertTrue(f.events.isEmpty());
            var body = Map.<String,Object>of("authorizationId", issued.authorizationId().toString(), "clientMsgId", CLIENT);
            var response = controller.confirmMessageDraft(SESSION, RUN, body, http);
            assertEquals(200, response.getStatusCode().value());
            var data = response.getBody().getData(); var saved = (MessageDTO) data.get("message");
            assertEquals(saved.getId(), data.get("messageId")); assertEquals(10L, data.get("chatId"));
            assertEquals(CLIENT, data.get("clientMsgId")); assertEquals(CLIENT, saved.getClientMsgId());
            assertEquals(ActorRef.agent("7"), saved.getAuthor()); assertNull(saved.getSenderId());
            assertEquals(issued.draft().content(), saved.getContent()); assertEquals(issued.draft().source(), saved.getSource());
            assertEquals(1, f.count("messages")); assertEquals(1, f.count("message_author_metadata"));
            assertEquals(1, f.clock()); assertEquals("CONSUMED", f.state()); assertEquals(3, f.events.size());
            assertEquals(List.of(7L,8L), f.events.stream().filter(e -> e.message().getType() == WebSocketMessage.MessageType.CHAT_MESSAGE)
                    .map(Event::user).sorted().toList());
            var retry = controller.confirmMessageDraft(SESSION, RUN, body, http).getBody().getData();
            assertEquals(saved.getId(), retry.get("messageId")); assertEquals(1, f.count("messages"));
            assertEquals(1, f.clock()); assertEquals(2, f.count("message_read_status")); assertEquals(4, f.events.size());
            assertEquals(WebSocketMessage.MessageType.MESSAGE_ACK, f.events.get(3).message().getType());
            assertThrows(RuntimeException.class, () -> controller.confirmMessageDraft(SESSION, RUN,
                    Map.of("authorizationId", issued.authorizationId().toString(), "clientMsgId", "different-key"), http));
            assertEquals(1, f.count("messages")); assertEquals(4, f.events.size());
            assertTrue(f.events.stream().allMatch(e -> e.destination().equals(MessageProtocol.typedDestination(e.user()))));
        }
    }

    @Test void realControllerRejectsForeignOwnerSessionRunAndUnknownUuidWithoutMessageSideEffects() throws Exception {
        try (Fixture f = new Fixture()) {
            var controller = f.controller(); var http = request(7L);
            var issued = controller.generatedMessageDraft(SESSION, RUN, Map.of(), http).getBody().getData();
            var body = Map.<String,Object>of("authorizationId", issued.authorizationId().toString(), "clientMsgId", CLIENT);
            assertThrows(RuntimeException.class, () -> controller.generatedMessageDraft("as_foreign", RUN, Map.of(), http));
            assertThrows(RuntimeException.class, () -> controller.generatedMessageDraft(SESSION, "run_foreign_001", Map.of(), http));
            assertThrows(RuntimeException.class, () -> controller.confirmMessageDraft("as_foreign", RUN, body, http));
            assertThrows(RuntimeException.class, () -> controller.confirmMessageDraft(SESSION, "run_foreign_001", body, http));
            assertThrows(RuntimeException.class, () -> controller.confirmMessageDraft(SESSION, RUN,
                    Map.of("authorizationId", UUID.randomUUID().toString(), "clientMsgId", CLIENT), http));
            authenticate(8L); var foreign = request(8L); // JWT and principal agree, but neither owns the run/grant.
            assertThrows(RuntimeException.class, () -> controller.generatedMessageDraft(SESSION, RUN, Map.of(), foreign));
            assertThrows(RuntimeException.class, () -> controller.confirmMessageDraft(SESSION, RUN, body, foreign));
            authenticate(7L); f.assertRolledBack();
        }
    }

    @Test void realControllerNeverAuthorizesOrConfirmsAnUnfinishedOrFailedRun() throws Exception {
        for (String status : List.of("running", "partial", "failed", "cancelled", "done")) {
            try (Fixture f = new Fixture()) {
                var controller = f.controller(); var http = request(7L);
                var issued = controller.generatedMessageDraft(SESSION, RUN, Map.of(), http).getBody().getData();
                f.jdbc.update("UPDATE agent_run SET status=?,finished_at=NULL", status);
                assertThrows(RuntimeException.class, () -> controller.generatedMessageDraft(SESSION, RUN, Map.of(), http));
                assertThrows(RuntimeException.class, () -> controller.confirmMessageDraft(SESSION, RUN,
                        Map.of("authorizationId", issued.authorizationId().toString(), "clientMsgId", CLIENT), http));
                f.assertRolledBack();
            }
        }
    }

    private static org.springframework.mock.web.MockHttpServletRequest request(Long user) {
        var http = new org.springframework.mock.web.MockHttpServletRequest();
        http.addHeader("Authorization", "Bearer synthetic-" + user);
        http.addHeader(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED);
        return http;
    }

    private record Event(Long user,String destination,WebSocketMessage message) {}
    private static final class Fixture implements AutoCloseable {
        final JdbcTemplate jdbc; final TransactionTemplate tx;
        final DataSourceTransactionManager transactions;
        final AgentSessionService sessions=mock(AgentSessionService.class);
        final ChatParticipantSchema schema=mock(ChatParticipantSchema.class);
        final MessageRepository messages=mock(MessageRepository.class);
        final ChatMemberRepository members=mock(ChatMemberRepository.class);
        final MessageReadStatusRepository reads=mock(MessageReadStatusRepository.class);
        final MessageDeliveryStatusRepository deliveries=mock(MessageDeliveryStatusRepository.class);
        final MessageWriteAuthorizationRepository authorizations;
        final AgentMessageDraftService resolver; final MessageService messagesService;
        final List<Event> events=new CopyOnWriteArrayList<>();
        boolean scopeLive=true;
        Fixture() throws Exception {
            JdbcDataSource ds=new JdbcDataSource(); ds.setURL("jdbc:h2:mem:submit_"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1");
            jdbc=new JdbcTemplate(ds); transactions=new DataSourceTransactionManager(ds); tx=new TransactionTemplate(transactions);
            jdbc.execute("CREATE TABLE agent_session(session_id VARCHAR(64) PRIMARY KEY,user_id BIGINT,bound_chat_id BIGINT)");
            jdbc.execute("CREATE TABLE model_credentials(id BIGINT PRIMARY KEY,user_id BIGINT,purpose VARCHAR(20),default_model VARCHAR(120))");
            jdbc.execute("CREATE TABLE agent_actors(id VARCHAR(64) PRIMARY KEY,display_name VARCHAR(100),avatar_url VARCHAR(500),active BOOLEAN)");
            jdbc.execute("CREATE TABLE chat_agent_participants(chat_id BIGINT,agent_id VARCHAR(64))");
            jdbc.execute("CREATE TABLE chat_members(chat_id BIGINT,user_id BIGINT,unread_count BIGINT)");
            jdbc.execute("CREATE TABLE agent_session_actor_bindings(session_id VARCHAR(64) PRIMARY KEY,owner_user_id BIGINT,target_chat_id BIGINT,"
                    +"agent_id VARCHAR(64),provider_id BIGINT,model_name VARCHAR(120),binding_version BIGINT,created_at TIMESTAMP(6))");
            jdbc.execute("CREATE TABLE agent_run(id BIGINT PRIMARY KEY,user_id BIGINT,session_id VARCHAR(64),run_id VARCHAR(64),status VARCHAR(24),finished_at TIMESTAMP(6),payload_json CLOB)");
            jdbc.execute("CREATE TABLE messages(id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,chat_id BIGINT,sender_id BIGINT,content CLOB,"
                    +"message_type VARCHAR(20),file_url VARCHAR(2000),client_request_id VARCHAR(128),client_request_fingerprint VARCHAR(64),"
                    +"client_message_id VARCHAR(36) UNIQUE,reply_to_message_id BIGINT,revision BIGINT,sequence_number BIGINT,created_at TIMESTAMP(6))");
            jdbc.execute("CREATE TABLE message_author_metadata(message_id BIGINT PRIMARY KEY,author_type VARCHAR(16),author_id VARCHAR(64),invoking_user_id BIGINT,"
                    +"trigger_type VARCHAR(32),agent_session_id VARCHAR(64),run_id VARCHAR(64),source_message_id BIGINT)");
            jdbc.execute("CREATE TABLE message_write_authorizations(id CHAR(36) PRIMARY KEY,action VARCHAR(32),state VARCHAR(16),actor_type VARCHAR(16),actor_id VARCHAR(64),"
                    +"invoking_user_id BIGINT,target_chat_id BIGINT,payload_hash CHAR(64),trigger_type VARCHAR(32),agent_session_id VARCHAR(64),run_id VARCHAR(64),source_message_id BIGINT,"
                    +"reply_to_message_id BIGINT,created_at TIMESTAMP(6),expires_at TIMESTAMP(6),consumed_client_msg_id VARCHAR(128),consumed_message_id BIGINT,consumed_at TIMESTAMP(6))");
            jdbc.execute("CREATE TABLE message_pipeline_clock(id BIGINT PRIMARY KEY,revision BIGINT)");
            jdbc.execute("CREATE TABLE message_read_status(message_id BIGINT,user_id BIGINT,is_read BOOLEAN,PRIMARY KEY(message_id,user_id))");
            jdbc.execute("CREATE TABLE message_delivery_status(message_id BIGINT,chat_id BIGINT,user_id BIGINT,state VARCHAR(20),PRIMARY KEY(message_id,user_id))");
            jdbc.update("INSERT INTO agent_session VALUES(?,7,10)",SESSION);
            jdbc.update("INSERT INTO model_credentials VALUES(42,7,'chat','model-A')");
            jdbc.update("INSERT INTO agent_actors VALUES('7','Synthetic assistant',NULL,TRUE)");
            jdbc.update("INSERT INTO chat_agent_participants VALUES(10,'7')"); jdbc.update("INSERT INTO chat_members VALUES(10,7,0),(10,8,0)");
            jdbc.update("INSERT INTO agent_session_actor_bindings VALUES(?,7,10,'7',42,'model-A',1,TIMESTAMP '2026-12-18 10:00:00')",SESSION);
            jdbc.update("INSERT INTO message_pipeline_clock VALUES(1,0)");
            when(schema.enabled()).thenReturn(true);
            ObjectMapper json=new ObjectMapper().findAndRegisterModules();
            var scope=new ScopeDtos.AuthorizedScope(1,"synthetic-grant",7L,SESSION,RUN,1,1,1,List.of(10L),List.of(),ScopeDtos.TimeRange.unbounded(),
                    AgentScopeService.key(7L,SESSION,1,List.of(10L),List.of(),ScopeDtos.TimeRange.unbounded()));
            var binding=new AgentSessionActorBinding(SESSION,7L,10L,"7",42L,"model-A",1,LocalDateTime.of(2026,12,18,10,0));
            ObjectNode context=json.createObjectNode(); context.put("schemaVersion",1).put("ownerUserId",7).put("sessionId",SESSION).put("runId",RUN)
                    .put("actorType","AGENT").put("actorId","7").put("targetChatId",10).put("actorBindingVersion",1).put("bindingCreatedAt",binding.createdAt().toString())
                    .put("providerId",42).put("modelName","model-A").put("providerAdapter","openai").put("grantId",scope.grantId()).put("scopeKey",scope.scopeKey())
                    .put("scopeBindingVersion",1).put("authorizationVersion",1).put("sessionGeneration",1);
            ObjectNode payload=json.createObjectNode(); payload.put("runId",RUN).put("operationType","REPLY_SUGGEST").put("status","done").put("finishReason","stop")
                    .put("provider","openai").put("model","model-A").put("answer","{\"draft\":\"Canonical synthetic generated reply\",\"alternatives\":[]}");
            payload.set("m3ReplyContext",context); payload.set("scope",json.valueToTree(scope)); payload.putObject("providerRef").put("providerId",42); payload.putArray("toolCalls");
            jdbc.update("INSERT INTO agent_run VALUES(1,7,?,?,'done',CURRENT_TIMESTAMP,?)",SESSION,RUN,payload.toString());
            var session=new AgentSession();session.setUserId(7L);session.setSessionId(SESSION);session.setBoundChatId(10L);
            when(sessions.mustOwn(anyLong(), anyString())).thenThrow(new com.nexus.chat.exception.BusinessException("error.agent.session.not_owned"));
            doReturn(session).when(sessions).mustOwn(7L,SESSION);
            var scopes=mock(AgentScopeService.class); when(scopes.validate(eq(7L),eq(SESSION),eq(RUN),any())).thenAnswer(call->{
                if(!scopeLive || !scope.equals(call.getArgument(3))) throw new IllegalStateException("synthetic scope revoked"); return scope;});
            var providers=mock(AgentProviderService.class); when(providers.resolveForRequest(7L,42L)).thenReturn(Optional.of(new AgentProviderService.ResolvedProvider(
                    42L,"openai","synthetic",null,"model-A","synthetic")));
            var actors=new JdbcAgentParticipantRepository(jdbc); authorizations=spy(new MessageWriteAuthorizationRepository(jdbc));
            var issuer=new MessageWriteAuthorizationService(authorizations,schema,CLOCK);
            resolver=new AgentMessageDraftService(schema,jdbc,actors,issuer,authorizations,sessions,scopes,providers,messages,json,transactions,CLOCK);
            when(messages.findById(anyLong())).thenAnswer(call->jdbc.query("SELECT * FROM messages WHERE id=?",(rs,row)->{
                Message m=new Message();m.setId(rs.getLong("id"));m.setChatId(rs.getLong("chat_id"));long sender=rs.getLong("sender_id");m.setSenderId(rs.wasNull()?null:sender);
                m.setContent(rs.getString("content"));m.setMessageType(Message.MessageType.valueOf(rs.getString("message_type")));m.setFileUrl(rs.getString("file_url"));
                m.setClientRequestId(rs.getString("client_request_id"));m.setClientRequestFingerprint(rs.getString("client_request_fingerprint"));m.setClientMessageId(rs.getString("client_message_id"));
                m.setRevision(rs.getLong("revision"));m.setSequenceNumber(rs.getLong("sequence_number"));m.setCreatedAt(rs.getTimestamp("created_at").toLocalDateTime());return m;
            },call.<Long>getArgument(0)).stream().findFirst());
            when(messages.maxSequence(10L)).thenAnswer(call->jdbc.queryForObject("SELECT COALESCE(MAX(sequence_number),0) FROM messages WHERE chat_id=10",Long.class));
            when(messages.existsByClientMessageId(anyString())).thenAnswer(call->jdbc.queryForObject("SELECT COUNT(*) FROM messages WHERE client_message_id=?",Integer.class,call.getArgument(0))>0);
            when(messages.save(any(Message.class))).thenAnswer(call->{Message m=call.getArgument(0);m.setCreatedAt(LocalDateTime.ofInstant(CLOCK.instant(),ZoneOffset.UTC));
                jdbc.update("INSERT INTO messages(chat_id,sender_id,content,message_type,file_url,client_request_id,client_request_fingerprint,client_message_id,reply_to_message_id,revision,sequence_number,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                        m.getChatId(),m.getSenderId(),m.getContent(),m.getMessageType().name(),m.getFileUrl(),m.getClientRequestId(),m.getClientRequestFingerprint(),m.getClientMessageId(),m.getReplyToMessageId(),m.getRevision(),m.getSequenceNumber(),m.getCreatedAt());
                m.setId(jdbc.queryForObject("SELECT id FROM messages WHERE client_message_id=?",Long.class,m.getClientMessageId()));return m;});
            when(members.existsByChatIdAndUserId(anyLong(),anyLong())).thenAnswer(call->jdbc.queryForObject("SELECT COUNT(*) FROM chat_members WHERE chat_id=? AND user_id=?",Integer.class,call.getArgument(0),call.getArgument(1))==1);
            when(members.findByChatId(10L)).thenAnswer(call->jdbc.query("SELECT user_id,unread_count FROM chat_members WHERE chat_id=10 ORDER BY user_id",(rs,row)->{
                ChatMember member=new ChatMember();member.setChatId(10L);member.setUserId(rs.getLong(1));member.setUnreadCount(rs.getInt(2));return member;}));
            doAnswer(call->{jdbc.update("UPDATE chat_members SET unread_count=unread_count+1 WHERE chat_id=?",call.<Long>getArgument(0));return null;}).when(members).incrementUnreadForAll(anyLong());
            doAnswer(call->{jdbc.update("UPDATE chat_members SET unread_count=unread_count+1 WHERE chat_id=? AND user_id<>?",call.getArgument(0),call.getArgument(1));return null;}).when(members).incrementUnreadForOthers(anyLong(),anyLong());
            when(reads.save(any(MessageReadStatus.class))).thenAnswer(call->{MessageReadStatus r=call.getArgument(0);jdbc.update("INSERT INTO message_read_status VALUES(?,?,?)",r.getMessageId(),r.getUserId(),r.getIsRead());return r;});
            when(reads.findByMessageId(anyLong())).thenAnswer(call->jdbc.query("SELECT * FROM message_read_status WHERE message_id=?",(rs,row)->{
                MessageReadStatus r=new MessageReadStatus();r.setMessageId(rs.getLong(1));r.setUserId(rs.getLong(2));r.setIsRead(rs.getBoolean(3));return r;},call.<Long>getArgument(0)));
            when(deliveries.save(any(MessageDeliveryStatus.class))).thenAnswer(call->{MessageDeliveryStatus d=call.getArgument(0);jdbc.update("INSERT INTO message_delivery_status VALUES(?,?,?,?)",d.getMessageId(),d.getChatId(),d.getUserId(),d.getState().name());return d;});
            when(deliveries.findByMessageId(anyLong())).thenReturn(List.of());
            var chats=mock(ChatRepository.class);var chat=new Chat();chat.setId(10L);chat.setType(Chat.ChatType.group);when(chats.findById(10L)).thenReturn(Optional.of(chat));
            var relay=mock(RedisMessageRelay.class);doAnswer(call->{events.add(new Event(call.getArgument(0),call.getArgument(1),call.getArgument(2)));return null;}).when(relay).sendToUser(anyLong(),anyString(),any());
            var publication=new MessagePublicationService(relay,mock(RedisCacheService.class),mock(PresenceService.class),members);ReflectionTestUtils.setField(publication,"reads",reads);
            messagesService=new MessageService(messages,mock(UserRepository.class),members,reads,mock(FileUploadRepository.class),mock(MessageSequenceService.class),
                    mock(MessageReactionRepository.class),deliveries,mock(MessageEditHistoryRepository.class),mock(FileAccessService.class),new MessageRevisionService(jdbc),publication,chats);
            ReflectionTestUtils.setField(messagesService,"participantSchema",schema);ReflectionTestUtils.setField(messagesService,"authorMetadata",new JdbcMessageAuthorMetadataRepository(jdbc));
            ReflectionTestUtils.setField(messagesService,"agentParticipants",actors);ReflectionTestUtils.setField(messagesService,"messageDrafts",resolver);ReflectionTestUtils.setField(messagesService,"writeAuthorizations",issuer);
        }
        com.nexus.chat.controller.agent.AgentController controller() throws Exception {
            var jwt = mock(com.nexus.chat.security.JwtTokenProvider.class);
            when(jwt.getUserIdFromToken("synthetic-7")).thenReturn(7L);
            when(jwt.getUserIdFromToken("synthetic-8")).thenReturn(8L);
            var controller = new com.nexus.chat.controller.agent.AgentController(
                    mock(com.nexus.chat.service.agent.AgentGatewayService.class), jwt, members, messages,
                    mock(com.nexus.chat.service.agent.memory.AgentMemoryService.class), sessions,
                    mock(com.nexus.chat.service.agent.AgentRunService.class), mock(com.nexus.chat.service.agent.AgentWorkspaceService.class));
            // Actual Spring transaction boundary: resolver preparation is outside the sole submit transaction.
            var writer = new org.springframework.transaction.interceptor.TransactionProxyFactoryBean();
            writer.setTarget(messagesService); writer.setProxyTargetClass(true); writer.setTransactionManager(transactions);
            var attributes = new java.util.Properties(); attributes.setProperty("submit", "PROPAGATION_REQUIRED,ISOLATION_READ_COMMITTED");
            writer.setTransactionAttributes(attributes); writer.afterPropertiesSet();
            ReflectionTestUtils.setField(controller, "messageDrafts", resolver);
            ReflectionTestUtils.setField(controller, "messageService", writer.getObject());
            return controller;
        }
        AgentMessageDraftService.WriteGrant grant(String client) {var issued=resolver.resolveGenerated(SESSION,RUN);return resolver.prepareConfirmation(SESSION,RUN,issued.authorizationId(),client);}
        int count(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);}
        long clock(){return jdbc.queryForObject("SELECT revision FROM message_pipeline_clock WHERE id=1",Long.class);}
        String state(){return jdbc.queryForObject("SELECT state FROM message_write_authorizations",String.class);}
        void assertRolledBack(){assertEquals(0,count("messages"));assertEquals(0,count("message_author_metadata"));assertEquals(0,count("message_read_status"));
            assertEquals(0,count("message_delivery_status"));assertEquals(0,clock());assertEquals("DRAFT",state());assertTrue(events.isEmpty());
            assertEquals(List.of(0L,0L),jdbc.query("SELECT unread_count FROM chat_members ORDER BY user_id",(rs,row)->rs.getLong(1)));}
        @Override public void close(){jdbc.execute("SHUTDOWN");}
    }
}
