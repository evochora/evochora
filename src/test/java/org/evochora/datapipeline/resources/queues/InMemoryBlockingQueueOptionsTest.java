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
 * none for granted and rejects a value outside its range.
 */
@Tag("unit")
class InMemoryBlockingQueueOptionsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        capacity = 10
        metricsWindowSeconds = 30
        coalescingDelayMs = 500
        disableTimestamps = true
        estimatedBytesPerItem = 1024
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
    @ValueSource(strings = {"capacity", "metricsWindowSeconds", "coalescingDelayMs", "disableTimestamps",
        "estimatedBytesPerItem"})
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
    @ValueSource(strings = {"coalescingDelayMs", "estimatedBytesPerItem"})
    void aNegativeValueIsRejected(String option) {
        assertThatThrownBy(() -> InMemoryBlockingQueueOptions.fromConfig("metadata-queue",
                ConfigFactory.parseString(option + " = -1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(option + " cannot be negative for resource 'metadata-queue'.");
    }
}
