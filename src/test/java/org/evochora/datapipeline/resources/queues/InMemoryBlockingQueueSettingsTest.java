package org.evochora.datapipeline.resources.queues;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link InMemoryBlockingQueue.Settings} reads every setting of a queue resource, takes
 * none for granted, rejects a value outside its range and rejects a setting it does not know.
 */
@Tag("unit")
class InMemoryBlockingQueueSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        capacity = 10
        metrics-window-seconds = 30
        coalescing-delay-ms = 500
        disable-timestamps = true
        estimated-bytes-per-item = 1024
        """);

    @Test
    void readsEverySetting() {
        InMemoryBlockingQueue.Settings settings = read(COMPLETE);

        assertThat(settings.capacity).isEqualTo(10);
        assertThat(settings.base.metricsWindowSeconds).isEqualTo(30);
        assertThat(settings.coalescingDelayMs).isEqualTo(500);
        assertThat(settings.disableTimestamps).isTrue();
        assertThat(settings.estimatedBytesPerItem).isEqualTo(1024);
    }

    @ParameterizedTest
    @ValueSource(strings = {"capacity", "metrics-window-seconds", "coalescing-delay-ms", "disable-timestamps",
        "estimated-bytes-per-item"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new InMemoryBlockingQueue<>("metadata-queue", COMPLETE.withoutPath(setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'metadata-queue': setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void theCapacityHasToBePositive(int capacity) {
        assertThatThrownBy(() -> new InMemoryBlockingQueue<>("metadata-queue",
                ConfigFactory.parseString("capacity = " + capacity).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'metadata-queue': setting 'capacity' must be at least 1, but was " + capacity);
    }

    @ParameterizedTest
    @ValueSource(strings = {"coalescing-delay-ms", "estimated-bytes-per-item"})
    void aNegativeValueIsRejected(String setting) {
        assertThatThrownBy(() -> new InMemoryBlockingQueue<>("metadata-queue",
                ConfigFactory.parseString(setting + " = -1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'metadata-queue': setting '" + setting + "' must be at least 0, but was -1");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new InMemoryBlockingQueue<>("metadata-queue",
                ConfigFactory.parseString("coalescingDelayMs = 1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Queue resource 'metadata-queue': unknown setting 'coalescingDelayMs' (")
            .hasMessageContaining("metrics-window-seconds");
    }

    private static InMemoryBlockingQueue.Settings read(Config config) {
        return new InMemoryBlockingQueue.Settings(new ConfigReader("Queue resource 'metadata-queue'", config));
    }
}
