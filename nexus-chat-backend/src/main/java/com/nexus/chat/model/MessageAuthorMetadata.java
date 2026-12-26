package com.nexus.chat.model;

/** One-to-one message fact stored explicitly by JDBC, never globally JPA-mapped. */
public record MessageAuthorMetadata(Long messageId, ActorRef author, Long invokingUserId, MessageSource source) {
    public MessageAuthorMetadata {
        if (messageId == null || messageId < 1 || author == null || invokingUserId == null
                || invokingUserId < 1 || source == null) {
            throw new IllegalArgumentException("Complete message author metadata required");
        }
    }
}
