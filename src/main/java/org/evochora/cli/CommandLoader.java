package org.evochora.cli;

import java.lang.reflect.InvocationTargetException;
import java.util.function.BiFunction;

import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.cli.spi.ICommand;
import org.evochora.cli.spi.ICommandContext;

import com.typesafe.config.Config;

import picocli.CommandLine;

/**
 * Builds the commands of the command line from the block {@code commandline} and registers them
 * with PicoCLI, as the service manager builds the services from the block {@code pipeline}.
 * <p>
 * Every entry under {@code commandline.commands} names the class of a command, an
 * {@link ICommand}, and the settings it reads. The loader loads the class, checks that it is an
 * {@link ICommand}, builds it through its public constructor that takes an {@link ICommandContext}, with
 * the context of its entry, and registers it under the name of the entry. The commands are
 * registered in the order of the help, which {@link CommandLineSettings} reads from
 * {@code commandline.help-order} and checks, then {@code help}, which the loader always registers.
 * <p>
 * <strong>Thread Safety:</strong> not thread-safe; it is used once, when the command line starts.
 */
final class CommandLoader {

    /** The name of the command that prints the help of another one. */
    private static final String HELP_COMMAND = "help";

    private final CommandLineSettings settings;
    private final BiFunction<String, Config, ICommandContext> contexts;

    /**
     * Creates the loader and reads the block {@code commandline}.
     *
     * @param commandline the block {@code commandline} of the configuration
     * @param contexts gives the context of an entry, from the name of the entry and its settings
     * @throws IllegalArgumentException if the block cannot be read, an entry cannot be read, or
     *                                  {@code help-order} names a command twice or one that has no
     *                                  entry; the message names the setting
     */
    CommandLoader(Config commandline, BiFunction<String, Config, ICommandContext> contexts) {
        this.settings = CommandLineSettings.fromConfig(commandline);
        this.contexts = contexts;
    }

    /**
     * Builds the commands and registers them with the given command line, in the order of the
     * help, and {@code help} after them.
     *
     * @param commandLine the command line of the root command
     * @throws IllegalArgumentException if the class of an entry is not found, is no {@link ICommand}
     *                                  or is no command of PicoCLI; the message names the entry and the
     *                                  class
     * @throws CommandConfigurationException if a command finds a fault in its settings
     * @throws IllegalStateException if a command fails to be built for a cause it does not know, or
     *                               its class has no public constructor that takes an
     *                               {@link ICommandContext}
     */
    void registerCommands(CommandLine commandLine) {
        settings.commands().forEach((name, entry) -> commandLine.addSubcommand(name, commandLine(name, build(name, entry))));
        commandLine.addSubcommand(HELP_COMMAND, new CommandLine.HelpCommand());
    }

    /**
     * Reads the settings of one entry under {@code commands} of a block {@code commandline}, as the
     * loader reads them when it builds the command of the entry.
     *
     * @param commandline the block {@code commandline} of a configuration
     * @param name the name of the entry
     * @return the settings of the entry
     * @throws IllegalArgumentException if the block cannot be read, has no entry of that name, or
     *                                  the entry cannot be read; the message names the setting
     */
    static Config settingsOf(Config commandline, String name) {
        CommandLineSettings.Entry entry = CommandLineSettings.fromConfig(commandline).commands().get(name);
        if (entry == null) {
            throw new IllegalArgumentException("Command line: setting 'commands." + name + "' is missing");
        }
        return entry.settings();
    }

    /** Builds the command of an entry through its public constructor that takes an {@link ICommandContext}. */
    private ICommand build(String name, CommandLineSettings.Entry entry) {
        Class<? extends ICommand> type = entry.className().load(ICommand.class);
        try {
            return type.getConstructor(ICommandContext.class).newInstance(contexts.apply(name, entry.settings()));
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof CommandConfigurationException fault) {
                throw fault;
            }
            throw new IllegalStateException("Cannot construct the command class " + type.getName(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct the command class " + type.getName(), e);
        }
    }

    /**
     * Wraps a command into the command line of PicoCLI that carries its name, so that its usage
     * names it as it is called.
     */
    private static CommandLine commandLine(String name, ICommand command) {
        CommandLine commandLine;
        try {
            commandLine = new CommandLine(command);
        } catch (CommandLine.InitializationException e) {
            throw new IllegalArgumentException(CommandLineSettings.ownerOf(name) + ": class " + command.getClass().getName()
                + " is no command of PicoCLI: " + e.getMessage(), e);
        }
        commandLine.setCommandName(name);
        return commandLine;
    }
}
