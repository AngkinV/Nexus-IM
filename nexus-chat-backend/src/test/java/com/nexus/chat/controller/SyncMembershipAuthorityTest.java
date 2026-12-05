package com.nexus.chat.controller;

import com.nexus.chat.service.*;
import org.junit.jupiter.api.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SyncMembershipAuthorityTest {
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }
    @Test void initialAndChangedMembershipBootstrapOldHistoryAndRemoveUncachedAuthority() {
        SyncController controller = mock(SyncController.class, CALLS_REAL_METHODS);
        MessageService messages = mock(MessageService.class);
        ReflectionTestUtils.setField(controller, "messageService", messages);
        ReflectionTestUtils.setField(controller, "contactService", mock(ContactService.class));
        ReflectionTestUtils.setField(controller, "chatService", mock(ChatService.class));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("1", null, List.of()));
        when(messages.getBoundedDelta(1L, 100, 0, null, 2)).thenReturn(
                new MessageService.BoundedDelta(100, 100, 0, false, List.of(), List.of(7L, 9L)));
        var initial = controller.getDelta(null, "messages", 100, 0, null, 2, "").getBody();
        assertEquals(List.of(7L, 9L), initial.getBootstrapChatIds());
        assertEquals(List.of(7L, 9L), initial.getAuthoritativeChatIds());
        assertEquals(100L, initial.getRevision());
        var changed = controller.getDelta(null, "messages", 100, 0, null, 2, "7,8").getBody();
        assertEquals(List.of(9L), changed.getBootstrapChatIds());
        assertEquals(List.of(8L), changed.getRemovedChatIds());
        assertTrue(changed.isCursorReliable());
        var legacy = controller.getDelta("2026-01-01T00:00:00", "messages", 100, 0, null, 2, "").getBody();
        assertFalse(legacy.isCursorReliable());
        assertEquals(List.of(7L, 9L), legacy.getBootstrapChatIds());
    }
}
