package org.evochora.runtime.thermodynamics.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.typesafe.config.ConfigFactory;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link FixedCostPolicy}, the minimal example of the thermodynamic extension
 * point: it charges its configured base values, prices no effect, takes no setting for granted and
 * rejects one it does not know.
 */
@Tag("unit")
class FixedCostPolicyTest {

    private static FixedCostPolicy policy(String config) {
        return new FixedCostPolicy(ConfigFactory.parseString(config));
    }

    @Test
    void chargesTheConfiguredBaseValuesAndPricesNoEffect() {
        var policy = policy("energy = 3\nentropy = -4\n");

        assertThat(policy.baseEnergy()).isEqualTo(3);
        assertThat(policy.baseEntropy()).isEqualTo(-4);
        assertThat(policy.priceEffect(true, 0, 0, 1)).isEqualTo(org.evochora.runtime.spi.thermodynamics.IThermodynamicPolicy.FREE);
    }

    @Test
    void aSettingThatCannotBeUsedIsRejected() {
        assertRejected("entropy = 1", "setting 'energy' is missing");
        assertRejected("energy = 1", "setting 'entropy' is missing");
        assertRejected("energy = much, entropy = 1", "setting 'energy' must be an integer, but was \"much\"");
        assertRejected("energy = 524288, entropy = 1", "setting 'energy' must be at most 524287, but was 524288");
        assertRejected("energy = 1, entropy = -524289", "setting 'entropy' must be at least -524288, but was -524289");
        assertRejected("energy = 1, entropy = 1, energy-cost = 2",
            "unknown setting 'energy-cost'. Known settings: energy, entropy");
    }

    private static void assertRejected(String config, String message) {
        assertThatThrownBy(() -> policy(config))
            .isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }
}
