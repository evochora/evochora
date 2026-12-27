package org.evochora.node.processes.http.api.analytics;

import com.typesafe.config.ConfigUtil;
import org.evochora.datapipeline.api.analytics.AnalyticsPluginDefinition;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.util.ConfigReader;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Where the analyzer puts the card of each metric: its group, whether it takes a row of its own,
 * and its place among the cards.
 * <p>
 * These are properties of the view, not of a run's data, so they come from the node's
 * configuration when the manifest is served rather than from the run. A run indexed long ago is
 * laid out like one indexed today, and a regrouping in the configuration shows at once. The
 * source are the analytics plugins the analytics indexer is configured with and the pages of the
 * analyzer, which {@link #read(ConfigReader)} reads: a page names the plugins whose cards it shows, in
 * their order, and the block {@code card} of a plugin gives the width of its cards. The pages follow
 * each other in the order the configuration gives them.
 * <p>
 * A manifest entry belongs to the plugin whose name is its {@link ManifestEntry#tableId}, so the
 * entries of a plugin that writes several share its placement. Among themselves they stand in the order
 * {@code card.cards} names their ids in; those it does not name follow in the order they arrived, which
 * is all of them where the setting is absent. The entries of a plugin without a block {@code card} stand
 * on no page and follow those that do. Entries of no configured plugin come last, in the order they
 * arrived.
 */
final class CardPlacements {

    /**
     * The settings of the placements, read from the block that holds the analytics plugins, the pages and
     * the order of the pages. Every setting is required; the shipped values stand in {@code
     * reference.conf}.
     * <p>
     * A page names only plugins with a block {@code card}, and each plugin with such a block stands on
     * exactly one page, once. The name of a page consists of the lower-case letters {@code a-z}, digits
     * and hyphens, at least one character, because it stands in the address of the page.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    static final class Settings {

        /** The keys of these settings, with which the keys of the block that holds them begin. */
        static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String PLUGINS = KEYS.add("plugins");
        private static final String PAGES = KEYS.add("pages");
        private static final String PAGE_ORDER = KEYS.add("page-order");

        /**
         * The analytics plugins by their names, in the alphabetical order of the names, each with its block
         * {@code card}, which is empty for a plugin that has none; unmodifiable.
         */
        private final Map<String, Optional<Card>> plugins;

        /** The pages in the order they stand in; unmodifiable. */
        private final List<Page> pages;

        /**
         * Reads the settings of the placements.
         *
         * @param reader the reader of the block that holds them
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing or of the wrong type; if a plugin,
         *                                       its block {@code card} or a page lacks a setting or holds
         *                                       one it does not know or one of the wrong type; if the
         *                                       name of a page breaks its rule; if a page names a plugin
         *                                       that has no entry, one without a block {@code card}, or
         *                                       one that a page has named before; if a plugin with a block
         *                                       {@code card} stands on no page; or if the order names a
         *                                       page that has no entry or one twice. The message names the
         *                                       setting, and the plugin or the page it belongs to
         */
        private Settings(ConfigReader reader) {
            Map<String, Optional<Card>> cardsOfPlugins = new LinkedHashMap<>();
            AnalyticsPluginDefinition.Settings.readAll(reader, PLUGINS).forEach((name, entry) ->
                cardsOfPlugins.put(name, new AnalyticsPluginDefinition(name, entry).card().map(card ->
                    new Card(ConfigReader.named(AnalyticsPluginDefinition.Settings.ownerOf(name) + ": card", card, Card.KEYS)))));
            plugins = Collections.unmodifiableMap(cardsOfPlugins);

            Map<String, Page> pagesByName = new LinkedHashMap<>();
            Map<String, String> pageOfPlugin = new HashMap<>();
            for (ConfigReader.Entry entry : reader.entries(PAGES, Page::ownerOf, Page.KEYS)) {
                if (!Page.NAME.matcher(entry.name()).matches()) {
                    throw reader.invalid(ConfigUtil.joinPath(PAGES, entry.name()), "is no name of a page: it consists of"
                        + " the lower-case letters a-z, digits and hyphens, at least one character");
                }
                Page page = new Page(entry.name(), entry.reader());
                for (String plugin : page.plugins) {
                    checkHasCard(entry.reader(), plugin);
                    String earlier = pageOfPlugin.putIfAbsent(plugin, entry.name());
                    if (earlier != null) {
                        throw entry.reader().invalid(Page.CARDS, "names '" + plugin + "'" + (earlier.equals(entry.name())
                            ? " twice" : ", which " + Page.ownerOf(earlier) + " names as well"));
                    }
                }
                pagesByName.put(entry.name(), page);
            }
            plugins.forEach((name, card) -> {
                if (card.isPresent() && !pageOfPlugin.containsKey(name)) {
                    throw reader.invalid(PAGES, "has no page that names '" + name + "' under " + Page.CARDS
                        + ", but its entry under " + PLUGINS + " has a block 'card'");
                }
            });
            pages = reader.requiredEntryOrder(PAGE_ORDER, PAGES, pagesByName.keySet()).stream().map(pagesByName::get).toList();
        }

        /** Makes sure that a plugin a page names has an entry with a block {@code card}. */
        private void checkHasCard(ConfigReader page, String plugin) {
            if (!plugins.containsKey(plugin)) {
                throw page.invalid(Page.CARDS, "names '" + plugin + "', which has no entry under " + PLUGINS + ". Entries: "
                    + String.join(", ", plugins.keySet()));
            }
            if (plugins.get(plugin).isEmpty()) {
                throw page.invalid(Page.CARDS, "names '" + plugin + "', whose entry under " + PLUGINS + " has no block 'card'");
            }
        }

        /** A page of the analyzer, read from its entry in the block of pages. */
        private static final class Page {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String TITLE = KEYS.add("title");
            private static final String CARDS = KEYS.add("cards");

            /** What the name of a page consists of: the lower-case letters a-z, digits and hyphens. */
            private static final Pattern NAME = Pattern.compile("[a-z0-9-]+");

            /** The name of the page's entry in the block of pages, which identifies the page. */
            private final String name;

            /** The title the analyzer shows for the page. */
            private final String title;

            /** The names of the plugins whose cards stand on the page, in their order; unmodifiable. */
            private final List<String> plugins;

            private Page(String name, ConfigReader reader) {
                this.name = name;
                title = reader.requiredString(TITLE);
                if (title.isBlank()) {
                    throw reader.invalid(TITLE, "must not be empty");
                }
                plugins = List.copyOf(reader.requiredStringList(CARDS));
            }

            /** Returns what the messages call a page, from its name, its key in the block of pages. */
            private static String ownerOf(String name) {
                return "page '" + name + "'";
            }
        }

        /** The block {@code card} of an analytics plugin: how the cards of the plugin are shown. */
        private static final class Card {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String FULL_WIDTH = KEYS.add("full-width");
            private static final String CARDS = KEYS.add("cards");

            /** Whether each card takes a row of the analyzer on its own. */
            private final boolean fullWidth;

            /** The ids of the plugin's cards in the order they stand in; without it, the storage gives the order. */
            private final Optional<List<String>> cards;

            private Card(ConfigReader reader) {
                fullWidth = reader.requiredBoolean(FULL_WIDTH);
                cards = reader.optional(CARDS, reader::requiredStringList).map(List::copyOf);
            }
        }
    }

    /** The placement of one plugin's cards and the ids of its cards in the order they stand in. */
    private record Placement(String group, String groupId, Boolean fullWidth, int order, List<String> cards) { }

    /** A manifest entry with its place among the cards of its plugin. */
    private record Placed(ManifestEntry entry, int placeInPlugin) { }

    private final Map<String, Placement> byMetricId = new HashMap<>();
    /** How many plugins were configured; the cards of no plugin come after all of theirs. */
    private final int pluginCount;

    private CardPlacements(Settings settings) {
        for (Settings.Page page : settings.pages) {
            for (String plugin : page.plugins) {
                Settings.Card card = settings.plugins.get(plugin).orElseThrow();
                // Without a named order, every card of the plugin follows in the order it arrived in
                byMetricId.put(plugin, new Placement(page.title, page.name, card.fullWidth, byMetricId.size(),
                    card.cards.orElse(List.of())));
            }
        }
        for (String plugin : settings.plugins.keySet()) {
            if (!byMetricId.containsKey(plugin)) {
                byMetricId.put(plugin, new Placement(null, null, null, byMetricId.size(), List.of()));
            }
        }
        this.pluginCount = byMetricId.size();
    }

    /**
     * Reads the analytics plugins and the pages of the analyzer, and places the cards by them.
     *
     * @param reader the reader of the block that holds them; it knows the keys of {@link Settings}
     * @return the placements the block sets
     * @throws org.evochora.util.InvalidConfigurationException if the plugins, the pages or their order are refused as
     *                                       {@link Settings} describes; the message names the setting, and
     *                                       the plugin or the page it belongs to
     */
    static CardPlacements read(ConfigReader reader) {
        return new CardPlacements(new Settings(reader));
    }

    /**
     * Says whether the node is configured with a plugin of this name.
     *
     * @param metricId The metric id to look for
     * @return {@code true} if a configured plugin writes under that name
     */
    boolean knowsMetric(String metricId) {
        return byMetricId.containsKey(metricId);
    }

    /**
     * Writes the placements into the entries and puts the entries into their order.
     *
     * @param entries Manifest entries as read from the run
     * @return The entries in the order of the pages and their plugins, those of one plugin in the order its
     *         {@code cards} name them and the rest of them as they arrived, those of no configured
     *         plugin last; {@code order} counts them from 0 without gaps
     */
    List<ManifestEntry> apply(List<ManifestEntry> entries) {
        List<Placed> ranked = new ArrayList<>(entries.size());
        for (int arrived = 0; arrived < entries.size(); arrived++) {
            ManifestEntry entry = entries.get(arrived);
            Placement placement = byMetricId.get(entry.tableId);
            if (placement != null) {
                entry.group = placement.group();
                entry.groupId = placement.groupId();
                entry.fullWidth = placement.fullWidth();
                entry.order = placement.order();
                int named = placement.cards().indexOf(entry.id);
                ranked.add(new Placed(entry, named >= 0 ? named : placement.cards().size()));
            } else {
                entry.group = null;
                entry.groupId = null;
                entry.fullWidth = null;
                entry.order = pluginCount + arrived;
                ranked.add(new Placed(entry, 0));
            }
        }
        // The sort is stable, so cards that tie in both keep the order they arrived in
        ranked.sort(Comparator.<Placed>comparingInt(card -> card.entry().order)
            .thenComparingInt(Placed::placeInPlugin));
        List<ManifestEntry> placed = new ArrayList<>(ranked.size());
        for (Placed card : ranked) {
            placed.add(card.entry());
        }
        // The place among the cards, without the gaps the plugins that write no card would leave
        for (int place = 0; place < placed.size(); place++) {
            placed.get(place).order = place;
        }
        return placed;
    }
}
