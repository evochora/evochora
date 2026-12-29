package org.evochora.datapipeline.services.indexers;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.contracts.MetadataInfo;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataWriter;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.datapipeline.resources.database.H2Database;
import org.evochora.datapipeline.resources.database.H2DatabaseConfigs;
import org.evochora.datapipeline.resources.storage.FileSystemStorageConfigs;
import org.evochora.datapipeline.resources.storage.FileSystemStorageResource;
import org.evochora.datapipeline.resources.topics.H2TopicConfigs;
import org.evochora.datapipeline.resources.topics.H2TopicResource;
import org.evochora.datapipeline.utils.RunIds;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

@Tag("integration")
@ExtendWith(LogWatchExtension.class)
@AllowLog(level = LogLevel.WARN, loggerPattern = ".*MetadataIndexer.*", messagePattern = "Run .* was written by .* and is read by .*")
class MetadataIndexerIntegrationTest {

    /** The settings the indexer requires. */
    private static final Config SETTINGS = ConfigFactory.parseString("""
        topic-poll-timeout-ms = 30000
        poll-interval-ms = 1000
        max-poll-duration-ms = 300000
        shutdown-timeout = 5
        """);

    private H2Database testDatabase;
    private FileSystemStorageResource testStorage;
    private H2TopicResource<MetadataInfo> testTopic;
    private String dbUrl;
    private String dbUsername;
    private String dbPassword;

    @TempDir
    Path tempStorageDir;

    @BeforeEach
    void setUp() {
        Config storageConfig = FileSystemStorageConfigs.settings(tempStorageDir.toAbsolutePath());
        testStorage = new FileSystemStorageResource("test-storage", storageConfig);

        dbUrl = "jdbc:h2:mem:test-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL";
        dbUsername = "test-user";
        dbPassword = "test-password";
        Config dbConfig = ConfigFactory.parseString(
            "jdbc-url = \"" + dbUrl + "\"\n" +
            "username = \"" + dbUsername + "\"\n" +
            "password = \"" + dbPassword + "\""
        ).withFallback(H2DatabaseConfigs.settingsWithoutChunks());
        testDatabase = new H2Database("test-db", dbConfig);
        
        // Create H2 topic for metadata notifications
        String topicJdbcUrl = "jdbc:h2:mem:test-metadata-topic-" + UUID.randomUUID();
        Config topicConfig = ConfigFactory.parseString(
            "jdbc-url = \"" + topicJdbcUrl + "\"\n" +
            "poll-interval-ms = 10"
        ).withFallback(H2TopicConfigs.settings());
        testTopic = new H2TopicResource<>("metadata-topic", topicConfig);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (testTopic != null) {
            testTopic.close();
        }
        if (testDatabase != null) {
            // Verify no connection leaks before shutting down
            Map<String, Number> metrics = testDatabase.getMetrics();
            Number activeConnections = metrics.get("h2_pool_active_connections");
            assertEquals(0, activeConnections != null ? activeConnections.intValue() : 0,
                    "Connection leak detected! Active connections should be 0 after test completion");
            
            testDatabase.close();
        }
    }

    @Test
    void testMetadataIndexing_PostMortemMode() throws Exception {
        String runId = "20250101120000-" + UUID.randomUUID();
        SimulationMetadata metadata = createTestMetadata(runId);
        
        // Write metadata to storage (simulates MetadataPersistenceService)
        String storageKey = testStorage.writeMetadata(metadata).asString();
        
        // Send notification to topic (simulates MetadataPersistenceService)
        ResourceContext topicWriterContext = new ResourceContext("test-persistence", "topic", ITopicWriter.class, "metadata-topic", ConfigFactory.empty());
        @SuppressWarnings("unchecked")
        ITopicWriter<MetadataInfo> topicWriter = (ITopicWriter<MetadataInfo>) testTopic.getWrappedResource(topicWriterContext).orElseThrow();
        topicWriter.setSimulationRun(runId);
        
        MetadataInfo notification = MetadataInfo.newBuilder()
            .setSimulationRunId(runId)
            .setStoragePath(storageKey)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        topicWriter.send(notification);

        // Manually wrap resources for indexer
        ResourceContext dbContext = new ResourceContext("test-indexer", "database", IResourceSchemaAwareMetadataWriter.class, "test-db", ConfigFactory.empty());
        IResource wrappedDatabase = testDatabase.getWrappedResource(dbContext).orElseThrow();
        
        ResourceContext topicReaderContext = new ResourceContext("test-indexer", "topic", IResourceTopicReader.class, "metadata-topic", ConfigFactory.parseMap(Map.of("consumer-group", "metadata")));
        IResource wrappedTopic = testTopic.getWrappedResource(topicReaderContext).orElseThrow();

        Config indexerConfig = ConfigFactory.parseString("run-id = \"" + runId + "\"").withFallback(SETTINGS);
        Map<String, IResource> resources = Map.of(
            "storage", testStorage, 
            "database", wrappedDatabase,
            "topic", wrappedTopic
        );
        MetadataIndexer<?> indexer = new MetadataIndexer<>("test-indexer", indexerConfig, TestBindings.of(resources));

        indexer.start();

        await().atMost(10, TimeUnit.SECONDS).until(() -> indexer.getCurrentState() == IService.State.STOPPED);
        assertEquals(IService.State.STOPPED, indexer.getCurrentState(), "Indexer should be in STOPPED state.");

        assertSchemaExists(toSchemaName(runId));
        assertMetadataInDatabase(toSchemaName(runId), metadata);
    }

