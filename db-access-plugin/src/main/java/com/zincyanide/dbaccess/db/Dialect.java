package com.zincyanide.dbaccess.db;

import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.guard.LimitOutcome;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.Select;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Per-database extension point. Supporting another database = add a Dialect
 * implementation + its JDBC driver, and register it in {@link Dialects}.
 *
 * <p>The dialect owns everything database-specific: JDBC URL, introspection,
 * pagination rewrite, read-only meta statements, system-object protection and
 * capability flags. The SqlGuard keeps the database-neutral rules (single
 * statement, WHERE/tautology, table blacklist, stacking, fail-closed parsing).
 */
public interface Dialect {

    String type();

    /** JDBC URL including forced safety parameters. */
    String jdbcUrl(Config.Datasource ds);

    String validationQuery();

    /** Schemas that must never be written to (normalized lowercase name). */
    boolean isSystemSchema(String schema);

    /** Schema-less system tables (e.g. SQLite sqlite_*). */
    default boolean isSystemTable(String schema, String table) {
        return false;
    }

    /**
     * Pagination rewrite: auto-add the default cap when absent, clamp explicit
     * caps to maxQueryRows. May refuse via {@link LimitOutcome#rejectReason}.
     */
    LimitOutcome applyLimit(Select sel, int defaultQueryLimit, int maxQueryRows);

    /** Dialect-specific read-only meta statements (SHOW/EXPLAIN/DESCRIBE...). */
    boolean isReadOnlyMeta(Statement st);

    /** Extra raw-SQL rejection pattern (e.g. SQL Server locking table hints); null = none. */
    default Pattern extraQueryReject() {
        return null;
    }

    /**
     * Raw-SQL prefix that is provably read-only even when JSqlParser cannot parse it
     * (e.g. SQLite EXPLAIN QUERY PLAN). The guard additionally requires no stacked
     * statements (no internal semicolon). Null = no raw fallback (fail closed).
     */
    default Pattern rawReadOnlyPrefix() {
        return null;
    }

    /** Whether execute_batch can run atomically (false for e.g. ClickHouse). */
    default boolean supportsTransactions() {
        return true;
    }

    /** Pool size cap (SQLite single-writer file lock → 1). */
    default int maxPoolSize() {
        return 2;
    }

    /**
     * Whether Connection.setReadOnly can be toggled on a live connection.
     * sqlite-jdbc forbids it after connect (read-only is only a hint there;
     * the guard enforces read semantics regardless).
     */
    default boolean supportsConnectionReadOnly() {
        return true;
    }

    /** Default schema for unqualified names (PG public, SQL Server dbo); null = database itself. */
    default String defaultSchema() {
        return null;
    }

    /** [{name, type, comment}] for the given schema (null for schema-less databases). */
    List<Map<String, Object>> listTables(Connection c, String schema) throws SQLException;

    /** {table, comment, columns[], indexes[], foreignKeys[]}; empty columns when the table does not exist. */
    Map<String, Object> describeTable(Connection c, String schema, String table) throws SQLException;
}