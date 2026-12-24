package org.evochora.datapipeline.api.resources;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The definition of one resource of the pipeline, read from its entry in a block of resources, and
 * the one place that builds a resource from it.
 * <p>
 * An entry holds {@code class-name}, the class of the resource, {@code settings}, the block handed to
 * its constructor as it stands, and optionally {@code init}, an initializer that has to run before
 * the class of the resource is loaded, with its own {@code class-name} and {@code settings}. An entry
 * holds no other key. The service manager reads every entry of its block {@code resources}; a
 * command reads the one entry it names and no other.
 * <p>
 * Building loads the class, checks that it is an {@link IResource} and, where the caller needs
 * one, the interface the caller needs, and calls its constructor {@code (String, Config)} with the
 * name and the settings. What fails there is a {@link ResourceBuildException} whose message names the
 * resource by its name; only a class without that constructor is a defect of the class and an
 * {@link IllegalStateException}. Running the initializer belongs to building and is done here too,
 * through {@link #runInitializer()}: a caller that builds one resource runs it right before building,
 * through {@link #initializeAndBuild(Class)}, and the service manager runs each initializer class
 * once before it builds any resource.
 * <p>
 * <strong>Thread Safety:</strong> immutable; building may be called from any thread.
 *
 * @param name the name of the resource, its key in the block of resources
 * @param className the class of the resource
 * @param settings the settings handed to the constructor of the resource, as they stand
 * @param initializer the initializer of the resource, where its entry declares one
 */
public record ResourceDefinition(String name, ConfigReader.ClassName className, Config settings,
                                 Optional<Initializer> initializer) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String CLASS_NAME = KEYS.add("class-name");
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
     * @param key the key of the block of resources
     * @return the definitions, in the alphabetical order of the names; empty if the block is empty
     * @throws IllegalArgumentException if the block is missing or {@code null}, or an entry is no
     *                                  block, lacks a setting, holds an unknown one or one of the wrong
     *                                  type, or its {@code init} does; the message names the resource
     *                                  and the setting
     */
    public static List<ResourceDefinition> readEntries(ConfigReader reader, String key) {
        List<ResourceDefinition> definitions = new ArrayList<>();
        for (ConfigReader.Entry entry : reader.entries(key, ResourceDefinition::ownerOf, KEYS)) {
            definitions.add(read(entry.name(), entry.reader()));
        }
        return definitions;
    }

    /**
     * Reads the one entry of a block of resources that has the given name, and no other entry of
     * the block.
     *
     * @param reader the reader of the block that holds the block of resources
     * @param key the key of the block of resources
     * @param name the name of the resource
     * @return the definition, or an empty value if the block has no entry of that name or the entry
     *         is {@code null}
     * @throws IllegalArgumentException if the block is missing or {@code null}, or the entry is no
     *                                  block, lacks a setting, holds an unknown one or one of the wrong
     *                                  type, or its {@code init} does; the message names the resource
     *                                  and the setting
     */
    public static Optional<ResourceDefinition> readEntry(ConfigReader reader, String key, String name) {
        return reader.entry(key, name, ownerOf(name), KEYS).map(entry -> read(name, entry));
    }

    /**
     * Returns what the messages call a resource, whether they are about its entry or about building
     * it.
     *
     * @param name the name of the resource, its key in the block of resources
     * @return the kind and the name of the entry
     */
    static String ownerOf(String name) {
        return "Resource '" + name + "'";
    }

    /** Reads one entry from the reader of the entry. */
    private static ResourceDefinition read(String name, ConfigReader entry) {
        ConfigReader.ClassName className = entry.requiredClassName(CLASS_NAME);
        Config settings = entry.freeBlock(SETTINGS);
        Optional<Initializer> initializer = Optional.empty();
        if (entry.optionalValue(INIT).isPresent()) {
            ConfigReader init = entry.block(INIT, INIT_KEYS);
            initializer = Optional.of(new Initializer(init.requiredClassName(INIT_CLASS_NAME), init.freeBlock(INIT_SETTINGS)));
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
     *                                {@link IResourceInitializer}, or the initializer fails; the
     *                                message names the resource
     * @throws IllegalStateException if the class of the initializer has no constructor without
     *                               parameters
     */
    public void runInitializer() {
        if (initializer.isEmpty()) {
            return;
        }
        Class<? extends IResourceInitializer> type = load(initializer.get().className(), IResourceInitializer.class);
        IResourceInitializer instance;
        try {
            instance = type.getDeclaredConstructor().newInstance();
        } catch (InvocationTargetException e) {
            throw ResourceBuildException.ofInitializer(name, messageOf(e.getCause()), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct the initializer " + type.getName(), e);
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
        return type.isAssignableFrom(load(className, Object.class));
    }

    /** Loads a class the entry names; the message for a name that cannot be used is complete. */
    private static <T> Class<? extends T> load(ConfigReader.ClassName className, Class<T> type) {
        try {
            return className.load(type);
        } catch (IllegalArgumentException e) {
            throw ResourceBuildException.ofEntry(e);
        }
    }

    /**
     * Builds the resource, as an {@link IResource}.
     *
     * @return the resource, named by its name in the configuration
     * @throws ResourceBuildException if the class cannot be loaded, is no {@link IResource}, or its
     *                                constructor fails; the message names the resource
     * @throws IllegalStateException if the class has no constructor {@code (String, Config)}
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
     *                                the interface the caller needs, or its constructor fails; the
     *                                message names the resource
     * @throws IllegalStateException if the class has no constructor {@code (String, Config)}
     */
    public <T extends IResource> T build(Class<T> required) {
        Class<? extends IResource> type = load(className, IResource.class);
        if (!required.isAssignableFrom(type)) {
            throw ResourceBuildException.ofResource(name, "does not implement " + required.getSimpleName(), null);
        }
        try {
            return required.cast(type.getConstructor(String.class, Config.class).newInstance(name, settings));
        } catch (InvocationTargetException e) {
            throw ResourceBuildException.ofResource(name, messageOf(e.getCause()), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct the resource class " + type.getName(), e);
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
    public record Initializer(ConfigReader.ClassName className, Config settings) {
    }
}
