package org.evochora.node.processes.http.api.visualizer;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import org.evochora.datapipeline.api.contracts.CellHttpResponse;
import org.evochora.datapipeline.api.contracts.EnvironmentHttpResponse;
import org.evochora.datapipeline.api.contracts.MinimapData;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.delta.ChunkCorruptedException;
import org.evochora.datapipeline.api.resources.database.IDatabaseReader;
import org.evochora.datapipeline.api.resources.database.MetadataNotFoundException;
import org.evochora.datapipeline.api.resources.database.PendingChunkRead;
import org.evochora.datapipeline.api.resources.database.OrganismNotFoundException;
import org.evochora.datapipeline.api.resources.database.TickNotFoundException;
import org.evochora.datapipeline.api.resources.database.dto.ChunkIndexSummary;
import org.evochora.datapipeline.api.resources.database.dto.OrganismStaticInfo;
import org.evochora.datapipeline.api.resources.database.dto.SampledTickRange;
import org.evochora.datapipeline.api.resources.database.dto.SpatialRegion;
import org.evochora.datapipeline.api.resources.database.dto.TickRangeExtension;
import org.evochora.datapipeline.utils.MetadataConfigHelper;
import org.evochora.datapipeline.utils.delta.DeltaCodec;
import org.evochora.node.processes.http.api.pipeline.dto.ErrorResponseDto;
import org.evochora.node.processes.http.api.visualizer.dto.OrganismBodyResponseDto;
import org.evochora.node.processes.http.api.visualizer.dto.TickRangesResponseDto;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.model.EnvironmentProperties;
import org.evochora.runtime.model.Molecule;
import org.evochora.node.spi.ControllerDependencies;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.typesafe.config.Config;

import io.javalin.config.RoutesConfig;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;

import com.google.protobuf.ByteString;

/**
 * HTTP controller for environment data visualization.
 * <p>
 * Provides REST API endpoints for retrieving environment cell data from the database.
 * Supports spatial filtering and run ID resolution for multi-simulation environments.
 * <p>
 * <strong>Delta Compression:</strong> Environment data is stored as chunks containing
 * a snapshot plus deltas. This controller implements a Caffeine LRU cache to optimize
 * sequential tick access (e.g., scrubbing through ticks in the visualizer).
 * <p>
 * <strong>Decompression Strategy:</strong> Chunks are cached as-is and decompressed
 * on-demand for each request using {@code DeltaCodec.decompressTick()}. This provides:
 * <ul>
 *   <li>~50-100ms savings on cache hit (avoids DB load)</li>
 *   <li>Memory-efficient caching (compressed chunks)</li>
 *   <li>Simple cache key: runId + firstTick</li>
 * </ul>
 * <p>
 * Key features:
 * <ul>
 *   <li>Chunk caching with Caffeine LRU cache</li>
 *   <li>Spatial region filtering (2D/3D coordinates)</li>
 *   <li>Run ID resolution (query parameter → latest run)</li>
 *   <li>HTTP cache headers for immutable past ticks</li>
 *   <li>Comprehensive error handling (400/404/500)</li>
 * </ul>
 * <p>
 * <strong>Thread Safety:</strong> This controller is thread-safe. The Caffeine caches
 * (chunks, environment properties) are thread-safe. {@code DeltaCodec.Decoder} instances
 * are created per-request (not cached) because they maintain mutable internal state that
 * is not thread-safe for concurrent access.
 */
public class EnvironmentController extends VisualizerBaseController {

    /**
     * The settings of an {@link EnvironmentController}, read from its {@code settings} block. Every
     * setting is required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String HTTP_CACHE = KEYS.add("http-cache");
        private static final String CHUNK_CACHE = KEYS.add("chunk-cache");

        private static final ConfigReader.Keys CHUNK_CACHE_KEYS = new ConfigReader.Keys();
        private static final String EXPIRE_AFTER_ACCESS = CHUNK_CACHE_KEYS.add("expire-after-access");

        private static final ConfigReader.Keys HTTP_CACHE_KEYS = new ConfigReader.Keys();
        private static final String ENVIRONMENT = HTTP_CACHE_KEYS.add("environment");
        private static final String TICKS = HTTP_CACHE_KEYS.add("ticks");

        /** How the cells of a tick and the body of an organism are cached. */
        private final CacheConfig environmentCache;

        /** How the recorded ticks of a run are cached. */
        private final CacheConfig ticksCache;

        /** The milliseconds without a request after which the cached chunk is dropped. */
        private final long chunkCacheExpireAfterAccessMs;

