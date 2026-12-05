package com.nexus.chat.repository.agent;

import com.nexus.chat.model.agent.KnowledgeDocument;
import com.nexus.chat.model.agent.KnowledgeDocument.IngestionStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * Repository for {@link KnowledgeDocument}.
 *
 * <p>Reads are typed by {@code kbId} because the document list view always
 * scopes to one knowledge base; mutating ops scoped to {@code kbId} are
 * marked {@link Modifying} so JPA flushes them outside the read cache.
 */
@Repository
public interface KnowledgeDocumentRepository extends JpaRepository<KnowledgeDocument, Long> {

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from KnowledgeDocument d where d.docId = :docId")
    Optional<KnowledgeDocument> findForUpdateByDocId(@org.springframework.data.repository.query.Param("docId") String docId);

    List<KnowledgeDocument> findTop50ByStatusOrderByUpdatedAtAsc(IngestionStatus status);

    Optional<KnowledgeDocument> findByDocId(String docId);

    Optional<KnowledgeDocument> findByKbIdAndDocId(String kbId, String docId);

    List<KnowledgeDocument> findByKbIdOrderByCreatedAtDesc(String kbId);

    List<KnowledgeDocument> findByKbIdAndStatusOrderByCreatedAtDesc(String kbId, IngestionStatus status);

    boolean existsByDocId(String docId);

    /** Tombstones remain stored but do not consume admission slots. */
    default long countActiveByKbId(String kbId) {
        return countByKbIdAndStatusNot(kbId, IngestionStatus.DELETING);
    }

    long countByKbIdAndStatusNot(String kbId, IngestionStatus status);

    default List<KnowledgeDocument> findRecoverable(java.time.LocalDateTime now,
                                                    org.springframework.data.domain.Pageable page) {
        return findRecoverableByStatus(IngestionStatus.PENDING, IngestionStatus.PROCESSING, now, page);
    }

    @Query("select d from KnowledgeDocument d where "
            + "(d.status = :pending) or "
            + "(d.status = :processing and "
            + "(d.ingestionDeadline is null or d.ingestionDeadline <= :now)) "
            + "order by d.updatedAt asc, d.docId asc")
    List<KnowledgeDocument> findRecoverableByStatus(
            @org.springframework.data.repository.query.Param("pending") IngestionStatus pending,
            @org.springframework.data.repository.query.Param("processing") IngestionStatus processing,
            @org.springframework.data.repository.query.Param("now") java.time.LocalDateTime now,
            org.springframework.data.domain.Pageable page);

    long countByKbId(String kbId);

    long countByKbIdAndStatus(String kbId, IngestionStatus status);

    @Modifying
    @Transactional
    @Query("delete from KnowledgeDocument d where d.kbId = :kbId")
    int deleteAllByKbId(String kbId);
}
