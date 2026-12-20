package org.evochora.datapipeline.backends.artemis;

import org.apache.activemq.artemis.jms.client.ActiveMQSession;
import org.evochora.junit.extensions.logging.ExpectLog;
import jakarta.jms.JMSException;
import org.slf4j.LoggerFactory;
import org.evochora.datapipeline.resources.Disturbance;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.awaitility.Awaitility.await;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;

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
 * Tests what {@link BrokerConnections} promises about a broker outage: a connection that loses
 * the broker is dead, a call that waits on it returns, nothing on it waits for the broker any
 * more, and a new connection works once the broker is back.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
@AllowLog(level = LogLevel.ERROR, loggerPattern = "io\\.netty\\.util\\.ResourceLeakDetector")
// The broker warns when it finds that a client's connection has ended without the closing
// handshake, as it can when a resource is closed while it reconnects. It reports that on a thread
// of its own, so the line can fall into the test after the one that closed. The line is recognised
// by its code alone, because its text differs between operating systems. No message is affected.
@AllowLog(level = LogLevel.WARN, loggerPattern = "org\\.apache\\.activemq\\.artemis\\.core\\.client",
    messagePattern = "AMQ212037: .*")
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
            """.formatted(SERVER_ID, port, dataDirectory.toString().replace("\\", "/")));
        EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));
        brokerUrl = "tcp://127.0.0.1:" + port + "?retryInterval=20";
    }

    @AfterAll
    static void stopBroker() throws Exception {
        EmbeddedBrokerRegistry.resetForTesting();
    }

    @Test
    @DisplayName("A broker whose network port is taken does not count as started")
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Failed to start Embedded Artemis Broker \\(server-id=8\\)")
    void aBrokerWhoseNetworkPortIsTakenDoesNotCountAsStarted(@TempDir Path dataDirectory) throws Exception {
        // Taken on the very address the broker listens on: where a port is held on all addresses,
        // some systems still let another program open it on a single one
        try (ServerSocket taken = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            Config onATakenPort = ConfigFactory.parseString("server-id = 8, network.port = " + taken.getLocalPort()
                + ", data-directory = \"" + dataDirectory.toString().replace("\\", "/") + "\"")
                .withFallback(brokerConfig);

            assertThatThrownBy(() -> EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", onATakenPort)))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("Failed to start Embedded Artemis Broker (server-id=8)");
            assertThat(EmbeddedBrokerRegistry.isBrokerStarted(8)).isFalse();
        }
    }

    @Test
    @DisplayName("A send waits for the broker's confirmation also when the URL says otherwise")
    void aSendWaitsForTheBrokersConfirmationAlsoWhenTheUrlSaysOtherwise() throws Exception {
        try (BrokerConnections connections =
                 new BrokerConnections(brokerUrl + "&blockOnDurableSend=false", "tester", "secret", 0, 0);
             BrokerSession holder = connections.session(quietDisturbance(), false, Session.AUTO_ACKNOWLEDGE)) {
            ActiveMQSession session = (ActiveMQSession) holder.get();
            assertThat(session.getCoreSession().getSessionFactory().getServerLocator().isBlockOnDurableSend())
                .isTrue();
        }
    }

    @Test
    @DisplayName("A user's connection is opened by the first use and replaced after a call that failed")
    void aUsersConnectionIsOpenedByTheFirstUseAndReplacedAfterACallThatFailed() throws Exception {
        Disturbance disturbance = quietDisturbance();
        try (BrokerConnections connections = new BrokerConnections(brokerUrl, "tester", "secret", 0, 0);
             BrokerSession holder = connections.session(disturbance, false, Session.AUTO_ACKNOWLEDGE)) {
            assertThat(holder.current()).describedAs("the session before the first use").isNull();
            Session first = holder.get();
            assertThat(holder.get()).isSameAs(first);
            assertThat(holder.current()).isSameAs(first);

            // The broker refuses a call: a failed attempt, after which the connection is not used again
            JMSException refusal = catchThrowableOfType(JMSException.class,
                () -> first.createConsumer(first.createQueue("connections-test"), "neither a ( selector"));
            assertThat(holder.attemptFailed(refusal)).isEqualTo(BrokerSession.Failure.BROKER_FAILED);
            assertThat(disturbance.isOngoing()).describedAs("a refusal is a failed attempt").isTrue();
            assertThat(holder.current()).isNull();
            Session second = holder.get();
            assertThat(second).isNotSameAs(first);
            holder.attemptSucceeded();

            // An interrupted call is a stop and no disturbance
            JMSException interrupted = new JMSException("the call was interrupted");
            interrupted.initCause(new InterruptedException());
            assertThat(holder.attemptFailed(interrupted)).isEqualTo(BrokerSession.Failure.INTERRUPTED);
            assertThat(disturbance.isOngoing()).describedAs("a stop is no disturbance").isFalse();
            Session third = holder.get();
            assertThat(third).isNotSameAs(second);
            third.createProducer(third.createQueue("connections-test")).close();
        }
    }

    @Test
    @DisplayName("Closing a user's connection is final and ends its wait for the next attempt")
    void closingAUsersConnectionIsFinalAndEndsItsWait() throws Exception {
        ExecutorService waiter = Executors.newSingleThreadExecutor();
        // An interval no test waits out: the wait ends by the close or not at all
        try (BrokerConnections connections =
                 new BrokerConnections(brokerUrl.replace("retryInterval=20", "retryInterval=600000"), "tester", "secret", 0, 0)) {
            BrokerSession holder = connections.session(quietDisturbance(), false, Session.AUTO_ACKNOWLEDGE);
            holder.get();
            CompletableFuture<Thread> waitingThread = new CompletableFuture<>();
            Future<?> waiting = waiter.submit(() -> {
                waitingThread.complete(Thread.currentThread());
                holder.awaitRetry();
                return null;
            });
            // The close has to end a wait that has begun, not prevent one
            awaitWaiting(waitingThread.get(10, TimeUnit.SECONDS));

            holder.close();

            waiting.get(10, TimeUnit.SECONDS);
            assertThat(holder.isClosed()).isTrue();
            assertThat(holder.current()).isNull();
            assertThatThrownBy(holder::get).isInstanceOf(IllegalStateException.class);
            holder.awaitRetry();
            holder.close();
        } finally {
            waiter.shutdownNow();
        }
    }

    /** Returns once the thread waits with a time limit, as a receive or a wait for the next attempt does. */
    private static void awaitWaiting(Thread thread) {
        await().atMost(10, TimeUnit.SECONDS).pollInterval(5, TimeUnit.MILLISECONDS)
            .until(() -> thread.getState() == Thread.State.TIMED_WAITING);
    }

    private static Disturbance quietDisturbance() {
        // Reports to a logger that no test watches for what it says
        return new Disturbance(org.slf4j.helpers.NOPLogger.NOP_LOGGER, "The broker of the test", (code, message, details) -> { });
    }

    @Test
    @DisplayName("A connection that loses the broker is dead, and a new one works once the broker is back")
    @ExpectLog(level = LogLevel.WARN, messagePattern = "The broker of the test is disturbed and keeps trying: .*")
    void aConnectionThatLosesTheBrokerIsDeadAndANewOneWorks() throws Exception {
        ExecutorService waiter = Executors.newSingleThreadExecutor();
        Disturbance disturbance = new Disturbance(LoggerFactory.getLogger(BrokerConnectionsTest.class),
            "The broker of the test", (code, message, details) -> { });
        try (BrokerConnections connections = new BrokerConnections(brokerUrl, "tester", "secret", 0, 0)) {
            Connection lost = connections.open(disturbance);
            Session session = lost.createSession(false, Session.AUTO_ACKNOWLEDGE);
            MessageConsumer consumer = session.createConsumer(session.createQueue("connections-test"));
            CompletableFuture<Thread> receivingThread = new CompletableFuture<>();
            Future<Message> waiting = waiter.submit(() -> {
                receivingThread.complete(Thread.currentThread());
                return consumer.receive(30_000);
            });
            // The loss of the broker has to end a receive that waits, not one that starts afterwards
            awaitWaiting(receivingThread.get(10, TimeUnit.SECONDS));

            EmbeddedBrokerRegistry.stopBroker(SERVER_ID);

            // The receive that waited returns, without a message and without waiting for the broker
            assertThat(waiting.get(10, TimeUnit.SECONDS)).isNull();
            await().atMost(10, TimeUnit.SECONDS).pollInterval(10, TimeUnit.MILLISECONDS)
                .until(() -> connections.isGone(lost));
            assertThat(disturbance.isOngoing()).isTrue();
            // Nothing on the dead connection waits for the broker: a call fails, and closing returns
            assertThatThrownBy(() -> lost.createSession(false, Session.AUTO_ACKNOWLEDGE)).isInstanceOf(JMSException.class);
            Future<?> closing = waiter.submit(() -> {
                connections.release(lost);
                return null;
            });
            closing.get(10, TimeUnit.SECONDS);
            // No connection can be opened while the broker is away
            assertThatThrownBy(() -> connections.open(disturbance)).isInstanceOf(JMSException.class);

            EmbeddedBrokerRegistry.ensureStarted(EmbeddedBrokerRegistry.readOptions("Test broker", brokerConfig));

            Connection renewed = connections.open(disturbance);
            Session renewedSession = renewed.createSession(false, Session.AUTO_ACKNOWLEDGE);
            renewedSession.createProducer(renewedSession.createQueue("connections-test"))
                .send(renewedSession.createTextMessage("after"));
            Message received = renewedSession.createConsumer(renewedSession.createQueue("connections-test")).receive(10_000);
            assertThat(received).isNotNull();
            assertThat(((TextMessage) received).getText()).isEqualTo("after");
        } finally {
            waiter.shutdownNow();
        }
    }
}
