package com.nexus.chat.service;

import com.nexus.chat.dto.BlockedUserDTO;
import com.nexus.chat.dto.ContactDTO;
import com.nexus.chat.dto.ContactRequestDTO;
import com.nexus.chat.dto.UserDTO;
import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.BlockedUser;
import com.nexus.chat.model.Contact;
import com.nexus.chat.model.ContactRequest;
import com.nexus.chat.model.ContactRequest.RequestStatus;
import com.nexus.chat.model.User;
import com.nexus.chat.model.UserPrivacySettings;
import com.nexus.chat.model.UserPrivacySettings.FriendRequestMode;
import com.nexus.chat.repository.BlockedUserRepository;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.ChatRepository;
import com.nexus.chat.repository.ContactRepository;
import com.nexus.chat.repository.ContactRequestRepository;
import com.nexus.chat.repository.UserPrivacySettingsRepository;
import com.nexus.chat.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ContactService {

    private final ContactRepository contactRepository;
    private final PresenceService presenceService;
    private final ContactRequestRepository contactRequestRepository;
    private final BlockedUserRepository blockedUserRepository;
    private final UserRepository userRepository;
    private final UserPrivacySettingsRepository privacySettingsRepository;
    private final ChatRepository chatRepository;
    private final ChatMemberRepository chatMemberRepository;
    private final SimpMessagingTemplate messagingTemplate;

    /**
     * Add a contact - 根据目标用户的隐私设置决定是直接添加还是发送申请
     * @return ContactDTO if direct add, null if request sent
     */
    @Transactional
    public Object addContact(Long userId, Long contactUserId, String message) {
        new ContactInteractionPolicy(blockedUserRepository).requireAllowed(userId, contactUserId);
        // Can't add yourself
        if (userId.equals(contactUserId)) {
            throw new BusinessException("error.contact.self.add");
        }

        // Check if contact already exists
        if (contactRepository.existsByUserIdAndContactUserId(userId, contactUserId)) {
            throw new BusinessException("error.contact.exists");
        }

        // Check if contact user exists
        User contactUser = userRepository.findById(contactUserId)
                .orElseThrow(() -> new BusinessException("error.user.not.found"));

        // Get target user's privacy settings
        UserPrivacySettings privacy = privacySettingsRepository.findByUserId(contactUserId)
                .orElse(null);

        // Default to VERIFICATION mode (require approval)
        FriendRequestMode mode = (privacy != null && privacy.getFriendRequestMode() != null)
                ? privacy.getFriendRequestMode()
                : FriendRequestMode.VERIFY;

        if (mode == FriendRequestMode.DIRECT) {
            // 直接添加模式
            return directAddContact(userId, contactUserId, contactUser);
        } else {
            // 验证模式 - 发送好友申请
            return sendContactRequest(userId, contactUserId, message);
        }
    }

    /**
     * Add a contact (without message - for backwards compatibility)
     */
    @Transactional
    public Object addContact(Long userId, Long contactUserId) {
        return addContact(userId, contactUserId, null);
    }

    /**
     * 直接添加联系人
     */
    private ContactDTO directAddContact(Long userId, Long contactUserId, User contactUser) {
        Contact contact = new Contact();
        contact.setUserId(userId);
        contact.setContactUserId(contactUserId);
        Contact savedContact = contactRepository.save(contact);

        // Build contact DTO
        ContactDTO contactDTO = mapToContactDTO(savedContact, contactUser);

        // Notify user via WebSocket
        WebSocketMessage wsMessage = new WebSocketMessage(
                WebSocketMessage.MessageType.CONTACT_ADDED,
                contactDTO);
        messagingTemplate.convertAndSend("/topic/user." + userId + ".contacts", wsMessage);

        return contactDTO;
    }

    /**
     * 发送好友申请
     */
    @Transactional
    public ContactRequestDTO sendContactRequest(Long fromUserId, Long toUserId, String message) {
        new ContactInteractionPolicy(blockedUserRepository).requireAllowed(fromUserId, toUserId);
        // Check if request already exists
        if (contactRequestRepository.existsByFromUserIdAndToUserIdAndStatus(
                fromUserId, toUserId, RequestStatus.PENDING)) {
            throw new BusinessException("error.friend.request.already.sent");
        }

        // Check if already contacts
        if (contactRepository.existsByUserIdAndContactUserId(fromUserId, toUserId)) {
            throw new BusinessException("error.friend.request.already.contact");
        }

        User fromUser = userRepository.findById(fromUserId)
                .orElseThrow(() -> new BusinessException("error.user.not.found"));
        User toUser = userRepository.findById(toUserId)
                .orElseThrow(() -> new BusinessException("error.friend.request.target.not.found"));

        // Create the request
        ContactRequest request = new ContactRequest();
        request.setFromUserId(fromUserId);
        request.setToUserId(toUserId);
        request.setMessage(message);
        request.setStatus(RequestStatus.PENDING);

        ContactRequest saved = contactRequestRepository.save(request);

        // Build DTO
        ContactRequestDTO dto = mapToContactRequestDTO(saved, fromUser, toUser);

        // Notify target user via WebSocket
        WebSocketMessage wsMessage = new WebSocketMessage(
                WebSocketMessage.MessageType.CONTACT_REQUEST,
                dto);
        messagingTemplate.convertAndSend("/topic/user." + toUserId + ".contacts", wsMessage);

        return dto;
    }

    /**
     * 接受好友申请
     */
    @Transactional
    public ContactDTO acceptContactRequest(Long requestId, Long userId) {
        ContactRequest request = contactRequestRepository.findById(requestId)
                .orElseThrow(() -> new BusinessException("error.friend.request.not.found"));

        if (!request.getToUserId().equals(userId)) {
            throw new BusinessException("error.friend.request.not.authorized.accept");
        }

        if (request.getStatus() != RequestStatus.PENDING) {
            throw new BusinessException("error.friend.request.already.processed");
        }

        new ContactInteractionPolicy(blockedUserRepository).requireAllowed(userId, request.getFromUserId());
        // Update request status
        request.setStatus(RequestStatus.ACCEPTED);
        contactRequestRepository.save(request);

        // Add contact for both users (双向添加)
        User fromUser = userRepository.findById(request.getFromUserId())
                .orElseThrow(() -> new BusinessException("error.user.not.found"));
        User toUser = userRepository.findById(request.getToUserId())
                .orElseThrow(() -> new BusinessException("error.user.not.found"));

        // Add to userId's contact list
        Contact contact1 = new Contact();
        contact1.setUserId(request.getToUserId());
        contact1.setContactUserId(request.getFromUserId());
        contactRepository.save(contact1);

        // Add to fromUserId's contact list
        Contact contact2 = new Contact();
        contact2.setUserId(request.getFromUserId());
        contact2.setContactUserId(request.getToUserId());
        contactRepository.save(contact2);

        // Build DTOs for WebSocket notifications
        Map<Long, UserPrivacySettings> privacyByUserId = privacySettingsRepository
                .findByUserIdIn(List.of(fromUser.getId(), toUser.getId())).stream()
                .collect(Collectors.toMap(UserPrivacySettings::getUserId, p -> p));
        Map<Long, PresenceService.VisiblePresence> visible = presenceService
                .getVisiblePresence(List.of(fromUser.getId(), toUser.getId()));
        ContactDTO contactDTOForTo = mapToContactDTOWithPrivacy(contact1, fromUser,
                privacyByUserId.get(fromUser.getId()), visible.get(fromUser.getId()));
        ContactDTO contactDTOForFrom = mapToContactDTOWithPrivacy(contact2, toUser,
                privacyByUserId.get(toUser.getId()), visible.get(toUser.getId()));

        // Notify both users
        WebSocketMessage wsMessageTo = new WebSocketMessage(
                WebSocketMessage.MessageType.CONTACT_ADDED,
                contactDTOForTo);
        messagingTemplate.convertAndSend("/topic/user." + request.getToUserId() + ".contacts", wsMessageTo);

        WebSocketMessage wsMessageFrom = new WebSocketMessage(
                WebSocketMessage.MessageType.CONTACT_REQUEST_ACCEPTED,
                contactDTOForFrom);
        messagingTemplate.convertAndSend("/topic/user." + request.getFromUserId() + ".contacts", wsMessageFrom);

        return contactDTOForTo;
    }

    /**
     * 拒绝好友申请
     */
    @Transactional
    public void rejectContactRequest(Long requestId, Long userId) {
        ContactRequest request = contactRequestRepository.findById(requestId)
                .orElseThrow(() -> new BusinessException("error.friend.request.not.found"));

        if (!request.getToUserId().equals(userId)) {
            throw new BusinessException("error.friend.request.not.authorized.reject");
        }

        if (request.getStatus() != RequestStatus.PENDING) {
            throw new BusinessException("error.friend.request.already.processed");
        }

        // Update request status
        request.setStatus(RequestStatus.REJECTED);
        contactRequestRepository.save(request);

        // Notify the requester
        WebSocketMessage wsMessage = new WebSocketMessage(
                WebSocketMessage.MessageType.CONTACT_REQUEST_REJECTED,
                Map.of("requestId", requestId, "toUserId", userId));
        messagingTemplate.convertAndSend("/topic/user." + request.getFromUserId() + ".contacts", wsMessage);
    }

    /**
     * 获取用户收到的待处理好友申请
     */
    public List<ContactRequestDTO> getPendingRequests(Long userId) {
        List<ContactRequest> requests = contactRequestRepository
                .findByToUserIdAndStatusOrderByCreatedAtDesc(userId, RequestStatus.PENDING);

        return requests.stream()
                .map(request -> {
                    User fromUser = userRepository.findById(request.getFromUserId()).orElse(null);
                    User toUser = userRepository.findById(request.getToUserId()).orElse(null);
                    return mapToContactRequestDTO(request, fromUser, toUser);
                })
                .filter(dto -> dto != null)
                .collect(Collectors.toList());
    }

    /**
     * 获取用户发出的所有好友申请（包括所有状态）
     */
    public List<ContactRequestDTO> getSentRequests(Long userId) {
        List<ContactRequest> requests = contactRequestRepository
                .findByFromUserIdOrderByCreatedAtDesc(userId);

        return requests.stream()
                .map(request -> {
                    User fromUser = userRepository.findById(request.getFromUserId()).orElse(null);
                    User toUser = userRepository.findById(request.getToUserId()).orElse(null);
                    return mapToContactRequestDTO(request, fromUser, toUser);
                })
                .filter(dto -> dto != null)
                .collect(Collectors.toList());
    }

    /**
     * 获取待处理申请数量
     */
    public long getPendingRequestCount(Long userId) {
        return contactRequestRepository.countByToUserIdAndStatus(userId, RequestStatus.PENDING);
    }

    /**
     * Map ContactRequest to DTO
     */
    private ContactRequestDTO mapToContactRequestDTO(ContactRequest request, User fromUser, User toUser) {
        if (fromUser == null || toUser == null) return null;

        ContactRequestDTO dto = new ContactRequestDTO();
        dto.setId(request.getId());
        dto.setFromUserId(request.getFromUserId());
        dto.setFromUsername(fromUser.getUsername());
        dto.setFromNickname(fromUser.getNickname());
        dto.setFromAvatarUrl(fromUser.getAvatarUrl());
        dto.setFromIsOnline(presenceService.getVisibleStatus(fromUser.getId()));
        dto.setToUserId(request.getToUserId());
        dto.setToUsername(toUser.getUsername());
        dto.setToNickname(toUser.getNickname());
        dto.setToAvatarUrl(toUser.getAvatarUrl());
        dto.setMessage(request.getMessage());
        dto.setStatus(request.getStatus().name());
        dto.setCreatedAt(request.getCreatedAt());
        dto.setUpdatedAt(request.getUpdatedAt());
        return dto;
    }

    /**
     * Remove a contact (双向删除，同时禁用私聊)
     */
    @Transactional
    public void removeContact(Long userId, Long contactUserId) {
        // 删除当前用户的联系人记录
        Contact contact = contactRepository.findByUserIdAndContactUserId(userId, contactUserId)
                .orElseThrow(() -> new BusinessException("error.contact.not.found"));
        contactRepository.delete(contact);

        // 也删除对方的联系人记录
        contactRepository.findByUserIdAndContactUserId(contactUserId, userId)
                .ifPresent(contactRepository::delete);

        // 删除双方之间的好友申请记录（允许将来重新添加好友）
        contactRequestRepository.deleteByFromUserIdAndToUserId(userId, contactUserId);
        contactRequestRepository.deleteByFromUserIdAndToUserId(contactUserId, userId);

        // 查找双方的私聊并禁用
        chatRepository.findDirectChatBetweenUsers(userId, contactUserId)
                .ifPresent(chat -> {
                    Long chatId = chat.getId();

                    // 删除双方的 ChatMember 记录
                    chatMemberRepository.deleteByChatIdAndUserId(chatId, userId);
                    chatMemberRepository.deleteByChatIdAndUserId(chatId, contactUserId);

                    // 通知双方聊天已禁用
                    WebSocketMessage chatDisabledMsg1 = new WebSocketMessage(
                            WebSocketMessage.MessageType.CHAT_DISABLED,
                            Map.of("chatId", chatId, "reason", "contact_removed"));
                    messagingTemplate.convertAndSend("/topic/user." + userId + ".contacts", chatDisabledMsg1);

                    WebSocketMessage chatDisabledMsg2 = new WebSocketMessage(
                            WebSocketMessage.MessageType.CHAT_DISABLED,
                            Map.of("chatId", chatId, "reason", "contact_removed"));
                    messagingTemplate.convertAndSend("/topic/user." + contactUserId + ".contacts", chatDisabledMsg2);
                });

        // 通知删除方
        WebSocketMessage wsMessage1 = new WebSocketMessage(
                WebSocketMessage.MessageType.CONTACT_REMOVED,
                Map.of("contactId", contactUserId));
        messagingTemplate.convertAndSend("/topic/user." + userId + ".contacts", wsMessage1);

        // 通知被删除方
        WebSocketMessage wsMessage2 = new WebSocketMessage(
                WebSocketMessage.MessageType.CONTACT_REMOVED,
                Map.of("contactId", userId));
        messagingTemplate.convertAndSend("/topic/user." + contactUserId + ".contacts", wsMessage2);
    }

    /**
     * Get contacts list with user details.
     * Batch-loads all users in 2 queries instead of N+1.
     */
    public List<UserDTO> getContacts(Long userId) {
        List<Contact> contacts = contactRepository.findByUserId(userId);
        if (contacts.isEmpty()) {
            return List.of();
        }

        // Batch load all contact users in 1 query
        List<Long> contactUserIds = contacts.stream()
                .map(Contact::getContactUserId)
                .collect(Collectors.toList());
        Map<Long, User> usersById = userRepository.findAllByIdIn(contactUserIds).stream()
                .collect(Collectors.toMap(User::getId, u -> u));

        return contacts.stream()
                .map(contact -> {
                    User user = usersById.get(contact.getContactUserId());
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
                .filter(u -> u != null)
                .collect(Collectors.toList());
    }

    /**
     * Get contacts list with detailed information (respecting privacy settings).
     * Batch-loads contacts, users, privacy and visible presence in constant SQL queries.
     * Presence performs one additional batch privacy lookup, never per-contact SQL.
     */
    public List<ContactDTO> getContactsDetailed(Long userId) {
        List<Contact> contacts = contactRepository.findByUserId(userId);
        if (contacts.isEmpty()) {
            return List.of();
        }

        // Batch load all contact users in 1 query
        List<Long> contactUserIds = contacts.stream()
                .map(Contact::getContactUserId)
                .collect(Collectors.toList());
        Map<Long, User> usersById = userRepository.findAllByIdIn(contactUserIds).stream()
                .collect(Collectors.toMap(User::getId, u -> u));

        // Batch load all privacy settings in 1 query (eliminates N+1)
        Map<Long, UserPrivacySettings> privacyByUserId = privacySettingsRepository
                .findByUserIdIn(contactUserIds).stream()
                .collect(Collectors.toMap(UserPrivacySettings::getUserId, p -> p));

        Map<Long, PresenceService.VisiblePresence> visible = presenceService.getVisiblePresence(contactUserIds);
        return contacts.stream()
                .map(contact -> {
                    User user = usersById.get(contact.getContactUserId());
                    if (user != null) {
                        UserPrivacySettings privacy = privacyByUserId.get(user.getId());
                        return mapToContactDTOWithPrivacy(contact, user, privacy, visible.get(user.getId()));
                    }
                    return null;
                })
                .filter(c -> c != null)
                .collect(Collectors.toList());
    }

    /**
     * Check if a user is a contact
     */
    public boolean isContact(Long userId, Long contactUserId) {
        return contactRepository.existsByUserIdAndContactUserId(userId, contactUserId);
    }

    /**
     * Get mutual contacts between two users
     */
    public List<UserDTO> getMutualContacts(Long userId1, Long userId2) {
        List<Contact> user1Contacts = contactRepository.findByUserId(userId1);
        List<Contact> user2Contacts = contactRepository.findByUserId(userId2);

        List<Long> user1ContactIds = user1Contacts.stream()
                .map(Contact::getContactUserId)
                .collect(Collectors.toList());

        return user2Contacts.stream()
                .filter(c -> user1ContactIds.contains(c.getContactUserId()))
                .map(contact -> {
                    User user = userRepository.findById(contact.getContactUserId()).orElse(null);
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
                .filter(u -> u != null)
                .collect(Collectors.toList());
    }

    /**
     * Notify contacts about user status change.
     * Uses reverse lookup index instead of full table scan.
     * Before: findAll() loaded entire contacts table + in-memory filter
     * After: findByContactUserId() uses idx_contacts_contact_user index
     */
    public void notifyContactsOfStatusChange(Long userId, boolean isOnline) {
        // Compatibility only: transport lease transitions own notifications.
    }

    /**
     * Map Contact and User to ContactDTO
     */
    private ContactDTO mapToContactDTO(Contact contact, User user) {
        // The contact owner is the actual response/push viewer, never the subject.
        UserPrivacySettings privacy = privacySettingsRepository.findByUserId(user.getId()).orElse(null);
        return mapToContactDTOWithPrivacy(contact, user, privacy,
                presenceService.getVisiblePresence(List.of(user.getId())).get(user.getId()));
    }

    /**
     * Map Contact and User to ContactDTO with privacy settings applied.
     * Accepts pre-loaded privacy settings to avoid N+1 queries.
     */
    private ContactDTO mapToContactDTOWithPrivacy(Contact contact, User user, UserPrivacySettings privacy,
            PresenceService.VisiblePresence visible) {
        ContactDTO dto = new ContactDTO();
        dto.setId(contact.getId());
        dto.setUserId(user.getId());
        dto.setUsername(user.getUsername());
        dto.setNickname(user.getNickname());
        dto.setAvatarUrl(user.getAvatarUrl());
        dto.setAddedAt(contact.getCreatedAt());

        // Apply privacy settings
        if (privacy != null && visible != null && Boolean.TRUE.equals(privacy.getShowOnlineStatus())) {
            dto.setIsOnline(visible.online());
        }
        if (privacy != null && visible != null && Boolean.TRUE.equals(privacy.getShowLastSeen())) {
            dto.setLastSeen(visible.lastSeen());
        }
        if (privacy != null && Boolean.TRUE.equals(privacy.getShowEmail())) {
            dto.setEmail(user.getEmail());
        }
        if (privacy != null && Boolean.TRUE.equals(privacy.getShowPhone())) {
            dto.setPhone(user.getPhone());
        }

        return dto;
    }

    // ==================== 黑名单相关方法 ====================

    /**
     * 获取用户的黑名单列表
     */
    public List<BlockedUserDTO> getBlacklist(Long userId) {
        List<BlockedUser> blocks = blockedUserRepository.findByUserIdOrderByCreatedAtDesc(userId);
        if (blocks.isEmpty()) {
            return List.of();
        }

        List<Long> blockedIds = blocks.stream()
                .map(BlockedUser::getBlockedUserId)
                .collect(Collectors.toList());
        Map<Long, User> usersById = userRepository.findAllByIdIn(blockedIds).stream()
                .collect(Collectors.toMap(User::getId, u -> u));

        return blocks.stream()
                .map(block -> {
                    User user = usersById.get(block.getBlockedUserId());
                    if (user == null) return null;
                    return new BlockedUserDTO(
                            user.getId(),
                            user.getUsername(),
                            user.getNickname(),
                            user.getAvatarUrl(),
                            block.getCreatedAt());
                })
                .filter(dto -> dto != null)
                .collect(Collectors.toList());
    }

    /**
     * 拉黑用户（仅记录黑名单，不影响好友关系，便于移除后好友仍在）
     */
    @Transactional
    public void blockUser(Long userId, Long blockedUserId) {
        if (userId.equals(blockedUserId)) {
            throw new BusinessException("error.contact.self.block");
        }

        userRepository.findById(blockedUserId)
                .orElseThrow(() -> new BusinessException("error.user.not.found"));

        if (!blockedUserRepository.existsByUserIdAndBlockedUserId(userId, blockedUserId)) {
            BlockedUser blocked = new BlockedUser();
            blocked.setUserId(userId);
            blocked.setBlockedUserId(blockedUserId);
            blockedUserRepository.save(blocked);
        }
    }

    /**
     * 取消拉黑
     */
    @Transactional
    public void unblockUser(Long userId, Long blockedUserId) {
        blockedUserRepository.deleteByUserIdAndBlockedUserId(userId, blockedUserId);
    }

    /**
     * 检查 userId 是否已拉黑 blockedUserId
     */
    public boolean isBlocked(Long userId, Long blockedUserId) {
        return blockedUserRepository.existsByUserIdAndBlockedUserId(userId, blockedUserId);
    }

}
