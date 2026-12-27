package org.evochora.datapipeline.resources.database.h2;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link RowPerChunkStrategy} takes no setting for granted, rejects a value outside its
 * range and rejects a setting it does not know.
 */
@Tag("unit")
class RowPerChunkStrategySettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        chunk-directory = "data/env-chunks"
        max-files-per-directory = 500
        compression { enabled = true, codec = "zstd", level = 5 }
        """);

    @ParameterizedTest
    @ValueSource(strings = {"chunk-directory", "max-files-per-directory", "compression"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new RowPerChunkStrategy(COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("environment strategy: setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aDirectoryHoldsAtLeastOneFile(int files) {
        assertThatThrownBy(() -> new RowPerChunkStrategy(
                ConfigFactory.parseString("max-files-per-directory = " + files).withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("environment strategy: setting 'max-files-per-directory' must be at least 1, but was " + files);
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new RowPerChunkStrategy(
                ConfigFactory.parseString("chunkDirectory = \"data\"").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("environment strategy: unknown setting 'chunkDirectory'. Known settings: ");
    }
}
