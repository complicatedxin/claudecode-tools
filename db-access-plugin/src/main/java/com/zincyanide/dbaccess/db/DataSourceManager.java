package com.zincyanide.dbaccess.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zincyanide.dbaccess.config.Config;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lazy, small connection pool per named datasource. Nothing connects until the
 * first tool call uses that datasource; idle pools shrink to zero connections.
 *
 * <p>Hot-reload aware: each pool carries a connection fingerprint; when the config
 * changes, pools whose fingerprint changed (or whose datasource disappeared) are
 * closed and rebuilt on next use. Switch/blacklist/limit changes need no rebuild —
 * they are read from the live config on every call.
 */
public final class DataSourceManager implements AutoCloseable {

    private static final class PoolEntry {
        final HikariDataSource pool;
        final String fingerprint;

        PoolEntry(HikariDataSource pool, String fingerprint) {
            this.pool = pool;
            this.fingerprint = fingerprint;
        }
    }

    private final ConcurrentHashMap<String, PoolEntry> pools = new ConcurrentHashMap<String, PoolEntry>();

    public Connection get(Config.Datasource ds) throws SQLException {
        return ensurePool(ds).getConnection();
    }

    /** Builds/reuses the pool for a datasource; rebuilds when its fingerprint changed. */
    HikariDataSource ensurePool(final Config.Datasource ds) throws SQLException {
        final Dialect dialect = Dialects.forType(ds.type);
        if (dialect == null) {
            throw new SQLException("unsupported datasource type: " + ds.type);
        }
        final String fp = fingerprint(ds);
        PoolEntry entry = pools.compute(ds.name, (name, old) -> {
            if (old != null && old.fingerprint.equals(fp)) {
                return old;
            }
            if (old != null) {
                old.pool.close();
            }
            return new PoolEntry(build(ds, dialect), fp);
        });
        return entry.pool;
    }

    /** Closes pools for datasources that disappeared or whose connection settings changed. */
    public void reconcile(Config cfg) {
        Set<String> live = new HashSet<String>();
        for (Config.Datasource ds : cfg.datasources) {
            live.add(ds.name);
        }
        for (Map.Entry<String, PoolEntry> e : pools.entrySet()) {
            Config.Datasource ds = cfg.find(e.getKey());
            if (!live.contains(e.getKey()) || ds == null
                    || !fingerprint(ds).equals(e.getValue().fingerprint)) {
                PoolEntry removed = pools.remove(e.getKey());
                if (removed != null) {
                    removed.pool.close();
                }
            }
        }
    }

    /** Connection-affecting fields only; never logged (contains the password). */
    private static String fingerprint(Config.Datasource ds) {
        return String.valueOf(ds.type) + '|' + ds.host + '|' + ds.port + '|' + ds.database
                + '|' + ds.user + '|' + ds.password + '|' + ds.params;
    }

    private static HikariDataSource build(Config.Datasource ds, Dialect dialect) {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(dialect.jdbcUrl(ds));
        hc.setUsername(ds.user);
        hc.setPassword(ds.password == null ? "" : ds.password);
        hc.setMaximumPoolSize(dialect.maxPoolSize());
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
        for (PoolEntry e : pools.values()) {
            try {
                e.pool.close();
            } catch (Exception ignore) {
                // best effort on shutdown
            }
        }
        pools.clear();
    }
}