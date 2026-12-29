package org.evochora.datapipeline.resources.queues;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link InMemoryBlockingQueue} takes no setting for granted, rejects a value outside its
 * range and rejects a setting it does not know.
 */
@Tag("unit")
class InMemoryBlockingQueueSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        capacity = 10
        metrics-window = 30s
        coalescing-delay = 500ms
        disable-timestamps = true
        estimated-item-size = 1024
        """);

    @ParameterizedTest
    @ValueSource(strings = {"capacity", "metrics-window", "coalescing-delay", "disable-timestamps",
        "estimated-item-size"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new InMemoryBlockingQueue<>("metadata-queue", COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void theCapacityHasToBePositive(int capacity) {
        assertThatThrownBy(() -> new InMemoryBlockingQueue<>("metadata-queue",
                ConfigFactory.parseString("capacity = " + capacity).withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'capacity' must be at least 1, but was " + capacity);
    }

    @ParameterizedTest
    @CsvSource({"coalescing-delay, -1ms, 0ms", "estimated-item-size, -1, 0"})
    void aNegativeValueIsRejected(String setting, String value, String bound) {
        assertThatThrownBy(() -> new InMemoryBlockingQueue<>("metadata-queue",
                ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be at least " + bound + ", but was " + value);
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new InMemoryBlockingQueue<>("metadata-queue",
                ConfigFactory.parseString("coalescingDelayMs = 1").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'coalescingDelayMs'. Known settings: ")
            .hasMessageContaining("metrics-window");
    }
}
