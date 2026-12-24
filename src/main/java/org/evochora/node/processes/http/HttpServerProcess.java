package org.evochora.node.processes.http;

import java.lang.reflect.InvocationTargetException;
import java.net.BindException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.evochora.datapipeline.ServiceManager;
import org.evochora.node.processes.AbstractProcess;
import org.evochora.node.spi.IController;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.node.spi.ServiceRegistry;
import org.evochora.util.CauseChain;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigObject;
import com.typesafe.config.ConfigValue;
import com.typesafe.config.ConfigValueType;

import io.javalin.Javalin;
import io.javalin.compression.CompressionStrategy;
import io.javalin.compression.CompressionType;
import io.javalin.compression.Gzip;
import io.javalin.compression.Zstd;
import io.javalin.config.RoutesConfig;
import io.javalin.http.HandlerType;
import io.javalin.http.HttpStatus;
import io.javalin.util.JavalinException;

/**
 * A manageable process that runs a Javalin HTTP server. It dynamically configures its routes
 * by parsing a 'routes' block in its configuration, loading controllers and static file handlers
 * as specified.
 *
 * <p>The controllers get what they work with from a {@link ServiceRegistry} this process fills:
 * the service manager and the resources its {@code resourceBindings} name. A binding that cannot be
 * made ends the start of the node, and so does a route that does not work: a static route whose
 * directory is not found, or a controller that cannot be built.</p>
 *
 * <p>If its port cannot be opened, the process ends the start of the node with a
 * {@link ProcessStartException} that names the port and the reason.</p>
 */
public class HttpServerProcess extends AbstractProcess {
    private static final Logger LOGGER = LoggerFactory.getLogger(HttpServerProcess.class);

    private static final String ROUTES_CONFIG_KEY = "routes";
    // Keys are now quoted to be valid HOCON syntax.
    private static final String CONTROLLER_ACTION_KEY = "\"$controller\"";
    private static final String STATIC_ACTION_KEY = "\"$static\"";
    /**
     * Line announcing the web interface: a green READY badge, a bold label and a green arrow before
     * the bold URL. A space separates the URL from the closing reset, so terminals can link it.
     */
    private static final String WEB_INTERFACE_LINE =
        "\u001B[1;30;42m READY \u001B[0m \u001B[1mWeb interface:\u001B[0m \u001B[1;32m\u25B6\u001B[0m \u001B[1m{} \u001B[0m";

    private final List<RouteDefinition> routeDefinitions = new ArrayList<>();
    private final ServiceRegistry controllerRegistry;
    // OpenAPI-specific: Map of controller class names to their base paths (for documentation only)
    private final Map<String, String> controllerBasePaths = new HashMap<>();
    // Controllers of the running server, closed after it has stopped
    private final List<IController> controllers = new ArrayList<>();
    private Javalin app;

    /**
     * Constructs a new HttpServerProcess.
     *
     * @param processName The name of this process instance from the configuration.
     * @param dependencies Dependencies injected by the Node (expects "serviceManager" from pipeline process).
     * @param settings The configuration for this process, including network settings and routes.
     * @throws ProcessStartException if a binding of {@code resourceBindings} cannot be made: its
     *                               interface is not found, or the service manager has no such
     *                               resource of that type; the message names the
     *                               resource, the interface and the reason
     */
    public HttpServerProcess(final String processName, final Map<String, Object> dependencies, final Config settings) {
        super(processName, dependencies, settings);

        // Extract ServiceManager dependency
        final ServiceManager serviceManager = getDependency("serviceManager", ServiceManager.class);

        // The registry the controllers take the service manager and their resources from
        this.controllerRegistry = new ServiceRegistry();
        this.controllerRegistry.register(ServiceManager.class, serviceManager);
        
        // Generic Resource Injection
        if (settings.hasPath("resourceBindings")) {
            Config bindings = settings.getConfig("resourceBindings");
            for (String interfaceName : bindings.root().keySet()) {
                // Access ConfigValue directly to avoid dot-notation path interpretation
                // Keys with dots (like "org.evochora...") are quoted in HOCON but need
                // to be accessed via root().get() instead of getString() to preserve the key
                String resourceName = bindings.root().get(interfaceName).unwrapped().toString();
                try {
                    Class<?> interfaceClass = Class.forName(interfaceName);
                    // Get resource and cast to interface
                    // Note: This retrieves the RAW resource instance (singleton).
                    // If contextual wrappers are needed, this logic would need to parse usage types.
                    // The analytics store (IAnalyticsDataReader) is bound as the raw resource, without a wrapper.
                    Object resource = serviceManager.getResource(resourceName, interfaceClass);
                    
                    // Register for Controllers
                    this.controllerRegistry.register(interfaceClass, resource);
                    LOGGER.debug("Registered resource binding: {} -> {}", interfaceName, resourceName);
                    
                } catch (ClassNotFoundException e) {
                    throw cannotBind(resourceName, interfaceName, "the interface is not found", e);
                } catch (Exception e) {
                    throw cannotBind(resourceName, interfaceName, e.getMessage(), e);
                }
            }
        }
        
        parseRoutes();
        LOGGER.debug("HttpServerProcess '{}' initialized with ServiceManager dependency.", processName);
    }

