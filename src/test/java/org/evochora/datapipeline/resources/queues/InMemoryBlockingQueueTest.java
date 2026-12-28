package org.evochora.datapipeline.resources.queues;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

@Tag("unit")
public class InMemoryBlockingQueueTest {

    private InMemoryBlockingQueue<String> queue;
    private IInputQueueResource<String> consumer;
    private IOutputQueueResource<String> producer;

    @BeforeEach
    void setUp() {
        Config config = ConfigFactory.parseMap(Map.of("capacity", 10, "metrics-window-seconds", 30,
                "coalescing-delay-ms", 0, "disable-timestamps", false, "estimated-bytes-per-item", 0));
        queue = new InMemoryBlockingQueue<>("test-queue", config);

        ResourceContext producerContext = new ResourceContext("test-service", "out", "queue-out", "test-queue", Collections.emptyMap());
        @SuppressWarnings("unchecked")
        IOutputQueueResource<String> prod = (IOutputQueueResource<String>) queue.getWrappedResource(producerContext);
        producer = prod;

        ResourceContext consumerContext = new ResourceContext("test-service", "in", "queue-in", "test-queue", Collections.emptyMap());
        @SuppressWarnings("unchecked")
        IInputQueueResource<String> cons = (IInputQueueResource<String>) queue.getWrappedResource(consumerContext);
        consumer = cons;
    }

    @Test
    void testContextualWrapping() {
        assertTrue(producer instanceof MonitoredQueueProducer);
        assertTrue(consumer instanceof MonitoredQueueConsumer);
        assertThrows(IllegalArgumentException.class, () -> {
            ResourceContext invalidContext = new ResourceContext("test-service", "invalid", "invalid-type", "test-queue", Collections.emptyMap());
            queue.getWrappedResource(invalidContext);
        });
    }

    @Test
    void testGlobalMetrics() {
        Map<String, Number> metrics = queue.getMetrics();
        assertEquals(10, metrics.get("capacity"));
        assertEquals(0, metrics.get("current_size"));
    }

    @Test
    void testPutAndReceive() throws InterruptedException {
        producer.put("test-message");
        try (StreamingBatch<String> batch = consumer.receiveBatch(1, 5, TimeUnit.SECONDS)) {
            assertEquals(1, batch.size());
            assertEquals("test-message", batch.iterator().next());
        }
    }

    @Test
    void testOfferAndReceive() throws InterruptedException {
        assertTrue(producer.offer("test-message"));
        try (StreamingBatch<String> batch = consumer.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertEquals(1, batch.size());
            assertEquals("test-message", batch.iterator().next());
        }
    }

    @Test
    void testOfferFailsWhenFull() {
        for (int i = 0; i < 10; i++) {
            assertTrue(producer.offer("message" + i));
        }
        assertFalse(producer.offer("extra-message"));
    }

    @Test
    void testReceiveReturnsEmptyWhenEmpty() throws InterruptedException {
        try (StreamingBatch<String> batch = consumer.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertEquals(0, batch.size());
        }
    }

