package com.nexus.chat.config;

import com.nexus.chat.exception.BusinessException;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Read-only startup gate. Disabled means no connection or query for the M3 schema. */
@Component
public class ChatParticipantSchema {
    public static final String V1_VERSION = "m3-agent-participant-v1";
    public static final String V1_SCRIPT = "2026_12_17_m3_agent_participant_v1.sql";
    public static final String VERSION = "m3-agent-participant-v2";
    public static final String SCRIPT = "2026_12_18_m3_agent_participant_v2.sql";
    public static final String DRAFT_VERSION = "m3-agent-participant-v3";
    public static final String DRAFT_SCRIPT = "2026_12_18_m3_agent_participant_v3.sql";
    private final boolean enabled;

    public ChatParticipantSchema(Environment environment, JdbcTemplate jdbc) {
        enabled = environment.getProperty("agent.chat-participant.enabled", Boolean.class, false);
        if (!enabled) return;
        for (String property : List.of("spring.jpa.hibernate.ddl-auto", "spring.jpa.properties.hibernate.hbm2ddl.auto")) {
            String action = environment.getProperty(property, "none");
            require(Set.of("none", "validate").contains(action.toLowerCase(Locale.ROOT)),
                    property + " must be none/validate before enabling M3");
        }
        require(!environment.getProperty("spring.jpa.generate-ddl", Boolean.class, false), "JPA DDL generation must be disabled");
        require("none".equalsIgnoreCase(environment.getProperty(
                "spring.jpa.properties.jakarta.persistence.schema-generation.database.action", "none")),
                "JPA database schema generation must be disabled");
        require("none".equalsIgnoreCase(environment.getProperty(
                "spring.jpa.properties.jakarta.persistence.schema-generation.scripts.action", "none")),
                "JPA schema script generation must be disabled");
        try {
            jdbc.execute((ConnectionCallback<Void>) connection -> { verify(connection); return null; });
        } catch (IllegalStateException invalid) {
            throw invalid;
        } catch (RuntimeException unavailable) {
            throw new IllegalStateException("M3 schema preflight failed: cannot inspect the approved schema", unavailable);
        }
    }

    public boolean enabled() { return enabled; }

    public void requireEnabled() {
        if (!enabled) throw new BusinessException("error.message.agent.participant.disabled");
    }

