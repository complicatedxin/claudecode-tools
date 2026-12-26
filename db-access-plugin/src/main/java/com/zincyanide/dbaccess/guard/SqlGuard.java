package com.zincyanide.dbaccess.guard;

import com.zincyanide.dbaccess.config.Config;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.BooleanValue;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.NotEqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.DescribeStatement;
import net.sf.jsqlparser.statement.ExplainStatement;
import net.sf.jsqlparser.statement.ShowColumnsStatement;
import net.sf.jsqlparser.statement.ShowStatement;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.UnsupportedStatement;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.TableStatement;
import net.sf.jsqlparser.statement.show.ShowIndexStatement;
import net.sf.jsqlparser.statement.show.ShowTablesStatement;
import net.sf.jsqlparser.statement.update.Update;
import net.sf.jsqlparser.statement.upsert.Upsert;
import net.sf.jsqlparser.util.TablesNamesFinder;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The safety core. All SQL assembled by the agent is treated as untrusted.
 *
 * <p>Fail-closed: anything that cannot be parsed or classified is rejected.
 *
 * <p>query path: read switch → single statement → read-only whitelist
 * (SELECT/SHOW/EXPLAIN/DESCRIBE/TABLE) → no INTO / locking reads → LIMIT append/clamp.
 *
 * <p>execute path: write switch → single statement → INSERT/UPDATE/DELETE only →
 * UPDATE/DELETE need a non-tautological WHERE → every touched table checked against
 * system schemas and the per-datasource write blacklist.
 */
public final class SqlGuard {

    private static final Pattern LOCKING_READ = Pattern.compile(
            "\\bFOR\\s+(UPDATE|SHARE)\\b|\\bLOCK\\s+IN\\s+SHARE\\s+MODE\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern INTO_FILE = Pattern.compile(
            "\\bINTO\\s+(OUTFILE|DUMPFILE)\\b", Pattern.CASE_INSENSITIVE);
    /** Every MySQL statement starting with the SHOW keyword is purely informational. */
    private static final Pattern SHOW_PREFIX = Pattern.compile("^SHOW\\b", Pattern.CASE_INSENSITIVE);

    private static final String DDL_HINT =
            "DDL / stored-procedure / privilege operations (CREATE, ALTER, DROP, TRUNCATE, GRANT, CALL, ...) "
                    + "are not supported by this tool — ask the user to run them manually.";

    private final Set<String> systemSchemas;

    public SqlGuard(Set<String> systemSchemas) {
        this.systemSchemas = systemSchemas;
    }

    // ------------------------------------------------------------------ query

    public GuardResult checkQuery(String sql, Config.Datasource ds) {
        if (!ds.read) {
            return GuardResult.reject("datasource '" + ds.name + "' has data reads disabled (read=false). "
                    + "Schema tools (list_tables/describe_table) are still available.");
        }
        Parsed p = parseSingle(sql);
        if (p.error != null) {
            return GuardResult.reject(p.error);
        }
        Statement st = p.stmt;

        if (st instanceof Select) {
            Select sel = (Select) st;
            if (containsInto(sel) || INTO_FILE.matcher(sql).find()) {
                return GuardResult.reject("SELECT ... INTO (OUTFILE/DUMPFILE/variables) is not allowed.");
            }
            if (LOCKING_READ.matcher(sql).find()) {
                return GuardResult.reject("locking reads (FOR UPDATE / FOR SHARE / LOCK IN SHARE MODE) "
                        + "are not allowed via the query tool.");
            }
            LimitInfo li = applyLimit(sel, ds.effective);
            return GuardResult.allowLimited(li.changed ? st.toString() : sql,
                    li.appliedLimit, li.clamped, li.auto);
        }
        if (isReadOnlyMeta(st)) {
            return GuardResult.allow(sql);
        }
        // JSqlParser leaves some SHOW variants (SHOW CREATE TABLE/VIEW, SHOW VARIABLES, ...)
        // as UnsupportedStatement. SHOW is always read-only in MySQL; stacking was already
        // rejected, so a statement whose own text starts with the SHOW keyword is safe.
        if (st instanceof UnsupportedStatement && SHOW_PREFIX.matcher(st.toString().trim()).find()) {
            return GuardResult.allow(sql);
        }
        return GuardResult.reject("query only accepts read-only statements "
                + "(SELECT / SHOW / EXPLAIN / DESCRIBE). " + hintFor(st));
    }

