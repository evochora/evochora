package org.evochora.datapipeline.api.analytics;

import java.lang.reflect.InvocationTargetException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The definition of one analytics plugin, its name and its {@link Settings}, and the one place that
 * builds a plugin from them. The name is the metric id of the plugin: it names the plugin's table in
 * the analytics store and the plugin its cards belong to.
 * <p>
 * The block of analytics plugins has two readers. The analytics indexer builds and runs the plugins, and
 * the HTTP server places their cards in the analyzer. The definition reads neither the settings of the
 * plugin nor its card: the plugin checks the one and the HTTP server the other, so that neither reader
 * knows a key the other one reads.
 * <p>
 * Building loads the class the settings name, checks that it is an {@link IAnalyticsPlugin}, and calls
 * its constructor {@code (String, Config)} with the name and the settings handed on to it.
 * <p>
 * A class name that cannot be used and an {@link InvalidConfigurationException} of the constructor, which
 * says that the plugin rejects its settings, are an {@link InvalidConfigurationException} whose message
 * names the plugin and the setting. A class without that constructor, or whose plugin has no schema, is
 * a defect of the class and an {@link IllegalStateException}. Any other unchecked exception of the
 * constructor is passed on as it is, anything else as the cause of an {@link IllegalStateException}.
 * <p>
 * <strong>Thread Safety:</strong> immutable; building may be called from any thread, and gives a new
 * plugin every time.
 */
public final class AnalyticsPluginDefinition {

    /**
     * The settings of an analytics plugin, read from its entry in a block of analytics plugins.
     * <p>
     * An entry holds {@code class-name}, the class of the plugin, and optionally {@code settings}, the
     * block handed to its constructor as it stands, and {@code card}, which says where the plugin's cards
     * stand in the analyzer. It holds no other key.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    public static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String CLASS_NAME = KEYS.add("class-name");
        private static final String SETTINGS = KEYS.add("settings");
        private static final String CARD = KEYS.add("card");

        /** The class of the plugin. */
        private final ConfigReader.ClassName className;

        /** The settings handed to the constructor of the plugin, as they stand; empty where the entry has none. */
        private final Config settings;

        /** The block {@code card}, as {@link AnalyticsPluginDefinition#card()} returns it. */
        private final Optional<Config> card;

        private Settings(ConfigReader reader) {
            className = reader.requiredClassName(CLASS_NAME);
            settings = reader.optional(SETTINGS, reader::freeBlock).orElse(ConfigFactory.empty());
            card = reader.optional(CARD, reader::freeBlock);
        }

        /**
         * Reads every entry of a block of analytics plugins. An entry set to {@code null} is not there and
         * is left out.
         *
         * @param reader the reader of the block that holds the block of analytics plugins
         * @param key the key of the block of analytics plugins
         * @return the settings of the plugins by the name of the plugin, its metric id, in the
         *         alphabetical order of the names, unmodifiable; empty if the block is empty
         * @throws InvalidConfigurationException if the block is missing or {@code null}, or an entry is
         *                                       no block, lacks a setting, holds an unknown one or one
         *                                       of the wrong type; the message names the plugin and the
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
         * Returns what the messages call an analytics plugin, whether they are about its entry, about
         * building it or about its card.
         *
         * @param name the name of the plugin, its key in the block of analytics plugins
         * @return the kind and the name of the entry
         */
        public static String ownerOf(String name) {
            return "analytics plugin '" + name + "'";
        }
    }

    private static final Logger log = LoggerFactory.getLogger(AnalyticsPluginDefinition.class);

    private final String name;
    private final Settings settings;

    /**
     * Creates the definition of an analytics plugin.
     *
     * @param name the name of the plugin, its key in the block of analytics plugins
     * @param settings the settings of the plugin, read from its entry
     */
    public AnalyticsPluginDefinition(String name, Settings settings) {
        this.name = name;
        this.settings = settings;
    }

    /**
     * Returns the block {@code card} of the plugin as it stands, for whoever places the cards.
     *
     * @return the block, which may be empty, or an empty value for a plugin whose cards have no place of
     *         their own
     */
    public Optional<Config> card() {
        return settings.card;
    }

    /**
     * Builds the plugin. A {@link RuntimeException} of the constructor other than an
     * {@link InvalidConfigurationException} is passed on as it is.
     *
     * @return a new plugin, whose metric id is its name in the configuration
     * @throws InvalidConfigurationException if the class is not found or is no {@link IAnalyticsPlugin}, or
     *                                       if the constructor throws one, which is then the cause; the
     *                                       message names the plugin and the setting
     * @throws IllegalStateException if the class has no constructor {@code (String, Config)}, if the
     *                               constructor throws an {@link Error} or a checked exception, which is
     *                               the cause, or if the plugin has no schema; one that
     *                               {@linkplain IAnalyticsPlugin#needsRunForSchema() needs the run} for it
     *                               is not asked
     */
    public IAnalyticsPlugin build() {
        log.debug("Instantiating analytics plugin '{}' with class '{}'", name, settings.className.name());
        Class<? extends IAnalyticsPlugin> type = settings.className.load(IAnalyticsPlugin.class);
        IAnalyticsPlugin plugin = construct(type);
        if (!plugin.needsRunForSchema()) {
            schemaOf(plugin);
        }
        return plugin;
    }

    /**
     * Returns the schema of a plugin and refuses a plugin that has none.
     *
     * @param plugin the plugin, initialized if it {@linkplain IAnalyticsPlugin#needsRunForSchema() needs
     *               the run} for its schema
     * @return the schema
     * @throws IllegalStateException if the plugin returns no schema
     */
    static TableSchema schemaOf(IAnalyticsPlugin plugin) {
        TableSchema schema = plugin.getSchema();
        if (schema == null) {
            throw new IllegalStateException("The analytics plugin class " + plugin.getClass().getName()
                + " returns no schema");
        }
        return schema;
    }

    /** Calls the constructor a plugin has. */
    private IAnalyticsPlugin construct(Class<? extends IAnalyticsPlugin> type) {
        try {
            return type.getConstructor(String.class, Config.class).newInstance(name, settings.settings);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof InvalidConfigurationException fault) {
                throw new InvalidConfigurationException(Settings.ownerOf(name) + ": " + fault.getMessage(), fault);
            }
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IllegalStateException("Cannot construct the analytics plugin class " + type.getName(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct the analytics plugin class " + type.getName(), e);
        }
    }
}
