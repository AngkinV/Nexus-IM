package com.nexus.chat.service;

import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.MessageEditHistoryDTO;
import com.nexus.chat.dto.MessageReactionDTO;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.ChatMember;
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

    /**
     * Send a message with sequence number and client message ID for deduplication.
     * Phase 3: Full reliability support.
     */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public MessageDTO sendMessage(Long chatId, Long senderId, String content, Message.MessageType messageType,
            String fileUrl, String clientMsgId) {
        return sendMessage(chatId, senderId, content, messageType, fileUrl, clientMsgId, null);
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public MessageDTO sendMessage(Long chatId, Long senderId, String content, Message.MessageType messageType,
            String fileUrl, String clientMsgId, Long replyToMessageId) {
        revisions.lock();
        // Verify sender is a member
        if (!chatMemberRepository.existsByChatIdAndUserId(chatId, senderId)) {
            throw new BusinessException("error.chat.not.member");
        }

        com.nexus.chat.model.Chat destination = chatRepository.findById(chatId)
                .orElseThrow(() -> new BusinessException("error.chat.not.found"));
        if (destination.getType() == com.nexus.chat.model.Chat.ChatType.direct) {
            for (ChatMember member : chatMemberRepository.findByChatId(chatId)) {
                if (!senderId.equals(member.getUserId())) interactionPolicy.requireAllowed(senderId, member.getUserId());
            }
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
        String fingerprint = requestFingerprint(chatId, content, messageType, fileUrl, replyToMessageId);
        if (clientMsgId != null && !clientMsgId.isBlank()) {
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
        fileUrl = fileAccessService.authorizeAttachment(fileUrl, senderId);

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
                : java.util.UUID.nameUUIDFromBytes((senderId + ":" + clientMsgId)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString());
        message.setRevision(revisions.advance());
        message.setSequenceNumber(sequenceNumber);
        message.setReplyToMessageId(replyToMessageId);

        Message savedMessage = messageRepository.save(message);

        // Create read status for all chat members except sender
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

        // Batch increment unread count for all members except sender (1 query)
        chatMemberRepository.incrementUnreadForOthers(chatId, senderId);

        chatRepository.findById(chatId).ifPresent(chat -> {
            chat.setLastMessageAt(LocalDateTime.now());
            chatRepository.save(chat);
        });
        MessageDTO dto = mapToDTO(savedMessage, senderId);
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
        if (!message.getSenderId().equals(userId)) {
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
        if (content == null || content.equals(message.getContent())) {
            return mapToDTO(message, userId);
        }

        com.nexus.chat.config.MessageValidationInterceptor.validateTextContent(content);
        content = com.nexus.chat.config.MessageValidationInterceptor.sanitizeContent(content);
        MessageEditHistory history = new MessageEditHistory();
        history.setMessageId(message.getId());
        history.setChatId(message.getChatId());
        history.setEditorUserId(userId);
        history.setPreviousContent(message.getContent());
        history.setNewContent(content);
        messageEditHistoryRepository.save(history);

        message.setRevision(revisions.advance());
        message.setContent(content);
        message.setIsEdited(true);
        message.setEditedAt(LocalDateTime.now());
        MessageDTO dto = mapToDTO(messageRepository.save(message), userId);
        publication.event(message.getChatId(), com.nexus.chat.dto.WebSocketMessage.MessageType.MESSAGE_EDITED, dto);
        return dto;
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public MessageDTO recallMessage(Long messageId, Long userId) {
        revisions.lock();
        Message message = messageRepository.findById(messageId)
                .orElseThrow(() -> new BusinessException("error.message.not_found"));
        if (!message.getSenderId().equals(userId)) {
            throw new BusinessException("error.message.recall.forbidden");
        }
        if (!chatMemberRepository.existsByChatIdAndUserId(message.getChatId(), userId)) {
            throw new BusinessException("error.chat.not.member");
        }
        if (!isWithinWindow(message.getCreatedAt(), RECALL_WINDOW_MINUTES)) {
            throw new BusinessException("error.message.recall.expired");
        }
        message.setRevision(revisions.advance());
        message.setContent("");
        message.setFileUrl(null);
        message.setIsRecalled(true);
        message.setRecalledAt(LocalDateTime.now());
        MessageDTO dto = mapToDTO(messageRepository.save(message), userId);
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
        message.setRevision(revisions.advance());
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
            java.util.Map.of("messageId", messageId, "chatId", message.getChatId(), "reactions", summary));
        return summary;
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public boolean markMessageDelivered(Long messageId, Long userId) {
        revisions.lock();
        Message message = requireMemberMessage(messageId, userId);
        boolean changed = messageDeliveryStatusRepository.markDelivered(messageId, userId, LocalDateTime.now()) > 0;
        if (changed) {
            message.setRevision(revisions.advance());
            publication.event(message.getChatId(), com.nexus.chat.dto.WebSocketMessage.MessageType.MESSAGE_DELIVERED,
                java.util.Map.of("messageId", messageId, "chatId", message.getChatId(), "userId", userId));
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

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void markMessageAsRead(Long messageId, Long userId) {
        revisions.lock();
        Message authorized = requireMemberMessage(messageId, userId);
        MessageReadStatus readStatus = messageReadStatusRepository
                .findByMessageIdAndUserId(messageId, userId)
                .orElseThrow(() -> new RuntimeException("Read status not found"));

        if (!readStatus.getIsRead()) {
            authorized.setRevision(revisions.advance());
            publication.event(authorized.getChatId(), com.nexus.chat.dto.WebSocketMessage.MessageType.MESSAGE_READ,
                java.util.Map.of("messageId", messageId, "chatId", authorized.getChatId(), "userId", userId));
            readStatus.setIsRead(true);
            readStatus.setReadAt(LocalDateTime.now());
            messageReadStatusRepository.save(readStatus);

            // Decrement unread count
            Message message = messageRepository.findById(messageId).orElse(null);
            if (message != null) {
                ChatMember member = chatMemberRepository
                        .findByChatIdAndUserId(message.getChatId(), userId)
                        .orElse(null);
                if (member != null && member.getUnreadCount() > 0) {
                    member.setUnreadCount(member.getUnreadCount() - 1);
                    chatMemberRepository.save(member);
                }
            }
        }
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void markChatMessagesAsRead(Long chatId, Long userId) {
        revisions.lock();
        if (!chatMemberRepository.existsByChatIdAndUserId(chatId, userId)) throw new BusinessException("error.chat.not.member");
        int changed = messageReadStatusRepository.bulkMarkAsRead(chatId, userId, LocalDateTime.now());
        chatMemberRepository.resetUnreadCount(chatId, userId);
        if (changed > 0) {
            long revision = revisions.advance();
            for (Message message : messageRepository.findByChatIdOrderByCreatedAtAsc(chatId)) {
                message.setRevision(revision);
            }
            publication.event(chatId, com.nexus.chat.dto.WebSocketMessage.MessageType.MESSAGE_READ,
                java.util.Map.of("chatId", chatId, "userId", userId, "messageId", "all"));
        }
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
        if (!chatMemberRepository.existsByChatIdAndUserId(chat, user)) throw new BusinessException("error.chat.not.member");
        if (size < 1 || size > 200 || (before != null && before <= 0)) throw new IllegalArgumentException("Invalid history window");
        List<Message> rows = messageRepository.olderWindow(chat, before, org.springframework.data.domain.PageRequest.of(0, size + 1));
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

    private MessageDTO mapToDTO(Message message) {
        return mapToDTO(message, null);
    }

    public MessageDTO mapToDTO(Message message, Long viewerUserId) {
        User sender = userRepository.findById(message.getSenderId()).orElse(null);

        MessageDTO dto = new MessageDTO();
        dto.setId(message.getId());
        dto.setChatId(message.getChatId());
        dto.setSenderId(message.getSenderId());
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
                replyDto.setId(reply.getId());
                replyDto.setChatId(reply.getChatId());
                replyDto.setSenderId(reply.getSenderId());
                replyDto.setContent(Boolean.TRUE.equals(reply.getIsRecalled()) ? "" : safeContent(reply.getContent()));
                replyDto.setMessageType(reply.getMessageType());
                replyDto.setIsRecalled(Boolean.TRUE.equals(reply.getIsRecalled()));
                replyDto.setCreatedAt(reply.getCreatedAt());
                userRepository.findById(reply.getSenderId()).ifPresent(replySender -> {
                    replyDto.setSenderNickname(replySender.getNickname());
                    replyDto.setSenderAvatar(replySender.getAvatarUrl());
                });
                dto.setReplyToMessage(replyDto);
            });
        }

        if (sender != null) {
            dto.setSenderNickname(sender.getNickname());
            dto.setSenderAvatar(sender.getAvatarUrl());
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
