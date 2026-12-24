package org.evochora.cli;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.cli.spi.CommandDefinition;
import org.evochora.cli.spi.ICommand;
import org.evochora.cli.spi.ICommandContext;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;

import com.typesafe.config.Config;

import picocli.CommandLine;

/**
 * Builds the commands of the command line from the block {@code commandline} and registers them
 * with PicoCLI, as the service manager builds the services from the block {@code pipeline}.
 * <p>
 * Every entry under {@code commandline.commands} names the class of a command, an
 * {@link ICommand}, and the settings it reads. The loader builds each command from its
 * {@link CommandDefinition}, with the context of its entry, and registers it under the name of the
 * entry. The commands are registered in the order of the help, which the {@link Settings} read from
 * {@code commandline.help-order} and check, then {@code help}, which the loader always registers.
 * <p>
 * <strong>Thread Safety:</strong> not thread-safe; it is used once, when the command line starts.
 */
final class CommandLoader {

    /**
     * The settings of the command line, read from the block {@code commandline}. Every setting is
     * required; the shipped values stand in {@code reference.conf}.
     * <p>
     * The keys of the block {@code commands} are the names the commands are called by. The names
     * {@code help-order} gives are checked against the entries: each names an entry, and none is named
     * twice.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String COMMANDS = KEYS.add("commands");
        private static final String HELP_ORDER = KEYS.add("help-order");

        /**
         * The definitions of the commands by the names they are called by, in the order {@code --help}
         * lists them: those {@code help-order} names, in its order, then the others in alphabetical
         * order; may be empty.
         */
        final Map<String, CommandDefinition> commands;

        /**
         * Reads the settings of the command line.
         *
         * @param reader the reader of the block {@code commandline}
         * @throws InvalidConfigurationException if a setting is missing, unknown or of the wrong type,
         *                                       an entry under {@code commands} lacks a setting or
         *                                       holds one it does not know or one of the wrong type, or
         *                                       {@code help-order} names a command that has no entry or
         *                                       one twice; the message names the setting, or the
         *                                       command and the setting
         */
        Settings(ConfigReader reader) {
            Map<String, CommandDefinition.Settings> entries = CommandDefinition.Settings.readAll(reader, COMMANDS);
            Map<String, CommandDefinition> ordered = new LinkedHashMap<>();
            helpOrder(reader, entries).forEach(name -> ordered.put(name, new CommandDefinition(name, entries.get(name))));
            commands = Collections.unmodifiableMap(ordered);
        }

        /**
         * Returns the names of the commands in the order {@code --help} lists them.
         *
         * @throws InvalidConfigurationException if {@code help-order} names a command that has no
         *                                       entry, or one twice
         */
        private static List<String> helpOrder(ConfigReader reader, Map<String, CommandDefinition.Settings> entries) {
            List<String> order = new ArrayList<>();
            for (String name : reader.requiredStringList(HELP_ORDER)) {
                if (!entries.containsKey(name)) {
                    throw reader.invalid(HELP_ORDER, "names '" + name + "', which has no entry under " + COMMANDS + ". Entries: "
                        + String.join(", ", entries.keySet()));
                }
                if (order.contains(name)) {
                    throw reader.invalid(HELP_ORDER, "names '" + name + "' twice");
                }
                order.add(name);
            }
            entries.keySet().stream().filter(name -> !order.contains(name)).forEach(order::add);
            return order;
        }
    }

    /** The name of the command that prints the help of another one. */
    private static final String HELP_COMMAND = "help";

    private final Settings settings;
    private final BiFunction<String, Config, ICommandContext> contexts;

    /**
     * Creates the loader and reads the block {@code commandline}.
     *
     * @param commandline the block {@code commandline} of the configuration
     * @param contexts gives the context of an entry, from the name of the entry and its settings
     * @throws CommandConfigurationException if the block cannot be read, an entry cannot be read, or
     *                                       {@code help-order} names a command twice or one that has no
     *                                       entry; the message names the setting
     */
    CommandLoader(Config commandline, BiFunction<String, Config, ICommandContext> contexts) {
        this.settings = readSettings(commandline);
        this.contexts = contexts;
    }

    /**
     * Builds the commands and registers them with the given command line, in the order of the
     * help, and {@code help} after them.
     *
     * @param commandLine the command line of the root command
     * @throws CommandConfigurationException if the class of an entry is not found, is no {@link ICommand}
     *                                       or is no command of PicoCLI, and then the message names the
     *                                       entry and the class; or if a command finds a fault in its
     *                                       settings
     * @throws RuntimeException if a command fails to be built for a cause it does not know, or its class
     *                          has no public constructor that takes an {@link ICommandContext}
     */
    void registerCommands(CommandLine commandLine) {
        for (CommandDefinition definition : settings.commands.values()) {
            ICommand command = definition.build(contexts.apply(definition.name(), definition.settings()));
            commandLine.addSubcommand(definition.name(), commandLine(definition.name(), command));
        }
        commandLine.addSubcommand(HELP_COMMAND, new CommandLine.HelpCommand());
    }

    /**
     * Reads the settings of one entry under {@code commands} of a block {@code commandline}, as the
     * loader reads them when it builds the command of the entry.
     *
     * @param commandline the block {@code commandline} of a configuration
     * @param name the name of the entry
     * @return the settings of the entry
     * @throws CommandConfigurationException if the block cannot be read, has no entry of that name, or
     *                                       the entry cannot be read; the message names the setting
     */
    static Config settingsOf(Config commandline, String name) {
        CommandDefinition definition = readSettings(commandline).commands.get(name);
        if (definition == null) {
            throw new CommandConfigurationException("Command line: setting 'commands." + name + "' is missing");
        }
        return definition.settings();
    }

    /**
     * Returns the path of the settings of an entry under {@code commands}, from the block
     * {@code commandline}, as the configuration library writes a path.
     *
     * @param name the name of the entry
     * @return the path, the name quoted where it needs to be
     */
    static String settingsPathOf(String name) {
        return CommandDefinition.Settings.settingsPathOf(Settings.COMMANDS, name);
    }

    /** Reads the settings of the command line; a fault of the block is a known cause. */
    private static Settings readSettings(Config commandline) {
        try {
            return new Settings(ConfigReader.named("Command line", commandline, Settings.KEYS));
        } catch (InvalidConfigurationException e) {
            throw new CommandConfigurationException(e.getMessage(), e);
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
            throw new CommandConfigurationException(CommandDefinition.Settings.ownerOf(name) + ": class " + command.getClass().getName()
                + " is no command of PicoCLI: " + e.getMessage(), e);
        }
        commandLine.setCommandName(name);
        return commandLine;
    }
}
