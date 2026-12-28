package org.evochora.datapipeline.api.analytics;

import java.util.Collections;
import org.evochora.datapipeline.api.delta.ICellStateSource;

import java.util.List;

import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;

/**
 * Interface for Analytics Plugins.
 * <p>
 * Plugins define WHAT data to extract, while the indexer hands the rows to the analytics store,
 * which decides how they are kept. This separation keeps plugins simple
 * and focuses them on domain logic.
 * <p>
 * <strong>Construction:</strong> {@link AnalyticsPluginDefinition} builds a plugin through its public
 * constructor {@code (String metricId, Config settings)}, with the name of the plugin's entry in the
 * block of analytics plugins and the entry's block {@code settings}. The constructor reads the settings
 * through {@link org.evochora.util.ConfigReader}, which reports a setting that is missing, unknown or
 * out of its range.
 * <p>
 * <strong>Minimal Plugin Implementation:</strong> The constructor is shown at
 * {@link AbstractAnalyticsPlugin}.
 * <pre>{@code
 * public class MyMetricsPlugin extends AbstractAnalyticsPlugin {
 *     @Override
 *     public TableSchema getSchema() {
 *         return TableSchema.builder()
 *             .column("tick", ColumnType.BIGINT)
 *             .column("value", ColumnType.DOUBLE)
 *             .build();
 *     }
 *
 *     @Override
 *     public List<Object[]> extractRows(TickData tick) {
 *         return List.of(new Object[] { tick.getTickNumber(), computeValue(tick) });
 *     }
 *
 *     @Override
 *     public ManifestEntry getManifestEntry() { ... }
 * }
 * }</pre>
 * <p>
 * Instances are created per-service, so they do NOT need to be thread-safe.
 */
public interface IAnalyticsPlugin extends IMemoryEstimatable {
    
    /**
     * Initialize plugin for a specific run.
     * <p>
     * Called once per run (or per service start). Use for any per-run setup.
     *
     * @param context Provides access to metadata and run information
     */
    void initialize(IAnalyticsContext context);
    
    /**
     * Returns the schema of this plugin's table: its columns and their types.
     * <p>
     * The indexer describes the table to the analytics store from this schema, and the store
     * holds every row to it.
     * <p>
     * <strong>Important:</strong> The schema must match the row arrays returned by
     * {@link #extractRows(TickData)} in both column count and type order.
     *
     * @return The schema of the table
     * @throws IllegalStateException if the plugin {@linkplain #needsRunForSchema() needs the run} for
     *         its schema and has not been initialized with one
     */
    TableSchema getSchema();

    /**
     * Indicates whether the schema of this plugin depends on the run, so that {@link #getSchema()}
     * can answer only after {@link #initialize(IAnalyticsContext)}.
     * <p>
     * {@link AnalyticsPluginDefinition#build()} asks for the schema of every other plugin when it
     * builds it, so that a plugin without one is found at the start. The schema of a plugin that
     * returns {@code true} is checked once it has been initialized. Such a plugin overrides
     * {@link #columnTypes(SimulationParameters)} as well.
     *
     * @return {@code true} if the schema depends on the run, {@code false} otherwise
     */
    default boolean needsRunForSchema() {
        return false;
    }

    /**
     * Returns the types of the values of one row for a simulation of the given parameters.
     * <p>
     * It is for the indexer's estimate of the rows it holds, which is made before the plugin has
     * been initialized. The default takes the types from {@link #getSchema()}.
     *
     * @param params Parameters of the simulation
     * @return The type of each column, in the order of the columns
     */
    default List<ColumnType> columnTypes(SimulationParameters params) {
        return getSchema().getColumns().stream().map(TableSchema.Column::type).toList();
    }
    
