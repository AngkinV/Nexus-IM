package com.nexus.chat.service;

import com.nexus.chat.dto.CreateGroupRequest;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.User;
import com.nexus.chat.repository.UserRepository;
import java.util.*;

/** Shared validation for HTTP compatibility and group/WS creation. */
final class GroupCreationRules {
    private GroupCreationRules() {}
    static List<Long> validate(Long owner, CreateGroupRequest request, UserRepository users) {
        if (owner == null || request == null || request.getName() == null || request.getName().trim().isEmpty()
                || request.getName().trim().length() > 100) throw new BusinessException("Group name is required and must be at most 100 characters");
        if (request.getDescription() != null && request.getDescription().length() > 200)
            throw new BusinessException("Group description must be at most 200 characters");
        Set<Long> ids = new LinkedHashSet<>();
        if (request.getMemberIds() != null) for (Long id : request.getMemberIds()) {
            if (id == null || id <= 0) throw new BusinessException("Invalid group member");
            if (!id.equals(owner)) ids.add(id);
        }
        if (ids.size() + 1 > 200) throw new BusinessException("Group cannot have more than 200 members");
        if (!ids.isEmpty()) {
            Set<Long> found = new HashSet<>();
            for (User user : users.findAllByIdIn(new ArrayList<>(ids))) found.add(user.getId());
            if (!found.containsAll(ids)) throw new BusinessException("error.user.not.found");
        }
        return new ArrayList<>(ids);
    }
    static com.nexus.chat.model.Chat persist(Long owner, CreateGroupRequest request, List<Long> others,
            com.nexus.chat.repository.ChatRepository chats, com.nexus.chat.repository.ChatMemberRepository members,
            FileAccessService files) {
        com.nexus.chat.model.Chat chat = new com.nexus.chat.model.Chat();
        chat.setType(com.nexus.chat.model.Chat.ChatType.group);
        chat.setName(request.getName().trim());
        chat.setDescription(request.getDescription());
        chat.setAvatarUrl(files.authorizeAvatar(request.getAvatar(), owner));
        chat.setIsPrivate(Boolean.TRUE.equals(request.getIsPrivate()));
        chat.setCreatedBy(owner);
        chat.setMemberCount(others.size() + 1);
        com.nexus.chat.model.Chat saved = chats.save(chat);
        List<Long> ids = new ArrayList<>(); ids.add(owner); ids.addAll(others);
        for (Long id : ids) {
            com.nexus.chat.model.ChatMember member = new com.nexus.chat.model.ChatMember();
            member.setChatId(saved.getId()); member.setUserId(id);
            member.setRole(id.equals(owner) ? com.nexus.chat.model.ChatMember.MemberRole.owner : com.nexus.chat.model.ChatMember.MemberRole.member);
            member.setIsAdmin(id.equals(owner)); members.save(member);
        }
        return saved;
    }

    static void afterCommit(Runnable publish) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() { publish.run(); }
                });
        } else publish.run();
    }
}
