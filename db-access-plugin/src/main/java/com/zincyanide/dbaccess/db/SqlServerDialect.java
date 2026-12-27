package com.zincyanide.dbaccess.db;

import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.guard.LimitOutcome;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.Fetch;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.Offset;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.Top;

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
 * SQL Server dialect (T-SQL, also serves Azure SQL).
 *
 * <p>Pagination is NOT MySQL LIMIT: auto-cap uses TOP n (no ORDER BY) or
 * OFFSET/FETCH (with ORDER BY); a MySQL-style LIMIT written by the agent is
 * converted the same way. OFFSET/FETCH without ORDER BY is refused with guidance.
 *
 * <p>System protection: sys / INFORMATION_SCHEMA schemas; locking table hints
 * (UPDLOCK/HOLDLOCK/...) rejected on reads. SELECT INTO (creates a table in
 * T-SQL) is rejected by the guard's global INTO check.
 */
public final class SqlServerDialect implements Dialect {

    private static final Set<String> SYSTEM_SCHEMAS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("sys", "information_schema")));

    private static final Pattern LOCK_HINTS = Pattern.compile(
            "\\bWITH\\s*\\(\\s*(UPDLOCK|HOLDLOCK|XLOCK|TABLOCK|TABLOCKX)\\b",
            Pattern.CASE_INSENSITIVE);

    @Override
    public String type() {
        return "sqlserver";
    }

    @Override
    public String jdbcUrl(Config.Datasource ds) {
        StringBuilder url = new StringBuilder("jdbc:sqlserver://")
                .append(ds.host).append(':').append(ds.port)
                .append(";databaseName=").append(ds.database);
        Map<String, String> p = new LinkedHashMap<String, String>(ds.params);
        // mssql-jdbc timeouts are in MILLISECONDS (socketTimeout default 0 = infinite).
        p.put("connectTimeout", "10000");
        p.put("socketTimeout", String.valueOf((ds.effective.queryTimeoutSeconds + 10) * 1000L));
        // encrypt/trustServerCertificate left to user params (driver defaults encrypt=true;
        // local instances typically need encrypt=false or trustServerCertificate=true).
        for (Map.Entry<String, String> e : p.entrySet()) {
            url.append(';').append(e.getKey()).append('=').append(e.getValue());
        }
        return url.toString();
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
    public Pattern extraQueryReject() {
        return LOCK_HINTS;
    }

    @Override
    public String defaultSchema() {
        return "dbo";
    }

    @Override
    public boolean isReadOnlyMeta(Statement st) {
        return false; // T-SQL has no SHOW/DESCRIBE; SELECT only
    }

    // ------------------------------------------------------------- pagination

    @Override
    public LimitOutcome applyLimit(Select sel, int defaultQueryLimit, int maxQueryRows) {
        LimitOutcome o = new LimitOutcome();
        if (!(sel instanceof PlainSelect)) {
            o.rejectReason = "SQL Server: automatic pagination rewrite supports simple SELECT only. "
                    + "For UNION/complex queries write explicit TOP n or ORDER BY ... OFFSET ... FETCH.";
            return o;
        }
        PlainSelect ps = (PlainSelect) sel;
        boolean hasOrder = ps.getOrderByElements() != null && !ps.getOrderByElements().isEmpty();

        Limit limit = ps.getLimit();
        if (limit != null) {
            // Agent wrote MySQL-style LIMIT against T-SQL: convert it.
            Expression rc = limit.getRowCount();
            if (!(rc instanceof LongValue)) {
                o.rejectReason = "SQL Server does not support LIMIT. Use TOP n or OFFSET/FETCH "
                        + "with a literal row count.";
                return o;
            }
            long v = ((LongValue) rc).getValue();
            // Offset may live in Limit (comma form "LIMIT 10, 5") OR in PlainSelect
            // ("LIMIT 5 OFFSET 10" parses OFFSET into the select, not the limit).
            Expression off = limit.getOffset();
            Offset psOff = ps.getOffset();
            long offsetVal = 0;
            boolean hasOffset = false;
            if (off != null) {
                if (!(off instanceof LongValue)) {
                    o.rejectReason = "SQL Server OFFSET requires a literal row count.";
                    return o;
                }
                offsetVal = ((LongValue) off).getValue();
                hasOffset = true;
            }
            if (psOff != null) {
                if (!(psOff.getOffset() instanceof LongValue)) {
                    o.rejectReason = "SQL Server OFFSET requires a literal row count.";
                    return o;
                }
                offsetVal = ((LongValue) psOff.getOffset()).getValue();
                hasOffset = true;
            }
            ps.setLimit(null);
            long n = Math.min(v, maxQueryRows);
            if (v > maxQueryRows) {
                o.clamped = true;
            }
            if (hasOffset) {
                if (!hasOrder) {
                    o.rejectReason = "SQL Server requires ORDER BY for OFFSET/FETCH pagination. "
                            + "Add ORDER BY, or use TOP n without offset.";
                    return o;
                }
                setOffsetFetch(ps, offsetVal, n);
            } else if (hasOrder) {
                setOffsetFetch(ps, 0, n);
            } else {
                setTop(ps, n);
            }
            o.changed = true;
            o.appliedLimit = Integer.valueOf((int) Math.min(n, Integer.MAX_VALUE));
            return o;
        }

        Fetch fetch = ps.getFetch();
        if (fetch != null) {
            if (!hasOrder) {
                o.rejectReason = "SQL Server requires ORDER BY for OFFSET/FETCH pagination.";
                return o;
            }
            long v = fetch.getRowCount();
            if (v > maxQueryRows) {
                fetch.setRowCount(maxQueryRows);
                o.changed = true;
                o.clamped = true;
                o.appliedLimit = Integer.valueOf(maxQueryRows);
            } else {
                o.appliedLimit = Integer.valueOf((int) Math.min(v, Integer.MAX_VALUE));
            }
            return o;
        }

        Top top = ps.getTop();
        if (top != null) {
            Expression te = top.getExpression();
            if (te instanceof LongValue) {
                long v = ((LongValue) te).getValue();
                if (v > maxQueryRows) {
                    top.setExpression(new LongValue(maxQueryRows));
                    o.changed = true;
                    o.clamped = true;
                    o.appliedLimit = Integer.valueOf(maxQueryRows);
                } else {
                    o.appliedLimit = Integer.valueOf((int) Math.min(v, Integer.MAX_VALUE));
                }
            }
            return o;
        }

        // No pagination at all → auto-add the default cap.
        Offset existingOff = ps.getOffset();
        if (hasOrder) {
            long offVal = 0;
            if (existingOff != null && existingOff.getOffset() instanceof LongValue) {
                offVal = ((LongValue) existingOff.getOffset()).getValue();
            }
            setOffsetFetch(ps, offVal, defaultQueryLimit);
        } else if (existingOff != null) {
            o.rejectReason = "SQL Server requires ORDER BY for OFFSET/FETCH pagination.";
            return o;
        } else {
            setTop(ps, defaultQueryLimit);
        }
        o.changed = true;
        o.auto = true;
        o.appliedLimit = Integer.valueOf(defaultQueryLimit);
        return o;
    }

    private static void setTop(PlainSelect ps, long n) {
        Top t = new Top();
        t.setExpression(new LongValue(n));
        ps.setTop(t);
    }

    private static void setOffsetFetch(PlainSelect ps, long offset, long n) {
        Offset off = new Offset();
        off.setOffset(new LongValue(offset));
        off.setOffsetParam("ROWS");
        ps.setOffset(off);
        Fetch f = new Fetch();
        f.setRowCount(n);
        f.setFetchParam("ROWS ONLY"); // renders "FETCH NEXT n ROWS ONLY"
        ps.setFetch(f);
    }

    // ----------------------------------------------------------- introspection

    @Override
    public List<Map<String, Object>> listTables(Connection c, String schema) throws SQLException {
        String sql = "SELECT TABLE_NAME, TABLE_TYPE FROM INFORMATION_SCHEMA.TABLES "
                + "WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME";
        Map<String, String> comments = tableComments(c, schema);
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> t = new LinkedHashMap<String, Object>();
                    String name = rs.getString(1);
                    t.put("name", name);
                    t.put("type", rs.getString(2));
                    t.put("comment", comments.get(name));
                    out.add(t);
                }
            }
        }
        return out;
    }

    private Map<String, String> tableComments(Connection c, String schema) throws SQLException {
        String sql = "SELECT t.name, CAST(ep.value AS NVARCHAR(4000)) "
                + "FROM sys.tables t "
                + "JOIN sys.extended_properties ep ON ep.major_id = t.object_id "
                + "AND ep.minor_id = 0 AND ep.name = 'MS_Description' "
                + "WHERE SCHEMA_NAME(t.schema_id) = ?";
        Map<String, String> out = new LinkedHashMap<String, String>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1), rs.getString(2));
                }
            }
        }
        return out;
    }

    @Override
    public Map<String, Object> describeTable(Connection c, String schema, String table) throws SQLException {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("table", table);
        out.put("comment", tableComments(c, schema).get(table));
        List<Map<String, Object>> cols = columns(c, schema, table);
        mergePkAndComments(c, schema, table, cols);
        out.put("columns", cols);
        out.put("indexes", indexes(c, schema, table));
        out.put("foreignKeys", foreignKeys(c, schema, table));
        return out;
    }

    private List<Map<String, Object>> columns(Connection c, String schema, String table) throws SQLException {
        String sql = "SELECT COLUMN_NAME, DATA_TYPE, IS_NULLABLE, COLUMN_DEFAULT, "
                + "CHARACTER_MAXIMUM_LENGTH, NUMERIC_PRECISION, NUMERIC_SCALE "
                + "FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? "
                + "ORDER BY ORDINAL_POSITION";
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
                        type = type + "(" + (len == -1 ? "max" : String.valueOf(len)) + ")";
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
        String pkSql = "SELECT kcu.COLUMN_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS tc "
                + "JOIN INFORMATION_SCHEMA.KEY_COLUMN_USAGE kcu "
                + "ON tc.CONSTRAINT_NAME = kcu.CONSTRAINT_NAME AND tc.TABLE_SCHEMA = kcu.TABLE_SCHEMA "
                + "WHERE tc.CONSTRAINT_TYPE = 'PRIMARY KEY' AND tc.TABLE_SCHEMA = ? AND tc.TABLE_NAME = ?";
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
        String cSql = "SELECT col.name, CAST(ep.value AS NVARCHAR(4000)) "
                + "FROM sys.columns col "
                + "JOIN sys.extended_properties ep ON ep.major_id = col.object_id "
                + "AND ep.minor_id = col.column_id AND ep.name = 'MS_Description' "
                + "WHERE col.object_id = OBJECT_ID(?)";
        try (PreparedStatement ps = c.prepareStatement(cSql)) {
            ps.setString(1, schema + "." + table);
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
        String sql = "SELECT i.name, i.is_unique, col.name, ic.key_ordinal "
                + "FROM sys.indexes i "
                + "JOIN sys.index_columns ic ON i.object_id = ic.object_id AND i.index_id = ic.index_id "
                + "JOIN sys.columns col ON ic.object_id = col.object_id AND ic.column_id = col.column_id "
                + "WHERE i.object_id = OBJECT_ID(?) AND ic.is_included_column = 0 AND i.name IS NOT NULL "
                + "ORDER BY i.name, ic.key_ordinal";
        Map<String, Map<String, Object>> byName = new LinkedHashMap<String, Map<String, Object>>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, schema + "." + table);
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
                    ((List<String>) idx.get("columns")).add(rs.getString(3));
                }
            }
        }
        return new ArrayList<Map<String, Object>>(byName.values());
    }

    private List<Map<String, Object>> foreignKeys(Connection c, String schema, String table) throws SQLException {
        String sql = "SELECT fk.name, pc.name, OBJECT_NAME(fk.referenced_object_id), rc.name "
                + "FROM sys.foreign_keys fk "
                + "JOIN sys.foreign_key_columns fkc ON fk.object_id = fkc.constraint_object_id "
                + "JOIN sys.columns pc ON fkc.parent_object_id = pc.object_id AND fkc.parent_column_id = pc.column_id "
                + "JOIN sys.columns rc ON fkc.referenced_object_id = rc.object_id "
                + "AND fkc.referenced_column_id = rc.column_id "
                + "WHERE fk.parent_object_id = OBJECT_ID(?) ORDER BY fk.name, fkc.constraint_column_id";
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, schema + "." + table);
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