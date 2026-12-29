package org.evochora.cli.spi;

import java.lang.reflect.InvocationTargetException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;

/**
 * The definition of one command of the command line, its name and its {@link Settings}, and the one
 * place that builds a command from them.
 * <p>
 * The definition reads no configuration: that is the task of its {@link Settings}. Building loads the
 * class the settings name, checks that it is an {@link ICommand}, and calls its constructor that takes
 * an {@link ICommandContext}.
 * <p>
 * A class name that cannot be used is a {@link CommandConfigurationException} whose message names the
 * command and the setting. A class without that constructor is a defect of the class and an {@link
 * IllegalStateException}. What the constructor throws is not judged here: an unchecked exception is
 * passed on as it is, anything else as the cause of an {@link IllegalStateException}.
 * <p>
 * <strong>Thread Safety:</strong> immutable; building may be called from any thread.
 */
public final class CommandDefinition {

    /**
     * The settings of a command, read from its entry in a block of commands.
     * <p>
     * An entry holds {@code class-name}, the class of the command, and optionally {@code settings}, the
     * block the command reads, taken as it stands, and no other key.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    public static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String CLASS_NAME = KEYS.add("class-name");
        private static final String SETTINGS = KEYS.add("settings");

        /** The class of the command. */
        private final ConfigReader.ClassName className;

        /** The settings the command reads, as they stand; empty where the entry has none. */
        private final Config settings;

        private Settings(ConfigReader reader) {
            className = reader.requiredClassName(CLASS_NAME);
            settings = reader.optional(SETTINGS, reader::freeBlock).orElse(ConfigFactory.empty());
        }

        /**
         * Reads every entry of a block of commands. An entry set to {@code null} is not there and is
         * left out.
         *
         * @param reader the reader of the block that holds the block of commands
         * @param key the key of the block of commands
         * @return the settings of the commands by the name of the command, in the alphabetical order of
         *         the names, unmodifiable; empty if the block is empty
         * @throws InvalidConfigurationException if the block is missing or {@code null}, or an entry is
         *                                       no block, lacks a setting, holds an unknown one or one
         *                                       of the wrong type; the message names the command and
         *                                       the setting
         */
        public static Map<String, Settings> readAll(ConfigReader reader, String key) {
            Map<String, Settings> settings = new LinkedHashMap<>();
            for (ConfigReader.Entry entry : reader.entries(key, Settings::ownerOf, KEYS)) {
                settings.put(entry.name(), new Settings(entry.reader()));
            }
            return Collections.unmodifiableMap(settings);
        }

        /**
         * Returns the path of the settings a command reads, from the block that holds the block of
         * commands, as the configuration library writes a path.
         *
         * @param key the key of the block of commands
         * @param name the name of the command, its key in the block of commands
         * @return the path, a key quoted where it needs to be
         */
        public static String settingsPathOf(String key, String name) {
            return ConfigUtil.joinPath(key, name, SETTINGS);
        }

        /**
         * Returns what the messages call a command, whether they are about its entry or about building
         * it.
         *
         * @param name the name of the command, its key in the block of commands
         * @return the kind and the name of the entry
         */
        public static String ownerOf(String name) {
            return "Command '" + name + "'";
        }
    }

    private final String name;
    private final Settings settings;

    /**
     * Creates the definition of a command.
     *
     * @param name the name of the command, its key in the block of commands
     * @param settings the settings of the command, read from its entry
     */
    public CommandDefinition(String name, Settings settings) {
        this.name = name;
        this.settings = settings;
    }

    /**
     * Returns the name of the command.
     *
     * @return the name, the key of the command in the block of commands
     */
    public String name() {
        return name;
    }

    /**
     * Returns the settings the command reads, for its context. They are not looked into; the command
     * checks them.
     *
     * @return the settings, as they stand
     */
    public Config settings() {
        return settings.settings;
    }

    /**
     * Builds the command. A {@link RuntimeException} of the constructor is passed on as it is.
     *
     * @param context the context the command is built with
     * @return the command
     * @throws CommandConfigurationException if the class is not found or is no {@link ICommand}, and
     *                                       then the message names the command and the setting; or if
     *                                       the constructor throws it
     * @throws IllegalStateException if the class has no public constructor that takes an {@link
     *                               ICommandContext}, or the constructor throws an {@link Error} or a
     *                               checked exception, which is the cause
     */
    public ICommand build(ICommandContext context) {
        Class<? extends ICommand> type;
        try {
            type = settings.className.load(ICommand.class);
        } catch (InvalidConfigurationException e) {
            throw new CommandConfigurationException(e.getMessage(), e);
        }
        try {
            return type.getConstructor(ICommandContext.class).newInstance(context);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IllegalStateException("Cannot construct the command class " + type.getName(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct the command class " + type.getName(), e);
        }
    }
}
