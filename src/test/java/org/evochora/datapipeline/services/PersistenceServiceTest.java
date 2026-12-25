package org.evochora.datapipeline.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IIdempotencyTracker;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageWrite;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.storage.StreamingWriteResult;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.api.services.IService.State;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;

/**
 * Unit tests for PersistenceService with streaming write architecture.
 * <p>
 * Tests cover the receive-process-acknowledge pattern: receiveBatch → writeChunkBatchStreaming → commit.
 * Write failure causes rollback via close() without commit, relying on broker redelivery.
 */
@Tag("unit")
@ExtendWith({MockitoExtension.class, LogWatchExtension.class})
class PersistenceServiceTest {

    @Mock
    private IInputQueueResource<TickDataChunk> mockInputQueue;

    @Mock
    private IBatchStorageWrite mockStorage;

    @Mock
    private ITopicWriter<BatchInfo> mockBatchTopic;

    @Mock
    private IIdempotencyTracker<Long> mockIdempotencyTracker;

    private PersistenceService service;
    private Map<String, List<IResource>> resources;
    private Config config;

    @BeforeEach
    void setUp() {
        resources = new HashMap<>();
        resources.put("input", Collections.singletonList(mockInputQueue));
        resources.put("storage", Collections.singletonList(mockStorage));
        resources.put("topic", Collections.singletonList(mockBatchTopic));
        // topic is optional - add it per test as needed

        config = ConfigFactory.parseMap(Map.of(
            "max-batch-size", 100,
            "batch-timeout-seconds", 2,
            "retry-backoff-ms", 1,
            "max-retry-backoff-ms", 1,
            "shutdown-timeout", 5
        ));
    }

    // ========== Constructor Tests ==========

    @Test
    void testConstructorWithRequiredResources() {
        service = new PersistenceService("test-persistence", config, resources);

        assertNotNull(service);
        assertEquals("test-persistence", service.serviceName);
        assertTrue(service.isHealthy());
        assertEquals(0, service.getErrors().size());
    }

    @Test
    void testConstructorWithoutTheTopicFails() {
        resources.remove("topic");

        assertThatThrownBy(() -> new PersistenceService("test-persistence", config, resources))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("'topic'");
    }

    @Test
    void testConstructorWithOptionalResources() {
        resources.put("idempotency-tracker", Collections.singletonList(mockIdempotencyTracker));

        service = new PersistenceService("test-persistence", config, resources);

        assertNotNull(service);
        assertTrue(service.isHealthy());
    }

    @Test
    void testConstructorWithInvalidMaxBatchSize() {
        Config invalidConfig = ConfigFactory.parseMap(Map.of("max-batch-size", 0)).withFallback(config);

        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class, () -> {
            new PersistenceService("test-persistence", invalidConfig, resources);
        });

