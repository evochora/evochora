package org.evochora.datapipeline.resources.queues;

import java.util.Collection;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.backends.artemis.BrokerSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;

import jakarta.jms.BytesMessage;
import jakarta.jms.DeliveryMode;
import jakarta.jms.JMSException;
import jakarta.jms.MessageProducer;
import jakarta.jms.Session;

/**
 * The producer one service has on an {@link ArtemisQueueResource}: its own connection with a
 * session and a JMS producer, through which the service puts its messages into the queue.
 * <p>
 * <strong>A connection of its own:</strong> the producer has its {@link BrokerSession}, which
 * is opened when it first sends and closed with it. Stopping and starting a service therefore
 * touches no other producer or consumer of the queue.
 * <p>
 * <strong>A disturbance:</strong> {@link #put(Message)} returns once the broker has accepted the
 * message. A send that fails is tried again after a pause, however long the broker is away; a
 * stop interrupts it there, and closing the producer ends it. The queue reports the disturbance.
 * <p>
 * <strong>The binding:</strong> the producer is what the service receives for its binding.
 * {@link AbstractQueueProducer} counts what it sends for that binding and records its failures.
 * <p>
 * <strong>Thread Safety:</strong> a producer belongs to one service. Its sends are made one at a
 * time.
 *
 * @param <T> Protobuf message type held in the queue
 */
final class ArtemisQueueProducer<T extends Message> extends AbstractQueueProducer<T> {

    private static final Logger log = LoggerFactory.getLogger(ArtemisQueueProducer.class);

    private final ArtemisQueueResource<T> queue;

    private final BrokerSession connection;

    /** The JMS producer, and the session it was created on: another session needs another producer. */
    private MessageProducer producer;
    private Session producerSession;

    /**
     * Creates a producer on the given queue. The broker is not asked yet.
     *
     * @param queue   the queue resource the producer sends to
     * @param context the binding this producer serves
     */
    ArtemisQueueProducer(ArtemisQueueResource<T> queue, ResourceContext context) {
        super(queue, context);
        this.queue = queue;
        this.connection = queue.connections().session(queue.disturbance(), false, Session.AUTO_ACKNOWLEDGE);
    }

    /**
     * Not supported. An Artemis queue holds its writers back while it is full and cannot refuse a
     * message: a send that has begun waits until the broker takes the message. A writer to this
     * queue uses {@link #put(Message)}.
     *
     * @throws UnsupportedOperationException always
     */
    @Override
    protected boolean offerElement(T element) {
        throw offerIsNotSupported();
    }

    /**
     * {@inheritDoc}
     * <p>
     * Blocking put. BLOCK policy withholds producer credits when address exceeds max-size-bytes.
     */
    @Override
    protected synchronized void putElement(T element) throws InterruptedException {
        byte[] data = queue.serialize(element);
        // Returns once the broker has accepted the message. A send that fails is repeated: the
        // caller waits through a disturbance and learns of nothing but its own interruption.
        while (true) {
            try {
                send(data);
                connection.attemptSucceeded();
                queue.recordSent();
                return;
            } catch (JMSException e) {
                if (connection.attemptFailed(e) == BrokerSession.Failure.INTERRUPTED) {
                    throw new InterruptedException("put() interrupted");
                }
                connection.awaitRetry();
            }
        }
    }

    /**
     * Not supported, as {@link #offer(Message)} is not: the wait of a send for a full queue has
     * no time limit, and nothing ends it without leaving open whether the message arrives later.
     *
     * @throws UnsupportedOperationException always
     */
    @Override
    protected boolean offerElement(T element, long timeout, TimeUnit unit) {
        throw offerIsNotSupported();
    }

    /**
     * {@inheritDoc}
     * <p>
     * Puts the elements one after the other.
     */
    @Override
    protected void putElements(Collection<T> elements) throws InterruptedException {
        for (T element : elements) {
            putElement(element);
        }
    }

    /**
     * Not supported, as {@link #offer(Message)} is not.
     *
     * @throws UnsupportedOperationException always
     */
    @Override
    protected int offerElements(Collection<T> elements) {
        throw offerIsNotSupported();
    }

    private UnsupportedOperationException offerIsNotSupported() {
        return new UnsupportedOperationException("Queue '" + queue.getQueueName() + "' holds its writers back while "
            + "it is full and cannot refuse a message; use put()");
    }

    /**
     * Sends a serialized message in one attempt, over the producer's own connection. The JMS
     * producer is created anew when the connection has been replaced.
     *
     * @param data the serialized message
     * @throws JMSException if the broker did not accept the message
     */
    private void send(byte[] data) throws JMSException {
        Session session = connection.get();
        if (session != producerSession) {
            producer = session.createProducer(session.createQueue(queue.getQueueName()));
            producer.setDeliveryMode(DeliveryMode.PERSISTENT);
            producerSession = session;
        }
        BytesMessage message = session.createBytesMessage();
        message.writeBytes(data);
        producer.send(message);
    }

    /**
     * {@inheritDoc}
     * <p>
     * The state is that of the queue: writing waits while the queue is full.
     */
    @Override
    public UsageState getUsageState(String usageType) {
        return queue.getUsageState(usageType);
    }

    /**
     * Closes this producer's connection, which ends a put that waits for the broker.
     */
    @Override
    protected void release() {
        // Not under the producer's monitor, which a put that waits for the broker holds
        try {
            connection.close();
        } catch (JMSException e) {
            log.debug("Closing the connection of a producer on queue '{}': {}", queue.getQueueName(), e.getMessage());
        }
    }
}
