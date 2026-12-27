package com.zincyanide.dbaccess.db;

import com.zaxxer.hikari.HikariDataSource;
import com.zincyanide.dbaccess.config.Config;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pool lifecycle under config hot reload. Pools are lazy (construction never
 * connects), so these tests run without a database.
 */
class DataSourceManagerReconcileTest {

    private Config.Datasource ds(String name, String password) {
        Config.Datasource ds = new Config.Datasource();
        ds.name = name;
        ds.type = "mysql";
        ds.host = "127.0.0.1";
        ds.port = 3306;
        ds.database = "db";
        ds.user = "u";
        ds.password = password;
        ds.effective = new Config.EffectiveSettings(20, 1000, 30, 2000);
        return ds;
    }

    private Config cfg(Config.Datasource... sources) {
        Config c = new Config();
        c.sourcePath = "test";
        for (Config.Datasource s : sources) {
            c.datasources.add(s);
        }
        return c;
    }

    @Test
    void sameFingerprintReusesPool() throws SQLException {
        DataSourceManager dsm = new DataSourceManager();
        Config.Datasource a = ds("a", "p1");
        HikariDataSource p1 = dsm.ensurePool(a);
        HikariDataSource p2 = dsm.ensurePool(ds("a", "p1"));
        assertSame(p1, p2);
        dsm.close();
    }

    @Test
    void changedPasswordRebuildsPool() throws SQLException {
        DataSourceManager dsm = new DataSourceManager();
        HikariDataSource p1 = dsm.ensurePool(ds("a", "p1"));
        HikariDataSource p2 = dsm.ensurePool(ds("a", "p2"));
        assertNotSame(p1, p2);
        assertTrue(p1.isClosed(), "stale pool closed");
        dsm.close();
    }

    @Test
    void reconcileClosesRemovedAndChangedPools() throws SQLException {
        DataSourceManager dsm = new DataSourceManager();
        HikariDataSource pa = dsm.ensurePool(ds("a", "p1"));
        HikariDataSource pb = dsm.ensurePool(ds("b", "p1"));

        // 'a' password changed, 'b' removed entirely
        dsm.reconcile(cfg(ds("a", "p2")));
        assertTrue(pa.isClosed());
        assertTrue(pb.isClosed());

        // unchanged pool survives reconcile
        HikariDataSource pc = dsm.ensurePool(ds("c", "p1"));
        dsm.reconcile(cfg(ds("a", "p2"), ds("c", "p1")));
        assertTrue(!pc.isClosed());
        dsm.close();
    }

    @Test
    void switchChangesNeedNoRebuild() throws SQLException {
        DataSourceManager dsm = new DataSourceManager();
        Config.Datasource a1 = ds("a", "p1");
        HikariDataSource p1 = dsm.ensurePool(a1);
        Config.Datasource a2 = ds("a", "p1");
        a2.write = false;                       // switch-only change
        a2.writeDenyTables = new ArrayList<String>();
        a2.writeDenyTables.add("secret");
        dsm.reconcile(cfg(a2));
        assertTrue(!p1.isClosed(), "read/write/blacklist changes keep the pool");
        assertSame(p1, dsm.ensurePool(a2));
        dsm.close();
    }
}