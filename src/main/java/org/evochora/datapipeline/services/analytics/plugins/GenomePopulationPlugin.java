package org.evochora.datapipeline.services.analytics.plugins;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.evochora.datapipeline.api.analytics.AbstractAnalyticsPlugin;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.IAnalyticsContext;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.analytics.VisualizationHint;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

/**
 * Records how the living population is distributed over the genomes carrying it.
 * <p>
 * <strong>Why every genome and not a ranking.</strong> Which genomes matter is a question of the
 * moment one looks at: a genome sweeping through the population between two zoom levels is
 * irrelevant over the whole run and dominant in its own window. A ranking decided while writing
 * would have to answer that question once and for all, and answering it needs a memory of earlier
 * ticks - which an analytics plugin cannot have, because several indexers share the work and see
 * different parts of it. Writing every genome moves the choice to where the window is known.
 * <p>
 * Read together with the genome lineage, the rows also carry the descent of a population: the
 * share of a whole branch of the tree is the sum of the counts of its genomes.
 * <p>
 * Organisms without genome molecules carry no genome and are not counted; the population metric
 * reports them as the difference between its living and bodied counts.
 */
public class GenomePopulationPlugin extends AbstractAnalyticsPlugin {

    /**
     * The settings of a {@link GenomePopulationPlugin}, read from its {@code settings} block.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractAnalyticsPlugin.Settings.KEYS);
        private static final String ANALYSIS_INTERVAL = KEYS.add("analysis-interval");
        private static final String LINEAGE_METRIC_ID = KEYS.add("lineage-metric-id");
        private static final String MUTATION_SUMMARY_METRIC_ID = KEYS.add("mutation-summary-metric-id");

        /** The plugin analyzes one recorded tick in this many; at least 1. */
        private final int analysisInterval;

        /** The metric holding the lineage the clade view reads alongside the counts. */
        private final String lineageMetricId;

