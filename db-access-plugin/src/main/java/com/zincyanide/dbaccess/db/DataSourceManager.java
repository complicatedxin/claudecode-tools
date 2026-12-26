package com.zincyanide.dbaccess.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zincyanide.dbaccess.config.Config;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lazy, small connection pool per named datasource. Nothing connects until the
 * first tool call uses that datasource; idle pools shrink to zero connections.
 */
public final class DataSourceManager implements AutoCloseable {

    private final ConcurrentHashMap<String, HikariDataSource> pools =
            new ConcurrentHashMap<String, HikariDataSource>();

    public Connection get(Config.Datasource ds) throws SQLException {
        Dialect dialect = Dialects.forType(ds.type);
        if (dialect == null) {
            throw new SQLException("unsupported datasource type: " + ds.type);
        }
        HikariDataSource pool = pools.get(ds.name);
        if (pool == null) {
            pool = build(ds, dialect);
            HikariDataSource prev = pools.putIfAbsent(ds.name, pool);
            if (prev != null) {
                pool.close();
                pool = prev;
            }
        }
        return pool.getConnection();
    }

    private static HikariDataSource build(Config.Datasource ds, Dialect dialect) {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(dialect.jdbcUrl(ds));
        hc.setUsername(ds.user);
        hc.setPassword(ds.password == null ? "" : ds.password);
        hc.setMaximumPoolSize(2);
        hc.setMinimumIdle(0);
        hc.setIdleTimeout(60000);
        hc.setConnectionTimeout(10000);
        hc.setPoolName("db-access-" + ds.name);
        // Lazy: construction never connects; the first real call surfaces connection errors.
        hc.setInitializationFailTimeout(-1);
        return new HikariDataSource(hc);
    }

    @Override
    public void close() {
        for (HikariDataSource p : pools.values()) {
            try {
                p.close();
            } catch (Exception ignore) {
                // best effort on shutdown
            }
        }
        pools.clear();
    }
}