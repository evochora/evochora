package org.evochora.datapipeline.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The reader of the list of analytics plugins: it hands out each entry's class, metric id, options
 * and card, and refuses an entry without a key it requires, with a key it does not know, or with
 * the metric id of an earlier entry.
 */
@Tag("unit")
class AnalyticsPluginEntryTest {

    private static List<? extends Config> plugins(String list) {
        return ConfigFactory.parseString("plugins = " + list).getConfigList("plugins");
    }

    @Test
    void anEntryHandsOutItsClassItsMetricIdItsOptionsAndItsCard() {
        List<AnalyticsPluginEntry> entries = AnalyticsPluginEntry.readAll(plugins("""
            [{ className = "org.example.Plugin", metric-id = "population",
               options { analysis-interval = 4 }, card { group = "Population" } }]
            """));

        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.className()).isEqualTo("org.example.Plugin");
            assertThat(entry.metricId()).isEqualTo("population");
            assertThat(entry.options().getInt("analysis-interval")).isEqualTo(4);
            assertThat(entry.card())
                .hasValueSatisfying(card -> assertThat(card.getString("group")).isEqualTo("Population"));
        });
    }

    @Test
    void anEntryWithoutACardHasNone() {
        List<AnalyticsPluginEntry> entries = AnalyticsPluginEntry.readAll(plugins("""
            [{ className = "org.example.Plugin", metric-id = "genome_lineage", options { } }]
            """));

        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.card()).isEmpty();
            assertThat(entry.options().isEmpty()).isTrue();
        });
    }

    @Test
    void theEntriesKeepTheOrderOfTheList() {
        List<AnalyticsPluginEntry> entries = AnalyticsPluginEntry.readAll(plugins("""
            [{ className = "B", metric-id = "b", options { } }, { className = "A", metric-id = "a", options { } }]
            """));

        assertThat(entries).extracting(AnalyticsPluginEntry::metricId).containsExactly("b", "a");
    }

    @ParameterizedTest
    @ValueSource(strings = {"className", "metric-id", "options"})
    void anEntryWithoutARequiredKeyIsRefused(String key) {
        Config entry = ConfigFactory.parseString("""
            className = "org.example.Plugin", metric-id = "population", options { }
            """).withoutPath("\"" + key + "\"");

        assertThatThrownBy(() -> AnalyticsPluginEntry.readAll(List.of(entry)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Analytics plugin 0: setting '" + key + "' is missing");
    }

    @Test
    void anEntryWithAKeyItDoesNotKnowIsRefused() {
        assertThatThrownBy(() -> AnalyticsPluginEntry.readAll(plugins("""
            [{ className = "org.example.Plugin", metric-id = "population", options { } },
             { className = "org.example.Plugin", metricId = "vital_stats", metric-id = "vital_stats", options { } }]
            """)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Analytics plugin 1: unknown setting 'metricId'")
            .hasMessageEndingWith("Known settings: card, className, metric-id, options");
    }

    @Test
    void twoEntriesWithOneMetricIdAreRefusedNamingBothAndTheId() {
        assertThatThrownBy(() -> AnalyticsPluginEntry.readAll(plugins("""
            [{ className = "A", metric-id = "vital_stats", options { } },
             { className = "B", metric-id = "population", options { } },
             { className = "C", metric-id = "vital_stats", options { } }]
            """)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Analytics plugins 0 (A) and 2 (C) share the metric id 'vital_stats'; every metric id is"
                + " unique in the list");
    }
}
