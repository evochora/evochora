package org.evochora.datapipeline.backends.artemis;

import java.util.concurrent.ExecutionException;
import static org.assertj.core.api.Assertions.assertThatCode;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.api.resources.IResource;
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
class BrokerOutageIntegrationTest {

    private static final int SERVER_ID = 8;
    /** The wait of a call that is meant to end while the broker is away. */
    private static final long SHORT_WAIT_MS = 10;
    private static Config brokerConfig;
    private static String brokerUrl;

    private final List<AutoCloseable> resources = new ArrayList<>();

    /** The producers the tests send through, one for each queue, made on first use. */
    private final Map<ArtemisQueueResource<BatchInfo>, IOutputQueueResource<BatchInfo>> producers =
        new java.util.concurrent.ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    private IOutputQueueResource<BatchInfo> producerOf(ArtemisQueueResource<BatchInfo> sendingTo) {
        return producers.computeIfAbsent(sendingTo, target -> (IOutputQueueResource<BatchInfo>) target.getWrappedResource(
            new ResourceContext("simulation-engine", "output", "queue-out", target.getResourceName(), Map.of())));
    }

    /** Runs the call that waits for the broker, so that the test can bring the broker back meanwhile. */
    private final ExecutorService caller = Executors.newSingleThreadExecutor();

    /** Runs the calls of the tests that stop, close and start while the broker is away. */
    private final ExecutorService background = Executors.newCachedThreadPool();

    @BeforeAll
    static void startBroker(@TempDir Path dataDirectory) throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        String directory = dataDirectory.toString().replace("\\", "/");
        brokerConfig = ConfigFactory.parseString("""
            server-id = %d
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
                enabled = true
                directory = "%s/history"
                period-days = 0
                max-bytes = 0
            }
            max-disk-usage = -1
            address-settings {
                redelivery-delay-ms = 0
                redelivery-multiplier = 1.0
                max-redelivery-delay-ms = 0
                max-size-bytes = 20971520
                page-size-bytes = 1048576
            }
            """.formatted(SERVER_ID, port, directory, directory));
        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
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
        background.shutdownNow();
        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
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
            producerOf(queue).put(chunk(1));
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
        producerOf(queue).put(chunk(1));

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
        producerOf(queue).put(chunk(1));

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
        producerOf(queue).put(chunk(1));
        StreamingBatch<BatchInfo> held = consumer.receiveBatch(10, 5, TimeUnit.SECONDS);
        assertThat(held.size()).isEqualTo(1);

        brokerAwayUntilNoticedBy(queue);
        producerOf(queue).put(chunk(2));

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
    // Stopping, closing and starting while the broker is away
    // =========================================================================

    @Test
    @DisplayName("A consumer stopped while the broker is away returns at once, and the other consumers go on")
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*'stop-consumer'.* is disturbed and keeps trying: .*")
    @AllowLog(level = LogLevel.INFO, messagePattern = ".*'stop-consumer'.* works again after .*")
    void aConsumerStoppedWhileTheBrokerIsAwayReturnsAtOnce() throws Exception {
        ArtemisQueueResource<BatchInfo> queue = queue("stop-consumer");
        IInputQueueResource<BatchInfo> stopped = consumerOf(queue);
        IInputQueueResource<BatchInfo> other = consumerOf(queue);
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        Running<StreamingBatch<BatchInfo>> receiving = inBackground(() -> stopped.receiveBatch(10, 30, TimeUnit.SECONDS));
        awaitDisturbanceReportedBy(queue);

        // What stopping a service does: it interrupts the receive, then closes the binding
        receiving.thread().interrupt();
        assertInterruptedAtOnce(receiving.outcome(), "the interrupted receive");
        assertSucceedsAtOnce(inBackground(() -> {
            ((AutoCloseable) stopped).close();
            return null;
        }).outcome(), "closing the stopped consumer");

        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
        producerOf(queue).put(chunk(1));
        try (StreamingBatch<BatchInfo> batch = other.receiveBatch(10, 10, TimeUnit.SECONDS)) {
            assertThat(ticksOf(batch)).describedAs("what the other consumer receives").containsExactly(1L);
            batch.commit();
        }
    }

