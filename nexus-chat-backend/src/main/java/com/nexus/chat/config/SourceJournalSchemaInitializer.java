package com.nexus.chat.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.net.URI;
import java.sql.*;
import java.util.*;

/** JDBC journals are not JPA entities. Prepare only an explicitly local target,
 * then validate before any journal consumer or scheduled recovery is created.
 * Never reads business rows, adopts quota balances, or runs schema_full.sql. */
@Component("sourceJournalSchemaInitializer")
@DependsOn("entityManagerFactory")
public class SourceJournalSchemaInitializer implements InitializingBean {
    public static final String AUTO_PREPARE = "nexus.schema.source-journals.auto-prepare";
    private static final Set<String> LOCAL_PROFILES = Set.of("default", "local", "dev", "development");
    private final DataSource dataSource;
    private final Environment environment;

    public SourceJournalSchemaInitializer(DataSource dataSource, Environment environment) {
        this.dataSource = dataSource;
        this.environment = environment;
    }

    @Override
    public void afterPropertiesSet() {
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData metadata = connection.getMetaData();
            String product = metadata.getDatabaseProductName();
            boolean mysql = "MySQL".equalsIgnoreCase(product) || "MariaDB".equalsIgnoreCase(product);
            if (!mysql && !"H2".equalsIgnoreCase(product)) throw failure("unsupported database dialect");
            boolean local = localProfiles(environment) && localDatabase(metadata.getURL(), product);
            boolean prepare = environment.getProperty(AUTO_PREPARE, Boolean.class, local);
            if (prepare && !local) throw failure("automatic preparation requires a local profile AND a loopback database");
            for (Table table : tables(mysql)) validateTable(connection, table, prepare);
        } catch (SQLException error) {
            // Driver messages/URLs may contain credentials. Keep only the SQL state.
            throw failure("database access or DDL failed; SQLState=" + Objects.toString(error.getSQLState(), "unknown"));
        }
    }

    static boolean localProfiles(Environment environment) {
        String[] profiles = environment.getActiveProfiles();
        if (profiles.length == 0) profiles = environment.getDefaultProfiles();
        return profiles.length > 0 && Arrays.stream(profiles).allMatch(LOCAL_PROFILES::contains);
    }

    static boolean localDatabase(String url, String product) {
        if (url == null) return false;
        if ("H2".equalsIgnoreCase(product)) return url.startsWith("jdbc:h2:mem:");
        if (!(url.startsWith("jdbc:mysql://") || url.startsWith("jdbc:mariadb://"))) return false;
        try {
            URI target = URI.create(url.substring("jdbc:".length()));
            String host = target.getHost(), path = target.getPath();
            if (path == null || path.length() < 2 || path.substring(1).contains("/")) return false;
            String database = path.substring(1).toLowerCase(Locale.ROOT);
            if (Set.of("mysql", "information_schema", "performance_schema", "sys").contains(database)) return false;
            return host != null && Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(host.toLowerCase(Locale.ROOT))
                    && target.getRawUserInfo() == null;
        } catch (IllegalArgumentException invalid) { return false; }
    }

    private static IllegalStateException failure(String detail) {
        return new IllegalStateException("SOURCE_JOURNAL_SCHEMA_NOT_READY: " + detail
                + ". Keep writers stopped; review db/manual/workspace-quota-source-v1.sql and db/manual/kb-quota-source-v1.sql"
                + " against the target schema. Do not reset data or disable recovery.");
    }

    private static void validateTable(Connection connection, Table table, boolean prepare) throws SQLException {
        String actual = findTable(connection, table.name());
        if (actual == null) {
            if (!prepare) throw failure("missing table " + table.name() + " (validation-only target)");
            execute(connection, table.create());
            actual = findTable(connection, table.name());
            if (actual == null) throw failure("table creation was not confirmed: " + table.name());
        }
        Map<String, ActualColumn> columns = columns(connection, actual);
        for (Column expected : table.columns()) {
            if (!columns.containsKey(expected.name())) {
                if (!prepare || !expected.safeToAdd()) throw failure("missing column " + table.name() + "." + expected.name()
                        + "; its existing-row meaning requires a reviewed migration");
                try { execute(connection, "ALTER TABLE " + table.name() + " ADD COLUMN " + expected.definition()); }
                catch (SQLException concurrent) {
                    // Another local instance may have added it. Only verified shape permits continuation.
                    if (!columns(connection, actual).containsKey(expected.name())) throw concurrent;
                }
                columns = columns(connection, actual);
            }
            ActualColumn column = columns.get(expected.name());
            if (column == null || !expected.accepts(column)) throw failure("incompatible column " + table.name() + "." + expected.name());
        }
        List<String> primary = primaryKey(connection, actual);
        if (!primary.equals(table.primary())) throw failure("incompatible primary key on " + table.name());
        for (Index expected : table.indexes()) {
            Map<String, ActualIndex> indexes = indexes(connection, actual);
            ActualIndex named = indexes.get(expected.name());
            if (named != null && !expected.matches(named)) throw failure("incompatible index " + table.name() + "." + expected.name());
            if (indexes.values().stream().anyMatch(expected::matches)) continue;
            if (!prepare) throw failure("missing index " + table.name() + "." + expected.name());
            try { execute(connection, "CREATE " + (expected.unique() ? "UNIQUE " : "") + "INDEX " + expected.name()
                    + " ON " + table.name() + " (" + String.join(",", expected.columns()) + ")"); }
            catch (SQLException concurrent) {
                if (indexes(connection, actual).values().stream().noneMatch(expected::matches)) throw concurrent;
            }
            if (indexes(connection, actual).values().stream().noneMatch(expected::matches)) throw failure("index creation was not confirmed: " + expected.name());
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) { statement.executeUpdate(sql); }
    }

    private static String schema(Connection connection) throws SQLException {
        try { return connection.getSchema(); } catch (SQLFeatureNotSupportedException ignored) { return null; }
    }

    private static String findTable(Connection connection, String name) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        try (ResultSet rows = metadata.getTables(connection.getCatalog(), schema(connection), null, new String[]{"TABLE"})) {
            while (rows.next()) {
                String actual = rows.getString("TABLE_NAME");
                if (name.equals(actual) || ((metadata.storesUpperCaseIdentifiers() || metadata.storesLowerCaseIdentifiers()) && name.equalsIgnoreCase(actual))) return actual;
            }
        }
        return null;
    }

    private static Map<String, ActualColumn> columns(Connection connection, String table) throws SQLException {
        Map<String, ActualColumn> columns = new HashMap<>();
        try (ResultSet rows = connection.getMetaData().getColumns(connection.getCatalog(), schema(connection), table, null)) {
            while (rows.next()) {
                // JDBC table patterns interpret underscores as wildcards. Never merge a similarly named table's columns.
                if (!table.equals(rows.getString("TABLE_NAME"))) continue;
                columns.put(rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT),
                        new ActualColumn(rows.getInt("DATA_TYPE"), rows.getInt("COLUMN_SIZE"), rows.getInt("NULLABLE"), rows.getString("COLUMN_DEF")));
            }
        }
        return columns;
    }

    private static List<String> primaryKey(Connection connection, String table) throws SQLException {
        Map<Integer, String> key = new TreeMap<>();
        try (ResultSet rows = connection.getMetaData().getPrimaryKeys(connection.getCatalog(), schema(connection), table)) {
            while (rows.next()) key.put(rows.getInt("KEY_SEQ"), rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
        }
        return List.copyOf(key.values());
    }

    private static Map<String, ActualIndex> indexes(Connection connection, String table) throws SQLException {
        Map<String, SortedMap<Integer, String>> columns = new HashMap<>();
        Map<String, Boolean> unique = new HashMap<>();
        try (ResultSet rows = connection.getMetaData().getIndexInfo(connection.getCatalog(), schema(connection), table, false, false)) {
            while (rows.next()) {
                String name = rows.getString("INDEX_NAME"), column = rows.getString("COLUMN_NAME");
                if (name == null || column == null) continue;
                name = name.toLowerCase(Locale.ROOT);
                columns.computeIfAbsent(name, unused -> new TreeMap<>()).put(rows.getInt("ORDINAL_POSITION"), column.toLowerCase(Locale.ROOT));
                unique.put(name, !rows.getBoolean("NON_UNIQUE"));
            }
        }
        Map<String, ActualIndex> indexes = new HashMap<>();
        columns.forEach((name, values) -> indexes.put(name, new ActualIndex(List.copyOf(values.values()), unique.get(name))));
        return indexes;
    }

    private record ActualColumn(int type, int size, int nullable, String defaultValue) { }
    private record ActualIndex(List<String> columns, boolean unique) { }
    private record Index(String name, List<String> columns, boolean unique) {
        boolean matches(ActualIndex actual) { return columns.equals(actual.columns()) && unique == actual.unique(); }
    }
    private record Column(String name, String definition, int type, int minimumSize, boolean nullable, String expectedDefault, boolean safeToAdd) {
        boolean accepts(ActualColumn actual) {
            boolean compatible = type == actual.type() || (type == Types.BOOLEAN && Set.of(Types.BIT, Types.TINYINT).contains(actual.type()));
            if (!compatible || (minimumSize > 0 && actual.size() < minimumSize)) return false;
            if (actual.nullable() != (nullable ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls)) return false;
            if (expectedDefault == null) return true;
            String value = Objects.toString(actual.defaultValue(), "").toUpperCase(Locale.ROOT).replaceAll("[\\s'\"()]", "");
            return switch (expectedDefault) {
                case "FALSE" -> Set.of("FALSE", "0", "B0").contains(value);
                case "CURRENT_TIMESTAMP" -> value.startsWith("CURRENT_TIMESTAMP");
                default -> expectedDefault.equals(value);
            };
        }
    }
    private record Table(String name, List<Column> columns, List<String> primary, List<Index> indexes, String suffix) {
        String create() { return "CREATE TABLE IF NOT EXISTS " + name + " (" + String.join(",", columns.stream().map(Column::definition).toList())
                + ", PRIMARY KEY (" + String.join(",", primary) + "))" + suffix; }
    }
    private static Column required(String name, String type, int jdbcType, int width) { return new Column(name, name + " " + type + " NOT NULL", jdbcType, width, false, null, false); }
    private static Column defaults(String name, String type, int jdbcType, String value, boolean safe) { return new Column(name, name + " " + type + " NOT NULL DEFAULT " + value, jdbcType, 0, false, value, safe); }
    private static Column optional(String name, int width) { return new Column(name, name + " VARCHAR(" + width + ") NULL", Types.VARCHAR, width, true, null, true); }
    private static Index index(String name, boolean unique, String... columns) { return new Index(name, List.of(columns), unique); }

    private static List<Table> tables(boolean mysql) {
        String suffix = mysql ? " ENGINE=InnoDB" : "";
        List<Column> workspace = List.of(required("operation_id", "VARCHAR(36)", Types.VARCHAR, 36), required("owner_id", "BIGINT", Types.BIGINT, 0),
                required("session_id", "VARCHAR(64)", Types.VARCHAR, 64), required("attachment_id", "VARCHAR(64)", Types.VARCHAR, 64),
                required("root_alias", "VARCHAR(32)", Types.VARCHAR, 32), required("target_relative", "VARCHAR(130)", Types.VARCHAR, 130),
                required("state", "VARCHAR(16)", Types.VARCHAR, 16), defaults("retry_attempts", "INT", Types.INTEGER, "0", true),
                defaults("retry_at", "TIMESTAMP", Types.TIMESTAMP, "CURRENT_TIMESTAMP", true), defaults("created_at", "TIMESTAMP", Types.TIMESTAMP, "CURRENT_TIMESTAMP", true));
        List<Column> kb = new ArrayList<>(List.of(required("doc_id", "VARCHAR(64)", Types.VARCHAR, 64), required("kb_id", "VARCHAR(64)", Types.VARCHAR, 64),
                required("owner_id", "BIGINT", Types.BIGINT, 0), required("root_alias", "VARCHAR(32)", Types.VARCHAR, 32), required("target_relative", "VARCHAR(150)", Types.VARCHAR, 150),
                optional("reservation_id", 36), required("state", "VARCHAR(16)", Types.VARCHAR, 16), defaults("created_at", "TIMESTAMP", Types.TIMESTAMP, "CURRENT_TIMESTAMP", true),
                new Column("updated_at", "updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP" + (mysql ? " ON UPDATE CURRENT_TIMESTAMP" : ""), Types.TIMESTAMP, 0, false, "CURRENT_TIMESTAMP", true)));
        return List.of(new Table("workspace_quota_ledger", List.of(required("owner_id", "BIGINT", Types.BIGINT, 0), required("session_id", "VARCHAR(64)", Types.VARCHAR, 64),
                        defaults("charged_bytes", "BIGINT", Types.BIGINT, "0", false), defaults("quota_initialized", "BOOLEAN", Types.BOOLEAN, "FALSE", false)),
                        List.of("owner_id", "session_id"), List.of(), suffix),
                new Table("workspace_source_journal", workspace, List.of("operation_id"), List.of(index("idx_workspace_pending", false, "state", "created_at", "operation_id"), index("idx_workspace_target", false, "owner_id", "session_id", "attachment_id")), suffix),
                new Table("kb_source_journal", kb, List.of("doc_id"), List.of(index("uk_kb_source_mapping", true, "root_alias", "target_relative"), index("idx_kb_source_retry", false, "state", "updated_at", "doc_id"), index("idx_kb_source_owner", false, "owner_id", "kb_id")), suffix));
    }
}
