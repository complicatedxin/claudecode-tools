package com.zincyanide.dbaccess.audit;

import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.config.ConfigManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuditLogRotationTest {

    @TempDir
    Path temp;

    private AuditLog auditLog(Path file, long maxBytes, int backups) {
        Config cfg = new Config();
        cfg.sourcePath = temp.resolve("config.json").toString();
        cfg.auditLogFile = file.toString();
        cfg.auditLogMaxBytes = maxBytes;
        cfg.auditLogBackups = backups;
        return new AuditLog(new ConfigManager(cfg));
    }

    @Test
    void rotatesAtThresholdAndCapsBackups() throws Exception {
        Path log = temp.resolve("audit.log");
        AuditLog audit = auditLog(log, 400, 2);
        for (int i = 0; i < 10; i++) {
            audit.write("execute", "ds", "INSERT INTO t (x) VALUES (" + i + ")", "ok", "affectedRows=1");
        }
        assertTrue(Files.exists(log), "current log exists");
        assertTrue(Files.exists(temp.resolve("audit.log.1")), "first backup exists");
        assertTrue(Files.exists(temp.resolve("audit.log.2")), "second backup exists");
        assertFalse(Files.exists(temp.resolve("audit.log.3")), "backups capped at 2");
        assertTrue(Files.size(log) < 400, "current log below threshold after rotation");
    }

    @Test
    void noRotationBelowThreshold() throws Exception {
        Path log = temp.resolve("audit.log");
        AuditLog audit = auditLog(log, 1024 * 1024, 3);
        audit.write("execute", "ds", "INSERT INTO t (x) VALUES (1)", "ok", "affectedRows=1");
        assertTrue(Files.exists(log));
        assertFalse(Files.exists(temp.resolve("audit.log.1")));
    }

    @Test
    void hotRelocatedAuditPathApplies() throws Exception {
        // auditLogFile resolved per write: a config swap redirects subsequent entries
        Path logA = temp.resolve("a.log");
        Path logB = temp.resolve("b.log");
        Config cfg = new Config();
        cfg.sourcePath = temp.resolve("config.json").toString();
        cfg.auditLogFile = logA.toString();
        ConfigManager cm = new ConfigManager(cfg);
        AuditLog audit = new AuditLog(cm);
        audit.write("execute", "ds", "INSERT INTO t (x) VALUES (1)", "ok", "affectedRows=1");
        assertTrue(Files.exists(logA));
        // simulate reload pointing elsewhere (fields are public on the live config)
        cm.get().auditLogFile = logB.toString();
        audit.write("execute", "ds", "INSERT INTO t (x) VALUES (2)", "ok", "affectedRows=1");
        assertTrue(Files.exists(logB));
    }
}