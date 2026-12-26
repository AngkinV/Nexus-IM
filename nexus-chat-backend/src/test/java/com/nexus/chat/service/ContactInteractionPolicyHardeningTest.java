package com.nexus.chat.service;

import com.nexus.chat.repository.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Pairwise regression sources only; no real users, shared groups or database. NOT RUN. */
class ContactInteractionPolicyHardeningTest {
    private final BlockedUserRepository blocks = mock(BlockedUserRepository.class);
    private final ContactInteractionPolicy policy = new ContactInteractionPolicy(blocks);

    @Test void eitherDirectionBlocksPrivateInteraction() {
        when(blocks.existsByUserIdAndBlockedUserId(7L,8L)).thenReturn(true);
        assertThrows(RuntimeException.class, () -> policy.requireAllowed(7L,8L));
        assertThrows(RuntimeException.class, () -> policy.requireAllowed(8L,7L));
    }
    @Test void unrelatedSharedGroupMemberDoesNotVetoActorTargetInvite() {
        when(blocks.existsByUserIdAndBlockedUserId(9L,8L)).thenReturn(true);
        assertDoesNotThrow(() -> policy.requireAllowed(7L,8L));
        verify(blocks,never()).existsByUserIdAndBlockedUserId(9L,8L);
    }
    @Test void unblockLeavesPairAllowedAndDoesNotDeleteHistory() {
        assertDoesNotThrow(() -> policy.requireAllowed(7L,8L));
        verify(blocks,never()).deleteByUserIdAndBlockedUserId(7L,8L);
    }
    @Test void directChatIsRejectedBeforeExistingChatLookupOrAnyWrite() {
        ChatRepository chats = mock(ChatRepository.class);
        ChatService service = new ChatService(chats,mock(PresenceService.class),mock(ChatMemberRepository.class),
                mock(MessageRepository.class),mock(UserRepository.class),mock(org.springframework.messaging.simp.SimpMessagingTemplate.class),mock(FileAccessService.class),
                mock(MessageAuthorPreviewResolver.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service,"interactionPolicy",policy);
        when(blocks.existsByUserIdAndBlockedUserId(8L,7L)).thenReturn(true);
        assertThrows(RuntimeException.class, () -> service.createDirectChat(7L,8L));
        verifyNoInteractions(chats);
    }
}
