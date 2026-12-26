package com.zincyanide.dbaccess.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zincyanide.dbaccess.audit.AuditLog;
import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.db.DataSourceManager;
import com.zincyanide.dbaccess.db.Dialect;
import com.zincyanide.dbaccess.db.Dialects;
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

    private final Config cfg;
    private final DataSourceManager dsm;
    private final SqlGuard guard;
    private final QueryExecutor exec;
    private final AuditLog audit;
    private final McpJsonMapper mapper;
    private final ObjectMapper om = new ObjectMapper();

    public Tools(Config cfg, DataSourceManager dsm, AuditLog audit, McpJsonMapper mapper) {
        this.cfg = cfg;
        this.dsm = dsm;
        this.audit = audit;
        this.mapper = mapper;
        this.guard = new SqlGuard(Dialects.forType("mysql").systemSchemas());
        this.exec = new QueryExecutor(dsm);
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
    }

    // --------------------------------------------------------------- handlers

    private McpSchema.CallToolResult listDatasources() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("configPath", cfg.sourcePath);
        if (cfg.loadError != null) {
            out.put("configError", cfg.loadError);
        }
        List<Map<String, Object>> arr = new ArrayList<Map<String, Object>>();
        for (Config.Datasource ds : cfg.datasources) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", ds.name);
            m.put("type", ds.type);
            m.put("host", ds.host);
            m.put("port", Integer.valueOf(ds.port));
            m.put("database", ds.database);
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
            out.put("database", ds.database);
            out.put("tables", d.listTables(c, ds.database));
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
            Map<String, Object> detail = d.describeTable(c, ds.database, table.trim());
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
        GuardResult g = guard.checkQuery(sql, ds);
        if (!g.allowed) {
            audit.write("query", ds.name, sql, "rejected", g.reason);
            return err(g.reason, null);
        }
        QueryResult r = exec.query(ds, g.sql, g.appliedLimit, g.limitClamped, g.limitAuto);
        return ok(r);
    }

    private McpSchema.CallToolResult execute(String dsName, String sql) throws Exception {
        Config.Datasource ds = resolve(dsName);
        GuardResult g = guard.checkExecute(sql, ds);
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
        if (cfg.loadError != null) {
            throw new ToolException(cfg.loadError, "Fix the config file, then restart the MCP server.");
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
                    "Fix the config file, then restart the MCP server.");
        }
        return ds;
    }

    private String names() {
        StringBuilder sb = new StringBuilder();
        for (Config.Datasource ds : cfg.datasources) {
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