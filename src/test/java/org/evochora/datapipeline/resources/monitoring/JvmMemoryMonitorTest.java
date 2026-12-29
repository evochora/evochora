package org.evochora.datapipeline.resources.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link JvmMemoryMonitor} reads every setting of its block, takes none for granted, rejects
 * a value outside its range and a setting it does not know, and starts and stops its background sampler.
 */
@Tag("unit")
class JvmMemoryMonitorTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        metrics-window = 30s
        sample-interval = 0
        gc-time-warn-threshold = 0.25
        """);

    @Test
    void reportsTheWindowAndTheSampleIntervalItWasConfiguredWith() throws Exception {
        try (JvmMemoryMonitor monitor = new JvmMemoryMonitor("jvm-memory", COMPLETE)) {
            Map<String, Number> metrics = monitor.getMetrics();

            assertThat(metrics.get("metrics_window_ms")).isEqualTo(30_000L);
            assertThat(metrics.get("metrics_sample_interval_ms")).isEqualTo(0L);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"metrics-window", "sample-interval", "gc-time-warn-threshold"})
    void aMissingSettingIsNamed(String setting) {
        assertRejected(COMPLETE.withoutPath(setting), "setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @CsvSource({"metrics-window, -1s, 0s", "sample-interval, -1ms, 0ms"})
    void aNegativeValueIsRejected(String setting, String value, String bound) {
        assertRejected(with(setting + " = " + value),
            "setting '" + setting + "' must be at least " + bound + ", but was " + value);
    }

    @Test
    void theWindowTakesOnlyWholeSeconds() {
        assertRejected(with("metrics-window = 1500ms"),
            "setting 'metrics-window' must be a whole number of seconds, but was 1500ms");
    }

    @Test
    void theSampleIntervalTakesMilliseconds() throws Exception {
        try (JvmMemoryMonitor monitor = new JvmMemoryMonitor("jvm-memory", with("sample-interval = 1500ms"))) {
            assertThat(monitor.getMetrics().get("metrics_sample_interval_ms")).isEqualTo(1500L);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "1", "-0.1", "1.5"})
    void theThresholdHasToBeAShareOfTheTime(String threshold) {
        assertRejected(with("gc-time-warn-threshold = " + threshold),
            "setting 'gc-time-warn-threshold' must lie between 0 and 1, both excluded, but was "
                + Double.parseDouble(threshold));
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new JvmMemoryMonitor("jvm-memory", with("windowSeconds = 1")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'windowSeconds'. Known settings: ");
    }

    @Test
    void startsAndClosesWithBackgroundSampling() throws Exception {
        JvmMemoryMonitor monitor = new JvmMemoryMonitor("jvm-memory",
            with("metrics-window = 60s, sample-interval = 1500ms"));

        monitor.close();

        assertThat(monitor.isHealthy()).isTrue();
    }

    private static Config with(String settings) {
        return ConfigFactory.parseString(settings).withFallback(COMPLETE);
    }

    private static void assertRejected(Config settings, String message) {
        assertThatThrownBy(() -> new JvmMemoryMonitor("jvm-memory", settings))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage(message);
    }
}
