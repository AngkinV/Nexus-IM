package com.nexus.chat.service;

import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.model.MessageProtocol;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Slf4j
@Service
public class RedisCacheService {

    private final RedisTemplate<String, Object> redisTemplate;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;

    // Key prefixes
    private static final String PRESENCE_PREFIX = "presence:";
    private static final String PRESENCE_SESSIONS_PREFIX = "presence:sessions:";
    private static final String PRESENCE_ONLINE_SET = "presence:online";
    private static final String USER_PROFILE_PREFIX = "user:profile:";
    private static final String USER_CONTACTS_PREFIX = "user:contacts:";
    private static final String USER_CHATLIST_PREFIX = "user:chatlist:";
    private static final String CHAT_MEMBERS_PREFIX = "chat:members:";
    private static final String CHAT_LAST_MSG_PREFIX = "chat:lastmsg:";
    private static final String UNREAD_PREFIX = "user:unread:";
    private static final String TYPING_PREFIX = "chat:typing:";
    private static final String OFFLINE_QUEUE_PREFIX = "offline:";
    private static final String CHAT_SEQ_PREFIX = "chat:seq:";
    private static final String WS_SESSIONS_PREFIX = "ws:sessions:";
    private static final String PENDING_REQS_PREFIX = "user:pendingreqs:";

    // Online-time accounting (driven by the 30s presence heartbeat)
    private static final String ONLINE_TOTAL_PREFIX = "online:sec:total:"; // online:sec:total:{userId}
    private static final String ONLINE_DAY_PREFIX = "online:sec:";         // online:sec:{userId}:{yyyyMMdd}
    private static final String ONLINE_TICK_PREFIX = "online:tick:";       // online:tick:{userId}
    private static final long ONLINE_HEARTBEAT_SECONDS = 30L;
    private static final long ONLINE_TICK_TTL_SECONDS = 28L;
    private static final DateTimeFormatter ONLINE_DAY_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    public RedisCacheService(RedisTemplate<String, Object> redisTemplate,
                             StringRedisTemplate stringRedisTemplate) {
        this.redisTemplate = redisTemplate;
        this.stringRedisTemplate = stringRedisTemplate;
        this.objectMapper = new ObjectMapper();
        this.objectMapper.registerModule(new JavaTimeModule());
    }

    // ==================== Presence Management ====================

    public void setUserOnline(Long userId, String sessionId, String instanceId) {
        String presenceKey = PRESENCE_PREFIX + userId;
        String sessionsKey = PRESENCE_SESSIONS_PREFIX + userId;

        stringRedisTemplate.opsForSet().add(sessionsKey, sessionId);
        stringRedisTemplate.opsForValue().set(presenceKey, instanceId, 90, TimeUnit.SECONDS);
        stringRedisTemplate.opsForSet().add(PRESENCE_ONLINE_SET, String.valueOf(userId));

        log.debug("User {} online, session: {}, instance: {}", userId, sessionId, instanceId);
    }

    public void refreshPresence(Long userId) {
        String presenceKey = PRESENCE_PREFIX + userId;
        stringRedisTemplate.expire(presenceKey, 90, TimeUnit.SECONDS);
    }

    public void setUserOffline(Long userId, String sessionId) {
        String sessionsKey = PRESENCE_SESSIONS_PREFIX + userId;

        if (sessionId != null) {
            stringRedisTemplate.opsForSet().remove(sessionsKey, sessionId);
        }

        Long remainingSessions = stringRedisTemplate.opsForSet().size(sessionsKey);
        if (remainingSessions == null || remainingSessions == 0) {
            stringRedisTemplate.delete(PRESENCE_PREFIX + userId);
            stringRedisTemplate.opsForSet().remove(PRESENCE_ONLINE_SET, String.valueOf(userId));
            log.debug("User {} fully offline", userId);
            return;
        }
        log.debug("User {} session removed, {} sessions remaining", userId, remainingSessions);
    }

    public boolean isUserOnline(Long userId) {
        return Boolean.TRUE.equals(
                stringRedisTemplate.hasKey(PRESENCE_PREFIX + userId));
    }

    public Map<Long, Boolean> getOnlineStatuses(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, Boolean> result = new HashMap<>();
        for (Long userId : userIds) {
            result.put(userId, isUserOnline(userId));
        }
        return result;
    }