    @Test
    void testMetadataIndexing_ParallelMode() throws Exception {
        // Manually wrap resources for indexer
        ResourceContext dbContext = new ResourceContext("test-indexer", "database", IResourceSchemaAwareMetadataWriter.class, "test-db", ConfigFactory.empty());
        IResource wrappedDatabase = testDatabase.getWrappedResource(dbContext).orElseThrow();
        
        ResourceContext topicReaderContext = new ResourceContext("test-indexer", "topic", IResourceTopicReader.class, "metadata-topic", ConfigFactory.parseMap(Map.of("consumer-group", "metadata")));
        IResource wrappedTopic = testTopic.getWrappedResource(topicReaderContext).orElseThrow();

        Config indexerConfig = ConfigFactory.parseString("poll-interval-ms = 50").withFallback(SETTINGS);
        Map<String, IResource> resources = Map.of(
            "storage", testStorage, 
            "database", wrappedDatabase,
            "topic", wrappedTopic
        );
        MetadataIndexer<?> indexer = new MetadataIndexer<>("test-indexer", indexerConfig, TestBindings.of(resources));
        indexer.start();

        // Wait for indexer to be running before creating the run
        await().atMost(2, TimeUnit.SECONDS)
                .until(() -> indexer.getCurrentState() == IService.State.RUNNING);

        // Generate a runId with a timestamp slightly in the future to guarantee it's discovered
        Instant runInstant = java.time.Instant.now().plusSeconds(1);
        String runId = RunIds.of(runInstant, UUID.randomUUID().toString());
        SimulationMetadata metadata = createTestMetadata(runId);

        // Write metadata to storage (simulates MetadataPersistenceService)
        String storageKey = testStorage.writeMetadata(metadata).asString();
        
        // Send notification to topic (simulates MetadataPersistenceService)
        ResourceContext topicWriterContext = new ResourceContext("test-persistence", "topic", ITopicWriter.class, "metadata-topic", ConfigFactory.empty());
        @SuppressWarnings("unchecked")
        ITopicWriter<MetadataInfo> topicWriter = (ITopicWriter<MetadataInfo>) testTopic.getWrappedResource(topicWriterContext).orElseThrow();
        topicWriter.setSimulationRun(runId);
        
        MetadataInfo notification = MetadataInfo.newBuilder()
            .setSimulationRunId(runId)
            .setStoragePath(storageKey)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        topicWriter.send(notification);

        await().atMost(10, TimeUnit.SECONDS).until(() -> indexer.getCurrentState() == IService.State.STOPPED);
        assertEquals(IService.State.STOPPED, indexer.getCurrentState(), "Indexer should be in STOPPED state.");

        assertSchemaExists(toSchemaName(runId));
        assertMetadataInDatabase(toSchemaName(runId), metadata);
    }

    private SimulationMetadata createTestMetadata(String runId) {
        return SimulationMetadata.newBuilder()
                .setSimulationRunId(runId)
                .setStartTimeMs(System.currentTimeMillis())
                .setInitialSeed(12345L)
                .setResolvedConfigJson(TestMetadataHelper.createResolvedConfigJson(100, 100))
                .build();
    }

    private String toSchemaName(String runId) {
        return "sim_" + runId.replace("-", "_");
    }

    private void assertSchemaExists(String schemaName) throws Exception {
        try (Connection conn = DriverManager.getConnection(dbUrl, dbUsername, dbPassword);
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT SCHEMA_NAME FROM INFORMATION_SCHEMA.SCHEMATA WHERE SCHEMA_NAME = '" + schemaName.toUpperCase(Locale.ROOT) + "'")) {
            assertTrue(rs.next(), "Schema '" + schemaName + "' should exist.");
        }
    }

    private void assertMetadataInDatabase(String schemaName, SimulationMetadata expectedMetadata) throws Exception {
        try (Connection conn = DriverManager.getConnection(dbUrl, dbUsername, dbPassword)) {
            conn.setSchema(schemaName.toUpperCase(Locale.ROOT));
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT \"key\", \"value\" FROM metadata WHERE \"key\" = 'simulation_info'")) {

                assertTrue(rs.next(), "Metadata with key 'simulation_info' should exist.");
                String jsonValue = rs.getString("value");
                assertNotNull(jsonValue);
                assertTrue(jsonValue.contains(expectedMetadata.getSimulationRunId()));
                assertFalse(rs.next(), "Should only be one row for 'simulation_info'.");
            }
        }
    }
}
