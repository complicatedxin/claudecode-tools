package com.zincyanide.dbaccess.guard;

import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.db.Dialects;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Safety matrix for the guard. Every rejection path is a security boundary:
 * fail-closed on anything unparseable or unclassifiable.
 */
class SqlGuardTest {

    private final SqlGuard guard = new SqlGuard(Dialects.forType("mysql").systemSchemas());

    private Config.Datasource ds() {
        Config.Datasource ds = new Config.Datasource();
        ds.name = "dev";
        ds.type = "mysql";
        ds.database = "mydb";
        ds.read = true;
        ds.write = true;
        ds.writeDenyTables = Arrays.asList("audit_*", "secret");
        ds.effective = new Config.EffectiveSettings(20, 1000, 30, 2000);
        return ds;
    }

    private void allowQuery(String sql) {
        GuardResult r = guard.checkQuery(sql, ds());
        assertTrue(r.allowed, "expected ALLOW for: " + sql + " but got: " + r.reason);
    }

    private void rejectQuery(String sql) {
        GuardResult r = guard.checkQuery(sql, ds());
        assertFalse(r.allowed, "expected REJECT for: " + sql);
    }

    private void allowExec(String sql) {
        GuardResult r = guard.checkExecute(sql, ds());
        assertTrue(r.allowed, "expected ALLOW for: " + sql + " but got: " + r.reason);
    }

    private void rejectExec(String sql) {
        GuardResult r = guard.checkExecute(sql, ds());
        assertFalse(r.allowed, "expected REJECT for: " + sql);
    }

    // ------------------------------------------------------------ query: LIMIT

    @Test
    void selectWithoutLimitGetsDefault() {
        GuardResult r = guard.checkQuery("SELECT * FROM users", ds());
        assertTrue(r.allowed);
        assertTrue(r.sql.toUpperCase().contains("LIMIT 20"), r.sql);
        assertTrue(r.limitAuto);
        assertFalse(r.limitClamped);
        assertTrue(r.appliedLimit.intValue() == 20);
    }

    @Test
    void explicitSmallLimitKept() {
        GuardResult r = guard.checkQuery("SELECT * FROM users LIMIT 5", ds());
        assertTrue(r.allowed);
        assertTrue(r.sql.toUpperCase().contains("LIMIT 5"), r.sql);
        assertFalse(r.sql.contains("20"), r.sql);
        assertFalse(r.limitAuto);
        assertFalse(r.limitClamped);
        assertTrue(r.appliedLimit.intValue() == 5);
    }

    @Test
    void explicitHugeLimitClamped() {
        GuardResult r = guard.checkQuery("SELECT * FROM users LIMIT 50000", ds());
        assertTrue(r.allowed);
        assertTrue(r.sql.contains("1000"), r.sql);
        assertFalse(r.sql.contains("50000"), r.sql);
        assertTrue(r.limitClamped);
        assertTrue(r.appliedLimit.intValue() == 1000);
    }

    @Test
    void limitWithOffsetClampedOffsetKept() {
        GuardResult r = guard.checkQuery("SELECT * FROM users LIMIT 10, 50000", ds());
        assertTrue(r.allowed);
        assertTrue(r.sql.contains("1000"), r.sql);
        assertTrue(r.sql.contains("10"), r.sql);
        assertFalse(r.sql.contains("50000"), r.sql);
    }

    @Test
    void unionWithoutLimitGetsDefault() {
        GuardResult r = guard.checkQuery("SELECT a FROM t1 UNION SELECT a FROM t2", ds());
        assertTrue(r.allowed);
        assertTrue(r.sql.toUpperCase().contains("LIMIT 20"), r.sql);
    }

    @Test
    void cteWithoutLimitGetsDefault() {
        GuardResult r = guard.checkQuery("WITH x AS (SELECT 1 AS a) SELECT * FROM x", ds());
        assertTrue(r.allowed);
        assertTrue(r.sql.toUpperCase().contains("LIMIT 20"), r.sql);
    }

    @Test
    void perDatasourceDefaultLimitOverride() {
        Config.Datasource ds = ds();
        ds.effective = new Config.EffectiveSettings(5, 1000, 30, 2000);
        GuardResult r = guard.checkQuery("SELECT * FROM users", ds);
        assertTrue(r.allowed);
        assertTrue(r.sql.toUpperCase().contains("LIMIT 5"), r.sql);
    }

