package com.nexus.chat.service.agent;

import com.nexus.chat.dto.agent.AgentSessionDtos;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.CompanionRole;
import com.nexus.chat.model.agent.AgentSession;
import com.nexus.chat.repository.CompanionRoleRepository;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import com.nexus.chat.service.agent.memory.AgentMemoryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Manages the persistent metadata for AI Assistant chat sessions — the index that backs the
 * "history conversations" dropdown. Messages themselves are NOT stored here; they live in
 * Redis short-term memory ({@link AgentMemoryService}). This keeps the design tight:
 * we get the listing/rename/delete UX without a heavy message table.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentSessionService {

    private static final int MAX_TITLE_LEN = 30;

    private final AgentSessionRepository repository;
    private final AgentMemoryService memoryService;

    // Non-final, like AgentController's optional authorities: preserve the existing
    // two-argument RequiredArgsConstructor and contexts without role management.
    // A missing dependency refuses this catalog; it never produces sample/empty data.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private CompanionRoleRepository presetRoleRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.repository.agent.AgentRunRecordRepository hierarchyRuns;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.service.agent.scope.AgentScopeService hierarchyScopes;

    /** Private owner's existing roles, not a preset binding or authorization grant. */
    @Transactional(readOnly = true)
    public List<PresetCatalogItem> listPresetsForUser(Long userId) {
        if (userId == null || userId <= 0) {
            throw new AgentException(AgentErrorCode.AGENT_AUTH_40101, "Authenticated user required");
        }
        if (presetRoleRepository == null) throw presetCatalogUnavailable();
        List<CompanionRole> roles;
        try {
            roles = presetRoleRepository.findByUserIdOrderByIdAsc(userId);
        } catch (RuntimeException ignored) {
            // Do not return [] or expose a database/provider exception to the owner.
            throw presetCatalogUnavailable();
        }
        if (roles == null) throw presetCatalogUnavailable();
        return roles.stream()
                .filter(role -> role != null && userId.equals(role.getUserId()))
                .map(AgentSessionService::toPresetCatalogItem)
                .toList();
    }

    private static PresetCatalogItem toPresetCatalogItem(CompanionRole role) {
        if (role.getId() == null || role.getName() == null) throw presetCatalogUnavailable();
        return new PresetCatalogItem(role.getId(), role.getName(), role.getVersion(),
                role.getTraits(), role.getTone(), role.getBackground());
    }

    private static AgentException presetCatalogUnavailable() {
        return new AgentException(AgentErrorCode.AGENT_SYS_50001, "Preset catalog unavailable");
    }

    /** Explicit whitelist; nullable persona text/version are kept, never invented. */
    public record PresetCatalogItem(Long id, String name, Long version,
                                    String traits, String tone, String background) {}

    public List<AgentSessionDtos.SessionView> listForUser(Long userId) {
        return repository.findByUserIdOrderByUpdatedAtDesc(userId).stream()
                .map(AgentSessionService::toView)
                .toList();
    }

    @Transactional
    public AgentSessionDtos.SessionView create(Long userId, String title) {
        AgentSession entity = new AgentSession();
        entity.setUserId(userId);
        entity.setSessionId("as_" + UUID.randomUUID().toString().replace("-", ""));
        entity.setTitle(truncate(title));
        return toView(repository.save(entity));
    }

    @Transactional
    public AgentSessionDtos.SessionView create(Long userId, String title, String parentSessionId, String originRunId) {
        return create(userId, title, parentSessionId, originRunId, null);
    }

    @Transactional
    public AgentSessionDtos.SessionView create(Long userId, String title, String parentSessionId, String originRunId,
            com.nexus.chat.service.agent.scope.ScopeDtos.Selection initialSelection) {
        if ((parentSessionId != null && !parentSessionId.matches("[A-Za-z0-9_-]{1,64}"))
                || (originRunId != null && !originRunId.matches("[A-Za-z0-9_-]{8,64}"))
                || (originRunId != null && parentSessionId == null)) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Invalid parent/origin session metadata");
        }
        if (parentSessionId == null) return create(userId, title); // Original root path and constructor remain intact.
        if (hierarchyScopes == null || (originRunId != null && hierarchyRuns == null))
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Session hierarchy authority unavailable");
        var chain = repository.lockOwnedHierarchy(userId, parentSessionId);
        if (chain == null || chain.isEmpty()) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Session hierarchy authority unavailable");
        if (chain.size() > AgentSessionRepository.MAX_HIERARCHY_DEPTH)
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "Maximum session hierarchy depth exceeded");
        hierarchyScopes.get(userId, parentSessionId); // The parent and all ancestors must still have active owned bindings.
        if (originRunId != null && hierarchyRuns.findByUserIdAndSessionIdAndRunId(userId, parentSessionId, originRunId).isEmpty())
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Origin run does not belong to the owned parent");
        var entity = new AgentSession(); entity.setUserId(userId);
        entity.setSessionId("as_" + UUID.randomUUID().toString().replace("-", "")); entity.setTitle(truncate(title));
        entity.setParentSessionId(parentSessionId); entity.setOriginRunId(originRunId);
        var saved = repository.saveAndFlush(entity);
        var view = toView(saved); view.setScope(hierarchyScopes.create(userId, saved.getSessionId(), initialSelection));
        return view; // No dispatch, retry link, reparent or implicit model/preset binding.
    }

    @Transactional
    public List<AgentSessionDtos.SessionView> childrenForUser(Long userId, String parentSessionId) {
        repository.lockOwnedHierarchy(userId, parentSessionId);
        if (hierarchyScopes == null) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Session hierarchy authority unavailable");
        hierarchyScopes.get(userId, parentSessionId);
        return repository.findByUserIdAndParentSessionIdOrderByUpdatedAtDesc(userId, parentSessionId).stream()
                .map(AgentSessionService::toView).toList();
    }

    @Transactional
    public void bindEntryChat(Long userId,String sessionId,Long chatId) {
        var entity=mustOwn(userId,sessionId);entity.setBoundChatId(chatId);repository.save(entity);
    }

    @Transactional
    public AgentSessionDtos.SessionView rename(Long userId, String sessionId, String title) {
        AgentSession entity = mustOwn(userId, sessionId);
        entity.setTitle(truncate(title));
        return toView(repository.save(entity));
    }

    @Transactional
    public void delete(Long userId, String sessionId) {
        delete(userId, sessionId, null);
    }

    /** The callback is the existing leaf cleanup, invoked only after the locked non-leaf gate. */
    @Transactional
    public void delete(Long userId, String sessionId, Runnable leafCleanup) {
        var found = repository.findBySessionId(sessionId);
        if (found.isEmpty()) return; // Original idempotent service behavior.
        if (!userId.equals(found.get().getUserId())) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301,"session does not belong to this user");
        var chain = repository.lockOwnedHierarchy(userId, sessionId);
        if (chain == null || chain.isEmpty()) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Session hierarchy authority unavailable");
        var entity = chain.get(chain.size() - 1);
        if (!repository.lockChildrenByParentSessionId(sessionId).isEmpty())
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "Cannot delete a non-leaf agent session");
        if (hierarchyScopes != null) hierarchyScopes.invalidateForDelete(userId, sessionId);
        else if (entity.getParentSessionId() != null) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Session hierarchy authority unavailable");
        if (leafCleanup != null) leafCleanup.run();
        repository.delete(entity);
    }

    /**
     * Idempotent: ensures a row exists for {@code sessionId} and bumps {@code updated_at}.
     * If the title is null/blank and {@code titleSeed} is provided (typically the first user
     * message), it is auto-set, truncated to {@link #MAX_TITLE_LEN}.
     *
     * Called from the chat path so a brand-new conversation gets a sensible title without
     * the client having to specify one upfront.
     */
    @Transactional
    public AgentSession touchAndAutoTitle(Long userId, String sessionId, String titleSeed) {
        AgentSession entity = mustOwn(userId,sessionId);
        if (entity.getId() != null && !entity.getUserId().equals(userId)) {
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "session does not belong to this user");
        }
        entity.setUserId(userId);
        if ((entity.getTitle() == null || entity.getTitle().isBlank()) && titleSeed != null && !titleSeed.isBlank()) {
            entity.setTitle(truncate(titleSeed));
        }
        return repository.save(entity);
    }

    @Transactional
    public List<Map<String, Object>> messagesOf(Long userId, String sessionId) {
        var entity = mustOwn(userId, sessionId);
        if (entity.getParentSessionId() != null) {
            if (hierarchyScopes == null) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Session hierarchy authority unavailable");
            hierarchyScopes.get(userId, sessionId);
        }
        // This remains the owned history projection, not a new per-message resource grant.
        return memoryService.getShortTermMessages(userId, sessionId).stream()
                .map(m -> Map.<String, Object>of(
                        "role", m.getOrDefault("role", "unknown"),
                        "content", m.getOrDefault("content", "")
                ))
                .toList();
    }

    public Optional<AgentSession> findOwned(Long userId, String sessionId) {
        if (userId == null || sessionId == null || sessionId.isBlank()) return Optional.empty();
        return repository.findBySessionIdAndUserId(sessionId, userId);
    }

    public AgentSession mustOwn(Long userId, String sessionId) {
        AgentSession entity = repository.findBySessionId(sessionId)
                .orElseThrow(() -> new AgentException(AgentErrorCode.AGENT_SESSION_40401, "session not found"));
        if (!entity.getUserId().equals(userId)) {
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "session does not belong to this user");
        }
        return entity;
    }

    private static String truncate(String s) {
        if (s == null) return null;
        String trimmed = s.trim().replaceAll("\\s+", " ");
        if (trimmed.isEmpty()) return null;
        return trimmed.length() <= MAX_TITLE_LEN ? trimmed : trimmed.substring(0, MAX_TITLE_LEN);
    }

    private static AgentSessionDtos.SessionView toView(AgentSession m) {
        AgentSessionDtos.SessionView v = new AgentSessionDtos.SessionView();
        v.setSessionId(m.getSessionId());
        v.setParentSessionId(m.getParentSessionId());
        v.setOriginRunId(m.getOriginRunId());
        v.setBoundChatId(m.getBoundChatId());
        v.setTitle(m.getTitle());
        v.setCreatedAt(m.getCreatedAt() == null ? null : m.getCreatedAt().toString());
        v.setUpdatedAt(m.getUpdatedAt() == null ? null : m.getUpdatedAt().toString());
        return v;
    }
}
