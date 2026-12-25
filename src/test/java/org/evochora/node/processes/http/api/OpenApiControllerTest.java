package org.evochora.node.processes.http.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.evochora.BuildInfo;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.node.processes.http.JavalinFactory;
import org.evochora.node.processes.http.api.visualizer.EnvironmentController;
import org.evochora.node.processes.http.api.visualizer.SimulationController;
import org.evochora.node.spi.ControllerDependencies;
import org.evochora.node.spi.ControllerRoutes;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.typesafe.config.ConfigFactory;

import io.javalin.Javalin;
import io.javalin.testtools.JavalinTest;

/**
 * Tests that the served OpenAPI specification names the API and the build serving it, which the
 * generated file leaves empty, and that it shows the endpoints of a controller under the path the
 * controller hangs under.
 */
@Tag("unit")
class OpenApiControllerTest {

    /**
     * Served without the other controllers, the paths of the specification find no base path, and
     * the controller warns about each; that is the setup of this test, not what it checks.
     */
    @Test
    @AllowLog(level = LogLevel.WARN, messagePattern = "OpenAPI: .*")
    void theSpecificationCarriesTitleVersionAndRevision() {
        final OpenApiController controller = new OpenApiController(servedControllers(), ConfigFactory.empty());
        final Javalin app = JavalinFactory.create(config -> controller.registerRoutes(config.routes, "/api-docs"));

        JavalinTest.test(app, (server, client) -> {
            final var response = client.get("/api-docs/openapi.json");
            assertThat(response.code()).isEqualTo(200);
            final JsonObject info = JsonParser.parseString(response.body().string()).getAsJsonObject()
                .getAsJsonObject("info");
            assertThat(info.get("title").getAsString()).isEqualTo("Evochora API");
            assertThat(info.get("version").getAsString())
                .isEqualTo(BuildInfo.version().orElse("revision " + BuildInfo.revision())).isNotBlank();
            assertThat(info.get("description").getAsString()).contains(BuildInfo.revision());
        });
    }

    /**
     * The endpoints of a controller appear under the path the controller hangs under, whatever that path is. The
     * endpoints of the controllers that are not served find no path, and the controller warns about each.
     */
    @Test
    @AllowLog(level = LogLevel.WARN, messagePattern = "OpenAPI: No basePath found for path: .*")
    void theEndpointsOfAControllerStandUnderThePathItHangsUnder() {
        final OpenApiController controller = new OpenApiController(servedControllers(
            new ControllerRoutes.Route(SimulationController.class, "/a/sim"),
            new ControllerRoutes.Route(EnvironmentController.class, "/b/env")), ConfigFactory.empty());
        final Javalin app = JavalinFactory.create(config -> controller.registerRoutes(config.routes, "/docs"));

        JavalinTest.test(app, (server, client) -> {
            final JsonObject paths = JsonParser.parseString(client.get("/docs/openapi.json").body().string())
                .getAsJsonObject().getAsJsonObject("paths");
            assertThat(paths.keySet()).filteredOn(path -> path.startsWith("/a/") || path.startsWith("/b/"))
                .containsExactlyInAnyOrder("/a/sim/metadata", "/b/env/ticks", "/b/env/{tick}",
                    "/b/env/{tick}/organism/{organismId}");
            assertThat(summaryOf(paths, "/a/sim/metadata")).isEqualTo("Get simulation metadata");
            assertThat(summaryOf(paths, "/b/env/{tick}")).isEqualTo("Get environment data at a specific tick");
        });
    }

    @Test
    void aControllerWithoutSettingsRejectsEveryKey() {
        assertThatThrownBy(() -> new OpenApiController(servedControllers(), ConfigFactory.parseString("basePaths {}")))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("unknown setting 'basePaths'. Known settings: none");
    }

    private static ControllerDependencies servedControllers(final ControllerRoutes.Route... routes) {
        return new ControllerDependencies(Map.of(ControllerRoutes.class, new ControllerRoutes(List.of(routes))));
    }

    private static String summaryOf(final JsonObject paths, final String path) {
        return paths.getAsJsonObject(path).getAsJsonObject("get").get("summary").getAsString();
    }
}
