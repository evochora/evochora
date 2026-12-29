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
        try (JvmMemoryMonitor monitor = new JvmMemoryMonitor("jvm-memory", settings("30s", "0"))) {
            Map<String, Number> metrics = monitor.getMetrics();

            assertThat(metrics.get("metrics_window_ms")).isEqualTo(30_000L);
            assertThat(metrics.get("metrics_sample_interval_ms")).isEqualTo(0L);
        }
    }

    @Test
    void rejectsAMissingSetting() {
        assertThatThrownBy(() -> new JvmMemoryMonitor("jvm-memory",
                settings("30s", "0").withoutPath("gc-time-warn-threshold")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'gc-time-warn-threshold' is missing");
    }

    @Test
    void startsAndClosesWithBackgroundSampling() throws Exception {
        JvmMemoryMonitor monitor = new JvmMemoryMonitor("jvm-memory", settings("60s", "1500ms"));

        monitor.close();

        assertThat(monitor.isHealthy()).isTrue();
    }

    private static Config settings(String metricsWindow, String sampleInterval) {
        return ConfigFactory.parseMap(Map.of(
            "metrics-window", metricsWindow,
            "sample-interval", sampleInterval,
            "gc-time-warn-threshold", 0.10));
    }
}
