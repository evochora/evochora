package org.evochora.datapipeline.api.analytics;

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
 * Tests that {@link AbstractAnalyticsPlugin.Settings} reads the settings every plugin has and rejects a
 * setting it does not know, that a plugin cannot enter one of its keys again, and that the name of
 * another metric a plugin builds on is required and not empty.
 */
@Tag("unit")
class AbstractAnalyticsPluginSettingsTest {

    private static final String BIRTHS_METRIC_ID = "births-metric-id";

    @Test
    void readsEverySetting() {
        assertThat(read("max-data-points = 200").maxDataPoints).hasValue(200);
    }

    @Test
    void theUpperBoundOfThePointsMayBeLeftOut() {
        assertThat(read("").maxDataPoints).isEmpty();
    }

    @Test
    void aSettingOfTheWrongTypeIsNamed() {
        assertThatThrownBy(() -> read("max-data-points = many"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'max-data-points' must be an integer, but was \"many\"");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> read("maxDataPoints = 200"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("unknown setting 'maxDataPoints'. Known settings: max-data-points");
    }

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
            ConfigReader.ofEntryWithoutKeyCheck(ConfigFactory.parseString(settings)), BIRTHS_METRIC_ID, "the births of a test");
    }

    private static AbstractAnalyticsPlugin.Settings read(String settings) {
        Config config = ConfigFactory.parseString(settings);
        return new AbstractAnalyticsPlugin.Settings(ConfigReader.ofEntry(config, AbstractAnalyticsPlugin.Settings.KEYS));
    }
}