        /**
         * Reads the settings of the controller.
         *
         * @param reader the reader of the {@code settings} block of the controller
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, negative, of the wrong type or, in a
         *                                       nested block, unknown; the message names the setting
         */
        private Settings(final ConfigReader reader) {
            final ConfigReader httpCache = reader.block(HTTP_CACHE, HTTP_CACHE_KEYS);
            environmentCache = CacheConfig.read(httpCache, ENVIRONMENT);
            ticksCache = CacheConfig.read(httpCache, TICKS);
            chunkCacheExpireAfterAccessMs = reader.block(CHUNK_CACHE, CHUNK_CACHE_KEYS)
                .requiredDuration(EXPIRE_AFTER_ACCESS, 0);
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(EnvironmentController.class);

    /** The settings of this controller, read when it is built. */
    private final Settings settings;

    /**
     * Cache holding the one chunk most recently read.
     * <p>
     * Key format: "runId:firstTick" where firstTick is the snapshot tick number.
     * Value: The parsed TickDataChunk.
     */
    private final Cache<String, TickDataChunk> chunkCache;
    
    /**
     * Cache for environment properties per runId.
     * <p>
     * Used to avoid repeated metadata lookups and for Decoder construction.
     */
    private final Cache<String, EnvironmentProperties> envPropsCache;

    /**
     * Cache for the tick ranges of a run, per runId.
     * <p>
     * Deriving the ranges reads the run's chunk index, while the visualizer asks for them on every
     * navigation and keeps asking while a run is being indexed. The cached entry says which piece
     * of the index its ranges cover, so an index that still holds exactly that is answered from
     * one aggregate query, and it says where the ranges end, so a grown index is caught up on by
     * reading only the chunks that follow.
     */
    private final Cache<String, CachedTickRanges> tickRangesCache;

    /**
     * Aggregator for generating minimap data from environment cells.
     */
    private final MinimapAggregator minimapAggregator;

    /**
     * The tick ranges of one run together with the piece of chunk index they cover.
     *
     * @param covered The chunks, the highest tick and the ticks the ranges account for
     * @param response The response derived from those chunks
     * @param lastFirstTick First tick of the last chunk that went into the ranges
     */
    private record CachedTickRanges(ChunkIndexSummary covered, TickRangesResponseDto response,
                                    long lastFirstTick) {}

    /**
     * Constructs a new EnvironmentController with chunk caching.
     * <p>
     * The cache holds exactly one chunk, and its size is not configurable. Stepping through
     * consecutive ticks reads the ticks of one chunk, so one is what that costs; jumping lands in
     * another chunk, where any number of held ones would miss just the same. What a second one
     * would buy is jumping back and forth between a few chunks, which nobody does - and it would
     * cost another chunk of heap, which is one of the largest objects this process handles.
     *
     * @param dependencies What the HTTP server hands its controllers; it holds the reader provider of
     *                     the database.
     * @param settings The settings of this controller, as {@link Settings} reads them.
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown, negative or of the wrong
     *                                       type; the message names the setting
     */
    public EnvironmentController(final ControllerDependencies dependencies, final Config settings) {
        super(dependencies);
        this.settings = new Settings(ConfigReader.ofEntry(settings, Settings.KEYS));

        // Statistics are not recorded: nothing reads them, and Caffeine keeps counters for them.
        this.chunkCache = Caffeine.newBuilder()
            .maximumSize(1)
            .expireAfterAccess(Duration.ofMillis(this.settings.chunkCacheExpireAfterAccessMs))
            .build();
        
        // Build environment properties cache (small, long TTL)
        this.envPropsCache = Caffeine.newBuilder()
            .maximumSize(50)
            .expireAfterAccess(Duration.ofMinutes(30))
            .build();

        // Tick ranges are a handful of numbers per run, kept for as long as a run is being viewed
        this.tickRangesCache = Caffeine.newBuilder()
            .maximumSize(50)
            .expireAfterAccess(Duration.ofMinutes(30))
            .build();

        // Note: Decoders are NOT cached because they are not thread-safe.
        // Each request creates its own Decoder instance to avoid concurrent
        // modification of internal state (MutableCellState, currentChunk, currentTick).

        // Minimap aggregator is stateless and thread-safe
        this.minimapAggregator = new MinimapAggregator();

        LOGGER.debug("EnvironmentController chunk cache initialized: one chunk, expireAfterAccess={}ms",
            this.settings.chunkCacheExpireAfterAccessMs);
    }

    @Override
    public void registerRoutes(final RoutesConfig routes, final String basePath) {
        final String tickPath = (basePath + "/{tick}").replaceAll("//", "/");
        final String ticksPath = (basePath + "/ticks").replaceAll("//", "/");
        final String bodyPath = (basePath + "/{tick}/organism/{organismId}").replaceAll("//", "/");

        LOGGER.debug("Registering environment endpoints: tick={}, ticks={}, body={}",
            tickPath, ticksPath, bodyPath);

        // IMPORTANT: Register /ticks BEFORE /{tick} to avoid path parameter conflict
        // Javalin matches routes in registration order, so /ticks must come first
        routes.get(ticksPath, ctx -> answer(ctx, this::getTicks));
        routes.get(tickPath, ctx -> answer(ctx, this::getEnvironment));
        routes.get(bodyPath, ctx -> answer(ctx, this::getOrganismBody));
    }

    /**
     * Handles GET requests for environment data at a specific tick.
     * <p>
     * Route: GET /{tick}?region=x1,x2,y1,y2&runId=...
     * <p>
     * This method uses a chunk cache to optimize sequential tick access.
     * On cache miss, it loads the chunk from the database and caches it.
     * Decompression to the specific tick is performed on each request.
     * <p>
     * Query parameters:
     * <ul>
     *   <li>region: Optional spatial region as comma-separated bounds (e.g., "0,100,0,100")</li>
     *   <li>runId: Optional simulation run ID (defaults to latest run)</li>
     * </ul>
     * <p>
     * Response format:
     * <pre>
     * {
     *   "cells": [
     *     {"coordinates": [5, 10], "moleculeType": "ENERGY", "moleculeValue": 255, "ownerId": 7}
     *   ]
     * }
     * </pre>
     *
     * @param ctx The Javalin context containing request and response data.
     * @throws IllegalArgumentException if tick parameter is invalid
     * @throws VisualizerBaseController.NoRunIdException if no run ID is available
     * @throws SQLException if database operation fails
     * @throws TickNotFoundException if the tick does not exist
     */
    @OpenApi(
        path = "{tick}",
        methods = {HttpMethod.GET},
        summary = "Get environment data at a specific tick",
        description = "Returns environment cell data for a specific tick with optional spatial region filtering",
        tags = {"visualizer / environment"},
        pathParams = {
            @OpenApiParam(name = "tick", description = "The tick number", required = true, type = Long.class)
        },
        queryParams = {
            @OpenApiParam(name = "region", description = "Optional spatial region as comma-separated bounds (e.g., \"0,100,0,100\")", required = false),
            @OpenApiParam(name = "runId", description = "Optional simulation run ID (defaults to latest run)", required = false),
            @OpenApiParam(name = "minimap", description = "Include minimap data in the response. The optional value is the "
                    + "length in pixels of the minimap's longer edge, from " + MinimapAggregator.MIN_SIZE + " to " + MinimapAggregator.MAX_SIZE
                    + "; the parameter without a value asks for " + MinimapAggregator.DEFAULT_SIZE
                    + ". A minimap is never larger than the world: a larger size is capped at the world's longer edge, "
                    + "and the width and height in the answer are authoritative",
                    required = false, type = Integer.class, allowEmptyValue = true)
        },
        responses = {
            @OpenApiResponse(status = "200", description = "OK (application/x-protobuf binary)", content = @OpenApiContent(from = byte[].class)),
            @OpenApiResponse(status = "304", description = "Not Modified (cached response, ETag matches)"),
            @OpenApiResponse(status = "400", description = "Bad request (invalid tick, region format or minimap size)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "404", description = "Not found (tick or run ID not found)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "429", description = "Too many requests (connection pool exhausted)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "500", description = "Internal server error (database error)", content = @OpenApiContent(from = ErrorResponseDto.class))
        }
    )
    void getEnvironment(final Context ctx) throws SQLException, TickNotFoundException {
        final long totalStartNs = System.nanoTime();
        
        // Parse and validate tick parameter
        final long tickNumber = parseTickNumber(ctx.pathParam("tick"));
        
        // Parse region parameter (optional)
        final String regionParam = ctx.queryParam("region");
        final SpatialRegion region = parseRegion(regionParam);

        // Parse minimap parameter (optional - presence enables minimap, the value sizes it)
        final Integer minimapSize = parseMinimapSize(ctx.queryParam("minimap"));

        // Resolve run ID (query parameter → latest)
        final String runId = resolveRunId(ctx);

        LOGGER.debug("Retrieving environment data: tick={}, runId={}, region={}, minimap={}",
            tickNumber, runId, region, minimapSize);
        
        final CacheConfig cacheConfig = settings.environmentCache;
        
        // Generate ETag from everything that selects the response body
        final String etag = "\"" + runId + "_" + tickNumber
                + "_" + (region == null ? "all" : Arrays.stream(region.bounds).mapToObj(Integer::toString)
                        .collect(Collectors.joining(",")))
                + "_" + (minimapSize == null ? "nominimap" : minimapSize) + "\"";
        
        // Apply cache headers (may return 304 Not Modified if ETag matches)
        if (applyCacheHeaders(ctx, cacheConfig, etag)) {
            // 304 Not Modified was sent - return early (skip database query)
            return;
        }
        
        try {
            // --- Timing: Data Loading ---
            final long loadStartNs = System.nanoTime();
            
            // Get or load environment properties (cached)
            final EnvironmentProperties envProps = getOrLoadEnvProps(runId);
            
            // Get or load chunk (cached) - this is typically the bottleneck
            final long chunkStartNs = System.nanoTime();
            final TickDataChunk chunk = getOrLoadChunk(runId, tickNumber);
            final long chunkLoadTimeMs = (System.nanoTime() - chunkStartNs) / 1_000_000;
            
            // Create decoder for this request (NOT cached - Decoder is not thread-safe)
            final DeltaCodec.Decoder decoder = new DeltaCodec.Decoder(envProps);
            
            final long loadTimeMs = (System.nanoTime() - loadStartNs) / 1_000_000;
            
            // --- Timing: Decompression ---
            final long decompressStartNs = System.nanoTime();
            
            // Decompress to get the specific tick
            final TickData tickData;
            try {
                tickData = decoder.decompressTick(chunk, tickNumber);
            } catch (ChunkCorruptedException e) {
                throw new SQLException("Corrupted chunk for tick " + tickNumber + ": " + e.getMessage(), e);
            }
            
            final long decompressTimeMs = (System.nanoTime() - decompressStartNs) / 1_000_000;
            
            // --- Timing: Transform ---
            final long transformStartNs = System.nanoTime();
            
            // Opcode names come from the instruction registry, which this process may never have
            // filled: it serves historical data without running a simulation. Registering the
            // instruction set is idempotent.
            Instruction.init();

            // Convert to Protobuf response format (using IDs instead of strings)
            final EnvironmentHttpResponse response = convertTickDataToProtobuf(
                    tickData, tickNumber, region, envProps, minimapSize);
            final int cellCount = response.getCellsCount();
            
            final long transformTimeMs = (System.nanoTime() - transformStartNs) / 1_000_000;
            
            // --- Timing: Serialization ---
            final long serializeStartNs = System.nanoTime();
            
            // Serialize to Protobuf binary
            final byte[] responseBytes = response.toByteArray();
            
            final long serializeTimeMs = (System.nanoTime() - serializeStartNs) / 1_000_000;
            final long totalTimeMs = (System.nanoTime() - totalStartNs) / 1_000_000;
            
            // Add timing headers (X-Timing-Db-Ms is the DB query portion of Load)
            ctx.header("X-Timing-Load-Ms", String.valueOf(loadTimeMs));
            ctx.header("X-Timing-Db-Ms", String.valueOf(chunkLoadTimeMs));
            ctx.header("X-Timing-Decompress-Ms", String.valueOf(decompressTimeMs));
            ctx.header("X-Timing-Transform-Ms", String.valueOf(transformTimeMs));
            ctx.header("X-Timing-Serialize-Ms", String.valueOf(serializeTimeMs));
            ctx.header("X-Timing-Total-Ms", String.valueOf(totalTimeMs));
            ctx.header("X-Cell-Count", String.valueOf(cellCount));
            // Note: Content-Length is intentionally NOT set here.
            // Javalin compresses the response, so setting Content-Length
            // to the uncompressed size would cause HTTP/2 stream errors.
            
            // Return Protobuf binary
            ctx.contentType("application/x-protobuf");
            ctx.status(HttpStatus.OK).result(responseBytes);

        } catch (RuntimeException e) {
            handleDatabaseException(e, runId);
        }
    }

    /**
     * Handles GET requests for the body of a single organism.
     * <p>
     * Route: GET /visualizer/api/environment/{tick}/organism/{organismId}?runId=...
     * <p>
     * The body is the set of cells the organism owns. Answering it directly saves a caller from
     * guessing a bounding box around the organism and from separating its molecules from those of
     * its neighbours afterwards - a body can share its box with a child that was placed on top of
     * it. Cell coordinates are relative to the organism's initial position, so bodies of different
     * organisms can be compared without shifting them first.
     * <p>
     * This endpoint lives with the environment rather than with the organisms because it reads
     * environment cells: the chunk cache, the environment properties and the decoder are all here.
     * <p>
     * Response format:
     * <pre>
     * {
     *   "tickNumber": 5000,
     *   "organismId": 7,
     *   "initialPosition": [120, 40],
     *   "worldShape": [1000, 500],
     *   "isToroidal": true,
     *   "cellCount": 2,
     *   "cells": [
     *     {"relative": [0, 0], "moleculeType": 0, "moleculeValue": 42, "marker": 0}
     *   ]
     * }
     * </pre>
     *
     * @param ctx The Javalin context containing request and response data.
     * @throws IllegalArgumentException if the tick or organism parameter is invalid
     * @throws VisualizerBaseController.NoRunIdException if no run ID is available
     * @throws SQLException if database operation fails
     * @throws TickNotFoundException if the tick does not exist
     * @throws OrganismNotFoundException if the organism does not exist at that tick
     */
    @OpenApi(
        path = "{tick}/organism/{organismId}",
        methods = {HttpMethod.GET},
        summary = "Get the body of a single organism at a specific tick",
        description = "Returns the cells owned by one organism, in coordinates relative to its initial position",
        tags = {"visualizer / environment"},
        pathParams = {
            @OpenApiParam(name = "tick", description = "The tick number", required = true, type = Long.class),
            @OpenApiParam(name = "organismId", description = "The organism ID", required = true, type = Integer.class)
        },
        queryParams = {
            @OpenApiParam(name = "runId", description = "Optional simulation run ID (defaults to latest run)", required = false)
        },
        responses = {
            @OpenApiResponse(status = "200", description = "OK", content = @OpenApiContent(from = OrganismBodyResponseDto.class)),
            @OpenApiResponse(status = "304", description = "Not Modified (cached response, ETag matches)"),
            @OpenApiResponse(status = "400", description = "Bad request (invalid tick or organismId)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "404", description = "Not found (organism, tick, or run ID not found)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "429", description = "Too many requests (connection pool exhausted)", content = @OpenApiContent(from = ErrorResponseDto.class)),
            @OpenApiResponse(status = "500", description = "Internal server error (database error)", content = @OpenApiContent(from = ErrorResponseDto.class))
        }
    )
    void getOrganismBody(final Context ctx)
            throws SQLException, TickNotFoundException, OrganismNotFoundException {
        final long tickNumber = parseTickNumber(ctx.pathParam("tick"));
        final int organismId = parseOrganismId(ctx.pathParam("organismId"));
        final String runId = resolveRunId(ctx);

        LOGGER.debug("Retrieving organism body: tick={}, organismId={}, runId={}",
            tickNumber, organismId, runId);

        final CacheConfig cacheConfig = settings.environmentCache;
        final String etag = "\"" + runId + "_" + tickNumber + "_" + organismId + "\"";
        if (applyCacheHeaders(ctx, cacheConfig, etag)) {
            return;
        }

        try {
            // Read the anchor first: it is a single row, and an organism that is unknown or was
            // not alive here should fail before the chunk is loaded. The connection is released
            // before that load.
            final OrganismStaticInfo organism;
            try (final IDatabaseReader reader = databaseProvider.createReader(runId)) {
                organism = reader.readOrganismStaticInfo(organismId);
            } catch (SQLException e) {
                if (isSchemaNotFound(e)) {
                    throw new VisualizerBaseController.NoRunIdException("Run ID not found: " + runId);
                }
                throw e;
            }
            if (organism == null) {
                throw new OrganismNotFoundException("No organism metadata for id " + organismId);
            }
            if (!organism.aliveAt(tickNumber)) {
                throw new OrganismNotFoundException(
                    "Organism " + organismId + " was not alive at tick " + tickNumber);
            }
            final int[] initialPosition = organism.initialPosition;

            final EnvironmentProperties envProps = getOrLoadEnvProps(runId);
            if (initialPosition == null || initialPosition.length != envProps.getDimensions()) {
                throw new IllegalStateException("Organism " + organismId + " of run " + runId
                    + " has no initial position in " + envProps.getDimensions() + " dimensions,"
                    + " which the body coordinates are relative to");
            }

            final TickDataChunk chunk = getOrLoadChunk(runId, tickNumber);

            final DeltaCodec.Decoder decoder = new DeltaCodec.Decoder(envProps);
            final TickData tickData;
            try {
                tickData = decoder.decompressTick(chunk, tickNumber);
            } catch (ChunkCorruptedException e) {
                throw new SQLException("Corrupted chunk for tick " + tickNumber + ": " + e.getMessage(), e);
            }

            ctx.status(HttpStatus.OK).json(
                collectBody(tickData, tickNumber, organismId, initialPosition, envProps));

        } catch (RuntimeException e) {
            handleDatabaseException(e, runId);
        }
    }

    /**
     * Collects the cells owned by one organism into the body response.
     *
     * @param tickData The reconstructed tick holding all cells of the world
     * @param tickNumber The tick the body is read at
     * @param organismId The organism whose cells are collected
     * @param initialPosition The organism's initial position, origin of the relative coordinates
     * @param envProps Environment properties for coordinate conversion
     * @return The response for this organism's body
     */
    private OrganismBodyResponseDto collectBody(final TickData tickData,
                                                 final long tickNumber,
                                                 final int organismId,
                                                 final int[] initialPosition,
                                                 final EnvironmentProperties envProps) {
        final var cellColumns = tickData.getCellColumns();
        final int cellCount = cellColumns.getFlatIndicesCount();
        final List<OrganismBodyResponseDto.BodyCell> cells = new ArrayList<>();

        for (int i = 0; i < cellCount; i++) {
            if (cellColumns.getOwnerIds(i) != organismId) {
                continue;
            }

            final int[] absolute = envProps.flatIndexToCoordinates(cellColumns.getFlatIndices(i));
            final int moleculeInt = cellColumns.getMoleculeData(i);

            cells.add(new OrganismBodyResponseDto.BodyCell(
                envProps.getRelativeVector(initialPosition, absolute),
                moleculeInt & org.evochora.runtime.Config.TYPE_MASK,
                Molecule.extractTypedValue(moleculeInt),
                (moleculeInt & org.evochora.runtime.Config.MARKER_MASK)
                    >>> org.evochora.runtime.Config.MARKER_SHIFT));
        }

        return new OrganismBodyResponseDto(tickNumber, organismId, initialPosition,
            envProps.getWorldShape(), envProps.isToroidal(), cells.size(), cells);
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
     * Gets or loads environment properties for a run (cached).
     */
    private EnvironmentProperties getOrLoadEnvProps(final String runId) throws SQLException {
        return envPropsCache.get(runId, key -> {
            try (final IDatabaseReader reader = databaseProvider.createReader(runId)) {
                final SimulationMetadata metadata = reader.getMetadata();
                return MetadataConfigHelper.environmentProperties(metadata);
            } catch (SQLException | MetadataNotFoundException e) {
                throw new RuntimeException("Failed to load environment properties for " + runId, e);
            }
        });
    }
    
    /**
     * Gets or loads the chunk containing the specified tick (cached).
     * <p>
     * The cache key is "runId:firstTick" where firstTick is the snapshot tick of the chunk.
     * Since we don't know the firstTick before loading, we first check if any cached chunk
     * contains the requested tick, otherwise we load from the database.
     */
    private TickDataChunk getOrLoadChunk(final String runId, final long tickNumber) throws SQLException, TickNotFoundException {
        // Try to find a cached chunk that contains this tick
        // This is a simple linear scan - acceptable for small cache sizes
        for (var entry : chunkCache.asMap().entrySet()) {
            if (entry.getKey().startsWith(runId + ":")) {
                TickDataChunk cached = entry.getValue();
                if (chunkContainsTick(cached, tickNumber)) {
                    LOGGER.debug("Chunk cache hit: runId={}, tick={}", runId, tickNumber);
                    return cached;
                }
            }
        }
        
        // Cache miss - load from database
        LOGGER.debug("Chunk cache miss: runId={}, tick={}", runId, tickNumber);
        
        try {
            // The connection is held only while the database is asked where the chunk lies. The
            // read that follows is hundreds of megabytes from disk and as much through the parser;
            // holding a pooled connection across it starves the pool for as long as the storage
            // takes, which is how one reader can exhaust it.
            final PendingChunkRead pending;
            try (final IDatabaseReader reader = databaseProvider.createReader(runId)) {
                pending = reader.prepareChunkRead(tickNumber);
            }

            final TickDataChunk chunk = pending.read();

            // Cache with key "runId:firstTick"
            final long firstTick = chunk.getSnapshot().getTickNumber();
            final String cacheKey = runId + ":" + firstTick;
            chunkCache.put(cacheKey, chunk);

            return chunk;
        } catch (RuntimeException e) {
            if (e.getCause() instanceof SQLException sqlEx) {
                if (isSchemaNotFound(sqlEx)) {
                    throw new VisualizerBaseController.NoRunIdException("Run ID not found: " + runId);
                }
            }
            throw e;
        }
    }
    
    /**
     * Checks if a chunk contains the specified tick number.
     */
    private boolean chunkContainsTick(final TickDataChunk chunk, final long tickNumber) {
        if (!chunk.hasSnapshot()) {
            return false;
        }
        
        final long firstTick = chunk.getSnapshot().getTickNumber();
        final long lastTick;
        if (chunk.getDeltasCount() > 0) {
            lastTick = chunk.getDeltas(chunk.getDeltasCount() - 1).getTickNumber();
        } else {
            lastTick = firstTick;
        }
        
        return tickNumber >= firstTick && tickNumber <= lastTick;
    }
    
    /**
     * Converts TickData to Protobuf EnvironmentHttpResponse, with optional region filtering and minimap.
     * <p>
     * Uses numeric IDs instead of string names for molecule types and opcodes.
     * Clients resolve IDs to names using mappings from the metadata endpoint.
     *
     * @param tickData The tick data containing cell information.
     * @param tickNumber The tick number for this response.
     * @param region Optional region filter (null for all cells).
     * @param envProps Environment properties for coordinate conversion.
     * @param minimapSize Length in pixels of the minimap's longer edge, or null for no minimap.
     * @return Protobuf response ready for serialization.
     */
    private EnvironmentHttpResponse convertTickDataToProtobuf(final TickData tickData,
                                                               final long tickNumber,
                                                               final SpatialRegion region,
                                                               final EnvironmentProperties envProps,
                                                               final Integer minimapSize) {
        final var cellColumns = tickData.getCellColumns();
        final int cellCount = cellColumns.getFlatIndicesCount();
        final int dimensions = envProps.getDimensions();

        final EnvironmentHttpResponse.Builder responseBuilder = EnvironmentHttpResponse.newBuilder()
                .setTickNumber(tickNumber)
                .setTotalCells(envProps.getTotalCells());

        for (int i = 0; i < cellCount; i++) {
            final int flatIndex = cellColumns.getFlatIndices(i);
            final int[] coords = envProps.flatIndexToCoordinates(flatIndex);

            // Filter by region if provided
            if (region != null && !isInRegion(coords, region, dimensions)) {
                continue;
            }

            final int moleculeInt = cellColumns.getMoleculeData(i);
            final int moleculeType = moleculeInt & org.evochora.runtime.Config.TYPE_MASK;
            final int moleculeValue = Molecule.extractTypedValue(moleculeInt);
            final int marker = (moleculeInt & org.evochora.runtime.Config.MARKER_MASK)
                    >> org.evochora.runtime.Config.MARKER_SHIFT;
            final int ownerId = cellColumns.getOwnerIds(i);

            // Build cell with IDs (not string names)
            final CellHttpResponse.Builder cellBuilder = CellHttpResponse.newBuilder()
                    .setMoleculeType(moleculeType)
                    .setMoleculeValue(moleculeValue)
                    .setOwnerId(ownerId)
                    .setMarker(marker);

            // Add coordinates
            for (int coord : coords) {
                cellBuilder.addCoordinates(coord);
            }

            // For CODE molecules, include opcode ID (which equals moleculeValue)
            if (moleculeType == org.evochora.runtime.Config.TYPE_CODE) {
                cellBuilder.setOpcodeId(moleculeValue);
            } else {
                cellBuilder.setOpcodeId(-1);  // Not a CODE molecule
            }

            responseBuilder.addCells(cellBuilder.build());
        }

        // Generate minimap if requested
        if (minimapSize != null) {
            final var minimapResult = minimapAggregator.aggregate(cellColumns, envProps, minimapSize);
            if (minimapResult != null) {
                final var minimapBuilder = MinimapData.newBuilder()
                        .setWidth(minimapResult.width())
                        .setHeight(minimapResult.height())
                        .setCellTypes(ByteString.copyFrom(minimapResult.cellTypes()));

                for (final int ownerId : minimapResult.ownerIds()) {
                    minimapBuilder.addOwnerIds(ownerId);
                }

                responseBuilder.setMinimap(minimapBuilder.build());
            }
        }

        return responseBuilder.build();
    }
    
    /**
     * Checks if coordinates are within the specified region.
     */
    private boolean isInRegion(final int[] coords, final SpatialRegion region, final int dimensions) {
        final int[] bounds = region.bounds;
        
        if (dimensions == 2) {
            final int xMin = bounds[0], xMax = bounds[1];
            final int yMin = bounds[2], yMax = bounds[3];
            return coords[0] >= xMin && coords[0] <= xMax && 
                   coords[1] >= yMin && coords[1] <= yMax;
        } else {
            for (int d = 0; d < dimensions; d++) {
                final int min = bounds[d * 2];
                final int max = bounds[d * 2 + 1];
                if (coords[d] < min || coords[d] > max) {
                    return false;
                }
            }
            return true;
        }
    }
    
    /**
     * Handles database exceptions with appropriate error mapping.
     */
    private void handleDatabaseException(final RuntimeException e, final String runId) throws SQLException {
        if (e.getCause() instanceof SQLException sqlEx) {
            if (isPoolExhaustion(sqlEx)) {
                throw new VisualizerBaseController.PoolExhaustionException("Connection pool exhausted", sqlEx);
            }
            if (isSchemaNotFound(sqlEx)) {
                throw new VisualizerBaseController.NoRunIdException("Run ID not found: " + runId);
            }
        }
        throw new RuntimeException("Error retrieving environment data for runId: " + runId, e);
    }

    /**
     * Parses and validates the tick number from the path parameter.
     *
     * @param tickParam The tick parameter from the URL path
     * @return The parsed tick number
     * @throws IllegalArgumentException if the tick parameter is invalid
     */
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
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("Invalid tick number: " + tickParam, e);
        }
    }

    /**
     * Parses the minimap parameter into the length of the minimap's longer edge.
     * <p>
     * The parameter without a value asks for {@link MinimapAggregator#DEFAULT_SIZE}; a value must
     * be an integer from {@link MinimapAggregator#MIN_SIZE} to {@link MinimapAggregator#MAX_SIZE}.
     *
     * @param minimapParam The minimap parameter string (null if absent, empty if given without a value)
     * @return The edge length in pixels, or null if no minimap is requested
     * @throws IllegalArgumentException if the value is not an integer within the bounds
     */
    private Integer parseMinimapSize(final String minimapParam) {
        if (minimapParam == null) {
            return null;
        }
        final String value = minimapParam.trim();
        if (value.isEmpty()) {
            return MinimapAggregator.DEFAULT_SIZE;
        }
        final int size;
        try {
            size = Integer.parseInt(value);
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException(minimapSizeBoundsMessage(minimapParam), e);
        }
        if (size < MinimapAggregator.MIN_SIZE || size > MinimapAggregator.MAX_SIZE) {
            throw new IllegalArgumentException(minimapSizeBoundsMessage(minimapParam));
        }
        return size;
    }

    /**
     * Builds the error message for a minimap size outside the accepted values.
     *
     * @param minimapParam The rejected parameter value
     * @return A message naming the accepted bounds and the rejected value
     */
    private static String minimapSizeBoundsMessage(final String minimapParam) {
        return "Minimap size must be an integer from " + MinimapAggregator.MIN_SIZE + " to " + MinimapAggregator.MAX_SIZE
                + ", got: " + minimapParam;
    }

    /**
     * Parses the region parameter into a SpatialRegion object.
     * <p>
     * Format: "x1,x2,y1,y2" for 2D or "x1,x2,y1,y2,z1,z2" for 3D
     * <p>
     * Examples:
     * <ul>
     *   <li>"0,100,0,100" → 2D region from (0,0) to (100,100)</li>
     *   <li>"0,100,0,100,0,50" → 3D region from (0,0,0) to (100,100,50)</li>
     * </ul>
     *
     * @param regionParam The region parameter string (can be null)
     * @return SpatialRegion object or null if no region specified
     * @throws IllegalArgumentException if region format is invalid
     */
    private SpatialRegion parseRegion(final String regionParam) {
        if (regionParam == null || regionParam.trim().isEmpty()) {
            return null;
        }
        
        final String[] parts = regionParam.trim().split(",");
        if (parts.length % 2 != 0) {
            throw new IllegalArgumentException("Region must have even number of values (min/max pairs)");
        }
        
        try {
            final int[] bounds = new int[parts.length];
            for (int i = 0; i < parts.length; i++) {
                bounds[i] = Integer.parseInt(parts[i].trim());
            }
            
            return new SpatialRegion(bounds);
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("Invalid region format: " + regionParam, e);
        }
    }

    /**
     * Handles GET requests for the ticks of indexed environment data.
     * <p>
     * Route: GET /visualizer/api/environment/ticks?runId=...
     * <p>
     * Returns what the EnvironmentIndexer has recorded of the run, not what the simulation ran:
     * the outer bounds, and the stretches of ticks in between. Each range covers one contiguous
     * stretch recorded at a single step. A run that was forked from another starts at the fork's
     * first tick rather than at 0, and a run may hold several stretches of different step, so a
     * viewer steps along the ranges and must not assume that any other tick can be requested.
     * <p>
     * Response format:
     * <pre>
     * {
     *   "minTick": 0,
     *   "maxTick": 1000,
     *   "ranges": [ {"first": 0, "last": 1000, "step": 50} ]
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
        summary = "Get the recorded ticks of a run",
        description = "Returns the outer bounds of what the EnvironmentIndexer has recorded and the contiguous ranges in between, each with the step it was recorded at. Only the ticks these ranges name are available; a run need not start at tick 0 and need not have one step throughout.",
        tags = {"visualizer / environment"},
        queryParams = {
            @OpenApiParam(name = "runId", description = "Optional simulation run ID (defaults to latest run)", required = false)
        },
        responses = {
            @OpenApiResponse(status = "200", description = "OK", content = @OpenApiContent(from = TickRangesResponseDto.class)),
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

        LOGGER.debug("Retrieving recorded ticks: runId={}", runId);

        final CacheConfig cacheConfig = settings.ticksCache;

        try (final IDatabaseReader reader = databaseProvider.createReader(runId)) {
            // How far the index has come, from one aggregate query: it carries the ETag and it
            // decides whether the ranges have to be read again
            final ChunkIndexSummary summary = reader.getChunkIndexSummary();

            if (summary.chunkCount() == 0) {
                // Nothing recorded - return 404
                throw new VisualizerBaseController.NoRunIdException("No environment ticks available for run: " + runId);
            }

            // Generate ETag from everything the summary knows: a chunk filling a gap changes the
            // ranges without moving the highest tick, and a chunk recorded again with a different
            // number of ticks moves neither that nor the chunk count
            final String etag = "\"" + runId + "_" + summary.maxLastTick()
                + "_" + summary.chunkCount() + "_" + summary.sampleCount() + "\"";

            // Apply cache headers (may return 304 Not Modified if ETag matches)
            if (applyCacheHeaders(ctx, cacheConfig, etag)) {
                // 304 Not Modified was sent - return early, before the ranges are looked at
                return;
            }

            ctx.status(HttpStatus.OK).json(getOrLoadTickRanges(runId, summary, reader));
        } catch (VisualizerBaseController.NoRunIdException e) {
            throw e;
        } catch (RuntimeException e) {
            handleDatabaseException(e, runId);
        } catch (SQLException e) {
            if (isSchemaNotFound(e)) {
                throw new NoRunIdException("Run ID not found: " + runId);
            }
            throw e;
        }
    }

    /**
     * Returns the run's recorded ticks, reading of the chunk index only what the cached answer
     * does not already cover.
     * <p>
     * The cached entry says what its ranges cover, not what a summary reported when they were
     * read: a chunk that arrives between the summary and the read is part of the ranges, and
     * saying so keeps the next request on the cache. An index that still holds exactly what the
     * ranges cover is therefore answered without reading it. Otherwise the ranges are caught up
     * on from the chunk they end on; that catch-up is kept only when the chunks and ticks it took
     * in account for the whole difference, because only then did the index grow at its end alone.
     * Otherwise a chunk that was already there was written again, and the ranges are built anew
     * from the whole index.
     *
     * @param runId The run being asked about
     * @param summary The chunk index as this request found it
     * @param reader The reader of this request, used only when the index has moved
     * @return The response describing the run's recorded ticks
     * @throws SQLException if the database query fails
     * @throws VisualizerBaseController.NoRunIdException if the run has recorded no ticks
     */
    private TickRangesResponseDto getOrLoadTickRanges(final String runId, final ChunkIndexSummary summary,
                                                      final IDatabaseReader reader) throws SQLException {
        final CachedTickRanges cached = tickRangesCache.getIfPresent(runId);
        if (cached != null && cached.covered().equals(summary)) {
            return cached.response();
        }

        TickRangeExtension extension = null;
        ChunkIndexSummary covered = null;
        if (cached != null) {
            final Optional<TickRangeExtension> appended =
                reader.extendTickRanges(cached.response().ranges(), cached.lastFirstTick());
            if (appended.isPresent() && accountsForTheGrowth(cached.covered(), appended.get(), summary)) {
                extension = appended.get();
                covered = coveredBy(cached.covered(), extension);
            } else {
                LOGGER.debug("Rebuilding tick ranges of run {}: the {} chunks with {} ticks the ranges cover"
                    + " plus what follows them do not add up to the {} chunks with {} ticks the index holds",
                    runId, cached.covered().chunkCount(), cached.covered().sampleCount(),
                    summary.chunkCount(), summary.sampleCount());
            }
        }
        if (extension == null) {
            extension = reader.getTickRanges();
            covered = coveredBy(new ChunkIndexSummary(0L, 0L, 0L), extension);
        }

        final List<SampledTickRange> ranges = extension.ranges();
        if (ranges.isEmpty()) {
            // The summary counted chunks a moment ago; an index that lost them in between leaves
            // nothing to navigate
            throw new VisualizerBaseController.NoRunIdException("No environment ticks available for run: " + runId);
        }

        final TickRangesResponseDto response = new TickRangesResponseDto(
            ranges.get(0).first(), ranges.get(ranges.size() - 1).last(), ranges);
        tickRangesCache.put(runId, new CachedTickRanges(covered, response, extension.lastFirstTick()));
        return response;
    }

    /**
     * Describes the piece of chunk index that a read's ranges cover.
     * <p>
     * A read takes in what it read on top of what its caller already knew, and the ranges reach as
     * far as their last tick. Together that is the same shape as a summary of the index, which is
     * what makes the two comparable.
     *
     * @param before What the ranges covered before this read, all zero for a read from nothing
     * @param extension The read and its ranges
     * @return The chunks, the highest tick and the ticks the ranges now cover
     */
    private static ChunkIndexSummary coveredBy(final ChunkIndexSummary before,
                                               final TickRangeExtension extension) {
        final List<SampledTickRange> ranges = extension.ranges();
        final long maxLastTick = ranges.isEmpty() ? 0L : ranges.get(ranges.size() - 1).last();
        return new ChunkIndexSummary(
            before.chunkCount() + extension.addedChunks(),
            maxLastTick,
            before.sampleCount() + extension.addedSamples());
    }

    /**
     * Tells whether what a catch-up read took in is exactly what the index gained.
     * <p>
     * An indexer that only appends leaves every chunk before the catch-up untouched, so the chunks
     * and the ticks the index now holds are the covered ones plus the appended ones. Any other
     * outcome means a chunk that was already counted has changed, and what was known about it no
     * longer holds.
     *
     * @param covered What the cached ranges cover
     * @param appended What the catch-up read took in
     * @param current The summary this request found
     * @return true if the catch-up describes the whole difference between the two
     */
    private static boolean accountsForTheGrowth(final ChunkIndexSummary covered,
                                                final TickRangeExtension appended,
                                                final ChunkIndexSummary current) {
        return covered.chunkCount() + appended.addedChunks() == current.chunkCount()
            && covered.sampleCount() + appended.addedSamples() == current.sampleCount();
    }

}
