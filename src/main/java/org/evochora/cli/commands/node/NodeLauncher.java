package org.evochora.cli.commands.node;

import org.evochora.node.Node;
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
     * Prints the welcome message and starts a node on the given block. Starting the node
     * registers a JVM shutdown hook that stops its processes again.
     *
     * @param command   the command {@code node}, which prints the welcome message where its options
     *                  and the console ask for it
     * @param nodeBlock the block {@code node} the node is built from
     */
    static void start(final NodeCommand command, final Config nodeBlock) {
        command.showWelcomeMessage();
        new Node(nodeBlock).start();
    }

    /**
     * Blocks the calling thread for the lifetime of the node, which the shutdown hook ends.
     *
     * @return the exit code of the subcommand, which is 0 once the wait is interrupted
     */
    static int awaitShutdown() {
        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.debug("Node stopped gracefully.");
        }
        return 0;
    }
}
