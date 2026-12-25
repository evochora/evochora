package org.evochora.node.processes.http.api.analytics;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.evochora.datapipeline.api.analytics.Aggregation;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsCatalog;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsNotFoundException;
import org.evochora.datapipeline.api.resources.analytics.AnalyticsParquet;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataReader;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.datapipeline.utils.RunIds;
import org.evochora.node.spi.ControllerDependencies;
import org.evochora.node.spi.IController;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.typesafe.config.Config;

import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;

/**
 * HTTP controller of the analyzer: lists the runs of the analytics store, describes what a run
 * holds and hands out the rows of its tables as Parquet.
 * <p>
 * Every answer comes from the {@link IAnalyticsDataReader} the HTTP process binds.
 * <p>
 * <strong>Errors.</strong> A request the store refuses as malformed, an
 * {@link IllegalArgumentException}, is answered with 400 and the message of the exception; a run or
 * table the store does not hold, and a request without a row, with 404; any other failure of the
 * store with 500. The answers are plain text. They are mapped in this controller and not through
 * the exception handlers of the Javalin application, which other controllers register and which
 * apply to every route of the server alike.
 * <p>
 * <strong>Thread Safety:</strong> This controller is thread-safe and can handle concurrent requests.
 */
public class AnalyticsController implements IController {

    /**
     * The settings of an {@link AnalyticsController}, read from its {@code settings} block.
     * <p>
     * {@code plugins} is the list of the analytics plugins, which belongs to the plugins: it is held as it
     * stands and read by {@link CardPlacements}. Without it, the cards have no place of their own.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String MANIFEST_CACHE_TTL_SECONDS = KEYS.add("analytics-manifest-cache-ttl-seconds");
        private static final String PLUGINS = KEYS.add("plugins");

        /** The seconds the manifest of a run is served from the cache. */
        final int manifestCacheTtlSeconds;

        /** The entries of the analytics plugins as they stand, or an empty value without the list. */
        final Optional<List<Config>> plugins;

