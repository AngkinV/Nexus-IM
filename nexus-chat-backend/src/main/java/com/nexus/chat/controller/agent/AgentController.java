package com.nexus.chat.controller.agent;

import com.nexus.chat.dto.agent.AgentCommonResponse;
import com.nexus.chat.dto.agent.AgentEnums;
import com.nexus.chat.dto.agent.AgentModeBDtos;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.dto.agent.AgentSessionDtos;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.Message;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.security.JwtTokenProvider;
import com.nexus.chat.service.agent.AgentGatewayService;
import com.nexus.chat.service.agent.AgentSessionService;
import com.nexus.chat.service.agent.memory.AgentMemoryService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import com.nexus.chat.service.agent.AgentRunService;
import com.nexus.chat.service.agent.AgentWorkspaceService;
import com.nexus.chat.service.agent.SseRecordingOutputStream;

import java.io.IOException;
import java.io.OutputStream;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/api/agent")
@RequiredArgsConstructor
public class AgentController {

    private final AgentGatewayService agentGatewayService;
    private final JwtTokenProvider jwtTokenProvider;
    private final ChatMemberRepository chatMemberRepository;
    private final MessageRepository messageRepository;
    private final AgentMemoryService agentMemoryService;
    private final AgentSessionService agentSessionService;
    private final AgentRunService agentRunService;
    private final AgentWorkspaceService agentWorkspaceService;
    // Optional so a context without the scope authority still boots; every scope
    // path below fails closed (403) instead of silently allowing chat reads.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.service.agent.scope.AgentScopeService scopeService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.service.MessageService messageService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.service.agent.scope.AgentScopeResources scopeResources;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.service.AgentSessionActorBindingService messageAuthorBindings;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.service.AgentMessageDraftService messageDrafts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.service.agent.workbench.WorkbenchRequestParser workbenchParser;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.service.agent.workbench.WorkbenchCandidateService workbenchCandidates;

    private static final int SYNC_LOCK_STRIPES = 64;
    private static final int MAX_SYNC_RESERVATIONS = 2048;
    private final Object[] syncSessionLocks = createSyncLocks();
    private final Map<String, String> syncSessionReservations = new ConcurrentHashMap<>();

    private static Object[] createSyncLocks() {
        Object[] locks = new Object[SYNC_LOCK_STRIPES];
        for (int i = 0; i < locks.length; i++) locks[i] = new Object();
        return locks;
    }

    private Object syncLock(Long userId, String sourceKey) {
        return syncSessionLocks[Math.floorMod((userId + ":" + sourceKey).hashCode(), SYNC_LOCK_STRIPES)];
    }

