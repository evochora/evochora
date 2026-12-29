package org.evochora.datapipeline.resources.queues;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link NullQueue} takes no setting for granted and rejects a setting it does not know.
 */
@Tag("unit")
class NullQueueSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("metrics-window = 30s");

    @Test
    void aMissingSettingIsNamed() {
        assertThatThrownBy(() -> new NullQueue<>("tick-queue-null",
                COMPLETE.withoutPath("metrics-window")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'metrics-window' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1s", "500ms"})
    void theMetricsWindowHasToBeAtLeastOneSecond(String window) {
        assertThatThrownBy(() -> new NullQueue<>("tick-queue-null",
                ConfigFactory.parseString("metrics-window = " + window)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'metrics-window' must be at least 1s, but was "
                + window);
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new NullQueue<>("tick-queue-null",
                ConfigFactory.parseString("metricsWindowSeconds = 1").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'metricsWindowSeconds'. Known settings: ")
            .hasMessageContaining("metrics-window");
    }
}
