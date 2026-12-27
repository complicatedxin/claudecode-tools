package com.zincyanide.dbaccess.guard;

import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.db.Dialects;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SQL Server guard matrix: T-SQL pagination rewrite + protections (pure logic). */
class SqlServerGuardTest {

    private final SqlGuard guard = new SqlGuard(Dialects.forType("sqlserver"));

    private Config.Datasource ds() {
        Config.Datasource ds = new Config.Datasource();
        ds.name = "mssql";
        ds.type = "sqlserver";
        ds.database = "appdb";
        ds.read = true;
        ds.write = true;
        ds.effective = new Config.EffectiveSettings(20, 1000, 30, 2000);
        return ds;
    }

    private String upper(GuardResult r) {
        return r.sql == null ? "" : r.sql.toUpperCase();
    }

    @Test
    void noLimitNoOrderGetsTop() {
        GuardResult r = guard.checkQuery("SELECT * FROM users", ds());
        assertTrue(r.allowed, r.reason);
        assertTrue(upper(r).contains("TOP 20"), r.sql);
        assertTrue(r.limitAuto);
    }

    @Test
    void noLimitWithOrderGetsOffsetFetch() {
        GuardResult r = guard.checkQuery("SELECT * FROM users ORDER BY id", ds());
        assertTrue(r.allowed, r.reason);
        assertTrue(upper(r).contains("OFFSET 0 ROWS"), r.sql);
        assertTrue(upper(r).contains("FETCH NEXT 20 ROWS ONLY"), r.sql);
    }

    @Test
    void explicitTopClamped() {
        GuardResult r = guard.checkQuery("SELECT TOP 5000 * FROM users", ds());
        assertTrue(r.allowed, r.reason);
        assertTrue(upper(r).contains("TOP 1000"), r.sql);
        assertTrue(r.limitClamped);
    }

    @Test
    void mysqlStyleLimitConvertedToTop() {
        GuardResult r = guard.checkQuery("SELECT * FROM users LIMIT 5", ds());
        assertTrue(r.allowed, r.reason);
        assertTrue(upper(r).contains("TOP 5"), r.sql);
        assertFalse(upper(r).contains("LIMIT"), r.sql);
    }

    @Test
    void limitWithOffsetConvertedWhenOrdered() {
        GuardResult r = guard.checkQuery("SELECT * FROM users ORDER BY id LIMIT 5 OFFSET 10", ds());
        assertTrue(r.allowed, r.reason);
        assertTrue(upper(r).contains("OFFSET 10 ROWS"), r.sql);
        assertTrue(upper(r).contains("FETCH NEXT 5 ROWS ONLY"), r.sql);
    }

    @Test
    void offsetWithoutOrderByRejected() {
        GuardResult r = guard.checkQuery("SELECT * FROM users LIMIT 5 OFFSET 10", ds());
        assertFalse(r.allowed);
        assertTrue(r.reason.contains("ORDER BY"), r.reason);
        GuardResult r2 = guard.checkQuery("SELECT * FROM users ORDER BY id OFFSET 0 ROWS FETCH NEXT 10 ROWS ONLY", ds());
        assertTrue(r2.allowed, r2.reason);
        GuardResult r3 = guard.checkQuery("SELECT * FROM users OFFSET 0 ROWS FETCH NEXT 10 ROWS ONLY", ds());
        assertFalse(r3.allowed);
    }

    @Test
    void explicitFetchClamped() {
        GuardResult r = guard.checkQuery(
                "SELECT * FROM users ORDER BY id OFFSET 0 ROWS FETCH NEXT 5000 ROWS ONLY", ds());
        assertTrue(r.allowed, r.reason);
        assertTrue(upper(r).contains("FETCH NEXT 1000 ROWS ONLY"), r.sql);
        assertTrue(r.limitClamped);
    }

    @Test
    void unionWithoutPaginationRejectedWithGuidance() {
        GuardResult r = guard.checkQuery("SELECT a FROM t1 UNION SELECT a FROM t2", ds());
        assertFalse(r.allowed);
        assertTrue(r.reason.contains("TOP"), r.reason);
    }

    @Test
    void systemSchemasRejected() {
        assertFalse(guard.checkExecute("UPDATE sys.objects SET name='x' WHERE object_id=1", ds()).allowed);
        assertFalse(guard.checkExecute("DELETE FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME='x'", ds()).allowed);
    }

    @Test
    void lockingHintsRejected() {
        assertFalse(guard.checkQuery("SELECT * FROM users WITH (UPDLOCK)", ds()).allowed);
        assertFalse(guard.checkQuery("SELECT * FROM users WITH (HOLDLOCK)", ds()).allowed);
    }

    @Test
    void showDescribeNotAllowed() {
        assertFalse(guard.checkQuery("SHOW TABLES", ds()).allowed);
        assertFalse(guard.checkQuery("DESCRIBE users", ds()).allowed);
    }

    @Test
    void writesAndWhereRules() {
        assertTrue(guard.checkExecute("INSERT INTO users (name) VALUES ('a')", ds()).allowed);
        assertTrue(guard.checkExecute("UPDATE users SET name='x' WHERE id=1", ds()).allowed);
        assertFalse(guard.checkExecute("UPDATE users SET name='x'", ds()).allowed);
        assertFalse(guard.checkExecute("DELETE FROM users WHERE 1=1", ds()).allowed);
        // T-SQL SELECT INTO creates a table — global INTO check must reject
        assertFalse(guard.checkQuery("SELECT * INTO new_t FROM users", ds()).allowed);
    }

    @Test
    void unqualifiedNamesUseDbo() {
        Config.Datasource ds = ds();
        ds.writeDenyTables = java.util.Arrays.asList("audit_*");
        assertFalse(guard.checkExecute("INSERT INTO audit_log (x) VALUES (1)", ds).allowed);
        assertTrue(guard.checkExecute("UPDATE dbo.users SET name='x' WHERE id=1", ds).allowed);
    }
}