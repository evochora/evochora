package org.evochora.cli.commands.node;

import org.evochora.cli.commands.AbstractSubcommand;

import picocli.CommandLine.Command;


/**
 * The {@code node run} subcommand: starts an Evochora node from the option {@code node} of its
 * command and runs it in the foreground. The command has no switches of its own; everything the
 * node needs comes from the configuration file selected by the root command.
 * <p>
 * Starting the node registers a JVM shutdown hook that stops the node's processes, after which the
 * command blocks its own thread for the lifetime of the node. It returns exit code 0 when that
 * thread is interrupted.
 */
@Command(
    name = "run",
    description = "Starts a new simulation and serves visualizer and analyzer",
    mixinStandardHelpOptions = true
)
public class NodeRunCommand extends AbstractSubcommand<NodeCommand, NodeCommandOptions> {

    @Override
    public Integer call() {
        NodeLauncher.start(command(), options().node());
        return NodeLauncher.awaitShutdown();
    }
}
