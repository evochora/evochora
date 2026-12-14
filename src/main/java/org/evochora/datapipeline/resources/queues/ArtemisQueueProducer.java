package org.evochora.datapipeline.resources.queues;

import java.util.Collection;
import java.util.concurrent.TimeUnit;

import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.datapipeline.resources.broker.BrokerSession;
import org.evochora.util.CauseChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;

import jakarta.jms.BytesMessage;
import jakarta.jms.Connection;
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
 * <strong>Thread Safety:</strong> a producer belongs to one service. Its sends are made one at a
 * time.
 *
 * @param <T> Protobuf message type held in the queue
 */
final class ArtemisQueueProducer<T extends Message> extends AbstractResource
        implements IOutputQueueResource<T>, IWrappedResource, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ArtemisQueueProducer.class);

    private final ArtemisQueueResource<T> queue;

    private final BrokerSession connection;

    /** The JMS producer, and the session it was created on: another session needs another producer. */
    private MessageProducer producer;
    private Session producerSession;

    /**
     * Creates a producer on the given queue. The broker is not asked yet.
     *
     * @param queue the queue resource the producer sends to
     */
    ArtemisQueueProducer(ArtemisQueueResource<T> queue) {
        super(queue.getResourceName(), queue.getOptions());
        this.queue = queue;
        this.connection = queue.connections().session(queue.disturbance(), false, Session.AUTO_ACKNOWLEDGE);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Asks the broker for the size of the address and returns false if the byte limit is
     * reached. It returns false as well when the message cannot be sent because the broker
     * cannot be reached.
     */
    @Override
    public synchronized boolean offer(T element) {
        if (queue.isQueueAtCapacity()) {
            return false;
        }
        byte[] data = queue.serialize(element);
        try {
            send(data);
            connection.attemptSucceeded();
            queue.recordSent();
            return true;
        } catch (JMSException e) {
            connection.attemptFailed(e);
            return false;
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Blocking put. BLOCK policy withholds producer credits when address exceeds maxSizeBytes.
     */
    @Override
    public synchronized void put(T element) throws InterruptedException {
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
     * {@inheritDoc}
     * <p>
     * Blocking offer with timeout. Uses a connection of its own whose calls wait no longer than
     * the timeout, so that a queue that stays full ends the wait.
     */
    @Override
    public boolean offer(T element, long timeout, TimeUnit unit) throws InterruptedException {
        if (connection.isClosed()) {
            throw new IllegalStateException("The producer on queue '" + queue.getQueueName() + "' is closed");
        }
        byte[] data = queue.serialize(element);
        try {
            sendWithTimeout(data, unit.toMillis(timeout));
            queue.disturbance().attemptSucceeded();
            queue.recordSent();
            return true;
        } catch (JMSException e) {
            if (CauseChain.isInterruptInduced(e)) {
                throw new InterruptedException("offer() interrupted");
            }
            // Also the answer when the time ran out because the queue is full, which is no disturbance
            return false;
        }
    }

    /** {@inheritDoc} */
    @Override
    public void putAll(Collection<T> elements) throws InterruptedException {
        for (T element : elements) {
            put(element);
        }
    }

    /** {@inheritDoc} */
    @Override
    public int offerAll(Collection<T> elements) {
        if (elements == null) {
            throw new NullPointerException("elements collection cannot be null");
        }
        int count = 0;
        for (T element : elements) {
            if (element == null) {
                throw new NullPointerException("collection cannot contain null elements");
            }
            if (offer(element)) {
                count++;
            } else {
                break;
            }
        }
        return count;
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
     * Sends a serialized message over a temporary connection whose calls wait no longer than
     * the given time.
     */
    private void sendWithTimeout(byte[] data, long timeoutMs) throws JMSException {
        try (ActiveMQConnectionFactory timeoutFactory = queue.connections().newConnectionFactory()) {
            timeoutFactory.setBlockOnDurableSend(true);
            timeoutFactory.setCallTimeout(timeoutMs);

            try (Connection temporary = timeoutFactory.createConnection()) {
                temporary.start();
                try (Session temporarySession = temporary.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
                    try (MessageProducer temporaryProducer =
                             temporarySession.createProducer(temporarySession.createQueue(queue.getQueueName()))) {
                        temporaryProducer.setDeliveryMode(DeliveryMode.PERSISTENT);
                        BytesMessage message = temporarySession.createBytesMessage();
                        message.writeBytes(data);
                        temporaryProducer.send(message);
                    }
                }
            }
        }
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
     * Closes this producer's connection, which ends a put that waits for the broker. Closing it
     * a second time does nothing.
     */
    @Override
    public void close() {
        // Not under the producer's monitor, which a put that waits for the broker holds
        try {
            connection.close();
        } catch (JMSException e) {
            log.debug("Closing the connection of a producer on queue '{}': {}", queue.getQueueName(), e.getMessage());
        }
        queue.producerClosed(this);
    }
}
