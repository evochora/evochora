package org.evochora.node.processes.http.api.visualizer;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import org.evochora.datapipeline.CellStateTestHelper;
import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.contracts.CellHttpResponse;
import org.evochora.datapipeline.api.contracts.EnvironmentHttpResponse;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.contracts.TickDelta;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.contracts.OrganismState;
import org.evochora.datapipeline.api.contracts.Vector;
import org.evochora.datapipeline.api.resources.database.IDatabaseReaderProvider;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareEnvironmentDataWriter;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataReader;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataWriter;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareOrganismDataWriter;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.datapipeline.resources.database.H2Database;
import org.evochora.datapipeline.resources.database.H2StrategyConfigs;
import org.evochora.datapipeline.resources.storage.FileSystemStorageConfigs;
import org.evochora.datapipeline.resources.storage.FileSystemStorageResource;
import org.evochora.datapipeline.resources.topics.H2TopicResource;
import org.evochora.datapipeline.services.indexers.EnvironmentIndexer;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogTimeline;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.node.spi.ControllerDependencies;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.server.AbstractConnector;
import org.eclipse.jetty.server.Connector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import io.javalin.Javalin;
import org.evochora.node.processes.http.JavalinFactory;
import io.javalin.config.RoutesConfig;
import io.restassured.response.Response;

