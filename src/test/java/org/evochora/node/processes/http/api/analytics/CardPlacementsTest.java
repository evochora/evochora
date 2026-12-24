package org.evochora.node.processes.http.api.analytics;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigRenderOptions;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Where a card stands comes from the node's plugin list, not from the run: the group and the
 * width of the block {@code card} of the plugin's entry, and the order of the list. The block is
 * read strictly.
 */
@Tag("unit")
class CardPlacementsTest {

    private static final Config PLUGINS = ConfigFactory.parseString("""
        plugins = [
          { class-name = "A", metric-id = "vital_stats", settings { }, card { group = "Population", full-width = false } },
          { class-name = "B", metric-id = "genome", settings { }, card { group = "Evolution", full-width = true } },
          { class-name = "C", metric-id = "population", settings { }, card { group = "Population", full-width = false } },
          { class-name = "D", metric-id = "genome_lineage", settings { } }
        ]
        """);

    private static ManifestEntry entry(String id, String tableId) {
        ManifestEntry entry = new ManifestEntry();
        entry.id = id;
        entry.tableId = tableId;
        return entry;
    }

    private static CardPlacements placements() {
        return new CardPlacements(PLUGINS.getConfigList("plugins"));
    }

    @Test
    void cardsStandInTheOrderOfThePluginList() {
        List<ManifestEntry> placed = placements().apply(new ArrayList<>(List.of(
            entry("population", "population"), entry("genome_clades", "genome"), entry("vital_stats", "vital_stats"))));

        assertThat(placed).extracting(entry -> entry.id)
            .containsExactly("vital_stats", "genome_clades", "population");
        assertThat(placed).extracting(entry -> entry.order).containsExactly(0, 1, 2);
    }

    @Test
    void aCardTakesGroupAndWidthFromItsPlugin() {
        ManifestEntry placed = placements().apply(List.of(entry("genome_clades", "genome"))).get(0);

        assertThat(placed.group).isEqualTo("Evolution");
        assertThat(placed.fullWidth).isTrue();
    }

    @Test
    void theEntriesOfOnePluginShareItsPlacementAndKeepTheirOrder() {
        List<ManifestEntry> placed = placements().apply(new ArrayList<>(List.of(
            entry("genome_diversity", "genome"), entry("vital_stats", "vital_stats"), entry("genome_clades", "genome"))));

        assertThat(placed).extracting(entry -> entry.id)
            .containsExactly("vital_stats", "genome_diversity", "genome_clades");
        assertThat(placed).extracting(entry -> entry.group)
            .containsExactly("Population", "Evolution", "Evolution");
    }

    @Test
    void theCardsOfOnePluginStandInTheOrderItsSettingNamesThem() {
        CardPlacements placements = new CardPlacements(ConfigFactory.parseString("""
            plugins = [
              { class-name = "V", metric-id = "variation_sources", settings { }
                card { group = "Evolution", full-width = false, cards = ["variation_sources", "mutation_success"] } }
            ]
            """).getConfigList("plugins"));

        // The order a sorted storage listing hands the entries over in
        List<ManifestEntry> placed = placements.apply(List.of(
            entry("mutation_success", "variation_sources"), entry("variation_sources", "variation_sources")));

        assertThat(placed).extracting(entry -> entry.id)
            .containsExactly("variation_sources", "mutation_success");
        assertThat(placed).extracting(entry -> entry.order).containsExactly(0, 1);
    }

    @Test
    void aCardTheSettingDoesNotNameFollowsTheNamedOnesAndANamedOneTheRunLacksIsPassedOver() {
        CardPlacements placements = new CardPlacements(ConfigFactory.parseString("""
            plugins = [
              { class-name = "G", metric-id = "genome", settings { }
                card { group = "Evolution", full-width = false, cards = ["genome_absent", "genome_clades"] } }
            ]
            """).getConfigList("plugins"));

        List<ManifestEntry> placed = placements.apply(List.of(
            entry("genome_b", "genome"), entry("genome_a", "genome"), entry("genome_clades", "genome")));

        assertThat(placed).extracting(entry -> entry.id)
            .containsExactly("genome_clades", "genome_b", "genome_a");
    }

