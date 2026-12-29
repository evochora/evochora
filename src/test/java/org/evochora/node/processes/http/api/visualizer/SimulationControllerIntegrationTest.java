package org.evochora.node.processes.http.api.visualizer;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.CellStateTestHelper;
import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.database.IDatabaseReaderProvider;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareEnvironmentDataWriter;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataReader;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataWriter;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.resources.database.H2Database;
import org.evochora.datapipeline.resources.database.H2DatabaseConfigs;
import org.evochora.datapipeline.resources.storage.FileSystemStorageConfigs;
import org.evochora.datapipeline.resources.storage.FileSystemStorageResource;
import org.evochora.datapipeline.resources.topics.H2TopicConfigs;
import org.evochora.datapipeline.resources.topics.H2TopicResource;
import org.evochora.datapipeline.services.indexers.EnvironmentIndexer;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.node.spi.ControllerDependencies;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import io.javalin.Javalin;
import org.evochora.node.processes.http.JavalinFactory;

/**
 * Integration test for SimulationController.
 * <p>
 * Tests end-to-end flow:
 * <ul>
 *   <li>Write test data to storage</li>
 *   <li>EnvironmentIndexer indexes data into H2 database</li>
 *   <li>SimulationController reads metadata and tick range via HTTP API</li>
 * </ul>
 * <p>
 * Uses real H2Database, real FileSystemStorageResource, real H2TopicResource, and real SimulationController.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
@AllowLog(level = LogLevel.WARN, loggerPattern = ".*EnvironmentIndexer.*", messagePattern = "Run .* was written by .* and is read by .*")
class SimulationControllerIntegrationTest {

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
        dbUrl = "jdbc:h2:mem:test-sim-controller-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL";
        Config dbConfig = ConfigFactory.parseString(
            "jdbc-url = \"" + dbUrl + "\"\n" +
            "username = \"sa\"\n" +
            "password = \"\"\n" +
            "max-pool-size = 10\n" +
            "environment-strategy.settings.compression { enabled = true, codec = \"zstd\", level = 3 }\n"
        ).withFallback(H2DatabaseConfigs.settings(tempStorageDir.toAbsolutePath().resolve("env-chunks")));
        testDatabase = new H2Database("test-db", dbConfig);

        // Setup H2 topic for batch processing
        String topicJdbcUrl = "jdbc:h2:mem:test-batch-topic-" + UUID.randomUUID();
        Config topicConfig = ConfigFactory.parseString(
            "jdbc-url = \"" + topicJdbcUrl + "\"\n" +
            "poll-interval-ms = 10"
        ).withFallback(H2TopicConfigs.settings());
        testBatchTopic = new H2TopicResource<>("batch-topic", topicConfig);
    }

    @AfterEach
    void tearDown() throws Exception {
        // Stop HTTP server
        if (app != null) {
            app.stop();
        }

        // Stop indexer if still running
        if (indexer != null && indexer.getCurrentState() != org.evochora.datapipeline.api.services.IService.State.STOPPED && 
            indexer.getCurrentState() != org.evochora.datapipeline.api.services.IService.State.ERROR) {
            indexer.stop();
            await().atMost(5, TimeUnit.SECONDS)
                .until(() -> indexer.getCurrentState() == org.evochora.datapipeline.api.services.IService.State.STOPPED || 
                             indexer.getCurrentState() == org.evochora.datapipeline.api.services.IService.State.ERROR);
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
    void getMetadata_returnsSimulationMetadata() throws Exception {
        // Given: Test run with metadata
        String runId = "test-run-" + UUID.randomUUID();
        // The configuration may write the topology in any case; the response names it canonically
        SimulationMetadata bound = createMetadata(runId, new int[]{10, 10}, false, 5);
        SimulationMetadata metadata = bound.toBuilder()
            .setResolvedConfigJson(bound.getResolvedConfigJson().replace("\"BOUND\"", "\"bound\""))
            .build();

        // Index metadata first
        indexMetadata(runId, metadata);

        // Setup test data: Write some ticks
        List<TickData> batch1 = List.of(
            TickData.newBuilder()
                .setTickNumber(5L)
                .setSimulationRunId(runId)
                .setCellColumns(CellStateTestHelper.createColumnsFromCells(List.of(
                    CellStateTestHelper.createCellStateBuilder(0, 100, 1, 50, 0).build()
                )))
                .build()
        );

        writeBatchAndNotify(runId, batch1);

        // Start indexer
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
              metadata {
                enabled = true
                max-age = 31536000
                use-etag = true
              }
            }
            """).withFallback(VisualizerSettings.SIMULATION);
        SimulationController controller = new SimulationController(dependencies, controllerConfig);
        // Setup HTTP server
        app = JavalinFactory.create(javalin -> controller.registerRoutes(javalin.routes, "/visualizer/api/simulation")).start(0);
        int port = app.port();

        // When: Request metadata
        io.restassured.response.Response resp = given()
            .port(port)
            .basePath("/visualizer/api/simulation")
            .queryParam("runId", runId)
            .get("/metadata");

        // Then: Verify metadata response
        resp.then()
            .statusCode(200)
            .body("simulationRunId", equalTo(runId))
            .body("environment.shape", hasSize(2))
            .body("environment.shape[0]", equalTo(10))  // int32 from Protobuf
            .body("environment.shape[1]", equalTo(10))  // int32 from Protobuf
            .body("environment.topology", equalTo("BOUND"))
            .body("samplingInterval", equalTo(5))
            .header("Cache-Control", equalTo("public, max-age=31536000, must-revalidate"))
            .header("ETag", notNullValue());

        // ETag should contain runId (not _metadata suffix, as per new implementation)
        assertThat(resp.header("ETag")).contains(runId);
    }

    @Test
    void getMetadata_runIdFallback_usesLatest() throws Exception {
        // Given: Two runs (older and newer)
        String baseUuid = UUID.randomUUID().toString();
        String oldRunId = "A-older-" + baseUuid;
        String newRunId = "B-newer-" + baseUuid;

        // Setup older run
        SimulationMetadata oldMetadata = createMetadata(oldRunId, new int[]{10, 10}, false, 5);
        indexMetadata(oldRunId, oldMetadata);

        // Setup newer run
        SimulationMetadata newMetadata = createMetadata(newRunId, new int[]{20, 20}, false, 10);
        indexMetadata(newRunId, newMetadata);

        ControllerDependencies dependencies = new ControllerDependencies(Map.of(IDatabaseReaderProvider.class, testDatabase));

        Config controllerConfig = VisualizerSettings.SIMULATION;
        SimulationController controller = new SimulationController(dependencies, controllerConfig);
        // Setup HTTP server
        app = JavalinFactory.create(javalin -> controller.registerRoutes(javalin.routes, "/visualizer/api/simulation")).start(0);
        int port = app.port();

        // When: Request metadata WITHOUT runId parameter (should fallback to latest)
        io.restassured.response.Response resp = given()
            .port(port)
            .basePath("/visualizer/api/simulation")
            // Note: NO runId parameter!
            .get("/metadata");

        // Then: Should return metadata from the NEWER run (latest)
        resp.then()
            .statusCode(200)
            .body("simulationRunId", equalTo(newRunId))
            .body("environment.shape[0]", equalTo(20))  // int32 from Protobuf, newer run has 20x20
            .body("samplingInterval", equalTo(10));  // Newer run has samplingInterval=10
    }

    @Test
    void getMetadata_returns404OnNoRuns() {
        // Given: Empty database (no runs)
        ControllerDependencies dependencies = new ControllerDependencies(Map.of(IDatabaseReaderProvider.class, testDatabase));

        Config controllerConfig = VisualizerSettings.SIMULATION;
        SimulationController controller = new SimulationController(dependencies, controllerConfig);
        // Setup HTTP server
        app = JavalinFactory.create(javalin -> controller.registerRoutes(javalin.routes, "/visualizer/api/simulation")).start(0);
        int port = app.port();

        // When: Request metadata without runId parameter
        io.restassured.response.Response resp = given()
            .port(port)
            .basePath("/visualizer/api/simulation")
            // Note: NO runId parameter - should try to find latest run
            .get("/metadata");

        // Then: Should return 404
        resp.then()
            .statusCode(404);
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

    private SimulationMetadata createMetadata(String runId, int[] worldShape, boolean isToroidal, int samplingInterval) {
        // Build resolvedConfigJson using TestMetadataHelper
        TestMetadataHelper.Builder builder = TestMetadataHelper.builder()
            .toroidal(isToroidal)
            .samplingInterval(samplingInterval);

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
        var batchWriter = (org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite) testStorage.getWrappedResource(storageWriteContext).orElseThrow();
        batchWriter.writeMetadata(metadata);

        // Write metadata to database
        ResourceContext metaWriteContext = new ResourceContext("test", "metadata-port", IResourceSchemaAwareMetadataWriter.class, "test-db", ConfigFactory.empty());
        var metaWriter = testDatabase.getWrappedResource(metaWriteContext).orElseThrow();
        var schemaAwareWriter = (org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataWriter) metaWriter;
        schemaAwareWriter.setSimulationRun(runId);
        schemaAwareWriter.insertMetadata(metadata);
        ((AutoCloseable) schemaAwareWriter).close();
    }

    private void writeBatchAndNotify(String runId, List<TickData> ticks) throws Exception {
        // Convert each tick to its own chunk (each chunk has tickCount=1)
        long firstTick = ticks.get(0).getTickNumber();
        long lastTick = ticks.get(ticks.size() - 1).getTickNumber();
        
        java.util.List<TickDataChunk> chunks = new java.util.ArrayList<>();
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
        
        // Write chunk batch to storage
        ResourceContext storageWriteContext = new ResourceContext("test", "storage-port", IBatchStorageWrite.class, "test-storage", ConfigFactory.empty());
        var storageWriter = testStorage.getWrappedResource(storageWriteContext).orElseThrow();
        var batchWriter = (org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite) storageWriter;

        StoragePath batchPath = batchWriter.writeChunkBatchStreaming(chunks.iterator()).path();

        // Send batch notification to topic
        ResourceContext topicWriteContext = new ResourceContext("test", "topic-port", ITopicWriter.class, "batch-topic", ConfigFactory.empty());
        IResource topicResource = testBatchTopic.getWrappedResource(topicWriteContext).orElseThrow();
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> topicWriter = (ITopicWriter<BatchInfo>) topicResource;
        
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
}

