package com.zincyanide.dbaccess.config;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Configuration model. Loaded from JSON (see config.example.json).
 *
 * <p>Key names are intentionally explicit:
 * <ul>
 *   <li>{@code defaultQueryLimit} — rows returned when a SELECT has no explicit LIMIT (default 20)</li>
 *   <li>{@code maxQueryRows} — hard cap on query result rows even with an explicit LIMIT (default 1000)</li>
 *   <li>{@code queryTimeoutSeconds} — JDBC statement query timeout (default 30)</li>
 *   <li>{@code maxCellContentLength} — max characters per result cell before truncation (default 2000)</li>
 * </ul>
 */
public class Config {

    public Defaults defaults = new Defaults();
    public List<Datasource> datasources = new ArrayList<Datasource>();
    /** Optional override for the audit log path. Default: directory of the server jar / audit.log */
    public String auditLogFile;
    /** Rotate the audit log when it reaches this size in bytes (default 5 MB). */
    public long auditLogMaxBytes = 5L * 1024 * 1024;
    /** Number of rotated audit log backups to keep (audit.log.1 .. audit.log.N, default 3). */
    public int auditLogBackups = 3;

    /** Global load problem (file missing / parse error). Server still starts; tools report it. */
    @JsonIgnore
    public String loadError;
    @JsonIgnore
    public String sourcePath;

    public Datasource find(String name) {
        if (name != null) {
            for (Datasource ds : datasources) {
                if (name.equals(ds.name)) {
                    return ds;
                }
            }
        }
        return null;
    }

    public static class Defaults {
        public int defaultQueryLimit = 20;
        public int maxQueryRows = 1000;
        public int queryTimeoutSeconds = 30;
        public int maxCellContentLength = 2000;
        /** Max statements accepted by execute_batch in one call (default 50). */
        public int maxBatchStatements = 50;
    }

    public static class Datasource {
        public String name;
        /** mysql (aliases: mariadb) | postgresql (postgres/pg) | sqlite | sqlserver (mssql) */
        public String type = "mysql";
        public String host;
        public int port = 3306;
        public String database;
        /** SQLite only: database file path (or :memory:). */
        public String file;
        /** Schema for unqualified names: PG defaults to public, SQL Server to dbo; MySQL ignores. */
        public String schema;
        public String user;
        /** Literal or ${ENV_VAR} reference (expanded at load time; never exposed via tools). */
        public String password;
        /** Data queries allowed (schema tools are always available). Default true. */
        public boolean read = true;
        /** Write tool allowed. Default true. */
        public boolean write = true;
        /** Table-level write blacklist (exact names or '*' wildcards), applies when write=true. */
        public List<String> writeDenyTables = new ArrayList<String>();
        /** Extra JDBC URL parameters (safety-critical ones are forced by the server). */
        public Map<String, String> params = new LinkedHashMap<String, String>();

        // Per-datasource overrides of defaults (null = inherit)
        public Integer defaultQueryLimit;
        public Integer maxQueryRows;
        public Integer queryTimeoutSeconds;
        public Integer maxCellContentLength;

        /** Validation/expansion problem; datasource unusable until fixed. Never contains secrets. */
        @JsonIgnore
        public String configError;
        @JsonIgnore
        public EffectiveSettings effective;
    }

    public static class EffectiveSettings {
        public final int defaultQueryLimit;
        public final int maxQueryRows;
        public final int queryTimeoutSeconds;
        public final int maxCellContentLength;

        public EffectiveSettings(int defaultQueryLimit, int maxQueryRows,
                                 int queryTimeoutSeconds, int maxCellContentLength) {
            this.defaultQueryLimit = defaultQueryLimit;
            this.maxQueryRows = maxQueryRows;
            this.queryTimeoutSeconds = queryTimeoutSeconds;
            this.maxCellContentLength = maxCellContentLength;
        }
    }
}