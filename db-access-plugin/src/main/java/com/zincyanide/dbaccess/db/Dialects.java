package com.zincyanide.dbaccess.db;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Registry of supported database dialects (with aliases).
 * MySQL family (MariaDB/TiDB/OceanBase MySQL mode/... via MySQL protocol),
 * PostgreSQL family (PG-wire compatible), SQLite, SQL Server.
 */
public final class Dialects {

    private static final Map<String, Dialect> REGISTRY;

    static {
        Map<String, Dialect> m = new HashMap<String, Dialect>();
        Dialect mysql = new MySqlDialect();
        Dialect pg = new PgDialect();
        Dialect sqlite = new SqliteDialect();
        Dialect mssql = new SqlServerDialect();
        m.put("mysql", mysql);
        m.put("mariadb", mysql);
        m.put("postgresql", pg);
        m.put("postgres", pg);
        m.put("pg", pg);
        m.put("sqlite", sqlite);
        m.put("sqlserver", mssql);
        m.put("mssql", mssql);
        REGISTRY = Collections.unmodifiableMap(m);
    }

    private Dialects() {
    }

    public static Dialect forType(String type) {
        return type == null ? null : REGISTRY.get(type.toLowerCase());
    }
}