    @Test
    @DisplayName("A batch held by a consumer that is closed while the broker is away goes to the next consumer, once")
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*'stop-holding'.* is disturbed and keeps trying: .*")
    @AllowLog(level = LogLevel.INFO, messagePattern = ".*'stop-holding'.* works again after .*")
    void aBatchHeldByAConsumerClosedWhileTheBrokerIsAwayGoesToTheNextConsumer() throws Exception {
        ArtemisQueueResource<BatchInfo> queue = queue("stop-holding");
        IInputQueueResource<BatchInfo> stopped = consumerOf(queue);
        producerOf(queue).put(chunk(1));
        StreamingBatch<BatchInfo> held = stopped.receiveBatch(10, 5, TimeUnit.SECONDS);
        assertThat(held.size()).isEqualTo(1);
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        awaitDisturbanceReportedBy(queue);

        assertSucceedsAtOnce(inBackground(() -> {
            held.close();
            ((AutoCloseable) stopped).close();
            return null;
        }).outcome(), "closing the batch and the consumer");

        // The service is started again: it gets a new consumer
        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
        IInputQueueResource<BatchInfo> restarted = consumerOf(queue);
        try (StreamingBatch<BatchInfo> batch = restarted.receiveBatch(10, 10, TimeUnit.SECONDS)) {
            assertThat(ticksOf(batch)).describedAs("what the restarted consumer receives").containsExactly(1L);
            batch.commit();
        }
        try (StreamingBatch<BatchInfo> none = restarted.receiveBatch(10, 0, TimeUnit.MILLISECONDS)) {
            assertThat(none.size()).describedAs("chunks left in the queue").isZero();
        }
    }

    @Test
    @DisplayName("A consumer created while the broker is away receives once the broker is back")
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*'start-consumer'.* is disturbed and keeps trying: .*")
    @AllowLog(level = LogLevel.INFO, messagePattern = ".*'start-consumer'.* works again after .*")
    void aConsumerCreatedWhileTheBrokerIsAwayReceivesOnceItIsBack() throws Exception {
        ArtemisQueueResource<BatchInfo> queue = queue("start-consumer");
        producerOf(queue).put(chunk(1));
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        awaitDisturbanceReportedBy(queue);

        Running<IInputQueueResource<BatchInfo>> creating = inBackground(() -> consumerOf(queue));
        assertEndsAtOnce(creating.outcome(), "creating a consumer");
        IInputQueueResource<BatchInfo> started = creating.outcome().get();
        Running<StreamingBatch<BatchInfo>> receiving = inBackground(() -> started.receiveBatch(10, 30, TimeUnit.SECONDS));

        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
        try (StreamingBatch<BatchInfo> batch = receiving.outcome().get(10, TimeUnit.SECONDS)) {
            assertThat(ticksOf(batch)).containsExactly(1L);
            batch.commit();
        }
    }

    @Test
    @DisplayName("A queue closed while the broker is away closes at once")
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*'close-queue'.* is disturbed and keeps trying: .*")
    void aQueueClosedWhileTheBrokerIsAwayClosesAtOnce() throws Exception {
        ArtemisQueueResource<BatchInfo> queue = queue("close-queue");
        consumerOf(queue);
        producerOf(queue).put(chunk(1));
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        awaitDisturbanceReportedBy(queue);

        assertSucceedsAtOnce(inBackground(() -> {
            queue.close();
            return null;
        }).outcome(), "closing the queue");
    }

    @Test
    @DisplayName("A topic reader stopped while the broker is away returns at once, and the group receives after a restart")
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*'stop-reader'.* is disturbed and keeps trying: .*")
    @AllowLog(level = LogLevel.INFO, messagePattern = ".*'stop-reader'.* works again after .*")
    void aTopicReaderStoppedWhileTheBrokerIsAwayReturnsAtOnce() throws Exception {
        ArtemisTopicResource<BatchInfo> topic = topic("stop-reader");
        ITopicWriter<BatchInfo> writer = writerOf(topic);
        ITopicReader<BatchInfo, jakarta.jms.Message> stopped = readerOf(topic);
        topic.setSimulationRun("RUN");
        writer.send(chunk(1));
        assertThat(stopped.poll(5, TimeUnit.SECONDS)).describedAs("the message, left unacknowledged").isNotNull();
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        Running<TopicMessage<BatchInfo, jakarta.jms.Message>> polling = inBackground(() -> stopped.poll(30, TimeUnit.SECONDS));
        awaitDisturbanceReportedBy(topic);

        polling.thread().interrupt();
        assertInterruptedAtOnce(polling.outcome(), "the interrupted poll");
        assertSucceedsAtOnce(inBackground(() -> {
            ((AutoCloseable) stopped).close();
            return null;
        }).outcome(), "closing the stopped reader");

        // The service is started again while the broker is still away: it gets a new reader
        Running<ITopicReader<BatchInfo, jakarta.jms.Message>> creating = inBackground(() -> readerOf(topic));
        assertEndsAtOnce(creating.outcome(), "creating a reader");
        ITopicReader<BatchInfo, jakarta.jms.Message> restarted = creating.outcome().get();
        Running<TopicMessage<BatchInfo, jakarta.jms.Message>> again = inBackground(() -> restarted.poll(30, TimeUnit.SECONDS));

        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
        TopicMessage<BatchInfo, jakarta.jms.Message> message = again.outcome().get(10, TimeUnit.SECONDS);
        if (message == null) {
            message = restarted.poll(10, TimeUnit.SECONDS);
        }
        assertThat(message).describedAs("the unacknowledged message, delivered to the restarted reader").isNotNull();
        assertThat(message.payload().getTickStart()).isEqualTo(1L);
        restarted.ack(message);
    }

