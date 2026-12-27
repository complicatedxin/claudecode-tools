package com.zincyanide.dbaccess.guard;

import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.db.Dialects;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SQLite guard matrix (pure logic, no database needed). */
class SqliteGuardTest {

    private final SqlGuard guard = new SqlGuard(Dialects.forType("sqlite"));

    private Config.Datasource ds() {
        Config.Datasource ds = new Config.Datasource();
        ds.name = "lite";
        ds.type = "sqlite";
        ds.file = "/tmp/test.db";
        ds.read = true;
        ds.write = true;
        ds.effective = new Config.EffectiveSettings(20, 1000, 30, 2000);
        return ds;
    }

    @Test
    void limitAppended() {
        GuardResult r = guard.checkQuery("SELECT * FROM users", ds());
        assertTrue(r.allowed);
        assertTrue(r.sql.toUpperCase().contains("LIMIT 20"), r.sql);
    }

    @Test
    void insertOrReplaceRejected() {
        // parses as Upsert — implies DELETE, same refusal as MySQL REPLACE
        GuardResult r = guard.checkExecute("INSERT OR REPLACE INTO users (id, name) VALUES (1, 'a')", ds());
        assertFalse(r.allowed);
        assertTrue(r.reason.contains("REPLACE"), r.reason);
    }

    @Test
    void internalTablesWriteProtected() {
        assertFalse(guard.checkExecute("UPDATE sqlite_master SET name='x' WHERE type='table'", ds()).allowed);
        assertFalse(guard.checkExecute("DELETE FROM sqlite_sequence WHERE name='users'", ds()).allowed);
    }

    @Test
    void pragmaFailsClosed() {
        // PRAGMA is unparseable by JSqlParser → fail-closed (some PRAGMAs write)
        assertFalse(guard.checkQuery("PRAGMA table_info(users)", ds()).allowed);
        assertFalse(guard.checkQuery("PRAGMA journal_mode = WAL", ds()).allowed);
    }

    @Test
    void explainAllowedShowNotAllowed() {
        assertTrue(guard.checkQuery("EXPLAIN QUERY PLAN SELECT * FROM users", ds()).allowed);
        assertTrue(guard.checkQuery("EXPLAIN SELECT * FROM users", ds()).allowed);
        assertFalse(guard.checkQuery("SHOW TABLES", ds()).allowed);
    }

    @Test
    void rawExplainFallbackRejectsStacking() {
        assertFalse(guard.checkQuery("EXPLAIN SELECT 1; DROP TABLE users", ds()).allowed);
        assertFalse(guard.checkQuery("EXPLAIN QUERY PLAN SELECT 1; DELETE FROM users WHERE id=1", ds()).allowed);
    }

    @Test
    void normalWritesAndWhereRules() {
        assertTrue(guard.checkExecute("INSERT INTO users (name) VALUES ('a')", ds()).allowed);
        assertTrue(guard.checkExecute("UPDATE users SET name='x' WHERE id=1", ds()).allowed);
        assertFalse(guard.checkExecute("UPDATE users SET name='x'", ds()).allowed);
        assertFalse(guard.checkExecute("DELETE FROM users WHERE 1=1", ds()).allowed);
    }

    @Test
    void ddlRejected() {
        GuardResult r = guard.checkExecute("CREATE TABLE t (id INTEGER)", ds());
        assertFalse(r.allowed);
        assertTrue(r.reason.contains("manually"), r.reason);
        assertFalse(guard.checkExecute("DROP TABLE users", ds()).allowed);
    }
}