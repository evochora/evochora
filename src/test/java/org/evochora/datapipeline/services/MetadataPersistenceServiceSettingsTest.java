package org.evochora.datapipeline.services;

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
 * Tests that {@link MetadataPersistenceService} takes no setting for granted, rejects a value that
 * breaks a rule and rejects a setting it does not know.
 */
@Tag("unit")
class MetadataPersistenceServiceSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        retry-backoff = 100ms
        max-retry-backoff = 60000ms
        shutdown-timeout = 5s
        """);

    @ParameterizedTest
    @ValueSource(strings = {"retry-backoff", "max-retry-backoff", "shutdown-timeout"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new MetadataPersistenceService("test", COMPLETE.withoutPath(setting), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new MetadataPersistenceService("test",
                ConfigFactory.parseString("maxRetries = 1").withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'maxRetries'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }

    @ParameterizedTest
    @CsvSource({"retry-backoff, 0, 1ms", "max-retry-backoff, 0, 1ms", "max-retries, -1, 0"})
    void aValueBelowItsBoundIsRejected(String setting, String value, String bound) {
        assertThatThrownBy(() -> new MetadataPersistenceService("test",
                ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be at least " + bound + ", but was " + value);
    }

    @Test
    void aLongestWaitBelowTheFirstIsRejected() {
        assertThatThrownBy(() -> new MetadataPersistenceService("test",
                ConfigFactory.parseString("max-retry-backoff = 99ms").withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'max-retry-backoff' must not be smaller than 'retry-backoff', but was 99ms and 100ms");
    }
}
