package com.nexus.chat.service;

import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.MessageProtocol;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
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
    private final ObjectMapper protocolMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @org.springframework.beans.factory.annotation.Autowired
    private com.nexus.chat.repository.MessageReadStatusRepository reads;

    public void sent(MessageDTO dto, boolean duplicate) {
        ActorRef author = publicationAuthor(dto);
        Long acknowledgementUser = author == null ? null
                : author.type() == ActorRef.Type.USER ? author.userId() : positiveUserId(dto.getInvokingUserId());
        Long serverMessageId = dto.getId();
        Map<String, Object> acknowledgement = acknowledgementUser == null || serverMessageId == null
                || dto.getChatId() == null || dto.getSequenceNumber() == null ? null : Map.of(
                "clientMsgId", dto.getClientMsgId() == null ? "" : dto.getClientMsgId(),
                "serverMsgId", serverMessageId, "chatId", dto.getChatId(),
                "sequenceNumber", dto.getSequenceNumber(), "author", author);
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
            copy.setAuthor(author);
            if (dto.getReplyToMessage() != null) {
                MessageDTO reply = dto.getReplyToMessage();
                MessageDTO replyCopy = new MessageDTO();
                org.springframework.beans.BeanUtils.copyProperties(reply, replyCopy);
                ActorRef replyAuthor = publicationAuthor(reply);
                replyCopy.setAuthor(replyAuthor);
                boolean replySelf = replyAuthor != null && replyAuthor.isUser(viewer);
                replyCopy.setCanEdit(replySelf && Boolean.TRUE.equals(reply.getCanEdit()));
                replyCopy.setCanRecall(replySelf && Boolean.TRUE.equals(reply.getCanRecall()));
                copy.setReplyToMessage(replyCopy);
            }
            boolean self = author != null && author.isUser(viewer);
            copy.setIsRead(self || readBy.contains(viewer));
            copy.setCanEdit(self && Boolean.TRUE.equals(dto.getCanEdit()));
            copy.setCanRecall(self && Boolean.TRUE.equals(dto.getCanRecall()));
            // Newly persisted messages have no reactions; do not share mutable lists.
            copy.setReactions(dto.getReactions() == null ? List.of() : dto.getReactions().stream()
                    .map(r -> new com.nexus.chat.dto.MessageReactionDTO(r.getEmoji(), r.getCount(), false)).toList());
            snapshots.put(viewer, copy);
        }
        afterCommit(() -> {
            if (acknowledgement != null) send(acknowledgementUser,
                    new WebSocketMessage(WebSocketMessage.MessageType.MESSAGE_ACK, acknowledgement));
            if (duplicate) return;
            for (Long user : recipients) {
                WebSocketMessage event = new WebSocketMessage(WebSocketMessage.MessageType.CHAT_MESSAGE, snapshots.get(user));
                try {
                    if (protocol(event) == MessageProtocol.TYPED_AUTHOR_V1 || presence.isUserOnline(user)) send(user, event);
                    else cache.queueOfflineMessage(user, event);
                } catch (RuntimeException e) { log.warn("Message publication failed for persisted message {}", serverMessageId); }
            }
        });
    }

    private Long positiveUserId(Long userId) {
        return userId != null && userId > 0 ? userId : null;
    }

    private ActorRef publicationAuthor(MessageDTO dto) {
        if (dto.getAuthor() != null) return dto.getAuthor();
        Long sender = dto.getSenderId();
        return sender != null && sender > 0 ? ActorRef.user(sender) : null;
    }

    public void event(Long chat, WebSocketMessage.MessageType type, Object data) {
        List<Long> recipients = members.findByChatId(chat).stream().map(m -> m.getUserId()).toList();
        afterCommit(() -> recipients.forEach(user -> send(user, new WebSocketMessage(type, data))));
    }

    private void send(Long user, Object event) {
        try {
            String destination = protocol(event) == MessageProtocol.TYPED_AUTHOR_V1
                    ? MessageProtocol.typedDestination(user) : MessageProtocol.legacyDestination(user);
            relay.sendToUser(user, destination, event);
        } catch (RuntimeException e) { log.warn("Committed message notification unavailable for user {}", user); }
    }
    private MessageProtocol protocol(Object event) {
        return MessageProtocol.minimumFor(protocolMapper.valueToTree(event));
    }
    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { action.run(); }
            });
        } else action.run();
    }
}
