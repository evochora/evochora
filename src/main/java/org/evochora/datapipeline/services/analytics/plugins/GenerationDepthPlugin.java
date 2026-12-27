package org.evochora.datapipeline.services.analytics.plugins;

import java.util.Collections;
import java.util.List;

import org.evochora.datapipeline.api.analytics.AbstractAnalyticsPlugin;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.analytics.VisualizationHint;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * Tracks the generation depth of organisms.
 * <p>
 * The depth is read from each organism, which carries it since birth. It is deliberately not
 * derived from parent chains: a parent is removed from the simulation when it dies, so a consumer
 * walking the chain would find its ancestors missing and count from wherever the chain breaks -
 * which is what happened whenever the indexer restarted, and it happened silently.
 * <p>
 * Reading a recorded fact instead makes each row a function of its tick alone, so the values do
 * not depend on how much of the stream this instance has seen, on the order the chunks arrived in,
 * or on how many instances share the work.
 * <p>
 * <strong>Genome depth.</strong> The chart also shows how many genome changes separate the living
 * genomes from their founders - the depth in the genome lineage rather than in the replications.
 * It writes no data of its own for that: the chart reads the genome population and the genome
 * lineage as companions and derives the depth from them. The population follows the chart's
 * resolution, as it is a value over time; the lineage is structure and is read whole.
 */
public class GenerationDepthPlugin extends AbstractAnalyticsPlugin {

    /**
     * The settings of a {@link GenerationDepthPlugin}, read from its {@code settings} block.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractAnalyticsPlugin.Settings.KEYS);
        private static final String ANALYSIS_INTERVAL = KEYS.add("analysis-interval");
        private static final String POPULATION_METRIC_ID = KEYS.add("population-metric-id");
        private static final String LINEAGE_METRIC_ID = KEYS.add("lineage-metric-id");

        /** The plugin analyzes one recorded tick in this many; at least 1. */
        private final int analysisInterval;

        /** The metric holding the living genomes and their carriers per recording. */
        private final String populationMetricId;

        /** The metric holding the edges from each genome to the genome of its parent. */
        private final String lineageMetricId;

        /** The settings every analytics plugin has. */
        private final AbstractAnalyticsPlugin.Settings base;

        /**
         * Reads the settings from the block of the plugin.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range, or the name of another metric is empty; the
         *                                       message names the setting
         */
        private Settings(ConfigReader reader) {
            analysisInterval = reader.requiredInt(ANALYSIS_INTERVAL, 1);
            populationMetricId = otherMetricId(reader, POPULATION_METRIC_ID,
                "the living genomes the genome depth is averaged over");
            lineageMetricId = otherMetricId(reader, LINEAGE_METRIC_ID,
                "the genome lineage the genome depth is counted in");
            base = new AbstractAnalyticsPlugin.Settings(reader);
        }
    }

    private static final TableSchema SCHEMA = TableSchema.builder(
            "How many replications separate the living organisms from the ancestors, the organisms "
            + "a run starts with. One row per recorded tick. Both values are 0 when no organism is "
            + "alive.")
        .column("tick", ColumnType.BIGINT, "The recorded tick the row describes.")
        .column("max_depth", ColumnType.INTEGER,
            "The largest number of replications behind a living organism.")
        .column("avg_depth", ColumnType.DOUBLE,
            "The mean number of replications behind the living organisms.")
        .build();

    /** Metric holding the living genomes and their carriers per recording. */
    private final String populationMetricId;

    /** Metric holding the edges from each genome to the genome of its parent. */
    private final String lineageMetricId;

    /**
     * Creates the plugin.
     *
     * @param metricId the metric id of the plugin
     * @param settings the settings of the plugin, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range, or the
     *                                       name of another metric is empty
     */
    public GenerationDepthPlugin(String metricId, Config settings) {
        this(metricId, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private GenerationDepthPlugin(String metricId, Settings settings) {
        super(metricId, settings.analysisInterval, settings.base);
        this.populationMetricId = settings.populationMetricId;
        this.lineageMetricId = settings.lineageMetricId;
    }

    @Override
    public TableSchema getSchema() {
        return SCHEMA;
    }

    @Override
    public List<Object[]> extractRows(TickData tick) {
        int maxDepth = 0;
        long sumDepth = 0;
        int count = 0;

        for (OrganismState org : tick.getOrganismsList()) {
            if (org.getIsDead()) continue;
            int depth = org.getGeneration();
            if (depth > maxDepth) maxDepth = depth;
            sumDepth += depth;
            count++;
        }

        double avgDepth = count > 0 ? (double) sumDepth / count : 0.0;

        return Collections.singletonList(new Object[] {
            tick.getTickNumber(),
            maxDepth,
            avgDepth
        });
    }

    @Override
    public ManifestEntry getManifestEntry() {
        ManifestEntry entry = new ManifestEntry();
        entry.id = metricId;
        entry.name = "Generation Depth";
        entry.description = "Lineage depth of living organisms: replications (left) and genome "
            + "changes (right) since the founders.";
        
        
        // Genome hashes leave as text: 64 bits do not survive a JavaScript number
        entry.companions = List.of(
            new ManifestEntry.Companion(populationMetricId,
                "SELECT tick, genome_hash::VARCHAR AS genome_hash, count FROM {table}", true),
            new ManifestEntry.Companion(lineageMetricId,
                "SELECT genome_hash::VARCHAR AS genome_hash, "
                    + "parent_genome_hash::VARCHAR AS parent_genome_hash, first_birth_tick FROM {table}"));

        entry.visualization = VisualizationHint.chart("line-chart", "tick")
            .with("y", List.of("max_depth", "avg_depth"))
            .with("derivedY2", "genome-depth")
            .with("populationMetric", populationMetricId)
            .with("lineageMetric", lineageMetricId);

        return entry;
    }

}

