package org.evochora.datapipeline.resources.topics;

import jakarta.jms.BytesMessage;
import jakarta.jms.Connection;
import jakarta.jms.DeliveryMode;
import jakarta.jms.JMSException;
import jakarta.jms.MessageProducer;
import jakarta.jms.Session;

import org.evochora.datapipeline.api.contracts.TopicEnvelope;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.util.CauseChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;

/**
 * ActiveMQ Artemis implementation of a topic writer.
 * <p>
 * The writer sends over a connection of its own, which it opens when it first sends and keeps
 * with its session and its JMS producer. A connection that has lost the broker is replaced by a
 * new one, and a send that fails for the broker is tried again after a pause, however long the
 * broker is away.
 *
 * @param <T> The message type (must be a Protobuf {@link Message}).
 */
public class ArtemisTopicWriterDelegate<T extends Message> extends AbstractTopicDelegateWriter<ArtemisTopicResource<T>, T> {

    private static final Logger log = LoggerFactory.getLogger(ArtemisTopicWriterDelegate.class);

    /** The writer's connection with its session and JMS producer, opened on first use and replaced after a loss. */
    private Connection connection;
    private Session session;
    private MessageProducer producer;
    /** The topic the JMS producer sends to; the topic's name changes when the run is set. */
    private String producerTopicName;
    private boolean closed;

    /**
     * Creates a writer bound to the given topic resource.
     * <p>
     * No JMS connection is opened here. The writer opens a connection of its own when it first
     * sends and keeps it, with its session and its JMS producer, until it is closed.
     *
     * @param parent the Artemis topic resource the writer sends to
     * @param context the binding context (service name, usage type, parameters)
     */
    public ArtemisTopicWriterDelegate(ArtemisTopicResource<T> parent, ResourceContext context) {
        super(parent, context);
    }

    @Override
    protected void sendEnvelope(TopicEnvelope envelope) throws InterruptedException {
        // Fail fast: Do not allow writing messages until the simulation runId is set.
        // This prevents messages from being sent to a base topic without a runId suffix,
        // which could lead to them being ignored by all runId-specific consumers.
        if (getSimulationRunId() == null) {
            throw new IllegalStateException(
                "Attempted to send a message before simulation runId was set on the topic resource. " +
                "This would cause the message to be lost. Halting operation."
            );
        }

        // Always get the latest topic name from the parent resource, as it can change when the runId is set.
        final String currentTopicName = parent.getTopicName();

        // Returns once the broker has accepted the message. A send that fails is repeated: the
        // caller waits through a disturbance and learns of nothing but its own interruption.
        while (true) {
            try {
                send(currentTopicName, envelope);
                parent.disturbance().attemptSucceeded();
                return;
            } catch (JMSException e) {
                forgetConnectionAfter(e);
                // Check if this is caused by thread interruption (graceful shutdown)
                if (CauseChain.isInterruptInduced(e)) {
                    log.debug("JMS send interrupted during shutdown (topic: {})", currentTopicName);
                    throw new InterruptedException("JMS send interrupted");
                }
                parent.disturbance().attemptFailed(e.getMessage());
                Thread.sleep(parent.retryIntervalMs());
            }
        }
    }

    /**
     * Sends an envelope in one attempt, over the writer's own connection.
     *
     * @param topicName the topic to send to
     * @param envelope the envelope
     * @throws JMSException if the broker did not accept the message
     */
    private synchronized void send(String topicName, TopicEnvelope envelope) throws JMSException {
        openConnectionIfNeeded(topicName);
        BytesMessage message = session.createBytesMessage();
        message.writeBytes(envelope.toByteArray());

        // Add properties for filtering/routing
        message.setStringProperty("message_id", envelope.getMessageId());

        producer.send(message);
        log.debug("Sent message to Artemis topic: {}", topicName);

        // Record metrics (O(1) - AtomicLong increment + SlidingWindowCounter)
        parent.recordWrite();
    }

    /**
     * Opens the writer's connection with its session and JMS producer: on first use, after the
     * connection was lost, and when the topic's name has changed with the run.
     *
     * @throws JMSException if the broker cannot be reached
     */
    private void openConnectionIfNeeded(String topicName) throws JMSException {
        if (closed) {
            throw new jakarta.jms.IllegalStateException("The writer of topic '" + topicName + "' is closed");
        }
        if (connection != null && (parent.isGone(connection) || !topicName.equals(producerTopicName))) {
            closeConnection();
        }
        if (connection == null) {
            Connection opened = parent.createConnection();
            try {
                session = opened.createSession(false, Session.AUTO_ACKNOWLEDGE);
                producer = session.createProducer(session.createTopic(topicName));
                producer.setDeliveryMode(DeliveryMode.PERSISTENT);
                producerTopicName = topicName;
                connection = opened;
            } catch (JMSException | RuntimeException e) {
                parent.closeConnection(opened);
                throw e;
            }
        }
    }

    /**
     * Drops the connection after a send that failed. A send can fail with its answer still on
     * its way, and that answer would be taken for the answer to the next call on the same
     * session. The next send opens a new connection.
     */
    private synchronized void forgetConnectionAfter(JMSException failure) {
        log.debug("Send to topic failed, the writer's connection is replaced: {}", failure.getMessage());
        if (connection != null) {
            parent.discardConnection(connection);
            connection = null;
            session = null;
            producer = null;
            producerTopicName = null;
        }
    }

    private synchronized void closeConnection() {
        if (connection != null) {
            parent.closeConnection(connection);
            connection = null;
            session = null;
            producer = null;
            producerTopicName = null;
        }
    }

    @Override
    public UsageState getUsageState(String usageType) {
        return UsageState.ACTIVE;
    }

    @Override
    protected synchronized void closeDelegate() throws Exception {
        closed = true;
        closeConnection();
    }
}
