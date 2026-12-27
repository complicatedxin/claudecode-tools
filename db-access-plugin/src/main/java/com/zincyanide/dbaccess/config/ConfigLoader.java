package com.zincyanide.dbaccess.config;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loads config from $DB_ACCESS_CONFIG or ~/.db-access/config.json.
 *
 * <p>Fail-soft: a missing/broken config or a misconfigured datasource never crashes the
 * server; the problem is reported through the tools so the agent can tell the user.
 * Unknown JSON keys are rejected (protects against silently-ignored typos).
 */
public final class ConfigLoader {

    private static final Pattern ENV_REF = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}");

    private ConfigLoader() {
    }

    public static Config load() {
        String path = System.getenv("DB_ACCESS_CONFIG");
        if (path == null || path.trim().isEmpty()) {
            path = System.getProperty("user.home") + File.separator + ".claudecode-tools"
                    + File.separator + ".db-access" + File.separator + "config.json";
        }
        return load(path);
    }

    /** Loads from an explicit path (used by hot reload). Never throws; problems go to loadError. */
    public static Config load(String path) {
        Config cfg = new Config();
        cfg.sourcePath = path;

        File f = new File(path);
        if (!f.isFile()) {
            cfg.loadError = "Config file not found: " + path
                    + " — create it (see config.example.json in the plugin) or set DB_ACCESS_CONFIG.";
            return cfg;
        }
        try {
            ObjectMapper om = new ObjectMapper(); // FAIL_ON_UNKNOWN_PROPERTIES is on by default
            cfg = om.readValue(f, Config.class);
            cfg.sourcePath = path;
        } catch (Exception e) {
            cfg.loadError = "Config parse failed (" + path + "): " + e.getMessage();
            return cfg;
        }

        if (cfg.defaults.maxBatchStatements < 1) {
            cfg.loadError = "defaults.maxBatchStatements must be >= 1";
            return cfg;
        }
        if (cfg.auditLogMaxBytes < 1 || cfg.auditLogBackups < 1) {
            cfg.loadError = "auditLogMaxBytes and auditLogBackups must be >= 1";
            return cfg;
        }

        Set<String> seenNames = new HashSet<String>();
        for (Config.Datasource ds : cfg.datasources) {
            validate(ds, cfg.defaults, seenNames);
        }
        return cfg;
    }

    private static void validate(Config.Datasource ds, Config.Defaults def, Set<String> seenNames) {
        List<String> errors = new ArrayList<String>();

        // Expand ${ENV_VAR} references in connection fields.
        try {
            ds.host = expand(ds.host);
            ds.database = expand(ds.database);
            ds.file = expand(ds.file);
            ds.schema = expand(ds.schema);
            ds.user = expand(ds.user);
            ds.password = expand(ds.password);
            for (Map.Entry<String, String> e : ds.params.entrySet()) {
                e.setValue(expand(e.getValue()));
            }
        } catch (IllegalArgumentException e) {
            errors.add(e.getMessage());
        }

        if (ds.name == null || ds.name.trim().isEmpty()) {
            errors.add("datasource 'name' is required");
        } else if (!seenNames.add(ds.name)) {
            errors.add("duplicate datasource name '" + ds.name + "'");
        }
        boolean sqlite = "sqlite".equalsIgnoreCase(ds.type);
        if (com.zincyanide.dbaccess.db.Dialects.forType(ds.type) == null) {
            errors.add("unsupported type '" + ds.type + "' (supported: mysql, postgresql, sqlite, sqlserver)");
        }
        if (sqlite) {
            if (isBlank(ds.file)) {
                errors.add("'file' is required for sqlite (path or :memory:)");
            }
        } else {
            if (isBlank(ds.host)) {
                errors.add("'host' is required");
            }
            if (isBlank(ds.database)) {
                errors.add("'database' is required");
            }
            if (isBlank(ds.user)) {
                errors.add("'user' is required");
            }
            if (ds.password == null) {
                errors.add("'password' is required (use \"\" for empty, or ${ENV_VAR})");
            }
            if (ds.port < 1 || ds.port > 65535) {
                errors.add("'port' out of range: " + ds.port);
            }
        }
        if (ds.schema != null && ds.schema.trim().isEmpty()) {
            ds.schema = null;
        }

        int defaultQueryLimit = pick(ds.defaultQueryLimit, def.defaultQueryLimit);
        int maxQueryRows = pick(ds.maxQueryRows, def.maxQueryRows);
        int queryTimeoutSeconds = pick(ds.queryTimeoutSeconds, def.queryTimeoutSeconds);
        int maxCellContentLength = pick(ds.maxCellContentLength, def.maxCellContentLength);
        if (defaultQueryLimit < 1 || maxQueryRows < 1 || queryTimeoutSeconds < 1 || maxCellContentLength < 1) {
            errors.add("defaultQueryLimit/maxQueryRows/queryTimeoutSeconds/maxCellContentLength must be >= 1");
        }
        if (defaultQueryLimit > maxQueryRows) {
            errors.add("defaultQueryLimit (" + defaultQueryLimit + ") must not exceed maxQueryRows (" + maxQueryRows + ")");
        }
        ds.effective = new Config.EffectiveSettings(defaultQueryLimit, maxQueryRows,
                queryTimeoutSeconds, maxCellContentLength);

        ds.configError = errors.isEmpty() ? null : join(errors);
    }

    private static int pick(Integer override, int fallback) {
        return override != null ? override.intValue() : fallback;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String join(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                sb.append("; ");
            }
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    /** Replaces ${VAR} with environment values; throws (naming the variable) when unset. */
    static String expand(String value) {
        if (value == null) {
            return null;
        }
        Matcher m = ENV_REF.matcher(value);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String var = m.group(1);
            String val = System.getenv(var);
            if (val == null) {
                throw new IllegalArgumentException("environment variable '" + var + "' is not set");
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(val));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}