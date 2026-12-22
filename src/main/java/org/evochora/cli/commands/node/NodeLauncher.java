package org.evochora.cli.commands.node;

import org.evochora.node.Node;
import org.evochora.node.NodeStartException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

/**
 * The sequence every {@code node} subcommand runs: the welcome message, a node built from the
 * block {@code node} the subcommand hands over, its start, and the wait for its end.
 * <p>
 * The subcommands differ only in the block they hand over and in what they report once the
 * node is up, so the start itself lives here rather than in each of them.
 */
final class NodeLauncher {

    private static final Logger LOGGER = LoggerFactory.getLogger(NodeLauncher.class);

    private NodeLauncher() {
    }

    /**
     * Prints the welcome message, starts a node on the given block and blocks the calling thread
     * for the lifetime of the node, which the shutdown hook the node registers ends.
     * <p>
     * A node that does not start for a known cause has stopped what it started and logged the cause
     * as one line; nothing more is written, and the exit code is 1. Any other failure of the start
     * is passed on.
     *
     * @param command   the command {@code node}, which prints the welcome message where its settings
     *                  and the console ask for it
     * @param nodeBlock the block {@code node} the node is built from
     * @return the exit code of the subcommand: 0 once the wait is interrupted, 1 if the node did not
     *         start for a known cause
     */
    static int run(final NodeCommand command, final Config nodeBlock) {
        command.showWelcomeMessage();
        try {
            new Node(nodeBlock).start();
        } catch (final NodeStartException e) {
            return 1;
        }
        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.debug("Node stopped gracefully.");
        }
        return 0;
    }
}
