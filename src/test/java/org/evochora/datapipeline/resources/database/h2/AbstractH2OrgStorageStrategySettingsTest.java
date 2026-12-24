package org.evochora.datapipeline.resources.database.h2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link AbstractH2OrgStorageStrategy.Settings} reads the settings every organism strategy
 * has from the reader of a strategy, takes none for granted and rejects a value outside its range.
 */
@Tag("unit")
class AbstractH2OrgStorageStrategySettingsTest {

    @Test
    void readsEverySetting() {
        AbstractH2OrgStorageStrategy.Settings settings = read("compression { enabled = true, codec = zstd, level = 5 }");

        assertThat(settings.compression.getName()).isEqualTo("zstd");
        assertThat(settings.compression.getLevel()).isEqualTo(5);
    }

    @Test
    void aMissingSettingIsNamed() {
        assertThatThrownBy(() -> read(""))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("organism strategy: setting 'compression' is missing");
    }

    @Test
    void aLevelOutsideTheRangeOfTheCodecIsRejected() {
        assertThatThrownBy(() -> read("compression { enabled = true, codec = zstd, level = 99 }"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageContaining("99");
    }

    private static AbstractH2OrgStorageStrategy.Settings read(String settings) {
        return new AbstractH2OrgStorageStrategy.Settings(ConfigReader.named("organism strategy",
            ConfigFactory.parseString(settings), AbstractH2OrgStorageStrategy.Settings.KEYS));
    }
}
