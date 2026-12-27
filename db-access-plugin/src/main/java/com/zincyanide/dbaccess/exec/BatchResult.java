package com.zincyanide.dbaccess.exec;

import java.util.List;

/** Atomic batch write result (serialized to JSON for the agent). */
public final class BatchResult {

    public List<StatementResult> results;
    public int totalAffectedRows;
    public long elapsedMs;

    public static final class StatementResult {
        public int index;
        public int affectedRows;
        /** First generated key of this statement, null when not applicable. */
        public Long insertId;
    }
}