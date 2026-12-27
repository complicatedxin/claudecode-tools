package com.zincyanide.dbaccess.db;

import com.zincyanide.dbaccess.config.Config;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** JDBC URL construction, forced safety params, capabilities and registry aliases. */
class DialectUrlTest {

    private Config.Datasource ds(String type) {
        Config.Datasource ds = new Config.Datasource();
        ds.name = "t";
        ds.type = type;
        ds.host = "127.0.0.1";
        ds.port = 3306;
        ds.database = "db";
        ds.user = "u";
        ds.password = "p";
        ds.file = "/tmp/x.db";
        ds.effective = new Config.EffectiveSettings(20, 1000, 30, 2000);
        return ds;
    }

    @Test
    void mysqlForcedSafetyParams() {
        String url = Dialects.forType("mysql").jdbcUrl(ds("mysql"));
        assertTrue(url.startsWith("jdbc:mysql://127.0.0.1:3306/db?"), url);
        assertTrue(url.contains("allowMultiQueries=false"), url);
        assertTrue(url.contains("allowLoadLocalInfile=false"), url);
        assertTrue(url.contains("autoDeserialize=false"), url);
        assertTrue(url.contains("socketTimeout=40000"), url);
    }

    @Test
    void pgTimeoutsInSeconds() {
        String url = Dialects.forType("postgresql").jdbcUrl(ds("postgresql"));
        assertTrue(url.startsWith("jdbc:postgresql://127.0.0.1:3306/db?"), url);
        assertTrue(url.contains("connectTimeout=10"), url);
        assertTrue(url.contains("socketTimeout=40"), url); // 30s query + 10, seconds
    }

    @Test
    void sqliteFileUrlAndBusyTimeout() {
        String url = Dialects.forType("sqlite").jdbcUrl(ds("sqlite"));
        assertTrue(url.startsWith("jdbc:sqlite:/tmp/x.db"), url);
        assertTrue(url.contains("busy_timeout=5000"), url);
    }

    @Test
    void mssqlSemicolonUrlAndMsTimeouts() {
        Config.Datasource ds = ds("sqlserver");
        ds.port = 1433;
        ds.params.put("encrypt", "false");
        String url = Dialects.forType("sqlserver").jdbcUrl(ds);
        assertTrue(url.startsWith("jdbc:sqlserver://127.0.0.1:1433;databaseName=db"), url);
        assertTrue(url.contains("socketTimeout=40000"), url);
        assertTrue(url.contains("encrypt=false"), url);
    }

    @Test
    void userParamsCannotOverrideMysqlSafety() {
        Config.Datasource ds = ds("mysql");
        ds.params.put("allowMultiQueries", "true");
        String url = Dialects.forType("mysql").jdbcUrl(ds);
        assertTrue(url.contains("allowMultiQueries=false"), url);
        assertTrue(!url.contains("allowMultiQueries=true"), url);
    }

    @Test
    void poolSizesAndCapabilities() {
        assertEquals(1, Dialects.forType("sqlite").maxPoolSize());
        assertEquals(2, Dialects.forType("mysql").maxPoolSize());
        assertEquals(2, Dialects.forType("postgresql").maxPoolSize());
        assertEquals(2, Dialects.forType("sqlserver").maxPoolSize());
        assertTrue(Dialects.forType("mysql").supportsTransactions());
        assertTrue(Dialects.forType("sqlite").supportsTransactions());
    }

    @Test
    void registryAliases() {
        assertNotNull(Dialects.forType("mariadb"));
        assertNotNull(Dialects.forType("postgres"));
        assertNotNull(Dialects.forType("pg"));
        assertNotNull(Dialects.forType("mssql"));
        assertNotNull(Dialects.forType("POSTGRESQL"));
        assertEquals(null, Dialects.forType("oracle"));
    }

    @Test
    void defaultSchemas() {
        assertEquals("public", Dialects.forType("postgresql").defaultSchema());
        assertEquals("dbo", Dialects.forType("sqlserver").defaultSchema());
        assertEquals(null, Dialects.forType("mysql").defaultSchema());
    }
}