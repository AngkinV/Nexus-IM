package com.nexus.chat.service;

import com.nexus.chat.config.ChatParticipantSchema;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.JdbcAgentParticipantRepository;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class AgentParticipantServiceTest {
    @Test
    void agentAuthorCannotResolveWithoutExplicitChatParticipantRelation() {
        ChatMemberRepository members = mock(ChatMemberRepository.class);
        ChatParticipantSchema schema = mock(ChatParticipantSchema.class);
        JdbcAgentParticipantRepository participants = mock(JdbcAgentParticipantRepository.class);
        when(participants.isParticipant(12L, "nexus-assistant")).thenReturn(false);
        AgentParticipantService service = new AgentParticipantService(members, schema);
        ReflectionTestUtils.setField(service, "participants", participants);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.requireParticipant(12L, "nexus-assistant"));

        assertEquals("error.message.agent.not.participant", failure.getMessageKey());
        verify(participants, never()).findActiveActor(anyString());
    }

    @Test
    void nonMemberCannotReadOrTouchParticipantTables() {
        ChatMemberRepository members = mock(ChatMemberRepository.class);
        ChatParticipantSchema schema = mock(ChatParticipantSchema.class);
        JdbcAgentParticipantRepository participants = mock(JdbcAgentParticipantRepository.class);
        when(members.existsByChatIdAndUserId(12L, 7L)).thenReturn(false);
        AgentParticipantService service = new AgentParticipantService(members, schema);
        ReflectionTestUtils.setField(service, "participants", participants);

        assertThrows(BusinessException.class, () -> service.listParticipantDtos(12L, 7L));
        verifyNoInteractions(participants);
        verifyNoInteractions(schema);
    }
}
