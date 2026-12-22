package org.evochora.datapipeline.resources.monitoring;

import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The settings of a {@link JvmMemoryMonitor}, read from its {@code settings} block. Every setting is
 * required; the shipped values stand in {@code reference.conf}.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 *
 * @param windowSeconds the seconds over which the historical metrics and the share of garbage
 *                      collection are measured; 0 for neither
 * @param sampleIntervalSeconds the seconds between two background samples; 0 for no background
 *                              sampling, which also leaves the share of garbage collection unmeasured
 * @param gcTimeWarnThreshold the share of a window in which garbage collection may hold the node
 *                            stopped before the monitor warns, between 0 and 1, both excluded
 */
record JvmMemoryMonitorSettings(int windowSeconds, int sampleIntervalSeconds, double gcTimeWarnThreshold) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String WINDOW_SECONDS = KEYS.add("window-seconds");
    private static final String SAMPLE_INTERVAL_SECONDS = KEYS.add("sample-interval-seconds");
    private static final String GC_TIME_WARN_THRESHOLD = KEYS.add("gc-time-warn-threshold");

    /**
     * Reads and checks the settings of a monitor resource.
     *
     * @param resourceName the resource's name, for the messages
     * @param config the resource's settings
     * @return the settings as read
     * @throws IllegalArgumentException if a setting is missing, unknown or out of its range; the message
     *                                  names the setting
     * @throws com.typesafe.config.ConfigException.WrongType if a setting has the wrong type
     */
    static JvmMemoryMonitorSettings fromConfig(String resourceName, Config config) {
        ConfigReader reader = new ConfigReader("JVM memory monitor '" + resourceName + "'", config, KEYS);
        JvmMemoryMonitorSettings settings = new JvmMemoryMonitorSettings(
            reader.requiredInt(WINDOW_SECONDS), reader.requiredInt(SAMPLE_INTERVAL_SECONDS),
            reader.requiredDouble(GC_TIME_WARN_THRESHOLD));
        requireNotNegative(settings.windowSeconds(), WINDOW_SECONDS, resourceName);
        requireNotNegative(settings.sampleIntervalSeconds(), SAMPLE_INTERVAL_SECONDS, resourceName);
        if (!(settings.gcTimeWarnThreshold() > 0.0 && settings.gcTimeWarnThreshold() < 1.0)) {
            throw new IllegalArgumentException(GC_TIME_WARN_THRESHOLD
                + " must lie between 0 and 1, both excluded, for resource '" + resourceName + "'.");
        }
        return settings;
    }

    private static void requireNotNegative(int value, String setting, String resourceName) {
        if (value < 0) {
            throw new IllegalArgumentException(setting + " cannot be negative for resource '" + resourceName + "'.");
        }
    }
}