    /**
     * Says that a resource binding of this server cannot be made, which ends the start of the node.
     *
     * @param resourceName the resource the binding names
     * @param interfaceName the interface the binding names
     * @param reason why the binding cannot be made
     * @param cause the failure that reported it
     * @return the exception to throw
     */
    private ProcessStartException cannotBind(final String resourceName, final String interfaceName, final String reason,
                                             final Exception cause) {
        return new ProcessStartException("resource '" + resourceName
            + "' cannot be bound to " + interfaceName + ": " + reason, cause);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Starts the HTTP server on its host and port, with the routes of its settings.
     *
     * @throws ProcessStartException if the server cannot bind its port, as when the port is in
     *                               use; the server and the controllers it created are closed
     *                               again, and the message names the port and the reason the
     *                               bind failed with; also if a static route cannot be
     *                               set up or a controller cannot be built for a known cause, where
     *                               the message names the route
     */
    @Override
    public void start() {
        if (app != null) {
            LOGGER.warn("HTTP server is already running.");
            return;
        }

        final String host = settings.getString("network.host");
        final int port = settings.getInt("network.port");

        try {
            app = createServer();
        } catch (final RuntimeException | Error e) {
            // A route that does not work ends the start: the controllers built before it are closed
            closeControllers();
            throw e;
        }

        try {
            app.start(host, port);
        } catch (final RuntimeException e) {
            final BindException portFailure = CauseChain.find(e, BindException.class);
            if (portFailure == null) {
                throw e;
            }
            stop();
            throw new ProcessStartException("cannot open port " + port + ": " + portFailure.getMessage(), e);
        }
        if (servesRootPage()) {
            LOGGER.debug("HTTP server started on {}:{}", host, port);
            LOGGER.info(WEB_INTERFACE_LINE, webInterfaceUrl(host, port));
        } else {
            LOGGER.info("HTTP server started on {}:{}", host, port);
        }
    }

    /**
     * Creates the server with its thread pool, its static files and its controllers, not yet
     * started.
     *
     * @return the server
     * @throws ProcessStartException if a static route cannot be set up or a controller cannot be
     *                               built for a known cause; the message names the route
     */
    private Javalin createServer() {
        return JavalinFactory.create(config -> {
            config.startup.showJavalinBanner = false;

            // Compression runs on the machine that simulates. zstd costs a fraction of gzip's CPU
            // for a slightly larger answer, so it is preferred; a client without zstd gets gzip.
            final CompressionStrategy compression = new CompressionStrategy(null, new Gzip(), new Zstd());
            compression.setPreferredCompressors(List.of(CompressionType.ZSTD, CompressionType.GZIP));
            config.http.compressionStrategy = compression;
            
            config.requestLogger.http((ctx, ms) -> {
                if (LOGGER.isDebugEnabled()) {
                    LOGGER.debug("Request: {} {} (completed in {} ms)", ctx.method(), ctx.path(), ms);
                }
            });

            // An Error a handler throws gets a line in the log: Javalin answers it with status 500
            // and reports it only to its own logger
            config.router.handlerWrapper(endpoint -> ctx -> {
                try {
                    endpoint.handler.handle(ctx);
                } catch (Error e) {
                    RequestFailure.log(LOGGER, "Unhandled error", ctx.path(), null, e);
                    throw e;
                }
            });

            // Configure custom thread pool with named threads for better monitoring
            final int minThreads = settings.hasPath("network.threadPool.minThreads")
                ? settings.getInt("network.threadPool.minThreads")
                : 8;
            final int maxThreads = settings.hasPath("network.threadPool.maxThreads")
                ? settings.getInt("network.threadPool.maxThreads")
                : 200;
            final int idleTimeout = settings.hasPath("network.threadPool.idleTimeoutMs")
                ? settings.getInt("network.threadPool.idleTimeoutMs")
                : 60000;

            final QueuedThreadPool threadPool = new QueuedThreadPool(
                maxThreads,
                minThreads,
                idleTimeout
            );
            threadPool.setName(processName);
            config.jetty.threadPool = threadPool;

            LOGGER.debug("Configured thread pool '{}' with {} min threads, {} max threads, {} ms idle timeout",
                threadPool.getName(), minThreads, maxThreads, idleTimeout);

            // Configure static file routes from the parsed definitions
            for (final RouteDefinition def : routeDefinitions) {
                if (def.type == RouteType.STATIC) {
                    try {
                        final String classpathDir = def.configValue.unwrapped().toString();
                        LOGGER.debug("Configuring static files from classpath '{}' at URL path '{}'", classpathDir, def.basePath);
                        config.staticFiles.add(staticFiles -> {
                            staticFiles.hostedPath = def.basePath;
                            staticFiles.directory = classpathDir;
                            staticFiles.location = io.javalin.http.staticfiles.Location.CLASSPATH;
                        });
                        if (!"/".equals(def.basePath)) {
                            redirectEntryToDirectory(config.routes, def.basePath);
                        }
                    } catch (final JavalinException e) {
                        throw new ProcessStartException("route '" + def.basePath + "': " + e.getMessage(), e);
                    }
                }
            }

            // The net for an exception no controller has a handler for: its cause is unknown, so
            // it is logged with its stack trace. A controller that registers a handler of its own
            // for Exception takes its place.
            config.routes.exception(Exception.class, (e, ctx) -> {
                RequestFailure.log(LOGGER, "Unhandled exception", ctx.path(), null, e);
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR).result("An internal server error occurred");
            });
            registerControllers(config.routes);
        });
    }

