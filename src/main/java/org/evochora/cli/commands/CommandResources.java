package org.evochora.cli.commands;

import java.util.List;
import java.util.Optional;

import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;

/**
 * The setting {@code resources} of a command: the definitions of the resources of the pipeline,
 * keyed by their names, of which the command reads only the one it names.
 * <p>
 * An entry is read when it is asked for, through {@link ResourceDefinition.Settings}; no other entry
 * of the block is read, so a fault in an entry the command does not name does not touch the command.
 * The settings class of a command reads the entry its setting {@code storage} names when the command
 * line starts, and a subcommand the entry {@code --storage} names when it is carried out.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 */
public final class CommandResources {

    private final ConfigReader reader;
    private final String key;
    private final List<String> names;

    private CommandResources(ConfigReader reader, String key, List<String> names) {
        this.reader = reader;
        this.key = key;
        this.names = names;
    }

    /**
     * Takes the setting {@code resources} of a command, without reading any of its entries.
     *
     * @param reader the reader of the command's settings
     * @param key the key of the setting, {@code resources}
     * @return the setting
     * @throws InvalidConfigurationException if the setting is missing, of the wrong type or {@code
     *                                       null}; the message names the owner and the setting
     */
    public static CommandResources read(ConfigReader reader, String key) {
        List<String> names = reader.freeBlock(key).root().keySet().stream().sorted().toList();
        return new CommandResources(reader, key, names);
    }

    /**
     * Reads the entry of the resource of the given name, and no other entry.
     *
     * @param name the name of the resource
     * @return the definition of the resource, or an empty value if the setting holds no entry of
     *         that name or the entry is {@code null}
     * @throws CommandConfigurationException if the entry is no block, lacks a setting, holds an
     *                                       unknown one or one of the wrong type; the message names
     *                                       the resource and the setting
     */
    public Optional<ResourceDefinition> definition(String name) {
        try {
            return ResourceDefinition.Settings.read(reader, key, name)
                .map(settings -> new ResourceDefinition(name, settings));
        } catch (InvalidConfigurationException e) {
            throw new CommandConfigurationException(e.getMessage(), e);
        }
    }

    /**
     * Reads the entry of the resource a setting of the command names, for a setting that must name
     * one.
     *
     * @param setting the key of the setting that names the resource, such as {@code storage}
     * @param name the name the setting gives
     * @return the definition of the resource
     * @throws InvalidConfigurationException if the setting {@code resources} holds no entry of that
     *                                       name; the message names the command and the setting
     * @throws CommandConfigurationException if the entry cannot be read; the message names the
     *                                       resource and the setting
     */
    public ResourceDefinition required(String setting, String name) {
        return definition(name).orElseThrow(() -> reader.invalid(setting,
            "names '" + name + "', which is no entry of '" + key + "'"));
    }

    /**
     * Describes a name that the setting {@code resources} does not define, with the names it does
     * define, for the report of a wrong call.
     *
     * @param name the name that is not defined
     * @return the description, as a sentence
     */
    public String unknown(String name) {
        return "Resource '" + name + "' is not configured in the setting resources of the command; configured: "
            + (names.isEmpty() ? "none" : String.join(", ", names)) + ".";
    }
}
