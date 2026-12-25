package org.evochora.datapipeline.services;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.evochora.datapipeline.api.contracts.MetadataInfo;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.SystemContracts;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.api.services.IService.State;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.FailOnLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Comprehensive unit tests for MetadataPersistenceService with mocked dependencies.
 * Tests cover configuration validation, message processing, the retries that go on until the
 * metadata is written or, with a dead letter queue, given up, and one-shot service lifecycle.
 * The wait between two attempts is
 * {@code retry-backoff-ms = 1}, so that no test waits for it.
 */
@Tag("unit")
@ExtendWith(MockitoExtension.class)
@ExtendWith(LogWatchExtension.class)
class MetadataPersistenceServiceTest {

    @Mock
    private IInputQueueResource<SimulationMetadata> mockInputQueue;

    @Mock
    private IBatchStorageWrite mockStorage;

    @Mock
    private ITopicWriter<MetadataInfo> mockTopic;

    @Mock
    private IDeadLetterQueueResource<SystemContracts.DeadLetterMessage> mockDLQ;

    private MetadataPersistenceService service;
    private Map<String, List<IResource>> resources;
    private Config config;

    @BeforeEach
    void setUp() {
        resources = new HashMap<>();
        resources.put("input", Collections.singletonList(mockInputQueue));
        resources.put("storage", Collections.singletonList(mockStorage));
        resources.put("topic", Collections.singletonList(mockTopic));

        config = ConfigFactory.parseMap(Map.of(
            "retry-backoff-ms", 1,
            "max-retry-backoff-ms", 1,
            "max-retries", 3,
            "shutdown-timeout", 5
        ));
    }

    /** Stops a service a test left running, so that it does not go on retrying behind later tests. */
    @AfterEach
    void stopAServiceLeftRunning() {
        if (service != null
                && (service.getCurrentState() == State.RUNNING || service.getCurrentState() == State.PAUSED)) {
            try {
                service.stop();
            } catch (IllegalStateException endedByItself) {
                // The service ended between the look at its state and the stop: nothing is left running
            }
        }
    }

    // ========== Constructor Tests ==========

    @Test
    void testConstructorWithRequiredResources() {
        service = new MetadataPersistenceService("test-metadata-persistence", config, resources);

        assertNotNull(service);
        assertEquals("test-metadata-persistence", service.serviceName);
        assertTrue(service.isHealthy());
        assertEquals(0, service.getErrors().size());
    }

    @Test
    void testConstructorWithInvalidMaxRetries() {
        resources.put("dlq", Collections.singletonList(mockDLQ));
        Config invalidConfig = ConfigFactory.parseMap(Map.of("max-retries", -1, "retry-backoff-ms", 1, "max-retry-backoff-ms", 1)).withFallback(config);

        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class, () ->
            new MetadataPersistenceService("test-metadata-persistence", invalidConfig, resources));

        assertEquals("setting 'max-retries' must be at least 0, but was -1", exception.getMessage());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void maxRetriesIsRequiredWithAndWithoutADeadLetterQueue(boolean withDeadLetterQueue) {
        if (withDeadLetterQueue) {
            resources.put("dlq", Collections.singletonList(mockDLQ));
        }

        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class, () ->
            new MetadataPersistenceService("test-metadata-persistence", config.withoutPath("max-retries"), resources));

