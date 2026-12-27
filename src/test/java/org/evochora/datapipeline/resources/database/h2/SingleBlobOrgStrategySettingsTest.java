package org.evochora.datapipeline.resources.database.h2;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link SingleBlobOrgStrategy} takes no setting for granted and rejects a setting it does
 * not know.
 */
@Tag("unit")
class SingleBlobOrgStrategySettingsTest {

    @Test
    void aMissingSettingIsNamed() {
        assertThatThrownBy(() -> new SingleBlobOrgStrategy(ConfigFactory.empty()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("organism strategy: setting 'compression' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new SingleBlobOrgStrategy(
                ConfigFactory.parseString("compression { enabled = false }, codec = zstd")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("organism strategy: unknown setting 'codec'. Known settings: compression");
    }

    @Test
    void aLevelOutsideTheRangeOfTheCodecIsRejected() {
        assertThatThrownBy(() -> new SingleBlobOrgStrategy(
                ConfigFactory.parseString("compression { enabled = true, codec = zstd, level = 99 }")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageContaining("99");
    }
}
