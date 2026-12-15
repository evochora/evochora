package org.evochora.datapipeline.resources.queues;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.queues.StreamingBatch;
import org.evochora.datapipeline.resources.broker.BrokerSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;

import jakarta.jms.BytesMessage;
import jakarta.jms.JMSException;
import jakarta.jms.MessageConsumer;
import jakarta.jms.Queue;
import jakarta.jms.Session;

/**
 * The consumer one service has on an {@link ArtemisQueueResource}: its own connection with a transacted session on
 * the queue, through which it receives batches, acknowledges them and hands them back.
 * <p>
 * Every service bound to the queue for reading gets a consumer of its own. What a consumer
 * commits or rolls back is therefore its own batch only, whatever the other consumers of the
 * queue hold at that moment.
 * <p>
 * <strong>Registered with the broker only while taking:</strong> the JMS consumer is opened for
 * one batch and closed again. The queue is exclusive: of the consumers registered, the broker
 * serves one until it leaves. Registering for a batch is therefore taking a turn, so that only
 * one consumer takes at a time and a batch holds messages that follow one another in the queue.
 * A consumer that stayed registered while its service processes would keep the others from
 * their turn. With the JMS consumer closed, the messages taken stay in the session until it
 * commits or rolls back, and the batch is processed in parallel with the other consumers.
 * <p>
 * <strong>A thread of its own:</strong> every call to the broker runs on a thread that belongs to
 * this consumer and is never interrupted. Artemis does not survive an interrupt in the middle of
 * a call undamaged: the session is marked so that its next commit fails, and the answer still on
 * its way is taken for the answer to the next call. A service is stopped by interrupting its
 * thread, so that thread only waits for the consumer's thread. When it is interrupted while a
 * receive is under way, it closes the JMS consumer the receive waits in, which is how JMS ends a
 * waiting receive from outside, and has the session rolled back: what the receive had taken is
 * delivered again.
 * <p>
 * <strong>A connection of its own:</strong> the consumer has its {@link BrokerSession}, which is
 * opened when it first takes and closed with it. Stopping and starting a service therefore
 * touches no other consumer of the queue. When the connection loses the broker, the broker puts
 * back into the queue what the consumer held unconfirmed, and the next receive opens a new
 * connection, trying again until the broker answers.
 * <p>
 * <strong>Closing:</strong> closing the consumer closes its connection, which returns every message
 * it has received and not committed. The queue resource and its other consumers stay untouched.
 * <p>
 * <strong>The binding:</strong> the consumer is what the service receives for its binding.
 * {@link AbstractQueueConsumer} counts what it receives for that binding; the errors it records
 * are the binding's errors.
 * <p>
 * <strong>Thread Safety:</strong> a consumer belongs to one service and is used by that service's
 * thread, one call at a time. The service's thread and the consumer's own thread share only the
 * fields marked volatile.
 *
 * @param <T> Protobuf message type held in the queue
 */
final class ArtemisQueueConsumer<T extends Message> extends AbstractQueueConsumer<T> {

    private static final Logger log = LoggerFactory.getLogger(ArtemisQueueConsumer.class);

    private final ArtemisQueueResource<T> queue;
    /** The consumer's connection with its transacted session. */
    private final BrokerSession connection;
    /** The session the last receive took its messages in; they are committed or rolled back there only. */
    private volatile Session takenIn;
    /** The queue as a JMS destination, and the session it was looked up on; used on the consumer's thread. */
    private Queue destination;
    private Session destinationSession;

    /** The consumer's own thread, on which every call to the broker runs. */
    private final ExecutorService broker;

    /** Guards {@link #cancelled} and wakes the wait for further messages when a receive is cancelled. */
    private final Object cancelLock = new Object();
    /** Whether the receive under way has been cancelled by the service's thread. */
    private volatile boolean cancelled;
    /** The JMS consumer the receive under way waits in, or null; closing it ends the wait. */
    private volatile MessageConsumer waitingIn;

