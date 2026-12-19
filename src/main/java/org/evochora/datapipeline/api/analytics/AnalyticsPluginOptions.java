package org.evochora.datapipeline.api.analytics;

import java.util.List;
import java.util.OptionalInt;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The options of an analytics plugin, read from the block {@code options} of its entry in the
 * plugin list. {@link AbstractAnalyticsPlugin} reads them when the plugin is configured.
 * <p>
 * The block holds the options every plugin knows and the additional options the plugin names; any
 * other key is rejected. Of the common options:
 * <ul>
 *   <li>{@code analysis-interval} is required for a plugin that does not fix its analysis interval,
 *       and at least 1. A plugin that fixes it refuses the option, also with a value that agrees,
 *       and the message gives the plugin's reason.</li>
 *   <li>{@code max-data-points} is optional: without it, the plugin's cards have no upper bound of
 *       the points they draw.</li>
 * </ul>
 * The additional options are read by the plugin itself, through the reader handed out here, which
 * names the metric in its messages.
 *
 * @param analysisInterval the recorded ticks between two the plugin analyzes, at least 1: the
 *                         configured value, or the one the plugin fixes
 * @param maxDataPoints the upper bound of the points a card of the plugin draws, or an empty value
 *                      for no upper bound
 * @param reader the reader of the block, for the plugin's additional options
 */
record AnalyticsPluginOptions(int analysisInterval, OptionalInt maxDataPoints, ConfigReader reader) {

    /** The option that sets the analysis interval. */
    static final String ANALYSIS_INTERVAL = "analysis-interval";

    /** The option that sets the upper bound of the points a card draws. */
    static final String MAX_DATA_POINTS = "max-data-points";

    /**
     * Reads the options of a plugin.
     *
     * @param metricId the metric id of the plugin's entry, which the messages name
     * @param options the block {@code options} of the plugin's entry
     * @param fixedAnalysisInterval the analysis interval the plugin fixes, or {@code null} if it
     *                              takes the configured one
     * @param additionalKeys the keys of the plugin's additional options; each one once, and none
     *                       of the common options
     * @return the options as read
     * @throws IllegalArgumentException if the block holds a key that is neither a common option
     *                                  nor one of {@code additionalKeys}, if {@code analysis-interval}
     *                                  is missing or below 1 for a plugin that does not fix it, or
     *                                  given for one that does; the message names the metric and
     *                                  the option
     * @throws IllegalStateException if {@code additionalKeys} names a key twice or a common option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static AnalyticsPluginOptions fromConfig(String metricId, Config options,
                                             AbstractAnalyticsPlugin.Fixed fixedAnalysisInterval,
                                             List<String> additionalKeys) {
        ConfigReader.Keys keys = new ConfigReader.Keys();
        keys.add(ANALYSIS_INTERVAL);
        keys.add(MAX_DATA_POINTS);
        for (String key : additionalKeys) {
            keys.add(key);
        }
        ConfigReader reader = new ConfigReader("Metric '" + metricId + "'", options, keys);
        return new AnalyticsPluginOptions(analysisInterval(metricId, reader, fixedAnalysisInterval),
            reader.optionalInt(MAX_DATA_POINTS), reader);
    }

    /**
     * Determines the analysis interval from what the plugin fixes and what the block says.
     * <p>
     * A configured value is refused wherever the plugin fixes one, including a value that agrees.
     * Two places stating the same number are two places that can come to differ, and the one in
     * the configuration file would then win silently over the one the code needs.
     */
    private static int analysisInterval(String metricId, ConfigReader reader, AbstractAnalyticsPlugin.Fixed fixed) {
        if (fixed == null) {
            return reader.requiredInt(ANALYSIS_INTERVAL, 1);
        }
        if (reader.optionalInt(ANALYSIS_INTERVAL).isPresent()) {
            throw new IllegalArgumentException("Metric '" + metricId + "': " + ANALYSIS_INTERVAL
                + " is " + fixed.value() + " for this metric and cannot be configured, because "
                + fixed.reason() + ". Remove it from the configuration.");
        }
        return fixed.value();
    }
}
