package org.evochora.datapipeline.resources.topics;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.api.resources.IResource.UsageState;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.topics.IResourceTopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicReader;
import org.evochora.datapipeline.api.resources.topics.ITopicWriter;
import org.evochora.datapipeline.api.resources.topics.TopicMessage;
import org.evochora.datapipeline.backends.h2.H2SchemaUtil;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Integration tests for H2TopicResource.
 * <p>
 * These tests use in-memory H2 database for fast, isolated testing without filesystem artifacts.
 * Tests verify end-to-end functionality including database operations, triggers, and message flow.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class H2TopicIntegrationTest {
    
    private H2TopicResource<BatchInfo> topic;
    
    @AfterEach
    void cleanup() throws Exception {
        if (topic != null) {
            topic.close();
        }
    }
    
    @Test
    @DisplayName("Should initialize H2 database and create centralized tables")
    void shouldInitializeDatabase() throws Exception {
        // Given - Use in-memory H2 (no filesystem artifacts!)
        Config config = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:h2-topic-init\"");
        
        // When
        this.topic = new H2TopicResource<>("test-topic", config.withFallback(H2TopicConfigs.settings()));
        
        // Then
        assertThat(this.topic).isNotNull();
        assertThat(this.topic.getResourceName()).isEqualTo("test-topic");
        assertThat(this.topic.getMessagesTable()).isEqualTo("topic_messages");
        assertThat(this.topic.getConsumerGroupTable()).isEqualTo("topic_consumer_group");
        assertThat(this.topic.getClaimTimeoutSeconds()).isEqualTo(300);
        
        // Verify HikariCP pool is active
        assertThat(this.topic.getWriteUsageState()).isEqualTo(UsageState.ACTIVE);
        assertThat(this.topic.getReadUsageState()).isEqualTo(UsageState.ACTIVE);
    }
    
    @Test
    @DisplayName("Should reject a poll interval that is not positive")
    void shouldRejectNonPositivePollInterval() {
        Config config = ConfigFactory.parseString("""
            jdbc-url = "jdbc:h2:mem:h2-topic-poll-interval-invalid"
            poll-interval-ms = 0
            """);

        assertThatThrownBy(() -> new H2TopicResource<>("test-topic", config.withFallback(H2TopicConfigs.settings())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'poll-interval-ms' must be at least 1, but was 0");
    }

    @Test
    @DisplayName("Should deliver a message written while a poll is already waiting")
    void shouldDeliverMessageWrittenDuringPoll() throws Exception {
        // Given - A reader that pauses 10ms between read attempts
        Config config = ConfigFactory.parseString("""
            jdbc-url = "jdbc:h2:mem:h2-topic-poll-interval"
            poll-interval-ms = 10
            """);
        this.topic = new H2TopicResource<>("batch-topic", config.withFallback(H2TopicConfigs.settings()));
        assertThat(this.topic.getPollIntervalMs()).isEqualTo(10L);

        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer-service", "writer-port", ITopicWriter.class, "batch-topic", ConfigFactory.empty())).orElseThrow();
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> reader = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-service", "reader-port", IResourceTopicReader.class, "batch-topic", ConfigFactory.parseMap(Map.of("consumer-group", "poll-interval-group")))).orElseThrow();
        this.topic.setSimulationRun("20250101-POLL-INTERVAL");

        BatchInfo message = BatchInfo.newBuilder().setStoragePath("/data/batch_001.pb").build();

        // When - The poll starts on an empty topic and the message arrives while it is waiting
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            var pending = executor.submit(() -> reader.poll(5, TimeUnit.SECONDS));
            Thread.sleep(100);
            writer.send(message);
            var received = pending.get(5, TimeUnit.SECONDS);

            // Then - The waiting poll picks the message up
            assertThat(received).isNotNull();
            assertThat(received.payload()).isEqualTo(message);
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * A message the reader cannot unpack is reported with a warning and counted. It stays
     * unacknowledged, so the topic hands it out again once its claim has run out.
     */
    @Test
    @DisplayName("An unreadable message is reported with a warning and counted")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Failed to parse envelope from topic .*")
    void shouldReportAndCountAnUnreadableMessage() throws Exception {
        Config config = ConfigFactory.parseString("""
            jdbc-url = "jdbc:h2:mem:h2-topic-unreadable"
            poll-interval-ms = 10
            """);
        this.topic = new H2TopicResource<>("batch-topic", config.withFallback(H2TopicConfigs.settings()));

        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> reader = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-service", "reader-port", IResourceTopicReader.class, "batch-topic", ConfigFactory.parseMap(Map.of("consumer-group", "test-consumer-group")))).orElseThrow();
        String simulationRunId = "20250101-UNREADABLE";
        this.topic.setSimulationRun(simulationRunId);

        try (Connection connection = this.topic.getConnection()) {
            H2SchemaUtil.setSchema(connection, simulationRunId);
            try (PreparedStatement insert = connection.prepareStatement(String.format(
                    "INSERT INTO %s (topic_name, message_id, timestamp, envelope) VALUES (?, ?, ?, ?)",
                    this.topic.getMessagesTable()))) {
                insert.setString(1, "batch-topic");
                insert.setString(2, "unreadable");
                insert.setLong(3, System.currentTimeMillis());
                insert.setBytes(4, new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
                insert.executeUpdate();
            }
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
        }

        assertThat(reader.poll(500, TimeUnit.MILLISECONDS)).isNull();

        assertThat(this.topic.getMetrics().get("unreadable_messages").longValue()).isEqualTo(1);
    }

    /**
     * A delegate belongs to one service. Closed on its own, when that service's instance is
     * discarded, it is gone from the topic, which then neither keeps nor closes it again.
     */
    @Test
    @DisplayName("A delegate that is closed is no longer held by its topic")
    void shouldForgetADelegateThatIsClosed() throws Exception {
        Config config = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:h2-topic-delegate-close\"");
        this.topic = new H2TopicResource<>("batch-topic", config.withFallback(H2TopicConfigs.settings()));
        this.topic.setSimulationRun("20250101-DELEGATE-CLOSE");

        AutoCloseable reader = (AutoCloseable) this.topic.getWrappedResource(
            new ResourceContext("reader-service", "reader-port", IResourceTopicReader.class, "batch-topic", ConfigFactory.parseMap(Map.of("consumer-group", "test-consumer-group")))).orElseThrow();
        AutoCloseable writer = (AutoCloseable) this.topic.getWrappedResource(
            new ResourceContext("writer-service", "writer-port", ITopicWriter.class, "batch-topic", ConfigFactory.empty())).orElseThrow();
        assertThat(this.topic.activeDelegates).containsExactlyInAnyOrder(reader, writer);

        reader.close();
        assertThat(this.topic.activeDelegates).containsExactly(writer);

        writer.close();
        assertThat(this.topic.activeDelegates).isEmpty();
    }

    /**
     * The H2 topic does nothing with a released message: the call returns, and the message stays
     * unacknowledged for the group, to come again when its claim expires.
     */
    @Test
    @DisplayName("A released message stays unacknowledged")
    void aReleasedMessageStaysUnacknowledged() throws Exception {
        Config config = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:h2-release-" + java.util.UUID.randomUUID() + "\"");
        this.topic = new H2TopicResource<>("batch-topic", config.withFallback(H2TopicConfigs.settings()));
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer-service", "writer-port", ITopicWriter.class, "batch-topic", ConfigFactory.empty())).orElseThrow();
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> reader = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-service", "reader-port", IResourceTopicReader.class, "batch-topic", ConfigFactory.parseMap(Map.of("consumer-group", "release-group")))).orElseThrow();
        this.topic.setSimulationRun("RUN-RELEASE");
        writer.send(BatchInfo.newBuilder().setTickStart(1).build());
        var received = reader.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(received).isNotNull();

        reader.release(received);

        assertThat(this.topic.getMetrics().get("messages_acknowledged")).isEqualTo(0L);
    }

    @Test
    @DisplayName("Should write and read message end-to-end")
    void shouldWriteAndReadMessage() throws Exception {
        // Given - Setup topic
        Config config = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:h2-e2e\"");
        this.topic = new H2TopicResource<>("batch-topic", config.withFallback(H2TopicConfigs.settings()));
        
        // Create writer and reader FIRST (before setSimulationRun)
        // Use getWrappedResource() (proper API) instead of createWriterDelegate() (template method)
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer-service", "writer-port", ITopicWriter.class, "batch-topic", ConfigFactory.empty())).orElseThrow();
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> reader = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-service", "reader-port", IResourceTopicReader.class, "batch-topic", ConfigFactory.parseMap(Map.of("consumer-group", "test-consumer-group")))).orElseThrow();
        
        // Set simulation run (creates schema + tables, propagates to delegates)
        String simulationRunId = "20250101-TEST-RUN";
        this.topic.setSimulationRun(simulationRunId);
        
        // Create test message
        BatchInfo message = BatchInfo.newBuilder()
            .setSimulationRunId("SIM_20250101_TEST")
            .setStoragePath("/data/batch_001.parquet")
            .setTickStart(100)
            .setTickEnd(200)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        
        // When - Write message
        writer.send(message);
        
        // Then - Read message (with timeout to prevent hanging)
        var receivedMessage = reader.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        
        assertThat(receivedMessage).isNotNull();
        assertThat(receivedMessage.payload()).isEqualTo(message);
        assertThat(receivedMessage.messageId()).isNotBlank();
        assertThat(receivedMessage.timestamp()).isPositive();
        
        // Verify message content
        BatchInfo receivedPayload = receivedMessage.payload();
        assertThat(receivedPayload.getSimulationRunId()).isEqualTo("SIM_20250101_TEST");
        assertThat(receivedPayload.getStoragePath()).isEqualTo("/data/batch_001.parquet");
        assertThat(receivedPayload.getTickStart()).isEqualTo(100);
        assertThat(receivedPayload.getTickEnd()).isEqualTo(200);
        assertThat(receivedPayload.getWrittenAtMs()).isPositive();
        
        // Acknowledge message
        reader.ack(receivedMessage);
        
        // Verify metrics
        assertThat(this.topic.getMetrics()).containsKeys(
            "messages_published", "messages_received", "messages_acknowledged");
        assertThat(this.topic.getMetrics().get("messages_published")).isEqualTo(1L);
        assertThat(this.topic.getMetrics().get("messages_received")).isEqualTo(1L);
        assertThat(this.topic.getMetrics().get("messages_acknowledged")).isEqualTo(1L);
    }
    
    @Test
    @DisplayName("Should support multiple consumer groups (pub/sub pattern)")
    void shouldSupportMultipleConsumerGroups() throws Exception {
        // Given - Setup topic with two consumer groups
        Config config = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:h2-consumer-groups\"");
        this.topic = new H2TopicResource<>("test-topic", config.withFallback(H2TopicConfigs.settings()));
        
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer-service", "writer-port", ITopicWriter.class, "test-topic", ConfigFactory.empty())).orElseThrow();
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> readerGroupA = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-a", "reader-port-a", IResourceTopicReader.class, "test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "group-a")))).orElseThrow();
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> readerGroupB = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-b", "reader-port-b", IResourceTopicReader.class, "test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "group-b")))).orElseThrow();
        
        this.topic.setSimulationRun("20250101-CONSUMER-GROUPS");
        
        // When - Write one message
        BatchInfo message = BatchInfo.newBuilder()
            .setSimulationRunId("20250101-CONSUMER-GROUPS")
            .setStoragePath("/data/batch_001.parquet")
            .setTickStart(100)
            .setTickEnd(200)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        
        writer.send(message);
        
        // Then - BOTH consumer groups should receive the same message
        var messageGroupA = readerGroupA.receive();
        var messageGroupB = readerGroupB.receive();
        
        assertThat(messageGroupA).isNotNull();
        assertThat(messageGroupB).isNotNull();
        assertThat(messageGroupA.payload()).isEqualTo(message);
        assertThat(messageGroupB.payload()).isEqualTo(message);
        assertThat(messageGroupA.messageId()).isEqualTo(messageGroupB.messageId());
        
        // ACK from both groups
        readerGroupA.ack(messageGroupA);
        readerGroupB.ack(messageGroupB);
        
        // Verify metrics
        assertThat(this.topic.getMetrics().get("messages_published")).isEqualTo(1L);
        assertThat(this.topic.getMetrics().get("messages_received")).isEqualTo(2L);  // 2 reads (one per group)
        assertThat(this.topic.getMetrics().get("messages_acknowledged")).isEqualTo(2L);  // 2 acks
    }
    
    @Test
    @DisplayName("Should handle competing consumers (load balancing within consumer group)")
    void shouldHandleCompetingConsumers() throws Exception {
        // Given - Setup topic with two readers in SAME consumer group
        Config config = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:h2-competing\"");
        this.topic = new H2TopicResource<>("test-topic", config.withFallback(H2TopicConfigs.settings()));
        
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer-service", "writer-port", ITopicWriter.class, "test-topic", ConfigFactory.empty())).orElseThrow();
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> reader1 = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-1", "reader-port-1", IResourceTopicReader.class, "test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "workers")))).orElseThrow();
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> reader2 = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-2", "reader-port-2", IResourceTopicReader.class, "test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "workers")))).orElseThrow();
        
        this.topic.setSimulationRun("20250101-COMPETING");
        
        // When - Write TWO messages
        BatchInfo message1 = BatchInfo.newBuilder()
            .setSimulationRunId("20250101-COMPETING")
            .setStoragePath("/data/batch_001.parquet")
            .setTickStart(100)
            .setTickEnd(200)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        
        BatchInfo message2 = BatchInfo.newBuilder()
            .setSimulationRunId("20250101-COMPETING")
            .setStoragePath("/data/batch_002.parquet")
            .setTickStart(201)
            .setTickEnd(300)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        
        writer.send(message1);
        writer.send(message2);
        
        // Then - Each reader should get ONE message (load balanced with FOR UPDATE SKIP LOCKED)
        var receivedMsg1 = reader1.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        var receivedMsg2 = reader2.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        
        assertThat(receivedMsg1).isNotNull();
        assertThat(receivedMsg2).isNotNull();
        
        // Messages should be DIFFERENT (load balanced)
        assertThat(receivedMsg1.messageId()).isNotEqualTo(receivedMsg2.messageId());
        
        // ACK both
        reader1.ack(receivedMsg1);
        reader2.ack(receivedMsg2);
        
        // Verify metrics
        assertThat(this.topic.getMetrics().get("messages_published")).isEqualTo(2L);
        assertThat(this.topic.getMetrics().get("messages_received")).isEqualTo(2L);
        assertThat(this.topic.getMetrics().get("messages_acknowledged")).isEqualTo(2L);
    }
    
    @Test
    @DisplayName("Should reassign stuck messages after claim timeout")
    void shouldReassignStuckMessages() throws Exception {
        // Given - Setup topic with SHORT claim timeout (1 second)
        Config config = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:h2-stuck\"\nclaim-timeout = 1");
        this.topic = new H2TopicResource<>("test-topic", config.withFallback(H2TopicConfigs.settings()));
        
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer-service", "writer-port", ITopicWriter.class, "test-topic", ConfigFactory.empty())).orElseThrow();
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> reader1 = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-1", "reader-port-1", IResourceTopicReader.class, "test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "workers")))).orElseThrow();
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> reader2 = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-2", "reader-port-2", IResourceTopicReader.class, "test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "workers")))).orElseThrow();
        
        this.topic.setSimulationRun("20250101-STUCK");
        
        // When - Write message, reader1 claims it but does NOT ack
        BatchInfo message = BatchInfo.newBuilder()
            .setSimulationRunId("20250101-STUCK")
            .setStoragePath("/data/batch_001.parquet")
            .setTickStart(100)
            .setTickEnd(200)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        
        writer.send(message);
        
        var claimedMessage = reader1.poll(5, TimeUnit.SECONDS);
        assertThat(claimedMessage).isNotNull();
        
        // Do NOT ack - let it timeout. poll retries until the claim has expired and the
        // message is handed out again, so it returns as soon as that happens.
        var reassignedMessage = reader2.poll(5, TimeUnit.SECONDS);
        
        assertThat(reassignedMessage).isNotNull();
        assertThat(reassignedMessage.messageId()).isEqualTo(claimedMessage.messageId());
        
        // Verify stuck message counter
        assertThat(this.topic.getMetrics().get("stuck_messages_reassigned")).isEqualTo(1L);
        
        // Cleanup
        reader2.ack(reassignedMessage);
    }
    
    @Test
    @DisplayName("Should reject stale ACK after message reassignment")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Stale ACK rejected.*")
    void shouldRejectStaleAckAfterReassignment() throws Exception {
        // Given - Setup topic with SHORT claim timeout
        Config config = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:h2-stale-ack\"\nclaim-timeout = 1");
        this.topic = new H2TopicResource<>("test-topic", config.withFallback(H2TopicConfigs.settings()));
        
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer-service", "writer-port", ITopicWriter.class, "test-topic", ConfigFactory.empty())).orElseThrow();
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> reader1 = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-1", "reader-port-1", IResourceTopicReader.class, "test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "workers")))).orElseThrow();
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> reader2 = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-2", "reader-port-2", IResourceTopicReader.class, "test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "workers")))).orElseThrow();
        
        this.topic.setSimulationRun("20250101-STALE-ACK");
        
        // When - Write message, reader1 claims it but delays ACK
        BatchInfo message = BatchInfo.newBuilder()
            .setSimulationRunId("20250101-STALE-ACK")
            .setStoragePath("/data/batch_001.parquet")
            .setTickStart(100)
            .setTickEnd(200)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        
        writer.send(message);
        
        var claimedByReader1 = reader1.poll(5, TimeUnit.SECONDS);
        assertThat(claimedByReader1).isNotNull();
        
        // poll retries until the claim has expired, so reader2 gets the message as soon as
        // it is handed out again
        var reassignedToReader2 = reader2.poll(5, TimeUnit.SECONDS);
        assertThat(reassignedToReader2).isNotNull();
        assertThat(reassignedToReader2.messageId()).isEqualTo(claimedByReader1.messageId());
        
        // reader2 ACKs successfully
        reader2.ack(reassignedToReader2);
        
        // Then - reader1 tries to ACK with old claim version (should be rejected silently)
        reader1.ack(claimedByReader1);  // Stale ACK - should be rejected
        
        // Verify stale ACK counter (this is a delegate-level metric)
        if (reader1 instanceof H2TopicReaderDelegate delegate) {
            assertThat(delegate.getMetrics().get("delegate_stale_acks_rejected")).isEqualTo(1L);
        }
    }
    
    @Test
    @DisplayName("Should receive messages via polling")
    void shouldReceiveMessagesViaPolling() throws Exception {
        // Given - Setup topic with polling-based delivery
        Config config = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:h2-polling-test\"");
        this.topic = new H2TopicResource<>("polling-test-topic", config.withFallback(H2TopicConfigs.settings()));
        this.topic.setSimulationRun("RUN-POLLING-001");
        
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer-service", "writer-port", ITopicWriter.class, "polling-test-topic", ConfigFactory.empty())).orElseThrow();
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> reader = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-service", "reader-port", IResourceTopicReader.class, "polling-test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "polling-group")))).orElseThrow();
        
        BatchInfo message = BatchInfo.newBuilder()
            .setSimulationRunId("RUN-POLLING-001")
            .setStoragePath("/data/batch_001.parquet")
            .setTickStart(0)
            .setTickEnd(100)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        
        // When - Write message
        writer.send(message);
        
        // Then - Reader polls and eventually receives (up to 1 second delay for 500ms polling)
        TopicMessage<BatchInfo, AckToken> received = await()
            .atMost(2, TimeUnit.SECONDS)
            .pollInterval(100, TimeUnit.MILLISECONDS)
            .until(() -> reader.poll(100, TimeUnit.MILLISECONDS), result -> result != null);
        
        assertThat(received).isNotNull();
        assertThat(received.payload().getSimulationRunId()).isEqualTo("RUN-POLLING-001");
        assertThat(received.payload().getStoragePath()).isEqualTo("/data/batch_001.parquet");
        
        reader.ack(received);
    }
    
    @Test
    @DisplayName("Should dynamically resolve message types from google.protobuf.Any")
    void shouldDynamicallyResolveMessageTypes() throws Exception {
        // Given - Setup topic
        Config config = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:h2-types-test\"");
        this.topic = new H2TopicResource<>("types-test-topic", config.withFallback(H2TopicConfigs.settings()));
        this.topic.setSimulationRun("RUN-TYPES-001");
        
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer-service", "writer-port", ITopicWriter.class, "types-test-topic", ConfigFactory.empty())).orElseThrow();
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> reader = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-service", "reader-port", IResourceTopicReader.class, "types-test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "types-group")))).orElseThrow();
        
        BatchInfo message = BatchInfo.newBuilder()
            .setSimulationRunId("test-run-789")
            .setStoragePath("runs/test-run-789/batch_0000000000_0000000100.pb")
            .setTickStart(0)
            .setTickEnd(100)
            .setWrittenAtMs(System.currentTimeMillis())
            .build();
        
        // When - Message written with google.protobuf.Any (internally wrapped in TopicEnvelope)
        writer.send(message);
        var received = reader.poll(5, TimeUnit.SECONDS);
        
        // Then - Type correctly resolved from type URL in google.protobuf.Any
        assertThat(received).isNotNull();
        assertThat(received.payload()).isInstanceOf(BatchInfo.class);
        assertThat(received.payload().getSimulationRunId()).isEqualTo("test-run-789");
        assertThat(received.payload().getStoragePath()).isEqualTo("runs/test-run-789/batch_0000000000_0000000100.pb");
        assertThat(received.payload().getTickStart()).isEqualTo(0L);
        assertThat(received.payload().getTickEnd()).isEqualTo(100L);
        
        reader.ack(received);
    }
    
    @Test
    @DisplayName("Should allow new consumer groups to process historical messages")
    void shouldAllowNewConsumerGroupsToProcessHistoricalMessages() throws Exception {
        // Given - Setup topic and write 3 messages
        Config config = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:h2-replay-test\"");
        this.topic = new H2TopicResource<>("replay-test-topic", config.withFallback(H2TopicConfigs.settings()));
        this.topic.setSimulationRun("RUN-REPLAY-001");
        
        @SuppressWarnings("unchecked")
        ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
            new ResourceContext("writer-service", "writer-port", ITopicWriter.class, "replay-test-topic", ConfigFactory.empty())).orElseThrow();
        
        // Write 3 messages
        for (int i = 1; i <= 3; i++) {
            writer.send(BatchInfo.newBuilder()
                .setSimulationRunId("test-run-" + i)
                .setStoragePath(String.format("runs/test-run-%d/batch_0000000000_0000000100.pb", i))
                .setTickStart(i * 100L)
                .setTickEnd((i + 1) * 100L)
                .setWrittenAtMs(System.currentTimeMillis())
                .build());
        }
        
        // Group A processes all messages
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> readerA = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-a-service", "reader-port", IResourceTopicReader.class, "replay-test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "group-a")))).orElseThrow();
        
        for (int i = 0; i < 3; i++) {
            var msg = readerA.poll(5, TimeUnit.SECONDS);
            assertThat(msg).isNotNull();
            readerA.ack(msg);
        }
        
        // Verify group A has no more messages
        assertThat(readerA.poll(100, TimeUnit.MILLISECONDS)).isNull();
        
        // When - New consumer group B joins AFTER group A finished
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> readerB = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-b-service", "reader-port", IResourceTopicReader.class, "replay-test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "group-b")))).orElseThrow();
        
        // Then - Group B can still process all historical messages (replay functionality)
        Set<String> processedIds = new HashSet<>();
        Set<Long> processedTicks = new HashSet<>();
        
        for (int i = 0; i < 3; i++) {
            var msg = readerB.poll(5, TimeUnit.SECONDS);
            assertThat(msg).isNotNull();
            processedIds.add(msg.payload().getSimulationRunId());
            processedTicks.add(msg.payload().getTickStart());
            readerB.ack(msg);
        }
        
        // Verify all 3 historical messages were processed by group B
        assertThat(processedIds).containsExactlyInAnyOrder("test-run-1", "test-run-2", "test-run-3");
        assertThat(processedTicks).containsExactlyInAnyOrder(100L, 200L, 300L);
        
        // Verify group B has no more messages
        assertThat(readerB.poll(100, TimeUnit.MILLISECONDS)).isNull();
    }
    
    @Test
    @DisplayName("Should handle concurrent writes and reads from multiple threads (stress test)")
    void shouldHandleConcurrentWritesAndReads() throws Exception {
        // Given - Setup topic
        Config config = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:h2-concurrent-test\"");
        this.topic = new H2TopicResource<>("concurrent-test-topic", config.withFallback(H2TopicConfigs.settings()));
        this.topic.setSimulationRun("RUN-CONCURRENT-001");
        
        // Create 3 writer delegates (simulating parallel persistence services)
        List<ITopicWriter<BatchInfo>> writers = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            @SuppressWarnings("unchecked")
            ITopicWriter<BatchInfo> writer = (ITopicWriter<BatchInfo>) this.topic.getWrappedResource(
                new ResourceContext("writer-service-" + i, "writer-port", ITopicWriter.class, "concurrent-test-topic", ConfigFactory.empty())).orElseThrow();
            writers.add(writer);
        }
        
        // When - Phase 1: 3 writers each write 10 messages concurrently
        ExecutorService writeExecutor = Executors.newFixedThreadPool(3);
        CountDownLatch writeLatch = new CountDownLatch(30); // 3 writers × 10 messages
        AtomicInteger writeErrors = new AtomicInteger(0);
        
        for (int writerIdx = 0; writerIdx < 3; writerIdx++) {
            final int writerId = writerIdx;
            final ITopicWriter<BatchInfo> writer = writers.get(writerId);
            
            writeExecutor.submit(() -> {
                try {
                    for (int msgIdx = 0; msgIdx < 10; msgIdx++) {
                        BatchInfo message = BatchInfo.newBuilder()
                            .setSimulationRunId("RUN-CONCURRENT-001")
                            .setStoragePath(String.format("writer_%d/batch_%03d.parquet", writerId, msgIdx))
                            .setTickStart(writerId * 1000L + msgIdx * 100L)
                            .setTickEnd(writerId * 1000L + (msgIdx + 1) * 100L)
                            .setWrittenAtMs(System.currentTimeMillis())
                            .build();
                        
                        writer.send(message);
                        writeLatch.countDown();
                    }
                } catch (Exception e) {
                    writeErrors.incrementAndGet();
                    e.printStackTrace();
                }
            });
        }
        
        // Wait for all writes to complete
        await().atMost(10, TimeUnit.SECONDS).until(() -> writeLatch.getCount() == 0);
        writeExecutor.shutdown();
        assertThat(writeExecutor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        
        // Verify no write errors
        assertThat(writeErrors.get()).isEqualTo(0);
        
        // Then - Phase 2: Create 2 consumer groups with 2 readers each (4 readers total)
        // Group A: 2 competing consumers
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> readerA1 = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-a1-service", "reader-port", IResourceTopicReader.class, "concurrent-test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "group-a")))).orElseThrow();
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> readerA2 = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-a2-service", "reader-port", IResourceTopicReader.class, "concurrent-test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "group-a")))).orElseThrow();
        
        // Group B: 2 competing consumers
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> readerB1 = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-b1-service", "reader-port", IResourceTopicReader.class, "concurrent-test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "group-b")))).orElseThrow();
        
        @SuppressWarnings("unchecked")
        ITopicReader<BatchInfo, AckToken> readerB2 = (ITopicReader<BatchInfo, AckToken>) this.topic.getWrappedResource(
            new ResourceContext("reader-b2-service", "reader-port", IResourceTopicReader.class, "concurrent-test-topic", ConfigFactory.parseMap(Map.of("consumer-group", "group-b")))).orElseThrow();
        
        // Phase 3: All 4 readers consume messages concurrently
        ExecutorService readExecutor = Executors.newFixedThreadPool(4);
        
        // Track messages per consumer group (ensure no duplicates within group)
        Set<String> groupAMessages = ConcurrentHashMap.newKeySet();
        Set<String> groupBMessages = ConcurrentHashMap.newKeySet();
        
        // Track total reads (should be 60: 30 for group A + 30 for group B)
        CountDownLatch readLatch = new CountDownLatch(60);
        AtomicInteger readErrors = new AtomicInteger(0);
        
        // Reader A1 (group-a)
        readExecutor.submit(() -> consumeMessages(readerA1, groupAMessages, readLatch, readErrors));
        
        // Reader A2 (group-a)
        readExecutor.submit(() -> consumeMessages(readerA2, groupAMessages, readLatch, readErrors));
        
        // Reader B1 (group-b)
        readExecutor.submit(() -> consumeMessages(readerB1, groupBMessages, readLatch, readErrors));
        
        // Reader B2 (group-b)
        readExecutor.submit(() -> consumeMessages(readerB2, groupBMessages, readLatch, readErrors));
        
        // Wait for all reads to complete (60 total: 30 + 30)
        await().atMost(15, TimeUnit.SECONDS).until(() -> readLatch.getCount() == 0);
        readExecutor.shutdownNow(); // Stop readers
        assertThat(readExecutor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        
        // Verify no read errors
        assertThat(readErrors.get()).isEqualTo(0);
        
        // Verify pub/sub: Both groups received all 30 messages
        assertThat(groupAMessages).hasSize(30);
        assertThat(groupBMessages).hasSize(30);
        
        // Verify both groups processed the SAME 30 messages (pub/sub pattern!)
        // Union of both sets should still be 30 unique messages (they overlap completely)
        Set<String> allUniqueMessages = new HashSet<>();
        allUniqueMessages.addAll(groupAMessages);
        allUniqueMessages.addAll(groupBMessages);
        assertThat(allUniqueMessages).hasSize(30); // Same 30 messages in both groups
        
        // Verify metrics: 30 writes, 60 reads (30 per group), 60 acks
        Map<String, Number> metrics = this.topic.getMetrics();
        assertThat(metrics.get("messages_published")).isEqualTo(30L);
        assertThat(metrics.get("messages_received")).isEqualTo(60L);
        assertThat(metrics.get("messages_acknowledged")).isEqualTo(60L);
    }
    
    /**
     * Helper method: Consumer thread that reads and ACKs messages.
     * Thread-safe for concurrent execution.
     */
    private void consumeMessages(
            ITopicReader<BatchInfo, AckToken> reader,
            Set<String> processedKeys,
            CountDownLatch latch,
            AtomicInteger errors) {
        try {
            while (latch.getCount() > 0) {
                var msg = reader.poll(200, TimeUnit.MILLISECONDS);
                if (msg != null) {
                    // Track message (detect duplicates within consumer group)
                    boolean added = processedKeys.add(msg.payload().getStoragePath());
                    if (!added) {
                        // Duplicate detected! This should NEVER happen within a consumer group
                        errors.incrementAndGet();
                        System.err.println("DUPLICATE MESSAGE DETECTED: " + msg.payload().getStoragePath());
                    }
                    
                    // Acknowledge message
                    reader.ack(msg);
                    latch.countDown();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // Restore interrupt status
        } catch (Exception e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}