    /**
     * Creates a consumer on the given queue. The broker is not asked yet.
     *
     * @param queue   the queue resource the consumer reads from
     * @param context the binding this consumer serves
     */
    ArtemisQueueConsumer(ArtemisQueueResource<T> queue, ResourceContext context) {
        super(queue, context);
        this.queue = queue;
        this.connection = queue.connections().session(queue.disturbance(), true, Session.SESSION_TRANSACTED);
        this.broker = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "artemis-queue-consumer-" + queue.getQueueName());
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * {@inheritDoc}
     * <p>
     * The messages stay unacknowledged in this consumer's session until
     * {@link StreamingBatch#commit()}; a {@link StreamingBatch#close()} without it rolls the
     * session back, and the queue delivers them again.
     *
     * @param maxSize maximum number of messages to receive
     * @param timeout maximum time to wait for this consumer's turn and for at least one message
     * @param unit    time unit for the timeout parameter
     * @return a {@link StreamingBatch} containing 0 to {@code maxSize} messages (never null)
     * @throws InterruptedException if interrupted while the receive is under way; what it had
     *                              taken until then has been handed back
     */
    @Override
    protected StreamingBatch<T> takeBatch(int maxSize, long timeout, TimeUnit unit) throws InterruptedException {
        long deadlineMs = System.currentTimeMillis() + unit.toMillis(timeout);
        cancelled = false;
        Future<List<jakarta.jms.Message>> taking = broker.submit(() -> takeMessages(maxSize, timeout == 0, deadlineMs));
        try {
            return new Batch(resultOf(taking), takenIn);
        } catch (InterruptedException e) {
            cancelTaking();
            awaitEndOf(taking);
            onBroker(() -> {
                handBack(takenIn);
                return null;
            }, "ROLLBACK_FAILED", "Failed to hand back the messages of an interrupted receive");
            throw new InterruptedException("receiveBatch() interrupted");
        }
    }

    /**
     * Ends the receive under way: marks it cancelled, wakes its wait for further messages and
     * closes the JMS consumer it waits in. Called on the service's thread.
     */
    private void cancelTaking() {
        synchronized (cancelLock) {
            cancelled = true;
            cancelLock.notifyAll();
        }
        MessageConsumer blockedIn = waitingIn;
        if (blockedIn != null) {
            // Closing a JMS consumer is the one call JMS allows from another thread; a receive
            // waiting in it returns without a message. Artemis must not see the interrupt.
            boolean interrupted = Thread.interrupted();
            try {
                blockedIn.close();
            } catch (JMSException e) {
                log.debug("Closing the consumer of a cancelled receive on queue '{}': {}",
                    queue.getQueueName(), e.getMessage());
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    // =========================================================================
    // On the consumer's own thread
    // =========================================================================

    /**
     * Takes the messages of one batch, registered with the broker for that long.
     *
     * @param maxSize the size the batch may reach
     * @param withoutWaiting whether to take only what is there already
     * @param deadlineMs the time, in milliseconds since the epoch, until which to wait for this
     *                   consumer's turn and for a first message
     * @return the messages taken, empty if a first message did not come in time
     */
    private List<jakarta.jms.Message> takeMessages(int maxSize, boolean withoutWaiting, long deadlineMs) {
        // A receive that fails for the broker is repeated until the deadline. The caller gets
        // nothing then, as when no message came, and is never handed the failure.
        while (true) {
            List<jakarta.jms.Message> messages = new ArrayList<>();
            try {
                takeOnce(messages, maxSize, withoutWaiting, deadlineMs);
                // A receive also returns nothing when its connection is given up under it, and
                // what was taken on a connection that is gone can no longer be committed
                if (!cancelled && connection.current() != takenIn) {
                    throw new JMSException("The connection to the broker is lost");
                }
                if (!cancelled) {
                    connection.attemptSucceeded();
                }
                return messages;
            } catch (JMSException e) {
                if (cancelled) {
                    return messages;
                }
                connection.attemptFailed(e);
                handBackAfterAFailedReceive();
                long leftMs = deadlineMs - System.currentTimeMillis();
                if (withoutWaiting || leftMs <= 0) {
                    return new ArrayList<>();
                }
                waitForMore(Math.min(queue.retryIntervalMs(), leftMs));
                if (cancelled) {
                    return new ArrayList<>();
                }
            }
        }
    }

    /**
     * Takes the messages of one batch in one attempt.
     *
     * @param messages the batch, to which the messages are added
     * @param maxSize the size the batch may reach
     * @param withoutWaiting whether to take only what is there already
     * @param deadlineMs the time until which to wait for a first message
     * @throws JMSException if the broker cannot be asked; the batch then holds what was taken
     *                      until the failure
     */
    private void takeOnce(List<jakarta.jms.Message> messages, int maxSize, boolean withoutWaiting, long deadlineMs)
            throws JMSException {
        Session session = connection.get();
        takenIn = session;
        if (session != destinationSession) {
            destination = session.createQueue(queue.getQueueName());
            destinationSession = session;
        }
        MessageConsumer consumer = session.createConsumer(destination);
        try {
            // Messages that are there already
            receiveAvailable(consumer, messages, maxSize);
            if (!messages.isEmpty() || withoutWaiting) {
                return;
            }

            // The queue was empty: wait for the first message
            jakarta.jms.Message first = receiveWaiting(consumer, deadlineMs);
            if (first == null) {
                return;
            }
            messages.add(first);

            // Wait for more to join it only if the batch has room and no further message
            // waits in the queue, that is, the producer is slow
            if (messages.size() < maxSize && queue.coalescingDelayMs() > 0 && queue.hasNoWaitingMessage()) {
                waitForMore(queue.coalescingDelayMs());
            }
            if (!cancelled) {
                receiveAvailable(consumer, messages, maxSize);
            }
            return;
        } finally {
            consumer.close();
        }
    }

    /**
     * Rolls the session back after a receive that failed: what it had taken can no longer be
     * acknowledged and is delivered again.
     */
    private void handBackAfterAFailedReceive() {
        try {
            handBack(takenIn);
        } catch (JMSException | RuntimeException e) {
            log.debug("Rollback after a failed receive on queue '{}': {}", queue.getQueueName(), e.getMessage());
        }
    }

    /**
     * Rolls a session back, so that the queue delivers again what was received in it and not
     * committed. A session whose connection is gone has nothing to roll back: the broker has
     * put the messages back already.
     *
     * @param session the session the messages were taken in, or null if none were
     * @throws JMSException if the broker refuses the rollback
     */
    private void handBack(Session session) throws JMSException {
        if (session != null && connection.current() == session) {
            session.rollback();
        }
    }

    /**
     * Waits in the given JMS consumer for one message, until the deadline or until the receive is
     * cancelled.
     *
     * @param consumer the JMS consumer to wait in
     * @param deadlineMs the time until which to wait
     * @return the message, or null if none came in time or the receive was cancelled
     * @throws JMSException if the receive fails
     */
    private jakarta.jms.Message receiveWaiting(MessageConsumer consumer, long deadlineMs) throws JMSException {
        waitingIn = consumer;
        try {
            if (cancelled) {
                return null;
            }
            // JMS takes a timeout of 0 for "wait for ever"
            return keepBody(consumer.receive(Math.max(1, deadlineMs - System.currentTimeMillis())));
        } finally {
            waitingIn = null;
        }
    }

    /**
     * Takes the messages that are available without waiting, up to a batch of {@code max}.
     *
     * @param consumer the JMS consumer of this batch
     * @param messages the batch so far, to which the messages are added
     * @param max the size the batch may reach
     * @throws JMSException if a receive fails
     */
    private void receiveAvailable(MessageConsumer consumer, List<jakarta.jms.Message> messages, int max)
            throws JMSException {
        while (messages.size() < max) {
            jakarta.jms.Message message = keepBody(consumer.receiveNoWait());
            if (message == null) {
                break;
            }
            messages.add(message);
        }
    }

    /**
     * Waits for further messages to arrive, until the delay has passed or the receive is cancelled.
     *
     * @param delayMs how long to wait
     */
    private void waitForMore(long delayMs) {
        long until = System.currentTimeMillis() + delayMs;
        synchronized (cancelLock) {
            long left = until - System.currentTimeMillis();
            while (!cancelled && left > 0) {
                try {
                    cancelLock.wait(left);
                } catch (InterruptedException e) {
                    // Nobody interrupts this thread; should it happen, the wait is over
                    return;
                }
                left = until - System.currentTimeMillis();
            }
        }
    }

    /**
     * Downloads the body of a large message right away. Artemis discards the body of the previous
     * message on every receive; {@code reset()} fills the message's own buffer, after which that
     * discard does nothing and the body stays.
     *
     * @param message the received message, or null
     * @return the same message
     * @throws JMSException if the body cannot be read
     */
    private static jakarta.jms.Message keepBody(jakarta.jms.Message message) throws JMSException {
        if (message instanceof BytesMessage bytesMessage) {
            bytesMessage.reset();
        }
        return message;
    }

    // =========================================================================
    // Handing work to the consumer's own thread
    // =========================================================================

    /**
     * Waits for a task of the consumer's thread and returns its result.
     *
     * @param task the task
     * @param <V> the type of its result
     * @return the result
     * @throws InterruptedException if this thread is interrupted while it waits; the task goes on
     */
    private static <V> V resultOf(Future<V> task) throws InterruptedException {
        try {
            return task.get();
        } catch (ExecutionException e) {
            throw rethrown(e);
        }
    }

    /** Waits for a task of the consumer's thread to end, whatever its outcome, also when interrupted. */
    private static void awaitEndOf(Future<?> task) {
        boolean interrupted = false;
        while (true) {
            try {
                task.get();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            } catch (ExecutionException e) {
                break;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Runs a call to the broker on the consumer's thread and waits for it, also when this thread
     * is interrupted. A call that fails is logged and recorded.
     *
     * @param call the call
     * @param errorCode the code the failure is recorded under
     * @param errorMessage what failed, for the log and the record
     * @return whether the call succeeded
     */
    private boolean onBroker(Callable<Void> call, String errorCode, String errorMessage) {
        Future<Void> task = broker.submit(call);
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    task.get();
                    return true;
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (ExecutionException e) {
                    log.warn("{} on queue '{}': {}", errorMessage, queue.getQueueName(), e.getCause().getMessage());
                    recordError(errorCode, errorMessage, e.getCause().getMessage());
                    return false;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static RuntimeException rethrown(ExecutionException e) {
        if (e.getCause() instanceof RuntimeException unchecked) {
            return unchecked;
        }
        return new RuntimeException(e.getCause());
    }

    // =========================================================================
    // IResource, release
    // =========================================================================

    /**
     * {@inheritDoc}
     * <p>
     * The state is that of the queue: reading waits while the queue is empty.
     */
    @Override
    public UsageState getUsageState(String usageType) {
        return queue.getUsageState(usageType);
    }

    /**
     * Closes this consumer's connection and ends its thread. Messages it has received and not
     * committed go back to the queue and are delivered again. A failure to close the connection
     * is logged and recorded, not thrown.
     */
    @Override
    protected void release() {
        cancelTaking();
        onBroker(() -> {
            connection.close();
            return null;
        }, "CONSUMER_CLOSE_FAILED", "Failed to close the consumer's connection");
        broker.shutdown();
    }

    /**
     * A {@link StreamingBatch} of JMS messages received in this consumer's session.
     * <p>
     * The messages hold their serialized bodies on the heap. A payload is deserialized when
     * {@link Iterator#next()} asks for it, so that at most one deserialized message is on the heap
     * at a time; its serialized form is released then.
     * <p>
     * {@link #commit()} commits the session and so acknowledges the messages of this batch;
     * {@link #close()} without it rolls the session back, and the queue delivers them again. A
     * consumer has one batch at a time: the next receive follows the commit or the close of the
     * previous batch.
     */
    private final class Batch implements StreamingBatch<T> {
        private final List<jakarta.jms.Message> messages;
        private final Session session;
        private boolean committed;

        /**
         * Takes the list over without copying it. The iterator drops each message from it once
         * its payload is handed out, so the caller must not use the list afterwards.
         *
         * @param messages the messages received, in the order of the queue
         * @param session the session they were received in
         */
        Batch(List<jakarta.jms.Message> messages, Session session) {
            this.messages = messages;
            this.session = session;
        }

        @Override
        public int size() {
            return messages.size();
        }

        @Override
        public Iterator<T> iterator() {
            return new Iterator<>() {
                private int index;

                @Override
                public boolean hasNext() {
                    return index < messages.size();
                }

                @Override
                public T next() {
                    if (!hasNext()) {
                        throw new NoSuchElementException();
                    }
                    try {
                        T element = queue.extractPayload(messages.get(index));
                        messages.set(index, null);
                        index++;
                        queue.recordConsumed();
                        return element;
                    } catch (Exception e) {
                        throw new RuntimeException("Failed to deserialize message at index " + index
                            + " from queue '" + queue.getQueueName() + "'", e);
                    }
                }
            };
        }

        @Override
        public void commit() {
            if (!committed && !messages.isEmpty()) {
                if (broker.isShutdown()) {
                    throw new IllegalStateException("The consumer on queue '" + queue.getQueueName()
                        + "' is closed; the queue delivers the batch again");
                }
                Future<Void> committing = broker.submit(() -> {
                    if (connection.current() != session) {
                        throw new jakarta.jms.IllegalStateException(
                            "The consumer's connection lost the broker; the queue delivers the batch again");
                    }
                    session.commit();
                    return null;
                });
                boolean interrupted = false;
                try {
                    while (true) {
                        try {
                            committing.get();
                            committed = true;
                            return;
                        } catch (InterruptedException e) {
                            interrupted = true;
                        } catch (ExecutionException e) {
                            throw new RuntimeException("Failed to commit batch of " + messages.size()
                                + " messages on queue '" + queue.getQueueName() + "'", e.getCause());
                        }
                    }
                } finally {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }

        @Override
        public void close() {
            // Closing the consumer has put back what it held; there is nothing left to roll back then
            if (!committed && !messages.isEmpty() && !broker.isShutdown()) {
                // A failed rollback is not recoverable here; the messages go back when the session is closed
                onBroker(() -> {
                    handBack(session);
                    return null;
                }, "ROLLBACK_FAILED", "Failed to rollback uncommitted batch of " + messages.size() + " messages");
            }
        }
    }
}
