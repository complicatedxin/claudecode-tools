package com.zincyanide.dbaccess.exec;

/** Write result payload (serialized to JSON for the agent). */
public final class ExecResult {
    public int affectedRows;
    /** First generated key (e.g. AUTO_INCREMENT id), null when not applicable. */
    public Long insertId;
    public long elapsedMs;
}