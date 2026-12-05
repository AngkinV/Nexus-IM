package com.nexus.chat.service;

import com.nexus.chat.dto.GroupDTO;
import com.nexus.chat.dto.GroupMemberDTO;
import com.nexus.chat.dto.UpdateGroupRequest;
import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.Chat;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.User;
import com.nexus.chat.repository.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Repository-only synthetic checks: no application, database or browser. */
class GroupDataConvergenceTest {
    @AfterEach void releaseSyntheticTransaction() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test void legacyOwnerAndStaleSecondOwnerMatchActualAuthorityWithoutWritingData() {
        Fixture f = new Fixture();
        ChatMember owner = row(7L, 1L, ChatMember.MemberRole.member, false);
        ChatMember staleOwner = row(7L, 2L, ChatMember.MemberRole.owner, false);
        ChatMember admin = row(7L, 3L, ChatMember.MemberRole.admin, true);
        when(f.members.findByChatId(7L)).thenReturn(List.of(owner, staleOwner, admin));
        List<GroupMemberDTO> result = f.service.getGroupMembers(7L);
        assertEquals(List.of("owner", "member", "admin"), result.stream().map(GroupMemberDTO::getRole).toList());
        assertTrue(result.get(0).getIsAdmin());
        assertFalse(result.get(1).getIsAdmin());
        assertTrue(result.get(2).getIsAdmin());
        assertEquals(ChatMember.MemberRole.member, owner.getRole());
        assertFalse(owner.getIsAdmin());
        verify(f.members, never()).save(any(ChatMember.class));
        verify(f.users, never()).findById(anyLong());
        verify(f.privacy, never()).findByUserId(anyLong());
    }

    @Test void legacyOwnerCanManageButOrdinaryMemberCannotInventAuthority() {
        Fixture f = new Fixture();
        ChatMember legacyOwner = row(7L, 1L, ChatMember.MemberRole.member, false);
        when(f.members.findByChatIdAndUserId(7L, 1L)).thenReturn(Optional.of(legacyOwner));
        when(f.chats.save(any(Chat.class))).thenAnswer(call -> call.getArgument(0));
        UpdateGroupRequest request = new UpdateGroupRequest();
        request.setName("updated fixture");
        assertEquals("updated fixture", f.service.updateGroup(7L, 1L, request).getName());
        when(f.members.findByChatIdAndUserId(7L, 2L))
                .thenReturn(Optional.of(row(7L, 2L, ChatMember.MemberRole.owner, false)));
        BusinessException denied = assertThrows(BusinessException.class,
                () -> f.service.updateGroup(7L, 2L, request));
        assertEquals("error.group.admin.required", denied.getMessageKey());
    }

    @Test void singleGroupLoadsOnlyLatestMessageAndNeverLeaksRecalledPreview() {
        Fixture f = new Fixture();
        Message last = new Message();
        last.setId(11L);
        last.setChatId(7L);
        last.setContent("synthetic recalled text");
        last.setIsRecalled(true);
        last.setCreatedAt(LocalDateTime.of(2026, 11, 29, 0, 0));
        when(f.messages.findFirstByChatIdOrderByCreatedAtDesc(7L)).thenReturn(Optional.of(last));
        GroupDTO result = f.service.getGroupById(7L);
        assertEquals("", result.getLastMessage());
        assertEquals(last.getCreatedAt(), result.getLastMessageTime());
        verify(f.messages, never()).findByChatIdOrderByCreatedAtDesc(anyLong());
    }

    @Test void groupListUsesFiveBatchedSqlEntryPointsRegardlessOfMemberCount() {
        for (int count : List.of(2, 20, 200)) {
            Fixture f = new Fixture();
            Chat second = group(8L, 2L);
            List<ChatMember> rows = new ArrayList<>();
            List<User> users = new ArrayList<>();
            for (long id = 1; id <= count; id++) {
                users.add(user(id));
                rows.add(row(7L, id, ChatMember.MemberRole.member, false));
                rows.add(row(8L, id, ChatMember.MemberRole.member, false));
            }
            when(f.chats.findUserGroups(1L)).thenReturn(List.of(f.group, second));
            when(f.members.findByChatIdIn(List.of(7L, 8L))).thenReturn(rows);
            when(f.users.findAllByIdIn(anyCollection())).thenReturn(users);
            when(f.messages.findLastMessagesByChatIds(List.of(7L, 8L))).thenReturn(List.of());
            List<GroupDTO> result = f.service.getUserGroups(1L);
            assertEquals(2, result.size());
            assertEquals(count, result.get(0).getMembers().size());
            assertEquals(count, result.get(1).getMembers().size());
            verify(f.chats).findUserGroups(1L);
            verify(f.members).findByChatIdIn(List.of(7L, 8L));
            verify(f.users).findAllByIdIn(anyCollection());
            verify(f.privacy).findByUserIdIn(anyCollection());
            verify(f.messages).findLastMessagesByChatIds(List.of(7L, 8L));
            verify(f.members, never()).findByChatId(anyLong());
            verify(f.users, never()).findById(anyLong());
            verify(f.privacy, never()).findByUserId(anyLong());
            verify(f.messages, never()).findByChatIdOrderByCreatedAtDesc(anyLong());
            verify(f.messages, never()).findFirstByChatIdOrderByCreatedAtDesc(anyLong());
        }
    }

