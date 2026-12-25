package org.evochora.node.spi;

/**
 * Ends the start of the node for a known cause: a process that cannot be built or started because
 * of something its message names completely, such as a setting that cannot be read or a part that
 * cannot be built.
 * <p>
 * A process throws it from its constructor or from {@link IProcess#start()}. The node then stops
 * the processes it has started, reports the message as one line without a stack trace, and does
 * not start. It puts the kind and the name of the process before the message, so the process does
 * not name itself. Only where the cause lies in an entry the process itself builds, such as a
 * resource of the pipeline, and the message already names that entry, the exception is created by
 * {@link #ofNamedEntry(String, Throwable)}, and its message is reported as it stands.
 * <p>
 * A process whose settings {@link org.evochora.util.ConfigReader} rejects need not throw it itself:
 * {@link ProcessDefinition} creates it from the {@link org.evochora.util.InvalidConfigurationException}
 * of the constructor. The controllers of the HTTP server throw it in the same way, with a message that
 * does not name the controller; see {@link IController}. Any other exception of a process is a cause the node does not know and is
 * reported with its stack trace.
 */
public class ProcessStartException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** Whether the message already names the entry the cause lies in. */
    private final boolean namesEntry;

    /**
     * Creates the end of the node's start for a known cause in the process itself.
     *
     * @param message what is wrong, as one line that does not name the process
     * @param cause the exception that reported the cause, or {@code null} if no exception did
     */
    public ProcessStartException(String message, Throwable cause) {
        this(message, cause, false);
    }

    private ProcessStartException(String message, Throwable cause, boolean namesEntry) {
        super(message, cause);
        this.namesEntry = namesEntry;
    }

    /**
     * Creates the end of the node's start for a known cause in an entry the message already names.
     *
     * @param message what is wrong, as one line that begins with the entry it belongs to
     * @param cause the exception that reported the cause
     * @return the exception to throw
     */
    public static ProcessStartException ofNamedEntry(String message, Throwable cause) {
        return new ProcessStartException(message, cause, true);
    }

    /**
     * Tells whether the message already names the entry the cause lies in.
     *
     * @return {@code true} if the message is complete, {@code false} if the process that threw this
     *         is still to be named before it
     */
    public boolean namesEntry() {
        return namesEntry;
    }
}