    @GetMapping("/scope/resources")
    public ResponseEntity<AgentCommonResponse<Map<String,Object>>> scopeResources(HttpServletRequest http) {
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(http), scopeResources.list(requireUserId(http))));
    }

    @GetMapping("/scope/candidates")
    public ResponseEntity<AgentCommonResponse<Map<String,Object>>> scopeCandidates(
            @RequestParam(defaultValue="") String query,@RequestParam(defaultValue="all") String type,
            @RequestParam(defaultValue="20") String limit,@RequestParam(required=false) String cursor,HttpServletRequest http) {
        if (workbenchCandidates == null) throw com.nexus.chat.service.agent.workbench.WorkbenchException.unavailable("reader_config_invalid");
        try{int size=Integer.parseInt(limit);return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(http),workbenchCandidates.page(requireUserId(http),query,type,size,cursor)));}
        catch(NumberFormatException invalid){throw new com.nexus.chat.service.agent.workbench.WorkbenchException(AgentErrorCode.AGENT_PARAM_40001,"bad_targets",false);}
        catch(org.springframework.dao.DataAccessException unavailable){throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("reader_config_invalid");}
    }

    /** A context without scope authority must refuse, never quietly allow chat access. */
    private void requireScopeAuthority() {
        if (scopeService == null) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Scope authority unavailable");
    }

    /**
     * Revocation is never skipped: without the authority nothing can prove the old
     * grants are dead, so deletion/clear refuses before any cleanup runs.
     */
    private void revokeScopeIfPresent(Long actor, String session, boolean deleted) {
        requireScopeAuthority();
        scopeService.invalidate(actor, session, deleted);
    }

    /** Grants only: the caller already bumped the generation, so do not bump it twice. */
    private void revokeGrantsIfPresent(Long actor, String session) {
        requireScopeAuthority();
        scopeService.revokeSession(actor, session);
    }

    private void authorizeTurn(Long actor, String session, AgentSessionAndChatDtos.SessionChatRequest request) {
        requireScopeAuthority();
        if (request.getRunId() == null || request.getRunId().isBlank()) request.setRunId("run_" + UUID.randomUUID().toString().replace("-", ""));
        if (request.getSummarySource() == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK) {
            request.setAuthorizedScope(scopeService.authorizeCurrentSummary(actor, session, request.getRunId(),
                    request.getChatContext().getChatId(), request.getExpectedBindingVersion()));
            return;
        }
        var binding = scopeService.get(actor,session); // Owned snapshot before authorization, never a post-grant read.
        if(request.getExpectedBindingVersion()==null || request.getExpectedBindingVersion().longValue()!=binding.bindingVersion())
            throw new AgentException(AgentErrorCode.AGENT_SCOPE_40902,"Binding version conflict");
        request.setScopeSelection(scopeService.checkedSelection(actor,request.getScopeSelection()==null?binding.selection():request.getScopeSelection()));
        request.setAuthorizedScope(scopeService.authorize(actor, session, request.getRunId(), request.getScopeSelection(),
                Boolean.TRUE.equals(request.getScopeConfirmed()), request.getExpectedBindingVersion(), request.getRetryOfRunId(), false));
    }

    @GetMapping("/sessions/{sessionId}/scope")
    public ResponseEntity<AgentCommonResponse<com.nexus.chat.service.agent.scope.ScopeDtos.Binding>> getScope(@PathVariable String sessionId, HttpServletRequest http) {
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(http), scopeService.get(requireUserId(http), sessionId)));
    }

    @PutMapping("/sessions/{sessionId}/scope")
    public ResponseEntity<AgentCommonResponse<com.nexus.chat.service.agent.scope.ScopeDtos.Binding>> putScope(@PathVariable String sessionId,
            @RequestBody com.nexus.chat.service.agent.scope.ScopeDtos.Update update, HttpServletRequest http) {
        agentSessionService.mustOwn(requireUserId(http),sessionId);
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(http), scopeService.update(requireUserId(http), sessionId, update)));
    }

    /** Owned role directory only: no session binding, snapshot or read grant. */
    @GetMapping("/presets")
    public ResponseEntity<AgentCommonResponse<List<AgentSessionService.PresetCatalogItem>>> listPresets(
            HttpServletRequest httpRequest
    ) {
        Long userId = requireUserId(httpRequest);
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(httpRequest),
                agentSessionService.listPresetsForUser(userId)));
    }

    /** Only this explicit consent command may create the initial current read Scope; it never starts a model/run. */
    @PostMapping("/sessions/{sessionId}/summary-scope")
    public ResponseEntity<AgentCommonResponse<com.nexus.chat.service.agent.scope.ScopeDtos.SummaryScopeAuthorization>> confirmSummaryScope(
            @PathVariable String sessionId,
            @Valid @RequestBody com.nexus.chat.service.agent.scope.ScopeDtos.SummaryScopeRequest request,
            HttpServletRequest http) {
        Long actor = com.nexus.chat.security.CurrentUser.require(requireUserId(http));
        requireScopeAuthority();
        var owned = agentSessionService.mustOwn(actor, sessionId);
        if (request == null) throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Explicit summary read consent is required");
        if (!actor.equals(owned.getUserId()) || !sessionId.equals(owned.getSessionId())
                || owned.getBoundChatId() != null && !owned.getBoundChatId().equals(request.chatId()))
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Summary read Scope requires the current owned session/chat");
        var authorization = scopeService.confirmSummaryScope(actor, sessionId, request);
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(http), authorization));
    }

    @GetMapping("/sessions/{sessionId}/message-author")
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> messageAuthorBinding(
            @PathVariable String sessionId, HttpServletRequest http) {
        com.nexus.chat.security.CurrentUser.require(requireUserId(http));
        if (messageAuthorBindings == null) throw new AgentException(
                AgentErrorCode.AGENT_AUTHZ_40301, "Agent message authors are disabled");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("binding", messageAuthorBindings.get(sessionId).orElse(null));
        data.put("agents", messageAuthorBindings.availableActors(sessionId));
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(http), data));
    }

    @PutMapping("/sessions/{sessionId}/message-author")
    public ResponseEntity<AgentCommonResponse<com.nexus.chat.model.AgentSessionActorBinding>> bindMessageAuthor(
            @PathVariable String sessionId, @RequestBody Map<String, Object> body, HttpServletRequest http) {
        com.nexus.chat.security.CurrentUser.require(requireUserId(http));
        if (messageAuthorBindings == null) throw new AgentException(
                AgentErrorCode.AGENT_AUTHZ_40301, "Agent message authors are disabled");
        var selection = com.nexus.chat.dto.agent.AgentMessageDtos.BindingSelection.read(body);
        var binding = messageAuthorBindings.bind(sessionId, selection.agentId(), selection.providerId(),
                selection.expectedBindingVersion());
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(http), binding));
    }

    @PostMapping(value = "/sessions/{sessionId}/message-drafts/stream", produces = "text/event-stream")
    public void generateMessageDraft(@PathVariable String sessionId, @RequestBody Map<String, Object> body,
            HttpServletRequest http, HttpServletResponse response) throws IOException {
        com.nexus.chat.security.CurrentUser.require(requireUserId(http));
        if (httpMessageProtocol(http) != com.nexus.chat.model.MessageProtocol.TYPED_AUTHOR_V1) {
            response.setStatus(426);
            response.setHeader("Upgrade", com.nexus.chat.model.MessageProtocol.HTTP_TYPED);
            response.setHeader(com.nexus.chat.model.MessageProtocol.HEADER, com.nexus.chat.model.MessageProtocol.HTTP_TYPED);
            return;
        }
        if (messageAuthorBindings == null || messageDrafts == null) throw new AgentException(
                AgentErrorCode.AGENT_AUTHZ_40301, "Agent message drafts are disabled");
        var selected = com.nexus.chat.dto.agent.AgentMessageDtos.Generation.read(body);
        var binding = messageAuthorBindings.requireCurrent(sessionId);
        // Reuse the real persistent run/SSE producer. This generates only; no message writer or confirmation here.
        chatStream(sessionId, selected.command(binding.providerId(), binding.targetChatId()), null, http, response);
    }

    @PostMapping("/sessions/{sessionId}/runs/{runId}/message-draft")
    public ResponseEntity<AgentCommonResponse<com.nexus.chat.service.AgentMessageDraftService.AuthorizedDraft>> generatedMessageDraft(
            @PathVariable String sessionId, @PathVariable String runId,
            @RequestBody(required = false) Map<String, Object> body, HttpServletRequest http) {
        com.nexus.chat.security.CurrentUser.require(requireUserId(http));
        if (httpMessageProtocol(http) != com.nexus.chat.model.MessageProtocol.TYPED_AUTHOR_V1) {
            return ResponseEntity.status(426).header("Upgrade", com.nexus.chat.model.MessageProtocol.HTTP_TYPED)
                    .header(com.nexus.chat.model.MessageProtocol.HEADER, com.nexus.chat.model.MessageProtocol.HTTP_TYPED).build();
        }
        if (body != null && !body.isEmpty()) throw new IllegalArgumentException("Only the owned session/run identifiers are accepted");
        if (messageDrafts == null) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Agent message drafts are disabled");
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(http), messageDrafts.resolveGenerated(sessionId, runId)));
    }

    @PostMapping("/sessions/{sessionId}/runs/{runId}/message-confirmation")
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> confirmMessageDraft(
            @PathVariable String sessionId, @PathVariable String runId,
            @RequestBody Map<String, Object> body, HttpServletRequest http) {
        com.nexus.chat.security.CurrentUser.require(requireUserId(http));
        if (httpMessageProtocol(http) != com.nexus.chat.model.MessageProtocol.TYPED_AUTHOR_V1) {
            return ResponseEntity.status(426).header("Upgrade", com.nexus.chat.model.MessageProtocol.HTTP_TYPED)
                    .header(com.nexus.chat.model.MessageProtocol.HEADER, com.nexus.chat.model.MessageProtocol.HTTP_TYPED).build();
        }
        if (messageDrafts == null || messageService == null) throw new AgentException(
                AgentErrorCode.AGENT_AUTHZ_40301, "Agent message confirmation is disabled");
        var request = com.nexus.chat.dto.agent.AgentMessageDtos.Confirmation.read(body);
        var grant = messageDrafts.prepareConfirmation(sessionId, runId, request.authorizationId(), request.clientMsgId());
        // Preparation has ended. The only message write is the original transactional submit, which re-reads everything.
        com.nexus.chat.dto.MessageDTO saved = messageService.submit(grant.submission());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("messageId", saved.getId()); data.put("chatId", saved.getChatId());
        data.put("clientMsgId", saved.getClientMsgId()); data.put("message", saved);
        data.put("publishedAt", saved.getCreatedAt() == null ? null : saved.getCreatedAt().toString());
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(http), data));
    }

    private com.nexus.chat.model.MessageProtocol httpMessageProtocol(HttpServletRequest request) {
        var values = request.getHeaders(com.nexus.chat.model.MessageProtocol.HEADER);
        var headers = values == null ? List.<String>of() : Collections.list(values);
        try { return com.nexus.chat.model.MessageProtocol.declaredHttp(headers.isEmpty() ? null : headers); }
        catch (IllegalArgumentException invalid) { throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, "Invalid message protocol"); }
    }

    @PostMapping("/sessions")
    @org.springframework.transaction.annotation.Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> createSession(
            @Valid @RequestBody AgentSessionAndChatDtos.CreateSessionRequest request,
            HttpServletRequest httpRequest
    ) {
        Long userId = requireUserId(httpRequest);
        String requestId = ensureRequestId(httpRequest);
        var selection=scopeService.checkedSelection(userId,scopeResources.selectionForChat(userId,request.getBoundChatId()));
        if (request.getParentSessionId() != null && request.getBoundChatId() != null) {
            var parentScope = scopeService.get(userId, request.getParentSessionId());
            selection = new com.nexus.chat.service.agent.scope.ScopeDtos.Selection(selection.targets(), parentScope.selection().timeRange());
        }
        var initialScope = request.getParentSessionId() != null && request.getBoundChatId() == null ? null : selection;
        var created = agentSessionService.createRequestedSession(userId, request, initialScope);

        Map<String, Object> data = new LinkedHashMap<>();
        if (request.getCreationRequestId() != null) data.put("creationRequestId", request.getCreationRequestId());
        data.put("sessionId", created.getSessionId());
        data.put("entryMode", request.getEntryMode().name());
        data.put("title", created.getTitle());
        data.put("boundChatId", request.getBoundChatId());
        data.put("parentSessionId", created.getParentSessionId());
        data.put("originRunId", created.getOriginRunId());
        data.put("scope", created.getScope());
        data.put("createdAt", created.getCreatedAt());
        data.put("updatedAt", created.getUpdatedAt());
        data.put("ownerUserId", userId);
        if (created.getPresetSnapshot() != null) data.put("presetSnapshot", created.getPresetSnapshot());
        return ResponseEntity.ok(AgentCommonResponse.ok(requestId, data));
    }

    @PostMapping("/sessions/sync")
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> ensureSyncSession(
            @Valid @RequestBody AgentSessionAndChatDtos.EnsureSyncSessionRequest request,
            HttpServletRequest httpRequest
    ) {
        Long userId = requireUserId(httpRequest);
        String requestId = ensureRequestId(httpRequest);
        requireScopeAuthority();
        checkChatMembershipIfPresent(userId, request.getChatId());
        AgentEnums.OperationType entryMode = request.getEntryMode() == null
                ? AgentEnums.OperationType.ASSISTANT_CHAT
                : request.getEntryMode();
        if (entryMode != AgentEnums.OperationType.ASSISTANT_CHAT) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Only ASSISTANT_CHAT entryMode is supported for sync sessions");
        }
        String normalizedSourceKey = AgentWorkspaceService.normalizeStrictSourceKey(request.getSourceKey());
        if (normalizedSourceKey == null) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "sourceKey is required");
        }
        String reservationKey = userId + ":" + normalizedSourceKey;
        synchronized (syncLock(userId, normalizedSourceKey)) {
            Optional<String> existingSid = agentWorkspaceService.findSessionBySourceKey(userId, normalizedSourceKey);
            if (existingSid.isEmpty()) {
                String reserved = syncSessionReservations.get(reservationKey);
                if (reserved != null) {
                    if (agentSessionService.findOwned(userId, reserved).isPresent()) {
                        existingSid = Optional.of(reserved);
                    } else {
                        syncSessionReservations.remove(reservationKey, reserved);
                    }
                }
            }
            if (existingSid.isPresent()) {
                String sid = existingSid.get();
                var entity = agentSessionService.mustOwn(userId, sid);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("sessionId", sid);
                data.put("reused", true);
                data.put("entryMode", entryMode.name());
                data.put("title", entity.getTitle());
                data.put("boundChatId", entity.getBoundChatId());
                data.put("scope", scopeService.get(userId, sid));
                data.put("attachment", agentWorkspaceService.findAttachmentBySourceKey(userId, sid, normalizedSourceKey).orElse(null));
                data.put("tasks", agentWorkspaceService.listTasks(userId, sid));
                data.put("createdAt", entity.getCreatedAt() == null ? null : entity.getCreatedAt().toString());
                data.put("updatedAt", entity.getUpdatedAt() == null ? null : entity.getUpdatedAt().toString());
                data.put("ownerUserId", userId);
                return ResponseEntity.ok(AgentCommonResponse.ok(requestId, data));
            }

            // Never auto-authorize reading the source chat; initial scope stays empty until user confirms.
            var selection = scopeService.checkedSelection(userId, scopeResources.selectionForChat(userId, null));
            // Service transaction commits inside the existing source-key lock, before reservation.
            AgentSessionDtos.SessionView created = agentSessionService.createWithScope(userId, request.getTitle(),
                    null, null, null, selection);
            var scope = created.getScope();
            if (syncSessionReservations.size() >= MAX_SYNC_RESERVATIONS) {
                syncSessionReservations.clear();
            }
            syncSessionReservations.put(reservationKey, created.getSessionId());

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("sessionId", created.getSessionId());
            data.put("reused", false);
            data.put("entryMode", entryMode.name());
            data.put("title", created.getTitle());
            data.put("boundChatId", null);
            data.put("scope", scope);
            data.put("attachment", null);
            data.put("tasks", List.of());
            data.put("createdAt", created.getCreatedAt());
            data.put("updatedAt", created.getUpdatedAt());
            data.put("ownerUserId", userId);
            return ResponseEntity.ok(AgentCommonResponse.ok(requestId, data));
        }
    }

    @GetMapping("/sessions")
    public ResponseEntity<AgentCommonResponse<List<AgentSessionDtos.SessionView>>> listSessions(HttpServletRequest httpRequest) {
        Long userId = requireUserId(httpRequest);
        var sessions = agentSessionService.listForUser(userId);
        for (var session : sessions) {
            try {
                session.setScope(session.getParentSessionId() == null
                        ? readSessionBinding(userId, session.getSessionId(), session.getPresetSnapshot(), session.getScopeContractVersion())
                        : scopeService.get(userId, session.getSessionId()));
            } catch (org.springframework.web.server.ResponseStatusException unavailable) {
                if (unavailable.getStatusCode().is5xxServerError()) throw unavailable;
                boolean pending = scopeService.isDeletePending(userId, session.getSessionId());
                if (unavailable instanceof com.nexus.chat.service.agent.scope.AgentScopeService.MissingScopeBindingException
                        && (session.getPresetSnapshot() != null || session.getScopeContractVersion() != null) && !pending)
                    throw unavailable; // A marked/bound session is not silently downgraded to legacy.
                session.setScope(null); session.setScopeUnavailable(true); session.setDeletePending(pending);
            }
        }
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(httpRequest), sessions));
    }

    @GetMapping("/sessions/{sessionId}/children")
    public ResponseEntity<AgentCommonResponse<List<AgentSessionDtos.SessionView>>> childSessions(@PathVariable String sessionId, HttpServletRequest http) {
        Long actor = requireUserId(http);
        var children = agentSessionService.childrenForUser(actor, sessionId);
        children.forEach(child -> child.setScope(scopeService.get(actor, child.getSessionId())));
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(http), children));
    }

    /** Only the explicit NULL lifecycle fact plus NULL persona permits an absent historical binding. */
    private com.nexus.chat.service.agent.scope.ScopeDtos.Binding readSessionBinding(Long actor, String session,
            AgentSessionDtos.PresetSnapshot preset, Integer scopeContractVersion) {
        requireScopeAuthority();
        try { return scopeService.get(actor, session); }
        catch (com.nexus.chat.service.agent.scope.AgentScopeService.MissingScopeBindingException missing) {
            if (preset != null || scopeContractVersion != null) throw missing;
            return null; // Display compatibility only; never creates a binding or authorizes a turn.
        }
    }

    @GetMapping("/sessions/{sessionId}")
    public ResponseEntity<AgentCommonResponse<Map<String,Object>>> getSession(@PathVariable String sessionId,HttpServletRequest http) {
        Long actor=requireUserId(http);var entity=agentSessionService.mustOwn(actor,sessionId);
        Map<String,Object> data=new LinkedHashMap<>();data.put("sessionId",sessionId);data.put("title",entity.getTitle());
        data.put("boundChatId",entity.getBoundChatId());data.put("parentSessionId",entity.getParentSessionId());
        data.put("originRunId",entity.getOriginRunId());
        var preset = agentSessionService.presetSnapshotForUser(actor, sessionId);
        data.put("scope",entity.getParentSessionId() == null
                ? readSessionBinding(actor,sessionId,preset,entity.getScopeContractVersion()) : scopeService.get(actor,sessionId));
        if (preset != null) data.put("presetSnapshot", preset);
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(http),data));
    }

    @PatchMapping("/sessions/{sessionId}")
    public ResponseEntity<AgentCommonResponse<AgentSessionDtos.SessionView>> renameSession(
            @PathVariable String sessionId,
            @Valid @RequestBody AgentSessionDtos.RenameRequest request,
            HttpServletRequest httpRequest
    ) {
        Long userId = requireUserId(httpRequest);
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(httpRequest),
                agentSessionService.rename(userId, sessionId, request.getTitle())));
    }

    @DeleteMapping("/sessions/{sessionId}")
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> deleteSession(
            @PathVariable String sessionId,
            HttpServletRequest httpRequest
    ) {
        Long userId = requireUserId(httpRequest);
        agentSessionService.mustOwn(userId, sessionId);
        requireScopeAuthority();
        // This transaction ends before the RPC: failed purge must not resurrect old grants.
        agentSessionService.prepareDelete(userId, sessionId);
        purgeDerived(userId, sessionId, ensureRequestId(httpRequest));
        agentSessionService.delete(userId, sessionId);
        String prefix = userId + ":";
        syncSessionReservations.entrySet().removeIf(entry -> entry.getKey().startsWith(prefix) && sessionId.equals(entry.getValue()));
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(httpRequest), Map.of("deleted", true)));
    }

    @GetMapping("/sessions/{sessionId}/messages")
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> sessionMessages(
            @PathVariable String sessionId,
            HttpServletRequest httpRequest
    ) {
        Long userId = requireUserId(httpRequest);
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(httpRequest),
                Map.of("sessionId", sessionId, "messages", agentSessionService.messagesOf(userId, sessionId))));
    }

    private void prepareAnchoredSummary(Long userId, AgentSessionAndChatDtos.SessionChatRequest request) {
        if (request.getOperationType() != AgentEnums.OperationType.CHAT_SUMMARY) {
            if (request.getAnchorMessageId() != null || request.getSummarySource() != null)
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Summary sources are only supported for CHAT_SUMMARY");
            return;
        }
        if (request.getSummarySource() == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK) {
            com.nexus.chat.security.CurrentUser.require(userId);
            if (request.getInput() != null || !request.getUnsupportedFields().isEmpty()
                    || request.getAnchorMessageId() != null || request.getSourceMessageId() != null
                    || request.getReplyToMessageId() != null || request.getChatContext() == null
                    || request.getChatContext().getChatId() == null || request.getChatContext().getChatId() < 1
                    || request.getScopeSelection() != null || request.getScopeConfirmed() != null || request.getRetryOfRunId() != null
                    || request.getLinkedKbId() != null || request.getAttachmentIds() != null && !request.getAttachmentIds().isEmpty()
                    || request.getOptions() != null && (request.getOptions().getVisibility() != AgentEnums.Visibility.PRIVATE_ONLY
                        || Boolean.TRUE.equals(request.getOptions().getCollaborationEnabled())
                        || Boolean.TRUE.equals(request.getOptions().getWebSearchEnabled()))) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001,
                        "READ_WATERMARK selects only the current chat; no input, anchor, scope confirmation/override, retry or write grant is accepted");
            }
            return; // Java's run capture supplies the prompt and the only real anchor/range.
        }
        if (request.getSummarySource() == null && request.getAnchorMessageId() == null
                && request.getSourceMessageId() == null && request.getReplyToMessageId() == null) return;
        com.nexus.chat.security.CurrentUser.require(userId); // JWT UID must equal the authenticated current account.
        Long anchor = request.getAnchorMessageId() != null ? request.getAnchorMessageId() : request.getSourceMessageId();
        if (anchor == null || anchor < 1 || request.getReplyToMessageId() != null
                || request.getSourceMessageId() != null && !anchor.equals(request.getSourceMessageId())) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "A single real anchor in the current chat, not a reply/publish target, is required");
        }
        request.setSummarySource(AgentSessionAndChatDtos.SummarySource.MESSAGE_ANCHOR);
        request.setAnchorMessageId(anchor); // The old sourceMessageId summary form remains an ID-only alias.
        request.setInput("总结本聊天从明确选中的真实消息起（inclusive）至服务端确定的有界终点；只生成私有产物，不发送或更新读取水位。");
    }

    @PostMapping("/sessions/{sessionId}/chat")
    public ResponseEntity<AgentCommonResponse<AgentSessionAndChatDtos.ChatAnswerData>> chat(
            @PathVariable String sessionId,
            @Valid @RequestBody AgentSessionAndChatDtos.SessionChatRequest request,
            HttpServletRequest httpRequest
    ) {
        Long userId = requireUserId(httpRequest);
        prepareAnchoredSummary(userId, request);
        if (request.getAnchorMessageId() != null || request.getSummarySource() != null) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Sourced summaries require the existing persistent chat stream/run path");
        }
        String username = getUsername(httpRequest);
        String requestId = ensureRequestId(httpRequest);
        var ownedSession = agentSessionService.mustOwn(userId, sessionId);
        requireOwnedRetry(userId, sessionId, request);
        authorizeTurn(userId, sessionId, request);
        String traceId = "tr_" + UUID.randomUUID().toString().replace("-", "");
        checkChatMembershipIfPresent(userId, request.getChatContext() != null ? request.getChatContext().getChatId() : null);
        agentSessionService.touchAndAutoTitle(userId, sessionId, request.getInput());

        Map<String, Object> received = agentGatewayService.invokeNonStream(userId, username, traceId, sessionId, request);
        if (ownedSession.getPresetSnapshotJson() != null)
            AgentGatewayService.requireValidPresetInvokeResponse(received);
        Map<String, Object> raw = new LinkedHashMap<>(received);
        // The answer may quote chat content: confirm the grant is still live before releasing it.
        scopeService.validate(userId, sessionId, request.getRunId(), request.getAuthorizedScope());
        raw.put("scope",request.getAuthorizedScope());
        raw.put("runId",request.getRunId());
        Map<String, Object> result = (Map<String, Object>) raw.getOrDefault("result", Map.of());

        AgentSessionAndChatDtos.ChatAnswerData data = new AgentSessionAndChatDtos.ChatAnswerData();
        data.setAnswer((String) result.getOrDefault("answer", ""));
        data.setOperationType(request.getOperationType());
        data.setFinishReason((String) result.getOrDefault("finishReason", "stop"));
        data.setRaw(raw);

        Object toolCallsObj = result.get("toolCalls");
        if (toolCallsObj instanceof List<?> list) {
            List<AgentSessionAndChatDtos.ToolCallSummary> toolCalls = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    AgentSessionAndChatDtos.ToolCallSummary t = new AgentSessionAndChatDtos.ToolCallSummary();
                    t.setToolName((String) m.get("toolName"));
                    t.setStatus((String) m.get("status"));
                    Object latency = m.get("latencyMs");
                    t.setLatencyMs(latency instanceof Number n ? n.intValue() : null);
                    toolCalls.add(t);
                }
            }
            data.setToolCalls(toolCalls);
        }

        if (result.get("usage") instanceof Map<?, ?> usageMap) {
            AgentSessionAndChatDtos.TokenUsage usage = new AgentSessionAndChatDtos.TokenUsage();
            usage.setInputTokens(toInt(usageMap.get("inputTokens")));
            usage.setOutputTokens(toInt(usageMap.get("outputTokens")));
            usage.setTotalTokens(toInt(usageMap.get("totalTokens")));
            data.setUsage(usage);
        }

        return ResponseEntity.ok(AgentCommonResponse.ok(requestId, data));
    }

    @PostMapping(value = "/sessions/{sessionId}/chat/stream", produces = "text/event-stream")
    public void chatStreamRaw(@PathVariable String sessionId,
            @RequestBody com.fasterxml.jackson.databind.JsonNode root,
            @RequestHeader(value="X-Trace-Id",required=false) String clientTraceId,
            HttpServletRequest httpRequest,HttpServletResponse httpResponse)
            throws IOException,org.springframework.web.bind.MethodArgumentNotValidException {
        Long actor=requireUserId(httpRequest);
        if (workbenchParser == null) throw com.nexus.chat.service.agent.workbench.WorkbenchException.unavailable("reader_config_invalid");
        com.nexus.chat.dto.agent.WorkbenchDtos.ParsedChatRequest parsed;
        try { parsed=workbenchParser.parse(root,actor); }
        catch(com.nexus.chat.service.agent.workbench.WorkbenchValidationException invalid){
            try {
                var parameter=new org.springframework.core.MethodParameter(AgentController.class.getMethod("chatStreamRaw",String.class,
                    com.fasterxml.jackson.databind.JsonNode.class,String.class,HttpServletRequest.class,HttpServletResponse.class),1);
                throw new org.springframework.web.bind.MethodArgumentNotValidException(parameter,invalid.errors());
            } catch(NoSuchMethodException impossible){throw new IllegalStateException(impossible);}
        }
        if(parsed.workbench()!=null&&clientTraceId!=null&&!clientTraceId.matches("[A-Za-z0-9_-]{1,128}"))
            throw com.nexus.chat.service.agent.workbench.WorkbenchException.invalid("bad_trace_id");
        chatStream(sessionId,parsed.request(),clientTraceId,httpRequest,httpResponse);
    }

    /** Unmapped Java compatibility entry; MVC requests go through the complete
     * root parser above before the original typed retry/authorization pipeline. */
    public void chatStream(
            @PathVariable String sessionId,
            @Valid @RequestBody AgentSessionAndChatDtos.SessionChatRequest request,
            @RequestHeader(value = "X-Trace-Id", required = false) String clientTraceId,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse
    ) throws IOException {
        Long userId = requireUserId(httpRequest);
        if (request.getWorkbench() != null && (request.getAnchorMessageId() != null
                || request.getSourceMessageId() != null || request.getReplyToMessageId() != null)) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001,
                    "Workbench tasks cannot carry M3 message anchor or reply references");
        }
        prepareAnchoredSummary(userId, request);
        String username = getUsername(httpRequest);
        String traceId = (clientTraceId == null || clientTraceId.isBlank())
                ? "tr_" + UUID.randomUUID().toString().replace("-", "")
                : clientTraceId;
        checkChatMembershipIfPresent(userId, request.getChatContext() != null ? request.getChatContext().getChatId() : null);
        agentSessionService.mustOwn(userId, sessionId);
        requireOwnedRetry(userId, sessionId, request);
        authorizeTurn(userId, sessionId, request);
        if (request.getRunId() == null || request.getRunId().isBlank()) {
            request.setRunId("run_" + UUID.randomUUID().toString().replace("-", ""));
        }
        if (request.getAttachmentIds() != null && !request.getAttachmentIds().isEmpty()) {
            request.setResolvedAttachments(
                    agentWorkspaceService.resolveAttachments(userId, sessionId, request.getAttachmentIds()));
        }
        String generation;
        try {
            if (request.getWorkbench() != null) {
                generation = agentRunService.beginWorkbenchWriter(userId, sessionId, request.getRunId(), request, traceId);
            } else if (request.getOperationType() != AgentEnums.OperationType.CHAT_SUMMARY
                    && (request.getSourceMessageId() != null || request.getReplyToMessageId() != null)) {
                generation = agentRunService.beginReplyWriter(userId, sessionId, request.getRunId(), request,
                        request.getSourceMessageId(), request.getReplyToMessageId());
            } else {
                generation = agentRunService.beginWriter(userId, sessionId, request.getRunId(), request);
            }
        } catch (com.nexus.chat.service.agent.tool.AgentToolException badReference) {
            if (request.getOperationType() != AgentEnums.OperationType.CHAT_SUMMARY) throw badReference;
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, badReference.getMessage());
        }
        // Auto-title from the first user message + bump updated_at; the Python orchestrator
        // is responsible for actually appending this turn to short-term memory.
        agentSessionService.touchAndAutoTitle(userId, sessionId, request.getInput());

        // Drive the stream synchronously on the request thread so we never let Spring's async
        // dispatch close the response prematurely (which previously produced
        // net::ERR_INCOMPLETE_CHUNKED_ENCODING in the browser).
        httpResponse.setStatus(HttpServletResponse.SC_OK);
        httpResponse.setContentType("text/event-stream;charset=UTF-8");
        httpResponse.setHeader("Cache-Control", "no-cache, no-transform");
        httpResponse.setHeader("Connection", "keep-alive");
        httpResponse.setHeader("X-Accel-Buffering", "no"); // disable buffering for nginx-like proxies
        httpResponse.setHeader("X-Trace-Id", traceId);

        OutputStream out = httpResponse.getOutputStream();
        try {
            if (request.getSummaryContext() != null) {
                var context = agentRunService.summaryContextForWriter(userId, sessionId, request.getRunId(), generation);
                // Standalone Java metadata: no invented Python attempt/sequence and no second delta.
                String frame = "event: summary_context\ndata: " + new com.fasterxml.jackson.databind.ObjectMapper()
                        .writeValueAsString(Map.of("runId", request.getRunId(), "summaryContext", context)) + "\n\n";
                out.write(frame.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.flush();
            }
            agentGatewayService.streamPythonRaw(userId, username, traceId, sessionId, request,
                    new SseRecordingOutputStream(out, (name, data) -> { },
                            agentRunService, userId, sessionId, request.getRunId(), generation));
            out.flush();
        } finally {
            // Even a disconnect ends the run: what was recorded is what happened.
            agentRunService.finish(userId, sessionId, request.getRunId(), generation);
        }
    }

    @GetMapping("/sessions/{sessionId}/runs")
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> listRuns(
            @PathVariable String sessionId, HttpServletRequest httpRequest) {
        Long userId = requireUserId(httpRequest);
        agentSessionService.mustOwn(userId, sessionId);
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(httpRequest),
                Map.of("runs", agentRunService.list(userId, sessionId))));
    }

    @GetMapping("/sessions/{sessionId}/runs/pending")
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> pendingRuns(
            @PathVariable String sessionId, HttpServletRequest httpRequest) {
        Long userId = requireUserId(httpRequest);
        agentSessionService.mustOwn(userId, sessionId);
        String traceId = ensureRequestId(httpRequest);
        return ResponseEntity.ok(AgentCommonResponse.ok(traceId,
                agentGatewayService.pendingRuns(userId, traceId, sessionId)));
    }

    @PostMapping("/sessions/{sessionId}/runs/{runId}/cancel")
    public ResponseEntity<?> cancelRun(@PathVariable String sessionId, @PathVariable String runId,
                                       HttpServletRequest httpRequest) {
        Long userId = requireUserId(httpRequest);
        agentSessionService.mustOwn(userId, sessionId);
        if (!runId.matches("[A-Za-z0-9_-]{8,64}")) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Invalid run id");
        }
        boolean recorded = agentRunService.list(userId, sessionId).stream()
                .anyMatch(run -> runId.equals(run.get("runId")));
        if (!recorded) {
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Run does not belong to this session");
        }
        String traceId = ensureRequestId(httpRequest);
        ResponseEntity<?> upstream = agentGatewayService.cancelRun(userId, traceId, sessionId, runId);
        if (!upstream.getStatusCode().is2xxSuccessful()) return upstream;
        return ResponseEntity.status(upstream.getStatusCode()).body(AgentCommonResponse.ok(traceId, upstream.getBody()));
    }

    @PostMapping(value = "/sessions/{sessionId}/runs/{runId}/resume/stream", produces = "text/event-stream")
    public void resumeStream(@PathVariable String sessionId, @PathVariable String runId,
            @Valid @RequestBody AgentSessionAndChatDtos.ResumeRequest request,
            HttpServletRequest httpRequest, HttpServletResponse httpResponse) throws IOException {
        Long userId = requireUserId(httpRequest);
        agentSessionService.mustOwn(userId, sessionId);
        if (!runId.matches("[A-Za-z0-9_-]{8,64}")) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Invalid run id");
        }
        String traceId = "tr_" + UUID.randomUUID().toString().replace("-", "");
        httpResponse.setContentType("text/event-stream;charset=UTF-8");
        httpResponse.setHeader("Cache-Control", "no-cache, no-transform");
        httpResponse.setHeader("X-Accel-Buffering", "no");
        httpResponse.setHeader("X-Trace-Id", traceId);
        // Ownership of the run record first: a rejected request must not rotate the grant.
        boolean owned = agentRunService.list(userId, sessionId).stream()
                .anyMatch(run -> runId.equals(run.get("runId")));
        if (!owned) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Untrusted legacy checkpoint");
        requireScopeAuthority();
        Long providerId = agentRunService.messageProviderForResume(userId, sessionId, runId, request.getProviderId());
        if (agentRunService.isWorkbenchRun(userId, sessionId, runId)) {
            if (!Boolean.TRUE.equals(request.getScopeConfirmed())) {
                throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Explicit scope confirmation required");
            }
            var binding = scopeService.get(userId, sessionId);
            if (request.getExpectedBindingVersion() == null
                    || request.getExpectedBindingVersion().longValue() != binding.bindingVersion()) {
                throw new AgentException(AgentErrorCode.AGENT_SCOPE_40902, "Binding version conflict");
            }
        }
        // The run accepts the resume before its grant is rotated; a duplicate request is refused there.
        // Workbench runs validate their immutable persisted scope without grant rotation inside resumeWriter.
        var lease = agentRunService.resumeWriter(userId, sessionId, runId, traceId,
                () -> scopeService.authorize(userId, sessionId, runId, null,
                        Boolean.TRUE.equals(request.getScopeConfirmed()), request.getExpectedBindingVersion(), null, true));
        var resumedScope = lease.scope();
        String generation = lease.generation();
        OutputStream out = httpResponse.getOutputStream();
        try {
            agentGatewayService.resumePythonRaw(userId, getUsername(httpRequest), traceId, sessionId,
                    runId, providerId, resumedScope,
                    new SseRecordingOutputStream(out, (name, data) -> { },
                            agentRunService, userId, sessionId, runId, generation));
            out.flush();
        } finally {
            // A finished run that was only handed back must keep its recorded outcome.
            agentRunService.finish(userId, sessionId, runId, generation);
        }
    }

    @DeleteMapping("/sessions/{sessionId}/memory")
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> clearSessionMemory(
            @PathVariable String sessionId,
            HttpServletRequest httpRequest
    ) {
        Long userId = requireUserId(httpRequest);
        agentSessionService.mustOwn(userId, sessionId);
        revokeScopeIfPresent(userId, sessionId, false);
        purgeDerived(userId, sessionId, ensureRequestId(httpRequest));
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(httpRequest), Map.of("cleared", true)));
    }

    @DeleteMapping("/memory/{memoryId}")
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> disableMemory(
            @PathVariable Long memoryId,
            HttpServletRequest httpRequest
    ) {
        Long userId = requireUserId(httpRequest);
        agentMemoryService.disableLongTerm(memoryId, userId, "user_delete");
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(httpRequest), Map.of("disabled", true)));
    }

    @PostMapping("/memory/reset")
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> resetMemory(HttpServletRequest httpRequest) {
        Long userId = requireUserId(httpRequest);
        agentMemoryService.resetLongTerm(userId);
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(httpRequest), Map.of("reset", true)));
    }

    @PostMapping("/chats/{chatId}/summarize")
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> summarize(
            @PathVariable Long chatId,
            @Valid @RequestBody AgentModeBDtos.SummarizeRequest request,
            HttpServletRequest httpRequest
    ) {
        Long userId = requireUserId(httpRequest);
        String username = getUsername(httpRequest);
        checkChatMembershipIfPresent(userId, chatId);
        if (request.getVisibility() != null && request.getVisibility() != AgentEnums.Visibility.PRIVATE_ONLY) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Only PRIVATE_ONLY visibility is supported for chat summary");
        }
        String outputStyle = request.getOutputStyle() == null || request.getOutputStyle().isBlank()
                ? "BULLET" : request.getOutputStyle().trim();
        if (!"BULLET".equals(outputStyle)) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Unsupported outputStyle: " + outputStyle);
        }

        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("summaryRangeType", request.getSummaryRangeType().name());
        extra.put("rangeValue", request.getRangeValue() == null ? 80 : request.getRangeValue());
        extra.put("outputStyle", outputStyle);

        Map<String, Object> raw = agentGatewayService.invokeOneShot(
                userId, username, AgentEnums.OperationType.CHAT_SUMMARY,
                "总结本会话最近 " + extra.get("rangeValue") + " 条消息", chatId, request.getProviderId(), request.getExpectedProviderRevision(), extra);
        Map<String, Object> result = oneShotResult(raw);
        requireOneShotSuccess(result, "Chat summary");
        var evidence = requireOneShotEvidence(userId, chatId, null, AgentEnums.OperationType.CHAT_SUMMARY, raw, result);
        checkChatMembershipIfPresent(userId, chatId);
        if (!(result.get("answer") instanceof String summary) || summary.isBlank()) {
            throw new AgentException(AgentErrorCode.AGENT_MODEL_50202, "Chat summary returned empty content",
                    Map.of("finishReason", "invalid_output"));
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("summary", summary);
        data.put("providerId", raw.get("providerId"));
        data.put("providerRevision", raw.get("providerRevision"));
        data.put("participants", chatMemberRepository.findByChatId(chatId).stream().map(cm -> "u_" + cm.getUserId()).toList());
        data.put("messageCount", (long) ((List<?>) evidence.get("messageIds")).size());
        data.put("readEvidence", evidence);
        data.put("toolCalls", result.get("toolCalls"));
        data.put("usage", result.get("usage"));
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(httpRequest), data));
    }

    @PostMapping("/chats/{chatId}/todo-extract")
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> todoExtract(
            @PathVariable Long chatId,
            @Valid @RequestBody AgentModeBDtos.TodoExtractRequest request,
            HttpServletRequest httpRequest
    ) {
        Long userId = requireUserId(httpRequest);
        String username = getUsername(httpRequest);
        checkChatMembershipIfPresent(userId, chatId);
        if (request.getVisibility() != null && request.getVisibility() != AgentEnums.Visibility.PRIVATE_ONLY) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Only PRIVATE_ONLY visibility is supported for todo extraction");
        }

        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("summaryRangeType", request.getSummaryRangeType().name());
        extra.put("rangeValue", request.getRangeValue() == null ? 24 : request.getRangeValue());

        Map<String, Object> raw = agentGatewayService.invokeOneShot(
                userId, username, AgentEnums.OperationType.TODO_EXTRACT,
                "从最近的会话消息中提炼待办事项", chatId, request.getProviderId(), request.getExpectedProviderRevision(), extra);
        Map<String, Object> result = oneShotResult(raw);
        requireOneShotSuccess(result, "Todo extraction");
        var evidence = requireOneShotEvidence(userId, chatId, null, AgentEnums.OperationType.TODO_EXTRACT, raw, result);
        checkChatMembershipIfPresent(userId, chatId);
        Object todos = result.get("todos");
        if (!(todos instanceof List<?>)) {
            String outputError = result.get("outputError") instanceof String s && !s.isBlank() ? s : null;
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("finishReason", "invalid_output");
            if (outputError != null) details.put("outputError", outputError);
            throw new AgentException(AgentErrorCode.AGENT_MODEL_50202,
                    outputError != null ? outputError : "Todo extraction returned invalid structured output", details);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("todos", todos);
        data.put("providerId", raw.get("providerId"));
        data.put("providerRevision", raw.get("providerRevision"));
        data.put("messageCount", (long) ((List<?>) evidence.get("messageIds")).size());
        data.put("readEvidence", evidence);
        data.put("rawAnswer", result.getOrDefault("answer", ""));
        data.put("toolCalls", result.get("toolCalls"));
        data.put("usage", result.get("usage"));
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(httpRequest), data));
    }

    @PostMapping("/chats/{chatId}/reply-suggest")
    public ResponseEntity<AgentCommonResponse<AgentModeBDtos.ReplySuggestData>> replySuggest(
            @PathVariable Long chatId,
            @Valid @RequestBody AgentModeBDtos.ReplySuggestRequest request,
            HttpServletRequest httpRequest
    ) {
        Long userId = requireUserId(httpRequest);
        String username = getUsername(httpRequest);
        checkChatMembershipIfPresent(userId, chatId);
        if (request.getVisibility() != null && request.getVisibility() != AgentEnums.Visibility.PRIVATE_ONLY) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Only PRIVATE_ONLY visibility is supported for reply suggestion");
        }
        var target = messageRepository.findScopeAttribution(request.getTargetMessageId())
                .filter(m -> Objects.equals(m.getChatId(), chatId) && m.getCreatedAt()!=null)
                .orElseThrow(() -> new AgentException(AgentErrorCode.AGENT_PARAM_40001, "targetMessageId not in chat",
                        Map.of("targetMessageId", request.getTargetMessageId(), "chatId", chatId)));

        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("targetMessageId", request.getTargetMessageId());
        extra.put("tone", request.getTone());
        extra.put("length", request.getLength());

        Map<String, Object> raw = agentGatewayService.invokeOneShot(
                userId, username, AgentEnums.OperationType.REPLY_SUGGEST,
                "请先调用 get_message_by_id 读取 messageId=" + request.getTargetMessageId() + " 的授权正文，再据此生成回复建议；无法读取则不要编造回复", chatId, request.getProviderId(), request.getExpectedProviderRevision(), extra);
        Map<String, Object> result = oneShotResult(raw);
        requireOneShotSuccess(result, "Reply suggestion");
        var evidence = requireOneShotEvidence(userId, chatId, request.getTargetMessageId(), AgentEnums.OperationType.REPLY_SUGGEST, raw, result);
        checkChatMembershipIfPresent(userId, chatId);

        String outputError = result.get("outputError") instanceof String s && !s.isBlank() ? s : null;
        Object rawDraft = result.get("draft");
        if (!(rawDraft instanceof String draft) || draft.isBlank()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("finishReason", "invalid_output");
            if (outputError != null) details.put("outputError", outputError);
            throw new AgentException(AgentErrorCode.AGENT_MODEL_50202,
                    outputError != null ? outputError : "Reply suggestion returned invalid draft", details);
        }
        Object alternativesObj = result.get("alternatives");
        List<String> alternatives;
        if (alternativesObj == null) {
            alternatives = List.of();
        } else if (alternativesObj instanceof List<?> list && list.stream().allMatch(o -> o instanceof String)) {
            alternatives = list.stream().map(String.class::cast).map(String::trim).filter(s -> !s.isEmpty()).toList();
        } else {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("finishReason", "invalid_output");
            if (outputError != null) details.put("outputError", outputError);
            throw new AgentException(AgentErrorCode.AGENT_MODEL_50202,
                    outputError != null ? outputError : "Reply suggestion returned invalid alternatives", details);
        }

        AgentModeBDtos.ReplySuggestData data = new AgentModeBDtos.ReplySuggestData();
        data.setProviderId(raw.get("providerId") instanceof Number n ? n.longValue() : null);
        data.setProviderRevision(raw.get("providerRevision") instanceof String revision ? revision : null);
        data.setTargetMessageId(request.getTargetMessageId());
        data.setReadEvidence(evidence);
        data.setDraft(draft.trim());
        data.setAlternatives(alternatives);
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(httpRequest), data));
    }

    @PostMapping("/chats/{chatId}/reply-publish")
    public ResponseEntity<AgentCommonResponse<Map<String, Object>>> replyPublish(
            @PathVariable Long chatId,
            @Valid @RequestBody AgentModeBDtos.ReplyPublishRequest request,
            HttpServletRequest httpRequest
    ) {
        Long userId = requireUserId(httpRequest);
        checkChatMembershipIfPresent(userId, chatId);

        if (request.getDraft() == null || request.getDraft().isBlank()) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Reply draft must not be empty");
        }
        if (messageService == null) {
            throw new AgentException(AgentErrorCode.AGENT_SYS_50001, "Message publication unavailable");
        }
        String requestId = request.getClientMsgId();
        if (requestId == null || requestId.isBlank()) requestId = UUID.randomUUID().toString();
        // Explicit human adoption remains USER; legacy source labels never select an AGENT author or grant.
        com.nexus.chat.dto.MessageDTO saved = messageService.submit(com.nexus.chat.service.MessageSubmission.user(
                chatId, userId, request.getDraft(), Message.MessageType.text, null, requestId, request.getReplyToMessageId()));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("messageId", saved.getId());
        data.put("chatId", saved.getChatId());
        data.put("clientMsgId", saved.getClientMsgId());
        data.put("message", saved);
        data.put("publishedAt", saved.getCreatedAt() == null ? null : saved.getCreatedAt().toString());
        return ResponseEntity.ok(AgentCommonResponse.ok(ensureRequestId(httpRequest), data));
    }

    /**
     * The caller has already committed the generation bump/tombstone, so the old
     * grant is unreachable whatever happens below. Agent-side runs are purged first
     * and a failure there aborts: business history is not deleted behind a live
     * agent run. Everything after that is best effort, and the first failure is
     * still reported after the rest has been attempted.
     */
    private void purgeDerived(Long actor, String session, String trace) {
        // Authority first: whatever happens below, the old grant can no longer be used.
        revokeGrantsIfPresent(actor, session);
        // A failure here means the agent may still be writing, so no business history is
        // removed behind it. The generation bump already committed by the caller stands.
        agentGatewayService.purgeRuns(actor, trace, session);
        RuntimeException failure = null;
        for (Runnable cleanup : List.<Runnable>of(
                () -> agentMemoryService.purgeSession(actor,session),
                () -> agentRunService.deleteSession(actor,session),
                () -> agentWorkspaceService.deleteSession(actor,session))) {
            try { cleanup.run(); } catch(RuntimeException e) { if(failure == null) failure=e; }
        }
        if(failure != null) throw failure;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> oneShotResult(Map<String, Object> raw) {
        if (raw == null || !(raw.get("result") instanceof Map<?, ?> result)) throw invalidOneShotEvidence();
        return (Map<String, Object>) result;
    }

    /** Read counts come only from the typed Python evidence for this Java-issued
     * one-shot scope. A full-chat count, missing metadata or a failed tool is not
     * evidence, and an empty successful read is distinct from unknown. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> requireOneShotEvidence(Long actor, Long chatId, Long target,
            AgentEnums.OperationType operation, Map<String, Object> raw, Map<String, Object> result) {
        Object evidenceValue = result.get("readEvidence");
        var scope = raw.get("scope") instanceof com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope s ? s : null;
        if (!(evidenceValue instanceof Map<?, ?> evidence) || scope == null
                || !Objects.equals(evidenceId(evidence.get("actorUserId")), actor)
                || !Objects.equals(evidenceId(evidence.get("chatId")), chatId)
                || !operation.name().equals(evidence.get("operationType"))
                || !Objects.equals(scope.actorUserId(), actor) || !scope.chatIds().contains(chatId)
                || !scope.sessionId().equals(evidence.get("sessionId"))
                || !scope.runId().equals(evidence.get("runId"))
                || !scope.scopeKey().equals(evidence.get("scopeKey"))
                || !Objects.equals(evidenceId(evidence.get("sessionGeneration")), scope.sessionGeneration())
                || (target == null ? evidence.get("targetMessageId") != null : !Objects.equals(evidenceId(evidence.get("targetMessageId")), target))
                || !(evidence.get("messageIds") instanceof List<?> ids)
                || !(evidence.get("successfulCallIds") instanceof List<?> calls) || calls.isEmpty()
                || !(result.get("toolCalls") instanceof List<?> summaries)) {
            throw invalidOneShotEvidence();
        }
        Set<Long> uniqueIds = new LinkedHashSet<>();
        for (Object id : ids) {
            Long messageId = evidenceId(id);
            if (messageId == null || !uniqueIds.add(messageId)) throw invalidOneShotEvidence();
        }
        if (uniqueIds.size() > 200 || (target != null && !uniqueIds.equals(Set.of(target)))) throw invalidOneShotEvidence();
        String expected = target == null ? "get_recent_messages" : "get_message_by_id";
        Set<String> uniqueCalls = new LinkedHashSet<>();
        for (Object call : calls) {
            if (!(call instanceof String callId) || !callId.matches("[A-Za-z0-9_.:-]{1,128}") || !uniqueCalls.add(callId)
                    || summaries.stream().noneMatch(item -> item instanceof Map<?, ?> summary
                        && callId.equals(summary.get("callId")) && expected.equals(summary.get("toolName"))
                        && "SUCCESS".equals(summary.get("status")))) throw invalidOneShotEvidence();
        }
        return (Map<String, Object>) evidence;
    }

    private Long evidenceId(Object value) {
        if (!(value instanceof Integer) && !(value instanceof Long)) return null;
        long id = ((Number) value).longValue();
        return id > 0 ? id : null;
    }

    private AgentException invalidOneShotEvidence() {
        return new AgentException(AgentErrorCode.AGENT_MODEL_50202, "The requested chat or target was not successfully read",
                Map.of("finishReason", "invalid_output", "reason", "SOURCE_READ_REQUIRED"));
    }

    private void requireOneShotSuccess(Map<String, Object> result, String operationLabel) {
        Object finishReason = result.get("finishReason");
        if ("stop".equals(finishReason)) {
            return;
        }
        String finish = String.valueOf(finishReason);
        String outputError = result.get("outputError") instanceof String s && !s.isBlank() ? s : null;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("finishReason", finish);
        if (outputError != null) {
            details.put("outputError", outputError);
        }
        if ("timeout".equals(finish)) {
            throw new AgentException(AgentErrorCode.AGENT_TIMEOUT_50401, operationLabel + " timed out", details);
        }
        throw new AgentException(AgentErrorCode.AGENT_MODEL_50202,
                outputError != null ? outputError : operationLabel + " failed", details);
    }

    private Integer toInt(Object value) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        return null;
    }

    private void checkChatMembershipIfPresent(Long userId, Long chatId) {
        if (chatId == null) {
            return;
        }
        if (!chatMemberRepository.existsByChatIdAndUserId(chatId, userId)) {
            throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "No permission for this chat", Map.of("chatId", chatId));
        }
    }

    /** A retry may only name a run of this session; otherwise it would be a new question. */
    private void requireOwnedRetry(Long userId, String sessionId, AgentSessionAndChatDtos.SessionChatRequest request) {
        if (request.getRetryOfRunId() == null) return;
        boolean owned = agentRunService.list(userId, sessionId).stream()
                .anyMatch(run -> request.getRetryOfRunId().equals(run.get("runId")));
        if (!owned) {
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "The run being retried does not belong to this session");
        }
    }

    private Long requireUserId(HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            throw new AgentException(AgentErrorCode.AGENT_AUTH_40101, "JWT missing or invalid");
        }
        return jwtTokenProvider.getUserIdFromToken(auth.substring(7));
    }

    private String getUsername(HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        return jwtTokenProvider.getUsernameFromToken(auth.substring(7));
    }

    private String ensureRequestId(HttpServletRequest request) {
        String requestId = request.getHeader("X-Request-Id");
        return requestId == null || requestId.isBlank() ? UUID.randomUUID().toString() : requestId;
    }
}
