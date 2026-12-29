package org.evochora.node.processes.http;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.util.Map;

import org.evochora.datapipeline.ServiceManager;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;

/**
 * The settings of the {@link HttpServerProcess}: every setting but the resource bindings and the static
 * files is required, a key it does not know is rejected, and a path begins with a slash and is given
 * once among the static files and once among the controllers. The exception names the setting, and the
 * controller where there is one.
 */
@Tag("unit")
class HttpServerProcessSettingsTest {

    @ParameterizedTest
    @ValueSource(strings = {"network", "network.host", "network.port", "network.thread-pool", "network.thread-pool.min-threads",
        "network.thread-pool.max-threads", "network.thread-pool.idle-timeout", "controllers"})
    void requiresEverySettingThatIsNoBlockOfNames(String setting) {
        assertRejected(HttpSettings.with("").withoutPath(setting), "setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"resource-bindings", "static-files"})
    void aBlockOfNamesMayBeMissingButIsABlock(String setting) {
        assertThatCode(() -> build(HttpSettings.with("").withoutPath(setting))).doesNotThrowAnyException();
        assertRejected(HttpSettings.with(setting + " = 5"),
            "setting '" + setting + "' must be a block of named entries, but was 5");
    }

    @Test
    void anUnknownKeyIsRejected() {
        assertRejected(HttpSettings.with("routes {}"),
            "unknown setting 'routes'. Known settings: controllers, network, resource-bindings, static-files");
        assertRejected(HttpSettings.with("network.threadPool {}"),
            "unknown setting 'network.threadPool'. Known settings: host, port, thread-pool");
        assertRejected(HttpSettings.with("network.thread-pool.minThreads = 1"),
            "unknown setting 'network.thread-pool.minThreads'. Known settings: idle-timeout, max-threads, min-threads");
    }

    @Test
    void thePortIsOneAServerCanListenOn() {
        assertAccepted("network.port = 0");
        assertAccepted("network.port = 65535");
        assertRejected(HttpSettings.with("network.port = -1"), "setting 'network.port' must be at least 0, but was -1");
        assertRejected(HttpSettings.with("network.port = 65536"),
            "setting 'network.port' must be at most 65535, but was 65536");
    }

    @Test
    void theLeastNumberOfThreadsIsNotNegative() {
        assertAccepted("network.thread-pool.min-threads = 0");
        assertRejected(HttpSettings.with("network.thread-pool.min-threads = -1"),
            "setting 'network.thread-pool.min-threads' must be at least 0, but was -1");
    }

    @Test
    void theGreatestNumberOfThreadsIsAtLeastOne() {
        assertAccepted("network.thread-pool { min-threads = 0, max-threads = 1 }");
        assertRejected(HttpSettings.with("network.thread-pool { min-threads = 0, max-threads = 0 }"),
            "setting 'network.thread-pool.max-threads' must be at least 1, but was 0");
    }

    @Test
    void theGreatestNumberOfThreadsIsNotSmallerThanTheLeast() {
        assertAccepted("network.thread-pool { min-threads = 5, max-threads = 5 }");
        assertRejected(HttpSettings.with("network.thread-pool { min-threads = 5, max-threads = 4 }"),
            "setting 'network.thread-pool.max-threads' must not be smaller than 'min-threads', but was 4 and 5");
    }

    @Test
    void theIdleTimeoutIsNotNegativeAndFitsAnIntOfMilliseconds() {
        assertAccepted("network.thread-pool.idle-timeout = 0");
        assertAccepted("network.thread-pool.idle-timeout = 2147483647ms");
        assertRejected(HttpSettings.with("network.thread-pool.idle-timeout = -1ms"),
            "setting 'network.thread-pool.idle-timeout' must be at least 0ms, but was -1ms");
        assertRejected(HttpSettings.with("network.thread-pool.idle-timeout = 30d"),
            "setting 'network.thread-pool.idle-timeout' must be at most 2147483647ms, but was 30d");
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

    private static void assertAccepted(String settings) {
        assertThatCode(() -> build(HttpSettings.with(settings))).doesNotThrowAnyException();
    }

    private static HttpServerProcess build(Config settings) {
        return new HttpServerProcess("http", Map.of("service-manager", mock(ServiceManager.class)), settings);
    }

    private static void assertRejected(Config settings, String message) {
        assertThatThrownBy(() -> build(settings))
            .isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }
}
