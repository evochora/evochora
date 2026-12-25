package org.evochora.node.spi;

import java.util.Map;

/**
 * What the HTTP server hands its controllers to work with: one object for each type, such as the
 * service manager, the {@link ControllerRoutes} and the resources that the setting {@code
 * resource-bindings} of the server names. All controllers of a server are handed the same one.
 * <p>
 * <strong>Thread Safety:</strong> immutable; whether an object it holds may be used by several threads
 * is said by the type of that object.
 */
public final class ControllerDependencies {

    private final Map<Class<?>, Object> byType;

    /**
     * Creates the dependencies from a copy of the given map.
     *
     * @param byType the objects by the type a controller asks for each with; each object is an instance
     *               of its type
     */
    public ControllerDependencies(Map<Class<?>, Object> byType) {
        this.byType = Map.copyOf(byType);
    }

    /**
     * Returns the object of a type.
     *
     * @param <T> the type
     * @param type the type the object was entered with
     * @return the object
     * @throws ProcessStartException if there is no object of that type, because {@code resource-bindings}
     *                               does not bind it; the message names the type and not the controller
     */
    public <T> T get(Class<T> type) {
        Object dependency = byType.get(type);
        if (dependency == null) {
            throw new ProcessStartException("needs " + type.getName()
                + ", which setting 'resource-bindings' does not bind to a resource", null);
        }
        return type.cast(dependency);
    }
}
