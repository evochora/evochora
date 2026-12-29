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
        metadata-poll-interval-ms = 100
        metadata-max-poll-duration-ms = 5000
        insert-batch-size = 3
        flush-timeout-ms = 2000
        poll-interval-ms = 1000
        max-poll-duration-ms = 300000
        shutdown-timeout = 5
        """);

    @ParameterizedTest
    @ValueSource(strings = {"metadata-poll-interval-ms", "metadata-max-poll-duration-ms", "insert-batch-size",
        "flush-timeout-ms", "poll-interval-ms", "max-poll-duration-ms",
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
    @CsvSource({"insert-batch-size, 0, 1", "flush-timeout-ms, 0, 1", "max-retries, -1, 0"})
    void aValueBelowItsBoundIsRejected(String setting, int value, int bound) {
        assertThatThrownBy(() -> new EnvironmentIndexer<>("test",
                ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be at least " + bound + ", but was " + value);
    }
}
