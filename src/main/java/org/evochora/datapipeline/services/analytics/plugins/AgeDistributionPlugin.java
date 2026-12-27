package org.evochora.datapipeline.services.analytics.plugins;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.evochora.datapipeline.api.analytics.AbstractAnalyticsPlugin;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.analytics.VisualizationHint;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * Tracks the age distribution of the population using percentiles.
 * <p>
 * This provides a robust visualization of age structure that scales automatically
 * with the lifespan of organisms (whether 100 or 1,000,000 ticks).
 * <p>
 * <strong>Bucket Aggregation:</strong> Data is aggregated into one point per window using AVG()
 * for smooth visualization regardless of total tick count.
 */
public class AgeDistributionPlugin extends AbstractAnalyticsPlugin {

    /**
     * The settings of an {@link AgeDistributionPlugin}, read from its {@code settings} block.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractAnalyticsPlugin.Settings.KEYS);
        private static final String ANALYSIS_INTERVAL = KEYS.add("analysis-interval");

        /** The plugin analyzes one recorded tick in this many; at least 1. */
        private final int analysisInterval;

        /** The settings every analytics plugin has. */
        private final AbstractAnalyticsPlugin.Settings base;

        /**
         * Reads the settings from the block of the plugin.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range; the message names the setting
         */
        private Settings(ConfigReader reader) {
            analysisInterval = reader.requiredInt(ANALYSIS_INTERVAL, 1);
            base = new AbstractAnalyticsPlugin.Settings(reader);
        }
    }

    private static final TableSchema SCHEMA = TableSchema.builder(
            "How old the living organisms are, as percentiles of their age. One row per recorded "
            + "tick. All ages are 0 when no organism is alive.")
        .column("tick", ColumnType.BIGINT, "The recorded tick the row describes.")
        .column("p0", ColumnType.INTEGER, "Age of the youngest living organism, in ticks.")
        .column("p10", ColumnType.INTEGER, "Age of the living organisms at the 10th percentile, in ticks.")
        .column("p25", ColumnType.INTEGER, "Age of the living organisms at the 25th percentile, in ticks.")
        .column("p50", ColumnType.INTEGER, "Median age of the living organisms, in ticks.")
        .column("p75", ColumnType.INTEGER, "Age of the living organisms at the 75th percentile, in ticks.")
        .column("p90", ColumnType.INTEGER, "Age of the living organisms at the 90th percentile, in ticks.")
        .column("p100", ColumnType.INTEGER, "Age of the oldest living organism, in ticks.")
        .build();

    /**
     * Creates the plugin.
     *
     * @param metricId the metric id of the plugin
     * @param settings the settings of the plugin, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range
     */
    public AgeDistributionPlugin(String metricId, Config settings) {
        this(metricId, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private AgeDistributionPlugin(String metricId, Settings settings) {
        super(metricId, settings.analysisInterval, settings.base);
    }

    @Override
    public TableSchema getSchema() {
        return SCHEMA;
    }

    @Override
    public List<Object[]> extractRows(TickData tick) {
        long currentTick = tick.getTickNumber();
        List<OrganismState> organisms = tick.getOrganismsList();
        
        if (organisms.isEmpty()) {
            // No organisms -> all ages are 0
            return Collections.singletonList(new Object[] {
                currentTick, 0, 0, 0, 0, 0, 0, 0
            });
        }
        
        // Collect ages (exclude dead organisms)
        List<Integer> ages = new ArrayList<>(organisms.size());
        for (OrganismState org : organisms) {
            if (org.getIsDead()) continue;
            long birthTick = org.getBirthTick();
            int age = (int) (currentTick - birthTick);
            if (age < 0) age = 0; // Should not happen
            ages.add(age);
        }
        
        // Sort for percentile calculation
        Collections.sort(ages);
        
        Object[] row = new Object[] {
            currentTick,
            Percentiles.of(ages, 0),
            Percentiles.of(ages, 10),
            Percentiles.of(ages, 25),
            Percentiles.of(ages, 50),
            Percentiles.of(ages, 75),
            Percentiles.of(ages, 90),
            Percentiles.of(ages, 100)
        };

        return Collections.singletonList(row);
    }

    /**
     * Builds the query the browser runs over the loaded rows: one row per window of the stretch
     * shown, carrying the percentiles of the earliest recording of that window as they were
     * measured, and nothing where the loaded rows hold no recording in it.
     * <p>
     * The percentiles are not averaged over a window. A percentile is a position in a distribution,
     * not a quantity that can be added and divided: the mean of the medians of ten recordings is
     * not the median of what lived through them, it weighs a recording of twelve organisms like one
     * of two thousand, and it hands back to an outlier the influence a percentile is chosen to deny
     * it. The columns of this metric are sampled rather than summed over a tick range for the same
     * reason, and this query follows them.
     *
     * @return SQL query string with {table} placeholder
     */
    private String generateAggregatedQuery() {
        return """
            WITH
            %s
            SELECT
                windows.window_tick AS tick,
                ARG_MIN(rows.p0, rows.tick)::INTEGER AS p0,
                ARG_MIN(rows.p10, rows.tick)::INTEGER AS p10,
                ARG_MIN(rows.p25, rows.tick)::INTEGER AS p25,
                ARG_MIN(rows.p50, rows.tick)::INTEGER AS p50,
                ARG_MIN(rows.p75, rows.tick)::INTEGER AS p75,
                ARG_MIN(rows.p90, rows.tick)::INTEGER AS p90,
                ARG_MIN(rows.p100, rows.tick)::INTEGER AS p100
            FROM windows LEFT JOIN window_rows rows
                ON rows.window_tick = windows.window_tick
            GROUP BY windows.window_tick
            ORDER BY tick
            """.formatted(windowSource());
    }

    @Override
    public ManifestEntry getManifestEntry() {
        ManifestEntry entry = new ManifestEntry();
        entry.id = metricId;
        entry.name = "Age Distribution";
        entry.description = "How old the living are: percentiles of their age, one recording per "
            + "time window. The oldest organism has its own line and its own scale.";
        
        
        // Use aggregated query with bucketing
        entry.generatedQuery = generateAggregatedQuery();
        entry.outputColumns = List.of("tick", "p0", "p10", "p25", "p50", "p75", "p90", "p100");
        
        // The band holds the percentiles that describe the spread. The youngest organism is always
        // a newborn and says nothing; the oldest is one organism, and how far it reaches grows with
        // the size of the population, so it gets a line and a scale of its own rather than
        // stretching the band that everything else is read in
        entry.visualization = VisualizationHint.chart("band-chart", "tick")
            .with("y", List.of("p10", "p25", "p50", "p75", "p90"))
            .with("yLabel", "Age of the living, in ticks")
            .with("yFormat", "integer")
            .with("y2", List.of("p100"))
            .with("labels", java.util.Map.of("p100", "Oldest organism"))
            .with("y2Label", "Oldest organism, in ticks")
            .with("y2Format", "integer");

        return entry;
    }

    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        // This plugin is stateless. The list of ages is created and discarded within
        // the extractRows method. Its heap memory usage is negligible.
        return Collections.emptyList();
    }
}

