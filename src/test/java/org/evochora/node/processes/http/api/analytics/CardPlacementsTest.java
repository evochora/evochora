package org.evochora.node.processes.http.api.analytics;

import com.typesafe.config.ConfigFactory;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Where a card stands comes from the configuration of the node, not from the run: the page and the
 * place on it from the pages, which name plugins, and the width from the block {@code card} of the
 * plugin's entry. The plugins, the pages and the order of the pages are read strictly.
 */
@Tag("unit")
class CardPlacementsTest {

    private static final String PLUGINS = """
        plugins {
          genome { class-name = "B", settings { }, card { full-width = true } }
          genome_lineage { class-name = "D", settings { } }
          population { class-name = "C", settings { }, card { full-width = false } }
          vital_stats { class-name = "A", settings { }, card { full-width = false } }
        }
        """;

    /** The pages of the plugins with a card, which name the plugins otherwise ordered than the alphabet. */
    private static final String PAGES = """
        pages {
          evolution { title = "Evolution", cards = [genome] }
          population { title = "Population", cards = [vital_stats, population] }
        }
        """;

    private static ManifestEntry entry(String id, String tableId) {
        ManifestEntry entry = new ManifestEntry();
        entry.id = id;
        entry.tableId = tableId;
        return entry;
    }

    /** The placements of the four plugins on their two pages, which the order puts otherwise than the alphabet. */
    private static CardPlacements placements() {
        return placements(PLUGINS + PAGES + "page-order = [population, evolution]");
    }

    private static CardPlacements placements(String settings) {
        return CardPlacements.read(ConfigReader.ofEntry(ConfigFactory.parseString(settings), CardPlacements.Settings.KEYS));
    }

    /** One card for each of the four plugins, in the order the storage lists them. */
    private static List<ManifestEntry> fourCards() {
        return List.of(entry("genome", "genome"), entry("genome_lineage", "genome_lineage"),
            entry("population", "population"), entry("vital_stats", "vital_stats"));
    }

    private static void assertRejected(String settings, String message) {
        assertThatThrownBy(() -> placements(settings))
            .isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }

    @Test
    void cardsStandInTheOrderOfThePagesAndOfThePluginsOnThem() {
        List<ManifestEntry> placed = placements().apply(new ArrayList<>(List.of(
            entry("population", "population"), entry("genome_clades", "genome"), entry("vital_stats", "vital_stats"))));

        assertThat(placed).extracting(entry -> entry.id)
            .containsExactly("vital_stats", "population", "genome_clades");
        assertThat(placed).extracting(entry -> entry.order).containsExactly(0, 1, 2);
    }

    @Test
    void aCardTakesTheTitleOfItsPageAndTheWidthOfItsPlugin() {
        ManifestEntry placed = placements().apply(List.of(entry("genome_clades", "genome"))).get(0);

        assertThat(placed.group).isEqualTo("Evolution");
        assertThat(placed.fullWidth).isTrue();
    }

    @Test
    void aCardTakesTheNameOfTheEntryOfItsPageAndACardOnNoPageTakesNone() {
        String pages = """
            pages {
              first { title = "Same title", cards = [vital_stats, population] }
              second { title = "Same title", cards = [genome] }
            }
            page-order = []
            """;
        List<ManifestEntry> cards = new ArrayList<>(fourCards());
        cards.add(entry("stranger", "stranger"));

        List<ManifestEntry> placed = placements(PLUGINS + pages).apply(cards);

        assertThat(placed).extracting(entry -> entry.id)
            .containsExactly("vital_stats", "population", "genome", "genome_lineage", "stranger");
        assertThat(placed).extracting(entry -> entry.groupId)
            .containsExactly("first", "first", "second", null, null);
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
        CardPlacements placements = placements("""
            plugins {
              variation_sources { class-name = "V", settings { }
                card { full-width = false, cards = ["variation_sources", "mutation_success"] } }
            }
            pages.evolution { title = "Evolution", cards = [variation_sources] }
            page-order = []
            """);

        // The order a sorted storage listing hands the entries over in
        List<ManifestEntry> placed = placements.apply(List.of(
            entry("mutation_success", "variation_sources"), entry("variation_sources", "variation_sources")));

        assertThat(placed).extracting(entry -> entry.id)
            .containsExactly("variation_sources", "mutation_success");
        assertThat(placed).extracting(entry -> entry.order).containsExactly(0, 1);
    }

