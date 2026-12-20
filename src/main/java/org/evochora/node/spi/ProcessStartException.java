package org.evochora.node.spi;

/**
 * Ends the start of the node for a known cause: a process that cannot be built or started because
 * of something its message names completely, such as a setting that cannot be read or a part that
 * cannot be built.
 * <p>
 * A process throws it from its constructor or from {@link IProcess#start()}. The node then stops
 * the processes it has started, reports the message as one line without a stack trace, and does
 * not start. Any other exception of a process is a cause the node does not know and is reported
 * with its stack trace.
 */
public class ProcessStartException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the end of the node's start for a known cause.
     *
     * @param message what cannot be built or started, complete, as one line
     * @param cause the exception that reported the cause
     */
    public ProcessStartException(String message, Throwable cause) {
        super(message, cause);
    }
}
