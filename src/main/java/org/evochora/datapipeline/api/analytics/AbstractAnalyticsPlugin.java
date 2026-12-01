package org.evochora.datapipeline.api.analytics;

import org.evochora.datapipeline.utils.MetadataConfigHelper;

import com.typesafe.config.Config;

/**
 * Abstract base class for Analytics Plugins.
 * <p>
 * Handles common configuration and provides default implementations.
 * Subclasses only need to implement:
 * <ul>
 *   <li>{@link #getSchema()} - Define the schema of the table</li>
 *   <li>{@link #extractRows(org.evochora.datapipeline.api.contracts.TickData)} - Extract data from ticks</li>
 *   <li>{@link #getManifestEntry()} - Describe the metric for frontend</li>
 * </ul>
 * <p>
 * The indexer handles all I/O: it hands the rows to the analytics store.
 * <p>
 * <strong>Example:</strong>
 * <pre>{@code
 * public class MyMetricsPlugin extends AbstractAnalyticsPlugin {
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
    
    /** Plugin configuration from HOCON. */
    protected Config config;
    
    /** Context providing access to metadata and run information. */
    protected IAnalyticsContext context;
    
    /** Unique metric identifier (from config). */
    protected String metricId;
    
    /** Sampling interval: process every Nth recorded tick. Default is 1 (every recorded tick). */
    protected int samplingInterval = 1;
    
    /** Maximum data points the frontend should load at once. Null means frontend default. */
    protected Integer maxDataPoints = null;

    /**
     * The ticks between two rows of the table, computed in {@link #initialize(IAnalyticsContext)}
     * from the run's recording interval and {@link #samplingInterval}. Zero until a context
     * carrying simulation metadata has been supplied.
     */
    private int tickInterval;
    
    /**
     * {@inheritDoc}
     * <p>
     * Reads standard configuration:
     * <ul>
     *   <li>{@code metricId} - Required unique identifier</li>
     *   <li>{@code samplingInterval} - Optional, default 1 (every recorded tick)</li>
     * </ul>
     * A plugin for which only one sampling interval is right states it through
     * {@link #fixedSamplingInterval()}; configuring the option is then refused rather than obeyed
     * or ignored.
     * <ul>
     *   <li>{@code maxDataPoints} - Optional, default null (frontend decides)</li>
     * </ul>
     * Subclasses can override to read additional config, but must call {@code super.configure(config)}.
     */
    @Override
    public void configure(Config config) {
        this.config = config;
        this.metricId = config.getString("metricId");
        this.samplingInterval = settle(config, "samplingInterval", fixedSamplingInterval(), samplingInterval);
        if (config.hasPath("maxDataPoints")) {
            this.maxDataPoints = config.getInt("maxDataPoints");
        }
    }

    /**
     * Reads the name of a table a chart is read next to, for a plugin whose manifest names companions.
     *
     * @param config the plugin's configuration
     * @param option the option naming the metric
     * @param holds what the named table holds, for the message
     * @param fallback the name to keep when the option is absent
     * @return the metric id to load that table under
     * @throws IllegalArgumentException if the option is configured empty
     */
    protected String companionMetricId(Config config, String option, String holds, String fallback) {
        if (!config.hasPath(option)) {
            return fallback;
        }
        String configured = config.getString(option).trim();
        if (configured.isEmpty()) {
            throw new IllegalArgumentException("Metric '" + metricId + "': " + option
                + " names the metric holding " + holds + ", and cannot be empty.");
        }
        return configured;
    }

    /**
     * A value a plugin sets itself, with the reason it cannot be configured.
     *
     * @param value  the value that holds for this metric
     * @param reason what about the metric makes any other value wrong, phrased to follow
     *               "cannot be configured, because ..."
     */
    public record Fixed(int value, String reason) { }

    /**
     * The sampling interval this metric requires, or {@code null} if it may be configured.
     * <p>
     * A metric reporting what happened since the previous recording cannot skip one: what fell
     * into the gap is not reported late, it is not reported at all. Such a metric states its
     * interval here instead of trusting a configuration file to carry it.
     *
     * @return the interval this metric requires, or {@code null}
     */
    protected Fixed fixedSamplingInterval() {
        return null;
    }

    /**
     * Determines an option's value from what the plugin fixes and what the configuration says.
     * <p>
     * A configured value is refused wherever the plugin fixes one - including a value that agrees.
     * Two places stating the same number are two places that can come to differ, and the one in
     * the configuration file would then win silently over the one the code needs.
     *
     * @param config   the plugin's configuration
     * @param option   the option's name
     * @param fixed    what the plugin fixes, or {@code null}
     * @param fallback the value to keep when neither fixes nor configures it
     * @return the value to use
     * @throws IllegalArgumentException if the option is configured although the plugin fixes it,
     *         or if a configured value is below one
     */
    private int settle(Config config, String option, Fixed fixed, int fallback) {
        if (fixed == null) {
            return config.hasPath(option) ? requireAtLeastOne(config.getInt(option), option) : fallback;
        }
        if (config.hasPath(option)) {
            throw new IllegalArgumentException("Metric '" + metricId + "': " + option
                + " is " + fixed.value() + " for this metric and cannot be configured, because "
                + fixed.reason() + ". Remove it from the configuration.");
        }
        return fixed.value();
    }

    /**
     * Rejects a configured interval below one.
     * <p>
     * The interval is used as a divisor, where a zero turns into an arithmetic failure per
     * batch. Rejecting the
     * value where it is read names the metric and the option; failing later names neither.
     *
     * @param value  The configured value
     * @param option The option name, for the error message
     * @return The value, if it is at least one
     * @throws IllegalArgumentException if the value is below one
     */
    private int requireAtLeastOne(int value, String option) {
        if (value < 1) {
            throw new IllegalArgumentException(
                "Metric '" + metricId + "': " + option + " must be at least 1, but is " + value + ".");
        }
        return value;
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
     * Computes the ticks between two rows of the table: {@code recordingInterval * samplingInterval}.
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
        long interval = (long) recordingInterval * samplingInterval;
        if (interval > Integer.MAX_VALUE) {
            throw new IllegalStateException(
                "Metric '" + metricId + "': the tick interval exceeds the supported range (recordingInterval="
                + recordingInterval + ", samplingInterval=" + samplingInterval + ").");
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
    public int getSamplingInterval() {
        return samplingInterval;
    }
    
    /**
     * {@inheritDoc}
     * <p>
     * For a run recording every 100th tick and a samplingInterval of 10, it is every 1000th tick.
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
     * Applies common configuration (e.g., {@code maxDataPoints}) to all entries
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
        if (maxDataPoints != null) {
            entry.maxDataPoints = maxDataPoints;
        }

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
