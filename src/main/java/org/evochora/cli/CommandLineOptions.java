package org.evochora.cli;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigUtil;

/**
 * The options of the command line, read from the block {@code commandline}. Every option is
 * required; the shipped values stand in {@code reference.conf}.
 * <p>
 * The keys of the block {@code commands} are the names the commands are called by; the entry under
 * each name is read as an {@link Entry}, and an entry set to {@code null} is not there. The names
 * {@code help-order} gives are checked against the entries: each names an entry, and none is named
 * twice.
 *
 * @param commands the entries of the commands, keyed by the names they are called by, in the order
 *                 {@code --help} lists them: those {@code help-order} names, in its order, then the
 *                 others in alphabetical order; may be empty
 */
record CommandLineOptions(Map<String, Entry> commands) {

    private static final String OWNER = "Command line";

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String COMMANDS = KEYS.add("commands");
    private static final String HELP_ORDER = KEYS.add("help-order");

    /**
     * Reads the options of the command line.
     *
     * @param commandline the block {@code commandline}
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or unknown, an entry under
     *                                  {@code commands} lacks a setting or holds one it does not
     *                                  know or one of the wrong type, or {@code help-order} names a
     *                                  command that has no entry or one twice; the message names the
     *                                  option, or the command and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static CommandLineOptions fromConfig(Config commandline) {
        ConfigReader reader = new ConfigReader(OWNER, commandline, KEYS);
        Map<String, Entry> entries = new LinkedHashMap<>();
        for (ConfigReader.Entry entry : reader.entries(COMMANDS, CommandLineOptions::ownerOf, Entry.ENTRY_KEYS)) {
            entries.put(entry.name(), Entry.read(entry.name(), entry.reader()));
        }
        List<String> order = helpOrder(reader.requiredStringList(HELP_ORDER), entries);
        Map<String, Entry> commands = new LinkedHashMap<>();
        order.forEach(name -> commands.put(name, entries.get(name)));
        return new CommandLineOptions(Collections.unmodifiableMap(commands));
    }

    /**
     * Returns the path of the options of an entry under {@code commands}, from the block
     * {@code commandline}, as the configuration library writes a path.
     *
     * @param name the name of the entry
     * @return the path, the name quoted where it needs to be
     */
    static String optionsPathOf(String name) {
        return ConfigUtil.joinPath(COMMANDS, name, Entry.OPTIONS);
    }

    /** The owner the messages of an entry name: the command by the name of its entry. */
    private static String ownerOf(String name) {
        return "Command '" + name + "'";
    }

    /**
     * Returns the names of the commands in the order {@code --help} lists them: those
     * {@code help-order} names, in its order, then the others in alphabetical order.
     *
     * @throws IllegalArgumentException if {@code help-order} names a command that has no entry, or
     *                                  one twice
     */
    private static List<String> helpOrder(List<String> helpOrder, Map<String, Entry> entries) {
        List<String> order = new ArrayList<>();
        for (String name : helpOrder) {
            if (!entries.containsKey(name)) {
                throw new IllegalArgumentException(OWNER + ": setting '" + HELP_ORDER + "' names '" + name
                    + "', which has no entry under " + COMMANDS + ". Entries: "
                    + String.join(", ", entries.keySet().stream().sorted().toList()));
            }
            if (order.contains(name)) {
                throw new IllegalArgumentException(OWNER + ": setting '" + HELP_ORDER + "' names '" + name + "' twice");
            }
            order.add(name);
        }
        entries.keySet().stream().filter(name -> !order.contains(name)).sorted().forEach(order::add);
        return order;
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
         * @param entry the reader of the entry, which names the command in its messages
         * @return the entry as read
         * @throws IllegalArgumentException if {@code className} or {@code options} is missing or has
         *                                  the wrong type; the message names the command and the
         *                                  setting
         */
        private static Entry read(String name, ConfigReader entry) {
            try {
                return new Entry(entry.requiredString(CLASS_NAME), entry.freeBlock(OPTIONS));
            } catch (ConfigException.WrongType e) {
                throw new IllegalArgumentException(ownerOf(name) + ": " + e.getMessage(), e);
            }
        }
    }
}
