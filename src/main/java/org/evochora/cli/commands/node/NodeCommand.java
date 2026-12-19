package org.evochora.cli.commands.node;

import org.evochora.cli.commands.AbstractCommandGroup;
import org.evochora.cli.spi.ICommandContext;

import picocli.CommandLine.Command;

/**
 * The {@code node} command: a group of the subcommands that start the Evochora node server. It
 * carries out no work of its own; its subcommands read its options (see
 * {@link NodeCommandOptions}), and it prints the welcome message before they start a node.
 * <p>
 * Invoked without a subcommand it reports the missing subcommand, prints the usage text listing
 * the ones it has, and exits with code 2. That differs from the root command, which prints its
 * usage and exits with 0.
 */
@Command(
    name = "node",
    description = "Runs a simulation, continues one, or shows the recorded runs",
    mixinStandardHelpOptions = true,
    subcommands = {
        NodeRunCommand.class,
        NodeResumeCommand.class,
        NodeForkCommand.class,
        NodeShowCommand.class
    }
)
public class NodeCommand extends AbstractCommandGroup<NodeCommandOptions> {

    /**
     * Creates the command and reads its options.
     *
     * @param context the context of the command, from which its options are read
     * @throws org.evochora.cli.spi.CommandConfigurationException if the options cannot be read
     */
    public NodeCommand(ICommandContext context) {
        super(context, NodeCommandOptions::fromConfig);
    }

    /**
     * Prints the ASCII art banner to the output of the command, when the option
     * {@code show-welcome-message} is {@code true} and people read the console; otherwise it does
     * nothing.
     */
    void showWelcomeMessage() {
        if (!options().showWelcomeMessage() || !consoleReadByPeople()) {
            return;
        }
        out().println("\nWelcome to...\n" +
            "  ■■■■■  ■   ■   ■■■    ■■■   ■   ■   ■■■   ■■■■     ■   \n" +
            "  ■      ■   ■  ■   ■  ■   ■  ■   ■  ■   ■  ■   ■   ■ ■  \n" +
            "  ■      ■   ■  ■   ■  ■      ■   ■  ■   ■  ■   ■  ■   ■ \n" +
            "  ■■■■    ■ ■   ■   ■  ■      ■■■■■  ■   ■  ■■■■   ■   ■ \n" +
            "  ■       ■ ■   ■   ■  ■      ■   ■  ■   ■  ■ ■    ■■■■■ \n" +
            "  ■       ■ ■   ■   ■  ■   ■  ■   ■  ■   ■  ■  ■   ■   ■ \n" +
            "  ■■■■■    ■     ■■■    ■■■   ■   ■   ■■■   ■   ■  ■   ■ \n" +
            "    Simulation Platform for Digital Evolution Research\n");
    }
}
