package org.evochora.node.processes.http;

import java.net.BindException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.evochora.datapipeline.ServiceManager;
import org.evochora.node.processes.AbstractProcess;
import org.evochora.node.spi.ControllerDefinition;
import org.evochora.node.spi.ControllerDependencies;
import org.evochora.node.spi.ControllerRoutes;
import org.evochora.node.spi.IController;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.util.CauseChain;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigUtil;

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
 * A manageable process that runs a Javalin HTTP server. It serves the static files and the
 * controllers its settings name, each under the path they give it.
 *
 * <p>The controllers get what they work with as {@link ControllerDependencies}, which this process
 * builds before the first of them: the service manager, the resources its {@code resource-bindings}
 * name, and the {@link ControllerRoutes}, which say what hangs under which path. The controllers are
 * built and register their routes in the alphabetical order of their names. A controller answers its
 * failures in its own routes and registers no handler for an exception with the server, where it would
 * hold for the routes of every controller.</p>
 *
 * <p>A binding that cannot be made ends the start of the node, and so do static files whose
 * directory is not found and a controller that cannot be built.</p>
 *
 * <p>If its port cannot be opened, the process ends the start of the node with a
 * {@link ProcessStartException} that names the port and the reason.</p>
 */
public class HttpServerProcess extends AbstractProcess {

    /**
     * The settings of an {@link HttpServerProcess}, read from its {@code settings} block. Every
     * setting but {@code resource-bindings} and {@code static-files} is required; the shipped values
     * stand in {@code reference.conf}.
     * <p>
     * The keys of {@code resource-bindings} are the types the controllers ask for, those of {@code
     * static-files} the paths under which files are served, and those of {@code controllers} the names
     * the user gives the controllers. An entry of one of these blocks that is set to {@code null} is
     * not there, and without {@code resource-bindings} or {@code static-files} there is no entry of
     * the block.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String NETWORK = KEYS.add("network");
        private static final String RESOURCE_BINDINGS = KEYS.add("resource-bindings");
        private static final String STATIC_FILES = KEYS.add("static-files");
        private static final String CONTROLLERS = KEYS.add("controllers");

        private static final ConfigReader.Keys NETWORK_KEYS = new ConfigReader.Keys();
        private static final String HOST = NETWORK_KEYS.add("host");
        private static final String PORT = NETWORK_KEYS.add("port");
        private static final String THREAD_POOL = NETWORK_KEYS.add("thread-pool");

        private static final ConfigReader.Keys THREAD_POOL_KEYS = new ConfigReader.Keys();
        private static final String MIN_THREADS = THREAD_POOL_KEYS.add("min-threads");
        private static final String MAX_THREADS = THREAD_POOL_KEYS.add("max-threads");
        private static final String IDLE_TIMEOUT = THREAD_POOL_KEYS.add("idle-timeout");

        /** The greatest number a port can have. */
        private static final int GREATEST_PORT = 65535;

        /** The address the server listens on. */
        private final String host;

        /** The port the server listens on; with 0 the server takes any free one. */
        private final int port;

        /** The threads the server keeps when it has nothing to do. */
        private final int minThreads;

        /** The threads the server has at most; no fewer than {@link #minThreads}. */
        private final int maxThreads;

        /**
         * The milliseconds after which a thread beyond {@link #minThreads} that has nothing to do ends;
         * with 0 or less no such thread ends.
         */
        private final long idleTimeoutMs;

        /** The names of the resources by the name of the interface a controller asks for each with. */
        private final Map<String, String> resourceBindings;

        /**
         * The directories of the class path files are served from, by the path they are served under,
         * in the alphabetical order of the paths; no path but the root ends with a slash.
         */
        private final Map<String, String> staticFiles;

        /** The controllers in the alphabetical order of their names. */
        private final List<ControllerDefinition> controllers;

        /**
         * Reads the settings of the server.
         *
         * @param reader the reader of the {@code settings} block of the process
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or, in a
         *                                       nested block, unknown, if the port or a number of threads
         *                                       is out of its range or {@code max-threads} is smaller
         *                                       than {@code min-threads}, if a path of {@code static-files}
         *                                       or of a controller does not begin with a slash, or if
         *                                       {@code static-files} holds a path twice or two
         *                                       controllers have the same; paths that differ only in a
         *                                       slash at the end are the same. The message names the
         *                                       setting, and the controller where there is one
         */
        private Settings(final ConfigReader reader) {
            final ConfigReader network = reader.block(NETWORK, NETWORK_KEYS);
            final ConfigReader threadPool = network.block(THREAD_POOL, THREAD_POOL_KEYS);
            host = network.requiredString(HOST);
            port = network.requiredInt(PORT, 0, GREATEST_PORT);
            minThreads = threadPool.requiredInt(MIN_THREADS, 0);
            maxThreads = threadPool.requiredInt(MAX_THREADS, 1);
            if (maxThreads < minThreads) {
                throw threadPool.invalid(MAX_THREADS, "must not be smaller than '" + MIN_THREADS + "', but was "
                    + maxThreads + " and " + minThreads);
            }
            idleTimeoutMs = threadPool.requiredDuration(IDLE_TIMEOUT, 0, Integer.MAX_VALUE);
            resourceBindings = readResourceBindings(reader);
            staticFiles = readStaticFiles(reader);
            controllers = readControllers(reader);
        }

