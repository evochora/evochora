package org.evochora.datapipeline.resources.broker;

import java.util.concurrent.atomic.AtomicLong;
import org.evochora.datapipeline.resources.AbstractResource;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Callable;
import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.IInputQueueResource;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.datapipeline.api.resources.topics.ITopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.api.resources.topics.TopicMessage;
import org.evochora.datapipeline.resources.queues.ArtemisQueueResource;
import org.evochora.datapipeline.resources.topics.ArtemisTopicResource;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.FailOnLog;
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

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests what the Artemis queue and topic do while their broker is away and once it is back. The
 * broker of these tests accepts network connections and is stopped and started again in the
 * middle of a test, as the node that runs the brokers would be restarted; the resources reach
 * it over the network.
 * <p>
 * A resource sits such an outage out: sending returns once the message is accepted, receiving
 * waits out its timeout and returns nothing, and neither throws. The resource reports the outage
 * once and its end once; a test fails on any further warning.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
@AllowLog(level = LogLevel.ERROR, loggerPattern = "io\\.netty\\.util\\.ResourceLeakDetector")
class BrokerOutageIntegrationTest {

    private static final int SERVER_ID = 8;
    /** The wait of a call that is meant to end while the broker is away. */
    private static final long SHORT_WAIT_MS = 10;
    private static Config brokerConfig;
    private static String brokerUrl;

    private final List<AutoCloseable> resources = new ArrayList<>();

    /** Runs the call that waits for the broker, so that the test can bring the broker back meanwhile. */
    private final ExecutorService caller = Executors.newSingleThreadExecutor();

