package org.evochora.datapipeline.api.analytics;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * One entry of the list of analytics plugins, as its two readers take it: the analytics indexer,
 * which builds and runs the plugin, and the HTTP server, which places the plugin's cards in the
 * analyzer.
 * <p>
 * An entry holds the class of the plugin, the metric id both readers need, the block
 * {@code settings} the plugin reads and, for a plugin whose cards have a place of their own, the
 * block {@code card} the HTTP server reads. Each block is handed out as it stands; the plugin
 * checks its settings and the HTTP server its card, so that neither reader knows a key the other
 * one reads.
 * <p>
 * The list is read strictly: an entry with a key it does not know, without one of the keys it
 * requires, or with a metric id an earlier entry already has, is a fault of the configuration.
 * The metric id names the plugin's table and its cards, so two entries with one id would write
 * into one table and place one card twice.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 *
 * @param className the fully qualified name of the class of the plugin
 * @param metricId the id of the plugin's metric, unique in the list
 * @param settings the block {@code settings}, which the plugin reads and checks
 * @param card the block {@code card}, which says where the plugin's cards stand in the analyzer,
 *             or an empty value for a plugin whose cards have no place of their own
 */
public record AnalyticsPluginEntry(String className, String metricId, Config settings, Optional<Config> card) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String CLASS_NAME = KEYS.add("className");
    private static final String METRIC_ID = KEYS.add("metric-id");
    private static final String SETTINGS = KEYS.add("settings");
    private static final String CARD = KEYS.add("card");

    /**
     * Reads a list of plugin entries.
     * <p>
     * The messages name an entry by its position in the list, counted from 0.
     *
     * @param entries the entries of the list, in their order; must not be null
     * @return the entries as read, in the same order
     * @throws IllegalArgumentException if an entry lacks {@code className}, {@code metric-id} or
     *                                  {@code settings}, holds another key besides these and
     *                                  {@code card}, or has the metric id of an earlier entry; the
     *                                  message names the entry and the setting, or both entries and
     *                                  the metric id
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    public static List<AnalyticsPluginEntry> readAll(List<? extends Config> entries) {
        List<AnalyticsPluginEntry> read = new ArrayList<>(entries.size());
        Map<String, Integer> positions = new HashMap<>();
        for (int index = 0; index < entries.size(); index++) {
            AnalyticsPluginEntry entry = read(index, entries.get(index));
            Integer earlier = positions.putIfAbsent(entry.metricId(), index);
            if (earlier != null) {
                throw new IllegalArgumentException("Analytics plugins " + earlier + " ("
                    + read.get(earlier).className() + ") and " + index + " (" + entry.className()
                    + ") share the metric id '" + entry.metricId() + "'; every metric id is unique in the list");
            }
            read.add(entry);
        }
        return List.copyOf(read);
    }

    private static AnalyticsPluginEntry read(int index, Config entry) {
        ConfigReader reader = new ConfigReader("Analytics plugin " + index, entry, KEYS);
        return new AnalyticsPluginEntry(reader.requiredString(CLASS_NAME), reader.requiredString(METRIC_ID),
            reader.freeBlock(SETTINGS), reader.optionalFreeBlock(CARD));
    }
}