        /**
         * Reads the settings of the controller.
         *
         * @param reader the reader of the {@code settings} block of the controller
         * @throws InvalidConfigurationException if {@code analytics-manifest-cache-ttl-seconds} is missing
         *                                       or no integer, or {@code plugins} is no list of blocks; the
         *                                       message names the setting
         */
        Settings(ConfigReader reader) {
            manifestCacheTtlSeconds = reader.requiredInt(MANIFEST_CACHE_TTL_SECONDS);
            plugins = reader.optionalFreeBlockList(PLUGINS);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(AnalyticsController.class);

    /** How long the tick range of a run is served from the cache. */
    private static final long RUN_RANGE_TTL_MS = 5000L;

    private final IAnalyticsDataReader reader;
    private final Gson gson = new GsonBuilder().create();

    private final long cacheTtlMs;
    /** Where the analyzer puts each card, from the plugin list this node is configured with. */
    private final CardPlacements placements;
    private final ConcurrentHashMap<String, CacheEntry> manifestCache = new ConcurrentHashMap<>();
    /**
     * The tick range of each run as last read, so that pages watching a growing run cost one read
     * of the store per run and interval however many of them ask. The interval is short: the
     * answer says how far a growing run has come, and a reader watches it grow.
     */
    private final ConcurrentHashMap<String, CacheEntry> runRangeCache = new ConcurrentHashMap<>();
    /**
     * The missing companion tables already reported, by run, card and table, so that the log names
     * each of them once and not again with every manifest rebuilt after the cache ran out.
     */
    private final Set<String> reportedMissingCompanions = ConcurrentHashMap.newKeySet();

    private record CacheEntry(long timestamp, String json) {}

    /**
     * One request to the store, whose failures {@link #answer} turns into an answer.
     */
    @FunctionalInterface
    private interface StoreRequest {
        /**
         * Answers the request.
         *
         * @param ctx The request
         * @throws IOException if the store fails
         */
        void handle(Context ctx) throws IOException;
    }

    /**
     * Constructs a new AnalyticsController.
     *
     * @param dependencies What the HTTP server hands its controllers; it holds the
     *                     {@link IAnalyticsDataReader} to answer from
     * @param settings The settings of this controller, as {@link Settings} reads them
     * @throws InvalidConfigurationException if a setting is missing, unknown or of the wrong type, if an
     *                                       entry of {@code plugins} or its block {@code card} lacks a
     *                                       key it requires or holds one it does not know, or if two
     *                                       entries share a metric id; the message names the setting
     */
    public AnalyticsController(ControllerDependencies dependencies, Config settings) {
        Settings controllerSettings = new Settings(ConfigReader.ofEntry(settings, Settings.KEYS));
        this.reader = dependencies.get(IAnalyticsDataReader.class);
        this.cacheTtlMs = controllerSettings.manifestCacheTtlSeconds * 1000L;
        this.placements = controllerSettings.plugins.map(CardPlacements::new).orElseGet(CardPlacements::none);
    }

    @Override
    public void registerRoutes(RoutesConfig routes, String basePath) {
        routes.get(basePath + "/runs", ctx -> answer(ctx, this::listRuns));
        routes.get(basePath + "/manifest", ctx -> answer(ctx, this::getManifest));
        routes.get(basePath + "/run-range", ctx -> answer(ctx, this::getRunRange));
        routes.get(basePath + "/parquet", ctx -> answer(ctx, this::getParquet));
    }

    /**
     * Answers a request, and answers its failure with the status that says what went wrong.
     *
     * @param ctx     The request
     * @param request What answers it
     */
    private static void answer(Context ctx, StoreRequest request) {
        try {
            request.handle(ctx);
        } catch (IllegalArgumentException e) {
            ctx.status(400).result(e.getMessage());
        } catch (AnalyticsNotFoundException e) {
            ctx.status(404).result(e.getMessage());
        } catch (IOException e) {
            log.error("Analytics request {} failed: {}", ctx.path(), e.getMessage());
            ctx.status(500).result("The analytics store could not answer: " + e.getMessage());
        }
    }

    /**
     * Resolves the run ID from query parameter or falls back to latest.
     * <p>
     * If no runId parameter is provided, returns the most recent simulation run, the first in
     * {@link RunIds#NEWEST_FIRST}. This matches the behavior of the Visualizer controllers for consistency.
     *
     * @param ctx Javalin request context
     * @return Resolved run ID
     * @throws AnalyticsNotFoundException if no run is given and the store holds none
     * @throws IOException                if the store cannot list its runs
     */
    private String resolveRunId(Context ctx) throws IOException {
        String queryRunId = ctx.queryParam("runId");
        if (queryRunId != null && !queryRunId.trim().isEmpty()) {
            return queryRunId.trim();
        }
        return reader.listRunIds().stream()
            .min(RunIds.NEWEST_FIRST)
            .orElseThrow(() -> new AnalyticsNotFoundException("No simulation runs available"));
    }

    /**
     * Lists all simulation runs that have analytics data.
     * <p>
     * Route: GET /runs
     *
     * @param ctx Javalin request context
     * @throws IOException if the store cannot list its runs
     */
    @OpenApi(
        path = "runs",
        methods = {HttpMethod.GET},
        summary = "List simulation runs with analytics",
        description = "Returns every simulation run that has analytics data available: its ID, the short "
            + "label to show for it. Results are sorted newest first.",
        tags = {"analyzer / analytics"},
        responses = {
            @OpenApiResponse(
                status = "200",
                description = "List of run IDs with analytics data",
                content = @OpenApiContent(
                    from = RunInfo[].class,
                    example = """
                        [
                          {"runId": "20251201-14302500-550e8400-e29b-41d4-a716-446655440000", "label": "2025-12-01/14:30:25-0000"},
                          {"runId": "20251130-12000000-abc12345-def6-7890-abcd-ef1234567890", "label": "2025-11-30/12:00:00-7890"}
                        ]
                        """
                )
            ),
            @OpenApiResponse(
                status = "500",
                description = "The analytics store cannot be read",
                content = @OpenApiContent(mimeType = "text/plain")
            )
        }
    )
    private void listRuns(Context ctx) throws IOException {
        List<RunInfo> runs = reader.listRunIds().stream()
            .sorted(RunIds.NEWEST_FIRST)
            .map(runId -> new RunInfo(runId, RunIds.label(runId)))
            .toList();
        ctx.json(runs);
    }

    /**
     * DTO for run information.
     *
     * @param runId identifier of the run, as {@link RunIds} describes it
     * @param label the short name shown for the run, as {@link RunIds#label} builds it
     */
    public record RunInfo(String runId, String label) {}

    /**
     * Returns the ticks a run holds analytics for, across every table of it.
     * <p>
     * Route: GET /run-range?runId=...
     * <p>
     * The tables do not reach equally far - each plugin's rows are written at its own moment - so
     * the run reaches as far as the furthest of them. The answer is cached briefly, so that several
     * open pages watching a growing run cost one read of the store per interval.
     *
     * @param ctx Javalin request context
     * @throws IOException if the store cannot be read
     */
    @OpenApi(
        path = "run-range",
        methods = {HttpMethod.GET},
        summary = "Get the tick range of a run",
        description = "Returns the first and last tick the run holds analytics for, over all of its tables.",
        tags = {"analyzer / analytics"},
        queryParams = {
            @OpenApiParam(name = "runId", description = "Run ID (optional, defaults to latest)", required = false)
        },
        responses = {
            @OpenApiResponse(
                status = "200",
                description = "Tick range of the run",
                content = @OpenApiContent(
                    mimeType = "application/json",
                    example = """
                        {"tickMin": 0, "tickMax": 45290000}
                        """
                )
            ),
            @OpenApiResponse(status = "400", description = "The run ID breaks the rule of names",
                content = @OpenApiContent(mimeType = "text/plain")),
            @OpenApiResponse(status = "404", description = "No run, or no data yet",
                content = @OpenApiContent(mimeType = "text/plain")),
            @OpenApiResponse(status = "500", description = "The analytics store cannot be read",
                content = @OpenApiContent(mimeType = "text/plain"))
        }
    )
    private void getRunRange(Context ctx) throws IOException {
        String runId = resolveRunId(ctx);

        CacheEntry cached = runRangeCache.get(runId);
        if (cached != null && System.currentTimeMillis() - cached.timestamp() < RUN_RANGE_TTL_MS) {
            ctx.contentType("application/json").result(cached.json());
            return;
        }

        Optional<TickRange> range = reader.tickRange(runId);
        if (range.isEmpty()) {
            ctx.status(404).result("No data found for run: " + runId);
            return;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tickMin", range.get().minTick());
        result.put("tickMax", range.get().maxTick());
        String json = gson.toJson(result);
        runRangeCache.put(runId, new CacheEntry(System.currentTimeMillis(), json));
        ctx.contentType("application/json").result(json);
    }

    /**
     * Streams rows of a table as one Parquet file, for client-side DuckDB WASM queries.
     * <p>
     * Route: GET /parquet?table=...&amp;runId=...&amp;tickFrom=...&amp;tickTo=...&amp;interval=...
     * <p>
     * {@code table} is the id of a table; a card names the table it draws. Without
     * {@code interval} the answer holds the table's rows as written; with it, one row per range of
     * that many ticks, as {@link IAnalyticsDataReader#readParquet} describes. The file carries the
     * descriptions of the table and its columns as key-value metadata.
     *
     * @param ctx Javalin request context
     * @throws IOException if the store cannot be read, or holds no such run or table
     */
    @OpenApi(
        path = "parquet",
        methods = {HttpMethod.GET},
        summary = "Get the rows of a table as Parquet",
        description = "Returns rows of a table as one Parquet file, ordered by tick. Without 'interval' the rows "
            + "are returned as written; with it the ticks are cut into ranges of that many ticks, counted from "
            + "'tickFrom' (or tick 0), and each range with a row is answered with one row: summed columns "
            + "summed over the range, the others taken from its first row. A table of events takes no "
            + "interval. The file carries the descriptions of the table and its columns as key-value "
            + "metadata. Use this with client-side DuckDB WASM for flexible local queries.",
        tags = {"analyzer / analytics"},
        queryParams = {
            @OpenApiParam(
                name = "table",
                description = "The id of a table, as a card names it under tableId",
                required = true,
                example = "vital_stats"
            ),
            @OpenApiParam(
                name = "runId",
                description = "Simulation run ID. Optional - defaults to latest run.",
                required = false,
                example = "20251201-14302500-550e8400-e29b-41d4-a716-446655440000"
            ),
            @OpenApiParam(
                name = "tickFrom",
                description = "The smallest tick of a row to return, and the tick the ranges of 'interval' "
                    + "are counted from. Optional.",
                required = false,
                type = Long.class
            ),
            @OpenApiParam(
                name = "tickTo",
                description = "The greatest tick of a row to return. Optional.",
                required = false,
                type = Long.class
            ),
            @OpenApiParam(
                name = "interval",
                description = "The number of ticks one row of the answer covers. Optional - without it every "
                    + "row is returned.",
                required = false,
                type = Long.class,
                example = "10000"
            )
        },
        responses = {
            @OpenApiResponse(
                status = "200",
                description = "Parquet file stream",
                content = @OpenApiContent(mimeType = "application/octet-stream")
            ),
            @OpenApiResponse(
                status = "400",
                description = "Missing table, a parameter that is no whole number, a name that breaks the rule "
                    + "of names, or an interval on a table of events",
                content = @OpenApiContent(mimeType = "text/plain")
            ),
            @OpenApiResponse(
                status = "404",
                description = "No such run or table, or no row in the asked ticks",
                content = @OpenApiContent(mimeType = "text/plain")
            ),
            @OpenApiResponse(
                status = "500",
                description = "The analytics store cannot be read",
                content = @OpenApiContent(mimeType = "text/plain")
            )
        }
    )
    private void getParquet(Context ctx) throws IOException {
        String tableId = ctx.queryParam("table");
        if (tableId == null || tableId.isBlank()) {
            throw new IllegalArgumentException("Missing table parameter");
        }
        Long tickFrom = longParameter(ctx, "tickFrom");
        Long tickTo = longParameter(ctx, "tickTo");
        Long interval = longParameter(ctx, "interval");
        String runId = resolveRunId(ctx);

        long startTime = System.currentTimeMillis();
        try (AnalyticsParquet parquet = reader.readParquet(runId, tableId, tickFrom, tickTo, interval)) {
            if (parquet.rowCount() == 0) {
                ctx.status(404).result("No data available yet for table: " + tableId);
                return;
            }
            ctx.contentType("application/octet-stream");
            ctx.header("Content-Disposition", "attachment; filename=\"" + tableId + ".parquet\"");
            // Short cache to allow quick refresh while simulation is running
            ctx.header("Cache-Control", "max-age=5");
            ctx.header("X-Row-Count", String.valueOf(parquet.rowCount()));
            ctx.header("X-Process-Time-Ms", String.valueOf(System.currentTimeMillis() - startTime));
            send(ctx, parquet.content());
        }
    }

    /**
     * Copies the answer to the client while the request is handled, so that the store's file can
     * be released when the handler ends.
     * <p>
     * A client that goes away during the copy - the analyzer cancels a load the user no longer
     * waits for - leaves the answer unsent, which is no failure of the server and logged at debug
     * level only; a failure to read the answer is one of the store.
     *
     * @param ctx     The request
     * @param content The bytes of the answer
     * @throws IOException if the answer cannot be read
     */
    private static void send(Context ctx, InputStream content) throws IOException {
        OutputStream out = ctx.outputStream();
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = content.read(buffer)) != -1) {
            try {
                out.write(buffer, 0, read);
            } catch (IOException e) {
                log.debug("The answer to {} was not sent completely: {}", ctx.path(), e.getMessage());
                return;
            }
        }
    }