    @Test void committedDeletionNotifiesOriginalMembersOnlyAfterCommitOnSubscribedChannel() {
        Fixture f = new Fixture();
        when(f.members.findByChatId(7L)).thenReturn(List.of(
                row(7L, 1L, ChatMember.MemberRole.owner, true), row(7L, 2L, ChatMember.MemberRole.member, false)));
        TransactionSynchronizationManager.initSynchronization();
        f.service.deleteGroup(7L, 1L);
        verifyNoInteractions(f.relay);
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        verify(f.relay).sendToUser(eq(1L), eq("/topic/user.1.messages"),
                argThat(value -> value instanceof WebSocketMessage message && message.getType() == WebSocketMessage.MessageType.GROUP_DELETED));
        verify(f.relay).sendToUser(eq(2L), eq("/topic/user.2.messages"), any(WebSocketMessage.class));
        verify(f.relay, never()).sendToUser(anyLong(), contains(".contacts"), any(WebSocketMessage.class));
    }

    @Test void rolledBackDeletionNeverPublishesSuccess() {
        Fixture f = new Fixture();
        when(f.members.findByChatId(7L)).thenReturn(List.of(row(7L, 1L, ChatMember.MemberRole.owner, true)));
        TransactionSynchronizationManager.initSynchronization();
        f.service.deleteGroup(7L, 1L);
        TransactionSynchronizationManager.getSynchronizations().forEach(sync ->
                sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        verifyNoInteractions(f.relay);
    }

    @Test void removedMemberReceivesRemovalEvenAfterTheyAreAbsentFromAudienceQuery() {
        Fixture f = new Fixture();
        when(f.members.findByChatIdAndUserId(7L, 1L))
                .thenReturn(Optional.of(row(7L, 1L, ChatMember.MemberRole.member, false)));
        when(f.members.findByChatId(7L)).thenReturn(List.of(row(7L, 1L, ChatMember.MemberRole.owner, true)));
        when(f.members.countByChatId(7L)).thenReturn(1L);
        TransactionSynchronizationManager.initSynchronization();
        f.service.removeMember(7L, 1L, 3L);
        verifyNoInteractions(f.relay);
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        verify(f.relay).sendToUser(eq(3L), eq("/topic/user.3.messages"),
                argThat(value -> value instanceof WebSocketMessage message && message.getType() == WebSocketMessage.MessageType.GROUP_MEMBER_LEFT));
    }

    private static Chat group(Long id, Long owner) {
        Chat chat = new Chat();
        chat.setId(id);
        chat.setType(Chat.ChatType.group);
        chat.setCreatedBy(owner);
        chat.setName("fixture group");
        chat.setMemberCount(3);
        return chat;
    }
    private static User user(Long id) {
        User user = new User();
        user.setId(id);
        user.setUsername("fixture-" + id);
        return user;
    }
    private static ChatMember row(Long group, Long user, ChatMember.MemberRole role, boolean admin) {
        ChatMember row = new ChatMember();
        row.setChatId(group);
        row.setUserId(user);
        row.setRole(role);
        row.setIsAdmin(admin);
        return row;
    }
    private static class Fixture {
        final ChatRepository chats = mock(ChatRepository.class);
        final ChatMemberRepository members = mock(ChatMemberRepository.class);
        final MessageRepository messages = mock(MessageRepository.class);
        final UserRepository users = mock(UserRepository.class);
        final UserPrivacySettingsRepository privacy = mock(UserPrivacySettingsRepository.class);
        final RedisMessageRelay relay = mock(RedisMessageRelay.class);
        final RedisCacheService redis = mock(RedisCacheService.class);
        final Chat group = group(7L, 1L);
        final PresenceService presence = new PresenceService(redis, privacy, mock(ApplicationEventPublisher.class));
        final GroupService service = new GroupService(chats, presence, relay, members, messages, users,
                mock(SimpMessagingTemplate.class), mock(FileAccessService.class));
        Fixture() {
            when(chats.findById(7L)).thenReturn(Optional.of(group));
            when(users.findAllByIdIn(anyCollection())).thenReturn(List.of(user(1L), user(2L), user(3L)));
            when(privacy.findByUserIdIn(anyCollection())).thenReturn(List.of());
            when(redis.hasPresenceLease(anyLong(), anyLong())).thenReturn(false);
        }
    }
}
