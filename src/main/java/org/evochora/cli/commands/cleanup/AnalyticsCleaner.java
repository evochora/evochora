package org.evochora.cli.commands.cleanup;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.evochora.datapipeline.api.resources.IRunCleanup;
import org.evochora.datapipeline.api.resources.ResourceBuildException;
import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cleans up the analytics data of simulation runs.
 * <p>
 * It works on every resource of the pipeline whose class takes analytics data
 * ({@link IAnalyticsDataWriter}) and removes a run ({@link IRunCleanup}), built from its
 * {@link ResourceDefinition}, with its initializer run first. It lists and removes runs through
 * {@link IRunCleanup} alone, and knows nothing of how a resource keeps its data.
 * <p>
 * Building a resource can create what it keeps its data in, such as an empty database, where
 * nothing of it exists yet. The resources are built on the first call of {@link #listRunIds()} and
 * stay open until {@link #close()}.
 */
public class AnalyticsCleaner implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AnalyticsCleaner.class);

    /** The definitions of the resources of the pipeline. */
    private final List<ResourceDefinition> definitions;

    /** The analytics resources, by their name, once built. */
    private Map<String, IRunCleanup> resources;

    /** The runs each analytics resource holds, by its name, as last listed. */
    private final Map<String, Set<String>> runsByResource = new LinkedHashMap<>();

    /**
     * Creates a new AnalyticsCleaner.
     *
     * @param definitions the definitions of the resources of the pipeline
     */
    public AnalyticsCleaner(List<ResourceDefinition> definitions) {
        this.definitions = definitions;
    }

    /**
     * Lists the runs the analytics resources hold data of, building the resources first.
     *
     * @return the run ids, each once
     * @throws IOException if a resource cannot list its runs
     * @throws ResourceBuildException if a resource cannot be built; the message names it
     */
    public List<String> listRunIds() throws IOException {
        Set<String> runIds = new HashSet<>();
        for (Map.Entry<String, IRunCleanup> entry : resources().entrySet()) {
            Set<String> runs = new HashSet<>(entry.getValue().listRunIds());
            runsByResource.put(entry.getKey(), runs);
            runIds.addAll(runs);
        }
        return new ArrayList<>(runIds);
    }

    /**
     * Performs the cleanup on every analytics resource, one area of the output each, titled by the
     * name of the resource. Without an analytics resource, the area says that none is configured.
     *
     * @param toKeep run IDs to keep
     * @param toDelete run IDs to delete
     * @param force if true, actually delete; if false, dry-run only
     * @param out output writer for progress
     * @return statistics with kept and deleted counts, by the name of the resource; empty where no
     *         analytics resource is configured
     */
    public Map<String, CleanupService.AreaStats> cleanup(List<String> toKeep, List<String> toDelete, boolean force,
                                                         PrintWriter out) {
        Map<String, CleanupService.AreaStats> stats = new LinkedHashMap<>();
        if (runsByResource.isEmpty()) {
            out.printf("Analytics (none configured):%n%n");
            return stats;
        }
        for (Map.Entry<String, Set<String>> entry : runsByResource.entrySet()) {
            String name = entry.getKey();
            Set<String> runs = entry.getValue();
            out.printf("Analytics (%s):%n", resources.get(name).getLocation());

            int keepCount = 0;
            int deleteCount = 0;
            for (String runId : toKeep) {
                if (runs.contains(runId)) {
                    out.printf("  %s KEEP   %s%n", "\u2713", runId);
                    keepCount++;
                }
            }
            for (String runId : toDelete) {
                if (!runs.contains(runId)) {
                    continue;
                }
                if (force) {
                    try {
                        resources.get(name).deleteRun(runId);
                        out.printf("  %s DELETE %s (deleted)%n", "\u2717", runId);
                        deleteCount++;
                    } catch (IOException | RuntimeException e) {
                        out.printf("  %s DELETE %s (FAILED: %s)%n", "\u2717", runId, e.getMessage());
                        log.error("Failed to delete run {} from analytics resource '{}': {}", runId, name,
                            e.getMessage());
                    }
                } else {
                    out.printf("  %s DELETE %s%n", "\u2717", runId);
                    deleteCount++;
                }
            }
            out.println();
            stats.put(name, new CleanupService.AreaStats(keepCount, deleteCount));
        }
        return stats;
    }

    /**
     * Closes every analytics resource that was built.
     */
    @Override
    public void close() {
        if (resources == null) {
            return;
        }
        for (Map.Entry<String, IRunCleanup> entry : resources.entrySet()) {
            if (entry.getValue() instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception e) {
                    log.warn("Failed to close analytics resource '{}': {}", entry.getKey(), e.getMessage());
                }
            }
        }
    }

    /**
     * Builds the configured analytics resources, once.
     *
     * @return the resources, by their name, in the order of the definitions
     * @throws ResourceBuildException if a resource cannot be built; the message names it
     */
    private Map<String, IRunCleanup> resources() {
        if (resources != null) {
            return resources;
        }
        resources = new LinkedHashMap<>();
        for (ResourceDefinition definition : definitions) {
            if (definition.implementsInterface(IAnalyticsDataWriter.class) && definition.implementsInterface(IRunCleanup.class)) {
                resources.put(definition.name(), definition.initializeAndBuild(IRunCleanup.class));
            }
        }
        return resources;
    }
}
