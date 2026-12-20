package org.evochora.cli.spi;

import com.typesafe.config.Config;

/**
 * What a command of the command line receives when it is built: the name of its entry under
 * {@code commandline.commands}, its options and their path in the configuration, its options once
 * more from the configuration with settings laid over it, and whether the console is read by people
 * or by a machine.
 * <p>
 * A command never reaches the whole configuration: whatever it needs beyond its own settings stands
 * in its options as a reference to the block it needs.
 */
public interface ICommandContext {

    /**
     * Returns the name of the command's entry under {@code commandline.commands}, which is the name
     * the command is called by.
     *
     * @return the name of the entry
     */
    String name();

    /**
     * Returns the options of the command's entry, as the configuration of this call holds them.
     *
     * @return the options of the entry
     */
    Config options();

    /**
     * Returns the path of the command's options in the configuration, as the configuration library
     * writes a path: its keys joined by dots, a key quoted where it needs to be. A command uses it
     * only to let a setting it lays over the configuration through {@link #optionsWith(Config)}
     * refer to a place in its own options, as a substitution.
     *
     * @return the path of the options of the command's entry
     */
    String optionsPath();

    /**
     * Lays the given settings over the configuration of this call and returns the options of the
     * command's entry from the result. The settings take part in the substitutions, so an option
     * that refers to a block, such as {@code node}, carries them. They rank above every source of
     * the configuration but the settings the call gives with {@code --set}, which rank above them.
     *
     * @param overrides an unresolved configuration that names its settings by their full paths, as
     *                  {@link com.typesafe.config.ConfigFactory#parseString(String)} returns it
     * @return the options of the entry in the configuration with the settings laid over it
     * @throws CommandConfigurationException if that configuration cannot be loaded or holds no
     *                                       readable entry of the command
     */
    Config optionsWith(Config overrides);

    /**
     * Tells whether the console is read by people, or by a machine that reads the log as JSON. The
     * answer follows the configuration in force: once settings laid over it through
     * {@link #optionsWith(Config)} changed {@code logging.format}, it answers for that format.
     *
     * @return {@code true} if people read the console
     */
    boolean consoleReadByPeople();
}
