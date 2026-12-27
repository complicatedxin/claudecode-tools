package com.zincyanide.dbaccess.db;

import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.guard.LimitOutcome;
import net.sf.jsqlparser.statement.ExplainStatement;
import net.sf.jsqlparser.statement.ShowStatement;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.Select;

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

/**
 * PostgreSQL dialect (also serves PG-wire family: Greenplum, CockroachDB,
 * YugabyteDB, openGauss/GaussDB, KingbaseES, Redshift — best effort).
 *
 * <p>Introspection: information_schema + pg_catalog for indexes/comments.
 * Pagination: standard LIMIT (shared MySQL-style rewrite).
 * System protection: pg_catalog, information_schema and any pg_* schema.
 * Note: PG SELECT INTO creates a table — the guard's INTO check rejects it.
 */
public final class PgDialect implements Dialect {

    private static final Set<String> SYSTEM_SCHEMAS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("pg_catalog", "information_schema")));

    @Override
    public String type() {
        return "postgresql";
    }

    @Override
    public String jdbcUrl(Config.Datasource ds) {
        StringBuilder url = new StringBuilder("jdbc:postgresql://")
                .append(ds.host).append(':').append(ds.port).append('/').append(ds.database);
        Map<String, String> p = new LinkedHashMap<String, String>(ds.params);
        // pgJDBC timeout properties are in SECONDS (driver default socketTimeout=0 = infinite).
        p.put("connectTimeout", "10");
        p.put("socketTimeout", String.valueOf(ds.effective.queryTimeoutSeconds + 10));
        p.put("loginTimeout", "10");
        // PG JDBC has no allowMultiQueries switch; the guard's single-statement rule is the control.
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
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String validationQuery() {
        return "SELECT 1";
    }

    @Override
    public boolean isSystemSchema(String schema) {
        return schema != null && (SYSTEM_SCHEMAS.contains(schema) || schema.startsWith("pg_"));
    }

    @Override
    public LimitOutcome applyLimit(Select sel, int defaultQueryLimit, int maxQueryRows) {
        return LimitSupport.applyMySqlStyle(sel, defaultQueryLimit, maxQueryRows);
    }

    @Override
    public boolean isReadOnlyMeta(Statement st) {
        // PG has SHOW (run-time params, read-only) and EXPLAIN; no DESCRIBE/TABLE statements.
        return st instanceof ExplainStatement || st instanceof ShowStatement;
    }

    @Override
    public String defaultSchema() {
        return "public";
    }

    @Override
    public List<Map<String, Object>> listTables(Connection c, String schema) throws SQLException {
        String sql = "SELECT t.table_name, t.table_type, d.description "
                + "FROM information_schema.tables t "
                + "LEFT JOIN pg_namespace n ON n.nspname = t.table_schema "
                + "LEFT JOIN pg_class cl ON cl.relname = t.table_name AND cl.relnamespace = n.oid "
                + "LEFT JOIN pg_description d ON d.objoid = cl.oid AND d.objsubid = 0 "
                + "WHERE t.table_schema = ? ORDER BY t.table_name";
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
        List<Map<String, Object>> cols = columns(c, schema, table);
        mergePkAndComments(c, schema, table, cols);
        out.put("columns", cols);
        out.put("indexes", indexes(c, schema, table));
        out.put("foreignKeys", foreignKeys(c, schema, table));
        return out;
    }

    private String tableComment(Connection c, String schema, String table) throws SQLException {
        String sql = "SELECT d.description FROM pg_class cl "
                + "JOIN pg_namespace n ON n.oid = cl.relnamespace "
                + "LEFT JOIN pg_description d ON d.objoid = cl.oid AND d.objsubid = 0 "
                + "WHERE n.nspname = ? AND cl.relname = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private List<Map<String, Object>> columns(Connection c, String schema, String table) throws SQLException {
        String sql = "SELECT column_name, data_type, is_nullable, column_default, "
                + "character_maximum_length, numeric_precision, numeric_scale "
                + "FROM information_schema.columns WHERE table_schema = ? AND table_name = ? "
                + "ORDER BY ordinal_position";
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> col = new LinkedHashMap<String, Object>();
                    col.put("name", rs.getString(1));
                    String type = rs.getString(2);
                    long len = rs.getLong(5);
                    if (!rs.wasNull() && len > 0) {
                        type = type + "(" + len + ")";
                    }
                    col.put("type", type);
                    col.put("nullable", "YES".equalsIgnoreCase(rs.getString(3)));
                    col.put("default", rs.getString(4));
                    col.put("key", "");
                    col.put("extra", "");
                    col.put("comment", null);
                    out.add(col);
                }
            }
        }
        return out;
    }

    private void mergePkAndComments(Connection c, String schema, String table,
                                    List<Map<String, Object>> cols) throws SQLException {
        Set<String> pk = new HashSet<String>();
        String pkSql = "SELECT kcu.column_name FROM information_schema.table_constraints tc "
                + "JOIN information_schema.key_column_usage kcu "
                + "ON tc.constraint_name = kcu.constraint_name AND tc.table_schema = kcu.table_schema "
                + "WHERE tc.constraint_type = 'PRIMARY KEY' AND tc.table_schema = ? AND tc.table_name = ?";
        try (PreparedStatement ps = c.prepareStatement(pkSql)) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    pk.add(rs.getString(1));
                }
            }
        }
        Map<String, String> comments = new LinkedHashMap<String, String>();
        String cSql = "SELECT a.attname, d.description FROM pg_attribute a "
                + "JOIN pg_class cl ON a.attrelid = cl.oid "
                + "JOIN pg_namespace n ON cl.relnamespace = n.oid "
                + "JOIN pg_description d ON d.objoid = cl.oid AND d.objsubid = a.attnum "
                + "WHERE n.nspname = ? AND cl.relname = ? AND a.attnum > 0";
        try (PreparedStatement ps = c.prepareStatement(cSql)) {
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    comments.put(rs.getString(1), rs.getString(2));
                }
            }
        }
        for (Map<String, Object> col : cols) {
            String name = (String) col.get("name");
            if (pk.contains(name)) {
                col.put("key", "PRI");
            }
            if (comments.containsKey(name)) {
                col.put("comment", comments.get(name));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> indexes(Connection c, String schema, String table) throws SQLException {
        String sql = "SELECT i.relname AS index_name, ix.indisunique, a.attname, k.ord "
                + "FROM pg_index ix "
                + "JOIN pg_class t ON t.oid = ix.indrelid "
                + "JOIN pg_class i ON i.oid = ix.indexrelid "
                + "JOIN pg_namespace n ON n.oid = t.relnamespace "
                + "JOIN LATERAL unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord) ON true "
                + "LEFT JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum "
                + "WHERE n.nspname = ? AND t.relname = ? "
                + "ORDER BY i.relname, k.ord";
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
                        idx.put("unique", rs.getBoolean(2));
                        idx.put("columns", new ArrayList<String>());
                        byName.put(name, idx);
                    }
                    String col = rs.getString(3);
                    ((List<String>) idx.get("columns")).add(col != null ? col : "<expression>");
                }
            }
        }
        return new ArrayList<Map<String, Object>>(byName.values());
    }

    private List<Map<String, Object>> foreignKeys(Connection c, String schema, String table) throws SQLException {
        String sql = "SELECT tc.constraint_name, kcu.column_name, ccu.table_name, ccu.column_name "
                + "FROM information_schema.table_constraints tc "
                + "JOIN information_schema.key_column_usage kcu "
                + "ON tc.constraint_name = kcu.constraint_name AND tc.table_schema = kcu.table_schema "
                + "JOIN information_schema.constraint_column_usage ccu "
                + "ON tc.constraint_name = ccu.constraint_name AND tc.table_schema = ccu.table_schema "
                + "WHERE tc.constraint_type = 'FOREIGN KEY' AND tc.table_schema = ? AND tc.table_name = ? "
                + "ORDER BY tc.constraint_name, kcu.ordinal_position";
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