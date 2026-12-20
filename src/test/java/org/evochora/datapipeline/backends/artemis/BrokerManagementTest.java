package org.evochora.datapipeline.backends.artemis;

import org.slf4j.LoggerFactory;
import org.evochora.datapipeline.resources.Disturbance;
import org.apache.activemq.artemis.api.core.RoutingType;
import org.apache.activemq.artemis.api.core.QueueConfiguration;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;

import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.evochora.datapipeline.backends.artemis.BrokerManagement.BrokerManagementException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.ConfigFactory;

import jakarta.jms.Connection;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;

/**
 * Tests what {@link BrokerManagement} learns from a broker and has it do, over a connection to an
 * embedded broker without a retention journal. The replay of retained messages is covered where
 * a topic uses it, on a broker that retains.
 */
@Tag("integration")
class BrokerManagementTest {

    private static final String BROKER_URL = "vm://7";
    private static ActiveMQConnectionFactory connectionFactory;

    private Connection connection;
    private BrokerConnections connections;
    private BrokerManagement broker;
    private Session session;
    private String queueName;
    private Queue queue;
    private MessageProducer producer;

    @BeforeAll
    static void startBroker(@TempDir Path dataDirectory) {
        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", ConfigFactory.parseString("""
            server-id = 7
            username = "tester"
            password = "secret"
            network { enabled = false }
            data-directory = "%s"
            data-directory-lock-timeout-ms = 5000
            persistence-enabled = true
            force-writes-to-disk = false
            journal-retention {
                enabled = false
            }
            max-disk-usage = -1
            address-settings {
                redelivery-delay-ms = 0
                redelivery-multiplier = 1.0
                max-redelivery-delay-ms = 0
                max-size-bytes = 20971520
                page-size-bytes = 1048576
            }
            """.formatted(dataDirectory.toString().replace("\\", "/")))));
        connectionFactory = new ActiveMQConnectionFactory(BROKER_URL);
    }

    @AfterAll
    static void stopBroker() throws Exception {
        connectionFactory.close();
        EmbeddedBrokerRegistry.resetForTesting();
    }

    @BeforeEach
    void connect(TestInfo test) throws Exception {
        connection = connectionFactory.createConnection("tester", "secret");
        connection.start();
        connections = new BrokerConnections(BROKER_URL, "tester", "secret", 0, 0);
        broker = new BrokerManagement(connections, new Disturbance(
            LoggerFactory.getLogger(BrokerManagementTest.class), "The broker of the test", (code, message, details) -> { }));
        session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
        queueName = "management-" + test.getTestMethod().orElseThrow().getName();
        queue = session.createQueue(queueName);
        producer = session.createProducer(queue);
    }

    @AfterEach
    void disconnect() throws Exception {
        broker.close();
        connections.close();
        connection.close();
    }

    @Test
    @DisplayName("A message a consumer holds unacknowledged is counted in the queue, but does not wait")
    void aHeldMessageIsCountedButDoesNotWait() throws Exception {
        producer.send(session.createTextMessage("first"));
        producer.send(session.createTextMessage("second"));
        Session holding = connection.createSession(true, Session.SESSION_TRANSACTED);
        try (MessageConsumer consumer = holding.createConsumer(queue)) {
            assertThat(consumer.receive(5000)).isNotNull();
        }

        assertThat(broker.messageCount(queueName)).isEqualTo(2);
        assertThat(broker.waitingMessageCount(queueName)).isEqualTo(1);

        holding.rollback();
        assertThat(broker.waitingMessageCount(queueName)).isEqualTo(2);
    }

    @Test
    @DisplayName("A queue the broker does not have holds nothing")
    void aQueueTheBrokerDoesNotHaveHoldsNothing() {
        String missing = "management-no-such-queue";

        assertThat(broker.queueExists(missing)).isFalse();
        assertThat(broker.messageCount(missing)).isZero();
        assertThat(broker.waitingMessageCount(missing)).isZero();
        assertThat(broker.addressSize(missing)).isZero();
        assertThat(broker.removeAllMessages(missing)).isZero();
    }

    @Test
    @DisplayName("The size of an address grows with the messages it holds")
    void theSizeOfAnAddressGrowsWithItsMessages() throws Exception {
        producer.send(session.createTextMessage("x".repeat(10_000)));

        assertThat(broker.queueExists(queueName)).isTrue();
        assertThat(broker.addressSize(queueName)).isGreaterThanOrEqualTo(10_000);
    }

    @Test
    @DisplayName("Removing all messages empties the queue and tells how many there were")
    void removingAllMessagesEmptiesTheQueue() throws Exception {
        producer.send(session.createTextMessage("first"));
        producer.send(session.createTextMessage("second"));

        assertThat(broker.removeAllMessages(queueName)).isEqualTo(2);
        assertThat(broker.messageCount(queueName)).isZero();
    }

    @Test
    @DisplayName("A created queue has the properties it was given, and creating it twice changes nothing")
    void aCreatedQueueHasThePropertiesItWasGiven() throws Exception {
        String address = queueName + "-address";
        QueueConfiguration keepingTheNewest = QueueConfiguration.of(queueName + "-created").setAddress(address)
            .setAutoCreateAddress(true).setRoutingType(RoutingType.MULTICAST).setRingSize(1L);
        broker.createQueue(keepingTheNewest);
        broker.createQueue(keepingTheNewest);
        MessageProducer toAddress = session.createProducer(session.createTopic(address));

        toAddress.send(session.createTextMessage("first"));
        toAddress.send(session.createTextMessage("second"));

        assertThat(broker.messageCount(queueName + "-created")).describedAs("messages a queue limited to one holds").isEqualTo(1);
    }

    @Test
    @DisplayName("Rules set for an address hold for the messages sent to it")
    void rulesSetForAnAddressHold() throws Exception {
        broker.setAddressSettings(queueName, "{\"maxDeliveryAttempts\":1,\"redeliveryDelay\":0}");
        producer.send(session.createTextMessage("given up after one delivery"));
        Session rollingBack = connection.createSession(true, Session.SESSION_TRANSACTED);
        try (MessageConsumer consumer = rollingBack.createConsumer(queue)) {
            assertThat(consumer.receive(5000)).isNotNull();
        }
        rollingBack.rollback();

        assertThat(broker.messageCount(queueName)).describedAs("the broker gave the message up").isZero();
    }

    @Test
    @DisplayName("Rules the broker rejects are a failure")
    void rulesTheBrokerRejectsAreAFailure() {
        assertThatThrownBy(() -> broker.setAddressSettings(queueName, "{\"maxSizeBytes\":10,\"pageSizeBytes\":100}"))
            .isInstanceOf(BrokerManagementException.class)
            .hasMessageContaining("addAddressSettings");
    }

    @Test
    @DisplayName("A broker without a retention journal answers a replay with: nothing retained")
    void aBrokerWithoutRetentionReplaysNothing() throws Exception {
        producer.send(session.createTextMessage("not retained"));

        assertThat(broker.replay(queueName, queueName)).isFalse();
    }

    @Test
    @DisplayName("A broker that cannot be asked is a failure, not an answer")
    void aBrokerThatCannotBeAskedIsAFailure() throws Exception {
        connections.close();

        assertThatThrownBy(() -> broker.messageCount(queueName)).isInstanceOf(BrokerManagementException.class);
        assertThatThrownBy(() -> broker.queueExists(queueName)).isInstanceOf(BrokerManagementException.class);
    }
}
