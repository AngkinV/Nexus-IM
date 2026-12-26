package com.nexus.chat.service;

import com.nexus.chat.dto.ChatDTO;
import com.nexus.chat.dto.CreateGroupRequest;
import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.UserDTO;
import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.Chat;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.User;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.ChatRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ChatService {

    private final ChatRepository chatRepository;
    private final PresenceService presenceService;
    private final ChatMemberRepository chatMemberRepository;
    private final MessageRepository messageRepository;
    private final UserRepository userRepository;
    private final SimpMessagingTemplate messagingTemplate;
    private final FileAccessService fileAccessService;
    private final MessageAuthorPreviewResolver authorPreviewResolver;

    @org.springframework.beans.factory.annotation.Autowired
    private ContactInteractionPolicy interactionPolicy;

    @Transactional
    public ChatDTO createDirectChat(Long userId, Long contactId) {
        interactionPolicy.requireAllowed(userId, contactId);
        // Use the existing repository query instead of manual iteration
        Optional<Chat> existingChat = chatRepository.findDirectChatBetweenUsers(userId, contactId);
        if (existingChat.isPresent()) {
            return mapToDTO(existingChat.get(), userId);
        }

        // Create new direct chat
        Chat chat = new Chat();
        chat.setType(Chat.ChatType.direct);
        chat.setCreatedBy(userId);
        Chat savedChat = chatRepository.save(chat);

        // Add both users as members
        ChatMember member1 = new ChatMember();
        member1.setChatId(savedChat.getId());
        member1.setUserId(userId);
        member1.setIsAdmin(false);
        chatMemberRepository.save(member1);

        ChatMember member2 = new ChatMember();
        member2.setChatId(savedChat.getId());
        member2.setUserId(contactId);
        member2.setIsAdmin(false);
        chatMemberRepository.save(member2);

        ChatDTO chatDTO = mapToDTO(savedChat, userId);

        // Notify the contact about the new chat via WebSocket
        ChatDTO contactChatDTO = mapToDTO(savedChat, contactId);
        WebSocketMessage wsMessage = new WebSocketMessage(
                WebSocketMessage.MessageType.CHAT_CREATED,
                contactChatDTO);
        messagingTemplate.convertAndSendToUser(String.valueOf(contactId), "/queue/chats", wsMessage);

        return chatDTO;
    }

    @Transactional
    public ChatDTO createGroupChat(Long userId, CreateGroupRequest request) {
        List<Long> otherMemberIds = GroupCreationRules.validate(userId, request, userRepository);

        for (Long target : otherMemberIds) interactionPolicy.requireAllowed(userId, target);

        Chat savedChat = GroupCreationRules.persist(userId, request, otherMemberIds,
                chatRepository, chatMemberRepository, fileAccessService);

        ChatDTO chatDTO = mapToDTO(savedChat, userId);

        List<Long> recipients = new ArrayList<>(otherMemberIds);
        recipients.add(userId);
        Map<Long, ChatDTO> snapshots = new LinkedHashMap<>();
        Map<Long, ChatMember> savedMemberships = chatMemberRepository.findByChatId(savedChat.getId()).stream()
                .collect(Collectors.toMap(ChatMember::getUserId, Function.identity()));
        for (Long memberId : recipients) snapshots.put(memberId, mapToDTO(savedChat, memberId));
        GroupCreationRules.afterCommit(() -> snapshots.forEach((memberId, snapshot) -> {
            com.nexus.chat.dto.GroupDTO group = new com.nexus.chat.dto.GroupDTO();
            group.setId(snapshot.getId()); group.setName(snapshot.getName()); group.setDescription(snapshot.getDescription());
            group.setAvatar(snapshot.getAvatar()); group.setType(snapshot.getType()); group.setIsPrivate(snapshot.getIsPrivate());
            group.setCreatorId(userId); group.setMemberCount(snapshot.getMemberCount()); group.setCreatedAt(snapshot.getCreatedAt());
            group.setUnreadCount(snapshot.getUnreadCount());
            group.setMembers(snapshot.getMembers().stream().map(member -> new com.nexus.chat.dto.GroupMemberDTO(
                    member.getId(), member.getUsername(), member.getNickname(), member.getAvatarUrl(), member.getIsOnline(),
                    member.getId().equals(userId) ? "owner" : "member", member.getId().equals(userId),
                    savedMemberships.containsKey(member.getId()) ? savedMemberships.get(member.getId()).getJoinedAt() : null, member.getLastSeen())).toList());
            messagingTemplate.convertAndSend("/topic/user." + memberId + ".messages",
                    new WebSocketMessage(WebSocketMessage.MessageType.GROUP_CREATED, group));
        }));

        return chatDTO;
    }

    /**
     * Optimized: batch-loads the base chat-list data in 4 queries instead of ~120.
     * Last-message author/reply enrichment is also batch-bounded and never delegates
     * to the full per-message MessageService mapper.
     */
    public List<ChatDTO> getUserChats(Long userId) {
        // Query 1: Get all chats for the user
        List<Chat> chats = chatRepository.findByUserIdOrderByLastMessageAtDesc(userId);
        if (chats.isEmpty()) {
            return Collections.emptyList();
        }

        List<Long> chatIds = chats.stream().map(Chat::getId).collect(Collectors.toList());

        // Query 2: Batch load all members for all chats
        List<ChatMember> allMembers = chatMemberRepository.findByChatIdIn(chatIds);
        Map<Long, List<ChatMember>> membersByChatId = allMembers.stream()
                .collect(Collectors.groupingBy(ChatMember::getChatId));

        // Query 3: Batch load all user details for all members
        Set<Long> allUserIds = allMembers.stream()
                .map(ChatMember::getUserId)
                .collect(Collectors.toSet());
        List<User> allUsers = userRepository.findAllByIdIn(allUserIds);
        Map<Long, User> usersById = allUsers.stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));

        // Query 4: Batch load last messages for all chats
        List<Message> lastMessages = messageRepository.findLastMessagesByChatIds(chatIds);

        // Build unread count map from the members we already loaded
        Map<Long, Integer> unreadCountByChatId = new HashMap<>();
        for (ChatMember cm : allMembers) {
            if (cm.getUserId().equals(userId)) {
                unreadCountByChatId.put(cm.getChatId(), cm.getUnreadCount());
            }
        }

        Map<Long, MessageDTO> lastMessagePreviews = buildLastMessagePreviews(lastMessages, usersById);

        // Assemble DTOs in memory (no more queries)
        return chats.stream().map(chat -> {
            ChatDTO dto = new ChatDTO();
            dto.setId(chat.getId());
            dto.setType(chat.getType());
            dto.setName(chat.getName());
            dto.setDescription(chat.getDescription());
            dto.setAvatar(chat.getAvatarUrl());
            dto.setIsPrivate(chat.getIsPrivate());
            dto.setCreatedBy(chat.getCreatedBy());
            dto.setMemberCount(chat.getMemberCount());
            dto.setCreatedAt(chat.getCreatedAt());
            dto.setLastMessageAt(chat.getLastMessageAt());

            // Build member DTOs from cache
            List<ChatMember> chatMembers = membersByChatId.getOrDefault(chat.getId(), Collections.emptyList());
            List<UserDTO> memberDTOs = chatMembers.stream()
                    .map(cm -> {
                        User user = usersById.get(cm.getUserId());
                        if (user != null) {
                            return new UserDTO(
                                    user.getId(),
                                    user.getUsername(),
                                    user.getNickname(),
                                    user.getAvatarUrl(),
                                    presenceService.getVisibleStatus(user.getId()),
                                    presenceService.getVisibleLastSeen(user.getId()));
                        }
                        return null;
                    })
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());
            dto.setMembers(memberDTOs);

            // For direct chat, set name as the other user's nickname
            if (chat.getType() == Chat.ChatType.direct && dto.getName() == null) {
                memberDTOs.stream()
                        .filter(u -> !u.getId().equals(userId))
                        .findFirst()
                        .ifPresent(user -> dto.setName(user.getNickname()));
            }

            MessageDTO lastMessagePreview = lastMessagePreviews.get(chat.getId());
            if (lastMessagePreview != null) dto.setLastMessage(lastMessagePreview);

            // Set unread count from cache
            dto.setUnreadCount(unreadCountByChatId.getOrDefault(chat.getId(), 0));

            return dto;
        }).collect(Collectors.toList());
    }

    public ChatDTO getChatById(Long chatId, Long userId) {
        Chat chat = chatRepository.findById(chatId)
                .orElseThrow(() -> new BusinessException("error.chat.not.found"));

        // Verify user is a member
        if (!chatMemberRepository.existsByChatIdAndUserId(chatId, userId)) {
            throw new BusinessException("error.chat.not.member");
        }

        return mapToDTO(chat, userId);
    }

    /**
     * Single-chat DTO mapping (used for individual chat lookups, not list).
     * For list operations, use getUserChats() which does batch loading.
     */
    private ChatDTO mapToDTO(Chat chat, Long currentUserId) {
        ChatDTO dto = new ChatDTO();
        dto.setId(chat.getId());
        dto.setType(chat.getType());
        dto.setName(chat.getName());
        dto.setDescription(chat.getDescription());
        dto.setAvatar(chat.getAvatarUrl());
        dto.setIsPrivate(chat.getIsPrivate());
        dto.setCreatedBy(chat.getCreatedBy());
        dto.setMemberCount(chat.getMemberCount());
        dto.setCreatedAt(chat.getCreatedAt());
        dto.setLastMessageAt(chat.getLastMessageAt());

        // Get chat members
        List<ChatMember> members = chatMemberRepository.findByChatId(chat.getId());
        Set<Long> memberUserIds = members.stream().map(ChatMember::getUserId).collect(Collectors.toSet());
        List<User> users = userRepository.findAllByIdIn(memberUserIds);
        Map<Long, User> usersById = users.stream().collect(Collectors.toMap(User::getId, Function.identity()));

        List<UserDTO> memberDTOs = members.stream()
                .map(member -> {
                    User user = usersById.get(member.getUserId());
                    if (user != null) {
                        return new UserDTO(
                                user.getId(),
                                user.getUsername(),
                                user.getNickname(),
                                user.getAvatarUrl(),
                                presenceService.getVisibleStatus(user.getId()),
                                presenceService.getVisibleLastSeen(user.getId()));
                    }
                    return null;
                })
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        dto.setMembers(memberDTOs);

        // For direct chat, set name as the other user's nickname
        if (chat.getType() == Chat.ChatType.direct && dto.getName() == null) {
            memberDTOs.stream()
                    .filter(u -> !u.getId().equals(currentUserId))
                    .findFirst()
                    .ifPresent(user -> dto.setName(user.getNickname()));
        }

        // Resolve the recent snapshot (and its optional reply snapshot) in one bounded batch.
        List<Message> lastMessageRows = messageRepository.findFirstByChatIdOrderByCreatedAtDesc(chat.getId())
                .map(List::of).orElseGet(List::of);
        Map<Long, MessageDTO> lastMessagePreviews = buildLastMessagePreviews(lastMessageRows, usersById);
        MessageDTO lastMessagePreview = lastMessageRows.isEmpty() ? null
                : lastMessagePreviews.get(chat.getId());
        if (lastMessagePreview != null) dto.setLastMessage(lastMessagePreview);

        // Get unread count for current user
        members.stream()
                .filter(m -> m.getUserId().equals(currentUserId))
                .findFirst()
                .ifPresent(member -> dto.setUnreadCount(member.getUnreadCount()));

        return dto;
    }

    private Map<Long, MessageDTO> buildLastMessagePreviews(Collection<Message> lastMessages,
                                                            Map<Long, User> knownUsers) {
        List<Message> recent = lastMessages == null ? List.of() : lastMessages.stream()
                .filter(Objects::nonNull)
                .filter(message -> message.getId() != null)
                .toList();
        if (recent.isEmpty()) return Map.of();

        Set<Long> replyIds = recent.stream()
                .map(Message::getReplyToMessageId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, Set<Long>> replyChatsById = recent.stream()
                .filter(message -> message.getReplyToMessageId() != null)
                .collect(Collectors.groupingBy(Message::getReplyToMessageId,
                        Collectors.mapping(Message::getChatId, Collectors.toSet())));
        Map<Long, Message> repliesById = replyIds.isEmpty() ? Map.of() : messageRepository.findAllById(replyIds).stream()
                .filter(Objects::nonNull)
                .filter(reply -> replyChatsById.getOrDefault(reply.getId(), Set.of()).contains(reply.getChatId()))
                .collect(Collectors.toMap(Message::getId, Function.identity(), (left, right) -> left, LinkedHashMap::new));

        Map<Long, Message> rowsById = new LinkedHashMap<>();
        recent.forEach(message -> rowsById.put(message.getId(), message));
        repliesById.forEach(rowsById::putIfAbsent);
        List<Message> rows = new ArrayList<>(rowsById.values());

        Map<Long, User> usersById = new HashMap<>();
        if (knownUsers != null) usersById.putAll(knownUsers);
        Set<Long> missingSenderIds = rows.stream()
                .map(Message::getSenderId)
                .filter(Objects::nonNull)
                .filter(senderId -> !usersById.containsKey(senderId))
                .collect(Collectors.toSet());
        if (!missingSenderIds.isEmpty()) {
            userRepository.findAllByIdIn(missingSenderIds)
                    .forEach(user -> usersById.put(user.getId(), user));
        }

        Map<Long, MessageAuthorPreviewResolver.AuthorPreview> authors = authorPreviewResolver.resolve(rows);
        Map<Long, MessageDTO> result = new LinkedHashMap<>();
        for (Message message : recent) {
            MessageDTO preview = mapLastMessagePreview(message, authors.get(message.getId()), usersById, true);
            Message reply = message.getReplyToMessageId() == null ? null
                    : repliesById.get(message.getReplyToMessageId());
            if (reply != null && message.getChatId().equals(reply.getChatId())) {
                preview.setReplyToMessage(mapLastMessagePreview(reply, authors.get(reply.getId()), usersById, false));
            }
            result.put(message.getChatId(), preview);
        }
        return result;
    }

    private MessageDTO mapLastMessagePreview(Message message,
                                              MessageAuthorPreviewResolver.AuthorPreview resolved,
                                              Map<Long, User> usersById,
                                              boolean includeReplyToMessageId) {
        MessageDTO dto = new MessageDTO();
        dto.setId(message.getId());
        dto.setChatId(message.getChatId());
        dto.setSenderId(message.getSenderId());
        dto.setAuthor(resolved == null ? null : resolved.author());
        dto.setInvokingUserId(resolved == null ? null : resolved.invokingUserId());
        dto.setSource(resolved == null ? null : resolved.source());
        dto.setContent(Boolean.TRUE.equals(message.getIsRecalled()) ? ""
                : com.nexus.chat.config.MessageValidationInterceptor.sanitizeContent(message.getContent()));
        dto.setMessageType(message.getMessageType());
        dto.setFileUrl(message.getFileUrl());
        dto.setCreatedAt(message.getCreatedAt());
        dto.setIsRecalled(Boolean.TRUE.equals(message.getIsRecalled()));
        dto.setRecalledAt(message.getRecalledAt());
        dto.setIsEdited(Boolean.TRUE.equals(message.getIsEdited()));
        dto.setEditedAt(message.getEditedAt());
        if (includeReplyToMessageId) dto.setReplyToMessageId(message.getReplyToMessageId());
        dto.setRevision(message.getRevision());
        dto.setSequenceNumber(message.getSequenceNumber());
        dto.setClientMsgId(message.getClientRequestId() != null
                ? message.getClientRequestId() : message.getClientMessageId());

        User sender = message.getSenderId() == null ? null : usersById.get(message.getSenderId());
        if (resolved != null && resolved.agent() != null) {
            dto.setSenderNickname(resolved.agent().displayName());
            dto.setSenderAvatar(resolved.agent().avatarUrl());
        } else if (sender != null) {
            dto.setSenderNickname(sender.getNickname());
            dto.setSenderAvatar(sender.getAvatarUrl());
        }
        return dto;
    }

}
