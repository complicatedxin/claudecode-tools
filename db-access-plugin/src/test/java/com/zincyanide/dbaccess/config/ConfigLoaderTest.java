package com.zincyanide.dbaccess.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigLoaderTest {

    @Test
    void expandPlainValueUntouched() {
        assertEquals("abc", ConfigLoader.expand("abc"));
        assertNull(ConfigLoader.expand(null));
    }

    @Test
    void expandExistingEnvVar() {
        // PATH exists on every supported platform
        String expanded = ConfigLoader.expand("x:${PATH}:y");
        assertNotNull(expanded);
        assertTrue(expanded.startsWith("x:"), expanded);
        assertTrue(expanded.endsWith(":y"), expanded);
        assertTrue(expanded.length() > 4);
    }

    @Test
    void expandMissingEnvVarThrowsNamingIt() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ConfigLoader.expand("${DB_ACCESS_NO_SUCH_VAR_12345}"));
        assertTrue(e.getMessage().contains("DB_ACCESS_NO_SUCH_VAR_12345"));
    }

    @Test
    void jsonMappingDefaults() throws Exception {
        String json = "{\"datasources\":[{\"name\":\"d\",\"host\":\"h\",\"database\":\"db\","
                + "\"user\":\"u\",\"password\":\"p\"}]}";
        Config cfg = new ObjectMapper().readValue(json, Config.class);
        assertEquals(20, cfg.defaults.defaultQueryLimit);
        assertEquals(1000, cfg.defaults.maxQueryRows);
        assertEquals(30, cfg.defaults.queryTimeoutSeconds);
        assertEquals(2000, cfg.defaults.maxCellContentLength);
        Config.Datasource ds = cfg.datasources.get(0);
        assertTrue(ds.read);
        assertTrue(ds.write);
        assertEquals("mysql", ds.type);
        assertEquals(3306, ds.port);
    }

    @Test
    void unknownKeyRejected() {
        // typo protection: 'defaultLimit' (old name) must NOT be silently ignored
        String json = "{\"defaults\":{\"defaultLimit\":5}}";
        assertThrows(Exception.class, () -> new ObjectMapper().readValue(json, Config.class));
    }
}