package org.evochora.datapipeline.services.indexers;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.evochora.BuildInfo;
import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.api.contracts.MetadataInfo;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.OperationalError;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataWriter;
import org.evochora.datapipeline.api.resources.storage.IResourceBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.resources.topics.TopicMessage;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

@Tag("unit")
@ExtendWith(MockitoExtension.class)
@ExtendWith(LogWatchExtension.class)
class MetadataIndexerTest {

    /** The settings the indexer requires. */
    private static final Config SETTINGS = ConfigFactory.parseString("""
        topic-poll-timeout-ms = 30000
        poll-interval-ms = 1000
        max-poll-duration-ms = 300000
        shutdown-timeout = 5
        """);

    private IResourceBatchStorageRead mockStorage;
    private IResourceSchemaAwareMetadataWriter mockDatabase;
    private IResourceTopicReader<MetadataInfo, Object> mockTopic;

    @Mock
    private TopicMessage<MetadataInfo, Object> mockMessage;

    private Map<String, IResource> resources;
    private final String testRunId = "test-run-123";

    @BeforeEach
    void setUp() throws Exception {
        // Create mocks that implement both capability interfaces AND IResource
        // This simulates production where wrappers implement IResource via AbstractResource
        mockStorage = mock(IResourceBatchStorageRead.class);
        mockDatabase = mock(IResourceSchemaAwareMetadataWriter.class);
        @SuppressWarnings("unchecked")
        IResourceTopicReader<MetadataInfo, Object> topicMock = mock(IResourceTopicReader.class);
        mockTopic = topicMock;

        // All tests use configured runIds — stub storage validation to pass
        lenient().when(mockStorage.findMetadataPath(any(String.class)))
            .thenReturn(Optional.of(StoragePath.of("runs/dummy/metadata.pb")));

        resources = Map.of(
            "storage", (IResource) mockStorage,
            "database", (IResource) mockDatabase,
            "topic", (IResource) mockTopic
        );
    }

