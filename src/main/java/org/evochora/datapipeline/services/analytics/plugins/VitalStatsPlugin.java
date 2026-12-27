package org.evochora.datapipeline.services.analytics.plugins;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.analytics.AbstractAnalyticsPlugin;
import org.evochora.datapipeline.api.analytics.Aggregation;
import org.evochora.datapipeline.api.analytics.ColumnType;
import org.evochora.datapipeline.api.analytics.IAnalyticsContext;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableSchema;
import org.evochora.datapipeline.api.analytics.VisualizationHint;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * Tracks births and deaths over time, the deaths split by what killed the organism.
 * <p>
 * <strong>Architecture:</strong> This plugin is completely <strong>stateless</strong>.
 * It stores only raw "facts" that can be extracted from a single tick: the organisms the recording
 * reports as born since the recording before it, the organisms alive, and the organisms the
 * recording reports as dead, by cause.
 * <p>
 * <strong>Births.</strong> A birth is counted by the recording that first reports the organism:
 * the one whose tick is the first at or after its birth tick, which is the recording whose window
 * since the recording before it holds the birth tick. The organisms a run starts with are births of
 * its first recording. The births of a stretch of ticks therefore agree with the rows of the
 * {@code births} table for it, which holds one row per organism by the same rule.
 * <p>
 * <strong>Causes.</strong> {@link DeathCause} reads the cause of each death from the dead
 * organism's state, by the rule the runtime kills with.
 * <p>
 * <strong>Why this plugin must see every recording.</strong> A newborn and a dead organism are each
 * reported by exactly one recording, so the counts are complete only if no recording is skipped.
 * The plugin therefore reads every recorded tick and has no setting {@code analysis-interval}.
 * <p>
 * <strong>Tick intervals.</strong> The organisms alive are a state and are sampled. The births
 * and the deaths by cause are events of one recording and are declared {@link Aggregation#SUM}, so
 * a row that stands for a tick range adds up the recordings of the range instead of keeping one of
 * them: at every tick interval the rows hold all the births and deaths of the run.
 * <p>
 * <strong>Query-Time Computation:</strong>
 * <pre>
 * 1. Take the width of one window from the card, which asks for as many as it can show
 * 2. Aggregate by bucket: the births and the deaths of each cause added up
 * </pre>
 */
public class VitalStatsPlugin extends AbstractAnalyticsPlugin {

    /**
     * The settings of a {@link VitalStatsPlugin}, read from its {@code settings} block.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractAnalyticsPlugin.Settings.KEYS);

        /** The settings every analytics plugin has. */
        private final AbstractAnalyticsPlugin.Settings base;

        /**
         * Reads the settings from the block of the plugin.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is of the wrong type; the message names
         *                                       the setting
         */
        private Settings(ConfigReader reader) {
            base = new AbstractAnalyticsPlugin.Settings(reader);
        }
    }

    /** How many columns stand before the deaths by cause: tick, births and alive_count. */
    private static final int COLUMNS_BEFORE_CAUSES = 3;

    /** The colour each cause of death is drawn in on the card. */
    private static final Map<String, String> CAUSE_COLORS = Map.of(
        "energy", "#f87171",
        "entropy", "#c084fc");

    /** Schema stores only raw facts - no derived values */
    private static final TableSchema SCHEMA = schema();

    /**
     * Builds the schema: the births, the organisms alive, and one column of deaths per cause
     * {@link DeathCause} knows, in its order.
     *
     * @return the schema
     */
    private static TableSchema schema() {
        TableSchema.Builder builder = TableSchema.builder(
                "Births and deaths. One row per recorded tick. The births and the deaths are those "
                + "the recorded tick reports, the deaths counted by cause, and a row that stands for "
                + "a tick range holds the births and deaths of all the recorded ticks in it.")
            .column("tick", ColumnType.BIGINT, "The recorded tick the row describes.")
            .column("births", ColumnType.INTEGER, Aggregation.SUM,
                "Organisms born after the previous recorded tick. The ancestors of a run count as "
                + "born at the tick the run starts with, so its first recorded tick reports them. "
                + "A newborn is reported by one recorded tick only.")
            .column("alive_count", ColumnType.INTEGER, "Organisms alive at the tick.");
        for (String cause : DeathCause.CAUSES) {
            builder.column(columnOf(cause), ColumnType.INTEGER, Aggregation.SUM,
                "Organisms reported as dead since the previous row because "
                + DeathCause.meaningOf(cause) + ". A dead organism is reported by one recorded "
                + "tick only.");
        }
        return builder.build();
    }

    /**
     * Names the column that counts the deaths of one cause.
     *
     * @param cause one of {@link DeathCause#CAUSES}
     * @return the column's name
     */
    private static String columnOf(String cause) {
        return "deaths_" + cause;
    }

    /** Reads the cause of a death; {@code null} until a run has been supplied. */
    private DeathCause deathCause;

    /** Tells the recorded tick before the one at hand; null until a run has been supplied. */
    private PreviousRecordedTick previousRecordedTick;

    /**
     * Creates the plugin.
     *
     * @param metricId the metric id of the plugin
     * @param settings the settings of the plugin, as {@link Settings} reads them
     * @throws org.evochora.util.InvalidConfigurationException if a setting is unknown or of the wrong type
     */
    public VitalStatsPlugin(String metricId, Config settings) {
        this(metricId, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private VitalStatsPlugin(String metricId, Settings settings) {
        super(metricId, EVERY_RECORDED_TICK, settings.base);
    }

    @Override
    public void initialize(IAnalyticsContext context) {
        super.initialize(context);
        if (context != null) {
            this.deathCause = DeathCause.forRun(metricId, context);
            this.previousRecordedTick = new PreviousRecordedTick(context.getMetadata());
        }
    }

    @Override
    public TableSchema getSchema() {
        return SCHEMA;
    }

    /**
     * Extracts raw facts from a single tick.
     * <p>
     * This method is completely stateless - it only reads values directly
     * available in the TickData, with no reference to previous ticks.
     *
     * @param tick The tick data to process
     * @return Single row with tick, births, alive_count and the deaths of each cause
     * @throws IllegalStateException if the plugin was initialized without an analytics context,
     *         since the limit a death by entropy is recognized by and the window a birth belongs to
     *         would then be unknown, or if a dead organism's state fits no cause of death
     */
    @Override
    public List<Object[]> extractRows(TickData tick) {
        if (deathCause == null) {
            throw new IllegalStateException("Metric '" + metricId + "': the cause of a death cannot "
                + "be read because the plugin was initialized without an analytics context.");
        }
        int births = 0;
        int aliveCount = 0;
        int[] deaths = new int[DeathCause.CAUSES.size()];
        long previousRecording = previousRecordedTick.of(tick.getTickNumber());
        for (OrganismState org : tick.getOrganismsList()) {
            if (org.getBirthTick() > previousRecording) {
                births++;
            }
            if (!org.getIsDead()) {
                aliveCount++;
            } else {
                deaths[deathCause.of(org)]++;
            }
        }
        Object[] row = new Object[COLUMNS_BEFORE_CAUSES + deaths.length];
        row[0] = tick.getTickNumber();
        row[1] = births;
        row[2] = aliveCount;
        for (int cause = 0; cause < deaths.length; cause++) {
            row[COLUMNS_BEFORE_CAUSES + cause] = deaths[cause];
        }
        return Collections.singletonList(row);
    }

    /**
     * Generates the aggregated SQL query with dynamic bucket sizing.
     * <p>
     * The query automatically calculates the bucket size to produce one point per window,
     * regardless of total tick count. This ensures readable bar charts even for
     * very long simulations.
     * <p>
     * Deaths are returned as negative values, one column per cause, for mirrored stacked bars.
     *
     * @return SQL query string with {table} placeholder
     */
    private String generateAggregatedQuery() {
        StringBuilder summed = new StringBuilder();
        for (String cause : DeathCause.CAUSES) {
            String column = columnOf(cause);
            summed.append(",\n    (-SUM(").append(column).append("))::BIGINT AS ").append(column);
        }
        return """
            WITH
            %s
            -- A window the loaded rows hold no recording in carries nothing rather than zeros:
            -- the table knows nothing there, which is not the same as nobody having been born
            SELECT
                windows.window_tick AS tick,
                SUM(births)::BIGINT AS births%s
            FROM windows LEFT JOIN window_rows
                ON window_rows.window_tick = windows.window_tick
            GROUP BY windows.window_tick
            ORDER BY tick
            """.formatted(windowSource(), summed);
    }

    @Override
    public ManifestEntry getManifestEntry() {
        ManifestEntry entry = new ManifestEntry();
        entry.id = metricId;
        entry.name = "Birth & Death Rates";
        entry.description = "Births (up) and deaths by cause (down) over time.";


        // The births, and one series per cause of death in the order DeathCause numbers them
        List<String> series = new ArrayList<>();
        Map<String, String> labels = new LinkedHashMap<>();
        Map<String, String> colors = new LinkedHashMap<>();
        series.add("births");
        labels.put("births", "Births");
        colors.put("births", "#4ade80");
        for (String cause : DeathCause.CAUSES) {
            String column = columnOf(cause);
            series.add(column);
            labels.put(column, "Deaths: " + cause);
            colors.put(column, colorOf(cause));
        }

        // Use custom aggregated query instead of QuerySpec
        entry.generatedQuery = generateAggregatedQuery();
        List<String> outputColumns = new ArrayList<>();
        outputColumns.add("tick");
        outputColumns.addAll(series);
        entry.outputColumns = outputColumns;

        // Visualization: a cause that did not occur in the window is left out of the legend
        entry.visualization = VisualizationHint.chart("stacked-bar-chart", "tick")
            .with("y", series)
            .with("yFormat", "integer")
            .with("yLabel", "Organisms")
            .with("hideEmpty", true)
            .with("labels", labels)
            .with("colors", colors);

        return entry;
    }

    /**
     * Finds the colour a cause of death is drawn in.
     *
     * @param cause one of {@link DeathCause#CAUSES}
     * @return the colour
     * @throws IllegalStateException if the card names no colour for the cause, which is a cause
     *         added to {@link DeathCause} and not to this card
     */
    private String colorOf(String cause) {
        String color = CAUSE_COLORS.get(cause);
        if (color == null) {
            throw new IllegalStateException("Metric '" + metricId + "': the card has no colour for "
                + "the cause of death '" + cause + "'.");
        }
        return color;
    }
}
