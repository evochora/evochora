package org.evochora.runtime.spi;

import java.lang.reflect.InvocationTargetException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;

/**
 * The definition of one plugin of the simulation, its name and its {@link Settings}, and the one place
 * that builds a plugin from them. The simulation knows the plugin by this name, and the state of the
 * plugin is recorded under it.
 * <p>
 * The definition does not read the settings of the plugin: the plugin checks them itself.
 * <p>
 * Building loads the class the settings name, checks that it is an {@link ISimulationPlugin}, and calls
 * its constructor {@code (IRandomProvider, Config)} with the random provider of the simulation and the
 * settings handed on to it. The plugin does not learn its name.
 * <p>
 * A class name that cannot be used and an {@link InvalidConfigurationException} of the constructor, which
 * says that the plugin rejects its settings, are an {@link InvalidConfigurationException} whose message
 * names the plugin and the setting. A class without that constructor is a defect of the class and an
 * {@link IllegalStateException}. Any other unchecked exception of the constructor is passed on as it is,
 * anything else as the cause of an {@link IllegalStateException}.
 * <p>
 * <strong>Thread Safety:</strong> immutable; building may be called from any thread, and gives a new
 * plugin every time.
 */
public final class SimulationPluginDefinition {

    /**
     * The settings of a plugin of the simulation, read from its entry in a block of plugins.
     * <p>
     * An entry holds {@code class-name}, the class of the plugin, and optionally {@code settings}, the
     * block handed to its constructor as it stands, and no other key.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    public static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String CLASS_NAME = KEYS.add("class-name");
        private static final String SETTINGS = KEYS.add("settings");

        private static final Pattern NAME = Pattern.compile("[a-z0-9-]+");

        /** The class of the plugin. */
        private final ConfigReader.ClassName className;

        /** The settings handed to the constructor of the plugin, as they stand; empty where the entry has none. */
        private final Config settings;

        private Settings(ConfigReader reader) {
            className = reader.requiredClassName(CLASS_NAME);
            settings = reader.optional(SETTINGS, reader::freeBlock).orElse(ConfigFactory.empty());
        }

        /**
         * Reads every entry of a block of plugins. An entry set to {@code null} is not there and is left
         * out.
         *
         * @param reader the reader of the block that holds the block of plugins
         * @param key the key of the block of plugins
         * @return the settings of the plugins by the name of the plugin, in the alphabetical order of the
         *         names, unmodifiable; empty if the block is empty
         * @throws InvalidConfigurationException if the block is missing or {@code null}, if a name holds
         *                                       anything but lower-case letters, digits and hyphens, or if
         *                                       an entry is no block, lacks a setting, holds an unknown one
         *                                       or one of the wrong type; the message names the plugin and,
         *                                       where one is at fault, the setting
         */
        public static Map<String, Settings> readAll(ConfigReader reader, String key) {
            Map<String, Settings> settings = new LinkedHashMap<>();
            for (ConfigReader.Entry entry : reader.entries(key, Settings::ownerOf, KEYS)) {
                if (!NAME.matcher(entry.name()).matches()) {
                    throw reader.invalid(ConfigUtil.joinPath(key, entry.name()),
                        "must have a name of lower-case letters, digits and hyphens as its key");
                }
                settings.put(entry.name(), new Settings(entry.reader()));
            }
            return Collections.unmodifiableMap(settings);
        }

        /**
         * Returns what the messages call a plugin, whether they are about its entry or about building it.
         *
         * @param name the name of the plugin, its key in the block of plugins
         * @return the kind and the name of the entry
         */
        private static String ownerOf(String name) {
            return "plugin '" + name + "'";
        }
    }

    private static final Logger log = LoggerFactory.getLogger(SimulationPluginDefinition.class);

    private final String name;
    private final Settings settings;

    /**
     * Creates the definition of a plugin.
     *
     * @param name the name of the plugin, its key in the block of plugins
     * @param settings the settings of the plugin, read from its entry
     */
    public SimulationPluginDefinition(String name, Settings settings) {
        this.name = name;
        this.settings = settings;
    }

    /**
     * Returns the name of the plugin.
     *
     * @return the name, the key of the plugin in the block of plugins
     */
    public String name() {
        return name;
    }

    /**
     * Builds the plugin. A {@link RuntimeException} of the constructor other than an
     * {@link InvalidConfigurationException} is passed on as it is.
     *
     * @param random the random provider of the simulation the plugin is built for
     * @return a new plugin
     * @throws InvalidConfigurationException if the class is not found or is no {@link ISimulationPlugin}, or
     *                                       if the constructor throws one, which is then the cause; the
     *                                       message names the plugin and the setting
     * @throws IllegalStateException if the class has no constructor {@code (IRandomProvider, Config)}, or if
     *                               the constructor throws an {@link Error} or a checked exception, which is
     *                               the cause
     */
    public ISimulationPlugin build(IRandomProvider random) {
        log.debug("Instantiating plugin '{}' with class '{}'", name, settings.className.name());
        Class<? extends ISimulationPlugin> type = settings.className.load(ISimulationPlugin.class);
        try {
            return type.getConstructor(IRandomProvider.class, Config.class).newInstance(random, settings.settings);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof InvalidConfigurationException fault) {
                throw new InvalidConfigurationException(Settings.ownerOf(name) + ": " + fault.getMessage(), fault);
            }
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IllegalStateException("Cannot construct the plugin class " + type.getName(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct the plugin class " + type.getName(), e);
        }
    }
}
