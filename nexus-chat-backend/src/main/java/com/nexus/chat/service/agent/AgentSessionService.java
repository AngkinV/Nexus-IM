package com.nexus.chat.service.agent;

import com.nexus.chat.dto.agent.AgentSessionDtos;
import com.nexus.chat.dto.agent.AgentSessionDtos.PresetSnapshot;
import com.nexus.chat.model.CompanionRole;
import com.nexus.chat.repository.CompanionRoleRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.agent.AgentSession;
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

    // Optional only for legacy contexts. Binding/catalog paths require the real owned repository.
    @Autowired(required = false)
    private CompanionRoleRepository presetRoleRepository;
    @PersistenceContext
    private EntityManager presetEntityManager;
    @Autowired(required = false)
    private com.nexus.chat.service.agent.scope.AgentScopeService scopeService;

    public record PresetCatalogItem(Long id, String name, Long version,
                                    String traits, String tone, String background) {}

    @Transactional(readOnly = true)
    public List<PresetCatalogItem> listPresetsForUser(Long userId) {
        if (userId == null || userId < 1)
            throw new AgentException(AgentErrorCode.AGENT_AUTH_40101, "Authenticated user required");
        if (presetRoleRepository == null) throw presetUnavailable();
        final List<CompanionRole> roles;
        try { roles = presetRoleRepository.findByUserIdOrderByIdAsc(userId); }
        catch (RuntimeException failure) { throw presetUnavailable(); }
        if (roles == null) throw presetUnavailable();
        return roles.stream()
                .filter(role -> role != null && userId.equals(role.getUserId()) && Boolean.TRUE.equals(role.getActive()))
                .map(role -> {
                    final PresetSnapshot snapshot;
                    try { snapshot = snapshotOfRole(role); snapshot.toJson(); }
                    catch (RuntimeException failure) { throw presetUnavailable(); }
                    return new PresetCatalogItem(snapshot.presetId(), snapshot.name(), snapshot.presetVersion(),
                            snapshot.traits(), snapshot.tone(), snapshot.background());
                }).toList();
    }

    @Transactional
    public AgentSessionDtos.SessionView createWithPreset(Long userId, String title, Long presetId, Long expectedPresetVersion) {
        if (presetId == null && expectedPresetVersion == null) return create(userId, title);
        if (userId == null || userId < 1)
            throw new AgentException(AgentErrorCode.AGENT_AUTH_40101, "Authenticated user required");
        if (presetId == null || presetId < 1 || expectedPresetVersion == null || expectedPresetVersion < 0)
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Preset identity and version are required together");
        if (presetRoleRepository == null || presetEntityManager == null) throw presetUnavailable();
        final Optional<CompanionRole> owned;
        try { owned = presetRoleRepository.findByIdAndUserId(presetId, userId); }
        catch (RuntimeException failure) { throw presetUnavailable(); }
        if (owned == null) throw presetUnavailable();
        var role = owned.orElseThrow(AgentSessionService::presetForbidden);
        if (!userId.equals(role.getUserId()) || !presetId.equals(role.getId())) throw presetForbidden();
        try {
            // Refresh under a read lock: validate the current owner/version, then hold it through
            // session creation. A stale first read cannot bind a changed/deleted role as history.
            presetEntityManager.refresh(role, LockModeType.PESSIMISTIC_READ);
        } catch (EntityNotFoundException failure) {
            throw presetForbidden();
        } catch (jakarta.persistence.PessimisticLockException | jakarta.persistence.LockTimeoutException failure) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Preset changed or is busy; reload the directory");
        } catch (RuntimeException failure) {
            throw presetUnavailable();
        }
        if (!userId.equals(role.getUserId()) || !presetId.equals(role.getId())) throw presetForbidden();
        if (!Boolean.TRUE.equals(role.getActive()))
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Preset is disabled");
        if (role.getVersion() == null || role.getVersion() < 0) throw presetUnavailable();
        if (!expectedPresetVersion.equals(role.getVersion()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Preset changed; reload the directory before creating a session");
        final String encoded;
        try { encoded = snapshotOfRole(role).toJson(); }
        catch (RuntimeException failure) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Preset content cannot be bound safely");
        }
        var entity = new AgentSession();
        entity.setUserId(userId); entity.setSessionId("as_" + UUID.randomUUID().toString().replace("-", ""));
        entity.setTitle(truncate(title)); entity.bindPresetSnapshotJson(encoded);
        return toView(repository.save(entity));
    }

    private static PresetSnapshot snapshotOfRole(CompanionRole role) {
        return new PresetSnapshot(role.getId(), role.getVersion(), role.getName(),
                role.getTraits(), role.getTone(), role.getBackground());
    }

    /** History/runtime use only this owned session row, never the latest role or a client snapshot. */
    @Transactional(readOnly = true)
    public PresetSnapshot presetSnapshotForUser(Long userId, String sessionId) {
        return snapshotOf(mustOwn(userId, sessionId));
    }

    private static AgentException presetUnavailable() {
        return new AgentException(AgentErrorCode.AGENT_SYS_50001, "Preset catalog unavailable");
    }

    private static AgentException presetForbidden() {
        return new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Preset is unavailable to this account");
    }

    static PresetSnapshot snapshotOf(AgentSession entity) {
        String json = entity.getPresetSnapshotJson();
        if (json == null) return null; // All pre-migration rows retain the exact legacy behavior.
        try { return PresetSnapshot.fromJson(json); }
        catch (RuntimeException failure) {
            throw new AgentException(AgentErrorCode.AGENT_SYS_50001, "Stored preset snapshot is invalid");
        }
    }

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

    /** All real new-session paths use this transaction; no failed binding leaves a new NULL-contract row. */
    @Transactional
    public AgentSessionDtos.SessionView createWithScope(Long userId, String title, Long presetId,
            Long expectedPresetVersion, Long chatId, com.nexus.chat.service.agent.scope.ScopeDtos.Selection selection) {
        if (scopeService == null)
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Scope authority unavailable");
        var created = createWithPreset(userId, title, presetId, expectedPresetVersion);
        bindEntryChat(userId, created.getSessionId(), chatId);
        var binding = scopeService.initializeSessionBinding(userId, created.getSessionId(), selection);
        var view = toView(mustOwn(userId, created.getSessionId()));
        view.setScope(binding);
        return view;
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
        repository.findBySessionId(sessionId).ifPresent(entity -> {
            if(!userId.equals(entity.getUserId())) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301,"session does not belong to this user");
            repository.delete(entity);
        });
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

    public List<Map<String, Object>> messagesOf(Long userId, String sessionId) {
        mustOwn(userId, sessionId);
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
        v.setBoundChatId(m.getBoundChatId());
        v.setScopeContractVersion(m.getScopeContractVersion());
        v.setTitle(m.getTitle());
        v.setCreatedAt(m.getCreatedAt() == null ? null : m.getCreatedAt().toString());
        v.setUpdatedAt(m.getUpdatedAt() == null ? null : m.getUpdatedAt().toString());
        v.setPresetSnapshot(snapshotOf(m));
        return v;
    }
}
