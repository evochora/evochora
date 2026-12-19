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
 * granted, rejects a value outside its range and rejects an option it does not know.
 */
@Tag("unit")
class ArtemisQueueOptionsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        broker-url = "vm://1"
        username = "tester"
        password = "secret"
        queue-name = "chunks"
        max-size-bytes = 100000
        producer-window-size = 0
        coalescing-delay-ms = 500
        metrics-window-seconds = 30
        metrics-refresh-interval-ms = 5000
        estimated-bytes-per-item = 0
        compression {
            enabled = true
            codec = "zstd"
            level = 5
        }
        empty-on-start = false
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
        assertThat(options.metricsRefreshIntervalMs()).isEqualTo(5000);
        assertThat(options.estimatedBytesPerItem()).isZero();
        assertThat(options.compression().getName()).isEqualTo("zstd");
        assertThat(options.compression().getLevel()).isEqualTo(5);
        assertThat(options.emptyOnStart()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"broker-url", "username", "password", "queue-name", "max-size-bytes",
        "producer-window-size", "coalescing-delay-ms", "metrics-window-seconds", "metrics-refresh-interval-ms",
        "estimated-bytes-per-item", "compression.enabled", "compression.codec", "compression.level", "empty-on-start"})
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
                ConfigFactory.parseString("max-size-bytes = 0").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("max-size-bytes must be positive for resource 'tick-queue'.");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aRefreshIntervalHasToBePositive(int millis) {
        assertThatThrownBy(() -> ArtemisQueueOptions.fromConfig("tick-queue",
                ConfigFactory.parseString("metrics-refresh-interval-ms = " + millis).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("metrics-refresh-interval-ms must be positive for resource 'tick-queue'.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"producer-window-size", "coalescing-delay-ms", "estimated-bytes-per-item"})
    void aNegativeValueIsRejected(String option) {
        assertThatThrownBy(() -> ArtemisQueueOptions.fromConfig("tick-queue",
                ConfigFactory.parseString(option + " = -1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(option + " cannot be negative for resource 'tick-queue'.");
    }

    @Test
    void anUnknownOptionIsNamed() {
        assertThatThrownBy(() -> ArtemisQueueOptions.fromConfig("tick-queue",
                ConfigFactory.parseString("maxSizeBytes = 1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Queue resource 'tick-queue': unknown setting 'maxSizeBytes' (");
    }

    @Test
    void anUnknownOptionOfTheCompressionIsNamedByItsPath() {
        assertThatThrownBy(() -> ArtemisQueueOptions.fromConfig("tick-queue",
                ConfigFactory.parseString("compression.algorithm = zstd").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Queue resource 'tick-queue': unknown setting 'compression.algorithm' (");
    }
}
