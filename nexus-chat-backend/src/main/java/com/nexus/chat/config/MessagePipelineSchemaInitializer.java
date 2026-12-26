package com.nexus.chat.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Read-only startup gate for the JDBC message clock and its JPA consumers.
 * ddl-auto cannot create a table that is not an entity. Maintenance is deliberately
 * manual: no DDL, baseline adoption, clock reset, or silent fallback happens here.
 */
@Component("messagePipelineSchemaInitializer")
@DependsOn("entityManagerFactory")
public class MessagePipelineSchemaInitializer implements InitializingBean {
    public static final String NOT_READY = "MESSAGE_PIPELINE_SCHEMA_NOT_READY";
    private final DataSource dataSource;

    public MessagePipelineSchemaInitializer(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void afterPropertiesSet() {
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData metadata = connection.getMetaData();
            String product = metadata.getDatabaseProductName();
            boolean mysql = "MySQL".equalsIgnoreCase(product) || "MariaDB".equalsIgnoreCase(product);
            if (!mysql && !"H2".equalsIgnoreCase(product)) throw failure("unsupported database dialect");
            String messages = requireTable(connection, "messages");
            String clock = requireTable(connection, "message_pipeline_clock");
            Map<String, Column> messageColumns = columns(connection, messages);
            requireColumn(messageColumns, "messages", "id", Types.BIGINT, 0, true);
            requireColumn(messageColumns, "messages", "sender_id", Types.BIGINT, 0, false);
            Column sender = messageColumns.get("sender_id");
            if (sender.nullable() == null || (sender.nullable() != DatabaseMetaData.columnNoNulls
                    && sender.nullable() != DatabaseMetaData.columnNullable)) {
                throw failure("incompatible column messages.sender_id");
            }
            requireColumn(messageColumns, "messages", "client_request_id", Types.VARCHAR, 128, false);
            requireColumn(messageColumns, "messages", "client_request_fingerprint", Types.VARCHAR, 64, false);
            requireColumn(messageColumns, "messages", "revision", Types.BIGINT, 0, false);
            if (!primaryKey(connection, messages).equals(List.of("id"))) throw failure("incompatible messages primary key");
            Map<String, Column> clockColumns = columns(connection, clock);
            requireColumn(clockColumns, "message_pipeline_clock", "id", Types.BIGINT, 0, true);
            requireColumn(clockColumns, "message_pipeline_clock", "revision", Types.BIGINT, 0, true);
            if (!primaryKey(connection, clock).equals(List.of("id"))) throw failure("incompatible message_pipeline_clock primary key");
            if (mysql) {
                requireTransactionalTable(connection, messages);
                requireTransactionalTable(connection, clock);
            }
            requireIndex(connection, messages, "ix_messages_revision", List.of("revision", "id"));
            requireIndex(connection, messages, "ix_messages_sender_request", List.of("sender_id", "client_request_id"));
            validateRevisionSnapshot(connection);
        } catch (SQLException error) {
            // Driver messages/URLs may contain credentials. Do not retain the raw cause.
            throw failure("database access failed; SQLState=" + (error.getSQLState() == null ? "unknown" : error.getSQLState()));
        }
    }

    private static IllegalStateException failure(String detail) {
        return new IllegalStateException(NOT_READY + ": " + detail
                + ". Keep writers stopped, back up, and review db/manual/message-pipeline-v1.sql"
                + " against the selected target. This gate never migrates or resets data.");
    }

    private static String schema(Connection connection) throws SQLException {
        try { return connection.getSchema(); }
        catch (java.sql.SQLFeatureNotSupportedException unsupported) { return null; }
    }

