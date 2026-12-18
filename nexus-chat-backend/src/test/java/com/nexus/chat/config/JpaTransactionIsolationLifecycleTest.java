package com.nexus.chat.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** H2-only integration tests for the production Hibernate isolation and EM lifecycle fix. */
class JpaTransactionIsolationLifecycleTest {
    private static final String OLD_MODE = "DELAYED_ACQUISITION_AND_RELEASE_AFTER_TRANSACTION";
    private static final String FIXED_MODE = "DELAYED_ACQUISITION_AND_HOLD";

    @Test
    void oldConnectionReleaseModeRejectsCustomIsolationLevels() {
        try (Fixture fixture = new Fixture(OLD_MODE)) {
            TransactionTemplate tx = fixture.transaction(TransactionDefinition.ISOLATION_READ_COMMITTED);
            RuntimeException failure = assertThrows(RuntimeException.class,
                    () -> tx.executeWithoutResult(status -> { }));
            assertTrue(hasCause(failure, org.springframework.transaction.InvalidIsolationLevelException.class),
                    "Expected HibernateJpaDialect to reject isolation for the old connection release mode");
        }
    }

    @Test
    void productionPropertiesUseHoldAndBothMessageIsolationLevelsReachJdbc() throws IOException {
        Properties properties = new Properties();
        try (var input = Files.newInputStream(Path.of("src/main/resources/application.properties"))) {
            properties.load(input);
        }
        assertEquals("false", properties.getProperty("spring.jpa.open-in-view"));
        assertEquals(FIXED_MODE, properties.getProperty("spring.jpa.properties.hibernate.connection.handling_mode"));

        try (Fixture fixture = new Fixture(properties.getProperty("spring.jpa.properties.hibernate.connection.handling_mode"))) {
            assertJdbcIsolation(fixture, TransactionDefinition.ISOLATION_READ_COMMITTED,
                    Connection.TRANSACTION_READ_COMMITTED);
            assertJdbcIsolation(fixture, TransactionDefinition.ISOLATION_REPEATABLE_READ,
                    Connection.TRANSACTION_REPEATABLE_READ);
        }
    }

    @Test
    void commitClosesTransactionEntityManagerAndReturnsHeldConnectionToPool() throws IOException {
        try (Fixture fixture = productionFixture()) {
            EntityManager[] used = new EntityManager[1];
            fixture.transaction(TransactionDefinition.ISOLATION_READ_COMMITTED).executeWithoutResult(status -> {
                EntityManager entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(fixture.emf);
                used[0] = entityManager;
                entityManager.persist(new IsolationProbeEntity("committed"));
            });

            assertClosedAndReleased(fixture, used[0]);
            assertEquals(1L, new JdbcTemplate(fixture.dataSource)
                    .queryForObject("SELECT COUNT(*) FROM isolation_probe", Long.class));
            assertEquals(0, fixture.dataSource.getHikariPoolMXBean().getActiveConnections());
        }
    }

