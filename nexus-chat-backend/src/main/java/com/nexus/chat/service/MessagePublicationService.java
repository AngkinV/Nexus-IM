package com.nexus.chat.service;

import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.repository.ChatMemberRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
@Slf4j
public class MessagePublicationService {
    private final RedisMessageRelay relay;
    private final RedisCacheService cache;
    private final PresenceService presence;
    private final ChatMemberRepository members;

    @org.springframework.beans.factory.annotation.Autowired
    private com.nexus.chat.repository.MessageReadStatusRepository reads;

    public void sent(MessageDTO dto, boolean duplicate) {
        List<Long> recipients = duplicate ? List.of() : members.findByChatId(dto.getChatId()).stream()
                .map(m -> m.getUserId()).distinct().toList();
        // Snapshot viewer facts before commit; never mutate the HTTP sender DTO.
        java.util.Set<Long> readBy = duplicate ? java.util.Set.of() : reads.findByMessageId(dto.getId()).stream()
                .filter(r -> Boolean.TRUE.equals(r.getIsRead())).map(r -> r.getUserId())
                .collect(java.util.stream.Collectors.toSet());
        Map<Long, MessageDTO> snapshots = new java.util.LinkedHashMap<>();
        for (Long viewer : recipients) {
            MessageDTO copy = new MessageDTO();
            org.springframework.beans.BeanUtils.copyProperties(dto, copy);
            boolean self = viewer.equals(dto.getSenderId());
            copy.setIsRead(self || readBy.contains(viewer));
            copy.setCanEdit(self && Boolean.TRUE.equals(dto.getCanEdit()));
            copy.setCanRecall(self && Boolean.TRUE.equals(dto.getCanRecall()));
            // Newly persisted messages have no reactions; do not share mutable lists.
            copy.setReactions(dto.getReactions() == null ? List.of() : dto.getReactions().stream()
                    .map(r -> new com.nexus.chat.dto.MessageReactionDTO(r.getEmoji(), r.getCount(), false)).toList());
            snapshots.put(viewer, copy);
        }
        afterCommit(() -> {
            send(dto.getSenderId(), new WebSocketMessage(WebSocketMessage.MessageType.MESSAGE_ACK,
                    Map.of("clientMsgId", dto.getClientMsgId() == null ? "" : dto.getClientMsgId(),
                            "serverMsgId", dto.getId(), "chatId", dto.getChatId(), "sequenceNumber", dto.getSequenceNumber())));
            if (duplicate) return;
            for (Long user : recipients) {
                WebSocketMessage event = new WebSocketMessage(WebSocketMessage.MessageType.CHAT_MESSAGE, snapshots.get(user));
                try {
                    if (presence.isUserOnline(user)) send(user, event);
                    else cache.queueOfflineMessage(user, event);
                } catch (RuntimeException e) { log.warn("Message publication failed for persisted message {}", dto.getId()); }
            }
        });
    }

    public void event(Long chat, WebSocketMessage.MessageType type, Object data) {
        List<Long> recipients = members.findByChatId(chat).stream().map(m -> m.getUserId()).toList();
        afterCommit(() -> recipients.forEach(user -> send(user, new WebSocketMessage(type, data))));
    }

    private void send(Long user, Object event) {
        try { relay.sendToUser(user, "/topic/user." + user + ".messages", event); }
        catch (RuntimeException e) { log.warn("Committed message notification unavailable for user {}", user); }
    }
    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { action.run(); }
            });
        } else action.run();
    }
}
