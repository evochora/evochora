package org.evochora.node.processes.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.evochora.util.TestKeys.keys;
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
import org.evochora.node.spi.ControllerDependencies;
import org.evochora.node.spi.IController;
import org.evochora.node.spi.IServiceProvider;
import org.evochora.node.spi.ProcessStartException;
import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import io.javalin.config.RoutesConfig;

/**
 * Tests that {@link HttpServerProcess} closes the controllers it created once the server has
 * stopped, and that static files or a controller that do not work end the start with a message that
 * names the path of the files or the controller, or, for a cause it does not know, with that cause.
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
         * Constructor the server calls for every controller of this class.
         *
         * @param dependencies Not used
         * @param settings Not used
         */
        public RecordingController(final ControllerDependencies dependencies, final Config settings) {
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
         * @param dependencies Not used
         * @param settings Not used
         */
        public FailingController(final ControllerDependencies dependencies, final Config settings) {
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

    /** A controller that reads one setting when it is built. */
    public static final class SettingsReadingController implements IController {

        /**
         * Constructor the server calls; it requires the setting {@code limit}.
         *
         * @param dependencies Not used
         * @param settings The settings of the controller
         */
        public SettingsReadingController(final ControllerDependencies dependencies, final Config settings) {
            ConfigReader.ofEntry(settings, keys("limit")).requiredInt("limit");
        }

        @Override
        public void registerRoutes(final RoutesConfig routes, final String basePath) {
            // Nothing to serve
        }
    }

    /** A controller that cannot register its routes for a known cause. */
    public static final class RoutelessController implements IController {

        /**
         * Constructor the server calls.
         *
         * @param dependencies Not used
         * @param settings Not used
         */
        public RoutelessController(final ControllerDependencies dependencies, final Config settings) {
            // Nothing to set up
        }

        @Override
        public void registerRoutes(final RoutesConfig routes, final String basePath) {
            throw new ProcessStartException("test-induced known cause", null);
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

    /** The process with the given settings over those that serve nothing, on a free port, and with an analytics store. */
    private static HttpServerProcess processWith(final String settings) throws IOException {
        RecordingController.closed = 0;
        RecordingController.serverRunningAtClose = true;
        RecordingController.port = freePort();
        return new HttpServerProcess("http-test", Map.of("service-manager", serviceManager()), HttpSettings.with(
            "network.port = " + RecordingController.port + "\n"
            + "resource-bindings { \"" + IAnalyticsDataReader.class.getName() + "\" = store }\n"
            + settings));
    }

    private static String controller(final String name, final Class<?> type, final String settings) {
        return "controllers." + name + " { class-name = \"" + type.getName() + "\", path = \"/at/" + name
            + "\", settings { " + settings + " } }\n";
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

    /** The controllers are built in the alphabetical order of their names, so "a" is built before "b". */
    @Test
    void aControllerThatFailsForAnUnknownCauseEndsTheStartWithThatCauseAndTheControllersBuiltBeforeAreClosed()
            throws IOException {
        final HttpServerProcess process = processWith(controller("b", FailingController.class, "")
            + controller("a", RecordingController.class, ""));

        assertThatThrownBy(process::start)
            .isExactlyInstanceOf(IllegalStateException.class).hasMessage("test-induced unknown cause");

        assertThat(RecordingController.closed).as("the controller built before is closed").isEqualTo(1);
        assertThat(acceptsConnections(RecordingController.port)).as("the server is not up").isFalse();
    }

    @Test
    void aControllerWhoseClassCannotBeUsedEndsTheConstructionNamingTheController() {
        assertConstructionEndsWith("controllers.gone { class-name = org.example.Missing, path = /gone, settings {} }",
            "controller 'gone': setting 'class-name' names 'org.example.Missing', which is not found");
        assertConstructionEndsWith(controller("text", String.class, ""),
            "controller 'text': setting 'class-name' names 'java.lang.String', which does not implement " + IController.class.getName());
    }

    @Test
    void aControllerThatEndsTheStartForAKnownCauseIsNamed() throws IOException {
        assertStartEndsWith(processWith(controller("reading", SettingsReadingController.class, "")),
            "controller 'reading': setting 'limit' is missing");
        assertStartEndsWith(processWith(controller("routeless", RoutelessController.class, "")),
            "controller 'routeless': test-induced known cause");
    }

    @Test
    void aControllerWhoseResourceIsNotBoundEndsTheStartNamingTheInterface() {
        final HttpServerProcess process = new HttpServerProcess("http-test", Map.of("service-manager", serviceManager()),
            HttpSettings.with(controller("analytics", AnalyticsController.class,
                "analytics-manifest-cache-ttl-seconds = 30, plugins {}, pages {}, page-order = []")));

        assertStartEndsWith(process, "controller 'analytics': needs " + IAnalyticsDataReader.class.getName()
            + ", which setting 'resource-bindings' does not bind to a resource");
    }

    @Test
    void aControllerWithoutTheConstructorIsAnUnknownCause() throws IOException {
        final HttpServerProcess process = processWith(controller("bare", ControllerWithoutConstructor.class, ""));

        assertThatThrownBy(process::start).isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Cannot construct the controller class " + ControllerWithoutConstructor.class.getName())
            .hasCauseInstanceOf(NoSuchMethodException.class);
    }

    @Test
    void staticFilesWhoseDirectoryIsMissingEndTheStartNamingTheirPath() throws IOException {
        final HttpServerProcess process = processWith("static-files { \"/app\" = \"web/missing\" }");

        assertThatThrownBy(process::start)
            .isExactlyInstanceOf(ProcessStartException.class)
            .hasMessageStartingWith("static files '/app': ")
            .hasMessageContaining("web/missing")
            .message().doesNotContain("\n");
    }

    /** The root is the one path that keeps the slash it ends with, by which the server tells its entry page. */
    @Test
    void theRootOfTheStaticFilesKeepsItsSlash() throws IOException {
        final HttpServerProcess process = processWith("static-files { \"/\" = \"web/missing\" }");

        assertThatThrownBy(process::start)
            .isExactlyInstanceOf(ProcessStartException.class)
            .hasMessageStartingWith("static files '/': ");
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
            super(name, dependencies);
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
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Process 'http': controller 'analytics': analytics plugin 'births': card: "
        + "unknown setting 'colour'\\. Known settings: cards, full-width")
    void aFaultyCardEndsTheStartOfTheNodeWithOneLine() {
        assertNodeDoesNotStartWith("""
            controllers.analytics {
              class-name = "%s"
              path = /analyzer
              settings {
                analytics-manifest-cache-ttl-seconds = 30
                plugins.births { class-name = X, settings {}, card { full-width = true, colour = red } }
                pages.a { title = A, cards = [births] }
                page-order = []
              }
            }
            """.formatted(AnalyticsController.class.getName()));
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Process 'http': controller 'gone': setting 'class-name' names "
        + "'org\\.example\\.Missing', which is not found")
    void aControllerWhoseClassIsNotFoundEndsTheStartOfTheNodeWithOneLine() {
        assertNodeDoesNotStartWith("controllers.gone { class-name = org.example.Missing, path = /gone, settings {} }");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Process 'http': controller 'x': setting 'path' is missing")
    void aControllerWithoutAPathEndsTheStartOfTheNodeWithOneLine() {
        assertNodeDoesNotStartWith("controllers.x { class-name = org.example.Missing, settings {} }");
    }

    private static void assertNodeDoesNotStartWith(final String httpSettings) {
        final Config node = ConfigFactory.parseString("""
            startup-sequence = [pipeline, http]
            processes {
              pipeline { class-name = "%s", settings {} }
              http { class-name = "%s", require { service-manager = pipeline } }
            }
            """.formatted(ServiceManagerStub.class.getName(), HttpServerProcess.class.getName()))
            .withValue("processes.http.settings", HttpSettings.with("resource-bindings { \""
                + IAnalyticsDataReader.class.getName() + "\" = store }\n" + httpSettings).root());

        assertThatThrownBy(() -> new Node(node)).isInstanceOf(NodeStartException.class);
    }

    private static void assertConstructionEndsWith(final String settings, final String message) {
        assertThatThrownBy(() -> processWith(settings)).isExactlyInstanceOf(ProcessStartException.class).hasMessage(message);
    }

    private static void assertStartEndsWith(final HttpServerProcess process, final String message) {
        assertThatThrownBy(process::start).isExactlyInstanceOf(ProcessStartException.class).hasMessage(message);
    }
}
