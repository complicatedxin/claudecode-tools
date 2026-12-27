package com.zincyanide.dbaccess.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zincyanide.dbaccess.audit.AuditLog;
import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.config.ConfigManager;
import com.zincyanide.dbaccess.db.DataSourceManager;
import com.zincyanide.dbaccess.db.Dialect;
import com.zincyanide.dbaccess.db.Dialects;
import com.zincyanide.dbaccess.exec.BatchResult;
import com.zincyanide.dbaccess.exec.ExecResult;
import com.zincyanide.dbaccess.exec.QueryExecutor;
import com.zincyanide.dbaccess.exec.QueryResult;
import com.zincyanide.dbaccess.guard.GuardResult;
import com.zincyanide.dbaccess.guard.SqlGuard;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The five MCP tools: list_datasources, list_tables, describe_table, query, execute.
 *
 * <p>Read tools carry readOnlyHint=true; execute carries readOnlyHint=false +
 * destructiveHint=true so the client (Claude Code) prompts the user for every
 * write, displaying the SQL argument.
 */
public final class Tools {

    private static final String SCHEMA_NO_ARGS =
            "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}";
    private static final String SCHEMA_DS =
            "{\"type\":\"object\",\"properties\":{\"datasource\":{\"type\":\"string\","
                    + "\"description\":\"Datasource name from list_datasources\"}},"
                    + "\"required\":[\"datasource\"],\"additionalProperties\":false}";
    private static final String SCHEMA_DS_TABLE =
            "{\"type\":\"object\",\"properties\":{\"datasource\":{\"type\":\"string\","
                    + "\"description\":\"Datasource name from list_datasources\"},"
                    + "\"table\":{\"type\":\"string\",\"description\":\"Table name from list_tables\"}},"
                    + "\"required\":[\"datasource\",\"table\"],\"additionalProperties\":false}";
    private static final String SCHEMA_DS_SQL =
            "{\"type\":\"object\",\"properties\":{\"datasource\":{\"type\":\"string\","
                    + "\"description\":\"Datasource name from list_datasources\"},"
                    + "\"sql\":{\"type\":\"string\",\"description\":\"Exactly one SQL statement\"}},"
                    + "\"required\":[\"datasource\",\"sql\"],\"additionalProperties\":false}";
    private static final String SCHEMA_DS_STATEMENTS =
            "{\"type\":\"object\",\"properties\":{\"datasource\":{\"type\":\"string\","
                    + "\"description\":\"Datasource name from list_datasources\"},"
                    + "\"statements\":{\"type\":\"array\",\"items\":{\"type\":\"string\"},\"minItems\":1,"
                    + "\"description\":\"Ordered single SQL statements (INSERT/UPDATE/DELETE), "
                    + "executed atomically in one transaction\"}},"
                    + "\"required\":[\"datasource\",\"statements\"],\"additionalProperties\":false}";

    private final ConfigManager cm;
    private final DataSourceManager dsm;
    private final ConcurrentHashMap<String, SqlGuard> guards = new ConcurrentHashMap<String, SqlGuard>();
    private final QueryExecutor exec;
    private final AuditLog audit;
    private final McpJsonMapper mapper;
    private final ObjectMapper om = new ObjectMapper();

    public Tools(ConfigManager cm, DataSourceManager dsm, AuditLog audit, McpJsonMapper mapper) {
        this.cm = cm;
        this.dsm = dsm;
        this.audit = audit;
        this.mapper = mapper;
        this.exec = new QueryExecutor(dsm);
    }

    private SqlGuard guardFor(String type) {
        SqlGuard g = guards.get(type);
        if (g == null) {
            g = new SqlGuard(Dialects.forType(type));
            SqlGuard prev = guards.putIfAbsent(type, g);
            if (prev != null) {
                g = prev;
            }
        }
        return g;
    }

    /** Schema used for introspection and unqualified-name protection. */
    private static String effectiveSchema(Config.Datasource ds, Dialect d) {
        if (ds.schema != null && !ds.schema.trim().isEmpty()) {
            return ds.schema.trim();
        }
        if (d.defaultSchema() != null) {
            return d.defaultSchema();
        }
        return ds.database;
    }

