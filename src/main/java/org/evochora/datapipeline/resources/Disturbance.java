package org.evochora.datapipeline.resources;

import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;

/**
 * What a resource knows about a disturbance of what lies behind it, such as a broker it cannot
 * reach: whether one is going on, and the two lines in the log that tell of it.
 * <p>
 * A resource sits a disturbance out: an operation that fails for it is tried again and not
 * handed to the service as a failure. The disturbance is announced once, as a warning with a
 * recorded error, and its end once, at INFO. Between the two the resource logs its failed
 * attempts at DEBUG only, so that one cause stands in the log once.
 * <p>
 * A resource that is told when what lies behind it goes away and comes back, as by a connection,
 * passes that on with {@link #began(String)} and {@link #ended()}. Beside that it reports every
 * attempt of an operation: an attempt that fails after a failed one announces a disturbance
 * nobody told of, and the first that succeeds ends it. A single failed attempt that the next one
 * makes good is what retrying is for and is not announced.
 * <p>
 * <strong>Thread Safety:</strong> safe for use by the threads of all services bound to the
 * resource.
 */
public final class Disturbance {

    /** Records an error of the resource, as {@code AbstractResource.recordError} does. */
    @FunctionalInterface
    public interface ErrorRecorder {
        /**
         * Records an error.
         *
         * @param code the error's code
         * @param message what happened
         * @param details the particulars
         */
        void record(String code, String message, String details);
    }

    private final Logger log;
    private final String subject;
    private final ErrorRecorder errors;

    private int failedInARow;
    private long ongoingSinceNanos;
    private volatile boolean ongoing;

    /**
     * Creates the record of one resource's disturbances.
     *
     * @param log the resource's logger, under which the two lines are written
     * @param subject who is disturbed, as the lines name it, such as
     *                {@code Queue resource 'tick-queue' (broker tcp://host:61617)}
     * @param errors where the resource records its errors
     */
    public Disturbance(Logger log, String subject, ErrorRecorder errors) {
        this.log = log;
        this.subject = subject;
        this.errors = errors;
    }

    /**
     * Tells that what lies behind the resource has gone away.
     *
     * @param cause what is known about it
     */
    public synchronized void began(String cause) {
        if (!ongoing) {
            announce(cause);
        }
    }

    /** Tells that what lies behind the resource is back. */
    public synchronized void ended() {
        attemptSucceeded();
    }

    /**
     * Tells of an attempt that failed for a reason that lies behind the resource.
     *
     * @param cause what the failure said
     */
    public synchronized void attemptFailed(String cause) {
        failedInARow++;
        if (ongoing) {
            log.debug("{} is still disturbed: {}", subject, cause);
        } else if (failedInARow > 1) {
            announce(cause);
        } else {
            log.debug("{}: an attempt failed and is repeated: {}", subject, cause);
        }
    }

    /** Tells of an attempt that succeeded, which ends a disturbance that was going on. */
    public synchronized void attemptSucceeded() {
        failedInARow = 0;
        if (ongoing) {
            ongoing = false;
            log.info("{} works again after {} s", subject,
                TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - ongoingSinceNanos));
        }
    }

    private void announce(String cause) {
        ongoing = true;
        ongoingSinceNanos = System.nanoTime();
        log.warn("{} is disturbed and keeps trying: {}", subject, cause);
        errors.record("DISTURBED", subject + " is disturbed", cause);
    }

    /**
     * Whether a disturbance is going on.
     *
     * @return true from its announcement until its end
     */
    public boolean isOngoing() {
        return ongoing;
    }
}
