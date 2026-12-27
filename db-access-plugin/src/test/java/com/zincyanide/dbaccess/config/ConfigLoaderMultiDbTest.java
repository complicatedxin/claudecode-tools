package com.zincyanide.dbaccess.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Type-aware config validation for the multi-database model. */
class ConfigLoaderMultiDbTest {

    @TempDir
    Path temp;

    private Config load(String json) throws Exception {
        Path f = temp.resolve("config.json");
        Files.write(f, json.getBytes(StandardCharsets.UTF_8));
        return ConfigLoader.load(f.toString());
    }

    @Test
    void sqliteNeedsOnlyFile() throws Exception {
        Config cfg = load("{\"datasources\":[{\"name\":\"lite\",\"type\":\"sqlite\",\"file\":\"/tmp/a.db\"}]}");
        assertNull(cfg.loadError);
        Config.Datasource ds = cfg.datasources.get(0);
        assertNull(ds.configError);
        assertTrue(ds.read && ds.write);
        assertNotNull(ds.effective);
    }

    @Test
    void sqliteWithoutFileRejected() throws Exception {
        Config cfg = load("{\"datasources\":[{\"name\":\"lite\",\"type\":\"sqlite\"}]}");
        assertNotNull(cfg.datasources.get(0).configError);
        assertTrue(cfg.datasources.get(0).configError.contains("file"));
    }

    @Test
    void sqliteMemoryAllowed() throws Exception {
        Config cfg = load("{\"datasources\":[{\"name\":\"mem\",\"type\":\"sqlite\",\"file\":\":memory:\"}]}");
        assertNull(cfg.datasources.get(0).configError);
    }

    @Test
    void pgWithSchema() throws Exception {
        Config cfg = load("{\"datasources\":[{\"name\":\"pg\",\"type\":\"postgresql\",\"host\":\"h\","
                + "\"database\":\"db\",\"user\":\"u\",\"password\":\"p\",\"schema\":\"app\"}]}");
        Config.Datasource ds = cfg.datasources.get(0);
        assertNull(ds.configError);
        assertEquals("app", ds.schema);
    }

    @Test
    void mssqlAliasAccepted() throws Exception {
        Config cfg = load("{\"datasources\":[{\"name\":\"ms\",\"type\":\"mssql\",\"host\":\"h\","
                + "\"database\":\"db\",\"user\":\"u\",\"password\":\"p\"}]}");
        assertNull(cfg.datasources.get(0).configError);
    }

    @Test
    void unknownTypeRejected() throws Exception {
        Config cfg = load("{\"datasources\":[{\"name\":\"x\",\"type\":\"oracle\",\"host\":\"h\","
                + "\"database\":\"db\",\"user\":\"u\",\"password\":\"p\"}]}");
        assertNotNull(cfg.datasources.get(0).configError);
        assertTrue(cfg.datasources.get(0).configError.contains("unsupported type"));
    }

    @Test
    void serverTypeStillRequiresConnectionFields() throws Exception {
        Config cfg = load("{\"datasources\":[{\"name\":\"pg\",\"type\":\"postgresql\"}]}");
        String err = cfg.datasources.get(0).configError;
        assertNotNull(err);
        assertTrue(err.contains("host") && err.contains("user") && err.contains("password"), err);
    }

    @Test
    void blankSchemaNormalizedToNull() throws Exception {
        Config cfg = load("{\"datasources\":[{\"name\":\"pg\",\"type\":\"pg\",\"host\":\"h\","
                + "\"database\":\"db\",\"user\":\"u\",\"password\":\"p\",\"schema\":\"  \"}]}");
        assertNull(cfg.datasources.get(0).schema);
    }

    @Test
    void newDefaultsKeysParsed() throws Exception {
        ObjectMapper om = new ObjectMapper();
        Config cfg = om.readValue("{\"defaults\":{\"maxBatchStatements\":10},"
                + "\"auditLogMaxBytes\":1024,\"auditLogBackups\":2}", Config.class);
        assertEquals(10, cfg.defaults.maxBatchStatements);
        assertEquals(1024, cfg.auditLogMaxBytes);
        assertEquals(2, cfg.auditLogBackups);
    }
}