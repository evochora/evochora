package org.evochora.datapipeline.resources.broker;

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
        brokerUrl = "tcp://127.0.0.1:" + port + "?retryInterval=200";
    }

    @AfterAll
    static void stopBroker() throws Exception {
        EmbeddedBrokerRegistry.resetForTesting();
    }

    @Test
    @DisplayName("A send that is under way while the broker is away returns normally, outage after outage")
    void aSendUnderWayWhileTheBrokerIsAwayReturnsNormally() throws Exception {
        try (BrokerConnections connections = new BrokerConnections(brokerUrl, "tester", "secret", 0, 0, 1)) {
            List<String> sent = new ArrayList<>();
            for (int outage = 1; outage <= 3; outage++) {
                send(connections, "before-" + outage);
                sent.add("before-" + outage);
                EmbeddedBrokerRegistry.stopBroker(SERVER_ID);
                Thread restart = new Thread(() -> {
                    try {
                        Thread.sleep(1_000);
                        EmbeddedBrokerRegistry.ensureStarted(brokerConfig);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }, "broker-restart");
                restart.start();

                String during = "during-" + outage;
                assertThatCode(() -> send(connections, during))
                    .describedAs("the send during outage %d", outage).doesNotThrowAnyException();
                sent.add(during);
                restart.join();
            }

            assertThat(received(connections)).containsExactlyElementsOf(sent);
        }
    }

    private static void send(BrokerConnections connections, String text) throws Exception {
        try (Connection connection = connections.borrowForSending();
             Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            session.createProducer(session.createQueue("connections-test")).send(session.createTextMessage(text));
        }
    }

    private static List<String> received(BrokerConnections connections) throws Exception {
        List<String> texts = new ArrayList<>();
        Connection connection = connections.open();
        Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
        try (MessageConsumer consumer = session.createConsumer(session.createQueue("connections-test"))) {
            Message message;
            while ((message = consumer.receive(1_000)) != null) {
                texts.add(((TextMessage) message).getText());
            }
        }
        return texts;
    }
}