    /**
     * Reads an optional whole-number query parameter.
     *
     * @param ctx  The request
     * @param name The name of the parameter
     * @return The value, or null if the parameter is absent or blank
     * @throws IllegalArgumentException if the parameter is no whole number
     */
    private static Long longParameter(Context ctx, String name) {
        String value = ctx.queryParam(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("The parameter '" + name + "' must be a whole number, got '" + value + "'",
                e);
        }
    }

    /**
     * Returns the manifest of a run: its cards and its tables.
     * <p>
     * Route: GET /manifest?runId=...
     * <p>
     * The manifest is cached for a configurable TTL to reduce store reads.
     *
     * @param ctx Javalin request context
     * @throws IOException if the store cannot be read
     */
    @OpenApi(
        path = "manifest",
        methods = {HttpMethod.GET},
        summary = "Get analytics manifest",
        description = "Returns the manifest of a simulation run: under 'metrics' the cards the "
            + "analyzer draws (name, description, visualization hints), under 'tables' every table "
            + "the analytics plugins write, each with a description of what it holds, its kind, "
            + "the ticks between two of its rows and its columns. Every card names the table it draws "
            + "under 'tableId'; pass a table's id as the table of the parquet endpoint to load it; the Parquet file carries the same "
            + "descriptions as key-value metadata. Response is cached.",
        tags = {"analyzer / analytics"},
        queryParams = {
            @OpenApiParam(
                name = "runId",
                description = "Simulation run ID. Optional - defaults to latest run.",
                required = false,
                example = "20251201-14302500-550e8400-e29b-41d4-a716-446655440000"
            )
        },
        responses = {
            @OpenApiResponse(
                status = "200",
                description = "The cards and tables of the run",
                content = @OpenApiContent(
                    from = Map.class,
                    example = """
                        {
                          "metrics": [
                            {
                              "id": "population",
                              "tableId": "population",
                              "name": "Population Overview",
                              "description": "Living organisms, and how their energy and entropy are spread among them.",
                              "visualization": {
                                "type": "band-chart",
                                "config": {
                                  "x": "tick",
                                  "groups": [
                                    {"name": "Energy", "color": "#4a9eff", "y": ["energy_p10", "energy_p25", "energy_p50", "energy_p75", "energy_p90"]}
                                  ],
                                  "y2": ["alive_count", "bodied_count"]
                                }
                              }
                            }
                          ],
                          "tables": [
                            {
                              "id": "population",
                              "description": "The living organisms at a recorded tick. One row per recorded tick.",
                              "kind": "TIME_SERIES",
                              "tickInterval": 1000,
                              "columns": [
                                {"name": "tick", "type": "BIGINT", "aggregation": "SAMPLE", "description": "The recorded tick the row describes."},
                                {"name": "alive_count", "type": "INTEGER", "aggregation": "SAMPLE", "description": "Organisms alive at the tick."}
                              ]
                            }
                          ]
                        }
                        """
                )
            ),
            @OpenApiResponse(
                status = "400",
                description = "The run ID breaks the rule of names",
                content = @OpenApiContent(mimeType = "text/plain")
            ),
            @OpenApiResponse(
                status = "404",
                description = "No run given and the store holds none",
                content = @OpenApiContent(mimeType = "text/plain")
            ),
            @OpenApiResponse(
                status = "500",
                description = "The analytics store cannot be read",
                content = @OpenApiContent(mimeType = "text/plain")
            )
        }
    )
    private void getManifest(Context ctx) throws IOException {
        String runId = resolveRunId(ctx);

        CacheEntry entry = manifestCache.get(runId);
        if (entry != null && (System.currentTimeMillis() - entry.timestamp < cacheTtlMs)) {
            ctx.contentType("application/json").result(entry.json);
            return;
        }

        AnalyticsCatalog catalog = reader.readCatalog(runId);
        List<ManifestEntry> cards = new ArrayList<>(catalog.cards());
        List<TableInfo> tables = new ArrayList<>(catalog.tables().size());
        for (TableDescription table : catalog.tables()) {
            tables.add(TableInfo.of(table));
        }
        warnAboutMissingCompanions(runId, cards, catalog.tables());

        // A card is not a table: several cards read one table, and a table needs no card.
        // The manifest lists both, the cards for the analyzer and the tables for whoever
        // reads the data itself
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("metrics", placements.apply(cards));
        response.put("tables", tables);
        String responseJson = gson.toJson(response);

        // An empty manifest belongs to a run whose indexer has not written it yet; caching it
        // would hide the cards for a whole TTL once they appear.
        if (!cards.isEmpty()) {
            manifestCache.put(runId, new CacheEntry(System.currentTimeMillis(), responseJson));
        }

        // The same text the cache serves, so that a manifest reads the same whether cached or not
        ctx.contentType("application/json").result(responseJson);
    }

