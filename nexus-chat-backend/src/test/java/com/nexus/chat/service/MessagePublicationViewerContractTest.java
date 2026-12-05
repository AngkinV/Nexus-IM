package com.nexus.chat.service;

import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.MessageReadStatusRepository;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MessagePublicationViewerContractTest {
    @Test void senderSnapshotDoesNotLeakAndPublicationWaitsForCommit() {
        RedisMessageRelay relay = mock(RedisMessageRelay.class);
        RedisCacheService cache = mock(RedisCacheService.class);
        PresenceService presence = mock(PresenceService.class);
        ChatMemberRepository members = mock(ChatMemberRepository.class);
        MessageReadStatusRepository reads = mock(MessageReadStatusRepository.class);
        ChatMember sender = new ChatMember(); sender.setUserId(1L);
        ChatMember recipient = new ChatMember(); recipient.setUserId(2L);
        when(members.findByChatId(3L)).thenReturn(List.of(sender, recipient));
        when(reads.findByMessageId(4L)).thenReturn(List.of());
        when(presence.isUserOnline(anyLong())).thenReturn(true);
        MessagePublicationService service = new MessagePublicationService(relay, cache, presence, members);
        ReflectionTestUtils.setField(service, "reads", reads);
        MessageDTO dto = new MessageDTO(); dto.setId(4L); dto.setChatId(3L); dto.setSenderId(1L);
        dto.setSequenceNumber(1L); dto.setClientMsgId("synthetic"); dto.setIsRead(true);
        dto.setCanEdit(true); dto.setCanRecall(true); dto.setContent("full content");
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.sent(dto, false);
            verifyNoInteractions(relay);
            TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCommit());
            verify(relay).sendToUser(eq(2L), anyString(), argThat(event -> {
                if (!(event instanceof WebSocketMessage ws) || !(ws.getPayload() instanceof MessageDTO received)) return false;
                return received != dto && Boolean.FALSE.equals(received.getIsRead())
                        && Boolean.FALSE.equals(received.getCanEdit()) && "full content".equals(received.getContent());
            }));
            verify(relay, times(2)).sendToUser(eq(1L), anyString(), any());
            assertTrue(dto.getIsRead()); assertTrue(dto.getCanEdit());
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
        reset(relay);
        service.sent(dto, true);
        verify(relay, times(1)).sendToUser(eq(1L), anyString(), any());
        verifyNoMoreInteractions(relay);
    }
}
