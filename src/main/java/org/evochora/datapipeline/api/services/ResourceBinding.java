package org.evochora.datapipeline.api.services;

import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.ResourceContext;

/**
 * The binding of one port of a service, as {@link ServiceBindings} made it.
 *
 * @param context  the binding as it was asked of the resource: the service, the port, the interface and
 *                 the resource
 * @param resource the object the service works with: the one the resource built for this binding, or
 *                 the resource
 */
public record ResourceBinding(
    ResourceContext context,
    IResource resource
) {
}
