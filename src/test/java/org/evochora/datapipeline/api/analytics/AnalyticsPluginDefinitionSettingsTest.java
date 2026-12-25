package org.evochora.datapipeline.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link AnalyticsPluginDefinition.Settings} reads the entries of a block of analytics
 * plugins, and that a fault of an entry names the plugin and the setting.
 */
@Tag("unit")
class AnalyticsPluginDefinitionSettingsTest {

    private static Map<String, AnalyticsPluginDefinition.Settings> readAll(String plugins) {
        return AnalyticsPluginDefinition.Settings.readAll(
            ConfigReader.ofEntryWithoutKeyCheck(ConfigFactory.parseString(plugins)), "plugins");
    }

    @Test
    void readsEveryEntryOfABlockInAlphabeticalOrderAndLeavesOutAnEntrySetToNull() {
        Map<String, AnalyticsPluginDefinition.Settings> plugins = readAll("""
            plugins {
              population { class-name = "a.Population", settings { analysis-interval = 4 }, card { full-width = true } }
              genome_lineage { class-name = "a.Lineage", settings {} }
              gone = null
            }
            """);

        assertThat(plugins.keySet()).containsExactly("genome_lineage", "population");
        AnalyticsPluginDefinition.Settings population = plugins.get("population");
        assertThat(population.className.name()).isEqualTo("a.Population");
        assertThat(population.settings.getInt("analysis-interval")).isEqualTo(4);
        assertThat(population.card).hasValueSatisfying(card -> assertThat(card.getBoolean("full-width")).isTrue());
        AnalyticsPluginDefinition.Settings lineage = plugins.get("genome_lineage");
        assertThat(lineage.settings.isEmpty()).isTrue();
        assertThat(lineage.card).as("a plugin whose cards have no place of their own").isEmpty();
    }

    @Test
    void anEmptyBlockHoldsNoPluginAndAMissingOneIsAFault() {
        assertThat(readAll("plugins {}")).isEmpty();
        assertThatThrownBy(() -> readAll("")).isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'plugins' is missing");
    }

    @Test
    void aListOfPluginsIsAFault() {
        assertThatThrownBy(() -> readAll("plugins = [{ class-name = a.X, settings {} }]"))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'plugins' must be a block, but was a list");
    }

    @Test
    void anEntryThatCannotBeReadIsNamedWithTheSetting() {
        assertRejected("{ settings {} }", "analytics plugin 'x': setting 'class-name' is missing");
        assertRejected("{ class-name = a.X }", "analytics plugin 'x': setting 'settings' is missing");
        assertRejected("{ class-name = a.X, settings = 5 }",
            "analytics plugin 'x': setting 'settings' must be a block, but was 5");
        assertRejected("{ class-name = a.X, settings {}, card = wide }",
            "analytics plugin 'x': setting 'card' must be a block, but was \"wide\"");
        assertRejected("{ class-name = a.X, settings {}, metric-id = x }",
            "analytics plugin 'x': unknown setting 'metric-id'. Known settings: card, class-name, settings");
        assertRejected("= 5", "analytics plugin 'x': the entry must be a block, but was 5");
    }

    private static void assertRejected(String entry, String message) {
        assertThatThrownBy(() -> readAll("plugins.x " + entry))
            .isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }
}