        private static Map<String, String> readResourceBindings(final ConfigReader reader) {
            final Map<String, String> bindings = new LinkedHashMap<>();
            for (final String interfaceName : reader.optionalEntryNames(RESOURCE_BINDINGS).orElse(List.of())) {
                bindings.put(interfaceName, reader.requiredString(ConfigUtil.joinPath(RESOURCE_BINDINGS, interfaceName)));
            }
            return Collections.unmodifiableMap(bindings);
        }

        private static Map<String, String> readStaticFiles(final ConfigReader reader) {
            final Map<String, String> directories = new LinkedHashMap<>();
            for (final String key : reader.optionalEntryNames(STATIC_FILES).orElse(List.of())) {
                final String setting = ConfigUtil.joinPath(STATIC_FILES, key);
                if (!key.startsWith("/")) {
                    throw reader.invalid(setting, "must have a path that begins with '/' as its key");
                }
                final String path = withoutSlashAtTheEnd(key);
                if (directories.putIfAbsent(path, reader.requiredString(setting)) != null) {
                    throw reader.invalid(setting, "names the path '" + path + "' a second time");
                }
            }
            return Collections.unmodifiableMap(directories);
        }

        private static List<ControllerDefinition> readControllers(final ConfigReader reader) {
            final List<ControllerDefinition> definitions = new ArrayList<>();
            final Map<String, String> nameByPath = new HashMap<>();
            ControllerDefinition.Settings.readAll(reader, CONTROLLERS).forEach((name, settings) -> {
                final ControllerDefinition definition = new ControllerDefinition(name, settings);
                final String earlier = nameByPath.putIfAbsent(withoutSlashAtTheEnd(definition.path()), name);
                if (earlier != null) {
                    throw reader.invalid(ControllerDefinition.Settings.pathSettingOf(CONTROLLERS, name), "must differ from the path of "
                        + ControllerDefinition.Settings.ownerOf(earlier) + ", but was " + definition.path());
                }
                definitions.add(definition);
            });
            return List.copyOf(definitions);
        }

