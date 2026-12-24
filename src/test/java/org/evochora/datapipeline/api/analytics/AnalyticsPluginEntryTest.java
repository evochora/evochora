package org.evochora.datapipeline.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.evochora.util.InvalidConfigurationException;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The reader of the list of analytics plugins: it hands out each entry's class, metric id, settings
 * and card, and refuses an entry without a key it requires, with a key it does not know, or with
 * the metric id of an earlier entry.
 */
@Tag("unit")
class AnalyticsPluginEntryTest {

    private static List<? extends Config> plugins(String list) {
        return ConfigFactory.parseString("plugins = " + list).getConfigList("plugins");
    }

    @Test
    void anEntryHandsOutItsClassItsMetricIdItsSettingsAndItsCard() {
        List<AnalyticsPluginEntry> entries = AnalyticsPluginEntry.readAll(plugins("""
            [{ class-name = "org.example.Plugin", metric-id = "population",
               settings { analysis-interval = 4 }, card { group = "Population" } }]
            """));

        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.className().name()).isEqualTo("org.example.Plugin");
            assertThat(entry.metricId()).isEqualTo("population");
            assertThat(entry.settings().getInt("analysis-interval")).isEqualTo(4);
            assertThat(entry.card())
                .hasValueSatisfying(card -> assertThat(card.getString("group")).isEqualTo("Population"));
        });
    }

    @Test
    void anEntryWithoutACardHasNone() {
        List<AnalyticsPluginEntry> entries = AnalyticsPluginEntry.readAll(plugins("""
            [{ class-name = "org.example.Plugin", metric-id = "genome_lineage", settings { } }]
            """));

        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.card()).isEmpty();
            assertThat(entry.settings().isEmpty()).isTrue();
        });
    }

    @Test
    void theEntriesKeepTheOrderOfTheList() {
        List<AnalyticsPluginEntry> entries = AnalyticsPluginEntry.readAll(plugins("""
            [{ class-name = "B", metric-id = "b", settings { } }, { class-name = "A", metric-id = "a", settings { } }]
            """));

        assertThat(entries).extracting(AnalyticsPluginEntry::metricId).containsExactly("b", "a");
    }

    @ParameterizedTest
    @ValueSource(strings = {"class-name", "metric-id", "settings"})
    void anEntryWithoutARequiredKeyIsRefused(String key) {
        Config entry = ConfigFactory.parseString("""
            class-name = "org.example.Plugin", metric-id = "population", settings { }
            """).withoutPath("\"" + key + "\"");

        assertThatThrownBy(() -> AnalyticsPluginEntry.readAll(List.of(entry)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("analytics plugin 0: setting '" + key + "' is missing");
    }

    @Test
    void anEntryWithAKeyItDoesNotKnowIsRefused() {
        assertThatThrownBy(() -> AnalyticsPluginEntry.readAll(plugins("""
            [{ class-name = "org.example.Plugin", metric-id = "population", settings { } },
             { class-name = "org.example.Plugin", metricId = "vital_stats", metric-id = "vital_stats", settings { } }]
            """)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("analytics plugin 1: unknown setting 'metricId'")
            .hasMessageEndingWith("Known settings: card, class-name, metric-id, settings");
    }

    @Test
    void twoEntriesWithOneMetricIdAreRefusedNamingBothAndTheId() {
        assertThatThrownBy(() -> AnalyticsPluginEntry.readAll(plugins("""
            [{ class-name = "A", metric-id = "vital_stats", settings { } },
             { class-name = "B", metric-id = "population", settings { } },
             { class-name = "C", metric-id = "vital_stats", settings { } }]
            """)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("analytics plugin 2: setting 'metric-id' is 'vital_stats', which analytics plugin 0 (A) has "
                + "as well; every metric id is unique in the list");
    }
}
