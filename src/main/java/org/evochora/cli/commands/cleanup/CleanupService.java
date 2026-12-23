package org.evochora.cli.commands.cleanup;

import java.io.PrintWriter;
import java.nio.file.FileSystems;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.datapipeline.api.resources.IRunCleanup;
import org.evochora.datapipeline.api.resources.ResourceBuildException;
import org.evochora.datapipeline.api.resources.ResourceDefinition;

import com.typesafe.config.Config;

/**
 * Orchestrates cleanup of simulation runs across storage, database, topics and analytics.
 * <p>
 * Uses glob patterns to determine which runs to keep or delete. The storage and the analytics
 * resources are built from their definitions, and only when their area is cleaned; each removes a
 * run itself ({@link IRunCleanup}).
 */
public class CleanupService {

    /** The area of the output the storage belongs to. */
    private static final String STORAGE_AREA = "Storage";

    private final ResourceDefinition storage;
    private final String storageOrigin;
    private final DatabaseCleaner databaseCleaner;
    private final TopicCleaner topicCleaner;
    private final List<ResourceDefinition> definitions;

    /**
     * Statistics for a single cleanup area.
     *
     * @param kept number of items kept
     * @param deleted number of items deleted/to delete
     */
    public record AreaStats(int kept, int deleted) {}

    /**
     * Result of a cleanup operation with per-area statistics.
     *
     * @param storage storage statistics (null if not processed)
     * @param database database schema statistics (null if not processed)
     * @param topics topic queue statistics (null if not processed)
     * @param analytics statistics of each analytics resource, by its name, in the order of the
     *                  configuration (null if not processed; empty where none is configured)
     */
    public record CleanupResult(
        AreaStats storage,
        AreaStats database,
        AreaStats topics,
        Map<String, AreaStats> analytics
    ) {}

    /**
     * Creates a new CleanupService.
     *
     * @param resources the definitions of the resources of the pipeline, keyed by their names, as they
     *                  stand; the database cleaner finds the directory of the chunks of the index
     *                  database there
     * @param definitions the same definitions, read; the analytics resources among them are cleaned
     * @param storage the definition of the storage whose runs are listed and deleted; it is built
     *                only when the storage is cleaned
     * @param storageOrigin where the name of the storage comes from, such as {@code Command 'cleanup',
     *                      setting 'storage'}, which stands before the message of a storage that
     *                      cannot be built
     * @param dataDirectory the directory in which the topics of the runs lie
     * @param database the block of the database whose runs are listed and deleted, with
     *                 {@code jdbcUrl}, {@code username} and {@code password}
     */
    public CleanupService(Config resources, List<ResourceDefinition> definitions, ResourceDefinition storage,
                          String storageOrigin, String dataDirectory, Config database) {
        this.storage = storage;
        this.storageOrigin = storageOrigin;
        this.databaseCleaner = new DatabaseCleaner(database, resources);
        this.topicCleaner = new TopicCleaner(dataDirectory);
        this.definitions = definitions;
    }

    /**
     * Performs the cleanup operation.
     *
     * @param pattern glob pattern for matching run IDs
     * @param keepMode if true, keep matching runs; if false, delete matching runs
     * @param doStorage whether to clean storage
     * @param doDatabase whether to clean database
     * @param doTopics whether to clean topics
     * @param doAnalytics whether to clean analytics
     * @param force if true, execute deletion; if false, dry-run only
     * @param out output writer for progress information
     * @return cleanup result with statistics
     * @throws CommandConfigurationException if the storage cannot be built; the message names the
     *                                       setting and the resource
     * @throws ResourceBuildException if an analytics resource cannot be built; the message names it
     * @throws Exception if cleanup fails
     */
    public CleanupResult cleanup(
            String pattern,
            boolean keepMode,
            boolean doStorage,
            boolean doDatabase,
            boolean doTopics,
            boolean doAnalytics,
            boolean force,
            PrintWriter out) throws Exception {
        ResourceCleaner storageCleaner = doStorage ? buildStorageCleaner() : null;
        try (AnalyticsCleaner analyticsCleaner = new AnalyticsCleaner(definitions)) {
            return cleanup(pattern, keepMode, storageCleaner, doDatabase, doTopics,
                doAnalytics ? analyticsCleaner : null, force, out);
        } finally {
            if (storageCleaner != null) {
                storageCleaner.close();
            }
        }
    }

    private ResourceCleaner buildStorageCleaner() {
        try {
            return new ResourceCleaner(STORAGE_AREA, storage.name(), storage.initializeAndBuild(IRunCleanup.class));
        } catch (ResourceBuildException e) {
            throw new CommandConfigurationException(storageOrigin + ": " + e.getMessage(), e);
        }
    }

    private CleanupResult cleanup(
            String pattern,
            boolean keepMode,
            ResourceCleaner storageCleaner,
            boolean doDatabase,
            boolean doTopics,
            AnalyticsCleaner analyticsCleaner,
            boolean force,
            PrintWriter out) throws Exception {

        // Create glob matcher
        PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);

        // Collect all known run IDs from all sources
        Set<String> allRunIds = new HashSet<>();

        if (storageCleaner != null) {
            allRunIds.addAll(storageCleaner.listRunIds());
        }
        if (doDatabase) {
            allRunIds.addAll(databaseCleaner.listRunIds());
        }
        if (doTopics) {
            allRunIds.addAll(topicCleaner.listRunIds());
        }
        if (analyticsCleaner != null) {
            allRunIds.addAll(analyticsCleaner.listRunIds());
        }

        // Partition runs into keep/delete based on pattern and mode
        List<String> toKeep = new ArrayList<>();
        List<String> toDelete = new ArrayList<>();

        for (String runId : allRunIds) {
            boolean matches = matcher.matches(java.nio.file.Path.of(runId));

            if (keepMode) {
                // Keep mode: matching runs are kept, non-matching are deleted
                if (matches) {
                    toKeep.add(runId);
                } else {
                    toDelete.add(runId);
                }
            } else {
                // Delete mode: matching runs are deleted, non-matching are kept
                if (matches) {
                    toDelete.add(runId);
                } else {
                    toKeep.add(runId);
                }
            }
        }

        // Sort for consistent output
        toKeep.sort(String::compareTo);
        toDelete.sort(String::compareTo);

        AreaStats storageStats = null;
        AreaStats databaseStats = null;
        AreaStats topicsStats = null;

        // Process storage
        if (storageCleaner != null) {
            storageStats = storageCleaner.cleanup(toKeep, toDelete, force, out);
        }

        // Process database
        if (doDatabase) {
            databaseStats = databaseCleaner.cleanup(toKeep, toDelete, force, out);
        }

        // Process topics
        if (doTopics) {
            topicsStats = topicCleaner.cleanup(toKeep, toDelete, force, out);
        }

        Map<String, AreaStats> analyticsStats = null;
        if (analyticsCleaner != null) {
            analyticsStats = analyticsCleaner.cleanup(toKeep, toDelete, force, out);
        }

        return new CleanupResult(storageStats, databaseStats, topicsStats, analyticsStats);
    }

    /**
     * Attempts to compact the H2 database to reclaim disk space after schema deletions.
     * <p>
     * This will only succeed if there are no other active connections to the database.
     * Active connections are never disconnected - if they exist, the method returns
     * a failure result suggesting to retry later with --compact --force.
     *
     * @return result indicating success or failure with explanation
     */
    public CompactionResult compactDatabase() {
        return databaseCleaner.compact();
    }
}
