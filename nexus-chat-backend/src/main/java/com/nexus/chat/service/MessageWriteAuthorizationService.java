package com.nexus.chat.service;

import com.nexus.chat.config.ChatParticipantSchema;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.MessageWriteAuthorization;
import com.nexus.chat.model.MessageWriteAuthorization.Draft;
import com.nexus.chat.model.MessageWriteAuthorization.State;
import com.nexus.chat.repository.MessageWriteAuthorizationRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Internal C2 domain boundary only: no controller, publisher, message writer or client credential adapter.
 * A later server-owned draft resolver must choose the UUID and canonical Draft; neither confirmed=true
 * nor MessageSubmission.writeAuthorization is an input here. Current AGENT submit remains fail-closed.
 */
@Service
@ConditionalOnProperty(prefix = "agent.chat-participant", name = "enabled", havingValue = "true")
public class MessageWriteAuthorizationService {
    private static final Duration MAX_LIFETIME = Duration.ofMinutes(10);
    private final MessageWriteAuthorizationRepository repository;
    private final ChatParticipantSchema schema;
    private final Clock clock;

    @Autowired
    public MessageWriteAuthorizationService(MessageWriteAuthorizationRepository repository, ChatParticipantSchema schema) {
        this(repository, schema, Clock.systemUTC());
    }

