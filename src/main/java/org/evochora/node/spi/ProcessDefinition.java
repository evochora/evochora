package org.evochora.node.spi;

import java.lang.reflect.InvocationTargetException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;

/**
 * The definition of one process of the node, its name and its {@link Settings}, and the one place that
 * builds a process from them.
 * <p>
 * The definition reads no configuration: that is the task of its {@link Settings}. Building loads the
 * class the settings name, checks that it is an {@link IProcess}, and calls its constructor {@code
 * (String, Map, Config)} with the name, the services of the processes it requires and the settings
 * handed on to it.
 * <p>
 * A class name that cannot be used is a {@link ProcessStartException} whose message names the process
 * and the setting. An {@link InvalidConfigurationException} of the constructor says that the process
 * rejects its settings; it becomes a {@link ProcessStartException} with the same message, which does not
 * name the process. A class without that constructor is a defect of the class and an {@link
 * IllegalStateException}. Any other unchecked exception of the constructor is passed on as it is,
 * anything else as the cause of an {@link IllegalStateException}.
 * <p>
 * <strong>Thread Safety:</strong> immutable; building may be called from any thread.
 */
public final class ProcessDefinition {

    /**
     * The settings of a process, read from its entry in a block of processes.
     * <p>
     * An entry holds {@code class-name}, the class of the process, and optionally {@code settings}, the
     * block handed to its constructor as it stands, and {@code require}, the processes whose services it
     * is handed. It holds no other key.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    public static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String CLASS_NAME = KEYS.add("class-name");
        private static final String SETTINGS = KEYS.add("settings");
        private static final String REQUIRE = KEYS.add("require");

        /** The class of the process. */
        private final ConfigReader.ClassName className;

        /** The settings handed to the constructor of the process, as they stand; empty where the entry has none. */
        private final Config settings;

        /** The processes it requires, as {@link ProcessDefinition#requires()} returns them. */
        private final Map<String, String> requires;

        private Settings(ConfigReader reader) {
            className = reader.requiredClassName(CLASS_NAME);
            settings = reader.optional(SETTINGS, reader::freeBlock).orElse(ConfigFactory.empty());
            Map<String, String> required = new LinkedHashMap<>();
            for (String localName : reader.optionalEntryNames(REQUIRE).orElse(List.of())) {
                required.put(localName, reader.requiredString(ConfigUtil.joinPath(REQUIRE, localName)));
            }
            requires = Collections.unmodifiableMap(required);
        }

        /**
         * Reads every entry of a block of processes. An entry set to {@code null} is not there and is
         * left out.
         *
         * @param reader the reader of the block that holds the block of processes
         * @param key the key of the block of processes
         * @return the settings of the processes by the name of the process, in the alphabetical order of
         *         the names, unmodifiable; empty if the block is empty
         * @throws InvalidConfigurationException if the block is missing or {@code null}, or an entry is
         *                                       no block, lacks a setting, holds an unknown one or one
         *                                       of the wrong type, or a name under its {@code require}
         *                                       is no string; the message names the process and the
         *                                       setting
         */
        public static Map<String, Settings> readAll(ConfigReader reader, String key) {
            Map<String, Settings> settings = new LinkedHashMap<>();
            for (ConfigReader.Entry entry : reader.entries(key, Settings::ownerOf, KEYS)) {
                settings.put(entry.name(), new Settings(entry.reader()));
            }
            return Collections.unmodifiableMap(settings);
        }

        /**
         * Returns what the messages call a process, whether they are about its entry or about building,
         * starting or stopping it.
         *
         * @param name the name of the process, its key in the block of processes
         * @return the kind and the name of the entry
         */
        public static String ownerOf(String name) {
            return "Process '" + name + "'";
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(ProcessDefinition.class);

    private final String name;
    private final Settings settings;

    /**
     * Creates the definition of a process.
     *
     * @param name the name of the process, its key in the block of processes
     * @param settings the settings of the process, read from its entry
     */
    public ProcessDefinition(String name, Settings settings) {
        this.name = name;
        this.settings = settings;
    }

    /**
     * Returns the name of the process.
     *
     * @return the name, the key of the process in the block of processes
     */
    public String name() {
        return name;
    }

    /**
     * Returns the processes whose services the process is handed. A name set to {@code null} is not
     * required and is left out.
     *
     * @return the names of the required processes, by the name under which this process takes the
     *         service of each, in the alphabetical order of those names, unmodifiable; may be empty
     */
    public Map<String, String> requires() {
        return settings.requires;
    }

    /**
     * Builds the process. It is not started. A {@link RuntimeException} of the constructor other than an
     * {@link InvalidConfigurationException} is passed on as it is.
     *
     * @param dependencies the services of the required processes, by the name under which the process
     *                     takes each
     * @return the process, named by its name in the configuration
     * @throws ProcessStartException if the class is not found or is no {@link IProcess}, and then the
     *                               message names the process and the setting; or if the constructor
     *                               throws it; or if the constructor throws an {@link
     *                               InvalidConfigurationException}, whose message it then has
     * @throws IllegalStateException if the class has no constructor {@code (String, Map, Config)}, or
     *                               the constructor throws an {@link Error} or a checked exception,
     *                               which is the cause
     */
    public IProcess build(Map<String, Object> dependencies) {
        LOGGER.debug("Instantiating process '{}' with class '{}'", name, settings.className.name());
        Class<? extends IProcess> type;
        try {
            type = settings.className.load(IProcess.class);
        } catch (InvalidConfigurationException e) {
            throw ProcessStartException.ofNamedEntry(e.getMessage(), e);
        }
        try {
            return type.getConstructor(String.class, Map.class, Config.class)
                .newInstance(name, dependencies, settings.settings);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof InvalidConfigurationException fault) {
                throw new ProcessStartException(fault.getMessage(), fault);
            }
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IllegalStateException("Cannot construct the process class " + type.getName(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct the process class " + type.getName(), e);
        }
    }
}
