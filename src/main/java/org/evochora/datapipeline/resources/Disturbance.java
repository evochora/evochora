package org.evochora.datapipeline.resources;

import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;

/**
 * What a resource knows about a disturbance of what lies behind it, such as a broker it cannot
 * reach: whether one is going on, and the two lines in the log that tell of it.
 * <p>
 * A resource sits a disturbance out: an operation that fails for it is tried again and not
 * handed to the service as a failure. Nothing of that is hidden, and nothing is said twice:
 * <ul>
 *   <li>The first attempt that fails announces the disturbance, as a warning with a recorded
 *       error. So does a connection that reports its loss, whichever comes first.</li>
 *   <li>While the disturbance lasts, further failed attempts are logged at DEBUG: the cause
 *       stands in the log once.</li>
 *   <li>The first attempt that succeeds ends it, with one line at INFO. Only a success ends it:
 *       a connection that is back proves nothing yet, and an attempt that still fails after it
 *       belongs to the same disturbance.</li>
 * </ul>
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
     * Tells that what lies behind the resource has gone away, as a connection reports it.
     *
     * @param cause what is known about it
     */
    public synchronized void began(String cause) {
        if (!ongoing) {
            announce(cause);
        }
    }

    /**
     * Tells of an attempt that failed for a reason that lies behind the resource.
     *
     * @param cause what the failure said
     */
    public synchronized void attemptFailed(String cause) {
        if (ongoing) {
            log.debug("{} is still disturbed: {}", subject, cause);
        } else {
            announce(cause);
        }
    }

    /** Tells of an attempt that succeeded, which ends a disturbance that was going on. */
    public synchronized void attemptSucceeded() {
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
