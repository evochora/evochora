package org.evochora.datapipeline.resources.topics;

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
 * Tests that {@link AbstractTopicResource.Settings} reads the settings every topic resource has from the
 * reader of an implementation, takes none for granted and rejects a value outside its range.
 */
@Tag("unit")
class AbstractTopicResourceSettingsTest {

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

    private static AbstractTopicResource.Settings read(String settings) {
        return new AbstractTopicResource.Settings(ConfigReader.ofEntry(ConfigFactory.parseString(settings),
            AbstractTopicResource.Settings.KEYS));
    }
}