    // ------------------------------------------------------- query: whitelist

    @Test
    void showExplainDescribeAllowed() {
        allowQuery("SHOW TABLES");
        allowQuery("SHOW CREATE TABLE users");
        allowQuery("SHOW CREATE VIEW v");
        allowQuery("SHOW VARIABLES LIKE 'version%'");
        allowQuery("EXPLAIN SELECT * FROM users");
        allowQuery("DESCRIBE users");
    }

    @Test
    void showNotRewrittenWithLimit() {
        GuardResult r = guard.checkQuery("SHOW TABLES", ds());
        assertTrue(r.allowed);
        assertFalse(r.sql.toUpperCase().contains("LIMIT"), r.sql);
    }

    @Test
    void trailingSemicolonOk() {
        allowQuery("SELECT 1;");
    }

    @Test
    void readSwitchOff() {
        Config.Datasource ds = ds();
        ds.read = false;
        assertFalse(guard.checkQuery("SELECT 1", ds).allowed);
    }

    @Test
    void writeViaQueryRejected() {
        GuardResult r = guard.checkQuery("UPDATE users SET a = 1 WHERE id = 1", ds());
        assertFalse(r.allowed);
        assertTrue(r.reason.contains("execute"), r.reason);
    }

    @Test
    void ddlViaQueryRejectedWithManualHint() {
        GuardResult r = guard.checkQuery("DROP TABLE users", ds());
        assertFalse(r.allowed);
        assertTrue(r.reason.contains("manually"), r.reason);
    }

    // --------------------------------------------------- query: attack shapes

    @Test
    void stackedStatementsRejected() {
        rejectQuery("SELECT 1; DROP TABLE users");
        rejectQuery("SELECT 1 /*x*/; DELETE FROM users WHERE id = 1");
        rejectQuery("SELECT 1;;");
    }

    @Test
    void executableCommentsRejected() {
        rejectQuery("SELECT 1 /*! UNION SELECT 2 */");
        rejectQuery("SELECT 1 /*M! UNION SELECT 2 */");
    }

    @Test
    void unparseableFailClosed() {
        rejectQuery("SELECT FROM WHERE");
        rejectQuery("");
        rejectQuery("   ");
        rejectQuery("THIS IS NOT SQL AT ALL");
    }

    @Test
    void intoOutfileRejected() {
        rejectQuery("SELECT * FROM users INTO OUTFILE '/tmp/x'");
        rejectQuery("SELECT * FROM users INTO DUMPFILE '/tmp/x'");
    }

    @Test
    void lockingReadsRejected() {
        rejectQuery("SELECT * FROM users FOR UPDATE");
        rejectQuery("SELECT * FROM users FOR SHARE");
        rejectQuery("SELECT * FROM users LOCK IN SHARE MODE");
    }

    // ------------------------------------------------------------- execute: ok

    @Test
    void insertAllowed() {
        allowExec("INSERT INTO users (name) VALUES ('a')");
        allowExec("INSERT INTO users (id, name) VALUES (1, 'a') ON DUPLICATE KEY UPDATE name = 'b'");
        allowExec("INSERT INTO t2 (a) SELECT a FROM t1");
    }

    @Test
    void updateDeleteWithWhereAllowed() {
        allowExec("UPDATE users SET name = 'x' WHERE id = 1");
        allowExec("DELETE FROM users WHERE id = 1");
        allowExec("UPDATE users SET x = 1 WHERE id = 5 AND 1 = 1"); // conditional, not tautology
    }

    // --------------------------------------------------- execute: WHERE rules

    @Test
    void updateDeleteWithoutWhereRejected() {
        GuardResult r = guard.checkExecute("UPDATE users SET name = 'x'", ds());
        assertFalse(r.allowed);
        assertTrue(r.reason.contains("WHERE"), r.reason);
        assertFalse(guard.checkExecute("DELETE FROM users", ds()).allowed);
    }

