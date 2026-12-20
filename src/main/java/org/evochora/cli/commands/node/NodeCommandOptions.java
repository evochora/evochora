package org.evochora.cli.commands.node;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigUtil;
import com.typesafe.config.ConfigValue;

/**
 * The options of the {@link NodeCommand}, read from the options of its entry under
 * {@code commandline.commands}. Every option is required; the shipped values stand in
 * {@code reference.conf}.
 * <p>
 * The keys of {@code resources} are the names of the resources of the pipeline, and those of
 * {@code profiles} the names of the recording profiles. The block {@code node} is the block the node is
 * built from. All three blocks are taken as a whole; what can be checked of them when the command
 * line starts is checked: the option {@code storage} names an entry of {@code resources}, and
 * {@code node} holds the {@code processes} the node starts.
 * <p>
 * The keys of {@code switches} and {@code commands} are the names the switches and the commands
 * are called by, and each entry under them is read as a {@link SwitchEntry} or a
 * {@link CommandEntry}; an entry set to {@code null} is not there. Everything that can be checked
 * of them is checked here, so that a fault is found when the command line starts: the rules of each
 * entry, that a command names only switches that have an entry, and that {@code help-order} names
 * only commands that have an entry, each once.
 *
 * @param resources the definitions of the resources of the pipeline, keyed by their names; may be
 *                  empty
 * @param storage the name of the storage in which {@code node resume} and {@code node fork} look
 *                for a run when {@code --storage} is not given; an entry of {@code resources}
 * @param profiles the recording profiles {@code node fork} may name with {@code --profile}, keyed by
 *                 their names; may be empty
 * @param node the block {@code node} the node is built from
 * @param showWelcomeMessage whether the command prints the welcome message before it starts a node,
 *                           where people read the console
 * @param switches the switches the commands may take, keyed by their names; may be empty
 * @param commands the commands of the node, in the order {@code node --help} lists them: those
 *                 {@code help-order} names, in its order, then the others in alphabetical order;
 *                 may be empty
 */
