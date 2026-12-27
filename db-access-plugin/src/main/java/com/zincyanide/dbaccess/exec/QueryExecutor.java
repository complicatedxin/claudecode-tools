package com.zincyanide.dbaccess.exec;

import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.db.DataSourceManager;
import com.zincyanide.dbaccess.db.Dialect;
import com.zincyanide.dbaccess.db.Dialects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Executes guard-approved SQL with resource protection:
 * query timeout, driver-level maxRows cap, result-level truncation and cell truncation.
 * Each call is autocommit; no cross-call transactions (MVP).
 */
public final class QueryExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(QueryExecutor.class);

    private final DataSourceManager dsm;

    public QueryExecutor(DataSourceManager dsm) {
        this.dsm = dsm;
    }

    /** A batch statement failed at runtime; the whole transaction was rolled back. */
    public static final class BatchExecutionException extends SQLException {
        /** Zero-based index of the failing statement within the batch. */
        public final int failedIndex;

        public BatchExecutionException(int failedIndex, SQLException cause) {
            super(cause.getMessage(), cause.getSQLState(), cause.getErrorCode(), cause);
            this.failedIndex = failedIndex;
        }
    }

    /**
     * Executes guard-approved statements atomically in ONE transaction on a single
     * connection: all succeed → commit; any failure → rollback everything.
     */
    public BatchResult executeBatch(Config.Datasource ds, List<String> statements) throws SQLException {
        long t0 = System.currentTimeMillis();
        BatchResult r = new BatchResult();
        r.results = new ArrayList<BatchResult.StatementResult>();
        int current = 0;
        try (Connection c = dsm.get(ds)) {
            if (connectionReadOnlySupported(ds)) {
                c.setReadOnly(false);
            }
            c.setAutoCommit(false);
            try {
                for (current = 0; current < statements.size(); current++) {
                    try (Statement st = c.createStatement()) {
                        st.setQueryTimeout(ds.effective.queryTimeoutSeconds);
                        int affected = st.executeUpdate(statements.get(current), Statement.RETURN_GENERATED_KEYS);
                        BatchResult.StatementResult sr = new BatchResult.StatementResult();
                        sr.index = current;
                        sr.affectedRows = affected;
                        try (ResultSet keys = st.getGeneratedKeys()) {
                            if (keys.next()) {
                                long id = keys.getLong(1);
                                if (!keys.wasNull()) {
                                    sr.insertId = Long.valueOf(id);
                                }
                            }
                        } catch (SQLException ignore) {
                            // not every statement produces generated keys
                        }
                        r.results.add(sr);
                        r.totalAffectedRows += affected;
                    }
                }
                c.commit();
            } catch (SQLException e) {
                try {
                    c.rollback();
                } catch (SQLException re) {
                    LOG.error("batch rollback failed after statement #{} error: {}", current + 1, re.getMessage());
                }
                throw new BatchExecutionException(current, e);
            } finally {
                try {
                    c.setAutoCommit(true);
                } catch (SQLException ignore) {
                    // connection returns to pool; Hikari resets state on return
                }
            }
        }
        r.elapsedMs = System.currentTimeMillis() - t0;
        return r;
    }

    /**
     * @param appliedLimit effective literal SQL LIMIT after guard rewrite (null when unknown)
     * @param clamped      an explicit LIMIT was clamped to maxQueryRows
     * @param autoLimit    LIMIT was auto-appended because the SQL had none
     */
    public QueryResult query(Config.Datasource ds, String sql,
                             Integer appliedLimit, boolean clamped, boolean autoLimit) throws SQLException {
        long t0 = System.currentTimeMillis();
        int max = ds.effective.maxQueryRows;
        QueryResult r = new QueryResult();
        try (Connection c = dsm.get(ds)) {
            if (connectionReadOnlySupported(ds)) {
                c.setReadOnly(true);
            }
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(ds.effective.queryTimeoutSeconds);
                st.setMaxRows(max + 1); // one extra row to detect truncation
                try (ResultSet rs = st.executeQuery(sql)) {
                    ResultSetMetaData md = rs.getMetaData();
                    int n = md.getColumnCount();
                    r.columns = new ArrayList<Map<String, String>>();
                    for (int i = 1; i <= n; i++) {
                        Map<String, String> col = new LinkedHashMap<String, String>();
                        col.put("name", md.getColumnLabel(i));
                        col.put("type", md.getColumnTypeName(i));
                        r.columns.add(col);
                    }
                    r.rows = new ArrayList<List<Object>>();
                    while (rs.next() && r.rows.size() <= max) {
                        List<Object> row = new ArrayList<Object>(n);
                        for (int i = 1; i <= n; i++) {
                            row.add(cell(rs.getObject(i), ds.effective.maxCellContentLength));
                        }
                        r.rows.add(row);
                    }
                    boolean probeTruncated = r.rows.size() > max;
                    if (probeTruncated) {
                        r.rows.remove(max);
                    }
                    r.rowCount = r.rows.size();
                    // "truncated" = more rows may exist than returned:
                    //  - the +1 probe saw an extra row (statements without a literal LIMIT), or
                    //  - an explicit LIMIT was clamped to the hard cap, or
                    //  - the hard cap was reached, or
                    //  - the auto-appended default LIMIT was fully consumed.
                    // An explicit LIMIT below the cap that returned exactly its rows is NOT
                    // truncated: the caller got what it asked for.
                    r.truncated = probeTruncated || clamped
                            || (appliedLimit != null && r.rowCount >= max)
                            || (autoLimit && appliedLimit != null && r.rowCount >= appliedLimit.intValue());
                    if (clamped) {
                        r.note = "Explicit LIMIT clamped to maxQueryRows=" + max
                                + "; page with LIMIT/OFFSET to see more.";
                    } else if (autoLimit && r.truncated) {
                        r.note = "Auto LIMIT " + appliedLimit + " applied (SQL had no explicit LIMIT); "
                                + "more rows may exist — page with explicit LIMIT/OFFSET.";
                    } else if (r.truncated) {
                        r.note = "Result capped at maxQueryRows=" + max
                                + "; narrow the query or page with LIMIT/OFFSET.";
                    }
                }
            }
        }
        r.elapsedMs = System.currentTimeMillis() - t0;
        return r;
    }

    public ExecResult execute(Config.Datasource ds, String sql) throws SQLException {
        long t0 = System.currentTimeMillis();
        ExecResult r = new ExecResult();
        try (Connection c = dsm.get(ds)) {
            if (connectionReadOnlySupported(ds)) {
                c.setReadOnly(false);
            }
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(ds.effective.queryTimeoutSeconds);
                r.affectedRows = st.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS);
                try (ResultSet keys = st.getGeneratedKeys()) {
                    if (keys.next()) {
                        long id = keys.getLong(1);
                        if (!keys.wasNull()) {
                            r.insertId = Long.valueOf(id);
                        }
                    }
                } catch (SQLException ignore) {
                    // not every statement produces generated keys
                }
            }
        }
        r.elapsedMs = System.currentTimeMillis() - t0;
        return r;
    }

    private static boolean connectionReadOnlySupported(Config.Datasource ds) {
        Dialect d = Dialects.forType(ds.type);
        return d == null || d.supportsConnectionReadOnly();
    }

    private static Object cell(Object v, int maxLen) {
        if (v == null) {
            return null;
        }
        if (v instanceof byte[]) {
            return "<binary " + ((byte[]) v).length + " bytes>";
        }
        if (v instanceof String) {
            return truncate((String) v, maxLen);
        }
        if (v instanceof Number || v instanceof Boolean) {
            return v;
        }
        // dates, timestamps, and anything else: readable string form
        return truncate(String.valueOf(v), maxLen);
    }

    private static String truncate(String s, int max) {
        if (s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "...[truncated, total " + s.length() + " chars]";
    }
}