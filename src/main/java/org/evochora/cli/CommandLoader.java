package org.evochora.cli;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;

import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.cli.spi.ICommand;
import org.evochora.cli.spi.ICommandContext;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigUtil;

import picocli.CommandLine;

/**
 * Builds the commands of the command line from the block {@code commandline} and registers them
 * with PicoCLI, as the service manager builds the services from the block {@code pipeline}.
 * <p>
 * Every entry under {@code commandline.commands} names the class of a command, an
 * {@link ICommand}, and the options it reads. The loader loads the class, checks that it is an
 * {@link ICommand} with a public constructor that takes an {@link ICommandContext}, builds it with
 * the context of its entry, and registers it under the name of the entry. The commands are
 * registered in the order of {@code commandline.help-order}, then the entries that list does not
 * name in alphabetical order, then {@code help}, which the loader always registers.
 * <p>
 * <strong>Thread Safety:</strong> not thread-safe; it is used once, when the command line starts.
 */
final class CommandLoader {

    /** The name of the command that prints the help of another one. */
    private static final String HELP_COMMAND = "help";

    private final CommandLineOptions options;
    private final BiFunction<String, Config, ICommandContext> contexts;

    /**
     * Creates the loader and reads the block {@code commandline}.
     *
     * @param commandline the block {@code commandline} of the configuration
     * @param contexts gives the context of an entry, from the name of the entry and its options
     * @throws IllegalArgumentException if the block cannot be read; the message names the setting
     */
    CommandLoader(Config commandline, BiFunction<String, Config, ICommandContext> contexts) {
        this.options = readOptions(commandline);
        this.contexts = contexts;
    }

    /**
     * Builds the commands and registers them with the given command line, in the order of the
     * help, and {@code help} after them.
     *
     * @param commandLine the command line of the root command
     * @throws IllegalArgumentException if {@code help-order} names a command twice or one that has
     *                                  no entry, if an entry cannot be read, or if the class of an
     *                                  entry cannot be loaded, is no {@link ICommand}, has no public
     *                                  constructor that takes an {@link ICommandContext} or is no
     *                                  command of PicoCLI; the message names the entry and the class
     * @throws CommandConfigurationException if a command finds a fault in its options
     * @throws IllegalStateException if a command fails to be built for a cause it does not know
     */
    void registerCommands(CommandLine commandLine) {
        for (String name : helpOrder()) {
            CommandLine command = commandLine(name, build(name, entry(options, name)));
            commandLine.addSubcommand(name, command);
        }
        commandLine.addSubcommand(HELP_COMMAND, new CommandLine.HelpCommand());
    }

    private static CommandLineOptions readOptions(Config commandline) {
        try {
            return CommandLineOptions.fromConfig(commandline);
        } catch (ConfigException e) {
            throw new IllegalArgumentException("Command line: " + e.getMessage(), e);
        }
    }

    /**
     * Returns the names of the commands in the order {@code --help} lists them: those
     * {@code help-order} names, in its order, then the others in alphabetical order.
     */
    private List<String> helpOrder() {
        Set<String> entries = options.commands().root().keySet();
        List<String> order = new ArrayList<>();
        for (String name : options.helpOrder()) {
            if (!entries.contains(name)) {
                throw new IllegalArgumentException("Command line: setting 'help-order' names '" + name
                    + "', which has no entry under commands. Entries: " + String.join(", ", entries.stream().sorted().toList()));
            }
            if (order.contains(name)) {
                throw new IllegalArgumentException("Command line: setting 'help-order' names '" + name + "' twice");
            }
            order.add(name);
        }
        entries.stream().filter(name -> !order.contains(name)).sorted().forEach(order::add);
        return order;
    }

    /**
     * Reads the options of one entry under {@code commands} of a block {@code commandline}, as the
     * loader reads them when it builds the command of the entry.
     *
     * @param commandline the block {@code commandline} of a configuration
     * @param name the name of the entry
     * @return the options of the entry
     * @throws IllegalArgumentException if the block cannot be read, has no entry of that name, or
     *                                  the entry cannot be read; the message names the setting
     */
    static Config optionsOf(Config commandline, String name) {
        CommandLineOptions options = readOptions(commandline);
        if (!options.commands().root().containsKey(name)) {
            throw new IllegalArgumentException("Command line: setting 'commands." + name + "' is missing");
        }
        return entry(options, name).options();
    }

    /** Reads the entry of a command under {@code commands}. */
    private static CommandLineOptions.Entry entry(CommandLineOptions options, String name) {
        try {
            return CommandLineOptions.Entry.fromConfig(name, options.commands().getConfig(ConfigUtil.quoteString(name)));
        } catch (ConfigException e) {
            throw new IllegalArgumentException("Command '" + name + "': " + e.getMessage(), e);
        }
    }

    /** Builds the command of an entry through its public constructor that takes an {@link ICommandContext}. */
    private ICommand build(String name, CommandLineOptions.Entry entry) {
        String described = "Command '" + name + "' (" + entry.className() + ")";
        Class<?> type;
        try {
            type = Class.forName(entry.className());
        } catch (ClassNotFoundException | LinkageError e) {
            throw new IllegalArgumentException(described + " cannot be loaded: the class is not found", e);
        }
        if (!ICommand.class.isAssignableFrom(type)) {
            throw new IllegalArgumentException(described + " is no command: the class does not implement "
                + ICommand.class.getName());
        }
        Constructor<?> constructor;
        try {
            constructor = type.getConstructor(ICommandContext.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalArgumentException(described
                + " cannot be built: the class has no public constructor that takes an " + ICommandContext.class.getName(), e);
        }
        try {
            return (ICommand) constructor.newInstance(contexts.apply(name, entry.options()));
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof CommandConfigurationException fault) {
                throw fault;
            }
            throw new IllegalStateException(described + " failed to be built", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException(described + " cannot be built: " + e.getMessage(), e);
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
            throw new IllegalArgumentException("Command '" + name + "' (" + command.getClass().getName()
                + ") is no command of PicoCLI: " + e.getMessage(), e);
        }
        commandLine.setCommandName(name);
        return commandLine;
    }
}
