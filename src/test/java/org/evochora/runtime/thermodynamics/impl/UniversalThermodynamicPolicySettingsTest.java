package org.evochora.runtime.thermodynamics.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.stream.Stream;

import org.evochora.runtime.Config;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.spi.thermodynamics.IThermodynamicPolicy.Thermodynamics;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that the {@link UniversalThermodynamicPolicy} charges what every one of its settings says, and
 * rejects settings it cannot use with a message that names the setting.
 */
@Tag("unit")
class UniversalThermodynamicPolicySettingsTest {

    private static final String BASE = "base-energy = 3, base-entropy = -4\n";

    @Test
    void chargesWhatEverySettingOfARuleSays() {
        UniversalThermodynamicPolicy policy = new UniversalThermodynamicPolicy(ConfigFactory.parseString(BASE + """
            read-rules { foreign { DATA { energy = 1, energy-permille = 2000, entropy = 3, entropy-permille = 4000 } } }
            write-rules { code { entropy = 5, values { "-1" { entropy-permille = 6000 } } } }
            """));

        assertThat(policy.baseEnergy()).isEqualTo(3);
        assertThat(policy.baseEntropy()).isEqualTo(-4);
        assertThat(policy.priceEffect(false, new Molecule(Config.TYPE_DATA, 10).toInt(), 2, 1))
            .isEqualTo(new Thermodynamics(21, 43));
        assertThat(policy.priceEffect(true, new Molecule(Config.TYPE_CODE, 10).toInt(), 0, 1))
            .isEqualTo(new Thermodynamics(0, 5));
        assertThat(policy.priceEffect(true, new Molecule(Config.TYPE_CODE, -1).toInt(), 0, 1))
            .isEqualTo(new Thermodynamics(0, 6));
    }

    /** Each case holds settings the policy cannot use, and the message that says so. */
    static Stream<Arguments> unusableSettings() {
        return Stream.of(
            Arguments.of("base-entropy = 1", "setting 'base-energy' is missing"),
            Arguments.of("base-energy = 1", "setting 'base-entropy' is missing"),
            Arguments.of("base-energy = -524289, base-entropy = 1",
                "setting 'base-energy' must be at least -524288, but was -524289"),
            Arguments.of("base-energy = 1, base-entropy = 524288",
                "setting 'base-entropy' must be at most 524287, but was 524288"),
            Arguments.of(BASE + "base-enrtopy = 1", "unknown setting 'base-enrtopy'. "
                + "Known settings: base-energy, base-entropy, read-rules, write-rules"),
            Arguments.of(BASE + "read-rules { mine {} }",
                "unknown setting 'read-rules.mine'. Known settings: foreign, own, unowned"),
            Arguments.of(BASE + "read-rules { own { PLASMA { entropy = 1 } } }",
                "setting 'read-rules.own.PLASMA' names no molecule type"),
            Arguments.of(BASE + "write-rules { PLASMA { entropy = 1 } }",
                "setting 'write-rules.PLASMA' names no molecule type"),
            Arguments.of(BASE + "write-rules { \"A, B\" { entropy = 1 } }",
                "setting 'write-rules.\"A, B\"' names no molecule type"),
            Arguments.of(BASE + "write-rules { CODE = 5 }", "write-rules.CODE: the entry must be a block, but was 5"),
            Arguments.of(BASE + "write-rules { CODE { entropy = 1, enrgy = 5 } }", "write-rules.CODE: unknown setting "
                + "'enrgy'. Known settings: energy, energy-permille, entropy, entropy-permille, values"),
            Arguments.of(BASE + "read-rules { own { CODE { energy = 1 } } }",
                "read-rules.own.CODE: setting 'entropy' is missing, and so is 'entropy-permille'"),
            Arguments.of(BASE + "write-rules { CODE { entropy = 1, values { zero { entropy = 1 } } } }",
                "write-rules.CODE: setting 'values.zero' names no molecule value between -524288 and 524287"),
            Arguments.of(BASE + "write-rules { CODE { entropy = 1, values { 524288 { entropy = 1 } } } }",
                "write-rules.CODE: setting 'values.524288' names no molecule value between -524288 and 524287"),
            Arguments.of(BASE + "write-rules { CODE { entropy = 1, values { \"01\" { entropy = 1 }, \"1\" { entropy = 1 } } } }",
                "write-rules.CODE: setting 'values.1' means the same as '01'"),
            Arguments.of(BASE + "write-rules { code { entropy = 1 }, CODE { entropy = 1 } }",
                "setting 'write-rules.code' means the same as 'CODE'"),
            Arguments.of(BASE + "read-rules { own { _default { entropy = 1 }, _DEFAULT { entropy = 1 } } }",
                "setting 'read-rules.own._default' means the same as '_DEFAULT'"),
            Arguments.of(BASE + "write-rules { CODE { entropy = 1, values { \"-1\" { energy = 1 } } } }",
                "write-rules.CODE.values.-1: setting 'entropy' is missing, and so is 'entropy-permille'"),
            Arguments.of(BASE + "write-rules { CODE { entropy = 1, values { \"0\" { entropy = 1, values {} } } } }",
                "write-rules.CODE.values.0: unknown setting 'values'. "
                + "Known settings: energy, energy-permille, entropy, entropy-permille"));
    }

    @ParameterizedTest
    @MethodSource("unusableSettings")
    void settingsThePolicyCannotUseAreRejected(String settings, String message) {
        assertThatThrownBy(() -> new UniversalThermodynamicPolicy(ConfigFactory.parseString(settings)))
            .isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }
}