        assertEquals("setting 'max-batch-size' must be at least 1, but was 0", exception.getMessage());
    }

    @Test
    void testConstructorWithInvalidBatchTimeout() {
        Config invalidConfig = ConfigFactory.parseMap(Map.of("batch-timeout-seconds", -1)).withFallback(config);

        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class, () -> {
            new PersistenceService("test-persistence", invalidConfig, resources);
        });

        assertEquals("setting 'batch-timeout-seconds' must be at least 1, but was -1", exception.getMessage());
    }

    @Test
    void testConstructorWithoutMaxBatchSize() {
        Config incomplete = config.withoutPath("max-batch-size");

        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class,
            () -> new PersistenceService("test-persistence", incomplete, resources));

        assertEquals("setting 'max-batch-size' is missing", exception.getMessage());
    }

    @Test
    void testConstructorWithoutBatchTimeout() {
        Config incomplete = config.withoutPath("batch-timeout-seconds");

        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class,
            () -> new PersistenceService("test-persistence", incomplete, resources));

        assertEquals("setting 'batch-timeout-seconds' is missing",
            exception.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"retry-backoff-ms", "max-retry-backoff-ms"})
    void testConstructorNeedsBothSettingsOfTheWaitAndRejectsAValueBelowOne(String setting) {
        assertThatThrownBy(() -> new PersistenceService("test-persistence", config.withoutPath(setting), resources))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
        assertThatThrownBy(() -> new PersistenceService("test-persistence", waiting(setting, 0), resources))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be at least 1, but was 0");
    }

    @Test
    void testConstructorRejectsALongestWaitBelowTheFirst() {
        Config invalid = ConfigFactory.parseMap(Map.of("retry-backoff-ms", 100, "max-retry-backoff-ms", 99)).withFallback(config);

        assertThatThrownBy(() -> new PersistenceService("test-persistence", invalid, resources))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'max-retry-backoff-ms' must not be smaller than 'retry-backoff-ms', but was 99 and 100");
    }

    @Test
    void testConstructorWithMissingInputResource() {
        resources.remove("input");

        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> {
            new PersistenceService("test-persistence", config, resources);
        });

        assertTrue(exception.getMessage().contains("Resource port 'input' is not configured"));
    }

    @Test
    void testConstructorWithMissingStorageResource() {
        resources.remove("storage");

        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> {
            new PersistenceService("test-persistence", config, resources);
        });

        assertTrue(exception.getMessage().contains("Resource port 'storage' is not configured"));
    }

    // ========== Streaming Write Tests ==========

    @Test
    void testSuccessfulStreamingWrite() throws Exception {
        service = new PersistenceService("test-persistence", config, resources);

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(createTestBatch("sim-123", 100, 102)))
            .thenThrow(new InterruptedException("Test shutdown"));
        when(mockStorage.writeChunkBatchStreaming(any()))
            .thenReturn(new StreamingWriteResult(
                StoragePath.of("001/batch_0000000000000000100_0000000000000000102.pb"),
                "sim-123", 100L, 102L, 3, 3, 1024L));

        service.start();

        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getMetrics().get("batches_written").longValue() > 0);

        verify(mockStorage).writeChunkBatchStreaming(any());

        assertEquals(1, service.getMetrics().get("batches_written").longValue());
        assertEquals(3, service.getMetrics().get("ticks_written").longValue());
        assertEquals(1024, service.getMetrics().get("bytes_written").longValue());
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*PersistenceService.*",
               messagePattern = ".*failed to persist batch, the queue delivers it again: .*")
    void testWriteFailureDoesNotCommit() throws Exception {
        service = new PersistenceService("test-persistence", config, resources);

        StreamingBatch<TickDataChunk> spyBatch = new SpyStreamingBatch<>(createTestBatch("sim-123", 100, 102));

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(spyBatch)
            .thenThrow(new InterruptedException("Test shutdown"));
        when(mockStorage.writeChunkBatchStreaming(any()))
            .thenThrow(new IOException("Storage unavailable"));

        service.start();

        // The service counts the failure before it closes the batch, so the close is what to wait for
        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> ((SpyStreamingBatch<?>) spyBatch).closeCount == 1);

        // Verify commit was NOT called (rollback via close)
        assertEquals(0, ((SpyStreamingBatch<?>) spyBatch).commitCount);

        assertEquals(0, service.getMetrics().get("batches_written").longValue());
        assertEquals(1, service.getMetrics().get("batches_failed").longValue());

        // Verify error was recorded
        assertEquals(1, service.getErrors().size());
        assertEquals("BATCH_WRITE_FAILED", service.getErrors().get(0).errorType());
    }

    @Test
    void testEmptyBatchHandling() throws Exception {
        service = new PersistenceService("test-persistence", config, resources);

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(emptyBatch())
            .thenThrow(new InterruptedException("Test shutdown"));

        service.start();

        await().atMost(2, TimeUnit.SECONDS)
            .untilAsserted(() -> verify(mockInputQueue, atLeastOnce())
                .receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)));

        // Verify no storage operations occurred
        verify(mockStorage, never()).writeChunkBatchStreaming(any());

        Map<String, Number> metrics = service.getMetrics();
        assertEquals(0, metrics.get("batches_written").longValue());
        assertEquals(0, metrics.get("ticks_written").longValue());
    }

    @Test
    void testMetricsAccuracy() throws Exception {
        service = new PersistenceService("test-persistence", config, resources);

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(createTestBatch("sim-123", 100, 102)))
            .thenThrow(new InterruptedException("Test shutdown"));
        when(mockStorage.writeChunkBatchStreaming(any()))
            .thenReturn(new StreamingWriteResult(
                StoragePath.of("batch_file.pb"), "sim-123", 100L, 102L, 3, 3, 2048L));

        service.start();

        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getMetrics().get("batches_written").longValue() > 0);

        Map<String, Number> metrics = service.getMetrics();

        assertEquals(1, metrics.get("batches_written").longValue());
        assertEquals(3, metrics.get("ticks_written").longValue());
        assertEquals(2048, metrics.get("bytes_written").longValue());
        assertEquals(0, metrics.get("batches_failed").longValue());
        assertEquals(0, metrics.get("duplicate_ticks_detected").longValue());
        assertEquals(3, metrics.get("current_batch_size").intValue());
    }

    @Test
    void testCurrentBatchSizeResetToZero() throws Exception {
        service = new PersistenceService("test-persistence", config, resources);

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(createTestBatch("sim-123", 100, 102)))
            .thenReturn(emptyBatch())
            .thenThrow(new InterruptedException("Test shutdown"));
        when(mockStorage.writeChunkBatchStreaming(any()))
            .thenReturn(new StreamingWriteResult(
                StoragePath.of("batch_file.pb"), "sim-123", 100L, 102L, 3, 3, 1024L));

        service.start();

        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getMetrics().get("batches_written").longValue() > 0);

        // Wait for empty batch to reset currentBatchSize to 0
        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getMetrics().get("current_batch_size").intValue() == 0);

        assertEquals(0, service.getMetrics().get("current_batch_size").intValue());
    }

    @Test
    void testGracefulShutdown() throws Exception {
        service = new PersistenceService("test-persistence", config, resources);

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(createTestBatch("sim-123", 100, 102)))
            .thenThrow(new InterruptedException("Shutdown signal"));
        when(mockStorage.writeChunkBatchStreaming(any()))
            .thenReturn(new StreamingWriteResult(
                StoragePath.of("batch_file.pb"), "sim-123", 100L, 102L, 3, 3, 1024L));

        service.start();

        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == State.STOPPED);

        verify(mockStorage).writeChunkBatchStreaming(any());
        assertEquals(1, service.getMetrics().get("batches_written").longValue());
    }

    @Test
    void testHealthCheckReflectsServiceState() throws Exception {
        service = new PersistenceService("test-persistence", config, resources);

        assertTrue(service.isHealthy());

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(emptyBatch())
            .thenThrow(new InterruptedException("Test shutdown"));

        service.start();

        await().atMost(2, TimeUnit.SECONDS)
            .untilAsserted(() -> verify(mockInputQueue, atLeastOnce())
                .receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)));

        assertTrue(service.isHealthy());

        await().atMost(2, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == State.STOPPED);

        assertTrue(service.isHealthy());
    }

    // ========== Idempotency Tests ==========

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*PersistenceService.*",
               messagePattern = "Duplicate chunk detected: .*", occurrences = -1)
    void testDuplicateChunkFiltering() throws Exception {
        resources.put("idempotency-tracker", Collections.singletonList(mockIdempotencyTracker));
        service = new PersistenceService("test-persistence", config, resources);

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(createTestBatch("sim-123", 100, 102)))
            .thenThrow(new InterruptedException("Test shutdown"));

        // Mock must drain the iterator to trigger the filtering logic
        when(mockStorage.writeChunkBatchStreaming(any())).thenAnswer(invocation -> {
            Iterator<TickDataChunk> iter = invocation.getArgument(0);
            int count = 0;
            long lastTick = 0;
            while (iter.hasNext()) {
                TickDataChunk chunk = iter.next();
                lastTick = chunk.getLastTick();
                count++;
            }
            return new StreamingWriteResult(
                StoragePath.of("batch_file.pb"), "sim-123", 101L, lastTick, count, count, 512L);
        });

        // First tick is duplicate (isProcessed=true), others are new (isProcessed=false)
        when(mockIdempotencyTracker.isProcessed(100L)).thenReturn(true);
        when(mockIdempotencyTracker.isProcessed(101L)).thenReturn(false);
        when(mockIdempotencyTracker.isProcessed(102L)).thenReturn(false);

        service.start();

        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getMetrics().get("batches_written").longValue() > 0);

        verify(mockStorage).writeChunkBatchStreaming(any());
        verify(mockIdempotencyTracker).isProcessed(100L);
        verify(mockIdempotencyTracker).isProcessed(101L);
        verify(mockIdempotencyTracker).isProcessed(102L);

        // markProcessed called only for non-duplicate chunks, after commit
        verify(mockIdempotencyTracker).markProcessed(101L);
        verify(mockIdempotencyTracker).markProcessed(102L);
        verify(mockIdempotencyTracker, never()).markProcessed(100L);

        assertEquals(1, service.getMetrics().get("duplicate_ticks_detected").longValue());
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*PersistenceService.*",
               messagePattern = "Duplicate chunk detected: .*", occurrences = -1)
    void testAllDuplicatesSkipped() throws Exception {
        resources.put("idempotency-tracker", Collections.singletonList(mockIdempotencyTracker));
        service = new PersistenceService("test-persistence", config, resources);

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(createTestBatch("sim-123", 100, 102)))
            .thenThrow(new InterruptedException("Test shutdown"));

        // All ticks are duplicates (isProcessed=true)
        when(mockIdempotencyTracker.isProcessed(anyLong())).thenReturn(true);

        service.start();

        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getMetrics().get("duplicate_ticks_detected").longValue() >= 3);

        // Storage should never be called (all duplicates)
        verify(mockStorage, never()).writeChunkBatchStreaming(any());

        // markProcessed never called (nothing was processed)
        verify(mockIdempotencyTracker, never()).markProcessed(anyLong());

        assertEquals(3, service.getMetrics().get("duplicate_ticks_detected").longValue());
        assertEquals(0, service.getMetrics().get("batches_written").longValue());
    }

    // ========== Batch Notification Tests ==========

    @Test
    void shouldSendBatchNotificationAfterSuccessfulWrite() throws Exception {
        resources.put("topic", Collections.singletonList(mockBatchTopic));
        service = new PersistenceService("test-persistence", config, resources);
        List<TickDataChunk> batch = createTestBatch("run-123", 0, 99);

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(batch))
            .thenReturn(emptyBatch());
        when(mockStorage.writeChunkBatchStreaming(any()))
            .thenReturn(new StreamingWriteResult(
                StoragePath.of("runs/run-123/batch_0000000000000000000_0000000000000000099.pb"),
                "run-123", 0L, 99L, 100, 100, 4096L));

        service.start();
        await().atMost(2, TimeUnit.SECONDS)
            .until(() -> service.getMetrics().get("batches_written").longValue() == 1);
        service.stop();

        verify(mockStorage).writeChunkBatchStreaming(any());
        verify(mockBatchTopic).send(argThat(notification ->
            notification.getSimulationRunId().equals("run-123") &&
            notification.getStoragePath().equals("runs/run-123/batch_0000000000000000000_0000000000000000099.pb") &&
            notification.getTickStart() == 0 &&
            notification.getTickEnd() == 99 &&
            notification.getWrittenAtMs() > 0
        ));

        assertEquals(1, service.getMetrics().get("batches_written").longValue());
        assertEquals(1, service.getMetrics().get("notifications_sent").longValue());
    }

    @Test
    void shouldIncludeCorrectBatchInfoFields() throws Exception {
        resources.put("topic", Collections.singletonList(mockBatchTopic));
        service = new PersistenceService("test-persistence", config, resources);
        List<TickDataChunk> batch = createTestBatch("run-abc-def", 1000, 1099);

        long beforeWrite = System.currentTimeMillis();

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(batch))
            .thenReturn(emptyBatch());
        when(mockStorage.writeChunkBatchStreaming(any()))
            .thenReturn(new StreamingWriteResult(
                StoragePath.of("runs/run-abc-def/batch_0000000000000001000_0000000000000001099.pb"),
                "run-abc-def", 1000L, 1099L, 100, 100, 4096L));

        service.start();
        await().atMost(2, TimeUnit.SECONDS)
            .until(() -> service.getMetrics().get("batches_written").longValue() == 1);
        service.stop();

        long afterWrite = System.currentTimeMillis();

        verify(mockBatchTopic).send(argThat(notification -> {
            assertEquals("run-abc-def", notification.getSimulationRunId());
            assertEquals("runs/run-abc-def/batch_0000000000000001000_0000000000000001099.pb", notification.getStoragePath());
            assertEquals(1000, notification.getTickStart());
            assertEquals(1099, notification.getTickEnd());
            assertTrue(notification.getWrittenAtMs() >= beforeWrite);
            assertTrue(notification.getWrittenAtMs() <= afterWrite);
            return true;
        }));
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*PersistenceService.*",
               messagePattern = ".*failed to persist batch, the queue delivers it again: .*")
    void shouldNotSendNotificationIfStorageWriteFails() throws Exception {
        resources.put("topic", Collections.singletonList(mockBatchTopic));
        service = new PersistenceService("test-persistence", config, resources);
        List<TickDataChunk> batch = createTestBatch("run-123", 0, 99);

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(batch))
            .thenReturn(emptyBatch());
        when(mockStorage.writeChunkBatchStreaming(any()))
            .thenThrow(new IOException("Storage unavailable"));

        service.start();
        await().atMost(2, TimeUnit.SECONDS)
            .until(() -> service.getMetrics().get("batches_failed").longValue() == 1);
        service.stop();

        // Topic was never called because storage failed
        verify(mockStorage).writeChunkBatchStreaming(any());
        verify(mockBatchTopic, never()).send(any(BatchInfo.class));

        assertEquals(0, service.getMetrics().get("batches_written").longValue());
        assertEquals(0, service.getMetrics().get("notifications_sent").longValue());
        assertEquals(1, service.getMetrics().get("batches_failed").longValue());
    }

    @Test
    void shouldNotCommitIfTopicSendIsInterrupted() throws Exception {
        resources.put("topic", Collections.singletonList(mockBatchTopic));
        service = new PersistenceService("test-persistence", config, resources);
        List<TickDataChunk> batch = createTestBatch("run-123", 0, 99);

        SpyStreamingBatch<TickDataChunk> spyBatch = new SpyStreamingBatch<>(batch);
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(spyBatch)
            .thenReturn(emptyBatch());
        when(mockStorage.writeChunkBatchStreaming(any()))
            .thenReturn(new StreamingWriteResult(
                StoragePath.of("runs/run-123/batch.pb"), "run-123", 0L, 99L, 100, 100, 4096L));

        // Topic send throws InterruptedException → service stops, no commit
        doThrow(new InterruptedException("Topic unavailable"))
            .when(mockBatchTopic).send(any(BatchInfo.class));

        service.start();
        await().atMost(2, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == State.STOPPED);

        // Storage was written but commit was not called (topic failed)
        verify(mockStorage).writeChunkBatchStreaming(any());
        assertEquals(0, spyBatch.commitCount);

        // Batch not counted as written (no commit)
        assertEquals(0, service.getMetrics().get("batches_written").longValue());
    }

    /**
     * A chunk counts as persisted only once the indexers have been told about it. When the
     * notification cannot be sent, the batch stays unacknowledged, so that the broker delivers it
     * again and the chunk is written and announced anew.
     */
    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*PersistenceService.*",
               messagePattern = ".*failed to persist batch, the queue delivers it again: Topic unavailable")
    void shouldNotCommitIfTopicSendFails() throws Exception {
        resources.put("topic", Collections.singletonList(mockBatchTopic));
        service = new PersistenceService("test-persistence", config, resources);

        SpyStreamingBatch<TickDataChunk> spyBatch = new SpyStreamingBatch<>(createTestBatch("run-123", 0, 99));
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(spyBatch)
            .thenThrow(new InterruptedException("Test shutdown"));
        when(mockStorage.writeChunkBatchStreaming(any()))
            .thenReturn(new StreamingWriteResult(
                StoragePath.of("runs/run-123/batch.pb"), "run-123", 0L, 99L, 100, 100, 4096L));
        doThrow(new RuntimeException("Topic unavailable"))
            .when(mockBatchTopic).send(any(BatchInfo.class));

        service.start();
        // The service counts the failure before it closes the batch, so the close is what to wait for
        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> spyBatch.closeCount == 1);

        assertEquals(0, spyBatch.commitCount);
        assertEquals(0, service.getMetrics().get("batches_written").longValue());
        assertEquals("BATCH_WRITE_FAILED", service.getErrors().get(0).errorType());
    }

    // ========== Wait After a Failed Batch ==========

    /** What a step of {@link #serve} hands the service, or what the service does with it. */
    private enum Step { FAILS, IS_WRITTEN, HOLDS_DUPLICATES, IS_EMPTY }

    private static final long DUPLICATE_TICK = 1_000_000L;

    /** The settings of the service with one of them set to another value. */
    private Config waiting(String setting, int milliseconds) {
        return ConfigFactory.parseMap(Map.of(setting, milliseconds)).withFallback(config);
    }

    private Config waiting(int retryBackoffMs, int maxRetryBackoffMs) {
        return waiting("retry-backoff-ms", retryBackoffMs)
            .withValue("max-retry-backoff-ms", ConfigValueFactory.fromAnyRef(maxRetryBackoffMs));
    }

    /**
     * Has the queue hand out one batch per step and the storage fail or write it as the step says;
     * after the last step the service ends.
     *
     * @param handedBack takes the time at which each batch was closed, in nanoseconds
     * @param asked      takes the time of each request for a batch, in nanoseconds
     */
    private void serve(List<Step> steps, List<Long> asked, List<Long> handedBack) throws Exception {
        Iterator<Step> next = steps.iterator();
        AtomicReference<Step> current = new AtomicReference<>();
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class))).thenAnswer(call -> {
            asked.add(System.nanoTime());
            if (!next.hasNext()) {
                throw new InterruptedException("Test shutdown");
            }
            Step step = next.next();
            current.set(step);
            List<TickDataChunk> chunks = switch (step) {
                case IS_EMPTY -> List.of();
                case HOLDS_DUPLICATES -> List.of(createChunk("sim-123", DUPLICATE_TICK));
                case FAILS, IS_WRITTEN -> List.of(createChunk("sim-123", 1));
            };
            return new SpyStreamingBatch<>(chunks) {
                @Override
                public void close() {
                    handedBack.add(System.nanoTime());
                }
            };
        });
        when(mockStorage.writeChunkBatchStreaming(any())).thenAnswer(call -> {
            if (current.get() == Step.FAILS) {
                throw new IOException("Storage unavailable");
            }
            return new StreamingWriteResult(StoragePath.of("batch.pb"), "sim-123", 1L, 1L, 1, 1, 1024L);
        });
    }

    private void runToTheEnd() {
        service.start();
        await().atMost(10, TimeUnit.SECONDS).until(() -> service.getCurrentState() == State.STOPPED);
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*PersistenceService.*", occurrences = 3,
               messagePattern = ".*failed to persist batch, the queue delivers it again: Storage unavailable")
    void afterAFailedBatchTheServiceWaitsTwiceAsLongWithEveryFurtherFailure() throws Exception {
        service = new PersistenceService("test-persistence", waiting(10, 1000), resources);
        List<Long> asked = new CopyOnWriteArrayList<>();
        List<Long> handedBack = new CopyOnWriteArrayList<>();
        // An empty batch is no success and leaves the wait as long as it was
        serve(List.of(Step.FAILS, Step.FAILS, Step.IS_EMPTY, Step.FAILS), asked, handedBack);

        runToTheEnd();

        assertThat(handedBack).hasSize(4);
        assertThat(asked).hasSize(5);
        assertWaited(handedBack.get(0), asked.get(1), 10);
        assertWaited(handedBack.get(1), asked.get(2), 20);
        assertWaited(handedBack.get(3), asked.get(4), 40);
    }

    /** The wait begins once the batch is handed back; how much longer it takes is up to the machine. */
    private static void assertWaited(long handedBack, long askedAgain, long milliseconds) {
        assertThat(askedAgain - handedBack).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(milliseconds));
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*PersistenceService.*", occurrences = 20,
               messagePattern = ".*failed to persist batch, the queue delivers it again: Storage unavailable")
    void theWaitDoesNotGrowBeyondItsLongest() throws Exception {
        service = new PersistenceService("test-persistence", waiting(1, 2), resources);

        // Doubled without a limit, the waits would add up to more than a quarter of an hour
        serve(Collections.nCopies(20, Step.FAILS), new ArrayList<>(), new ArrayList<>());
        runToTheEnd();

        assertEquals(20, service.getMetrics().get("batches_failed").longValue());
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*PersistenceService.*", occurrences = 20,
               messagePattern = ".*failed to persist batch, the queue delivers it again: Storage unavailable")
    void aBatchThatIsWrittenLetsTheWaitStartOver() throws Exception {
        service = new PersistenceService("test-persistence", waiting(1, Integer.MAX_VALUE), resources);

        // Doubled with every failure, the waits would add up to more than a quarter of an hour
        serve(repeated(20, Step.FAILS, Step.IS_WRITTEN), new ArrayList<>(), new ArrayList<>());
        runToTheEnd();

        assertEquals(20, service.getMetrics().get("batches_failed").longValue());
        assertEquals(20, service.getMetrics().get("batches_written").longValue());
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*PersistenceService.*", occurrences = 20,
               messagePattern = ".*failed to persist batch, the queue delivers it again: Storage unavailable")
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*PersistenceService.*", occurrences = 20,
               messagePattern = "Duplicate chunk detected: firstTick=1000000")
    void aBatchOfDuplicatesThatIsCommittedLetsTheWaitStartOver() throws Exception {
        resources.put("idempotency-tracker", Collections.singletonList(mockIdempotencyTracker));
        when(mockIdempotencyTracker.isProcessed(any())).thenAnswer(call -> call.getArgument(0).equals(DUPLICATE_TICK));
        service = new PersistenceService("test-persistence", waiting(1, Integer.MAX_VALUE), resources);

        serve(repeated(20, Step.FAILS, Step.HOLDS_DUPLICATES), new ArrayList<>(), new ArrayList<>());
        runToTheEnd();

        assertEquals(20, service.getMetrics().get("batches_failed").longValue());
    }

    private static List<Step> repeated(int times, Step... steps) {
        return Collections.nCopies(times, List.of(steps)).stream().flatMap(List::stream).toList();
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*PersistenceService.*",
               messagePattern = ".*failed to persist batch, the queue delivers it again: Storage unavailable")
    void aStopEndsTheWait() throws Exception {
        service = new PersistenceService("test-persistence", waiting(Integer.MAX_VALUE, Integer.MAX_VALUE), resources);
        List<Long> asked = new CopyOnWriteArrayList<>();
        List<Long> handedBack = new CopyOnWriteArrayList<>();
        serve(List.of(Step.FAILS, Step.IS_WRITTEN), asked, handedBack);
        service.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> handedBack.size() == 1);

        // A stop that has to force the thread logs a warning, which would fail this test
        service.stop();

        assertEquals(State.STOPPED, service.getCurrentState());
        assertThat(asked).as("no further batch is taken").hasSize(1);
    }

    // ========== Error Tracking Tests ==========

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*PersistenceService.*",
               messagePattern = ".*failed to persist batch, the queue delivers it again: .*")
    void testErrorTracking() throws Exception {
        service = new PersistenceService("test-persistence", config, resources);

        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
            .thenReturn(batchOf(createTestBatch("sim-123", 100, 102)))
            .thenThrow(new InterruptedException("Test shutdown"));
        when(mockStorage.writeChunkBatchStreaming(any()))
            .thenThrow(new IOException("Disk full"));

        service.start();

        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> !service.getErrors().isEmpty());

        assertEquals(1, service.getErrors().size());
        assertEquals("BATCH_WRITE_FAILED", service.getErrors().get(0).errorType());
        assertEquals("Streaming write failed", service.getErrors().get(0).message());
        assertEquals("Disk full", service.getErrors().get(0).details());

        service.clearErrors();
        assertEquals(0, service.getErrors().size());
    }

    // ========== Memory Estimate Tests ==========

    @Test
    void testMemoryEstimateReflectsStreaming() {
        service = new PersistenceService("test-persistence", config, resources);

        SimulationParameters params = new SimulationParameters(new int[] {400, 300}, 1, 5, 10, 1,
                new EstimateAssumptions(0.001, 1.0, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES);
        List<org.evochora.datapipeline.api.memory.MemoryEstimate> estimates = service.estimateWorstCaseMemory(params);

        assertEquals(1, estimates.size());
        var estimate = estimates.get(0);
        assertEquals("test-persistence", estimate.componentName());

        // Streaming: N × serialized chunk + 1 × deserialized chunk
        long serializedBytesPerChunk = params.estimateSerializedBytesPerChunk();
        long deserializedBytesPerChunk = params.estimateBytesPerChunk();
        long expected = 100L * serializedBytesPerChunk + deserializedBytesPerChunk;
        assertEquals(expected, estimate.estimatedBytes());

        // Verify it's less than the old N × deserialized chunk model
        long oldEstimate = 100L * deserializedBytesPerChunk;
        assertTrue(estimate.estimatedBytes() < oldEstimate,
            "Streaming estimate should be less than old batch estimate");
    }

    // ========== Helper Methods ==========

    private List<TickDataChunk> createTestBatch(String simulationRunId, long startTick, long endTick) {
        List<TickDataChunk> batch = new ArrayList<>();
        for (long tick = startTick; tick <= endTick; tick++) {
            batch.add(createChunk(simulationRunId, tick));
        }
        return batch;
    }

    private TickDataChunk createChunk(String simulationRunId, long firstTick) {
        TickData snapshot = TickData.newBuilder()
            .setSimulationRunId(simulationRunId)
            .setTickNumber(firstTick)
            .build();
        return TickDataChunk.newBuilder()
            .setSimulationRunId(simulationRunId)
            .setFirstTick(firstTick)
            .setLastTick(firstTick)
            .setTickCount(1)
            .setSnapshot(snapshot)
            .build();
    }

    private static <T> StreamingBatch<T> batchOf(List<T> items) {
        return new StreamingBatch<T>() {
            @Override public int size() { return items.size(); }
            @Override public Iterator<T> iterator() { return items.iterator(); }
            @Override public void commit() {}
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

    /**
     * A StreamingBatch that tracks commit and close calls for verification.
     */
    private static class SpyStreamingBatch<T> implements StreamingBatch<T> {
        private final List<T> items;
        // Written on the service's thread and read on the test's
        volatile int commitCount = 0;
        volatile int closeCount = 0;

        SpyStreamingBatch(List<T> items) {
            this.items = items;
        }

        @Override public int size() { return items.size(); }
        @Override public Iterator<T> iterator() { return items.iterator(); }
        @Override public void commit() { commitCount++; }
        @Override public void close() { closeCount++; }
    }
}
