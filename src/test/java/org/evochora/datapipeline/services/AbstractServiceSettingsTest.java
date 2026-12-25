package org.evochora.datapipeline.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link AbstractService.Settings} reads every setting of the service, takes none for
 * granted and rejects a setting it does not know.
 */
@Tag("unit")
class AbstractServiceSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        shutdown-timeout = 5
        """);

    @Test
    void readsEverySetting() {
        AbstractService.Settings settings = read(COMPLETE);

        assertThat(settings.shutdownTimeoutSeconds).isEqualTo(5);
    }

    @Test
    void aMissingSettingIsNamed() {
        assertThatThrownBy(() -> read(COMPLETE.withoutPath("shutdown-timeout")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'shutdown-timeout' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> read(ConfigFactory.parseString("shutdownTimeout = 1").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'shutdownTimeout'. Known settings: ")
            .hasMessageContaining("shutdown-timeout");
    }

    private static AbstractService.Settings read(Config config) {
        return new AbstractService.Settings(ConfigReader.ofEntry(config, AbstractService.Settings.KEYS));
    }
}
