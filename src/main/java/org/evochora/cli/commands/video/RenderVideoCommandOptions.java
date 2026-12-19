package org.evochora.cli.commands.video;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigUtil;

/**
 * The options of the {@link RenderVideoCommand}, read from the options of its entry under
 * {@code commandline.commands}. Every option is required; the shipped values stand in
 * {@code reference.conf}.
 * <p>
 * The keys of {@code resources} are the names of the resources of the pipeline. The block is taken
 * as a whole; the storage is built from the definition under its name. That the option
 * {@code storage} names an entry of {@code resources} is checked when the command line starts.
 *
 * @param resources the definitions of the resources of the pipeline, keyed by their names; may be
 *                  empty
 * @param storage the name of the storage a video is rendered from when {@code --storage} is not given; an
 *                entry of {@code resources}
 */
record RenderVideoCommandOptions(Config resources, String storage) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String RESOURCES = KEYS.add("resources");
    private static final String STORAGE = KEYS.add("storage");

    /**
     * Reads the options of the command.
     *
     * @param owner the owner the messages name, the command by its entry
     * @param options the options of the command's entry
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or unknown, or the option
     *                                  {@code storage} names no entry of {@code resources}; the
     *                                  message names the owner and the option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static RenderVideoCommandOptions fromConfig(String owner, Config options) {
        ConfigReader reader = new ConfigReader(owner, options, KEYS);
        Config resources = reader.freeBlock(RESOURCES);
        String storage = reader.requiredString(STORAGE);
        try {
            reader.freeBlock(RESOURCES + "." + ConfigUtil.quoteString(storage));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(owner + ": setting '" + STORAGE + "' names '" + storage
                + "', which is no entry of '" + RESOURCES + "'", e);
        }
        return new RenderVideoCommandOptions(resources, storage);
    }
}