    private static String requireTable(Connection connection, String expected) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        boolean folded = metadata.storesUpperCaseIdentifiers() || metadata.storesLowerCaseIdentifiers();
        try (ResultSet rows = metadata.getTables(connection.getCatalog(), schema(connection), expected, new String[]{"TABLE"})) {
            while (rows.next()) {
                String actual = rows.getString("TABLE_NAME");
                if (expected.equals(actual) || (folded && expected.equalsIgnoreCase(actual))) return actual;
            }
        }
        // Some drivers require the stored identifier's case in the table pattern.
        if (folded) {
            String pattern = metadata.storesUpperCaseIdentifiers() ? expected.toUpperCase(Locale.ROOT) : expected.toLowerCase(Locale.ROOT);
            try (ResultSet rows = metadata.getTables(connection.getCatalog(), schema(connection), pattern, new String[]{"TABLE"})) {
                while (rows.next()) {
                    String actual = rows.getString("TABLE_NAME");
                    if (expected.equalsIgnoreCase(actual)) return actual;
                }
            }
        }
        throw failure("missing table " + expected);
    }

    private static Map<String, Column> columns(Connection connection, String table) throws SQLException {
        Map<String, Column> result = new HashMap<>();
        try (ResultSet rows = connection.getMetaData().getColumns(connection.getCatalog(), schema(connection), table, null)) {
            while (rows.next()) {
                // Underscores in JDBC metadata patterns are wildcards: filter the exact table.
                if (!table.equals(rows.getString("TABLE_NAME"))) continue;
                String name = rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
                int type = rows.getInt("DATA_TYPE");
                int width = rows.getInt("COLUMN_SIZE");
                Integer nullable = rows.getInt("NULLABLE");
                if (rows.wasNull() && "messages".equalsIgnoreCase(table) && "sender_id".equals(name)) nullable = null;
                result.put(name, new Column(type, width, nullable));
            }
        }
        return result;
    }

    private static void requireColumn(Map<String, Column> columns, String table, String name, int type,
                                      int width, boolean required) {
        Column actual = columns.get(name);
        if (actual == null) throw failure("missing column " + table + "." + name);
        if (actual.type() != type || actual.width() < width
                || (required && actual.nullable() != DatabaseMetaData.columnNoNulls)) {
            throw failure("incompatible column " + table + "." + name);
        }
    }

    private static List<String> primaryKey(Connection connection, String table) throws SQLException {
        Map<Integer, String> columns = new TreeMap<>();
        try (ResultSet rows = connection.getMetaData().getPrimaryKeys(connection.getCatalog(), schema(connection), table)) {
            while (rows.next()) columns.put(rows.getInt("KEY_SEQ"), rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
        }
        return new ArrayList<>(columns.values());
    }

    private static void requireTransactionalTable(Connection connection, String table) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            statement.setString(1, connection.getCatalog());
            statement.setString(2, table);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next() || !"InnoDB".equalsIgnoreCase(rows.getString(1))) throw failure("non-transactional table " + table);
            }
        }
    }

    private static void requireIndex(Connection connection, String table, String expectedName,
                                     List<String> expectedColumns) throws SQLException {
        Map<String, Map<Integer, String>> columns = new HashMap<>();
        Map<String, Boolean> nonUnique = new HashMap<>();
        try (ResultSet rows = connection.getMetaData().getIndexInfo(connection.getCatalog(), schema(connection), table, false, false)) {
            while (rows.next()) {
                String name = rows.getString("INDEX_NAME"), column = rows.getString("COLUMN_NAME");
                if (name == null || column == null) continue;
                name = name.toLowerCase(Locale.ROOT);
                columns.computeIfAbsent(name, ignored -> new TreeMap<>()).put(rows.getInt("ORDINAL_POSITION"), column.toLowerCase(Locale.ROOT));
                nonUnique.put(name, rows.getBoolean("NON_UNIQUE"));
            }
        }
        if (columns.containsKey(expectedName) && (!expectedColumns.equals(new ArrayList<>(columns.get(expectedName).values()))
                || !Boolean.TRUE.equals(nonUnique.get(expectedName)))) throw failure("incompatible index " + expectedName);
        for (Map.Entry<String, Map<Integer, String>> entry : columns.entrySet()) {
            if (Boolean.TRUE.equals(nonUnique.get(entry.getKey())) && expectedColumns.equals(new ArrayList<>(entry.getValue().values()))) return;
        }
        throw failure("missing index " + expectedName);
    }

    private static void validateRevisionSnapshot(Connection connection) throws SQLException {
        // One statement obtains clock and message revisions from the same MVCC snapshot;
        // separate reads could falsely flag a live peer's later commit as clock regression.
        String sql = "SELECT (SELECT COUNT(*) FROM message_pipeline_clock),"
                + " (SELECT revision FROM message_pipeline_clock WHERE id = 1), COALESCE(MAX(revision), 0),"
                + " COALESCE(SUM(CASE WHEN revision IS NULL THEN 1 ELSE 0 END), 0),"
                + " COALESCE(SUM(CASE WHEN revision < 0 THEN 1 ELSE 0 END), 0) FROM messages";
        try (PreparedStatement statement = connection.prepareStatement(sql); ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) throw failure("revision snapshot unavailable");
            long count = rows.getLong(1), revision = rows.getLong(2);
            boolean missing = rows.wasNull();
            if (count != 1 || missing) throw failure("message_pipeline_clock must contain only singleton id=1");
            if (rows.getLong(4) != 0) throw failure("legacy NULL message revisions require reviewed baseline migration");
            if (rows.getLong(5) != 0 || revision < 0) throw failure("negative message revision or clock");
            if (revision < rows.getLong(3)) throw failure("message clock is behind persisted revisions; never reset it");
        }
    }

    private record Column(int type, int width, Integer nullable) { }
}
