package org.evochora.cli.commands.cleanup;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The options of the {@link CleanupCommand}, read from the options of its entry under
 * {@code commandline.commands}. Every option is required; the shipped values stand in
 * {@code reference.conf}.
 * <p>
 * The keys of {@code resources} are the names of the resources of the pipeline, and
 * {@code database} is the block the H2 resources connect to the database with. Both blocks are
 * taken as a whole; the cleaners read what they need of them.
 *
 * @param resources the definitions of the resources of the pipeline, keyed by their names; may be
 *                  empty
 * @param dataDirectory the directory in which the storage and the topics of the runs lie
 * @param database the block of the database whose runs the cleanup lists and deletes
 */
record CleanupCommandOptions(Config resources, String dataDirectory, Config database) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String RESOURCES = KEYS.add("resources");
    private static final String DATA_DIRECTORY = KEYS.add("data-directory");
    private static final String DATABASE = KEYS.add("database");

    /**
     * Reads the options of the cleanup command.
     *
     * @param owner the owner the messages name, the command by its entry
     * @param options the options of the command's entry
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or unknown; the message names the
     *                                  owner and the option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static CleanupCommandOptions fromConfig(String owner, Config options) {
        ConfigReader reader = new ConfigReader(owner, options, KEYS);
        return new CleanupCommandOptions(
            reader.freeBlock(RESOURCES), reader.requiredString(DATA_DIRECTORY), reader.freeBlock(DATABASE));
    }
}
