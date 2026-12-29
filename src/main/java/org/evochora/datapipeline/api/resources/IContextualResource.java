package org.evochora.datapipeline.api.resources;

import java.util.Optional;

/**
 * A resource that builds an object of its implementation for every binding of a service.
 * <p>
 * A service bound to such a resource works with that object and never with the resource behind it. The
 * object measures for the one binding, and holds what belongs to it alone, such as a connection.
 */
public interface IContextualResource extends IResource {

    /**
     * Builds the object for a binding.
     * <p>
     * The object serves exactly the interface the binding requires, not one that offers more. It reads
     * the settings of the binding.
     *
     * @param context the binding
     * @return the object, which has the required interface, or an empty value if this resource does not
     *         offer that interface to a service
     * @throws org.evochora.util.InvalidConfigurationException if the settings of the binding are rejected
     * @throws RuntimeException if the object cannot be built for another cause
     */
    Optional<IWrappedResource> getWrappedResource(ResourceContext context);
}
