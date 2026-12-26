package com.nexus.chat.controller;

import com.nexus.chat.dto.*;
import com.nexus.chat.service.PresenceService;
import com.nexus.chat.model.Chat;
import com.nexus.chat.model.Contact;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageProtocol;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.ChatRepository;
import com.nexus.chat.repository.ContactRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.repository.UserRepository;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Delta synchronization endpoint.
 * Returns only data that changed since the client's last sync timestamp.
 */
@Slf4j
@RestController
@RequestMapping("/api/sync")
@RequiredArgsConstructor
public class SyncController {

    private final ChatRepository chatRepository;
    private final ChatMemberRepository chatMemberRepository;
    private final MessageRepository messageRepository;
    private final ContactRepository contactRepository;
    private final UserRepository userRepository;
    private final PresenceService presenceService;
    private final com.nexus.chat.service.ContactService contactService;
    private final com.nexus.chat.service.MessageService messageService;
    private final com.nexus.chat.service.ChatService chatService;

    /**
     * GET /api/sync/delta?since={ISO timestamp}&types=messages,chats,contacts
     *
     * Returns delta data since the given timestamp for the authenticated user.
     */
    @GetMapping("/delta")
    public ResponseEntity<SyncResponseDTO> getDelta(
            @RequestParam(required = false) String since,
            @RequestParam(defaultValue = "messages,chats,contacts") String types,
            @RequestParam(defaultValue = "0") long afterRevision,
            @RequestParam(defaultValue = "0") long afterId,
            @RequestParam(required = false) Long upperRevision,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "") String knownChatIds) {
        Long userId = getAuthenticatedUserId();
        if (userId == null) return ResponseEntity.status(401).build();
        try {
            return MessageProtocol.readHttp(() -> {
            if (since != null && !since.isBlank()) LocalDateTime.parse(since.replace("Z", "").replace("+00:00", ""));
            Set<Long> known = new HashSet<>();
            if (!knownChatIds.isBlank()) for (String id : knownChatIds.split(",")) known.add(Long.parseLong(id.trim()));
            var delta = messageService.getBoundedDelta(userId, afterRevision, afterId, upperRevision, limit);
            Set<String> requested = new HashSet<>(Arrays.asList(types.split(",")));
            SyncResponseDTO response = new SyncResponseDTO();
            response.setMessages(delta.messages()); // cursor always describes this exact message page
            List<ChatDTO> chatSnapshots = requested.contains("chats") ? chatService.getUserChats(userId) : List.of();
            for (ChatDTO chat : chatSnapshots) {
                if (chat.getLastMessage() != null) {
                    chat.setLastMessage(messageService.getMessageForUser(chat.getLastMessage().getId(), userId));
                }
            }
            response.setChats(chatSnapshots);
            response.setContacts(requested.contains("contacts") ? contactService.getContactsDetailed(userId) : List.of());
            response.setUpperRevision(delta.upperRevision());
            response.setNextRevision(delta.nextRevision());
            response.setNextId(delta.nextId());
            response.setHasMore(delta.hasMore());
            response.setRevision(delta.hasMore() ? null : delta.upperRevision());
            response.setCursorReliable(since == null || since.isBlank());
            response.setAuthoritativeChatIds(delta.chatIds());
            response.setBootstrapChatIds(delta.chatIds().stream().filter(id -> !known.contains(id)).toList());
            response.setRemovedChatIds(known.stream().filter(id -> !delta.chatIds().contains(id)).sorted().toList());
            return response;
            });
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
    }

    // Source-compatible entry for older callers; timestamp remains explicitly unreliable.
    public ResponseEntity<SyncResponseDTO> getDelta(String since, String types) {
        return getDelta(since, types, 0, 0, null, 100, "");
    }

    private Long getAuthenticatedUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() != null) {
            try {
                return Long.parseLong(auth.getPrincipal().toString());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private MessageDTO toMessageDTO(Message msg) {
        MessageDTO dto = new MessageDTO();
        dto.setId(msg.getId());
        dto.setChatId(msg.getChatId());
        dto.setSenderId(msg.getSenderId());
        dto.setContent(msg.getContent());
        dto.setMessageType(msg.getMessageType());
        dto.setFileUrl(msg.getFileUrl());
        dto.setCreatedAt(msg.getCreatedAt());
        dto.setSequenceNumber(msg.getSequenceNumber());
        dto.setClientMsgId(msg.getClientMessageId());
        return dto;
    }

    /**
     * Convert Chat entity to ChatDTO for delta sync.
     * Includes basic chat info, members, last message, and unread count.
     */
    private ChatDTO toChatDTO(Chat chat, Long currentUserId) {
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

        // Load members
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

        // Load last message
        messageRepository.findFirstByChatIdOrderByCreatedAtDesc(chat.getId())
                .ifPresent(lastMsg -> {
                    User sender = usersById.get(lastMsg.getSenderId());
                    if (sender == null) {
                        sender = userRepository.findById(lastMsg.getSenderId()).orElse(null);
                    }
                    if (sender != null) {
                        MessageDTO msgDTO = new MessageDTO();
                        msgDTO.setId(lastMsg.getId());
                        msgDTO.setChatId(lastMsg.getChatId());
                        msgDTO.setSenderId(lastMsg.getSenderId());
                        msgDTO.setSenderNickname(sender.getNickname());
                        msgDTO.setSenderAvatar(sender.getAvatarUrl());
                        msgDTO.setContent(lastMsg.getContent());
                        msgDTO.setMessageType(lastMsg.getMessageType());
                        msgDTO.setFileUrl(lastMsg.getFileUrl());
                        msgDTO.setCreatedAt(lastMsg.getCreatedAt());
                        msgDTO.setSequenceNumber(lastMsg.getSequenceNumber());
                        dto.setLastMessage(msgDTO);
                    }
                });

        // Set unread count for current user
        members.stream()
                .filter(m -> m.getUserId().equals(currentUserId))
                .findFirst()
                .ifPresent(member -> dto.setUnreadCount(member.getUnreadCount()));

        return dto;
    }
}
