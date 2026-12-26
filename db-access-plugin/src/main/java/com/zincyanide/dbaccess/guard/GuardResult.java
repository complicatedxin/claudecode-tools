package com.zincyanide.dbaccess.guard;

/** Outcome of a SQL safety check: allow (possibly with rewritten SQL) or reject with a reason. */
public final class GuardResult {

    public final boolean allowed;
    /** Rejection reason (agent-facing, actionable). Null when allowed. */
    public final String reason;
    /** SQL to execute — original, or rewritten (e.g. LIMIT appended/clamped). */
    public final String sql;
    /** Effective literal SQL LIMIT after rewrite; null when none / non-literal / not a SELECT. */
    public final Integer appliedLimit;
    /** True when an explicit LIMIT was clamped down to maxQueryRows. */
    public final boolean limitClamped;
    /** True when LIMIT was auto-appended because the SQL had none. */
    public final boolean limitAuto;

    private GuardResult(boolean allowed, String reason, String sql,
                        Integer appliedLimit, boolean limitClamped, boolean limitAuto) {
        this.allowed = allowed;
        this.reason = reason;
        this.sql = sql;
        this.appliedLimit = appliedLimit;
        this.limitClamped = limitClamped;
        this.limitAuto = limitAuto;
    }

    public static GuardResult allow(String sql) {
        return new GuardResult(true, null, sql, null, false, false);
    }

    public static GuardResult allowLimited(String sql, Integer appliedLimit,
                                           boolean limitClamped, boolean limitAuto) {
        return new GuardResult(true, null, sql, appliedLimit, limitClamped, limitAuto);
    }

    public static GuardResult reject(String reason) {
        return new GuardResult(false, reason, null, null, false, false);
    }
}