    /**
     * Tells whether a static page is served at the root path, which is the entry page for users.
     *
     * @return true if a static route is configured for {@code /}
     */
    private boolean servesRootPage() {
        return routeDefinitions.stream()
            .anyMatch(def -> def.type == RouteType.STATIC && "/".equals(def.basePath));
    }

    /**
     * Builds the URL under which a user reaches the root page of this server.
     * <p>
     * A wildcard bind address listens on every interface but cannot be opened in a browser, so it
     * is shown as {@code localhost}; any other host is shown as configured.
     *
     * @param host the configured bind address
     * @param port the configured port
     * @return the URL of the root page, ending with a slash
     */
    static String webInterfaceUrl(final String host, final int port) {
        final boolean wildcard = "0.0.0.0".equals(host) || "::".equals(host) || "[::]".equals(host);
        return "http://" + (wildcard ? "localhost" : host) + ":" + port + "/";
    }

    @Override
    public void stop() {
        if (app != null) {
            app.stop();
            app = null;
            closeControllers();
            LOGGER.debug("HTTP server stopped.");
        }
    }

    /**
     * Closes every controller of the stopped server, the one created last first. A controller
     * that fails to close does not keep the others from closing.
     */
    private void closeControllers() {
        for (int i = controllers.size() - 1; i >= 0; i--) {
            final IController controller = controllers.get(i);
            try {
                controller.close();
            } catch (final RuntimeException e) {
                LOGGER.warn("Failed to close controller '{}'", controller.getClass().getName(), e);
            }
        }
        controllers.clear();
    }

    private void parseRoutes() {
        if (!settings.hasPath(ROUTES_CONFIG_KEY)) {
            LOGGER.warn("No '{}' block found in http-server configuration. No routes will be served.", ROUTES_CONFIG_KEY);
            return;
        }
        final Config routesConfig = settings.getConfig(ROUTES_CONFIG_KEY);
        try {
            parseConfigLevel(routesConfig.root(), "/");
        } catch (final InvalidConfigurationException | IllegalArgumentException e) {
            throw new ProcessStartException(e.getMessage(), e);
        }
    }

