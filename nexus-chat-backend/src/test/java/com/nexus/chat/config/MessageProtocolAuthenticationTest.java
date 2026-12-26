package com.nexus.chat.config;

import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.MessageProtocol;
import com.nexus.chat.model.MessageSource;
import com.nexus.chat.repository.UserSessionRepository;
import com.nexus.chat.security.JwtTokenProvider;
import com.nexus.chat.service.MessageService;
import com.nexus.chat.service.MessageSubmission;
import com.nexus.chat.service.PresenceService;
import com.nexus.chat.service.WebSocketSessionRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** SOURCE ONLY / NOT RUN. Mock authentication and STOMP frames; no service, credentials, DB or broker. */
class MessageProtocolAuthenticationTest {
    private final JwtTokenProvider jwt = mock(JwtTokenProvider.class);
    private final WebSocketSessionRegistry sessions = mock(WebSocketSessionRegistry.class);
    private final PresenceService presence = mock(PresenceService.class);
    private final UserSessionRepository logins = mock(UserSessionRepository.class);
    private final WebSocketAuthChannelInterceptor interceptor = new WebSocketAuthChannelInterceptor(jwt, sessions, presence, logins);

    @BeforeEach
    void authenticatedFixture() {
        when(jwt.validateToken("fixture-token")).thenReturn(true);
        when(jwt.getUserIdFromToken("fixture-token")).thenReturn(7L);
        when(jwt.getSessionTokenFromToken("fixture-token")).thenReturn("fixture-login");
        when(jwt.getExpirationFromToken("fixture-token")).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        when(jwt.hasCurrentSessionPolicy("fixture-token")).thenReturn(true);
        when(logins.existsBySessionToken("fixture-login")).thenReturn(true);
        when(sessions.enforced()).thenReturn(true);
        when(sessions.requiresCurrentSessionPolicy()).thenReturn(true);
        when(sessions.isSessionAuthorized(anyString())).thenReturn(true);
        doAnswer(call -> { call.<Runnable>getArgument(4).run(); return null; }).when(sessions)
                .registerAuthenticatedSession(eq(7L), anyString(), eq("fixture-login"), any(Instant.class), any(Runnable.class));
    }

    @Test
    void missingHeaderKeepsAuthenticatedUserRoutesAndCannotSubscribeTyped() {
        StompHeaderAccessor connected = connect(null);
        send(connected);
        assertEquals("7", connected.getUser().getName());
        assertEquals(MessageProtocol.LEGACY_USER, connected.getSessionAttributes().get(MessageProtocol.SESSION_PROTOCOL));
        assertDoesNotThrow(() -> send(frame(connected, "/topic/user.7.messages")));
        assertDoesNotThrow(() -> send(frame(connected, "/topic/user.7.contacts")));
        assertDoesNotThrow(() -> send(frame(connected, "/user/queue/chats")));
        assertThrows(MessageDeliveryException.class, () -> send(frame(connected, MessageProtocol.typedDestination(7L))));
        verify(presence).userConnected(7L, "transport-1");
    }

    @Test
    void typedDeclarationBindsTokenUidAndTransportWithoutTrustingNativeUserId() {
        StompHeaderAccessor connected = connect("TYPED_AUTHOR_V1");
        connected.setNativeHeader("userId", "8");
        send(connected);
        assertEquals("7", connected.getUser().getName());
        assertEquals("7", connected.getSessionAttributes().get(MessageProtocol.SESSION_USER));
        assertEquals("transport-1", connected.getSessionAttributes().get(MessageProtocol.SESSION_ID));
        assertDoesNotThrow(() -> send(frame(connected, MessageProtocol.typedDestination(7L))));
        assertDoesNotThrow(() -> send(frame(connected, MessageProtocol.legacyDestination(7L))));
        assertThrows(MessageDeliveryException.class, () -> send(frame(connected, MessageProtocol.typedDestination(8L))));
        assertThrows(MessageDeliveryException.class, () -> send(frame(connected, "/topic/user.71.messages.typed-author-v1")));
    }

    @Test
    void unknownBlankAndRepeatedConnectDeclarationsFailBeforeSessionRegistration() {
        for (String invalid : List.of("", " ", "typed_author_v1", "TYPED_AUTHOR_V2", "true")) {
            StompHeaderAccessor connected = connect(invalid);
            assertThrows(MessageDeliveryException.class, () -> send(connected));
            assertNull(connected.getUser());
        }
        StompHeaderAccessor repeated = connect("TYPED_AUTHOR_V1");
        repeated.addNativeHeader(MessageProtocol.HEADER, "LEGACY_USER");
        assertThrows(MessageDeliveryException.class, () -> send(repeated));
        verify(sessions, never()).registerAuthenticatedSession(anyLong(), anyString(), anyString(), any(), any());
        verifyNoInteractions(presence);
        assertThrows(IllegalArgumentException.class, () -> MessageProtocol.declared(List.of()));
    }

