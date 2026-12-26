package com.nexus.chat.repository;

import com.nexus.chat.model.MessageReadStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface MessageReadStatusRepository extends JpaRepository<MessageReadStatus, Long> {

    Optional<MessageReadStatus> findByMessageIdAndUserId(Long messageId, Long userId);

    List<MessageReadStatus> findByMessageId(Long messageId);

    Long countByUserIdAndIsReadFalse(Long userId);

    /**
     * Bulk mark all unread messages in a chat as read for a user (single query).
     * Replaces the loop that loaded ALL messages then saved each read status individually.
     * For 1000 messages: 2000+ queries -> 1 query.
     */
    @Transactional
    @Modifying
    @Query("UPDATE MessageReadStatus mrs SET mrs.isRead = true, mrs.readAt = :readAt " +
           "WHERE mrs.userId = :userId AND mrs.isRead = false AND mrs.messageId IN " +
           "(SELECT m.id FROM Message m WHERE m.chatId = :chatId AND (m.senderId IS NULL OR m.senderId <> :userId)) " +
           "AND EXISTS (SELECT cm.id FROM ChatMember cm WHERE cm.chatId = :chatId AND cm.userId = :userId)")
    int bulkMarkAsRead(@Param("chatId") Long chatId,
                       @Param("userId") Long userId,
                       @Param("readAt") LocalDateTime readAt);

    /** Only the server's captured, explicitly unread rows. Never insert/COALESCE missing historical statuses. */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE MessageReadStatus r SET r.isRead = true, r.readAt = :readAt " +
            "WHERE r.userId = :user AND r.isRead = false AND r.messageId IN :ids " +
            "AND r.messageId IN (SELECT m.id FROM Message m WHERE m.chatId = :chat " +
            "AND (m.senderId IS NULL OR m.senderId <> :user)) " +
            "AND EXISTS (SELECT cm.id FROM ChatMember cm WHERE cm.chatId = :chat AND cm.userId = :user)")
    int markSelectedAsRead(@Param("chat") Long chat, @Param("user") Long user,
                           @Param("ids") List<Long> ids, @Param("readAt") LocalDateTime readAt);

}
