package org.evochora.datapipeline.resources.queues;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The settings of an {@link InMemoryBlockingQueue}, read from its {@code settings} block. Every
 * setting is required; the shipped values stand in {@code reference.conf}.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 *
 * @param capacity the number of elements the queue holds before a producer has to wait
 * @param metricsWindowSeconds the seconds over which the throughput metric is averaged
 * @param coalescingDelayMs the milliseconds a consumer waits for further elements after the first
 *                          one of a batch, when no other element waits; 0 for no wait
 * @param disableTimestamps whether the queue leaves its throughput uncounted
 * @param estimatedBytesPerItem the bytes of one element the memory estimate assumes; 0 takes the
 *                              size of a chunk as the simulation's parameters give it
 */
record InMemoryBlockingQueueSettings(int capacity, int metricsWindowSeconds, int coalescingDelayMs,
                                    boolean disableTimestamps, long estimatedBytesPerItem) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String CAPACITY = KEYS.add("capacity");
    private static final String METRICS_WINDOW_SECONDS = KEYS.add("metrics-window-seconds");
    private static final String COALESCING_DELAY_MS = KEYS.add("coalescing-delay-ms");
    private static final String DISABLE_TIMESTAMPS = KEYS.add("disable-timestamps");
    private static final String ESTIMATED_BYTES_PER_ITEM = KEYS.add("estimated-bytes-per-item");

    /**
     * Reads and checks the settings of a queue resource.
     *
     * @param resourceName the resource's name, for the messages
     * @param config the resource's settings
     * @return the settings as read
     * @throws IllegalArgumentException if a setting is missing, unknown or out of its range; the message
     *                                  names the setting
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    static InMemoryBlockingQueueSettings fromConfig(String resourceName, Config config) {
        ConfigReader reader = new ConfigReader("Queue resource '" + resourceName + "'", config, KEYS);
        InMemoryBlockingQueueSettings settings = new InMemoryBlockingQueueSettings(
            reader.requiredInt(CAPACITY), reader.requiredInt(METRICS_WINDOW_SECONDS),
            reader.requiredInt(COALESCING_DELAY_MS), reader.requiredBoolean(DISABLE_TIMESTAMPS),
            reader.requiredLong(ESTIMATED_BYTES_PER_ITEM));
        if (settings.capacity() <= 0) {
            throw new IllegalArgumentException(CAPACITY + " must be positive for resource '" + resourceName + "'.");
        }
        requireNotNegative(settings.coalescingDelayMs(), COALESCING_DELAY_MS, resourceName);
        requireNotNegative(settings.estimatedBytesPerItem(), ESTIMATED_BYTES_PER_ITEM, resourceName);
        return settings;
    }

    private static void requireNotNegative(long value, String setting, String resourceName) {
        if (value < 0) {
            throw new IllegalArgumentException(setting + " cannot be negative for resource '" + resourceName + "'.");
        }
    }
}