    @Test
    void nativeSubscribeHeaderCannotUpgradeLegacyOrForgeAnotherSessionBinding() {
        StompHeaderAccessor legacy = connect(null);
        send(legacy);
        StompHeaderAccessor forged = frame(legacy, MessageProtocol.typedDestination(7L));
        forged.setNativeHeader(MessageProtocol.HEADER, "TYPED_AUTHOR_V1");
        assertThrows(MessageDeliveryException.class, () -> send(forged));
        StompHeaderAccessor typed = connect("TYPED_AUTHOR_V1");
        send(typed);
        StompHeaderAccessor malformedDeclaration = frame(typed, MessageProtocol.typedDestination(7L));
        malformedDeclaration.setNativeHeader(MessageProtocol.HEADER, "UNKNOWN");
        assertThrows(MessageDeliveryException.class, () -> send(malformedDeclaration));
        StompHeaderAccessor anotherTransport = frame(typed, MessageProtocol.typedDestination(7L));
        anotherTransport.setSessionId("transport-2");
        assertThrows(MessageDeliveryException.class, () -> send(anotherTransport));
        StompHeaderAccessor anotherUser = frame(typed, MessageProtocol.typedDestination(8L));
        anotherUser.setUser(() -> "8");
        assertThrows(MessageDeliveryException.class, () -> send(anotherUser));
        StompHeaderAccessor noBinding = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
        noBinding.setSessionId("transport-1");
        noBinding.setUser(() -> "7");
        noBinding.setDestination(MessageProtocol.typedDestination(7L));
        noBinding.setLeaveMutable(true);
        assertThrows(MessageDeliveryException.class, () -> send(noBinding));
    }

    @Test
    void sameUserWildcardsCannotCaptureTypedRouteAndClientsStillCannotSendToBroker() {
        StompHeaderAccessor connected = connect("TYPED_AUTHOR_V1");
        send(connected);
        for (String destination : List.of("/topic/**", "/topic/user.*.messages", "/topic/user.7.**",
                "/topic/user.7.messages.*", "/topic/user.7.{channel}", "/user/topic/**")) {
            assertThrows(MessageDeliveryException.class, () -> send(frame(connected, destination)));
        }
        StompHeaderAccessor application = frame(connected, "/app/chat.sendMessage", StompCommand.SEND);
        assertDoesNotThrow(() -> send(application));
        assertThrows(MessageDeliveryException.class, () -> send(frame(connected, MessageProtocol.typedDestination(7L), StompCommand.SEND)));
        assertThrows(MessageDeliveryException.class, () -> send(frame(connected, "/user/8/queue/chats", StompCommand.SEND)));
    }

    @Test
    void authenticatedTransportCannotRenegotiateAndProtocolIsNotAgentWriteAuthorization() {
        StompHeaderAccessor connected = connect(null);
        send(connected);
        StompHeaderAccessor second = connect("TYPED_AUTHOR_V1");
        second.setSessionAttributes(connected.getSessionAttributes());
        assertThrows(MessageDeliveryException.class, () -> send(second));
        assertEquals(MessageProtocol.LEGACY_USER, connected.getSessionAttributes().get(MessageProtocol.SESSION_PROTOCOL));
        MessageService unchanged = mock(MessageService.class, CALLS_REAL_METHODS);
        MessageSubmission attempt = new MessageSubmission(10L, ActorRef.agent("nexus-assistant"), 7L,
                "draft", com.nexus.chat.model.Message.MessageType.text, null, "request-1", null,
                new MessageSource(MessageSource.Trigger.AGENT_CONFIRMED_REPLY, null, null, null), "TYPED_AUTHOR_V1");
        assertThrows(BusinessException.class, () -> unchanged.submit(attempt));
        MessageSubmission human = MessageSubmission.user(10L, 7L, "human edit",
                com.nexus.chat.model.Message.MessageType.text, null, "request-1", null);
        assertEquals(ActorRef.user(7L), human.author());
        assertNull(human.writeAuthorization());
    }

    @Test
    void declarationNeverReplacesJwtOrRevokedLoginPolicy() {
        StompHeaderAccessor noToken = connect("TYPED_AUTHOR_V1");
        noToken.setNativeHeader("Authorization", null);
        assertThrows(MessageDeliveryException.class, () -> send(noToken));
        when(logins.existsBySessionToken("fixture-login")).thenReturn(false);
        assertThrows(MessageDeliveryException.class, () -> send(connect("TYPED_AUTHOR_V1")));
        verify(sessions, never()).registerAuthenticatedSession(anyLong(), anyString(), anyString(), any(), any());
        verifyNoInteractions(presence);
    }

    private StompHeaderAccessor connect(String declaration) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.CONNECT);
        accessor.setSessionId("transport-1");
        accessor.setSessionAttributes(new HashMap<>());
        accessor.setNativeHeader("Authorization", "Bearer fixture-token");
        if (declaration != null) accessor.setNativeHeader(MessageProtocol.HEADER, declaration);
        accessor.setLeaveMutable(true);
        return accessor;
    }

    private StompHeaderAccessor frame(StompHeaderAccessor connected, String destination) {
        return frame(connected, destination, StompCommand.SUBSCRIBE);
    }

    private StompHeaderAccessor frame(StompHeaderAccessor connected, String destination, StompCommand command) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        accessor.setSessionId(connected.getSessionId());
        accessor.setSessionAttributes(connected.getSessionAttributes());
        accessor.setUser(connected.getUser());
        accessor.setDestination(destination);
        accessor.setLeaveMutable(true);
        return accessor;
    }

    private Message<?> send(StompHeaderAccessor accessor) {
        return interceptor.preSend(MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders()), null);
    }
}
