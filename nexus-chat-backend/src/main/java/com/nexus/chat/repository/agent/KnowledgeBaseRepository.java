package com.nexus.chat.repository.agent;

import com.nexus.chat.model.agent.KnowledgeBase;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Repository for {@link KnowledgeBase}. All ownership-sensitive lookups go
 * through {@code findByKbIdAndUserId} so a forged {@code kbId} from another
 * user can never be resolved at the controller layer.
 */
@Repository
public interface KnowledgeBaseRepository extends JpaRepository<KnowledgeBase, Long> {

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select k from KnowledgeBase k where k.kbId = :kbId and k.userId = :userId")
    Optional<KnowledgeBase> findOwnedForUpdate(@org.springframework.data.repository.query.Param("kbId") String kbId,
                                            @org.springframework.data.repository.query.Param("userId") Long userId);

    Optional<KnowledgeBase> findByKbId(String kbId);

    Optional<KnowledgeBase> findByKbIdAndUserId(String kbId, Long userId);

    List<KnowledgeBase> findByUserIdOrderByUpdatedAtDesc(Long userId);

    boolean existsByKbId(String kbId);

    List<KnowledgeBase> findTop50ByDeletingTrueOrderByUpdatedAtAsc();

    long countByUserIdAndDeletingFalse(Long userId);

    long countByUserId(Long userId);
}
