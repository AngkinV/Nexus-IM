package com.nexus.chat.repository;

import com.nexus.chat.model.Message;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface MessageRepository extends JpaRepository<Message, Long> {

    @Query("select count(m) > 0 from Message m join ChatMember cm on cm.chatId = m.chatId " +
            "where cm.userId = :userId and m.fileUrl in :references and (m.isRecalled = false or m.isRecalled is null)")
    boolean existsReadableFileReference(@Param("userId") Long userId, @Param("references") List<String> references);

    interface ScopeAttribution { Long getChatId(); LocalDateTime getCreatedAt(); }
    @Query("select m.chatId as chatId, m.createdAt as createdAt from Message m where m.id = :id")
    Optional<ScopeAttribution> findScopeAttribution(@Param("id") Long id);

    @Query("select m from Message m where m.chatId = :chatId and (:from is null or m.createdAt >= :from) and (:to is null or m.createdAt < :to) order by m.createdAt desc, m.id desc")
    Page<Message> findScopedMessages(@Param("chatId") Long chatId, @Param("from") LocalDateTime from, @Param("to") LocalDateTime to, Pageable pageable);

    Page<Message> findByChatIdOrderByCreatedAtDesc(Long chatId, Pageable pageable);

    Page<Message> findByChatId(Long chatId, Pageable pageable);

    List<Message> findByChatIdOrderByCreatedAtDesc(Long chatId);

    List<Message> findByChatIdOrderByCreatedAtAsc(Long chatId);

    Long countByChatId(Long chatId);

    /**
     * Count messages sent by a user
     */
    long countBySenderId(Long senderId);

    /**
     * Count messages a user sent within a time window (for day-over-day stats)
     */
    long countBySenderIdAndCreatedAtBetween(Long senderId, LocalDateTime start, LocalDateTime end);

    /**
     * Get only the last message for a single chat (replaces loading ALL messages)
     */
    Optional<Message> findFirstByChatIdOrderByCreatedAtDesc(Long chatId);

    /**
     * Batch get last messages for multiple chats in one query
     * Eliminates N+1 when loading chat list
     */
    @Query("SELECT m FROM Message m WHERE m.id IN " +
           "(SELECT MAX(m2.id) FROM Message m2 WHERE m2.chatId IN :chatIds GROUP BY m2.chatId)")
    List<Message> findLastMessagesByChatIds(@Param("chatIds") List<Long> chatIds);

    /**
     * Find messages updated after a timestamp for delta sync
     */
    @Query("SELECT m FROM Message m WHERE m.chatId IN :chatIds AND m.createdAt > :since ORDER BY m.createdAt ASC")
    List<Message> findByChatIdInAndCreatedAtAfter(
            @Param("chatIds") List<Long> chatIds,
            @Param("since") LocalDateTime since);

    /**
     * Check if a message with the given clientMessageId already exists (for deduplication)
     */
    @Query("select m from Message m where m.senderId = :sender and (m.clientRequestId = :request or (m.clientRequestId is null and m.clientMessageId = :request))")
    Optional<Message> findRequest(@Param("sender") Long sender, @Param("request") String request);

    @Query("select coalesce(max(m.sequenceNumber), 0) from Message m where m.chatId = :chat")
    long maxSequence(@Param("chat") Long chat);

    List<Message> findByChatIdInAndRevisionGreaterThanOrderByRevisionAsc(List<Long> chatIds, Long revision);

    @Query("select m from Message m where m.chatId in :chats and m.revision <= :upper and " +
            "(m.revision > :after or (:id > 0 and m.revision = :after and m.id > :id)) order by m.revision asc, m.id asc")
    List<Message> boundedDelta(@Param("chats") List<Long> chats, @Param("after") long after,
            @Param("id") long id, @Param("upper") long upper, Pageable pageable);

    @Query("select m from Message m where m.chatId = :chat and (:before is null or m.id < :before) order by m.id desc")
    List<Message> olderWindow(@Param("chat") Long chat, @Param("before") Long before, Pageable pageable);

    @Query("select m from Message m where m.chatId = :chat and m.id >= :anchor order by m.id asc")
    List<Message> newerWindow(@Param("chat") Long chat, @Param("anchor") Long anchor, Pageable pageable);

    boolean existsByClientMessageId(String clientMessageId);

    /**
     * Find messages by sequence number range (for gap detection and sync)
     */
    @Query("SELECT m FROM Message m WHERE m.chatId = :chatId AND m.sequenceNumber > :fromSeq ORDER BY m.sequenceNumber ASC")
    List<Message> findByChatIdAndSequenceNumberGreaterThan(
            @Param("chatId") Long chatId,
            @Param("fromSeq") Long fromSeq);

    @Query("SELECT m FROM Message m WHERE m.chatId = :chatId " +
            "AND (m.isRecalled = false OR m.isRecalled IS NULL) " +
            "AND LOWER(m.content) LIKE LOWER(CONCAT('%', :query, '%')) ESCAPE '!' " +
            "ORDER BY m.createdAt DESC")
    Page<Message> searchInChatEscaped(@Param("chatId") Long chatId,
                               @Param("query") String query,
                               Pageable pageable);

    default Page<Message> searchInChat(Long chatId, String query, Pageable pageable) {
        return searchInChatEscaped(chatId, LiteralLike.escape(query), pageable);
    }

}
