package com.nexus.chat.service;

import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.MessageEditHistoryDTO;
import com.nexus.chat.dto.MessageReactionDTO;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.AgentActor;
import com.nexus.chat.model.FileUpload;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageDeliveryStatus;
import com.nexus.chat.model.MessageEditHistory;
import com.nexus.chat.model.MessageReaction;
import com.nexus.chat.model.MessageReadStatus;
import com.nexus.chat.model.User;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.FileUploadRepository;
import com.nexus.chat.repository.MessageDeliveryStatusRepository;
import com.nexus.chat.repository.MessageEditHistoryRepository;
import com.nexus.chat.repository.MessageReactionRepository;
import com.nexus.chat.repository.MessageReadStatusRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class MessageService {

    private static final int EDIT_WINDOW_MINUTES = 15;
    private static final int RECALL_WINDOW_MINUTES = 2;
    private static final int MAX_EDIT_COUNT = 3;

    private final MessageRepository messageRepository;
    private final UserRepository userRepository;
    private final ChatMemberRepository chatMemberRepository;
    private final MessageReadStatusRepository messageReadStatusRepository;
    private final FileUploadRepository fileUploadRepository;
    private final MessageSequenceService messageSequenceService;
    private final MessageReactionRepository messageReactionRepository;
    private final MessageDeliveryStatusRepository messageDeliveryStatusRepository;
    private final MessageEditHistoryRepository messageEditHistoryRepository;
    private final FileAccessService fileAccessService;
    private final MessageRevisionService revisions;
    private final MessagePublicationService publication;
    private final com.nexus.chat.repository.ChatRepository chatRepository;

    @org.springframework.beans.factory.annotation.Autowired
    private ContactInteractionPolicy interactionPolicy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.service.agent.workbench.WorkbenchFactVersionService factVersions;

    // M3 is an explicit JDBC extension. These optional fields keep legacy tests and
    // feature-off startup on the unchanged USER path without touching new tables.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.config.ChatParticipantSchema participantSchema;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.repository.JdbcMessageAuthorMetadataRepository authorMetadata;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexus.chat.repository.JdbcAgentParticipantRepository agentParticipants;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AgentMessageDraftService messageDrafts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MessageWriteAuthorizationService writeAuthorizations;

    /**
     * Send a message with sequence number and client message ID for deduplication.
     * Phase 3: Full reliability support.
     */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public MessageDTO sendMessage(Long chatId, Long senderId, String content, Message.MessageType messageType,
            String fileUrl, String clientMsgId) {
        return submit(MessageSubmission.user(chatId, senderId, content, messageType, fileUrl, clientMsgId, null));
    }

    /**
     * Existing USER adapter. Both this entry point and submit(...) are transaction
     * boundaries for external callers; this delegation keeps the original public
     * signatures and all message behavior in the single submit body.
     */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public MessageDTO sendMessage(Long chatId, Long senderId, String content, Message.MessageType messageType,
            String fileUrl, String clientMsgId, Long replyToMessageId) {
        return submit(MessageSubmission.user(chatId, senderId, content, messageType, fileUrl, clientMsgId, replyToMessageId));
    }

    /** Single persistence/revision/recipient/publication transaction for every author. */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public MessageDTO submit(MessageSubmission submission) {
        boolean agent = submission.author().type() == ActorRef.Type.AGENT;
        if (agent) {
            if (submission.writeAuthorization() == null || !m3Enabled() || messageDrafts == null || writeAuthorizations == null
                    || submission.source().trigger() != com.nexus.chat.model.MessageSource.Trigger.AGENT_CONFIRMED_REPLY) {
                throw new BusinessException("error.message.agent.authorization.required");
            }
        } else {
            if (!submission.author().isUser(submission.invokingUserId())) {
                throw new BusinessException("error.message.author.invoker.mismatch");
            }
            if (submission.source().trigger() != com.nexus.chat.model.MessageSource.Trigger.USER_SEND
                    || submission.writeAuthorization() != null) {
                throw new BusinessException("error.message.agent.authorization.required");
            }
        }
        Long chatId = submission.targetChatId();
        Long invokingUserId = submission.invokingUserId();
        Long senderId = agent ? null : submission.author().userId();
        String content = submission.content();
        Message.MessageType messageType = submission.messageType();
        String fileUrl = submission.fileUrl();
        String clientMsgId = submission.clientMsgId();
        Long replyToMessageId = submission.replyToMessageId();
        revisions.lock();
        // Same original clock/transaction: binding+model -> run -> Scope -> actor/participant/human -> sorted refs -> grant.
        com.nexus.chat.model.MessageWriteAuthorization.Draft trustedAgentDraft = null;
        MessageWriteAuthorizationService.LockedAuthorization lockedAuthorization = null;
        if (agent) {
            trustedAgentDraft = messageDrafts.revalidate(submission.writeAuthorization(), submission);
            lockedAuthorization = writeAuthorizations.lockAndValidate(submission.writeAuthorization().authorizationId(),
                    trustedAgentDraft, clientMsgId);
        }
        // The invoker is always a real member; an AGENT never becomes a human sender or recipient exclusion.
        if (!chatMemberRepository.existsByChatIdAndUserId(chatId, invokingUserId)) {
            throw new BusinessException("error.chat.not.member");
        }

        com.nexus.chat.model.Chat destination = chatRepository.findById(chatId)
                .orElseThrow(() -> new BusinessException("error.chat.not.found"));
        if (destination.getType() == com.nexus.chat.model.Chat.ChatType.direct) {
            for (ChatMember member : chatMemberRepository.findByChatId(chatId)) {
                if (!invokingUserId.equals(member.getUserId())) interactionPolicy.requireAllowed(invokingUserId, member.getUserId());
            }
        }
        if (agent && lockedAuthorization.existingMessageId().isPresent()) {
            Message original = messageRepository.findById(lockedAuthorization.existingMessageId().orElseThrow())
                    .orElseThrow(() -> new BusinessException("error.message.agent.authorization.message.binding.invalid"));
            MessageDTO dto = mapToDTO(original, invokingUserId);
            publication.sent(dto, true); // Original id/typed ACK only: no new message, clock advance, unread or event.
            return dto;
        }
        if (messageType == null) messageType = Message.MessageType.text;
        if (content != null) {
            com.nexus.chat.config.MessageValidationInterceptor.validateTextContent(content);
            content = com.nexus.chat.config.MessageValidationInterceptor.sanitizeContent(content);
        }
        if (messageType == Message.MessageType.text || messageType == Message.MessageType.emoji) {
            // Markup-only drafts cannot bypass the non-empty text contract.
            if (content == null || content.isBlank()) throw new BusinessException("error.message.content.required");
        }
        String fingerprint = agent ? trustedAgentDraft.payloadHash()
                : requestFingerprint(chatId, content, messageType, fileUrl, replyToMessageId);
        if (agent && (!java.util.Objects.equals(content, trustedAgentDraft.content())
                || messageType != trustedAgentDraft.messageType()
                || messageRepository.existsByClientMessageId(trustedAgentDraft.messageNamespace(clientMsgId)))) {
            throw new BusinessException("error.message.agent.authorization.conflict");
        }
        if (!agent && clientMsgId != null && !clientMsgId.isBlank()) {
            if (clientMsgId.length() > 128) throw new BusinessException("error.message.duplicate");
            java.util.Optional<Message> existing = messageRepository.findRequest(senderId, clientMsgId);
            if (existing.isPresent()) {
                requireMatchingRequest(existing.get(), fingerprint);
                MessageDTO original = mapToDTO(existing.get(), senderId);
                publication.sent(original, true);
                return original;
            }
        }
        if (fileUrl != null) com.nexus.chat.config.MessageValidationInterceptor.validateUrl(fileUrl);
        fileUrl = fileAccessService.authorizeAttachment(fileUrl, invokingUserId);

        if (replyToMessageId != null) {
            Message replied = messageRepository.findById(replyToMessageId)
                    .orElseThrow(() -> new BusinessException("error.message.reply.not_found"));
            if (!chatId.equals(replied.getChatId())) {
                throw new BusinessException("error.message.reply.cross_chat");
            }
        }

        // Global transactional clock is held until commit, including max-sequence allocation.
        long sequenceNumber = messageRepository.maxSequence(chatId) + 1;

        // Create message
        Message message = new Message();
        message.setChatId(chatId);
        message.setSenderId(senderId);
        message.setContent(content);
        message.setMessageType(messageType);
        message.setFileUrl(fileUrl);
        message.setClientRequestId(clientMsgId == null || clientMsgId.isBlank() ? null : clientMsgId);
        message.setClientRequestFingerprint(message.getClientRequestId() == null ? null : fingerprint);
        // Fixed 36-byte namespace fits the historical global UNIQUE column unchanged.
        message.setClientMessageId(message.getClientRequestId() == null ? null
                : agent ? trustedAgentDraft.messageNamespace(clientMsgId)
                    : java.util.UUID.nameUUIDFromBytes((senderId + ":" + clientMsgId)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString());
        message.setRevision(revisions.advance());
        message.setContentRevision(1L);
        message.setSequenceNumber(sequenceNumber);
        message.setReplyToMessageId(replyToMessageId);

        Message savedMessage = messageRepository.save(message);
        if (m3Enabled() || factVersions != null) messageRepository.flush(); // JPA message is visible to the same JDBC resource before metadata/CAS/factVersions.
        persistAuthorMetadata(savedMessage, submission);
        if (agent && !savedMessage.getId().equals(writeAuthorizations.consume(lockedAuthorization, savedMessage.getId()))) {
            throw new BusinessException("error.message.agent.authorization.conflict");
        }
        if (factVersions != null) {
            factVersions.appended(chatId, savedMessage.getId());
        }

        // Create read/delivery only for real humans; every human is a recipient of an AGENT message.
        List<ChatMember> members = chatMemberRepository.findByChatId(chatId);
        for (ChatMember member : members) {
            if (!member.getUserId().equals(senderId)) {
                // Create read status
                MessageReadStatus readStatus = new MessageReadStatus();
                readStatus.setMessageId(savedMessage.getId());
                readStatus.setUserId(member.getUserId());
                readStatus.setIsRead(false);
                messageReadStatusRepository.save(readStatus);

                MessageDeliveryStatus deliveryStatus = new MessageDeliveryStatus();
                deliveryStatus.setMessageId(savedMessage.getId());
                deliveryStatus.setChatId(chatId);
                deliveryStatus.setUserId(member.getUserId());
                deliveryStatus.setState(MessageDeliveryStatus.DeliveryState.pending);
                messageDeliveryStatusRepository.save(deliveryStatus);
            }
        }

        // Batch increment: USER excludes its sender; AGENT includes every real human member (one query).
        if (agent) chatMemberRepository.incrementUnreadForAll(chatId);
        else chatMemberRepository.incrementUnreadForOthers(chatId, senderId);

        chatRepository.findById(chatId).ifPresent(chat -> {
            chat.setLastMessageAt(LocalDateTime.now());
            chatRepository.save(chat);
        });
        MessageDTO dto = mapToDTO(savedMessage, invokingUserId);
        publication.sent(dto, false);
        return dto;
    }

    private void requireMatchingRequest(Message existing, String incoming) {
        String expected = existing.getClientRequestFingerprint();
        if (expected == null) {
            // Old rows have no immutable fingerprint. Recover original text only from
            // actual edit evidence; never guess recalled content or silently overwrite.
            if (Boolean.TRUE.equals(existing.getIsRecalled())) {
                throw new BusinessException("error.message.request.conflict");
            }
            String originalContent = existing.getContent();
            if (Boolean.TRUE.equals(existing.getIsEdited())) {
                List<MessageEditHistory> edits = messageEditHistoryRepository
                        .findByMessageIdOrderByEditedAtAsc(existing.getId());
                if (edits.isEmpty()) throw new BusinessException("error.message.request.conflict");
                originalContent = edits.get(0).getPreviousContent();
            }
            if (originalContent != null) originalContent =
                    com.nexus.chat.config.MessageValidationInterceptor.sanitizeContent(originalContent);
            expected = requestFingerprint(existing.getChatId(), originalContent, existing.getMessageType(),
                    existing.getFileUrl(), existing.getReplyToMessageId());
        }
        if (!expected.equals(incoming)) throw new BusinessException("error.message.request.conflict");
    }

    private String requestFingerprint(Long chatId, String content, Message.MessageType type,
                                      String fileUrl, Long replyToMessageId) {
        StringBuilder encoded = new StringBuilder("request-v1;");
        for (Object field : new Object[]{chatId, content, type, fileUrl, replyToMessageId}) {
            if (field == null) encoded.append("-;");
            else { String value = field.toString(); encoded.append(value.length()).append(':').append(value).append(';'); }
        }
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(encoded.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Required request digest unavailable", impossible);
        }
    }

    public List<MessageDTO> getChatMessages(Long chatId, Long userId, int page, int size) {
        // Verify user is a member
        if (!chatMemberRepository.existsByChatIdAndUserId(chatId, userId)) {
            throw new BusinessException("error.chat.not.member");
        }

        if (page < 0 || page > 10000 || size < 1 || size > 200) throw new IllegalArgumentException("Invalid history page");
        Pageable pageable = PageRequest.of(page, size, Sort.by("id").descending());
        Page<Message> messages = messageRepository.findByChatId(chatId, pageable);
        List<MessageDTO> result = messages.stream().map(message -> mapToDTO(message, userId)).collect(Collectors.toList());
        java.util.Collections.reverse(result);
        return result;
    }

    public List<MessageDTO> searchMessages(Long chatId, Long userId, String query, int page, int size) {
        if (!chatMemberRepository.existsByChatIdAndUserId(chatId, userId)) {
            throw new BusinessException("error.chat.not.member");
        }
        if (page < 0 || page > 10000 || size < 1 || size > 200 || (query != null && query.length() > 1000))
            throw new IllegalArgumentException("Invalid search page");
        String normalized = query == null ? "" : query.trim();
        if (normalized.isBlank()) {
            return List.of();
        }
        Pageable pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        return messageRepository.searchInChat(chatId, normalized, pageable)
                .stream()
                .map(message -> mapToDTO(message, userId))
                .collect(Collectors.toList());
    }

    public MessageDTO getMessageForUser(Long messageId, Long userId) {
        Message message = messageRepository.findById(messageId)
                .orElseThrow(() -> new BusinessException("error.message.not_found"));
        if (!chatMemberRepository.existsByChatIdAndUserId(message.getChatId(), userId)) {
            throw new BusinessException("error.chat.not.member");
        }
        return mapToDTO(message, userId);
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public MessageDTO editMessage(Long messageId, Long userId, String content) {
        revisions.lock();
        Message message = messageRepository.findById(messageId)
                .orElseThrow(() -> new BusinessException("error.message.not_found"));
        if (userId == null || !userId.equals(message.getSenderId())) {
            throw new BusinessException("error.message.edit.forbidden");
        }
        // Editing is a current chat write, not a privilege retained after leaving.
        if (!chatMemberRepository.existsByChatIdAndUserId(message.getChatId(), userId)) {
            throw new BusinessException("error.chat.not.member");
        }
        if (Boolean.TRUE.equals(message.getIsRecalled())) {
            throw new BusinessException("error.message.recalled");
        }
        if (message.getMessageType() != Message.MessageType.text && message.getMessageType() != Message.MessageType.emoji) {
            throw new BusinessException("error.message.edit.unsupported_type");
        }
        if (!isWithinWindow(message.getCreatedAt(), EDIT_WINDOW_MINUTES)) {
            throw new BusinessException("error.message.edit.expired");
        }
        if (messageEditHistoryRepository.countByMessageId(message.getId()) >= MAX_EDIT_COUNT) {
            throw new BusinessException("error.message.edit.too_many");
        }
        if (content == null) {
            return mapToDTO(message, userId);
        }

        com.nexus.chat.config.MessageValidationInterceptor.validateTextContent(content);
        content = com.nexus.chat.config.MessageValidationInterceptor.sanitizeContent(content);
        if (content.equals(message.getContent())) {
            return mapToDTO(message, userId); // Canonical no-op: no history, body version, mutation or event.
        }
        MessageEditHistory history = new MessageEditHistory();
        history.setMessageId(message.getId());
        history.setChatId(message.getChatId());
        history.setEditorUserId(userId);
        history.setPreviousContent(message.getContent());
        history.setNewContent(content);
        messageEditHistoryRepository.save(history);

        message.setRevision(revisions.advance());
        message.setContentRevision(Math.addExact(message.getContentRevision() == null ? 1L : message.getContentRevision(), 1L));
        message.setContent(content);
        message.setIsEdited(true);
        message.setEditedAt(LocalDateTime.now());
        Message savedMessage = messageRepository.save(message);
        if (factVersions != null) {
            messageRepository.flush(); // Body and contentRevision precede JDBC invalidation in this same transaction.
            factVersions.mutated(savedMessage.getChatId(), savedMessage.getId(), false);
        }
        MessageDTO dto = mapToDTO(savedMessage, userId);
        publication.event(message.getChatId(), com.nexus.chat.dto.WebSocketMessage.MessageType.MESSAGE_EDITED, dto);
        return dto;
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public MessageDTO recallMessage(Long messageId, Long userId) {
        revisions.lock();
        Message message = messageRepository.findById(messageId)
                .orElseThrow(() -> new BusinessException("error.message.not_found"));
        if (userId == null || !userId.equals(message.getSenderId())) {
            throw new BusinessException("error.message.recall.forbidden");
        }
        if (!chatMemberRepository.existsByChatIdAndUserId(message.getChatId(), userId)) {
            throw new BusinessException("error.chat.not.member");
        }
        if (!isWithinWindow(message.getCreatedAt(), RECALL_WINDOW_MINUTES)) {
            throw new BusinessException("error.message.recall.expired");
        }
        if (Boolean.TRUE.equals(message.getIsRecalled())) {
            return mapToDTO(message, userId); // Already recalled: preserve the original body version and recall event.
        }
        message.setRevision(revisions.advance());
        message.setContentRevision(Math.addExact(message.getContentRevision() == null ? 1L : message.getContentRevision(), 1L));
        message.setContent("");
        message.setFileUrl(null);
        message.setIsRecalled(true);
        message.setRecalledAt(LocalDateTime.now());
        Message savedMessage = messageRepository.save(message);
        if (factVersions != null) {
            messageRepository.flush();
            factVersions.mutated(savedMessage.getChatId(), savedMessage.getId(), false);
        }
        MessageDTO dto = mapToDTO(savedMessage, userId);
        publication.event(message.getChatId(), com.nexus.chat.dto.WebSocketMessage.MessageType.MESSAGE_RECALLED, dto);
        return dto;
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public List<MessageReactionDTO> toggleReaction(Long messageId, Long userId, String emoji) {
        revisions.lock();
        Message message = messageRepository.findById(messageId)
                .orElseThrow(() -> new BusinessException("error.message.not_found"));
        if (!chatMemberRepository.existsByChatIdAndUserId(message.getChatId(), userId)) {
            throw new BusinessException("error.chat.not.member");
        }
        long revision = revisions.advance();
        message.setRevision(revision);
        String normalized = normalizeEmoji(emoji);
        messageReactionRepository.findByMessageIdAndUserIdAndEmoji(messageId, userId, normalized)
                .ifPresentOrElse(
                        messageReactionRepository::delete,
                        () -> {
                            MessageReaction reaction = new MessageReaction();
                            reaction.setMessageId(messageId);
                            reaction.setChatId(message.getChatId());
                            reaction.setUserId(userId);
                            reaction.setEmoji(normalized);
                            messageReactionRepository.save(reaction);
                        }
                );
        List<MessageReactionDTO> summary = reactionSummary(messageId, userId);
        publication.event(message.getChatId(), com.nexus.chat.dto.WebSocketMessage.MessageType.MESSAGE_REACTION_UPDATED,
            java.util.Map.of("messageId", messageId, "chatId", message.getChatId(), "reactions", summary,
                    "revision", revision));
        return summary;
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public boolean markMessageDelivered(Long messageId, Long userId) {
        revisions.lock();
        Message message = requireMemberMessage(messageId, userId);
        boolean changed = messageDeliveryStatusRepository.markDelivered(messageId, userId, LocalDateTime.now()) > 0;
        if (changed) {
            long revision = revisions.advance();
            message.setRevision(revision);
            publication.event(message.getChatId(), com.nexus.chat.dto.WebSocketMessage.MessageType.MESSAGE_DELIVERED,
                java.util.Map.of("messageId", messageId, "chatId", message.getChatId(), "userId", userId,
                        "revision", revision));
        }
        return changed;
    }

    public List<MessageEditHistoryDTO> getEditHistory(Long messageId, Long userId) {
        Message message = messageRepository.findById(messageId)
                .orElseThrow(() -> new BusinessException("error.message.not_found"));
        if (!chatMemberRepository.existsByChatIdAndUserId(message.getChatId(), userId)) {
            throw new BusinessException("error.chat.not.member");
        }
        return messageEditHistoryRepository.findByMessageIdOrderByEditedAtAsc(messageId)
                .stream()
                .map(item -> new MessageEditHistoryDTO(
                        item.getId(),
                        item.getMessageId(),
                        item.getEditorUserId(),
                        item.getPreviousContent(),
                        item.getNewContent(),
                        item.getEditedAt()))
                .collect(Collectors.toList());
    }

    public enum ReadMode { SINGLE_MESSAGE, THROUGH_MESSAGE, ALL_MESSAGES }
    public enum ReadProof { PROVEN, UNPROVABLE }
    public enum ReadIssue { MISSING_SEQUENCE, MISSING_READ_STATUS, INVALID_READ_STATUS, AMBIGUOUS_MESSAGE, UNREAD_COUNT_MISMATCH }
    public record ReadBoundary(Long messageId, long sequenceNumber) {}
    /** Watermark is a proven fully-read sequence prefix, not MAX(read), a summary cursor or a client claim. */
    public record ReadState(Long chatId, ActorRef reader, Long userId, ReadProof proof, Long readWatermark,
                            ReadBoundary readThrough, ReadBoundary latest, Long unreadCount, long knownUnreadCount,
                            long unknownMessageCount, Integer storedUnreadCount, long revision, List<ReadIssue> issues) {}
    public static final class UnprovenReadState extends org.springframework.web.server.ResponseStatusException {
        private final ReadState state;
        public UnprovenReadState(ReadState state) {
            super(org.springframework.http.HttpStatus.CONFLICT, "READ_STATE_UNPROVABLE: " + state.issues());
            this.state = state;
        }
        public ReadState state() { return state; }
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public ReadState getReadState(Long chatId, Long userId) {
        Long reader = com.nexus.chat.security.CurrentUser.require(userId);
        requireReadId(reader); requireReadId(chatId);
        revisions.lock();
        ChatMember member = lockReadMember(chatId, reader);
        return readState(chatId, reader, member, messageRepository.readFacts(chatId, reader));
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void markMessageAsRead(Long messageId, Long userId) {
        readMessageAsUser(messageId, com.nexus.chat.security.CurrentUser.require(userId), null);
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void markChatMessagesAsRead(Long chatId, Long userId) {
        markChatMessagesAsRead(chatId, userId, null); // Original HTTP explicit full-read signature.
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public ReadState markChatMessagesAsRead(Long chatId, Long userId, Long throughMessageId) {
        return readChatAsUser(chatId, com.nexus.chat.security.CurrentUser.require(userId), throughMessageId);
    }

    /** Transport adapter only. CONNECT's server-owned identity is not an HTTP ThreadLocal or a payload UID. */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void markMessagesAsReadFromStomp(Long chatId, Long messageId, java.security.Principal principal,
            org.springframework.messaging.simp.SimpMessageHeaderAccessor headers, Long claimedUserId) {
        Long reader = requireStompReadUser(principal, headers, claimedUserId);
        requireReadId(chatId);
        if (messageId == null) readChatAsUser(chatId, reader, null);
        else readMessageAsUser(messageId, reader, chatId);
    }

    private Long requireStompReadUser(java.security.Principal principal,
            org.springframework.messaging.simp.SimpMessageHeaderAccessor headers, Long claim) {
        if (principal == null || headers == null || principal != headers.getUser()) {
            throw new org.springframework.security.access.AccessDeniedException("Authenticated CONNECT principal required");
        }
        Long reader;
        try {
            String name = principal.getName();
            reader = Long.valueOf(name);
            if (reader < 1 || !reader.toString().equals(name)) throw new IllegalArgumentException("Noncanonical USER principal");
            java.util.Map<String, Object> attributes = headers.getSessionAttributes();
            String session = headers.getSessionId();
            if (attributes == null || session == null || session.isBlank()) throw new IllegalArgumentException("CONNECT binding required");
            synchronized (attributes) {
                // Every current authenticated CONNECT binds even LEGACY_USER. Missing binding is NOT a legacy authorization fallback.
                if (!(attributes.get(com.nexus.chat.model.MessageProtocol.SESSION_PROTOCOL) instanceof com.nexus.chat.model.MessageProtocol)) {
                    throw new IllegalArgumentException("CONNECT binding required");
                }
                com.nexus.chat.model.MessageProtocol.authenticated(attributes, principal, session);
            }
        } catch (RuntimeException invalid) {
            throw new org.springframework.security.access.AccessDeniedException("Invalid authenticated CONNECT reader binding", invalid);
        }
        if (claim != null && !reader.equals(claim)) throw new org.springframework.security.access.AccessDeniedException("Reader claim differs from CONNECT user");
        return reader;
    }

    private void readMessageAsUser(Long messageId, Long reader, Long expectedChat) {
        requireReadId(reader); requireReadId(messageId);
        revisions.lock();
        Message target = requireMemberMessage(messageId, reader);
        if (expectedChat != null && !expectedChat.equals(target.getChatId())) throw new IllegalArgumentException("Mismatched read chat");
        ChatMember member = lockReadMember(target.getChatId(), reader);
        if (reader.equals(target.getSenderId())) return; // Existing USER self-read is implicit; AGENT's NULL sender is never self.
        applyRead(target.getChatId(), reader, member, ReadMode.SINGLE_MESSAGE, messageId);
    }
    private ReadState readChatAsUser(Long chatId, Long reader, Long throughMessageId) {
        requireReadId(reader); requireReadId(chatId);
        if (throughMessageId != null) requireReadId(throughMessageId);
        revisions.lock();
        ChatMember member = lockReadMember(chatId, reader);
        return applyRead(chatId, reader, member, throughMessageId == null ? ReadMode.ALL_MESSAGES : ReadMode.THROUGH_MESSAGE, throughMessageId);
    }

    private void requireReadId(Long id) {
        if (id == null || id < 1) throw new IllegalArgumentException("Invalid read boundary ID");
    }
    private ChatMember lockReadMember(Long chat, Long user) {
        ChatMember member = chatMemberRepository.lockReadMember(chat, user)
                .orElseThrow(() -> new BusinessException("error.chat.not.member"));
        if (!chat.equals(member.getChatId()) || !user.equals(member.getUserId())) throw new BusinessException("error.chat.not.member");
        return member;
    }
    private static ReadBoundary boundary(MessageRepository.ReadFact fact) {
        return new ReadBoundary(fact.getMessageId(), fact.getSequenceNumber());
    }
    private static int readOrder(MessageRepository.ReadFact left, MessageRepository.ReadFact right) {
        int order = Long.compare(left.getSequenceNumber(), right.getSequenceNumber());
        return order != 0 ? order : Long.compare(left.getMessageId(), right.getMessageId());
    }
    private ReadState readState(Long chat, Long user, ChatMember member, List<MessageRepository.ReadFact> facts) {
        return projectReadState(chat, user, member, facts, revisions.current());
    }
    /** The existing read algorithm, shared without injecting this write-capable service or touching any row. */
    public static ReadState projectReadState(Long chat, Long user, ChatMember member,
            List<MessageRepository.ReadFact> facts, long revision) {
        java.util.EnumSet<ReadIssue> issues = java.util.EnumSet.noneOf(ReadIssue.class);
        Set<Long> ids = new java.util.HashSet<>();
        long unread = 0, unknown = 0;
        for (MessageRepository.ReadFact fact : facts) {
            if (fact.getMessageId() == null || fact.getMessageId() < 1 || !ids.add(fact.getMessageId())) issues.add(ReadIssue.AMBIGUOUS_MESSAGE);
            if (fact.getSequenceNumber() == null || fact.getSequenceNumber() < 1) issues.add(ReadIssue.MISSING_SEQUENCE);
            if (user.equals(fact.getSenderId())) continue; // Only the historical USER sender has implicit read evidence.
            if (fact.getReadStatusId() == null) { ++unknown; issues.add(ReadIssue.MISSING_READ_STATUS); }
            else if (fact.getReadStatusId() < 1 || fact.getIsRead() == null) { ++unknown; issues.add(ReadIssue.INVALID_READ_STATUS); }
            else if (Boolean.FALSE.equals(fact.getIsRead())) ++unread;
        }
        Long exactUnread = unknown == 0 && !issues.contains(ReadIssue.AMBIGUOUS_MESSAGE) ? unread : null;
        if (exactUnread != null && (member.getUnreadCount() == null || member.getUnreadCount().longValue() != exactUnread)) issues.add(ReadIssue.UNREAD_COUNT_MISMATCH);
        List<MessageRepository.ReadFact> ordered = issues.contains(ReadIssue.MISSING_SEQUENCE) || issues.contains(ReadIssue.AMBIGUOUS_MESSAGE)
                ? List.of() : facts.stream().sorted(MessageService::readOrder).toList();
        ReadBoundary latest = ordered.isEmpty() ? null : boundary(ordered.get(ordered.size() - 1));
        ReadBoundary through = null;
        if (issues.isEmpty()) {
            for (int first = 0; first < ordered.size();) {
                int end = first + 1;
                while (end < ordered.size() && ordered.get(end).getSequenceNumber().equals(ordered.get(first).getSequenceNumber())) ++end;
                List<MessageRepository.ReadFact> group = ordered.subList(first, end);
                if (group.stream().anyMatch(fact -> !user.equals(fact.getSenderId()) && !Boolean.TRUE.equals(fact.getIsRead()))) break;
                through = boundary(group.get(group.size() - 1)); // A partially-read equal-sequence group cannot advance the watermark.
                first = end;
            }
        }
        return new ReadState(chat, ActorRef.user(user), user, issues.isEmpty() ? ReadProof.PROVEN : ReadProof.UNPROVABLE,
                issues.isEmpty() ? through == null ? 0L : through.sequenceNumber() : null, through, latest,
                exactUnread, unread, unknown, member.getUnreadCount(), revision, List.copyOf(issues));
    }
    private ReadState applyRead(Long chat, Long user, ChatMember member, ReadMode mode, Long targetId) {
        List<MessageRepository.ReadFact> facts = messageRepository.readFacts(chat, user);
        // Boundary must be an actual row of THIS member chat, never a client sequence, future ID or another chat's row.
        MessageRepository.ReadFact target = targetId == null ? null : facts.stream().filter(fact -> targetId.equals(fact.getMessageId())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Read boundary is not in the current chat"));
        ReadState before = readState(chat, user, member, facts);
        if (before.issues().stream().anyMatch(issue -> issue != ReadIssue.UNREAD_COUNT_MISMATCH)) throw new UnprovenReadState(before);
        List<MessageRepository.ReadFact> selected = facts.stream().filter(fact -> !user.equals(fact.getSenderId()) && Boolean.FALSE.equals(fact.getIsRead()))
                .filter(fact -> mode == ReadMode.ALL_MESSAGES || mode == ReadMode.SINGLE_MESSAGE && targetId.equals(fact.getMessageId())
                        || mode == ReadMode.THROUGH_MESSAGE && readOrder(fact, target) <= 0).toList();
        if (selected.isEmpty()) {
            if (before.proof() != ReadProof.PROVEN) throw new UnprovenReadState(before);
            return before; // No status change: no revision, event, counter reset or decrement, including repeated full-read.
        }
        List<Long> changedIds = selected.stream().map(MessageRepository.ReadFact::getMessageId).toList();
        List<Message> changedRows = messageRepository.findAllById(changedIds);
        if (changedRows.size() != changedIds.size() || !changedRows.stream().map(Message::getId).collect(Collectors.toSet()).equals(Set.copyOf(changedIds))
                || changedRows.stream().anyMatch(row -> !chat.equals(row.getChatId()) || selected.stream().noneMatch(fact -> fact.getMessageId().equals(row.getId())
                    && fact.getSequenceNumber().equals(row.getSequenceNumber())))) throw new UnprovenReadState(before);
        MessageReadStatus single = mode == ReadMode.SINGLE_MESSAGE ? messageReadStatusRepository.findByMessageIdAndUserId(targetId, user)
                .orElseThrow(() -> new UnprovenReadState(before)) : null;
        if (single != null && (!targetId.equals(single.getMessageId()) || !user.equals(single.getUserId()) || !Boolean.FALSE.equals(single.getIsRead()))) throw new UnprovenReadState(before);
        long revision = revisions.advance();
        LocalDateTime readAt = LocalDateTime.now();
        if (single != null) {
            single.setIsRead(true); single.setReadAt(readAt); messageReadStatusRepository.save(single);
        } else if (messageReadStatusRepository.markSelectedAsRead(chat, user, changedIds, readAt) != changedIds.size()) throw new UnprovenReadState(before);
        for (Message row : changedRows) row.setRevision(revision);
        messageRepository.saveAll(changedRows); // Only actually changed read rows re-enter the existing revision/id delta.
        messageReadStatusRepository.flush();
        List<MessageRepository.ReadFact> persisted = messageRepository.readFacts(chat, user);
        if (persisted.stream().filter(fact -> changedIds.contains(fact.getMessageId()) && Boolean.TRUE.equals(fact.getIsRead())).count() != changedIds.size()) throw new UnprovenReadState(before);
        ReadState observed = readState(chat, user, member, persisted);
        if (observed.issues().stream().anyMatch(issue -> issue != ReadIssue.UNREAD_COUNT_MISMATCH) || observed.unreadCount() == null) throw new UnprovenReadState(observed);
        int remaining = Math.toIntExact(observed.unreadCount());
        if (!Integer.valueOf(remaining).equals(member.getUnreadCount())) { member.setUnreadCount(remaining); chatMemberRepository.save(member); }
        ReadState state = readState(chat, user, member, persisted);
        ReadBoundary accepted = target == null ? state.latest() : boundary(target);
        java.util.Map<String, Object> event = new java.util.LinkedHashMap<>();
        event.put("messageId", mode == ReadMode.ALL_MESSAGES ? "all" : targetId);
        event.put("chatId", chat); event.put("userId", user); event.put("reader", ActorRef.user(user));
        event.put("readMode", mode); event.put("boundary", accepted); event.put("state", state);
        event.put("unreadCount", state.unreadCount()); event.put("revision", revision);
        publication.event(chat, com.nexus.chat.dto.WebSocketMessage.MessageType.MESSAGE_READ, java.util.Collections.unmodifiableMap(event));
        return state;
    }

    public record BoundedDelta(long upperRevision, long nextRevision, long nextId,
                               boolean hasMore, List<MessageDTO> messages, List<Long> chatIds) {}

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public BoundedDelta getBoundedDelta(Long userId, long after, long afterId, Long upper, int limit) {
        long current = revisions.current();
        long watermark = upper == null ? current : upper;
        if (after < 0 || afterId < 0 || watermark < after || watermark > current || limit < 1 || limit > 200)
            throw new IllegalArgumentException("Invalid sync cursor");
        List<Long> chats = chatMemberRepository.findByUserId(userId).stream().map(ChatMember::getChatId).toList();
        List<Message> rows = chats.isEmpty() ? List.of() : messageRepository.boundedDelta(chats, after, afterId,
                watermark, org.springframework.data.domain.PageRequest.of(0, limit + 1));
        boolean more = rows.size() > limit;
        List<Message> page = rows.subList(0, Math.min(limit, rows.size()));
        Message last = page.isEmpty() ? null : page.get(page.size() - 1);
        return new BoundedDelta(watermark, more ? last.getRevision() : watermark,
                more ? last.getId() : 0, more, page.stream().map(m -> mapToDTO(m, userId)).toList(), chats);
    }

    public record HistoryWindow(List<MessageDTO> messages, boolean hasMore, Long nextBeforeId) {}

    @Transactional(readOnly = true)
    public HistoryWindow getHistoryWindow(Long chat, Long user, Long before, int size) {
        return getHistoryWindow(chat, user, before, size, null); // Original unbounded USER/history signature.
    }

    /** A current persisted revision/id cut, not point-in-time reconstruction; later edits/new rows use the original delta. */
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public HistoryWindow getHistoryWindow(Long chat, Long user, Long before, int size, Long upperRevision) {
        if (!chatMemberRepository.existsByChatIdAndUserId(chat, user)) throw new BusinessException("error.chat.not.member");
        if (size < 1 || size > 200 || (before != null && before <= 0)) throw new IllegalArgumentException("Invalid history window");
        if (upperRevision != null) {
            if (upperRevision < 0 || upperRevision > revisions.current()) throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "INVALID_HISTORY_UPPER_REVISION");
            if (messageRepository.unprovableHistoryRevisions(chat) != 0) throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.CONFLICT, "HISTORY_REVISION_UNPROVABLE");
        }
        List<Message> rows = upperRevision == null
                ? messageRepository.olderWindow(chat, before, org.springframework.data.domain.PageRequest.of(0, size + 1))
                : messageRepository.olderWindowAtRevision(chat, before, upperRevision, org.springframework.data.domain.PageRequest.of(0, size + 1));
        boolean more = rows.size() > size;
        List<Message> page = new java.util.ArrayList<>(rows.subList(0, Math.min(size, rows.size())));
        Long next = page.isEmpty() ? null : page.get(page.size() - 1).getId();
        java.util.Collections.reverse(page);
        return new HistoryWindow(page.stream().map(m -> mapToDTO(m, user)).toList(), more, next);
    }

    @Transactional(readOnly = true)
    public List<MessageDTO> getAround(Long chat, Long user, Long anchor, int size) {
        Message target = requireMemberMessage(anchor, user);
        if (!chat.equals(target.getChatId()) || size < 1 || size > 200) throw new IllegalArgumentException("Invalid anchor");
        List<Message> rows = new java.util.ArrayList<>();
        if (size > 1) rows.addAll(messageRepository.olderWindow(chat, anchor,
                org.springframework.data.domain.PageRequest.of(0, size / 2)));
        rows.addAll(messageRepository.newerWindow(chat, anchor,
                org.springframework.data.domain.PageRequest.of(0, size - size / 2)));
        rows.sort(java.util.Comparator.comparing(Message::getId));
        return rows.stream().map(m -> mapToDTO(m, user)).toList();
    }

    public record RevisionDelta(long revision, List<MessageDTO> messages) {}

    /** Snapshot cursor and DTOs together. Do not paginate by revision alone: one
     * transaction can update multiple messages at the same revision.
     */
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public RevisionDelta getRevisionDelta(Long userId, long after) {
        BoundedDelta delta = getBoundedDelta(userId, after, 0, null, 200);
        if (delta.hasMore()) throw new IllegalArgumentException("Use bounded revision pagination for more than 200 changes");
        return new RevisionDelta(delta.upperRevision(), delta.messages());
    }

    private Message requireMemberMessage(Long id, Long user) {
        Message message = messageRepository.findById(id).orElseThrow(() -> new BusinessException("error.message.not_found"));
        if (!chatMemberRepository.existsByChatIdAndUserId(message.getChatId(), user)) throw new BusinessException("error.chat.not.member");
        return message;
    }

    private String normalizeEmoji(String emoji) {
        String normalized = emoji == null ? "" : emoji.trim();
        if (normalized.isEmpty() || normalized.length() > 16) {
            throw new BusinessException("error.message.reaction.invalid");
        }
        return normalized;
    }

    private boolean isWithinWindow(LocalDateTime createdAt, int minutes) {
        if (createdAt == null) return false;
        return !createdAt.plusMinutes(minutes).isBefore(LocalDateTime.now());
    }

    private List<MessageReactionDTO> reactionSummary(Long messageId, Long viewerUserId) {
        List<MessageReaction> own = viewerUserId == null
                ? List.of()
                : messageReactionRepository.findByMessageId(messageId).stream()
                    .filter(r -> viewerUserId.equals(r.getUserId()))
                    .toList();
        Set<String> ownEmoji = own.stream().map(MessageReaction::getEmoji).collect(Collectors.toSet());
        return messageReactionRepository.countByEmoji(messageId)
                .stream()
                .map(row -> new MessageReactionDTO(row.getEmoji(), row.getCount(), ownEmoji.contains(row.getEmoji())))
                .collect(Collectors.toList());
    }

    private String safeContent(String content) {
        return content == null ? null : com.nexus.chat.config.MessageValidationInterceptor.sanitizeContent(content);
    }

    private boolean m3Enabled() {
        return participantSchema != null && participantSchema.enabled();
    }

    private void persistAuthorMetadata(Message message, MessageSubmission submission) {
        if (!m3Enabled()) return;
        if (authorMetadata == null) throw new IllegalStateException("M3 metadata repository unavailable while enabled");
        // This is immediate JDBC on the SAME message transaction, never an after-commit/second writer.
        authorMetadata.insert(new com.nexus.chat.model.MessageAuthorMetadata(message.getId(),
                submission.author(), submission.invokingUserId(), submission.source()));
    }

    private com.nexus.chat.model.MessageAuthorMetadata readAuthorMetadata(Message message) {
        if (!m3Enabled()) return null;
        if (authorMetadata == null) throw new IllegalStateException("M3 metadata repository unavailable while enabled");
        return authorMetadata.findByMessageId(message.getId()).orElse(null);
    }

    private ActorRef resolveAuthor(Message message, com.nexus.chat.model.MessageAuthorMetadata metadata) {
        if (metadata == null) return message.getSenderId() == null ? null : ActorRef.user(message.getSenderId());
        ActorRef author = metadata.author();
        if (author.type() == ActorRef.Type.USER && !author.isUser(message.getSenderId())) {
            throw new IllegalStateException("Stored USER author does not match messages.sender_id");
        }
        if (author.type() == ActorRef.Type.AGENT && message.getSenderId() != null) {
            throw new IllegalStateException("Stored AGENT author cannot be backed by a USER sender_id");
        }
        return author;
    }

    private AgentActor requireAgentActor(Long chatId, String agentId) {
        if (agentParticipants == null || participantSchema == null || !participantSchema.enabled()) {
            throw new IllegalStateException("M3 agent directory unavailable while enabled");
        }
        if (!agentParticipants.isParticipant(chatId, agentId)) {
            throw new IllegalStateException("Stored AGENT author is not a participant in its target chat");
        }
        return agentParticipants.findActor(agentId)
                .orElseThrow(() -> new IllegalStateException("Stored AGENT author is absent from the directory"));
    }

    private MessageDTO mapToDTO(Message message) {
        return mapToDTO(message, null);
    }

    public MessageDTO mapToDTO(Message message, Long viewerUserId) {
        User sender = message.getSenderId() == null ? null : userRepository.findById(message.getSenderId()).orElse(null);

        com.nexus.chat.model.MessageAuthorMetadata metadata = readAuthorMetadata(message);
        ActorRef author = resolveAuthor(message, metadata);
        AgentActor agent = author != null && author.type() == ActorRef.Type.AGENT
                ? requireAgentActor(message.getChatId(), author.id()) : null;

        MessageDTO dto = new MessageDTO();
        dto.setId(message.getId());
        dto.setChatId(message.getChatId());
        dto.setSenderId(message.getSenderId());
        dto.setAuthor(author);
        dto.setInvokingUserId(metadata == null ? message.getSenderId() : metadata.invokingUserId());
        dto.setSource(metadata == null ? null : metadata.source());
        dto.setContent(Boolean.TRUE.equals(message.getIsRecalled()) ? "" : safeContent(message.getContent()));
        dto.setMessageType(message.getMessageType());
        dto.setFileUrl(message.getFileUrl());
        dto.setCreatedAt(message.getCreatedAt());
        dto.setSequenceNumber(message.getSequenceNumber());
        dto.setClientMsgId(message.getClientRequestId() != null ? message.getClientRequestId() : message.getClientMessageId());
        dto.setRevision(message.getRevision());
        dto.setIsRead(viewerUserId != null && (viewerUserId.equals(message.getSenderId()) ||
            messageReadStatusRepository.findByMessageIdAndUserId(message.getId(), viewerUserId)
                .map(r -> Boolean.TRUE.equals(r.getIsRead())).orElse(false)));
        dto.setReplyToMessageId(message.getReplyToMessageId());
        dto.setIsEdited(Boolean.TRUE.equals(message.getIsEdited()));
        dto.setEditedAt(message.getEditedAt());
        int editHistoryCount = (int) messageEditHistoryRepository.countByMessageId(message.getId());
        dto.setEditCount(editHistoryCount);
        dto.setCanEdit(viewerUserId != null
                && viewerUserId.equals(message.getSenderId())
                && !Boolean.TRUE.equals(message.getIsRecalled())
                && (message.getMessageType() == Message.MessageType.text || message.getMessageType() == Message.MessageType.emoji)
                && isWithinWindow(message.getCreatedAt(), EDIT_WINDOW_MINUTES)
                && editHistoryCount < MAX_EDIT_COUNT);
        dto.setCanRecall(viewerUserId != null
                && viewerUserId.equals(message.getSenderId())
                && !Boolean.TRUE.equals(message.getIsRecalled())
                && isWithinWindow(message.getCreatedAt(), RECALL_WINDOW_MINUTES));
        dto.setIsRecalled(Boolean.TRUE.equals(message.getIsRecalled()));
        dto.setRecalledAt(message.getRecalledAt());
        dto.setReactions(reactionSummary(message.getId(), viewerUserId));
        dto.setDeliveredCount((int) messageDeliveryStatusRepository.findByMessageId(message.getId())
                .stream()
                .filter(s -> s.getState() == MessageDeliveryStatus.DeliveryState.delivered)
                .count());
        dto.setReadCount((int) messageReadStatusRepository.findByMessageId(message.getId())
                .stream()
                .filter(s -> Boolean.TRUE.equals(s.getIsRead()))
                .count());

        if (message.getReplyToMessageId() != null) {
            messageRepository.findById(message.getReplyToMessageId()).filter(reply -> message.getChatId().equals(reply.getChatId())).ifPresent(reply -> {
                MessageDTO replyDto = new MessageDTO();
                com.nexus.chat.model.MessageAuthorMetadata replyMetadata = readAuthorMetadata(reply);
                ActorRef replyAuthor = resolveAuthor(reply, replyMetadata);
                AgentActor replyAgent = replyAuthor != null && replyAuthor.type() == ActorRef.Type.AGENT
                        ? requireAgentActor(reply.getChatId(), replyAuthor.id()) : null;
                replyDto.setId(reply.getId());
                replyDto.setChatId(reply.getChatId());
                replyDto.setSenderId(reply.getSenderId());
                replyDto.setAuthor(replyAuthor);
                replyDto.setInvokingUserId(replyMetadata == null ? reply.getSenderId() : replyMetadata.invokingUserId());
                replyDto.setSource(replyMetadata == null ? null : replyMetadata.source());
                replyDto.setContent(Boolean.TRUE.equals(reply.getIsRecalled()) ? "" : safeContent(reply.getContent()));
                replyDto.setMessageType(reply.getMessageType());
                replyDto.setIsRecalled(Boolean.TRUE.equals(reply.getIsRecalled()));
                replyDto.setCreatedAt(reply.getCreatedAt());
                if (reply.getSenderId() != null) {
                    userRepository.findById(reply.getSenderId()).ifPresent(replySender -> {
                        replyDto.setSenderNickname(replySender.getNickname());
                        replyDto.setSenderAvatar(replySender.getAvatarUrl());
                    });
                }
                if (replyAgent != null) {
                    replyDto.setSenderNickname(replyAgent.displayName());
                    replyDto.setSenderAvatar(replyAgent.avatarUrl());
                }
                dto.setReplyToMessage(replyDto);
            });
        }

        if (sender != null) {
            dto.setSenderNickname(sender.getNickname());
            dto.setSenderAvatar(sender.getAvatarUrl());
        }
        if (agent != null) {
            dto.setSenderNickname(agent.displayName());
            dto.setSenderAvatar(agent.avatarUrl());
        }

        // 如果是文件消息，填充文件详情
        if ((message.getMessageType() == Message.MessageType.file ||
             message.getMessageType() == Message.MessageType.image) &&
            message.getFileUrl() != null) {

            // 尝试从 fileUrl 中提取 fileId
            String fileUrl = message.getFileUrl();
            String fileId = null;

            // fileUrl 格式可能是 /uploads/2024/01/01/uuid.ext 或 /api/files/download/uuid
            if (fileUrl.contains("/api/files/download/")) {
                fileId = fileUrl.substring(fileUrl.lastIndexOf("/") + 1);
            } else if (fileUrl.contains("/uploads/")) {
                // 从路径中提取文件名（不含扩展名）作为fileId
                String filename = fileUrl.substring(fileUrl.lastIndexOf("/") + 1);
                if (filename.contains(".")) {
                    fileId = filename.substring(0, filename.lastIndexOf("."));
                }
            }

            if (fileId != null) {
                fileUploadRepository.findByFileId(fileId).ifPresent(fileUpload -> {
                    dto.setFileId(fileUpload.getFileId());
                    dto.setFileName(fileUpload.getOriginalName());
                    dto.setFileSize(fileUpload.getFileSize());
                    dto.setMimeType(fileUpload.getMimeType());
                    dto.setDownloadUrl("/api/files/download/" + fileUpload.getFileId());
                    dto.setPreviewUrl("/api/files/preview/" + fileUpload.getFileId());
                });
            }
        }

        return dto;
    }

}
