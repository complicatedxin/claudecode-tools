package com.zincyanide.dbaccess.db;

import com.zincyanide.dbaccess.config.Config;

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
 * MySQL/MariaDB dialect. Introspection via information_schema (bind parameters only —
 * identifiers from the agent never reach SQL text).
 */
public final class MySqlDialect implements Dialect {

    private static final Set<String> SYSTEM_SCHEMAS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("mysql", "information_schema", "performance_schema", "sys")));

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
    public Set<String> systemSchemas() {
        return SYSTEM_SCHEMAS;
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