package com.nexus.chat.repository.agent;

import com.nexus.chat.model.agent.AgentWorkspace;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface AgentWorkspaceRepository extends JpaRepository<AgentWorkspace, Long> {
    Optional<AgentWorkspace> findByUserIdAndSessionId(Long userId, String sessionId);

    List<AgentWorkspace> findByUserId(Long userId);

    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    void deleteByUserIdAndSessionId(Long userId, String sessionId);

    @Override
    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    <S extends AgentWorkspace> S saveAndFlush(S workspace);
}