    /**
     * Extracts row data from a single tick.
     * <p>
     * The indexer calls this for each tick (after sampling), collects the rows
     * and hands them to the analytics store.
     * <p>
     * Each {@code Object[]} in the returned list represents one row. The array
     * elements must match the schema column types:
     * <ul>
     *   <li>{@link ColumnType#BIGINT} → {@code Long}</li>
     *   <li>{@link ColumnType#INTEGER} → {@code Integer}</li>
     *   <li>{@link ColumnType#DOUBLE} → {@code Double}</li>
     *   <li>{@link ColumnType#VARCHAR} → {@code String}</li>
     *   <li>{@link ColumnType#BOOLEAN} → {@code Boolean}</li>
     * </ul>
     * <p>
     * <strong>Multiple Rows:</strong> Return multiple rows if a single tick produces
     * multiple data points (e.g., per-species breakdown).
     * <p>
     * <strong>No Data:</strong> Return empty list if this tick should be skipped
     * (beyond normal sampling).
     *
     * <p>
     * <strong>Not every plugin can answer this.</strong> One that declares
     * {@link #needsEnvironmentData()} is handed its cells through
     * {@link #extractRows(TickData, ICellStateSource)} and has nothing to read here - the tick's
     * cell columns are empty by then. Such a plugin implements that overload instead and throws
     * from this one rather than returning a composition counted over no cells.
     *
     * @param tick The tick data to process
     * @return List of rows (each row is Object[] matching schema), or empty list
     * @throws IllegalStateException if the plugin reads the environment and therefore cannot work
     *         from the tick alone
     */
    List<Object[]> extractRows(TickData tick);

    /**
     * Extracts rows for a tick whose environment is available as a state rather than as cell
     * columns on the {@link TickData}.
     * <p>
     * <strong>This is the one entry point a caller needs.</strong> It is right for every plugin:
     * one that reads cells implements it, and for the others the default below ignores the state
     * and delegates to {@link #extractRows(TickData)}. Calling that one directly instead means
     * choosing per plugin whether it may be called at all, and getting it wrong throws.
     * <p>
     * The state belongs to the caller and is reused for the next tick, so a plugin must read what
     * it needs during the call and must not keep a reference.
     * <p>
     * The caller copies a returned row before the next call, so a plugin may hand out the same
     * array for every recorded tick.
     *
     * @param tick  the tick's data; its cell columns are empty
     * @param cells the tick's environment
     * @return List of rows (each row is Object[] matching schema), or empty list
     */
    default List<Object[]> extractRows(TickData tick, ICellStateSource cells) {
        return extractRows(tick);
    }

    /**
     * Called when indexer shuts down or finishes a run.
     * <p>
     * Use for any cleanup. Note: The indexer handles Parquet flushing automatically.
     */
    void onFinish();

    /**
     * Returns the manifest entry describing the metric generated by this plugin.
     * <p>
     * The indexer writes this to {@code {metric_id}/metadata.json} (idempotently).
     * The manifest tells the frontend how to discover and visualize this metric.
     *
     * @return The manifest entry, or null if plugin produces no visible metric
     */
    ManifestEntry getManifestEntry();

    /**
     * Returns all manifest entries for this plugin.
     * <p>
     * Most plugins produce a single manifest entry. Override this method to produce
     * multiple entries (e.g., a merged plugin that generates multiple charts from
     * the same underlying data).
     * <p>
     * Default implementation wraps {@link #getManifestEntry()} into a singleton list.
     *
     * @return List of manifest entries (may be empty, never null)
     */
    default List<ManifestEntry> getManifestEntries() {
        ManifestEntry entry = getManifestEntry();
        return entry != null ? List.of(entry) : List.of();
    }
    
    /**
     * Returns the unique metric identifier for this plugin.
     * <p>
     * Used by the indexer for:
     * <ul>
     *   <li>The id of the plugin's table in the analytics store</li>
     *   <li>Logging and error messages</li>
     *   <li>Manifest aggregation</li>
     * </ul>
     *
     * @return The metric ID (e.g., "population", "energy", "spatial")
     */
    String getMetricId();
    
    /**
     * Returns the analysis interval, counted in recorded ticks.
     * <p>
     * A run does not record every simulation tick: the simulation engine writes every
     * {@code recordingInterval}-th tick to storage, and those recorded ticks are all an analytics
     * plugin can ever see. This value selects among them - 1 means every recorded tick, 10 means
     * every tenth recorded tick. The resulting distance in simulation ticks is therefore
     * {@code recordingInterval * analysisInterval}, which is what {@link #getTickInterval()}
     * returns.
     * <p>
     * Counting recorded ticks rather than simulation ticks keeps the configured value meaningful
     * across runs of differing recording density: it always means "one row per N recordings",
     * never "a value that silently has no effect because the run records less often than it asks
     * for".
     *
     * @return Analysis interval in recorded ticks (1 = every recorded tick)
     */
    int getAnalysisInterval();