    private void verify(Connection connection) throws SQLException {
        DatabaseMetaData db = connection.getMetaData();
        requireMySql8(db);
        String catalog = connection.getCatalog();
        require(catalog != null && !catalog.isBlank(), "explicit database required");
        column(db, catalog, "schema_migrations", "version", Types.VARCHAR, 64, false);
        column(db, catalog, "schema_migrations", "script_name", Types.VARCHAR, 128, false);
        column(db, catalog, "schema_migrations", "applied_at", Types.TIMESTAMP, 0, false);
        index(db, catalog, "schema_migrations", true, "version");
        migration(connection, V1_VERSION, V1_SCRIPT);
        migration(connection, VERSION, SCRIPT);
        migration(connection, DRAFT_VERSION, DRAFT_SCRIPT);
        for (String table : List.of("users", "chats", "messages")) column(db, catalog, table, "id", Types.BIGINT, 0, false);
        column(db, catalog, "messages", "chat_id", Types.BIGINT, 0, false);
        // v2 only relaxes storage; USER submission still requires its authenticated, non-null sender.
        column(db, catalog, "messages", "sender_id", Types.BIGINT, 0, true);
        column(db, catalog, "messages", "client_message_id", Types.VARCHAR, 36, true);
        column(db, catalog, "messages", "client_request_id", Types.VARCHAR, 128, true);
        column(db, catalog, "messages", "client_request_fingerprint", Types.VARCHAR, 64, true);
        for (String name : List.of("sequence_number", "revision", "reply_to_message_id"))
            column(db, catalog, "messages", name, Types.BIGINT, 0, true);
        index(db, catalog, "messages", true, "client_message_id");
        index(db, catalog, "messages", false, "sender_id", "client_request_id");
        index(db, catalog, "messages", false, "revision", "id");
        index(db, catalog, "messages", false, "reply_to_message_id");
        foreignKey(db, catalog, "messages", "sender_id", "users", "id", DatabaseMetaData.importedKeyCascade);
        foreignKey(db, catalog, "messages", "chat_id", "chats", "id", DatabaseMetaData.importedKeyCascade);
        column(db, catalog, "agent_actors", "id", Types.VARCHAR, 64, false);
        column(db, catalog, "agent_actors", "display_name", Types.VARCHAR, 100, false);
        column(db, catalog, "agent_actors", "avatar_url", Types.VARCHAR, 500, true);
        column(db, catalog, "agent_actors", "active", Types.BOOLEAN, 0, false);
        column(db, catalog, "agent_actors", "created_at", Types.TIMESTAMP, 0, false);
        column(db, catalog, "agent_actors", "updated_at", Types.TIMESTAMP, 0, false);
        index(db, catalog, "agent_actors", true, "id");
        column(db, catalog, "chat_agent_participants", "chat_id", Types.BIGINT, 0, false);
        column(db, catalog, "chat_agent_participants", "agent_id", Types.VARCHAR, 64, false);
        column(db, catalog, "chat_agent_participants", "joined_at", Types.TIMESTAMP, 0, false);
        index(db, catalog, "chat_agent_participants", true, "chat_id", "agent_id");
        index(db, catalog, "chat_agent_participants", false, "agent_id", "chat_id");
        foreignKey(db, catalog, "chat_agent_participants", "chat_id", "chats", "id", DatabaseMetaData.importedKeyCascade);
        foreignKey(db, catalog, "chat_agent_participants", "agent_id", "agent_actors", "id", DatabaseMetaData.importedKeyCascade);
        column(db, catalog, "message_author_metadata", "message_id", Types.BIGINT, 0, false);
        column(db, catalog, "message_author_metadata", "author_type", Types.VARCHAR, 16, false);
        column(db, catalog, "message_author_metadata", "author_id", Types.VARCHAR, 64, false);
        column(db, catalog, "message_author_metadata", "invoking_user_id", Types.BIGINT, 0, false);
        column(db, catalog, "message_author_metadata", "trigger_type", Types.VARCHAR, 32, false);
        column(db, catalog, "message_author_metadata", "agent_session_id", Types.VARCHAR, 64, true);
        column(db, catalog, "message_author_metadata", "run_id", Types.VARCHAR, 64, true);
        column(db, catalog, "message_author_metadata", "source_message_id", Types.BIGINT, 0, true);
        column(db, catalog, "message_author_metadata", "created_at", Types.TIMESTAMP, 0, false);
        index(db, catalog, "message_author_metadata", true, "message_id");
        index(db, catalog, "message_author_metadata", false, "author_type", "author_id", "message_id");
        index(db, catalog, "message_author_metadata", false, "invoking_user_id", "message_id");
        foreignKey(db, catalog, "message_author_metadata", "message_id", "messages", "id", DatabaseMetaData.importedKeyCascade);
        foreignKey(db, catalog, "message_author_metadata", "invoking_user_id", "users", "id", DatabaseMetaData.importedKeyRestrict);
        foreignKey(db, catalog, "message_author_metadata", "source_message_id", "messages", "id", DatabaseMetaData.importedKeySetNull);
        writeAuthorizationSchema(connection, db, catalog);
        sessionActorBindingSchema(connection, db, catalog);
        column(db, catalog, "message_pipeline_clock", "id", Types.BIGINT, 0, false);
        column(db, catalog, "message_pipeline_clock", "revision", Types.BIGINT, 0, false);
        index(db, catalog, "message_pipeline_clock", true, "id");
        try (Statement query = connection.createStatement(); ResultSet rows = query.executeQuery(
                "SELECT id, revision FROM message_pipeline_clock")) {
            require(rows.next(), "revision clock row missing");
            long id = rows.getLong(1), revision = rows.getLong(2);
            require(id == 1 && !rows.wasNull() && revision >= 0 && !rows.next(), "revision clock must contain only id=1");
            try (Statement maxQuery = connection.createStatement(); ResultSet max = maxQuery.executeQuery(
                    "SELECT COALESCE(MAX(revision),0) FROM messages")) {
                require(max.next() && revision >= max.getLong(1), "revision clock behind stored messages; manual reconciliation required");
            }
        }
    }

    private static void requireMySql8(DatabaseMetaData db) throws SQLException {
        require("MySQL".equals(db.getDatabaseProductName()) && db.getDatabaseMajorVersion() == 8,
                "MySQL 8 required; H2/MariaDB are not migration evidence");
        String version = db.getDatabaseProductVersion();
        Matcher parts = Pattern.compile("^8\\.(\\d+)\\.(\\d+)(?:[^\\d].*)?$").matcher(version == null ? "" : version);
        require(parts.matches() && (Integer.parseInt(parts.group(1)) > 0 || Integer.parseInt(parts.group(2)) >= 16),
                "MySQL 8.0.16+ with enforced CHECK constraints required");
    }

