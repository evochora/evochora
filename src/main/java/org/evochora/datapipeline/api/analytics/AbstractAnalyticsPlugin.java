package org.evochora.datapipeline.api.analytics;

import java.util.Optional;

import org.evochora.datapipeline.utils.MetadataConfigHelper;
import org.evochora.util.ConfigReader;

/**
 * Abstract base class for Analytics Plugins.
 * <p>
 * Holds what every plugin has in common and provides default implementations.
 * Subclasses only need to implement:
 * <ul>
 *   <li>{@link #getSchema()} - Define the schema of the table</li>
 *   <li>{@link #extractRows(org.evochora.datapipeline.api.contracts.TickData)} - Extract data from ticks</li>
 *   <li>{@link #getManifestEntry()} - Describe the metric for frontend</li>
 * </ul>
 * <p>
 * The indexer handles all I/O: it hands the rows to the analytics store.
 * <p>
 * <strong>Settings:</strong> A plugin reads the block {@code settings} of its entry through a type
 * {@code Settings} of its own, whose keys begin with those of {@link Settings}, and hands the
 * {@link Settings} every plugin has to the constructor of this class, together with its analysis
 * interval. A plugin whose analysis interval is configured has the setting {@code analysis-interval},
 * which is required and at least 1. A plugin for which only every recorded tick is right hands over
 * {@link #EVERY_RECORDED_TICK} and has no such setting. The name of another metric a plugin builds on
 * is read through {@link #otherMetricId(ConfigReader, String, String)}.
 * <p>
 * <strong>Example:</strong>
 * <pre>{@code
 * public class MyMetricsPlugin extends AbstractAnalyticsPlugin {
 *     private static final class Settings {
 *         private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractAnalyticsPlugin.Settings.KEYS);
 *         private static final String ANALYSIS_INTERVAL = KEYS.add("analysis-interval");
 *
 *         private final int analysisInterval;
 *         private final AbstractAnalyticsPlugin.Settings base;
 *
 *         private Settings(ConfigReader reader) {
 *             analysisInterval = reader.requiredInt(ANALYSIS_INTERVAL, 1);
 *             base = new AbstractAnalyticsPlugin.Settings(reader);
 *         }
 *     }
 *
 *     public MyMetricsPlugin(String metricId, Config settings) {
 *         this(metricId, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
 *     }
 *
 *     private MyMetricsPlugin(String metricId, Settings settings) {
 *         super(metricId, settings.analysisInterval, settings.base);
 *     }
 *
 *     @Override
 *     public TableSchema getSchema() {
 *         return TableSchema.builder()
 *             .column("tick", ColumnType.BIGINT)
 *             .column("count", ColumnType.INTEGER)
 *             .build();
 *     }
 *
 *     @Override
 *     public List<Object[]> extractRows(TickData tick) {
 *         int count = tick.getOrganismsCount();
 *         return List.of(new Object[] { tick.getTickNumber(), count });
 *     }
 *
 *     @Override
 *     public ManifestEntry getManifestEntry() {
 *         ManifestEntry entry = new ManifestEntry();
 *         entry.id = metricId;
 *         entry.name = "My Metric";
 *         // ... configure visualization hints ...
 *         return entry;
 *     }
 * }
 * }</pre>
 */
public abstract class AbstractAnalyticsPlugin implements IAnalyticsPlugin {

    /**
     * The settings every analytics plugin has.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    protected static final class Settings {

        /** The keys of these settings, with which the keys of an implementation begin. */
        public static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String MAX_DATA_POINTS = KEYS.add("max-data-points");

        /**
         * The upper bound of the points a card of the plugin draws; without one the cards have no upper
         * bound.
         */
        private final Optional<Integer> maxDataPoints;

