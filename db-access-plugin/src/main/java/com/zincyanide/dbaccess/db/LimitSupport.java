package com.zincyanide.dbaccess.db;

import com.zincyanide.dbaccess.guard.LimitOutcome;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.Select;

/**
 * MySQL-style LIMIT rewrite, shared by MySQL / PostgreSQL / SQLite
 * (all three accept LIMIT n [OFFSET m]).
 */
public final class LimitSupport {

    private LimitSupport() {
    }

    public static LimitOutcome applyMySqlStyle(Select sel, int defaultQueryLimit, int maxQueryRows) {
        LimitOutcome o = new LimitOutcome();
        Limit limit = sel.getLimit();
        if (limit == null) {
            Limit l = new Limit();
            l.setRowCount(new LongValue(defaultQueryLimit));
            sel.setLimit(l);
            o.changed = true;
            o.auto = true;
            o.appliedLimit = Integer.valueOf(defaultQueryLimit);
            return o;
        }
        if (limit.isLimitAll()) {
            limit.setLimitAll(false);
            limit.setRowCount(new LongValue(defaultQueryLimit));
            o.changed = true;
            o.auto = true;
            o.appliedLimit = Integer.valueOf(defaultQueryLimit);
            return o;
        }
        Expression rc = limit.getRowCount();
        if (rc instanceof LongValue) {
            long v = ((LongValue) rc).getValue();
            if (v > maxQueryRows) {
                limit.setRowCount(new LongValue(maxQueryRows));
                o.changed = true;
                o.clamped = true;
                o.appliedLimit = Integer.valueOf(maxQueryRows);
            } else {
                o.appliedLimit = Integer.valueOf((int) Math.min(v, Integer.MAX_VALUE));
            }
        }
        // non-literal row count: left alone; executor setMaxRows caps anyway
        return o;
    }
}