/**
 * Integration test for EnvironmentIndexer and EnvironmentController.
 * <p>
 * Tests end-to-end flow:
 * <ul>
 *   <li>Write test data to storage</li>
 *   <li>EnvironmentIndexer indexes data into H2 database</li>
 *   <li>EnvironmentController reads data via HTTP API</li>
 * </ul>
 * <p>
 * Uses real H2Database, real FileSystemStorageResource, real H2TopicResource, and real EnvironmentController.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
@LogTimeline
@AllowLog(level = LogLevel.WARN, loggerPattern = ".*EnvironmentIndexer.*", messagePattern = "Run .* was written by .* and is read by .*")
class EnvironmentControllerIntegrationTest {

    private static final Logger LOGGER = LoggerFactory.getLogger(EnvironmentControllerIntegrationTest.class);

    private H2Database testDatabase;
    private FileSystemStorageResource testStorage;
    private H2TopicResource<BatchInfo> testBatchTopic;
    private EnvironmentIndexer<?> indexer;
    private Javalin app;
    private String dbUrl;

    @TempDir
    Path tempStorageDir;

    @BeforeEach
    void setUp() {
        // Setup temporary storage for file operations
        Config storageConfig = FileSystemStorageConfigs.settings(tempStorageDir.toAbsolutePath());
        testStorage = new FileSystemStorageResource("test-storage", storageConfig);

        // Setup in-memory H2 database with unique name for parallel testing
        dbUrl = "jdbc:h2:mem:test-env-controller-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL";
        Config dbConfig = ConfigFactory.parseString(
            "jdbcUrl = \"" + dbUrl + "\"\n" +
            "username = \"sa\"\n" +
            "password = \"\"\n" +
            "maxPoolSize = 10\n" +
            "h2EnvironmentStrategy.settings.compression { enabled = true, codec = \"zstd\", level = 3 }\n"
        ).withFallback(H2StrategyConfigs.strategies(tempStorageDir.toAbsolutePath().resolve("env-chunks")));
        testDatabase = new H2Database("test-db", dbConfig);

        // Setup H2 topic for batch processing
        String topicJdbcUrl = "jdbc:h2:mem:test-batch-topic-" + UUID.randomUUID();
        Config topicConfig = ConfigFactory.parseString(
            "jdbcUrl = \"" + topicJdbcUrl + "\"\n" +
            "username = \"sa\"\n" +
            "password = \"\"\n" +
            "claimTimeout = 300\n" +
            "pollIntervalMs = 10"
        );
        testBatchTopic = new H2TopicResource<>("batch-topic", topicConfig);
    }

    @AfterEach
    void tearDown() throws Exception {
        // Stop HTTP server
        if (app != null) {
            logServerState();
            app.stop();
        }

        // Stop indexer if still running
        if (indexer != null && indexer.getCurrentState() != IService.State.STOPPED && indexer.getCurrentState() != IService.State.ERROR) {
            indexer.stop();
            await().atMost(5, TimeUnit.SECONDS)
                .until(() -> indexer.getCurrentState() == IService.State.STOPPED || indexer.getCurrentState() == IService.State.ERROR);
        }

        // Close resources
        if (testBatchTopic != null) {
            testBatchTopic.close();
        }

        if (testDatabase != null) {
            testDatabase.close();
        }
    }

    @Test
    void testEnvironmentIndexerToControllerFlow() throws Exception {
        // Given: Test run with metadata
        String runId = "test-run-" + UUID.randomUUID();
        SimulationMetadata metadata = createMetadata(runId, new int[]{10, 10}, false);

        // Index metadata first (required by EnvironmentIndexer)
        indexMetadata(runId, metadata);

        // Setup test data: 2D 10x10 grid, put cells at specific positions
        List<TickData> batch1 = List.of(
            TickData.newBuilder()
                .setTickNumber(1L)
                .setSimulationRunId(runId)
                .setCellColumns(CellStateTestHelper.createColumnsFromCells(List.of(
                    CellStateTestHelper.createCellStateBuilder(0, 100, 1, 50, 0).build(),  // (0,0)
                    CellStateTestHelper.createCellStateBuilder(5, 101, 2, 60, 0).build(),  // (5,0)
                    CellStateTestHelper.createCellStateBuilder(15, 102, 1, 70, 0).build()  // (5,1)
                )))
                .build()
        );

        // Write batches to storage and send notifications
        writeBatchAndNotify(runId, batch1);

        // When: Start indexer
        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 1
            flush-timeout-ms = 1000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId));

        indexer = createEnvironmentIndexer("test-indexer", config);
        indexer.start();

        // Wait for indexer to process both batches
        await().atMost(10, TimeUnit.SECONDS)
            .until(() -> indexer.getMetrics().get("ticks_processed").longValue() >= 1);

        // Then: Verify metrics
        assertThat(indexer.getMetrics().get("ticks_processed").longValue()).isEqualTo(1);
        assertThat(indexer.getMetrics().get("batches_processed").longValue()).isEqualTo(1);

        // The controller reads from the test database
        ControllerDependencies dependencies = new ControllerDependencies(Map.of(IDatabaseReaderProvider.class, testDatabase));

        // Create and register EnvironmentController with HTTP cache enabled for testing
        Config controllerConfig = ConfigFactory.parseString("""
            http-cache {
              environment {
                enabled = true
                max-age = 31536000
                use-etag = true
              }
            }
            """).withFallback(VisualizerSettings.ENVIRONMENT);
        EnvironmentController controller = new EnvironmentController(dependencies, controllerConfig);
        // Now: Start HTTP server with EnvironmentController
        app = startApp(routes -> controller.registerRoutes(routes, "/visualizer/api/environment"));
        int port = app.port();

        // Query data via HTTP API using RestAssured (now returns Protobuf binary)
        Response resp = given()
            .port(port)
            .basePath("/visualizer/api/environment")
            .queryParam("region", "0,10,0,10")
            .queryParam("runId", runId)
            .accept("application/x-protobuf")
            .get("/1");
        
        // Verify HTTP response status and headers
        resp.then()
            .statusCode(200)
            .contentType("application/x-protobuf")
            .header("Cache-Control", containsString("must-revalidate"));  // HTTP cache header check
        
        // Parse Protobuf response
        byte[] responseBytes = resp.asByteArray();
        EnvironmentHttpResponse envResponse = EnvironmentHttpResponse.parseFrom(responseBytes);
        
        // Verify cell count
        assertThat(envResponse.getCellsCount()).isEqualTo(3);
        
        // Verify detailed cell data
        List<CellHttpResponse> cells = envResponse.getCellsList();
        
        // Cell at flatIndex=0 → (0,0)
        assertThat(cells.get(0).getCoordinatesList()).containsExactly(0, 0);
        assertThat(cells.get(0).getOwnerId()).isEqualTo(100);
        
        // Cell at flatIndex=5 → (0,5)
        assertThat(cells.get(1).getCoordinatesList()).containsExactly(0, 5);
        
        // Cell at flatIndex=15 → (1,5) in row-major
        assertThat(cells.get(2).getCoordinatesList()).containsExactly(1, 5);
    }

    @Test
    void httpEndpoint_cacheHeadersSet() throws Exception {
        // Given: Set up test data
        String runId = "test-run-" + UUID.randomUUID();
        SimulationMetadata metadata = createMetadata(runId, new int[]{10, 10}, false);
        
        indexMetadata(runId, metadata);
        
        List<TickData> batch1 = List.of(
            TickData.newBuilder()
                .setTickNumber(1L)
                .setSimulationRunId(runId)
                .setCellColumns(CellStateTestHelper.createColumnsFromCells(List.of(
                    CellStateTestHelper.createCellStateBuilder(0, 100, 1, 50, 0).build()
                )))
                .build()
        );
        
        writeBatchAndNotify(runId, batch1);
        
        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 1
            flush-timeout-ms = 1000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId));
        
        indexer = createEnvironmentIndexer("test-indexer", config);
        indexer.start();
        
        await().atMost(10, TimeUnit.SECONDS)
            .until(() -> indexer.getMetrics().get("ticks_processed").longValue() >= 1);
        
        ControllerDependencies dependencies = new ControllerDependencies(Map.of(IDatabaseReaderProvider.class, testDatabase));
        
        // Configure HTTP cache for testing (enabled with ETag)
        Config controllerConfig = ConfigFactory.parseString("""
            http-cache {
              environment {
                enabled = true
                max-age = 31536000
                use-etag = true
              }
            }
            """).withFallback(VisualizerSettings.ENVIRONMENT);
        EnvironmentController controller = new EnvironmentController(dependencies, controllerConfig);
        // Setup HTTP server
        app = startApp(routes -> controller.registerRoutes(routes, "/visualizer/api/environment"));
        int port = app.port();
        
        // When: Make HTTP request
        Response resp = given()
            .port(port)
            .basePath("/visualizer/api/environment")
            .queryParam("region", "0,10,0,10")
            .queryParam("runId", runId)
            .get("/1");
        
        // Then: Verify cache headers are set correctly
        resp.then()
            .statusCode(200)
            .header("Cache-Control", equalTo("public, max-age=31536000, must-revalidate"))
            .header("ETag", notNullValue());
        
        // The ETag names run, tick, region and minimap size
        assertThat(resp.header("ETag")).isEqualTo("\"" + runId + "_1_0,10,0,10_nominimap\"");
    }

    @Test
    void minimap_sizeFollowsTheParameter() throws Exception {
        // Given: A 600x450 world with one tick, larger than the default minimap and smaller than 900
        String runId = "test-run-" + UUID.randomUUID();
        indexMetadata(runId, createMetadata(runId, new int[]{600, 450}, false));
        writeBatchAndNotify(runId, List.of(
            TickData.newBuilder()
                .setTickNumber(1L)
                .setSimulationRunId(runId)
                .setCellColumns(CellStateTestHelper.createColumnsFromCells(List.of(
                    CellStateTestHelper.createCellStateBuilder(0, 100, 1, 50, 0).build()
                )))
                .build()
        ));

        indexer = createEnvironmentIndexer("test-indexer", ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 1
            flush-timeout-ms = 1000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId)));
        indexer.start();
        await().atMost(10, TimeUnit.SECONDS)
            .until(() -> indexer.getMetrics().get("ticks_processed").longValue() >= 1);

        ControllerDependencies dependencies = new ControllerDependencies(Map.of(IDatabaseReaderProvider.class, testDatabase));
        app = startApp(routes -> new EnvironmentController(dependencies, VisualizerSettings.ENVIRONMENT).registerRoutes(routes, "/visualizer/api/environment"));

        // When: minimap without a value and with 900
        EnvironmentHttpResponse byDefault = requestMinimap(app.port(), runId, "minimap");
        EnvironmentHttpResponse sized = requestMinimap(app.port(), runId, "minimap=900");

        // Then: the default is 300 pixels on the longer edge; 900 is followed as far as the world
        // goes, a minimap is never larger than the world; the aspect ratio stays 4:3
        assertThat(byDefault.getMinimap().getWidth()).isEqualTo(300);
        assertThat(byDefault.getMinimap().getHeight()).isEqualTo(225);
        assertThat(sized.getMinimap().getWidth()).isEqualTo(600);
        assertThat(sized.getMinimap().getHeight()).isEqualTo(450);
        assertThat(sized.getMinimap().getCellTypes().size()).isEqualTo(600 * 450);
    }

    /**
     * Requests tick 1 of a run with the given minimap query and parses the answer.
     *
     * @param port The port of the running server.
     * @param runId The run to read.
     * @param minimapQuery The minimap part of the query string, e.g. {@code minimap=900}.
     * @return The parsed environment response.
     */
    private EnvironmentHttpResponse requestMinimap(int port, String runId, String minimapQuery)
            throws Exception {
        Response resp = given()
            .port(port)
            .basePath("/visualizer/api/environment")
            .urlEncodingEnabled(false)
            .get("/1?runId=" + runId + "&" + minimapQuery);
        resp.then().statusCode(200);
        byte[] body = resp.asByteArray();
        LOGGER.info("Client received the whole answer: {} bytes for '{}'", body.length, minimapQuery);
        return EnvironmentHttpResponse.parseFrom(body);
    }

    /**
     * Starts the server on a free port with the given routes, and with a request logger that notes every request the server
     * has finished, with its status, duration and thread, so that the log timeline of a failing
     * test shows when the server was done with each answer.
     */
    private Javalin startApp(final Consumer<RoutesConfig> routes) {
        return JavalinFactory.create(config -> {
                config.requestLogger.http((ctx, ms) ->
                    LOGGER.info("Server finished {} {}{} with {} in {} ms on {}", ctx.method(), ctx.path(),
                            ctx.queryString() == null ? "" : "?" + ctx.queryString(), ctx.statusCode(), ms,
                            Thread.currentThread().getName()));
                routes.accept(config.routes);
            })
            .start(0);
    }

    /**
     * Logs, right before the server is stopped, every connection the server still holds, in
     * Jetty's own words (fill and flush state of the endpoint, parser, generator and channel state
     * of the connection), and the stack of
     * every Jetty pool thread that is not idle. The entry lands in the log timeline that a failing
     * test reports.
     * <p>
     * TODO (open investigation): this class fails now and then on the Windows CI runner, never on
     * Linux and never locally, in {@code minimap_sizeFollowsTheParameter}: the log watch reports
     * a Javalin ERROR "Exception occurred while servicing http-request" logged during the
     * teardown, carrying a {@code ClosedChannelException} created in Jetty's closing of the
     * connections, or an {@code IOException} "Close SendCallback in state PROCESSING" for an
     * answer with status 200. Both are what Jetty throws into a pool thread that is still
     * finishing an answer when its connection is closed under it; Javalin stops its server
     * without a stop timeout, so stopping closes every connection at once. The suspected cause
     * is therefore a race: the client has read the whole answer, the test ends and stops the
     * server, while the pool thread that sent the answer has not yet left the send. The report of
     * the next failure decides it. This entry showing a pool thread inside the send of the last
     * request, or a connection whose write flusher is not idle, confirms it; this entry showing
     * every connection and every pool thread idle refutes it, and the stacks the log watch takes
     * when the error is logged show what else was running. A fix follows the finding, not the
     * suspicion.
     */
    private void logServerState() {
        StringBuilder state = new StringBuilder();
        for (Connector connector : app.jettyServer().server().getConnectors()) {
            if (connector instanceof AbstractConnector withEndPoints) {
                for (EndPoint endPoint : withEndPoints.getConnectedEndPoints()) {
                    state.append("\n  connection ").append(endPoint);
                }
            }
        }
        for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
            Thread thread = entry.getKey();
            StackTraceElement[] frames = entry.getValue();
            if (!thread.getName().startsWith("JettyServerThreadPool") || isIdle(frames)) {
                continue;
            }
            state.append("\n  busy thread \"").append(thread.getName()).append("\" ").append(thread.getState());
            for (int i = 0; i < frames.length && i < 30; i++) {
                state.append("\n    at ").append(frames[i]);
            }
        }
        LOGGER.info("Server state before the stop:{}", state.isEmpty() ? " no connection, every pool thread idle" : state);
    }

    /**
     * Whether a Jetty pool thread waits for work: in the pool's job poll, as a reserved thread,
     * in the selector's select, or as the acceptor.
     */
    private static boolean isIdle(StackTraceElement[] frames) {
        for (StackTraceElement frame : frames) {
            String method = frame.getMethodName();
            if (method.equals("idleJobPoll") || method.equals("reservedWait")
                    || (method.equals("select") && frame.getClassName().startsWith("org.eclipse.jetty.io.ManagedSelector"))
                    || frame.getClassName().endsWith("AbstractConnector$Acceptor")) {
                return true;
            }
        }
        return false;
    }

    @Test
    void httpEndpoint_runIdFallback_usesLatest() throws Exception {
        // Given: Set up test data with two runs (older and newer)
        // IMPORTANT: "findLatestRunId" sorts by SCHEMA_NAME alphabetically DESC.
        // Schema names are created as "SIM_" + sanitized(runId).uppercase().
        // To ensure the newer run comes first in DESC order, we need it to be lexicographically LAST.
        // Prefix "A" for older (comes BEFORE), "B" for newer (comes AFTER).
        String baseUuid = UUID.randomUUID().toString();
        String oldRunId = "A-older-" + baseUuid;
        String newRunId = "B-newer-" + baseUuid;
        
        // Setup separate topic for older run
        String oldTopicJdbcUrl = "jdbc:h2:mem:test-batch-topic-old-" + UUID.randomUUID();
        Config oldTopicConfig = ConfigFactory.parseString(
            "jdbcUrl = \"" + oldTopicJdbcUrl + "\"\n" +
            "username = \"sa\"\n" +
            "password = \"\"\n" +
            "claimTimeout = 300\n" +
            "pollIntervalMs = 10"
        );
        H2TopicResource<BatchInfo> oldBatchTopic = new H2TopicResource<>("batch-topic-old", oldTopicConfig);
        
        // Setup older run
        SimulationMetadata oldMetadata = createMetadata(oldRunId, new int[]{10, 10}, false);
        indexMetadata(oldRunId, oldMetadata);
        
        List<TickData> oldBatch = List.of(
            TickData.newBuilder()
                .setTickNumber(1L)
                .setSimulationRunId(oldRunId)
                .setCellColumns(CellStateTestHelper.createColumnsFromCells(List.of(
                    CellStateTestHelper.createCellStateBuilder(0, 100, 1, 50, 0).build()
                )))
                .build()
        );
        
        writeBatchAndNotifyWithTopic(oldRunId, oldBatch, oldBatchTopic);
        
        Config oldConfig = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 1
            flush-timeout-ms = 1000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(oldRunId));
        
        EnvironmentIndexer<?> oldIndexer = createEnvironmentIndexerWithTopic("old-indexer", oldConfig, oldBatchTopic);
        oldIndexer.start();
        
        await().atMost(10, TimeUnit.SECONDS)
            .until(() -> oldIndexer.getMetrics().get("ticks_processed").longValue() >= 1);
        oldIndexer.stop();
        oldBatchTopic.close();
        
        // Setup newer run (reuses testBatchTopic from setUp)
        // Note: We don't need a delay for different timestamps because schema names
        // are sorted alphabetically and our run IDs ensure the newer one sorts last
        SimulationMetadata newMetadata = createMetadata(newRunId, new int[]{10, 10}, false);
        indexMetadata(newRunId, newMetadata);
        
        List<TickData> newBatch = List.of(
            TickData.newBuilder()
                .setTickNumber(1L)
                .setSimulationRunId(newRunId)
                .setCellColumns(CellStateTestHelper.createColumnsFromCells(List.of(
                    CellStateTestHelper.createCellStateBuilder(5, 200, 2, 75, 0).build()
                )))
                .build()
        );
        
        writeBatchAndNotify(newRunId, newBatch);
        
        Config newConfig = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 1
            flush-timeout-ms = 1000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(newRunId));
        
        indexer = createEnvironmentIndexer("new-indexer", newConfig);
        indexer.start();
        
        await().atMost(10, TimeUnit.SECONDS)
            .until(() -> indexer.getMetrics().get("ticks_processed").longValue() >= 1);
        
        ControllerDependencies dependencies = new ControllerDependencies(Map.of(IDatabaseReaderProvider.class, testDatabase));
        
        Config controllerConfig = VisualizerSettings.ENVIRONMENT;
        EnvironmentController controller = new EnvironmentController(dependencies, controllerConfig);
        // Setup HTTP server
        app = startApp(routes -> controller.registerRoutes(routes, "/visualizer/api/environment"));
        int port = app.port();
        
        // When: Make HTTP request WITHOUT runId parameter (should fallback to latest)
        Response resp = given()
            .port(port)
            .basePath("/visualizer/api/environment")
            .queryParam("region", "0,10,0,10")
            .accept("application/x-protobuf")
            // Note: NO runId parameter!
            .get("/1");
        
        // Then: Should return data from the NEWER run (latest)
        resp.then()
            .statusCode(200)
            .contentType("application/x-protobuf");
        
        // Parse Protobuf and verify
        byte[] responseBytes = resp.asByteArray();
        EnvironmentHttpResponse envResponse = EnvironmentHttpResponse.parseFrom(responseBytes);
        assertThat(envResponse.getCellsCount()).isEqualTo(1);
        assertThat(envResponse.getCells(0).getOwnerId()).isEqualTo(200); // Newer run has ownerId=200
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = ".*Region must have even number.*")
    void httpEndpoint_errorHandling_invalidRegion() throws Exception {
        // Given: Set up test data
        String runId = "test-run-" + UUID.randomUUID();
        SimulationMetadata metadata = createMetadata(runId, new int[]{10, 10}, false);
        
        indexMetadata(runId, metadata);
        
        List<TickData> batch1 = List.of(
            TickData.newBuilder()
                .setTickNumber(1L)
                .setSimulationRunId(runId)
                .setCellColumns(CellStateTestHelper.createColumnsFromCells(List.of(
                    CellStateTestHelper.createCellStateBuilder(0, 100, 1, 50, 0).build()
                )))
                .build()
        );
        
        writeBatchAndNotify(runId, batch1);
        
        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 1
            flush-timeout-ms = 1000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId));
        
        indexer = createEnvironmentIndexer("test-indexer", config);
        indexer.start();
        
        await().atMost(10, TimeUnit.SECONDS)
            .until(() -> indexer.getMetrics().get("ticks_processed").longValue() >= 1);
        
        ControllerDependencies dependencies = new ControllerDependencies(Map.of(IDatabaseReaderProvider.class, testDatabase));
        
        Config controllerConfig = VisualizerSettings.ENVIRONMENT;
        EnvironmentController controller = new EnvironmentController(dependencies, controllerConfig);
        // Setup HTTP server
        app = startApp(routes -> controller.registerRoutes(routes, "/visualizer/api/environment"));
        int port = app.port();
        
        // When: Make HTTP request with invalid region (odd number of values)
        Response resp = given()
            .port(port)
            .basePath("/visualizer/api/environment")
            .queryParam("region", "0,10,0")  // Only 3 values (invalid - must be even)
            .queryParam("runId", runId)
            .get("/1");
        
        // Then: Should return 400 with error message
        resp.then()
            .statusCode(400);
        
        // Check error message in response body (the actual error text from the spec)
        String body = resp.body().asString();
        assertThat(body).containsIgnoringCase("Region");
    }

    @Test
    void concurrentRequests_noConnectionLeaks() throws Exception {
        // Given: Set up test data with multiple ticks
        String runId = "test-run-" + UUID.randomUUID();
        SimulationMetadata metadata = createMetadata(runId, new int[]{10, 10}, false);
        
        indexMetadata(runId, metadata);
        
        // Create 10 ticks of data
        List<TickData> batches = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            batches.add(TickData.newBuilder()
                .setTickNumber(i + 1)
                .setSimulationRunId(runId)
                .setCellColumns(CellStateTestHelper.createColumnsFromCells(List.of(
                    CellStateTestHelper.createCellStateBuilder(0, 100 + i, 1, 50 + i, 0).build()
                )))
                .build());
        }
        
        for (TickData batch : batches) {
            writeBatchAndNotify(runId, List.of(batch));
        }
        
        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 1
            flush-timeout-ms = 1000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId));
        
        indexer = createEnvironmentIndexer("test-indexer", config);
        indexer.start();
        
        await().atMost(10, TimeUnit.SECONDS)
            .until(() -> indexer.getMetrics().get("ticks_processed").longValue() >= 10);
        
        ControllerDependencies dependencies = new ControllerDependencies(Map.of(IDatabaseReaderProvider.class, testDatabase));
        
        Config controllerConfig = VisualizerSettings.ENVIRONMENT;
        EnvironmentController controller = new EnvironmentController(dependencies, controllerConfig);
        // Setup HTTP server
        app = startApp(routes -> controller.registerRoutes(routes, "/visualizer/api/environment"));
        int port = app.port();
        
        // Get baseline connection count before HTTP requests
        Map<String, Number> baselineMetrics = testDatabase.getMetrics();
        int baselineActive = baselineMetrics.get("h2_pool_active_connections").intValue();
        
        // When: Make 20 concurrent requests
        List<CompletableFuture<Response>> futures = IntStream.range(1, 21)
            .mapToObj(i -> CompletableFuture.supplyAsync(() -> 
                given()
                    .port(port)
                    .basePath("/visualizer/api/environment")
                    .queryParam("region", "0,10,0,10")
                    .queryParam("runId", runId)
                    .get("/" + Math.min(i, 10))))  // Request ticks 1-10, repeat
            .toList();
        
        List<Response> responses = futures.stream()
            .map(CompletableFuture::join)
            .toList();
        
        // Then: All requests succeeded (200)
        assertTrue(responses.stream().allMatch(r -> r.statusCode() == 200),
            "All concurrent requests should return 200");
        
        // Verify no connection leaks by checking that connections don't increase
        // The try-with-resources in EnvironmentController should close connections properly
        // Use Awaitility to poll metrics until connections stabilize
        Map<String, Number> afterMetrics = await()
            .atMost(2, TimeUnit.SECONDS)
            .pollInterval(50, TimeUnit.MILLISECONDS)
            .until(() -> {
                Map<String, Number> metrics = testDatabase.getMetrics();
                // Metrics should be stable - wait a bit for cleanup
                return metrics;
            }, metrics -> {
                // Verify that connections are properly managed
                int afterTotal = metrics.get("h2_pool_total_connections").intValue();
                // The pool max size is 10, so we should not exceed this
                return afterTotal <= 10;
            });
        
        int afterActive = afterMetrics.get("h2_pool_active_connections").intValue();
        int afterTotal = afterMetrics.get("h2_pool_total_connections").intValue();
        
        // Verify that connections are properly managed
        // The pool max size is 10, so we should not exceed this
        assertTrue(afterTotal <= 10,
            "Total connections should not exceed pool max size (10). Was: " + afterTotal);
        
        // Verify that active connections did not increase (indicating no leaks)
        // We allow a small tolerance (+1) for timing/cleanup delays
        assertTrue(afterActive <= baselineActive + 1,
            "Active connections should not increase after requests. Baseline: " + baselineActive + ", After: " + afterActive);
    }

    private EnvironmentIndexer<?> createEnvironmentIndexer(String name, Config config) {
        return createEnvironmentIndexerWithTopic(name, config, testBatchTopic);
    }

    private EnvironmentIndexer<?> createEnvironmentIndexerWithTopic(String name, Config config, H2TopicResource<BatchInfo> topic) {
        // Wrap database for metadata reading
        ResourceContext dbMetaContext = new ResourceContext(
            name, "metadata", IResourceSchemaAwareMetadataReader.class, "test-db", ConfigFactory.empty());
        IResource wrappedDbMeta = testDatabase.getWrappedResource(dbMetaContext).orElseThrow();

        // Wrap database for environment writing
        ResourceContext dbEnvContext = new ResourceContext(
            name, "database", IResourceSchemaAwareEnvironmentDataWriter.class, "test-db", ConfigFactory.empty());
        IResource wrappedDbEnv = testDatabase.getWrappedResource(dbEnvContext).orElseThrow();

        // Wrap storage for batch reading
        ResourceContext storageContext = new ResourceContext(
            name, "storage", IBatchStorageRead.class, "test-storage", ConfigFactory.empty());
        IResource wrappedStorage = testStorage.getWrappedResource(storageContext).orElseThrow();

        // Wrap topic for batch notifications
        ResourceContext topicContext = new ResourceContext(
            name, "topic", IResourceTopicReader.class, "batch-topic",
            ConfigFactory.parseMap(Map.of("consumer-group", "test-consumer-" + UUID.randomUUID())));
        IResource wrappedTopic = topic.getWrappedResource(topicContext).orElseThrow();

        Map<String, IResource> resources = Map.of(
            "database", wrappedDbEnv,
            "storage", wrappedStorage,
            "topic", wrappedTopic,
            "metadata", wrappedDbMeta
        );

        return new EnvironmentIndexer<>(name, config, TestBindings.of(resources));
    }

    private SimulationMetadata createMetadata(String runId, int[] worldShape, boolean isToroidal) {
        // Build resolvedConfigJson using TestMetadataHelper
        TestMetadataHelper.Builder builder = TestMetadataHelper.builder()
            .toroidal(isToroidal)
            .samplingInterval(10);

        if (worldShape.length == 2) {
            builder.shape(worldShape[0], worldShape[1]);
        } else {
            // For non-2D, use width/height approximation
            builder.width(worldShape[0]).height(worldShape.length > 1 ? worldShape[1] : 1);
        }

        return SimulationMetadata.newBuilder()
            .setSimulationRunId(runId)
            .setResolvedConfigJson(builder.build())
            .setStartTimeMs(Instant.now().toEpochMilli())
            .setInitialSeed(42L)
            .build();
    }

    private void indexMetadata(String runId, SimulationMetadata metadata) throws Exception {
        // Write metadata file to storage (required for run validation in AbstractIndexer)
        ResourceContext storageWriteContext = new ResourceContext("test", "storage-port", IBatchStorageWrite.class, "test-storage", ConfigFactory.empty());
        var storageWriter = (org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite) testStorage.getWrappedResource(storageWriteContext).orElseThrow();
        storageWriter.writeMetadata(metadata);

        // Write metadata to database
        ResourceContext metaWriteContext = new ResourceContext("test", "metadata-port", IResourceSchemaAwareMetadataWriter.class, "test-db", ConfigFactory.empty());
        var metaWriter = testDatabase.getWrappedResource(metaWriteContext).orElseThrow();
        var schemaAwareWriter = (org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataWriter) metaWriter;
        schemaAwareWriter.setSimulationRun(runId);
        schemaAwareWriter.insertMetadata(metadata);
        ((AutoCloseable) schemaAwareWriter).close();
    }

    private void writeBatchAndNotify(String runId, List<TickData> ticks) throws Exception {
        writeBatchAndNotifyWithTopic(runId, ticks, testBatchTopic);
    }

    private void writeBatchAndNotifyWithTopic(String runId, List<TickData> ticks, H2TopicResource<BatchInfo> topic) throws Exception {
        // Convert each tick to its own chunk (each chunk has tickCount=1)
        List<TickDataChunk> chunks = new ArrayList<>();
        for (TickData tick : ticks) {
            TickDataChunk chunk = TickDataChunk.newBuilder()
                .setSimulationRunId(runId)
                .setFirstTick(tick.getTickNumber())
                .setLastTick(tick.getTickNumber())
                .setTickCount(1)  // Each chunk contains exactly 1 tick
                .setSamplingInterval(1)
                .setSnapshot(tick)
                .build();
            chunks.add(chunk);
        }

        writeChunksAndNotify(runId, chunks, topic);
    }

    /**
     * Writes the given chunks as one batch and announces it, the way the simulation hands a batch
     * over to the indexer.
     */
    private void writeChunksAndNotify(String runId, List<TickDataChunk> chunks,
                                      H2TopicResource<BatchInfo> topic) throws Exception {
        long firstTick = chunks.get(0).getFirstTick();
        long lastTick = chunks.get(chunks.size() - 1).getLastTick();

        // Write chunk batch to storage
        ResourceContext storageWriteContext = new ResourceContext("test", "storage-port", IBatchStorageWrite.class, "test-storage", ConfigFactory.empty());
        var storageWriter = testStorage.getWrappedResource(storageWriteContext).orElseThrow();
        var batchWriter = (org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite) storageWriter;

        StoragePath batchPath = batchWriter.writeChunkBatchStreaming(chunks.iterator()).path();

        // Send batch notification to topic (CRITICAL: Set simulation run BEFORE sending!)
        ResourceContext topicWriteContext = new ResourceContext("test", "topic-port", ITopicWriter.class, "batch-topic", ConfigFactory.empty());
        var topicWriterResource = topic.getWrappedResource(topicWriteContext).orElseThrow();
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> topicWriter = (ITopicWriter<BatchInfo>) topicWriterResource;
        
        // CRITICAL: setSimulationRun() creates schema and tables in H2TopicResource!
        topicWriter.setSimulationRun(runId);

        BatchInfo batchInfo = BatchInfo.newBuilder()
            .setSimulationRunId(runId)
            .setStoragePath(batchPath.asString())
            .setTickStart(firstTick)
            .setTickEnd(lastTick)
            .setWrittenAtMs(Instant.now().toEpochMilli())
            .build();
        topicWriter.send(batchInfo);
        topicWriter.close();
    }

    @Test
    void getTicks_returnsTickRange() throws Exception {
        // Given: Test run recording every tenth tick from 10 to 30 in one chunk
        String runId = "test-run-" + UUID.randomUUID();
        SimulationMetadata metadata = createMetadata(runId, new int[]{10, 10}, false);

        indexMetadata(runId, metadata);

        TickDataChunk chunk = TickDataChunk.newBuilder()
            .setSimulationRunId(runId)
            .setFirstTick(10L)
            .setLastTick(30L)
            .setTickCount(3)
            .setSamplingInterval(10)
            .setSnapshot(TickData.newBuilder()
                .setTickNumber(10L)
                .setSimulationRunId(runId)
                .setCellColumns(CellStateTestHelper.createColumnsFromCells(List.of(
                    CellStateTestHelper.createCellStateBuilder(0, 100, 1, 50, 0).build()
                )))
                .build())
            .addDeltas(TickDelta.newBuilder().setTickNumber(20L).build())
            .addDeltas(TickDelta.newBuilder().setTickNumber(30L).build())
            .build();

        writeChunksAndNotify(runId, List.of(chunk), testBatchTopic);

        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 1
            flush-timeout-ms = 1000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId));

        indexer = createEnvironmentIndexer("test-indexer", config);
        indexer.start();

        await().atMost(10, TimeUnit.SECONDS)
            .until(() -> indexer.getMetrics().get("ticks_processed").longValue() >= 3);

        ControllerDependencies dependencies = new ControllerDependencies(Map.of(IDatabaseReaderProvider.class, testDatabase));

        Config controllerConfig = VisualizerSettings.ENVIRONMENT;
        EnvironmentController controller = new EnvironmentController(dependencies, controllerConfig);
        // Setup HTTP server
        app = startApp(routes -> controller.registerRoutes(routes, "/visualizer/api/environment"));
        int port = app.port();

        // When: Request tick range
        io.restassured.response.Response resp = given()
            .port(port)
            .basePath("/visualizer/api/environment")
            .queryParam("runId", runId)
            .get("/ticks");

        // Then: Verify the bounds and the one range they are made of
        resp.then()
            .statusCode(200)
            .body("minTick", equalTo(10))
            .body("maxTick", equalTo(30))
            .body("ranges.size()", equalTo(1))
            .body("ranges[0].first", equalTo(10))
            .body("ranges[0].last", equalTo(30))
            .body("ranges[0].step", equalTo(10));
    }

    @Test
    void getTicks_returns404WhenNoTicks() throws Exception {
        // Given: Test run with metadata but no ticks
        String runId = "test-run-" + UUID.randomUUID();
        SimulationMetadata metadata = createMetadata(runId, new int[]{10, 10}, false);

        indexMetadata(runId, metadata);

        ControllerDependencies dependencies = new ControllerDependencies(Map.of(IDatabaseReaderProvider.class, testDatabase));

        Config controllerConfig = VisualizerSettings.ENVIRONMENT;
        EnvironmentController controller = new EnvironmentController(dependencies, controllerConfig);
        // Setup HTTP server
        app = startApp(routes -> controller.registerRoutes(routes, "/visualizer/api/environment"));
        int port = app.port();

        // When: Request tick range (no ticks indexed)
        io.restassured.response.Response resp = given()
            .port(port)
            .basePath("/visualizer/api/environment")
            .queryParam("runId", runId)
            .get("/ticks");

        // Then: Should return 404
        resp.then()
            .statusCode(404);
    }

    @Test
    void organismBody_returnsOnlyOwnedCellsInRelativeCoordinates() throws Exception {
        // A toroidal 10x10 world; organism 7 started at (1,1) and owns four cells, one of them
        // across the wrap. Organism 8 sits in the middle and must not appear.
        String runId = "test-run-" + UUID.randomUUID();
        indexMetadata(runId, createMetadata(runId, new int[]{10, 10}, true));

        writeBatchAndNotify(runId, List.of(
            TickData.newBuilder()
                .setTickNumber(1L)
                .setSimulationRunId(runId)
                .setCellColumns(CellStateTestHelper.createColumnsFromCells(List.of(
                    CellStateTestHelper.createCellStateBuilder(0, 7, 1, 50, 0).build(),    // (0,0)
                    CellStateTestHelper.createCellStateBuilder(11, 7, 1, 60, 0).build(),   // (1,1)
                    CellStateTestHelper.createCellStateBuilder(12, 7, 2, 70, 3).build(),   // (1,2)
                    CellStateTestHelper.createCellStateBuilder(55, 8, 1, 80, 0).build(),   // (5,5)
                    CellStateTestHelper.createCellStateBuilder(99, 7, 1, 90, 0).build()    // (9,9)
                )))
                .build()));

        writeOrganism(runId, 1L, organismAt(7, 1, 1));
        startIndexer(runId);

        int port = startControllerServer();

        Response resp = given()
            .port(port)
            .basePath("/visualizer/api/environment")
            .queryParam("runId", runId)
            .get("/1/organism/7");

        resp.then().statusCode(200).contentType(containsString("application/json"));

        assertThat(resp.jsonPath().getInt("organismId")).isEqualTo(7);
        assertThat(resp.jsonPath().getList("initialPosition", Integer.class)).containsExactly(1, 1);
        assertThat(resp.jsonPath().getList("worldShape", Integer.class)).containsExactly(10, 10);
        assertThat(resp.jsonPath().getBoolean("isToroidal")).isTrue();

        // Four owned cells, the neighbour's cell is gone
        assertThat(resp.jsonPath().getInt("cellCount")).isEqualTo(4);
        assertThat(resp.jsonPath().getList("cells")).hasSize(4);

        // (0,0) is one cell before the origin in both dimensions, (9,9) two - across the wrap,
        // which without toroidal normalization would read as +8
        assertThat(resp.jsonPath().getList("cells.relative"))
            .containsExactly(List.of(-1, -1), List.of(0, 0), List.of(0, 1), List.of(-2, -2));

        assertThat(resp.jsonPath().getList("cells.moleculeValue", Integer.class))
            .containsExactly(50, 60, 70, 90);
        assertThat(resp.jsonPath().getList("cells.marker", Integer.class))
            .containsExactly(0, 0, 3, 0);
    }

    @Test
    void organismBody_unknownOrganismIsNotFound() throws Exception {
        String runId = "test-run-" + UUID.randomUUID();
        indexMetadata(runId, createMetadata(runId, new int[]{10, 10}, false));

        writeBatchAndNotify(runId, List.of(
            TickData.newBuilder()
                .setTickNumber(1L)
                .setSimulationRunId(runId)
                .setCellColumns(CellStateTestHelper.createColumnsFromCells(List.of(
                    CellStateTestHelper.createCellStateBuilder(0, 7, 1, 50, 0).build()
                )))
                .build()));

        writeOrganism(runId, 1L, organismAt(7, 0, 0));
        startIndexer(runId);

        int port = startControllerServer();

        given()
            .port(port)
            .basePath("/visualizer/api/environment")
            .queryParam("runId", runId)
            .get("/1/organism/99")
            .then().statusCode(404);
    }

    @Test
    void organismBody_organismThatWasNotAliveAtTheTickIsNotFound() throws Exception {
        String runId = "test-run-" + UUID.randomUUID();
        indexMetadata(runId, createMetadata(runId, new int[]{10, 10}, false));

        writeBatchAndNotify(runId, List.of(
            TickData.newBuilder()
                .setTickNumber(1L)
                .setSimulationRunId(runId)
                .setCellColumns(CellStateTestHelper.createColumnsFromCells(List.of(
                    CellStateTestHelper.createCellStateBuilder(0, 7, 1, 50, 0).build()
                )))
                .build()));

        // The organism is only born after the tick the body is asked for
        writeOrganism(runId, 1L, organismAt(7, 0, 0).toBuilder().setBirthTick(5L).build());
        // The other one died at that very tick, which it no longer counts as alive at
        writeOrganism(runId, 1L, organismAt(8, 1, 0).toBuilder().setDeathTick(1L).build());
        startIndexer(runId);

        int port = startControllerServer();

        given()
            .port(port)
            .basePath("/visualizer/api/environment")
            .queryParam("runId", runId)
            .get("/1/organism/7")
            .then().statusCode(404);

        given()
            .port(port)
            .basePath("/visualizer/api/environment")
            .queryParam("runId", runId)
            .get("/1/organism/8")
            .then().statusCode(404);
    }

    /** Starts the environment indexer for a run and waits until the single tick is indexed. */
    private void startIndexer(String runId) throws Exception {
        indexer = createEnvironmentIndexer("test-indexer", ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 1
            flush-timeout-ms = 1000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId)));
        indexer.start();

        await().atMost(10, TimeUnit.SECONDS)
            .until(() -> indexer.getMetrics().get("ticks_processed").longValue() >= 1);
    }

    /** Starts an HTTP server carrying the environment controller and returns its port. */
    private int startControllerServer() {

        ControllerDependencies dependencies = new ControllerDependencies(Map.of(IDatabaseReaderProvider.class, testDatabase));

        EnvironmentController controller = new EnvironmentController(dependencies, VisualizerSettings.ENVIRONMENT);
        app = startApp(routes -> controller.registerRoutes(routes, "/visualizer/api/environment"));

        return app.port();
    }

    /** Writes one organism into the run's H2 schema, the source of the body endpoint's anchor. */
    private void writeOrganism(String runId, long tick, OrganismState organism) throws Exception {
        ResourceContext context = new ResourceContext(
            "test", "organism-port", IResourceSchemaAwareOrganismDataWriter.class, "test-db", ConfigFactory.empty());
        var writer = (IResourceSchemaAwareOrganismDataWriter) testDatabase.getWrappedResource(context).orElseThrow();
        writer.setSimulationRun(runId);
        writer.createOrganismTables();
        writer.writeOrganismTick(TickData.newBuilder()
            .setTickNumber(tick)
            .setSimulationRunId(runId)
            .addOrganisms(organism)
            .build(), Map.of());
        writer.commitOrganismWrites();
        ((AutoCloseable) writer).close();
    }

    private OrganismState organismAt(int id, int x, int y) {
        return OrganismState.newBuilder()
            .setOrganismId(id)
            .setBirthTick(0)
            .setProgramId("prog-" + id)
            .setInitialPosition(Vector.newBuilder().addComponents(x).addComponents(y).build())
            .setEnergy(42)
            .setIp(Vector.newBuilder().addComponents(x).addComponents(y).build())
            .setDv(Vector.newBuilder().addComponents(0).addComponents(1).build())
            .build();
    }
}
