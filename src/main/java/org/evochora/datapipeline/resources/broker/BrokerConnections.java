package org.evochora.datapipeline.resources.broker;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.activemq.artemis.api.core.client.FailoverEventType;
import org.apache.activemq.artemis.jms.client.ActiveMQConnection;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.evochora.datapipeline.resources.Disturbance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.jms.Connection;
import jakarta.jms.JMSException;

/**
 * The connections of one resource to its Artemis broker. This is the one place that sets such
 * connections up, for the queue and for the topic alike.
 * <p>
 * <strong>One connection for each user:</strong> everything that works on the broker for a
 * service, a consumer, a producer, a topic reader or writer, and the management access of the
 * resource, opens a connection of its own here and keeps it. Stopping one of them touches no
 * other.
 * <p>
 * <strong>A broker outage:</strong> a connection that loses the broker is dead. Artemis does not
 * restore it: it would hold every call on that connection until the broker is back, and nothing
 * could then be stopped or closed. Instead every call on a dead connection fails at once, the
 * owner opens a new connection, and waiting through the outage is done by the owner's own loop,
 * which tries again after a pause and can be stopped at any time.
 * <p>
 * <strong>Thread Safety:</strong> safe for use by several threads.
 */
public final class BrokerConnections implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(BrokerConnections.class);

    /** The value of Artemis' reconnect attempts with which it restores no connection. */
    private static final int NO_RECONNECT = 0;

    private final String brokerUrl;
    private final String username;
    private final String password;
    private final int consumerWindowSize;
    private final int producerWindowSize;

    private final ActiveMQConnectionFactory connectionFactory;
    private final Set<Connection> openConnections = ConcurrentHashMap.newKeySet();
    /** The connections that have lost the broker; nothing can be done on them any more. */
    private final Set<Connection> deadConnections = ConcurrentHashMap.newKeySet();

    /**
     * Sets up the connections to a broker. No connection is opened yet.
     *
     * @param brokerUrl where the broker is
     * @param username the user to log in as
     * @param password that user's password
     * @param consumerWindowSize the bytes of messages a consumer fetches ahead of its work; 0 for none
     * @param producerWindowSize the bytes a producer may send before it asks the broker for
     *                           further credit; 0 leaves the size to Artemis
     */
    public BrokerConnections(String brokerUrl, String username, String password,
                             int consumerWindowSize, int producerWindowSize) {
        this.brokerUrl = brokerUrl;
        this.username = username;
        this.password = password;
        this.consumerWindowSize = consumerWindowSize;
        this.producerWindowSize = producerWindowSize;
        this.connectionFactory = newConnectionFactory();
    }

    /**
     * Creates a connection factory for this broker, set up as every connection to it is: with
     * the login, the window sizes, and connections that Artemis does not restore. For a caller
     * that needs a factory of its own, which it closes itself.
     *
     * @return the factory
     */
    public ActiveMQConnectionFactory newConnectionFactory() {
        ActiveMQConnectionFactory factory = new ActiveMQConnectionFactory(brokerUrl, username, password);
        factory.setReconnectAttempts(NO_RECONNECT);
        // There is one broker and no cluster to look for another one in. With this left on,
        // Artemis waits one retry interval for such a search before a connection attempt fails,
        // and whoever is stopped meanwhile waits with it.
        factory.setUseTopologyForLoadBalancing(false);
        // A send returns only when the broker has confirmed the message, whatever the URL says:
        // a queue or topic counts a message as delivered once its send has returned
        factory.setBlockOnDurableSend(true);
        factory.setConsumerWindowSize(consumerWindowSize);
        if (producerWindowSize > 0) {
            factory.setProducerWindowSize(producerWindowSize);
        }
        return factory;
    }

    /**
     * Opens a connection for one user and starts it. It is closed with {@link #release(Connection)},
     * or with {@link #close()} at the latest. When it loses the broker it is dead: the loss is
     * reported, {@link #isGone(Connection)} says so, and its owner opens a new one.
     *
     * @param disturbance where the loss of the broker is reported
     * @return the started connection
     * @throws JMSException if the broker cannot be reached
     */
    public Connection open(Disturbance disturbance) throws JMSException {
        Connection connection = connectionFactory.createConnection();
        try {
            ((ActiveMQConnection) connection).setFailoverListener(event -> {
                if (event == FailoverEventType.FAILURE_DETECTED) {
                    deadConnections.add(connection);
                    disturbance.began("the connection to the broker is lost");
                }
            });
            connection.start();
        } catch (JMSException e) {
            closeQuietly(connection);
            throw e;
        }
        openConnections.add(connection);
        return connection;
    }

    /**
     * Whether a connection has lost the broker or was closed, so that nothing can be done on it
     * any more.
     *
     * @param connection a connection {@link #open(Disturbance)} returned
     * @return true if its owner has to open a new one
     */
    public boolean isGone(Connection connection) {
        return deadConnections.contains(connection) || !openConnections.contains(connection);
    }

    /**
     * Closes a connection that {@link #open(Disturbance)} returned.
     *
     * @param connection the connection
     * @throws JMSException if closing fails
     */
    public void release(Connection connection) throws JMSException {
        openConnections.remove(connection);
        deadConnections.remove(connection);
        connection.close();
    }

    /**
     * Drops a connection without asking the broker, also when the broker can be reached. For a
     * connection on which a call was broken off: the answer to that call may still be on its
     * way, and closing in the ordinary way would take it for the answer to the close.
     *
     * @param connection a connection {@link #open(Disturbance)} returned
     */
    public void discard(Connection connection) {
        openConnections.remove(connection);
        deadConnections.remove(connection);
        ((ActiveMQConnection) connection).getSessionFactory().cleanup();
        closeQuietly(connection);
    }

    /**
     * How long a call to the broker waits for its answer.
     *
     * @return the time in milliseconds
     */
    public long callTimeoutMs() {
        return connectionFactory.getCallTimeout();
    }

    /**
     * How long to wait before an operation that failed is tried again.
     *
     * @return the interval in milliseconds
     */
    public long retryIntervalMs() {
        return connectionFactory.getRetryInterval();
    }

    /** Closes every connection that is still open. */
    @Override
    public void close() {
        for (Connection connection : openConnections) {
            closeQuietly(connection);
        }
        openConnections.clear();
        deadConnections.clear();
        try {
            connectionFactory.close();
        } catch (RuntimeException e) {
            log.debug("Error closing the connection factory: {}", e.getMessage());
        }
    }

    private static void closeQuietly(Connection connection) {
        try {
            connection.close();
        } catch (JMSException | RuntimeException e) {
            log.debug("Error closing a connection: {}", e.getMessage());
        }
    }
}
