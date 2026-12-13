package org.evochora.datapipeline.resources.broker;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.activemq.artemis.api.core.client.FailoverEventType;
import org.apache.activemq.artemis.jms.client.ActiveMQConnection;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.evochora.datapipeline.resources.Disturbance;
import org.messaginghub.pooled.jms.JmsPoolConnectionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.jms.Connection;
import jakarta.jms.JMSException;

/**
 * The connections of one resource to its Artemis broker. This is the one place that sets such
 * connections up, for the queue and for the topic alike.
 * <p>
 * <strong>A broker outage:</strong> two settings belong together here, and neither works without
 * the other.
 * <ul>
 *   <li>The Artemis connections set themselves up again when the broker comes back, however long
 *       it was away.</li>
 *   <li>The pool that keeps connections and sessions open for sending is told so. Left to
 *       itself it closes a connection on the first error the connection reports, which here is
 *       the outage. Artemis would restore the connection while the pool has already dropped it,
 *       and the pool would hand out sessions that are dead.</li>
 * </ul>
 * With both set, a send that is under way when the broker goes away waits and goes through once
 * the broker is back.
 * <p>
 * <strong>Thread Safety:</strong> safe for use by several threads.
 */
public final class BrokerConnections implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(BrokerConnections.class);

    /** The value of Artemis' reconnect attempts that stands for no limit. */
    private static final int RECONNECT_FOR_EVER = -1;

    private final String brokerUrl;
    private final String username;
    private final String password;
    private final int consumerWindowSize;
    private final int producerWindowSize;

    private final ActiveMQConnectionFactory connectionFactory;
    private final JmsPoolConnectionFactory sendingPool;
    private final Set<Connection> openConnections = ConcurrentHashMap.newKeySet();

    /**
     * Sets up the connections to a broker. No connection is opened yet.
     *
     * @param brokerUrl where the broker is
     * @param username the user to log in as
     * @param password that user's password
     * @param consumerWindowSize the bytes of messages a consumer fetches ahead of its work; 0 for none
     * @param producerWindowSize the bytes a producer may send before it asks the broker for
     *                           further credit; 0 leaves the size to Artemis
     * @param sendingConnections the connections the pool keeps for sending
     */
    public BrokerConnections(String brokerUrl, String username, String password,
                             int consumerWindowSize, int producerWindowSize, int sendingConnections) {
        this.brokerUrl = brokerUrl;
        this.username = username;
        this.password = password;
        this.consumerWindowSize = consumerWindowSize;
        this.producerWindowSize = producerWindowSize;
        this.connectionFactory = newConnectionFactory();

        this.sendingPool = new JmsPoolConnectionFactory();
        this.sendingPool.setConnectionFactory(connectionFactory);
        // The second half of the pair the class comment describes
        this.sendingPool.setFaultTolerantConnections(true);
        this.sendingPool.setMaxConnections(sendingConnections);
        this.sendingPool.start();
    }

    /**
     * Creates a connection factory for this broker, set up as every connection to it is: with
     * the login, the window sizes, and connections that set themselves up again. For a caller
     * that needs a factory of its own, which it closes itself.
     *
     * @return the factory
     */
    public ActiveMQConnectionFactory newConnectionFactory() {
        ActiveMQConnectionFactory factory = new ActiveMQConnectionFactory(brokerUrl, username, password);
        // The first half of the pair the class comment describes
        factory.setReconnectAttempts(RECONNECT_FOR_EVER);
        factory.setConsumerWindowSize(consumerWindowSize);
        if (producerWindowSize > 0) {
            factory.setProducerWindowSize(producerWindowSize);
        }
        return factory;
    }

    /**
     * Opens a connection of its own and starts it. It is closed with {@link #close()}, or
     * earlier with {@link #release(Connection)}.
     *
     * @return the started connection
     * @throws JMSException if the broker cannot be reached
     */
    public Connection open() throws JMSException {
        Connection connection = connectionFactory.createConnection();
        try {
            connection.start();
        } catch (JMSException e) {
            connection.close();
            throw e;
        }
        openConnections.add(connection);
        return connection;
    }

    /**
     * Closes a connection that {@link #open()} returned.
     *
     * @param connection the connection
     * @throws JMSException if closing fails
     */
    public void release(Connection connection) throws JMSException {
        openConnections.remove(connection);
        connection.close();
    }

    /**
     * Borrows a connection for sending from the pool. Closing it gives it back.
     *
     * @return the connection
     * @throws JMSException if the broker cannot be reached
     */
    public Connection borrowForSending() throws JMSException {
        return sendingPool.createConnection();
    }

    /**
     * Has a connection tell a resource when it loses the broker and when it has it back. Artemis
     * knows that before any operation fails: a receive simply waits through an outage.
     *
     * @param connection a connection {@link #open()} returned
     * @param disturbance where the resource keeps track of its disturbance
     * @throws JMSException if the connection takes no listener
     */
    public void watch(Connection connection, Disturbance disturbance) throws JMSException {
        ((ActiveMQConnection) connection).setFailoverListener(event -> {
            if (event == FailoverEventType.FAILURE_DETECTED) {
                disturbance.began("the connection to the broker is lost");
            } else if (event == FailoverEventType.FAILOVER_COMPLETED) {
                disturbance.ended();
            }
        });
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
     * How long to wait before an operation that failed is tried again: the interval at which a
     * lost connection is tried again.
     *
     * @return the interval in milliseconds
     */
    public long retryIntervalMs() {
        return connectionFactory.getRetryInterval();
    }

    /** Stops the pool and closes every connection that is still open. */
    @Override
    public void close() {
        try {
            sendingPool.stop();
        } catch (RuntimeException e) {
            log.debug("Error stopping the sending pool: {}", e.getMessage());
        }
        for (Connection connection : openConnections) {
            try {
                connection.close();
            } catch (JMSException | RuntimeException e) {
                log.debug("Error closing a connection: {}", e.getMessage());
            }
        }
        openConnections.clear();
        try {
            connectionFactory.close();
        } catch (RuntimeException e) {
            log.debug("Error closing the connection factory: {}", e.getMessage());
        }
    }
}
