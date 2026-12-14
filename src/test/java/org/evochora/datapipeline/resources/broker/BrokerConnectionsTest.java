package org.evochora.datapipeline.resources.broker;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.CountDownLatch;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import jakarta.jms.Connection;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;

/**
 * Tests that the connections {@link BrokerConnections} sets up get through a broker outage: a
 * send that is under way when the broker goes away returns normally once it is back. That holds
 * only while the Artemis connections reconnect and the sending pool knows of it; with either
 * setting missing the send fails on a session the pool has closed.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
@AllowLog(level = LogLevel.ERROR, loggerPattern = "io\\.netty\\.util\\.ResourceLeakDetector")
class BrokerConnectionsTest {

    private static final int SERVER_ID = 9;
    private static Config brokerConfig;
    private static String brokerUrl;

    @BeforeAll
    static void startBroker(@TempDir Path dataDirectory) throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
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
                enabled = false
            }
            maxDiskUsage = -1
            addressSettings {
                redeliveryDelayMs = 0
                redeliveryMultiplier = 1.0
                maxRedeliveryDelayMs = 0
                maxSizeBytes = 20971520
                pageSizeBytes = 1048576
            }
            """.formatted(SERVER_ID, port, dataDirectory.toString().replace("\\", "/")));
        EmbeddedBrokerRegistry.ensureStarted(brokerConfig);
        brokerUrl = "tcp://127.0.0.1:" + port + "?retryInterval=20";
    }

    @AfterAll
    static void stopBroker() throws Exception {
        EmbeddedBrokerRegistry.resetForTesting();
    }

    @Test
    @DisplayName("A send that is under way while the broker is away returns normally")
    void aSendUnderWayWhileTheBrokerIsAwayReturnsNormally() throws Exception {
        ExecutorService sender = Executors.newSingleThreadExecutor();
        try (BrokerConnections connections = new BrokerConnections(brokerUrl, "tester", "secret", 0, 0, 1)) {
            // The pool hands the session of this send out again for the next one
            send(connections, "before");
            EmbeddedBrokerRegistry.stopBroker(SERVER_ID);

            // The send starts while the broker is away and has to wait for it
            CountDownLatch sending = new CountDownLatch(1);
            Future<?> waiting = sender.submit(() -> {
                sending.countDown();
                send(connections, "during");
                return null;
            });
            assertThat(sending.await(10, TimeUnit.SECONDS)).isTrue();
            EmbeddedBrokerRegistry.ensureStarted(brokerConfig);

            assertThatCode(() -> waiting.get(10, TimeUnit.SECONDS))
                .describedAs("the send during the outage").doesNotThrowAnyException();
            assertThat(received(connections, 2)).containsExactly("before", "during");
        } finally {
            sender.shutdownNow();
        }
    }

    private static void send(BrokerConnections connections, String text) throws Exception {
        try (Connection connection = connections.borrowForSending();
             Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            session.createProducer(session.createQueue("connections-test")).send(session.createTextMessage(text));
        }
    }

    /** Takes the given number of messages from the queue, in the order the broker delivers them. */
    private static List<String> received(BrokerConnections connections, int count) throws Exception {
        List<String> texts = new ArrayList<>();
        Connection connection = connections.open();
        Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
        try (MessageConsumer consumer = session.createConsumer(session.createQueue("connections-test"))) {
            while (texts.size() < count) {
                Message message = consumer.receive(10_000);
                assertThat(message).describedAs("message %d of %d", texts.size() + 1, count).isNotNull();
                texts.add(((TextMessage) message).getText());
            }
            assertThat(consumer.receiveNoWait()).describedAs("a message beyond those sent").isNull();
        }
        return texts;
    }
}
