package com.nexus.chat.config;

import com.nexus.chat.service.PublicStorageBaseline;
import com.nexus.chat.service.PublicQuotaLedger;
import com.nexus.chat.service.agent.WorkspaceQuotaLifecycle;
import com.nexus.chat.service.agent.WorkspaceQuotaRecovery;
import com.nexus.chat.service.agent.KnowledgeSourceLifecycle;
import com.nexus.chat.repository.agent.KnowledgeDocumentRepository;
import com.nexus.chat.repository.agent.KnowledgeBaseRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real SQL in a fresh H2 MySQL-mode schema, never a real account/database or server.
 * The small Spring context registers only named test beans: no application config scan. */
class SourceJournalSchemaInitializerTest {
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private MockEnvironment environment;

    @BeforeEach void isolatedDatabase() {
        dataSource = new DriverManagerDataSource("jdbc:h2:mem:source_schema_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        environment = new MockEnvironment();
    }
    @AfterEach void releaseMemoryDatabase() { jdbc.execute("SHUTDOWN"); }
    private void prepare() { new SourceJournalSchemaInitializer(dataSource, environment).afterPropertiesSet(); }
    private int tables(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='PUBLIC' AND TABLE_NAME=?", Integer.class, table.toUpperCase()); }
    private void retainedJournal() {
        jdbc.update("INSERT INTO workspace_source_journal(operation_id,owner_id,session_id,attachment_id,root_alias,target_relative,state,retry_attempts) VALUES ('retained',7,'as_retained','attachment','workspace-sql','as_retained/attachment','writing',3)");
    }

    @Test void missingJournalReallyFailsThenTheSameQueryWorksAfterPreparation() {
        WorkspaceQuotaLifecycle lifecycle = new WorkspaceQuotaLifecycle(jdbc, mock(PublicStorageBaseline.class));
        assertThrows(BadSqlGrammarException.class, lifecycle::pendingDeletes);
        prepare();
        assertDoesNotThrow(lifecycle::pendingDeletes);
        assertEquals(1, tables("workspace_quota_ledger"));
        assertEquals(1, tables("workspace_source_journal"));
        assertEquals(1, tables("kb_source_journal"));
    }

    @Test void quotaOffDeletionUsesActualJournalAndRecoveryConfirmsAbsence() {
        jdbc.execute("CREATE TABLE agent_workspace(id BIGINT PRIMARY KEY,user_id BIGINT,session_id VARCHAR(64),attachments_json VARCHAR(100),tasks_json VARCHAR(100))");
        jdbc.execute("CREATE TABLE agent_workspace_upload(workspace_id BIGINT,file_bytes BLOB)");
        jdbc.update("INSERT INTO agent_workspace VALUES (1,7,'as_delete','[]','[]')");
        WorkspaceQuotaLifecycle real = new WorkspaceQuotaLifecycle(jdbc, mock(PublicStorageBaseline.class));
        assertThrows(BadSqlGrammarException.class, () -> real.begin(7, "as_delete", "workspace", 0, 0, true));
        prepare();
        String operation = real.begin(7, "as_delete", "workspace", 0, 0, true);
        assertEquals(1, real.pendingDeletes().size());
        jdbc.update("DELETE FROM agent_workspace WHERE id=1");
        WorkspaceQuotaLifecycle lifecycle = spy(real);
        // The mutex is an independent filesystem boundary, not part of this SQL regression.
        doAnswer(call -> ((Supplier<?>) call.getArgument(2)).get()).when(lifecycle).locked(anyLong(), anyString(), any());
        new WorkspaceQuotaRecovery(lifecycle).retryDeletes();
        assertEquals("verified", jdbc.queryForObject("SELECT state FROM workspace_source_journal WHERE operation_id=?", String.class, operation));
        assertTrue(real.pendingDeletes().isEmpty());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM workspace_quota_ledger WHERE owner_id=7 AND session_id='as_delete'", Integer.class));
    }

    @Test void repeatedPreparationKeepsBalancesAndSourceRows() {
        prepare(); retainedJournal();
        jdbc.update("INSERT INTO workspace_quota_ledger VALUES (7,'as_retained',99,TRUE)");
        prepare(); prepare();
        assertEquals(99L, jdbc.queryForObject("SELECT charged_bytes FROM workspace_quota_ledger WHERE owner_id=7", Long.class));
        assertEquals(3, jdbc.queryForObject("SELECT retry_attempts FROM workspace_source_journal WHERE operation_id='retained'", Integer.class));
        assertEquals("writing", jdbc.queryForObject("SELECT state FROM workspace_source_journal WHERE operation_id='retained'", String.class));
    }

    @Test void compatibleLegacyRetryColumnsAreAddedWithoutChangingMappings() {
        prepare(); retainedJournal();
        jdbc.execute("ALTER TABLE workspace_source_journal DROP COLUMN retry_attempts");
        jdbc.execute("ALTER TABLE workspace_source_journal DROP COLUMN retry_at");
        prepare();
        assertEquals(0, jdbc.queryForObject("SELECT retry_attempts FROM workspace_source_journal WHERE operation_id='retained'", Integer.class));
        assertNotNull(jdbc.queryForObject("SELECT retry_at FROM workspace_source_journal WHERE operation_id='retained'", java.sql.Timestamp.class));
        assertEquals("as_retained/attachment", jdbc.queryForObject("SELECT target_relative FROM workspace_source_journal WHERE operation_id='retained'", String.class));
    }

    @Test void unknownLedgerMeaningFailsInsteadOfInventingCharges() {
        prepare(); retainedJournal();
        jdbc.execute("ALTER TABLE workspace_quota_ledger DROP COLUMN quota_initialized");
        IllegalStateException failure = assertThrows(IllegalStateException.class, this::prepare);
        assertTrue(failure.getMessage().contains("workspace_quota_ledger.quota_initialized"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM workspace_source_journal", Integer.class));
    }

    @Test void incompatibleColumnTypeFailsClosed() {
        prepare(); retainedJournal();
        jdbc.execute("ALTER TABLE workspace_source_journal ALTER COLUMN owner_id VARCHAR(30) NOT NULL");
        IllegalStateException failure = assertThrows(IllegalStateException.class, this::prepare);
        assertTrue(failure.getMessage().contains("incompatible column workspace_source_journal.owner_id"));
        assertEquals("writing", jdbc.queryForObject("SELECT state FROM workspace_source_journal WHERE operation_id='retained'", String.class));
    }

    @Test void incompatibleDefaultsAreNotSilentlyAccepted() {
        prepare();
        jdbc.execute("ALTER TABLE workspace_source_journal ALTER COLUMN retry_attempts SET DEFAULT 9");
        assertTrue(assertThrows(IllegalStateException.class, this::prepare).getMessage().contains("retry_attempts"));
    }

    @Test void missingIndexIsPreparedAndTheSecondRunIsIdempotent() throws Exception {
        prepare();
        jdbc.execute("DROP INDEX idx_workspace_target");
        prepare(); prepare();
        try (Connection connection = dataSource.getConnection(); var indexes = connection.getMetaData().getIndexInfo(connection.getCatalog(), "PUBLIC", "WORKSPACE_SOURCE_JOURNAL", false, false)) {
            int count = 0;
            while (indexes.next()) if ("IDX_WORKSPACE_TARGET".equals(indexes.getString("INDEX_NAME"))) count++;
            assertEquals(3, count);
        }
    }

    @Test void incompatibleNamedIndexIsNotReplaced() {
        prepare();
        jdbc.execute("DROP INDEX idx_workspace_target");
        jdbc.execute("CREATE INDEX idx_workspace_target ON workspace_source_journal(owner_id)");
        assertTrue(assertThrows(IllegalStateException.class, this::prepare).getMessage().contains("incompatible index"));
    }

    @Test void similarlyNamedTablesCannotSupplyMissingIdentityColumns() {
        prepare();
        jdbc.execute("ALTER TABLE workspace_source_journal DROP COLUMN root_alias");
        jdbc.execute("CREATE TABLE workspaceXsourceXjournal(root_alias VARCHAR(32) NOT NULL)");
        IllegalStateException failure = assertThrows(IllegalStateException.class, this::prepare);
        assertTrue(failure.getMessage().contains("workspace_source_journal.root_alias"));
    }

    @Test void localMysqlDialectBranchAlsoPreparesAndValidates() {
        DataSource localMetadata = withMetadataUrl(dataSource, "jdbc:mysql://127.0.0.1:3306/nexus_chat");
        SourceJournalSchemaInitializer initializer = new SourceJournalSchemaInitializer(localMetadata, environment);
        assertDoesNotThrow(initializer::afterPropertiesSet);
        assertDoesNotThrow(initializer::afterPropertiesSet);
        assertEquals(1, tables("kb_source_journal"));
        assertEquals(1, tables("workspace_source_journal"));
    }

    @Test void publicProfileMissingSchemaIsValidationOnly() {
        environment.setActiveProfiles("public");
        assertTrue(assertThrows(IllegalStateException.class, this::prepare).getMessage().contains("validation-only"));
        assertEquals(0, tables("workspace_quota_ledger"));
    }

    @Test void mixedLocalAndPublicCannotEnableAutomaticDdl() {
        environment.setActiveProfiles("local", "public");
        environment.setProperty(SourceJournalSchemaInitializer.AUTO_PREPARE, "true");
        assertTrue(assertThrows(IllegalStateException.class, this::prepare).getMessage().contains("loopback"));
        assertEquals(0, tables("workspace_quota_ledger"));
    }

    @Test void explicitLocalValidationOnlyDoesNotCreateTables() {
        environment.setProperty(SourceJournalSchemaInitializer.AUTO_PREPARE, "false");
        assertThrows(IllegalStateException.class, this::prepare);
        assertEquals(0, tables("workspace_source_journal"));
    }

    @Test void remoteTargetWithDefaultProfileNeverRunsDdl() {
        DataSource remoteMetadata = withMetadataUrl(dataSource, "jdbc:mysql://db.example.invalid/nexus_chat");
        assertThrows(IllegalStateException.class, () -> new SourceJournalSchemaInitializer(remoteMetadata, environment).afterPropertiesSet());
        assertEquals(0, tables("workspace_quota_ledger"));
        environment.setProperty(SourceJournalSchemaInitializer.AUTO_PREPARE, "true");
        assertThrows(IllegalStateException.class, () -> new SourceJournalSchemaInitializer(remoteMetadata, environment).afterPropertiesSet());
        assertEquals(0, tables("kb_source_journal"));
    }

    @Test void completePublicSchemaValidatesWithoutChangingRows() {
        prepare(); retainedJournal();
        environment.setActiveProfiles("public");
        assertDoesNotThrow(this::prepare);
        assertEquals(3, jdbc.queryForObject("SELECT retry_attempts FROM workspace_source_journal WHERE operation_id='retained'", Integer.class));
    }

    @Test void localTargetClassificationRejectsUnknownOrSystemTargets() {
        assertTrue(SourceJournalSchemaInitializer.localDatabase("jdbc:mysql://localhost:3306/nexus_chat?useSSL=false", "MySQL"));
        assertTrue(SourceJournalSchemaInitializer.localDatabase("jdbc:mariadb://[::1]:3306/nexus_chat", "MariaDB"));
        assertFalse(SourceJournalSchemaInitializer.localDatabase("jdbc:mysql://db.example.invalid/nexus_chat", "MySQL"));
        assertFalse(SourceJournalSchemaInitializer.localDatabase("jdbc:mysql://localhost/mysql", "MySQL"));
        assertFalse(SourceJournalSchemaInitializer.localDatabase("jdbc:mysql://localhost/", "MySQL"));
        assertFalse(SourceJournalSchemaInitializer.localDatabase("jdbc:h2:file:./user-data", "H2"));
        assertFalse(SourceJournalSchemaInitializer.localDatabase(null, "MySQL"));
    }

    @Test void databaseFailuresDoNotExposeDriverMessagesOrCredentials() throws Exception {
        DataSource unavailable = mock(DataSource.class);
        when(unavailable.getConnection()).thenThrow(new SQLException("synthetic-private-driver-details", "08001"));
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> new SourceJournalSchemaInitializer(unavailable, environment).afterPropertiesSet());
        assertTrue(failure.getMessage().contains("08001"));
        assertFalse(failure.getMessage().contains("synthetic-private-driver-details"));
        assertNull(failure.getCause());
    }

    @Test void reviewedManualWorkspaceDdlMatchesStartupValidation() throws Exception {
        String source = Files.readString(Path.of("src/main/resources/db/manual/workspace-quota-source-v1.sql"));
        String sql = source.lines().filter(line -> !line.stripLeading().startsWith("--")).reduce("", (a, b) -> a + "\n" + b);
        for (String statement : sql.split(";")) if (!statement.isBlank()) jdbc.execute(statement);
        // KB is a separate manual source; local prepare can add that missing journal.
        prepare();
        environment.setProperty(SourceJournalSchemaInitializer.AUTO_PREPARE, "false");
        assertDoesNotThrow(this::prepare);
    }

    @Test void springCreatesSchemaBeforeBothRealJournalConsumers() {
        AtomicBoolean checked = new AtomicBoolean();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(environment);
            context.registerBean("entityManagerFactory", Object.class, Object::new);
            context.registerBean(DataSource.class, () -> dataSource);
            context.registerBean(JdbcTemplate.class, () -> jdbc);
            context.registerBean(PublicStorageBaseline.class, () -> mock(PublicStorageBaseline.class));
            context.registerBean(PublicQuotaLedger.class, () -> mock(PublicQuotaLedger.class));
            context.registerBean(KnowledgeDocumentRepository.class, () -> mock(KnowledgeDocumentRepository.class));
            context.registerBean(KnowledgeBaseRepository.class, () -> mock(KnowledgeBaseRepository.class));
            // Register consumers first deliberately; their DependsOn must resolve the later initializer.
            context.register(WorkspaceQuotaLifecycle.class, KnowledgeSourceLifecycle.class);
            context.registerBean("sourceConsumer", InitializingBean.class, () -> () -> {
                assertTrue(context.getBean(WorkspaceQuotaLifecycle.class).pendingDeletes().isEmpty());
                assertTrue(context.getBean(KnowledgeSourceLifecycle.class).pendingWrites().isEmpty());
                checked.set(true);
            });
            context.register(SourceJournalSchemaInitializer.class);
            context.refresh();
            assertTrue(checked.get());
        }
    }

    private static DataSource withMetadataUrl(DataSource delegate, String url) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class[]{DataSource.class}, (proxy, method, arguments) -> {
            try {
                Object result = method.invoke(delegate, arguments);
                if (!(result instanceof Connection connection)) return result;
                DatabaseMetaData metadata = connection.getMetaData();
                DatabaseMetaData view = (DatabaseMetaData) Proxy.newProxyInstance(DatabaseMetaData.class.getClassLoader(), new Class[]{DatabaseMetaData.class}, (unused, call, args) -> {
                    if (call.getName().equals("getURL")) return url;
                    if (call.getName().equals("getDatabaseProductName")) return "MySQL";
                    try { return call.invoke(metadata, args); } catch (InvocationTargetException error) { throw error.getCause(); }
                });
                return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class[]{Connection.class}, (unused, call, args) -> {
                    if (call.getName().equals("getMetaData")) return view;
                    try { return call.invoke(connection, args); } catch (InvocationTargetException error) { throw error.getCause(); }
                });
            } catch (InvocationTargetException error) { throw error.getCause(); }
        });
    }
}
