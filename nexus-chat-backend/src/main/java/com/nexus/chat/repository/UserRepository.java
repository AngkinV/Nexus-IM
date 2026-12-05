package com.nexus.chat.repository;

import com.nexus.chat.model.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface UserRepository extends JpaRepository<User, Long> {

    interface AgentCandidate { Long getId(); String getUsername(); }
    @Query("select u.id as id, u.username as username from User u where u.username = :username and (u.id = :actor or u.id in (select c.contactUserId from Contact c where c.userId = :actor))")
    List<AgentCandidate> findAgentCandidates(@Param("actor") Long actor, @Param("username") String username);

    Optional<User> findByUsername(String username);

    Optional<User> findByEmail(String email);

    Optional<User> findByUsernameOrEmail(String username, String email);

    /** Current/locking read: do not establish an old MySQL repeatable-read snapshot before waiting. */
    @Query(value = "SELECT id FROM users WHERE username = :identity OR email = :identity FOR UPDATE", nativeQuery = true)
    Optional<Long> findIdForLogin(@Param("identity") String identity);

    /** Serializes session rotation, password changes and second-factor updates across instances. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.id = :userId")
    Optional<User> findForSecurityUpdate(@Param("userId") Long userId);

    boolean existsByUsername(String username);

    boolean existsByEmail(String email);

    /**
     * Search users by username, nickname or email (case-insensitive)
     */
    @Query("SELECT u FROM User u WHERE " +
            "LOWER(u.username) LIKE LOWER(CONCAT('%', :query, '%')) ESCAPE '!' OR " +
            "LOWER(u.nickname) LIKE LOWER(CONCAT('%', :query, '%')) ESCAPE '!' OR " +
            "LOWER(u.email) LIKE LOWER(CONCAT('%', :query, '%')) ESCAPE '!'")
    List<User> searchUsersEscaped(@Param("query") String query);

    default List<User> searchUsers(String query) {
        return searchUsersEscaped(LiteralLike.escape(query));
    }

    /**
     * Get recommended users (random selection excluding current user)
     */
    @Query(value = "SELECT * FROM users WHERE id != :userId ORDER BY RAND() LIMIT :limit", nativeQuery = true)
    List<User> findRecommendedUsers(@Param("userId") Long userId, @Param("limit") int limit);

    /**
     * Find online users
     */
    List<User> findByIsOnlineTrue();

    /**
     * Count users by online status
     */
    long countByIsOnlineTrue();

    /**
     * Batch find users by IDs (eliminates N+1 in ChatService.mapToDTO)
     */
    List<User> findAllByIdIn(Collection<Long> ids);

    /** Whether any row shows this exact stored URL as its avatar. */
    boolean existsByAvatarUrl(String avatarUrl);
}
