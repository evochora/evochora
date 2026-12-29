package org.evochora.datapipeline.api.resources;

import com.typesafe.config.Config;

/**
 * What a resource is asked for when a port of a service is bound to it.
 * <p>
 * The required interface says which object the resource builds: a queue builds another one for a
 * service that reads from it than for one that writes to it. The settings belong to the object that is
 * built; the resource does not look into them and hands them on to it.
 *
 * @param serviceName       the name of the service that is bound
 * @param portName          the port of the service
 * @param requiredInterface the interface the service works with at the port
 * @param resourceName      the name of the resource
 * @param settings          the settings of this use of the resource, as they stand; may be empty
 */
public record ResourceContext(
        String serviceName,
        String portName,
        Class<?> requiredInterface,
        String resourceName,
        Config settings
) {
}