    @Test
    @DisplayName("A topic closed while the broker is away closes at once")
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*'close-topic'.* is disturbed and keeps trying: .*")
    void aTopicClosedWhileTheBrokerIsAwayClosesAtOnce() throws Exception {
        ArtemisTopicResource<BatchInfo> topic = topic("close-topic");
        ITopicWriter<BatchInfo> writer = writerOf(topic);
        readerOf(topic);
        topic.setSimulationRun("RUN");
        writer.send(chunk(1));
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        awaitDisturbanceReportedBy(topic);

        assertSucceedsAtOnce(inBackground(() -> {
            topic.close();
            return null;
        }).outcome(), "closing the topic");
    }

    @Test
    @DisplayName("A topic says that it has failed while its broker is away, and that it works once a send has succeeded again")
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*'ask-topic'.* is disturbed and keeps trying: .*")
    @AllowLog(level = LogLevel.INFO, messagePattern = ".*'ask-topic'.* works again after .*")
    void aTopicSaysThatItHasFailedWhileItsBrokerIsAway() throws Exception {
        ArtemisTopicResource<BatchInfo> topic = topic("ask-topic");
        ITopicWriter<BatchInfo> writer = writerOf(topic);
        ITopicReader<BatchInfo, jakarta.jms.Message> reader = readerOf(topic);
        writer.setSimulationRun("RUN");
        writer.send(chunk(1));
        assertThat(((IResource) writer).getUsageState("topic-write")).isEqualTo(IResource.UsageState.ACTIVE);
        assertThat(((IResource) reader).getUsageState("topic-read")).isEqualTo(IResource.UsageState.ACTIVE);

        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        awaitDisturbanceReportedBy(topic);

        // What the status of a service bound to the topic is taken from
        assertThat(((IResource) writer).getUsageState("topic-write")).isEqualTo(IResource.UsageState.FAILED);
        assertThat(((IResource) reader).getUsageState("topic-read")).isEqualTo(IResource.UsageState.FAILED);

        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
        writer.send(chunk(2));
        assertThat(((IResource) writer).getUsageState("topic-write")).isEqualTo(IResource.UsageState.ACTIVE);
        assertThat(((IResource) reader).getUsageState("topic-read")).isEqualTo(IResource.UsageState.ACTIVE);
    }

    @Test
    @DisplayName("A queue asked for its state while the broker is away answers at once, and says that it has failed once its figures are refreshed")
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*'ask-queue'.* is disturbed and keeps trying: .*")
    @AllowLog(level = LogLevel.INFO, messagePattern = ".*'ask-queue'.* works again after .*")
    void aQueueAskedForItsStateWhileTheBrokerIsAwayAnswersAtOnce() throws Exception {
        ArtemisQueueResource<BatchInfo> queue = queue("ask-queue", 10);
        producerOf(queue).put(chunk(1));
        await().atMost(10, TimeUnit.SECONDS).pollInterval(10, TimeUnit.MILLISECONDS).untilAsserted(() -> {
            assertThat(queue.getUsageState("queue-in")).isEqualTo(IResource.UsageState.ACTIVE);
            assertThat(queue.getMetrics()).containsKeys("message_count", "address_size_bytes");
        });
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        awaitDisturbanceReportedBy(queue);

        Running<IResource.UsageState> asking = inBackground(() -> queue.getUsageState("queue-in"));
        assertEndsAtOnce(asking.outcome(), "asking the queue for its state");
        Running<Map<String, Number>> measuring = inBackground(queue::getMetrics);
        assertEndsAtOnce(measuring.outcome(), "asking the queue for its metrics");
        // The answers come from the figures the queue refreshes in the background; the first
        // refresh while the broker is away leaves none
        await().atMost(10, TimeUnit.SECONDS).pollInterval(10, TimeUnit.MILLISECONDS).untilAsserted(() -> {
            assertThat(queue.getUsageState("queue-in")).isEqualTo(IResource.UsageState.FAILED);
            assertThat(queue.getMetrics()).describedAs("the metrics that only the broker knows")
                .doesNotContainKeys("message_count", "address_size_bytes");
        });

        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
        await().atMost(10, TimeUnit.SECONDS).pollInterval(10, TimeUnit.MILLISECONDS)
            .untilAsserted(() -> assertThat(queue.getUsageState("queue-in")).isEqualTo(IResource.UsageState.ACTIVE));
        assertThat(queue.getMetrics()).containsKeys("message_count", "address_size_bytes");
    }

