package org.mavendb.loader;

import java.net.URI;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.mavendb.download.IndexDownloader;

/**
 * Manages application configuration parsing and validation.
 * Handles the database file URLs, batch sizes and thread pool configuration.
 */
class ConfigurationManager {

    /** Logger. */
    private static final Logger LOG = Logger.getLogger(ConfigurationManager.class.getName());

    /* ------- Configuration Property Keys ------- */
    private static final String CONFIG_SQLITE_URL = "org.mavendb.sqlite.url";
    private static final String CONFIG_DUCKDB_URL = "org.mavendb.duckdb.url";
    private static final String CONFIG_INDEX_DIR = "org.mavendb.index.dir";
    private static final String CONFIG_INDEX_URL = "org.mavendb.index.url";

    /* ------- Configuration Defaults ------- */
    protected static final String DATABASE_NAME = "mavendb";
    protected static final String DEFAULT_SQLITE_URL = "jdbc:sqlite:" + DATABASE_NAME + ".sqlite";
    protected static final String DEFAULT_DUCKDB_URL = "jdbc:duckdb:" + DATABASE_NAME + ".duckdb";

    private static final int MIN_BATCH_SIZE = 100;
    private static final int MAX_BATCH_SIZE = 100_000;

    /**
     * Integer settings: property key, default value, and valid range [min, max].
     * A missing, blank, non-numeric or out-of-range value falls back to the default.
     */
    enum IntSetting {
        /** For SQLite, 100k and 50k has similar performance. */
        SQLITE_BATCH_SIZE("org.mavendb.sqlite.batch.size", 100_000, MIN_BATCH_SIZE, MAX_BATCH_SIZE),
        DUCKDB_BATCH_SIZE("org.mavendb.duckdb.batch.size", 100_000, MIN_BATCH_SIZE, MAX_BATCH_SIZE),
        /** Maximum concurrent writer threads (DuckDB; SQLite always uses 1). */
        THREAD_POOL_SIZE("org.mavendb.thread.pool.size", 4, 2, 64);

        final String key;
        final int defaultValue;
        final int min;
        final int max;

        IntSetting(String key, int defaultValue, int min, int max) {
            this.key = key;
            this.defaultValue = defaultValue;
            this.min = min;
            this.max = max;
        }
    }

    private final Properties config;

    protected final Properties sqliteConnectionProps = new Properties();
    protected final Properties duckdbConnectionProps = new Properties();

    /** Parsed and validated integer settings, filled once in the constructor. */
    private final Map<IntSetting, Integer> intSettings = new EnumMap<>(IntSetting.class);


    /**
     * Parse and validate an integer setting from configuration, falling back to its default.
     *
     * @param setting Setting to parse
     * @return Validated value
     */
    private int parseIntSetting(IntSetting setting) {
        String valueStr = config.getProperty(setting.key);
        if (valueStr == null || valueStr.isBlank()) {
            LOG.log(Level.INFO, "{0} not configured, using default: {1}",
                    new Object[]{setting.key, setting.defaultValue});
            return setting.defaultValue;
        }

        try {
            int value = Integer.parseInt(valueStr.trim());
            if (value < setting.min || value > setting.max) {
                LOG.log(Level.WARNING,
                        "{0} value {1} is out of valid range [{2}, {3}], using default: {4}",
                        new Object[]{setting.key, value, setting.min, setting.max, setting.defaultValue});
                return setting.defaultValue;
            }
            LOG.log(Level.INFO, "{0} configured: {1}", new Object[]{setting.key, value});
            return value;
        } catch (NumberFormatException _) {
            LOG.log(Level.WARNING, "{0} configuration invalid: {1}, using default: {2}",
                    new Object[]{setting.key, valueStr, setting.defaultValue});
            return setting.defaultValue;
        }
    }

