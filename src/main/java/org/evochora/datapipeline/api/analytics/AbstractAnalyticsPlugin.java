package org.evochora.datapipeline.api.analytics;

import java.util.List;
import java.util.OptionalInt;

import org.evochora.datapipeline.utils.MetadataConfigHelper;
import org.evochora.util.ConfigReader;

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
 * <strong>Settings:</strong> {@link #configure(String, Config)} reads the block {@code settings} of
 * the plugin's entry strictly: it holds {@code analysis-interval} (required, unless the plugin fixes
 * the analysis interval through {@link #fixedAnalysisInterval()}), {@code max-data-points}
 * (optional) and the additional settings the plugin names in {@link #additionalSettings()}, and no
 * other key. A plugin reads the values of its additional settings through {@link #settings()}, and
 * the name of another metric it builds on through {@link #otherMetricId(String, String)}.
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

    /** Context providing access to metadata and run information. */
    protected IAnalyticsContext context;

    /** Unique metric identifier, the {@code metric-id} of the plugin's entry. */
    protected String metricId;

    /**
     * The analysis interval: the plugin analyzes one recorded tick in this many. The configured
     * {@code analysis-interval}, or the value the plugin fixes.
     */
    protected int analysisInterval;

    /**
     * The upper bound of the points a card of this plugin draws, from {@code max-data-points}; empty
     * where the setting is absent, and the cards have no upper bound.
     */
    protected OptionalInt maxDataPoints;

    /** The reader of the plugin's settings, for its additional settings; set by {@link #configure}. */
    private ConfigReader settings;

    /**
     * The ticks between two rows of the table, computed in {@link #initialize(IAnalyticsContext)}
     * from the run's recording interval and {@link #analysisInterval}. Zero until a context
     * carrying simulation metadata has been supplied.
     */
    private int tickInterval;

    /**
     * {@inheritDoc}
     * <p>
     * Reads the settings through {@link AnalyticsPluginSettings}: {@code analysis-interval},
     * {@code max-data-points} and the keys {@link #additionalSettings()} names, and rejects any other
     * key. A plugin for which only one analysis interval is right states it through
     * {@link #fixedAnalysisInterval()}; configuring the setting is then refused rather than obeyed
     * or ignored.
     * <p>
     * Subclasses that read additional settings override this method, call
     * {@code super.configure(metricId, settings)} first and then read them through
     * {@link #settings()} or {@link #otherMetricId(String, String)}.
     *
     * @throws IllegalArgumentException if a setting is missing, unknown or out of range; the
     *                                  message names the metric and the setting
     * @throws IllegalStateException if {@link #additionalSettings()} names a key twice or a common
     *                               setting
     */
    @Override
    public void configure(String metricId, Config settings) {
        this.metricId = metricId;
        AnalyticsPluginSettings read = AnalyticsPluginSettings.fromConfig(
            metricId, settings, fixedAnalysisInterval(), additionalSettings());
        this.analysisInterval = read.analysisInterval();
        this.maxDataPoints = read.maxDataPoints();
        this.settings = read.reader();
    }

    /**
     * The keys of the settings this plugin reads besides {@code analysis-interval} and
     * {@code max-data-points}. The base class accepts them in the block {@code settings} and
     * rejects every other key; the plugin reads their values through {@link #settings()} or
     * {@link #otherMetricId(String, String)}.
     * <p>
     * Called by {@link #configure(String, Config)}, never from a constructor. A plugin defines each
     * key once as a constant and returns those constants here.
     *
     * @return the keys of the plugin's additional settings; empty by default
     */
    protected List<String> additionalSettings() {
        return List.of();
    }

    /**
     * The reader of this plugin's settings, for the plugin's additional settings. Its messages name
     * the metric.
     *
     * @return the reader of the block {@code settings}
     * @throws IllegalStateException if the plugin has not been configured
     */
    protected final ConfigReader settings() {
        if (settings == null) {
            throw new IllegalStateException("The analytics plugin " + getClass().getName()
                + " has not been configured, so it has no settings to read");
        }
        return settings;
    }

    /**
     * Reads a setting that names another metric this plugin builds on, such as the table a chart
     * is read next to. Such a setting is required and must not be empty.
     *
     * @param setting the key of the setting, one of {@link #additionalSettings()}
     * @param holds what the named metric holds, for the message
     * @return the metric id the setting names
     * @throws IllegalArgumentException if the setting is missing or empty; the message names the
     *                                  metric and the setting
     * @throws IllegalStateException if the plugin has not been configured
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a string
     */
    protected final String otherMetricId(String setting, String holds) {
        String configured = settings().requiredString(setting).trim();
        if (configured.isEmpty()) {
            throw new IllegalArgumentException("Metric '" + metricId + "': " + setting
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
     * The analysis interval this metric requires, or {@code null} if it is configured.
     * <p>
     * A metric reporting what happened since the previous recording cannot skip one: what fell
     * into the gap is not reported late, it is not reported at all. Such a metric states its
     * interval here instead of trusting a configuration file to carry it.
     *
     * @return the interval this metric requires, or {@code null}
     */
    protected Fixed fixedAnalysisInterval() {
        return null;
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
        if (maxDataPoints.isPresent()) {
            entry.maxDataPoints = maxDataPoints.getAsInt();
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
