package org.evochora.datapipeline.resources.analytics;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The settings every analytics store needs, for the tests that build one: the values
 * {@code reference.conf} gives, and a temporary directory of the test's own.
 * <p>
 * A store reads its settings strictly, so a test gives all of them; one that is about a single
 * setting replaces or removes it in the returned map.
 */
public final class AnalyticsStoreSettings {

    private AnalyticsStoreSettings() {
        // Utility class
    }

    /**
     * Returns the settings {@link AbstractAnalyticsResource} reads, as a map the test may change.
     *
     * @param tempDirectory The store's temporary directory
     * @return The settings
     */
    public static Map<String, Object> common(Path tempDirectory) {
        Map<String, Object> settings = new HashMap<>();
        settings.put("memory-limit", "256MB");
        settings.put("max-concurrent-reads", 10);
        settings.put("threads", 1);
        settings.put("metrics-window-seconds", 30);
        settings.put("max-retries", 9);
        settings.put("retry-backoff-ms", 5);
        settings.put("temp-directory", tempDirectory.toString());
        return settings;
    }

    /**
     * Returns the settings of a {@link DuckDbAnalyticsResource}.
     *
     * @param database      The database, a file path or {@link DuckDbAnalyticsResource#IN_MEMORY}
     * @param tempDirectory The store's temporary directory
     * @return The settings
     */
    public static Map<String, Object> duckDb(String database, Path tempDirectory) {
        Map<String, Object> settings = common(tempDirectory);
        settings.put("database", database);
        return settings;
    }

    /**
     * Returns the settings of a {@link ParquetFilesAnalyticsResource}.
     *
     * @param rootDirectory The directory of the runs
     * @param tempDirectory The store's temporary directory
     * @return The settings
     */
    public static Map<String, Object> parquetFiles(Path rootDirectory, Path tempDirectory) {
        Map<String, Object> settings = common(tempDirectory);
        settings.put("root-directory", rootDirectory.toString());
        settings.put("folder-structure", Map.of("levels", List.of(100_000_000L, 100_000L)));
        return settings;
    }
}