    @Test
    void aCardTheSettingDoesNotNameFollowsTheNamedOnesAndANamedOneTheRunLacksIsPassedOver() {
        CardPlacements placements = placements("""
            plugins {
              genome { class-name = "G", settings { }
                card { full-width = false, cards = ["genome_absent", "genome_clades"] } }
            }
            pages.evolution { title = "Evolution", cards = [genome] }
            page-order = []
            """);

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
    void theCardOfAPluginWithoutABlockCardStandsOnNoPageBeforeThoseOfNoPlugin() {
        List<ManifestEntry> placed = placements().apply(new ArrayList<>(List.of(
            entry("stranger", "stranger"), entry("genome_lineage", "genome_lineage"))));

        assertThat(placed).extracting(entry -> entry.id).containsExactly("genome_lineage", "stranger");
        assertThat(placed.get(0).group).isNull();
        assertThat(placed).extracting(entry -> entry.order).containsExactly(0, 1);
    }

    @Test
    void theCardOfAPluginWithoutABlockCardFollowsTheCardsOnThePages() {
        List<ManifestEntry> placed = placements().apply(fourCards());

        assertThat(placed).extracting(entry -> entry.id)
            .containsExactly("vital_stats", "population", "genome", "genome_lineage");
        assertThat(placed).extracting(entry -> entry.group)
            .containsExactly("Population", "Population", "Evolution", null);
    }

    @Test
    void thePagesTheOrderDoesNotNameFollowTheNamedOnesInAlphabeticalOrder() {
        String pages = """
            pages {
              c { title = "C", cards = [population] }
              b { title = "B", cards = [genome] }
              a { title = "A", cards = [vital_stats] }
            }
            """;

        assertThat(placements(PLUGINS + pages + "page-order = [c]").apply(fourCards())).extracting(entry -> entry.group)
            .containsExactly("C", "A", "B", null);
        assertThat(placements(PLUGINS + pages + "page-order = []").apply(fourCards())).extracting(entry -> entry.group)
            .containsExactly("A", "B", "C", null);
    }

    @Test
    void aPageMayShowNoCard() {
        assertThat(placements(PLUGINS + PAGES + "pages.empty { title = E, cards = [] }, page-order = [empty]").apply(fourCards()))
            .extracting(entry -> entry.group).containsExactly("Evolution", "Population", "Population", null);
    }

    @Test
    void anOrderThatNamesAPageWithoutAnEntryIsRefused() {
        assertRejected(PLUGINS + PAGES + "page-order = [population, ecology]",
            "setting 'page-order' names 'ecology', which has no entry under pages. Entries: evolution, population");
    }

    @Test
    void anOrderThatNamesAPageTwiceIsRefused() {
        assertRejected(PLUGINS + PAGES + "page-order = [population, evolution, population]",
            "setting 'page-order' names 'population' twice");
    }

    @Test
    void aPageThatNamesAPluginWithoutAnEntryIsRefused() {
        assertRejected(PLUGINS + PAGES + "pages.population.cards = [vital_stats, population, births], page-order = []",
            "page 'population': setting 'cards' names 'births', which has no entry under plugins. "
                + "Entries: genome, genome_lineage, population, vital_stats");
    }

    @Test
    void aPluginSetToNullIsNotThereAndCannotStandOnAPage() {
        assertRejected(PLUGINS + PAGES + "plugins.genome = null, page-order = []",
            "page 'evolution': setting 'cards' names 'genome', which has no entry under plugins. "
                + "Entries: genome_lineage, population, vital_stats");
    }

    @Test
    void aPageThatNamesAPluginWithoutABlockCardIsRefused() {
        assertRejected(PLUGINS + PAGES + "pages.evolution.cards = [genome, genome_lineage], page-order = []",
            "page 'evolution': setting 'cards' names 'genome_lineage', whose entry under plugins has no block 'card'");
    }

    @Test
    void aPageThatNamesAPluginTwiceIsRefused() {
        assertRejected(PLUGINS + PAGES + "pages.population.cards = [population, vital_stats, population], page-order = []",
            "page 'population': setting 'cards' names 'population' twice");
    }

    @Test
    void aPluginOnTwoPagesIsRefused() {
        assertRejected(PLUGINS + PAGES + "pages.population.cards = [vital_stats, genome, population], page-order = []",
            "page 'population': setting 'cards' names 'genome', which page 'evolution' names as well");
    }

    @Test
    void aPluginWithABlockCardOnNoPageIsRefused() {
        assertRejected(PLUGINS + PAGES + "pages.population.cards = [population], page-order = []",
            "setting 'pages' has no page that names 'vital_stats' under cards, but its entry under plugins has a block 'card'");
    }

    @Test
    void aPageThatCannotBeReadIsNamedWithTheSetting() {
        assertRejected(PLUGINS + "pages.x { cards = [] }, page-order = []", "page 'x': setting 'title' is missing");
        assertRejected(PLUGINS + "pages.x { title = X }, page-order = []", "page 'x': setting 'cards' is missing");
        assertRejected(PLUGINS + "pages.x { title = \" \", cards = [] }, page-order = []",
            "page 'x': setting 'title' must not be empty");
        assertRejected(PLUGINS + "pages.x { title = X, cards = genome }, page-order = []",
            "page 'x': setting 'cards' must be a list of strings, but was \"genome\"");
        assertRejected(PLUGINS + "pages.x { title = X, cards = [], order = 1 }, page-order = []",
            "page 'x': unknown setting 'order'. Known settings: cards, title");
        assertRejected(PLUGINS + "pages.x = 5, page-order = []", "page 'x': the entry must be a block, but was 5");
    }

    @Test
    void aPageWhoseNameHoldsAnotherCharacterThanLowerCaseLettersDigitsAndHyphensIsRefused() {
        String fault = " is no name of a page: it consists of the lower-case letters a-z, digits and hyphens, at least one character";

        assertRejected(PLUGINS + PAGES + "pages.Ecology { title = E, cards = [] }, page-order = []",
            "setting 'pages.Ecology'" + fault);
        assertRejected(PLUGINS + PAGES + "pages.\"soil.life\" { title = E, cards = [] }, page-order = []",
            "setting 'pages.\"soil.life\"'" + fault);
        assertThat(placements(PLUGINS + PAGES + "pages.other-2 { title = E, cards = [] }, page-order = []").apply(fourCards()))
            .hasSize(4);
    }

    @Test
    void aPageWithAnEmptyNameIsRefused() {
        assertRejected(PLUGINS + PAGES + "pages.\"\" { title = E, cards = [] }, page-order = []",
            "setting 'pages.\"\"' is no name of a page: it consists of the lower-case letters a-z, digits and hyphens, at least one character");
    }

    @Test
    void missingPluginsPagesOrOrderAreNamed() {
        assertRejected(PAGES + "page-order = []", "setting 'plugins' is missing");
        assertRejected(PLUGINS + "page-order = []", "setting 'pages' is missing");
        assertRejected(PLUGINS + PAGES, "setting 'page-order' is missing");
    }

    @Test
    void withoutANamedOrderTheCardsOfAPluginKeepTheOrderTheyArrivedIn() {
        CardPlacements placements = placements("""
            plugins {
              genome { class-name = "G", settings { }, card { full-width = true } }
            }
            pages.evolution { title = "Evolution", cards = [genome] }
            page-order = []
            """);

        List<ManifestEntry> placed = placements.apply(List.of(
            entry("genome_b", "genome"), entry("genome_a", "genome")));

        assertThat(placed).extracting(entry -> entry.id).containsExactly("genome_b", "genome_a");
        assertThat(placed).allSatisfy(entry -> {
            assertThat(entry.group).isEqualTo("Evolution");
            assertThat(entry.fullWidth).isTrue();
        });
    }

    @Test
    void aCardWithoutItsWidthIsRefused() {
        assertCardRejected("cards = [vital_stats]", "setting 'full-width' is missing");
    }

    @Test
    void aCardWithASettingItDoesNotKnowOrOneOfTheWrongTypeIsRefused() {
        assertCardRejected("full-width = false, fullWidth = true", "unknown setting 'fullWidth'. Known settings: cards, full-width");
        assertCardRejected("full-width = false, group = Population", "unknown setting 'group'. Known settings: cards, full-width");
        assertCardRejected("full-width = false, cards = first", "setting 'cards' must be a list of strings, but was \"first\"");
    }

    private static void assertCardRejected(String card, String fault) {
        assertRejected("""
            plugins.vital_stats { class-name = "A", settings { }, card { %s } }
            pages.population { title = "Population", cards = [vital_stats] }
            page-order = []
            """.formatted(card), "analytics plugin 'vital_stats': card: " + fault);
    }

    @Test
    void withoutAPluginEveryCardKeepsTheOrderItArrivedIn() {
        List<ManifestEntry> placed = placements("plugins { }, pages { }, page-order = []").apply(new ArrayList<>(List.of(
            entry("b", "b"), entry("a", "a"))));

        assertThat(placed).extracting(entry -> entry.id).containsExactly("b", "a");
        assertThat(placed).allSatisfy(entry -> assertThat(entry.group).isNull());
    }
}
