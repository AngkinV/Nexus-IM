package com.nexus.chat.service.agent;

import com.nexus.chat.dto.agent.AgentSessionAndChatDtos.CreateSessionRequest;
import com.nexus.chat.dto.agent.AgentSessionDtos;
import com.nexus.chat.service.agent.scope.ScopeDtos.Selection;
import org.springframework.jdbc.core.JdbcTemplate;
import com.nexus.chat.dto.agent.AgentSessionDtos.PresetSnapshot;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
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

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.repository.agent.AgentRunRecordRepository hierarchyRuns;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.service.agent.scope.AgentScopeService hierarchyScopes;

    @Autowired
    private JdbcTemplate jdbc;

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

    private record Creation(String fingerprint, String sessionId) {}

    @Transactional
    public AgentSessionDtos.SessionView createRequestedSession(Long userId, CreateSessionRequest request, Selection selection) {
        String key = request.getCreationRequestId();
        if (key == null) return createRequestedSessionOnce(userId, request, selection);
        String fingerprint = AgentWorkspaceService.sha256(java.util.Arrays.asList(
                request.getEntryMode(), request.getBoundChatId(), request.getParentSessionId(), request.getOriginRunId(),
                request.getPresetId(), request.getExpectedPresetVersion(), request.getTitle()).toString());
        // Serialize retries on the same key. The mapping survives deletion of the session.
        jdbc.update("""
                INSERT INTO agent_session_creation_ledger (owner_user_id, creation_request_id, snapshot_hash)
                VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE snapshot_hash = snapshot_hash
                """, userId, key, fingerprint);
        var creation = jdbc.queryForObject("""
                SELECT snapshot_hash, session_id FROM agent_session_creation_ledger
                WHERE owner_user_id = ? AND creation_request_id = ? FOR UPDATE
                """, (rs, row) -> new Creation(rs.getString(1), rs.getString(2)), userId, key);
        if (!fingerprint.equals(creation.fingerprint()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Creation request already used with different session parameters");
        if (creation.sessionId() != null) {
            var chain = repository.lockOwnedHierarchy(userId, creation.sessionId());
            var view = toView(chain.get(chain.size() - 1));
            view.setScope(scopeService.get(userId, creation.sessionId()));
            return view;
        }
        var created = createRequestedSessionOnce(userId, request, selection);
        jdbc.update("""
                UPDATE agent_session_creation_ledger SET session_id = ?
                WHERE owner_user_id = ? AND creation_request_id = ?
                """, created.getSessionId(), userId, key);
        return created;
    }

    private AgentSessionDtos.SessionView createRequestedSessionOnce(Long userId, CreateSessionRequest request, Selection selection) {
        return createWithScope(userId, request.getTitle(), request.getParentSessionId(), request.getOriginRunId(),
                request.getPresetId(), request.getExpectedPresetVersion(), request.getBoundChatId(), selection);
    }

    /** New owned creation preserves hierarchy and preset snapshot in the same binding transaction. */
    @Transactional
    public AgentSessionDtos.SessionView createWithScope(Long userId, String title, String parentSessionId, String originRunId,
            Long presetId, Long expectedPresetVersion, Long chatId,
            com.nexus.chat.service.agent.scope.ScopeDtos.Selection selection) {
        if ((parentSessionId != null && !parentSessionId.matches("[A-Za-z0-9_-]{1,64}"))
                || (originRunId != null && !originRunId.matches("[A-Za-z0-9_-]{8,64}"))
                || (originRunId != null && parentSessionId == null))
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Invalid parent/origin session metadata");
        if (parentSessionId == null) return createWithScope(userId, title, presetId, expectedPresetVersion, chatId, selection);
        if (hierarchyScopes == null || (originRunId != null && hierarchyRuns == null))
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Session hierarchy authority unavailable");
        var chain = repository.lockOwnedHierarchy(userId, parentSessionId);
        if (chain == null || chain.isEmpty())
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Session hierarchy authority unavailable");
        if (chain.size() > AgentSessionRepository.MAX_HIERARCHY_DEPTH)
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "Maximum session hierarchy depth exceeded");
        hierarchyScopes.get(userId, parentSessionId);
        if (originRunId != null && hierarchyRuns.findByUserIdAndSessionIdAndRunId(userId, parentSessionId, originRunId).isEmpty())
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Origin run does not belong to the owned parent");
        var created = createWithPreset(userId, title, presetId, expectedPresetVersion);
        var entity = mustOwn(userId, created.getSessionId());
        entity.setParentSessionId(parentSessionId); entity.setOriginRunId(originRunId); entity.setBoundChatId(chatId);
        var saved = repository.saveAndFlush(entity);
        var binding = hierarchyScopes.initializeSessionBinding(userId, saved.getSessionId(), selection);
        var view = toView(saved); view.setScope(binding); return view;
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

    /** Commit revocation under the hierarchy lock before external cleanup can fail. */
    @Transactional
    public void prepareDelete(Long userId, String sessionId) {
        var chain = repository.lockOwnedHierarchy(userId, sessionId);
        if (chain == null || chain.isEmpty() || hierarchyScopes == null)
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Session hierarchy authority unavailable");
        if (!repository.lockChildrenByParentSessionId(sessionId).isEmpty())
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "Cannot delete a non-leaf agent session");
        hierarchyScopes.invalidateForDelete(userId, sessionId);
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
        v.setScopeContractVersion(m.getScopeContractVersion());
        v.setTitle(m.getTitle());
        v.setCreatedAt(m.getCreatedAt() == null ? null : m.getCreatedAt().toString());
        v.setUpdatedAt(m.getUpdatedAt() == null ? null : m.getUpdatedAt().toString());
        v.setPresetSnapshot(snapshotOf(m));
        return v;
    }
}
