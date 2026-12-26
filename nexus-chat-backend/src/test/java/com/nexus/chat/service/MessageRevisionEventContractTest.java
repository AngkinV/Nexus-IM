package com.nexus.chat.service;

import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageReadStatus;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.ChatRepository;
import com.nexus.chat.repository.FileUploadRepository;
import com.nexus.chat.repository.MessageDeliveryStatusRepository;
import com.nexus.chat.repository.MessageEditHistoryRepository;
import com.nexus.chat.repository.MessageReactionRepository;
import com.nexus.chat.repository.MessageReadStatusRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit contracts through real MessageService -> MessagePublicationService.
 * Only repository/clock/relay boundaries are mocked: no Spring context, database,
 * Redis, socket, or synthetic replacement event builder. Not executed in this batch.
 */
class MessageRevisionEventContractTest {
    private static final Long CHAT = 201L;
    private static final Long MESSAGE = 101L;
    private static final Long SENDER = 301L;
    private static final Long READER = 302L;
    private MessageRepository messages;
    private ChatMemberRepository members;
    private MessageReadStatusRepository reads;
    private MessageReactionRepository reactions;
    private MessageDeliveryStatusRepository deliveries;
    private MessageRevisionService revisions;
    private RedisMessageRelay relay;
    private MessageService service;
    private Message original;
    private ChatMember reader;

