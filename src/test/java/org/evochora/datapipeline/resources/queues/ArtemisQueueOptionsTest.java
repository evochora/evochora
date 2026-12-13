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
 * Tests that {@link ArtemisQueueOptions} reads every option of a queue resource, takes none for
 * granted and rejects a value outside its range.
 */
@Tag("unit")
class ArtemisQueueOptionsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        brokerUrl = "vm://1"
        username = "tester"
        password = "secret"
        queueName = "chunks"
        maxSizeBytes = 100000
        producerWindowSize = 0
        coalescingDelayMs = 500
        metricsWindowSeconds = 30
        estimatedBytesPerItem = 0
        """);

    @Test
    void readsEveryOption() {
        assertThat(ArtemisQueueOptions.fromConfig("tick-queue", COMPLETE)).isEqualTo(
            new ArtemisQueueOptions("vm://1", "tester", "secret", "chunks", 100000, 0, 500, 30, 0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"brokerUrl", "username", "password", "queueName", "maxSizeBytes",
        "producerWindowSize", "coalescingDelayMs", "metricsWindowSeconds", "estimatedBytesPerItem"})
    void aMissingOptionIsNamed(String option) {
        assertThatThrownBy(() -> ArtemisQueueOptions.fromConfig("tick-queue", COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'tick-queue': setting '" + option + "' is missing");
    }

    @Test
    void aSizeLimitHasToBePositive() {
        assertThatThrownBy(() -> ArtemisQueueOptions.fromConfig("tick-queue",
                ConfigFactory.parseString("maxSizeBytes = 0").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("maxSizeBytes must be positive for resource 'tick-queue'.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"producerWindowSize", "coalescingDelayMs", "estimatedBytesPerItem"})
    void aNegativeValueIsRejected(String option) {
        assertThatThrownBy(() -> ArtemisQueueOptions.fromConfig("tick-queue",
                ConfigFactory.parseString(option + " = -1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(option + " cannot be negative for resource 'tick-queue'.");
    }
}
