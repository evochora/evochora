package org.evochora.cli.commands.node;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigUtil;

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
 */
record NodeCommandOptions(Config resources, String storage, Config profiles, Config node, boolean showWelcomeMessage) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String RESOURCES = KEYS.add("resources");
    private static final String STORAGE = KEYS.add("storage");
    private static final String PROFILES = KEYS.add("profiles");
    private static final String NODE = KEYS.add("node");
    private static final String SHOW_WELCOME_MESSAGE = KEYS.add("show-welcome-message");

    /** The setting of the block {@code node} that holds the processes the node starts. */
    private static final String NODE_PROCESSES = NODE + ".processes";

    /**
     * Reads the options of the node command.
     *
     * @param owner the owner the messages name, the command by its entry
     * @param options the options of the command's entry
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or unknown, the option
     *                                  {@code storage} names no entry of {@code resources}, or
     *                                  {@code node} holds no {@code processes}; the message names the
     *                                  owner and the option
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
        return new NodeCommandOptions(resources, storage, profiles, node, reader.requiredBoolean(SHOW_WELCOME_MESSAGE));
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
}