    public void registerAll(McpServer.SyncSpecification<?> spec) {
        spec.toolCall(tool("list_datasources",
                "List configured database datasources with read/write flags and status. "
                        + "Never returns credentials. Start here.",
                SCHEMA_NO_ARGS, readAnnotations()),
                (ex, req) -> handle(() -> listDatasources()));

        spec.toolCall(tool("list_tables",
                "List tables (name/type/comment) in a datasource's database. "
                        + "Always available, even when data reads are disabled.",
                SCHEMA_DS, readAnnotations()),
                (ex, req) -> handle(() -> listTables(arg(req, "datasource"))));

        spec.toolCall(tool("describe_table",
                "Get the full structure of one table: columns (type/nullable/default/key/comment), "
                        + "indexes, foreign keys, table comment. Always available. Use before writing SQL.",
                SCHEMA_DS_TABLE, readAnnotations()),
                (ex, req) -> handle(() -> describeTable(arg(req, "datasource"), arg(req, "table"))));

        spec.toolCall(tool("query",
                "Run a read-only SQL statement (SELECT / SHOW / EXPLAIN / DESCRIBE) on a datasource. "
                        + "A SELECT without explicit LIMIT gets LIMIT defaultQueryLimit (default 20) appended; "
                        + "an explicit LIMIT above maxQueryRows (default 1000) is clamped. Long cells are truncated. "
                        + "Returns JSON {columns, rows, rowCount, truncated, elapsedMs}. "
                        + "Rejections explain the violated rule — do not retry rejected SQL unchanged.",
                SCHEMA_DS_SQL, readAnnotations()),
                (ex, req) -> handle(() -> query(arg(req, "datasource"), arg(req, "sql"))));

        spec.toolCall(tool("execute",
                "Run a data-modification statement: INSERT / UPDATE / DELETE only. "
                        + "UPDATE/DELETE require a non-tautological WHERE. System schemas and writeDenyTables "
                        + "are write-protected. DDL (CREATE/ALTER/DROP/TRUNCATE), GRANT, CALL, LOAD DATA, REPLACE "
                        + "are rejected — ask the user to run those manually. Every call requires explicit user "
                        + "confirmation in the client, which displays the SQL. "
                        + "Returns JSON {affectedRows, insertId, elapsedMs}.",
                SCHEMA_DS_SQL, writeAnnotations()),
                (ex, req) -> handle(() -> execute(arg(req, "datasource"), arg(req, "sql"))));

        spec.toolCall(tool("execute_batch",
                "Execute multiple data-modification statements (INSERT/UPDATE/DELETE only) "
                        + "atomically in ONE transaction. All statements are guard-checked up front: "
                        + "any rejection refuses the whole batch with nothing executed; any runtime "
                        + "failure rolls back everything. One user confirmation shows all statements. "
                        + "Same rules as execute (WHERE required for UPDATE/DELETE, system schemas and "
                        + "writeDenyTables protected, DDL rejected). Max maxBatchStatements (default 50). "
                        + "Returns JSON {results:[{index,affectedRows,insertId}], totalAffectedRows, elapsedMs}.",
                SCHEMA_DS_STATEMENTS, writeAnnotations()),
                (ex, req) -> handle(() -> executeBatch(arg(req, "datasource"),
                        req.arguments() == null ? null : req.arguments().get("statements"))));
    }

    // --------------------------------------------------------------- handlers

