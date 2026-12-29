package org.evochora.datapipeline.api.resources;

import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The definition of one resource of the pipeline, its name and its {@link Settings}, and the one
 * place that builds a resource from them.
 * <p>
 * The definition reads no configuration: that is the task of its {@link Settings}. Building loads
 * the class the settings name, checks that it is an {@link IResource} and the interface the caller
 * needs, and calls its constructor {@code (String, Config)} with the name and the settings handed on
 * to it. What fails there is a {@link ResourceBuildException} whose message names the resource by its
 * name; only a class without that constructor is a defect of the class and an {@link
 * IllegalStateException}.
 * <p>
 * <strong>The initializer runs first.</strong> The initializer of a resource runs once in the process,
 * before the class of the resource is loaded. This class remembers for the process which initializer
 * classes have run, and no resource class is loaded other than here, so that the rule holds for
 * every way to build a resource, however many calls the building is spread over:
 * <ul>
 *   <li>{@link #build(Class, Class[])} builds this one resource, which must have the interfaces the
 *       caller needs,</li>
 *   <li>{@link #buildAll(List, Map)} builds the resources of a list, and
 *       {@link #buildAll(List, Map, Class, Class[])} those among them whose class has the interfaces
 *       the caller asks for.</li>
 * </ul>
 * Whoever has a resource built closes it; nothing is closed here.
 * <p>
 * <strong>Thread Safety:</strong> immutable; building may be called from any thread. Initializers run
 * one at a time, and a thread that needs one another thread is running waits for it to end.
 */
public final class ResourceDefinition {

    /**
     * The settings of a resource, read from its entry in a block of resources.
     * <p>
     * An entry holds {@code class-name}, the class of the resource, and optionally {@code settings}, the
     * block handed to its constructor as it stands, and {@code init}, its {@link Initializer}. An entry
     * holds no other key. The service manager reads every entry of its block {@code resources}; a
     * command reads the one entry it names and no other.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    public static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String CLASS_NAME = KEYS.add("class-name");
        private static final String SETTINGS = KEYS.add("settings");
        private static final String INIT = KEYS.add("init");

        /** The class of the resource. */
        private final ConfigReader.ClassName className;

        /** The settings handed to the constructor of the resource, as they stand; empty where the entry has none. */
        private final Config settings;

        /** The initializer of the resource, where its entry declares one. */
        private final Optional<Initializer> initializer;

        private Settings(ConfigReader reader) {
            className = reader.requiredClassName(CLASS_NAME);
            settings = reader.optional(SETTINGS, reader::freeBlock).orElse(ConfigFactory.empty());
            initializer = reader.optionalValue(INIT)
                .map(_ -> new Initializer(reader.block(INIT, Initializer.KEYS)));
        }

        /**
         * Reads every entry of a block of resources. An entry set to {@code null} is not there and is
         * left out.
         *
         * @param reader the reader of the block that holds the block of resources
         * @param key the key of the block of resources
         * @return the settings of the resources by the name of the resource, in the alphabetical order
         *         of the names, unmodifiable; empty if the block is empty
         * @throws InvalidConfigurationException if the block is missing or {@code null}, or an entry is
         *                                       no block, lacks a setting, holds an unknown one or one
         *                                       of the wrong type, or its {@code init} does; the
         *                                       message names the resource and the setting
         */
        public static Map<String, Settings> readAll(ConfigReader reader, String key) {
            Map<String, Settings> settings = new LinkedHashMap<>();
            for (ConfigReader.Entry entry : reader.entries(key, Settings::ownerOf, KEYS)) {
                settings.put(entry.name(), new Settings(entry.reader()));
            }
            return Collections.unmodifiableMap(settings);
        }

        /**
         * Reads the one entry of a block of resources that has the given name, and no other entry of
         * the block.
         *
         * @param reader the reader of the block that holds the block of resources
         * @param key the key of the block of resources
         * @param name the name of the resource
         * @return the settings of the resource, or an empty value if the block has no entry of that
         *         name or the entry is {@code null}
         * @throws InvalidConfigurationException if the block is missing or {@code null}, or the entry
         *                                       is no block, lacks a setting, holds an unknown one or
         *                                       one of the wrong type, or its {@code init} does; the
         *                                       message names the resource and the setting
         */
        public static Optional<Settings> read(ConfigReader reader, String key, String name) {
            return reader.entry(key, name, ownerOf(name), KEYS).map(Settings::new);
        }

        /**
         * Returns what the messages call a resource, whether they are about its entry or about
         * building it.
         *
         * @param name the name of the resource, its key in the block of resources
         * @return the kind and the name of the entry
         */
        static String ownerOf(String name) {
            return "Resource '" + name + "'";
        }

        /**
         * The initializer of a resource, which has to run before the class of the resource is loaded,
         * for example to set a system property that a driver reads when it is loaded. Its block holds
         * {@code class-name}, optionally {@code settings}, and no other key.
         */
        private static final class Initializer {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String CLASS_NAME = KEYS.add("class-name");
            private static final String SETTINGS = KEYS.add("settings");

            /** The class of the initializer, an {@link IResourceInitializer}. */
            private final ConfigReader.ClassName className;

            /** The settings handed to the initializer, as they stand; empty where the entry has none. */
            private final Config settings;

            private Initializer(ConfigReader reader) {
                className = reader.requiredClassName(CLASS_NAME);
                settings = reader.optional(SETTINGS, reader::freeBlock).orElse(ConfigFactory.empty());
            }
        }
    }

    private static final Logger log = LoggerFactory.getLogger(ResourceDefinition.class);

    /** The initializer classes that have run in this process; guarded by itself, also while one runs. */
    private static final Set<Class<? extends IResourceInitializer>> INITIALIZERS_RUN = new HashSet<>();

    private final String name;
    private final Settings settings;

    /**
     * Creates the definition of a resource.
     *
     * @param name the name of the resource, its key in the block of resources
     * @param settings the settings of the resource, read from its entry
     */
    public ResourceDefinition(String name, Settings settings) {
        this.name = name;
        this.settings = settings;
    }

    /**
     * Returns the name of the resource.
     *
     * @return the name, the key of the resource in the block of resources
     */
    public String name() {
        return name;
    }

    /**
     * Builds the resource, for a caller that needs this one resource with given interfaces. Its
     * initializer runs before, where it has one that has not run yet.
     *
     * @param <T> the interface the resource is returned as
     * @param required the interface the resource is returned as
     * @param further the other interfaces the class of the resource must have; may be none
     * @return the resource, named by its name in the configuration
     * @throws ResourceBuildException if the initializer cannot be loaded or fails, or the class of the
     *                                resource cannot be loaded, is no {@link IResource} or lacks one of
     *                                the interfaces, or its constructor fails; the message names the
     *                                resource, and the first interface that is missing
     * @throws IllegalStateException if the class of the resource has no constructor {@code (String,
     *                               Config)}, or the class of the initializer none without parameters
     */
    public <T extends IResource> T build(Class<T> required, Class<?>... further) {
        Class<? extends IResource> type = loadClass();
        Optional<Class<?>> missing = firstMissing(type, required, further);
        if (missing.isPresent()) {
            throw ResourceBuildException.ofResource(name, "does not implement " + missing.get().getSimpleName(), null);
        }
        return construct(type, required);
    }

    /**
     * Builds every resource of the list, as {@link #buildAll(List, Map, Class, Class[])} does for
     * {@link IResource}, which every resource is.
     *
     * @param definitions the definitions of the resources
     * @param into takes each resource by its name, as soon as it is built
     * @throws ResourceBuildException if an initializer cannot be loaded or fails, or the class of a
     *                                resource cannot be loaded or is no {@link IResource}, or its
     *                                constructor fails; the message names the resource
     * @throws IllegalStateException if the class of a resource has no constructor {@code (String,
     *                               Config)}, or the class of an initializer none without parameters
     */
    public static void buildAll(List<ResourceDefinition> definitions, Map<String, IResource> into) {
        buildAll(definitions, into, IResource.class);
    }

    /**
     * Builds the resources of the list whose class has every one of the given interfaces, one after
     * the other in the order of the list, and passes over the others. The initializer of a resource,
     * of one passed over too, runs before its class is loaded, where it has one that has not run yet.
     * <p>
     * It ends at the first failure. The resources built before it are in {@code into}, and the caller
     * closes them; the ones after it are not built.
     *
     * @param <T> the interface the resources are built as
     * @param definitions the definitions of the resources
     * @param into takes each resource by its name, as soon as it is built
     * @param required the interface the resources are built as
     * @param further the other interfaces the class of a resource must have; may be none
     * @throws ResourceBuildException if an initializer cannot be loaded or fails, or the class of a
     *                                resource cannot be loaded or is no {@link IResource}, or its
     *                                constructor fails; the message names the resource
     * @throws IllegalStateException if the class of a resource has no constructor {@code (String,
     *                               Config)}, or the class of an initializer none without parameters
     */
    public static <T extends IResource> void buildAll(List<ResourceDefinition> definitions, Map<String, T> into,
                                                      Class<T> required, Class<?>... further) {
        log.debug("\u001B[34m========== Resource Initialization ==========\u001B[0m");
        for (ResourceDefinition definition : definitions) {
            Class<? extends IResource> type = definition.loadClass();
            if (firstMissing(type, required, further).isEmpty()) {
                into.put(definition.name, definition.construct(type, required));
                log.debug("Instantiated resource '{}' of type {}", definition.name, type.getName());
            }
        }
    }

    /** The first of the interfaces a class does not have, or an empty value if it has them all. */
    private static Optional<Class<?>> firstMissing(Class<?> type, Class<?> required, Class<?>... further) {
        return Stream.concat(Stream.of(required), Arrays.stream(further))
            .filter(needed -> !needed.isAssignableFrom(type))
            .findFirst();
    }

    /** Loads the class of the resource, after its initializer has run. */
    private Class<? extends IResource> loadClass() {
        settings.initializer.ifPresent(this::runOnce);
        return load(settings.className, IResource.class);
    }

    /** Runs the initializer, unless its class has run in this process; one that fails has not run. */
    private void runOnce(Settings.Initializer initializer) {
        Class<? extends IResourceInitializer> type = load(initializer.className, IResourceInitializer.class);
        synchronized (INITIALIZERS_RUN) {
            if (!INITIALIZERS_RUN.contains(type)) {
                run(type, initializer.settings);
                INITIALIZERS_RUN.add(type);
            }
        }
    }

    private void run(Class<? extends IResourceInitializer> type, Config initializerSettings) {
        log.debug("Running resource initializer: {}", type.getName());
        IResourceInitializer instance;
        try {
            instance = type.getDeclaredConstructor().newInstance();
        } catch (InvocationTargetException e) {
            throw ResourceBuildException.ofInitializer(name, messageOf(e.getCause()), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct the initializer " + type.getName(), e);
        }
        try {
            instance.initialize(initializerSettings);
        } catch (RuntimeException e) {
            throw ResourceBuildException.ofInitializer(name, messageOf(e), e);
        }
    }

    /** Builds the resource, whose initializer has run, from its class, which has the interface. */
    private <T extends IResource> T construct(Class<? extends IResource> type, Class<T> required) {
        try {
            return required.cast(type.getConstructor(String.class, Config.class).newInstance(name, settings.settings));
        } catch (InvocationTargetException e) {
            throw ResourceBuildException.ofResource(name, messageOf(e.getCause()), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct the resource class " + type.getName(), e);
        }
    }

    /** Loads a class the entry names; the message for a name that cannot be used is complete. */
    private static <T> Class<? extends T> load(ConfigReader.ClassName className, Class<T> type) {
        try {
            return className.load(type);
        } catch (InvalidConfigurationException e) {
            throw ResourceBuildException.ofEntry(e);
        }
    }

    /** The message of a failure as one line, or its class where it has no message. */
    private static String messageOf(Throwable failure) {
        String message = failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName();
        return message.replace('\r', ' ').replace('\n', ' ');
    }
}
