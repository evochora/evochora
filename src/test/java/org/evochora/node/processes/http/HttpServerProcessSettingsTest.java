package org.evochora.node.processes.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.util.Map;

import org.evochora.datapipeline.ServiceManager;
import org.evochora.node.spi.ControllerDefinition;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;

/**
 * The settings of the {@link HttpServerProcess}: every setting is required, a key it does not know is
 * rejected, and a path begins with a slash and is given once among the static files and once among the
 * controllers. The exception names the setting, and the controller where there is one.
 */
@Tag("unit")
class HttpServerProcessSettingsTest {

    @Test
    void readsEverySetting() {
        HttpServerProcess.Settings settings = read("""
            network { host = example, port = 81, thread-pool { min-threads = 1, max-threads = 2, idle-timeout-ms = 3 } }
            resource-bindings { "a.Reader" = database, "a.Gone" = null }
            static-files { "/" = web/root, "/pages/" = web/pages, "/gone" = null }
            controllers {
              ticks { class-name = a.Ticks, path = /api/ticks, settings {} }
              runs { class-name = a.Runs, path = /api/runs, settings {} }
            }
            """);

        assertThat(settings.host).isEqualTo("example");
        assertThat(settings.port).isEqualTo(81);
        assertThat(settings.minThreads).isEqualTo(1);
        assertThat(settings.maxThreads).isEqualTo(2);
        assertThat(settings.idleTimeoutMs).isEqualTo(3);
        assertThat(settings.resourceBindings).isEqualTo(Map.of("a.Reader", "database"));
        assertThat(settings.staticFiles).isEqualTo(Map.of("/", "web/root", "/pages", "web/pages"));
        assertThat(settings.controllers).extracting(ControllerDefinition::name).containsExactly("runs", "ticks");
    }

    @ParameterizedTest
    @ValueSource(strings = {"network", "network.host", "network.port", "network.thread-pool", "network.thread-pool.min-threads",
        "network.thread-pool.max-threads", "network.thread-pool.idle-timeout-ms", "resource-bindings", "static-files",
        "controllers"})
    void requiresEverySetting(String setting) {
        assertRejected(HttpSettings.with("").withoutPath(setting), "setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownKeyIsRejected() {
        assertRejected(HttpSettings.with("routes {}"),
            "unknown setting 'routes'. Known settings: controllers, network, resource-bindings, static-files");
        assertRejected(HttpSettings.with("network.threadPool {}"),
            "unknown setting 'network.threadPool'. Known settings: host, port, thread-pool");
        assertRejected(HttpSettings.with("network.thread-pool.minThreads = 1"),
            "unknown setting 'network.thread-pool.minThreads'. Known settings: idle-timeout-ms, max-threads, min-threads");
    }

    @Test
    void thePortIsOneAServerCanListenOn() {
        assertThat(read("network.port = 0").port).isZero();
        assertThat(read("network.port = 65535").port).isEqualTo(65535);
        assertRejected(HttpSettings.with("network.port = -1"), "setting 'network.port' must be at least 0, but was -1");
        assertRejected(HttpSettings.with("network.port = 65536"),
            "setting 'network.port' must be at most 65535, but was 65536");
    }

    @Test
    void theLeastNumberOfThreadsIsNotNegative() {
        assertThat(read("network.thread-pool.min-threads = 0").minThreads).isZero();
        assertRejected(HttpSettings.with("network.thread-pool.min-threads = -1"),
            "setting 'network.thread-pool.min-threads' must be at least 0, but was -1");
    }

    @Test
    void theGreatestNumberOfThreadsIsAtLeastOne() {
        assertThat(read("network.thread-pool { min-threads = 0, max-threads = 1 }").maxThreads).isEqualTo(1);
        assertRejected(HttpSettings.with("network.thread-pool { min-threads = 0, max-threads = 0 }"),
            "setting 'network.thread-pool.max-threads' must be at least 1, but was 0");
    }

    @Test
    void theGreatestNumberOfThreadsIsNotSmallerThanTheLeast() {
        assertThat(read("network.thread-pool { min-threads = 5, max-threads = 5 }").maxThreads).isEqualTo(5);
        assertRejected(HttpSettings.with("network.thread-pool { min-threads = 5, max-threads = 4 }"),
            "setting 'network.thread-pool.max-threads' must not be smaller than 'min-threads', but was 4 and 5");
    }

    @Test
    void theIdleTimeoutHasNoBound() {
        assertThat(read("network.thread-pool.idle-timeout-ms = -1").idleTimeoutMs).isEqualTo(-1);
    }

    @Test
    void aPathOfStaticFilesBeginsWithASlashAndStandsThereOnce() {
        assertRejected(HttpSettings.with("static-files { app = web/app }"),
            "setting 'static-files.app' must have a path that begins with '/' as its key");
        assertRejected(HttpSettings.with("static-files { \"/app\" = web/app, \"/app/\" = web/other }"),
            "setting 'static-files.\"/app/\"' names the path '/app' a second time");
        assertRejected(HttpSettings.with("static-files { \"/app\" = [a] }"),
            "setting 'static-files.\"/app\"' must be a string, but was a list");
    }

    @Test
    void thePathOfAControllerBeginsWithASlashAndNoOtherControllerHasIt() {
        assertRejected(HttpSettings.with("controllers.a { class-name = a.A, path = api, settings {} }"),
            "controller 'a': setting 'path' must begin with '/', but was api");
        assertRejected(HttpSettings.with("""
            controllers.a { class-name = a.A, path = /api, settings {} }
            controllers.b { class-name = a.B, path = /api/, settings {} }
            """), "setting 'controllers.b.path' must differ from the path of controller 'a', but was /api/");
    }

    private static HttpServerProcess.Settings read(String settings) {
        return new HttpServerProcess.Settings(ConfigReader.ofEntryWithoutKeyCheck(HttpSettings.with(settings)));
    }

    private static void assertRejected(Config settings, String message) {
        assertThatThrownBy(() -> new HttpServerProcess("http", Map.of("service-manager", mock(ServiceManager.class)), settings))
            .isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }
}
