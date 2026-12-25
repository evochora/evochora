package org.evochora.datapipeline.api.analytics;


/**
 * Data Transfer Object for Analytics Manifest.
 * <p>
 * Describes a metric exposed to the frontend. Contains all information needed
 * for the frontend to:
 * <ol>
 *   <li>Discover available metrics</li>
 *   <li>Load Parquet data</li>
 *   <li>Execute queries (with computed columns)</li>
 *   <li>Render visualizations</li>
 * </ol>
 * <p>
 * The manifest is generated from plugin definitions and cached by the controller.
 */
public class ManifestEntry {
    
    /** Unique metric identifier (e.g., "vital_stats", "population") */
    public String id;

    /**
     * The id of the table this card draws: the table of the plugin that writes the card, under
     * the plugin's metric id. Every card names it; several cards of one plugin, such as a
     * diversity chart and a population chart of the genome plugin, name the same table.
     */
    public String tableId;
    
    /** Human-readable name (e.g., "Birth &amp; Death Rates") */
    public String name;

    /**
     * Title of the analyzer page the card stands on, or {@code null} for a card that stands on none
     * of the configured pages. Where a card stands is a property of the view, not of the run: the node fills
     * this field, {@link #groupId}, {@link #fullWidth} and {@link #order} from its own configuration
     * when it serves the manifest, and the indexer never writes them.
     */
    public String group;

    /**
     * Name of the configuration entry of the page the card stands on, or {@code null} where
     * {@link #group} is {@code null}. It identifies the page: no two pages have the same one, while
     * their titles may be equal.
     */
    public String groupId;

    /** Whether the card takes a row of the dashboard on its own; {@code null} means it does not. */
    public Boolean fullWidth;

    /** Place of the card among all cards, counted from 0 without gaps; filled by the node like {@link #group}. */
    public Integer order;
    
    /** Description of what this metric shows */
    public String description;

    /**
     * Visualization configuration for the frontend.
     * <p>
     * Defines chart type, axes, and styling options.
     */
    public VisualizationHint visualization;
    
    /**
     * Generated SQL query for client-side DuckDB WASM.
     * <p>
     * Contains the full SELECT statement with computed columns (window functions).
     * The placeholder {@code {table}} is replaced by the actual table/file reference.
     * <p>
     * Example:
     * <pre>
     * SELECT tick,
     *        alive_count,
     *        COALESCE(alive_count - LAG(alive_count) OVER (ORDER BY tick), 0) AS growth
     * FROM {table}
     * ORDER BY tick
     * </pre>
     */
    public String generatedQuery;

    /**
     * Whether the browser hands the chart one array per column instead of one object per row.
     * <p>
     * A card drawing a few hundred points reads a few hundred rows, and an object per row costs
     * nothing. A card whose rows carry a second dimension - one row per recording <em>and</em>
     * genome, say - reads hundreds of thousands of them to draw the same points, and building an
     * object for each of them, converting every value in it and collecting them again afterwards
     * takes seconds of the browser's one thread. The values themselves are the same either way.
     * <p>
     * A chart of such an entry takes the columns as they come; {@code null} or {@code false} keeps
     * the rows.
     */
    public Boolean columnar;
    
    /**
     * List of column names in the query output.
     * <p>
     * Used by the frontend to know which columns are available after transformation.
     */
    public java.util.List<String> outputColumns;
    
    /**
     * Maximum number of data points the frontend should load at once (optional).
     * <p>
     * When set, overrides the default pixel-based limit ({@code chartPixelWidth / 2}).
     * Useful for chart types like bar charts where each data point needs more horizontal
     * space, or for metrics with expensive server-side merges where a smaller window
     * reduces load time.
     * <p>
     * If {@code null}, the frontend uses {@code min(5000, chartPixelWidth / 2)}.
     */
    public Integer maxDataPoints;

    /**
     * Path to custom visualizer JavaScript (optional).
     * <p>
     * If set, the frontend loads this script for custom rendering.
     * Relative to the plugin's resource directory.
     */
    public String customVisualizerPath;

    /**
     * The tables this chart reads alongside its own (optional).
     * <p>
     * A metric whose rows only mean something next to other tables names them here: the frontend
     * loads all of them, runs {@link #generatedQuery} on this entry's data and each companion's
     * query on its own, and hands the chart every result. The clade view uses it to read the
     * population of each genome next to the lineage it descends in and next to the mutation that
     * founded it.
     * <p>
     * A companion is loaded with all its rows unless it follows the chart's resolution: a table
     * that carries structure rather than a time series loses its meaning when thinned out.
     * <p>
     * If {@code null} or empty, the chart reads only its own data, which is the common case.
     */
    public java.util.List<Companion> companions;

    /**
     * The columns whose values are counts, added up when a row stands for a tick range.
     * <p>
     * The browser may not drop rows of such a metric to fit a card: a dropped row takes its counts
     * with it, and the chart would then say that fewer were born than were. It says so here so
     * that a card can refuse rather than undercount.
     */
    public java.util.List<String> summedColumns;

    /**
     * One table a chart reads alongside its own data.
     * <p>
     * A companion is read with all its rows unless it follows the chart's resolution: a table
     * carrying structure, such as a lineage, must stay complete, while a table carrying values
     * over time can be read at the tick interval the chart reads its own rows at.
     *
     * @param tableId           the id of the table
     * @param query             SQL query for that table, with the same {@code {table}} placeholder
     *                          {@link #generatedQuery} uses
     * @param followsResolution whether the table is read over the chart's stretch at the tick
     *                          interval the chart reads its own rows at
     * @param columnar          whether the frontend hands the chart one array per column
     *                          instead of one object per row; for a table too large to turn into
     *                          objects, where the per-row objects cost more than the values they
     *                          carry
     */
    public record Companion(String tableId, String query, boolean followsResolution, boolean columnar) {

        /**
         * A companion read with all its rows, row by row.
         *
         * @param tableId the id of the table
         * @param query   SQL query for that table
         */
        public Companion(String tableId, String query) {
            this(tableId, query, false, false);
        }

        /**
         * A companion read row by row.
         *
         * @param tableId           the id of the table
         * @param query             SQL query for that table
         * @param followsResolution whether the table is read over the chart's stretch at the tick
         *                          interval the chart reads its own rows at
         */
        public Companion(String tableId, String query, boolean followsResolution) {
            this(tableId, query, followsResolution, false);
        }
    }
}
