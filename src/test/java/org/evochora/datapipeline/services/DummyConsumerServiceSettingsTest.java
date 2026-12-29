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
 * Tests that {@link DummyConsumerService} takes no setting for granted, rejects a value that breaks a
 * rule and rejects a setting it does not know.
 */
@Tag("unit")
class DummyConsumerServiceSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        processing-delay-ms = 50
        log-received-messages = true
        max-messages = 100
        metrics-window-seconds = 30
        max-retries = 3
        shutdown-timeout = 5
        """);

    @ParameterizedTest
    @ValueSource(strings = {"processing-delay-ms", "log-received-messages", "max-messages", "metrics-window-seconds",
        "max-retries", "shutdown-timeout"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new DummyConsumerService<>("test", COMPLETE.withoutPath(setting), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new DummyConsumerService<>("test",
                ConfigFactory.parseString("maxMessages = 1").withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'maxMessages'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }

    @ParameterizedTest
    @CsvSource({"metrics-window-seconds, 0, 1"})
    void aValueBelowItsBoundIsRejected(String setting, int value, int bound) {
        assertThatThrownBy(() -> new DummyConsumerService<>("test",
                ConfigFactory.parseString(setting + " = " + value).withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be at least " + bound + ", but was " + value);
    }
}
