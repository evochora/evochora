package org.evochora.node.processes.http.api.visualizer;

import com.typesafe.config.Config;
import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.resources.database.IDatabaseReader;
import org.evochora.datapipeline.api.resources.database.MetadataNotFoundException;
import org.evochora.datapipeline.api.resources.database.OrganismNotFoundException;
import org.evochora.datapipeline.api.resources.database.dto.LineageMutations;
import org.evochora.datapipeline.api.resources.database.dto.OrganismStaticInfo;
import org.evochora.datapipeline.api.resources.database.dto.OrganismTickDetails;
import org.evochora.datapipeline.api.resources.database.TickNotFoundException;
import org.evochora.datapipeline.api.resources.database.dto.OrganismTickSummary;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.datapipeline.utils.MetadataConfigHelper;
import org.evochora.runtime.model.EnvironmentProperties;

import org.evochora.node.processes.http.api.pipeline.dto.ErrorResponseDto;
import org.evochora.node.processes.http.api.visualizer.descent.AncestryIndexes;
import org.evochora.node.processes.http.api.visualizer.descent.DescentQuery;
import org.evochora.node.processes.http.api.visualizer.descent.RootRequest;
import org.evochora.node.processes.http.api.visualizer.dto.DescentDto;
import org.evochora.node.processes.http.api.visualizer.dto.OrganismDetailsResponseDto;
import org.evochora.node.processes.http.api.visualizer.dto.OrganismMutationsResponseDto;
import org.evochora.node.processes.http.api.visualizer.dto.OrganismsResponseDto;
import org.evochora.node.spi.ControllerDependencies;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.List;

/**
 * HTTP controller for organism data visualization.
 * <p>
 * Provides REST API endpoints for retrieving organism summaries and detailed state
 * for the visualizer. Uses the indexed organism tables (organisms, organism_states)
 * as data source via {@link IDatabaseReader}.
 * <p>
 * Key features:
 * <ul>
 *   <li>Tick-based organism listing for grid and dropdown views, with the descent of the
 *       listed organisms from a root on request</li>
 *   <li>Per-organism detailed state for sidebar view</li>
 *   <li>Run ID resolution (query parameter → latest run)</li>
 *   <li>HTTP caching with ETags, as the settings of each endpoint say</li>
 *   <li>Comprehensive error handling (400/404/429/500)</li>
 * </ul>
 * <p>
 * Thread Safety: This controller is thread-safe and can handle concurrent requests.
 */
public class OrganismController extends VisualizerBaseController {

    /**
     * The settings of an {@link OrganismController}, read from its {@code settings} block. Every
     * setting is required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String HTTP_CACHE = KEYS.add("http-cache");
        private static final String DESCENT = KEYS.add("descent");

        private static final ConfigReader.Keys DESCENT_KEYS = new ConfigReader.Keys();
        private static final String ATTRIBUTION_ARRAYS = DESCENT_KEYS.add("attribution-arrays");
        private static final String KEEP_IDLE_MINUTES = DESCENT_KEYS.add("keep-idle-minutes");

        private static final ConfigReader.Keys HTTP_CACHE_KEYS = new ConfigReader.Keys();
        private static final String ORGANISMS = HTTP_CACHE_KEYS.add("organisms");
        private static final String ORGANISM_DETAILS = HTTP_CACHE_KEYS.add("organism-details");
        private static final String ORGANISM_MUTATIONS = HTTP_CACHE_KEYS.add("organism-mutations");
        private static final String TICKS = HTTP_CACHE_KEYS.add("ticks");

        /** How the organisms of a tick are cached. */
        private final CacheConfig organismsCache;

        /** How the details of an organism are cached. */
        private final CacheConfig organismDetailsCache;

        /** How the mutations of a lineage are cached. */
        private final CacheConfig organismMutationsCache;

        /** How the first and last tick with organisms are cached. */
        private final CacheConfig ticksCache;

        /** How many roots of a run keep their organism-to-line array. */
        private final int attributionArrays;

        /** After how many minutes without a request the ancestry of a run may be dropped. */
        private final int keepIdleMinutes;

