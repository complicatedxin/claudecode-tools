package com.zincyanide.dbaccess;

import com.zincyanide.dbaccess.audit.AuditLog;
import com.zincyanide.dbaccess.config.Config;
import com.zincyanide.dbaccess.config.ConfigLoader;
import com.zincyanide.dbaccess.config.ConfigManager;
import com.zincyanide.dbaccess.db.DataSourceManager;
import com.zincyanide.dbaccess.mcp.Tools;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;

/**
 * Entry point of the db-access MCP server (stdio transport).
 *
 * <p>stdio discipline: stdout carries ONLY JSON-RPC; all logging goes to stderr
 * (slf4j-simple defaults to System.err, forced here as well).
 *
 * <p>The process stays alive until stdin reaches EOF (client disconnected),
 * then shuts down gracefully.
 */
public final class Main {

    private static final Logger LOG = LoggerFactory.getLogger(Main.class);

    private static final String INSTRUCTIONS =
            "Guarded database access for code agents (MySQL / PostgreSQL / SQLite / SQL Server). "
                    + "Workflow: list_datasources -> list_tables / describe_table -> assemble SQL "
                    + "in the datasource's dialect -> query (reads), execute (single write) or "
                    + "execute_batch (atomic multi-statement write); writes are user-confirmed. "
                    + "query auto-caps rows (LIMIT 20; SQL Server uses TOP/OFFSET-FETCH). Writes "
                    + "accept INSERT/UPDATE/DELETE only; UPDATE/DELETE need a real WHERE; DDL must "
                    + "be run by the user manually. Config hot-reloads within seconds. Never retry "
                    + "a rejected statement unchanged — read the rejection reason.";

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("org.slf4j.simpleLogger.logFile", "System.err");
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "info");

        Config cfg = ConfigLoader.load();
        if (cfg.loadError != null) {
            LOG.warn("config problem: {}", cfg.loadError);
        }
        final ConfigManager cm = new ConfigManager(cfg);
        final DataSourceManager dsm = new DataSourceManager();
        cm.onChange(dsm::reconcile);
        AuditLog audit = new AuditLog(cm);

        // Signal EOF on stdin so the process exits when the client disconnects.
        final CountDownLatch eof = new CountDownLatch(1);
        InputStream stdin = new FilterInputStream(System.in) {
            @Override
            public int read() throws IOException {
                int b = super.read();
                if (b < 0) {
                    eof.countDown();
                }
                return b;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                if (n < 0) {
                    eof.countDown();
                }
                return n;
            }
        };

        McpJsonMapper mapper = McpJsonDefaults.getMapper();
        StdioServerTransportProvider transport = new StdioServerTransportProvider(mapper, stdin, System.out);

        McpServer.SyncSpecification<?> spec = McpServer.sync(transport)
                .serverInfo("db-access-claudecode", "0.2.0")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(true).logging().build())
                .instructions(INSTRUCTIONS);
        new Tools(cm, dsm, audit, mapper).registerAll(spec);
        final McpSyncServer server = spec.build();
        cm.start();

        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override
            public void run() {
                cm.stop();
                server.closeGracefully();
                dsm.close();
            }
        }));

        LOG.info("db-access MCP server started (datasources: {})", cfg.datasources.size());
        eof.await();
        cm.stop();
        server.closeGracefully();
        dsm.close();
    }
}