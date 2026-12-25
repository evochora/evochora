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
import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataWriter;

/**
 * Cleans up the analytics data of simulation runs.
 * <p>
 * It works on every resource of the pipeline whose class takes analytics data
 * ({@link IAnalyticsDataWriter}) and removes a run ({@link IRunCleanup}), built from its
 * {@link ResourceDefinition}. To find them, it loads the class of every resource of the pipeline,
 * after its initializer. Each analytics resource is cleaned through a {@link ResourceCleaner}, which
 * knows nothing of how a resource keeps its data.
 * <p>
 * Building a resource can create what it keeps its data in, such as an empty database, where
 * nothing of it exists yet. The resources are built on the first call of {@link #listRunIds()} and
 * stay open until {@link #close()}.
 */
public class AnalyticsCleaner implements AutoCloseable {

    /** The area of the output the analytics resources belong to. */
    private static final String AREA = "Analytics";

    /** The definitions of the resources of the pipeline. */
    private final List<ResourceDefinition> definitions;

    /** The cleaners of the analytics resources, by the name of the resource, once built. */
    private Map<String, ResourceCleaner> cleaners;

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
     * @throws org.evochora.datapipeline.api.resources.ResourceBuildException if a resource cannot be built; the message names it
     */
    public List<String> listRunIds() throws IOException {
        Set<String> runIds = new HashSet<>();
        for (ResourceCleaner cleaner : cleaners().values()) {
            runIds.addAll(cleaner.listRunIds());
        }
        return new ArrayList<>(runIds);
    }

    /**
     * Performs the cleanup on every analytics resource, one area of the output each, titled by the
     * location of the resource. Without an analytics resource, the area says that none is
     * configured.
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
        if (cleaners == null || cleaners.isEmpty()) {
            out.printf("%s (none configured):%n%n", AREA);
            return stats;
        }
        for (Map.Entry<String, ResourceCleaner> entry : cleaners.entrySet()) {
            stats.put(entry.getKey(), entry.getValue().cleanup(toKeep, toDelete, force, out));
        }
        return stats;
    }

    /**
     * Closes every analytics resource that was built, also where building the next one failed.
     */
    @Override
    public void close() {
        if (cleaners == null) {
            return;
        }
        for (ResourceCleaner cleaner : cleaners.values()) {
            cleaner.close();
        }
    }

    /**
     * Builds the configured analytics resources, once.
     *
     * @return the cleaners of the resources, by the name of the resource, in the order of the
     *         definitions
     * @throws org.evochora.datapipeline.api.resources.ResourceBuildException if a resource cannot be built; the message names it
     */
    private Map<String, ResourceCleaner> cleaners() {
        if (cleaners != null) {
            return cleaners;
        }
        cleaners = new LinkedHashMap<>();
        Map<String, IRunCleanup> stores = new LinkedHashMap<>();
        try {
            ResourceDefinition.buildAll(definitions, stores, IRunCleanup.class, IAnalyticsDataWriter.class);
        } finally {
            // Also where the building fails midway, so that close() closes what was built
            stores.forEach((name, store) -> cleaners.put(name, new ResourceCleaner(AREA, name, store)));
        }
        return cleaners;
    }
}
