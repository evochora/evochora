package org.evochora.datapipeline.resources.queues;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link AbstractQueueResource.Settings} reads the settings every queue resource has from the
 * reader of an implementation, takes none for granted and rejects a value outside its range.
 */
@Tag("unit")
class AbstractQueueResourceSettingsTest {

    @Test
    void readsEverySetting() {
        assertThat(read("metrics-window-seconds = 30").metricsWindowSeconds).isEqualTo(30);
    }

    @Test
    void aMissingSettingIsNamed() {
        assertThatThrownBy(() -> read(""))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'metrics-window-seconds' is missing");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void theMetricsWindowHasToBeAtLeastOneSecond(int seconds) {
        assertThatThrownBy(() -> read("metrics-window-seconds = " + seconds))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'metrics-window-seconds' must be at least 1, but was " + seconds);
    }

    private static AbstractQueueResource.Settings read(String settings) {
        return new AbstractQueueResource.Settings(ConfigReader.ofEntry(ConfigFactory.parseString(settings),
            AbstractQueueResource.Settings.KEYS));
    }
}
