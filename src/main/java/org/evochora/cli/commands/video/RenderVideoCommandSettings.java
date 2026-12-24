package org.evochora.cli.commands.video;

import org.evochora.cli.commands.CommandResources;
import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;

import com.typesafe.config.Config;

/**
 * The settings of the {@link RenderVideoCommand}, read from the settings of its entry under
 * {@code commandline.commands}. Every setting is required; the shipped values stand in
 * {@code reference.conf}.
 * <p>
 * The keys of {@code resources} are the names of the resources of the pipeline. Only the entry the
 * setting {@code storage} names is read, when the command line starts, and the one {@code --storage}
 * names when the command is carried out; no other entry is read.
 *
 * @param resources the definitions of the resources of the pipeline, keyed by their names; may be
 *                  empty
 * @param storage the definition of the storage a video is rendered from when {@code --storage} is not
 *                given, the entry of {@code resources} the setting {@code storage} names
 */
record RenderVideoCommandSettings(CommandResources resources, ResourceDefinition storage) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String RESOURCES = KEYS.add("resources");
    /** The key of the setting that names the storage. */
    static final String STORAGE = KEYS.add("storage");

    /**
     * Reads the settings of the command.
     *
     * @param owner the owner the messages name, the command by its entry
     * @param settings the settings of the command's entry
     * @return the settings as read
     * @throws InvalidConfigurationException if a setting is missing, unknown or of the wrong type, the
     *                                       setting {@code storage} names no entry of {@code
     *                                       resources}, or that entry cannot be read; the message names
     *                                       the owner and the setting
     */
    static RenderVideoCommandSettings fromConfig(String owner, Config settings) {
        ConfigReader reader = ConfigReader.named(owner, settings, KEYS);
        CommandResources resources = CommandResources.read(reader, RESOURCES);
        ResourceDefinition storage = resources.required(STORAGE, reader.requiredString(STORAGE));
        return new RenderVideoCommandSettings(resources, storage);
    }
}
