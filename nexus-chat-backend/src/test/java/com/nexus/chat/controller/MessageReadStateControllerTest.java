package com.nexus.chat.controller;

import com.nexus.chat.model.ActorRef;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.service.MessageService;
import com.nexus.chat.service.PresenceService;
import com.nexus.chat.service.RedisCacheService;
import com.nexus.chat.service.RedisMessageRelay;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** D SOURCE_ONLY / NOT RUN. Actual controller, local principal and mocked service; no HTTP server or application boot. */
class MessageReadStateControllerTest {
    private MessageService messages;
    private MessageController controller;
    private MockMvc mvc;

    @BeforeEach void fixture() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(7L, null, List.of()));
        messages = mock(MessageService.class);
        controller = new MessageController(messages, mock(ChatMemberRepository.class), mock(PresenceService.class),
                mock(RedisCacheService.class), mock(RedisMessageRelay.class));
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }
    private MessageService.ReadState state(MessageService.ReadProof proof) {
        return new MessageService.ReadState(10L, ActorRef.user(7L), 7L, proof,
                proof == MessageService.ReadProof.PROVEN ? 8L : null,
                proof == MessageService.ReadProof.PROVEN ? new MessageService.ReadBoundary(101L, 8L) : null,
                new MessageService.ReadBoundary(103L, 10L), proof == MessageService.ReadProof.PROVEN ? 2L : null,
                2L, proof == MessageService.ReadProof.PROVEN ? 0L : 1L, 2, 71L,
                proof == MessageService.ReadProof.PROVEN ? List.of() : List.of(MessageService.ReadIssue.MISSING_READ_STATUS));
    }

    @Test void ownedReadStateExposesActualUserProofAndUnknownHistoryWithoutReadOrWriteCalls() throws Exception {
        when(messages.getReadState(10L, 7L)).thenReturn(state(MessageService.ReadProof.PROVEN));
        mvc.perform(get("/api/messages/chat/10/read-state").param("userId", "7").param("sequenceNumber", "9223372036854775807"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.reader.type").value("USER"))
                .andExpect(jsonPath("$.userId").value(7)).andExpect(jsonPath("$.readWatermark").value(8))
                .andExpect(jsonPath("$.unreadCount").value(2)).andExpect(jsonPath("$.revision").value(71));
        when(messages.getReadState(10L, 7L)).thenReturn(state(MessageService.ReadProof.UNPROVABLE));
        mvc.perform(get("/api/messages/chat/10/read-state")).andExpect(status().isOk())
                .andExpect(jsonPath("$.proof").value("UNPROVABLE")).andExpect(jsonPath("$.readWatermark").isEmpty())
                .andExpect(jsonPath("$.unreadCount").isEmpty()).andExpect(jsonPath("$.issues[0]").value("MISSING_READ_STATUS"));
        verify(messages, times(2)).getReadState(10L, 7L);
        verify(messages, never()).markMessageAsRead(anyLong(), anyLong()); verify(messages, never()).markChatMessagesAsRead(anyLong(), anyLong());
        verify(messages, never()).markChatMessagesAsRead(anyLong(), anyLong(), any());
    }
    @Test void originalExplicitAllReadAndDirectSignatureRemainCompatibleWhileBoundedPutForwardsOnlyAnId() throws Exception {
        mvc.perform(put("/api/messages/chat/10/read").param("userId", "7")).andExpect(status().isOk());
        assertEquals(200, controller.markChatMessagesAsRead(10L, 7L).getStatusCode().value());
        mvc.perform(put("/api/messages/chat/10/read").param("throughMessageId", "101").param("sequenceNumber", "9223372036854775807"))
                .andExpect(status().isOk());
        verify(messages, times(2)).markChatMessagesAsRead(10L, 7L); verify(messages).markChatMessagesAsRead(10L, 7L, 101L);
        verifyNoMoreInteractions(messages);
    }
    @Test void authenticationAndForeignClaimsCannotInvokeAnyReadStateOrMutationIncludingAgentShapedReaderIds() throws Exception {
        mvc.perform(get("/api/messages/chat/10/read-state").param("userId", "8")).andExpect(status().isForbidden());
        mvc.perform(put("/api/messages/chat/10/read").param("userId", "8").param("throughMessageId", "101")).andExpect(status().isForbidden());
        mvc.perform(put("/api/messages/101/read").param("userId", "8")).andExpect(status().isForbidden());
        mvc.perform(get("/api/messages/chat/10/read-state").param("userId", "nexus-assistant")).andExpect(status().isBadRequest());
        SecurityContextHolder.clearContext();
        mvc.perform(get("/api/messages/chat/10/read-state")).andExpect(status().isUnauthorized());
        mvc.perform(put("/api/messages/chat/10/read")).andExpect(status().isUnauthorized());
        verifyNoInteractions(messages);
    }
    @Test void missingHistoryIsAControlled409NotAnEmptySuccessfulReadOrAnAutomaticallyInitializedState() throws Exception {
        MessageService.UnprovenReadState error = new MessageService.UnprovenReadState(state(MessageService.ReadProof.UNPROVABLE));
        doThrow(error).when(messages).markChatMessagesAsRead(10L, 7L, 101L);
        doThrow(error).when(messages).markMessageAsRead(101L, 7L);
        mvc.perform(put("/api/messages/chat/10/read").param("throughMessageId", "101")).andExpect(status().isConflict());
        mvc.perform(put("/api/messages/101/read")).andExpect(status().isConflict());
        verify(messages).markChatMessagesAsRead(10L, 7L, 101L); verify(messages).markMessageAsRead(101L, 7L);
        verifyNoMoreInteractions(messages);
    }
    @Test void malformedIdNeverReachesTheServiceAndServerRejectionsStayFailures() throws Exception {
        mvc.perform(put("/api/messages/chat/10/read").param("throughMessageId", "9223372036854775808")).andExpect(status().isBadRequest());
        mvc.perform(put("/api/messages/chat/10/read").param("throughMessageId", "not-a-message")).andExpect(status().isBadRequest());
        verifyNoInteractions(messages);
        doThrow(new IllegalArgumentException("Synthetic non-member-chat boundary")).when(messages).markChatMessagesAsRead(10L, 7L, Long.MAX_VALUE);
        mvc.perform(put("/api/messages/chat/10/read").param("throughMessageId", Long.toString(Long.MAX_VALUE))).andExpect(status().isBadRequest());
        verify(messages).markChatMessagesAsRead(10L, 7L, Long.MAX_VALUE);
    }
}
