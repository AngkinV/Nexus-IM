package com.nexus.chat.service;

import com.nexus.chat.config.ChatParticipantSchema;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageAuthorMetadata;
import com.nexus.chat.model.MessageSource;
import com.nexus.chat.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class MessageAuthorMetadataContractTest {
    @Test
    void featureOffKeepsLegacyUserReadAwayFromM3Tables() {
        Fixture fixture = new Fixture(false);

        var dto = fixture.service.mapToDTO(fixture.message, null);

        assertEquals(ActorRef.user(7L), dto.getAuthor());
        verifyNoInteractions(fixture.metadata);
        verifyNoInteractions(fixture.agents);
    }

    @Test
    void enabledReaderUsesPersistedTypedAuthorAndTrustedSource() {
        Fixture fixture = new Fixture(true);
        MessageSource source = new MessageSource(MessageSource.Trigger.USER_SEND, null, null, null);
        when(fixture.metadata.findByMessageId(4L)).thenReturn(Optional.of(
                new MessageAuthorMetadata(4L, ActorRef.user(7L), 7L, source)));

        var dto = fixture.service.mapToDTO(fixture.message, null);

        assertEquals(ActorRef.user(7L), dto.getAuthor());
        assertEquals(7L, dto.getInvokingUserId());
        assertEquals(source, dto.getSource());
        verify(fixture.metadata).findByMessageId(4L);
    }

    @Test
    void agentSubmissionFailsClosedBeforeAnyMessageOrMetadataWrite() {
        Fixture fixture = new Fixture(true);
        MessageSubmission submission = new MessageSubmission(12L, ActorRef.agent("nexus-assistant"), 7L,
                "agent draft", Message.MessageType.text, null, "client-1", null,
                new MessageSource(MessageSource.Trigger.AGENT_CONFIRMED_REPLY, "session-1", "run-1", 4L),
                "server-owned-once");

        BusinessException failure = assertThrows(BusinessException.class,
                () -> fixture.service.submit(submission));

        assertEquals("error.message.agent.authorization.required", failure.getMessageKey());
        verifyNoInteractions(fixture.messages, fixture.metadata);
    }

    private static final class Fixture {
        final MessageRepository messages = mock(MessageRepository.class);
        final JdbcMessageAuthorMetadataRepository metadata = mock(JdbcMessageAuthorMetadataRepository.class);
        final JdbcAgentParticipantRepository agents = mock(JdbcAgentParticipantRepository.class);
        final MessageService service;
        final Message message = new Message();

        Fixture(boolean enabled) {
            var users = mock(UserRepository.class);
            var members = mock(ChatMemberRepository.class);
            var reads = mock(MessageReadStatusRepository.class);
            var files = mock(FileUploadRepository.class);
            var reactions = mock(MessageReactionRepository.class);
            var delivery = mock(MessageDeliveryStatusRepository.class);
            var history = mock(MessageEditHistoryRepository.class);
            var publication = mock(MessagePublicationService.class);
            var chatRepository = mock(ChatRepository.class);
            service = new MessageService(messages, users, members, reads, files,
                    mock(MessageSequenceService.class), reactions, delivery, history,
                    mock(FileAccessService.class), mock(MessageRevisionService.class), publication, chatRepository);
            ReflectionTestUtils.setField(service, "interactionPolicy", mock(ContactInteractionPolicy.class));
            ReflectionTestUtils.setField(service, "participantSchema", schema(enabled));
            ReflectionTestUtils.setField(service, "authorMetadata", metadata);
            ReflectionTestUtils.setField(service, "agentParticipants", agents);

            message.setId(4L);
            message.setChatId(12L);
            message.setSenderId(7L);
            message.setContent("hello");
            message.setMessageType(Message.MessageType.text);
            message.setCreatedAt(LocalDateTime.now());
            when(users.findById(7L)).thenReturn(Optional.empty());
            when(history.countByMessageId(4L)).thenReturn(0L);
            when(reactions.countByEmoji(4L)).thenReturn(List.of());
            when(delivery.findByMessageId(4L)).thenReturn(List.of());
            when(reads.findByMessageId(4L)).thenReturn(List.of());
        }

        private static ChatParticipantSchema schema(boolean enabled) {
            ChatParticipantSchema schema = mock(ChatParticipantSchema.class);
            when(schema.enabled()).thenReturn(enabled);
            return schema;
        }
    }
}
