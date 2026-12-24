package org.evochora.node.processes.http.api.analytics;

import com.typesafe.config.Config;
import org.evochora.datapipeline.api.analytics.AnalyticsPluginEntry;
import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.util.InvalidConfigurationException;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Where the analyzer puts the card of each metric: its group, whether it takes a row of its own,
 * and its place among the cards.
 * <p>
 * These are properties of the view, not of a run's data, so they come from the node's
 * configuration when the manifest is served rather than from the run. A run indexed long ago is
 * laid out like one indexed today, and a regrouping in the configuration shows at once. The
 * source is the plugin list the analytics indexer is configured with, read through
 * {@link AnalyticsPluginEntry}: an entry's block {@code card} with its {@code group} and
 * {@code full-width}, read through {@link CardSettings}, and the entry's position in the list. A
 * manifest entry belongs to the plugin whose {@code metric-id} is its {@link ManifestEntry#tableId},
 * so the entries of a plugin that writes several share its placement. Among themselves they stand
 * in the order {@code card.cards} names their ids in; those it does not name follow in the order
 * they arrived, which is all of them where the setting is absent. An entry without a block
 * {@code card} places its cards in no group, at its position in the list. Entries of no configured
 * plugin come last, in the order they arrived.
 */
final class CardPlacements {

    /** The placement of one plugin's cards and the ids of its cards in the order they stand in. */
    private record Placement(String group, Boolean fullWidth, int order, List<String> cards) { }

    /** A manifest entry with its place among the cards of its plugin. */
    private record Placed(ManifestEntry entry, int placeInPlugin) { }

    private final Map<String, Placement> byMetricId = new HashMap<>();
    /** How many plugins were configured; the cards of no plugin come after all of theirs. */
    private final int pluginCount;

    /**
     * Reads the placements from a plugin list as the analytics indexer is configured with.
     *
     * @param plugins the entries of the plugin list, each read through {@link AnalyticsPluginEntry}
     *                and its block {@code card}, where it has one, through {@link CardSettings}
     * @throws InvalidConfigurationException if an entry or its block {@code card} lacks a key it
     *                                       requires or holds one it does not know or of the wrong
     *                                       type, or if two entries share a metric id; the message
     *                                       names the entry or the metric and the setting
     */
    CardPlacements(List<? extends Config> plugins) {
        List<AnalyticsPluginEntry> entries = AnalyticsPluginEntry.readAll(plugins);
        this.pluginCount = entries.size();
        for (int index = 0; index < entries.size(); index++) {
            AnalyticsPluginEntry entry = entries.get(index);
            Placement placement;
            if (entry.card().isPresent()) {
                CardSettings card = CardSettings.fromConfig(entry.metricId(), entry.card().get());
                // Without a named order, every card of the plugin follows in the order it arrived in
                placement = new Placement(card.group(), card.fullWidth(), index, card.cards().orElse(List.of()));
            } else {
                placement = new Placement(null, null, index, List.of());
            }
            byMetricId.put(entry.metricId(), placement);
        }
    }

    /**
     * Says whether a plugin of this name is in the list the node is configured with.
     *
     * @param metricId The metric id to look for
     * @return {@code true} if a configured plugin writes under that name
     */
    boolean knowsMetric(String metricId) {
        return byMetricId.containsKey(metricId);
    }

    /** Placements of no plugin at all: every card keeps the order it arrived in. */
    static CardPlacements none() {
        return new CardPlacements(List.of());
    }

    /**
     * Writes the placements into the entries and puts the entries into their order.
     *
     * @param entries Manifest entries as read from the run
     * @return The entries in the order of their plugins, those of one plugin in the order its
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
                entry.fullWidth = placement.fullWidth();
                entry.order = placement.order();
                int named = placement.cards().indexOf(entry.id);
                ranked.add(new Placed(entry, named >= 0 ? named : placement.cards().size()));
            } else {
                entry.group = null;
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
