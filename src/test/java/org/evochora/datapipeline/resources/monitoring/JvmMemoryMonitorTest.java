package org.evochora.datapipeline.resources.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.evochora.util.InvalidConfigurationException;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link JvmMemoryMonitor} takes its settings from {@link JvmMemoryMonitorSettings} and
 * starts and stops its background sampler.
 */
@Tag("unit")
class JvmMemoryMonitorTest {

    @Test
    void reportsTheWindowAndTheSampleIntervalItWasConfiguredWith() throws Exception {
        try (JvmMemoryMonitor monitor = new JvmMemoryMonitor("jvm-memory", settings(30, 0))) {
            Map<String, Number> metrics = monitor.getMetrics();

            assertThat(metrics.get("metrics_window_seconds")).isEqualTo(30);
            assertThat(metrics.get("metrics_sample_interval_seconds")).isEqualTo(0);
        }
    }

    @Test
    void rejectsAMissingSetting() {
        assertThatThrownBy(() -> new JvmMemoryMonitor("jvm-memory",
                settings(30, 0).withoutPath("gc-time-warn-threshold")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'gc-time-warn-threshold' is missing");
    }

    @Test
    void startsAndClosesWithBackgroundSampling() throws Exception {
        JvmMemoryMonitor monitor = new JvmMemoryMonitor("jvm-memory", settings(60, 1));

        monitor.close();

        assertThat(monitor.isHealthy()).isTrue();
    }

    private static Config settings(int windowSeconds, int sampleIntervalSeconds) {
        return ConfigFactory.parseMap(Map.of(
            "window-seconds", windowSeconds,
            "sample-interval-seconds", sampleIntervalSeconds,
            "gc-time-warn-threshold", 0.10));
    }
}
