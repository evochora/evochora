package org.evochora.node.processes.http;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.Map;

import org.evochora.datapipeline.ServiceManager;
import org.evochora.datapipeline.api.resources.database.IDatabaseReaderProvider;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.node.processes.http.api.pipeline.PipelineController;
import org.evochora.node.processes.http.api.visualizer.EnvironmentController;
import org.evochora.node.processes.http.api.visualizer.VisualizerSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import io.javalin.http.ServiceUnavailableResponse;
import io.restassured.response.ValidatableResponse;

/**
 * Tests that each controller of an {@link HttpServerProcess} answers its failures its own way beside
 * a controller that answers the same exceptions differently: the API of the pipeline and one of the
 * visualizer, whose name sorts behind it, so that it registers its routes last.
 * <p>
 * Integration test: it starts the server on a free port the operating system names.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class HttpServerProcessErrorAnswersTest {

    private final ServiceManager serviceManager = mock(ServiceManager.class);
    private final IDatabaseReaderProvider database = mock(IDatabaseReaderProvider.class);
    private HttpServerProcess process;
    private int port;

    @BeforeEach
    void startServer() throws IOException {
        when(serviceManager.getResource("index", IDatabaseReaderProvider.class)).thenReturn(database);
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        process = new HttpServerProcess("http-test", Map.of("service-manager", serviceManager), HttpSettings.with("""
            network.port = %d
            resource-bindings { "%s" = index }
            controllers {
              pipeline { class-name = "%s", path = /pipeline, settings {} }
              visualizer { class-name = "%s", path = /visualizer, settings %s }
            }
            """.formatted(port, IDatabaseReaderProvider.class.getName(), PipelineController.class.getName(),
                EnvironmentController.class.getName(), VisualizerSettings.ENVIRONMENT.root().render())));
        process.start();
    }

    @AfterEach
    void stopServer() {
        process.stop();
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*\\.PipelineController",
        messagePattern = "Not found handler triggered for request /pipeline/service/gone/status: Service not found: gone")
    void thePipelineAnswersAnUnknownServiceWith404() {
        when(serviceManager.getServiceStatus("gone")).thenThrow(new IllegalArgumentException("Service not found: gone"));

        assertError(given().port(port).get("/pipeline/service/gone/status").then(),
            404, "Not Found", "Service not found: gone").body("$", not(hasKey("reference")));
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*\\.PipelineController",
        messagePattern = "Invalid state transition for request /pipeline/service/busy/start: test-induced state")
    void thePipelineAnswersAnInvalidStateTransitionWith409() {
        doThrow(new IllegalStateException("test-induced state")).when(serviceManager).startService("busy");

        assertError(given().port(port).post("/pipeline/service/busy/start").then(),
            409, "Conflict", "test-induced state").body("$", not(hasKey("reference")));
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, loggerPattern = ".*\\.PipelineController",
        messagePattern = "Unhandled exception for request /pipeline/stop")
    void thePipelineAnswersAnyOtherExceptionWithItsOwn500() {
        doThrow(new UnsupportedOperationException("test-induced defect")).when(serviceManager).stopAll();

        assertError(given().port(port).post("/pipeline/stop").then(),
            500, "Server Error", "An internal server error occurred.").body("$", not(hasKey("reference")));
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, loggerPattern = ".*\\.VisualizerBaseController",
        messagePattern = "Invalid request parameters for /visualizer/abc: .*")
    void theVisualizerAnswersAMalformedParameterWith400() {
        assertError(given().port(port).get("/visualizer/abc").then(),
            400, "Bad Request", "Invalid tick number: abc");
    }

    /** The API of the pipeline answers this exception with 409, the visualizer as any other failure. */
    @Test
    @ExpectLog(level = LogLevel.ERROR, loggerPattern = ".*\\.VisualizerBaseController",
        messagePattern = "Unhandled exception for request /visualizer/1 \\[[0-9a-f]{8}\\]")
    void theVisualizerAnswersAnIllegalStateWithItsOwn500() throws Exception {
        when(database.findLatestRunId()).thenThrow(new IllegalStateException("test-induced defect"));

        assertError(given().port(port).get("/visualizer/1").then(),
            500, "Server Error", "An internal server error occurred").body("reference", matchesPattern("[0-9a-f]{8}"));
    }

    @Test
    void anExceptionThatCarriesItsOwnAnswerIsLeftToJavalin() throws Exception {
        doThrow(new ServiceUnavailableResponse("test-induced answer")).when(serviceManager).stopAll();
        when(database.findLatestRunId()).thenThrow(new ServiceUnavailableResponse("test-induced answer"));

        given().port(port).post("/pipeline/stop").then().statusCode(503).body(equalTo("test-induced answer"));
        given().port(port).get("/visualizer/1").then().statusCode(503).body(equalTo("test-induced answer"));
    }

    private static ValidatableResponse assertError(final ValidatableResponse response, final int status,
                                                   final String error, final String message) {
        return response.statusCode(status)
            .body("status", equalTo(status))
            .body("error", equalTo(error))
            .body("message", equalTo(message));
    }
}
