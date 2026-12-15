package com.nexus.chat.repository.agent;

import com.nexus.chat.model.agent.AgentSession;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import jakarta.persistence.LockModeType;

import java.util.*;

@Repository
public interface AgentSessionRepository extends JpaRepository<AgentSession, Long> {

    Optional<AgentSession> findBySessionId(String sessionId);

    Optional<AgentSession> findBySessionIdAndUserId(String sessionId, Long userId);

    List<AgentSession> findByUserIdOrderByUpdatedAtDesc(Long userId);

    long countByUserId(Long userId);

    // Defensive maximum: root depth 0, at most eight parent/child edges.
    int MAX_HIERARCHY_DEPTH = 8;

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from AgentSession s where s.sessionId = :sessionId")
    Optional<AgentSession> lockBySessionId(@Param("sessionId") String sessionId);

    // Scalar projection avoids trusting a stale entity in the persistence context.
    interface HierarchyView {
        String getSessionId();
        Long getUserId();
        String getParentSessionId();
    }
    @Query("select s.sessionId as sessionId, s.userId as userId, s.parentSessionId as parentSessionId "
            + "from AgentSession s where s.sessionId = :sessionId")
    Optional<HierarchyView> findHierarchyBySessionId(@Param("sessionId") String sessionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<AgentSession> findByUserIdAndParentSessionIdOrderByUpdatedAtDesc(Long userId, String parentSessionId);

    // A locking current read, not a repeatable-read snapshot exists() after waiting on the parent.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from AgentSession s where s.parentSessionId = :parentSessionId order by s.sessionId")
    List<AgentSession> lockChildrenByParentSessionId(@Param("parentSessionId") String parentSessionId);

    record HierarchyLink(String sessionId, Long userId, String parentSessionId) {}

    default List<HierarchyLink> readOwnedHierarchy(Long actor, String sessionId) {
        if (actor == null || actor < 1 || sessionId == null || sessionId.isBlank()) throw invalidHierarchy();
        List<HierarchyLink> chain = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        String cursor = sessionId;
        while (cursor != null) {
            if (!cursor.matches("[A-Za-z0-9_-]{1,64}") || !visited.add(cursor) || chain.size() > MAX_HIERARCHY_DEPTH) throw invalidHierarchy();
            HierarchyView row = findHierarchyBySessionId(cursor).orElseThrow(AgentSessionRepository::invalidHierarchy);
            if (!Objects.equals(actor, row.getUserId())) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Session hierarchy denied");
            chain.add(new HierarchyLink(row.getSessionId(), row.getUserId(), row.getParentSessionId()));
            cursor = row.getParentSessionId();
        }
        Collections.reverse(chain);
        return List.copyOf(chain);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    default List<AgentSession> lockOwnedHierarchy(Long actor, String sessionId) {
        List<HierarchyLink> observed = readOwnedHierarchy(actor, sessionId);
        List<AgentSession> locked = new ArrayList<>();
        for (HierarchyLink expected : observed) {
            AgentSession row = lockBySessionId(expected.sessionId()).orElseThrow(AgentSessionRepository::invalidHierarchy);
            HierarchyView actual = findHierarchyBySessionId(expected.sessionId()).orElseThrow(AgentSessionRepository::invalidHierarchy);
            if (!Objects.equals(expected.userId(), actual.getUserId())
                    || !Objects.equals(expected.parentSessionId(), actual.getParentSessionId())
                    || !Objects.equals(expected.sessionId(), actual.getSessionId())
                    || !Objects.equals(row.getUserId(), actual.getUserId())
                    || !Objects.equals(row.getParentSessionId(), actual.getParentSessionId())) throw invalidHierarchy();
            locked.add(row);
        }
        return List.copyOf(locked);
    }

    private static ResponseStatusException invalidHierarchy() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Session hierarchy missing, changed, cyclic or too deep");
    }
}
