package com.nexus.chat.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.config.ChatParticipantSchema;
import com.nexus.chat.config.MessageValidationInterceptor;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.AgentSessionActorBinding;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageSource;
import com.nexus.chat.model.MessageWriteAuthorization;
import com.nexus.chat.model.MessageWriteAuthorization.Draft;
import com.nexus.chat.repository.JdbcAgentParticipantRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.repository.MessageWriteAuthorizationRepository;
import com.nexus.chat.security.CurrentUser;
import com.nexus.chat.service.agent.AgentProviderService;
import com.nexus.chat.service.agent.AgentSessionService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Trusted resolver -> issuer only. Reads Java-owned, completed run output captured under an explicit
 * session/actor/model relation BEFORE the real gateway invocation. No model HTTP, message writer,
 * client content/actor/target/auth string/confirmed input, or public AGENT publish adapter exists here.
 */
@Service
@ConditionalOnProperty(prefix = "agent.chat-participant", name = "enabled", havingValue = "true")
public class AgentMessageDraftService {
    private static final Duration LIFETIME = Duration.ofMinutes(5);
    private final ChatParticipantSchema schema;
    private final JdbcTemplate jdbc;
    private final JdbcAgentParticipantRepository actors;
    private final MessageWriteAuthorizationService issuer;
    private final MessageWriteAuthorizationRepository grants;
    private final AgentSessionService sessions;
    private final AgentScopeService scopes;
    private final AgentProviderService providers;
    private final MessageRepository messages;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    private final Clock clock;
    @org.springframework.beans.factory.annotation.Value("${agent.data-time-zone:Asia/Shanghai}")
    private String dataTimeZone = "Asia/Shanghai";

    @Autowired
    public AgentMessageDraftService(ChatParticipantSchema schema, JdbcTemplate jdbc,
            JdbcAgentParticipantRepository actors, MessageWriteAuthorizationService issuer,
            MessageWriteAuthorizationRepository grants, AgentSessionService sessions, AgentScopeService scopes,
            AgentProviderService providers, MessageRepository messages, ObjectMapper json,
            PlatformTransactionManager transactions) {
        this(schema, jdbc, actors, issuer, grants, sessions, scopes, providers, messages, json, transactions, Clock.systemUTC());
    }

    AgentMessageDraftService(ChatParticipantSchema schema, JdbcTemplate jdbc,
            JdbcAgentParticipantRepository actors, MessageWriteAuthorizationService issuer,
            MessageWriteAuthorizationRepository grants, AgentSessionService sessions, AgentScopeService scopes,
            AgentProviderService providers, MessageRepository messages, ObjectMapper json,
            PlatformTransactionManager transactions, Clock clock) {
        this.schema = Objects.requireNonNull(schema); this.jdbc = Objects.requireNonNull(jdbc);
        this.actors = Objects.requireNonNull(actors); this.issuer = Objects.requireNonNull(issuer);
        this.grants = Objects.requireNonNull(grants); this.sessions = Objects.requireNonNull(sessions);
        this.scopes = Objects.requireNonNull(scopes); this.providers = Objects.requireNonNull(providers);
        this.messages = Objects.requireNonNull(messages); this.json = Objects.requireNonNull(json);
        this.transaction = new TransactionTemplate(Objects.requireNonNull(transactions));
        this.clock = Objects.requireNonNull(clock);
    }