    @Test
    void tautologicalWhereRejected() {
        rejectExec("UPDATE users SET name = 'x' WHERE 1 = 1");
        rejectExec("UPDATE users SET name = 'x' WHERE 'a' = 'a'");
        rejectExec("UPDATE users SET name = 'x' WHERE TRUE");
        rejectExec("UPDATE users SET name = 'x' WHERE 1");
        rejectExec("UPDATE users SET name = 'x' WHERE 1 != 2");
        rejectExec("UPDATE users SET name = 'x' WHERE id = 5 OR 1 = 1");
        rejectExec("UPDATE users SET name = 'x' WHERE (1 = 1)");
        rejectExec("DELETE FROM users WHERE 1 = 1");
    }

    // ------------------------------------------------ execute: switches/tables

    @Test
    void writeSwitchOff() {
        Config.Datasource ds = ds();
        ds.write = false;
        assertFalse(guard.checkExecute("INSERT INTO users (name) VALUES ('a')", ds).allowed);
    }

    @Test
    void insertSelectBlockedWhenReadOff() {
        Config.Datasource ds = ds();
        ds.read = false;
        assertFalse(guard.checkExecute("INSERT INTO t2 (a) SELECT a FROM t1", ds).allowed);
    }

    @Test
    void systemSchemasRejected() {
        rejectExec("UPDATE mysql.user SET x = 1 WHERE user = 'root'");
        rejectExec("UPDATE `mysql`.`user` SET x = 1 WHERE user = 'root'");
        rejectExec("UPDATE MYSQL.USER SET x = 1 WHERE user = 'root'");
        rejectExec("DELETE FROM information_schema.tables WHERE table_name = 'x'");
        rejectExec("UPDATE performance_schema.setup_instruments SET x = 1 WHERE name = 'y'");
        rejectExec("UPDATE sys.sys_config SET x = 1 WHERE variable = 'y'");
    }

    @Test
    void defaultDatabaseSystemSchemaRejected() {
        Config.Datasource ds = ds();
        ds.database = "mysql";
        assertFalse(guard.checkExecute("UPDATE user SET x = 1 WHERE user = 'root'", ds).allowed);
    }

    @Test
    void writeBlacklistExactAndWildcard() {
        rejectExec("UPDATE secret SET a = 1 WHERE id = 1");
        rejectExec("INSERT INTO audit_log (x) VALUES (1)");
        rejectExec("UPDATE mydb.audit_log SET x = 1 WHERE id = 1");
        rejectExec("DELETE FROM audit_2024 WHERE id = 1");
    }

    @Test
    void multiTableUpdateAllTablesChecked() {
        rejectExec("UPDATE users u JOIN audit_log a ON u.id = a.id SET u.name = 'x' WHERE u.id = 1");
    }

    @Test
    void subqueryTableChecked() {
        rejectExec("UPDATE users SET x = 1 WHERE id IN (SELECT id FROM audit_log)");
    }

    // ------------------------------------------------ execute: forbidden kinds

    @Test
    void ddlAndAdminRejectedWithManualHint() {
        String[] forbidden = {
                "CREATE TABLE t (id INT)",
                "CREATE INDEX idx ON users (name)",
                "ALTER TABLE users ADD COLUMN x INT",
                "DROP TABLE users",
                "TRUNCATE TABLE users",
                "RENAME TABLE users TO users2",
                "GRANT ALL ON mydb.* TO 'u'@'h'",
                "CALL myproc()",
                "LOAD DATA INFILE '/x' INTO TABLE users",
                "CREATE PROCEDURE p() BEGIN SELECT 1; END",
        };
        for (String sql : forbidden) {
            GuardResult r = guard.checkExecute(sql, ds());
            assertFalse(r.allowed, "expected REJECT for: " + sql);
        }
        GuardResult r = guard.checkExecute("DROP TABLE users", ds());
        assertTrue(r.reason.contains("manually"), r.reason);
    }

    @Test
    void replaceRejectedWithAlternative() {
        GuardResult r = guard.checkExecute("REPLACE INTO users (id) VALUES (1)", ds());
        assertFalse(r.allowed);
        assertTrue(r.reason.contains("REPLACE"), r.reason);
    }

    @Test
    void stackedExecuteRejected() {
        rejectExec("INSERT INTO users (name) VALUES ('a'); DROP TABLE users");
    }

    @Test
    void emptyExecuteRejected() {
        rejectExec("");
        rejectExec(null);
    }
}