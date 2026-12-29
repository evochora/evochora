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
     * The operational state of a resource, or of the object it built for one binding.
     */
    enum UsageState {
        /**
         * The resource is functioning normally.
         */
        ACTIVE,
        /**
         * The resource is temporarily busy or blocked (e.g., queue full/empty).
         */
        WAITING,
        /**
         * The resource has an error.
         */
        FAILED
    }

    /**
     * Returns the current state.
     * <p>
     * The object a resource built for a binding answers for the use it was built for: with the same
     * queue, one that reads may be WAITING because the queue is empty while one that writes is ACTIVE. A
     * resource answers for the whole of it.
     *
     * @return the current state
     */
    UsageState getUsageState();

    /**
     * Returns the unique name of this resource instance as defined in the configuration.
     *
     * @return The resource name.
     */
    String getResourceName();
}