record NodeCommandOptions(Config resources, String storage, Config profiles, Config node, boolean showWelcomeMessage,
                          Map<String, SwitchEntry> switches, List<CommandEntry> commands) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String RESOURCES = KEYS.add("resources");
    private static final String STORAGE = KEYS.add("storage");
    private static final String PROFILES = KEYS.add("profiles");
    private static final String NODE = KEYS.add("node");
    private static final String SHOW_WELCOME_MESSAGE = KEYS.add("show-welcome-message");
    private static final String SWITCHES = KEYS.add("switches");
    private static final String COMMANDS = KEYS.add("commands");
    private static final String HELP_ORDER = KEYS.add("help-order");

    /** The setting of the block {@code node} that holds the processes the node starts. */
    private static final String NODE_PROCESSES = NODE + ".processes";

    /** The names of the commands the node command has as classes of its own, and the one PicoCLI adds. */
    private static final Set<String> RESERVED_COMMAND_NAMES = Set.of("resume", "fork", "help");

    /** The names of the options every command of the node has, for its help and its version. */
    private static final Set<String> RESERVED_SWITCH_NAMES = Set.of("help", "version");

    /** What the name of a switch consists of: lower-case letters, digits and hyphens. */
    private static final Pattern SWITCH_NAME = Pattern.compile("[a-z0-9-]+");

    /**
     * Reads the options of the node command.
     *
     * @param owner the owner the messages name, the command by its entry
     * @param options the options of the command's entry
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or unknown, the option
     *                                  {@code storage} names no entry of {@code resources},
     *                                  {@code node} holds no {@code processes}, an entry under
     *                                  {@code switches} or {@code commands} is no block or breaks a
     *                                  rule of its own, or {@code help-order} names a command that
     *                                  has no entry or one twice; the message names the owner, the
     *                                  entry where there is one, and the option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static NodeCommandOptions fromConfig(String owner, Config options) {
        ConfigReader reader = new ConfigReader(owner, options, KEYS);
        Config resources = reader.freeBlock(RESOURCES);
        String storage = reader.requiredString(STORAGE);
        requireResource(owner, reader, storage);
        Config profiles = reader.freeBlock(PROFILES);
        Config node = reader.freeBlock(NODE);
        reader.freeBlock(NODE_PROCESSES);
        boolean showWelcomeMessage = reader.requiredBoolean(SHOW_WELCOME_MESSAGE);

        Map<String, SwitchEntry> switches = new LinkedHashMap<>();
        for (ConfigReader.Entry entry : reader.entries(SWITCHES, name -> SwitchEntry.ownerOf(owner, name), SwitchEntry.KEYS)) {
            switches.put(entry.name(), SwitchEntry.read(SwitchEntry.ownerOf(owner, entry.name()), entry.name(), entry.reader()));
        }
        Map<String, CommandEntry> commands = new LinkedHashMap<>();
        for (ConfigReader.Entry entry : reader.entries(COMMANDS, name -> CommandEntry.ownerOf(owner, name), CommandEntry.KEYS)) {
            commands.put(entry.name(),
                CommandEntry.read(CommandEntry.ownerOf(owner, entry.name()), entry.name(), entry.reader(), switches.keySet()));
        }
        List<CommandEntry> ordered = new ArrayList<>();
        for (String name : helpOrder(owner, reader.requiredStringList(HELP_ORDER), commands.keySet())) {
            ordered.add(commands.get(name));
        }
        return new NodeCommandOptions(resources, storage, profiles, node, showWelcomeMessage,
            Collections.unmodifiableMap(switches), List.copyOf(ordered));
    }

    /** Checks that the option {@code storage} names an entry of the option {@code resources}. */
    private static void requireResource(String owner, ConfigReader reader, String storage) {
        try {
            reader.freeBlock(RESOURCES + "." + ConfigUtil.quoteString(storage));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(owner + ": setting '" + STORAGE + "' names '" + storage
                + "', which is no entry of '" + RESOURCES + "'", e);
        }
    }

    /**
     * Returns the names of the commands in the order {@code node --help} lists them: those
     * {@code help-order} names, in its order, then the others in alphabetical order.
     *
     * @throws IllegalArgumentException if {@code help-order} names a command that has no entry, or
     *                                  one twice
     */
    private static List<String> helpOrder(String owner, List<String> helpOrder, Set<String> entries) {
        List<String> order = new ArrayList<>();
        for (String name : helpOrder) {
            if (!entries.contains(name)) {
                throw new IllegalArgumentException(owner + ": setting '" + HELP_ORDER + "' names '" + name
                    + "', which has no entry under " + COMMANDS + ". Entries: "
                    + String.join(", ", new TreeSet<>(entries)));
            }
            if (order.contains(name)) {
                throw new IllegalArgumentException(owner + ": setting '" + HELP_ORDER + "' names '" + name + "' twice");
            }
            order.add(name);
        }
        entries.stream().filter(name -> !order.contains(name)).sorted().forEach(order::add);
        return order;
    }

    /**
     * One entry under {@code switches}: a switch a command of the node may take, given as
     * {@code --<name>}. It sets one setting of the configuration, as {@code --set} with that
     * setting would. The value comes from the call, or with {@code choices} it is the entry the call
     * names, or with {@code value} it is that value and the switch is given without one.
     *
     * @param name the name of the switch: lower-case letters, digits and hyphens, neither
     *             {@code help} nor {@code version}
     * @param description the text of the switch in the help
     * @param sets the path of the one setting the switch sets
     * @param choices the names of the entries the call may choose from, in alphabetical order; empty
     *                where the switch has no {@code choices}, and otherwise holding at least one name
     * @param value the value the switch sets, where it has one; never present together with
     *              {@code choices}
     */
    record SwitchEntry(String name, String description, String sets, Optional<List<String>> choices,
                       Optional<ConfigValue> value) {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String DESCRIPTION = KEYS.add("description");
        private static final String SETS = KEYS.add("sets");
        private static final String CHOICES = KEYS.add("choices");
        private static final String VALUE = KEYS.add("value");

        /** The owner the messages of a switch name. */
        private static String ownerOf(String owner, String name) {
            return owner + ", switch '" + name + "'";
        }

        /**
         * Reads one entry under {@code switches} and checks its rules.
         *
         * @throws IllegalArgumentException if a setting is missing or unknown, or a rule of a switch
         *                                  is broken; the message names the switch and the setting
         */
        private static SwitchEntry read(String owner, String name, ConfigReader entry) {
            if (!SWITCH_NAME.matcher(name).matches() || RESERVED_SWITCH_NAMES.contains(name)) {
                throw new IllegalArgumentException(owner + ": the name of a switch consists of lower-case letters,"
                    + " digits and hyphens and is none of " + String.join(", ", new TreeSet<>(RESERVED_SWITCH_NAMES)));
            }
            String description = entry.requiredString(DESCRIPTION);
            String sets = entry.requiredString(SETS);
            try {
                ConfigUtil.splitPath(sets);
            } catch (ConfigException e) {
                throw new IllegalArgumentException(owner + ": setting '" + SETS + "' is no path of a setting: "
                    + e.getMessage(), e);
            }
            Optional<List<String>> choices = entry.optionalEntryNames(CHOICES);
            Optional<ConfigValue> value = entry.optionalValue(VALUE);
            if (choices.isPresent() && value.isPresent()) {
                throw new IllegalArgumentException(owner + ": settings '" + CHOICES + "' and '" + VALUE
                    + "' exclude each other: the value a switch sets comes either from the entry the call chooses"
                    + " or is fixed");
            }
            if (choices.isPresent() && choices.get().isEmpty()) {
                throw new IllegalArgumentException(owner + ": setting '" + CHOICES + "' holds no entry");
            }
            return new SwitchEntry(name, description, sets, choices, value);
        }

        /**
         * Returns the path of an entry of {@code choices}, from the options of the command.
         *
         * @param choice the name of the entry
         * @return the path, its keys quoted where they need to be
         */
        String choicePath(String choice) {
            return ConfigUtil.joinPath(SWITCHES, name, CHOICES, choice);
        }

        /**
         * Returns the path of {@code value}, from the options of the command.
         *
         * @return the path, its keys quoted where they need to be
         */
        String valuePath() {
            return ConfigUtil.joinPath(SWITCHES, name, VALUE);
        }
    }

    /**
     * One entry under {@code commands}: a command of the node, called as {@code node <name>}. It
     * takes the switches it lists, and lays its settings over the configuration of the call.
     *
     * @param name the name of the command; none of {@code resume}, {@code fork} and {@code help}
     * @param description the text of the command in the help
     * @param switches the names of the switches the command takes, in the order its help lists
     *                 them; each an entry of {@code switches}, none twice; may be empty
     * @param settings the settings the command lays over the configuration, written as in a
     *                 configuration file; empty where the command sets nothing
     */
    record CommandEntry(String name, String description, List<String> switches, Optional<Config> settings) {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String DESCRIPTION = KEYS.add("description");
        private static final String SWITCHES_OF_COMMAND = KEYS.add(SWITCHES);
        private static final String SETTINGS = KEYS.add("settings");

        /** The owner the messages of a command name. */
        private static String ownerOf(String owner, String name) {
            return owner + ", command '" + name + "'";
        }

        /**
         * Reads one entry under {@code commands} and checks its rules.
         *
         * @throws IllegalArgumentException if a setting is missing or unknown, or a rule of a
         *                                  command is broken; the message names the command and the
         *                                  setting
         */
        private static CommandEntry read(String owner, String name, ConfigReader entry, Set<String> switchNames) {
            if (RESERVED_COMMAND_NAMES.contains(name)) {
                throw new IllegalArgumentException(owner + ": the name of a command is none of "
                    + String.join(", ", new TreeSet<>(RESERVED_COMMAND_NAMES)));
            }
            String description = entry.requiredString(DESCRIPTION);
            List<String> switches = entry.requiredStringList(SWITCHES_OF_COMMAND);
            Set<String> named = new HashSet<>();
            for (String switchName : switches) {
                if (!switchNames.contains(switchName)) {
                    throw new IllegalArgumentException(owner + ": setting '" + SWITCHES_OF_COMMAND + "' names '"
                        + switchName + "', which has no entry under " + SWITCHES + ". Entries: "
                        + String.join(", ", new TreeSet<>(switchNames)));
                }
                if (!named.add(switchName)) {
                    throw new IllegalArgumentException(owner + ": setting '" + SWITCHES_OF_COMMAND + "' names '"
                        + switchName + "' twice");
                }
            }
            return new CommandEntry(name, description, List.copyOf(switches), entry.optionalFreeBlock(SETTINGS));
        }

        /**
         * Returns the path of a setting in {@code settings}, from the options of the command.
         *
         * @param setting the keys of the setting in {@code settings}
         * @return the path, its keys quoted where they need to be
         */
        String settingPath(List<String> setting) {
            List<String> keys = new ArrayList<>(List.of(COMMANDS, name, SETTINGS));
            keys.addAll(setting);
            return ConfigUtil.joinPath(keys);
        }
    }
}
