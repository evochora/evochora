package org.evochora.datapipeline.services.analytics.plugins;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import org.evochora.datapipeline.api.analytics.AbstractAnalyticsPlugin;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.analytics.VisualizationHint;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.isa.Instruction.InstructionInfo;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * Tracks the usage of different instruction families over time.
 * <p>
 * This plugin dynamically discovers instruction families from the runtime and
 * stores raw counts per tick. The query aggregates data into one point per window for
 * visualization as a stacked bar chart with percentage normalization.
 * <p>
 * Additionally tracks instruction failure rates on a secondary Y-axis,
 * showing the percentage of executed instructions that failed.
 * <p>
 * Below the shares, the chart shows the failed instructions in absolute numbers, split by
 * instruction, with the failure texts in the tooltip. It reads them from the table
 * {@link InstructionFailuresPlugin} writes, as a companion that follows the chart's
 * resolution.
 * <p>
 * <strong>Design:</strong>
 * <ul>
 *   <li>Stateless: only extracts current tick's instruction counts</li>
 *   <li>Dynamic: instruction families discovered at startup</li>
 *   <li>Bucket aggregation: one window per point the card draws</li>
 *   <li>Percentage mode: each bar totals 100%</li>
 *   <li>Failure rate: secondary line showing % failed instructions</li>
 * </ul>
 */
public class InstructionUsagePlugin extends AbstractAnalyticsPlugin {

    /**
     * The settings of an {@link InstructionUsagePlugin}, read from its {@code settings} block.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractAnalyticsPlugin.Settings.KEYS);
        private static final String ANALYSIS_INTERVAL = KEYS.add("analysis-interval");
        private static final String FAILURES_METRIC_ID = KEYS.add("failures-metric-id");

        /** The plugin analyzes one recorded tick in this many; at least 1. */
        private final int analysisInterval;