    @BeforeAll
    static void startBroker(@TempDir Path dataDirectory) throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        String directory = dataDirectory.toString().replace("\\", "/");
        brokerConfig = ConfigFactory.parseString("""
            enabled = true
            serverId = %d
            username = "tester"
            password = "secret"
            network {
                enabled = true
                host = "127.0.0.1"
                port = %d
            }
            dataDirectory = "%s"
            persistenceEnabled = true
            forceWritesToDisk = true
            journalRetention {
                enabled = true
                directory = "%s/history"
                periodDays = 0
                maxBytes = 0
            }
            maxDiskUsage = -1
            addressSettings {
                redeliveryDelayMs = 0
                redeliveryMultiplier = 1.0
                maxRedeliveryDelayMs = 0
                maxSizeBytes = 20971520
                pageSizeBytes = 1048576
            }
            """.formatted(SERVER_ID, port, directory, directory));
        EmbeddedBrokerRegistry.ensureStarted(brokerConfig);
        brokerUrl = "tcp://127.0.0.1:" + port + "?retryInterval=20";
    }

    @AfterAll
    static void stopBroker() throws Exception {
        EmbeddedBrokerRegistry.resetForTesting();
    }

    @AfterEach
    void closeResources() throws Exception {
        // Ends a call that still waits for the broker, should a test have failed before it returned
        caller.shutdownNow();
        EmbeddedBrokerRegistry.ensureStarted(brokerConfig);
        for (AutoCloseable resource : resources) {
            resource.close();
        }
    }

    // =========================================================================
    // Queue
    // =========================================================================

    @Test
    @DisplayName("A chunk put while the broker is away arrives once the broker is back")
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.WARN, messagePattern = ".*'outage-put'.* is disturbed and keeps trying: .*")
    @ExpectLog(level = LogLevel.INFO, messagePattern = ".*'outage-put'.* works again after .*")
    void aChunkPutWhileTheBrokerIsAwayArrivesOnceItIsBack() throws Exception {
        ArtemisQueueResource<BatchInfo> queue = queue("outage-put");
        IInputQueueResource<BatchInfo> consumer = consumerOf(queue);

        whileTheBrokerIsAway(queue, () -> {
            queue.put(chunk(1));
            return null;
        });

        try (StreamingBatch<BatchInfo> batch = consumer.receiveBatch(10, 10, TimeUnit.SECONDS)) {
            assertThat(ticksOf(batch)).containsExactly(1L);
            batch.commit();
        }
    }

    @Test
    @DisplayName("A receive while the broker is away neither fails nor returns early, and no chunk is lost")
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.WARN, messagePattern = ".*'outage-receive'.* is disturbed and keeps trying: .*")
    @ExpectLog(level = LogLevel.INFO, messagePattern = ".*'outage-receive'.* works again after .*")
    void aReceiveWhileTheBrokerIsAwayNeitherFailsNorReturnsEarly() throws Exception {
        ArtemisQueueResource<BatchInfo> queue = queue("outage-receive");
        IInputQueueResource<BatchInfo> consumer = consumerOf(queue);
        queue.put(chunk(1));

        // The receive waits for the broker, beyond its own timeout if need be, and brings the
        // chunk once the broker is back, or returns empty at its timeout; it does not throw
        List<Long> received = new ArrayList<>();
        try (StreamingBatch<BatchInfo> batch = whileTheBrokerIsAway(queue,
                () -> consumer.receiveBatch(10, 10, TimeUnit.SECONDS))) {
            received.addAll(ticksOf(batch));
            if (batch.size() > 0) {
                batch.commit();
            }
        }
        if (received.isEmpty()) {
            try (StreamingBatch<BatchInfo> batch = consumer.receiveBatch(10, 10, TimeUnit.SECONDS)) {
                received.addAll(ticksOf(batch));
                batch.commit();
            }
        }
        assertThat(received).describedAs("the chunk the broker kept, received once").containsExactly(1L);
        try (StreamingBatch<BatchInfo> none = consumer.receiveBatch(10, 0, TimeUnit.MILLISECONDS)) {
            assertThat(none.size()).describedAs("chunks left in the queue").isZero();
        }
    }

    @Test
    @DisplayName("A receive whose wait ends while the broker is away returns without a failure, and no chunk is lost")
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.WARN, messagePattern = ".*'outage-receive-short'.* is disturbed and keeps trying: .*")
    @ExpectLog(level = LogLevel.INFO, messagePattern = ".*'outage-receive-short'.* works again after .*")
    void aReceiveWhoseWaitEndsWhileTheBrokerIsAwayReturnsWithoutAFailure() throws Exception {
        ArtemisQueueResource<BatchInfo> queue = queue("outage-receive-short");
        IInputQueueResource<BatchInfo> consumer = consumerOf(queue);
        queue.put(chunk(1));

        // The receive returns empty when its wait has ended, or waits on for the broker and
        // brings the chunk; it does not throw
        List<Long> received = new ArrayList<>();
        try (StreamingBatch<BatchInfo> batch = whenItsWaitEndsWhileTheBrokerIsAway(queue, SHORT_WAIT_MS,
                () -> consumer.receiveBatch(10, SHORT_WAIT_MS, TimeUnit.MILLISECONDS))) {
            received.addAll(ticksOf(batch));
            if (batch.size() > 0) {
                batch.commit();
            }
        }
        if (received.isEmpty()) {
            try (StreamingBatch<BatchInfo> batch = consumer.receiveBatch(10, 10, TimeUnit.SECONDS)) {
                received.addAll(ticksOf(batch));
                batch.commit();
            }
        }
        assertThat(received).describedAs("the chunk the broker kept, received once").containsExactly(1L);
        try (StreamingBatch<BatchInfo> none = consumer.receiveBatch(10, 0, TimeUnit.MILLISECONDS)) {
            assertThat(none.size()).describedAs("chunks left in the queue").isZero();
        }
    }

    @Test
    @DisplayName("A batch held while the broker was away cannot be committed and is delivered again")
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.WARN, messagePattern = ".*'outage-held'.* is disturbed and keeps trying: .*")
    @ExpectLog(level = LogLevel.INFO, messagePattern = ".*'outage-held'.* works again after .*")
    void aBatchHeldWhileTheBrokerWasAwayIsDeliveredAgain() throws Exception {
        ArtemisQueueResource<BatchInfo> queue = queue("outage-held");
        IInputQueueResource<BatchInfo> consumer = consumerOf(queue);
        queue.put(chunk(1));
        StreamingBatch<BatchInfo> held = consumer.receiveBatch(10, 5, TimeUnit.SECONDS);
        assertThat(held.size()).isEqualTo(1);

        brokerAwayUntilNoticedBy(queue);
        queue.put(chunk(2));

        assertThatThrownBy(held::commit).isInstanceOf(RuntimeException.class);
        held.close();
        List<Long> received = new ArrayList<>();
        while (received.size() < 2) {
            try (StreamingBatch<BatchInfo> batch = consumer.receiveBatch(10, 10, TimeUnit.SECONDS)) {
                assertThat(batch.size()).describedAs("chunks still to come").isPositive();
                received.addAll(ticksOf(batch));
                batch.commit();
            }
        }
        assertThat(received).containsExactlyInAnyOrder(1L, 2L);
    }

    // =========================================================================
    // Topic
    // =========================================================================

    @Test
    @DisplayName("A message sent to the topic while the broker is away arrives once the broker is back")
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.WARN, messagePattern = ".*'outage-send'.* is disturbed and keeps trying: .*")
    @ExpectLog(level = LogLevel.INFO, messagePattern = ".*'outage-send'.* works again after .*")
    void aMessageSentWhileTheBrokerIsAwayArrivesOnceItIsBack() throws Exception {
        ArtemisTopicResource<BatchInfo> topic = topic("outage-send");
        ITopicWriter<BatchInfo> writer = writerOf(topic);
        ITopicReader<BatchInfo, jakarta.jms.Message> reader = readerOf(topic);
        topic.setSimulationRun("RUN");

        whileTheBrokerIsAway(topic, () -> {
            writer.send(chunk(1));
            return null;
        });

        TopicMessage<BatchInfo, jakarta.jms.Message> message = reader.poll(10, TimeUnit.SECONDS);
        assertThat(message).isNotNull();
        assertThat(message.payload().getTickStart()).isEqualTo(1L);
        reader.ack(message);
    }

    @Test
    @DisplayName("A poll while the broker is away does not fail, and an unacknowledged message comes again")
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.WARN, messagePattern = ".*'outage-poll'.* is disturbed and keeps trying: .*")
    @ExpectLog(level = LogLevel.INFO, messagePattern = ".*'outage-poll'.* works again after .*")
    void aPollWhileTheBrokerIsAwayDoesNotFailAndAnUnacknowledgedMessageComesAgain() throws Exception {
        ArtemisTopicResource<BatchInfo> topic = topic("outage-poll");
        ITopicWriter<BatchInfo> writer = writerOf(topic);
        ITopicReader<BatchInfo, jakarta.jms.Message> reader = readerOf(topic);
        topic.setSimulationRun("RUN");
        writer.send(chunk(1));
        assertThat(reader.poll(5, TimeUnit.SECONDS)).describedAs("the message, left unacknowledged").isNotNull();

        // The poll waits for the broker, beyond its own timeout if need be, and brings the
        // message again once the broker is back, or returns nothing at its timeout; it does not throw
        TopicMessage<BatchInfo, jakarta.jms.Message> again = whileTheBrokerIsAway(topic,
            () -> reader.poll(10, TimeUnit.SECONDS));

        if (again == null) {
            again = reader.poll(10, TimeUnit.SECONDS);
        }
        assertThat(again).describedAs("the unacknowledged message, delivered again").isNotNull();
        assertThat(again.payload().getTickStart()).isEqualTo(1L);
        reader.ack(again);
    }

    @Test
    @DisplayName("A poll whose wait ends while the broker is away returns without a failure, and the message comes again")
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.WARN, messagePattern = ".*'outage-poll-short'.* is disturbed and keeps trying: .*")
    @ExpectLog(level = LogLevel.INFO, messagePattern = ".*'outage-poll-short'.* works again after .*")
    void aPollWhoseWaitEndsWhileTheBrokerIsAwayReturnsWithoutAFailure() throws Exception {
        ArtemisTopicResource<BatchInfo> topic = topic("outage-poll-short");
        ITopicWriter<BatchInfo> writer = writerOf(topic);
        ITopicReader<BatchInfo, jakarta.jms.Message> reader = readerOf(topic);
        topic.setSimulationRun("RUN");
        writer.send(chunk(1));
        assertThat(reader.poll(5, TimeUnit.SECONDS)).describedAs("the message, left unacknowledged").isNotNull();

        // The poll returns nothing when its wait has ended, or waits on for the broker and
        // brings the message again; it does not throw
        TopicMessage<BatchInfo, jakarta.jms.Message> again = whenItsWaitEndsWhileTheBrokerIsAway(topic, SHORT_WAIT_MS,
            () -> reader.poll(SHORT_WAIT_MS, TimeUnit.MILLISECONDS));

        if (again == null) {
            again = reader.poll(10, TimeUnit.SECONDS);
        }
        assertThat(again).describedAs("the unacknowledged message, delivered again").isNotNull();
        assertThat(again.payload().getTickStart()).isEqualTo(1L);
        reader.ack(again);
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    /**
     * Makes a call while the broker is away: stops the broker, starts the call, and brings the
     * broker back once the resource has reported the disturbance. The call has to be waiting
     * still at that moment, which is what waiting through a disturbance means.
     *
     * @return what the call returned once the broker was back
     */
    private <R> R whileTheBrokerIsAway(AbstractResource resource, Callable<R> call) throws Exception {
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        Future<R> waiting = caller.submit(call);
        awaitDisturbanceReportedBy(resource);
        assertThat(waiting.isDone()).describedAs("the call returned while the broker was away").isFalse();
        EmbeddedBrokerRegistry.ensureStarted(brokerConfig);
        return waiting.get(10, TimeUnit.SECONDS);
    }

    /**
     * Makes a call whose own wait ends while the broker is away: stops the broker, starts the
     * call, and brings the broker back only once the resource has reported the disturbance and
     * the call's wait is over.
     *
     * @return what the call returned, during the outage or after it
     */
    private <R> R whenItsWaitEndsWhileTheBrokerIsAway(AbstractResource resource, long waitMs, Callable<R> call)
            throws Exception {
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        AtomicLong startedNanos = new AtomicLong(Long.MAX_VALUE);
        Future<R> waiting = caller.submit(() -> {
            startedNanos.set(System.nanoTime());
            return call.call();
        });
        awaitDisturbanceReportedBy(resource);
        // Twice the wait after the call began, so that its wait has ended whenever exactly it started counting
        long waitOverNanos = TimeUnit.MILLISECONDS.toNanos(2 * waitMs);
        await().atMost(10, TimeUnit.SECONDS).pollInterval(5, TimeUnit.MILLISECONDS)
            .until(() -> System.nanoTime() - startedNanos.get() > waitOverNanos);
        EmbeddedBrokerRegistry.ensureStarted(brokerConfig);
        return waiting.get(10, TimeUnit.SECONDS);
    }

    /** Stops the broker and starts it again once the resource has reported the disturbance. */
    private static void brokerAwayUntilNoticedBy(AbstractResource resource) throws Exception {
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        awaitDisturbanceReportedBy(resource);
        EmbeddedBrokerRegistry.ensureStarted(brokerConfig);
    }

    private static void awaitDisturbanceReportedBy(AbstractResource resource) {
        await().atMost(10, TimeUnit.SECONDS).pollInterval(10, TimeUnit.MILLISECONDS)
            .until(() -> !resource.getErrors().isEmpty());
    }

    private ArtemisQueueResource<BatchInfo> queue(String name) {
        ArtemisQueueResource<BatchInfo> queue = new ArtemisQueueResource<>(name, ConfigFactory.parseString("""
            username = "tester"
            password = "secret"
            maxSizeBytes = 10000000
            coalescingDelayMs = 0
            producerWindowSize = 0
            metricsWindowSeconds = 30
            estimatedBytesPerItem = 0
            compression { enabled = false }
            emptyOnStart = true
            """).withFallback(ConfigFactory.parseMap(Map.of("brokerUrl", brokerUrl, "queueName", name))));
        resources.add(queue);
        return queue;
    }

    private ArtemisTopicResource<BatchInfo> topic(String name) {
        ArtemisTopicResource<BatchInfo> topic = new ArtemisTopicResource<>(name, ConfigFactory.parseString("""
            username = "tester"
            password = "secret"
            claimTimeout = 300
            consumerWindowSize = 0
            maxPoolConnections = 1
            maxSizeBytesForEstimation = 20971520
            """).withFallback(ConfigFactory.parseMap(Map.of("brokerUrl", brokerUrl, "topicName", name))));
        resources.add(topic);
        return topic;
    }

    @SuppressWarnings("unchecked")
    private static IInputQueueResource<BatchInfo> consumerOf(ArtemisQueueResource<BatchInfo> queue) {
        return (IInputQueueResource<BatchInfo>) queue.getWrappedResource(
            new ResourceContext("persistence", "input", "queue-in-direct", queue.getResourceName(), Map.of()));
    }

    @SuppressWarnings("unchecked")
    private static ITopicWriter<BatchInfo> writerOf(ArtemisTopicResource<BatchInfo> topic) {
        return (ITopicWriter<BatchInfo>) topic.getWrappedResource(
            new ResourceContext("writer", "output", "topic-write", topic.getResourceName(), Map.of()));
    }

    @SuppressWarnings("unchecked")
    private static ITopicReader<BatchInfo, jakarta.jms.Message> readerOf(ArtemisTopicResource<BatchInfo> topic) {
        return (ITopicReader<BatchInfo, jakarta.jms.Message>) topic.getWrappedResource(
            new ResourceContext("indexer", "input", "topic-read", topic.getResourceName(),
                Map.of("consumerGroup", "group")));
    }

    private static BatchInfo chunk(long tick) {
        return BatchInfo.newBuilder().setTickStart(tick).build();
    }

    private static List<Long> ticksOf(StreamingBatch<BatchInfo> batch) {
        List<Long> ticks = new ArrayList<>();
        for (BatchInfo chunk : batch) {
            ticks.add(chunk.getTickStart());
        }
        return ticks;
    }
}
