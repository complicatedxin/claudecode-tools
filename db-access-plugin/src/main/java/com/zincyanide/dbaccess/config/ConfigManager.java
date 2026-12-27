package com.zincyanide.dbaccess.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Holds the live config and hot-reloads it when the file changes.
 *
 * <p>Fail-safe by design: a broken edit (bad JSON, unknown keys, half-written file)
 * NEVER breaks the running service — the previous config stays in effect, the error
 * is recorded (visible via list_datasources configStatus) and retried on every poll,
 * so fixing the file auto-recovers without any manual action. A transiently missing
 * file (editors that save via delete+recreate) is treated as "not changed yet".
 *
 * <p>Change detection: one daemon thread stats the file every 5s (mtime+size).
 * No network, no WatchService edge cases.
 */
public final class ConfigManager {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigManager.class);
    private static final long POLL_INTERVAL_MS = 5000;

    private volatile Config current;
    private volatile String lastReloadError;
    private volatile Instant lastReloadTime;

    private final Path file;
    private long lastMtime = -1;
    private long lastSize = -1;

    private final List<Consumer<Config>> listeners = new CopyOnWriteArrayList<Consumer<Config>>();
    private Thread poller;

    public ConfigManager(Config initial) {
        this.current = initial;
        this.file = Paths.get(initial.sourcePath);
        this.lastReloadTime = Instant.now();
        this.lastReloadError = initial.loadError; // initial problem stays visible until fixed
        snapshot();
    }

    public Config get() {
        return current;
    }

    /** Last reload problem; null when the live config is healthy. */
    public String lastReloadError() {
        return lastReloadError;
    }

    /** Last time a config was successfully loaded (initial load counts). */
    public Instant lastReloadTime() {
        return lastReloadTime;
    }

    public void onChange(Consumer<Config> listener) {
        listeners.add(listener);
    }

    public void start() {
        poller = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!Thread.currentThread().isInterrupted()) {
                    try {
                        Thread.sleep(POLL_INTERVAL_MS);
                        pollOnce();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Exception e) {
                        LOG.warn("config poll error: {}", e.getMessage());
                    }
                }
            }
        }, "db-access-config-poller");
        poller.setDaemon(true);
        poller.start();
    }

    public void stop() {
        if (poller != null) {
            poller.interrupt();
        }
    }

    /** One detection+reload cycle. Package-private for tests. */
    void pollOnce() {
        long mtime;
        long size;
        try {
            BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class);
            mtime = a.lastModifiedTime().toMillis();
            size = a.size();
        } catch (NoSuchFileException e) {
            return; // transient disappearance: keep serving the current config
        } catch (IOException e) {
            LOG.warn("cannot stat config file {}: {}", file, e.getMessage());
            return;
        }
        if (mtime == lastMtime && size == lastSize) {
            return;
        }
        Config next = ConfigLoader.load(file.toString());
        if (next.loadError != null) {
            // Keep the previous config; do NOT advance the snapshot so every poll
            // retries until the file is fixed (covers half-written saves too).
            lastReloadError = next.loadError;
            LOG.warn("config reload failed, keeping previous config: {}", next.loadError);
            return;
        }
        current = next;
        lastReloadError = null;
        lastReloadTime = Instant.now();
        lastMtime = mtime;
        lastSize = size;
        LOG.info("config reloaded ({} datasources)", next.datasources.size());
        for (Consumer<Config> l : listeners) {
            try {
                l.accept(next);
            } catch (Exception e) {
                LOG.warn("config change listener failed: {}", e.getMessage());
            }
        }
    }

    private void snapshot() {
        try {
            BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class);
            lastMtime = a.lastModifiedTime().toMillis();
            lastSize = a.size();
        } catch (IOException e) {
            lastMtime = -1;
            lastSize = -1;
        }
    }
}