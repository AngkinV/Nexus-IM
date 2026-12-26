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

    /** D read evidence only: no message body, inferred legacy status, author alias or client sequence. */
    interface ReadFact {
        Long getMessageId();
        Long getSequenceNumber();
        Long getSenderId();
        Long getReadStatusId();
        Boolean getIsRead();
    }
    @Query("select m.id as messageId, m.sequenceNumber as sequenceNumber, m.senderId as senderId, " +
            "r.id as readStatusId, r.isRead as isRead from Message m left join MessageReadStatus r " +
            "on r.messageId = m.id and r.userId = :user where m.chatId = :chat " +
            "order by m.sequenceNumber asc, m.id asc")
    List<ReadFact> readFacts(@Param("chat") Long chat, @Param("user") Long user);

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

    /** Summary bounds are read snapshots, never read/delta watermarks. Anchor is inclusive in sequence/id order. */
    @Query("select m from Message m where m.chatId = :chat and " +
            "(m.sequenceNumber > :anchorSequence or (m.sequenceNumber = :anchorSequence and m.id >= :anchorId)) " +
            "and (:from is null or m.createdAt >= :from) and (:to is null or m.createdAt < :to) " +
            "order by m.sequenceNumber desc, m.id desc")
    List<Message> summaryEnd(@Param("chat") Long chat, @Param("anchorSequence") long anchorSequence,
            @Param("anchorId") Long anchorId, @Param("from") LocalDateTime from,
            @Param("to") LocalDateTime to, Pageable pageable);

    @Query("select m from Message m where m.chatId = :chat and " +
            "(m.sequenceNumber > :anchorSequence or (m.sequenceNumber = :anchorSequence and m.id >= :anchorId)) " +
            "and (m.sequenceNumber < :throughSequence or (m.sequenceNumber = :throughSequence and m.id <= :throughId)) " +
            "and (:from is null or m.createdAt >= :from) and (:to is null or m.createdAt < :to) " +
            "order by m.sequenceNumber asc, m.id asc")
    List<Message> summaryRange(@Param("chat") Long chat, @Param("anchorSequence") long anchorSequence,
            @Param("anchorId") Long anchorId, @Param("throughSequence") long throughSequence,
            @Param("throughId") Long throughId, @Param("from") LocalDateTime from,
            @Param("to") LocalDateTime to, Pageable pageable);

    /** Unknown legacy ordering cannot be placed before the anchor by timestamp; check the whole scoped window. */
    @Query("select count(m) from Message m where m.chatId = :chat and " +
            "(m.sequenceNumber is null or m.sequenceNumber < 1 or m.revision is null or m.revision < 0 or m.createdAt is null) " +
            "and (:anchorTime is null or m.createdAt is null or " +
            "((:from is null or m.createdAt >= :from) and (:to is null or m.createdAt < :to)))")
    long unorderedSummaryRows(@Param("chat") Long chat, @Param("anchorTime") LocalDateTime anchorTime,
            @Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    @Query("select m from Message m where m.chatId = :chat and (:before is null or m.id < :before) order by m.id desc")
    List<Message> olderWindow(@Param("chat") Long chat, @Param("before") Long before, Pageable pageable);

    /** Current persisted revisions at this cut, not historical versions of rows edited after it. */
    @Query("select m from Message m where m.chatId = :chat and m.revision <= :upper and " +
            "(:before is null or m.id < :before) order by m.id desc")
    List<Message> olderWindowAtRevision(@Param("chat") Long chat, @Param("before") Long before,
            @Param("upper") long upper, Pageable pageable);

    /** Check the whole member chat on every bounded page; NULL/invalid revisions cannot be placed outside the cut. */
    @Query("select count(m) from Message m where m.chatId = :chat and (m.revision is null or m.revision < 0)")
    long unprovableHistoryRevisions(@Param("chat") Long chat);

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
