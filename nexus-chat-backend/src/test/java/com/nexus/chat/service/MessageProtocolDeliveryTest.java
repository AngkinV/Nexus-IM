package com.nexus.chat.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.MessageProtocol;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.MessageReadStatusRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.simp.user.SimpSession;
import org.springframework.messaging.simp.user.SimpSubscription;
import org.springframework.messaging.simp.user.SimpUser;
import org.springframework.messaging.simp.user.SimpUserRegistry;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.socket.messaging.SessionSubscribeEvent;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** SOURCE ONLY / NOT RUN. Real relay/publication/cache code, Mock Redis/broker/auth boundaries; no resources started. */
class MessageProtocolDeliveryTest {
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());
    private static final String AGENT = "{\"type\":\"CHAT_MESSAGE\",\"payload\":{\"id\":100,\"chatId\":10,\"senderId\":null,\"author\":{\"type\":\"AGENT\",\"id\":\"nexus-assistant\"},\"content\":\"draft\"}}";
    private static final String USER = "{\"type\":\"CHAT_MESSAGE\",\"payload\":{\"id\":101,\"chatId\":10,\"senderId\":7,\"content\":\"human\"}}";
    private static final String USER_ACK = "{\"type\":\"MESSAGE_ACK\",\"payload\":{\"clientMsgId\":\"user-1\",\"serverMsgId\":101,\"chatId\":10,\"sequenceNumber\":1}}";

    @AfterEach
    void clearSyntheticCommitBoundary() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization();
    }

    @Test
    void legacyAndTypedClientSessionsShareUserEventsButOnlyTypedReceiveAgent() throws Exception {
        Fixture fixture = new Fixture();
        fixture.local(7L, false);
        fixture.relay.sendToUser(7L, MessageProtocol.legacyDestination(7L), USER);
        assertEquals(MessageProtocol.legacyDestination(7L), fixture.deliveries.get(0).destination());
        fixture.deliveries.clear();
        fixture.relay.sendToUser(7L, MessageProtocol.legacyDestination(7L), AGENT);
        assertTrue(fixture.deliveries.isEmpty());
        assertEquals(List.of(AGENT), new ArrayList<>(fixture.queue(7L)));
        assertEquals("TYPED_AUTHOR_V1", JSON.readTree(fixture.broadcasts.get(0)).get("protocol").asText());
        assertEquals(MessageProtocol.typedDestination(7L), JSON.readTree(fixture.broadcasts.get(0)).get("destination").asText());
        assertTrue(fixture.cache.drainOfflineQueue(7L).isEmpty());
        assertEquals(1, fixture.queue(7L).size());
        fixture.local(7L, true);
        fixture.relay.flushTypedOfflineQueue(7L);
        assertEquals(1, fixture.deliveries.size());
        assertEquals(MessageProtocol.typedDestination(7L), fixture.deliveries.get(0).destination());
        assertTrue(fixture.queue(7L).isEmpty());
        assertNoAgentOnLegacy(fixture.deliveries);
        verify(fixture.redis, atLeastOnce()).expire("offline:7", 7, TimeUnit.DAYS);
    }

    @Test
    void defaultCachedFlushKeepsAgentNestedReplyUnknownAndMalformedRowsWithoutDeletingList() throws Exception {
        Fixture fixture = new Fixture();
        String nested = "{\"type\":\"CHAT_MESSAGE\",\"payload\":{\"senderId\":7,\"author\":{\"type\":\"USER\",\"id\":\"7\"},\"replyToMessage\":{\"senderId\":null,\"author\":{\"type\":\"AGENT\",\"id\":\"nexus-assistant\"}}}}";
        String unknown = "{\"type\":\"CHAT_MESSAGE\",\"payload\":{\"senderId\":7,\"author\":null}}";
        fixture.queue(7L).addAll(List.of(USER, AGENT, USER_ACK, nested, unknown, "{broken"));
        assertEquals(List.of(USER, USER_ACK), fixture.cache.drainOfflineQueue(7L));
        assertEquals(List.of(AGENT, nested, unknown, "{broken"), new ArrayList<>(fixture.queue(7L)));
        assertEquals(List.of(AGENT, nested, unknown), fixture.cache.peekOfflineMessages(7L, MessageProtocol.TYPED_AUTHOR_V1));
        verify(fixture.lists, never()).leftPop(anyString());
        verify(fixture.redis, never()).delete(anyString());
        verify(fixture.redis, never()).expire(anyString(), anyLong(), any(TimeUnit.class));
    }

    @Test
    void typedSubscriptionFlushRequiresBoundProtocolUidAndStillAnEligibleSubscription() {
        Fixture fixture = new Fixture();
        fixture.queue(7L).add(AGENT);
        fixture.local(7L, true);
        fixture.relay.typedSubscriptionReady(subscription(MessageProtocol.LEGACY_USER, 7L, MessageProtocol.typedDestination(7L)));
        fixture.relay.typedSubscriptionReady(subscription(MessageProtocol.TYPED_AUTHOR_V1, 7L, MessageProtocol.typedDestination(8L)));
        assertTrue(fixture.deliveries.isEmpty());
        assertEquals(1, fixture.queue(7L).size());
        fixture.local(7L, false);
        fixture.relay.typedSubscriptionReady(subscription(MessageProtocol.TYPED_AUTHOR_V1, 7L, MessageProtocol.typedDestination(7L)));
        assertEquals(1, fixture.queue(7L).size());
        fixture.local(7L, true);
        fixture.relay.typedSubscriptionReady(subscription(MessageProtocol.TYPED_AUTHOR_V1, 7L, MessageProtocol.typedDestination(7L)));
        assertEquals(1, fixture.deliveries.size());
        assertTrue(fixture.queue(7L).isEmpty());
    }

    @Test
    void expiryRevocationAndBrokerFailureNeverFlushTypedFramesToLegacy() {
        Fixture revoked = new Fixture();
        revoked.queue(7L).add(AGENT);
        revoked.local(7L, true);
        when(revoked.sessions.enforced()).thenReturn(true);
        when(revoked.sessions.isSessionAuthorized(anyString())).thenReturn(false);
        revoked.relay.flushTypedOfflineQueue(7L);
        assertTrue(revoked.deliveries.isEmpty());
        assertEquals(1, revoked.queue(7L).size());
        Fixture failed = new Fixture();
        failed.local(7L, true);
        failed.queue(7L).add(AGENT);
        doThrow(new IllegalStateException("synthetic broker failure")).when(failed.template)
                .convertAndSend(eq(MessageProtocol.typedDestination(7L)), any(Object.class));
        assertThrows(IllegalStateException.class, () -> failed.relay.flushTypedOfflineQueue(7L));
        assertEquals(1, failed.queue(7L).size());
        assertTrue(failed.deliveries.isEmpty());
        verify(failed.lists, never()).remove(anyString(), anyLong(), any());
    }

    @Test
    void sessionLostDuringFlushKeepsRemainingTypedRowsAndNeverFallsBack() throws Exception {
        Fixture fixture = new Fixture();
        fixture.local(7L, true);
        String next = AGENT.replace("100", "102");
        fixture.queue(7L).addAll(List.of(AGENT, next, USER));
        doAnswer(call -> {
            fixture.deliveries.add(new Delivery(call.getArgument(0), call.getArgument(1)));
            fixture.local(7L, false);
            return null;
        }).when(fixture.template).convertAndSend(anyString(), any(Object.class));
        fixture.relay.flushTypedOfflineQueue(7L);
        assertEquals(1, fixture.deliveries.size());
        assertEquals(List.of(next, USER), new ArrayList<>(fixture.queue(7L)));
        assertNoAgentOnLegacy(fixture.deliveries);
    }

    @Test
    void redisMissingOrLegacyProtocolMetadataCannotDowngradeAgentOrCrossRecipient() throws Exception {
        Fixture fixture = new Fixture();
        fixture.local(7L, false);
        fixture.queue(7L).add(AGENT);
        RedisMessageRelay.RelayMessage envelope = new RedisMessageRelay.RelayMessage();
        envelope.setOriginInstance("another-node");
        envelope.setTargetUserId(7L);
        envelope.setDestination(MessageProtocol.legacyDestination(8L));
        envelope.setPayload(AGENT);
        envelope.setProtocol(MessageProtocol.LEGACY_USER);
        fixture.relay.onMessage(redis(JSON.writeValueAsString(envelope)), null);
        assertTrue(fixture.deliveries.isEmpty());
        assertEquals(1, fixture.queue(7L).size());
        fixture.local(7L, true);
        fixture.relay.onMessage(redis(JSON.writeValueAsString(envelope)), null);
        assertEquals(MessageProtocol.typedDestination(7L), fixture.deliveries.get(0).destination());
        assertTrue(fixture.queue(7L).isEmpty());
        envelope.setProtocol(null);
        fixture.relay.onMessage(redis(JSON.writeValueAsString(envelope)), null);
        assertNoAgentOnLegacy(fixture.deliveries);
        int delivered = fixture.deliveries.size();
        String invalid = JSON.writeValueAsString(envelope).replace("\"payload\":", "\"protocol\":\"UNKNOWN\",\"payload\":");
        fixture.relay.onMessage(redis(invalid), null);
        assertEquals(delivered, fixture.deliveries.size());
    }

    @Test
    void trustedLogoutControlCannotSmuggleAgentDataOntoLegacyDestination() throws Exception {
        Fixture fixture = new Fixture();
        fixture.local(7L, false);
        RedisMessageRelay.RelayMessage envelope = new RedisMessageRelay.RelayMessage();
        envelope.setOriginInstance("another-node"); envelope.setTargetUserId(7L);
        envelope.setDestination(MessageProtocol.legacyDestination(7L));
        envelope.setKind("logout_notice"); envelope.setPayload(AGENT);
        fixture.relay.onMessage(redis(JSON.writeValueAsString(envelope)), null);
        assertTrue(fixture.deliveries.isEmpty());
        assertThrows(IllegalArgumentException.class, () -> fixture.relay.sendLogoutNotice(7L,
                MessageProtocol.legacyDestination(7L), new WebSocketMessage(WebSocketMessage.MessageType.CHAT_MESSAGE,
                        Map.of("author", ActorRef.agent("nexus-assistant")))));
        WebSocketMessage notice = new WebSocketMessage(WebSocketMessage.MessageType.FORCE_LOGOUT,
                Map.of("sessionTokens", List.of("fixture-login"), "reason", "logout"));
        fixture.relay.sendLogoutNotice(7L, MessageProtocol.legacyDestination(7L), notice);
        verify(fixture.template).convertAndSend(eq(MessageProtocol.legacyDestination(7L)), same(notice), anyMap());
        assertEquals("logout_notice", JSON.readTree(fixture.broadcasts.get(0)).get("kind").asText());
    }

    @Test
    void userBroadcastKeepsOldEnvelopeAndDestination() throws Exception {
        Fixture fixture = new Fixture();
        fixture.relay.sendToUser(7L, MessageProtocol.legacyDestination(7L), USER_ACK);
        JsonNode envelope = JSON.readTree(fixture.broadcasts.get(0));
        assertFalse(envelope.has("protocol"));
        assertEquals(MessageProtocol.legacyDestination(7L), envelope.get("destination").asText());
        assertTrue(fixture.queue(7L).isEmpty());
    }

    @Test
    void agentEventAndAckWaitForCommitAndDoNotInferCapabilityFromOnlinePresence() throws Exception {
        Fixture fixture = new Fixture();
        fixture.local(7L, false);
        fixture.local(8L, false);
        when(fixture.presence.isUserOnline(anyLong())).thenReturn(true);
        TransactionSynchronizationManager.initSynchronization();
        fixture.publication.sent(agentDto(), false);
        assertTrue(fixture.deliveries.isEmpty());
        assertTrue(fixture.offline.isEmpty());
        assertTrue(fixture.broadcasts.isEmpty());
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        assertTrue(fixture.deliveries.isEmpty());
        assertEquals(2, fixture.queue(7L).size()); // ACK + viewer-specific CHAT_MESSAGE
        assertEquals(1, fixture.queue(8L).size());
        verify(fixture.presence, never()).isUserOnline(anyLong());
        assertTrue(fixture.cache.drainOfflineQueue(7L).isEmpty());
        fixture.local(7L, true);
        fixture.relay.typedSubscriptionReady(subscription(MessageProtocol.TYPED_AUTHOR_V1, 7L, MessageProtocol.typedDestination(7L)));
        assertEquals(2, fixture.deliveries.size());
        assertNoAgentOnLegacy(fixture.deliveries);
        assertEquals(Set.of("CHAT_MESSAGE", "MESSAGE_ACK"), fixture.deliveries.stream()
                .map(delivery -> { try { return tree(delivery.payload()).get("type").asText(); } catch (Exception invalid) { throw new AssertionError(invalid); } })
                .collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void rollbackProducesNoAgentQueueOrEventAndUserPublicationStaysLegacy() throws Exception {
        Fixture rollback = new Fixture();
        rollback.local(7L, true);
        TransactionSynchronizationManager.initSynchronization();
        rollback.publication.sent(agentDto(), true);
        for (TransactionSynchronization callback : TransactionSynchronizationManager.getSynchronizations())
            callback.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertTrue(rollback.deliveries.isEmpty());
        assertTrue(rollback.offline.isEmpty());
        assertTrue(rollback.broadcasts.isEmpty());
        TransactionSynchronizationManager.clearSynchronization();
        Fixture human = new Fixture();
        human.local(7L, false);
        human.local(8L, true);
        when(human.presence.isUserOnline(anyLong())).thenReturn(true);
        MessageDTO dto = agentDto();
        dto.setAuthor(ActorRef.user(7L));
        dto.setSenderId(7L);
        human.publication.sent(dto, false);
        assertEquals(3, human.deliveries.size());
        assertTrue(human.deliveries.stream().allMatch(delivery -> delivery.destination().endsWith(".messages")));
        assertTrue(human.offline.isEmpty());
        assertNoAgentOnLegacy(human.deliveries);
    }

    private static MessageDTO agentDto() {
        MessageDTO dto = new MessageDTO();
        dto.setId(100L); dto.setChatId(10L); dto.setSenderId(null);
        dto.setAuthor(ActorRef.agent("nexus-assistant")); dto.setInvokingUserId(7L);
        dto.setContent("draft"); dto.setMessageType(com.nexus.chat.model.Message.MessageType.text);
        dto.setClientMsgId("agent-1"); dto.setSequenceNumber(1L);
        return dto;
    }

    private static SessionSubscribeEvent subscription(MessageProtocol protocol, Long userId, String destination) {
        String session = "typed-" + userId;
        Map<String, Object> attributes = new HashMap<>();
        protocol.bind(attributes, userId, session); // Synthetic already-authenticated server attributes, not native client headers.
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
        accessor.setSessionAttributes(attributes); accessor.setSessionId(session);
        accessor.setUser(() -> userId.toString()); accessor.setDestination(destination);
        accessor.setLeaveMutable(true);
        return new SessionSubscribeEvent(MessageProtocolDeliveryTest.class,
                MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders()), accessor.getUser());
    }

    private static org.springframework.data.redis.connection.Message redis(String body) {
        var message = mock(org.springframework.data.redis.connection.Message.class);
        when(message.getBody()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        return message;
    }

    private static JsonNode tree(Object payload) throws Exception {
        return payload instanceof String json ? JSON.readTree(json) : JSON.valueToTree(payload);
    }

    private static void assertNoAgentOnLegacy(List<Delivery> deliveries) throws Exception {
        for (Delivery delivery : deliveries) {
            if (MessageProtocol.minimumFor(tree(delivery.payload())) == MessageProtocol.TYPED_AUTHOR_V1)
                assertTrue(delivery.destination().endsWith(".messages.typed-author-v1"), delivery.destination());
        }
    }

    private record Delivery(String destination, Object payload) { }

    private static final class Fixture {
        private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked") private final ListOperations<String, String> lists = mock(ListOperations.class);
        @SuppressWarnings("unchecked") private final RedisTemplate<String, Object> objects = mock(RedisTemplate.class);
        private final SimpMessagingTemplate template = mock(SimpMessagingTemplate.class);
        private final SimpUserRegistry registry = mock(SimpUserRegistry.class);
        private final WebSocketSessionRegistry sessions = mock(WebSocketSessionRegistry.class);
        private final PresenceService presence = mock(PresenceService.class);
        private final ChatMemberRepository members = mock(ChatMemberRepository.class);
        private final Map<String, Deque<String>> offline = new HashMap<>();
        private final Map<String, SimpUser> users = new HashMap<>();
        private final List<Delivery> deliveries = new ArrayList<>();
        private final List<String> broadcasts = new ArrayList<>();
        private final RedisCacheService cache;
        private final RedisMessageRelay relay;
        private final MessagePublicationService publication;

        private Fixture() {
            when(redis.opsForList()).thenReturn(lists);
            when(lists.range(anyString(), eq(0L), eq(-1L))).thenAnswer(call ->
                    new ArrayList<>(offline.getOrDefault(call.getArgument(0), new ArrayDeque<>())));
            when(lists.rightPush(anyString(), anyString())).thenAnswer(call -> {
                Deque<String> queue = offline.computeIfAbsent(call.getArgument(0), ignored -> new ArrayDeque<>());
                queue.addLast(call.getArgument(1)); return (long) queue.size();
            });
            when(lists.remove(anyString(), eq(1L), any())).thenAnswer(call -> {
                Deque<String> queue = offline.get(call.getArgument(0));
                return queue != null && queue.removeFirstOccurrence(call.getArgument(2)) ? 1L : 0L;
            });
            when(redis.expire(anyString(), anyLong(), any(TimeUnit.class))).thenReturn(true);
            doAnswer(call -> { broadcasts.add(call.getArgument(1)); return 1L; })
                    .when(redis).convertAndSend(eq("ws:broadcast"), any());
            doAnswer(call -> { deliveries.add(new Delivery(call.getArgument(0), call.getArgument(1))); return null; })
                    .when(template).convertAndSend(anyString(), any(Object.class));
            when(registry.getUser(anyString())).thenAnswer(call -> users.get(call.getArgument(0)));
            cache = new RedisCacheService(objects, redis);
            relay = new RedisMessageRelay(mock(RedisMessageListenerContainer.class), cache, template, registry, sessions);
            publication = new MessagePublicationService(relay, cache, presence, members);
            MessageReadStatusRepository reads = mock(MessageReadStatusRepository.class);
            when(reads.findByMessageId(anyLong())).thenReturn(List.of());
            ReflectionTestUtils.setField(publication, "reads", reads);
            ChatMember first = new ChatMember(); first.setUserId(7L);
            ChatMember second = new ChatMember(); second.setUserId(8L);
            when(members.findByChatId(10L)).thenReturn(List.of(first, second));
        }

        private Deque<String> queue(Long userId) { return offline.computeIfAbsent("offline:" + userId, ignored -> new ArrayDeque<>()); }

        private void local(Long userId, boolean typed) {
            SimpUser user = mock(SimpUser.class);
            SimpSession legacy = session(userId, "legacy-" + userId, MessageProtocol.legacyDestination(userId));
            if (typed) {
                SimpSession modern = session(userId, "typed-" + userId, MessageProtocol.typedDestination(userId));
                when(user.getSessions()).thenReturn(Set.of(legacy, modern));
            } else when(user.getSessions()).thenReturn(Set.of(legacy));
            users.put(userId.toString(), user);
        }

        private SimpSession session(Long userId, String id, String destination) {
            SimpSession session = mock(SimpSession.class);
            SimpSubscription subscription = mock(SimpSubscription.class);
            when(session.getId()).thenReturn(id);
            when(subscription.getDestination()).thenReturn(destination);
            when(session.getSubscriptions()).thenReturn(Set.of(subscription));
            return session;
        }
    }
}
