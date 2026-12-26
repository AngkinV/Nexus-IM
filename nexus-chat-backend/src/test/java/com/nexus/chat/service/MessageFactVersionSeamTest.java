package com.nexus.chat.service;

import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.model.*;
import com.nexus.chat.repository.*;
import com.nexus.chat.repository.agent.WorkbenchStateRepository;
import com.nexus.chat.service.agent.workbench.WorkbenchFactVersionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** SOURCE_ONLY / NOT RUN. Real submit/edit/recall/fact/publication owners, mocked repositories and clock.
 * Transaction markers/callbacks are synthetic: no claim of JPA/MySQL execution or rollback here.
 * The existing AgentMessageSubmitPipelineTest separately exercises the JDBC transaction boundary.
 */
class MessageFactVersionSeamTest {
    private static final Long CHAT = 10L, USER = 7L, OTHER = 8L, MESSAGE = 91L, SENT = 92L;
    private static final String CLIENT = "fact-seam-request";
    private final MessageRepository messages = mock(MessageRepository.class);
    private final ChatMemberRepository members = mock(ChatMemberRepository.class);
    private final MessageReadStatusRepository reads = mock(MessageReadStatusRepository.class);
    private final MessageDeliveryStatusRepository deliveries = mock(MessageDeliveryStatusRepository.class);
    private final MessageEditHistoryRepository history = mock(MessageEditHistoryRepository.class);
    private final MessageReactionRepository reactions = mock(MessageReactionRepository.class);
    private final ChatRepository chats = mock(ChatRepository.class);
    private final MessageRevisionService revisions = mock(MessageRevisionService.class);
    private final RedisMessageRelay relay = mock(RedisMessageRelay.class);
    private final WorkbenchStateRepository factDb = mock(WorkbenchStateRepository.class);
    private final WorkbenchFactVersionService facts = spy(new WorkbenchFactVersionService(factDb));
    private MessageService service;
    private Message original, persisted;
    private ChatMember reader;
    private Chat chat;

