package org.evochora.node;

/**
 * Says that the node did not start for a known cause: a fault of its block, or a process that ended
 * its start for a known cause. The node has stopped the processes it had started and logged the
 * cause as one line before it throws this, so whoever started the node reports nothing more.
 */
public class NodeStartException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the report that the node did not start.
     *
     * @param reason what kept the node from starting, as the node logged it
     * @param cause the exception that reported it
     */
    NodeStartException(String reason, Throwable cause) {
        super("The node did not start: " + reason, cause);
    }
}
