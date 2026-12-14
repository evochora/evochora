package org.evochora.datapipeline.resources.queues;

import java.util.Collection;
import java.util.concurrent.TimeUnit;

import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.evochora.datapipeline.api.resources.IWrappedResource;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.resources.AbstractResource;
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
 * <strong>A connection of its own:</strong> the producer opens its connection when it first
 * sends, keeps it with its session and its JMS producer for all further sends, and closes it
 * when it is closed. Stopping and starting a service therefore touches no other producer or
 * consumer of the queue. A connection that has lost the broker is replaced by a new one.
 * <p>
 * <strong>A disturbance:</strong> {@link #put(Message)} returns once the broker has accepted the
 * message. A send that fails for the broker is tried again after a pause, however long the
 * broker is away; the pause is where a stop interrupts it. The queue reports the disturbance.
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

    /** The producer's connection with its session and JMS producer, opened on first use and replaced after a loss. */
    private Connection connection;
    private Session session;
    private MessageProducer producer;
    private boolean closed;

    /**
     * Creates a producer on the given queue. The broker is not asked yet.
     *
     * @param queue the queue resource the producer sends to
     */
    ArtemisQueueProducer(ArtemisQueueResource<T> queue) {
        super(queue.getResourceName(), queue.getOptions());
        this.queue = queue;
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
            queue.disturbance().attemptSucceeded();
            queue.recordSent();
            return true;
        } catch (JMSException e) {
            forgetConnectionAfter(e);
            queue.disturbance().attemptFailed(e.getMessage());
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
                queue.disturbance().attemptSucceeded();
                queue.recordSent();
                return;
            } catch (JMSException e) {
                forgetConnectionAfter(e);
                if (CauseChain.isInterruptInduced(e)) {
                    throw new InterruptedException("put() interrupted");
                }
                queue.disturbance().attemptFailed(e.getMessage());
                Thread.sleep(queue.retryIntervalMs());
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
     * Sends a serialized message in one attempt, over the producer's own connection.
     *
     * @param data the serialized message
     * @throws JMSException if the broker did not accept the message
     */
    private void send(byte[] data) throws JMSException {
        openConnectionIfNeeded();
        BytesMessage message = session.createBytesMessage();
        message.writeBytes(data);
        producer.send(message);
    }

    /**
     * Opens the producer's connection with its session and JMS producer, on first use and after
     * the connection was lost.
     *
     * @throws JMSException if the broker cannot be reached
     */
    private void openConnectionIfNeeded() throws JMSException {
        if (closed) {
            throw new jakarta.jms.IllegalStateException("The producer on queue '" + queue.getQueueName() + "' is closed");
        }
        if (connection != null && queue.connections().isGone(connection)) {
            closeConnection();
        }
        if (connection == null) {
            Connection opened = queue.connections().open(queue.disturbance());
            try {
                session = opened.createSession(false, Session.AUTO_ACKNOWLEDGE);
                producer = session.createProducer(session.createQueue(queue.getQueueName()));
                producer.setDeliveryMode(DeliveryMode.PERSISTENT);
                connection = opened;
            } catch (JMSException | RuntimeException e) {
                release(opened);
                throw e;
            }
        }
    }

    /**
     * Drops the connection after a send that failed. A send can fail with its answer still on
     * its way, and that answer would be taken for the answer to the next call on the same
     * session. The next send opens a new connection.
     */
    private void forgetConnectionAfter(JMSException failure) {
        log.debug("Send to queue '{}' failed, its connection is replaced: {}", queue.getQueueName(), failure.getMessage());
        if (connection != null) {
            queue.connections().discard(connection);
            connection = null;
            session = null;
            producer = null;
        }
    }

    private void closeConnection() {
        if (connection != null) {
            release(connection);
            connection = null;
            session = null;
            producer = null;
        }
    }

    private void release(Connection released) {
        try {
            queue.connections().release(released);
        } catch (JMSException | RuntimeException e) {
            log.debug("Closing a connection of a producer on queue '{}': {}", queue.getQueueName(), e.getMessage());
        }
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
     * Closes this producer's connection. Closing it a second time does nothing.
     */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        closeConnection();
        queue.producerClosed(this);
    }
}