        assertEquals("setting 'max-retries' is missing", exception.getMessage());
    }

    @Test
    void withoutADeadLetterQueueMaxRetriesIsCheckedToo() {
        Config wrongType = ConfigFactory.parseMap(Map.of("max-retries", "not a number")).withFallback(config);

        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class, () ->
            new MetadataPersistenceService("test-metadata-persistence", wrongType, resources));

        assertEquals("setting 'max-retries' must be an integer, but was \"not a number\"", exception.getMessage());
    }

    @Test
    void aCapOfTheWaitBelowTheFirstWaitIsRejected() {
        Config invalidConfig = ConfigFactory.parseMap(Map.of("retry-backoff-ms", 100, "max-retry-backoff-ms", 99)).withFallback(config);

        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class, () ->
            new MetadataPersistenceService("test-metadata-persistence", invalidConfig, resources));

        assertEquals("setting 'max-retry-backoff-ms' must not be smaller than 'retry-backoff-ms', but was 99 and 100",
            exception.getMessage());
    }

    @Test
    void aCapOfTheWaitEqualToTheFirstWaitIsAccepted() {
        Config capped = ConfigFactory.parseMap(Map.of("retry-backoff-ms", 100, "max-retry-backoff-ms", 100)).withFallback(config);

        assertDoesNotThrow(() -> new MetadataPersistenceService("test-metadata-persistence", capped, resources));
    }

    @Test
    void testConstructorWithInvalidRetryBackoff() {
        Config invalidConfig = ConfigFactory.parseMap(Map.of("retry-backoff-ms", -1, "max-retry-backoff-ms", 1)).withFallback(config);

        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class, () -> {
            new MetadataPersistenceService("test-metadata-persistence", invalidConfig, resources);
        });

        assertTrue(exception.getMessage().contains("'retry-backoff-ms' must be at least 1"), exception.getMessage());
    }

    @Test
    void testConstructorWithMissingInputResource() {
        resources.remove("input");

        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> {
            new MetadataPersistenceService("test-metadata-persistence", config, resources);
        });

        assertTrue(exception.getMessage().contains("Resource port 'input' is not configured"));
    }

    @Test
    void testConstructorWithMissingStorageResource() {
        resources.remove("storage");

        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> {
            new MetadataPersistenceService("test-metadata-persistence", config, resources);
        });

        assertTrue(exception.getMessage().contains("Resource port 'storage' is not configured"));
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = "MetadataPersistenceService initialized WITHOUT topic.*")
    void testConstructorWithMissingTopicResource() {
        resources.remove("topic");

        // Topic is now optional - service should start with WARN log
        MetadataPersistenceService service = new MetadataPersistenceService("test-metadata-persistence", config, resources);

        assertNotNull(service);
    }

    @Test
    void bothWaitsBetweenAttemptsAreRequired() {
        Config withoutCap = config.withoutPath("max-retry-backoff-ms");
        Config withoutFirstWait = config.withoutPath("retry-backoff-ms");

        InvalidConfigurationException noCap = assertThrows(InvalidConfigurationException.class, () ->
            new MetadataPersistenceService("test-metadata-persistence", withoutCap, resources));
        InvalidConfigurationException noFirstWait = assertThrows(InvalidConfigurationException.class, () ->
            new MetadataPersistenceService("test-metadata-persistence", withoutFirstWait, resources));

        assertEquals("setting 'max-retry-backoff-ms' is missing", noCap.getMessage());
        assertEquals("setting 'retry-backoff-ms' is missing", noFirstWait.getMessage());
    }

    @Test
    void aFirstWaitOfZeroIsRejected() {
        Config noWait = ConfigFactory.parseMap(Map.of("retry-backoff-ms", 0, "max-retry-backoff-ms", 1)).withFallback(config);

        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class, () ->
            new MetadataPersistenceService("test-metadata-persistence", noWait, resources));

        assertTrue(exception.getMessage().contains("'retry-backoff-ms' must be at least 1"), exception.getMessage());
    }

    // ========== Message Processing Tests ==========

    @Test
    void testSuccessfulMetadataWrite() throws Exception {
        service = new MetadataPersistenceService("test-metadata-persistence", config, resources);

        SimulationMetadata metadata = createTestMetadata("sim-123");

        // Mock queue to return metadata
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class))).thenReturn(batchOf(metadata));
        when(mockStorage.writeMetadata(any())).thenReturn(StoragePath.of("runs/sim-123/metadata.pb"));

        // Start service (will process message and stop)
        service.start();

        // Wait for message to be processed
        await().atMost(5, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> service.getMetrics().get("metadata_written").longValue() > 0);

        // Wait for service to stop itself (one-shot pattern)
        await().atMost(5, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == State.STOPPED);

        // Verify storage was called with the metadata
        verify(mockStorage).writeMetadata(metadata);

        // Verify topic notification was sent
        verify(mockTopic).setSimulationRun(eq("sim-123"));
        verify(mockTopic).send(argThat(info ->
            info.getSimulationRunId().equals("sim-123") &&
            info.getStoragePath().equals("runs/sim-123/metadata.pb") &&
            info.getWrittenAtMs() > 0
        ));

        // Verify metrics
        assertEquals(1, service.getMetrics().get("metadata_written").longValue());
        assertTrue(service.getMetrics().get("bytes_written").longValue() > 0);
    }

    /**
     * The service builds no key: it hands the metadata, which names its run, to the storage and
     * announces the path the storage answers with.
     */
    @Test
    void theStorageIsGivenTheMetadataOfTheRunAndItsPathIsAnnounced() throws Exception {
        service = new MetadataPersistenceService("test-metadata-persistence", config, resources);

        SimulationMetadata metadata = createTestMetadata("my-simulation-run-42");

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class))).thenReturn(batchOf(metadata));
        when(mockStorage.writeMetadata(any())).thenReturn(StoragePath.of("runs/my-simulation-run-42/metadata.pb"));

        service.start();

        await().atMost(5, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> service.getMetrics().get("metadata_written").longValue() > 0);

        verify(mockStorage).writeMetadata(argThat(written ->
            written.getSimulationRunId().equals("my-simulation-run-42")));
        verify(mockTopic).send(argThat(info ->
            info.getStoragePath().equals("runs/my-simulation-run-42/metadata.pb")));
    }

    // ========== Validation Tests ==========

    /**
     * Metadata without a simulation run ID can never be written, so trying again would not help:
     * the service ends in ERROR, writes nothing and leaves the message uncommitted.
     */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "MetadataPersistenceService stopped with ERROR")
    void metadataWithoutARunIdEndsTheServiceInError() throws Exception {
        service = new MetadataPersistenceService("test-metadata-persistence", config, resources);
        AtomicBoolean committed = new AtomicBoolean();
        SimulationMetadata metadata = SimulationMetadata.newBuilder()
            .setInitialSeed(42)
            // simulationRunId not set (defaults to empty string in proto3)
            .build();
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(committed, metadata));

        service.start();

        await().atMost(5, TimeUnit.SECONDS).until(() -> service.getCurrentState() == State.ERROR);
        verify(mockStorage, never()).writeMetadata(any());
        assertFalse(committed.get(), "the message is not committed");
        assertEquals(1, service.getErrors().size());
        assertTrue(service.getErrors().get(0).message().contains("no simulation run ID"));
    }

    // ========== Retry Logic Tests ==========

    /**
     * A storage that fails twice and then works: the first failure is one warning with a recorded
     * error, the second is not reported again, and the write that succeeds says after how many
     * failures it came.
     */
    @Test
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*MetadataPersistenceService.*",
               messagePattern = "Metadata of run sim-123 could not be written and is tried again; until then the run cannot be resumed or forked and is not indexed: Transient error")
    @ExpectLog(level = LogLevel.INFO, loggerPattern = ".*MetadataPersistenceService.*",
               messagePattern = "Metadata of run sim-123 was written after 2 failed attempts")
    void aWriteThatFailsTwiceIsReportedOnceAndWrittenOnTheThirdAttempt() throws Exception {
        service = new MetadataPersistenceService("test-metadata-persistence", config, resources);
        AtomicBoolean committed = new AtomicBoolean();
        SimulationMetadata metadata = createTestMetadata("sim-123");
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(committed, metadata));
        when(mockStorage.writeMetadata(any()))
            .thenThrow(new IOException("Transient error"))
            .thenThrow(new IOException("Transient error"))
            .thenReturn(StoragePath.of("runs/sim-123/metadata.pb"));

        service.start();

        await().atMost(5, TimeUnit.SECONDS).until(() -> service.getCurrentState() == State.STOPPED);
        verify(mockStorage, times(3)).writeMetadata(metadata);
        assertEquals(1, service.getMetrics().get("metadata_written").longValue());
        assertTrue(committed.get(), "the message is committed once written");
        assertEquals(1, service.getErrors().size(), "only the first failure is recorded");
        assertEquals("METADATA_WRITE_FAILED", service.getErrors().get(0).errorType());
        assertTrue(service.getErrors().get(0).details().startsWith("Run: sim-123,"),
            "the recorded error names the run: " + service.getErrors().get(0).details());
    }

    /**
     * A storage that keeps failing is tried until the service is stopped. The wait between two
     * attempts is one a stop interrupts at once, and the message stays uncommitted. The wait is
     * longer than the service's stop timeout, so a stop that had to wait for it would end with a
     * warning that the service did not stop in time.
     */
    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*MetadataPersistenceService.*",
               messagePattern = "Metadata of run sim-stop could not be written and is tried again; .*")
    void aStopEndsTheWaitBetweenTwoAttemptsAndLeavesTheMessageUncommitted() throws Exception {
        Config longWait = ConfigFactory.parseMap(Map.of("retry-backoff-ms", 60000, "max-retry-backoff-ms", 60000, "shutdown-timeout", 1)).withFallback(config);
        service = new MetadataPersistenceService("test-metadata-persistence", longWait, resources);
        AtomicBoolean committed = new AtomicBoolean();
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(committed, createTestMetadata("sim-stop")));
        doThrow(new IOException("Storage failure")).when(mockStorage).writeMetadata(any());

        service.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> !service.getErrors().isEmpty());
        service.stop();

        assertEquals(State.STOPPED, service.getCurrentState());
        verify(mockStorage, times(1)).writeMetadata(any());
        assertFalse(committed.get(), "the message is not committed");
        assertEquals(0, service.getMetrics().get("metadata_written").longValue());
    }

    // ========== Dead Letter Queue Tests ==========

    /**
     * With a dead letter queue, metadata that has failed more than {@code maxRetries} times is
     * handed to it, the input message is committed, and the service ends.
     */
    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*MetadataPersistenceService.*",
               messagePattern = "Metadata of run sim-456 could not be written and is tried again; .*")
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*MetadataPersistenceService.*",
               messagePattern = "Metadata of run sim-456 given up after 2 retries and moved to the dead letter queue")
    void withADeadLetterQueueMetadataIsGivenUpAfterMoreThanMaxRetriesFailures() throws Exception {
        resources.put("dlq", Collections.singletonList(mockDLQ));
        Config twoRetries = ConfigFactory.parseMap(Map.of("max-retries", 2, "retry-backoff-ms", 1, "max-retry-backoff-ms", 1)).withFallback(config);
        service = new MetadataPersistenceService("test-metadata-persistence", twoRetries, resources);
        AtomicBoolean committed = new AtomicBoolean();
        SimulationMetadata metadata = createTestMetadata("sim-456");
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(committed, metadata));
        when(mockInputQueue.getResourceName()).thenReturn("metadata-queue");
        doThrow(new IOException("Storage failure")).when(mockStorage).writeMetadata(any());
        // A queue that holds its writers back while it is full cannot refuse and has no offer
        lenient().when(mockDLQ.offer(any())).thenThrow(new UnsupportedOperationException("no offer"));

        service.start();

        await().atMost(5, TimeUnit.SECONDS).until(() -> service.getCurrentState() == State.STOPPED);
        verify(mockStorage, times(3)).writeMetadata(metadata);
        verify(mockDLQ).put(argThat(dlqMsg ->
            dlqMsg.getMessageType().equals("SimulationMetadata")
                && dlqMsg.getMetadataOrDefault("simulationRunId", "").equals("sim-456")
                && !dlqMsg.containsMetadata("storageKey")
                && dlqMsg.getFailureReason().contains("Storage failure")));
        assertTrue(committed.get(), "the message is committed once given up");
        assertEquals(1, service.getMetrics().get("metadata_failed").longValue());
        assertEquals(0, service.getMetrics().get("metadata_written").longValue());
        assertEquals(List.of("METADATA_WRITE_FAILED", "METADATA_MOVED_TO_DLQ"),
            service.getErrors().stream().map(error -> error.errorType()).toList(),
            "the first failure and the giving up are recorded under their own types");
        assertTrue(service.getErrors().get(1).details().startsWith("Run: sim-456,"),
            "the recorded giving up names the run: " + service.getErrors().get(1).details());
    }

    /**
     * A dead letter queue that fails to take the metadata ends the service in ERROR: the metadata
     * is not committed out of its queue, and no move is recorded.
     */
    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*MetadataPersistenceService.*",
               messagePattern = "Metadata of run sim-457 could not be written and is tried again; .*")
    @ExpectLog(level = LogLevel.ERROR, loggerPattern = ".*MetadataPersistenceService.*",
               messagePattern = "MetadataPersistenceService stopped with ERROR")
    void aDeadLetterQueueThatFailsToTakeTheMetadataEndsTheServiceWithoutCommitting() throws Exception {
        resources.put("dlq", Collections.singletonList(mockDLQ));
        Config noRetry = ConfigFactory.parseMap(Map.of("max-retries", 0, "retry-backoff-ms", 1, "max-retry-backoff-ms", 1)).withFallback(config);
        service = new MetadataPersistenceService("test-metadata-persistence", noRetry, resources);
        AtomicBoolean committed = new AtomicBoolean();
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(committed, createTestMetadata("sim-457")));
        when(mockInputQueue.getResourceName()).thenReturn("metadata-queue");
        doThrow(new IOException("Storage failure")).when(mockStorage).writeMetadata(any());
        doThrow(new IllegalStateException("the queue is closed")).when(mockDLQ).put(any());

        service.start();

        await().atMost(5, TimeUnit.SECONDS).until(() -> service.getCurrentState() == State.ERROR);
        assertFalse(committed.get(), "the metadata stays in its queue");
        assertEquals(List.of("METADATA_WRITE_FAILED", "SERVICE_FAILED"),
            service.getErrors().stream().map(error -> error.errorType()).toList());
    }

    /**
     * With a dead letter queue, metadata without a simulation run ID is handed to it and
     * committed, and the service ends without an error state.
     */
    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*MetadataPersistenceService.*",
               messagePattern = "Metadata without a simulation run ID handed to the dead letter queue")
    void withADeadLetterQueueMetadataWithoutARunIdIsHandedToIt() throws Exception {
        resources.put("dlq", Collections.singletonList(mockDLQ));
        Config twoRetries = ConfigFactory.parseMap(Map.of("max-retries", 2, "retry-backoff-ms", 1, "max-retry-backoff-ms", 1)).withFallback(config);
        service = new MetadataPersistenceService("test-metadata-persistence", twoRetries, resources);
        AtomicBoolean committed = new AtomicBoolean();
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(committed, SimulationMetadata.newBuilder().setInitialSeed(42).build()));
        when(mockInputQueue.getResourceName()).thenReturn("metadata-queue");

        service.start();

        await().atMost(5, TimeUnit.SECONDS).until(() -> service.getCurrentState() == State.STOPPED);
        verify(mockStorage, never()).writeMetadata(any());
        verify(mockDLQ).put(any(SystemContracts.DeadLetterMessage.class));
        assertTrue(committed.get(), "the message is committed once given up");
        assertEquals(1, service.getMetrics().get("metadata_failed").longValue());
        assertEquals("INVALID_SIMULATION_RUN_ID", service.getErrors().get(0).errorType());
    }

    // ========== Shutdown Tests ==========

    @Test
    void testGracefulShutdownBeforeMessageReceived() throws Exception {
        service = new MetadataPersistenceService("test-metadata-persistence", config, resources);

        // Mock queue to return empty batch (simulating no message available)
        // Service will check isStopRequested() between polls
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class))).thenReturn(emptyBatch());

        service.start();
        await().atMost(5, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == State.RUNNING);

        // Stop service while it's waiting (graceful shutdown via isStopRequested)
        service.stop();

        // Verify service stopped cleanly
        await().atMost(5, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == State.STOPPED);

        // No metadata processed
        assertEquals(0, service.getMetrics().get("metadata_written").longValue());
    }

    // ========== Metrics Tests ==========

    @Test
    void testMetricsAccuracy() throws Exception {
        service = new MetadataPersistenceService("test-metadata-persistence", config, resources);

        SimulationMetadata metadata = createTestMetadata("sim-metrics");

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class))).thenReturn(batchOf(metadata));
        when(mockStorage.writeMetadata(any())).thenReturn(StoragePath.of("runs/sim-metrics/metadata.pb"));

        service.start();

        await().atMost(5, java.util.concurrent.TimeUnit.SECONDS)
            .until(() -> service.getMetrics().get("metadata_written").longValue() == 1);

        Map<String, Number> metrics = service.getMetrics();
        assertEquals(1, metrics.get("metadata_written").longValue());
        assertEquals(0, metrics.get("metadata_failed").longValue());
        assertTrue(metrics.get("bytes_written").longValue() > 0);
        assertTrue(metrics.get("bytes_written").longValue() == metadata.getSerializedSize());
    }

    // ========== Helper Methods ==========

    private SimulationMetadata createTestMetadata(String simulationRunId) {
        return SimulationMetadata.newBuilder()
            .setSimulationRunId(simulationRunId)
            .setInitialSeed(12345)
            .setStartTimeMs(System.currentTimeMillis())
            .build();
    }

    @SafeVarargs
    private static <T> StreamingBatch<T> batchOf(T... items) {
        return batchOf(new AtomicBoolean(), items);
    }

    /** A batch of the given items that notes in {@code committed} whether it was committed. */
    @SafeVarargs
    private static <T> StreamingBatch<T> batchOf(AtomicBoolean committed, T... items) {
        List<T> list = List.of(items);
        return new StreamingBatch<T>() {
            @Override public int size() { return list.size(); }
            @Override public Iterator<T> iterator() { return list.iterator(); }
            @Override public void commit() { committed.set(true); }
            @Override public void close() {}
        };
    }

    private static <T> StreamingBatch<T> emptyBatch() {
        return new StreamingBatch<T>() {
            @Override public int size() { return 0; }
            @Override public Iterator<T> iterator() { return Collections.emptyIterator(); }
            @Override public void commit() {}
            @Override public void close() {}
        };
    }
}
