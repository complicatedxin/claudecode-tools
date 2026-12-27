package com.zincyanide.dbaccess.guard;

import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.db.Dialects;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PostgreSQL guard matrix (pure logic, no database needed). */
class PgGuardTest {

    private final SqlGuard guard = new SqlGuard(Dialects.forType("postgresql"));

    private Config.Datasource ds() {
        Config.Datasource ds = new Config.Datasource();
        ds.name = "pg";
        ds.type = "postgresql";
        ds.database = "appdb";
        ds.read = true;
        ds.write = true;
        ds.effective = new Config.EffectiveSettings(20, 1000, 30, 2000);
        return ds;
    }

    @Test
    void limitAppendedLikeMysql() {
        GuardResult r = guard.checkQuery("SELECT * FROM users", ds());
        assertTrue(r.allowed);
        assertTrue(r.sql.toUpperCase().contains("LIMIT 20"), r.sql);
        assertTrue(r.limitAuto);
    }

    @Test
    void selectIntoCreatesTableRejected() {
        // PG SELECT INTO = CREATE TABLE AS — must never pass the read path
        GuardResult r = guard.checkQuery("SELECT * INTO new_table FROM users", ds());
        assertFalse(r.allowed);
        assertTrue(r.reason.contains("INTO"), r.reason);
    }

    @Test
    void describeNotAllowedInPg() {
        assertFalse(guard.checkQuery("DESCRIBE users", ds()).allowed);
    }

    @Test
    void explainAllowed() {
        assertTrue(guard.checkQuery("EXPLAIN SELECT * FROM users", ds()).allowed);
    }

    @Test
    void systemSchemasRejected() {
        assertFalse(guard.checkExecute("UPDATE pg_catalog.pg_class SET relname='x' WHERE oid=1", ds()).allowed);
        assertFalse(guard.checkExecute("UPDATE pg_temp.foo SET a=1 WHERE id=1", ds()).allowed);
        assertFalse(guard.checkExecute("DELETE FROM information_schema.tables WHERE table_name='x'", ds()).allowed);
    }

    @Test
    void unqualifiedNamesUsePublicSchema() {
        assertTrue(guard.checkExecute("UPDATE users SET name='x' WHERE id=1", ds()).allowed);
        assertTrue(guard.checkExecute("INSERT INTO public.users (name) VALUES ('a')", ds()).allowed);
    }

    @Test
    void onConflictUpsertAllowed() {
        GuardResult r = guard.checkExecute(
                "INSERT INTO users (id, name) VALUES (1, 'a') ON CONFLICT (id) DO UPDATE SET name = 'b'", ds());
        assertTrue(r.allowed, r.reason);
    }

    @Test
    void whereRulesStillApply() {
        assertFalse(guard.checkExecute("UPDATE users SET name='x'", ds()).allowed);
        assertFalse(guard.checkExecute("DELETE FROM users WHERE 1=1", ds()).allowed);
        assertTrue(guard.checkExecute("DELETE FROM users WHERE id=1", ds()).allowed);
    }

    @Test
    void customSchemaAndBlacklist() {
        Config.Datasource ds = ds();
        ds.schema = "app";
        ds.writeDenyTables = java.util.Arrays.asList("audit_*");
        assertTrue(guard.checkExecute("UPDATE orders SET x=1 WHERE id=1", ds).allowed);
        assertFalse(guard.checkExecute("INSERT INTO audit_log (x) VALUES (1)", ds).allowed);
        assertFalse(guard.checkExecute("UPDATE app.audit_log SET x=1 WHERE id=1", ds).allowed);
    }
}