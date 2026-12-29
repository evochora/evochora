package org.evochora.datapipeline.resources.database;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link H2Database} takes no setting but the size of the page cache for granted, rejects a value
 * outside its range and rejects a setting it does not know. No test opens a database.
 */
@Tag("unit")
class H2DatabaseSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("jdbc-url = \"jdbc:h2:mem:not-opened\"")
        .withFallback(H2DatabaseConfigs.settingsWithoutChunks());

    @ParameterizedTest
    @ValueSource(strings = {"jdbc-url", "username", "password", "max-pool-size", "min-idle", "metrics-window-seconds",
        "metadata-cache-size", "reader-connection-warning-threshold-ms", "environment-strategy", "organism-strategy"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new H2Database("index-database", COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new H2Database("index-database", with("cacheSizeMb = 1")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'cacheSizeMb'. Known settings: cache-size, ");
    }

    @ParameterizedTest
    @CsvSource({
        "max-pool-size, 0, at least 1",
        "min-idle, -1, at least 0",
        "metrics-window-seconds, 0, at least 1",
        "metadata-cache-size, -1, at least 0",
        "reader-connection-warning-threshold-ms, -1, at least 0",
        "cache-size, 0, at least 1MiB",
        "cache-size, 64MB, a multiple of 1MiB",
        "cache-size, 4TiB, at most 2097151MiB"})
    void aValueOutOfItsRangeIsRejected(String setting, String value, String bound) {
        assertThatThrownBy(() -> new H2Database("index-database", with(setting + " = " + value)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' must be " + bound + ", but was " + value);
    }

    @Test
    void morePermanentlyIdleConnectionsThanThePoolOpensAreRejected() {
        assertThatThrownBy(() -> new H2Database("index-database", with("max-pool-size = 2, min-idle = 3")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'min-idle' must not be greater than 'max-pool-size', but was 3 and 2");
    }

    private static Config with(String settings) {
        return ConfigFactory.parseString(settings).withFallback(COMPLETE);
    }
}
