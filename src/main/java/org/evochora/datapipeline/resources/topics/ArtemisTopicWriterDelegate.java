package org.evochora.datapipeline.resources.topics;

import jakarta.jms.BytesMessage;
import jakarta.jms.DeliveryMode;
import jakarta.jms.JMSException;
import jakarta.jms.MessageProducer;
import jakarta.jms.Session;

import org.evochora.datapipeline.api.contracts.TopicEnvelope;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.backends.artemis.BrokerSession;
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

    private final BrokerSession connection;

    /** The JMS producer with the session and the topic it was created for: another of either needs another producer. */
    private MessageProducer producer;
    private Session producerSession;
    private String producerTopicName;

    /**
     * Creates a writer bound to the given topic resource.
     * <p>
     * The broker is not asked here. The writer's connection is opened when it first sends.
     *
     * @param parent the Artemis topic resource the writer sends to
     * @param context the binding context (service name, usage type, parameters)
     */
    public ArtemisTopicWriterDelegate(ArtemisTopicResource<T> parent, ResourceContext context) {
        super(parent, context);
        this.connection = parent.newSession(false, Session.AUTO_ACKNOWLEDGE);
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
                connection.attemptSucceeded();
                return;
            } catch (JMSException e) {
                if (connection.attemptFailed(e) == BrokerSession.Failure.INTERRUPTED) {
                    log.debug("JMS send interrupted during shutdown (topic: {})", currentTopicName);
                    throw new InterruptedException("JMS send interrupted");
                }
                connection.awaitRetry();
            }
        }
    }

    /**
     * Sends an envelope in one attempt, over the writer's own connection. The JMS producer is
     * created anew when the connection has been replaced or the topic's name has changed.
     *
     * @param topicName the topic to send to
     * @param envelope the envelope
     * @throws JMSException if the broker did not accept the message
     */
    private synchronized void send(String topicName, TopicEnvelope envelope) throws JMSException {
        Session session = connection.get();
        if (session != producerSession || !topicName.equals(producerTopicName)) {
            producer = session.createProducer(session.createTopic(topicName));
            producer.setDeliveryMode(DeliveryMode.PERSISTENT);
            producerSession = session;
            producerTopicName = topicName;
        }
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
     * {@inheritDoc}
     * <p>
     * The state is that of the topic.
     */
    @Override
    public UsageState getUsageState(String usageType) {
        return parent.getUsageState(usageType);
    }

    @Override
    protected void closeDelegate() throws Exception {
        // Not under the writer's monitor, which a send that waits for the broker's answer holds
        connection.close();
    }
}