    @Test
    @DisplayName("A topic told its run while the broker is away waits, and keeps a message sent before the first consumer group")
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*'run-waits'.* is disturbed and keeps trying: .*")
    @AllowLog(level = LogLevel.INFO, messagePattern = ".*'run-waits'.* works again after .*")
    void aTopicToldItsRunWhileTheBrokerIsAwayWaits() throws Exception {
        ArtemisTopicResource<BatchInfo> topic = topic("run-waits");
        ITopicWriter<BatchInfo> writer = writerOf(topic);
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        awaitDisturbanceReportedBy(topic);

        Running<Void> naming = inBackground(() -> {
            writer.setSimulationRun("RUN");
            return null;
        });
        // Not at once: nothing may be sent before the topic is set up for the run
        assertThat(naming.outcome().isDone()).describedAs("the run was set while the broker was away").isFalse();

        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
        naming.outcome().get(10, TimeUnit.SECONDS);
        writer.send(chunk(1));
        TopicMessage<BatchInfo, jakarta.jms.Message> message = readerOf(topic).poll(10, TimeUnit.SECONDS);
        assertThat(message).describedAs("the message sent before the first consumer group").isNotNull();
        assertThat(message.payload().getTickStart()).isEqualTo(1L);
    }

    @Test
    @DisplayName("A service that waits to tell a topic its run can be stopped, whether it sets the topic up or waits for another that does")
    @AllowLog(level = LogLevel.WARN, messagePattern = ".*'run-stopped'.* is disturbed and keeps trying: .*")
    @AllowLog(level = LogLevel.INFO, messagePattern = ".*'run-stopped'.* works again after .*")
    void aServiceThatWaitsToTellATopicItsRunCanBeStopped() throws Exception {
        ArtemisTopicResource<BatchInfo> topic = topic("run-stopped");
        ITopicWriter<BatchInfo> first = writerOf(topic);
        ITopicWriter<BatchInfo> second = writerOf(topic);
        ITopicWriter<BatchInfo> third = writerOf(topic);
        String nameWithoutARun = topic.getTopicName();
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        awaitDisturbanceReportedBy(topic);
        Running<Void> settingUp = inBackground(() -> {
            first.setSimulationRun("RUN");
            return null;
        });
        Running<Void> waitingForIt = inBackground(() -> {
            second.setSimulationRun("RUN");
            return null;
        });

        // Both wait before they are stopped: whichever came first between two attempts, the other
        // for the first
        await().atMost(10, TimeUnit.SECONDS).pollInterval(5, TimeUnit.MILLISECONDS).until(() -> {
            Thread.State one = settingUp.thread().getState();
            Thread.State other = waitingForIt.thread().getState();
            return one != Thread.State.RUNNABLE && other != Thread.State.RUNNABLE
                && (one == Thread.State.TIMED_WAITING || other == Thread.State.TIMED_WAITING);
        });

        // What stopping the two services does
        waitingForIt.thread().interrupt();
        assertInterruptedAtOnce(waitingForIt.outcome(), "the service that waited for the other");
        settingUp.thread().interrupt();
        assertInterruptedAtOnce(settingUp.outcome(), "the service that set the topic up");
        assertThat(topic.getTopicName()).describedAs("the name of a topic whose set-up for the run was broken off")
            .isEqualTo(nameWithoutARun);

        // The next service sets the topic up once the broker is back
        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
        third.setSimulationRun("RUN");
        assertThat(topic.getTopicName()).isEqualTo(nameWithoutARun + "_RUN");
        third.send(chunk(1));
        TopicMessage<BatchInfo, jakarta.jms.Message> message = readerOf(topic).poll(10, TimeUnit.SECONDS);
        assertThat(message).describedAs("the message sent before the first consumer group").isNotNull();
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
        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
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
        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
        return waiting.get(10, TimeUnit.SECONDS);
    }