    /**
     * Returns the ticks between two rows of this plugin's table: the run's recording interval
     * times {@link #getAnalysisInterval()}.
     * <p>
     * This is the value the indexer matches tick numbers against: a recorded tick is handed to
     * the plugin when {@code tickNumber % getTickInterval() == 0}. Being a function of the tick
     * number alone, it is independent of the order in which chunks arrive and of how many
     * indexer instances share the work.
     *
     * @return The ticks between two rows of the table
     * @throws IllegalStateException if the plugin was initialized without simulation metadata, so
     *         that the run's recording interval is unknown
     */
    int getTickInterval();

    /**
     * Returns the query specification for query-time transformations.
     * <p>
     * The QuerySpec defines:
     * <ul>
     *   <li>Base columns (stored in Parquet)</li>
     *   <li>Computed columns (calculated via SQL window functions)</li>
     *   <li>Output columns (what the query returns)</li>
     * </ul>
     * <p>
     * The controller uses this to generate SQL for both server-side queries
     * and client-side DuckDB WASM.
     * <p>
     * Default implementation returns a passthrough spec (no transformations).
     *
     * @return Query specification, or null for passthrough
     */
    default QuerySpec getQuerySpec() {
        return QuerySpec.passthrough(getSchema());
    }
    
    /**
     * Indicates whether this plugin requires access to environment (cell) data.
     * <p>
     * Plugins that return {@code false} (the default) only need organism data, which
     * is available directly in deltas without expensive decompression. The indexer
     * uses this to optimize processing: environment data is only reconstructed for
     * ticks where at least one plugin needs it.
     * <p>
     * <strong>Performance Impact:</strong> Reconstructing environment data requires
     * iterating over all cells in the world (potentially millions). Plugins that
     * only analyze organisms should return {@code false} to avoid this overhead.
     * <p>
     * <strong>When to return true:</strong>
     * <ul>
     *   <li>Plugin reads cells through {@link #extractRows(TickData, ICellStateSource)}</li>
     *   <li>Plugin analyzes spatial distribution of molecules</li>
     *   <li>Plugin counts molecule types</li>
     * </ul>
     * <p>
     * A plugin that returns {@code true} is called through
     * {@link #extractRows(TickData, ICellStateSource)} and receives the reconstructed cells there;
     * the {@link TickData} it gets carries no cell columns.
     *
     * @return {@code true} if this plugin needs environment data, {@code false} otherwise
     */
    default boolean needsEnvironmentData() {
        return false;
    }

    /**
     * States the most rows this plugin returns for a span of consecutive simulation ticks.
     * <p>
     * It is for the indexer's estimate of the rows it holds until a commit hands them to the
     * analytics store; nothing checks rows against it. A plugin that returns more rows than it
     * stated makes the estimate too low, and its rows are still written.
     * <p>
     * The default is one row for every recorded tick of the span the plugin reads: the span
     * divided by the simulation's {@code sampling-interval} times {@link #getAnalysisInterval()},
     * rounded up. A plugin with a row per organism, per genome or per event overrides it and
     * derives the bound from the parameters of the simulation.
     *
     * @param params Parameters of the simulation
     * @param ticks  The number of consecutive simulation ticks
     * @return The most rows the plugin returns for them
     */
    default long maxRowsIn(SimulationParameters params, long ticks) {
        return Math.ceilDiv(ticks, (long) params.samplingInterval() * getAnalysisInterval());
    }

    /**
     * Estimates the worst-case heap memory usage for this plugin's internal state.
     * <p>
     * The default implementation returns an empty list, assuming no significant
     * internal state. Stateful plugins (e.g., those tracking lineage or history)
     * MUST override this method to provide an accurate estimate based on the
     * provided simulation parameters.
     *
     * @param params Parameters of the simulation (e.g., max organisms, world size).
     * @return A list of memory estimates for different components of the plugin's state.
     *         Returns an empty list by default if the plugin is stateless.
     */
    @Override
    default List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
        return Collections.emptyList();
    }
}
