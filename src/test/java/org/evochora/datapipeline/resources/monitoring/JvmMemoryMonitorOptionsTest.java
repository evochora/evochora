package org.evochora.datapipeline.resources.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link JvmMemoryMonitorOptions} reads every option of a monitor resource, takes none
 * for granted, rejects a value outside its range and rejects an option it does not know.
 */
@Tag("unit")
class JvmMemoryMonitorOptionsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        window-seconds = 30
        sample-interval-seconds = 5
        gc-time-warn-threshold = 0.25
        """);

    @Test
    void readsEveryOption() {
        JvmMemoryMonitorOptions options = JvmMemoryMonitorOptions.fromConfig("jvm-memory", COMPLETE);

        assertThat(options.windowSeconds()).isEqualTo(30);
        assertThat(options.sampleIntervalSeconds()).isEqualTo(5);
        assertThat(options.gcTimeWarnThreshold()).isEqualTo(0.25);
    }

    @ParameterizedTest
    @ValueSource(strings = {"window-seconds", "sample-interval-seconds", "gc-time-warn-threshold"})
    void aMissingOptionIsNamed(String option) {
        assertThatThrownBy(() -> JvmMemoryMonitorOptions.fromConfig("jvm-memory", COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("JVM memory monitor 'jvm-memory': setting '" + option + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"window-seconds", "sample-interval-seconds"})
    void aNegativeValueIsRejected(String option) {
        assertThatThrownBy(() -> JvmMemoryMonitorOptions.fromConfig("jvm-memory",
                ConfigFactory.parseString(option + " = -1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(option + " cannot be negative for resource 'jvm-memory'.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "1", "-0.1", "1.5"})
    void theThresholdHasToBeAShareOfTheTime(String threshold) {
        assertThatThrownBy(() -> JvmMemoryMonitorOptions.fromConfig("jvm-memory",
                ConfigFactory.parseString("gc-time-warn-threshold = " + threshold).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("gc-time-warn-threshold must lie between 0 and 1, both excluded, for resource 'jvm-memory'.");
    }

    @Test
    void anUnknownOptionIsNamed() {
        assertThatThrownBy(() -> JvmMemoryMonitorOptions.fromConfig("jvm-memory",
                ConfigFactory.parseString("windowSeconds = 1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("JVM memory monitor 'jvm-memory': unknown setting 'windowSeconds' (");
    }
}