    @Test
    void rollbackClosesTransactionEntityManagerReturnsConnectionAndPersistsNothing() throws IOException {
        try (Fixture fixture = productionFixture()) {
            EntityManager[] used = new EntityManager[1];
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> fixture.transaction(TransactionDefinition.ISOLATION_REPEATABLE_READ).executeWithoutResult(status -> {
                        EntityManager entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(fixture.emf);
                        used[0] = entityManager;
                        entityManager.persist(new IsolationProbeEntity("rolled-back"));
                        throw new IllegalStateException("synthetic rollback");
                    }));
            assertEquals("synthetic rollback", failure.getMessage());

            assertClosedAndReleased(fixture, used[0]);
            assertEquals(0L, new JdbcTemplate(fixture.dataSource)
                    .queryForObject("SELECT COUNT(*) FROM isolation_probe", Long.class));
            assertEquals(0, fixture.dataSource.getHikariPoolMXBean().getActiveConnections());
        }
    }

    private static Fixture productionFixture() throws IOException {
        Properties properties = new Properties();
        try (var input = Files.newInputStream(Path.of("src/main/resources/application.properties"))) {
            properties.load(input);
        }
        if (!"false".equals(properties.getProperty("spring.jpa.open-in-view"))) {
            throw new AssertionError("The production configuration must keep Open EntityManager in View disabled");
        }
        return new Fixture(properties.getProperty("spring.jpa.properties.hibernate.connection.handling_mode"));
    }

    private static void assertJdbcIsolation(Fixture fixture, int requested, int expectedJdbc) {
        AtomicInteger actual = new AtomicInteger(-1);
        fixture.transaction(requested).executeWithoutResult(status -> {
            EntityManager entityManager = EntityManagerFactoryUtils.getTransactionalEntityManager(fixture.emf);
            entityManager.unwrap(Session.class).doWork(connection -> actual.set(connection.getTransactionIsolation()));
        });
        assertEquals(expectedJdbc, actual.get());
        assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(fixture.emf));
        assertEquals(0, fixture.dataSource.getHikariPoolMXBean().getActiveConnections());
    }

    private static void assertClosedAndReleased(Fixture fixture, EntityManager entityManager) {
        assertNotNull(entityManager);
        assertFalse(entityManager.isOpen(), "Transaction-scoped EntityManager must close after completion");
        assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(fixture.emf),
                "No OSIV-style EntityManager binding may outlive the transaction");
        assertEquals(0, fixture.dataSource.getHikariPoolMXBean().getActiveConnections(),
                "The HOLD-mode connection must return when the transaction EntityManager closes");
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> expected) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (expected.isInstance(current)) return true;
        }
        return false;
    }

    private static final class Fixture implements AutoCloseable {
        private final HikariDataSource dataSource;
        private final LocalContainerEntityManagerFactoryBean entityManagerFactoryBean;
        private final EntityManagerFactory emf;
        private final JpaTransactionManager transactionManager;

        private Fixture(String connectionHandlingMode) {
            if (!OLD_MODE.equals(connectionHandlingMode) && !FIXED_MODE.equals(connectionHandlingMode)) {
                throw new IllegalArgumentException("Unexpected connection handling mode");
            }
            HikariConfig pool = new HikariConfig();
            pool.setJdbcUrl("jdbc:h2:mem:jpa_lifecycle_" + UUID.randomUUID() + ";MODE=MySQL");
            pool.setUsername("sa");
            pool.setPassword("");
            pool.setMaximumPoolSize(1);
            pool.setMinimumIdle(0);
            dataSource = new HikariDataSource(pool);

            entityManagerFactoryBean = new LocalContainerEntityManagerFactoryBean();
            entityManagerFactoryBean.setDataSource(dataSource);
            entityManagerFactoryBean.setPackagesToScan(IsolationProbeEntity.class.getPackageName());
            entityManagerFactoryBean.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            entityManagerFactoryBean.setJpaPropertyMap(Map.of(
                    "hibernate.connection.handling_mode", connectionHandlingMode,
                    "hibernate.hbm2ddl.auto", "create-drop",
                    "hibernate.show_sql", "false"));
            entityManagerFactoryBean.afterPropertiesSet();
            emf = entityManagerFactoryBean.getObject();
            if (emf == null) throw new IllegalStateException("Isolated H2 EntityManagerFactory was not created");
            transactionManager = new JpaTransactionManager(emf);
            transactionManager.setJpaDialect(new HibernateJpaDialect());
        }

        private TransactionTemplate transaction(int isolation) {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            template.setIsolationLevel(isolation);
            return template;
        }

        @Override
        public void close() {
            entityManagerFactoryBean.destroy();
            dataSource.close();
        }
    }
}

@Entity(name = "IsolationProbeEntity")
@Table(name = "isolation_probe")
class IsolationProbeEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String label;

    protected IsolationProbeEntity() { }
    IsolationProbeEntity(String label) { this.label = label; }
}