        /** The metric holding the failed instructions and their failure texts. */
        private final String failuresMetricId;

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
            failuresMetricId = otherMetricId(reader, FAILURES_METRIC_ID,
                "the failed instructions shown below the shares");
            base = new AbstractAnalyticsPlugin.Settings(reader);
        }
    }

    /** Largest number of instructions the failure half names; the rest is one group. */
    private static final int FAILURE_GROUPS = 8;

    /** Metric holding the failed instructions and their failure texts. */
    private final String failuresMetricId;

    private static final Map<Integer, String> OPCODE_TO_FAMILY_NAME = new HashMap<>();
    private static final List<String> FAMILY_NAMES;
    private static final TableSchema SCHEMA;

    static {
        // Dynamically discover all instruction families from the Instruction class.
        List<InstructionInfo> instructionSet = Instruction.getInstructionSetInfo();

        Map<Class<?>, String> familyClassToSimpleName = instructionSet.stream()
            .map(InstructionInfo::family)
            .distinct()
            .collect(Collectors.toMap(
                familyClass -> familyClass,
                familyClass -> familyClass.getSimpleName().replace("Instruction", "").toLowerCase(Locale.ROOT)
            ));

        for (InstructionInfo info : instructionSet) {
            OPCODE_TO_FAMILY_NAME.put(info.opcodeId(), familyClassToSimpleName.get(info.family()));
        }

        FAMILY_NAMES = familyClassToSimpleName.values().stream().sorted().collect(Collectors.toList());
        
        // Build schema dynamically from the discovered family names
        TableSchema.Builder builder = TableSchema.builder(
            "Which instructions the living organisms execute, by instruction family. One row per "
            + "recorded tick. A recorded tick holds the one instruction each living organism "
            + "executed at it, so the rows are a sample of what runs.");
        builder.column("tick", ColumnType.BIGINT, "The recorded tick the row describes.");
        for (String familyName : FAMILY_NAMES) {
            builder.column(familyName, ColumnType.INTEGER,
                "Living organisms whose instruction at the tick belongs to the family " + familyName + ".");
        }
        // Track failed instruction count for failure rate calculation
        builder.column("failure_count", ColumnType.INTEGER,
            "Living organisms whose instruction at the tick failed, whatever its family.");
        SCHEMA = builder.build();
    }

    /**
     * Creates the plugin.
     *
     * @param metricId the metric id of the plugin
     * @param settings the settings of the plugin, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range, or the
     *                                       name of another metric is empty
     */
    public InstructionUsagePlugin(String metricId, Config settings) {
        this(metricId, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private InstructionUsagePlugin(String metricId, Settings settings) {
        super(metricId, settings.analysisInterval, settings.base);
        this.failuresMetricId = settings.failuresMetricId;
    }

    @Override
    public TableSchema getSchema() {
        return SCHEMA;
    }

    @Override
    public List<Object[]> extractRows(TickData tick) {
        Map<String, Integer> counts = FAMILY_NAMES.stream().collect(Collectors.toMap(name -> name, name -> 0));
        int failureCount = 0;

        for (var org : tick.getOrganismsList()) {
            if (org.getIsDead()) continue;
            if (org.hasInstructionOpcodeId()) {
                String familyName = OPCODE_TO_FAMILY_NAME.get(org.getInstructionOpcodeId());
                if (familyName != null) {
                    counts.compute(familyName, (k, v) -> (v == null) ? 1 : v + 1);
                }
                // Count failed instructions (only those that attempted execution)
                if (org.getInstructionFailed()) {
                    failureCount++;
                }
            }
        }

        // Row: tick, [family counts...], failure_count
        Object[] row = new Object[FAMILY_NAMES.size() + 2];
        row[0] = tick.getTickNumber();
        for (int i = 0; i < FAMILY_NAMES.size(); i++) {
            row[i + 1] = counts.get(FAMILY_NAMES.get(i));
        }
        row[FAMILY_NAMES.size() + 1] = failureCount;

        return Collections.singletonList(row);
    }

    /**
     * Generates the aggregated SQL query with dynamic bucket sizing.
     * <p>
     * The query aggregates instruction counts into one point per window, summing
     * all counts per family within each bucket. Percentage normalization
     * is done client-side by the chart component.
     * <p>
     * For failure rate, calculates the maximum rate within each bucket
     * and records the tick where that maximum occurred. Every row also carries the bucket size,
     * so the chart can place the rows of its failure companion in the same buckets.
     *
     * @return SQL query string with {table} placeholder
     */
    private String generateAggregatedQuery() {
        // Build column list dynamically from discovered families
        // A window the loaded rows hold no recording in carries nothing rather than zeros, which would
        // read as a window in which no instruction was executed at all
        String sumColumns = FAMILY_NAMES.stream()
            .map(name -> "CASE WHEN COUNT(per_tick.tick) = 0 THEN NULL"
                + " ELSE SUM(" + name + ") END::BIGINT AS " + name)
            .collect(Collectors.joining(",\n                "));

        // Build total calculation from all family columns (for per-tick rate)
        String totalExpr = FAMILY_NAMES.stream()
            .map(name -> name)
            .collect(Collectors.joining(" + "));

        return """
            WITH
            %s,
            per_tick AS (
                SELECT
                    tick,
                    window_tick,
                    CASE
                        WHEN (%s) = 0 THEN 0.0
                        ELSE (failure_count::DOUBLE * 100.0 / (%s))
                    END AS tick_failure_rate,
                    %s
                FROM window_rows
            )
            SELECT
                windows.window_tick AS tick,
                %s,
                MAX(tick_failure_rate) AS failure_rate,
                ARG_MAX(per_tick.tick, tick_failure_rate) AS failure_rate_peak_tick,
                ANY_VALUE((SELECT bucket_size FROM params)) AS bucket_size
            FROM windows LEFT JOIN per_tick
                ON per_tick.window_tick = windows.window_tick
            GROUP BY windows.window_tick
            ORDER BY tick
            """.formatted(windowSource(), totalExpr, totalExpr,
                         FAMILY_NAMES.stream().collect(Collectors.joining(", ")),
                         sumColumns);
    }

    @Override
    public ManifestEntry getManifestEntry() {
        ManifestEntry entry = new ManifestEntry();
        entry.id = metricId;
        entry.name = "Instruction Usage";
        entry.description = "Instruction families (%) with peak failure rate, and failed instructions "
            + "below (sampled).";

        
        // Use aggregated query with bucketing
        entry.generatedQuery = generateAggregatedQuery();

        // Output columns: tick + all family names + failure_rate + peak_tick
        List<String> outputCols = new java.util.ArrayList<>();
        outputCols.add("tick");
        outputCols.addAll(FAMILY_NAMES);
        outputCols.add("failure_rate");
        outputCols.add("failure_rate_peak_tick");
        outputCols.add("bucket_size");
        entry.outputColumns = outputCols;

        // The failures arrive as written, one row per instruction and text per recording: grouping
        // them by text is a hash aggregation the browser's DuckDB build does not survive, so the
        // chart sums them itself
        entry.companions = List.of(new ManifestEntry.Companion(failuresMetricId,
            "SELECT tick, instruction, reason, count FROM {table}", true));

        entry.visualization = VisualizationHint.chart("stacked-bar-chart", "tick")
            .with("y", FAMILY_NAMES)
            .with("yAxisMode", "percent")
            // A stacked bar chart reads y2 as one column name, not as a list.
            .with("y2", "failure_rate")
            .with("y2Label", "Peak failure rate")
            .with("y2PeakTick", "failure_rate_peak_tick")
            .with("lower", Map.of(
                "metric", failuresMetricId,
                "group", "instruction",
                "detail", "reason",
                "value", "count",
                "bucketSize", "bucket_size",
                "label", "Failures",
                "maxGroups", FAILURE_GROUPS));

        return entry;
    }

    @Override
    public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        // The main state (opcode -> family mapping) is static and initialized once.
        // Its size depends on the number of instructions, not simulation parameters.
        // The per-tick `counts` map is transient.
        // Therefore, the heap impact is constant and very small.
        return Collections.singletonList(new MemoryEstimate(
            "Plugin: " + metricId,
            8192, // ~8 KB for static instruction family maps
            "Constant static state for instruction family opcode mapping",
            MemoryEstimate.Category.SERVICE_BATCH
        ));
    }
}