    public Set<Long> getOnlineUserIds() {
        Set<String> members = stringRedisTemplate.opsForSet().members(PRESENCE_ONLINE_SET);
        if (members == null) return Collections.emptySet();
        return members.stream()
                .map(Long::parseLong)
                .collect(Collectors.toSet());
    }

    /** Atomic per-session leases. The online index survives key expiry so the sweeper
     * can observe the final offline transition. No client-supplied session is accepted here. */
    public Long updatePresenceLease(Long userId, String sessionId, String operation, long now) {
        String script = "local before=redis.call('ZCARD',KEYS[1]); local last=redis.call('ZREVRANGE',KEYS[1],0,0,'WITHSCORES'); local live=redis.call('ZCOUNT',KEYS[1],'('..ARGV[1],'+inf'); " +
                "redis.call('ZREMRANGEBYSCORE',KEYS[1],'-inf',ARGV[1]); " +
                "if ARGV[3]=='refresh' then redis.call('ZADD',KEYS[1],ARGV[2],ARGV[4]); " +
                "elseif ARGV[3]=='remove' then redis.call('ZREM',KEYS[1],ARGV[4]); end; " +
                "local after=redis.call('ZCARD',KEYS[1]); " +
                "if after>0 then redis.call('SADD',KEYS[2],ARGV[5]); " +
                "else redis.call('DEL',KEYS[1]); redis.call('SREM',KEYS[2],ARGV[5]); " +
                "end; if before>0 and (after==0 or live==0) then redis.call('SET',KEYS[3],string.format('%.0f',math.min(tonumber(ARGV[1]),tonumber(last[2])))); end; " +
                "if live==0 and after>0 then return 1; end; " +
                "if before>0 and after==0 then return -1; end; return 0;";
        return stringRedisTemplate.execute(
                new org.springframework.data.redis.core.script.DefaultRedisScript<>(script, Long.class),
                List.of("presence:leases:" + userId, "presence:leased-users", "presence:last-seen:" + userId),
                String.valueOf(now), String.valueOf(now + 90000), operation,
                sessionId == null ? "" : sessionId, String.valueOf(userId));
    }

    public Boolean hasPresenceLease(Long userId, long now) {
        Long count = stringRedisTemplate.opsForZSet().count("presence:leases:" + userId, now + 1, Double.POSITIVE_INFINITY);
        return count == null ? null : count > 0;
    }

    public Set<Long> getLeasedUserIds() {
        Set<String> ids = stringRedisTemplate.opsForSet().members("presence:leased-users");
        return ids == null ? Collections.emptySet() : ids.stream().map(Long::valueOf).collect(Collectors.toSet());
    }

