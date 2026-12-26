package com.zincyanide.dbaccess.exec;

import java.util.List;
import java.util.Map;

/** Read result payload (serialized to JSON for the agent). */
public final class QueryResult {
    public List<Map<String, String>> columns;
    public List<List<Object>> rows;
    public int rowCount;
    public boolean truncated;
    public long elapsedMs;
    /** Present when truncated: tells the agent how to page/narrow. */
    public String note;
}