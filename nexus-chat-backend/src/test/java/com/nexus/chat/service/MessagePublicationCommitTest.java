package com.nexus.chat.service;

import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.repository.ChatMemberRepository;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.List;
import static org.mockito.Mockito.*;

class MessagePublicationCommitTest {
    @Test
    void acknowledgementWaitsForCommitAndRollbackDoesNotPublish() {
        RedisMessageRelay relay = mock(RedisMessageRelay.class);
        ChatMemberRepository members = mock(ChatMemberRepository.class);
        when(members.findByChatId(2L)).thenReturn(List.of());
        MessagePublicationService service = new MessagePublicationService(relay,
                mock(RedisCacheService.class), mock(PresenceService.class), members);
        MessageDTO dto = new MessageDTO();
        dto.setId(1L); dto.setChatId(2L); dto.setSenderId(3L); dto.setSequenceNumber(4L);
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.sent(dto, true);
            verifyNoInteractions(relay);
            for (TransactionSynchronization callback : TransactionSynchronizationManager.getSynchronizations()) {
                callback.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            }
            verifyNoInteractions(relay);
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.sent(dto, true);
            verifyNoInteractions(relay);
            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
            verify(relay).sendToUser(eq(3L), eq("/topic/user.3.messages"), any());
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
    }
}
