package com.nexus.chat.config;

import com.nexus.chat.service.MessageRevisionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Real JDBC/H2 and a narrow Spring container; never loads private config or a server. */
class MessagePipelineSchemaInitializerTest {
    private DriverManagerDataSource source;
    private JdbcTemplate jdbc;

    @BeforeEach
    void database() {
        source = new DriverManagerDataSource("jdbc:h2:mem:message_pipeline_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE messages(id BIGINT NOT NULL PRIMARY KEY, sender_id BIGINT NOT NULL,"
                + " client_request_id VARCHAR(128), client_request_fingerprint VARCHAR(64), revision BIGINT)");
        jdbc.execute("CREATE INDEX ix_messages_revision ON messages(revision,id)");
        jdbc.execute("CREATE INDEX ix_messages_sender_request ON messages(sender_id,client_request_id)");
        jdbc.update("INSERT INTO messages(id,sender_id,revision) VALUES(1,3,20)");
    }

    @AfterEach
    void close() {
        if (jdbc != null) jdbc.execute("SHUTDOWN");
    }

    private void clock(long revision) {
        jdbc.execute("CREATE TABLE message_pipeline_clock(id BIGINT NOT NULL PRIMARY KEY, revision BIGINT NOT NULL)");
        jdbc.update("INSERT INTO message_pipeline_clock(id,revision) VALUES(1,?)", revision);
    }

    private MessagePipelineSchemaInitializer gate() {
        return new MessagePipelineSchemaInitializer(source);
    }

