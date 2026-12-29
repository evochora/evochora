package org.evochora.node.spi;

import java.lang.reflect.InvocationTargetException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;

/**
 * The definition of one controller of the HTTP server, its name and its {@link Settings}, and the one
 * place that builds a controller from them.
 * <p>
 * The definition reads no configuration: that is the task of its {@link Settings}. Building loads the
 * class the settings name, checks that it is an {@link IController}, and calls its constructor {@code
 * (ControllerDependencies, Config)} with what the server hands its controllers and the settings handed
 * on to it.
 * <p>
 * A class name that cannot be used is a {@link ProcessStartException} whose message names the
 * controller and the setting. An {@link InvalidConfigurationException} of the constructor says that the
 * controller rejects its settings; it becomes a {@link ProcessStartException} with the same message,
 * which does not name the controller. A class without that constructor is a defect of the class and an
 * {@link IllegalStateException}. Any other unchecked exception of the constructor is passed on as it is,
 * anything else as the cause of an {@link IllegalStateException}.
 * <p>
 * <strong>Thread Safety:</strong> immutable; building may be called from any thread.
 */
public final class ControllerDefinition {

    /**
     * The settings of a controller, read from its entry in a block of controllers.
     * <p>
     * An entry holds {@code class-name}, the class of the controller, {@code path}, the path its routes
     * are nested under, and optionally {@code settings}, the block handed to its constructor as it
     * stands, and no other key.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    public static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String CLASS_NAME = KEYS.add("class-name");
        private static final String PATH = KEYS.add("path");
        private static final String SETTINGS = KEYS.add("settings");

        /** The class of the controller. */
        private final ConfigReader.ClassName className;

        /** The path the routes of the controller are nested under; it begins with a slash. */
        private final String path;

        /** The settings handed to the constructor of the controller, as they stand; empty where the entry has none. */
        private final Config settings;

        private Settings(ConfigReader reader) {
            className = reader.requiredClassName(CLASS_NAME);
            path = reader.requiredString(PATH);
            if (!path.startsWith("/")) {
                throw reader.invalid(PATH, "must begin with '/', but was " + path);
            }
            settings = reader.optional(SETTINGS, reader::freeBlock).orElse(ConfigFactory.empty());
        }

        /**
         * Reads every entry of a block of controllers. An entry set to {@code null} is not there and is
         * left out.
         *
         * @param reader the reader of the block that holds the block of controllers
         * @param key the key of the block of controllers
         * @return the settings of the controllers by the name of the controller, in the alphabetical
         *         order of the names, unmodifiable; empty if the block is empty
         * @throws InvalidConfigurationException if the block is missing or {@code null}, or an entry is
         *                                       no block, lacks a setting, holds an unknown one or one
         *                                       of the wrong type, or its {@code path} does not begin
         *                                       with a slash; the message names the controller and the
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
         * Returns what the messages call a controller, whether they are about its entry or about
         * building it.
         *
         * @param name the name of the controller, its key in the block of controllers
         * @return the kind and the name of the entry
         */
        public static String ownerOf(String name) {
            return "controller '" + name + "'";
        }

        /**
         * Returns the setting that gives the path of a controller, for the reader of the block that holds
         * the block of controllers.
         *
         * @param key the key of the block of controllers
         * @param name the name of the controller, its key in that block
         * @return the path of the setting {@code path} of the entry
         */
        public static String pathSettingOf(String key, String name) {
            return ConfigUtil.joinPath(key, name, PATH);
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(ControllerDefinition.class);

    private final String name;
    private final Settings settings;

    /**
     * Creates the definition of a controller.
     *
     * @param name the name of the controller, its key in the block of controllers
     * @param settings the settings of the controller, read from its entry
     */
    public ControllerDefinition(String name, Settings settings) {
        this.name = name;
        this.settings = settings;
    }

    /**
     * Returns the name of the controller.
     *
     * @return the name, the key of the controller in the block of controllers
     */
    public String name() {
        return name;
    }

    /**
     * Returns the path the routes of the controller are nested under.
     *
     * @return the path as the setting gives it; it begins with a slash
     */
    public String path() {
        return settings.path;
    }

    /**
     * Loads the class of the controller.
     *
     * @return the class
     * @throws ProcessStartException if the class is not found or is no {@link IController}; the message
     *                               names the controller and the setting
     */
    public Class<? extends IController> type() {
        try {
            return settings.className.load(IController.class);
        } catch (InvalidConfigurationException e) {
            throw ProcessStartException.ofNamedEntry(e.getMessage(), e);
        }
    }

    /**
     * Builds the controller. Its routes are not registered. A {@link RuntimeException} of the constructor
     * other than an {@link InvalidConfigurationException} is passed on as it is.
     *
     * @param dependencies what the server hands its controllers to work with
     * @return the controller
     * @throws ProcessStartException if the class is not found or is no {@link IController}, and then the
     *                               message names the controller and the setting; or if the constructor
     *                               throws it; or if the constructor throws an {@link
     *                               InvalidConfigurationException}, whose message it then has
     * @throws IllegalStateException if the class has no constructor {@code (ControllerDependencies,
     *                               Config)}, or the constructor throws an {@link Error} or a checked
     *                               exception, which is the cause
     */
    public IController build(ControllerDependencies dependencies) {
        LOGGER.debug("Instantiating controller '{}' with class '{}'", name, settings.className.name());
        Class<? extends IController> type = type();
        try {
            return type.getConstructor(ControllerDependencies.class, Config.class)
                .newInstance(dependencies, settings.settings);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof InvalidConfigurationException fault) {
                throw new ProcessStartException(fault.getMessage(), fault);
            }
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IllegalStateException("Cannot construct the controller class " + type.getName(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct the controller class " + type.getName(), e);
        }
    }
}
