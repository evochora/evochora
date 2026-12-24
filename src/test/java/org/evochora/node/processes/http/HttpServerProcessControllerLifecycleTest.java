package org.evochora.node.processes.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Map;

import org.evochora.datapipeline.ServiceManager;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataReader;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.node.Node;
import org.evochora.node.NodeStartException;
import org.evochora.node.processes.AbstractProcess;
import org.evochora.node.processes.http.api.analytics.AnalyticsController;
import org.evochora.node.spi.IController;
import org.evochora.node.spi.IServiceProvider;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.node.spi.ServiceRegistry;
import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import io.javalin.config.RoutesConfig;

/**
 * Tests that {@link HttpServerProcess} closes the controllers it created once the server has
 * stopped, and that a route that does not work ends the start with a message that names the route,
 * or, for a cause it does not know, with that cause.
 * <p>
 * Integration test: it starts the server on a free port the operating system names.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class HttpServerProcessControllerLifecycleTest {

    /**
     * A controller that records whether it was closed and whether the server still accepted
     * connections at that moment. The server creates it by class name, so the record and the port
     * to probe are static; every test resets them.
     */
    public static final class RecordingController implements IController {
        static volatile int closed;
        static volatile boolean serverRunningAtClose;
        static volatile int port;

        /**
         * Constructor the server calls for every controller route.
         *
         * @param registry Not used
         * @param settings Not used
         */
        public RecordingController(final ServiceRegistry registry, final Config settings) {
            // Nothing to set up
        }

        @Override
        public void registerRoutes(final RoutesConfig routes, final String basePath) {
            // Nothing to serve: the controller only records when it is closed
        }

        @Override
        public void close() {
            closed++;
            serverRunningAtClose = acceptsConnections(port);
        }
    }

    /** A controller whose construction fails for a cause the server does not know. */
    public static final class FailingController implements IController {
        /**
         * Constructor the server calls; it always fails.
         *
         * @param registry Not used
         * @param settings Not used
         */
        public FailingController(final ServiceRegistry registry, final Config settings) {
            throw new IllegalStateException("test-induced unknown cause");
        }

        @Override
        public void registerRoutes(final RoutesConfig routes, final String basePath) {
            // Never reached: the constructor fails
        }
    }

    /** A controller without the constructor the server calls. */
    public static final class ControllerWithoutConstructor implements IController {
        @Override
        public void registerRoutes(final RoutesConfig routes, final String basePath) {
            // Never reached: the server cannot build it
        }
    }

    /** A controller that reads one setting when it is built and another when it registers its routes. */
    public static final class SettingsReadingController implements IController {
        private final ConfigReader reader;

        /**
         * Constructor the server calls; it requires the setting {@code limit}.
         *
         * @param registry Not used
         * @param settings The settings of the controller
         */
        public SettingsReadingController(final ServiceRegistry registry, final Config settings) {
            reader = ConfigReader.ofEntryWithoutKeyCheck(settings);
            reader.requiredInt("limit");
        }

        @Override
        public void registerRoutes(final RoutesConfig routes, final String basePath) {
            reader.requiredString("folder");
        }
    }

    private static boolean acceptsConnections(final int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
            return true;
        } catch (final IOException e) {
            return false;
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** A service manager whose resource "store" is an analytics store. */
    private static ServiceManager serviceManager() {
        final ServiceManager serviceManager = mock(ServiceManager.class);
        when(serviceManager.getResource("store", IAnalyticsDataReader.class)).thenReturn(mock(IAnalyticsDataReader.class));
        return serviceManager;
    }

    /** The process with the given routes, on a free port, and with an analytics store. */
    private static HttpServerProcess processWith(final String routes) throws IOException {
        RecordingController.closed = 0;
        RecordingController.serverRunningAtClose = true;
        RecordingController.port = freePort();
        return new HttpServerProcess("http-test", Map.of("serviceManager", serviceManager()), ConfigFactory.parseString(
            "network { host = \"127.0.0.1\", port = " + RecordingController.port + " }\n"
            + "resourceBindings { \"" + IAnalyticsDataReader.class.getName() + "\" = store }\n"
            + "routes {\n" + routes + "\n}"));
    }

    private static String controller(final String path, final Class<?> type, final String settings) {
        return path + " { \"$controller\" { class-name = \"" + type.getName() + "\", settings { " + settings + " } } }\n";
    }

    @Test
    void closesItsControllersOnceAfterTheServerHasStopped() throws IOException {
        final HttpServerProcess process = processWith(controller("test", RecordingController.class, ""));

        process.start();
        assertThat(RecordingController.closed).isZero();
        assertThat(acceptsConnections(RecordingController.port)).as("the server is up").isTrue();

        process.stop();
        assertThat(RecordingController.closed).as("the controller is closed").isEqualTo(1);
        assertThat(RecordingController.serverRunningAtClose).isFalse();

        process.stop();
        assertThat(RecordingController.closed).as("a second stop closes nothing again").isEqualTo(1);
    }

    /** The routes of a block are taken in the alphabetical order of their names, so "a" is built before "b". */
    @Test
    void aControllerThatFailsForAnUnknownCauseEndsTheStartWithThatCauseAndTheControllersBuiltBeforeAreClosed()
            throws IOException {
        final HttpServerProcess process = processWith(controller("a", RecordingController.class, "")
            + controller("b", FailingController.class, ""));

        assertThatThrownBy(process::start)
            .isExactlyInstanceOf(IllegalStateException.class).hasMessage("test-induced unknown cause");

        assertThat(RecordingController.closed).as("the controller built before is closed").isEqualTo(1);
        assertThat(acceptsConnections(RecordingController.port)).as("the server is not up").isFalse();
    }

    @Test
    void aControllerWhoseClassCannotBeUsedEndsTheStartNamingItsRoute() throws IOException {
        assertStartEndsWith(processWith("gone { \"$controller\" { class-name = org.example.Missing } }"),
            "controller '/gone/': setting 'class-name' names 'org.example.Missing', which is not found");
        assertStartEndsWith(processWith(controller("text", String.class, "")),
            "controller '/text/': setting 'class-name' names 'java.lang.String', which does not implement " + IController.class.getName());
        assertStartEndsWith(processWith("nameless { \"$controller\" { settings {} } }"),
            "controller '/nameless/': setting 'class-name' is missing");
        assertStartEndsWith(processWith("odd { \"$controller\" { class-name = java.lang.String, settings = 5 } }"),
            "controller '/odd/': setting 'settings' must be a block, but was 5");
    }

    @Test
    void aFaultOfTheSettingsAControllerReadsEndsTheStartNamingItsRoute() throws IOException {
        assertStartEndsWith(processWith(controller("built", SettingsReadingController.class, "")),
            "controller '/built/': setting 'limit' is missing");
        assertStartEndsWith(processWith(controller("registered", SettingsReadingController.class, "limit = 1")),
            "controller '/registered/': setting 'folder' is missing");
    }

    @Test
    void aControllerWithoutTheConstructorIsAnUnknownCause() throws IOException {
        final HttpServerProcess process = processWith(controller("bare", ControllerWithoutConstructor.class, ""));

        assertThatThrownBy(process::start).isExactlyInstanceOf(IllegalStateException.class)
            .hasCauseInstanceOf(NoSuchMethodException.class);
    }

    @Test
    void aStaticRouteWhoseDirectoryIsMissingEndsTheStartNamingTheRoute() throws IOException {
        final HttpServerProcess process = processWith("app { \"$static\" = \"web/missing\" }");

        assertThatThrownBy(process::start)
            .isExactlyInstanceOf(ProcessStartException.class)
            .hasMessageStartingWith("route '/app': ")
            .hasMessageContaining("web/missing")
            .message().doesNotContain("\n");
    }

    @Test
    void aRouteThatCannotBeReadEndsTheConstructionNamingTheRoute() {
        assertThatThrownBy(() -> processWith("x { \"$controller\" = 5 }"))
            .isExactlyInstanceOf(ProcessStartException.class)
            .hasMessage("route '/x/': setting '\"$controller\"' must be a block, but was 5");
        assertThatThrownBy(() -> processWith("x { \"$static\" = [a] }"))
            .isExactlyInstanceOf(ProcessStartException.class)
            .hasMessage("route '/x/': setting '\"$static\"' must be a string, but was a list");
    }

    /** A process that offers a service manager with an analytics store, in place of the pipeline. */
    public static final class ServiceManagerStub extends AbstractProcess implements IServiceProvider {
        /**
         * Constructor the node calls.
         *
         * @param name The name of the process
         * @param dependencies None
         * @param settings Not used
         */
        public ServiceManagerStub(final String name, final Map<String, Object> dependencies, final Config settings) {
            super(name, dependencies, settings);
        }

        @Override
        public void start() {
            // Nothing to start
        }

        @Override
        public void stop() {
            // Nothing to stop
        }

        @Override
        public Object getExposedService() {
            return serviceManager();
        }
    }

    /** The whole line of the log, as the node writes it: process, controller, card and setting, each named once. */
    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Process 'http': controller '/analyzer/': card of metric 'births': "
        + "unknown setting 'colour'\\. Known settings: cards, full-width, group")
    void aFaultyCardEndsTheStartOfTheNodeWithOneLine() {
        final Config node = ConfigFactory.parseString("""
            startup-sequence = [pipeline, http]
            processes {
              pipeline { class-name = "%s", settings {} }
              http {
                class-name = "%s"
                require { serviceManager = pipeline }
                settings {
                  network { host = "127.0.0.1", port = 0 }
                  resourceBindings { "%s" = store }
                  routes.analyzer."$controller" {
                    class-name = "%s"
                    settings {
                      analyticsManifestCacheTtlSeconds = 30
                      plugins = [{ class-name = X, metric-id = births, settings {}, card { group = A, full-width = true, colour = red } }]
                    }
                  }
                }
              }
            }
            """.formatted(ServiceManagerStub.class.getName(), HttpServerProcess.class.getName(),
                IAnalyticsDataReader.class.getName(), AnalyticsController.class.getName()));

        assertThatThrownBy(() -> new Node(node)).isInstanceOf(NodeStartException.class);
    }

    private static void assertStartEndsWith(final HttpServerProcess process, final String message) {
        assertThatThrownBy(process::start).isExactlyInstanceOf(ProcessStartException.class).hasMessage(message);
    }
}