        /** The metric holding the mutation events a band's founding mutation is named from. */
        private final String mutationSummaryMetricId;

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
            lineageMetricId = otherMetricId(reader, LINEAGE_METRIC_ID,
                "the lineage this chart groups the population by");
            mutationSummaryMetricId = otherMetricId(reader, MUTATION_SUMMARY_METRIC_ID,
                "the mutation events a band's founding mutation is named from");
            base = new AbstractAnalyticsPlugin.Settings(reader);
        }
    }

    private static final TableSchema SCHEMA = TableSchema.builder(
            "The living organisms by genome. One row per recorded tick and genome that has at least "
            + "one living carrier. Living organisms without a genome are left out.")
        .column("tick", ColumnType.BIGINT, "The recorded tick the row describes.")
        .column("genome_hash", ColumnType.BIGINT,
            "Hash of the genome, a signed 64-bit number. Equal hashes are equal genomes.")
        .column("count", ColumnType.INTEGER, "Living organisms that carry this genome at the tick.")
        .build();

    /** Bytes per entry of the counting map: key, value and open-addressing overhead. */
    private static final int BYTES_PER_COUNT_ENTRY = 24;

    /** Reused across ticks; holds the carriers per genome of the current recording. */
    private Long2IntOpenHashMap genomeCounts;

    /** Metric holding the lineage the clade view reads alongside these counts. */
    private final String lineageMetricId;

    /** Metric holding the mutation events a band's founding mutation is named from. */
    private final String mutationSummaryMetricId;

    /**
     * Creates the plugin.
     *
     * @param metricId the metric id of the plugin
     * @param settings the settings of the plugin, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range, or the
     *                                       name of another metric is empty
     */
    public GenomePopulationPlugin(String metricId, Config settings) {
        this(metricId, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private GenomePopulationPlugin(String metricId, Settings settings) {
        super(metricId, settings.analysisInterval, settings.base);
        this.lineageMetricId = settings.lineageMetricId;
        this.mutationSummaryMetricId = settings.mutationSummaryMetricId;
    }

    @Override
    public void initialize(IAnalyticsContext context) {
        super.initialize(context);
        this.genomeCounts = new Long2IntOpenHashMap();
        this.genomeCounts.defaultReturnValue(0);
    }

    @Override
    public TableSchema getSchema() {
        return SCHEMA;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Returns one row per genome with a living carrier, and no row at all once the population has
     * died out.
     */
    @Override
    public List<Object[]> extractRows(TickData tick) {
        genomeCounts.clear();

        for (OrganismState org : tick.getOrganismsList()) {
            if (org.getIsDead() || org.getGenomeHash() == 0L) {
                continue;
            }
            genomeCounts.addTo(org.getGenomeHash(), 1);
        }

        if (genomeCounts.isEmpty()) {
            return Collections.emptyList();
        }

        List<Object[]> rows = new ArrayList<>(genomeCounts.size());
        for (Long2IntMap.Entry entry : genomeCounts.long2IntEntrySet()) {
            rows.add(new Object[] {
                tick.getTickNumber(),
                entry.getLongKey(),
                entry.getIntValue()
            });
        }
        return rows;
    }

    /**
     * {@inheritDoc}
     * <p>
     * The chart groups the genomes into clades - the descendants of one branch of the lineage -
     * and stacks their shares of the whole population. Which branch is shown is chosen while
     * looking: clicking a clade enters it and shows what it is made of, so a cascade of sweeps is
     * followed one level at a time. Shares stay shares of the population, so entering a small
     * clade shows a small band, not a full one.
     * <p>
     * A band also says what started it. Every genome has its founding mutation in the events of
     * its first carrier, so the chart reads the mutation summary next to the lineage and names
     * plugin, number of cells and position on the band. A band whose genome has no mutation there
     * arose from something other than a mutation plugin, which the chart says instead of leaving
     * the question open.
     * <p>
     * Genome hashes travel as text. They are 64 bit, and a JavaScript number keeps 53 of them -
     * two genomes would silently become one, and the tree would join branches that never met.
     */
    @Override
    public ManifestEntry getManifestEntry() {
        ManifestEntry entry = new ManifestEntry();
        entry.id = "genome_clades";
        entry.name = "Clade Shares";
        entry.description = "How the living population divides between the branches of the genome "
            + "lineage. Click a band to open it into its child clades.";


        entry.generatedQuery = "SELECT tick, genome_hash::VARCHAR AS genome_hash, count "
            + "FROM {table} ORDER BY tick";
        entry.outputColumns = List.of("tick", "genome_hash", "count");
        // One row per recording and genome: a card of a few hundred points reads hundreds of
        // thousands of them, and the objects those rows would become cost more than the chart
        // spends on everything else together
        entry.columnar = true;

        // Both companions arrive as written, row for row. Neither is condensed here: which of
        // several rows of a genome counts is a question the chart answers anyway - the earliest
        // one - and grouping by genome hash is a hash aggregation over an unsorted column, which
        // the browser's DuckDB build does not survive beyond a few thousand rows. Every query that
        // works today groups by tick, along which the files are ordered. Both tables carry one
        // row per genome and per mutation event rather than per recording, so the chart walks
        // them once per redraw.
        entry.companions = List.of(
            new ManifestEntry.Companion(lineageMetricId,
                "SELECT genome_hash::VARCHAR AS genome_hash, "
                    + "parent_genome_hash::VARCHAR AS parent_genome_hash, first_birth_tick "
                    + "FROM {table}"),
            new ManifestEntry.Companion(mutationSummaryMetricId,
                "SELECT genome_hash::VARCHAR AS genome_hash, birth_tick, organism_id, "
                    + "event_index, plugin, cell_count, position FROM {table}"));

        entry.visualization = VisualizationHint.chart("clade-area-chart", "tick")
            .with("groupBy", "genome_hash")
            .with("y", "count")
            .with("yFormat", "percent")
            .with("lineageMetric", lineageMetricId)
            .with("causeMetric", mutationSummaryMetricId);

        return entry;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Every organism could carry a genome of its own, so the counting map is bounded by the
     * organism limit.
     */
    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        long countBytes = params.maxOrganisms() * (long) BYTES_PER_COUNT_ENTRY;
        return Collections.singletonList(new MemoryEstimate(
            "Plugin: " + metricId,
            countBytes,
            String.format("%d max organisms x %d bytes/genome count",
                params.maxOrganisms(), BYTES_PER_COUNT_ENTRY),
            MemoryEstimate.Category.SERVICE_BATCH
        ));
    }

    /**
     * {@inheritDoc}
     * <p>
     * One row per genome, which counts at least one living organism, for every recorded tick of the span the plugin reads, bounded by the organisms one
     * recording reports.
     */
    @Override
    public long maxRowsIn(SimulationParameters params, long ticks) {
        return Math.multiplyExact(
            Math.ceilDiv(ticks, (long) params.samplingInterval() * getAnalysisInterval()),
            (long) params.worstCaseOrganismsPerTick());
    }
}
