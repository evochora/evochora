package org.evochora.node.processes.http.api.visualizer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.util.Map;
import java.util.function.BiFunction;

import org.evochora.datapipeline.api.resources.database.IDatabaseReaderProvider;
import org.evochora.node.spi.ControllerDependencies;
import org.evochora.node.spi.IController;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The settings of the controllers of the visualizer: every setting is required, those of each endpoint
 * under {@code http-cache} included, and a key a controller does not know is rejected. The exception
 * names the setting.
 */
@Tag("unit")
class VisualizerControllerSettingsTest {

    private static final ControllerDependencies DEPENDENCIES = new ControllerDependencies(
        Map.of(IDatabaseReaderProvider.class, mock(IDatabaseReaderProvider.class)));

    @Test
    void everyEndpointHasItsOwnCaching() {
        Config settings = ConfigFactory.parseString("http-cache.organism-mutations { enabled = true, max-age = 7, use-etag = true }")
            .withFallback(VisualizerSettings.ORGANISMS);

        OrganismController.Settings read = new OrganismController.Settings(ConfigReader.ofEntryWithoutKeyCheck(settings));

        assertThat(read.organismMutationsCache.settings).satisfies(caching -> {
            assertThat(caching.enabled).isTrue();
            assertThat(caching.maxAge).isEqualTo(7);
            assertThat(caching.useETag).isTrue();
        });
        assertThat(read.organismsCache.settings.enabled).isFalse();
        assertThat(read.organismDetailsCache.settings.enabled).isFalse();
        assertThat(read.ticksCache.settings.enabled).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"chunk-cache", "chunk-cache.expire-after-access", "http-cache", "http-cache.environment",
        "http-cache.ticks", "http-cache.ticks.enabled", "http-cache.ticks.max-age", "http-cache.ticks.use-etag"})
    void theEnvironmentControllerRequiresEverySetting(String setting) {
        assertRejected(EnvironmentController::new, VisualizerSettings.ENVIRONMENT.withoutPath(setting),
            "setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"descent", "descent.attribution-arrays", "descent.keep-idle-minutes", "http-cache",
        "http-cache.organisms", "http-cache.organism-details", "http-cache.organism-mutations", "http-cache.ticks"})
    void theOrganismControllerRequiresEverySetting(String setting) {
        assertRejected(OrganismController::new, VisualizerSettings.ORGANISMS.withoutPath(setting),
            "setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http-cache", "http-cache.metadata"})
    void theSimulationControllerRequiresEverySetting(String setting) {
        assertRejected(SimulationController::new, VisualizerSettings.SIMULATION.withoutPath(setting),
            "setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownKeyIsRejected() {
        assertRejected(SimulationController::new, over("http-cache.ticks {}", VisualizerSettings.SIMULATION),
            "unknown setting 'http-cache.ticks'. Known settings: metadata");
        assertRejected(EnvironmentController::new, over("http-cache.ticks.maxAge = 3", VisualizerSettings.ENVIRONMENT),
            "unknown setting 'http-cache.ticks.maxAge'. Known settings: enabled, max-age, use-etag");
        assertRejected(EnvironmentController::new, over("runId = r", VisualizerSettings.ENVIRONMENT),
            "unknown setting 'runId'. Known settings: chunk-cache, http-cache");
        assertRejected(OrganismController::new, over("http-cache.enabled = true", VisualizerSettings.ORGANISMS),
            "unknown setting 'http-cache.enabled'. Known settings: organism-details, organism-mutations, organisms, ticks");
    }

    @Test
    void aNegativeSizeOrTimeIsRejected() {
        assertRejected(EnvironmentController::new, over("chunk-cache.expire-after-access = -1", VisualizerSettings.ENVIRONMENT),
            "setting 'chunk-cache.expire-after-access' must be at least 0, but was -1");
        assertRejected(OrganismController::new, over("descent.attribution-arrays = -1", VisualizerSettings.ORGANISMS),
            "setting 'descent.attribution-arrays' must be at least 0, but was -1");
        assertRejected(OrganismController::new, over("descent.keep-idle-minutes = -1", VisualizerSettings.ORGANISMS),
            "setting 'descent.keep-idle-minutes' must be at least 0, but was -1");
    }

    private static Config over(String settings, Config complete) {
        return ConfigFactory.parseString(settings).withFallback(complete);
    }

    private static void assertRejected(BiFunction<ControllerDependencies, Config, IController> controller, Config settings,
                                       String message) {
        assertThatThrownBy(() -> controller.apply(DEPENDENCIES, settings))
            .isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }
}
