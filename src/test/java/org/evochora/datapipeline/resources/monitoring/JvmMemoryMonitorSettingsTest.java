package org.evochora.datapipeline.resources.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link JvmMemoryMonitorSettings} reads every setting of a monitor resource, takes none
 * for granted, rejects a value outside its range and rejects a setting it does not know.
 */
@Tag("unit")
class JvmMemoryMonitorSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        window-seconds = 30
        sample-interval-seconds = 5
        gc-time-warn-threshold = 0.25
        """);

    @Test
    void readsEverySetting() {
        JvmMemoryMonitorSettings settings = JvmMemoryMonitorSettings.fromConfig(COMPLETE);

        assertThat(settings.windowSeconds()).isEqualTo(30);
        assertThat(settings.sampleIntervalSeconds()).isEqualTo(5);
        assertThat(settings.gcTimeWarnThreshold()).isEqualTo(0.25);
    }

    @ParameterizedTest
    @ValueSource(strings = {"window-seconds", "sample-interval-seconds", "gc-time-warn-threshold"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> JvmMemoryMonitorSettings.fromConfig(COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"window-seconds", "sample-interval-seconds"})
    void aNegativeValueIsRejected(String setting) {
        assertThatThrownBy(() -> JvmMemoryMonitorSettings.fromConfig(
                ConfigFactory.parseString(setting + " = -1").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be at least 0, but was -1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "1", "-0.1", "1.5"})
    void theThresholdHasToBeAShareOfTheTime(String threshold) {
        assertThatThrownBy(() -> JvmMemoryMonitorSettings.fromConfig(
                ConfigFactory.parseString("gc-time-warn-threshold = " + threshold).withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'gc-time-warn-threshold' must lie between 0 and 1, both excluded, but was "
                + Double.parseDouble(threshold));
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> JvmMemoryMonitorSettings.fromConfig(
                ConfigFactory.parseString("windowSeconds = 1").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'windowSeconds'. Known settings: ");
    }
}