        /**
         * Reads these settings from the block of an implementation.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is of the wrong type; the message names the
         *                                       setting
         */
        public Settings(ConfigReader reader) {
            maxDataPoints = reader.optional(MAX_DATA_POINTS, reader::requiredInt);
        }
    }

    /**
     * The analysis interval of a plugin that analyzes every recorded tick, for one that would lose
     * data with any other: a metric reporting what happened since the previous recorded tick cannot
     * skip one, since what fell into the gap is not reported late, it is not reported at all.
     */
    protected static final int EVERY_RECORDED_TICK = 1;

    /** Context providing access to metadata and run information. */
    protected IAnalyticsContext context;

    /** Unique metric identifier, the name of the plugin's entry. */
    protected final String metricId;

    /** The analysis interval: the plugin analyzes one recorded tick in this many. */
    private final int analysisInterval;

    /**
     * The upper bound of the points a card of this plugin draws; empty where the cards have no upper
     * bound.
     */
    protected final Optional<Integer> maxDataPoints;

    /**
     * The ticks between two rows of the table, computed in {@link #initialize(IAnalyticsContext)}
     * from the run's recording interval and {@link #analysisInterval}. Zero until a context
     * carrying simulation metadata has been supplied.
     */
    private int tickInterval;

    /**
     * Creates the plugin.
     *
     * @param metricId the metric id of the plugin
     * @param analysisInterval the plugin analyzes one recorded tick in this many; at least 1, and
     *                         {@link #EVERY_RECORDED_TICK} for a plugin that must not skip one
     * @param settings the settings every plugin has
     */
    protected AbstractAnalyticsPlugin(String metricId, int analysisInterval, Settings settings) {
        this.metricId = metricId;
        this.analysisInterval = analysisInterval;
        this.maxDataPoints = settings.maxDataPoints;
    }

    /**
     * Reads a setting that names another metric a plugin builds on, such as the table a chart is read
     * next to. Such a setting is required and must not be empty.
     *
     * @param reader the reader of the plugin's settings
     * @param setting the key of the setting
     * @param holds what the named metric holds, for the message
     * @return the metric id the setting names
     * @throws org.evochora.util.InvalidConfigurationException if the setting is missing, of the wrong type or empty; the
     *                                       message names the setting
     */
    protected static String otherMetricId(ConfigReader reader, String setting, String holds) {
        String configured = reader.requiredString(setting).trim();
        if (configured.isEmpty()) {
            throw reader.invalid(setting, "names the metric holding " + holds + " and cannot be empty");
        }
        return configured;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Stores the context for subclass access. Subclasses can override for
     * additional initialization, but must call {@code super.initialize(context)}.
     */
    @Override
    public void initialize(IAnalyticsContext context) {
        this.context = context;
        // A context without metadata is a caller that does not use the tick grid at all - unit
        // tests exercising extractRows. A context WITH metadata must carry the recording interval:
        // deferring that failure would surface it inside the indexer's per-plugin bulkhead, where
        // it would be logged and the metric dropped for the whole run.
        if (context != null) {
            this.tickInterval = computeTickInterval(readRecordingInterval(context));
        }
    }

    /**
     * Reads the run's recording interval - the number of simulation ticks between two ticks
     * written to storage - from the simulation metadata.
     *
     * @param context The analytics context carrying the metadata
     * @return The recording interval in ticks
     * @throws IllegalStateException if the context carries no metadata, or the metadata does not
     *         state a recording interval, since every tick grid derived from it would then be a
     *         guess
     */
    private int readRecordingInterval(IAnalyticsContext context) {
        if (context.getMetadata() == null) {
            throw new IllegalStateException(
                "Metric '" + metricId + "': the analytics context carries no run configuration. "
                + "The recording interval is required to place metric rows on the run's tick grid.");
        }
        return MetadataConfigHelper.requireSamplingInterval(context.getMetadata());
    }

    /**
     * Computes the ticks between two rows of the table: {@code recordingInterval * analysisInterval}.
     * <p>
     * The recording interval turns the configured value into a count of recorded ticks rather
     * than of simulation ticks, so the same configuration yields the same number of rows per
     * recording regardless of how densely the run was recorded.
     *
     * @param recordingInterval Ticks between two recorded ticks
     * @return The ticks between two rows
     * @throws IllegalStateException if the interval exceeds the range of {@code int}
     */
    private int computeTickInterval(int recordingInterval) {
        long interval = (long) recordingInterval * analysisInterval;
        if (interval > Integer.MAX_VALUE) {
            throw new IllegalStateException(
                "Metric '" + metricId + "': the tick interval exceeds the supported range (recording interval "
                + recordingInterval + ", analysis-interval " + analysisInterval + ").");
        }
        return (int) interval;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Default implementation does nothing. Override if cleanup is needed.
     */
    @Override
    public void onFinish() {
        // Default: no cleanup needed
    }
    
    /**
     * {@inheritDoc}
     */
    @Override
    public String getMetricId() {
        return metricId;
    }
    
    /**
     * {@inheritDoc}
     */
    @Override
    public int getAnalysisInterval() {
        return analysisInterval;
    }
    
    /**
     * {@inheritDoc}
     * <p>
     * For a run recording every 100th tick and an analysis interval of 10, it is every 1000th tick.
     */
    @Override
    public int getTickInterval() {
        if (tickInterval == 0) {
            throw new IllegalStateException(
                "Metric '" + metricId + "': the tick interval is unavailable because the plugin "
                + "was initialized without an analytics context.");
        }
        return tickInterval;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Applies common configuration (e.g., {@code max-data-points}) to all entries
     * returned by {@link #getManifestEntry()} or overridden {@code getManifestEntries()}.
     */
    @Override
    public java.util.List<ManifestEntry> getManifestEntries() {
        ManifestEntry entry = getManifestEntry();
        if (entry == null) {
            return java.util.List.of();
        }
        applyCommonConfig(entry);
        return java.util.List.of(entry);
    }

    /**
     * Applies common configuration fields to a manifest entry: the table it draws, this plugin's
     * own, and the settings every card of a plugin shares.
     *
     * @param entry The manifest entry to configure
     */
    protected void applyCommonConfig(ManifestEntry entry) {
        entry.tableId = metricId;
        maxDataPoints.ifPresent(points -> entry.maxDataPoints = points);

        // Counts may not be dropped to fit a card, only added up; the browser has to know which
        // columns those are before it thins anything
        java.util.List<String> summed = getSchema().summedColumnNames();
        if (!summed.isEmpty()) {
            entry.summedColumns = summed;
        }
    }

    /**
     * The common table expressions a windowed query reads its rows through.
     * <p>
     * A card says which stretch of the run it draws, as {@code {from}} and {@code {to}}, and into
     * how many windows at most it cuts it, as {@code {buckets}}. All three come from the page and
     * not from the rows: every card of the analyzer shows the same stretch, and a table whose rows
     * end earlier would otherwise make its card end earlier than the card beside it.
     * <p>
     * The card also says how far apart the ticks of the rows it loaded lie, as {@code {interval}}:
     * the tick interval it asked for, or the table's own where it read the rows as written. A
     * window is a whole number of those intervals wide, counted from {@code {from}}, as the tick
     * ranges of the answer are. A window of any other width holds one row more or less than its
     * neighbour, and a query that adds up counts would draw that as bars rising and falling in
     * turn. The width is rounded up, so the stretch is cut into no more windows than the card
     * asked for, and what does not fill a whole window is left to the last one.
     * <p>
     * {@code window_rows} therefore holds the rows of that stretch and nothing else, each carrying
     * the window it falls into. The last window holds what would fall past it, since a stretch
     * that divides evenly into as many windows as the card asked for puts its very last tick on
     * the edge of one more.
     * <p>
     * {@code windows} holds every window of the stretch, so that a query joins its rows into them
     * and answers for all of them. A window the loaded rows hold nothing in belongs in the answer
     * as an empty one: the table knows nothing there, which is not the same as nothing having
     * happened, and a card that simply ended early would show a shorter stretch than the card
     * beside it.
     *
     * @return the CTEs {@code params}, {@code windows} and {@code window_rows}, to stand first in a
     *         query's {@code WITH}
     */
    protected static String windowSource() {
        return """
            params AS (
                SELECT first_tick, bucket_size,
                       LEAST({buckets}, FLOOR((last_tick - first_tick) / bucket_size) + 1)::BIGINT
                           AS window_count
                FROM (
                    SELECT ({from})::BIGINT AS first_tick,
                           ({to})::BIGINT AS last_tick,
                           (GREATEST(1, CEIL((({to})::BIGINT - ({from})::BIGINT)
                               / {buckets} / {interval})) * {interval})::BIGINT AS bucket_size
                )
            ),
            windows AS (
                SELECT (first_tick + step * bucket_size)::BIGINT AS window_tick
                FROM params, range(0, {buckets}) AS steps(step)
                WHERE step < window_count
            ),
            window_rows AS (
                SELECT *,
                    ((SELECT first_tick FROM params)
                        + LEAST((SELECT window_count FROM params) - 1,
                                FLOOR((tick - (SELECT first_tick FROM params))
                                    / (SELECT bucket_size FROM params)))
                          * (SELECT bucket_size FROM params))::BIGINT AS window_tick
                FROM {table}
                WHERE tick >= ({from})::BIGINT AND tick <= ({to})::BIGINT
            )""";
    }

    // Abstract methods that subclasses MUST implement:
    // - getSchema()
    // - extractRows(TickData)
    // - getManifestEntry()
}
