package com.nexus.chat.config;

import com.nexus.chat.model.Message;
import com.nexus.chat.service.MessageSubmission;
import jakarta.persistence.Column;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatParticipantSchemaTest {
    @Test
    void featureOffDoesNotInspectAnyM3Table() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        MockEnvironment environment = new MockEnvironment()
                .withProperty("agent.chat-participant.enabled", "false");

        ChatParticipantSchema schema = new ChatParticipantSchema(environment, jdbc);

        assertFalse(schema.enabled());
        verifyNoInteractions(jdbc);
        assertThrows(com.nexus.chat.exception.BusinessException.class, schema::requireEnabled);
    }

    @Test
    void featureOnRejectsSchemaInspectionFailureAtStartup() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        MockEnvironment environment = new MockEnvironment()
                .withProperty("agent.chat-participant.enabled", "true")
                .withProperty("spring.jpa.hibernate.ddl-auto", "none");
        doThrow(new DataAccessResourceFailureException("schema unavailable"))
                .when(jdbc).execute(any(ConnectionCallback.class));

        assertThrows(IllegalStateException.class, () -> new ChatParticipantSchema(environment, jdbc));
    }

    @Test
    void featureOnRejectsHibernateUpdateBeforeSchemaInspection() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        MockEnvironment environment = new MockEnvironment()
                .withProperty("agent.chat-participant.enabled", "true")
                .withProperty("spring.jpa.hibernate.ddl-auto", "update");

        assertThrows(IllegalStateException.class, () -> new ChatParticipantSchema(environment, jdbc));
        verifyNoInteractions(jdbc);
    }

    // SOURCE ONLY / NOT RUN. Mock JDBC/MySQL-shaped metadata, not a server, H2 migration or SQL application.
    // Original feature-off/inspection-failure/update assertions above are retained unchanged.
    @Test
    void missingFeaturePropertyStillHasZeroConnectionOrQueriesEvenWithLegacyUpdate() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ChatParticipantSchema schema = new ChatParticipantSchema(new MockEnvironment()
                .withProperty("spring.jpa.hibernate.ddl-auto", "update"), jdbc);
        assertFalse(schema.enabled());
        verifyNoInteractions(jdbc);
        assertThrows(com.nexus.chat.exception.BusinessException.class, schema::requireEnabled);
    }

    @Test
    void completeSyntheticV2IsAcceptedUsingOnlyReadOnlyInspection() throws Exception {
        for (String ddl : List.of("none", "validate")) {
            SchemaFixture fixture = new SchemaFixture();
            fixture.environment.withProperty("spring.jpa.hibernate.ddl-auto", ddl);
            ChatParticipantSchema schema = new ChatParticipantSchema(fixture.environment, fixture.jdbc);
            assertTrue(schema.enabled());
            assertDoesNotThrow(schema::requireEnabled);
            assertEquals("m3-agent-participant-v2", ChatParticipantSchema.VERSION);
            assertEquals("2026_12_18_m3_agent_participant_v2.sql", ChatParticipantSchema.SCRIPT);
            assertFalse(fixture.sql.isEmpty());
            assertTrue(fixture.sql.stream().allMatch(query -> query.startsWith("SELECT ")));
            verify(fixture.connection, never()).commit();
            verify(fixture.connection, never()).rollback();
            verify(fixture.connection, never()).setAutoCommit(anyBoolean());
            verify(fixture.jdbc, times(1)).execute(ArgumentMatchers.<ConnectionCallback<Void>>any());
        }
    }

    @Test
    void everyAutomaticDdlSettingIsRejectedBeforeConnectionInspection() {
        for (Map.Entry<String, String> setting : Map.of(
                "spring.jpa.hibernate.ddl-auto", "create-drop",
                "spring.jpa.properties.hibernate.hbm2ddl.auto", "update",
                "spring.jpa.generate-ddl", "true",
                "spring.jpa.properties.jakarta.persistence.schema-generation.database.action", "create",
                "spring.jpa.properties.jakarta.persistence.schema-generation.scripts.action", "create").entrySet()) {
            JdbcTemplate jdbc = mock(JdbcTemplate.class);
            MockEnvironment environment = new MockEnvironment().withProperty("agent.chat-participant.enabled", "true")
                    .withProperty("spring.jpa.hibernate.ddl-auto", "none").withProperty(setting.getKey(), setting.getValue());
            assertThrows(IllegalStateException.class, () -> new ChatParticipantSchema(environment, jdbc));
            verifyNoInteractions(jdbc);
        }
    }

    @Test
    void h2MariaDbOldMysqlAndImplicitCatalogCannotStandInForTheTarget() throws Exception {
        for (String product : List.of("H2", "MariaDB")) {
            SchemaFixture fixture = new SchemaFixture();
            when(fixture.db.getDatabaseProductName()).thenReturn(product);
            fails(fixture, "MySQL 8 required");
        }
        SchemaFixture old = new SchemaFixture();
        when(old.db.getDatabaseProductVersion()).thenReturn("8.0.15");
        fails(old, "MySQL 8.0.16+");
        SchemaFixture nextMajor = new SchemaFixture();
        when(nextMajor.db.getDatabaseMajorVersion()).thenReturn(9);
        fails(nextMajor, "MySQL 8 required");
        SchemaFixture implicit = new SchemaFixture();
        when(implicit.connection.getCatalog()).thenReturn(null);
        fails(implicit, "explicit database required");
    }

    @Test
    void bothExactMigrationStampsAreMandatoryRegardlessOfOtherSchemaFacts() throws Exception {
        for (String version : List.of("m3-agent-participant-v1", "m3-agent-participant-v2")) {
            SchemaFixture missing = new SchemaFixture();
            missing.stamps.remove(version);
            fails(missing, "migration " + version);
            SchemaFixture wrongScript = new SchemaFixture();
            wrongScript.stamps.get(version).get(0).put("script_name", "not-the-approved-script.sql");
            fails(wrongScript, "migration " + version);
            SchemaFixture duplicate = new SchemaFixture();
            duplicate.stamps.get(version).add(new LinkedHashMap<>(duplicate.stamps.get(version).get(0)));
            fails(duplicate, "migration " + version);
            SchemaFixture wrongSpelling = new SchemaFixture();
            wrongSpelling.stamps.get(version).get(0).put("version", version.toUpperCase(java.util.Locale.ROOT));
            fails(wrongSpelling, "migration " + version);
        }
    }

    @Test
    void v2StampWithoutTableAndLegacyNotNullSenderFailFast() throws Exception {
        SchemaFixture missing = new SchemaFixture();
        missing.columns.remove("message_write_authorizations");
        fails(missing, "missing message_write_authorizations.id");
        SchemaFixture legacy = new SchemaFixture();
        legacy.column("messages", "sender_id").put("NULLABLE", DatabaseMetaData.columnNoNulls);
        fails(legacy, "incompatible messages.sender_id");
        Column mapping = Message.class.getDeclaredField("senderId").getAnnotation(Column.class);
        assertTrue(mapping.nullable());
        assertThrows(IllegalArgumentException.class, () -> MessageSubmission.user(10L, null,
                "human draft", Message.MessageType.text, null, "reply-1", null));
    }

    @Test
    void grantColumnsRequireExactLengthsNullableSignedTypesAndMicrosecondPrecision() throws Exception {
        List<Consumer<SchemaFixture>> mutations = List.of(
                f -> f.columns.get("message_write_authorizations").remove(f.column("message_write_authorizations", "payload_hash")),
                f -> f.column("message_write_authorizations", "consumed_client_msg_id").put("COLUMN_SIZE", 64),
                f -> f.column("message_write_authorizations", "consumed_message_id").put("NULLABLE", DatabaseMetaData.columnNoNulls),
                f -> f.column("message_write_authorizations", "target_chat_id").put("TYPE_NAME", "BIGINT UNSIGNED"));
        for (Consumer<SchemaFixture> mutation : mutations) {
            SchemaFixture fixture = new SchemaFixture();
            mutation.accept(fixture);
            fails(fixture, "message_write_authorizations");
        }
        SchemaFixture precision = new SchemaFixture();
        precision.physical("expires_at").put("DATETIME_PRECISION", 3);
        fails(precision, "DATETIME(6) required");
        for (Map.Entry<String, Object> change : Map.<String, Object>of(
                "COLUMN_TYPE", "datetime(3)", "COLUMN_DEFAULT", "CURRENT_TIMESTAMP", "EXTRA", "on update CURRENT_TIMESTAMP").entrySet()) {
            SchemaFixture fixture = new SchemaFixture();
            fixture.physical("expires_at").put(change.getKey(), change.getValue());
            fails(fixture, "message_write_authorizations.expires_at");
        }
        for (String name : List.of("actor_id", "consumed_client_msg_id")) {
            SchemaFixture fixture = new SchemaFixture();
            fixture.physical(name).put("COLLATION_NAME", "utf8mb4_general_ci");
            fails(fixture, "incompatible collation");
        }
    }

    @Test
    void grantRequestMessageTargetExpiryAndFkSupportIndexesMustBeComplete() throws Exception {
        List<Consumer<SchemaFixture>> mutations = List.of(
                f -> f.statistics.removeIf(row -> "uq_mwa_request".equals(row.get("INDEX_NAME"))),
                f -> f.statistic("uq_mwa_request", 3).put("COLUMN_NAME", "consumed_client_msg_id"),
                f -> f.statistic("uq_mwa_request", 2).put("SUB_PART", 32),
                f -> f.statistics.stream().filter(row -> "uq_mwa_request".equals(row.get("INDEX_NAME"))).forEach(row -> row.put("NON_UNIQUE", 1)),
                f -> f.statistic("uq_mwa_message", 1).put("IS_VISIBLE", "NO"),
                f -> f.statistics.removeIf(row -> "ix_mwa_target".equals(row.get("INDEX_NAME"))),
                f -> f.statistic("ix_mwa_expiry", 2).put("SEQ_IN_INDEX", 3),
                f -> f.statistics.removeIf(row -> "fk_mwa_actor".equals(row.get("INDEX_NAME"))));
        for (Consumer<SchemaFixture> mutation : mutations) {
            SchemaFixture fixture = new SchemaFixture();
            mutation.accept(fixture);
            fails(fixture, "index");
        }
        SchemaFixture oldPipelineIndex = new SchemaFixture();
        oldPipelineIndex.indexes.get("messages").removeIf(row -> "sender_request".equals(row.get("INDEX_NAME")));
        fails(oldPipelineIndex, "index messages");
    }

    @Test
    void originalSenderFkAndAllGrantFkTargetsDeleteAndUpdateRulesRemainMandatory() throws Exception {
        for (String rule : List.of("DELETE_RULE", "UPDATE_RULE")) {
            SchemaFixture sender = new SchemaFixture();
            sender.foreign("messages", "sender_user").put(rule,
                    rule.equals("DELETE_RULE") ? DatabaseMetaData.importedKeyRestrict : DatabaseMetaData.importedKeyCascade);
            fails(sender, "FK messages.sender_id");
        }
        List<Consumer<SchemaFixture>> mutations = List.of(
                f -> f.foreign("message_write_authorizations", "fk_mwa_actor").put("PKTABLE_NAME", "users"),
                f -> f.foreign("message_write_authorizations", "fk_mwa_source").put("DELETE_RULE", DatabaseMetaData.importedKeySetNull),
                f -> f.foreign("message_write_authorizations", "fk_mwa_message").put("UPDATE_RULE", DatabaseMetaData.importedKeyCascade),
                f -> f.foreigns.get("message_write_authorizations").remove(f.foreign("message_write_authorizations", "fk_mwa_reply")));
        for (Consumer<SchemaFixture> mutation : mutations) {
            SchemaFixture fixture = new SchemaFixture();
            mutation.accept(fixture);
            fails(fixture, "FK message_write_authorizations");
        }
        SchemaFixture crossCatalog = new SchemaFixture();
        crossCatalog.foreign("message_write_authorizations", "fk_mwa_target").put("PKTABLE_CAT", "another_database");
        fails(crossCatalog, "cross-catalog FK");
        SchemaFixture extraRemovalFk = new SchemaFixture();
        extraRemovalFk.constraints.add(row("CONSTRAINT_NAME", "fk_unapproved_membership", "CONSTRAINT_TYPE", "FOREIGN KEY", "ENFORCED", "YES"));
        fails(extraRemovalFk, "unexpected/incompatible constraint");
    }

    @Test
    void enforcedChecksCannotBeMissingWeakenedOrRegroupedToGrantAnotherBranch() throws Exception {
        SchemaFixture missing = new SchemaFixture();
        missing.constraints.remove(missing.constraint("ck_mwa_binding"));
        fails(missing, "missing constraint message_write_authorizations.ck_mwa_binding");
        SchemaFixture unenforced = new SchemaFixture();
        unenforced.constraint("ck_mwa_binding").put("ENFORCED", "NO");
        fails(unenforced, "enforced CHECK");
        for (Map.Entry<String, String> clause : Map.of(
                "ck_mwa_action", "1 = 1",
                "ck_mwa_state", "state IN ('draft', 'CONSUMED', 'REVOKED')",
                "ck_mwa_lifetime", "expires_at >= created_at",
                "ck_mwa_source", "trigger_type = 'AGENT_CONFIRMED_REPLY' AND agent_session_id IS NULL AND run_id IS NULL "
                        + "OR agent_session_id IS NOT NULL AND run_id IS NOT NULL",
                "ck_mwa_binding", "state = 'CONSUMED' AND consumed_client_msg_id IS NOT NULL AND consumed_message_id IS NOT NULL "
                        + "AND consumed_at IS NOT NULL AND consumed_at >= created_at "
                        + "AND (consumed_at < expires_at OR state IN ('DRAFT', 'REVOKED')) "
                        + "AND consumed_client_msg_id IS NULL AND consumed_message_id IS NULL AND consumed_at IS NULL").entrySet()) {
            SchemaFixture fixture = new SchemaFixture();
            fixture.constraint(clause.getKey()).put("CHECK_CLAUSE", clause.getValue());
            fails(fixture, "enforced CHECK");
        }
    }

    @Test
    void mysqlShapedCheckRenderingKeepsPredicateAndLogicalPrecedenceValidation() throws Exception {
        SchemaFixture fixture = new SchemaFixture();
        for (Map<String, Object> constraint : fixture.constraints) {
            if (!"CHECK".equals(constraint.get("CONSTRAINT_TYPE"))) continue;
            String clause = (String) constraint.get("CHECK_CLAUSE");
            String rendered = Pattern.compile("'[^']*'").matcher(clause).replaceAll("_utf8mb4$0");
            rendered = rendered.replaceAll("(?<![A-Za-z0-9_])([a-z_]+)(?![A-Za-z0-9_])", "`$1`");
            rendered = Pattern.compile("`[^`]+`\\s+IN\\s*\\([^)]*\\)|`[^`]+`\\s+IS\\s+(?:NOT\\s+)?NULL|"
                    + "`[^`]+`\\s*(?:>=|<=|=|<|>)\\s*(?:_utf8mb4'[^']*'|`[^`]+`)").matcher(rendered).replaceAll("($0)");
            constraint.put("CHECK_CLAUSE", "(" + rendered + ")");
        }
        assertTrue(new ChatParticipantSchema(fixture.environment, fixture.jdbc).enabled());
    }

    @Test
    void nonTransactionalTablesAndExistingClockDefectsStillFailWithoutRepair() throws Exception {
        SchemaFixture engine = new SchemaFixture();
        engine.tables.get(2).put("ENGINE", "MyISAM");
        fails(engine, "transactional InnoDB table required");
        SchemaFixture view = new SchemaFixture();
        view.tables.get(2).put("TABLE_TYPE", "VIEW");
        fails(view, "transactional InnoDB table required");
        SchemaFixture missing = new SchemaFixture();
        missing.clock.clear();
        fails(missing, "revision clock row missing");
        SchemaFixture behind = new SchemaFixture();
        behind.maximum.get(0).put("maximum", 101L);
        fails(behind, "revision clock behind stored messages");
        SchemaFixture duplicate = new SchemaFixture();
        duplicate.clock.add(row("id", 2L, "revision", 100L));
        fails(duplicate, "revision clock must contain only id=1");
        assertTrue(behind.sql.stream().allMatch(query -> query.startsWith("SELECT ")));
    }

    @Test
    void explicitV3SessionActorModelContractIsRequiredAndInspectedReadOnly() throws Exception {
        SchemaFixture fixture = new SchemaFixture();
        assertTrue(new ChatParticipantSchema(fixture.environment, fixture.jdbc).enabled());
        assertEquals("m3-agent-participant-v3", ChatParticipantSchema.DRAFT_VERSION);
        assertEquals("2026_12_18_m3_agent_participant_v3.sql", ChatParticipantSchema.DRAFT_SCRIPT);
        assertTrue(fixture.sql.stream().allMatch(query -> query.startsWith("SELECT ")));
        verify(fixture.connection, never()).commit();
        verify(fixture.connection, never()).rollback();
    }

    @Test
    void v3MissingStampAndActorModelSessionRunShapeCannotIssueAnInferredBinding() throws Exception {
        for (Consumer<SchemaFixture> mutation : List.<Consumer<SchemaFixture>>of(
                f -> f.stamps.remove("m3-agent-participant-v3"),
                f -> f.stamps.get("m3-agent-participant-v3").get(0).put("script_name", "wrong-v3.sql"),
                f -> f.stamps.get("m3-agent-participant-v3").add(new LinkedHashMap<>(f.stamps.get("m3-agent-participant-v3").get(0))))) {
            SchemaFixture fixture = new SchemaFixture(); mutation.accept(fixture);
            fails(fixture, "migration m3-agent-participant-v3");
        }
        for (Consumer<SchemaFixture> mutation : List.<Consumer<SchemaFixture>>of(
                f -> f.columns.remove("agent_session_actor_bindings"),
                f -> f.column("agent_session_actor_bindings", "agent_id").put("COLUMN_SIZE", 32),
                f -> f.column("agent_session_actor_bindings", "owner_user_id").put("NULLABLE", DatabaseMetaData.columnNullable),
                f -> f.bindingPhysical.get(0).put("COLLATION_NAME", "ascii_bin"),
                f -> f.bindingPhysical.stream().filter(row -> "provider_id".equals(row.get("COLUMN_NAME"))).findFirst().orElseThrow().put("COLUMN_TYPE", "bigint unsigned"),
                f -> f.bindingStatistics.removeIf(row -> "ix_asab_owner".equals(row.get("INDEX_NAME"))),
                f -> f.bindingStatistics.get(0).put("SUB_PART", 32),
                f -> f.bindingConstraints.stream().filter(row -> "ck_asab_version".equals(row.get("CONSTRAINT_NAME"))).findFirst().orElseThrow().put("CHECK_CLAUSE", "binding_version >= 0"),
                f -> f.bindingConstraints.stream().filter(row -> "ck_asab_ids".equals(row.get("CONSTRAINT_NAME"))).findFirst().orElseThrow().put("ENFORCED", "NO"),
                f -> f.bindingConstraints.add(row("CONSTRAINT_NAME", "fk_inferred_member", "CONSTRAINT_TYPE", "FOREIGN KEY", "ENFORCED", "YES")))) {
            SchemaFixture fixture = new SchemaFixture(); mutation.accept(fixture);
            fails(fixture, "binding");
            assertTrue(fixture.sql.stream().allMatch(query -> query.startsWith("SELECT ")));
        }
        SchemaFixture wrongOwnerTarget = new SchemaFixture();
        wrongOwnerTarget.foreign("agent_session_actor_bindings", "fk_asab_provider").put("PKTABLE_NAME", "users");
        fails(wrongOwnerTarget, "FK agent_session_actor_bindings.provider_id");
        SchemaFixture sessionKey = new SchemaFixture();
        sessionKey.foreign("agent_session_actor_bindings", "fk_asab_session").put("PKCOLUMN_NAME", "id");
        fails(sessionKey, "FK agent_session_actor_bindings.session_id");
        SchemaFixture autoUpdate = new SchemaFixture();
        autoUpdate.foreign("agent_session_actor_bindings", "fk_asab_actor").put("UPDATE_RULE", DatabaseMetaData.importedKeyCascade);
        fails(autoUpdate, "FK agent_session_actor_bindings.agent_id");
        SchemaFixture run = new SchemaFixture(); run.column("agent_run", "run_id").put("NULLABLE", DatabaseMetaData.columnNullable);
        fails(run, "agent_run.run_id");
        SchemaFixture engine = new SchemaFixture(); engine.bindingTables.get(1).put("ENGINE", "MyISAM");
        fails(engine, "transactional InnoDB binding/run table");
    }

    private static IllegalStateException fails(SchemaFixture fixture, String message) {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new ChatParticipantSchema(fixture.environment, fixture.jdbc));
        assertTrue(error.getMessage().contains(message), error.getMessage());
        return error;
    }

    private static Map<String, Object> row(Object... fields) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < fields.length; i += 2) result.put((String) fields[i], fields[i + 1]);
        return result;
    }

    /** All objects below are mocks/in-memory rows. No connection is opened by this fixture. */
    private static final class SchemaFixture {
        private static final String CATALOG = "synthetic_m3";
        private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
        private final Connection connection = mock(Connection.class);
        private final DatabaseMetaData db = mock(DatabaseMetaData.class);
        private final MockEnvironment environment = new MockEnvironment().withProperty("agent.chat-participant.enabled", "true")
                .withProperty("spring.jpa.hibernate.ddl-auto", "none");
        private final Map<String, List<Map<String, Object>>> columns = new HashMap<>();
        private final Map<String, List<Map<String, Object>>> indexes = new HashMap<>();
        private final Map<String, List<Map<String, Object>>> foreigns = new HashMap<>();
        private final Map<String, List<Map<String, Object>>> stamps = new HashMap<>();
        private final List<Map<String, Object>> physical = new ArrayList<>();
        private final List<Map<String, Object>> statistics = new ArrayList<>();
        private final List<Map<String, Object>> constraints = new ArrayList<>();
        private final List<Map<String, Object>> tables = new ArrayList<>();
        private final List<Map<String, Object>> bindingPhysical = new ArrayList<>();
        private final List<Map<String, Object>> bindingStatistics = new ArrayList<>();
        private final List<Map<String, Object>> bindingConstraints = new ArrayList<>();
        private final List<Map<String, Object>> bindingTables = new ArrayList<>();
        private final List<Map<String, Object>> clock = new ArrayList<>(List.of(row("id", 1L, "revision", 100L)));
        private final List<Map<String, Object>> maximum = new ArrayList<>(List.of(row("maximum", 99L)));
        private final List<String> sql = new ArrayList<>();

        private SchemaFixture() throws SQLException {
            addColumn("schema_migrations", "version", Types.VARCHAR, 64, false);
            addColumn("schema_migrations", "script_name", Types.VARCHAR, 128, false);
            addColumn("schema_migrations", "applied_at", Types.TIMESTAMP, 0, false);
            addIndex("schema_migrations", "PRIMARY", false, "version");
            stamps.put("m3-agent-participant-v1", new ArrayList<>(List.of(row("version", "m3-agent-participant-v1", "script_name", "2026_12_17_m3_agent_participant_v1.sql"))));
            stamps.put("m3-agent-participant-v2", new ArrayList<>(List.of(row("version", "m3-agent-participant-v2", "script_name", "2026_12_18_m3_agent_participant_v2.sql"))));
            stamps.put("m3-agent-participant-v3", new ArrayList<>(List.of(row("version", "m3-agent-participant-v3", "script_name", "2026_12_18_m3_agent_participant_v3.sql"))));
            for (String table : List.of("users", "chats", "messages")) addColumn(table, "id", Types.BIGINT, 0, false);
            addColumn("messages", "chat_id", Types.BIGINT, 0, false);
            addColumn("messages", "sender_id", Types.BIGINT, 0, true);
            addColumn("messages", "client_message_id", Types.VARCHAR, 36, true);
            addColumn("messages", "client_request_id", Types.VARCHAR, 128, true);
            addColumn("messages", "client_request_fingerprint", Types.VARCHAR, 64, true);
            for (String name : List.of("sequence_number", "revision", "reply_to_message_id")) addColumn("messages", name, Types.BIGINT, 0, true);
            addIndex("messages", "client_message", false, "client_message_id");
            addIndex("messages", "sender_request", true, "sender_id", "client_request_id");
            addIndex("messages", "revision_cursor", true, "revision", "id");
            addIndex("messages", "reply", true, "reply_to_message_id");
            addForeign("messages", "sender_user", "sender_id", "users", DatabaseMetaData.importedKeyCascade);
            addForeign("messages", "chat", "chat_id", "chats", DatabaseMetaData.importedKeyCascade);
            addColumn("agent_actors", "id", Types.VARCHAR, 64, false);
            addColumn("agent_actors", "display_name", Types.VARCHAR, 100, false);
            addColumn("agent_actors", "avatar_url", Types.VARCHAR, 500, true);
            addColumn("agent_actors", "active", Types.TINYINT, 1, false);
            for (String name : List.of("created_at", "updated_at")) addColumn("agent_actors", name, Types.TIMESTAMP, 0, false);
            addIndex("agent_actors", "PRIMARY", false, "id");
            addColumn("chat_agent_participants", "chat_id", Types.BIGINT, 0, false);
            addColumn("chat_agent_participants", "agent_id", Types.VARCHAR, 64, false);
            addColumn("chat_agent_participants", "joined_at", Types.TIMESTAMP, 0, false);
            addIndex("chat_agent_participants", "PRIMARY", false, "chat_id", "agent_id");
            addIndex("chat_agent_participants", "actor_chat", true, "agent_id", "chat_id");
            addForeign("chat_agent_participants", "chat", "chat_id", "chats", DatabaseMetaData.importedKeyCascade);
            addForeign("chat_agent_participants", "actor", "agent_id", "agent_actors", DatabaseMetaData.importedKeyCascade);
            for (String name : List.of("message_id", "invoking_user_id")) addColumn("message_author_metadata", name, Types.BIGINT, 0, false);
            addColumn("message_author_metadata", "author_type", Types.VARCHAR, 16, false);
            addColumn("message_author_metadata", "author_id", Types.VARCHAR, 64, false);
            addColumn("message_author_metadata", "trigger_type", Types.VARCHAR, 32, false);
            for (String name : List.of("agent_session_id", "run_id")) addColumn("message_author_metadata", name, Types.VARCHAR, 64, true);
            addColumn("message_author_metadata", "source_message_id", Types.BIGINT, 0, true);
            addColumn("message_author_metadata", "created_at", Types.TIMESTAMP, 0, false);
            addIndex("message_author_metadata", "PRIMARY", false, "message_id");
            addIndex("message_author_metadata", "actor", true, "author_type", "author_id", "message_id");
            addIndex("message_author_metadata", "invoker", true, "invoking_user_id", "message_id");
            addForeign("message_author_metadata", "message", "message_id", "messages", DatabaseMetaData.importedKeyCascade);
            addForeign("message_author_metadata", "invoker", "invoking_user_id", "users", DatabaseMetaData.importedKeyRestrict);
            addForeign("message_author_metadata", "source", "source_message_id", "messages", DatabaseMetaData.importedKeySetNull);
            addColumn("message_pipeline_clock", "id", Types.BIGINT, 0, false);
            addColumn("message_pipeline_clock", "revision", Types.BIGINT, 0, false);
            addIndex("message_pipeline_clock", "PRIMARY", false, "id");
            addGrantColumn("id", Types.CHAR, "char(36)", 36, false);
            addGrantColumn("action", Types.VARCHAR, "varchar(32)", 32, false);
            addGrantColumn("state", Types.VARCHAR, "varchar(16)", 16, false);
            addGrantColumn("actor_type", Types.VARCHAR, "varchar(16)", 16, false);
            addGrantColumn("actor_id", Types.VARCHAR, "varchar(64)", 64, false);
            addGrantColumn("invoking_user_id", Types.BIGINT, "bigint", 0, false);
            addGrantColumn("target_chat_id", Types.BIGINT, "bigint", 0, false);
            addGrantColumn("payload_hash", Types.CHAR, "char(64)", 64, false);
            addGrantColumn("trigger_type", Types.VARCHAR, "varchar(32)", 32, false);
            for (String name : List.of("agent_session_id", "run_id")) addGrantColumn(name, Types.VARCHAR, "varchar(64)", 64, true);
            for (String name : List.of("source_message_id", "reply_to_message_id")) addGrantColumn(name, Types.BIGINT, "bigint", 0, true);
            for (String name : List.of("created_at", "expires_at")) addGrantColumn(name, Types.TIMESTAMP, "datetime(6)", 0, false);
            addGrantColumn("consumed_client_msg_id", Types.VARCHAR, "varchar(128)", 128, true);
            addGrantColumn("consumed_message_id", Types.BIGINT, "bigint", 0, true);
            addGrantColumn("consumed_at", Types.TIMESTAMP, "datetime(6)", 0, true);
            addGrantIndex("PRIMARY", false, "id");
            addGrantIndex("uq_mwa_request", false, "actor_type", "actor_id", "invoking_user_id", "consumed_client_msg_id");
            addGrantIndex("uq_mwa_message", false, "consumed_message_id");
            addGrantIndex("ix_mwa_target", true, "target_chat_id", "actor_id", "invoking_user_id");
            addGrantIndex("ix_mwa_expiry", true, "state", "expires_at");
            for (String name : List.of("actor", "invoker", "target", "source", "reply", "message")) {
                String column = switch (name) { case "actor" -> "actor_id"; case "invoker" -> "invoking_user_id";
                    case "target" -> "target_chat_id"; case "source" -> "source_message_id"; case "reply" -> "reply_to_message_id"; default -> "consumed_message_id"; };
                String target = switch (name) { case "actor" -> "agent_actors"; case "invoker" -> "users"; case "target" -> "chats"; default -> "messages"; };
                addForeign("message_write_authorizations", "fk_mwa_" + name, column, target, DatabaseMetaData.importedKeyCascade);
                constraints.add(row("CONSTRAINT_NAME", "fk_mwa_" + name, "CONSTRAINT_TYPE", "FOREIGN KEY", "ENFORCED", "YES"));
                if (!List.of("target", "message").contains(name)) addGrantIndex("fk_mwa_" + name, true, column);
            }
            constraints.add(row("CONSTRAINT_NAME", "PRIMARY", "CONSTRAINT_TYPE", "PRIMARY KEY", "ENFORCED", "YES"));
            for (String name : List.of("uq_mwa_request", "uq_mwa_message")) constraints.add(row("CONSTRAINT_NAME", name, "CONSTRAINT_TYPE", "UNIQUE", "ENFORCED", "YES"));
            Map<String, String> clauses = new LinkedHashMap<>();
            clauses.put("ck_mwa_action", "action = 'AGENT_REPLY_PUBLISH'");
            clauses.put("ck_mwa_actor", "actor_type = 'AGENT'");
            clauses.put("ck_mwa_state", "state IN ('DRAFT', 'CONSUMED', 'REVOKED')");
            clauses.put("ck_mwa_source", "trigger_type = 'AGENT_CONFIRMED_REPLY' AND ((agent_session_id IS NULL AND run_id IS NULL) OR (agent_session_id IS NOT NULL AND run_id IS NOT NULL))");
            clauses.put("ck_mwa_lifetime", "expires_at > created_at");
            clauses.put("ck_mwa_binding", "(state = 'CONSUMED' AND consumed_client_msg_id IS NOT NULL AND consumed_message_id IS NOT NULL "
                    + "AND consumed_at IS NOT NULL AND consumed_at >= created_at AND consumed_at < expires_at) "
                    + "OR (state IN ('DRAFT', 'REVOKED') AND consumed_client_msg_id IS NULL AND consumed_message_id IS NULL AND consumed_at IS NULL)");
            clauses.forEach((name, clause) -> constraints.add(row("CONSTRAINT_NAME", name, "CONSTRAINT_TYPE", "CHECK", "ENFORCED", "YES", "CHECK_CLAUSE", clause)));
            for (String table : List.of("messages", "message_author_metadata", "message_write_authorizations"))
                tables.add(row("TABLE_NAME", table, "TABLE_TYPE", "BASE TABLE", "ENGINE", "InnoDB"));
            addColumn("agent_session", "session_id", Types.VARCHAR, 64, false);
            addColumn("agent_session", "user_id", Types.BIGINT, 0, false);
            addColumn("agent_session", "bound_chat_id", Types.BIGINT, 0, true);
            addIndex("agent_session", "session_key", false, "session_id");
            for (String name : List.of("id", "user_id")) {
                addColumn("model_credentials", name, Types.BIGINT, 0, false);
                addColumn("agent_run", name, Types.BIGINT, 0, false);
            }
            addColumn("model_credentials", "purpose", Types.VARCHAR, 20, false);
            addColumn("model_credentials", "default_model", Types.VARCHAR, 120, true);
            for (String name : List.of("session_id", "run_id")) addColumn("agent_run", name, Types.VARCHAR, 64, false);
            addColumn("agent_run", "status", Types.VARCHAR, 24, false);
            addColumn("agent_run", "finished_at", Types.TIMESTAMP, 0, true);
            addColumn("agent_run", "payload_json", Types.LONGVARCHAR, 0, false);
            addIndex("agent_run", "run_key", false, "run_id");
            for (String name : List.of("session_id", "agent_id")) addBindingColumn(name, Types.VARCHAR, "varchar(64)", 64);
            for (String name : List.of("owner_user_id", "target_chat_id", "provider_id", "binding_version")) addBindingColumn(name, Types.BIGINT, "bigint", 0);
            addBindingColumn("model_name", Types.VARCHAR, "varchar(120)", 120);
            addBindingColumn("created_at", Types.TIMESTAMP, "datetime(6)", 0);
            addBindingIndex("PRIMARY", false, "session_id");
            addBindingIndex("ix_asab_owner", true, "owner_user_id", "session_id");
            addBindingIndex("ix_asab_actor", true, "agent_id", "target_chat_id");
            addBindingIndex("ix_asab_provider", true, "provider_id");
            addBindingIndex("ix_asab_target", true, "target_chat_id");
            bindingConstraints.add(row("CONSTRAINT_NAME", "PRIMARY", "CONSTRAINT_TYPE", "PRIMARY KEY", "ENFORCED", "YES"));
            for (String name : List.of("session", "owner", "target", "actor", "provider")) {
                String column = switch (name) { case "session" -> "session_id"; case "owner" -> "owner_user_id";
                    case "target" -> "target_chat_id"; case "actor" -> "agent_id"; default -> "provider_id"; };
                String target = switch (name) { case "session" -> "agent_session"; case "owner" -> "users";
                    case "target" -> "chats"; case "actor" -> "agent_actors"; default -> "model_credentials"; };
                addForeign("agent_session_actor_bindings", "fk_asab_" + name, column, target, DatabaseMetaData.importedKeyCascade);
                if (name.equals("session")) foreign("agent_session_actor_bindings", "fk_asab_session").put("PKCOLUMN_NAME", "session_id");
                bindingConstraints.add(row("CONSTRAINT_NAME", "fk_asab_" + name, "CONSTRAINT_TYPE", "FOREIGN KEY", "ENFORCED", "YES"));
            }
            Map.of("ck_asab_ids", "owner_user_id > 0 AND target_chat_id > 0 AND provider_id > 0",
                    "ck_asab_version", "binding_version > 0", "ck_asab_model", "model_name <> ''").forEach((name, clause) ->
                    bindingConstraints.add(row("CONSTRAINT_NAME", name, "CONSTRAINT_TYPE", "CHECK", "ENFORCED", "YES", "CHECK_CLAUSE", clause)));
            for (String table : List.of("agent_session_actor_bindings", "agent_run"))
                bindingTables.add(row("TABLE_NAME", table, "TABLE_TYPE", "BASE TABLE", "ENGINE", "InnoDB"));
            when(connection.getMetaData()).thenReturn(db);
            when(connection.getCatalog()).thenReturn(CATALOG);
            when(db.getDatabaseProductName()).thenReturn("MySQL");
            when(db.getDatabaseMajorVersion()).thenReturn(8);
            when(db.getDatabaseProductVersion()).thenReturn("8.0.41");
            when(db.getColumns(eq(CATALOG), isNull(), anyString(), anyString())).thenAnswer(call ->
                    rows(columns.getOrDefault(call.getArgument(2), List.of()).stream()
                            .filter(row -> call.getArgument(3).equals(row.get("COLUMN_NAME"))).toList()));
            when(db.getIndexInfo(eq(CATALOG), isNull(), anyString(), anyBoolean(), eq(false))).thenAnswer(call ->
                    rows(indexes.getOrDefault(call.getArgument(2), List.of()).stream()
                            .filter(row -> !call.<Boolean>getArgument(3) || row.get("NON_UNIQUE").equals(0)).toList()));
            when(db.getImportedKeys(eq(CATALOG), isNull(), anyString())).thenAnswer(call -> rows(foreigns.getOrDefault(call.getArgument(2), List.of())));
            when(connection.prepareStatement(anyString())).thenAnswer(call -> prepared(call.getArgument(0)));
            when(connection.createStatement()).thenAnswer(call -> {
                Statement statement = mock(Statement.class);
                when(statement.executeQuery(anyString())).thenAnswer(query -> {
                    String text = query.getArgument(0);
                    sql.add(text);
                    if (text.equals("SELECT id, revision FROM message_pipeline_clock")) return rows(clock);
                    if (text.equals("SELECT COALESCE(MAX(revision),0) FROM messages")) return rows(maximum);
                    throw new AssertionError("Unexpected or non-read-only SQL: " + text);
                });
                return statement;
            });
            when(jdbc.execute(ArgumentMatchers.<ConnectionCallback<Void>>any())).thenAnswer(call ->
                    call.<ConnectionCallback<Void>>getArgument(0).doInConnection(connection));
        }

        private PreparedStatement prepared(String text) throws SQLException {
            assertTrue(text.startsWith("SELECT "), text);
            sql.add(text);
            PreparedStatement query = mock(PreparedStatement.class);
            Map<Integer, String> parameters = new HashMap<>();
            doAnswer(call -> { parameters.put(call.getArgument(0), call.getArgument(1)); return null; })
                    .when(query).setString(anyInt(), anyString());
            when(query.executeQuery()).thenAnswer(call -> {
                if (text.contains("FROM schema_migrations")) return rows(stamps.getOrDefault(parameters.get(1), List.of()));
                assertEquals(CATALOG, parameters.get(1));
                if (text.contains("FROM information_schema.TABLES")) return rows(text.contains("agent_session_actor_bindings") ? bindingTables : tables);
                if ("agent_session_actor_bindings".equals(parameters.get(2))) {
                    if (text.contains("FROM information_schema.COLUMNS")) return rows(bindingPhysical);
                    if (text.contains("FROM information_schema.STATISTICS")) return rows(bindingStatistics);
                    if (text.contains("FROM information_schema.TABLE_CONSTRAINTS")) return rows(bindingConstraints);
                    throw new AssertionError("Unexpected binding metadata SQL: " + text);
                }
                assertEquals("message_write_authorizations", parameters.get(2));
                if (text.contains("FROM information_schema.COLUMNS")) return rows(physical);
                if (text.contains("FROM information_schema.STATISTICS")) return rows(statistics);
                if (text.contains("FROM information_schema.TABLE_CONSTRAINTS")) return rows(constraints);
                throw new AssertionError("Unexpected metadata SQL: " + text);
            });
            return query;
        }

        private void addColumn(String table, String name, int type, int length, boolean nullable) {
            String typeName = switch (type) { case Types.BIGINT -> "BIGINT"; case Types.CHAR -> "CHAR";
                case Types.VARCHAR -> "VARCHAR"; case Types.TINYINT -> "TINYINT"; case Types.LONGVARCHAR -> "LONGTEXT"; default -> "TIMESTAMP"; };
            columns.computeIfAbsent(table, ignored -> new ArrayList<>()).add(row("TABLE_NAME", table, "COLUMN_NAME", name,
                    "TYPE_NAME", typeName, "DATA_TYPE", type, "COLUMN_SIZE", length,
                    "NULLABLE", nullable ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls));
        }

        private void addGrantColumn(String name, int type, String physicalType, int length, boolean nullable) {
            addColumn("message_write_authorizations", name, type, length, nullable);
            if (physicalType.startsWith("datetime")) column("message_write_authorizations", name).put("TYPE_NAME", "DATETIME");
            String charset = null, collation = null;
            if (type == Types.CHAR || type == Types.VARCHAR) {
                charset = name.equals("actor_id") ? "utf8mb4" : "ascii";
                collation = name.equals("actor_id") ? "utf8mb4_unicode_ci" : "ascii_bin";
            }
            physical.add(row("COLUMN_NAME", name, "COLUMN_TYPE", physicalType, "IS_NULLABLE", nullable ? "YES" : "NO",
                    "COLUMN_DEFAULT", null, "EXTRA", "", "GENERATION_EXPRESSION", "", "CHARACTER_SET_NAME", charset,
                    "COLLATION_NAME", collation, "DATETIME_PRECISION", physicalType.startsWith("datetime") ? 6 : null));
        }

        private void addIndex(String table, String name, boolean nonUnique, String... names) {
            for (int i = 0; i < names.length; i++) indexes.computeIfAbsent(table, ignored -> new ArrayList<>()).add(
                    row("INDEX_NAME", name, "COLUMN_NAME", names[i], "NON_UNIQUE", nonUnique ? 1 : 0, "ORDINAL_POSITION", i + 1));
        }

        private void addBindingColumn(String name, int type, String physicalType, int length) {
            addColumn("agent_session_actor_bindings", name, type, length, false);
            if (physicalType.startsWith("datetime")) column("agent_session_actor_bindings", name).put("TYPE_NAME", "DATETIME");
            bindingPhysical.add(row("COLUMN_NAME", name, "COLUMN_TYPE", physicalType, "IS_NULLABLE", "NO",
                    "COLUMN_DEFAULT", null, "EXTRA", "", "GENERATION_EXPRESSION", "",
                    "CHARACTER_SET_NAME", type == Types.VARCHAR ? "utf8mb4" : null,
                    "COLLATION_NAME", type == Types.VARCHAR ? "utf8mb4_unicode_ci" : null,
                    "DATETIME_PRECISION", physicalType.startsWith("datetime") ? 6 : null));
        }

        private void addBindingIndex(String name, boolean nonUnique, String... names) {
            for (int i = 0; i < names.length; i++) bindingStatistics.add(row("INDEX_NAME", name, "NON_UNIQUE", nonUnique ? 1 : 0,
                    "SEQ_IN_INDEX", i + 1, "COLUMN_NAME", names[i], "SUB_PART", null, "COLLATION", "A", "INDEX_TYPE", "BTREE", "IS_VISIBLE", "YES"));
        }

        private void addGrantIndex(String name, boolean nonUnique, String... names) {
            for (int i = 0; i < names.length; i++) statistics.add(row("INDEX_NAME", name, "NON_UNIQUE", nonUnique ? 1 : 0,
                    "SEQ_IN_INDEX", i + 1, "COLUMN_NAME", names[i], "SUB_PART", null, "COLLATION", "A", "INDEX_TYPE", "BTREE", "IS_VISIBLE", "YES"));
        }

        private void addForeign(String table, String name, String column, String target, int deleteRule) {
            foreigns.computeIfAbsent(table, ignored -> new ArrayList<>()).add(row("FK_NAME", name, "FKCOLUMN_NAME", column,
                    "PKTABLE_CAT", CATALOG, "PKTABLE_NAME", target, "PKCOLUMN_NAME", "id", "DELETE_RULE", deleteRule,
                    "UPDATE_RULE", DatabaseMetaData.importedKeyNoAction, "KEY_SEQ", 1));
        }

        private Map<String, Object> column(String table, String name) {
            return columns.get(table).stream().filter(row -> name.equals(row.get("COLUMN_NAME"))).findFirst().orElseThrow();
        }
        private Map<String, Object> physical(String name) { return physical.stream().filter(row -> name.equals(row.get("COLUMN_NAME"))).findFirst().orElseThrow(); }
        private Map<String, Object> statistic(String name, int position) {
            return statistics.stream().filter(row -> name.equals(row.get("INDEX_NAME")) && Integer.valueOf(position).equals(row.get("SEQ_IN_INDEX"))).findFirst().orElseThrow();
        }
        private Map<String, Object> constraint(String name) { return constraints.stream().filter(row -> name.equals(row.get("CONSTRAINT_NAME"))).findFirst().orElseThrow(); }
        private Map<String, Object> foreign(String table, String name) { return foreigns.get(table).stream().filter(row -> name.equals(row.get("FK_NAME"))).findFirst().orElseThrow(); }
    }

    private static ResultSet rows(List<Map<String, Object>> data) throws SQLException {
        ResultSet rows = mock(ResultSet.class);
        AtomicInteger position = new AtomicInteger(-1);
        AtomicReference<Object> last = new AtomicReference<>();
        Function<Object, Object> read = key -> {
            Map<String, Object> row = data.get(position.get());
            Object value = key instanceof Integer index ? new ArrayList<>(row.values()).get(index - 1) : row.get(key);
            last.set(value);
            return value;
        };
        when(rows.next()).thenAnswer(call -> position.incrementAndGet() < data.size());
        when(rows.getString(anyString())).thenAnswer(call -> { Object value = read.apply(call.getArgument(0)); return value == null ? null : value.toString(); });
        when(rows.getString(anyInt())).thenAnswer(call -> { Object value = read.apply(call.getArgument(0)); return value == null ? null : value.toString(); });
        when(rows.getInt(anyString())).thenAnswer(call -> { Object value = read.apply(call.getArgument(0)); return value == null ? 0 : ((Number) value).intValue(); });
        when(rows.getLong(anyInt())).thenAnswer(call -> { Object value = read.apply(call.getArgument(0)); return value == null ? 0L : ((Number) value).longValue(); });
        when(rows.getBoolean(anyString())).thenAnswer(call -> { Object value = read.apply(call.getArgument(0)); return value != null && ((Number) value).intValue() != 0; });
        when(rows.getObject(anyString())).thenAnswer(call -> read.apply(call.getArgument(0)));
        when(rows.wasNull()).thenAnswer(call -> last.get() == null);
        return rows;
    }
}
