package org.evochora.datapipeline.services;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.contracts.SystemContracts.DummyMessage;
import org.evochora.datapipeline.api.resources.IIdempotencyTracker;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.queues.IDeadLetterQueueResource;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.datapipeline.resources.idempotency.InMemoryIdempotencyTracker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

public class DummyConsumerServiceTest {

    private IInputQueueResource<DummyMessage> mockInputQueue;
    private IDeadLetterQueueResource<DummyMessage> mockDLQ;
    private IIdempotencyTracker<Integer> idempotencyTracker;
    private Map<String, List<IResource>> resources;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        mockInputQueue = mock(IInputQueueResource.class);
        mockDLQ = mock(IDeadLetterQueueResource.class);
        when(mockDLQ.offer(any())).thenReturn(true); // DLQ accepts messages

        // Use real idempotency tracker for behavior testing with new constructor
        Config trackerConfig = ConfigFactory.parseString("maxKeys=1000\ninitialCapacity=100");
        idempotencyTracker = new InMemoryIdempotencyTracker<>("test-tracker", trackerConfig);

        resources = new HashMap<>();
        resources.put("input", Collections.singletonList(mockInputQueue));
        resources.put("dlq", Collections.singletonList(mockDLQ)); // Add DLQ to avoid warning
        resources.put("idempotency-tracker", Collections.singletonList(idempotencyTracker));
    }

    @Test
    void testMessageReceiving() throws InterruptedException {
        Config config = ConfigFactory.parseString("max-messages=2, "
            + "processing-delay-ms=0, log-received-messages=false, metrics-window-seconds=30, max-retries=3, shutdown-timeout=5");
        DummyConsumerService<DummyMessage> service = new DummyConsumerService<>("test-consumer", config, resources);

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
        DummyConsumerService<DummyMessage> service = new DummyConsumerService<>("test-consumer", config, resources);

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
        DummyConsumerService<DummyMessage> service = new DummyConsumerService<>("test-consumer", config, resources);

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
        DummyConsumerService<DummyMessage> service = new DummyConsumerService<>("test-consumer", config, resources);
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
        DummyConsumerService<DummyMessage> service = new DummyConsumerService<>("test-consumer", config, resources);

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
