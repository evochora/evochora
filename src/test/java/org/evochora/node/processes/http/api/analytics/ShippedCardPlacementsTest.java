package org.evochora.node.processes.http.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.List;

import org.evochora.cli.config.ConfigLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Contract test for the cards the project ships: the plugin list under
 * {@code shared.analytics.plugins} of {@code reference.conf} builds the placements of the cards,
 * so that a block {@code card} with a missing or unknown key fails here rather than when somebody
 * starts a node.
 * <p>
 * {@code reference.conf} is resolved as a whole, with the project directory the loader would set,
 * and the list is handed to {@link CardPlacements} as the HTTP server hands it.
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
    void theShippedPluginListBuildsThePlacementsOfTheCards() {
        Config shipped = ConfigFactory.systemProperties()
            .withFallback(ConfigFactory.defaultReferenceUnresolved())
            .resolve();
        List<? extends Config> plugins = shipped.getConfigList("shared.analytics.plugins");

        assertThat(plugins).isNotEmpty();
        assertThatCode(() -> new CardPlacements(plugins)).doesNotThrowAnyException();
    }
}
