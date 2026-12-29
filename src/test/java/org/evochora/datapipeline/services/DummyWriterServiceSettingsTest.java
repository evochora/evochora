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
 * Tests that {@link DummyWriterService} takes no setting for granted and rejects a setting it does not
 * know.
 */
@Tag("unit")
class DummyWriterServiceSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        write-interval = 50ms
        chunks-per-write = 10
        ticks-per-chunk = 20
        max-writes = 7
        run-id-prefix = "test"
        shutdown-timeout = 5s
        """);

    @ParameterizedTest
    @ValueSource(strings = {"write-interval", "chunks-per-write", "ticks-per-chunk", "max-writes", "run-id-prefix",
        "shutdown-timeout"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new DummyWriterService("test", COMPLETE.withoutPath(setting), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new DummyWriterService("test",
                ConfigFactory.parseString("maxWrites = 1").withFallback(COMPLETE), TestBindings.of(Map.of())))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'maxWrites'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }
}
