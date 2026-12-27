package com.zincyanide.dbaccess.db;

import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.guard.LimitOutcome;
import net.sf.jsqlparser.statement.ExplainStatement;
import net.sf.jsqlparser.statement.select.Select;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * SQLite dialect (embedded file database, zero infrastructure).
 *
 * <p>Introspection: sqlite_master (bind parameters) + PRAGMA table_info /
 * index_list / index_info / foreign_key_list. PRAGMA cannot bind the table
 * name, so identifiers pass a strict whitelist AND an existence pre-check.
 *
 * <p>Protection: sqlite_* internal tables are write-forbidden; PRAGMA
 * statements fail closed at the parser (some PRAGMAs write). Single-writer
 * file lock → pool size 1. INSERT OR REPLACE parses as Upsert → guard rejects.
 */
public final class SqliteDialect implements Dialect {

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("[A-Za-z0-9_]+");
    /** EXPLAIN / EXPLAIN QUERY PLAN never execute the statement in SQLite. */
    private static final Pattern EXPLAIN_PREFIX = Pattern.compile("^EXPLAIN\\b", Pattern.CASE_INSENSITIVE);

    @Override
    public String type() {
        return "sqlite";
    }

    @Override
    public String jdbcUrl(Config.Datasource ds) {
        StringBuilder url = new StringBuilder("jdbc:sqlite:").append(ds.file);
        Map<String, String> p = new LinkedHashMap<String, String>(ds.params);
        p.put("busy_timeout", "5000"); // wait briefly instead of instant SQLITE_BUSY
        url.append('?');
        boolean first = true;
        for (Map.Entry<String, String> e : p.entrySet()) {
            if (!first) {
                url.append('&');
            }
            first = false;
            url.append(e.getKey()).append('=').append(e.getValue());
        }
        return url.toString();
    }

    @Override
    public String validationQuery() {
        return "SELECT 1";
    }

    @Override
    public boolean isSystemSchema(String schema) {
        return false; // SQLite has no schemas
    }

    @Override
    public boolean isSystemTable(String schema, String table) {
        return table != null && table.startsWith("sqlite_");
    }

    @Override
    public LimitOutcome applyLimit(Select sel, int defaultQueryLimit, int maxQueryRows) {
        return LimitSupport.applyMySqlStyle(sel, defaultQueryLimit, maxQueryRows);
    }

    @Override
    public boolean isReadOnlyMeta(net.sf.jsqlparser.statement.Statement st) {
        return st instanceof ExplainStatement; // plain EXPLAIN; PRAGMA fails closed
    }

    @Override
    public Pattern rawReadOnlyPrefix() {
        // EXPLAIN QUERY PLAN is unparseable by JSqlParser but provably read-only.
        return EXPLAIN_PREFIX;
    }

    @Override
    public int maxPoolSize() {
        return 1; // single-writer file lock
    }

    @Override
    public boolean supportsConnectionReadOnly() {
        return false; // sqlite-jdbc: cannot change read-only flag after connect
    }

    @Override
    public List<Map<String, Object>> listTables(Connection c, String schema) throws SQLException {
        String sql = "SELECT name, type FROM sqlite_master "
                + "WHERE type IN ('table', 'view') AND name NOT LIKE 'sqlite_%' ORDER BY name";
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> t = new LinkedHashMap<String, Object>();
                t.put("name", rs.getString(1));
                t.put("type", rs.getString(2));
                t.put("comment", null); // SQLite has no comments
                out.add(t);
            }
        }
        return out;
    }

    @Override
    public Map<String, Object> describeTable(Connection c, String schema, String table) throws SQLException {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("table", table);
        out.put("comment", null);
        out.put("columns", new ArrayList<Map<String, Object>>());
        out.put("indexes", new ArrayList<Map<String, Object>>());
        out.put("foreignKeys", new ArrayList<Map<String, Object>>());

        if (!tableExists(c, table)) {
            return out; // empty columns → Tools reports "not found"
        }
        String safe = safeIdentifier(table);
        out.put("columns", columns(c, safe));
        out.put("indexes", indexes(c, safe));
        out.put("foreignKeys", foreignKeys(c, safe));
        return out;
    }

    private static boolean tableExists(Connection c, String table) throws SQLException {
        String sql = "SELECT 1 FROM sqlite_master WHERE name = ? AND type IN ('table', 'view')";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** PRAGMA arguments cannot be bound — strict whitelist after the existence check. */
    private static String safeIdentifier(String name) throws SQLException {
        if (name == null || !SAFE_IDENTIFIER.matcher(name).matches()) {
            throw new SQLException("table name '" + name + "' is not supported for SQLite introspection "
                    + "(only letters, digits and underscore)");
        }
        return name;
    }

    private List<Map<String, Object>> columns(Connection c, String safeTable) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(\"" + safeTable + "\")")) {
            while (rs.next()) {
                Map<String, Object> col = new LinkedHashMap<String, Object>();
                col.put("name", rs.getString("name"));
                col.put("type", rs.getString("type"));
                col.put("nullable", rs.getInt("notnull") == 0);
                col.put("default", rs.getString("dflt_value"));
                col.put("key", rs.getInt("pk") > 0 ? "PRI" : "");
                col.put("extra", "");
                col.put("comment", null);
                out.add(col);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> indexes(Connection c, String safeTable) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        List<String[]> names = new ArrayList<String[]>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA index_list(\"" + safeTable + "\")")) {
            while (rs.next()) {
                names.add(new String[]{rs.getString("name"), rs.getInt("unique") == 1 ? "true" : "false"});
            }
        }
        for (String[] n : names) {
            String idxName = n[0];
            if (!SAFE_IDENTIFIER.matcher(idxName).matches()) {
                continue; // auto-indexes like sqlite_autoindex_* are internal
            }
            Map<String, Object> idx = new LinkedHashMap<String, Object>();
            idx.put("name", idxName);
            idx.put("unique", Boolean.valueOf(n[1]));
            List<String> cols = new ArrayList<String>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("PRAGMA index_info(\"" + idxName + "\")")) {
                while (rs.next()) {
                    String col = rs.getString("name");
                    cols.add(col != null ? col : "<expression>");
                }
            }
            idx.put("columns", cols);
            out.add(idx);
        }
        return out;
    }

    private List<Map<String, Object>> foreignKeys(Connection c, String safeTable) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA foreign_key_list(\"" + safeTable + "\")")) {
            while (rs.next()) {
                Map<String, Object> fk = new LinkedHashMap<String, Object>();
                fk.put("name", "fk_" + rs.getInt("id"));
                fk.put("column", rs.getString("from"));
                fk.put("refTable", rs.getString("table"));
                fk.put("refColumn", rs.getString("to"));
                out.add(fk);
            }
        }
        return out;
    }
}