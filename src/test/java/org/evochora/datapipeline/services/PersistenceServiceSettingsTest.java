package org.evochora.datapipeline.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link PersistenceService.Settings} reads every setting of the service, takes none for
 * granted, rejects a value that breaks a rule and rejects a setting it does not know.
 */
@Tag("unit")
class PersistenceServiceSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        max-batch-size = 10
        batch-timeout-seconds = 30
        retry-backoff-ms = 100
        max-retry-backoff-ms = 60000
        shutdown-timeout = 5
        """);

    @Test
    void readsEverySetting() {
        PersistenceService.Settings settings = read(COMPLETE);

        assertThat(settings.maxBatchSize).isEqualTo(10);
        assertThat(settings.batchTimeoutSeconds).isEqualTo(30);
        assertThat(settings.retryBackoffMs).isEqualTo(100);
        assertThat(settings.maxRetryBackoffMs).isEqualTo(60000);
        assertThat(settings.base.shutdownTimeoutSeconds).isEqualTo(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"max-batch-size", "batch-timeout-seconds", "retry-backoff-ms", "max-retry-backoff-ms",
        "shutdown-timeout"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new PersistenceService("test", COMPLETE.withoutPath(setting), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new PersistenceService("test",
                ConfigFactory.parseString("maxBatchSize = 1").withFallback(COMPLETE), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'maxBatchSize'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }

    @ParameterizedTest
    @CsvSource({"max-batch-size, 0, 1", "batch-timeout-seconds, 0, 1", "retry-backoff-ms, 0, 1", "max-retry-backoff-ms, 0, 1"})
    void aValueBelowItsBoundIsRejected(String setting, int value, int bound) {
        assertThatThrownBy(() -> new PersistenceService("test",
                ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be at least " + bound + ", but was " + value);
    }

    @Test
    void aLongestWaitBelowTheFirstIsRejected() {
        assertThatThrownBy(() -> new PersistenceService("test",
                ConfigFactory.parseString("max-retry-backoff-ms = 99").withFallback(COMPLETE), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'max-retry-backoff-ms' must not be smaller than 'retry-backoff-ms', but was 99 and 100");
    }

    @Test
    void aLongestWaitEqualToTheFirstIsTaken() {
        assertThat(read(ConfigFactory.parseString("max-retry-backoff-ms = 100").withFallback(COMPLETE)).maxRetryBackoffMs)
            .isEqualTo(100);
    }

    private static PersistenceService.Settings read(Config config) {
        return new PersistenceService.Settings(ConfigReader.ofEntryWithoutKeyCheck(config));
    }
}
