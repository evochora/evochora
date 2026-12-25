package org.evochora.node.spi;

import java.util.List;

/**
 * The controllers of the HTTP server with the paths they hang under, for a controller that describes
 * the endpoints of the others. The same class may hang under more than one path.
 * <p>
 * The HTTP server hands it to its controllers as one of their {@link ControllerDependencies}.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 *
 * @param routes the controllers, each with its path, in the order the server builds them in;
 *               unmodifiable
 */
public record ControllerRoutes(List<Route> routes) {

    /**
     * One controller of the server.
     *
     * @param controller the class of the controller
     * @param path the path its routes are nested under
     */
    public record Route(Class<? extends IController> controller, String path) {
    }

    /**
     * Creates the list of the controllers from a copy of the given one.
     *
     * @param routes the controllers, each with its path; must not be null
     */
    public ControllerRoutes {
        routes = List.copyOf(routes);
    }
}
