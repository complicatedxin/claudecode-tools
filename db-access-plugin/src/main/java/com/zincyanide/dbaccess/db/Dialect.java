package com.zincyanide.dbaccess.db;

import com.zincyanide.dbaccess.config.Config;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Per-database extension point. Supporting another database = add a Dialect
 * implementation + its JDBC driver, and register it in {@link Dialects}.
 *
 * <p>Introspection results are plain JSON-friendly maps (serialized as-is to the agent).
 */
public interface Dialect {

    String type();

    /** JDBC URL including forced safety parameters. */
    String jdbcUrl(Config.Datasource ds);

    String validationQuery();

    /** Schemas that must never be written to. */
    Set<String> systemSchemas();

    /** [{name, type, comment}] for the given schema. */
    List<Map<String, Object>> listTables(Connection c, String schema) throws SQLException;

    /** {table, comment, columns[], indexes[], foreignKeys[]}; empty columns when the table does not exist. */
    Map<String, Object> describeTable(Connection c, String schema, String table) throws SQLException;
}