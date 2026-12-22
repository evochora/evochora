package org.evochora.cli.commands.inspect;

import org.evochora.cli.commands.AbstractCommandGroup;
import org.evochora.cli.spi.ICommandContext;

import picocli.CommandLine.Command;

/**
 * The {@code inspect} command: a group of the subcommands for examining stored simulation data.
 * It carries out no work of its own; its subcommands read its settings, the resources of the
 * pipeline and the storage they read when {@code --storage} is not given (see
 * {@link InspectCommandSettings}).
 * <p>
 * Invoked without a subcommand it reports the missing subcommand, prints the usage text listing
 * the ones it has, and exits with code 2. That differs from the root command, which prints its
 * usage and exits with 0.
 */
@Command(
    name = "inspect",
    description = "Inspect simulation data and storage",
    mixinStandardHelpOptions = true,
    subcommands = {
        InspectStorageSubcommand.class
    }
)
public class InspectCommand extends AbstractCommandGroup<InspectCommandSettings> {

    /**
     * Creates the command and reads its settings.
     *
     * @param context the context of the command, from which its settings are read
     * @throws org.evochora.cli.spi.CommandConfigurationException if the settings cannot be read
     */
    public InspectCommand(ICommandContext context) {
        super(context, InspectCommandSettings::fromConfig);
    }
}
