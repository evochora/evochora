package org.evochora.cli.commands;

import java.util.List;
import java.util.Optional;

import org.evochora.cli.spi.CommandConfigurationException;
import org.evochora.datapipeline.api.resources.ResourceDefinition;
import org.evochora.util.ConfigReader;

import com.typesafe.config.ConfigException;

/**
 * The option {@code resources} of a command: the definitions of the resources of the pipeline,
 * keyed by their names, of which the command reads only the one it names.
 * <p>
 * An entry is read when it is asked for, through {@link ResourceDefinition}; no other entry of the
 * block is read, so a fault in an entry the command does not name does not touch the command. The
 * options class of a command reads the entry its option {@code storage} names when the command line
 * starts, and a subcommand the entry {@code --storage} names when it is carried out.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 */
public final class CommandResources {

    private final ConfigReader reader;
    private final String owner;
    private final String key;
    private final List<String> names;

    private CommandResources(ConfigReader reader, String owner, String key, List<String> names) {
        this.reader = reader;
        this.owner = owner;
        this.key = key;
        this.names = names;
    }

    /**
     * Takes the option {@code resources} of a command, without reading any of its entries.
     *
     * @param reader the reader of the command's options
     * @param owner the owner the messages name, the command by its entry
     * @param key the key of the option, {@code resources}
     * @return the option
     * @throws IllegalArgumentException if the option is missing or {@code null}; the message names
     *                                  the owner and the option
     * @throws com.typesafe.config.ConfigException.WrongType if the option is not a block
     */
    public static CommandResources read(ConfigReader reader, String owner, String key) {
        List<String> names = reader.freeBlock(key).root().keySet().stream().sorted().toList();
        return new CommandResources(reader, owner, key, names);
    }

    /**
     * Reads the entry of the resource of the given name, and no other entry.
     *
     * @param name the name of the resource
     * @return the definition of the resource, or an empty value if the option holds no entry of
     *         that name or the entry is {@code null}
     * @throws CommandConfigurationException if the entry is no block, lacks a setting, holds an
     *                                       unknown one or one of the wrong type; the message names
     *                                       the owner, the resource and the setting, as a fault of
     *                                       the options read when the command is built does
     */
    public Optional<ResourceDefinition> definition(String name) {
        try {
            return ResourceDefinition.readEntry(reader, owner, key, name);
        } catch (IllegalArgumentException e) {
            throw new CommandConfigurationException(e.getMessage(), e);
        } catch (ConfigException e) {
            throw new CommandConfigurationException(owner + ": " + e.getMessage(), e);
        }
    }

    /**
     * Reads the entry of the resource an option of the command names, for an option that must name
     * one.
     *
     * @param setting the key of the option that names the resource, such as {@code storage}
     * @param name the name the option gives
     * @return the definition of the resource
     * @throws IllegalArgumentException if the option {@code resources} holds no entry of that name;
     *                                  the message names the owner and the option
     * @throws CommandConfigurationException if the entry cannot be read; the message names the
     *                                       owner, the resource and the setting
     */
    public ResourceDefinition required(String setting, String name) {
        return definition(name).orElseThrow(() -> new IllegalArgumentException(owner + ": setting '" + setting
            + "' names '" + name + "', which is no entry of '" + key + "'"));
    }

    /**
     * Describes a name that the option {@code resources} does not define, with the names it does
     * define, for the report of a wrong call.
     *
     * @param name the name that is not defined
     * @return the description, as a sentence
     */
    public String unknown(String name) {
        return "Resource '" + name + "' is not configured in the option resources of the command; configured: "
            + (names.isEmpty() ? "none" : String.join(", ", names)) + ".";
    }
}
