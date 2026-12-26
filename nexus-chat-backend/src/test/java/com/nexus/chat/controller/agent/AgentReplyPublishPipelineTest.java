package com.nexus.chat.controller.agent;

import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.agent.AgentModeBDtos;
import com.nexus.chat.exception.agent.AgentException;
import com.nexus.chat.model.Message;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.security.JwtTokenProvider;
import com.nexus.chat.service.MessageService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Only controller delegation and actor boundaries; no application or live model. */
class AgentReplyPublishPipelineTest {
    @Test void publicationUsesAuthenticatedActorAndOrdinaryPipelineWithStableRequestId() {
        Fixture f = new Fixture();
        AgentModeBDtos.ReplyPublishRequest request = request("<b>fixture draft</b>", "publish-1");
        request.setReplyToMessageId(88L);
        request.setSource("AGENT_CONFIRMED_REPLY");
        MessageDTO saved = saved("publish-1");
        when(f.pipeline.sendMessage(7L, 1L, "<b>fixture draft</b>", Message.MessageType.text,
                null, "publish-1", 88L)).thenReturn(saved);
        var response = f.controller.replyPublish(7L, request, f.http);
        var result = response.getBody().getData();
        assertEquals(91L, result.get("messageId"));
        assertEquals("publish-1", result.get("clientMsgId"));
        assertSame(saved, result.get("message"));
        assertEquals(saved.getCreatedAt().toString(), result.get("publishedAt"));
        verify(f.pipeline).sendMessage(7L, 1L, "<b>fixture draft</b>", Message.MessageType.text,
                null, "publish-1", 88L);
        verifyNoInteractions(f.rawMessages);
    }

    @Test void missingLogicalIdGetsAnIdButExistingLegacySinglePublishStillWorks() {
        Fixture f = new Fixture();
        when(f.pipeline.sendMessage(eq(7L), eq(1L), eq("fixture"), eq(Message.MessageType.text),
                isNull(), anyString(), isNull())).thenAnswer(call -> saved(call.getArgument(5)));
        var response = f.controller.replyPublish(7L, request("fixture", null), f.http);
        String id = (String) response.getBody().getData().get("clientMsgId");
        assertNotNull(id);
        assertDoesNotThrow(() -> java.util.UUID.fromString(id));
        verifyNoInteractions(f.rawMessages);
    }

    @Test void nonMemberCannotPublishAndNoRawWriteFallbackExists() {
        Fixture f = new Fixture();
        when(f.members.existsByChatIdAndUserId(7L, 1L)).thenReturn(false);
        assertThrows(AgentException.class, () -> f.controller.replyPublish(7L, request("fixture", "id"), f.http));
        verifyNoInteractions(f.pipeline, f.rawMessages);
    }

    @Test void blankDraftIsRejectedBeforePipeline() {
        Fixture f = new Fixture();
        assertThrows(AgentException.class, () -> f.controller.replyPublish(7L, request(" \n ", "id"), f.http));
        verifyNoInteractions(f.pipeline, f.rawMessages);
    }

    @Test void missingPipelineFailsClosedInsteadOfWritingRepository() {
        Fixture f = new Fixture();
        ReflectionTestUtils.setField(f.controller, "messageService", null);
        assertThrows(AgentException.class, () -> f.controller.replyPublish(7L, request("fixture", "id"), f.http));
        verifyNoInteractions(f.rawMessages);
    }

    private static AgentModeBDtos.ReplyPublishRequest request(String text, String id) {
        AgentModeBDtos.ReplyPublishRequest request = new AgentModeBDtos.ReplyPublishRequest();
        request.setDraft(text);
        request.setClientMsgId(id);
        return request;
    }
    private static MessageDTO saved(String id) {
        MessageDTO result = new MessageDTO();
        result.setId(91L);
        result.setChatId(7L);
        result.setClientMsgId(id);
        result.setCreatedAt(LocalDateTime.of(2026, 11, 29, 0, 0));
        return result;
    }
    private static class Fixture {
        final JwtTokenProvider jwt = mock(JwtTokenProvider.class);
        final ChatMemberRepository members = mock(ChatMemberRepository.class);
        final MessageRepository rawMessages = mock(MessageRepository.class);
        final MessageService pipeline = mock(MessageService.class);
        final AgentController controller = mock(AgentController.class, CALLS_REAL_METHODS);
        final MockHttpServletRequest http = new MockHttpServletRequest();
        Fixture() {
            http.addHeader("Authorization", "Bearer synthetic-token");
            when(jwt.getUserIdFromToken("synthetic-token")).thenReturn(1L);
            when(members.existsByChatIdAndUserId(7L, 1L)).thenReturn(true);
            ReflectionTestUtils.setField(controller, "jwtTokenProvider", jwt);
            ReflectionTestUtils.setField(controller, "chatMemberRepository", members);
            ReflectionTestUtils.setField(controller, "messageRepository", rawMessages);
            ReflectionTestUtils.setField(controller, "messageService", pipeline);
        }
    }
}