    public java.time.LocalDateTime getPresenceLastSeen(Long userId) {
        String value = stringRedisTemplate.opsForValue().get("presence:last-seen:" + userId);
        return value == null ? null : java.time.LocalDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(Long.parseLong(value)), java.time.ZoneOffset.UTC);
    }

    // ==================== Online Time Accounting ====================

    /**
     * Accumulate online time, driven by the client's 30s presence heartbeat.
     * A short-lived SETNX tick guard means a user with multiple devices is only
     * counted once per window, so the total stays wall-clock accurate.
     */
    public void recordOnlineHeartbeat(Long userId) {
        String tickKey = ONLINE_TICK_PREFIX + userId;
        Boolean firstTick = stringRedisTemplate.opsForValue()
                .setIfAbsent(tickKey, "1", ONLINE_TICK_TTL_SECONDS, TimeUnit.SECONDS);
        if (!Boolean.TRUE.equals(firstTick)) {
            return;
        }
        stringRedisTemplate.opsForValue()
                .increment(ONLINE_TOTAL_PREFIX + userId, ONLINE_HEARTBEAT_SECONDS);
        String dayKey = ONLINE_DAY_PREFIX + userId + ":" + LocalDate.now().format(ONLINE_DAY_FMT);
        stringRedisTemplate.opsForValue().increment(dayKey, ONLINE_HEARTBEAT_SECONDS);
        // Keep day buckets for 3 days so "yesterday" survives for the delta.
        stringRedisTemplate.expire(dayKey, 3, TimeUnit.DAYS);
    }

    public long getTotalOnlineSeconds(Long userId) {
        String value = stringRedisTemplate.opsForValue().get(ONLINE_TOTAL_PREFIX + userId);
        return value != null ? Long.parseLong(value) : 0L;
    }

    public long getOnlineSecondsForDate(Long userId, LocalDate date) {
        String dayKey = ONLINE_DAY_PREFIX + userId + ":" + date.format(ONLINE_DAY_FMT);
        String value = stringRedisTemplate.opsForValue().get(dayKey);
        return value != null ? Long.parseLong(value) : 0L;
    }

    // ==================== User Profile Cache ====================

    public void cacheUserProfile(Long userId, Object profileDto) {
        String key = USER_PROFILE_PREFIX + userId;
        redisTemplate.opsForValue().set(key, profileDto, 10, TimeUnit.MINUTES);
    }

    @SuppressWarnings("unchecked")
    public <T> T getCachedUserProfile(Long userId) {
        String key = USER_PROFILE_PREFIX + userId;
        return (T) redisTemplate.opsForValue().get(key);
    }

    public void invalidateUserProfile(Long userId) {
        redisTemplate.delete(USER_PROFILE_PREFIX + userId);
    }

    // ==================== User Contacts Cache ====================

    public void cacheUserContacts(Long userId, Object contacts) {
        String key = USER_CONTACTS_PREFIX + userId;
        redisTemplate.opsForValue().set(key, contacts, 5, TimeUnit.MINUTES);
    }

    @SuppressWarnings("unchecked")
    public <T> T getCachedUserContacts(Long userId) {
        String key = USER_CONTACTS_PREFIX + userId;
        return (T) redisTemplate.opsForValue().get(key);
    }

    public void invalidateUserContacts(Long userId) {
        redisTemplate.delete(USER_CONTACTS_PREFIX + userId);
    }

    // ==================== Chat List Cache ====================

    public void cacheUserChatList(Long userId, Object chatList) {
        String key = USER_CHATLIST_PREFIX + userId;
        redisTemplate.opsForValue().set(key, chatList, 3, TimeUnit.MINUTES);
    }

    @SuppressWarnings("unchecked")
    public <T> T getCachedUserChatList(Long userId) {
        String key = USER_CHATLIST_PREFIX + userId;
        return (T) redisTemplate.opsForValue().get(key);
    }

    public void invalidateUserChatList(Long userId) {
        redisTemplate.delete(USER_CHATLIST_PREFIX + userId);
    }

    // ==================== Chat Members Cache ====================

    public void cacheChatMembers(Long chatId, List<Long> memberIds) {
        String key = CHAT_MEMBERS_PREFIX + chatId;
        redisTemplate.opsForValue().set(key, memberIds, 5, TimeUnit.MINUTES);
    }

    @SuppressWarnings("unchecked")
    public List<Long> getCachedChatMembers(Long chatId) {
        String key = CHAT_MEMBERS_PREFIX + chatId;
        return (List<Long>) redisTemplate.opsForValue().get(key);
    }

    public void invalidateChatMembers(Long chatId) {
        redisTemplate.delete(CHAT_MEMBERS_PREFIX + chatId);
    }

    // ==================== Unread Counts ====================

    public void incrementUnread(Long userId, Long chatId) {
        String key = UNREAD_PREFIX + userId + ":" + chatId;
        stringRedisTemplate.opsForValue().increment(key);
    }

    public void resetUnread(Long userId, Long chatId) {
        String key = UNREAD_PREFIX + userId + ":" + chatId;
        stringRedisTemplate.delete(key);
    }

    public int getUnread(Long userId, Long chatId) {
        String key = UNREAD_PREFIX + userId + ":" + chatId;
        String value = stringRedisTemplate.opsForValue().get(key);
        return value != null ? Integer.parseInt(value) : 0;
    }

    // ==================== Typing Indicators ====================

    public void setTyping(Long chatId, Long userId) {
        String key = TYPING_PREFIX + chatId + ":" + userId;
        stringRedisTemplate.opsForValue().set(key, "1", 5, TimeUnit.SECONDS);
    }

    public boolean isTyping(Long chatId, Long userId) {
        String key = TYPING_PREFIX + chatId + ":" + userId;
        return Boolean.TRUE.equals(stringRedisTemplate.hasKey(key));
    }

    // ==================== Offline Message Queue ====================

    public void queueOfflineMessage(Long userId, WebSocketMessage message) {
        try {
            queueOfflineEventJson(userId, objectMapper.writeValueAsString(message));
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize offline message for user {}", userId, e);
        }
    }

    /** Same existing seven-day Redis list, not a new outbox or authorization source. */
    void queueOfflineEventJson(Long userId, String json) {
        MessageProtocol.legacyDestination(userId); // Validate the trusted recipient, not presence/capability.
        try { MessageProtocol.minimumFor(objectMapper.readTree(json)); }
        catch (JsonProcessingException invalid) { throw new IllegalArgumentException("Invalid offline event", invalid); }
        String key = OFFLINE_QUEUE_PREFIX + userId;
        stringRedisTemplate.opsForList().rightPush(key, json);
        stringRedisTemplate.expire(key, 7, TimeUnit.DAYS);
        log.debug("Queued offline message for user {}", userId);
    }

    /** Every unchanged flush caller can drain USER-compatible frames only. Typed/malformed rows stay queued. */
    public List<String> drainOfflineQueue(Long userId) {
        List<String> messages = new ArrayList<>();
        for (String json : peekOfflineMessages(userId, MessageProtocol.LEGACY_USER)) {
            if (removeOfflineEventJson(userId, json)) messages.add(json);
        }
        if (!messages.isEmpty()) log.info("Drained {} USER offline messages for user {}", messages.size(), userId);
        return messages;
    }

    /** Non-destructive route selection. Only the relay flushes typed rows after an authenticated subscription. */
    List<String> peekOfflineMessages(Long userId, MessageProtocol protocol) {
        MessageProtocol.legacyDestination(userId);
        Objects.requireNonNull(protocol, "Offline route protocol required");
        List<String> snapshot = stringRedisTemplate.opsForList().range(OFFLINE_QUEUE_PREFIX + userId, 0, -1);
        if (snapshot == null || snapshot.isEmpty()) return List.of();
        List<String> selected = new ArrayList<>();
        for (String json : snapshot) {
            try {
                if (MessageProtocol.minimumFor(objectMapper.readTree(json)) == protocol) selected.add(json);
            } catch (JsonProcessingException | IllegalArgumentException invalid) {
                log.warn("Retained malformed offline frame for user {}", userId);
            }
        }
        return selected;
    }

    /** Remove only this accepted frame; never delete the list, its TTL, or another protocol's rows. */
    boolean removeOfflineEventJson(Long userId, String json) {
        MessageProtocol.legacyDestination(userId);
        Long removed = stringRedisTemplate.opsForList().remove(OFFLINE_QUEUE_PREFIX + userId, 1, json);
        return removed != null && removed > 0;
    }

    // ==================== Message Sequence ====================

    public Long getNextSequenceNumber(Long chatId) {
        String key = CHAT_SEQ_PREFIX + chatId;
        return stringRedisTemplate.opsForValue().increment(key);
    }

    // ==================== WebSocket Session Registry ====================

    public void registerWsSession(Long userId, String sessionInfo) {
        String key = WS_SESSIONS_PREFIX + userId;
        stringRedisTemplate.opsForSet().add(key, sessionInfo);
    }

    public void unregisterWsSession(Long userId, String sessionInfo) {
        String key = WS_SESSIONS_PREFIX + userId;
        stringRedisTemplate.opsForSet().remove(key, sessionInfo);
    }

    public Set<String> getWsSessions(Long userId) {
        String key = WS_SESSIONS_PREFIX + userId;
        return stringRedisTemplate.opsForSet().members(key);
    }

    // ==================== Pending Requests Cache ====================

    public void cachePendingRequests(Long userId, Object requests) {
        String key = PENDING_REQS_PREFIX + userId;
        redisTemplate.opsForValue().set(key, requests, 2, TimeUnit.MINUTES);
    }

    public void invalidatePendingRequests(Long userId) {
        redisTemplate.delete(PENDING_REQS_PREFIX + userId);
    }

    // ==================== Bulk Cache Invalidation ====================

    public void invalidateAllUserCaches(Long userId) {
        redisTemplate.delete(USER_PROFILE_PREFIX + userId);
        redisTemplate.delete(USER_CONTACTS_PREFIX + userId);
        redisTemplate.delete(USER_CHATLIST_PREFIX + userId);
        redisTemplate.delete(PENDING_REQS_PREFIX + userId);
    }

    public void invalidateChatCaches(Long chatId, List<Long> memberIds) {
        redisTemplate.delete(CHAT_MEMBERS_PREFIX + chatId);
        if (memberIds != null) {
            for (Long memberId : memberIds) {
                redisTemplate.delete(USER_CHATLIST_PREFIX + memberId);
            }
        }
    }

    // ==================== Redis Pub/Sub for Multi-Instance ====================

    public void publishMessage(String channel, String message) {
        stringRedisTemplate.convertAndSend(channel, message);
    }
}
