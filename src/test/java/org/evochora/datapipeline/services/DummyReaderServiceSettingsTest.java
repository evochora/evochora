package org.evochora.datapipeline.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link DummyReaderService.Settings} reads every setting of the service, takes none for
 * granted and rejects a setting it does not know.
 */
@Tag("unit")
class DummyReaderServiceSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        run-id-prefix = "test"
        interval-ms = 50
        validate-data = true
        max-files = 7
        shutdown-timeout = 5
        """);

    @Test
    void readsEverySetting() {
        DummyReaderService.Settings settings = read(COMPLETE);

        assertThat(settings.runIdPrefix).isEqualTo("test");
        assertThat(settings.intervalMs).isEqualTo(50);
        assertThat(settings.validateData).isTrue();
        assertThat(settings.maxFiles).isEqualTo(7);
        assertThat(settings.base.shutdownTimeoutSeconds).isEqualTo(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"run-id-prefix", "interval-ms", "validate-data", "max-files", "shutdown-timeout"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new DummyReaderService("test", COMPLETE.withoutPath(setting), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new DummyReaderService("test",
                ConfigFactory.parseString("maxFiles = 1").withFallback(COMPLETE), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'maxFiles'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }

    private static DummyReaderService.Settings read(Config config) {
        return new DummyReaderService.Settings(ConfigReader.ofEntryWithoutKeyCheck(config));
    }
}