        private static String withoutSlashAtTheEnd(final String path) {
            return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(HttpServerProcess.class);

    /**
     * Line announcing the web interface: a green READY badge, a bold label and a green arrow before
     * the bold URL. A space separates the URL from the closing reset, so terminals can link it.
     */
    private static final String WEB_INTERFACE_LINE =
        "\u001B[1;30;42m READY \u001B[0m \u001B[1mWeb interface:\u001B[0m \u001B[1;32m\u25B6\u001B[0m \u001B[1m{} \u001B[0m";

    /** The settings of this process, read when it is built. */
    private final Settings serverSettings;
    /** What the controllers work with, the same for all of them. */
    private final ControllerDependencies controllerDependencies;
    // Controllers of the running server, closed after it has stopped
    private final List<IController> controllers = new ArrayList<>();
    private Javalin app;

    /**
     * Constructs a new HttpServerProcess.
     *
     * @param processName The name of this process instance from the configuration.
     * @param dependencies Dependencies injected by the Node (expects "service-manager" from pipeline process).
     * @param settings The configuration for this process, as {@link Settings} reads it.
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or of the wrong type, or a
     *                                       path breaks a rule {@link Settings} describes; the message
     *                                       names the setting, and the controller where there is one
     * @throws ProcessStartException if a binding of {@code resource-bindings} cannot be made: its
     *                               interface is not found, or the service manager has no such
     *                               resource of that type; the message names the
     *                               resource, the interface and the reason. Also if the class of a
     *                               controller is not found or is no controller; the message names the
     *                               controller and the setting
     */
    public HttpServerProcess(final String processName, final Map<String, Object> dependencies, final Config settings) {
        super(processName, dependencies);
        this.serverSettings = new Settings(ConfigReader.ofEntry(settings, Settings.KEYS));
        this.controllerDependencies = dependenciesOfTheControllers(getDependency("service-manager", ServiceManager.class));
        LOGGER.debug("HttpServerProcess '{}' initialized with ServiceManager dependency.", processName);
    }

    /**
     * Collects what the controllers work with: the service manager, the paths of the controllers and
     * the resources the settings bind.
     *
     * @throws ProcessStartException if a resource cannot be bound or the class of a controller cannot be
     *                               used
     */
    private ControllerDependencies dependenciesOfTheControllers(final ServiceManager serviceManager) {
        final Map<Class<?>, Object> byType = new HashMap<>();
        byType.put(ServiceManager.class, serviceManager);
        byType.put(ControllerRoutes.class, controllerRoutes());
        serverSettings.resourceBindings.forEach((interfaceName, resourceName) -> {
            try {
                final Class<?> interfaceClass = Class.forName(interfaceName);
                // The resource itself, without the object it hands a service for a binding
                byType.put(interfaceClass, serviceManager.getResource(resourceName, interfaceClass));
                LOGGER.debug("Bound resource: {} -> {}", interfaceName, resourceName);
            } catch (final ClassNotFoundException e) {
                throw cannotBind(resourceName, interfaceName, "the interface is not found", e);
            } catch (final IllegalArgumentException e) {
                throw cannotBind(resourceName, interfaceName, e.getMessage(), e);
            }
        });
        return new ControllerDependencies(byType);
    }

    private ControllerRoutes controllerRoutes() {
        final List<ControllerRoutes.Route> routes = new ArrayList<>();
        for (final ControllerDefinition definition : serverSettings.controllers) {
            try {
                routes.add(new ControllerRoutes.Route(definition.type(), definition.path()));
            } catch (final ProcessStartException e) {
                throw withItsController(definition, e);
            }
        }
        return new ControllerRoutes(routes);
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
     *                               bind failed with; also if static files cannot be
     *                               set up, where the message names their path, or a controller
     *                               cannot be built for a known cause, where it names the controller
     * @throws IllegalStateException if the class of a controller lacks the constructor the server
     *                               calls, or that constructor throws an {@link Error} or a checked
     *                               exception; any other exception of the controller goes through
     */
    @Override
    public void start() {
        if (app != null) {
            LOGGER.warn("HTTP server is already running.");
            return;
        }

        final String host = serverSettings.host;
        final int port = serverSettings.port;

        try {
            app = createServer();
        } catch (final RuntimeException | Error e) {
            // A controller that cannot be built ends the start: the controllers built before it are closed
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
     * @throws ProcessStartException if static files cannot be set up or a controller cannot be
     *                               built for a known cause; the message names the path of the files
     *                               or the controller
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
            final QueuedThreadPool threadPool = new QueuedThreadPool(
                serverSettings.maxThreads,
                serverSettings.minThreads,
                (int) serverSettings.idleTimeoutMs
            );
            threadPool.setName(processName);
            config.jetty.threadPool = threadPool;

            LOGGER.debug("Configured thread pool '{}' with {} min threads, {} max threads, {} ms idle timeout",
                threadPool.getName(), serverSettings.minThreads, serverSettings.maxThreads, serverSettings.idleTimeoutMs);

            serverSettings.staticFiles.forEach((path, directory) -> {
                LOGGER.debug("Configuring static files from classpath '{}' at URL path '{}'", directory, path);
                try {
                    config.staticFiles.add(staticFiles -> {
                        staticFiles.hostedPath = path;
                        staticFiles.directory = directory;
                        staticFiles.location = io.javalin.http.staticfiles.Location.CLASSPATH;
                    });
                } catch (final JavalinException e) {
                    throw new ProcessStartException("static files '" + path + "': " + e.getMessage(), e);
                }
                if (!"/".equals(path)) {
                    redirectEntryToDirectory(config.routes, path);
                }
            });

            // The net for an exception no controller answers: its cause is unknown, so it is
            // logged with its stack trace.
            config.routes.exception(Exception.class, (e, ctx) -> {
                RequestFailure.log(LOGGER, "Unhandled exception", ctx.path(), null, e);
                ctx.status(HttpStatus.INTERNAL_SERVER_ERROR).result("An internal server error occurred");
            });
            for (final ControllerDefinition definition : serverSettings.controllers) {
                registerController(definition, config.routes);
            }
        });
    }

    /**
     * Tells whether a static page is served at the root path, which is the entry page for users.
     *
     * @return true if {@code static-files} names a directory for {@code /}
     */
    private boolean servesRootPage() {
        return serverSettings.staticFiles.containsKey("/");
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

    /**
     * Redirects the entry path of static files to the same path with a trailing slash.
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
     * @param basePath the URL path of the static files, without a trailing slash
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

    /**
     * Builds a controller and registers its routes.
     *
     * @throws ProcessStartException if the controller cannot be built for a known cause; the message
     *                               names the controller
     */
    private void registerController(final ControllerDefinition definition, final RoutesConfig routes) {
        LOGGER.debug("Registering controller '{}' at path '{}'", definition.name(), definition.path());
        try {
            final IController controller = definition.build(controllerDependencies);
            controllers.add(controller);
            controller.registerRoutes(routes, definition.path());
        } catch (final ProcessStartException e) {
            throw withItsController(definition, e);
        }
    }

    /**
     * Returns the end of the start for a known cause in a controller, with a message that names the
     * controller. The controller is a part of this process, so the message still lacks the process,
     * which the node puts before it.
     */
    private static ProcessStartException withItsController(final ControllerDefinition definition,
                                                           final ProcessStartException cause) {
        final String owner = cause.namesEntry() ? "" : ControllerDefinition.Settings.ownerOf(definition.name()) + ": ";
        return new ProcessStartException(owner + cause.getMessage(), cause);
    }
}