    private static boolean isReadOnlyMeta(Statement st) {
        return st instanceof ShowStatement
                || st instanceof ShowTablesStatement
                || st instanceof ShowColumnsStatement
                || st instanceof ShowIndexStatement
                || st instanceof DescribeStatement
                || st instanceof ExplainStatement
                || st instanceof TableStatement;
    }

    private static final class LimitInfo {
        boolean changed;
        boolean clamped;
        boolean auto;
        Integer appliedLimit;
    }

    /**
     * Appends LIMIT defaultQueryLimit when absent; clamps an explicit literal LIMIT
     * to maxQueryRows. Non-literal row counts are left alone (the executor's
     * setMaxRows caps them anyway).
     */
    private static LimitInfo applyLimit(Select sel, Config.EffectiveSettings eff) {
        LimitInfo info = new LimitInfo();
        Limit limit = sel.getLimit();
        if (limit == null) {
            Limit l = new Limit();
            l.setRowCount(new LongValue(eff.defaultQueryLimit));
            sel.setLimit(l);
            info.changed = true;
            info.auto = true;
            info.appliedLimit = Integer.valueOf(eff.defaultQueryLimit);
            return info;
        }
        if (limit.isLimitAll()) {
            limit.setLimitAll(false);
            limit.setRowCount(new LongValue(eff.defaultQueryLimit));
            info.changed = true;
            info.auto = true;
            info.appliedLimit = Integer.valueOf(eff.defaultQueryLimit);
            return info;
        }
        Expression rc = limit.getRowCount();
        if (rc instanceof LongValue) {
            long v = ((LongValue) rc).getValue();
            if (v > eff.maxQueryRows) {
                limit.setRowCount(new LongValue(eff.maxQueryRows));
                info.changed = true;
                info.clamped = true;
                info.appliedLimit = Integer.valueOf(eff.maxQueryRows);
            } else {
                info.appliedLimit = Integer.valueOf((int) Math.min(v, Integer.MAX_VALUE));
            }
        }
        return info;
    }

    private static boolean containsInto(Select s) {
        if (s instanceof PlainSelect) {
            PlainSelect ps = (PlainSelect) s;
            return (ps.getIntoTables() != null && !ps.getIntoTables().isEmpty())
                    || ps.getMySqlSelectIntoClause() != null
                    || ps.getIntoTempTable() != null;
        }
        if (s instanceof SetOperationList) {
            for (Select inner : ((SetOperationList) s).getSelects()) {
                if (containsInto(inner)) {
                    return true;
                }
            }
            return false;
        }
        if (s instanceof ParenthesedSelect) {
            return containsInto(((ParenthesedSelect) s).getSelect());
        }
        return false;
    }

    // ---------------------------------------------------------------- execute

    public GuardResult checkExecute(String sql, Config.Datasource ds) {
        if (!ds.write) {
            return GuardResult.reject("datasource '" + ds.name + "' has writes disabled (write=false).");
        }
        Parsed p = parseSingle(sql);
        if (p.error != null) {
            return GuardResult.reject(p.error);
        }
        Statement st = p.stmt;

        Set<String> tables = new LinkedHashSet<String>();
        if (st instanceof Insert) {
            Insert ins = (Insert) st;
            if (ins.getSelect() != null && !ds.read) {
                return GuardResult.reject("INSERT ... SELECT reads data, but datasource '" + ds.name
                        + "' has reads disabled (read=false).");
            }
            addTable(tables, ins.getTable());
        } else if (st instanceof Update) {
            Update up = (Update) st;
            GuardResult w = checkWhere(up.getWhere(), "UPDATE");
            if (w != null) {
                return w;
            }
            addTable(tables, up.getTable());
        } else if (st instanceof Delete) {
            Delete del = (Delete) st;
            GuardResult w = checkWhere(del.getWhere(), "DELETE");
            if (w != null) {
                return w;
            }
            addTable(tables, del.getTable());
            if (del.getUsingList() != null) {
                for (Table t : del.getUsingList()) {
                    addTable(tables, t);
                }
            }
        } else if (st instanceof Upsert) {
            // JSqlParser models MySQL REPLACE INTO as Upsert — it implies DELETE, forbidden.
            return GuardResult.reject("REPLACE is not allowed (it implies DELETE). "
                    + "Use INSERT ... ON DUPLICATE KEY UPDATE or a plain UPDATE instead.");
        } else {
            return GuardResult.reject("execute only accepts INSERT / UPDATE / DELETE. " + hintFor(st));
        }

        // All tables touched by the statement (targets, joins, subqueries).
        try {
            List<String> found = new TablesNamesFinder().getTableList(st);
            tables.addAll(found);
        } catch (Exception e) {
            return GuardResult.reject("cannot extract the tables touched by this statement — "
                    + "execution refused (fail-closed): " + e.getMessage());
        }

        GuardResult t = checkTables(tables, ds);
        if (t != null) {
            return t;
        }
        return GuardResult.allow(sql);
    }