    /**
     * Collects the routes of one level of the block {@code routes} and of the levels below it, in
     * the alphabetical order of their names, so that the order in which the routes are registered
     * follows from the names alone.
     *
     * @throws InvalidConfigurationException if a controller is no block or a static directory no
     *                                       string; the message names the route
     */
    private void parseConfigLevel(final ConfigObject configObject, final String currentPath) {
        final ConfigReader route = ConfigReader.namedWithoutKeyCheck("route '" + currentPath + "'", configObject.toConfig());
        for (final String key : new TreeSet<>(configObject.keySet())) {
            final ConfigValue value = configObject.get(key);

            // Check for the unquoted key for parsing, as Typesafe Config unnquotes it.
            if (key.equals(CONTROLLER_ACTION_KEY.replace("\"", ""))) {
                route.freeBlock(CONTROLLER_ACTION_KEY);
                routeDefinitions.add(new RouteDefinition(currentPath, RouteType.CONTROLLER, value));
            } else if (key.equals(STATIC_ACTION_KEY.replace("\"", ""))) {
                route.requiredString(STATIC_ACTION_KEY);
                final String staticBasePath = currentPath.endsWith("/") && currentPath.length() > 1
                    ? currentPath.substring(0, currentPath.length() - 1)
                    : currentPath;
                routeDefinitions.add(new RouteDefinition(staticBasePath, RouteType.STATIC, value));
            } else {
                if (value.valueType() == ConfigValueType.OBJECT) {
                    final String nextPath = (currentPath + key + "/").replaceAll("//", "/");
                    parseConfigLevel((ConfigObject) value, nextPath);
                }
            }
        }
    }

    /**
     * Redirects the entry path of a static route to the same path with a trailing slash.
     * <p>
     * A page served at {@code /x} loads its files through relative paths, which a browser
     * resolves against {@code /} instead of {@code /x/}; only under {@code /x/} do they reach the
     * page's files. A request for exactly {@code /x} is therefore answered with a redirect to
     * {@code /x/} that keeps the query string.
     * <p>
     * The redirect is a before-handler that compares the path exactly, not a GET route: the
     * router ignores trailing slashes, so a GET route on {@code /x} would also take
     * {@code /x/} and hide the page. Only GET and HEAD are redirected, the only methods static
     * files answer; any other method keeps the answer it gets without the redirect.
     *
     * @param routes   the routes of the server being configured
     * @param basePath the URL path of the static route, without a trailing slash
     */
    private static void redirectEntryToDirectory(final RoutesConfig routes, final String basePath) {
        routes.before(basePath, ctx -> {
            final boolean readsFile = ctx.method() == HandlerType.GET || ctx.method() == HandlerType.HEAD;
            if (readsFile && basePath.equals(ctx.path())) {
                final String query = ctx.queryString();
                ctx.redirect(basePath + "/" + (query == null ? "" : "?" + query), HttpStatus.FOUND);
            }
        });
    }

    private void registerControllers(final RoutesConfig routes) {
        // OpenAPI-specific: Collect controller basePaths for OpenAPI documentation (non-operational)
        // This is an exception to the plugin pattern, required for OpenAPI documentation generation.
        collectControllerBasePathsForOpenApi();
        
        // Register all controllers
        for (final RouteDefinition def : routeDefinitions) {
            if (def.type == RouteType.CONTROLLER) {
                registerController(def, routes);
            }
        }
    }

