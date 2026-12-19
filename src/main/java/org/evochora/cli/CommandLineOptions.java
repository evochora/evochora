package org.evochora.cli;

import java.util.List;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The options of the command line, read from the block {@code commandline}. Every option is
 * required; the shipped values stand in {@code reference.conf}.
 * <p>
 * The keys of the block {@code commands} are the names the commands are called by. The block is
 * taken as it stands; {@link CommandLoader} reads the entry under each name through
 * {@link Entry}.
 *
 * @param commands the entries of the commands, keyed by the names they are called by; may be empty
 * @param helpOrder the names of the commands in the order {@code --help} lists them first; may be
 *                  empty
 */
record CommandLineOptions(Config commands, List<String> helpOrder) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String COMMANDS = KEYS.add("commands");
    private static final String HELP_ORDER = KEYS.add("help-order");

    /**
     * Reads the options of the command line.
     *
     * @param commandline the block {@code commandline}
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or unknown; the message names the
     *                                  option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static CommandLineOptions fromConfig(Config commandline) {
        ConfigReader reader = new ConfigReader("Command line", commandline, KEYS);
        return new CommandLineOptions(reader.freeBlock(COMMANDS), reader.requiredStringList(HELP_ORDER));
    }

    /**
     * One entry under {@code commands}: the class that carries the command out and the options it
     * reads. The options are taken as they stand; the command checks them.
     *
     * @param className the fully qualified name of the class of the command
     * @param options the options of the command
     */
    record Entry(String className, Config options) {

        private static final ConfigReader.Keys ENTRY_KEYS = new ConfigReader.Keys();
        private static final String CLASS_NAME = ENTRY_KEYS.add("className");
        private static final String OPTIONS = ENTRY_KEYS.add("options");

        /**
         * Reads one entry under {@code commands}.
         *
         * @param name the name of the entry, which the messages name
         * @param entry the block of the entry
         * @return the entry as read
         * @throws IllegalArgumentException if {@code className} or {@code options} is missing, or
         *                                  the entry holds another key; the message names the
         *                                  command and the setting
         * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
         */
        static Entry fromConfig(String name, Config entry) {
            ConfigReader reader = new ConfigReader("Command '" + name + "'", entry, ENTRY_KEYS);
            return new Entry(reader.requiredString(CLASS_NAME), reader.freeBlock(OPTIONS));
        }
    }
}
