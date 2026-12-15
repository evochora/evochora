package org.evochora.datapipeline.resources.broker;

import org.evochora.datapipeline.resources.Disturbance;
import org.evochora.util.CauseChain;

import jakarta.jms.Connection;
import jakarta.jms.JMSException;
import jakarta.jms.Session;

/**
 * The connection one user has to an Artemis broker, with the session it works in: a queue
 * consumer or producer, a topic reader or writer, or the management access of a resource.
 * <p>
 * It holds, in one place, what every such user has to do alike:
 * <ul>
 *   <li>The connection is opened when the session is first asked for, so that a user can be
 *       created while the broker cannot be reached.</li>
 *   <li>A connection that has lost the broker is dead and is replaced by a new one the next
 *       time the session is asked for.</li>
 *   <li>A call that failed is told here ({@link #failed(JMSException)}). Its connection is
 *       not used again, and the answer says whether the call was interrupted.</li>
 *   <li>A user that tries a failed operation again reports its attempts here
 *       ({@link #attemptFailed(JMSException)}, {@link #attemptSucceeded()}) and waits here
 *       between two of them ({@link #awaitRetry()}); closing ends that wait.</li>
 *   <li>Closing is final: afterwards there is no session and no further attempt.</li>
 * </ul>
 * What a user builds on the session, its JMS producer or consumer, stays with the user. It
 * builds them anew when {@link #get()} returns another session than before.
 * <p>
 * <strong>Thread Safety:</strong> safe for use by several threads. The session it hands out is a
 * JMS session and is used by one thread at a time, which is the user's to see to.
 */
public final class BrokerSession implements AutoCloseable {

    /** What a failed call means for the one who made it. */
    public enum Failure {
        /** The broker did not carry the call out: it cannot be reached, or it refused. */
        BROKER_FAILED,
        /** The calling thread was interrupted in the call, as a stop does it. */
        INTERRUPTED
    }

    private final BrokerConnections connections;
    private final Disturbance disturbance;
    private final boolean transacted;
    private final int acknowledgeMode;

    private final Object lock = new Object();
    private Connection connection;
    private Session session;
    private boolean closed;

    /**
     * Creates the holder. The broker is not asked yet.
     *
     * @param connections the connections of the resource, on which this user opens its own
     * @param disturbance where the loss of the broker and the attempts are reported
     * @param transacted whether the session is a transacted one
     * @param acknowledgeMode the acknowledge mode of a session that is not transacted
     */
    BrokerSession(BrokerConnections connections, Disturbance disturbance, boolean transacted, int acknowledgeMode) {
        this.connections = connections;
        this.disturbance = disturbance;
        this.transacted = transacted;
        this.acknowledgeMode = acknowledgeMode;
    }

    /**
     * The session to work in. Opens the connection on first use and after the previous one was
     * lost or dropped; the session returned is then another one than before, and what the user
     * had built on the old one is gone with it.
     *
     * @return the session
     * @throws JMSException if the broker cannot be reached or refuses the connection
     * @throws IllegalStateException if this holder is closed
     */
    public Session get() throws JMSException {
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException("The connection to the broker is closed");
            }
            if (connection != null && connections.isGone(connection)) {
                drop();
            }
            if (connection == null) {
                Connection opened = connections.open(disturbance);
                try {
                    session = opened.createSession(transacted, acknowledgeMode);
                    connection = opened;
                } catch (JMSException | RuntimeException e) {
                    try {
                        connections.release(opened);
                    } catch (JMSException | RuntimeException releaseFailure) {
                        // The caller acts on why the session could not be created
                        e.addSuppressed(releaseFailure);
                    }
                    throw e;
                }
            }
            return session;
        }
    }

    /**
     * The session that is open and usable right now, without opening one. For what makes sense
     * only on the session a piece of work began in, such as rolling a transaction back.
     *
     * @return the session, or null if there is none or its connection has lost the broker
     */
    public Session current() {
        synchronized (lock) {
            return connection != null && !closed && !connections.isGone(connection) ? session : null;
        }
    }

    /**
     * Tells of a call that failed, and says what the failure means.
     * <p>
     * A call that failed may still be answered later, and that answer would be taken for the
     * answer to the next call. The connection is therefore dropped without a word to the
     * broker, whatever the failure was, and the next {@link #get()} opens a new one.
     * <p>
     * Nothing is reported: this is for a user that hands the failure on to its caller. One
     * that tries again uses {@link #attemptFailed(JMSException)}.
     *
     * @param failure the exception the call failed with
     * @return what the failure means
     */
    public Failure failed(JMSException failure) {
        synchronized (lock) {
            if (connection != null) {
                connections.discard(connection);
                forget();
            }
            return CauseChain.isInterruptInduced(failure) ? Failure.INTERRUPTED : Failure.BROKER_FAILED;
        }
    }

    /**
     * Tells of a failed attempt at an operation that is tried again: as
     * {@link #failed(JMSException)}, and every failure but an interruption is reported as a
     * failed attempt of a disturbance.
     *
     * @param failure the exception the attempt failed with
     * @return what the failure means
     */
    public Failure attemptFailed(JMSException failure) {
        Failure meaning = failed(failure);
        if (meaning != Failure.INTERRUPTED) {
            disturbance.attemptFailed(failure.getMessage());
        }
        return meaning;
    }

    /** Tells of an attempt that succeeded, which ends a disturbance that was going on. */
    public void attemptSucceeded() {
        disturbance.attemptSucceeded();
    }

    /**
     * Waits before the next attempt, for the interval at which a failed operation is tried
     * again. Closing this holder ends the wait at once.
     *
     * @throws InterruptedException if the waiting thread is interrupted
     */
    public void awaitRetry() throws InterruptedException {
        awaitRetry(Long.MAX_VALUE);
    }

    /**
     * Waits before the next attempt, for a caller with a deadline of its own: the interval at
     * which a failed operation is tried again, or the given time if that is shorter. Closing
     * this holder ends the wait at once.
     *
     * @param atMostMs the longest time to wait
     * @throws InterruptedException if the waiting thread is interrupted
     */
    public void awaitRetry(long atMostMs) throws InterruptedException {
        long waitMs = Math.min(connections.retryIntervalMs(), atMostMs);
        synchronized (lock) {
            if (!closed && waitMs > 0) {
                lock.wait(waitMs);
            }
        }
    }

    /**
     * Whether this holder has been closed.
     *
     * @return true once {@link #close()} was called
     */
    public boolean isClosed() {
        synchronized (lock) {
            return closed;
        }
    }

    /**
     * Closes the connection for good and ends a wait for the next attempt. A connection that has
     * lost the broker closes at once; one that has the broker is closed at the broker, which
     * puts back what its session held unconfirmed. Closing a second time does nothing.
     *
     * @throws JMSException if the broker could be reached and closing the connection there
     *                      failed; the holder is closed all the same
     */
    @Override
    public void close() throws JMSException {
        Connection open;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            lock.notifyAll();
            open = connection;
            forget();
        }
        // Outside the lock: a waiter that was woken needs the lock to return, and closing at
        // the broker can take as long as the broker takes to answer
        if (open != null) {
            connections.release(open);
        }
    }

    /** Closes a connection that has lost the broker, which asks the broker nothing. */
    private void drop() {
        try {
            connections.release(connection);
        } catch (JMSException | RuntimeException e) {
            // Nothing was open at the broker any more
        }
        forget();
    }

    private void forget() {
        connection = null;
        session = null;
    }
}
