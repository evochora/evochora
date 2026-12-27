package org.evochora.datapipeline.resources.database.h2;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link RowPerOrganismStrategy} takes no setting for granted and rejects a setting it does
 * not know.
 */
@Tag("unit")
class RowPerOrganismStrategySettingsTest {

    @Test
    void aMissingSettingIsNamed() {
        assertThatThrownBy(() -> new RowPerOrganismStrategy(ConfigFactory.empty()))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("organism strategy: setting 'compression' is missing");
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertThatThrownBy(() -> new RowPerOrganismStrategy(
                ConfigFactory.parseString("compression { enabled = false }, codec = zstd")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("organism strategy: unknown setting 'codec'. Known settings: compression");
    }
}