    @Test
    @Timeout(2)
    void testOfferWithTimeoutSucceeds() throws InterruptedException {
        for (int i = 0; i < 10; i++) {
            producer.offer("message" + i);
        }
        // The offering thread is kept so the test can see it waiting; freeing space before it
        // blocks would leave the waiting path untested
        AtomicReference<Thread> offering = new AtomicReference<>();
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable);
            offering.set(thread);
            return thread;
        });
        AtomicBoolean offerSuccess = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(1);

        executor.submit(() -> {
            try {
                offerSuccess.set(producer.offer("timeout-message", 1, TimeUnit.SECONDS));
                latch.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        await().atMost(5, TimeUnit.SECONDS).until(() ->
            offering.get() != null && offering.get().getState() == Thread.State.TIMED_WAITING);

        // Consume one item to free space
        try (StreamingBatch<String> batch = consumer.receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertEquals(1, batch.size());
        }
        latch.await(1, TimeUnit.SECONDS);
        assertTrue(offerSuccess.get());
        executor.shutdown();
    }

    @Test
    void testReceiveWithTimeoutReturnsEmpty() throws InterruptedException {
        try (StreamingBatch<String> batch = consumer.receiveBatch(1, 10, TimeUnit.MILLISECONDS)) {
            assertEquals(0, batch.size());
        }
    }

    @Test
    void testPutAllAndReceiveBatch() throws InterruptedException {
        List<String> items = List.of("batch1", "batch2", "batch3");
        producer.putAll(items);

        try (StreamingBatch<String> batch = consumer.receiveBatch(5, 0, TimeUnit.MILLISECONDS)) {
            assertEquals(3, batch.size());
            List<String> drainedItems = new ArrayList<>();
            batch.iterator().forEachRemaining(drainedItems::add);
            assertEquals(items, drainedItems);
        }
    }

    @Test
    void testReceiveBatchWithMaxElements() throws InterruptedException {
        producer.putAll(List.of("1", "2", "3", "4", "5"));

        try (StreamingBatch<String> batch = consumer.receiveBatch(3, 0, TimeUnit.MILLISECONDS)) {
            assertEquals(3, batch.size());
            List<String> drainedItems = new ArrayList<>();
            batch.iterator().forEachRemaining(drainedItems::add);
            assertEquals(List.of("1", "2", "3"), drainedItems);
        }
        assertEquals(2, queue.getMetrics().get("current_size"));
    }

    @Test
    void testOfferAll() throws Exception {
        ResourceContext isolatedContext = new ResourceContext("isolated-service", "out", "queue-out", "test-queue", Collections.emptyMap());
        @SuppressWarnings("unchecked")
        IOutputQueueResource<String> isolatedProducer = (IOutputQueueResource<String>) queue.getWrappedResource(isolatedContext);
        assertTrue(isolatedProducer instanceof MonitoredQueueProducer);
        try (MonitoredQueueProducer<String> monitoredProducer = (MonitoredQueueProducer<String>) isolatedProducer) {
            List<String> items = List.of("batch1", "batch2", "batch3", "batch4", "batch5");
            int count1 = monitoredProducer.offerAll(items);
            assertEquals(5, count1);
            assertEquals(5, queue.getMetrics().get("current_size"));
            assertEquals(5L, monitoredProducer.getMetrics().get("messages_sent"));

            int count2 = monitoredProducer.offerAll(items);
            assertEquals(5, count2);
            assertEquals(10, queue.getMetrics().get("current_size"));
            assertEquals(10L, monitoredProducer.getMetrics().get("messages_sent"));

            int count3 = monitoredProducer.offerAll(List.of("extra1", "extra2"));
            assertEquals(0, count3);
            assertEquals(10, queue.getMetrics().get("current_size"));
            assertEquals(10L, monitoredProducer.getMetrics().get("messages_sent"));
        }
    }

    @Test
    void testServiceSpecificMetrics() throws InterruptedException {
        producer.put("message1");
        producer.offer("message2");
        producer.putAll(List.of("batch1", "batch2"));

        // Consume all 4 messages using receiveBatch
        try (StreamingBatch<String> batch = consumer.receiveBatch(4, 0, TimeUnit.MILLISECONDS)) {
            assertEquals(4, batch.size());
        }

        Map<String, Number> producerMetrics = ((MonitoredQueueProducer<String>) producer).getMetrics();
        assertEquals(4L, producerMetrics.get("messages_sent"));

        Map<String, Number> consumerMetrics = ((MonitoredQueueConsumer<String>) consumer).getMetrics();
        assertEquals(4L, consumerMetrics.get("messages_consumed"));
    }

    @Test
    void testUsageState() {
        assertEquals(IResource.UsageState.WAITING, queue.getUsageState("queue-in"));
        assertEquals(IResource.UsageState.ACTIVE, queue.getUsageState("queue-out"));

        producer.offer("message");

        assertEquals(IResource.UsageState.ACTIVE, queue.getUsageState("queue-in"));

        for (int i = 0; i < 9; i++) {
            producer.offer("message" + i);
        }

        assertEquals(IResource.UsageState.WAITING, queue.getUsageState("queue-out"));
    }

    @Test
    void testThreadSafety() throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch latch = new CountDownLatch(10);

        Runnable producerTask = () -> {
            for (int i = 0; i < 5; i++) {
                try {
                    producer.put("message" + i);
                } catch (InterruptedException e) { fail(e); }
            }
        };

        Runnable consumerTask = () -> {
            for (int i = 0; i < 5; i++) {
                try {
                    try (StreamingBatch<String> batch = consumer.receiveBatch(1, 5, TimeUnit.SECONDS)) {
                        assertEquals(1, batch.size());
                        assertNotNull(batch.iterator().next());
                        latch.countDown();
                    }
                } catch (InterruptedException e) { fail(e); }
            }
        };

        executor.submit(producerTask);
        executor.submit(consumerTask);

        executor.shutdown();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));

        await().atMost(5, TimeUnit.SECONDS).until(() ->
            ((MonitoredQueueProducer<String>) producer).getMetrics().get("messages_sent").longValue() == 5L
                && ((MonitoredQueueConsumer<String>) consumer).getMetrics().get("messages_consumed").longValue() == 5L);

        Map<String, Number> producerMetrics = ((MonitoredQueueProducer<String>) producer).getMetrics();
        assertEquals(5L, producerMetrics.get("messages_sent"));

        Map<String, Number> consumerMetrics = ((MonitoredQueueConsumer<String>) consumer).getMetrics();
        assertEquals(5L, consumerMetrics.get("messages_consumed"));

        assertEquals(0, queue.getMetrics().get("current_size"));
    }

    @Test
    void testResourceNameIsInherited() {
        // Test base resource
        assertEquals("test-queue", queue.getResourceName());

        // Test wrapped producer
        IResource wrappedProducer = (IResource) producer;
        assertEquals("test-queue", wrappedProducer.getResourceName());

        // Test wrapped consumer
        IResource wrappedConsumer = (IResource) consumer;
        assertEquals("test-queue", wrappedConsumer.getResourceName());
    }

    @Test
    void anInterruptDuringTheCoalescingDelayReturnsTheElementAlreadyTaken() throws Exception {
        InMemoryBlockingQueue<String> coalescing = new InMemoryBlockingQueue<>("coalescing",
                ConfigFactory.parseMap(Map.of("capacity", 10, "metrics-window-seconds", 30, "coalescing-delay-ms", 60_000,
                        "disable-timestamps", false, "estimated-bytes-per-item", 0)));
        AtomicReference<List<String>> received = new AtomicReference<>();
        AtomicBoolean interruptFlagSet = new AtomicBoolean();
        Thread consumer = new Thread(() -> {
            try (StreamingBatch<String> batch = coalescing.receiveBatch(10, 60, TimeUnit.SECONDS)) {
                List<String> items = new ArrayList<>();
                batch.forEach(items::add);
                received.set(items);
                interruptFlagSet.set(Thread.currentThread().isInterrupted());
            } catch (Exception e) {
                received.set(List.of("failed: " + e));
            }
        }, "coalescing-consumer");
        consumer.start();
        // The element arrives while the consumer waits for the first one; with nothing behind it
        // the consumer then waits the coalescing delay, where the interrupt is meant to reach it
        await().pollDelay(0, TimeUnit.MILLISECONDS).pollInterval(5, TimeUnit.MILLISECONDS)
                .atMost(5, TimeUnit.SECONDS).until(() -> consumer.getState() == Thread.State.TIMED_WAITING);
        coalescing.put("tick-0");
        await().pollDelay(0, TimeUnit.MILLISECONDS).pollInterval(5, TimeUnit.MILLISECONDS)
                .atMost(5, TimeUnit.SECONDS).until(() -> isSleeping(consumer));
        consumer.interrupt();
        consumer.join(5000);

        assertEquals(List.of("tick-0"), received.get(), "the element taken before the interrupt is returned");
        assertTrue(interruptFlagSet.get(), "the caller learns of the interrupt");
    }

    /** A batch that is full after its first element has nothing to wait for, so it does not wait. */
    @Test
    void aBatchThatIsFullDoesNotWaitForMore() throws Exception {
        InMemoryBlockingQueue<String> coalescing = new InMemoryBlockingQueue<>("coalescing-full",
                ConfigFactory.parseMap(Map.of("capacity", 10, "metrics-window-seconds", 30, "coalescing-delay-ms", 60_000,
                        "disable-timestamps", false, "estimated-bytes-per-item", 0)));
        AtomicReference<List<String>> received = new AtomicReference<>();
        Thread consumer = new Thread(() -> {
            try (StreamingBatch<String> batch = coalescing.receiveBatch(1, 60, TimeUnit.SECONDS)) {
                List<String> items = new ArrayList<>();
                batch.forEach(items::add);
                received.set(items);
            } catch (Exception e) {
                received.set(List.of("failed: " + e));
            }
        }, "full-batch-consumer");
        consumer.start();
        // The element arrives while the consumer waits for the first one, so that nothing is behind it
        await().pollDelay(0, TimeUnit.MILLISECONDS).pollInterval(5, TimeUnit.MILLISECONDS)
                .atMost(5, TimeUnit.SECONDS).until(() -> consumer.getState() == Thread.State.TIMED_WAITING);
        try {
            coalescing.put("tick-0");
            consumer.join(5000);

            assertEquals(List.of("tick-0"), received.get(), "the batch is returned without the coalescing delay");
        } finally {
            // A consumer that waits out the coalescing delay after all must not outlive the test
            consumer.interrupt();
            consumer.join(5000);
        }
    }

    private static boolean isSleeping(Thread thread) {
        return thread.getState() == Thread.State.TIMED_WAITING
                && java.util.Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
                        frame.getClassName().equals(Thread.class.getName()) && frame.getMethodName().startsWith("sleep"));
    }

    private static InMemoryBlockingQueue<String> queueWith(String settings) {
        return new InMemoryBlockingQueue<>("test-queue", ConfigFactory.parseString(settings).withFallback(ConfigFactory.parseString("""
            capacity = 10, metrics-window-seconds = 30, coalescing-delay-ms = 0
            disable-timestamps = false, estimated-bytes-per-item = 0
            """)));
    }

    /** The throughput is an average over the window: the same two elements count for less in a longer one. */
    @ParameterizedTest
    @ValueSource(ints = {1000, 4000})
    void theThroughputIsAveragedOverTheMetricsWindow(int windowSeconds) {
        InMemoryBlockingQueue<String> measured = queueWith("metrics-window-seconds = " + windowSeconds);

        measured.offerAll(List.of("a", "b"));

        assertEquals(2.0 / windowSeconds, measured.getMetrics().get("throughput_per_sec").doubleValue());
    }

    @Test
    void aQueueWithoutTimestampsMeasuresNoThroughput() {
        InMemoryBlockingQueue<String> unmeasured = queueWith("disable-timestamps = true");

        unmeasured.offerAll(List.of("a", "b"));

        assertEquals(0.0, unmeasured.getMetrics().get("throughput_per_sec").doubleValue());
    }

    /** An element counts with the bytes the settings give it, and as a chunk of the run where they give none. */
    @Test
    void theMemoryEstimateCountsTheBytesOfAnItemTheSettingsGive() {
        SimulationParameters parameters = new SimulationParameters(new int[]{64, 64}, 1, 5, 10, 1,
            new EstimateAssumptions(0.001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);
        long wrapper = 32;

        assertEquals(10 * (1000 + wrapper), queueWith("estimated-bytes-per-item = 1000")
            .estimateWorstCaseMemory(parameters).get(0).estimatedBytes());
        assertEquals(10 * (parameters.estimateBytesPerChunk() + wrapper), queueWith("estimated-bytes-per-item = 0")
            .estimateWorstCaseMemory(parameters).get(0).estimatedBytes());
    }
}
