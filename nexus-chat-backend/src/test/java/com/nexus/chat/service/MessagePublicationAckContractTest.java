package com.nexus.chat.service;

import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.repository.ChatMemberRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MessagePublicationAckContractTest {
    @Test
    void typedUserAckSnapshotsAuthorRecipientAndFourContractFieldsBeforeCommit() {
        RedisMessageRelay relay = mock(RedisMessageRelay.class);
        MessagePublicationService service = service(relay);
        MessageDTO dto = message();
        dto.setSenderId(900L);
        dto.setInvokingUserId(88L);
        dto.setAuthor(ActorRef.user(7L));
        dto.setClientMsgId("client-before");

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.sent(dto, true);
            verifyNoInteractions(relay);

            dto.setId(901L);
            dto.setChatId(902L);
            dto.setSequenceNumber(903L);
            dto.setClientMsgId("client-after");
            dto.setAuthor(ActorRef.agent("changed-agent"));
            dto.setInvokingUserId(904L);

            TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCommit());
            Map<?, ?> ack = captureAck(relay, 7L);
            assertEquals("client-before", ack.get("clientMsgId"));
            assertEquals(101L, ack.get("serverMsgId"));
            assertEquals(202L, ack.get("chatId"));
            assertEquals(303L, ack.get("sequenceNumber"));
            assertEquals(ActorRef.user(7L), ack.get("author"));
            verifyNoMoreInteractions(relay);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void typedAgentAckUsesInvokingUserWithoutChangingAgentAuthor() {
        RedisMessageRelay relay = mock(RedisMessageRelay.class);
        MessagePublicationService service = service(relay);
        MessageDTO dto = message();
        dto.setSenderId(null);
        dto.setInvokingUserId(22L);
        dto.setAuthor(ActorRef.agent("nexus-assistant"));

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.sent(dto, true);
            verifyNoInteractions(relay);
            dto.setInvokingUserId(99L);
            dto.setAuthor(ActorRef.user(22L));
            TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCommit());

            Map<?, ?> ack = captureAck(relay, 22L);
            assertEquals(ActorRef.agent("nexus-assistant"), ack.get("author"));
            assertEquals(5, ack.size());
            verifyNoMoreInteractions(relay);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void legacyUserWithoutTypedAuthorUsesOnlyRealSenderAsAuthorAndRecipient() {
        RedisMessageRelay relay = mock(RedisMessageRelay.class);
        MessagePublicationService service = service(relay);
        MessageDTO dto = message();
        dto.setSenderId(13L);
        dto.setInvokingUserId(88L);
        dto.setAuthor(null);

        afterCommit(service, dto);

        Map<?, ?> ack = captureAck(relay, 13L);
        assertEquals(ActorRef.user(13L), ack.get("author"));
        verifyNoMoreInteractions(relay);
    }

    @Test
    void unknownNullableAuthorDoesNotInventUserOrUseInvokerAsAckRecipient() {
        RedisMessageRelay relay = mock(RedisMessageRelay.class);
        MessagePublicationService service = service(relay);
        MessageDTO dto = message();
        dto.setSenderId(null);
        dto.setAuthor(null);
        dto.setInvokingUserId(22L);

        afterCommit(service, dto);

        verifyNoInteractions(relay);
    }

    private static MessagePublicationService service(RedisMessageRelay relay) {
        return new MessagePublicationService(relay, mock(RedisCacheService.class),
                mock(PresenceService.class), mock(ChatMemberRepository.class));
    }

    private static MessageDTO message() {
        MessageDTO dto = new MessageDTO();
        dto.setId(101L);
        dto.setChatId(202L);
        dto.setSequenceNumber(303L);
        dto.setClientMsgId("client-before");
        return dto;
    }

    private static void afterCommit(MessagePublicationService service, MessageDTO dto) {
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.sent(dto, true);
            TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCommit());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private static Map<?, ?> captureAck(RedisMessageRelay relay, Long recipient) {
        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(relay).sendToUser(eq(recipient), eq("/topic/user." + recipient + ".messages"), event.capture());
        assertInstanceOf(WebSocketMessage.class, event.getValue());
        Object payload = ((WebSocketMessage) event.getValue()).getPayload();
        assertInstanceOf(Map.class, payload);
        return (Map<?, ?>) payload;
    }
}
