package org.evochora.datapipeline.resources.queues;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link InMemoryBlockingQueueOptions} reads every option of a queue resource, takes
 * none for granted, rejects a value outside its range and rejects an option it does not know.
 */
@Tag("unit")
class InMemoryBlockingQueueOptionsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        capacity = 10
        metrics-window-seconds = 30
        coalescing-delay-ms = 500
        disable-timestamps = true
        estimated-bytes-per-item = 1024
        """);

    @Test
    void readsEveryOption() {
        InMemoryBlockingQueueOptions options = InMemoryBlockingQueueOptions.fromConfig("metadata-queue", COMPLETE);

        assertThat(options.capacity()).isEqualTo(10);
        assertThat(options.metricsWindowSeconds()).isEqualTo(30);
        assertThat(options.coalescingDelayMs()).isEqualTo(500);
        assertThat(options.disableTimestamps()).isTrue();
        assertThat(options.estimatedBytesPerItem()).isEqualTo(1024);
    }

    @ParameterizedTest
    @ValueSource(strings = {"capacity", "metrics-window-seconds", "coalescing-delay-ms", "disable-timestamps",
        "estimated-bytes-per-item"})
    void aMissingOptionIsNamed(String option) {
        assertThatThrownBy(() -> InMemoryBlockingQueueOptions.fromConfig("metadata-queue", COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'metadata-queue': setting '" + option + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void theCapacityHasToBePositive(int capacity) {
        assertThatThrownBy(() -> InMemoryBlockingQueueOptions.fromConfig("metadata-queue",
                ConfigFactory.parseString("capacity = " + capacity).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("capacity must be positive for resource 'metadata-queue'.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"coalescing-delay-ms", "estimated-bytes-per-item"})
    void aNegativeValueIsRejected(String option) {
        assertThatThrownBy(() -> InMemoryBlockingQueueOptions.fromConfig("metadata-queue",
                ConfigFactory.parseString(option + " = -1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(option + " cannot be negative for resource 'metadata-queue'.");
    }

    @Test
    void anUnknownOptionIsNamed() {
        assertThatThrownBy(() -> InMemoryBlockingQueueOptions.fromConfig("metadata-queue",
                ConfigFactory.parseString("coalescingDelayMs = 1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Queue resource 'metadata-queue': unknown setting 'coalescingDelayMs' (");
    }
}
