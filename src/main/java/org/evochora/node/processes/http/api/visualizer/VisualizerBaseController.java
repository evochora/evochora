package org.evochora.node.processes.http.api.visualizer;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.resources.database.IDatabaseReaderProvider;
import org.evochora.datapipeline.api.resources.database.OrganismNotFoundException;
import org.evochora.datapipeline.api.resources.database.TickNotFoundException;
import org.evochora.node.processes.http.RequestFailure;
import org.evochora.node.spi.ControllerDependencies;
import org.evochora.node.spi.IController;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.HttpResponseException;
import io.javalin.http.HttpStatus;

/**
 * Base controller for visualizer API endpoints with shared functionality.
 * <p>
 * Provides common methods for run ID resolution and exception handling
 * that are shared across visualizer controllers (Environment, Simulation, etc.).
 * <p>
 * Key features:
 * <ul>
 *   <li>Run ID resolution (query parameter → latest run)</li>
 *   <li>Standardized exception handling</li>
 *   <li>Error response formatting</li>
 * </ul>
 * <p>
 * Thread Safety: This controller is thread-safe and can handle concurrent requests.
 */
public abstract class VisualizerBaseController implements IController {

    private static final Logger LOGGER = LoggerFactory.getLogger(VisualizerBaseController.class);
    
    /**
     * Source of the per-request database readers through which the visualizer endpoints read a
     * stored run. It is taken from the dependencies while the controller is constructed. Each
     * reader it hands out owns a database connection that the requesting handler must close again.
     */
    protected final IDatabaseReaderProvider databaseProvider;

    /**
     * Constructs a new VisualizerBaseController.
     *
     * @param dependencies What the HTTP server hands its controllers; it holds the
     *                     {@link IDatabaseReaderProvider}.
     */
    protected VisualizerBaseController(final ControllerDependencies dependencies) {
        this.databaseProvider = dependencies.get(IDatabaseReaderProvider.class);
    }