    @Test
    void successfulPath_processesMessageAndStops() throws Exception {
        // Arrange
        Config config = ConfigFactory.parseString("run-id = \"" + testRunId + "\"").withFallback(SETTINGS);
        MetadataIndexer<?> indexer = new MetadataIndexer<>("test-indexer", config, TestBindings.of(resources));
        
        // Mock topic message with MetadataInfo
        MetadataInfo info = MetadataInfo.newBuilder()
            .setSimulationRunId(testRunId)
            .setStoragePath("runs/" + testRunId + "/metadata.pb")
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        when(mockMessage.payload()).thenReturn(info);
        when(mockTopic.poll(anyLong(), any(TimeUnit.class))).thenReturn(mockMessage);
        
        // Mock storage to return metadata
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
            .setSimulationRunId(testRunId).setBuildRevision(BuildInfo.revision()).build();
        when(mockStorage.readMessage(any(StoragePath.class), any())).thenReturn(metadata);

        // Act
        indexer.start();

        // Assert
        await().atMost(5, TimeUnit.SECONDS).until(() -> indexer.getCurrentState() == IService.State.STOPPED);

        // Verify topic operations
        verify(mockTopic).setSimulationRun(testRunId);
        verify(mockTopic).poll(eq(30000L), eq(TimeUnit.MILLISECONDS));
        verify(mockTopic).ack(mockMessage);
        
        // Verify database operations
        verify(mockDatabase).setSimulationRun(testRunId);
        verify(mockDatabase).insertMetadata(metadata);
        
        // Verify metrics
        assertEquals(1L, indexer.getMetrics().get("metadata_indexed"));
        assertEquals(0L, indexer.getMetrics().get("metadata_failed"));
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "MetadataIndexer stopped with ERROR")
    void databaseFailure_entersErrorState() throws Exception {
        // Arrange
        Config config = ConfigFactory.parseString("run-id = \"" + testRunId + "\"").withFallback(SETTINGS);
        MetadataIndexer<?> indexer = new MetadataIndexer<>("test-indexer", config, TestBindings.of(resources));
        
        // Mock topic message with MetadataInfo
        MetadataInfo info = MetadataInfo.newBuilder()
            .setSimulationRunId(testRunId)
            .setStoragePath("runs/" + testRunId + "/metadata.pb")
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        when(mockMessage.payload()).thenReturn(info);
        when(mockTopic.poll(anyLong(), any(TimeUnit.class))).thenReturn(mockMessage);
        
        // Mock storage to return metadata
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
            .setSimulationRunId(testRunId).setBuildRevision(BuildInfo.revision()).build();
        when(mockStorage.readMessage(any(StoragePath.class), any())).thenReturn(metadata);
        
        // Mock database to throw error on insert
        doThrow(new RuntimeException("DB error")).when(mockDatabase).insertMetadata(any(SimulationMetadata.class));

        // Act
        indexer.start();

        // Assert
        await().atMost(5, TimeUnit.SECONDS).until(() -> indexer.getCurrentState() == IService.State.ERROR);

        // Verify topic operations (ack should not be called on failure)
        verify(mockTopic).setSimulationRun(testRunId);
        verify(mockTopic).poll(eq(30000L), eq(TimeUnit.MILLISECONDS));
        verify(mockTopic, never()).ack(any());
        
        // Verify database operations
        verify(mockDatabase).setSimulationRun(testRunId);
        verify(mockDatabase).insertMetadata(metadata);
        
        // Verify metrics
        assertEquals(0L, indexer.getMetrics().get("metadata_indexed"));
        assertEquals(1L, indexer.getMetrics().get("metadata_failed"));
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Metadata notification did not arrive within \\d+ms for run: test-run-123")
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Indexing timeout for run: test-run-123")
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "MetadataIndexer stopped with ERROR")
    void topicPollTimeout_entersErrorState() throws Exception {
        // Arrange
        Config config = ConfigFactory.parseString("run-id = \"" + testRunId + "\", topic-poll-timeout-ms = 100").withFallback(SETTINGS);
        MetadataIndexer<?> indexer = new MetadataIndexer<>("test-indexer", config, TestBindings.of(resources));
        
        // Mock topic.poll() to return null (timeout)
        when(mockTopic.poll(anyLong(), any(TimeUnit.class))).thenReturn(null);

        // Act
        indexer.start();

        // Assert - wait only slightly longer than the configured timeout
        await().atMost(500, TimeUnit.MILLISECONDS).until(() -> indexer.getCurrentState() == IService.State.ERROR);

        // Verify topic was polled with correct timeout
        verify(mockTopic).poll(eq(100L), eq(TimeUnit.MILLISECONDS));
        
        // Verify no storage or database operations (failed before receiving message)
        verify(mockStorage, never()).readMessage(any(StoragePath.class), any());
        verify(mockDatabase, never()).insertMetadata(any());
        
        // Verify metrics
        assertEquals(0L, indexer.getMetrics().get("metadata_indexed"));
        assertEquals(1L, indexer.getMetrics().get("metadata_failed"));
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Metadata notification did not arrive within \\d+ms for run: test-run-123")
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Indexing timeout for run: test-run-123")
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "MetadataIndexer stopped with ERROR")
    void errorTracking_recordsErrorsOnTimeout() throws Exception {
        // Arrange: Topic poll returns null (timeout scenario)
        when(mockTopic.poll(anyLong(), any(TimeUnit.class))).thenReturn(null);
        
        Config indexerConfig = ConfigFactory.parseString("""
                run-id = "test-run-123"
                topic-poll-timeout-ms = 50
                """).withFallback(SETTINGS);
        
        MetadataIndexer<?> indexer = new MetadataIndexer<>("test-indexer", indexerConfig, TestBindings.of(resources));
        
        // Act: Start indexer - should timeout and enter ERROR state
        indexer.start();
        await().atMost(300, TimeUnit.MILLISECONDS).until(() -> indexer.getCurrentState() == IService.State.ERROR);
        
        // Assert: Verify service is in ERROR state
        assertEquals(IService.State.ERROR, indexer.getCurrentState());
        
        // Verify metrics (fatal errors increment failed counter)
        assertEquals(0L, indexer.getMetrics().get("metadata_indexed"));
        assertEquals(1L, indexer.getMetrics().get("metadata_failed"));
        
        // A fatal error does not go through recordError(); the base class records the failure that
        // ended the service, once
        assertEquals(1, indexer.getErrors().size());
        assertEquals(OperationalError.SERVICE_FAILED, indexer.getErrors().get(0).errorType());
    }
}