    /** A call running on a thread of its own: the thread, to interrupt it, and what the call ends with. */
    private record Running<R>(Thread thread, Future<R> outcome) { }

    /** Starts a call on a thread of its own and returns once that thread runs it. */
    private <R> Running<R> inBackground(Callable<R> call) throws Exception {
        java.util.concurrent.CompletableFuture<Thread> thread = new java.util.concurrent.CompletableFuture<>();
        Future<R> outcome = background.submit(() -> {
            thread.complete(Thread.currentThread());
            return call.call();
        });
        return new Running<>(thread.get(10, TimeUnit.SECONDS), outcome);
    }

    /** A call that does not wait for the broker ends within this bound; one that waits does not. */
    private static void assertEndsAtOnce(Future<?> outcome, String what) {
        await().atMost(2, TimeUnit.SECONDS).pollInterval(10, TimeUnit.MILLISECONDS)
            .untilAsserted(() -> assertThat(outcome.isDone()).describedAs("%s has ended", what).isTrue());
    }

    /** The call ends at once and without a failure: ending by an exception is not ending well. */
    private static void assertSucceedsAtOnce(Future<?> outcome, String what) {
        assertEndsAtOnce(outcome, what);
        assertThatCode(outcome::get).describedAs(what).doesNotThrowAnyException();
    }

    /** The call ends at once as a stop ends it: by an InterruptedException and by nothing else. */
    private static void assertInterruptedAtOnce(Future<?> outcome, String what) {
        assertEndsAtOnce(outcome, what);
        assertThatThrownBy(outcome::get).describedAs(what)
            .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(InterruptedException.class);
    }

    /** Stops the broker and starts it again once the resource has reported the disturbance. */
    private static void brokerAwayUntilNoticedBy(AbstractResource resource) throws Exception {
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
        awaitDisturbanceReportedBy(resource);
        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
    }

    private static void awaitDisturbanceReportedBy(AbstractResource resource) {
        await().atMost(10, TimeUnit.SECONDS).pollInterval(10, TimeUnit.MILLISECONDS)
            .until(() -> !resource.getErrors().isEmpty());
    }

    /** A queue that does not ask the broker for its figures while a test runs: no test but one reads them. */
    private ArtemisQueueResource<BatchInfo> queue(String name) {
        return queue(name, 600_000);
    }

    private ArtemisQueueResource<BatchInfo> queue(String name, long metricsRefreshIntervalMs) {
        ArtemisQueueResource<BatchInfo> queue = new ArtemisQueueResource<>(name, ConfigFactory.parseString("""
            username = "tester"
            password = "secret"
            max-size-bytes = 10000000
            coalescing-delay-ms = 0
            producer-window-size = 0
            metrics-window-seconds = 30
            estimated-bytes-per-item = 0
            compression { enabled = false }
            empty-on-start = true
            """).withFallback(ConfigFactory.parseMap(Map.of("broker-url", brokerUrl, "queue-name", name,
                "metrics-refresh-interval-ms", metricsRefreshIntervalMs))));
        resources.add(queue);
        return queue;
    }

    private ArtemisTopicResource<BatchInfo> topic(String name) {
        ArtemisTopicResource<BatchInfo> topic = new ArtemisTopicResource<>(name, ConfigFactory.parseString("""
            username = "tester"
            password = "secret"
            claim-timeout = 300
            consumer-window-size = 0
            metrics-window-seconds = 30
            """).withFallback(ConfigFactory.parseMap(Map.of("broker-url", brokerUrl, "topic-name", name))));
        resources.add(topic);
        return topic;
    }

    @SuppressWarnings("unchecked")
    private static IInputQueueResource<BatchInfo> consumerOf(ArtemisQueueResource<BatchInfo> queue) {
        return (IInputQueueResource<BatchInfo>) queue.getWrappedResource(
            new ResourceContext("persistence", "input", "queue-in", queue.getResourceName(), Map.of()));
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
