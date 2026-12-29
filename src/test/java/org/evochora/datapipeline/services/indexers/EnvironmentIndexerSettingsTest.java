package org.evochora.datapipeline.services.indexers;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.datapipeline.TestBindings;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link EnvironmentIndexer} takes no setting for granted but the run to index, rejects a
 * value that breaks a rule and rejects a setting it does not know.
 */
@Tag("unit")
class EnvironmentIndexerSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        run-id = "20260101-run"
        metadata-poll-interval = 100ms
        metadata-max-poll-duration = 5000ms
        insert-batch-size = 3
        flush-timeout = 2000ms
        poll-interval = 1000ms
        max-poll-duration = 300000ms
        shutdown-timeout = 5s
        """);

    @ParameterizedTest
    @ValueSource(strings = {"metadata-poll-interval", "metadata-max-poll-duration", "insert-batch-size",
        "flush-timeout", "poll-interval", "max-poll-duration",
        "shutdown-timeout"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new EnvironmentIndexer<>("test", COMPLETE.withoutPath(setting), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new EnvironmentIndexer<>("test",
                ConfigFactory.parseString("insertBatchSize = 1").withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'insertBatchSize'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }

    @ParameterizedTest
    @CsvSource({"insert-batch-size, 0, 1", "flush-timeout, 0, 1ms", "poll-interval, 0, 1ms",
        "metadata-poll-interval, 0, 1ms", "max-retries, -1, 0"})
    void aValueBelowItsBoundIsRejected(String setting, String value, String bound) {
        assertThatThrownBy(() -> new EnvironmentIndexer<>("test",
                ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be at least " + bound + ", but was " + value);
    }
}
