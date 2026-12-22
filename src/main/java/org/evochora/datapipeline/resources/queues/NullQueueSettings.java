package org.evochora.datapipeline.resources.queues;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The settings of a {@link NullQueue}, read from its {@code settings} block. Every setting is
 * required; the shipped values stand in {@code reference.conf}.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 *
 * @param metricsWindowSeconds the seconds over which the throughput metric is averaged
 */
record NullQueueSettings(int metricsWindowSeconds) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String METRICS_WINDOW_SECONDS = KEYS.add("metrics-window-seconds");

    /**
     * Reads the settings of a queue resource. The range of the metrics window is checked by
     * {@link AbstractQueueResource}, as for every queue resource.
     *
     * @param resourceName the resource's name, for the messages
     * @param config the resource's settings
     * @return the settings as read
     * @throws IllegalArgumentException if a setting is missing or unknown; the message names the
     *                                  setting
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    static NullQueueSettings fromConfig(String resourceName, Config config) {
        ConfigReader reader = new ConfigReader("Queue resource '" + resourceName + "'", config, KEYS);
        return new NullQueueSettings(reader.requiredInt(METRICS_WINDOW_SECONDS));
    }
}
