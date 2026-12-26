package com.nexus.chat.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.model.MessageProtocol;
import com.nexus.chat.util.TrustedLogoutNotice;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.annotation.PostConstruct;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.user.SimpUserRegistry;
import org.springframework.messaging.simp.user.SimpUser;
import org.springframework.messaging.simp.user.SimpSession;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.socket.messaging.SessionSubscribeEvent;
import org.springframework.stereotype.Service;

import java.security.Principal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/**
 * Existing Redis Pub/Sub relay for multi-instance WebSocket notifications.
 * USER frames keep their old destinations; typed-author frames use a protected UID-scoped lane
 * and only an authenticated typed subscription permits local delivery/queued-frame removal.
 * This remains best-effort notification + the existing seven-day Redis queue, not a durable
 * outbox, an end-to-end delivery receipt, presence-derived capability or an AGENT write path.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RedisMessageRelay implements MessageListener {

    private final RedisMessageListenerContainer listenerContainer;
    private final RedisCacheService redisCacheService;
    private final SimpMessagingTemplate messagingTemplate;
    private final SimpUserRegistry userRegistry;
    private final WebSocketSessionRegistry sessionRegistry;

    private static final String BROADCAST_CHANNEL = "ws:broadcast";
    private final String instanceId = UUID.randomUUID().toString().substring(0, 8);
    private final ObjectMapper eventMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @PostConstruct
    public void init() {
        listenerContainer.addMessageListener(this, new ChannelTopic(BROADCAST_CHANNEL));
        log.info("[Relay] Instance {} subscribed to Redis channel: {}", instanceId, BROADCAST_CHANNEL);
    }

    /**
     * Broadcast a WebSocket message to all instances via Redis Pub/Sub.
     * Called when the origin instance cannot deliver locally.
     *
     * @param targetUserId  the target user ID
     * @param destination   the STOMP destination (e.g., /topic/user.123.messages)
     * @param payload       the JSON payload string
     */
    public void broadcast(Long targetUserId, String destination, Object payload) {
        String json = eventJson(payload);
        MessageProtocol protocol = requiredProtocol(targetUserId, destination, json);
        if (protocol == MessageProtocol.TYPED_AUTHOR_V1) {
            queueTyped(targetUserId, json);
            destination = MessageProtocol.typedDestination(targetUserId);
        }
        publishData(targetUserId, destination, json, protocol);
    }

    /** Same relay and Redis channel. USER delivery keeps its destination; typed events never use that route. */
    public void sendToUser(Long targetUserId, String destination, Object payload) {
        String json = eventJson(payload);
        MessageProtocol protocol = requiredProtocol(targetUserId, destination, json);
        if (protocol == MessageProtocol.TYPED_AUTHOR_V1) {
            // Presence cannot tell whether any connected device understands typed authors.
            // Retain in the EXISTING queue before attempting typed-only delivery, including AGENT ACKs.
            queueTyped(targetUserId, json);
            try { deliverTypedLocally(targetUserId, json); }
            finally { publishData(targetUserId, MessageProtocol.typedDestination(targetUserId), json, protocol); }
            return;
        }
        if (userRegistry.getUser(String.valueOf(targetUserId)) != null) messagingTemplate.convertAndSend(destination, payload);
        else publishData(targetUserId, destination, json, protocol);
    }

    private String eventJson(Object payload) {
        try {
            String json = payload instanceof String text ? text : eventMapper.writeValueAsString(payload);
            MessageProtocol.minimumFor(eventMapper.readTree(json));
            return json;
        } catch (JsonProcessingException invalid) { throw new IllegalArgumentException("Structured relay event required", invalid); }
    }

    private MessageProtocol requiredProtocol(Long userId, String destination, String json) {
        try {
            MessageProtocol minimum = MessageProtocol.minimumFor(eventMapper.readTree(json));
            return MessageProtocol.typedDestination(userId).equals(destination) ? MessageProtocol.TYPED_AUTHOR_V1 : minimum;
        } catch (JsonProcessingException invalid) { throw new IllegalArgumentException("Structured relay event required", invalid); }
    }

    private void publishData(Long userId, String destination, String json, MessageProtocol protocol) {
        try {
            RelayMessage relay = new RelayMessage();
            relay.setOriginInstance(instanceId);
            relay.setTargetUserId(userId);
            relay.setDestination(destination);
            relay.setPayload(json);
            // Leave USER wire shape unchanged for old nodes. An unknown typed enum fails deserialization closed.
            if (protocol == MessageProtocol.TYPED_AUTHOR_V1) relay.setProtocol(protocol);
            redisCacheService.publishMessage(BROADCAST_CHANNEL, eventMapper.writeValueAsString(relay));
        } catch (JsonProcessingException invalid) { log.warn("[Relay] Could not serialize message protocol"); }
    }

    private void queueTyped(Long userId, String json) {
        try { redisCacheService.queueOfflineEventJson(userId, json); }
        catch (RuntimeException unavailable) { log.warn("[Relay] Typed offline queue unavailable for {}", userId); }
    }

    /** The protected subscription is proof of CONNECT negotiation, never a presence/user-online heuristic. */
    private boolean hasTypedSubscription(Long userId) {
        SimpUser user = userRegistry.getUser(String.valueOf(userId));
        if (user == null) return false;
        String destination = MessageProtocol.typedDestination(userId);
        for (SimpSession session : user.getSessions()) {
            if (sessionRegistry.enforced() && !sessionRegistry.isSessionAuthorized(session.getId())) continue;
            if (session.getSubscriptions().stream().anyMatch(subscription -> destination.equals(subscription.getDestination()))) return true;
        }
        return false;
    }

    private boolean deliverTypedLocally(Long userId, String json) {
        if (!hasTypedSubscription(userId)) return false;
        messagingTemplate.convertAndSend(MessageProtocol.typedDestination(userId), json);
        try { redisCacheService.removeOfflineEventJson(userId, json); }
        catch (RuntimeException unavailable) { log.warn("[Relay] Retained typed queued notification for {}", userId); }
        return true; // Broker acceptance only, not a durable delivery receipt.
    }

    /** A trusted server notice is the only frame allowed through after a login session is revoked. */
    public void sendLogoutNotice(Long targetUserId, String destination, WebSocketMessage payload) {
        if (!logoutPayload(eventJson(payload))) throw new IllegalArgumentException("Only USER-compatible FORCE_LOGOUT is a trusted notice");
        if (userRegistry.getUser(String.valueOf(targetUserId)) != null) {
            messagingTemplate.convertAndSend(destination, payload, TrustedLogoutNotice.headers());
        }
        publishControl("logout_notice", targetUserId, destination, payload, null, null);
    }

    private boolean logoutPayload(String json) {
        try {
            var payload = eventMapper.readTree(json);
            return payload != null && payload.isObject() && "FORCE_LOGOUT".equals(payload.path("type").asText())
                    && MessageProtocol.minimumFor(payload) == MessageProtocol.LEGACY_USER;
        } catch (JsonProcessingException | IllegalArgumentException invalid) { return false; }
    }

    /** Always broadcast revocation, even when this instance also has a local connection. */
    public void revokeSessions(Long targetUserId, List<String> tokens, String reason) {
        sessionRegistry.closeLoginSessions(targetUserId, tokens, reason);
        publishControl("session_revocation", targetUserId, null, null, tokens, reason);
    }

    private void publishControl(String kind, Long userId, String destination, Object payload,
                                List<String> tokens, String reason) {
        try {
            ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
            RelayMessage relay = new RelayMessage();
            relay.setOriginInstance(instanceId);
            relay.setTargetUserId(userId);
            relay.setKind(kind);
            relay.setDestination(destination);
            if (payload != null) relay.setPayload(mapper.writeValueAsString(payload));
            relay.setSessionTokens(tokens);
            relay.setReason(reason);
            redisCacheService.publishMessage(BROADCAST_CHANNEL, mapper.writeValueAsString(relay));
        } catch (RuntimeException | JsonProcessingException unavailable) {
            log.warn("[Relay] Could not publish a session control ({})", unavailable.getClass().getSimpleName());
        }
    }

    /**
     * Redis message listener callback.
     * Called when any instance publishes to ws:broadcast.
     */
    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            ObjectMapper mapper = new ObjectMapper();
            mapper.registerModule(new JavaTimeModule());

            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            RelayMessage relayMsg = mapper.readValue(body, RelayMessage.class);

            // Skip messages from this instance (already delivered locally)
            if (instanceId.equals(relayMsg.getOriginInstance())) {
                return;
            }

            if ("session_revocation".equals(relayMsg.getKind())) {
                sessionRegistry.closeLoginSessions(relayMsg.getTargetUserId(), relayMsg.getSessionTokens(), relayMsg.getReason());
                return;
            }
            if ("logout_notice".equals(relayMsg.getKind())) {
                if (!logoutPayload(relayMsg.getPayload())) return;
                if (userRegistry.getUser(String.valueOf(relayMsg.getTargetUserId())) != null) {
                    messagingTemplate.convertAndSend(relayMsg.getDestination(), relayMsg.getPayload(), TrustedLogoutNotice.headers());
                }
                return;
            }

            // Re-inspect the actual payload: missing/legacy Redis metadata can never downgrade an AGENT DTO.
            MessageProtocol minimum = requiredProtocol(relayMsg.getTargetUserId(), relayMsg.getDestination(), relayMsg.getPayload());
            if (minimum == MessageProtocol.TYPED_AUTHOR_V1 || relayMsg.getProtocol() == MessageProtocol.TYPED_AUTHOR_V1) {
                deliverTypedLocally(relayMsg.getTargetUserId(), relayMsg.getPayload());
                return;
            }
            String userIdStr = String.valueOf(relayMsg.getTargetUserId());
            if (userRegistry.getUser(userIdStr) != null) {
                messagingTemplate.convertAndSend(relayMsg.getDestination(), relayMsg.getPayload());
                log.debug("[Relay] Delivered relayed message to user {} on instance {}", relayMsg.getTargetUserId(), instanceId);
            }
        } catch (Exception e) {
            log.error("[Relay] Failed to process relayed message ({})", e.getClass().getSimpleName());
        }
    }

    /** Keep legacy reconnect flushes USER-only; typed queued frames use this authenticated subscription path. */
    @EventListener
    @Order(Ordered.LOWEST_PRECEDENCE)
    public void typedSubscriptionReady(SessionSubscribeEvent event) {
        StompHeaderAccessor accessor = StompHeaderAccessor.wrap(event.getMessage());
        Principal user = event.getUser() == null ? accessor.getUser() : event.getUser();
        try {
            if (accessor.getCommand() != StompCommand.SUBSCRIBE
                    || MessageProtocol.authenticated(accessor.getSessionAttributes(), user, accessor.getSessionId()) != MessageProtocol.TYPED_AUTHOR_V1) return;
            Long userId = Long.valueOf(user.getName());
            if (!userId.toString().equals(user.getName()) || !MessageProtocol.typedDestination(userId).equals(accessor.getDestination())) return;
            flushTypedOfflineQueue(userId);
        } catch (RuntimeException unavailable) { log.warn("[Relay] Typed subscription flush unavailable"); }
    }

    void flushTypedOfflineQueue(Long userId) {
        if (!hasTypedSubscription(userId)) return;
        for (String json : redisCacheService.peekOfflineMessages(userId, MessageProtocol.TYPED_AUTHOR_V1)) {
            // A disconnect/revocation during a flush never falls back to the legacy destination or removes unsent rows.
            if (!deliverTypedLocally(userId, json)) break;
        }
    }

    public String getInstanceId() {
        return instanceId;
    }

    /**
     * Internal DTO for messages relayed via Redis Pub/Sub.
     */
    @Data
    public static class RelayMessage {
        private String originInstance;
        private Long targetUserId;
        private String destination;
        private String payload;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private MessageProtocol protocol;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String kind;
        @lombok.ToString.Exclude
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private List<String> sessionTokens;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String reason;
    }
}
