package org.evochora.datapipeline.services;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.TestBindings;
import org.evochora.datapipeline.api.contracts.SystemContracts.DummyMessage;
import org.evochora.datapipeline.api.resources.IIdempotencyTracker;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.datapipeline.resources.idempotency.InMemoryIdempotencyTracker;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

public class DummyConsumerServiceTest {

    private IInputQueueResource<DummyMessage> mockInputQueue;
    private IDeadLetterQueueResource<DummyMessage> mockDLQ;
    private IIdempotencyTracker<Integer> idempotencyTracker;
    private Map<String, IResource> resources;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        mockInputQueue = mock(IInputQueueResource.class);
        mockDLQ = mock(IDeadLetterQueueResource.class);
        when(mockDLQ.offer(any())).thenReturn(true); // DLQ accepts messages

        // Use real idempotency tracker for behavior testing with new constructor
        Config trackerConfig = ConfigFactory.parseString("max-keys=1000\ninitial-capacity=100");
        idempotencyTracker = new InMemoryIdempotencyTracker<>("test-tracker", trackerConfig);

        resources = new HashMap<>();
        resources.put("input", mockInputQueue);
        resources.put("dlq", mockDLQ); // Add DLQ to avoid warning
        resources.put("idempotency-tracker", idempotencyTracker);
    }

    @Test
    void testMessageReceiving() throws InterruptedException {
        Config config = ConfigFactory.parseString("max-messages=2, "
            + "processing-delay-ms=0, log-received-messages=false, metrics-window-seconds=30, max-retries=3, shutdown-timeout=5");
        DummyConsumerService<DummyMessage> service = new DummyConsumerService<>("test-consumer", config, TestBindings.of(resources));

        // Use unique IDs for idempotency tracking
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
                .thenReturn(batchOf(DummyMessage.newBuilder().setId(1).setContent("Msg1").build()))
                .thenReturn(batchOf(DummyMessage.newBuilder().setId(2).setContent("Msg2").build()));

        service.start();

        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == IService.State.STOPPED);

        verify(mockInputQueue, times(2)).receiveBatch(anyInt(), anyLong(), any(TimeUnit.class));
        Map<String, Number> metrics = service.getMetrics();
        assertEquals(2L, metrics.get("messages_received").longValue());
        assertEquals(0L, metrics.get("messages_duplicate").longValue()); // No duplicates
    }

    @Test
    void testLifecycle() throws InterruptedException {
        Config config = ConfigFactory.parseString("max-messages=-1, "
            + "processing-delay-ms=0, log-received-messages=false, metrics-window-seconds=30, max-retries=3, shutdown-timeout=5");
        DummyConsumerService<DummyMessage> service = new DummyConsumerService<>("test-consumer", config, TestBindings.of(resources));

        // Make the mock return empty batch (no message) - service will poll and check isStopRequested
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class))).thenReturn(emptyBatch());

        assertEquals(IService.State.STOPPED, service.getCurrentState());
        service.start();
        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == IService.State.RUNNING);
        service.pause();
        assertEquals(IService.State.PAUSED, service.getCurrentState());
        service.resume();
        assertEquals(IService.State.RUNNING, service.getCurrentState());
        service.stop(); // This will set stopRequested and service exits gracefully
        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == IService.State.STOPPED);
    }

    @Test
    void testMetrics() throws InterruptedException {
        Config config = ConfigFactory.parseString("max-messages=3, "
            + "processing-delay-ms=0, log-received-messages=false, metrics-window-seconds=30, max-retries=3, shutdown-timeout=5");
        DummyConsumerService<DummyMessage> service = new DummyConsumerService<>("test-consumer", config, TestBindings.of(resources));

        // Use unique IDs to avoid idempotency filtering
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
                .thenReturn(batchOf(DummyMessage.newBuilder().setId(10).build()))
                .thenReturn(batchOf(DummyMessage.newBuilder().setId(11).build()))
                .thenReturn(batchOf(DummyMessage.newBuilder().setId(12).build()));

        service.start();

        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == IService.State.STOPPED);

        Map<String, Number> metrics = service.getMetrics();
        assertEquals(3L, metrics.get("messages_received").longValue());
        assertTrue(metrics.get("throughput_per_sec").doubleValue() >= 0);
        // Verify new metrics exist
        assertNotNull(metrics.get("messages_duplicate"));
        assertNotNull(metrics.get("idempotency_tracker_size"));
    }

    @Test
    void testMaxMessages() throws InterruptedException {
        Config config = ConfigFactory.parseString("max-messages=2, "
            + "processing-delay-ms=0, log-received-messages=false, metrics-window-seconds=30, max-retries=3, shutdown-timeout=5");
        DummyConsumerService<DummyMessage> service = new DummyConsumerService<>("test-consumer", config, TestBindings.of(resources));
        // Use unique IDs so messages aren't filtered as duplicates
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
                .thenReturn(batchOf(DummyMessage.newBuilder().setId(20).build()))
                .thenReturn(batchOf(DummyMessage.newBuilder().setId(21).build()));
        service.start();
        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == IService.State.STOPPED);
        verify(mockInputQueue, times(2)).receiveBatch(anyInt(), anyLong(), any(TimeUnit.class));
    }

    @Test
    void testIdempotency_duplicatesAreFiltered() throws InterruptedException {
        Config config = ConfigFactory.parseString("max-messages=3, "
            + "processing-delay-ms=0, log-received-messages=false, metrics-window-seconds=30, max-retries=3, shutdown-timeout=5");
        DummyConsumerService<DummyMessage> service = new DummyConsumerService<>("test-consumer", config, TestBindings.of(resources));

        // Send same ID twice - second one should be filtered
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
                .thenReturn(batchOf(DummyMessage.newBuilder().setId(100).setContent("First").build()))
                .thenReturn(batchOf(DummyMessage.newBuilder().setId(101).setContent("Second").build()))
                .thenReturn(batchOf(DummyMessage.newBuilder().setId(100).setContent("Duplicate of first").build())) // Duplicate!
                .thenReturn(batchOf(DummyMessage.newBuilder().setId(102).setContent("Third").build()));

        service.start();

        await().atMost(5, TimeUnit.SECONDS)
            .until(() -> service.getCurrentState() == IService.State.STOPPED);

        Map<String, Number> metrics = service.getMetrics();
        assertEquals(4L, metrics.get("messages_received").longValue()); // All 4 received from queue
        assertEquals(1L, metrics.get("messages_duplicate").longValue()); // One was duplicate
        // Idempotency tracker should have 3 unique IDs (100, 101, 102)
        assertEquals(3L, metrics.get("idempotency_tracker_size").longValue());
    }

    /** A message goes to the dead letter queue at the failure that uses up its attempts, and is retried before that. */
    @ParameterizedTest
    @CsvSource({"3, 2, 2", "5, 3, 1"})
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Failed to process message ID=1", occurrences = 4)
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Message ID=1 sent to Dead Letter Queue after \\d attempts")
    void maxRetriesDecidesHowOftenAFailingMessageIsTriedBeforeItGoesToTheDeadLetterQueue(int maxRetries, long retried,
            long movedToTheDeadLetterQueue) throws InterruptedException {
        Config config = ConfigFactory.parseString("max-messages=-1, processing-delay-ms=0, log-received-messages=false, "
            + "metrics-window-seconds=30, shutdown-timeout=5, max-retries=" + maxRetries);
        DummyConsumerService<DummyMessage> service = new DummyConsumerService<>("test-consumer", config, TestBindings.of(resources)) {
            @Override
            protected void processMessage(DummyMessage message) {
                throw new IllegalStateException("test-induced failure of the processing");
            }
        };
        StreamingBatch<DummyMessage> failing = batchOf(DummyMessage.newBuilder().setId(1).build());
        when(mockInputQueue.getResourceName()).thenReturn("a-queue");
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
                .thenReturn(failing).thenReturn(failing).thenReturn(failing).thenReturn(failing)
                .thenReturn(emptyBatch());

        service.start();
        // The first empty batch is asked for once the fourth failure has been dealt with
        verify(mockInputQueue, timeout(5000).atLeast(5)).receiveBatch(anyInt(), anyLong(), any(TimeUnit.class));
        service.stop();

        assertEquals(retried, service.getMetrics().get("messages_retried").longValue());
        assertEquals(movedToTheDeadLetterQueue, service.getMetrics().get("messages_sent_to_dlq").longValue());
    }

    /** A message whose commit fails every time is counted like one whose processing fails, and ends in the dead letter queue. */
    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Failed to process message ID=1", occurrences = 3)
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Message ID=1 sent to Dead Letter Queue after 3 attempts")
    void aMessageWhoseCommitKeepsFailingGoesToTheDeadLetterQueue() throws InterruptedException {
        Config config = ConfigFactory.parseString("max-messages=-1, processing-delay-ms=0, log-received-messages=false, "
            + "metrics-window-seconds=30, shutdown-timeout=5, max-retries=3");
        DummyConsumerService<DummyMessage> service = new DummyConsumerService<>("test-consumer", config, TestBindings.of(resources));
        DummyMessage message = DummyMessage.newBuilder().setId(1).build();
        StreamingBatch<DummyMessage> uncommitted = new StreamingBatch<>() {
            @Override public int size() { return 1; }
            @Override public Iterator<DummyMessage> iterator() { return List.of(message).iterator(); }
            @Override public void commit() { throw new IllegalStateException("test-induced failure of the commit"); }
            @Override public void close() {}
        };
        when(mockInputQueue.getResourceName()).thenReturn("a-queue");
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
                .thenReturn(uncommitted).thenReturn(uncommitted).thenReturn(uncommitted)
                .thenReturn(emptyBatch());

        service.start();
        // The first empty batch is asked for once the third failure has been dealt with
        verify(mockInputQueue, timeout(5000).atLeast(4)).receiveBatch(anyInt(), anyLong(), any(TimeUnit.class));
        service.stop();

        assertEquals(2L, service.getMetrics().get("messages_retried").longValue());
        assertEquals(1L, service.getMetrics().get("messages_sent_to_dlq").longValue());
    }

    /** The throughput is an average over the window: the same two messages count for less in a longer one. */
    @ParameterizedTest
    @ValueSource(ints = {1000, 4000})
    void theThroughputIsAveragedOverTheMetricsWindow(int windowSeconds) throws InterruptedException {
        Config config = ConfigFactory.parseString("max-messages=2, processing-delay-ms=0, log-received-messages=false, "
            + "max-retries=3, shutdown-timeout=5, metrics-window-seconds=" + windowSeconds);
        DummyConsumerService<DummyMessage> service = new DummyConsumerService<>("test-consumer", config, TestBindings.of(resources));
        when(mockInputQueue.receiveBatch(anyInt(), anyLong(), any(TimeUnit.class)))
                .thenReturn(batchOf(DummyMessage.newBuilder().setId(1).build()))
                .thenReturn(batchOf(DummyMessage.newBuilder().setId(2).build()));

        service.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> service.getCurrentState() == IService.State.STOPPED);

        assertEquals(2.0 / windowSeconds, service.getMetrics().get("throughput_per_sec").doubleValue());
    }

    // ========== Helper Methods ==========

    @SafeVarargs
    private static <T> StreamingBatch<T> batchOf(T... items) {
        List<T> list = List.of(items);
        return new StreamingBatch<T>() {
            @Override public int size() { return list.size(); }
            @Override public Iterator<T> iterator() { return list.iterator(); }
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
}
