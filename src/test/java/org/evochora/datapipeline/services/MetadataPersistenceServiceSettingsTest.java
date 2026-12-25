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
 * Tests that {@link MetadataPersistenceService.Settings} reads every setting of the service, takes none for
 * granted, rejects a value that breaks a rule and rejects a setting it does not know.
 */
@Tag("unit")
class MetadataPersistenceServiceSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        retry-backoff-ms = 100
        max-retry-backoff-ms = 60000
        max-retries = 3
        shutdown-timeout = 5
        """);

    @Test
    void readsEverySetting() {
        MetadataPersistenceService.Settings settings = read(COMPLETE);

        assertThat(settings.retryBackoffMs).isEqualTo(100);
        assertThat(settings.maxRetryBackoffMs).isEqualTo(60000);
        assertThat(settings.maxRetries).isEqualTo(3);
        assertThat(settings.base.shutdownTimeoutSeconds).isEqualTo(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"retry-backoff-ms", "max-retry-backoff-ms", "max-retries", "shutdown-timeout"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new MetadataPersistenceService("test", COMPLETE.withoutPath(setting), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new MetadataPersistenceService("test",
                ConfigFactory.parseString("maxRetries = 1").withFallback(COMPLETE), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'maxRetries'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }

    @ParameterizedTest
    @CsvSource({"retry-backoff-ms, 0, 1", "max-retry-backoff-ms, 0, 1", "max-retries, -1, 0"})
    void aValueBelowItsBoundIsRejected(String setting, int value, int bound) {
        assertThatThrownBy(() -> new MetadataPersistenceService("test",
                ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be at least " + bound + ", but was " + value);
    }

    @Test
    void aLongestWaitBelowTheFirstIsRejected() {
        assertThatThrownBy(() -> new MetadataPersistenceService("test",
                ConfigFactory.parseString("max-retry-backoff-ms = 99").withFallback(COMPLETE), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'max-retry-backoff-ms' must not be smaller than 'retry-backoff-ms', but was 99 and 100");
    }

    @Test
    void aLongestWaitEqualToTheFirstIsTaken() {
        assertThat(read(ConfigFactory.parseString("max-retry-backoff-ms = 100").withFallback(COMPLETE)).maxRetryBackoffMs)
            .isEqualTo(100);
    }

    private static MetadataPersistenceService.Settings read(Config config) {
        return new MetadataPersistenceService.Settings(ConfigReader.ofEntryWithoutKeyCheck(config));
    }
}