    private static GuardResult checkWhere(Expression where, String kind) {
        if (where == null) {
            return GuardResult.reject(kind + " without WHERE is not allowed (unconditional write). "
                    + "Add a WHERE condition targeting specific rows.");
        }
        if (isConstantTrue(where)) {
            return GuardResult.reject(kind + " with a tautological WHERE (e.g. 1=1) is treated as an "
                    + "unconditional write and is not allowed.");
        }
        return null;
    }

    private GuardResult checkTables(Set<String> rawTables, Config.Datasource ds) {
        String defaultSchema = normalize(ds.database);
        for (String raw : rawTables) {
            String full = normalize(raw);
            if (full.isEmpty()) {
                continue;
            }
            int dot = full.lastIndexOf('.');
            String schema = dot > 0 ? full.substring(0, dot) : defaultSchema;
            String bare = dot > 0 ? full.substring(dot + 1) : full;
            if (systemSchemas.contains(schema)) {
                return GuardResult.reject("table '" + raw + "' belongs to system schema '" + schema
                        + "' — writes to system schemas are forbidden.");
            }
            for (String pattern : ds.writeDenyTables) {
                if (matchesDeny(pattern, bare, full)) {
                    return GuardResult.reject("table '" + bare + "' is write-protected by "
                            + "writeDenyTables pattern '" + pattern + "' on datasource '" + ds.name + "'.");
                }
            }
        }
        return null;
    }

    private static void addTable(Set<String> out, Table t) {
        if (t != null) {
            out.add(t.getFullyQualifiedName());
        }
    }

    // ------------------------------------------------------------- expression

    /**
     * Best-effort detection of provably-true constant predicates (1=1, 'a'='a', TRUE,
     * 1!=2, WHERE 1, and AND/OR combinations thereof). Anything containing column
     * references is not provably true and is left to the user's confirmation.
     */
    static boolean isConstantTrue(Expression e) {
        if (e == null) {
            return false;
        }
        if (e instanceof Parenthesis) {
            return isConstantTrue(((Parenthesis) e).getExpression());
        }
        if (e instanceof ParenthesedExpressionList) {
            // JSqlParser 5.x wraps "(expr)" as a ParenthesedExpressionList (an ArrayList).
            ParenthesedExpressionList<?> pel = (ParenthesedExpressionList<?>) e;
            return pel.size() == 1 && isConstantTrue(pel.get(0));
        }
        if (e instanceof BooleanValue) {
            return ((BooleanValue) e).getValue();
        }
        if (e instanceof LongValue) {
            return ((LongValue) e).getValue() != 0;
        }
        if (e instanceof AndExpression) {
            AndExpression a = (AndExpression) e;
            return isConstantTrue(a.getLeftExpression()) && isConstantTrue(a.getRightExpression());
        }
        if (e instanceof OrExpression) {
            OrExpression o = (OrExpression) e;
            return isConstantTrue(o.getLeftExpression()) || isConstantTrue(o.getRightExpression());
        }
        if (e instanceof EqualsTo) {
            EqualsTo eq = (EqualsTo) e;
            return isLiteral(eq.getLeftExpression()) && isLiteral(eq.getRightExpression())
                    && literalEquals(eq.getLeftExpression(), eq.getRightExpression());
        }
        if (e instanceof NotEqualsTo) {
            NotEqualsTo ne = (NotEqualsTo) e;
            return isLiteral(ne.getLeftExpression()) && isLiteral(ne.getRightExpression())
                    && !literalEquals(ne.getLeftExpression(), ne.getRightExpression());
        }
        return false;
    }

