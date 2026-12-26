package com.nexus.chat.service;

import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageSource;

/** Server-side command; authenticated adapters, not request bodies, choose its author. */
public record MessageSubmission(Long targetChatId, ActorRef author, Long invokingUserId,
                                String content, Message.MessageType messageType, String fileUrl,
                                String clientMsgId, Long replyToMessageId,
                                MessageSource source,
                                @com.fasterxml.jackson.annotation.JsonIgnore AgentMessageDraftService.WriteGrant writeAuthorization) {
    public MessageSubmission {
        if (targetChatId == null || targetChatId < 1 || author == null
                || invokingUserId == null || invokingUserId < 1) {
            throw new IllegalArgumentException("Target, typed author and authenticated invoking user required");
        }
        if (source == null) throw new IllegalArgumentException("Structured message source required");
    }

    /** Compatibility NEGATIVE adapter: an old client-shaped claim is never stored or converted into a server grant. */
    @Deprecated
    public MessageSubmission(Long targetChatId, ActorRef author, Long invokingUserId,
                             String content, Message.MessageType messageType, String fileUrl,
                             String clientMsgId, Long replyToMessageId, MessageSource source, Object untrustedWriteClaim) {
        this(targetChatId, author, invokingUserId, content, messageType, fileUrl, clientMsgId,
                replyToMessageId, source, (AgentMessageDraftService.WriteGrant) null);
        if (untrustedWriteClaim != null && author.type() != ActorRef.Type.AGENT) {
            throw new com.nexus.chat.exception.BusinessException("error.message.agent.authorization.required");
        }
        // AGENT remains a grant-less command and is rejected before any submit write.
    }

    /** Source-compatible constructor for server adapters that have not reached C's write authorization. */
    public MessageSubmission(Long targetChatId, ActorRef author, Long invokingUserId,
                             String content, Message.MessageType messageType, String fileUrl,
                             String clientMsgId, Long replyToMessageId) {
        this(targetChatId, author, invokingUserId, content, messageType, fileUrl, clientMsgId,
                replyToMessageId, MessageSource.userSend(), null);
    }

    public static MessageSubmission user(Long chatId, Long userId, String content,
            Message.MessageType type, String fileUrl, String clientMsgId, Long replyToMessageId) {
        return new MessageSubmission(chatId, ActorRef.user(userId), userId, content, type,
                fileUrl, clientMsgId, replyToMessageId, MessageSource.userSend(), null);
    }
}
