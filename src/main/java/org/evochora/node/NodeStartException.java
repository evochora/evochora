package org.evochora.node;

/**
 * Says that the node did not start because a process ended its start for a known cause. The node
 * has stopped the processes it had started and logged the cause as one line before it throws this,
 * so whoever started the node reports nothing more.
 */
public class NodeStartException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the report that the node did not start.
     *
     * @param cause the end of the start a process reported
     */
    NodeStartException(Throwable cause) {
        super("The node did not start: " + cause.getMessage(), cause);
    }
}
