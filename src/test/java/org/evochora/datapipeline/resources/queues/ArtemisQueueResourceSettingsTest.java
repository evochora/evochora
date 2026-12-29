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
 * Tests that {@link ArtemisQueueResource} takes no setting for granted, rejects a value outside its
 * range and rejects a setting it does not know.
 */
@Tag("unit")
class ArtemisQueueResourceSettingsTest {

    /** A server no test starts, so that a resource with complete settings finds no broker. */
    private static final int SERVER_ID = 947;

    private static final Config COMPLETE = ConfigFactory.parseString("""
        broker-url = "vm://947"
        username = "tester"
        password = "secret"
        queue-name = "chunks"
        max-size = 100000
        producer-window-size = 0
        coalescing-delay = 500ms
        metrics-window = 30s
        metrics-refresh-interval = 5000ms
        estimated-item-size = 0
        compression {
            enabled = true
            codec = "zstd"
            level = 5
        }
        empty-on-start = false
        """);

    @ParameterizedTest
    @ValueSource(strings = {"broker-url", "username", "password", "queue-name", "max-size",
        "producer-window-size", "coalescing-delay", "metrics-window", "metrics-refresh-interval",
        "estimated-item-size", "compression.enabled", "compression.codec", "compression.level", "empty-on-start"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue", COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void aQueueWithoutCompressionNeedsNeitherCodecNorLevel() {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue",
                ConfigFactory.parseString("compression { enabled = false }").withFallback(COMPLETE.withoutPath("compression"))))
            .as("the settings are taken, and only the broker they name is missing")
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("no broker with server-id=" + SERVER_ID + " is running");
    }

    @Test
    void anUnknownCodecIsRejected() {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue",
                ConfigFactory.parseString("compression.codec = lzma").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageContaining("lzma");
    }

    @Test
    void aSizeLimitHasToBePositive() {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue",
                ConfigFactory.parseString("max-size = 0").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'max-size' must be at least 1, but was 0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1ms"})
    void aRefreshIntervalHasToBePositive(String interval) {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue",
                ConfigFactory.parseString("metrics-refresh-interval = " + interval).withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'metrics-refresh-interval' must be at least 1ms, but was "
                + interval);
    }

    @ParameterizedTest
    @CsvSource({"producer-window-size, -1, 0", "coalescing-delay, -1ms, 0ms", "estimated-item-size, -1, 0"})
    void aNegativeValueIsRejected(String setting, String value, String bound) {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue",
                ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be at least " + bound + ", but was " + value);
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue",
                ConfigFactory.parseString("maxSizeBytes = 1").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'maxSizeBytes'. Known settings: ")
            .hasMessageContaining("metrics-window");
    }

    @Test
    void anUnknownSettingOfTheCompressionIsNamedByItsPath() {
        assertThatThrownBy(() -> new ArtemisQueueResource<>("tick-queue",
                ConfigFactory.parseString("compression.algorithm = zstd").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'compression.algorithm'. Known settings: ");
    }
}
