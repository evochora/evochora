package org.evochora.node.processes.broker;

import jakarta.jms.JMSSecurityException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.util.Map;

import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.node.spi.ProcessStartException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import org.evochora.datapipeline.backends.artemis.EmbeddedBrokerRegistry;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import jakarta.jms.Connection;
import jakarta.jms.MessageConsumer;
import jakarta.jms.Queue;
import jakarta.jms.Session;

/**
 * Integration tests for {@link EmbeddedBrokerProcess}.
 * <p>
 * Verifies broker lifecycle management: start, clean shutdown, multi-broker support via
 * server-IDs, and the end of the start when another broker holds the data directory.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class EmbeddedBrokerProcessTest {

    @TempDir
    File testDir;

    @BeforeEach
    void ensureCleanState() throws Exception {
        EmbeddedBrokerRegistry.resetForTesting();
    }

    @AfterEach
    void cleanup() throws Exception {
        EmbeddedBrokerRegistry.resetForTesting();
    }

    @Test
    @DisplayName("Should start the embedded broker")
    @AllowLog(level = LogLevel.ERROR, loggerPattern = "io\\.netty\\.util\\.ResourceLeakDetector")

    void shouldStartTheBroker() {
        Config options = brokerOptions(0, "broker", false);

        EmbeddedBrokerProcess process = new EmbeddedBrokerProcess("test-broker", Map.of(), options);

        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isFalse();

        process.start();

        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isTrue();

        process.stop();

        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isFalse();
    }

    /** Whether a broker process runs is said by the startup sequence of the node, not by an option. */
    @Test
    @DisplayName("Should reject the option enabled, which the broker does not know")
    void shouldRejectTheOptionEnabled() {
        Config options = ConfigFactory.parseString("enabled = false").withFallback(brokerOptions(0, "broker", false));

        assertThatThrownBy(() -> new EmbeddedBrokerProcess("test-broker-disabled", Map.of(), options))
            .isInstanceOf(ProcessStartException.class)
            .hasMessageStartingWith("process 'test-broker-disabled': unknown setting 'enabled'");
        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isFalse();
    }

    /** A fault of the broker's options ends the start when the process is built, naming the process and the setting. */
    @Test
    @DisplayName("Should reject options that lack a setting of the broker")
    void shouldRejectOptionsThatLackASetting() {
        assertThatThrownBy(() -> new EmbeddedBrokerProcess("test-broker", Map.of(), ConfigFactory.empty()))
            .isInstanceOf(ProcessStartException.class)
            .hasMessage("process 'test-broker': setting 'server-id' is missing");
    }

    @Test
    @DisplayName("Should reject an option of the broker that has the wrong type")
    void shouldRejectAnOptionOfTheWrongType() {
        Config options = ConfigFactory.parseString("server-id = first").withFallback(brokerOptions(0, "broker", false));

        assertThatThrownBy(() -> new EmbeddedBrokerProcess("test-broker", Map.of(), options))
            .isInstanceOf(ProcessStartException.class)
            .hasMessageStartingWith("process 'test-broker': ")
            .hasMessageContaining("server-id");
    }

    @Test
    @DisplayName("Should reject options of the broker that do not fit together, naming the process")
    void shouldRejectOptionsThatDoNotFitTogether() {
        Config options = ConfigFactory.parseString("force-writes-to-disk = false").withFallback(brokerOptions(0, "broker", true));

        assertThatThrownBy(() -> new EmbeddedBrokerProcess("test-broker", Map.of(), options))
            .isInstanceOf(ProcessStartException.class)
            .hasMessageStartingWith("process 'test-broker': journal-retention.enabled=true requires force-writes-to-disk=true");
    }

    @Test
    @DisplayName("Should handle stop when broker not started")
    void shouldHandleStopWhenNotStarted() {
        EmbeddedBrokerProcess process = new EmbeddedBrokerProcess("test-broker-noop", Map.of(),
            brokerOptions(0, "broker", false));

        process.stop(); // Should not throw
        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isFalse();
    }

    /**
     * A broker whose data directory another broker holds, as the broker of a second node on the
     * same data would, waits as long as its options say and then ends the start of the node with a
     * message that names the process and the directory; nothing of it keeps running.
     */
    @Test
    @DisplayName("Should end the start when another broker holds the data directory")
    @AllowLog(level = LogLevel.ERROR, loggerPattern = "io\\.netty\\.util\\.ResourceLeakDetector")
    void shouldEndTheStartWhenAnotherBrokerHoldsTheDataDirectory() {
        EmbeddedBrokerProcess holder = new EmbeddedBrokerProcess("first-node-broker", Map.of(), brokerOptions(0, "shared", false));
        holder.start();
        Config sameDirectory = ConfigFactory.parseString("data-directory-lock-timeout-ms = 100")
            .withFallback(brokerOptions(1, "shared", false));
        EmbeddedBrokerProcess second = new EmbeddedBrokerProcess("second-node-broker", Map.of(), sameDirectory);

        String dataDirectory = testDir.getAbsolutePath().replace("\\", "/") + "/shared";
        assertThatThrownBy(second::start)
            .isInstanceOf(ProcessStartException.class)
            .hasMessage("process 'second-node-broker': its data directory " + dataDirectory + " is in use by another node");
        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(1)).as("the second broker does not run").isFalse();
        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).as("the first broker runs on").isTrue();

        holder.stop();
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

        // Stop queue broker, topic broker still running
        queueBroker.stop();
        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isTrue();
        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(1)).isFalse();

        topicBroker.stop();
        assertThat(EmbeddedBrokerRegistry.isBrokerStarted(0)).isFalse();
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
    // A race inside Artemis when a broker stops right after its last consumer has gone: the task
    // Artemis scheduled for that consumer runs when the stop has already taken the post office
    // away. The task would do nothing here; the stop goes on unharmed.
    @AllowLog(level = LogLevel.WARN, loggerPattern = "org\\.apache\\.activemq\\.artemis\\.utils\\.actors\\.OrderedExecutor",
        messagePattern = ".*PostOffice\\.getBinding.*\"this\\.postOffice\" is null.*")
    void shouldNeverGiveAMessageUp() throws Exception {
        Config withoutRedeliveryDelay = ConfigFactory.parseString("""
            address-settings { redelivery-delay-ms = 0, max-redelivery-delay-ms = 0 }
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
     * The complete options of a persistent broker whose files lie in a directory below the test
     * directory.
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
            server-id = %d
            username = "tester"
            password = "secret"
            network { enabled = false }
            data-directory = "%s"
            data-directory-lock-timeout-ms = 5000
            persistence-enabled = true
            force-writes-to-disk = %b
            max-disk-usage = -1
            journal-retention {
                enabled = %b
                directory = "%s/history"
                period-days = 0
                max-bytes = 0
            }
            address-settings {
                redelivery-delay-ms = 5000
                redelivery-multiplier = 2.0
                max-redelivery-delay-ms = 300000
                max-size-bytes = 20971520
                page-size-bytes = 104857600
            }
            """.formatted(serverId, dataDirectory, journalRetention, journalRetention, dataDirectory));
    }
}
