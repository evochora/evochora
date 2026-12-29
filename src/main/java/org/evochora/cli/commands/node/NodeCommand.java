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
 * carries out no work of its own; its subcommands read its settings (see
 * {@link NodeCommandSettings}), and it prints the welcome message before they start a node.
 * <p>
 * Its subcommands are, in the order its help lists them, one per entry of its setting
 * {@code commands}, in the order of {@code help-order}, each built by {@link ConfiguredNodeCommand},
 * then {@code resume} and {@code fork}, which are classes of their own. A subcommand of an entry
 * is carried out by laying the layer of the call, which {@link CallLayer} builds from the overrides
 * of the command and the switches given, over the configuration, reading the settings again from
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
public class NodeCommand extends AbstractCommandGroup<NodeCommandSettings> {

    /**
     * Creates the command and reads its settings.
     *
     * @param context the context of the command, from which its settings are read
     * @throws org.evochora.cli.spi.CommandConfigurationException if the settings cannot be read
     */
    public NodeCommand(ICommandContext context) {
        super(context, NodeCommandSettings::fromConfig);
    }

    /**
     * Adds a subcommand per entry of the setting {@code commands}, in the order of the help, then
     * {@code resume} and {@code fork}.
     *
     * @param spec the command as PicoCLI built it from its annotation
     */
    @Override
    protected void completeSpec(CommandSpec spec) {
        for (NodeCommandSettings.CommandEntry entry : settings().commands()) {
            spec.addSubcommand(entry.name(), new ConfiguredNodeCommand(this, entry, settings().switches()).spec());
        }
        addSubcommand(spec, new CommandLine(new NodeResumeCommand()));
        addSubcommand(spec, new CommandLine(new NodeForkCommand()));
    }

    private static void addSubcommand(CommandSpec spec, CommandLine subcommand) {
        spec.addSubcommand(subcommand.getCommandName(), subcommand);
    }

    /**
     * Carries out a command of an entry: lays the layer of the call over the configuration, reads
     * the settings again from it, starts the node from their block {@code node} and waits for its
     * end.
     *
     * @param entry the entry of the command
     * @param given the switches the call gives, in the order it gives them
     * @return the exit code, 0 once the node has stopped, 1 if it did not start for a known cause
     * @throws org.evochora.cli.spi.CommandConfigurationException if the configuration with the
     *                                                            layer cannot be loaded or the
     *                                                            settings cannot be read from it
     */
    int carryOut(NodeCommandSettings.CommandEntry entry, List<CallLayer.GivenSwitch> given) {
        Config layer = CallLayer.build(settingsPath(), entry, given);
        return NodeLauncher.run(this, settingsWith(layer).node());
    }

    /**
     * Prints the ASCII art banner to the output of the command, when the setting
     * {@code show-welcome-message} is {@code true} and people read the console; otherwise it does
     * nothing.
     */
    void showWelcomeMessage() {
        if (!settings().showWelcomeMessage() || !consoleReadByPeople()) {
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