    /**
     * Builds a controller and registers its routes.
     *
     * @throws ProcessStartException if the controller cannot be built for a known cause: its class is
     *                               not found or is no controller, or it rejects its settings
     */
    private void registerController(final RouteDefinition def, final RoutesConfig routes) {
        final ConfigReader.ClassName named = classNameOf(def);
        final String className = named.name();
        final Class<? extends IController> controllerClass;
        Config controllerSettings;
        try {
            controllerSettings = readerOf(def).optionalFreeBlock("settings").orElse(ConfigFactory.empty());
            controllerClass = named.load(IController.class);
        } catch (final InvalidConfigurationException | IllegalArgumentException e) {
            throw new ProcessStartException(e.getMessage(), e);
        }

        // OpenAPI-specific: Inject basePaths into OpenApiController settings (non-operational)
        // This is an exception to the plugin pattern, required for OpenAPI documentation generation.
        if (className.equals("org.evochora.node.processes.http.api.OpenApiController")) {
            controllerSettings = injectBasePathsIntoOpenApiControllerSettings(controllerSettings);
        }

        LOGGER.debug("Registering controller '{}' at base path '{}'", className, def.basePath);

        try {
            final IController controller = controllerClass.getConstructor(ServiceRegistry.class, Config.class)
                .newInstance(controllerRegistry, controllerSettings);
            controllers.add(controller);

            controller.registerRoutes(routes, def.basePath);
        } catch (final InvalidConfigurationException | IllegalArgumentException | ConfigException e) {
            throw cannotBuild(def, e.getMessage(), e);
        } catch (final InvocationTargetException e) {
            final Throwable cause = e.getCause();
            if (cause instanceof InvalidConfigurationException || cause instanceof IllegalArgumentException
                    || cause instanceof ConfigException) {
                throw cannotBuild(def, cause.getMessage(), cause);
            }
            if (cause instanceof RuntimeException unknown) {
                throw unknown;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Cannot construct the controller class " + className, cause);
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct the controller class " + className, e);
        }
    }

    /** What the messages call a controller. */
    private static String ownerOf(final RouteDefinition def) {
        return "controller '" + def.basePath + "'";
    }

    private static ConfigReader readerOf(final RouteDefinition def) {
        return ConfigReader.namedWithoutKeyCheck(ownerOf(def), ((ConfigObject) def.configValue).toConfig());
    }

    /**
     * Reads the name of the class of a controller, without loading it.
     *
     * @throws ProcessStartException if the setting is missing or no string; the message names the
     *                               controller
     */
    private static ConfigReader.ClassName classNameOf(final RouteDefinition def) {
        try {
            return readerOf(def).requiredClassName("class-name");
        } catch (final InvalidConfigurationException | IllegalArgumentException e) {
            throw new ProcessStartException(e.getMessage(), e);
        }
    }

    /** Says that a controller cannot be built for a known cause, which ends the start of the node. */
    private static ProcessStartException cannotBuild(final RouteDefinition def, final String reason, final Throwable cause) {
        return new ProcessStartException(ownerOf(def) + ": " + reason, cause);
    }

    /**
     * Collects controller base paths for OpenAPI documentation generation.
     * <p>
     * This is a non-operational method used only for OpenAPI documentation.
     * It scans all controller route definitions and extracts their base paths
     * to be injected into the OpenApiController later.
     * <p>
     * <strong>Note:</strong> This is an exception to the plugin pattern, where controllers
     * are normally agnostic of each other. This exception is acceptable because OpenAPI
     * documentation is a cross-cutting concern that needs knowledge of all routes.
     */
    private void collectControllerBasePathsForOpenApi() {
        for (final RouteDefinition def : routeDefinitions) {
            if (def.type == RouteType.CONTROLLER) {
                controllerBasePaths.put(classNameOf(def).name(), def.basePath);
            }
        }
    }

    /**
     * Injects controller base paths into OpenApiController settings.
     * <p>
     * This is a non-operational method used only for OpenAPI documentation.
     * It creates a Config object containing all collected base paths and merges
     * it with the existing controller settings. The base paths are stored under
     * a "basePaths" key to avoid issues with dots in class names.
     * <p>
     * <strong>Note:</strong> This is an exception to the plugin pattern, where controllers
     * are normally agnostic of each other. This exception is acceptable because OpenAPI
     * documentation is a cross-cutting concern that needs knowledge of all routes.
     *
     * @param controllerSettings The existing controller settings (may be empty)
     * @return A new Config object with basePaths injected, merged with existing settings
     */
    private Config injectBasePathsIntoOpenApiControllerSettings(final Config controllerSettings) {
        // Create a new config with basePaths added under a "basePaths" key
        // We use a nested structure to avoid issues with dots in class names
        final Map<String, Object> basePathsMap = new HashMap<>();
        for (final Map.Entry<String, String> entry : controllerBasePaths.entrySet()) {
            // Store class names with dots as-is - ConfigFactory.parseMap handles them correctly
            basePathsMap.put(entry.getKey(), entry.getValue());
        }
        final Map<String, Object> wrapperMap = new HashMap<>();
        wrapperMap.put("basePaths", basePathsMap);
        final Config basePathsConfig = ConfigFactory.parseMap(wrapperMap);
        
        LOGGER.debug("Injected {} basePaths into OpenApiController settings", controllerBasePaths.size());
        if (LOGGER.isDebugEnabled()) {
            for (final Map.Entry<String, String> entry : controllerBasePaths.entrySet()) {
                LOGGER.debug("  {} -> {}", entry.getKey(), entry.getValue());
            }
        }
        
        return basePathsConfig.withFallback(controllerSettings);
    }

    private enum RouteType {
        CONTROLLER, STATIC
    }

    private static class RouteDefinition {
        private final String basePath;
        private final RouteType type;
        private final ConfigValue configValue;

        RouteDefinition(final String basePath, final RouteType type, final ConfigValue configValue) {
            this.basePath = Objects.requireNonNull(basePath);
            this.type = Objects.requireNonNull(type);
            this.configValue = Objects.requireNonNull(configValue);
        }
    }
}