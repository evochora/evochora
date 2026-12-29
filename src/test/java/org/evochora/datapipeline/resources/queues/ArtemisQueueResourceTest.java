package org.evochora.datapipeline.resources.queues;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.evochora.datapipeline.api.resources.IMonitorable;
import org.evochora.datapipeline.api.resources.IResource;
import java.net.ServerSocket;
import jakarta.jms.MessageConsumer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IResource.UsageState;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.datapipeline.backends.artemis.EmbeddedBrokerRegistry;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.google.protobuf.Any;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import java.util.Map;

import jakarta.jms.BytesMessage;
import jakarta.jms.Connection;
import jakarta.jms.MessageProducer;
import jakarta.jms.Session;

/**
 * Integration tests for ArtemisQueueResource.
 * <p>
 * Tests verify end-to-end functionality including receiveBatch round-trips,
 * one consumer taking at a time, competing consumers, backpressure,
 * adaptive coalescing, and memory estimation.
 * <p>
 * <b>Note:</b> All tests share the singleton embedded broker instance.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
@AllowLog(level = LogLevel.ERROR, loggerPattern = "io\\.netty\\.util\\.ResourceLeakDetector")
// The broker can warn when a connection ends that reads from a temporary queue, as the management
// access of a queue or topic does: it removes the queue and its address in two steps, and gives
// the second one up when it overtakes the first. No message is affected. The logger is off in a node.
@AllowLog(level = LogLevel.WARN, loggerPattern = "org\\.apache\\.activemq\\.artemis\\.core\\.server\\.impl\\.ServerSessionImpl",
    messagePattern = "AMQ229205: Address .* has bindings")
// The broker warns when it finds that a client's connection has ended without the closing
// handshake, as it can when a resource is closed while it reconnects. It reports that on a thread
// of its own, so the line can fall into the test after the one that closed. The line is recognised
// by its code alone, because its text differs between operating systems. No message is affected.
@AllowLog(level = LogLevel.WARN, loggerPattern = "org\\.apache\\.activemq\\.artemis\\.core\\.client",
    messagePattern = "AMQ212037: .*")
class ArtemisQueueResourceTest {

    @TempDir
    static File testDir;
    private static Config baseConfig;
    /** The port the test broker accepts network connections on. */
    private static int networkPort;
    /** Settings that send a resource to the test broker over the network instead of in-process. */
    private static Config overNetwork;

    private ArtemisQueueResource<BatchInfo> queue;

    /** Creates a queue resource whose queue in the broker carries the resource's name. */
    private static ArtemisQueueResource<BatchInfo> newQueue(String name, Config settings) {
        return new ArtemisQueueResource<>(name,
            ConfigFactory.parseMap(Map.of("queue-name", name)).withFallback(settings));
    }
    /** The producers the tests send through, one for each queue, made on first use. */
    private final Map<ArtemisQueueResource<BatchInfo>, IOutputQueueResource<BatchInfo>> producers =
        new java.util.concurrent.ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    private IOutputQueueResource<BatchInfo> producerOf(ArtemisQueueResource<BatchInfo> sendingTo) {
        return producers.computeIfAbsent(sendingTo, target -> (IOutputQueueResource<BatchInfo>) target.getWrappedResource(
            new ResourceContext("simulation-engine", "output", IOutputQueueResource.class, target.getResourceName(), ConfigFactory.empty())).orElseThrow());
    }

    /** The consumer the tests of a single consumer read through, made on first use. */
    private IInputQueueResource<BatchInfo> reader;

    private IInputQueueResource<BatchInfo> reader() {
        if (reader == null) {
            reader = consumerOf(queue, "reader");
        }
        return reader;
    }

    @BeforeAll
    static void setupBroker() throws IOException {
        String testDirPath = testDir.getAbsolutePath();

        String configPath = testDirPath.replace("\\", "/");
        try (ServerSocket free = new ServerSocket(0)) {
            networkPort = free.getLocalPort();
        }

        // Start queue broker (server-id=1) — matches production config
        Config brokerConfig = ConfigFactory.parseString("""
            server-id = 1
            username = "tester"
            password = "secret"
            network {
                enabled = true
                host = "127.0.0.1"
                port = %d
            }
            data-directory = "%s"
            data-directory-lock-timeout-ms = 5000
            persistence-enabled = true
            force-writes-to-disk = true
            journal-retention {
                enabled = false
            }
            max-disk-usage = -1
            """.formatted(networkPort, configPath));
        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readSettings(brokerConfig));
        overNetwork = ConfigFactory.parseString("broker-url = \"tcp://127.0.0.1:" + networkPort + "\"");

        // Resource config: only queue-specific settings, no broker config
        baseConfig = ConfigFactory.parseString("""
            broker-url = "vm://1"
            username = "tester"
            password = "secret"
            max-size-bytes = 100000
            coalescing-delay-ms = 0
            producer-window-size = 0
            metrics-window-seconds = 30
            metrics-refresh-interval-ms = 10
            estimated-bytes-per-item = 0
            compression { enabled = false }
            empty-on-start = true
            """);
    }

    @Test
    @DisplayName("A queue the broker refuses to log in is not created")
    void aQueueTheBrokerRefusesToLogInIsNotCreated() {
        Config wrongPassword = ConfigFactory.parseString("password = \"wrong\"").withFallback(baseConfig);

        assertThatThrownBy(() -> newQueue("refused-queue", wrongPassword))
            .isInstanceOf(RuntimeException.class)
            .hasMessageStartingWith("cannot set up queue ")
            .hasCauseInstanceOf(jakarta.jms.JMSException.class);
    }

    @AfterEach
    void cleanup() throws Exception {
        reader = null;
        if (queue != null) {
            queue.close();
            queue = null;
        }
    }

    @AfterAll
    static void teardownBroker() throws Exception {
        EmbeddedBrokerRegistry.resetForTesting();
    }

    // =========================================================================
    // Basic Round-Trip Tests
    // =========================================================================

    @Test
    @DisplayName("Should put and receive a single message")
    void shouldPutAndReceive() throws Exception {
        queue = newQueue("test-put-poll", baseConfig);

        BatchInfo msg = BatchInfo.newBuilder().setTickStart(100).setTickEnd(200).build();
        producerOf(queue).put(msg);

        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(1, 5, TimeUnit.SECONDS)) {
            assertThat(batch.size()).isEqualTo(1);
            BatchInfo received = batch.iterator().next();
            assertThat(received.getTickStart()).isEqualTo(100);
            assertThat(received.getTickEnd()).isEqualTo(200);
            batch.commit();
        }
    }

    @Test
    @DisplayName("Should put and receive a single message with blocking wait")
    void shouldPutAndReceiveBlocking() throws Exception {
        queue = newQueue("test-put-take", baseConfig);

        BatchInfo msg = BatchInfo.newBuilder().setTickStart(300).build();
        producerOf(queue).put(msg);

        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(1, 5, TimeUnit.SECONDS)) {
            assertThat(batch.size()).isEqualTo(1);
            assertThat(batch.iterator().next().getTickStart()).isEqualTo(300);
            batch.commit();
        }
    }

    @Test
    @DisplayName("Should return empty batch when queue is empty")
    void shouldReturnEmptyOnEmptyReceive() throws Exception {
        queue = newQueue("test-empty-poll", baseConfig);

        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertThat(batch.size()).isZero();
        }
    }

    @Test
    @DisplayName("Should respect receive timeout on empty queue")
    void shouldRespectReceiveTimeout() throws Exception {
        queue = newQueue("test-poll-timeout", baseConfig);

        long start = System.currentTimeMillis();
        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(1, 200, TimeUnit.MILLISECONDS)) {
            long elapsed = System.currentTimeMillis() - start;
            assertThat(batch.size()).isZero();
            assertThat(elapsed).isGreaterThanOrEqualTo(150); // Allow some slack
        }
    }

    @Test
    @DisplayName("Should put and receive multiple messages preserving order")
    void shouldPreserveOrder() throws Exception {
        queue = newQueue("test-order", baseConfig);

        for (int i = 0; i < 5; i++) {
            producerOf(queue).put(BatchInfo.newBuilder().setTickStart(i * 1000).build());
        }

        for (int i = 0; i < 5; i++) {
            try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(1, 5, TimeUnit.SECONDS)) {
                assertThat(batch.size()).isEqualTo(1);
                assertThat(batch.iterator().next().getTickStart()).isEqualTo(i * 1000);
                batch.commit();
            }
        }
    }

    @Test
    @DisplayName("A batch that is handed back comes again before the messages sent after it")
    void aBatchHandedBackComesAgainBeforeTheMessagesSentAfterIt() throws Exception {
        queue = newQueue("test-order-after-rollback", baseConfig);
        producerOf(queue).put(BatchInfo.newBuilder().setTickStart(1).build());
        producerOf(queue).put(BatchInfo.newBuilder().setTickStart(2).build());

        try (StreamingBatch<BatchInfo> failing = reader().receiveBatch(2, 5, TimeUnit.SECONDS)) {
            assertThat(failing.size()).isEqualTo(2);
            producerOf(queue).put(BatchInfo.newBuilder().setTickStart(3).build());
        }

        for (long expected = 1; expected <= 3; expected++) {
            try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(1, 5, TimeUnit.SECONDS)) {
                assertThat(ticksOf(batch)).containsExactly(expected);
                batch.commit();
            }
        }
    }

    // =========================================================================
    // Batch Receive Tests
    // =========================================================================

    @Test
    @DisplayName("Should receive batch non-blocking")
    void shouldReceiveBatchNonBlocking() throws Exception {
        queue = newQueue("test-drain-nb", baseConfig);

        for (int i = 0; i < 5; i++) {
            producerOf(queue).put(BatchInfo.newBuilder().setTickStart(i).build());
        }

        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(10, 0, TimeUnit.MILLISECONDS)) {
            assertThat(batch.size()).isEqualTo(5);
            List<BatchInfo> items = new ArrayList<>();
            batch.iterator().forEachRemaining(items::add);
            for (int i = 0; i < 5; i++) {
                assertThat(items.get(i).getTickStart()).isEqualTo(i);
            }
            batch.commit();
        }
    }

    @Test
    @DisplayName("Should receive batch with timeout")
    void shouldReceiveBatchWithTimeout() throws Exception {
        queue = newQueue("test-drain-timeout", baseConfig);

        for (int i = 0; i < 3; i++) {
            producerOf(queue).put(BatchInfo.newBuilder().setTickStart(i).build());
        }

        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(10, 1, TimeUnit.SECONDS)) {
            assertThat(batch.size()).isEqualTo(3);
            batch.commit();
        }
    }

    @Test
    @DisplayName("Should return empty batch after timeout on empty queue")
    void shouldReturnEmptyBatchOnEmptyTimeout() throws Exception {
        queue = newQueue("test-drain-empty", baseConfig);

        long start = System.currentTimeMillis();
        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(10, 200, TimeUnit.MILLISECONDS)) {
            long elapsed = System.currentTimeMillis() - start;
            assertThat(batch.size()).isZero();
            assertThat(elapsed).isGreaterThanOrEqualTo(150);
        }
    }

    // =========================================================================
    // Sequential Two-Step Receive Test
    // =========================================================================

    @Test
    @DisplayName("Should receive all messages in two sequential batch calls")
    void shouldReceiveAllInTwoSteps() throws Exception {
        queue = newQueue("test-two-step", baseConfig);

        for (int i = 0; i < 10; i++) {
            producerOf(queue).put(BatchInfo.newBuilder().setTickStart(i).build());
        }

        int totalCount = 0;

        // First receive: get 5
        try (StreamingBatch<BatchInfo> batch1 = reader().receiveBatch(5, 1, TimeUnit.SECONDS)) {
            assertThat(batch1.size()).isEqualTo(5);
            totalCount += batch1.size();
            batch1.commit();
        }

        // Second receive: get remaining 5
        try (StreamingBatch<BatchInfo> batch2 = reader().receiveBatch(5, 1, TimeUnit.SECONDS)) {
            assertThat(batch2.size()).isEqualTo(5);
            totalCount += batch2.size();
            batch2.commit();
        }

        assertThat(totalCount).isEqualTo(10);
    }

    // =========================================================================
    // Competing Consumers — One Takes at a Time
    // =========================================================================

    @Test
    @DisplayName("Competing consumers should receive concurrently while processing, with consecutive ranges")
    void shouldGuaranteeNonOverlappingRanges() throws Exception {
        queue = newQueue("test-competing", baseConfig);

        // Use 10 small messages — well within the 100 KB byte limit.
        int totalMessages = 10;
        for (int i = 0; i < totalMessages; i++) {
            producerOf(queue).put(BatchInfo.newBuilder().setTickStart(i).build());
        }

        // Each consumer receives a batch, then simulates processing time.
        // During processing, after it has left the queue, the other consumer can enter receiveBatch.
        // The window the second consumer has to reach its own batch in. What it must cover is not
        // computation but the change of turn: the first consumer leaves the queue, and the broker
        // then serves the next one.
        // That trip has been seen to take upwards of a tenth of a second on a loaded machine,
        // so the window is set an order of magnitude above it rather than above the arithmetic.
        long processingTimeMs = 500;
        long receiveTimeoutMs = 100; // Short timeout so an empty client buffer is retried quickly

        List<List<Long>> allBatches = new ArrayList<>();
        // Start and end of each simulated processing. Two of these overlapping is what "the other
        // consumer can receive while this one works" means, stated directly instead of inferred
        // from how long everything took.
        List<long[]> processingWindows = new ArrayList<>();
        // How many messages the two consumers have taken between them. It is the loop's exit
        // condition, so that an empty batch means "not yet" rather than "never".
        AtomicInteger consumed = new AtomicInteger();
        long consumeDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        // Evidence for the overlap assertion below, and only for it: how often each consumer drew
        // an empty batch before it got work, and when its first batch arrived. A failure that
        // names these tells whether the second consumer was late or never got in at all; a run
        // that passes says nothing.
        AtomicInteger nextSlot = new AtomicInteger();
        int[] emptyDraws = new int[2];
        long[] firstBatchNanos = { -1, -1 };
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch done = new CountDownLatch(2);
        // submit() says nothing about when a task actually starts. Were the second consumer to
        // begin only after the first had finished a batch, the first would take both and the
        // windows could not overlap — the test would report serialisation that never happened.
        // Both wait here until the other has arrived, so they enter receiveBatch together.
        CyclicBarrier bothReady = new CyclicBarrier(2);
        // One consumer of the queue per task: a consumer serves a single caller
        List<IInputQueueResource<BatchInfo>> consumers =
            List.of(consumerOf(queue, "persistence-1"), consumerOf(queue, "persistence-2"));

        Runnable consumer = () -> {
            int slot = nextSlot.getAndIncrement();
            IInputQueueResource<BatchInfo> own = consumers.get(slot);
            try {
                bothReady.await(10, TimeUnit.SECONDS);
                while (consumed.get() < totalMessages && System.nanoTime() < consumeDeadlineNanos) {
                    try (StreamingBatch<BatchInfo> batch = own.receiveBatch(5, receiveTimeoutMs, TimeUnit.MILLISECONDS)) {
                        if (batch.size() > 0) {
                            if (firstBatchNanos[slot] < 0) {
                                firstBatchNanos[slot] = System.nanoTime();
                            }
                            List<Long> batchTicks = new ArrayList<>();
                            for (BatchInfo msg : batch) {
                                batchTicks.add(msg.getTickStart());
                            }
                            synchronized (allBatches) {
                                allBatches.add(batchTicks);
                            }
                            consumed.addAndGet(batchTicks.size());
                            batch.commit();
                            // Simulate processing time — the OTHER consumer should be able
                            // to receive the next batch during this sleep.
                            long processingStart = System.nanoTime();
                            Thread.sleep(processingTimeMs);
                            synchronized (processingWindows) {
                                processingWindows.add(
                                    new long[] { processingStart, System.nanoTime() });
                            }
                        } else {
                            emptyDraws[slot]++;
                        }
                        // An empty batch does not mean the queue has run dry. The turn passes
                        // to the next consumer through the broker once the previous one has
                        // left, and the non-blocking drain sees only what has already been
                        // delivered to the client; either can outlast the receive timeout on a
                        // loaded machine. Leaving on the first empty batch would take a consumer
                        // that is merely early out of the run for good, and the remaining one
                        // would then process both batches one after the other — which reads
                        // exactly like the serialisation this test is meant to detect. The count
                        // of messages consumed says when there is genuinely nothing left.
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                // A broken or timed-out barrier leaves this consumer without work to do; the
                // latch below then reports that not both of them finished.
                throw new IllegalStateException("Consumer failed before or during receive", e);
            } finally {
                done.countDown();
            }
        };

        // nanoTime throughout: these are durations, and a clock correction during the run
        // would otherwise be able to turn an interval negative or make windows that lie one after
        // another look as if they overlapped.
        long wallStart = System.nanoTime();
        // The futures are kept because submit() files an exception in them instead of raising it.
        // countDown() runs in a finally block, so a consumer that died still counts as finished,
        // and every assertion below would go on to describe a run that never happened.
        Future<?> first = executor.submit(consumer);
        Future<?> second = executor.submit(consumer);

        boolean bothFinished = done.await(10, TimeUnit.SECONDS);
        long wallElapsedMs = (System.nanoTime() - wallStart) / 1_000_000;
        // shutdown() alone would only refuse new work and leave a stuck consumer running into
        // @AfterEach, which closes the queue underneath it. The JMS receive turns an interrupt
        // into InterruptedException, so shutdownNow() gets them out of it, and waiting for
        // termination keeps cleanup behind them.
        executor.shutdownNow();
        boolean consumersStopped = executor.awaitTermination(10, TimeUnit.SECONDS);

        for (Future<?> consumerResult : List.of(first, second)) {
            try {
                consumerResult.get();
            } catch (ExecutionException e) {
                throw new AssertionError("A consumer failed; the measurements below describe a run "
                    + "that did not happen as intended", e.getCause());
            }
        }

        // Checked before the wall clock is read as evidence: if a consumer never left its loop,
        // the elapsed time is the timeout above and says nothing about whether the two ran in
        // parallel. Reporting that as a parallelism failure would name the wrong cause.
        assertThat(bothFinished)
            .describedAs("Both consumers should finish within 10s")
            .isTrue();
        assertThat(consumersStopped)
            .describedAs("Consumers should have stopped before the queue is closed")
            .isTrue();

        // Verify: all messages received
        Set<Long> allReceived = new java.util.HashSet<>();
        synchronized (allBatches) {
            for (List<Long> batch : allBatches) {
                allReceived.addAll(batch);
            }
        }
        assertThat(allReceived).hasSize(totalMessages);

        // Verify: each batch is consecutive (monotonically increasing)
        synchronized (allBatches) {
            for (List<Long> batch : allBatches) {
                for (int i = 1; i < batch.size(); i++) {
                    assertThat(batch.get(i))
                        .describedAs("Batch elements should be consecutive")
                        .isEqualTo(batch.get(i - 1) + 1);
                }
            }
        }

        // Verify: processing happened concurrently, not sequentially. Two windows that overlap
        // show it directly; a wall-clock bound would have to sit between the parallel and the
        // sequential total and would move with the speed of the machine.
        List<long[]> windows;
        synchronized (processingWindows) {
            windows = new ArrayList<>(processingWindows);
        }
        // receiveBatch returns up to maxSize, stopping as soon as no message is immediately
        // available, so ten messages need not split into exactly two batches. Any two windows
        // that overlap show the property; how many there are does not matter.
        assertThat(windows)
            .describedAs("Concurrency needs at least two processing windows to compare")
            .hasSizeGreaterThanOrEqualTo(2);
        long widestOverlapNanos = Long.MIN_VALUE;
        for (int i = 0; i < windows.size(); i++) {
            for (int j = i + 1; j < windows.size(); j++) {
                widestOverlapNanos = Math.max(widestOverlapNanos,
                    Math.min(windows.get(i)[1], windows.get(j)[1])
                        - Math.max(windows.get(i)[0], windows.get(j)[0]));
            }
        }
        assertThat(widestOverlapNanos)
            .describedAs("Two processing windows should overlap, proving one consumer works while "
                + "the other receives; none of the %d windows did (closest pair %dms apart), so "
                + "processing was serialised. Elapsed time was %dms. First batch reached each "
                + "consumer after %s ms, after %s empty draws: a consumer that arrived late but "
                + "within the run points at the change of turn outgrowing the %dms processing "
                + "window, while one that never received points at the queue serving one consumer only.",
                windows.size(), -widestOverlapNanos / 1_000_000, wallElapsedMs,
                Arrays.toString(new long[] {
                    firstBatchNanos[0] < 0 ? -1 : (firstBatchNanos[0] - wallStart) / 1_000_000,
                    firstBatchNanos[1] < 0 ? -1 : (firstBatchNanos[1] - wallStart) / 1_000_000 }),
                Arrays.toString(emptyDraws), processingTimeMs)
            .isPositive();
    }

    // =========================================================================
    // Offer Tests
    // =========================================================================

    @Test
    @DisplayName("An Artemis queue does not support offering: it cannot refuse a message")
    void anArtemisQueueDoesNotSupportOffering() throws Exception {
        queue = newQueue("test-offer", baseConfig);
        IOutputQueueResource<BatchInfo> producer = producerOf(queue);
        BatchInfo message = BatchInfo.newBuilder().setTickStart(42).build();

        assertThatThrownBy(() -> producer.offer(message))
            .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("use put()");
        assertThatThrownBy(() -> producer.offer(message, 1, TimeUnit.SECONDS))
            .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> producer.offerAll(List.of(message)))
            .isInstanceOf(UnsupportedOperationException.class);

        // Nothing of it reached the queue
        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(1, 0, TimeUnit.SECONDS)) {
            assertThat(batch.size()).isZero();
        }
    }

    // =========================================================================
    // Backpressure Test
    // =========================================================================

    @Test
    @DisplayName("Should block put when byte limit is reached")
    // Filling the queue to capacity triggers an Artemis-internal WARN about address-full.
    @AllowLog(level = LogLevel.WARN, loggerPattern = "org\\.apache\\.activemq\\.artemis.*")
    void shouldBlockPutWhenFull() throws Exception {
        Config smallConfig = ConfigFactory.parseString("""
            max-size-bytes = 1500
            producer-window-size = 1
            """).withFallback(baseConfig);
        queue = newQueue("test-backpressure", smallConfig);

        fill(queue);

        // Next put should block — verify it blocks for at least 200ms
        AtomicBoolean putCompleted = new AtomicBoolean(false);
        Thread putThread = new Thread(() -> {
            try {
                producerOf(queue).put(BatchInfo.newBuilder().setTickStart(99).build());
                putCompleted.set(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        putThread.start();

        // Verify put doesn't complete within 200ms (pollDelay defers first check)
        await().pollDelay(200, TimeUnit.MILLISECONDS)
               .atMost(500, TimeUnit.MILLISECONDS)
               .until(() -> !putCompleted.get());

        // Receive one item to free space
        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertThat(batch.size()).isGreaterThan(0);
            batch.commit();
        }

        // Now put should complete
        await().atMost(5, TimeUnit.SECONDS).untilTrue(putCompleted);
        putThread.join(5000);
    }

    // =========================================================================
    // Interrupt Tests
    // =========================================================================

    /** A call into the queue that may throw, run on a thread of its own. */
    @FunctionalInterface
    private interface QueueCall {
        void run() throws Exception;
    }

    /**
     * Runs the call on a thread of its own, interrupts that thread once it waits inside the given
     * Artemis class, and returns what the call ended with. Waiting for the frame, not for a fixed
     * time, makes sure the interrupt reaches the wait it is meant for. The non-waiting drain of
     * {@code receiveBatch} waits briefly in the consumer as well, for the broker's answer, so a
     * wait inside it does not count.
     */
    private static Throwable interruptOnceWaitingIn(String artemisClass, QueueCall call) throws InterruptedException {
        return interruptOnceWaitingIn(artemisClass, 1, call);
    }

    /**
     * As {@link #interruptOnceWaitingIn(String, QueueCall)}, for a receive that waits while other
     * consumers wait as well: the interrupt comes once that many consumers wait.
     */
    private static Throwable interruptOnceWaitingIn(String artemisClass, int waitingConsumers, QueueCall call)
            throws InterruptedException {
        AtomicReference<Throwable> outcome = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                call.run();
            } catch (Throwable t) {
                outcome.set(t);
            }
        }, "interrupted-caller");
        caller.start();
        await().pollDelay(0, TimeUnit.MILLISECONDS).pollInterval(5, TimeUnit.MILLISECONDS)
            .atMost(5, TimeUnit.SECONDS).until(() -> isWaitingIn(caller, artemisClass)
                || consumersWaitingIn(artemisClass) >= waitingConsumers);
        caller.interrupt();
        caller.join(5000);
        assertThat(caller.isAlive()).describedAs("the call has ended").isFalse();
        return outcome.get();
    }

    /**
     * How many consumers wait inside the given Artemis class. A consumer calls the broker on a
     * thread of its own, so it is that thread which waits there, not the caller's.
     */
    private static long consumersWaitingIn(String className) {
        return Thread.getAllStackTraces().keySet().stream()
            .filter(thread -> thread.getName().startsWith("artemis-queue-consumer-"))
            .filter(thread -> isWaitingIn(thread, className))
            .count();
    }

    private static boolean isWaitingIn(Thread thread, String className) {
        Thread.State state = thread.getState();
        StackTraceElement[] stack = thread.getStackTrace();
        return (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING)
            && Arrays.stream(stack).anyMatch(frame -> frame.getClassName().equals(className))
            && Arrays.stream(stack).noneMatch(frame -> frame.getClassName().equals(ArtemisQueueConsumer.class.getName())
                && frame.getMethodName().equals("receiveAvailable"));
    }

    private static final String CONSUMER = "org.apache.activemq.artemis.core.client.impl.ClientConsumerImpl";
    private static final String PRODUCER_CREDITS = "org.apache.activemq.artemis.core.client.impl.ClientProducerCreditsImpl";

    @Test
    @DisplayName("A stop that interrupts a receive waiting for data ends it as an interrupt")
    void anInterruptWhileWaitingForDataEndsTheReceiveAsAnInterrupt() throws Exception {
        queue = newQueue("test-interrupt-data", baseConfig);

        Throwable outcome = interruptOnceWaitingIn(CONSUMER, () -> reader().receiveBatch(10, 30, TimeUnit.SECONDS));

        assertThat(outcome).isInstanceOf(InterruptedException.class)
            .hasMessage("receiveBatch() interrupted");
    }

    @Test
    @DisplayName("A stop that interrupts a receive waiting for its turn ends it as an interrupt")
    void anInterruptWhileWaitingForItsTurnEndsTheReceiveAsAnInterrupt() throws Exception {
        queue = newQueue("test-interrupt-turn", baseConfig);
        ArtemisQueueResource<BatchInfo> competitor = newQueue("test-interrupt-turn", baseConfig);
        try {
            // The first consumer has its turn while it waits for data; the competitor then waits for its own
            Thread holder = new Thread(() -> {
                try {
                    reader().receiveBatch(10, 30, TimeUnit.SECONDS).close();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "turn-holder");
            holder.start();
            await().pollDelay(0, TimeUnit.MILLISECONDS).pollInterval(5, TimeUnit.MILLISECONDS)
            .atMost(5, TimeUnit.SECONDS).until(() -> consumersWaitingIn(CONSUMER) == 1);

            Throwable outcome = interruptOnceWaitingIn(CONSUMER, 2,
                () -> consumerOf(competitor, "competitor").receiveBatch(10, 30, TimeUnit.SECONDS));

            assertThat(outcome).isInstanceOf(InterruptedException.class)
                .hasMessage("receiveBatch() interrupted");
            holder.interrupt();
            holder.join(5000);
        } finally {
            competitor.close();
        }
    }

    @Test
    @DisplayName("A stop that interrupts a put blocked by a full queue ends it as an interrupt")
    @AllowLog(level = LogLevel.WARN, loggerPattern = "org\\.apache\\.activemq\\.artemis.*")
    void anInterruptWhileAPutIsBlockedEndsItAsAnInterrupt() throws Exception {
        queue = fullQueue("test-interrupt-put");

        Throwable outcome = interruptOnceWaitingIn(PRODUCER_CREDITS,
            () -> producerOf(queue).put(BatchInfo.newBuilder().setTickStart(99).build()));

        assertThat(outcome).isInstanceOf(InterruptedException.class).hasMessage("put() interrupted");
    }

    /** A queue filled up to its byte limit, so that the next send waits for producer credits. */
    private ArtemisQueueResource<BatchInfo> fullQueue(String name) throws InterruptedException {
        Config smallConfig = ConfigFactory.parseString("""
            max-size-bytes = 1500
            producer-window-size = 1
            """).withFallback(baseConfig);
        ArtemisQueueResource<BatchInfo> full = newQueue(name, smallConfig);
        fill(full);
        return full;
    }

    /**
     * Puts messages into the queue until it says that a writer has to wait. The queue tells that
     * from the broker figures it refreshes in the background, so every put is followed by a wait
     * for the figures that show it: a put into a queue that is full already would block.
     */
    private void fill(ArtemisQueueResource<BatchInfo> queue) throws InterruptedException {
        IOutputQueueResource<BatchInfo> producer = producerOf(queue);
        await().atMost(10, TimeUnit.SECONDS).until(() -> addressSizeOf(queue) >= 0);
        while (queue.getWriteUsageState() != UsageState.WAITING) {
            long sizeBefore = addressSizeOf(queue);
            producer.put(BatchInfo.newBuilder().setTickStart(0).build());
            await().atMost(10, TimeUnit.SECONDS).until(() -> addressSizeOf(queue) > sizeBefore);
        }
    }

    /** The bytes the queue holds as its last refresh of the broker figures read them, -1 while it has none. */
    private static long addressSizeOf(ArtemisQueueResource<BatchInfo> queue) {
        Number size = queue.getMetrics().get("address_size_bytes");
        return size == null ? -1 : size.longValue();
    }

    // =========================================================================
    // Wrapper Tests
    // =========================================================================

    // =========================================================================
    // Several consumers on one queue
    // =========================================================================

    /** A consumer of its own on the queue, as a service gets one through its binding. */
    @SuppressWarnings("unchecked")
    private static IInputQueueResource<BatchInfo> consumerOf(ArtemisQueueResource<BatchInfo> queue, String service) {
        return (IInputQueueResource<BatchInfo>) queue.getWrappedResource(
            new ResourceContext(service, "input", IInputQueueResource.class, queue.getResourceName(), ConfigFactory.empty())).orElseThrow();
    }

    private static BatchInfo chunk(long tick) {
        return BatchInfo.newBuilder().setTickStart(tick).build();
    }

    private static List<Long> ticksOf(StreamingBatch<BatchInfo> batch) {
        List<Long> ticks = new ArrayList<>();
        batch.iterator().forEachRemaining(info -> ticks.add(info.getTickStart()));
        return ticks;
    }

    /**
     * What one consumer acknowledges is its own batch only. A second consumer that hands its batch
     * back gets it delivered again, although the first one committed in between.
     */
    @Test
    @DisplayName("A commit acknowledges the consumer's own batch, not the batch of another consumer")
    void aCommitAcknowledgesOnlyTheConsumersOwnBatch() throws Exception {
        queue = newQueue("test-own-commit", baseConfig);
        IInputQueueResource<BatchInfo> first = consumerOf(queue, "persistence-1");
        IInputQueueResource<BatchInfo> second = consumerOf(queue, "persistence-2");
        producerOf(queue).put(chunk(1));
        producerOf(queue).put(chunk(2));

        StreamingBatch<BatchInfo> firstBatch = first.receiveBatch(1, 5, TimeUnit.SECONDS);
        assertThat(firstBatch.size()).isEqualTo(1);
        try (StreamingBatch<BatchInfo> secondBatch = second.receiveBatch(1, 5, TimeUnit.SECONDS)) {
            assertThat(ticksOf(secondBatch)).containsExactly(2L);
            secondBatch.commit();
        }
        firstBatch.close();

        try (StreamingBatch<BatchInfo> again = second.receiveBatch(1, 5, TimeUnit.SECONDS)) {
            assertThat(ticksOf(again)).describedAs("the batch handed back comes again").containsExactly(1L);
            again.commit();
        }
    }

    /** What one consumer hands back is its own batch only: the batch of another stays with it. */
    @Test
    @DisplayName("Handing a batch back returns the consumer's own batch, not the batch of another consumer")
    void handingBackReturnsOnlyTheConsumersOwnBatch() throws Exception {
        queue = newQueue("test-own-rollback", baseConfig);
        IInputQueueResource<BatchInfo> first = consumerOf(queue, "persistence-1");
        IInputQueueResource<BatchInfo> second = consumerOf(queue, "persistence-2");
        producerOf(queue).put(chunk(1));
        producerOf(queue).put(chunk(2));

        StreamingBatch<BatchInfo> firstBatch = first.receiveBatch(1, 5, TimeUnit.SECONDS);
        StreamingBatch<BatchInfo> secondBatch = second.receiveBatch(1, 5, TimeUnit.SECONDS);
        firstBatch.close();
        assertThat(ticksOf(secondBatch)).containsExactly(2L);
        secondBatch.commit();
        secondBatch.close();

        try (StreamingBatch<BatchInfo> again = first.receiveBatch(1, 5, TimeUnit.SECONDS)) {
            assertThat(ticksOf(again)).containsExactly(1L);
            again.commit();
        }
        try (StreamingBatch<BatchInfo> nothing = first.receiveBatch(1, 500, TimeUnit.MILLISECONDS)) {
            assertThat(nothing.size()).describedAs("the committed batch does not come again").isZero();
        }
    }

    /** A consumer stopped while it waits for its first chunk can go on afterwards: its next commit succeeds. */
    @Test
    @DisplayName("After a stop while waiting for data the consumer's next commit succeeds")
    void afterAStopWhileWaitingForDataTheNextCommitSucceeds() throws Exception {
        queue = newQueue("test-stop-then-commit", baseConfig);
        IInputQueueResource<BatchInfo> consumer = consumerOf(queue, "persistence-1");

        Throwable outcome = interruptOnceWaitingIn(CONSUMER, () -> consumer.receiveBatch(10, 30, TimeUnit.SECONDS));
        assertThat(outcome).isInstanceOf(InterruptedException.class);

        producerOf(queue).put(chunk(1));
        try (StreamingBatch<BatchInfo> batch = consumer.receiveBatch(1, 5, TimeUnit.SECONDS)) {
            assertThat(ticksOf(batch)).containsExactly(1L);
            batch.commit();
        }
        try (StreamingBatch<BatchInfo> nothing = consumer.receiveBatch(1, 500, TimeUnit.MILLISECONDS)) {
            assertThat(nothing.size()).describedAs("the committed chunk does not come again").isZero();
        }
    }

    /** A consumer that is stopped ends its turn, so that the others can go on receiving. */
    @Test
    @DisplayName("After one consumer is stopped another one still receives")
    void afterOneConsumerIsStoppedAnotherStillReceives() throws Exception {
        queue = newQueue("test-stop-turn", baseConfig);
        IInputQueueResource<BatchInfo> stopped = consumerOf(queue, "persistence-1");
        IInputQueueResource<BatchInfo> other = consumerOf(queue, "persistence-2");

        Throwable outcome = interruptOnceWaitingIn(CONSUMER, () -> stopped.receiveBatch(10, 30, TimeUnit.SECONDS));
        assertThat(outcome).isInstanceOf(InterruptedException.class);

        producerOf(queue).put(chunk(1));
        try (StreamingBatch<BatchInfo> batch = other.receiveBatch(1, 5, TimeUnit.SECONDS)) {
            assertThat(ticksOf(batch)).containsExactly(1L);
            batch.commit();
        }
    }

    /** Runs a receive on a thread of its own and returns that thread once the consumer waits for its first chunk. */
    private static Thread receiveInBackground(IInputQueueResource<BatchInfo> consumer, int maxSize,
                                              AtomicReference<Object> outcome) {
        Thread receiver = new Thread(() -> {
            try (StreamingBatch<BatchInfo> batch = consumer.receiveBatch(maxSize, 30, TimeUnit.SECONDS)) {
                outcome.set(ticksOf(batch));
                batch.commit();
            } catch (Throwable t) {
                outcome.set(t);
            }
        }, "background-receiver");
        receiver.start();
        await().pollInterval(5, TimeUnit.MILLISECONDS).atMost(5, TimeUnit.SECONDS)
            .until(() -> consumersWaitingIn(CONSUMER) == 1);
        return receiver;
    }

    /** Whether a consumer has taken its first chunk and waits for more to join the batch. */
    private static boolean aConsumerWaitsForMore() {
        return Thread.getAllStackTraces().entrySet().stream()
            .filter(entry -> entry.getKey().getName().startsWith("artemis-queue-consumer-"))
            .anyMatch(entry -> Arrays.stream(entry.getValue()).anyMatch(frame ->
                frame.getClassName().equals(ArtemisQueueConsumer.class.getName())
                    && frame.getMethodName().equals("waitForMore")));
    }

    /**
     * A consumer that has taken the first chunk of a batch and finds no further one waiting stays
     * for the coalescing delay, so that chunks arriving in that time join the batch.
     */
    @Test
    @DisplayName("After the first chunk a consumer waits for more to join the batch")
    void afterTheFirstChunkAConsumerWaitsForMoreToJoinTheBatch() throws Exception {
        queue = newQueue("test-coalescing",
            ConfigFactory.parseString("coalescing-delay-ms = 500").withFallback(baseConfig));
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread receiver = receiveInBackground(consumerOf(queue, "persistence-1"), 10, outcome);

        producerOf(queue).put(chunk(1));
        await().pollInterval(5, TimeUnit.MILLISECONDS).atMost(5, TimeUnit.SECONDS)
            .until(ArtemisQueueResourceTest::aConsumerWaitsForMore);
        producerOf(queue).put(chunk(2));
        receiver.join(10_000);

        assertThat(outcome.get()).isEqualTo(List.of(1L, 2L));
    }

    /** A batch that is full after its first chunk has nothing to wait for, so it does not wait. */
    @Test
    @DisplayName("A batch that is full after its first chunk does not wait for more")
    void aBatchThatIsFullDoesNotWaitForMore() throws Exception {
        queue = newQueue("test-coalescing-full",
            ConfigFactory.parseString("coalescing-delay-ms = 60000").withFallback(baseConfig));
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread receiver = receiveInBackground(consumerOf(queue, "persistence-1"), 1, outcome);

        producerOf(queue).put(chunk(1));
        receiver.join(5_000);

        assertThat(outcome.get()).isEqualTo(List.of(1L));
    }

    /**
     * A consumer stopped while it waits for more chunks to join the first one has taken that first
     * chunk already. It hands it back, so that it is delivered again and not acknowledged later
     * together with another batch.
     */
    @Test
    @DisplayName("A stop during the coalescing delay hands back the chunk already taken")
    void aStopDuringTheCoalescingDelayHandsBackWhatWasTaken() throws Exception {
        queue = newQueue("test-stop-coalescing",
            ConfigFactory.parseString("coalescing-delay-ms = 60000").withFallback(baseConfig));
        IInputQueueResource<BatchInfo> other = consumerOf(queue, "persistence-2");
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread receiver = receiveInBackground(consumerOf(queue, "persistence-1"), 10, outcome);

        producerOf(queue).put(chunk(1));
        await().pollInterval(5, TimeUnit.MILLISECONDS).atMost(5, TimeUnit.SECONDS)
            .until(ArtemisQueueResourceTest::aConsumerWaitsForMore);
        receiver.interrupt();
        receiver.join(5_000);
        assertThat(outcome.get()).isInstanceOf(InterruptedException.class);

        try (StreamingBatch<BatchInfo> again = other.receiveBatch(1, 5, TimeUnit.SECONDS)) {
            assertThat(ticksOf(again)).describedAs("the chunk taken before the stop comes again").containsExactly(1L);
            again.commit();
        }
    }

    /** A chunk with a long, repetitive part, so that compressing it shows in its size. */
    private static BatchInfo compressibleChunk(long tick) {
        return BatchInfo.newBuilder().setTickStart(tick).setStoragePath("chunk-data-".repeat(5_000)).build();
    }

    /**
     * With compression switched on the resource compresses a chunk before it sends it and unpacks
     * it on receipt: the service gets the chunk it was sent, and the broker holds fewer bytes.
     */
    @Test
    @DisplayName("With compression a chunk arrives unchanged and takes less room in the broker")
    void withCompressionAChunkArrivesUnchangedAndTakesLessRoom() throws Exception {
        Config compressing = ConfigFactory.parseString("compression { enabled = true, codec = zstd, level = 3 }")
            .withFallback(baseConfig);
        queue = newQueue("test-compression", compressing);
        BatchInfo sent = compressibleChunk(1);

        producerOf(queue).put(sent);

        await().atMost(10, TimeUnit.SECONDS).until(() -> addressSizeOf(queue) > 0);
        assertThat(addressSizeOf(queue))
            .describedAs("bytes the broker holds for a chunk of %d bytes", sent.getSerializedSize())
            .isLessThan(sent.getSerializedSize() / 2);
        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(1, 5, TimeUnit.SECONDS)) {
            assertThat(batch.iterator().next()).isEqualTo(sent);
            batch.commit();
        }
    }

    /**
     * A resource unpacks what it receives by what the message is, whatever its own setting: a
     * queue may hold compressed and uncompressed chunks side by side, as when two nodes are
     * configured differently.
     */
    @Test
    @DisplayName("A resource without compression reads what a resource with compression sent")
    void aResourceWithoutCompressionReadsWhatOneWithCompressionSent() throws Exception {
        queue = newQueue("test-compression-mixed", baseConfig);
        ArtemisQueueResource<BatchInfo> compressing = newQueue("test-compression-mixed",
            ConfigFactory.parseString("compression { enabled = true, codec = zstd, level = 3 }").withFallback(baseConfig));
        try {
            producerOf(compressing).put(compressibleChunk(1));
            producerOf(queue).put(compressibleChunk(2));

            try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(10, 5, TimeUnit.SECONDS)) {
                assertThat(ticksOf(batch)).containsExactly(1L, 2L);
                batch.commit();
            }
        } finally {
            compressing.close();
        }
    }

    /**
     * A resource whose broker runs in another process reaches it over the network: it sets the
     * queue's rules, sends, receives, hands back and acknowledges as it does in-process.
     */
    @Test
    @DisplayName("A resource connected over the network sends, hands back and acknowledges")
    void aResourceConnectedOverTheNetworkSendsHandsBackAndAcknowledges() throws Exception {
        queue = newQueue("test-network", overNetwork.withFallback(baseConfig));
        producerOf(queue).put(chunk(1));
        producerOf(queue).put(chunk(2));
        await().atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(queue.getReadUsageState()).isEqualTo(IResource.UsageState.ACTIVE));

        try (StreamingBatch<BatchInfo> handedBack = reader().receiveBatch(10, 5, TimeUnit.SECONDS)) {
            assertThat(ticksOf(handedBack)).containsExactly(1L, 2L);
        }
        try (StreamingBatch<BatchInfo> again = reader().receiveBatch(10, 5, TimeUnit.SECONDS)) {
            assertThat(ticksOf(again)).describedAs("the batch handed back comes again").containsExactly(1L, 2L);
            again.commit();
        }
        await().atMost(10, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(queue.getReadUsageState()).isEqualTo(IResource.UsageState.WAITING));
    }

    /**
     * A resource in the broker's own process and one connected over the network share the queue
     * as two processes do: while a consumer of one takes, a consumer of the other gets nothing.
     */
    @Test
    @DisplayName("Consumers in the broker's process and over the network take one at a time")
    void consumersInProcessAndOverTheNetworkTakeOneAtATime() throws Exception {
        Config waitingForMore = ConfigFactory.parseString("coalescing-delay-ms = 60000").withFallback(baseConfig);
        queue = newQueue("test-network-turn", waitingForMore);
        ArtemisQueueResource<BatchInfo> remote =
            newQueue("test-network-turn", overNetwork.withFallback(waitingForMore));
        try {
            AtomicReference<Object> outcome = new AtomicReference<>();
            Thread taking = receiveInBackground(consumerOf(remote, "persistence-remote"), 10, outcome);
            producerOf(queue).put(chunk(1));
            await().pollInterval(5, TimeUnit.MILLISECONDS).atMost(5, TimeUnit.SECONDS)
                .until(ArtemisQueueResourceTest::aConsumerWaitsForMore);

            producerOf(queue).put(chunk(2));
            try (StreamingBatch<BatchInfo> beside = reader().receiveBatch(1, 500, TimeUnit.MILLISECONDS)) {
                assertThat(ticksOf(beside)).describedAs("taken beside the consumer whose turn it is").isEmpty();
            }
            taking.interrupt();
            taking.join(5_000);
        } finally {
            remote.close();
        }
    }

    /**
     * Only one consumer takes chunks at a time, whichever resource it belongs to. A resource that
     * connects to the queue while a consumer is taking, as a second process would, does not give
     * its own consumer a turn beside the first.
     */
    @Test
    @DisplayName("A resource that joins while a consumer is taking does not let a second consumer take beside it")
    void aResourceJoiningWhileAConsumerTakesDoesNotLetASecondOneTake() throws Exception {
        Config waitingForMore = ConfigFactory.parseString("coalescing-delay-ms = 60000").withFallback(baseConfig);
        queue = newQueue("test-join-while-taking", waitingForMore);
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread taking = receiveInBackground(consumerOf(queue, "persistence-1"), 10, outcome);
        producerOf(queue).put(chunk(1));
        await().pollInterval(5, TimeUnit.MILLISECONDS).atMost(5, TimeUnit.SECONDS)
            .until(ArtemisQueueResourceTest::aConsumerWaitsForMore);

        ArtemisQueueResource<BatchInfo> joining = newQueue("test-join-while-taking", waitingForMore);
        try {
            producerOf(queue).put(chunk(2));
            try (StreamingBatch<BatchInfo> beside =
                     consumerOf(joining, "persistence-2").receiveBatch(1, 500, TimeUnit.MILLISECONDS)) {
                assertThat(ticksOf(beside)).describedAs("taken beside the consumer whose turn it is").isEmpty();
            }
        } finally {
            taking.interrupt();
            taking.join(5_000);
            joining.close();
        }
    }

    /**
     * A consumer whose connection breaks while it is taking, as when its process dies, holds
     * nothing back: the broker ends its turn, and what it had taken goes to the next consumer.
     */
    @Test
    @DisplayName("When the connection of a consumer breaks while it is taking, the next consumer gets its chunks")
    void whenAConsumersConnectionBreaksTheNextConsumerGetsItsChunks() throws Exception {
        queue = newQueue("test-broken-connection", baseConfig);
        producerOf(queue).put(chunk(1));
        try (ActiveMQConnectionFactory otherProcess = new ActiveMQConnectionFactory("vm://1?consumerWindowSize=0");
             Connection breaking = otherProcess.createConnection("tester", "secret")) {
            breaking.start();
            Session session = breaking.createSession(true, Session.SESSION_TRANSACTED);
            MessageConsumer takingConsumer = session.createConsumer(session.createQueue("test-broken-connection"));
            assertThat(takingConsumer.receive(5_000)).describedAs("the consumer takes the first chunk").isNotNull();

            producerOf(queue).put(chunk(2));
            try (StreamingBatch<BatchInfo> beside = reader().receiveBatch(1, 500, TimeUnit.MILLISECONDS)) {
                assertThat(ticksOf(beside)).describedAs("taken beside the consumer whose turn it is").isEmpty();
            }
        }

        List<Long> received = new ArrayList<>();
        while (received.size() < 2) {
            try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(10, 5, TimeUnit.SECONDS)) {
                assertThat(batch.size()).describedAs("chunks still to come").isPositive();
                received.addAll(ticksOf(batch));
                batch.commit();
            }
        }
        assertThat(received).containsExactlyInAnyOrder(1L, 2L);
    }

    /**
     * A batch that had to wait for its first chunk still takes as many chunks as it was asked
     * for. The three chunks reach the queue together, in one transaction, so that the others are
     * there when the first one has been taken.
     */
    @Test
    @DisplayName("A batch that waited for its first chunk holds as many chunks as asked for")
    void aBatchThatWaitedHoldsAsManyChunksAsAskedFor() throws Exception {
        queue = newQueue("test-full-batch-after-wait", baseConfig);
        IInputQueueResource<BatchInfo> consumer = consumerOf(queue, "persistence-1");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (ActiveMQConnectionFactory factory = new ActiveMQConnectionFactory("vm://1");
             Connection connection = factory.createConnection("tester", "secret");
             Session session = connection.createSession(true, Session.SESSION_TRANSACTED)) {
            Future<List<Long>> received = executor.submit(() -> {
                try (StreamingBatch<BatchInfo> batch = consumer.receiveBatch(3, 10, TimeUnit.SECONDS)) {
                    List<Long> ticks = ticksOf(batch);
                    batch.commit();
                    return ticks;
                }
            });
            await().pollInterval(5, TimeUnit.MILLISECONDS).atMost(5, TimeUnit.SECONDS)
                .until(() -> consumersWaitingIn(CONSUMER) == 1);

            MessageProducer producer = session.createProducer(session.createQueue("test-full-batch-after-wait"));
            for (long tick = 1; tick <= 3; tick++) {
                BytesMessage message = session.createBytesMessage();
                message.writeBytes(Any.pack(chunk(tick)).toByteArray());
                producer.send(message);
            }
            session.commit();

            assertThat(received.get(10, TimeUnit.SECONDS)).containsExactly(1L, 2L, 3L);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Every binding gets a consumer or a producer of its own, whose errors are the binding's")
    void shouldProvideWrappedResources() throws Exception {
        queue = newQueue("test-wrappers", baseConfig);

        @SuppressWarnings("unchecked")
        IOutputQueueResource<BatchInfo> producer = (IOutputQueueResource<BatchInfo>) queue.getWrappedResource(
            new ResourceContext("engine", "port", IOutputQueueResource.class, "test-wrappers", ConfigFactory.empty())).orElseThrow();

        @SuppressWarnings("unchecked")
        IInputQueueResource<BatchInfo> consumer = (IInputQueueResource<BatchInfo>) queue.getWrappedResource(
            new ResourceContext("persistence", "port", IInputQueueResource.class, "test-wrappers", ConfigFactory.empty())).orElseThrow();

        // The binding is the object that holds the session and records its errors, so the status
        // API shows those errors at the binding
        assertThat(producer).isInstanceOf(ArtemisQueueProducer.class);
        assertThat(consumer).isInstanceOf(ArtemisQueueConsumer.class);

        producer.put(BatchInfo.newBuilder().setTickStart(555).build());

        try (StreamingBatch<BatchInfo> batch = consumer.receiveBatch(1, 5, TimeUnit.SECONDS)) {
            assertThat(batch.size()).isEqualTo(1);
            assertThat(batch.iterator().next().getTickStart()).isEqualTo(555);
            batch.commit();
        }
    }

    @Test
    @DisplayName("A binding reports the messages it sent and the messages it received")
    void aBindingReportsTheMessagesItSentAndReceived() throws Exception {
        queue = newQueue("test-binding-metrics", baseConfig);
        IOutputQueueResource<BatchInfo> producer = producerOf(queue);
        IInputQueueResource<BatchInfo> consumer = reader();

        producer.put(chunk(1));
        producer.putAll(List.of(chunk(2), chunk(3)));
        try (StreamingBatch<BatchInfo> batch = consumer.receiveBatch(10, 5, TimeUnit.SECONDS)) {
            assertThat(ticksOf(batch)).containsExactly(1L, 2L, 3L);
            batch.commit();
        }

        assertThat(((IMonitorable) producer).getMetrics().get("messages_sent").longValue()).isEqualTo(3L);
        assertThat(((IMonitorable) consumer).getMetrics().get("messages_consumed").longValue()).isEqualTo(3L);
    }

    @Test
    @DisplayName("Should return WAITING on empty queue for input, ACTIVE for output")
    void shouldReturnCorrectUsageState() throws Exception {
        queue = newQueue("test-usage", baseConfig);

        // Empty queue: input waits for data, output has space, once the broker figures are read
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(queue.getReadUsageState()).isEqualTo(UsageState.WAITING);
            assertThat(queue.getWriteUsageState()).isEqualTo(UsageState.ACTIVE);
        });

        // Add a message: input is active, output still has space
        producerOf(queue).put(BatchInfo.newBuilder().setTickStart(1).build());
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(queue.getReadUsageState()).isEqualTo(UsageState.ACTIVE);
            assertThat(queue.getWriteUsageState()).isEqualTo(UsageState.ACTIVE);
        });
    }

    @Test
    @DisplayName("The bytes and messages the queue holds appear in its metrics after a refresh of the broker figures")
    void theBrokerFiguresAppearInTheMetricsAfterARefresh() throws Exception {
        queue = newQueue("test-broker-figures", baseConfig);

        producerOf(queue).put(chunk(1));
        producerOf(queue).put(chunk(2));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            Map<String, Number> metrics = queue.getMetrics();
            assertThat(metrics.get("message_count")).isEqualTo(2L);
            assertThat(metrics.get("address_size_bytes").longValue()).isPositive();
        });
    }

    @Test
    @DisplayName("A closed queue keeps no broker figures: the two metrics are left out and its state is FAILED")
    void aClosedQueueKeepsNoBrokerFigures() throws Exception {
        ArtemisQueueResource<BatchInfo> closed = newQueue("test-closed-figures", baseConfig);
        await().atMost(10, TimeUnit.SECONDS).until(() -> addressSizeOf(closed) >= 0);

        closed.close();

        assertThat(closed.getMetrics()).doesNotContainKeys("message_count", "address_size_bytes");
        assertThat(closed.getReadUsageState()).isEqualTo(UsageState.FAILED);
        assertThat(closed.getWriteUsageState()).isEqualTo(UsageState.FAILED);
        await().atMost(5, TimeUnit.SECONDS).until(() -> Thread.getAllStackTraces().keySet().stream()
            .noneMatch(thread -> thread.getName().equals("artemis-queue-figures-test-closed-figures")));
    }

    @Test
    @DisplayName("Should return WAITING for output when byte limit is reached")
    void shouldReturnWaitingWhenFull() throws Exception {
        Config smallConfig = ConfigFactory.parseString("max-size-bytes = 1500")
            .withFallback(baseConfig);
        queue = newQueue("test-usage-full", smallConfig);

        fill(queue);

        assertThat(queue.getWriteUsageState()).isEqualTo(UsageState.WAITING);
        assertThat(queue.getReadUsageState()).isEqualTo(UsageState.ACTIVE);
    }

    // =========================================================================
    // Memory Estimation Tests
    // =========================================================================

    @Test
    @DisplayName("Should estimate minimal heap usage for off-heap queue")
    void shouldEstimateMinimalHeap() throws Exception {
        queue = newQueue("test-memory", baseConfig);

        SimulationParameters params = new SimulationParameters(new int[] {800, 600}, 1, 5, 10, 1,
                new EstimateAssumptions(0.002, 1.0, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.COMPRESSED_REFERENCES, 0);
        List<MemoryEstimate> estimates = queue.estimateWorstCaseMemory(params);

        assertThat(estimates).hasSize(1);
        MemoryEstimate estimate = estimates.get(0);
        assertThat(estimate.componentName()).isEqualTo("test-memory");
        assertThat(estimate.category()).isEqualTo(MemoryEstimate.Category.QUEUE);

        // Off-heap queue should estimate much less than an in-memory queue holding 10 chunks
        long inMemoryEstimate = 10L * params.estimateBytesPerChunk();
        assertThat(estimate.estimatedBytes()).isLessThan(inMemoryEstimate);

        // Should be roughly 2 × chunkSize + 64KB sessions
        long expectedApprox = 2 * params.estimateBytesPerChunk() + 64 * 1024;
        assertThat(estimate.estimatedBytes()).isEqualTo(expectedApprox);
    }

    // =========================================================================
    // PutAll Test
    // =========================================================================

    @Test
    @DisplayName("Should putAll and receive all")
    void shouldPutAllAndReceiveAll2() throws Exception {
        queue = newQueue("test-putall", baseConfig);

        List<BatchInfo> messages = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            messages.add(BatchInfo.newBuilder().setTickStart(i * 100).build());
        }

        producerOf(queue).putAll(messages);

        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(10, 5, TimeUnit.SECONDS)) {
            assertThat(batch.size()).isEqualTo(5);
            List<BatchInfo> items = new ArrayList<>();
            batch.iterator().forEachRemaining(items::add);
            assertThat(items.get(0).getTickStart()).isEqualTo(0);
            assertThat(items.get(4).getTickStart()).isEqualTo(400);
            batch.commit();
        }
    }

    // =========================================================================
    // Large Message Tests (>100KB triggers Artemis large message handling)
    // =========================================================================

    @Test
    @DisplayName("Should put and receive a large message (>100KB) via streaming batch")
    void shouldPutAndReceiveLargeMessage() throws Exception {
        Config largeConfig = ConfigFactory.parseString("max-size-bytes = 200000000")
            .withFallback(baseConfig);
        queue = newQueue("test-large-msg", largeConfig);

        // Create a message well above 100KB (Artemis default minLargeMessageSize)
        // Use 10MB to ensure large message handling is triggered
        String largePath = "x".repeat(10_000_000); // 10MB string
        BatchInfo msg = BatchInfo.newBuilder()
            .setTickStart(42)
            .setTickEnd(84)
            .setStoragePath(largePath)
            .build();

        producerOf(queue).put(msg);

        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(1, 5, TimeUnit.SECONDS)) {
            assertThat(batch.size()).isEqualTo(1);
            BatchInfo received = batch.iterator().next();
            assertThat(received.getTickStart()).isEqualTo(42);
            assertThat(received.getTickEnd()).isEqualTo(84);
            assertThat(received.getStoragePath()).hasSize(10_000_000);
            batch.commit();
        }
    }

    // =========================================================================
    // Startup Purge Tests
    // =========================================================================

    @Test
    @DisplayName("Should purge stale messages from previous run on startup")
    void shouldPurgeStaleMessagesOnStartup() throws Exception {
        String queueName = "test-purge-startup";

        // Phase 1: Create queue and send a message, then close (message persists in journal)
        var firstQueue = newQueue(queueName, baseConfig);
        producerOf(firstQueue).put(BatchInfo.newBuilder().setTickStart(999).build());
        firstQueue.close();

        // Phase 2: Recreate — stale message should be purged automatically
        queue = newQueue(queueName, baseConfig);

        // Verify queue is empty (stale message was purged)
        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(1, 0, TimeUnit.MILLISECONDS)) {
            assertThat(batch.size()).isZero();
        }

        // Verify normal operation: new messages work fine
        producerOf(queue).put(BatchInfo.newBuilder().setTickStart(1000).build());
        try (StreamingBatch<BatchInfo> batch = reader().receiveBatch(1, 5, TimeUnit.SECONDS)) {
            assertThat(batch.size()).isEqualTo(1);
            assertThat(batch.iterator().next().getTickStart()).isEqualTo(1000);
            batch.commit();
        }
    }

    /**
     * A node that only persists what the engine of another node sends joins the queue with
     * empty-on-start = false. Its start leaves the chunks that wait there.
     */
    @Test
    @DisplayName("A resource that does not empty the queue on start leaves the waiting chunks alone")
    void aResourceThatDoesNotEmptyOnStartLeavesTheWaitingChunksAlone() throws Exception {
        queue = newQueue("test-join-to-persist", baseConfig);
        producerOf(queue).put(chunk(1));
        producerOf(queue).put(chunk(2));

        ArtemisQueueResource<BatchInfo> joining = newQueue("test-join-to-persist",
            ConfigFactory.parseString("empty-on-start = false").withFallback(baseConfig));
        try {
            try (StreamingBatch<BatchInfo> batch =
                     consumerOf(joining, "persistence-2").receiveBatch(10, 5, TimeUnit.SECONDS)) {
                assertThat(ticksOf(batch)).describedAs("the chunks that waited when the resource joined")
                    .containsExactly(1L, 2L);
                batch.commit();
            }
        } finally {
            joining.close();
        }
    }
}
