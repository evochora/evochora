package org.evochora.datapipeline.api.resources;

/**
 * Base interface for all resources in the data pipeline.
 * <p>
 * Resources are components that provide access to external systems, such as
 * message queues, databases, or file storage. This interface serves as a common
 * type for all resource implementations, allowing them to be managed by the
 * ServiceManager.
 * <p>
 * A resource is built from its entry in the configuration by {@link ResourceDefinition}, which
 * calls the constructor {@code (String, Config)}. A resource that cannot be built throws from that
 * constructor, with a message that says what is wrong and does not name the resource:
 * {@link ResourceDefinition} puts {@code Resource '<name>': } before it.
 */
public interface IResource {

    /**
     * The operational state of a resource for a specific usage context.
     */
    enum UsageState {
        /**
         * The resource is functioning normally for this usage type.
         */
        ACTIVE,
        /**
         * The resource is temporarily busy or blocked (e.g., queue full/empty).
         */
        WAITING,
        /**
         * The resource has an error for this usage type.
         */
        FAILED
    }

    /**
     * Returns the current state of the resource for a specific usage context.
     * <p>
     * Different usage types may have different states. For example, a queue might
     * be WAITING for input (empty) but ACTIVE for output (has space).
     *
     * @param usageType The usage type (e.g., "queue-in", "storage-readonly")
     * @return The current UsageState for this usage context
     */
    UsageState getUsageState(String usageType);

    /**
     * Returns the unique name of this resource instance as defined in the configuration.
     *
     * @return The resource name.
     */
    String getResourceName();
}