    /**
     * Constructor.
     *
     * @param config Properties object with configuration values (will be defensively copied)
     */
    public ConfigurationManager(Properties config) {
        // Create a defensive copy to prevent external mutation of configuration
        this.config = new Properties();
        if (config != null) {
            this.config.putAll(config);
        }

        // Initialize SQLite connection properties with performance optimizations
        //
        // 8GB (8589934592) slowdown the write performance significantly, so we use
        // 64MB (64000) and 640MB (64000) has the same performance
        // So we use 64MB to save memory
        sqliteConnectionProps.setProperty("cache_size", "-64000");
        // OFF mode is faster than WAL for single-writer scenarios, but can lead to database corruption on crashes, use with caution
        sqliteConnectionProps.setProperty("journal_mode", "OFF");
        // Enable memory-mapped I/O for faster reads - 1GB (1073741824) and 48GB (51539607552) has the same write performance, while create index is slower for 1GB
        sqliteConnectionProps.setProperty("mmap_size", "1073741824");
        //
        // This is the most important setting for write performance: it controls the size of the database pages.
        // Larger page size can significantly improve write performance for large batch inserts, but it also increases memory usage and can lead to fragmentation.
        // 64KB is a good balance for our use case, as it provides much better performance than the default 4KB without excessive memory usage.
        //
        // Set page size to 64KB for optimal performance: it is faster than the default 4KB for data-refersh.sql: 479 vs 1,311 seconds as of Feb 2026
        // Note: page size must be set before database creation, so it is not configurable at runtime.
        sqliteConnectionProps.setProperty("page_size", "65536");
        // Disable synchronous mode for faster writes (use with caution as it can lead to data loss on crashes)
        sqliteConnectionProps.setProperty("synchronous", "OFF");
        // Increase temp store to memory for faster operations
        sqliteConnectionProps.setProperty("temp_store", "MEMORY");

        // Initialize DuckDB connection properties: DuckDB settings, applied when the database file is opened
        //
        // DuckDB runs in this JVM process, next to the -Xmx heap: cap its memory (default: 80% of the RAM).
        // Aggregates larger than this spill to a temp directory next to the database file.
        duckdbConnectionProps.setProperty("memory_limit", "32GB");

        // Parse and validate all integer settings once
        for (IntSetting setting : IntSetting.values()) {
            this.intSettings.put(setting, parseIntSetting(setting));
        }
   }

    /**
     * Get a validated integer setting.
     *
     * @param setting Setting to get
     * @return Configured value, or its default
     */
    public int getInt(IntSetting setting) {
        return this.intSettings.get(setting);
    }

    /**
     * Get the maximum number of concurrent writer threads.
     *
     * @return Thread pool size
     */
    public int getThreadPoolSize() {
        return getInt(IntSetting.THREAD_POOL_SIZE);
    }

    /**
     * Get SQLite URL from configuration.
     *
     * @return SQLite connection URL
     */
    public String getSqliteUrl() {
        return config.getProperty(CONFIG_SQLITE_URL, DEFAULT_SQLITE_URL);
    }

    /**
     * Get DuckDB URL from configuration.
     *
     * @return DuckDB connection URL
     */
    public String getDuckdbUrl() {
        return config.getProperty(CONFIG_DUCKDB_URL, DEFAULT_DUCKDB_URL);
    }

    /**
     * Folder of the downloaded Maven index, where {@code --download} writes and a load without {@code -f} reads.
     *
     * @return {@code org.mavendb.index.dir}, or {@link IndexDownloader#defaultDir(Path, URI)} of {@link #getIndexUrl()}
     */
    public Path getIndexDir() {
        String dir = config.getProperty(CONFIG_INDEX_DIR);
        return dir == null || dir.isBlank()
            ? IndexDownloader.defaultDir(Path.of(System.getProperty("user.home")), getIndexUrl())
            : Path.of(dir.trim());
    }

    /**
     * Where the Maven index is downloaded from.
     *
     * @return {@code org.mavendb.index.url}, or {@link IndexDownloader#DEFAULT_URL}
     */
    public URI getIndexUrl() {
        String url = config.getProperty(CONFIG_INDEX_URL);
        return url == null || url.isBlank() ? IndexDownloader.DEFAULT_URL : URI.create(url.trim());
    }

    /**
     * Get SQLite batch size from configuration.
     *
     * @return SQLite batch size
     */
    public int getSqliteBatchSize() {
        return getInt(IntSetting.SQLITE_BATCH_SIZE);
    }

    /**
     * Get DuckDB batch size from configuration.
     *
     * @return DuckDB batch size
     */
    public int getDuckdbBatchSize() {
        return getInt(IntSetting.DUCKDB_BATCH_SIZE);
    }
}