    private McpSchema.CallToolResult listDatasources() {
        Config cfg = cm.get();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("configPath", cfg.sourcePath);
        // Hot-reload health: a broken edit keeps the previous config serving; say so explicitly.
        String status;
        if (cfg.loadError != null) {
            status = "unavailable";
            out.put("configError", cfg.loadError);
        } else if (cm.lastReloadError() != null) {
            status = "parse_error_kept_previous";
            out.put("configReloadError", cm.lastReloadError());
        } else {
            status = "ok";
        }
        out.put("configStatus", status);
        out.put("configLastLoaded", cm.lastReloadTime().toString());
        List<Map<String, Object>> arr = new ArrayList<Map<String, Object>>();
        for (Config.Datasource ds : cfg.datasources) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", ds.name);
            m.put("type", ds.type);
            if (ds.file != null) {
                m.put("file", ds.file);
            } else {
                m.put("host", ds.host);
                m.put("port", Integer.valueOf(ds.port));
            }
            m.put("database", ds.database);
            if (ds.schema != null) {
                m.put("schema", ds.schema);
            }
            m.put("read", Boolean.valueOf(ds.read));
            m.put("write", Boolean.valueOf(ds.write));
            m.put("writeDenyTables", ds.writeDenyTables);
            m.put("status", ds.configError == null ? "ok" : "misconfigured");
            if (ds.configError != null) {
                m.put("configError", ds.configError);
            }
            arr.add(m);
        }
        out.put("datasources", arr);
        return ok(out);
    }

    private McpSchema.CallToolResult listTables(String dsName) throws Exception {
        Config.Datasource ds = resolve(dsName);
        Dialect d = dialect(ds);
        try (Connection c = dsm.get(ds)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("datasource", ds.name);
            out.put("database", ds.database != null ? ds.database : ds.file);
            out.put("tables", d.listTables(c, effectiveSchema(ds, d)));
            return ok(out);
        }
    }

    private McpSchema.CallToolResult describeTable(String dsName, String table) throws Exception {
        Config.Datasource ds = resolve(dsName);
        if (table == null || table.trim().isEmpty()) {
            return err("argument 'table' is required.", "Use list_tables to see table names.");
        }
        Dialect d = dialect(ds);
        try (Connection c = dsm.get(ds)) {
            Map<String, Object> detail = d.describeTable(c, effectiveSchema(ds, d), table.trim());
            Object cols = detail.get("columns");
            if (cols instanceof List && ((List<?>) cols).isEmpty()) {
                return err("table '" + table + "' not found in database '" + ds.database + "'.",
                        "Use list_tables to see available tables.");
            }
            return ok(detail);
        }
    }

    private McpSchema.CallToolResult query(String dsName, String sql) throws Exception {
        Config.Datasource ds = resolve(dsName);
        GuardResult g = guardFor(ds.type).checkQuery(sql, ds);
        if (!g.allowed) {
            audit.write("query", ds.name, sql, "rejected", g.reason);
            return err(g.reason, null);
        }
        QueryResult r = exec.query(ds, g.sql, g.appliedLimit, g.limitClamped, g.limitAuto);
        return ok(r);
    }

    private McpSchema.CallToolResult execute(String dsName, String sql) throws Exception {
        Config.Datasource ds = resolve(dsName);
        GuardResult g = guardFor(ds.type).checkExecute(sql, ds);
        if (!g.allowed) {
            audit.write("execute", ds.name, sql, "rejected", g.reason);
            return err(g.reason, null);
        }
        try {
            ExecResult r = exec.execute(ds, g.sql);
            audit.write("execute", ds.name, sql, "ok", "affectedRows=" + r.affectedRows);
            return ok(r);
        } catch (SQLException e) {
            audit.write("execute", ds.name, sql, "db_error", e.getMessage());
            throw e;
        }
    }

    private McpSchema.CallToolResult executeBatch(String dsName, Object statementsRaw) throws Exception {
        Config.Datasource ds = resolve(dsName);
        Dialect d = dialect(ds);
        if (!d.supportsTransactions()) {
            return err("datasource type '" + ds.type + "' does not support transactions — "
                    + "execute_batch is unavailable. Use single execute calls instead.", null);
        }
        List<String> statements = validateStatements(statementsRaw, cm.get().defaults.maxBatchStatements);
        String auditSql = om.writeValueAsString(statements);

        // Precheck ALL statements before touching the database: any rejection refuses
        // the whole batch with zero execution.
        SqlGuard guard = guardFor(ds.type);
        List<String> approved = new ArrayList<String>();
        for (int i = 0; i < statements.size(); i++) {
            GuardResult g = guard.checkExecute(statements.get(i), ds);
            if (!g.allowed) {
                String reason = "statement #" + (i + 1) + " rejected: " + g.reason
                        + " — whole batch refused, nothing executed.";
                audit.write("execute_batch", ds.name, auditSql, "rejected", reason);
                return err(reason, null);
            }
            approved.add(g.sql);
        }
        try {
            BatchResult r = exec.executeBatch(ds, approved);
            audit.write("execute_batch", ds.name, auditSql, "ok",
                    "totalAffectedRows=" + r.totalAffectedRows);
            return ok(r);
        } catch (QueryExecutor.BatchExecutionException e) {
            String detail = "statement #" + (e.failedIndex + 1) + ": " + e.getMessage()
                    + " (batch rolled back)";
            audit.write("execute_batch", ds.name, auditSql, "db_error", detail);
            return err("statement #" + (e.failedIndex + 1) + " failed: " + e.getMessage()
                    + " — entire batch rolled back, nothing persisted.",
                    "Fix the failing statement and resubmit the batch.");
        } catch (SQLException e) {
            audit.write("execute_batch", ds.name, auditSql, "db_error", e.getMessage());
            throw e;
        }
    }

    private static List<String> validateStatements(Object raw, int max) throws ToolException {
        if (!(raw instanceof List)) {
            throw new ToolException("argument 'statements' must be an array of SQL strings.", null);
        }
        List<?> list = (List<?>) raw;
        if (list.isEmpty()) {
            throw new ToolException("'statements' must contain at least one statement.", null);
        }
        if (list.size() > max) {
            throw new ToolException("batch too large: " + list.size() + " statements "
                    + "(maxBatchStatements=" + max + "). Split into smaller batches.", null);
        }
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < list.size(); i++) {
            Object o = list.get(i);
            if (!(o instanceof String)) {
                throw new ToolException("statements[" + i + "] is not a string.", null);
            }
            out.add((String) o);
        }
        return out;
    }

    // --------------------------------------------------------------- plumbing

    private interface Body {
        McpSchema.CallToolResult run() throws Exception;
    }

    private McpSchema.CallToolResult handle(Body body) {
        try {
            return body.run();
        } catch (ToolException e) {
            return err(e.getMessage(), e.hint);
        } catch (SQLException e) {
            return err("Database error: " + e.getMessage()
                            + " [SQLState=" + e.getSQLState() + ", vendorCode=" + e.getErrorCode() + "]",
                    "Read the error, fix the SQL or schema assumption, then retry.");
        } catch (Exception e) {
            return err("Internal error: " + e, null);
        }
    }

    private Dialect dialect(Config.Datasource ds) throws ToolException {
        Dialect d = Dialects.forType(ds.type);
        if (d == null) {
            throw new ToolException("unsupported datasource type '" + ds.type + "'.", "Supported: mysql");
        }
        return d;
    }

    private McpSchema.Tool tool(String name, String description, String schemaJson,
                                McpSchema.ToolAnnotations annotations) {
        return McpSchema.Tool.builder(name)
                .description(description)
                .inputSchema(mapper, schemaJson)
                .annotations(annotations)
                .build();
    }

    private static McpSchema.ToolAnnotations readAnnotations() {
        return McpSchema.ToolAnnotations.builder()
                .readOnlyHint(true).destructiveHint(false).idempotentHint(true).openWorldHint(false)
                .build();
    }

    private static McpSchema.ToolAnnotations writeAnnotations() {
        return McpSchema.ToolAnnotations.builder()
                .readOnlyHint(false).destructiveHint(true).idempotentHint(false).openWorldHint(false)
                .build();
    }

    private static String arg(McpSchema.CallToolRequest req, String key) {
        Object v = req.arguments() == null ? null : req.arguments().get(key);
        return v == null ? null : String.valueOf(v);
    }

    private Config.Datasource resolve(String name) throws ToolException {
        Config cfg = cm.get();
        if (cfg.loadError != null) {
            throw new ToolException(cfg.loadError,
                    "Fix the config file — changes hot-reload within a few seconds, no restart needed.");
        }
        if (name == null || name.trim().isEmpty()) {
            throw new ToolException("argument 'datasource' is required.", "Call list_datasources first.");
        }
        Config.Datasource ds = cfg.find(name.trim());
        if (ds == null) {
            throw new ToolException("unknown datasource '" + name + "'.", "Available: " + names());
        }
        if (ds.configError != null) {
            throw new ToolException("datasource '" + name + "' is misconfigured: " + ds.configError,
                    "Fix the config file — changes hot-reload within a few seconds, no restart needed.");
        }
        return ds;
    }

    private String names() {
        StringBuilder sb = new StringBuilder();
        for (Config.Datasource ds : cm.get().datasources) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(ds.name);
        }
        return sb.length() == 0 ? "(none configured)" : sb.toString();
    }

    private McpSchema.CallToolResult ok(Object payload) {
        try {
            return McpSchema.CallToolResult.builder()
                    .addTextContent(om.writeValueAsString(payload)).build();
        } catch (Exception e) {
            return err("result serialization failed: " + e.getMessage(), null);
        }
    }

    private static McpSchema.CallToolResult err(String reason, String hint) {
        String text = hint == null ? reason : reason + "\nHint: " + hint;
        return McpSchema.CallToolResult.builder().isError(true).addTextContent(text).build();
    }

    private static final class ToolException extends Exception {
        final String hint;

        ToolException(String reason, String hint) {
            super(reason);
            this.hint = hint;
        }
    }
}