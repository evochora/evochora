package org.evochora.cli.commands.cleanup;

import java.util.List;

import org.evochora.cli.commands.CommandResources;
import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The options of the {@link CleanupCommand}, read from the options of its entry under
 * {@code commandline.commands}. Every option is required; the shipped values stand in
 * {@code reference.conf}.
 * <p>
 * The keys of {@code resources} are the names of the resources of the pipeline, {@code storage}
 * names the one among them whose runs are cleaned, and {@code database} is the block the H2
 * resources connect to the database with. Every entry of {@code resources} is read as a
 * {@link ResourceDefinition}, from which the storage and the analytics resources are built; the
 * block is also taken as a whole, and so is {@code database}, for the cleaners that read what they
 * need of them.
 *
 * @param resources the definitions of the resources of the pipeline, keyed by their names, as they
 *                  stand; may be empty
 * @param definitions the definitions of the resources of the pipeline, read, in the alphabetical
 *                    order of their names; may be empty
 * @param storage the definition of the storage whose runs the cleanup lists and deletes, the entry
 *                of {@code resources} the option {@code storage} names
 * @param dataDirectory the directory in which the topics of the runs lie
 * @param database the block of the database whose runs the cleanup lists and deletes
 */
record CleanupCommandOptions(Config resources, List<ResourceDefinition> definitions, ResourceDefinition storage,
                             String dataDirectory, Config database) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String RESOURCES = KEYS.add("resources");
    private static final String STORAGE = KEYS.add("storage");
    private static final String DATA_DIRECTORY = KEYS.add("data-directory");
    private static final String DATABASE = KEYS.add("database");

    /**
     * Reads the options of the cleanup command.
     *
     * @param owner the owner the messages name, the command by its entry
     * @param options the options of the command's entry
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or unknown, an entry of
     *                                  {@code resources} cannot be read, or the option
     *                                  {@code storage} names no entry of {@code resources}; the
     *                                  message names the owner, the resource where there is one,
     *                                  and the option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static CleanupCommandOptions fromConfig(String owner, Config options) {
        ConfigReader reader = new ConfigReader(owner, options, KEYS);
        Config resources = reader.freeBlock(RESOURCES);
        List<ResourceDefinition> definitions = List.copyOf(ResourceDefinition.readEntries(reader, owner, RESOURCES));
        ResourceDefinition storage = CommandResources.read(reader, owner, RESOURCES)
            .required(STORAGE, reader.requiredString(STORAGE));
        return new CleanupCommandOptions(resources, definitions, storage,
            reader.requiredString(DATA_DIRECTORY), reader.freeBlock(DATABASE));
    }
}
