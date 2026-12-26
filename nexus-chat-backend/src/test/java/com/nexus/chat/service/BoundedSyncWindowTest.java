package com.nexus.chat.service;

import com.nexus.chat.model.*;
import com.nexus.chat.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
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

    // SOURCE_ONLY / NOT RUN. Actual query declarations + real service methods, mocked repository/clock boundaries.
    // No JPA/SQL/DB/HTTP server or historical-version reconstruction is exercised.
    @Test void boundedHistoryQueryKeepsTheOriginalIdOrderAndRefusesUnplaceableLegacyRevisions() throws Exception {
        String query = MessageRepository.class.getMethod("olderWindowAtRevision", Long.class, Long.class, long.class, Pageable.class)
                .getAnnotation(Query.class).value();
        assertTrue(query.contains("m.chatId = :chat and m.revision <= :upper"));
        assertTrue(query.contains("(:before is null or m.id < :before) order by m.id desc"));
        for (String forbidden : List.of("coalesce", "createdAt", "sequenceNumber", "senderId", "invokingUser", "outbox")) assertFalse(query.contains(forbidden));
        String unknown = MessageRepository.class.getMethod("unprovableHistoryRevisions", Long.class).getAnnotation(Query.class).value();
        assertTrue(unknown.contains("m.chatId = :chat")); assertTrue(unknown.contains("m.revision is null or m.revision < 0"));
        assertFalse(unknown.contains(":before")); assertFalse(unknown.contains(":upper")); assertFalse(unknown.contains("coalesce"));
        String old = MessageRepository.class.getMethod("olderWindow", Long.class, Long.class, Pageable.class).getAnnotation(Query.class).value();
        assertTrue(old.contains("m.chatId = :chat and (:before is null or m.id < :before) order by m.id desc"));
        assertFalse(old.contains("revision"));
        assertTrue(MessageRepository.class.getMethod("newerWindow", Long.class, Long.class, Pageable.class)
                .getAnnotation(Query.class).value().contains("m.id >= :anchor order by m.id asc"));
        Transactional bounded = MessageService.class.getMethod("getHistoryWindow", Long.class, Long.class, Long.class, int.class, Long.class)
                .getAnnotation(Transactional.class);
        assertTrue(bounded.readOnly()); assertEquals(Isolation.REPEATABLE_READ, bounded.isolation());
        assertTrue(MessageService.class.getMethod("getHistoryWindow", Long.class, Long.class, Long.class, int.class)
                .getAnnotation(Transactional.class).readOnly());
    }

    @Test void commitAndEditAfterDeltaUpperBetweenHistoryPagesStayOutsideCutAndUseTheNextOriginalDelta() {
        HistoryFixture fixture = new HistoryFixture();
        for (long id = 1; id <= 5; ++id) fixture.rows.add(message(id, id + 1));
        var delta = fixture.service.getBoundedDelta(1L, 10, 0, null, 2);
        assertFalse(delta.hasMore()); assertEquals(12, delta.upperRevision());
        var first = fixture.service.getHistoryWindow(7L, 1L, null, 2, delta.upperRevision());
        assertEquals(List.of(4L, 5L), first.messages().stream().map(com.nexus.chat.dto.MessageDTO::getId).toList());
        assertTrue(first.hasMore()); assertEquals(4L, first.nextBeforeId());
        fixture.rows.add(message(6, 13)); fixture.rows.get(5).setContent("new commit"); fixture.committed.set(13);
        fixture.rows.get(1).setRevision(14L); fixture.rows.get(1).setContent("edited after cut"); fixture.committed.set(14);
        var last = fixture.service.getHistoryWindow(7L, 1L, first.nextBeforeId(), 2, delta.upperRevision());
        assertEquals(List.of(1L, 3L), last.messages().stream().map(com.nexus.chat.dto.MessageDTO::getId).toList());
        assertFalse(last.hasMore()); assertEquals(1L, last.nextBeforeId(), "last nonempty page still reports min(page)");
        assertTrue(last.messages().stream().allMatch(row -> row.getRevision() <= delta.upperRevision()));
        assertEquals(0, last.messages().stream().filter(row -> row.getId() == 2L).count(), "no invented pre-edit version");
        var empty = fixture.service.getHistoryWindow(7L, 1L, 1L, 2, delta.upperRevision());
        assertTrue(empty.messages().isEmpty()); assertFalse(empty.hasMore()); assertNull(empty.nextBeforeId());
        var next = fixture.service.getBoundedDelta(1L, delta.upperRevision(), 0, null, 2);
        assertEquals(List.of(6L, 2L), next.messages().stream().map(com.nexus.chat.dto.MessageDTO::getId).toList());
        assertFalse(next.hasMore()); assertEquals(14, next.nextRevision()); assertEquals(0, next.nextId());
        assertEquals("edited after cut", next.messages().get(1).getContent()); assertEquals(12, delta.upperRevision());
        verify(fixture.repository).olderWindowAtRevision(eq(7L), isNull(), eq(12L), argThat(page -> page.getPageSize() == 3));
        verify(fixture.repository, never()).olderWindow(anyLong(), nullable(Long.class), any(Pageable.class));
        fixture.noWrites();
    }

    @Test void originalNoUpperAndAroundStillUseTheUnboundedIdWindowsAndOriginalLimitCursor() {
        HistoryFixture fixture = new HistoryFixture();
        fixture.rows.addAll(List.of(message(1, 1), message(2, 30), message(3, 3), message(4, 4), message(5, 5)));
        var window = fixture.service.getHistoryWindow(7L, 1L, null, 2);
        assertTrue(window.hasMore()); assertEquals(4L, window.nextBeforeId());
        assertEquals(List.of(4L, 5L), window.messages().stream().map(com.nexus.chat.dto.MessageDTO::getId).toList());
        var last = fixture.service.getHistoryWindow(7L, 1L, 4L, 3);
        assertFalse(last.hasMore()); assertEquals(1L, last.nextBeforeId());
        assertEquals(30L, last.messages().get(1).getRevision(), "old no-upper path does not acquire an implicit cut");
        var around = fixture.service.getAround(7L, 1L, 3L, 3);
        assertEquals(List.of(2L, 3L, 4L), around.stream().map(com.nexus.chat.dto.MessageDTO::getId).toList());
        verifyNoInteractions(fixture.clock);
        verify(fixture.repository, never()).unprovableHistoryRevisions(anyLong());
        verify(fixture.repository, never()).olderWindowAtRevision(anyLong(), nullable(Long.class), anyLong(), any(Pageable.class));
        fixture.noWrites();
    }

    @Test void badCutMembershipLimitAndBeforeCannotQueryHistoryOrWrite() {
        for (long upper : List.of(-1L, 13L, Long.MAX_VALUE)) {
            HistoryFixture fixture = new HistoryFixture();
            ResponseStatusException error = assertThrows(ResponseStatusException.class,
                    () -> fixture.service.getHistoryWindow(7L, 1L, null, 2, upper));
            assertEquals(400, error.getStatusCode().value()); assertEquals("INVALID_HISTORY_UPPER_REVISION", error.getReason());
            verifyNoInteractions(fixture.repository); fixture.noWrites();
        }
        HistoryFixture denied = new HistoryFixture();
        when(denied.members.existsByChatIdAndUserId(7L, 1L)).thenReturn(false);
        assertThrows(com.nexus.chat.exception.BusinessException.class, () -> denied.service.getHistoryWindow(7L, 1L, null, 2, 12L));
        verifyNoInteractions(denied.repository, denied.clock); denied.noWrites();
        HistoryFixture fixture = new HistoryFixture();
        for (int size : List.of(0, 201)) assertThrows(IllegalArgumentException.class, () -> fixture.service.getHistoryWindow(7L, 1L, null, size, 12L));
        for (long before : List.of(0L, -1L)) assertThrows(IllegalArgumentException.class, () -> fixture.service.getHistoryWindow(7L, 1L, before, 2, 12L));
        verifyNoInteractions(fixture.repository, fixture.clock); fixture.noWrites();
    }

    @Test void nullOrInvalidLegacyRevisionAnywhereInTheMemberChatIsExplicit409EvenOutsideBefore() {
        for (Long revision : Arrays.asList(null, -1L)) {
            HistoryFixture fixture = new HistoryFixture();
            Message legacy = message(99, 1); legacy.setRevision(revision); fixture.rows.add(legacy);
            ResponseStatusException error = assertThrows(ResponseStatusException.class,
                    () -> fixture.service.getHistoryWindow(7L, 1L, 2L, 2, 12L));
            assertEquals(409, error.getStatusCode().value()); assertEquals("HISTORY_REVISION_UNPROVABLE", error.getReason());
            verify(fixture.repository).unprovableHistoryRevisions(7L);
            verify(fixture.repository, never()).olderWindowAtRevision(anyLong(), nullable(Long.class), anyLong(), any(Pageable.class));
            verify(fixture.service, never()).mapToDTO(any(Message.class), anyLong()); fixture.noWrites();
        }
        HistoryFixture legacy = new HistoryFixture(); Message row = message(1, 1); row.setRevision(null); legacy.rows.add(row);
        var old = legacy.service.getHistoryWindow(7L, 1L, null, 2);
        assertEquals(1, old.messages().size()); assertNull(old.messages().get(0).getRevision()); assertEquals(1L, old.nextBeforeId());
        verifyNoInteractions(legacy.clock); verify(legacy.repository, never()).unprovableHistoryRevisions(anyLong()); legacy.noWrites();
        HistoryFixture zero = new HistoryFixture(); zero.committed.set(0); zero.rows.add(message(1, 0));
        var valid = zero.service.getHistoryWindow(7L, 1L, null, 2, 0L);
        assertEquals(1, valid.messages().size()); assertFalse(valid.hasMore()); assertEquals(1L, valid.nextBeforeId());
        zero.noWrites();
    }

    private final class HistoryFixture {
        final MessageService service = mock(MessageService.class, CALLS_REAL_METHODS);
        final MessageRevisionService clock = mock(MessageRevisionService.class);
        final MessageRepository repository = mock(MessageRepository.class);
        final ChatMemberRepository members = mock(ChatMemberRepository.class);
        final AtomicLong committed = new AtomicLong(12);
        final List<Message> rows = new ArrayList<>();
        HistoryFixture() {
            ReflectionTestUtils.setField(service, "revisions", clock);
            ReflectionTestUtils.setField(service, "messageRepository", repository);
            ReflectionTestUtils.setField(service, "chatMemberRepository", members);
            when(clock.current()).thenAnswer(call -> committed.get());
            when(members.existsByChatIdAndUserId(7L, 1L)).thenReturn(true);
            ChatMember member = new ChatMember(); member.setChatId(7L); member.setUserId(1L);
            when(members.findByUserId(1L)).thenReturn(List.of(member));
            when(repository.findById(anyLong())).thenAnswer(call -> rows.stream().filter(row -> row.getId().equals(call.getArgument(0))).findFirst());
            // External repository boundary models CURRENT rows, not an event log or historical versions.
            when(repository.unprovableHistoryRevisions(7L)).thenAnswer(call -> rows.stream().filter(row ->
                    row.getChatId().equals(7L) && (row.getRevision() == null || row.getRevision() < 0)).count());
            when(repository.olderWindowAtRevision(eq(7L), nullable(Long.class), anyLong(), any(Pageable.class))).thenAnswer(call -> {
                Long before = call.getArgument(1); long upper = call.getArgument(2); Pageable page = call.getArgument(3);
                return rows.stream().filter(row -> row.getChatId().equals(7L) && row.getRevision() != null && row.getRevision() <= upper &&
                        (before == null || row.getId() < before)).sorted(Comparator.comparing(Message::getId).reversed()).limit(page.getPageSize()).toList();
            });
            when(repository.olderWindow(eq(7L), nullable(Long.class), any(Pageable.class))).thenAnswer(call -> {
                Long before = call.getArgument(1); Pageable page = call.getArgument(2);
                return rows.stream().filter(row -> row.getChatId().equals(7L) && (before == null || row.getId() < before))
                        .sorted(Comparator.comparing(Message::getId).reversed()).limit(page.getPageSize()).toList();
            });
            when(repository.newerWindow(eq(7L), anyLong(), any(Pageable.class))).thenAnswer(call -> {
                long anchor = call.getArgument(1); Pageable page = call.getArgument(2);
                return rows.stream().filter(row -> row.getChatId().equals(7L) && row.getId() >= anchor)
                        .sorted(Comparator.comparing(Message::getId)).limit(page.getPageSize()).toList();
            });
            when(repository.boundedDelta(eq(List.of(7L)), anyLong(), anyLong(), anyLong(), any(Pageable.class))).thenAnswer(call -> {
                long after = call.getArgument(1), id = call.getArgument(2), upper = call.getArgument(3); Pageable page = call.getArgument(4);
                return rows.stream().filter(row -> row.getChatId().equals(7L) && row.getRevision() != null && row.getRevision() <= upper &&
                        (row.getRevision() > after || (id > 0 && row.getRevision() == after && row.getId() > id)))
                        .sorted(Comparator.comparing(Message::getRevision).thenComparing(Message::getId)).limit(page.getPageSize()).toList();
            });
            doAnswer(call -> {
                Message row = call.getArgument(0); var dto = new com.nexus.chat.dto.MessageDTO();
                dto.setId(row.getId()); dto.setChatId(row.getChatId()); dto.setRevision(row.getRevision()); dto.setContent(row.getContent());
                dto.setAuthor(ActorRef.user(1L)); dto.setSenderId(1L); return dto;
            }).when(service).mapToDTO(any(Message.class), eq(1L));
        }
        void noWrites() {
            verify(clock, never()).advance(); verify(clock, never()).lock();
            Set<String> queries = Set.of("findById", "boundedDelta", "olderWindow", "olderWindowAtRevision", "newerWindow", "unprovableHistoryRevisions");
            assertTrue(mockingDetails(repository).getInvocations().stream().allMatch(call -> queries.contains(call.getMethod().getName())));
            Set<String> writes = Set.of("submit", "sendMessage", "markMessageAsRead", "markChatMessagesAsRead", "markMessageDelivered",
                    "editMessage", "recallMessage", "toggleReaction");
            assertTrue(mockingDetails(service).getInvocations().stream().noneMatch(call -> writes.contains(call.getMethod().getName())));
        }
    }
}