    /**
     * Answers a request, and answers its failure with the status that says what went wrong:
     * <ul>
     *   <li>IllegalArgumentException → 400 Bad Request</li>
     *   <li>NoRunIdException → 404 Not Found</li>
     *   <li>TickNotFoundException → 404 Not Found</li>
     *   <li>OrganismNotFoundException → 404 Not Found</li>
     *   <li>PoolExhaustionException → 429 Too Many Requests</li>
     *   <li>SQLException → 404 Not Found if the code says the run is not there,
     *       500 Internal Server Error otherwise</li>
     *   <li>any other exception → 500 Internal Server Error</li>
     * </ul>
     * An {@link HttpResponseException} carries its own answer and is left to Javalin.
     * <p>
     * A subclass registers each of its routes with this method around the endpoint:
     * {@code routes.get(path, ctx -> answer(ctx, this::endpoint))}.
     *
     * @param ctx The request
     * @param endpoint What answers it
     */
    protected void answer(final Context ctx, final Handler endpoint) {
        try {
            endpoint.handle(ctx);
        } catch (final HttpResponseException e) {
            throw e;
        } catch (final IllegalArgumentException e) {
            LOGGER.warn("Invalid request parameters for {}: {}", ctx.path(), e.getMessage());
            ctx.status(HttpStatus.BAD_REQUEST).json(createErrorBody(HttpStatus.BAD_REQUEST, e.getMessage()));
        } catch (final NoRunIdException e) {
            LOGGER.debug("No run ID available for request {}: {}", ctx.path(), e.getMessage());
            ctx.status(HttpStatus.NOT_FOUND).json(createErrorBody(HttpStatus.NOT_FOUND, e.getMessage()));
        } catch (final TickNotFoundException e) {
            LOGGER.debug("Client requested a tick that was not found for {}: {}", ctx.path(), e.getMessage());
            ctx.status(HttpStatus.NOT_FOUND).json(createErrorBody(HttpStatus.NOT_FOUND, e.getMessage()));
        } catch (final OrganismNotFoundException e) {
            LOGGER.debug("Client requested an organism that was not found for {}: {}", ctx.path(), e.getMessage());
            ctx.status(HttpStatus.NOT_FOUND).json(createErrorBody(HttpStatus.NOT_FOUND, e.getMessage()));
        } catch (final PoolExhaustionException e) {
            LOGGER.warn("Connection pool exhausted for request {}: {}", ctx.path(), e.getMessage());
            ctx.status(HttpStatus.TOO_MANY_REQUESTS).json(createErrorBody(HttpStatus.TOO_MANY_REQUESTS, "Server is under heavy load, please try again later"));
        } catch (final SQLException e) {
            // Which codes mean "the requested run is not there" is decided in one place, so that
            // the answer is the same as from the endpoints that catch the exception themselves.
            if (isSchemaNotFound(e)) {
                LOGGER.debug("Table/schema not found for request {}: {}", ctx.path(), e.getMessage());
                ctx.status(HttpStatus.NOT_FOUND).json(createErrorBody(HttpStatus.NOT_FOUND,
                    "Requested data not available. The simulation may have been created with a different schema version."));
            } else {
                final String reference = newErrorReference();
                RequestFailure.log(LOGGER, "Database error", ctx.path(), reference, e);
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR).json(createErrorBody(
                    HttpStatus.INTERNAL_SERVER_ERROR, "Database error occurred", reference));
            }
        } catch (final Exception e) {
            final String reference = newErrorReference();
            RequestFailure.log(LOGGER, "Unhandled exception", ctx.path(), reference, e);
            ctx.status(HttpStatus.INTERNAL_SERVER_ERROR).json(createErrorBody(
                HttpStatus.INTERNAL_SERVER_ERROR, "An internal server error occurred", reference));
        }
    }

    /**
     * A short reference tying one answer to one line in the log.
     * <p>
     * A failure the server cannot explain to the client - the message would say more about the
     * inside of the process than a client should learn - leaves the caller with nothing to report
     * beyond "it broke". The reference is the missing half: it travels in the answer and stands in
     * the log line next to the cause, so a report of it leads to the failure it came from.
     *
     * @return An eight-character reference, unique enough to find one failure among a day's logs
     */
    private static String newErrorReference() {
        return java.util.UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * Resolves the run ID from query parameters or falls back to the latest run.
     * <p>
     * Resolution order:
     * <ol>
     *   <li>Query parameter "runId" (if provided)</li>
     *   <li>Latest run from database (if available)</li>
     *   <li>Throw NoRunIdException (if no runs exist)</li>
     * </ol>
     *
     * @param ctx The Javalin context for accessing query parameters
     * @return The resolved run ID
     * @throws NoRunIdException if no run ID is available
     */
    protected String resolveRunId(final Context ctx) {
        // Check query parameter first
        final String queryRunId = ctx.queryParam("runId");
        if (queryRunId != null && !queryRunId.trim().isEmpty()) {
            return queryRunId.trim();
        }
        
        // Fall back to latest run
        try {
            final String latestRunId = databaseProvider.findLatestRunId();
            if (latestRunId == null) {
                throw new NoRunIdException("No simulation runs available");
            }
            return latestRunId;
        } catch (java.sql.SQLException e) {
            // Wrap SQLException in RuntimeException - answer() turns it into the answer
            throw new RuntimeException("Failed to find latest run ID", e);
        }
    }

    /**
     * Creates a standardized error response body.
     *
     * @param status  The HTTP status code
     * @param message The error message
     * @return Map containing error details
     */
    protected Map<String, Object> createErrorBody(final HttpStatus status, final String message) {
        return createErrorBody(status, message, null);
    }

    /**
     * Builds the error body, naming the log line that holds the cause.
     *
     * @param status The HTTP status of the answer
     * @param message What the client is told
     * @param reference The reference of the matching log line, or null when the message already
     *                  says what happened - a malformed parameter needs no lookup
     * @return The body to serialize
     */
    protected Map<String, Object> createErrorBody(final HttpStatus status, final String message,
                                                  final String reference) {
        final Map<String, Object> errorBody = new HashMap<>();
        errorBody.put("timestamp", java.time.Instant.now().toString());
        errorBody.put("status", status.getCode());
        errorBody.put("error", status.getMessage());
        errorBody.put("message", message);
        if (reference != null) {
            errorBody.put("reference", reference);
        }
        return errorBody;
    }

    /**
     * Applies HTTP cache headers based on the provided cache configuration.
     * <p>
     * This method handles:
     * <ul>
     *   <li>Cache-Control header (no-cache if disabled, or max-age if enabled)</li>
     *   <li>ETag header (if ETags are enabled)</li>
     *   <li>If-None-Match validation (returns 304 Not Modified if ETag matches)</li>
     * </ul>
     * <p>
     * If cache is disabled, sets {@code Cache-Control: no-cache, no-store, must-revalidate}
     * and returns early (no ETag processing).
     * <p>
     * If ETag validation is enabled and the client's If-None-Match header matches the provided
     * ETag, sets status to 304 Not Modified and returns early (skips database query).
     * <p>
     * <strong>Thread Safety:</strong> This method is thread-safe and can be called concurrently.
     *
     * @param ctx    The Javalin context for setting headers and status
     * @param config How the answers of the endpoint are cached
     * @param etag   The ETag value to use (only used if ETags are enabled)
     * @return true if 304 Not Modified was sent (caller should return early), false otherwise
     */
    protected boolean applyCacheHeaders(final Context ctx, final CacheConfig config, final String etag) {
        if (!config.settings.enabled) {
            // Cache disabled - set no-cache headers and return
            ctx.header("Cache-Control", "no-cache, no-store, must-revalidate");
            return false;
        }

        // Cache enabled - check ETag validation if configured
        if (config.settings.useETag) {
            final String ifNoneMatch = ctx.header("If-None-Match");
            if (ifNoneMatch != null && ifNoneMatch.equals(etag)) {
                // Client has current version - return 304 Not Modified
                ctx.status(HttpStatus.NOT_MODIFIED);
                return true; // Indicate that 304 was sent
            }
            // Set ETag header for client to cache
            ctx.header("ETag", etag);
        }

        // Set Cache-Control header with max-age
        ctx.header("Cache-Control", String.format("public, max-age=%d, must-revalidate",
            TimeUnit.MILLISECONDS.toSeconds(config.settings.maxAgeMs)));
        return false; // Normal response should continue
    }

    /**
     * How the answers of one endpoint are cached by browsers and proxies.
     * <p>
     * {@link #read(ConfigReader, String)} reads it from the block a controller has for the endpoint
     * under its {@code http-cache}:
     * <pre>
     * ticks { enabled = true, max-age = 60s, use-etag = true }
     * </pre>
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    protected static final class CacheConfig {

        /**
         * The settings of the caching of an endpoint, read from the block of the endpoint.
         * <p>
         * <strong>Thread Safety:</strong> immutable.
         */
        private static final class Settings {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String ENABLED = KEYS.add("enabled");
            private static final String MAX_AGE = KEYS.add("max-age");
            private static final String USE_ETAG = KEYS.add("use-etag");

            /** Whether the answers may be cached. */
            private final boolean enabled;

            /** The milliseconds an answer may be cached, whole seconds; counts only while caching is enabled. */
            private final long maxAgeMs;

            /** Whether answers carry an ETag; counts only while caching is enabled. */
            private final boolean useETag;

            /**
             * Reads the settings.
             *
             * @param reader the reader of the block
             * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or
             *                                       out of its range; the message names the setting
             */
            private Settings(final ConfigReader reader) {
                enabled = reader.requiredBoolean(ENABLED);
                maxAgeMs = reader.requiredDuration(MAX_AGE, TimeUnit.SECONDS, 0);
                useETag = reader.requiredBoolean(USE_ETAG);
            }
        }

        /** What the block of the endpoint sets. */
        private final Settings settings;

        private CacheConfig(final Settings settings) {
            this.settings = settings;
        }

        /**
         * Reads the block that says how the answers of an endpoint are cached.
         *
         * @param reader the reader of the block that holds the blocks of the endpoints
         * @param key the key of the endpoint in that block
         * @return the caching the block sets
         * @throws org.evochora.util.InvalidConfigurationException if the block is missing, no block or holds a key it does
         *                                       not know, or if one of its settings is missing or of the
         *                                       wrong type; the message names the setting
         */
        static CacheConfig read(final ConfigReader reader, final String key) {
            return new CacheConfig(new Settings(reader.block(key, Settings.KEYS)));
        }
    }

    /**
     * Checks if a SQLException indicates HikariCP connection pool exhaustion.
     * <p>
     * HikariCP throws {@link SQLTransientConnectionException} when no connection
     * can be acquired within the configured timeout. This is distinct from H2's
     * LOCK_TIMEOUT (error code 50200), which indicates table-level lock contention
     * between concurrent readers and writers.
     *
     * @param sqlEx The SQLException to check
     * @return {@code true} if this is a pool exhaustion error
     */
    protected static boolean isPoolExhaustion(final SQLException sqlEx) {
        return sqlEx instanceof SQLTransientConnectionException;
    }

    /**
     * Checks if a SQLException indicates that a schema or table does not exist in H2.
     * <p>
     * H2 error codes:
     * <ul>
     *   <li>90079 — Schema not found ({@code SCHEMA_NOT_FOUND_1}, thrown by SET SCHEMA)</li>
     *   <li>42104 — Table or view not found in empty database ({@code TABLE_OR_VIEW_NOT_FOUND_DATABASE_EMPTY_1})</li>
     *   <li>42102 — Table or view not found ({@code TABLE_OR_VIEW_NOT_FOUND_1})</li>
     * </ul>
     * These indicate the client requested a run ID whose schema has not been created yet.
     *
     * @param sqlEx The SQLException to check
     * @return {@code true} if this is a schema/table-not-found error
     */
    protected static boolean isSchemaNotFound(final SQLException sqlEx) {
        int code = sqlEx.getErrorCode();
        return code == 90079 || code == 42104 || code == 42102;
    }

    /**
     * Exception thrown when no run ID is available for the request.
     */
    public static class NoRunIdException extends RuntimeException {
        /**
         * Creates the exception without an underlying cause, for the case that the requested run
         * simply is not there.
         *
         * @param message names the run that was looked for, or states that no run exists at all
         */
        public NoRunIdException(final String message) {
            super(message);
        }
        
        /**
         * Creates the exception from a lower-level failure that shows the run to be unavailable,
         * such as a database error naming a schema that does not exist.
         *
         * @param message names the run that was looked for, or states that no run exists at all
         * @param cause the failure that revealed the run to be unavailable
         */
        public NoRunIdException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Exception thrown when the connection pool is exhausted or a timeout occurs.
     */
    public static class PoolExhaustionException extends RuntimeException {
        /**
         * Creates the exception without an underlying cause.
         *
         * @param message describes which access could not obtain a connection
         */
        public PoolExhaustionException(final String message) {
            super(message);
        }
        
        /**
         * Creates the exception from the database failure that reported the exhausted pool.
         *
         * @param message describes which access could not obtain a connection
         * @param cause the database failure that reported the exhausted pool
         */
        public PoolExhaustionException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }
}