    @BeforeEach void setup() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        TransactionSynchronizationManager.initSynchronization();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(USER, null, List.of()));
        var presence = mock(PresenceService.class);
        when(presence.isUserOnline(anyLong())).thenReturn(true);
        var publication = new MessagePublicationService(relay, mock(RedisCacheService.class), presence, members);
        ReflectionTestUtils.setField(publication, "reads", reads);
        service = new MessageService(messages, mock(UserRepository.class), members, reads,
                mock(FileUploadRepository.class), mock(MessageSequenceService.class), reactions, deliveries,
                history, mock(FileAccessService.class), revisions, publication, chats);
        ReflectionTestUtils.setField(service, "factVersions", facts);
        original = new Message(); original.setId(MESSAGE); original.setChatId(CHAT); original.setSenderId(USER);
        original.setContent("original"); original.setContentRevision(4L); original.setRevision(11L);
        original.setSequenceNumber(3L); original.setCreatedAt(LocalDateTime.now().minusSeconds(10));
        reader = new ChatMember(); reader.setChatId(CHAT); reader.setUserId(USER); reader.setUnreadCount(0);
        var other = new ChatMember(); other.setChatId(CHAT); other.setUserId(OTHER); other.setUnreadCount(0);
        when(members.existsByChatIdAndUserId(eq(CHAT), anyLong())).thenReturn(true);
        when(members.findByChatId(CHAT)).thenReturn(List.of(reader, other));
        when(members.lockReadMember(CHAT, USER)).thenReturn(Optional.of(reader));
        chat = new Chat(); chat.setId(CHAT); chat.setType(Chat.ChatType.group);
        when(chats.findById(CHAT)).thenReturn(Optional.of(chat));
        when(messages.findById(anyLong())).thenAnswer(call -> Optional.ofNullable(
                MESSAGE.equals(call.getArgument(0)) ? original : persisted));
        when(messages.maxSequence(CHAT)).thenReturn(3L);
        when(messages.findRequest(USER, CLIENT)).thenAnswer(call -> Optional.ofNullable(persisted));
        when(messages.save(any(Message.class))).thenAnswer(call -> {
            Message row = call.getArgument(0);
            if (row.getId() == null) row.setId(SENT);
            if (row.getCreatedAt() == null) row.setCreatedAt(LocalDateTime.now());
            persisted = row;
            return row;
        });
        AtomicLong clock = new AtomicLong(11L);
        when(revisions.advance()).thenAnswer(call -> clock.incrementAndGet());
        when(revisions.current()).thenAnswer(call -> clock.get());
    }

    @AfterEach void clear() {
        SecurityContextHolder.clearContext();
        if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(false);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
    }

    @Test void explicitUserSubmitAndBothLegacySendSignaturesAppendOnlyOnceOnExactRetry() {
        MessageDTO first = service.submit(MessageSubmission.user(CHAT, USER, "original", Message.MessageType.text, null, CLIENT, null));
        LocalDateTime lastMessageAt = chat.getLastMessageAt();
        MessageDTO sixArgs = service.sendMessage(CHAT, USER, "original", Message.MessageType.text, null, CLIENT);
        MessageDTO sevenArgs = service.sendMessage(CHAT, USER, "original", Message.MessageType.text, null, CLIENT, null);
        assertEquals(first.getId(), sixArgs.getId()); assertEquals(first.getId(), sevenArgs.getId());
        assertEquals(ActorRef.user(USER), first.getAuthor()); assertEquals(USER, first.getSenderId());
        assertEquals(4L, first.getSequenceNumber()); assertEquals(12L, first.getRevision());
        assertEquals(1L, persisted.getContentRevision()); assertNotNull(lastMessageAt); assertEquals(lastMessageAt, chat.getLastMessageAt());
        var order = inOrder(messages, facts);
        order.verify(messages).save(any(Message.class)); order.verify(messages).flush(); order.verify(facts).appended(CHAT, SENT);
        verify(messages, times(1)).save(any(Message.class)); verify(messages, times(1)).flush();
        verify(facts, times(1)).appended(CHAT, SENT); verify(facts, never()).mutated(anyLong(), anyLong(), anyBoolean());
        verify(revisions, times(1)).advance(); verify(reads, times(1)).save(any(MessageReadStatus.class));
        verify(deliveries, times(1)).save(any(MessageDeliveryStatus.class));
        verify(members, times(1)).incrementUnreadForOthers(CHAT, USER); verify(members, never()).incrementUnreadForAll(anyLong());
        verify(chats, times(1)).save(chat); verifyNoInteractions(relay);
        assertEquals(3, TransactionSynchronizationManager.getSynchronizations().size());
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        ArgumentCaptor<WebSocketMessage> events = ArgumentCaptor.forClass(WebSocketMessage.class);
        verify(relay, times(5)).sendToUser(anyLong(), anyString(), events.capture());
        assertEquals(3, events.getAllValues().stream().filter(e -> e.getType() == WebSocketMessage.MessageType.MESSAGE_ACK).count());
        assertEquals(2, events.getAllValues().stream().filter(e -> e.getType() == WebSocketMessage.MessageType.CHAT_MESSAGE).count());
    }

    @Test void editSavesCanonicalBodyAndContentRevisionBeforeItsSameTransactionFactHook() {
        LocalDateTime createdAt = original.getCreatedAt();
        MessageDTO result = service.editMessage(MESSAGE, USER, "<b>edited</b>");
        assertEquals("edited", original.getContent()); assertEquals("edited", result.getContent());
        assertEquals(5L, original.getContentRevision()); assertEquals(12L, result.getRevision());
        assertEquals(createdAt, result.getCreatedAt()); assertEquals(3L, result.getSequenceNumber());
        var order = inOrder(messages, facts);
        order.verify(messages).save(original); order.verify(messages).flush(); order.verify(facts).mutated(CHAT, MESSAGE, false);
        verify(history).save(any(MessageEditHistory.class)); verify(facts, never()).appended(anyLong(), anyLong());
        assertBodyMutationDoesNotRecreateRecipients();
        assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size()); verifyNoInteractions(relay);
    }

    @Test void canonicalNoopNeverAdvancesBodyFactsOrSchedulesPublication() {
        service.editMessage(MESSAGE, USER, "<b>original</b>"); service.editMessage(MESSAGE, USER, null);
        assertEquals("original", original.getContent()); assertEquals(4L, original.getContentRevision()); assertEquals(11L, original.getRevision());
        verify(messages, never()).save(any()); verify(messages, never()).flush(); verify(history, never()).save(any());
        verify(revisions, never()).advance(); verifyNoInteractions(facts, factDb, relay);
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
    }

    @Test void recallFlushesItsBodyOnceAndARepeatPreservesVersionTimestampAndEvent() {
        LocalDateTime createdAt = original.getCreatedAt();
        MessageDTO first = service.recallMessage(MESSAGE, USER); LocalDateTime recalledAt = original.getRecalledAt();
        MessageDTO retry = service.recallMessage(MESSAGE, USER);
        assertEquals(first.getId(), retry.getId()); assertTrue(retry.getIsRecalled()); assertEquals("", retry.getContent());
        assertNull(original.getFileUrl()); assertEquals(5L, original.getContentRevision()); assertEquals(12L, original.getRevision());
        assertEquals(recalledAt, retry.getRecalledAt()); assertEquals(createdAt, retry.getCreatedAt());
        var order = inOrder(messages, facts);
        order.verify(messages).save(original); order.verify(messages).flush(); order.verify(facts).mutated(CHAT, MESSAGE, false);
        verify(messages, times(1)).save(original); verify(messages, times(1)).flush(); verify(revisions, times(1)).advance();
        verify(facts, times(1)).mutated(CHAT, MESSAGE, false); verify(facts, never()).appended(anyLong(), anyLong());
        assertBodyMutationDoesNotRecreateRecipients();
        assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size()); verifyNoInteractions(relay);
    }

    @Test void realReadReactionAndDeliveryAdvanceOnlyTheExistingMessageRevisionNotBodyFacts() {
        original.setSenderId(OTHER); reader.setUnreadCount(1);
        var status = new MessageReadStatus(); status.setId(191L); status.setMessageId(MESSAGE); status.setUserId(USER); status.setIsRead(false);
        var fact = mock(MessageRepository.ReadFact.class);
        when(fact.getMessageId()).thenReturn(MESSAGE); when(fact.getSequenceNumber()).thenReturn(3L); when(fact.getSenderId()).thenReturn(OTHER);
        when(fact.getReadStatusId()).thenReturn(status.getId()); when(fact.getIsRead()).thenAnswer(call -> status.getIsRead());
        when(messages.readFacts(CHAT, USER)).thenReturn(List.of(fact)); when(messages.findAllById(any())).thenReturn(List.of(original));
        when(reads.markSelectedAsRead(eq(CHAT), eq(USER), eq(List.of(MESSAGE)), any(LocalDateTime.class)))
                .thenAnswer(call -> { status.setIsRead(true); return 1; });
        MessageService.ReadState read = service.markChatMessagesAsRead(CHAT, USER, MESSAGE);
        assertEquals(MessageService.ReadProof.PROVEN, read.proof()); assertEquals(0L, read.unreadCount()); assertEquals(0, reader.getUnreadCount());
        assertTrue(status.getIsRead()); assertEquals(USER, status.getUserId());
        service.toggleReaction(MESSAGE, USER, "👍");
        when(deliveries.markDelivered(eq(MESSAGE), eq(USER), any(LocalDateTime.class))).thenReturn(1);
        assertTrue(service.markMessageDelivered(MESSAGE, USER));
        assertEquals(14L, original.getRevision()); assertEquals(4L, original.getContentRevision()); assertEquals("original", original.getContent());
        verify(revisions, times(3)).advance(); verifyNoInteractions(facts, factDb, relay);
        assertEquals(3, TransactionSynchronizationManager.getSynchronizations().size());
    }

    @Test void appendHookFailureCannotScheduleAckOrRunRecipientAndLastMessageWrites() {
        doThrow(new IllegalStateException("synthetic fact failure")).when(facts).appended(CHAT, SENT);
        assertThrows(IllegalStateException.class, () -> service.submit(
                MessageSubmission.user(CHAT, USER, "original", Message.MessageType.text, null, CLIENT, null)));
        assertBodyMutationDoesNotRecreateRecipients();
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty()); verifyNoInteractions(relay);
        // Repositories are mocks here; the M3 JDBC fixture covers rollback of persisted message/metadata/clock/consumption.
    }

    @Test void mutationHookFailureCannotScheduleTheOriginalEditedEvent() {
        doThrow(new IllegalStateException("synthetic fact failure")).when(facts).mutated(CHAT, MESSAGE, false);
        assertThrows(IllegalStateException.class, () -> service.editMessage(MESSAGE, USER, "edited"));
        verify(messages).save(original); verify(messages).flush();
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty()); verifyNoInteractions(relay);
    }

    @Test void factHooksRequireTheExistingWritableTransactionAndKeepGroupDeletionSentinelCompatible() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
        assertThrows(IllegalStateException.class, () -> facts.appended(CHAT, MESSAGE));
        assertThrows(IllegalStateException.class, () -> facts.mutated(CHAT, MESSAGE, false));
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        assertThrows(IllegalStateException.class, () -> facts.appended(CHAT, MESSAGE));
        assertThrows(IllegalStateException.class, () -> facts.mutated(CHAT, 0L, true));
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        assertThrows(IllegalArgumentException.class, () -> facts.appended(CHAT, 0L));
        assertThrows(IllegalArgumentException.class, () -> facts.mutated(CHAT, 0L, false));
        assertThrows(IllegalArgumentException.class, () -> facts.mutated(0L, MESSAGE, false));
        verifyNoInteractions(factDb);
        assertDoesNotThrow(() -> facts.mutated(CHAT, 0L, true));
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(factDb, times(6)).update(sql.capture(), any(Object[].class));
        assertTrue(sql.getAllValues().stream().anyMatch(s -> s.contains("UPDATE agent_workbench_snapshot SET state='deleted'")));
        assertTrue(sql.getAllValues().stream().anyMatch(s -> s.contains("UPDATE agent_fact_chunk_catalog SET source_state='deleted'")));
    }

    private void assertBodyMutationDoesNotRecreateRecipients() {
        verify(reads, never()).save(any(MessageReadStatus.class)); verify(deliveries, never()).save(any(MessageDeliveryStatus.class));
        verify(members, never()).incrementUnreadForOthers(anyLong(), anyLong()); verify(members, never()).incrementUnreadForAll(anyLong());
        verify(chats, never()).save(any(Chat.class));
    }
}
