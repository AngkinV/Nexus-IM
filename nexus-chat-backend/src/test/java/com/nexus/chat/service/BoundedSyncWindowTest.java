package com.nexus.chat.service;

import com.nexus.chat.model.*;
import com.nexus.chat.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.data.domain.Pageable;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BoundedSyncWindowTest {
    private Message message(long id, long revision) {
        Message m = new Message(); m.setId(id); m.setRevision(revision); m.setChatId(7L); return m;
    }
    @Test void sharedRevisionUsesIdTieBreakerAndOnlyTerminalPageAdvancesWatermark() {
        MessageService service = mock(MessageService.class, CALLS_REAL_METHODS);
        MessageRevisionService clock = mock(MessageRevisionService.class);
        MessageRepository repository = mock(MessageRepository.class);
        ChatMemberRepository members = mock(ChatMemberRepository.class);
        ReflectionTestUtils.setField(service, "revisions", clock);
        ReflectionTestUtils.setField(service, "messageRepository", repository);
        ReflectionTestUtils.setField(service, "chatMemberRepository", members);
        when(clock.current()).thenReturn(12L);
        ChatMember member = new ChatMember(); member.setChatId(7L);
        when(members.findByUserId(1L)).thenReturn(List.of(member));
        doAnswer(call -> { var dto = new com.nexus.chat.dto.MessageDTO(); Message m = call.getArgument(0); dto.setId(m.getId()); dto.setRevision(m.getRevision()); return dto; })
            .when(service).mapToDTO(any(Message.class), eq(1L));
        when(repository.boundedDelta(eq(List.of(7L)), eq(0L), eq(0L), eq(12L), any(Pageable.class)))
            .thenReturn(List.of(message(1, 9), message(2, 9), message(3, 9)));
        var first = service.getBoundedDelta(1L, 0, 0, null, 2);
        assertTrue(first.hasMore()); assertEquals(9, first.nextRevision()); assertEquals(2, first.nextId());
        when(repository.boundedDelta(eq(List.of(7L)), eq(9L), eq(2L), eq(12L), any(Pageable.class)))
            .thenReturn(List.of(message(3, 9)));
        var last = service.getBoundedDelta(1L, 9, 2, 12L, 2);
        assertFalse(last.hasMore()); assertEquals(12, last.nextRevision()); assertEquals(0, last.nextId());
        assertEquals(3L, last.messages().get(0).getId());
        assertThrows(IllegalArgumentException.class, () -> service.getBoundedDelta(1L, 13, 0, null, 2));
        assertThrows(IllegalArgumentException.class, () -> service.getBoundedDelta(1L, 0, 0, null, 201));
    }
    @Test void noMembershipStillClosesAtCommittedWatermarkWithoutQueryingMessages() {
        MessageService service = mock(MessageService.class, CALLS_REAL_METHODS);
        MessageRevisionService clock = mock(MessageRevisionService.class);
        MessageRepository repository = mock(MessageRepository.class);
        ReflectionTestUtils.setField(service, "revisions", clock);
        ReflectionTestUtils.setField(service, "messageRepository", repository);
        ReflectionTestUtils.setField(service, "chatMemberRepository", mock(ChatMemberRepository.class));
        when(clock.current()).thenReturn(50L);
        var result = service.getBoundedDelta(1L, 4, 0, null, 100);
        assertFalse(result.hasMore()); assertEquals(50, result.nextRevision()); assertTrue(result.chatIds().isEmpty());
        verifyNoInteractions(repository);
    }
}