    @BeforeEach
    void setUp() {
        messages = mock(MessageRepository.class);
        members = mock(ChatMemberRepository.class);
        reads = mock(MessageReadStatusRepository.class);
        reactions = mock(MessageReactionRepository.class);
        deliveries = mock(MessageDeliveryStatusRepository.class);
        revisions = mock(MessageRevisionService.class);
        relay = mock(RedisMessageRelay.class);
        MessagePublicationService publication = new MessagePublicationService(relay,
                mock(RedisCacheService.class), mock(PresenceService.class), members);
        service = new MessageService(messages, mock(UserRepository.class), members, reads,
                mock(FileUploadRepository.class), mock(MessageSequenceService.class), reactions,
                deliveries, mock(MessageEditHistoryRepository.class), mock(FileAccessService.class),
                revisions, publication, mock(ChatRepository.class));
        original = new Message();
        original.setId(MESSAGE);
        original.setChatId(CHAT);
        original.setSenderId(SENDER);
        original.setMessageType(Message.MessageType.text);
        original.setContent("original");
        original.setCreatedAt(LocalDateTime.now().minusSeconds(10));
        original.setRevision(7L);
        original.setSequenceNumber(9L);
        original.setClientRequestId("revision-client");
        when(messages.findById(MESSAGE)).thenReturn(Optional.of(original));
        when(messages.save(any(Message.class))).thenAnswer(call -> call.getArgument(0, Message.class));
        when(members.existsByChatIdAndUserId(CHAT, SENDER)).thenReturn(true);
        when(members.existsByChatIdAndUserId(CHAT, READER)).thenReturn(true);
        ChatMember sender = new ChatMember();
        sender.setChatId(CHAT);
        sender.setUserId(SENDER);
        reader = new ChatMember();
        reader.setChatId(CHAT);
        reader.setUserId(READER);
        reader.setUnreadCount(3);
        when(members.findByChatId(CHAT)).thenReturn(List.of(sender, reader));
        when(members.findByChatIdAndUserId(CHAT, READER)).thenReturn(Optional.of(reader));
        when(members.lockReadMember(CHAT, READER)).thenReturn(Optional.of(reader));
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(READER, null, List.of()));
        when(reactions.findByMessageId(MESSAGE)).thenReturn(List.of());
        when(reactions.countByEmoji(MESSAGE)).thenReturn(List.of());
        // A distinctive allocated value, not the old message revision or its id.
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(7L);
        when(revisions.advance()).thenAnswer(call -> { clock.set(71L); return 71L; });
        when(revisions.current()).thenAnswer(call -> clock.get());
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void clearSynchronization() {
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void reactionMapCarriesTheAllocatedRevisionOnlyAfterCommit() {
        when(reactions.findByMessageIdAndUserIdAndEmoji(MESSAGE, READER, "👍"))
                .thenReturn(Optional.empty());
        service.toggleReaction(MESSAGE, READER, " 👍 ");
        assertEquals(Long.valueOf(71L), original.getRevision());
        verify(revisions).lock();
        verify(revisions).advance();
        for (WebSocketMessage event : commitEvents(WebSocketMessage.MessageType.MESSAGE_REACTION_UPDATED)) {
            Map<?, ?> payload = assertInstanceOf(Map.class, event.getPayload());
            assertEquals(MESSAGE, payload.get("messageId"));
            assertEquals(CHAT, payload.get("chatId"));
            assertEquals(71L, payload.get("revision"));
            assertEquals(List.of(), payload.get("reactions"));
        }
    }

    @Test
    void deliveryMapCarriesRevisionAndDuplicateDeliveryDoesNotAdvanceOrPublish() {
        when(deliveries.markDelivered(eq(MESSAGE), eq(READER), any(LocalDateTime.class))).thenReturn(1, 0);
        assertTrue(service.markMessageDelivered(MESSAGE, READER));
        assertFalse(service.markMessageDelivered(MESSAGE, READER));
        assertEquals(Long.valueOf(71L), original.getRevision());
        verify(revisions, times(1)).advance();
        for (WebSocketMessage event : commitEvents(WebSocketMessage.MessageType.MESSAGE_DELIVERED)) {
            Map<?, ?> payload = assertInstanceOf(Map.class, event.getPayload());
            assertEquals(MESSAGE, payload.get("messageId"));
            assertEquals(CHAT, payload.get("chatId"));
            assertEquals(READER, payload.get("userId"));
            assertEquals(71L, payload.get("revision"));
        }
    }

    @Test
    void individualReadMapUsesTheSameRevisionAsTheMessageAndRetainsUnreadSemantics() {
        MessageReadStatus status = new MessageReadStatus();
        status.setMessageId(MESSAGE);
        status.setUserId(READER);
        status.setIsRead(false);
        when(reads.findByMessageIdAndUserId(MESSAGE, READER)).thenReturn(Optional.of(status));
        readEvidence(List.of(original, future(102L, 10L), future(103L, 11L)), status, unread(102L), unread(103L));
        service.markMessageAsRead(MESSAGE, READER);
        service.markMessageAsRead(MESSAGE, READER); // Already read: no second revision or event.
        assertTrue(status.getIsRead());
        assertNotNull(status.getReadAt());
        assertEquals(2, reader.getUnreadCount());
        assertEquals(Long.valueOf(71L), original.getRevision());
        verify(revisions, times(1)).advance();
        verify(reads, times(1)).save(status);
        for (WebSocketMessage event : commitEvents(WebSocketMessage.MessageType.MESSAGE_READ)) {
            Map<?, ?> payload = assertInstanceOf(Map.class, event.getPayload());
            assertEquals(MESSAGE, payload.get("messageId"));
            assertEquals(CHAT, payload.get("chatId"));
            assertEquals(READER, payload.get("userId"));
            assertEquals(71L, payload.get("revision"));
        }
    }

    @Test
    void allReadMapCarriesTheSharedAllocatedRevisionForTheChangedChat() {
        Message second = new Message();
        second.setId(102L);
        second.setChatId(CHAT);
        second.setRevision(8L);
        second.setSequenceNumber(10L);
        second.setSenderId(SENDER);
        readEvidence(List.of(original, second), unread(MESSAGE), unread(102L));
        when(messages.findByChatIdOrderByCreatedAtAsc(CHAT)).thenReturn(List.of(original, second));
        service.markChatMessagesAsRead(CHAT, READER);
        assertEquals(Long.valueOf(71L), original.getRevision());
        assertEquals(Long.valueOf(71L), second.getRevision());
        verify(members).save(reader);
        assertEquals(0, reader.getUnreadCount());
        verify(members, never()).resetUnreadCount(CHAT, READER);
        verify(revisions).advance();
        for (WebSocketMessage event : commitEvents(WebSocketMessage.MessageType.MESSAGE_READ)) {
            Map<?, ?> payload = assertInstanceOf(Map.class, event.getPayload());
            assertEquals("all", payload.get("messageId"));
            assertEquals(CHAT, payload.get("chatId"));
            assertEquals(READER, payload.get("userId"));
            assertEquals(71L, payload.get("revision"));
        }
    }

    @Test
    void unchangedAllReadDoesNotInventARevisionOrAnEvent() {
        MessageReadStatus already = unread(MESSAGE); already.setIsRead(true);
        reader.setUnreadCount(0);
        readEvidence(List.of(original), already);
        service.markChatMessagesAsRead(CHAT, READER);
        assertEquals(Long.valueOf(7L), original.getRevision());
        verify(revisions, never()).advance();
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
        verifyNoInteractions(relay);
    }

    @Test
    void editDtoRetainsAllocatedRevisionAuthorSequenceAndCreationTime() {
        LocalDateTime createdAt = original.getCreatedAt();
        MessageDTO dto = service.editMessage(MESSAGE, SENDER, "edited");
        assertEquals(Long.valueOf(71L), dto.getRevision());
        assertEquals(ActorRef.user(SENDER), dto.getAuthor());
        assertEquals(Long.valueOf(9L), dto.getSequenceNumber());
        assertEquals(createdAt, dto.getCreatedAt());
        for (WebSocketMessage event : commitEvents(WebSocketMessage.MessageType.MESSAGE_EDITED)) {
            MessageDTO payload = assertInstanceOf(MessageDTO.class, event.getPayload());
            assertSame(dto, payload);
            assertEquals(Long.valueOf(71L), payload.getRevision());
            assertEquals("edited", payload.getContent());
            assertTrue(payload.getIsEdited());
        }
    }

    @Test
    void recallDtoRetainsAllocatedRevisionAndOriginalCreationTime() {
        LocalDateTime createdAt = original.getCreatedAt();
        MessageDTO dto = service.recallMessage(MESSAGE, SENDER);
        assertEquals(Long.valueOf(71L), original.getRevision());
        assertEquals(createdAt, dto.getCreatedAt());
        for (WebSocketMessage event : commitEvents(WebSocketMessage.MessageType.MESSAGE_RECALLED)) {
            MessageDTO payload = assertInstanceOf(MessageDTO.class, event.getPayload());
            assertEquals(Long.valueOf(71L), payload.getRevision());
            assertEquals(ActorRef.user(SENDER), payload.getAuthor());
            assertTrue(payload.getIsRecalled());
            assertEquals("", payload.getContent());
            assertEquals(createdAt, payload.getCreatedAt());
        }
    }

    @Test
    void allocatedDeliveryEventStillDoesNotPublishOnRollback() {
        when(deliveries.markDelivered(eq(MESSAGE), eq(READER), any(LocalDateTime.class))).thenReturn(1);
        assertTrue(service.markMessageDelivered(MESSAGE, READER));
        verifyNoInteractions(relay);
        assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size());
        TransactionSynchronizationManager.getSynchronizations().forEach(callback ->
                callback.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        verifyNoInteractions(relay);
    }

    // D SOURCE_ONLY / NOT RUN: real service and original afterCommit publication; synthetic repository rows only.
    private Message future(Long id, Long sequence) {
        Message row = new Message(); row.setId(id); row.setChatId(CHAT); row.setSenderId(SENDER);
        row.setSequenceNumber(sequence); row.setRevision(8L); return row;
    }
    private MessageReadStatus unread(Long id) {
        MessageReadStatus status = new MessageReadStatus(); status.setId(id + 1000); status.setMessageId(id);
        status.setUserId(READER); status.setIsRead(false); return status;
    }
    private void readEvidence(List<Message> rows, MessageReadStatus... statuses) {
        Map<Long, MessageReadStatus> state = new java.util.HashMap<>();
        for (Message row : rows) when(messages.findById(row.getId())).thenReturn(Optional.of(row));
        for (MessageReadStatus status : statuses) { if (status.getId() == null) status.setId(status.getMessageId() + 1000); state.put(status.getMessageId(), status); }
        when(messages.readFacts(CHAT, READER)).thenAnswer(call -> rows.stream().map(row -> {
            MessageReadStatus status = state.get(row.getId());
            MessageRepository.ReadFact fact = mock(MessageRepository.ReadFact.class);
            when(fact.getMessageId()).thenReturn(row.getId()); when(fact.getSequenceNumber()).thenReturn(row.getSequenceNumber());
            when(fact.getSenderId()).thenReturn(row.getSenderId());
            when(fact.getReadStatusId()).thenReturn(status == null ? null : status.getId()); when(fact.getIsRead()).thenReturn(status == null ? null : status.getIsRead());
            return fact;
        }).toList());
        when(messages.findAllById(any())).thenAnswer(call -> {
            java.util.Collection<Long> ids = call.getArgument(0); return rows.stream().filter(row -> ids.contains(row.getId())).toList();
        });
        when(reads.markSelectedAsRead(eq(CHAT), eq(READER), anyList(), any(LocalDateTime.class))).thenAnswer(call -> {
            List<Long> ids = call.getArgument(2); int changed = 0;
            for (Long id : ids) { MessageReadStatus status = state.get(id); if (status != null && Boolean.FALSE.equals(status.getIsRead())) {
                status.setIsRead(true); status.setReadAt(call.getArgument(3)); ++changed;
            } } return changed;
        });
        for (MessageReadStatus status : statuses) when(reads.findByMessageIdAndUserId(status.getMessageId(), READER)).thenReturn(Optional.of(status));
    }

    @Test void nullAgentSenderIsUnreadForEveryRealHumanAndSingleReadUsesOnlyTheOriginalUserStatus() {
        original.setSenderId(null); MessageReadStatus agent = unread(MESSAGE);
        readEvidence(List.of(original, future(102L, 10L), future(103L, 11L)), agent, unread(102L), unread(103L));
        MessageService.ReadState before = service.getReadState(CHAT, READER);
        assertEquals(MessageService.ReadProof.PROVEN, before.proof()); assertEquals(3L, before.unreadCount()); assertEquals(0L, before.readWatermark());
        service.markMessageAsRead(MESSAGE, READER); service.markMessageAsRead(MESSAGE, READER);
        assertTrue(agent.getIsRead()); assertEquals(READER, agent.getUserId()); assertEquals(2, reader.getUnreadCount());
        verify(reads, times(1)).save(agent); verify(revisions, times(1)).advance(); verify(members, times(1)).save(reader);
        for (WebSocketMessage event : commitEvents(WebSocketMessage.MessageType.MESSAGE_READ)) {
            Map<?, ?> data = (Map<?, ?>) event.getPayload(); assertEquals(ActorRef.user(READER), data.get("reader"));
            MessageService.ReadState state = assertInstanceOf(MessageService.ReadState.class, data.get("state"));
            assertEquals(9L, state.readWatermark()); assertEquals(2L, state.unreadCount()); assertEquals(71L, data.get("revision"));
        }
    }
    @Test void boundedReadUsesTheActualSequenceIdBoundaryAndLeavesFutureUnreadAndItsRevisionUntouchedOnRetry() {
        Message middle = future(102L, 10L), later = future(103L, 11L); original.setSenderId(null);
        MessageReadStatus first = unread(MESSAGE), second = unread(102L), third = unread(103L);
        readEvidence(List.of(original, middle, later), first, second, third);
        MessageService.ReadState state = service.markChatMessagesAsRead(CHAT, READER, MESSAGE);
        assertEquals(9L, state.readWatermark()); assertEquals(2L, state.unreadCount()); assertTrue(first.getIsRead());
        assertFalse(second.getIsRead()); assertFalse(third.getIsRead()); assertEquals(8L, later.getRevision()); assertEquals(8L, middle.getRevision());
        assertEquals(state.unreadCount(), service.markChatMessagesAsRead(CHAT, READER, MESSAGE).unreadCount());
        verify(revisions, times(1)).advance(); verify(reads, times(1)).markSelectedAsRead(eq(CHAT), eq(READER), eq(List.of(MESSAGE)), any());
        verify(members, times(1)).save(reader); verify(members, never()).resetUnreadCount(anyLong(), anyLong());
        for (WebSocketMessage event : commitEvents(WebSocketMessage.MessageType.MESSAGE_READ)) {
            Map<?, ?> data = (Map<?, ?>) event.getPayload(); assertEquals(MessageService.ReadMode.THROUGH_MESSAGE, data.get("readMode"));
            assertEquals(new MessageService.ReadBoundary(MESSAGE, 9L), data.get("boundary")); assertEquals(2L, data.get("unreadCount"));
        }
    }
    @Test void explicitFullReadIncludesNullAgentRowsAndPreservesTheUsersOwnImplicitReadAndRevision() {
        original.setSenderId(null); Message agent = future(102L, 10L), own = future(103L, 11L);
        agent.setSenderId(null); own.setSenderId(READER); reader.setUnreadCount(2);
        MessageReadStatus first = unread(MESSAGE), second = unread(102L); readEvidence(List.of(original, agent, own), first, second);
        service.markChatMessagesAsRead(CHAT, READER); service.markChatMessagesAsRead(CHAT, READER);
        assertTrue(first.getIsRead()); assertTrue(second.getIsRead()); assertEquals(READER, first.getUserId()); assertEquals(READER, second.getUserId());
        assertEquals(0, reader.getUnreadCount()); assertEquals(8L, own.getRevision()); assertEquals(71L, agent.getRevision());
        assertEquals(11L, service.getReadState(CHAT, READER).readWatermark());
        verify(reads, times(1)).markSelectedAsRead(eq(CHAT), eq(READER), eq(List.of(MESSAGE, 102L)), any());
        verify(reads, never()).save(any()); verify(revisions, times(1)).advance(); verify(members, times(1)).save(reader);
        for (WebSocketMessage event : commitEvents(WebSocketMessage.MessageType.MESSAGE_READ)) {
            Map<?, ?> data = (Map<?, ?>) event.getPayload(); assertEquals("all", data.get("messageId"));
            assertEquals(new MessageService.ReadBoundary(103L, 11L), data.get("boundary")); assertEquals(0L, data.get("unreadCount"));
        }
    }
    @Test void aLaterSingleReadCannotPretendEarlierOrEqualSequenceMessagesWereRead() {
        Message same = future(102L, 9L), later = future(103L, 10L); MessageReadStatus a = unread(MESSAGE), b = unread(102L), c = unread(103L);
        readEvidence(List.of(original, same, later), a, b, c);
        service.markMessageAsRead(103L, READER); // Service first checks the actual member message.
        MessageService.ReadState state = service.getReadState(CHAT, READER);
        assertTrue(c.getIsRead()); assertFalse(a.getIsRead()); assertFalse(b.getIsRead());
        assertEquals(0L, state.readWatermark()); assertNull(state.readThrough()); assertEquals(2L, state.unreadCount());
        assertEquals(7L, original.getRevision()); assertEquals(8L, same.getRevision()); assertEquals(71L, later.getRevision());
        verify(revisions, times(1)).advance(); verifyNoInteractions(relay);
    }
    @Test void aPartialEqualSequenceBoundaryCannotAdvanceTheSequenceWatermarkPastAnUnreadSibling() {
        Message sibling = future(102L, 9L); reader.setUnreadCount(2);
        MessageReadStatus a = unread(MESSAGE), b = unread(102L); readEvidence(List.of(original, sibling), a, b);
        MessageService.ReadState partial = service.markChatMessagesAsRead(CHAT, READER, MESSAGE);
        assertTrue(a.getIsRead()); assertFalse(b.getIsRead()); assertEquals(0L, partial.readWatermark()); assertEquals(1L, partial.unreadCount());
        assertEquals(8L, sibling.getRevision()); verify(revisions, times(1)).advance(); verifyNoInteractions(relay);
    }
    @Test void realReadChangesReconcileAnOldWrongCounterFromExactStatusesRatherThanBlindResetOrDecrement() {
        reader.setUnreadCount(0); original.setSenderId(null);
        readEvidence(List.of(original, future(102L, 10L), future(103L, 11L)), unread(MESSAGE), unread(102L), unread(103L));
        MessageService.ReadState before = service.getReadState(CHAT, READER);
        assertEquals(MessageService.ReadProof.UNPROVABLE, before.proof()); assertNull(before.readWatermark());
        assertEquals(List.of(MessageService.ReadIssue.UNREAD_COUNT_MISMATCH), before.issues()); assertEquals(3L, before.unreadCount());
        MessageService.ReadState after = service.markChatMessagesAsRead(CHAT, READER, MESSAGE);
        assertEquals(MessageService.ReadProof.PROVEN, after.proof()); assertEquals(2L, after.unreadCount()); assertEquals(2, reader.getUnreadCount());
        verify(members, never()).resetUnreadCount(anyLong(), anyLong()); verifyNoInteractions(relay);
    }
    @Test void incompleteLegacyFactsAreExplicitlyUnprovableAndNeverInitializeStatusesOrClearCounts() {
        for (String missing : List.of("sequence", "status", "flag")) {
            original.setSequenceNumber(missing.equals("sequence") ? null : 9L);
            MessageReadStatus status = unread(MESSAGE); if (missing.equals("flag")) status.setIsRead(null);
            readEvidence(List.of(original), missing.equals("status") ? new MessageReadStatus[0] : new MessageReadStatus[]{status});
            MessageService.ReadState state = service.getReadState(CHAT, READER);
            assertEquals(MessageService.ReadProof.UNPROVABLE, state.proof()); assertNull(state.readWatermark());
            assertThrows(MessageService.UnprovenReadState.class, () -> service.markChatMessagesAsRead(CHAT, READER, MESSAGE));
            assertThrows(MessageService.UnprovenReadState.class, () -> service.markChatMessagesAsRead(CHAT, READER));
            assertThrows(MessageService.UnprovenReadState.class, () -> service.markMessageAsRead(MESSAGE, READER));
            assertFalse(Boolean.TRUE.equals(status.getIsRead())); assertEquals(3, reader.getUnreadCount());
        }
        verify(reads, never()).save(any()); verify(reads, never()).markSelectedAsRead(any(), any(), anyList(), any());
        verify(messages, never()).saveAll(any()); verify(members, never()).save(any()); verify(revisions, never()).advance();
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty()); verifyNoInteractions(relay);
    }
    @Test void mismatchedCounterWithoutAReadChangeDoesNotInventInitializationOrARepairEvent() {
        MessageReadStatus status = unread(MESSAGE); status.setIsRead(true); readEvidence(List.of(original), status);
        assertNull(service.getReadState(CHAT, READER).readWatermark());
        assertThrows(MessageService.UnprovenReadState.class, () -> service.markChatMessagesAsRead(CHAT, READER));
        assertEquals(3, reader.getUnreadCount()); verify(members, never()).save(any()); verify(revisions, never()).advance();
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty()); verifyNoInteractions(relay);
    }
    @Test void userSelfStillNeedsMembershipButHasImplicitReadAndNoHumanAgentReaderOrCounterSideEffect() {
        original.setSenderId(READER); original.setSequenceNumber(null); readEvidence(List.of(original));
        service.markMessageAsRead(MESSAGE, READER);
        verify(reads, never()).save(any()); verify(revisions, never()).advance(); verify(members, never()).save(any());
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty()); verifyNoInteractions(relay);
    }
    @Test void nonMemberForeignClaimCrossChatFutureOrBadBoundariesNeverAdvanceOrWrite() {
        readEvidence(List.of(original), unread(MESSAGE));
        Message foreign = future(104L, 12L); foreign.setChatId(999L);
        when(messages.findById(104L)).thenReturn(Optional.of(foreign)); // A real other-chat row is NOT in this chat's readFacts.
        for (Long boundary : List.of(-1L, 0L, 104L, 999L, Long.MAX_VALUE)) assertThrows(RuntimeException.class, () -> service.markChatMessagesAsRead(CHAT, READER, boundary));
        when(members.lockReadMember(999L, READER)).thenReturn(Optional.empty());
        assertThrows(RuntimeException.class, () -> service.markChatMessagesAsRead(999L, READER, MESSAGE));
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> service.getReadState(CHAT, SENDER));
        when(members.lockReadMember(CHAT, READER)).thenReturn(Optional.empty());
        assertThrows(RuntimeException.class, () -> service.markChatMessagesAsRead(CHAT, READER));
        verify(reads, never()).save(any()); verify(reads, never()).markSelectedAsRead(any(), any(), anyList(), any());
        verify(messages, never()).saveAll(any()); verify(members, never()).save(any()); verify(revisions, never()).advance();
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty()); verifyNoInteractions(relay);
    }
    @Test void readPublicationRemainsAfterCommitOnlyAndARepositoryFailureCannotRegisterAnEvent() {
        readEvidence(List.of(original), unread(MESSAGE)); reader.setUnreadCount(1);
        service.markChatMessagesAsRead(CHAT, READER, MESSAGE);
        assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size()); verifyNoInteractions(relay);
        TransactionSynchronizationManager.getSynchronizations().forEach(callback -> callback.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        verifyNoInteractions(relay); // Synthetic synchronization boundary only; no claim of a real JPA/clock rollback.
        TransactionSynchronizationManager.clearSynchronization(); TransactionSynchronizationManager.initSynchronization();
        readEvidence(List.of(original), unread(MESSAGE));
        when(reads.markSelectedAsRead(eq(CHAT), eq(READER), anyList(), any())).thenThrow(new IllegalStateException("synthetic write failure"));
        assertThrows(IllegalStateException.class, () -> service.markChatMessagesAsRead(CHAT, READER, MESSAGE));
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty()); verifyNoInteractions(relay);
    }

    // Transport SOURCE_ONLY / NOT RUN: the REAL CONNECT interceptor creates the principal/binding; JWT/session boundaries are synthetic mocks.
    private org.springframework.messaging.simp.stomp.StompHeaderAccessor authenticatedReadFrame(com.nexus.chat.model.MessageProtocol protocol) {
        var jwt = mock(com.nexus.chat.security.JwtTokenProvider.class);
        when(jwt.validateToken("synthetic-connect-token")).thenReturn(true);
        when(jwt.getUserIdFromToken("synthetic-connect-token")).thenReturn(READER);
        var registry = mock(WebSocketSessionRegistry.class);
        var auth = new com.nexus.chat.config.WebSocketAuthChannelInterceptor(jwt, registry, mock(PresenceService.class),
                mock(com.nexus.chat.repository.UserSessionRepository.class));
        var connect = org.springframework.messaging.simp.stomp.StompHeaderAccessor.create(org.springframework.messaging.simp.stomp.StompCommand.CONNECT);
        connect.setSessionId("read-connect-session"); connect.setNativeHeader("Authorization", "Bearer synthetic-connect-token");
        if (protocol != com.nexus.chat.model.MessageProtocol.LEGACY_USER) connect.setNativeHeader(com.nexus.chat.model.MessageProtocol.HEADER, protocol.name());
        connect.setLeaveMutable(true);
        auth.preSend(org.springframework.messaging.support.MessageBuilder.createMessage(new byte[0], connect.getMessageHeaders()), null);
        assertNotNull(connect.getUser()); assertEquals(READER.toString(), connect.getUser().getName());
        var send = org.springframework.messaging.simp.stomp.StompHeaderAccessor.create(org.springframework.messaging.simp.stomp.StompCommand.SEND);
        send.setSessionId(connect.getSessionId()); send.setSessionAttributes(connect.getSessionAttributes()); send.setUser(connect.getUser());
        send.setDestination("/app/message.read"); send.setLeaveMutable(true);
        auth.preSend(org.springframework.messaging.support.MessageBuilder.createMessage(new byte[0], send.getMessageHeaders()), null);
        return send;
    }
    private com.nexus.chat.websocket.WebSocketController readController() {
        return new com.nexus.chat.websocket.WebSocketController(mock(org.springframework.messaging.simp.SimpMessagingTemplate.class), service,
                mock(UserService.class), mock(ContactService.class), mock(GroupService.class), members, mock(PresenceService.class),
                mock(RedisCacheService.class), relay);
    }
    @Test void authenticatedStompUserSingleReadUsesTheSameServiceAndAfterCommitPipelineWithoutAnHttpContext() {
        MessageReadStatus status = unread(MESSAGE);
        readEvidence(List.of(original, future(102L, 10L), future(103L, 11L)), status, unread(102L), unread(103L));
        var frame = authenticatedReadFrame(com.nexus.chat.model.MessageProtocol.LEGACY_USER);
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
        readController().messageRead(Map.of("chatId", CHAT, "messageId", MESSAGE, "userId", READER), frame.getUser(), frame);
        assertTrue(status.getIsRead()); assertEquals(2, reader.getUnreadCount()); assertEquals(71L, original.getRevision());
        assertNull(org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication());
        verify(revisions, times(1)).advance(); verify(reads, times(1)).save(status);
        for (WebSocketMessage event : commitEvents(WebSocketMessage.MessageType.MESSAGE_READ)) {
            Map<?, ?> data = (Map<?, ?>) event.getPayload(); assertEquals(READER, data.get("userId"));
            assertEquals(ActorRef.user(READER), data.get("reader")); assertEquals(MessageService.ReadMode.SINGLE_MESSAGE, data.get("readMode"));
            assertEquals(2L, data.get("unreadCount"));
        }
    }
    @Test void authenticatedStompExplicitAllNullAgentReadAndUserSelfRemainValidWithoutHttpIdentityOrASecondPipeline() {
        original.setSenderId(null); Message next = future(102L, 10L), own = future(103L, 11L); next.setSenderId(null); own.setSenderId(READER);
        reader.setUnreadCount(2); MessageReadStatus first = unread(MESSAGE), second = unread(102L);
        readEvidence(List.of(original, next, own), first, second);
        var frame = authenticatedReadFrame(com.nexus.chat.model.MessageProtocol.TYPED_AUTHOR_V1);
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
        var controller = readController();
        controller.messageRead(Map.of("chatId", CHAT), frame.getUser(), frame);
        controller.messageRead(Map.of("chatId", CHAT), frame.getUser(), frame);
        controller.messageRead(Map.of("chatId", CHAT, "messageId", 103L), frame.getUser(), frame);
        assertTrue(first.getIsRead()); assertTrue(second.getIsRead()); assertEquals(READER, first.getUserId()); assertEquals(READER, second.getUserId());
        assertEquals(0, reader.getUnreadCount()); assertEquals(8L, own.getRevision()); assertEquals(71L, next.getRevision());
        assertNull(org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication());
        verify(revisions, times(1)).advance(); verify(reads, never()).save(any()); verify(members, times(1)).save(reader);
        for (WebSocketMessage event : commitEvents(WebSocketMessage.MessageType.MESSAGE_READ)) {
            Map<?, ?> data = (Map<?, ?>) event.getPayload(); assertEquals(ActorRef.user(READER), data.get("reader"));
            assertEquals(MessageService.ReadMode.ALL_MESSAGES, data.get("readMode")); assertEquals(new MessageService.ReadBoundary(103L, 11L), data.get("boundary"));
        }
    }
    @Test void stompMissingWrongPrincipalBindingPayloadMemberOrChatCannotWriteEvenWithoutAnHttpContext() {
        MessageReadStatus status = unread(MESSAGE); reader.setUnreadCount(1); readEvidence(List.of(original), status);
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
        var controller = readController();
        for (String fault : List.of("payload", "principal", "header-user", "noncanonical", "agent-principal", "no-attributes", "empty-binding",
                "binding-user", "binding-session", "binding-protocol", "no-headers", "no-principal", "non-member", "wrong-chat", "bad-id")) {
            var frame = authenticatedReadFrame(com.nexus.chat.model.MessageProtocol.LEGACY_USER);
            java.security.Principal principal = frame.getUser();
            Map<String, Object> payload = new java.util.HashMap<>(Map.of("chatId", CHAT, "messageId", MESSAGE));
            when(members.lockReadMember(CHAT, READER)).thenReturn(Optional.of(reader));
            switch (fault) {
                case "payload" -> payload.put("userId", SENDER);
                case "principal" -> principal = () -> READER.toString(); // Same UID text, not this authenticated frame's principal object.
                case "header-user" -> frame.setUser(() -> SENDER.toString());
                case "noncanonical" -> { principal = () -> "0" + READER; frame.setUser(principal); }
                case "agent-principal" -> { principal = () -> "nexus-assistant"; frame.setUser(principal); }
                case "no-attributes" -> frame.setSessionAttributes(null);
                case "empty-binding" -> frame.setSessionAttributes(new java.util.HashMap<>());
                case "binding-user" -> frame.getSessionAttributes().put(com.nexus.chat.model.MessageProtocol.SESSION_USER, SENDER.toString());
                case "binding-session" -> frame.setSessionId("different-connect-session");
                case "binding-protocol" -> frame.getSessionAttributes().put(com.nexus.chat.model.MessageProtocol.SESSION_PROTOCOL, "LEGACY_USER");
                case "no-principal" -> principal = null;
                case "non-member" -> when(members.lockReadMember(CHAT, READER)).thenReturn(Optional.empty());
                case "wrong-chat" -> payload.put("chatId", 999L);
                case "bad-id" -> payload.put("messageId", 0L);
            }
            controller.messageRead(payload, principal, fault.equals("no-headers") ? null : frame);
            assertFalse(status.getIsRead(), fault); assertEquals(1, reader.getUnreadCount(), fault); assertEquals(7L, original.getRevision(), fault);
        }
        controller.messageRead(Map.of("chatId", CHAT), () -> READER.toString()); // Old direct adapter has no binding and must fail closed.
        verify(revisions, never()).advance(); verify(reads, never()).save(any()); verify(reads, never()).markSelectedAsRead(any(), any(), anyList(), any());
        verify(messages, never()).saveAll(any()); verify(members, never()).save(any());
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty()); verifyNoInteractions(relay);
    }
    @Test void actualHttpControllerStillUsesJwtAndTheSameReadPipelineWithTheOriginalVoidReply() {
        MessageReadStatus status = unread(MESSAGE);
        readEvidence(List.of(original, future(102L, 10L), future(103L, 11L)), status, unread(102L), unread(103L));
        var http = new com.nexus.chat.controller.MessageController(service, members, mock(PresenceService.class), mock(RedisCacheService.class), relay);
        assertEquals(200, http.markMessageAsRead(MESSAGE, READER).getStatusCode().value());
        assertTrue(status.getIsRead()); assertEquals(2, reader.getUnreadCount()); verify(revisions, times(1)).advance();
        for (WebSocketMessage event : commitEvents(WebSocketMessage.MessageType.MESSAGE_READ)) {
            Map<?, ?> data = (Map<?, ?>) event.getPayload(); assertEquals(ActorRef.user(READER), data.get("reader")); assertEquals(MESSAGE, data.get("messageId"));
        }
    }
    @Test void actualHttpReadServicesStillRequireLongJwtPrincipalAndRejectForeignClaimsWith401And403() {
        var http = new com.nexus.chat.controller.MessageController(service, members, mock(PresenceService.class), mock(RedisCacheService.class), relay);
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
        assertEquals(401, assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> http.getReadState(CHAT, READER)).getStatusCode().value());
        assertEquals(401, assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> http.markMessageAsRead(MESSAGE, READER)).getStatusCode().value());
        assertEquals(401, assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> http.markChatMessagesAsRead(CHAT, READER)).getStatusCode().value());
        for (Runnable read : List.<Runnable>of(() -> service.getReadState(CHAT, READER), () -> service.markMessageAsRead(MESSAGE, READER),
                () -> service.markChatMessagesAsRead(CHAT, READER), () -> service.markChatMessagesAsRead(CHAT, READER, MESSAGE))) {
            assertEquals(401, assertThrows(org.springframework.web.server.ResponseStatusException.class, read::run).getStatusCode().value());
        }
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(READER.toString(), null, List.of()));
        assertEquals(401, assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> service.getReadState(CHAT, READER)).getStatusCode().value());
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(SENDER, null, List.of()));
        assertEquals(403, assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> http.getReadState(CHAT, READER)).getStatusCode().value());
        assertEquals(403, assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> http.markMessageAsRead(MESSAGE, READER)).getStatusCode().value());
        assertEquals(403, assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> http.markChatMessagesAsRead(CHAT, READER, MESSAGE)).getStatusCode().value());
        for (Runnable read : List.<Runnable>of(() -> service.getReadState(CHAT, READER), () -> service.markMessageAsRead(MESSAGE, READER),
                () -> service.markChatMessagesAsRead(CHAT, READER), () -> service.markChatMessagesAsRead(CHAT, READER, MESSAGE))) {
            assertEquals(403, assertThrows(org.springframework.web.server.ResponseStatusException.class, read::run).getStatusCode().value());
        }
        verify(revisions, never()).lock(); verify(revisions, never()).advance(); verifyNoInteractions(messages, reads, relay);
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
    }

    private List<WebSocketMessage> commitEvents(WebSocketMessage.MessageType type) {
        verifyNoInteractions(relay);
        assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size());
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        ArgumentCaptor<WebSocketMessage> events = ArgumentCaptor.forClass(WebSocketMessage.class);
        verify(relay, times(2)).sendToUser(anyLong(), anyString(), events.capture());
        verify(relay).sendToUser(eq(SENDER), eq("/topic/user.301.messages"), any(WebSocketMessage.class));
        verify(relay).sendToUser(eq(READER), eq("/topic/user.302.messages"), any(WebSocketMessage.class));
        assertTrue(events.getAllValues().stream().allMatch(event -> event.getType() == type));
        return events.getAllValues();
    }
}