        /**
         * Reads the settings of the controller.
         *
         * @param reader the reader of the {@code settings} block of the controller
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, negative, of the wrong type or, in a
         *                                       nested block, unknown; the message names the setting
         */
        private Settings(final ConfigReader reader) {
            final ConfigReader httpCache = reader.block(HTTP_CACHE, HTTP_CACHE_KEYS);
            organismsCache = CacheConfig.read(httpCache, ORGANISMS);
            organismDetailsCache = CacheConfig.read(httpCache, ORGANISM_DETAILS);
            organismMutationsCache = CacheConfig.read(httpCache, ORGANISM_MUTATIONS);
            ticksCache = CacheConfig.read(httpCache, TICKS);
            final ConfigReader descent = reader.block(DESCENT, DESCENT_KEYS);
            attributionArrays = descent.requiredInt(ATTRIBUTION_ARRAYS, 0);
            keepIdleMinutes = descent.requiredInt(KEEP_IDLE_MINUTES, 0);
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(OrganismController.class);

    /** The settings of this controller, read when it is built. */
    private final Settings settings;

    /** The parent arrays of the runs asked about, which the descent of a tick is answered from. */
    private final AncestryIndexes ancestryIndexes;

    /**
     * Constructs a new OrganismController.
     *
     * @param dependencies What the HTTP server hands its controllers; it holds the reader provider of
     *                     the database.
     * @param settings The settings of this controller, as {@link Settings} reads them.
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown, negative or of the wrong
     *                                       type; the message names the setting
     */
    public OrganismController(final ControllerDependencies dependencies, final Config settings) {
        super(dependencies);
        this.settings = new Settings(ConfigReader.ofEntry(settings, Settings.KEYS));
        this.ancestryIndexes = new AncestryIndexes(databaseProvider, this.settings.attributionArrays,
            this.settings.keepIdleMinutes);
    }

    /**
     * Stops the thread that reads the ancestry of the runs, waiting for a running page to end.
     */
    @Override
    public void close() {
        ancestryIndexes.close();
    }

    @Override
    public void registerRoutes(final RoutesConfig routes, final String basePath) {
        final String listPath = (basePath + "/{tick}").replaceAll("//", "/");
        final String detailPath = (basePath + "/{tick}/{organismId}").replaceAll("//", "/");
        final String mutationsPath = (basePath + "/{tick}/{organismId}/mutations").replaceAll("//", "/");
        final String ticksPath = (basePath + "/ticks").replaceAll("//", "/");

        LOGGER.debug("Registering organism endpoints: list={}, detail={}, mutations={}, ticks={}",
            listPath, detailPath, mutationsPath, ticksPath);

        // IMPORTANT: Register /ticks BEFORE /{tick} to avoid path parameter conflict
        // Javalin matches routes in registration order, so /ticks must come first
        routes.get(ticksPath, ctx -> answer(ctx, this::getTicks));
        routes.get(listPath, ctx -> answer(ctx, this::getOrganismsAtTick));
        routes.get(detailPath, ctx -> answer(ctx, this::getOrganismDetails));
        routes.get(mutationsPath, ctx -> answer(ctx, this::getOrganismMutations));
    }

    /**
     * Handles GET requests for all organisms that are alive at a specific tick.
     * <p>
     * Route: GET /visualizer/api/organisms/{tick}?runId=...&amp;root=&lt;id|all|auto&gt;
     * <p>
     * With {@code root}, the answer also carries how the organisms of the tick descend from that
     * root, answered by {@link DescentQuery} from the run's ancestry index. The request never
     * waits for the index: while it is being read the descent says so and carries no lines.
     * With HTTP caching enabled, the ETag of an answer with a root names the root as requested,
     * the state, version, cursor and newest total of the index, and the death tick of the root
     * the answer names; an {@code auto} root is resolved before the ETag is known.
     * <p>
     * Response format:
     * <pre>
     * {
     *   "organisms": [ OrganismTickSummary... ],
     *   "totalOrganismCount": 4711,
     *   "descent": { "state": "ready", "progress": 1.0, "organismsInRun": 5120,
     *                "root": {...}, "lines": [...], "up": {...},
     *                "lineOf": { "4711": 12, ... } }    (only with root)
     * }
     * </pre>
     *
     * @param ctx The Javalin context containing request and response data.
     * @throws IllegalArgumentException if the tick or the root parameter is invalid
     * @throws NoRunIdException if no run ID is available
     * @throws OrganismNotFoundException if the requested root is not indexed
     * @throws SQLException if database operations fail
     */
    @OpenApi(
        path = "{tick}",
        methods = {HttpMethod.GET},
        summary = "Get all organisms at a specific tick",
        description = "Returns a list of all organisms that are alive at the specified tick",
        tags = {"visualizer / organism"},
        pathParams = {
            @OpenApiParam(name = "tick", description = "The tick number", required = true, type = Long.class)
        },
        queryParams = {
            @OpenApiParam(name = "runId", description = "Optional simulation run ID (defaults to latest run)", required = false),
            @OpenApiParam(name = "root", description = "Optional root of descent: an organism id, 'all' for the virtual root above the founders, or 'auto' for the common ancestor of the organisms alive at the tick. With it, the answer carries a 'descent' object.", required = false)
        },
        responses = {
            @OpenApiResponse(status = "200", description = "OK", content = @OpenApiContent(from = OrganismsResponseDto.class)),
            @OpenApiResponse(status = "304", description = "Not Modified (cached response, ETag matches)"),
            @OpenApiResponse(status = "400", description = "Bad request (invalid tick or root)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "404", description = "Not found (run ID or root organism not found)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "429", description = "Too many requests (connection pool exhausted)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "500", description = "Internal server error (database error)", content = @OpenApiContent(from = ErrorResponseDto.class))
        }
    )
    void getOrganismsAtTick(final Context ctx) throws SQLException, TickNotFoundException, OrganismNotFoundException {
        final long tickNumber = parseTickNumber(ctx.pathParam("tick"));
        final String rootParam = ctx.queryParam("root");
        final RootRequest root = rootParam == null ? null : RootRequest.parse(rootParam);
        final String runId = resolveRunId(ctx);

        LOGGER.debug("Retrieving organisms for tick={} runId={} root={}", tickNumber, runId, rootParam);

        final CacheConfig cacheConfig = settings.organismsCache;

        try (final IDatabaseReader reader = databaseProvider.createReader(runId)) {
            final String baseTag = "\"" + runId + "_" + tickNumber;
            if (root == null) {
                if (applyCacheHeaders(ctx, cacheConfig, baseTag + "\"")) {
                    return;
                }
                final List<OrganismTickSummary> organisms = reader.readOrganismsAtTick(tickNumber);
                final int totalOrganismCount = reader.readTotalOrganismsCreated(tickNumber);
                ctx.status(HttpStatus.OK).json(new OrganismsResponseDto(organisms, totalOrganismCount, null));
                return;
            }

            final int totalOrganismCount = reader.readTotalOrganismsCreated(tickNumber);
            final DescentQuery.View view = ancestryIndexes.forRun(runId).view(totalOrganismCount);
            final OrganismStaticInfo rootInfo = view.rootInfo(root, reader);

            if (root.kind() == RootRequest.Kind.AUTO) {
                // The root is known only once the descent is worked out, and the ETag names it
                final List<OrganismTickSummary> organisms = reader.readOrganismsAtTick(tickNumber);
                final DescentDto descent = view.describe(root, rootInfo, organisms, reader);
                final Long deathTick = descent.root() == null ? null : descent.root().deathTick();
                if (applyCacheHeaders(ctx, cacheConfig, baseTag + view.cacheKey(root, deathTick) + "\"")) {
                    return;
                }
                ctx.status(HttpStatus.OK).json(new OrganismsResponseDto(organisms, totalOrganismCount, descent));
                return;
            }

            final Long deathTick = rootInfo == null ? null : rootInfo.deathTick;
            if (applyCacheHeaders(ctx, cacheConfig, baseTag + view.cacheKey(root, deathTick) + "\"")) {
                return;
            }
            final List<OrganismTickSummary> organisms = reader.readOrganismsAtTick(tickNumber);
            final DescentDto descent = view.describe(root, rootInfo, organisms, reader);
            ctx.status(HttpStatus.OK).json(new OrganismsResponseDto(organisms, totalOrganismCount, descent));
        } catch (OrganismNotFoundException e) {
            throw e;
        } catch (RuntimeException e) {
            handleDatabaseException(e, runId, "organisms");
        } catch (SQLException e) {
            if (isSchemaNotFound(e)) {
                throw new NoRunIdException("Run ID not found: " + runId);
            }
            throw e;
        }
    }

    /**
     * Handles GET requests for full organism details at a specific tick.
     * <p>
     * Route: GET /visualizer/api/organisms/{tick}/{organismId}?runId=...
     * <p>
     * Response format:
     * <pre>
     * {
     *   "organismId": 1,
     *   "tick": 1234,
     *   "staticInfo": { ... },
     *   "state": { ... }
     * }
     * </pre>
     *
     * @param ctx The Javalin context containing request and response data.
     * @throws IllegalArgumentException if tick or organismId are invalid
     * @throws NoRunIdException if no run ID is available
     * @throws SQLException if database operations fail
     */
    @OpenApi(
        path = "{tick}/{organismId}",
        methods = {HttpMethod.GET},
        summary = "Get organism details at a specific tick",
        description = "Returns detailed state information for a specific organism at a specific tick",
        tags = {"visualizer / organism"},
        pathParams = {
            @OpenApiParam(name = "tick", description = "The tick number", required = true, type = Long.class),
            @OpenApiParam(name = "organismId", description = "The organism ID", required = true, type = Integer.class)
        },
        queryParams = {
            @OpenApiParam(name = "runId", description = "Optional simulation run ID (defaults to latest run)", required = false)
        },
        responses = {
            @OpenApiResponse(status = "200", description = "OK", content = @OpenApiContent(from = OrganismDetailsResponseDto.class)),
            @OpenApiResponse(status = "304", description = "Not Modified (cached response, ETag matches)"),
            @OpenApiResponse(status = "400", description = "Bad request (invalid tick or organismId)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "404", description = "Not found (organism, tick, or run ID not found)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "429", description = "Too many requests (connection pool exhausted)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "500", description = "Internal server error (database error)", content = @OpenApiContent(from = ErrorResponseDto.class))
        }
    )
    void getOrganismDetails(final Context ctx) throws SQLException, OrganismNotFoundException {
        final long tickNumber = parseTickNumber(ctx.pathParam("tick"));
        final int organismId = parseOrganismId(ctx.pathParam("organismId"));
        final String runId = resolveRunId(ctx);

        LOGGER.debug("Retrieving organism details: tick={}, organismId={}, runId={}", tickNumber, organismId, runId);

        final CacheConfig cacheConfig = settings.organismDetailsCache;

        try (final IDatabaseReader reader = databaseProvider.createReader(runId)) {
            // ETag: "runId_tick_organismId"
            final String etag = "\"" + runId + "_" + tickNumber + "_" + organismId + "\"";

            if (applyCacheHeaders(ctx, cacheConfig, etag)) {
                return;
            }

            final OrganismTickDetails details = reader.readOrganismDetails(tickNumber, organismId);

            ctx.status(HttpStatus.OK).json(new OrganismDetailsResponseDto(
                details.organismId, details.tick, details.staticInfo, details.lineage,
                details.labelNamespaceMask, details.state));
        } catch (OrganismNotFoundException e) {
            throw e;
        } catch (RuntimeException e) {
            handleDatabaseException(e, runId, "organism details");
        } catch (SQLException e) {
            if (isSchemaNotFound(e)) {
                throw new NoRunIdException("Run ID not found: " + runId);
            }
            throw e;
        }
    }


    /**
     * Handles GET requests for the mutations of an organism's whole lineage.
     * <p>
     * Route: GET /visualizer/api/organisms/{tick}/{organismId}/mutations?runId=...
     * <p>
     * The answer does not depend on {@code {tick}} and the segment is not read: a mutation is
     * recorded once, at the birth of the organism that received it, and the answer is the same at
     * every tick of the run. The segment is there to keep this route apart from the two-segment
     * detail route {@code {tick}/{organismId}}.
     * <p>
     * Every event of the organism and of each of its ancestors is reported once, with the birth it
     * was recorded at as its origin. Cells carry absolute coordinates on the displayed body and
     * their molecules split into type and value; label values are moved into the displayed
     * organism's namespace by {@link LineageMutationTranslator}. Events without cells, such as the
     * label mask itself, are reported with an empty cell list.
     * <p>
     * Response format:
     * <pre>
     * {
     *   "organismId": 7,
     *   "events": [
     *     {
     *       "originOrganismId": 3, "originGeneration": 1, "originGenomeHash": "-4711",
     *       "originParentGenomeHash": "815", "originBirthTick": 120, "eventIndex": 0,
     *       "pluginClass": "org.evochora.runtime.worldgen.GeneSubstitutionPlugin",
     *       "kind": "substitution", "dv": [0, 1], "params": [],
     *       "cells": [
     *         {"coordinates": [12, 40],
     *          "before": {"moleculeType": 0, "moleculeValue": 5},
     *          "after": {"moleculeType": 0, "moleculeValue": 9}}
     *       ]
     *     }
     *   ]
     * }
     * </pre>
     *
     * @param ctx The Javalin context containing request and response data.
     * @throws IllegalArgumentException if the organismId is invalid
     * @throws NoRunIdException if no run ID is available
     * @throws OrganismNotFoundException if the organism is not indexed
     * @throws SQLException if database operations fail
     */
    @OpenApi(
        path = "{tick}/{organismId}/mutations",
        methods = {HttpMethod.GET},
        summary = "Get the mutations of an organism's lineage",
        description = "Returns every mutation the organism and its ancestors received at their births, placed on the organism's body. The tick segment is not read: the answer is the same at every tick.",
        tags = {"visualizer / organism"},
        pathParams = {
            @OpenApiParam(name = "tick", description = "Not read; keeps this route apart from the organism detail route", required = true, type = Long.class),
            @OpenApiParam(name = "organismId", description = "The organism ID", required = true, type = Integer.class)
        },
        queryParams = {
            @OpenApiParam(name = "runId", description = "Optional simulation run ID (defaults to latest run)", required = false)
        },
        responses = {
            @OpenApiResponse(status = "200", description = "OK", content = @OpenApiContent(from = OrganismMutationsResponseDto.class)),
            @OpenApiResponse(status = "304", description = "Not Modified (cached response, ETag matches)"),
            @OpenApiResponse(status = "400", description = "Bad request (invalid organismId)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "404", description = "Not found (organism or run ID not found)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "429", description = "Too many requests (connection pool exhausted)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "500", description = "Internal server error (database error)", content = @OpenApiContent(from = ErrorResponseDto.class))
        }
    )
    void getOrganismMutations(final Context ctx) throws SQLException, OrganismNotFoundException {
        final int organismId = parseOrganismId(ctx.pathParam("organismId"));
        final String runId = resolveRunId(ctx);

        LOGGER.debug("Retrieving lineage mutations: organismId={}, runId={}", organismId, runId);

        final CacheConfig cacheConfig = settings.organismMutationsCache;

        try (final IDatabaseReader reader = databaseProvider.createReader(runId)) {
            // The organism is enough to identify the answer once indexing has finished: the events
            // of a lineage are written once. While indexing runs, an ancestor's events can arrive
            // after the descendant's, which is why the cache is off by default.
            final String etag = "\"" + runId + "_" + organismId + "\"";

            if (applyCacheHeaders(ctx, cacheConfig, etag)) {
                return;
            }

            final List<LineageMutations> chain = reader.readLineageMutations(organismId);
            final SimulationMetadata metadata = reader.getMetadata();
            final EnvironmentProperties world = MetadataConfigHelper.environmentProperties(metadata);

            ctx.status(HttpStatus.OK).json(new OrganismMutationsResponseDto(
                organismId, LineageMutationTranslator.translate(chain, world)));
        } catch (OrganismNotFoundException e) {
            throw e;
        } catch (MetadataNotFoundException e) {
            throw new NoRunIdException("Metadata not found for run: " + runId, e);
        } catch (RuntimeException e) {
            handleDatabaseException(e, runId, "organism mutations");
        } catch (SQLException e) {
            if (isSchemaNotFound(e)) {
                throw new NoRunIdException("Run ID not found: " + runId);
            }
            throw e;
        }
    }

    /**
     * Handles database exceptions from RuntimeException wrappers with appropriate error mapping.
     *
     * @param e       The RuntimeException to inspect.
     * @param runId   The run ID for error context.
     * @param context Description of the operation (e.g., "organisms", "organism details").
     * @throws PoolExhaustionException if the cause is a pool exhaustion error.
     * @throws NoRunIdException        if the cause is a schema-not-found error.
     * @throws RuntimeException        if the cause is unrecognized.
     */
    private void handleDatabaseException(final RuntimeException e, final String runId, final String context) {
        if (e.getCause() instanceof SQLException sqlEx) {
            if (isPoolExhaustion(sqlEx)) {
                throw new PoolExhaustionException("Connection pool exhausted", sqlEx);
            }
            if (isSchemaNotFound(sqlEx)) {
                throw new NoRunIdException("Run ID not found: " + runId);
            }
        }
        throw new RuntimeException("Error retrieving " + context + " for runId: " + runId, e);
    }

    private long parseTickNumber(final String tickParam) {
        if (tickParam == null || tickParam.trim().isEmpty()) {
            throw new IllegalArgumentException("Tick parameter is required");
        }
        try {
            final long tick = Long.parseLong(tickParam.trim());
            if (tick < 0) {
                throw new IllegalArgumentException("Tick number must be non-negative");
            }
            return tick;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid tick number: " + tickParam, e);
        }
    }

    private int parseOrganismId(final String organismParam) {
        if (organismParam == null || organismParam.trim().isEmpty()) {
            throw new IllegalArgumentException("OrganismId parameter is required");
        }
        try {
            final int id = Integer.parseInt(organismParam.trim());
            if (id < 0) {
                throw new IllegalArgumentException("OrganismId must be non-negative");
            }
            return id;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid organismId: " + organismParam, e);
        }
    }

    /**
     * Handles GET requests for the tick range of indexed organism data.
     * <p>
     * Route: GET /visualizer/api/organisms/ticks?runId=...
     * <p>
     * Returns the minimum and maximum tick numbers that have been indexed by the OrganismIndexer.
     * This is NOT the actual simulation tick range, but only the ticks that are available in the database.
     * <p>
     * Response format:
     * <pre>
     * {
     *   "minTick": 0,
     *   "maxTick": 1000
     * }
     * </pre>
     * <p>
     * Returns 404 if no ticks are available.
     *
     * @param ctx The Javalin context containing request and response data.
     * @throws VisualizerBaseController.NoRunIdException if no run ID is available
     * @throws SQLException if database operation fails
     */
    @OpenApi(
        path = "ticks",
        methods = {HttpMethod.GET},
        summary = "Get organism tick range",
        description = "Returns the minimum and maximum tick numbers that have been indexed by the OrganismIndexer. This represents the ticks available in the database, not the actual simulation tick range.",
        tags = {"visualizer / organism"},
        queryParams = {
            @OpenApiParam(name = "runId", description = "Optional simulation run ID (defaults to latest run)", required = false)
        },
        responses = {
            @OpenApiResponse(status = "200", description = "OK", content = @OpenApiContent(from = TickRange.class)),
            @OpenApiResponse(status = "304", description = "Not Modified (cached response, ETag matches)"),
            @OpenApiResponse(status = "400", description = "Bad request (invalid parameters)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "404", description = "Not found (run ID not found or no ticks available)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "429", description = "Too many requests (connection pool exhausted)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "500", description = "Internal server error (database error)", content = @OpenApiContent(from = ErrorResponseDto.class))
        }
    )
    void getTicks(final Context ctx) throws SQLException {
        // Resolve run ID (query parameter → latest)
        final String runId = resolveRunId(ctx);
        
        LOGGER.debug("Retrieving organism tick range: runId={}", runId);
        
        final CacheConfig cacheConfig = settings.ticksCache;
        
        // Query database for tick range (needed for the ETag)
        try (final IDatabaseReader reader = databaseProvider.createReader(runId)) {
            final TickRange tickRange = reader.getOrganismTickRange();
            
            if (tickRange == null) {
                // No ticks available - return 404
                throw new NoRunIdException("No organism ticks available for run: " + runId);
            }
            
            // Generate ETag: runId_maxTick (maxTick can change during simulation)
            final String etag = "\"" + runId + "_" + tickRange.maxTick() + "\"";
            
            // Apply cache headers (may return 304 Not Modified if ETag matches)
            if (applyCacheHeaders(ctx, cacheConfig, etag)) {
                // 304 Not Modified was sent - return early
                return;
            }
            
            // Return TickRange directly (DTO)
            ctx.status(HttpStatus.OK).json(tickRange);
        } catch (NoRunIdException e) {
            throw e;
        } catch (RuntimeException e) {
            handleDatabaseException(e, runId, "organism tick range");
        } catch (SQLException e) {
            if (isSchemaNotFound(e)) {
                throw new NoRunIdException("Run ID not found: " + runId);
            }
            throw e;
        }
    }
}


