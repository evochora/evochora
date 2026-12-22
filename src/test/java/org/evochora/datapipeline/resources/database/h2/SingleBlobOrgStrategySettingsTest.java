package org.evochora.datapipeline.resources.database.h2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link SingleBlobOrgStrategy.Settings} reads every setting of the strategy, takes none for granted and
 * rejects a setting it does not know.
 */
@Tag("unit")
class SingleBlobOrgStrategySettingsTest {

    @Test
    void readsEverySetting() {
        SingleBlobOrgStrategy.Settings settings = read(
            ConfigFactory.parseString("compression { enabled = true, codec = zstd, level = 5 }"));

        assertThat(settings.base.compression.getName()).isEqualTo("zstd");
        assertThat(settings.base.compression.getLevel()).isEqualTo(5);
    }

    @Test
    void aMissingSettingIsNamed() {
        assertThatThrownBy(() -> new SingleBlobOrgStrategy(ConfigFactory.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Organism strategy: setting 'compression' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new SingleBlobOrgStrategy(
                ConfigFactory.parseString("compression { enabled = false }, codec = zstd")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Organism strategy: unknown setting 'codec' (")
            .hasMessageEndingWith("). Known settings: compression");
    }

    private static SingleBlobOrgStrategy.Settings read(Config config) {
        return new SingleBlobOrgStrategy.Settings(new ConfigReader("Organism strategy", config));
    }
}
