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
        metricsRefreshIntervalSeconds = 5
        estimatedBytesPerItem = 0
        compression {
            enabled = true
            codec = "zstd"
            level = 5
        }
        emptyOnStart = false
        """);

    @Test
    void readsEveryOption() {
        ArtemisQueueOptions options = ArtemisQueueOptions.fromConfig("tick-queue", COMPLETE);

        assertThat(options.brokerUrl()).isEqualTo("vm://1");
        assertThat(options.username()).isEqualTo("tester");
        assertThat(options.password()).isEqualTo("secret");
        assertThat(options.queueName()).isEqualTo("chunks");
        assertThat(options.maxSizeBytes()).isEqualTo(100000);
        assertThat(options.producerWindowSize()).isZero();
        assertThat(options.coalescingDelayMs()).isEqualTo(500);
        assertThat(options.metricsWindowSeconds()).isEqualTo(30);
        assertThat(options.metricsRefreshIntervalSeconds()).isEqualTo(5);
        assertThat(options.estimatedBytesPerItem()).isZero();
        assertThat(options.compression().getName()).isEqualTo("zstd");
        assertThat(options.compression().getLevel()).isEqualTo(5);
        assertThat(options.emptyOnStart()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"brokerUrl", "username", "password", "queueName", "maxSizeBytes",
        "producerWindowSize", "coalescingDelayMs", "metricsWindowSeconds", "metricsRefreshIntervalSeconds",
        "estimatedBytesPerItem", "compression.enabled", "compression.codec", "compression.level", "emptyOnStart"})
    void aMissingOptionIsNamed(String option) {
        assertThatThrownBy(() -> ArtemisQueueOptions.fromConfig("tick-queue", COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'tick-queue': setting '" + option + "' is missing");
    }

    @Test
    void aQueueWithoutCompressionNeedsNeitherCodecNorLevel() {
        ArtemisQueueOptions options = ArtemisQueueOptions.fromConfig("tick-queue",
            ConfigFactory.parseString("compression { enabled = false }").withFallback(COMPLETE.withoutPath("compression")));

        assertThat(options.compression().getName()).isEqualTo("none");
    }

    @Test
    void anUnknownCodecIsRejected() {
        assertThatThrownBy(() -> ArtemisQueueOptions.fromConfig("tick-queue",
                ConfigFactory.parseString("compression.codec = lzma").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("lzma");
    }

    @Test
    void aSizeLimitHasToBePositive() {
        assertThatThrownBy(() -> ArtemisQueueOptions.fromConfig("tick-queue",
                ConfigFactory.parseString("maxSizeBytes = 0").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("maxSizeBytes must be positive for resource 'tick-queue'.");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aRefreshIntervalHasToBePositive(int seconds) {
        assertThatThrownBy(() -> ArtemisQueueOptions.fromConfig("tick-queue",
                ConfigFactory.parseString("metricsRefreshIntervalSeconds = " + seconds).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("metricsRefreshIntervalSeconds must be positive for resource 'tick-queue'.");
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
