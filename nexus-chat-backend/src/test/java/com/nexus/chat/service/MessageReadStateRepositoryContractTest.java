package com.nexus.chat.service;

import com.nexus.chat.model.ActorRef;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.MessageReadStatusRepository;
import com.nexus.chat.repository.MessageRepository;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** D SOURCE_ONLY / NOT RUN. Actual declarations/source, no JPA bootstrap, database, broker or model. */
class MessageReadStateRepositoryContractTest {
    @Test void originalBulkAndSelectedMutationsIncludeNullAgentSenderButOnlyPersistedHumanUnreadStatuses() throws Exception {
        String bulk = MessageReadStatusRepository.class.getMethod("bulkMarkAsRead", Long.class, Long.class, LocalDateTime.class)
                .getAnnotation(Query.class).value();
        String selected = MessageReadStatusRepository.class.getMethod("markSelectedAsRead", Long.class, Long.class, List.class, LocalDateTime.class)
                .getAnnotation(Query.class).value();
        assertTrue(bulk.contains("m.senderId IS NULL OR m.senderId <> :userId"));
        assertTrue(bulk.contains("mrs.userId = :userId AND mrs.isRead = false"));
        assertTrue(bulk.contains("cm.chatId = :chatId AND cm.userId = :userId"));
        assertTrue(selected.contains("m.senderId IS NULL OR m.senderId <> :user"));
        assertTrue(selected.contains("r.userId = :user AND r.isRead = false AND r.messageId IN :ids"));
        assertTrue(selected.contains("m.chatId = :chat")); assertTrue(selected.contains("cm.chatId = :chat AND cm.userId = :user"));
        assertFalse(selected.toLowerCase().contains("coalesce")); assertFalse(selected.toLowerCase().contains("insert"));
        assertFalse(bulk.contains("invokingUser")); assertFalse(selected.contains("agentSession"));
        assertTrue(MessageReadStatusRepository.class.getMethod("markSelectedAsRead", Long.class, Long.class, List.class, LocalDateTime.class)
                .getAnnotation(Modifying.class).flushAutomatically());
    }

    @Test void readFactsAreAnActualLeftJoinAndMissingHistoryIsNotInventedFromSenderOrMembershipDate() throws Exception {
        String facts = MessageRepository.class.getMethod("readFacts", Long.class, Long.class).getAnnotation(Query.class).value();
        assertTrue(facts.contains("left join MessageReadStatus r"));
        assertTrue(facts.contains("r.messageId = m.id and r.userId = :user where m.chatId = :chat"));
        assertTrue(facts.contains("r.id as readStatusId, r.isRead as isRead"));
        assertTrue(facts.contains("m.sequenceNumber as sequenceNumber")); assertTrue(facts.contains("order by m.sequenceNumber asc, m.id asc"));
        for (String forbidden : List.of("coalesce", "content", "joinedAt", "invokingUserId", "summaryContext", "agent_actors")) assertFalse(facts.contains(forbidden));
        assertEquals(LockModeType.PESSIMISTIC_WRITE, ChatMemberRepository.class.getMethod("lockReadMember", Long.class, Long.class).getAnnotation(Lock.class).value());
        assertTrue(ChatMemberRepository.class.getMethod("lockReadMember", Long.class, Long.class).getAnnotation(Query.class).value()
                .contains("cm.chatId = :chat and cm.userId = :user"));
        for (String name : List.of("getReadState", "markChatMessagesAsRead")) {
            Transactional transaction = MessageService.class.getMethod(name, Long.class, Long.class).getAnnotation(Transactional.class);
            assertEquals(Isolation.READ_COMMITTED, transaction.isolation());
        }
        assertEquals(Isolation.READ_COMMITTED, MessageService.class.getMethod("markChatMessagesAsRead", Long.class, Long.class, Long.class)
                .getAnnotation(Transactional.class).isolation());
        assertEquals(Isolation.READ_COMMITTED, MessageService.class.getMethod("markMessageAsRead", Long.class, Long.class)
                .getAnnotation(Transactional.class).isolation());
    }

    @Test void theExistingRevisionIdDeltaAndSinglePublicationPipelineRemainTheOnlyMessageRecoveryLane() throws Exception {
        String delta = MessageRepository.class.getMethod("boundedDelta", List.class, long.class, long.class, long.class,
                org.springframework.data.domain.Pageable.class).getAnnotation(Query.class).value();
        assertTrue(delta.contains("m.revision <= :upper")); assertTrue(delta.contains("m.revision = :after and m.id > :id"));
        assertTrue(delta.contains("order by m.revision asc, m.id asc"));
        Path root = Path.of("src/main/java/com/nexus/chat/service/MessageService.java");
        if (!Files.exists(root)) root = Path.of("nexus-chat-backend").resolve(root);
        String service = Files.readString(root);
        int start = service.indexOf("public enum ReadMode"), end = service.indexOf("public record BoundedDelta", start);
        assertTrue(start >= 0 && end > start);
        String read = service.substring(start, end);
        assertTrue(read.contains("revisions.lock()")); assertTrue(read.contains("CurrentUser.require(userId)"));
        assertTrue(read.contains("readOrder(fact, target) <= 0")); assertTrue(read.contains("ReadProof.UNPROVABLE"));
        assertTrue(read.contains("group.stream().anyMatch")); assertFalse(read.contains("resetUnreadCount"));
        assertFalse(read.contains("getUnreadCount() - 1")); assertFalse(read.contains("new MessageReadStatus"));
        assertTrue(read.contains("Math.toIntExact(observed.unreadCount())"));
        assertEquals(1, read.split("publication.event\\(", -1).length - 1);
        assertTrue(read.contains("event.put(\"reader\", ActorRef.user(user))"));
        for (String forbidden : List.of("MessageSubmission", "sendMessage(", "publication.sent", "outbox", "Redis", "Python", "summaryContext")) assertFalse(read.contains(forbidden));
        assertEquals(ActorRef.Type.USER, ActorRef.user(7L).type());
    }
}