    /**
     * A table as the manifest lists it.
     *
     * @param id           The id of the table, which the parquet endpoint takes as its table
     * @param description  What the table holds and what one row of it is
     * @param kind         What the rows of the table are, which decides how it can be read
     * @param tickInterval The ticks between two rows of the table
     * @param columns      The columns, in the order they stand in a row
     */
    public record TableInfo(String id, String description, TableKind kind, int tickInterval,
                            List<ColumnInfo> columns) {

        /**
         * Lists a table by its description.
         *
         * @param table The description the store holds
         * @return The table as the manifest lists it
         */
        static TableInfo of(TableDescription table) {
            List<ColumnInfo> columns = new ArrayList<>(table.columns().size());
            for (TableDescription.Column column : table.columns()) {
                columns.add(new ColumnInfo(column.name(), column.type(),
                    column.summed() ? Aggregation.SUM : Aggregation.SAMPLE, column.description()));
            }
            return new TableInfo(table.id(), table.description(), table.kind(), table.tickInterval(), columns);
        }
    }

    /**
     * A column of a table as the manifest lists it.
     *
     * @param name        The name of the column
     * @param type        The name of its logical type, as
     *                    {@link org.evochora.datapipeline.api.analytics.ColumnType#getTypeName()}
     *                    gives it
     * @param aggregation How a row of a tick interval holds the column's values of the rows it covers
     * @param description What a value of the column says, with its unit where it has one
     */
    public record ColumnInfo(String name, String type, Aggregation aggregation, String description) {}

