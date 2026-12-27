package org.evochora.datapipeline.api.services;

import java.lang.reflect.Constructor;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigUtil;

/**
 * The definition of one service of the pipeline, its name and its {@link Settings}, and the one place
 * that builds a service from them.
 * <p>
 * The definition reads no configuration: that is the task of its {@link Settings}. Building loads the
 * class the settings name, checks that it is an {@link IService}, and calls its constructor {@code
 * (String, Config, Map)} with the name, the settings handed on to it and the resources its ports are
 * bound to. {@link #checkClass()} does all of that but the call, so that a class that cannot be used
 * is found before any service is built.
 * <p>
 * A class name that cannot be used is the {@link org.evochora.util.InvalidConfigurationException} of the setting; a class
 * without that constructor is a defect of the class and an {@link IllegalStateException}. What the
 * constructor throws is passed on as a cause: which of it is a known one is decided by whoever has
 * the service built.
 * <p>
 * <strong>Thread Safety:</strong> immutable; building may be called from any thread, and gives a new
 * service every time.
 */
public final class ServiceDefinition {

    /**
     * The settings of a service, read from its entry in a block of services.
     * <p>
     * An entry holds {@code class-name}, the class of the service, {@code settings}, the block handed
     * to its constructor as it stands, and {@code resources}, the bindings of its ports, and no other
     * key.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    public static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String CLASS_NAME = KEYS.add("class-name");
        private static final String SETTINGS = KEYS.add("settings");
        private static final String BINDINGS = KEYS.add("resources");

        /** The class of the service. */
        private final ConfigReader.ClassName className;

        /** The settings handed to the constructor of the service, as they stand. */
        private final Config settings;

        /** The bindings of the service, as {@link ServiceDefinition#bindings()} returns them. */
        private final Map<String, String> bindings;

        private Settings(ConfigReader reader) {
            className = reader.requiredClassName(CLASS_NAME);
            settings = reader.freeBlock(SETTINGS);
            reader.freeBlock(BINDINGS);
            Map<String, String> bound = new LinkedHashMap<>();
            for (String port : reader.optionalEntryNames(BINDINGS).orElseThrow()) {
                bound.put(port, reader.requiredString(ConfigUtil.joinPath(BINDINGS, port)));
            }
            bindings = Collections.unmodifiableMap(bound);
        }

        /**
         * Reads every entry of a block of services. An entry set to {@code null} is not there and is
         * left out.
         *
         * @param reader the reader of the block that holds the block of services
         * @param key the key of the block of services
         * @return the settings of the services by the name of the service, in the alphabetical order of
         *         the names, unmodifiable; empty if the block is empty
         * @throws org.evochora.util.InvalidConfigurationException if the block is missing or {@code null}, or an entry is
         *                                       no block, lacks a setting, holds an unknown one or one
         *                                       of the wrong type; the message names the service and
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
         * Returns what the messages call a service, whether they are about its entry or about building,
         * starting or stopping it.
         *
         * @param name the name of the service, its key in the block of services
         * @return the kind and the name of the entry
         */
        public static String ownerOf(String name) {
            return "Service '" + name + "'";
        }
    }

    private static final Logger log = LoggerFactory.getLogger(ServiceDefinition.class);

    private final String name;
    private final Settings settings;

    /**
     * Creates the definition of a service.
     *
     * @param name the name of the service, its key in the block of services
     * @param settings the settings of the service, read from its entry
     */
    public ServiceDefinition(String name, Settings settings) {
        this.name = name;
        this.settings = settings;
    }

    /**
     * Returns the name of the service.
     *
     * @return the name, the key of the service in the block of services
     */
    public String name() {
        return name;
    }

    /**
     * Returns the bindings of the service's ports. A binding names a resource, with the usage before it
     * and parameters after it where it has them, such as {@code queue-in:tick-queue}. A binding set to
     * {@code null} is not bound and is left out.
     *
     * @return the bindings by the name of the port, in the alphabetical order of the ports,
     *         unmodifiable; may be empty
     */
    public Map<String, String> bindings() {
        return settings.bindings;
    }

    /**
     * Checks that a service can be built from the class the settings name: that the class is found, is an
     * {@link IService} and has the constructor of a service. No service is built.
     *
     * @throws org.evochora.util.InvalidConfigurationException if the class is not found or is no {@link IService}; the
     *                                       message names the service and the setting
     * @throws IllegalStateException if the class has no constructor {@code (String, Config, Map)}
     */
    public void checkClass() {
        constructor();
        log.debug("Checked the class of service '{}': {}", name, settings.className.name());
    }

    /**
     * Builds the service. It is not started.
     *
     * @param resources the resources the service works with, by the name of the port they are bound to
     * @return a new service, named by its name in the configuration
     * @throws org.evochora.util.InvalidConfigurationException if the class is not found or is no {@link IService}; the
     *                                       message names the service and the setting
     * @throws IllegalStateException if the class has no constructor {@code (String, Config, Map)}
     * @throws RuntimeException if the constructor fails, with its failure in the chain of the causes
     */
    public IService build(Map<String, List<IResource>> resources) {
        Constructor<? extends IService> constructor = constructor();
        try {
            return constructor.newInstance(name, settings.settings, resources);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Failed to create an instance of service '" + name + "'", e);
        }
    }

    /** Loads the class of the service and returns the constructor a service has. */
    private Constructor<? extends IService> constructor() {
        Class<? extends IService> type = settings.className.load(IService.class);
        try {
            return type.getConstructor(String.class, Config.class, Map.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Cannot construct the service class " + type.getName(), e);
        }
    }
}
