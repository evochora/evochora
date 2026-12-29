package org.evochora.datapipeline.resources.monitoring;

import java.util.concurrent.TimeUnit;

import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;

/**
 * The settings of a {@link JvmMemoryMonitor}, read from its {@code settings} block. Every setting is
 * required; the shipped values stand in {@code reference.conf}.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 *
 * @param metricsWindowMs the milliseconds over which the historical metrics and the share of garbage
 *                      collection are measured, whole seconds; 0 for neither
 * @param sampleIntervalMs the milliseconds between two background samples; 0 for no background
 *                              sampling, which also leaves the share of garbage collection unmeasured
 * @param gcTimeWarnThreshold the share of a window in which garbage collection may hold the node
 *                            stopped before the monitor warns, between 0 and 1, both excluded
 */
record JvmMemoryMonitorSettings(long metricsWindowMs, long sampleIntervalMs, double gcTimeWarnThreshold) {

    private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
    private static final String METRICS_WINDOW = KEYS.add("metrics-window");
    private static final String SAMPLE_INTERVAL = KEYS.add("sample-interval");
    private static final String GC_TIME_WARN_THRESHOLD = KEYS.add("gc-time-warn-threshold");

    /**
     * Reads and checks the settings of a monitor resource.
     *
     * @param config the resource's settings
     * @return the settings as read
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown, of the wrong type or out
     *                                       of its range; the message names the setting
     */
    static JvmMemoryMonitorSettings fromConfig(Config config) {
        ConfigReader reader = ConfigReader.ofEntry(config, KEYS);
        long metricsWindowMs = reader.requiredDuration(METRICS_WINDOW, TimeUnit.SECONDS, 0,
            SlidingWindowCounter.MAX_WINDOW_MS);
        long sampleIntervalMs = reader.requiredDuration(SAMPLE_INTERVAL, 0);
        double gcTimeWarnThreshold = reader.requiredDouble(GC_TIME_WARN_THRESHOLD);
        if (!(gcTimeWarnThreshold > 0.0 && gcTimeWarnThreshold < 1.0)) {
            throw reader.invalid(GC_TIME_WARN_THRESHOLD,
                "must lie between 0 and 1, both excluded, but was " + gcTimeWarnThreshold);
        }
        return new JvmMemoryMonitorSettings(metricsWindowMs, sampleIntervalMs, gcTimeWarnThreshold);
    }
}
