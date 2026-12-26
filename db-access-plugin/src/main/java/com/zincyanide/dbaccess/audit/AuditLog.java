package com.zincyanide.dbaccess.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zincyanide.dbaccess.Main;
import com.zincyanide.dbaccess.config.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.CodeSource;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Append-only JSON-lines audit trail.
 *
 * <p>Default location: the directory the MCP server lives in (jar location, or the
 * classes directory in dev), file {@code audit.log}. Override with config {@code auditLogFile}.
 *
 * <p>Records every execute call (allowed, rejected, failed) and every rejected query.
 * Never records credentials. Audit failures are logged to stderr and never fail a tool call.
 */
public final class AuditLog {

    private static final Logger LOG = LoggerFactory.getLogger(AuditLog.class);

    private final Path file;
    private final ObjectMapper om = new ObjectMapper();

    public AuditLog(Config cfg) {
        Path p;
        if (cfg.auditLogFile != null && !cfg.auditLogFile.trim().isEmpty()) {
            p = Paths.get(cfg.auditLogFile.trim());
        } else {
            p = serverDir().resolve("audit.log");
        }
        this.file = p;
        LOG.info("audit log: {}", p);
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

    public synchronized void write(String tool, String datasource, String sql,
                                   String outcome, String detail) {
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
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
            LOG.warn("audit write failed ({}): {}", file, e.getMessage());
        }
    }
}