    private void rejected(String detail) {
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> gate().afterPropertiesSet());
        assertTrue(error.getMessage().contains(MessagePipelineSchemaInitializer.NOT_READY), error.getMessage());
        assertTrue(error.getMessage().contains(detail), error.getMessage());
        assertTrue(error.getMessage().contains("db/manual/message-pipeline-v1.sql"));
    }

    @Test
    void completeSchemaIsAcceptedAndRepeatedValidationNeverResetsTheClockOrRows() {
        clock(38);
        gate().afterPropertiesSet();
        gate().afterPropertiesSet();
        assertEquals(38L, jdbc.queryForObject("SELECT revision FROM message_pipeline_clock WHERE id=1", Long.class));
        assertEquals(20L, jdbc.queryForObject("SELECT revision FROM messages WHERE id=1", Long.class));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM messages", Long.class));
    }

    @Test
    void missingClockIsRejectedAtStartupAndTheGateDoesNotCreateIt() {
        rejected("missing table message_pipeline_clock");
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name='MESSAGE_PIPELINE_CLOCK'", Long.class));
        assertEquals(20L, jdbc.queryForObject("SELECT revision FROM messages WHERE id=1", Long.class));
    }

    @Test
    void originalMessageLockActuallyFailsOnTheLegacyMissingTable() {
        MessageRevisionService service = new MessageRevisionService(jdbc);
        TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        BadSqlGrammarException error = assertThrows(BadSqlGrammarException.class,
                () -> transaction.execute(status -> { service.lock(); return null; }));
        assertTrue(error.getSql().contains("message_pipeline_clock"));
    }

    @Test
    void legacyNullRevisionIsRejectedWithoutAutomaticDataAdoption() {
        clock(38);
        jdbc.update("UPDATE messages SET revision=NULL WHERE id=1");
        rejected("legacy NULL message revisions");
        assertNull(jdbc.queryForObject("SELECT revision FROM messages WHERE id=1", Long.class));
        assertEquals(38L, jdbc.queryForObject("SELECT revision FROM message_pipeline_clock WHERE id=1", Long.class));
    }

    @Test
    void clockBehindHistoricalMaximumIsRejectedInsteadOfResetOrGuess() {
        clock(19);
        rejected("clock is behind persisted revisions");
        assertEquals(19L, jdbc.queryForObject("SELECT revision FROM message_pipeline_clock WHERE id=1", Long.class));
    }

    @Test
    void negativeClockAndMessageRevisionsAreRejected() {
        clock(-1);
        rejected("negative message revision or clock");
        jdbc.update("UPDATE message_pipeline_clock SET revision=30");
        jdbc.update("UPDATE messages SET revision=-2");
        rejected("negative message revision or clock");
    }

    @Test
    void missingSingletonRowIsRejectedWithoutSeedingIt() {
        clock(38);
        jdbc.update("DELETE FROM message_pipeline_clock");
        rejected("only singleton id=1");
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM message_pipeline_clock", Long.class));
    }

    @Test
    void extraClockRowsAreRejectedWithoutDeletingThem() {
        clock(38);
        jdbc.update("INSERT INTO message_pipeline_clock VALUES(2,90)");
        rejected("only singleton id=1");
        assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM message_pipeline_clock", Long.class));
    }

    @Test
    void incompatibleClockColumnIsRejected() {
        jdbc.execute("CREATE TABLE message_pipeline_clock(id BIGINT PRIMARY KEY, revision VARCHAR(64) NOT NULL)");
        rejected("incompatible column message_pipeline_clock.revision");
    }

    @Test
    void missingClockPrimaryKeyIsRejected() {
        jdbc.execute("CREATE TABLE message_pipeline_clock(id BIGINT NOT NULL, revision BIGINT NOT NULL)");
        rejected("incompatible message_pipeline_clock primary key");
    }

    @Test
    void missingRequiredMessageColumnIsRejected() {
        clock(38);
        jdbc.execute("ALTER TABLE messages DROP COLUMN client_request_fingerprint");
        rejected("missing column messages.client_request_fingerprint");
    }

    @Test
    void missingRevisionIndexIsRejectedWithoutCreatingIt() {
        clock(38);
        jdbc.execute("DROP INDEX ix_messages_revision");
        rejected("missing index ix_messages_revision");
    }

    @Test
    void wrongNamedIndexOrderIsNotAcceptedJustBecauseTheNameMatches() {
        clock(38);
        jdbc.execute("DROP INDEX ix_messages_revision");
        jdbc.execute("CREATE INDEX ix_messages_revision ON messages(id,revision)");
        rejected("incompatible index ix_messages_revision");
    }

    @Test
    void equivalentIndexUnderAnotherNameIsAcceptedWithoutDuplicateIndex() {
        clock(38);
        jdbc.execute("DROP INDEX ix_messages_revision");
        jdbc.execute("CREATE INDEX historical_revision_index ON messages(revision,id)");
        gate().afterPropertiesSet();
    }

    @Test
    void springCreatesValidationAfterEntityManagerAndBeforeTheClockConsumer() {
        clock(38);
        List<String> events = new ArrayList<>();
        try (AnnotationConfigApplicationContext context = context(events)) {
            context.refresh();
            assertNotNull(context.getBean(MessageRevisionService.class));
            assertEquals(List.of("entityManagerFactory", "validation", "validated", "consumer"), events);
        }
    }

    @Test
    void springRefusesTheLegacySchemaBeforeConstructingARequestConsumer() {
        List<String> events = new ArrayList<>();
        try (AnnotationConfigApplicationContext context = context(events)) {
            BeanCreationException error = assertThrows(BeanCreationException.class, context::refresh);
            assertTrue(error.getMessage().contains(MessagePipelineSchemaInitializer.NOT_READY));
            assertFalse(events.contains("consumer"));
        }
    }

    private AnnotationConfigApplicationContext context(List<String> events) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.addBeanFactoryPostProcessor(factory -> factory.addBeanPostProcessor(
                new org.springframework.beans.factory.config.BeanPostProcessor() {
                    @Override public Object postProcessBeforeInitialization(Object bean, String name) {
                        if (bean instanceof MessagePipelineSchemaInitializer) events.add("validation");
                        if (bean instanceof MessageRevisionService) events.add("consumer");
                        return bean;
                    }
                    @Override public Object postProcessAfterInitialization(Object bean, String name) {
                        if (bean instanceof MessagePipelineSchemaInitializer) events.add("validated");
                        return bean;
                    }
                }));
        // Register the real consumer FIRST, so the order assertion exercises @DependsOn,
        // not accidental registration order or a manually constructed service fixture.
        context.register(MessageRevisionService.class);
        context.register(MessagePipelineSchemaInitializer.class);
        context.registerBean("entityManagerFactory", Object.class,
                () -> { events.add("entityManagerFactory"); return new Object(); });
        context.registerBean("dataSource", DataSource.class, () -> source);
        context.registerBean("jdbcTemplate", JdbcTemplate.class, () -> jdbc);
        return context;
    }

    @Test
    void preparedClockKeepsTheRealLockAndRevisionUpdateTransactional() {
        clock(20);
        gate().afterPropertiesSet();
        MessageRevisionService service = new MessageRevisionService(jdbc);
        TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        long advanced = transaction.execute(status -> { service.lock(); return service.advance(); });
        assertEquals(21L, advanced);
        assertEquals(21L, service.current());
        assertThrows(IllegalArgumentException.class, () -> transaction.execute(status -> {
            service.lock();
            assertEquals(22L, service.advance());
            throw new IllegalArgumentException("synthetic rollback");
        }));
        assertEquals(21L, service.current());
    }

    @Test
    void migrationSourceSeedsAMissingClockFromTheHistoricalMaximumAndNormalizesOnlyNulls() throws Exception {
        jdbc.update("UPDATE messages SET revision=41 WHERE id=1");
        jdbc.update("INSERT INTO messages(id,sender_id,revision) VALUES(2,3,NULL)");
        migrationBaselineFromActualSource();
        assertEquals(41L, jdbc.queryForObject("SELECT revision FROM message_pipeline_clock WHERE id=1", Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT revision FROM messages WHERE id=2", Long.class));
        assertEquals(41L, jdbc.queryForObject("SELECT revision FROM messages WHERE id=1", Long.class));
        gate().afterPropertiesSet();
        migrationBaselineFromActualSource();
        assertEquals(41L, jdbc.queryForObject("SELECT revision FROM message_pipeline_clock WHERE id=1", Long.class));
        assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM messages", Long.class));
    }

    @Test
    void migrationSourcePreservesAnExistingClockHigherThanHistoricalRows() throws Exception {
        clock(88);
        migrationBaselineFromActualSource();
        migrationBaselineFromActualSource();
        assertEquals(88L, jdbc.queryForObject("SELECT revision FROM message_pipeline_clock WHERE id=1", Long.class));
        assertEquals(20L, jdbc.queryForObject("SELECT revision FROM messages WHERE id=1", Long.class));
        gate().afterPropertiesSet();
    }

    private void migrationBaselineFromActualSource() throws Exception {
        String sql;
        try (var stream = new org.springframework.core.io.ClassPathResource("db/manual/message-pipeline-v1.sql").getInputStream()) {
            sql = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).replaceAll("(?m)--[^\\r\\n]*", "");
        }
        // Execute the real portable clock/baseline statements, not a handwritten substitute.
        // MySQL-specific metadata/PREPARE/index clauses are verified against the real target separately.
        for (String expression : List.of(
                "(?is)CREATE TABLE IF NOT EXISTS message_pipeline_clock\\s*\\(.*?\\) ENGINE=InnoDB;",
                "(?is)UPDATE messages SET revision = 0 WHERE revision IS NULL;",
                "(?is)INSERT IGNORE INTO message_pipeline_clock\\(id, revision\\)\\s*SELECT 1, COALESCE\\(MAX\\(revision\\), 0\\) FROM messages;")) {
            var match = java.util.regex.Pattern.compile(expression).matcher(sql);
            assertTrue(match.find(), "Required migration source statement is absent");
            jdbc.execute(match.group().replace(" ENGINE=InnoDB", ""));
        }
    }
}
