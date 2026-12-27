package com.zincyanide.dbaccess.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zincyanide.dbaccess.Main;
import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.config.ConfigManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.CodeSource;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Append-only JSON-lines audit trail with size-based rotation.
 *
 * <p>Default location: the directory the MCP server lives in (jar location, or the
 * classes directory in dev), file {@code audit.log}. Override with config
 * {@code auditLogFile} — resolved on every write, so config hot-reload applies.
 *
 * <p>Rotation: when the file reaches {@code auditLogMaxBytes} (default 5MB), it is
 * shifted to audit.log.1 .. audit.log.{@code auditLogBackups} (default 3); the oldest
 * backup is deleted.
 *
 * <p>Records every execute/execute_batch call (allowed, rejected, failed) and every
 * rejected query. Never records credentials. Audit failures are logged to stderr and
 * never fail a tool call.
 */
public final class AuditLog {

    private static final Logger LOG = LoggerFactory.getLogger(AuditLog.class);

    private final ConfigManager cm;
    private final ObjectMapper om = new ObjectMapper();

    public AuditLog(ConfigManager cm) {
        this.cm = cm;
        LOG.info("audit log: {} (rotation at {} bytes, {} backups)",
                resolveFile(), cm.get().auditLogMaxBytes, cm.get().auditLogBackups);
    }

    /** Directory of the running server code (jar parent, or classes dir in dev). */
    static Path serverDir() {
        try {
            CodeSource cs = Main.class.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                Path code = Paths.get(cs.getLocation().toURI());
                return Files.isDirectory(code) ? code : code.getParent();
            }
        } catch (Exception e) {
            LOG.warn("cannot locate server directory, falling back to cwd: {}", e.getMessage());
        }
        return Paths.get(System.getProperty("user.dir"));
    }

    private Path resolveFile() {
        Config cfg = cm.get();
        if (cfg.auditLogFile != null && !cfg.auditLogFile.trim().isEmpty()) {
            return Paths.get(cfg.auditLogFile.trim());
        }
        return serverDir().resolve("audit.log");
    }

    public synchronized void write(String tool, String datasource, String sql,
                                   String outcome, String detail) {
        try {
            Config cfg = cm.get();
            Path file = resolveFile();
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            rotateIfNeeded(file, cfg.auditLogMaxBytes, cfg.auditLogBackups);
            Map<String, Object> entry = new LinkedHashMap<String, Object>();
            entry.put("ts", Instant.now().toString());
            entry.put("tool", tool);
            entry.put("datasource", datasource);
            entry.put("sql", sql);
            entry.put("outcome", outcome);
            entry.put("detail", detail);
            String line = om.writeValueAsString(entry) + System.lineSeparator();
            Files.write(file, line.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            LOG.warn("audit write failed: {}", e.getMessage());
        }
    }

    private static void rotateIfNeeded(Path file, long maxBytes, int backups) throws IOException {
        if (!Files.exists(file) || Files.size(file) < maxBytes) {
            return;
        }
        Files.deleteIfExists(suffixed(file, backups));
        for (int i = backups - 1; i >= 1; i--) {
            Path from = suffixed(file, i);
            if (Files.exists(from)) {
                Files.move(from, suffixed(file, i + 1), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        Files.move(file, suffixed(file, 1), StandardCopyOption.REPLACE_EXISTING);
    }

    private static Path suffixed(Path file, int n) {
        return file.resolveSibling(file.getFileName().toString() + "." + n);
    }
}