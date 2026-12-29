package org.evochora.datapipeline.services;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.datapipeline.TestBindings;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link DummyReaderService} takes no setting for granted and rejects a setting it does not
 * know.
 */
@Tag("unit")
class DummyReaderServiceSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        run-id-prefix = "test"
        poll-interval = 50ms
        validate-data = true
        max-files = 7
        shutdown-timeout = 5s
        """);

    @ParameterizedTest
    @ValueSource(strings = {"run-id-prefix", "poll-interval", "validate-data", "max-files", "shutdown-timeout"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new DummyReaderService("test", COMPLETE.withoutPath(setting), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new DummyReaderService("test",
                ConfigFactory.parseString("maxFiles = 1").withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'maxFiles'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }
}
