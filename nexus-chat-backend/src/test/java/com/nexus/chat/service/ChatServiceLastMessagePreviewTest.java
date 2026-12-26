package com.nexus.chat.service;

import com.nexus.chat.config.ChatParticipantSchema;
import com.nexus.chat.dto.ChatDTO;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.AgentActor;
import com.nexus.chat.model.Chat;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageAuthorMetadata;
import com.nexus.chat.model.MessageSource;
import com.nexus.chat.model.User;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.ChatRepository;
import com.nexus.chat.repository.JdbcAgentParticipantRepository;
import com.nexus.chat.repository.JdbcMessageAuthorMetadataRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ChatServiceLastMessagePreviewTest {
    @Test
    void chatListBatchResolvesTypedAuthorAndNestedReplyWithOneMetadataRead() {
        Fixture f = new Fixture(true);
        Chat first = chat(12L), second = chat(13L);
        Message reply = message(5L, 12L, 8L, "reply", null);
        Message userLast = message(10L, 12L, 7L, "user latest", 5L);
        Message agentLast = message(11L, 13L, null, "agent latest", null);
        when(f.chats.findByUserIdOrderByLastMessageAtDesc(7L)).thenReturn(List.of(first, second));
        when(f.members.findByChatIdIn(List.of(12L, 13L))).thenReturn(List.of());
        when(f.users.findAllByIdIn(anyCollection())).thenReturn(List.of(user(7L, "Alice"), user(8L, "Bob")));
        when(f.messages.findLastMessagesByChatIds(List.of(12L, 13L))).thenReturn(List.of(userLast, agentLast));
        when(f.messages.findAllById(Set.of(5L))).thenReturn(List.of(reply));
        when(f.metadata.findByMessageIds(anyCollection())).thenReturn(Map.of(
                10L, metadata(10L, ActorRef.user(7L), 7L, MessageSource.userSend()),
                5L, metadata(5L, ActorRef.user(8L), 8L, MessageSource.userSend()),
                11L, metadata(11L, ActorRef.agent("nexus-assistant"), 7L,
                        new MessageSource(MessageSource.Trigger.AGENT_CONFIRMED_REPLY, "session-1", "run-1", 5L))));
        when(f.agents.findActiveForChatsAndAgents(anyCollection(), anyCollection())).thenReturn(Map.of(
                new JdbcAgentParticipantRepository.ParticipantKey(13L, "nexus-assistant"),
                new AgentActor("nexus-assistant", "Nexus Assistant", "/agent.png")));

        List<ChatDTO> result = f.service.getUserChats(7L);

        assertEquals(ActorRef.user(7L), result.get(0).getLastMessage().getAuthor());
        assertEquals("Alice", result.get(0).getLastMessage().getSenderNickname());
        assertEquals(5L, result.get(0).getLastMessage().getReplyToMessageId());
        assertEquals(ActorRef.user(8L), result.get(0).getLastMessage().getReplyToMessage().getAuthor());
        assertEquals("Bob", result.get(0).getLastMessage().getReplyToMessage().getSenderNickname());
        assertEquals(MessageSource.userSend(), result.get(0).getLastMessage().getReplyToMessage().getSource());
        assertEquals(ActorRef.agent("nexus-assistant"), result.get(1).getLastMessage().getAuthor());
        assertEquals("Nexus Assistant", result.get(1).getLastMessage().getSenderNickname());
        assertEquals("/agent.png", result.get(1).getLastMessage().getSenderAvatar());
        assertEquals(7L, result.get(1).getLastMessage().getInvokingUserId());
        assertEquals(MessageSource.Trigger.AGENT_CONFIRMED_REPLY,
                result.get(1).getLastMessage().getSource().trigger());
        verify(f.metadata, times(1)).findByMessageIds(org.mockito.ArgumentMatchers.argThat(ids ->
                ids.containsAll(List.of(5L, 10L, 11L)) && ids.size() == 3));
        verify(f.agents, times(1)).findActiveForChatsAndAgents(anyCollection(), anyCollection());
        verify(f.metadata, never()).findByMessageId(org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void singleChatSnapshotUsesSameTypedAuthorAndReplyMapping() {
        Fixture f = new Fixture(true);
        Chat chat = chat(12L);
        Message reply = message(5L, 12L, 8L, "reply", null);
        Message latest = message(10L, 12L, 7L, "latest", 5L);
        ChatMember member = new ChatMember();
        member.setChatId(12L);
        member.setUserId(7L);
        when(f.chats.findById(12L)).thenReturn(Optional.of(chat));
        when(f.members.existsByChatIdAndUserId(12L, 7L)).thenReturn(true);
        when(f.members.findByChatId(12L)).thenReturn(List.of(member));
        when(f.users.findAllByIdIn(Set.of(7L))).thenReturn(List.of(user(7L, "Alice")));
        when(f.users.findAllByIdIn(Set.of(8L))).thenReturn(List.of(user(8L, "Bob")));
        when(f.messages.findFirstByChatIdOrderByCreatedAtDesc(12L)).thenReturn(Optional.of(latest));
        when(f.messages.findAllById(Set.of(5L))).thenReturn(List.of(reply));
        when(f.metadata.findByMessageIds(anyCollection())).thenReturn(Map.of(
                10L, metadata(10L, ActorRef.user(7L), 7L, MessageSource.userSend()),
                5L, metadata(5L, ActorRef.user(8L), 8L, MessageSource.userSend())));

        ChatDTO result = f.service.getChatById(12L, 7L);

        assertEquals(ActorRef.user(7L), result.getLastMessage().getAuthor());
        assertEquals(ActorRef.user(8L), result.getLastMessage().getReplyToMessage().getAuthor());
        assertEquals("Bob", result.getLastMessage().getReplyToMessage().getSenderNickname());
        assertEquals(MessageSource.userSend(), result.getLastMessage().getSource());
        verify(f.metadata, times(1)).findByMessageIds(anyCollection());
        verify(f.metadata, never()).findByMessageId(org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void enabledLegacyRowsFallbackOnlyWhenSenderIdExists() {
        Fixture f = new Fixture(true);
        Message legacy = message(10L, 12L, 7L, "legacy", null);
        Message nullable = message(11L, 12L, null, "unknown", null);
        when(f.metadata.findByMessageIds(anyCollection())).thenReturn(Map.of());

        Map<Long, MessageAuthorPreviewResolver.AuthorPreview> resolved = f.resolver.resolve(List.of(legacy, nullable));

        assertEquals(ActorRef.user(7L), resolved.get(10L).author());
        assertEquals(7L, resolved.get(10L).invokingUserId());
        assertNull(resolved.get(10L).source());
        assertNull(resolved.get(11L).author());
        assertNull(resolved.get(11L).invokingUserId());
        verify(f.metadata, times(1)).findByMessageIds(anyCollection());
        verifyNoInteractions(f.agents);
    }

    @Test
    void featureOffUsesOnlyLegacyNonNullSenderAndNeverReadsM3Repositories() {
        Fixture f = new Fixture(false);
        Message legacy = message(10L, 12L, 7L, "legacy", null);
        Message nullable = message(11L, 13L, null, "unknown author", null);
        when(f.chats.findByUserIdOrderByLastMessageAtDesc(7L)).thenReturn(List.of(chat(12L), chat(13L)));
        when(f.members.findByChatIdIn(List.of(12L, 13L))).thenReturn(List.of());
        when(f.users.findAllByIdIn(anyCollection())).thenReturn(List.of(user(7L, "Alice")));
        when(f.messages.findLastMessagesByChatIds(List.of(12L, 13L))).thenReturn(List.of(legacy, nullable));

        List<ChatDTO> result = f.service.getUserChats(7L);

        assertEquals(ActorRef.user(7L), result.get(0).getLastMessage().getAuthor());
        assertNull(result.get(1).getLastMessage().getAuthor());
        assertNull(result.get(1).getLastMessage().getInvokingUserId());
        verifyNoInteractions(f.metadata, f.agents);
    }

    @Test
    void missingMetadataForNullableSenderAndMalformedAgentCannotBecomeUser() {
        Fixture f = new Fixture(true);
        Message nullableLegacy = message(10L, 12L, null, "unknown", null);
        when(f.metadata.findByMessageIds(anyCollection())).thenReturn(Map.of());
        assertNull(f.resolver.resolve(List.of(nullableLegacy)).get(10L).author());
        verify(f.agents, never()).findActiveForChatsAndAgents(anyCollection(), anyCollection());

        Message malformedAgent = message(11L, 12L, 7L, "malformed agent", null);
        when(f.metadata.findByMessageIds(anyCollection())).thenReturn(Map.of(
                11L, metadata(11L, ActorRef.agent("nexus-assistant"), 7L,
                        new MessageSource(MessageSource.Trigger.AGENT_CONFIRMED_REPLY, "session-1", "run-1", null))));
        assertThrows(IllegalStateException.class, () -> f.resolver.resolve(List.of(malformedAgent)));
        verify(f.agents, never()).findActiveForChatsAndAgents(anyCollection(), anyCollection());

        Message unregisteredAgent = message(12L, 14L, null, "unregistered agent", null);
        when(f.metadata.findByMessageIds(anyCollection())).thenReturn(Map.of(
                12L, metadata(12L, ActorRef.agent("nexus-assistant"), 7L,
                        new MessageSource(MessageSource.Trigger.AGENT_CONFIRMED_REPLY, "session-1", "run-2", null))));
        when(f.agents.findActiveForChatsAndAgents(anyCollection(), anyCollection())).thenReturn(Map.of());
        assertThrows(IllegalStateException.class, () -> f.resolver.resolve(List.of(unregisteredAgent)));
        verify(f.agents, times(1)).findActiveForChatsAndAgents(anyCollection(), anyCollection());
    }

    private static Chat chat(Long id) {
        Chat chat = new Chat();
        chat.setId(id);
        chat.setType(Chat.ChatType.group);
        chat.setName("chat-" + id);
        chat.setCreatedBy(7L);
        return chat;
    }

    private static Message message(Long id, Long chatId, Long senderId, String content, Long replyTo) {
        Message message = new Message();
        message.setId(id);
        message.setChatId(chatId);
        message.setSenderId(senderId);
        message.setContent(content);
        message.setMessageType(Message.MessageType.text);
        message.setCreatedAt(LocalDateTime.of(2026, 12, 17, 12, 0).plusSeconds(id));
        message.setReplyToMessageId(replyTo);
        return message;
    }

    private static User user(Long id, String nickname) {
        User user = new User();
        user.setId(id);
        user.setUsername("user-" + id);
        user.setEmail("user-" + id + "@example.invalid");
        user.setNickname(nickname);
        return user;
    }

    private static MessageAuthorMetadata metadata(Long messageId, ActorRef author, Long invoker, MessageSource source) {
        return new MessageAuthorMetadata(messageId, author, invoker, source);
    }

    private static final class Fixture {
        final ChatRepository chats = mock(ChatRepository.class);
        final ChatMemberRepository members = mock(ChatMemberRepository.class);
        final MessageRepository messages = mock(MessageRepository.class);
        final UserRepository users = mock(UserRepository.class);
        final JdbcMessageAuthorMetadataRepository metadata = mock(JdbcMessageAuthorMetadataRepository.class);
        final JdbcAgentParticipantRepository agents = mock(JdbcAgentParticipantRepository.class);
        final ChatParticipantSchema schema = mock(ChatParticipantSchema.class);
        final MessageAuthorPreviewResolver resolver = new MessageAuthorPreviewResolver(schema);
        final ChatService service = new ChatService(chats, mock(PresenceService.class), members, messages, users,
                mock(org.springframework.messaging.simp.SimpMessagingTemplate.class), mock(FileAccessService.class), resolver);

        Fixture(boolean enabled) {
            when(schema.enabled()).thenReturn(enabled);
            ReflectionTestUtils.setField(resolver, "metadata", metadata);
            ReflectionTestUtils.setField(resolver, "participants", agents);
            ReflectionTestUtils.setField(service, "authorPreviewResolver", resolver);
            ReflectionTestUtils.setField(service, "interactionPolicy", mock(ContactInteractionPolicy.class));
        }
    }
}
