package org.evochora.cli.commands.cleanup;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.apache.activemq.artemis.api.core.QueueConfiguration;
import org.apache.activemq.artemis.api.core.RoutingType;
import org.apache.activemq.artemis.core.config.impl.ConfigurationImpl;
import org.apache.activemq.artemis.core.server.ActiveMQServer;
import org.apache.activemq.artemis.core.server.embedded.EmbeddedActiveMQ;
import org.evochora.datapipeline.api.contracts.BatchInfo;
import org.evochora.datapipeline.backends.artemis.EmbeddedBrokerRegistry;
import org.evochora.datapipeline.resources.topics.ArtemisTopicResource;
import org.evochora.datapipeline.utils.RunIds;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link TopicCleaner} removes the topic of a run with the rules its address has at the
 * broker, and leaves those of the other runs.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
@AllowLog(level = LogLevel.ERROR, loggerPattern = "io\\.netty\\.util\\.ResourceLeakDetector")
// The broker can warn when a connection ends that reads from a temporary queue, as the management
// access of a topic does. No message is affected. The logger is off in a node.
@AllowLog(level = LogLevel.WARN, loggerPattern = "org\\.apache\\.activemq\\.artemis\\.core\\.server\\.impl\\.ServerSessionImpl",
    messagePattern = "AMQ229205: Address .* has bindings")
class TopicCleanerTest {

    private static final int SERVER_ID = 7;
    private static final String KEPT = RunIds.of(Instant.parse("2026-01-01T00:00:00Z"), "kept");
    private static final String REMOVED = RunIds.of(Instant.parse("2026-01-02T00:00:00Z"), "removed");
    private static final long MEMORY_LIMIT = 5_000_000;
    private static final long NO_LIMIT = -1;

    @TempDir
    Path dir;

    @AfterEach
    void stopBrokers() throws Exception {
        EmbeddedBrokerRegistry.resetForTesting();
    }

    /** Sets a topic up for each of the runs at a broker that keeps its data where the cleaner looks for it. */
    private void setUpTopicsOf(String... runIds) throws Exception {
        String dataDirectory = dir.resolve("topic").toString().replace("\\", "/");
        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readSettings("Test broker", ConfigFactory.parseString("""
            server-id = %d
            username = "tester"
            password = "secret"
            network { enabled = false }
            data-directory = "%s"
            data-directory-lock-timeout-ms = 5000
            persistence-enabled = true
            force-writes-to-disk = false
            journal-retention { enabled = false }
            max-disk-usage = -1
            """.formatted(SERVER_ID, dataDirectory))));
        for (String runId : runIds) {
            try (ArtemisTopicResource<BatchInfo> topic = new ArtemisTopicResource<>("batch-topic", ConfigFactory.parseString("""
                broker-url = "vm://%d"
                username = "tester"
                password = "secret"
                topic-name = "batch-topic"
                claim-timeout = 0
                consumer-window-size = 0
                metrics-window-seconds = 30
                redelivery-delay-ms = 100
                redelivery-multiplier = 1.0
                max-redelivery-delay-ms = 100
                max-size-bytes = %d
                page-size-bytes = 200000
                """.formatted(SERVER_ID, MEMORY_LIMIT)))) {
                topic.setSimulationRun(runId);
            }
        }
        EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
    }

    /** Something done with a broker that runs on the stored data. */
    @FunctionalInterface
    private interface BrokerUse<R> {
        R apply(ActiveMQServer broker) throws Exception;
    }

    private <R> R atTheStoredData(BrokerUse<R> use) throws Exception {
        String data = dir.resolve("topic").toString();
        ConfigurationImpl configuration = new ConfigurationImpl();
        configuration.setPersistenceEnabled(true).setSecurityEnabled(false).setJMXManagementEnabled(false)
            .setJournalDirectory(data + "/journal").setBindingsDirectory(data + "/bindings")
            .setLargeMessagesDirectory(data + "/largemessages").setPagingDirectory(data + "/paging");
        EmbeddedActiveMQ broker = new EmbeddedActiveMQ().setConfiguration(configuration);
        broker.start();
        try {
            return use.apply(broker.getActiveMQServer());
        } finally {
            broker.stop();
        }
    }

    /** Reads the memory limit of a run's address from what the broker has stored. */
    private long storedMemoryLimitOf(String runId) throws Exception {
        return atTheStoredData(broker ->
            broker.getAddressSettingsRepository().getMatch("batch-topic_" + runId).getMaxSizeBytes());
    }

    @Test
    void removingARunRemovesItsTopicWithTheRulesOfItsAddress() throws Exception {
        setUpTopicsOf(KEPT, REMOVED);
        assertThat(storedMemoryLimitOf(REMOVED)).as("the rules outlast the broker that set them").isEqualTo(MEMORY_LIMIT);
        TopicCleaner cleaner = new TopicCleaner(dir.toString());
        StringWriter output = new StringWriter();

        CleanupService.AreaStats stats = cleaner.cleanup(List.of(KEPT), List.of(REMOVED), true, new PrintWriter(output));

        assertThat(output.toString()).doesNotContain("FAILED").doesNotContain("ERROR");
        assertThat(stats).isEqualTo(new CleanupService.AreaStats(1, 1));
        assertThat(cleaner.listRunIds()).containsExactly(KEPT);
        assertThat(storedMemoryLimitOf(REMOVED)).isEqualTo(NO_LIMIT);
        assertThat(storedMemoryLimitOf(KEPT)).isEqualTo(MEMORY_LIMIT);
    }

    @Test
    void aRunWhoseAddressHasNoRulesIsRemovedToo() throws Exception {
        atTheStoredData(broker -> broker.createQueue(QueueConfiguration.of("batch-topic_" + REMOVED + ".stored")
            .setAddress("batch-topic_" + REMOVED).setRoutingType(RoutingType.MULTICAST).setAutoCreateAddress(true)));
        TopicCleaner cleaner = new TopicCleaner(dir.toString());
        StringWriter output = new StringWriter();

        CleanupService.AreaStats stats = cleaner.cleanup(List.of(), List.of(REMOVED), true, new PrintWriter(output));

        assertThat(output.toString()).doesNotContain("FAILED").doesNotContain("ERROR");
        assertThat(stats).isEqualTo(new CleanupService.AreaStats(0, 1));
        assertThat(cleaner.listRunIds()).isEmpty();
    }

    @Test
    void aDryRunLeavesTheTopicAndItsRules() throws Exception {
        setUpTopicsOf(REMOVED);
        TopicCleaner cleaner = new TopicCleaner(dir.toString());

        cleaner.cleanup(List.of(), List.of(REMOVED), false, new PrintWriter(new StringWriter()));

        assertThat(cleaner.listRunIds()).containsExactly(REMOVED);
        assertThat(storedMemoryLimitOf(REMOVED)).isEqualTo(MEMORY_LIMIT);
    }
}
