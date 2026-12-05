package com.nexus.chat.service;

import com.nexus.chat.model.*;
import com.nexus.chat.repository.MessageRepository;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.*;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.data.domain.PageRequest;
import jakarta.persistence.EntityManager;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class BoundedMessageRepositoryTest {
    static SessionFactory factory;
    EntityManager em;
    @BeforeAll static void database() {
        var registry = new StandardServiceRegistryBuilder().applySettings(Map.of(
                "hibernate.connection.driver_class", "org.h2.Driver",
                "hibernate.connection.url", "jdbc:h2:mem:bounded_sync_" + UUID.randomUUID() + ";MODE=MySQL",
                "hibernate.hbm2ddl.auto", "create-drop", "hibernate.show_sql", "false")).build();
        factory = new MetadataSources(registry).addAnnotatedClass(Message.class).addAnnotatedClass(ChatMember.class)
                .buildMetadata().buildSessionFactory();
    }
    @AfterAll static void close() { if (factory != null) factory.close(); }
    @BeforeEach void start() { em = factory.createEntityManager(); em.getTransaction().begin(); }
    @AfterEach void stop() { em.getTransaction().rollback(); em.close(); }
    Message row(long chat, long revision) {
        Message m = new Message(); m.setChatId(chat); m.setSenderId(1L); m.setRevision(revision); m.setContent("fixture");
        em.persist(m); em.flush(); return m;
    }
    @Test void actualQueryHandlesSharedRevisionTerminalExclusiveWatermarkAndHistoryBounds() {
        Message old = row(7, 0), a = row(7, 4), b = row(7, 4), c = row(7, 4);
        row(8, 4); Message future = row(7, 5);
        var repo = new JpaRepositoryFactory(em).getRepository(MessageRepository.class);
        assertEquals(List.of(a.getId(), b.getId()), repo.boundedDelta(List.of(7L), 0, 0, 4, PageRequest.of(0, 2)).stream().map(Message::getId).toList());
        assertEquals(List.of(c.getId()), repo.boundedDelta(List.of(7L), 4, b.getId(), 4, PageRequest.of(0, 2)).stream().map(Message::getId).toList());
        assertTrue(repo.boundedDelta(List.of(7L), 4, 0, 4, PageRequest.of(0, 2)).isEmpty());
        assertEquals(List.of(future.getId()), repo.boundedDelta(List.of(7L), 4, 0, 5, PageRequest.of(0, 2)).stream().map(Message::getId).toList());
        assertEquals(List.of(future.getId(), c.getId()), repo.olderWindow(7L, null, PageRequest.of(0, 2)).stream().map(Message::getId).toList());
        assertEquals(List.of(b.getId(), a.getId()), repo.olderWindow(7L, c.getId(), PageRequest.of(0, 2)).stream().map(Message::getId).toList());
        assertEquals(List.of(c.getId(), future.getId()), repo.newerWindow(7L, c.getId(), PageRequest.of(0, 2)).stream().map(Message::getId).toList());
        assertEquals(0L, old.getRevision()); // baseline is bootstrapped by latest-history, not delta
    }
}
