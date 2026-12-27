package com.zincyanide.dbaccess.db;

import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.guard.LimitOutcome;
import net.sf.jsqlparser.statement.DescribeStatement;
import net.sf.jsqlparser.statement.ExplainStatement;
import net.sf.jsqlparser.statement.ShowColumnsStatement;
import net.sf.jsqlparser.statement.ShowStatement;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.UnsupportedStatement;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.TableStatement;
import net.sf.jsqlparser.statement.show.ShowIndexStatement;
import net.sf.jsqlparser.statement.show.ShowTablesStatement;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * MySQL/MariaDB dialect. Introspection via information_schema (bind parameters only —
 * identifiers from the agent never reach SQL text).
 */
public final class MySqlDialect implements Dialect {

    private static final Set<String> SYSTEM_SCHEMAS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("mysql", "information_schema", "performance_schema", "sys")));

    /** Every MySQL statement starting with the SHOW keyword is purely informational. */
    private static final Pattern SHOW_PREFIX = Pattern.compile("^SHOW\\b", Pattern.CASE_INSENSITIVE);

    @Override
    public String type() {
        return "mysql";
    }

    @Override
    public String jdbcUrl(Config.Datasource ds) {
        StringBuilder url = new StringBuilder("jdbc:mysql://")
                .append(ds.host).append(':').append(ds.port).append('/').append(ds.database);
        Map<String, String> p = new LinkedHashMap<String, String>(ds.params);
        // Forced safety parameters — applied last so user params cannot override them.
        p.put("allowMultiQueries", "false");          // no stacked statements at protocol level
        p.put("allowLoadLocalInfile", "false");       // no LOAD DATA LOCAL (client file reads)
        p.put("allowUrlInLocalInfile", "false");
        p.put("autoDeserialize", "false");            // no Java deserialization of BLOBs
        p.put("connectTimeout", "10000");
        // socket timeout slightly above the statement query timeout (driver default 0 = infinite!)
        p.put("socketTimeout", String.valueOf((ds.effective.queryTimeoutSeconds + 10) * 1000L));
        url.append('?');
        boolean first = true;
        for (Map.Entry<String, String> e : p.entrySet()) {
            if (!first) {
                url.append('&');
            }
            first = false;
            url.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        return url.toString();
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e); // UTF-8 always supported
        }
    }

    @Override
    public String validationQuery() {
        return "SELECT 1";
    }

    @Override
    public boolean isSystemSchema(String schema) {
        return schema != null && SYSTEM_SCHEMAS.contains(schema);
    }

    @Override
    public LimitOutcome applyLimit(Select sel, int defaultQueryLimit, int maxQueryRows) {
        return LimitSupport.applyMySqlStyle(sel, defaultQueryLimit, maxQueryRows);
    }

    @Override
    public boolean isReadOnlyMeta(Statement st) {
        if (st instanceof ShowStatement
                || st instanceof ShowTablesStatement
                || st instanceof ShowColumnsStatement
                || st instanceof ShowIndexStatement
                || st instanceof DescribeStatement
                || st instanceof ExplainStatement
                || st instanceof TableStatement) {
            return true;
        }
        // JSqlParser leaves some SHOW variants (SHOW CREATE TABLE/VIEW, SHOW VARIABLES, ...)
        // as UnsupportedStatement. SHOW is always read-only in MySQL; stacking was already
        // rejected, so a statement whose own text starts with the SHOW keyword is safe.
        return st instanceof UnsupportedStatement && SHOW_PREFIX.matcher(st.toString().trim()).find();
    }

    @Override
    public List<Map<String, Object>> listTables(Connection c, String schema) throws SQLException {
        String sql = "SELECT TABLE_NAME, TABLE_TYPE, TABLE_COMMENT "
                + "FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME";
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> t = new LinkedHashMap<String, Object>();
                    t.put("name", rs.getString(1));
                    t.put("type", rs.getString(2));
                    t.put("comment", rs.getString(3));
                    out.add(t);
                }
            }
        }
        return out;
    }

    @Override
    public Map<String, Object> describeTable(Connection c, String schema, String table) throws SQLException {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("table", table);
        out.put("comment", tableComment(c, schema, table));
        out.put("columns", columns(c, schema, table));
        out.put("indexes", indexes(c, schema, table));
        out.put("foreignKeys", foreignKeys(c, schema, table));
        return out;
    }

    private String tableComment(Connection c, String schema, String table) throws SQLException {
        String sql = "SELECT TABLE_COMMENT FROM information_schema.TABLES "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private List<Map<String, Object>> columns(Connection c, String schema, String table) throws SQLException {
        String sql = "SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, COLUMN_KEY, EXTRA, COLUMN_COMMENT "
                + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? "
                + "ORDER BY ORDINAL_POSITION";
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> col = new LinkedHashMap<String, Object>();
                    col.put("name", rs.getString(1));
                    col.put("type", rs.getString(2));
                    col.put("nullable", "YES".equalsIgnoreCase(rs.getString(3)));
                    col.put("default", rs.getString(4));
                    col.put("key", rs.getString(5));
                    col.put("extra", rs.getString(6));
                    col.put("comment", rs.getString(7));
                    out.add(col);
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> indexes(Connection c, String schema, String table) throws SQLException {
        String sql = "SELECT INDEX_NAME, NON_UNIQUE, SEQ_IN_INDEX, COLUMN_NAME "
                + "FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? "
                + "ORDER BY INDEX_NAME, SEQ_IN_INDEX";
        Map<String, Map<String, Object>> byName = new LinkedHashMap<String, Map<String, Object>>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    Map<String, Object> idx = byName.get(name);
                    if (idx == null) {
                        idx = new LinkedHashMap<String, Object>();
                        idx.put("name", name);
                        idx.put("unique", rs.getInt(2) == 0);
                        idx.put("columns", new ArrayList<String>());
                        byName.put(name, idx);
                    }
                    ((List<String>) idx.get("columns")).add(rs.getString(4));
                }
            }
        }
        return new ArrayList<Map<String, Object>>(byName.values());
    }

    private List<Map<String, Object>> foreignKeys(Connection c, String schema, String table) throws SQLException {
        String sql = "SELECT CONSTRAINT_NAME, COLUMN_NAME, REFERENCED_TABLE_NAME, REFERENCED_COLUMN_NAME "
                + "FROM information_schema.KEY_COLUMN_USAGE "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND REFERENCED_TABLE_NAME IS NOT NULL "
                + "ORDER BY CONSTRAINT_NAME, ORDINAL_POSITION";
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> fk = new LinkedHashMap<String, Object>();
                    fk.put("name", rs.getString(1));
                    fk.put("column", rs.getString(2));
                    fk.put("refTable", rs.getString(3));
                    fk.put("refColumn", rs.getString(4));
                    out.add(fk);
                }
            }
        }
        return out;
    }
}