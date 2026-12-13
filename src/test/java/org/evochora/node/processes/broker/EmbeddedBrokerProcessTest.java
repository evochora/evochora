package org.evochora.node.processes.broker;

import jakarta.jms.JMSSecurityException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.util.Comparator;
import java.nio.file.Path;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Map;

import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.evochora.datapipeline.resources.broker.EmbeddedBrokerRegistry;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import jakarta.jms.Connection;
import jakarta.jms.MessageConsumer;
import jakarta.jms.Queue;
import jakarta.jms.Session;

/**
 * Integration tests for {@link EmbeddedBrokerProcess}.
 * <p>
 * Verifies broker lifecycle management: start with enabled=true, skip with
 * enabled=false, clean shutdown, and multi-broker support via server-IDs.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class EmbeddedBrokerProcessTest {

    private File testDir;

    @BeforeEach
    void ensureCleanState() throws Exception {
        EmbeddedBrokerRegistry.resetForTesting();
        testDir = Files.createTempDirectory("artemis-process-test-").toFile();
    }

    @AfterEach
    void cleanup() throws Exception {
        try {
            EmbeddedBrokerRegistry.resetForTesting();
        } finally {
            deleteDirectory(testDir);
        }
    }

    @Test
    @DisplayName("Should start embedded broker when enabled")
    @AllowLog(level = LogLevel.ERROR, loggerPattern = "io\\.netty\\.util\\.ResourceLeakDetector")

    void shouldStartBrokerWhenEnabled() {
        Config options = brokerOptions(0, "broker", false);

        EmbeddedBrokerProcess process = new EmbeddedBrokerProcess("test-broker", Map.of(), options);

        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isFalse();

        process.start();

        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isTrue();
        assertThat(EmbeddedBrokerRegistry.getServer(0)).isNotNull();

        process.stop();

        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isFalse();
    }

    @Test
    @DisplayName("Should skip startup when disabled")
    void shouldSkipWhenDisabled() {
        Config options = ConfigFactory.parseString("enabled = false");

        EmbeddedBrokerProcess process = new EmbeddedBrokerProcess("test-broker-disabled", Map.of(), options);
        process.start();

        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isFalse();
    }

    @Test
    @DisplayName("Should reject options that do not say whether the broker is enabled")
    void shouldRejectMissingEnabled() {
        assertThatThrownBy(() -> new EmbeddedBrokerProcess("test-broker", Map.of(), ConfigFactory.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Embedded broker process 'test-broker': setting 'enabled' is missing");
    }

    @Test
    @DisplayName("Should handle stop when broker not started")
    void shouldHandleStopWhenNotStarted() {
        Config options = ConfigFactory.parseString("enabled = false");

        EmbeddedBrokerProcess process = new EmbeddedBrokerProcess("test-broker-noop", Map.of(), options);
        process.start();
        process.stop(); // Should not throw
    }

    @Test
    @DisplayName("Should run two brokers with different server-IDs independently")
    @AllowLog(level = LogLevel.ERROR, loggerPattern = "io\\.netty\\.util\\.ResourceLeakDetector")

    void shouldRunTwoBrokersIndependently() {
        Config topicBrokerConfig = brokerOptions(0, "topic", true);
        Config queueBrokerConfig = brokerOptions(1, "queue", false);

        EmbeddedBrokerProcess topicBroker = new EmbeddedBrokerProcess("topic-broker", Map.of(), topicBrokerConfig);
        EmbeddedBrokerProcess queueBroker = new EmbeddedBrokerProcess("queue-broker", Map.of(), queueBrokerConfig);

        // Start both
        topicBroker.start();
        queueBroker.start();

        // Both running independently
        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isTrue();
        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(1)).isTrue();
        assertThat(EmbeddedBrokerRegistry.getServer(0)).isNotNull();
        assertThat(EmbeddedBrokerRegistry.getServer(1)).isNotNull();
        assertThat(EmbeddedBrokerRegistry.getServer(0)).isNotSameAs(EmbeddedBrokerRegistry.getServer(1));

        // Retention only on topic broker
        assertThat(EmbeddedBrokerRegistry.getServer(0).getConfiguration().getJournalRetentionDirectory()).isNotNull();
        assertThat(EmbeddedBrokerRegistry.getServer(1).getConfiguration().getJournalRetentionDirectory()).isNull();

        // Stop queue broker, topic broker still running
        queueBroker.stop();
        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isTrue();
        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(1)).isFalse();

        topicBroker.stop();
        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isFalse();
    }

    /**
     * A broker waits for the disk exactly when its options say so: the journal records and the
     * bodies of large messages are forced together.
     */
    @Test
    @DisplayName("Should force writes to disk only on the broker whose options ask for it")
    @AllowLog(level = LogLevel.ERROR, loggerPattern = "io\\.netty\\.util\\.ResourceLeakDetector")
    void shouldForceWritesToDiskOnlyWhereTheOptionsAskForIt() {
        EmbeddedBrokerProcess forcingBroker = new EmbeddedBrokerProcess("forcing-broker", Map.of(),
            brokerOptions(0, "forcing", true));
        EmbeddedBrokerProcess notForcingBroker = new EmbeddedBrokerProcess("not-forcing-broker", Map.of(),
            brokerOptions(1, "not-forcing", false));
        forcingBroker.start();
        notForcingBroker.start();

        var forcing = EmbeddedBrokerRegistry.getServer(0).getConfiguration();
        assertThat(forcing.isJournalSyncNonTransactional()).isTrue();
        assertThat(forcing.isJournalSyncTransactional()).isTrue();
        assertThat(forcing.isJournalDatasync()).isTrue();
        assertThat(forcing.isLargeMessageSync()).isTrue();

        var notForcing = EmbeddedBrokerRegistry.getServer(1).getConfiguration();
        assertThat(notForcing.isJournalSyncNonTransactional()).isFalse();
        assertThat(notForcing.isJournalSyncTransactional()).isFalse();
        assertThat(notForcing.isJournalDatasync()).isFalse();
        assertThat(notForcing.isLargeMessageSync()).isFalse();

        notForcingBroker.stop();
        forcingBroker.stop();
    }

    /**
     * A message leaves the broker only when a consumer acknowledges it: however often a consumer
     * hands it back, the broker delivers it again.
     */
    @Test
    @DisplayName("A broker accepts only connections that log in as its user")
    void aBrokerAcceptsOnlyConnectionsThatLogInAsItsUser() throws Exception {
        new EmbeddedBrokerProcess("test-broker", Map.of(), brokerOptions(0, "broker", false)).start();

        try (ActiveMQConnectionFactory factory = new ActiveMQConnectionFactory("vm://0")) {
            assertThatThrownBy(factory::createConnection).isInstanceOf(JMSSecurityException.class);
            assertThatThrownBy(() -> factory.createConnection("tester", "wrong"))
                .isInstanceOf(JMSSecurityException.class);
            try (Connection connection = factory.createConnection("tester", "secret")) {
                assertThat(connection.getClientID()).isNull();
            }
        }
    }

    @Test
    @DisplayName("Should deliver a message again however often it is handed back")
    @AllowLog(level = LogLevel.ERROR, loggerPattern = "io\\.netty\\.util\\.ResourceLeakDetector")
    void shouldNeverGiveAMessageUp() throws Exception {
        Config withoutRedeliveryDelay = ConfigFactory.parseString("""
            addressSettings { redeliveryDelayMs = 0, maxRedeliveryDelayMs = 0 }
            """).withFallback(brokerOptions(0, "broker", false));
        EmbeddedBrokerProcess process = new EmbeddedBrokerProcess("test-broker", Map.of(), withoutRedeliveryDelay);
        process.start();

        try (ActiveMQConnectionFactory factory = new ActiveMQConnectionFactory("vm://0");
             Connection connection = factory.createConnection("tester", "secret")) {
            connection.start();
            Session session = connection.createSession(true, Session.SESSION_TRANSACTED);
            Queue queue = session.createQueue("handed-back");
            session.createProducer(queue).send(session.createTextMessage("chunk"));
            session.commit();

            MessageConsumer consumer = session.createConsumer(queue);
            int deliveries = 0;
            for (int i = 0; i < 12; i++) {
                assertThat(consumer.receive(2000)).as("delivery %d", i + 1).isNotNull();
                deliveries++;
                session.rollback();
            }
            assertThat(deliveries).isEqualTo(12);
        }

        process.stop();
    }

    /**
     * The complete options of an enabled, persistent broker whose files lie in a directory of its
     * own below the test directory.
     *
     * @param serverId the InVM server-ID of the broker
     * @param directory the name of the broker's directory below the test directory
     * @param journalRetention whether the broker keeps its messages for replay, and with that
     *                         whether it forces its writes to disk
     * @return the options block of the broker process
     */
    private Config brokerOptions(int serverId, String directory, boolean journalRetention) {
        String dataDirectory = testDir.getAbsolutePath().replace("\\", "/") + "/" + directory;
        return ConfigFactory.parseString("""
            enabled = true
            serverId = %d
            username = "tester"
            password = "secret"
            network { enabled = false }
            dataDirectory = "%s"
            persistenceEnabled = true
            forceWritesToDisk = %b
            maxDiskUsage = -1
            journalRetention {
                enabled = %b
                directory = "%s/history"
                periodDays = 0
                maxBytes = 0
            }
            addressSettings {
                redeliveryDelayMs = 5000
                redeliveryMultiplier = 2.0
                maxRedeliveryDelayMs = 300000
                maxSizeBytes = 20971520
                pageSizeBytes = 104857600
            }
            """.formatted(serverId, dataDirectory, journalRetention, journalRetention, dataDirectory));
    }

    /** Removes the directory with everything in it; a path that cannot be deleted fails the caller. */
    private static void deleteDirectory(File dir) throws IOException {
        if (dir == null || !dir.exists()) {
            return;
        }
        try (var paths = Files.walk(dir.toPath())) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
