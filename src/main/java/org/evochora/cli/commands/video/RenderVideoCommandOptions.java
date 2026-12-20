package org.evochora.cli.commands.video;

import org.evochora.cli.commands.CommandResources;
import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The options of the {@link RenderVideoCommand}, read from the options of its entry under
 * {@code commandline.commands}. Every option is required; the shipped values stand in
 * {@code reference.conf}.
 * <p>
 * The keys of {@code resources} are the names of the resources of the pipeline. Only the entry the
 * option {@code storage} names is read, when the command line starts, and the one {@code --storage}
 * names when the command is carried out; no other entry is read.
 *
 * @param resources the definitions of the resources of the pipeline, keyed by their names; may be
 *                  empty
 * @param storage the definition of the storage a video is rendered from when {@code --storage} is not
 *                given, the entry of {@code resources} the option {@code storage} names
 */
record RenderVideoCommandOptions(CommandResources resources, ResourceDefinition storage) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String RESOURCES = KEYS.add("resources");
    private static final String STORAGE = KEYS.add("storage");

    /**
     * Reads the options of the command.
     *
     * @param owner the owner the messages name, the command by its entry
     * @param options the options of the command's entry
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or unknown, the option
     *                                  {@code storage} names no entry of {@code resources}, or that
     *                                  entry cannot be read; the message names the owner and the
     *                                  option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static RenderVideoCommandOptions fromConfig(String owner, Config options) {
        ConfigReader reader = new ConfigReader(owner, options, KEYS);
        CommandResources resources = CommandResources.read(reader, owner, RESOURCES);
        ResourceDefinition storage = resources.required(STORAGE, reader.requiredString(STORAGE));
        return new RenderVideoCommandOptions(resources, storage);
    }
}
