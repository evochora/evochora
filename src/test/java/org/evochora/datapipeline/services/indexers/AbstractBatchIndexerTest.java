package org.evochora.datapipeline.services.indexers;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.TestMetadataHelper;
import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.database.IResourceSchemaAwareMetadataReader;
import org.evochora.datapipeline.api.resources.database.MetadataNotFoundException;
import org.evochora.datapipeline.api.resources.storage.CheckedConsumer;
import org.evochora.datapipeline.api.resources.storage.IResourceBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.resources.topics.TopicMessage;
import org.evochora.datapipeline.api.resources.IRetryTracker;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.resources.idempotency.InMemoryIdempotencyTracker;
import org.evochora.datapipeline.resources.queues.NullDeadLetterQueue;
import org.evochora.datapipeline.resources.retry.InMemoryRetryTracker;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.FailOnLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.stubbing.Answer;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigValueFactory;

/**
 * Unit tests for AbstractBatchIndexer.
 * <p>
 * Tests the core batch processing logic, ACK behavior, and error handling
 * using mocks (no real database, topic, or storage).
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
@AllowLog(level = LogLevel.WARN, loggerPattern = ".*AbstractBatchIndexerTest\\$StreamingTestBatchIndexer", messagePattern = "Run .* was written by .* and is read by .*")
class AbstractBatchIndexerTest {

    private IResourceTopicReader<BatchInfo, String> mockTopic;
    private IResourceBatchStorageRead mockStorage;
    private IResourceSchemaAwareMetadataReader mockMetadataReader;

    private StreamingTestBatchIndexer streamingIndexer;
    private List<TickDataChunk> streamingProcessedChunks;
    private AtomicInteger streamingCommitCount;
    private AtomicInteger streamingChunksAtFirstCommit;
    private Map<StoragePath, List<TickDataChunk>> storedChunks;

    @BeforeEach
    void setup() throws Exception {
        // Create mocks that implement both capability interfaces AND IResource
        // This simulates production where wrappers implement IResource via AbstractResource
        @SuppressWarnings("unchecked")
        IResourceTopicReader<BatchInfo, String> topicMock = mock(IResourceTopicReader.class);
        mockTopic = topicMock;
        lenient().when(mockTopic.getConsumerGroup()).thenReturn("test-group");
        mockStorage = mock(IResourceBatchStorageRead.class);
        mockMetadataReader = mock(IResourceSchemaAwareMetadataReader.class);

        streamingProcessedChunks = Collections.synchronizedList(new ArrayList<>());
        streamingCommitCount = new AtomicInteger(0);
        streamingChunksAtFirstCommit = new AtomicInteger(-1);
        storedChunks = new HashMap<>();

        // All tests use configured runIds — stub storage validation to pass
        lenient().when(mockStorage.findMetadataPath(any(String.class)))
            .thenReturn(Optional.of(StoragePath.of("runs/dummy/metadata.pb")));

        stubForEachChunk();
    }
    
    private void stubForEachChunk() throws Exception {
        lenient().doAnswer(invocation -> {
            StoragePath p = invocation.getArgument(0);
            CheckedConsumer<TickDataChunk> c = invocation.getArgument(2);
            for (TickDataChunk chunk : storedChunks.getOrDefault(p, List.of())) {
                c.accept(chunk);
            }
            return null;
        }).when(mockStorage).forEachChunk(any(), any(), any());
    }

    @org.junit.jupiter.api.AfterEach
    void cleanup() throws Exception {
        stopIfRunning(streamingIndexer);
    }

    private void stopIfRunning(AbstractBatchIndexer<?> idx) {
        if (idx != null
                && idx.getCurrentState() != org.evochora.datapipeline.api.services.IService.State.STOPPED
                && idx.getCurrentState() != org.evochora.datapipeline.api.services.IService.State.ERROR) {
            idx.stop();
            await().atMost(5, TimeUnit.SECONDS)
                .until(() -> idx.getCurrentState() == org.evochora.datapipeline.api.services.IService.State.STOPPED
                    || idx.getCurrentState() == org.evochora.datapipeline.api.services.IService.State.ERROR);
        }
    }
    
    // ========== Streaming Processing Tests ==========

    @Test
    void testStreamingAckAfterSuccessfulProcessing() throws Exception {
        // Given: 3 chunks, insert-batch-size=3 (exactly one commit during forEachChunk,
        // then completeBatch triggers ackCompletedBatches → ACK)
        String runId = "test-run-s01";
        SimulationMetadata metadata = createTestMetadata(runId);
        List<TickDataChunk> chunks = createTestChunks(runId, 0, 3);
        BatchInfo batchInfo = createBatchInfo(runId, "batch_s01.pb", 0, 2);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-s01", "test-consumer", "ack-s01");

        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(metadata);
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        storedChunks.put(StoragePath.of(batchInfo.getStoragePath()), chunks);

        // When
        streamingIndexer = createStreamingIndexer(runId, 3);
        streamingIndexer.start();

        // Then: ACK after all chunks committed
        await().atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> verify(mockTopic, times(1)).ack(message));

        assertEquals(3, streamingProcessedChunks.size(), "All 3 chunks should be processed");
        assertEquals(1, streamingCommitCount.get(), "Should have 1 commit");
    }

    @Test
    void testStreamingMultipleCommitsPerBatch() throws Exception {
        // Given: 7 chunks, insert-batch-size=3 (not a multiple!)
        // → 2 threshold commits (at chunks 3 and 6) + 1 timeout commit for the remainder (chunk 7)
        String runId = "test-run-s02";
        SimulationMetadata metadata = createTestMetadata(runId);
        List<TickDataChunk> chunks = createTestChunks(runId, 0, 7);
        BatchInfo batchInfo = createBatchInfo(runId, "batch_s02.pb", 0, 6);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-s02", "test-consumer", "ack-s02");

        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(metadata);
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        storedChunks.put(StoragePath.of(batchInfo.getStoragePath()), chunks);

        // When: flush-timeout-ms=200 so the remainder chunk commits quickly on timeout
        streamingIndexer = createStreamingIndexer(runId, 3, 200);
        streamingIndexer.start();

        // Then
        await().atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> verify(mockTopic, times(1)).ack(message));

        assertEquals(7, streamingProcessedChunks.size(), "All 7 chunks should be processed");
        assertEquals(3, streamingCommitCount.get(),
            "Should have 3 commits (at chunks 3, 6, and 7 via timeout)");
    }

    @Test
    void testStreamingCrossBatchAckOrder() throws Exception {
        // Given: batch1=5 chunks, batch2=4 chunks, insert-batch-size=3 (not a multiple of either!)
        // Commit #1 at chunk 3: first 3 of batch1 committed
        // Commit #2 at chunk 6: remaining 2 of batch1 + first 1 of batch2 → batch1 fully committed → ACK batch1
        // Commit #3 at chunk 9: remaining 3 of batch2 → batch2 fully committed → ACK batch2 after completeBatch
        String runId = "test-run-s03";
        SimulationMetadata metadata = createTestMetadata(runId);

        List<TickDataChunk> chunks1 = createTestChunks(runId, 0, 5);
        List<TickDataChunk> chunks2 = createTestChunks(runId, 5, 4);

        BatchInfo batch1 = createBatchInfo(runId, "batch_s03a.pb", 0, 4);
        BatchInfo batch2 = createBatchInfo(runId, "batch_s03b.pb", 5, 8);

        TopicMessage<BatchInfo, String> msg1 = new TopicMessage<>(
            batch1, System.currentTimeMillis(), "msg-s03a", "test-consumer", "ack-s03a");
        TopicMessage<BatchInfo, String> msg2 = new TopicMessage<>(
            batch2, System.currentTimeMillis(), "msg-s03b", "test-consumer", "ack-s03b");

        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(metadata);
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(msg1)
            .thenReturn(msg2)
            .thenAnswer(emptyPoll());
        storedChunks.put(StoragePath.of(batch1.getStoragePath()), chunks1);
        storedChunks.put(StoragePath.of(batch2.getStoragePath()), chunks2);

        // When
        streamingIndexer = createStreamingIndexer(runId, 3);
        streamingIndexer.start();

        // Then: Both batches ACKed
        await().atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> {
                verify(mockTopic, times(1)).ack(msg1);
                verify(mockTopic, times(1)).ack(msg2);
            });

        assertEquals(9, streamingProcessedChunks.size(), "All 9 chunks should be processed");
        assertEquals(3, streamingCommitCount.get(),
            "Should have 3 commits (cross-batch boundaries, non-multiple of batch sizes)");
    }

    @Test
    @AllowLog(level = LogLevel.WARN, messagePattern = "Batch .* could not be processed and is tried again.*")
    void testStreamingNoAckOnStorageReadError() throws Exception {
        // Given: forEachChunk fails with IOException
        String runId = "test-run-s04";
        SimulationMetadata metadata = createTestMetadata(runId);
        BatchInfo batchInfo = createBatchInfo(runId, "batch_s04.pb", 0, 2);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-s04", "test-consumer", "ack-s04");

        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(metadata);
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        doThrow(new IOException("Storage read failed"))
            .when(mockStorage).forEachChunk(eq(StoragePath.of(batchInfo.getStoragePath())), any(), any());

        // When
        streamingIndexer = createStreamingIndexer(runId, 3);
        streamingIndexer.start();

        // Then: Error tracked, no ACK, indexer continues
        await().atMost(3, TimeUnit.SECONDS)
            .until(() -> !streamingIndexer.getErrors().isEmpty());

        assertEquals("BATCH_PROCESSING_FAILED", streamingIndexer.getErrors().get(0).errorType());
        verify(mockTopic, never()).ack(any());
        assertEquals(0, streamingProcessedChunks.size(), "No chunks should be processed");
    }

    @Test
    @AllowLog(level = LogLevel.WARN, messagePattern = "Batch .* could not be processed and is tried again.*")
    void testStreamingNoAckOnProcessChunkError() throws Exception {
        // Given: processChunk throws on first chunk
        String runId = "test-run-s05";
        SimulationMetadata metadata = createTestMetadata(runId);
        List<TickDataChunk> chunks = createTestChunks(runId, 0, 3);
        BatchInfo batchInfo = createBatchInfo(runId, "batch_s05.pb", 0, 2);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-s05", "test-consumer", "ack-s05");

        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(metadata);
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        storedChunks.put(StoragePath.of(batchInfo.getStoragePath()), chunks);

        // When: processChunk error
        streamingIndexer = createStreamingIndexerWithError(runId, true, false);
        streamingIndexer.start();

        // Then
        await().atMost(3, TimeUnit.SECONDS)
            .until(() -> !streamingIndexer.getErrors().isEmpty());

        assertEquals("BATCH_PROCESSING_FAILED", streamingIndexer.getErrors().get(0).errorType());
        verify(mockTopic, never()).ack(any());
    }

    @Test
    @AllowLog(level = LogLevel.WARN, messagePattern = "Batch .* could not be processed and is tried again.*")
    @AllowLog(level = LogLevel.WARN, messagePattern = "Final streaming commit failed.*")
    void testStreamingNoAckOnCommitError() throws Exception {
        // Given: 3 chunks, insert-batch-size=3 → commit triggered after chunk 3 but fails
        String runId = "test-run-s06";
        SimulationMetadata metadata = createTestMetadata(runId);
        List<TickDataChunk> chunks = createTestChunks(runId, 0, 3);
        BatchInfo batchInfo = createBatchInfo(runId, "batch_s06.pb", 0, 2);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-s06", "test-consumer", "ack-s06");

        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(metadata);
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        storedChunks.put(StoragePath.of(batchInfo.getStoragePath()), chunks);

        // When: commit error (insert-batch-size=3 triggers commit after all 3 chunks processed)
        streamingIndexer = createStreamingIndexerWithError(runId, false, true);
        streamingIndexer.start();

        // Then
        await().atMost(3, TimeUnit.SECONDS)
            .until(() -> !streamingIndexer.getErrors().isEmpty());

        assertEquals("BATCH_PROCESSING_FAILED", streamingIndexer.getErrors().get(0).errorType());
        verify(mockTopic, never()).ack(any());
        assertEquals(3, streamingProcessedChunks.size(), "All 3 chunks processed before commit failed");
    }

    @Test
    void testStreamingTimeoutBasedCommit() throws Exception {
        // Given: 2 chunks, insert-batch-size=100 (never reached), flush-timeout-ms=100
        // No commit during processing → timeout triggers commit → ACK
        String runId = "test-run-s07";
        SimulationMetadata metadata = createTestMetadata(runId);
        List<TickDataChunk> chunks = createTestChunks(runId, 0, 2);
        BatchInfo batchInfo = createBatchInfo(runId, "batch_s07.pb", 0, 1);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-s07", "test-consumer", "ack-s07");

        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(metadata);
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        storedChunks.put(StoragePath.of(batchInfo.getStoragePath()), chunks);

        // When: insert-batch-size too large to trigger during processing, timeout will trigger
        streamingIndexer = createStreamingIndexer(runId, 100, 100);
        streamingIndexer.start();

        // Then: ACK after timeout-based commit
        await().atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> verify(mockTopic, times(1)).ack(message));

        assertEquals(2, streamingProcessedChunks.size(), "All 2 chunks should be processed");
        assertEquals(1, streamingCommitCount.get(), "Should have 1 timeout-triggered commit");
    }

    @Test
    void testStreamingTimeoutCommitBoundsPendingChunkAgeUnderSparseStream() throws Exception {
        // Given: one-chunk batches arriving every 50ms, insert-batch-size=100 (never reached),
        // flush-timeout-ms=300. The topic is never silent for 300ms while the stream flows.
        String runId = "test-run-s10";
        SimulationMetadata metadata = createTestMetadata(runId);
        int streamLength = 20;
        List<TopicMessage<BatchInfo, String>> messages = new ArrayList<>();
        for (int i = 0; i < streamLength; i++) {
            BatchInfo batchInfo = createBatchInfo(runId, "batch_s10_" + i + ".pb", i, i);
            storedChunks.put(StoragePath.of(batchInfo.getStoragePath()), createTestChunks(runId, i, 1));
            messages.add(new TopicMessage<>(batchInfo, System.currentTimeMillis(),
                "msg-s10-" + i, "test-consumer", "ack-s10-" + i));
        }
        AtomicInteger polls = new AtomicInteger(0);
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(metadata);
        when(mockTopic.poll(anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> {
            Thread.sleep(50);
            int index = polls.getAndIncrement();
            return index < streamLength ? messages.get(index) : null;
        });

        // When
        streamingIndexer = createStreamingIndexer(runId, 100, 300);
        streamingIndexer.start();

        // Then: the first commit happens while the stream is still flowing, because the
        // oldest pending chunk reaches the flush timeout long before the stream ends
        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> streamingCommitCount.get() >= 1);
        int chunksAtFirstCommit = streamingChunksAtFirstCommit.get();
        assertTrue(chunksAtFirstCommit < streamLength,
            "First commit must not wait for the stream to end (chunks at first commit: "
                + chunksAtFirstCommit + " of " + streamLength + ")");
    }

    @Test
    void testStreamingMetricsTracking() throws Exception {
        // Given: 2 batches × 3 chunks each, insert-batch-size=3
        String runId = "test-run-s08";
        SimulationMetadata metadata = createTestMetadata(runId);

        List<TickDataChunk> chunks1 = createTestChunks(runId, 0, 3);
        List<TickDataChunk> chunks2 = createTestChunks(runId, 3, 3);

        BatchInfo batch1 = createBatchInfo(runId, "batch_s08a.pb", 0, 2);
        BatchInfo batch2 = createBatchInfo(runId, "batch_s08b.pb", 3, 5);

        TopicMessage<BatchInfo, String> msg1 = new TopicMessage<>(
            batch1, System.currentTimeMillis(), "msg-s08a", "test-consumer", "ack-s08a");
        TopicMessage<BatchInfo, String> msg2 = new TopicMessage<>(
            batch2, System.currentTimeMillis(), "msg-s08b", "test-consumer", "ack-s08b");

        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(metadata);
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(msg1)
            .thenReturn(msg2)
            .thenAnswer(emptyPoll());
        storedChunks.put(StoragePath.of(batch1.getStoragePath()), chunks1);
        storedChunks.put(StoragePath.of(batch2.getStoragePath()), chunks2);

        // When
        streamingIndexer = createStreamingIndexer(runId, 3);
        streamingIndexer.start();

        // Then: Metrics track both batches
        await().atMost(5, TimeUnit.SECONDS)
            .untilAsserted(() -> {
                Map<String, Number> metrics = streamingIndexer.getMetrics();
                assertEquals(2, metrics.get("batches_processed").intValue(),
                    "Should track 2 batches");
                assertEquals(6, metrics.get("ticks_processed").intValue(),
                    "Should track 6 ticks total");
            });
    }

    // ========== readAndProcessChunks Override Test ==========

    @Test
    void testStreamingReadAndProcessChunks_OverrideDispatchesToSubclass() throws Exception {
        // Verify that a subclass can override readAndProcessChunks to bypass
        // the default forEachChunk path (e.g., EnvironmentIndexer's raw-byte path).
        // Uses direct reflection invocation to avoid lifecycle overhead.
        String runId = "test-run-override";
        List<TickDataChunk> chunks = createTestChunks(runId, 0, 3);

        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 100
            flush-timeout-ms = 5000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId));

        Map<String, IResource> resources = new java.util.HashMap<>();
        resources.put("storage", mockStorage);
        resources.put("topic", mockTopic);
        resources.put("metadata", mockMetadataReader);

        AtomicInteger customReadCount = new AtomicInteger(0);

        StreamingTestBatchIndexer customIndexer = new StreamingTestBatchIndexer(
                "test-override-indexer", config, TestBindings.of(resources), false, false) {
            @Override
            protected void readAndProcessChunks(StoragePath path, String batchId) throws Exception {
                customReadCount.incrementAndGet();
                for (TickDataChunk chunk : chunks) {
                    processChunk(chunk);
                    onChunkStreamed(batchId, chunk.getTickCount());
                }
            }
        };

        // Register batch in tracker (required for onChunkStreamed)
        java.lang.reflect.Field trackerField =
            AbstractBatchIndexer.class.getDeclaredField("streamingTracker");
        trackerField.setAccessible(true);
        Object tracker = trackerField.get(customIndexer);
        java.lang.reflect.Method registerMethod = tracker.getClass()
            .getDeclaredMethod("registerBatch", String.class,
                org.evochora.datapipeline.api.resources.topics.TopicMessage.class);
        registerMethod.setAccessible(true);
        registerMethod.invoke(tracker, "batch-override",
            mock(org.evochora.datapipeline.api.resources.topics.TopicMessage.class));

        // Invoke readAndProcessChunks directly
        java.lang.reflect.Method method = AbstractBatchIndexer.class.getDeclaredMethod(
            "readAndProcessChunks", StoragePath.class, String.class);
        method.setAccessible(true);
        method.invoke(customIndexer, StoragePath.of("batch_override.pb"), "batch-override");

        // Override was called (not the default forEachChunk path)
        assertEquals(1, customReadCount.get(), "Custom readAndProcessChunks should be called");
        assertEquals(3, streamingProcessedChunks.size(), "All 3 chunks should be processed");

        // forEachChunk was NOT called (override bypassed it)
        verify(mockStorage, never()).forEachChunk(any(), any(), any());
    }

    // ========== Pause and Resume ==========

    /**
     * A paused indexer first commits what is pending and acknowledges the batches finished with
     * it, so that it holds no unacknowledged batch; it then fetches no batch until it is resumed.
     */
    @Test
    void aPausedIndexerHoldsNoBatchAndProcessesTheNextOnlyAfterTheResume() throws Exception {
        String runId = "test-run-p01";
        BatchInfo beforeBatch = createBatchInfo(runId, "batch_p01a.pb", 0, 0);
        BatchInfo duringBatch = createBatchInfo(runId, "batch_p01b.pb", 1, 3);
        TopicMessage<BatchInfo, String> before = new TopicMessage<>(
            beforeBatch, System.currentTimeMillis(), "msg-p01a", "test-consumer", "ack-p01a");
        TopicMessage<BatchInfo, String> during = new TopicMessage<>(
            duringBatch, System.currentTimeMillis(), "msg-p01b", "test-consumer", "ack-p01b");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        // One chunk stays pending: insert-batch-size 3 is not reached, flush-timeout-ms not either
        storedChunks.put(StoragePath.of(beforeBatch.getStoragePath()), createTestChunks(runId, 0, 1));
        storedChunks.put(StoragePath.of(duringBatch.getStoragePath()), createTestChunks(runId, 1, 3));
        java.util.concurrent.atomic.AtomicBoolean published = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean handedOut = new java.util.concurrent.atomic.AtomicBoolean();
        Answer<Object> empty = emptyPoll();
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(before)
            .thenAnswer(invocation -> published.get() && handedOut.compareAndSet(false, true)
                ? during : empty.answer(invocation));

        streamingIndexer = createStreamingIndexer(runId, 3);
        streamingIndexer.start();
        await().atMost(3, TimeUnit.SECONDS).until(() -> streamingProcessedChunks.size() == 1);

        streamingIndexer.pause();

        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> verify(mockTopic).ack(before));
        published.set(true);
        await().pollInterval(10, TimeUnit.MILLISECONDS)
            .during(300, TimeUnit.MILLISECONDS)
            .atMost(2, TimeUnit.SECONDS)
            .untilAsserted(() -> assertFalse(handedOut.get(), "the paused indexer fetched a batch"));

        streamingIndexer.resume();

        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> verify(mockTopic).ack(during));
        assertEquals(4, streamingProcessedChunks.size());
    }

    // ========== Batches Delivered Again ==========

    /**
     * A batch delivered again after it had been processed is acknowledged without reading the
     * storage, and is reported and counted.
     */
    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "Batch 0-2 was delivered again after it had been processed and is skipped")
    void aBatchDeliveredAgainAfterItWasProcessedIsSkippedAndReported() throws Exception {
        String runId = "test-run-d01";
        BatchInfo batchInfo = createBatchInfo(runId, "batch_d01.pb", 0, 2);
        TopicMessage<BatchInfo, String> first = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-d01", "test-consumer", "ack-d01");
        TopicMessage<BatchInfo, String> again = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-d01", "test-consumer", "ack-d01-again");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(first)
            .thenReturn(again)
            .thenAnswer(emptyPoll());
        storedChunks.put(StoragePath.of(batchInfo.getStoragePath()), createTestChunks(runId, 0, 3));

        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 3
            flush-timeout-ms = 5000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId));
        Map<String, IResource> resources = new HashMap<>();
        resources.put("storage", mockStorage);
        resources.put("topic", mockTopic);
        resources.put("metadata", mockMetadataReader);
        resources.put("idempotency-tracker", new InMemoryIdempotencyTracker<String>("index-idempotency",
            ConfigFactory.parseString("max-keys = 100, initial-capacity = 100")));
        streamingIndexer = new StreamingTestBatchIndexer("test-streaming-indexer", config, TestBindings.of(resources), false, false);
        streamingIndexer.start();

        // A message equals another of the same message ID: both deliveries are acknowledged
        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> {
            verify(mockTopic, times(2)).ack(again);
            assertEquals(1L, streamingIndexer.getMetrics().get("batches_duplicate").longValue());
        });
        verify(mockStorage, times(1)).forEachChunk(any(), any(), any());
        assertEquals("DUPLICATE_BATCH", streamingIndexer.getErrors().get(0).errorType());
    }

    /**
     * A batch announced again by a new message, as a continued run announces the batch it writes
     * once more, is no delivery repeated: it is processed again and acknowledged, and nothing is
     * reported.
     */
    @Test
    void aBatchAnnouncedAgainByANewMessageIsProcessedAgainAndNotReported() throws Exception {
        String runId = "test-run-d02";
        BatchInfo batchInfo = createBatchInfo(runId, "batch_d02.pb", 0, 2);
        TopicMessage<BatchInfo, String> first = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-d02-first", "test-consumer", "ack-d02-first");
        TopicMessage<BatchInfo, String> second = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-d02-second", "test-consumer", "ack-d02-second");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(first)
            .thenReturn(second)
            .thenAnswer(emptyPoll());
        storedChunks.put(StoragePath.of(batchInfo.getStoragePath()), createTestChunks(runId, 0, 3));

        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 3
            flush-timeout-ms = 5000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId));
        Map<String, IResource> resources = new HashMap<>();
        resources.put("storage", mockStorage);
        resources.put("topic", mockTopic);
        resources.put("metadata", mockMetadataReader);
        resources.put("idempotency-tracker", new InMemoryIdempotencyTracker<String>("index-idempotency",
            ConfigFactory.parseString("max-keys = 100, initial-capacity = 100")));
        streamingIndexer = new StreamingTestBatchIndexer("test-streaming-indexer", config, TestBindings.of(resources), false, false);
        streamingIndexer.start();

        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> {
            verify(mockTopic).ack(first);
            verify(mockTopic).ack(second);
        });
        verify(mockStorage, times(2)).forEachChunk(any(), any(), any());
        assertEquals(0L, streamingIndexer.getMetrics().get("batches_duplicate").longValue());
        assertTrue(streamingIndexer.getErrors().isEmpty(), "a batch announced again is no error");
    }

    /**
     * Two messages that announce the same batch are told apart while both are in work: when the
     * second one fails, the first one, whose chunks are committed, is still acknowledged, and the
     * second one is handed back.
     */
    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "Batch 0-2 could not be processed and is tried again; .*")
    void aFailedSecondAnnouncementOfABatchLeavesTheFirstOneToBeAcknowledged() throws Exception {
        String runId = "test-run-d03";
        BatchInfo batchInfo = createBatchInfo(runId, "batch_d03.pb", 0, 2);
        TopicMessage<BatchInfo, String> first = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-d03-first", "test-consumer", "ack-d03-first");
        TopicMessage<BatchInfo, String> second = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-d03-second", "test-consumer", "ack-d03-second");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(first)
            .thenReturn(second)
            .thenAnswer(emptyPoll());
        storedChunks.put(StoragePath.of(batchInfo.getStoragePath()), createTestChunks(runId, 0, 3));
        AtomicInteger reads = new AtomicInteger();
        lenient().doAnswer(invocation -> {
            if (reads.incrementAndGet() == 2) {
                throw new IOException("Storage read failed");
            }
            CheckedConsumer<TickDataChunk> c = invocation.getArgument(2);
            for (TickDataChunk chunk : storedChunks.get(invocation.<StoragePath>getArgument(0))) {
                c.accept(chunk);
            }
            return null;
        }).when(mockStorage).forEachChunk(any(), any(), any());

        // More chunks fit one commit than the batch holds, so the first message is still
        // unacknowledged when the second one arrives
        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 10
            flush-timeout-ms = 5000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId));
        Map<String, IResource> resources = new HashMap<>();
        resources.put("storage", mockStorage);
        resources.put("topic", mockTopic);
        resources.put("metadata", mockMetadataReader);
        streamingIndexer = new StreamingTestBatchIndexer("test-streaming-indexer", config, TestBindings.of(resources), false, false);
        streamingIndexer.start();

        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> {
            verify(mockTopic).ack(first);
            verify(mockTopic).release(second);
        });
        verify(mockTopic, never()).ack(second);
    }

    // ========== Failed Batches: Retry Count and Dead Letter Queue ==========

    /**
     * With a retry tracker, the first failure of a batch is one warning with a recorded error,
     * and the second failure of the same batch is neither; the batch is never acknowledged. The
     * warning names the batch by its ticks and holds only the outermost message of the cause; the
     * recorded error holds the storage path and the whole chain.
     */
    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "Batch 1700000-1790000 could not be processed and is tried again; until then it is missing in the index: Storage read failed")
    void aFailingBatchIsReportedAtItsFirstFailureOnlyAndNotAcknowledged() throws Exception {
        String runId = "test-run-r01";
        BatchInfo batchInfo = createBatchInfo(runId, "batch_r01.pb", 1700000, 1790000);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-r01", "test-consumer", "ack-r01");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        doThrow(new IOException("Storage read failed", new IOException("/data/run/batch_r01.pb: no such file")))
            .when(mockStorage).forEachChunk(eq(StoragePath.of(batchInfo.getStoragePath())), any(), any());
        IRetryTracker tracker = newRetryTracker();

        streamingIndexer = createRetryingIndexer(runId, tracker, null, 3);
        streamingIndexer.start();

        await().atMost(3, TimeUnit.SECONDS)
            .until(() -> tracker.getRetryCount("test-group:batch_r01.pb") == 2);
        assertEquals(1, streamingIndexer.getErrors().size(), "only the first failure is recorded");
        assertEquals("BATCH_PROCESSING_FAILED", streamingIndexer.getErrors().get(0).errorType());
        assertEquals("BatchId: batch_r01.pb, Error: Storage read failed; caused by: /data/run/batch_r01.pb: no such file",
            streamingIndexer.getErrors().get(0).details());
        verify(mockTopic, never()).ack(any());
    }

    /**
     * A batch that succeeds after it had failed says so at INFO, is acknowledged, and leaves no
     * count behind.
     */
    @Test
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "Batch 0-2 could not be processed and is tried again; .*")
    @ExpectLog(level = LogLevel.INFO, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "Batch 0-2 was processed after 1 failed attempts")
    void aBatchThatSucceedsAfterAFailureIsReportedAndAcknowledged() throws Exception {
        String runId = "test-run-r02";
        BatchInfo batchInfo = createBatchInfo(runId, "batch_r02.pb", 0, 2);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-r02", "test-consumer", "ack-r02");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        storedChunks.put(StoragePath.of(batchInfo.getStoragePath()), createTestChunks(runId, 0, 3));
        AtomicInteger reads = new AtomicInteger();
        lenient().doAnswer(invocation -> {
            if (reads.incrementAndGet() == 1) {
                throw new IOException("Storage read failed");
            }
            CheckedConsumer<TickDataChunk> c = invocation.getArgument(2);
            for (TickDataChunk chunk : storedChunks.get(invocation.<StoragePath>getArgument(0))) {
                c.accept(chunk);
            }
            return null;
        }).when(mockStorage).forEachChunk(any(), any(), any());
        IRetryTracker tracker = newRetryTracker();

        streamingIndexer = createRetryingIndexer(runId, tracker, null, 3);
        streamingIndexer.start();

        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> {
            verify(mockTopic, times(1)).ack(message);
            assertEquals(0, tracker.getRetryCount("test-group:batch_r02.pb"), "the count is cleared");
        });
    }

    private static final String SETTINGS_WITHOUT_MAX_RETRIES = """
        metadata-poll-interval-ms = 100, metadata-max-poll-duration-ms = 5000
        insert-batch-size = 3, flush-timeout-ms = 5000
        poll-interval-ms = 1000, max-poll-duration-ms = 300000, shutdown-timeout = 5
        """;

    /** Builds an indexer that uses every component whose port is bound. */
    private StreamingTestBatchIndexer indexerWith(String settings, Map<String, IResource> optionalPorts) {
        Map<String, IResource> resources = new HashMap<>(optionalPorts);
        resources.put("storage", mockStorage);
        resources.put("topic", mockTopic);
        resources.put("metadata", mockMetadataReader);
        return new StreamingTestBatchIndexer("settings-and-ports", ConfigFactory.parseString(settings),
            TestBindings.of(resources), false, false);
    }

    private static IResource newDeadLetterQueue() {
        return new NullDeadLetterQueue<BatchInfo>("dlq", ConfigFactory.empty());
    }

    @Test
    void aDeadLetterQueueWithoutMaxRetriesIsAFaultOfTheConfiguration() {
        assertThatThrownBy(() -> indexerWith(SETTINGS_WITHOUT_MAX_RETRIES,
                Map.of("dlq", newDeadLetterQueue(), "retry-tracker", newRetryTracker())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'resources.dlq' needs setting 'max-retries', which is missing");
    }

    @Test
    void maxRetriesWithoutADeadLetterQueueIsAFaultOfTheConfiguration() {
        assertThatThrownBy(() -> indexerWith(SETTINGS_WITHOUT_MAX_RETRIES + "max-retries = 3",
                Map.of("retry-tracker", newRetryTracker())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'max-retries' needs setting 'resources.dlq', which is missing");
    }

    /** Without a retry tracker nobody counts the failures of a batch, so a dead letter queue would never be used. */
    @Test
    void aDeadLetterQueueWithoutARetryTrackerIsAFaultOfTheConfiguration() {
        assertThatThrownBy(() -> indexerWith(SETTINGS_WITHOUT_MAX_RETRIES + "max-retries = 3",
                Map.of("dlq", newDeadLetterQueue())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'resources.dlq' needs setting 'resources.retry-tracker', which is missing");
    }

    /**
     * With {@code max-retries = 0} a batch is not tried again: it is moved to the dead letter queue
     * at its first failure and never released.
     */
    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "Moved batch 0-2 to the dead letter queue after 1 failed attempts: Storage read failed")
    void withMaxRetriesOfZeroABatchIsMovedAtItsFirstFailure() throws Exception {
        String runId = "test-run-r08";
        BatchInfo batchInfo = createBatchInfo(runId, "batch_r08.pb", 0, 2);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-r08", "test-consumer", "ack-r08");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        doThrow(new IOException("Storage read failed"))
            .when(mockStorage).forEachChunk(eq(StoragePath.of(batchInfo.getStoragePath())), any(), any());
        NullDeadLetterQueue<BatchInfo> dlq = new NullDeadLetterQueue<>("indexer-dlq", ConfigFactory.empty());

        streamingIndexer = createRetryingIndexer(runId, newRetryTracker(), dlq, 0);
        streamingIndexer.start();

        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> {
            verify(mockTopic, times(1)).ack(message);
            assertEquals(1L, streamingIndexer.getMetrics().get("batches_moved_to_dlq").longValue());
        });
        assertEquals(1L, dlq.getMetrics().get("total_messages_received").longValue());
        verify(mockTopic, never()).release(message);
        // The batch is not tried again, so nothing says it is: the move is the only report
        assertEquals(List.of("BATCH_MOVED_TO_DLQ"),
            streamingIndexer.getErrors().stream().map(error -> error.errorType()).toList());
    }

    /**
     * A stop that breaks off the handling of a batch is not a failure of the batch: it is not
     * counted, not reported and, with {@code max-retries = 0}, not moved to the dead letter queue.
     */
    @Test
    void aStopThatBreaksOffTheHandlingOfABatchIsNotAFailureOfTheBatch() throws Exception {
        String runId = "test-run-r09";
        BatchInfo batchInfo = createBatchInfo(runId, "batch_r09.pb", 0, 2);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-r09", "test-consumer", "ack-r09");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        when(mockTopic.poll(anyLong(), any(TimeUnit.class))).thenReturn(message).thenAnswer(emptyPoll());
        java.util.concurrent.CountDownLatch reading = new java.util.concurrent.CountDownLatch(1);
        // A read that an interrupt breaks off the way it breaks off a read from a channel
        doAnswer(invocation -> {
            reading.countDown();
            try {
                new java.util.concurrent.CountDownLatch(1).await();
            } catch (InterruptedException e) {
                throw new java.nio.channels.ClosedByInterruptException();
            }
            return null;
        }).when(mockStorage).forEachChunk(eq(StoragePath.of(batchInfo.getStoragePath())), any(), any());
        IRetryTracker tracker = newRetryTracker();
        NullDeadLetterQueue<BatchInfo> dlq = new NullDeadLetterQueue<>("indexer-dlq", ConfigFactory.empty());

        streamingIndexer = createRetryingIndexer(runId, tracker, dlq, 0);
        streamingIndexer.start();
        assertTrue(reading.await(3, TimeUnit.SECONDS));
        streamingIndexer.stop();

        assertEquals(0L, dlq.getMetrics().get("total_messages_received").longValue(), "nothing is moved");
        verify(mockTopic, never()).ack(message);
        assertEquals(0, tracker.getRetryCount("test-group:batch_r09.pb"), "the stop is not counted");
        assertEquals(0, streamingIndexer.getErrors().size());
    }

    /**
     * With a dead letter queue bound, a batch that has failed more than {@code maxRetries} times
     * is moved there and acknowledged. The move is one warning, said when it is done, and one
     * recorded error with the storage path and the whole cause chain.
     */
    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "Batch 0-2 could not be processed and is tried again; .*")
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "Moved batch 0-2 to the dead letter queue after 2 failed attempts: Storage read failed")
    void aBatchThatFailedMoreThanMaxRetriesTimesIsMovedAndAcknowledged() throws Exception {
        String runId = "test-run-r03";
        BatchInfo batchInfo = createBatchInfo(runId, "batch_r03.pb", 0, 2);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-r03", "test-consumer", "ack-r03");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        doThrow(new IOException("Storage read failed", new IOException("/data/run/batch_r03.pb: no such file")))
            .when(mockStorage).forEachChunk(eq(StoragePath.of(batchInfo.getStoragePath())), any(), any());
        NullDeadLetterQueue<BatchInfo> dlq = new NullDeadLetterQueue<>("indexer-dlq", ConfigFactory.empty());

        streamingIndexer = createRetryingIndexer(runId, newRetryTracker(), dlq, 1);
        streamingIndexer.start();

        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> {
            verify(mockTopic, times(1)).ack(message);
            assertEquals(1L, streamingIndexer.getMetrics().get("batches_moved_to_dlq").longValue());
            assertEquals(2, streamingIndexer.getErrors().size());
        });
        assertEquals(1L, dlq.getMetrics().get("total_messages_received").longValue());
        assertEquals("BATCH_MOVED_TO_DLQ", streamingIndexer.getErrors().get(1).errorType());
        assertEquals("BatchId: batch_r03.pb, Failures: 2, Error: Storage read failed; caused by: /data/run/batch_r03.pb: no such file",
            streamingIndexer.getErrors().get(1).details());
        // Released after the first failure only: the moved batch is acknowledged, not released
        verify(mockTopic, times(1)).release(message);
    }

    /**
     * A retry tracker that cannot count a failure is reported, and the failure is treated as one
     * without a tracker: a warning for the batch at every attempt, and never a move to the dead
     * letter queue on a count nobody made.
     */
    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "The retry tracker could not count the failure of batch 0-2: tracker down", occurrences = 2)
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "Batch 0-2 could not be processed and is tried again; until then it is missing in the index: Storage read failed", occurrences = 2)
    void aFailureTheRetryTrackerCannotCountIsReportedAtEveryAttemptAndNeverMoved() throws Exception {
        String runId = "test-run-r07";
        BatchInfo batchInfo = createBatchInfo(runId, "batch_r07.pb", 0, 2);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-r07", "test-consumer", "ack-r07");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        doThrow(new IOException("Storage read failed"))
            .when(mockStorage).forEachChunk(eq(StoragePath.of(batchInfo.getStoragePath())), any(), any());
        IRetryTracker tracker = mock(IRetryTracker.class);
        when(tracker.incrementAndGetRetryCount(any())).thenThrow(new IllegalStateException("tracker down"));
        NullDeadLetterQueue<BatchInfo> dlq = new NullDeadLetterQueue<>("indexer-dlq", ConfigFactory.empty());

        // max-retries = 0 moves a counted batch at its first failure; an uncounted one stays
        streamingIndexer = createRetryingIndexer(runId, tracker, dlq, 0);
        streamingIndexer.start();

        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> verify(mockTopic, times(2)).release(message));
        assertEquals(List.of("RETRY_TRACKING_FAILED", "BATCH_PROCESSING_FAILED", "RETRY_TRACKING_FAILED", "BATCH_PROCESSING_FAILED"),
            streamingIndexer.getErrors().stream().map(e -> e.errorType()).toList());
        assertEquals(0L, dlq.getMetrics().get("total_messages_received").longValue());
        verify(mockTopic, never()).ack(any());
    }

    /**
     * A processed batch whose count the retry tracker cannot read is acknowledged; the tracker's
     * failure is reported, and the line that names the earlier failures is left out.
     */
    @Test
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "The retry tracker could not read the count of batch 0-2: tracker down")
    void aCountTheRetryTrackerCannotReadIsReportedAndTheBatchAcknowledged() throws Exception {
        String runId = "test-run-r08";
        BatchInfo batchInfo = createBatchInfo(runId, "batch_r08.pb", 0, 2);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-r08", "test-consumer", "ack-r08");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        storedChunks.put(StoragePath.of(batchInfo.getStoragePath()), createTestChunks(runId, 0, 3));
        IRetryTracker tracker = mock(IRetryTracker.class);
        when(tracker.getRetryCount(any())).thenThrow(new IllegalStateException("tracker down"));

        streamingIndexer = createRetryingIndexer(runId, tracker, null, 3);
        streamingIndexer.start();

        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> {
            verify(mockTopic, times(1)).ack(message);
            assertEquals(1, streamingIndexer.getErrors().size());
        });
        assertEquals("RETRY_TRACKING_FAILED", streamingIndexer.getErrors().get(0).errorType());
        verify(tracker, never()).resetRetryCount(any());
    }

    /**
     * A count the retry tracker cannot clear is reported; the batch is acknowledged all the same.
     */
    @Test
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.INFO, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "Batch 0-2 was processed after 1 failed attempts")
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "The retry tracker could not clear the count of batch 0-2: tracker down")
    void aCountTheRetryTrackerCannotClearIsReportedAndTheBatchAcknowledged() throws Exception {
        String runId = "test-run-r09";
        BatchInfo batchInfo = createBatchInfo(runId, "batch_r09.pb", 0, 2);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-r09", "test-consumer", "ack-r09");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        storedChunks.put(StoragePath.of(batchInfo.getStoragePath()), createTestChunks(runId, 0, 3));
        IRetryTracker tracker = mock(IRetryTracker.class);
        when(tracker.getRetryCount(any())).thenReturn(1);
        doThrow(new IllegalStateException("tracker down")).when(tracker).resetRetryCount(any());

        streamingIndexer = createRetryingIndexer(runId, tracker, null, 3);
        streamingIndexer.start();

        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> {
            verify(mockTopic, times(1)).ack(message);
            assertEquals(1, streamingIndexer.getErrors().size());
        });
        assertEquals("RETRY_TRACKING_FAILED", streamingIndexer.getErrors().get(0).errorType());
    }

    /**
     * A failed batch is released only after the pending chunks are committed and the batches
     * finished with them are acknowledged, so that the topic hands out again only what failed.
     */
    @Test
    @AllowLog(level = LogLevel.WARN, messagePattern = "Batch .* could not be processed and is tried again.*")
    void aFailedBatchIsReleasedAfterTheFinishedBatchesAreAcknowledged() throws Exception {
        String runId = "test-run-r05";
        BatchInfo finishedBatch = createBatchInfo(runId, "batch_r05a.pb", 0, 0);
        BatchInfo failedBatch = createBatchInfo(runId, "batch_r05b.pb", 1, 1);
        TopicMessage<BatchInfo, String> finished = new TopicMessage<>(
            finishedBatch, System.currentTimeMillis(), "msg-r05a", "test-consumer", "ack-r05a");
        TopicMessage<BatchInfo, String> failed = new TopicMessage<>(
            failedBatch, System.currentTimeMillis(), "msg-r05b", "test-consumer", "ack-r05b");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(finished)
            .thenReturn(failed)
            .thenAnswer(emptyPoll());
        // One chunk stays pending: insert-batch-size 3 is not reached, flush-timeout-ms not either
        storedChunks.put(StoragePath.of(finishedBatch.getStoragePath()), createTestChunks(runId, 0, 1));
        doThrow(new IOException("Storage read failed"))
            .when(mockStorage).forEachChunk(eq(StoragePath.of(failedBatch.getStoragePath())), any(), any());

        streamingIndexer = createStreamingIndexer(runId, 3);
        streamingIndexer.start();

        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> verify(mockTopic).release(failed));
        InOrder order = inOrder(mockTopic);
        order.verify(mockTopic).ack(finished);
        order.verify(mockTopic).release(failed);
        verify(mockTopic, never()).ack(failed);
        assertEquals(1, streamingCommitCount.get(), "the pending chunk is committed before the release");
    }

    /** An indexer waits for the metadata of its run for as long as its settings say, and then ends in ERROR. */
    @Test
    @ExpectLog(level = LogLevel.ERROR, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "Indexing timeout for run: test-run-m01")
    @ExpectLog(level = LogLevel.ERROR, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "StreamingTestBatchIndexer stopped with ERROR")
    void anIndexerWhoseRunGetsNoMetadataEndsWhenTheWaitOfItsSettingsIsOver() throws Exception {
        when(mockMetadataReader.getMetadata("test-run-m01")).thenThrow(new MetadataNotFoundException("test-induced absence"));
        streamingIndexer = createStreamingIndexer(ConfigFactory.parseString("""
            run-id = "test-run-m01"
            metadata-poll-interval-ms = 1
            metadata-max-poll-duration-ms = 0
            insert-batch-size = 3
            flush-timeout-ms = 5000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """));

        streamingIndexer.start();

        await().atMost(3, TimeUnit.SECONDS)
            .until(() -> streamingIndexer.getCurrentState() == IService.State.ERROR);
        assertTrue(streamingIndexer.getErrors().get(0).message()
            .endsWith("Metadata not indexed within 0ms for run: test-run-m01"), streamingIndexer.getErrors().toString());
    }

    /**
     * A batch that can be neither indexed nor moved ends the indexer in ERROR, unacknowledged.
     */
    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "Batch 0-2 could not be processed and is tried again; .*")
    @ExpectLog(level = LogLevel.ERROR, loggerPattern = ".*StreamingTestBatchIndexer",
        messagePattern = "StreamingTestBatchIndexer stopped with ERROR")
    void aMoveTheDeadLetterQueueRefusesEndsTheIndexerInError() throws Exception {
        String runId = "test-run-r04";
        BatchInfo batchInfo = createBatchInfo(runId, "batch_r04.pb", 0, 2);
        TopicMessage<BatchInfo, String> message = new TopicMessage<>(
            batchInfo, System.currentTimeMillis(), "msg-r04", "test-consumer", "ack-r04");
        lenient().when(mockMetadataReader.getMetadata(runId)).thenReturn(createTestMetadata(runId));
        when(mockTopic.poll(anyLong(), any(TimeUnit.class)))
            .thenReturn(message)
            .thenReturn(message)
            .thenAnswer(emptyPoll());
        doThrow(new IOException("Storage read failed"))
            .when(mockStorage).forEachChunk(eq(StoragePath.of(batchInfo.getStoragePath())), any(), any());
        @SuppressWarnings("unchecked")
        IDeadLetterQueueResource<BatchInfo> dlq = mock(IDeadLetterQueueResource.class);
        doThrow(new IllegalStateException("dead letter queue refused")).when(dlq).put(any());

        streamingIndexer = createRetryingIndexer(runId, newRetryTracker(), dlq, 1);
        streamingIndexer.start();

        await().atMost(3, TimeUnit.SECONDS)
            .until(() -> streamingIndexer.getCurrentState() == IService.State.ERROR);
        verify(mockTopic, never()).ack(any());
        assertFalse(streamingIndexer.isHealthy());
    }

    // ========== Shutdown Tests ==========

    @Test
    void aStopDoesNotInterruptTheIndexerWhileItPreparesItsTables() throws Exception {
        Config config = ConfigFactory.parseString("""
            run-id = "test-run-tables"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 5
            flush-timeout-ms = 5000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """);
        Map<String, IResource> resources = new HashMap<>();
        resources.put("storage", mockStorage);
        resources.put("topic", mockTopic);
        resources.put("metadata", mockMetadataReader);
        CountDownLatch tablesEntered = new CountDownLatch(1);
        CountDownLatch tablesReleased = new CountDownLatch(1);
        AtomicReference<String> duringTables = new AtomicReference<>();
        streamingIndexer = new StreamingTestBatchIndexer("test-tables-indexer", config, TestBindings.of(resources), false, false) {
            @Override
            protected Set<ComponentType> getRequiredComponents() {
                return EnumSet.noneOf(ComponentType.class);
            }

            @Override
            protected void prepareTables(String runId) {
                tablesEntered.countDown();
                try {
                    tablesReleased.await(5, TimeUnit.SECONDS);
                    duringTables.set(Thread.currentThread().isInterrupted() ? "interrupt flag set" : "not interrupted");
                } catch (InterruptedException e) {
                    duringTables.set("interrupted");
                }
            }
        };

        streamingIndexer.start();
        assertTrue(tablesEntered.await(5, TimeUnit.SECONDS), "the indexer prepares its tables");
        Thread stopper = new Thread(streamingIndexer::stop, "stopper");
        stopper.start();
        // Once the stopper waits for the service thread, or has already finished with it, it has
        // made its decision whether to interrupt
        await().pollDelay(0, TimeUnit.MILLISECONDS).pollInterval(5, TimeUnit.MILLISECONDS)
            .atMost(5, TimeUnit.SECONDS).until(() -> stopper.getState() == Thread.State.TIMED_WAITING
                || stopper.getState() == Thread.State.TERMINATED);
        tablesReleased.countDown();
        stopper.join(5000);

        assertEquals("not interrupted", duringTables.get());
        assertEquals(org.evochora.datapipeline.api.services.IService.State.STOPPED, streamingIndexer.getCurrentState());
    }

    // ========== Helper Methods ==========

    /**
     * An empty topic blocks for the requested timeout before answering {@code null}. A mock that
     * answered immediately would let the indexer spin through its poll loop without pause.
     * The block is capped so that indexers with long flush timeouts still stop promptly.
     */
    private static Answer<Object> emptyPoll() {
        return invocation -> {
            long timeout = invocation.getArgument(0, Long.class);
            TimeUnit unit = invocation.getArgument(1, TimeUnit.class);
            Thread.sleep(Math.min(unit.toMillis(timeout), 50));
            return null;
        };
    }

    private StreamingTestBatchIndexer createStreamingIndexer(String runId, int insertBatchSize) {
        return createStreamingIndexer(runId, insertBatchSize, 5000);
    }

    private StreamingTestBatchIndexer createStreamingIndexer(String runId, int insertBatchSize, long flushTimeoutMs) {
        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = %d
            flush-timeout-ms = %d
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId, insertBatchSize, flushTimeoutMs));
        return createStreamingIndexer(config);
    }

    private StreamingTestBatchIndexer createStreamingIndexer(Config config) {
        Map<String, IResource> resources = new java.util.HashMap<>();
        resources.put("storage", mockStorage);
        resources.put("topic", mockTopic);
        resources.put("metadata", mockMetadataReader);

        return new StreamingTestBatchIndexer("test-streaming-indexer", config, TestBindings.of(resources), false, false);
    }

    private StreamingTestBatchIndexer createStreamingIndexerWithError(String runId,
                                                                      boolean throwOnProcess,
                                                                      boolean throwOnCommit) {
        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 3
            flush-timeout-ms = 5000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId));

        Map<String, IResource> resources = new java.util.HashMap<>();
        resources.put("storage", mockStorage);
        resources.put("topic", mockTopic);
        resources.put("metadata", mockMetadataReader);

        return new StreamingTestBatchIndexer("test-streaming-indexer", config, TestBindings.of(resources), throwOnProcess, throwOnCommit);
    }

    private static IRetryTracker newRetryTracker() {
        return new InMemoryRetryTracker("indexer-retry", ConfigFactory.parseString("max-keys = 100, initial-capacity = 100"));
    }

    /**
     * An indexer bound to a retry tracker and, if given, to a dead letter queue, as the shipped
     * indexers name them: both optional.
     */
    private StreamingTestBatchIndexer createRetryingIndexer(String runId, IRetryTracker tracker,
                                                            IDeadLetterQueueResource<BatchInfo> dlq, int maxRetries) {
        Config config = ConfigFactory.parseString("""
            run-id = "%s"
            metadata-poll-interval-ms = 100
            metadata-max-poll-duration-ms = 5000
            insert-batch-size = 3
            flush-timeout-ms = 5000
            poll-interval-ms = 1000
            max-poll-duration-ms = 300000
            shutdown-timeout = 5
            """.formatted(runId));

        Map<String, IResource> resources = new java.util.HashMap<>();
        resources.put("storage", mockStorage);
        resources.put("topic", mockTopic);
        resources.put("metadata", mockMetadataReader);
        resources.put("retry-tracker", tracker);
        if (dlq != null) {
            config = config.withValue("max-retries", ConfigValueFactory.fromAnyRef(maxRetries));
            resources.put("dlq", dlq);
        }

        return new StreamingTestBatchIndexer("test-streaming-indexer", config, TestBindings.of(resources), false, false);
    }

    private SimulationMetadata createTestMetadata(String runId) {
        return SimulationMetadata.newBuilder()
            .setSimulationRunId(runId)
            .setResolvedConfigJson(TestMetadataHelper.builder()
                .samplingInterval(10)
                .build())
            .setInitialSeed(12345L)
            .setStartTimeMs(System.currentTimeMillis())
            .build();
    }
    
    private List<TickDataChunk> createTestChunks(String runId, long startTick, int count) {
        List<TickDataChunk> chunks = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            long chunkStartTick = startTick + i;
            TickData snapshot = TickData.newBuilder()
                .setSimulationRunId(runId)
                .setTickNumber(chunkStartTick)
                .setCaptureTimeMs(System.currentTimeMillis())
                .build();
            chunks.add(TickDataChunk.newBuilder()
                .setSimulationRunId(runId)
                .setFirstTick(chunkStartTick)
                .setLastTick(chunkStartTick)
                .setTickCount(1)  // Each chunk contains 1 tick (snapshot only)
                .setSamplingInterval(1)
                .setSnapshot(snapshot)
                .build());
        }
        return chunks;
    }
    
    private BatchInfo createBatchInfo(String runId, String storageKey, long tickStart, long tickEnd) {
        return BatchInfo.newBuilder()
            .setSimulationRunId(runId)
            .setStoragePath(storageKey)
            .setTickStart(tickStart)
            .setTickEnd(tickEnd)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
    }
    
    /**
     * Test implementation of AbstractBatchIndexer for streaming tests.
     */
    private class StreamingTestBatchIndexer extends AbstractBatchIndexer<String> {

        private final boolean throwOnProcessChunk;
        private final boolean throwOnCommit;

        StreamingTestBatchIndexer(String name, Config settings, ServiceBindings bindings,
                                  boolean throwOnProcessChunk, boolean throwOnCommit) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(AbstractBatchIndexer.PORTS));
            this.throwOnProcessChunk = throwOnProcessChunk;
            this.throwOnCommit = throwOnCommit;
        }

        @Override
        protected Set<ComponentType> getRequiredComponents() {
            return EnumSet.of(ComponentType.METADATA);
        }

        @Override
        protected Set<ComponentType> getOptionalComponents() {
            return EnumSet.of(ComponentType.IDEMPOTENCY, ComponentType.RETRY_COUNT, ComponentType.DLQ);
        }

        @Override
        protected void processChunk(TickDataChunk chunk) throws Exception {
            if (throwOnProcessChunk) {
                throw new RuntimeException("Simulated processChunk error");
            }
            streamingProcessedChunks.add(chunk);
        }

        @Override
        protected void commitProcessedChunks() throws Exception {
            if (throwOnCommit) {
                throw new RuntimeException("Simulated commit error");
            }
            if (streamingCommitCount.incrementAndGet() == 1) {
                streamingChunksAtFirstCommit.set(streamingProcessedChunks.size());
            }
        }
    }

}

