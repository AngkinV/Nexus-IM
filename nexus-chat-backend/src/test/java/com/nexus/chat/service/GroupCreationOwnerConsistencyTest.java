package com.nexus.chat.service;

import com.nexus.chat.dto.CreateGroupRequest;
import com.nexus.chat.model.Chat;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.User;
import com.nexus.chat.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class GroupCreationOwnerConsistencyTest {
    @Test void bothCreationPathsPersistExactlyOneOwnerWithDeduplicatedMembers() {
        for (boolean compatibilityPath : List.of(true, false)) {
            ChatRepository chats = mock(ChatRepository.class);
            ChatMemberRepository members = mock(ChatMemberRepository.class);
            UserRepository users = mock(UserRepository.class);
            List<ChatMember> savedMembers = new ArrayList<>();
            List<Chat> savedChats = new ArrayList<>();
            when(chats.save(any(Chat.class))).thenAnswer(call -> {
                Chat chat = call.getArgument(0);
                chat.setId(7L);
                savedChats.add(chat);
                return chat;
            });
            when(members.save(any(ChatMember.class))).thenAnswer(call -> {
                ChatMember member = call.getArgument(0);
                savedMembers.add(member);
                return member;
            });
            when(members.countByChatId(7L)).thenAnswer(call -> (long) savedMembers.size());
            User other = new User();
            other.setId(2L);
            when(users.findAllByIdIn(List.of(2L))).thenReturn(List.of(other));
            when(users.findById(2L)).thenReturn(java.util.Optional.of(other));
            Object service = compatibilityPath
                    ? mock(ChatService.class, CALLS_REAL_METHODS)
                    : mock(GroupService.class, CALLS_REAL_METHODS);
            ReflectionTestUtils.setField(service, "chatRepository", chats);
            ReflectionTestUtils.setField(service, "chatMemberRepository", members);
            ReflectionTestUtils.setField(service, "userRepository", users);
            ReflectionTestUtils.setField(service, "messageRepository", mock(MessageRepository.class));
            ReflectionTestUtils.setField(service, "presenceService", mock(PresenceService.class));
            ReflectionTestUtils.setField(service, "messagingTemplate", mock(SimpMessagingTemplate.class));
            BlockedUserRepository blocks = mock(BlockedUserRepository.class);
            ReflectionTestUtils.setField(service, "interactionPolicy", new ContactInteractionPolicy(blocks));
            ReflectionTestUtils.setField(service, "fileAccessService", mock(FileAccessService.class));
            if (!compatibilityPath) {
                ReflectionTestUtils.setField(service, "redisMessageRelay", mock(RedisMessageRelay.class));
            }
            CreateGroupRequest request = new CreateGroupRequest();
            request.setName("Synthetic group");
            request.setMemberIds(List.of(1L, 2L, 2L));
            if (compatibilityPath) ((ChatService) service).createGroupChat(1L, request);
            else ((GroupService) service).createGroup(1L, request);
            verify(blocks).existsByUserIdAndBlockedUserId(1L, 2L);
            verify(blocks).existsByUserIdAndBlockedUserId(2L, 1L);
            verifyNoMoreInteractions(blocks);
            assertEquals(2, savedMembers.size());
            assertEquals(1, savedMembers.stream().filter(m -> m.getRole() == ChatMember.MemberRole.owner).count());
            ChatMember owner = savedMembers.get(0);
            assertEquals(savedChats.get(0).getCreatedBy(), owner.getUserId());
            assertEquals(ChatMember.MemberRole.owner, owner.getRole());
            assertTrue(owner.getIsAdmin());
            assertEquals(ChatMember.MemberRole.member, savedMembers.get(1).getRole());
            assertFalse(savedMembers.get(1).getIsAdmin());
            assertEquals(2, savedChats.get(0).getMemberCount());
        }
    }
}
