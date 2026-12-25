package org.evochora.node.spi;

import io.javalin.config.RoutesConfig;

/**
 * A marker interface for all API controllers. It ensures that every controller
 * provides a method to register its routes while the Javalin application is configured.
 * <p>
 * The HTTP server builds a controller from its entry in the configuration through the constructor
 * {@code (ControllerDependencies, Config)}, which {@link ControllerDefinition} calls. A controller that
 * cannot be built or cannot register its routes for a known cause throws a {@link ProcessStartException}
 * from that constructor or from {@link #registerRoutes(RoutesConfig, String)}, with a message that says
 * what is wrong and does not name the controller: the server puts {@code controller '<name>': } before
 * it, and the start of the node ends. An {@link org.evochora.util.InvalidConfigurationException} of the
 * constructor, with which {@link org.evochora.util.ConfigReader} reports a fault of the settings, is a
 * known cause as well.
 * <p>
 * A controller answers the failures of its requests itself, in its own routes, and registers no handler
 * for an exception with the server, where it would hold for the routes of every controller.
 */
public interface IController {

    /**
     * Registers all HTTP routes for this controller while the Javalin application is configured,
     * before the server starts.
     *
     * @param routes   The routes of the Javalin application to register this controller's routes with.
     * @param basePath The path under which the controller's routes are nested, as the setting
     *                 {@code path} of the controller gives it: it begins with a slash and has one at
     *                 the end only where the setting has.
     */
    void registerRoutes(RoutesConfig routes, String basePath);

    /**
     * Releases what the controller holds beyond the lifetime of a request, such as threads or
     * caches. Called once, after the HTTP server has stopped and before the resources the
     * controller reads from are closed, so no request is running any more.
     * <p>
     * The default holds nothing and does nothing.
     */
    default void close() {
    }
}