    MessageWriteAuthorizationService(MessageWriteAuthorizationRepository repository, ChatParticipantSchema schema, Clock clock) {
        this.repository = Objects.requireNonNull(repository);
        this.schema = Objects.requireNonNull(schema);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Package-private: only a trusted Java draft-generation flow may issue, not a client confirmation body. */
    @Transactional
    MessageWriteAuthorization issue(Draft serverDraft, Duration lifetime) {
        schema.requireEnabled(); // Before even transaction/resource lookup: feature-off has zero new-table reads.
        repository.requireWriteTransaction();
        Objects.requireNonNull(serverDraft, "Trusted canonical server draft required");
        if (lifetime == null || lifetime.isNegative() || lifetime.isZero()
                || lifetime.compareTo(MAX_LIFETIME) > 0 || lifetime.toNanos() % 1_000 != 0) {
            throw new IllegalArgumentException("Authorization lifetime must be positive microseconds, at most ten minutes");
        }
        requireCurrentAccess(serverDraft);
        requireReferences(serverDraft);
        LocalDateTime created = now();
        MessageWriteAuthorization issued = MessageWriteAuthorization.issued(UUID.randomUUID(), serverDraft,
                created, created.plus(lifetime));
        repository.insert(issued);
        return issued;
    }

    /** Must run before allocating/persisting the future message, inside that message's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    LockedAuthorization lockAndValidate(UUID serverOwnedAuthorizationId, Draft request, String clientMsgId) {
        schema.requireEnabled();
        Object transaction = repository.requireWriteTransaction();
        Objects.requireNonNull(request, "Canonical server submission required");
        MessageWriteAuthorization.requireClientMsgId(clientMsgId);
        // Consistent lock order: catalog -> participant -> human -> authorizations -> referenced messages.
        requireCurrentAccess(request);
        MessageWriteAuthorization row = repository.findForUpdate(serverOwnedAuthorizationId)
                .orElseThrow(() -> rejected("required"));
        requireMatches(row, request);
        requireUsableState(row, clientMsgId);
        MessageWriteAuthorization existing = existingRequest(request, clientMsgId).orElse(null);
        if (row.state() == State.CONSUMED
                && (existing == null || !row.binding().messageId().equals(existing.binding().messageId()))) {
            throw rejected("conflict");
        }
        requireReferences(request);
        if (existing != null) requireMessageBinding(existing.binding().messageId(), request, clientMsgId);
        LockedAuthorization locked = new LockedAuthorization(this, transaction, row, request, clientMsgId,
                existing == null ? null : existing.binding().messageId());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) { locked.completed = true; }
        });
        return locked;
    }

    /**
     * No REQUIRES_NEW and no message creation. The caller must flush its message + author metadata first,
     * on the same JDBC resource, then let any failure roll back the WHOLE message transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    Long consume(LockedAuthorization locked, Long messageId) {
        schema.requireEnabled();
        Object transaction = repository.requireWriteTransaction();
        if (locked == null || locked.owner != this || locked.completed || locked.transaction != transaction) {
            throw new IllegalStateException("C2 lock handle cannot escape its originating message transaction");
        }
        if (messageId == null || messageId < 1) throw new IllegalArgumentException("Persisted message id required");
        requireCurrentAccess(locked.request);
        MessageWriteAuthorization row = repository.findForUpdate(locked.snapshot.id())
                .orElseThrow(() -> rejected("required"));
        requireMatches(row, locked.request);
        if (!row.createdAt().equals(locked.snapshot.createdAt()) || !row.expiresAt().equals(locked.snapshot.expiresAt())) {
            throw rejected("conflict");
        }
        requireUsableState(row, locked.clientMsgId);
        Optional<MessageWriteAuthorization> existing = existingRequest(locked.request, locked.clientMsgId);
        requireReferences(locked.request);
        if (existing.isPresent()) {
            Long originalId = existing.get().binding().messageId();
            // Do not hide a newly inserted extra message: force the caller's transaction to roll it back.
            if (!originalId.equals(messageId)
                    || (row.state() == State.CONSUMED && !row.binding().messageId().equals(originalId))) {
                throw rejected("conflict");
            }
            requireMessageBinding(originalId, locked.request, locked.clientMsgId);
            return originalId; // Across draft IDs, an identical request only returns the original; no second consume.
        }
        if (row.state() != State.DRAFT) throw rejected("conflict");
        requireMessageBinding(messageId, locked.request, locked.clientMsgId);
        LocalDateTime consumedAt = now();
        if (consumedAt.isBefore(row.createdAt()) || !consumedAt.isBefore(row.expiresAt())) throw rejected("expired");
        try {
            if (!repository.compareAndConsume(row, locked.clientMsgId, messageId, consumedAt)) throw rejected("conflict");
        } catch (DuplicateKeyException conflictingBinding) {
            throw rejected("conflict"); // Never catch-and-publish or repair a binding after a failed CAS.
        }
        return messageId;
    }

    /** Server-side cancellation can revoke even after access was removed; never changes any issuance fact. */
    @Transactional(propagation = Propagation.MANDATORY)
    MessageWriteAuthorization revoke(UUID serverOwnedAuthorizationId, Draft serverDraft) {
        schema.requireEnabled();
        repository.requireWriteTransaction();
        MessageWriteAuthorization row = repository.findForUpdate(serverOwnedAuthorizationId)
                .orElseThrow(() -> rejected("required"));
        requireMatches(row, serverDraft);
        if (row.state() == State.REVOKED) return row;
        if (row.state() != State.DRAFT || !repository.compareAndRevoke(row)) throw rejected("conflict");
        return row.revoked();
    }

    private Optional<MessageWriteAuthorization> existingRequest(Draft request, String clientMsgId) {
        Optional<MessageWriteAuthorization> existing = repository.findConsumedForRequest(request, clientMsgId);
        if (existing.isPresent()) {
            requireMatches(existing.get(), request);
            if (!clientMsgId.equals(existing.get().binding().clientMsgId())) throw rejected("conflict");
        }
        return existing;
    }

    private void requireCurrentAccess(Draft request) {
        if (!repository.lockCurrentAccess(request)) throw rejected("participant.required");
    }

    private void requireReferences(Draft request) {
        Long sourceId = request.source().sourceMessageId();
        // Every issuer/submit takes reference rows in canonical order, including distinct actors and swapped replies.
        for (Long id : java.util.stream.Stream.of(request.replyToMessageId(), sourceId)
                .filter(Objects::nonNull).distinct().sorted().toList()) {
            if (!repository.lockMessageInTarget(id, request.targetChatId())) {
                throw rejected(Objects.equals(id, request.replyToMessageId()) ? "reply.invalid" : "source.invalid");
            }
        }
        // The trusted resolver rechecks the current session/model binding and Scope in the same submit transaction.
    }

    private static void requireMatches(MessageWriteAuthorization row, Draft request) {
        if (!row.matches(request)) throw rejected("conflict");
    }

    private void requireUsableState(MessageWriteAuthorization row, String clientMsgId) {
        if (row.state() == State.REVOKED) throw rejected("revoked");
        if (row.state() == State.CONSUMED) {
            if (!row.binding().clientMsgId().equals(clientMsgId)) throw rejected("conflict");
            return; // Identical replay may outlive expiry, but live access and stored message facts are still required.
        }
        LocalDateTime at = now();
        if (at.isBefore(row.createdAt()) || !at.isBefore(row.expiresAt())) throw rejected("expired");
    }

    private void requireMessageBinding(Long messageId, Draft request, String clientMsgId) {
        MessageWriteAuthorizationRepository.PersistedMessage message = repository.lockBoundMessage(messageId)
                .orElseThrow(() -> rejected("message.binding.invalid"));
        if (message.senderId() != null || !messageId.equals(message.id())
                || !clientMsgId.equals(message.clientMsgId())
                || !request.payloadHash().equals(message.fingerprint())
                || !request.payloadHash().equals(message.draft().payloadHash())
                || !request.messageNamespace(clientMsgId).equals(message.clientMessageId())) {
            throw rejected("message.binding.invalid");
        }
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    private static BusinessException rejected(String reason) {
        return new BusinessException("error.message.agent.authorization." + reason);
    }

    /** Private construction + resource/completion guard; a transient lock handle is not a second fact store. */
    static final class LockedAuthorization {
        private final MessageWriteAuthorizationService owner;
        private final Object transaction;
        private final MessageWriteAuthorization snapshot;
        private final Draft request;
        private final String clientMsgId;
        private final Long existingMessageId;
        private boolean completed;

        private LockedAuthorization(MessageWriteAuthorizationService owner, Object transaction,
                                    MessageWriteAuthorization snapshot, Draft request, String clientMsgId,
                                    Long existingMessageId) {
            this.owner = owner;
            this.transaction = transaction;
            this.snapshot = snapshot;
            this.request = request;
            this.clientMsgId = clientMsgId;
            this.existingMessageId = existingMessageId;
        }

        Optional<Long> existingMessageId() { return Optional.ofNullable(existingMessageId); }
    }
}
