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
 * Tests that {@link ArtemisQueueResource.Settings} reads every setting of a queue resource, takes none for
 * granted, rejects a value outside its range and rejects a setting it does not know.
 */
@Tag("unit")
class ArtemisQueueResourceSettingsTest {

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
        ArtemisQueueResource.Settings settings = read(COMPLETE);

        assertThat(settings.brokerUrl).isEqualTo("vm://1");
        assertThat(settings.username).isEqualTo("tester");
        assertThat(settings.password).isEqualTo("secret");
        assertThat(settings.queueName).isEqualTo("chunks");
        assertThat(settings.maxSizeBytes).isEqualTo(100000);
        assertThat(settings.producerWindowSize).isZero();
        assertThat(settings.coalescingDelayMs).isEqualTo(500);
        assertThat(settings.base.metricsWindowSeconds).isEqualTo(30);
        assertThat(settings.metricsRefreshIntervalMs).isEqualTo(5000);
        assertThat(settings.estimatedBytesPerItem).isZero();
        assertThat(settings.compression.getName()).isEqualTo("zstd");
        assertThat(settings.compression.getLevel()).isEqualTo(5);
        assertThat(settings.emptyOnStart).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"broker-url", "username", "password", "queue-name", "max-size-bytes",
        "producer-window-size", "coalescing-delay-ms", "metrics-window-seconds", "metrics-refresh-interval-ms",
        "estimated-bytes-per-item", "compression.enabled", "compression.codec", "compression.level", "empty-on-start"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue", COMPLETE.withoutPath(setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'tick-queue': setting '" + setting + "' is missing");
    }

    @Test
    void aQueueWithoutCompressionNeedsNeitherCodecNorLevel() {
        ArtemisQueueResource.Settings settings = read(
            ConfigFactory.parseString("compression { enabled = false }").withFallback(COMPLETE.withoutPath("compression")));

        assertThat(settings.compression.getName()).isEqualTo("none");
    }

    @Test
    void anUnknownCodecIsRejected() {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue",
                ConfigFactory.parseString("compression.codec = lzma").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("lzma");
    }

    @Test
    void aSizeLimitHasToBePositive() {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue",
                ConfigFactory.parseString("max-size-bytes = 0").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'tick-queue': setting 'max-size-bytes' must be at least 1, but was 0");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aRefreshIntervalHasToBePositive(int millis) {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue",
                ConfigFactory.parseString("metrics-refresh-interval-ms = " + millis).withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'tick-queue': setting 'metrics-refresh-interval-ms' must be at least 1, but was "
                + millis);
    }

    @ParameterizedTest
    @ValueSource(strings = {"producer-window-size", "coalescing-delay-ms", "estimated-bytes-per-item"})
    void aNegativeValueIsRejected(String setting) {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue",
                ConfigFactory.parseString(setting + " = -1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Queue resource 'tick-queue': setting '" + setting + "' must be at least 0, but was -1");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue",
                ConfigFactory.parseString("maxSizeBytes = 1").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Queue resource 'tick-queue': unknown setting 'maxSizeBytes' (")
            .hasMessageContaining("metrics-window-seconds");
    }

    @Test
    void anUnknownSettingOfTheCompressionIsNamedByItsPath() {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue",
                ConfigFactory.parseString("compression.algorithm = zstd").withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Queue resource 'tick-queue': unknown setting 'compression.algorithm' (");
    }

    private static ArtemisQueueResource.Settings read(Config config) {
        return new ArtemisQueueResource.Settings(new ConfigReader("Queue resource 'tick-queue'", config));
    }
}
