package com.nexus.chat.config;

import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Locale;
import java.util.Map;

/** Before EntityManagerFactory/automatic DDL: a mapped nullable column is still required by SELECT.
 * This gate only reads the selected catalog's two exact columns. It never repairs schema or data.
 */
@Component
public final class AgentPresetSchemaGate implements HibernatePropertiesCustomizer, Ordered {
    public static final String NOT_READY = "AGENT_PRESET_SCHEMA_NOT_READY";
    private static final String TABLE = "agent_session";
    private static final String COLUMN = "preset_snapshot_json";
    private static final String SCOPE_COLUMN = "scope_contract_version";
    private final DataSource dataSource;

    public AgentPresetSchemaGate(DataSource dataSource) { this.dataSource = dataSource; }
    @Override public int getOrder() { return Ordered.LOWEST_PRECEDENCE; }

    @Override public void customize(Map<String, Object> properties) {
        // Standard JPA connection keys must be rejected BEFORE the H2 in-memory exception.
        for (String key : new String[]{"jakarta.persistence.schema-generation-connection", "javax.persistence.schema-generation-connection"}) {
            if (properties.containsKey(key)) throw failure("external schema connection is not authorized at " + key);
        }
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData metadata = connection.getMetaData();
            String product = metadata.getDatabaseProductName();
            if ("H2".equalsIgnoreCase(product)) {
                // Only an explicitly in-memory create/create-drop fixture may build its own schema.
                // File H2, update/validate/none, and ALL MySQL actions must pass the structure gate.
                String url = metadata.getURL();
                if (url != null && url.startsWith("jdbc:h2:mem:") && createsSchema(properties)) {
                    verifySchemaIntent(properties, true);
                    return;
                }
                validateH2(connection);
            } else if ("MySQL".equalsIgnoreCase(product) || "MariaDB".equalsIgnoreCase(product)) {
                validateMysql(connection);
            } else throw failure("unsupported database dialect");
            verifySchemaIntent(properties, false);
        } catch (SQLException failure) {
            // Driver URLs/messages can contain credentials; retain neither them nor the raw cause.
            throw failure("structure read failed; SQLState=" + (failure.getSQLState() == null ? "unknown" : failure.getSQLState()));
        }
    }

    private static final String HBM_ACTION = "hibernate.hbm2ddl.auto";
    private static final String JAKARTA_ACTION = "jakarta.persistence.schema-generation.database.action";
    private static final String JAVAX_ACTION = "javax.persistence.schema-generation.database.action";

    private static String action(Map<String, Object> properties, String key) {
        if (!properties.containsKey(key)) return null; // Exact absence, not a configured null/blank/unknown value.
        Object value = properties.get(key);
        if (value instanceof String text && !text.isBlank()) return text.trim().toLowerCase(Locale.ROOT);
        if (value instanceof org.hibernate.tool.schema.Action intent)
            return intent.name().toLowerCase(Locale.ROOT).replace('_', '-');
        throw failure("invalid schema action at " + key); // Never print configuration values or driver details.
    }

    private static boolean createsSchema(Map<String, Object> properties) {
        String jpa = properties.containsKey(JAKARTA_ACTION) ? action(properties, JAKARTA_ACTION)
                : action(properties, JAVAX_ACTION);
        if (jpa != null) return "create".equals(jpa) || "drop-and-create".equals(jpa);
        String hibernate = action(properties, HBM_ACTION);
        return "create".equals(hibernate) || "create-drop".equals(hibernate);
    }

    /** Validate EVERY intent, not just the winning setting: an ignored write/unknown setting is unsafe too. */
    private static void verifySchemaIntent(Map<String, Object> properties, boolean isolatedCreation) {
        for (String key : new String[]{HBM_ACTION, JAKARTA_ACTION, JAVAX_ACTION,
                "spring.jpa.hibernate.ddl-auto", "spring.jpa.properties.hibernate.hbm2ddl.auto"}) {
            String value = action(properties, key);
            if (value == null || "none".equals(value) || "validate".equals(value)) continue;
            boolean fixtureCreate = isolatedCreation && (HBM_ACTION.equals(key)
                    ? "create".equals(value) || "create-drop".equals(value)
                    : (JAKARTA_ACTION.equals(key) || JAVAX_ACTION.equals(key))
                        && ("create".equals(value) || "drop-and-create".equals(value)));
            if (!fixtureCreate) throw failure("write or unknown schema action at " + key + "; require none/validate");
        }
        for (String key : new String[]{"jakarta.persistence.schema-generation.scripts.action",
                "javax.persistence.schema-generation.scripts.action"}) {
            String value = action(properties, key);
            if (value != null && !"none".equals(value))
                throw failure("script generation is not authorized at " + key);
        }
        for (String key : new String[]{"hibernate.hbm2ddl.create_namespaces", "jakarta.persistence.create-database-schemas",
                "javax.persistence.create-database-schemas", "spring.jpa.generate-ddl"}) {
            if (!properties.containsKey(key)) continue;
            Object value = properties.get(key);
            boolean no = Boolean.FALSE.equals(value) || value instanceof String text && "false".equalsIgnoreCase(text.trim());
            boolean yes = Boolean.TRUE.equals(value) || value instanceof String text && "true".equalsIgnoreCase(text.trim());
            if (!no && !(yes && isolatedCreation && !"spring.jpa.generate-ddl".equals(key)))
                throw failure("write or invalid schema flag at " + key);
        }
        // A different schema connection or supplied SQL must not redirect the in-memory exception
        // to another target or execute arbitrary scripts. This gate grants no script/file writes.
        for (String key : new String[]{"jakarta.persistence.schema-generation.connection", "javax.persistence.schema-generation.connection",
                "jakarta.persistence.schema-generation.create-source", "javax.persistence.schema-generation.create-source",
                "jakarta.persistence.schema-generation.drop-source", "javax.persistence.schema-generation.drop-source",
                "jakarta.persistence.schema-generation.create-script-source", "javax.persistence.schema-generation.create-script-source",
                "jakarta.persistence.schema-generation.drop-script-source", "javax.persistence.schema-generation.drop-script-source",
                "jakarta.persistence.schema-generation.scripts.create-target", "javax.persistence.schema-generation.scripts.create-target",
                "jakarta.persistence.schema-generation.scripts.drop-target", "javax.persistence.schema-generation.scripts.drop-target",
                "jakarta.persistence.sql-load-script-source", "javax.persistence.sql-load-script-source", "hibernate.hbm2ddl.import_files"}) {
            if (!properties.containsKey(key)) continue;
            Object source = properties.get(key);
            if ((key.endsWith(".create-source") || key.endsWith(".drop-source"))
                    && source instanceof String text && "metadata".equalsIgnoreCase(text.trim())) continue;
            if (!("hibernate.hbm2ddl.import_files".equals(key) && "".equals(source)))
                throw failure("external schema/script input or target is not authorized at " + key);
        }
        if (!isolatedCreation && !properties.containsKey(HBM_ACTION)) {
            // Seal the factory-local absent default against a later vendor-adapter DDL default.
            // Explicit validate is preserved; no real/private/global configuration file is changed.
            try { properties.put(HBM_ACTION, "none"); }
            catch (RuntimeException unsealable) { throw failure("cannot seal absent Hibernate schema action to none"); }
        }
    }

    private static void validateMysql(Connection connection) throws SQLException {
        String catalog = connection.getCatalog();
        if (catalog == null || catalog.isBlank()) throw failure("selected catalog is required");
        validateMysqlColumn(connection, catalog, COLUMN, false);
        validateMysqlColumn(connection, catalog, SCOPE_COLUMN, true);
    }

    private static void validateMysqlColumn(Connection connection, String catalog, String column, boolean scopeVersion) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT TABLE_SCHEMA,TABLE_NAME,COLUMN_NAME,DATA_TYPE,COLUMN_TYPE,IS_NULLABLE,COLUMN_DEFAULT,EXTRA,CHARACTER_SET_NAME"
                        + " FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=? AND TABLE_NAME=? AND COLUMN_NAME=?")) {
            statement.setString(1, catalog); statement.setString(2, TABLE); statement.setString(3, column);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) throw failure("missing " + TABLE + "." + column);
                boolean typeMatches = scopeVersion
                        ? "int".equalsIgnoreCase(rows.getString("DATA_TYPE"))
                            && ("int".equalsIgnoreCase(rows.getString("COLUMN_TYPE")) || "int(11)".equalsIgnoreCase(rows.getString("COLUMN_TYPE")))
                            && rows.getString("CHARACTER_SET_NAME") == null
                        : "text".equalsIgnoreCase(rows.getString("DATA_TYPE"))
                            && "text".equalsIgnoreCase(rows.getString("COLUMN_TYPE"))
                            && "utf8mb4".equalsIgnoreCase(rows.getString("CHARACTER_SET_NAME"));
                if (!catalog.equals(rows.getString("TABLE_SCHEMA")) || !TABLE.equals(rows.getString("TABLE_NAME"))
                        || !column.equals(rows.getString("COLUMN_NAME")) || !typeMatches
                        || !"YES".equals(rows.getString("IS_NULLABLE")) || rows.getObject("COLUMN_DEFAULT") != null
                        || !"".equals(rows.getString("EXTRA")))
                    throw failure("incompatible " + TABLE + "." + column + (scopeVersion
                            ? " (requires nullable signed INT, NULL default, no generation)"
                            : " (requires nullable utf8mb4 TEXT, NULL default, no generation)"));
                if (rows.next()) throw failure("ambiguous target column");
            }
        }
    }

    private static void validateH2(Connection connection) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String catalog = connection.getCatalog(), schema = connection.getSchema();
        if (catalog == null || schema == null) throw failure("selected catalog/schema is required");
        validateH2Column(metadata, catalog, schema, COLUMN, false);
        validateH2Column(metadata, catalog, schema, SCOPE_COLUMN, true);
    }

    private static void validateH2Column(DatabaseMetaData metadata, String catalog, String schema,
            String name, boolean scopeVersion) throws SQLException {
        String table = storedIdentifier(metadata, TABLE), column = storedIdentifier(metadata, name);
        try (ResultSet rows = metadata.getColumns(catalog, schema, table, column)) {
            int matched = 0;
            while (rows.next()) {
                // JDBC patterns treat underscores as wildcards. Never validate another catalog/table.
                if (!catalog.equals(rows.getString("TABLE_CAT")) || !schema.equals(rows.getString("TABLE_SCHEM"))
                        || !table.equals(rows.getString("TABLE_NAME")) || !column.equals(rows.getString("COLUMN_NAME"))) continue;
                matched++;
                int type = rows.getInt("DATA_TYPE");
                String defaultValue = rows.getString("COLUMN_DEF");
                boolean typeMatches = scopeVersion ? type == Types.INTEGER
                        : (type == Types.CLOB || type == Types.LONGVARCHAR || type == Types.VARCHAR)
                            && rows.getInt("COLUMN_SIZE") >= 60_000;
                if (!typeMatches || rows.getInt("NULLABLE") != DatabaseMetaData.columnNullable
                        || (defaultValue != null && !"NULL".equalsIgnoreCase(defaultValue.trim()))
                        || "YES".equalsIgnoreCase(rows.getString("IS_GENERATEDCOLUMN"))
                        || "YES".equalsIgnoreCase(rows.getString("IS_AUTOINCREMENT")))
                    throw failure("incompatible " + TABLE + "." + name + " in isolated H2 schema");
            }
            if (matched != 1) throw failure("missing or ambiguous " + TABLE + "." + name);
        }
    }

    private static String storedIdentifier(DatabaseMetaData metadata, String identifier) throws SQLException {
        if (metadata.storesUpperCaseIdentifiers()) return identifier.toUpperCase(Locale.ROOT);
        if (metadata.storesLowerCaseIdentifiers()) return identifier.toLowerCase(Locale.ROOT);
        return identifier;
    }

    private static IllegalStateException failure(String detail) {
        return new IllegalStateException(NOT_READY + ": " + detail
                + ". Keep writers stopped and review db/manual/agent-preset-snapshot-v1.sql before starting Java."
                + " This gate never issues DDL or falls back to legacy.");
    }
}
