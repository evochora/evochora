package org.evochora.datapipeline.resources.analytics;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The options every analytics store needs, for the tests that build one: the values
 * {@code reference.conf} gives, and a temporary directory of the test's own.
 * <p>
 * A store reads its options strictly, so a test gives all of them; one that is about a single
 * option replaces or removes it in the returned map.
 */
public final class AnalyticsStoreOptions {

    private AnalyticsStoreOptions() {
        // Utility class
    }

    /**
     * Returns the options {@link AbstractAnalyticsResource} reads, as a map the test may change.
     *
     * @param tempDirectory The store's temporary directory
     * @return The options
     */
    public static Map<String, Object> common(Path tempDirectory) {
        Map<String, Object> options = new HashMap<>();
        options.put("memoryLimit", "256MB");
        options.put("maxConcurrentReads", 10);
        options.put("threads", 1);
        options.put("metricsWindowSeconds", 30);
        options.put("maxRetries", 9);
        options.put("retryBackoffMs", 5);
        options.put("tempDirectory", tempDirectory.toString());
        return options;
    }

    /**
     * Returns the options of a {@link DuckDbAnalyticsResource}.
     *
     * @param database      The database, a file path or {@link DuckDbAnalyticsResource#IN_MEMORY}
     * @param tempDirectory The store's temporary directory
     * @return The options
     */
    public static Map<String, Object> duckDb(String database, Path tempDirectory) {
        Map<String, Object> options = common(tempDirectory);
        options.put("database", database);
        return options;
    }

    /**
     * Returns the options of a {@link ParquetFilesAnalyticsResource}.
     *
     * @param rootDirectory The directory of the runs
     * @param tempDirectory The store's temporary directory
     * @return The options
     */
    public static Map<String, Object> parquetFiles(Path rootDirectory, Path tempDirectory) {
        Map<String, Object> options = common(tempDirectory);
        options.put("rootDirectory", rootDirectory.toString());
        options.put("folderStructure", Map.of("levels", List.of(100_000_000L, 100_000L)));
        return options;
    }
}
