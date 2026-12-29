package org.evochora.datapipeline.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.evochora.util.TestKeys.keys;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that a plugin cannot enter a key of {@link AbstractAnalyticsPlugin.Settings} again, and that the
 * name of another metric a plugin builds on is required and not empty.
 */
@Tag("unit")
class AbstractAnalyticsPluginSettingsTest {

    private static final String BIRTHS_METRIC_ID = "births-metric-id";

    @Test
    void aPluginThatEntersACommonSettingAsItsOwnIsAFaultOfThePlugin() {
        ConfigReader.Keys keys = new ConfigReader.Keys(AbstractAnalyticsPlugin.Settings.KEYS);

        assertThatThrownBy(() -> keys.add("max-data-points"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Key 'max-data-points' is entered twice");
    }

    @Test
    void theNameOfAnotherMetricIsReadWithoutTheBlanksAroundIt() {
        assertThat(otherMetricId("births-metric-id = \" life_table \"")).isEqualTo("life_table");
    }

    @Test
    void aMissingNameOfAnotherMetricIsNamed() {
        assertThatThrownBy(() -> otherMetricId(""))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'births-metric-id' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void anEmptyNameOfAnotherMetricIsRejected(String name) {
        assertThatThrownBy(() -> otherMetricId("births-metric-id = \"" + name + "\""))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'births-metric-id' names the metric holding the births of a test and cannot be empty");
    }

    private static String otherMetricId(String settings) {
        return AbstractAnalyticsPlugin.otherMetricId(
            ConfigReader.ofEntry(ConfigFactory.parseString(settings), keys(BIRTHS_METRIC_ID)), BIRTHS_METRIC_ID, "the births of a test");
    }
}
