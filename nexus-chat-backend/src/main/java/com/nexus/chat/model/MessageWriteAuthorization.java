package com.nexus.chat.model;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/** Immutable JDBC snapshot of a server-owned draft, never a client credential or JPA entity. */
public record MessageWriteAuthorization(UUID id, Action action, State state, ActorRef actor,
                                        Long invokingUserId, Long targetChatId, String payloadHash,
                                        MessageSource source, Long replyToMessageId,
                                        LocalDateTime createdAt, LocalDateTime expiresAt, Binding binding) {
    public enum Action { AGENT_REPLY_PUBLISH }
    public enum State { DRAFT, CONSUMED, REVOKED }

    public MessageWriteAuthorization {
        Objects.requireNonNull(id, "Server authorization id required");
        Objects.requireNonNull(state, "Authorization state required");
        requireFacts(action, actor, invokingUserId, targetChatId, source, replyToMessageId);
        if (payloadHash == null || !payloadHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Versioned SHA-256 payload hash required");
        }
        requireMicros(createdAt);
        requireMicros(expiresAt);
        if (!expiresAt.isAfter(createdAt)) throw new IllegalArgumentException("Positive authorization lifetime required");
        if ((state == State.CONSUMED) != (binding != null)) {
            throw new IllegalArgumentException("Only CONSUMED has a client/message binding");
        }
        if (binding != null && (binding.consumedAt().isBefore(createdAt)
                || !binding.consumedAt().isBefore(expiresAt))) {
            throw new IllegalArgumentException("Consumption must occur within the draft lifetime");
        }
    }

    public static MessageWriteAuthorization issued(UUID id, Draft draft,
                                                    LocalDateTime createdAt, LocalDateTime expiresAt) {
        Objects.requireNonNull(draft, "Server draft required");
        return new MessageWriteAuthorization(id, draft.action(), State.DRAFT, draft.actor(),
                draft.invokingUserId(), draft.targetChatId(), draft.payloadHash(), draft.source(),
                draft.replyToMessageId(), createdAt, expiresAt, null);
    }

    public boolean matches(Draft draft) {
        return draft != null && action == draft.action() && actor.equals(draft.actor())
                && invokingUserId.equals(draft.invokingUserId()) && targetChatId.equals(draft.targetChatId())
                && payloadHash.equals(draft.payloadHash()) && source.equals(draft.source())
                && Objects.equals(replyToMessageId, draft.replyToMessageId());
    }

    /** Does not mutate this snapshot. JDBC must still CAS all issuance facts in the caller's transaction. */
    public MessageWriteAuthorization consumed(String clientMsgId, Long messageId, LocalDateTime at) {
        Binding next = new Binding(clientMsgId, messageId, at);
        if (state == State.CONSUMED) {
            if (binding.clientMsgId().equals(clientMsgId) && binding.messageId().equals(messageId)) return this;
            throw new IllegalStateException("Consumption binding is immutable");
        }
        if (state != State.DRAFT) throw new IllegalStateException("Revoked authorization cannot be consumed");
        return new MessageWriteAuthorization(id, action, State.CONSUMED, actor, invokingUserId,
                targetChatId, payloadHash, source, replyToMessageId, createdAt, expiresAt, next);
    }

    public MessageWriteAuthorization revoked() {
        if (state == State.CONSUMED) throw new IllegalStateException("Consumed authorization cannot be rebound or revoked");
        if (state == State.REVOKED) return this;
        return new MessageWriteAuthorization(id, action, State.REVOKED, actor, invokingUserId,
                targetChatId, payloadHash, source, replyToMessageId, createdAt, expiresAt, null);
    }

    public record Binding(String clientMsgId, Long messageId, LocalDateTime consumedAt) {
        public Binding {
            requireClientMsgId(clientMsgId);
            requirePositive(messageId, "Bound message id");
            requireMicros(consumedAt);
        }
    }

    /** Canonical, server-validated content/attachment and provenance, not an HTTP request body. */
    public record Draft(Action action, ActorRef actor, Long invokingUserId, Long targetChatId,
                        String content, Message.MessageType messageType, String fileUrl,
                        MessageSource source, Long replyToMessageId) {
        public Draft {
            requireFacts(action, actor, invokingUserId, targetChatId, source, replyToMessageId);
            Objects.requireNonNull(messageType, "Canonical message type required");
            if ((messageType == Message.MessageType.text || messageType == Message.MessageType.emoji)
                    && (content == null || content.isBlank())) {
                throw new IllegalArgumentException("Non-empty canonical text required");
            }
        }

        /** Null-safe, length-prefixed UTF-8; includes action, actor, invoker, target, source and reply. */
        public String payloadHash() {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded(
                        "nexus-agent-reply-payload-v1", action.name(), actor.type().name(), actor.id(),
                        invokingUserId.toString(), targetChatId.toString(), content, messageType.name(), fileUrl,
                        source.trigger().name(), source.agentSessionId(), source.runId(),
                        text(source.sourceMessageId()), text(replyToMessageId))));
            } catch (NoSuchAlgorithmException unavailable) {
                throw new IllegalStateException("SHA-256 unavailable", unavailable);
            }
        }

        /** Future AGENT pipeline namespace; never changes the existing USER deduplication adapter. */
        public String messageNamespace(String clientMsgId) {
            requireClientMsgId(clientMsgId);
            return UUID.nameUUIDFromBytes(encoded("nexus-agent-message-v1", actor.type().name(), actor.id(),
                    targetChatId.toString(), invokingUserId.toString(), clientMsgId)).toString();
        }
    }

    public static void requireClientMsgId(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException("Stable canonical AGENT client message id required");
        }
    }

    private static void requireFacts(Action action, ActorRef actor, Long invoker, Long target,
                                     MessageSource source, Long reply) {
        if (action != Action.AGENT_REPLY_PUBLISH || actor == null || actor.type() != ActorRef.Type.AGENT) {
            throw new IllegalArgumentException("AGENT reply action and typed actor required");
        }
        requirePositive(invoker, "Authenticated human invoker");
        requirePositive(target, "Single target chat");
        if (source == null || source.trigger() != MessageSource.Trigger.AGENT_CONFIRMED_REPLY) {
            throw new IllegalArgumentException("Server-owned structured AGENT reply source required");
        }
        if (reply != null) requirePositive(reply, "Reply message id");
    }

    private static void requirePositive(Long value, String name) {
        if (value == null || value < 1) throw new IllegalArgumentException(name + " must be positive");
    }

    private static void requireMicros(LocalDateTime value) {
        if (value == null || value.getNano() % 1_000 != 0) {
            throw new IllegalArgumentException("UTC DATETIME(6) precision required");
        }
    }

    private static String text(Long value) { return value == null ? null : value.toString(); }

    private static byte[] encoded(String... fields) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            for (String field : fields) {
                if (field == null) out.writeInt(-1);
                else {
                    byte[] utf8 = field.getBytes(StandardCharsets.UTF_8);
                    out.writeInt(utf8.length);
                    out.write(utf8);
                }
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("Cannot fingerprint server draft", impossible);
        }
    }
}
