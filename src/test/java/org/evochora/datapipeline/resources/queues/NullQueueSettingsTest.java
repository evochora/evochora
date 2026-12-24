package org.evochora.datapipeline.resources.queues;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link NullQueue.Settings} reads every setting of a queue resource, takes none for
 * granted and rejects a setting it does not know.
 */
@Tag("unit")
class NullQueueSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("metrics-window-seconds = 30");

    @Test
    void readsEverySetting() {
        NullQueue.Settings settings = read(COMPLETE);

        assertThat(settings.base.metricsWindowSeconds).isEqualTo(30);
    }

    @Test
    void aMissingSettingIsNamed() {
        assertThatThrownBy(() -> new NullQueue<>("tick-queue-null",
                COMPLETE.withoutPath("metrics-window-seconds")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'metrics-window-seconds' is missing");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void theMetricsWindowHasToBeAtLeastOneSecond(int seconds) {
        assertThatThrownBy(() -> new NullQueue<>("tick-queue-null",
                ConfigFactory.parseString("metrics-window-seconds = " + seconds)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'metrics-window-seconds' must be at least 1, but was "
                + seconds);
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new NullQueue<>("tick-queue-null",
                ConfigFactory.parseString("metricsWindowSeconds = 1").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'metricsWindowSeconds'. Known settings: ")
            .hasMessageContaining("metrics-window-seconds");
    }

    private static NullQueue.Settings read(Config config) {
        return new NullQueue.Settings(ConfigReader.ofEntryWithoutKeyCheck(config));
    }
}