    /** Only identifiers of an owned Java run: canonical text and every issuance fact are reloaded server-side. */
    public AuthorizedDraft resolveGenerated(String sessionId, String runId) {
        schema.requireEnabled(); // Before any new table/owner lookup; feature-off cannot issue a grant.
        if (sessionId == null || !sessionId.matches("[A-Za-z0-9_-]{1,64}")
                || runId == null || !runId.matches("[A-Za-z0-9_-]{8,64}")) throw denied();
        Long owner = CurrentUser.require();
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Draft resolution must start its own short issuance transaction after generation");
        }
        return Objects.requireNonNull(transaction.execute(status -> resolve(owner, sessionId, runId)));
    }

    private ResolvedRun resolveRun(Long owner, String session, String runId) {
        grants.requireWriteTransaction();
        var ownedSession = sessions.mustOwn(owner, session);
        AgentSessionActorBinding binding = actors.lockSessionActorBinding(session, owner).orElseThrow(AgentMessageDraftService::denied);
        if (!owner.equals(ownedSession.getUserId()) || !session.equals(ownedSession.getSessionId())
                || !binding.targetChatId().equals(ownedSession.getBoundChatId())) throw denied();
        OwnedRun run = lockRun(owner, session, runId);
        if (!"done".equals(run.status()) || run.finishedAt() == null) throw denied();
        ObjectNode payload = read(run.payload());
        JsonNode context = payload.path("m3ReplyContext");
        if (!context.isObject() || number(context, "schemaVersion") != 1
                || number(context, "ownerUserId") != owner || !session.equals(text(context, "sessionId"))
                || !runId.equals(text(context, "runId")) || !"AGENT".equals(text(context, "actorType"))
                || !binding.agentId().equals(text(context, "actorId"))
                || number(context, "targetChatId") != binding.targetChatId()
                || number(context, "actorBindingVersion") != binding.bindingVersion()
                || !binding.createdAt().toString().equals(text(context, "bindingCreatedAt"))
                || number(context, "providerId") != binding.providerId()
                || !binding.modelName().equals(text(context, "modelName"))
                || !runId.equals(text(payload, "runId")) || !"REPLY_SUGGEST".equals(text(payload, "operationType"))
                || !"done".equals(text(payload, "status")) || !"stop".equals(text(payload, "finishReason"))) throw denied();
        requireSuccessfulSources(payload);
        AuthorizedScope scope = scope(payload.get("scope"));
        if (!owner.equals(scope.actorUserId()) || !session.equals(scope.sessionId()) || !runId.equals(scope.runId())
                || !scope.chatIds().contains(binding.targetChatId())
                || !scope.grantId().equals(text(context, "grantId")) || !scope.scopeKey().equals(text(context, "scopeKey"))
                || number(context, "scopeBindingVersion") != scope.bindingVersion()
                || number(context, "authorizationVersion") != scope.authorizationVersion()
                || number(context, "sessionGeneration") != scope.sessionGeneration()
                || !scope.equals(scopes.validate(owner, session, runId, scope))) throw denied();
        var actor = actors.findActiveActor(binding.agentId()).orElseThrow(AgentMessageDraftService::denied);
        if (!binding.agentId().equals(actor.id()) || !actors.isParticipant(binding.targetChatId(), actor.id())) throw denied();
        var provider = providers.resolveForRequest(owner, binding.providerId()).orElseThrow(AgentMessageDraftService::denied);
        if (!binding.providerId().equals(provider.id()) || !binding.modelName().equals(provider.defaultModel())
                || !Objects.equals(provider.provider(), text(context, "providerAdapter"))
                || !Objects.equals(provider.provider(), text(payload, "provider"))
                || !binding.modelName().equals(text(payload, "model"))
                || number(payload.path("providerRef"), "providerId") != binding.providerId()) throw denied();
        Long source = nullableNumber(context, "sourceMessageId"), reply = nullableNumber(context, "replyToMessageId");
        String output = generatedReply(text(payload, "answer"));
        if (output.isBlank()) throw denied();
        MessageValidationInterceptor.validateTextContent(output);
        String canonical = MessageValidationInterceptor.sanitizeContent(output);
        if (canonical == null || canonical.isBlank()) throw denied();
        Draft draft = new Draft(MessageWriteAuthorization.Action.AGENT_REPLY_PUBLISH, actor.author(), owner,
                binding.targetChatId(), canonical, Message.MessageType.text, null,
                new MessageSource(MessageSource.Trigger.AGENT_CONFIRMED_REPLY, session, runId, source), reply);
        // Same order for first issuance and UUID reuse: live actor -> participant -> human -> source/reply rows.
        if (!grants.lockCurrentAccess(draft)) throw denied();
        requireReadReceipt(payload, source, context.get("sourceRevision"), binding.targetChatId());
        if (!Objects.equals(source, reply)) requireReadReceipt(payload, reply, context.get("replyRevision"), binding.targetChatId());
        if (source != null && reply != null && reply < source) {
            requireReference(reply, context.get("replyRevision"), binding.targetChatId(), scope);
            requireReference(source, context.get("sourceRevision"), binding.targetChatId(), scope);
        } else {
            requireReference(source, context.get("sourceRevision"), binding.targetChatId(), scope);
            requireReference(reply, context.get("replyRevision"), binding.targetChatId(), scope);
        }
        return new ResolvedRun(run, payload, draft);
    }

    private AuthorizedDraft resolve(Long owner, String session, String runId) {
        ResolvedRun resolved = resolveRun(owner, session, runId);
        OwnedRun run = resolved.run(); ObjectNode payload = resolved.payload(); Draft draft = resolved.draft();
        MessageWriteAuthorization authorization;
        JsonNode previous = payload.get("m3WriteAuthorizationId");
        if (previous != null && !previous.isNull()) {
            String id = text(payload, "m3WriteAuthorizationId");
            UUID uuid;
            try { uuid = UUID.fromString(id); } catch (IllegalArgumentException invalid) { throw denied(); }
            if (!uuid.toString().equals(id)) throw denied();
            authorization = grants.findForUpdate(uuid).orElseThrow(AgentMessageDraftService::denied);
            LocalDateTime now = LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
            if (!authorization.matches(draft) || authorization.state() != MessageWriteAuthorization.State.DRAFT
                    || authorization.binding() != null || now.isBefore(authorization.createdAt())
                    || !now.isBefore(authorization.expiresAt())) throw denied();
        } else {
            authorization = issuer.issue(draft, LIFETIME); // The existing issuer re-locks live human/Agent access and refs.
            ObjectNode saved = payload.deepCopy();
            saved.put("m3WriteAuthorizationId", authorization.id().toString());
            if (jdbc.update("UPDATE agent_run SET payload_json = ? WHERE id = ? AND user_id = ? AND session_id = ? "
                    + "AND run_id = ? AND status = 'done'", write(saved), run.id(), owner, session, runId) != 1) {
                throw denied(); // Same transaction rolls back the grant; never return an unbound/unstored UUID.
            }
        }
        return new AuthorizedDraft(authorization.id(), draft, draft.payloadHash(), authorization.expiresAt());
    }

    /** HTTP confirmation selects only an owned UUID and stable request id; every other field is server-owned. */
    public WriteGrant prepareConfirmation(String sessionId, String runId, UUID authorizationId, String clientMsgId) {
        schema.requireEnabled();
        Long owner = CurrentUser.require();
        if (sessionId == null || !sessionId.matches("[A-Za-z0-9_-]{1,64}")
                || runId == null || !runId.matches("[A-Za-z0-9_-]{8,64}")) throw denied();
        Objects.requireNonNull(authorizationId); MessageWriteAuthorization.requireClientMsgId(clientMsgId);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Confirmation preparation must not enclose the message transaction");
        }
        return Objects.requireNonNull(transaction.execute(status -> {
            var selected = grants.findOwned(authorizationId, owner).orElseThrow(AgentMessageDraftService::denied);
            String session = selected.source().agentSessionId(), run = selected.source().runId();
            if (!sessionId.equals(session) || !runId.equals(run)) throw denied();
            ResolvedRun resolved = resolveRun(owner, session, run);
            var current = grants.findForUpdate(authorizationId).orElseThrow(AgentMessageDraftService::denied);
            requireConfirmation(current, resolved, authorizationId, clientMsgId);
            return new WriteGrant(this, authorizationId, resolved.draft(), clientMsgId);
        }));
    }

    /** Mandatory re-read inside the ONE MessageService.submit transaction, after its pipeline clock lock. */
    Draft revalidate(WriteGrant grant, MessageSubmission submission) {
        schema.requireEnabled();
        grants.requireWriteTransaction();
        if (grant == null || grant.origin != this || submission.writeAuthorization() != grant
                || !CurrentUser.require().equals(grant.canonical.invokingUserId())
                || !grant.matches(submission)) throw denied();
        ResolvedRun resolved = resolveRun(grant.canonical.invokingUserId(), grant.canonical.source().agentSessionId(),
                grant.canonical.source().runId());
        var row = grants.findForUpdate(grant.authorizationId).orElseThrow(AgentMessageDraftService::denied);
        requireConfirmation(row, resolved, grant.authorizationId, grant.clientMsgId);
        if (!resolved.draft().equals(grant.canonical)) throw denied();
        return resolved.draft();
    }

    private void requireConfirmation(MessageWriteAuthorization row, ResolvedRun run, UUID selected, String clientMsgId) {
        if (!row.matches(run.draft()) || !selected.toString().equals(text(run.payload(), "m3WriteAuthorizationId"))
                || row.state() == MessageWriteAuthorization.State.REVOKED) throw denied();
        if (row.state() == MessageWriteAuthorization.State.CONSUMED) {
            if (row.binding() == null || !clientMsgId.equals(row.binding().clientMsgId())) throw denied();
        } else {
            LocalDateTime at = LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
            if (row.binding() != null || at.isBefore(row.createdAt()) || !at.isBefore(row.expiresAt())) throw denied();
        }
    }

    /** Not serializable as a credential and not constructible by any HTTP/body adapter. Only this resolver creates it. */
    public static final class WriteGrant {
        private final AgentMessageDraftService origin;
        private final UUID authorizationId;
        private final Draft canonical;
        private final String clientMsgId;
        private WriteGrant(AgentMessageDraftService origin, UUID authorizationId, Draft canonical, String clientMsgId) {
            this.origin = origin; this.authorizationId = authorizationId; this.canonical = canonical; this.clientMsgId = clientMsgId;
        }
        UUID authorizationId() { return authorizationId; }
        public MessageSubmission submission() {
            return new MessageSubmission(canonical.targetChatId(), canonical.actor(), canonical.invokingUserId(),
                    canonical.content(), canonical.messageType(), canonical.fileUrl(), clientMsgId,
                    canonical.replyToMessageId(), canonical.source(), this);
        }
        private boolean matches(MessageSubmission submission) {
            return clientMsgId.equals(submission.clientMsgId()) && canonical.targetChatId().equals(submission.targetChatId())
                    && canonical.actor().equals(submission.author()) && canonical.invokingUserId().equals(submission.invokingUserId())
                    && Objects.equals(canonical.content(), submission.content()) && canonical.messageType() == submission.messageType()
                    && Objects.equals(canonical.fileUrl(), submission.fileUrl()) && canonical.source().equals(submission.source())
                    && Objects.equals(canonical.replyToMessageId(), submission.replyToMessageId());
        }
    }

    private record ResolvedRun(OwnedRun run, ObjectNode payload, Draft draft) {}

    private OwnedRun lockRun(Long owner, String session, String run) {
        List<OwnedRun> rows = jdbc.query("SELECT id, user_id, session_id, run_id, status, finished_at, payload_json "
                        + "FROM agent_run WHERE user_id = ? AND session_id = ? AND run_id = ? FOR UPDATE",
                (rs, row) -> new OwnedRun(rs.getLong("id"), rs.getLong("user_id"), rs.getString("session_id"),
                        rs.getString("run_id"), rs.getString("status"), rs.getTimestamp("finished_at"), rs.getString("payload_json")),
                owner, session, run);
        if (rows.size() != 1 || rows.get(0).id() < 1 || !owner.equals(rows.get(0).owner())
                || !session.equals(rows.get(0).session()) || !run.equals(rows.get(0).run())) throw denied();
        return rows.get(0);
    }

    private void requireReference(Long id, JsonNode revision, Long target, AuthorizedScope scope) {
        if (id == null) {
            if (revision != null && !revision.isNull()) throw denied();
            return;
        }
        if (revision == null || !revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 0) throw denied();
        var message = messages.findById(id).orElseThrow(AgentMessageDraftService::denied);
        List<Message> locked = jdbc.query("SELECT chat_id, revision, created_at FROM messages WHERE id = ? FOR UPDATE", (rs, row) -> {
            Message snapshot = new Message(); snapshot.setChatId(rs.getLong("chat_id"));
            long value = rs.getLong("revision"); snapshot.setRevision(rs.wasNull() ? null : value);
            Timestamp at = rs.getTimestamp("created_at"); snapshot.setCreatedAt(at == null ? null : at.toLocalDateTime());
            return snapshot;
        }, id);
        if (locked.size() != 1) throw denied();
        var current = locked.get(0); var at = current.getCreatedAt(); var range = scope.timeRange();
        var storageZone = java.time.ZoneId.of(dataTimeZone);
        if (!target.equals(message.getChatId()) || !target.equals(current.getChatId())
                || !Objects.equals(current.getRevision(), revision.longValue()) || at == null
                || (range.fromLocal(storageZone) != null && at.isBefore(range.fromLocal(storageZone)))
                || (range.toLocal(storageZone) != null && !at.isBefore(range.toLocal(storageZone)))) throw denied();
    }

    private String generatedReply(String answer) {
        // The real REPLY_SUGGEST producer emits structured JSON. Never publish the JSON wrapper or a client draft.
        List<String> candidates = new java.util.ArrayList<>(List.of(answer.split("```")));
        candidates.add(answer);
        for (String candidate : candidates) {
            candidate = candidate.trim();
            if (candidate.startsWith("json")) candidate = candidate.substring(4).trim();
            if (!candidate.startsWith("{")) continue;
            JsonNode result;
            try { result = json.readTree(candidate); } catch (Exception invalidJson) { continue; }
            if (result == null || !result.isObject() || !result.path("draft").isTextual()
                    || result.path("draft").textValue().isBlank()) throw denied();
            JsonNode alternatives = result.get("alternatives");
            if (alternatives != null) {
                if (!alternatives.isArray()) throw denied();
                for (JsonNode alternative : alternatives) if (!alternative.isTextual()) throw denied();
            }
            return result.path("draft").textValue().trim();
        }
        throw denied();
    }

    /** A checked anchor is not evidence of a model read. Require the actual successful recorded read call too. */
    private static void requireReadReceipt(JsonNode payload, Long messageId, JsonNode expectedRevision, Long target) {
        if (messageId == null) return;
        if (expectedRevision == null || !expectedRevision.isIntegralNumber()
                || !expectedRevision.canConvertToLong() || expectedRevision.longValue() < 0) throw denied();
        for (JsonNode call : payload.path("toolCalls")) {
            if (!"get_message_by_id".equals(call.path("toolName").asText()) || !call.path("args").isObject()) continue;
            JsonNode arguments = call.get("args");
            Long snake = toolMessageId(arguments.get("message_id")), camel = toolMessageId(arguments.get("messageId"));
            JsonNode receipt = call.get("result");
            if ((snake != null || camel != null) && (snake == null || messageId.equals(snake))
                    && (camel == null || messageId.equals(camel)) && receipt != null && receipt.isObject()
                    && messageId.equals(toolMessageId(receipt.get("messageId")))
                    && target.equals(toolMessageId(receipt.get("chatId")))
                    && receipt.path("revision").isIntegralNumber() && receipt.path("revision").canConvertToLong()
                    && receipt.path("revision").longValue() == expectedRevision.longValue()
                    && receipt.path("payloadHash").isTextual()
                    && receipt.path("payloadHash").textValue().matches("[0-9a-f]{64}")) return;
        }
        throw denied();
    }

    private static Long toolMessageId(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0) return value.longValue();
        if (value.isTextual() && value.textValue().matches("[1-9][0-9]{0,18}")) {
            try { return Long.parseLong(value.textValue()); } catch (NumberFormatException overflow) { throw denied(); }
        }
        throw denied();
    }

    private static void requireSuccessfulSources(JsonNode payload) {
        JsonNode error = payload.get("error"), diagnostics = payload.get("diagnostics"), calls = payload.get("toolCalls");
        if ((error != null && !error.isNull()) || (diagnostics != null && !diagnostics.isNull()
                && (!diagnostics.isArray() || !diagnostics.isEmpty())) || calls == null || !calls.isArray()) throw denied();
        for (JsonNode call : calls) {
            if (!call.isObject() || !Set.of("success", "ok", "done", "completed").contains(
                    text(call, "status").toLowerCase(java.util.Locale.ROOT))
                    || !call.hasNonNull("result") || call.path("result").isEmpty()
                    || (call.has("error") && !call.get("error").isNull())
                    || (call.path("result").has("error") && !call.path("result").get("error").isNull())
                    || call.path("result").path("isError").asBoolean(false)) throw denied();
        }
    }

    private ObjectNode read(String payload) {
        try {
            JsonNode parsed = json.readTree(payload);
            if (!(parsed instanceof ObjectNode object)) throw denied();
            return object;
        } catch (BusinessException invalid) { throw invalid; }
        catch (Exception invalid) { throw denied(); }
    }
    private AuthorizedScope scope(JsonNode node) {
        try { return Objects.requireNonNull(json.treeToValue(node, AuthorizedScope.class)); }
        catch (Exception invalid) { throw denied(); }
    }
    private String write(ObjectNode payload) {
        try { return json.writeValueAsString(payload); } catch (Exception invalid) { throw denied(); }
    }
    private static String text(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || !value.isTextual()) throw denied();
        return value.textValue();
    }
    private static long number(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1) throw denied();
        return value.longValue();
    }
    private static Long nullableNumber(JsonNode node, String name) {
        JsonNode value = node.get(name);
        return value == null || value.isNull() ? null : number(node, name);
    }
    private static BusinessException denied() { return new BusinessException("error.message.agent.draft.untrusted"); }
    private record OwnedRun(long id, Long owner, String session, String run, String status, Timestamp finishedAt, String payload) {}

    /** Canonical response only. Confirmation must reload this server binding, not accept edited response fields. */
    public record AuthorizedDraft(UUID authorizationId, Draft draft, String payloadHash, LocalDateTime expiresAt) {
        public AuthorizedDraft {
            Objects.requireNonNull(authorizationId); Objects.requireNonNull(draft); Objects.requireNonNull(expiresAt);
            if (!draft.payloadHash().equals(payloadHash)) throw new IllegalArgumentException("Canonical draft hash required");
        }
    }
}
