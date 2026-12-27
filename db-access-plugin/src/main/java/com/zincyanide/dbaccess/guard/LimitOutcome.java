package com.zincyanide.dbaccess.guard;

/**
 * Result of a dialect's pagination rewrite on a parsed SELECT.
 * A dialect may also refuse the rewrite (e.g. SQL Server OFFSET without ORDER BY).
 */
public final class LimitOutcome {
    /** Statement was modified (render it instead of the original SQL). */
    public boolean changed;
    /** An explicit user limit was clamped down to maxQueryRows. */
    public boolean clamped;
    /** Pagination was auto-added because the SQL had none. */
    public boolean auto;
    /** Effective literal row cap after rewrite; null when unknown/non-literal. */
    public Integer appliedLimit;
    /** Non-null = dialect refuses this statement shape; guard rejects with this reason. */
    public String rejectReason;
}