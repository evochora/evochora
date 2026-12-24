package org.evochora.datapipeline.api.resources;

import org.evochora.util.InvalidConfigurationException;

/**
 * A resource that cannot be built from its {@link ResourceDefinition}: its initializer cannot be
 * run, or its class cannot be loaded, is not the resource the caller needs, or its constructor
 * fails.
 * <p>
 * The message is complete and names the resource by its name in the configuration:
 * {@code Resource '<name>': <what failed>}, or for the initializer
 * {@code Resource '<name>': initializer: <what failed>}. A resource that cannot be built only throws,
 * so this message is all that reports it; whoever builds the resource writes it once. The failure
 * is carried as the cause.
 */
public class ResourceBuildException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private ResourceBuildException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Creates the failure to build a resource whose entry names a class that cannot be used.
     *
     * @param fault the fault of the entry, whose message is complete and names the resource
     * @return the failure
     */
    static ResourceBuildException ofEntry(InvalidConfigurationException fault) {
        return new ResourceBuildException(fault.getMessage(), fault);
    }

    /**
     * Creates the failure to build the named resource.
     *
     * @param resourceName the name of the resource in the configuration
     * @param failure what failed, as one line
     * @param cause the exception that ended the building, or {@code null} where a check of the
     *              definition failed without one
     * @return the failure
     */
    static ResourceBuildException ofResource(String resourceName, String failure, Throwable cause) {
        return new ResourceBuildException(ResourceDefinition.Settings.ownerOf(resourceName) + ": " + failure, cause);
    }

    /**
     * Creates the failure to run the initializer of the named resource.
     *
     * @param resourceName the name of the resource in the configuration
     * @param failure what failed, as one line
     * @param cause the exception that ended the run, or {@code null} where a check of the
     *              initializer failed without one
     * @return the failure
     */
    static ResourceBuildException ofInitializer(String resourceName, String failure, Throwable cause) {
        return ofResource(resourceName, "initializer: " + failure, cause);
    }
}
