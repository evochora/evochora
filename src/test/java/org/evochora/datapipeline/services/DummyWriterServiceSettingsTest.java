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
 * Tests that {@link DummyWriterService.Settings} reads every setting of the service, takes none for
 * granted and rejects a setting it does not know.
 */
@Tag("unit")
class DummyWriterServiceSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        interval-ms = 50
        chunks-per-write = 10
        ticks-per-chunk = 20
        max-writes = 7
        run-id-prefix = "test"
        shutdown-timeout = 5
        """);

    @Test
    void readsEverySetting() {
        DummyWriterService.Settings settings = read(COMPLETE);

        assertThat(settings.intervalMs).isEqualTo(50);
        assertThat(settings.chunksPerWrite).isEqualTo(10);
        assertThat(settings.ticksPerChunk).isEqualTo(20);
        assertThat(settings.maxWrites).isEqualTo(7);
        assertThat(settings.runIdPrefix).isEqualTo("test");
        assertThat(settings.base.shutdownTimeoutSeconds).isEqualTo(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"interval-ms", "chunks-per-write", "ticks-per-chunk", "max-writes", "run-id-prefix",
        "shutdown-timeout"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new DummyWriterService("test", COMPLETE.withoutPath(setting), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new DummyWriterService("test",
                ConfigFactory.parseString("maxWrites = 1").withFallback(COMPLETE), Map.of()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'maxWrites'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }

    private static DummyWriterService.Settings read(Config config) {
        return new DummyWriterService.Settings(ConfigReader.ofEntryWithoutKeyCheck(config));
    }
}
