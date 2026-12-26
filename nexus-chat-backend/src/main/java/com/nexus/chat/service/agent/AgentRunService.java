package com.nexus.chat.service.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import com.nexus.chat.service.agent.workbench.CanonicalJsonV3;
import com.nexus.chat.service.agent.workbench.WorkbenchBootstrapService;
import com.nexus.chat.service.agent.workbench.WorkbenchException;
import com.nexus.chat.service.agent.workbench.WorkbenchJson;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.exception.agent.AgentErrorCode;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.AgentSessionActorBinding;
import com.nexus.chat.model.agent.AgentRunRecord;
import com.nexus.chat.repository.agent.AgentRunRecordRepository;
import com.nexus.chat.repository.agent.AgentSessionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Durable record of each agent run: what was asked, what the model produced, and
 * which tools, sources and artifacts it used.
 *
 * The record is the history the workbench restores, so it holds only what the
 * client was shown. Credentials, internal headers and attachment bodies never
 * enter it — attachments are referenced by ID, and their content lives in the
 * workspace.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentRunService {

    /** Event names the client is allowed to see; anything else is dropped unread. */
    static final Set<String> PUBLIC_EVENTS = Set.of(
            "meta", "stage", "reasoning", "agent_output", "tool_call", "tool_result",
            "sources", "artifact", "delta", "usage", "done", "error");

    /** Keys that would carry a credential or a raw header; removed wherever they appear. */
    private static final Set<String> SECRET_KEYS = Set.of(
            "apikey", "api_key", "authorization", "headers", "internaltoken", "internal_token",
            "signingsecret", "signing_secret", "x-model-api-key", "secret", "password", "token");

    private static final int TEXT_SAVE_INTERVAL = 20;
    private static final int TEXT_SAVE_MILLIS = 400;

    private final ObjectMapper mapper;
    private final AgentRunRecordRepository runs;
    private final AgentSessionRepository sessions;
    @org.springframework.beans.factory.annotation.Autowired
    private com.nexus.chat.service.agent.scope.AgentScopeService scopes;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.config.ChatParticipantSchema participantSchema;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.repository.JdbcAgentParticipantRepository messageActors;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AgentProviderService messageProviders;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.repository.MessageRepository messageReferences;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.repository.ChatMemberRepository readMembers;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.service.MessageRevisionService readRevisions;
    @org.springframework.beans.factory.annotation.Value("${agent.data-time-zone:Asia/Shanghai}")
    private String dataTimeZone = "Asia/Shanghai";
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.service.agent.workbench.WorkbenchBootstrapService workbenchBootstrap;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.service.agent.workbench.WorkbenchRegisteredRunStoreRouteResolver workbenchRegisteredRoutes;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.nexus.chat.service.agent.workbench.WorkbenchMetaAcceptanceService> workbenchMetaAcceptance;

    private void validateScope(Long actor, String session, String run, Map<String,Object> payload) {
        if (scopes == null) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Scope authority unavailable");
        scopes.validate(actor,session,run,mapper.convertValue(payload.get("scope"),com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope.class));
    }

    /**
     * Private run output needs a live grant. A run recorded before T2 has no scope
     * at all, so nothing can be re-confirmed for it: it is refused like any other
     * run without a live grant (the name is kept for its existing callers).
     */
    private void validateScopeOrLegacy(Long actor, String session, String run, Map<String,Object> payload) {
        // Artifacts are private output too: a run without a scope cannot hand them back.
        validateScope(actor, session, run, payload);
        validateSummaryContext(actor, session, run, payload);
    }

    /**
     * Payloads not yet written. Text arrives faster than it should be stored, so the
     * working copy lives here between saves and is what the next event and the
     * finish step build on.
     */
    private final Map<String, Map<String, Object>> pending = new java.util.concurrent.ConcurrentHashMap<>();

    // Fixed stripes never disappear while another handler is waiting.
    private final Object[] locks = java.util.stream.IntStream.range(0, 256)
            .mapToObj(i -> new Object()).toArray();
    private final Map<String, String> writers = new java.util.concurrent.ConcurrentHashMap<>();
    private Object lock(String runId) { return locks[runId == null ? 0 : (runId.hashCode() & 0x7fffffff) % locks.length]; }

    /** Opaque Java handler lease; never sent on the wire or stored in the payload. */
    public String beginWriter(Long userId, String sessionId, String runId,
                              AgentSessionAndChatDtos.SessionChatRequest request) {
        synchronized (lock(runId)) { begin(userId, sessionId, runId, request); return writers.get(runId); }
    }
    public String resumeWriter(Long userId, String sessionId, String runId, String traceId) {
        synchronized (lock(runId)) {
            Map<String, Object> result = resume(userId, sessionId, runId, traceId);
            return isSealed(result) ? null : writers.get(runId);
        }
    }
    /** A resume that was accepted: the writer lease (null when the outcome is only handed back) and its fresh receipt. */
    public record ResumeLease(String generation, com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope scope) {}

    /**
     * Accept the resume first, then rotate the grant. A request that is refused because the
     * run is already being resumed never reaches {@code authorize}, so it cannot revoke the
     * grant the attempt in flight is running under.
     */
    public ResumeLease resumeWriter(Long userId, String sessionId, String runId, String traceId,
            java.util.function.Supplier<com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope> authorize) {
        synchronized (lock(runId)) {
            Map<String, Object> payload = workingCopy(runId, owned(userId, sessionId, runId));
            if (!isSealed(payload) && Boolean.TRUE.equals(payload.get("resuming"))) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "This run is already being resumed");
            }
            if (payload.get("summaryContext") != null) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001,
                        "Anchored summaries are read artifacts: reload the durable run, or explicitly generate a fresh run from the anchor");
            }
            if (payload.get("workbenchRun") instanceof Map<?, ?>) {
                // Workbench manual resume: same run, new attempt, validate-only on the immutable persisted scope.
                // Never rotates/revokes the Workbench run's parentScope grant or replaces payload scope.
                if (scopes == null) throw new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Scope authority unavailable");
                var persisted = mapper.convertValue(payload.get("scope"),
                        com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope.class);
                var validated = scopes.validate(userId, sessionId, runId, persisted);
                return new ResumeLease(resumeWriter(userId, sessionId, runId, traceId), validated);
            }
            var scope = authorize.get();
            replaceScope(userId, sessionId, runId, scope);
            return new ResumeLease(resumeWriter(userId, sessionId, runId, traceId), scope);
        }
    }

    public boolean isWorkbenchRun(Long userId, String sessionId, String runId) {
        synchronized (lock(runId)) {
            Map<String, Object> payload = workingCopy(runId, owned(userId, sessionId, runId));
            return payload.get("workbenchRun") instanceof Map<?, ?>;
        }
    }
    /** Production handlers must use this overload; legacy unleased callers remain compatible. */
    public void record(Long userId, String sessionId, String runId, String generation,
                       String event, Map<String, Object> data) {
        synchronized (lock(runId)) {
            owned(userId, sessionId, runId);
            if (generation == null || !generation.equals(writers.get(runId))) return;
            if (!recordEvent(userId, sessionId, runId, event, data)) return;
            Map<String, Object> payload = workingCopy(runId, owned(userId, sessionId, runId));
            if (!(payload.get("workbenchRun") instanceof Map<?, ?>)) return;
            if (!(payload.get("workbenchAuthority") instanceof Map<?, ?> authority)
                    || !(authority.get("authorityVersion") instanceof Number version))
                throw com.nexus.chat.service.agent.workbench.WorkbenchException.conflict("caller_not_ready");
            var metaAcceptance = workbenchMetaAcceptance.getIfAvailable();
            if (metaAcceptance == null || workbenchBootstrap == null)
                throw com.nexus.chat.service.agent.workbench.WorkbenchException.conflict("caller_not_ready");
            var context = new com.nexus.chat.service.agent.workbench.WorkbenchMetaAcceptanceService.MetaAcceptanceContext(
                    userId, sessionId, runId, generation, mapper.valueToTree(data), version.longValue());
            workbenchBootstrap.atomic(() -> {
                metaAcceptance.acceptMetaAndProject(context);
                return null;
            });
        }
    }
    public Map<String, Object> finish(Long userId, String sessionId, String runId, String generation) {
        synchronized (lock(runId)) {
            if (generation == null || !generation.equals(writers.get(runId))) return view(owned(userId, sessionId, runId));
            return finish(userId, sessionId, runId);
        }
    }

    /** WB accepted-run definition and the original begin share one real
     * REQUIRED database transaction under the original handler stripe. */
    public String beginWorkbenchWriter(Long actor,String session,String run,
            AgentSessionAndChatDtos.SessionChatRequest request,String trace) {
        if(workbenchBootstrap==null)throw com.nexus.chat.service.agent.workbench.WorkbenchException.unavailable("reader_config_invalid");
        if(workbenchRegisteredRoutes==null)throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("caller_not_ready");
        var registration=workbenchRegisteredRoutes.register(actor,session,run,trace,request.getAuthorizedScope());
        synchronized(lock(run)) {
            record CreatedWriter(String generation,Map<String,Object> buffer) {}
            var createdWriter=new java.util.concurrent.atomic.AtomicReference<CreatedWriter>();
            try {
                String acceptedWriter=workbenchBootstrap.atomic(()->{
                    String previousGeneration=writers.get(run);
                    String generation;
                    try{generation=beginWriter(actor,session,run,request);}
                    finally{
                        String currentGeneration=writers.get(run);
                        if(currentGeneration!=null&&!java.util.Objects.equals(previousGeneration,currentGeneration))
                            createdWriter.set(new CreatedWriter(currentGeneration,pending.get(run)));
                    }
                    var accepted=workbenchBootstrap.captureAcceptedRun(actor,session,run,trace,request);
                    var context=accepted.context();if(context.actorUserId()!=actor||!session.equals(context.sessionId())||!run.equals(context.runId())||!trace.equals(context.invokeTraceId())||context.validatedRequest().request()!=request||context.validatedRequest().workbench()!=request.getWorkbench())throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("internal_identity_mismatch");
                    AgentRunRecord record=owned(actor,session,run);
                    Map<String,Object> payload=workingCopy(run,record);
                    payload.put("workbenchRun",mapper.convertValue(accepted.run(),Map.class));
                    var publication = captureWorkbenchAuthor(actor, session, run, request);
                    if (publication != null) payload.put("workbenchMessageContext", publication);
                    if(request.getProviderId()!=null)payload.put("providerRef",Map.of("providerId",request.getProviderId()));
                    payload.put("workbenchControl",mapper.convertValue(accepted.control(),Map.class));
                    payload.put("workbenchTaskRequest",mapper.convertValue(accepted.task(),Map.class));
                    payload.put("workbenchAuthority",Map.of("authorityVersion",0));
                    if(request.getRetryOfRunId()!=null) {
                        String previousRunId=WorkbenchJson.id(mapper.valueToTree(request.getRetryOfRunId()));
                        if(run.equals(previousRunId))throw WorkbenchException.fail("previous_result_incomplete");
                        ObjectNode previousPayload=mapper.valueToTree(read(owned(actor,session,previousRunId).getPayloadJson()));
                        ObjectNode previousRun=WorkbenchJson.object(previousPayload.get("workbenchRun"),"previous_result_incomplete");
                        WorkbenchJson.object(WorkbenchJson.object(previousPayload.get("workbenchAuthority"),"previous_result_incomplete").get("acceptedMetaReceipt"),"previous_result_incomplete");
                        WorkbenchJson.object(previousPayload.get("workbenchPlan"),"previous_result_incomplete");
                        ObjectNode previousRoute=WorkbenchJson.object(previousRun.get("acceptedLedgerRoute"),"unknown_previous_attempt");
                        var previousScope=mapper.convertValue(previousPayload.get("scope"),ScopeDtos.AuthorizedScope.class);
                        ObjectNode semanticScope=WorkbenchBootstrapService.semantic(request.getAuthorizedScope());
                        WorkbenchJson.same(semanticScope,WorkbenchBootstrapService.semantic(previousScope),"scope_denied");
                        WorkbenchJson.same(accepted.task(),previousPayload.get("workbenchTaskRequest"),"task_params_mismatch");
                        WorkbenchJson.same(accepted.run().get("userTaskSha256"),previousRun.get("userTaskSha256"),"task_params_mismatch");
                        var confirmation=new WorkbenchRetryConfirmation(1,actor,session,run,previousRunId,trace,
                                CanonicalJsonV3.hash(semanticScope),CanonicalJsonV3.hash(accepted.task()),
                                accepted.run().path("userTaskSha256").asText(),previousRun.path("manifestId").asText(),
                                previousRoute.path("ledgerOwnerId").asText(),
                                WorkbenchJson.object(previousRoute.get("storeIdentity"),"unknown_previous_attempt").deepCopy(),
                                record.getStartedAt().toEpochMilli());
                        payload.put("workbenchRetryConfirmation",mapper.convertValue(confirmation,Map.class));
                    }
                    record.setPayloadJson(write(payload));runs.saveAndFlush(record);
                    return generation;
                });
                workbenchRegisteredRoutes.complete(registration);
                return acceptedWriter;
            } catch(RuntimeException failed){
                workbenchRegisteredRoutes.discard(registration);
                var created=createdWriter.get();
                if(created!=null&&writers.remove(run,created.generation()))
                    pending.computeIfPresent(run,(pendingRun,buffer)->buffer==created.buffer()?null:buffer);
                throw failed;
            }
        }
    }

    private record WorkbenchRetryConfirmation(int confirmationVersion,long actorUserId,String sessionId,
            String currentRunId,String previousRunId,String invokeTraceId,String parentScopeHash,
            String taskRequestHash,String userTaskSha256,String previousManifestId,String previousLedgerOwnerId,
            ObjectNode previousStoreIdentity,long confirmedAt) {}

    public static final class WorkbenchRetryAuthority {
        private final WorkbenchRetryConfirmation confirmation;
        private final ObjectNode safeConfirmation;
        private final String writerGeneration;
        private final String attemptId;
        private final String manifestId;
        private final String ledgerOwnerId;
        private final ObjectNode storeIdentity;
        private final long authorityVersion;
        private final String metaReceiptId;
        private final String planHash;

        private WorkbenchRetryAuthority(WorkbenchRetryConfirmation confirmation,ObjectNode safeConfirmation,
                String writerGeneration,String attemptId,String manifestId,String ledgerOwnerId,
                ObjectNode storeIdentity,long authorityVersion,String metaReceiptId,String planHash) {
            this.confirmation=confirmation;this.safeConfirmation=safeConfirmation.deepCopy();
            this.writerGeneration=writerGeneration;this.attemptId=attemptId;this.manifestId=manifestId;
            this.ledgerOwnerId=ledgerOwnerId;this.storeIdentity=storeIdentity.deepCopy();
            this.authorityVersion=authorityVersion;this.metaReceiptId=metaReceiptId;this.planHash=planHash;
        }
        public long actorUserId(){return confirmation.actorUserId();}
        public String sessionId(){return confirmation.sessionId();}
        public String currentRunId(){return confirmation.currentRunId();}
        public String previousRunId(){return confirmation.previousRunId();}
        public String invokeTraceId(){return confirmation.invokeTraceId();}
        public String previousManifestId(){return confirmation.previousManifestId();}
        public String previousLedgerOwnerId(){return confirmation.previousLedgerOwnerId();}
        public ObjectNode previousStoreIdentity(){return confirmation.previousStoreIdentity().deepCopy();}
        public String attemptId(){return attemptId;}
        public String manifestId(){return manifestId;}
        public String ledgerOwnerId(){return ledgerOwnerId;}
        public ObjectNode storeIdentity(){return storeIdentity.deepCopy();}
        public long authorityVersion(){return authorityVersion;}
        public String metaReceiptId(){return metaReceiptId;}
        public String planHash(){return planHash;}
        public ObjectNode safeConfirmation(){return safeConfirmation.deepCopy();}
    }

    public Optional<WorkbenchRetryAuthority> workbenchRetryAuthority(Long actor,String session,String run) {
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("WB retry confirmation must precede the cache transaction");
        synchronized(lock(run)) {
            AgentRunRecord record=owned(actor,session,run);
            Map<String,Object> ownedPayload=read(write(workingCopy(run,record)));
            ObjectNode payload=mapper.valueToTree(ownedPayload);
            if(!payload.hasNonNull("workbenchRetryConfirmation"))return Optional.empty();
            var confirmation=mapper.convertValue(payload.get("workbenchRetryConfirmation"),WorkbenchRetryConfirmation.class);
            String generation=writers.get(run);
            if(generation==null||isSealed(ownedPayload)||payload.path("resuming").asBoolean()
                    ||!payload.path("retiredAttempts").isEmpty()||confirmation.confirmationVersion()!=1
                    ||confirmation.actorUserId()!=actor||!session.equals(confirmation.sessionId())
                    ||!run.equals(confirmation.currentRunId())||run.equals(confirmation.previousRunId())
                    ||!confirmation.invokeTraceId().equals(payload.path("traceId").asText()))
                throw WorkbenchException.fail("caller_retired");
            ObjectNode currentRun=WorkbenchJson.object(payload.get("workbenchRun"),"caller_not_ready");
            ObjectNode currentRoute=WorkbenchJson.object(currentRun.get("acceptedLedgerRoute"),"caller_not_ready");
            ObjectNode authority=WorkbenchJson.object(payload.get("workbenchAuthority"),"caller_not_ready");
            ObjectNode meta=WorkbenchJson.object(authority.get("acceptedMetaReceipt"),"caller_not_ready");
            ObjectNode plan=WorkbenchJson.object(payload.get("workbenchPlan"),"caller_not_ready");
            String attempt=WorkbenchJson.id(payload.get("eventAttempt"));
            if(!confirmation.invokeTraceId().equals(currentRun.path("invokeTraceId").asText())
                    ||!attempt.equals(meta.path("attemptId").asText())
                    ||!confirmation.invokeTraceId().equals(meta.path("traceId").asText())
                    ||confirmation.confirmedAt()!=record.getStartedAt().toEpochMilli()
                    ||meta.path("acceptedAt").asLong()<confirmation.confirmedAt()
                    ||authority.path("authorityVersion").asLong()!=meta.path("authorityVersion").asLong())
                throw WorkbenchException.fail("caller_context_invalid");
            ObjectNode previousPayload=mapper.valueToTree(read(owned(actor,session,confirmation.previousRunId()).getPayloadJson()));
            ObjectNode previousRun=WorkbenchJson.object(previousPayload.get("workbenchRun"),"previous_result_incomplete");
            ObjectNode previousRoute=WorkbenchJson.object(previousRun.get("acceptedLedgerRoute"),"unknown_previous_attempt");
            var currentScope=mapper.convertValue(payload.get("scope"),ScopeDtos.AuthorizedScope.class);
            var previousScope=mapper.convertValue(previousPayload.get("scope"),ScopeDtos.AuthorizedScope.class);
            ObjectNode semanticScope=WorkbenchBootstrapService.semantic(currentScope);
            WorkbenchJson.same(semanticScope,WorkbenchBootstrapService.semantic(previousScope),"scope_denied");
            WorkbenchJson.same(payload.get("workbenchTaskRequest"),previousPayload.get("workbenchTaskRequest"),"task_params_mismatch");
            WorkbenchJson.same(currentRun.get("userTaskSha256"),previousRun.get("userTaskSha256"),"task_params_mismatch");
            if(!confirmation.previousManifestId().equals(previousRun.path("manifestId").asText())
                    ||!confirmation.previousLedgerOwnerId().equals(previousRoute.path("ledgerOwnerId").asText())
                    ||!confirmation.parentScopeHash().equals(CanonicalJsonV3.hash(semanticScope))
                    ||!confirmation.taskRequestHash().equals(CanonicalJsonV3.hash(payload.get("workbenchTaskRequest")))
                    ||!confirmation.userTaskSha256().equals(currentRun.path("userTaskSha256").asText()))
                throw WorkbenchException.fail("task_params_mismatch");
            WorkbenchJson.same(confirmation.previousStoreIdentity(),previousRoute.get("storeIdentity"),"unknown_previous_attempt");
            return Optional.of(new WorkbenchRetryAuthority(confirmation,mapper.valueToTree(confirmation),generation,attempt,
                    currentRun.path("manifestId").asText(),currentRoute.path("ledgerOwnerId").asText(),
                    WorkbenchJson.object(currentRoute.get("storeIdentity"),"caller_not_ready"),
                    authority.path("authorityVersion").asLong(),WorkbenchJson.id(meta.get("metaReceiptId")),CanonicalJsonV3.hash(plan)));
        }
    }

    public boolean workbenchRetryWriterCurrent(WorkbenchRetryAuthority authority) {
        return authority.writerGeneration.equals(writers.get(authority.currentRunId()));
    }

    // ----- lifecycle -----

    public Map<String, Object> begin(Long userId, String sessionId, String runId,
                                     AgentSessionAndChatDtos.SessionChatRequest request) {
        ReplyReferences references = request != null && (request.getSourceMessageId() != null || request.getReplyToMessageId() != null)
                ? new ReplyReferences(request.getSourceMessageId(), request.getReplyToMessageId()) : null;
        return begin(userId, sessionId, runId, request, references);
    }

    /** Internal draft producer entry: references are checked before any model invocation, not write authority. */
    public String beginReplyWriter(Long userId, String sessionId, String runId,
                                   AgentSessionAndChatDtos.SessionChatRequest request,
                                   Long sourceMessageId, Long replyToMessageId) {
        synchronized (lock(runId)) {
            begin(userId, sessionId, runId, request, new ReplyReferences(sourceMessageId, replyToMessageId));
            return writers.get(runId);
        }
    }

    private record ReplyReferences(Long sourceMessageId, Long replyToMessageId) {}

    private Map<String, Object> begin(Long userId, String sessionId, String runId,
                                      AgentSessionAndChatDtos.SessionChatRequest request, ReplyReferences references) {
        synchronized (lock(runId)) {
            ownedSession(userId, sessionId);
            if (runId == null || !runId.matches("[A-Za-z0-9_-]{8,64}")) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Invalid run id");
            }
            if (runs.existsByRunId(runId)) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Run id is already in use");
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("runId", runId);
            payload.put("scope", request == null || request.getAuthorizedScope() == null ? null : mapper.convertValue(request.getAuthorizedScope(), Map.class));
            payload.put("scopeSelection", request == null ? null : request.getScopeSelection());
            payload.put("expectedBindingVersion", request == null || request.getAuthorizedScope() == null ? null : request.getAuthorizedScope().bindingVersion());
            payload.put("input", request == null ? "" : request.getInput());
            payload.put("operationType", request == null || request.getOperationType() == null
                    ? "ASSISTANT_CHAT" : request.getOperationType().name());
            payload.put("providerRef", request == null || request.getProviderId() == null
                    ? Map.of() : Map.of("providerId", request.getProviderId()));
            payload.put("options", optionsOf(request));
            payload.put("attachmentRefs", attachmentRefs(request));
            payload.put("retryOfRunId", request == null ? null : request.getRetryOfRunId());
            payload.put("answer", "");
            payload.put("reasoning", "");
            payload.put("trace", new ArrayList<Map<String, Object>>());
            payload.put("toolCalls", new ArrayList<Map<String, Object>>());
            payload.put("sources", new ArrayList<Map<String, Object>>());
            payload.put("artifacts", new ArrayList<Map<String, Object>>());
            payload.put("status", "running");
            if (request != null) request.setSummaryContext(null);
            Map<String, Object> anchoredSummary = captureSummaryContext(userId, sessionId, runId, request, references);
            Map<String, Object> messageDraft = anchoredSummary == null
                    ? captureReplyContext(userId, sessionId, runId, request, references) : null;
            if (anchoredSummary != null) {
                payload.put("summaryContext", anchoredSummary);
                request.setSummaryContext(Map.copyOf(anchoredSummary));
                request.setInput(request.getSummarySource() == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK
                        ? "总结本聊天服务端已证明读取水位之后、当前 Scope 内的真实有界消息区间；只生成私有产物，不发送、不标读、不清未读。"
                        : "总结本聊天从明确选中的真实消息起（inclusive）至服务端确定的有界终点；只生成私有产物，不发送或更新读取水位。");
                if (request.getSummarySource() == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK)
                    payload.put("summarySource", request.getSummarySource().name());
                payload.put("input", request.getInput());
                var anchor = (Map<?, ?>) anchoredSummary.get("anchor"); var through = (Map<?, ?>) anchoredSummary.get("through");
                request.setAnchorMessageId(summaryNumber(anchor, "messageId"));
                request.setRequiredMessageIds(java.util.stream.Stream.of(summaryNumber(anchor, "messageId"), summaryNumber(through, "messageId")).distinct().toList());
            }
            if (messageDraft != null) {
                payload.put("m3ReplyContext", messageDraft);
                request.setSourceMessageId(references == null ? null : references.sourceMessageId());
                request.setReplyToMessageId(references == null ? null : references.replyToMessageId());
                request.setRequiredMessageIds(java.util.stream.Stream.of(request.getSourceMessageId(), request.getReplyToMessageId())
                        .filter(java.util.Objects::nonNull).distinct().toList());
            }

            AgentRunRecord record = new AgentRunRecord();
            record.setUserId(userId);
            record.setSessionId(sessionId);
            record.setRunId(runId);
            record.setStatus("running");
            if (anchoredSummary != null) record.setMemorySuppressed(true);
            record.setStartedAt(Instant.now());
            record.setUpdatedAt(record.getStartedAt());
            record.setPayloadJson(write(payload));
            runs.saveAndFlush(record);
            pending.put(runId, payload);
            writers.put(runId, java.util.UUID.randomUUID().toString());
            return view(record);
        }
    }

    /** Capture a server-owned read range BEFORE the original model/SSE invocation. No author/write grant is inferred. */
    private Map<String, Object> captureSummaryContext(Long owner, String session, String run,
            AgentSessionAndChatDtos.SessionChatRequest request, ReplyReferences references) {
        if (request == null) return null;
        if (request.getOperationType() != com.nexus.chat.dto.agent.AgentEnums.OperationType.CHAT_SUMMARY) {
            if (request.getAnchorMessageId() != null || request.getSummarySource() != null)
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Summary sources are only supported for CHAT_SUMMARY");
            return null;
        }
        var source = request.getSummarySource() == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK
                ? AgentSessionAndChatDtos.SummarySource.READ_WATERMARK : AgentSessionAndChatDtos.SummarySource.MESSAGE_ANCHOR;
        Long anchorId = request.getAnchorMessageId() != null ? request.getAnchorMessageId()
                : references == null ? null : references.sourceMessageId();
        if (request.getSummarySource() == null && anchorId == null && references == null) return null; // Legacy producer unchanged.
        com.nexus.chat.security.CurrentUser.require(owner);
        if (source == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK
                && (!request.getUnsupportedFields().isEmpty() || anchorId != null || references != null
                    || request.getSourceMessageId() != null || request.getReplyToMessageId() != null
                    || request.getScopeSelection() != null || request.getScopeConfirmed() != null || request.getRetryOfRunId() != null))
            throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "READ_WATERMARK accepts only a current-chat command, never an anchor/confirmation/override/retry");
        if (source == AgentSessionAndChatDtos.SummarySource.MESSAGE_ANCHOR && (anchorId == null || references != null
                && (references.replyToMessageId() != null || references.sourceMessageId() != null && !anchorId.equals(references.sourceMessageId())))
                || messageReferences == null || scopes == null || request.getChatContext() == null || request.getLinkedKbId() != null
                || (request.getAttachmentIds() != null && !request.getAttachmentIds().isEmpty())) throw summaryDenied();
        var owned = sessions.findBySessionIdAndUserId(session, owner).orElseThrow(AgentRunService::summaryDenied);
        if (source == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK
                && (!owner.equals(owned.getUserId()) || !session.equals(owned.getSessionId()))) throw summaryDenied();
        Long chat = request.getChatContext().getChatId();
        var scope = scopes.validate(owner, session, run, request.getAuthorizedScope());
        if (chat == null || (owned.getBoundChatId() != null && !chat.equals(owned.getBoundChatId()))
                || !scope.chatIds().equals(List.of(chat)) || request.getOptions() != null
                && (request.getOptions().getVisibility() != com.nexus.chat.dto.agent.AgentEnums.Visibility.PRIVATE_ONLY
                    || Boolean.TRUE.equals(request.getOptions().getCollaborationEnabled())
                    || Boolean.TRUE.equals(request.getOptions().getWebSearchEnabled()))) throw summaryDenied();
        SummaryReadEvidence read = null;
        if (source == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK) {
            read = currentSummaryRead(owner, chat);
            if (read.state().unreadCount() == null || read.state().unreadCount() == 0) throw unreadSummaryUnavailable("NO_UNREAD");
            anchorId = firstAfterWatermark(read);
        }
        var zone = java.time.ZoneId.of(dataTimeZone);
        var anchor = AgentToolService.readSummaryReference(messageReferences, anchorId, chat, scope, zone);
        if (Boolean.TRUE.equals(anchor.getIsRecalled())) throw summaryDenied();
        var from = scope.timeRange().fromLocal(zone); var to = scope.timeRange().toLocal(zone);
        if (messageReferences.unorderedSummaryRows(chat, anchor.getCreatedAt(), from, to) != 0) throw summaryDenied();
        var ends = messageReferences.summaryEnd(chat, anchor.getSequenceNumber(), anchor.getId(), from, to,
                org.springframework.data.domain.PageRequest.of(0, 1));
        if (ends.size() != 1) throw summaryDenied();
        var through = ends.get(0);
        var anchorRef = AgentToolService.summaryReference(anchor, chat, scope, zone);
        var throughRef = AgentToolService.summaryReference(through, chat, scope, zone);
        if (through.getSequenceNumber() < anchor.getSequenceNumber()
                || (through.getSequenceNumber().equals(anchor.getSequenceNumber()) && through.getId() < anchor.getId())) throw summaryDenied();
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("schemaVersion", 1); context.put("actorUserId", owner); context.put("sessionId", session); context.put("runId", run);
        context.put("chatId", chat); context.put("scopeKey", scope.scopeKey()); context.put("bindingVersion", scope.bindingVersion());
        context.put("authorizationVersion", scope.authorizationVersion()); context.put("sessionGeneration", scope.sessionGeneration());
        context.put("anchor", anchorRef); context.put("through", throughRef); context.put("capturedAt", Instant.now().toString());
        if (source == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK) {
            context.put("origin", source.name());
            Map<String, Object> cursor = new LinkedHashMap<>();
            cursor.put("reader", Map.of("type", "USER", "id", owner.toString()));
            cursor.put("readWatermark", read.state().readWatermark());
            cursor.put("readThrough", read.state().readThrough() == null ? null : mapper.convertValue(read.state().readThrough(), Map.class));
            cursor.put("revision", read.state().revision()); cursor.put("grantId", scope.grantId());
            context.put("readCursor", java.util.Collections.unmodifiableMap(cursor));
            var refs = summaryReferences(chat, anchor, through, scope, zone, source);
            requireUnreadInRange(owner, read, refs);
            context.put("references", refs);
        }
        // A current grant and unchanged actual rows are required after selecting the end too.
        scopes.validate(owner, session, run, scope);
        var currentSession = sessions.findBySessionIdAndUserId(session, owner).orElseThrow(AgentRunService::summaryDenied);
        if (currentSession.getBoundChatId() != null && !chat.equals(currentSession.getBoundChatId())) throw summaryDenied();
        if (!sameSummaryReference(anchorRef, AgentToolService.summaryReference(
                AgentToolService.readSummaryReference(messageReferences, anchorId, chat, scope, zone), chat, scope, zone))
                || !sameSummaryReference(throughRef, AgentToolService.summaryReference(
                AgentToolService.readSummaryReference(messageReferences, through.getId(), chat, scope, zone), chat, scope, zone))) throw summaryDenied();
        scopes.validate(owner, session, run, scope);
        if (source == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK)
            validateReadBoundSummary(owner, session, run, scope, context, anchor, through, zone);
        return Map.copyOf(context);
    }

    private record SummaryReadEvidence(com.nexus.chat.service.MessageService.ReadState state,
                                      List<com.nexus.chat.repository.MessageRepository.ReadFact> facts) {}

    /** Read-only repository facts through THE existing pure read projection; no MessageService bean/cycle or second algorithm. */
    private SummaryReadEvidence currentSummaryRead(Long owner, Long chat) {
        com.nexus.chat.security.CurrentUser.require(owner);
        if (readMembers == null || readRevisions == null || messageReferences == null) throw unreadSummaryUnavailable("READ_STATE_UNAVAILABLE");
        var member = readMembers.findByChatIdAndUserId(chat, owner).orElseThrow(AgentRunService::summaryDenied);
        if (!chat.equals(member.getChatId()) || !owner.equals(member.getUserId())) throw summaryDenied();
        var facts = messageReferences.readFacts(chat, owner);
        if (facts == null) throw unreadSummaryUnavailable("READ_STATE_UNAVAILABLE");
        var state = com.nexus.chat.service.MessageService.projectReadState(chat, owner, member, facts, readRevisions.current());
        if (state.proof() != com.nexus.chat.service.MessageService.ReadProof.PROVEN || state.readWatermark() == null
                || state.revision() < 0 || !state.reader().isUser(owner)) throw unreadSummaryUnavailable("READ_STATE_UNPROVABLE");
        return new SummaryReadEvidence(state, facts);
    }

    private static Long firstAfterWatermark(SummaryReadEvidence read) {
        return read.facts().stream().filter(f -> f.getSequenceNumber() > read.state().readWatermark())
                .min(java.util.Comparator.comparing(com.nexus.chat.repository.MessageRepository.ReadFact::getSequenceNumber)
                        .thenComparing(com.nexus.chat.repository.MessageRepository.ReadFact::getMessageId))
                .map(com.nexus.chat.repository.MessageRepository.ReadFact::getMessageId)
                .orElseThrow(() -> unreadSummaryUnavailable("NO_UNREAD"));
    }

    /** The original inclusive B2 query, fixed at captured through; +1 detects overflow rather than truncating. */
    private List<Map<String, Object>> summaryReferences(Long chat, com.nexus.chat.model.Message anchor, com.nexus.chat.model.Message through,
            com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope scope, java.time.ZoneId zone,
            AgentSessionAndChatDtos.SummarySource source) {
        var from = scope.timeRange().fromLocal(zone); var to = scope.timeRange().toLocal(zone);
        if (messageReferences.unorderedSummaryRows(chat, anchor.getCreatedAt(), from, to) != 0) throw summaryDenied();
        var rows = messageReferences.summaryRange(chat, anchor.getSequenceNumber(), anchor.getId(), through.getSequenceNumber(), through.getId(), from, to,
                org.springframework.data.domain.PageRequest.of(0, AgentToolService.MAX_ANCHORED_SUMMARY_MESSAGES + 1));
        if (rows.size() > AgentToolService.MAX_ANCHORED_SUMMARY_MESSAGES) throw unreadSummaryUnavailable("RANGE_EXCEEDS_200");
        if (rows.isEmpty() || !anchor.getId().equals(rows.get(0).getId()) || !through.getId().equals(rows.get(rows.size() - 1).getId())) throw summaryDenied();
        List<Map<String, Object>> refs = new ArrayList<>();
        Set<Long> ids = new java.util.HashSet<>();
        long sequence = 0, id = 0;
        for (var row : rows) {
            var ref = AgentToolService.summaryReference(row, chat, scope, zone);
            if (!ids.add(row.getId()) || row.getSequenceNumber() < sequence || row.getSequenceNumber() == sequence && row.getId() <= id
                    || row.getSequenceNumber() < anchor.getSequenceNumber()
                    || row.getSequenceNumber().equals(anchor.getSequenceNumber()) && row.getId() < anchor.getId()
                    || row.getSequenceNumber() > through.getSequenceNumber()
                    || row.getSequenceNumber().equals(through.getSequenceNumber()) && row.getId() > through.getId()
                    || source == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK && Boolean.TRUE.equals(row.getIsRecalled())) throw summaryDenied();
            sequence = row.getSequenceNumber(); id = row.getId(); refs.add(ref);
        }
        if (!sameSummaryReference(AgentToolService.summaryReference(anchor, chat, scope, zone), refs.get(0))
                || !sameSummaryReference(AgentToolService.summaryReference(through, chat, scope, zone), refs.get(refs.size() - 1))) throw summaryDenied();
        return List.copyOf(refs);
    }

    /** Eligibility only, over the same proven projection; neither a second watermark algorithm nor a persisted count. */
    private static void requireUnreadInRange(Long owner, SummaryReadEvidence read, List<Map<String, Object>> refs) {
        Set<Long> ids = refs.stream().map(ref -> summaryNumber(ref, "messageId")).collect(java.util.stream.Collectors.toSet());
        if (read.facts().stream().noneMatch(fact -> ids.contains(fact.getMessageId())
                && !owner.equals(fact.getSenderId()) && Boolean.FALSE.equals(fact.getIsRead())))
            throw unreadSummaryUnavailable("NO_UNREAD_IN_SCOPE");
    }

    private SummaryReadEvidence validateReadCursor(Long owner, com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope scope,
                                    Map<?, ?> context, Long anchorId) {
        if (!(context.get("readCursor") instanceof Map<?, ?> cursor)
                || !cursor.keySet().equals(Set.of("reader", "readWatermark", "readThrough", "revision", "grantId"))
                || !(cursor.get("reader") instanceof Map<?, ?> reader) || !reader.keySet().equals(Set.of("type", "id"))
                || !"USER".equals(reader.get("type")) || !owner.toString().equals(reader.get("id"))
                || !scope.grantId().equals(cursor.get("grantId"))) throw summaryDenied();
        try {
            if (!java.util.UUID.fromString(scope.grantId()).toString().equals(scope.grantId())) throw summaryDenied();
        } catch (IllegalArgumentException malformedUuid) { throw summaryDenied(); }
        var read = currentSummaryRead(owner, summaryNumber(context, "chatId"));
        if (summaryNumber(cursor, "readWatermark") != read.state().readWatermark()
                || summaryNumber(cursor, "revision") > read.state().revision() || !anchorId.equals(firstAfterWatermark(read)))
            throw unreadSummaryUnavailable("READ_CURSOR_CHANGED");
        var through = read.state().readThrough();
        if (through == null ? cursor.get("readThrough") != null
                : !(cursor.get("readThrough") instanceof Map<?, ?> captured)
                    || summaryNumber(captured, "messageId") != through.messageId()
                    || summaryNumber(captured, "sequenceNumber") != through.sequenceNumber()) throw unreadSummaryUnavailable("READ_CURSOR_CHANGED");
        return read;
    }

    private void validateReadBoundSummary(Long owner, String session, String run,
            com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope scope, Map<?, ?> context,
            com.nexus.chat.model.Message anchor, com.nexus.chat.model.Message through, java.time.ZoneId zone) {
        var read = validateReadCursor(owner, scope, context, anchor.getId());
        if (!(context.get("references") instanceof List<?> captured) || captured.isEmpty()
                || captured.size() > AgentToolService.MAX_ANCHORED_SUMMARY_MESSAGES) throw summaryDenied();
        var current = summaryReferences(summaryNumber(context, "chatId"), anchor, through, scope, zone, AgentSessionAndChatDtos.SummarySource.READ_WATERMARK);
        if (captured.size() != current.size()) throw summaryDenied();
        for (int i = 0; i < current.size(); i++) {
            if (!(captured.get(i) instanceof Map<?, ?> ref) || !sameSummaryReference(ref, current.get(i))) throw summaryDenied();
        }
        requireUnreadInRange(owner, read, current);
        scopes.validate(owner, session, run, scope);
        var owned = sessions.findBySessionIdAndUserId(session, owner).orElseThrow(AgentRunService::summaryDenied);
        if (!owner.equals(owned.getUserId()) || !session.equals(owned.getSessionId())
                || owned.getBoundChatId() != null && !owned.getBoundChatId().equals(summaryNumber(context, "chatId"))) throw summaryDenied();
        requireUnreadInRange(owner, validateReadCursor(owner, scope, context, anchor.getId()), current); // Recheck after range/ownership reads too.
    }

    private static org.springframework.web.server.ResponseStatusException unreadSummaryUnavailable(String reason) {
        return new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                "UNREAD_SUMMARY_" + reason + ": no read watermark, unread count or message is changed");
    }

    /** Java metadata only; it does not enter Python's attempt sequence or grant any write/read watermark. */
    public Map<String, Object> summaryContextForWriter(Long owner, String session, String run, String generation) {
        com.nexus.chat.security.CurrentUser.require(owner);
        synchronized (lock(run)) {
            if (generation == null || !generation.equals(writers.get(run))) throw summaryDenied();
            var payload = workingCopy(run, owned(owner, session, run));
            if (!(payload.get("summaryContext") instanceof Map<?, ?> context)) throw summaryDenied();
            validateSummaryContext(owner, session, run, payload);
            return mapper.convertValue(context, Map.class);
        }
    }

    private static long summaryNumber(Map<?, ?> value, String key) {
        Object raw = value == null ? null : value.get(key);
        if (!(raw instanceof Integer || raw instanceof Long) || ((Number) raw).longValue() < ("revision".equals(key) || "readWatermark".equals(key) ? 0 : 1)) throw summaryDenied();
        return ((Number) raw).longValue();
    }
    private static boolean sameSummaryReference(Map<?, ?> expected, Map<?, ?> actual) {
        return summaryNumber(expected, "messageId") == summaryNumber(actual, "messageId")
                && summaryNumber(expected, "sequenceNumber") == summaryNumber(actual, "sequenceNumber")
                && summaryNumber(expected, "revision") == summaryNumber(actual, "revision")
                && java.util.Objects.equals(expected.get("createdAt"), actual.get("createdAt"));
    }

    /** Every owned durable summary/artifact read rechecks current scope, references and the actual tool receipt. */
    private void validateSummaryContext(Long owner, String session, String run, Map<String, Object> payload) {
        if (payload.get("summaryContext") == null) {
            if ("READ_WATERMARK".equals(payload.get("summarySource"))) throw summaryDenied();
            return;
        }
        com.nexus.chat.security.CurrentUser.require(owner);
        if (!(payload.get("summaryContext") instanceof Map<?, ?> context) || messageReferences == null || scopes == null
                || !"CHAT_SUMMARY".equals(payload.get("operationType")) || summaryNumber(context, "schemaVersion") != 1
                || summaryNumber(context, "actorUserId") != owner || !session.equals(context.get("sessionId")) || !run.equals(context.get("runId"))
                || !(context.get("anchor") instanceof Map<?, ?> anchorRef) || !(context.get("through") instanceof Map<?, ?> throughRef)) throw summaryDenied();
        Long chat = summaryNumber(context, "chatId");
        var owned = sessions.findBySessionIdAndUserId(session, owner).orElseThrow(AgentRunService::summaryDenied);
        var scope = scopes.validate(owner, session, run,
                mapper.convertValue(payload.get("scope"), com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope.class));
        if ((owned.getBoundChatId() != null && !chat.equals(owned.getBoundChatId())) || !scope.chatIds().equals(List.of(chat))
                || !scope.scopeKey().equals(context.get("scopeKey"))
                || scope.bindingVersion() != summaryNumber(context, "bindingVersion")
                || scope.authorizationVersion() != summaryNumber(context, "authorizationVersion")
                || scope.sessionGeneration() != summaryNumber(context, "sessionGeneration")) throw summaryDenied();
        var zone = java.time.ZoneId.of(dataTimeZone);
        var anchor = AgentToolService.readSummaryReference(messageReferences, summaryNumber(anchorRef, "messageId"), chat, scope, zone);
        var through = AgentToolService.readSummaryReference(messageReferences, summaryNumber(throughRef, "messageId"), chat, scope, zone);
        if (Boolean.TRUE.equals(anchor.getIsRecalled()) || !sameSummaryReference(anchorRef, AgentToolService.summaryReference(anchor, chat, scope, zone))
                || !sameSummaryReference(throughRef, AgentToolService.summaryReference(through, chat, scope, zone))) throw summaryDenied();
        scopes.validate(owner, session, run, scope);
        var checkedSession = sessions.findBySessionIdAndUserId(session, owner).orElseThrow(AgentRunService::summaryDenied);
        if (checkedSession.getBoundChatId() != null && !chat.equals(checkedSession.getBoundChatId())) throw summaryDenied();
        var source = context.get("origin") == null ? AgentSessionAndChatDtos.SummarySource.MESSAGE_ANCHOR
                : "READ_WATERMARK".equals(context.get("origin")) ? AgentSessionAndChatDtos.SummarySource.READ_WATERMARK : null;
        if (source == null || source == AgentSessionAndChatDtos.SummarySource.MESSAGE_ANCHOR
                && ("READ_WATERMARK".equals(payload.get("summarySource")) || context.get("readCursor") != null || context.get("references") != null)) throw summaryDenied();
        if (source == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK) {
            if (!source.name().equals(payload.get("summarySource"))) throw summaryDenied();
            validateReadBoundSummary(owner, session, run, scope, context, anchor, through, zone);
        }
        if (!"done".equals(payload.get("status"))) {
            if (source == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK && !list(payload, "artifacts").isEmpty()) throw summaryDenied();
            return; // Failure/partial output never becomes a successful summary artifact.
        }
        if (!"stop".equals(payload.get("finishReason")) || payload.get("error") != null || !list(payload, "diagnostics").isEmpty()
                || text(payload.get("answer")).isBlank()) throw summaryDenied();
        Map<?, ?> receipt = null;
        String callId = null;
        int receipts = 0;
        for (var call : list(payload, "toolCalls")) {
            if (!"get_messages_from_anchor".equals(call.get("toolName")) || !"SUCCESS".equals(call.get("status"))
                    || call.get("error") != null || !(call.get("args") instanceof Map<?, ?> args)
                    || !(call.get("result") instanceof Map<?, ?> result)) continue;
            if (summaryNumber(args, "chat_id") == chat && summaryNumber(args, "anchor_message_id") == anchor.getId()
                    && summaryNumber(args, "through_message_id") == through.getId()) { receipt = result; callId = text(call.get("callId")); ++receipts; }
        }
        if (receipts != 1 || receipt == null || callId == null || callId.isBlank() || summaryNumber(receipt, "schemaVersion") != 1
                || summaryNumber(receipt, "chatId") != chat || !scope.scopeKey().equals(receipt.get("scopeKey"))
                || !Boolean.TRUE.equals(receipt.get("complete")) || !(receipt.get("anchor") instanceof Map<?, ?> readAnchor)
                || !(receipt.get("through") instanceof Map<?, ?> readThrough) || !sameSummaryReference(anchorRef, readAnchor)
                || !sameSummaryReference(throughRef, readThrough) || !(receipt.get("references") instanceof List<?> refs)
                || refs.isEmpty() || refs.size() > AgentToolService.MAX_ANCHORED_SUMMARY_MESSAGES
                || summaryNumber(receipt, "messageCount") != refs.size()
                || !(receipt.get("payloadHash") instanceof String hash) || !hash.matches("[0-9a-f]{64}")) throw summaryDenied();
        var current = summaryReferences(chat, anchor, through, scope, zone, source);
        if (current.size() != refs.size()) throw summaryDenied();
        for (int i = 0; i < current.size(); i++) {
            if (!(refs.get(i) instanceof Map<?, ?> ref) || !sameSummaryReference(ref, current.get(i))) throw summaryDenied();
        }
        if (source == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK) {
            var sources = list(payload, "sources");
            if (sources.size() != current.size() || list(payload, "artifacts").size() != 1) throw summaryDenied();
            for (int i = 0; i < current.size(); i++) {
                var item = sources.get(i);
                if (!"message".equals(item.get("kind")) || !("M" + summaryNumber(current.get(i), "messageId")).equals(item.get("id"))
                        || summaryNumber(item, "chatId") != chat || !sameSummaryReference(item, current.get(i))) throw summaryDenied();
            }
        }
        String readCall = callId;
        String content = text(payload.get("answer"));
        String digest;
        try { digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
        String summaryHash = digest;
        if (list(payload, "artifacts").stream().noneMatch(artifact -> ("summary-" + run).equals(artifact.get("id"))
                && "file".equals(artifact.get("kind")) && "markdown".equals(artifact.get("language"))
                && content.equals(artifact.get("content")) && summaryHash.equals(artifact.get("sha256"))
                && artifact.get("callIds") instanceof List<?> calls && calls.contains(readCall)
                && artifact.get("sourceIds") instanceof List<?> ids && ids.contains("M" + anchor.getId()) && ids.contains("M" + through.getId())
                && (source != AgentSessionAndChatDtos.SummarySource.READ_WATERMARK || run.equals(artifact.get("runId"))
                    && calls.equals(List.of(readCall)) && ids.equals(current.stream().map(ref -> "M" + summaryNumber(ref, "messageId")).toList())))) throw summaryDenied();
        scopes.validate(owner, session, run, scope);
        var currentSession = sessions.findBySessionIdAndUserId(session, owner).orElseThrow(AgentRunService::summaryDenied);
        if (currentSession.getBoundChatId() != null && !chat.equals(currentSession.getBoundChatId())) throw summaryDenied();
        if (source == AgentSessionAndChatDtos.SummarySource.READ_WATERMARK)
            validateReadBoundSummary(owner, session, run, scope, context, anchor, through, zone);
    }
    private static AgentException summaryDenied() {
        return new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Summary context is unavailable or changed; no read watermark is advanced");
    }

    /** Snapshot only from owned Java rows + a live read grant; no client actor/content/confirmed credential. */
    private Map<String, Object> captureReplyContext(Long owner, String session, String run,
            AgentSessionAndChatDtos.SessionChatRequest request, ReplyReferences references) {
        if (participantSchema == null || !participantSchema.enabled() || request == null
                || request.getOperationType() != com.nexus.chat.dto.agent.AgentEnums.OperationType.REPLY_SUGGEST
                || request.getWorkbench() != null) {
            if (references != null) throw replyDenied();
            return null; // Unchanged feature-off/ordinary USER/workbench producer; cannot later obtain an AGENT grant.
        }
        if (messageActors == null) throw replyDenied();
        var binding = messageActors.findSessionActorBinding(session, owner).orElse(null);
        if (binding == null) {
            if (references != null) throw replyDenied();
            return null; // Legacy sessions never acquire an inferred actor or somebody else's model.
        }
        var owned = sessions.findBySessionIdAndUserId(session, owner).orElseThrow(AgentRunService::replyDenied);
        if (!binding.targetChatId().equals(owned.getBoundChatId()) || request.getChatContext() == null
                || !binding.targetChatId().equals(request.getChatContext().getChatId()) || scopes == null) throw replyDenied();
        var scope = scopes.validate(owner, session, run, request.getAuthorizedScope());
        if (scope == null || !scope.chatIds().contains(binding.targetChatId())) throw replyDenied();
        var actor = messageActors.findActiveActor(binding.agentId()).orElseThrow(AgentRunService::replyDenied);
        if (!actor.id().equals(binding.agentId()) || !messageActors.isParticipant(binding.targetChatId(), actor.id())
                || messageProviders == null || !binding.providerId().equals(request.getProviderId())) throw replyDenied();
        var provider = messageProviders.resolveForRequest(owner, binding.providerId()).orElseThrow(AgentRunService::replyDenied);
        if (!binding.providerId().equals(provider.id()) || !binding.modelName().equals(provider.defaultModel())
                || provider.provider() == null || provider.provider().isBlank()) throw replyDenied();
        return messageContext(owner, session, run, binding, provider, scope, references);
    }

    private Map<String,Object> captureWorkbenchAuthor(Long owner, String session, String run,
            AgentSessionAndChatDtos.SessionChatRequest request) {
        if (participantSchema == null || !participantSchema.enabled()
                || request.getOperationType() != com.nexus.chat.dto.agent.AgentEnums.OperationType.CHAT_SUMMARY
                || !request.getWorkbench().goals().equals(List.of("summary"))) return null;
        var binding = messageActors.lockStoredSessionActorBinding(session, owner).orElse(null);
        var scope = request.getAuthorizedScope();
        if (binding == null
                || !binding.targetChatId().equals(ownedSession(owner, session).getBoundChatId())
                || !scope.chatIds().contains(binding.targetChatId())
                || messageActors.findActiveActor(binding.agentId()).isEmpty()
                || !messageActors.isParticipant(binding.targetChatId(), binding.agentId())) return null;
        var provider = messageProviders.resolveForRequest(owner, request.getProviderId()).orElse(null);
        if (provider == null || !binding.providerId().equals(provider.id()) || !binding.modelName().equals(provider.defaultModel())) return null;
        var context = messageContext(owner, session, run, binding, provider, scope, null);
        context.put("providerRevision", provider.revision());
        return context;
    }

    private Map<String,Object> messageContext(Long owner, String session, String run, AgentSessionActorBinding binding,
            AgentProviderService.ResolvedProvider provider, ScopeDtos.AuthorizedScope scope, ReplyReferences references) {
        Long source = references == null ? null : references.sourceMessageId();
        Long reply = references == null ? null : references.replyToMessageId();
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("schemaVersion", 1); context.put("ownerUserId", owner);
        context.put("sessionId", session); context.put("runId", run);
        context.put("targetChatId", binding.targetChatId()); context.put("actorType", "AGENT");
        context.put("actorId", binding.agentId()); context.put("actorBindingVersion", binding.bindingVersion());
        context.put("bindingCreatedAt", binding.createdAt().toString());
        context.put("providerId", binding.providerId()); context.put("modelName", binding.modelName());
        context.put("providerAdapter", provider.provider());
        context.put("grantId", scope.grantId()); context.put("scopeKey", scope.scopeKey());
        context.put("scopeBindingVersion", scope.bindingVersion());
        context.put("authorizationVersion", scope.authorizationVersion()); context.put("sessionGeneration", scope.sessionGeneration());
        context.put("sourceMessageId", source); context.put("replyToMessageId", reply);
        context.put("sourceRevision", replyReferenceRevision(source, binding.targetChatId(), scope));
        context.put("replyRevision", replyReferenceRevision(reply, binding.targetChatId(), scope));
        return context;
    }

    private Long replyReferenceRevision(Long id, Long target, com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope scope) {
        if (id == null) return null;
        if (id < 1 || messageReferences == null) throw replyDenied();
        var message = messageReferences.findById(id).orElseThrow(AgentRunService::replyDenied);
        var at = message.getCreatedAt(); var range = scope.timeRange(); var storageZone = java.time.ZoneId.of(dataTimeZone);
        if (!target.equals(message.getChatId()) || at == null || message.getRevision() == null || message.getRevision() < 0
                || (range.fromLocal(storageZone) != null && at.isBefore(range.fromLocal(storageZone)))
                || (range.toLocal(storageZone) != null && !at.isBefore(range.toLocal(storageZone)))) throw replyDenied();
        return message.getRevision();
    }

    private static AgentException replyDenied() {
        return new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "Trusted message-draft provenance unavailable");
    }

    /**
     * Record one public event. Unknown events and mismatched run ids are refused
     * rather than written, so a stream can never extend someone else's run.
     */
    public void record(Long userId, String sessionId, String runId, String eventName, Map<String, Object> data) {
        recordEvent(userId, sessionId, runId, eventName, data);
    }

    private boolean recordEvent(Long userId, String sessionId, String runId, String eventName, Map<String, Object> data) {
        synchronized (lock(runId)) {
            if (!PUBLIC_EVENTS.contains(eventName)) {
                return false;
            }
            AgentRunRecord record = owned(userId, sessionId, runId);
            Map<String, Object> payload = workingCopy(runId, record);
            Object declared = data == null ? null : data.get("runId");
            if (declared != null && !runId.equals(declared)) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Event belongs to another run");
            }
            Map<String, Object> clean = sanitize(data == null ? Map.of() : data);
            List<Map<String, Object>> trace = list(payload, "trace");
            // Sequence numbers are local to one attempt, never to the whole run or an event name.
            String attemptKey = eventAttempt(payload, eventName, clean);
            Object sequence = clean.get("sequence");
            Map<String, Object> repeated = sequence == null ? null : trace.stream().filter(frame -> {
                Object inner = frame.get("data");
                return inner instanceof Map<?, ?> fields && attemptKey.equals(frameAttempt(frame))
                        && ("meta".equals(eventName) && payload.get("workbenchRun") instanceof Map<?, ?>
                            ? sameReplyContextValue(sequence, fields.get("sequence"))
                            : sequence.equals(fields.get("sequence")));
            }).findFirst().orElse(null);
            if (repeated != null) {
                if (!"meta".equals(eventName) || !"meta".equals(repeated.get("name"))
                        || !attemptKey.equals(payload.get("eventAttempt"))
                        || Boolean.TRUE.equals(payload.get("resuming"))
                        || attemptKey.equals(payload.get("terminalAttempt")) || isSealed(payload)) return false;
                if (!(payload.get("workbenchAuthority") instanceof Map<?, ?> authority)
                        || !(authority.get("acceptedMetaReceipt") instanceof Map<?, ?> receipt)) return false;
                return com.nexus.chat.service.agent.workbench.CanonicalJsonV3.hash(mapper.valueToTree(data))
                        .equals(receipt.get("metaDataHash"));
            }
            String previous = text(payload.get("eventAttempt"));
            boolean knownAttempt = attemptKey.equals(previous)
                    || list(payload, "retiredAttempts").stream().anyMatch(item -> attemptKey.equals(item.get("id")));
            boolean resuming = Boolean.TRUE.equals(payload.get("resuming"));
            boolean approved = "meta".equals(eventName)
                    && (clean.get("traceId") == null || java.util.Objects.equals(clean.get("traceId"), payload.get("resumeTraceId")));
            // Before meta, early terminal/legacy frames may bind an unseen attempt, but
            // an archived identity can never seize a newly requested generation.
            boolean early = ("error".equals(eventName) || "done".equals(eventName)
                    || !clean.containsKey("attemptId"))
                    && (clean.get("traceId") == null || java.util.Objects.equals(clean.get("traceId"), payload.get("resumeTraceId")));
            boolean selectAttempt = previous.isEmpty() || (!attemptKey.equals(previous)
                    && !knownAttempt && resuming && (approved || early));
            if (selectAttempt) {
                payload.put("eventAttempt", attemptKey);
                payload.put("resuming", false);
                if (!previous.isEmpty()) {
                    payload.remove("error"); payload.remove("finishReason"); payload.remove("terminalAttempt");
                    payload.remove("deliveryMode");
                    payload.put("status", "running");
                    if (payload.get("m3ReplyContext") instanceof Map<?, ?>) {
                        // Prior failures stay in trace. A new, explicitly reauthorized attempt has fresh diagnostics;
                        // only successful scoped result receipts can support its unchanged message references.
                        payload.put("diagnostics", new ArrayList<Map<String, Object>>());
                        payload.put("toolCalls", new ArrayList<>(list(payload, "toolCalls").stream().filter(call ->
                                call.get("status") instanceof String status
                                        && Set.of("success", "ok", "done", "completed").contains(status.toLowerCase(java.util.Locale.ROOT))
                                        && call.get("result") instanceof Map<?, ?> result && !result.isEmpty()
                                        && call.get("error") == null).toList()));
                    }
                }
            }
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("name", eventName);
            frame.put("data", clean);
            frame.put("attemptKey", attemptKey); // Explicit legacy boundary; not a fabricated wire frame.
            trace.add(frame);
            boolean current = attemptKey.equals(payload.get("eventAttempt")) && (!resuming || selectAttempt);
            boolean ended = attemptKey.equals(payload.get("terminalAttempt"));
            if (current && !ended) observeElapsed(payload, eventName, clean, attemptKey);
            if (current && (!ended || ("error".equals(eventName) && !"run".equals(errorScope(clean))))) {
                apply(payload, eventName, clean);
            }
            record.setPayloadJson(write(payload));
            record.setStatus((String) payload.get("status"));
            record.setUpdatedAt(Instant.now());
            pending.put(runId, payload);
            if (shouldSaveNow(eventName, trace.size())) {
                runs.saveAndFlush(record);
            }
            return "meta".equals(eventName) && current && !ended && !isSealed(payload);
        }
    }

    /** Close the run. A stream that ended without a terminal event is interrupted, not done. */
    public Map<String, Object> finish(Long userId, String sessionId, String runId) {
        synchronized (lock(runId)) {
            AgentRunRecord record = owned(userId, sessionId, runId);
            Map<String, Object> payload = workingCopy(runId, record);
            String status = (String) payload.get("status");
            if ("running".equals(status)) {
                status = "interrupted";
            }
            payload.put("status", status);
            Instant finished = Instant.now();
            record.setStatus(status);
            record.setFinishedAt(finished);
            record.setUpdatedAt(finished);
            record.setPayloadJson(write(payload));
            runs.saveAndFlush(record);
            pending.remove(runId);
            writers.remove(runId);
            return view(record);
        }
    }

    /** Confirm a resume: only the owner, only a run that stopped before it finished. */
    public Map<String, Object> resume(Long userId, String sessionId, String runId, String traceId) {
        synchronized (lock(runId)) {
            AgentRunRecord record = owned(userId, sessionId, runId);
            Map<String, Object> payload = workingCopy(runId, record);
            // A finished run is not resumed: the agent service hands back what it produced,
            // which is exactly what a client that missed `done` needs. The record stays as it
            // is, and nothing is written twice.
            if (isSealed(payload)) {
                return view(record);
            }
            if ("READ_WATERMARK".equals(payload.get("summarySource")))
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Unread summaries require a fresh explicit command, not a resumed read snapshot");
            if (Boolean.TRUE.equals(payload.get("resuming"))) {
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "This run is already being resumed");
            }
            // Everything observed before this request belongs to an older generation.
            for (Map<String, Object> frame : list(payload, "trace")) {
                mergeById(list(payload, "retiredAttempts"), List.of(Map.of("id", frameAttempt(frame))));
            }
            String previousAttempt = text(payload.get("eventAttempt"));
            if (!previousAttempt.isEmpty()) mergeById(list(payload, "retiredAttempts"), List.of(Map.of("id", previousAttempt)));
            payload.put("resuming", true);
            payload.put("resumeTraceId", traceId);
            // Each confirmed resume is a new attempt: the trace keeps the old one, the
            // reasoning and answer of the new one start over.
            Object attempt = payload.get("attempt");
            payload.put("attempt", attempt instanceof Number number ? number.intValue() + 1 : 2);
            payload.put("status", "running");
            record.setStatus("running");
            record.setFinishedAt(null);
            record.setPayloadJson(write(payload));
            record.setUpdatedAt(Instant.now());
            runs.saveAndFlush(record);
            pending.put(runId, payload);
            writers.put(runId, java.util.UUID.randomUUID().toString());
            return view(record);
        }
    }

    /**
     * Whether the outcome can only be handed back. A failed or cancelled attempt whose
     * terminal frame said the checkpoint was kept is continued instead, and that
     * continuation has to be recorded like any other attempt.
     */
    private static boolean isSealed(Map<String, Object> run) {
        Object status = run.get("status");
        if ("done".equals(status) || "truncated".equals(status)) return true;
        return ("error".equals(status) || "cancelled".equals(status)) && !Boolean.TRUE.equals(run.get("resumable"));
    }

    /** Store the fresh receipt a resume or retry was authorized under; the original selection is kept. */
    public void replaceScope(Long userId, String sessionId, String runId, com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope scope) {
        synchronized (lock(runId)) {
            var record = owned(userId, sessionId, runId);
            var payload = workingCopy(runId, record);
            if ("READ_WATERMARK".equals(payload.get("summarySource")))
                throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Unread summaries cannot reinterpret a captured read cursor under another Scope UUID");
            if (payload.get("workbenchRun") instanceof Map<?, ?>) {
                throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("caller_context_invalid");
            }
            refreshReplyScope(userId, sessionId, runId, payload, scope);
            payload.put("scope", mapper.convertValue(scope, Map.class));
            payload.put("expectedBindingVersion", scope.bindingVersion());
            record.setPayloadJson(write(payload));
            runs.saveAndFlush(record);
            if (isSealed(payload)) pending.remove(runId);
            else pending.put(runId, payload);
        }
    }

    /** A bound message run or Workbench run cannot resume under a different client-selected model. Ordinary runs retain their old API. */
    public Long messageProviderForResume(Long owner, String session, String run, Long requestedProviderId) {
        synchronized (lock(run)) {
            Map<String, Object> payload = workingCopy(run, owned(owner, session, run));
            if (payload.get("m3ReplyContext") instanceof Map<?, ?> context) {
                Object id = context.get("providerId");
                if (!(id instanceof Number number) || number.longValue() < 1
                        || (requestedProviderId != null && requestedProviderId.longValue() != number.longValue())) throw replyDenied();
                return number.longValue();
            }
            if (payload.get("workbenchRun") instanceof Map<?, ?>) {
                Object ref = payload.get("providerRef");
                Long captured = ref instanceof Map<?, ?> m && m.get("providerId") instanceof Number n && n.longValue() >= 1
                        ? n.longValue() : null;
                if (requestedProviderId != null && !requestedProviderId.equals(captured)) {
                    throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("model_bundle_conflict");
                }
                return captured;
            }
            return requestedProviderId;
        }
    }

    /** Rotate only the read receipt of the same captured actor/model/references; never reinterpret a legacy run. */
    private void refreshReplyScope(Long owner, String session, String run, Map<String, Object> payload,
            com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope fresh) {
        Object stored = payload.get("m3ReplyContext");
        if (!(stored instanceof Map<?, ?> previous)) return;
        var old = mapper.convertValue(payload.get("scope"), com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope.class);
        if (old == null || fresh == null || !old.scopeKey().equals(fresh.scopeKey())
                || !java.util.Objects.equals(previous.get("grantId"), old.grantId())
                || !java.util.Objects.equals(previous.get("scopeKey"), old.scopeKey())
                || !sameReplyContextValue(previous.get("scopeBindingVersion"), old.bindingVersion())
                || !sameReplyContextValue(previous.get("authorizationVersion"), old.authorizationVersion())
                || !sameReplyContextValue(previous.get("sessionGeneration"), old.sessionGeneration())
                || old.sessionGeneration() != fresh.sessionGeneration() || !old.chatIds().equals(fresh.chatIds())
                || !old.contactUserIds().equals(fresh.contactUserIds()) || !old.timeRange().equals(fresh.timeRange())) throw replyDenied();
        var request = new AgentSessionAndChatDtos.SessionChatRequest();
        request.setOperationType(com.nexus.chat.dto.agent.AgentEnums.OperationType.REPLY_SUGGEST);
        request.setProviderId(mapper.convertValue(previous.get("providerId"), Long.class));
        request.setAuthorizedScope(fresh); request.setRunId(run);
        var chat = new AgentSessionAndChatDtos.ChatContext();
        chat.setChatId(mapper.convertValue(previous.get("targetChatId"), Long.class)); request.setChatContext(chat);
        var refs = new ReplyReferences(mapper.convertValue(previous.get("sourceMessageId"), Long.class),
                mapper.convertValue(previous.get("replyToMessageId"), Long.class));
        Map<String, Object> next = captureReplyContext(owner, session, run, request, refs);
        if (next == null) throw replyDenied();
        Set<String> receiptFields = Set.of("grantId", "scopeKey", "scopeBindingVersion", "authorizationVersion", "sessionGeneration");
        for (var entry : next.entrySet()) {
            if (!receiptFields.contains(entry.getKey())
                    && !sameReplyContextValue(entry.getValue(), previous.get(entry.getKey()))) throw replyDenied();
        }
        payload.put("m3ReplyContext", next);
    }

    private boolean sameReplyContextValue(Object left, Object right) {
        com.fasterxml.jackson.databind.JsonNode a = mapper.valueToTree(left), b = mapper.valueToTree(right);
        if (a.isIntegralNumber() && b.isIntegralNumber() && a.canConvertToLong() && b.canConvertToLong()) {
            return a.longValue() == b.longValue(); // JDBC Long and decoded JSON Integer represent the same canonical id/version.
        }
        return a.equals(b);
    }

    /** The payload as this process knows it: unsaved changes included. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> workingCopy(String runId, AgentRunRecord record) {
        Map<String, Object> stored = read(record.getPayloadJson());
        Map<String, Object> live = pending.get(runId);
        if (live == null) return stored;
        // The live payload is authoritative until its buffered events are flushed.
        return live;
    }

    /** The T3 leased-meta hook supplies the received meta, never the model.
     * It must already have been selected by this handler's real record method. */
    public void acceptWorkbenchMeta(Long actor,String session,String run,String generation,
            com.fasterxml.jackson.databind.node.ObjectNode received,long expectedAuthorityVersion,
            java.util.function.Consumer<Map<String,Object>> producer) {
        synchronized(lock(run)) {
            if(generation==null||!generation.equals(writers.get(run)))
                throw com.nexus.chat.service.agent.workbench.WorkbenchException.denied("caller_retired");
            if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
                throw new IllegalStateException("WB meta producer requires a transaction");
            AgentRunRecord record=owned(actor,session,run);
            Map<String,Object> payload=read(write(workingCopy(run,record)));
            if(!received.path("attemptId").asText().equals(payload.get("eventAttempt"))
                    ||!received.path("traceId").asText().equals(payload.get("traceId"))
                    ||!received.path("runId").asText().equals(run))
                throw com.nexus.chat.service.agent.workbench.WorkbenchException.denied("caller_context_invalid");
            Map<String,Object> authority=mapper.convertValue(payload.get("workbenchAuthority"),new TypeReference<Map<String,Object>>(){});
            if(authority==null||!(authority.get("authorityVersion") instanceof Number v))
                throw com.nexus.chat.service.agent.workbench.WorkbenchException.conflict("caller_not_ready");
            if(v.longValue()!=expectedAuthorityVersion) {
                Map<String,Object> accepted=mapper.convertValue(authority.get("acceptedMetaReceipt"),new TypeReference<Map<String,Object>>(){});
                String dataHash=com.nexus.chat.service.agent.workbench.CanonicalJsonV3.hash(received);
                if(accepted==null||!dataHash.equals(accepted.get("metaDataHash")))
                    throw com.nexus.chat.service.agent.workbench.WorkbenchException.conflict("caller_not_ready");
                // Exact accepted meta replay returns the existing immutable receipt.
                return;
            }
            producer.accept(payload);record.setPayloadJson(write(payload));runs.saveAndFlush(record);
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() { synchronized(lock(run)) { pending.put(run,payload); } }
                });
        }
    }

    /** Internal complete authority snapshot for WB guards. Never uses the public
     * sanitized view to guess missing attempt/trace/permit fields. */
    public com.fasterxml.jackson.databind.node.ObjectNode snapshotWorkbenchAuthority(Long actor, String session, String run) {
        synchronized (lock(run)) {
            Map<String,Object> payload = read(write(workingCopy(run, owned(actor, session, run))));
            if (!(payload.get("workbenchRun") instanceof Map<?,?>)
                    || !(payload.get("workbenchAuthority") instanceof Map<?,?>))
                throw com.nexus.chat.service.agent.workbench.WorkbenchException.conflict("caller_not_ready");
            Map<String,Object> wb = mapper.convertValue(payload.get("workbenchAuthority"), new TypeReference<Map<String,Object>>() {});
            Map<String,Object> record = mapper.convertValue(payload.get("workbenchRun"), new TypeReference<Map<String,Object>>() {});
            Map<String,Object> out = new LinkedHashMap<>();
            out.put("parentScope", payload.get("scope")); out.put("manifestId", record.get("manifestId"));
            out.put("workbenchRun", record); out.put("taskRequest", payload.get("workbenchTaskRequest"));
            out.put("userInput", payload.get("input")); out.put("configRef", record.get("configRef"));
            out.put("providerRef", payload.get("providerRef"));
            out.put("eventAttempt", payload.get("eventAttempt")); out.put("traceId", payload.get("traceId"));
            out.put("resuming", Boolean.TRUE.equals(payload.get("resuming")));
            out.put("retiredAttempts", payload.getOrDefault("retiredAttempts", List.of()));
            out.put("liveWriter", writers.containsKey(run)); out.put("sealed", isSealed(payload));
            out.put("authorityVersion", wb.get("authorityVersion"));
            out.put("controlDefinition", payload.get("workbenchControl"));
            out.put("acceptedMetaReceipt", wb.get("acceptedMetaReceipt")); out.put("controlPermit", wb.get("controlPermit"));
            out.put("validatedLogicalPlan", payload.get("workbenchPlan"));
            out.put("retryConfirmation", payload.get("workbenchRetryConfirmation"));
            out.put("registeredSystemNodes", wb.getOrDefault("registeredSystemNodes", List.of()));
            out.put("nodeBindingsHash", wb.get("nodeBindingsHash"));
            out.put("nodeScopes", wb.getOrDefault("nodeScopes", Map.of()));
            return mapper.valueToTree(out);
        }
    }

    /** Safe accepted bootstrap only: no attempt, Key, prompt or future nodes.
     * Used by the one WB buildInvokeBody extension, never from client selectors. */
    public Map<String,Object> workbenchBootstrap(Long actor,String session,String run) {
        synchronized(lock(run)) {
            Map<String,Object> payload=workingCopy(run,owned(actor,session,run));
            if(!(payload.get("workbenchRun") instanceof Map<?,?> wb)||!(wb.get("bootstrap") instanceof Map<?,?> safe))
                throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("bootstrap_incomplete");
            return mapper.convertValue(safe,new TypeReference<Map<String,Object>>(){});
        }
    }

    /** T1 projection producer's transactional publication after T3's real
     * resolver; it cannot create/update actual meta, writer identity or resume. */
    public void publishWorkbenchPlan(com.nexus.chat.dto.agent.WorkbenchDtos.ActualCaller caller,
            com.fasterxml.jackson.databind.node.ObjectNode plan,String nodeBindingsHash,
            com.fasterxml.jackson.databind.node.ArrayNode bindings) {
        synchronized(lock(caller.runId())) {
            if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
                throw new IllegalStateException("WB plan publication requires a transaction");
            AgentRunRecord record=owned(caller.actorUserId(),caller.sessionId(),caller.runId());
            Map<String,Object> payload=read(write(workingCopy(caller.runId(),record)));
            if(!caller.attemptId().equals(payload.get("eventAttempt"))||!caller.traceId().equals(payload.get("traceId"))
                    ||!writers.containsKey(caller.runId())||isSealed(payload))
                throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("caller_retired");
            Map<String,Object> authority=mapper.convertValue(payload.get("workbenchAuthority"),new TypeReference<Map<String,Object>>(){});
            if(authority==null||authority.get("acceptedMetaReceipt")==null)
                throw com.nexus.chat.service.agent.workbench.WorkbenchException.fail("caller_not_ready");
            payload.put("workbenchPlan",mapper.convertValue(plan,Map.class));
            authority.put("nodeBindingsHash",nodeBindingsHash);
            Map<String,Object> nodeScopes=new LinkedHashMap<>();
            bindings.forEach(b->nodeScopes.put(b.path("nodeId").asText(),mapper.convertValue(b.path("validatedChildScope"),Map.class)));
            authority.put("nodeScopes",nodeScopes);payload.put("workbenchAuthority",authority);
            record.setPayloadJson(write(payload));runs.saveAndFlush(record);
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit(){synchronized(lock(caller.runId())){pending.put(caller.runId(),payload);}}
                });
        }
    }

    // ----- reads -----

    public List<Map<String, Object>> list(Long userId, String sessionId) {
        ownedSession(userId, sessionId);
        return runs.findByUserIdAndSessionIdOrderByStartedAtAscIdAsc(userId, sessionId).stream()
                .map(this::view).toList();
    }

    /** The canonical artifact of this run, as an independent copy the caller may mutate. */
    public Map<String, Object> findArtifact(Long userId, String sessionId, String artifactId) {
        ownedSession(userId, sessionId);
        for (AgentRunRecord record : runs.findByUserIdAndSessionIdOrderByStartedAtAscIdAsc(userId, sessionId)) {
            Map<String, Object> current = read(write(workingCopy(record.getRunId(), record)));
            validateScope(userId, sessionId, record.getRunId(), current);
            for (Map<String, Object> artifact : list(current, "artifacts")) {
                if (artifactId.equals(artifact.get("id"))) {
                    validateSummaryContext(userId, sessionId, record.getRunId(), current);
                    if (current.get("summaryContext") != null && !"done".equals(current.get("status"))) throw summaryDenied();
                    Map<String, Object> result = new LinkedHashMap<>(artifact);
                    if (current.get("summaryContext") != null) result.put("summaryContext", current.get("summaryContext"));
                    return result;
                }
            }
        }
        throw new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Artifact not found");
    }

    public void deleteSession(Long userId, String sessionId) {
        ownedSession(userId, sessionId);
        runs.findByUserIdAndSessionIdOrderByStartedAtAscIdAsc(userId, sessionId)
                .forEach(record -> {
                    synchronized (lock(record.getRunId())) {
                        pending.remove(record.getRunId());
                        writers.remove(record.getRunId());
                    }
                });
        runs.deleteByUserIdAndSessionId(userId, sessionId);
    }

    // ----- projection -----

    private static String eventAttempt(Map<String, Object> payload, String event, Map<String, Object> data) {
        if (data.get("attemptId") instanceof String id && !id.isBlank()) return id;
        if ("meta".equals(event) && data.get("traceId") instanceof String trace && !trace.isBlank()) {
            return "legacy:" + trace;
        }
        if (Boolean.TRUE.equals(payload.get("resuming")) && payload.get("resumeTraceId") != null) {
            return "legacy:" + payload.get("resumeTraceId");
        }
        return payload.get("eventAttempt") instanceof String id ? id : "legacy:initial";
    }

    private static String frameAttempt(Map<String, Object> frame) {
        if (frame.get("attemptKey") instanceof String key) return key;
        if (frame.get("data") instanceof Map<?, ?> data && data.get("attemptId") instanceof String id) return id;
        return "legacy:initial";
    }

    static String errorScope(Map<String, Object> data) {
        if (data.get("scope") instanceof String scope && Set.of("run", "agent", "tool", "transport").contains(scope)) {
            return scope;
        }
        if (Boolean.TRUE.equals(data.get("transport"))) return "transport";
        if (data.get("callId") != null) return "tool";
        Object agent = data.get("agentId");
        return agent != null && !"assistant".equals(agent) && !"synth".equals(agent) ? "agent" : "run";
    }

    @SuppressWarnings("unchecked")
    private static void observeElapsed(Map<String, Object> payload, String event, Map<String, Object> data, String attemptKey) {
        if ("meta".equals(event)) payload.put("deliveryMode", data.get("deliveryMode"));
        if ("handover".equals(payload.get("deliveryMode"))) return;
        if (!(data.get("at") instanceof Number at) || at.longValue() < 0) return;
        Map<String, Object> elapsed = (Map<String, Object>) payload.computeIfAbsent("attemptElapsed", key -> new LinkedHashMap<>());
        Object previous = elapsed.get(attemptKey);
        long value = previous instanceof Number number ? Math.max(number.longValue(), at.longValue()) : at.longValue();
        elapsed.put(attemptKey, value);
        payload.put("activeElapsedMs", elapsed.values().stream().filter(Number.class::isInstance)
                .mapToLong(item -> ((Number) item).longValue()).sum());
    }

    private static void statistics(Map<String, Object> payload, Map<String, Object> data) {
        for (String key : List.of("modelCalls", "toolCallCount", "reusedToolCallCount", "usageReported", "usageReportedCalls",
                "usageComplete", "usageScope", "cacheHits", "cacheMisses", "cacheLookups", "cacheHitRate")) {
            if (data.containsKey(key)) payload.put(key, data.get(key));
        }
    }

    private void apply(Map<String, Object> payload, String event, Map<String, Object> data) {
        switch (event) {
            case "delta" -> {
                String text = text(data.get("text"));
                if (Boolean.TRUE.equals(data.get("replayed"))
                        || !java.util.Objects.equals(payload.get("answerAttempt"), payload.get("eventAttempt"))) {
                    payload.put("answer", text);
                } else {
                    payload.put("answer", text(payload.get("answer")) + text);
                }
                payload.put("answerAttempt", payload.get("eventAttempt"));
            }
            case "reasoning" -> {
                // A resumed attempt starts a fresh transcript; the previous one stays in the trace.
                // The replay frame may already have cleared the flag, so the attempt counter decides.
                boolean freshAttempt = Boolean.TRUE.equals(payload.get("resuming"))
                        || !java.util.Objects.equals(payload.get("reasoningAttempt"), payload.get("attempt"));
                if (freshAttempt) {
                    payload.put("reasoning", text(data.get("text")));
                    payload.put("reasoningAttempt", payload.get("attempt"));
                    payload.put("resuming", false);
                } else {
                    payload.put("reasoning", text(payload.get("reasoning")) + text(data.get("text")));
                }
            }
            case "agent_output" -> list(payload, "agentOutputs").add(data);
            case "tool_call" -> {
                Map<String, Object> call = new LinkedHashMap<>(data);
                call.putIfAbsent("status", "running");
                list(payload, "toolCalls").add(call);
            }
            case "tool_result" -> mergeCall(list(payload, "toolCalls"), data);
            case "sources" -> mergeById(list(payload, "sources"), data.get("items"));
            case "artifact" -> {
                Object artifact = data.get("artifact");
                if (artifact instanceof Map<?, ?> map) {
                    mergeById(list(payload, "artifacts"), List.of(map));
                }
            }
            case "usage" -> {
                payload.put("usage", data);
                statistics(payload, data);
            }
            case "done" -> {
                // A stop frame cannot upgrade a run-wide failure; local diagnostics are not run errors.
                payload.put("status", payload.get("error") == null ? statusOf(data.get("finishReason")) : "error");
                payload.put("finishReason", data.get("finishReason"));
                if (data.containsKey("resumable")) payload.put("resumable", data.get("resumable"));
                payload.put("terminalAttempt", payload.get("eventAttempt"));
                statistics(payload, data);
            }
            case "error" -> {
                String scope = errorScope(data);
                if ("run".equals(scope)) {
                    if (payload.get("error") == null) payload.put("error", data);
                    payload.put("status", "error");
                } else {
                    list(payload, "diagnostics").add(data);
                }
            }
            case "meta" -> {
                payload.put("provider", data.get("provider"));
                payload.put("model", data.get("model"));
                if (data.get("executionMode") != null) payload.put("executionMode", data.get("executionMode"));
                if (Boolean.TRUE.equals(data.get("resumed"))) payload.put("resuming", false);
                // The resume request's trace is the one that produced the rest of this run.
                if (data.get("traceId") != null) payload.put("traceId", data.get("traceId"));
            }
            default -> { }
        }
    }

    private static void mergeCall(List<Map<String, Object>> calls, Map<String, Object> data) {
        Object callId = data.get("callId");
        for (int index = calls.size() - 1; index >= 0; index--) {
            Map<String, Object> call = calls.get(index);
            boolean same = callId != null ? callId.equals(call.get("callId"))
                    : data.get("toolName") != null && data.get("toolName").equals(call.get("toolName"));
            for (String identity : List.of("agentId", "nodeId")) {
                if (data.get(identity) != null && call.get(identity) != null
                        && !data.get(identity).equals(call.get(identity))) same = false;
            }
            if (!Boolean.TRUE.equals(data.get("reused")) && data.get("attemptId") != null
                    && call.get("attemptId") != null && !data.get("attemptId").equals(call.get("attemptId"))) same = false;
            if (same) {
                call.putAll(data);
                return;
            }
        }
        calls.add(new LinkedHashMap<>(data));
    }

    private static void mergeById(List<Map<String, Object>> items, Object incoming) {
        if (!(incoming instanceof List<?> list)) return;
        for (Object entry : list) {
            if (!(entry instanceof Map<?, ?> map) || map.get("id") == null) continue;
            String id = String.valueOf(map.get("id"));
            items.removeIf(existing -> id.equals(existing.get("id")));
            items.add(new LinkedHashMap<>((Map<String, Object>) map));
        }
    }

    private static String statusOf(Object finishReason) {
        String reason = finishReason == null ? "stop" : String.valueOf(finishReason);
        return switch (reason) {
            case "stop" -> "done";
            case "length", "max_tokens", "max_output_tokens", "max_iterations", "truncated", "content_filter" -> "truncated";
            case "cancelled", "canceled" -> "cancelled";
            case "interrupted", "timeout" -> "interrupted";
            case "partial" -> "partial";
            default -> "error";
        };
    }

    private boolean shouldSaveNow(String event, int traceSize) {
        // Stages and terminal frames are saved at once; text is saved periodically.
        if (!"delta".equals(event) && !"reasoning".equals(event) && !"agent_output".equals(event)) {
            return true;
        }
        return traceSize % TEXT_SAVE_INTERVAL == 0;
    }

    // ----- helpers -----

    private Map<String, Object> view(AgentRunRecord record) {
        synchronized (lock(record.getRunId())) {
            // A list query may have returned before a waiting writer sealed the row.
            // Refresh columns under the same stripe as the live payload.
            record = runs.findByUserIdAndSessionIdAndRunId(record.getUserId(), record.getSessionId(), record.getRunId())
                    .orElse(record);
            Map<String, Object> payload = read(write(workingCopy(record.getRunId(), record)));
            // Authentication failures must remain 401/403, not be swallowed by the revoked-scope projection below.
            if (payload.get("summaryContext") != null || "READ_WATERMARK".equals(payload.get("summarySource")))
                com.nexus.chat.security.CurrentUser.require(record.getUserId());
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("runId", record.getRunId());
            view.put("sessionId", record.getSessionId());
            view.put("input", payload.get("input"));
            view.put("operationType", payload.get("operationType"));
            if ("READ_WATERMARK".equals(payload.get("summarySource"))) view.put("summarySource", payload.get("summarySource"));
            // Only a handler lease in this process proves liveness; historical running
            // rows from a previous process are interrupted in the projection.
            boolean abandoned = "running".equals(payload.get("status")) && !writers.containsKey(record.getRunId());
            view.put("status", abandoned ? "interrupted" : payload.get("status"));
            view.put("scopeSelection", payload.get("scopeSelection"));
            view.put("expectedBindingVersion", payload.get("expectedBindingVersion"));
            if (payload.get("scope") instanceof Map<?, ?> receipt) {
                for (String key : List.of("bindingVersion", "authorizationVersion", "sessionGeneration", "scopeKey")) view.put(key, receipt.get(key));
            }
            view.put("retryOfRunId", payload.get("retryOfRunId"));
            view.put("startedAt", record.getStartedAt() == null ? null : record.getStartedAt().toString());
            view.put("finishedAt", record.getFinishedAt() == null ? null : record.getFinishedAt().toString());
            // No authority, or a run recorded before scopes existed: nothing can be re-confirmed,
            // so private output is not handed back. Only the owner metadata needed to
            // re-authorize (input, selection, versions) stays visible.
            if (scopes == null || payload.get("scope") == null) {
                view.put("scope", null);
                view.put("scopeState", "unavailable");
                return view;
            }
            try { validateScopeOrLegacy(record.getUserId(), record.getSessionId(), record.getRunId(), payload); }
            catch (RuntimeException revoked) {
                view.put("scope", null);
                view.put("scopeState", "unavailable");
                return view; // Allowlist only: no private output, trace, refs or errors.
            }
            view.put("scope", payload.get("scope"));
            view.put("scopeState", "available");
            if (payload.get("summaryContext") != null) view.put("summaryContext", payload.get("summaryContext"));
            Instant end = record.getFinishedAt() == null ? Instant.now() : record.getFinishedAt();
            Object activeElapsed = payload.get("activeElapsedMs");
            view.put("elapsedMs", activeElapsed instanceof Number number ? number.longValue()
                    : record.getStartedAt() == null ? 0 : Math.max(0, end.toEpochMilli() - record.getStartedAt().toEpochMilli()));
            view.put("elapsedKind", activeElapsed instanceof Number ? "active_attempt_sum" : "legacy_wall_clock_estimate");
            view.put("answer", text(payload.get("answer")));
            view.put("reasoning", text(payload.get("reasoning")));
            view.put("usage", payload.get("usage"));
            view.put("providerRef", payload.get("providerRef"));
            view.put("provider", payload.get("provider"));
            view.put("model", payload.get("model"));
            view.put("options", payload.get("options"));
            if (payload.get("workbenchRun") instanceof Map<?, ?> workbench) {
                Map<String, Object> request = new LinkedHashMap<>();
                for (String field : List.of("version", "executionMode", "goals", "historyMode", "mediaPolicy", "roleProfileIds"))
                    request.put(field, workbench.get(field));
                view.put("workbench", request);
                if (payload.get("workbenchMessageContext") instanceof Map<?, ?> context
                        && "done".equals(record.getStatus()) && record.getFinishedAt() != null
                        && participantSchema != null && participantSchema.enabled()) {
                    var snapshots = mapper.valueToTree(workbench.get("snapshots"));
                    view.put("workbenchPublication", Map.of("actorId",context.get("actorId"),
                            "targetChatId",context.get("targetChatId"), "chatIds",mapper.valueToTree(payload.get("scope")).get("chatIds"),
                            "timeRange",snapshots.get(0).get("boundaryTimeRange")));
                }
            }
            view.put("attachmentRefs", payload.get("attachmentRefs"));
            view.put("traceId", payload.get("traceId") != null ? payload.get("traceId") : payload.get("resumeTraceId"));
            view.put("trace", payload.get("trace"));
            view.put("toolCalls", payload.get("toolCalls"));
            view.put("sources", payload.get("sources"));
            view.put("artifacts", payload.get("artifacts"));
            view.put("error", payload.get("error"));
            view.put("diagnostics", payload.getOrDefault("diagnostics", List.of()));
            view.put("finishReason", payload.get("finishReason"));
            view.put("resumable", payload.get("resumable"));
            view.put("attemptId", payload.get("eventAttempt"));
            statistics(view, payload);
            return view;

        }
    }

    private com.nexus.chat.model.agent.AgentSession ownedSession(Long userId, String sessionId) {
        return sessions.findBySessionIdAndUserId(sessionId, userId)
                .orElseThrow(() -> new AgentException(AgentErrorCode.AGENT_AUTHZ_40301, "No permission for this session"));
    }

    private AgentRunRecord owned(Long userId, String sessionId, String runId) {
        ownedSession(userId, sessionId);
        return runs.findByUserIdAndSessionIdAndRunId(userId, sessionId, runId)
                .orElseThrow(() -> new AgentException(AgentErrorCode.AGENT_PARAM_40001, "Run not found"));
    }

    private Map<String, Object> optionsOf(AgentSessionAndChatDtos.SessionChatRequest request) {
        Map<String, Object> options = new LinkedHashMap<>();
        AgentSessionAndChatDtos.Options given = request == null ? null : request.getOptions();
        options.put("maxIterations", given == null || given.getMaxIterations() == null ? 6 : given.getMaxIterations());
        options.put("maxOutputTokens", given == null ? null : given.getMaxOutputTokens());
        options.put("temperature", given == null || given.getTemperature() == null ? 0.2 : given.getTemperature());
        options.put("collaborationEnabled", given != null && Boolean.TRUE.equals(given.getCollaborationEnabled()));
        options.put("webSearchEnabled", given != null && Boolean.TRUE.equals(given.getWebSearchEnabled()));
        if (given != null) {
            given.validateReasoningEffort();
            if (given.getReasoningEffort() != null) options.put("reasoningEffort", given.getReasoningEffort());
        }
        return options;
    }

    private List<Map<String, Object>> attachmentRefs(AgentSessionAndChatDtos.SessionChatRequest request) {
        List<Map<String, Object>> refs = new ArrayList<>();
        if (request == null || request.getResolvedAttachments() == null) return refs;
        for (Map<String, Object> resolved : request.getResolvedAttachments()) {
            Map<String, Object> ref = new LinkedHashMap<>();
            // The body stays in the workspace; the run keeps only the reference.
            ref.put("id", resolved.get("id"));
            ref.put("fileName", resolved.get("fileName"));
            ref.put("sha256", resolved.get("sha256"));
            refs.add(ref);
        }
        return refs;
    }

    /** Drop anything that could carry a credential, at any depth. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> sanitize(Map<String, Object> data) {
        Map<String, Object> clean = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            String key = entry.getKey();
            if (key != null && SECRET_KEYS.stream().anyMatch(secret -> normalizeKey(secret).equals(normalizeKey(key)))) {
                continue;
            }
            clean.put(key, sanitizedValue(entry.getValue()));
        }
        return clean;
    }

    private static String normalizeKey(String key) {
        return java.text.Normalizer.normalize(key, java.text.Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    @SuppressWarnings("unchecked")
    private static Object sanitizedValue(Object value) {
        if (value instanceof Map<?, ?> map) return sanitize((Map<String, Object>) map);
        if (value instanceof List<?> values) {
            List<Object> clean = new ArrayList<>();
            for (Object item : values) clean.add(sanitizedValue(item));
            return clean;
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        if (value instanceof List<?> existing) {
            return (List<Map<String, Object>>) existing;
        }
        List<Map<String, Object>> fresh = new ArrayList<>();
        payload.put(key, fresh);
        return fresh;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private Map<String, Object> read(String json) {
        try {
            return mapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() { });
        } catch (Exception ex) {
            throw new IllegalStateException("Stored run record is unreadable", ex);
        }
    }

    private String write(Map<String, Object> payload) {
        try {
            return mapper.writeValueAsString(payload);
        } catch (Exception ex) {
            throw new IllegalStateException("Could not store run record", ex);
        }
    }
}
