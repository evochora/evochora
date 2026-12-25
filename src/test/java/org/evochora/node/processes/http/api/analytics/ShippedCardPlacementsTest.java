package org.evochora.node.processes.http.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;

import java.util.Map;

import org.evochora.cli.config.ConfigLoader;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataReader;
import org.evochora.node.spi.ControllerDependencies;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Contract test for the cards the project ships: the analytics plugins and the pages of the analyzer in
 * {@code reference.conf} build the placements of the cards, so that a fault in them, such as a page that
 * names a plugin without a card, fails here rather than when somebody starts a node.
 * <p>
 * {@code reference.conf} is resolved as a whole, with the project directory the loader would set, and
 * the settings are read by the controller of the analyzer.
 */
@Tag("unit")
class ShippedCardPlacementsTest {

    /** The loader keeps the project directory in a system property; no test leaves it behind for the next. */
    @BeforeEach
    void setProjectDirectory() {
        System.setProperty(ConfigLoader.HOME_KEY, System.getProperty("java.io.tmpdir"));
        ConfigFactory.invalidateCaches();
    }

    @AfterEach
    void clearProjectDirectory() {
        System.clearProperty(ConfigLoader.HOME_KEY);
        ConfigFactory.invalidateCaches();
    }

    @Test
    void theShippedPluginsAndPagesBuildThePlacementsOfTheCards() {
        Config controller = ConfigFactory.systemProperties()
            .withFallback(ConfigFactory.defaultReferenceUnresolved())
            .resolve()
            .getConfig("node.processes.http.settings.controllers.analytics.settings");

        assertThat(controller.getObject("plugins")).isNotEmpty();
        assertThatCode(() -> new AnalyticsController(
            new ControllerDependencies(Map.of(IAnalyticsDataReader.class, mock(IAnalyticsDataReader.class))), controller))
            .doesNotThrowAnyException();
    }
}
