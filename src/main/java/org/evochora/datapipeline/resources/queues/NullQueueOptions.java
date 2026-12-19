package org.evochora.datapipeline.resources.queues;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The options of a {@link NullQueue}, read from its {@code options} block. Every option is
 * required; the shipped values stand in {@code reference.conf}.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 *
 * @param metricsWindowSeconds the seconds over which the throughput metric is averaged
 */
record NullQueueOptions(int metricsWindowSeconds) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String METRICS_WINDOW_SECONDS = KEYS.add("metrics-window-seconds");

    /**
     * Reads the options of a queue resource. The range of the metrics window is checked by
     * {@link AbstractQueueResource}, as for every queue resource.
     *
     * @param resourceName the resource's name, for the messages
     * @param config the resource's options
     * @return the options as read
     * @throws IllegalArgumentException if an option is missing or unknown; the message names the option
     * @throws com.typesafe.config.ConfigException.WrongType if an option has the wrong type
     */
    static NullQueueOptions fromConfig(String resourceName, Config config) {
        ConfigReader reader = new ConfigReader("Queue resource '" + resourceName + "'", config, KEYS);
        return new NullQueueOptions(reader.requiredInt(METRICS_WINDOW_SECONDS));
    }
}
