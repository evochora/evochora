package org.evochora.datapipeline.resources.broker;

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
    private static Config brokerConfig;
    private static String brokerUrl;

    private final List<AutoCloseable> resources = new ArrayList<>();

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
        brokerUrl = "tcp://127.0.0.1:" + port + "?retryInterval=200";
    }

    @AfterAll
    static void stopBroker() throws Exception {
        EmbeddedBrokerRegistry.resetForTesting();
    }

    @AfterEach
    void closeResources() throws Exception {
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
        Thread restart = brokerAwayFor(2_000);

        long sendingSince = System.nanoTime();
        queue.put(chunk(1));

        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sendingSince))
            .describedAs("milliseconds the put waited for the broker").isGreaterThan(1_500);
        restart.join();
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
        Thread restart = brokerAwayFor(4_000);

        // The receive may wait beyond its timeout for the broker and then bring the chunk, or
        // return empty at its timeout; it does not come back at once, and it does not throw
        List<Long> received = new ArrayList<>();
        long receivingSince = System.nanoTime();
        try (StreamingBatch<BatchInfo> batch = consumer.receiveBatch(10, 2, TimeUnit.SECONDS)) {
            received.addAll(ticksOf(batch));
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - receivingSince))
                .describedAs("milliseconds the receive took").isGreaterThanOrEqualTo(1_900);
            if (batch.size() > 0) {
                batch.commit();
            }
        }

        restart.join();
        if (received.isEmpty()) {
            try (StreamingBatch<BatchInfo> batch = consumer.receiveBatch(10, 10, TimeUnit.SECONDS)) {
                received.addAll(ticksOf(batch));
                batch.commit();
            }
        }
        assertThat(received).describedAs("the chunk the broker kept, received once").containsExactly(1L);
        try (StreamingBatch<BatchInfo> none = consumer.receiveBatch(10, 500, TimeUnit.MILLISECONDS)) {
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

        brokerAwayFor(1_000).join();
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
        Thread restart = brokerAwayFor(2_000);

        long sendingSince = System.nanoTime();
        writer.send(chunk(1));

        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sendingSince))
            .describedAs("milliseconds the send waited for the broker").isGreaterThan(1_500);
        restart.join();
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
        Thread restart = brokerAwayFor(4_000);

        // The poll may wait beyond its timeout for the broker and then bring the message again,
        // or return nothing at its timeout; it does not come back at once, and it does not throw
        long pollingSince = System.nanoTime();
        TopicMessage<BatchInfo, jakarta.jms.Message> again = reader.poll(2, TimeUnit.SECONDS);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pollingSince))
            .describedAs("milliseconds the poll took").isGreaterThanOrEqualTo(1_900);

        restart.join();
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

    /** Stops the broker now and starts it again after the given time; returns the thread that restarts it. */
    private static Thread brokerAwayFor(long milliseconds) throws Exception {
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        Thread restart = new Thread(() -> {
            try {
                Thread.sleep(milliseconds);
                EmbeddedBrokerRegistry.ensureStarted(brokerConfig);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "broker-restart");
        restart.start();
        return restart;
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