    /**
     * Reports every card of a run that reads a companion table the run does not hold.
     * <p>
     * Such a card cannot be drawn, and what is missing is a plugin in the configuration of an
     * indexer - which whoever runs the servers can change and whoever looks at the analyzer
     * possibly cannot, so it is said here, in the server's log. The indexers do not say it: the
     * table may be written by an indexer on another node, and none of them knows what the others
     * write. A run holds a table when the store holds a description of it, also for a plugin that
     * writes no card.
     * <p>
     * A table this node is configured to write is left out of the report even while the run holds
     * nothing under its name: it is on its way rather than a table nobody writes.
     *
     * @param runId  The run the manifest belongs to
     * @param cards  The cards of the run
     * @param tables The tables of the run
     */
    private void warnAboutMissingCompanions(String runId, List<ManifestEntry> cards, List<TableDescription> tables) {
        Set<String> held = new HashSet<>();
        for (TableDescription table : tables) {
            held.add(table.id());
        }
        for (ManifestEntry card : cards) {
            if (card.companions == null) {
                continue;
            }
            for (ManifestEntry.Companion companion : card.companions) {
                if (!held.contains(companion.tableId())
                        && !placements.knowsMetric(companion.tableId())
                        && reportedMissingCompanions.add(runId + "/" + card.id + "/" + companion.tableId())) {
                    log.warn("Run {}: the card '{}' reads the table '{}', which this run holds nothing under and no plugin of this node writes; the card cannot be drawn until an analytics indexer runs a plugin with that metric-id",
                        runId, card.id, companion.tableId());
                }
            }
        }
    }
}
