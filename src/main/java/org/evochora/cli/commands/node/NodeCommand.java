package org.evochora.cli.commands.node;

import java.util.List;

import org.evochora.cli.commands.AbstractCommandGroup;
import org.evochora.cli.spi.ICommandContext;

import com.typesafe.config.Config;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;

/**
 * The {@code node} command: a group of the subcommands that start the Evochora node server. It
 * carries out no work of its own; its subcommands read its options (see
 * {@link NodeCommandOptions}), and it prints the welcome message before they start a node.
 * <p>
 * Its subcommands are, in the order its help lists them, one per entry of its option
 * {@code commands}, in the order of {@code help-order}, each built by {@link NodeEntryCommand},
 * then {@code resume} and {@code fork}, which are classes of their own. A subcommand of an entry
 * is carried out by laying the layer of the call, which {@link CallLayer} builds from the settings
 * of the command and the switches given, over the configuration, reading the options again from
 * it, and starting the node from their block {@code node}.
 * <p>
 * Invoked without a subcommand it reports the missing subcommand, prints the usage text listing
 * the ones it has, and exits with code 2. That differs from the root command, which prints its
 * usage and exits with 0.
 */
@Command(
    name = "node",
    description = "Runs a simulation, continues one, or shows the recorded runs",
    mixinStandardHelpOptions = true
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
     * Adds a subcommand per entry of the option {@code commands}, in the order of the help, then
     * {@code resume} and {@code fork}.
     *
     * @param spec the command as PicoCLI built it from its annotation
     */
    @Override
    protected void completeSpec(CommandSpec spec) {
        for (NodeCommandOptions.CommandEntry entry : options().commands()) {
            spec.addSubcommand(entry.name(), new NodeEntryCommand(this, entry, options().switches()).spec());
        }
        addSubcommand(spec, new CommandLine(new NodeResumeCommand()));
        addSubcommand(spec, new CommandLine(new NodeForkCommand()));
    }

    private static void addSubcommand(CommandSpec spec, CommandLine subcommand) {
        spec.addSubcommand(subcommand.getCommandName(), subcommand);
    }

    /**
     * Carries out a command of an entry: lays the layer of the call over the configuration, reads
     * the options again from it, starts the node from their block {@code node} and waits for its
     * end.
     *
     * @param entry the entry of the command
     * @param given the switches the call gives, in the order it gives them
     * @return the exit code, 0 once the node has stopped, 1 if it did not start for a known cause
     * @throws org.evochora.cli.spi.CommandConfigurationException if the configuration with the
     *                                                            layer cannot be loaded or the
     *                                                            options cannot be read from it
     */
    int carryOut(NodeCommandOptions.CommandEntry entry, List<CallLayer.GivenSwitch> given) {
        Config layer = CallLayer.build(optionsPath(), entry, given);
        return NodeLauncher.run(this, optionsWith(layer).node());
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
