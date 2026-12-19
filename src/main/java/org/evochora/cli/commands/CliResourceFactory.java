package org.evochora.cli.commands;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigUtil;
import org.evochora.datapipeline.api.resources.IResource;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.List;

/**
 * A factory for creating data pipeline resources from configuration within the CLI.
 * This allows CLI commands to use the same resources as the main data pipeline
 * without being hardcoded to specific implementations like FileSystemStorageResource.
 */
public class CliResourceFactory {

    /**
     * Tells whether the definitions of the resources of the pipeline, as a command holds them in its
     * option {@code resources}, define a resource of the given name.
     *
     * @param name      The name of the resource.
     * @param resources The definitions of the resources, keyed by their names.
     * @return {@code true} if a resource of that name is defined.
     */
    public static boolean isDefined(String name, Config resources) {
        return resources.hasPath(ConfigUtil.quoteString(name));
    }

    /**
     * Describes a name that the definitions of the resources of the pipeline do not define, with the
     * names they do define.
     *
     * @param name      The name that is not defined.
     * @param resources The definitions of the resources, keyed by their names.
     * @return The description, as a sentence.
     */
    public static String unknownResource(String name, Config resources) {
        List<String> configured = resources.root().keySet().stream().sorted().toList();
        return "Resource '" + name + "' is not configured in the option resources of the command; configured: "
            + (configured.isEmpty() ? "none" : String.join(", ", configured)) + ".";
    }

    /**
     * Creates the resource of the given name from the definitions of the resources of the
     * pipeline, as a command holds them in its option {@code resources}.
     *
     * @param name              The name of the resource among the definitions.
     * @param resourceInterface The interface the resource is expected to implement.
     * @param resources         The definitions of the resources, keyed by their names.
     * @param <T>               The type of the resource interface.
     * @return An instantiated and configured resource.
     * @throws IllegalArgumentException if no resource of that name is defined; the message names it.
     * @throws RuntimeException if the resource cannot be created.
     */
    public static <T extends IResource> T createNamed(String name, Class<T> resourceInterface, Config resources) {
        if (!isDefined(name, resources)) {
            throw new IllegalArgumentException(unknownResource(name, resources));
        }
        return create(name, resourceInterface, resources.getConfig(ConfigUtil.quoteString(name)));
    }

    /**
     * Creates a resource instance from its configuration.
     *
     * @param name               A logical name for the resource instance (for logging).
     * @param resourceInterface The interface the resource is expected to implement.
     * @param config             The configuration block for the resource, containing 'className' and 'options'.
     * @param <T>                The type of the resource interface.
     * @return An instantiated and configured resource.
     * @throws RuntimeException if the resource cannot be created.
     */
    @SuppressWarnings("unchecked")
    public static <T extends IResource> T create(String name, Class<T> resourceInterface, Config config) {
        if (!config.hasPath("className")) {
            throw new IllegalArgumentException("Resource configuration is missing 'className' property.");
        }
        String className = config.getString("className");
        Config options = config.hasPath("options") ? config.getConfig("options") : com.typesafe.config.ConfigFactory.empty();

        try {
            Class<?> resourceClass = Class.forName(className);
            if (!resourceInterface.isAssignableFrom(resourceClass)) {
                throw new ClassCastException(String.format("Class %s does not implement the required interface %s", className, resourceInterface.getName()));
            }

            Constructor<?> constructor = resourceClass.getConstructor(String.class, Config.class);
            return (T) constructor.newInstance(name, options);

        } catch (Exception e) {
            // The commands print only this message, so it carries the message of the resource's own
            // failure, found under the wrapper of the reflective call
            Throwable failure = e instanceof InvocationTargetException ? e.getCause() : e;
            throw new RuntimeException("Failed to create resource '" + name + "' with class " + className + ": "
                + (failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName()), e);
        }
    }
}
