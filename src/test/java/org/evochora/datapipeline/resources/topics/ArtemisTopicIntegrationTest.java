package org.evochora.datapipeline.resources.topics;

import org.slf4j.LoggerFactory;
import org.evochora.datapipeline.backends.artemis.BrokerConnections;
import org.evochora.datapipeline.resources.Disturbance;
import org.evochora.datapipeline.backends.artemis.BrokerManagement;
import java.util.concurrent.atomic.AtomicInteger;
import java.net.ServerSocket;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.resources.IResource.UsageState;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.api.resources.topics.TopicMessage;
import org.evochora.datapipeline.backends.artemis.EmbeddedBrokerRegistry;
import org.apache.activemq.artemis.api.core.management.ResourceNames;
import org.apache.activemq.artemis.api.jms.management.JMSManagementHelper;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.InvalidConfigurationException;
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

import jakarta.jms.BytesMessage;
import jakarta.jms.Connection;
import jakarta.jms.Message;
import jakarta.jms.Session;
import jakarta.jms.TemporaryQueue;

/**
 * Integration tests for ArtemisTopicResource.
 * <p>
 * These tests use the ArtemisTopicResource's singleton embedded broker (in-vm)
 * for fast, isolated testing. Tests verify end-to-end functionality including
 * broker startup, message flow, competing consumers, and journal retention replay.
 * <p>
 * <b>Note:</b> All tests share the same singleton broker instance with journal
 * retention enabled. This mirrors production behavior.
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
class ArtemisTopicIntegrationTest {

    @TempDir
    static File testDir;
    private static Config sharedConfig;
    /** The port the test broker accepts network connections on. */
    private static int networkPort;
    /** Settings that send a resource to the test broker over the network instead of in-process. */
    private static Config overNetwork;

    private ArtemisTopicResource<BatchInfo> topic;

    /** Creates a topic resource whose topic in the broker carries the resource's name. */
    private static ArtemisTopicResource<BatchInfo> newTopic(String name, Config settings) {
        return new ArtemisTopicResource<>(name,
            ConfigFactory.parseMap(Map.of("topic-name", name)).withFallback(settings));
    }

    @BeforeAll
    static void setupBroker() throws IOException {
        // A directory of its own for the singleton broker's journal
        String testDirPath = testDir.getAbsolutePath();

        // Replace backslashes with forward slashes for Windows compatibility
        // (HOCON interprets backslashes as escape characters)
        String configPath = testDirPath.replace("\\", "/");
        try (ServerSocket free = new ServerSocket(0)) {
            networkPort = free.getLocalPort();
        }

        // Start topic broker (server-id=0) — matches production config
        Config brokerConfig = ConfigFactory.parseString("""
            server-id = 0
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
            """.formatted(networkPort, configPath, configPath));
        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readSettings(brokerConfig));
        overNetwork = ConfigFactory.parseString("broker-url = \"tcp://127.0.0.1:" + networkPort + "\"");

        // Resource config: only topic-specific settings, no broker config
        sharedConfig = ConfigFactory.parseString("""
            broker-url = "vm://0"
            username = "tester"
            password = "secret"
            claim-timeout = 300
            consumer-window-size = 1048576
            redelivery-delay-ms = 100
            redelivery-multiplier = 1.0
            max-redelivery-delay-ms = 100
            max-size-bytes = 20971520
            page-size-bytes = 10485760
            metrics-window-seconds = 30
            """);
    }

    @Test
    @DisplayName("A topic the broker refuses to log in is not created")
    void aTopicTheBrokerRefusesToLogInIsNotCreated() {
        Config wrongPassword = ConfigFactory.parseString("password = \"wrong\", topic-name = \"refused-topic\"")
            .withFallback(sharedConfig);

        assertThatThrownBy(() -> new ArtemisTopicResource<BatchInfo>("refused-topic", wrongPassword))
            .isInstanceOf(RuntimeException.class)
            .hasMessageStartingWith("cannot connect to broker ")
            .hasCauseInstanceOf(jakarta.jms.JMSException.class);
    }

    @AfterEach
    void cleanup() throws Exception {
        if (topic != null) {
            topic.close();
        }
    }

    @AfterAll
    static void teardownBroker() throws Exception {
        ArtemisTopicResource.resetKnownSubscriptionsForTesting();
        EmbeddedBrokerRegistry.resetForTesting();
    }

    /**
     * The broker holds a topic's messages in memory up to the address limit and reads paged ones
     * back up to the read-back limit per consumer group, which is two pages; the topic sets both.
     */
    @Test
    @DisplayName("The memory estimate counts the limits the topic sets at the broker, the read-back limit once per consumer group")
    void theEstimateCountsTheLimitsInForceOncePerConsumerGroup() {
        this.topic = newTopic("estimated-topic", sharedConfig);
        topic.getWrappedResource(readerOf("estimated-topic", "environment-indexer-1", "environment")).orElseThrow();
        topic.getWrappedResource(readerOf("estimated-topic", "environment-indexer-2", "environment")).orElseThrow();
        topic.getWrappedResource(readerOf("estimated-topic", "organism-indexer-1", "organism")).orElseThrow();

        MemoryEstimate estimate = topic.estimateWorstCaseMemory(null).getFirst();

        assertThat(estimate.estimatedBytes()).isEqualTo(20971520L + 2 * (2 * 10485760L));
        assertThat(estimate.category()).isEqualTo(MemoryEstimate.Category.TOPIC);
        assertThat(estimate.explanation()).contains(" + 2 consumer groups x ");
    }

    @Test
    @DisplayName("The memory estimate of a topic with one consumer group names it in the singular")
    void theEstimateNamesASingleConsumerGroupInTheSingular() {
        this.topic = newTopic("single-group-topic", sharedConfig);
        topic.getWrappedResource(readerOf("single-group-topic", "environment-indexer-1", "environment")).orElseThrow();

        MemoryEstimate estimate = topic.estimateWorstCaseMemory(null).getFirst();

        assertThat(estimate.explanation()).contains(" + 1 consumer group x ");
    }

    @Test
    @DisplayName("A topic on the broker of another node reports no memory of this JVM")
    void aTopicOnTheBrokerOfAnotherNodeReportsNoMemory() {
        this.topic = newTopic("remote-estimated-topic", overNetwork.withFallback(sharedConfig));
        topic.getWrappedResource(readerOf("remote-estimated-topic", "environment-indexer-1", "environment")).orElseThrow();

        assertThat(topic.estimateWorstCaseMemory(null)).isEmpty();
    }

    @Test
    @DisplayName("The address of a run has the rules the topic's settings give it")
    void theAddressOfARunHasTheRulesOfTheTopicsSettings() throws Exception {
        this.topic = newTopic("ruled-topic", ConfigFactory.parseString("""
            redelivery-delay-ms = 70
            redelivery-multiplier = 1.5
            max-redelivery-delay-ms = 900
            max-size-bytes = 5000000
            page-size-bytes = 200000
            """).withFallback(sharedConfig));

        this.topic.setSimulationRun("RUN");

        Config rules = addressSettingsAt("ruled-topic_RUN");
        assertThat(rules.getLong("redeliveryDelay")).isEqualTo(70);
        assertThat(rules.getDouble("redeliveryMultiplier")).isEqualTo(1.5);
        assertThat(rules.getLong("maxRedeliveryDelay")).isEqualTo(900);
        assertThat(rules.getLong("maxSizeBytes")).isEqualTo(5_000_000);
        assertThat(rules.getInt("pageSizeBytes")).isEqualTo(200_000);
        assertThat(rules.getInt("maxReadPageBytes")).describedAs("two pages").isEqualTo(400_000);
        assertThat(rules.getString("addressFullMessagePolicy")).describedAs("the sender never waits").isEqualTo("PAGE");
        assertThat(rules.getInt("maxDeliveryAttempts")).describedAs("the broker's own rule: never give up").isZero();
    }

    /** Asks the test broker for the rules in force at an address. */
    private static Config addressSettingsAt(String address) throws Exception {
        try (ActiveMQConnectionFactory factory = new ActiveMQConnectionFactory("vm://0");
             Connection connection = factory.createConnection("tester", "secret");
             Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            connection.start();
            TemporaryQueue replies = session.createTemporaryQueue();
            Message request = session.createMessage();
            JMSManagementHelper.putOperationInvocation(request, ResourceNames.BROKER, "getAddressSettingsAsJSON", address);
            request.setJMSReplyTo(replies);
            session.createProducer(session.createQueue("activemq.management")).send(request);
            Message answer = session.createConsumer(replies).receive(5000);
            assertThat(answer).describedAs("the broker's answer").isNotNull();
            return ConfigFactory.parseString((String) JMSManagementHelper.getResult(answer));
        }
    }

    /** The binding of a reader of the given service to a topic, for the given consumer group. */
    private static ResourceContext readerOf(String topicName, String serviceName, String consumerGroup) {
        return new ResourceContext(serviceName, "topic", IResourceTopicReader.class, topicName, ConfigFactory.parseMap(Map.of("consumer-group", consumerGroup)));
    }

    @Test
    @DisplayName("Should initialize Artemis broker and connect")

    void shouldInitializeBroker() throws Exception {
        // When
        this.topic = newTopic("test-topic-artemis", sharedConfig);

        // Then
        assertThat(this.topic).isNotNull();
        assertThat(this.topic.getResourceName()).isEqualTo("test-topic-artemis");
        assertThat(this.topic.getWriteUsageState()).isEqualTo(UsageState.ACTIVE);
        assertThat(this.topic.getReadUsageState()).isEqualTo(UsageState.ACTIVE);
    }

    /**
     * A reader without a consumer group is rejected instead of quietly getting a nameless one.
     * <p>
     * The consumer group is the name a reader claims its messages under, and it goes into the
     * subscription name. Were it absent, the literal text "null" would take its place there, so two
     * readers that both lost it would share one subscription and take each other's messages — each
     * processing part of the stream, both reporting healthy, and a run ending up partially indexed
     * with nothing reported anywhere. The realistic way to lose it is copying: the configuration
     * provides for paired indexer instances, and a copied block with the setting dropped
     * parses cleanly.
     * <p>
     * {@code AbstractTopicDelegateReader} rejects it, for every kind of topic: the integrity of an
     * indexed run depends on it.
     */
    @Test
    @DisplayName("Should reject a reader that has no consumer group")
    void shouldRejectReaderWithoutConsumerGroup() {
        this.topic = newTopic("no-group-topic", sharedConfig);

        assertThatThrownBy(() -> this.topic.getWrappedResource(
                new ResourceContext("environment-indexer-2", "topic", IResourceTopicReader.class, "no-group-topic", ConfigFactory.empty())).orElseThrow())
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'consumer-group' is missing");
    }

    /**
     * A consumer group of blank text is as unusable as none at all and is rejected the same way.
     */
    @Test
    @DisplayName("Should reject a reader whose consumer group is blank")
    void shouldRejectReaderWithBlankConsumerGroup() {
        this.topic = newTopic("blank-group-topic", sharedConfig);

        assertThatThrownBy(() -> this.topic.getWrappedResource(
                new ResourceContext("organism-indexer-1", "topic", IResourceTopicReader.class, "blank-group-topic",
                        ConfigFactory.parseMap(Map.of("consumer-group", "   ")))).orElseThrow())
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'consumer-group' must not be empty");
    }

    /** A call into the topic that may throw, run on a thread of its own. */
    @FunctionalInterface
    private interface TopicCall {
        void run() throws Exception;
    }

    /**
     * Runs the call on a thread of its own, interrupts that thread once it waits for a message, and
     * returns what the call ended with.
     */
    private static Throwable interruptOnceWaitingForAMessage(TopicCall call) throws InterruptedException {
        AtomicReference<Throwable> outcome = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                call.run();
            } catch (Throwable t) {
                outcome.set(t);
            }
        }, "topic-caller");
        caller.start();
        // Waiting for the frame, not for a fixed time, makes sure the interrupt reaches the receive
        await().pollDelay(0, TimeUnit.MILLISECONDS).pollInterval(5, TimeUnit.MILLISECONDS)
            .atMost(5, TimeUnit.SECONDS).until(() -> isWaitingForAMessage(caller));
        caller.interrupt();
        caller.join(5000);
        assertThat(caller.isAlive()).describedAs("the call has ended").isFalse();
        return outcome.get();
    }

    private static boolean isWaitingForAMessage(Thread thread) {
        Thread.State state = thread.getState();
        return (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING)
            && Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
                frame.getClassName().equals("org.apache.activemq.artemis.core.client.impl.ClientConsumerImpl"));
    }

    @Test
    @DisplayName("A stop that interrupts a reader waiting for a message ends the poll as an interrupt")
    void anInterruptWhileAReaderWaitsEndsThePollAsAnInterrupt() throws Exception {
        this.topic = newTopic("interrupt-read-topic", sharedConfig);
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> reader = (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
            new ResourceContext("reader-service", "reader-port", IResourceTopicReader.class, "interrupt-read-topic", ConfigFactory.parseMap(Map.of("consumer-group", "interrupt-group")))).orElseThrow();
        this.topic.setSimulationRun("RUN-INTERRUPT-READ");

        Throwable outcome = interruptOnceWaitingForAMessage(() -> reader.poll(30, TimeUnit.SECONDS));

        assertThat(outcome).isInstanceOf(InterruptedException.class).hasMessage("JMS receive interrupted");
    }

    @Test
    @DisplayName("Should write and read message end-to-end")

    void shouldWriteAndReadMessage() throws Exception {
        // Given
        this.topic = newTopic("batch-topic-artemis", sharedConfig);

        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer-service", "writer-port", ITopicWriter.class, "batch-topic-artemis", ConfigFactory.empty())).orElseThrow();

        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> reader = (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
            new ResourceContext("reader-service", "reader-port", IResourceTopicReader.class, "batch-topic-artemis", ConfigFactory.parseMap(Map.of("consumer-group", "test-consumer-group")))).orElseThrow();

        this.topic.setSimulationRun("20250101-TEST-RUN");

        BatchInfo message = BatchInfo.newBuilder()
            .setSimulationRunId("SIM_20250101_TEST")
            .setStoragePath("/data/batch_001.parquet")
            .setTickStart(100)
            .setTickEnd(200)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();

        // When
        writer.send(message);

        // Then
        TopicMessage<BatchInfo, jakarta.jms.Message> receivedMessage = reader.poll(5, TimeUnit.SECONDS);

        assertThat(receivedMessage).isNotNull();
        assertThat(receivedMessage.payload()).isEqualTo(message);
        assertThat(receivedMessage.messageId()).isNotBlank();
        assertThat(receivedMessage.timestamp()).isPositive();

        reader.ack(receivedMessage);
    }

    /**
     * A reader that holds one message and acknowledges a later one still holds the first: the
     * topic's watchdog finds it held and has the broker deliver it again.
     */
    @Test
    @DisplayName("A message left unacknowledged is held after a later one was acknowledged, and comes again after a recovery")
    void aMessageLeftUnacknowledgedIsHeldAfterALaterOneWasAcknowledged() throws Exception {
        this.topic = newTopic("held-message-test", sharedConfig);
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer", "w", ITopicWriter.class, "held-message-test", ConfigFactory.empty())).orElseThrow();
        @SuppressWarnings("unchecked")
        ArtemisTopicReaderDelegate<BatchInfo> reader = (ArtemisTopicReaderDelegate<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("indexer", "i", IResourceTopicReader.class, "held-message-test", ConfigFactory.parseMap(Map.of("consumer-group", "held-group")))).orElseThrow();
        this.topic.setSimulationRun("RUN-HELD");
        writer.send(BatchInfo.newBuilder().setTickStart(1).build());
        writer.send(BatchInfo.newBuilder().setTickStart(2).build());

        TopicMessage<BatchInfo, jakarta.jms.Message> first = reader.poll(5, TimeUnit.SECONDS);
        assertThat(first).isNotNull();
        assertThat(first.payload().getTickStart()).isEqualTo(1L);
        TopicMessage<BatchInfo, jakarta.jms.Message> second = reader.poll(5, TimeUnit.SECONDS);
        assertThat(second).isNotNull();
        assertThat(second.payload().getTickStart()).isEqualTo(2L);
        reader.ack(second);

        assertThat(reader.isStuck(Instant.now().plusSeconds(60)))
            .describedAs("the first message is still held").isTrue();

        reader.recover();
        TopicMessage<BatchInfo, jakarta.jms.Message> again = reader.poll(5, TimeUnit.SECONDS);
        assertThat(again).describedAs("the held message, delivered again").isNotNull();
        assertThat(again.payload().getTickStart()).isEqualTo(1L);
        reader.ack(again);
    }

    /**
     * A reader that releases a message has it delivered again at once, through its own recovery
     * and not the watchdog's; a message it acknowledged before the release does not come again.
     */
    @Test
    @DisplayName("A released message comes again; one acknowledged before the release does not")
    void aReleasedMessageComesAgainAndOneAcknowledgedBeforeDoesNot() throws Exception {
        this.topic = newTopic("released-message-test", sharedConfig);
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer", "w", ITopicWriter.class, "released-message-test", ConfigFactory.empty())).orElseThrow();
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> reader = (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
            new ResourceContext("indexer", "i", IResourceTopicReader.class, "released-message-test", ConfigFactory.parseMap(Map.of("consumer-group", "released-group")))).orElseThrow();
        this.topic.setSimulationRun("RUN-RELEASED");
        writer.send(BatchInfo.newBuilder().setTickStart(1).build());
        writer.send(BatchInfo.newBuilder().setTickStart(2).build());

        TopicMessage<BatchInfo, jakarta.jms.Message> failed = reader.poll(5, TimeUnit.SECONDS);
        assertThat(failed).isNotNull();
        assertThat(failed.payload().getTickStart()).isEqualTo(1L);
        TopicMessage<BatchInfo, jakarta.jms.Message> finished = reader.poll(5, TimeUnit.SECONDS);
        assertThat(finished).isNotNull();
        assertThat(finished.payload().getTickStart()).isEqualTo(2L);
        reader.ack(finished);

        reader.release(failed);

        TopicMessage<BatchInfo, jakarta.jms.Message> again = reader.poll(5, TimeUnit.SECONDS);
        assertThat(again).describedAs("the released message, delivered again").isNotNull();
        assertThat(again.payload().getTickStart()).isEqualTo(1L);
        reader.ack(again);
        assertThat(reader.poll(1, TimeUnit.SECONDS))
            .describedAs("the message acknowledged before the release").isNull();
    }

    @Test
    @DisplayName("A reader that has acknowledged every message it received holds none")
    void aReaderThatAcknowledgedEveryMessageHoldsNone() throws Exception {
        this.topic = newTopic("nothing-held-test", sharedConfig);
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer", "w", ITopicWriter.class, "nothing-held-test", ConfigFactory.empty())).orElseThrow();
        @SuppressWarnings("unchecked")
        ArtemisTopicReaderDelegate<BatchInfo> reader = (ArtemisTopicReaderDelegate<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("indexer", "i", IResourceTopicReader.class, "nothing-held-test", ConfigFactory.parseMap(Map.of("consumer-group", "acked-group")))).orElseThrow();
        this.topic.setSimulationRun("RUN-NOTHING-HELD");
        writer.send(BatchInfo.newBuilder().setTickStart(1).build());

        TopicMessage<BatchInfo, jakarta.jms.Message> received = reader.poll(5, TimeUnit.SECONDS);
        assertThat(received).isNotNull();
        reader.ack(received);

        assertThat(reader.isStuck(Instant.now().plusSeconds(60))).isFalse();
    }

    @Test
    @DisplayName("Should support competing consumers (load balancing)")

    void shouldSupportCompetingConsumers() throws Exception {
        // Given
        this.topic = newTopic("competing-test-topic", sharedConfig);

        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer", "writer", ITopicWriter.class, "test", ConfigFactory.empty())).orElseThrow();

        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> reader1 = (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
            new ResourceContext("r1", "p1", IResourceTopicReader.class, "test", ConfigFactory.parseMap(Map.of("consumer-group", "workers")))).orElseThrow();

        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> reader2 = (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
            new ResourceContext("r2", "p2", IResourceTopicReader.class, "test", ConfigFactory.parseMap(Map.of("consumer-group", "workers")))).orElseThrow();

        this.topic.setSimulationRun("RUN-COMPETING");

        // When - Write 10 messages
        int messageCount = 10;
        for (int i = 0; i < messageCount; i++) {
            writer.send(BatchInfo.newBuilder().setTickStart(i).build());
        }

        // Then - Both consumers should receive messages (load balancing)
        int consumed1 = 0;
        int consumed2 = 0;

        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && (consumed1 + consumed2) < messageCount) {
            if (reader1.poll(10, TimeUnit.MILLISECONDS) != null) consumed1++;
            if (reader2.poll(10, TimeUnit.MILLISECONDS) != null) consumed2++;
        }

        assertThat(consumed1 + consumed2).isEqualTo(messageCount);
    }

    @Test
    @DisplayName("Competing consumers without a consumer window share a backlog")
    void competingConsumersWithoutAConsumerWindowShareABacklog() throws Exception {
        this.topic = newTopic("backlog-test-topic",
            ConfigFactory.parseString("consumer-window-size = 0").withFallback(sharedConfig));

        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer", "writer", ITopicWriter.class, "test", ConfigFactory.empty())).orElseThrow();
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> reader1 = (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
            new ResourceContext("r1", "p1", IResourceTopicReader.class, "test", ConfigFactory.parseMap(Map.of("consumer-group", "backlog-workers")))).orElseThrow();
        this.topic.setSimulationRun("RUN-BACKLOG");

        // The backlog stands before either consumer reads, and the second consumer comes after it
        int messageCount = 10;
        for (int i = 0; i < messageCount; i++) {
            writer.send(BatchInfo.newBuilder().setTickStart(i).build());
        }
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> reader2 = (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
            new ResourceContext("r2", "p2", IResourceTopicReader.class, "test", ConfigFactory.parseMap(Map.of("consumer-group", "backlog-workers")))).orElseThrow();

        // A consumer that fetched ahead would hold the whole backlog before the second one came
        int consumed1 = 0;
        int consumed2 = 0;
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && (consumed1 + consumed2) < messageCount) {
            TopicMessage<BatchInfo, jakarta.jms.Message> first = reader1.poll(10, TimeUnit.MILLISECONDS);
            if (first != null) {
                reader1.ack(first);
                consumed1++;
            }
            TopicMessage<BatchInfo, jakarta.jms.Message> second = reader2.poll(10, TimeUnit.MILLISECONDS);
            if (second != null) {
                reader2.ack(second);
                consumed2++;
            }
        }

        assertThat(consumed1 + consumed2).isEqualTo(messageCount);
        assertThat(consumed1).isPositive();
        assertThat(consumed2).isPositive();
    }

    @Test
    @DisplayName("Should support pub/sub (multiple consumer groups)")

    void shouldSupportPubSub() throws Exception {
        // Given
        this.topic = newTopic("pubsub-test-topic", sharedConfig);

        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer", "writer", ITopicWriter.class, "test", ConfigFactory.empty())).orElseThrow();

        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> groupA = (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
            new ResourceContext("r1", "p1", IResourceTopicReader.class, "test", ConfigFactory.parseMap(Map.of("consumer-group", "group-A")))).orElseThrow();

        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> groupB = (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
            new ResourceContext("r2", "p2", IResourceTopicReader.class, "test", ConfigFactory.parseMap(Map.of("consumer-group", "group-B")))).orElseThrow();

        this.topic.setSimulationRun("RUN-PUBSUB");

        // When
        writer.send(BatchInfo.newBuilder().setTickStart(1).build());

        // Then - BOTH groups must receive the message
        assertThat(groupA.poll(5, TimeUnit.SECONDS)).isNotNull();
        assertThat(groupB.poll(5, TimeUnit.SECONDS)).isNotNull();
    }

    /**
     * A message the reader cannot unpack is not lost and not an error: it stays unacknowledged,
     * the broker delivers it again, and every delivery is reported with a warning.
     */
    @Test
    @DisplayName("An unreadable message is delivered again, each time with a warning")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Failed to deserialize message from topic .*", occurrences = 2)
    void shouldDeliverAnUnreadableMessageAgainWithAWarning() throws Exception {
        this.topic = newTopic("unreadable-test", sharedConfig);

        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> reader = (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
            new ResourceContext("r1", "p1", IResourceTopicReader.class, "test", ConfigFactory.parseMap(Map.of("consumer-group", "group-A")))).orElseThrow();
        this.topic.setSimulationRun("RUN-UNREADABLE");
        // The first poll creates the subscription, so that it exists when the message is sent
        assertThat(reader.poll(200, TimeUnit.MILLISECONDS)).isNull();

        try (ActiveMQConnectionFactory factory = new ActiveMQConnectionFactory("vm://0");
             Connection connection = factory.createConnection("tester", "secret");
             Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            BytesMessage unreadable = session.createBytesMessage();
            unreadable.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
            session.createProducer(session.createTopic(this.topic.getTopicName())).send(unreadable);
        }

        assertThat(reader.poll(2, TimeUnit.SECONDS)).isNull();
        assertThat(reader.poll(2, TimeUnit.SECONDS)).isNull();

        assertThat(this.topic.getMetrics().get("unreadable_messages").longValue()).isEqualTo(2);
    }

    /**
     * A consumer group that subscribes for the first time is owed the messages sent before it.
     * When that first subscription fails because the broker does not answer the question whether
     * the group is new, the next attempt still brings them.
     */
    @Test
    @DisplayName("A consumer group whose first subscription fails still receives the earlier messages")
    @ExpectLog(level = LogLevel.WARN, messagePattern = ".*'failed-subscription-test'.* is disturbed and keeps trying: .*")
    void aConsumerGroupWhoseFirstSubscriptionFailsStillReceivesTheEarlierMessages() throws Exception {
        // A management access whose connections are closed: asking it fails as an unreachable broker does
        BrokerConnections closed = new BrokerConnections("vm://0", "tester", "secret", 0, 0);
        try (BrokerManagement unreachable = new BrokerManagement(closed, new Disturbance(
            LoggerFactory.getLogger(ArtemisTopicIntegrationTest.class), "A broker that is away", (code, message, details) -> { }))) {
            closed.close();
            AtomicInteger failuresLeft = new AtomicInteger(2);
            // A short interval between two attempts: the reader waits that long after a failed one
            this.topic = new ArtemisTopicResource<>("failed-subscription-test",
                    ConfigFactory.parseMap(Map.of("topic-name", "failed-subscription-test",
                        "broker-url", "vm://0?retryInterval=20")).withFallback(sharedConfig)) {
                @Override
                boolean queueExistsInBroker(String queueName) {
                    if (failuresLeft.getAndDecrement() > 0) {
                        return unreachable.queueExists(queueName);
                    }
                    return super.queueExistsInBroker(queueName);
                }
            };
            @SuppressWarnings("unchecked")
            ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
                new ResourceContext("writer", "w", ITopicWriter.class, "failed-subscription-test", ConfigFactory.empty())).orElseThrow();
            this.topic.setSimulationRun("TEST-RUN-FAILED-SUBSCRIPTION");
            for (int i = 1; i <= 3; i++) {
                writer.send(BatchInfo.newBuilder().setSimulationRunId("TEST-RUN-FAILED-SUBSCRIPTION").setTickStart(i).build());
            }

            @SuppressWarnings("unchecked")
            ITopicReader<BatchInfo, jakarta.jms.Message> group =
                (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
                    new ResourceContext("indexer", "i", IResourceTopicReader.class, "failed-subscription-test",
                        ConfigFactory.parseMap(Map.of("consumer-group", "group")))).orElseThrow();

            Set<Long> received = new HashSet<>();
            for (int i = 0; i < 3; i++) {
                TopicMessage<BatchInfo, jakarta.jms.Message> message = group.poll(5, TimeUnit.SECONDS);
                assertThat(message).describedAs("earlier message %d of 3", i + 1).isNotNull();
                received.add(message.payload().getTickStart());
                group.ack(message);
            }
            assertThat(received).containsExactlyInAnyOrder(1L, 2L, 3L);
        }
    }

    /**
     * A run may be recorded with no indexer running and indexed later. The messages sent while no
     * consumer group was subscribed are retained like any other, and the first group that joins
     * receives all of them.
     */
    @Test
    @DisplayName("The first consumer group receives the messages sent while no group was subscribed")
    void theFirstConsumerGroupReceivesTheMessagesSentWhileNoGroupWasSubscribed() throws Exception {
        this.topic = newTopic("no-group-yet-test", sharedConfig);
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer", "w", ITopicWriter.class, "no-group-yet-test", ConfigFactory.empty())).orElseThrow();
        this.topic.setSimulationRun("TEST-RUN-NO-GROUP");
        for (int i = 1; i <= 5; i++) {
            writer.send(BatchInfo.newBuilder().setSimulationRunId("TEST-RUN-NO-GROUP").setTickStart(i).build());
        }

        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> firstGroup =
            (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
                new ResourceContext("indexer", "i", IResourceTopicReader.class, "no-group-yet-test",
                    ConfigFactory.parseMap(Map.of("consumer-group", "first-group")))).orElseThrow();

        Set<Long> received = new HashSet<>();
        for (int i = 0; i < 5; i++) {
            TopicMessage<BatchInfo, jakarta.jms.Message> message = firstGroup.poll(5, TimeUnit.SECONDS);
            assertThat(message).describedAs("message %d sent before the group joined", i + 1).isNotNull();
            received.add(message.payload().getTickStart());
            firstGroup.ack(message);
        }
        assertThat(received).containsExactlyInAnyOrder(1L, 2L, 3L, 4L, 5L);
        assertThat(firstGroup.poll(500, TimeUnit.MILLISECONDS)).describedAs("a message delivered twice").isNull();
    }

    @Test
    @DisplayName("A consumer group that joins over the network receives the messages sent before it joined")
    void aConsumerGroupJoiningOverTheNetworkReceivesTheHistory() throws Exception {
        this.topic = newTopic("network-retention-test", overNetwork.withFallback(sharedConfig));
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer", "w", ITopicWriter.class, "network-retention-test", ConfigFactory.empty())).orElseThrow();
        // The broker retains what it routed: a consumer group has to exist when the messages are sent
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> present =
            (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
                new ResourceContext("indexer-present", "p", IResourceTopicReader.class, "network-retention-test",
                    ConfigFactory.parseMap(Map.of("consumer-group", "group-present")))).orElseThrow();
        this.topic.setSimulationRun("TEST-RUN-NETWORK");
        for (int i = 1; i <= 3; i++) {
            writer.send(BatchInfo.newBuilder().setSimulationRunId("TEST-RUN-NETWORK")
                .setStoragePath("/batch/" + i + ".pb.zst").setTickStart(i * 1000L).setTickEnd(i * 1000L + 999)
                .setWrittenAtMs(System.currentTimeMillis()).build());
        }

        for (int i = 0; i < 3; i++) {
            TopicMessage<BatchInfo, jakarta.jms.Message> message = present.poll(5, TimeUnit.SECONDS);
            assertThat(message).describedAs("message %d for the group that was present", i + 1).isNotNull();
            present.ack(message);
        }

        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> joiningLater =
            (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
                new ResourceContext("indexer", "i", IResourceTopicReader.class, "network-retention-test",
                    ConfigFactory.parseMap(Map.of("consumer-group", "group-later")))).orElseThrow();

        Set<Long> received = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            TopicMessage<BatchInfo, jakarta.jms.Message> message = joiningLater.poll(5, TimeUnit.SECONDS);
            assertThat(message).describedAs("historical message %d", i + 1).isNotNull();
            received.add(message.payload().getTickStart());
            joiningLater.ack(message);
        }
        assertThat(received).containsExactlyInAnyOrder(1000L, 2000L, 3000L);
    }

    @Test
    @DisplayName("A broker without a retention journal makes the topic say that a new consumer group gets no earlier messages")
    @ExpectLog(level = LogLevel.WARN,
        messagePattern = "The broker of topic 'no-retention-test_RUN' keeps no retention journal: .*")
    void aBrokerWithoutRetentionMakesTheTopicSayThatANewGroupGetsNoEarlierMessages() throws Exception {
        String dataDirectory = new File(testDir, "no-retention").getAbsolutePath().replace("\\", "/");
        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readSettings(ConfigFactory.parseString("""
            server-id = 5
            username = "tester"
            password = "secret"
            network { enabled = false }
            data-directory = "%s"
            data-directory-lock-timeout-ms = 5000
            persistence-enabled = true
            force-writes-to-disk = false
            journal-retention { enabled = false }
            max-disk-usage = -1
            """.formatted(dataDirectory))));
        this.topic = newTopic("no-retention-test",
            ConfigFactory.parseString("broker-url = \"vm://5\"").withFallback(sharedConfig));
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer", "w", ITopicWriter.class, "no-retention-test", ConfigFactory.empty())).orElseThrow();
        this.topic.setSimulationRun("RUN");
        writer.send(BatchInfo.newBuilder().setSimulationRunId("RUN").setTickStart(1).build());

        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> late =
            (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
                new ResourceContext("indexer", "i", IResourceTopicReader.class, "no-retention-test",
                    ConfigFactory.parseMap(Map.of("consumer-group", "late-group")))).orElseThrow();
        assertThat(late.poll(200, TimeUnit.MILLISECONDS))
            .describedAs("the message sent before the group subscribed").isNull();
        assertThat(this.topic.getErrors()).extracting(error -> error.errorType()).contains("NO_RETENTION_JOURNAL");

        // What is sent from now on reaches the group
        writer.send(BatchInfo.newBuilder().setSimulationRunId("RUN").setTickStart(2).build());
        TopicMessage<BatchInfo, jakarta.jms.Message> received = late.poll(5, TimeUnit.SECONDS);
        assertThat(received).isNotNull();
        assertThat(received.payload().getTickStart()).isEqualTo(2L);
    }

    @Test
    @DisplayName("New consumer group should receive all historical messages via journal retention replay")

    void shouldReplayHistoricalMessagesForNewConsumerGroup() throws Exception {
        // Given
        this.topic = newTopic("retention-test", sharedConfig);

        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer", "w", ITopicWriter.class, "retention-test", ConfigFactory.empty())).orElseThrow();

        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> groupA =
            (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
                new ResourceContext("indexer-a", "a", IResourceTopicReader.class, "retention-test",
                    ConfigFactory.parseMap(Map.of("consumer-group", "group-A")))).orElseThrow();

        this.topic.setSimulationRun("TEST-RUN-RETENTION");

        // Write 3 messages
        for (int i = 1; i <= 3; i++) {
            BatchInfo msg = BatchInfo.newBuilder()
                .setSimulationRunId("TEST-RUN-RETENTION")
                .setStoragePath("/batch/" + i + ".pb.zst")
                .setTickStart(i * 1000L)
                .setTickEnd(i * 1000L + 999)
                .setWrittenAtMs(System.currentTimeMillis())
                .build();
            writer.send(msg);
        }

        // Group A reads and ACKs all 3 messages
        Set<Long> processedByA = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            TopicMessage<BatchInfo, jakarta.jms.Message> msg = groupA.poll(5, TimeUnit.SECONDS);
            assertThat(msg).describedAs("Group A should receive message %d", i + 1).isNotNull();
            processedByA.add(msg.payload().getTickStart());
            groupA.ack(msg);
        }

        assertThat(processedByA).containsExactlyInAnyOrder(1000L, 2000L, 3000L);
        assertThat(groupA.poll(500, TimeUnit.MILLISECONDS))
            .describedAs("Group A should have no more messages").isNull();

        // NEW consumer group B joins AFTER Group A finished
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, jakarta.jms.Message> groupB =
            (ITopicReader<BatchInfo, jakarta.jms.Message>) this.topic.getWrappedResource(
                new ResourceContext("indexer-b", "b", IResourceTopicReader.class, "retention-test",
                    ConfigFactory.parseMap(Map.of("consumer-group", "group-B")))).orElseThrow();

        // Group B should receive ALL 3 historical messages via replay
        Set<Long> processedByB = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            TopicMessage<BatchInfo, jakarta.jms.Message> msg = groupB.poll(5, TimeUnit.SECONDS);
            assertThat(msg)
                .describedAs("Group B should receive historical message %d via replay", i + 1)
                .isNotNull();
            processedByB.add(msg.payload().getTickStart());
            groupB.ack(msg);
        }

        assertThat(processedByB)
            .describedAs("Group B should have received all 3 historical messages")
            .containsExactlyInAnyOrder(1000L, 2000L, 3000L);

        assertThat(groupB.poll(500, TimeUnit.MILLISECONDS))
            .describedAs("Group B should have no more messages").isNull();

        // Group A should still have no messages (not affected by B's replay)
        assertThat(groupA.poll(500, TimeUnit.MILLISECONDS))
            .describedAs("Group A should still have no messages").isNull();
    }
}
