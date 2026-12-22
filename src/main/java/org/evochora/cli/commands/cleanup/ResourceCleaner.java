package org.evochora.cli.commands.cleanup;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.evochora.datapipeline.api.resources.IRunCleanup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cleans up the runs of one resource that removes a run itself ({@link IRunCleanup}): it lists the
 * runs the resource holds, shows which of them are kept and which are deleted, and has the resource
 * remove those that are to go.
 * <p>
 * It works through {@link IRunCleanup} alone and knows nothing of how the resource keeps its data;
 * the storage and every analytics resource are cleaned through it. The resource is built, and
 * closed, by whoever hands it in.
 */
final class ResourceCleaner {

    private static final Logger log = LoggerFactory.getLogger(ResourceCleaner.class);

    /** The area of the output the resource belongs to, such as {@code Storage}. */
    private final String area;

    /** The name of the resource in the configuration. */
    private final String name;

    /** The resource. */
    private final IRunCleanup resource;

    /** The runs the resource holds, as last listed. */
    private Set<String> runs = Set.of();

    /**
     * Creates the cleaner of one resource.
     *
     * @param area the area of the output the resource belongs to, which titles its part of the
     *             output together with the location of the resource
     * @param name the name of the resource in the configuration
     * @param resource the resource
     */
    ResourceCleaner(String area, String name, IRunCleanup resource) {
        this.area = area;
        this.name = name;
        this.resource = resource;
    }

    /**
     * Lists the runs the resource holds data of, and keeps them for {@link #cleanup}.
     *
     * @return the run ids, each once
     * @throws IOException if the resource cannot list its runs
     */
    List<String> listRunIds() throws IOException {
        runs = new HashSet<>(resource.listRunIds());
        return List.copyOf(runs);
    }

    /**
     * Performs the cleanup on the resource, under a title of the area and the location of the
     * resource. Only the runs the last listing found are shown and deleted.
     *
     * @param toKeep run IDs to keep
     * @param toDelete run IDs to delete
     * @param force if true, actually delete; if false, dry-run only
     * @param out output writer for progress
     * @return statistics with kept and deleted counts
     */
    CleanupService.AreaStats cleanup(List<String> toKeep, List<String> toDelete, boolean force, PrintWriter out) {
        out.printf("%s (%s):%n", area, resource.getLocation());

        int keepCount = 0;
        int deleteCount = 0;
        for (String runId : toKeep) {
            if (runs.contains(runId)) {
                out.printf("  %s KEEP   %s%n", "✓", runId);
                keepCount++;
            }
        }
        for (String runId : toDelete) {
            if (!runs.contains(runId)) {
                continue;
            }
            if (force) {
                try {
                    resource.deleteRun(runId);
                    out.printf("  %s DELETE %s (deleted)%n", "✗", runId);
                    deleteCount++;
                } catch (IOException | RuntimeException e) {
                    out.printf("  %s DELETE %s (FAILED: %s)%n", "✗", runId, e.getMessage());
                    log.error("Failed to delete run {} from resource '{}': {}", runId, name, e.getMessage());
                }
            } else {
                out.printf("  %s DELETE %s%n", "✗", runId);
                deleteCount++;
            }
        }
        out.println();
        return new CleanupService.AreaStats(keepCount, deleteCount);
    }

    /**
     * Closes the resource where it holds something to close.
     */
    void close() {
        if (resource instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                log.warn("Failed to close resource '{}': {}", name, e.getMessage());
            }
        }
    }
}