    @Test
    void aCardOfNoConfiguredPluginComesLastWithoutAGroup() {
        List<ManifestEntry> placed = placements().apply(new ArrayList<>(List.of(
            entry("stranger", "stranger"), entry("vital_stats", "vital_stats"), entry("another", "another"))));

        assertThat(placed).extracting(entry -> entry.id)
            .containsExactly("vital_stats", "stranger", "another");
        assertThat(placed.get(1).group).isNull();
        assertThat(placed.get(1).fullWidth).isNull();
    }

    @Test
    void aPluginWithoutAGroupPlacesItsCardInNoGroupButInItsOrder() {
        List<ManifestEntry> placed = placements().apply(new ArrayList<>(List.of(
            entry("stranger", "stranger"), entry("genome_lineage", "genome_lineage"))));

        assertThat(placed).extracting(entry -> entry.id).containsExactly("genome_lineage", "stranger");
        assertThat(placed.get(0).group).isNull();
        assertThat(placed).extracting(entry -> entry.order).containsExactly(0, 1);
    }

    @Test
    void twoPluginsSharingAMetricIdAreRefused() {
        Config twice = ConfigFactory.parseString("""
            plugins = [
              { class-name = "A", metric-id = "vital_stats", settings { }, card { group = "Population", full-width = false } },
              { class-name = "B", metric-id = "vital_stats", settings { }, card { group = "Ecology", full-width = false } }
            ]
            """);

        assertThatThrownBy(() -> new CardPlacements(twice.getConfigList("plugins")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("analytics plugin 1: setting 'metric-id' is 'vital_stats', which analytics plugin 0 (A) has "
                + "as well; every metric id is unique in the list");
    }

    @Test
    void withoutANamedOrderTheCardsOfAPluginKeepTheOrderTheyArrivedIn() {
        CardPlacements placements = new CardPlacements(ConfigFactory.parseString("""
            plugins = [
              { class-name = "G", metric-id = "genome", settings { }, card { group = "Evolution", full-width = true } }
            ]
            """).getConfigList("plugins"));

        List<ManifestEntry> placed = placements.apply(List.of(
            entry("genome_b", "genome"), entry("genome_a", "genome")));

        assertThat(placed).extracting(entry -> entry.id).containsExactly("genome_b", "genome_a");
        assertThat(placed).allSatisfy(entry -> {
            assertThat(entry.group).isEqualTo("Evolution");
            assertThat(entry.fullWidth).isTrue();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"group", "full-width"})
    void aCardWithoutARequiredSettingIsRefused(String setting) {
        Config card = ConfigFactory.parseString("group = \"Population\", full-width = false").withoutPath(setting);
        Config plugins = ConfigFactory.parseString("""
            plugins = [{ class-name = "A", metric-id = "vital_stats", settings { }, card = %s }]
            """.formatted(card.root().render(ConfigRenderOptions.concise())));

        assertThatThrownBy(() -> new CardPlacements(plugins.getConfigList("plugins")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("card of metric 'vital_stats': setting '" + setting + "' is missing");
    }

    @Test
    void aCardWithASettingItDoesNotKnowIsRefused() {
        Config plugins = ConfigFactory.parseString("""
            plugins = [
              { class-name = "A", metric-id = "vital_stats", settings { }
                card { group = "Population", full-width = false, fullWidth = true } }
            ]
            """);

        assertThatThrownBy(() -> new CardPlacements(plugins.getConfigList("plugins")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("card of metric 'vital_stats': unknown setting 'fullWidth'");
    }

    @Test
    void withoutAPluginListEveryCardKeepsTheOrderItArrivedIn() {
        List<ManifestEntry> placed = CardPlacements.none().apply(new ArrayList<>(List.of(
            entry("b", "b"), entry("a", "a"))));

        assertThat(placed).extracting(entry -> entry.id).containsExactly("b", "a");
        assertThat(placed).allSatisfy(entry -> assertThat(entry.group).isNull());
    }
}