    private static void migration(Connection connection, String version, String script) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT version, script_name FROM schema_migrations WHERE version = ?")) {
            query.setString(1, version);
            try (ResultSet rows = query.executeQuery()) {
                require(rows.next() && version.equals(rows.getString("version"))
                        && script.equals(rows.getString("script_name")) && !rows.next(),
                        "migration " + version + " not registered with " + script);
            }
        }
    }

    /** v3 is an explicit relation, not an inferred author/model or an automatic schema migration. */
    private static void sessionActorBindingSchema(Connection connection, DatabaseMetaData db, String catalog) throws SQLException {
        String table = "agent_session_actor_bindings";
        column(db, catalog, "agent_session", "session_id", Types.VARCHAR, 64, false);
        column(db, catalog, "agent_session", "user_id", Types.BIGINT, 0, false);
        column(db, catalog, "agent_session", "bound_chat_id", Types.BIGINT, 0, true);
        index(db, catalog, "agent_session", true, "session_id");
        for (String name : List.of("id", "user_id")) column(db, catalog, "model_credentials", name, Types.BIGINT, 0, false);
        column(db, catalog, "model_credentials", "purpose", Types.VARCHAR, 20, false);
        column(db, catalog, "model_credentials", "default_model", Types.VARCHAR, 120, true);
        for (String name : List.of("id", "user_id")) column(db, catalog, "agent_run", name, Types.BIGINT, 0, false);
        for (String name : List.of("session_id", "run_id")) column(db, catalog, "agent_run", name, Types.VARCHAR, 64, false);
        column(db, catalog, "agent_run", "status", Types.VARCHAR, 24, false);
        column(db, catalog, "agent_run", "finished_at", Types.TIMESTAMP, 0, true);
        column(db, catalog, "agent_run", "payload_json", Types.LONGVARCHAR, 0, false);
        index(db, catalog, "agent_run", true, "run_id");
        for (String name : List.of("session_id", "agent_id")) column(db, catalog, table, name, Types.VARCHAR, 64, false);
        for (String name : List.of("owner_user_id", "target_chat_id", "provider_id", "binding_version"))
            column(db, catalog, table, name, Types.BIGINT, 0, false);
        column(db, catalog, table, "model_name", Types.VARCHAR, 120, false);
        column(db, catalog, table, "created_at", Types.TIMESTAMP, 0, false);
        Map<String, String> types = Map.of("session_id", "varchar(64)", "agent_id", "varchar(64)",
                "owner_user_id", "bigint", "target_chat_id", "bigint", "provider_id", "bigint", "binding_version", "bigint",
                "model_name", "varchar(120)", "created_at", "datetime(6)");
        try (PreparedStatement query = connection.prepareStatement("SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, "
                + "EXTRA, GENERATION_EXPRESSION, CHARACTER_SET_NAME, COLLATION_NAME, DATETIME_PRECISION "
                + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            query.setString(1, catalog); query.setString(2, table);
            Set<String> seen = new HashSet<>();
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String name = rows.getString("COLUMN_NAME"), expected = types.get(name), actual = rows.getString("COLUMN_TYPE");
                    require(expected != null && seen.add(name) && (expected.equals(actual)
                            || ("bigint".equals(expected) && "bigint(20)".equals(actual))), "incompatible physical " + table + "." + name);
                    require("NO".equals(rows.getString("IS_NULLABLE")) && rows.getObject("COLUMN_DEFAULT") == null
                            && "".equals(rows.getString("EXTRA")) && "".equals(rows.getString("GENERATION_EXPRESSION")),
                            "incompatible binding column " + table + "." + name);
                    if (expected.startsWith("varchar")) require("utf8mb4".equals(rows.getString("CHARACTER_SET_NAME"))
                            && "utf8mb4_unicode_ci".equals(rows.getString("COLLATION_NAME")), "incompatible binding collation " + table + "." + name);
                    if (expected.startsWith("datetime")) require(rows.getInt("DATETIME_PRECISION") == 6 && !rows.wasNull(),
                            "DATETIME(6) binding time required");
                }
            }
            require(seen.equals(types.keySet()), "missing physical binding columns " + table);
        }
        Map<String, SortedMap<Integer, String>> keys = new HashMap<>();
        try (PreparedStatement query = connection.prepareStatement("SELECT INDEX_NAME, NON_UNIQUE, SEQ_IN_INDEX, COLUMN_NAME, "
                + "SUB_PART, COLLATION, INDEX_TYPE, IS_VISIBLE FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            query.setString(1, catalog); query.setString(2, table);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String name = rows.getString("INDEX_NAME"), column = rows.getString("COLUMN_NAME");
                    int position = rows.getInt("SEQ_IN_INDEX"), nonUnique = rows.getInt("NON_UNIQUE");
                    require(name != null && column != null && position > 0 && rows.getObject("SEQ_IN_INDEX") != null
                            && rows.getObject("NON_UNIQUE") != null && (nonUnique == 0 || nonUnique == 1)
                            && rows.getObject("SUB_PART") == null && "A".equals(rows.getString("COLLATION"))
                            && "BTREE".equals(rows.getString("INDEX_TYPE")) && "YES".equals(rows.getString("IS_VISIBLE")), "incompatible binding index " + table);
                    require(keys.computeIfAbsent(name.toLowerCase(Locale.ROOT), ignored -> new TreeMap<>())
                            .put(position, (nonUnique == 0 ? "U:" : "N:") + column) == null, "duplicate binding index position " + table);
                }
            }
        }
        Map<String, List<String>> expectedKeys = Map.of("primary", List.of("U:session_id"),
                "ix_asab_owner", List.of("N:owner_user_id", "N:session_id"), "ix_asab_actor", List.of("N:agent_id", "N:target_chat_id"),
                "ix_asab_provider", List.of("N:provider_id"), "ix_asab_target", List.of("N:target_chat_id"));
        for (var entry : expectedKeys.entrySet()) require(keys.containsKey(entry.getKey()) && contiguous(keys.get(entry.getKey()))
                && new ArrayList<>(keys.get(entry.getKey()).values()).equals(entry.getValue()), "missing/incompatible binding index " + table + "." + entry.getKey());
        Map<String, String> checks = Map.of("ck_asab_ids", "owner_user_id > 0 AND target_chat_id > 0 AND provider_id > 0",
                "ck_asab_version", "binding_version > 0", "ck_asab_model", "model_name <> ''");
        Map<String, String> constraints = new HashMap<>(); constraints.put("primary", "PRIMARY KEY");
        for (String name : List.of("session", "owner", "target", "actor", "provider")) constraints.put("fk_asab_" + name, "FOREIGN KEY");
        checks.keySet().forEach(name -> constraints.put(name, "CHECK"));
        try (PreparedStatement query = connection.prepareStatement("SELECT t.CONSTRAINT_NAME, t.CONSTRAINT_TYPE, t.ENFORCED, c.CHECK_CLAUSE "
                + "FROM information_schema.TABLE_CONSTRAINTS t LEFT JOIN information_schema.CHECK_CONSTRAINTS c "
                + "ON c.CONSTRAINT_SCHEMA = t.CONSTRAINT_SCHEMA AND c.CONSTRAINT_NAME = t.CONSTRAINT_NAME "
                + "WHERE t.TABLE_SCHEMA = ? AND t.TABLE_NAME = ?")) {
            query.setString(1, catalog); query.setString(2, table); Set<String> seen = new HashSet<>();
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String raw = rows.getString("CONSTRAINT_NAME"); require(raw != null, "missing binding constraint name");
                    String name = raw.toLowerCase(Locale.ROOT);
                    require(seen.add(name) && Objects.equals(constraints.get(name), rows.getString("CONSTRAINT_TYPE")),
                            "unexpected/incompatible binding constraint " + table + "." + name);
                    if (checks.containsKey(name)) require("YES".equals(rows.getString("ENFORCED"))
                            && canonicalCheck(checks.get(name)).equals(canonicalCheck(rows.getString("CHECK_CLAUSE"))), "incompatible enforced binding CHECK " + name);
                }
            }
            require(seen.equals(constraints.keySet()), "missing binding constraints " + table);
        }
        foreignKey(db, catalog, table, "session_id", "agent_session", "session_id", DatabaseMetaData.importedKeyCascade, "fk_asab_session");
        foreignKey(db, catalog, table, "owner_user_id", "users", "id", DatabaseMetaData.importedKeyCascade, "fk_asab_owner");
        foreignKey(db, catalog, table, "target_chat_id", "chats", "id", DatabaseMetaData.importedKeyCascade, "fk_asab_target");
        foreignKey(db, catalog, table, "agent_id", "agent_actors", "id", DatabaseMetaData.importedKeyCascade, "fk_asab_actor");
        foreignKey(db, catalog, table, "provider_id", "model_credentials", "id", DatabaseMetaData.importedKeyCascade, "fk_asab_provider");
        try (PreparedStatement query = connection.prepareStatement("SELECT TABLE_NAME, TABLE_TYPE, ENGINE FROM information_schema.TABLES "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME IN ('agent_session_actor_bindings', 'agent_run')")) {
            query.setString(1, catalog); Set<String> seen = new HashSet<>();
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) require(seen.add(rows.getString("TABLE_NAME")) && "BASE TABLE".equals(rows.getString("TABLE_TYPE"))
                        && "InnoDB".equals(rows.getString("ENGINE")), "transactional InnoDB binding/run table required");
            }
            require(seen.equals(Set.of(table, "agent_run")), "missing transactional binding/run table");
        }
    }

    /** Physical v2 facts only; never reads a script or creates/repairs a table, index, grant or clock. */
    private static void writeAuthorizationSchema(Connection connection, DatabaseMetaData db, String catalog) throws SQLException {
        String table = "message_write_authorizations";
        column(db, catalog, table, "id", Types.CHAR, 36, false);
        column(db, catalog, table, "action", Types.VARCHAR, 32, false);
        column(db, catalog, table, "state", Types.VARCHAR, 16, false);
        column(db, catalog, table, "actor_type", Types.VARCHAR, 16, false);
        column(db, catalog, table, "actor_id", Types.VARCHAR, 64, false);
        for (String name : List.of("invoking_user_id", "target_chat_id")) column(db, catalog, table, name, Types.BIGINT, 0, false);
        column(db, catalog, table, "payload_hash", Types.CHAR, 64, false);
        column(db, catalog, table, "trigger_type", Types.VARCHAR, 32, false);
        for (String name : List.of("agent_session_id", "run_id")) column(db, catalog, table, name, Types.VARCHAR, 64, true);
        for (String name : List.of("source_message_id", "reply_to_message_id", "consumed_message_id"))
            column(db, catalog, table, name, Types.BIGINT, 0, true);
        for (String name : List.of("created_at", "expires_at")) column(db, catalog, table, name, Types.TIMESTAMP, 0, false);
        column(db, catalog, table, "consumed_at", Types.TIMESTAMP, 0, true);
        column(db, catalog, table, "consumed_client_msg_id", Types.VARCHAR, 128, true);
        authorizationColumnDetails(connection, catalog, table);
        authorizationIndexes(connection, catalog, table);
        authorizationConstraints(connection, catalog, table);
        for (String name : List.of("actor", "invoker", "target", "source", "reply", "message")) {
            String column = switch (name) {
                case "actor" -> "actor_id";
                case "invoker" -> "invoking_user_id";
                case "target" -> "target_chat_id";
                case "source" -> "source_message_id";
                case "reply" -> "reply_to_message_id";
                default -> "consumed_message_id";
            };
            String target = switch (name) { case "actor" -> "agent_actors"; case "invoker" -> "users"; case "target" -> "chats"; default -> "messages"; };
            foreignKey(db, catalog, table, column, target, "id", DatabaseMetaData.importedKeyCascade, "fk_mwa_" + name);
        }
        try (PreparedStatement query = connection.prepareStatement("SELECT TABLE_NAME, TABLE_TYPE, ENGINE FROM information_schema.TABLES "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME IN ('messages', 'message_author_metadata', 'message_write_authorizations')")) {
            query.setString(1, catalog);
            Set<String> seen = new HashSet<>();
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String name = rows.getString("TABLE_NAME");
                    require(seen.add(name) && "BASE TABLE".equals(rows.getString("TABLE_TYPE"))
                            && "InnoDB".equals(rows.getString("ENGINE")), "transactional InnoDB table required: " + name);
                }
            }
            require(seen.equals(Set.of("messages", "message_author_metadata", table)), "missing transactional message/authorization table");
        }
    }

    private static void authorizationColumnDetails(Connection connection, String catalog, String table) throws SQLException {
        Map<String, String> types = Map.ofEntries(
                Map.entry("id", "char(36)"), Map.entry("action", "varchar(32)"), Map.entry("state", "varchar(16)"),
                Map.entry("actor_type", "varchar(16)"), Map.entry("actor_id", "varchar(64)"),
                Map.entry("invoking_user_id", "bigint"), Map.entry("target_chat_id", "bigint"),
                Map.entry("payload_hash", "char(64)"), Map.entry("trigger_type", "varchar(32)"),
                Map.entry("agent_session_id", "varchar(64)"), Map.entry("run_id", "varchar(64)"),
                Map.entry("source_message_id", "bigint"), Map.entry("reply_to_message_id", "bigint"),
                Map.entry("created_at", "datetime(6)"), Map.entry("expires_at", "datetime(6)"),
                Map.entry("consumed_client_msg_id", "varchar(128)"), Map.entry("consumed_message_id", "bigint"),
                Map.entry("consumed_at", "datetime(6)"));
        Set<String> nullable = Set.of("agent_session_id", "run_id", "source_message_id", "reply_to_message_id",
                "consumed_client_msg_id", "consumed_message_id", "consumed_at");
        try (PreparedStatement query = connection.prepareStatement("SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, "
                + "EXTRA, GENERATION_EXPRESSION, CHARACTER_SET_NAME, COLLATION_NAME, DATETIME_PRECISION "
                + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            query.setString(1, catalog);
            query.setString(2, table);
            Set<String> seen = new HashSet<>();
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String name = rows.getString("COLUMN_NAME"), expected = types.get(name), actual = rows.getString("COLUMN_TYPE");
                    require(expected != null && seen.add(name), "unexpected/duplicate " + table + "." + name);
                    require(expected.equals(actual) || ("bigint".equals(expected) && "bigint(20)".equals(actual)),
                            "incompatible physical type " + table + "." + name);
                    require((nullable.contains(name) ? "YES" : "NO").equals(rows.getString("IS_NULLABLE"))
                            && rows.getObject("COLUMN_DEFAULT") == null && "".equals(rows.getString("EXTRA"))
                            && "".equals(rows.getString("GENERATION_EXPRESSION")), "incompatible column facts " + table + "." + name);
                    if (expected.startsWith("char") || expected.startsWith("varchar")) {
                        String charset = "actor_id".equals(name) ? "utf8mb4" : "ascii";
                        String collation = "actor_id".equals(name) ? "utf8mb4_unicode_ci" : "ascii_bin";
                        require(charset.equals(rows.getString("CHARACTER_SET_NAME")) && collation.equals(rows.getString("COLLATION_NAME")),
                                "incompatible collation " + table + "." + name);
                    } else if (expected.startsWith("datetime")) {
                        require(rows.getInt("DATETIME_PRECISION") == 6 && !rows.wasNull(), "DATETIME(6) required: " + table + "." + name);
                    }
                }
            }
            require(seen.equals(types.keySet()), "missing physical columns in " + table);
        }
    }

    /** JDBC index metadata lacks prefix length/visibility; MySQL's actual STATISTICS is authoritative here. */
    private static void authorizationIndexes(Connection connection, String catalog, String table) throws SQLException {
        Map<String, SortedMap<Integer, String>> keys = new HashMap<>();
        try (PreparedStatement query = connection.prepareStatement("SELECT INDEX_NAME, NON_UNIQUE, SEQ_IN_INDEX, COLUMN_NAME, "
                + "SUB_PART, COLLATION, INDEX_TYPE, IS_VISIBLE FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            query.setString(1, catalog);
            query.setString(2, table);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String name = rows.getString("INDEX_NAME"), column = rows.getString("COLUMN_NAME");
                    int position = rows.getInt("SEQ_IN_INDEX"), nonUnique = rows.getInt("NON_UNIQUE");
                    require(name != null && column != null && rows.getObject("SEQ_IN_INDEX") != null
                            && rows.getObject("NON_UNIQUE") != null && position > 0 && (nonUnique == 0 || nonUnique == 1)
                            && rows.getObject("SUB_PART") == null && "A".equals(rows.getString("COLLATION"))
                            && "BTREE".equals(rows.getString("INDEX_TYPE")) && "YES".equals(rows.getString("IS_VISIBLE")),
                            "incompatible full/visible BTREE index " + table + "." + name);
                    String value = (nonUnique == 0 ? "U:" : "N:") + column;
                    require(keys.computeIfAbsent(name.toLowerCase(Locale.ROOT), ignored -> new TreeMap<>()).put(position, value) == null,
                            "duplicate index position " + table + "." + name);
                }
            }
        }
        Map<String, List<String>> expected = Map.of(
                "primary", List.of("U:id"),
                "uq_mwa_request", List.of("U:actor_type", "U:actor_id", "U:invoking_user_id", "U:consumed_client_msg_id"),
                "uq_mwa_message", List.of("U:consumed_message_id"),
                "ix_mwa_target", List.of("N:target_chat_id", "N:actor_id", "N:invoking_user_id"),
                "ix_mwa_expiry", List.of("N:state", "N:expires_at"));
        for (Map.Entry<String, List<String>> entry : expected.entrySet()) {
            require(keys.containsKey(entry.getKey()) && new ArrayList<>(keys.get(entry.getKey()).values()).equals(entry.getValue())
                    && contiguous(keys.get(entry.getKey())), "missing/incompatible index " + table + "." + entry.getKey());
        }
        for (String foreignColumn : List.of("actor_id", "invoking_user_id", "source_message_id", "reply_to_message_id")) {
            require(keys.values().stream().anyMatch(key -> contiguous(key) && new ArrayList<>(key.values()).equals(List.of("N:" + foreignColumn))),
                    "missing full FK-support index " + table + "." + foreignColumn);
        }
    }

    private static boolean contiguous(SortedMap<Integer, String> key) {
        return new ArrayList<>(key.keySet()).equals(java.util.stream.IntStream.rangeClosed(1, key.size()).boxed().toList());
    }

    private static void authorizationConstraints(Connection connection, String catalog, String table) throws SQLException {
        Map<String, String> checks = Map.of(
                "ck_mwa_action", "action = 'AGENT_REPLY_PUBLISH'",
                "ck_mwa_actor", "actor_type = 'AGENT'",
                "ck_mwa_state", "state IN ('DRAFT', 'CONSUMED', 'REVOKED')",
                "ck_mwa_source", "trigger_type = 'AGENT_CONFIRMED_REPLY' AND ((agent_session_id IS NULL AND run_id IS NULL) "
                        + "OR (agent_session_id IS NOT NULL AND run_id IS NOT NULL))",
                "ck_mwa_lifetime", "expires_at > created_at",
                "ck_mwa_binding", "(state = 'CONSUMED' AND consumed_client_msg_id IS NOT NULL AND consumed_message_id IS NOT NULL "
                        + "AND consumed_at IS NOT NULL AND consumed_at >= created_at AND consumed_at < expires_at) "
                        + "OR (state IN ('DRAFT', 'REVOKED') AND consumed_client_msg_id IS NULL AND consumed_message_id IS NULL AND consumed_at IS NULL)");
        Map<String, String> expected = new HashMap<>();
        expected.put("primary", "PRIMARY KEY");
        for (String name : List.of("uq_mwa_request", "uq_mwa_message")) expected.put(name, "UNIQUE");
        for (String name : List.of("actor", "invoker", "target", "source", "reply", "message")) expected.put("fk_mwa_" + name, "FOREIGN KEY");
        for (String name : checks.keySet()) expected.put(name, "CHECK");
        try (PreparedStatement query = connection.prepareStatement("SELECT t.CONSTRAINT_NAME, t.CONSTRAINT_TYPE, t.ENFORCED, c.CHECK_CLAUSE "
                + "FROM information_schema.TABLE_CONSTRAINTS t LEFT JOIN information_schema.CHECK_CONSTRAINTS c "
                + "ON c.CONSTRAINT_SCHEMA = t.CONSTRAINT_SCHEMA AND c.CONSTRAINT_NAME = t.CONSTRAINT_NAME "
                + "WHERE t.TABLE_SCHEMA = ? AND t.TABLE_NAME = ?")) {
            query.setString(1, catalog);
            query.setString(2, table);
            Set<String> seen = new HashSet<>();
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String actualName = rows.getString("CONSTRAINT_NAME");
                    require(actualName != null, "missing constraint name in " + table);
                    String name = actualName.toLowerCase(Locale.ROOT);
                    require(seen.add(name) && expected.containsKey(name) && expected.get(name).equals(rows.getString("CONSTRAINT_TYPE")),
                            "unexpected/incompatible constraint " + table + "." + name);
                    if (checks.containsKey(name)) {
                        String clause = rows.getString("CHECK_CLAUSE");
                        require("YES".equals(rows.getString("ENFORCED")) && clause != null
                                && canonicalCheck(checks.get(name)).equals(canonicalCheck(clause)),
                                "missing/incompatible enforced CHECK " + table + "." + name);
                    }
                }
            }
            for (String name : expected.keySet()) require(seen.contains(name), "missing constraint " + table + "." + name);
        }
    }

    /** Ignore MySQL rendering only: backticks, charset introducers, whitespace and redundant grouping.
     * Keep literal case, every predicate and AND/OR precedence; never flatten away binding/source logic. */
    private static String canonicalCheck(String expression) {
        require(expression != null, "missing CHECK clause");
        Matcher matcher = Pattern.compile("\\s+|`[A-Za-z_][A-Za-z0-9_]*`|'(?:''|[^'])*'|[A-Za-z_][A-Za-z0-9_]*|[0-9]+|[(),]|[<>!=]{1,2}").matcher(expression);
        List<String> raw = new ArrayList<>();
        int end = 0;
        while (matcher.find()) {
            require(matcher.start() == end, "unrecognized CHECK clause");
            end = matcher.end();
            if (!matcher.group().isBlank()) raw.add(matcher.group());
        }
        require(end == expression.length() && !raw.isEmpty(), "unrecognized CHECK clause");
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < raw.size(); i++) {
            String token = raw.get(i);
            if (Set.of("_ascii", "_utf8mb4", "_utf8mb3", "_utf8").contains(token.toLowerCase(Locale.ROOT))
                    && i + 1 < raw.size() && raw.get(i + 1).startsWith("'")) continue;
            if (token.startsWith("`")) token = token.substring(1, token.length() - 1);
            tokens.add(token.startsWith("'") ? token : token.toLowerCase(Locale.ROOT));
        }
        return canonicalBoolean(tokens, 0, tokens.size());
    }

    private static String canonicalBoolean(List<String> tokens, int from, int to) {
        while (to - from >= 2 && tokens.get(from).equals("(") && encloses(tokens, from, to)) { from++; to--; }
        require(from < to, "empty CHECK predicate");
        for (String operator : List.of("or", "and")) {
            List<String> parts = new ArrayList<>();
            int depth = 0, start = from;
            for (int i = from; i < to; i++) {
                String token = tokens.get(i);
                if (token.equals("(")) depth++;
                if (token.equals(")")) depth--;
                require(depth >= 0, "unbalanced CHECK clause");
                if (depth == 0 && token.equals(operator)) {
                    parts.add(canonicalBoolean(tokens, start, i));
                    start = i + 1;
                }
            }
            require(depth == 0, "unbalanced CHECK clause");
            if (!parts.isEmpty()) {
                parts.add(canonicalBoolean(tokens, start, to));
                List<String> flat = new ArrayList<>();
                for (String part : parts) flat.add(part.startsWith(operator + "(") ? part.substring(operator.length() + 1, part.length() - 1) : part);
                return operator + "(" + String.join(",", flat) + ")";
            }
        }
        return String.join(" ", tokens.subList(from, to));
    }

    private static boolean encloses(List<String> tokens, int from, int to) {
        int depth = 0;
        for (int i = from; i < to; i++) {
            if (tokens.get(i).equals("(")) depth++;
            if (tokens.get(i).equals(")")) depth--;
            if (depth == 0) return i == to - 1;
            require(depth > 0, "unbalanced CHECK clause");
        }
        throw new IllegalStateException("M3 schema preflight failed: unbalanced CHECK clause");
    }

    private static void column(DatabaseMetaData db, String catalog, String table, String column,
                               int type, int length, boolean nullable) throws SQLException {
        boolean found = false;
        try (ResultSet rows = db.getColumns(catalog, null, table, column)) {
            while (rows.next()) {
                if (!table.equalsIgnoreCase(rows.getString("TABLE_NAME")) || !column.equalsIgnoreCase(rows.getString("COLUMN_NAME"))) continue;
                found = true;
                String typeName = rows.getString("TYPE_NAME").toUpperCase(Locale.ROOT);
                int actualType = rows.getInt("DATA_TYPE");
                boolean matchesType = actualType == type || (type == Types.BOOLEAN &&
                        (actualType == Types.BIT || (actualType == Types.TINYINT && "TINYINT".equals(typeName))));
                require(matchesType && !typeName.contains("UNSIGNED")
                        && (length == 0 || rows.getInt("COLUMN_SIZE") == length)
                        && rows.getInt("NULLABLE") == (nullable ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls),
                        "incompatible " + table + "." + column);
            }
        }
        require(found, "missing " + table + "." + column);
    }

    private static void index(DatabaseMetaData db, String catalog, String table, boolean unique, String... columns) throws SQLException {
        Map<String, SortedMap<Integer, String>> keys = new HashMap<>();
        try (ResultSet rows = db.getIndexInfo(catalog, null, table, unique, false)) {
            while (rows.next()) {
                String name = rows.getString("INDEX_NAME"), col = rows.getString("COLUMN_NAME");
                if (name == null || col == null || rows.getBoolean("NON_UNIQUE") == unique) continue;
                int position = rows.getInt("ORDINAL_POSITION");
                require(position > 0 && keys.computeIfAbsent(name, ignored -> new TreeMap<>()).put(position, col.toLowerCase(Locale.ROOT)) == null,
                        "incompatible index positions " + table + "." + name);
            }
        }
        require(keys.values().stream().anyMatch(key -> contiguous(key) && new ArrayList<>(key.values()).equals(List.of(columns))),
                "missing " + (unique ? "unique " : "") + "index " + table + Arrays.toString(columns));
    }

    private static void foreignKey(DatabaseMetaData db, String catalog, String table, String column,
                                   String target, String targetColumn, int deleteRule) throws SQLException {
        foreignKey(db, catalog, table, column, target, targetColumn, deleteRule, null);
    }

    private static void foreignKey(DatabaseMetaData db, String catalog, String table, String column,
                                   String target, String targetColumn, int deleteRule, String requiredName) throws SQLException {
        Map<String, SortedMap<Integer, String>> keys = new HashMap<>();
        try (ResultSet rows = db.getImportedKeys(catalog, null, table)) {
            while (rows.next()) {
                String name = rows.getString("FK_NAME");
                require(name != null && catalog.equals(rows.getString("PKTABLE_CAT")), "missing/cross-catalog FK " + table);
                int update = rows.getInt("UPDATE_RULE");
                // MySQL's default NO ACTION and RESTRICT have the same restrictive update semantics.
                if (update == DatabaseMetaData.importedKeyNoAction) update = DatabaseMetaData.importedKeyRestrict;
                String value = rows.getString("FKCOLUMN_NAME") + ":" + rows.getString("PKTABLE_NAME") + ":"
                        + rows.getString("PKCOLUMN_NAME") + ":" + rows.getInt("DELETE_RULE") + ":" + update;
                int position = rows.getInt("KEY_SEQ");
                require(position > 0 && keys.computeIfAbsent(name.toLowerCase(Locale.ROOT), ignored -> new TreeMap<>()).put(position, value) == null,
                        "incompatible FK positions " + table + "." + name);
            }
        }
        String expected = column + ":" + target + ":" + targetColumn + ":" + deleteRule + ":" + DatabaseMetaData.importedKeyRestrict;
        require(keys.entrySet().stream().anyMatch(key -> (requiredName == null || requiredName.equals(key.getKey()))
                        && contiguous(key.getValue()) && new ArrayList<>(key.getValue().values()).equals(List.of(expected))),
                "missing/incompatible FK " + table + "." + column);
    }

    private static void require(boolean valid, String detail) {
        if (!valid) throw new IllegalStateException("M3 schema preflight failed: " + detail);
    }
}
