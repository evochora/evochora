package org.evochora.node.processes.http.api.analytics;

import java.util.List;
import java.util.Optional;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;

import com.typesafe.config.Config;

/**
 * The block {@code card} of an entry in the list of analytics plugins: where the cards of the
 * plugin stand in the analyzer. {@link CardPlacements} reads it; the analytics indexer does not.
 * <p>
 * {@code group} and {@code full-width} are required. {@code cards} is optional: without it, the
 * plugin's cards stand in the order the storage lists them.
 *
 * @param group the group of the analyzer page the cards stand on
 * @param fullWidth whether each card takes a row of the analyzer on its own
 * @param cards the ids of the plugin's cards in the order they stand in, or an empty value where
 *              the block names no order
 */
record CardSettings(String group, boolean fullWidth, Optional<List<String>> cards) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String GROUP = KEYS.add("group");
    private static final String FULL_WIDTH = KEYS.add("full-width");
    private static final String CARDS = KEYS.add("cards");

    /**
     * Reads the block {@code card} of a plugin's entry.
     *
     * @param metricId the metric id of the entry, which the messages name
     * @param card the block {@code card}
     * @return the settings as read
     * @throws InvalidConfigurationException if {@code group} or {@code full-width} is missing or of the
     *                                       wrong type, or the block holds another key; the message
     *                                       names the metric and the setting
     */
    static CardSettings fromConfig(String metricId, Config card) {
        ConfigReader reader = ConfigReader.named("card of metric '" + metricId + "'", card, KEYS);
        return new CardSettings(reader.requiredString(GROUP), reader.requiredBoolean(FULL_WIDTH),
            reader.optionalStringList(CARDS).map(List::copyOf));
    }
}
