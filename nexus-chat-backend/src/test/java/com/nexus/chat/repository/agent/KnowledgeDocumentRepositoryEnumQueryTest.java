package com.nexus.chat.repository.agent;

import com.nexus.chat.model.agent.KnowledgeDocument;
import com.nexus.chat.model.agent.KnowledgeDocument.IngestionStatus;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;

import java.time.LocalDateTime;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** Real Hibernate query parsing and enum binding; isolated H2, no app services. */
class KnowledgeDocumentRepositoryEnumQueryTest {
    @Test void activeAdmissionAndRecoveryBindNestedEnumValuesWithoutHqlClassPaths() {
        Configuration configuration = new Configuration().addAnnotatedClass(KnowledgeDocument.class);
        configuration.setProperty("hibernate.connection.driver_class", "org.h2.Driver");
        configuration.setProperty("hibernate.connection.url", "jdbc:h2:mem:enum_" + UUID.randomUUID() + ";MODE=MySQL");
        configuration.setProperty("hibernate.connection.username", "sa");
        configuration.setProperty("hibernate.connection.password", "");
        configuration.setProperty("hibernate.hbm2ddl.auto", "create-drop");
        try (var factory = configuration.buildSessionFactory(); var entityManager = factory.createEntityManager()) {
            // Factory creation also validates the annotated production JPQL.
            var repository = new JpaRepositoryFactory(entityManager).getRepository(KnowledgeDocumentRepository.class);
            var now = LocalDateTime.of(2026, 11, 29, 12, 0);
            entityManager.getTransaction().begin();
            seed(entityManager, "pending", "kb_a", IngestionStatus.PENDING, now.plusMinutes(1));
            seed(entityManager, "expired", "kb_a", IngestionStatus.PROCESSING, now);
            seed(entityManager, "unknown", "kb_a", IngestionStatus.PROCESSING, null);
            seed(entityManager, "live", "kb_a", IngestionStatus.PROCESSING, now.plusSeconds(1));
            seed(entityManager, "ready", "kb_a", IngestionStatus.READY, null);
            seed(entityManager, "failed", "kb_a", IngestionStatus.FAILED, null);
            seed(entityManager, "deleting", "kb_a", IngestionStatus.DELETING, now.minusMinutes(1));
            seed(entityManager, "foreign", "kb_b", IngestionStatus.READY, null);
            entityManager.flush();
            entityManager.clear();
            assertEquals(6, repository.countActiveByKbId("kb_a"));
            assertEquals(1, repository.countActiveByKbId("kb_b"));
            assertEquals(0, repository.countActiveByKbId("missing"));
            var recoverable = repository.findRecoverable(now, PageRequest.of(0, 100));
            assertEquals(Set.of("pending", "expired", "unknown"), recoverable.stream()
                    .map(KnowledgeDocument::getDocId).collect(Collectors.toSet()));
            assertEquals(1, repository.findRecoverable(now, PageRequest.of(0, 1)).size());
            entityManager.getTransaction().rollback();
        }
    }

    private void seed(jakarta.persistence.EntityManager em, String id, String kb,
                      IngestionStatus status, LocalDateTime deadline) {
        KnowledgeDocument document = new KnowledgeDocument();
        document.setDocId(id); document.setKbId(kb); document.setStatus(status);
        document.setFileName(id + ".txt"); document.setFilePath("synthetic/" + id + ".txt");
        document.setFileType("txt"); document.setFileSize(1L); document.setIngestionDeadline(deadline);
        em.persist(document);
    }
}