    private static boolean isLiteral(Expression e) {
        return e instanceof LongValue || e instanceof StringValue
                || e instanceof DoubleValue || e instanceof BooleanValue;
    }

    private static boolean literalEquals(Expression a, Expression b) {
        if (a instanceof LongValue && b instanceof LongValue) {
            return ((LongValue) a).getValue() == ((LongValue) b).getValue();
        }
        if (a instanceof StringValue && b instanceof StringValue) {
            return ((StringValue) a).getValue().equals(((StringValue) b).getValue());
        }
        if (a instanceof BooleanValue && b instanceof BooleanValue) {
            return ((BooleanValue) a).getValue() == ((BooleanValue) b).getValue();
        }
        Double na = numericLiteral(a);
        Double nb = numericLiteral(b);
        return na != null && nb != null && na.doubleValue() == nb.doubleValue();
    }

    private static Double numericLiteral(Expression e) {
        if (e instanceof LongValue) {
            return Double.valueOf(((LongValue) e).getValue());
        }
        if (e instanceof DoubleValue) {
            return Double.valueOf(((DoubleValue) e).getValue());
        }
        if (e instanceof StringValue) {
            try {
                return Double.valueOf(((StringValue) e).getValue());
            } catch (NumberFormatException ignore) {
                return null;
            }
        }
        return null;
    }

    // ----------------------------------------------------------------- common

    private static final class Parsed {
        Statement stmt;
        String error;
    }

    private static Parsed parseSingle(String sql) {
        Parsed r = new Parsed();
        if (sql == null || sql.trim().isEmpty()) {
            r.error = "SQL is empty.";
            return r;
        }
        String trimmed = sql.trim();
        // MySQL executable comments can hide statements from the parser but run on the server.
        if (trimmed.contains("/*!") || trimmed.toUpperCase(Locale.ROOT).contains("/*M!")) {
            r.error = "MySQL executable comments (/*! ... */ / /*M! ... */) are not allowed — "
                    + "they can hide statements from the safety parser.";
            return r;
        }
        try {
            Statements stmts = CCJSqlParserUtil.parseStatements(trimmed);
            List<Statement> list = stmts.getStatements();
            if (list.size() != 1 || list.get(0) == null) {
                r.error = "exactly one SQL statement is allowed (got " + list.size()
                        + "); stacked statements are rejected.";
                return r;
            }
            r.stmt = list.get(0);
        } catch (JSQLParserException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            r.error = "SQL could not be parsed — execution refused (fail-closed). Parser: " + cause.getMessage();
        } catch (Exception e) {
            r.error = "SQL could not be analyzed — execution refused (fail-closed): " + e;
        }
        return r;
    }

    private static String hintFor(Statement st) {
        if (st instanceof Insert || st instanceof Update || st instanceof Delete) {
            return "Use the execute tool for data modification.";
        }
        return DDL_HINT;
    }

    private static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("`", "").replace("\"", "").replace("'", "")
                .trim().toLowerCase(Locale.ROOT);
    }

    private static boolean matchesDeny(String pattern, String bareName, String fullName) {
        String p = normalize(pattern);
        if (p.indexOf('*') >= 0) {
            String[] segs = p.split("\\*", -1);
            StringBuilder rx = new StringBuilder();
            for (int i = 0; i < segs.length; i++) {
                if (i > 0) {
                    rx.append(".*");
                }
                rx.append(Pattern.quote(segs[i]));
            }
            Pattern compiled = Pattern.compile(rx.toString());
            return compiled.matcher(bareName).matches() || compiled.matcher(fullName).matches();
        }
        return p.equals(bareName) || p.equals(fullName);
    }
}