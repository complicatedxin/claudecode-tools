package com.zincyanide.dbaccess.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Hot reload must be fail-safe: a broken edit never breaks the running service. */
class ConfigManagerTest {

    @TempDir
    Path temp;

    private static final String ONE_DS =
            "{\"datasources\":[{\"name\":\"d1\",\"host\":\"h\",\"database\":\"db\",\"user\":\"u\",\"password\":\"p\"}]}";
    private static final String TWO_DS =
            "{\"datasources\":[{\"name\":\"d1\",\"host\":\"h\",\"database\":\"db\",\"user\":\"u\",\"password\":\"p\"},"
                    + "{\"name\":\"d2\",\"host\":\"h2\",\"database\":\"db2\",\"user\":\"u\",\"password\":\"p\"}]}";

    private ConfigManager manager(Path file) {
        Config initial = new Config();
        initial.sourcePath = file.toString();
        return new ConfigManager(initial);
    }

    private void write(Path file, String content) throws Exception {
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void missingFileKeepsCurrentConfig() throws Exception {
        Path file = temp.resolve("config.json");
        ConfigManager cm = manager(file);
        Config before = cm.get();
        cm.pollOnce();
        assertSame(before, cm.get());
    }

    @Test
    void validEditReloads() throws Exception {
        Path file = temp.resolve("config.json");
        ConfigManager cm = manager(file);
        write(file, ONE_DS);
        cm.pollOnce();
        assertEquals(1, cm.get().datasources.size());
        assertNull(cm.lastReloadError());
        assertNotNull(cm.lastReloadTime());
    }

    @Test
    void brokenEditKeepsPreviousAndReportsError() throws Exception {
        Path file = temp.resolve("config.json");
        ConfigManager cm = manager(file);
        write(file, ONE_DS);
        cm.pollOnce();
        Config healthy = cm.get();

        write(file, "{ this is not valid JSON");
        cm.pollOnce();
        assertSame(healthy, cm.get());                       // still serving old config
        assertNotNull(cm.lastReloadError());                 // error visible
        assertEquals(1, cm.get().datasources.size());
    }

    @Test
    void fixingTheFileAutoRecovers() throws Exception {
        Path file = temp.resolve("config.json");
        ConfigManager cm = manager(file);
        write(file, ONE_DS);
        cm.pollOnce();
        write(file, "{ broken");
        cm.pollOnce();
        assertNotNull(cm.lastReloadError());

        write(file, TWO_DS);
        cm.pollOnce();
        assertNull(cm.lastReloadError());
        assertEquals(2, cm.get().datasources.size());
    }

    @Test
    void unknownKeyIsRejectedAndKeepsPrevious() throws Exception {
        Path file = temp.resolve("config.json");
        ConfigManager cm = manager(file);
        write(file, ONE_DS);
        cm.pollOnce();
        Config healthy = cm.get();

        write(file, "{\"defaults\":{\"defaultLimit\":5}}"); // typo'd key
        cm.pollOnce();
        assertSame(healthy, cm.get());
        assertNotNull(cm.lastReloadError());
    }

    @Test
    void unchangedFileDoesNotReload() throws Exception {
        Path file = temp.resolve("config.json");
        ConfigManager cm = manager(file);
        write(file, ONE_DS);
        cm.pollOnce();
        Config first = cm.get();
        cm.pollOnce();
        assertSame(first, cm.get());
    }
}