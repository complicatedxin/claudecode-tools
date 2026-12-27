package com.zincyanide.dbaccess.guard;

import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.db.Dialect;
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
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SetOperationList;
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
 * Database-neutral rules live here (single statement, executable comments,
 * INTO, locking reads, WHERE/tautology, full table extraction, blacklist,
 * Upsert/REPLACE refusal); dialect-specific behavior (pagination rewrite,
 * read-only meta statements, system objects, extra reject patterns) is
 * delegated to the {@link Dialect}.
 *
 * <p>query path: read switch → single statement → SELECT (dialect pagination
 * rewrite) or dialect read-only meta whitelist.
 *
 * <p>execute path: write switch → single statement → INSERT/UPDATE/DELETE only →
 * UPDATE/DELETE need a non-tautological WHERE → every touched table checked against
 * dialect system objects and the per-datasource write blacklist.
 */
public final class SqlGuard {

    private static final Pattern LOCKING_READ = Pattern.compile(
            "\\bFOR\\s+(UPDATE|SHARE)\\b|\\bLOCK\\s+IN\\s+SHARE\\s+MODE\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern INTO_FILE = Pattern.compile(
            "\\bINTO\\s+(OUTFILE|DUMPFILE)\\b", Pattern.CASE_INSENSITIVE);

    private static final String DDL_HINT =
            "DDL / stored-procedure / privilege operations (CREATE, ALTER, DROP, TRUNCATE, GRANT, CALL, ...) "
                    + "are not supported by this tool — ask the user to run them manually.";

    private final Dialect dialect;

    public SqlGuard(Dialect dialect) {
        this.dialect = dialect;
    }

    // ------------------------------------------------------------------ query

    public GuardResult checkQuery(String sql, Config.Datasource ds) {
        if (!ds.read) {
            return GuardResult.reject("datasource '" + ds.name + "' has data reads disabled (read=false). "
                    + "Schema tools (list_tables/describe_table) are still available.");
        }
        Parsed p = parseSingle(sql);
        if (p.error != null) {
            // Dialect-declared provably-read-only raw prefix (e.g. SQLite EXPLAIN QUERY PLAN):
            // allow only when the whole input is a single statement (no internal semicolon).
            Pattern raw = dialect.rawReadOnlyPrefix();
            if (raw != null && sql != null) {
                String trimmed = sql.trim();
                String body = trimmed.endsWith(";") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
                if (raw.matcher(body).find() && body.indexOf(';') < 0) {
                    return GuardResult.allow(sql);
                }
            }
            return GuardResult.reject(p.error);
        }
        Statement st = p.stmt;

        if (st instanceof Select) {
            Select sel = (Select) st;
            if (containsInto(sel) || INTO_FILE.matcher(sql).find()) {
                return GuardResult.reject("SELECT ... INTO (OUTFILE/DUMPFILE/variables/new table) is not allowed.");
            }
            if (LOCKING_READ.matcher(sql).find()) {
                return GuardResult.reject("locking reads (FOR UPDATE / FOR SHARE / LOCK IN SHARE MODE) "
                        + "are not allowed via the query tool.");
            }
            Pattern extra = dialect.extraQueryReject();
            if (extra != null && extra.matcher(sql).find()) {
                return GuardResult.reject("locking table hints are not allowed via the query tool "
                        + "on this datasource type.");
            }
            LimitOutcome lo = dialect.applyLimit(sel, ds.effective.defaultQueryLimit, ds.effective.maxQueryRows);
            if (lo.rejectReason != null) {
                return GuardResult.reject(lo.rejectReason);
            }
            return GuardResult.allowLimited(lo.changed ? st.toString() : sql,
                    lo.appliedLimit, lo.clamped, lo.auto);
        }
        if (dialect.isReadOnlyMeta(st)) {
            return GuardResult.allow(sql);
        }
        return GuardResult.reject("query only accepts read-only statements "
                + "(SELECT and dialect meta statements). " + hintFor(st));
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
            // MySQL REPLACE INTO and SQLite INSERT OR REPLACE both parse as Upsert — imply DELETE.
            return GuardResult.reject("REPLACE / INSERT OR REPLACE is not allowed (it implies DELETE). "
                    + "Use INSERT ... ON DUPLICATE KEY UPDATE / ON CONFLICT DO UPDATE or a plain UPDATE instead.");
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
        String defaultSchema = normalize(firstNonBlank(ds.schema, dialect.defaultSchema(), ds.database));
        for (String raw : rawTables) {
            String full = normalize(raw);
            if (full.isEmpty()) {
                continue;
            }
            int dot = full.lastIndexOf('.');
            String schema = dot > 0 ? full.substring(0, dot) : defaultSchema;
            String bare = dot > 0 ? full.substring(dot + 1) : full;
            if (dialect.isSystemSchema(schema) || dialect.isSystemTable(schema, bare)) {
                return GuardResult.reject("table '" + raw + "' is a system object (schema '" + schema
                        + "') — writes to system schemas/tables are forbidden.");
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

    private static String firstNonBlank(String a, String b, String c) {
        if (a != null && !a.trim().isEmpty()) {
            return a;
        }
        if (b != null && !b.trim().isEmpty()) {
            return b;
        }
        return c;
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