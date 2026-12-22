package org.evochora.datapipeline.api.resources;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The definition of one resource of the pipeline, read from its entry in a block of resources, and
 * the one place that builds a resource from it.
 * <p>
 * An entry holds {@code className}, the class of the resource, {@code settings}, the block handed to
 * its constructor as it stands, and optionally {@code init}, an initializer that has to run before
 * the class of the resource is loaded, with its own {@code className} and {@code settings}. An entry
 * holds no other key. The service manager reads every entry of its block {@code resources}; a
 * command reads the one entry it names and no other.
 * <p>
 * Building loads the class, checks that it is an {@link IResource} and, where the caller needs
 * one, the interface the caller needs, and calls its constructor {@code (String, Config)} with the
 * name and the settings. Whatever fails is a {@link ResourceBuildException} whose message names the
 * resource by its name. Running the initializer belongs to building and is done here too, through
 * {@link #runInitializer()}: a caller that builds one resource runs it right before building, through
 * {@link #initializeAndBuild(Class)}, and the service manager runs each initializer class once before
 * it builds any resource.
 * <p>
 * <strong>Thread Safety:</strong> immutable; building may be called from any thread.
 *
 * @param name the name of the resource, its key in the block of resources
 * @param className the class of the resource
 * @param settings the settings handed to the constructor of the resource, as they stand
 * @param initializer the initializer of the resource, where its entry declares one
 */
public record ResourceDefinition(String name, String className, Config settings, Optional<Initializer> initializer) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String CLASS_NAME = KEYS.add("className");
    private static final String SETTINGS = KEYS.add("settings");
    private static final String INIT = KEYS.add("init");

    private static final ConfigReader.Keys INIT_KEYS = new ConfigReader.Keys();
    private static final String INIT_CLASS_NAME = INIT_KEYS.add(CLASS_NAME);
    private static final String INIT_SETTINGS = INIT_KEYS.add(SETTINGS);

    /**
     * Reads every entry of a block of resources, in the alphabetical order of their names. An entry
     * set to {@code null} is not there and is left out.
     *
     * @param reader the reader of the block that holds the block of resources
     * @param owner the owner the messages name, the component the block belongs to; the messages of
     *              an entry name it together with the resource
     * @param key the key of the block of resources
     * @return the definitions, in the alphabetical order of the names; empty if the block is empty
     * @throws IllegalArgumentException if the block is missing or {@code null}, or an entry is no
     *                                  block, lacks a setting, holds an unknown one, or its
     *                                  {@code init} does; the message names the owner, the resource
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    public static List<ResourceDefinition> readEntries(ConfigReader reader, String owner, String key) {
        List<ResourceDefinition> definitions = new ArrayList<>();
        Function<String, String> ownerOfEntry = name -> ownerOf(owner, name);
        for (ConfigReader.Entry entry : reader.entries(key, ownerOfEntry, KEYS)) {
            definitions.add(read(entry.name(), entry.reader()));
        }
        return definitions;
    }

    /**
     * Reads the one entry of a block of resources that has the given name, and no other entry of
     * the block.
     *
     * @param reader the reader of the block that holds the block of resources
     * @param owner the owner the messages name, the component the block belongs to; the messages of
     *              the entry name it together with the resource
     * @param key the key of the block of resources
     * @param name the name of the resource
     * @return the definition, or an empty value if the block has no entry of that name or the entry
     *         is {@code null}
     * @throws IllegalArgumentException if the block is missing or {@code null}, or the entry is no
     *                                  block, lacks a setting, holds an unknown one, or its
     *                                  {@code init} does; the message names the owner, the resource
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    public static Optional<ResourceDefinition> readEntry(ConfigReader reader, String owner, String key, String name) {
        return reader.entry(key, name, ownerOf(owner, name), KEYS).map(entry -> read(name, entry));
    }

    /** The owner the messages of an entry name. */
    private static String ownerOf(String owner, String name) {
        return owner + ", resource '" + name + "'";
    }

    /** Reads one entry from the reader of the entry. */
    private static ResourceDefinition read(String name, ConfigReader entry) {
        String className = entry.requiredString(CLASS_NAME);
        Config settings = entry.freeBlock(SETTINGS);
        Optional<Initializer> initializer = Optional.empty();
        if (entry.optionalValue(INIT).isPresent()) {
            ConfigReader init = entry.block(INIT, INIT_KEYS);
            initializer = Optional.of(new Initializer(init.requiredString(INIT_CLASS_NAME), init.freeBlock(INIT_SETTINGS)));
        }
        return new ResourceDefinition(name, className, settings, initializer);
    }

    /**
     * Runs the initializer of the resource, where its entry declares one; otherwise it does
     * nothing. It is run before the class of the resource is loaded: whoever builds a single
     * resource runs it right before {@link #build(Class)}, as {@link #initializeAndBuild(Class)}
     * does, and whoever builds the resources of a pipeline runs each initializer class once before
     * it builds any of them.
     *
     * @throws ResourceBuildException if the class of the initializer cannot be loaded, is no
     *                                {@link IResourceInitializer}, cannot be instantiated, or the
     *                                initializer fails; the message names the resource
     */
    public void runInitializer() {
        if (initializer.isEmpty()) {
            return;
        }
        String initializerClass = initializer.get().className();
        Class<?> type;
        try {
            type = Class.forName(initializerClass);
        } catch (ClassNotFoundException e) {
            throw ResourceBuildException.ofInitializer(name, "class " + initializerClass + " is not found", e);
        }
        if (!IResourceInitializer.class.isAssignableFrom(type)) {
            throw ResourceBuildException.ofInitializer(name,
                "class " + initializerClass + " does not implement " + IResourceInitializer.class.getName(), null);
        }
        IResourceInitializer instance;
        try {
            instance = (IResourceInitializer) type.getDeclaredConstructor().newInstance();
        } catch (InvocationTargetException e) {
            throw ResourceBuildException.ofInitializer(name, messageOf(e.getCause()), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw ResourceBuildException.ofInitializer(name, messageOf(e), e);
        }
        try {
            instance.initialize(initializer.get().settings());
        } catch (RuntimeException e) {
            throw ResourceBuildException.ofInitializer(name, messageOf(e), e);
        }
    }

    /**
     * Runs the initializer of the resource and builds it, for a caller that builds this one
     * resource, such as a command.
     *
     * @param <T> the interface the caller needs
     * @param required the interface the caller needs
     * @return the resource, named by its name in the configuration
     * @throws ResourceBuildException if the initializer cannot be run or the resource cannot be
     *                                built; the message names the resource
     */
    public <T extends IResource> T initializeAndBuild(Class<T> required) {
        runInitializer();
        return build(required);
    }

    /**
     * Tells, without building the resource, whether its class implements the given interface.
     *
     * @param type the interface asked about
     * @return {@code true} if the class of the resource implements it
     * @throws ResourceBuildException if the class cannot be loaded, which is the fault of building
     *                                the resource; the message names the resource
     */
    public boolean implementsInterface(Class<?> type) {
        return type.isAssignableFrom(loadClass());
    }

    /** Loads the class of the resource. */
    private Class<?> loadClass() {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException e) {
            throw ResourceBuildException.ofResource(name, "class " + className + " is not found", e);
        }
    }

    /**
     * Builds the resource, as an {@link IResource}.
     *
     * @return the resource, named by its name in the configuration
     * @throws ResourceBuildException if the class cannot be loaded, is no {@link IResource}, has no
     *                                constructor {@code (String, Config)}, or the constructor fails;
     *                                the message names the resource
     */
    public IResource build() {
        return build(IResource.class);
    }

    /**
     * Builds the resource, for a caller that needs it as a given interface.
     *
     * @param <T> the interface the caller needs
     * @param required the interface the caller needs
     * @return the resource, named by its name in the configuration
     * @throws ResourceBuildException if the class cannot be loaded, is no {@link IResource} or not
     *                                the interface the caller needs, has no constructor
     *                                {@code (String, Config)}, or the constructor fails; the message
     *                                names the resource
     */
    public <T extends IResource> T build(Class<T> required) {
        Class<?> type = loadClass();
        requireInterface(type, IResource.class);
        requireInterface(type, required);
        Constructor<?> constructor;
        try {
            constructor = type.getConstructor(String.class, Config.class);
        } catch (NoSuchMethodException e) {
            throw ResourceBuildException.ofResource(name, "class " + className + " has no constructor (String, Config)", e);
        }
        try {
            return required.cast(constructor.newInstance(name, settings));
        } catch (InvocationTargetException e) {
            throw ResourceBuildException.ofResource(name, messageOf(e.getCause()), e.getCause());
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw ResourceBuildException.ofResource(name, messageOf(e), e);
        }
    }

    /** Checks that the class of the resource implements the given interface. */
    private void requireInterface(Class<?> type, Class<?> required) {
        if (!required.isAssignableFrom(type)) {
            throw ResourceBuildException.ofResource(name, "class " + className + " does not implement " + required.getName(), null);
        }
    }

    /** The message of a failure as one line, or its class where it has no message. */
    private static String messageOf(Throwable failure) {
        String message = failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName();
        return message.replace('\r', ' ').replace('\n', ' ');
    }

    /**
     * The initializer of a resource, which has to run before the class of the resource is loaded,
     * for example to set a system property that a driver reads when it is loaded.
     *
     * @param className the class of the initializer, an {@link IResourceInitializer}
     * @param settings the settings handed to the initializer, as they stand
     */
    public record Initializer(String className, Config settings) {
    }
}
