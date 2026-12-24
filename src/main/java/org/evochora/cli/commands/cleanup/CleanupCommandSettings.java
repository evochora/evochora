package org.evochora.cli.commands.cleanup;

import java.util.List;

import org.evochora.cli.commands.CommandResources;
import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;

import com.typesafe.config.Config;

/**
 * The settings of the {@link CleanupCommand}, read from the settings of its entry under
 * {@code commandline.commands}. Every setting is required; the shipped values stand in
 * {@code reference.conf}.
 * <p>
 * The keys of {@code resources} are the names of the resources of the pipeline, {@code storage}
 * names the one among them whose runs are cleaned, and {@code database} is the block the H2
 * resources connect to the database with. Every entry of {@code resources} is read as
 * {@link ResourceDefinition.Settings}, and the storage and the analytics resources are built from
 * their definitions; the block is also taken as a whole, and so is {@code database}, for the cleaners
 * that read what they need of them.
 *
 * @param resources the definitions of the resources of the pipeline, keyed by their names, as they
 *                  stand; may be empty
 * @param definitions the definitions of the resources of the pipeline, read, in the alphabetical
 *                    order of their names; may be empty
 * @param storage the definition of the storage whose runs the cleanup lists and deletes, the entry
 *                of {@code resources} the setting {@code storage} names
 * @param dataDirectory the directory in which the topics of the runs lie
 * @param database the block of the database whose runs the cleanup lists and deletes
 */
record CleanupCommandSettings(Config resources, List<ResourceDefinition> definitions, ResourceDefinition storage,
                             String dataDirectory, Config database) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String RESOURCES = KEYS.add("resources");
    /** The key of the setting that names the storage. */
    static final String STORAGE = KEYS.add("storage");
    private static final String DATA_DIRECTORY = KEYS.add("data-directory");
    private static final String DATABASE = KEYS.add("database");

    /**
     * Reads the settings of the cleanup command.
     *
     * @param owner the owner the messages name, the command by its entry
     * @param settings the settings of the command's entry
     * @return the settings as read
     * @throws InvalidConfigurationException if a setting is missing, unknown or of the wrong type, an
     *                                       entry of {@code resources} cannot be read, or the setting
     *                                       {@code storage} names no entry of {@code resources}; the
     *                                       message names the owner, the resource where there is one,
     *                                       and the setting
     */
    static CleanupCommandSettings fromConfig(String owner, Config settings) {
        ConfigReader reader = ConfigReader.named(owner, settings, KEYS);
        Config resources = reader.freeBlock(RESOURCES);
        List<ResourceDefinition> definitions = ResourceDefinition.Settings.readAll(reader, RESOURCES).entrySet().stream()
            .map(entry -> new ResourceDefinition(entry.getKey(), entry.getValue()))
            .toList();
        ResourceDefinition storage = CommandResources.read(reader, RESOURCES)
            .required(STORAGE, reader.requiredString(STORAGE));
        return new CleanupCommandSettings(resources, definitions, storage,
            reader.requiredString(DATA_DIRECTORY), reader.freeBlock(DATABASE));
    }
}
