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
 * Tests that {@link ArtemisQueueSettings} reads every setting of a queue resource, takes none for
 * granted, rejects a value outside its range and rejects a setting it does not know.
 */
@Tag("unit")
class ArtemisQueueSettingsTest {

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
    void readsEverySetting() {
        ArtemisQueueSettings settings = ArtemisQueueSettings.fromConfig("tick-queue", COMPLETE);

        assertThat(settings.brokerUrl()).isEqualTo("vm://1");
        assertThat(settings.username()).isEqualTo("tester");
        assertThat(settings.password()).isEqualTo("secret");
        assertThat(settings.queueName()).isEqualTo("chunks");
        assertThat(settings.maxSizeBytes()).isEqualTo(100000);
        assertThat(settings.producerWindowSize()).isZero();
        assertThat(settings.coalescingDelayMs()).isEqualTo(500);
        assertThat(settings.metricsWindowSeconds()).isEqualTo(30);
        assertThat(settings.metricsRefreshIntervalMs()).isEqualTo(5000);
        assertThat(settings.estimatedBytesPerItem()).isZero();
        assertThat(settings.compression().getName()).isEqualTo("zstd");
        assertThat(settings.compression().getLevel()).isEqualTo(5);
        assertThat(settings.emptyOnStart()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"broker-url", "username", "password", "queue-name", "max-size-bytes",
        "producer-window-size", "coalescing-delay-ms", "metrics-window-seconds", "metrics-refresh-interval-ms",
        "estimated-bytes-per-item", "compression.enabled", "compression.codec", "compression.level", "empty-on-start"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> ArtemisQueueSettings.fromConfig("tick-queue", COMPLETE.withoutPath(setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'tick-queue': setting '" + setting + "' is missing");
    }

    @Test
    void aQueueWithoutCompressionNeedsNeitherCodecNorLevel() {
        ArtemisQueueSettings settings = ArtemisQueueSettings.fromConfig("tick-queue",
            ConfigFactory.parseString("compression { enabled = false }").withFallback(COMPLETE.withoutPath("compression")));

        assertThat(settings.compression().getName()).isEqualTo("none");
    }

    @Test
    void anUnknownCodecIsRejected() {
        assertThatThrownBy(() -> ArtemisQueueSettings.fromConfig("tick-queue",
                ConfigFactory.parseString("compression.codec = lzma").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("lzma");
    }

    @Test
    void aSizeLimitHasToBePositive() {
        assertThatThrownBy(() -> ArtemisQueueSettings.fromConfig("tick-queue",
                ConfigFactory.parseString("max-size-bytes = 0").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("max-size-bytes must be positive for resource 'tick-queue'.");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aRefreshIntervalHasToBePositive(int millis) {
        assertThatThrownBy(() -> ArtemisQueueSettings.fromConfig("tick-queue",
                ConfigFactory.parseString("metrics-refresh-interval-ms = " + millis).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("metrics-refresh-interval-ms must be positive for resource 'tick-queue'.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"producer-window-size", "coalescing-delay-ms", "estimated-bytes-per-item"})
    void aNegativeValueIsRejected(String setting) {
        assertThatThrownBy(() -> ArtemisQueueSettings.fromConfig("tick-queue",
                ConfigFactory.parseString(setting + " = -1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(setting + " cannot be negative for resource 'tick-queue'.");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> ArtemisQueueSettings.fromConfig("tick-queue",
                ConfigFactory.parseString("maxSizeBytes = 1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Queue resource 'tick-queue': unknown setting 'maxSizeBytes' (");
    }

    @Test
    void anUnknownSettingOfTheCompressionIsNamedByItsPath() {
        assertThatThrownBy(() -> ArtemisQueueSettings.fromConfig("tick-queue",
                ConfigFactory.parseString("compression.algorithm = zstd").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Queue resource 'tick-queue': unknown setting 'compression.algorithm' (");
    }
}
