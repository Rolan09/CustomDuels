package com.customduels.storage;

import com.customduels.CustomDuels;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.io.File;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages the SQLite database connection pool via HikariCP.
 *
 * <h3>Why HikariCP for SQLite?</h3>
 * SQLite is technically single-writer, but using a pool with a size of
 * 1–2 still helps by (a) pre-validating the connection, (b) providing
 * clean try-with-resources semantics via {@link #getConnection()},
 * and (c) allowing future migration to a multi-connection backend
 * (PostgreSQL, MariaDB) with minimal code changes.
 *
 * <h3>Thread safety</h3>
 * All heavy database operations (INSERT, UPDATE, SELECT with joins)
 * must be executed on an async thread via the Bukkit scheduler:
 * <pre>{@code
 * plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
 *     try (Connection conn = db.getConnection()) {
 *         // ... heavy query
 *     }
 *     // Sync result back to main thread if needed:
 *     plugin.getServer().getScheduler().runTask(plugin, () -> { ... });
 * });
 * }</pre>
 *
 * <h3>Schema</h3>
 * Table creation is handled in {@link com.customduels.storage.PlayerRepository}
 * (Step 2) to keep this class focused on connection management only.
 */
public final class DatabaseManager {

    private final CustomDuels plugin;
    private HikariDataSource dataSource;

    /**
     * Dedicated thread pool for database operations.
     * Isolated from the ForkJoinPool to prevent blocking shared async threads.
     * Pool size = 2 matches HikariCP's maximumPoolSize.
     */
    private ExecutorService dbExecutor;

    // ── Constructor ───────────────────────────────────────────────

    public DatabaseManager(final CustomDuels plugin) {
        this.plugin = plugin;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Lifecycle
    // ═══════════════════════════════════════════════════════════════

    /**
     * Initialises the HikariCP connection pool pointing at
     * {@code plugins/CustomDuels/database.db}.
     *
     * <p>Called once from {@link CustomDuels#onEnable()}.
     *
     * @throws SQLException if the pool cannot establish an initial connection.
     */
    public void initialize() throws SQLException {
        // Ensure the plugin data folder exists
        final File dataFolder = plugin.getDataFolder();
        if (!dataFolder.exists() && !dataFolder.mkdirs()) {
            throw new SQLException("Cannot create plugin data folder: " + dataFolder.getAbsolutePath());
        }

        final File dbFile = new File(dataFolder, "database.db");

        final HikariConfig hikari = new HikariConfig();

        // ── Connection URL ────────────────────────────────────────
        hikari.setPoolName("CustomDuels-SQLite");
        hikari.setDriverClassName("org.sqlite.JDBC");
        hikari.setJdbcUrl("jdbc:sqlite:" + dbFile.getAbsolutePath());

        // ── Pool sizing ───────────────────────────────────────────
        // SQLite supports one writer at a time; two connections are enough
        // to overlap reads and one async write without a bottleneck.
        hikari.setMaximumPoolSize(2);
        hikari.setMinimumIdle(1);

        // ── Timeouts (ms) ─────────────────────────────────────────
        hikari.setConnectionTimeout(20_000);   // fail-fast on startup
        hikari.setIdleTimeout(300_000);        // 5 min idle → evict
        hikari.setMaxLifetime(1_800_000);      // 30 min hard lifetime

        // ── SQLite performance tweaks ─────────────────────────────
        // WAL mode: concurrent reads while a write is in progress
        hikari.addDataSourceProperty("journal_mode", "WAL");
        // Synchronous=NORMAL: safe for WAL, faster than FULL
        hikari.addDataSourceProperty("synchronous",  "NORMAL");
        // Increase page cache size (pages × 4 KB = ~8 MB)
        hikari.addDataSourceProperty("cache_size",   "-8000");
        // Keep temp tables in memory
        hikari.addDataSourceProperty("temp_store",   "MEMORY");
        // Enable foreign keys
        hikari.addDataSourceProperty("foreign_keys", "ON");

        // ── Validation ────────────────────────────────────────────
        hikari.setConnectionTestQuery("SELECT 1");
        hikari.setInitializationFailTimeout(1); // fail fast if DB is locked

        this.dataSource = new HikariDataSource(hikari);

        // Dedicated thread pool — size mirrors the connection pool
        final AtomicInteger counter = new AtomicInteger(1);
        this.dbExecutor = Executors.newFixedThreadPool(2, runnable -> {
            final Thread thread = new Thread(runnable,
                    "CustomDuels-DB-" + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        });

        plugin.getLogger().info("Database connection pool initialized. File: " + dbFile.getName());
    }

    /**
     * Closes the connection pool, releasing all JDBC resources.
     * Safe to call even if {@link #initialize()} was never called.
     */
    public void close() {
        if (dbExecutor != null) {
            dbExecutor.shutdown();
            try {
                if (!dbExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    dbExecutor.shutdownNow();
                }
            } catch (final InterruptedException e) {
                dbExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
            plugin.getLogger().info("Database connection pool closed.");
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  Connection vending
    // ═══════════════════════════════════════════════════════════════

    /**
     * Borrows a {@link Connection} from the pool.
     *
     * <p><strong>Always</strong> use this inside a try-with-resources block
     * so the connection is returned to the pool when the block exits:
     * <pre>{@code
     * try (Connection conn = db.getConnection();
     *      PreparedStatement ps = conn.prepareStatement("SELECT ...")) {
     *     // ...
     * }
     * }</pre>
     *
     * @return an active JDBC connection
     * @throws SQLException if the pool is not initialised or the borrow times out
     */
    public Connection getConnection() throws SQLException {
        if (dataSource == null || dataSource.isClosed()) {
            throw new SQLException("Connection pool is not initialised or has been shut down.");
        }
        return dataSource.getConnection();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Status
    // ═══════════════════════════════════════════════════════════════

    /** Returns {@code true} when the pool is open and ready to vend connections. */
    public boolean isReady() {
        return dataSource != null && !dataSource.isClosed();
    }

    /**
     * Returns the dedicated async {@link Executor} for database operations.
     * All {@link java.util.concurrent.CompletableFuture}-based async calls in
     * {@link com.customduels.storage.PlayerRepository} use this executor,
     * keeping DB threads isolated from the common ForkJoinPool.
     */
    public Executor getDbExecutor() {
        return dbExecutor;
    }
}
