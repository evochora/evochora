package org.evochora.datapipeline;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.services.ServiceBindings;

import com.typesafe.config.ConfigFactory;

/**
 * Builds the {@link ServiceBindings} of a service for a test, the way {@link ServiceManager} does it from
 * the configuration: each port is bound to a resource of the pipeline that has the name of the port.
 */
public final class TestBindings {

    private TestBindings() {
    }

    /**
     * Returns the bindings of a service.
     *
     * @param resources the resource each port is bound to, by the name of the port
     * @return the bindings
     */
    public static ServiceBindings of(Map<String, ? extends IResource> resources) {
        Map<String, Object> block = new HashMap<>();
        resources.keySet().forEach(port -> block.put(port, Map.of("resource", port)));
        return new ServiceBindings("test-service", ConfigFactory.parseMap(block), Map.copyOf(resources), Set.of());
    }
}
